package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.TLEnumObject;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Original upload/download TL backed by Supabase Storage. */
public final class FlashFiles {
    // 8: avatars/thumbs/media ranges download in parallel on chat
    // and profile entry; 4 serialised them behind uploads.
    private static final ExecutorService POOL = Executors.newFixedThreadPool(8);
    // Uploads get their own lane: photo sends queued behind eight
    // long-read-timeout downloads looked hung (clock bubble, no
    // progress) although the upload itself was fine.
    private static final ExecutorService UPLOAD_POOL =
            Executors.newFixedThreadPool(2);
    private static final Map<String, java.util.List<RequestDelegate>>
            downloadWaiters = new ConcurrentHashMap<>();
    // Upload parts are per account+file: the same file_id in two
    // accounts must never assemble into each other's upload.
    // ConcurrentSkipListMap, not TreeMap: part acks, assemble and
    // the resume probe run on different threads (stage queue, pool,
    // UI retry), and unsynchronised TreeMap mutation lost/corrupted
    // entries on many-part videos -- assemble then produced a
    // different (truncated) size on every retry or failed outright
    // and the bubble went red.
    private static final Map<String, ConcurrentSkipListMap<Integer, byte[]>>
            PARTS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> TOTALS = new ConcurrentHashMap<>();

    // Healed real dimensions for old photos stored with width/height
    // 0 or 1x1 (all 12 photo rows on the server, 2026-12-27). The
    // square placeholder measured the wrong aspect forever; the
    // first view now decodes the image header (bounded range),
    // caches the truth locally, and reports it to the server
    // (flash_heal_media_dims, first heal wins) so every account and
    // device renders the correct aspect from then on.
    private static final Map<String, int[]> HEALED_DIMS =
            new ConcurrentHashMap<>();
    private static final java.util.Set<String> HEAL_ATTEMPTED =
            ConcurrentHashMap.newKeySet();
    private static volatile boolean healedDimsLoaded;

    private static android.content.SharedPreferences healedDimsPrefs() {
        try {
            return org.telegram.messenger.ApplicationLoader
                    .applicationContext.getSharedPreferences(
                            "flash_photo_dims",
                            android.content.Context.MODE_PRIVATE);
        } catch (Exception e) {
            return null;
        }
    }

    private static int[] healedDims(String bucket, String path) {
        if (!healedDimsLoaded) {
            healedDimsLoaded = true;
            try {
                android.content.SharedPreferences prefs =
                        healedDimsPrefs();
                if (prefs != null) {
                    for (Map.Entry<String, ?> entry
                            : prefs.getAll().entrySet()) {
                        String value = String.valueOf(entry.getValue());
                        int x = value.indexOf('x');
                        if (x <= 0) continue;
                        HEALED_DIMS.put(entry.getKey(), new int[]{
                                Integer.parseInt(
                                        value.substring(0, x)),
                                Integer.parseInt(
                                        value.substring(x + 1))});
                    }
                }
            } catch (Exception ignored) {}
        }
        return HEALED_DIMS.get(bucket + "/" + path);
    }

    private static void scheduleHealDims(String bucket, String path) {
        String key = bucket + "/" + path;
        if (!HEAL_ATTEMPTED.add(key)) return;
        executeBound(() -> {
            try {
                // Header only: JPEG SOF / PNG IHDR / WebP VP8x all
                // sit in the first kilobytes; 64 KB is generous and
                // never downloads the whole photo for layout.
                byte[] bytes = FlashBridge.client().rawBytes("GET",
                        FlashServerConfig.STORAGE_URL
                                + "/object/authenticated/" + bucket
                                + "/" + path,
                        null, null, true, "bytes=0-65535");
                if (bytes == null || bytes.length == 0) return;
                android.graphics.BitmapFactory.Options bounds =
                        new android.graphics.BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.length, bounds);
                if (bounds.outWidth <= 1 || bounds.outHeight <= 1) {
                    return;
                }
                HEALED_DIMS.put(key, new int[]{bounds.outWidth,
                        bounds.outHeight});
                try {
                    android.content.SharedPreferences prefs =
                            healedDimsPrefs();
                    if (prefs != null) {
                        prefs.edit().putString(key, bounds.outWidth
                                + "x" + bounds.outHeight).apply();
                    }
                } catch (Exception ignored) {}
                FlashBridge.client().rpc("flash_heal_media_dims",
                        new JSONObject().put("p_bucket", bucket)
                                .put("p_path", path)
                                .put("p_width", bounds.outWidth)
                                .put("p_height", bounds.outHeight),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(
                                    JSONArray rows) {}
                            @Override public void onError(int code,
                                    String msg) {}
                        });
            } catch (Exception ignored) {
                // Best effort: square placeholder stays this view,
                // next process retries (attempt set is in-memory).
            }
        });
    }

    private static String partKey(long fileId) {
        return FlashBridge.currentAccount() + ":" + fileId;
    }

    /** Pool work re-binds the account that asked for it: an upload /
     *  download for a background account must use THAT account's
     *  token and premium state, never the selected account's. */
    private static void executeBound(Runnable task) {
        final int account = FlashBridge.currentAccount();
        POOL.execute(() -> FlashSupabaseClient.withAccount(account, task));
    }

    private static void executeUploadBound(Runnable task) {
        final int account = FlashBridge.currentAccount();
        UPLOAD_POOL.execute(() ->
                FlashSupabaseClient.withAccount(account, task));
    }

    private FlashFiles() {}

    public interface BytesCallback {
        void onBytes(byte[] bytes);
        void onError();
    }

    public static boolean handle(Object object, RequestDelegate cb) {
        if (object instanceof TLMethod_upload_saveFilePart) {
            TLMethod_upload_saveFilePart req = (TLMethod_upload_saveFilePart) object;
            if (savePart(req.file_id, req.file_part, -1, req.bytes)) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            } else {
                // Never ack a part we did not store: the original
                // counts acked parts as uploaded, so a silent drop
                // here surfaced only at sendMedia as a missing part
                // (MEDIA_INVALID, red bubble) with no way to heal.
                FlashBridge.err(cb, 500, "FILE_PART_INVALID");
            }
            return true;
        }
        if (object instanceof TLMethod_upload_saveBigFilePart) {
            TLMethod_upload_saveBigFilePart req = (TLMethod_upload_saveBigFilePart) object;
            if (savePart(req.file_id, req.file_part, req.file_total_parts, req.bytes)) {
                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
            } else {
                FlashBridge.err(cb, 500, "FILE_PART_INVALID");
            }
            return true;
        }
        if (object instanceof TLMethod_upload_getFile) {
            download((TLMethod_upload_getFile) object, cb);
            return true;
        }
        if (object instanceof TLMethod_upload_getWebFile) {
            FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
            return true;
        }
        return false;
    }

    private static boolean savePart(long fileId, int part, int total,
            NativeByteBuffer buffer) {
        try {
            if (buffer == null || part < 0
                    || (total > 0 && part >= total)
                    || buffer.limit() <= 0) {
                FileLog.e("FlashFiles savePart invalid part=" + part
                        + " total=" + total);
                return false;
            }
            byte[] bytes = new byte[buffer.limit()];
            java.nio.ByteBuffer duplicate = buffer.buffer.duplicate();
            duplicate.position(0);
            duplicate.limit(buffer.limit());
            duplicate.get(bytes);
            // Dedupe by part index: a re-sent part (resume, network
            // flap, retry) overwrites its own slot, never appends,
            // so the assembled size cannot grow between attempts.
            PARTS.computeIfAbsent(partKey(fileId),
                    k -> new ConcurrentSkipListMap<>()).put(part, bytes);
            if (total > 0) TOTALS.put(partKey(fileId), total);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    /** True only when parts [0, partCount) are all actually held
     *  for this account+file. FileUploadOperation's resume offset
     *  lives in SharedPreferences and survives process death; the
     *  parts themselves are RAM-only. Resuming past parts we no
     *  longer hold skipped them forever: every pending-video retry
     *  assembled a partial set, failed MEDIA_INVALID and went red,
     *  although the local file was intact (self-heal: caller
     *  restarts the part upload from 0 under the same file_id). */
    public static boolean hasContiguousParts(int account, long fileId,
            int partCount) {
        if (partCount <= 0) return true;
        ConcurrentSkipListMap<Integer, byte[]> parts =
                PARTS.get(account + ":" + fileId);
        if (parts == null || parts.size() < partCount) return false;
        for (int i = 0; i < partCount; i++) {
            byte[] part = parts.get(i);
            if (part == null || part.length == 0) return false;
        }
        return true;
    }

    public static byte[] assemble(TLGen_InputFile file) {
        if (file == null) return null;
        String key = partKey(file.id);
        ConcurrentSkipListMap<Integer, byte[]> parts = PARTS.get(key);
        if (parts == null || parts.isEmpty()) return null;
        // Expected part count: the InputFile the original finished
        // with is authoritative; the declared big-file total is
        // the fallback. Assembling whatever happened to be in the
        // map stored truncated/mixed-chunking videos whose size
        // changed on every retry.
        Integer declared = TOTALS.get(key);
        int expected = file.parts > 0 ? file.parts
                : declared != null && declared > 0 ? declared
                : parts.size();
        long totalBytes = 0;
        int chunk = -1;
        for (int i = 0; i < expected; i++) {
            byte[] part = parts.get(i);
            if (part == null || part.length == 0) {
                // Incomplete set (lost part / stale resume): drop
                // it so the original retry re-uploads cleanly
                // instead of re-assembling the same hole forever.
                FileLog.e("FlashFiles assemble missing part " + i
                        + "/" + expected + " held=" + parts.size());
                PARTS.remove(key);
                TOTALS.remove(key);
                return null;
            }
            // Chunk geometry: every part except the last (and the
            // optionally-short first part of a converting video)
            // must be the same size. Mixed sizes mean two attempts
            // with different chunk sizes interleaved under one
            // file_id; the concatenation is corrupt even when the
            // count matches, so heal by discarding and letting the
            // retry upload one consistent set.
            if (i > 0 && i < expected - 1) {
                if (chunk < 0) chunk = part.length;
                else if (part.length != chunk) {
                    FileLog.e("FlashFiles assemble mixed chunk sizes"
                            + " part=" + i + " len=" + part.length
                            + " chunk=" + chunk);
                    PARTS.remove(key);
                    TOTALS.remove(key);
                    return null;
                }
            }
            if (i == expected - 1 && chunk > 0
                    && part.length > chunk) {
                FileLog.e("FlashFiles assemble oversized last part"
                        + " len=" + part.length + " chunk=" + chunk);
                PARTS.remove(key);
                TOTALS.remove(key);
                return null;
            }
            totalBytes += part.length;
        }
        if (totalBytes <= 0 || totalBytes > Integer.MAX_VALUE - 8) {
            return null;
        }
        try {
            ByteArrayOutputStream out =
                    new ByteArrayOutputStream((int) totalBytes);
            for (int i = 0; i < expected; i++) {
                out.write(parts.get(i));
            }
            byte[] assembled = out.toByteArray();
            return assembled.length == totalBytes ? assembled : null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    public static void forget(TLGen_InputFile file) {
        if (file == null) return;
        PARTS.remove(partKey(file.id));
        TOTALS.remove(partKey(file.id));
    }

    public static String extension(String name, String mime) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                return name.substring(dot).toLowerCase();
            }
        }
        if (mime == null) return ".bin";
        if (mime.contains("jpeg") || mime.contains("jpg")) return ".jpg";
        if (mime.contains("png")) return ".png";
        if (mime.contains("webp")) return ".webp";
        if (mime.contains("gif")) return ".gif";
        if (mime.contains("mp4")) return ".mp4";
        if (mime.contains("webm")) return ".webm";
        if (mime.contains("ogg")) return ".ogg";
        if (mime.contains("mpeg") && mime.startsWith("audio")) return ".mp3";
        if (mime.contains("pdf")) return ".pdf";
        if (mime.contains("tgsticker")) return ".tgs";
        return ".bin";
    }

    public static String mime(String name, String fallback) {
        // Normalize the non-standard audio/mp3 some pickers/storage
        // rows carry, and never let a generic octet-stream hide a
        // song: the original isMusicDocument keys off the audio
        // attribute, which document() only adds for audio/*, so an
        // mp3 stored as octet-stream rendered as a plain file and
        // the player never started (2026-12-25).
        String fb = fallback == null ? ""
                : fallback.split(";")[0].trim().toLowerCase();
        if ("audio/mp3".equals(fb) || "audio/x-mpeg".equals(fb)) {
            return "audio/mpeg";
        }
        if (!fb.isEmpty() && !"application/octet-stream".equals(fb)
                && !"binary/octet-stream".equals(fb)) {
            return fb;
        }
        String ext = extension(name, null);
        switch (ext) {
            case ".jpg": case ".jpeg": return "image/jpeg";
            case ".png": return "image/png";
            case ".webp": return "image/webp";
            case ".gif": return "image/gif";
            case ".mp4": return "video/mp4";
            case ".webm": return "video/webm";
            case ".ogg": case ".opus": return "audio/ogg";
            case ".mp3": return "audio/mpeg";
            case ".m4a": return "audio/mp4";
            case ".aac": return "audio/aac";
            case ".flac": return "audio/flac";
            case ".wav": return "audio/wav";
            case ".pdf": return "application/pdf";
            case ".tgs": return "application/x-tgsticker";
            default: return fb.isEmpty()
                    ? "application/octet-stream" : fb;
        }
    }

    // ---- Storage upload: chunked, resumable, deduped ----
    //
    // The old path POSTed the whole assembled file in one request
    // and, on any transient failure, re-POSTed it from byte 0 after
    // backoff, forever. A video on a slow/flaky uplink therefore
    // looped (progress/size restarting), held a pool thread for the
    // whole transfer with no write timeout, buffered another full
    // copy inside HttpURLConnection, and finally red-failed on a
    // deterministic refusal. Large objects now use Supabase
    // Storage's resumable (TUS) endpoint: 6 MB chunks (the chunk
    // size Supabase requires), server-acknowledged offsets, HEAD
    // resync after any failure so a retry continues where the
    // server actually is instead of restarting, and the upload
    // session URL persisted so even process death resumes the same
    // object. Small objects keep the single POST (photos/voice
    // already work there; TUS would add two round trips).
    private static final int TUS_CHUNK_BYTES = 6 * 1024 * 1024;
    // Audio/document objects above ~1 MB also go resumable: the
    // single POST below has a 30 s read bound (FlashSupabaseClient
    // rawBytesOnce) and a lost ack re-sends the whole file from
    // byte 0 on every parked retry, so a voice/music send on a
    // slow uplink sat on the clock bubble long after the local
    // part progress finished. TUS HEAD-resyncs to the server
    // offset instead (a landed-but-unacked PATCH completes
    // without re-sending) and its per-chunk read bound is 90 s.
    // The 6 MB chunk size itself is unchanged (Supabase requires
    // it); a 1-6 MB object is one final PATCH chunk. Photos and
    // videos keep their existing paths (photos: single POST,
    // videos: TUS only above 6 MB as before).
    private static final int TUS_THRESHOLD_BYTES = 1024 * 1024;

    private static boolean useTusUpload(byte[] bytes, String contentType) {
        if (bytes.length > TUS_CHUNK_BYTES) return true;
        if (bytes.length <= TUS_THRESHOLD_BYTES) return false;
        String mime = contentType == null ? ""
                : contentType.toLowerCase(java.util.Locale.ROOT);
        return !mime.startsWith("image/") && !mime.startsWith("video/");
    }
    private static final long TUS_SESSION_TTL_MS = 24 * 60 * 60 * 1000L;

    /** One in-flight upload per bucket/path/size: a duplicate
     *  upload() for the same object (double sendMedia, album +
     *  retry overlap) joins the running upload instead of racing a
     *  second whole-file transfer to the same path. Paths are
     *  UUIDs, so same path+size is the same object. */
    private static final class UploadFlight {
        final java.util.List<Runnable> doneWaiters =
                new java.util.ArrayList<>();
        final java.util.List<Runnable> errorWaiters =
                new java.util.ArrayList<>();
    }
    private static final Map<String, UploadFlight> UPLOAD_FLIGHTS =
            new ConcurrentHashMap<>();
    /** Recently completed uploads (path -> size|sha256|time): a
     *  re-invoked upload() for an object already stored (send ack
     *  lost, caller retried the whole media step) completes
     *  without re-sending bytes. Same path + same content only. */
    private static final Map<String, String> UPLOAD_DONE =
            new ConcurrentHashMap<>();

    public static void upload(String bucket, String path, byte[] bytes, String mime,
                              Runnable done, Runnable error) {
        if (bytes == null) {
            if (error != null) error.run();
            return;
        }
        String flightKey = bucket + "/" + path + "|" + bytes.length;
        UploadFlight flight = new UploadFlight();
        UploadFlight existing = UPLOAD_FLIGHTS.putIfAbsent(flightKey, flight);
        if (existing != null) {
            synchronized (existing) {
                if (done != null) existing.doneWaiters.add(done);
                if (error != null) existing.errorWaiters.add(error);
            }
            return;
        }
        synchronized (flight) {
            if (done != null) flight.doneWaiters.add(done);
            if (error != null) flight.errorWaiters.add(error);
        }
        uploadAttempt(bucket, path, bytes, mime, flightKey, flight, 0);
    }

    private static void finishFlight(String flightKey, UploadFlight flight,
            boolean success) {
        UPLOAD_FLIGHTS.remove(flightKey, flight);
        java.util.List<Runnable> waiters;
        synchronized (flight) {
            waiters = new java.util.ArrayList<>(
                    success ? flight.doneWaiters : flight.errorWaiters);
            flight.doneWaiters.clear();
            flight.errorWaiters.clear();
        }
        for (Runnable waiter : waiters) {
            try {
                waiter.run();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    /** Deterministic storage refusals only. Everything else
     *  (408/409/425/429, 5xx, transport, 401 while the session
     *  refreshes) is parked and retried: the caller turns an error
     *  into MEDIA_INVALID and the original red-fails the bubble
     *  permanently (its unsent queue excludes SEND_ERROR), so a
     *  transient failure must never reach the error callback. */
    private static boolean isPermanentUploadError(int code) {
        return code == 400 || code == 403 || code == 404
                || code == 413 || code == 415 || code == 422;
    }

    private static void uploadAttempt(String bucket, String path,
            byte[] bytes, String mime, String flightKey,
            UploadFlight flight, int attempt) {
        executeUploadBound(() -> {
            String contentType = mime == null
                    ? "application/octet-stream" : mime;
            try {
                String doneKey = bucket + "/" + path;
                String fingerprint = bytes.length + "|"
                        + sha256Hex(bytes);
                String completed = UPLOAD_DONE.get(doneKey);
                if (completed != null
                        && completed.startsWith(fingerprint + "|")) {
                    // Bounded trust: the object could have been
                    // purged server-side since (message delete);
                    // after an hour re-upload instead of pointing
                    // a new message at a missing object.
                    long doneAt = 0;
                    try {
                        doneAt = Long.parseLong(completed.substring(
                                fingerprint.length() + 1));
                    } catch (Exception ignored) {}
                    if (System.currentTimeMillis() - doneAt
                            < 60 * 60 * 1000L) {
                        finishFlight(flightKey, flight, true);
                        return;
                    }
                    UPLOAD_DONE.remove(doneKey, completed);
                }
                if (useTusUpload(bytes, contentType)) {
                    tusUpload(bucket, path, bytes, contentType);
                } else {
                    FlashBridge.client().rawBytes("POST",
                            FlashServerConfig.STORAGE_URL + "/object/"
                                    + bucket + "/" + path,
                            bytes, contentType, true, null);
                }
                if (UPLOAD_DONE.size() > 512) UPLOAD_DONE.clear();
                UPLOAD_DONE.put(doneKey, fingerprint + "|"
                        + System.currentTimeMillis());
                clearTusSession(bucket, path, bytes.length);
                finishFlight(flightKey, flight, true);
            } catch (Exception e) {
                int code = e instanceof FlashSupabaseClient.HttpError
                        ? ((FlashSupabaseClient.HttpError) e).code : -1;
                boolean permanent = isPermanentUploadError(code);
                FileLog.e("FlashFiles upload attempt=" + attempt
                        + " bytes=" + bytes.length
                        + " http=" + code + " permanent=" + permanent);
                if (permanent) {
                    clearTusSession(bucket, path, bytes.length);
                    finishFlight(flightKey, flight, false);
                    return;
                }
                if (code == 401) {
                    // Session refresh runs in parallel; the parked
                    // retry re-reads the token, so an expired access
                    // token heals instead of erroring the send.
                    try {
                        FlashBridge.client().ensureFreshSession();
                    } catch (Exception ignored) {}
                }
                long delay = attempt <= 0 ? 800
                        : attempt == 1 ? 1600
                        : attempt == 2 ? 3200
                        : attempt == 3 ? 6400
                        : attempt == 4 ? 12800
                        : attempt == 5 ? 25600 : 30000;
                // Re-queue instead of sleeping on a pool thread, so
                // parked uploads never starve downloads/avatars.
                // The TUS session (persisted URL + server offset)
                // makes the next attempt resume, not restart.
                FlashGuard.delayed("upload-retry", delay,
                        () -> uploadAttempt(bucket, path, bytes, mime,
                                flightKey, flight, attempt + 1));
            }
        });
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                out.append(Character.forDigit((b >> 4) & 0xf, 16));
                out.append(Character.forDigit(b & 0xf, 16));
            }
            return out.toString();
        } catch (Exception e) {
            return "len" + bytes.length;
        }
    }

    // -- TUS session persistence (resume across process death) --

    private static android.content.SharedPreferences tusPrefs() {
        try {
            return org.telegram.messenger.ApplicationLoader
                    .applicationContext.getSharedPreferences(
                            "flash_tus_uploads",
                            android.content.Context.MODE_PRIVATE);
        } catch (Exception e) {
            return null;
        }
    }

    private static String tusKey(String bucket, String path, long size) {
        return sha256Hex((bucket + "/" + path + "|" + size)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String loadTusSession(String bucket, String path,
            long size) {
        try {
            android.content.SharedPreferences prefs = tusPrefs();
            if (prefs == null) return null;
            String value = prefs.getString(
                    tusKey(bucket, path, size), null);
            if (value == null) return null;
            int sep = value.lastIndexOf('|');
            if (sep <= 0) return null;
            long savedAt = Long.parseLong(value.substring(sep + 1));
            if (System.currentTimeMillis() - savedAt
                    > TUS_SESSION_TTL_MS) {
                clearTusSession(bucket, path, size);
                return null;
            }
            return value.substring(0, sep);
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveTusSession(String bucket, String path,
            long size, String uploadUrl) {
        try {
            android.content.SharedPreferences prefs = tusPrefs();
            if (prefs != null) {
                prefs.edit().putString(tusKey(bucket, path, size),
                        uploadUrl + "|" + System.currentTimeMillis())
                        .apply();
            }
        } catch (Exception ignored) {}
    }

    private static void clearTusSession(String bucket, String path,
            long size) {
        try {
            android.content.SharedPreferences prefs = tusPrefs();
            if (prefs != null) {
                prefs.edit().remove(tusKey(bucket, path, size)).apply();
            }
        } catch (Exception ignored) {}
    }

    // -- TUS protocol (Supabase Storage resumable uploads) --

    private static java.net.HttpURLConnection tusConnection(String url,
            String method) throws Exception {
        java.net.HttpURLConnection conn =
                (java.net.HttpURLConnection) new java.net.URL(url)
                        .openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10_000);
        // Per-chunk bound: one 6 MB chunk, not the whole file.
        conn.setReadTimeout(90_000);
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setRequestProperty("apikey",
                FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
        // Fresh token per request: a long upload outlives the
        // access token it started with.
        String token = FlashBridge.client().getAccessToken();
        conn.setRequestProperty("Authorization", "Bearer "
                + (token != null ? token
                        : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        conn.setRequestProperty("Tus-Resumable", "1.0.0");
        return conn;
    }

    private static String tusB64(String value) {
        return android.util.Base64.encodeToString(
                value.getBytes(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
    }

    private static void tusDrain(java.net.HttpURLConnection conn) {
        try {
            java.io.InputStream in = conn.getResponseCode() >= 400
                    ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                while (in.read(buf) > 0) { /* drain for keep-alive */ }
                in.close();
            }
        } catch (Exception ignored) {}
    }

    private static String tusCreate(String bucket, String path,
            byte[] bytes, String contentType) throws Exception {
        java.net.HttpURLConnection conn = tusConnection(
                FlashServerConfig.STORAGE_URL + "/upload/resumable",
                "POST");
        conn.setRequestProperty("x-upsert", "true");
        conn.setRequestProperty("Upload-Length",
                String.valueOf(bytes.length));
        conn.setRequestProperty("Upload-Metadata",
                "bucketName " + tusB64(bucket)
                        + ",objectName " + tusB64(path)
                        + ",contentType " + tusB64(contentType)
                        + ",cacheControl " + tusB64("3600"));
        // Explicit empty body: TUS creation is headers-only, and
        // some storage versions reject a POST with no
        // Content-Length at all.
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(0);
        try (java.io.OutputStream out = conn.getOutputStream()) {
            out.flush();
        }
        int code = conn.getResponseCode();
        String location = conn.getHeaderField("Location");
        tusDrain(conn);
        if ((code == 200 || code == 201) && location != null
                && !location.isEmpty()) {
            if (location.startsWith("/")) {
                // Relative Location: resolve against the storage
                // origin (scheme + host of the Supabase URL).
                java.net.URL base =
                        new java.net.URL(FlashServerConfig.SUPABASE_URL);
                location = base.getProtocol() + "://" + base.getHost()
                        + location;
            }
            saveTusSession(bucket, path, bytes.length, location);
            return location;
        }
        throw new FlashSupabaseClient.HttpError(code,
                "tus create failed");
    }

    /** Server-acknowledged offset, or -1 when the session is gone
     *  (expired/completed elsewhere) and must be recreated. */
    private static long tusHeadOffset(String uploadUrl) throws Exception {
        java.net.HttpURLConnection conn =
                tusConnection(uploadUrl, "HEAD");
        int code = conn.getResponseCode();
        String offset = conn.getHeaderField("Upload-Offset");
        tusDrain(conn);
        if (code == 404 || code == 410) return -1;
        if (code < 200 || code >= 300) {
            throw new FlashSupabaseClient.HttpError(code,
                    "tus head failed");
        }
        try {
            return offset == null ? 0 : Long.parseLong(offset.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static void tusUpload(String bucket, String path,
            byte[] bytes, String contentType) throws Exception {
        String uploadUrl = loadTusSession(bucket, path, bytes.length);
        long offset = 0;
        if (uploadUrl != null) {
            offset = tusHeadOffset(uploadUrl);
            if (offset < 0 || offset > bytes.length) {
                // Session expired or inconsistent: recreate against
                // the same path (x-upsert), never a new object.
                clearTusSession(bucket, path, bytes.length);
                uploadUrl = null;
                offset = 0;
            }
        }
        if (uploadUrl == null) {
            try {
                uploadUrl = tusCreate(bucket, path, bytes, contentType);
            } catch (FlashSupabaseClient.HttpError e) {
                // Resumable endpoint unavailable/refused in a way
                // the plain object POST may still satisfy (older
                // storage version, metadata rejection): fall back
                // once to the legacy single POST instead of
                // red-failing a send that used to work. 403/413
                // (RLS / size limit) are real refusals and surface.
                if (e.code == 400 || e.code == 404 || e.code == 405
                        || e.code == 501) {
                    FileLog.e("FlashFiles tus unavailable http="
                            + e.code + ", single-POST fallback");
                    FlashBridge.client().rawBytes("POST",
                            FlashServerConfig.STORAGE_URL + "/object/"
                                    + bucket + "/" + path,
                            bytes, contentType, true, null);
                    return;
                }
                throw e;
            }
            offset = 0;
        }
        while (offset < bytes.length) {
            int chunk = (int) Math.min(TUS_CHUNK_BYTES,
                    bytes.length - offset);
            java.net.HttpURLConnection conn =
                    tusConnection(uploadUrl, "PATCH");
            conn.setRequestProperty("Upload-Offset",
                    String.valueOf(offset));
            conn.setRequestProperty("Content-Type",
                    "application/offset+octet-stream");
            conn.setDoOutput(true);
            // Fixed-length streaming: no whole-chunk copy buffered
            // inside HttpURLConnection on a low-memory phone.
            conn.setFixedLengthStreamingMode(chunk);
            try (java.io.OutputStream out = conn.getOutputStream()) {
                int written = 0;
                while (written < chunk) {
                    int slice = Math.min(64 * 1024, chunk - written);
                    out.write(bytes, (int) offset + written, slice);
                    written += slice;
                }
                out.flush();
            }
            int code = conn.getResponseCode();
            String acked = conn.getHeaderField("Upload-Offset");
            tusDrain(conn);
            if (code == 404 || code == 410) {
                // Session died mid-upload: drop it; the parked
                // retry recreates and resumes from the server
                // offset of the new session (same path, x-upsert).
                clearTusSession(bucket, path, bytes.length);
                throw new FlashSupabaseClient.HttpError(409,
                        "tus session gone");
            }
            if (code == 409) {
                // Offset conflict: our view is stale; the parked
                // retry HEAD-resyncs to the server offset.
                throw new FlashSupabaseClient.HttpError(409,
                        "tus offset conflict");
            }
            if (code < 200 || code >= 300) {
                throw new FlashSupabaseClient.HttpError(code,
                        "tus patch failed");
            }
            long next = offset + chunk;
            try {
                if (acked != null) {
                    next = Long.parseLong(acked.trim());
                }
            } catch (Exception ignored) {}
            if (next <= offset) {
                // No progress acknowledged: resync via HEAD on the
                // parked retry rather than spinning on this chunk.
                throw new FlashSupabaseClient.HttpError(409,
                        "tus no progress");
            }
            // Monotonic: offset only ever moves to the server's
            // acknowledged position.
            offset = Math.min(next, bytes.length);
        }
        // Final ack: server offset == length (the loop only exits
        // then). The caller now sends send_message with its stable
        // client_msg_id, so a lost final ack dedups server-side
        // instead of duplicating the message.
    }

    /** Best-effort storage delete (own-folder objects only, per RLS). */
    public static void delete(String bucket, String path) {
        if (path == null || path.isEmpty()) return;
        executeBound(() -> {
            try {
                FlashBridge.client().rawBytes("DELETE",
                        FlashServerConfig.STORAGE_URL + "/object/" + bucket
                                + "/" + path,
                        null, null, true, null);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    public static String newPath(String prefix, String name, String mime) {
        return prefix + "/" + UUID.randomUUID() + extension(name, mime);
    }

    public static byte[] reference(String bucket, String path, String mime, long size,
                                   int width, int height, long durationMs, String name) {
        try {
            String value = "flash1|" + enc(bucket) + "|" + enc(path) + "|" + enc(mime)
                    + "|" + size + "|" + width + "|" + height + "|" + durationMs
                    + "|" + enc(name);
            return value.getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static String[] parseReference(byte[] reference) {
        if (reference == null || reference.length == 0) return null;
        try {
            String value = new String(reference, StandardCharsets.UTF_8);
            if (!value.startsWith("flash1|")) return null;
            String[] raw = value.split("\\|", -1);
            if (raw.length < 9) return null;
            String[] result = new String[8];
            result[0] = dec(raw[1]);
            result[1] = dec(raw[2]);
            result[2] = dec(raw[3]);
            result[3] = raw[4];
            result[4] = raw[5];
            result[5] = raw[6];
            result[6] = raw[7];
            result[7] = dec(raw[8]);
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private static String enc(String value) throws Exception {
        return URLEncoder.encode(value == null ? "" : value, "UTF-8");
    }

    private static String dec(String value) throws Exception {
        return URLDecoder.decode(value == null ? "" : value, "UTF-8");
    }

    public static long stableId(String value) {
        if (value == null) return 1;
        long hash = 1469598103934665603L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 1099511628211L;
        }
        hash &= (1L << 53) - 1;
        return hash == 0 ? 1 : hash;
    }

    public static JSONObject mediaJson(String bucket, String path, String mime,
                                       int width, int height, long durationMs,
                                       long size, String name, String kind) {
        try {
            return new JSONObject()
                    .put("bucket", bucket).put("path", path).put("mime", mime)
                    .put("width", width).put("height", height)
                    .put("duration_ms", durationMs).put("size_bytes", size)
                    .put("file_name", name == null ? "" : name)
                    .put("kind", kind == null ? "" : kind);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static TLRPC.TL_photo photo(JSONObject media) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path");
        String mime = media.optString("mime", "image/jpeg");
        long size = media.optLong("size_bytes", 0);
        int width = media.optInt("width", 0);
        int height = media.optInt("height", 0);
        // Uploaded photos stored width/height 0 (no document
        // attributes on TL_inputMediaUploadedPhoto). Clamping each
        // side to 1 made a 1x1 photo size: the original cell then
        // measured a huge square/tall-narrow bubble and album layout
        // used a bogus aspect ratio. Unknown dims are a square
        // placeholder until the real bitmap loads, never 1px.
        if (width <= 1 && height <= 1
                && ("media".equals(bucket)
                        || "stories".equals(bucket))) {
            int[] healed = healedDims(bucket, path);
            if (healed != null) {
                width = healed[0];
                height = healed[1];
            } else {
                scheduleHealDims(bucket, path);
            }
        }
        if (width <= 1 && height <= 1) {
            width = 720;
            height = 720;
        } else if (width <= 1) {
            width = height;
        } else if (height <= 1) {
            height = width;
        }
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = stableId(bucket + "/" + path);
        photo.access_hash = photo.id;
        photo.file_reference = reference(bucket, path, mime, size, width, height,
                media.optLong("duration_ms", 0), media.optString("file_name", ""));
        photo.date = (int) (System.currentTimeMillis() / 1000);
        photo.dc_id = 1;
        // Original photos carry s/m/x sizes; ours carried only "x".
        // The original profile Posts/Archived grid cell picks a
        // 50px thumb and a distinct 320px quality size (excluding
        // the thumb): with one size the quality size was null, the
        // cell asked ImageReceiver for a null main image with size
        // 0, and the tile stayed blank grey forever even though
        // the file itself downloads fine in chat/viewer
        // (2026-12-30 video). Emit s/m/x scaled like the original
        // server, all backed by the same stored file/location, so
        // every original surface gets the size set it expects.
        int[][] sizeSpecs = {{90, 's'}, {320, 'm'}, {800, 'x'}};
        int longest = Math.max(width, height);
        for (int[] spec : sizeSpecs) {
            TLRPC.TL_photoSize photoSize = new TLRPC.TL_photoSize();
            photoSize.type = String.valueOf((char) spec[1]);
            if (longest > spec[0]) {
                photoSize.w = Math.max(1,
                        (int) Math.round(width * (double) spec[0] / longest));
                photoSize.h = Math.max(1,
                        (int) Math.round(height * (double) spec[0] / longest));
            } else {
                photoSize.w = width;
                photoSize.h = height;
            }
            // Truthful size only: an invented 1-byte size for rows
            // without size_bytes made FileLoadOperation delete the
            // downloaded file on every load (size mismatch) and the
            // profile grid tile stayed blank. 0 = unknown, the
            // original loader finishes on the short final chunk.
            photoSize.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, size));
            photoSize.location = location(photo.file_reference, photo.id);
            photo.sizes.add(photoSize);
        }
        // Animated profile photo (original TL_photo.video_sizes):
        // without it the original profile/chat-list avatar has no
        // video to play and stays a static frame.
        String videoPath = media.optString("video_path", "");
        if (!videoPath.isEmpty()) {
            TLRPC.TL_videoSize videoSize = new TLRPC.TL_videoSize();
            videoSize.type = "u";
            videoSize.w = width;
            videoSize.h = height;
            videoSize.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, media.optLong("video_size_bytes", 0)));
            videoSize.video_start_ts =
                    media.optDouble("video_start_ts", 0);
            videoSize.location = location(reference(
                    media.optString("video_bucket", bucket), videoPath,
                    media.optString("video_mime", "video/mp4"),
                    media.optLong("video_size_bytes", 0),
                    width, height, 0, "avatar.mp4"),
                    stableId("avatar-video/" + videoPath));
            photo.video_sizes.add(videoSize);
            photo.flags |= 1 << 1; // video_sizes present
        }
        return photo;
    }

    /** Canonical sticker/GIF typing, one place for send, receive,
     *  history, realtime, search, dialog preview, forward, edit and
     *  secret resend. The stored kind alone was not truthful: pack
     *  stickers arrived as kind=custom_emoji/file/photo (mime
     *  x-tgsticker / webp / webm), searched GIFs as file/video, and
     *  the original MessageObject typing keys off mime + attributes,
     *  so those rows rendered and previewed as ordinary messages.
     *  Mime/path evidence wins over a mistyped stored kind; an
     *  explicit sticker/custom_emoji/gif kind wins over a generic
     *  mime. A plain webp photo stays a photo unless sticker
     *  evidence (kind, emoji, stickerset) is present. */
    public static String effectiveKind(JSONObject media, String fallback) {
        String kind = media == null ? null
                : media.optString("kind", "");
        if (kind == null || kind.isEmpty() || "null".equals(kind)) {
            kind = fallback;
        }
        if (kind == null) kind = "";
        String mime = media == null ? ""
                : media.optString("mime",
                        media.optString("mime_type", ""))
                        .split(";")[0].trim().toLowerCase();
        String path = media == null ? ""
                : media.optString("path", "").toLowerCase();
        if (mime.isEmpty()) {
            if (path.endsWith(".tgs")) mime = "application/x-tgsticker";
            else if (path.endsWith(".gif")) mime = "image/gif";
            else if (path.endsWith(".webp")) mime = "image/webp";
            else if (path.endsWith(".webm")) mime = "video/webm";
        }
        boolean stickerEvidence = "sticker".equals(kind)
                || "custom_emoji".equals(kind)
                || (media != null
                    && !media.optString("emoji", "").isEmpty()
                    && (media.optLong("stickerset_id", 0) != 0
                        || !media.optString(
                                "stickerset_short_name", "").isEmpty()));
        if ("application/x-tgsticker".equals(mime)
                || "application/x-tgsdice".equals(mime)) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("image/gif".equals(mime)) {
            return stickerEvidence && !"gif".equals(kind)
                    ? kind : "gif";
        }
        if ("video/webm".equals(mime) && stickerEvidence) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("image/webp".equals(mime) && stickerEvidence) {
            return "custom_emoji".equals(kind)
                    ? "custom_emoji" : "sticker";
        }
        if ("gif".equals(kind) || "sticker".equals(kind)
                || "custom_emoji".equals(kind)) {
            return kind;
        }
        return kind.isEmpty() ? "file" : kind;
    }

    public static boolean isStickerKind(String kind) {
        return "sticker".equals(kind) || "custom_emoji".equals(kind);
    }

    private static TLGen_InputStickerSet inputStickerSet(JSONObject media) {
        String shortName = media.optString("stickerset_short_name", "");
        if (!shortName.isEmpty()) {
            // Animated-sticker typing in original requires a
            // ShortName set when allowWithoutSet is false (secret
            // chats, some cells); an Empty set read as ordinary file.
            TLGen_InputStickerSet_inputStickerSetShortName set =
                    new TLGen_InputStickerSet_inputStickerSetShortName();
            set.short_name = shortName;
            return set;
        }
        long setId = media.optLong("stickerset_id", 0);
        if (setId != 0) {
            TLGen_InputStickerSet_inputStickerSetID set =
                    new TLGen_InputStickerSet_inputStickerSetID();
            set.id = setId;
            set.access_hash = setId;
            return set;
        }
        return new TLGen_InputStickerSet_inputStickerSetEmpty();
    }

    public static TLRPC.TL_document document(JSONObject media) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path");
        String name = media.optString("file_name", "");
        String mime = mime(name, media.optString("mime", ""));
        long size = media.optLong("size_bytes", 0);
        int width = media.optInt("width", 0);
        int height = media.optInt("height", 0);
        long durationMs = media.optLong("duration_ms", 0);
        String kind = effectiveKind(media, media.optString("kind", ""));
        if ("file".equals(kind) && mime.startsWith("audio/")) {
            // A song uploaded/saved as a generic file is still music
            // in the original cells, playlist and Music tab.
            kind = "audio";
        }
        if (isStickerKind(kind)) {
            if (width <= 0) width = 512;
            if (height <= 0) height = 512;
        }
        if ("gif".equals(kind)) {
            if (width <= 0) width = 320;
            if (height <= 0) height = 240;
        }
        if ("wallpaper".equals(kind)) {
            if (width <= 0) width = 720;
            if (height <= 0) height = 1280;
        }
        if ("video".equals(kind) || "video_note".equals(kind)
                || mime.startsWith("video/")) {
            // 0 dims made a 1x1 video attribute: cells reserved
            // a sliver/blank instead of a real preview area.
            if (width <= 0) width = 720;
            if (height <= 0) height = 720;
        }
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = stableId(bucket + "/" + path);
        document.access_hash = document.id;
        document.file_reference = reference(bucket, path, mime, size, width, height,
                durationMs, name);
        document.date = (int) (System.currentTimeMillis() / 1000);
        document.file_name = name == null ? "" : name;
        document.mime_type = mime == null ? "application/octet-stream" : mime;
        // 0 = unknown (see photo sizes): a fake 1-byte document
        // size poisoned the file cache the same way.
        document.size = Math.max(0, size);
        document.dc_id = 1;
        if (width > 0 && height > 0) {
            TLRPC.TL_documentAttributeImageSize imageSize =
                    new TLRPC.TL_documentAttributeImageSize();
            imageSize.w = width;
            imageSize.h = height;
            document.attributes.add(imageSize);
        }
        if (mime.startsWith("video/") || "video".equals(kind) || "video_note".equals(kind)) {
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.w = Math.max(1, width);
            video.h = Math.max(1, height);
            video.duration = durationMs / 1000.0;
            video.supports_streaming = true;
            video.round_message = "video_note".equals(kind);
            document.attributes.add(video);
        }
        if (mime.startsWith("audio/") || "voice".equals(kind) || "audio".equals(kind)) {
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.duration = (int) Math.max(1, durationMs / 1000);
            audio.voice = "voice".equals(kind);
            // Title/performer/waveform serialize only behind flag bits
            // 0/1/2; setting the fields alone dropped all three in the
            // local DB round-trip, so receivers got a flat waveform
            // bubble with no seek/progress shape (2026-12-22 voice).
            String title = media.optString("title", "");
            audio.title = title.isEmpty() ? name : title;
            if (audio.title != null && !audio.title.isEmpty()) {
                audio.flags |= 1;
            }
            String performer = media.optString("performer", "");
            if (!performer.isEmpty()) {
                audio.performer = performer;
                audio.flags |= 1 << 1;
            }
            String waveform = media.optString("waveform", "");
            if (!waveform.isEmpty()) {
                try {
                    audio.waveform = android.util.Base64.decode(
                            waveform, android.util.Base64.NO_WRAP);
                    if (audio.waveform.length > 0) audio.flags |= 1 << 2;
                } catch (Exception ignored) {}
            }
            document.attributes.add(audio);
        }
        // Stored thumbnail (video/video-note/photo cover uploaded with
        // the media): without document.thumbs the original round-video
        // and video cells had no preview frame until full download.
        String thumbPath = media.optString("thumb_path", "");
        if (!thumbPath.isEmpty()) {
            int thumbW = Math.max(1, media.optInt("thumb_width", 320));
            int thumbH = Math.max(1, media.optInt("thumb_height", 320));
            // s+m like the original server: a lone "m" thumb made
            // the profile grid cell's 50px thumb and 320px quality
            // thumb the same object, so it nulled the quality size
            // and video post tiles stayed blank (same 2026-12-30
            // defect as photo sizes above).
            int[][] thumbSpecs = {{90, 's'}, {320, 'm'}};
            int thumbLongest = Math.max(thumbW, thumbH);
            for (int[] spec : thumbSpecs) {
                TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
                thumb.type = String.valueOf((char) spec[1]);
                if (thumbLongest > spec[0]) {
                    thumb.w = Math.max(1, (int) Math.round(
                            thumbW * (double) spec[0] / thumbLongest));
                    thumb.h = Math.max(1, (int) Math.round(
                            thumbH * (double) spec[0] / thumbLongest));
                } else {
                    thumb.w = thumbW;
                    thumb.h = thumbH;
                }
                thumb.size = (int) Math.min(Integer.MAX_VALUE,
                        Math.max(0, media.optLong("thumb_size_bytes", 0)));
                thumb.location = location(reference(
                        media.optString("thumb_bucket", bucket), thumbPath,
                        media.optString("thumb_mime", "image/jpeg"),
                        media.optLong("thumb_size_bytes", 0),
                        thumbW, thumbH, 0, "thumb.jpg"),
                        stableId("thumb/" + thumbPath));
                document.thumbs.add(thumb);
            }
            document.flags |= 1; // thumbs present
        }
        if (document.thumbs.isEmpty()
                && ("application/x-tgsticker".equals(mime)
                    || "application/x-tgsdice".equals(mime))) {
            // Original isAnimatedStickerDocument requires a non-empty
            // thumbs list; pack items carry no thumb_path, so every
            // animated sticker typed as an ordinary document. The
            // thumb location is a distinct cache object pointing at
            // the same stored file; the RLottie cell loads the
            // document itself, the thumb is only its placeholder.
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, size));
            thumb.location = location(reference(bucket, path,
                    "image/webp", size, thumb.w, thumb.h, 0,
                    "sticker-thumb.webp"),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if (document.thumbs.isEmpty() && isStickerKind(kind)
                && mime.startsWith("image/")) {
            // Static custom emoji/sticker (PNG/WEBP/JPEG): original
            // AnimatedEmojiDrawable loads ONLY the thumb for static
            // documents (mediaLocation=null), so no thumb = blank in
            // pack sheet, Add/Remove emoji and the emoji picker.
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, size));
            thumb.location = location(reference(bucket, path, mime,
                    size, thumb.w, thumb.h, 0, name),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if (document.thumbs.isEmpty() && "wallpaper".equals(kind)
                && mime.startsWith("image/")) {
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, size));
            thumb.location = location(reference(bucket, path, mime, size,
                    thumb.w, thumb.h, 0, name),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if (document.thumbs.isEmpty()
                && ("gif".equals(kind) || "image/gif".equals(mime))) {
            // GIF cells load the thumb first; without one the
            // cell stayed blank until the full file arrived.
            TLRPC.TL_photoSize thumb = new TLRPC.TL_photoSize();
            thumb.type = "m";
            thumb.w = Math.max(1, width);
            thumb.h = Math.max(1, height);
            thumb.size = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0, size));
            thumb.location = location(reference(bucket, path, mime,
                    size, thumb.w, thumb.h, 0, name),
                    stableId("thumb/" + bucket + "/" + path));
            document.thumbs.add(thumb);
            document.flags |= 1;
        }
        if ("gif".equals(kind) || "image/gif".equals(mime)) {
            // Original GIF cells key off the animated attribute; without
            // it a GIF rendered/previewed as a plain document file.
            document.attributes.add(
                    new TLRPC.TL_documentAttributeAnimated());
        }
        if ("sticker".equals(kind)) {
            TLRPC.TL_documentAttributeSticker sticker =
                    new TLRPC.TL_documentAttributeSticker();
            sticker.alt = media.optString("emoji", "");
            sticker.mask = media.optBoolean("mask", false);
            // Real set (short name preferred): tap-to-open-pack,
            // add-pack and animated typing all key off it; the old
            // unconditional Empty set broke all three.
            sticker.stickerset = inputStickerSet(media);
            document.attributes.add(sticker);
        }
        if ("custom_emoji".equals(kind)) {
            TLRPC.TL_documentAttributeCustomEmoji emoji =
                    new TLRPC.TL_documentAttributeCustomEmoji();
            emoji.alt = media.optString("emoji", "");
            emoji.free = media.optBoolean("free", true);
            // profile-emoji: without text_color the original
            // Add-Icons (TYPE_SET_REPLY_ICON) picker filters the whole
            // pack out (MessageObject.isTextColorSet), and without a
            // stickerset the attribute serializes a null set.
            emoji.text_color = media.optBoolean("text_color", false);
            emoji.stickerset = inputStickerSet(media);
            document.attributes.add(emoji);
        }
        if (!name.isEmpty() && !isStickerKind(kind)) {
            // A filename attribute on a sticker made several
            // original surfaces (downloads, shared media, save)
            // treat it as a named file instead of a sticker.
            TLRPC.TL_documentAttributeFilename filename =
                    new TLRPC.TL_documentAttributeFilename();
            filename.file_name = name;
            document.attributes.add(filename);
        }
        return document;
    }

    public static TLRPC.MessageMedia messageMedia(JSONObject media, String kind) {
        if (media == null || media.optString("path", "").isEmpty()) return null;
        String mime = media.optString("mime", "")
                .split(";")[0].trim().toLowerCase();
        String effective = effectiveKind(media, kind);
        try { media.put("kind", effective); } catch (Exception ignored) {}
        // Parenthesised + effective-kind aware: the old precedence
        // sent every webp custom-emoji/sticker and gif-mime row
        // down the photo path or the plain-document path.
        if (!isStickerKind(effective) && !"gif".equals(effective)
                && ("photo".equals(effective)
                    || (mime.startsWith("image/")
                        && !"image/gif".equals(mime)))) {
            TLRPC.TL_messageMediaPhoto result = new TLRPC.TL_messageMediaPhoto();
            result.photo = photo(media);
            if (result.photo != null) result.flags |= 1; // photo present
            return result.photo == null ? null : result;
        }
        TLRPC.TL_messageMediaDocument result = new TLRPC.TL_messageMediaDocument();
        result.document = document(media);
        if (result.document != null) result.flags |= 1; // document present
        result.video = mime.startsWith("video/")
                && !isStickerKind(effective) && !"gif".equals(effective);
        result.round = "video_note".equals(effective);
        result.voice = "voice".equals(effective);
        return result.document == null ? null : result;
    }

    public static TLRPC.FileLocation location(byte[] reference, long id) {
        TLRPC.TL_fileLocation_layer97 location = new TLRPC.TL_fileLocation_layer97();
        location.dc_id = 1;
        location.volume_id = id;
        location.local_id = 1;
        location.secret = id;
        location.file_reference = reference;
        return location;
    }

    public static String avatarPath(String avatarUrl) {
        if (avatarUrl == null || avatarUrl.isEmpty() || "null".equals(avatarUrl)) return null;
        String value = avatarUrl;
        int marker = value.indexOf("/avatars/");
        if (marker >= 0) value = value.substring(marker + "/avatars/".length());
        int query = value.indexOf('?');
        if (query >= 0) value = value.substring(0, query);
        return value.isEmpty() ? null : value;
    }

    public static TLRPC.UserProfilePhoto userPhoto(String avatarUrl, String userUuid) {
        return userPhoto(avatarUrl, userUuid, false);
    }

    public static TLRPC.UserProfilePhoto userPhoto(String avatarUrl,
            String userUuid, boolean hasVideo) {
        String path = avatarPath(avatarUrl);
        if (path == null) return new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        // Original has_video flag: server only sends the video path
        // while the profile owner is Premium, so this flag alone
        // decides animation for every viewer (free included).
        photo.has_video = hasVideo;
        if (hasVideo) photo.flags |= 1;
        photo.photo_id = stableId("avatars/" + path);
        byte[] ref = reference("avatars", path, "image/jpeg", 0, 640, 640, 0, "avatar.jpg");
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    /** Bot profile photo sent to BotFather as a photo message (v42). */
    public static TLRPC.UserProfilePhoto userPhotoMedia(JSONObject media) {
        String bucket = media.optString("bucket", "media");
        String path = media.optString("path", "");
        if (path.isEmpty()) return new TLRPC.TL_userProfilePhotoEmpty();
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        photo.photo_id = stableId(bucket + "/" + path);
        byte[] ref = reference(bucket, path,
                media.optString("mime", "image/jpeg"),
                media.optLong("size_bytes", 0),
                Math.max(1, media.optInt("width", 640)),
                Math.max(1, media.optInt("height", 640)), 0,
                media.optString("file_name", "avatar.jpg"));
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    /** TL_photo for UserFull.profile_photo rebuilt from a cached
     *  TL_user photo (its file_reference already carries bucket/
     *  path). Null when the cached photo is empty/foreign. */
    public static TLRPC.TL_photo photoFromUserPhoto(
            TLRPC.UserProfilePhoto userPhoto) {
        if (!(userPhoto instanceof TLRPC.TL_userProfilePhoto)) return null;
        TLRPC.TL_userProfilePhoto p = (TLRPC.TL_userProfilePhoto) userPhoto;
        byte[] ref = p.photo_big != null ? p.photo_big.file_reference
                : p.photo_small != null ? p.photo_small.file_reference
                : null;
        String[] parsed = parseReference(ref);
        if (parsed == null) return null;
        return photo(mediaJson(parsed[0], parsed[1], parsed[2],
                640, 640, 0, 0, "avatar.jpg", "photo"));
    }

    public static TLRPC.ChatPhoto chatPhoto(String avatarUrl, String chatUuid) {
        String path = avatarPath(avatarUrl);
        if (path == null) return new TLRPC.TL_chatPhotoEmpty();
        TLRPC.TL_chatPhoto photo = new TLRPC.TL_chatPhoto();
        photo.photo_id = stableId("avatars/" + path);
        byte[] ref = reference("avatars", path, "image/jpeg", 0, 640, 640, 0, "avatar.jpg");
        photo.photo_small = location(ref, photo.photo_id);
        photo.photo_big = location(ref, photo.photo_id);
        photo.dc_id = 1;
        return photo;
    }

    public static TLRPC.TL_photo avatarPhoto(String avatarUrl) {
        String path = avatarPath(avatarUrl);
        if (path == null) return null;
        return photo(mediaJson("avatars", path, "image/jpeg", 640, 640, 0, 0,
                "avatar.jpg", "photo"));
    }

    private static void download(TLMethod_upload_getFile req, RequestDelegate cb) {
        String[] ref = req.location == null ? null : parseReference(req.location.file_reference);
        if (ref != null) {
            // A document-thumb request (thumb_size set) against a
            // non-image main file used to return the mp4/ogg bytes as
            // the "thumbnail", corrupting the preview; answer the
            // original expired-reference error so the cell falls back
            // to generating/loading the real media instead. Stored
            // thumbs carry their own image reference and pass.
            String thumbSize = req.location.thumb_size;
            if (req.location instanceof TLGen_InputFileLocation_inputDocumentFileLocation
                    && thumbSize != null && !thumbSize.isEmpty()
                    && ref[2] != null && !ref[2].startsWith("image/")) {
                FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                return;
            }
            long totalSize = 0;
            try {
                totalSize = Long.parseLong(ref[3]);
            } catch (Exception ignored) {}
            downloadRange(ref[0], ref[1], req.offset, req.limit,
                    totalSize, cb);
            return;
        }
        if (req.location instanceof TLGen_InputFileLocation_inputEncryptedFileLocation) {
            // Secret-chat media: bytes in the private secret-media
            // bucket are the original client's encrypted file (key
            // inside the E2E message); resolve id -> path server-side
            // (participant-only RPC + storage RLS), then range-read.
            TLGen_InputFileLocation_inputEncryptedFileLocation encLocation =
                    (TLGen_InputFileLocation_inputEncryptedFileLocation) req.location;
            FlashSecret.resolveFilePath(encLocation.id,
                    encLocation.access_hash, path -> {
                if (path == null) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                } else {
                    downloadRange("secret-media", path,
                            req.offset, req.limit, 0, cb);
                }
            });
            return;
        }
        if (req.location instanceof TLGen_InputFileLocation_inputDocumentFileLocation
                && (req.location.file_reference == null
                    || req.location.file_reference.length == 0)) {
            // Secret-chat external document (sticker): id-only
            // reference, resolve catalog bucket/path, then range-read.
            TLGen_InputFileLocation_inputDocumentFileLocation docLocation =
                    (TLGen_InputFileLocation_inputDocumentFileLocation) req.location;
            FlashSecret.resolveDocumentPath(docLocation.id,
                    (bucket, path) -> {
                if (bucket == null || path == null) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                } else {
                    downloadRange(bucket, path, req.offset, req.limit,
                            0, cb);
                }
            });
            return;
        }
        if (req.location instanceof TLGen_InputFileLocation_inputPeerPhotoFileLocation) {
            TLGen_InputFileLocation_inputPeerPhotoFileLocation peerLocation =
                    (TLGen_InputFileLocation_inputPeerPhotoFileLocation) req.location;
            FlashBridge.resolvePeerAvatar(peerLocation.peer,
                    (bucket, path) -> {
                        if (bucket == null || path == null) {
                            FlashBridge.err(cb, 404,
                                    "FILE_REFERENCE_EXPIRED");
                        } else {
                            downloadRange(bucket, path,
                                    req.offset, req.limit, 0, cb);
                        }
                    });
            return;
        }
        FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
    }

    // Small public objects (gift .tgs/PNG thumbs, sticker/emoji
    // artwork) are asked for several times at once -- grid model,
    // backdrop pattern, detail sheet, worn status -- and each ask
    // used to be its own authenticated range download on the
    // 4-thread pool, so a 21-gift grid painted blank backdrops for
    // many seconds (2026-12-22). Coalesce identical in-flight
    // ranges and keep a small in-memory copy; FileLoader's on-disk
    // cache remains the durable layer across restarts.
    private static final Map<String, byte[]> SMALL_PUBLIC_CACHE =
            new ConcurrentHashMap<>();
    // Identical in-flight ranges coalesce for every bucket, not
    // only small public artwork: a seek re-ask plus the player's
    // own prefetch of the same private chunk used to run two
    // authenticated downloads of the same bytes. The key carries
    // the account, so bytes fetched under one account's token are
    // never handed to another account; nothing private is cached
    // past the in-flight window (SMALL_PUBLIC_CACHE stays public
    // artwork only).
    private static final Map<String, java.util.List<RequestDelegate>>
            RANGE_INFLIGHT = new ConcurrentHashMap<>();

    private static boolean isPublicBucket(String bucket) {
        return "avatars".equals(bucket) || "content".equals(bucket);
    }

    private static void answerDownload(RequestDelegate cb, byte[] bytes) {
        TLGen_upload_File_file result = new TLGen_upload_File_file();
        result.type = TLGen_storage_FileType.filePartial;
        result.mtime = (int) (System.currentTimeMillis() / 1000);
        // upload.file has no dc_id in 13.5.0.
        try {
            NativeByteBuffer buffer = new NativeByteBuffer(bytes.length);
            buffer.writeBytes(bytes);
            buffer.buffer.position(0);
            result.bytes = buffer;
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return;
        }
        FlashBridge.ok(cb, result);
    }

    /** The requested window of a body known to start at byte 0
     *  (a 200 full-file answer, a bundled asset). Always slices
     *  from the requested offset: returning a short body as-is
     *  wrote the file start at a seek offset whenever the whole
     *  file happened to fit inside the limit. */
    private static byte[] sliceRange(byte[] bytes, long offset, int limit) {
        if (bytes == null) return new byte[0];
        int lim = Math.max(1, limit);
        int from = (int) Math.min(Math.max(0, offset), bytes.length);
        int to = (int) Math.min(bytes.length, (long) from + lim);
        return java.util.Arrays.copyOfRange(bytes, from,
                Math.max(from, to));
    }

    /** Validate one range answer and return exactly the requested
     *  chunk, or throw so the caller's retry refetches. rawBytes
     *  returns no status, so a honoured 206 and a 200 full-file
     *  answer are told apart by length against the reference's
     *  total size when it is known:
     *  - length == min(limit, total-offset): honoured range.
     *  - longer, and long enough to contain the window: a body
     *    starting at byte 0; slice the window out of it. Longer
     *    but too short to contain the window is a truncated 200
     *    and must never be written at the seek offset.
     *  - shorter than expected mid-file: truncated/shifted, throw.
     *  - shorter on the final chunk: truncated, or the stored
     *    total overstates the real EOF; throw while retries
     *    remain, accept as EOF on the last attempt so a wrong
     *    size_bytes can never make a file undownloadable.
     *  With no known total the old length-only rule applies
     *  (over-limit bodies sliced from the offset); closing that
     *  residual hole needs the status/Content-Range surfaced
     *  from FlashSupabaseClient.rawBytes. */
    private static byte[] normalizeRange(byte[] bytes, long offset,
            int limit, long totalSize, boolean lastAttempt)
            throws java.io.IOException {
        int lim = Math.max(1, limit);
        if (bytes == null || bytes.length == 0) {
            throw new java.io.IOException("empty range body");
        }
        if (totalSize <= 0 || offset < 0) {
            return bytes.length > lim
                    ? sliceRange(bytes, offset, lim) : bytes;
        }
        if (offset >= totalSize) {
            // Data past the stored total: the total is wrong, the
            // bytes are real. Accept a range-sized answer as-is;
            // slice a full-file answer from the offset.
            return bytes.length > lim
                    ? sliceRange(bytes, offset, lim) : bytes;
        }
        long expected = Math.min(lim, totalSize - offset);
        if (bytes.length == expected) return bytes;
        if (bytes.length > expected) {
            if (bytes.length >= offset + expected) {
                return sliceRange(bytes, offset, (int) expected);
            }
            throw new java.io.IOException("range body " + bytes.length
                    + " neither honoured " + expected
                    + " nor full window at " + offset);
        }
        boolean finalChunk = offset + lim >= totalSize;
        if (finalChunk && lastAttempt) return bytes;
        throw new java.io.IOException("short range body "
                + bytes.length + " < " + expected
                + " at " + offset + "/" + totalSize);
    }

    private static boolean rangeMagicOk(String path, byte[] b) {
        if (path == null || b.length < 3) return b.length > 0;
        String name = path.toLowerCase();
        if (name.endsWith(".png")) {
            return (b[0] & 0xff) == 0x89 && b[1] == 'P';
        }
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return ((b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8)
                    || ((b[0] & 0xff) == 0x89 && b[1] == 'P')
                    || (b[0] == 'R' && b[1] == 'I' && b[2] == 'F');
        }
        if (name.endsWith(".webp")) {
            return b[0] == 'R' && b[1] == 'I' && b[2] == 'F';
        }
        if (name.endsWith(".tgs")) {
            return b[0] == '{'
                    || ((b[0] & 0xff) == 0x1f && (b[1] & 0xff) == 0x8b);
        }
        return true;
    }

    /** Deterministic range refusals: retrying the same offset
     *  cannot heal them, so they surface at once instead of after
     *  the full retry ladder. Everything else (408/429/5xx,
     *  transport, truncated/shifted bodies) is retried in place. */
    private static boolean isPermanentRangeError(Exception e) {
        if (!(e instanceof FlashSupabaseClient.HttpError)) return false;
        int code = ((FlashSupabaseClient.HttpError) e).code;
        return code == 400 || code == 403 || code == 404 || code == 416;
    }

    /** One range fetch (premium-parallel or single), validated to
     *  exactly the requested chunk by normalizeRange. Throws on
     *  any transient failure so downloadRange can retry the same
     *  idempotent range instead of failing the FileLoadOperation. */
    private static byte[] fetchRangeOnce(String url, String path,
            boolean publicBucket, boolean external, long offset,
            int limit, long totalSize, boolean lastAttempt)
            throws Exception {
        long end = offset + Math.max(1, limit) - 1;
        if (!external && limit >= 262144
                && FlashBridge.viewerIsPremium()) {
            // Premium double: two parallel sub-range connections
            // for the same chunk. Free keeps the single full-speed
            // range below; nothing is throttled for anyone.
            long mid = offset + limit / 2;
            final byte[][] halves = new byte[2][];
            final Exception[] failure = new Exception[1];
            final int dlAccount = FlashBridge.currentAccount();
            Thread second = new Thread(() ->
                    FlashSupabaseClient.withAccount(dlAccount, () -> {
                try {
                    halves[1] = FlashBridge.client().rawBytes(
                            "GET", url, null, null,
                            !publicBucket,
                            "bytes=" + mid + "-" + end);
                } catch (Exception e) {
                    failure[0] = e;
                }
            }), "flash-premium-download");
            second.start();
            halves[0] = FlashBridge.client().rawBytes(
                    "GET", url, null, null, !publicBucket,
                    "bytes=" + offset + "-" + (mid - 1));
            second.join();
            if (failure[0] != null) throw failure[0];
            if (halves[0] == null || halves[1] == null) {
                throw new java.io.IOException(
                        "premium parallel download incomplete");
            }
            // Each half may be a 200 full-file answer when the CDN
            // ignores Range; normalize it to its own sub-range
            // before joining, or the joined chunk contains the
            // song start in the middle and the position jumps to
            // random segments. A truncated half throws here and
            // the whole chunk is refetched by the retry ladder.
            halves[0] = normalizeRange(halves[0], offset,
                    (int) (mid - offset), totalSize, lastAttempt);
            halves[1] = normalizeRange(halves[1], mid,
                    (int) (end - mid + 1), totalSize, lastAttempt);
            byte[] bytes = new byte[halves[0].length + halves[1].length];
            System.arraycopy(halves[0], 0, bytes, 0, halves[0].length);
            System.arraycopy(halves[1], 0, bytes,
                    halves[0].length, halves[1].length);
            return bytes;
        }
        byte[] bytes = FlashBridge.client().rawBytes("GET", url,
                null, null, !external && !publicBucket,
                external ? null : "bytes=" + offset + "-" + end);
        if (bytes == null || bytes.length == 0) {
            // An empty 200 body written as a finished cache file
            // paints blank forever; treat it as a failure.
            throw new java.io.IOException("empty range body");
        }
        if (offset == 0 && !rangeMagicOk(path, bytes)) {
            // Error JSON / truncated head under an image name:
            // retry, never hand it to FileLoader as finished.
            throw new java.io.IOException(
                    "bad range magic for " + path);
        }
        return normalizeRange(bytes, offset, limit, totalSize,
                lastAttempt);
    }

    private static void downloadRange(String bucket, String path, long offset, int limit,
                                      long totalSize, RequestDelegate cb) {
        if ("flashassets".equals(bucket)) {
            // Artwork bundled in the APK (seeded crafted gifts): serve
            // the asset bytes through the same original download path.
            executeBound(() -> {
                try (java.io.InputStream in =
                        org.telegram.messenger.ApplicationLoader
                                .applicationContext.getAssets().open(path)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    answerDownload(cb, sliceRange(out.toByteArray(),
                            offset, limit));
                } catch (Exception e) {
                    FlashBridge.err(cb, 404, "FILE_REFERENCE_EXPIRED");
                }
            });
            return;
        }
        boolean publicBucket = isPublicBucket(bucket);
        boolean external = "external".equals(bucket);
        String cacheKey = publicBucket && offset == 0
                ? bucket + "/" + path + "|" + limit : null;
        if (cacheKey != null) {
            byte[] cached = SMALL_PUBLIC_CACHE.get(cacheKey);
            if (cached != null) {
                answerDownload(cb, cached);
                return;
            }
        }
        // Coalesce identical in-flight ranges for every bucket
        // (account-scoped key; external URLs are not coalesced).
        String inflightKey = external ? null
                : FlashBridge.currentAccount() + "|" + bucket + "/"
                        + path + "|" + offset + "|" + limit;
        final java.util.List<RequestDelegate> waiters = inflightKey == null
                ? null : java.util.Collections.synchronizedList(
                        new java.util.ArrayList<>());
        if (inflightKey != null) {
            java.util.List<RequestDelegate> raced =
                    RANGE_INFLIGHT.putIfAbsent(inflightKey, waiters);
            if (raced != null) {
                synchronized (raced) {
                    // Re-check under lock: the leader may have just
                    // finished and cleared the in-flight entry.
                    if (RANGE_INFLIGHT.get(inflightKey) == raced) {
                        raced.add(cb);
                        return;
                    }
                }
                if (cacheKey != null) {
                    byte[] done = SMALL_PUBLIC_CACHE.get(cacheKey);
                    if (done != null) {
                        answerDownload(cb, done);
                        return;
                    }
                }
                // Leader finished (private bytes are not cached, or
                // it errored); fall through as a fresh download.
                RANGE_INFLIGHT.put(inflightKey, waiters);
            }
        }
        executeBound(() -> {
            try {
                // Public buckets go through the public endpoint (CDN
                // cache, no auth-token refresh contention); private
                // buckets keep the authenticated endpoint + RLS.
                String url = external ? path
                        : FlashServerConfig.STORAGE_URL
                        + (publicBucket ? "/object/public/"
                                        : "/object/authenticated/")
                        + bucket + "/" + path;
                // Private ranges (streaming seek, music/document
                // download) retry far longer than artwork: one
                // failed chunk used to be a terminal FLASH_ERROR,
                // the FileLoadOperation died, and the player fell
                // back to the last buffered position. The range
                // read is idempotent, so refetch the same chunk
                // with a rising, jittered backoff before giving
                // up. Public/external keep their previous counts.
                int attempts = (publicBucket || external)
                        ? (limit <= 262144 ? 3 : 1) : 7;
                // Strict length validation only where the stored
                // size is the sender's exact byte count (private
                // media). Public artwork/avatar references may
                // carry placeholder sizes; slicing a real file
                // down to a wrong stored size would corrupt it,
                // so those keep the length-only rule.
                long strictTotal = (publicBucket || external)
                        ? 0 : totalSize;
                byte[] bytes = null;
                Exception last = null;
                for (int attempt = 0; attempt < attempts; attempt++) {
                    try {
                        bytes = fetchRangeOnce(url, path, publicBucket,
                                external, offset, limit, strictTotal,
                                attempt + 1 >= attempts);
                        last = null;
                        break;
                    } catch (Exception e) {
                        last = e;
                        if (attempt + 1 >= attempts
                                || isPermanentRangeError(e)) {
                            break;
                        }
                        long delay = Math.min(4000L, 300L << attempt)
                                + (long) (Math.random() * 300);
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                if (last != null) throw last;
                if (cacheKey != null && bytes.length <= 262144) {
                    if (SMALL_PUBLIC_CACHE.size() > 512) {
                        SMALL_PUBLIC_CACHE.clear();
                    }
                    SMALL_PUBLIC_CACHE.put(cacheKey, bytes);
                }
                answerDownload(cb, bytes);
                if (waiters != null) {
                    // Remove before copying: a joiner arriving after
                    // the copy but before the removal would be
                    // added to a list nobody answers again.
                    RANGE_INFLIGHT.remove(inflightKey, waiters);
                    java.util.List<RequestDelegate> copy;
                    synchronized (waiters) {
                        copy = new java.util.ArrayList<>(waiters);
                        waiters.clear();
                    }
                    for (RequestDelegate waiter : copy) {
                        answerDownload(waiter, bytes);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
                // The reference is valid (bucket/path parsed); this
                // is a transient storage failure. Reporting
                // FILE_REFERENCE_EXPIRED sent FileLoadOperation
                // into FileRefController, which cannot refresh a
                // gift/sticker parent, so the tile failed terminally
                // blank. A plain error lets the next bind/prefetch
                // retry the same valid reference.
                FlashBridge.err(cb, 500, "FLASH_ERROR");
                if (waiters != null) {
                    RANGE_INFLIGHT.remove(inflightKey, waiters);
                    java.util.List<RequestDelegate> copy;
                    synchronized (waiters) {
                        copy = new java.util.ArrayList<>(waiters);
                        waiters.clear();
                    }
                    for (RequestDelegate waiter : copy) {
                        FlashBridge.err(waiter, 500, "FLASH_ERROR");
                    }
                }
            }
        });
    }
}
