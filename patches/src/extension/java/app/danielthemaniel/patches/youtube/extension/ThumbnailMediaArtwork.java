package app.danielthemaniel.patches.youtube.extension;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;

import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Puts the real YouTube thumbnail of the playing video into the MediaSession metadata
 * (METADATA_KEY_ART + METADATA_KEY_ALBUM_ART), which is what the media notification reads.
 *
 * Flow:
 *  1. The patch hooks the single MediaSession.setMetadata(...) call site and routes the
 *     metadata through {@link #onMetadata}, whose return value is what actually gets set.
 *  2. Cache hit  -> thumbnail is attached synchronously (instant, no second publish).
 *  3. Cache miss -> a tiny 16:9 thumbnail (mqdefault, ~10 KB) is fetched first and published
 *     as soon as it arrives, then optionally upgraded to maxresdefault / hq720.
 *  4. The video id can lag behind the metadata. If the title changed but the id did not,
 *     the id is treated as stale and we wait (max ~3 s) for it to change.
 */
@SuppressWarnings("unused")
public final class ThumbnailMediaArtwork {

    // ---- easy knobs -------------------------------------------------------------------
    /** After the fast low-res thumbnail, fetch a sharper one and swap it in. */
    private static final boolean UPGRADE_QUALITY = true;
    /** true = centre-crop to a square (if your ROM stretches/crops 16:9 badly). */
    private static final boolean CROP_TO_SQUARE = false;
    /** Longest side of the bitmap handed to the system. */
    private static final int MAX_SIDE = 640;
    // -----------------------------------------------------------------------------------

    private static final String TAG = "ThumbnailArtwork";

    /** Morphe's current-video-id holder. Tried by reflection so nothing breaks if it moves. */
    private static final String[] VIDEO_INFO_CLASSES = {
            "app.morphe.extension.youtube.patches.VideoInformation",
            "app.morphe.extension.youtube.shared.VideoInformation",
            "app.morphe.extension.shared.VideoInformation",
    };

    private static final Pattern ID_ONLY = Pattern.compile("^[A-Za-z0-9_-]{11}$");
    private static final Pattern ID_IN_URL = Pattern.compile(
            "(?:/vi(?:_webp)?/|[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "thumb-art");
        t.setDaemon(true);
        return t;
    });

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    /** Ids for which the high quality step has finished (or definitively failed). */
    private static final Set<String> HIGH_DONE = Collections.synchronizedSet(new HashSet<>());
    private static final Set<String> IN_FLIGHT = Collections.synchronizedSet(new HashSet<>());

    private static volatile WeakReference<MediaSession> sessionRef = new WeakReference<>(null);
    private static volatile MediaMetadata baseMetadata;
    private static volatile String lastId;
    private static volatile String lastTitle;
    private static volatile int seq;

    private static Method videoIdMethod;
    private static boolean videoIdLookupFailed;
    private static boolean warnedNoId;

    private ThumbnailMediaArtwork() {
    }

    // =====================================================================================
    // Entry point injected before MediaSession.setMetadata(). Return value replaces the arg.
    // =====================================================================================
    public static MediaMetadata onMetadata(MediaSession session, MediaMetadata metadata) {
        try {
            if (session == null || metadata == null) return metadata;

            sessionRef = new WeakReference<>(session);
            baseMetadata = metadata;

            final String title = titleOf(metadata);
            final String id = resolveVideoId(metadata);
            final boolean titleChanged = !equal(title, lastTitle);
            final boolean idLooksStale = titleChanged && id != null && id.equals(lastId);
            lastTitle = title;

            final int mine = ++seq;

            if (id == null || idLooksStale) {
                waitForNewId(mine, idLooksStale ? id : null);
                return metadata; // YouTube's own metadata for now, no old thumbnail
            }

            lastId = id;
            Bitmap cached = CACHE.get(id);
            if (cached != null) {
                if (UPGRADE_QUALITY && !HIGH_DONE.contains(id)) fetch(id, true);
                return decorate(metadata, cached);
            }
            fetch(id, false);
            return metadata;
        } catch (Throwable t) {
            Log.w(TAG, "onMetadata failed", t);
            return metadata;
        }
    }

    // =====================================================================================
    // Video id
    // =====================================================================================
    private static String resolveVideoId(MediaMetadata md) {
        // 1) an explicit YouTube image / watch url in the metadata is authoritative
        String[] keys = {
                "android.media.metadata.ART_URI", "android.media.metadata.ALBUM_ART_URI",
                "android.media.metadata.DISPLAY_ICON_URI", "android.media.metadata.MEDIA_URI",
                "android.media.metadata.MEDIA_ID"};
        for (String k : keys) {
            String v = md.getString(k);
            if (v == null) continue;
            Matcher m = ID_IN_URL.matcher(v);
            if (m.find()) return m.group(1);
        }
        // 2) Morphe's VideoInformation
        String id = currentVideoId();
        if (id != null) return id;
        // 3) bare 11-char media id
        String mediaId = md.getString("android.media.metadata.MEDIA_ID");
        if (mediaId != null && ID_ONLY.matcher(mediaId).matches()) return mediaId;

        if (!warnedNoId) {
            warnedNoId = true;
            Log.w(TAG, "No video id available. Enable a Morphe patch that includes "
                    + "'Video information' (e.g. Reload video / Save to Watch later).");
        }
        return null;
    }

    private static String currentVideoId() {
        try {
            if (videoIdMethod == null && !videoIdLookupFailed) {
                for (String name : VIDEO_INFO_CLASSES) {
                    try {
                        Class<?> c = Class.forName(name, true, ThumbnailMediaArtwork.class.getClassLoader());
                        videoIdMethod = c.getMethod("getVideoId");
                        break;
                    } catch (Throwable ignored) {
                    }
                }
                if (videoIdMethod == null) videoIdLookupFailed = true;
            }
            if (videoIdMethod == null) return null;
            Object r = videoIdMethod.invoke(null);
            if (r instanceof String && ID_ONLY.matcher((String) r).matches()) return (String) r;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Polls until the id changes away from {@code staleId} (or appears), then applies it. */
    private static void waitForNewId(final int mine, final String staleId) {
        IO.execute(() -> {
            final long end = SystemClock.elapsedRealtime() + 3000;
            String found = null;
            while (SystemClock.elapsedRealtime() < end && mine == seq) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) {
                    return;
                }
                String c = currentVideoId();
                if (c != null && !c.equals(staleId)) {
                    found = c;
                    break;
                }
            }
            if (mine != seq) return;
            if (found == null) found = staleId != null ? staleId : currentVideoId(); // title was just edited
            if (found == null) return;
            final String id = found;
            MAIN.post(() -> {
                if (mine != seq) return;
                lastId = id;
                if (CACHE.get(id) == null) fetch(id, false);
                else {
                    if (UPGRADE_QUALITY && !HIGH_DONE.contains(id)) fetch(id, true);
                    publish(id);
                }
            });
        });
    }

    // =====================================================================================
    // Download + publish
    // =====================================================================================
    private static void fetch(final String id, final boolean upgradeOnly) {
        final String key = id + (upgradeOnly ? "#hi" : "");
        if (!IN_FLIGHT.add(key)) return;
        IO.execute(() -> {
            try {
                if (!upgradeOnly) {
                    Bitmap low = download(id, "mqdefault", 200);
                    if (low == null) low = download(id, "hqdefault", 200);
                    if (low != null) {
                        CACHE.put(id, low);
                        publish(id);
                    }
                }
                if (UPGRADE_QUALITY && CACHE.get(id) != null && !HIGH_DONE.contains(id)) {
                    Bitmap hi = download(id, "maxresdefault", 600);
                    if (hi == null) hi = download(id, "hq720", 600);
                    HIGH_DONE.add(id);
                    if (hi != null) {
                        CACHE.put(id, hi);
                        publish(id);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "fetch failed for " + id, t);
            } finally {
                IN_FLIGHT.remove(key);
            }
        });
    }

    private static void publish(final String id) {
        MAIN.post(() -> {
            try {
                if (!id.equals(lastId)) return; // user already moved on
                MediaSession s = sessionRef.get();
                MediaMetadata base = baseMetadata;
                Bitmap bmp = CACHE.get(id);
                if (s == null || base == null || bmp == null) return;
                s.setMetadata(decorate(base, bmp));
            } catch (Throwable t) {
                Log.w(TAG, "publish failed", t);
            }
        });
    }

    private static Bitmap download(String id, String variant, int minWidth) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://i.ytimg.com/vi/" + id + "/" + variant + ".jpg").openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                Bitmap b = BitmapFactory.decodeStream(in);
                if (b == null || b.getWidth() < minWidth) return null; // placeholder image
                return prepare(b);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static Bitmap prepare(Bitmap src) {
        Bitmap b = src;
        if (CROP_TO_SQUARE && b.getWidth() != b.getHeight()) {
            int side = Math.min(b.getWidth(), b.getHeight());
            Bitmap sq = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side);
            if (sq != b) b = sq;
        }
        int longest = Math.max(b.getWidth(), b.getHeight());
        if (longest > MAX_SIDE) {
            float f = (float) MAX_SIDE / longest;
            b = Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * f), Math.round(b.getHeight() * f), true);
        }
        return b;
    }

    // =====================================================================================
    private static MediaMetadata decorate(MediaMetadata base, Bitmap bmp) {
        return new MediaMetadata.Builder(base)
                .putBitmap(MediaMetadata.METADATA_KEY_ART, bmp)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
                .build();
    }

    private static String titleOf(MediaMetadata md) {
        String t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        return t != null ? t : md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
