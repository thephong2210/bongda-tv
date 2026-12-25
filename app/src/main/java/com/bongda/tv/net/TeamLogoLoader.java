package com.bongda.tv.net;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight, low-RAM club & competition crest loader powered by {@link DohHttpClient} so logos
 * load reliably even behind ISP DNS blocks. Falls back to crisp stadium monogram badges when an
 * image is unavailable or still loading.
 */
public final class TeamLogoLoader {

    private static final int MAX_CACHE_BYTES = 4 * 1024 * 1024; // 4 MB TV-safe LRU cache
    private static final int[] MONOGRAM_COLORS = {
            0xFF1D4ED8, // Royal Blue
            0xFF0F766E, // Pitch Teal
            0xFFB91C1C, // Crimson
            0xFF6D28D9, // Indigo Violet
            0xFFB45309, // Amber Gold
            0xFF15803D, // Emerald
            0xFF0369A1, // Sky Deep
            0xFFBE123C  // Rose
    };

    private final DohHttpClient httpClient;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> memoryCache;
    private final Set<String> failedUrls = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final java.util.Map<String, java.util.List<java.lang.ref.WeakReference<ImageView>>> pendingTargets =
            new ConcurrentHashMap<>();

    public TeamLogoLoader(DohHttpClient httpClient) {
        this.httpClient = httpClient;
        this.memoryCache = new LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount();
            }
        };
    }

    public void loadCrest(ImageView target, String url, String teamName, int targetSizePx) {
        if (target == null) return;
        String safeUrl = HttpStreamPolicy.isSafeImageUrl(url) ? url.trim() : "";
        String tagKey = safeUrl.isEmpty() ? ("mono:" + teamName) : safeUrl;
        target.setTag(tagKey);

        if (safeUrl.isEmpty() || failedUrls.contains(safeUrl)) {
            target.setImageBitmap(getOrCreateMonogram(teamName, targetSizePx));
            return;
        }

        Bitmap cached = memoryCache.get(safeUrl);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }

        target.setImageBitmap(getOrCreateMonogram(teamName, targetSizePx));

        boolean shouldFetch = false;
        synchronized (pendingTargets) {
            java.util.List<java.lang.ref.WeakReference<ImageView>> waiters = pendingTargets.get(safeUrl);
            if (waiters == null) {
                waiters = new java.util.ArrayList<>(2);
                pendingTargets.put(safeUrl, waiters);
                shouldFetch = true;
            }
            waiters.add(new java.lang.ref.WeakReference<>(target));
        }
        if (!shouldFetch) {
            return;
        }

        pool.execute(() -> {
            Bitmap decoded = null;
            try {
                DohHttpClient.FetchResult res = httpClient.getFast(
                        safeUrl, "", "", DohHttpClient.MAX_IMAGE_BYTES);
                if (res.isSuccessful() && res.body.length > 0) {
                    decoded = decodeSampledBitmap(res.body, targetSizePx, targetSizePx);
                }
            } catch (Throwable ignored) {
            }

            java.util.List<java.lang.ref.WeakReference<ImageView>> waiters;
            synchronized (pendingTargets) {
                waiters = pendingTargets.remove(safeUrl);
            }
            if (decoded == null) {
                failedUrls.add(safeUrl);
                return;
            }
            final Bitmap finalBmp = decoded;
            memoryCache.put(safeUrl, finalBmp);
            if (waiters == null || waiters.isEmpty()) {
                return;
            }
            mainHandler.post(() -> {
                for (java.lang.ref.WeakReference<ImageView> ref : waiters) {
                    ImageView iv = ref.get();
                    if (iv != null && safeUrl.equals(iv.getTag())) {
                        iv.setImageBitmap(finalBmp);
                    }
                }
            });
        });
    }

    public void shutdown() {
        pool.shutdownNow();
        synchronized (pendingTargets) {
            pendingTargets.clear();
        }
        memoryCache.evictAll();
    }

    private Bitmap getOrCreateMonogram(String teamName, int sizePx) {
        int dim = Math.max(36, Math.min(160, sizePx));
        String mono = MatchFilterAndSorter.extractMonogram(teamName);
        String key = "mono:" + mono + ":" + dim;
        Bitmap cached = memoryCache.get(key);
        if (cached != null) {
            return cached;
        }
        int colorIdx = Math.abs((teamName != null ? teamName : "BD").hashCode()) % MONOGRAM_COLORS.length;
        Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(MONOGRAM_COLORS[colorIdx]);
        canvas.drawCircle(dim / 2f, dim / 2f, dim / 2f, bg);

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Math.max(1.5f, dim * 0.04f));
        ring.setColor(0x66FFFFFF);
        canvas.drawCircle(dim / 2f, dim / 2f, (dim / 2f) - ring.getStrokeWidth(), ring);

        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setColor(0xFFF8FAFC);
        txt.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        txt.setTextSize(dim * 0.36f);
        txt.setTextAlign(Paint.Align.CENTER);
        Rect bounds = new Rect();
        txt.getTextBounds(mono, 0, mono.length(), bounds);
        canvas.drawText(mono, dim / 2f, dim / 2f - bounds.exactCenterY(), txt);

        memoryCache.put(key, bmp);
        return bmp;
    }

    private static Bitmap decodeSampledBitmap(byte[] bytes, int reqW, int reqH) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            return null;
        }
        opts.inSampleSize = calculateInSampleSize(opts, Math.max(48, reqW), Math.max(48, reqH));
        opts.inJustDecodeBounds = false;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
    }

    private static int calculateInSampleSize(BitmapFactory.Options options, int reqW, int reqH) {
        int height = options.outHeight;
        int width = options.outWidth;
        int inSampleSize = 1;
        if (height > reqH || width > reqW) {
            int halfH = height / 2;
            int halfW = width / 2;
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2;
            }
        }
        return inSampleSize;
    }
}
