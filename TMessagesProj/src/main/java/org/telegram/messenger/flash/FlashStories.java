package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.TLEnumObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Original Stories UI backed by our stories/story_views/story_reactions. */
public final class FlashStories {
    private FlashStories() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        try {
            if (object instanceof TLMethod_stories_activateStealthMode) {
                // Original Premium stealth: past views (5 min) removed,
                // future views (25 min) not recorded server-side.
                TLMethod_stories_activateStealthMode req =
                        (TLMethod_stories_activateStealthMode) object;
                try {
                    JSONObject args = new JSONObject()
                            .put("p_past", req.past)
                            .put("p_future", req.future);
                    FlashBridge.client().rpc("flash_story_stealth", args,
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
            } else if (object instanceof TLMethod_stats_getStoryStats) {
                TLMethod_stats_getStoryStats req =
                        (TLMethod_stats_getStoryStats) object;
                storyStats(req.peer, req.id, cb);
            } else if (object instanceof TLMethod_stories_getAllStories) {
                loadAll(cb);
            } else if (object instanceof TLMethod_stories_getPeerStories) {
                loadPeer(((TLMethod_stories_getPeerStories) object).peer, cb, false);
            } else if (object instanceof TLMethod_stories_canSendStory) {
                canSendStory(((TLMethod_stories_canSendStory) object).peer, cb);
            } else if (object instanceof TLMethod_stories_sendStory) {
                send((TLMethod_stories_sendStory) object, cb);
            } else if (object instanceof TLMethod_stories_readStories) {
                TLMethod_stories_readStories req =
                        (TLMethod_stories_readStories) object;
                read(req.peer, req.max_id, cb);
            } else if (object instanceof TLMethod_stories_incrementStoryViews) {
                TLMethod_stories_incrementStoryViews req =
                        (TLMethod_stories_incrementStoryViews) object;
                incrementViews(req.peer, req.id, cb);
            } else if (object instanceof TLMethod_stories_getStoriesViews) {
                TLMethod_stories_getStoriesViews req =
                        (TLMethod_stories_getStoriesViews) object;
                views(req.peer, req.id, cb);
            } else if (object instanceof TLMethod_stories_getStoryViewsList) {
                TLMethod_stories_getStoryViewsList req =
                        (TLMethod_stories_getStoryViewsList) object;
                viewsList(req, cb);
            } else if (object instanceof TLMethod_stories_sendReaction) {
                TLMethod_stories_sendReaction req =
                        (TLMethod_stories_sendReaction) object;
                react(req.peer, req.story_id, req.reaction, cb);
            } else if (object instanceof TLMethod_stories_deleteStories) {
                TLMethod_stories_deleteStories req =
                        (TLMethod_stories_deleteStories) object;
                delete(req.peer, req.id, cb);
            } else if (object instanceof TLMethod_stories_editStory) {
                edit((TLMethod_stories_editStory) object, cb);
            } else if (object instanceof TLMethod_stories_getStoriesByID) {
                TLMethod_stories_getStoriesByID req =
                        (TLMethod_stories_getStoriesByID) object;
                byId(req.peer, req.id, cb);
            } else if (object instanceof TLMethod_stories_getPinnedStories) {
                TLMethod_stories_getPinnedStories req =
                        (TLMethod_stories_getPinnedStories) object;
                list(req.peer, true, false, req.offset_id, req.limit, cb);
            } else if (object instanceof TLMethod_stories_getStoriesArchive) {
                TLMethod_stories_getStoriesArchive req =
                        (TLMethod_stories_getStoriesArchive) object;
                list(req.peer, false, true, req.offset_id, req.limit, cb);
            } else if (object instanceof TLMethod_stories_togglePinned) {
                TLMethod_stories_togglePinned req = (TLMethod_stories_togglePinned) object;
                togglePinned(req.peer, req.id, req.pinned, cb);
            } else if (object instanceof TLMethod_stories_togglePinnedToTop) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            } else if (object instanceof TLMethod_stories_togglePeerStoriesHidden) {
                TLMethod_stories_togglePeerStoriesHidden req =
                        (TLMethod_stories_togglePeerStoriesHidden) object;
                toggleHidden(req.peer, req.hidden, cb);
            } else if (object instanceof TLMethod_stories_getAllReadPeerStories) {
                allReadPeerStories(cb);
            } else if (object instanceof TLMethod_stories_exportStoryLink) {
                TLGen_ExportedStoryLink res = new TLGen_ExportedStoryLink();
                res.link = FlashBridge.profileLinkBase() + "s/"
                        + ((TLMethod_stories_exportStoryLink) object).id;
                FlashBridge.ok(cb, res);
            } else if (object instanceof TLMethod_stories_getAlbums) {
                getAlbums(((TLMethod_stories_getAlbums) object).peer, cb);
            } else if (object instanceof TLMethod_stories_createAlbum) {
                TLMethod_stories_createAlbum req =
                        (TLMethod_stories_createAlbum) object;
                createAlbum(req.peer, req.title, req.stories, cb);
            } else if (object instanceof TLMethod_stories_updateAlbum) {
                updateAlbum((TLMethod_stories_updateAlbum) object, cb);
            } else if (object instanceof TLMethod_stories_deleteAlbum) {
                TLMethod_stories_deleteAlbum req =
                        (TLMethod_stories_deleteAlbum) object;
                deleteAlbum(req.album_id, cb);
            } else if (object instanceof TLMethod_stories_reorderAlbums) {
                TLMethod_stories_reorderAlbums req =
                        (TLMethod_stories_reorderAlbums) object;
                reorderAlbums(req.peer, req.order, cb);
            } else if (object instanceof TLMethod_stories_getAlbumStories) {
                TLMethod_stories_getAlbumStories req =
                        (TLMethod_stories_getAlbumStories) object;
                albumStories(req.album_id, req.offset, req.limit, cb);
            } else if (object instanceof TLMethod_stories_getChatsToSend) {
                // Chats I can post a story as (owner/admin): the original
                // story-creation peer picker was always empty, so channel
                // stories could never be created from the original screen.
                String me = FlashBridge.client().getUserId();
                FlashBridge.client().select("chat_members",
                        "user_id=eq." + me + "&role=in.(owner,admin)"
                                + "&select=chat_id",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                ArrayList<String> ids = new ArrayList<>();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row != null) {
                                        ids.add(row.optString("chat_id"));
                                    }
                                }
                                FlashBridge.loadChats(ids, chats -> {
                                    TLGen_messages_Chats res =
                                            new TLGen_messages_Chats_chats();
                                    for (TLGen_Chat chat : chats) {
                                        if (chat.title != null
                                                && !chat.title.isEmpty()) {
                                            res.chats.add(chat);
                                        }
                                    }
                                    res.count = res.chats.size();
                                    FlashBridge.ok(cb, res);
                                });
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.ok(cb,
                                        new TLGen_messages_Chats_chats());
                            }
                        });
            } else {
                return false;
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            // Unknown local failure: silent 406, never generic banner
            // (stories bar / peer stories load in the background).
            FlashBridge.errSilent(cb, "FLASH_ERROR");
            return true;
        }
    }


    // Original expiring-story limit (AppGlobalConfig defaults, mirrored in
    // app_limits story_caption_chars for captions): 50 free / 100 Premium
    // active expiring stories. canSendStory used to answer a flat 100, so
    // the original limit sheet never matched the server and a banned or
    // restricted account was told it could post.
    private static void canSendStory(TLGen_InputPeer input, RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            String me = FlashBridge.client().getUserId();
            String filter = chatId != null ? "chat_id=eq." + chatId
                    : "author_id=eq." + me + "&chat_id=is.null";
            FlashBridge.client().select("stories",
                    filter + "&expires_at=gt." + Instant.now().toString()
                            + "&select=id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            boolean premium = FlashBridge.selfProfile() != null
                                    && FlashBridge.selfProfile().optBoolean(
                                            "is_premium", false);
                            boolean banned = FlashBridge.selfProfile() != null
                                    && (FlashBridge.selfProfile().optBoolean(
                                            "is_banned", false)
                                        || !FlashBridge.selfProfile().optBoolean(
                                            "restrict_can_send", true));
                            TLGen_stories_CanSendStoryCount res =
                                    new TLGen_stories_CanSendStoryCount();
                            int limit = premium ? 100 : 50;
                            res.count_remains = banned ? 0
                                    : Math.max(0, limit - rows.length());
                            FlashBridge.ok(cb, res);
                        }
                        @Override public void onError(int code, String msg) {
                            TLGen_stories_CanSendStoryCount res =
                                    new TLGen_stories_CanSendStoryCount();
                            res.count_remains = 50;
                            FlashBridge.ok(cb, res);
                        }
                    });
        });
    }

    /** stories.kind check constraint is photo|video only. uploadInputMedia
     *  can hand back gif/sticker/file kinds (GIF story, sticker attribute),
     *  which the server rejected as STORY_SEND_FORBIDDEN. */
    private static String storyKind(String kind, JSONObject media) {
        String mime = media == null ? "" : media.optString("mime", "");
        if ("video".equals(kind) || "video_note".equals(kind)
                || "gif".equals(kind) || mime.startsWith("video/")
                || "image/gif".equals(mime)) {
            return "video";
        }
        return "photo";
    }

    // Caption entities + media areas (link/venue/reaction/weather stickers)
    // were dropped on send and never returned: a link sticker vanished for
    // every viewer. Stored in caption_entities/media_areas columns (v32),
    // with a media-json fallback so a client built before the migration
    // still posts instead of failing on an unknown column.
    static JSONArray mediaAreasJson(ArrayList<TLGen_MediaArea> areas) {
        JSONArray result = new JSONArray();
        if (areas == null) return result;
        for (TLGen_MediaArea area : areas) {
            try {
                JSONObject row = new JSONObject();
                if (area.coordinates != null) {
                    row.put("x", area.coordinates.x)
                       .put("y", area.coordinates.y)
                       .put("w", area.coordinates.w)
                       .put("h", area.coordinates.h)
                       .put("rotation", area.coordinates.rotation)
                       .put("radius", area.coordinates.radius);
                }
                row.put("dark", area.dark).put("flipped", area.flipped);
                if (area instanceof TLGen_MediaArea_mediaAreaUrl) {
                    row.put("type", "url")
                       .put("url", ((TLGen_MediaArea_mediaAreaUrl) area).url);
                } else if (area instanceof TLGen_MediaArea_mediaAreaSuggestedReaction) {
                    row.put("type", "reaction")
                       .put("reaction", reactionString(area.reaction));
                } else if (area instanceof TLGen_MediaArea_mediaAreaVenue) {
                    TLGen_MediaArea_mediaAreaVenue venue =
                            (TLGen_MediaArea_mediaAreaVenue) area;
                    row.put("type", "venue")
                       .put("title", venue.title == null ? "" : venue.title)
                       .put("address", venue.address == null ? "" : venue.address)
                       .put("provider", venue.provider == null ? "" : venue.provider)
                       .put("venue_id", venue.venue_id == null ? "" : venue.venue_id)
                       .put("venue_type", venue.venue_type == null ? "" : venue.venue_type);
                    if (venue.geo != null) {
                        row.put("lat", venue.geo.lat).put("long", venue.geo._long);
                    }
                } else if (area instanceof TLGen_MediaArea_mediaAreaGeoPoint) {
                    TLGen_MediaArea_mediaAreaGeoPoint geo =
                            (TLGen_MediaArea_mediaAreaGeoPoint) area;
                    row.put("type", "geo");
                    if (geo.geo != null) {
                        row.put("lat", geo.geo.lat).put("long", geo.geo._long);
                    }
                    if (geo.address != null) {
                        row.put("country_iso2", geo.address.country_iso2)
                           .put("state", geo.address.state)
                           .put("city", geo.address.city)
                           .put("street", geo.address.street);
                    }
                } else if (area instanceof TLGen_MediaArea_inputMediaAreaChannelPost) {
                    TLGen_MediaArea_inputMediaAreaChannelPost post =
                            (TLGen_MediaArea_inputMediaAreaChannelPost) area;
                    row.put("type", "channel_post").put("msg_id", post.msg_id);
                    if (post.channel != null) {
                        String uuid = FlashBridge.uuidForLong(post.channel.channel_id);
                        if (uuid != null) row.put("chat_id", uuid);
                    }
                } else if (area instanceof TLGen_MediaArea_mediaAreaChannelPost) {
                    TLGen_MediaArea_mediaAreaChannelPost post =
                            (TLGen_MediaArea_mediaAreaChannelPost) area;
                    row.put("type", "channel_post").put("msg_id", post.msg_id);
                    String uuid = FlashBridge.uuidForLong(post.channel_id);
                    if (uuid != null) row.put("chat_id", uuid);
                } else if (area instanceof TL_stories.TL_mediaAreaWeather2) {
                    TL_stories.TL_mediaAreaWeather2 weather =
                            (TL_stories.TL_mediaAreaWeather2) area;
                    row.put("type", "weather").put("emoji", weather.emoji)
                       .put("temperature_c", weather.temperature_c);
                } else if (area instanceof TLGen_MediaArea_mediaAreaWeather) {
                    TLGen_MediaArea_mediaAreaWeather weather =
                            (TLGen_MediaArea_mediaAreaWeather) area;
                    row.put("type", "weather").put("emoji", weather.emoji)
                       .put("temperature_c", weather.temperature_c)
                       .put("color", weather.color);
                } else if (area instanceof TLGen_MediaArea_mediaAreaStarGift) {
                    row.put("type", "star_gift")
                       .put("slug", ((TLGen_MediaArea_mediaAreaStarGift) area).slug);
                } else {
                    continue;
                }
                result.put(row);
            } catch (Exception ignored) {}
        }
        return result;
    }

    private static TLGen_MediaArea mediaArea(JSONObject row) {
        if (row == null) return null;
        String type = row.optString("type", "");
        TLGen_MediaArea area;
        switch (type) {
            case "url": {
                TLGen_MediaArea_mediaAreaUrl url = new TLGen_MediaArea_mediaAreaUrl();
                url.url = row.optString("url", "");
                if (url.url.isEmpty()) return null;
                area = url;
                break;
            }
            case "reaction": {
                TLGen_MediaArea_mediaAreaSuggestedReaction reaction =
                        new TLGen_MediaArea_mediaAreaSuggestedReaction();
                reaction.reaction = reactionObject(row.optString("reaction", ""));
                area = reaction;
                break;
            }
            case "venue": {
                TLGen_MediaArea_mediaAreaVenue venue =
                        new TLGen_MediaArea_mediaAreaVenue();
                venue.title = row.optString("title", "");
                venue.address = row.optString("address", "");
                venue.provider = row.optString("provider", "");
                venue.venue_id = row.optString("venue_id", "");
                venue.venue_type = row.optString("venue_type", "");
                TLGen_GeoPoint_geoPoint point = new TLGen_GeoPoint_geoPoint();
                point.lat = row.optDouble("lat", 0);
                point._long = row.optDouble("long", 0);
                point.access_hash = 1;
                venue.geo = point;
                area = venue;
                break;
            }
            case "geo": {
                TLGen_MediaArea_mediaAreaGeoPoint geo =
                        new TLGen_MediaArea_mediaAreaGeoPoint();
                TLGen_GeoPoint_geoPoint point = new TLGen_GeoPoint_geoPoint();
                point.lat = row.optDouble("lat", 0);
                point._long = row.optDouble("long", 0);
                point.access_hash = 1;
                geo.geo = point;
                TL_stories.TL_geoPointAddress address =
                        new TL_stories.TL_geoPointAddress();
                address.country_iso2 = row.optString("country_iso2", "");
                address.state = row.optString("state", "");
                address.city = row.optString("city", "");
                address.street = row.optString("street", "");
                if (!address.country_iso2.isEmpty() || !address.city.isEmpty()) {
                    address.flags |= 1;
                    geo.address = address;
                    geo.flags |= 1;
                }
                area = geo;
                break;
            }
            case "channel_post": {
                TLGen_MediaArea_mediaAreaChannelPost post =
                        new TLGen_MediaArea_mediaAreaChannelPost();
                post.channel_id = FlashBridge.longId(row.optString("chat_id", ""));
                post.msg_id = row.optInt("msg_id", 0);
                if (post.channel_id == 0) return null;
                area = post;
                break;
            }
            case "weather": {
                TLGen_MediaArea_mediaAreaWeather weather =
                        new TLGen_MediaArea_mediaAreaWeather();
                weather.emoji = row.optString("emoji", "");
                weather.temperature_c = row.optDouble("temperature_c", 0);
                weather.color = row.optInt("color", 0);
                area = weather;
                break;
            }
            case "star_gift": {
                TLGen_MediaArea_mediaAreaStarGift gift =
                        new TLGen_MediaArea_mediaAreaStarGift();
                gift.slug = row.optString("slug", "");
                area = gift;
                break;
            }
            default:
                return null;
        }
        TLGen_MediaAreaCoordinates_mediaAreaCoordinates coordinates =
                new TLGen_MediaAreaCoordinates_mediaAreaCoordinates();
        coordinates.x = row.optDouble("x", 50);
        coordinates.y = row.optDouble("y", 50);
        coordinates.w = row.optDouble("w", 20);
        coordinates.h = row.optDouble("h", 10);
        coordinates.rotation = row.optDouble("rotation", 0);
        coordinates.radius = row.optDouble("radius", 0);
        if (coordinates.radius != 0) coordinates.flags |= 1;
        area.coordinates = coordinates;
        area.dark = row.optBoolean("dark", false);
        area.flipped = row.optBoolean("flipped", false);
        // No area.flags: TLGen_MediaArea has no shared flags word;
        // mediaAreaSuggestedReaction's writer sets bits 0/1 from
        // dark/flipped itself.
        return area;
    }

    private static String select() {
        return "select=*&order=seq.desc&limit=1000";
    }

    // Last good stories page: a failed refresh (dead session/offline)
    // must not blank the stories bar that was already showing.
    // Per account slot: a failed refresh for B must never paint
    // A's stories bar (privacy: hidden peers differ per viewer).
    private static final JSONArray[] cachedStoryRows = new JSONArray[4];
    private static final String[] cachedStoryOwner = new String[4];

    static void clearCachedRows() {
        int account = FlashBridge.currentAccount();
        cachedStoryRows[account] = null;
        cachedStoryOwner[account] = null;
    }

    private static void loadAll(RequestDelegate cb) {
        String now = Instant.now().toString();
        String me = FlashBridge.client().getUserId();
        // Parallel wave (speed round 2): hidden peers, read state
        // and the stories themselves are independent reads; they
        // used to chain hidden -> readState -> stories -> views ->
        // reactions -> profiles -> chats (6 sequential RTTs before
        // the stories bar painted). Hidden peers + read state are
        // still honoured exactly as before (Hide stories works,
        // max_read_id is truthful) -- they just no longer wait on
        // each other.
        final Set<String>[] hiddenHolder = new Set[]{new HashSet<>()};
        final Map<String, Long>[] readHolder =
                new Map[]{null};
        final JSONArray[] rowsHolder = new JSONArray[1];
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(3);
        Runnable join = () -> {
            if (pending.decrementAndGet() > 0) return;
            buildAll(rowsHolder[0] == null ? new JSONArray()
                            : rowsHolder[0],
                    hiddenHolder[0], readHolder[0], cb);
        };
        FlashBridge.client().select("story_hidden_peers",
                "viewer_id=eq." + me + "&select=author_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray hidden) {
                        Set<String> hiddenAuthors = new HashSet<>();
                        for (int i = 0; i < hidden.length(); i++) {
                            JSONObject row = hidden.optJSONObject(i);
                            if (row != null) {
                                hiddenAuthors.add(row.optString("author_id"));
                            }
                        }
                        hiddenHolder[0] = hiddenAuthors;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        join.run();
                    }
                });
        loadReadState(state -> {
            readHolder[0] = state;
            join.run();
        });
        FlashBridge.client().select("stories",
                "or=(expires_at.gt." + now + ",is_pinned.eq.true)&" + select(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        cachedStoryRows[FlashBridge.currentAccount()] = rows;
                        cachedStoryOwner[FlashBridge.currentAccount()] =
                                FlashBridge.client().getUserId();
                        rowsHolder[0] = rows;
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        int account = FlashBridge.currentAccount();
                        JSONArray cached = FlashBridge.client().getUserId() != null
                                && FlashBridge.client().getUserId()
                                        .equals(cachedStoryOwner[account])
                                ? cachedStoryRows[account] : null;
                        rowsHolder[0] = cached != null
                                ? cached : new JSONArray();
                        join.run();
                    }
                });
    }

    private interface ReadStateCallback {
        // null = fetch failed: keep the local mark, never reset
        // every ring to unread because one read failed.
        void onState(Map<String, Long> maxReadSeqByPeer);
    }

    private static String readKey(String authorId, String chatId) {
        return chatId != null && !chatId.isEmpty() && !"null".equals(chatId)
                ? "c:" + chatId : "u:" + authorId;
    }

    /** Local dialogIdToMaxReadId merged in: an offline mark the
     *  server has not seen yet must not un-read on refresh. Old
     *  hash values sit below STORY_ID_BASE, so they never outrank
     *  a seq story id. */
    private static int mergedMaxReadId(long dialogId, long serverSeq) {
        int serverId = serverSeq > 0
                ? FlashBridge.STORY_ID_BASE + (int) serverSeq : 0;
        int local = 0;
        try {
            local = org.telegram.messenger.MessagesController
                    .getInstance(FlashBridge.currentAccount())
                    .getStoriesController().dialogIdToMaxReadId
                    .get(dialogId, 0);
        } catch (Throwable ignored) {}
        return Math.max(serverId, local);
    }

    private static void loadReadState(ReadStateCallback callback) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("story_read_state",
                "viewer_id=eq." + me
                        + "&select=author_id,chat_id,max_read_seq",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        Map<String, Long> state = new HashMap<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                state.put(readKey(
                                                row.optString("author_id"),
                                                row.optString("chat_id", "")),
                                        row.optLong("max_read_seq", 0));
                            }
                        }
                        callback.onState(state);
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onState(null);
                    }
                });
    }

    /** stories.getAllReadPeerStories: real updateReadStories per
     *  peer (personal and channel separately). The old boolTrue
     *  stub was cast to Updates by StoriesController, so
     *  read_loaded never set and the request repeated forever. */
    private static void allReadPeerStories(RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        FlashBridge.client().select("story_read_state",
                "viewer_id=eq." + me
                        + "&select=author_id,chat_id,max_read_seq",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLGen_Updates_updates res =
                                new TLGen_Updates_updates();
                        res.date = (int) (System.currentTimeMillis() / 1000);
                        Set<String> authors = new HashSet<>();
                        Set<String> chats = new HashSet<>();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            long seq = row.optLong("max_read_seq", 0);
                            if (seq <= 0) continue;
                            TLGen_Update_updateReadStories update =
                                    new TLGen_Update_updateReadStories();
                            String chatId = row.optString("chat_id", "");
                            if (!chatId.isEmpty()
                                    && !"null".equals(chatId)) {
                                TLGen_Peer_peerChannel peer =
                                        new TLGen_Peer_peerChannel();
                                peer.channel_id =
                                        FlashBridge.longId(chatId);
                                update.peer = peer;
                                chats.add(chatId);
                            } else {
                                TLGen_Peer_peerUser peer =
                                        new TLGen_Peer_peerUser();
                                peer.user_id = FlashBridge.longId(
                                        row.optString("author_id"));
                                update.peer = peer;
                                authors.add(row.optString("author_id"));
                            }
                            update.max_id =
                                    FlashBridge.STORY_ID_BASE + (int) seq;
                            res.updates.add(update);
                        }
                        FlashBridge.loadProfiles(
                                new ArrayList<>(authors), users -> {
                            res.users.addAll(users);
                            FlashBridge.loadChats(
                                    new ArrayList<>(chats), chatList -> {
                                res.chats.addAll(chatList);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
    }

    private static void buildAll(JSONArray rows, Set<String> hiddenAuthors,
                                 Map<String, Long> readState,
                                 RequestDelegate cb) {
        Map<String, ArrayList<JSONObject>> byAuthor = new LinkedHashMap<>();
        Set<String> authors = new HashSet<>();
        Set<String> chats = new HashSet<>();
        String me = FlashBridge.client().getUserId();
        // Rows arrive newest-first (select()); walk backwards so each
        // peer's stories are chronological, as the original viewer expects.
        for (int i = rows.length() - 1; i >= 0; i--) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String author = row.optString("author_id");
            String key = row.optString("chat_id", "");
            boolean channelStory = !key.isEmpty() && !"null".equals(key);
            if (!channelStory) key = author;
            else chats.add(key);
            // Own stories always show; hidden peers' personal stories do
            // not (channel stories are governed by channel membership).
            if (!channelStory && hiddenAuthors.contains(author)
                    && !author.equals(me)) {
                continue;
            }
            authors.add(author);
            byAuthor.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        loadViewsAndReactions(rows, () -> {
            // Profiles and chats in parallel (was sequential).
            final ArrayList<TLGen_User>[] usersHolder =
                    new ArrayList[1];
            final ArrayList<TLGen_Chat>[] chatsHolder =
                    new ArrayList[1];
            java.util.concurrent.atomic.AtomicInteger buildPending =
                    new java.util.concurrent.atomic.AtomicInteger(2);
            Runnable buildJoin = () -> {
                if (buildPending.decrementAndGet() > 0) return;
                ArrayList<TLGen_User> users = usersHolder[0];
                ArrayList<TLGen_Chat> chatList = chatsHolder[0];
                    TLGen_stories_AllStories_allStories res =
                            new TLGen_stories_AllStories_allStories();
                    res.users.addAll(users);
                    res.chats.addAll(chatList);
                    int count = 0;
                    for (Map.Entry<String, ArrayList<JSONObject>> entry : byAuthor.entrySet()) {
                        TLGen_PeerStories_peerStories peerStories =
                                new TLGen_PeerStories_peerStories();
                        JSONObject first = entry.getValue().get(0);
                        String chatId = first.optString("chat_id", "");
                        boolean channelStory = !chatId.isEmpty()
                                && !"null".equals(chatId);
                        if (channelStory) {
                            TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
                            peer.channel_id = FlashBridge.longId(chatId);
                            peerStories.peer = peer;
                        } else {
                            TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                            peer.user_id = FlashBridge.longId(first.optString("author_id"));
                            peerStories.peer = peer;
                        }
                        String author = first.optString("author_id");
                        for (JSONObject row : entry.getValue()) {
                            peerStories.stories.add(toStory(row));
                            count++;
                        }
                        // Exact seq mark for THIS peer (channel rows
                        // keyed by chat, personal by author), merged
                        // with the local mark; own stories are read.
                        // A failed read-state fetch (null) keeps the
                        // local mark instead of un-reading everything.
                        long dialogId = channelStory
                                ? -FlashBridge.longId(chatId)
                                : FlashBridge.longId(author);
                        if (!channelStory && author.equals(me)) {
                            peerStories.max_read_id = peerStories.stories
                                    .get(peerStories.stories.size() - 1).id;
                        } else {
                            Long serverSeq = readState == null ? null
                                    : readState.get(readKey(author,
                                            channelStory ? chatId : null));
                            peerStories.max_read_id = mergedMaxReadId(
                                    dialogId,
                                    serverSeq == null ? 0 : serverSeq);
                        }
                        res.peer_stories.add(peerStories);
                    }
                    res.count = count;
                    res.state = String.valueOf(System.currentTimeMillis());
                    FlashBridge.ok(cb, res);
            };
            FlashBridge.loadProfiles(new ArrayList<>(authors), users -> {
                usersHolder[0] = users;
                buildJoin.run();
            });
            FlashBridge.loadChats(new ArrayList<>(chats), chatList -> {
                chatsHolder[0] = chatList;
                buildJoin.run();
            });
        });
    }

    // Per account slot: story viewers/reactions are viewer-scoped
    // (who viewed MY story), so A and B loading stories at once
    // must never clear or read each other's rows.
    @SuppressWarnings("unchecked")
    private static final Map<String, ArrayList<JSONObject>>[] viewCache =
            new Map[]{new HashMap<>(), new HashMap<>(),
                    new HashMap<>(), new HashMap<>()};
    @SuppressWarnings("unchecked")
    private static final Map<String, ArrayList<JSONObject>>[] reactionCache =
            new Map[]{new HashMap<>(), new HashMap<>(),
                    new HashMap<>(), new HashMap<>()};

    private static Map<String, ArrayList<JSONObject>> viewCache() {
        return viewCache[FlashBridge.currentAccount()];
    }

    private static Map<String, ArrayList<JSONObject>> reactionCache() {
        return reactionCache[FlashBridge.currentAccount()];
    }

    private static void loadViewsAndReactions(JSONArray rows, Runnable done) {
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) ids.add(row.optString("id"));
        }
        // Merge, never clear: parallel loads for different story sets
        // used to wipe each other's views, so the footer fell back to
        // "No views yet" while the viewers sheet listed viewers.
        synchronized (viewCache()) {
            for (String id : ids) viewCache().remove(id);
        }
        synchronized (reactionCache()) {
            for (String id : ids) reactionCache().remove(id);
        }
        if (ids.isEmpty()) { done.run(); return; }
        String in = "story_id=in.(" + String.join(",", ids) + ")";
        // Views and reactions in parallel (was sequential).
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        Runnable join = () -> {
            if (pending.decrementAndGet() <= 0) done.run();
        };
        FlashBridge.client().select("story_views", in + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray views) {
                        synchronized (viewCache()) {
                            for (int i = 0; i < views.length(); i++) {
                                JSONObject row = views.optJSONObject(i);
                                if (row != null) viewCache()
                                        .computeIfAbsent(row.optString("story_id"),
                                                k -> new ArrayList<>()).add(row);
                            }
                        }
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        join.run();
                    }
                });
        FlashBridge.client().select("story_reactions", in + "&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray reactions) {
                        synchronized (reactionCache()) {
                            for (int i = 0; i < reactions.length(); i++) {
                                JSONObject row = reactions.optJSONObject(i);
                                if (row != null) reactionCache()
                                        .computeIfAbsent(row.optString("story_id"),
                                                k -> new ArrayList<>()).add(row);
                            }
                        }
                        join.run();
                    }
                    @Override public void onError(int code, String msg) {
                        join.run();
                    }
                });
    }

    static TL_stories.TL_storyItem toStory(JSONObject row) {
        TL_stories.TL_storyItem item = new TL_stories.TL_storyItem();
        item.id = FlashBridge.storyIdOfRow(row);
        item.date = (int) FlashBridge.epochSeconds(row.optString("created_at", null));
        item.expire_date = (int) FlashBridge.epochSeconds(row.optString("expires_at", null));
        item.caption = row.optString("caption", "");
        if (item.caption == null || "null".equals(item.caption)) item.caption = "";
        item.pinned = row.optBoolean("is_pinned", false);
        item.noforwards = row.optBoolean("noforwards", false);
        String editedAt = row.optString("edited_at", "");
        item.edited = editedAt != null && !editedAt.isEmpty()
                && !"null".equals(editedAt);
        String privacy = row.optString("privacy", "everyone");
        item.isPublic = "everyone".equals(privacy);
        item.contacts = "contacts".equals(privacy);
        item.close_friends = "close_friends".equals(privacy);
        item.selected_contacts = "selected".equals(privacy);
        item.out = row.optString("author_id").equals(FlashBridge.client().getUserId());
        String chatId = row.optString("chat_id", "");
        if (!chatId.isEmpty() && !"null".equals(chatId)) {
            TLGen_Peer_peerChannel from = new TLGen_Peer_peerChannel();
            from.channel_id = FlashBridge.longId(chatId);
            item.from_id = from;
        } else {
            TLGen_Peer_peerUser from = new TLGen_Peer_peerUser();
            from.user_id = FlashBridge.longId(row.optString("author_id"));
            item.from_id = from;
        }
        JSONObject media = row.optJSONObject("media");
        String kind = storyKind(row.optString("kind", "photo"), media);
        if (item.out && "video".equals(kind) && media != null
                && media.optString("thumb_path", "").isEmpty()) {
            scheduleOwnThumbHeal(row, media);
        }
        if (media != null) {
            try { media.put("kind", kind); } catch (Exception ignored) {}
            item.media = FlashFiles.messageMedia(media, kind);
        }
        if (item.media == null) {
            item.media = new TLRPC.TL_messageMediaEmpty();
        }
        // Caption entities (v32 column, media-json fallback for rows
        // written before the migration).
        JSONArray entities = row.optJSONArray("caption_entities");
        if (entities == null && media != null) {
            entities = media.optJSONArray("_caption_entities");
        }
        if (entities != null) {
            for (int i = 0; i < entities.length(); i++) {
                TLRPC.MessageEntity parsed =
                        FlashBridge.parseEntity(entities.optJSONObject(i));
                if (parsed != null && parsed.offset >= 0 && parsed.length > 0
                        && parsed.offset + parsed.length
                                <= item.caption.length()) {
                    item.entities.add(parsed);
                }
            }
        }
        JSONArray areas = row.optJSONArray("media_areas");
        if (areas == null && media != null) {
            areas = media.optJSONArray("_media_areas");
        }
        if (areas != null) {
            for (int i = 0; i < areas.length(); i++) {
                TLGen_MediaArea area = mediaArea(areas.optJSONObject(i));
                if (area != null) item.media_areas.add(area);
            }
        }
        item.privacy.add(privacyRule(privacy));
        JSONArray disallow = row.optJSONArray("privacy_disallow_users");
        if (disallow != null && disallow.length() > 0
                && !"selected".equals(privacy)) {
            TLGen_PrivacyRule_privacyValueDisallowUsers rule =
                    new TLGen_PrivacyRule_privacyValueDisallowUsers();
            for (int i = 0; i < disallow.length(); i++) {
                rule.users.add(FlashBridge.longId(disallow.optString(i)));
            }
            item.privacy.add(rule);
        }
        if ("selected".equals(privacy)) {
            JSONArray allow = row.optJSONArray("privacy_allow_users");
            if (allow != null) {
                for (TLGen_PrivacyRule rule : item.privacy) {
                    if (rule instanceof TLGen_PrivacyRule_privacyValueAllowUsers) {
                        for (int i = 0; i < allow.length(); i++) {
                            ((TLGen_PrivacyRule_privacyValueAllowUsers) rule).users
                                    .add(FlashBridge.longId(allow.optString(i)));
                        }
                    }
                }
            }
        }
        JSONArray albumIds = row.optJSONArray("_album_ids");
        if (albumIds != null && albumIds.length() > 0) {
            item.albums = new ArrayList<>();
            for (int i = 0; i < albumIds.length(); i++) {
                int albumId = albumIds.optInt(i, 0);
                if (albumId > 0 && !item.albums.contains(albumId)) {
                    item.albums.add(albumId);
                }
            }
            if (item.albums.isEmpty()) item.albums = null;
        }
        item.views = viewsObject(row.optString("id"),
                row.optString("author_id"));
        String me = FlashBridge.client().getUserId();
        ArrayList<JSONObject> reactions = reactionCache().get(row.optString("id"));
        if (reactions != null) {
            for (JSONObject reaction : reactions) {
                if (me != null && me.equals(reaction.optString("user_id"))) {
                    item.sent_reaction = reactionObject(reaction.optString("emoji", ""));
                }
            }
        }
        // TL_storyItem optional fields serialize only with their flag bits:
        // without these, caption/entities/privacy/views/from_id/media_areas
        // were dropped on the local DB round-trip (caption and link sticker
        // gone after reopening, views reset).
        if (!item.caption.isEmpty()) item.flags |= 1;
        if (!item.entities.isEmpty()) item.flags |= 2;
        item.flags |= 4; // privacy
        item.flags |= 8; // views
        if (!item.media_areas.isEmpty()) item.flags |= 1 << 14;
        if (item.sent_reaction != null) item.flags |= 1 << 15;
        if (item.albums != null) item.flags |= 1 << 19;
        item.flags |= 1 << 18; // from_id
        return item;
    }

    private static final java.util.Set<String> thumbHealAttempted =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Video stories uploaded before first-frame thumbnails have
     *  no thumb_path: Posts/Archived/viewers tiles render blank.
     *  On the author's device, extract the frame once, upload it
     *  and merge it server-side (flash_heal_story_thumb, not an
     *  edit); realtime then repaints every surface. */
    private static void scheduleOwnThumbHeal(JSONObject row,
                                             JSONObject media) {
        String storyId = row.optString("id", "");
        String path = media.optString("path", "");
        String bucket = media.optString("bucket", "stories");
        long size = media.optLong("size_bytes", 0);
        if (storyId.isEmpty() || path.isEmpty()
                || size > 96L * 1024 * 1024
                || !thumbHealAttempted.add(storyId)) {
            return;
        }
        final int account = FlashBridge.currentAccount();
        new Thread(() -> FlashSupabaseClient.withAccount(account, () -> {
            java.io.File tmp = null;
            android.media.MediaMetadataRetriever retriever = null;
            try {
                byte[] bytes = FlashBridge.client().rawBytes("GET",
                        FlashServerConfig.STORAGE_URL
                                + "/object/authenticated/" + bucket
                                + "/" + path,
                        null, null, true, null);
                if (bytes == null || bytes.length == 0) return;
                tmp = java.io.File.createTempFile("story-heal", ".mp4",
                        org.telegram.messenger.ApplicationLoader
                                .applicationContext.getCacheDir());
                try (java.io.FileOutputStream out =
                             new java.io.FileOutputStream(tmp)) {
                    out.write(bytes);
                }
                retriever = new android.media.MediaMetadataRetriever();
                retriever.setDataSource(tmp.getAbsolutePath());
                android.graphics.Bitmap frame =
                        retriever.getFrameAtTime(0,
                                android.media.MediaMetadataRetriever
                                        .OPTION_CLOSEST_SYNC);
                if (frame == null) return;
                java.io.ByteArrayOutputStream jpeg =
                        new java.io.ByteArrayOutputStream();
                frame.compress(android.graphics.Bitmap.CompressFormat.JPEG,
                        85, jpeg);
                int frameW = frame.getWidth();
                int frameH = frame.getHeight();
                frame.recycle();
                byte[] thumbBytes = jpeg.toByteArray();
                String me = FlashBridge.client().getUserId();
                String thumbPath = FlashFiles.newPath(me, "thumb.jpg",
                        "image/jpeg");
                FlashFiles.upload("stories", thumbPath, thumbBytes,
                        "image/jpeg", () -> {
                            try {
                                JSONObject thumb = new JSONObject()
                                        .put("thumb_bucket", "stories")
                                        .put("thumb_path", thumbPath)
                                        .put("thumb_mime", "image/jpeg")
                                        .put("thumb_size_bytes",
                                                thumbBytes.length)
                                        .put("thumb_width", frameW)
                                        .put("thumb_height", frameH);
                                FlashBridge.client().rpc(
                                        "flash_heal_story_thumb",
                                        new JSONObject()
                                                .put("p_story", storyId)
                                                .put("p_thumb", thumb),
                                        new FlashSupabaseClient
                                                .Callback<JSONArray>() {
                                            @Override public void onSuccess(
                                                    JSONArray rows) {}
                                            @Override public void onError(
                                                    int code, String msg) {}
                                        });
                            } catch (Exception ignored) {}
                        }, () -> {});
            } catch (Exception ignored) {
                // Best effort; next process retries.
            } finally {
                try {
                    if (retriever != null) retriever.release();
                } catch (Exception ignored) {}
                if (tmp != null) tmp.delete();
            }
        })).start();
    }

    private static TLGen_PrivacyRule privacyRule(String privacy) {
        if ("contacts".equals(privacy)) return new TLGen_PrivacyRule_privacyValueAllowContacts();
        if ("close_friends".equals(privacy)) {
            return new TLGen_PrivacyRule_privacyValueAllowCloseFriends();
        }
        if ("selected".equals(privacy)) return new TLGen_PrivacyRule_privacyValueAllowUsers();
        if ("nobody".equals(privacy)) return new TLGen_PrivacyRule_privacyValueDisallowAll();
        return new TLGen_PrivacyRule_privacyValueAllowAll();
    }

    private static TLGen_StoryViews_storyViews viewsObject(String storyId) {
        return viewsObject(storyId, null);
    }

    private static TLGen_StoryViews_storyViews viewsObject(
            String storyId, String authorId) {
        TLGen_StoryViews_storyViews views = new TLGen_StoryViews_storyViews();
        ArrayList<JSONObject> rows = viewCache().get(storyId);
        if (rows != null) {
            // The author never counts as a viewer: count, recent
            // viewers and the viewers sheet must agree.
            ArrayList<JSONObject> real = new ArrayList<>();
            for (JSONObject row : rows) {
                if (authorId == null
                        || !authorId.equals(row.optString("viewer_id"))) {
                    real.add(row);
                }
            }
            views.views_count = real.size();
            views.has_viewers = !real.isEmpty();
            for (int i = Math.max(0, real.size() - 3); i < real.size(); i++) {
                views.recent_viewers.add(
                        FlashBridge.longId(real.get(i).optString("viewer_id")));
            }
        }
        ArrayList<JSONObject> reactions = reactionCache().get(storyId);
        if (reactions != null) {
            views.reactions_count = reactions.size();
            Map<String, TLRPC.TL_reactionCount> byEmoji = new HashMap<>();
            String me = FlashBridge.client().getUserId();
            for (JSONObject row : reactions) {
                String emoji = row.optString("emoji", "");
                if (emoji.isEmpty()) continue;
                TLRPC.TL_reactionCount count = byEmoji.get(emoji);
                if (count == null) {
                    count = new TLRPC.TL_reactionCount();
                    count.reaction = reactionObject(emoji);
                    byEmoji.put(emoji, count);
                    views.reactions.add(count);
                }
                count.count++;
                if (me != null && me.equals(row.optString("user_id"))) count.chosen = true;
            }
        }
        return views;
    }

    static TLRPC.Reaction reactionObject(String emoji) {
        if (emoji != null && emoji.startsWith("custom:")) {
            TLRPC.TL_reactionCustomEmoji reaction = new TLRPC.TL_reactionCustomEmoji();
            try { reaction.document_id = Long.parseLong(emoji.substring(7)); }
            catch (Exception ignored) {}
            return reaction;
        }
        TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
        reaction.emoticon = emoji == null ? "" : emoji;
        return reaction;
    }

    static String reactionString(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return ((TLRPC.TL_reactionEmoji) reaction).emoticon;
        }
        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return "custom:" + ((TLRPC.TL_reactionCustomEmoji) reaction).document_id;
        }
        return "";
    }

    private static void peerIds(TLGen_InputPeer input, FlashBridge.PeerIdsCallback callback) {
        FlashBridge.peerIds(input, callback);
    }

    private static void loadPeer(TLGen_InputPeer input, RequestDelegate cb, boolean full) {
        peerIds(input, (authorId, chatId, peer) -> {
            String filter = chatId != null ? "chat_id=eq." + chatId
                    : "author_id=eq." + authorId;
            String now = Instant.now().toString();
            FlashBridge.client().select("stories",
                    filter + "&or=(expires_at.gt." + now + ",is_pinned.eq.true)&" + select(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            loadViewsAndReactions(rows, () -> {
                                ArrayList<String> authors = new ArrayList<>();
                                if (authorId != null) authors.add(authorId);
                                FlashBridge.loadProfiles(authors, users -> {
                                    TLGen_stories_PeerStories res =
                                            new TLGen_stories_PeerStories();
                                    TLGen_PeerStories_peerStories peerStories =
                                            new TLGen_PeerStories_peerStories();
                                    peerStories.peer = peer;
                                    // select() is newest-first; the viewer
                                    // plays oldest-first.
                                    for (int i = rows.length() - 1; i >= 0; i--) {
                                        JSONObject row = rows.optJSONObject(i);
                                        if (row != null) peerStories.stories.add(toStory(row));
                                    }
                                    String me = FlashBridge.client().getUserId();
                                    res.stories = peerStories;
                                    res.users.addAll(users);
                                    if (chatId == null && authorId != null
                                            && authorId.equals(me)
                                            && !peerStories.stories.isEmpty()) {
                                        peerStories.max_read_id =
                                                peerStories.stories.get(
                                                        peerStories.stories
                                                                .size() - 1).id;
                                        FlashBridge.ok(cb, res);
                                        return;
                                    }
                                    // Everyone else: the stored seq
                                    // mark for this exact peer (the
                                    // old code left max_read_id = 0,
                                    // so profile rings always showed
                                    // unread), merged with local.
                                    String stateFilter = "viewer_id=eq." + me
                                            + (chatId != null
                                                    ? "&chat_id=eq." + chatId
                                                    : "&author_id=eq."
                                                            + authorId
                                                            + "&chat_id=is.null")
                                            + "&select=max_read_seq";
                                    long dialogId = chatId != null
                                            ? -FlashBridge.longId(chatId)
                                            : FlashBridge.longId(authorId);
                                    FlashBridge.client().select(
                                            "story_read_state", stateFilter,
                                            new FlashSupabaseClient
                                                    .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray state) {
                                            long seq = state.length() > 0
                                                    && state.optJSONObject(0)
                                                            != null
                                                    ? state.optJSONObject(0)
                                                            .optLong(
                                                            "max_read_seq", 0)
                                                    : 0;
                                            peerStories.max_read_id =
                                                    mergedMaxReadId(
                                                            dialogId, seq);
                                            FlashBridge.ok(cb, res);
                                        }
                                        @Override public void onError(
                                                int code, String msg) {
                                            peerStories.max_read_id =
                                                    mergedMaxReadId(
                                                            dialogId, 0);
                                            FlashBridge.ok(cb, res);
                                        }
                                    });
                                });
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        });
    }

    private static void list(TLGen_InputPeer input, boolean pinned, boolean archive,
                             int offset, int limit, RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            if (authorId == null && chatId == null) {
                // Unresolvable peer (id mapping missing): an honest
                // empty end state, not author_id=eq.null rows that
                // read as a load that never settles.
                FlashBridge.ok(cb, new TLGen_stories_Stories());
                return;
            }
            String filter = chatId != null ? "chat_id=eq." + chatId
                    : "author_id=eq." + authorId;
            if (pinned) filter += "&is_pinned=eq.true";
            if (archive) filter += "&expires_at=lte." + Instant.now().toString();
            // Real pagination + total count. offset is the loaded
            // count (story ids are uuid hashes, not a monotonic
            // cursor -- see StoriesList.load). The old handler
            // ignored the offset, returned the newest page every
            // time and reported count = page size, so Posts either
            // truncated at the first page or, with a cached total
            // above it, skeleton-looped on the same page. One
            // bounded read (500) slices the page in memory; views
            // and reactions load for the page rows only.
            FlashBridge.client().select("stories",
                    filter + "&select=*&order=seq.desc&limit=1000",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            final int total = rows.length();
                            final int from = Math.max(0,
                                    Math.min(offset, total));
                            final int pageLimit = Math.max(1,
                                    Math.min(limit <= 0 ? 50 : limit, 100));
                            final int to = Math.min(total, from + pageLimit);
                            final JSONArray page = new JSONArray();
                            for (int i = from; i < to; i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) page.put(row);
                            }
                            loadViewsAndReactions(page, () -> {
                                // A mapping throw here was swallowed
                                // by the Supabase callback guard:
                                // the request never answered and
                                // Posts/Archived kept the skeleton
                                // grid forever (2026-12-28,
                                // 13.4.24). Skip a bad row, always
                                // answer exactly once.
                                TLGen_stories_Stories res =
                                        new TLGen_stories_Stories();
                                for (int i = page.length() - 1; i >= 0; i--) {
                                    JSONObject row = page.optJSONObject(i);
                                    if (row == null) continue;
                                    try {
                                        res.stories.add(toStory(row));
                                    } catch (Throwable e) {
                                        if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
                                        FileLog.e("stories list row", e);
                                    }
                                }
                                res.count = total;
                                FlashBridge.ok(cb, res);
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        });
    }

    private static void byId(TLGen_InputPeer input, ArrayList<Integer> ids,
                             RequestDelegate cb) {
        resolveStoryUuids(ids, (uuids, complete) -> {
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_stories_Stories());
            return;
        }
        FlashBridge.client().select("stories",
                "id=in.(" + String.join(",", uuids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadViewsAndReactions(rows, () -> {
                            TLGen_stories_Stories res =
                                    new TLGen_stories_Stories();
                            Set<String> authors = new HashSet<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    res.stories.add(toStory(row));
                                    authors.add(row.optString("author_id"));
                                }
                            }
                            res.count = res.stories.size();
                            FlashBridge.loadProfiles(new ArrayList<>(authors), users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
        });
    }

    private static class Privacy {
        String value = "everyone";
        JSONArray allow = new JSONArray();
        JSONArray disallow = new JSONArray();
    }

    private static Privacy parsePrivacy(ArrayList<TLGen_InputPrivacyRule> rules) {
        Privacy privacy = new Privacy();
        if (rules == null || rules.isEmpty()) return privacy;
        for (TLGen_InputPrivacyRule rule : rules) {
            if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueAllowAll) {
                privacy.value = "everyone";
            } else if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueAllowContacts) {
                privacy.value = "contacts";
            } else if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueAllowCloseFriends) {
                privacy.value = "close_friends";
            } else if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueDisallowAll) {
                privacy.value = "nobody";
            } else if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueAllowUsers) {
                privacy.value = "selected";
                for (TLGen_InputUser user :
                        ((TLGen_InputPrivacyRule_inputPrivacyValueAllowUsers) rule).users) {
                    String uuid = FlashBridge.uuidForLong(user.user_id);
                    if (uuid != null) privacy.allow.put(uuid);
                }
            } else if (rule instanceof TLGen_InputPrivacyRule_inputPrivacyValueDisallowUsers) {
                for (TLGen_InputUser user :
                        ((TLGen_InputPrivacyRule_inputPrivacyValueDisallowUsers) rule).users) {
                    String uuid = FlashBridge.uuidForLong(user.user_id);
                    if (uuid != null) privacy.disallow.put(uuid);
                }
            }
        }
        return privacy;
    }

    private static void send(TLMethod_stories_sendStory req, RequestDelegate cb) {
        peerIds(req.peer, (authorId, chatId, peer) -> {
            String me = FlashBridge.client().getUserId();
            if (me == null) {
                FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
                return;
            }
            if (chatId == null && authorId != null && !authorId.equals(me)) {
                // Posting a personal story as someone else: server RLS
                // would reject author_id <> auth.uid() anyway; fail with
                // the original error instead of uploading media first.
                FlashBridge.err(cb, 403, "STORY_SEND_FORBIDDEN");
                return;
            }
            // Retry idempotency: the original Try Again re-sends the same
            // random_id. If that story already landed (response lost, or
            // a previous attempt succeeded server-side), return it instead
            // of uploading and posting a duplicate. v32 adds the matching
            // unique index on (author_id, random_id).
            if (req.random_id != 0) {
                FlashBridge.client().select("stories",
                        "author_id=eq." + me + "&random_id=eq." + req.random_id
                                + "&select=*&limit=1",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject existing = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (existing != null) {
                                    deliverStory(existing, peer, chatId, cb);
                                } else {
                                    uploadAndInsert(req, chatId, peer, cb);
                                }
                            }
                            @Override public void onError(int code, String msg) {
                                uploadAndInsert(req, chatId, peer, cb);
                            }
                        });
            } else {
                uploadAndInsert(req, chatId, peer, cb);
            }
        });
    }

    private static void deliverStory(JSONObject story, TLGen_Peer peer,
                                     String chatId, RequestDelegate cb) {
        viewCache().remove(story.optString("id"));
        reactionCache().remove(story.optString("id"));
        TLGen_Updates_updates updates = new TLGen_Updates_updates();
        TLGen_Update_updateStory update = new TLGen_Update_updateStory();
        update.peer = peer;
        update.story = toStory(story);
        updates.updates.add(update);
        updates.date = (int) (System.currentTimeMillis() / 1000);
        // Carry the peer object: the original controller must not have to
        // guess the author/channel of its own new story.
        if (chatId != null) {
            ArrayList<String> ids = new ArrayList<>();
            ids.add(chatId);
            FlashBridge.loadChats(ids, chats -> {
                updates.chats.addAll(chats);
                FlashBridge.ok(cb, updates);
            });
        } else {
            ArrayList<String> ids = new ArrayList<>();
            ids.add(FlashBridge.client().getUserId());
            FlashBridge.loadProfiles(ids, users -> {
                updates.users.addAll(users);
                FlashBridge.ok(cb, updates);
            });
        }
    }

    private static void uploadAndInsert(TLMethod_stories_sendStory req,
                                        String chatId, TLGen_Peer peer,
                                        RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        // Capture a first-frame thumb before upload consumes the file:
        // story videos stored no thumb_path, so the original viewers
        // sheet preview (and every thumb surface) rendered black.
        final byte[][] storyThumb = {extractStoryThumb(req)};
        FlashBridge.uploadInputMedia(req.media, "stories", me, (media, kind) -> {
            if (media == null) {
                FlashBridge.err(cb, 400, "MEDIA_INVALID");
                return;
            }
            Privacy privacy = parsePrivacy(req.privacy_rules);
            Runnable insert = () -> {
            // period: 6/12/24/48h from the original picker; pinned with no
            // period is its "forever" choice, not 24h.
            long periodSeconds;
            if (req.pinned && req.period <= 0) {
                periodSeconds = 10L * 365 * 86400;
            } else {
                int period = req.period <= 0 ? 86400 : req.period;
                periodSeconds = Math.max(3600, Math.min(period, 172800));
            }
            try {
                JSONObject row = new JSONObject()
                        .put("author_id", me)
                        .put("kind", storyKind(kind, media))
                        .put("media", media)
                        .put("caption", req.caption == null ? "" : req.caption)
                        .put("caption_entities",
                                FlashBridge.entitiesJson(req.entities))
                        .put("media_areas", mediaAreasJson(req.media_areas))
                        .put("privacy", privacy.value)
                        .put("privacy_allow_users", privacy.allow)
                        .put("privacy_disallow_users", privacy.disallow)
                        .put("is_pinned", req.pinned)
                        .put("noforwards", req.noforwards)
                        .put("random_id", req.random_id)
                        .put("expires_at", Instant.now()
                                .plusSeconds(periodSeconds).toString());
                if (chatId != null) row.put("chat_id", chatId);
                insertStory(row, req, chatId, peer, cb, true);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
            };
            if (storyThumb[0] != null && storyThumb[0].length > 0
                    && media.optString("thumb_path", "").isEmpty()) {
                String thumbPath = FlashFiles.newPath(me, "thumb.jpg",
                        "image/jpeg");
                byte[] thumbBytes = storyThumb[0];
                FlashFiles.upload("stories", thumbPath, thumbBytes,
                        "image/jpeg", () -> {
                            try {
                                media.put("thumb_bucket", "stories")
                                     .put("thumb_path", thumbPath)
                                     .put("thumb_mime", "image/jpeg")
                                     .put("thumb_size_bytes",
                                             thumbBytes.length)
                                     .put("thumb_width",
                                             media.optInt("width", 320))
                                     .put("thumb_height",
                                             media.optInt("height", 320));
                            } catch (Exception ignored) {}
                            insert.run();
                        }, insert);
            } else {
                insert.run();
            }
        });
    }

    /** First frame of an uploaded story video as JPEG, or null. */
    private static byte[] extractStoryThumb(
            TLMethod_stories_sendStory req) {
        java.io.File tmp = null;
        android.media.MediaMetadataRetriever retriever = null;
        try {
            if (req == null || req.media == null
                    || req.media.file == null) return null;
            String name = req.media.file.name == null
                    ? "" : req.media.file.name.toLowerCase();
            boolean video = name.endsWith(".mp4") || name.endsWith(".mov")
                    || name.endsWith(".webm") || name.endsWith(".mkv");
            if (!video && req.media.mime_type != null) {
                video = req.media.mime_type.startsWith("video/");
            }
            if (!video) return null;
            byte[] bytes = FlashFiles.assemble(req.media.file);
            if (bytes == null || bytes.length == 0) return null;
            tmp = java.io.File.createTempFile("story-thumb", ".mp4",
                    org.telegram.messenger.ApplicationLoader
                            .applicationContext.getCacheDir());
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(tmp)) {
                out.write(bytes);
            }
            retriever = new android.media.MediaMetadataRetriever();
            retriever.setDataSource(tmp.getAbsolutePath());
            android.graphics.Bitmap frame =
                    retriever.getFrameAtTime(0,
                            android.media.MediaMetadataRetriever
                                    .OPTION_CLOSEST_SYNC);
            if (frame == null) return null;
            java.io.ByteArrayOutputStream jpeg =
                    new java.io.ByteArrayOutputStream();
            frame.compress(android.graphics.Bitmap.CompressFormat.JPEG,
                    85, jpeg);
            frame.recycle();
            return jpeg.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            try { if (retriever != null) retriever.release(); }
            catch (Exception ignored) {}
            if (tmp != null) tmp.delete();
        }
    }

    private static void insertStory(JSONObject row,
                                    TLMethod_stories_sendStory req,
                                    String chatId, TLGen_Peer peer,
                                    RequestDelegate cb,
                                    boolean allowColumnFallback) {
        FlashBridge.client().insert("stories", row,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject story = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (story == null) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                            return;
                        }
                        addStoryToAlbums(story, req.albums,
                                () -> deliverStory(story, peer, chatId, cb));
                    }
                    @Override public void onError(int code, String msg) {
                        FileLog.d("FlashStories insert failed code=" + code
                                + " msg=" + msg);
                        if (allowColumnFallback
                                && (row.has("caption_entities")
                                    || row.has("media_areas"))) {
                            // Pre-v32 server: unknown column. Embed in
                            // media json (toStory reads the fallback) and
                            // retry once instead of losing the story.
                            try {
                                JSONObject media = row.optJSONObject("media");
                                if (media != null) {
                                    media.put("_caption_entities",
                                            row.optJSONArray("caption_entities"));
                                    media.put("_media_areas",
                                            row.optJSONArray("media_areas"));
                                }
                                row.remove("caption_entities");
                                row.remove("media_areas");
                                insertStory(row, req, chatId, peer, cb, false);
                                return;
                            } catch (Exception ignored) {}
                        }
                        // Unique (author_id, random_id) race / lost
                        // response: the story may exist already.
                        if (req.random_id != 0) {
                            String me = FlashBridge.client().getUserId();
                            FlashBridge.client().select("stories",
                                    "author_id=eq." + me
                                            + "&random_id=eq." + req.random_id
                                            + "&select=*&limit=1",
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray rows) {
                                            JSONObject existing = rows.length() > 0
                                                    ? rows.optJSONObject(0) : null;
                                            if (existing != null) {
                                                deliverStory(existing, peer,
                                                        chatId, cb);
                                            } else {
                                                FlashBridge.err(cb, 403,
                                                        "STORY_SEND_FORBIDDEN");
                                            }
                                        }
                                        @Override public void onError(int c, String m) {
                                            FlashBridge.err(cb, 403,
                                                    "STORY_SEND_FORBIDDEN");
                                        }
                                    });
                        } else {
                            FlashBridge.err(cb, 403, "STORY_SEND_FORBIDDEN");
                        }
                    }
                });
    }

    private static void edit(TLMethod_stories_editStory req, RequestDelegate cb) {
        ArrayList<Integer> one = new ArrayList<>();
        one.add(req.id);
        resolveStoryUuids(one, (uuids, complete) -> {
        if (uuids.isEmpty()) { FlashBridge.err(cb, 400, "STORY_ID_INVALID"); return; }
        final String storyId = uuids.get(0);
        // TL flags: 1 media, 2 caption+entities, 4 privacy rules,
        // 8 media_areas, 16 music. Only flagged fields are sent;
        // the atomic RPC changes exactly those and never expires_at,
        // so caption-only cannot widen a restricted audience and
        // audience-only cannot erase caption/links/stickers.
        final int flags = req.flags;
        peerIds(req.peer, (authorId, chatId, peer) -> {
            java.util.function.BiConsumer<JSONObject, String> save = (media, kind) -> {
                try {
                    JSONObject args = new JSONObject()
                            .put("p_story", storyId)
                            .put("p_flags", flags);
                    if ((flags & 2) != 0) {
                        args.put("p_caption", req.caption == null ? "" : req.caption)
                                .put("p_caption_entities",
                                        FlashBridge.entitiesJson(req.entities));
                    }
                    if ((flags & 8) != 0) {
                        args.put("p_media_areas", mediaAreasJson(req.media_areas));
                    }
                    if ((flags & 4) != 0) {
                        Privacy privacy = parsePrivacy(req.privacy_rules);
                        args.put("p_privacy", privacy.value)
                                .put("p_allow", privacy.allow)
                                .put("p_disallow", privacy.disallow);
                    }
                    if ((flags & 1) != 0 && media != null) {
                        args.put("p_media", media)
                                .put("p_kind", storyKind(kind, media));
                    }
                    FileLog.d("FlashStories edit flags=" + flags);
                    FlashBridge.client().rpc("flash_edit_story", args,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject story = rpcObject(rows);
                                    if (story == null) {
                                        FlashBridge.err(cb, 403, "STORY_EDIT_FORBIDDEN");
                                        return;
                                    }
                                    TLGen_Updates_updates updates = new TLGen_Updates_updates();
                                    TLGen_Update_updateStory update =
                                            new TLGen_Update_updateStory();
                                    update.peer = peer;
                                    update.story = toStory(story);
                                    updates.updates.add(update);
                                    updates.date = (int) (System.currentTimeMillis() / 1000);
                                    FlashBridge.ok(cb, updates);
                                }
                                @Override public void onError(int code, String msg) {
                                    String m = msg == null ? "" : msg;
                                    if (m.contains("story_editing_disabled")) {
                                        FlashBridge.err(cb, 403, "STORY_EDITING_DISABLED");
                                    } else if (m.contains("story_not_found")) {
                                        FlashBridge.err(cb, 404, "STORY_NOT_FOUND");
                                    } else {
                                        FlashBridge.err(cb, 403, "STORY_EDIT_FORBIDDEN");
                                    }
                                }
                            });
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            };
            if ((flags & 1) != 0 && req.media != null) {
                FlashBridge.uploadInputMedia(req.media, "stories",
                        FlashBridge.client().getUserId(), (media, kind) -> {
                            if (media == null) {
                                // Never save the rest silently when the
                                // requested media replacement failed.
                                FlashBridge.err(cb, 500, "STORY_MEDIA_UPLOAD_FAILED");
                                return;
                            }
                            save.accept(media, kind);
                        });
            } else {
                save.accept(null, null);
            }
        });
        });
    }

    private static void updateStoryRow(String storyId, JSONObject row,
                                       TLGen_Peer peer, RequestDelegate cb,
                                       boolean allowColumnFallback) {
        FlashBridge.client().update("stories", "id=eq." + storyId, row,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject story = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (story == null) {
                            // RLS filtered the row out of RETURNING: the
                            // edit did not land (not own/admin story).
                            FlashBridge.err(cb, 403, "STORY_EDIT_FORBIDDEN");
                            return;
                        }
                        TLGen_Updates_updates updates = new TLGen_Updates_updates();
                        TLGen_Update_updateStory update =
                                new TLGen_Update_updateStory();
                        update.peer = peer;
                        update.story = toStory(story);
                        updates.updates.add(update);
                        updates.date = (int) (System.currentTimeMillis() / 1000);
                        FlashBridge.ok(cb, updates);
                    }
                    @Override public void onError(int code, String msg) {
                        if (allowColumnFallback
                                && (row.has("caption_entities")
                                    || row.has("media_areas"))) {
                            row.remove("caption_entities");
                            row.remove("media_areas");
                            updateStoryRow(storyId, row, peer, cb, false);
                        } else {
                            FlashBridge.err(cb, 403, "STORY_EDIT_FORBIDDEN");
                        }
                    }
                });
    }

    private interface UuidsCallback {
        void onUuids(ArrayList<String> uuids, boolean complete);
    }

    /** int story ids -> uuids. The persisted seq mapping covers
     *  every loaded story; an id this device never mapped (reply
     *  header, restored cache) resolves by seq on the server
     *  instead of failing as a missing uuid. */
    private static void resolveStoryUuids(ArrayList<Integer> ids,
                                          UuidsCallback callback) {
        ArrayList<String> uuids = new ArrayList<>();
        ArrayList<Long> unknownSeqs = new ArrayList<>();
        if (ids != null) {
            for (Integer id : ids) {
                if (id == null) continue;
                String uuid = FlashBridge.uuidForInt(id);
                if (uuid != null) {
                    if (!uuids.contains(uuid)) uuids.add(uuid);
                } else if (id > FlashBridge.STORY_ID_BASE) {
                    unknownSeqs.add((long) (id - FlashBridge.STORY_ID_BASE));
                }
            }
        }
        if (unknownSeqs.isEmpty()) {
            callback.onUuids(uuids,
                    ids == null || uuids.size() >= ids.size());
            return;
        }
        StringBuilder in = new StringBuilder("seq=in.(");
        for (int i = 0; i < unknownSeqs.size(); i++) {
            if (i > 0) in.append(',');
            in.append(unknownSeqs.get(i));
        }
        in.append(")&select=id,seq");
        FlashBridge.client().select("stories", in.toString(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row != null) {
                                FlashBridge.registerStoryRow(row);
                                String uuid = row.optString("id", "");
                                if (!uuid.isEmpty()
                                        && !uuids.contains(uuid)) {
                                    uuids.add(uuid);
                                }
                            }
                        }
                        callback.onUuids(uuids,
                                ids == null || uuids.size() >= ids.size());
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onUuids(uuids, false);
                    }
                });
    }

    /** One atomic server mark (flash_mark_stories_read): views for
     *  every story up to the mark, stealth-safe, monotonic. Waits
     *  for the result, retries once (idempotent), and reports a
     *  real error instead of the old fake success. */
    private static void markReadRpc(JSONObject args, RequestDelegate cb,
                                    int attempt) {
        FlashBridge.client().rpc("flash_mark_stories_read", args,
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb,
                                new TLEnumObject<>(TLGen_Bool.boolTrue));
                    }
                    @Override public void onError(int code, String msg) {
                        if (attempt < 1) {
                            markReadRpc(args, cb, attempt + 1);
                        } else {
                            FileLog.d("stories mark read failed code="
                                    + code + " msg=" + msg);
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                });
    }

    private static void read(TLGen_InputPeer input, int maxId, RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            try {
                JSONObject args = new JSONObject();
                String uuid = FlashBridge.uuidForInt(maxId);
                if (uuid != null) {
                    args.put("p_max_story", uuid);
                } else if (maxId > FlashBridge.STORY_ID_BASE) {
                    if (chatId != null) args.put("p_chat", chatId);
                    else args.put("p_author", authorId);
                    args.put("p_max_seq",
                            (long) (maxId - FlashBridge.STORY_ID_BASE));
                } else {
                    FlashBridge.err(cb, 400, "STORY_ID_INVALID");
                    return;
                }
                markReadRpc(args, cb, 0);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    /** Album/pinned/single-story view: same atomic RPC with the
     *  exact story set, so it records the view AND advances the
     *  peer mark (the old path only upserted story_views and
     *  answered boolTrue on every failure). */
    private static void incrementViews(TLGen_InputPeer input, ArrayList<Integer> ids,
                                       RequestDelegate cb) {
        if (ids == null || ids.isEmpty()) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        resolveStoryUuids(ids, (uuids, complete) -> {
            if (!complete || uuids.isEmpty()) {
                FlashBridge.err(cb, 400, "STORY_ID_INVALID");
                return;
            }
            try {
                JSONArray array = new JSONArray();
                for (String uuid : uuids) array.put(uuid);
                markReadRpc(new JSONObject().put("p_story_ids", array),
                        cb, 0);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void views(TLGen_InputPeer input, ArrayList<Integer> ids,
                              RequestDelegate cb) {
        resolveStoryUuids(ids, (uuids, complete) -> {
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLGen_stories_StoryViews());
            return;
        }
        FlashBridge.client().select("stories",
                "id=in.(" + String.join(",", uuids) + ")&select=*",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        loadViewsAndReactions(rows, () -> {
                            TLGen_stories_StoryViews res =
                                    new TLGen_stories_StoryViews();
                            Set<String> viewers = new HashSet<>();
                            Map<String, String> authorByStory =
                                    new HashMap<>();
                            for (int i = 0; i < rows.length(); i++) {
                                JSONObject row = rows.optJSONObject(i);
                                if (row != null) {
                                    authorByStory.put(row.optString("id"),
                                            row.optString("author_id"));
                                }
                            }
                            for (String uuid : uuids) {
                                res.views.add(viewsObject(uuid,
                                        authorByStory.get(uuid)));
                                ArrayList<JSONObject> viewRows = viewCache().get(uuid);
                                if (viewRows != null) {
                                    for (JSONObject row : viewRows) {
                                        viewers.add(row.optString("viewer_id"));
                                    }
                                }
                            }
                            FlashBridge.loadProfilesExisting(new ArrayList<>(viewers), users -> {
                                res.users.addAll(users);
                                FlashBridge.ok(cb, res);
                            });
                        });
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
        });
    }

    private static void viewsList(TLMethod_stories_getStoryViewsList req,
                                  RequestDelegate cb) {
        ArrayList<Integer> one = new ArrayList<>();
        one.add(req.id);
        resolveStoryUuids(one, (uuids, complete) -> {
        if (uuids.isEmpty()) {
            FlashBridge.err(cb, 400, "STORY_ID_INVALID");
            return;
        }
        String storyId = uuids.get(0);
        // Fetch the full set (bounded) and page locally: the old code
        // returned only viewers (reactors who never opened the story were
        // invisible), ignored offset/just_contacts/reactions_first, and
        // reported count = page size instead of the total.
        FlashBridge.client().select("stories",
                "id=eq." + storyId + "&select=author_id",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray storyRows) {
                        String authorId = storyRows.length() > 0
                                && storyRows.optJSONObject(0) != null
                                ? storyRows.optJSONObject(0)
                                        .optString("author_id", "")
                                : "";
                        FlashBridge.client().select("story_views",
                "story_id=eq." + storyId
                        + "&select=*&order=viewed_at.desc&limit=1000",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.client().select("story_reactions",
                                "story_id=eq." + storyId + "&select=*",
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray reactions) {
                                        buildViewsList(req, rows, reactions,
                                                authorId, cb);
                                    }
                                    @Override public void onError(int code, String msg) {
                                        buildViewsList(req, rows,
                                                new JSONArray(), authorId, cb);
                                    }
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
        });
    }

    private static void buildViewsList(TLMethod_stories_getStoryViewsList req,
                                       JSONArray rows, JSONArray reactions,
                                       String authorId,
                                       RequestDelegate cb) {
        Map<String, JSONObject> reactionByUser = new LinkedHashMap<>();
        for (int i = 0; i < reactions.length(); i++) {
            JSONObject row = reactions.optJSONObject(i);
            if (row != null) reactionByUser.put(row.optString("user_id"), row);
        }
        ArrayList<TLGen_StoryView_storyView> entries = new ArrayList<>();
        Set<String> viewers = new HashSet<>();
        Set<String> seen = new HashSet<>();
        Set<Long> viewUserIds = new HashSet<>();
        String author = authorId;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String viewer = row.optString("user_id", row.optString("viewer_id"));
            // Author never lists as own viewer (channel author is
            // the poster; personal author is me, the list owner).
            if (viewer.isEmpty() || viewer.equals(author)
                    || !seen.add(viewer)) continue;
            viewUserIds.add(FlashBridge.longId(viewer));
            viewers.add(viewer);
            TLGen_StoryView_storyView view = new TLGen_StoryView_storyView();
            view.user_id = FlashBridge.longId(viewer);
            view.date = (int) FlashBridge.epochSeconds(
                    row.optString("viewed_at", null));
            JSONObject reaction = reactionByUser.get(viewer);
            if (reaction != null) {
                String emoji = reaction.optString("emoji", "");
                if (!emoji.isEmpty()) view.reaction = reactionObject(emoji);
            }
            entries.add(view);
        }
        for (Map.Entry<String, JSONObject> entry : reactionByUser.entrySet()) {
            if (seen.contains(entry.getKey())
                    || entry.getKey().equals(author)) continue;
            viewers.add(entry.getKey());
            TLGen_StoryView_storyView view = new TLGen_StoryView_storyView();
            view.user_id = FlashBridge.longId(entry.getKey());
            view.date = (int) FlashBridge.epochSeconds(
                    entry.getValue().optString("created_at", null));
            String emoji = entry.getValue().optString("emoji", "");
            if (!emoji.isEmpty()) view.reaction = reactionObject(emoji);
            entries.add(view);
        }
        if (req.reactions_first) {
            entries.sort((a, b) -> Boolean.compare(b.reaction != null,
                    a.reaction != null));
        }
        Runnable deliver = () -> {
            int offset = 0;
            try {
                offset = Math.max(0, Integer.parseInt(
                        req.offset == null ? "0" : req.offset));
            } catch (Exception ignored) {}
            int limit = Math.max(1, Math.min(req.limit <= 0 ? 50 : req.limit, 100));
            final int pageOffset = offset;
            final int pageLimit = limit;
            TLGen_stories_StoryViewsList_storyViewsList res = new TLGen_stories_StoryViewsList_storyViewsList();
            FlashBridge.loadProfilesExisting(new ArrayList<>(viewers), users -> {
                java.util.Set<Long> real = new HashSet<>();
                for (TLGen_User u : users) real.add(u.id);
                // Filter first, then page and count: count must
                // equal the entries the sheet can actually show
                // (the old code paged, then dropped profile-less
                // viewers, so count and list disagreed).
                entries.removeIf(v -> !real.contains(v.user_id));
                res.count = entries.size();
                int viewsCount = 0;
                int reactionsCount = 0;
                for (TLGen_StoryView_storyView entry : entries) {
                    if (viewUserIds.contains(entry.user_id)) viewsCount++;
                    if (entry.reaction != null) reactionsCount++;
                }
                res.views_count = viewsCount;
                res.reactions_count = reactionsCount;
                for (int i = pageOffset;
                        i < Math.min(entries.size(),
                                pageOffset + pageLimit); i++) {
                    res.views.add(entries.get(i));
                }
                if (pageOffset + pageLimit < entries.size()) {
                    res.next_offset = String.valueOf(
                            pageOffset + pageLimit);
                    res.flags |= 1;
                }
                res.users.addAll(users);
                FlashBridge.ok(cb, res);
            });
        };
        if (req.just_contacts) {
            String me = FlashBridge.client().getUserId();
            FlashBridge.client().select("contacts",
                    "owner_id=eq." + me + "&select=contact_id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray contacts) {
                            Set<String> contactIds = new HashSet<>();
                            for (int i = 0; i < contacts.length(); i++) {
                                JSONObject row = contacts.optJSONObject(i);
                                if (row != null) {
                                    contactIds.add(row.optString("contact_id"));
                                }
                            }
                            entries.removeIf(view -> {
                                String uuid = FlashBridge.uuidForLong(view.user_id);
                                return uuid == null || !contactIds.contains(uuid);
                            });
                            deliver.run();
                        }
                        @Override public void onError(int code, String msg) {
                            deliver.run();
                        }
                    });
        } else {
            deliver.run();
        }
    }

    private static void react(TLGen_InputPeer input, int storyIntId,
                              TLRPC.Reaction reaction, RequestDelegate cb) {
        ArrayList<Integer> one = new ArrayList<>();
        one.add(storyIntId);
        resolveStoryUuids(one, (uuids, complete) -> {
        if (uuids.isEmpty()) {
            FlashBridge.err(cb, 400, "STORY_ID_INVALID");
            return;
        }
        String storyId = uuids.get(0);
        String emoji = reactionString(reaction);
        if (emoji.isEmpty()) {
            FlashBridge.client().delete("story_reactions",
                    "story_id=eq." + storyId + "&user_id=eq."
                            + FlashBridge.client().getUserId(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403,
                                    "STORY_REACTION_FORBIDDEN");
                        }
                    });
            return;
        }
        try {
            FlashBridge.client().upsert("story_reactions", "story_id,user_id",
                    new JSONObject().put("story_id", storyId)
                            .put("user_id", FlashBridge.client().getUserId())
                            .put("emoji", emoji),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            // Reacting means viewed: advance the
                            // read mark too (view row itself is
                            // recorded by the server trigger,
                            // stealth-safe).
                            try {
                                JSONArray array = new JSONArray();
                                array.put(storyId);
                                markReadRpc(new JSONObject()
                                        .put("p_story_ids", array), cb, 0);
                            } catch (Exception e) {
                                FlashBridge.ok(cb, new TLEnumObject<>(
                                        TLGen_Bool.boolTrue));
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STORY_REACTION_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
        });
    }

    private static void delete(TLGen_InputPeer input, ArrayList<Integer> ids,
                               RequestDelegate cb) {
        resolveStoryUuids(ids, (uuids, complete) -> {
        if (!complete) {
            FlashBridge.err(cb, 400, "STORY_ID_INVALID");
            return;
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        FlashBridge.client().delete("stories",
                "id=in.(" + String.join(",", uuids) + ")",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                    }
                    @Override public void onError(int code, String msg) {
                        FlashBridge.err(cb, 403, "STORY_DELETE_FORBIDDEN");
                    }
                });
        });
    }

    private static void togglePinned(TLGen_InputPeer input, ArrayList<Integer> ids,
                                     boolean pinned, RequestDelegate cb) {
        resolveStoryUuids(ids, (uuids, complete) -> {
        if (!complete) {
            FlashBridge.err(cb, 400, "STORY_ID_INVALID");
            return;
        }
        if (uuids.isEmpty()) {
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            return;
        }
        try {
            FlashBridge.client().update("stories",
                    "id=in.(" + String.join(",", uuids) + ")",
                    new JSONObject().put("is_pinned", pinned),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, "STORY_PIN_FORBIDDEN");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
        });
    }

    private static void toggleHidden(TLGen_InputPeer input, boolean hidden,
                                     RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            if (authorId == null) {
                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                return;
            }
            String me = FlashBridge.client().getUserId();
            if (hidden) {
                try {
                    FlashBridge.client().upsert("story_hidden_peers", "viewer_id,author_id",
                            new JSONObject().put("viewer_id", me)
                                    .put("author_id", authorId),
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
            } else {
                FlashBridge.client().delete("story_hidden_peers",
                        "viewer_id=eq." + me + "&author_id=eq." + authorId,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 500, "FLASH_ERROR");
                            }
                        });
            }
        });
    }


    // ---------- Saved story albums (original Profile > Posts) ----------
    // Server: story_albums/story_album_items + RPCs enforcing the
    // saved_story_albums flag, Admin limits, album privacy and each
    // story's own privacy. Album title/cover reach a visitor only
    // when at least one story in it is visible to them.

    private static JSONObject rpcObject(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject obj = rows.optJSONObject(0);
        if (obj != null) return obj;
        try {
            return new JSONObject(rows.optString(0, ""));
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray uuidArray(ArrayList<Integer> ids) {
        JSONArray result = new JSONArray();
        if (ids != null) {
            for (Integer id : ids) {
                String uuid = id == null ? null : FlashBridge.uuidForInt(id);
                if (uuid != null) result.put(uuid);
            }
        }
        return result;
    }

    private static TLGen_StoryAlbum toAlbum(JSONObject row) {
        TLGen_StoryAlbum album = new TLGen_StoryAlbum();
        album.album_id = (int) row.optLong("album_id", 0);
        album.title = row.optString("title", "");
        JSONObject cover = row.optJSONObject("cover_media");
        if (cover != null) {
            TLRPC.MessageMedia media = FlashFiles.messageMedia(cover,
                    row.optString("cover_kind", "photo"));
            if (media instanceof TLRPC.TL_messageMediaPhoto) {
                album.icon_photo =
                        ((TLRPC.TL_messageMediaPhoto) media).photo;
            } else if (media instanceof TLRPC.TL_messageMediaDocument) {
                album.icon_video =
                        ((TLRPC.TL_messageMediaDocument) media).document;
            }
        }
        return album;
    }

    private static String albumError(String msg) {
        if (msg != null && msg.contains("album_limit_reached")) {
            return "STORIES_ALBUMS_LIMIT";
        }
        if (msg != null && msg.contains("album_story_limit_reached")) {
            return "STORIES_ALBUM_STORIES_LIMIT";
        }
        if (msg != null && msg.contains("feature_disabled")) {
            return "FEATURE_DISABLED";
        }
        return "ALBUM_FORBIDDEN";
    }

    private static void getAlbums(TLGen_InputPeer input,
                                  RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            try {
                JSONObject args = new JSONObject();
                if (chatId != null) args.put("p_chat", chatId);
                else args.put("p_owner", authorId);
                FlashBridge.client().rpc("flash_story_albums_list", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                TLGen_stories_Albums_albums res =
                                        new TLGen_stories_Albums_albums();
                                res.albums = new ArrayList<>();
                                for (int i = 0; i < rows.length(); i++) {
                                    JSONObject row = rows.optJSONObject(i);
                                    if (row != null) {
                                        res.albums.add(toAlbum(row));
                                    }
                                }
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int code, String msg) {
                                // A failed load is not "no albums":
                                // silent error keeps the previous
                                // list instead of blanking it.
                                FlashBridge.errSilent(cb, "FLASH_ERROR");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.errSilent(cb, "FLASH_ERROR");
            }
        });
    }

    private static void createAlbum(TLGen_InputPeer input, String title,
                                    ArrayList<Integer> stories,
                                    RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            try {
                JSONObject args = new JSONObject()
                        .put("p_title", title == null ? "" : title)
                        .put("p_story_ids", uuidArray(stories));
                if (chatId != null) args.put("p_chat", chatId);
                else args.put("p_owner", authorId);
                FlashBridge.client().rpc("flash_story_album_create", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rpcObject(rows);
                                if (row == null) {
                                    FlashBridge.err(cb, 403,
                                            "ALBUM_FORBIDDEN");
                                    return;
                                }
                                FlashBridge.ok(cb, toAlbum(row));
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, albumError(msg));
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void updateAlbum(TLMethod_stories_updateAlbum req,
                                    RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_album_id", req.album_id);
            if (req.title != null) args.put("p_title", req.title);
            if (req.add_stories != null) {
                args.put("p_add", uuidArray(req.add_stories));
            }
            if (req.delete_stories != null) {
                args.put("p_delete", uuidArray(req.delete_stories));
            }
            if (req.order != null) {
                args.put("p_order", uuidArray(req.order));
            }
            FlashBridge.client().rpc("flash_story_album_update", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rpcObject(rows);
                            if (row == null) {
                                FlashBridge.err(cb, 403, "ALBUM_FORBIDDEN");
                                return;
                            }
                            FlashBridge.ok(cb, toAlbum(row));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, albumError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void deleteAlbum(int albumId, RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_story_album_delete",
                    new JSONObject().put("p_album_id", albumId),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.err(cb, 403, albumError(msg));
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void reorderAlbums(TLGen_InputPeer input,
                                      ArrayList<Integer> order,
                                      RequestDelegate cb) {
        peerIds(input, (authorId, chatId, peer) -> {
            try {
                JSONArray ids = new JSONArray();
                if (order != null) {
                    for (Integer id : order) {
                        if (id != null) ids.put(id.intValue());
                    }
                }
                JSONObject args = new JSONObject().put("p_order", ids);
                if (chatId != null) args.put("p_chat", chatId);
                else args.put("p_owner", authorId);
                FlashBridge.client().rpc("flash_story_albums_reorder", args,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            }
                            @Override public void onError(int code, String msg) {
                                FlashBridge.err(cb, 403, albumError(msg));
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void albumStories(int albumId, int offset, int limit,
                                     RequestDelegate cb) {
        try {
            FlashBridge.client().rpc("flash_story_album_stories",
                    new JSONObject().put("p_album_id", albumId)
                            .put("p_offset", Math.max(0, offset))
                            .put("p_limit", limit <= 0 ? 100 : limit),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject result = rpcObject(rows);
                            JSONArray stories = result == null ? null
                                    : result.optJSONArray("stories");
                            if (stories == null) stories = new JSONArray();
                            final JSONArray page = stories;
                            loadViewsAndReactions(page, () -> {
                                TLGen_stories_Stories res =
                                        new TLGen_stories_Stories();
                                Set<String> authors = new HashSet<>();
                                for (int i = 0; i < page.length(); i++) {
                                    JSONObject row = page.optJSONObject(i);
                                    if (row == null) continue;
                                    try {
                                        row.put("_album_ids",
                                                new JSONArray()
                                                        .put(albumId));
                                    } catch (Exception ignored) {}
                                    res.stories.add(toStory(row));
                                    authors.add(row.optString("author_id"));
                                }
                                res.count = result == null
                                        ? res.stories.size()
                                        : (int) result.optLong("count",
                                                res.stories.size());
                                FlashBridge.loadProfiles(
                                        new ArrayList<>(authors), users -> {
                                            res.users.addAll(users);
                                            FlashBridge.ok(cb, res);
                                        });
                            });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    /** Story-creation album picker (original privacy sheet): the new
     *  story joins the selected albums server-side before delivery,
     *  so the profile tab shows it saved immediately. */
    private static void addStoryToAlbums(JSONObject story,
                                         ArrayList<Integer> albums,
                                         Runnable done) {
        if (albums == null || albums.isEmpty() || story == null) {
            done.run();
            return;
        }
        String storyId = story.optString("id", "");
        JSONArray one = new JSONArray();
        one.put(storyId);
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(albums.size());
        Runnable join = () -> {
            if (pending.decrementAndGet() == 0) done.run();
        };
        for (Integer albumId : albums) {
            if (albumId == null) { join.run(); continue; }
            try {
                FlashBridge.client().rpc("flash_story_album_update",
                        new JSONObject().put("p_album_id", albumId)
                                .put("p_add", one),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                join.run();
                            }
                            @Override public void onError(int code, String msg) {
                                join.run();
                            }
                        });
            } catch (Exception e) {
                join.run();
            }
        }
    }

    public static void realtime(String table, String event, JSONObject record,
                                JSONObject oldRecord) {
        JSONObject row = record != null ? record : oldRecord;
        if (row == null) return;
        if ("story_albums".equals(table)
                || "story_album_items".equals(table)) {
            // Album created/renamed/reordered/removed or a story
            // added/removed on another device (or by Admin): reload
            // the original profile collections so the Posts tabs
            // repaint live. Items carry no owner; the album row
            // event and the story pin update cover that repaint,
            // and an open album list reloads on tab entry.
            String ownerId = row.optString("owner_id", "");
            String chatId = row.optString("chat_id", "");
            long dialogId = 0;
            if (!chatId.isEmpty() && !"null".equals(chatId)) {
                dialogId = -FlashBridge.longId(chatId);
            } else if (!ownerId.isEmpty() && !"null".equals(ownerId)) {
                dialogId = FlashBridge.longId(ownerId);
            }
            if (dialogId != 0) {
                final long target = dialogId;
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
                    try {
                        org.telegram.messenger.MessagesController
                                .getInstance(FlashBridge.currentAccount())
                                .getStoriesController()
                                .getStoryAlbumsList(target)
                                .invalidate(true);
                    } catch (Throwable ignored) {}
                });
            }
            return;
        }
        if ("story_audience_events".equals(table)) {
            // Audience narrowed/widened: a removed viewer receives no
            // stories UPDATE through RLS realtime, so this per-viewer
            // event is the removal signal. Added: fetch + push story.
            String storyId = row.optString("story_id", "");
            String authorId = row.optString("author_id", "");
            if (storyId.isEmpty() || authorId.isEmpty()) return;
            TLGen_Updates_updates updates = new TLGen_Updates_updates();
            TLGen_Update_updateStory update = new TLGen_Update_updateStory();
            TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
            peer.user_id = FlashBridge.longId(authorId);
            update.peer = peer;
            if ("removed".equals(row.optString("change"))) {
                TL_stories.TL_storyItemDeleted deleted =
                        new TL_stories.TL_storyItemDeleted();
                deleted.id = FlashBridge.storyIntId(storyId);
                update.story = deleted;
                updates.updates.add(update);
                FlashBridge.pushUpdates(updates);
            } else {
                FlashBridge.client().select("stories",
                        "id=eq." + storyId + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() > 0 && rows.optJSONObject(0) != null) {
                                    realtime("stories", "UPDATE",
                                            rows.optJSONObject(0), null);
                                }
                            }
                            @Override public void onError(int code, String msg) {}
                        });
            }
            return;
        }
        if ("story_read_state".equals(table)) {
            // Another device/session marked stories read: push the
            // original updateReadStories so rings fade live here.
            if ("DELETE".equals(event)) return;
            long seq = row.optLong("max_read_seq", 0);
            if (seq <= 0) return;
            TLGen_Updates_updates updates = new TLGen_Updates_updates();
            TLGen_Update_updateReadStories update =
                    new TLGen_Update_updateReadStories();
            String chatId = row.optString("chat_id", "");
            if (!chatId.isEmpty() && !"null".equals(chatId)) {
                TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
                peer.channel_id = FlashBridge.longId(chatId);
                update.peer = peer;
            } else {
                TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                peer.user_id = FlashBridge.longId(
                        row.optString("author_id"));
                update.peer = peer;
            }
            update.max_id = FlashBridge.STORY_ID_BASE + (int) seq;
            updates.updates.add(update);
            FlashBridge.pushUpdates(updates);
            return;
        }
        if ("stories".equals(table)) {
            TLGen_Updates_updates updates = new TLGen_Updates_updates();
            TLGen_Update_updateStory update = new TLGen_Update_updateStory();
            String chatId = row.optString("chat_id", "");
            if (!chatId.isEmpty() && !"null".equals(chatId)) {
                TLGen_Peer_peerChannel peer = new TLGen_Peer_peerChannel();
                peer.channel_id = FlashBridge.longId(chatId);
                update.peer = peer;
            } else {
                TLGen_Peer_peerUser peer = new TLGen_Peer_peerUser();
                peer.user_id = FlashBridge.longId(row.optString("author_id"));
                update.peer = peer;
            }
            if ("DELETE".equals(event)) {
                TL_stories.TL_storyItemDeleted deleted =
                        new TL_stories.TL_storyItemDeleted();
                deleted.id = FlashBridge.storyIdOfRow(row);
                update.story = deleted;
                updates.updates.add(update);
                FlashBridge.pushUpdates(updates);
            } else {
                // Load real views/reactions first: toStory on an empty
                // cache overwrote the count with 0 ("No views yet"
                // under a viewers sheet that lists viewers).
                JSONArray rows = new JSONArray();
                rows.put(row);
                loadViewsAndReactions(rows, () -> {
                    update.story = toStory(row);
                    updates.updates.add(update);
                    FlashBridge.pushUpdates(updates);
                });
            }
        } else if ("story_views".equals(table) || "story_reactions".equals(table)) {
            // Views/reactions refresh through getStoriesViews; realtime event
            // still wakes the original controller via a story update when the
            // story row is known locally.
            String storyId = row.optString("story_id", "");
            if (!storyId.isEmpty()) {
                FlashBridge.client().select("stories", "id=eq." + storyId + "&select=*",
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                if (rows.length() > 0 && rows.optJSONObject(0) != null) {
                                    realtime("stories", "UPDATE",
                                            rows.optJSONObject(0), null);
                                }
                            }
                            @Override public void onError(int code, String msg) {}
                        });
            }
        }
    }

    /** Per-story stats from real story_views (original stats screen). */
    private static void storyStats(TLGen_InputPeer peer, int storyId,
                                   RequestDelegate cb) {
        TLGen_stats_StoryStats res =
                new TLGen_stats_StoryStats();
        ArrayList<Integer> one = new ArrayList<>();
        one.add(storyId);
        resolveStoryUuids(one, (uuids, complete) -> {
        if (uuids.isEmpty()) {
            res.views_graph = statsGraphError();
            res.reactions_by_emotion_graph = statsGraphError();
            FlashBridge.ok(cb, res);
            return;
        }
        String storyUuid = uuids.get(0);
        FlashBridge.client().select("story_views",
                "story_id=eq." + storyUuid + "&"
                        + "select=viewed_at&limit=1000",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray rows) {
                // story_views RLS already scopes to own stories; the
                // graph is real view counts by day for visible rows.
                java.util.TreeMap<Long, Long> byDay =
                        new java.util.TreeMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    long viewed = FlashBridge.epochSeconds(
                            row.optString("viewed_at", null));
                    if (viewed > 0) {
                        long day = viewed - (viewed % 86400);
                        byDay.put(day, byDay.getOrDefault(day, 0L) + 1);
                    }
                }
                res.views_graph = byDay.isEmpty() ? statsGraphError()
                        : statsDailyGraph(byDay, "Views");
                res.reactions_by_emotion_graph = statsGraphError();
                FlashBridge.ok(cb, res);
            }
            @Override public void onError(int code, String msg) {
                res.views_graph = statsGraphError();
                res.reactions_by_emotion_graph = statsGraphError();
                FlashBridge.ok(cb, res);
            }
        });
        });
    }

    private static TLGen_StatsGraph
            statsGraphError() {
        TLGen_StatsGraph_statsGraphError error =
                new TLGen_StatsGraph_statsGraphError();
        error.error = "No data";
        return error;
    }

    private static TLGen_StatsGraph
            statsDailyGraph(java.util.TreeMap<Long, Long> byDay,
                            String name) {
        TLGen_StatsGraph_statsGraph graph =
                new TLGen_StatsGraph_statsGraph();
        StringBuilder x = new StringBuilder("[\"x\"");
        StringBuilder y = new StringBuilder("[\"y0\"");
        for (java.util.Map.Entry<Long, Long> e : byDay.entrySet()) {
            x.append(',').append(e.getKey() * 1000L);
            y.append(',').append(e.getValue());
        }
        graph.json = new TLGen_DataJSON();
        graph.json.data = "{\"columns\":[" + x + "]," + y
                + "],\"types\":{\"x\":\"x\",\"y0\":\"line\"},"
                + "\"names\":{\"y0\":\"" + name + "\"},"
                + "\"colors\":{\"y0\":\"#327FE5\"}}";
        return graph;
    }
}











