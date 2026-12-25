package com.bongda.tv.player;

import android.content.Context;
import android.hardware.display.DisplayManager;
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

        void onCommentaryReady();

        void onSyncStateChanged(long offsetMs, long holdRemainingMs, boolean pausedByUser);

        void onPlayerError(boolean isVideo, String message);

        default void onBufferingChanged(boolean isBuffering) {}
    }

    public static final class PlaybackStats {
        public final int width;
        public final int height;
        public final float fps;
        public final String videoMime;
        public final int bitrateKbps;
        public final int droppedFrames;
        public final int rebufferCount;
        public final float displayHz;
        public final double hwPeriodMs;
        public final boolean vsyncMismatch;
        public final double phaseOffsetMs;
        public final LiveSyncHlsProxyServer.SessionStats videoProxy;
        public final LiveSyncHlsProxyServer.SessionStats audioProxy;

        public PlaybackStats(
                int width,
                int height,
                float fps,
                String videoMime,
                int bitrateKbps,
                int droppedFrames,
                int rebufferCount,
                float displayHz,
                double hwPeriodMs,
                boolean vsyncMismatch,
                double phaseOffsetMs,
                LiveSyncHlsProxyServer.SessionStats videoProxy,
                LiveSyncHlsProxyServer.SessionStats audioProxy) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.videoMime = videoMime != null ? videoMime : "";
            this.bitrateKbps = bitrateKbps;
            this.droppedFrames = droppedFrames;
            this.rebufferCount = rebufferCount;
            this.displayHz = displayHz;
            this.hwPeriodMs = hwPeriodMs;
            this.vsyncMismatch = vsyncMismatch;
            this.phaseOffsetMs = phaseOffsetMs;
            this.videoProxy = videoProxy;
            this.audioProxy = audioProxy;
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
    private SurfaceView targetSurfaceView;

    private String activeVideoProxyUrl;
    private String activeAudioProxyUrl;
    private float lastAppliedSurfaceFps = 0f;

    private StreamSource currentVideoSource;
    private StreamSource currentAudioSource;
    private long commentaryOffsetMs = 0L;
    private long pendingHoldRemainingMs = 0L;
    private boolean userPaused = false;
    private boolean pausedForBackground = false;
    private int rebufferCount = 0;
    private boolean wasVideoReady = false;
    private int stadiumVolumePct = 15;
    private int commentaryVolumePct = 100;
    private int generation = 0;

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
    }

    public void attachSurfaceView(SurfaceView surfaceView) {
        this.targetSurfaceView = surfaceView;
        if (videoPlayer != null && surfaceView != null) {
            videoPlayer.setVideoSurfaceView(surfaceView);
        }
    }

    public void loadStreams(StreamSource videoSource, StreamSource commentarySource) {
        generation++;
        final int loadGen = generation;
        cancelHoldTick();
        pendingHoldRemainingMs = 0L;
        userPaused = false;
        pausedForBackground = false;
        rebufferCount = 0;
        wasVideoReady = false;
        lastAppliedSurfaceFps = 0f;

        this.currentVideoSource = videoSource;
        this.currentAudioSource = commentarySource;
        this.commentaryOffsetMs = (videoSource != null && commentarySource != null)
                ? SyncPrefsStore.getSavedOffsetMs(context, videoSource.id, commentarySource.id)
                : 0L;

        ensureVideoPlayer();
        if (commentarySource != null) {
            ensureAudioPlayer();
        } else {
            releaseAudioPlayerOnly();
        }

        final String oldVProxy = activeVideoProxyUrl;
        final String oldAProxy = activeAudioProxyUrl;
        activeVideoProxyUrl = null;
        activeAudioProxyUrl = null;

        bgExecutor.execute(() -> {
            if (oldVProxy != null) proxyServer.unregisterSessionByUrl(oldVProxy);
            if (oldAProxy != null) proxyServer.unregisterSessionByUrl(oldAProxy);

            String vPlayUrl = null;
            String aPlayUrl = null;
            IOException regErr = null;
            try {
                if (videoSource != null && !videoSource.url.isEmpty()) {
                    if (videoSource.isPlayableHls()) {
                        vPlayUrl = proxyServer.registerSession(videoSource, false, -8.0d);
                    } else {
                        vPlayUrl = videoSource.url;
                    }
                }
                if (commentarySource != null && !commentarySource.url.isEmpty()) {
                    double audioStart = -Math.max(4.0d, 6.0d + Math.max(0L, commentaryOffsetMs) / 1000.0d);
                    if (commentarySource.isPlayableHls()) {
                        aPlayUrl = proxyServer.registerSession(commentarySource, true, audioStart);
                    } else {
                        aPlayUrl = commentarySource.url;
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
                        callbacks.onPlayerError(true, "Không khởi tạo được proxy phát trực tiếp: " + finalErr.getMessage());
                    }
                    return;
                }
                activeVideoProxyUrl = finalV;
                activeAudioProxyUrl = finalA;
                startPreparedPlayers(finalV, finalA);
            });
        });
    }

    private void startPreparedPlayers(String videoUri, String audioUri) {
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
            videoPlayer.setPlayWhenReady(true);
        }

        if (audioUri != null && audioPlayer != null) {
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
            audioPlayer.setPlayWhenReady(true);
        } else if (videoPlayer != null) {
            // Single stream (no separate commentary): play video's own audio at full level
            videoPlayer.setVolume(1.0f);
        }
        applyVolumes();
        notifySyncState();
    }

    public void adjustCommentaryDelayMs(long deltaMs) {
        commentaryOffsetMs = Math.max(-30_000L, Math.min(60_000L, commentaryOffsetMs + deltaMs));
        if (currentVideoSource != null && currentAudioSource != null) {
            SyncPrefsStore.saveOffsetMs(context, currentVideoSource.id, currentAudioSource.id, commentaryOffsetMs);
        }
        if (audioPlayer == null || currentAudioSource == null) {
            notifySyncState();
            return;
        }

        if (deltaMs > 0L) {
            // User wants commentary later (it was ahead of video) -> jump backward in commentary buffer, or hold briefly
            long curPos = audioPlayer.getCurrentPosition();
            long availBack = Math.max(0L, curPos - 500L);
            if (availBack >= deltaMs) {
                audioPlayer.seekTo(curPos - deltaMs);
            } else {
                if (availBack > 400L) {
                    audioPlayer.seekTo(curPos - availBack);
                }
                long remHold = deltaMs - availBack;
                pendingHoldRemainingMs += remHold;
                audioPlayer.pause();
                mainHandler.removeCallbacks(holdTickRunnable);
                if (!userPaused) {
                    mainHandler.postDelayed(holdTickRunnable, 200L);
                }
            }
        } else if (deltaMs < 0L) {
            // User wants commentary earlier (it fell behind video)
            long adv = -deltaMs;
            if (pendingHoldRemainingMs > 0L) {
                long absorb = Math.min(pendingHoldRemainingMs, adv);
                pendingHoldRemainingMs -= absorb;
                adv -= absorb;
                if (pendingHoldRemainingMs <= 0L && !userPaused) {
                    cancelHoldTick();
                    audioPlayer.play();
                }
            }
            if (adv > 0L) {
                long curAudio = audioPlayer.getCurrentPosition();
                long liveMax = getSeekableEndMs(audioPlayer);
                long availFwd = Math.max(0L, liveMax - curAudio);
                if (availFwd >= adv) {
                    audioPlayer.seekTo(curAudio + adv);
                } else {
                    if (availFwd > 400L) {
                        audioPlayer.seekTo(curAudio + availFwd);
                    }
                    long remOnVideo = adv - availFwd;
                    if (videoPlayer != null && remOnVideo > 0L) {
                        long vCur = videoPlayer.getCurrentPosition();
                        long vAvailBack = Math.max(0L, vCur - 500L);
                        if (vAvailBack > 400L) {
                            videoPlayer.seekTo(vCur - Math.min(vAvailBack, remOnVideo));
                        }
                    }
                }
            }
        }
        notifySyncState();
    }

    public void resetSyncOffset() {
        long cur = commentaryOffsetMs;
        if (cur != 0L) {
            adjustCommentaryDelayMs(-cur);
        }
    }

    public boolean togglePlayPause() {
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
        commentaryOffsetMs = 0L;
        pendingHoldRemainingMs = 0L;
        cancelHoldTick();
        if (currentVideoSource != null && currentAudioSource != null) {
            SyncPrefsStore.saveOffsetMs(context, currentVideoSource.id, currentAudioSource.id, 0L);
        }
        if (videoPlayer != null) {
            videoPlayer.seekToDefaultPosition();
            if (!userPaused) videoPlayer.play();
        }
        if (audioPlayer != null) {
            audioPlayer.seekToDefaultPosition();
            if (!userPaused) audioPlayer.play();
        }
        notifySyncState();
    }

    public void pauseForBackground() {
        if (pausedForBackground) return;
        pausedForBackground = true;
        cancelHoldTick();
        if (videoPlayer != null) videoPlayer.pause();
        if (audioPlayer != null) audioPlayer.pause();
    }

    public void resumeFromBackground() {
        if (!pausedForBackground) return;
        pausedForBackground = false;
        if (!userPaused) {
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

    public PlaybackStats getPlaybackStats() {
        int w = 0;
        int h = 0;
        float fps = 0f;
        String mime = "";
        int bitrateKbps = 0;
        int dropped = 0;
        if (videoPlayer != null) {
            Format vf = videoPlayer.getVideoFormat();
            if (vf != null) {
                w = Math.max(0, vf.width);
                h = Math.max(0, vf.height);
                fps = vf.frameRate > 0f ? vf.frameRate : 0f;
                mime = vf.sampleMimeType != null ? vf.sampleMimeType : "";
                if (vf.bitrate > 0) {
                    bitrateKbps = vf.bitrate / 1000;
                }
            }
            if (videoPlayer.getVideoDecoderCounters() != null) {
                dropped = videoPlayer.getVideoDecoderCounters().droppedBufferCount;
            }
        }
        float dispHz = framePacer != null ? framePacer.getReportedDisplayRefreshHz() : 60f;
        double hwMs = framePacer != null ? (framePacer.getMeasuredHwPeriodNs() / 1_000_000.0d) : -1d;
        boolean mismatch = framePacer != null && framePacer.isMismatchDetected();
        double phaseMs = framePacer != null ? (framePacer.getPhaseOffsetNs() / 1_000_000.0d) : 0d;
        return new PlaybackStats(
                w, h, fps, mime, bitrateKbps, dropped, rebufferCount,
                dispHz, hwMs, mismatch, phaseMs,
                proxyServer.getSessionStats(activeVideoProxyUrl),
                proxyServer.getSessionStats(activeAudioProxyUrl));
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
        loadStreams(currentVideoSource, currentAudioSource);
    }

    public void release() {
        generation++;
        cancelHoldTick();
        final String vUrl = activeVideoProxyUrl;
        final String aUrl = activeAudioProxyUrl;
        activeVideoProxyUrl = null;
        activeAudioProxyUrl = null;
        bgExecutor.execute(() -> {
            if (vUrl != null) proxyServer.unregisterSessionByUrl(vUrl);
            if (aUrl != null) proxyServer.unregisterSessionByUrl(aUrl);
        });
        bgExecutor.shutdown();

        if (videoPlayer != null) {
            videoPlayer.release();
            videoPlayer = null;
        }
        releaseAudioPlayerOnly();
    }

    private void ensureVideoPlayer() {
        if (videoPlayer != null) {
            return;
        }
        DefaultAllocator allocator = new DefaultAllocator(true, 64 * 1024);
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setAllocator(allocator)
                .setBufferDurationsMs(6000, 16000, 1200, 2400)
                .setTargetBufferBytes(24 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(5000, false)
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
                out.add(new SmoothVideoRenderer(
                        ctx,
                        getCodecAdapterFactory(),
                        mediaCodecSelector,
                        allowedVideoJoiningTimeMs,
                        enableDecoderFallback,
                        eventHandler,
                        eventListener,
                        15,
                        pacer));
            }
        }.setEnableDecoderFallback(true);

        videoPlayer = new ExoPlayer.Builder(context, rf)
                .setLoadControl(loadControl)
                .build();
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();
        // False handleAudioFocus prevents video track from stealing focus from commentary player
        videoPlayer.setAudioAttributes(attrs, false);
        if (targetSurfaceView != null) {
            videoPlayer.setVideoSurfaceView(targetSurfaceView);
        }
        videoPlayer.addListener(new Player.Listener() {
            @Override
            public void onRenderedFirstFrame() {
                Format vf = videoPlayer != null ? videoPlayer.getVideoFormat() : null;
                int w = vf != null ? vf.width : 0;
                int h = vf != null ? vf.height : 0;
                float fps = vf != null && vf.frameRate > 0f ? vf.frameRate : 0f;
                applySurfaceFrameRateHint(fps);
                if (callbacks != null) {
                    callbacks.onVideoFirstFrame(w, h, fps);
                }
            }

            @Override
            public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
                Format vf = videoPlayer != null ? videoPlayer.getVideoFormat() : null;
                float fps = vf != null && vf.frameRate > 0f ? vf.frameRate : 0f;
                applySurfaceFrameRateHint(fps);
                if (callbacks != null) {
                    callbacks.onVideoSizeChanged(videoSize.width, videoSize.height);
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    wasVideoReady = true;
                    if (callbacks != null) callbacks.onBufferingChanged(false);
                } else if (playbackState == Player.STATE_BUFFERING && wasVideoReady) {
                    rebufferCount++;
                    if (callbacks != null) callbacks.onBufferingChanged(true);
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        && videoPlayer != null) {
                    videoPlayer.seekToDefaultPosition();
                    videoPlayer.prepare();
                    if (!userPaused && !pausedForBackground) videoPlayer.play();
                    return;
                }
                if (callbacks != null) {
                    callbacks.onPlayerError(true, "Lỗi luồng Video: " + error.getMessage());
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
                .setTargetBufferBytes(4 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(5000, false)
                .build();

        audioPlayer = new ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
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
                if (playbackState == Player.STATE_READY && callbacks != null) {
                    callbacks.onCommentaryReady();
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        && audioPlayer != null) {
                    audioPlayer.seekToDefaultPosition();
                    audioPlayer.prepare();
                    if (!userPaused && !pausedForBackground) audioPlayer.play();
                    return;
                }
                if (callbacks != null) {
                    callbacks.onPlayerError(false, "Lỗi luồng BLV: " + error.getMessage());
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
                s.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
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

    private void cancelHoldTick() {
        mainHandler.removeCallbacks(holdTickRunnable);
    }

    private void notifySyncState() {
        if (callbacks != null) {
            callbacks.onSyncStateChanged(commentaryOffsetMs, pendingHoldRemainingMs, userPaused);
        }
    }
}
