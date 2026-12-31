package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_bots;
import org.telegram.tgnet.tl.TL_chatlists;
import org.telegram.tgnet.tl.TL_ephemeral;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_stats;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Ledger wiring (2026-12-30, flash-server 6027cd9): TL requests from
 * the full-audit ledger that fell through to silent FLASH_UNSUPPORTED
 * (236) or answered cosmetic-empty / explicit-error, wired to our own
 * Supabase server (iupoiaczrjmuuiqawziy) behind the ORIGINAL screens.
 * No new screens, no fake success: anything that still needs an
 * external provider (TURN/SFU, Kashier/TON, email/SMS provider,
 * passkeys, QR login tokens, transcription/translation keys) is NOT
 * handled here and keeps its honest explicit error / silent 406.
 *
 * Server side: migrations/202612300001_ledger_unsupported_wiring.sql
 * must be applied first (new tables + gated RPCs, non-destructive).
 * If it is not applied yet, each request below fails closed with
 * FLASH_ERROR instead of pretending to work.
 *
 * Dispatch: FlashUnwired.handle() calls this first. FlashUnwired runs
 * before FlashStories/FlashExtra (FlashBusiness/FlashChats/...), so
 * the cosmetic-empty branches there for getAllDrafts, getAttachMenuBots,
 * getRecentLocations, uploadContactProfilePhoto, ringtones, web
 * authorizations, confirmBotConnection, togglePinnedToTop and
 * getAllReadPeerStories are superseded by the real handlers here.
 * Those dead branches should be deleted by the integrator in the same
 * release so the next audit does not re-flag them.
 */
public final class FlashLedger {
    private FlashLedger() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        try {
            return dispatch(object, cb);
        } catch (Throwable e) {
            FileLog.e(e);
            FlashBridge.errSilent(cb, "FLASH_ERROR");
            return true;
        }
    }

    private static boolean dispatch(Object o, RequestDelegate cb)
            throws Exception {
        // ---- auth code screen (was explicit PHONE_CODE_INVALID) ----
        if (o instanceof TLMethod_auth_resendCode) {
            TLMethod_auth_resendCode req = (TLMethod_auth_resendCode) o;
            FlashBridge.resendPhoneVerification(req.phone_number, cb);
        } else if (o instanceof TLMethod_auth_cancelCode) {
            cancelCode(((TLMethod_auth_cancelCode) o).phone_code_hash,
                    "cancel", cb);
        } else if (o instanceof TLMethod_auth_reportMissingCode) {
            cancelCode(((TLMethod_auth_reportMissingCode) o)
                    .phone_code_hash, "missing", cb);
        }
        // ---- global post search / channels ----
        else if (o instanceof TLMethod_channels_searchPosts) {
            searchPosts((TLMethod_channels_searchPosts) o, cb);
        } else if (o instanceof TLMethod_channels_checkSearchPostsFlood) {
            // Our server has no paid/flood gate on post search.
            TLGen_SearchPostsFlood res = new TLGen_SearchPostsFlood();
            res.query_is_free = true;
            res.total_daily = 0;
            res.remains = 0;
            res.stars_amount = 0;
            FlashBridge.ok(cb, res);
        } else if (o instanceof TLRPC.TL_channels_getFutureCreatorAfterLeave) {
            futureCreator((TLRPC.TL_channels_getFutureCreatorAfterLeave) o, cb);
        } else if (o instanceof TLMethod_channels_reportAntiSpamFalsePositive) {
            TLMethod_channels_reportAntiSpamFalsePositive req =
                    (TLMethod_channels_reportAntiSpamFalsePositive) o;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            } else {
                rpcBool("flash_report_antispam_false_positive",
                        new JSONObject().put("p_chat", chatId)
                                .put("p_msg_id", req.msg_id), cb);
            }
        }
        // ---- contacts ----
        else if (o instanceof TLMethod_contacts_acceptContact) {
            acceptContact((TLMethod_contacts_acceptContact) o, cb);
        } else if (o instanceof TLMethod_contacts_blockFromReplies) {
            TLMethod_contacts_blockFromReplies req =
                    (TLMethod_contacts_blockFromReplies) o;
            rpc("flash_block_from_replies", new JSONObject()
                    .put("p_msg_id", req.msg_id)
                    .put("p_delete_message", req.delete_message)
                    .put("p_delete_history", req.delete_history)
                    .put("p_report_spam", req.report_spam),
                    rows -> FlashBridge.ok(cb, updates()), cb);
        } else if (o instanceof TLMethod_contacts_deleteByPhones) {
            deleteByPhones((TLMethod_contacts_deleteByPhones) o, cb);
        } else if (o instanceof TLMethod_contacts_setBlocked) {
            setBlocked((TLMethod_contacts_setBlocked) o, cb);
        } else if (o instanceof TLMethod_contacts_block
                && ((TLMethod_contacts_block) o).my_stories_from) {
            // Story blocklist, NOT a full block (FlashChats.setBlock
            // ignored this flag and blocked the user entirely).
            storyBlock(((TLMethod_contacts_block) o).id, true, cb);
        } else if (o instanceof TLMethod_contacts_unblock
                && ((TLMethod_contacts_unblock) o).my_stories_from) {
            storyBlock(((TLMethod_contacts_unblock) o).id, false, cb);
        } else if (o instanceof TLMethod_contacts_getBlocked
                && ((TLMethod_contacts_getBlocked) o).my_stories_from) {
            storyBlockedList(cb);
        } else if (o instanceof TLMethod_contacts_updateContactNote) {
            updateContactNote((TLMethod_contacts_updateContactNote) o, cb);
        } else if (o instanceof TLMethod_contacts_exportNoPaidMessagesToken) {
            exportNoPaidToken(
                    (TLMethod_contacts_exportNoPaidMessagesToken) o, cb);
        } else if (o instanceof TLMethod_contacts_importNoPaidMessagesToken) {
            importNoPaidToken(
                    (TLMethod_contacts_importNoPaidMessagesToken) o, cb);
        }
        // ---- fact check ----
        else if (o instanceof TLMethod_messages_getFactCheck) {
            getFactCheck((TLMethod_messages_getFactCheck) o, cb);
        } else if (o instanceof TLMethod_messages_editFactCheck) {
            TLMethod_messages_editFactCheck req = (TLMethod_messages_editFactCheck) o;
            editFactCheck(req.peer, req.msg_id,
                    req.text == null ? "" : req.text.text,
                    entitiesJson(req.text == null ? null
                            : req.text.entities), cb);
        } else if (o instanceof TLMethod_messages_deleteFactCheck) {
            TLMethod_messages_deleteFactCheck req = (TLMethod_messages_deleteFactCheck) o;
            editFactCheck(req.peer, req.msg_id, "", new JSONArray(), cb);
        }
        // ---- help user info ----
        else if (o instanceof TLMethod_help_getUserInfo) {
            userInfo(((TLMethod_help_getUserInfo) o).user_id, cb);
        } else if (o instanceof TLMethod_help_editUserInfo) {
            editUserInfo((TLMethod_help_editUserInfo) o, cb);
        }
        // ---- messages ----
        else if (o instanceof TLMethod_messages_getAllDrafts) {
            allDrafts(cb);
        } else if (o instanceof TLMethod_messages_getAttachMenuBots) {
            attachMenuBots(null, cb);
        } else if (o instanceof TLMethod_messages_getAttachMenuBot) {
            attachMenuBots(((TLMethod_messages_getAttachMenuBot) o).bot, cb);
        } else if (o instanceof TLMethod_messages_getRecentLocations) {
            recentLocations((TLMethod_messages_getRecentLocations) o, cb);
        } else if (o instanceof TLMethod_messages_getSearchResultsCalendar) {
            searchCalendar((TLMethod_messages_getSearchResultsCalendar) o, cb);
        } else if (o instanceof TLMethod_messages_getSearchResultsPositions) {
            searchPositions(
                    (TLMethod_messages_getSearchResultsPositions) o, cb);
        } else if (o instanceof TLRPC.TL_messages_forwardMessage) {
            forwardMessage((TLRPC.TL_messages_forwardMessage) o, cb);
        } else if (o instanceof TLMethod_messages_getGameHighScores) {
            TLMethod_messages_getGameHighScores req =
                    (TLMethod_messages_getGameHighScores) o;
            peerChat(req.peer, chatId -> gameScores(
                    "chat", chatId + ":" + req.id, cb), cb);
        } else if (o instanceof TLMethod_messages_getInlineGameHighScores) {
            TLMethod_messages_getInlineGameHighScores req =
                    (TLMethod_messages_getInlineGameHighScores) o;
            gameScores("inline",
                    String.valueOf(req.id == null ? 0 : req.id.id), cb);
        } else if (o instanceof TLMethod_messages_setGameScore) {
            TLMethod_messages_setGameScore req =
                    (TLMethod_messages_setGameScore) o;
            peerChat(req.peer, chatId -> setGameScore("chat",
                    chatId + ":" + req.id, req.user_id, req.score,
                    req.force, true, cb), cb);
        } else if (o instanceof TLMethod_messages_setInlineGameScore) {
            TLMethod_messages_setInlineGameScore req =
                    (TLMethod_messages_setInlineGameScore) o;
            setGameScore("inline",
                    String.valueOf(req.id == null ? 0 : req.id.id),
                    req.user_id, req.score, req.force, false, cb);
        } else if (o instanceof TLMethod_messages_deletePhoneCallHistory) {
            deleteCallHistory(cb);
        } else if (o instanceof TLMethod_messages_getAdminsWithInvites) {
            adminsWithInvites(
                    (TLMethod_messages_getAdminsWithInvites) o, cb);
        } else if (o instanceof TLMethod_messages_getExportedChatInvite) {
            exportedChatInvite(
                    (TLMethod_messages_getExportedChatInvite) o, cb);
        } else if (o instanceof TLMethod_messages_saveDefaultSendAs) {
            saveDefaultSendAs(
                    (TLMethod_messages_saveDefaultSendAs) o, cb);
        } else if (o instanceof TLMethod_messages_sendScreenshotNotification) {
            screenshotNotification(
                    (TLMethod_messages_sendScreenshotNotification) o, cb);
        } else if (o instanceof TLMethod_messages_reportMessagesDelivery) {
            reportDelivery((TLMethod_messages_reportMessagesDelivery) o, cb);
        } else if (o instanceof TLMethod_messages_toggleSuggestedPostApproval) {
            suggestedPostApproval(
                    (TLMethod_messages_toggleSuggestedPostApproval) o, cb);
        } else if (o instanceof TLMethod_messages_getEmojiGameInfo) {
            // No emoji-casino game on our server: original unavailable
            // constructor, not an error banner.
            FlashBridge.ok(cb, new TLRPC.TL_emojiGameUnavailable());
        } else if (o instanceof TLMethod_messages_getOldFeaturedStickers) {
            // No legacy featured sets exist; current featured stickers
            // are served by getFeaturedStickers in FlashThemes.
            TLGen_messages_FeaturedStickers_featuredStickers res =
                    new TLGen_messages_FeaturedStickers_featuredStickers();
            res.count = 0;
            res.hash = 0;
            FlashBridge.ok(cb, res);
        }
        // ---- stories ----
        else if (o instanceof TL_stories.TL_getStoryReactionsList) {
            storyReactionsList((TL_stories.TL_getStoryReactionsList) o, cb);
        } else if (o instanceof TL_stories.TL_stories_getPeerMaxIDs) {
            peerMaxIds((TL_stories.TL_stories_getPeerMaxIDs) o, cb);
        } else if (o instanceof TL_stories.TL_stories_searchPosts) {
            storySearchPosts((TL_stories.TL_stories_searchPosts) o, cb);
        } else if (o instanceof TL_stories.TL_togglePinnedToTop) {
            togglePinnedToTop((TL_stories.TL_togglePinnedToTop) o, cb);
        } else if (o instanceof TL_stories.TL_stories_getAllReadPeerStories) {
            allReadPeerStories(cb);
        }
        // ---- bots ----
        else if (o instanceof TL_bots.getAdminedBots) {
            adminedBots(cb);
        } else if (o instanceof TL_bots.getBotInfo) {
            botInfo((TL_bots.getBotInfo) o, cb);
        } else if (o instanceof TL_bots.createBot) {
            createBot((TL_bots.createBot) o, cb);
        } else if (o instanceof TL_bots.exportBotToken) {
            exportBotToken((TL_bots.exportBotToken) o, cb);
        } else if (o instanceof TL_bots.TL_bots_addUsername) {
            TL_bots.TL_bots_addUsername req = (TL_bots.TL_bots_addUsername) o;
            botUsername(req.bot, req.username, true, cb);
        } else if (o instanceof TL_bots.TL_bots_removeUsername) {
            TL_bots.TL_bots_removeUsername req =
                    (TL_bots.TL_bots_removeUsername) o;
            botUsername(req.bot, req.username, false, cb);
        } else if (o instanceof TL_bots.toggleUserEmojiStatusPermission) {
            TL_bots.toggleUserEmojiStatusPermission req =
                    (TL_bots.toggleUserEmojiStatusPermission) o;
            settingsBool("emoji_status_bot_" + uuid(req.bot),
                    req.enabled, cb);
        } else if (o instanceof TL_bots.setCustomVerification) {
            setCustomVerification((TL_bots.setCustomVerification) o, cb);
        } else if (o instanceof TL_bots.getPreviewMedias) {
            previewMedias(((TL_bots.getPreviewMedias) o).bot, "", cb);
        } else if (o instanceof TL_bots.getPreviewInfo) {
            TL_bots.getPreviewInfo req = (TL_bots.getPreviewInfo) o;
            previewInfo(req.bot, req.lang_code, cb);
        } else if (o instanceof TL_bots.addPreviewMedia) {
            TL_bots.addPreviewMedia req = (TL_bots.addPreviewMedia) o;
            addPreviewMedia(req.bot, req.lang_code, req.media, cb);
        } else if (o instanceof TL_bots.deletePreviewMedia) {
            TL_bots.deletePreviewMedia req = (TL_bots.deletePreviewMedia) o;
            deletePreviewMedia(req.bot, req.lang_code, req.media, cb);
        } else if (o instanceof TL_bots.editPreviewMedia) {
            TL_bots.editPreviewMedia req = (TL_bots.editPreviewMedia) o;
            editPreviewMedia(req.bot, req.lang_code, req.media,
                    req.new_media, cb);
        } else if (o instanceof TL_bots.reorderPreviewMedias) {
            TL_bots.reorderPreviewMedias req =
                    (TL_bots.reorderPreviewMedias) o;
            reorderPreviewMedia(req.bot, req.lang_code, req.order, cb);
        } else if (o instanceof TL_bots.checkDownloadFileParams) {
            checkDownloadParams((TL_bots.checkDownloadFileParams) o, cb);
        }
        // ---- account ----
        else if (o instanceof TL_account.getWebAuthorizations) {
            webAuthorizations(cb);
        } else if (o instanceof TL_account.resetWebAuthorization) {
            resetWebAuthorization(
                    ((TL_account.resetWebAuthorization) o).hash, cb);
        } else if (o instanceof TL_account.resetWebAuthorizations) {
            resetWebAuthorizations(cb);
        } else if (o instanceof TL_account.getSavedRingtones) {
            savedRingtones(cb);
        } else if (o instanceof TL_account.saveRingtone) {
            saveRingtone((TL_account.saveRingtone) o, cb);
        } else if (o instanceof TL_account.uploadRingtone) {
            uploadRingtone((TL_account.uploadRingtone) o, cb);
        } else if (o instanceof TL_account.confirmBotConnection) {
            confirmBotConnection(
                    (TL_account.confirmBotConnection) o, cb);
        } else if (o instanceof TL_account.updateDeviceLocked) {
            settingsInt("device_locked_period",
                    ((TL_account.updateDeviceLocked) o).period, cb);
        } else if (o instanceof TL_account.getRequirementsToContact) {
            requirementsToContact(
                    (TL_account.getRequirementsToContact) o, cb);
        } else if (o instanceof TL_account.getPaidMessagesRevenue) {
            paidMessagesRevenue(cb);
        } else if (o instanceof TL_account.toggleNoPaidMessagesException) {
            toggleNoPaidException(
                    (TL_account.toggleNoPaidMessagesException) o, cb);
        } else if (o instanceof TLMethod_photos_uploadContactProfilePhoto) {
            uploadContactPhoto(
                    (TLMethod_photos_uploadContactProfilePhoto) o, cb);
        }
        // ---- phone change / confirm (bot verification, our server) ----
        else if (o instanceof TL_account.sendChangePhoneCode) {
            startPhoneCode(((TL_account.sendChangePhoneCode) o)
                    .phone_number, cb);
        } else if (o instanceof TL_account.sendVerifyPhoneCode) {
            startPhoneCode(((TL_account.sendVerifyPhoneCode) o)
                    .phone_number, cb);
        } else if (o instanceof TL_account.sendConfirmPhoneCode) {
            // Confirming the CURRENT number: re-verify it via the bot.
            myPhone(phone -> {
                if (phone == null) {
                    FlashBridge.err(cb, 400, "PHONE_NUMBER_INVALID");
                } else {
                    startPhoneCode(phone, cb);
                }
            }, cb);
        } else if (o instanceof TL_account.changePhone) {
            TL_account.changePhone req = (TL_account.changePhone) o;
            changePhone(req.phone_code_hash, req.phone_code, cb);
        } else if (o instanceof TL_account.confirmPhone) {
            TL_account.confirmPhone req = (TL_account.confirmPhone) o;
            confirmPhone(req.phone_code_hash, req.phone_code, cb);
        } else if (o instanceof TL_account.verifyPhone) {
            TL_account.verifyPhone req = (TL_account.verifyPhone) o;
            confirmPhone(req.phone_code_hash, req.phone_code, cb);
        }
        // ---- shared folders (chatlists) ----
        else if (o instanceof TL_chatlists.TL_chatlists_exportChatlistInvite) {
            exportChatlistInvite(
                    (TL_chatlists.TL_chatlists_exportChatlistInvite) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_getExportedInvites) {
            exportedChatlistInvites(
                    (TL_chatlists.TL_chatlists_getExportedInvites) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_editExportedInvite) {
            editChatlistInvite(
                    (TL_chatlists.TL_chatlists_editExportedInvite) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_deleteExportedInvite) {
            deleteChatlistInvite(
                    (TL_chatlists.TL_chatlists_deleteExportedInvite) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_checkChatlistInvite) {
            checkChatlistInvite(
                    (TL_chatlists.TL_chatlists_checkChatlistInvite) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_joinChatlistInvite) {
            joinChatlistInvite(
                    (TL_chatlists.TL_chatlists_joinChatlistInvite) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_getChatlistUpdates) {
            chatlistUpdates(
                    (TL_chatlists.TL_chatlists_getChatlistUpdates) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_joinChatlistUpdates) {
            joinChatlistUpdates(
                    (TL_chatlists.TL_chatlists_joinChatlistUpdates) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_hideChatlistUpdates) {
            hideChatlistUpdates(
                    (TL_chatlists.TL_chatlists_hideChatlistUpdates) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_leaveChatlist) {
            leaveChatlist((TL_chatlists.TL_chatlists_leaveChatlist) o, cb);
        } else if (o instanceof TL_chatlists.TL_chatlists_getLeaveChatlistSuggestions) {
            leaveChatlistSuggestions(
                    (TL_chatlists.TL_chatlists_getLeaveChatlistSuggestions) o,
                    cb);
        }
        // ---- stars subscriptions ----
        else if (o instanceof TL_stars.TL_getStarsSubscriptions) {
            starsSubscriptions(cb);
        } else if (o instanceof TL_stars.TL_changeStarsSubscription) {
            changeStarsSubscription(
                    (TL_stars.TL_changeStarsSubscription) o, cb);
        } else if (o instanceof TL_stars.TL_fulfillStarsSubscription) {
            fulfillStarsSubscription(
                    (TL_stars.TL_fulfillStarsSubscription) o, cb);
        }
        // ---- statistics ----
        else if (o instanceof TL_stats.TL_getMessagePublicForwards) {
            messagePublicForwards(
                    (TL_stats.TL_getMessagePublicForwards) o, cb);
        } else if (o instanceof TL_stats.TL_getStoryPublicForwards) {
            storyPublicForwards(
                    (TL_stats.TL_getStoryPublicForwards) o, cb);
        } else if (o instanceof TL_stats.TL_statsGetPollStats) {
            pollStats((TL_stats.TL_statsGetPollStats) o, cb);
        } else if (o instanceof TL_stats.TL_loadAsyncGraph) {
            // Graphs are computed inline by the stats handlers; there
            // is no async graph token store to zoom into.
            TL_stats.TL_statsGraphError res =
                    new TL_stats.TL_statsGraphError();
            res.error = "GRAPH_OUTDATED";
            FlashBridge.ok(cb, res);
        }
        // ---- ephemeral (non-welcome) ----
        else if (o instanceof TL_ephemeral.TL_deleteMessage) {
            deleteEphemeral((TL_ephemeral.TL_deleteMessage) o, cb);
        } else if (o instanceof TLMethod_contacts_getTopPeers) {
            topPeers((TLMethod_contacts_getTopPeers) o, cb);
        } else if (o instanceof TLMethod_contacts_resetTopPeerRating) {
            TLMethod_contacts_resetTopPeerRating req =
                    (TLMethod_contacts_resetTopPeerRating) o;
            settingsBool("top_peer_reset_"
                    + (req.peer == null ? "all"
                            : String.valueOf(req.peer.user_id
                                    + req.peer.chat_id
                                    + req.peer.channel_id)), true, cb);
        } else if (o instanceof TLMethod_messages_hidePeerSettingsBar) {
            TLMethod_messages_hidePeerSettingsBar req =
                    (TLMethod_messages_hidePeerSettingsBar) o;
            peerChat(req.peer, chatId -> settingsBool(
                    "hide_peer_settings_bar_" + chatId, true, cb), cb);
        } else if (o instanceof TLMethod_messages_reportNotSpam) {
            TLMethod_messages_reportNotSpam req =
                    (TLMethod_messages_reportNotSpam) o;
            peerChat(req.peer, chatId -> write("reports",
                    "reporter_id=eq." + me() + "&target_chat_id=eq."
                            + chatId,
                    jsonOf("status", "dismissed"), false,
                    rows -> okBool(cb, true), cb), cb);
        } else if (o instanceof TLMethod_help_setBotUpdatesStatus) {
            settingsInt("bot_updates_pending",
                    ((TLMethod_help_setBotUpdatesStatus) o)
                            .pending_updates_count, cb);
        } else if (o instanceof TLMethod_help_saveAppLog) {
            saveAppLog((TLMethod_help_saveAppLog) o, cb);
        } else if (o instanceof TLMethod_help_dismissSuggestion) {
            TLMethod_help_dismissSuggestion req =
                    (TLMethod_help_dismissSuggestion) o;
            settingsBool("dismissed_suggestion_"
                    + (req.suggestion == null ? "" : req.suggestion),
                    true, cb);
        } else if (o instanceof TLMethod_help_hidePromoData) {
            settingsBool("promo_hidden", true, cb);
        } else if (o instanceof TLMethod_help_acceptTermsOfService) {
            settingsBool("terms_accepted", true, cb);
        } else if (o instanceof TLMethod_messages_reportMusicListen) {
            TLMethod_messages_reportMusicListen req =
                    (TLMethod_messages_reportMusicListen) o;
            settingsInt("music_listen_" + (req.id == null ? 0
                    : req.id.id), req.listened_duration, cb);
        } else if (o instanceof TL_bots.reorderUsernames) {
            reorderBotUsernames((TL_bots.reorderUsernames) o, cb);
        } else {
            return false;
        }
        return true;
    }

    // ================= helpers =================

    private static String me() {
        return FlashBridge.client().getUserId();
    }

    private static boolean needMe(RequestDelegate cb) {
        if (me() == null) {
            FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return true;
        }
        return false;
    }

    private static TLGen_Updates_updates updates() {
        TLGen_Updates_updates res = new TLGen_Updates_updates();
        res.date = (int) (System.currentTimeMillis() / 1000);
        res.seq = 0;
        return res;
    }

    private static void okBool(RequestDelegate cb, boolean value) {
        FlashBridge.ok(cb, value ? new TLEnumObject<>(TLGen_Bool.boolTrue)
                : new TLEnumObject<>(TLGen_Bool.boolFalse));
    }

    private static String uuid(TLGen_InputUser user) {
        if (user == null) return null;
        if (user instanceof TLGen_InputUser_inputUserSelf) return me();
        return user.user_id == 0 ? null
                : FlashBridge.uuidForLong(user.user_id);
    }

    private static String clean(String v) {
        return FlashBridge.cleanText(v);
    }

    private static String enc(String v) {
        return FlashExtra.encode(v == null ? "" : v);
    }

    private static void fail(RequestDelegate cb, int code, String msg) {
        String m = msg == null ? "" : msg;
        String[] known = {"PHONE_CODE_INVALID", "PHONE_CODE_EXPIRED",
                "PHONE_NUMBER_OCCUPIED", "PHONE_NUMBER_MISMATCH",
                "CHAT_ADMIN_REQUIRED", "MSG_ID_INVALID", "PEER_ID_INVALID",
                "USERNAME_OCCUPIED", "USERNAME_INVALID", "BOT_INVALID",
                "INVITE_HASH_INVALID", "SUBSCRIPTION_INVALID",
                "AUTH_REQUIRED"};
        for (String k : known) {
            if (m.contains(k)) {
                FlashBridge.err(cb, 400, k);
                return;
            }
        }
        FileLog.d("FlashLedger server error " + code + " " + m);
        FlashBridge.errSilent(cb, "FLASH_ERROR");
    }

    private static void select(String table, String query,
                               Consumer<JSONArray> ok,
                               RequestDelegate cb) {
        FlashBridge.client().select(table, query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                });
    }

    private static void rpc(String fn, JSONObject args,
                            Consumer<JSONArray> ok, RequestDelegate cb) {
        FlashBridge.client().rpc(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                });
    }

    private static void rpcAnon(String fn, JSONObject args,
                                Consumer<JSONArray> ok,
                                RequestDelegate cb) {
        FlashBridge.client().rpcAnon(fn, args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                });
    }

    private static void rpcBool(String fn, JSONObject args,
                                RequestDelegate cb) {
        rpc(fn, args, rows -> okBool(cb, true), cb);
    }

    private static void write(String table, String query, JSONObject row,
                              boolean insert, Consumer<JSONArray> ok,
                              RequestDelegate cb) {
        FlashSupabaseClient.Callback<JSONArray> callback =
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                };
        if (insert) {
            FlashBridge.client().insert(table, row, callback);
        } else {
            FlashBridge.client().update(table, query, row, callback);
        }
    }

    private static void upsert(String table, String conflict,
                               JSONObject row, Consumer<JSONArray> ok,
                               RequestDelegate cb) {
        FlashBridge.client().upsert(table, conflict, row,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                });
    }

    private static void delete(String table, String query,
                               Consumer<JSONArray> ok,
                               RequestDelegate cb) {
        FlashBridge.client().delete(table, query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ok.accept(rows == null ? new JSONArray() : rows);
                    }
                    @Override public void onError(int code, String msg) {
                        fail(cb, code, msg);
                    }
                });
    }

    private static JSONObject first(JSONArray rows) {
        return rows != null && rows.length() > 0
                ? rows.optJSONObject(0) : null;
    }

    /** Resolve an InputPeer to our chat uuid (direct chats included). */
    private static void peerChat(TLGen_InputPeer peer,
                                 Consumer<String> ok,
                                 RequestDelegate cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLGen_Peer peerTl) {
                ok.accept(chatId);
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
        });
    }

    private static TLGen_Peer peerOf(String chatId, String type) {
        if ("channel".equals(type) || "monoforum".equals(type)
                || "community".equals(type)) {
            TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
            peer.channel_id = FlashBridge.longId(chatId);
            return peer;
        }
        TLGen_Peer_peerChat peer = new TLGen_Peer_peerChat();
        peer.chat_id = FlashBridge.longId(chatId);
        return peer;
    }

    private static TLGen_Peer userPeer(String userId) {
        TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
        peer.user_id = FlashBridge.longId(userId);
        return peer;
    }

    private static JSONArray entitiesJson(
            ArrayList<TLRPC.MessageEntity> entities) {
        JSONArray out = new JSONArray();
        if (entities == null) return out;
        for (TLRPC.MessageEntity e : entities) {
            if (e == null) continue;
            try {
                JSONObject item = new JSONObject()
                        .put("type", e.getClass().getSimpleName()
                                .replace("TL_messageEntity", "")
                                .toLowerCase(java.util.Locale.US))
                        .put("offset", e.offset)
                        .put("length", e.length);
                if (e.url != null) item.put("url", e.url);
                out.put(item);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static ArrayList<TLRPC.MessageEntity> entitiesOf(
            JSONArray array) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            TLRPC.MessageEntity parsed =
                    FlashBridge.parseEntity(array.optJSONObject(i));
            if (parsed != null && parsed.length > 0) out.add(parsed);
        }
        return out;
    }

    private static void settingsBool(String key, boolean value,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        try {
            FlashExtra.saveSettings("settings",
                    new JSONObject().put(key, value),
                    () -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void settingsInt(String key, int value,
                                    RequestDelegate cb) {
        if (needMe(cb)) return;
        try {
            FlashExtra.saveSettings("settings",
                    new JSONObject().put(key, value),
                    () -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    // ================= auth =================

    private static void cancelCode(String sessionId, String reason,
                                   RequestDelegate cb) {
        String session = clean(sessionId);
        if (session == null) {
            okBool(cb, true);
            return;
        }
        try {
            rpcAnon("flash_cancel_phone_verification", new JSONObject()
                    .put("p_session", session).put("p_reason", reason),
                    rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    // ================= search / channels =================

    private static void searchPosts(TLMethod_channels_searchPosts req,
                                    RequestDelegate cb) {
        if (needMe(cb)) return;
        try {
            JSONObject args = new JSONObject()
                    .put("p_query", req.query == null ? "" : req.query)
                    .put("p_hashtag",
                            req.hashtag == null ? "" : req.hashtag)
                    .put("p_limit", Math.max(1,
                            Math.min(Math.abs(req.limit), 100)))
                    .put("p_offset_id", req.offset_id);
            String offsetChat = null;
            if (req.offset_peer != null
                    && req.offset_peer.channel_id != 0) {
                offsetChat = FlashBridge.uuidForLong(
                        req.offset_peer.channel_id);
            }
            args.put("p_offset_chat",
                    offsetChat == null ? JSONObject.NULL : offsetChat);
            rpc("flash_search_posts", args, rows -> {
                JSONArray list = rows;
                JSONObject wrapped = first(rows);
                // jsonb array return arrives wrapped as [ [ ... ] ] or
                // as the array itself depending on PostgREST shape.
                if (rows.length() == 1 && wrapped == null
                        && rows.optJSONArray(0) != null) {
                    list = rows.optJSONArray(0);
                }
                TLGen_messages_Messages_messagesSlice res =
                        new TLGen_messages_Messages_messagesSlice();
                ArrayList<String> chatIds = new ArrayList<>();
                ArrayList<String> userIds = new ArrayList<>();
                for (int i = 0; i < list.length(); i++) {
                    JSONObject row = list.optJSONObject(i);
                    if (row == null) continue;
                    String chatId = clean(row.optString("chat_id", null));
                    if (chatId == null) continue;
                    TLRPC.Message message = FlashBridge.toMessage(row,
                            peerOf(chatId, row.optString("chat_type",
                                    "channel")));
                    if (message != null) res.messages.add(message);
                    if (!chatIds.contains(chatId)) chatIds.add(chatId);
                    String sender = clean(
                            row.optString("sender_id", null));
                    if (sender != null && !userIds.contains(sender)) {
                        userIds.add(sender);
                    }
                }
                res.count = res.messages.size();
                res.search_flood = new TLGen_SearchPostsFlood();
                res.search_flood.query_is_free = true;
                FlashBridge.loadChats(chatIds, chats -> {
                    res.chats.addAll(chats);
                    FlashBridge.loadProfiles(userIds, users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                });
            }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void futureCreator(
            TLRPC.TL_channels_getFutureCreatorAfterLeave req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String chatId = req.channel == null ? null
                : FlashBridge.uuidForLong(req.channel.channel_id);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        // Next creator = longest-serving admin, else longest member.
        select("chat_members", "chat_id=eq." + chatId
                + "&user_id=neq." + me()
                + "&select=user_id,role,joined_at"
                + "&order=joined_at.asc&limit=50", rows -> {
            String pick = null;
            for (int i = 0; i < rows.length() && pick == null; i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && "admin".equals(
                        row.optString("role", ""))) {
                    pick = clean(row.optString("user_id", null));
                }
            }
            if (pick == null && rows.length() > 0) {
                JSONObject row = rows.optJSONObject(0);
                pick = row == null ? null
                        : clean(row.optString("user_id", null));
            }
            if (pick == null) {
                FlashBridge.err(cb, 400, "USER_ID_INVALID");
                return;
            }
            ArrayList<String> ids = new ArrayList<>();
            ids.add(pick);
            FlashBridge.loadProfiles(ids, users -> {
                if (users.isEmpty()) {
                    FlashBridge.err(cb, 400, "USER_ID_INVALID");
                } else {
                    FlashBridge.ok(cb, users.get(0));
                }
            });
        }, cb);
    }

    // ================= contacts =================

    private static void acceptContact(TLMethod_contacts_acceptContact req,
                                      RequestDelegate cb) {
        if (needMe(cb)) return;
        String other = uuid(req.id);
        if (other == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        if (other.equals(me())) {
            // contacts has owner_id <> contact_id; accepting yourself is
            // already the desired end state, not a database error.
            FlashBridge.ok(cb, updates());
            return;
        }
        try {
            upsert("contacts", "owner_id,contact_id", new JSONObject()
                    .put("owner_id", me()).put("contact_id", other),
                    rows -> {
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(other);
                        FlashBridge.loadProfiles(ids, users -> {
                            TLGen_Updates_updates res = updates();
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void deleteByPhones(
            TLMethod_contacts_deleteByPhones req, RequestDelegate cb) {
        if (needMe(cb)) return;
        if (req.phones == null || req.phones.isEmpty()) {
            okBool(cb, true);
            return;
        }
        // Resolve each phone privacy-gated (resolve_phone), then drop
        // only my contact rows for the matches.
        ArrayList<String> phones = new ArrayList<>(req.phones);
        deleteByPhoneAt(phones, 0, cb);
    }

    private static void deleteByPhoneAt(ArrayList<String> phones, int at,
                                        RequestDelegate cb) {
        if (at >= phones.size()) {
            okBool(cb, true);
            return;
        }
        try {
            rpc("resolve_phone",
                    new JSONObject().put("p_phone", phones.get(at)),
                    rows -> {
                        JSONObject row = first(rows);
                        String id = row == null ? null
                                : clean(row.optString("id", null));
                        if (id == null) {
                            deleteByPhoneAt(phones, at + 1, cb);
                        } else {
                            delete("contacts", "owner_id=eq." + me()
                                    + "&contact_id=eq." + id,
                                    done -> deleteByPhoneAt(
                                            phones, at + 1, cb), cb);
                        }
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void setBlocked(TLMethod_contacts_setBlocked req,
                                   RequestDelegate cb) {
        if (needMe(cb)) return;
        if (!req.my_stories_from) {
            // Plain setBlocked replaces the whole block list.
            delete("blocks", "blocker_id=eq." + me(), done -> {
                ArrayList<String> ids = peerUserIds(req.id);
                insertBlocks(ids, 0, cb);
            }, cb);
            return;
        }
        delete("story_blocked_viewers", "author_id=eq." + me(), done -> {
            ArrayList<String> ids = peerUserIds(req.id);
            insertStoryBlocks(ids, 0, cb);
        }, cb);
    }

    private static ArrayList<String> peerUserIds(
            ArrayList<TLGen_InputPeer> peers) {
        ArrayList<String> ids = new ArrayList<>();
        if (peers == null) return ids;
        for (TLGen_InputPeer peer : peers) {
            if (peer == null) continue;
            String id = peer instanceof TLGen_InputPeer_inputPeerSelf ? me()
                    : peer.user_id != 0
                            ? FlashBridge.uuidForLong(peer.user_id) : null;
            if (id != null && !id.equals(me()) && !ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static void insertBlocks(ArrayList<String> ids, int at,
                                     RequestDelegate cb) {
        if (at >= ids.size()) {
            okBool(cb, true);
            return;
        }
        try {
            upsert("blocks", "blocker_id,blocked_id", new JSONObject()
                    .put("blocker_id", me())
                    .put("blocked_id", ids.get(at)),
                    rows -> insertBlocks(ids, at + 1, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void insertStoryBlocks(ArrayList<String> ids, int at,
                                          RequestDelegate cb) {
        if (at >= ids.size()) {
            okBool(cb, true);
            return;
        }
        try {
            upsert("story_blocked_viewers", "author_id,viewer_id",
                    new JSONObject().put("author_id", me())
                            .put("viewer_id", ids.get(at)),
                    rows -> insertStoryBlocks(ids, at + 1, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void storyBlock(TLGen_InputPeer peer, boolean block,
                                   RequestDelegate cb) {
        if (needMe(cb)) return;
        ArrayList<TLGen_InputPeer> one = new ArrayList<>();
        one.add(peer);
        ArrayList<String> ids = peerUserIds(one);
        if (ids.isEmpty()) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        if (block) {
            insertStoryBlocks(ids, 0, cb);
        } else {
            delete("story_blocked_viewers", "author_id=eq." + me()
                    + "&viewer_id=eq." + ids.get(0),
                    rows -> okBool(cb, true), cb);
        }
    }

    private static void storyBlockedList(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("story_blocked_viewers", "author_id=eq." + me()
                + "&select=viewer_id,created_at&order=created_at.desc",
                rows -> {
                    ArrayList<String> ids = new ArrayList<>();
                    HashMap<String, Long> dates = new HashMap<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String id = clean(
                                row.optString("viewer_id", null));
                        if (id == null) continue;
                        ids.add(id);
                        dates.put(id, FlashBridge.epochSeconds(
                                row.optString("created_at", null)));
                    }
                    FlashBridge.loadProfilesExisting(ids, users -> {
                        TLGen_contacts_Blocked res =
                                new TLGen_contacts_Blocked();
                        for (TLGen_User user : users) {
                            TLGen_PeerBlocked blocked =
                                    new TLGen_PeerBlocked();
                            blocked.peer_id = userPeer(
                                    FlashBridge.uuidForLong(user.id));
                            Long date = dates.get(
                                    FlashBridge.uuidForLong(user.id));
                            blocked.date = date == null
                                    ? (int) (System.currentTimeMillis()
                                            / 1000)
                                    : date.intValue();
                            res.blocked.add(blocked);
                            res.users.add(user);
                        }
                        FlashBridge.ok(cb, res);
                    });
                }, cb);
    }

    private static void updateContactNote(TLMethod_contacts_updateContactNote req,
                                          RequestDelegate cb) {
        if (needMe(cb)) return;
        String other = uuid(req.id);
        if (other == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        String note = req.note == null ? "" : req.note.text;
        try {
            upsert("contacts", "owner_id,contact_id", new JSONObject()
                    .put("owner_id", me()).put("contact_id", other)
                    .put("note", note == null ? "" : note),
                    rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void exportNoPaidToken(
            TLMethod_contacts_exportNoPaidMessagesToken req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        if (req.revoke) {
            delete("no_paid_tokens", "owner_id=eq." + me(),
                    rows -> exportNoPaidTokenFresh(req, cb), cb);
        } else {
            select("no_paid_tokens", "owner_id=eq." + me()
                    + "&select=token,expires_at&order=created_at.desc"
                    + "&limit=1", rows -> {
                JSONObject row = first(rows);
                if (row == null) {
                    exportNoPaidTokenFresh(req, cb);
                } else {
                    noPaidTokenResult(row.optString("token", ""),
                            row.optString("expires_at", null), cb);
                }
            }, cb);
        }
    }

    private static void exportNoPaidTokenFresh(
            TLMethod_contacts_exportNoPaidMessagesToken req,
            RequestDelegate cb) {
        String token = java.util.UUID.randomUUID().toString()
                .replace("-", "");
        try {
            JSONObject row = new JSONObject().put("token", token)
                    .put("owner_id", me())
                    .put("temporary", req.temporary);
            String expires = null;
            if (req.temporary) {
                expires = java.time.Instant.now()
                        .plusSeconds(7L * 24 * 3600).toString();
                row.put("expires_at", expires);
            }
            final String exp = expires;
            write("no_paid_tokens", null, row, true,
                    rows -> noPaidTokenResult(token, exp, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void noPaidTokenResult(String token, String expires,
                                          RequestDelegate cb) {
        TLGen_ExportedNoPaidMessagesToken_exportedNoPaidMessagesToken res =
                new TLGen_ExportedNoPaidMessagesToken_exportedNoPaidMessagesToken();
        res.token = token;
        res.url = FlashBridge.profileLinkBase() + "nopaid/" + token;
        res.expires = expires == null ? 0
                : (int) FlashBridge.epochSeconds(expires);
        res.flags = expires == null ? 0 : 1;
        FlashBridge.ok(cb, res);
    }

    private static void importNoPaidToken(
            TLMethod_contacts_importNoPaidMessagesToken req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String token = clean(req.token);
        if (token == null) {
            FlashBridge.err(cb, 400, "TOKEN_INVALID");
            return;
        }
        select("no_paid_tokens", "token=eq." + enc(token)
                + "&select=owner_id,expires_at&limit=1", rows -> {
            JSONObject row = first(rows);
            String owner = row == null ? null
                    : clean(row.optString("owner_id", null));
            String expires = row == null ? null
                    : clean(row.optString("expires_at", null));
            if (owner == null || (expires != null
                    && FlashBridge.epochSeconds(expires)
                            < System.currentTimeMillis() / 1000)) {
                FlashBridge.err(cb, 400, "TOKEN_INVALID");
                return;
            }
            try {
                upsert("paid_message_exceptions", "owner_id,user_id",
                        new JSONObject().put("owner_id", owner)
                                .put("user_id", me())
                                .put("require_payment", false),
                        done -> {
                            ArrayList<String> ids = new ArrayList<>();
                            ids.add(owner);
                            FlashBridge.loadProfiles(ids, users -> {
                                if (users.isEmpty()) {
                                    FlashBridge.err(cb, 400,
                                            "USER_ID_INVALID");
                                } else {
                                    FlashBridge.ok(cb, users.get(0));
                                }
                            });
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    // ================= fact check / user info =================

    private static void getFactCheck(TLMethod_messages_getFactCheck req,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            try {
                JSONArray seqs = new JSONArray();
                if (req.msg_id != null) {
                    for (Integer id : req.msg_id) {
                        if (id != null) seqs.put(id.longValue());
                    }
                }
                rpc("flash_fact_checks", new JSONObject()
                        .put("p_chat", chatId).put("p_seqs", seqs),
                        rows -> {
                            JSONArray list = unwrapArray(rows);
                            Vector<TLGen_FactCheck> res = new Vector<>(
                                    TLGen_FactCheck::TLdeserialize);
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject row = list.optJSONObject(i);
                                TLGen_FactCheck item =
                                        new TLGen_FactCheck();
                                String text = row == null ? null
                                        : clean(row.optString(
                                                "text", null));
                                item.need_check = text == null;
                                item.country = row == null ? ""
                                        : row.optString("country", "");
                                if (item.country == null
                                        || "null".equals(item.country)) {
                                    item.country = "";
                                }
                                item.text = new TLRPC.TL_textWithEntities();
                                item.text.text = text == null ? "" : text;
                                item.text.entities = entitiesOf(
                                        row == null ? null
                                                : row.optJSONArray(
                                                        "entities"));
                                item.hash = item.text.text.hashCode();
                                item.flags = text == null ? 1 : 2;
                                res.objects.add(item);
                            }
                            FlashBridge.ok(cb, res);
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static JSONArray unwrapArray(JSONArray rows) {
        if (rows == null) return new JSONArray();
        if (rows.length() == 1 && rows.optJSONArray(0) != null) {
            return rows.optJSONArray(0);
        }
        return rows;
    }

    private static void editFactCheck(TLGen_InputPeer peer, int msgId,
                                      String text, JSONArray entities,
                                      RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(peer, chatId -> {
            try {
                rpc("flash_edit_fact_check", new JSONObject()
                        .put("p_chat", chatId).put("p_seq", msgId)
                        .put("p_text", text == null ? "" : text)
                        .put("p_entities", entities),
                        rows -> FlashBridge.ok(cb, updates()), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void userInfo(TLGen_InputUser user,
                                 RequestDelegate cb) {
        if (needMe(cb)) return;
        String id = uuid(user);
        if (id == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("user_info_notes", "user_id=eq." + id
                + "&select=message,author_id,updated_at&limit=1", rows -> {
            JSONObject row = first(rows);
            TLGen_help_UserInfo_userInfo res = new TLGen_help_UserInfo_userInfo();
            res.message = row == null ? ""
                    : row.optString("message", "");
            if (res.message == null || "null".equals(res.message)) {
                res.message = "";
            }
            res.author = "";
            res.date = row == null ? 0 : (int) FlashBridge.epochSeconds(
                    row.optString("updated_at", null));
            String author = row == null ? null
                    : clean(row.optString("author_id", null));
            if (author == null) {
                FlashBridge.ok(cb, res);
                return;
            }
            ArrayList<String> ids = new ArrayList<>();
            ids.add(author);
            FlashBridge.loadProfiles(ids, users -> {
                if (!users.isEmpty()) {
                    TLGen_User u = users.get(0);
                    res.author = u.username != null
                            && !u.username.isEmpty() ? "@" + u.username
                            : u.first_name == null ? "" : u.first_name;
                }
                FlashBridge.ok(cb, res);
            });
        }, cb);
    }

    private static void editUserInfo(TLMethod_help_editUserInfo req,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        String id = uuid(req.user_id);
        if (id == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        // RLS: platform owner/admin only (original support-note surface).
        try {
            upsert("user_info_notes", "user_id", new JSONObject()
                    .put("user_id", id)
                    .put("message",
                            req.message == null ? "" : req.message)
                    .put("author_id", me())
                    .put("updated_at",
                            java.time.Instant.now().toString()),
                    rows -> userInfo(req.user_id, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    // ================= messages =================

    private static void allDrafts(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("chat_members", "user_id=eq." + me()
                + "&draft_text=not.is.null"
                + "&select=chat_id,draft_text&limit=200", rows -> {
            ArrayList<String> chatIds = new ArrayList<>();
            HashMap<String, String> drafts = new HashMap<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String chatId = clean(row.optString("chat_id", null));
                String draft = clean(row.optString("draft_text", null));
                if (chatId == null || draft == null) continue;
                chatIds.add(chatId);
                drafts.put(chatId, draft);
            }
            if (chatIds.isEmpty()) {
                FlashBridge.ok(cb, updates());
                return;
            }
            StringBuilder in = new StringBuilder();
            for (String id : chatIds) {
                if (in.length() > 0) in.append(',');
                in.append(id);
            }
            select("chats", "id=in.(" + in + ")&select=id,type,bot_id",
                    chats -> {
                        HashMap<String, JSONObject> byId = new HashMap<>();
                        for (int i = 0; i < chats.length(); i++) {
                            JSONObject row = chats.optJSONObject(i);
                            if (row != null) {
                                byId.put(row.optString("id", ""), row);
                            }
                        }
                        // Direct-chat draft peer is the other member.
                        select("chat_members", "chat_id=in.(" + in + ")"
                                + "&user_id=neq." + me()
                                + "&select=chat_id,user_id", members -> {
                            HashMap<String, String> other =
                                    new HashMap<>();
                            for (int i = 0; i < members.length(); i++) {
                                JSONObject row =
                                        members.optJSONObject(i);
                                if (row != null) {
                                    other.putIfAbsent(
                                            row.optString("chat_id", ""),
                                            row.optString("user_id", ""));
                                }
                            }
                            TLGen_Updates_updates res = updates();
                            ArrayList<String> userIds = new ArrayList<>();
                            for (String chatId : chatIds) {
                                JSONObject chat = byId.get(chatId);
                                String type = chat == null ? "group"
                                        : chat.optString("type", "group");
                                TLGen_Peer peer;
                                if ("direct".equals(type)) {
                                    String botId = chat == null ? null
                                            : clean(chat.optString(
                                                    "bot_id", null));
                                    String otherId = botId != null
                                            ? botId : other.get(chatId);
                                    if (otherId == null
                                            || otherId.isEmpty()) {
                                        continue;
                                    }
                                    peer = userPeer(otherId);
                                    if (!userIds.contains(otherId)) {
                                        userIds.add(otherId);
                                    }
                                } else {
                                    peer = peerOf(chatId, type);
                                }
                                TL_update.TL_updateDraftMessage update =
                                        new TL_update
                                                .TL_updateDraftMessage();
                                update.peer = peer;
                                TLGen_DraftMessage_draftMessage draft =
                                        new TLGen_DraftMessage_draftMessage();
                                draft.message = drafts.get(chatId);
                                draft.date = (int) (System
                                        .currentTimeMillis() / 1000);
                                update.draft = draft;
                                res.updates.add(update);
                            }
                            FlashBridge.loadChats(chatIds, loaded -> {
                                res.chats.addAll(loaded);
                                FlashBridge.loadProfiles(userIds,
                                        users -> {
                                            res.users.addAll(users);
                                            FlashBridge.ok(cb, res);
                                        });
                            });
                        }, cb);
                    }, cb);
        }, cb);
    }

    private static void attachMenuBots(TLGen_InputUser onlyBot,
                                      RequestDelegate cb) {
        if (needMe(cb)) return;
        String onlyId = onlyBot == null ? null : uuid(onlyBot);
        FlashExtra.getSettings("settings", settings -> {
            JSONObject toggles = settings == null ? null
                    : settings.optJSONObject("attach_menu_bots");
            String query = "is_enabled=eq.true"
                    + "&approval_status=neq.closed"
                    + "&select=id,bot_id,short_name,title,is_main"
                    + "&order=sort_order.asc&limit=100";
            if (onlyId != null) query += "&bot_id=eq." + onlyId;
            select("bot_apps", query, rows -> {
                ArrayList<String> botIds = new ArrayList<>();
                ArrayList<TLGen_AttachMenuBot_attachMenuBot> bots = new ArrayList<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    String botId = clean(row.optString("bot_id", null));
                    if (botId == null) continue;
                    boolean shown = toggles == null
                            || toggles.optBoolean(botId, true);
                    if (!shown && onlyId == null) continue;
                    TLGen_AttachMenuBot_attachMenuBot bot =
                            new TLGen_AttachMenuBot_attachMenuBot();
                    bot.bot_id = FlashBridge.longId(botId);
                    bot.short_name = row.optString("short_name", "");
                    bot.show_in_attach_menu = shown;
                    bot.show_in_side_menu = row.optBoolean(
                            "is_main", false);
                    bot.request_write_access = true;
                    bot.peer_types.add(
                            new TLRPC.TL_attachMenuPeerTypeChat());
                    bot.peer_types.add(
                            new TLRPC.TL_attachMenuPeerTypeBroadcast());
                    bot.flags = (bot.show_in_attach_menu ? 8 : 0)
                            | (bot.show_in_side_menu ? 16 : 0)
                            | (bot.request_write_access ? 4 : 0);
                    bots.add(bot);
                    if (!botIds.contains(botId)) botIds.add(botId);
                }
                FlashBridge.loadProfiles(botIds, users -> {
                    if (onlyId != null) {
                        TLGen_AttachMenuBotsBot res =
                                new TLGen_AttachMenuBotsBot();
                        res.bot = bots.isEmpty()
                                ? new TLGen_AttachMenuBot_attachMenuBot()
                                : bots.get(0);
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    } else {
                        TLGen_AttachMenuBots_attachMenuBots res =
                                new TLGen_AttachMenuBots_attachMenuBots();
                        res.bots.addAll(bots);
                        res.users.addAll(users);
                        res.hash = bots.size();
                        FlashBridge.ok(cb, res);
                    }
                });
            }, cb);
        });
    }

    private static void recentLocations(
            TLMethod_messages_getRecentLocations req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> select("messages",
                "chat_id=eq." + chatId + "&kind=eq.location"
                        + "&deleted_at=is.null&select=*"
                        + "&order=created_at.desc&limit="
                        + Math.max(1, Math.min(
                                Math.abs(req.limit), 100)),
                rows -> {
                    TLGen_messages_Messages res =
                            new TLGen_messages_Messages();
                    ArrayList<String> userIds = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        TLRPC.Message message = FlashBridge.toMessage(
                                row, peerOf(chatId, "group"));
                        if (message != null) res.messages.add(message);
                        String sender = clean(
                                row.optString("sender_id", null));
                        if (sender != null && !userIds.contains(sender)) {
                            userIds.add(sender);
                        }
                    }
                    ArrayList<String> chatIds = new ArrayList<>();
                    chatIds.add(chatId);
                    FlashBridge.loadChats(chatIds, chats -> {
                        res.chats.addAll(chats);
                        FlashBridge.loadProfiles(userIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    });
                }, cb), cb);
    }

    private static String filterKind(TLGen_MessagesFilter filter) {
        if (filter == null
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterEmpty) {
            return null;
        }
        String name = filter.getClass().getSimpleName();
        if (name.contains("PhotoVideo") || name.contains("Photo")) {
            return "photo";
        }
        if (name.contains("Video")) return "video";
        if (name.contains("Document")) return "file";
        if (name.contains("Music")) return "audio";
        if (name.contains("Voice")) return "voice";
        if (name.contains("Gif")) return "gif";
        if (name.contains("Url")) return null;
        return null;
    }

    private static void searchCalendar(
            TLMethod_messages_getSearchResultsCalendar req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            String kind = filterKind(req.filter);
            String query = "chat_id=eq." + chatId
                    + "&deleted_at=is.null&select=seq,created_at"
                    + "&order=created_at.asc&limit=5000";
            if (kind != null) query += "&kind=eq." + kind;
            select("messages", query, rows -> {
                TLGen_messages_SearchResultsCalendar res =
                        new TLGen_messages_SearchResultsCalendar();
                LinkedHashMap<String, TLGen_SearchResultsCalendarPeriod>
                        byDay = new LinkedHashMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    long epoch = FlashBridge.epochSeconds(
                            row.optString("created_at", null));
                    String day = java.time.Instant.ofEpochSecond(epoch)
                            .atZone(java.time.ZoneId.systemDefault())
                            .toLocalDate().toString();
                    TLGen_SearchResultsCalendarPeriod period =
                            byDay.get(day);
                    int seq = (int) row.optLong("seq", 0);
                    if (period == null) {
                        period = new TLRPC
                                .TL_searchResultsCalendarPeriod();
                        period.date = (int) epoch;
                        period.min_msg_id = seq;
                        period.max_msg_id = seq;
                        byDay.put(day, period);
                    }
                    period.min_msg_id = Math.min(period.min_msg_id, seq);
                    period.max_msg_id = Math.max(period.max_msg_id, seq);
                    period.count++;
                    res.count++;
                    if (res.min_date == 0 || epoch < res.min_date) {
                        res.min_date = (int) epoch;
                        res.min_msg_id = seq;
                    }
                }
                res.periods.addAll(byDay.values());
                FlashBridge.ok(cb, res);
            }, cb);
        }, cb);
    }

    private static void searchPositions(
            TLMethod_messages_getSearchResultsPositions req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            String kind = filterKind(req.filter);
            String query = "chat_id=eq." + chatId
                    + "&deleted_at=is.null&select=seq,created_at"
                    + "&order=created_at.desc&limit=5000";
            if (kind != null) query += "&kind=eq." + kind;
            select("messages", query, rows -> {
                TLGen_messages_SearchResultsPositions res =
                        new TLGen_messages_SearchResultsPositions();
                res.count = rows.length();
                int limit = Math.max(1,
                        Math.min(Math.abs(req.limit), 500));
                for (int i = 0; i < rows.length()
                        && res.positions.size() < limit; i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    TLGen_SearchResultPosition position =
                            new TLGen_SearchResultPosition();
                    position.msg_id = (int) row.optLong("seq", 0);
                    position.date = (int) FlashBridge.epochSeconds(
                            row.optString("created_at", null));
                    position.offset = i;
                    res.positions.add(position);
                }
                FlashBridge.ok(cb, res);
            }, cb);
        }, cb);
    }

    private static void forwardMessage(
            TLRPC.TL_messages_forwardMessage req, RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            try {
                rpc("flash_forward_to_saved", new JSONObject()
                        .put("p_chat", chatId).put("p_seq", req.id),
                        rows -> FlashBridge.ok(cb, updates()), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void gameScores(String scope, String scopeId,
                                   RequestDelegate cb) {
        if (needMe(cb)) return;
        select("game_scores", "scope=eq." + scope
                + "&scope_id=eq." + enc(scopeId)
                + "&select=user_id,score&order=score.desc&limit=100",
                rows -> {
                    TLGen_messages_HighScores res =
                            new TLGen_messages_HighScores();
                    ArrayList<String> ids = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String userId = clean(
                                row.optString("user_id", null));
                        if (userId == null) continue;
                        TLGen_HighScore score =
                                new TLGen_HighScore();
                        score.pos = res.scores.size() + 1;
                        score.user_id = FlashBridge.longId(userId);
                        score.score = row.optInt("score", 0);
                        res.scores.add(score);
                        if (!ids.contains(userId)) ids.add(userId);
                    }
                    FlashBridge.loadProfiles(ids, users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                }, cb);
    }

    private static void setGameScore(String scope, String scopeId,
                                     TLGen_InputUser user, int score,
                                     boolean force, boolean updatesResult,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        String userId = uuid(user);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        // RLS only lets a user write their own score row; a bot setting
        // another user's score goes through the Bot API on our server,
        // not this client TL path.
        if (!userId.equals(me())) {
            FlashBridge.err(cb, 403, "BOT_SCORE_FORBIDDEN");
            return;
        }
        select("game_scores", "scope=eq." + scope
                + "&scope_id=eq." + enc(scopeId)
                + "&user_id=eq." + me() + "&select=score&limit=1",
                rows -> {
                    JSONObject row = first(rows);
                    int current = row == null ? -1
                            : row.optInt("score", 0);
                    if (!force && score <= current) {
                        if (updatesResult) {
                            FlashBridge.ok(cb, updates());
                        } else {
                            okBool(cb, true);
                        }
                        return;
                    }
                    try {
                        upsert("game_scores", "scope,scope_id,user_id",
                                new JSONObject().put("scope", scope)
                                        .put("scope_id", scopeId)
                                        .put("user_id", me())
                                        .put("score", score)
                                        .put("updated_at", java.time
                                                .Instant.now().toString()),
                                done -> {
                                    if (updatesResult) {
                                        FlashBridge.ok(cb, updates());
                                    } else {
                                        okBool(cb, true);
                                    }
                                }, cb);
                    } catch (Exception e) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                }, cb);
    }

    private static void deleteCallHistory(RequestDelegate cb) {
        if (needMe(cb)) return;
        delete("call_signals", "or=(from_user_id.eq." + me()
                + ",to_user_id.eq." + me() + ")", rows -> {
            TLGen_messages_AffectedFoundMessages res =
                    new TLGen_messages_AffectedFoundMessages();
            res.pts = 0;
            res.pts_count = 0;
            res.offset = 0;
            FlashBridge.ok(cb, res);
        }, cb);
    }

    private static void adminsWithInvites(
            TLMethod_messages_getAdminsWithInvites req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> select("chat_invites",
                "chat_id=eq." + chatId
                        + "&select=created_by,revoked&limit=1000",
                rows -> {
                    LinkedHashMap<String, int[]> counts =
                            new LinkedHashMap<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String admin = clean(
                                row.optString("created_by", null));
                        if (admin == null) continue;
                        int[] pair = counts.computeIfAbsent(admin,
                                k -> new int[2]);
                        pair[0]++;
                        if (row.optBoolean("revoked", false)) pair[1]++;
                    }
                    TLGen_messages_ChatAdminsWithInvites res =
                            new TLGen_messages_ChatAdminsWithInvites();
                    ArrayList<String> ids = new ArrayList<>();
                    for (Map.Entry<String, int[]> entry
                            : counts.entrySet()) {
                        TLGen_ChatAdminWithInvites admin =
                                new TLGen_ChatAdminWithInvites();
                        admin.admin_id =
                                FlashBridge.longId(entry.getKey());
                        admin.invites_count = entry.getValue()[0];
                        admin.revoked_invites_count =
                                entry.getValue()[1];
                        res.admins.add(admin);
                        ids.add(entry.getKey());
                    }
                    FlashBridge.loadProfiles(ids, users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                }, cb), cb);
    }

    private static void exportedChatInvite(
            TLMethod_messages_getExportedChatInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String link = req.link == null ? "" : req.link;
        String token = link.substring(link.lastIndexOf('/') + 1);
        peerChat(req.peer, chatId -> select("chat_invites",
                "chat_id=eq." + chatId + "&token=eq." + enc(token)
                        + "&select=*&limit=1", rows -> {
                    JSONObject row = first(rows);
                    if (row == null) {
                        FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                        return;
                    }
                    TLGen_messages_ExportedChatInvite_exportedChatInvite res =
                            new TLGen_messages_ExportedChatInvite_exportedChatInvite();
                    TLGen_ExportedChatInvite_chatInviteExported invite =
                            new TLGen_ExportedChatInvite_chatInviteExported();
                    invite.revoked = row.optBoolean("revoked", false);
                    invite.permanent = row.optBoolean(
                            "is_primary", false);
                    invite.request_needed = row.optBoolean(
                            "request_needed", false);
                    invite.link = FlashBridge.profileLinkBase()
                            + "join/" + token;
                    String admin = clean(
                            row.optString("created_by", null));
                    invite.admin_id = admin == null ? 0
                            : FlashBridge.longId(admin);
                    invite.date = (int) FlashBridge.epochSeconds(
                            row.optString("created_at", null));
                    String expire = clean(
                            row.optString("expire_at", null));
                    invite.expire_date = expire == null ? 0
                            : (int) FlashBridge.epochSeconds(expire);
                    invite.usage_limit = row.optInt("usage_limit", 0);
                    invite.usage = row.optInt("used_count", 0);
                    invite.title = row.optString("title", "");
                    if (invite.title == null
                            || "null".equals(invite.title)) {
                        invite.title = "";
                    }
                    invite.flags = (invite.revoked ? 1 : 0)
                            | (invite.permanent ? 2 : 0)
                            | (invite.request_needed ? 8 : 0)
                            | (invite.expire_date > 0 ? 16 : 0)
                            | (invite.usage_limit > 0 ? 32 : 0)
                            | (!invite.title.isEmpty() ? 256 : 0);
                    res.invite = invite;
                    ArrayList<String> ids = new ArrayList<>();
                    if (admin != null) ids.add(admin);
                    FlashBridge.loadProfiles(ids, users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                }, cb), cb);
    }

    private static void saveDefaultSendAs(
            TLMethod_messages_saveDefaultSendAs req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            String sendAs = null;
            if (req.send_as != null && req.send_as.channel_id != 0) {
                sendAs = FlashBridge.uuidForLong(
                        req.send_as.channel_id);
            } else if (req.send_as != null
                    && req.send_as.user_id != 0) {
                sendAs = FlashBridge.uuidForLong(req.send_as.user_id);
            }
            final String value = sendAs == null ? "" : sendAs;
            FlashExtra.getSettings("settings", settings -> {
                try {
                    JSONObject map = settings == null ? null
                            : settings.optJSONObject("default_send_as");
                    if (map == null) map = new JSONObject();
                    map.put(chatId, value);
                    FlashExtra.saveSettings("settings", new JSONObject()
                            .put("default_send_as", map),
                            () -> okBool(cb, true), cb);
                } catch (Exception e) {
                    FlashBridge.errSilent(cb, "FLASH_ERROR");
                }
            });
        }, cb);
    }

    private static void screenshotNotification(
            TLMethod_messages_sendScreenshotNotification req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            try {
                write("messages", null, new JSONObject()
                        .put("chat_id", chatId)
                        .put("sender_id", me())
                        .put("kind", "service")
                        .put("text", "")
                        .put("media", new JSONObject()
                                .put("kind", "screenshot")),
                        true, rows -> FlashBridge.ok(cb, updates()), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void reportDelivery(TLMethod_messages_reportMessagesDelivery req,
                                       RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            if (req.id == null || req.id.isEmpty()) {
                okBool(cb, true);
                return;
            }
            StringBuilder in = new StringBuilder();
            for (Integer id : req.id) {
                if (id == null) continue;
                if (in.length() > 0) in.append(',');
                in.append(id);
            }
            select("messages", "chat_id=eq." + chatId
                    + "&seq=in.(" + in + ")&select=id", rows -> {
                reportDeliveryAt(rows, 0, chatId, cb);
            }, cb);
        }, cb);
    }

    private static void reportDeliveryAt(JSONArray rows, int at,
                                         String chatId,
                                         RequestDelegate cb) {
        if (at >= rows.length()) {
            okBool(cb, true);
            return;
        }
        JSONObject row = rows.optJSONObject(at);
        String messageId = row == null ? null
                : clean(row.optString("id", null));
        if (messageId == null) {
            reportDeliveryAt(rows, at + 1, chatId, cb);
            return;
        }
        try {
            upsert("message_receipts", "message_id,user_id",
                    new JSONObject().put("message_id", messageId)
                            .put("chat_id", chatId)
                            .put("user_id", me())
                            .put("delivered_at",
                                    java.time.Instant.now().toString()),
                    done -> reportDeliveryAt(rows, at + 1, chatId, cb),
                    cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void suggestedPostApproval(
            TLMethod_messages_toggleSuggestedPostApproval req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> select("messages",
                "chat_id=eq." + chatId + "&seq=eq." + req.msg_id
                        + "&select=id&limit=1", rows -> {
                    JSONObject row = first(rows);
                    String messageId = row == null ? null
                            : clean(row.optString("id", null));
                    if (messageId == null) {
                        FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                        return;
                    }
                    select("suggested_posts",
                            "published_message_id=eq." + messageId
                                    + "&select=id&limit=1", posts -> {
                                JSONObject post = first(posts);
                                String postId = post == null ? null
                                        : clean(post.optString(
                                                "id", null));
                                if (postId == null) {
                                    FlashBridge.err(cb, 400,
                                            "MSG_ID_INVALID");
                                    return;
                                }
                                try {
                                    rpc("flash_suggested_post_decide",
                                            new JSONObject()
                                                    .put("p_id", postId)
                                                    .put("p_accept",
                                                            !req.reject),
                                            done -> FlashBridge.ok(cb,
                                                    updates()), cb);
                                } catch (Exception e) {
                                    FlashBridge.errSilent(cb,
                                            "FLASH_ERROR");
                                }
                            }, cb);
                }, cb), cb);
    }

    private static void deleteEphemeral(TL_ephemeral.TL_deleteMessage req,
                                        RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> {
            // Only my own ephemeral message can be deleted here; the
            // welcome-message path in FlashBridge is untouched.
            write("messages", "chat_id=eq." + chatId
                    + "&seq=eq." + req.id + "&sender_id=eq." + me(),
                    jsonOf("deleted_at",
                            java.time.Instant.now().toString()),
                    false, rows -> okBool(cb, true), cb);
        }, cb);
    }

    private static JSONObject jsonOf(String key, Object value) {
        try {
            return new JSONObject().put(key, value);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ================= stories =================

    /** Story int ids are intId(uuid) hashes (FlashStories.toStory), so
     *  resolving one means scanning the author's stories and matching. */
    private static void storyRow(String authorId, String chatId,
                                 int storyIntId,
                                 Consumer<JSONObject> ok,
                                 RequestDelegate cb) {
        String query = "select=*&order=created_at.desc&limit=500";
        if (chatId != null) {
            query += "&chat_id=eq." + chatId;
        } else if (authorId != null) {
            query += "&author_id=eq." + authorId;
        }
        select("stories", query, rows -> {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && FlashBridge.intId(
                        row.optString("id", "")) == storyIntId) {
                    ok.accept(row);
                    return;
                }
            }
            ok.accept(null);
        }, cb);
    }

    private static void peerAuthorChat(TLGen_InputPeer peer,
                                       Consumer<String[]> ok,
                                       RequestDelegate cb) {
        // [authorId, chatId] - exactly one is non-null for user/channel.
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) ->
                ok.accept(new String[]{authorId, chatId}));
    }

    private static void storyReactionsList(
            TL_stories.TL_getStoryReactionsList req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerAuthorChat(req.peer, ids -> storyRow(ids[0], ids[1],
                req.id, story -> {
                    if (story == null) {
                        FlashBridge.err(cb, 400, "STORY_ID_INVALID");
                        return;
                    }
                    String storyId = story.optString("id", "");
                    String query = "story_id=eq." + storyId
                            + "&select=user_id,emoji,created_at"
                            + "&order=created_at.desc&limit="
                            + Math.max(1, Math.min(
                                    Math.abs(req.limit), 100));
                    if (req.reaction instanceof TLRPC.TL_reactionEmoji) {
                        query += "&emoji=eq." + enc(
                                ((TLRPC.TL_reactionEmoji) req.reaction)
                                        .emoticon);
                    }
                    int offset = 0;
                    try {
                        offset = Integer.parseInt(
                                req.offset == null ? "0" : req.offset);
                    } catch (Exception ignored) {}
                    if (offset > 0) query += "&offset=" + offset;
                    final int off = offset;
                    select("story_reactions", query, rows -> {
                        TL_stories.TL_storyReactionsList res =
                                new TL_stories.TL_storyReactionsList();
                        ArrayList<String> userIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String userId = clean(
                                    row.optString("user_id", null));
                            if (userId == null) continue;
                            TL_stories.TL_storyReaction reaction =
                                    new TL_stories.TL_storyReaction();
                            reaction.peer_id = userPeer(userId);
                            reaction.date = (int)
                                    FlashBridge.epochSeconds(row
                                            .optString("created_at",
                                                    null));
                            TLRPC.TL_reactionEmoji emoji =
                                    new TLRPC.TL_reactionEmoji();
                            emoji.emoticon = row.optString("emoji", "");
                            reaction.reaction = emoji;
                            res.reactions.add(reaction);
                            if (!userIds.contains(userId)) {
                                userIds.add(userId);
                            }
                        }
                        res.count = off + res.reactions.size();
                        if (res.reactions.size() >= Math.max(1,
                                Math.min(Math.abs(req.limit), 100))) {
                            res.next_offset = String.valueOf(
                                    off + res.reactions.size());
                            res.flags |= 1;
                        }
                        FlashBridge.loadProfiles(userIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }, cb);
                }, cb), cb);
    }

    private static void peerMaxIds(
            TL_stories.TL_stories_getPeerMaxIDs req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        Vector<TLGen_RecentStory> res = new Vector<>(
                TLGen_RecentStory::TLdeserialize);
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        peerMaxIdAt(req.id, 0, res, cb);
    }

    private static void peerMaxIdAt(ArrayList<TLGen_InputPeer> peers,
                                    int at,
                                    Vector<TLGen_RecentStory> res,
                                    RequestDelegate cb) {
        if (at >= peers.size()) {
            FlashBridge.ok(cb, res);
            return;
        }
        peerAuthorChat(peers.get(at), ids -> {
            String query = "select=id&order=created_at.desc&limit=1";
            if (ids[1] != null) {
                query += "&chat_id=eq." + ids[1];
            } else if (ids[0] != null) {
                query += "&author_id=eq." + ids[0];
            }
            select("stories", query, rows -> {
                JSONObject row = first(rows);
                TLGen_RecentStory item = new TLGen_RecentStory();
                item.max_id = row == null ? 0 : FlashBridge.intId(
                        row.optString("id", ""));
                res.objects.add(item);
                peerMaxIdAt(peers, at + 1, res, cb);
            }, cb);
        }, cb);
    }

    private static void storySearchPosts(
            TL_stories.TL_stories_searchPosts req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String hashtag = req.hashtag == null ? ""
                : req.hashtag.replace("#", "").trim();
        String query = "privacy=eq.everyone&select=*"
                + "&order=created_at.desc&limit="
                + Math.max(1, Math.min(Math.abs(req.limit), 100));
        if (!hashtag.isEmpty()) {
            query += "&caption=ilike.*" + enc(hashtag) + "*";
        }
        int offset = 0;
        try {
            offset = Integer.parseInt(
                    req.offset == null ? "0" : req.offset);
        } catch (Exception ignored) {}
        if (offset > 0) query += "&offset=" + offset;
        final int off = offset;
        select("stories", query, rows -> {
            TL_stories.TL_foundStories res =
                    new TL_stories.TL_foundStories();
            ArrayList<String> userIds = new ArrayList<>();
            ArrayList<String> chatIds = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                TL_stories.TL_foundStory found =
                        new TL_stories.TL_foundStory();
                String chatId = clean(row.optString("chat_id", null));
                String authorId = clean(
                        row.optString("author_id", null));
                found.peer = chatId != null
                        ? peerOf(chatId, "channel")
                        : userPeer(authorId);
                found.storyItem = FlashStories.toStory(row);
                res.stories.add(found);
                if (chatId != null && !chatIds.contains(chatId)) {
                    chatIds.add(chatId);
                }
                if (authorId != null && !userIds.contains(authorId)) {
                    userIds.add(authorId);
                }
            }
            res.count = off + res.stories.size();
            if (res.stories.size() >= Math.max(1,
                    Math.min(Math.abs(req.limit), 100))) {
                res.next_offset = String.valueOf(
                        off + res.stories.size());
                res.flags |= 1;
            }
            FlashBridge.loadChats(chatIds, chats -> {
                res.chats.addAll(chats);
                FlashBridge.loadProfiles(userIds, users -> {
                    res.users.addAll(users);
                    FlashBridge.ok(cb, res);
                });
            });
        }, cb);
    }

    private static void togglePinnedToTop(
            TL_stories.TL_togglePinnedToTop req, RequestDelegate cb) {
        if (needMe(cb)) return;
        // Order = position in req.id (first = top). Own stories only.
        select("stories", "author_id=eq." + me()
                + "&select=id&order=created_at.desc&limit=500",
                rows -> {
                    HashMap<Integer, String> byIntId = new HashMap<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row != null) {
                            byIntId.put(FlashBridge.intId(
                                    row.optString("id", "")),
                                    row.optString("id", ""));
                        }
                    }
                    ArrayList<String> ordered = new ArrayList<>();
                    if (req.id != null) {
                        for (Integer id : req.id) {
                            String uuid = id == null ? null
                                    : byIntId.get(id);
                            if (uuid != null) ordered.add(uuid);
                        }
                    }
                    pinnedToTopAt(ordered, 0, cb);
                }, cb);
    }

    private static void pinnedToTopAt(ArrayList<String> ordered, int at,
                                      RequestDelegate cb) {
        if (at >= ordered.size()) {
            okBool(cb, true);
            return;
        }
        try {
            write("stories", "id=eq." + ordered.get(at)
                    + "&author_id=eq." + me(),
                    new JSONObject().put("pinned_to_top_order", at)
                            .put("is_pinned", true),
                    false, rows -> pinnedToTopAt(ordered, at + 1, cb),
                    cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void allReadPeerStories(RequestDelegate cb) {
        if (needMe(cb)) return;
        // Was boolTrue in FlashStories - wrong response type (Updates).
        select("story_read_state", "viewer_id=eq." + me()
                + "&select=author_id,max_story_created_at&limit=500",
                rows -> {
                    if (rows.length() == 0) {
                        FlashBridge.ok(cb, updates());
                        return;
                    }
                    HashMap<String, Long> readAt = new HashMap<>();
                    ArrayList<String> authors = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String author = clean(
                                row.optString("author_id", null));
                        if (author == null) continue;
                        authors.add(author);
                        readAt.put(author, FlashBridge.epochSeconds(
                                row.optString("max_story_created_at",
                                        null)));
                    }
                    StringBuilder in = new StringBuilder();
                    for (String author : authors) {
                        if (in.length() > 0) in.append(',');
                        in.append(author);
                    }
                    select("stories", "author_id=in.(" + in + ")"
                            + "&select=id,author_id,created_at"
                            + "&order=created_at.desc&limit=1000",
                            stories -> {
                                HashMap<String, Integer> maxId =
                                        new HashMap<>();
                                for (int i = 0; i < stories.length();
                                        i++) {
                                    JSONObject row =
                                            stories.optJSONObject(i);
                                    if (row == null) continue;
                                    String author = row.optString(
                                            "author_id", "");
                                    if (maxId.containsKey(author)) {
                                        continue;
                                    }
                                    long created =
                                            FlashBridge.epochSeconds(
                                                    row.optString(
                                                            "created_at",
                                                            null));
                                    Long read = readAt.get(author);
                                    if (read != null && created <= read) {
                                        maxId.put(author,
                                                FlashBridge.intId(row
                                                        .optString("id",
                                                                "")));
                                    }
                                }
                                TLGen_Updates_updates res = updates();
                                for (Map.Entry<String, Integer> entry
                                        : maxId.entrySet()) {
                                    TL_stories.TL_updateReadStories
                                            update = new TL_stories
                                                    .TL_updateReadStories();
                                    update.peer = userPeer(
                                            entry.getKey());
                                    update.max_id = entry.getValue();
                                    res.updates.add(update);
                                }
                                FlashBridge.loadProfiles(authors,
                                        users -> {
                                            res.users.addAll(users);
                                            FlashBridge.ok(cb, res);
                                        });
                            }, cb);
                }, cb);
    }

    // ================= bots =================

    private static void adminedBots(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("bots", "owner_id=eq." + me()
                + "&deleted_at=is.null&select=id"
                + "&order=created_at.asc&limit=100", rows -> {
            ArrayList<String> ids = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                String id = row == null ? null
                        : clean(row.optString("id", null));
                if (id != null) ids.add(id);
            }
            FlashBridge.loadProfiles(ids, users -> {
                TLGen_users_Users res = new TLGen_users_Users();
                res.users.addAll(users);
                FlashBridge.ok(cb, res);
            });
        }, cb);
    }

    private static void botInfo(TL_bots.getBotInfo req,
                                RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(req.bot);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("bots", "id=eq." + botId + "&select=*&limit=1", rows -> {
            JSONObject bot = first(rows);
            if (bot == null) {
                FlashBridge.err(cb, 400, "USER_ID_INVALID");
                return;
            }
            TL_bots.TL_botInfo info = new TL_bots.TL_botInfo();
            info.user_id = FlashBridge.longId(botId);
            String desc = bot.optString("description", "");
            info.description = desc == null || "null".equals(desc)
                    ? "" : desc;
            info.flags |= 2;
            JSONArray commands = bot.optJSONArray("commands");
            if (commands != null) {
                for (int i = 0; i < commands.length(); i++) {
                    JSONObject c = commands.optJSONObject(i);
                    if (c == null) continue;
                    String command = c.optString("command", "");
                    if (command.isEmpty()) continue;
                    TLGen_BotCommand cmd = new TLGen_BotCommand();
                    cmd.command = command;
                    cmd.description = c.optString("description", "");
                    info.commands.add(cmd);
                }
            }
            if (info.commands.isEmpty()) {
                String text = bot.optString("commands_text", "");
                if (text != null && !"null".equals(text)) {
                    for (String line : text.split("\n")) {
                        String t = line.trim();
                        if (!t.startsWith("/")) continue;
                        int dash = t.indexOf(" - ");
                        TLGen_BotCommand cmd =
                                new TLGen_BotCommand();
                        cmd.command = dash > 0
                                ? t.substring(1, dash).trim()
                                : t.substring(1).trim();
                        cmd.description = dash > 0
                                ? t.substring(dash + 3).trim() : "";
                        if (!cmd.command.isEmpty()) {
                            info.commands.add(cmd);
                        }
                    }
                }
            }
            if (!info.commands.isEmpty()) info.flags |= 4;
            JSONObject menuButton = bot.optJSONObject("menu_button");
            if (menuButton != null) {
                String type = menuButton.optString("type", "default");
                if ("commands".equals(type)) {
                    info.menu_button =
                            new TL_bots.TL_botMenuButtonCommands();
                    info.flags |= 8;
                } else if ("web_app".equals(type)
                        && !menuButton.optString("url", "").isEmpty()) {
                    TL_bots.TL_botMenuButton button =
                            new TL_bots.TL_botMenuButton();
                    button.text = menuButton.optString("text", "Menu");
                    button.url = menuButton.optString("url", "");
                    info.menu_button = button;
                    info.flags |= 8;
                }
            }
            String privacy = clean(bot.optString("privacy_text", null));
            if (privacy != null && privacy.startsWith("http")) {
                info.privacy_policy_url = privacy;
                info.flags |= 1 << 6;
            }
            select("bot_preview_media", "bot_id=eq." + botId
                    + "&select=id&limit=1", media -> {
                info.has_preview_medias = media.length() > 0;
                if (info.has_preview_medias) info.flags |= 1 << 5;
                FlashBridge.ok(cb, info);
            }, cb);
        }, cb);
    }

    private static void createBot(TL_bots.createBot req,
                                  RequestDelegate cb) {
        if (needMe(cb)) return;
        try {
            rpc("botfather_create_bot", new JSONObject()
                    .put("p_name", req.name == null ? "" : req.name)
                    .put("p_username",
                            req.username == null ? "" : req.username),
                    rows -> {
                        JSONObject row = first(rows);
                        String botId = row == null ? null : clean(
                                row.optString("bot_id",
                                        row.optString("id", null)));
                        if (botId == null && row != null) {
                            JSONObject nested = row.optJSONObject("bot");
                            if (nested != null) {
                                botId = clean(
                                        nested.optString("id", null));
                            }
                        }
                        if (botId == null) {
                            String error = row == null ? ""
                                    : row.optString("error", "");
                            FlashBridge.err(cb, 400,
                                    error.contains("username")
                                            ? "USERNAME_OCCUPIED"
                                            : "BOT_CREATE_FAILED");
                            return;
                        }
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(botId);
                        FlashBridge.loadProfiles(ids, users -> {
                            if (users.isEmpty()) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            } else {
                                FlashBridge.ok(cb, users.get(0));
                            }
                        });
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void exportBotToken(TL_bots.exportBotToken req,
                                       RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = req.bot_id == 0 ? null
                : FlashBridge.uuidForLong(req.bot_id);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        // Tokens are stored hashed (bot_tokens.token_hash), so the
        // plaintext cannot be re-exported: minting is the only honest
        // export, and it rotates the token whether or not revoke was
        // set. The original screen shows the new token to copy.
        select("bots", "id=eq." + botId + "&owner_id=eq." + me()
                + "&select=id&limit=1", rows -> {
            if (rows.length() == 0) {
                FlashBridge.err(cb, 403, "BOT_INVALID");
                return;
            }
            try {
                rpc("bot_mint_token",
                        new JSONObject().put("p_bot", botId),
                        minted -> {
                            String token = null;
                            if (minted.length() > 0) {
                                Object value = minted.opt(0);
                                if (value instanceof String) {
                                    token = (String) value;
                                } else if (value instanceof JSONObject) {
                                    token = ((JSONObject) value)
                                            .optString("bot_mint_token",
                                                    null);
                                }
                            }
                            if (token == null || token.isEmpty()) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                                return;
                            }
                            TL_bots.exportedBotToken res =
                                    new TL_bots.exportedBotToken();
                            res.token = token;
                            FlashBridge.ok(cb, res);
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void botUsername(TLGen_InputUser bot, String username,
                                    boolean add, RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null || username == null || username.isEmpty()) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        try {
            rpcBool(add ? "flash_bot_username_add"
                            : "flash_bot_username_remove",
                    new JSONObject().put("p_bot", botId)
                            .put("p_username", username), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void setCustomVerification(
            TL_bots.setCustomVerification req, RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(req.bot);
        if (botId == null || req.peer == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        String peerId = null;
        String kind = "user";
        if (req.peer.user_id != 0) {
            peerId = FlashBridge.uuidForLong(req.peer.user_id);
        } else if (req.peer.channel_id != 0) {
            peerId = FlashBridge.uuidForLong(req.peer.channel_id);
            kind = "channel";
        } else if (req.peer.chat_id != 0) {
            peerId = FlashBridge.uuidForLong(req.peer.chat_id);
            kind = "chat";
        }
        if (peerId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            upsert("bot_custom_verifications", "bot_id,peer_id",
                    new JSONObject().put("bot_id", botId)
                            .put("peer_id", peerId)
                            .put("peer_kind", kind)
                            .put("description", req.custom_description
                                    == null ? ""
                                    : req.custom_description.text)
                            .put("enabled", req.enabled)
                            .put("updated_at",
                                    java.time.Instant.now().toString()),
                    rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static JSONObject inputMediaJson(TLRPC.InputMedia media) {
        JSONObject out = new JSONObject();
        try {
            if (media instanceof TLRPC.TL_inputMediaPhoto) {
                TLGen_InputPhoto photo =
                        ((TLRPC.TL_inputMediaPhoto) media).id;
                out.put("kind", "photo")
                        .put("photo_id", photo == null ? 0 : photo.id)
                        .put("access_hash",
                                photo == null ? 0 : photo.access_hash);
            } else if (media instanceof TLRPC.TL_inputMediaDocument) {
                TLGen_InputDocument doc =
                        ((TLRPC.TL_inputMediaDocument) media).id;
                out.put("kind", "document")
                        .put("document_id", doc == null ? 0 : doc.id)
                        .put("access_hash",
                                doc == null ? 0 : doc.access_hash);
            } else if (media != null) {
                out.put("kind", media.getClass().getSimpleName());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static TLRPC.MessageMedia previewMediaOf(JSONObject media) {
        if (media == null) return new TLRPC.TL_messageMediaEmpty();
        String kind = media.optString("kind", "");
        if ("photo".equals(kind)) {
            TLRPC.TL_messageMediaPhoto res =
                    new TLRPC.TL_messageMediaPhoto();
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.id = media.optLong("photo_id", 0);
            photo.access_hash = media.optLong("access_hash", 0);
            photo.date = (int) (System.currentTimeMillis() / 1000);
            res.photo = photo;
            res.flags |= 1;
            return res;
        }
        if ("document".equals(kind)) {
            TLRPC.TL_messageMediaDocument res =
                    new TLRPC.TL_messageMediaDocument();
            TLRPC.TL_document doc = new TLRPC.TL_document();
            doc.id = media.optLong("document_id", 0);
            doc.access_hash = media.optLong("access_hash", 0);
            doc.date = (int) (System.currentTimeMillis() / 1000);
            doc.mime_type = media.optString("mime", "video/mp4");
            res.document = doc;
            res.flags |= 1;
            return res;
        }
        // Stored media-json snapshot (upload path): reuse the normal
        // message-media builder so the preview actually renders.
        TLRPC.MessageMedia built = FlashBridge.mediaFromJson(media);
        return built == null ? new TLRPC.TL_messageMediaEmpty() : built;
    }

    private static void previewMedias(TLGen_InputUser bot, String lang,
                                      RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        String query = "bot_id=eq." + botId
                + "&select=media,created_at,lang_code"
                + "&order=position.asc,created_at.asc&limit=100";
        if (lang != null && !lang.isEmpty()) {
            query += "&lang_code=eq." + enc(lang);
        }
        select("bot_preview_media", query, rows -> {
            Vector<TL_bots.botPreviewMedia> res = new Vector<>(
                    TL_bots.botPreviewMedia::TLdeserialize);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                TL_bots.botPreviewMedia item =
                        new TL_bots.botPreviewMedia();
                item.date = (int) FlashBridge.epochSeconds(
                        row.optString("created_at", null));
                item.media = previewMediaOf(row.optJSONObject("media"));
                res.objects.add(item);
            }
            FlashBridge.ok(cb, res);
        }, cb);
    }

    private static void previewInfo(TLGen_InputUser bot, String lang,
                                    RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("bot_preview_media", "bot_id=eq." + botId
                + "&select=media,created_at,lang_code"
                + "&order=position.asc,created_at.asc&limit=100",
                rows -> {
                    TL_bots.previewInfo res = new TL_bots.previewInfo();
                    Set<String> langs = new LinkedHashSet<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String rowLang = row.optString("lang_code", "");
                        if (!rowLang.isEmpty()) langs.add(rowLang);
                        if (lang != null && !lang.isEmpty()
                                && !lang.equals(rowLang)) {
                            continue;
                        }
                        TL_bots.botPreviewMedia item =
                                new TL_bots.botPreviewMedia();
                        item.date = (int) FlashBridge.epochSeconds(
                                row.optString("created_at", null));
                        item.media = previewMediaOf(
                                row.optJSONObject("media"));
                        res.media.add(item);
                    }
                    res.lang_codes.addAll(langs);
                    FlashBridge.ok(cb, res);
                }, cb);
    }

    private static void addPreviewMedia(TLGen_InputUser bot, String lang,
                                        TLRPC.InputMedia media,
                                        RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null || media == null) {
            FlashBridge.err(cb, 400, "MEDIA_INVALID");
            return;
        }
        try {
            write("bot_preview_media", null, new JSONObject()
                    .put("bot_id", botId)
                    .put("lang_code", lang == null ? "" : lang)
                    .put("media", inputMediaJson(media)),
                    true, rows -> {
                        TL_bots.botPreviewMedia res =
                                new TL_bots.botPreviewMedia();
                        res.date = (int) (System.currentTimeMillis()
                                / 1000);
                        res.media = previewMediaOf(inputMediaJson(media));
                        FlashBridge.ok(cb, res);
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void deletePreviewMedia(TLGen_InputUser bot,
                                           String lang,
                                           ArrayList<TLRPC.InputMedia>
                                                   media,
                                           RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("bot_preview_media", "bot_id=eq." + botId
                + "&select=id,media&limit=100", rows -> {
            Set<String> wanted = new HashSet<>();
            if (media != null) {
                for (TLRPC.InputMedia item : media) {
                    wanted.add(inputMediaJson(item).toString());
                }
            }
            ArrayList<String> deleteIds = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject stored = row.optJSONObject("media");
                if (stored != null
                        && wanted.contains(stored.toString())) {
                    deleteIds.add(row.optString("id", ""));
                }
            }
            deletePreviewAt(deleteIds, 0, cb);
        }, cb);
    }

    private static void deletePreviewAt(ArrayList<String> ids, int at,
                                        RequestDelegate cb) {
        if (at >= ids.size()) {
            okBool(cb, true);
            return;
        }
        delete("bot_preview_media", "id=eq." + ids.get(at),
                rows -> deletePreviewAt(ids, at + 1, cb), cb);
    }

    private static void editPreviewMedia(TLGen_InputUser bot, String lang,
                                         TLRPC.InputMedia media,
                                         TLRPC.InputMedia newMedia,
                                         RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null || media == null || newMedia == null) {
            FlashBridge.err(cb, 400, "MEDIA_INVALID");
            return;
        }
        String wanted = inputMediaJson(media).toString();
        select("bot_preview_media", "bot_id=eq." + botId
                + "&select=id,media&limit=100", rows -> {
            String targetId = null;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject stored = row.optJSONObject("media");
                if (stored != null && wanted.equals(stored.toString())) {
                    targetId = row.optString("id", "");
                    break;
                }
            }
            if (targetId == null) {
                FlashBridge.err(cb, 400, "MEDIA_INVALID");
                return;
            }
            try {
                write("bot_preview_media", "id=eq." + targetId,
                        new JSONObject().put("media",
                                inputMediaJson(newMedia)),
                        false, done -> {
                            TL_bots.botPreviewMedia res =
                                    new TL_bots.botPreviewMedia();
                            res.date = (int) (System
                                    .currentTimeMillis() / 1000);
                            res.media = previewMediaOf(
                                    inputMediaJson(newMedia));
                            FlashBridge.ok(cb, res);
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void reorderPreviewMedia(TLGen_InputUser bot,
                                            String lang,
                                            ArrayList<TLRPC.InputMedia>
                                                    order,
                                            RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(bot);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("bot_preview_media", "bot_id=eq." + botId
                + "&select=id,media&limit=100", rows -> {
            HashMap<String, String> byMedia = new HashMap<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject stored = row.optJSONObject("media");
                if (stored != null) {
                    byMedia.put(stored.toString(),
                            row.optString("id", ""));
                }
            }
            ArrayList<String> ordered = new ArrayList<>();
            if (order != null) {
                for (TLRPC.InputMedia item : order) {
                    String id = byMedia.get(
                            inputMediaJson(item).toString());
                    if (id != null) ordered.add(id);
                }
            }
            reorderPreviewAt(ordered, 0, cb);
        }, cb);
    }

    private static void reorderPreviewAt(ArrayList<String> ordered,
                                         int at, RequestDelegate cb) {
        if (at >= ordered.size()) {
            okBool(cb, true);
            return;
        }
        try {
            write("bot_preview_media", "id=eq." + ordered.get(at),
                    new JSONObject().put("position", at), false,
                    rows -> reorderPreviewAt(ordered, at + 1, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void checkDownloadParams(
            TL_bots.checkDownloadFileParams req, RequestDelegate cb) {
        String url = req.url == null ? "" : req.url;
        String name = req.file_name == null ? "" : req.file_name;
        boolean ok = (url.startsWith("https://flash.deltadev.me/")
                || url.contains(".supabase.co/storage/"))
                && !name.contains("/") && !name.contains("..")
                && !name.isEmpty();
        okBool(cb, ok);
    }

    // ================= account =================

    private static boolean isWebSession(JSONObject row) {
        String platform = row.optString("platform", "")
                .toLowerCase(java.util.Locale.US);
        String app = row.optString("app_name", "")
                .toLowerCase(java.util.Locale.US);
        String pkg = row.optString("package_name", "");
        return platform.contains("web") || app.contains("web")
                || app.contains("browser")
                || (pkg.isEmpty() && platform.contains("desktop"));
    }

    private static void webAuthorizations(RequestDelegate cb) {
        if (needMe(cb)) return;
        rpc("list_my_sessions", new JSONObject(), rows -> {
            TL_account.webAuthorizations res =
                    new TL_account.webAuthorizations();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || !isWebSession(row)) continue;
                TLGen_WebAuthorization auth =
                        new TLGen_WebAuthorization();
                auth.hash = row.optLong("hash", 0);
                auth.bot_id = 0;
                auth.domain = "flash.deltadev.me";
                auth.browser = row.optString("app_name", "Flash X Web");
                auth.platform = row.optString("platform", "");
                auth.date_created = (int) row.optLong("date_created", 0);
                auth.date_active = (int) row.optLong("date_active", 0);
                auth.ip = "";
                auth.region = row.optString("timezone", "");
                res.authorizations.add(auth);
            }
            FlashBridge.ok(cb, res);
        }, cb);
    }

    private static void resetWebAuthorization(long hash,
                                              RequestDelegate cb) {
        if (needMe(cb)) return;
        rpc("list_my_sessions", new JSONObject(), rows -> {
            boolean found = false;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && isWebSession(row)
                        && row.optLong("hash", 0) == hash
                        && !row.optBoolean("current", false)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                FlashBridge.err(cb, 400, "AUTH_HASH_INVALID");
                return;
            }
            try {
                rpc("revoke_my_session",
                        new JSONObject().put("p_hash", hash),
                        done -> okBool(cb, true), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void resetWebAuthorizations(RequestDelegate cb) {
        if (needMe(cb)) return;
        rpc("list_my_sessions", new JSONObject(), rows -> {
            ArrayList<Long> hashes = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && isWebSession(row)
                        && !row.optBoolean("current", false)) {
                    hashes.add(row.optLong("hash", 0));
                }
            }
            revokeSessionsAt(hashes, 0, cb);
        }, cb);
    }

    private static void revokeSessionsAt(ArrayList<Long> hashes, int at,
                                         RequestDelegate cb) {
        if (at >= hashes.size()) {
            okBool(cb, true);
            return;
        }
        try {
            rpc("revoke_my_session",
                    new JSONObject().put("p_hash", hashes.get(at)),
                    rows -> revokeSessionsAt(hashes, at + 1, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void savedRingtones(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("saved_ringtones", "owner_id=eq." + me()
                + "&select=media,name,mime,created_at"
                + "&order=created_at.desc&limit=100", rows -> {
            TL_account.TL_savedRingtones res =
                    new TL_account.TL_savedRingtones();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject media = row.optJSONObject("media");
                if (media == null) continue;
                TLRPC.TL_document doc = FlashFiles.document(media);
                if (doc != null) res.ringtones.add(doc);
            }
            res.hash = res.ringtones.size();
            FlashBridge.ok(cb, res);
        }, cb);
    }

    private static void saveRingtone(TL_account.saveRingtone req,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        long documentId = req.id == null ? 0 : req.id.id;
        if (req.unsave) {
            select("saved_ringtones", "owner_id=eq." + me()
                    + "&select=id,media&limit=100", rows -> {
                ArrayList<String> ids = new ArrayList<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    JSONObject media = row.optJSONObject("media");
                    TLRPC.TL_document doc = media == null ? null
                            : FlashFiles.document(media);
                    if (doc != null && doc.id == documentId) {
                        ids.add(row.optString("id", ""));
                    }
                }
                deleteRingtonesAt(ids, 0, cb);
            }, cb);
            return;
        }
        // Saving an existing document as ringtone: find it in my
        // messages' media snapshots; if it is not ours, say so.
        select("messages", "sender_id=eq." + me()
                + "&media=not.is.null&select=media"
                + "&order=created_at.desc&limit=200", rows -> {
            JSONObject found = null;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                JSONObject media = row == null ? null
                        : row.optJSONObject("media");
                TLRPC.TL_document doc = media == null ? null
                        : FlashFiles.document(media);
                if (doc != null && doc.id == documentId) {
                    found = media;
                    break;
                }
            }
            if (found == null) {
                FlashBridge.err(cb, 400, "DOCUMENT_INVALID");
                return;
            }
            try {
                write("saved_ringtones", null, new JSONObject()
                        .put("owner_id", me()).put("media", found)
                        .put("name", found.optString("file_name", ""))
                        .put("mime", found.optString("mime",
                                "audio/mpeg")),
                        true, done -> FlashBridge.ok(cb,
                                new TL_account.TL_savedRingtone()), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void deleteRingtonesAt(ArrayList<String> ids, int at,
                                          RequestDelegate cb) {
        if (at >= ids.size()) {
            FlashBridge.ok(cb, new TL_account.TL_savedRingtone());
            return;
        }
        delete("saved_ringtones", "id=eq." + ids.get(at),
                rows -> deleteRingtonesAt(ids, at + 1, cb), cb);
    }

    private static void uploadRingtone(TL_account.uploadRingtone req,
                                       RequestDelegate cb) {
        if (needMe(cb)) return;
        byte[] bytes = req.file == null ? null
                : FlashFiles.assemble(req.file);
        if (bytes == null) {
            FlashBridge.err(cb, 400, "FILE_INVALID");
            return;
        }
        String name = req.file_name == null || req.file_name.isEmpty()
                ? req.file.name : req.file_name;
        String mime = req.mime_type == null || req.mime_type.isEmpty()
                ? FlashFiles.mime(name, "audio/mpeg") : req.mime_type;
        String path = FlashFiles.newPath(me(), name, mime);
        FlashFiles.upload("media", path, bytes, mime, () -> {
            FlashFiles.forget(req.file);
            try {
                JSONObject media = FlashFiles.mediaJson("media", path,
                        mime, 0, 0, 0, bytes.length, name, "audio");
                write("saved_ringtones", null, new JSONObject()
                        .put("owner_id", me()).put("media", media)
                        .put("name", name).put("mime", mime),
                        true, rows -> FlashBridge.ok(cb,
                                FlashFiles.document(media)), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static void confirmBotConnection(
            TL_account.confirmBotConnection req, RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(req.bot_id);
        if (botId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        select("bots", "id=eq." + botId + "&select=id&limit=1", rows -> {
            if (rows.length() == 0) {
                FlashBridge.err(cb, 400, "USER_ID_INVALID");
                return;
            }
            try {
                upsert("bot_write_access", "user_id,bot_id",
                        new JSONObject().put("user_id", me())
                                .put("bot_id", botId)
                                .put("allowed", true)
                                .put("updated_at", java.time.Instant
                                        .now().toString()),
                        done -> okBool(cb, true), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void requirementsToContact(
            TL_account.getRequirementsToContact req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        Vector<TL_account.RequirementToContact> res = new Vector<>(
                TL_account.RequirementToContact::TLdeserialize);
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        for (TLGen_InputUser user : req.id) {
            String id = uuid(user);
            ids.add(id == null ? "" : id);
        }
        StringBuilder in = new StringBuilder();
        for (String id : ids) {
            if (id.isEmpty()) continue;
            if (in.length() > 0) in.append(',');
            in.append(id);
        }
        if (in.length() == 0) {
            for (int i = 0; i < ids.size(); i++) {
                res.objects.add(
                        new TL_account.requirementToContactEmpty());
            }
            FlashBridge.ok(cb, res);
            return;
        }
        // Paid-DM price lives on the recipient's monoforum/direct chat
        // settings (direct_messages_stars); no price = no requirement.
        select("chats", "owner_id=in.(" + in + ")"
                + "&direct_messages_stars=gt.0"
                + "&select=owner_id,direct_messages_stars&limit=100",
                rows -> {
                    HashMap<String, Long> price = new HashMap<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        price.put(row.optString("owner_id", ""),
                                row.optLong("direct_messages_stars", 0));
                    }
                    for (String id : ids) {
                        Long stars = price.get(id);
                        if (stars != null && stars > 0
                                && !id.equals(me())) {
                            TL_account.requirementToContactPaidMessages
                                    item = new TL_account
                                            .requirementToContactPaidMessages();
                            item.stars_amount = stars;
                            res.objects.add(item);
                        } else {
                            res.objects.add(new TL_account
                                    .requirementToContactEmpty());
                        }
                    }
                    FlashBridge.ok(cb, res);
                }, cb);
    }

    private static void paidMessagesRevenue(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("stars_ledger", "user_id=eq." + me()
                + "&delta=gt.0&kind=in.(paid_message,paid_messages,"
                + "direct_message,subscription)"
                + "&select=delta&limit=1000", rows -> {
            long total = 0;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) total += row.optLong("delta", 0);
            }
            TL_account.paidMessagesRevenue res =
                    new TL_account.paidMessagesRevenue();
            res.stars_amount = total;
            FlashBridge.ok(cb, res);
        }, cb);
    }

    private static void toggleNoPaidException(
            TL_account.toggleNoPaidMessagesException req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String userId = uuid(req.user_id);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            upsert("paid_message_exceptions", "owner_id,user_id",
                    new JSONObject().put("owner_id", me())
                            .put("user_id", userId)
                            .put("require_payment", req.require_payment)
                            .put("updated_at",
                                    java.time.Instant.now().toString()),
                    rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void uploadContactPhoto(
            TLMethod_photos_uploadContactProfilePhoto req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String target = uuid(req.user_id);
        byte[] bytes = req.file == null ? null
                : FlashFiles.assemble(req.file);
        if (target == null || bytes == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        String mime = FlashFiles.mime(req.file.name, "image/jpeg");
        String path = FlashFiles.newPath(me(), req.file.name, mime);
        FlashFiles.upload("avatars", path, bytes, mime, () -> {
            FlashFiles.forget(req.file);
            try {
                JSONObject media = FlashFiles.mediaJson("avatars", path,
                        mime, 640, 640, 0, bytes.length,
                        req.file.name, "photo");
                // suggest=true sends it to the contact to accept;
                // save=true keeps it as my contact photo for them.
                // Neither silently replaces their real avatar.
                write("profile_photo_suggestions", null, new JSONObject()
                        .put("from_id", me()).put("to_id", target)
                        .put("media", media)
                        .put("status", req.suggest ? "pending"
                                : "saved"),
                        true, rows -> {
                            TLGen_photos_Photo res =
                                    new TLGen_photos_Photo();
                            res.photo = FlashFiles.photo(media);
                            ArrayList<String> ids = new ArrayList<>();
                            ids.add(target);
                            FlashBridge.loadProfiles(ids, users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    // ================= phone change / confirm =================

    private static void startPhoneCode(String phone,
                                       RequestDelegate cb) {
        if (needMe(cb)) return;
        if (phone == null || phone.trim().isEmpty()) {
            FlashBridge.err(cb, 400, "PHONE_NUMBER_INVALID");
            return;
        }
        try {
            rpcAnon("start_phone_verification",
                    new JSONObject().put("p_phone", phone), rows -> {
                        JSONObject row = first(rows);
                        String error = row == null ? "error"
                                : row.optString("error", "");
                        if (!error.isEmpty()) {
                            FlashBridge.err(cb,
                                    "flood_wait".equals(error) ? 420 : 400,
                                    "flood_wait".equals(error)
                                            ? "FLOOD_WAIT_3600"
                                            : "PHONE_NUMBER_INVALID");
                            return;
                        }
                        TLGen_auth_SentCode res =
                                new TLGen_auth_SentCode();
                        res.phone_code_hash =
                                row.optString("session_id", "");
                        TLGen_auth_SentCodeType_sentCodeTypeApp type =
                                new TLGen_auth_SentCodeType_sentCodeTypeApp();
                        type.length = 6;
                        res.type = type;
                        res.timeout = 60;
                        FlashBridge.ok(cb, res);
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void myPhone(Consumer<String> ok,
                                RequestDelegate cb) {
        rpc("get_my_phone", new JSONObject(), rows -> {
            JSONObject row = first(rows);
            String phone = null;
            if (rows.length() > 0 && rows.opt(0) instanceof String) {
                phone = clean((String) rows.opt(0));
            } else if (row != null) {
                phone = clean(row.optString("get_my_phone",
                        row.optString("phone", null)));
            }
            ok.accept(phone);
        }, cb);
    }

    private static void changePhone(String sessionId, String code,
                                    RequestDelegate cb) {
        if (needMe(cb)) return;
        String session = clean(sessionId);
        if (session == null) {
            FlashBridge.err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        try {
            rpc("flash_change_phone", new JSONObject()
                    .put("p_session", session)
                    .put("p_code", code == null ? "" : code),
                    rows -> {
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(me());
                        FlashBridge.loadProfiles(ids, users -> {
                            if (users.isEmpty()) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            } else {
                                FlashBridge.ok(cb, users.get(0));
                            }
                        });
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void confirmPhone(String sessionId, String code,
                                     RequestDelegate cb) {
        if (needMe(cb)) return;
        String session = clean(sessionId);
        if (session == null) {
            FlashBridge.err(cb, 400, "PHONE_CODE_INVALID");
            return;
        }
        try {
            rpc("flash_confirm_phone", new JSONObject()
                    .put("p_session", session)
                    .put("p_code", code == null ? "" : code),
                    rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    // ================= shared folders (chatlists) =================

    private static JSONArray peersJson(
            ArrayList<TLGen_InputPeer> peers) {
        JSONArray out = new JSONArray();
        if (peers == null) return out;
        for (TLGen_InputPeer peer : peers) {
            if (peer == null) continue;
            try {
                if (peer.channel_id != 0) {
                    String id = FlashBridge.uuidForLong(
                            peer.channel_id);
                    if (id != null) out.put(new JSONObject()
                            .put("kind", "channel").put("id", id));
                } else if (peer.chat_id != 0) {
                    String id = FlashBridge.uuidForLong(peer.chat_id);
                    if (id != null) out.put(new JSONObject()
                            .put("kind", "chat").put("id", id));
                } else if (peer.user_id != 0) {
                    String id = FlashBridge.uuidForLong(peer.user_id);
                    if (id != null) out.put(new JSONObject()
                            .put("kind", "user").put("id", id));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static ArrayList<TLGen_Peer> peersOf(JSONArray array) {
        ArrayList<TLGen_Peer> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String kind = item.optString("kind", "");
            String id = clean(item.optString("id", null));
            if (id == null) continue;
            if ("channel".equals(kind)) {
                out.add(peerOf(id, "channel"));
            } else if ("chat".equals(kind)) {
                out.add(peerOf(id, "group"));
            } else {
                out.add(userPeer(id));
            }
        }
        return out;
    }

    private static void folderRow(int filterId,
                                  Consumer<JSONObject> ok,
                                  RequestDelegate cb) {
        select("chat_folders", "owner_id=eq." + me()
                + "&client_id=eq." + filterId + "&select=*&limit=1",
                rows -> ok.accept(first(rows)), cb);
    }

    private static TLGen_DialogFilter_dialogFilter dialogFilter(JSONObject folder,
                                                      int filterId) {
        TLGen_DialogFilter_dialogFilter filter = new TLGen_DialogFilter_dialogFilter();
        filter.id = filterId;
        filter.title = new TLRPC.TL_textWithEntities();
        filter.title.text = folder == null ? ""
                : folder.optString("title", "");
        if (filter.title.text == null
                || "null".equals(filter.title.text)) {
            filter.title.text = "";
        }
        filter.emoticon = folder == null ? null
                : clean(folder.optString("emoji", null));
        if (filter.emoticon != null) filter.flags |= 1 << 25;
        filter.color = folder == null ? 0 : folder.optInt("color", 0);
        if (filter.color != 0) filter.flags |= 1 << 27;
        JSONArray include = folder == null ? null
                : folder.optJSONArray("include_peers");
        if (include != null) {
            for (int i = 0; i < include.length(); i++) {
                JSONObject item = include.optJSONObject(i);
                if (item == null) continue;
                String kind = item.optString("kind", "");
                String id = clean(item.optString("id", null));
                if (id == null) continue;
                if ("channel".equals(kind)) {
                    TLGen_InputPeer_inputPeerChannel peer =
                            new TLGen_InputPeer_inputPeerChannel();
                    peer.channel_id = FlashBridge.longId(id);
                    peer.access_hash = peer.channel_id;
                    filter.include_peers.add(peer);
                } else if ("chat".equals(kind)) {
                    TLGen_InputPeer_inputPeerChat peer =
                            new TLGen_InputPeer_inputPeerChat();
                    peer.chat_id = FlashBridge.longId(id);
                    filter.include_peers.add(peer);
                } else {
                    TLGen_InputPeer_inputPeerUser peer =
                            new TLGen_InputPeer_inputPeerUser();
                    peer.user_id = FlashBridge.longId(id);
                    peer.access_hash = peer.user_id;
                    filter.include_peers.add(peer);
                }
            }
        }
        return filter;
    }

    private static TL_chatlists.TL_exportedChatlistInvite inviteObject(
            JSONObject row) {
        TL_chatlists.TL_exportedChatlistInvite invite =
                new TL_chatlists.TL_exportedChatlistInvite();
        invite.revoked = row.optBoolean("revoked", false);
        invite.title = row.optString("title", "");
        if (invite.title == null || "null".equals(invite.title)) {
            invite.title = "";
        }
        invite.url = FlashBridge.profileLinkBase() + "addlist/"
                + row.optString("slug", "");
        invite.peers.addAll(peersOf(row.optJSONArray("peers")));
        invite.flags = invite.revoked ? 1 : 0;
        return invite;
    }

    private static void exportChatlistInvite(
            TL_chatlists.TL_chatlists_exportChatlistInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        folderRow(filterId, folder -> {
            if (folder == null) {
                FlashBridge.err(cb, 400, "FILTER_ID_INVALID");
                return;
            }
            JSONArray peers = req.peers != null && !req.peers.isEmpty()
                    ? peersJson(req.peers)
                    : folder.optJSONArray("include_peers");
            if (peers == null) peers = new JSONArray();
            String slug = java.util.UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 16);
            try {
                JSONObject row = new JSONObject().put("slug", slug)
                        .put("owner_id", me())
                        .put("folder_client_id", filterId)
                        .put("title", req.title == null
                                ? folder.optString("title", "")
                                : req.title)
                        .put("emoticon", folder.optString("emoji", ""))
                        .put("peers", peers);
                write("chatlist_invites", null, row, true, done -> {
                    TL_chatlists.TL_chatlists_exportedChatlistInvite res =
                            new TL_chatlists
                                    .TL_chatlists_exportedChatlistInvite();
                    res.filter = dialogFilter(folder, filterId);
                    res.invite = inviteObject(row);
                    FlashBridge.ok(cb, res);
                }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void exportedChatlistInvites(
            TL_chatlists.TL_chatlists_getExportedInvites req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        select("chatlist_invites", "owner_id=eq." + me()
                + "&folder_client_id=eq." + filterId
                + "&select=*&order=created_at.desc&limit=100",
                rows -> {
                    TL_chatlists.TL_chatlists_exportedInvites res =
                            new TL_chatlists
                                    .TL_chatlists_exportedInvites();
                    ArrayList<String> chatIds = new ArrayList<>();
                    ArrayList<String> userIds = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        res.invites.add(inviteObject(row));
                        JSONArray peers = row.optJSONArray("peers");
                        if (peers == null) continue;
                        for (int j = 0; j < peers.length(); j++) {
                            JSONObject peer = peers.optJSONObject(j);
                            if (peer == null) continue;
                            String id = clean(
                                    peer.optString("id", null));
                            if (id == null) continue;
                            if ("user".equals(
                                    peer.optString("kind", ""))) {
                                if (!userIds.contains(id)) {
                                    userIds.add(id);
                                }
                            } else if (!chatIds.contains(id)) {
                                chatIds.add(id);
                            }
                        }
                    }
                    FlashBridge.loadChats(chatIds, chats -> {
                        res.chats.addAll(chats);
                        FlashBridge.loadProfiles(userIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    });
                }, cb);
    }

    private static void editChatlistInvite(
            TL_chatlists.TL_chatlists_editExportedInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String slug = clean(req.slug);
        if (slug == null) {
            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
            return;
        }
        try {
            JSONObject patch = new JSONObject()
                    .put("revoked", req.revoked)
                    .put("updated_at", java.time.Instant.now().toString());
            if (req.title != null) patch.put("title", req.title);
            if (req.peers != null && !req.peers.isEmpty()) {
                patch.put("peers", peersJson(req.peers));
            }
            write("chatlist_invites", "slug=eq." + enc(slug)
                    + "&owner_id=eq." + me(), patch, false,
                    rows -> select("chatlist_invites",
                            "slug=eq." + enc(slug) + "&select=*&limit=1",
                            found -> {
                                JSONObject row = first(found);
                                if (row == null) {
                                    FlashBridge.err(cb, 400,
                                            "INVITE_HASH_INVALID");
                                } else {
                                    FlashBridge.ok(cb,
                                            inviteObject(row));
                                }
                            }, cb), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void deleteChatlistInvite(
            TL_chatlists.TL_chatlists_deleteExportedInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String slug = clean(req.slug);
        if (slug == null) {
            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
            return;
        }
        delete("chatlist_invites", "slug=eq." + enc(slug)
                + "&owner_id=eq." + me(),
                rows -> okBool(cb, true), cb);
    }

    private static String slugOf(String raw) {
        String slug = clean(raw);
        if (slug == null) return null;
        int slash = slug.lastIndexOf('/');
        return slash >= 0 ? slug.substring(slash + 1) : slug;
    }

    private static void checkChatlistInvite(
            TL_chatlists.TL_chatlists_checkChatlistInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String slug = slugOf(req.slug);
        if (slug == null) {
            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
            return;
        }
        select("chatlist_invites", "slug=eq." + enc(slug)
                + "&revoked=eq.false&select=*&limit=1", rows -> {
            JSONObject row = first(rows);
            if (row == null) {
                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                return;
            }
            JSONArray peers = row.optJSONArray("peers");
            ArrayList<String> chatIds = new ArrayList<>();
            ArrayList<String> userIds = new ArrayList<>();
            if (peers != null) {
                for (int i = 0; i < peers.length(); i++) {
                    JSONObject peer = peers.optJSONObject(i);
                    if (peer == null) continue;
                    String id = clean(peer.optString("id", null));
                    if (id == null) continue;
                    if ("user".equals(peer.optString("kind", ""))) {
                        if (!userIds.contains(id)) userIds.add(id);
                    } else if (!chatIds.contains(id)) {
                        chatIds.add(id);
                    }
                }
            }
            select("chatlist_subscriptions", "user_id=eq." + me()
                    + "&slug=eq." + enc(slug)
                    + "&select=filter_client_id&limit=1", subs -> {
                JSONObject sub = first(subs);
                FlashBridge.loadChats(chatIds, chats -> {
                    FlashBridge.loadProfiles(userIds, users -> {
                        if (sub != null) {
                            TL_chatlists
                                    .TL_chatlists_chatlistInviteAlready
                                    res = new TL_chatlists
                                            .TL_chatlists_chatlistInviteAlready();
                            res.filter_id = sub.optInt(
                                    "filter_client_id", 0);
                            res.already_peers.addAll(peersOf(peers));
                            res.chats.addAll(chats);
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        } else {
                            TL_chatlists.TL_chatlists_chatlistInvite
                                    res = new TL_chatlists
                                            .TL_chatlists_chatlistInvite();
                            res.title =
                                    new TLRPC.TL_textWithEntities();
                            res.title.text = row.optString("title", "");
                            res.emoticon = clean(row.optString(
                                    "emoticon", null));
                            if (res.emoticon != null) res.flags |= 1;
                            res.peers.addAll(peersOf(peers));
                            res.chats.addAll(chats);
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        }
                    });
                });
            }, cb);
        }, cb);
    }

    private static void joinChatlistInvite(
            TL_chatlists.TL_chatlists_joinChatlistInvite req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String slug = slugOf(req.slug);
        if (slug == null) {
            FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
            return;
        }
        try {
            rpc("flash_join_chatlist",
                    new JSONObject().put("p_slug", slug),
                    rows -> {
                        FlashBridge.loadDialogs(null);
                        FlashBridge.pushDialogFiltersUpdate();
                        FlashBridge.ok(cb, updates());
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void chatlistUpdates(
            TL_chatlists.TL_chatlists_getChatlistUpdates req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        select("chatlist_subscriptions", "user_id=eq." + me()
                + "&filter_client_id=eq." + filterId
                + "&select=slug,seen_peers&limit=1", subs -> {
            JSONObject sub = first(subs);
            TL_chatlists.TL_chatlists_chatlistUpdates res =
                    new TL_chatlists.TL_chatlists_chatlistUpdates();
            if (sub == null) {
                FlashBridge.ok(cb, res);
                return;
            }
            String slug = sub.optString("slug", "");
            Set<String> seen = new HashSet<>();
            JSONArray seenPeers = sub.optJSONArray("seen_peers");
            if (seenPeers != null) {
                for (int i = 0; i < seenPeers.length(); i++) {
                    JSONObject peer = seenPeers.optJSONObject(i);
                    if (peer != null) {
                        seen.add(peer.optString("kind", "") + ":"
                                + peer.optString("id", ""));
                    }
                }
            }
            select("chatlist_invites", "slug=eq." + enc(slug)
                    + "&select=peers&limit=1", rows -> {
                JSONObject row = first(rows);
                JSONArray peers = row == null ? null
                        : row.optJSONArray("peers");
                ArrayList<String> chatIds = new ArrayList<>();
                ArrayList<String> userIds = new ArrayList<>();
                if (peers != null) {
                    for (int i = 0; i < peers.length(); i++) {
                        JSONObject peer = peers.optJSONObject(i);
                        if (peer == null) continue;
                        String key = peer.optString("kind", "") + ":"
                                + peer.optString("id", "");
                        if (seen.contains(key)) continue;
                        String id = clean(peer.optString("id", null));
                        if (id == null) continue;
                        res.missing_peers.addAll(peersOf(
                                new JSONArray().put(peer)));
                        if ("user".equals(peer.optString("kind", ""))) {
                            if (!userIds.contains(id)) userIds.add(id);
                        } else if (!chatIds.contains(id)) {
                            chatIds.add(id);
                        }
                    }
                }
                FlashBridge.loadChats(chatIds, chats -> {
                    res.chats.addAll(chats);
                    FlashBridge.loadProfiles(userIds, users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                });
            }, cb);
        }, cb);
    }

    private static void joinChatlistUpdates(
            TL_chatlists.TL_chatlists_joinChatlistUpdates req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        select("chatlist_subscriptions", "user_id=eq." + me()
                + "&filter_client_id=eq." + filterId
                + "&select=slug&limit=1", subs -> {
            JSONObject sub = first(subs);
            if (sub == null) {
                FlashBridge.err(cb, 400, "FILTER_ID_INVALID");
                return;
            }
            try {
                rpc("flash_join_chatlist", new JSONObject()
                        .put("p_slug", sub.optString("slug", "")),
                        rows -> {
                            // Refresh my folder copy from the invite.
                            select("chatlist_invites", "slug=eq."
                                    + enc(sub.optString("slug", ""))
                                    + "&select=peers,title&limit=1",
                                    invites -> {
                                        JSONObject invite =
                                                first(invites);
                                        if (invite == null) {
                                            FlashBridge.ok(cb,
                                                    updates());
                                            return;
                                        }
                                        try {
                                            write("chat_folders",
                                                    "owner_id=eq." + me()
                                                            + "&client_id=eq."
                                                            + filterId,
                                                    new JSONObject().put(
                                                            "include_peers",
                                                            invite
                                                                    .optJSONArray(
                                                                            "peers")),
                                                    false, done -> {
                                                        FlashBridge
                                                                .pushDialogFiltersUpdate();
                                                        FlashBridge.ok(
                                                                cb,
                                                                updates());
                                                    }, cb);
                                        } catch (Exception e) {
                                            FlashBridge.errSilent(cb,
                                                    "FLASH_ERROR");
                                        }
                                    }, cb);
                        }, cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }

    private static void hideChatlistUpdates(
            TL_chatlists.TL_chatlists_hideChatlistUpdates req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        select("chatlist_subscriptions", "user_id=eq." + me()
                + "&filter_client_id=eq." + filterId
                + "&select=slug&limit=1", subs -> {
            JSONObject sub = first(subs);
            if (sub == null) {
                okBool(cb, true);
                return;
            }
            select("chatlist_invites", "slug=eq."
                    + enc(sub.optString("slug", ""))
                    + "&select=peers&limit=1", rows -> {
                JSONObject row = first(rows);
                JSONArray peers = row == null ? new JSONArray()
                        : row.optJSONArray("peers");
                try {
                    write("chatlist_subscriptions", "user_id=eq." + me()
                            + "&filter_client_id=eq." + filterId,
                            new JSONObject().put("seen_peers",
                                    peers == null ? new JSONArray()
                                            : peers),
                            false, done -> okBool(cb, true), cb);
                } catch (Exception e) {
                    FlashBridge.errSilent(cb, "FLASH_ERROR");
                }
            }, cb);
        }, cb);
    }

    private static void leaveChatlist(
            TL_chatlists.TL_chatlists_leaveChatlist req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        JSONArray leaveChats = new JSONArray();
        if (req.peers != null) {
            for (TLGen_InputPeer peer : req.peers) {
                if (peer == null) continue;
                String id = peer.channel_id != 0
                        ? FlashBridge.uuidForLong(peer.channel_id)
                        : peer.chat_id != 0
                                ? FlashBridge.uuidForLong(peer.chat_id)
                                : null;
                if (id != null) leaveChats.put(id);
            }
        }
        try {
            rpc("flash_leave_chatlist", new JSONObject()
                    .put("p_filter_id", filterId)
                    .put("p_leave_chats", leaveChats),
                    rows -> {
                        FlashBridge.pushDialogFiltersUpdate();
                        FlashBridge.loadDialogs(null);
                        FlashBridge.ok(cb, updates());
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void leaveChatlistSuggestions(
            TL_chatlists.TL_chatlists_getLeaveChatlistSuggestions req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        int filterId = req.chatlist == null ? 0 : req.chatlist.filter_id;
        folderRow(filterId, folder -> {
            Vector<TLGen_Peer> res = new Vector<>(
                    TLGen_Peer::TLdeserialize);
            if (folder != null) {
                res.objects.addAll(peersOf(
                        folder.optJSONArray("include_peers")));
            }
            FlashBridge.ok(cb, res);
        }, cb);
    }

    // ================= stars subscriptions =================

    private static void starsSubscriptions(RequestDelegate cb) {
        if (needMe(cb)) return;
        select("stars_balances", "user_id=eq." + me()
                + "&select=balance&limit=1", balances -> {
            JSONObject balance = first(balances);
            select("stars_subscriptions", "user_id=eq." + me()
                    + "&select=*&order=created_at.desc&limit=100",
                    rows -> {
                        TL_stars.StarsStatus res =
                                new TL_stars.StarsStatus();
                        res.balance = new TL_stars.TL_starsAmount();
                        res.balance.amount = balance == null ? 0
                                : balance.optLong("balance", 0);
                        ArrayList<String> chatIds = new ArrayList<>();
                        ArrayList<String> userIds = new ArrayList<>();
                        long missing = 0;
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            TL_stars.TL_starsSubscription sub =
                                    new TL_stars.TL_starsSubscription();
                            sub.id = row.optString("id", "");
                            String peerId = clean(
                                    row.optString("peer_id", null));
                            String kind = row.optString(
                                    "peer_kind", "chat");
                            sub.peer = peerId == null
                                    ? userPeer(me())
                                    : "user".equals(kind)
                                            ? userPeer(peerId)
                                            : peerOf(peerId, "channel");
                            sub.until_date = (int)
                                    FlashBridge.epochSeconds(row
                                            .optString("until_at", null));
                            sub.pricing = new TL_stars
                                    .TL_starsSubscriptionPricing();
                            sub.pricing.period = row.optInt(
                                    "period_days", 30) * 86400;
                            sub.pricing.amount = row.optLong(
                                    "pricing_stars", 0);
                            sub.canceled = row.optBoolean(
                                    "canceled", false);
                            sub.can_refulfill = !sub.canceled;
                            sub.missing_balance = !sub.canceled
                                    && res.balance.amount
                                            < sub.pricing.amount
                                    && sub.until_date < System
                                            .currentTimeMillis() / 1000;
                            if (sub.missing_balance) {
                                missing += sub.pricing.amount
                                        - res.balance.amount;
                            }
                            sub.flags = (sub.canceled ? 1 : 0)
                                    | (sub.can_refulfill ? 2 : 0)
                                    | (sub.missing_balance ? 4 : 0);
                            res.subscriptions.add(sub);
                            if (peerId != null) {
                                if ("user".equals(kind)) {
                                    if (!userIds.contains(peerId)) {
                                        userIds.add(peerId);
                                    }
                                } else if (!chatIds.contains(peerId)) {
                                    chatIds.add(peerId);
                                }
                            }
                        }
                        res.subscriptions_missing_balance = missing;
                        res.flags = 1;
                        FlashBridge.loadChats(chatIds, chats -> {
                            res.chats.addAll(chats);
                            FlashBridge.loadProfiles(userIds, users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }, cb);
        }, cb);
    }

    private static void changeStarsSubscription(
            TL_stars.TL_changeStarsSubscription req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String id = clean(req.subscription_id);
        if (id == null || req.canceled == null) {
            FlashBridge.err(cb, 400, "SUBSCRIPTION_INVALID");
            return;
        }
        try {
            write("stars_subscriptions", "id=eq." + enc(id)
                    + "&user_id=eq." + me(),
                    new JSONObject().put("canceled", req.canceled),
                    false, rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void fulfillStarsSubscription(
            TL_stars.TL_fulfillStarsSubscription req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String id = clean(req.subscription_id);
        if (id == null) {
            FlashBridge.err(cb, 400, "SUBSCRIPTION_INVALID");
            return;
        }
        try {
            rpc("flash_fulfill_stars_subscription",
                    new JSONObject().put("p_id", id), rows -> {
                        JSONObject row = first(rows);
                        boolean ok = row != null
                                && row.optBoolean("ok", false);
                        if (!ok) {
                            FlashBridge.err(cb, 400,
                                    "BALANCE_TOO_LOW");
                            return;
                        }
                        okBool(cb, true);
                    }, cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    // ================= statistics =================

    private static void messagePublicForwards(
            TL_stats.TL_getMessagePublicForwards req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        String chatId = req.channel == null ? null
                : FlashBridge.uuidForLong(req.channel.channel_id);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        select("messages", "chat_id=eq." + chatId + "&seq=eq."
                + req.msg_id + "&select=id&limit=1", source -> {
            JSONObject src = first(source);
            String messageId = src == null ? null
                    : clean(src.optString("id", null));
            if (messageId == null) {
                FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                return;
            }
            int offset = 0;
            try {
                offset = Integer.parseInt(
                        req.offset == null ? "0" : req.offset);
            } catch (Exception ignored) {}
            final int off = offset;
            select("messages", "forward_from_message_id=eq." + messageId
                    + "&deleted_at=is.null&select=*"
                    + "&order=created_at.desc&limit="
                    + Math.max(1, Math.min(Math.abs(req.limit), 100))
                    + (offset > 0 ? "&offset=" + offset : ""),
                    rows -> {
                        TL_stats.TL_publicForwards res =
                                new TL_stats.TL_publicForwards();
                        ArrayList<String> chatIds = new ArrayList<>();
                        ArrayList<String> userIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String fwdChat = clean(row.optString(
                                    "chat_id", null));
                            if (fwdChat == null) continue;
                            TL_stats.TL_publicForwardMessage forward =
                                    new TL_stats
                                            .TL_publicForwardMessage();
                            forward.message = FlashBridge.toMessage(
                                    row, peerOf(fwdChat, "channel"));
                            res.forwards.add(forward);
                            if (!chatIds.contains(fwdChat)) {
                                chatIds.add(fwdChat);
                            }
                            String sender = clean(row.optString(
                                    "sender_id", null));
                            if (sender != null
                                    && !userIds.contains(sender)) {
                                userIds.add(sender);
                            }
                        }
                        res.count = off + res.forwards.size();
                        FlashBridge.loadChats(chatIds, chats -> {
                            res.chats.addAll(chats);
                            FlashBridge.loadProfiles(userIds, users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }, cb);
        }, cb);
    }

    private static void storyPublicForwards(
            TL_stats.TL_getStoryPublicForwards req,
            RequestDelegate cb) {
        if (needMe(cb)) return;
        peerAuthorChat(req.peer, ids -> storyRow(ids[0], ids[1],
                req.id, story -> {
                    if (story == null) {
                        FlashBridge.err(cb, 400, "STORY_ID_INVALID");
                        return;
                    }
                    // Story reposts are stored as stories whose media
                    // snapshot references the source story id.
                    select("stories", "media->>forward_from_story_id=eq."
                            + story.optString("id", "")
                            + "&select=*&order=created_at.desc&limit="
                            + Math.max(1, Math.min(
                                    Math.abs(req.limit), 100)),
                            rows -> {
                                TL_stats.TL_publicForwards res =
                                        new TL_stats.TL_publicForwards();
                                ArrayList<String> userIds =
                                        new ArrayList<>();
                                for (int i = 0; i < rows.length();
                                        i++) {
                                    JSONObject row =
                                            rows.optJSONObject(i);
                                    if (row == null) continue;
                                    String author = clean(row
                                            .optString("author_id",
                                                    null));
                                    TL_stories.TL_publicForwardStory
                                            forward = new TL_stories
                                                    .TL_publicForwardStory();
                                    forward.peer = author == null
                                            ? userPeer(me())
                                            : userPeer(author);
                                    forward.story =
                                            FlashStories.toStory(row);
                                    res.forwards.add(forward);
                                    if (author != null
                                            && !userIds.contains(
                                                    author)) {
                                        userIds.add(author);
                                    }
                                }
                                res.count = res.forwards.size();
                                FlashBridge.loadProfiles(userIds,
                                        users -> {
                                            res.users.addAll(users);
                                            FlashBridge.ok(cb, res);
                                        });
                            }, cb);
                }, cb), cb);
    }

    private static void pollStats(TL_stats.TL_statsGetPollStats req,
                                  RequestDelegate cb) {
        if (needMe(cb)) return;
        peerChat(req.peer, chatId -> select("messages",
                "chat_id=eq." + chatId + "&seq=eq." + req.msg_id
                        + "&select=id&limit=1", source -> {
                    JSONObject src = first(source);
                    String messageId = src == null ? null
                            : clean(src.optString("id", null));
                    if (messageId == null) {
                        FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                        return;
                    }
                    select("polls", "message_id=eq." + messageId
                            + "&select=id,options&limit=1", polls -> {
                        JSONObject poll = first(polls);
                        if (poll == null) {
                            FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                            return;
                        }
                        select("poll_votes", "poll_id=eq."
                                + poll.optString("id", "")
                                + "&select=option_index,created_at"
                                + "&order=created_at.asc&limit=5000",
                                votes -> {
                                    TL_stats.TL_statsPollStats res =
                                            new TL_stats
                                                    .TL_statsPollStats();
                                    res.votes_graph = pollGraph(
                                            poll, votes);
                                    FlashBridge.ok(cb, res);
                                }, cb);
                    }, cb);
                }, cb), cb);
    }

    private static TL_stats.StatsGraph pollGraph(JSONObject poll,
                                                 JSONArray votes) {
        // Same graph JSON shape FlashChats.chatStats emits.
        try {
            JSONArray options = poll.optJSONArray("options");
            int optionCount = options == null ? 0 : options.length();
            if (optionCount == 0 || votes.length() == 0) {
                TL_stats.TL_statsGraphError error =
                        new TL_stats.TL_statsGraphError();
                error.error = "GRAPH_EMPTY";
                return error;
            }
            LinkedHashMap<String, int[]> byDay =
                    new LinkedHashMap<>();
            for (int i = 0; i < votes.length(); i++) {
                JSONObject vote = votes.optJSONObject(i);
                if (vote == null) continue;
                long epoch = FlashBridge.epochSeconds(
                        vote.optString("created_at", null));
                String day = java.time.Instant.ofEpochSecond(epoch)
                        .atZone(java.time.ZoneId.systemDefault())
                        .toLocalDate().toString();
                int[] counts = byDay.computeIfAbsent(day,
                        k -> new int[optionCount]);
                int option = vote.optInt("option_index", -1);
                if (option >= 0 && option < optionCount) {
                    counts[option]++;
                }
            }
            JSONArray columns = new JSONArray();
            JSONArray x = new JSONArray().put("x");
            for (String day : byDay.keySet()) {
                x.put(java.time.LocalDate.parse(day)
                        .atStartOfDay(java.time.ZoneId.systemDefault())
                        .toEpochSecond() * 1000);
            }
            columns.put(x);
            JSONObject names = new JSONObject();
            JSONObject types = new JSONObject().put("x", "x");
            JSONObject colors = new JSONObject();
            String[] palette = {"#327FE5", "#E5597A", "#5DC8B8",
                    "#F5BD4F", "#9B7EDE", "#6ABF69"};
            for (int option = 0; option < optionCount; option++) {
                String key = "y" + option;
                JSONArray column = new JSONArray().put(key);
                for (int[] counts : byDay.values()) {
                    column.put(counts[option]);
                }
                columns.put(column);
                JSONObject opt = options.optJSONObject(option);
                names.put(key, opt == null
                        ? "Option " + (option + 1)
                        : opt.optString("text",
                                "Option " + (option + 1)));
                types.put(key, "line");
                colors.put(key, palette[option % palette.length]);
            }
            JSONObject graph = new JSONObject()
                    .put("columns", columns).put("names", names)
                    .put("types", types).put("colors", colors);
            TL_stats.TL_statsGraph res = new TL_stats.TL_statsGraph();
            res.json = new TLGen_DataJSON();
            res.json.data = graph.toString();
            return res;
        } catch (Exception e) {
            TL_stats.TL_statsGraphError error =
                    new TL_stats.TL_statsGraphError();
            error.error = "GRAPH_EMPTY";
            return error;
        }
    }

    // ================= top peers / misc settings =================

    private static void topPeers(TLMethod_contacts_getTopPeers req,
                                 RequestDelegate cb) {
        if (needMe(cb)) return;
        select("chat_members", "user_id=eq." + me()
                + "&select=chat_id&limit=500", memberships -> {
            ArrayList<String> chatIds = new ArrayList<>();
            for (int i = 0; i < memberships.length(); i++) {
                JSONObject row = memberships.optJSONObject(i);
                String id = row == null ? null
                        : clean(row.optString("chat_id", null));
                if (id != null) chatIds.add(id);
            }
            if (chatIds.isEmpty()) {
                FlashBridge.ok(cb, new TLGen_contacts_TopPeers_topPeers());
                return;
            }
            StringBuilder in = new StringBuilder();
            for (String id : chatIds) {
                if (in.length() > 0) in.append(',');
                in.append(id);
            }
            select("chats", "id=in.(" + in + ")&select=id,type,bot_id",
                    chats -> {
                        HashMap<String, String> typeByChat =
                                new HashMap<>();
                        HashMap<String, String> botByChat =
                                new HashMap<>();
                        for (int i = 0; i < chats.length(); i++) {
                            JSONObject row = chats.optJSONObject(i);
                            if (row == null) continue;
                            typeByChat.put(row.optString("id", ""),
                                    row.optString("type", "group"));
                            String bot = clean(
                                    row.optString("bot_id", null));
                            if (bot != null) {
                                botByChat.put(row.optString("id", ""),
                                        bot);
                            }
                        }
                        select("messages", "chat_id=in.(" + in + ")"
                                + "&deleted_at=is.null"
                                + "&select=chat_id,sender_id"
                                + "&order=created_at.desc&limit=1000",
                                messages -> {
                                    HashMap<String, Integer> counts =
                                            new HashMap<>();
                                    HashMap<String, String> otherByChat =
                                            new HashMap<>();
                                    for (int i = 0;
                                            i < messages.length(); i++) {
                                        JSONObject row = messages
                                                .optJSONObject(i);
                                        if (row == null) continue;
                                        String chatId = row.optString(
                                                "chat_id", "");
                                        counts.merge(chatId, 1,
                                                Integer::sum);
                                        String sender = clean(row
                                                .optString("sender_id",
                                                        null));
                                        if (sender != null
                                                && !sender.equals(me())) {
                                            otherByChat.putIfAbsent(
                                                    chatId, sender);
                                        }
                                    }
                                    buildTopPeers(req, typeByChat,
                                            botByChat, otherByChat,
                                            counts, cb);
                                }, cb);
                    }, cb);
        }, cb);
    }

    private static void buildTopPeers(TLMethod_contacts_getTopPeers req,
                                      HashMap<String, String> typeByChat,
                                      HashMap<String, String> botByChat,
                                      HashMap<String, String> otherByChat,
                                      HashMap<String, Integer> counts,
                                      RequestDelegate cb) {
        int limit = Math.max(1, Math.min(Math.abs(req.limit), 50));
        ArrayList<Map.Entry<String, Integer>> sorted =
                new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> b.getValue() - a.getValue());
        TLGen_contacts_TopPeers_topPeers res = new TLGen_contacts_TopPeers_topPeers();
        TLGen_TopPeerCategoryPeers correspondents =
                new TLGen_TopPeerCategoryPeers();
        correspondents.category =
                new TLRPC.TL_topPeerCategoryCorrespondents();
        TLGen_TopPeerCategoryPeers groups =
                new TLGen_TopPeerCategoryPeers();
        groups.category = new TLRPC.TL_topPeerCategoryGroups();
        TLGen_TopPeerCategoryPeers channels =
                new TLGen_TopPeerCategoryPeers();
        channels.category = new TLRPC.TL_topPeerCategoryChannels();
        ArrayList<String> chatIds = new ArrayList<>();
        ArrayList<String> userIds = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : sorted) {
            String chatId = entry.getKey();
            String type = typeByChat.getOrDefault(chatId, "group");
            TLGen_TopPeer top = new TLGen_TopPeer();
            top.rating = entry.getValue();
            if ("direct".equals(type)) {
                String other = botByChat.get(chatId);
                if (other == null) other = otherByChat.get(chatId);
                if (other == null) continue;
                if (correspondents.peers.size() >= limit) continue;
                top.peer = userPeer(other);
                correspondents.peers.add(top);
                if (!userIds.contains(other)) userIds.add(other);
            } else if ("channel".equals(type)) {
                if (channels.peers.size() >= limit) continue;
                top.peer = peerOf(chatId, "channel");
                channels.peers.add(top);
                if (!chatIds.contains(chatId)) chatIds.add(chatId);
            } else {
                if (groups.peers.size() >= limit) continue;
                top.peer = peerOf(chatId, "group");
                groups.peers.add(top);
                if (!chatIds.contains(chatId)) chatIds.add(chatId);
            }
        }
        correspondents.count = correspondents.peers.size();
        groups.count = groups.peers.size();
        channels.count = channels.peers.size();
        if (!correspondents.peers.isEmpty()) {
            res.categories.add(correspondents);
        }
        if (!groups.peers.isEmpty()) res.categories.add(groups);
        if (!channels.peers.isEmpty()) res.categories.add(channels);
        FlashBridge.loadChats(chatIds, chats -> {
            res.chats.addAll(chats);
            FlashBridge.loadProfiles(userIds, users -> {
                res.users.addAll(users);
                FlashBridge.ok(cb, res);
            });
        });
    }

    private static void saveAppLog(TLMethod_help_saveAppLog req,
                                   RequestDelegate cb) {
        if (needMe(cb)) return;
        try {
            StringBuilder report = new StringBuilder();
            if (req.events != null) {
                for (TLGen_InputAppEvent event : req.events) {
                    if (event == null) continue;
                    report.append(event.time).append(' ')
                            .append(event.type).append(' ')
                            .append(event.peer).append('\n');
                    if (report.length() > 8000) break;
                }
            }
            write("crash_reports", null, new JSONObject()
                    .put("user_id", me())
                    .put("package", "org.flash.messenger")
                    .put("last_stage", "app_log")
                    .put("report", report.toString()),
                    true, rows -> okBool(cb, true), cb);
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void reorderBotUsernames(TL_bots.reorderUsernames req,
                                            RequestDelegate cb) {
        if (needMe(cb)) return;
        String botId = uuid(req.bot);
        if (botId == null || req.order == null) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        select("bot_usernames", "bot_id=eq." + botId
                + "&select=username&limit=100", rows -> {
            Set<String> owned = new HashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) {
                    owned.add(row.optString("username", ""));
                }
            }
            for (String username : req.order) {
                if (username != null
                        && !owned.contains(username.toLowerCase(
                                java.util.Locale.US))) {
                    FlashBridge.err(cb, 400, "USERNAME_INVALID");
                    return;
                }
            }
            try {
                FlashExtra.saveSettings("settings", new JSONObject()
                        .put("bot_username_order_" + botId,
                                new JSONArray(req.order)),
                        () -> okBool(cb, true), cb);
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        }, cb);
    }
}

