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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight, low-RAM club & competition crest loader powered by {@link DohHttpClient} so logos
 * load reliably even behind ISP DNS blocks. Falls back to crisp stadium monogram badges when an
 * image is unavailable or still loading.
 */
public final class TeamLogoLoader {

    private static final int MAX_CACHE_BYTES = 4 * 1024 * 1024; // 4 MB TV-safe LRU cache
    static final long FAILED_URL_COOLDOWN_MS = 120_000L;
    static final int MAX_FAILED_CACHE_ENTRIES = 256;
    static final int MAX_DECODED_DIMENSION_PX = 512;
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
    private final ExecutorService pool;
    private final LruCache<String, Bitmap> memoryCache;
    private final ConcurrentHashMap<String, Long> failedCooldownUntilMs = new ConcurrentHashMap<>();
    private final Map<String, List<java.lang.ref.WeakReference<ImageView>>> pendingTargets =
            new ConcurrentHashMap<>();

    public TeamLogoLoader(DohHttpClient httpClient) {
        this.httpClient = httpClient;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                3,
                3,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "TeamLogoLoader");
                    t.setDaemon(true);
                    return t;
                });
        executor.allowCoreThreadTimeOut(true);
        this.pool = executor;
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

        long now = System.currentTimeMillis();
        if (safeUrl.isEmpty() || isInFailedCooldown(safeUrl, now)) {
            target.setImageBitmap(getOrCreateMonogram(teamName, targetSizePx));
            return;
        }

        Bitmap cached = memoryCache.get(safeUrl);
        if (cached != null && !cached.isRecycled()) {
            target.setImageBitmap(cached);
            return;
        }

        target.setImageBitmap(getOrCreateMonogram(teamName, targetSizePx));

        if (pool.isShutdown()) {
            return;
        }
        boolean shouldFetch = false;
        synchronized (pendingTargets) {
            List<java.lang.ref.WeakReference<ImageView>> waiters = pendingTargets.get(safeUrl);
            if (waiters == null) {
                waiters = new ArrayList<>(2);
                pendingTargets.put(safeUrl, waiters);
                shouldFetch = true;
            }
            boolean alreadyWaiting = false;
            for (int i = waiters.size() - 1; i >= 0; i--) {
                ImageView existing = waiters.get(i).get();
                if (existing == null) {
                    waiters.remove(i);
                } else if (existing == target) {
                    alreadyWaiting = true;
                }
            }
            if (!alreadyWaiting) {
                waiters.add(new java.lang.ref.WeakReference<>(target));
            }
        }
        if (!shouldFetch) {
            return;
        }

        try {
            pool.execute(() -> {
                if (!hasMatchingWaiter(safeUrl)) {
                    return;
                }

                Bitmap decoded = null;
                try {
                    DohHttpClient.FetchResult res = httpClient.getFastExternal(
                            safeUrl, "", "", DohHttpClient.MAX_IMAGE_BYTES);
                    if (res.isSuccessful() && res.body.length > 0) {
                        decoded = decodeSampledBitmap(res.body, targetSizePx, targetSizePx);
                    }
                } catch (Throwable ignored) {
                }

                List<java.lang.ref.WeakReference<ImageView>> waiters;
                synchronized (pendingTargets) {
                    waiters = pendingTargets.remove(safeUrl);
                }
                if (decoded == null) {
                    recordFailedUrl(safeUrl, System.currentTimeMillis());
                    return;
                }
                failedCooldownUntilMs.remove(safeUrl);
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
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            synchronized (pendingTargets) {
                pendingTargets.remove(safeUrl);
            }
        }
    }

    private boolean hasMatchingWaiter(String safeUrl) {
        synchronized (pendingTargets) {
            List<java.lang.ref.WeakReference<ImageView>> waiters = pendingTargets.get(safeUrl);
            if (waiters == null) {
                return false;
            }
            boolean hasMatch = false;
            for (int i = waiters.size() - 1; i >= 0; i--) {
                ImageView iv = waiters.get(i).get();
                if (iv == null || !safeUrl.equals(iv.getTag())) {
                    waiters.remove(i);
                } else {
                    hasMatch = true;
                }
            }
            if (!hasMatch) {
                pendingTargets.remove(safeUrl);
            }
            return hasMatch;
        }
    }

    boolean isInFailedCooldown(String url, long nowMs) {
        Long until = failedCooldownUntilMs.get(url);
        if (until == null) {
            return false;
        }
        if (nowMs >= until) {
            failedCooldownUntilMs.remove(url, until);
            return false;
        }
        return true;
    }

    void recordFailedUrl(String url, long nowMs) {
        if (url == null || url.isEmpty()) {
            return;
        }
        if (failedCooldownUntilMs.size() >= MAX_FAILED_CACHE_ENTRIES) {
            pruneFailedCache(nowMs);
        }
        failedCooldownUntilMs.put(url, nowMs + FAILED_URL_COOLDOWN_MS);
    }

    private void pruneFailedCache(long nowMs) {
        Iterator<Map.Entry<String, Long>> it = failedCooldownUntilMs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (e.getValue() == null || nowMs >= e.getValue()) {
                it.remove();
            }
        }
        if (failedCooldownUntilMs.size() >= MAX_FAILED_CACHE_ENTRIES) {
            List<Map.Entry<String, Long>> entries = new ArrayList<>(failedCooldownUntilMs.entrySet());
            entries.sort(Comparator.comparingLong(e -> e.getValue() != null ? e.getValue() : 0L));
            int toDrop = entries.size() / 2;
            for (int i = 0; i < toDrop; i++) {
                failedCooldownUntilMs.remove(entries.get(i).getKey());
            }
        }
    }

    int getFailedCacheSize() {
        return failedCooldownUntilMs.size();
    }

    public void clearFailedCache() {
        failedCooldownUntilMs.clear();
    }

    public void trimMemory() {
        memoryCache.trimToSize(MAX_CACHE_BYTES / 4);
    }

    public void shutdown() {
        mainHandler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        synchronized (pendingTargets) {
            pendingTargets.clear();
        }
        memoryCache.evictAll();
    }

    private Bitmap getOrCreateMonogram(String teamName, int sizePx) {
        int dim = Math.max(36, Math.min(160, sizePx));
        String mono = MatchFilterAndSorter.extractMonogram(teamName);
        int hash = (teamName != null ? teamName : "BD").hashCode() & 0x7FFFFFFF;
        int colorIdx = hash % MONOGRAM_COLORS.length;
        String key = "mono:" + mono + ":" + colorIdx + ":" + dim;
        Bitmap cached = memoryCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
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

    static int calculateInSampleSize(BitmapFactory.Options options, int reqW, int reqH) {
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
        while ((height / inSampleSize) > MAX_DECODED_DIMENSION_PX
                || (width / inSampleSize) > MAX_DECODED_DIMENSION_PX) {
            inSampleSize *= 2;
        }
        return inSampleSize;
    }
}
