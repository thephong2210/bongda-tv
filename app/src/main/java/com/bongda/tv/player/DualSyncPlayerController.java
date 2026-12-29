package com.bongda.tv.player;

import android.app.ActivityManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

import com.bongda.tv.R;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.HttpStreamPolicy;
import com.bongda.tv.proxy.LiveSyncHlsProxyServer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Orchestrates dual independent {@link ExoPlayer} instances for low-RAM Android TV:
 * <ul>
 *   <li><b>Video Master</b>: Smooth hardware surface playback via {@link SmoothVideoRenderer},
 *   {@link AdaptiveFramePacer}, {@code Surface.setFrameRate()}, and non-focus stadium ambience.</li>
 *   <li><b>Commentary Slave</b>: Disabled video track ({@code C.TRACK_TYPE_VIDEO}), audio-only
 *   repackaged sliding window via {@link LiveSyncHlsProxyServer}, and live +/-60s D-pad sync.</li>
 * </ul>
 */
@OptIn(markerClass = UnstableApi.class)
public final class DualSyncPlayerController {

    public interface Callbacks {
        void onVideoFirstFrame(int width, int height, float fps);

        void onVideoSizeChanged(int width, int height);

        default void onVideoSizeChanged(int width, int height, float pixelWidthHeightRatio) {
            onVideoSizeChanged(width, height);
        }

        default void onQualityFallbackTo1080p() {}

        void onCommentaryReady();

        void onSyncStateChanged(long offsetMs, long holdRemainingMs, boolean pausedByUser);

        void onPlayerError(boolean isVideo, String message);

        default void onBufferingChanged(boolean isBuffering) {}

        default void onPlaybackEnded() {}
    }

    public static final class PlaybackStats {
        public final int width;
        public final int height;
        public final float fps;
        public final float pixelRatio;
        public final String colorRange;
        public final String decoderName;
        public final String deviceCapSummary;
        public final String videoMime;
        public final int bitrateKbps;
        public final String audioMime;
        public final int audioBitrateKbps;
        public final long videoBufferAheadMs;
        public final long audioBufferAheadMs;
        public final long liveEdgeLagMs;
        public final long commentaryOffsetMs;
        public final int droppedFrames;
        public final int rebufferCount;
        public final float displayHz;
        public final double hwPeriodMs;
        public final boolean vsyncMismatch;
        public final double phaseOffsetMs;
        public final LiveSyncHlsProxyServer.SessionStats videoProxy;
        public final LiveSyncHlsProxyServer.SessionStats audioProxy;
        public final boolean audioProxyIsDemuxed;

        public PlaybackStats(
                int width,
                int height,
                float fps,
                float pixelRatio,
                String colorRange,
                String decoderName,
                String deviceCapSummary,
                String videoMime,
                int bitrateKbps,
                String audioMime,
                int audioBitrateKbps,
                long videoBufferAheadMs,
                long audioBufferAheadMs,
                long liveEdgeLagMs,
                long commentaryOffsetMs,
                int droppedFrames,
                int rebufferCount,
                float displayHz,
                double hwPeriodMs,
                boolean vsyncMismatch,
                double phaseOffsetMs,
                LiveSyncHlsProxyServer.SessionStats videoProxy,
                LiveSyncHlsProxyServer.SessionStats audioProxy) {
            this(
                    width, height, fps, pixelRatio, colorRange, decoderName, deviceCapSummary,
                    videoMime, bitrateKbps, audioMime, audioBitrateKbps,
                    videoBufferAheadMs, audioBufferAheadMs, liveEdgeLagMs, commentaryOffsetMs,
                    droppedFrames, rebufferCount, displayHz, hwPeriodMs, vsyncMismatch, phaseOffsetMs,
                    videoProxy, audioProxy, false);
        }

        public PlaybackStats(
                int width,
                int height,
                float fps,
                float pixelRatio,
                String colorRange,
                String decoderName,
                String deviceCapSummary,
                String videoMime,
                int bitrateKbps,
                String audioMime,
                int audioBitrateKbps,
                long videoBufferAheadMs,
                long audioBufferAheadMs,
                long liveEdgeLagMs,
                long commentaryOffsetMs,
                int droppedFrames,
                int rebufferCount,
                float displayHz,
                double hwPeriodMs,
                boolean vsyncMismatch,
                double phaseOffsetMs,
                LiveSyncHlsProxyServer.SessionStats videoProxy,
                LiveSyncHlsProxyServer.SessionStats audioProxy,
                boolean audioProxyIsDemuxed) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.pixelRatio = pixelRatio > 0f ? pixelRatio : 1.0f;
            this.colorRange = colorRange != null ? colorRange : VideoQualityPolicy.RANGE_SDR;
            this.decoderName = decoderName != null ? decoderName : "";
            this.deviceCapSummary = deviceCapSummary != null ? deviceCapSummary : "";
            this.videoMime = videoMime != null ? videoMime : "";
            this.bitrateKbps = bitrateKbps;
            this.audioMime = audioMime != null ? audioMime : "";
            this.audioBitrateKbps = audioBitrateKbps;
            this.videoBufferAheadMs = Math.max(0L, videoBufferAheadMs);
            this.audioBufferAheadMs = Math.max(0L, audioBufferAheadMs);
            this.liveEdgeLagMs = Math.max(0L, liveEdgeLagMs);
            this.commentaryOffsetMs = commentaryOffsetMs;
            this.droppedFrames = droppedFrames;
            this.rebufferCount = rebufferCount;
            this.displayHz = displayHz;
            this.hwPeriodMs = hwPeriodMs;
            this.vsyncMismatch = vsyncMismatch;
            this.phaseOffsetMs = phaseOffsetMs;
            this.videoProxy = videoProxy;
            this.audioProxy = audioProxy;
            this.audioProxyIsDemuxed = audioProxyIsDemuxed;
        }
    }

    private final Context context;
    private final LiveSyncHlsProxyServer proxyServer;
    private final Callbacks callbacks;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    private ExoPlayer videoPlayer;
    private ExoPlayer audioPlayer;
    private AdaptiveFramePacer framePacer;
    private SmoothVideoRenderer smoothVideoRenderer;
    private SurfaceView targetSurfaceView;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private final VideoQualityPolicy.DeviceVideoCapabilities deviceCaps;
    private int maxQualityMode = VideoQualityPolicy.MODE_AUTO;
    private boolean autoFallbackTo1080p = false;

    private String activeVideoProxyUrl;
    private String activeAudioProxyUrl;
    private float lastAppliedSurfaceFps = 0f;
    private float currentVideoFps = 0f;

    private StreamSource currentVideoSource;
    private StreamSource currentAudioSource;
    private long commentaryOffsetMs = 0L;
    private long pendingHoldRemainingMs = 0L;
    public static final long VIDEO_BACK_BUFFER_MS = 30_000L;
    public static final long AUDIO_BACK_BUFFER_MS = 60_000L;
    private static final double BASE_LIVE_START_OFFSET_SEC = 8.0d;
    private static final int MAX_LIVE_WINDOW_RESETS = 3;
    private static final long STALE_BACKGROUND_LIVE_SEEK_MS = 45_000L;

    public static final class SyncShiftPlan {
        public final long newOffsetMs;
        public final long appliedDeltaMs;
        public final long audioSeekDeltaMs;
        public final long videoSeekBackMs;
        public final long newPendingHoldMs;
        public final long addedHoldMs;
        public final boolean bufferLimited;
        public final boolean atClampLimit;

        public SyncShiftPlan(
                long newOffsetMs,
                long appliedDeltaMs,
                long audioSeekDeltaMs,
                long videoSeekBackMs,
                long newPendingHoldMs,
                long addedHoldMs,
                boolean bufferLimited,
                boolean atClampLimit) {
            this.newOffsetMs = newOffsetMs;
            this.appliedDeltaMs = appliedDeltaMs;
            this.audioSeekDeltaMs = audioSeekDeltaMs;
            this.videoSeekBackMs = videoSeekBackMs;
            this.newPendingHoldMs = newPendingHoldMs;
            this.addedHoldMs = addedHoldMs;
            this.bufferLimited = bufferLimited;
            this.atClampLimit = atClampLimit;
        }
    }

    private boolean userPaused = false;
    private boolean videoEnded = false;
    private boolean pausedForBackground = false;
    private long backgroundedAtMs = 0L;
    private int rebufferCount = 0;
    private int videoLiveWindowResets = 0;
    private int audioLiveWindowResets = 0;
    private boolean wasVideoReady = false;
    private int stadiumVolumePct = 15;
    private int commentaryVolumePct = 100;
    private int generation = 0;
    private int audioGeneration = 0;

    private final Runnable holdTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (pendingHoldRemainingMs <= 0L || userPaused) {
                return;
            }
            pendingHoldRemainingMs = Math.max(0L, pendingHoldRemainingMs - 200L);
            if (pendingHoldRemainingMs <= 0L) {
                if (audioPlayer != null && !userPaused) {
                    audioPlayer.play();
                }
                notifySyncState();
                return;
            }
            notifySyncState();
            mainHandler.postDelayed(this, 200L);
        }
    };

    public DualSyncPlayerController(
            Context context,
            LiveSyncHlsProxyServer proxyServer,
            Callbacks callbacks) {
        this.context = context.getApplicationContext();
        this.proxyServer = proxyServer;
        this.callbacks = callbacks;
        this.stadiumVolumePct = SyncPrefsStore.getStadiumVolumePercent(this.context);
        this.commentaryVolumePct = SyncPrefsStore.getCommentaryVolumePercent(this.context);
        this.maxQualityMode = SyncPrefsStore.getMaxQualityMode(this.context);
        this.deviceCaps = probeDeviceCapabilities(this.context);
    }

    public VideoQualityPolicy.DeviceVideoCapabilities getDeviceCapabilities() {
        return deviceCaps;
    }

    public int getMaxQualityMode() {
        return maxQualityMode;
    }

    public boolean isAutoFallbackTo1080p() {
        return autoFallbackTo1080p;
    }

    public void setMaxQualityMode(int mode) {
        int normalized = VideoQualityPolicy.normalizeMode(mode);
        if (this.maxQualityMode == normalized && !autoFallbackTo1080p) {
            return;
        }
        this.maxQualityMode = normalized;
        this.autoFallbackTo1080p = false;
        SyncPrefsStore.setMaxQualityMode(context, normalized);
        applyVideoTrackSelection();
        if (currentVideoSource != null) {
            loadStreams(currentVideoSource, currentAudioSource);
        }
    }

    public void onSurfaceRecreated() {
        lastAppliedSurfaceFps = 0f;
        if (currentVideoFps > 0f) {
            applySurfaceFrameRateHint(currentVideoFps);
        }
    }

    public void attachSurfaceView(SurfaceView surfaceView) {
        this.targetSurfaceView = surfaceView;
        if (videoPlayer != null && surfaceView != null) {
            videoPlayer.setVideoSurfaceView(surfaceView);
        }
    }

    public void loadStreams(StreamSource videoSource, StreamSource commentarySource) {
        loadStreamsInternal(videoSource, commentarySource, false);
    }

    private void loadStreamsInternal(
            StreamSource videoSource, StreamSource commentarySource, boolean preserveFallback) {
        generation++;
        audioGeneration++;
        final int loadGen = generation;
        final int loadAudioGen = audioGeneration;
        cancelHoldTick();
        pendingHoldRemainingMs = 0L;
        userPaused = false;
        videoEnded = false;
        pausedForBackground = false;
        backgroundedAtMs = 0L;
        rebufferCount = 0;
        videoLiveWindowResets = 0;
        audioLiveWindowResets = 0;
        wasVideoReady = false;
        lastAppliedSurfaceFps = 0f;
        currentVideoFps = 0f;
        if (framePacer != null) {
            framePacer.onFormatFrameRate(-1f);
        }
        if (!preserveFallback) {
            autoFallbackTo1080p = false;
        }

        final StreamSource effectiveVideo = (videoSource != null && !videoSource.url.isEmpty())
                ? videoSource
                : null;
        final StreamSource effectiveAudio = (commentarySource != null && !commentarySource.url.isEmpty())
                ? commentarySource
                : null;
        this.currentVideoSource = effectiveVideo;
        this.currentAudioSource = effectiveAudio;
        this.commentaryOffsetMs = (effectiveVideo != null && effectiveAudio != null)
                ? clampOffsetMs(SyncPrefsStore.getSavedOffsetMs(context, effectiveVideo.id, effectiveAudio.id))
                : 0L;

        ensureVideoPlayer();
        if (videoPlayer != null) {
            videoPlayer.stop();
            videoPlayer.clearMediaItems();
        }
        if (effectiveAudio != null) {
            ensureAudioPlayer();
            if (audioPlayer != null) {
                audioPlayer.stop();
                audioPlayer.clearMediaItems();
            }
        } else {
            releaseAudioPlayerOnly();
        }

        final String oldVProxy = activeVideoProxyUrl;
        final String oldAProxy = activeAudioProxyUrl;
        activeVideoProxyUrl = null;
        activeAudioProxyUrl = null;

        if (bgExecutor.isShutdown()) {
            return;
        }
        final double[] startOffsets = computeInitialStartOffsetsSec(commentaryOffsetMs);
        final int effectiveMaxHeight = getEffectiveMaxHeight();
        applyVideoTrackSelection();
        final LiveSyncHlsProxyServer.SessionOptions videoOpts =
                new LiveSyncHlsProxyServer.SessionOptions(
                        deviceCaps.maxVideoProxyBytes(),
                        deviceCaps.maxSegmentBytes(),
                        effectiveMaxHeight,
                        deviceCaps,
                        false);
        final LiveSyncHlsProxyServer.SessionOptions audioOpts =
                new LiveSyncHlsProxyServer.SessionOptions(
                        6L * 1024L * 1024L,
                        VideoQualityPolicy.DEFAULT_MAX_SEGMENT_BYTES,
                        0,
                        deviceCaps,
                        true);
        bgExecutor.execute(() -> {
            if (oldVProxy != null) proxyServer.unregisterSessionByUrl(oldVProxy);
            if (oldAProxy != null) proxyServer.unregisterSessionByUrl(oldAProxy);

            String vPlayUrl = null;
            String aPlayUrl = null;
            IOException regErr = null;
            try {
                if (effectiveVideo != null) {
                    if (effectiveVideo.isPlayableHls()) {
                        vPlayUrl = proxyServer.registerSession(
                                effectiveVideo, false, startOffsets[0], videoOpts);
                    } else {
                        vPlayUrl = effectiveVideo.url;
                    }
                }
                if (effectiveAudio != null) {
                    if (effectiveAudio.isPlayableHls()) {
                        aPlayUrl = proxyServer.registerSession(
                                effectiveAudio, true, startOffsets[1], audioOpts);
                    } else {
                        aPlayUrl = effectiveAudio.url;
                    }
                }
            } catch (IOException e) {
                regErr = e;
            }

            final String finalV = vPlayUrl;
            final String finalA = aPlayUrl;
            final IOException finalErr = regErr;
            mainHandler.post(() -> {
                if (loadGen != generation) {
                    if (finalV != null) proxyServer.unregisterSessionByUrl(finalV);
                    if (finalA != null) proxyServer.unregisterSessionByUrl(finalA);
                    return;
                }
                if (finalErr != null) {
                    if (callbacks != null) {
                        callbacks.onPlayerError(true,
                                context.getString(R.string.player_error_proxy_init,
                                        finalErr.getMessage() != null ? finalErr.getMessage() : "IO"));
                    }
                    return;
                }
                activeVideoProxyUrl = finalV;
                boolean applyAudio = (loadAudioGen == audioGeneration);
                if (applyAudio) {
                    activeAudioProxyUrl = finalA;
                } else if (finalA != null) {
                    // A newer switchCommentaryOnly() superseded loadStreams()'s audio track
                    proxyServer.unregisterSessionByUrl(finalA);
                }
                syncProxyStartOffsets();
                startPreparedPlayers(finalV, applyAudio ? finalA : null, applyAudio);
            });
        });
    }

    /**
     * Computes symmetric initial {@code #EXT-X-START:TIME-OFFSET} values for video (index 0)
     * and commentary (index 1) from a shared {@code -8.0s} live baseline so {@code 0 ms} has
     * zero startup skew and {@code videoStart - audioStart == clampedOffsetMs / 1000.0}.
     */
    public static double[] computeInitialStartOffsetsSec(long savedOffsetMs) {
        long clamped = clampOffsetMs(savedOffsetMs);
        double videoStart = -(BASE_LIVE_START_OFFSET_SEC + Math.max(0L, -clamped) / 1000.0d);
        double audioStart = -(BASE_LIVE_START_OFFSET_SEC + Math.max(0L, clamped) / 1000.0d);
        return new double[] {videoStart, audioStart};
    }

    /**
     * Plans a commentary sync shift strictly within available live back/forward buffers so
     * negative shifts never silently claim unapplied offsets and positive deficits report exact
     * pause-hold duration.
     */
    public static SyncShiftPlan planSyncAdjustment(
            long prevOffsetMs,
            long deltaMs,
            long pendingHoldMs,
            long audioAvailBackMs,
            long audioAvailFwdMs,
            long videoAvailBackMs) {
        long safeHold = Math.max(0L, pendingHoldMs);
        long targetOffset = clampOffsetMs(prevOffsetMs + deltaMs);
        long requestedDelta = targetOffset - prevOffsetMs;
        if (requestedDelta == 0L) {
            return new SyncShiftPlan(
                    prevOffsetMs, 0L, 0L, 0L, safeHold, 0L, false, deltaMs != 0L);
        }
        if (requestedDelta > 0L) {
            long backCap = Math.max(0L, audioAvailBackMs);
            if (backCap >= requestedDelta) {
                return new SyncShiftPlan(
                        targetOffset, requestedDelta, -requestedDelta, 0L, safeHold, 0L, false, false);
            }
            long seekBack = backCap > 400L ? backCap : 0L;
            long addedHold = requestedDelta - seekBack;
            return new SyncShiftPlan(
                    targetOffset,
                    requestedDelta,
                    -seekBack,
                    0L,
                    safeHold + addedHold,
                    addedHold,
                    false,
                    false);
        }

        long adv = -requestedDelta;
        long absorbedHold = Math.min(safeHold, adv);
        long newHold = safeHold - absorbedHold;
        long rem = adv - absorbedHold;

        long fwdCap = Math.max(0L, audioAvailFwdMs);
        long audioSeekFwd = 0L;
        if (rem > 0L) {
            if (fwdCap >= rem) {
                audioSeekFwd = rem;
            } else if (fwdCap > 400L) {
                audioSeekFwd = fwdCap;
            }
            rem -= audioSeekFwd;
        }

        long vBackCap = Math.max(0L, videoAvailBackMs);
        long videoSeekBack = 0L;
        if (rem > 0L) {
            if (vBackCap >= rem) {
                videoSeekBack = rem;
            } else if (vBackCap > 400L) {
                videoSeekBack = vBackCap;
            }
            rem -= videoSeekBack;
        }

        long appliedDelta = -(absorbedHold + audioSeekFwd + videoSeekBack);
        long newOffset = prevOffsetMs + appliedDelta;
        return new SyncShiftPlan(
                newOffset,
                appliedDelta,
                audioSeekFwd,
                videoSeekBack,
                newHold,
                0L,
                rem > 0L,
                false);
    }

    private void startPreparedPlayers(String videoUri, String audioUri, boolean ownsAudioSetup) {
        DefaultHttpDataSource.Factory dsFactory = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(8000)
                .setReadTimeoutMs(18000)
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent(HttpStreamPolicy.DEFAULT_USER_AGENT);

        if (videoUri != null && videoPlayer != null) {
            framePacer.reset();
            MediaItem vItem = new MediaItem.Builder()
                    .setUri(videoUri)
                    .setMimeType(videoUri.contains(".m3u8") ? MimeTypes.APPLICATION_M3U8 : null)
                    .build();
            if (videoUri.contains(".m3u8")) {
                HlsMediaSource hls = new HlsMediaSource.Factory(dsFactory)
                        .setAllowChunklessPreparation(true)
                        .createMediaSource(vItem);
                videoPlayer.setMediaSource(hls);
            } else {
                videoPlayer.setMediaItem(vItem);
            }
            videoPlayer.prepare();
            videoPlayer.setPlayWhenReady(!userPaused && !pausedForBackground);
        }

        if (ownsAudioSetup) {
            if (audioUri != null && audioPlayer != null) {
                if (videoPlayer != null) {
                    videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), false);
                }
                MediaItem aItem = new MediaItem.Builder()
                        .setUri(audioUri)
                        .setMimeType(audioUri.contains(".m3u8") ? MimeTypes.APPLICATION_M3U8 : null)
                        .build();
                if (audioUri.contains(".m3u8")) {
                    HlsMediaSource hls = new HlsMediaSource.Factory(dsFactory)
                            .setAllowChunklessPreparation(true)
                            .createMediaSource(aItem);
                    audioPlayer.setMediaSource(hls);
                } else {
                    audioPlayer.setMediaItem(aItem);
                }
                audioPlayer.prepare();
                audioPlayer.setPlayWhenReady(!userPaused && !pausedForBackground);
            } else if (videoPlayer != null) {
                // Single stream (no separate commentary): video owns audio focus at full level
                videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), true);
                videoPlayer.setVolume(1.0f);
            }
        }
        applyVolumes();
        notifySyncState();
    }

    public SyncShiftPlan adjustCommentaryDelayMs(long deltaMs) {
        long prevOffset = commentaryOffsetMs;
        if (audioPlayer == null || currentAudioSource == null) {
            long target = clampOffsetMs(prevOffset + deltaMs);
            commentaryOffsetMs = target;
            if (currentVideoSource != null && currentAudioSource != null) {
                SyncPrefsStore.saveOffsetMs(context, currentVideoSource.id, currentAudioSource.id, commentaryOffsetMs);
            }
            syncProxyStartOffsets();
            notifySyncState();
            return new SyncShiftPlan(
                    target, target - prevOffset, 0L, 0L, pendingHoldRemainingMs, 0L, false,
                    target == prevOffset && deltaMs != 0L);
        }

        long curAudio = audioPlayer.getCurrentPosition();
        long audioAvailBack = Math.max(0L, curAudio - 500L);
        long liveMax = getSeekableEndMs(audioPlayer);
        long audioAvailFwd = Math.max(0L, liveMax - curAudio);
        long videoAvailBack = videoPlayer != null
                ? Math.max(0L, videoPlayer.getCurrentPosition() - 500L)
                : 0L;

        SyncShiftPlan plan = planSyncAdjustment(
                prevOffset, deltaMs, pendingHoldRemainingMs, audioAvailBack, audioAvailFwd, videoAvailBack);
        commentaryOffsetMs = plan.newOffsetMs;
        if (currentVideoSource != null && currentAudioSource != null) {
            SyncPrefsStore.saveOffsetMs(context, currentVideoSource.id, currentAudioSource.id, commentaryOffsetMs);
        }
        syncProxyStartOffsets();

        if (plan.audioSeekDeltaMs != 0L) {
            audioPlayer.seekTo(Math.max(0L, curAudio + plan.audioSeekDeltaMs));
        }
        if (plan.videoSeekBackMs > 0L && videoPlayer != null) {
            videoPlayer.seekTo(Math.max(0L, videoPlayer.getCurrentPosition() - plan.videoSeekBackMs));
        }

        long prevHold = pendingHoldRemainingMs;
        pendingHoldRemainingMs = plan.newPendingHoldMs;
        if (plan.addedHoldMs > 0L) {
            audioPlayer.pause();
            mainHandler.removeCallbacks(holdTickRunnable);
            if (!userPaused) {
                mainHandler.postDelayed(holdTickRunnable, 200L);
            }
        } else if (prevHold > 0L && pendingHoldRemainingMs <= 0L && !userPaused) {
            cancelHoldTick();
            audioPlayer.play();
        }
        notifySyncState();
        return plan;
    }

    public SyncShiftPlan resetSyncOffset() {
        long cur = commentaryOffsetMs;
        if (cur != 0L) {
            return adjustCommentaryDelayMs(-cur);
        }
        if (pendingHoldRemainingMs > 0L) {
            cancelHoldTick();
            pendingHoldRemainingMs = 0L;
            if (audioPlayer != null && !userPaused && !pausedForBackground) {
                audioPlayer.play();
            }
            notifySyncState();
        }
        return new SyncShiftPlan(0L, 0L, 0L, 0L, 0L, 0L, false, false);
    }

    public boolean isVideoEnded() {
        return videoEnded;
    }

    public boolean isCurrentStreamVod() {
        if (videoPlayer == null) {
            return false;
        }
        Timeline tl = videoPlayer.getCurrentTimeline();
        return tl != null && !tl.isEmpty() && !videoPlayer.isCurrentMediaItemLive();
    }

    public long getCurrentDurationMs() {
        if (videoPlayer == null) {
            return 0L;
        }
        long dur = videoPlayer.getDuration();
        return dur > 0L && dur != C.TIME_UNSET ? dur : 0L;
    }

    public static long computeVodSeekTargetMs(long currentPosMs, long durationMs, long deltaMs) {
        long base = Math.max(0L, currentPosMs);
        long raw;
        if (deltaMs >= 0L) {
            raw = base > Long.MAX_VALUE - deltaMs ? Long.MAX_VALUE : base + deltaMs;
        } else {
            raw = deltaMs < -base ? 0L : base + deltaMs;
        }
        if (durationMs > 0L && durationMs != C.TIME_UNSET) {
            return Math.min(durationMs, Math.max(0L, raw));
        }
        return Math.max(0L, raw);
    }

    public static String formatPlaybackTimeMs(long ms) {
        long totalSec = Math.max(0L, ms) / 1000L;
        long hours = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (hours > 0L) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, mins, secs);
        }
        return String.format(java.util.Locale.US, "%d:%02d", mins, secs);
    }

    /**
     * Seeks the active VOD stream by {@code deltaMs}, returning the clamped target position in ms
     * (or {@code -1L} when no seekable VOD timeline is ready). Seeking backward from
     * {@link Player#STATE_ENDED} clears the ended state and resumes playback.
     */
    public long seekVodBy(long deltaMs) {
        if (videoPlayer == null || !isCurrentStreamVod()) {
            return -1L;
        }
        long curMs = Math.max(0L, videoPlayer.getCurrentPosition());
        long durationMs = getCurrentDurationMs();
        long targetMs = computeVodSeekTargetMs(curMs, durationMs, deltaMs);
        if (videoEnded) {
            // Avoid seeking straight back into the end (which flashes READY -> ENDED)
            boolean stillAtEnd = deltaMs >= 0L
                    && (durationMs <= 0L || targetMs >= Math.max(0L, durationMs - 250L));
            if (stillAtEnd) {
                return durationMs > 0L ? durationMs : curMs;
            }
            videoEnded = false;
            userPaused = false;
        }
        cancelHoldTick();
        pendingHoldRemainingMs = 0L;
        videoPlayer.seekTo(targetMs);
        if (audioPlayer != null) {
            audioPlayer.seekTo(targetMs);
        }
        if (!userPaused && !pausedForBackground) {
            videoPlayer.play();
            if (audioPlayer != null) {
                audioPlayer.play();
            }
        }
        notifySyncState();
        return targetMs;
    }

    static final int SET_PAUSED_NOOP = 0;
    static final int SET_PAUSED_REPLAY = 1;
    static final int SET_PAUSED_TOGGLE = 2;

    static int resolveSetPausedAction(boolean pause, boolean currentPaused, boolean videoEnded) {
        if (videoEnded) {
            return pause ? SET_PAUSED_NOOP : SET_PAUSED_REPLAY;
        }
        return currentPaused == pause ? SET_PAUSED_NOOP : SET_PAUSED_TOGGLE;
    }

    public void setPaused(boolean pause) {
        int action = resolveSetPausedAction(pause, userPaused, videoEnded);
        if (action == SET_PAUSED_REPLAY) {
            replayFromStart();
        } else if (action == SET_PAUSED_TOGGLE) {
            togglePlayPause();
        }
    }

    private void replayFromStart() {
        videoEnded = false;
        userPaused = false;
        cancelHoldTick();
        pendingHoldRemainingMs = 0L;
        if (videoPlayer != null) {
            videoPlayer.seekTo(0L);
            videoPlayer.play();
        }
        if (audioPlayer != null) {
            audioPlayer.seekTo(0L);
            audioPlayer.play();
        }
        notifySyncState();
    }

    public boolean togglePlayPause() {
        if (videoEnded) {
            replayFromStart();
            return false;
        }
        userPaused = !userPaused;
        if (userPaused) {
            cancelHoldTick();
            if (videoPlayer != null) videoPlayer.pause();
            if (audioPlayer != null) audioPlayer.pause();
        } else {
            if (videoPlayer != null) videoPlayer.play();
            if (audioPlayer != null) {
                if (pendingHoldRemainingMs > 0L) {
                    mainHandler.removeCallbacks(holdTickRunnable);
                    mainHandler.postDelayed(holdTickRunnable, 200L);
                } else {
                    audioPlayer.play();
                }
            }
        }
        notifySyncState();
        return userPaused;
    }

    public void seekToLiveEdge() {
        boolean vod = isCurrentStreamVod();
        boolean wasEnded = videoEnded;
        videoEnded = false;
        if (vod && wasEnded) {
            userPaused = false;
        }
        commentaryOffsetMs = 0L;
        pendingHoldRemainingMs = 0L;
        cancelHoldTick();
        if (currentVideoSource != null && currentAudioSource != null) {
            SyncPrefsStore.saveOffsetMs(context, currentVideoSource.id, currentAudioSource.id, 0L);
        }
        syncProxyStartOffsets();
        if (videoPlayer != null) {
            if (vod) {
                videoPlayer.seekTo(0L);
            } else {
                videoPlayer.seekToDefaultPosition();
            }
            if (!userPaused && !pausedForBackground) videoPlayer.play();
        }
        if (audioPlayer != null) {
            if (vod) {
                audioPlayer.seekTo(0L);
            } else {
                audioPlayer.seekToDefaultPosition();
            }
            if (!userPaused && !pausedForBackground) audioPlayer.play();
        }
        notifySyncState();
    }

    public void pauseForBackground() {
        if (pausedForBackground) return;
        pausedForBackground = true;
        lastAppliedSurfaceFps = 0f;
        backgroundedAtMs = System.currentTimeMillis();
        cancelHoldTick();
        if (videoPlayer != null) videoPlayer.pause();
        if (audioPlayer != null) audioPlayer.pause();
    }

    /**
     * Resumes playback from background. Returns {@code true} if the player auto-snapped back
     * to the live edge after spending &gt; 45s in the background.
     */
    public boolean resumeFromBackground() {
        if (!pausedForBackground) return false;
        pausedForBackground = false;
        boolean autoSnappedLive = false;
        long bgDurMs = backgroundedAtMs > 0L ? (System.currentTimeMillis() - backgroundedAtMs) : 0L;
        backgroundedAtMs = 0L;
        if (!userPaused) {
            boolean isLive = videoPlayer != null && videoPlayer.isCurrentMediaItemLive();
            if (isLive && bgDurMs > STALE_BACKGROUND_LIVE_SEEK_MS) {
                seekToLiveEdge();
                autoSnappedLive = true;
            } else {
                if (videoPlayer != null && !videoEnded) videoPlayer.play();
                if (audioPlayer != null && !videoEnded) {
                    if (pendingHoldRemainingMs > 0L) {
                        mainHandler.removeCallbacks(holdTickRunnable);
                        mainHandler.postDelayed(holdTickRunnable, 200L);
                    } else {
                        audioPlayer.play();
                    }
                }
            }
        }
        return autoSnappedLive;
    }

    public void cycleCommentaryVolume() {
        if (commentaryVolumePct >= 95) {
            commentaryVolumePct = 75;
        } else if (commentaryVolumePct >= 65) {
            commentaryVolumePct = 50;
        } else {
            commentaryVolumePct = 100;
        }
        SyncPrefsStore.setCommentaryVolumePercent(context, commentaryVolumePct);
        applyVolumes();
    }

    public static long clampOffsetMs(long offsetMs) {
        return Math.max(-30_000L, Math.min(60_000L, offsetMs));
    }

    public PlaybackStats getPlaybackStats() {
        int w = 0;
        int h = 0;
        float fps = 0f;
        float par = 1.0f;
        String colorRange = VideoQualityPolicy.RANGE_SDR;
        String mime = "";
        int bitrateKbps = 0;
        String aMime = "";
        int aBitrateKbps = 0;
        long vBufAhead = 0L;
        long aBufAhead = 0L;
        long liveLagMs = 0L;
        int dropped = 0;
        float pacerFps = framePacer != null ? framePacer.getFormatFrameRate() : 0f;
        if (videoPlayer != null) {
            Format vf = videoPlayer.getVideoFormat();
            if (vf != null) {
                w = Math.max(0, vf.width);
                h = Math.max(0, vf.height);
                fps = resolveEffectiveFps(vf.frameRate, pacerFps);
                par = vf.pixelWidthHeightRatio > 0f ? vf.pixelWidthHeightRatio : 1.0f;
                colorRange = resolveColorRangeLabel(vf);
                mime = vf.sampleMimeType != null ? vf.sampleMimeType : "";
                if (vf.bitrate > 0) {
                    bitrateKbps = vf.bitrate / 1000;
                }
            } else {
                fps = resolveEffectiveFps(0f, pacerFps);
            }
            if (audioPlayer == null) {
                Format af = videoPlayer.getAudioFormat();
                if (af != null) {
                    aMime = af.sampleMimeType != null ? af.sampleMimeType : "";
                    if (af.bitrate > 0) aBitrateKbps = af.bitrate / 1000;
                }
            }
            vBufAhead = Math.max(0L, videoPlayer.getTotalBufferedDuration());
            long rawLiveOff = videoPlayer.getCurrentLiveOffset();
            if (rawLiveOff != C.TIME_UNSET && rawLiveOff >= 0L) {
                liveLagMs = rawLiveOff;
            }
            if (videoPlayer.getVideoDecoderCounters() != null) {
                dropped = videoPlayer.getVideoDecoderCounters().droppedBufferCount;
            }
        }
        if (audioPlayer != null) {
            Format af = audioPlayer.getAudioFormat();
            if (af != null) {
                aMime = af.sampleMimeType != null ? af.sampleMimeType : "";
                if (af.bitrate > 0) aBitrateKbps = af.bitrate / 1000;
            }
            aBufAhead = Math.max(0L, audioPlayer.getTotalBufferedDuration());
        }
        float dispHz = framePacer != null ? framePacer.getReportedDisplayRefreshHz() : 60f;
        double hwMs = framePacer != null ? (framePacer.getMeasuredHwPeriodNs() / 1_000_000.0d) : -1d;
        boolean mismatch = framePacer != null && framePacer.isMismatchDetected();
        double phaseMs = framePacer != null ? (framePacer.getPhaseOffsetNs() / 1_000_000.0d) : 0d;
        String decoderName = smoothVideoRenderer != null ? smoothVideoRenderer.getActiveDecoderName() : "";
        LiveSyncHlsProxyServer.SessionStats aProxy = proxyServer.getSessionStats(activeAudioProxyUrl);
        boolean audioIsDemuxed = false;
        if (aProxy == null && activeVideoProxyUrl != null) {
            aProxy = proxyServer.getDemuxedAudioSessionStats(activeVideoProxyUrl);
            audioIsDemuxed = aProxy != null;
        }
        return new PlaybackStats(
                w, h, fps, par, colorRange, decoderName, deviceCaps.summarize(),
                mime, bitrateKbps, aMime, aBitrateKbps, vBufAhead, aBufAhead,
                liveLagMs, commentaryOffsetMs,
                dropped, rebufferCount, dispHz, hwMs, mismatch, phaseMs,
                proxyServer.getSessionStats(activeVideoProxyUrl),
                aProxy,
                audioIsDemuxed);
    }

    public void cycleStadiumVolume() {
        if (stadiumVolumePct == 0) {
            stadiumVolumePct = 15;
        } else if (stadiumVolumePct <= 20) {
            stadiumVolumePct = 40;
        } else if (stadiumVolumePct <= 50) {
            stadiumVolumePct = 100;
        } else {
            stadiumVolumePct = 0;
        }
        SyncPrefsStore.setStadiumVolumePercent(context, stadiumVolumePct);
        applyVolumes();
    }

    public int getStadiumVolumePercent() {
        return stadiumVolumePct;
    }

    public int getCommentaryVolumePercent() {
        return commentaryVolumePct;
    }

    public long getCommentaryOffsetMs() {
        return commentaryOffsetMs;
    }

    public boolean isUserPaused() {
        return userPaused;
    }

    public void reload() {
        loadStreamsInternal(currentVideoSource, currentAudioSource, true);
    }

    /**
     * Reconnects only the independent Vietnamese commentary session so the 1080p video feed
     * keeps playing uninterrupted during transient audio CDN blips.
     */
    public void reloadCommentaryOnly() {
        switchCommentaryOnly(currentAudioSource);
    }

    /**
     * Seamlessly switches, attaches, or disables the independent commentary track without
     * stopping or rebuffering the active 1080p video stream.
     */
    public void switchCommentaryOnly(StreamSource newCommentary) {
        if (bgExecutor.isShutdown()) {
            return;
        }
        final int loadGen = generation;
        final int aGen = ++audioGeneration;
        final String oldAProxy = activeAudioProxyUrl;
        activeAudioProxyUrl = null;
        audioLiveWindowResets = 0;
        cancelHoldTick();
        pendingHoldRemainingMs = 0L;
        this.currentAudioSource = newCommentary;

        if (newCommentary == null || newCommentary.url.isEmpty()) {
            releaseAudioPlayerOnly();
            this.commentaryOffsetMs = 0L;
            if (videoPlayer != null) {
                videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), true);
                videoPlayer.setVolume(1.0f);
            }
            syncProxyStartOffsets();
            if (oldAProxy != null) {
                bgExecutor.execute(() -> proxyServer.unregisterSessionByUrl(oldAProxy));
            }
            notifySyncState();
            return;
        }

        this.commentaryOffsetMs = currentVideoSource != null
                ? clampOffsetMs(SyncPrefsStore.getSavedOffsetMs(context, currentVideoSource.id, newCommentary.id))
                : 0L;
        syncProxyStartOffsets();
        ensureAudioPlayer();
        if (audioPlayer != null) {
            // Stop polling the soon-to-be-unregistered oldAProxy so it cannot emit a spurious 404
            audioPlayer.stop();
            audioPlayer.clearMediaItems();
        }
        if (videoPlayer != null) {
            videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), false);
        }
        applyVolumes();
        notifySyncState();

        final double audioStart = computeInitialStartOffsetsSec(commentaryOffsetMs)[1];
        final LiveSyncHlsProxyServer.SessionOptions audioOpts =
                new LiveSyncHlsProxyServer.SessionOptions(
                        6L * 1024L * 1024L,
                        VideoQualityPolicy.DEFAULT_MAX_SEGMENT_BYTES,
                        0,
                        deviceCaps,
                        true);
        bgExecutor.execute(() -> {
            if (oldAProxy != null) {
                proxyServer.unregisterSessionByUrl(oldAProxy);
            }
            String aPlayUrl = null;
            try {
                aPlayUrl = newCommentary.isPlayableHls()
                        ? proxyServer.registerSession(newCommentary, true, audioStart, audioOpts)
                        : newCommentary.url;
            } catch (IOException ignored) {
            }
            final String finalA = aPlayUrl;
            mainHandler.post(() -> {
                if (loadGen != generation || aGen != audioGeneration || audioPlayer == null) {
                    if (finalA != null) proxyServer.unregisterSessionByUrl(finalA);
                    return;
                }
                if (finalA == null) {
                    // Stop polling the unregistered dead proxy URL and temporarily return audio focus to video
                    releaseAudioPlayerOnly();
                    if (videoPlayer != null) {
                        videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), true);
                        videoPlayer.setVolume(1.0f);
                    }
                    notifySyncState();
                    if (callbacks != null) {
                        callbacks.onPlayerError(false, context.getString(R.string.player_error_blv_proxy));
                    }
                    return;
                }
                activeAudioProxyUrl = finalA;
                syncProxyStartOffsets();
                DefaultHttpDataSource.Factory dsFactory = new DefaultHttpDataSource.Factory()
                        .setConnectTimeoutMs(8000)
                        .setReadTimeoutMs(18000)
                        .setAllowCrossProtocolRedirects(true)
                        .setUserAgent(HttpStreamPolicy.DEFAULT_USER_AGENT);
                MediaItem aItem = new MediaItem.Builder()
                        .setUri(finalA)
                        .setMimeType(finalA.contains(".m3u8") ? MimeTypes.APPLICATION_M3U8 : null)
                        .build();
                if (finalA.contains(".m3u8")) {
                    audioPlayer.setMediaSource(new HlsMediaSource.Factory(dsFactory)
                            .setAllowChunklessPreparation(true)
                            .createMediaSource(aItem));
                } else {
                    audioPlayer.setMediaItem(aItem);
                }
                audioPlayer.prepare();
                audioPlayer.setPlayWhenReady(!userPaused && !pausedForBackground);
                applyVolumes();
            });
        });
    }

    public void release() {
        generation++;
        audioGeneration++;
        cancelHoldTick();
        if (displayManager != null && displayListener != null) {
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {
            }
        }
        displayListener = null;
        displayManager = null;
        mainHandler.removeCallbacksAndMessages(null);
        final String vUrl = activeVideoProxyUrl;
        final String aUrl = activeAudioProxyUrl;
        activeVideoProxyUrl = null;
        activeAudioProxyUrl = null;
        if (!bgExecutor.isShutdown()) {
            bgExecutor.execute(() -> {
                if (vUrl != null) proxyServer.unregisterSessionByUrl(vUrl);
                if (aUrl != null) proxyServer.unregisterSessionByUrl(aUrl);
            });
            bgExecutor.shutdown();
        }

        if (videoPlayer != null) {
            videoPlayer.release();
            videoPlayer = null;
        }
        smoothVideoRenderer = null;
        releaseAudioPlayerOnly();
    }

    private void ensureVideoPlayer() {
        if (videoPlayer != null) {
            return;
        }
        DefaultAllocator allocator = new DefaultAllocator(true, 64 * 1024);
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setAllocator(allocator)
                .setBufferDurationsMs(6000, deviceCaps.videoMaxBufferMs(), 1200, 2400)
                .setTargetBufferBytes(deviceCaps.videoTargetBufferBytes())
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer((int) VIDEO_BACK_BUFFER_MS, false)
                .build();

        float reportedHz = 60.0f;
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) {
            Display def = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (def != null && def.getRefreshRate() > 10f) {
                reportedHz = def.getRefreshRate();
            }
        }
        framePacer = new AdaptiveFramePacer(reportedHz);
        if (dm != null && displayListener == null) {
            displayManager = dm;
            displayListener = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY
                            || framePacer == null
                            || displayManager == null) {
                        return;
                    }
                    Display def = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
                    if (def != null && def.getRefreshRate() > 10f) {
                        framePacer.updateReportedDisplayRefreshHz(def.getRefreshRate());
                    }
                }
            };
            dm.registerDisplayListener(displayListener, mainHandler);
        }
        final AdaptiveFramePacer pacer = framePacer;
        DefaultRenderersFactory rf = new DefaultRenderersFactory(context) {
            @Override
            protected void buildVideoRenderers(
                    Context ctx,
                    int extensionRendererMode,
                    MediaCodecSelector mediaCodecSelector,
                    boolean enableDecoderFallback,
                    Handler eventHandler,
                    VideoRendererEventListener eventListener,
                    long allowedVideoJoiningTimeMs,
                    ArrayList<Renderer> out) {
                SmoothVideoRenderer vr = new SmoothVideoRenderer(
                        ctx,
                        getCodecAdapterFactory(),
                        mediaCodecSelector,
                        allowedVideoJoiningTimeMs,
                        enableDecoderFallback,
                        eventHandler,
                        eventListener,
                        15,
                        pacer);
                smoothVideoRenderer = vr;
                out.add(vr);
            }
        }.setEnableDecoderFallback(true);

        videoPlayer = new ExoPlayer.Builder(context, rf)
                .setLoadControl(loadControl)
                .setHandleAudioBecomingNoisy(true)
                .build();
        applyVideoTrackSelection();
        // False handleAudioFocus prevents video track from stealing focus from commentary player
        videoPlayer.setAudioAttributes(buildMediaAudioAttrs(), false);
        if (targetSurfaceView != null) {
            videoPlayer.setVideoSurfaceView(targetSurfaceView);
        }
        videoPlayer.addListener(new Player.Listener() {
            @Override
            public void onRenderedFirstFrame() {
                Format vf = videoPlayer != null ? videoPlayer.getVideoFormat() : null;
                int w = vf != null ? vf.width : 0;
                int h = vf != null ? vf.height : 0;
                float fps = resolveEffectiveFps(
                        vf != null ? vf.frameRate : 0f,
                        framePacer != null ? framePacer.getFormatFrameRate() : 0f);
                currentVideoFps = fps;
                applySurfaceFrameRateHint(fps);
                if (callbacks != null) {
                    callbacks.onVideoFirstFrame(w, h, fps);
                }
            }

            @Override
            public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
                Format vf = videoPlayer != null ? videoPlayer.getVideoFormat() : null;
                float fps = resolveEffectiveFps(
                        vf != null ? vf.frameRate : 0f,
                        framePacer != null ? framePacer.getFormatFrameRate() : 0f);
                if (fps > 0f) {
                    currentVideoFps = fps;
                }
                applySurfaceFrameRateHint(fps);
                if (callbacks != null) {
                    float par = videoSize.pixelWidthHeightRatio > 0f ? videoSize.pixelWidthHeightRatio : 1.0f;
                    callbacks.onVideoSizeChanged(videoSize.width, videoSize.height, par);
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    wasVideoReady = true;
                    videoEnded = false;
                    videoLiveWindowResets = 0;
                    if (callbacks != null) callbacks.onBufferingChanged(false);
                } else if (playbackState == Player.STATE_BUFFERING && wasVideoReady) {
                    rebufferCount++;
                    if (callbacks != null) callbacks.onBufferingChanged(true);
                } else if (playbackState == Player.STATE_ENDED && wasVideoReady) {
                    videoEnded = true;
                    if (callbacks != null) {
                        callbacks.onBufferingChanged(false);
                        callbacks.onPlaybackEnded();
                    }
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        && videoPlayer != null
                        && videoLiveWindowResets < MAX_LIVE_WINDOW_RESETS) {
                    videoLiveWindowResets++;
                    syncProxyStartOffsets();
                    videoPlayer.seekToDefaultPosition();
                    videoPlayer.prepare();
                    if (!userPaused && !pausedForBackground) videoPlayer.play();
                    return;
                }
                boolean decoderErr = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                        || error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                        || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                        || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
                Format failingFmt = null;
                boolean isNonVideoRendererErr = false;
                if (error instanceof androidx.media3.exoplayer.ExoPlaybackException) {
                    androidx.media3.exoplayer.ExoPlaybackException exoErr =
                            (androidx.media3.exoplayer.ExoPlaybackException) error;
                    isNonVideoRendererErr =
                            exoErr.type == androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER
                                    && videoPlayer != null
                                    && exoErr.rendererIndex >= 0
                                    && exoErr.rendererIndex < videoPlayer.getRendererCount()
                                    && videoPlayer.getRendererType(exoErr.rendererIndex) != C.TRACK_TYPE_VIDEO;
                    failingFmt = exoErr.rendererFormat;
                }
                if (failingFmt == null && videoPlayer != null && !isNonVideoRendererErr) {
                    failingFmt = videoPlayer.getVideoFormat();
                }
                boolean isVideoDecoderErr = isVideoDecoderFallbackError(
                        decoderErr, isNonVideoRendererErr, failingFmt != null ? failingFmt.sampleMimeType : null);
                int fw = failingFmt != null ? Math.max(0, failingFmt.width) : 0;
                int fh = failingFmt != null ? Math.max(0, failingFmt.height) : 0;
                if (shouldFallbackTo1080p(
                        isVideoDecoderErr, autoFallbackTo1080p, getEffectiveMaxHeight(), fw, fh, currentVideoSource)) {
                    autoFallbackTo1080p = true;
                    applyVideoTrackSelection();
                    if (callbacks != null) {
                        callbacks.onQualityFallbackTo1080p();
                    }
                    if (currentVideoSource != null) {
                        reloadKeepingFallback();
                    }
                    return;
                }
                if (callbacks != null) {
                    callbacks.onPlayerError(true,
                            context.getString(R.string.player_error_video_stream,
                                    error.getMessage() != null ? error.getMessage() : "Error"));
                }
            }
        });
    }

    private void ensureAudioPlayer() {
        if (audioPlayer != null) {
            return;
        }
        DefaultAllocator allocator = new DefaultAllocator(true, 16 * 1024);
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setAllocator(allocator)
                .setBufferDurationsMs(5000, 20000, 1000, 2000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer((int) AUDIO_BACK_BUFFER_MS, false)
                .build();

        audioPlayer = new ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                .setHandleAudioBecomingNoisy(true)
                .build();
        TrackSelectionParameters audioOnlyParams = audioPlayer.getTrackSelectionParameters()
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .build();
        audioPlayer.setTrackSelectionParameters(audioOnlyParams);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build();
        audioPlayer.setAudioAttributes(attrs, true);
        audioPlayer.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    audioLiveWindowResets = 0;
                    if (callbacks != null) {
                        callbacks.onCommentaryReady();
                    }
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        && audioPlayer != null
                        && audioLiveWindowResets < MAX_LIVE_WINDOW_RESETS) {
                    audioLiveWindowResets++;
                    cancelHoldTick();
                    pendingHoldRemainingMs = 0L;
                    syncProxyStartOffsets();
                    audioPlayer.seekToDefaultPosition();
                    audioPlayer.prepare();
                    if (!userPaused && !pausedForBackground) audioPlayer.play();
                    notifySyncState();
                    return;
                }
                if (callbacks != null) {
                    callbacks.onPlayerError(false,
                            context.getString(R.string.player_error_blv_stream,
                                    error.getMessage() != null ? error.getMessage() : "Error"));
                }
            }
        });
    }

    private void releaseAudioPlayerOnly() {
        if (audioPlayer != null) {
            audioPlayer.release();
            audioPlayer = null;
        }
    }

    private static AudioAttributes buildMediaAudioAttrs() {
        return new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();
    }

    private void applyVolumes() {
        if (audioPlayer != null && currentAudioSource != null) {
            if (videoPlayer != null) {
                videoPlayer.setVolume(stadiumVolumePct / 100f);
            }
            audioPlayer.setVolume(commentaryVolumePct / 100f);
        } else if (videoPlayer != null) {
            videoPlayer.setVolume(1.0f);
        }
    }

    private int getEffectiveMaxHeight() {
        if (autoFallbackTo1080p) {
            return VideoQualityPolicy.MODE_1080P;
        }
        return deviceCaps.effectiveMaxHeight(maxQualityMode);
    }

    private void reloadKeepingFallback() {
        applyVideoTrackSelection();
        loadStreamsInternal(currentVideoSource, currentAudioSource, true);
    }

    private void applyVideoTrackSelection() {
        if (videoPlayer == null) {
            return;
        }
        int maxH = getEffectiveMaxHeight();
        int maxW = maxH >= VideoQualityPolicy.MODE_4K ? 4096 : (maxH >= VideoQualityPolicy.MODE_1080P ? 1920 : 1280);
        ArrayList<String> preferredMimes = new ArrayList<>(5);
        if (maxH >= VideoQualityPolicy.MODE_4K) {
            if (deviceCaps.supportsDolbyVision) preferredMimes.add(MimeTypes.VIDEO_DOLBY_VISION);
            if (deviceCaps.supports4kHevc) preferredMimes.add(MimeTypes.VIDEO_H265);
            if (deviceCaps.supports4kAv1) preferredMimes.add(MimeTypes.VIDEO_AV1);
            if (deviceCaps.supports4kVp9) preferredMimes.add(MimeTypes.VIDEO_VP9);
            if (deviceCaps.supports4kAvc) preferredMimes.add(MimeTypes.VIDEO_H264);
        }
        if (preferredMimes.isEmpty()) {
            preferredMimes.add(MimeTypes.VIDEO_H265);
            preferredMimes.add(MimeTypes.VIDEO_H264);
        }
        TrackSelectionParameters params = videoPlayer.getTrackSelectionParameters()
                .buildUpon()
                .setMaxVideoSize(maxW, maxH)
                .setForceHighestSupportedBitrate(maxQualityMode == VideoQualityPolicy.MODE_4K && !autoFallbackTo1080p)
                .setPreferredVideoMimeTypes(preferredMimes.toArray(new String[0]))
                .build();
        videoPlayer.setTrackSelectionParameters(params);
    }

    private static String resolveColorRangeLabel(Format vf) {
        if (vf == null) return VideoQualityPolicy.RANGE_SDR;
        String mime = vf.sampleMimeType != null ? vf.sampleMimeType : "";
        if (MimeTypes.VIDEO_DOLBY_VISION.equals(mime)) {
            return VideoQualityPolicy.RANGE_DOLBY_VISION;
        }
        ColorInfo ci = vf.colorInfo;
        if (ci == null) return VideoQualityPolicy.RANGE_SDR;
        if (ci.colorTransfer == C.COLOR_TRANSFER_ST2084) {
            return VideoQualityPolicy.RANGE_HDR10;
        }
        if (ci.colorTransfer == C.COLOR_TRANSFER_HLG) {
            return VideoQualityPolicy.RANGE_HLG;
        }
        return VideoQualityPolicy.RANGE_SDR;
    }

    private static boolean isHardwareDecoder(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated() && !info.isSoftwareOnly();
        }
        String name = info.getName() != null ? info.getName().toLowerCase(java.util.Locale.ROOT) : "";
        return !name.startsWith("omx.google.")
                && !name.startsWith("c2.android.")
                && !name.contains(".sw.");
    }

    static float resolveEffectiveFps(float formatFrameRate, float pacerFrameRate) {
        if (formatFrameRate > 0f && Float.isFinite(formatFrameRate)) {
            return formatFrameRate;
        }
        if (pacerFrameRate > 0f && Float.isFinite(pacerFrameRate)) {
            return pacerFrameRate;
        }
        return 0f;
    }

    static boolean isVideoDecoderFallbackError(
            boolean isDecoderError, boolean isNonVideoRendererError, String failingMimeType) {
        if (!isDecoderError || isNonVideoRendererError) {
            return false;
        }
        if (failingMimeType != null && !failingMimeType.isEmpty()
                && !failingMimeType.toLowerCase(java.util.Locale.ROOT).startsWith("video/")) {
            return false;
        }
        return true;
    }

    static boolean isSupported4kVideoMime(String mime) {
        if (mime == null || mime.isEmpty()) {
            return false;
        }
        return MimeTypes.VIDEO_H265.equals(mime)
                || MimeTypes.VIDEO_AV1.equals(mime)
                || MimeTypes.VIDEO_VP9.equals(mime)
                || MimeTypes.VIDEO_H264.equals(mime)
                || MimeTypes.VIDEO_DOLBY_VISION.equals(mime);
    }

    static boolean shouldFallbackTo1080p(
            boolean isDecoderError,
            boolean alreadyFallenBack,
            int effectiveMaxHeight,
            int activeVideoWidth,
            int activeVideoHeight,
            StreamSource activeVideoSource) {
        if (!isDecoderError || alreadyFallenBack || effectiveMaxHeight <= VideoQualityPolicy.MODE_1080P) {
            return false;
        }
        if (activeVideoWidth > 0 && activeVideoHeight > 0) {
            int longEdge = Math.max(activeVideoWidth, activeVideoHeight);
            int shortEdge = Math.min(activeVideoWidth, activeVideoHeight);
            return longEdge > 1920 || shortEdge > 1080;
        }
        return activeVideoSource != null
                && VideoQualityPolicy.is4kSource(
                        activeVideoSource.qualityLabel, activeVideoSource.label, activeVideoSource.url);
    }

    /**
     * Classifies Android {@link Display.HdrCapabilities} type constants without conflating
     * Dolby Vision-only panels with HDR10/HLG support.
     *
     * @return {@code [supportsHdr10OrHlg, supportsDolbyVision]}
     */
    static boolean[] classifyHdrTypes(int[] hdrTypes) {
        boolean hdr10OrHlg = false;
        boolean dolbyVision = false;
        if (hdrTypes != null) {
            for (int t : hdrTypes) {
                if (t == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) {
                    dolbyVision = true;
                } else if (t == Display.HdrCapabilities.HDR_TYPE_HDR10
                        || t == Display.HdrCapabilities.HDR_TYPE_HLG
                        || t == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS) {
                    hdr10OrHlg = true;
                }
            }
        }
        return new boolean[] {hdr10OrHlg, dolbyVision};
    }

    static boolean[] classify4kRates(boolean supports50, boolean supports5994, boolean supports60) {
        boolean any60 = supports5994 || supports60;
        boolean any50 = any60 || supports50;
        return new boolean[] {any50, any60};
    }

    private static final class StaticHardwareProbe {
        final boolean lowRam;
        final int memoryClassMb;
        final boolean hevc4k;
        final boolean av14k;
        final boolean vp94k;
        final boolean avc4k;
        final boolean dv4k;
        final boolean any4k50;
        final boolean any4k60;
        final boolean ac3;
        final boolean eac3;
        final boolean eac3Joc;

        StaticHardwareProbe(
                boolean lowRam,
                int memoryClassMb,
                boolean hevc4k,
                boolean av14k,
                boolean vp94k,
                boolean avc4k,
                boolean dv4k,
                boolean any4k50,
                boolean any4k60,
                boolean ac3,
                boolean eac3,
                boolean eac3Joc) {
            this.lowRam = lowRam;
            this.memoryClassMb = memoryClassMb;
            this.hevc4k = hevc4k;
            this.av14k = av14k;
            this.vp94k = vp94k;
            this.avc4k = avc4k;
            this.dv4k = dv4k;
            this.any4k50 = any4k50;
            this.any4k60 = any4k60;
            this.ac3 = ac3;
            this.eac3 = eac3;
            this.eac3Joc = eac3Joc;
        }
    }

    private static final Object HARDWARE_PROBE_LOCK = new Object();
    private static volatile StaticHardwareProbe cachedHardwareProbe;

    static void clearHardwareCapabilityCacheForTest() {
        cachedHardwareProbe = null;
    }

    private static StaticHardwareProbe getOrProbeHardwareCapabilities(Context ctx) {
        StaticHardwareProbe cached = cachedHardwareProbe;
        if (cached != null) {
            return cached;
        }
        synchronized (HARDWARE_PROBE_LOCK) {
            cached = cachedHardwareProbe;
            if (cached != null) {
                return cached;
            }
            boolean lowRam = true;
            int memoryClassMb = 64;
            boolean hevc4k = false;
            boolean av14k = false;
            boolean vp94k = false;
            boolean avc4k = false;
            boolean dv4k = false;
            boolean any4k50 = false;
            boolean any4k60 = false;
            boolean ac3 = false;
            boolean eac3 = false;
            boolean eac3Joc = false;
            try {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    memoryClassMb = am.getMemoryClass();
                    lowRam = am.isLowRamDevice() || memoryClassMb < 128;
                }
                MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
                for (MediaCodecInfo info : list.getCodecInfos()) {
                    if (info.isEncoder()) continue;
                    for (String type : info.getSupportedTypes()) {
                        String mime = type.toLowerCase(java.util.Locale.ROOT);
                        if (MimeTypes.AUDIO_AC3.equals(mime)) {
                            ac3 = true;
                            continue;
                        }
                        if (MimeTypes.AUDIO_E_AC3.equals(mime)) {
                            eac3 = true;
                            continue;
                        }
                        if (MimeTypes.AUDIO_E_AC3_JOC.equals(mime)) {
                            eac3Joc = true;
                            continue;
                        }
                    }
                    if (!isHardwareDecoder(info)) continue;
                    for (String type : info.getSupportedTypes()) {
                        String mime = type.toLowerCase(java.util.Locale.ROOT);
                        if (!isSupported4kVideoMime(mime)) continue;
                        MediaCodecInfo.CodecCapabilities cc;
                        try {
                            cc = info.getCapabilitiesForType(type);
                        } catch (Throwable ignored) {
                            continue;
                        }
                        MediaCodecInfo.VideoCapabilities vc = cc != null ? cc.getVideoCapabilities() : null;
                        if (vc == null || !vc.isSizeSupported(3840, 2160)) {
                            continue;
                        }
                        boolean supports50 = false;
                        boolean supports5994 = false;
                        boolean supports60 = false;
                        try {
                            supports50 = vc.areSizeAndRateSupported(3840, 2160, 50.0);
                        } catch (Throwable ignored) {
                        }
                        try {
                            supports5994 = vc.areSizeAndRateSupported(3840, 2160, 59.94);
                        } catch (Throwable ignored) {
                        }
                        try {
                            supports60 = vc.areSizeAndRateSupported(3840, 2160, 60.0);
                        } catch (Throwable ignored) {
                        }
                        boolean[] rates = classify4kRates(supports50, supports5994, supports60);
                        if (rates[0]) any4k50 = true;
                        if (rates[1]) any4k60 = true;
                        if (MimeTypes.VIDEO_H265.equals(mime)) hevc4k = true;
                        else if (MimeTypes.VIDEO_AV1.equals(mime)) av14k = true;
                        else if (MimeTypes.VIDEO_VP9.equals(mime)) vp94k = true;
                        else if (MimeTypes.VIDEO_H264.equals(mime)) avc4k = true;
                        else if (MimeTypes.VIDEO_DOLBY_VISION.equals(mime)) dv4k = true;
                    }
                }
            } catch (Throwable ignored) {
            }
            StaticHardwareProbe probe = new StaticHardwareProbe(
                    lowRam, memoryClassMb, hevc4k, av14k, vp94k, avc4k, dv4k,
                    any4k50, any4k60, ac3, eac3, eac3Joc);
            cachedHardwareProbe = probe;
            return probe;
        }
    }

    @SuppressWarnings("deprecation")
    private static int[] getLegacyDisplayHdrTypes(Display display) {
        Display.HdrCapabilities hdrCaps = display.getHdrCapabilities();
        return hdrCaps != null ? hdrCaps.getSupportedHdrTypes() : null;
    }

    private static int[] readDisplayHdrTypes(Display display) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Display.Mode mode = display.getMode();
            return mode != null ? mode.getSupportedHdrTypes() : null;
        }
        return getLegacyDisplayHdrTypes(display);
    }

    private static VideoQualityPolicy.DeviceVideoCapabilities probeDeviceCapabilities(Context ctx) {
        StaticHardwareProbe hw = getOrProbeHardwareCapabilities(ctx);
        int maxW = 0;
        int maxH = 0;
        boolean hdr = false;
        boolean displayDolbyVision = false;
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Display def = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (def != null) {
                    Display.Mode[] modes = def.getSupportedModes();
                    if (modes != null) {
                        for (Display.Mode m : modes) {
                            long px = (long) m.getPhysicalWidth() * (long) m.getPhysicalHeight();
                            if (px > (long) maxW * (long) maxH) {
                                maxW = m.getPhysicalWidth();
                                maxH = m.getPhysicalHeight();
                            }
                        }
                    }
                    boolean[] classifiedHdr = classifyHdrTypes(readDisplayHdrTypes(def));
                    hdr = classifiedHdr[0];
                    displayDolbyVision = classifiedHdr[1];
                }
            }
        } catch (Throwable ignored) {
        }
        if (maxW <= 0 || maxH <= 0) {
            maxW = 1920;
            maxH = 1080;
        }
        boolean supportsDv = displayDolbyVision && hw.dv4k;
        return new VideoQualityPolicy.DeviceVideoCapabilities(
                hw.hevc4k, hw.av14k, hw.vp94k, hw.avc4k, hw.any4k50, hw.any4k60, hdr, supportsDv,
                hw.ac3, hw.eac3, hw.eac3Joc, hw.lowRam, hw.memoryClassMb, maxW, maxH);
    }

    private void applySurfaceFrameRateHint(float fps) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || targetSurfaceView == null || fps <= 0f) {
            return;
        }
        if (Math.abs(fps - lastAppliedSurfaceFps) < 0.1f) {
            return;
        }
        Surface s = targetSurfaceView.getHolder().getSurface();
        if (s != null && s.isValid()) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    s.setFrameRate(
                            fps,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
                } else {
                    s.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                }
                lastAppliedSurfaceFps = fps;
            } catch (Throwable ignored) {
            }
        }
    }

    private static long getSeekableEndMs(ExoPlayer player) {
        Timeline tl = player.getCurrentTimeline();
        if (tl.isEmpty()) return 0L;
        Timeline.Window win = new Timeline.Window();
        tl.getWindow(player.getCurrentMediaItemIndex(), win);
        long durMs = win.durationUs == C.TIME_UNSET ? C.TIME_UNSET : win.getDurationMs();
        if (durMs == C.TIME_UNSET || durMs <= 2500L) {
            return Math.max(0L, player.getCurrentPosition());
        }
        return Math.max(0L, durMs - 2500L);
    }

    private void syncProxyStartOffsets() {
        syncProxyStartOffsets(proxyServer, activeVideoProxyUrl, activeAudioProxyUrl, commentaryOffsetMs);
    }

    static void syncProxyStartOffsets(
            LiveSyncHlsProxyServer proxyServer,
            String videoProxyUrl,
            String audioProxyUrl,
            long commentaryOffsetMs) {
        if (proxyServer == null) {
            return;
        }
        double[] startOffsets = computeInitialStartOffsetsSec(commentaryOffsetMs);
        if (videoProxyUrl != null) {
            proxyServer.updateSessionStartOffsetSec(videoProxyUrl, startOffsets[0]);
        }
        if (audioProxyUrl != null) {
            proxyServer.updateSessionStartOffsetSec(audioProxyUrl, startOffsets[1]);
        }
    }

    private void cancelHoldTick() {
        mainHandler.removeCallbacks(holdTickRunnable);
    }

    private void notifySyncState() {
        if (callbacks != null) {
            callbacks.onSyncStateChanged(commentaryOffsetMs, pendingHoldRemainingMs, userPaused);
        }
    }
}
