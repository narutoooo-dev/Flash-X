package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.TLEnumObject;

import java.util.ArrayList;

/**
 * Audit-wired reachable controls (stage-fix-0413): these original
 * requests previously fell through to silent FLASH_UNSUPPORTED even
 * though our server can answer them truthfully. Anything that would
 * need a fake success stays unhandled and is inventoried in the
 * stage README with its blocker.
 */
public final class FlashUnwired {
    private FlashUnwired() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        // Ledger wiring (2026-12-30) runs first: it owns the requests
        // that used to fall through here or answer cosmetic-empty in
        // FlashBusiness/FlashExtra/FlashStories (which dispatch AFTER
        // FlashUnwired), so its real server answers win.
        if (FlashLedger.handle(object, cb)) {
            return true;
        }
        try {
            if (object instanceof TLMethod_channels_exportMessageLink) {
                TLMethod_channels_exportMessageLink req =
                        (TLMethod_channels_exportMessageLink) object;
                exportMessageLink(req, cb);
            } else if (object instanceof TLMethod_messages_clearAllDrafts) {
                clearAllDrafts(cb);
            } else if (object instanceof TLMethod_help_getSupportName) {
                supportName(cb);
            } else if (object instanceof TLMethod_channels_getInactiveChannels) {
                // No inactive-channel eviction on our server: the
                // truthful answer is an empty list, not an error.
                FlashBridge.ok(cb, new TLGen_messages_InactiveChats());
            } else if (object instanceof TLMethod_contacts_getTopPeers) {
                // No top-peer rating is stored; empty categories is
                // the original shape for "no suggestions yet".
                FlashBridge.ok(cb, new TLGen_contacts_TopPeers_topPeers());
            } else if (object instanceof TLMethod_contacts_resetTopPeerRating) {
                // Nothing stored to reset (see getTopPeers above).
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            } else if (object instanceof TLRPC.TL_messages_getAllChats) {
                allChats((TLRPC.TL_messages_getAllChats) object, cb);
            } else if (object instanceof TLMethod_messages_getWebPage) {
                webPage((TLMethod_messages_getWebPage) object, cb);
            } else if (object instanceof TLMethod_channels_getSendAs) {
                sendAs(cb);
            } else if (object instanceof TLMethod_contacts_getSponsoredPeers) {
                // No sponsored peers are sold/served on our server:
                // the original empty constructor is the truthful
                // answer (was silent FLASH_UNSUPPORTED in search).
                FlashBridge.ok(cb,
                        new TLGen_contacts_SponsoredPeers_sponsoredPeersEmpty());
            } else if (object instanceof TLRPC.TL_help_getAppChangelog) {
                // Update sheet is unpublished at the owner's order;
                // no changelog entries exist to return.
                FlashBridge.ok(cb, new TLGen_Updates_updates());
            } else if (object instanceof TLMethod_messages_getVoipModels) {
                // No server voip models are published; empty vector
                // keeps the call library on its built-in defaults.
                FlashBridge.ok(cb, new Vector<>(
                        TLGen_VoipModel::TLdeserialize));
            } else if (object instanceof TLMethod_upload_getFileHashes
                    || object instanceof TLMethod_upload_getCdnFileHashes) {
                // Files are served from our storage, never a CDN, so
                // there are no CDN file hashes to verify against.
                FlashBridge.ok(cb, new Vector<>(
                        TLGen_FileHash::TLdeserialize));
            } else if (object instanceof TLMethod_bots_getPopularAppBots) {
                // No popularity ranking is stored; empty page ends
                // the original list loading instead of erroring.
                FlashBridge.ok(cb, new TLGen_bots_PopularAppBots());
            } else if (object instanceof TLMethod_bots_getBotRecommendations) {
                FlashBridge.ok(cb, new TLGen_users_Users_users());
            } else {
                return false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
        return true;
    }

    /** Post link on our domain: flash.deltadev.me/<username>/<seq>
     *  (private channel: /c/<chat>/<seq> shape the deep-link router
     *  already resolves), never t.me. */
    private static void exportMessageLink(
            TLMethod_channels_exportMessageLink req, RequestDelegate cb) {
        String chatId = req.channel instanceof TLGen_InputChannel_inputChannel
                ? FlashBridge.uuidForLong(
                        ((TLGen_InputChannel_inputChannel) req.channel).channel_id)
                : null;
        if (chatId == null) {
            FlashBridge.err(cb, 400, "CHANNEL_INVALID");
            return;
        }
        FlashBridge.client().select("chats",
                "id=eq." + chatId + "&select=username,is_public",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject chat = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        String username = chat == null ? null
                                : FlashBridge.cleanText(
                                        chat.optString("username", null));
                        TLGen_ExportedMessageLink res =
                                new TLGen_ExportedMessageLink();
                        res.link = FlashBridge.profileLinkBase()
                                + (username != null
                                        ? username + "/" + req.id
                                        : "c/" + chatId + "/" + req.id);
                        res.html = "<a href=\"" + res.link + "\">"
                                + res.link + "</a>";
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void clearAllDrafts(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.errSilent(cb, "AUTH_REQUIRED");
            return;
        }
        try {
            FlashBridge.client().update("chat_members",
                    "user_id=eq." + me,
                    new JSONObject().put("draft_text", JSONObject.NULL),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void supportName(RequestDelegate cb) {
        // Name of the server-configured support account (@xxx today),
        // the same account Ask a volunteer opens.
        FlashBridge.client().rpc("get_support_account", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject row = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        TLGen_help_SupportName res =
                                new TLGen_help_SupportName();
                        res.name = row == null ? "Flash X Support"
                                : row.optString("display_name",
                                        row.optString("username",
                                                "Flash X Support"));
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void allChats(TLRPC.TL_messages_getAllChats req,
                                 RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) {
            FlashBridge.errSilent(cb, "AUTH_REQUIRED");
            return;
        }
        FlashBridge.client().select("chat_members",
                "user_id=eq." + me + "&select=chat_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        ArrayList<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            String id = row == null ? null
                                    : FlashBridge.cleanText(
                                            row.optString("chat_id", null));
                            if (id != null
                                    && (req.except_ids == null
                                        || !req.except_ids.contains(
                                                FlashBridge.longId(id)))) {
                                ids.add(id);
                            }
                        }
                        FlashBridge.loadChatsIdentity(ids, chats -> {
                            TLGen_messages_Chats res =
                                    new TLGen_messages_Chats_chats();
                            res.chats.addAll(chats);
                            FlashBridge.ok(cb, res);
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.errSilent(cb, "FLASH_ERROR");
                    }
                });
    }

    private static void webPage(TLMethod_messages_getWebPage req,
                                RequestDelegate cb) {
        FlashBridge.fetchWebPage(req.url, webpage -> {
            TLGen_messages_WebPage res = new TLGen_messages_WebPage();
            TLRPC.MessageMedia media = FlashBridge.webPageMedia(webpage);
            res.webpage = media instanceof TLRPC.TL_messageMediaWebPage
                    ? ((TLRPC.TL_messageMediaWebPage) media).webpage
                    : new TLGen_WebPage_webPageEmpty();
            res.chats = new ArrayList<>();
            res.users = new ArrayList<>();
            FlashBridge.ok(cb, res);
        });
    }

    /** Send-as: only myself until anonymous-admin posting is wired
     *  server-side; returning other peers would be a fake control. */
    private static void sendAs(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        TLGen_channels_SendAsPeers res =
                new TLGen_channels_SendAsPeers();
        if (me == null) {
            FlashBridge.ok(cb, res);
            return;
        }
        ArrayList<String> ids = new ArrayList<>();
        ids.add(me);
        FlashBridge.loadProfiles(ids, users -> {
            TLGen_SendAsPeer peer = new TLGen_SendAsPeer();
            TLGen_Peer_peerUser user = new TLGen_Peer_peerUser();
            user.user_id = FlashBridge.longId(me);
            peer.peer = user;
            res.peers.add(peer);
            res.users.addAll(users);
            FlashBridge.ok(cb, res);
        });
    }
}
