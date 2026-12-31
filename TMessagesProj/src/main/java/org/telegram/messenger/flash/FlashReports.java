package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLEnumObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Reports end-to-end behind the ORIGINAL report surfaces only
 * (ReportBottomSheet, profile-photo alert, report-spam bar, reaction
 * report, channel participant report). No new screens.
 *
 * Root cause fixed here: the old handler inserted a non-existent
 * "reason" column and omitted the NOT NULL target_type/category
 * columns, so PostgREST rejected every report and Admin stayed empty,
 * while some original surfaces still showed a fake "sent" bulletin.
 *
 * Flow mirrors the original server protocol: empty option ->
 * reportResultChooseOption (original reason list) -> chosen option ->
 * reportResultAddComment (optional comment) -> only then is the row
 * written and reportResultReported returned. Any server failure is a
 * TL error, never a fake success, so the original sheet stays usable
 * for retry.
 *
 * Writes go through submit_report (migration v39: validates the
 * reporter, resolves message/story sender + chat, snapshots ONLY the
 * reported context for Admin, de-duplicates retries). Until v39 is
 * applied the RPC is missing (PGRST202/404) and we fall back to a
 * direct insert with the exact live columns, so reports still reach
 * Admin instead of being lost.
 */
final class FlashReports {

    private FlashReports() {}

    // Category keys stored in reports.category. The first eight are the
    // live check constraint; pornography/illegal_drugs/personal_details/
    // geo_irrelevant are added by v39 (fallback insert maps them to
    // "other" with the exact key prefixed to details, losing nothing).
    // Exact current original order (Naruto screenshot 2026-12-30).
    // Direct R.string references only (original Telegram pattern).
    // NEVER resolve string resources by reflection/name here: release
    // builds run R8 (minifyEnabled+shrinkResources), which inlines and
    // removes unreferenced R.string fields and shrinks the resources
    // themselves, so R.string.class.getField(key) threw and the catch
    // returned the raw key (e.g. ReportReasonSpam) on device.
    private static final String[] OPTIONS = {
            "dislike",
            "child_safety",
            "violence",
            "illegal_goods_services",
            "illegal_adult_content",
            "personal_data",
            "scam",
            "copyright",
            "spam",
            "other",
            "takedown_request",
    };

    private static final int[] OPTION_TEXT_RES = {
            R.string.ReportReasonDislike,
            R.string.ReportReasonChildAbuse,
            R.string.ReportReasonViolence,
            R.string.ReportReasonIllegalGoods,
            R.string.ReportReasonIllegalAdult,
            R.string.ReportReasonPersonalData,
            R.string.ReportReasonScam,
            R.string.ReportReasonCopyright,
            R.string.ReportReasonSpam,
            R.string.ReportReasonOther,
            R.string.ReportReasonTakedown,
    };

    private static final String[][] SUBOPTIONS = {
        {"just_dislike","offensive","harassment","hate"},
        {"csam","minor_sexual","child_exploitation","child_other"},
        {"threats","graphic","incitement","harassment"},
        {"drugs","weapons","stolen","illegal_other"},
        {"nonconsensual","minor_sexual","illegal_pornography","adult_other"},
        {"my_data","others_data","private_media","contact_location"},
        {"financial_scam","impersonation","fake_giveaway","phishing"},
        {"my_copyright","others_copyright","trademark","ip_other"},
        {"unsolicited","advertising","automated","spam_other"},
        {"something_else"},
        {"content_about_me","my_media","defamation","takedown_other"},
    };

    private static final int[][] SUBOPTION_TEXT_RES = {
        {R.string.ReportSubJustDislike, R.string.ReportSubOffensive, R.string.ReportSubHarassment, R.string.ReportSubHate},
        {R.string.ReportSubCsam, R.string.ReportSubMinorSexual, R.string.ReportSubChildExploitation, R.string.ReportSubChildOther},
        {R.string.ReportSubThreats, R.string.ReportSubGraphic, R.string.ReportSubIncitement, R.string.ReportSubHarassment},
        {R.string.ReportSubDrugs, R.string.ReportSubWeapons, R.string.ReportSubStolen, R.string.ReportSubIllegalOther},
        {R.string.ReportSubNonconsensual, R.string.ReportSubMinorSexual, R.string.ReportSubIllegalPornography, R.string.ReportSubAdultOther},
        {R.string.ReportSubMyData, R.string.ReportSubOthersData, R.string.ReportSubPrivateMedia, R.string.ReportSubContactLocation},
        {R.string.ReportSubFinancialScam, R.string.ReportSubImpersonation, R.string.ReportSubFakeGiveaway, R.string.ReportSubPhishing},
        {R.string.ReportSubMyCopyright, R.string.ReportSubOthersCopyright, R.string.ReportSubTrademark, R.string.ReportSubIpOther},
        {R.string.ReportSubUnsolicited, R.string.ReportSubAdvertising, R.string.ReportSubAutomated, R.string.ReportSubSpamOther},
        {R.string.ReportSubSomethingElse},
        {R.string.ReportSubContentAboutMe, R.string.ReportSubMyMedia, R.string.ReportSubDefamation, R.string.ReportSubTakedownOther},
    };

    private static String text(int res) {
        return LocaleController.getString(res);
    }

    private static int categoryIndex(String c) {
        for (int i = 0; i < OPTIONS.length; i++) if (OPTIONS[i].equals(c)) return i;
        return -1;
    }

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TLMethod_messages_report) {
            TLMethod_messages_report req = (TLMethod_messages_report) request;
            reportFlow(req.peer, req.id, req.option, req.message, "message", cb);
            return true;
        }
        if (request instanceof TLMethod_stories_report) {
            TLMethod_stories_report req = (TLMethod_stories_report) request;
            reportFlow(req.peer, req.id, req.option, req.message, "story", cb);
            return true;
        }
        if (request instanceof TLMethod_ephemeral_reportMessage) {
            TLMethod_ephemeral_reportMessage req = (TLMethod_ephemeral_reportMessage) request;
            ArrayList<Integer> ids = new ArrayList<>();
            if (req.id != 0) ids.add(req.id);
            reportFlow(req.peer, ids, req.option, req.message, "message", cb);
            return true;
        }
        if (request instanceof TLMethod_account_reportPeer) {
            TLMethod_account_reportPeer req = (TLMethod_account_reportPeer) request;
            submitPeer(req.peer, null, null, categoryOf(req.reason),
                    req.message, "user", cb);
            return true;
        }
        if (request instanceof TLMethod_account_reportProfilePhoto) {
            TLMethod_account_reportProfilePhoto req =
                    (TLMethod_account_reportProfilePhoto) request;
            String ref = req.photo_id == null ? null
                    : "photo:" + req.photo_id.id;
            submitPeer(req.peer, null, ref, categoryOf(req.reason),
                    req.message, "photo", cb);
            return true;
        }
        if (request instanceof TLMethod_messages_reportSpam) {
            // Report-spam bar / block+report: a real spam report row.
            submitPeer(((TLMethod_messages_reportSpam) request).peer,
                    null, null, "spam", "", "user", cb);
            return true;
        }
        if (request instanceof TLMethod_messages_reportNotSpam) {
            // "Not spam" only hides the bar locally in the original app;
            // it must not create (or delete) a moderation report.
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return true;
        }
        if (request instanceof TLMethod_channels_reportSpam) {
            TLMethod_channels_reportSpam req =
                    (TLMethod_channels_reportSpam) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            String messageId = req.id == null || req.id.isEmpty() ? null
                    : FlashBridge.uuidForInt(req.id.get(0));
            FlashBridge.peerIds(req.participant, (authorId, peerChatId, peer) ->
                    submit("message", authorId, chatId, messageId, null,
                            "spam", "", cb, true));
            return true;
        }
        if (request instanceof TLMethod_messages_reportReaction) {
            TLMethod_messages_reportReaction req =
                    (TLMethod_messages_reportReaction) request;
            String authorId = req.reaction_peer
                    instanceof TLGen_InputPeer_inputPeerUser
                    ? FlashBridge.uuidForLong(
                            ((TLGen_InputPeer_inputPeerUser)
                                    req.reaction_peer).user_id)
                    : null;
            String messageId = FlashBridge.uuidForInt(req.id);
            FlashBridge.peerIds(req.peer, (peerAuthorId, chatId, peer) ->
                    submit("reaction", authorId, chatId, messageId, null,
                            "spam", "", cb, true));
            return true;
        }
        if (request instanceof TLMethod_messages_reportEncryptedSpam) {
            // Secret chats do not exist on our server; fail honestly
            // instead of pretending a report was filed.
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return true;
        }
        return false;
    }

    /** Original server-driven ReportResult protocol: reasons -> sub-reasons -> comment. */
    private static void reportFlow(TLGen_InputPeer peer,
                                   ArrayList<Integer> ids, byte[] option,
                                   String message, String kind,
                                   RequestDelegate cb) {
        String chosen = option == null || option.length == 0 ? ""
                : new String(option, StandardCharsets.UTF_8).trim();
        if (chosen.isEmpty()) {
            chooseTitle(peer, ids, kind, title -> {
                TLGen_ReportResult_reportResultChooseOption res = new TLGen_ReportResult_reportResultChooseOption();
                res.title = title;
                for (int i = 0; i < OPTIONS.length; i++) {
                    TLGen_MessageReportOption item = new TLGen_MessageReportOption();
                    item.text = text(OPTION_TEXT_RES[i]);
                    item.option = OPTIONS[i].getBytes(StandardCharsets.UTF_8);
                    res.options.add(item);
                }
                FlashBridge.ok(cb, res);
            });
            return;
        }
        boolean finalStep = chosen.endsWith(":comment");
        String path = finalStep ? chosen.substring(0, chosen.length() - 8) : chosen;
        String[] parts = path.split(":", 2);
        String category = parts[0];
        String subcategory = parts.length > 1 ? parts[1] : "";
        int idx = categoryIndex(category);
        if (idx < 0) { category = "other"; idx = categoryIndex(category); subcategory = "something_else"; }
        String details = message == null ? "" : message.trim();
        if (!finalStep && subcategory.isEmpty()) {
            TLGen_ReportResult_reportResultChooseOption res = new TLGen_ReportResult_reportResultChooseOption();
            res.title = text(OPTION_TEXT_RES[idx]);
            for (int i = 0; i < SUBOPTIONS[idx].length; i++) {
                TLGen_MessageReportOption item = new TLGen_MessageReportOption();
                item.text = text(SUBOPTION_TEXT_RES[idx][i]);
                item.option = (category + ":" + SUBOPTIONS[idx][i]).getBytes(StandardCharsets.UTF_8);
                res.options.add(item);
            }
            FlashBridge.ok(cb, res);
            return;
        }
        if (!finalStep && details.isEmpty()) {
            TLGen_ReportResult_reportResultAddComment res = new TLGen_ReportResult_reportResultAddComment();
            res.optional = !("other".equals(category) || "takedown_request".equals(category));
            res.option = (category + ":" + subcategory + ":comment").getBytes(StandardCharsets.UTF_8);
            FlashBridge.ok(cb, res);
            return;
        }
        String messageId = ids == null || ids.isEmpty() ? null : FlashBridge.uuidForInt(ids.get(0));
        String type = "story".equals(kind) ? "story" : messageId != null ? "message" : "user";
        String ref = "story".equals(kind) && messageId != null ? "story:" + messageId : null;
        submitPeer(peer, "message".equals(type) ? messageId : null, ref,
                category, details, type, cb, false, subcategory);
    }

    private interface TitleCallback { void run(String title); }

    private static void chooseTitle(TLGen_InputPeer peer, ArrayList<Integer> ids,
                                    String kind, TitleCallback done) {
        if ("story".equals(kind)) { done.run(text(R.string.ReportWhatWrongStory)); return; }
        if (ids != null && !ids.isEmpty()) { done.run(text(R.string.ReportWhatWrongMessage)); return; }
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId != null) {
                FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            String t = rows.length() > 0 ? rows.optJSONObject(0).optString("type", "") : "";
                            done.run(text("channel".equals(t) ? R.string.ReportWhatWrongChannel : R.string.ReportWhatWrongGroup));
                        }
                        @Override public void onError(int code, String msg) { done.run(text(R.string.ReportWhatWrongGroup)); }
                    });
            } else if (authorId != null) {
                FlashBridge.client().select("bots", "id=eq." + authorId + "&select=id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done.run(text(rows.length() > 0 ? R.string.ReportWhatWrongBot : R.string.ReportWhatWrongUser));
                        }
                        @Override public void onError(int code, String msg) { done.run(text(R.string.ReportWhatWrongUser)); }
                    });
            } else done.run(text(R.string.ReportWhatWrongUser));
        });
    }

    private static void submitPeer(TLGen_InputPeer peer, String messageId,
                                   String ref, String category,
                                   String details, String type,
                                   RequestDelegate cb) {
        submitPeer(peer, messageId, ref, category, details, type, cb, true);
    }

    private static void submitPeer(TLGen_InputPeer peer, String messageId,
                                   String ref, String category,
                                   String details, String type,
                                   RequestDelegate cb, boolean boolResult) {
        submitPeer(peer, messageId, ref, category, details, type, cb, boolResult, "");
    }
    private static void submitPeer(TLGen_InputPeer peer, String messageId,
                                   String ref, String category,
                                   String details, String type,
                                   RequestDelegate cb, boolean boolResult,
                                   String subcategory) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            String targetType = type;
            if (chatId != null && ("user".equals(type)
                    || "photo".equals(type))) {
                targetType = "chat";
            }
            submit(targetType, authorId, chatId, messageId, ref,
                    category, details, cb, boolResult, subcategory);
        });
    }

    private static void submit(String targetType, String authorId,
                               String chatId, String messageId, String ref,
                               String category, String details,
                               RequestDelegate cb, boolean boolResult) {
        submit(targetType, authorId, chatId, messageId, ref, category, details, cb, boolResult, "");
    }
    private static void submit(String targetType, String authorId,
                               String chatId, String messageId, String ref,
                               String category, String details,
                               RequestDelegate cb, boolean boolResult,
                               String subcategory) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        if (authorId != null && authorId.equals(me)
                && chatId == null && messageId == null) {
            FlashBridge.err(cb, 400, "REPORT_SELF");
            return;
        }
        // A bot peer id is a bots.id, not a profiles.id: filing it as
        // target_user_id would violate the FK and lose the report.
        // Resolve it to a bot report (target_ref = bot username/id,
        // which admin_report_action already understands).
        if (authorId != null) {
            FlashBridge.client().select("bots",
                    "id=eq." + authorId + "&select=id,username",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (bot == null) {
                                write(targetType, authorId, chatId,
                                        messageId, ref, category, details,
                                        cb, boolResult, subcategory);
                            } else {
                                String botRef = bot.optString("username", "");
                                if (botRef.isEmpty() || "null".equals(botRef)) {
                                    botRef = bot.optString("id", authorId);
                                }
                                String type = "user".equals(targetType)
                                        ? "bot" : targetType;
                                write(type, null, chatId, messageId,
                                        ref != null ? ref : botRef,
                                        category, details, cb, boolResult, subcategory);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            write(targetType, authorId, chatId, messageId,
                                    ref, category, details, cb, boolResult, subcategory);
                        }
                    });
        } else {
            write(targetType, null, chatId, messageId, ref, category,
                    details, cb, boolResult, subcategory);
        }
    }

    private static void write(String targetType, String authorId,
                              String chatId, String messageId, String ref,
                              String category, String details,
                              RequestDelegate cb, boolean boolResult,
                              String subcategory) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_target_type", targetType)
                    .put("p_category", category)
                    .put("p_subcategory", subcategory == null ? "" : subcategory)
                    .put("p_details", details == null ? "" : details);
            args.put("p_target_user",
                    authorId == null ? JSONObject.NULL : authorId);
            args.put("p_target_chat",
                    chatId == null ? JSONObject.NULL : chatId);
            args.put("p_target_message",
                    messageId == null ? JSONObject.NULL : messageId);
            args.put("p_target_ref", ref == null ? JSONObject.NULL : ref);
            FlashBridge.client().rpc("submit_report_v2", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done(cb, boolResult);
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            // v39 not applied yet: fall back to the
                            // exact live columns so the report is
                            // never lost. Any other error is real.
                            if (code == 404 || m.contains("PGRST202")
                                    || m.contains("submit_report")) {
                                insertDirect(targetType, authorId, chatId,
                                        messageId, ref, category, details,
                                        cb, boolResult, subcategory);
                            } else {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void insertDirect(String targetType, String authorId,
                                     String chatId, String messageId,
                                     String ref, String category,
                                     String details, RequestDelegate cb,
                                     boolean boolResult, String subcategory) {
        try {
            // Live check constraints (pre-v39): map newer types /
            // categories onto allowed values, keeping the exact key
            // in details/target_ref so Admin loses no information.
            String type = targetType;
            String exactRef = ref;
            if ("story".equals(type) || "reaction".equals(type)
                    || "photo".equals(type) || "sticker".equals(type)) {
                if (exactRef == null) {
                    exactRef = type + ":" + (messageId != null
                            ? messageId : String.valueOf(authorId));
                }
                type = messageId != null && !"story".equals(targetType)
                        ? "message" : authorId != null ? "user"
                        : chatId != null ? "chat" : "message";
            }
            String cat = category;
            String text = details == null ? "" : details;
            if (!isLiveCategory(cat)) {
                text = ("[" + cat + "] " + text).trim();
                cat = "other";
            }
            if (text.length() > 2000) text = text.substring(0, 2000);
            if (exactRef != null && exactRef.length() > 128) {
                exactRef = exactRef.substring(0, 128);
            }
            JSONObject row = new JSONObject()
                    .put("reporter_id", FlashBridge.client().getUserId())
                    .put("target_type", type)
                    .put("category", cat)
                    .put("subcategory", subcategory == null || subcategory.isEmpty() ? JSONObject.NULL : subcategory)
                    .put("details", text)
                    .put("status", "open");
            if (authorId != null) row.put("target_user_id", authorId);
            if (chatId != null) row.put("target_chat_id", chatId);
            if (messageId != null && !"story".equals(targetType)) {
                row.put("target_message_id", messageId);
            }
            if (exactRef != null) row.put("target_ref", exactRef);
            FlashBridge.client().insert("reports", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            done(cb, boolResult);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void done(RequestDelegate cb, boolean boolResult) {
        if (boolResult) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
        } else {
            FlashBridge.ok(cb, new TLGen_ReportResult_reportResultReported());
        }
    }

    private static boolean isCategory(String c) {
        return isLiveCategory(c) || categoryIndex(c) >= 0
                || "pornography".equals(c) || "illegal_drugs".equals(c)
                || "personal_details".equals(c) || "geo_irrelevant".equals(c);
    }

    private static boolean isLiveCategory(String c) {
        return categoryIndex(c) >= 0 || "fake".equals(c)
                || "impersonation".equals(c) || "pornography".equals(c)
                || "illegal_drugs".equals(c) || "personal_details".equals(c)
                || "geo_irrelevant".equals(c);
    }

    private static String categoryOf(TLGen_ReportReason reason) {
        if (reason == TLGen_ReportReason.inputReportReasonSpam) return "spam";
        if (reason == TLGen_ReportReason.inputReportReasonFake) return "fake";
        if (reason == TLGen_ReportReason.inputReportReasonViolence) return "violence";
        if (reason == TLGen_ReportReason.inputReportReasonChildAbuse) return "child_safety";
        if (reason == TLGen_ReportReason.inputReportReasonPornography) return "pornography";
        if (reason == TLGen_ReportReason.inputReportReasonIllegalDrugs) return "illegal_drugs";
        if (reason == TLGen_ReportReason.inputReportReasonPersonalDetails) return "personal_details";
        if (reason == TLGen_ReportReason.inputReportReasonCopyright) return "copyright";
        if (reason == TLGen_ReportReason.inputReportReasonGeoIrrelevant) return "geo_irrelevant";
        return "other";
    }
}



