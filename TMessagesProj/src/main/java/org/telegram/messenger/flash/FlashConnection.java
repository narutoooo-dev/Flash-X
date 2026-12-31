package org.telegram.messenger.flash;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;

/**
 * Truthful connection state for the ORIGINAL header/subtitle behaviour.
 *
 * The native MTProto stack has no datacenters in this fork (our server
 * replaces it), so its state sits at "Connecting" forever and the original
 * header showed a false "Connecting…" even with full internet and every
 * request succeeding. The state the original screens read
 * (ConnectionsManager.getConnectionState) is therefore derived here from
 * OUR server instead:
 *
 *   - no network                       -> WaitingForNetwork
 *   - Realtime socket open, or a Supabase HTTP response (any status: the
 *     server was reached) in the last 90 s with no later transport
 *     failure                          -> Connected
 *   - online but nothing reached yet, or the last transport attempt
 *     failed / Realtime dropped and no recent HTTP success
 *                                      -> Connecting (reconnecting)
 *
 * No new UI: LaunchActivity / ChatAvatarContainer / DialogsActivity keep
 * rendering exactly the original strings for these states, and the
 * didUpdateConnectionState notification is posted through the original
 * ConnectionsManager.onConnectionStateChanged path.
 */
public final class FlashConnection {

    private static final long HTTP_FRESH_MS = 90_000;
    // Per account: A's HTTP evidence / transport failure must never
    // paint B's header (and vice versa).
    private static final long[] lastHttpReachedAt = new long[4];
    private static final long[] lastTransportFailureAt = new long[4];
    // One socket per account: B's socket closing must not mark A
    // disconnected (and vice versa).
    private static final boolean[] realtimeOpen = new boolean[4];
    private static final int[] publishedState = {-1, -1, -1, -1};
    // Android-validated internet (NetworkCapabilities), not the
    // deprecated NetworkInfo probe: a network that is up but not yet
    // validated reads Connecting, never a false WaitingForNetwork
    // after the user turns data/Wi-Fi back on.
    private static volatile boolean networkHasInternet;
    private static volatile boolean networkValidated;
    private static volatile boolean networkCapsKnown;
    private static volatile boolean timerStarted;
    // Caps IPC cache: state()/publish() run on EVERY HTTP response;
    // a ConnectivityManager round trip per request per account was
    // pure overhead on the send/receive path. Network callbacks
    // applyCaps() directly, so 2 s staleness here cannot hide a
    // real network change.
    private static volatile long capsAtMs;
    private static volatile long lastPublishMs;
    private static volatile boolean networkCallbackRegistered;

    private FlashConnection() {}

    /** A Supabase HTTP response arrived (any status code): server reached. */
    static void onHttpReached(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        lastHttpReachedAt[slot] = System.currentTimeMillis();
        // A reached answer is newer evidence than any earlier
        // transport failure: clear it so a stale failure stamp
        // cannot keep painting Connecting after recovery.
        lastTransportFailureAt[slot] = 0;
        publish();
    }

    /** Transport-level failure (DNS/connect/timeout/reset, or 502/503/504). */
    static void onTransportFailure(int account) {
        lastTransportFailureAt[FlashSupabaseClient.clampAccount(account)] =
                System.currentTimeMillis();
        publish();
    }

    static void onRealtimeOpen(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        realtimeOpen[slot] = true;
        // Inbox join ack is DB-backed evidence: clear stale failure.
        lastTransportFailureAt[slot] = 0;
        lastHttpReachedAt[slot] = System.currentTimeMillis();
        publish();
    }

    static void onRealtimeClosed(int account) {
        realtimeOpen[FlashSupabaseClient.clampAccount(account)] = false;
        publish();
    }

    /**
     * A postgres_changes/broadcast frame actually arrived: the DB
     * WAL + Realtime plane is delivering right now. That is
     * stronger evidence than a failing background HTTP read
     * (dialogs/mark-read/fetch-newer timing out while the peer's
     * messages land live used to paint "Connecting..." over a
     * working chat, and every failing read re-stamped the failure
     * so the header never recovered while both sides chatted).
     * Caller throttles; this only stamps evidence + republishes.
     */
    static void onRealtimeActivity(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        realtimeOpen[slot] = true;
        lastHttpReachedAt[slot] = System.currentTimeMillis();
        lastTransportFailureAt[slot] = 0;
        publish();
    }

    /** Refresh cached capabilities from the active network. */
    private static void refreshCaps() {
        if (networkCapsKnown
                && System.currentTimeMillis() - capsAtMs < 2_000) {
            return;
        }
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null
                    : cm.getNetworkCapabilities(network);
            applyCaps(caps);
        } catch (Throwable ignored) {
            // Probe unavailable very early: keep last known caps.
        }
    }

    private static void applyCaps(NetworkCapabilities caps) {
        capsAtMs = System.currentTimeMillis();
        networkCapsKnown = true;
        networkHasInternet = caps != null && caps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET);
        networkValidated = networkHasInternet && caps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    /** Re-evaluate (network may have changed); called on every TL request. */
    public static void refresh() {
        try {
            ensureTimer();
            ensureNetworkCallback();
            publish();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Header state must never crash a request/cold-start path.
        }
    }

    public static int state() {
        return state(UserConfig.selectedAccount);
    }

    public static int state(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        refreshCaps();
        if (networkCapsKnown && !networkHasInternet) {
            return ConnectionsManager.ConnectionStateWaitingForNetwork;
        }
        long now = System.currentTimeMillis();
        // A transport/gateway failure newer than the last reached
        // answer, inside 30 s, means OUR server is choking even on
        // validated internet (auth/realtime planes can stay up
        // while Postgres times out). Original "Connecting..." is
        // the truthful state then -- never WaitingForNetwork,
        // which would falsely blame the user's internet.
        // Hysteresis (video 628e, 2026-12-31): last-event-wins
        // flapped the header Flash X <-> Connecting... every few
        // seconds while the chat list sat idle -- one timed-out
        // history/dialogs request stamped failure, the next
        // succeeding request cleared it, repeat. The original
        // header reflects a socket, not individual requests: a
        // failure only reads Connecting when NO request has
        // succeeded for 10 s (sustained outage), never while
        // successes are still landing around it. A total outage
        // still flips within 10 s of the last success, and a
        // cold start with no success ever flips at once.
        boolean serverChoking = lastTransportFailureAt[slot] > 0
                && now - lastTransportFailureAt[slot] <= 15_000
                && lastTransportFailureAt[slot]
                        > lastHttpReachedAt[slot]
                && now - lastHttpReachedAt[slot] > 10_000;
        if (realtimeOpen[slot] && !serverChoking) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        if (lastHttpReachedAt[slot] > 0
                && now - lastHttpReachedAt[slot] <= HTTP_FRESH_MS
                && lastTransportFailureAt[slot]
                        <= lastHttpReachedAt[slot]) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        // Android-validated internet is itself truthful evidence for
        // an on-demand HTTP backend: there is no persistent MTProto
        // socket to wait for, so demanding fresh HTTP/Realtime
        // evidence flipped the header to a false "Connecting…"
        // after 90 s idle (or right after opening the app / coming
        // back from background) even with perfect internet
        // (2026-12-26). Only a transport failure in the last 20 s
        // that is newer than the last success reads Connecting, and
        // the timer probe below re-checks the server meanwhile.
        // 8 s, not 20 s: the probe below re-checks the server
        // every ~3.5 s while Connecting, so a genuinely dead
        // server keeps refreshing the failure stamp, while one
        // transient failure no longer paints Connecting for 20 s
        // on validated internet.
        if (networkValidated && !serverChoking) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        if (networkHasInternet) {
            maybeProbe();
        }
        return ConnectionsManager.ConnectionStateConnecting;
    }

    private static volatile long lastProbeAt;
    private static volatile boolean probeInFlight;
    // Probe spacing backs off on consecutive failures (3.5 s ->
    // 30 s cap): a fixed 3.5 s DB probe from every device while
    // Postgres is choking is itself load on the choking pool, and
    // each failed probe used to re-stamp the failure below.
    private static volatile long probeBackoffMs = 3_500;

    /**
     * Lightweight server reachability probe while the header would
     * read Connecting on a present network (validating, or a recent
     * transport failure): one tiny auth-health request, throttled,
     * whose result is truthful evidence for every signed-in account
     * instead of waiting for the next user action or the 15 s timer.
     */
    private static void maybeProbe() {
        long now = System.currentTimeMillis();
        synchronized (FlashConnection.class) {
            // A probe thread can hang far past its connect/read
            // timeouts in DNS resolution on a network switch.
            // probeInFlight then latched forever: no probe ever
            // ran again, so a failure stamp on unvalidated
            // internet painted Connecting for the whole process
            // even after the server recovered. A probe older
            // than 12 s is presumed wedged and a fresh one takes
            // over; the stale probe's result is still guarded by
            // probeStartMs below, so it cannot override newer
            // evidence when it finally returns.
            if (probeInFlight && now - lastProbeAt < 12_000) return;
            if (!probeInFlight && now - lastProbeAt < probeBackoffMs) {
                return;
            }
            probeInFlight = true;
            lastProbeAt = now;
        }
        final long probeStartMs = now;
        new Thread(() -> {
            boolean reached = false;
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(
                                FlashServerConfig.REST_URL + "/app_config?select=key&limit=1")
                                .openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("apikey",
                        FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
                conn.setRequestProperty("Authorization", "Bearer "
                        + FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
                int code = conn.getResponseCode();
                reached = code > 0 && code < 502;
                // Drain + keep-alive instead of disconnect(): the
                // next probe/request reuses the TLS session.
                try {
                    java.io.InputStream in = code >= 200 && code < 300
                            ? conn.getInputStream()
                            : conn.getErrorStream();
                    if (in != null) {
                        byte[] buf = new byte[1024];
                        while (in.read(buf) > 0) { }
                        in.close();
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
            }
            synchronized (FlashConnection.class) {
                // Only the current probe clears the flag: a wedged
                // probe returning after a takeover must not mark
                // the takeover probe finished.
                if (lastProbeAt == probeStartMs) {
                    probeInFlight = false;
                }
            }
            try {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (!UserConfig.getInstance(a).isClientActivated()) {
                        continue;
                    }
                    if (reached) {
                        // DB-plane probe (PostgREST app_config):
                        // success is truthful recovery evidence.
                        // Clear the failure stamp and stamp reached
                        // for every signed-in account; previously
                        // probe success did nothing, so one failure
                        // painted Connecting for 30 s (and each
                        // failed probe re-stamped it) even after
                        // the server/network recovered.
                        // Only clear failures older than this
                        // probe: a real REST failure landing
                        // during the probe still wins.
                        if (lastTransportFailureAt[a] <= probeStartMs) {
                            lastTransportFailureAt[a] = 0;
                            lastHttpReachedAt[a] =
                                    System.currentTimeMillis();
                        }
                    } else if (!realtimeOpen[a]
                            && lastHttpReachedAt[a] <= probeStartMs
                            && (lastTransportFailureAt[a] == 0
                            || System.currentTimeMillis()
                                    - lastTransportFailureAt[a]
                                    > 15_000)) {
                        // An acked realtime socket is stronger
                        // evidence than a failed probe. A probe
                        // that started before a real HTTP success
                        // must not override it, and a failed probe
                        // must not re-stamp a fresh failure: that
                        // made Connecting self-perpetuating (probe
                        // every 3.5 s kept the 30 s window alive
                        // forever while the DB pool was saturated,
                        // even between successful user requests).
                        // Only real traffic re-stamps from here.
                        lastTransportFailureAt[a] =
                                System.currentTimeMillis();
                    }
                }
            } catch (Throwable ignored) {}
            probeBackoffMs = reached ? 3_500
                    : Math.min(probeBackoffMs * 2, 30_000);
            publish();
        }, "flash-connection-probe").start();
    }

    /** Logout/account removal: this slot's evidence must not paint
     *  the next account signed into the same slot. */
    public static void clearAccount(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        lastHttpReachedAt[slot] = 0;
        lastTransportFailureAt[slot] = 0;
        realtimeOpen[slot] = false;
        publishedState[slot] = -1;
    }

    private static volatile boolean publishTrailingQueued;

    private static void publish() {
        // Coalesce: onHttpReached fires per request; repainting
        // the header state more than ~4x/s is invisible churn.
        // Trailing edge: a transition inside the window is
        // republished 260 ms later instead of waiting for the
        // 5 s timer (airplane on/off must repaint at once).
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastPublishMs < 250) {
            if (!publishTrailingQueued) {
                publishTrailingQueued = true;
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    publishTrailingQueued = false;
                    publish();
                }, 260);
            }
            return;
        }
        lastPublishMs = nowMs;
        try {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (!UserConfig.getInstance(a).isClientActivated()) {
                    continue;
                }
                int state = state(a);
                if (state == publishedState[a]) continue;
                publishedState[a] = state;
                ConnectionsManager.onConnectionStateChanged(state, a);
            }
        } catch (Throwable ignored) {
            // Header refresh must never break a request path.
        }
    }

    /**
     * Internet (re)appeared and Android validated it (or it just
     * became available): every signed-in account reconnects realtime,
     * renews its session, flushes unsent messages immediately and
     * refreshes dialogs + wallet. Previously onCapabilitiesChanged
     * only repainted the header and the 15 s startupSync branch
     * skipped the unsent flush, so a reply could sit for an hour
     * after connectivity returned.
     */
    private static void onNetworkRestored() {
        publish();
        try {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    final int slot = a;
                    FlashSupabaseClient.withAccount(slot,
                            FlashBridge::onNetworkRestored);
                }
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
        }
    }

    // React the moment Android says a network appeared/disappeared:
    // publish the truthful header immediately and, on return, kick
    // the throttled foreground resync (realtime reconnect + dialogs)
    // instead of waiting for the 15 s timer or a manual re-entry
    // ("مش راضي يتعرف ان في نت", 2026-12-24).
    private static void ensureNetworkCallback() {
        if (networkCallbackRegistered) return;
        networkCallbackRegistered = true;
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) {
                networkCallbackRegistered = false;
                return;
            }
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                networkCallbackRegistered = false;
                return;
            }
            cm.registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network network) {
                            try {
                                applyCaps(cm.getNetworkCapabilities(network));
                            } catch (Throwable ignored) {}
                            // Available even before validation: kick
                            // the resync now; validated transition
                            // below kicks again (coalesced there).
                            onNetworkRestored();
                        }
                        @Override public void onLost(Network network) {
                            capsAtMs = 0; // bypass 2 s caps cache
                            refreshCaps();
                            publish();
                        }
                        @Override public void onCapabilitiesChanged(
                                Network network,
                                NetworkCapabilities caps) {
                            boolean wasValidated = networkValidated;
                            applyCaps(caps);
                            if (networkValidated && !wasValidated) {
                                // Android just validated internet:
                                // failures from before validation
                                // (captive/switching network) are
                                // stale. Clear them, repaint, kick
                                // resync/unsent flush, and probe the
                                // DB plane -- a real choke re-stamps
                                // failure within seconds.
                                for (int a = 0;
                                        a < lastTransportFailureAt.length;
                                        a++) {
                                    lastTransportFailureAt[a] = 0;
                                }
                                onNetworkRestored();
                                maybeProbe();
                            } else {
                                publish();
                            }
                        }
                    });
        } catch (Throwable e) {
            networkCallbackRegistered = false;
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
        }
    }

    // Staleness (Connected -> Connecting when Realtime is down and HTTP
    // goes quiet, WaitingForNetwork on network loss) needs a clock, not
    // just request events: re-evaluate every 15 s. publish() is a no-op
    // unless the state actually changed.
    private static void ensureTimer() {
        if (timerStarted) return;
        timerStarted = true;
        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                publish();
                handler.postDelayed(this, 5_000);
            }
        }, 5_000);
    }
}







