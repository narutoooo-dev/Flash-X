package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.TLEnumObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Original-screen handlers for chats/groups/channels/contacts/search/media/
 * stickers/emoji. No new UI.
 */
final class FlashChats {

    private FlashChats() {}

    static boolean handle(int account, TLObject request, RequestDelegate cb) {
        if (request instanceof TLMethod_messages_getFullChat) {
            long chatId = ((TLMethod_messages_getFullChat) request).chat_id;
            getFullChat(FlashBridge.uuidForLong(chatId), false, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getFullChannel) {
            TLGen_InputChannel channel =
                    ((TLMethod_channels_getFullChannel) request).channel;
            getFullChat(channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id), true, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getParticipants) {
            TLMethod_channels_getParticipants req =
                    (TLMethod_channels_getParticipants) request;
            getParticipants(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.filter, req.offset, req.limit, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getParticipant) {
            TLMethod_channels_getParticipant req =
                    (TLMethod_channels_getParticipant) request;
            getParticipant(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.participant, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatParticipantRank) {
            TLMethod_messages_editChatParticipantRank req =
                    (TLMethod_messages_editChatParticipantRank) request;
            editParticipantRank(req.peer, req.participant, req.rank, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getCommonChats) {
            TLMethod_messages_getCommonChats commonReq =
                    (TLMethod_messages_getCommonChats) request;
            commonChats(commonReq.user_id, commonReq.max_id,
                    commonReq.limit, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_joinChannel) {
            TLMethod_channels_joinChannel req =
                    (TLMethod_channels_joinChannel) request;
            // for_news: "Add to News" joins straight into News without
            // a Chats dialog (original channel membership flow).
            joinChannel(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.for_news, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_leaveChannel) {
            TLGen_InputChannel channel =
                    ((TLMethod_channels_leaveChannel) request).channel;
            leaveChat(channel == null ? null
                    : FlashBridge.uuidForLong(channel.channel_id), cb);
            return true;
        }
        if (request instanceof TLMethod_messages_addChatUser) {
            TLMethod_messages_addChatUser req = (TLMethod_messages_addChatUser) request;
            addMember(FlashBridge.uuidForLong(req.chat_id), req.user_id, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_inviteToChannel) {
            TLMethod_channels_inviteToChannel req =
                    (TLMethod_channels_inviteToChannel) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (req.users == null || req.users.isEmpty()) {
                TLGen_messages_InvitedUsers res =
                        new TLGen_messages_InvitedUsers();
                res.updates = new TLGen_Updates_updates();
                FlashBridge.ok(cb, res);
                return true;
            }
            final int[] remaining = {req.users.size()};
            for (TLGen_InputUser user : req.users) {
                addMemberRow(chatId, user, cb, () -> {
                    if (--remaining[0] == 0) {
                        TLGen_messages_InvitedUsers res =
                                new TLGen_messages_InvitedUsers();
                        res.updates = new TLGen_Updates_updates();
                        FlashBridge.ok(cb, res);
                        FlashBridge.loadDialogs(null);
                    }
                });
            }
            return true;
        }
        if (request instanceof TLMethod_messages_deleteChatUser) {
            TLMethod_messages_deleteChatUser req =
                    (TLMethod_messages_deleteChatUser) request;
            removeMember(FlashBridge.uuidForLong(req.chat_id), req.user_id, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_editAdmin) {
            TLMethod_channels_editAdmin req = (TLMethod_channels_editAdmin) request;
            editAdmin(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.user_id, req.admin_rights, req.rank, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_editBanned) {
            TLMethod_channels_editBanned req = (TLMethod_channels_editBanned) request;
            editBanned(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.participant, req.banned_rights, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatTitle) {
            TLMethod_messages_editChatTitle req =
                    (TLMethod_messages_editChatTitle) request;
            editChat(FlashBridge.uuidForLong(req.chat_id),
                    patch("title", req.title), cb);
            return true;
        }
        if (request instanceof TLMethod_channels_editTitle) {
            TLMethod_channels_editTitle req = (TLMethod_channels_editTitle) request;
            editChat(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    patch("title", req.title), cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatAbout) {
            TLMethod_messages_editChatAbout req =
                    (TLMethod_messages_editChatAbout) request;
            String about = req.about == null ? "" : req.about;
            // Original ChatEditActivity description limit: 255.
            if (about.codePointCount(0, about.length()) > 255) {
                FlashBridge.err(cb, 400, "ABOUT_TOO_LONG");
                return true;
            }
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                if (chatId == null) {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    return;
                }
                editChat(chatId, patch("description", about), cb, true);
            });
            return true;
        }
        if (request instanceof TLMethod_channels_editPhoto) {
            TLMethod_channels_editPhoto req = (TLMethod_channels_editPhoto) request;
            editChatPhoto(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id), req.photo, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatPhoto) {
            TLMethod_messages_editChatPhoto req =
                    (TLMethod_messages_editChatPhoto) request;
            editChatPhoto(FlashBridge.uuidForLong(req.chat_id), req.photo, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_checkUsername) {
            TLMethod_channels_checkUsername req =
                    (TLMethod_channels_checkUsername) request;
            FlashExtraCheckUsername(req.username, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_updateUsername) {
            TLMethod_channels_updateUsername req =
                    (TLMethod_channels_updateUsername) request;
            String name = req.username == null ? ""
                    : req.username.trim().toLowerCase();
            try {
                JSONObject patch = new JSONObject().put("username",
                        name.isEmpty() ? JSONObject.NULL : name);
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        patch, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleSlowMode) {
            TLMethod_channels_toggleSlowMode req =
                    (TLMethod_channels_toggleSlowMode) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("slow_mode_seconds", req.seconds),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleJoinToSend) {
            TLMethod_channels_toggleJoinToSend req =
                    (TLMethod_channels_toggleJoinToSend) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("join_to_send", req.enabled), cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleJoinRequest) {
            TLMethod_channels_toggleJoinRequest req =
                    (TLMethod_channels_toggleJoinRequest) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("join_request", req.enabled), cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_messages_editChatDefaultBannedRights) {
            TLMethod_messages_editChatDefaultBannedRights req =
                    (TLMethod_messages_editChatDefaultBannedRights) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    editChat(chatId, patchJson("permissions",
                            FlashBridge.jsonFromBannedRights(req.banned_rights)),
                            cb, false));
            return true;
        }
        if (request instanceof TLMethod_channels_toggleSignatures) {
            TLMethod_channels_toggleSignatures req =
                    (TLMethod_channels_toggleSignatures) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("signatures",
                                req.signatures_enabled)
                                .put("signature_profiles",
                                        req.profiles_enabled),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_togglePreHistoryHidden) {
            TLMethod_channels_togglePreHistoryHidden req =
                    (TLMethod_channels_togglePreHistoryHidden) request;
            try {
                editChat(req.channel == null ? null
                        : FlashBridge.uuidForLong(req.channel.channel_id),
                        new JSONObject().put("history_hidden", req.enabled),
                        cb, false);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_setDiscussionGroup) {
            TLMethod_channels_setDiscussionGroup req =
                    (TLMethod_channels_setDiscussionGroup) request;
            String broadcastId = req.broadcast == null ? null
                    : FlashBridge.uuidForLong(req.broadcast.channel_id);
            String groupId = req.group == null ? null
                    : FlashBridge.uuidForLong(req.group.channel_id);
            try {
                JSONObject patch = new JSONObject().put(
                        "linked_discussion_chat_id",
                        groupId == null ? JSONObject.NULL : groupId);
                editChat(broadcastId, patch, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_channels_setStickers) {
            TLMethod_channels_setStickers req =
                    (TLMethod_channels_setStickers) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            stickerSetUuid(req.stickerset, packId -> {
                try {
                    JSONObject permissions = new JSONObject();
                    if (packId != null) permissions.put("sticker_pack_id", packId);
                    editChat(chatId, patchJson("permissions", permissions),
                            cb, true);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_toggleNoForwards) {
            // Disable Sharing (v55). Root cause of the broken sheet:
            // the old handler called editChat(chatId) for every peer,
            // but peerIds returns chatId=null for a user peer, so the
            // DM toggle always died with CHAT_ID_INVALID and no state
            // ever existed for UserFull/FLAG_SECURE/copy/forward/save.
            // Now one server RPC owns DM (Premium gate, SharingOffer
            // request/accept, my/peer attribution) and group/channel
            // (change_info admin right), returns the original service
            // message so MessagesController status + processUpdates
            // UserFull flipping work exactly as upstream.
            TLMethod_messages_toggleNoForwards req =
                    (TLMethod_messages_toggleNoForwards) request;
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId,
                                             TLGen_Peer peer) {
                    try {
                        JSONObject args = new JSONObject()
                                .put("p_chat", chatId)
                                .put("p_enabled", req.enabled);
                        String requestMsg = req.request_msg_id != 0
                                ? FlashBridge.uuidForInt(req.request_msg_id)
                                : null;
                        args.put("p_request_msg", requestMsg == null
                                ? JSONObject.NULL : requestMsg);
                        FlashBridge.client().rpc("flash_toggle_noforwards",
                                args,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject result = rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    if (result == null && rows.length() > 0) {
                                        try {
                                            result = new JSONObject(
                                                    rows.optString(0));
                                        } catch (Exception ignored) {}
                                    }
                                    if (result == null) {
                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                        return;
                                    }
                                    JSONObject chat = result.optJSONObject("chat");
                                    JSONObject msg = result.optJSONObject("message");
                                    FlashBridge.noteNoForwards(chat);
                                    TLGen_Updates_updates res =
                                            new TLGen_Updates_updates();
                                    if (chat != null) {
                                        res.chats.add(FlashBridge.toChat(chat, 0));
                                    }
                                    Runnable finish = () -> {
                                        FlashBridge.ok(cb, res);
                                        FlashBridge.loadDialogs(null);
                                    };
                                    if (msg == null) {
                                        // Group/channel toggle or a
                                        // rejected offer: no service
                                        // line in the original.
                                        finish.run();
                                        return;
                                    }
                                    FlashBridge.registerMessageRow(msg);
                                    TLRPC.Message message =
                                            FlashBridge.toMessage(msg, peer);
                                    res.date = message.date;
                                    String type = FlashBridge.chatTypeOf(chatId);
                                    if ("channel".equals(type)) {
                                        TLGen_Update_updateNewChannelMessage update =
                                                new TLGen_Update_updateNewChannelMessage();
                                        update.message = message;
                                        update.pts = message.id;
                                        update.pts_count = 1;
                                        res.updates.add(update);
                                    } else {
                                        TLGen_Update_updateNewMessage update =
                                                new TLGen_Update_updateNewMessage();
                                        update.message = message;
                                        update.pts = message.id;
                                        update.pts_count = 1;
                                        res.updates.add(update);
                                    }
                                    // Sender identity for the service
                                    // line / offer tile name.
                                    ArrayList<String> ids = new ArrayList<>();
                                    String sender = FlashBridge.cleanText(
                                            msg.optString("sender_id", null));
                                    if (sender != null) ids.add(sender);
                                    if (peer instanceof TLGen_Peer_peerUser) {
                                        String peerUuid = FlashBridge
                                                .uuidForLong(peer.user_id);
                                        if (peerUuid != null
                                                && !ids.contains(peerUuid)) {
                                            ids.add(peerUuid);
                                        }
                                    }
                                    if (ids.isEmpty()) {
                                        finish.run();
                                    } else {
                                        FlashBridge.loadProfiles(ids, users -> {
                                            res.users.addAll(users);
                                            finish.run();
                                        });
                                    }
                                }
                                @Override public void onError(int code, String msg) {
                                    settingsError(cb, code, msg);
                                }
                            });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_channels_toggleForum) {
            TLMethod_channels_toggleForum req =
                    (TLMethod_channels_toggleForum) request;
            String forumChatId = channelId(req.channel);
            try {
                // Type is chat-wide (server creates General on enable);
                // tabs/sidebar are MY view choice (v45), not everyone's.
                editChat(forumChatId, new JSONObject()
                        .put("type", req.enabled ? "forum" : "megagroup"),
                        (response, error) -> {
                            if (error != null) {
                                FlashBridge.err(cb, error.code, error.text);
                                return;
                            }
                            forumView(forumChatId, null, req.tabs,
                                    req.sidebar, cb);
                        }, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleViewForumAsMessages) {
            TLMethod_channels_toggleViewForumAsMessages req =
                    (TLMethod_channels_toggleViewForumAsMessages) request;
            // Per-account in the original; storing it on chats changed
            // every member's view when one member toggled it.
            forumView(channelId(req.channel), req.enabled, null, null, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_toggleParticipantsHidden) {
            TLMethod_channels_toggleParticipantsHidden req =
                    (TLMethod_channels_toggleParticipantsHidden) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("participants_hidden", req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleAntiSpam) {
            TLMethod_channels_toggleAntiSpam req =
                    (TLMethod_channels_toggleAntiSpam) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("antispam", req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_toggleAutotranslation) {
            TLMethod_channels_toggleAutotranslation req =
                    (TLMethod_channels_toggleAutotranslation) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("translations_disabled", !req.enabled), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_editLocation) {
            TLMethod_channels_editLocation req =
                    (TLMethod_channels_editLocation) request;
            try {
                JSONObject location = null;
                if (req.geo_point instanceof TLGen_InputGeoPoint_inputGeoPoint) {
                    TLGen_InputGeoPoint_inputGeoPoint point =
                            (TLGen_InputGeoPoint_inputGeoPoint) req.geo_point;
                    location = new JSONObject().put("lat", point.lat)
                            .put("long", point._long)
                            .put("address", req.address == null ? "" : req.address);
                }
                editChat(channelId(req.channel), new JSONObject().put("location",
                        location == null ? JSONObject.NULL : location), cb, true);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_setBoostsToUnblockRestrictions) {
            TLMethod_channels_setBoostsToUnblockRestrictions req =
                    (TLMethod_channels_setBoostsToUnblockRestrictions) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("boosts_unrestrict", req.boosts), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_convertToGigagroup) {
            TLMethod_channels_convertToGigagroup req =
                    (TLMethod_channels_convertToGigagroup) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("permissions", new JSONObject()
                                .put("gigagroup", true)), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_setEmojiStickers) {
            TLMethod_channels_setEmojiStickers req =
                    (TLMethod_channels_setEmojiStickers) request;
            String chatId = channelId(req.channel);
            stickerSetUuid(req.stickerset, packId -> {
                try {
                    JSONObject permissions = new JSONObject();
                    permissions.put("emoji_pack_id",
                            packId == null ? JSONObject.NULL : packId);
                    editChat(chatId, patchJson("permissions", permissions),
                            cb, true);
                } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_editChatAdmin) {
            TLMethod_messages_editChatAdmin req =
                    (TLMethod_messages_editChatAdmin) request;
            editAdmin(FlashBridge.uuidForLong(req.chat_id), req.user_id,
                    req.is_admin ? FlashBridge.adminRights(true)
                            : FlashBridge.adminRights(false), null, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatParticipantRank) {
            TLMethod_messages_editChatParticipantRank req =
                    (TLMethod_messages_editChatParticipantRank) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    FlashBridge.peerIds(req.participant,
                            (targetId, targetChat, targetPeer) ->
                                    memberSettings(chatId, targetId, null, null,
                                            null, req.rank, cb)));
            return true;
        }
        if (request instanceof TLMethod_channels_editCreator_layer222) {
            // Upstream still sends the deprecated layer-222
            // channels.editCreator (ChatRightsEditActivity /
            // SelectChatUserSheet); tlgen names it with the layer.
            TLMethod_channels_editCreator_layer222 req =
                    (TLMethod_channels_editCreator_layer222) request;
            transferOwnership(channelId(req.channel), req.user_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_editChatCreator) {
            // Current-layer successor of channels.editCreator:
            // same transfer, peer instead of channel.
            TLMethod_messages_editChatCreator req =
                    (TLMethod_messages_editChatCreator) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    transferOwnership(chatId, req.user_id, cb));
            return true;
        }
        if (request instanceof TLMethod_channels_toggleUsername) {
            TLMethod_channels_toggleUsername req =
                    (TLMethod_channels_toggleUsername) request;
            try {
                editChat(channelId(req.channel), new JSONObject().put("username",
                        req.active ? req.username : JSONObject.NULL), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_deactivateAllUsernames) {
            TLMethod_channels_deactivateAllUsernames req =
                    (TLMethod_channels_deactivateAllUsernames) request;
            try {
                editChat(channelId(req.channel), new JSONObject()
                        .put("username", JSONObject.NULL), cb, false);
            } catch (Exception e) { FlashBridge.err(cb, 500, "FLASH_ERROR"); }
            return true;
        }
        if (request instanceof TLMethod_channels_reorderUsernames) {
            // One username per chat on our server: the order is that
            // username; answer with the real chat, never a bare success.
            TLMethod_channels_reorderUsernames req =
                    (TLMethod_channels_reorderUsernames) request;
            chatUpdates(channelId(req.channel), cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getGroupsForDiscussion) {
            groupsForDiscussion(cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getAdminedPublicChannels) {
            TLMethod_channels_getAdminedPublicChannels req =
                    (TLMethod_channels_getAdminedPublicChannels) request;
            adminedPublicChannels(req.for_community_peer, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getChannels) {
            ArrayList<String> ids = new ArrayList<>();
            for (TLGen_InputChannel channel
                    : ((TLMethod_channels_getChannels) request).id) {
                String id = channelId(channel);
                if (id != null) ids.add(id);
            }
            FlashBridge.loadChats(ids, chats -> {
                TLGen_messages_Chats res = new TLGen_messages_Chats_chats();
                res.chats.addAll(chats);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLMethod_messages_getExportedChatInvites) {
            TLMethod_messages_getExportedChatInvites req =
                    (TLMethod_messages_getExportedChatInvites) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    exportedInvites(chatId, req.revoked, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_editExportedChatInvite) {
            TLMethod_messages_editExportedChatInvite req =
                    (TLMethod_messages_editExportedChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    editInvite(chatId, req, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_deleteExportedChatInvite) {
            TLMethod_messages_deleteExportedChatInvite req =
                    (TLMethod_messages_deleteExportedChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteInvite(chatId, req.link, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_getChatInviteImporters) {
            TLMethod_messages_getChatInviteImporters req =
                    (TLMethod_messages_getChatInviteImporters) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    inviteImporters(chatId, req.requested, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_hideChatJoinRequest) {
            TLMethod_messages_hideChatJoinRequest req =
                    (TLMethod_messages_hideChatJoinRequest) request;
            String userId = req.user_id instanceof TLGen_InputUser_inputUserSelf
                    ? FlashBridge.client().getUserId()
                    : FlashBridge.uuidForLong(req.user_id.user_id);
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    decideJoinRequest(chatId, userId, req.approved, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_hideAllChatJoinRequests) {
            TLMethod_messages_hideAllChatJoinRequests req =
                    (TLMethod_messages_hideAllChatJoinRequests) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    decideJoinRequest(chatId, null, req.approved, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_getForumTopics) {
            TLMethod_messages_getForumTopics req =
                    (TLMethod_messages_getForumTopics) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    forumTopics(chatId, null, req.q, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_getForumTopicsByID) {
            TLMethod_messages_getForumTopicsByID req =
                    (TLMethod_messages_getForumTopicsByID) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    forumTopics(chatId, req.topics, null, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_createForumTopic) {
            TLMethod_messages_createForumTopic req =
                    (TLMethod_messages_createForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    upsertTopic(chatId, null, req.title,
                            (req.flags & 1) != 0 ? req.icon_color : null,
                            (req.flags & 8) != 0
                                    ? String.valueOf(req.icon_emoji_id) : null,
                            null, null, null, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_editForumTopic) {
            TLMethod_messages_editForumTopic req =
                    (TLMethod_messages_editForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    topicUuid(chatId, req.topic_id, topicId ->
                            upsertTopic(chatId, topicId, req.title, null,
                                    (req.flags & 2) != 0
                                            ? String.valueOf(req.icon_emoji_id)
                                            : null,
                                    (req.flags & 4) != 0 ? req.closed : null,
                                    (req.flags & 8) != 0 ? req.hidden : null,
                                    null, cb)));
            return true;
        }
        if (request instanceof TLMethod_messages_updatePinnedForumTopic) {
            TLMethod_messages_updatePinnedForumTopic req =
                    (TLMethod_messages_updatePinnedForumTopic) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    topicUuid(chatId, req.topic_id, topicId ->
                            upsertTopic(chatId, topicId, null, null, null,
                                    null, null, req.pinned, cb)));
            return true;
        }
        if (request instanceof TLMethod_messages_reorderPinnedForumTopics) {
            TLMethod_messages_reorderPinnedForumTopics req =
                    (TLMethod_messages_reorderPinnedForumTopics) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    reorderTopics(chatId, req.order, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_deleteTopicHistory) {
            TLMethod_messages_deleteTopicHistory req =
                    (TLMethod_messages_deleteTopicHistory) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteTopicHistory(chatId, req.top_msg_id, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_deleteHistory) {
            TLMethod_messages_deleteHistory req =
                    (TLMethod_messages_deleteHistory) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    deleteHistory(chatId, req.revoke, cb));
            return true;
        }
        if (request instanceof TLMethod_channels_deleteHistory) {
            TLMethod_channels_deleteHistory req =
                    (TLMethod_channels_deleteHistory) request;
            deleteHistory(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.for_everyone, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_deleteChannel) {
            TLMethod_channels_deleteChannel req =
                    (TLMethod_channels_deleteChannel) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHANNEL_INVALID");
                return true;
            }
            FlashBridge.client().delete("chats", "id=eq." + chatId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLGen_Updates_updates());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
            return true;
        }
        if (request instanceof TLMethod_channels_getParticipant) {
            TLMethod_channels_getParticipant req =
                    (TLMethod_channels_getParticipant) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            FlashBridge.peerIds(req.participant, (authorId, c, peer) ->
                    getParticipant(chatId, authorId, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_deleteRevokedExportedChatInvites) {
            TLMethod_messages_deleteRevokedExportedChatInvites req =
                    (TLMethod_messages_deleteRevokedExportedChatInvites)
                            request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                String admin = req.admin_id instanceof TLGen_InputUser_inputUser
                        ? FlashBridge.uuidForLong(
                                ((TLGen_InputUser_inputUser) req.admin_id).user_id)
                        : null;
                try {
                    JSONObject body = new JSONObject().put("p_chat", chatId);
                    body.put("p_admin", admin == null
                            ? JSONObject.NULL : admin);
                    FlashBridge.client().rpc(
                            "flash_invites_delete_revoked", body,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray r) {
                                    FlashBridge.ok(cb,
                                            new TLEnumObject<>(TLGen_Bool.boolTrue));
                                }
                                @Override public void onError(int c, String m) {
                                    settingsError(cb, m);
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_exportChatInvite) {
            TLMethod_messages_exportChatInvite req =
                    (TLMethod_messages_exportChatInvite) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) ->
                    exportInvite(chatId, req, cb));
            return true;
        }
        if (request instanceof TLMethod_messages_importChatInvite) {
            importInvite(((TLMethod_messages_importChatInvite) request).hash, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_checkChatInvite) {
            checkInvite(((TLMethod_messages_checkChatInvite) request).hash, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_toggleDialogPin) {
            TLMethod_messages_toggleDialogPin req =
                    (TLMethod_messages_toggleDialogPin) request;
            toggleDialogPin(req.peer, req.pinned, cb);
            return true;
        }
        // ---- full-audit 2026-12-30: previously silent-406 original
        // requests (archive, saved pins/history, reactions writer,
        // history TTL, peer translations, delete basic group,
        // admin log, message stats, spam/participant-history).
        if (request instanceof TLMethod_folders_editPeerFolders) {
            editPeerFolders((TLMethod_folders_editPeerFolders) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_toggleSavedDialogPin) {
            TLMethod_messages_toggleSavedDialogPin req =
                    (TLMethod_messages_toggleSavedDialogPin) request;
            toggleSavedDialogPin(req.peer, req.pinned, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_reorderPinnedSavedDialogs) {
            reorderPinnedSavedDialogs(
                    (TLMethod_messages_reorderPinnedSavedDialogs) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_deleteSavedHistory) {
            TLMethod_messages_deleteSavedHistory req =
                    (TLMethod_messages_deleteSavedHistory) request;
            deleteSavedHistory(req.peer, req.max_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_readSavedHistory) {
            TLMethod_messages_readSavedHistory req =
                    (TLMethod_messages_readSavedHistory) request;
            readSavedHistory(req.peer, req.max_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_setChatAvailableReactions) {
            setChatAvailableReactions(
                    (TLMethod_messages_setChatAvailableReactions) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_setHistoryTTL) {
            TLMethod_messages_setHistoryTTL req =
                    (TLMethod_messages_setHistoryTTL) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                try {
                    editChat(chatId, new JSONObject()
                            .put("ttl_period", Math.max(0, req.period)),
                            cb, true);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_togglePeerTranslations) {
            TLMethod_messages_togglePeerTranslations req =
                    (TLMethod_messages_togglePeerTranslations) request;
            FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
                try {
                    editChat(chatId, new JSONObject()
                            .put("translations_disabled", req.disabled),
                            cb, true);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_deleteChat) {
            String chatId = FlashBridge.uuidForLong(
                    ((TLMethod_messages_deleteChat) request).chat_id);
            if (chatId == null) {
                FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
                return true;
            }
            // Owner-only server policy (chats_delete_owner); a
            // non-owner delete now really fails instead of the old
            // zero-row fake success.
            FlashBridge.client().delete("chats", "id=eq." + chatId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() == 0) {
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                                return;
                            }
                            FlashBridge.ok(cb, new TLGen_Updates_updates());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
            return true;
        }
        if (request instanceof TLMethod_channels_getAdminLog) {
            getAdminLog((TLMethod_channels_getAdminLog) request, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_reportSpam) {
            TLMethod_channels_reportSpam req =
                    (TLMethod_channels_reportSpam) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            FlashBridge.peerIds(req.participant, (authorId, c, peer) -> {
                try {
                    JSONObject row = new JSONObject()
                            .put("reporter_id",
                                    FlashBridge.client().getUserId())
                            .put("target_chat_id", chatId)
                            .put("target_user_id", authorId)
                            .put("target_type", "chat")
                            .put("category", "spam")
                            .put("status", "open");
                    FlashBridge.client().insert("reports", row,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_channels_deleteParticipantHistory) {
            TLMethod_channels_deleteParticipantHistory req =
                    (TLMethod_channels_deleteParticipantHistory) request;
            String chatId = req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id);
            FlashBridge.peerIds(req.participant, (authorId, c, peer) -> {
                if (chatId == null || authorId == null) {
                    FlashBridge.err(cb, 400, "USER_ID_INVALID");
                    return;
                }
                // Admin delete of one participant's messages: the
                // message update guard allows chat admins to set
                // deleted_at only, exactly the original effect.
                try {
                    JSONObject patch = new JSONObject().put("deleted_at",
                            new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                                    java.util.Locale.US)
                                    .format(new java.util.Date()));
                    FlashBridge.client().update("messages",
                            "chat_id=eq." + chatId + "&sender_id=eq."
                                    + authorId + "&deleted_at=is.null",
                            patch,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb,
                                    new TLGen_messages_AffectedHistory());
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403,
                                    "CHAT_ADMIN_REQUIRED");
                        }
                    });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_stats_getMessageStats) {
            TLMethod_stats_getMessageStats req =
                    (TLMethod_stats_getMessageStats) request;
            messageStats(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.msg_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_markDialogUnread) {
            TLMethod_messages_markDialogUnread req =
                    (TLMethod_messages_markDialogUnread) request;
            markDialogUnread(req.peer, req.unread, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getDialogUnreadMarks) {
            // Real marks from chat_members.is_unread_marked (the old
            // empty vector made a mark set on another device vanish
            // here until a full dialogs reload happened to land).
            dialogUnreadMarks(cb);
            return true;
        }
        // folders.deleteFolder no longer exists in the scheme
        // (13.5.0): the original delete path is
        // messages.updateDialogFilter with filter=null, wired
        // below (FilterCreateActivity/DialogsActivity).
        if (request instanceof TLMethod_messages_getChats) {
            ArrayList<String> ids = new ArrayList<>();
            for (Long id : ((TLMethod_messages_getChats) request).id) {
                String uuid = id == null ? null
                        : FlashBridge.uuidForLong(id);
                if (uuid != null && !ids.contains(uuid)) ids.add(uuid);
            }
            FlashBridge.loadChats(ids, chats -> {
                TLGen_messages_Chats res =
                        new TLGen_messages_Chats_chats();
                res.chats.addAll(chats);
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLMethod_messages_getSearchCounters) {
            searchCounters((TLMethod_messages_getSearchCounters) request, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getMessageAuthor) {
            TLMethod_channels_getMessageAuthor req =
                    (TLMethod_channels_getMessageAuthor) request;
            messageAuthor(req.channel == null ? null
                    : FlashBridge.uuidForLong(req.channel.channel_id),
                    req.id, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_resetSaved) {
            // Delete all synced contacts (original Privacy setting).
            String me = FlashBridge.client().getUserId();
            if (me == null) {
                FlashBridge.err(cb, 401, "AUTH_REQUIRED");
                return true;
            }
            FlashBridge.client().delete("contacts", "owner_id=eq." + me,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TLMethod_users_getSavedMusicByID) {
            savedMusicById((TLMethod_users_getSavedMusicByID) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getDialogFilters) {
            getDialogFilters(cb);
            return true;
        }
        if (request instanceof TLMethod_messages_updateDialogFilter) {
            updateDialogFilter((TLMethod_messages_updateDialogFilter) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_updateDialogFiltersOrder) {
            updateDialogFiltersOrder(
                    (TLMethod_messages_updateDialogFiltersOrder) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getSuggestedDialogFilters) {
            // No suggested folders on our server: truthful empty
            // vector in the original shape (was silent 406, which
            // left the original create-folder screen loading).
            org.telegram.tgnet.Vector<TLGen_DialogFilterSuggested> empty =
                    new org.telegram.tgnet.Vector<>(
                            TLGen_DialogFilterSuggested::TLdeserialize);
            FlashBridge.ok(cb, empty);
            return true;
        }
        if (request instanceof TLMethod_messages_toggleDialogFilterTags) {
            boolean enabled = ((TLMethod_messages_toggleDialogFilterTags)
                    request).enabled;
            FlashExtra.getSettings("settings", settings -> {
                try { settings.put("folder_tags", enabled); }
                catch (Exception ignored) {}
                FlashExtra.saveSettings("settings", settings, () -> {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    FlashBridge.pushDialogFiltersUpdate();
                }, cb);
            });
            return true;
        }
        if (request instanceof TLMethod_messages_getPinnedDialogs) {
            FlashBridge.loadDialogs((response, error) -> {
                FlashBridge.ok(cb, peerDialogsFrom(response, null, true));
            });
            return true;
        }
        if (request instanceof TLMethod_messages_reorderPinnedDialogs) {
            // Persist the order server-side (chat_members.pinned_order
            // via flash_reorder_pinned); the old bare boolTrue ack
            // lost the user's pinned order on every reload/device.
            reorderPinnedDialogs(
                    (TLMethod_messages_reorderPinnedDialogs) request, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_saveDraft) {
            TLMethod_messages_saveDraft req = (TLMethod_messages_saveDraft) request;
            // Rich draft: req.message is "" and the body is
            // rich_message; saving "" cleared the server draft.
            // Flat text syncs (local draft keeps the rich body).
            String draftText = req.rich_message != null
                    ? FlashBridge.richFlatText(req.rich_message)
                    : req.message;
            saveDraft(req.peer, draftText, req.reply_to, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getAllDrafts) {
            FlashBridge.ok(cb, new TLGen_Updates_updates());
            return true;
        }
        if (request instanceof TLMethod_messages_forwardMessages) {
            forwardMessages((TLMethod_messages_forwardMessages) request, cb);
            return true;
        }
        if (FlashBusiness.handleQuickReplySend(request, cb)) {
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req = (TLRPC.TL_messages_sendMedia) request;
            sendMedia(req.peer, req.media, req.message, req.reply_to, req.entities,
                    req.silent, req.schedule_date, null, req.random_id,
                    req.effect, req.invert_media, req.flashBeforeAfterPath, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_sendMultiMedia) {
            TLMethod_messages_sendMultiMedia req =
                    (TLMethod_messages_sendMultiMedia) request;
            // grouped_id must be numeric: toMessage parses it as the TL
            // long; a UUID string ungrouped the album everywhere else.
            String grouped = String.valueOf(
                    UUID.randomUUID().getMostSignificantBits()
                            & Long.MAX_VALUE);
            if (req.multi_media == null || req.multi_media.isEmpty()) {
                FlashBridge.err(cb, 400, "MEDIA_EMPTY");
                return true;
            }
            final int[] remaining = {req.multi_media.size()};
            final TLRPC.TL_error[] firstError = {null};
            // Aggregate every item's updates: returning only the last
            // left the other album bubbles pending forever (no
            // updateMessageID mapping for their random_ids).
            final TLGen_Updates_updates combined = new TLGen_Updates_updates();
            // Upload every item first (parallel), then SEND in the
            // original album order. Previously each item sent as
            // soon as its own upload finished, so server seq order
            // was upload-speed order: album items (and the caption
            // item) arrived scrambled on every account. The per-chat
            // send FIFO preserves call order once sends start.
            final int albumSize = req.multi_media.size();
            final JSONObject[] albumMedia = new JSONObject[albumSize];
            final String[] albumKind = new String[albumSize];
            final String[] albumChat = new String[1];
            final TLGen_Peer[] albumPeer = new TLGen_Peer[1];
            final int[] uploadsLeft = {albumSize};
            final boolean[] albumPeerError = {false};
            Runnable sendAlbumInOrder = () -> {
                for (int i = 0; i < albumSize; i++) {
                    TLGen_InputSingleMedia single =
                            req.multi_media.get(i);
                    if (albumMedia[i] == null) {
                        // Upload/peer failure for this item: surface
                        // it through the same aggregate accounting
                        // as a send failure (retry re-uploads and
                        // per-item random_id dedups sent rows).
                        if (firstError[0] == null) {
                            firstError[0] = new TLRPC.TL_error();
                            firstError[0].code = 400;
                            firstError[0].text = albumPeerError[0]
                                    ? "PEER_ID_INVALID"
                                    : "MEDIA_INVALID";
                        }
                        if (--remaining[0] == 0) {
                            FlashBridge.err(cb, firstError[0].code,
                                    firstError[0].text);
                        }
                        continue;
                    }
                    if (req.invert_media) {
                        try {
                            albumMedia[i].put("invert_media", true);
                        } catch (Exception ignored) {}
                    }
                    FlashBridge.sendToChat(albumChat[0], albumPeer[0],
                            single.message, albumKind[i], albumMedia[i],
                            req.reply_to, single.entities, req.silent,
                            req.schedule_date, grouped, single.random_id,
                            req.effect,
                            (response, error) -> {
                            if (error != null && firstError[0] == null) {
                                // A failed album item must surface as
                                // send error, not a fake combined success
                                // that clears every pending bubble.
                                firstError[0] = error;
                            }
                            if (response instanceof TLGen_Updates_updates) {
                                TLGen_Updates_updates part =
                                        (TLGen_Updates_updates) response;
                                synchronized (combined) {
                                    combined.updates.addAll(part.updates);
                                    combined.users.addAll(part.users);
                                    combined.chats.addAll(part.chats);
                                    combined.date = Math.max(combined.date,
                                            part.date);
                                }
                            }
                                if (--remaining[0] == 0) {
                                    // Any failed item fails the album
                                    // send: ok() without its
                                    // updateMessageID left that bubble
                                    // pending forever. Retry is safe:
                                    // per-item random_id dedups rows.
                                    if (firstError[0] != null) {
                                        FlashBridge.err(cb,
                                                firstError[0].code,
                                                firstError[0].text);
                                    } else {
                                        FlashBridge.ok(cb, combined);
                                    }
                                }
                            });
                }
            };
            for (int i = 0; i < albumSize; i++) {
                final int index = i;
                TLGen_InputSingleMedia single = req.multi_media.get(i);
                uploadAlbumItem(req.peer, single.media,
                        (chatId, peerTl, mediaJson, kind, peerError) -> {
                            albumMedia[index] = mediaJson;
                            albumKind[index] = kind;
                            if (chatId != null) albumChat[0] = chatId;
                            if (peerTl != null) albumPeer[0] = peerTl;
                            if (peerError) albumPeerError[0] = true;
                            if (--uploadsLeft[0] == 0) {
                                sendAlbumInOrder.run();
                            }
                        });
            }
            return true;
        }
        if (request instanceof TLMethod_messages_uploadMedia) {
            TLMethod_messages_uploadMedia req = (TLMethod_messages_uploadMedia) request;
            // Storage RLS: media/<chat_id>/<uid>/<file>. The old prefix
            // was just <uid>, so every uploadMedia (sticker maker,
            // rich media, pre-upload) was denied like chat media.
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId, TLGen_Peer peerTl) {
                    FlashBridge.uploadInputMedia(req.media, "media",
                            chatId + "/" + FlashBridge.client().getUserId(),
                            (media, kind) -> {
                                TLRPC.MessageMedia result = media == null
                                        ? null
                                        : FlashBridge.uploadedMedia(media, kind);
                                if (result == null) {
                                    FlashBridge.err(cb, 400, "MEDIA_INVALID");
                                } else {
                                    FlashBridge.ok(cb, result);
                                }
                            });
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
                @Override public void onError(int code, String msg) {
                    FlashBridge.errResolve(cb, code, msg);
                }
            });
            return true;
        }
        if (request instanceof TLMethod_messages_search) {
            TLMethod_messages_search req = (TLMethod_messages_search) request;
            // Original paging (MediaDataController.loadMedia):
            // limit is positive; newer media = offset_id=min_id
            // with add_offset=-count, older = offset_id=max_id.
            // The old handler invented a signed-limit direction and
            // ignored add_offset/max_id/min_id/saved_reaction, so
            // PhotoViewer could not flip in channels/chats and a
            // Saved Messages tag with count 1 searched empty.
            ArrayList<String> savedReactions = new ArrayList<>();
            if (req.saved_reaction != null) {
                for (TLRPC.Reaction reaction : req.saved_reaction) {
                    String key = FlashBridge.storedKeyOf(reaction);
                    if (key != null && !key.isEmpty()) {
                        savedReactions.add(key);
                    }
                }
            }
            // saved_peer_id scopes search to one saved dialog;
            // it was dropped here, so tag/text search inside a
            // saved dialog leaked every Saved Messages result.
            searchMessages(req.peer, req.q, Math.abs(req.limit),
                    req.top_msg_id, req.filter, req.offset_id,
                    req.add_offset, req.max_id, req.min_id,
                    savedReactions, req.from_id, req.min_date,
                    req.max_date, (req.flags & 4) != 0
                            ? req.saved_peer_id : null, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_searchGlobal) {
            TLMethod_messages_searchGlobal req =
                    (TLMethod_messages_searchGlobal) request;
            searchMessages(null, req.q, Math.abs(req.limit), 0,
                    req.filter, req.offset_id, 0, 0, 0,
                    new ArrayList<>(), null, req.min_date,
                    req.max_date, null, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getMessages) {
            TLMethod_messages_getMessages req = (TLMethod_messages_getMessages) request;
            getMessages(inputMessageIds(req.id), cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getMessages) {
            TLMethod_channels_getMessages req = (TLMethod_channels_getMessages) request;
            getMessages(inputMessageIds(req.id), cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getReplies) {
            TLMethod_messages_getReplies req =
                    (TLMethod_messages_getReplies) request;
            getReplies(req, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_getContacts) {
            getContacts(cb);
            return true;
        }
        if (request instanceof TLMethod_users_getSavedMusic) {
            // Was unhandled -> FLASH_UNSUPPORTED: the Music tab's
            // profile section and profile music never loaded.
            getSavedMusic((TLMethod_users_getSavedMusic) request, cb);
            return true;
        }
        if (request instanceof TLMethod_account_saveMusic) {
            saveMusic((TLMethod_account_saveMusic) request, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_addContact) {
            TLMethod_contacts_addContact req = (TLMethod_contacts_addContact) request;
            addContact(req.id, req.first_name, req.last_name, req.phone,
                    req.add_phone_privacy_exception, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_deleteContacts) {
            TLMethod_contacts_deleteContacts req =
                    (TLMethod_contacts_deleteContacts) request;
            deleteContacts(req.id, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_block) {
            TLMethod_contacts_block req = (TLMethod_contacts_block) request;
            setBlock(req.id, true, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_unblock) {
            TLMethod_contacts_unblock req = (TLMethod_contacts_unblock) request;
            setBlock(req.id, false, cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_getBlocked) {
            getBlocked(cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_getStatuses) {
            contactStatuses(cb);
            return true;
        }
        if (request instanceof TLMethod_contacts_importContacts) {
            TLMethod_contacts_importContacts req =
                    (TLMethod_contacts_importContacts) request;
            importContacts(req.contacts, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_updatePaidMessagesPrice) {
            // Channel Direct Messages save (PostSuggestionsEditActivity).
            // Was unhandled -> FLASH_UNSUPPORTED -> generic
            // "An error occurred." banner over a correct-looking screen,
            // and nothing persisted.
            TLMethod_channels_updatePaidMessagesPrice req =
                    (TLMethod_channels_updatePaidMessagesPrice) request;
            setDirectMessages(channelId(req.channel),
                    req.broadcast_messages_allowed,
                    req.send_paid_messages_stars, cb);
            return true;
        }
        if (request instanceof TLMethod_stats_getBroadcastStats
                || request instanceof TLMethod_stats_getMegagroupStats) {
            boolean broadcast = request
                    instanceof TLMethod_stats_getBroadcastStats;
            TLGen_InputChannel channel = broadcast
                    ? ((TLMethod_stats_getBroadcastStats) request).channel
                    : ((TLMethod_stats_getMegagroupStats) request).channel;
            chatStats(channelId(channel), broadcast, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_getChannelRecommendations) {
            TLMethod_channels_getChannelRecommendations req =
                    (TLMethod_channels_getChannelRecommendations) request;
            channelRecommendations(req.channel == null ? null
                    : channelId(req.channel), cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getRecentReactions) {
            TLGen_messages_Reactions_reactions res = new TLGen_messages_Reactions_reactions();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_setDefaultReaction) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return true;
        }
        if (request instanceof TLMethod_messages_getAllStickers
                || request instanceof TLMethod_messages_getEmojiStickers) {
            allStickers(request instanceof TLMethod_messages_getEmojiStickers, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getStickerSet) {
            TLMethod_messages_getStickerSet req =
                    (TLMethod_messages_getStickerSet) request;
            getStickerSet(req.stickerset, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_installStickerSet) {
            TLMethod_messages_installStickerSet req =
                    (TLMethod_messages_installStickerSet) request;
            installStickerSet(req.stickerset, true, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_uninstallStickerSet) {
            TLMethod_messages_uninstallStickerSet req =
                    (TLMethod_messages_uninstallStickerSet) request;
            installStickerSet(req.stickerset, false, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getFeaturedStickers
                || request instanceof TLMethod_messages_getFeaturedEmojiStickers) {
            TLGen_messages_FeaturedStickers_featuredStickers res =
                    new TLGen_messages_FeaturedStickers_featuredStickers();
            res.hash = 1;
            res.count = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_getRecentStickers) {
            TLGen_messages_RecentStickers_recentStickers res =
                    new TLGen_messages_RecentStickers_recentStickers();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_getFavedStickers) {
            TLGen_messages_FavedStickers_favedStickers res =
                    new TLGen_messages_FavedStickers_favedStickers();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_getArchivedStickers) {
            TLGen_messages_ArchivedStickers res =
                    new TLGen_messages_ArchivedStickers();
            res.count = 0;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_searchStickers) {
            TLGen_messages_FoundStickerSets_foundStickerSets res =
                    new TLGen_messages_FoundStickerSets_foundStickerSets();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_stickers_createStickerSet) {
            createStickerSet((TLMethod_stickers_createStickerSet) request, cb);
            return true;
        }
        if (request instanceof TLMethod_stickers_addStickerToSet) {
            TLMethod_stickers_addStickerToSet req =
                    (TLMethod_stickers_addStickerToSet) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                    return;
                }
                FlashBridge.client().select("sticker_items",
                        "pack_id=eq." + packId
                                + "&select=sort_order"
                                + "&order=sort_order.desc&limit=1",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                int next = rows.length() > 0
                                        ? rows.optJSONObject(0)
                                                .optInt("sort_order", -1) + 1
                                        : 0;
                                insertStickerItem(packId, req.sticker,
                                        false, next,
                                        () -> getStickerSet(
                                                req.stickerset, cb));
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            });
            return true;
        }
        if (request instanceof TLMethod_stickers_removeStickerFromSet) {
            TLMethod_stickers_removeStickerFromSet req =
                    (TLMethod_stickers_removeStickerFromSet) request;
            deleteStickerItem(req.sticker, cb);
            return true;
        }
        if (request instanceof TLMethod_stickers_changeStickerPosition) {
            TLMethod_stickers_changeStickerPosition req =
                    (TLMethod_stickers_changeStickerPosition) request;
            moveStickerItem(req.sticker, req.position, cb);
            return true;
        }
        if (request instanceof TLMethod_stickers_setStickerSetThumb) {
            TLMethod_stickers_setStickerSetThumb req =
                    (TLMethod_stickers_setStickerSetThumb) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                    return;
                }
                String[] ref = req.thumb == null ? null
                        : FlashFiles.parseReference(req.thumb.file_reference);
                try {
                    JSONObject patch = new JSONObject().put("cover_url",
                            ref == null ? JSONObject.NULL : ref[1]);
                    FlashBridge.client().update("sticker_packs",
                            "id=eq." + packId, patch,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    invalidateStickerCache();
                                    getStickerSet(req.stickerset, cb);
                                }
                                @Override public void onError(int c, String m) {
                                    FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_stickers_deleteStickerSet) {
            TLMethod_stickers_deleteStickerSet req =
                    (TLMethod_stickers_deleteStickerSet) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null) {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    return;
                }
                FlashBridge.client().delete("sticker_packs",
                        "id=eq." + packId,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                invalidateStickerCache();
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                            }
                        });
            });
            return true;
        }
        if (request instanceof TLMethod_stickers_renameStickerSet) {
            // Original pack-editor rename (was FLASH_UNSUPPORTED:
            // the title silently stayed). Owner-only via RLS; a
            // 0-row update is an honest error, never fake success.
            TLMethod_stickers_renameStickerSet req =
                    (TLMethod_stickers_renameStickerSet) request;
            stickerSetUuid(req.stickerset, packId -> {
                if (packId == null || req.title == null
                        || req.title.trim().isEmpty()
                        || req.title.trim().length() > 64) {
                    FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                    return;
                }
                try {
                    FlashBridge.client().update("sticker_packs",
                            "id=eq." + packId,
                            new JSONObject().put("title",
                                    req.title.trim()),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    if (rows.length() == 0) {
                                        FlashBridge.err(cb, 403,
                                                "STICKERSET_INVALID");
                                        return;
                                    }
                                    invalidateStickerCache();
                                    getStickerSet(req.stickerset, cb);
                                }
                                @Override public void onError(int c, String m) {
                                    FlashBridge.err(cb, 403,
                                            "STICKERSET_INVALID");
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLMethod_stickers_changeSticker) {
            // Edit emoji / keywords / mask coordinates of one item.
            TLMethod_stickers_changeSticker req =
                    (TLMethod_stickers_changeSticker) request;
            String itemUuid = req.sticker == null ? null
                    : FlashBridge.uuidForLong(req.sticker.id);
            if (itemUuid == null) {
                FlashBridge.err(cb, 400, "STICKER_INVALID");
                return true;
            }
            try {
                JSONObject patch = new JSONObject();
                if (req.emoji != null) patch.put("emoji", req.emoji);
                if (req.keywords != null) {
                    patch.put("keywords", req.keywords);
                }
                if (req.mask_coords != null) {
                    patch.put("mask_coords", new JSONObject()
                            .put("n", req.mask_coords.n)
                            .put("x", req.mask_coords.x)
                            .put("y", req.mask_coords.y)
                            .put("zoom", req.mask_coords.zoom));
                }
                FlashBridge.client().update("sticker_items",
                        "id=eq." + itemUuid, patch,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 403,
                                            "STICKER_INVALID");
                                    return;
                                }
                                invalidateStickerCache();
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 403, "STICKER_INVALID");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_stickers_replaceSticker) {
            // Replace one item's file, keeping emoji/order/pack.
            TLMethod_stickers_replaceSticker req =
                    (TLMethod_stickers_replaceSticker) request;
            String itemUuid = req.sticker == null ? null
                    : FlashBridge.uuidForLong(req.sticker.id);
            String[] ref = req.new_sticker == null
                    || req.new_sticker.document == null ? null
                    : FlashFiles.parseReference(
                            req.new_sticker.document.file_reference);
            if (itemUuid == null || ref == null) {
                FlashBridge.err(cb, 400, "STICKER_INVALID");
                return true;
            }
            try {
                JSONObject patch = new JSONObject()
                        .put("bucket", ref[0]).put("path", ref[1])
                        .put("mime_type", ref[2])
                        .put("size_bytes", parseLongSafe(ref[3]))
                        .put("width", parseIntSafe(ref[4], 512))
                        .put("height", parseIntSafe(ref[5], 512))
                        .put("is_animated", ref[2].contains("tgsticker"))
                        .put("is_video", ref[2].startsWith("video/"));
                if (req.new_sticker.emoji != null
                        && !req.new_sticker.emoji.isEmpty()) {
                    patch.put("emoji", req.new_sticker.emoji);
                }
                FlashBridge.client().update("sticker_items",
                        "id=eq." + itemUuid, patch,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 403,
                                            "STICKER_INVALID");
                                    return;
                                }
                                invalidateStickerCache();
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 403, "STICKER_INVALID");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_stickers_checkShortName) {
            TLMethod_stickers_checkShortName req =
                    (TLMethod_stickers_checkShortName) request;
            String name = req.short_name == null ? ""
                    : req.short_name.trim();
            if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,63}")
                    || name.contains("__")) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolFalse));
                return true;
            }
            FlashBridge.client().select("sticker_packs",
                    "or=(short_name.ilike." + FlashExtra.encode(name)
                            + ",slug.eq."
                            + FlashExtra.encode(name.toLowerCase())
                            + ")&select=id&limit=1",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, rows.length() == 0
                                    ? new TLEnumObject<>(TLGen_Bool.boolTrue)
                                    : new TLEnumObject<>(TLGen_Bool.boolFalse));
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TLMethod_stickers_suggestShortName) {
            TLMethod_stickers_suggestShortName req =
                    (TLMethod_stickers_suggestShortName) request;
            String base = req.title == null ? "MyStickers"
                    : req.title.replaceAll("[^A-Za-z0-9_]", "");
            if (base.isEmpty() || Character.isDigit(base.charAt(0))) {
                base = "My" + base;
            }
            TLGen_stickers_SuggestedShortName res =
                    new TLGen_stickers_SuggestedShortName();
            res.short_name = base.length() > 64
                    ? base.substring(0, 64) : base;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_getCustomEmojiDocuments) {
            TLMethod_messages_getCustomEmojiDocuments req =
                    (TLMethod_messages_getCustomEmojiDocuments) request;
            customEmojiDocuments(req.document_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getEmojiKeywords
                || request instanceof TLMethod_messages_getEmojiKeywordsDifference) {
            // Empty keywords (lang_code="") made emoji search blank
            // everywhere and poisoned the keyword cache version.
            String lang = request
                    instanceof TLMethod_messages_getEmojiKeywords
                    ? ((TLMethod_messages_getEmojiKeywords) request).lang_code
                    : ((TLMethod_messages_getEmojiKeywordsDifference)
                            request).lang_code;
            FlashBridge.ok(cb, emojiKeywords(lang));
            return true;
        }
        if (request instanceof TLMethod_messages_getEmojiGroups
                || request instanceof TLMethod_messages_getEmojiStatusGroups
                || request instanceof TLMethod_messages_getEmojiProfilePhotoGroups) {
            // Categories are local (EmojiData.dataColored) in this
            // client; answer a stable non-empty hash so the picker
            // does not treat groups as permanently loading/empty.
            TLGen_messages_EmojiGroups_emojiGroups res = new TLGen_messages_EmojiGroups_emojiGroups();
            res.hash = 47;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_account_getDefaultEmojiStatuses
                || request instanceof TLMethod_account_getDefaultProfilePhotoEmojis
                || request instanceof TLMethod_account_getDefaultGroupPhotoEmojis) {
            // Standard set as default statuses/profile/group emoji:
            // empty list left those original pickers with only Flash
            // custom packs (or blank).
            TLGen_account_EmojiStatuses_emojiStatuses statuses =
                    new TLGen_account_EmojiStatuses_emojiStatuses();
            statuses.hash = 47;
            String[] standard = standardReactions();
            for (int i = 0; i < standard.length; i++) {
                TLRPC.TL_emojiStatus status = new TLRPC.TL_emojiStatus();
                status.document_id = 0x464C0000L + i + 1;
                statuses.statuses.add(status);
            }
            FlashBridge.ok(cb, statuses);
            return true;
        }
        if (request instanceof TLMethod_messages_getDefaultHistoryTTL) {
            // Auto-Delete default (Privacy & Security original
            // screen): was a stub that always answered Off, so the
            // chosen period vanished on reopen and no new chat ever
            // inherited it. The server stores one default per
            // account and applies it to every new chat the user
            // starts; admin config can disable the feature, which
            // reads back as Off here.
            FlashBridge.client().rpc("flash_get_default_ttl",
                    new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject result = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            TLGen_DefaultHistoryTTL res =
                                    new TLGen_DefaultHistoryTTL();
                            res.period = result == null ? 0
                                    : Math.max(0,
                                            result.optInt("period", 0));
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TLMethod_messages_setDefaultHistoryTTL) {
            TLMethod_messages_setDefaultHistoryTTL req =
                    (TLMethod_messages_setDefaultHistoryTTL) request;
            try {
                FlashBridge.client().rpc("flash_set_default_ttl",
                        new JSONObject().put("p_period",
                                Math.max(0, req.period)),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb,
                                        new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int c, String m) {
                                String msg = m == null ? "" : m;
                                if (msg.contains("AUTO_DELETE_DISABLED")) {
                                    FlashBridge.err(cb, 403,
                                            "AUTO_DELETE_DISABLED");
                                } else if (msg.contains(
                                        "AUTO_DELETE_PERIOD")) {
                                    FlashBridge.err(cb, 400,
                                            "AUTO_DELETE_PERIOD_NOT_ALLOWED");
                                } else {
                                    FlashBridge.err(cb, 500,
                                            "FLASH_ERROR");
                                }
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return true;
        }
        if (request instanceof TLMethod_messages_getAvailableEffects) {
            // No effect catalog on our server yet: answer the original
            // empty shape (effects button stays hidden) instead of
            // FLASH_ERROR, which surfaced as "An error occurred." when
            // the emoji/effects panel opened in a group/channel.
            TLGen_messages_AvailableEffects_availableEffects res =
                    new TLGen_messages_AvailableEffects_availableEffects();
            res.hash = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLMethod_messages_getMessagesViews) {
            TLMethod_messages_getMessagesViews req =
                    (TLMethod_messages_getMessagesViews) request;
            messagesViews(req.id, req.increment, cb);
            return true;
        }
        if (request instanceof TLMethod_channels_readHistory) {
            TLMethod_channels_readHistory req =
                    (TLMethod_channels_readHistory) request;
            // Channel read receipts use channels.readHistory, not
            // messages.readHistory: unhandled, opening a channel left
            // its unread badge stale and errored in the background.
            TLGen_InputPeer_inputPeerChannel peer = new TLGen_InputPeer_inputPeerChannel();
            peer.channel_id = req.channel == null ? 0
                    : req.channel.channel_id;
            peer.access_hash = peer.channel_id;
            FlashBridge.readHistory(peer, req.max_id,
                    (response, error) -> FlashBridge.ok(cb,
                            new TLEnumObject<>(TLGen_Bool.boolTrue)));
            return true;
        }
        if (request instanceof TLMethod_messages_getDiscussionMessage) {
            TLMethod_messages_getDiscussionMessage req =
                    (TLMethod_messages_getDiscussionMessage) request;
            discussionMessage(req.peer, req.msg_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getPeerDialogs) {
            TLMethod_messages_getPeerDialogs req =
                    (TLMethod_messages_getPeerDialogs) request;
            FlashBridge.loadDialogs((response, error) -> {
                FlashBridge.ok(cb, peerDialogsFrom(response, req.peers, false));
            });
            return true;
        }
        if (request instanceof TLMethod_messages_getPeerSettings) {
            peerSettings(((TLMethod_messages_getPeerSettings) request).peer, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_readDiscussion) {
            TLMethod_messages_readDiscussion req =
                    (TLMethod_messages_readDiscussion) request;
            readDiscussion(req.peer, req.msg_id, req.read_max_id, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_readMentions) {
            TLMethod_messages_readMentions req =
                    (TLMethod_messages_readMentions) request;
            topicClear(req.peer, req.top_msg_id, "mentions", cb);
            return true;
        }
        if (request instanceof TLMethod_messages_readReactions) {
            TLMethod_messages_readReactions req =
                    (TLMethod_messages_readReactions) request;
            topicClear(req.peer, req.top_msg_id, "reactions", cb);
            return true;
        }
        if (request instanceof TLMethod_messages_readPollVotes) {
            TLMethod_messages_readPollVotes req =
                    (TLMethod_messages_readPollVotes) request;
            topicClear(req.peer, req.top_msg_id, "poll_votes", cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getUnreadMentions) {
            TLMethod_messages_getUnreadMentions req =
                    (TLMethod_messages_getUnreadMentions) request;
            topicUnread(req.peer, req.top_msg_id, "mentions", req.limit, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getUnreadReactions) {
            TLMethod_messages_getUnreadReactions req =
                    (TLMethod_messages_getUnreadReactions) request;
            topicUnread(req.peer, req.top_msg_id, "reactions", req.limit, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getUnreadPollVotes) {
            TLMethod_messages_getUnreadPollVotes req =
                    (TLMethod_messages_getUnreadPollVotes) request;
            topicUnread(req.peer, req.top_msg_id, "poll_votes", req.limit, cb);
            return true;
        }
        if (request instanceof TLMethod_messages_getScheduledHistory
                || request instanceof TLMethod_messages_getScheduledMessages) {
            FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            return true;
        }
        if (request instanceof TLMethod_messages_getSavedHistory) {
            TLMethod_messages_getSavedHistory req =
                    (TLMethod_messages_getSavedHistory) request;
            String me = FlashBridge.client().getUserId();
            boolean selfPeer = req.peer instanceof TLGen_InputPeer_inputPeerSelf
                    || (req.peer != null && req.peer.user_id != 0 && me != null
                            && me.equals(FlashBridge.uuidForLong(req.peer.user_id)));
            if (selfPeer) {
                // Saved Messages itself: the one-member self chat history.
                FlashBridge.loadHistory(req.peer,
                        req.limit <= 0 ? 50 : req.limit, req.offset_id, cb);
            } else {
                // Per-peer saved sub-dialog: only messages forwarded
                // from that peer into Saved Messages (media.forward),
                // never that peer's direct-chat history.
                final String wantUuid = req.peer.chat_id != 0
                        ? FlashBridge.uuidForLong(req.peer.chat_id)
                        : req.peer.channel_id != 0
                                ? FlashBridge.uuidForLong(req.peer.channel_id)
                                : FlashBridge.uuidForLong(req.peer.user_id);
                final int limit = req.limit <= 0 ? 50 : req.limit;
                FlashBridge.resolveChat(new TLGen_InputPeer_inputPeerSelf(),
                        new FlashBridge.ChatResolver() {
                    @Override public void onChat(String selfChatId,
                                                 TLGen_Peer selfPeer) {
                        if (selfChatId == null || wantUuid == null) {
                            FlashBridge.ok(cb,
                                    new TLGen_messages_Messages_messages());
                            return;
                        }
                        FlashBridge.client().select("messages",
                                "chat_id=eq." + selfChatId
                                        + "&select=*"
                                        + "&order=created_at.desc&limit=500",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                TLGen_messages_Messages res =
                                        new TLGen_messages_Messages_messages();
                                for (int i = 0; i < rows.length()
                                        && res.messages.size() < limit; i++) {
                                    JSONObject msg = rows.optJSONObject(i);
                                    if (msg == null) continue;
                                    String key = savedSourceKey(msg);
                                    String src = key.contains(":")
                                            ? key.substring(
                                                    key.lastIndexOf(':') + 1)
                                            : null;
                                    if (wantUuid.equals(src)) {
                                        res.messages.add(
                                                FlashBridge.toMessage(msg,
                                                        selfPeer));
                                    }
                                }
                                res.count = res.messages.size();
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_Messages_messages());
                            }
                        });
                    }
                    @Override public void onError() {
                        FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
                    }
                });
            }
            return true;
        }
        if (request instanceof TLMethod_messages_getSavedDialogs) {
            TLMethod_messages_getSavedDialogs req =
                    (TLMethod_messages_getSavedDialogs) request;
            // parent_peer set = channel Direct Messages inbox
            // (monoforum topics), not Saved Messages sub-dialogs.
            // Answering with TL_savedDialog here crashed
            // TopicsController's TL_monoForumDialog cast (2026-12-26,
            // enabling channel DM at 10 Stars).
            if (req.parent_peer != null) {
                monoForumDialogs(req.parent_peer, null, cb);
            } else {
                savedDialogs(cb);
            }
            return true;
        }
        if (request instanceof TLMethod_messages_getSavedDialogsByID) {
            TLMethod_messages_getSavedDialogsByID req =
                    (TLMethod_messages_getSavedDialogsByID) request;
            if (req.parent_peer != null) {
                monoForumDialogs(req.parent_peer, req.ids, cb);
            } else {
                savedDialogs(cb);
            }
            return true;
        }
        if (request instanceof TLMethod_messages_getPinnedSavedDialogs) {
            savedDialogs(cb);
            return true;
        }
        return false;
    }

    private static JSONObject patchJson(String key, JSONObject value) {
        try {
            return new JSONObject().put(key, value == null ? new JSONObject() : value);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject patch(String key, String value) {
        try {
            return new JSONObject().put(key, value == null ? "" : value);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void FlashExtraCheckUsername(String username, RequestDelegate cb) {
        String name = username == null ? "" : username.trim().toLowerCase();
        if (!name.matches("[a-z][a-z0-9_]{4,31}")) {
            FlashBridge.err(cb, 400, "USERNAME_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "username=eq." + FlashExtra.encode(name) + "&select=id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) {
                            FlashBridge.err(cb, 400, "USERNAME_OCCUPIED");
                        } else {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    // ---------- full chat / participants ----------

    private static void getFullChat(String chatId, boolean channel,
                                    RequestDelegate cb) {
        // Background enrichment on chat/channel open: the screen already
        // renders from cache, so a mapping/server miss here must never
        // banner over visible messages (2026-12-21 Flash Team channel).
        // Silent 406 keeps the cached full chat; text stays for logs.
        if (chatId == null) {
            FlashBridge.errSilent(cb, "CHAT_ID_INVALID");
            return;
        }
        // Authoritative identity row (type/title/photo/count/role)
        // so a poisoned cached TL_chat cannot force a basic-group
        // full/profile/edit for a channel/megagroup/community.
        ArrayList<String> identityIds = new ArrayList<>();
        identityIds.add(chatId);
        FlashBridge.loadChatsIdentity(identityIds, identityChats -> {
            if (!identityChats.isEmpty()) {
                // Correct the cached Chat (type/title/photo/count)
                // before the full arrives: profile/edit re-render
                // from cache instantly, full enriches after.
                TLGen_Updates_updates updates = new TLGen_Updates_updates();
                updates.chats.addAll(identityChats);
                FlashBridge.pushUpdates(updates);
            }
            getFullChatRow(chatId, channel, cb);
        });
    }

    private static void getFullChatRow(String chatId, boolean channel,
            RequestDelegate cb) {
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.errSilent(cb, "CHAT_ID_INVALID");
                            FlashBridge.healChatIdentity(chatId);
                            return;
                        }
                        if ("community".equals(chat.optString("type", ""))) {
                            // TL_communityFull + linked_peers, never a
                            // channel full with an empty sheet.
                            FlashCommunities.fullChat(chatId, cb);
                            return;
                        }
                        FlashBridge.client().select("chat_members",
                                "chat_id=eq." + chatId + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray members) {
                                        buildFullChat(chat, members, channel, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        // Unknown members != 0 members:
                                        // buildFullChat preserves the
                                        // cached count/participants.
                                        try {
                                            chat.put("_members_unknown",
                                                    true);
                                        } catch (Exception ignored) {}
                                        buildFullChat(chat, new JSONArray(), channel, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void buildFullChat(JSONObject chat, JSONArray members,
                                      boolean channel, RequestDelegate cb) {
        ArrayList<String> memberIds = new ArrayList<>();
        int admins = 0;
        String chatUuid = FlashBridge.cleanText(chat.optString("id", null));
        FlashBridge.registerMembers(chatUuid, members);
        String me = FlashBridge.client().getUserId();
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member == null) continue;
            String memberId = FlashBridge.cleanText(
                    member.optString("user_id", null));
            if (memberId != null) memberIds.add(memberId);
            String role = member.optString("role", "member");
            if ("owner".equals(role) || "admin".equals(role)) admins++;
            if (memberId != null && memberId.equals(me)) {
                try {
                    chat.put("_my_role", role);
                    JSONObject rights = member.optJSONObject("admin_rights");
                    chat.put("_my_anonymous", rights != null
                            && rights.optBoolean("anonymous", false));
                } catch (Exception ignored) {}
            }
        }
        final int adminCount = admins;
        FlashBridge.loadProfiles(memberIds, users -> {
            TLGen_messages_ChatFull res = new TLGen_messages_ChatFull();
            // Server type wins over the request shape: a poisoned
            // cached TL_chat made ProfileActivity ask for a basic
            // full for a channel (members/Add Member/Group name).
            String serverType = chat.optString("type", "");
            boolean channelFull = "channel".equals(serverType)
                    || "megagroup".equals(serverType)
                    || "forum".equals(serverType)
                    || "monoforum".equals(serverType)
                    || (serverType.isEmpty() && channel);
            final boolean channelShape = channelFull;
            TLGen_ChatFull full = channelShape
                    ? new TLGen_ChatFull_channelFull() : new TLGen_ChatFull_chatFull();
            full.id = FlashBridge.longId(chat.optString("id"));
            // Server column is description (no about column); it is
            // authoritative including empty/null = cleared.
            String about = FlashBridge.cleanText(
                    chat.optString("description", null));
            if (about == null) {
                about = FlashBridge.cleanText(
                        chat.optString("about", null));
            }
            full.about = about == null ? "" : about;
            // Real count: server _participants_count when present,
            // else the member rows; a failed member read preserves
            // the cached count instead of emitting 0.
            int serverCount = chat.optInt("_participants_count", 0);
            full.participants_count = Math.max(members.length(),
                    serverCount);
            if (full.participants_count == 0
                    || chat.optBoolean("_members_unknown", false)) {
                TLGen_Chat cachedChat =
                        FlashBridge.cachedChat(full.id);
                if (cachedChat != null
                        && cachedChat.participants_count
                                > full.participants_count) {
                    full.participants_count =
                            cachedChat.participants_count;
                }
                if (full.participants_count == 0) {
                    FlashBridge.healChatIdentity(chatUuid);
                }
            }
            full.admins_count = adminCount;
            // Viewer rights drive the original edit screens: offering a
            // setting the server refuses (or hiding one it allows) is
            // what made settings look broken.
            JSONObject viewer = null;
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null && me != null
                        && me.equals(member.optString("user_id"))) {
                    viewer = member;
                }
            }
            String viewerRole = viewer == null ? ""
                    : viewer.optString("role", "");
            boolean isOwner = "owner".equals(viewerRole) || (me != null
                    && me.equals(chat.optString("owner_id", "")));
            JSONObject viewerRights = viewer == null ? null
                    : viewer.optJSONObject("admin_rights");
            boolean changeInfo = isOwner || ("admin".equals(viewerRole)
                    && (viewerRights == null || viewerRights.length() == 0
                        || viewerRights.optBoolean("change_info", false)));
            try {
                // Absent member row = unknown role; writing "" made
                // toChat treat the owner as a plain member and skip
                // cached-identity restore.
                if (!viewerRole.isEmpty()) {
                    chat.put("_role", viewerRole);
                }
                if (viewerRights != null) {
                    chat.put("_admin_rights", viewerRights);
                }
                if (viewer != null
                        && viewer.optJSONObject("banned_rights") != null) {
                    chat.put("_banned_rights",
                            viewer.optJSONObject("banned_rights"));
                }
            } catch (Exception ignored) {}
            full.can_view_participants =
                    !chat.optBoolean("participants_hidden", false)
                            || changeInfo;
            full.can_set_username = isOwner;
            full.can_set_stickers = changeInfo;
            // Location row only for a group that actually has a
            // location (original location groups); changeInfo alone
            // made every ordinary megagroup show Location /
            // "Unknown address" in Edit.
            full.can_set_location = changeInfo
                    && chat.optJSONObject("location") != null;
            full.can_delete_channel = isOwner;
            // Flash Ads: channel admins get the original Statistics
            // + Monetization tabs (Buy Ads, owner earnings, switch-
            // off). Without these flags the original tab never
            // appeared on our server.
            if ("channel".equals(serverType) && changeInfo) {
                full.can_view_stats = true;
                full.can_view_revenue = true;
                full.can_view_stars_revenue = true;
            }
            full.hidden_prehistory =
                    chat.optBoolean("history_hidden", false);
            full.antispam = chat.optBoolean("antispam", false);
            full.participants_hidden =
                    chat.optBoolean("participants_hidden", false);
            full.translations_disabled =
                    chat.optBoolean("translations_disabled", false);
            // Per-account view (v45 chat_members), legacy chat column
            // only as fallback for pre-v45 rows.
            full.view_forum_as_messages = viewer != null
                    && viewer.has("view_forum_as_messages")
                    ? viewer.optBoolean("view_forum_as_messages", false)
                    : chat.optBoolean("view_forum_as_messages", false);
            try {
                if (viewer != null && viewer.has("forum_tabs")) {
                    chat.put("_my_forum_tabs",
                            viewer.optBoolean("forum_tabs", false));
                    chat.put("_my_forum_sidebar",
                            viewer.optBoolean("forum_sidebar", false));
                }
            } catch (Exception ignored) {}
            full.boosts_unrestrict = chat.optInt("boosts_unrestrict", 0);
            full.reactions_limit = chat.optInt("reactions_limit", 0);
            full.paid_reactions_available =
                    chat.optBoolean("paid_reactions_enabled", false);
            String linked = chat.optString("linked_discussion_chat_id", "");
            if (linked != null && !linked.isEmpty()
                    && !"null".equals(linked)) {
                full.linked_chat_id = FlashBridge.longId(linked);
            }
            JSONObject location = chat.optJSONObject("location");
            if (location != null) {
                TLGen_ChannelLocation_channelLocation channelLocation =
                        new TLGen_ChannelLocation_channelLocation();
                TLGen_GeoPoint_geoPoint point = new TLGen_GeoPoint_geoPoint();
                point.lat = location.optDouble("lat", 0);
                point._long = location.optDouble("long", 0);
                point.access_hash = full.id;
                channelLocation.geo_point = point;
                channelLocation.address = location.optString("address", "");
                full.location = channelLocation;
            }
            JSONObject avail = chat.optJSONObject("available_reactions");
            if (avail != null) {
                String mode = avail.optString("mode", "all");
                if ("none".equals(mode)) {
                    full.available_reactions =
                            new TLGen_ChatReactions_chatReactionsNone();
                } else if ("some".equals(mode)) {
                    TLGen_ChatReactions_chatReactionsSome some =
                            new TLGen_ChatReactions_chatReactionsSome();
                    JSONArray list = avail.optJSONArray("reactions");
                    if (list != null) {
                        for (int i = 0; i < list.length(); i++) {
                            String value = list.optString(i, "");
                            if (value.startsWith("custom:")) {
                                TLRPC.TL_reactionCustomEmoji custom =
                                        new TLRPC.TL_reactionCustomEmoji();
                                try {
                                    custom.document_id = Long.parseLong(
                                            value.substring(7));
                                } catch (Exception ignored) {}
                                some.reactions.add(custom);
                            } else if (!value.isEmpty()) {
                                TLRPC.TL_reactionEmoji emoji =
                                        new TLRPC.TL_reactionEmoji();
                                emoji.emoticon = value;
                                some.reactions.add(emoji);
                            }
                        }
                    }
                    full.available_reactions = some;
                } else {
                    TLGen_ChatReactions_chatReactionsAll all =
                            new TLGen_ChatReactions_chatReactionsAll();
                    all.allow_custom = avail.optBoolean("allow_custom", true);
                    full.available_reactions = all;
                }
            }
            String inviteToken = chat.optString("invite_link_token", "");
            if (inviteToken != null && !inviteToken.isEmpty()
                    && !"null".equals(inviteToken)) {
                TLGen_ExportedChatInvite_chatInviteExported invite =
                        new TLGen_ExportedChatInvite_chatInviteExported();
                invite.link = FlashBridge.profileLinkBase() + "+" + inviteToken;
                invite.admin_id = FlashBridge.longId(
                        chat.optString("owner_id", ""));
                invite.permanent = true;
                invite.date = (int) FlashBridge.epochSeconds(
                        chat.optString("created_at", null));
                full.exported_invite = invite;
            }
            if (chat.optBoolean("is_official", false)) {
                // Original profile banner row (info section shadow
                // text): icon + representative description. Channel/
                // megagroup serialize it (flags2.17); basic TL_chatFull
                // has no such wire field upstream, so there it only
                // shows from the in-memory object.
                String noun = "channel".equals(chat.optString("type"))
                        ? "channel" : "group";
                full.bot_verification =
                        FlashBridge.officialVerification(noun);
                if (channelShape) full.flags2 |= 1 << 17;
            }
            full.can_view_participants = true;
            // Channel/group gift profile + transfer target: without
            // this the original sheet says the channel does not
            // support gifts (v40 owner_chat_id gifts).
            full.stargifts_available = true;
            full.can_set_username = true;
            full.can_delete_channel = true;
            full.notify_settings = new TLGen_PeerNotifySettings_peerNotifySettings();
            if (viewer != null && viewer.optBoolean("is_muted", false)) {
                full.notify_settings.mute_until = Integer.MAX_VALUE;
                full.notify_settings.flags |= 1 << 2;
            }
            full.ttl_period = chat.optInt("ttl_period", 0);
            full.slowmode_seconds = chat.optInt("slow_mode_seconds",
                    chat.optInt("slowmode_seconds", 0));
            // No cached-about resurrection: a cleared description
            // (empty or null, stripped at parse) must stay cleared
            // on reopen; the old fallback repainted the pre-clear
            // text whenever description was null.
            full.about = FlashBridge.scamAbout(
                    chat.optBoolean("is_scam", false),
                    chat.optBoolean("is_fake", false), full.about);
            String avatar = FlashBridge.cleanText(
                    chat.optString("avatar_url", null));
            if (avatar != null) {
                full.chat_photo = FlashFiles.photo(FlashFiles.mediaJson(
                        "avatars", FlashFiles.avatarPath(avatar), "image/jpeg",
                        640, 640, 0, 0, "avatar.jpg", "photo"));
            }
            if (channelShape) {
                // TL_channelFull: chat_photo and notify_settings serialize
                // UNCONDITIONALLY - a null chat_photo (no avatar, the
                // common case) NPE'd in MessagesStorage.updateChatInfo
                // when entering a channel/megagroup. Never leave it null.
                if (full.chat_photo == null) {
                    full.chat_photo = new TLRPC.TL_photoEmpty();
                }
                full.flags |= 1;          // participants_count
                full.flags |= 1 << 1;     // admins_count
                // Linked discussion group: never set, so the original
                // channel screen had no comments/discussion entry and
                // post replies counters had nowhere to land.
                linked = chat.optString(
                        "linked_discussion_chat_id", "");
                if (linked != null && !linked.isEmpty()
                        && !"null".equals(linked)) {
                    full.linked_chat_id = FlashBridge.longId(linked);
                    full.flags |= 1 << 14;
                }
                if (full.slowmode_seconds > 0) full.flags |= 1 << 17;
                if (full.ttl_period > 0) full.flags |= 1 << 24;
                if (full.exported_invite != null) full.flags |= 1 << 23;
                if (full.linked_chat_id != 0) full.flags |= 1 << 14;
                if (full.location != null) full.flags |= 1 << 15;
                if (full.available_reactions != null) full.flags |= 1 << 30;
                if (full.reactions_limit > 0) full.flags2 |= 1 << 13;
                if (full.boosts_unrestrict > 0) full.flags2 |= 1 << 9;
                // can_view_participants (flag 3) / can_set_username
                // (flag 6) are booleans set from fields in serialize.
            } else {
                // TL_chatFull flag map differs: 2=chat_photo, 3=bot_info,
                // 14=ttl_period. The old shared bits (3/4) meant bot_info
                // and an unused bit here, and ttl was lost.
                if (full.chat_photo != null) full.flags |= 1 << 2;
                if (full.ttl_period > 0) full.flags |= 1 << 14;
            }
            TLGen_ChatParticipants_chatParticipants participants = new TLGen_ChatParticipants_chatParticipants();
            participants.chat_id = full.id;
            participants.version = 1;
            for (JSONObject member : sortedMembers(members)) {
                String role = member.optString("role", "member");
                long userId = FlashBridge.longId(
                        member.optString("user_id"));
                // Exact custom label or null: never the literal "null"
                // chip, never an empty chip. Original screens render
                // Owner/Admin defaults for creator/admin with no custom
                // label and no chip for ordinary members.
                String rank = FlashBridge.labelOf(member);
                TLRPC.ChatParticipant participant;
                if ("owner".equals(role)) {
                    TLRPC.TL_chatParticipantCreator creator =
                            new TLRPC.TL_chatParticipantCreator();
                    creator.user_id = userId;
                    creator.rank = rank;
                    participant = creator;
                } else if ("admin".equals(role)) {
                    TLRPC.TL_chatParticipantAdmin admin =
                            new TLRPC.TL_chatParticipantAdmin();
                    admin.user_id = userId;
                    admin.inviter_id = userId;
                    admin.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    admin.rank = rank;
                    participant = admin;
                } else {
                    TLRPC.TL_chatParticipant normal =
                            new TLRPC.TL_chatParticipant();
                    normal.user_id = userId;
                    normal.inviter_id = userId;
                    normal.date = (int) FlashBridge.epochSeconds(
                            member.optString("joined_at", null));
                    normal.rank = rank;
                    participant = normal;
                }
                participants.participants.add(participant);
            }
            // TL_channelFull has no participants field on the wire,
            // but the in-memory object feeds ProfileActivity members
            // rows / Members tab immediately (cached-first, no empty
            // tab strip oval while getParticipants is in flight).
            // A failed member read preserves cached participants.
            if (participants.participants.isEmpty()
                    && chat.optBoolean("_members_unknown", false)) {
                try {
                    TLGen_ChatFull cachedFull =
                            org.telegram.messenger.MessagesController
                                    .getInstance(FlashBridge.currentAccount())
                                    .getChatFull(full.id);
                    if (cachedFull != null
                            && cachedFull.participants
                                    instanceof TLGen_ChatParticipants_chatParticipants) {
                        participants = (TLGen_ChatParticipants_chatParticipants)
                                cachedFull.participants;
                    }
                } catch (Exception ignored) {}
            }
            full.participants = participants;
            applyAvailableReactions(full, chat, channelShape);
            // Stored chat theme / wallpaper (v28 chats columns) so the
            // original chat screen reopens with the applied theme.
            FlashThemes.applyStoredChatTheme(full, chat, channelShape);
            // The viewer's personal theme/background (member choice, or
            // admin choice before v38) wins over the shared row: without
            // this, reopening the chat overwrote the applied theme with
            // the empty shared value and it "did not apply".
            String peerKey = (channelShape ? "channel_" : "chat_") + full.id;
            FlashThemes.applyStoredPersonalTheme(full, peerKey, channelShape, () -> {
            // QR decoration theme from the chats row (v33 share_theme);
            // async only when it is a gift theme to rebuild.
            FlashThemes.applyStoredChatShareTheme(full, chat, () -> {
                loadFullExtras(full, chat, channelShape, () -> {
                    // Real read markers on the full chat: the original
                    // controller advances ticks from
                    // full_chat.read_outbox_max_id on entry; leaving it
                    // 0 (or a faked value) made group/channel ticks lie.
                    FlashBridge.loadReadMarkers(chatUuid,
                            (inboxMax, outboxMax, selfChat) -> {
                                full.read_inbox_max_id = inboxMax;
                                full.read_outbox_max_id = outboxMax;
                                Integer pinnedMsg = FlashBridge
                                        .pinnedMsgByChat[FlashBridge.currentAccount()].get(chatUuid);
                                if (pinnedMsg != null) {
                                    full.pinned_msg_id = pinnedMsg;
                                }
                                // Boost state (v64): boosts_applied
                                // drives the original profile Boost
                                // row/level; never set before, so a
                                // boosted channel looked unboosted.
                                try {
                                    FlashBridge.client().rpc(
                                            "flash_boost_status",
                                            new JSONObject().put(
                                                    "p_chat", chatUuid),
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                                @Override public void
                                                        onSuccess(
                                                        JSONArray rows) {
                                                    JSONObject row =
                                                            rows.length() > 0
                                                            ? rows.optJSONObject(0)
                                                            : null;
                                                    if (row != null) {
                                                        full.boosts_applied =
                                                                row.optInt(
                                                                "boosts", 0);
                                                        if (full.boosts_applied > 0
                                                                && channelShape) {
                                                            full.flags2 |= 1 << 8; // boosts_applied
                                                        }
                                                    }
                                                    finish();
                                                }
                                                @Override public void
                                                        onError(int c,
                                                                String m) {
                                                    finish();
                                                }
                                                private void finish() {
                                                    res.full_chat = full;
                                                    res.chats.add(
                                                            FlashBridge.toChat(
                                                            chat,
                                                            members.length()));
                                                    res.users.addAll(users);
                                                    FlashBridge.ok(cb, res);
                                                }
                                            });
                                } catch (Exception e) {
                                    res.full_chat = full;
                                    res.chats.add(FlashBridge.toChat(chat,
                                            members.length()));
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                }
                            });
                });
            });
            });
        });
    }

    // Allowed reactions on full chat (original picker filtering +
    // ChatReactionsEdit). Was never set: group/channel pickers saw
    // available_reactions=null and showed nothing, and restrictions
    // could not be respected. Source: chats.available_reactions
    // jsonb (v38) when present, else reactions_enabled bool
    // (default enabled = all, the original default).
    static void applyAvailableReactions(TLGen_ChatFull full,
                                                JSONObject chat,
                                                boolean channel) {
        String mode = "all";
        JSONArray reactions = null;
        // ROOT CAUSE (blank/wrong Reactions screen): limit + paid live
        // in chats.reactions_limit / paid_reactions_enabled columns
        // (what setChatAvailableReactions writes), but this read them
        // from available_reactions json keys "limit"/"paid" that no
        // writer ever set, so every reopen reset slider to default
        // and paid toggle to off.
        int limit = Math.max(0, Math.min(11,
                chat.optInt("reactions_limit", 0)));
        boolean paid = chat.optBoolean("paid_reactions_enabled", false);
        JSONObject stored = chat.optJSONObject("available_reactions");
        if (stored != null) {
            mode = stored.optString("mode", "all");
            reactions = stored.optJSONArray("reactions");
            if (limit == 0) limit = stored.optInt("limit", 0);
            if (!paid) paid = stored.optBoolean("paid", false);
        } else if (chat.has("reactions_enabled")
                && !chat.optBoolean("reactions_enabled", true)) {
            mode = "none";
        }
        if ("none".equals(mode)) {
            full.available_reactions = new TLGen_ChatReactions_chatReactionsNone();
        } else if ("some".equals(mode) && reactions != null) {
            TLGen_ChatReactions_chatReactionsSome some =
                    new TLGen_ChatReactions_chatReactionsSome();
            for (int i = 0; i < reactions.length(); i++) {
                String value = reactions.optString(i, "");
                if (value.isEmpty()) continue;
                if (value.startsWith("custom:")) {
                    try {
                        TLRPC.TL_reactionCustomEmoji custom =
                                new TLRPC.TL_reactionCustomEmoji();
                        custom.document_id =
                                Long.parseLong(value.substring(7));
                        some.reactions.add(custom);
                    } catch (Exception ignored) {}
                } else {
                    TLRPC.TL_reactionEmoji emoji =
                            new TLRPC.TL_reactionEmoji();
                    emoji.emoticon =
                            FlashThemes.normalizeReaction(value);
                    some.reactions.add(emoji);
                }
            }
            full.available_reactions = some.reactions.isEmpty()
                    ? new TLGen_ChatReactions_chatReactionsNone() : some;
        } else {
            full.available_reactions = new TLGen_ChatReactions_chatReactionsAll();
            ((TLGen_ChatReactions_chatReactionsAll) full.available_reactions)
                    .allow_custom = stored == null
                            || stored.optBoolean("allow_custom", true);
        }
        // Paid reactions row in the original channel screen is gated
        // on paid_media_allowed; never setting it hid Enable Paid
        // Reactions entirely (reference shows it). Our server charges
        // Stars for paid reactions (v47), so channels allow it.
        full.paid_media_allowed = channel;
        if (channel) {
            full.flags |= 1 << 30; // available_reactions
            if (limit > 0) {
                full.reactions_limit = limit;
                full.flags2 |= 1 << 13;
            }
            full.paid_reactions_available = paid;
            // flags2 FLAG_16 is what TL_channelFull serializes; without
            // it the paid star vanished after a cache reload even
            // though the server setting was on.
            if (paid) full.flags2 |= 1 << 16;
            else full.flags2 &= ~(1 << 16);
        } else {
            full.flags |= 1 << 18; // available_reactions
            if (limit > 0) {
                full.reactions_limit = limit;
                full.flags |= 1 << 20;
            }
        }
    }

    // Pending join requests + group sticker/emoji packs for ChatFull.
    private static void loadFullExtras(TLGen_ChatFull full, JSONObject chat,
                                       boolean channel, Runnable done) {
        String chatId = chat.optString("id");
        // Channel/group Gifts tab gate: SharedMediaLayout only adds
        // TAB_GIFTS when chatInfo.stargifts_count > 0, and the full
        // chat never set it (only stargifts_available), so a channel
        // with worn/displayed gifts had no Gifts section at all.
        // Count the same displayed rows getSavedStarGifts serves for
        // a chat peer; flags2.18 is stargifts_count on TL_channelFull.
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        Runnable join = () -> {
            if (pending.decrementAndGet() == 0) done.run();
        };
        try {
            FlashBridge.client().select("gift_ownership",
                    "owner_chat_id=eq." + chatId
                            + "&status=eq.owned&is_displayed=eq.true"
                            + "&select=id&limit=1000",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            full.stargifts_count = rows.length();
                            if (full.stargifts_count > 0 && channel) {
                                full.flags2 |= 1 << 18;
                            }
                            join.run();
                        }
                        @Override public void onError(int code, String msg) {
                            join.run();
                        }
                    });
        } catch (Throwable ignored) {
            join.run();
        }
        FlashBridge.client().select("chat_join_requests",
                "chat_id=eq." + chatId + "&status=eq.pending"
                        + "&select=user_id&order=created_at.desc&limit=5",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (channel && rows.length() > 0) {
                            full.requests_pending = rows.length();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    full.recent_requesters.add(FlashBridge
                                            .longId(row.optString("user_id")));
                                }
                            }
                            full.flags |= 1 << 28;
                        }
                        loadFullPacks(full, chat, channel, join);
                    }
                    @Override public void onError(int code, String msg) {
                        loadFullPacks(full, chat, channel, join);
                    }
                });
    }

    private static void loadFullPacks(TLGen_ChatFull full, JSONObject chat,
                                      boolean channel, Runnable done) {
        JSONObject permissions = chat.optJSONObject("permissions");
        String stickerPack = permissions == null ? ""
                : permissions.optString("sticker_pack_id", "");
        String emojiPack = permissions == null ? ""
                : permissions.optString("emoji_pack_id", "");
        ArrayList<String> ids = new ArrayList<>();
        if (!stickerPack.isEmpty() && !"null".equals(stickerPack)) {
            ids.add(stickerPack);
        }
        if (!emojiPack.isEmpty() && !"null".equals(emojiPack)
                && !ids.contains(emojiPack)) {
            ids.add(emojiPack);
        }
        if (ids.isEmpty() || !channel) { done.run(); return; }
        FlashBridge.client().select("sticker_packs",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            if (row.optString("id").equals(stickerPack)) {
                                full.stickerset = toStickerSet(row);
                                full.flags |= 1 << 8;
                            }
                            if (row.optString("id").equals(emojiPack)) {
                                full.emojiset = toStickerSet(row);
                                full.flags2 |= 1 << 10;
                            }
                        }
                        done.run();
                    }
                    @Override public void onError(int code, String msg) {
                        done.run();
                    }
                });
    }

    // ChannelParticipant subclasses serialize peer.user_id and original
    // member-list code dereferences participant.peer - setting only
    // user_id left peer null and crashed entering channel/megagroup
    // member surfaces. Always populate both.
    private static TLGen_Peer_peerUser peerUser(long userId) {
        TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
        peer.user_id = userId;
        return peer;
    }

    /** Owner first, then admins, then members by join order. */
    private static ArrayList<JSONObject> sortedMembers(JSONArray members) {
        ArrayList<JSONObject> list = new ArrayList<>();
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null
                        && FlashBridge.cleanText(
                                member.optString("user_id", null)) != null) {
                    list.add(member);
                }
            }
        }
        list.sort((a, b) -> {
            int rankA = roleOrder(a.optString("role", "member"));
            int rankB = roleOrder(b.optString("role", "member"));
            if (rankA != rankB) return Integer.compare(rankA, rankB);
            return a.optString("joined_at", "")
                    .compareTo(b.optString("joined_at", ""));
        });
        return list;
    }

    private static int roleOrder(String role) {
        if ("owner".equals(role)) return 0;
        if ("admin".equals(role)) return 1;
        if ("banned".equals(role)) return 3;
        return 2;
    }

    private static TLRPC.TL_chatAdminRights adminRightsOf(JSONObject member,
                                                          boolean creator) {
        JSONObject json = member == null ? null
                : member.optJSONObject("admin_rights");
        boolean any = false;
        if (json != null) {
            java.util.Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                if (json.optBoolean(keys.next(), false)) { any = true; break; }
            }
        }
        TLRPC.TL_chatAdminRights rights =
                FlashBridge.adminRights(creator || !any);
        if (json != null && any && !creator) {
            rights.change_info = json.optBoolean("change_info", false);
            rights.post_messages = json.optBoolean("post_messages", false);
            rights.edit_messages = json.optBoolean("edit_messages", false);
            rights.delete_messages = json.optBoolean("delete_messages", false);
            rights.ban_users = json.optBoolean("ban_users", false);
            rights.invite_users = json.optBoolean("invite_users", false);
            rights.pin_messages = json.optBoolean("pin_messages", false);
            rights.add_admins = json.optBoolean("add_admins", false);
            rights.manage_call = json.optBoolean("manage_call", false);
            rights.other = json.optBoolean("other", false);
            rights.manage_topics = json.optBoolean("manage_topics", false);
            rights.post_stories = json.optBoolean("post_stories", false);
            rights.edit_stories = json.optBoolean("edit_stories", false);
            rights.delete_stories = json.optBoolean("delete_stories", false);
        }
        rights.anonymous = json != null
                && json.optBoolean("anonymous", false);
        return rights;
    }

    private static TLRPC.ChannelParticipant channelParticipantOf(
            JSONObject member) {
        String role = member.optString("role", "member");
        long userId = FlashBridge.longId(member.optString("user_id"));
        String rank = FlashBridge.labelOf(member);
        int date = (int) FlashBridge.epochSeconds(
                member.optString("joined_at", null));
        if ("owner".equals(role)) {
            TLRPC.TL_channelParticipantCreator creator =
                    new TLRPC.TL_channelParticipantCreator();
            creator.user_id = userId;
            creator.peer = peerUser(userId);
            creator.admin_rights = adminRightsOf(member, true);
            creator.rank = rank;
            if (rank != null) creator.flags |= 1; // rank FLAG_0
            return creator;
        }
        if ("admin".equals(role)) {
            TLRPC.TL_channelParticipantAdmin admin =
                    new TLRPC.TL_channelParticipantAdmin();
            admin.user_id = userId;
            admin.peer = peerUser(userId);
            admin.promoted_by = userId;
            admin.date = date;
            admin.admin_rights = adminRightsOf(member, false);
            admin.rank = rank;
            if (rank != null) admin.flags |= 1 << 2; // rank FLAG_2
            return admin;
        }
        if ("banned".equals(role) || hasExceptionOrRestriction(member)) {
            TLRPC.TL_channelParticipantBanned banned =
                    new TLRPC.TL_channelParticipantBanned();
            banned.peer = peerUser(userId);
            banned.kicked_by = userId;
            banned.date = date;
            banned.banned_rights = FlashBridge.bannedRightsFromJson(
                    member.optJSONObject("banned_rights"));
            if ("banned".equals(role)) {
                banned.banned_rights.view_messages = true;
            }
            banned.rank = rank;
            return banned;
        }
        TLRPC.TL_channelParticipant normal =
                new TLRPC.TL_channelParticipant();
        normal.user_id = userId;
        normal.peer = peerUser(userId);
        normal.date = date;
        normal.rank = rank;
        return normal;
    }

    private static void getParticipants(String chatId,
                                        TLGen_ChannelParticipantsFilter filter,
                                        int offset, int limit,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=participants_hidden,owner_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray chatRows) {
                        JSONObject chatRow = chatRows.length() > 0
                                ? chatRows.optJSONObject(0) : null;
                        boolean hidden = chatRow != null && chatRow
                                .optBoolean("participants_hidden", false);
                        String ownerId = chatRow == null ? ""
                                : chatRow.optString("owner_id", "");
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&select=*&order=joined_at.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray allMembers) {
                        // participants_hidden: ordinary members see only
                        // owner/admins and themselves (original behavior).
                        String me = FlashBridge.client().getUserId();
                        boolean viewerAdmin = me != null
                                && me.equals(ownerId);
                        for (int i = 0; i < allMembers.length(); i++) {
                            JSONObject m = allMembers.optJSONObject(i);
                            if (m != null && me != null && me.equals(
                                    m.optString("user_id"))
                                    && ("owner".equals(m.optString("role"))
                                    || "admin".equals(
                                            m.optString("role")))) {
                                viewerAdmin = true;
                            }
                        }
                        JSONArray members = allMembers;
                        if (hidden && !viewerAdmin) {
                            members = new JSONArray();
                            for (int i = 0; i < allMembers.length(); i++) {
                                JSONObject m = allMembers.optJSONObject(i);
                                if (m == null) continue;
                                String role = m.optString("role");
                                if ("owner".equals(role)
                                        || "admin".equals(role)
                                        || (me != null && me.equals(
                                                m.optString("user_id")))) {
                                    members.put(m);
                                }
                            }
                        }
                        FlashBridge.registerMembers(chatId, members);
                        ArrayList<JSONObject> all = sortedMembers(members);
                        ArrayList<String> ids = new ArrayList<>();
                        for (JSONObject member : all) {
                            ids.add(member.optString("user_id"));
                        }
                        FlashBridge.loadProfiles(ids, users -> {
                            // Honor the original filter: the admins
                            // loader (sender rank lookup) and the
                            // banned/admin/member lists must not all
                            // receive every member.
                            ArrayList<JSONObject> filtered =
                                    filterMembers(all, filter, users);
                            TLGen_channels_ChannelParticipants_channelParticipants res =
                                    new TLGen_channels_ChannelParticipants_channelParticipants();
                            res.count = filtered.size();
                            int from = Math.max(0, offset);
                            int to = limit > 0
                                    ? Math.min(filtered.size(), from + limit)
                                    : filtered.size();
                            Set<Long> included = new HashSet<>();
                            for (int i = from; i < to; i++) {
                                TLRPC.ChannelParticipant participant =
                                        channelParticipantOf(filtered.get(i));
                                res.participants.add(participant);
                                included.add(FlashBridge.longId(
                                        filtered.get(i)
                                                .optString("user_id")));
                            }
                            for (TLGen_User user : users) {
                                if (included.contains(user.id)) {
                                    res.users.add(user);
                                }
                            }
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void getParticipant(String chatId, String userId,
                                       RequestDelegate cb) {
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq." + userId
                        + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject member = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (member == null) {
                            FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
                            return;
                        }
                        ArrayList<String> ids = new ArrayList<>();
                        ids.add(userId);
                        FlashBridge.loadProfiles(ids, users -> {
                            TLGen_channels_ChannelParticipant res =
                                    new TLGen_channels_ChannelParticipant();
                            res.participant = participantOf(member);
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int c, String m) {
                        // Background participant probe: never banner.
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static TLRPC.ChannelParticipant participantOf(JSONObject member) {
        String role = member.optString("role", "member");
        long uid = FlashBridge.longId(member.optString("user_id"));
        int date = (int) FlashBridge.epochSeconds(
                member.optString("joined_at", null));
        if ("owner".equals(role)) {
            TLRPC.TL_channelParticipantCreator creator =
                    new TLRPC.TL_channelParticipantCreator();
            creator.user_id = uid;
            creator.peer = peerUser(uid);
            creator.admin_rights = FlashBridge.adminRights(true);
            creator.rank = FlashBridge.labelOf(member);
            if (creator.rank != null) creator.flags |= 1;
            return creator;
        }
        if ("admin".equals(role)) {
            TLRPC.TL_channelParticipantAdmin admin =
                    new TLRPC.TL_channelParticipantAdmin();
            admin.user_id = uid;
            admin.peer = peerUser(uid);
            admin.promoted_by = uid;
            admin.date = date;
            admin.admin_rights = FlashBridge.adminRightsFromJson(
                    member.optJSONObject("admin_rights"));
            admin.rank = FlashBridge.labelOf(member);
            if (admin.rank != null) admin.flags |= 1 << 2;
            return admin;
        }
        if ("banned".equals(role) || hasExceptionOrRestriction(member)) {
            TLRPC.TL_channelParticipantBanned banned =
                    new TLRPC.TL_channelParticipantBanned();
            banned.peer = peerUser(uid);
            banned.kicked_by = uid;
            banned.date = date;
            banned.banned_rights = FlashBridge.bannedRightsFromJson(
                    member.optJSONObject("banned_rights"));
            if ("banned".equals(role)) {
                banned.banned_rights.view_messages = true;
            }
            return banned;
        }
        TLRPC.TL_channelParticipant normal =
                new TLRPC.TL_channelParticipant();
        normal.user_id = uid;
        normal.peer = peerUser(uid);
        normal.date = date;
        return normal;
    }

    private static ArrayList<JSONObject> filterMembers(
            ArrayList<JSONObject> all,
            TLGen_ChannelParticipantsFilter filter,
            ArrayList<TLGen_User> users) {
        ArrayList<JSONObject> result = new ArrayList<>();
        String query = null;
        if (filter instanceof TLGen_ChannelParticipantsFilter_channelParticipantsSearch) {
            query = FlashBridge.cleanText(
                    ((TLGen_ChannelParticipantsFilter_channelParticipantsSearch) filter).q);
            if (query != null) query = query.toLowerCase();
        }
        java.util.Map<Long, TLGen_User> byId = new java.util.HashMap<>();
        for (TLGen_User user : users) byId.put(user.id, user);
        for (JSONObject member : all) {
            String role = member.optString("role", "member");
            boolean admin = "owner".equals(role) || "admin".equals(role);
            boolean banned = "banned".equals(role);
            TLGen_User user = byId.get(FlashBridge.longId(
                    member.optString("user_id")));
            boolean keep;
            if (filter instanceof TLGen_ChannelParticipantsFilter_channelParticipantsAdmins) {
                keep = admin;
            } else if (filter instanceof TLGen_ChannelParticipantsFilter_channelParticipantsKicked) {
                keep = banned;
            } else if (filter instanceof TLGen_ChannelParticipantsFilter_channelParticipantsBanned) {
                keep = !admin && (banned
                        || hasExceptionOrRestriction(member));
            } else if (filter instanceof TLGen_ChannelParticipantsFilter_channelParticipantsBots) {
                keep = user != null && user.bot;
            } else if (query != null) {
                String name = user == null ? ""
                        : ((user.first_name == null ? "" : user.first_name)
                                + " " + (user.last_name == null ? ""
                                        : user.last_name)
                                + " " + (user.username == null ? ""
                                        : user.username)).toLowerCase();
                keep = !banned && name.contains(query);
            } else {
                // Recent/Contacts/Mentions: ordinary member list,
                // banned users belong to the banned list only.
                keep = !banned;
            }
            if (keep) result.add(member);
        }
        return result;
    }

    private static void getParticipant(String chatId,
                                       TLGen_InputPeer participant,
                                       RequestDelegate cb) {
        FlashBridge.peerIds(participant, (authorId, peerChatId, peer) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "USER_NOT_PARTICIPANT");
                return;
            }
            FlashBridge.client().select("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq." + authorId
                            + "&select=*",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject member = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (member == null) {
                                FlashBridge.err(cb, 400,
                                        "USER_NOT_PARTICIPANT");
                                return;
                            }
                            FlashBridge.registerMember(chatId, member);
                            ArrayList<String> ids = new ArrayList<>();
                            ids.add(authorId);
                            ArrayList<String> chatIds = new ArrayList<>();
                            chatIds.add(chatId);
                            FlashBridge.loadProfiles(ids, users -> {
                                FlashBridge.loadChats(chatIds, chats -> {
                                    TLGen_channels_ChannelParticipant res =
                                            new TLGen_channels_ChannelParticipant();
                                    res.participant =
                                            channelParticipantOf(member);
                                    res.users.addAll(users);
                                    res.chats.addAll(chats);
                                    FlashBridge.ok(cb, res);
                                });
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
        });
    }

    /**
     * Original member-tag edit (TagEditCell): writes the exact custom
     * label, empty removes it (stored null, never ""/"null"), and
     * answers the original rank update so every open surface refreshes.
     */
    private static void editParticipantRank(TLGen_InputPeer peer,
                                            TLGen_InputPeer participant,
                                            String rank,
                                            RequestDelegate cb) {
        FlashBridge.peerIds(peer, (peerAuthor, chatId, peerObj) ->
                FlashBridge.peerIds(participant,
                        (authorId, peerChatId, participantObj) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            String clean = FlashBridge.cleanText(rank);
            try {
                JSONObject patch = new JSONObject().put("custom_title",
                        clean == null ? JSONObject.NULL : clean);
                FlashBridge.client().update("chat_members",
                        "chat_id=eq." + chatId + "&user_id=eq." + authorId,
                        patch,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() == 0) {
                                    FlashBridge.err(cb, 403,
                                            "CHAT_ADMIN_REQUIRED");
                                    return;
                                }
                                FlashBridge.registerMember(chatId,
                                        rows.optJSONObject(0));
                                TLGen_Updates_updates res =
                                        new TLGen_Updates_updates();
                                TLGen_Update_updateChatParticipantRank update =
                                        new TLGen_Update_updateChatParticipantRank();
                                update.chat_id = FlashBridge.longId(chatId);
                                update.user_id =
                                        FlashBridge.longId(authorId);
                                update.rank = clean;
                                update.version = 1;
                                res.updates.add(update);
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        }));
    }

    // ---------- membership ----------

    private static void joinChannel(String chatId, RequestDelegate cb) {
        joinChannel(chatId, false, cb);
    }

    private static void joinChannel(String chatId, boolean forNews,
                                    RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type,is_public,join_request",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                            return;
                        }
                        if ("community".equals(chat.optString("type", ""))
                                || !chat.optBoolean("is_public", false)) {
                            // Invite-only: a community (and any private
                            // chat) is joined through a linked peer /
                            // invite, never by self-joining from the
                            // sheet. RLS already blocks the insert; this
                            // keeps the original error surface honest.
                            // Already-members never reach here (upstream
                            // shows Open, not Join).
                            FlashBridge.client().select("chat_members",
                                    "chat_id=eq." + chatId + "&user_id=eq."
                                            + me + "&select=role",
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray mine) {
                                            if (mine.length() > 0
                                                    && !"banned".equals(mine
                                                            .optJSONObject(0)
                                                            .optString(
                                                                    "role"))) {
                                                FlashBridge.loadChats(
                                                        single(chatId),
                                                        chats -> {
                                                    TLGen_Updates_updates res =
                                                            new TLGen_Updates_updates();
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            } else {
                                                FlashBridge.err(cb, 403,
                                                        "CHANNEL_PRIVATE");
                                            }
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            FlashBridge.err(cb, 403,
                                                    "CHANNEL_PRIVATE");
                                        }
                                    });
                            return;
                        }
                        if (chat.optBoolean("join_request", false)) {
                            try {
                                FlashBridge.client().rpc(
                                        "flash_join_request_create",
                                        new JSONObject().put("p_chat", chatId),
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray r) {
                                                FlashBridge.loadChats(
                                                        single(chatId), chats -> {
                                                    TLGen_Updates_updates res =
                                                            new TLGen_Updates_updates();
                                                    for (TLGen_Chat c : chats) {
                                                        c.left = true;
                                                        c.join_request = true;
                                                    }
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                settingsError(cb, code, msg);
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                            return;
                        }
                        String role = chat != null
                                && "channel".equals(chat.optString("type"))
                                ? "subscriber" : "member";
                        insertMemberRow(chatId, me, role, () -> {
                            Runnable finish = () ->
                                    FlashBridge.loadChats(single(chatId),
                                            chats -> {
                                                TLGen_Updates_updates res =
                                                        new TLGen_Updates_updates();
                                                for (TLGen_Chat joined
                                                        : chats) {
                                                    joined.in_news = forNews;
                                                    joined.left = false;
                                                }
                                                res.chats.addAll(chats);
                                                FlashBridge.ok(cb, res);
                                                FlashBridge.loadDialogs(null);
                                            });
                            if (!forNews) {
                                finish.run();
                                return;
                            }
                            try {
                                JSONObject args = new JSONObject()
                                        .put("p_chat", chatId)
                                        .put("p_in_news", true)
                                        .put("p_leave", false);
                                FlashBridge.client().rpc("set_channel_news",
                                        args,
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray rows) {
                                                finish.run();
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                FlashBridge.err(cb, 500,
                                                        "FLASH_ERROR");
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                    }
                });
    }

    private static ArrayList<String> single(String value) {
        ArrayList<String> list = new ArrayList<>();
        list.add(value);
        return list;
    }

    private static void leaveChat(String chatId, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().delete("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq."
                        + FlashBridge.client().getUserId(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLGen_Updates_updates());
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void addMember(String chatId, TLGen_InputUser user,
                                  RequestDelegate cb) {
        addMemberRow(chatId, user, cb, () -> {
            TLGen_messages_InvitedUsers res = new TLGen_messages_InvitedUsers();
            res.updates = new TLGen_Updates_updates();
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void addMemberRow(String chatId, TLGen_InputUser user,
                                     RequestDelegate cb, Runnable done) {
        String userId = user instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) { done.run(); return; }
        // Insert, never upsert: upserting an existing member rewrote their
        // role to "member", silently demoting the owner/admin who was
        // re-added. Role follows chat type (channel = subscriber).
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type,is_public,join_request",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (chat == null) {
                            FlashBridge.err(cb, 403, "CHANNEL_PRIVATE");
                            return;
                        }
                        if (chat.optBoolean("join_request", false)) {
                            try {
                                FlashBridge.client().rpc(
                                        "flash_join_request_create",
                                        new JSONObject().put("p_chat", chatId),
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray r) {
                                                FlashBridge.loadChats(
                                                        single(chatId), chats -> {
                                                    TLGen_Updates_updates res =
                                                            new TLGen_Updates_updates();
                                                    for (TLGen_Chat c : chats) {
                                                        c.left = true;
                                                        c.join_request = true;
                                                    }
                                                    res.chats.addAll(chats);
                                                    FlashBridge.ok(cb, res);
                                                });
                                            }
                                            @Override public void onError(
                                                    int code, String msg) {
                                                settingsError(cb, code, msg);
                                            }
                                        });
                            } catch (Exception e) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                            return;
                        }
                        String role = chat != null
                                && "channel".equals(chat.optString("type"))
                                ? "subscriber" : "member";
                        insertMemberRow(chatId, userId, role, done);
                    }
                    @Override public void onError(int code, String msg) {
                        insertMemberRow(chatId, userId, "member", done);
                    }
                });
    }

    private static void insertMemberRow(String chatId, String userId,
                                        String role, Runnable done) {
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatId)
                    .put("user_id", userId)
                    .put("role", role);
            FlashBridge.client().insert("chat_members", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { done.run(); }
                        // Already a member: keep the existing role.
                        @Override public void onError(int code, String msg) { done.run(); }
                    });
        } catch (Exception e) {
            done.run();
        }
    }

    private static void removeMember(String chatId, TLGen_InputUser user,
                                     RequestDelegate cb) {
        String userId = user instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        memberRole(chatId, userId, role -> {
            if ("owner".equals(role)
                    && !userId.equals(FlashBridge.client().getUserId())) {
                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                return;
            }
            FlashBridge.client().delete("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq." + userId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLGen_Updates_updates());
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
        });
    }


    private static String channelId(TLGen_InputChannel channel) {
        return channel == null ? null
                : FlashBridge.uuidForLong(channel.channel_id);
    }

    // Server exceptions carry the original TL error text; surface it
    // instead of a generic code the original screen cannot explain.
    private static void settingsError(RequestDelegate cb, String msg) {
        settingsError(cb, 500, msg);
    }

    private static void settingsError(RequestDelegate cb, int code, String msg) {
        String m = msg == null ? "" : msg;
        String[] known = {"CHAT_ADMIN_REQUIRED", "USERNAME_OCCUPIED",
                "USERNAME_INVALID", "CHAT_ID_INVALID", "USER_NOT_PARTICIPANT",
                "INVITE_HASH_INVALID", "INVITE_HASH_EXPIRED",
                "INVITE_REQUEST_SENT",
                "USER_BANNED_IN_CHANNEL", "LINK_NOT_MODIFIED",
                "CHANNEL_INVALID", "TOPIC_DELETED",
                "CHANNEL_ALREADY_LINKED", "CHANNELS_TOO_MUCH",
                "CHANNEL_PRIVATE", "PEER_ID_INVALID",
                "CHAT_FORWARDS_RESTRICTED", "PREMIUM_ACCOUNT_REQUIRED",
                "MSG_ID_INVALID", "PERM_EXCEPTIONS_DISABLED",
                "USER_ADMIN_INVALID", "UNTIL_DATE_INVALID",
                "ABOUT_TOO_LONG", "CHAT_TITLE_INVALID",
                "ACCOUNT_FROZEN"};
        for (String text : known) {
            if (m.contains(text)) {
                FlashBridge.err(cb, 403, text);
                return;
            }
        }
        FlashBridge.err(cb, code == 401 ? 401 : 403, "CHAT_ADMIN_REQUIRED");
    }

    private static void memberSettings(String chatId, String userId,
                                       String role, JSONObject adminRights,
                                       JSONObject bannedRights, String rank,
                                       RequestDelegate cb) {
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_user", userId);
            if (role != null) args.put("p_role", role);
            if (adminRights != null) args.put("p_admin_rights", adminRights);
            if (bannedRights != null) args.put("p_banned_rights", bannedRights);
            if (rank != null) args.put("p_rank", rank);
            FlashBridge.client().rpc("flash_member_settings", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void chatUpdates(String chatId, RequestDelegate cb) {
        chatUpdates(chatId, cb, false);
    }

    // inviteResult wraps the updates in chatInviteJoinResultOk, the
    // result type messages.importChatInvite consumers (JoinGroupAlert)
    // wait for to open the chat; other callers keep plain Updates.
    private static void chatUpdates(String chatId, RequestDelegate cb,
                                    boolean inviteResult) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            TLGen_Updates_updates res = new TLGen_Updates_updates();
            res.chats.addAll(chats);
            if (inviteResult) {
                TLGen_messages_ChatInviteJoinResult_chatInviteJoinResultOk ok =
                        new TLGen_messages_ChatInviteJoinResult_chatInviteJoinResultOk();
                ok.updates = res;
                FlashBridge.ok(cb, ok);
            } else {
                FlashBridge.ok(cb, res);
            }
            FlashBridge.loadDialogs(null);
        });
    }

    private static void transferOwnership(String chatId,
                                          TLGen_InputUser user,
                                          RequestDelegate cb) {
        String userId = user instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (chatId == null || userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_transfer_ownership",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_user", userId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void editAdmin(String chatId, TLGen_InputUser user,
                                  TLRPC.TL_chatAdminRights rights, String rank,
                                  RequestDelegate cb) {
        String userId = user instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        boolean promote = rights != null && (rights.change_info
                || rights.post_messages || rights.edit_messages
                || rights.delete_messages || rights.ban_users
                || rights.invite_users || rights.pin_messages
                || rights.add_admins || rights.manage_call || rights.other
                || rights.manage_topics || rights.post_stories
                || rights.edit_stories || rights.delete_stories);
        // Role follows the chat type on demotion (channel subscriber).
        FlashBridge.client().select("chats", "id=eq." + chatId + "&select=type",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String role = promote ? "admin"
                                : chat != null && "channel".equals(
                                        chat.optString("type"))
                                        ? "subscriber" : "member";
                        memberSettings(chatId, userId, role,
                                adminRightsJson(rights), null, rank, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        memberSettings(chatId, userId,
                                promote ? "admin" : "member",
                                adminRightsJson(rights), null, rank, cb);
                    }
                });
    }

    private interface RoleCallback { void onRole(String role); }

    private static void memberRole(String chatId, String userId,
                                   RoleCallback callback) {
        if (chatId == null || userId == null) {
            callback.onRole(null);
            return;
        }
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&user_id=eq." + userId + "&select=role",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        callback.onRole(row == null ? null
                                : row.optString("role", null));
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onRole(null);
                    }
                });
    }

    private static JSONObject adminRightsJson(TLRPC.TL_chatAdminRights rights) {
        JSONObject json = new JSONObject();
        if (rights == null) return json;
        try {
            json.put("change_info", rights.change_info)
                .put("post_messages", rights.post_messages)
                .put("edit_messages", rights.edit_messages)
                .put("delete_messages", rights.delete_messages)
                .put("ban_users", rights.ban_users)
                .put("invite_users", rights.invite_users)
                .put("pin_messages", rights.pin_messages)
                .put("add_admins", rights.add_admins)
                .put("anonymous", rights.anonymous)
                .put("manage_call", rights.manage_call)
                .put("other", rights.other)
                .put("manage_topics", rights.manage_topics)
                .put("post_stories", rights.post_stories)
                .put("edit_stories", rights.edit_stories)
                .put("delete_stories", rights.delete_stories)
                .put("manage_direct_messages", rights.manage_direct_messages)
                .put("manage_linked_peers", rights.manage_linked_peers);
        } catch (Exception ignored) {}
        return json;
    }

    private static void editBanned(String chatId, TLGen_InputPeer participant,
                                   TLRPC.TL_chatBannedRights rights,
                                   RequestDelegate cb) {
        // Original per-member rights screen = permission exception:
        // expand or narrow one member without admin, optional expiry
        // (until_date). Block (view_messages) stays the legacy ban;
        // until_date == -1 is the original "delete from list" action
        // (ChatUsersActivity.deletePeer) = revoke the exception.
        FlashBridge.peerIds(participant, (authorId, peerChatId, peer) -> {
            if (chatId == null || authorId == null) {
                FlashBridge.err(cb, 400, "USER_ID_INVALID");
                return;
            }
            if (rights != null && rights.until_date == -1) {
                permExceptionRpc("flash_perm_exception_revoke", chatId,
                        authorId, null, 0, cb);
                return;
            }
            if (rights != null && rights.view_messages) {
                JSONObject banned = FlashBridge.jsonFromBannedRights(rights);
                // until_date was dropped, so timed bans never expired
                // server-side; persist it (0 = forever, original).
                try { banned.put("until_date", rights.until_date); }
                catch (Exception ignored) {}
                memberSettings(chatId, authorId, null, null, banned, null, cb);
                return;
            }
            permExceptionRpc("flash_perm_exception_set", chatId, authorId,
                    FlashBridge.jsonFromBannedRights(rights),
                    rights == null ? 0 : rights.until_date, cb);
        });
    }

    private static void permExceptionRpc(String fn, String chatId,
                                         String userId, JSONObject rights,
                                         int untilDate, RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_user", userId);
            if (rights != null) {
                args.put("p_rights", rights);
                if (untilDate > 0) {
                    java.text.SimpleDateFormat fmt =
                            new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                                    java.util.Locale.US);
                    fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    args.put("p_until", fmt.format(
                            new java.util.Date(untilDate * 1000L)));
                }
            }
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Member carries an active exception or a legacy restriction. */
    private static boolean hasExceptionOrRestriction(JSONObject member) {
        JSONObject banned = member.optJSONObject("banned_rights");
        if (banned == null) return false;
        if (FlashBridge.exceptionActive(banned)) return true;
        if (banned.optBoolean("_exception", false)) {
            banned = banned.optJSONObject("_prev");
            if (banned == null) return false;
        }
        java.util.Iterator<String> keys = banned.keys();
        while (keys.hasNext()) {
            if (banned.optBoolean(keys.next(), false)) return true;
        }
        return false;
    }

    private static void editChat(String chatId, JSONObject patch, RequestDelegate cb) {
        editChat(chatId, patch, cb, false);
    }

    private static void editChat(String chatId, JSONObject patch, RequestDelegate cb,
                                 boolean boolResult) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // Save from a poisoned/blank edit screen must never persist a
        // blank overwrite (server v58 guard is the second line).
        // Description/avatar/username blank stays an explicit clear
        // from the original edit screen; title can never be blank.
        if (patch != null && patch.has("description")) {
            String description = patch.optString("description", "");
            if (description != null
                    && description.codePointCount(
                            0, description.length()) > 255) {
                FlashBridge.err(cb, 400, "ABOUT_TOO_LONG");
                return;
            }
        }
        if (patch != null && patch.has("title")) {
            String title = FlashBridge.cleanText(
                    patch.optString("title", null));
            if (title == null) {
                FlashBridge.err(cb, 400, "CHAT_TITLE_INVALID");
                FlashBridge.healChatIdentity(chatId);
                return;
            }
        }
        // One guarded server write (v38 flash_chat_settings): rights are
        // checked per field and a refusal is a real TL error. The old
        // direct update matched zero rows for every non-owner admin and
        // PostgREST still answered success, so settings reverted.
        try {
            FlashBridge.client().rpc("flash_chat_settings",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_patch", patch),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null) {
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                                return;
                            }
                            // Description save/clear: repaint the
                            // cached original ChatFull from the
                            // server-returned row so profile/edit
                            // reopen shows exactly what persisted.
                            if (patch != null
                                    && patch.has("description")) {
                                FlashBridge.applyChatAbout(
                                        FlashBridge.longId(chatId),
                                        FlashBridge.cleanText(
                                                chat.optString(
                                                        "description",
                                                        null)));
                            }
                            if (boolResult) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            } else {
                                TLGen_Updates_updates res = new TLGen_Updates_updates();
                                res.chats.add(FlashBridge.toChat(chat, 0));
                                FlashBridge.ok(cb, res);
                            }
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void editChatPhoto(String chatId, TLGen_InputChatPhoto photo,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        if (photo instanceof TLGen_InputChatPhoto_inputChatPhotoEmpty) {
            // Delete photo from the original edit screen.
            setChatPhoto(chatId, null, null, cb);
            return;
        }
        if (photo instanceof TLGen_InputChatPhoto_inputChatPhoto
                && ((TLGen_InputChatPhoto_inputChatPhoto) photo).id != null) {
            String[] ref = FlashFiles.parseReference(
                    ((TLGen_InputChatPhoto_inputChatPhoto) photo).id.file_reference);
            if (ref != null && "avatars".equals(ref[0])) {
                // Reuse an earlier chat photo from the original picker.
                setChatPhoto(chatId, ref[1], null, cb);
                return;
            }
        }
        TLGen_InputFile photoFile = photo instanceof TLGen_InputChatPhoto_inputChatUploadedPhoto
                ? ((TLGen_InputChatPhoto_inputChatUploadedPhoto) photo).file : null;
        if (photoFile == null) {
            // Video/emoji-markup-only avatars have no still image to
            // store in avatar_url yet; say so instead of faking success.
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        byte[] bytes = FlashFiles.assemble(photoFile);
        if (bytes == null || bytes.length == 0) {
            FlashBridge.err(cb, 400, "PHOTO_INVALID");
            return;
        }
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
            return;
        }
        String mime = FlashFiles.mime(photoFile.name, null);
        if (!mime.startsWith("image/")) mime = "image/jpeg";
        // ROOT CAUSE of "group/channel photo never sets": the avatars
        // bucket write policy requires the first folder to be the
        // uploader's own uid (avatars_write_own), but chat photos were
        // uploaded under "<chatId>/..." so Storage denied every upload
        // (creation and edit alike) while user photos under "<uid>/..."
        // worked. Keep the chat id as the second folder for ownership
        // checks in set_chat_photo (v38) and cleanup.
        String path = FlashFiles.newPath(me + "/chat-" + chatId,
                photoFile.name, mime);
        FlashFiles.upload("avatars", path, bytes, mime, () -> {
            FlashFiles.forget(photoFile);
            setChatPhoto(chatId, path, path, cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    /**
     * Persist avatar_url (null = remove). Preferred path is the v38
     * set_chat_photo RPC, which lets the chat owner and admins with
     * change_info edit the photo and validates the storage path. Until
     * v38 is applied the RPC is missing, so fall back to the direct
     * chats update (chat owner / platform admin under current RLS).
     * A denied write is reported as CHAT_ADMIN_REQUIRED and the just
     * uploaded file is removed again; the previous own-folder file is
     * deleted after a successful replace/remove.
     */
    private static void setChatPhoto(String chatId, String newPath,
                                     String uploadedPath, RequestDelegate cb) {
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=avatar_url",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String old = row == null ? null
                                : FlashFiles.avatarPath(
                                        row.optString("avatar_url", null));
                        setChatPhotoRpc(chatId, newPath, uploadedPath, old, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        setChatPhotoRpc(chatId, newPath, uploadedPath, null, cb);
                    }
                });
    }

    private static void setChatPhotoRpc(String chatId, String newPath,
                                        String uploadedPath, String oldPath,
                                        RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_avatar_url", newPath == null
                            ? JSONObject.NULL : newPath);
            FlashBridge.client().rpc("set_chat_photo", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() > 0) {
                                chatPhotoDone(rows.optJSONObject(0),
                                        newPath, oldPath, cb);
                            } else {
                                setChatPhotoDirect(chatId, newPath,
                                        uploadedPath, oldPath, cb);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            // RPC missing (pre-v38) or permission denied:
                            // the direct update decides under current RLS.
                            setChatPhotoDirect(chatId, newPath,
                                    uploadedPath, oldPath, cb);
                        }
                    });
        } catch (Exception e) {
            setChatPhotoDirect(chatId, newPath, uploadedPath, oldPath, cb);
        }
    }

    private static void setChatPhotoDirect(String chatId, String newPath,
                                           String uploadedPath,
                                           String oldPath,
                                           RequestDelegate cb) {
        try {
            JSONObject patch = new JSONObject().put("avatar_url",
                    newPath == null ? JSONObject.NULL : newPath);
            FlashBridge.client().update("chats", "id=eq." + chatId, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() == 0) {
                                // RLS denial (non-admin): honest error,
                                // and do not leave the upload behind.
                                if (uploadedPath != null) {
                                    FlashFiles.delete("avatars",
                                            uploadedPath);
                                }
                                FlashBridge.err(cb, 403,
                                        "CHAT_ADMIN_REQUIRED");
                                return;
                            }
                            chatPhotoDone(rows.optJSONObject(0),
                                    newPath, oldPath, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            if (uploadedPath != null) {
                                FlashFiles.delete("avatars", uploadedPath);
                            }
                            FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void chatPhotoDone(JSONObject chat, String newPath,
                                      String oldPath, RequestDelegate cb) {
        TLGen_Updates_updates res = new TLGen_Updates_updates();
        if (chat != null) res.chats.add(FlashBridge.toChat(chat, 0));
        FlashBridge.ok(cb, res);
        FlashBridge.loadDialogs(null);
        String me = FlashBridge.client().getUserId();
        if (oldPath != null && !oldPath.equals(newPath) && me != null
                && oldPath.startsWith(me + "/")) {
            FlashFiles.delete("avatars", oldPath);
        }
    }

    private static void deleteHistory(String chatId, boolean revoke,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // Original semantics (v50 flash_delete_history): revoke in a
        // direct chat deletes for both, group/channel revoke needs
        // admin, otherwise delete-for-me tombstones. The old code
        // hard-DELETEd every message row for everyone regardless of
        // the flag (and usually failed RLS, resurrecting history).
        try {
            FlashBridge.client().rpc("flash_delete_history",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_revoke", revoke),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_messages_AffectedHistory res =
                                new TLGen_messages_AffectedHistory();
                        res.pts = 1;
                        res.pts_count = rows.length() > 0
                                ? rows.optInt(0, 0) : 0;
                        res.offset = 0;
                        FlashBridge.ok(cb, res);
                        FlashBridge.loadDialogs(null);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                    }
                });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- invite links / join requests / topics / discussion ----------

    private static TLGen_ExportedChatInvite_chatInviteExported inviteExported(JSONObject row) {
        TLGen_ExportedChatInvite_chatInviteExported res = new TLGen_ExportedChatInvite_chatInviteExported();
        res.link = FlashBridge.profileLinkBase() + "+"
                + row.optString("token", "");
        res.admin_id = FlashBridge.longId(row.optString("created_by", ""));
        res.date = (int) FlashBridge.epochSeconds(row.optString("created_at", null));
        res.revoked = row.optBoolean("revoked", false);
        res.permanent = row.optBoolean("is_primary", false);
        res.request_needed = row.optBoolean("request_needed", false);
        String expire = row.optString("expire_at", "");
        if (expire != null && !expire.isEmpty() && !"null".equals(expire)) {
            res.expire_date = (int) FlashBridge.epochSeconds(expire);
            res.flags |= 1 << 1;
        }
        res.usage_limit = row.optInt("usage_limit", 0);
        if (res.usage_limit > 0) res.flags |= 1 << 2;
        res.usage = row.optInt("used_count", 0);
        if (res.usage > 0) res.flags |= 1 << 3;
        res.title = row.optString("title", "");
        if (res.title != null && !res.title.isEmpty()) res.flags |= 1 << 8;
        return res;
    }

    private static String inviteToken(String link) {
        if (link == null) return "";
        int plus = link.lastIndexOf('+');
        return plus >= 0 ? link.substring(plus + 1) : link;
    }

    private static void exportInvite(String chatId,
                                     TLMethod_messages_exportChatInvite req,
                                     RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        boolean primary = req == null || (req.expire_date == 0 && req.usage_limit == 0
                && !req.request_needed
                && (req.title == null || req.title.isEmpty()));
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_primary", primary)
                    .put("p_title", req == null || req.title == null
                            ? "" : req.title)
                    .put("p_usage_limit", req == null ? 0 : req.usage_limit)
                    .put("p_request_needed", req != null && req.request_needed);
            if (req != null && req.expire_date > 0) {
                args.put("p_expire_at", java.time.Instant.ofEpochSecond(
                        req.expire_date).toString());
            }
            FlashBridge.client().rpc("flash_invite_create", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
                            } else {
                                FlashBridge.ok(cb, inviteExported(row));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void exportedInvites(String chatId, boolean revoked,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        FlashBridge.client().select("chat_invites",
                "chat_id=eq." + chatId + "&revoked=eq." + revoked
                        + "&select=*&order=created_at.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_messages_ExportedChatInvites res =
                                new TLGen_messages_ExportedChatInvites();
                        ArrayList<String> adminIds = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            res.invites.add(inviteExported(row));
                            String admin = row.optString("created_by", "");
                            if (!admin.isEmpty() && !adminIds.contains(admin)) {
                                adminIds.add(admin);
                            }
                        }
                        res.count = res.invites.size();
                        FlashBridge.loadProfiles(adminIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        settingsError(cb, code, msg);
                    }
                });
    }

    private static void editInvite(String chatId,
                                   TLMethod_messages_editExportedChatInvite req,
                                   RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_token", inviteToken(req.link));
            if ((req.flags & 16) != 0) args.put("p_title", req.title);
            if ((req.flags & 1) != 0) {
                args.put("p_expire_at", req.expire_date > 0
                        ? java.time.Instant.ofEpochSecond(req.expire_date)
                                .toString()
                        : "1970-01-01T00:00:00Z");
            }
            if ((req.flags & 2) != 0) args.put("p_usage_limit", req.usage_limit);
            if ((req.flags & 8) != 0) {
                args.put("p_request_needed", req.request_needed);
            }
            if (req.revoked) args.put("p_revoked", true);
            FlashBridge.client().rpc("flash_invite_edit", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                            } else {
                                FlashBridge.ok(cb, inviteExported(row));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteInvite(String chatId, String link,
                                     RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_invite_edit",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_token", inviteToken(link))
                            .put("p_revoked", true),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void inviteImporters(String chatId, boolean requested,
                                        RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        String query = requested
                ? "chat_id=eq." + chatId + "&status=eq.pending&select=*"
                        + "&order=created_at.desc"
                : "chat_id=eq." + chatId + "&select=*&order=joined_at.desc";
        String table = requested ? "chat_join_requests" : "chat_members";
        FlashBridge.client().select(table, query,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_messages_ChatInviteImporters res =
                                new TLGen_messages_ChatInviteImporters();
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            TLGen_ChatInviteImporter importer =
                                    new TLGen_ChatInviteImporter();
                            importer.user_id = FlashBridge.longId(
                                    row.optString("user_id", ""));
                            importer.date = (int) FlashBridge.epochSeconds(
                                    row.optString(requested ? "created_at"
                                            : "joined_at", null));
                            importer.requested = requested;
                            res.importers.add(importer);
                            ids.add(row.optString("user_id", ""));
                        }
                        res.count = res.importers.size();
                        FlashBridge.loadProfiles(ids, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        settingsError(cb, code, msg);
                    }
                });
    }

    private static void decideJoinRequest(String chatId, String userId,
                                          boolean approved,
                                          RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId)
                    .put("p_approved", approved);
            if (userId != null) args.put("p_user", userId);
            FlashBridge.client().rpc("flash_join_request_decide", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void importInvite(String hash, RequestDelegate cb) {
        String token = inviteToken(hash == null ? "" : hash);
        try {
            FlashBridge.client().rpc("flash_invite_join",
                    new JSONObject().put("p_token", token),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String chatId = row == null ? null
                                    : row.optString("chat_id", null);
                            String status = row == null ? ""
                                    : row.optString("status", "");
                            if (chatId == null || chatId.isEmpty()) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                                return;
                            }
                            if ("requested".equals(status)) {
                                // Original join-request state: consumers
                                // (JoinGroupAlert) wait for this error to
                                // show the request-sent bulletin instead
                                // of opening the chat.
                                FlashBridge.err(cb, 400, "INVITE_REQUEST_SENT");
                                return;
                            }
                            chatUpdates(chatId, cb, true);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void checkInvite(String hash, RequestDelegate cb) {
        String token = inviteToken(hash == null ? "" : hash);
        try {
            FlashBridge.client().rpc("flash_invite_preview",
                    new JSONObject().put("p_token", token),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null) {
                                FlashBridge.err(cb, 400, "INVITE_HASH_INVALID");
                                return;
                            }
                            TLGen_ChatInvite_chatInvite res = new TLGen_ChatInvite_chatInvite();
                            res.title = chat.optString("title", "");
                            String about = chat.optString("description", "");
                            res.scam = chat.optBoolean("is_scam", false);
                            res.fake = chat.optBoolean("is_fake", false);
                            res.about = FlashBridge.scamAbout(res.scam,
                                    res.fake,
                                    about == null || "null".equals(about)
                                            ? "" : about);
                            String type = chat.optString("type", "group");
                            res.channel = !"group".equals(type)
                                    && !"direct".equals(type);
                            res.broadcast = "channel".equals(type);
                            res.megagroup = "megagroup".equals(type)
                                    || "forum".equals(type);
                            res.request_needed =
                                    chat.optBoolean("join_request", false);
                            TLRPC.TL_photo photo = FlashFiles.avatarPhoto(
                                    chat.optString("avatar_url", null));
                            res.photo = photo != null ? photo
                                    : new TLRPC.TL_photoEmpty();
                            res.participants_count =
                                    chat.optInt("participants_count", 0);
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void groupsForDiscussion(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("chat_members",
                "user_id=eq." + me + "&role=in.(owner,admin)&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("chat_id"));
                        }
                        if (ids.isEmpty()) {
                            FlashBridge.ok(cb, new TLGen_messages_Chats_chats());
                            return;
                        }
                        FlashBridge.client().select("chats",
                                "id=in.(" + String.join(",", ids) + ")"
                                        + "&type=in.(megagroup,forum,group)"
                                        + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray chats) {
                                        TLGen_messages_Chats res =
                                                new TLGen_messages_Chats_chats();
                                        for (int i = 0; i < chats.length(); i++) {
                                            JSONObject chat = chats.optJSONObject(i);
                                            if (chat != null) {
                                                res.chats.add(FlashBridge
                                                        .toChat(chat, 0));
                                            }
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int c, String m) {
                                        FlashBridge.ok(cb,
                                                new TLGen_messages_Chats_chats());
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLGen_messages_Chats_chats());
                    }
                });
    }

    private static void adminedPublicChannels(boolean forCommunityPeer,
                                              RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (forCommunityPeer) {
            // Original Add-chat-to-community list: chats I CREATED,
            // private groups included (basic groups convert on link).
            // The public-only query hid every private group/channel.
            try {
                FlashBridge.client().rpc("community_admined_chats",
                        new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                TLGen_messages_Chats res =
                                        new TLGen_messages_Chats_chats();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject chat =
                                            rows.optJSONObject(i);
                                    if (chat != null) {
                                        res.chats.add(FlashBridge.toChat(
                                                chat, chat.optInt(
                                                        "_participants_count",
                                                        0)));
                                    }
                                }
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code,
                                                          String msg) {
                                FlashCommunities.error(cb, code, msg);
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return;
        }
        FlashBridge.client().select("chats",
                "owner_id=eq." + me + "&is_public=eq.true"
                        + "&type=in.(channel,megagroup,forum)&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_messages_Chats res =
                                new TLGen_messages_Chats_chats();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject chat = rows.optJSONObject(i);
                            if (chat != null) {
                                res.chats.add(FlashBridge.toChat(chat, 0));
                            }
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLGen_messages_Chats_chats());
                    }
                });
    }

    private interface TopicIdCallback { void onTopic(String topicId); }

    /** Per-account forum view (v45): view-as-messages / tabs / sidebar. */
    private static void forumView(String chatId, Boolean viewAsMessages,
                                  Boolean tabs, Boolean sidebar,
                                  RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId);
            args.put("p_view_as_messages", viewAsMessages == null
                    ? JSONObject.NULL : viewAsMessages);
            args.put("p_tabs", tabs == null ? JSONObject.NULL : tabs);
            args.put("p_sidebar", sidebar == null ? JSONObject.NULL : sidebar);
            FlashBridge.client().rpc("flash_forum_view", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            chatUpdates(chatId, cb);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void reorderTopics(String chatId,
                                      ArrayList<Integer> order,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        // TL topic ids are root seqs (1 = General); resolve to rows.
        FlashBridge.client().select("forum_topics",
                "chat_id=eq." + chatId + "&select=id,root_seq,is_general",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<Integer, String> bySeq =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            int seq = row.optBoolean("is_general", false) ? 1
                                    : (int) row.optLong("root_seq", 0);
                            if (seq != 0) {
                                bySeq.put(seq, row.optString("id", null));
                            }
                        }
                        JSONArray ids = new JSONArray();
                        if (order != null) {
                            for (Integer id : order) {
                                String uuid = id == null ? null : bySeq.get(id);
                                if (uuid != null) ids.put(uuid);
                            }
                        }
                        try {
                            FlashBridge.client().rpc("flash_topic_reorder",
                                    new JSONObject().put("p_chat", chatId)
                                            .put("p_topics", ids),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            FlashBridge.ok(cb,
                                                    new TLGen_Updates_updates());
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            settingsError(cb, m);
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void topicUuid(String chatId, int topicId,
                                  TopicIdCallback callback) {
        // TL topic id = root service seq (1 = General), never the
        // forum_topics uuid hash the old build used.
        String filter = topicId == 1
                ? "chat_id=eq." + chatId + "&is_general=eq.true&select=id"
                : "chat_id=eq." + chatId + "&root_seq=eq." + topicId
                        + "&select=id";
        FlashBridge.client().select("forum_topics", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        callback.onTopic(row == null ? null
                                : row.optString("id", null));
                    }
                    @Override public void onError(int c, String m) {
                        callback.onTopic(null);
                    }
                });
    }

    private static TLGen_PeerNotifySettings_peerNotifySettings topicNotify(JSONObject json) {
        TLGen_PeerNotifySettings_peerNotifySettings settings =
                new TLGen_PeerNotifySettings_peerNotifySettings();
        if (json == null) return settings;
        if (json.has("show_previews")) {
            settings.show_previews = json.optBoolean("show_previews", true);
            settings.flags |= 1;
        }
        if (json.has("silent")) {
            settings.silent = json.optBoolean("silent", false);
            settings.flags |= 1 << 1;
        }
        if (json.has("mute_until")) {
            settings.mute_until = json.optInt("mute_until", 0);
            settings.flags |= 1 << 2;
        }
        return settings;
    }

    private static TLRPC.TL_forumTopic forumTopic(String chatId, JSONObject row) {
        TLRPC.TL_forumTopic topic = new TLRPC.TL_forumTopic();
        boolean general = row.optBoolean("is_general", false);
        long rootSeq = row.optLong("root_seq", 0);
        topic.id = general ? 1
                : rootSeq > 0 && rootSeq <= Integer.MAX_VALUE
                        ? (int) rootSeq
                        : FlashBridge.intId(row.optString("id", ""));
        topic.date = (int) FlashBridge.epochSeconds(
                row.optString("created_at", null));
        String title = FlashBridge.cleanText(row.optString("title", null));
        topic.title = title == null ? "" : title;
        topic.icon_color = row.optInt("icon_color", 0);
        String emoji = FlashBridge.cleanText(
                row.optString("icon_emoji_id", null));
        if (emoji != null) {
            try {
                topic.icon_emoji_id = Long.parseLong(emoji);
                topic.flags |= 1;
            } catch (Exception ignored) {}
        }
        topic.closed = row.optBoolean("closed", false);
        topic.hidden = row.optBoolean("hidden", false);
        topic.pinned = row.optBoolean("pinned", false);
        topic.pinnedOrder = row.optInt("pinned_order", 0);
        topic.my = row.has("my") ? row.optBoolean("my", false)
                : FlashBridge.client().getUserId() != null
                && FlashBridge.client().getUserId()
                        .equals(row.optString("created_by", ""));
        // Real counters/top from flash_forum_topics (v45); the old
        // shape pinned top_message to the topic id and zeroed every
        // badge, so previews and unread never moved.
        long topSeq = row.optLong("top_seq", 0);
        topic.top_message = topSeq > 0 && topSeq <= Integer.MAX_VALUE
                ? (int) topSeq : topic.id;
        topic.unread_count = row.optInt("unread_count", 0);
        topic.unread_mentions_count =
                row.optInt("unread_mentions_count", 0);
        topic.unread_reactions_count =
                row.optInt("unread_reactions_count", 0);
        topic.unread_poll_votes_count =
                row.optInt("unread_poll_votes_count", 0);
        topic.read_inbox_max_id = (int) Math.min(Integer.MAX_VALUE,
                row.optLong("read_inbox_max_id", 0));
        topic.read_outbox_max_id = (int) Math.min(Integer.MAX_VALUE,
                row.optLong("read_outbox_max_id", 0));
        topic.totalMessagesCount = row.optInt("total_count", 0);
        String rootId = FlashBridge.cleanText(
                row.optString("root_message_id", null));
        if (rootId != null && rootSeq > 0
                && rootSeq <= Integer.MAX_VALUE) {
            FlashBridge.registerTopicRoot(rootId, (int) rootSeq);
        }
        // peer/from_id/notify_settings serialize unconditionally.
        TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
        peer.channel_id = FlashBridge.longId(chatId);
        topic.peer = peer;
        TLGen_Peer_peerUser from = new TLGen_Peer_peerUser();
        String fromId = FlashBridge.cleanText(row.optString("from_id", null));
        from.user_id = FlashBridge.longId(fromId != null ? fromId
                : row.optString("created_by", ""));
        topic.from_id = from;
        topic.notify_settings = topicNotify(row.optJSONObject("notify_settings"));
        String draft = FlashBridge.cleanText(row.optString("draft_text", null));
        if (draft != null && !draft.isEmpty()) {
            TLGen_DraftMessage_draftMessage draftMessage = new TLGen_DraftMessage_draftMessage();
            draftMessage.message = draft;
            draftMessage.date = (int) (System.currentTimeMillis() / 1000);
            long draftReply = row.optLong("draft_reply_to_seq", 0);
            if (draftReply > 0 && draftReply <= Integer.MAX_VALUE) {
                TLGen_InputReplyTo_inputReplyToMessage replyTo =
                        new TLGen_InputReplyTo_inputReplyToMessage();
                replyTo.reply_to_msg_id = (int) draftReply;
                if (topic.id != 1 && draftReply != topic.id) {
                    replyTo.top_msg_id = topic.id;
                    replyTo.flags |= 1;
                }
                draftMessage.reply_to = replyTo;
                draftMessage.flags |= 1 << 4;
            }
            topic.draft = draftMessage;
        }
        return topic;
    }

    private static void forumTopics(String chatId, ArrayList<Integer> only,
                                    String query, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_forum_topics",
                    new JSONObject().put("p_chat", chatId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            buildForumTopics(chatId, rows, only, query, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v45 server: plain topic rows, no
                            // counters, rather than an error banner.
                            FlashBridge.client().select("forum_topics",
                                    "chat_id=eq." + chatId + "&select=*"
                                            + "&order=pinned.desc,"
                                            + "pinned_order.asc,created_at.asc",
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            buildForumTopics(chatId, rows,
                                                    only, query, cb);
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            settingsError(cb, c, m);
                                        }
                                    });
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void buildForumTopics(String chatId, JSONArray rows,
                                         ArrayList<Integer> only,
                                         String query, RequestDelegate cb) {
        JSONArray list = rows;
        if (rows != null && rows.length() == 1
                && rows.opt(0) instanceof JSONArray) {
            list = rows.optJSONArray(0);
        }
        TLGen_messages_ForumTopics res =
                new TLGen_messages_ForumTopics();
        Set<String> senderIds = new HashSet<>();
        ArrayList<JSONObject> topRows = new ArrayList<>();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject row = list.optJSONObject(i);
                if (row == null) continue;
                TLRPC.TL_forumTopic topic = forumTopic(chatId, row);
                if (only != null && !only.isEmpty()
                        && !only.contains(topic.id)) continue;
                if (query != null && !query.isEmpty()
                        && !topic.title.toLowerCase()
                                .contains(query.toLowerCase())) {
                    continue;
                }
                res.topics.add(topic);
                JSONObject top = row.optJSONObject("top_message");
                if (top != null) {
                    topRows.add(top);
                    String sender = FlashBridge.cleanText(
                            top.optString("sender_id", null));
                    if (sender != null) senderIds.add(sender);
                }
                String creator = FlashBridge.cleanText(
                        row.optString("created_by", null));
                if (creator != null) senderIds.add(creator);
            }
        }
        res.count = res.topics.size();
        TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
        peer.channel_id = FlashBridge.longId(chatId);
        for (JSONObject top : topRows) {
            res.messages.add(FlashBridge.toMessage(top, peer));
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            res.chats.addAll(chats);
            FlashBridge.loadProfiles(new ArrayList<>(senderIds), users -> {
                res.users.addAll(users);
                FlashBridge.ok(cb, res);
            });
        });
    }

    private static void upsertTopic(String chatId, String topicId, String title,
                                    Integer iconColor, String iconEmojiId,
                                    Boolean closed, Boolean hidden,
                                    Boolean pinned, RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        if (topicId == null && (closed != null || hidden != null
                || pinned != null)) {
            // Edit/pin of a topic this device cannot resolve: never
            // silently create a new topic instead.
            FlashBridge.err(cb, 400, "TOPIC_DELETED");
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_chat", chatId);
            if (topicId != null) args.put("p_topic", topicId);
            if (title != null) args.put("p_title", title);
            if (iconColor != null) args.put("p_icon_color", iconColor);
            if (iconEmojiId != null) args.put("p_icon_emoji_id", iconEmojiId);
            if (closed != null) args.put("p_closed", closed);
            if (hidden != null) args.put("p_hidden", hidden);
            if (pinned != null) args.put("p_pinned", pinned);
            FlashBridge.client().rpc("flash_topic_upsert", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row != null) {
                                String rootId = FlashBridge.cleanText(
                                        row.optString("root_message_id", null));
                                long rootSeq = row.optLong("root_seq", 0);
                                if (rootId != null && rootSeq > 0
                                        && rootSeq <= Integer.MAX_VALUE) {
                                    FlashBridge.registerTopicRoot(rootId,
                                            (int) rootSeq);
                                }
                            }
                            topicUpdates(chatId, cb);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Updates answer for topic create/edit/pin: chat + topic reload. */
    private static void topicUpdates(String chatId, RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        ids.add(chatId);
        FlashBridge.loadChats(ids, chats -> {
            TLGen_Updates_updates res = new TLGen_Updates_updates();
            res.chats.addAll(chats);
            TLGen_Update_updatePinnedForumTopics update =
                    new TLGen_Update_updatePinnedForumTopics();
            TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
            peer.channel_id = FlashBridge.longId(chatId);
            update.peer = peer;
            res.updates.add(update);
            res.date = (int) (System.currentTimeMillis() / 1000);
            FlashBridge.ok(cb, res);
            FlashBridge.loadDialogs(null);
        });
    }

    private static void deleteTopicHistory(String chatId, int topMsgId,
                                           RequestDelegate cb) {
        if (chatId == null || topMsgId == 0) {
            FlashBridge.err(cb, 400, "TOPIC_DELETED");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_topic_delete_history",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_topic_seq", topMsgId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLGen_messages_AffectedHistory res =
                                    new TLGen_messages_AffectedHistory();
                            res.pts = 1;
                            res.pts_count = rows.length() > 0
                                    ? rows.optInt(0, 0) : 0;
                            FlashBridge.ok(cb, res);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Thread/topic read marker (original readDiscussion). */
    private static void readDiscussion(TLGen_InputPeer peer, int msgId,
                                       int readMaxId, RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                return;
            }
            try {
                FlashBridge.client().rpc("flash_topic_read",
                        new JSONObject().put("p_chat", chatId)
                                .put("p_topic_seq", msgId)
                                .put("p_max_seq", readMaxId),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int code, String msg) {
                                // Discussion (non-topic) threads and
                                // pre-v45 servers: fall back to the
                                // global marker for that message.
                                String uuid = FlashBridge.uuidForInt(readMaxId);
                                if (uuid != null) {
                                    FlashBridge.markReadMessage(chatId, uuid);
                                }
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            }
        });
    }

    private static void topicClear(TLGen_InputPeer peer, int topMsgId,
                                   String kind, RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb,
                        new TLGen_messages_AffectedHistory());
                return;
            }
            try {
                JSONObject args = new JSONObject().put("p_chat", chatId)
                        .put("p_kind", kind);
                args.put("p_topic_seq", topMsgId == 0
                        ? JSONObject.NULL : topMsgId);
                FlashBridge.client().rpc("flash_topic_clear", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_AffectedHistory());
                                FlashBridge.loadDialogs(null);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_AffectedHistory());
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLGen_messages_AffectedHistory());
            }
        });
    }

    private static void topicUnread(TLGen_InputPeer peer, int topMsgId,
                                    String kind, int limit,
                                    RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (chatId == null) {
                FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
                return;
            }
            try {
                JSONObject args = new JSONObject().put("p_chat", chatId)
                        .put("p_kind", kind)
                        .put("p_limit", limit <= 0 ? 50 : limit);
                args.put("p_topic_seq", topMsgId == 0
                        ? JSONObject.NULL : topMsgId);
                FlashBridge.client().rpc("flash_topic_unread", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONArray list = rows;
                                if (rows.length() == 1
                                        && rows.opt(0) instanceof JSONArray) {
                                    list = rows.optJSONArray(0);
                                }
                                buildMessagesResult(list, cb);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_Messages_messages());
                            }
                        });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            }
        });
    }

    // ---------- dialogs ----------


    // ---------- full-audit 2026-12-30 helpers ----------

    /** Original archive/unarchive: folders.editPeerFolders with
     *  folder_id 1 = archive, 0 = main list. Was unhandled, so the
     *  original Archive action silently did nothing. */
    private static void editPeerFolders(
            TLMethod_folders_editPeerFolders req, RequestDelegate cb) {
        if (req.folder_peers == null || req.folder_peers.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_Updates_updates());
            return;
        }
        final int[] pending = {req.folder_peers.size()};
        final boolean[] failed = {false};
        Runnable done = () -> {
            if (--pending[0] <= 0) {
                if (failed[0]) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                } else {
                    FlashBridge.ok(cb, new TLGen_Updates_updates());
                    FlashBridge.loadDialogs(null);
                }
            }
        };
        for (TLGen_InputFolderPeer folderPeer : req.folder_peers) {
            boolean archive = folderPeer.folder_id == 1;
            FlashBridge.peerIds(folderPeer.peer, (authorId, chatId, peer) -> {
                if (chatId != null) {
                    updateMemberArchive(chatId, archive, ok -> {
                        if (!ok) failed[0] = true;
                        done.run();
                    });
                } else if (authorId != null) {
                    FlashBridge.resolveChat(folderPeer.peer,
                            new FlashBridge.ChatResolver() {
                        @Override public void onChat(String resolved,
                                                     TLGen_Peer p) {
                            updateMemberArchive(resolved, archive, ok -> {
                                if (!ok) failed[0] = true;
                                done.run();
                            });
                        }
                        @Override public void onError() {
                            failed[0] = true;
                            done.run();
                        }
                    });
                } else {
                    failed[0] = true;
                    done.run();
                }
            });
        }
    }

    private interface BoolCallback { void onResult(boolean ok); }

    private static void updateMemberArchive(String chatId, boolean archive,
                                            BoolCallback callback) {
        if (chatId == null) { callback.onResult(false); return; }
        try {
            JSONObject patch = new JSONObject()
                    .put("is_archived", archive)
                    .put("folder_id", archive ? 1 : 0);
            FlashBridge.client().update("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq."
                            + FlashBridge.client().getUserId(), patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            callback.onResult(rows.length() > 0);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onResult(false);
                        }
                    });
        } catch (Exception e) {
            callback.onResult(false);
        }
    }

    private static String savedPeerKind(TLGen_InputPeer peer) {
        if (peer == null || peer instanceof TLGen_InputPeer_inputPeerSelf) {
            return "self";
        }
        if (peer.channel_id != 0) return "channel";
        if (peer.chat_id != 0) return "chat";
        return "user";
    }

    private static String savedPeerUuid(TLGen_InputPeer peer) {
        if (peer == null || peer instanceof TLGen_InputPeer_inputPeerSelf) {
            return FlashBridge.client().getUserId();
        }
        long id = peer.channel_id != 0 ? peer.channel_id
                : peer.chat_id != 0 ? peer.chat_id : peer.user_id;
        return id == 0 ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(id);
    }

    private static void toggleSavedDialogPin(TLGen_InputDialogPeer dialogPeer,
                                             boolean pinned,
                                             RequestDelegate cb) {
        TLGen_InputPeer peer = dialogPeer instanceof TLGen_InputDialogPeer_inputDialogPeer
                ? ((TLGen_InputDialogPeer_inputDialogPeer) dialogPeer).peer : null;
        String kind = savedPeerKind(peer);
        String peerId = savedPeerUuid(peer);
        String me = FlashBridge.client().getUserId();
        if (peerId == null || me == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        if (!pinned) {
            FlashBridge.client().delete("saved_dialog_pins",
                    "owner_id=eq." + me + "&peer_kind=eq." + kind
                            + "&peer_id=eq." + peerId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return;
        }
        try {
            JSONObject row = new JSONObject()
                    .put("owner_id", me).put("peer_kind", kind)
                    .put("peer_id", peerId)
                    .put("position", (int) (System.currentTimeMillis() / 1000));
            FlashBridge.client().upsert("saved_dialog_pins",
                    "owner_id,peer_kind,peer_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void reorderPinnedSavedDialogs(
            TLMethod_messages_reorderPinnedSavedDialogs req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null || req.order == null) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        final int[] pending = {Math.max(1, req.order.size())};
        Runnable done = () -> {
            if (--pending[0] <= 0) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            }
        };
        if (req.order.isEmpty()) { done.run(); return; }
        for (int i = 0; i < req.order.size(); i++) {
            TLGen_InputDialogPeer dialogPeer = req.order.get(i);
            TLGen_InputPeer peer =
                    dialogPeer instanceof TLGen_InputDialogPeer_inputDialogPeer
                            ? ((TLGen_InputDialogPeer_inputDialogPeer) dialogPeer).peer
                            : null;
            String kind = savedPeerKind(peer);
            String peerId = savedPeerUuid(peer);
            if (peerId == null) { done.run(); continue; }
            try {
                JSONObject row = new JSONObject()
                        .put("owner_id", me).put("peer_kind", kind)
                        .put("peer_id", peerId).put("position", i);
                FlashBridge.client().upsert("saved_dialog_pins",
                        "owner_id,peer_kind,peer_id", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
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
    }

    /** Delete this peer's forwarded copies from Saved Messages
     *  (original deleteSavedHistory, max_id 0 = all). */
    private static void deleteSavedHistory(TLGen_InputPeer peer, int maxId,
                                           RequestDelegate cb) {
        FlashBridge.resolveChat(new TLGen_InputPeer_inputPeerSelf(),
                new FlashBridge.ChatResolver() {
            @Override public void onChat(String selfChatId,
                                         TLGen_Peer selfPeer) {
                if (selfChatId == null) {
                    FlashBridge.ok(cb,
                            new TLGen_messages_AffectedHistory());
                    return;
                }
                String kind = savedPeerKind(peer);
                String peerId = savedPeerUuid(peer);
                FlashBridge.client().select("messages",
                        "chat_id=eq." + selfChatId
                                + "&select=id,seq,media&limit=1000",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.ArrayList<String> ids =
                                new java.util.ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject msg = rows.optJSONObject(i);
                            if (msg == null) continue;
                            if (maxId > 0 && msg.optInt("seq", 0) > maxId) {
                                continue;
                            }
                            String key = savedSourceKey(msg);
                            boolean match = "self".equals(kind)
                                    ? "self".equals(key)
                                    : key.endsWith(":" + peerId);
                            if (match) ids.add(msg.optString("id"));
                        }
                        if (ids.isEmpty()) {
                            FlashBridge.ok(cb,
                                    new TLGen_messages_AffectedHistory());
                            return;
                        }
                        FlashBridge.client().delete("messages",
                                "id=in.(" + String.join(",", ids) + ")",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray r) {
                                TLGen_messages_AffectedHistory res =
                                        new TLGen_messages_AffectedHistory();
                                res.pts = r.length();
                                res.pts_count = r.length();
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
            }
            @Override public void onError() {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void readSavedHistory(TLGen_InputPeer peer, int maxId,
                                         RequestDelegate cb) {
        // Saved Messages is own data; marking read = advance the
        // self-chat member read marker (original bool result).
        FlashBridge.resolveChat(new TLGen_InputPeer_inputPeerSelf(),
                new FlashBridge.ChatResolver() {
            @Override public void onChat(String selfChatId,
                                         TLGen_Peer selfPeer) {
                if (selfChatId == null) {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    return;
                }
                try {
                    JSONObject patch = new JSONObject()
                            .put("last_read_seq", Math.max(0, maxId));
                    FlashBridge.client().update("chat_members",
                            "chat_id=eq." + selfChatId + "&user_id=eq."
                                    + FlashBridge.client().getUserId(),
                            patch,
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
            @Override public void onError() {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            }
        });
    }

    /** Writer for the reactions reader (applyAvailableReactions):
     *  mode all/some/none + limit + paid, via guarded settings RPC. */
    private static void setChatAvailableReactions(
            TLMethod_messages_setChatAvailableReactions req,
            RequestDelegate cb) {
        FlashBridge.peerIds(req.peer, (authorId, chatId, peer) -> {
            if (chatId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            try {
                JSONObject stored = new JSONObject();
                if (req.available_reactions
                        instanceof TLGen_ChatReactions_chatReactionsNone) {
                    stored.put("mode", "none");
                } else if (req.available_reactions
                        instanceof TLGen_ChatReactions_chatReactionsSome) {
                    stored.put("mode", "some");
                    JSONArray list = new JSONArray();
                    for (TLRPC.Reaction reaction :
                            ((TLGen_ChatReactions_chatReactionsSome)
                                    req.available_reactions).reactions) {
                        if (reaction instanceof TLRPC.TL_reactionEmoji) {
                            list.put(((TLRPC.TL_reactionEmoji) reaction)
                                    .emoticon);
                        } else if (reaction
                                instanceof TLRPC.TL_reactionCustomEmoji) {
                            list.put("custom:" + ((TLRPC
                                    .TL_reactionCustomEmoji) reaction)
                                    .document_id);
                        }
                    }
                    stored.put("reactions", list);
                } else {
                    stored.put("mode", "all");
                    stored.put("allow_custom",
                            !(req.available_reactions
                                    instanceof TLGen_ChatReactions_chatReactionsAll)
                                    || ((TLGen_ChatReactions_chatReactionsAll)
                                            req.available_reactions)
                                            .allow_custom);
                }
                JSONObject patch = new JSONObject()
                        .put("available_reactions", stored)
                        .put("reactions_limit",
                                Math.max(0, Math.min(11,
                                        req.reactions_limit)))
                        .put("paid_reactions_enabled", req.paid_enabled);
                editChat(chatId, patch, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    /** Original Recent Actions, fed by chat_admin_log triggers. */
    private static void getAdminLog(TLMethod_channels_getAdminLog req,
                                    RequestDelegate cb) {
        String chatId = req.channel == null ? null
                : FlashBridge.uuidForLong(req.channel.channel_id);
        if (chatId == null) {
            FlashBridge.ok(cb, new TLGen_channels_AdminLogResults());
            return;
        }
        int limit = req.limit <= 0 ? 50 : Math.min(100, req.limit);
        String query = "chat_id=eq." + chatId
                + "&select=*&order=id.desc&limit=" + limit
                + (req.max_id > 0 ? "&id=lt." + req.max_id : "");
        FlashBridge.client().select("chat_admin_log", query,
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                TLGen_channels_AdminLogResults res =
                        new TLGen_channels_AdminLogResults();
                java.util.Set<String> userIds = new java.util.HashSet<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    TLGen_ChannelAdminLogEvent event =
                            new TLGen_ChannelAdminLogEvent();
                    event.id = row.optLong("id", 0);
                    event.date = (int) FlashBridge.epochSeconds(
                            row.optString("created_at", null));
                    String actor = FlashBridge.cleanText(
                            row.optString("actor_id", null));
                    String target = FlashBridge.cleanText(
                            row.optString("target_id", null));
                    event.user_id = actor == null ? 0
                            : FlashBridge.longId(actor);
                    if (actor != null) userIds.add(actor);
                    if (target != null) userIds.add(target);
                    event.action = adminLogAction(row, target);
                    if (event.action != null) res.events.add(event);
                }
                if (userIds.isEmpty()) {
                    FlashBridge.ok(cb, res);
                    return;
                }
                FlashBridge.client().select("profiles",
                        "id=in.(" + String.join(",", userIds)
                                + ")&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray users) {
                        String me = FlashBridge.client().getUserId();
                        for (int i = 0; i < users.length(); i++) {
                            JSONObject user = users.optJSONObject(i);
                            if (user != null) {
                                res.users.add(FlashBridge.toUser(user,
                                        me != null && me.equals(
                                                user.optString("id"))));
                            }
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, res);
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                // Non-admin: original answers CHAT_ADMIN_REQUIRED.
                FlashBridge.err(cb, 403, "CHAT_ADMIN_REQUIRED");
            }
        });
    }

    private static TLGen_ChannelAdminLogEventAction adminLogAction(
            JSONObject row, String target) {
        String action = row.optString("action", "");
        JSONObject detail = row.optJSONObject("detail");
        if (detail == null) detail = new JSONObject();
        long targetLong = target == null ? 0 : FlashBridge.longId(target);
        try {
            switch (action) {
                case "participant_join":
                    return new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantJoin();
                case "participant_leave":
                    return new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantLeave();
                case "participant_kick":
                case "participant_toggle_ban": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantToggleBan a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantToggleBan();
                    a.prev_participant = logParticipant(target,
                            detail.optJSONObject("prev_rights"), false);
                    a.new_participant = logParticipant(target,
                            detail.optJSONObject("new_rights"), true);
                    return a;
                }
                case "participant_toggle_admin": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantToggleAdmin a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantToggleAdmin();
                    a.prev_participant = logParticipantRole(target,
                            detail.optString("prev_role", "member"),
                            detail.optJSONObject("prev_rights"));
                    a.new_participant = logParticipantRole(target,
                            detail.optString("new_role", "member"),
                            detail.optJSONObject("new_rights"));
                    return a;
                }
                case "participant_edit_rank": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantEditRank a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionParticipantEditRank();
                    a.user_id = targetLong;
                    a.prev_rank = detail.optString("prev_title", "");
                    a.new_rank = detail.optString("new_title", "");
                    return a;
                }
                case "change_title": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeTitle a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeTitle();
                    a.prev_value = detail.optString("prev_title", "");
                    a.new_value = detail.optString("new_title", "");
                    return a;
                }
                case "change_about": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeAbout a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeAbout();
                    a.prev_value = detail.optString("prev_about", "");
                    a.new_value = detail.optString("new_about", "");
                    return a;
                }
                case "change_username": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeUsername a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeUsername();
                    a.prev_value = detail.optString("prev_username", "");
                    a.new_value = detail.optString("new_username", "");
                    return a;
                }
                case "change_photo":
                    return new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangePhoto();
                case "toggle_slow_mode": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleSlowMode a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleSlowMode();
                    a.new_value = detail.optInt("slow_mode", 0);
                    return a;
                }
                case "toggle_signatures": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleSignatures a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleSignatures();
                    a.new_value = detail.optBoolean("signatures", false);
                    return a;
                }
                case "change_linked_chat":
                    return new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeLinkedChat();
                case "toggle_forum": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleForum a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleForum();
                    a.new_value = true;
                    return a;
                }
                case "toggle_autotranslation": {
                    TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleAutotranslation a =
                            new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionToggleAutotranslation();
                    a.new_value = true;
                    return a;
                }
                case "change_available_reactions":
                    return new TLGen_ChannelAdminLogEventAction_channelAdminLogEventActionChangeAvailableReactions();
                default:
                    return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static TLRPC.ChannelParticipant logParticipant(
            String userId, JSONObject bannedRights, boolean banned) {
        try {
            JSONObject member = new JSONObject()
                    .put("user_id", userId)
                    .put("role", banned ? "banned" : "member")
                    .put("banned_rights", bannedRights == null
                            ? new JSONObject() : bannedRights);
            return channelParticipantOf(member);
        } catch (Exception e) {
            TLRPC.TL_channelParticipant normal =
                    new TLRPC.TL_channelParticipant();
            normal.user_id = userId == null ? 0
                    : FlashBridge.longId(userId);
            normal.peer = peerUser(normal.user_id);
            return normal;
        }
    }

    private static TLRPC.ChannelParticipant logParticipantRole(
            String userId, String role, JSONObject adminRights) {
        try {
            JSONObject member = new JSONObject()
                    .put("user_id", userId)
                    .put("role", role)
                    .put("admin_rights", adminRights == null
                            ? new JSONObject() : adminRights);
            return channelParticipantOf(member);
        } catch (Exception e) {
            return logParticipant(userId, null, false);
        }
    }

    /** Per-post stats from real views/forwards counters. */
    private static void messageStats(String chatId, int msgId,
                                     RequestDelegate cb) {
        TLGen_stats_MessageStats res = new TLGen_stats_MessageStats();
        if (chatId == null) {
            res.views_graph = graphError();
            res.reactions_by_emotion_graph = graphError();
            FlashBridge.ok(cb, res);
            return;
        }
        FlashBridge.client().select("messages",
                "chat_id=eq." + chatId + "&seq=eq." + msgId
                        + "&select=created_at,views_count,forwards_count",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                java.util.TreeMap<Long, Long> viewsByDay =
                        new java.util.TreeMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject msg = rows.optJSONObject(i);
                    if (msg == null) continue;
                    long created = FlashBridge.epochSeconds(
                            msg.optString("created_at", null));
                    if (created > 0) {
                        long day = created - (created % 86400);
                        viewsByDay.put(day,
                                msg.optLong("views_count", 0));
                    }
                }
                res.views_graph = viewsByDay.isEmpty() ? graphError()
                        : dailyGraph(viewsByDay, "Views");
                res.reactions_by_emotion_graph = graphError();
                FlashBridge.ok(cb, res);
            }
            @Override public void onError(int code, String msg) {
                res.views_graph = graphError();
                res.reactions_by_emotion_graph = graphError();
                FlashBridge.ok(cb, res);
            }
        });
    }

    private static void toggleDialogPin(TLGen_InputDialogPeer peer, boolean pinned,
                                        RequestDelegate cb) {
        TLGen_InputPeer input = peer instanceof TLGen_InputDialogPeer_inputDialogPeer
                ? ((TLGen_InputDialogPeer_inputDialogPeer) peer).peer : null;
        FlashBridge.peerIds(input, (authorId, chatId, peerTl) -> {
            String targetChat = chatId;
            if (targetChat == null && authorId != null) {
                FlashBridge.resolveChat(input, new FlashBridge.ChatResolver() {
                    @Override public void onChat(String resolved, TLGen_Peer p) {
                        updateMemberFlag(resolved, "is_pinned", pinned, cb);
                    }
                    @Override public void onError() {
                        FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    }
                });
                return;
            }
            updateMemberFlag(targetChat, "is_pinned", pinned, cb);
        });
    }

    private static void reorderPinnedDialogs(
            TLMethod_messages_reorderPinnedDialogs req,
            RequestDelegate cb) {
        ArrayList<TLGen_InputPeer> peers = new ArrayList<>();
        if (req.order != null) {
            for (TLGen_InputDialogPeer dialogPeer : req.order) {
                TLGen_InputPeer input = inputPeerOf(dialogPeer);
                if (input != null) peers.add(input);
            }
        }
        ArrayList<String> chatIds = new ArrayList<>();
        reorderPinnedStep(peers, 0, chatIds, req.folder_id, cb);
    }

    private static void reorderPinnedStep(ArrayList<TLGen_InputPeer> peers,
            int index, ArrayList<String> chatIds, int folderId,
            RequestDelegate cb) {
        if (index >= peers.size()) {
            try {
                JSONArray ids = new JSONArray();
                for (String id : chatIds) ids.put(id);
                JSONObject args = new JSONObject()
                        .put("p_chat_ids", ids)
                        .put("p_folder_id", folderId);
                FlashBridge.client().rpc("flash_reorder_pinned", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                                FlashBridge.loadDialogs(null);
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            return;
        }
        FlashBridge.resolveChat(peers.get(index),
                new FlashBridge.ChatResolver() {
                    @Override public void onChat(String chatId,
                            TLGen_Peer peer) {
                        if (chatId != null && !chatIds.contains(chatId)) {
                            chatIds.add(chatId);
                        }
                        reorderPinnedStep(peers, index + 1, chatIds,
                                folderId, cb);
                    }
                    @Override public void onError() {
                        FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    }
                });
    }

    private static void dialogUnreadMarks(RequestDelegate cb) {
        FlashBridge.client().rpc("flash_dialog_unread_marks",
                new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        org.telegram.tgnet.Vector<TLGen_DialogPeer> res =
                                new org.telegram.tgnet.Vector<>(
                                        TLGen_DialogPeer::TLdeserialize);
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String type = row.optString("chat_type", "");
                            TLGen_DialogPeer_dialogPeer dialogPeer =
                                    new TLGen_DialogPeer_dialogPeer();
                            String other = FlashBridge.cleanText(
                                    row.optString("other_user_id", null));
                            String chatId = FlashBridge.cleanText(
                                    row.optString("chat_id", null));
                            if (other != null && ("direct".equals(type)
                                    || "saved".equals(type))) {
                                TLGen_Peer_peerUser peer =
                                        new TLGen_Peer_peerUser();
                                peer.user_id = FlashBridge.longId(other);
                                dialogPeer.peer = peer;
                            } else if (chatId != null
                                    && ("channel".equals(type)
                                            || "megagroup".equals(type)
                                            || "forum".equals(type))) {
                                TLGen_Peer_peerChannel peer =
                                        new TLGen_Peer_peerChannel();
                                peer.channel_id =
                                        FlashBridge.longId(chatId);
                                dialogPeer.peer = peer;
                            } else if (chatId != null) {
                                TLGen_Peer_peerChat peer =
                                        new TLGen_Peer_peerChat();
                                peer.chat_id = FlashBridge.longId(chatId);
                                dialogPeer.peer = peer;
                            } else {
                                continue;
                            }
                            res.objects.add(dialogPeer);
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void markDialogUnread(TLGen_InputDialogPeer peer, boolean unread,
                                         RequestDelegate cb) {
        TLGen_InputPeer input = peer instanceof TLGen_InputDialogPeer_inputDialogPeer
                ? ((TLGen_InputDialogPeer_inputDialogPeer) peer).peer : null;
        FlashBridge.peerIds(input, (authorId, chatId, peerTl) ->
                updateMemberFlag(chatId, "is_unread_marked", unread, cb));
    }

    private static void updateMemberFlag(String chatId, String column, boolean value,
                                         RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            JSONObject patch = new JSONObject().put(column, value);
            FlashBridge.client().update("chat_members",
                    "chat_id=eq." + chatId + "&user_id=eq."
                            + FlashBridge.client().getUserId(), patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // Chat folders: server columns are owner_id/title/emoji/
    // include_peers/exclude_peers/flags (+ pinned_peers/position/
    // color/title_entities/client_id). The old handler wrote
    // user_id/emoticon/rules, so every insert failed and folders
    // vanished; it also never deleted and never saved peers.
    private static JSONArray peersJson(
            java.util.List<TLGen_InputPeer> peers) {
        JSONArray out = new JSONArray();
        if (peers == null) return out;
        String me = FlashBridge.client().getUserId();
        for (TLGen_InputPeer peer : peers) {
            if (peer == null) continue;
            try {
                if (peer instanceof TLGen_InputPeer_inputPeerSelf) {
                    out.put(new JSONObject().put("kind", "self")
                            .put("id", me));
                } else if (peer instanceof TLGen_InputPeer_inputPeerChannel) {
                    String uuid = FlashBridge.uuidForLong(
                            ((TLGen_InputPeer_inputPeerChannel) peer).channel_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "channel").put("id", uuid));
                } else if (peer instanceof TLGen_InputPeer_inputPeerChat) {
                    String uuid = FlashBridge.uuidForLong(
                            ((TLGen_InputPeer_inputPeerChat) peer).chat_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "chat").put("id", uuid));
                } else if (peer instanceof TLGen_InputPeer_inputPeerUser) {
                    String uuid = FlashBridge.uuidForLong(
                            ((TLGen_InputPeer_inputPeerUser) peer).user_id);
                    if (uuid != null) out.put(new JSONObject()
                            .put("kind", "user").put("id", uuid));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static void peersFromJson(JSONArray array,
            java.util.List<TLGen_InputPeer> out) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String kind = item.optString("kind", "");
            String uuid = FlashBridge.cleanText(
                    item.optString("id", null));
            if ("self".equals(kind)) {
                out.add(new TLGen_InputPeer_inputPeerSelf());
            } else if (uuid == null) {
                continue;
            } else if ("channel".equals(kind)) {
                TLGen_InputPeer_inputPeerChannel peer =
                        new TLGen_InputPeer_inputPeerChannel();
                peer.channel_id = FlashBridge.longId(uuid);
                peer.access_hash = peer.channel_id;
                out.add(peer);
            } else if ("chat".equals(kind)) {
                TLGen_InputPeer_inputPeerChat peer = new TLGen_InputPeer_inputPeerChat();
                peer.chat_id = FlashBridge.longId(uuid);
                out.add(peer);
            } else {
                TLGen_InputPeer_inputPeerUser peer = new TLGen_InputPeer_inputPeerUser();
                peer.user_id = FlashBridge.longId(uuid);
                peer.access_hash = peer.user_id;
                out.add(peer);
            }
        }
    }

    private static void getDialogFilters(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashExtra.getSettings("settings", settings -> {
            final boolean tagsEnabled =
                    settings.optBoolean("folder_tags", false);
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=*"
                            + "&order=position.asc,created_at.asc",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    TLGen_messages_DialogFilters res =
                            new TLGen_messages_DialogFilters();
                    res.tags_enabled = tagsEnabled;
                    // ROOT FIX (2026-12-25 "ليه مش ظاهر الفولدرات
                    // فوق"): the original server always returns the
                    // default All-chats filter (id 0) first. Without
                    // it checkLoadedRemoteFilters DELETED the local
                    // default, leaving exactly one filter, and the
                    // original chat list hides the folder tabs when
                    // only one filter exists -- the created folder
                    // was saved on the server but never showed.
                    res.filters.add(new TLGen_DialogFilter_dialogFilterDefault());
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        TLGen_DialogFilter_dialogFilter filter =
                                new TLGen_DialogFilter_dialogFilter();
                        int clientId = row.optInt("client_id", 0);
                        filter.id = clientId != 0 ? clientId
                                : FlashBridge.intId(row.optString("id"));
                        if (filter.title == null) {
                            filter.title = new TLRPC.TL_textWithEntities();
                        }
                        String title = row.optString("title", "");
                        filter.title.text = title == null
                                || "null".equals(title) ? "" : title;
                        JSONArray entities =
                                row.optJSONArray("title_entities");
                        if (entities != null) {
                            for (int j = 0; j < entities.length(); j++) {
                                JSONObject entity =
                                        entities.optJSONObject(j);
                                if (entity == null) continue;
                                TLRPC.MessageEntity parsed =
                                        FlashBridge.parseEntity(entity);
                                if (parsed != null) {
                                    filter.title.entities.add(parsed);
                                }
                            }
                        }
                        String emoticon = row.optString("emoji", "");
                        filter.emoticon = emoticon == null
                                || "null".equals(emoticon) ? "" : emoticon;
                        if (!filter.emoticon.isEmpty()) {
                            filter.flags |= 1 << 25;
                        }
                        if (!row.isNull("color")) {
                            filter.color = row.optInt("color", 0);
                            filter.flags |= 1 << 27;
                        }
                        JSONObject flags = row.optJSONObject("flags");
                        if (flags != null) {
                            filter.contacts =
                                    flags.optBoolean("contacts", false);
                            filter.non_contacts =
                                    flags.optBoolean("non_contacts", false);
                            filter.groups =
                                    flags.optBoolean("groups", false);
                            filter.broadcasts =
                                    flags.optBoolean("broadcasts", false);
                            filter.bots = flags.optBoolean("bots", false);
                            filter.exclude_muted =
                                    flags.optBoolean("exclude_muted", false);
                            filter.exclude_read =
                                    flags.optBoolean("exclude_read", false);
                            filter.exclude_archived = flags.optBoolean(
                                    "exclude_archived", false);
                            filter.title_noanimate = flags.optBoolean(
                                    "title_noanimate", false);
                        }
                        peersFromJson(row.optJSONArray("pinned_peers"),
                                filter.pinned_peers);
                        peersFromJson(row.optJSONArray("include_peers"),
                                filter.include_peers);
                        peersFromJson(row.optJSONArray("exclude_peers"),
                                filter.exclude_peers);
                        res.filters.add(filter);
                    }
                    FlashBridge.ok(cb, res);
                }
                @Override public void onError(int code, String msg) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        });
    }

    /** Persist folder tab order (position per client_id; id 0 is the
     *  default All-chats tab and has no server row). Was unhandled:
     *  reordering tabs silently reverted on reopen. */
    private static void updateDialogFiltersOrder(
            TLMethod_messages_updateDialogFiltersOrder req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_REQUIRED");
            return;
        }
        FlashBridge.client().select("chat_folders",
                "owner_id=eq." + me + "&select=id,client_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                java.util.Map<Integer, String> byClientId =
                        new java.util.HashMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    int clientId = row.optInt("client_id", 0);
                    int id = clientId != 0 ? clientId
                            : FlashBridge.intId(row.optString("id"));
                    byClientId.put(id, row.optString("id"));
                }
                java.util.concurrent.atomic.AtomicInteger pending =
                        new java.util.concurrent.atomic.AtomicInteger(0);
                Runnable done = () -> {
                    if (pending.decrementAndGet() <= 0) {
                        FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        FlashBridge.pushDialogFiltersUpdate();
                    }
                };
                int position = 0;
                for (Integer filterId : req.order) {
                    if (filterId == null || filterId == 0) continue;
                    String rowId = byClientId.get(filterId);
                    if (rowId == null) continue;
                    pending.incrementAndGet();
                    try {
                        FlashBridge.client().update("chat_folders",
                                "id=eq." + rowId + "&owner_id=eq." + me,
                                new JSONObject().put("position", position),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray r) { done.run(); }
                                    @Override public void onError(
                                            int c, String m) { done.run(); }
                                });
                    } catch (Exception e) {
                        done.run();
                    }
                    position++;
                }
                if (pending.get() == 0) {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                }
            }
            @Override public void onError(int c, String m) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void updateDialogFilter(
            TLMethod_messages_updateDialogFilter req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_REQUIRED");
            return;
        }
        // Delete: filter == null with the folder id.
        if (req.filter == null) {
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=id,client_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    String target = null;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        int clientId = row.optInt("client_id", 0);
                        int id = clientId != 0 ? clientId
                                : FlashBridge.intId(row.optString("id"));
                        if (id == req.id) {
                            target = row.optString("id");
                            break;
                        }
                    }
                    if (target == null) {
                        FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        return;
                    }
                    FlashBridge.client().delete("chat_folders",
                            "id=eq." + target + "&owner_id=eq." + me,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            FlashBridge.pushDialogFiltersUpdate();
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return;
        }
        try {
            // req.filter is the TLGen_DialogFilter parent; every
            // field read below is shared except emoticon, which
            // only the dialogFilter/dialogFilterChatlist
            // constructors carry.
            TLGen_DialogFilter f = req.filter;
            if (f instanceof TLGen_DialogFilter_dialogFilterDefault) {
                // No folder data to save; never overwrite a row
                // with the parent's empty shared defaults.
                FlashBridge.err(cb, 400, "FILTER_ID_INVALID");
                return;
            }
            String emoticon = f instanceof TLGen_DialogFilter_dialogFilter
                    ? ((TLGen_DialogFilter_dialogFilter) f).emoticon
                    : f instanceof TLGen_DialogFilter_dialogFilterChatlist
                    ? ((TLGen_DialogFilter_dialogFilterChatlist) f).emoticon
                    : null;
            JSONObject flags = new JSONObject()
                    .put("contacts", f.contacts)
                    .put("non_contacts", f.non_contacts)
                    .put("groups", f.groups)
                    .put("broadcasts", f.broadcasts)
                    .put("bots", f.bots)
                    .put("exclude_muted", f.exclude_muted)
                    .put("exclude_read", f.exclude_read)
                    .put("exclude_archived", f.exclude_archived)
                    .put("title_noanimate", f.title_noanimate);
            int clientId = req.id != 0 ? req.id : f.id;
            JSONObject row = new JSONObject()
                    .put("owner_id", me)
                    .put("title", f.title == null || f.title.text == null
                            ? "" : f.title.text)
                    .put("emoji", emoticon == null ? "" : emoticon)
                    .put("flags", flags)
                    .put("include_peers", peersJson(f.include_peers))
                    .put("exclude_peers", peersJson(f.exclude_peers))
                    .put("pinned_peers", peersJson(f.pinned_peers))
                    .put("title_entities", f.title == null
                            ? new JSONArray()
                            : FlashBridge.entitiesJson(f.title.entities));
            if (clientId != 0) row.put("client_id", clientId);
            if ((f.flags & (1 << 27)) != 0) row.put("color", f.color);
            // Update the existing row when the id is known, else
            // insert a new folder at the end.
            FlashBridge.client().select("chat_folders",
                    "owner_id=eq." + me + "&select=id,client_id,position"
                            + "&order=position.desc&limit=50",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    String target = null;
                    int maxPosition = -1;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject existing = rows.optJSONObject(i);
                        if (existing == null) continue;
                        maxPosition = Math.max(maxPosition,
                                existing.optInt("position", 0));
                        int existingClient =
                                existing.optInt("client_id", 0);
                        int existingId = existingClient != 0
                                ? existingClient : FlashBridge.intId(
                                        existing.optString("id"));
                        if (clientId != 0 && existingId == clientId) {
                            target = existing.optString("id");
                        }
                    }
                    FlashSupabaseClient.Callback<JSONArray> done =
                            new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            FlashBridge.pushDialogFiltersUpdate();
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    };
                    try {
                        if (target != null) {
                            FlashBridge.client().update("chat_folders",
                                    "id=eq." + target
                                            + "&owner_id=eq." + me,
                                    row, done);
                        } else {
                            if (clientId == 0) {
                                // Stable nonzero id so the folder the
                                // user just created keeps its identity
                                // on reload/reorder (hash-of-uuid
                                // changed it under the open screen).
                                int generated = (int) (System
                                        .currentTimeMillis() & 0x3fffffff);
                                if (generated == 0) generated = 1;
                                try { row.put("client_id", generated); }
                                catch (Exception ignored) {}
                            }
                            row.put("position", maxPosition + 1);
                            FlashBridge.client().insert("chat_folders",
                                    row, done);
                        }
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void saveDraft(TLGen_InputPeer peer, String message,
                                  TLGen_InputReplyTo replyTo,
                                  RequestDelegate cb) {
        // peerIds gives chatId=null for user peers, so private/Saved drafts
        // were silently dropped. Resolve (creating the direct chat if this
        // is the first interaction) and store on my member row; the server
        // dialog list surfaces a direct chat with a draft even before the
        // first message (v29).
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLGen_Peer peerTl) {
                // Topic draft (v45): precise per-topic row so a draft
                // in topic A does not surface in topic B / General.
                if ("forum".equals(FlashBridge.chatTypeOf(chatId))) {
                    int hint = 0;
                    Integer replySeq = null;
                    if (replyTo != null
                            && FlashBridge.replyTopMsgId(replyTo) != 0) {
                        hint = FlashBridge.replyTopMsgId(replyTo);
                        replySeq = replyTo.reply_to_msg_id;
                    } else if (replyTo != null) {
                        hint = replyTo.reply_to_msg_id;
                    }
                    try {
                        JSONObject args = new JSONObject()
                                .put("p_chat", chatId)
                                .put("p_text", message == null ? "" : message);
                        args.put("p_topic_seq", hint == 0
                                ? JSONObject.NULL : hint);
                        args.put("p_reply_to_seq", replySeq == null
                                ? JSONObject.NULL : replySeq);
                        FlashBridge.client().rpc("flash_topic_draft", args,
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {}
                                    @Override public void onError(
                                            int code, String msg) {}
                                });
                    } catch (Exception ignored) {}
                }
                try {
                    JSONObject patch = new JSONObject()
                            .put("draft_text", message == null ? "" : message);
                    FlashBridge.client().update("chat_members",
                            "chat_id=eq." + chatId + "&user_id=eq."
                                    + FlashBridge.client().getUserId(), patch,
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
            @Override public void onError() {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            }
        });
    }

    // ---------- messages ----------

    private static void forwardMessages(TLMethod_messages_forwardMessages req,
                                        RequestDelegate cb) {
        forwardMessages(req, cb, 0);
    }

    private static void forwardMessages(TLMethod_messages_forwardMessages req,
                                        RequestDelegate cb, int attempt) {
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_Updates_updates());
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        for (Integer id : req.id) {
            String uuid = FlashBridge.uuidForInt(id);
            if (uuid != null) ids.add(uuid);
        }
        // Any unmapped id fails the whole forward BEFORE anything
        // is sent: forwarding the mapped subset and acking success
        // left the other pending bubbles clock/red forever with no
        // updateMessageID, and a user retry duplicated the subset
        // when its random_id list entry was missing.
        if (ids.size() != req.id.size()) {
            // Unmapped seq is usually a cold id map (search /
            // notification entry before history landed), not a
            // deleted message: park-retry while dialogs/history
            // populate the mapping, then answer the permanent
            // error. Immediate MSG_ID_INVALID red-failed forwards
            // that would have worked seconds later.
            if (attempt < 6) {
                FlashGuard.delayed("forward-idmap", 3_000,
                        () -> forwardMessages(req, cb, attempt + 1));
            } else {
                FlashBridge.err(cb, 400, "MSG_ID_INVALID");
            }
            return;
        }
        FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.resolveChat(req.to_peer,
                                new FlashBridge.ChatResolver() {
                                    @Override public void onChat(String chatId,
                                                                 TLGen_Peer peer) {
                                        if (rows.length() == 0) {
                                            FlashBridge.ok(cb,
                                                    new TLGen_Updates_updates());
                                            return;
                                        }
                                        // Disable Sharing (v55): never
                                        // start a forward out of a
                                        // restricted chat, including
                                        // drop_author (forward without
                                        // author) which strips the
                                        // forward marker. The server
                                        // trigger is the backstop; this
                                        // keeps the original error and
                                        // sends nothing at all instead
                                        // of a partial album.
                                        java.util.Set<String> sourceChats =
                                                new java.util.HashSet<>();
                                        for (int i = 0; i < rows.length(); i++) {
                                            JSONObject row = rows.optJSONObject(i);
                                            String src = row == null ? null
                                                    : FlashBridge.cleanText(
                                                            row.optString("chat_id", null));
                                            if (src != null && !src.equals(chatId)) {
                                                sourceChats.add(src);
                                            }
                                        }
                                        for (String src : sourceChats) {
                                            if (FlashBridge.isNoForwardsChat(src)) {
                                                FlashBridge.err(cb, 403,
                                                        "CHAT_FORWARDS_RESTRICTED");
                                                return;
                                            }
                                        }
                                        if (!sourceChats.isEmpty()) {
                                            // Cache may be cold (search /
                                            // shared media entry): verify
                                            // against the server rows
                                            // before sending anything.
                                            FlashBridge.client().select("chats",
                                                    "id=in.(" + String.join(",", sourceChats)
                                                            + ")&select=id,noforwards",
                                                new FlashSupabaseClient.Callback<JSONArray>() {
                                                    @Override public void onSuccess(JSONArray chats) {
                                                        for (int i = 0; i < chats.length(); i++) {
                                                            JSONObject row = chats.optJSONObject(i);
                                                            FlashBridge.noteNoForwards(row);
                                                            if (row != null && row.optBoolean("noforwards", false)) {
                                                                FlashBridge.err(cb, 403,
                                                                        "CHAT_FORWARDS_RESTRICTED");
                                                                return;
                                                            }
                                                        }
                                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                                    }
                                                    @Override public void onError(int code, String msg) {
                                                        // Server trigger still
                                                        // enforces; do not block
                                                        // a legitimate forward
                                                        // on a read failure.
                                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                                    }
                                                });
                                            return;
                                        }
                                        forwardRows(req, rows, ids, chatId, peer, cb);
                                    }
                                    @Override public void onError() {
                                        FlashBridge.err(cb, 400,
                                                "PEER_ID_INVALID");
                                    }
                                    @Override public void onError(
                                            int code, String msg) {
                                        FlashBridge.errResolve(cb, code,
                                                msg);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        if (FlashBridge.isTransientSendFailure(
                                code, msg)) {
                            // Source-row select blip: park-retry
                            // the whole forward (nothing sent yet,
                            // per-item random_id dedups on retry).
                            FlashGuard.delayed("forward-source",
                                    5_000, () -> forwardMessages(req,
                                            cb, attempt + 1));
                        } else {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                });
    }

    /** Forward body split out for the Disable Sharing pre-check above;
     *  behaviour is the previous inline loop unchanged. */
    private static void forwardRows(TLMethod_messages_forwardMessages req,
                                    JSONArray rows, ArrayList<String> ids,
                                    String chatId, TLGen_Peer peer,
                                    RequestDelegate cb) {
                                        {
                                        // Send in the REQUESTED order:
                                        // select id=in.(...) returns
                                        // rows in storage order, so a
                                        // forwarded album / multi-select
                                        // arrived scrambled. The per-chat
                                        // FIFO preserves this loop order.
                                        java.util.List<JSONObject> orderedRows =
                                                new ArrayList<>();
                                        for (String wantedId : ids) {
                                            for (int r = 0;
                                                    r < rows.length(); r++) {
                                                JSONObject candidate =
                                                        rows.optJSONObject(r);
                                                if (candidate != null
                                                        && wantedId.equals(
                                                                candidate
                                                                        .optString(
                                                                                "id"))) {
                                                    orderedRows.add(
                                                            candidate);
                                                    break;
                                                }
                                            }
                                        }
                                        if (orderedRows.size()
                                                != ids.size()) {
                                            FlashBridge.err(cb, 400,
                                                    "MSG_ID_INVALID");
                                            return;
                                        }
                                        // Preserve album grouping when
                                        // forwarding several grouped items.
                                        java.util.Map<String, String> groupedMap =
                                                new java.util.HashMap<>();
                                        final int[] remaining =
                                                {orderedRows.size()};
                                        final TLGen_Updates_updates combined =
                                                new TLGen_Updates_updates();
                                        final TLRPC.TL_error[] firstError =
                                                {null};
                                        for (int i = 0;
                                                i < orderedRows.size();
                                                i++) {
                                            JSONObject original =
                                                    orderedRows.get(i);
                                            long forwardRandomId = 0;
                                            if (original != null
                                                    && req.random_id != null) {
                                                int idx = ids.indexOf(
                                                        original.optString("id"));
                                                if (idx >= 0
                                                        && idx < req.random_id.size()
                                                        && req.random_id.get(idx)
                                                                != null) {
                                                    forwardRandomId =
                                                            req.random_id.get(idx);
                                                }
                                            }
                                            final long randomId =
                                                    forwardRandomId;
                                            if (original == null) {
                                                if (--remaining[0] == 0) {
                                                    FlashBridge.ok(cb, combined);
                                                }
                                                continue;
                                            }
                                            JSONObject media;
                                            try {
                                                JSONObject source =
                                                        original.optJSONObject(
                                                                "media");
                                                media = source == null
                                                        ? new JSONObject()
                                                        : new JSONObject(
                                                                source.toString());
                                            } catch (Exception e) {
                                                media = new JSONObject();
                                            }
                                            String kind = media.optString(
                                                    "kind",
                                                    original.optString(
                                                            "kind", "text"));
                                            // A forwarded poll/checklist is
                                            // a fresh copy: no votes, no
                                            // completions, no poll row id.
                                            media.remove("poll_id");
                                            media.remove("votes");
                                            media.remove("chosen");
                                            media.remove("completions");
                                            media.remove("quote");
                                            if (!req.drop_author) {
                                                try {
                                                    JSONObject forward =
                                                            new JSONObject();
                                                    String sender =
                                                            FlashBridge.cleanText(
                                                                    original.optString(
                                                                            "sender_id",
                                                                            null));
                                                    String fromChat =
                                                            original.optString(
                                                                    "chat_id",
                                                                    "");
                                                    String fromType =
                                                            FlashBridge.chatTypeOf(
                                                                    fromChat);
                                                    if ("channel".equals(fromType)
                                                            || "megagroup".equals(
                                                                    fromType)
                                                            || "forum".equals(
                                                                    fromType)) {
                                                        forward.put("from_chat",
                                                                fromChat)
                                                                .put("from_chat_type",
                                                                        fromType)
                                                                .put("channel_post",
                                                                        (int) original.optLong(
                                                                                "seq",
                                                                                0));
                                                        // Original forward
                                                        // header signature:
                                                        // only when the
                                                        // source channel
                                                        // signs messages.
                                                        if ("channel".equals(fromType)
                                                                && FlashBridge.signaturesEnabled(fromChat)
                                                                && sender != null) {
                                                            String author = FlashBridge.signatureAuthorName(sender);
                                                            if (author != null) {
                                                                forward.put("post_author", author);
                                                            }
                                                        }
                                                    } else if (sender != null) {
                                                        forward.put("from_user",
                                                                sender);
                                                    }
                                                    forward.put("date",
                                                            (int) FlashBridge.epochSeconds(
                                                                    original.optString(
                                                                            "created_at",
                                                                            null)))
                                                            .put("from_message",
                                                                    original.optString(
                                                                            "id", ""))
                                                            .put("saved_from_chat",
                                                                    fromChat)
                                                            .put("saved_from_chat_type",
                                                                    fromType == null
                                                                            ? "group"
                                                                            : fromType)
                                                            .put("saved_from_msg_id",
                                                                    (int) original.optLong(
                                                                            "seq",
                                                                            0));
                                                    media.put("forward", forward);
                                                } catch (Exception ignored) {}
                                            } else {
                                                media.remove("forward");
                                                // Drop-author: keep only
                                                // the source marker so
                                                // forwarding a long post
                                                // stays free server-side
                                                // (no header is built
                                                // from this key).
                                                try {
                                                    media.put(
                                                            "forward_source",
                                                            original.optString(
                                                                    "id", ""));
                                                } catch (Exception ignored) {}
                                            }
                                            String grouped = null;
                                            String sourceGrouped =
                                                    original.optString(
                                                            "grouped_id", "");
                                            if (sourceGrouped != null
                                                    && !sourceGrouped.isEmpty()
                                                    && !"null".equals(
                                                            sourceGrouped)
                                                    && orderedRows.size() > 1) {
                                                grouped = groupedMap.get(
                                                        sourceGrouped);
                                                if (grouped == null) {
                                                    grouped = String.valueOf(
                                                            Math.abs(new java.util.Random()
                                                                    .nextLong()));
                                                    groupedMap.put(
                                                            sourceGrouped,
                                                            grouped);
                                                }
                                            }
                                            ArrayList<TLRPC.MessageEntity> entities =
                                                    null;
                                            JSONArray storedEntities =
                                                    original.optJSONArray(
                                                            "entities");
                                            // drop_media_captions empties
                                            // the caption below; entities
                                            // for a text message are kept
                                            // (caption == text there).
                                            // A rich body is not a
                                            // caption: dropping it
                                            // emptied the flat text
                                            // (preview/search) while
                                            // the blocks travelled.
                                            boolean dropCaption =
                                                    req.drop_media_captions
                                                            && !"text".equals(
                                                                    kind)
                                                            && !"rich".equals(
                                                                    kind);
                                            if (storedEntities != null
                                                    && !dropCaption) {
                                                entities = new ArrayList<>();
                                                for (int j = 0;
                                                     j < storedEntities.length();
                                                     j++) {
                                                    TLRPC.MessageEntity parsed =
                                                            FlashBridge.parseEntity(
                                                                    storedEntities.optJSONObject(j));
                                                    if (parsed != null) {
                                                        entities.add(parsed);
                                                    }
                                                }
                                            }
                                            String caption = dropCaption
                                                    ? ""
                                                    : original.optString(
                                                            "text", "");
                                            TLGen_InputReplyTo forwardReply =
                                                    req.reply_to;
                                            if (forwardReply == null
                                                    && req.top_msg_id != 0) {
                                                // Forward into a topic:
                                                // top_msg_id is the topic
                                                // root seq (v45).
                                                TLGen_InputReplyTo_inputReplyToMessage
                                                        topicReply =
                                                        new TLGen_InputReplyTo_inputReplyToMessage();
                                                topicReply.reply_to_msg_id =
                                                        req.top_msg_id;
                                                topicReply.top_msg_id =
                                                        req.top_msg_id;
                                                topicReply.flags |= 1;
                                                forwardReply = topicReply;
                                            }
                                            FlashBridge.sendToChat(chatId, peer,
                                                    caption, kind, media,
                                                    forwardReply, entities,
                                                    req.silent,
                                                    req.schedule_date, grouped,
                                                    randomId, req.effect,
                                                    (response, error) -> {
                                                        if (error != null
                                                                && firstError[0]
                                                                        == null) {
                                                            firstError[0] = error;
                                                        }
                                                        if (response instanceof
                                                                TLGen_Updates_updates) {
                                                            TLGen_Updates_updates part =
                                                                    (TLGen_Updates_updates)
                                                                            response;
                                                            synchronized (combined) {
                                                                combined.updates
                                                                        .addAll(part.updates);
                                                                combined.users
                                                                        .addAll(part.users);
                                                                combined.chats
                                                                        .addAll(part.chats);
                                                                combined.date =
                                                                        Math.max(
                                                                                combined.date,
                                                                                part.date);
                                                            }
                                                        }
                                                        if (--remaining[0] == 0) {
                                                            if (firstError[0]
                                                                    != null
                                                                    && combined
                                                                            .updates
                                                                            .isEmpty()) {
                                                                FlashBridge.err(
                                                                        cb,
                                                                        firstError[0].code,
                                                                        firstError[0].text);
                                                            } else {
                                                                FlashBridge.ok(cb,
                                                                        combined);
                                                            }
                                                        }
                                                    });
                                        }
                                        }
    }

    private interface AlbumUploadCallback {
        void onUploaded(String chatId, TLGen_Peer peer, JSONObject media,
                        String kind, boolean peerError);
    }

    /** Resolve + upload one album item without sending it, so the
     *  album sender can start every send in original order. */
    private static void uploadAlbumItem(TLGen_InputPeer peer,
                                        TLRPC.InputMedia media,
                                        AlbumUploadCallback cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLGen_Peer peerTl) {
                FlashBridge.uploadInputMedia(media, "media",
                        chatId + "/" + FlashBridge.client().getUserId(),
                        (mediaJson, kind) -> cb.onUploaded(chatId, peerTl,
                                mediaJson, kind, false));
            }
            @Override public void onError() {
                cb.onUploaded(null, null, null, null, true);
            }
            @Override public void onError(int code, String msg) {
                if (FlashBridge.isTransientSendFailure(code, msg)) {
                    // Park-retry the resolve: reporting peerError
                    // here turned a select/session blip into a
                    // permanent PEER_ID_INVALID album failure.
                    FlashGuard.delayed("album-resolve", 5_000,
                            () -> uploadAlbumItem(peer, media, cb));
                } else {
                    cb.onUploaded(null, null, null, null, true);
                }
            }
        });
    }

    private static void sendMedia(TLGen_InputPeer peer, TLRPC.InputMedia media,
                                  String caption, TLGen_InputReplyTo replyTo,
                                  ArrayList<TLRPC.MessageEntity> entities,
                                  boolean silent, int scheduleDate, String grouped,
                                  long randomId, long effect,
                                  boolean invertMedia,
                                  String beforeAfterPath,
                                  RequestDelegate cb) {
        FlashBridge.resolveChat(peer, new FlashBridge.ChatResolver() {
            @Override public void onChat(String chatId, TLGen_Peer peerTl) {
                // Storage RLS media_member_write requires
                // media/<chat_id>/<uid>/<file>; uploading to
                // media/<chat_id>/<file> was denied for EVERY
                // photo/video/file/voice (Saved Messages included):
                // red exclamation, nothing stored, media bucket empty.
                FlashBridge.uploadInputMedia(media, "media",
                        chatId + "/" + FlashBridge.client().getUserId(),
                        (mediaJson, kind) -> {
                            if (mediaJson == null) {
                                FlashBridge.err(cb, 400, "MEDIA_INVALID");
                                return;
                            }
                            if (invertMedia) {
                                try {
                                    mediaJson.put("invert_media", true);
                                } catch (Exception ignored) {}
                            }
                            if (beforeAfterPath != null
                                    && !beforeAfterPath.isEmpty()) {
                                // Before/After: upload the after photo,
                                // then ONE send with media.after_photo.
                                FlashBridge.uploadBeforeAfterAfter(
                                        beforeAfterPath, chatId, after -> {
                                    if (after == null) {
                                        FlashBridge.err(cb, 400,
                                                "MEDIA_INVALID");
                                        return;
                                    }
                                    try {
                                        mediaJson.put("after_photo", after);
                                        mediaJson.put("before_after", true);
                                    } catch (Exception ignored) {}
                                    FlashBridge.sendToChat(chatId, peerTl,
                                            caption, kind, mediaJson, replyTo,
                                            entities, silent, scheduleDate,
                                            null, randomId, effect, cb);
                                });
                                return;
                            }
                            FlashBridge.sendToChat(chatId, peerTl, caption, kind,
                                    mediaJson, replyTo, entities, silent,
                                    scheduleDate, grouped, randomId, effect,
                                    cb);
                        });
            }
            @Override public void onError() {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.errResolve(cb, code, msg);
            }
        });
    }

    private static String searchKindFilter(TLGen_MessagesFilter filter) {
        if (filter == null
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterEmpty) {
            return "";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotos
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterChatPhotos) {
            return "&kind=eq.photo"
                    + "&media->>kind=not.in.(sticker,custom_emoji,gif)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVideo) {
            return "&kind=eq.video";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotoVideo) {
            return "&kind=in.(photo,video)";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideoDocuments) {
            return "&kind=in.(photo,video,file)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterDocument) {
            // Files tab: documents only, never stickers/GIFs that
            // were mistyped as file/photo/video.
            return "&kind=eq.file"
                    + "&media->>kind=not.in.(sticker,custom_emoji,gif)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGif) {
            // GIF tab/search: canonical kind, media kind, or gif
            // mime (heals rows stored as file/video/photo).
            return "&or=(kind.eq.gif,media->>kind.eq.gif,"
                    + "media->>mime.eq.image/gif)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVoice
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVoice) {
            return "&kind=in.(voice,video_note)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVideo) {
            return "&kind=eq.video_note";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMusic) {
            // Songs stored as generic files (kind=file, audio mime)
            // belong in the Music tab and the player playlist too;
            // voice notes (kind=voice, audio mime) never do.
            return "&or=(kind.eq.audio,media->>kind.eq.audio,"
                    + "and(kind.eq.file,media->>mime.like.audio*))";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGeo) {
            return "&kind=eq.location";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterContacts) {
            return "&kind=eq.contact";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPoll) {
            return "&kind=eq.poll";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterUrl) {
            // A link needs a scheme or www host. The old
            // text~%http% match counted BotFather's "access the
            // HTTP API" token messages as links: a Links tab
            // whose rows carry no URL entity/webpage, rendered
            // as skeleton/blank instead of a link cell
            // (2026-12-31 video). Keep in step with the links
            // count in flash_chat_media_counts (migration in
            // the stage folder).
            return "&or=(text.ilike.*://*,text.ilike.*www.*)";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhoneCalls) {
            return "&kind=eq.call";
        }
        // Pinned is handled by searchPinnedMessages before this point.
        // Any other unhandled filter must match NOTHING: returning ""
        // here is what made the pinned bar/list contain every message
        // in the chat (the original loadPinnedMessages searches with
        // TL_inputMessagesFilterPinned and an empty query).
        return "&kind=eq.__flash_no_match__";
    }

    private static void searchMessages(TLGen_InputPeer peer, String query,
                                       int limit, int topMsgId,
                                       TLGen_MessagesFilter filter,
                                       int offsetId, int addOffset,
                                       int maxId, int minId,
                                       ArrayList<String> savedReactions,
                                       TLGen_InputPeer fromId,
                                       int minDate, int maxDate,
                                       TLGen_InputPeer savedPeer,
                                       RequestDelegate cb) {
        String q = query == null ? "" : query.trim();
        boolean filtered = filter != null
                && !(filter instanceof TLGen_MessagesFilter_inputMessagesFilterEmpty);
        boolean tagged = savedReactions != null
                && !savedReactions.isEmpty();
        if (q.isEmpty() && !filtered && topMsgId == 0 && !tagged
                && savedPeer == null) {
            FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            return;
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMyMentions
                && peer != null) {
            topicUnread(peer, topMsgId, "mentions", limit, cb);
            return;
        }
        if (peer != null && (peer.user_id != 0 || peer.chat_id != 0
                || peer.channel_id != 0)) {
            // In-chat search must stay in that chat; the old code
            // searched every chat and leaked other chats' results.
            // top_msg_id scopes it to one topic (shared media / search
            // inside a topic); ignoring it leaked other topics.
            // Read-only: search must never park behind the
            // send-path create_direct_chat/bot_open_chat RPCs
            // (no deadline) or mint a direct chat just to count
            // its media. Unresolved = original empty result.
            FlashBridge.resolveChatReadOnly(peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatId,
                                             TLGen_Peer peerTl) {
                    searchMessagesIn(chatId, q, limit, topMsgId, filter,
                            offsetId, addOffset, maxId, minId,
                            savedReactions, fromId, minDate, maxDate,
                            savedPeer, cb);
                }
                @Override public void onError() {
                    FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
                }
            });
            return;
        }
        searchMessagesIn(null, q, limit, 0, filter, offsetId,
                addOffset, maxId, minId, savedReactions, fromId,
                minDate, maxDate, savedPeer, cb);
    }

    /**
     * Original pinned bar/list (MediaDataController.loadPinnedMessages:
     * messages.search with TL_inputMessagesFilterPinned, offset_id =
     * oldest pinned seq already loaded). Only rows in pinned_messages
     * for this chat, newest first, with the real total count so the
     * original storage replaces the poisoned all-messages pinned cache
     * on the first load (maxId=0 deletes chat_pinned_v2 first).
     */
    private static void searchPinnedMessages(String chatId, int limit,
                                             int offsetId,
                                             RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            return;
        }
        int pageLimit = limit > 0 ? Math.min(limit, 100) : 40;
        FlashBridge.client().select("pinned_messages",
                "chat_id=eq." + chatId
                        + "&select=message_id,pinned_at"
                        + "&order=pinned_at.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray pins) {
                ArrayList<String> ids = new ArrayList<>();
                for (int i = 0; i < pins.length(); i++) {
                    JSONObject pin = pins.optJSONObject(i);
                    String id = pin == null ? null : FlashBridge.cleanText(
                            pin.optString("message_id", null));
                    if (id != null && !ids.contains(id)) ids.add(id);
                }
                int total = ids.size();
                if (ids.isEmpty()) {
                    TLGen_messages_Messages empty =
                            new TLGen_messages_Messages_messages();
                    empty.count = 0;
                    FlashBridge.ok(cb, empty);
                    return;
                }
                String query = "id=in.(" + String.join(",", ids) + ")"
                        + "&chat_id=eq." + chatId
                        + "&deleted_at=is.null"
                        + (offsetId > 0 ? "&seq=lt." + offsetId : "")
                        + "&select=*&order=seq.desc&limit=" + pageLimit;
                FlashBridge.client().select("messages", query,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                try { row.put("_pinned", true); }
                                catch (Exception ignored) {}
                            }
                        }
                        buildMessagesResult(rows, cb, false, total);
                    }
                    @Override public void onError(int code, String msg) {
                        TLGen_messages_Messages empty =
                                new TLGen_messages_Messages_messages();
                        empty.count = 0;
                        FlashBridge.ok(cb, empty);
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                TLGen_messages_Messages empty =
                        new TLGen_messages_Messages_messages();
                empty.count = 0;
                FlashBridge.ok(cb, empty);
            }
        });
    }

    private static String mediaCountKey(TLGen_MessagesFilter filter) {
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotoVideo
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotos
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterVideo
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterChatPhotos) {
            return "photo_video";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterDocument) {
            return "files";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVoice
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVoice
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVideo) {
            return "voice";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterUrl) {
            return "links";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMusic) {
            return "audio";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGif) {
            return "gif";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPoll) {
            return "poll";
        }
        return null;
    }

    private interface TotalCallback { void onTotal(int total); }

    private static void mediaTotal(String chatId, String key,
            TotalCallback callback) {
        try {
            FlashBridge.client().rpc("flash_chat_media_counts",
                    new JSONObject().put("p_chat", chatId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject counts = row == null ? null
                                    : row.optJSONObject(
                                            "flash_chat_media_counts");
                            if (counts == null) counts = row;
                            callback.onTotal(counts == null ? 0
                                    : counts.optInt(key, 0));
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onTotal(0);
                        }
                    });
        } catch (Exception e) {
            callback.onTotal(0);
        }
    }

    private static void searchMessagesIn(String chatId, String q, int limit,
                                         int topMsgId,
                                         TLGen_MessagesFilter filter,
                                         int offsetId, int addOffset,
                                         int maxId, int minId,
                                         ArrayList<String> savedReactions,
                                         TLGen_InputPeer fromId,
                                         int minDate, int maxDate,
                                         TLGen_InputPeer savedPeer,
                                         RequestDelegate cb) {
        searchMessagesIn(chatId, q, limit, topMsgId, filter,
                offsetId, addOffset, maxId, minId, savedReactions,
                fromId, minDate, maxDate, savedPeer, true, cb);
    }

    private static void searchMessagesIn(String chatId, String q, int limit,
                                         int topMsgId,
                                         TLGen_MessagesFilter filter,
                                         int offsetId, int addOffset,
                                         int maxId, int minId,
                                         ArrayList<String> savedReactions,
                                         TLGen_InputPeer fromId,
                                         int minDate, int maxDate,
                                         TLGen_InputPeer savedPeer,
                                         boolean allowSavedRpc,
                                         RequestDelegate cb) {
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPinned) {
            searchPinnedMessages(chatId, limit, offsetId, cb);
            return;
        }
        // Saved Messages tag filter / saved-dialog search: one
        // server query (flash_saved_search) with multi-tag AND,
        // text+tag combined, saved-peer scope, media filter and
        // the REAL total count. The old client path fetched every
        // tagged message id into a URL (union/OR for several
        // tags, no saved-peer scope, count = page size, so the
        // original search count and paging were wrong and a
        // heavily tagged account broke the request URL).
        boolean taggedSearch = savedReactions != null
                && !savedReactions.isEmpty();
        if (allowSavedRpc && chatId != null
                && (taggedSearch || savedPeer != null)
                && FlashBridge.isSelfChat(chatId)) {
            savedSearch(chatId, q, limit, topMsgId, filter,
                    offsetId, addOffset, maxId, minId,
                    savedReactions, fromId, minDate, maxDate,
                    savedPeer, cb);
            return;
        }
        // Saved Messages tag filter: the tag IS my reaction on the
        // message. Resolve the tagged message ids first (emoji
        // variants with/without variation selector both match the
        // count), then search only those messages.
        if (savedReactions != null && !savedReactions.isEmpty()) {
            String me = FlashBridge.client().getUserId();
            ArrayList<String> variants = new ArrayList<>();
            for (String key : savedReactions) {
                if (!variants.contains(key)) variants.add(key);
                String withVs = key + "\uFE0F";
                if (!key.startsWith("custom:")
                        && !variants.contains(withVs)) {
                    variants.add(withVs);
                }
                String noVs = key.replace("\uFE0F", "");
                if (!variants.contains(noVs)) variants.add(noVs);
            }
            StringBuilder in = new StringBuilder();
            for (String variant : variants) {
                if (in.length() > 0) in.append(",");
                in.append(FlashExtra.encode(variant));
            }
            FlashBridge.client().select("message_reactions",
                    "user_id=eq." + me + "&emoji=in.(" + in + ")"
                            + (chatId == null ? ""
                                    : "&chat_id=eq." + chatId)
                            + "&select=message_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    ArrayList<String> ids = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        String id = row == null ? null
                                : FlashBridge.cleanText(
                                        row.optString("message_id", null));
                        if (id != null && !ids.contains(id)) ids.add(id);
                    }
                    if (ids.isEmpty()) {
                        TLGen_messages_Messages empty =
                                new TLGen_messages_Messages_messages();
                        empty.count = 0;
                        FlashBridge.ok(cb, empty);
                        return;
                    }
                    searchMessagesInTagged(chatId, q, limit, topMsgId,
                            filter, offsetId, addOffset, maxId, minId,
                            ids, fromId, minDate, maxDate, cb);
                }
                @Override public void onError(int code, String msg) {
                    TLGen_messages_Messages empty =
                            new TLGen_messages_Messages_messages();
                    empty.count = 0;
                    FlashBridge.ok(cb, empty);
                }
            });
            return;
        }
        searchMessagesInTagged(chatId, q, limit, topMsgId, filter,
                offsetId, addOffset, maxId, minId, null, fromId,
                minDate, maxDate, cb);
    }

    private static String savedFilterKey(
            TLGen_MessagesFilter filter) {
        if (filter == null
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterEmpty) {
            return "empty";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotos
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterChatPhotos) {
            return "photo";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVideo) {
            return "video";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotoVideo) {
            return "photovideo";
        }
        if (filter instanceof TLRPC.TL_inputMessagesFilterPhotoVideoDocuments) {
            return "photovideodoc";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterDocument) {
            return "document";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGif) {
            return "gif";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVoice
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVoice) {
            return "voice";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVideo) {
            return "roundvideo";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMusic) {
            return "music";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGeo) {
            return "geo";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterContacts) {
            return "contact";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPoll) {
            return "poll";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterUrl) {
            return "url";
        }
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhoneCalls) {
            return "call";
        }
        return "none";
    }

    private static void savedSearch(String chatId, String q, int limit,
                                    int topMsgId,
                                    TLGen_MessagesFilter filter,
                                    int offsetId, int addOffset,
                                    int maxId, int minId,
                                    ArrayList<String> savedReactions,
                                    TLGen_InputPeer fromId,
                                    int minDate, int maxDate,
                                    TLGen_InputPeer savedPeer,
                                    RequestDelegate cb) {
        String peerUuid = null;
        boolean isSelf = false;
        boolean anonymous = false;
        if (savedPeer != null) {
            long peerLong = savedPeer.user_id != 0
                    ? savedPeer.user_id
                    : savedPeer.chat_id != 0 ? savedPeer.chat_id
                    : savedPeer.channel_id;
            if (peerLong == 2666000L) {
                anonymous = true;
            } else if (peerLong != 0) {
                peerUuid = FlashBridge.uuidForLong(peerLong);
                isSelf = peerUuid != null && peerUuid.equals(
                        FlashBridge.client().getUserId());
                if (peerUuid == null) {
                    TLGen_messages_Messages empty =
                            new TLGen_messages_Messages_messages();
                    empty.count = 0;
                    FlashBridge.ok(cb, empty);
                    return;
                }
            }
        }
        try {
            JSONArray tags = new JSONArray();
            if (savedReactions != null) {
                for (String key : savedReactions) {
                    if (key != null && !key.isEmpty()
                            && !"paid".equals(key)) {
                        tags.put(key);
                    }
                }
            }
            String fromUuid = fromId != null && fromId.user_id != 0
                    ? FlashBridge.uuidForLong(fromId.user_id) : null;
            JSONObject args = new JSONObject()
                    .put("p_chat", chatId)
                    .put("p_tags", tags)
                    .put("p_query", q == null ? "" : q)
                    .put("p_saved_peer", peerUuid == null
                            ? JSONObject.NULL : peerUuid)
                    .put("p_saved_is_self", isSelf)
                    .put("p_saved_anonymous", anonymous)
                    .put("p_filter", savedFilterKey(filter))
                    .put("p_offset_id", offsetId)
                    .put("p_add_offset", addOffset)
                    .put("p_limit", limit)
                    .put("p_max_id", maxId)
                    .put("p_min_id", minId)
                    .put("p_from", fromUuid == null
                            ? JSONObject.NULL : fromUuid)
                    .put("p_min_date", minDate)
                    .put("p_max_date", maxDate)
                    .put("p_top_msg_id", topMsgId);
            FlashBridge.client().rpc("flash_saved_search", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject result = rows != null
                            && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    if (result != null && result.optJSONObject(
                            "flash_saved_search") != null) {
                        result = result.optJSONObject(
                                "flash_saved_search");
                    }
                    JSONArray messages = result == null ? null
                            : result.optJSONArray("messages");
                    int total = result == null ? 0
                            : result.optInt("count", 0);
                    buildMessagesResult(messages == null
                            ? new JSONArray() : messages,
                            cb, false, total);
                }
                @Override public void onError(int code, String msg) {
                    if (FlashBridge.rpcMissing(code, msg)) {
                        // Pre-migration server: old tagged path
                        // (single-tag filter works; saved-peer
                        // scope and real count need migration).
                        searchMessagesInLegacyTagged(chatId, q,
                                limit, topMsgId, filter, offsetId,
                                addOffset, maxId, minId,
                                savedReactions, fromId, minDate,
                                maxDate, cb);
                    } else {
                        TLGen_messages_Messages empty =
                                new TLGen_messages_Messages_messages();
                        empty.count = 0;
                        FlashBridge.ok(cb, empty);
                    }
                }
            });
        } catch (Exception e) {
            TLGen_messages_Messages empty =
                    new TLGen_messages_Messages_messages();
            empty.count = 0;
            FlashBridge.ok(cb, empty);
        }
    }

    private static void searchMessagesInLegacyTagged(
            String chatId, String q, int limit, int topMsgId,
            TLGen_MessagesFilter filter, int offsetId, int addOffset,
            int maxId, int minId, ArrayList<String> savedReactions,
            TLGen_InputPeer fromId, int minDate, int maxDate,
            RequestDelegate cb) {
        // Legacy body in searchMessagesIn handles tagged ids;
        // allowSavedRpc=false prevents an RPC-missing loop.
        searchMessagesIn(chatId, q, limit, topMsgId, filter,
                offsetId, addOffset, maxId, minId, savedReactions,
                fromId, minDate, maxDate, null, false, cb);
    }

    private static void searchMessagesInTagged(String chatId, String q,
                                         int limit, int topMsgId,
                                         TLGen_MessagesFilter filter,
                                         int offsetId, int addOffset,
                                         int maxId, int minId,
                                         ArrayList<String> taggedIds,
                                         TLGen_InputPeer fromId,
                                         int minDate, int maxDate,
                                         RequestDelegate cb) {
        // Escape LIKE wildcards in the user query itself, or a search
        // for "100%" / "a_b" matched unrelated messages.
        String like = q.replace("\\", "\\\\")
                .replace("%", "\\%").replace("_", "\\_");
        // Music/File tabs search by track/file name: those live in
        // the media snapshot (title/performer/file_name), while the
        // message text is usually empty -- text-only matching made
        // every Music search return nothing.
        boolean mediaNameSearch = !q.isEmpty()
                && (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMusic
                || filter instanceof TLGen_MessagesFilter_inputMessagesFilterDocument);
        String textFilter;
        if (q.isEmpty()) {
            textFilter = "";
        } else if (mediaNameSearch) {
            String pattern = "*" + FlashExtra.encode(like) + "*";
            textFilter = "or=(text.ilike." + pattern
                    + ",media->>title.ilike." + pattern
                    + ",media->>performer.ilike." + pattern
                    + ",media->>file_name.ilike." + pattern
                    + ",media->>name.ilike." + pattern + ")&";
        } else {
            textFilter = "text=ilike.*" + FlashExtra.encode(like) + "*&";
        }
        boolean newerSide = offsetId > 0 && addOffset < 0;
        String fromUuid = fromId != null && fromId.user_id != 0
                ? FlashBridge.uuidForLong(fromId.user_id) : null;
        String base = textFilter
                + (chatId == null ? "" : "chat_id=eq." + chatId + "&")
                + (taggedIds == null ? ""
                        : "id=in.(" + String.join(",", taggedIds) + ")&")
                + (fromUuid == null ? "" : "sender_id=eq." + fromUuid + "&")
                + (minDate > 0 ? "created_at=gte."
                        + java.time.Instant.ofEpochSecond(minDate) + "&" : "")
                + (maxDate > 0 ? "created_at=lte."
                        + java.time.Instant.ofEpochSecond(maxDate) + "&" : "")
                + (topMsgId == 0 ? "" : "topic_seq=eq." + topMsgId + "&")
                + (offsetId > 0
                        ? (newerSide ? "seq=gte." : "seq=lt.")
                                + offsetId + "&" : "")
                + (maxId > 0 ? "seq=lte." + maxId + "&" : "")
                + (minId > 0 ? "seq=gte." + minId + "&" : "")
                + "deleted_at=is.null"
                + searchKindFilter(filter)
                + "&select=*&limit="
                + (limit > 0 ? Math.min(limit, 100) : 50)
                + (!newerSide && addOffset > 0
                        ? "&offset=" + addOffset : "");
        // Media total in parallel with the page (was chained).
        String countKey = mediaCountKey(filter);
        final boolean wantTotal = chatId != null && q.isEmpty()
                && countKey != null;
        final int[] totalHolder = new int[]{-1};
        final JSONArray[] rowsHolder = new JSONArray[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(
                        wantTotal ? 2 : 1);
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0) return;
            if (wantTotal) {
                buildMessagesResult(rowsHolder[0], cb, false,
                        totalHolder[0]);
            } else {
                buildMessagesResult(rowsHolder[0], cb);
            }
        };
        if (wantTotal) {
            // Shared-media tabs key off the TOTAL count, not this
            // page: page-size counts poisoned hasMedia and left a
            // zero-tab strip over the empty media page.
            mediaTotal(chatId, countKey, total -> {
                totalHolder[0] = total;
                join.run();
            });
        }
        FlashBridge.client().select("messages",
                base + (newerSide ? "&order=seq.asc" : "&order=seq.desc"),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        rowsHolder[0] = rows;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.client().select("messages",
                                base + "&order=created_at.desc",
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        buildMessagesResult(rows, cb);
                                    }
                                    @Override public void onError(
                                            int c, String m) {
                                        FlashBridge.ok(cb,
                                                new TLGen_messages_Messages_messages());
                                    }
                                });
                    }
                });
    }

    /**
     * Topic history / channel comments / thread replies. Original
     * paging is a window around offset_id shifted by add_offset; the
     * old handler ignored negative add_offset (returned the oldest
     * page) and General (msg_id 1) resolved to nothing.
     */
    private static void getReplies(TLMethod_messages_getReplies req,
                                   RequestDelegate cb) {
        int limit = req.limit > 0 ? Math.min(req.limit, 100) : 50;
        FlashBridge.peerIds(req.peer, (authorId, chatId, peerTl) -> {
            if (chatId == null || req.msg_id == 0) {
                FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
                return;
            }
            try {
                FlashBridge.client().rpc("flash_replies",
                        new JSONObject().put("p_chat", chatId)
                                .put("p_root_seq", req.msg_id)
                                .put("p_offset_id", req.offset_id)
                                .put("p_add_offset", req.add_offset)
                                .put("p_limit", limit),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject result = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (result == null
                                        && rows.length() > 0
                                        && rows.opt(0) instanceof String) {
                                    try {
                                        result = new JSONObject(
                                                rows.optString(0));
                                    } catch (Exception ignored) {}
                                }
                                JSONArray messages = result == null ? null
                                        : result.optJSONArray("messages");
                                int total = result == null ? 0
                                        : result.optInt("count", 0);
                                buildMessagesResult(
                                        messages == null
                                                ? new JSONArray() : messages,
                                        cb, true, total);
                            }
                            @Override public void onError(int code, String msg) {
                                getRepliesLegacy(req, limit, cb);
                            }
                        });
            } catch (Exception e) {
                getRepliesLegacy(req, limit, cb);
            }
        });
    }

    private static void getRepliesLegacy(TLMethod_messages_getReplies req,
                                         int limit, RequestDelegate cb) {
        String rootUuid = req.msg_id == 0 ? null
                : FlashBridge.uuidForInt(req.msg_id);
        if (rootUuid == null) {
            FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            return;
        }
        FlashBridge.client().select("messages",
                "thread_root_id=eq." + rootUuid
                        + "&deleted_at=is.null&select=*&limit=" + limit
                        + "&order=seq.desc",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildMessagesResult(rows, cb, true);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
                    }
                });
    }

    /** messages/channels.getMessages now take
     *  Vector<InputMessage> instead of Vector<int> (13.5.0).
     *  Upstream only constructs inputMessageID
     *  (MessagesController.getInputMessage); reply-to and
     *  callback-query carry the same message id, pinned has
     *  none to resolve here and is skipped. */
    private static ArrayList<Integer> inputMessageIds(
            ArrayList<TLGen_InputMessage> input) {
        ArrayList<Integer> ids = new ArrayList<>();
        if (input != null) {
            for (TLGen_InputMessage message : input) {
                if (message instanceof TLGen_InputMessage_inputMessageID) {
                    ids.add(((TLGen_InputMessage_inputMessageID) message).id);
                } else if (message
                        instanceof TLGen_InputMessage_inputMessageReplyTo) {
                    ids.add(((TLGen_InputMessage_inputMessageReplyTo)
                            message).id);
                } else if (message instanceof
                        TLGen_InputMessage_inputMessageCallbackQuery) {
                    ids.add(((TLGen_InputMessage_inputMessageCallbackQuery)
                            message).id);
                }
            }
        }
        return ids;
    }

    private static void getMessages(ArrayList<Integer> input,
                                    RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            HashSet<Integer> seenInput = new HashSet<>();
            HashSet<String> seenUuids = new HashSet<>();
            for (Integer messageId : input) {
                if (messageId == null || !seenInput.add(messageId)) {
                    continue;
                }
                String uuid = FlashBridge.uuidForInt(messageId);
                if (uuid != null && seenUuids.add(uuid)) ids.add(uuid);
            }
        }
        if (ids.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_messages_Messages_messages());
            return;
        }
        FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildMessagesResult(rows, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        // A transient failure is not "these posts do
                        // not exist": answering empty success made
                        // Statistics prune/re-request forever and
                        // hid the failure from every caller. Callers
                        // that only check the response type see the
                        // same no-messages outcome as before.
                        FlashBridge.err(cb, 500,
                                "FLASH_GET_MESSAGES_FAILED");
                    }
                });
    }

    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb) {
        buildMessagesResult(rows, cb, false);
    }

    /**
     * Shared search/getMessages/comments result: deduped, chronological
     * by server seq (comments ascending, search newest first), sender
     * identity/label from member rows, direct peers resolved to the
     * other user instead of a fake basic-group peer.
     */
    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb,
                                            boolean ascending) {
        buildMessagesResult(rows, cb, ascending, 0);
    }

    private static void buildMessagesResult(JSONArray rows, RequestDelegate cb,
                                            boolean ascending, int total) {
        ArrayList<JSONObject> sorted = FlashBridge.sortMessageRows(rows);
        if (ascending) java.util.Collections.reverse(sorted);
        Set<String> chatIds = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        for (JSONObject row : sorted) {
            String chatId = FlashBridge.cleanText(
                    row.optString("chat_id", null));
            if (chatId != null) chatIds.add(chatId);
            String sender = FlashBridge.cleanText(
                    row.optString("sender_id", null));
            if (sender == null) {
                sender = FlashBridge.cleanText(
                        row.optString("sender_bot_id", null));
            }
            if (sender != null) userIds.add(sender);
        }
        // Parallel wave (speed round 2): chats, member rows and
        // sender profiles are independent; they used to chain
        // loadChats -> chat_members -> loadProfiles (itself 3 RTTs)
        // -> reactions -> polls on every search/media/comments
        // open. One wave + parallel reactions/polls now.
        java.util.Map<String, String> otherByChat =
                new java.util.concurrent.ConcurrentHashMap<>();
        final ArrayList<TLGen_Chat>[] chatsHolder = new ArrayList[1];
        final ArrayList<TLGen_User>[] usersHolder = new ArrayList[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(3);
        Runnable build = () -> {
            if (pending.decrementAndGet() > 0) return;
            // Original search/media answers are a slice when the
            // total exceeds this page; answering plain messages
            // made MediaDataController read count as page size
            // (wrong search count, paging stopped early).
            TLGen_messages_Messages res = total > sorted.size()
                    ? new TLGen_messages_Messages_messagesSlice()
                    : new TLGen_messages_Messages_messages();
            if (chatsHolder[0] != null) res.chats.addAll(chatsHolder[0]);
            if (usersHolder[0] != null) res.users.addAll(usersHolder[0]);
            String me = FlashBridge.client().getUserId();
            for (JSONObject row : sorted) {
                String chatId = FlashBridge.cleanText(
                        row.optString("chat_id", null));
                String type = FlashBridge.chatTypeOf(chatId);
                TLGen_Peer peer;
                if ("direct".equals(type)) {
                    String other = otherByChat.get(chatId);
                    if (other == null) {
                        String sender = FlashBridge.cleanText(
                                row.optString("sender_id", null));
                        other = sender != null && !sender.equals(me)
                                ? sender : me;
                    }
                    peer = FlashBridge.peerFor("direct", chatId, other);
                } else {
                    peer = FlashBridge.peerFor(
                            type == null ? "group" : type, chatId, null);
                }
                res.messages.add(FlashBridge.toMessage(row, peer));
            }
            res.count = total > 0 ? total : res.messages.size();
            // Reactions + poll votes/chosen in topic history,
            // search, getMessages and channel comments too, not
            // only in main chat history (topic bubbles lost their
            // reaction chips on every re-entry). Parallel attach.
            java.util.concurrent.atomic.AtomicInteger attachPending =
                    new java.util.concurrent.atomic.AtomicInteger(2);
            Runnable finish = () -> {
                if (attachPending.decrementAndGet() <= 0) {
                    FlashBridge.ok(cb, res);
                }
            };
            FlashBridge.attachPolls(sorted, res, null, finish);
            if (chatIds.size() == 1) {
                FlashBridge.attachReactions(
                        chatIds.iterator().next(), res, finish);
            } else {
                finish.run();
            }
        };
        FlashBridge.loadChats(new ArrayList<>(chatIds), chats -> {
            chatsHolder[0] = chats;
            build.run();
        });
        FlashBridge.loadProfiles(new ArrayList<>(userIds), users -> {
            usersHolder[0] = users;
            build.run();
        });
        if (chatIds.isEmpty()) {
            build.run();
        } else {
            FlashBridge.client().select("chat_members",
                    "chat_id=in.(" + String.join(",", chatIds) + ")"
                            + "&select=chat_id,user_id,role,custom_title,"
                            + "admin_rights",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray members) {
                            String me = FlashBridge.client().getUserId();
                            Set<String> loaded = new HashSet<>();
                            for (int i = 0; i < members.length(); i++) {
                                JSONObject member = members.optJSONObject(i);
                                if (member == null) continue;
                                String chatId = FlashBridge.cleanText(
                                        member.optString("chat_id", null));
                                String userId = FlashBridge.cleanText(
                                        member.optString("user_id", null));
                                if (chatId == null || userId == null) continue;
                                FlashBridge.registerMember(chatId, member);
                                loaded.add(chatId);
                                if (!userId.equals(me)) {
                                    otherByChat.put(chatId, userId);
                                }
                            }
                            for (String chatId : loaded) {
                                FlashBridge.markMembersLoaded(chatId);
                            }
                            build.run();
                        }
                        @Override public void onError(int code, String msg) {
                            build.run();
                        }
                    });
        }
    }

    // ---------- contacts / block ----------

    static void getContacts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("contacts",
                "owner_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        java.util.Map<String, String> nicknames =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String contactId = row.optString("contact_id");
                            if (contactId == null || contactId.isEmpty()
                                    || contactId.equals(me)
                                    || ids.contains(contactId)) continue;
                            ids.add(contactId);
                            String nickname = row.optString("nickname", "");
                            if (nickname != null && !nickname.isEmpty()
                                    && !"null".equals(nickname)) {
                                nicknames.put(contactId, nickname);
                            }
                        }
                        // Existing profiles only: a placeholder row here is
                        // a blank tappable contact. And mark contact=true:
                        // loadProfiles does not know these are contacts, so
                        // the original profile/chat screens treated every
                        // contact as a stranger (Add-contact bar, no
                        // contact status) on entry.
                        FlashBridge.noteContactIds(ids, true);
                        FlashBridge.loadProfilesExisting(ids, users -> {
                            TLGen_contacts_Contacts res =
                                    new TLGen_contacts_Contacts_contacts();
                            for (TLGen_User user : users) {
                                user.contact = true;
                                String nickname = nicknames.get(
                                        FlashBridge.uuidForLong(user.id));
                                if (nickname != null) {
                                    // Saved contact name wins, as in the
                                    // original contacts list.
                                    user.first_name = nickname;
                                    user.last_name = "";
                                }
                                TLGen_Contact contact = new TLGen_Contact();
                                contact.user_id = user.id;
                                contact.mutual = user.mutual_contact;
                                res.contacts.add(contact);
                                res.users.add(user);
                            }
                            res.saved_count = res.contacts.size();
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLGen_contacts_Contacts_contacts());
                    }
                });
    }

    private static void addContact(TLGen_InputUser user, String first, String last,
                                   String phone, boolean shareMyPhone,
                                   RequestDelegate cb) {
        String userId = user instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : FlashBridge.uuidForLong(user.user_id);
        if (userId == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        try {
            // Server RPC, not a direct upsert: it verifies the supplied
            // number really belongs to this account before marking
            // saved_by_phone (the original saved-my-number visibility
            // path), and shareMyPhone is the original
            // add_phone_privacy_exception ("share my phone number"),
            // stored as a phone allow-exception for this contact.
            String nickname = ((first == null ? "" : first) + " "
                    + (last == null ? "" : last)).trim();
            JSONObject args = new JSONObject()
                    .put("p_contact", userId)
                    .put("p_nickname", nickname)
                    .put("p_phone", phone == null ? JSONObject.NULL
                            : phone.replaceAll("[^0-9+]", ""))
                    .put("p_add_phone_privacy_exception", shareMyPhone);
            FlashBridge.client().rpc("flash_add_contact", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.noteContact(userId, true);
                            FlashBridge.loadProfiles(single(userId), users -> {
                                try {
                                    for (TLGen_User user : users) {
                                        user.contact = true;
                                    }
                                    TLGen_Updates_updates res =
                                            new TLGen_Updates_updates();
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                } catch (Throwable e) {
                                    if (e instanceof VirtualMachineError) {
                                        throw (VirtualMachineError) e;
                                    }
                                    FileLog.e("addContact answer", e);
                                    // Row already saved server-side;
                                    // still answer so the original
                                    // screen stops loading.
                                    FlashBridge.ok(cb,
                                            new TLGen_Updates_updates());
                                }
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteContacts(ArrayList<TLGen_InputUser> users,
                                       RequestDelegate cb) {
        // contacts.deleteContacts returns Updates in the original TL
        // schema; answering Bool crashed ContactsController's cast
        // before it could remove the contact locally, so the delete
        // never appeared to happen.
        String me = FlashBridge.client().getUserId();
        if (users == null || users.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_Updates_updates());
            return;
        }
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_REQUIRED");
            return;
        }
        // Callbacks run on a concurrent pool, so the countdown must
        // be atomic or a multi-contact delete can lose its answer.
        final java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(users.size());
        final java.util.concurrent.atomic.AtomicBoolean failed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.Set<String> deletedIds =
                java.util.Collections.synchronizedSet(
                        new java.util.HashSet<>());
        for (TLGen_InputUser user : users) {
            String userId = user == null ? null
                    : FlashBridge.uuidForLong(user.user_id);
            if (userId == null) {
                failed.set(true);
                if (remaining.decrementAndGet() == 0) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
                continue;
            }
            FlashBridge.client().delete("contacts",
                    "owner_id=eq." + me + "&contact_id=eq." + userId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.noteContact(userId, false);
                            deletedIds.add(userId);
                            if (remaining.decrementAndGet() == 0) {
                                if (failed.get()) {
                                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                                } else {
                                    FlashBridge.loadProfiles(
                                            new ArrayList<>(deletedIds),
                                            loaded -> {
                                                TLGen_Updates_updates res =
                                                        new TLGen_Updates_updates();
                                                for (TLGen_User u : loaded) {
                                                    u.contact = false;
                                                    u.mutual_contact = false;
                                                    res.users.add(u);
                                                }
                                                FlashBridge.ok(cb, res);
                                            });
                                }
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            failed.set(true);
                            if (remaining.decrementAndGet() == 0) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        }
                    });
        }
    }

    /**
     * Delete-and-Block / Stop / Restart for bots: blocks.blocked_id is
     * an FK to profiles, so blocking BotFather always failed. Bots use
     * bot_blocks (migration v41); botfather_handle checks it, so a
     * stopped bot stays silent until Restart unblocks + /start.
     */
    private static void setBlock(TLGen_InputPeer peer, boolean block,
                                 RequestDelegate cb) {
        FlashBridge.peerIds(peer, (authorId, chatId, peerTl) -> {
            if (authorId == null) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                return;
            }
            if (FlashBridge.botUsernameForLong(
                    FlashBridge.longId(authorId)) != null) {
                setBotBlock(authorId, block, cb);
                return;
            }
            FlashBridge.client().select("bots",
                    "id=eq." + authorId + "&select=id,username",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject bot = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (bot != null) {
                                FlashBridge.rememberBot(authorId,
                                        bot.optString("username", "bot"));
                                setBotBlock(authorId, block, cb);
                            } else {
                                setUserBlock(authorId, block, cb);
                            }
                        }
                        @Override public void onError(int c, String m) {
                            setUserBlock(authorId, block, cb);
                        }
                    });
        });
    }

    private static void setBotBlock(String botId, boolean block,
                                    RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashSupabaseClient.Callback<JSONArray> done =
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.applyBlockedState(botId, block);
                        FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    }
                    @Override public void onError(int code, String msg) {
                        // Duplicate block row = already stopped.
                        if (block && (code == 409
                                || (msg != null && msg.contains("duplicate")))) {
                            FlashBridge.applyBlockedState(botId, true);
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        } else {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                };
        try {
            if (block) {
                FlashBridge.client().insert("bot_blocks",
                        new JSONObject().put("user_id", me)
                                .put("bot_id", botId), done);
            } else {
                FlashBridge.client().delete("bot_blocks",
                        "user_id=eq." + me + "&bot_id=eq." + botId, done);
            }
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void setUserBlock(String authorId, boolean block,
                                     RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (block) {
            try {
                JSONObject row = new JSONObject()
                        .put("blocker_id", me)
                        .put("blocked_id", authorId);
                FlashBridge.client().upsert("blocks", "blocker_id,blocked_id", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.applyBlockedState(
                                        authorId, block);
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        } else {
            FlashBridge.client().delete("blocks",
                    "blocker_id=eq." + me + "&blocked_id=eq." + authorId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.applyBlockedState(
                                    authorId, block);
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        }
    }

    private static void getBlocked(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("blocks", "blocker_id=eq." + me + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("blocked_id"));
                        }
                        // Stopped bots merge into the same original
                        // blocked list (profile menu then shows Restart).
                        FlashBridge.client().select("bot_blocks",
                                "user_id=eq." + me + "&select=bot_id",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray bots) {
                                        for (int i = 0; i < bots.length(); i++) {
                                            JSONObject row = bots.optJSONObject(i);
                                            if (row != null) {
                                                ids.add(row.optString("bot_id"));
                                            }
                                        }
                                        sendBlocked(ids, cb);
                                    }
                                    @Override public void onError(int c, String m) {
                                        sendBlocked(ids, cb);
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new TLGen_contacts_Blocked_blocked());
                    }
                });
    }

    private static void sendBlocked(ArrayList<String> ids,
                                    RequestDelegate cb) {
        FlashBridge.loadProfilesExisting(ids, users -> {
            TLGen_contacts_Blocked res =
                    new TLGen_contacts_Blocked_blocked();
            for (TLGen_User user : users) {
                TLGen_PeerBlocked blocked =
                        new TLGen_PeerBlocked();
                TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                peer.user_id = user.id;
                blocked.peer_id = peer;
                blocked.date = (int) (System.currentTimeMillis() / 1000);
                res.blocked.add(blocked);
                res.users.add(user);
            }
            FlashBridge.ok(cb, res);
        });
    }

    private static void importContacts(ArrayList<TLGen_InputContact> contacts,
                                       RequestDelegate cb) {
        // Device-contact sync against our own server: resolve_phone is
        // privacy-gated server-side (everyone / contacts / self), matched
        // people become real contacts rows, and the original screen gets
        // the imported list it expects. Sequential on purpose: a phone
        // book is not a reason to fire hundreds of parallel RPCs.
        TLGen_contacts_ImportedContacts res =
                new TLGen_contacts_ImportedContacts();
        if (contacts == null || contacts.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        importContactAt(contacts, 0, res, cb);
    }

    private static void importContactAt(
            ArrayList<TLGen_InputContact> contacts, int index,
            TLGen_contacts_ImportedContacts res, RequestDelegate cb) {
        if (index >= contacts.size()) {
            FlashBridge.ok(cb, res);
            return;
        }
        TLGen_InputContact contact = contacts.get(index);
        java.util.concurrent.atomic.AtomicBoolean advanced =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable next = () -> {
            if (advanced.compareAndSet(false, true)) {
                importContactAt(contacts, index + 1, res, cb);
            }
        };
        if (contact == null || contact.phone == null
                || contact.phone.trim().isEmpty()) {
            next.run();
            return;
        }
        try {
            JSONObject args = new JSONObject().put("p_phone",
                    contact.phone.replaceAll("[^0-9+]", ""));
            FlashBridge.client().rpc("resolve_phone", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                          try {
                            JSONObject profile = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            String userId = profile == null ? null
                                    : profile.optString("id", null);
                            if (userId == null || userId.isEmpty()
                                    || userId.equals(
                                            FlashBridge.client().getUserId())) {
                                next.run();
                                return;
                            }
                            TLGen_User_user user =
                                    FlashBridge.toUser(profile, false);
                            user.contact = true;
                            boolean present = false;
                            for (TLGen_User existing : res.users) {
                                if (existing.id == user.id) present = true;
                            }
                            if (!present) {
                                res.users.add(user);
                                TLGen_ImportedContact imported =
                                        new TLGen_ImportedContact();
                                imported.user_id = user.id;
                                imported.client_id = contact.client_id;
                                res.imported.add(imported);
                            }
                            try {
                                String nickname = ((contact.first_name == null
                                        ? "" : contact.first_name) + " "
                                        + (contact.last_name == null
                                                ? "" : contact.last_name)).trim();
                                // Same verified RPC as addContact:
                                // device-book sync is exactly the
                                // saved-by-phone path, so the server
                                // checks the number before flagging.
                                JSONObject args = new JSONObject()
                                        .put("p_contact", userId)
                                        .put("p_nickname", nickname)
                                        .put("p_phone", contact.phone
                                                .replaceAll("[^0-9+]", ""))
                                        .put("p_add_phone_privacy_exception",
                                                false);
                                FlashBridge.client().rpc("flash_add_contact",
                                        args,
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray r) {
                                                next.run();
                                            }
                                            @Override public void onError(int c, String m) {
                                                next.run();
                                            }
                                        });
                            } catch (Exception e) {
                                next.run();
                            }
                          } catch (Throwable e) {
                            // Mapping throw (e.g. toUser on a partial
                            // profile row): the chain MUST still
                            // advance or the original New Contact
                            // sheet spins forever with no answer.
                            // FlashSupabaseClient.safeSuccess would
                            // otherwise swallow this silently.
                            if (e instanceof VirtualMachineError) {
                                throw (VirtualMachineError) e;
                            }
                            FileLog.e("importContacts mapping", e);
                            next.run();
                          }
                        }
                        @Override public void onError(int code, String msg) {
                            next.run();
                        }
                    });
        } catch (Exception e) {
            next.run();
        }
    }

    private static void contactStatuses(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("contacts",
                "owner_id=eq." + me + "&select=contact_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) ids.add(row.optString("contact_id"));
                        }
                        FlashBridge.loadProfilesExisting(ids, users -> {
                            org.telegram.tgnet.Vector<TLGen_ContactStatus> res =
                                    new org.telegram.tgnet.Vector<>(
                                            TLGen_ContactStatus::TLdeserialize);
                            for (TLGen_User user : users) {
                                TLGen_ContactStatus status =
                                        new TLGen_ContactStatus();
                                status.user_id = user.id;
                                status.status = user.status == null
                                        ? new TLGen_UserStatus_userStatusOffline()
                                        : user.status;
                                res.objects.add(status);
                            }
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb, new org.telegram.tgnet.Vector<>(
                                TLGen_ContactStatus::TLdeserialize));
                    }
                });
    }

    // ---------- entry-path helpers ----------

    /** Original channel post counters (eye views / share forwards /
     *  comment replies), in request order. Views increment through the
     *  v38 RPC when present; before it, counts still render from the
     *  stored rows instead of erroring the whole channel screen. */
    private static void messagesViews(ArrayList<Integer> input,
                                      boolean increment,
                                      RequestDelegate cb) {
        ArrayList<String> ids = new ArrayList<>();
        if (input != null) {
            for (Integer id : input) {
                String uuid = id == null ? null
                        : FlashBridge.uuidForInt(id);
                ids.add(uuid);
            }
        }
        ArrayList<String> present = new ArrayList<>();
        for (String id : ids) if (id != null) present.add(id);
        if (present.isEmpty()) {
            TLGen_messages_MessageViews empty =
                    new TLGen_messages_MessageViews();
            for (int i = 0; i < ids.size(); i++) {
                empty.views.add(new TLGen_MessageViews());
            }
            FlashBridge.ok(cb, empty);
            return;
        }
        Runnable load = () -> FlashBridge.client().select("messages",
                "id=in.(" + String.join(",", present)
                        + ")&select=id,views_count,chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<String, JSONObject> byId =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                byId.put(row.optString("id"), row);
                            }
                        }
                        countRelated(present, "forward_from_message_id",
                                forwards -> countRelated(present,
                                        "thread_root_id", replies -> {
                                    TLGen_messages_MessageViews res =
                                            new TLGen_messages_MessageViews();
                                    for (String id : ids) {
                                        TLGen_MessageViews view =
                                                new TLGen_MessageViews();
                                        JSONObject row = id == null ? null
                                                : byId.get(id);
                                        view.views = row == null ? 0
                                                : (int) row.optLong(
                                                        "views_count", 0);
                                        view.forwards = id == null ? 0
                                                : forwards.getOrDefault(id, 0);
                                        view.flags |= 1;      // views
                                        view.flags |= 1 << 1; // forwards
                                        TLGen_MessageReplies_messageReplies reply =
                                                new TLGen_MessageReplies_messageReplies();
                                        reply.comments = true;
                                        reply.replies = id == null ? 0
                                                : replies.getOrDefault(id, 0);
                                        String chatUuid = row == null ? null
                                                : row.optString("chat_id", null);
                                        if (chatUuid != null) {
                                            reply.channel_id =
                                                    FlashBridge.longId(chatUuid);
                                        }
                                        view.replies = reply;
                                        view.flags |= 1 << 2; // replies
                                        res.views.add(view);
                                    }
                                    FlashBridge.ok(cb, res);
                                }));
                    }
                    @Override public void onError(int code, String msg) {
                        TLGen_messages_MessageViews res =
                                new TLGen_messages_MessageViews();
                        for (int i = 0; i < ids.size(); i++) {
                            res.views.add(new TLGen_MessageViews());
                        }
                        FlashBridge.ok(cb, res);
                    }
                });
        if (!increment) {
            load.run();
            return;
        }
        try {
            JSONArray array = new JSONArray();
            for (String id : present) array.put(id);
            FlashBridge.client().rpc("increment_message_views",
                    new JSONObject().put("p_ids", array),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            load.run();
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v38 server: render stored counts.
                            load.run();
                        }
                    });
        } catch (Exception e) {
            load.run();
        }
    }

    private interface CountCallback {
        void onCounts(java.util.Map<String, Integer> counts);
    }

    private static void countRelated(ArrayList<String> ids, String column,
                                     CountCallback callback) {
        FlashBridge.client().select("messages",
                column + "=in.(" + String.join(",", ids)
                        + ")&deleted_at=is.null&select=" + column,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.Map<String, Integer> counts =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String key = row.optString(column, "");
                            counts.put(key, counts.getOrDefault(key, 0) + 1);
                        }
                        callback.onCounts(counts);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onCounts(new java.util.HashMap<>());
                    }
                });
    }

    /** Discussion entry for a channel post: the post itself plus the
     *  linked discussion chat, in the original discussionMessage shape. */
    private static void discussionMessage(TLGen_InputPeer peer, int msgId,
                                          RequestDelegate cb) {
        String messageUuid = FlashBridge.uuidForInt(msgId);
        if (messageUuid == null) {
            FlashBridge.ok(cb, new TLGen_messages_DiscussionMessage());
            return;
        }
        FlashBridge.client().select("messages",
                "id=eq." + messageUuid + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject post = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        TLGen_messages_DiscussionMessage res =
                                new TLGen_messages_DiscussionMessage();
                        if (post == null) {
                            FlashBridge.ok(cb, res);
                            return;
                        }
                        String chatUuid = post.optString("chat_id");
                        TLGen_Peer postPeer = FlashBridge.peerFor("channel",
                                chatUuid, null);
                        res.messages.add(FlashBridge.toMessage(post, postPeer));
                        res.max_id = msgId;
                        res.flags |= 1;
                        ArrayList<String> chatIds = new ArrayList<>();
                        chatIds.add(chatUuid);
                        FlashBridge.loadChats(chatIds, chats -> {
                            res.chats.addAll(chats);
                            // Linked discussion chat object too, so the
                            // original thread screen can open it.
                            FlashBridge.client().select("chats",
                                    "id=eq." + chatUuid
                                            + "&select=linked_discussion_chat_id",
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray linked) {
                                            JSONObject row = linked.length() > 0
                                                    ? linked.optJSONObject(0) : null;
                                            String discussion = row == null ? ""
                                                    : row.optString("linked_discussion_chat_id", "");
                                            if (discussion == null
                                                    || discussion.isEmpty()
                                                    || "null".equals(discussion)) {
                                                FlashBridge.ok(cb, res);
                                                return;
                                            }
                                            ArrayList<String> ids = new ArrayList<>();
                                            ids.add(discussion);
                                            FlashBridge.loadChats(ids, more -> {
                                                res.chats.addAll(more);
                                                FlashBridge.ok(cb, res);
                                            });
                                        }
                                        @Override public void onError(int c, String m) {
                                            FlashBridge.ok(cb, res);
                                        }
                                    });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.ok(cb,
                                new TLGen_messages_DiscussionMessage());
                    }
                });
    }

    /** TL_messages_peerDialogs for exactly the requested peers (or pinned
     *  only). The old code returned every dialog for every request and a
     *  null state: loadMessages took dialogs.get(0) as the opened chat's
     *  dialog (wrong top_message/unread), an account with no dialogs yet
     *  never proceeded to load history at all, and state.serialize was an
     *  NPE waiting for the first caller that stored the response. */
    private static TLGen_messages_PeerDialogs peerDialogsFrom(
            Object response,
            ArrayList<TLGen_InputDialogPeer> requested,
            boolean pinnedOnly) {
        TLGen_messages_PeerDialogs result =
                new TLGen_messages_PeerDialogs();
        result.state = new TLGen_updates_State();
        // pts 0 sends the original controller back into loadCurrentState;
        // our sync state is pts=2 after the first full reset (see
        // FlashBridge getState/getDifference).
        result.state.pts = 2;
        result.state.date = (int) (System.currentTimeMillis() / 1000);
        if (!(response instanceof TLGen_messages_Dialogs)) return result;
        TLGen_messages_Dialogs res = (TLGen_messages_Dialogs) response;
        java.util.Set<Long> wanted = null;
        if (requested != null) {
            wanted = new HashSet<>();
            for (TLGen_InputDialogPeer dialogPeer : requested) {
                TLGen_InputPeer input = inputPeerOf(dialogPeer);
                if (input == null) continue;
                wanted.add(dialogIdOf(input));
            }
        }
        java.util.Set<Long> found = new HashSet<>();
        for (TLGen_Dialog dialog : res.dialogs) {
            long dialogId = dialog.id != 0 ? dialog.id : peerDialogId(dialog.peer);
            if (pinnedOnly && !dialog.pinned) continue;
            if (wanted != null && !wanted.contains(dialogId)) continue;
            result.dialogs.add(dialog);
            found.add(dialogId);
        }
        if (wanted != null) {
            // A peer with no dialog yet (first entry from Contacts/search)
            // still gets an empty dialog so the original loader proceeds
            // to getHistory instead of hanging on a loading screen.
            for (TLGen_InputDialogPeer dialogPeer : requested) {
                TLGen_InputPeer input = inputPeerOf(dialogPeer);
                if (input == null) continue;
                long dialogId = dialogIdOf(input);
                if (dialogId == 0 || found.contains(dialogId)) continue;
                TLGen_Dialog_dialog dialog = new TLGen_Dialog_dialog();
                dialog.peer = peerOf(input);
                dialog.id = dialogId;
                dialog.notify_settings = new TLGen_PeerNotifySettings_peerNotifySettings();
                result.dialogs.add(dialog);
                found.add(dialogId);
            }
        }
        result.messages.addAll(res.messages);
        result.chats.addAll(res.chats);
        result.users.addAll(res.users);
        return result;
    }

    private static TLGen_InputPeer inputPeerOf(TLGen_InputDialogPeer dialogPeer) {
        // peer lives on TL_inputDialogPeer only; the folder variant has
        // folder_id instead and is not a single-dialog request.
        return dialogPeer instanceof TLGen_InputDialogPeer_inputDialogPeer
                ? ((TLGen_InputDialogPeer_inputDialogPeer) dialogPeer).peer : null;
    }

    private static long dialogIdOf(TLGen_InputPeer input) {
        if (input instanceof TLGen_InputPeer_inputPeerSelf) {
            return FlashBridge.longId(FlashBridge.client().getUserId());
        }
        if (input.user_id != 0) return input.user_id;
        if (input.chat_id != 0) return -input.chat_id;
        if (input.channel_id != 0) return -input.channel_id;
        return 0;
    }

    private static long peerDialogId(TLGen_Peer peer) {
        if (peer == null) return 0;
        if (peer.user_id != 0) return peer.user_id;
        if (peer.chat_id != 0) return -peer.chat_id;
        if (peer.channel_id != 0) return -peer.channel_id;
        return 0;
    }

    private static TLGen_Peer peerOf(TLGen_InputPeer input) {
        if (input instanceof TLGen_InputPeer_inputPeerSelf) {
            TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
            peer.user_id = FlashBridge.longId(
                    FlashBridge.client().getUserId());
            return peer;
        }
        if (input.user_id != 0) {
            TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
            peer.user_id = input.user_id;
            return peer;
        }
        if (input.channel_id != 0) {
            TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
            peer.channel_id = input.channel_id;
            return peer;
        }
        TLGen_Peer_peerChat peer = new TLGen_Peer_peerChat();
        peer.chat_id = input.chat_id;
        return peer;
    }

    /** messages.getPeerSettings answers TL_messages_peerSettings
     *  (settings + chats + users). Returning the bare TL_peerSettings made
     *  MessagesController.loadPeerSettings throw ClassCastException on the
     *  UI thread on entry to private/group/channel/bot chats: the crash
     *  opening someone's chat from Contacts. */
    private static void peerSettings(TLGen_InputPeer input, RequestDelegate cb) {
        FlashBridge.peerIds(input, (authorId, chatId, peer) -> {
            TLGen_messages_PeerSettings res =
                    new TLGen_messages_PeerSettings();
            TLGen_PeerSettings settings = new TLGen_PeerSettings_peerSettings();
            res.settings = settings;
            String me = FlashBridge.client().getUserId();
            if (authorId == null || authorId.equals(me)) {
                if (chatId != null) {
                    FlashBridge.loadChats(single(chatId), chats -> {
                        res.chats.addAll(chats);
                        FlashBridge.ok(cb, res);
                    });
                } else {
                    FlashBridge.loadProfiles(single(me), users -> {
                        res.users.addAll(users);
                        FlashBridge.ok(cb, res);
                    });
                }
                return;
            }
            // Server phone flags (flash_peer_phone_settings):
            // add_contact / share_contact / need_contacts_exception
            // exactly as the original peerSettings. The old
            // share_contact = !isContact could never show the
            // original "Share my phone number" bar (it renders
            // only for a saved contact), and the missing
            // need_contacts_exception hid the original "Share My
            // Phone Number" checkbox in ContactAddActivity.
            FlashBridge.applyPeerPhoneSettings(settings, authorId,
                    row -> {
                        boolean isContact = row != null
                                && row.optBoolean("is_contact", false);
                        boolean mutual = row != null
                                && row.optBoolean("mutual_contact",
                                        false);
                        FlashBridge.loadProfiles(single(authorId),
                                users -> {
                                    for (TLGen_User user : users) {
                                        if (isContact) {
                                            user.contact = true;
                                            user.mutual_contact = mutual;
                                        }
                                    }
                                    res.users.addAll(users);
                                    FlashBridge.ok(cb, res);
                                });
                    });
        });
    }

    private static void savedDialogs(RequestDelegate cb) {
        // Saved Messages split (original): one sub-dialog per source
        // peer the messages were forwarded from, plus self. Returning
        // only self made the header tap do nothing (2026-12-27).
        FlashBridge.resolveChat(new TLGen_InputPeer_inputPeerSelf(),
                new FlashBridge.ChatResolver() {
            @Override public void onChat(String selfChatId,
                                         TLGen_Peer selfPeer) {
                if (selfChatId == null) {
                    FlashBridge.ok(cb,
                            new TLGen_messages_SavedDialogs_savedDialogs());
                    return;
                }
                FlashBridge.client().select("messages",
                        "chat_id=eq." + selfChatId
                                + "&select=id,media,sender_id,created_at"
                                + "&order=created_at.desc&limit=500",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        buildSavedDialogs(rows, cb);
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.ok(cb,
                                new TLGen_messages_SavedDialogs_savedDialogs());
                    }
                });
            }
            @Override public void onError() {
                FlashBridge.ok(cb, new TLGen_messages_SavedDialogs_savedDialogs());
            }
        });
    }

    private static String savedSourceKey(JSONObject msg) {
        JSONObject media = msg == null ? null
                : msg.optJSONObject("media");
        JSONObject forward = media == null ? null
                : media.optJSONObject("forward");
        if (forward != null) {
            String fromChat = FlashBridge.cleanText(
                    forward.optString("from_chat", null));
            if (fromChat != null) {
                return "chat:" + forward.optString("from_chat_type", "")
                        + ":" + fromChat;
            }
            String fromUser = FlashBridge.cleanText(
                    forward.optString("from_user", null));
            if (fromUser != null) return "user:" + fromUser;
        }
        return "self";
    }

    private static String savedDialogKey(TLGen_SavedDialog dialog,
                                         String me) {
        if (dialog == null || dialog.peer == null) return null;
        if (dialog.peer instanceof TLGen_Peer_peerChannel) {
            String uuid = FlashBridge.uuidForLong(
                    ((TLGen_Peer_peerChannel) dialog.peer).channel_id);
            return uuid == null ? null : "channel:" + uuid;
        }
        if (dialog.peer instanceof TLGen_Peer_peerChat) {
            String uuid = FlashBridge.uuidForLong(
                    ((TLGen_Peer_peerChat) dialog.peer).chat_id);
            return uuid == null ? null : "chat:" + uuid;
        }
        if (dialog.peer instanceof TLGen_Peer_peerUser) {
            String uuid = FlashBridge.uuidForLong(
                    ((TLGen_Peer_peerUser) dialog.peer).user_id);
            if (uuid == null) return null;
            return (me != null && me.equals(uuid) ? "self:" : "user:")
                    + uuid;
        }
        return null;
    }

    private static void buildSavedDialogs(JSONArray rows,
                                          RequestDelegate cb) {
        TLGen_messages_SavedDialogs_savedDialogs res =
                new TLGen_messages_SavedDialogs_savedDialogs();
        String me = FlashBridge.client().getUserId();
        java.util.LinkedHashMap<String, JSONObject> topByKey =
                new java.util.LinkedHashMap<>();
        java.util.Set<String> chatIds = new java.util.HashSet<>();
        java.util.Set<String> userIds = new java.util.HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject msg = rows.optJSONObject(i);
            if (msg == null) continue;
            String key = savedSourceKey(msg);
            if (!topByKey.containsKey(key)) topByKey.put(key, msg);
            if (key.startsWith("chat:")) {
                chatIds.add(key.substring(key.lastIndexOf(':') + 1));
            } else if (key.startsWith("user:")) {
                userIds.add(key.substring(5));
            }
        }
        if (me != null) userIds.add(me);
        for (java.util.Map.Entry<String, JSONObject> e
                : topByKey.entrySet()) {
            String key = e.getKey();
            TLGen_SavedDialog saved = new TLGen_SavedDialog_savedDialog();
            if (key.startsWith("chat:")) {
                String type = key.split(":")[1];
                String chatUuid = key.substring(key.lastIndexOf(':') + 1);
                saved.peer = FlashBridge.peerFor(type, chatUuid, null);
            } else if (key.startsWith("user:")) {
                TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                peer.user_id = FlashBridge.longId(key.substring(5));
                saved.peer = peer;
            } else {
                TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                peer.user_id = FlashBridge.longId(me);
                saved.peer = peer;
            }
            saved.top_message = FlashBridge.intId(
                    e.getValue().optString("id", ""));
            res.dialogs.add(saved);
            res.messages.add(FlashBridge.toMessage(e.getValue(),
                    saved.peer));
        }
        final int[] pending = {(chatIds.isEmpty() ? 0 : 1)
                + (userIds.isEmpty() ? 0 : 1) + 1};
        Runnable finish = () -> {
            if (--pending[0] <= 0) FlashBridge.ok(cb, res);
        };
        // Pinned saved sub-dialogs (saved_dialog_pins): mark and
        // order pinned first by saved position, original behaviour.
        FlashBridge.client().select("saved_dialog_pins",
                "owner_id=eq." + me + "&select=peer_kind,peer_id,position"
                        + "&order=position.asc",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray pins) {
                java.util.Map<String, Integer> order =
                        new java.util.HashMap<>();
                for (int i = 0; i < pins.length(); i++) {
                    JSONObject pin = pins.optJSONObject(i);
                    if (pin != null) {
                        order.put(pin.optString("peer_kind") + ":"
                                + pin.optString("peer_id"),
                                pin.optInt("position", i));
                    }
                }
                for (TLGen_SavedDialog dialog : res.dialogs) {
                    String key = savedDialogKey(dialog, me);
                    if (key != null && order.containsKey(key)) {
                        dialog.pinned = true;
                    }
                }
                res.dialogs.sort((a, b) -> {
                    Integer pa = order.get(savedDialogKey(a, me));
                    Integer pb = order.get(savedDialogKey(b, me));
                    if (pa != null && pb != null) return pa - pb;
                    if (pa != null) return -1;
                    if (pb != null) return 1;
                    return 0;
                });
                finish.run();
            }
            @Override public void onError(int code, String msg) {
                finish.run();
            }
        });
        // Attach source chats/users so original cells render names
        // and avatars; answer even if these reads fail.
        if (!chatIds.isEmpty()) {
            FlashBridge.client().select("chats",
                    "id=in.(" + String.join(",", chatIds) + ")&select=*",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray chats) {
                    for (int i = 0; i < chats.length(); i++) {
                        JSONObject row = chats.optJSONObject(i);
                        if (row != null) {
                            res.chats.add(FlashBridge.toChat(row, 0));
                        }
                    }
                    finish.run();
                }
                @Override public void onError(int c, String m) {
                    finish.run();
                }
            });
        }
        if (!userIds.isEmpty()) {
            FlashBridge.client().select("profiles",
                    "id=in.(" + String.join(",", userIds) + ")&select=*",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray users) {
                    for (int i = 0; i < users.length(); i++) {
                        JSONObject row = users.optJSONObject(i);
                        if (row != null) {
                            res.users.add(FlashBridge.toUser(row,
                                    me != null && me.equals(
                                            row.optString("id"))));
                        }
                    }
                    finish.run();
                }
                @Override public void onError(int c, String m) {
                    finish.run();
                }
            });
        }
    }

    /**
     * Channel Direct Messages inbox: one TL_monoForumDialog per
     * sender in the monoforum chat, exactly what the original
     * TopicsController/ForumUtilities consume. DM off (or not a
     * monoforum) answers empty so a stale inbox entry self-heals
     * instead of crashing; history stays on the server.
     */
    private static void monoForumDialogs(TLGen_InputPeer parentPeer,
                                         ArrayList<TLGen_InputPeer> ids,
                                         RequestDelegate cb) {
        FlashBridge.peerIds(parentPeer, (authorId, chatId, peer) -> {
            TLGen_messages_SavedDialogs_savedDialogs res =
                    new TLGen_messages_SavedDialogs_savedDialogs();
            if (chatId == null) {
                FlashBridge.ok(cb, res);
                return;
            }
            FlashBridge.client().select("chats",
                    "id=eq." + chatId
                            + "&select=id,type,direct_messages_enabled,"
                            + "direct_messages_stars,title,avatar_url,"
                            + "monoforum_parent_chat_id,owner_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject chat = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (chat == null
                                    || !"monoforum".equals(
                                            chat.optString("type"))
                                    || !chat.optBoolean(
                                            "direct_messages_enabled",
                                            false)) {
                                FlashBridge.ok(cb, res);
                                return;
                            }
                            monoForumDialogsLoaded(chatId, peer, ids,
                                    res, cb);
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.ok(cb, res);
                        }
                    });
        });
    }

    private static void monoForumDialogsLoaded(
            String chatId, TLGen_Peer peer,
            ArrayList<TLGen_InputPeer> ids,
            TLGen_messages_SavedDialogs_savedDialogs res, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        java.util.HashSet<String> wanted = null;
        if (ids != null && !ids.isEmpty()) {
            wanted = new HashSet<>();
            for (TLGen_InputPeer id : ids) {
                if (id != null && id.user_id != 0) {
                    String uuid = FlashBridge.uuidForLong(id.user_id);
                    if (uuid != null) wanted.add(uuid);
                }
            }
        }
        final java.util.HashSet<String> wantedSenders = wanted;
        FlashBridge.client().select("messages",
                "chat_id=eq." + chatId
                        + "&deleted_at=is.null"
                        + "&select=id,chat_id,sender_id,text,kind,media,"
                        + "entities,created_at,seq,reply_to_id,edited_at"
                        + "&order=seq.desc&limit=500",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        java.util.LinkedHashMap<String, JSONObject> top =
                                new java.util.LinkedHashMap<>();
                        java.util.HashMap<String, Integer> unread =
                                new java.util.HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String sender = row.optString("sender_id");
                            if (sender == null || sender.isEmpty()
                                    || "null".equals(sender)) continue;
                            if (wantedSenders != null
                                    && !wantedSenders.contains(sender)) {
                                continue;
                            }
                            if (!top.containsKey(sender)) {
                                top.put(sender, row);
                            }
                            if (me != null && !me.equals(sender)) {
                                unread.put(sender,
                                        unread.getOrDefault(sender, 0)
                                                + 1);
                            }
                        }
                        ArrayList<String> senderIds =
                                new ArrayList<>(top.keySet());
                        for (String sender : senderIds) {
                            TLGen_SavedDialog_monoForumDialog dialog =
                                    new TLGen_SavedDialog_monoForumDialog();
                            TLGen_Peer_peerUser dialogPeer =
                                    new TLGen_Peer_peerUser();
                            dialogPeer.user_id =
                                    FlashBridge.longId(sender);
                            dialog.peer = dialogPeer;
                            TLRPC.Message topMessage = FlashBridge
                                    .toMessage(top.get(sender), peer);
                            dialog.top_message = topMessage.id;
                            dialog.read_inbox_max_id = topMessage.id;
                            dialog.read_outbox_max_id = topMessage.id;
                            dialog.unread_count =
                                    unread.getOrDefault(sender, 0);
                            res.dialogs.add(dialog);
                            res.messages.add(topMessage);
                        }
                        FlashBridge.loadChats(single(chatId), chats -> {
                            res.chats.addAll(chats);
                            FlashBridge.loadProfiles(senderIds, users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.ok(cb, res);
                    }
                });
    }

    private static void commonChats(TLGen_InputUser input, long maxId,
                                    int limit, RequestDelegate cb) {
        String otherId = input instanceof TLGen_InputUser_inputUserSelf
                ? FlashBridge.client().getUserId()
                : input == null ? null : FlashBridge.uuidForLong(input.user_id);
        String me = FlashBridge.client().getUserId();
        if (otherId == null || me == null || otherId.equals(me)) {
            FlashBridge.ok(cb, new TLGen_messages_Chats_chats());
            return;
        }
        // Their memberships and mine are independent: read them in
        // parallel and join exactly once. Chained, they stacked
        // 30 s deadlines on a slow server and the Groups tab sat
        // on its skeleton for a minute-plus (2026-12-28). A failed
        // read is a real error now, not an empty success: the
        // adapter keeps its end state retryable instead of
        // settling on "no common groups".
        final java.util.Set<String>[] sets = new java.util.Set[2];
        final boolean[] failed = new boolean[1];
        final java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        final java.util.concurrent.atomic.AtomicBoolean answered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0
                    || !answered.compareAndSet(false, true)) {
                return;
            }
            if (failed[0] || sets[0] == null || sets[1] == null) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
                return;
            }
            ArrayList<String> common = new ArrayList<>();
            for (String chatId : sets[1]) {
                if (sets[0].contains(chatId) && !common.contains(chatId)) {
                    common.add(chatId);
                }
            }
            FlashBridge.loadChats(common, chats -> {
                ArrayList<TLGen_Chat> visible = new ArrayList<>();
                for (TLGen_Chat chat : chats) {
                    // "Groups in common" is groups only (basic +
                    // megagroup/forum): direct chats and broadcast
                    // channels are not common groups -- a shared
                    // channel used to list here and inflate the
                    // count (2026-12-28 audit). loadChats
                    // placeholders are basic chats with no title.
                    boolean broadcastChannel =
                            chat instanceof TLGen_Chat_channel
                            && ((TLGen_Chat_channel) chat).broadcast;
                    if (!broadcastChannel
                            && !(chat instanceof TLGen_Chat_community)
                            && chat.title != null
                            && !chat.title.isEmpty()) {
                        visible.add(chat);
                    }
                }
                // Real max_id/limit pagination: the adapter pages
                // by the last chat id and ends when a page comes
                // back short. Ignoring both returned everything
                // every time (and exactly-limit totals looped).
                int from = 0;
                if (maxId != 0) {
                    from = visible.size();
                    for (int i = 0; i < visible.size(); i++) {
                        if (visible.get(i).id == maxId) {
                            from = i + 1;
                            break;
                        }
                    }
                }
                final int pageLimit = Math.max(1,
                        Math.min(limit <= 0 ? 100 : limit, 100));
                final int to = Math.min(visible.size(), from + pageLimit);
                TLGen_messages_Chats res = new TLGen_messages_Chats_chats();
                res.chats.addAll(visible.subList(from, to));
                res.count = visible.size();
                FlashBridge.ok(cb, res);
            });
        };
        String[] userIds = {otherId, me};
        for (int i = 0; i < 2; i++) {
            final int index = i;
            try {
                FlashBridge.client().select("chat_members",
                        "user_id=eq." + userIds[i] + "&select=chat_id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                java.util.LinkedHashSet<String> ids =
                                        new java.util.LinkedHashSet<>();
                                for (int j = 0; j < rows.length(); j++) {
                                    JSONObject row = rows.optJSONObject(j);
                                    if (row != null) {
                                        ids.add(row.optString("chat_id"));
                                    }
                                }
                                sets[index] = ids;
                                join.run();
                            }
                            @Override public void onError(int c, String m) {
                                failed[0] = true;
                                join.run();
                            }
                        });
            } catch (Exception e) {
                failed[0] = true;
                join.run();
            }
        }
    }

    // ---------- stickers / emoji ----------

    static String[] standardReactions() {
        return new String[]{"❤", "👍", "👎", "🔥", "🥰", "👏", "😁", "🤔", "🤯",
                "😱", "🤬", "😢", "🎉", "🤩", "🤮", "💩", "🙏", "👌", "🕊", "🤡",
                "🥱", "🥴", "😍", "🐳", "❤‍🔥", "🌚", "🌭", "💯", "🤣", "⚡",
                "🍌", "🏆", "💔", "🤨", "😐", "🍓", "🍾", "💋", "🖕", "😈",
                "😴", "😭", "🤓", "👻", "👨‍💻", "👀", "🎃", "🙈", "😇", "😨",
                "🤝", "✍", "🤗", "🫡", "🎅", "🎄", "☃", "💅", "🤪", "🗿",
                "🆒", "💘", "🙉", "🦄", "😘", "💊", "🙊", "😎", "👾", "🤷‍♂",
                "🤷", "🤷‍♀", "😡"};
    }

    private static TLGen_EmojiKeywordsDifference emojiKeywords(
            String lang) {
        TLGen_EmojiKeywordsDifference res =
                new TLGen_EmojiKeywordsDifference();
        res.lang_code = lang == null || lang.isEmpty() ? "en" : lang;
        res.from_version = 0;
        res.version = 47;
        String[][] pairs = {
            {"heart love", "❤"}, {"like thumbs up", "👍"},
            {"dislike thumbs down", "👎"}, {"fire hot", "🔥"},
            {"love smile", "🥰"}, {"clap applause", "👏"},
            {"smile grin", "😁"}, {"think hmm", "🤔"},
            {"mind blown wow", "🤯"}, {"scream scared", "😱"},
            {"angry swear", "🤬"}, {"cry sad tear", "😢"},
            {"party celebrate", "🎉"}, {"star eyes wow", "🤩"},
            {"sick vomit", "🤮"}, {"poop", "💩"},
            {"pray please thanks", "🙏"}, {"ok perfect", "👌"},
            {"dove peace", "🕊"}, {"clown", "🤡"},
            {"yawn tired", "🥱"}, {"woozy drunk", "🥴"},
            {"heart eyes love", "😍"}, {"whale", "🐳"},
            {"heart fire passion", "❤‍🔥"}, {"moon", "🌚"},
            {"hotdog", "🌭"}, {"hundred perfect", "💯"},
            {"laugh lol", "🤣"}, {"lightning flash", "⚡"},
            {"banana", "🍌"}, {"trophy win", "🏆"},
            {"broken heart", "💔"}, {"suspicious", "🤨"},
            {"neutral", "😐"}, {"strawberry", "🍓"},
            {"champagne party", "🍾"}, {"kiss lips", "💋"},
            {"middle finger", "🖕"}, {"devil evil", "😈"},
            {"sleep", "😴"}, {"cry sob", "😭"},
            {"nerd glasses", "🤓"}, {"ghost", "👻"},
            {"computer work", "👨‍💻"}, {"eyes look", "👀"},
            {"pumpkin halloween", "🎃"}, {"see no evil monkey", "🙈"},
            {"angel innocent", "😇"}, {"fear scared", "😨"},
            {"handshake deal", "🤝"}, {"write hand", "✍"},
            {"hug", "🤗"}, {"salute respect", "🫡"},
            {"santa christmas", "🎅"}, {"christmas tree", "🎄"},
            {"snowman winter", "☃"}, {"nails polish", "💅"},
            {"crazy zany", "🤪"}, {"moai stone", "🗿"},
            {"cool", "🆒"}, {"heart arrow cupid", "💘"},
            {"hear no evil monkey", "🙉"}, {"unicorn", "🦄"},
            {"kiss", "😘"}, {"pill medicine", "💊"},
            {"speak no evil monkey", "🙊"}, {"cool sunglasses", "😎"},
            {"alien monster game", "👾"}, {"shrug man", "🤷‍♂"},
            {"shrug", "🤷"}, {"shrug woman", "🤷‍♀"},
            {"angry mad", "😡"},
            {"flag egypt", "🇪🇬"}, {"flag saudi", "🇸🇦"},
            {"flag palestine", "🇵🇸"}, {"flag usa america", "🇺🇸"},
            {"flag uk britain", "🇬🇧"}, {"flag france", "🇫🇷"},
            {"flag germany", "🇩🇪"}, {"flag italy", "🇮🇹"},
            {"flag spain", "🇪🇸"}, {"flag russia", "🇷🇺"},
            {"flag ukraine", "🇺🇦"}, {"flag turkey", "🇹🇷"},
            {"flag india", "🇮🇳"}, {"flag japan", "🇯🇵"},
            {"flag china", "🇨🇳"}, {"flag korea", "🇰🇷"},
            {"flag brazil", "🇧🇷"}, {"flag canada", "🇨🇦"},
            {"flag australia", "🇦🇺"}, {"flag uae emirates", "🇦🇪"},
            {"flag kuwait", "🇰🇼"}, {"flag qatar", "🇶🇦"},
            {"flag morocco", "🇲🇦"}, {"flag algeria", "🇩🇿"},
            {"flag tunisia", "🇹🇳"}, {"flag iraq", "🇮🇶"},
            {"flag syria", "🇸🇾"}, {"flag lebanon", "🇱🇧"},
            {"flag jordan", "🇯🇴"}, {"flag yemen", "🇾🇪"},
            {"flag sudan", "🇸🇩"}, {"flag libya", "🇱🇾"},
        };
        for (String[] pair : pairs) {
            for (String word : pair[0].split(" ")) {
                TLGen_EmojiKeyword_emojiKeyword keyword =
                        new TLGen_EmojiKeyword_emojiKeyword();
                keyword.keyword = word;
                keyword.emoticons.add(pair[1]);
                res.keywords.add(keyword);
            }
        }
        return res;
    }

    private static void setDirectMessages(String chatId, boolean enabled,
                                          long stars,
                                          RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHAT_ID_INVALID");
            return;
        }
        try {
            FlashBridge.client().rpc("flash_set_direct_messages",
                    new JSONObject().put("p_chat", chatId)
                            .put("p_enabled", enabled)
                            .put("p_stars", enabled ? stars : 0),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            JSONObject result = row == null ? null
                                    : row.optJSONObject(
                                            "flash_set_direct_messages");
                            if (result == null && row != null
                                    && row.has("channel")) {
                                result = row;
                            }
                            TLGen_Updates_updates res = new TLGen_Updates_updates();
                            if (result != null) {
                                JSONObject channel = result
                                        .optJSONObject("channel");
                                JSONObject mono = result
                                        .optJSONObject("monoforum");
                                if (channel != null) {
                                    res.chats.add(FlashBridge
                                            .toChat(channel, 0));
                                }
                                if (mono != null) {
                                    res.chats.add(FlashBridge
                                            .toChat(mono, 0));
                                }
                            }
                            FlashBridge.ok(cb, res);
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            settingsError(cb, code, msg);
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static TLGen_StatsAbsValueAndPrev absValue(double v) {
        TLGen_StatsAbsValueAndPrev value =
                new TLGen_StatsAbsValueAndPrev();
        value.current = v;
        value.previous = v;
        return value;
    }

    private static TLGen_StatsGraph graphError() {
        // Original screen treats statsGraphError as "no chart" and
        // skips it; an empty-columns graph crashed chart parsing and
        // left Loading stats forever (2026-12-27).
        TLGen_StatsGraph_statsGraphError graph =
                new TLGen_StatsGraph_statsGraphError();
        graph.error = "NO_DATA";
        return graph;
    }

    private static TLGen_StatsGraph dailyGraph(
            java.util.TreeMap<Long, Long> byDay, String name) {
        if (byDay.isEmpty()) return graphError();
        StringBuilder x = new StringBuilder("[\"x\"");
        StringBuilder y = new StringBuilder("[\"y0\"");
        for (java.util.Map.Entry<Long, Long> e : byDay.entrySet()) {
            x.append(',').append(e.getKey() * 1000L);
            y.append(',').append(e.getValue());
        }
        TLGen_StatsGraph_statsGraph graph = new TLGen_StatsGraph_statsGraph();
        graph.json = new TLGen_DataJSON();
        graph.json.data = "{\"columns\":[" + x + "]," + y
                + "],\"types\":{\"x\":\"x\",\"y0\":\"line\"},"
                + "\"names\":{\"y0\":\"" + name + "\"},"
                + "\"colors\":{\"y0\":\"#327FE5\"}}";
        return graph;
    }

    private static void chatStats(String chatId, boolean broadcast,
                                  RequestDelegate cb) {
        if (chatId == null) {
            buildStats(null, broadcast, new JSONArray(),
                    new JSONArray(), cb);
            return;
        }
        // Parallel real-data load with a short total deadline: the
        // old sequential selects could sit on "Loading stats..." for
        // up to a minute (30 s deadline each). Both fire together;
        // whichever answers paints the original stats screen, and a
        // slow/failed leg answers with what arrived instead of
        // hanging. Reopening retries for fresh numbers.
        final JSONArray[] membersBox = {null};
        final JSONArray[] messagesBox = {null};
        final java.util.concurrent.atomic.AtomicBoolean answered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable finish = () -> {
            if (membersBox[0] == null || messagesBox[0] == null) return;
            if (!answered.compareAndSet(false, true)) return;
            buildStats(chatId, broadcast, membersBox[0],
                    messagesBox[0], cb);
        };
        FlashBridge.client().select("chat_members",
                "chat_id=eq." + chatId + "&select=user_id,is_muted,joined_at",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray members) {
                        membersBox[0] = members;
                        finish.run();
                    }
                    @Override public void onError(int c, String m) {
                        membersBox[0] = new JSONArray();
                        finish.run();
                    }
                });
        // Recent Posts identity is the server seq (the TL message
        // id everywhere else). The old select omitted seq (and
        // created_at, which buildStats reads), so intId() fell
        // back to a UUID hash whenever the seq was not already
        // cached/persisted on this device; channels.getMessages
        // then returned the post under its seq id, the original
        // screen's id map never matched, and its bottom progress
        // cell spun forever re-requesting the same batch.
        // seq.desc rides messages_chat_seq_idx (chat_id, seq desc);
        // deleted posts are not recent posts.
        FlashBridge.client().select("messages",
                "chat_id=eq." + chatId
                        + "&deleted_at=is.null"
                        + "&select=id,seq,created_at,views_count,"
                        + "forwards_count,sender_id"
                        + "&order=seq.desc&limit=50",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray messages) {
                        messagesBox[0] = messages;
                        finish.run();
                    }
                    @Override public void onError(int c, String m) {
                        messagesBox[0] = new JSONArray();
                        finish.run();
                    }
                });
        // Hard 8 s ceiling: answer with whatever arrived (real
        // partial data beats an endless Loading screen).
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
            if (membersBox[0] == null) membersBox[0] = new JSONArray();
            if (messagesBox[0] == null) messagesBox[0] = new JSONArray();
            finish.run();
        }, 8000);
    }

    private static void buildStats(String chatId, boolean broadcast,
                                   JSONArray members, JSONArray messages,
                                   RequestDelegate cb) {
        int now = (int) (System.currentTimeMillis() / 1000);
        TLGen_StatsDateRangeDays period =
                new TLGen_StatsDateRangeDays();
        period.min_date = now - 7 * 86400;
        period.max_date = now;
        long views = 0, forwards = 0;
        HashSet<String> posters = new HashSet<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null) continue;
            views += msg.optLong("views_count", 0);
            forwards += msg.optLong("forwards_count", 0);
            String sender = msg.optString("sender_id", "");
            if (!sender.isEmpty()) posters.add(sender);
        }
        int posts = Math.max(1, messages.length());
        java.util.TreeMap<Long, Long> joinsByDay = new java.util.TreeMap<>();
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member == null) continue;
            long joined = FlashBridge.epochSeconds(
                    member.optString("joined_at", null));
            if (joined > 0) {
                long day = joined - (joined % 86400);
                joinsByDay.put(day, joinsByDay.getOrDefault(day, 0L) + 1);
            }
        }
        java.util.TreeMap<Long, Long> cumulative = new java.util.TreeMap<>();
        long running = 0;
        for (java.util.Map.Entry<Long, Long> e : joinsByDay.entrySet()) {
            running += e.getValue();
            cumulative.put(e.getKey(), running);
        }
        java.util.TreeMap<Long, Long> viewsByDay = new java.util.TreeMap<>();
        java.util.TreeMap<Long, Long> msgsByDay = new java.util.TreeMap<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null) continue;
            long created = FlashBridge.epochSeconds(
                    msg.optString("created_at", null));
            if (created > 0) {
                long day = created - (created % 86400);
                viewsByDay.put(day, viewsByDay.getOrDefault(day, 0L)
                        + msg.optLong("views_count", 0));
                msgsByDay.put(day, msgsByDay.getOrDefault(day, 0L) + 1);
            }
        }
        if (broadcast) {
            TLGen_stats_BroadcastStats stats =
                    new TLGen_stats_BroadcastStats();
            stats.period = period;
            stats.followers = absValue(members.length());
            stats.views_per_post = absValue((double) views / posts);
            stats.shares_per_post = absValue((double) forwards / posts);
            stats.reactions_per_post = absValue(0);
            stats.views_per_story = absValue(0);
            stats.shares_per_story = absValue(0);
            stats.reactions_per_story = absValue(0);
            TLGen_StatsPercentValue notifications =
                    new TLGen_StatsPercentValue();
            int muted = 0;
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null
                        && member.optBoolean("is_muted", false)) muted++;
            }
            notifications.part = members.length() - muted;
            notifications.total = members.length();
            stats.enabled_notifications = notifications;
            stats.growth_graph = dailyGraph(cumulative, "Followers");
            stats.followers_graph = dailyGraph(joinsByDay, "New followers");
            stats.mute_graph = graphError();
            stats.top_hours_graph = graphError();
            stats.interactions_graph = dailyGraph(viewsByDay, "Views");
            stats.iv_interactions_graph = graphError();
            stats.views_by_source_graph = graphError();
            stats.new_followers_by_source_graph = graphError();
            stats.languages_graph = graphError();
            stats.reactions_by_emotion_graph = graphError();
            stats.story_interactions_graph = graphError();
            stats.story_reactions_by_emotion_graph = graphError();
            HashSet<Integer> seenPostIds = new HashSet<>();
            for (int i = 0; i < messages.length(); i++) {
                JSONObject msg = messages.optJSONObject(i);
                if (msg == null) continue;
                // messageIdOf registers uuid<->seq and returns the
                // same id toMessage() will use for this post, so
                // the screen can always attach the loaded message.
                int msgId = FlashBridge.messageIdOf(msg);
                if (msgId <= 0 || !seenPostIds.add(msgId)) continue;
                TLGen_PostInteractionCounters_postInteractionCountersMessage counter =
                        new TLGen_PostInteractionCounters_postInteractionCountersMessage();
                counter.msg_id = msgId;
                counter.views = (int) msg.optLong("views_count", 0);
                counter.forwards =
                        (int) msg.optLong("forwards_count", 0);
                stats.recent_posts_interactions.add(counter);
            }
            FlashBridge.ok(cb, stats);
        } else {
            TLGen_stats_MegagroupStats stats =
                    new TLGen_stats_MegagroupStats();
            stats.period = period;
            stats.members = absValue(members.length());
            stats.messages = absValue(messages.length());
            stats.viewers = absValue(members.length());
            stats.posters = absValue(posters.size());
            stats.growth_graph = dailyGraph(cumulative, "Members");
            stats.members_graph = dailyGraph(joinsByDay, "New members");
            stats.new_members_by_source_graph = graphError();
            stats.languages_graph = graphError();
            stats.messages_graph = dailyGraph(msgsByDay, "Messages");
            stats.actions_graph = graphError();
            stats.top_hours_graph = graphError();
            stats.weekdays_graph = graphError();
            FlashBridge.ok(cb, stats);
        }
    }

    private static void channelRecommendations(String chatId,
                                               RequestDelegate cb) {
        // Similar channels: other public channels on our server.
        FlashBridge.client().select("chats",
                "type=eq.channel&is_public=eq.true&select=*&limit=20",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_messages_Chats res =
                                new TLGen_messages_Chats_chats();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null || (chatId != null
                                    && chatId.equals(
                                            row.optString("id")))) {
                                continue;
                            }
                            res.chats.add(FlashBridge.toChat(row, 0));
                        }
                        res.count = res.chats.size();
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.ok(cb, new TLGen_messages_Chats_chats());
                    }
                });
    }

    // ---- sticker session cache (kills the polling storm) ----
    private static final long STICKER_CACHE_TTL_MS = 3_600_000L;
    // Per account slot: installed/visible packs are viewer-scoped, so
    // account B must never be served account A's cached pack list
    // after a switch (multi-account isolation).
    private static final JSONArray[] stickerPacksCache = new JSONArray[4];
    private static final long[] stickerPacksCacheAt = new long[4];
    private static final boolean[] stickerPacksInFlight = new boolean[4];
    @SuppressWarnings("unchecked")
    private static final java.util.List<RequestDelegate>[] stickerWaiters =
            new java.util.List[4];
    @SuppressWarnings("unchecked")
    private static final java.util.concurrent.ConcurrentHashMap<String, JSONArray>[]
            stickerItemsCache = new java.util.concurrent.ConcurrentHashMap[4];
    private static final long[] stickerItemsCacheAt = new long[4];
    static {
        for (int i = 0; i < 4; i++) {
            stickerWaiters[i] = new java.util.ArrayList<>();
            stickerItemsCache[i] =
                    new java.util.concurrent.ConcurrentHashMap<>();
        }
    }

    static void invalidateStickerCache() {
        stickerPacksCache[FlashBridge.currentAccount()] = null;
        stickerPacksCacheAt[FlashBridge.currentAccount()] = 0;
        stickerItemsCache[FlashBridge.currentAccount()].clear();
        stickerItemsCacheAt[FlashBridge.currentAccount()] = 0;
    }

    private static String stickerPacksHash(JSONArray rows) {
        long hash = rows == null ? 0 : rows.length();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) {
                    hash = hash * 31 + row.optInt("hash", 1);
                    hash = hash * 31 + row.optInt("count", 0);
                }
            }
        }
        return String.valueOf(hash);
    }

    private static void answerAllStickers(JSONArray rows, boolean emojiOnly,
            RequestDelegate cb) {
        TLGen_messages_AllStickers_allStickers res =
                new TLGen_messages_AllStickers_allStickers();
        res.hash2 = Long.parseLong(stickerPacksHash(rows));
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String kind = row.optString("kind", "");
                boolean emoji = "emoji".equals(kind)
                        || "custom_emoji".equals(kind);
                if (emojiOnly == emoji || !emojiOnly) {
                    res.sets.add(toStickerSet(row));
                }
            }
        }
        FlashBridge.ok(cb, res);
    }

    private static void allStickers(boolean emojiOnly, RequestDelegate cb) {
        JSONArray cached = stickerPacksCache[FlashBridge.currentAccount()];
        if (cached != null
                && System.currentTimeMillis() - stickerPacksCacheAt[FlashBridge.currentAccount()]
                        < STICKER_CACHE_TTL_MS) {
            answerAllStickers(cached, emojiOnly, cb);
            return;
        }
        synchronized (FlashChats.class) {
            if (stickerPacksInFlight[FlashBridge.currentAccount()]) {
                // Coalesce: the original loader fires this from
                // several surfaces at once; one fetch answers all,
                // each waiter delivered as its own account.
                final int waiterAccount = FlashBridge.currentAccount();
                stickerWaiters[FlashBridge.currentAccount()].add((res, err) ->
                        FlashSupabaseClient.withAccount(waiterAccount,
                                () -> allStickers(emojiOnly, cb)));
                return;
            }
            stickerPacksInFlight[FlashBridge.currentAccount()] = true;
        }
        fetchAllStickers(emojiOnly, cb);
    }

    private static void fetchAllStickers(boolean emojiOnly, RequestDelegate cb) {
        // Flash packs store kind=custom_emoji; filtering kind=emoji
        // returned zero rows, so custom sets never joined the picker
        // alongside the standard set.
        // One unfiltered fetch serves sticker + emoji kinds from
        // cache; empty result is cached too (never retry-looped).
        FlashBridge.client().select("sticker_packs", "select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        stickerPacksCache[FlashBridge.currentAccount()] = rows == null
                                ? new JSONArray() : rows;
                        stickerPacksCacheAt[FlashBridge.currentAccount()] = System.currentTimeMillis();
                        finishStickerFetch();
                        answerAllStickers(stickerPacksCache[FlashBridge.currentAccount()], emojiOnly, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        // Cache the empty answer briefly so a failing
                        // endpoint is not polled by the original
                        // loader; next panel open after TTL retries.
                        stickerPacksCache[FlashBridge.currentAccount()] = new JSONArray();
                        stickerPacksCacheAt[FlashBridge.currentAccount()] = System.currentTimeMillis()
                                - STICKER_CACHE_TTL_MS + 60_000L;
                        finishStickerFetch();
                        answerAllStickers(stickerPacksCache[FlashBridge.currentAccount()], emojiOnly, cb);
                    }
                });
    }

    private static void finishStickerFetch() {
        java.util.List<RequestDelegate> waiters;
        synchronized (FlashChats.class) {
            stickerPacksInFlight[FlashBridge.currentAccount()] = false;
            waiters = new java.util.ArrayList<>(stickerWaiters[FlashBridge.currentAccount()]);
            stickerWaiters[FlashBridge.currentAccount()].clear();
        }
        for (RequestDelegate waiter : waiters) {
            try { waiter.run(null, null); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject cachedStickerPack(
            TLGen_InputStickerSet input) {
        JSONArray rows = stickerPacksCache[FlashBridge.currentAccount()];
        if (rows == null
                || System.currentTimeMillis() - stickerPacksCacheAt[FlashBridge.currentAccount()]
                        >= STICKER_CACHE_TTL_MS) {
            return null;
        }
        String wantId = null;
        String wantName = null;
        if (input instanceof TLGen_InputStickerSet_inputStickerSetID) {
            wantId = FlashBridge.uuidForLong(
                    ((TLGen_InputStickerSet_inputStickerSetID) input).id);
        } else if (input instanceof TLGen_InputStickerSet_inputStickerSetShortName) {
            wantName = ((TLGen_InputStickerSet_inputStickerSetShortName) input).short_name;
        } else {
            return null;
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            if (wantId != null && wantId.equals(row.optString("id"))) {
                return row;
            }
            if (wantName != null
                    && wantName.equals(row.optString("short_name"))) {
                return row;
            }
        }
        return null;
    }

    private static void answerStickerSet(JSONObject pack, JSONArray items,
            RequestDelegate cb) {
        TLRPC.TL_messages_stickerSet res =
                new TLRPC.TL_messages_stickerSet();
        res.set = toStickerSet(pack);
        res.set.count = items == null ? 0 : items.length();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                TLRPC.TL_document doc = FlashFiles.document(
                        stickerItemMedia(item));
                if (doc != null) {
                    doc.id = FlashBridge.longId(item.optString("id"));
                    doc.access_hash = doc.id;
                    res.documents.add(doc);
                }
                TLGen_StickerPack stickerPack =
                        new TLGen_StickerPack();
                stickerPack.emoticon = item.optString("emoji", "");
                stickerPack.documents.add(
                        FlashBridge.longId(item.optString("id")));
                res.packs.add(stickerPack);
            }
        }
        FlashBridge.ok(cb, res);
    }

    private static TLRPC.TL_stickerSet toStickerSet(JSONObject row) {
        TLRPC.TL_stickerSet set = new TLRPC.TL_stickerSet();
        set.id = FlashBridge.longId(row.optString("id"));
        set.access_hash = set.id;
        set.title = row.optString("title", "");
        set.short_name = row.optString("short_name", "");
        set.count = row.optInt("count", 0);
        set.hash = row.optInt("hash", 1);
        set.official = row.optBoolean("is_official", false);
        String kind = row.optString("kind", "");
        set.emojis = "emoji".equals(kind) || "custom_emoji".equals(kind);
        set.installed = true;
        return set;
    }

    private static void getStickerSet(TLGen_InputStickerSet input,
                                      RequestDelegate cb) {
        // Cached pack (by id or short_name) + cached items: opening
        // the sticker panel / a pack link must not re-query both
        // tables every time (25.5k sticker_items calls measured).
        JSONObject cachedPack = cachedStickerPack(input);
        if (cachedPack != null) {
            JSONArray items = stickerItemsCache[FlashBridge.currentAccount()].get(
                    cachedPack.optString("id"));
            if (items != null
                    && System.currentTimeMillis() - stickerItemsCacheAt[FlashBridge.currentAccount()]
                            < STICKER_CACHE_TTL_MS) {
                answerStickerSet(cachedPack, items, cb);
                return;
            }
        }
        String filter;
        if (input instanceof TLGen_InputStickerSet_inputStickerSetShortName) {
            filter = "short_name=eq." + FlashExtra.encode(
                    ((TLGen_InputStickerSet_inputStickerSetShortName) input).short_name)
                    + "&select=*";
        } else if (input instanceof TLGen_InputStickerSet_inputStickerSetID) {
            String id = FlashBridge.uuidForLong(
                    ((TLGen_InputStickerSet_inputStickerSetID) input).id);
            filter = "id=eq." + id + "&select=*";
        } else {
            TLRPC.TL_messages_stickerSet empty = new TLRPC.TL_messages_stickerSet();
            empty.set = new TLRPC.TL_stickerSet();
            empty.set.title = "";
            empty.set.short_name = "";
            FlashBridge.ok(cb, empty);
            return;
        }
        FlashBridge.client().select("sticker_packs", filter,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject pack = rows.length() > 0 ? rows.optJSONObject(0) : null;
                        if (pack == null) {
                            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                            return;
                        }
                        JSONArray cachedItems = stickerItemsCache[FlashBridge.currentAccount()].get(
                                pack.optString("id"));
                        if (cachedItems != null
                                && System.currentTimeMillis()
                                        - stickerItemsCacheAt[FlashBridge.currentAccount()]
                                        < STICKER_CACHE_TTL_MS) {
                            answerStickerSet(pack, cachedItems, cb);
                            return;
                        }
                        FlashBridge.client().select("sticker_items",
                                "pack_id=eq." + pack.optString("id")
                                        + "&select=*&order=sort_order.asc",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray items) {
                                        stickerItemsCache[FlashBridge.currentAccount()].put(
                                                pack.optString("id"),
                                                items == null
                                                        ? new JSONArray()
                                                        : items);
                                        stickerItemsCacheAt[FlashBridge.currentAccount()] =
                                                System.currentTimeMillis();
                                        TLRPC.TL_messages_stickerSet res =
                                                new TLRPC.TL_messages_stickerSet();
                                        res.set = toStickerSet(pack);
                                        res.set.count = items.length();
                                        for (int i = 0; i < items.length(); i++) {
                                            JSONObject item = items.optJSONObject(i);
                                            if (item == null) continue;
                                            TLRPC.TL_document doc =
                                                    FlashFiles.document(
                                                            stickerItemMedia(item));
                                            if (doc != null) {
                                                // Merge: same document id
                                                // everywhere as FlashThemes
                                                // (item row id), so packs
                                                // below reference documents
                                                // actually in this response
                                                // after create/add/thumb.
                                                doc.id = FlashBridge.longId(
                                                        item.optString("id"));
                                                doc.access_hash = doc.id;
                                                res.documents.add(doc);
                                            }
                                            TLGen_StickerPack stickerPack =
                                                    new TLGen_StickerPack();
                                            stickerPack.emoticon =
                                                    item.optString("emoji", "");
                                            stickerPack.documents.add(
                                                    FlashBridge.longId(
                                                            item.optString("id")));
                                            res.packs.add(stickerPack);
                                        }
                                        FlashBridge.ok(cb, res);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                                    }
                                });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void installStickerSet(TLGen_InputStickerSet input, boolean install,
                                          RequestDelegate cb) {
        stickerSetUuid(input, packId -> {
        if (packId == null) {
            FlashBridge.ok(cb, new TLGen_messages_StickerSetInstallResult_stickerSetInstallResultSuccess());
            return;
        }
        String me = FlashBridge.client().getUserId();
        if (install) {
            try {
                JSONObject row = new JSONObject()
                        .put("user_id", me).put("pack_id", packId);
                FlashBridge.client().upsert("installed_sticker_packs",
                        "user_id,pack_id", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                invalidateStickerCache();
                                FlashBridge.ok(cb,
                                        new TLGen_messages_StickerSetInstallResult_stickerSetInstallResultSuccess());
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        } else {
            FlashBridge.client().delete("installed_sticker_packs",
                    "user_id=eq." + me + "&pack_id=eq." + packId,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            invalidateStickerCache();
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        }
        });
    }

    private static JSONObject stickerItemMedia(JSONObject item) {
        if (item == null) return null;
        JSONObject media = item.optJSONObject("media");
        if (media != null && !media.optString("path", "").isEmpty()) return media;
        String path = item.optString("path", "");
        if (path.isEmpty()) return null;
        boolean customEmoji = item.optBoolean("is_custom_emoji", false);
        media = FlashFiles.mediaJson(
                item.optString("bucket", "media"), path,
                item.optString("mime_type", "application/x-tgsticker"),
                item.optInt("width", 512), item.optInt("height", 512), 0,
                item.optLong("size_bytes", 0), "",
                customEmoji ? "custom_emoji" : "sticker");
        try {
            media.put("emoji", item.optString("emoji", ""));
            media.put("stickerset_id", FlashBridge.longId(
                    item.optString("pack_id", "")));
            media.put("free", item.optBoolean("is_free", true));
            media.put("text_color",
                    item.optBoolean("text_color", false));
        } catch (Exception ignored) {}
        return media;
    }

    private interface PackCallback { void onPack(String packId); }

    private static void stickerSetUuid(TLGen_InputStickerSet input,
                                       PackCallback callback) {
        if (input instanceof TLGen_InputStickerSet_inputStickerSetID) {
            callback.onPack(FlashBridge.uuidForLong(
                    ((TLGen_InputStickerSet_inputStickerSetID) input).id));
            return;
        }
        if (input instanceof TLGen_InputStickerSet_inputStickerSetShortName) {
            String name = ((TLGen_InputStickerSet_inputStickerSetShortName) input).short_name;
            FlashBridge.client().select("sticker_packs",
                    "short_name=eq." + FlashExtra.encode(name == null ? "" : name)
                            + "&select=id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            callback.onPack(row == null ? null
                                    : row.optString("id", null));
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onPack(null);
                        }
                    });
            return;
        }
        callback.onPack(null);
    }

    private static void createStickerSet(
            TLMethod_stickers_createStickerSet req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        // Original short names keep their case in the link
        // (addstickers/MyPack); uniqueness is case-insensitive
        // server-side. slug stays the lowercase form.
        String shortName = req.short_name == null ? ""
                : req.short_name.trim();
        if (me == null || shortName.isEmpty()
                || req.stickers == null || req.stickers.isEmpty()) {
            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
            return;
        }
        try {
            String[] thumbRef = req.thumb == null ? null
                    : FlashFiles.parseReference(req.thumb.file_reference);
            JSONObject pack = new JSONObject()
                    .put("slug", shortName.toLowerCase())
                    .put("short_name", shortName)
                    .put("title", req.title == null ? "" : req.title)
                    .put("owner_id", me)
                    .put("kind", req.emojis ? "custom_emoji"
                            : req.masks ? "masks" : "stickers")
                    .put("pack_format", req.emojis ? "emoji"
                            : req.masks ? "masks" : "static")
                    // In-app editor packs publish immediately, like
                    // the original; @stickers drafts publish via
                    // /publish on the server instead.
                    .put("is_active", true)
                    .put("published_at",
                            new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                                    java.util.Locale.ROOT)
                                    .format(new java.util.Date()));
            if (thumbRef != null) {
                pack.put("cover_url", thumbRef[1]);
            }
            FlashBridge.client().insert("sticker_packs", pack,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject created = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (created == null) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                                return;
                            }
                            String packId = created.optString("id");
                            insertStickerItems(packId, req.stickers, req.emojis,
                                    0, () -> {
                                        // Creator gets it installed, like
                                        // the original flow.
                                        try {
                                            JSONObject installed = new JSONObject()
                                                    .put("user_id", me)
                                                    .put("pack_id", packId);
                                            FlashBridge.client().upsert(
                                                    "installed_sticker_packs",
                                                    "user_id,pack_id", installed,
                                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                                        @Override public void onSuccess(JSONArray r) {
                                                            invalidateStickerCache();
                                                            getStickerSetById(packId, cb);
                                                        }
                                                        @Override public void onError(int c, String m) {
                                                            invalidateStickerCache();
                                                            getStickerSetById(packId, cb);
                                                        }
                                                    });
                                        } catch (Exception e) {
                                            getStickerSetById(packId, cb);
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 400, "STICKERSET_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void getStickerSetById(String packId, RequestDelegate cb) {
        TLGen_InputStickerSet_inputStickerSetID input = new TLGen_InputStickerSet_inputStickerSetID();
        input.id = FlashBridge.longId(packId);
        input.access_hash = input.id;
        getStickerSet(input, cb);
    }

    private static void insertStickerItems(
            String packId, ArrayList<TLRPC.TL_inputStickerSetItem> items,
            boolean customEmoji, int index, Runnable done) {
        if (index >= items.size()) {
            done.run();
            return;
        }
        insertStickerItem(packId, items.get(index), customEmoji, index,
                () -> insertStickerItems(packId, items, customEmoji,
                        index + 1, done));
    }

    private static void insertStickerItem(String packId,
                                          TLRPC.TL_inputStickerSetItem item,
                                          boolean customEmoji, int sortOrder,
                                          Runnable done) {
        if (item == null || item.document == null) {
            done.run();
            return;
        }
        String[] ref = FlashFiles.parseReference(item.document.file_reference);
        if (ref == null) {
            done.run();
            return;
        }
        try {
            JSONObject row = new JSONObject()
                    .put("pack_id", packId)
                    .put("document_id", String.valueOf(item.document.id))
                    .put("emoji", item.emoji == null ? "" : item.emoji)
                    .put("bucket", ref[0])
                    .put("path", ref[1])
                    .put("mime_type", ref[2])
                    .put("size_bytes", parseLongSafe(ref[3]))
                    .put("width", parseIntSafe(ref[4], 512))
                    .put("height", parseIntSafe(ref[5], 512))
                    .put("is_custom_emoji", customEmoji)
                    .put("is_animated",
                            ref[2].contains("tgsticker"))
                    .put("is_video", ref[2].startsWith("video/"))
                    .put("sort_order", sortOrder);
            FlashBridge.client().upsert("sticker_items",
                    "pack_id,document_id", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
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

    private static int parseIntSafe(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String value) {
        try { return Long.parseLong(value); } catch (Exception e) { return 0; }
    }

    private static void deleteStickerItem(TLGen_InputDocument document,
                                          RequestDelegate cb) {
        if (document == null) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        String itemUuid = FlashBridge.uuidForLong(document.id);
        FlashBridge.client().delete("sticker_items",
                itemUuid != null ? "id=eq." + itemUuid
                        : "document_id=eq." + document.id,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() == 0) {
                            FlashBridge.err(cb, 403, "STICKER_INVALID");
                            return;
                        }
                        invalidateStickerCache();
                        FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                    }
                });
    }

    private static void moveStickerItem(TLGen_InputDocument document,
                                        int position, RequestDelegate cb) {
        if (document == null) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        try {
            JSONObject patch = new JSONObject().put("sort_order", position);
            String itemUuid = FlashBridge.uuidForLong(document.id);
            FlashBridge.client().update("sticker_items",
                    itemUuid != null ? "id=eq." + itemUuid
                            : "document_id=eq." + document.id, patch,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            invalidateStickerCache();
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STICKERSET_INVALID");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void addOfficialBadge(
            org.telegram.tgnet.Vector<TLRPC.Document> result) {
        try {
            JSONObject media = FlashFiles.mediaJson("flashassets",
                    "flash_official/representative_badge_x_v2.tgs",
                    "application/x-tgsticker", 512, 512, 0, 1301,
                    "representative_badge_x_v2.tgs", "custom_emoji");
            media.put("emoji", "\u2715");
            media.put("text_color", false);
            media.put("free", true);
            TLRPC.TL_document doc = FlashFiles.document(media);
            if (doc != null) {
                doc.id = FlashBridge.officialIconId();
                doc.access_hash = doc.id;
                result.objects.add(doc);
            }
        } catch (Exception ignored) {}
    }

    private static void customEmojiDocuments(ArrayList<Long> documentIds,
                                             RequestDelegate cb) {
        org.telegram.tgnet.Vector<TLRPC.Document> result =
                new org.telegram.tgnet.Vector<>(TLRPC.Document::TLdeserialize);
        if (documentIds == null || documentIds.isEmpty()) {
            FlashBridge.ok(cb, result);
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        for (Long id : documentIds) {
            String uuid = FlashBridge.uuidForLong(id);
            if (uuid == null && id != null
                    && id == FlashBridge.officialIconId()) {
                uuid = FlashBridge.OFFICIAL_ICON_UUID;
            }
            if (uuid != null) ids.add(uuid);
        }
        if (ids.isEmpty()) {
            FlashBridge.ok(cb, result);
            return;
        }
        boolean wantOfficial = documentIds.contains(
                FlashBridge.officialIconId());
        FlashBridge.client().select("sticker_items",
                "id=in.(" + String.join(",", ids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            // Representative badge: exact bundled
                            // artwork, never the server row's old
                            // lightning/blue-circle file or alt.
                            if (FlashBridge.OFFICIAL_ICON_UUID.equals(
                                    row.optString("id"))) continue;
                            TLRPC.TL_document doc = FlashFiles.document(
                                    stickerItemMedia(row));
                            if (doc != null) {
                                doc.id = FlashBridge.longId(
                                        row.optString("id"));
                                doc.access_hash = doc.id;
                                result.objects.add(doc);
                            }
                        }
                        if (wantOfficial) addOfficialBadge(result);
                        FlashBridge.ok(cb, result);
                    }
                    @Override public void onError(int code, String msg) {
                        if (wantOfficial) addOfficialBadge(result);
                        FlashBridge.ok(cb, result);
                    }
                });
    }


    // ---------- saved (profile) music ----------

    /** messages.getSearchCounters: ONE flash_chat_media_counts
     *  RPC for every requested filter. The old handler ran a full
     *  search per filter (9 searches, each: resolve + messages
     *  select + media-total RPC + buildMessagesResult's
     *  chats/profiles/members/reactions/polls wave) and answered
     *  only when ALL of them answered, so one slow/parked search
     *  wedged the whole profile: no media tabs, blank flicker
     *  grid, skeleton Links (2026-12-31 video). The counts RPC
     *  already returns every key in one row and is the same
     *  source searchMessagesIn uses for its total, so tab counts
     *  and tab contents agree. Topic/saved-peer scopes keep the
     *  per-filter search path (the RPC is chat-wide). Any
     *  failure settles as a silent error (cached counts post,
     *  nothing poisoned) instead of hanging on a skeleton. */
    private static void searchCounters(
            TLMethod_messages_getSearchCounters req, RequestDelegate cb) {
        org.telegram.tgnet.Vector<TLGen_messages_SearchCounter> res =
                new org.telegram.tgnet.Vector<>(
                        TLGen_messages_SearchCounter::TLdeserialize);
        if (req.filters == null || req.filters.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        boolean scoped = req.top_msg_id != 0
                || (req.flags & 4) != 0 && req.saved_peer_id != null;
        if (scoped || req.peer == null) {
            searchCountersBySearch(req, cb);
            return;
        }
        FlashBridge.resolveChatReadOnly(req.peer,
                new FlashBridge.ChatResolver() {
                    @Override public void onChat(String chatId,
                                                 TLGen_Peer peerTl) {
                        try {
                            FlashBridge.client().rpc(
                                    "flash_chat_media_counts",
                                    new JSONObject().put("p_chat", chatId),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) {
                                            JSONObject row = rows.length() > 0
                                                    ? rows.optJSONObject(0)
                                                    : null;
                                            JSONObject counts = row == null
                                                    ? null : row.optJSONObject(
                                                    "flash_chat_media_counts");
                                            if (counts == null) counts = row;
                                            if (counts == null) {
                                                // Not visible to this
                                                // account (yet): settle
                                                // without caching zeros.
                                                searchCountersZero(req, cb);
                                                return;
                                            }
                                            for (TLGen_MessagesFilter filter
                                                    : req.filters) {
                                                TLGen_messages_SearchCounter
                                                        counter = new TLGen_messages_SearchCounter();
                                                counter.filter = filter;
                                                String key =
                                                        mediaCountKey(filter);
                                                counter.count = key == null ? 0
                                                        : Math.max(0, counts
                                                        .optInt(key, 0));
                                                res.objects.add(counter);
                                            }
                                            FlashBridge.ok(cb, res);
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            searchCountersZero(req, cb);
                                        }
                                    });
                        } catch (Exception e) {
                            searchCountersZero(req, cb);
                        }
                    }
                    @Override public void onError() {
                        searchCountersZero(req, cb);
                    }
                });
    }

    private static void searchCountersZero(
            TLMethod_messages_getSearchCounters req, RequestDelegate cb) {
        // Silent error, NOT zero counters: MediaDataController
        // caches a successful counters answer in media_counts_v2
        // and never marks it old, so answering zeros for a
        // transient failure would hide every media tab for good.
        // The error path posts the cached counts instead and
        // caches nothing; the skeleton still settles.
        FlashBridge.errSilent(cb, "FLASH_MEDIA_COUNTS_FAILED");
    }

    private static void searchCountersBySearch(
            TLMethod_messages_getSearchCounters req, RequestDelegate cb) {
        org.telegram.tgnet.Vector<TLGen_messages_SearchCounter> res =
                new org.telegram.tgnet.Vector<>(
                        TLGen_messages_SearchCounter::TLdeserialize);
        final int[] remaining = {req.filters.size()};
        for (TLGen_MessagesFilter filter : req.filters) {
            searchMessages(req.peer, "", 1, req.top_msg_id, filter,
                    0, 0, 0, 0, new ArrayList<>(), null, 0, 0,
                    (req.flags & 4) != 0 ? req.saved_peer_id : null,
                    (response, error) -> {
                        TLGen_messages_SearchCounter counter =
                                new TLGen_messages_SearchCounter();
                        counter.filter = filter;
                        counter.count = response
                                instanceof TLGen_messages_Messages
                                ? ((TLGen_messages_Messages) response).count
                                : 0;
                        synchronized (res) {
                            res.objects.add(counter);
                            if (--remaining[0] == 0) {
                                FlashBridge.ok(cb, res);
                            }
                        }
                    });
        }
    }

    /** channels.getMessageAuthor: author of an anonymous-admin
     *  channel post (original "who posted this" for admins). */
    private static void messageAuthor(String chatId, int seq,
                                      RequestDelegate cb) {
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        // Admin-gated RPC: a direct messages select would hand the
        // anonymous-admin author to every subscriber who asked.
        JSONObject args = new JSONObject();
        try {
            args.put("p_chat", chatId).put("p_seq", seq);
        } catch (Exception ignored) {}
        FlashBridge.client().rpc("flash_message_author", args,
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                JSONObject row = rows.length() > 0
                        ? rows.optJSONObject(0) : null;
                String sender = row == null ? null
                        : FlashBridge.cleanText(
                                row.optString("sender_id", null));
                if (sender == null) {
                    FlashBridge.err(cb, 400, "MSG_ID_INVALID");
                    return;
                }
                FlashBridge.loadProfiles(single(sender), users -> {
                    if (users.isEmpty()) {
                        FlashBridge.err(cb, 400, "USER_ID_INVALID");
                    } else {
                        FlashBridge.ok(cb, users.get(0));
                    }
                });
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.err(cb, 400, "MSG_ID_INVALID");
            }
        });
    }

    /** account.getSavedMusicByID: the requested documents from the
     *  owner's saved music (same flash_saved_music RPC + privacy as
     *  getSavedMusic), filtered to the asked document ids. */
    private static void savedMusicById(
            TLMethod_users_getSavedMusicByID req,
            RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String owner = req.id == null
                || req.id instanceof TLGen_InputUser_inputUserSelf
                ? me : FlashBridge.uuidForLong(req.id.user_id);
        if (owner == null) {
            FlashBridge.ok(cb, new TLGen_users_SavedMusic_savedMusic());
            return;
        }
        java.util.Set<Long> wanted = new java.util.HashSet<>();
        if (req.documents != null) {
            for (TLGen_InputDocument doc : req.documents) {
                if (doc != null) wanted.add(doc.id);
            }
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_owner", owner)
                    .put("p_offset", 0)
                    .put("p_limit", 100);
            FlashBridge.client().rpc("flash_saved_music", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    TLGen_users_SavedMusic_savedMusic res = new TLGen_users_SavedMusic_savedMusic();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        JSONObject media = row.optJSONObject("media");
                        if (media == null) continue;
                        TLRPC.TL_document document =
                                FlashFiles.document(media);
                        if (document != null && (wanted.isEmpty()
                                || wanted.contains(document.id))) {
                            res.documents.add(document);
                        }
                    }
                    res.count = res.documents.size();
                    FlashBridge.ok(cb, res);
                }
                @Override public void onError(int code, String msg) {
                    FlashBridge.ok(cb, new TLGen_users_SavedMusic_savedMusic());
                }
            });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLGen_users_SavedMusic_savedMusic());
        }
    }

    /** Original profile-music list (Music tab top section + profile).
     *  Backed by saved_music (v66); the RPC enforces the owner's
     *  saved_music privacy for other viewers. */
    private static void getSavedMusic(TLMethod_users_getSavedMusic req,
                                      RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String owner = req.id == null
                || req.id instanceof TLGen_InputUser_inputUserSelf
                ? me : FlashBridge.uuidForLong(req.id.user_id);
        if (owner == null) {
            TLGen_users_SavedMusic_savedMusic empty = new TLGen_users_SavedMusic_savedMusic();
            FlashBridge.ok(cb, empty);
            return;
        }
        int limit = req.limit > 0 ? Math.min(req.limit, 100) : 30;
        int offset = Math.max(0, req.offset);
        try {
            JSONObject args = new JSONObject()
                    .put("p_owner", owner)
                    .put("p_offset", offset)
                    .put("p_limit", limit);
            FlashBridge.client().rpc("flash_saved_music", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TLGen_users_SavedMusic_savedMusic res =
                                    new TLGen_users_SavedMusic_savedMusic();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row == null) continue;
                                res.count = row.optInt("total", res.count);
                                JSONObject media =
                                        row.optJSONObject("media");
                                if (media == null) continue;
                                TLRPC.TL_document document =
                                        FlashFiles.document(media);
                                if (document != null) {
                                    res.documents.add(document);
                                }
                            }
                            if (res.count < res.documents.size()) {
                                res.count = res.documents.size();
                            }
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            // Pre-v66 server: empty list, never an
                            // error banner over the Music tab.
                            FlashBridge.ok(cb, new TLGen_users_SavedMusic_savedMusic());
                        }
                    });
        } catch (Exception e) {
            FlashBridge.ok(cb, new TLGen_users_SavedMusic_savedMusic());
        }
    }

    /** Save / unsave / reorder profile music (original long-press
     *  and drag actions). The media snapshot is resolved from the
     *  message that carries this file, so title/performer/cover
     *  survive on every account. */
    private static void notifyProfileMusic() {
        try {
            org.telegram.messenger.NotificationCenter.getInstance(
                    FlashBridge.currentAccount())
                    .postNotificationName(org.telegram.messenger
                            .NotificationCenter.profileMusicUpdated);
        } catch (Throwable ignored) {}
    }

    private static void saveMusic(TLMethod_account_saveMusic req,
                                  RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String[] ref = req.id == null ? null
                : FlashFiles.parseReference(req.id.file_reference);
        if (me == null || ref == null) {
            FlashBridge.err(cb, 400, "MEDIA_INVALID");
            return;
        }
        String bucket = ref[0];
        String path = ref[1];
        String key = bucket + "/" + path;
        if (req.unsave) {
            FlashBridge.client().delete("saved_music",
                    "owner_id=eq." + me + "&document_key=eq."
                            + FlashExtra.encode(key),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            notifyProfileMusic();
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return;
        }
        // Reorder: after_id set -> place right after that track.
        String[] afterRef = req.after_id == null ? null
                : FlashFiles.parseReference(req.after_id.file_reference);
        String afterKey = afterRef == null ? null
                : afterRef[0] + "/" + afterRef[1];
        FlashBridge.client().select("messages",
                "media->>path=eq." + FlashExtra.encode(path)
                        + "&select=media&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject media = rows.length() > 0
                                && rows.optJSONObject(0) != null
                                ? rows.optJSONObject(0)
                                        .optJSONObject("media")
                                : null;
                        if (media == null) {
                            long size = 0;
                            long durationMs = 0;
                            try {
                                size = Long.parseLong(ref[3]);
                                durationMs = Long.parseLong(ref[6]);
                            } catch (Exception ignored) {}
                            media = FlashFiles.mediaJson(bucket, path,
                                    ref[2], 0, 0, durationMs, size,
                                    ref[7], "audio");
                        }
                        upsertSavedMusic(me, key, media, afterKey, cb);
                    }
                    @Override public void onError(int code, String msg) {
                        JSONObject media = FlashFiles.mediaJson(bucket,
                                path, ref[2], 0, 0, 0, 0, ref[7],
                                "audio");
                        upsertSavedMusic(me, key, media, afterKey, cb);
                    }
                });
    }

    private static void upsertSavedMusic(String me, String key,
                                         JSONObject media, String afterKey,
                                         RequestDelegate cb) {
        Runnable write = () -> {
            try {
                JSONObject row = new JSONObject()
                        .put("owner_id", me)
                        .put("document_key", key)
                        .put("media", media)
                        .put("position", System.currentTimeMillis());
                FlashBridge.client().upsert("saved_music",
                        "owner_id,document_key", row,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray r) {
                                notifyProfileMusic();
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        };
        if (afterKey == null) {
            write.run();
            return;
        }
        // Position just below the after track (list is newest-first
        // by position desc; a fresh save lands on top).
        FlashBridge.client().select("saved_music",
                "owner_id=eq." + me + "&document_key=eq."
                        + FlashExtra.encode(afterKey)
                        + "&select=position&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        double position = rows.length() > 0
                                && rows.optJSONObject(0) != null
                                ? rows.optJSONObject(0)
                                        .optDouble("position", 0) - 0.5
                                : System.currentTimeMillis();
                        try {
                            JSONObject row = new JSONObject()
                                    .put("owner_id", me)
                                    .put("document_key", key)
                                    .put("media", media)
                                    .put("position", position);
                            FlashBridge.client().upsert("saved_music",
                                    "owner_id,document_key", row,
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) {
                                            notifyProfileMusic();
                                            FlashBridge.ok(cb,
                                                    new TLEnumObject<>(TLGen_Bool.boolTrue));
                                        }
                                        @Override public void onError(
                                                int c, String m) {
                                            FlashBridge.err(cb, 500,
                                                    "FLASH_ERROR");
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        write.run();
                    }
                });
    }
}





























