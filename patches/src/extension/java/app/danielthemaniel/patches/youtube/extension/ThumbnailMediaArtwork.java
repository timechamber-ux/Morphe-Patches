package app.danielthemaniel.patches.youtube.extension;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final int MAX_SIDE = 512;

    // ---- panel colour (Realme / Android 11 media panel) ---------------------------------
    // SystemUI builds the panel colour from the artwork with Palette and then forces the
    // lightness to 0.25 and keeps 80% of the saturation. The artwork is put on a square canvas
    // whose bars have a chosen colour; that colour becomes the panel colour. The bars are drawn
    // semi-transparent in nearly the panel colour, so they blend into the panel.
    /** 0 = off (artwork untouched), 1 = only thumbnails that look dull, 2 = every video. */
    private static final int TINT_MODE = 2;
    /** true = hue comes from the thumbnail's colours (if it has some), else from the video id. */
    private static final boolean HUE_FROM_THUMBNAIL = true;
    /** 0..1. Panel saturation ends up as 0.8 x this. Higher = more vivid. */
    private static final float BAR_SATURATION = 0.65f;
    /** 0..1. How solid the bars are. Lower = bars blend into the panel better. */
    private static final float BAR_ALPHA = 0.15f;
    /** Mode 1 only: thumbnails with at least this share of saturated pixels keep Android's colour. */
    private static final float COLORFUL_ENOUGH = 0.25f;
    /** Thumbnail may cover at most this share of the square, so the bars always win the vote. */
    private static final float MAX_THUMB_AREA = 0.5625f;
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
    /** id -> bar colour chosen for it (0 = leave artwork alone). Same colour for both quality steps. */
    private static final Map<String, Integer> TINT = new ConcurrentHashMap<>();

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
                return forPanel(prepare(b), id);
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
    // Panel colour
    // =====================================================================================
    private static Bitmap forPanel(Bitmap src, String id) {
        try {
            if (TINT_MODE == 0 || CROP_TO_SQUARE) return src;
            Integer decided = TINT.get(id);
            if (decided == null) {
                decided = decideBarColor(src, id);
                TINT.put(id, decided);
            }
            if (decided == 0) return src;

            final int sw = src.getWidth(), sh = src.getHeight();
            final int side = Math.max(sw, sh);
            float scale = (float) side / Math.max(sw, sh); // fit inside the square
            float dw = sw * scale, dh = sh * scale;
            float share = (dw * dh) / ((float) side * side);
            if (share > MAX_THUMB_AREA) {
                float k = (float) Math.sqrt(MAX_THUMB_AREA / share);
                dw *= k;
                dh *= k;
            }
            Bitmap out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            canvas.drawColor(decided);
            float left = (side - dw) / 2f, top = (side - dh) / 2f;
            canvas.drawBitmap(src, null,
                    new android.graphics.RectF(left, top, left + dw, top + dh),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "forPanel failed", t);
            return src;
        }
    }

    /** 0 = thumbnail is colourful enough; otherwise the ARGB colour for the bars. */
    private static int decideBarColor(Bitmap src, String id) {
        final int w = 64;
        final int h = Math.max(1, Math.round(w * (float) src.getHeight() / src.getWidth()));
        Bitmap small = Bitmap.createScaledBitmap(src, w, h, true);
        int[] px = new int[w * h];
        small.getPixels(px, 0, w, 0, 0, w, h);

        float[] hsv = new float[3];
        float[] hueWeight = new float[36];
        int colorful = 0;
        for (int p : px) {
            Color.colorToHSV(p, hsv);
            if (hsv[1] >= 0.35f && hsv[2] >= 0.25f) {
                colorful++;
                hueWeight[((int) (hsv[0] / 10f)) % 36] += hsv[1] * hsv[2];
            }
        }
        float share = colorful / (float) px.length;
        if (TINT_MODE == 1 && share >= COLORFUL_ENOUGH) return 0; // let Android pick

        float hue;
        if (HUE_FROM_THUMBNAIL && share >= 0.04f) {
            int best = 0;
            for (int i = 1; i < 36; i++) if (hueWeight[i] > hueWeight[best]) best = i;
            hue = best * 10f + 5f;
        } else {
            // stable per video: spread over the whole hue circle
            int hsh = (id.hashCode() & 0x7fffffff) % 997;
            hue = (float) (((hsh * 0.61803398875) % 1.0) * 360.0);
        }
        // Lightness 0.25 is what SystemUI uses for the panel, so bars are drawn at that lightness.
        int rgb = hslToColor(hue, BAR_SATURATION, 0.25f);
        int a = Math.round(Math.max(0f, Math.min(1f, BAR_ALPHA)) * 255f);
        return (a << 24) | (rgb & 0x00ffffff);
    }

    private static int hslToColor(float h, float s, float l) {
        h = ((h % 360f) + 360f) % 360f;
        float c = (1f - Math.abs(2f * l - 1f)) * s;
        float hp = h / 60f;
        float x = c * (1f - Math.abs(hp % 2f - 1f));
        float r = 0, g = 0, b = 0;
        switch ((int) hp % 6) {
            case 0: r = c; g = x; break;
            case 1: r = x; g = c; break;
            case 2: g = c; b = x; break;
            case 3: g = x; b = c; break;
            case 4: r = x; b = c; break;
            default: r = c; b = x; break;
        }
        float m = l - c / 2f;
        return Color.rgb(Math.round((r + m) * 255f), Math.round((g + m) * 255f), Math.round((b + m) * 255f));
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
