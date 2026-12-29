package com.bongda.tv.player;

import android.content.Context;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

/**
 * {@link MediaCodecVideoRenderer} subclass routing frame release timestamps through
 * {@link AdaptiveFramePacer} and observing hardware VSYNC presentation times.
 */
@OptIn(markerClass = UnstableApi.class)
public final class SmoothVideoRenderer extends MediaCodecVideoRenderer {

    private static final String TAG = "BongDaFramePacer";
    private static final int LOG_INTERVAL_FRAMES = 250;

    private final AdaptiveFramePacer pacer;
    private Handler playbackCallbackHandler;
    private float currentSpeed = 1.0f;
    private int renderedFrameCounter = 0;
    private volatile String activeDecoderName = "";

    public String getActiveDecoderName() {
        return activeDecoderName;
    }

    public SmoothVideoRenderer(
            Context context,
            MediaCodecAdapter.Factory codecAdapterFactory,
            MediaCodecSelector mediaCodecSelector,
            long allowedJoiningTimeMs,
            boolean enableDecoderFallback,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify,
            AdaptiveFramePacer pacer) {
        super(
                context,
                codecAdapterFactory,
                mediaCodecSelector,
                allowedJoiningTimeMs,
                enableDecoderFallback,
                eventHandler,
                eventListener,
                maxDroppedFramesToNotify);
        this.pacer = pacer;
    }

    @Override
    protected void onCodecInitialized(
            String name,
            MediaCodecAdapter.Configuration configuration,
            long initializedTimestampMs,
            long initializationDurationMs) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs);
        activeDecoderName = name != null ? name : "";
        MediaCodecAdapter codec = getCodec();
        if (codec != null) {
            if (playbackCallbackHandler == null) {
                Looper looper = Looper.myLooper();
                playbackCallbackHandler = looper != null
                        ? new Handler(looper)
                        : new Handler(Looper.getMainLooper());
            }
            codec.setOnFrameRenderedListener(
                    (c, presentationTimeUs, nanoTime) ->
                            pacer.onFrameRendered(presentationTimeUs, nanoTime),
                    playbackCallbackHandler);
        }
    }

    @Override
    protected void onOutputFormatChanged(@NonNull Format format, @Nullable MediaFormat mediaFormat) {
        super.onOutputFormatChanged(format, mediaFormat);
        float fps = sanitizeFrameRate(format.frameRate);
        if (fps <= 0f && mediaFormat != null && mediaFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            fps = readFrameRateCompat(mediaFormat);
        }
        if (fps > 0f) {
            pacer.onFormatFrameRate(fps);
        }
    }

    static float sanitizeFrameRate(float fps) {
        return (fps > 0f && Float.isFinite(fps)) ? fps : -1f;
    }

    private static float readFrameRateCompat(MediaFormat mediaFormat) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                int type = mediaFormat.getValueTypeForKey(MediaFormat.KEY_FRAME_RATE);
                if (type == MediaFormat.TYPE_FLOAT) {
                    return sanitizeFrameRate(mediaFormat.getFloat(MediaFormat.KEY_FRAME_RATE));
                }
                if (type == MediaFormat.TYPE_INTEGER) {
                    return sanitizeFrameRate(mediaFormat.getInteger(MediaFormat.KEY_FRAME_RATE));
                }
                return -1f;
            } catch (Throwable ignored) {
                return -1f;
            }
        }
        try {
            return sanitizeFrameRate(mediaFormat.getInteger(MediaFormat.KEY_FRAME_RATE));
        } catch (Throwable ignored) {
            try {
                return sanitizeFrameRate(mediaFormat.getFloat(MediaFormat.KEY_FRAME_RATE));
            } catch (Throwable ignored2) {
                return -1f;
            }
        }
    }

    @Override
    protected void onPositionReset(long positionUs, boolean joining) throws ExoPlaybackException {
        super.onPositionReset(positionUs, joining);
        pacer.reset();
        renderedFrameCounter = 0;
    }

    @Override
    public void setPlaybackSpeed(float currentPlaybackSpeed, float targetPlaybackSpeed)
            throws ExoPlaybackException {
        super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed);
        if (currentPlaybackSpeed > 0.1f && currentPlaybackSpeed < 8.0f) {
            this.currentSpeed = currentPlaybackSpeed;
        }
    }

    @Override
    protected void renderOutputBufferV21(
            MediaCodecAdapter codec,
            int index,
            long presentationTimeUs,
            long releaseTimeNs) {
        long pacedReleaseTimeNs = pacer.adjustReleaseTimeNs(
                presentationTimeUs,
                releaseTimeNs,
                currentSpeed,
                System.nanoTime());
        renderedFrameCounter++;
        if ((renderedFrameCounter == 30 || (renderedFrameCounter % LOG_INTERVAL_FRAMES) == 0)
                && Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "frames=" + renderedFrameCounter
                    + " hwPeriodMs=" + (pacer.getMeasuredHwPeriodNs() / 1_000_000.0)
                    + " mismatch=" + pacer.isMismatchDetected()
                    + " phaseMs=" + (pacer.getPhaseOffsetNs() / 1_000_000.0)
                    + " margins=" + pacer.getValidMarginSamples());
        }
        super.renderOutputBufferV21(codec, index, presentationTimeUs, pacedReleaseTimeNs);
    }
}
