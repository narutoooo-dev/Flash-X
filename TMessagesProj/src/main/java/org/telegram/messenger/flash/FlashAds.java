package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLEnumObject;
import org.telegram.tgnet.TLRPC;

import java.nio.ByteBuffer;
import java.util.UUID;

/**
 * Flash Ads behind the ORIGINAL sponsored-message surfaces only:
 * ChatActivity sponsored cell (TL_messages_getSponsoredMessages /
 * view / click / report), ChannelMonetizationLayout switch-off
 * (TL_channels_restrictSponsoredMessages) and its original
 * "Buy Ads" button. No external ads site, no
 * invented screen: the advertiser flow reuses original components
 * in FlashAdsActivity. Targeting is public channels only and the
 * server counts/bills unique impressions; Premium sees no ads.
 */
public final class FlashAds {

    private FlashAds() {}

    public interface JsonCallback {
        void onResult(JSONObject result, String error);
    }

    public interface ArrayCallback {
        void onResult(JSONArray result, String error);
    }

    public interface MonetizationListener {
        void onRealtime(String table, JSONObject record);
    }

    private static volatile MonetizationListener monetizationListener;

    public static void setMonetizationListener(
            MonetizationListener listener) {
        monetizationListener = listener;
    }

    /** Called by FlashBridge realtime for ads/wallet/stars tables. */
    static void onRealtime(String table, JSONObject record) {
        MonetizationListener l = monetizationListener;
        if (l != null) l.onRealtime(table, record);
    }

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TLMethod_messages_getSponsoredMessages) {
            serve((TLMethod_messages_getSponsoredMessages) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_viewSponsoredMessage) {
            tokenRpc("flash_ads_view",
                    ((TLMethod_messages_viewSponsoredMessage) request).random_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_clickSponsoredMessage) {
            tokenRpc("flash_ads_click",
                    ((TLMethod_messages_clickSponsoredMessage) request).random_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_reportSponsoredMessage) {
            report((TLMethod_messages_reportSponsoredMessage) request, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_restrictSponsoredMessages) {
            TLMethod_channels_restrictSponsoredMessages req =
                    (TLMethod_channels_restrictSponsoredMessages) request;
            String chatUuid = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatUuid == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                return true;
            }
            try {
                JSONObject args = new JSONObject()
                        .put("p_chat", chatUuid)
                        .put("p_enabled", !req.restricted);
                FlashBridge.client().rpc("flash_ads_channel_set_enabled", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLGen_Updates_updates());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, "ADS_CHANNEL_FORBIDDEN");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ADS_FAILED");
            }
            return true;
        }
        if (request instanceof TLMethod_payments_getStarsRevenueAdsAccountUrl) {
            // The original Buy Ads button must never open an external
            // ads site. ChannelMonetizationLayout now opens the
            // in-app Flash Ads flow instead; any other caller gets a
            // specific refusal, never a URL.
            FlashBridge.err(cb, 403, "ADS_IN_APP_ONLY");
            return true;
        }
        return false;
    }

    private static void serve(TLMethod_messages_getSponsoredMessages req,
                              RequestDelegate cb) {
        String chatUuid = null;
        if (req.peer instanceof TLGen_InputPeer_inputPeerChannel) {
            chatUuid = FlashBridge.uuidForLong(
                    ((TLGen_InputPeer_inputPeerChannel) req.peer).channel_id);
        }
        if (chatUuid == null || !FlashBridge.client().isLoggedIn()) {
            // Bots/private chats/groups: never targeted, original
            // empty shape (no error banner).
            FlashBridge.ok(cb, new TLGen_messages_SponsoredMessages_sponsoredMessagesEmpty());
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatUuid);
            FlashBridge.client().rpc("flash_ads_serve", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject o = unwrap(rows);
                            JSONObject ad = o == null ? null
                                    : o.optJSONObject("ad");
                            if (ad == null) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_SponsoredMessages_sponsoredMessagesEmpty());
                                return;
                            }
                            TLGen_SponsoredMessage msg =
                                    new TLGen_SponsoredMessage();
                            msg.random_id = uuidBytes(
                                    ad.optString("token", ""));
                            msg.title = ad.optString("title", "");
                            msg.message = ad.optString("text", "");
                            msg.url = ad.optString("url", "");
                            msg.can_report = ad.optBoolean("can_report", true);
                            msg.sponsor_info = ar()
                                    ? "إعلان Flash Ads على خادمنا. يظهر في القنوات العامة فقط، ولا يُستهدف به أي محادثة خاصة."
                                    : "A Flash Ads message on our server. It appears in public channels only; private chats are never targeted.";
                            TLGen_messages_SponsoredMessages res =
                                    new TLGen_messages_SponsoredMessages_sponsoredMessages();
                            res.posts_between = o.optInt("posts_between", 10);
                            res.flags |= 1;
                            res.messages.add(msg);
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            // Serving must never banner an error over a
                            // working channel.
                            FlashBridge.ok(cb,
                                    new TLGen_messages_SponsoredMessages_sponsoredMessagesEmpty());
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLGen_messages_SponsoredMessages_sponsoredMessagesEmpty());
        }
    }

    private static void tokenRpc(String fn, byte[] randomId,
                                 RequestDelegate cb) {
        String token = bytesUuid(randomId);
        if (token == null) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_token", token);
            FlashBridge.client().rpc(fn, args,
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

    private static void report(TLMethod_messages_reportSponsoredMessage req,
                               RequestDelegate cb) {
        String token = bytesUuid(req.random_id);
        if (req.option == null || req.option.length == 0) {
            // Original ReportBottomSheet options page.
            TLGen_channels_SponsoredMessageReportResult_sponsoredMessageReportResultChooseOption res =
                    new TLGen_channels_SponsoredMessageReportResult_sponsoredMessageReportResultChooseOption();
            res.title = ar() ? "الإبلاغ عن هذا الإعلان" : "Report this ad";
            String[][] options = ar()
                    ? new String[][]{
                        {"محتوى غير مناسب", "inappropriate"},
                        {"محتوى مضلل أو احتيالي", "misleading"},
                        {"إعلان مزعج أو متكرر", "spam"},
                        {"سبب آخر", "other"}}
                    : new String[][]{
                        {"Inappropriate content", "inappropriate"},
                        {"Misleading or fraudulent", "misleading"},
                        {"Spam or repetitive", "spam"},
                        {"Other reason", "other"}};
            for (String[] pair : options) {
                TLGen_SponsoredMessageReportOption option =
                        new TLGen_SponsoredMessageReportOption();
                option.text = pair[0];
                option.option = pair[1].getBytes(java.nio.charset.StandardCharsets.UTF_8);
                res.options.add(option);
            }
            FlashBridge.ok(cb, res);
            return;
        }
        if (token == null) {
            FlashBridge.ok(cb,
                    new TLGen_channels_SponsoredMessageReportResult_sponsoredMessageReportResultReported());
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_token", token)
                    .put("p_reason", new String(req.option,
                            java.nio.charset.StandardCharsets.UTF_8));
            FlashBridge.client().rpc("flash_ads_report", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLGen_channels_SponsoredMessageReportResult_sponsoredMessageReportResultReported());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "ADS_REPORT_FAILED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "ADS_REPORT_FAILED");
        }
    }

    // ---------- Advertiser / owner UI API (original components) ----------

    public static void config(int account, JsonCallback cb) {
        rpcObject(account, "flash_ads_config", new JSONObject(), cb);
    }

    public static void searchChannels(int account, String query,
                                      ArrayCallback cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_query", query == null ? "" : query)
                    .put("p_limit", 50);
            rpcArray(account, "flash_ads_search_channels", args, cb);
        } catch (Exception e) {
            cb.onResult(null, "FLASH_ADS_FAILED");
        }
    }

    public static void myCampaigns(int account, ArrayCallback cb) {
        rpcArray(account, "flash_ads_my", new JSONObject(), cb);
    }

    public static void create(int account, String text, String username,
                              JSONArray targetChatIds, long budgetNano,
                              long viewsCap, int days, JsonCallback cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_text", text)
                    .put("p_promote_username", username)
                    .put("p_target_chat_ids", targetChatIds)
                    .put("p_budget_nano", budgetNano)
                    .put("p_views_cap", viewsCap)
                    .put("p_days", days);
            rpcObject(account, "flash_ads_create", args, cb);
        } catch (Exception e) {
            cb.onResult(null, "FLASH_ADS_FAILED");
        }
    }

    /** Advertiser stop: refunds unspent hold to GRAM wallet. */
    public static void stop(int account, String campaignId,
                            JsonCallback cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_campaign", campaignId);
            rpcObject(account, "flash_ads_stop", args, cb);
        } catch (Exception e) {
            cb.onResult(null, "FLASH_ADS_FAILED");
        }
    }

    public static void pause(int account, String campaignId, boolean pause,
                             JsonCallback cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_campaign", campaignId)
                    .put("p_pause", pause);
            rpcObject(account, "flash_ads_pause", args, cb);
        } catch (Exception e) {
            cb.onResult(null, "FLASH_ADS_FAILED");
        }
    }

    public static void channelStats(int account, String chatUuid,
                                    JsonCallback cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatUuid);
            rpcObject(account, "flash_ads_channel_stats", args, cb);
        } catch (Exception e) {
            cb.onResult(null, "FLASH_ADS_FAILED");
        }
    }

    private static void rpcObject(int account, String fn, JSONObject args,
                                  JsonCallback cb) {
        FlashBridge.clientFor(account).rpc(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onResult(unwrap(rows), null);
                    }
                    @Override public void onError(int code, String msg) {
                        cb.onResult(null, errorCode(msg));
                    }
                });
    }

    private static void rpcArray(int account, String fn, JSONObject args,
                                 ArrayCallback cb) {
        FlashBridge.clientFor(account).rpc(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cb.onResult(unwrapArray(rows), null);
                    }
                    @Override public void onError(int code, String msg) {
                        cb.onResult(null, errorCode(msg));
                    }
                });
    }

    /** Map server exception names to specific client error codes. */
    static String errorCode(String msg) {
        String m = msg == null ? "" : msg;
        if (m.contains("insufficient_gram_balance")) return "ADS_INSUFFICIENT_GRAM";
        if (m.contains("ad_text_invalid")) return "ADS_TEXT_INVALID";
        if (m.contains("ad_text_link_not_allowed")) return "ADS_TEXT_LINK";
        if (m.contains("promote_username_not_found")) return "ADS_USERNAME_NOT_FOUND";
        if (m.contains("ad_target_channel_ineligible")) return "ADS_TARGET_INELIGIBLE";
        if (m.contains("ad_targets_invalid")) return "ADS_TARGETS_INVALID";
        if (m.contains("ad_budget_too_small")) return "ADS_BUDGET_TOO_SMALL";
        if (m.contains("ad_views_cap_invalid")) return "ADS_VIEWS_INVALID";
        if (m.contains("ad_duration_invalid")) return "ADS_DURATION_INVALID";
        if (m.contains("ads_disabled")) return "ADS_DISABLED";
        if (m.contains("account_restricted")) return "ACCOUNT_RESTRICTED";
        if (m.contains("wallet_frozen")) return "WALLET_FROZEN";
        if (m.contains("campaign_state_invalid")) return "ADS_CAMPAIGN_STATE";
        if (m.contains("campaign_not_found")) return "ADS_CAMPAIGN_NOT_FOUND";
        return "FLASH_ADS_FAILED";
    }

    static JSONObject unwrap(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject o = rows.optJSONObject(0);
        if (o != null) return o;
        try {
            return new JSONObject(rows.optString(0));
        } catch (Exception e) {
            return null;
        }
    }

    static JSONArray unwrapArray(JSONArray rows) {
        if (rows == null || rows.length() == 0) return new JSONArray();
        JSONArray a = rows.optJSONArray(0);
        if (a != null) return a;
        try {
            return new JSONArray(rows.optString(0));
        } catch (Exception e) {
            return rows;
        }
    }

    static byte[] uuidBytes(String uuid) {
        try {
            UUID u = UUID.fromString(uuid);
            ByteBuffer b = ByteBuffer.allocate(16);
            b.putLong(u.getMostSignificantBits());
            b.putLong(u.getLeastSignificantBits());
            return b.array();
        } catch (Exception e) {
            return new byte[16];
        }
    }

    static String bytesUuid(byte[] bytes) {
        if (bytes == null || bytes.length != 16) return null;
        ByteBuffer b = ByteBuffer.wrap(bytes);
        return new UUID(b.getLong(), b.getLong()).toString();
    }

    static boolean ar() {
return LocaleController.isRTL;
    }
}
