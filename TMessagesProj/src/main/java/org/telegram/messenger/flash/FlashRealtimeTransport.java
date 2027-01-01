package org.telegram.messenger.flash;

import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketFactory;
import com.neovisionaries.ws.client.WebSocketFrame;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Supabase Realtime WebSocket transport (Phoenix protocol) using the
 * nv-websocket-client already bundled in the fork. One socket per account:
 * an RLS-filtered inbox subscription covering every server table that backs
 * a visible surface, plus per-chat topics for typing broadcast/presence.
 * Heartbeat, exponential-backoff reconnect and resync callback on reconnect
 * (caller reloads dialogs/history; message-id dedup prevents duplicates).
 */
public final class FlashRealtimeTransport {
    public interface Listener {
        void onPostgresChange(String table, String event, JSONObject record, JSONObject oldRecord);
        void onTyping(String chatId, String userId, boolean typing, String action);
        void onReconnectResync();
    }

    // Narrow subscription (server v53): WAL/RLS checking for 51
    // tables was the #1 server cost. Only tables that drive the
    // chat list, an open chat, badges or live rollout stay
    // subscribed; admin/marketplace/feed/community/sticker screens
    // reload their own data on open (sticker packs are session-
    // cached with a 1 h TTL instead of realtime-invalidated).
    private static final String[] TABLES = {
            "messages", "flash_reaction_signals",
            "message_receipts",
            "polls", "poll_votes", "stories", "story_audience_events", "story_albums",
            "story_views", "story_read_state", "story_reactions",
            "story_album_items", "chat_members", "chats",
            "chat_permission_exceptions",
            "profiles", "user_presence", "announcements",
            "feature_flags", "app_limits", "app_config",
            "gift_ownership", "gift_collections",
            "gift_collection_items",
            "stars_balances", "stars_ledger", "call_signals",
            "chat_folders", "blocks", "contacts", "pinned_messages",
            "user_settings", "forum_topics",
            "message_deletions", "freezes", "premium_usernames",
            "saved_music", "chat_boosts", "wallet_accounts",
            // Saved Messages tag names: rename on another
            // device lands live (RLS: own rows only; already
            // in the supabase_realtime publication).
            "saved_reaction_tags",
            // Secret chats (v56): RLS limits rows to the two
            // participants; delivery is ordered qts sync, realtime
            // is only the trigger (+ typing/read events).
            "secret_chats", "secret_messages", "secret_events"
    };

    // One socket per account slot: every signed-in account stays
    // live (badges, notifications) like original Telegram, and each
    // socket's events are bound to its own account context.
    private static final FlashRealtimeTransport[] instances =
            new FlashRealtimeTransport[FlashSupabaseClient.MAX_ACCOUNTS];

    private final FlashSupabaseClient client;
    private final Listener listener;
    private final Set<String> joinedChats = ConcurrentHashMap.newKeySet();
    // Chats whose phx_join the server acked, join ref -> chat, and the
    // latest typing payload queued while joining. Broadcasting before
    // the join ack was silently dropped by Realtime, so the first
    // typing in a chat never reached the peer.
    private final Set<String> ackedChats = ConcurrentHashMap.newKeySet();
    private final Map<String, String> joinRefChat =
            new ConcurrentHashMap<>();
    private final Map<String, JSONObject> pendingTyping =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();
    private volatile WebSocket socket;
    private volatile boolean running;
    private volatile boolean everConnected;
    private volatile long lastFrameAtMs;
    private int ref;
    private int backoffMs = 300;
    private volatile boolean connecting;
    private volatile long connectingSinceMs;
    // Socket generation: every connect/force-reconnect bumps it and
    // listeners capture theirs. A stale socket's late onDisconnected
    // used to clear acked chats, paint Connecting and schedule a
    // SECOND socket beside the healthy replacement; the orphan kept
    // delivering duplicate postgres_changes (dialogs reload storms
    // while chatting) and its close could kill the live socket's
    // state. Stale-generation events are now ignored outright.
    private volatile int socketGeneration;
    private volatile long lastActivityStampMs;
    private volatile java.util.concurrent.ScheduledFuture<?> reconnectFuture;

    private FlashRealtimeTransport(FlashSupabaseClient client, Listener listener) {
        this.client = client;
        this.listener = listener;
    }

    public static synchronized void start(FlashSupabaseClient client, Listener listener) {
        FlashRealtimeTransport instance = instances[client.account];
        if (instance != null && instance.running) {
            // Foreground/reopen while a backoff (up to 30 s) is still
            // pending: the old code returned here and the app sat on
            // "Connecting" with no socket until the timer fired.
            // Reconnect NOW unless a connect is already in flight or
            // the socket is open.
            FlashRealtimeTransport t = instance;
            // Dead-but-open socket (half-open TCP after a network
            // switch): isOpen() stays true, no frame arrives, and
            // the old start() returned here forever -- presence
            // heartbeat (HTTP) kept the user "online" while live
            // delivery was dead. Force a fresh socket instead of
            // waiting for the 75 s heartbeat watchdog tick.
            if (t.socket != null && t.socket.isOpen()
                    && t.everConnected && t.lastFrameAtMs > 0
                    && System.currentTimeMillis() - t.lastFrameAtMs
                            > 75_000) {
                t.backoffMs = 300;
                t.forceReconnect("start: socket open, no frame 75s");
                return;
            }
            boolean connectingStuck = t.connecting
                    && System.currentTimeMillis()
                            - t.connectingSinceMs > 15_000;
            if ((!t.connecting || connectingStuck)
                    && (t.socket == null || !t.socket.isOpen())) {
                java.util.concurrent.ScheduledFuture<?> pending =
                        t.reconnectFuture;
                if (pending != null) pending.cancel(false);
                t.reconnectScheduled.set(false);
                t.backoffMs = 300;
                t.connect();
            }
            return;
        }
        instance = new FlashRealtimeTransport(client, listener);
        instances[client.account] = instance;
        instance.running = true;
        instance.connect();
        instance.scheduler.scheduleWithFixedDelay(instance::heartbeat,
                30, 30, TimeUnit.SECONDS);
    }

    public static synchronized void stop() {
        stop(FlashBridge.currentAccount());
    }

    public static synchronized void stop(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        FlashRealtimeTransport instance = instances[slot];
        if (instance == null) return;
        instances[slot] = null;
        instance.running = false;
        // Invalidate the socket generation so its late callbacks
        // cannot paint a replacement instance (same account slot,
        // fresh login) disconnected.
        instance.socketGeneration++;
        WebSocket stale = instance.socket;
        instance.socket = null;
        try {
            if (stale != null) stale.disconnect();
        } catch (Exception ignored) {}
        instance.scheduler.shutdownNow();
        FlashConnection.onRealtimeClosed(slot);
    }

    /** Socket currently open for this account (delta resync uses
     *  it to skip a full dialogs reload when realtime is live). */
    public static boolean isOpen(int account) {
        FlashRealtimeTransport t =
                instances[FlashSupabaseClient.clampAccount(account)];
        return t != null && t.running && t.socket != null
                && t.socket.isOpen();
    }

    public static void joinChat(String chatId) {
        FlashRealtimeTransport t =
                instances[FlashBridge.currentAccount()];
        if (t == null || chatId == null) return;
        if (t.joinedChats.add(chatId)) t.sendJoinChat(chatId);
    }

    public static void sendTyping(String chatId, boolean typing) {
        sendTyping(chatId, typing, null);
    }

    public static void sendTyping(String chatId, boolean typing,
                                  String action) {
        FlashRealtimeTransport t =
                instances[FlashBridge.currentAccount()];
        if (t == null || chatId == null) return;
        joinChat(chatId);
        try {
            JSONObject payload = new JSONObject()
                    .put("user_id", t.client.getUserId())
                    .put("chat_id", chatId)
                    .put("typing", typing)
                    .put("action", action == null ? "" : action)
                    .put("at", System.currentTimeMillis());
            if (!t.ackedChats.contains(chatId)
                    || t.socket == null || !t.socket.isOpen()) {
                // Queue latest only; flushed on join ack / reconnect.
                t.pendingTyping.put(chatId, payload);
                if (t.socket == null || !t.socket.isOpen()) {
                    FlashRealtimeTransport.start(t.client, t.listener);
                }
                return;
            }
            t.sendTypingFrame(chatId, payload);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void sendTypingFrame(String chatId, JSONObject payload) {
        try {
            payload.put("at", System.currentTimeMillis());
            send(frame("realtime:chat:" + chatId, "broadcast",
                    new JSONObject().put("type", "broadcast")
                            .put("event", "typing").put("payload", payload)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** True while this instance is still the account's transport. */
    private boolean isCurrentInstance() {
        return running && instances[client.account] == this;
    }

    private void connect() {
        final int generation;
        synchronized (this) {
            if (!running) return;
            // A connect thread wedged in DNS/handshake past every
            // timeout latched `connecting` forever: start() and
            // scheduleReconnect both no-oped and realtime never
            // came back for the process. After 15 s a fresh
            // attempt takes over; the wedged thread's generation
            // is stale, so its socket/events are discarded.
            if (connecting && System.currentTimeMillis()
                    - connectingSinceMs < 15_000) {
                return;
            }
            connecting = true;
            connectingSinceMs = System.currentTimeMillis();
            generation = ++socketGeneration;
        }
        new Thread(() -> {
            try {
                String url = FlashServerConfig.SUPABASE_URL
                        .replace("https://", "wss://")
                        + "/realtime/v1/websocket?apikey="
                        + FlashServerConfig.SUPABASE_ANON_KEY + "&vsn=1.0.0";
                WebSocket ws = new WebSocketFactory()
                        .setConnectionTimeout(5000)
                        .createSocket(url);
                ws.addHeader("apikey", FlashServerConfig.SUPABASE_ANON_KEY);
                ws.addListener(new WebSocketAdapter() {
                    @Override public void onConnected(WebSocket websocket,
                            Map<String, List<String>> headers) {
                        if (generation != socketGeneration
                                || !isCurrentInstance()) {
                            try { websocket.disconnect(); }
                            catch (Exception ignored) {}
                            return;
                        }
                        // WebSocket thread: an uncaught throw here kills
                        // the process right after reopen/reconnect.
                        try {
                            // Socket open is not joined: Connected
                            // + backoff reset wait for the inbox
                            // phx_reply ack, else a join rejected
                            // by a choking DB reconnect-loops every
                            // 300 ms behind a false Connected.
                            lastFrameAtMs = System.currentTimeMillis();
                            sendJoinInbox();
                            for (String chatId : joinedChats) sendJoinChat(chatId);
                            if (everConnected) {
                                FlashSupabaseClient.withAccount(
                                        client.account,
                                        listener::onReconnectResync);
                            }
                            everConnected = true;
                        } catch (Exception e) {
                            org.telegram.messenger.FileLog.e(e);
                        }
                    }

                    @Override public void onTextMessage(WebSocket websocket, String text) {
                        if (generation != socketGeneration
                                || !isCurrentInstance()) {
                            return; // orphan socket: never deliver twice
                        }
                        FlashSupabaseClient.withAccount(client.account,
                                () -> handleFrame(text));
                    }

                    @Override public void onDisconnected(WebSocket websocket,
                            WebSocketFrame serverCloseFrame,
                            WebSocketFrame clientCloseFrame, boolean closedByServer) {
                        if (generation != socketGeneration
                                || !isCurrentInstance()) {
                            return; // stale socket must not kill the live one
                        }
                        ackedChats.clear();
                        joinRefChat.clear();
                        FlashConnection.onRealtimeClosed(client.account);
                        scheduleReconnect();
                    }

                    @Override public void onError(WebSocket websocket,
                            com.neovisionaries.ws.client.WebSocketException cause) {
                        FileLog.e(cause);
                    }
                });
                synchronized (FlashRealtimeTransport.this) {
                    if (generation != socketGeneration || !running) {
                        // Superseded while building the socket:
                        // never publish or connect the stale one.
                        return;
                    }
                    socket = ws;
                }
                ws.connect();
            } catch (Exception e) {
                if (generation == socketGeneration
                        && isCurrentInstance()) {
                    FileLog.e(e);
                    FlashConnection.onRealtimeClosed(client.account);
                    scheduleReconnect();
                }
            } finally {
                synchronized (FlashRealtimeTransport.this) {
                    if (generation == socketGeneration) {
                        connecting = false;
                    }
                }
            }
        }, "flash-realtime").start();
    }

    private final java.util.concurrent.atomic.AtomicBoolean
            reconnectScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void scheduleReconnect() {
        if (!running || !reconnectScheduled.compareAndSet(false, true)) {
            return;
        }
        // First retry after ~300 ms (a blip should not read as
        // "internet off" for 1-2 s), then 1/2/4/8 s + jitter.
        // Foreground start() already reconnects immediately;
        // this bounds the background case.
        int delay = backoffMs / 2
                + java.util.concurrent.ThreadLocalRandom.current()
                        .nextInt(backoffMs / 2 + 300);
        backoffMs = Math.min(Math.max(backoffMs * 2, 1000), 30000);
        try {
            reconnectFuture = scheduler.schedule(() -> {
                reconnectScheduled.set(false);
                connect();
            }, delay, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            reconnectScheduled.set(false);
        }
    }

    private volatile String lastSentToken;

    private void heartbeat() {
        try {
            // Half-open socket (network switch, frozen process):
            // no frame for 75 s despite 30 s heartbeats means the
            // socket is dead though isOpen() says otherwise.
            // Disconnect so scheduleReconnect + resync heal it
            // without an app restart.
            if (socket != null && socket.isOpen()
                    && lastFrameAtMs > 0
                    && System.currentTimeMillis() - lastFrameAtMs
                            > 75_000) {
                FileLog.e("FlashRealtime heartbeat watchdog: no frame"
                        + " for 75s, reconnecting");
                lastFrameAtMs = System.currentTimeMillis();
                reconnectAfterChannelError("heartbeat watchdog");
                return;
            }
            FlashSupabaseClient.withAccount(client.account,
                    FlashBridge::presenceHeartbeatTick);
            send(frame("phoenix", "heartbeat", new JSONObject()));
            // Access tokens expire (~1h): without pushing the refreshed
            // token, Realtime silently drops the subscription and live
            // messages/receipts stop until restart (BotFather replies
            // then only appear on re-entry). Push on change.
            client.ensureFreshSession();
            String token = client.getAccessToken();
            if (token != null && !token.equals(lastSentToken)) {
                lastSentToken = token;
                send(frame("realtime:inbox:" + client.getUserId(),
                        "access_token",
                        new JSONObject().put("access_token", token)));
                for (String chatId : joinedChats) {
                    send(frame("realtime:chat:" + chatId, "access_token",
                            new JSONObject().put("access_token", token)));
                }
            }
        } catch (Exception ignored) {
        } catch (Error e) {
            // scheduleWithFixedDelay cancels ALL future runs if the task
            // throws: an Error here silently killed heartbeat/token
            // push for the process. Log and keep the schedule alive;
            // VirtualMachineError still propagates.
            if (e instanceof VirtualMachineError) throw e;
            FileLog.e(e);
        }
    }

    /**
     * Guaranteed reconnect, whatever state the old socket claims.
     * The old path disconnected and then scheduled only if
     * isOpen() was already false, trusting onDisconnected to
     * schedule otherwise. On a half-open connection the close
     * handshake never completes: isOpen() stayed true,
     * onDisconnected never fired, start() saw an "open" socket
     * and returned -- realtime dead for the process while the
     * HTTP presence heartbeat kept the user online. Now the old
     * generation is invalidated, the reference dropped, and the
     * reconnect is scheduled unconditionally; the stale socket's
     * late callbacks are ignored by generation.
     */
    private void forceReconnect(String what) {
        FileLog.e("FlashRealtime force reconnect: " + what);
        WebSocket stale;
        synchronized (this) {
            socketGeneration++;
            stale = socket;
            socket = null;
            connecting = false;
        }
        ackedChats.clear();
        joinRefChat.clear();
        FlashConnection.onRealtimeClosed(client.account);
        try {
            if (stale != null) stale.disconnect();
        } catch (Exception ignored) {}
        java.util.concurrent.ScheduledFuture<?> pending =
                reconnectFuture;
        if (pending != null) pending.cancel(false);
        reconnectScheduled.set(false);
        scheduleReconnect();
    }

    /** A rejected join / channel error must reconnect, not sit silent:
     *  previously phx_reply errors were ignored, so one failed join
     *  (expired token, table not published) killed all live delivery
     *  for the session with the socket still "open". */
    private void reconnectAfterChannelError(String what) {
        forceReconnect("channel error: " + what);
    }

    private void sendJoinInbox() {
        try {
            client.ensureFreshSession();
            lastSentToken = client.getAccessToken();
            JSONArray changes = new JSONArray();
            for (String table : TABLES) {
                changes.put(new JSONObject().put("event", "*")
                        .put("schema", "public").put("table", table));
            }
            JSONObject config = new JSONObject().put("postgres_changes", changes);
            send(frame("realtime:inbox:" + client.getUserId(), "phx_join",
                    new JSONObject().put("config", config)
                            .put("access_token", client.getAccessToken())));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void sendJoinChat(String chatId) {
        try {
            JSONObject config = new JSONObject()
                    .put("broadcast", new JSONObject().put("self", false))
                    .put("presence", new JSONObject().put("key", client.getUserId()));
            String joinFrame = frame("realtime:chat:" + chatId, "phx_join",
                    new JSONObject().put("config", config)
                            .put("access_token", client.getAccessToken()));
            // frame() just bumped ref; remember it for the ack.
            joinRefChat.put(String.valueOf(ref), chatId);
            send(joinFrame);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private String frame(String topic, String event, JSONObject payload) throws Exception {
        return new JSONObject().put("topic", topic).put("event", event)
                .put("payload", payload).put("ref", String.valueOf(++ref)).toString();
    }

    private void send(String text) {
        WebSocket ws = socket;
        if (ws != null && ws.isOpen()) ws.sendText(text);
    }

    private void handleFrame(String text) {
        lastFrameAtMs = System.currentTimeMillis();
        try {
            JSONObject json = FlashSupabaseClient.stripNulls(new JSONObject(text));
            String topic = json.optString("topic");
            String event = json.optString("event");
            JSONObject payload = json.optJSONObject("payload");
            if (payload == null) return;
            if ("phx_reply".equals(event)) {
                if ("error".equals(payload.optString("status"))) {
                    reconnectAfterChannelError(topic + " "
                            + payload.optJSONObject("response"));
                    return;
                }
                if (topic.startsWith("realtime:inbox:")) {
                    backoffMs = 300;
                    FlashConnection.onRealtimeOpen(client.account);
                }
                String ackedChat = joinRefChat.remove(
                        json.optString("ref"));
                if (ackedChat == null && topic.startsWith("realtime:chat:")) {
                    ackedChat = topic.substring("realtime:chat:".length());
                }
                if (ackedChat != null) {
                    ackedChats.add(ackedChat);
                    JSONObject queued = pendingTyping.remove(ackedChat);
                    if (queued != null
                            && System.currentTimeMillis()
                                    - queued.optLong("at", 0) < 10_000) {
                        sendTypingFrame(ackedChat, queued);
                    }
                }
                return;
            }
            if ("phx_error".equals(event) || "phx_close".equals(event)) {
                reconnectAfterChannelError(topic + " " + event);
                return;
            }
            if ("postgres_changes".equals(event)
                    || "broadcast".equals(event)) {
                // Live delivery is connection evidence (throttled):
                // peer messages landing while background HTTP reads
                // time out must not paint Connecting over the chat.
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastActivityStampMs > 10_000) {
                    lastActivityStampMs = nowMs;
                    FlashConnection.onRealtimeActivity(client.account);
                }
            }
            if ("postgres_changes".equals(event)) {
                JSONObject data = payload.optJSONObject("data");
                if (data == null) return;
                listener.onPostgresChange(data.optString("table"),
                        data.optString("type"),
                        data.optJSONObject("record"),
                        data.optJSONObject("old_record"));
            } else if ("broadcast".equals(event)
                    && "typing".equals(payload.optString("event"))) {
                JSONObject p = payload.optJSONObject("payload");
                if (p != null) {
                    String chatId = p.optString("chat_id", null);
                    if (chatId == null && topic.startsWith("realtime:chat:")) {
                        chatId = topic.substring("realtime:chat:".length());
                    }
                    // Drop stale replays: typing older than 10s is
                    // not live typing anymore.
                    long at = p.optLong("at", 0);
                    if (at > 0 && Math.abs(System.currentTimeMillis()
                            - at) > 10_000) return;
                    listener.onTyping(chatId, p.optString("user_id"),
                            p.optBoolean("typing", true),
                            p.optString("action", null));
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        } catch (Error e) {
            // Listener/storage Errors on the socket thread must not
            // exit the app; VirtualMachineError still propagates.
            if (e instanceof VirtualMachineError) throw e;
            FileLog.e(e);
        }
    }
}















