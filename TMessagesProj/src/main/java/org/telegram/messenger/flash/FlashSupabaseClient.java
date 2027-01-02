package org.telegram.messenger.flash;

import android.content.Context;

import org.json.JSONArray;
import org.telegram.messenger.FileLog;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal Supabase REST/Auth client on HttpURLConnection + org.json only,
 * so it compiles inside the original Telegram codebase with NO new Gradle
 * dependency. All calls are async on a small pool; callbacks run on the
 * pool thread — post to the UI thread in the calling screen code
 * (AndroidUtilities.runOnUIThread in the original app).
 *
 * Session (access/refresh token, user id) persists encrypted in the
 * Android Keystore via FlashSessionStore, committed synchronously so a
 * rotated refresh token survives process death. The access token is
 * short-lived by design; the refresh token restores the session
 * automatically after reopen/restart/update, and only an explicit
 * logout or a server-side revocation/force-logout/ban ends it — a
 * network failure never does. RLS on the server is the security
 * boundary; this client only carries the user's own JWT.
 */
public final class FlashSupabaseClient {
    public interface Callback<T> {
        void onSuccess(T result);
        void onError(int httpCode, String message);
    }

    // A throwing callback must never kill a pool thread (Android kills the
    // whole process on an uncaught thread exception) and must never be
    // re-reported as a network error (double callback into original code).
    // It also must not vanish: log it. It must NOT banner either: the
    // server call succeeded, and a mapping/callback throw during
    // background sync (channel-open views/full/reactions/dialogs)
    // rendered the generic "An error occurred." pill over visible
    // messages (2026-12-21). Same rule as FlashBridge.ok().
    // VirtualMachineError is rethrown: continuing after OOM is unsafe.
    private <T> void safeSuccess(Callback<T> cb, T result) {
        if (cb == null) return;
        try {
            callbackPool.execute(() -> FlashSupabaseClient.withAccount(account, () -> {
                try { cb.onSuccess(result); }
                catch (VirtualMachineError e) { throw e; }
                catch (Throwable e) {
                    FileLog.e("FlashSupabaseClient success callback");
                    FileLog.e(e);
                }
            }));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Callback queue full (server burst): deliver inline on
            // this thread rather than dropping the answer.
            FlashSupabaseClient.withAccount(account, () -> {
                try { cb.onSuccess(result); }
                catch (VirtualMachineError vm) { throw vm; }
                catch (Throwable t) { FileLog.e(t); }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private void safeError(Callback<?> cb, int code, String msg) {
        if (cb == null) return;
        try {
            callbackPool.execute(() -> FlashSupabaseClient.withAccount(account, () -> {
                try { cb.onError(code, msg); }
                catch (VirtualMachineError e) { throw e; }
                catch (Throwable e) {
                    FileLog.e("FlashSupabaseClient error callback http=" + code);
                    FileLog.e(e);
                }
            }));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            FlashSupabaseClient.withAccount(account, () -> {
                try { cb.onError(code, msg); }
                catch (VirtualMachineError vm) { throw vm; }
                catch (Throwable t) { FileLog.e(t); }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    /**
     * org.json optString() turns a JSON null into the literal text "null"
     * (JSONObject.NULL.toString()), which then rendered as a real label /
     * name / username chip in original screens (member tag "null",
     * 2026-12-21). Strip null-valued keys recursively at the parse
     * boundary so every optString/optJSONObject falls back correctly.
     * isNull(key) still returns true for a missing key, so existing
     * isNull checks keep their meaning.
     *
     * Identity exception (profile-photo regression 2026-12-28):
     * stripping avatar_url/username/name nulls made "photo removed
     * or privacy-hidden" indistinguishable from "key unknown in a
     * partial row". Partial rows then either resurrected a removed
     * photo from cache or, when no cache existed yet, minted an
     * empty-photo user that poisoned the cache/DB (own initial in
     * profile/settings/bottom nav, "#" for a peer). Identity keys
     * keep an explicit "" marker: has()=true means the server
     * answered, absent still means unknown.
     */
    static JSONObject stripNulls(JSONObject json) {
        if (json == null) return null;
        java.util.Iterator<String> keys = json.keys();
        java.util.ArrayList<String> remove = new java.util.ArrayList<>();
        java.util.ArrayList<String> markEmpty = new java.util.ArrayList<>();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = json.opt(key);
            if (value == null || value == JSONObject.NULL) {
                if (isIdentityKey(key)) {
                    markEmpty.add(key);
                } else {
                    remove.add(key);
                }
            } else if (value instanceof JSONObject) {
                stripNulls((JSONObject) value);
            } else if (value instanceof JSONArray) {
                stripNulls((JSONArray) value);
            }
        }
        for (String key : remove) json.remove(key);
        for (String key : markEmpty) {
            try { json.put(key, ""); } catch (Exception ignored) {}
        }
        return json;
    }

    private static boolean isIdentityKey(String key) {
        return "avatar_url".equals(key)
                || "fallback_avatar_url".equals(key)
                || "avatar_video_url".equals(key)
                || "photo_url".equals(key)
                || "username".equals(key)
                || "first_name".equals(key)
                || "last_name".equals(key)
                || "display_name".equals(key);
    }

    static JSONArray stripNulls(JSONArray array) {
        if (array == null) return null;
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (value instanceof JSONObject) stripNulls((JSONObject) value);
            else if (value instanceof JSONArray) stripNulls((JSONArray) value);
        }
        return array;
    }

    // Multi-account (2026-12-25): one client + one encrypted session
    // store PER Telegram account slot. The old single global client
    // meant adding a second account overwrote the first account's
    // session, so the old slot took the new name/number/photo while
    // keeping its chats. Account 0 keeps the legacy store name so an
    // in-place update keeps the existing session; other slots get
    // their own stores. A ThreadLocal carries the account through
    // async callbacks so a background answer for account A can never
    // be applied as account B after a switch.
    public static final int MAX_ACCOUNTS = 4;
    private static final FlashSupabaseClient[] instances =
            new FlashSupabaseClient[MAX_ACCOUNTS];
    private static final ThreadLocal<Integer> CONTEXT = new ThreadLocal<>();
    public final int account;

    public static int clampAccount(int account) {
        if (account < 0) return 0;
        return Math.min(account, MAX_ACCOUNTS - 1);
    }

    /** Account bound to this thread, or -1 when unbound. */
    public static int contextAccount() {
        Integer value = CONTEXT.get();
        return value == null ? -1 : value;
    }

    public static void withAccount(int account, Runnable runnable) {
        Integer previous = CONTEXT.get();
        CONTEXT.set(clampAccount(account));
        try {
            runnable.run();
        } finally {
            if (previous == null) CONTEXT.remove();
            else CONTEXT.set(previous);
        }
    }

    static String storeName(int account) {
        return account == 0 ? "flash_server_session"
                : "flash_server_session_" + account;
    }
    // 12 network threads: startup + screen-open waves (dialogs,
    // profile, stories, gifts, presence, emoji) fire in parallel;
    // fewer threads serialised them behind each other (and behind
    // any slow request) on every reopen/screen entry, which read
    // as "internet off" while the server answered in ~1-50 ms.
    // Bounded queues (connectivity round 2026-12-28): unbounded queues
    // let a choking server accumulate minutes of stale work that then
    // stampeded it on recovery, every answer already past its caller
    // deadline and dropped. Overflow fails fast as FLASH_DEADLINE_
    // EXCEEDED / server-busy; cached surfaces stay up and their own
    // capped retry heals. 12 network threads as before.
    private final ExecutorService pool =
            new java.util.concurrent.ThreadPoolExecutor(12, 12, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64));
    // Callbacks (JSON->TL mapping, DB merges) used to run ON the
    // network pool, so heavy mapping starved new requests of
    // threads. They now run on their own pool; callbacks were
    // already concurrent/unordered on the shared pool, so no
    // ordering contract changes.
    private final ExecutorService callbackPool =
            new java.util.concurrent.ThreadPoolExecutor(8, 8, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(128));
    // In-flight identical GETs (same URL+auth) coalesce: several
    // original surfaces ask for the same rows at once on screen
    // entry; one round trip now answers all of them. Entries carry
    // their start time: an entry whose first request wedged (pool
    // thread stuck in DNS, lost callback) used to absorb every
    // later identical read forever -- each waiter deadline-errored
    // at 30 s, retried, and coalesced onto the same dead entry,
    // so e.g. a reply-resolve select wedged the per-chat send FIFO
    // head on the clock permanently. Entries older than 35 s are
    // replaced by a fresh request; the stale entry's late answer
    // drains only its own waiters (identity-checked below).
    private static final class DedupEntry {
        final java.util.List<Callback<JSONArray>> waiters =
                new java.util.ArrayList<>();
        final long startedAtMs = System.currentTimeMillis();
    }
    private final java.util.concurrent.ConcurrentHashMap<String,
            DedupEntry> inFlightGets =
            new java.util.concurrent.ConcurrentHashMap<>();
    // Delayed idempotent-RPC retries (send path) run off the network
    // pool so a 1 s/3 s backoff never occupies a request thread.
    // Send/wallet retries, session refresh and deadline watchdogs each
    // have their OWN scheduler: one shared single thread meant a stuck
    // refresh timer could delay a send retry (and vice versa), which
    // read as "the app does not know there is internet".
    private final java.util.concurrent.ScheduledExecutorService retryScheduler =
            Executors.newScheduledThreadPool(2);
    private final java.util.concurrent.ScheduledExecutorService refreshScheduler =
            Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.ScheduledExecutorService deadlineScheduler =
            Executors.newSingleThreadScheduledExecutor();
    // Priority lane for user-visible idempotent work (send_message,
    // wallet_transfer/me/peer, bootstrap/dialogs): these never queue
    // behind bulk profile/story/gift reads on the general pool.
    private final java.util.concurrent.ThreadPoolExecutor sendPool =
            new java.util.concurrent.ThreadPoolExecutor(4, 4, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.PriorityBlockingQueue<>());
    // Dedicated lane for the parked send class ONLY
    // (send_message / create_direct_chat / bot_open_chat /
    // flash_secret_send). Priority ordering cannot preempt a
    // RUNNING task: while both users chatted, get_dialogs_full +
    // history + mark_read_seq + fetch-newer selects (all priority
    // 2-3, 8-25 s read timeouts against a slow server, each with
    // retries re-entering the lane) could occupy all 4 sendPool
    // threads back-to-back, so the actual send_message sat queued
    // behind reads on the clock although it outranked them. Sends
    // now have threads reads can never take.
    private final java.util.concurrent.ThreadPoolExecutor parkedSendPool =
            new java.util.concurrent.ThreadPoolExecutor(2, 2, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.PriorityBlockingQueue<>());
    private final ExecutorService refreshPool =
            Executors.newSingleThreadExecutor();

    private static final class Prioritized implements Runnable,
            Comparable<Prioritized> {
        final int priority; final long seq; final Runnable body;
        private static final java.util.concurrent.atomic.AtomicLong SEQ =
                new java.util.concurrent.atomic.AtomicLong();
        Prioritized(int priority, Runnable body) {
            this.priority = priority; this.body = body;
            this.seq = SEQ.incrementAndGet();
        }
        @Override public void run() { body.run(); }
        @Override public int compareTo(Prioritized other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority
                    : Long.compare(seq, other.seq);
        }
    }

    private static int priorityOf(String label) {
        // Login code start: the user is staring at the phone screen;
        // it must never queue behind background reads (2027-01-02
        // +888 generic error: no session was ever created).
        if ("anon:start_phone_verification".equals(label)) return 0;
        if ("send_message".equals(label)
                || "flash_secret_send".equals(label)) return 0;
        if ("wallet_transfer".equals(label)) return 1;
        if ("wallet_me".equals(label) || "wallet_peer".equals(label)) return 2;
        // Opening a chat outranks a background dialogs reload:
        // history used to queue behind get_dialogs_full (119 KB
        // payload) on the 4-thread priority lane.
        if ("flash_chat_history".equals(label)
                || "flash_history_page".equals(label)
                || "flash_thread_history".equals(label)
                || "flash_saved_history".equals(label)) return 2;
        if ("flash_bootstrap".equals(label)
                || "get_dialogs_full".equals(label)
                || "mark_read_seq".equals(label)
                || "create_direct_chat".equals(label)
                || "bot_open_chat".equals(label)
                || "flash_delete_messages".equals(label)) return 3;
        if ("select:messages".equals(label)
                || "update:messages".equals(label)
                || "update:polls".equals(label)) return 2;
        // Gift catalog/owned rows are the profile Gifts grid and
        // the send sheet: user-visible, tiny, and previously queued
        // sheddable on the general pool behind the whole profile
        // wave, so the grid sat on 3 flicker tiles while the
        // server answered the same query in <1 ms (2026-12-30).
        if ("select:gift_ownership".equals(label)
                || "select:gifts_catalog".equals(label)
                || "flash_gifts_home".equals(label)
                || "flash_gift_collection_memberships".equals(label)
                || "flash_gift_collection_items".equals(label)) return 3;
        // Presence heartbeat must never block user-visible work.
        if ("flash_presence_heartbeat".equals(label)) return 5;
        return 6;
    }

    /**
     * Total deadline + exactly-once delivery for one logical call
     * (all its retries share this wrapper). A lost/coalesced callback
     * can no longer hang a send or a wallet button for an hour: at
     * the deadline the caller gets one FLASH_DEADLINE_EXCEEDED error
     * and any late answer is dropped (server dedup on
     * p_client_msg_id / wallet idempotency key makes the user's
     * retry safe). Logs carry label/account/elapsed only, no args.
     */
    private <T> Callback<T> withDeadline(String label, long deadlineMs,
                                         Callback<T> callback) {
        if (callback == null) return null;
        final java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final long startedAt = System.currentTimeMillis();
        final java.util.concurrent.ScheduledFuture<?> watchdog;
        try {
            watchdog = deadlineScheduler.schedule(() -> {
                if (delivered.compareAndSet(false, true)) {
                    FileLog.e("FlashSupabaseClient " + label
                            + " deadline exceeded account=" + account
                            + " afterMs=" + (System.currentTimeMillis()
                            - startedAt));
                    safeError(callback, -2, "FLASH_DEADLINE_EXCEEDED");
                }
            }, deadlineMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return callback;
        }
        return new Callback<T>() {
            @Override public void onSuccess(T result) {
                if (!delivered.compareAndSet(false, true)) {
                    FileLog.e("FlashSupabaseClient " + label
                            + " late success dropped account=" + account);
                    return;
                }
                watchdog.cancel(false);
                FileLog.d("FlashSupabaseClient " + label + " ok account="
                        + account + " ms=" + (System.currentTimeMillis()
                        - startedAt));
                safeSuccess(callback, result);
            }
            @Override public void onError(int code, String msg) {
                if (!delivered.compareAndSet(false, true)) {
                    FileLog.e("FlashSupabaseClient " + label
                            + " late error dropped account=" + account
                            + " http=" + code);
                    return;
                }
                watchdog.cancel(false);
                FileLog.d("FlashSupabaseClient " + label + " error account="
                        + account + " http=" + code + " ms="
                        + (System.currentTimeMillis() - startedAt));
                safeError(callback, code, msg);
            }
        };
    }
    // ---- Circuit breaker (connectivity round 2026-12-28) ----
    // When Postgres chokes (DB timeout while auth/management still
    // answer 200), every surface retrying on a fixed ladder sustains
    // the choke and the app reads as "no internet": spinners, empty
    // states, late successes dropped past deadline. After 5 straight
    // transport/gateway/5xx/429 outcomes the breaker opens for 15 s
    // (doubling to 60 s): sheddable background work (presence,
    // wallet reads, announcement/config, generic selects/RPCs) fails
    // fast with -3 FLASH_SERVER_BUSY so cached-first surfaces settle
    // and retry on their own capped backoff, while critical work
    // (send, dialogs/bootstrap, history, login, read marks, delete)
    // still goes through as the half-open probe. Any HTTP answer
    // below 500 (even 401/404: PostgREST+DB answered) closes it.
    // Session is never touched by the breaker.
    private final java.util.concurrent.atomic.AtomicInteger
            breakerFailures = new java.util.concurrent.atomic.AtomicInteger();
    private volatile long breakerOpenUntilMs;
    private volatile long breakerOpenMs = 15_000;

    private void breakerSuccess() {
        breakerFailures.set(0);
        breakerOpenUntilMs = 0;
        breakerOpenMs = 15_000;
    }

    private volatile long breakerLastFailureAtMs;

    private void breakerFailure() {
        long now = System.currentTimeMillis();
        // Stale failures do not accumulate forever: a fresh streak
        // is 5 failures with <60 s between them.
        if (now - breakerLastFailureAtMs > 60_000) {
            breakerFailures.set(0);
        }
        breakerLastFailureAtMs = now;
        if (breakerFailures.incrementAndGet() >= 5
                && System.currentTimeMillis() >= breakerOpenUntilMs) {
            breakerOpenUntilMs =
                    System.currentTimeMillis() + breakerOpenMs;
            FileLog.e("FlashSupabaseClient circuit breaker open account="
                    + account + " forMs=" + breakerOpenMs);
            breakerOpenMs = Math.min(breakerOpenMs * 2, 60_000);
        }
    }

    private void breakerNoteHttp(int code) {
        if (code == 429 || code == 408 || code >= 500) breakerFailure();
        else breakerSuccess();
    }

    private long breakerRemainingMs() {
        return Math.max(0,
                breakerOpenUntilMs - System.currentTimeMillis());
    }

    private static boolean breakerCritical(String label) {
        if (label == null) return false;
        switch (label) {
            case "send_message": case "flash_secret_send":
            case "wallet_transfer":
            case "create_direct_chat": case "bot_open_chat":
            case "flash_bootstrap": case "get_dialogs_full":
            case "flash_chat_history": case "flash_history_page":
            case "flash_thread_history": case "flash_saved_history":
            case "mark_read_seq":
            case "mark_read": case "flash_delete_messages":
            case "select:bots": case "select:chats":
            case "select:messages": case "update:messages":
            case "update:polls":
            // User-initiated settings read/write (privacy, notify,
            // global privacy): tiny, and shedding them made the
            // original Privacy screen show its flood alert
            // ("too many requests") for ANY save error while the
            // breaker was open (2026-12-31).
            case "select:user_settings":
            case "upsert:user_settings":
            case "select:gift_ownership":
            case "select:gifts_catalog":
            case "flash_gifts_home":
            case "flash_gift_collection_memberships":
            case "flash_gift_collection_items":
                return true;
            default:
                return label.startsWith("anon:");
        }
    }

    // After a 429/5xx refresh failure, proactive/background refreshes
    // wait at least 30 s instead of hammering the auth endpoint on
    // every startupSync/realtime reconnect/send (which can sustain
    // the very rate limit that is failing them). A user-initiated
    // idempotent send may still force one refresh attempt.
    private volatile long refreshBackoffUntilMs;
    // Refreshes currently inside refreshOnce (holder + queued).
    // A send whose access token is still valid must never park
    // its pool thread on the refresh monitor behind a slow/wedged
    // rotation (DNS hang, process-lock wait): it sends with the
    // valid token and the 401 path refreshes+retries if needed.
    private final java.util.concurrent.atomic.AtomicInteger
            refreshActive = new java.util.concurrent.atomic.AtomicInteger();
    // Last refresh token the server definitively rejected and when.
    // The session is KEPT (see refreshOnce): already_used/invalid_grant
    // is what a rotation race or a process death between server-side
    // rotation and the synchronous save looks like, and wiping the
    // session for it logged the owner out to Welcome with his account
    // blob still on device (2026-12-23 06:01). Re-presenting the same
    // rejected token in a loop can also trip reuse detection, so
    // probes of the same token are spaced out instead.
    private volatile String rejectedRefreshToken;
    private volatile long rejectedRefreshAtMs;
    // Fingerprint (SHA-256, never the token) of a refresh token the
    // server definitively rejected while the access token was already
    // expired. Persisted so cold start routes to the ORIGINAL login
    // screen in the same account slot instead of opening a signed-in
    // shell whose sends/history/stories all fail silently
    // (2026-12-23 22:10). A fresh login replaces the pair and clears it.
    private volatile String sessionDeadFingerprint;
    // When the dead fingerprint was persisted (0 = legacy fingerprint
    // from a build that did not record it). A dead mark is NOT proof
    // of revocation -- a rotation race / lost rotation response looks
    // identical -- so it must never be a one-way door to onboarding:
    // the token is re-probed silently, spaced out, behind the
    // signed-in shell (2026-12-28: Start Messaging after the 13.4.22
    // install although the account/chats/session were on device).
    private volatile long sessionDeadAtMs;
    private volatile long lastDeadProbeAtMs;
    private final java.util.concurrent.atomic.AtomicBoolean
            deadProbeQueued = new java.util.concurrent.atomic.AtomicBoolean();
    // Silent session renewal (2026-12-24 stable-session condition:
    // after one login the session stays like Telegram/WhatsApp --
    // no logout, no stuck skeleton, no red sends because of token
    // expiry/renewal; only the user's own logout, or a genuine
    // server ban/revocation, ends it). A failed refresh therefore
    // RESCHEDULES itself with backoff instead of waiting for some
    // later trigger that may never come, and a successful one arms
    // the next renewal before the access token expires.
    private volatile int refreshRetryAttempt;
    private volatile java.util.concurrent.ScheduledFuture<?> refreshRetryFuture;
    private volatile java.util.concurrent.ScheduledFuture<?> proactiveRefreshFuture;

    private void scheduleRefreshRetry(long delayMs) {
        // A dead fingerprint still schedules: the fire below turns
        // into a spaced silent re-probe instead of giving up forever.
        try {
            java.util.concurrent.ScheduledFuture<?> prev = refreshRetryFuture;
            if (prev != null && !prev.isDone()) return; // one pending retry
            refreshRetryFuture = refreshScheduler.schedule(() -> {
                refreshRetryFuture = null;
                reloadStoredSessionIfNeeded();
                if (isSessionDead()) {
                    probeDeadSession();
                    return;
                }
                if (refreshToken == null) {
                    // Stored session still unreadable (keystore
                    // hiccup): keep probing while it exists on disk.
                    if (store.hasRaw("refresh_token")) {
                        scheduleRefreshRetry(30_000);
                    }
                    return;
                }
                if (accessToken != null
                        && FlashSessionStore.jwtSecondsLeft(accessToken) > 60) {
                    scheduleProactiveRefresh();
                    return;
                }
                refreshOnce(accessToken, true);
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
        }
    }

    private void scheduleProactiveRefresh() {
        try {
            if (accessToken == null || refreshToken == null) return;
            long secondsLeft = FlashSessionStore.jwtSecondsLeft(accessToken);
            // Renew 5 minutes before expiry; clamp so a long-lived
            // token still re-arms after process death via the next
            // foreground ensureFreshSession.
            long delaySec = Math.max(60, Math.min(secondsLeft - 300, 23 * 3600));
            java.util.concurrent.ScheduledFuture<?> prev =
                    proactiveRefreshFuture;
            if (prev != null) prev.cancel(false);
            proactiveRefreshFuture = refreshScheduler.schedule(() -> {
                proactiveRefreshFuture = null;
                ensureFreshSession();
            }, delaySec, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
        }
    }

    private final FlashSessionStore store;
    private volatile String accessToken;
    private volatile String refreshToken;
    private volatile String userId;

    private FlashSupabaseClient(Context context, int account) {
        this.account = clampAccount(account);
        store = new FlashSessionStore(context, storeName(this.account));
        accessToken = store.get("access_token");
        refreshToken = store.get("refresh_token");
        userId = store.get("user_id");
        sessionDeadFingerprint = store.get("session_dead_fingerprint");
        sessionDeadAtMs = parseLong(store.get("session_dead_at_ms"));
        if (userId == null && accessToken != null) {
            // Partial read (one value undecryptable): recover identity
            // from the access token instead of demanding a fresh login
            // while a valid refresh token sits in the store.
            userId = FlashSessionStore.jwtSubject(accessToken);
        }
        // Migrate legacy plaintext values to Keystore ciphertext (and
        // keep the session across the update that introduced this).
        // Only when the WHOLE session read back: saveSession writes
        // nulls as removals, so migrating a partial read (one value
        // undecryptable/type-drifted) would delete the surviving
        // user_id/refresh token and strand a live session at login.
        if (accessToken != null && refreshToken != null && userId != null
                && store.hasLegacyPlaintext("access_token", "refresh_token", "user_id")) {
            saveSession(accessToken, refreshToken, userId);
        }
    }

    public static FlashSupabaseClient get(Context context) {
        int bound = contextAccount();
        if (bound >= 0) return get(context, bound);
        return get(context,
                org.telegram.messenger.UserConfig.selectedAccount);
    }

    public static synchronized FlashSupabaseClient get(Context context,
                                                       int account) {
        int slot = clampAccount(account);
        if (instances[slot] == null) {
            Context ctx = context != null ? context
                    : org.telegram.messenger.ApplicationLoader.applicationContext;
            if (ctx == null) {
                throw new IllegalStateException("no application context yet");
            }
            instances[slot] = new FlashSupabaseClient(
                    ctx.getApplicationContext(), slot);
        }
        return instances[slot];
    }

    /**
     * Move this slot's stored session to another slot (legacy
     * single-session builds stored every login in slot 0's store).
     * Only when the target slot has no session of its own; the
     * source store is cleared after the target commit verifies.
     */
    public synchronized boolean moveSessionTo(
            android.content.Context context, int targetAccount) {
        int target = clampAccount(targetAccount);
        if (target == account || refreshToken == null || userId == null) {
            return false;
        }
        FlashSupabaseClient other = get(context, target);
        if (other.hasSessionTokens() || other.hasStoredSession()) {
            return false;
        }
        String access = accessToken;
        String refresh = refreshToken;
        String uid = userId;
        other.saveSession(access, refresh, uid);
        if (!uid.equals(other.getUserId())) return false;
        clearSession();
        return true;
    }

    /** Existing instance without creating one (push routing, logout). */
    public static synchronized FlashSupabaseClient peek(int account) {
        return instances[clampAccount(account)];
    }

    /** A valid refresh token alone is a live session: the access token
     *  is re-minted automatically, expiry never means "log in again". */
    public boolean isLoggedIn() {
        reloadStoredSessionIfNeeded();
        return !isSessionDead()
                && (accessToken != null || refreshToken != null)
                && userId != null;
    }

    /** True only for a definitively rejected refresh token with no
     *  usable access token left. Transient/network failures never set
     *  this; the account blob and cached data stay untouched. */
    public boolean isSessionDead() {
        String dead = sessionDeadFingerprint;
        if (dead == null) return false;
        if (accessToken != null
                && FlashSessionStore.jwtSecondsLeft(accessToken) > 0) {
            return false;
        }
        return refreshToken == null
                || dead.equals(fingerprint(refreshToken));
    }

    private static String fingerprint(String token) {
        if (token == null) return null;
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256").digest(
                            token.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception e) {
            return null;
        }
    }
    public String getUserId() { return userId; }
    public String getAccessToken() { return accessToken; }
    /** True while any session token exists (access may be expired). */
    public boolean hasSessionTokens() {
        reloadStoredSessionIfNeeded();
        return !isSessionDead()
                && (accessToken != null || refreshToken != null);
    }

    /** True if a session is stored on disk even when it cannot be
     *  decrypted/read right now. Never a logout signal by itself. */
    public boolean hasStoredSession() {
        if (isSessionDead()) return false;
        return hasSessionTokens()
                || store.hasRaw("access_token", "refresh_token", "user_id");
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Registered-account evidence on disk, INCLUDING a session whose
     * refresh token was marked dead. Routing must use this, never
     * hasStoredSession()/hasSessionTokens(): those read false for a
     * dead fingerprint, which is exactly how a signed-in install
     * landed on the Intro/Start Messaging onboarding after an update
     * (access token expired during install + rotation-race rejection
     * = dead mark, account blob and chats still on device). Only an
     * explicit logout / ban clear removes this evidence.
     */
    public boolean hasStoredSessionEvidence() {
        reloadStoredSessionIfNeeded();
        return accessToken != null || refreshToken != null
                || userId != null
                || store.hasRaw("access_token", "refresh_token", "user_id");
    }

    /**
     * Silent re-probe of a dead-marked refresh token, at most once
     * per spacing window. Legacy fingerprints (no dead_at, e.g. the
     * installed 13.4.22 broken state) probe on the first foreground
     * after this fix installs -- self-heal with no number re-entry.
     * Runs on the refresh pool; the signed-in shell stays up either
     * way and a rejection simply re-marks dead and reschedules.
     */
    public void probeDeadSession() {
        if (!isSessionDead()) return;
        if (refreshToken == null) {
            // Dead-marked but currently unreadable (keystore hiccup):
            // keep re-reading on a spacing window, never give up.
            if (store.hasRaw("refresh_token")) {
                scheduleRefreshRetry(30_000);
            }
            return;
        }
        long now = System.currentTimeMillis();
        long earliest = Math.max(sessionDeadAtMs, lastDeadProbeAtMs)
                + 300_000;
        if (sessionDeadAtMs > 0 && now < earliest) {
            scheduleRefreshRetry(Math.max(5_000, earliest - now));
            return;
        }
        if (!deadProbeQueued.compareAndSet(false, true)) return;
        lastDeadProbeAtMs = now;
        final String stale = accessToken;
        try {
            refreshPool.execute(() -> {
              try {
                // Adopt a newer committed pair first; only present
                // our token when the store still holds it.
                if (recoverStoredSession()) return;
                synchronized (FlashSupabaseClient.this) {
                    if (!isSessionDead()) return;
                    // Clear the mark before presenting: if the
                    // process dies mid-probe, the next cold start
                    // still opens the signed-in shell and probes
                    // again instead of onboarding.
                    sessionDeadFingerprint = null;
                    sessionDeadAtMs = 0;
                    rejectedRefreshToken = null;
                    rejectedRefreshAtMs = 0;
                    refreshBackoffUntilMs = 0;
                    java.util.Map<String, String> cleared =
                            new java.util.LinkedHashMap<>();
                    cleared.put("session_dead_fingerprint", null);
                    cleared.put("session_dead_at_ms", null);
                    store.putAll(cleared);
                }
                refreshOnce(stale, true);
              } finally {
                deadProbeQueued.set(false);
              }
            });
        } catch (Throwable e) {
            deadProbeQueued.set(false);
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    /**
     * The constructor reads the store exactly once; a keystore/decrypt
     * hiccup at cold start therefore used to strand a live stored
     * session as "logged out" for the whole process (Welcome routing,
     * anonymous sends) although nothing was ever wiped. Re-read and
     * adopt whenever memory is missing pieces the store still holds.
     * A genuinely cleared store adopts nothing.
     */
    public synchronized void reloadStoredSessionIfNeeded() {
        if (accessToken != null && refreshToken != null && userId != null) {
            return;
        }
        String storedAccess = store.get("access_token");
        String storedRefresh = store.get("refresh_token");
        String storedUser = store.get("user_id");
        if (storedRefresh != null && !storedRefresh.equals(refreshToken)) {
            // Newer/different stored pair wins as a whole.
            accessToken = storedAccess;
            refreshToken = storedRefresh;
            String storedDead = store.get("session_dead_fingerprint");
            sessionDeadFingerprint = storedDead != null
                    && storedDead.equals(fingerprint(storedRefresh))
                    ? storedDead : null;
            sessionDeadAtMs = sessionDeadFingerprint != null
                    ? parseLong(store.get("session_dead_at_ms")) : 0;
            userId = storedUser != null ? storedUser
                    : FlashSessionStore.jwtSubject(storedAccess);
            return;
        }
        if (accessToken == null && storedAccess != null) {
            accessToken = storedAccess;
        }
        if (refreshToken == null && storedRefresh != null) {
            refreshToken = storedRefresh;
        }
        if (userId == null) {
            userId = storedUser != null ? storedUser
                    : FlashSessionStore.jwtSubject(accessToken);
        }
    }

    /**
     * Silent recovery from a dead-session fingerprint: re-read the
     * store fresh and adopt a newer committed pair (rotation by
     * another process sharing this store, or a fresh login in the
     * same slot). Returns true when a live session is present
     * afterwards. Never clears anything, never presents UI: the
     * caller keeps the signed-in shell either way.
     */
    public synchronized boolean recoverStoredSession() {
        String storedRefresh = store.getFresh("refresh_token");
        if (storedRefresh != null && !storedRefresh.equals(refreshToken)) {
            String storedAccess = store.getFresh("access_token");
            String storedUser = store.getFresh("user_id");
            if (storedUser == null && storedAccess != null) {
                storedUser = FlashSessionStore.jwtSubject(storedAccess);
            }
            accessToken = storedAccess;
            refreshToken = storedRefresh;
            String storedDead = store.getFresh("session_dead_fingerprint");
            sessionDeadFingerprint = storedDead != null
                    && storedDead.equals(fingerprint(storedRefresh))
                    ? storedDead : null;
            sessionDeadAtMs = sessionDeadFingerprint != null
                    ? parseLong(store.getFresh("session_dead_at_ms")) : 0;
            if (storedUser != null) userId = storedUser;
            rejectedRefreshToken = null;
            rejectedRefreshAtMs = 0;
            refreshBackoffUntilMs = 0;
            FileLog.e("FlashSupabaseClient recovered newer stored"
                    + " session account=" + account);
        }
        return !isSessionDead()
                && (accessToken != null || refreshToken != null);
    }

    // Synchronized with refreshOnce: its store re-read/adopt must
    // never interleave with a login saving a fresh pair.
    synchronized void saveSession(String access, String refresh, String uid) {
        store.acquireProcessLock();
        try {
            saveSessionLocked(access, refresh, uid);
        } finally {
            store.releaseProcessLock();
        }
        refreshRetryAttempt = 0;
        scheduleProactiveRefresh();
        if (refresh != null
                && !refresh.equals(store.getFresh("refresh_token"))) {
            // Commit/encrypt failed: in-memory session is live but a
            // kill now would strand the superseded pair. Retry the
            // synchronous save shortly while tokens still match.
            try {
                refreshScheduler.schedule(() -> {
                    if (refresh.equals(refreshToken)
                            && uid != null && uid.equals(userId)) {
                        saveSession(access, refresh, uid);
                    }
                }, 5_000, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        }
    }

    private synchronized void saveSessionLocked(String access, String refresh,
                                                String uid) {
        accessToken = access; refreshToken = refresh; userId = uid;
        rejectedRefreshToken = null;
        rejectedRefreshAtMs = 0;
        refreshBackoffUntilMs = 0;
        sessionDeadFingerprint = null;
        sessionDeadAtMs = 0;
        java.util.Map<String, String> session = new java.util.LinkedHashMap<>();
        session.put("access_token", access);
        session.put("refresh_token", refresh);
        session.put("user_id", uid);
        session.put("session_dead_fingerprint", null);
        session.put("session_dead_at_ms", null);
        // Synchronous commit + read-back verify: rotation revokes the
        // old refresh token server-side, so the new pair must be on
        // disk before use. A silent commit/encrypt failure used to
        // leave the previous (dead) pair behind after process death.
        // Verify against the file on disk, not this process's
        // SharedPreferences cache: a cache-only read-back can pass
        // while the commit never landed, and the next relaunch then
        // presents the superseded pair and asks for the number again.
        boolean saved = store.putAll(session)
                && refresh != null
                && refresh.equals(store.getFresh("refresh_token"))
                && access != null
                && access.equals(store.getFresh("access_token"));
        if (!saved) {
            saved = store.putAll(session)
                    && refresh != null
                    && refresh.equals(store.getFresh("refresh_token"));
            FileLog.e("FlashSupabaseClient session save verify "
                    + (saved ? "recovered on retry" : "FAILED; "
                    + "in-memory session kept, will retry on refresh"));
        }
    }

    /** Clear only if the stored session is still the one the
     *  caller meant to end (logout race: a fresh login into the
     *  same slot must never be wiped by the previous logout's
     *  late callback). */
    public synchronized void clearSessionIfMatches(String uid,
                                                   String access) {
        if (uid != null && uid.equals(userId)
                && access != null && access.equals(accessToken)) {
            clearSession();
        }
    }

    public synchronized void clearSession() {
        store.acquireProcessLock();
        try {
            clearSessionLocked();
        } finally {
            store.releaseProcessLock();
        }
    }

    private synchronized void clearSessionLocked() {
        accessToken = refreshToken = userId = null;
        rejectedRefreshToken = null;
        rejectedRefreshAtMs = 0;
        refreshBackoffUntilMs = 0;
        sessionDeadFingerprint = null;
        sessionDeadAtMs = 0;
        store.clear("access_token", "refresh_token", "user_id",
                "session_dead_fingerprint", "session_dead_at_ms");
    }

    /**
     * Proactively refresh when the access token is expired or about to
     * expire (reopen/restart/update, realtime reconnect). No-op when
     * fresh or logged out; a transient failure keeps the session and
     * the next 401 retries the refresh once.
     */
    public void ensureFreshSession() {
        reloadStoredSessionIfNeeded();
        if (isSessionDead()) {
            // A dead fingerprint must not be a one-way door: another
            // process/variant may have rotated and committed a newer
            // pair to this store after the rejection that marked us
            // dead -- adopt it silently. If the store still holds
            // the rejected token, re-probe that token itself on the
            // spacing window (rotation race / lost response heals
            // with no number re-entry); the signed-in shell and
            // cached data stay up either way, never onboarding.
            if (!recoverStoredSession()) {
                probeDeadSession();
                return;
            }
        }
        if (refreshToken == null) {
            // Session exists on disk but could not be read right now
            // (keystore/decrypt hiccup at cold start): keep retrying
            // the read+refresh silently instead of stranding a live
            // session as a signed-in shell with failing sends.
            if (store.hasRaw("refresh_token")) scheduleRefreshRetry(5_000);
            return;
        }
        if (accessToken != null
                && FlashSessionStore.jwtSecondsLeft(accessToken) > 60) {
            scheduleProactiveRefresh();
            return;
        }
        final String stale = accessToken;
        try {
            refreshPool.execute(() -> refreshOnce(stale, false));
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Pool unavailable: session kept, next 401 retries refresh.
        }
    }

    /** Generic JSON request. path is absolute URL. body may be null. */
    public void request(String method, String url, JSONObject body, boolean auth,
                        Callback<JSONObject> callback) {
        request(method, url, body, auth,
                withDeadline("request", 45_000, callback), false);
    }

    private void request(String method, String url, JSONObject body, boolean auth,
                         Callback<JSONObject> callback, boolean retried) {
        try {
        pool.execute(() -> {
            String sentToken = accessToken;
            try {
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth);
                FlashConnection.onHttpReached(account);
                breakerSuccess();
                safeSuccess(callback, text == null || text.isEmpty()
                        ? new JSONObject() : stripNulls(new JSONObject(text)));
            } catch (HttpError e) {
                reportHttp(e.code);
                breakerNoteHttp(e.code);
                // Expired access token: refresh (rotating) and retry the
                // SAME request exactly once. Never loop, never log out.
                if (e.code == 401 && auth && !retried
                        && refreshToken != null && refreshOnce(sentToken, false)) {
                    request(method, url, body, auth, callback, true);
                } else {
                    safeError(callback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure(account);
                breakerFailure();
                safeError(callback, -1, String.valueOf(e.getMessage()));
            }
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            safeError(callback, -3, "FLASH_SERVER_BUSY");
        }
    }

    // Any HTTP status means our server was reached (header: Connected);
    // gateway statuses mean it effectively was not.
    private void reportHttp(int code) {
        if (code == 502 || code == 503 || code == 504) {
            FlashConnection.onTransportFailure(account);
        } else {
            FlashConnection.onHttpReached(account);
        }
    }

    /**
     * Fire-and-forget request carrying an explicitly captured access
     * token. Used by explicit logout: the local session is cleared
     * synchronously first (the account must disappear from the
     * device at once, online or not), then the server session is
     * revoked with the captured token. Previously the local clear
     * waited for this request's callback, so with broken/slow
     * network the stored session survived, restoreSessionOnColdStart
     * resurrected the account, and the user found the logged-out
     * account still present (2026-12-26).
     */
    public void requestWithToken(String method, String url, JSONObject body,
                                 String token) {
        if (token == null) return;
        pool.execute(() -> {
            try {
                rawRequest(method, url,
                        body == null ? null
                                : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", true, token);
            } catch (Exception ignored) {
                // Local session is already gone; a failed revoke only
                // leaves the server session to expire on its own.
            }
        });
    }

    /** Same as request() but the response is a JSON array (PostgREST lists). */
    public void requestArray(String method, String url, JSONObject body,
                             Callback<JSONArray> callback) {
        requestArray(method, url, body, true, callback);
    }

    public void requestArray(String method, String url, JSONObject body, boolean auth,
                             Callback<JSONArray> callback) {
        requestArray(method, url, body, auth, callback, false, 1,
                "requestArray", System.currentTimeMillis() + 45_000, 0);
    }

    private static boolean isTransientCode(int code) {
        return isTransientCode(code, null);
    }

    private static boolean isTransientCode(int code, String label) {
        return isTransientCode(code, label, null);
    }

    private static boolean isTransientCode(int code, String label,
                                           String msg) {
        if (code == -1 || code == 429
                || code == 502 || code == 503 || code == 504) {
            return true;
        }
        // Lock/pool contention surfaces as 400/409 with a Postgres
        // or PostgREST code in the body, not only as 500/503: a
        // BotFather send whose trigger queues behind a saturated
        // pool (57014 statement timeout, 55P03 lock_not_available,
        // 40P01 deadlock, PGRST003 pool timeout) is transient, and
        // a duplicate-key 409 on the resolve RPCs is the dedup
        // race, not the bot-peer FK refusal (which stays a
        // fallback to the bots lookup). Deterministic guard
        // refusals carry none of these markers.
        String m = msg == null ? "" : msg;
        boolean parkedLabel = "send_message".equals(label)
                || "create_direct_chat".equals(label)
                || "bot_open_chat".equals(label)
                || "flash_secret_send".equals(label);
        if (parkedLabel && (m.contains("57014")
                || m.contains("canceling statement")
                || m.contains("55P03")
                || m.contains("lock_not_available")
                || m.contains("40P01")
                || m.contains("deadlock")
                || m.contains("PGRST003"))) {
            return true;
        }
        if (code == 409 && ("create_direct_chat".equals(label)
                || "bot_open_chat".equals(label))
                && (m.contains("duplicate key")
                || m.contains("23505"))) {
            return true;
        }
        // PostgREST surfaces a statement timeout / serialization
        // failure as 500 (57014/40001), a gateway timeout as 408 and
        // a dedup-index race as 409. Guard refusals raise plpgsql
        // exceptions, which PostgREST maps to 400 -- never 500 -- so
        // retrying 500/408/409 cannot mask a real refusal. The
        // send-path RPCs are idempotent (send_message dedups on
        // p_client_msg_id, create_direct_chat/bot_open_chat return
        // the existing chat), and a rich/long payload is exactly
        // what times out on a slow server: previously that first
        // 500 turned the bubble red with no retry at all.
        // 409 is transient ONLY for send_message (dedup-index race).
        // For create_direct_chat/bot_open_chat a 409 is the
        // deterministic chat_members->profiles FK violation when the
        // peer is a bot whose username cache is cold: retrying it
        // for the whole 45 s ladder kept /newbot on the clock and
        // then surfaced PEER_ID_INVALID instead of falling through
        // to the bots lookup immediately (2026-12-30 video).
        if (code == 409) {
            return "send_message".equals(label);
        }
        if ((code == 500 || code == 408)
                && ("send_message".equals(label)
                || "create_direct_chat".equals(label)
                || "bot_open_chat".equals(label)
                || "flash_secret_send".equals(label)
                || (label != null && (label.startsWith("select:")
                || label.startsWith("update:"))))) {
            return true;
        }
        // History reads are idempotent too: one bounded retry beats
        // a stuck spinner.
        return code == 500 && ("flash_chat_history".equals(label)
                || "flash_history_page".equals(label)
                || "flash_thread_history".equals(label)
                || "flash_saved_history".equals(label));
    }

    private static String truncateForLog(String msg) {
        if (msg == null) return "";
        return msg.length() > 300 ? msg.substring(0, 300) : msg;
    }

    /**
     * transientRetriesLeft > 0 marks an IDEMPOTENT call (send_message /
     * create_direct_chat / bot_open_chat: the server dedups on
     * p_client_msg_id / the peer pair, so re-sending the same request
     * can never duplicate a message or a chat). Such calls retry a
     * transport failure / 429 / gateway status twice (1 s, then 3 s)
     * instead of turning one network hiccup into a red send error,
     * pre-refresh an expiring session, and never go out anonymously.
     * Every other call keeps the old exactly-once behaviour.
     */
    private void requestArray(String method, String url, JSONObject body, boolean auth,
                              Callback<JSONArray> callback, boolean retried,
                              int transientRetriesLeft, String label,
                              long deadlineAtMs, int retryIndex) {
        // Circuit breaker: shed sheddable work fast while the server
        // is choking; critical work proceeds as the half-open probe.
        if (retryIndex == 0 && !retried && !breakerCritical(label)
                && breakerRemainingMs() > 0) {
            safeError(callback, -3, "FLASH_SERVER_BUSY");
            return;
        }
        // Coalesce identical in-flight GETs and identical retryable
        // read RPCs (bootstrap/dialogs/history/wallet_me fired by
        // several surfaces at once used to each hit a choking DB).
        // Waiters get the same parsed rows; callers treat results
        // as read-only (deep copy per waiter below).
        boolean dedupReadRpc = "flash_bootstrap".equals(label)
                || "get_dialogs_full".equals(label)
                || "flash_chat_history".equals(label)
                || "flash_history_page".equals(label)
                || "flash_thread_history".equals(label)
                || "flash_saved_history".equals(label)
                || "wallet_me".equals(label);
        final String dedupKey = callback != null && !retried
                && retryIndex == 0
                && (("GET".equals(method) && body == null) || dedupReadRpc)
                ? label + "|" + url + "|" + auth + "|" + accessToken
                        + "|" + (body == null ? "" : body.toString())
                : null;
        if (dedupKey != null) {
            final DedupEntry dedupEntry;
            synchronized (inFlightGets) {
                DedupEntry existing = inFlightGets.get(dedupKey);
                if (existing != null
                        && System.currentTimeMillis()
                                - existing.startedAtMs < 35_000) {
                    existing.waiters.add(callback);
                    return;
                }
                // No entry, or a wedged entry past every caller
                // deadline: start fresh instead of coalescing
                // onto a request that will never answer.
                dedupEntry = new DedupEntry();
                dedupEntry.waiters.add(callback);
                inFlightGets.put(dedupKey, dedupEntry);
            }
            final Callback<JSONArray> original = callback;
            callback = new Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    for (Callback<JSONArray> waiter
                            : drainDedup(dedupKey, dedupEntry,
                                    original)) {
                        // Deep copy per waiter: some callers mutate
                        // row JSON (media kind heals etc.).
                        JSONArray copy = rows;
                        try {
                            copy = new JSONArray(rows.toString());
                        } catch (Exception ignored) {}
                        safeSuccess(waiter, copy);
                    }
                }
                @Override public void onError(int code, String msg) {
                    for (Callback<JSONArray> waiter
                            : drainDedup(dedupKey, dedupEntry,
                                    original)) {
                        safeError(waiter, code, msg);
                    }
                }
            };
        }
        final Callback<JSONArray> effectiveCallback = callback;
        Runnable task = () -> {
            // Queued past the caller deadline (or breaker opened
            // while queued, sheddable): never spend a recovering
            // server on an answer that would be dropped as late.
            if (deadlineAtMs > 0
                    && System.currentTimeMillis() > deadlineAtMs) {
                safeError(effectiveCallback, -2,
                        "FLASH_DEADLINE_EXCEEDED");
                return;
            }
            if (!breakerCritical(label) && breakerRemainingMs() > 0) {
                safeError(effectiveCallback, -3, "FLASH_SERVER_BUSY");
                return;
            }
            if (auth && transientRetriesLeft > 0) {
                // Idempotent send path, already off the UI thread.
                // Never send anonymously: with no tokens at all the
                // publishable-key Bearer only earns a server
                // 'not authenticated' red error; fail fast with the
                // original AUTH_KEY_UNREGISTERED instead.
                if (accessToken == null && refreshToken == null) {
                    // Parked send class (send_message / resolve):
                    // no session right now is not a permanent
                    // refusal of THIS message. The original unsent
                    // queue keeps the bubble in "sending" across a
                    // re-login; erroring here turned it red and
                    // excluded it from that queue forever. Park
                    // and retry: a fresh login in this account
                    // slot replaces the tokens and the next
                    // attempt sends with the same client_msg_id.
                    if (transientRetriesLeft > 1) {
                        scheduleTransientRetry(method, url, body,
                                effectiveCallback, transientRetriesLeft,
                                label, 401, "session pending",
                                deadlineAtMs, retryIndex);
                    } else {
                        FileLog.e("FlashSupabaseClient " + label
                                + " aborted: no session tokens");
                        safeError(effectiveCallback, 401,
                                "not authenticated");
                    }
                    return;
                }
                // Fresh session BEFORE the send when the access token
                // is gone or expiring within 60 s, instead of eating
                // a 401 round-trip on the user's message. A still-valid
                // token respects the refresh backoff; an expired/absent
                // one forces a single attempt (the send cannot succeed
                // without it).
                if (refreshToken != null && (accessToken == null
                        || FlashSessionStore.jwtSecondsLeft(accessToken) <= 60)) {
                    boolean stillValid = accessToken != null
                            && FlashSessionStore.jwtSecondsLeft(accessToken) > 0;
                    boolean readRpc = "flash_bootstrap".equals(label)
                            || "get_dialogs_full".equals(label)
                            || "flash_chat_history".equals(label)
                            || "flash_history_page".equals(label)
                            || "flash_thread_history".equals(label)
                            || "flash_saved_history".equals(label);
                    if (stillValid && (readRpc
                            || refreshActive.get() > 0)) {
                        // Paint/send first: a still-valid token
                        // serves this request now; renewal runs in
                        // parallel instead of serialising behind a
                        // refresh round trip (slow Connecting /
                        // skeleton on reopen, 2026-12-24). For sends
                        // this also means a slow/wedged rotation
                        // already in flight can never park the
                        // parked-send pool thread on the refresh
                        // monitor while the bubble sits on the
                        // clock. A 401 still refreshes and retries
                        // once below.
                        if (refreshActive.get() == 0) {
                            ensureFreshSession();
                        }
                    } else {
                    refreshOnce(accessToken, !stillValid);
                    if (accessToken == null && refreshToken == null) {
                        safeError(effectiveCallback, 401,
                                "not authenticated");
                        return;
                    }
                    if (accessToken == null && refreshToken != null) {
                        // Refresh failed transiently and there is no
                        // access token to send with: retry the whole
                        // idempotent call after backoff rather than
                        // sending anonymously.
                        if (transientRetriesLeft > 1) {
                            scheduleTransientRetry(method, url, body,
                                    effectiveCallback, transientRetriesLeft,
                                    label, 401, "refresh pending",
                                    deadlineAtMs, retryIndex);
                        } else {
                            safeError(effectiveCallback, 401,
                                    "not authenticated");
                        }
                        return;
                    }
                    }
                }
            }
            String sentToken = accessToken;
            try {
                // Read timeout fits the retry ladder inside the
                // caller deadline (history 3x5s, dialogs/bootstrap
                // 4x8s, wallet 1x8s); a 12 s read x attempts used
                // to finish after the deadline, so the late success
                // was dropped and surfaces retried into the choke.
                // Parked send class gets 25 s: the BotFather
                // trigger runs inside the send transaction, and
                // abandoning at 12 s while that transaction is
                // still committing makes the retry queue on the
                // dedup index/row lock of its own first attempt.
                int readMs = "send_message".equals(label)
                        || "create_direct_chat".equals(label)
                        || "bot_open_chat".equals(label)
                        || "flash_secret_send".equals(label) ? 25_000
                        : "select:gift_ownership".equals(label)
                        || "select:gifts_catalog".equals(label)
                        || "flash_gifts_home".equals(label) ? 5_000
                        : "flash_chat_history".equals(label)
                        || "flash_history_page".equals(label)
                        || "flash_thread_history".equals(label)
                        || "flash_saved_history".equals(label) ? 5_000
                        : "flash_bootstrap".equals(label)
                        || "get_dialogs_full".equals(label)
                        || "wallet_me".equals(label)
                        || "wallet_peer".equals(label)
                        || "wallet_history".equals(label) ? 8_000
                        : 12_000;
                if (deadlineAtMs > 0) {
                    long left = deadlineAtMs
                            - System.currentTimeMillis();
                    readMs = (int) Math.max(2_000,
                            Math.min(readMs, left));
                }
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth, null, readMs);
                FlashConnection.onHttpReached(account);
                breakerSuccess();
                if (text == null || text.isEmpty()) {
                    safeSuccess(effectiveCallback, new JSONArray());
                } else {
                    String t = text.trim();
                    // PostgREST: table/RPC-table = array, composite RPC = object,
                    // scalar RPC (uuid/void) = JSON string/number. Wrap non-arrays.
                    safeSuccess(effectiveCallback, stripNulls(t.startsWith("[") ? new JSONArray(t)
                            : new JSONArray().put(t.startsWith("{") ? new JSONObject(t) : t)));
                }
            } catch (HttpError e) {
                reportHttp(e.code);
                breakerNoteHttp(e.code);
                if (auth && e.code == 401 && !retried
                        && refreshToken != null) {
                    boolean refreshed = refreshOnce(sentToken,
                            transientRetriesLeft > 0);
                    if (refreshed) {
                        requestArray(method, url, body, true,
                                effectiveCallback, true,
                                transientRetriesLeft, label,
                                deadlineAtMs, retryIndex);
                        return;
                    }
                    if (transientRetriesLeft > 1 && refreshToken != null) {
                        // Transient refresh failure (429/5xx/network):
                        // session kept; retry the whole idempotent
                        // call after backoff (dedup makes it safe)
                        // instead of sleeping on a pool thread.
                        scheduleTransientRetry(method, url, body,
                                effectiveCallback, transientRetriesLeft,
                                label, e.code, e.getMessage(),
                                deadlineAtMs, retryIndex);
                        return;
                    }
                }
                if (transientRetriesLeft > 1
                        && isTransientCode(e.code, label, e.getMessage())) {
                    scheduleTransientRetry(method, url, body,
                            effectiveCallback, transientRetriesLeft,
                            label, e.code, e.getMessage(),
                            deadlineAtMs, retryIndex);
                } else {
                    if (transientRetriesLeft > 0) {
                        FileLog.e("FlashSupabaseClient " + label
                                + " failed http=" + e.code + " "
                                + truncateForLog(e.getMessage()));
                    }
                    safeError(effectiveCallback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure(account);
                breakerFailure();
                if (transientRetriesLeft > 1) {
                    scheduleTransientRetry(method, url, body,
                            effectiveCallback, transientRetriesLeft,
                            label, -1, String.valueOf(e.getMessage()),
                            deadlineAtMs, retryIndex);
                } else {
                    if (transientRetriesLeft > 0) {
                        FileLog.e("FlashSupabaseClient " + label
                                + " transport failed "
                                + truncateForLog(String.valueOf(
                                        e.getMessage())));
                    }
                    safeError(effectiveCallback, -1,
                            String.valueOf(e.getMessage()));
                }
            }
        };
        try {
            if ("send_message".equals(label)
                    || "create_direct_chat".equals(label)
                    || "bot_open_chat".equals(label)
                    || "flash_secret_send".equals(label)) {
                parkedSendPool.execute(
                        new Prioritized(priorityOf(label), task));
            } else if (label != null && priorityOf(label) <= 3) {
                sendPool.execute(new Prioritized(priorityOf(label), task));
            } else {
                pool.execute(task);
            }
        } catch (java.util.concurrent.RejectedExecutionException e) {
            if (("send_message".equals(label)
                    || "create_direct_chat".equals(label)
                    || "bot_open_chat".equals(label)
                    || "flash_secret_send".equals(label)
                    || "select:gift_ownership".equals(label)
                    || "select:gifts_catalog".equals(label))
                    && transientRetriesLeft > 1) {
                // Queue-full is transient: keep the bubble pending
                // and retry, never an instant red send.
                scheduleTransientRetry(method, url, body,
                        effectiveCallback, transientRetriesLeft,
                        label, -3, "FLASH_SERVER_BUSY",
                        deadlineAtMs, retryIndex);
            } else {
                safeError(effectiveCallback, -3, "FLASH_SERVER_BUSY");
            }
        }
    }

    // transientRetriesLeft counts attempts including the current one
    // (3 = first try + 2 retries). Delays: 1 s before retry 1,
    // 3 s before retry 2.
    private void scheduleTransientRetry(String method, String url,
                                        JSONObject body,
                                        Callback<JSONArray> callback,
                                        int transientRetriesLeft,
                                        String label, int code, String msg,
                                        long deadlineAtMs, int retryIndex) {
        // Ladder by retry INDEX, not attempts-left: the old
        // remaining-based ladder gave a 3-attempt history read
        // 8 s + 15 s delays, blowing its 20 s deadline before the
        // last attempt even started. 0.5/1.5/4/8/15 s with 50-100%
        // jitter so surfaces/accounts do not retry in lockstep
        // into a recovering server.
        long delayMs = retryIndex <= 0 ? 500
                : retryIndex == 1 ? 1500
                : retryIndex == 2 ? 4000
                : retryIndex == 3 ? 8000 : 15000;
        if ("send_message".equals(label)
                || "create_direct_chat".equals(label)
                || "bot_open_chat".equals(label)
                || "flash_secret_send".equals(label)) {
            // Parked send class: capped 30 s spacing forever,
            // same p_client_msg_id on every attempt = no
            // duplicates. There is no deadline error for this
            // class (see rpc()): a transient failure must never
            // become a red bubble, because the original marks
            // ANY error callback SEND_ERROR and its unsent
            // queue then excludes the message permanently.
            // Spacing is wider than the generic ladder: an
            // attempt that just burned a 25 s read timeout
            // against a choking pool must not re-enter 0.5 s
            // later from every pending bubble at once.
            delayMs = retryIndex <= 0 ? 1000
                    : retryIndex == 1 ? 3000
                    : retryIndex == 2 ? 8000
                    : retryIndex == 3 ? 15000 : 30000;
        }
        if (label != null && (label.startsWith("select:")
                || label.startsWith("update:"))) {
            delayMs = retryIndex <= 0 ? 500 : 1500;
        }
        if (code == 429) {
            delayMs = Math.max(delayMs, 4000);
        }
        // Breaker open: wait it out (capped) instead of hammering.
        long breakerLeft = breakerRemainingMs();
        if (breakerLeft > 0) {
            delayMs = Math.max(delayMs, Math.min(breakerLeft, 20_000));
        }
        delayMs = delayMs / 2 + java.util.concurrent.ThreadLocalRandom
                .current().nextLong(delayMs / 2 + 1);
        // Never schedule an attempt that cannot answer before the
        // caller deadline: its late success would be dropped and
        // the request would only add load. Fail now; the surface's
        // own capped retry / unsent queue heals later.
        if (deadlineAtMs > 0 && System.currentTimeMillis() + delayMs
                + 2_000 > deadlineAtMs) {
            safeError(callback, code, msg);
            return;
        }
        FileLog.e("FlashSupabaseClient " + label + " transient http="
                + code + " " + truncateForLog(msg)
                + "; retrying in " + delayMs + "ms");
        try {
            retryScheduler.schedule(() -> requestArray(method, url, body,
                    true, callback, false, transientRetriesLeft - 1,
                    label, deadlineAtMs, retryIndex + 1),
                    delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            safeError(callback, code, msg);
        }
    }

    private java.util.List<Callback<JSONArray>> drainDedup(
            String key, DedupEntry entry,
            Callback<JSONArray> fallback) {
        java.util.List<Callback<JSONArray>> waiters;
        synchronized (inFlightGets) {
            // Identity check: a wedged entry replaced after 35 s
            // must not remove (and steal the waiters of) its
            // replacement when it finally answers.
            if (inFlightGets.get(key) == entry) {
                inFlightGets.remove(key);
            }
            waiters = new java.util.ArrayList<>(entry.waiters);
        }
        if (waiters.isEmpty()) {
            waiters.add(fallback);
        }
        return waiters;
    }

    static final class HttpError extends Exception {
        final int code;
        HttpError(int code, String message) { super(message); this.code = code; }
    }

    /** Read a whole response body as UTF-8 without line scanning:
     *  PostgREST JSON is one huge line, so BufferedReader.readLine
     *  + StringBuilder appends were pure overhead on every
     *  dialogs/history payload. Fully draining also keeps the
     *  connection reusable (keep-alive). */
    private static String readBodyText(HttpURLConnection conn, int code)
            throws Exception {
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        if (in == null) return "";
        if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new java.util.zip.GZIPInputStream(in);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int read;
        try (InputStream body = in) {
            while ((read = body.read(buf)) > 0) out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /** Blocking raw request; call only off the UI thread. Returns body text. */
    String rawRequest(String method, String url, byte[] body, String contentType,
                      boolean auth) throws Exception {
        return rawRequest(method, url, body, contentType, auth, null);
    }

    String rawRequest(String method, String url, byte[] body, String contentType,
                      boolean auth, String explicitToken) throws Exception {
        return rawRequest(method, url, body, contentType, auth,
                explicitToken, 12_000);
    }

    String rawRequest(String method, String url, byte[] body, String contentType,
                      boolean auth, String explicitToken, int readTimeoutMs)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        // Fail fast enough that a dead route surfaces as Connecting
        // and retries, instead of a 15 s + 30 s silent stall per
        // request on mobile data. Keep-alive reuses the TLS session
        // across the parallel startup requests.
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        // External media (searched GIFs) must not receive our Supabase
        // headers: only our own storage/API hosts get them.
        if (auth || url.startsWith(FlashServerConfig.STORAGE_URL)
                || url.startsWith(FlashServerConfig.SUPABASE_URL)) {
            conn.setRequestProperty("apikey",
                    FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
            conn.setRequestProperty("Authorization", "Bearer "
                    + (explicitToken != null ? explicitToken
                       : auth && accessToken != null ? accessToken
                       : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("Prefer", "return=representation");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        String text = readBodyText(conn, code);
        if (code < 200 || code >= 300) throw new HttpError(code, text);
        return text;
    }

    /**
     * Single-flight refresh-token rotation. Concurrent 401s queue here;
     * the first rotates and commits the new pair, the rest see the
     * access token already changed and reuse it instead of presenting
     * the same refresh token twice (reuse can revoke the whole session
     * family server-side). Returns true when a fresh access token is
     * ready. A definitive server rejection (revoked / force-logged-out
     * / banned) clears the session — that, explicit logout, and
     * permission removal are the only ways a session ends. A network
     * or 5xx failure keeps the session untouched for the next attempt.
     */
    private boolean refreshOnce(String staleAccessToken,
                                boolean force) {
        refreshActive.incrementAndGet();
        try {
            return refreshOnceSync(staleAccessToken, force);
        } finally {
            refreshActive.decrementAndGet();
        }
    }

    private synchronized boolean refreshOnceSync(String staleAccessToken,
                                             boolean force) {
        // Cross-process single-flight: only one process rotates the
        // refresh token at a time; the others adopt the committed
        // pair from disk instead of presenting a superseded token.
        boolean lockHeld = store.acquireProcessLock();
        try {
            if (!lockHeld) {
                // Another process is rotating right now. Adopt its
                // committed pair if it landed; otherwise retry
                // shortly. NEVER present our possibly-superseded
                // token without the lock (reuse can revoke the
                // whole session family = forced login).
                String storedRefresh = store.getFresh("refresh_token");
                if (storedRefresh != null
                        && !storedRefresh.equals(refreshToken)) {
                    return refreshOnceLocked(staleAccessToken, force);
                }
                FileLog.e("FlashSupabaseClient refresh deferred:"
                        + " process lock busy account=" + account);
                scheduleRefreshRetry(5_000);
                return accessToken != null
                        && FlashSessionStore.jwtSecondsLeft(accessToken) > 0;
            }
            return refreshOnceLocked(staleAccessToken, force);
        } finally {
            store.releaseProcessLock();
        }
    }

    private synchronized boolean refreshOnceLocked(String staleAccessToken,
                                                   boolean force) {
        // Another process/variant sharing this store may have rotated
        // and saved a newer session while this process held the old
        // pair in memory. Adopt the stored pair instead of presenting
        // the superseded refresh token (which the server then rejects
        // as already-used and the old code wiped the session for).
        String storedRefresh = store.getFresh("refresh_token");
        if (storedRefresh != null && !storedRefresh.equals(refreshToken)) {
            String storedAccess = store.getFresh("access_token");
            String storedUser = store.getFresh("user_id");
            if (storedUser == null && storedAccess != null) {
                storedUser = FlashSessionStore.jwtSubject(storedAccess);
            }
            accessToken = storedAccess;
            refreshToken = storedRefresh;
            String storedDead = store.getFresh("session_dead_fingerprint");
            sessionDeadFingerprint = storedDead != null
                    && storedDead.equals(fingerprint(storedRefresh))
                    ? storedDead : null;
            sessionDeadAtMs = sessionDeadFingerprint != null
                    ? parseLong(store.getFresh("session_dead_at_ms")) : 0;
            if (storedUser != null) userId = storedUser;
            FileLog.e("FlashSupabaseClient adopted newer stored session");
            if (accessToken != null
                    && FlashSessionStore.jwtSecondsLeft(accessToken) > 60) {
                refreshBackoffUntilMs = 0;
                return true;
            }
        }
        if (refreshToken == null || isSessionDead()) return false;
        if (staleAccessToken != null && !staleAccessToken.equals(accessToken)
                && accessToken != null
                && FlashSessionStore.jwtSecondsLeft(accessToken) > 0) {
            return true; // another thread already refreshed
        }
        if (!force && System.currentTimeMillis() < refreshBackoffUntilMs) {
            return false; // recent 429/5xx: do not hammer auth
        }
        if (refreshToken.equals(rejectedRefreshToken)
                && System.currentTimeMillis() - rejectedRefreshAtMs
                        < (force ? 60_000 : 300_000)) {
            // Same token already rejected: probing it again seconds
            // later cannot succeed and may trip reuse detection.
            // A newer stored pair (adopted above) or a fresh login
            // replaces the token and clears this immediately.
            return false;
        }
        final String usedRefreshToken = refreshToken;
        try {
            JSONObject body = new JSONObject().put("refresh_token", usedRefreshToken);
            String text = rawRequest("POST",
                    FlashServerConfig.AUTH_URL + "/token?grant_type=refresh_token",
                    body.toString().getBytes(StandardCharsets.UTF_8),
                    "application/json", false, null, 8_000);
            JSONObject json = new JSONObject(text);
            if (!usedRefreshToken.equals(refreshToken)) {
                // A logout or a fresh login replaced the session while
                // this refresh was in flight: never resurrect/overwrite it.
                return refreshToken != null;
            }
            saveSession(json.getString("access_token"), json.getString("refresh_token"),
                    json.getJSONObject("user").getString("id"));
            refreshBackoffUntilMs = 0;
            // Auth plane answered: connection evidence like any
            // other HTTP success (previously a successful renewal
            // cleared nothing, so a stale failure stamp kept
            // painting Connecting after recovery).
            FlashConnection.onHttpReached(account);
            breakerSuccess();
            return true;
        } catch (HttpError e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            FileLog.e("FlashSupabaseClient refresh failed http=" + e.code
                    + " " + truncateForLog(msg));
            if (e.code == 429 || e.code >= 500) {
                refreshBackoffUntilMs =
                        System.currentTimeMillis() + 30000;
                // Transient: renewal retries itself silently; the
                // session is never dropped for a server hiccup.
                scheduleRefreshRetry(30_000);
            }
            // Only a definitive grant rejection ends the session. A bare
            // 400 (proxy/shape/rate-limit) or a rejection of a token that
            // a newer login already replaced must not wipe a live session.
            boolean banned = e.code == 403 && msg.contains("banned");
            boolean rejected = banned
                    || msg.contains("invalid_grant")
                    || msg.contains("refresh_token_not_found")
                    || msg.contains("refresh_token_already_used")
                    // Current GoTrue shape for a dead/rotated token:
                    // {"error_code":"validation_failed",
                    //  "msg":"Refresh token is not valid"} -- missing
                    // this left the app in a dead signed-in shell.
                    || msg.contains("Refresh token is not valid")
                    || (msg.contains("validation_failed")
                        && msg.contains("refresh"));
            if (rejected && usedRefreshToken.equals(refreshToken)) {
                // A newer session may have been saved to the store
                // while this refresh was in flight: adopt it.
                String newerRefresh = store.getFresh("refresh_token");
                if (newerRefresh != null
                        && !newerRefresh.equals(usedRefreshToken)) {
                    String newerAccess = store.getFresh("access_token");
                    String newerUser = store.getFresh("user_id");
                    if (newerUser == null && newerAccess != null) {
                        newerUser = FlashSessionStore.jwtSubject(newerAccess);
                    }
                    accessToken = newerAccess;
                    refreshToken = newerRefresh;
                    String newerDead = store.getFresh("session_dead_fingerprint");
                    sessionDeadFingerprint = newerDead != null
                            && newerDead.equals(fingerprint(newerRefresh))
                            ? newerDead : null;
                    sessionDeadAtMs = sessionDeadFingerprint != null
                            ? parseLong(store.getFresh(
                                    "session_dead_at_ms")) : 0;
                    if (newerUser != null) userId = newerUser;
                    refreshBackoffUntilMs = 0;
                    FileLog.e("FlashSupabaseClient refresh rejected for "
                            + "superseded token; adopted newer stored "
                            + "session instead of clearing");
                    return accessToken != null;
                }
                if (banned) {
                    // Definitive server ban: the one refresh outcome
                    // that still ends the session, besides explicit
                    // logout.
                    clearSession();
                    return false;
                }
                // already_used/invalid_grant/not_found: rotation race,
                // process death mid-rotation, or a revoked family --
                // indistinguishable here, and wiping for it threw the
                // owner to Welcome while his account/chats were still
                // on device and sends failed anonymous (2026-12-23).
                // Keep the session and cached account; space out
                // probes of this token; a fresh login (phone screen,
                // same account slot, no data loss) or a newer stored
                // pair replaces it. Never Welcome for this alone.
                boolean confirmedDead = usedRefreshToken.equals(
                        rejectedRefreshToken)
                        && System.currentTimeMillis() - rejectedRefreshAtMs
                        >= 55_000;
                rejectedRefreshToken = usedRefreshToken;
                rejectedRefreshAtMs = System.currentTimeMillis();
                refreshBackoffUntilMs =
                        System.currentTimeMillis() + 300_000;
                if (!confirmedDead) {
                    // First definitive-looking rejection can be a
                    // rotation race / lost response: keep the
                    // signed-in shell, probe again after the reuse
                    // spacing, and only route to login if the same
                    // token is rejected again. No login bounce on
                    // one race.
                    scheduleRefreshRetry(65_000);
                    FileLog.e("FlashSupabaseClient refresh rejected;"
                            + " session kept, re-probe scheduled");
                    return false;
                }
                if (accessToken == null
                        || FlashSessionStore.jwtSecondsLeft(accessToken) <= 0) {
                    // No usable access token and the refresh token is
                    // definitively dead: mark it so routing returns to
                    // the original login in the SAME account slot.
                    // Cached chats/messages are not wiped.
                    sessionDeadFingerprint = fingerprint(usedRefreshToken);
                    sessionDeadAtMs = System.currentTimeMillis();
                    if (sessionDeadFingerprint != null) {
                        java.util.Map<String, String> dead =
                                new java.util.LinkedHashMap<>();
                        dead.put("session_dead_fingerprint",
                                sessionDeadFingerprint);
                        dead.put("session_dead_at_ms",
                                String.valueOf(sessionDeadAtMs));
                        store.putAll(dead);
                    }
                    // Not a logout and never onboarding: routing
                    // keeps the signed-in shell on this evidence and
                    // the token is re-probed silently on the spacing
                    // window. Only explicit logout / ban clear it.
                    scheduleRefreshRetry(300_000);
                    FileLog.e("FlashSupabaseClient session dead-marked; "
                            + "shell+data kept, silent re-probe scheduled");
                } else {
                    FileLog.e("FlashSupabaseClient refresh rejected; "
                            + "access token still valid, session kept");
                }
            }
            return false;
        } catch (Exception e) {
            FileLog.e("FlashSupabaseClient refresh transport failed "
                    + truncateForLog(String.valueOf(e.getMessage())));
            // Transient transport failure: session preserved AND the
            // renewal reschedules itself with backoff (10s/30s/60s)
            // instead of depending on a later foreground/send to
            // happen to trigger it again.
            int attempt = ++refreshRetryAttempt;
            scheduleRefreshRetry(attempt <= 1 ? 10_000
                    : attempt == 2 ? 30_000 : 60_000);
            return false;
        }
    }

    // Sensitive profiles columns (phone_hash, recovery_email) are revoked
    // from anon/authenticated in migration v21. Any profiles query that
    // would expand to "*" (select or return=representation) must name the
    // safe columns explicitly or Postgres denies the whole request.
    static final String PROFILE_SAFE_SELECT =
            "id,username,display_name,first_name,last_name,bio,avatar_url,"
            + "is_verified,is_official,is_support,is_premium,premium_until,role,is_banned,"
            + "created_at,updated_at,last_seen_at,is_scam,is_fake,is_frozen,birthday,"
            + "color_index,profile_color_index,emoji_status_document_id,"
            + "background_emoji_id,profile_background_emoji_id,"
            + "personal_channel_id,business,collectible_style,"
            + "emoji_status_until";

    private static String safeProfilesQuery(String table, String query) {
        if (!"profiles".equals(table)) return query;
        String q = query == null ? "" : query;
        if (q.contains("select=*")) {
            q = q.replace("select=*", "select=" + PROFILE_SAFE_SELECT);
        } else if (!q.contains("select=")) {
            q = q + (q.isEmpty() ? "" : "&") + "select=" + PROFILE_SAFE_SELECT;
        }
        return q;
    }

    /** PostgREST table query helper: GET /rest/v1/<table>?<query> */
    public void select(String table, String query, Callback<JSONArray> callback) {
        // GET is idempotent. The messages selects on the send path
        // (reply resolve, forward source rows, edit load) previously
        // had NO transient retry: one blip red-failed the send/edit
        // before send_message ever ran. Bounded to messages so
        // background selects cannot storm a slow server.
        // Every select is a read: bounded transient retry for all
        // tables, not only messages. The send path depends on
        // select:bots (cold bot-username cache) and select:chats
        // (group/channel type) before send_message ever runs; one
        // blip there used to surface PEER_ID_INVALID red although
        // the peer was fine. Breaker still sheds these fast while
        // the server chokes (select:messages stays critical).
        requestArray("GET", FlashServerConfig.REST_URL + "/" + table + "?"
                + safeProfilesQuery(table, query), null, true,
                withDeadline("select:" + table, 30_000, callback),
                false, 3, "select:" + table,
                System.currentTimeMillis() + 30_000, 0);
    }

    /** PostgREST insert; returns inserted rows. */
    public void insert(String table, JSONObject row, Callback<JSONArray> callback) {
        String suffix = "profiles".equals(table)
                ? "?select=" + PROFILE_SAFE_SELECT : "";
        requestArray("POST", FlashServerConfig.REST_URL + "/" + table + suffix, row,
                true, withDeadline("insert:" + table, 30_000, callback),
                false, 1, "insert:" + table,
                System.currentTimeMillis() + 30_000, 0);
    }

    /** PostgREST update; returns updated rows. */
    public void update(String table, String query, JSONObject row, Callback<JSONArray> callback) {
        // PATCH with the same body is idempotent (edit message,
        // scheduled send-now/delete, poll attach). One transport
        // blip previously red-failed the edit although re-sending
        // the identical patch is safe. Bounded to messages/polls,
        // the send-path tables; other updates keep exactly-once.
        boolean retryable = "messages".equals(table)
                || "polls".equals(table);
        requestArray("PATCH", FlashServerConfig.REST_URL + "/" + table + "?"
                + safeProfilesQuery(table, query), row, true,
                withDeadline("update:" + table, 30_000, callback),
                false, retryable ? 3 : 1, "update:" + table,
                System.currentTimeMillis() + 30_000, 0);
    }

    /** PostgREST delete; RLS decides what may actually be removed. */
    public void delete(String table, String query, Callback<JSONArray> callback) {
        requestArray("DELETE", FlashServerConfig.REST_URL + "/" + table + "?" + query, null,
                true, withDeadline("delete:" + table, 30_000, callback),
                false, 1, "delete:" + table,
                System.currentTimeMillis() + 30_000, 0);
    }

    /** Blocking binary request for Storage upload/download. Range may be
     *  null. An expired access token refreshes and retries exactly once,
     *  same as the JSON paths (this path used to fail uploads/downloads
     *  outright after the access token expired). */
    byte[] rawBytes(String method, String url, byte[] body, String contentType,
                    boolean auth, String range) throws Exception {
        String sentToken = accessToken;
        try {
            return rawBytesOnce(method, url, body, contentType, auth, range);
        } catch (HttpError e) {
            // Force: this is a user media send/upload, not a
            // background read; a refresh backoff from an earlier
            // 429/5xx must not fail the upload outright.
            if (auth && e.code == 401 && refreshToken != null
                    && refreshOnce(sentToken, true)) {
                return rawBytesOnce(method, url, body, contentType, auth, range);
            }
            throw e;
        }
    }

    private byte[] rawBytesOnce(String method, String url, byte[] body,
                                String contentType, boolean auth, String range)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        if (body != null) {
            // Upload (photo/voice/small file): a pooled keep-alive
            // socket that died silently accepted the write and
            // then parked the read for the full 120 s, so the
            // photo bubble hung on the clock. Fresh connection,
            // bounded read, fixed-length streaming (no second
            // full copy buffered inside HttpURLConnection); the
            // caller's parked retry then heals in seconds.
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Connection", "close");
            conn.setFixedLengthStreamingMode(body.length);
        } else {
            conn.setReadTimeout(120000);
            conn.setRequestProperty("Connection", "keep-alive");
        }
        if (auth || url.startsWith(FlashServerConfig.STORAGE_URL)
                || url.startsWith(FlashServerConfig.SUPABASE_URL)) {
            conn.setRequestProperty("apikey",
                    FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
            conn.setRequestProperty("Authorization", "Bearer "
                    + (auth && accessToken != null ? accessToken
                       : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        }
        if (range != null) {
            conn.setRequestProperty("Range", range);
            // A gzipped range is not byte-addressable; ask identity
            // so offsets stay truthful for the player.
            conn.setRequestProperty("Accept-Encoding", "identity");
        }
        if (body != null) {
            conn.setDoOutput(true);
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("x-upsert", "true");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        if (range != null && code == 206) {
            // Verify the partial content really starts where the
            // player asked; a shifted 206 written at the requested
            // offset is exactly the random-segment playback bug.
            String contentRange = conn.getHeaderField("Content-Range");
            long wantStart = -1;
            try {
                String spec = range.startsWith("bytes=")
                        ? range.substring(6) : range;
                wantStart = Long.parseLong(
                        spec.split("-")[0].trim());
            } catch (Exception ignored) {}
            if (contentRange != null && wantStart >= 0) {
                long gotStart = -1;
                try {
                    String v = contentRange.trim();
                    if (v.startsWith("bytes ")) v = v.substring(6);
                    gotStart = Long.parseLong(
                            v.split("-")[0].trim());
                } catch (Exception ignored) {}
                if (gotStart >= 0 && gotStart != wantStart) {
                    throw new HttpError(416,
                            "range start mismatch");
                }
            }
        }
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        if (in != null && "gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new java.util.zip.GZIPInputStream(in);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[32768];
            int read;
            while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
        }
        if (code < 200 || code >= 300) {
            throw new HttpError(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
        // A short read (connection dropped mid-body) used to return
        // truncated bytes as success: FileLoader wrote them as a
        // finished cache file and the magic-only image heal kept
        // them forever -- blank Posts/Archived/Gifts tiles and
        // avatars across install-over updates (2026-12-30, still
        // on 13.4.37). Validate against the declared length so the
        // caller's retry (downloadRange small ranges) refetches.
        byte[] result = out.toByteArray();
        String contentRange = conn.getHeaderField("Content-Range");
        if (code == 206 && contentRange != null) {
            try {
                String spec = contentRange.trim();
                int slash = spec.lastIndexOf('/');
                String rangePart = slash > 0 ? spec.substring(0, slash) : spec;
                int dash = rangePart.lastIndexOf('-');
                int space = rangePart.lastIndexOf(' ');
                long start = Long.parseLong(
                        rangePart.substring(space + 1, dash).trim());
                long end = Long.parseLong(
                        rangePart.substring(dash + 1).trim());
                if (end >= start && result.length != end - start + 1) {
                    throw new java.io.IOException(
                            "truncated range body " + result.length
                                    + " != " + (end - start + 1));
                }
            } catch (NumberFormatException ignored) {}
        } else if (!"gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            long declared = conn.getContentLength(); // minSdk 23: no getContentLengthLong
            if (declared >= 0 && result.length != declared) {
                throw new java.io.IOException(
                        "truncated body " + result.length
                                + " != " + declared);
            }
        }
        return result;
    }

    /** PostgREST upsert insert (Prefer merge-duplicates). */
    public void upsert(String table, String onConflict, JSONObject row,
                       Callback<JSONArray> callback) {
        upsert(table, onConflict, row,
                withDeadline("upsert:" + table, 30_000, callback), 0);
    }

    private void upsert(String table, String onConflict, JSONObject row,
                        Callback<JSONArray> callback, int attempt) {
        // Merge-duplicates upsert is idempotent: the same row can be
        // re-sent safely, so transient 429/408/5xx/transport outcomes
        // retry bounded (1 s, 3 s) instead of failing a user-initiated
        // settings save on the first blip -- the original Privacy
        // screen renders any such error as its flood alert
        // ("too many requests", 2026-12-31).
        if (attempt == 0 && !breakerCritical("upsert:" + table)
                && breakerRemainingMs() > 0) {
            safeError(callback, -3, "FLASH_SERVER_BUSY");
            return;
        }
        try {
        pool.execute(() -> {
            String sentToken = accessToken;
            try {
                String url = FlashServerConfig.REST_URL + "/" + table
                        + (onConflict == null ? "" : "?on_conflict=" + onConflict);
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("apikey", FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
                conn.setRequestProperty("Authorization", "Bearer "
                        + (accessToken != null ? accessToken
                           : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Prefer",
                        "resolution=merge-duplicates,return=representation");
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(row.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                String bodyText = readBodyText(conn, code);
                if (code < 200 || code >= 300) {
                    throw new HttpError(code, bodyText);
                }
                FlashConnection.onHttpReached(account);
                breakerSuccess();
                String text = bodyText.trim();
                safeSuccess(callback, stripNulls(text.startsWith("[") ? new JSONArray(text)
                        : new JSONArray().put(text.isEmpty() ? new JSONObject()
                                : new JSONObject(text))));
            } catch (HttpError e) {
                reportHttp(e.code);
                breakerNoteHttp(e.code);
                if (e.code == 401 && attempt == 0 && refreshToken != null
                        && refreshOnce(sentToken, false)) {
                    upsert(table, onConflict, row, callback, 1);
                } else if ((e.code == 429 || e.code == 408
                        || e.code >= 500) && attempt < 2) {
                    retryScheduler.schedule(() -> upsert(table,
                            onConflict, row, callback, attempt + 1),
                            attempt == 0 ? 1000 : 3000,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    safeError(callback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure(account);
                breakerFailure();
                if (attempt < 2) {
                    retryScheduler.schedule(() -> upsert(table,
                            onConflict, row, callback, attempt + 1),
                            attempt == 0 ? 1000 : 3000,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    safeError(callback, -1,
                            String.valueOf(e.getMessage()));
                }
            }
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            safeError(callback, -3, "FLASH_SERVER_BUSY");
        }
    }

    /** PostgREST RPC: POST /rest/v1/rpc/<fn> */
    public void rpc(String fn, JSONObject args, Callback<JSONArray> callback) {
        // Send-path RPCs are idempotent (send_message dedups on
        // p_client_msg_id; create_direct_chat/bot_open_chat return the
        // existing direct chat), so they get transient retries,
        // pre-send session refresh and the no-anonymous-send guard.
        // Everything else stays exactly-once.
        boolean idempotent = "send_message".equals(fn)
                || "create_direct_chat".equals(fn)
                || "bot_open_chat".equals(fn)
                // Secret-chat send dedups server-side on
                // (chat, sender, random_id): same parked class.
                || "flash_secret_send".equals(fn)
                // wallet_transfer dedups server-side on the
                // p_idempotency key (same args/key on every retry),
                // so a transport retry can never double-debit.
                || "wallet_transfer".equals(fn)
                // Same class (2026-12-30 gift/send sweep): these
                // gift/economy RPCs all carry p_idempotency_key in
                // the same args object on every retry and dedup
                // server-side (verified in live function defs), but
                // were classified single-attempt with a 30 s
                // deadline -- one transport blip or lost ack showed
                // a payment/gift error although the server may
                // already have settled. Bounded idempotent retries
                // (not parked: the original sheet is waiting).
                // Excluded on purpose: buy_gift_v2 legacy and
                // upgrade_gift send no key, so they stay
                // exactly-once.
                || "buy_gift_v4".equals(fn)
                || "buy_resale_gift_v2".equals(fn)
                || "transfer_gift_v2".equals(fn)
                || "craft_gift".equals(fn)
                || "flash_miniapp_invoice_pay".equals(fn);
        // Read-only startup/history RPCs are equally safe to retry:
        // one transport blip used to leave the chat list on its
        // skeleton and a chat on a truncated cached page until the
        // next manual re-entry ("بيتأخر لما يوصل نت", 2026-12-24).
        // They also get the pre-send session refresh, so an expired
        // access token is renewed BEFORE the first paint request
        // instead of eating a 401 round trip.
        boolean retryableRead = "flash_bootstrap".equals(fn)
                || "get_dialogs_full".equals(fn)
                || "flash_chat_history".equals(fn)
                || "flash_history_page".equals(fn)
                || "flash_thread_history".equals(fn)
                || "flash_saved_history".equals(fn)
                // Idempotent writes: read cursor is monotonic,
                // delete is tombstone-idempotent, presence is a
                // heartbeat stamp. One blip used to lose the read
                // mark forever (sender stuck on one tick) or leave
                // a deleted message alive on the server.
                || "wallet_me".equals(fn)
                || "wallet_peer".equals(fn)
                || "wallet_history".equals(fn)
                || "mark_read_seq".equals(fn)
                || "mark_read".equals(fn)
                // Full-set reaction write: replaying the same args
                // re-applies the same set, so it is idempotent like
                // the read marks above. One attempt meant one
                // transport blip silently dropped the reaction
                // (2027-01-01); bounded retry (4 attempts / 45 s
                // deadline via retryableRead) heals it.
                || "flash_set_reactions".equals(fn)
                || "flash_delete_messages".equals(fn)
                || "flash_presence_heartbeat".equals(fn);
        // 7 attempts (1s/3s/10s/30s/60s/60s): a send that lands
        // during a silent session renewal or a network blip stays in
        // the original "sending" state and completes by itself
        // instead of turning red after ~4 s. Server dedup on
        // p_client_msg_id makes every retry safe.
        boolean walletRead = "wallet_me".equals(fn)
                || "wallet_history".equals(fn) || "wallet_peer".equals(fn)
                || "gram_earnings_status".equals(fn)
                // Idempotent card set: bounded 15 s / 2 attempts so
                // the original Save button never spins for 30 s.
                || "wallet_card_set".equals(fn)
                || "check_username_available".equals(fn)
                || "set_my_profile_photo".equals(fn);
        // History pages are scroll-blocking: a 45 s deadline with
        // 4 attempts read as a hung chat. 20 s / 3 attempts with
        // the bridge watchdog + screen retry keeps the spinner
        // bounded while still riding out a slow server.
        boolean historyRead = "flash_chat_history".equals(fn)
                || "flash_history_page".equals(fn)
                || "flash_thread_history".equals(fn)
                || "flash_saved_history".equals(fn);
        // Parked send class: send_message + the two peer-resolve
        // RPCs have NO deadline and no attempt cap. The previous
        // 75 s / 45 s deadlines answered FLASH_SEND_TIMEOUT /
        // PEER_ID_INVALID, and the original SendMessagesHelper
        // marks ANY error callback SEND_ERROR (red) while its
        // unsent queue only re-sends send_state=SENDING -- so a
        // transient outage, a slow session renewal or a cold
        // bot-peer resolve permanently red-failed the bubble and
        // nothing ever auto-retried it (2026-12-30 video: /newbot
        // red in the chat list, Batman text on the clock, and no
        // message row reached the server). Like the original
        // connection queue, a transient failure now stays in
        // "sending" with capped backoff until it lands; only a
        // deterministic server refusal (guard 400/403, shape
        // 404/422) answers an error, which is the only red.
        // Idempotency makes parking safe: send_message dedups on
        // p_client_msg_id, resolve RPCs return the existing chat.
        boolean parkedSend = "send_message".equals(fn)
                || "create_direct_chat".equals(fn)
                || "bot_open_chat".equals(fn)
                || "flash_secret_send".equals(fn);
        long deadlineMs = parkedSend ? 0
                : "wallet_transfer".equals(fn) ? 45_000
                : walletRead ? 15_000
                : historyRead ? 20_000
                : idempotent || retryableRead ? 45_000 : 30_000;
        // Presence is a 60 s heartbeat: retrying it 4x only added
        // load to a choking server; the next beat is the retry.
        // Wallet reads paint cached balance first and refresh on
        // foreground/realtime; one bounded attempt, no ladder that
        // outlives the deadline. Generic RPCs: one attempt, but
        // labelled (breaker class + pre-refresh + priority).
        int attempts = parkedSend ? Integer.MAX_VALUE
                : "wallet_transfer".equals(fn) ? 4
                : "wallet_card_set".equals(fn)
                        || "set_my_profile_photo".equals(fn) ? 2
                : walletRead ? 1
                : "flash_presence_heartbeat".equals(fn) ? 1
                : historyRead ? 3
                : idempotent ? 7 : retryableRead ? 4 : 1;
        FileLog.d("FlashSupabaseClient rpc start " + fn
                + " account=" + account + " attempts=" + attempts);
        requestArray("POST", FlashServerConfig.REST_URL + "/rpc/" + fn, args,
                true, parkedSend ? callback
                        : withDeadline(fn, deadlineMs, callback), false,
                attempts, fn,
                parkedSend ? 0
                        : System.currentTimeMillis() + deadlineMs, 0);
    }

    /**
     * RPC with the publishable (anon) key only, never a saved session token.
     * Login-start RPCs must use this: a stale/revoked access token left in
     * prefs from a previous sign-in makes PostgREST reject the request with
     * 401 before the function runs, so no verification session is created
     * and the original phone screen silently goes nowhere (2026-12-20).
     */
    public void rpcAnon(String fn, JSONObject args, Callback<JSONArray> callback) {
        // Login path is breaker-critical (anon: label): never shed.
        requestArray("POST", FlashServerConfig.REST_URL + "/rpc/" + fn, args, false,
                withDeadline(fn, 30_000, callback), false, 1,
                "anon:" + fn, System.currentTimeMillis() + 30_000, 0);
    }
}






















