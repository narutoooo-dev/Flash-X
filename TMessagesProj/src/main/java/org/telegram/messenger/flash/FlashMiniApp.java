package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import android.net.Uri;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tgnet.TLEnumObject;

import java.lang.reflect.Field;
import java.util.UUID;

/**
 * Mini apps (Bot Web Apps) on our own server, original screens only.
 *
 * Every launch surface already exists upstream and is untouched:
 * bot chat menu button, inline/reply web_app buttons, bot profile
 * "Open App", direct link flash.deltadev.me/<bot>/<app>?startapp=,
 * attach/side-menu simple web view, and the BotWebViewSheet /
 * BotWebViewContainer JS bridge (theme, close, haptics, main/
 * secondary/back/settings buttons, expand/fullscreen, popup, QR,
 * clipboard, write-access, phone, biometry, sensors, storage,
 * invoice). Those screens send TL requests; before this handler
 * every one of them fell through FlashBridge to FLASH_UNSUPPORTED
 * and the original sheet stayed blank (its error branch is empty),
 * and the 60s prolong poll then dismissed the sheet.
 *
 * This handler answers those TL requests from Naruto's server.
 * Signed initData (tgWebAppData) is minted ONLY server-side by
 * miniapp_launch (HMAC secret derived from the bot token hash,
 * which never reaches the client; see migration header). If that RPC is not deployed yet, menu/inline/simple
 * launches still open the bot-owner-configured https URL with
 * version/platform/theme params but WITHOUT initData: the page
 * loads, it simply cannot authenticate the user. App/main/direct
 * launches need the app URL, which bot_apps RLS (owner-read only)
 * hides from other users, so they require the RPC.
 *
 * Server contract (migration 202612300002; canonical RPCs are the
 * miniapp_* family, these flash_miniapp_* adapters return rows,
 * client reads row 0):
 *   flash_miniapp_open(p_kind text, p_bot uuid, p_app_id uuid,
 *     p_short_name text, p_url text, p_start_param text,
 *     p_platform text, p_theme_params text, p_write_allowed bool,
 *     p_peer_kind text, p_peer_id uuid, p_reply_to_msg_id bigint,
 *     p_silent bool, p_compact bool, p_fullscreen bool)
 *     -> {url, query_id, same_origin, fullsize, fullscreen}
 *        url already carries signed #tgWebAppData=... fragment.
 *   flash_miniapp_get_app(p_bot uuid, p_short_name text,
 *     p_app_id uuid) -> {app_id, bot_id, short_name, title,
 *     description, url, inactive, request_write_access}
 *   flash_miniapp_bot_info(p_bot uuid) -> {has_main_app,
 *     app_settings:{background_color,background_dark_color,
 *     header_color,header_dark_color}}
 *   flash_miniapp_prolong(p_query_id bigint) -> {ok}
 *   flash_miniapp_send_data(p_bot uuid, p_button_text text,
 *     p_data text, p_random_id bigint) -> {ok, message_id}
 *   flash_miniapp_can_send(p_bot uuid) -> {allowed}
 *   flash_miniapp_allow_send(p_bot uuid) -> {allowed}
 *   flash_miniapp_custom_method(p_bot uuid, p_method text,
 *     p_params jsonb) -> {result} | {error}
 *   flash_miniapp_set_menu_button(p_bot uuid, p_type text,
 *     p_text text, p_url text) -> {ok}
 *   Invoice form/pay live in FlashEconomy (original Stars sheet,
 *   XTR only; GRAM invoices settle server-side via
 *   miniapp_invoice_pay but have no original JS-bridge surface, so
 *   openInvoice with a GRAM slug fails honestly).
 *   app_config key 'miniapp_config':
 *     {enabled, approval_required, init_data_ttl_seconds, ...}
 *   app_limits key 'miniapp_minimized_max' (Admin ready list) caps
 *   minimized tabs via FlashExtra -> AppGlobalConfig.
 *
 * No new screens, no new strings: errors are TL error codes the
 * original surfaces already render/handle.
 */
final class FlashMiniApp {

    private FlashMiniApp() {}

    private static final String WEBAPP_VERSION = "8.0";

    static boolean handle(TLObject req, RequestDelegate cb) {
        if (req instanceof TLMethod_messages_requestWebView) {
            TLMethod_messages_requestWebView r =
                    (TLMethod_messages_requestWebView) req;
            open("inline", botUuid(r.bot), null, null, r.url, null,
                    r.platform, theme(r.theme_params), false,
                    r.peer, replyId(r.reply_to), false,
                    r.compact, r.fullscreen, cb);
            return true;
        }
        if (req instanceof TLMethod_messages_requestSimpleWebView) {
            TLMethod_messages_requestSimpleWebView r =
                    (TLMethod_messages_requestSimpleWebView) req;
            open(r.from_side_menu ? "side_menu" : "simple",
                    botUuid(r.bot), null, null, r.url, r.start_param,
                    r.platform, theme(r.theme_params), false,
                    null, 0, false, r.compact, r.fullscreen, cb);
            return true;
        }
        if (req instanceof TLMethod_messages_requestAppWebView) {
            TLMethod_messages_requestAppWebView r =
                    (TLMethod_messages_requestAppWebView) req;
            String[] app = appRef(r.app);
            open("app", app[0], app[1], app[2], null, r.start_param,
                    r.platform, theme(r.theme_params), r.write_allowed,
                    r.peer, 0, false, r.compact, r.fullscreen, cb);
            return true;
        }
        if (req instanceof TLMethod_messages_requestMainWebView) {
            TLMethod_messages_requestMainWebView r =
                    (TLMethod_messages_requestMainWebView) req;
            open("main", botUuid(r.bot), null, null, null,
                    r.start_param, r.platform, theme(r.theme_params),
                    false, r.peer, 0, false,
                    r.compact, r.fullscreen, cb);
            return true;
        }
        if (req instanceof TLMethod_messages_getBotApp) {
            TLMethod_messages_getBotApp r =
                    (TLMethod_messages_getBotApp) req;
            String[] app = appRef(r.app);
            getBotApp(app[0], app[2], app[1], cb);
            return true;
        }
        if (req instanceof TLMethod_messages_prolongWebView) {
            TLMethod_messages_prolongWebView r =
                    (TLMethod_messages_prolongWebView) req;
            prolong(r.query_id, cb);
            return true;
        }
        if (req instanceof TLMethod_messages_sendWebViewData) {
            TLMethod_messages_sendWebViewData r =
                    (TLMethod_messages_sendWebViewData) req;
            sendData(botUuid(r.bot), r.button_text, r.data,
                    r.random_id, cb);
            return true;
        }
        if (req instanceof TLMethod_bots_canSendMessage) {
            canSend(botUuid(((TLMethod_bots_canSendMessage) req).bot), cb);
            return true;
        }
        if (req instanceof TLMethod_bots_allowSendMessage) {
            allowSend(botUuid(((TLMethod_bots_allowSendMessage) req).bot), cb);
            return true;
        }
        if (req instanceof TLMethod_bots_invokeWebViewCustomMethod) {
            TLMethod_bots_invokeWebViewCustomMethod r =
                    (TLMethod_bots_invokeWebViewCustomMethod) req;
            customMethod(botUuid(r.bot), r.custom_method,
                    r.params == null ? null : r.params.data, cb);
            return true;
        }
        if (req instanceof TLMethod_bots_getBotMenuButton) {
            getMenuButton(botUuid(
                    ((TLMethod_bots_getBotMenuButton) req).user_id), cb);
            return true;
        }
        if (req instanceof TLMethod_bots_setBotMenuButton) {
            TLMethod_bots_setBotMenuButton r = (TLMethod_bots_setBotMenuButton) req;
            setMenuButton(botUuid(r.user_id), r.button, cb);
            return true;
        }
        if (req instanceof TLMethod_bots_getRequestedWebViewButton) {
            // web_app_request_chat: server mints the requested-peer
            // button; without it the bridge event fails closed.
            TLMethod_bots_getRequestedWebViewButton r =
                    (TLMethod_bots_getRequestedWebViewButton) req;
            requestedButton(botUuid(r.bot), r.webapp_req_id, cb);
            return true;
        }
        return false;
    }

    // ---------- launch ----------

    private static void open(String kind, String botId, String appId,
            String shortName, String url, String startParam,
            String platform, String themeParams, boolean writeAllowed,
            TLGen_InputPeer peer, int replyToMsgId, boolean silent,
            boolean compact, boolean fullscreen, RequestDelegate cb) {
        if (botId == null && appId == null) {
            FlashBridge.err(cb, 400, "BOT_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_kind", kind)
                    .put("p_bot", botId == null ? JSONObject.NULL : botId)
                    .put("p_app_id", appId == null ? JSONObject.NULL : appId)
                    .put("p_short_name",
                            shortName == null ? JSONObject.NULL : shortName)
                    .put("p_url", url == null ? JSONObject.NULL : url)
                    .put("p_start_param",
                            startParam == null ? JSONObject.NULL : startParam)
                    .put("p_platform",
                            TextUtils.isEmpty(platform) ? "android" : platform)
                    .put("p_theme_params",
                            themeParams == null ? JSONObject.NULL : themeParams)
                    .put("p_write_allowed", writeAllowed)
                    .put("p_peer_kind", peerKind(peer))
                    .put("p_peer_id", peerUuid(peer) == null
                            ? JSONObject.NULL : peerUuid(peer))
                    .put("p_reply_to_msg_id", replyToMsgId)
                    .put("p_silent", silent)
                    .put("p_compact", compact)
                    .put("p_fullscreen", fullscreen);
            FlashBridge.client().rpc("flash_miniapp_open", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String signed = row == null ? ""
                                    : row.optString("url", "");
                            if (isHttps(signed)) {
                                answer(cb, signed,
                                        row.optLong("query_id", 0),
                                        row.optBoolean("same_origin", true),
                                        row.optBoolean("fullsize", false),
                                        row.optBoolean("fullscreen",
                                                fullscreen),
                                        themeParams);
                            } else {
                                // Server answered without a signed URL:
                                // Admin close/pending/rollout must stay
                                // closed. Never open unsigned.
                                FlashBridge.err(cb, 400,
                                        "BOT_APP_NOT_FOUND");
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            // The RPC is deployed; an error here is a
                            // server decision (miniapp_disabled /
                            // pending / rollout / bot_blocked) or a
                            // transient failure. Opening the known URL
                            // unsigned would bypass Admin allow /
                            // approve / close / percentage, so fail
                            // with the original sheet error surface.
                            FileLog.d("flash_miniapp_open: " + code);
                            FlashBridge.err(cb, 400,
                                    "BOT_APP_NOT_FOUND");
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
        }
    }

    /** Unsigned launch: page loads, no initData authentication.
     *  Kept only for a future explicit caller; launch errors above
     *  must not use it (Admin gate bypass). */
    private static void fallbackOpen(String kind, String url,
            String startParam, String themeParams, boolean fullscreen,
            RequestDelegate cb) {
        if (!isHttps(url)) {
            // app/main/direct launches have no client-known URL
            // (bot_apps is owner-read under RLS): fail with the
            // original error surface instead of a blank sheet.
            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
            return;
        }
        String launch = url;
        if (!TextUtils.isEmpty(startParam)
                && !launch.contains("tgWebAppStartParam")) {
            launch += (launch.contains("?") ? "&" : "?")
                    + "tgWebAppStartParam=" + Uri.encode(startParam);
        }
        answer(cb, launch, newQueryId(), true, false, fullscreen,
                themeParams);
    }

    private static void answer(RequestDelegate cb, String url,
            long queryId, boolean sameOrigin, boolean fullsize,
            boolean fullscreen, String themeParams) {
        TLGen_WebViewResult result = new TLGen_WebViewResult();
        result.query_id = queryId != 0 ? queryId : newQueryId();
        result.url = withBridgeParams(url, themeParams);
        result.same_origin = sameOrigin;
        result.fullsize = fullsize;
        result.fullscreen = fullscreen;
        FlashBridge.ok(cb, result);
    }

    /** Append tgWebApp* fragment params unless the server already did. */
    private static String withBridgeParams(String url, String themeParams) {
        if (url == null || url.contains("tgWebAppVersion")) return url;
        StringBuilder sb = new StringBuilder(url);
        sb.append(url.contains("#") ? "&" : "#");
        sb.append("tgWebAppVersion=").append(WEBAPP_VERSION);
        sb.append("&tgWebAppPlatform=android");
        if (!TextUtils.isEmpty(themeParams)) {
            sb.append("&tgWebAppThemeParams=")
                    .append(Uri.encode(themeParams));
        }
        return sb.toString();
    }

    // ---------- direct link / profile ----------

    private static void getBotApp(String botId, String shortName,
            String appId, RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId == null ? JSONObject.NULL : botId)
                    .put("p_short_name",
                            shortName == null ? JSONObject.NULL : shortName)
                    .put("p_app_id", appId == null ? JSONObject.NULL : appId);
            FlashBridge.client().rpc("flash_miniapp_get_app", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null
                                    || row.optString("app_id", "").isEmpty()) {
                                FlashBridge.err(cb, 400,
                                        "BOT_APP_NOT_FOUND");
                            } else {
                                FlashBridge.ok(cb, botAppResult(row));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400,
                                    "BOT_APP_NOT_FOUND");
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
        }
    }

    /** Owner-only path (bot_apps RLS): lets the bot owner test their
     *  own direct link before the RPC lands; others get the original
     *  fallback (LaunchActivity opens the bot chat). */
    private static void getBotAppFallback(String botId, String shortName,
            RequestDelegate cb) {
        if (botId == null || TextUtils.isEmpty(shortName)) {
            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
            return;
        }
        FlashBridge.client().select("bot_apps",
                "bot_id=eq." + botId + "&short_name=eq."
                        + Uri.encode(shortName)
                        + "&select=id,bot_id,short_name,title,description,url"
                        + "&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (row == null) {
                            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
                            return;
                        }
                        try {
                            JSONObject app = new JSONObject()
                                    .put("app_id", row.optString("id"))
                                    .put("bot_id", row.optString("bot_id"))
                                    .put("short_name",
                                            row.optString("short_name"))
                                    .put("title", row.optString("title"))
                                    .put("description",
                                            row.optString("description"))
                                    .put("url", row.optString("url"))
                                    .put("inactive", false)
                                    .put("request_write_access", false);
                            FlashBridge.ok(cb, botAppResult(app));
                        } catch (Exception e) {
                            FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "BOT_APP_NOT_FOUND");
                    }
                });
    }

    private static TLGen_messages_BotApp botAppResult(JSONObject row) {
        TLGen_messages_BotApp result = new TLGen_messages_BotApp();
        result.inactive = row.optBoolean("inactive", false);
        result.request_write_access =
                row.optBoolean("request_write_access", false);
        TLGen_BotApp app = new TLGen_BotApp_botApp();
        String appUuid = row.optString("app_id", "");
        app.id = appUuid.isEmpty() ? 0 : FlashBridge.longId(appUuid);
        app.access_hash = app.id;
        // short_name/title/description exist on upstream BotApp;
        // reflection keeps this compiling if a layer renames them.
        setField(app, "short_name", row.optString("short_name", ""));
        setField(app, "title", row.optString("title", ""));
        setField(app, "description", row.optString("description", ""));
        result.app = app;
        return result;
    }

    /** Merge has_main_app + app_settings into getFullBot's answer.
     *  Failure is silent: the profile must render exactly as before. */
    static void enrichBotInfo(String botId, TLGen_users_UserFull res,
            TLGen_UserFull_userFull full, TLGen_BotInfo_botInfo info, Runnable done) {
        if (botId == null) { done.run(); return; }
        try {
            FlashBridge.client().rpc("flash_miniapp_bot_info",
                    new JSONObject().put("p_bot", botId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            try {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (row != null) {
                                    if (row.optBoolean("has_main_app", false)
                                            && res != null
                                            && !res.users.isEmpty()
                                            && res.users.get(0)
                                                    instanceof TLGen_User_user) {
                                        ((TLGen_User_user) res.users.get(0))
                                                .bot_has_main_app = true;
                                    }
                                    JSONObject settings =
                                            row.optJSONObject("app_settings");
                                    if (settings != null && info != null) {
                                        TL_bots.botAppSettings s =
                                                new TL_bots.botAppSettings();
                                        if (settings.has("background_color")) {
                                            s.background_color = settings
                                                    .optInt("background_color");
                                            s.flags |= 2;
                                        }
                                        if (settings.has(
                                                "background_dark_color")) {
                                            s.background_dark_color = settings
                                                    .optInt("background_dark_color");
                                            s.flags |= 4;
                                        }
                                        if (settings.has("header_color")) {
                                            s.header_color = settings
                                                    .optInt("header_color");
                                            s.flags |= 8;
                                        }
                                        if (settings.has("header_dark_color")) {
                                            s.header_dark_color = settings
                                                    .optInt("header_dark_color");
                                            s.flags |= 16;
                                        }
                                        if (s.flags != 0) {
                                            // In-memory only: the
                                            // app_settings flags bit
                                            // is not guessed here.
                                            info.app_settings = s;
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                FileLog.e(e);
                            }
                            done.run();
                        }
                        @Override public void onError(int code, String msg) {
                            done.run();
                        }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    // ---------- session: prolong / sendData / write access ----------

    private static void prolong(long queryId, RequestDelegate cb) {
        // The original sheet polls every 60s and dismisses itself on
        // error; answering ok keeps minimize/restore exact (same
        // query_id, live WebView kept by BottomSheetTabs.saveState).
        try {
            FlashBridge.client().rpc("flash_miniapp_prolong",
                    new JSONObject().put("p_query_id", queryId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
        }
    }

    private static void sendData(String botId, String buttonText,
            String data, long randomId, RequestDelegate cb) {
        if (botId == null) {
            FlashBridge.err(cb, 400, "BOT_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_button_text",
                            buttonText == null ? "" : buttonText)
                    .put("p_data", data == null ? "" : data)
                    .put("p_random_id", randomId);
            FlashBridge.client().rpc("flash_miniapp_send_data", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLGen_Updates_updates());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400,
                                    "BOT_WEBVIEW_DATA_NOT_SENT");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void canSend(String botId, RequestDelegate cb) {
        if (botId == null) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolFalse));
            return;
        }
        try {
            FlashBridge.client().rpc("flash_miniapp_can_send",
                    new JSONObject().put("p_bot", botId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            boolean allowed = row != null
                                    && row.optBoolean("allowed", false);
                            FlashBridge.ok(cb, allowed
                                    ? new TLEnumObject<>(TLGen_Bool.boolTrue)
                                    : new TLEnumObject<>(TLGen_Bool.boolFalse));
                        }
                        @Override public void onError(int code, String msg) {
                            // Unknown = not allowed: the original
                            // consent dialog shows, never bypassed.
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolFalse));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolFalse));
        }
    }

    private static void allowSend(String botId, RequestDelegate cb) {
        if (botId == null) {
            FlashBridge.err(cb, 400, "BOT_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_miniapp_allow_send",
                    new JSONObject().put("p_bot", botId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLGen_Updates_updates());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400,
                                    "BOT_WRITE_ACCESS_NOT_GRANTED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void customMethod(String botId, String method,
            String params, RequestDelegate cb) {
        if (botId == null || TextUtils.isEmpty(method)) {
            FlashBridge.err(cb, 400, "BOT_CUSTOM_METHOD_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_method", method)
                    .put("p_params", TextUtils.isEmpty(params)
                            ? new JSONObject() : new JSONObject(params));
            FlashBridge.client().rpc("flash_miniapp_custom_method", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            TLGen_DataJSON result =
                                    new TLGen_DataJSON();
                            Object value = row == null ? null
                                    : row.opt("result");
                            result.data = value == null ? "null"
                                    : String.valueOf(value);
                            FlashBridge.ok(cb, result);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400,
                                    "BOT_CUSTOM_METHOD_UNSUPPORTED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 400, "BOT_CUSTOM_METHOD_INVALID");
        }
    }

    private static void requestedButton(String botId, String reqId,
            RequestDelegate cb) {
        if (botId == null || TextUtils.isEmpty(reqId)) {
            FlashBridge.err(cb, 400, "WEBAPP_REQ_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_webapp_req_id", reqId);
            FlashBridge.client().rpc("flash_miniapp_requested_button",
                    args, new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String url = row == null ? ""
                                    : row.optString("url", "");
                            if (!isHttps(url)) {
                                FlashBridge.err(cb, 400,
                                        "WEBAPP_REQ_ID_INVALID");
                                return;
                            }
                            TL_keyboard.TL_keyboardButton button =
                                    new TL_keyboard.TL_keyboardButton();
                            button.text = row.optString("text", "");
                            TL_keyboard.TL_buttonTypeSimpleWebView type =
                                    new TL_keyboard.TL_buttonTypeSimpleWebView();
                            type.url = url;
                            button.type = type;
                            FlashBridge.ok(cb, button);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400,
                                    "WEBAPP_REQ_ID_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- menu button (owner edit surface) ----------

    private static void getMenuButton(String botId, RequestDelegate cb) {
        if (botId == null) {
            FlashBridge.err(cb, 400, "BOT_INVALID");
            return;
        }
        FlashBridge.selectBots("id=eq." + botId,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject bot = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        JSONObject menu = bot == null ? null
                                : bot.optJSONObject("menu_button");
                        String type = menu == null ? "default"
                                : menu.optString("type", "default");
                        if ("commands".equals(type)) {
                            FlashBridge.ok(cb,
                                    new TLGen_BotMenuButton_botMenuButtonCommands());
                        } else if ("web_app".equals(type)
                                && isHttps(menu.optString("url", ""))) {
                            TLGen_BotMenuButton_botMenuButton button =
                                    new TLGen_BotMenuButton_botMenuButton();
                            button.text = menu.optString("text", "Menu");
                            button.url = menu.optString("url", "");
                            FlashBridge.ok(cb, button);
                        } else {
                            FlashBridge.ok(cb,
                                    new TLGen_BotMenuButton_botMenuButtonDefault());
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 400, "BOT_INVALID");
                    }
                });
    }

    private static void setMenuButton(String botId,
            TLGen_BotMenuButton button, RequestDelegate cb) {
        if (botId == null || button == null) {
            FlashBridge.err(cb, 400, "BOT_INVALID");
            return;
        }
        String type = "default";
        String text = null;
        String url = null;
        if (button instanceof TLGen_BotMenuButton_botMenuButtonCommands) {
            type = "commands";
        } else if (button instanceof TLGen_BotMenuButton_botMenuButton) {
            type = "web_app";
            text = ((TLGen_BotMenuButton_botMenuButton) button).text;
            url = ((TLGen_BotMenuButton_botMenuButton) button).url;
            if (!isHttps(url) || TextUtils.isEmpty(text)) {
                FlashBridge.err(cb, 400, "BOT_MENU_BUTTON_INVALID");
                return;
            }
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_bot", botId)
                    .put("p_type", type)
                    .put("p_text", text == null ? JSONObject.NULL : text)
                    .put("p_url", url == null ? JSONObject.NULL : url);
            FlashBridge.client().rpc("flash_miniapp_set_menu_button",
                    args, new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403,
                                    "BOT_MENU_BUTTON_NOT_SAVED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- helpers ----------

    private static boolean isHttps(String url) {
        return url != null && url.startsWith("https://")
                && url.length() > 8;
    }

    private static long newQueryId() {
        long id = UUID.randomUUID().getMostSignificantBits()
                & ((1L << 53) - 1);
        return id == 0 ? 1 : id;
    }

    private static String theme(TLGen_DataJSON themeParams) {
        return themeParams == null ? null : themeParams.data;
    }

    private static int replyId(TLGen_InputReplyTo replyTo) {
        try {
            if (replyTo == null) return 0;
            Field f = replyTo.getClass().getField("reply_to_msg_id");
            return f.getInt(replyTo);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String botUuid(TLGen_InputUser input) {
        if (input instanceof TLGen_InputUser_inputUser) {
            return FlashBridge.uuidForLong(
                    ((TLGen_InputUser_inputUser) input).user_id);
        }
        return null;
    }

    /** {botUuid, appUuid, shortName} from either InputBotApp form. */
    private static String[] appRef(TLGen_InputBotApp app) {
        String[] out = new String[3];
        if (app instanceof TLGen_InputBotApp_inputBotAppID) {
            out[1] = FlashBridge.uuidForLong(
                    ((TLGen_InputBotApp_inputBotAppID) app).id);
        } else if (app instanceof TLGen_InputBotApp_inputBotAppShortName) {
            TLGen_InputBotApp_inputBotAppShortName named =
                    (TLGen_InputBotApp_inputBotAppShortName) app;
            out[0] = botUuid(named.bot_id);
            out[2] = named.short_name;
        }
        return out;
    }

    private static String peerKind(TLGen_InputPeer peer) {
        if (peer instanceof TLGen_InputPeer_inputPeerUser) return "user";
        if (peer instanceof TLGen_InputPeer_inputPeerChat) return "chat";
        if (peer instanceof TLGen_InputPeer_inputPeerChannel) return "channel";
        return null;
    }

    private static String peerUuid(TLGen_InputPeer peer) {
        if (peer instanceof TLGen_InputPeer_inputPeerUser) {
            return FlashBridge.uuidForLong(
                    ((TLGen_InputPeer_inputPeerUser) peer).user_id);
        }
        if (peer instanceof TLGen_InputPeer_inputPeerChat) {
            return FlashBridge.uuidForLong(
                    ((TLGen_InputPeer_inputPeerChat) peer).chat_id);
        }
        if (peer instanceof TLGen_InputPeer_inputPeerChannel) {
            return FlashBridge.uuidForLong(
                    ((TLGen_InputPeer_inputPeerChannel) peer).channel_id);
        }
        return null;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field f = target.getClass().getField(name);
            f.set(target, value);
        } catch (Exception e) {
            FileLog.d("FlashMiniApp field " + name + ": " + e);
        }
    }
}

