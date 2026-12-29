package com.bongda.tv.ui;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.bongda.tv.R;
import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.MatchSessionCache;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;
import com.bongda.tv.player.DualSyncPlayerController;
import com.bongda.tv.player.MatchPrefsStore;
import com.bongda.tv.player.SyncPrefsStore;
import com.bongda.tv.player.VideoQualityPolicy;
import com.bongda.tv.proxy.LiveSyncHlsProxyServer;

import java.io.Serializable;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Cinema-grade football TV playback screen with dual independent Video + Vietnamese BLV sync,
 * visual offset meter, precision ±0.25s/±1s/±5s controls, live "Stats for Nerds" diagnostics,
 * aspect ratio toggle, custom dark TV stream/match switchers, auto-recovery & full lifecycle safety.
 */
public final class PlayerActivity extends AppCompatActivity {

    public static final String EXTRA_MATCH = "extra_match";

    private static final long HUD_AUTO_HIDE_MS = 9000L;
    private static final long TOAST_AUTO_HIDE_MS = 2600L;
    private static final long STATS_REFRESH_MS = 1000L;
    private static final long CLOCK_TICK_MS = 15_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final Map<ImageView, Integer> originalIconTints = new IdentityHashMap<>();
    private DohHttpClient httpClient;
    private LiveSyncHlsProxyServer proxyServer;
    private DualSyncPlayerController controller;

    private View playerRoot;
    private SurfaceView playerSurface;
    private View loadingBanner;
    private ProgressBar loadingSpinner;
    private TextView txtLoadingStatus;
    private LinearLayout errorActionsRow;
    private TextView btnErrorRetry;
    private TextView btnErrorSwitch;
    private LinearLayout statsPanel;
    private TextView txtStatsBody;
    private TextView txtSyncToast;
    private View hudOverlay;

    private View hudHealthDot;
    private LinearLayout hudBtnBack;
    private TextView hudMatchTitle;
    private TextView hudStreamSubtitle;
    private TextView hudTxtClock;
    private LinearLayout hudBtnQuality;
    private TextView hudTxtQuality;
    private LinearLayout hudBtnAspect;
    private TextView hudTxtAspect;
    private LinearLayout hudBtnStats;
    private LinearLayout hudBtnReload;

    private TextView hudSyncLabel;
    private View syncMeterTrack;
    private View syncMeterZeroTick;
    private View syncMeterThumb;
    private TextView hudBtnSyncM5;
    private TextView hudBtnSyncM1;
    private TextView hudBtnSyncM250;
    private TextView hudBtnSyncReset;
    private TextView hudBtnSyncP250;
    private TextView hudBtnSyncP1;
    private TextView hudBtnSyncP5;
    private LinearLayout hudBtnLiveEdge;
    private TextView hudTxtLiveEdge;

    private LinearLayout hudBtnPlayPause;
    private ImageView hudIconPlayPause;
    private TextView hudTxtPlayPause;
    private LinearLayout hudBtnPickVideo;
    private TextView hudTxtVideoPicker;
    private LinearLayout hudBtnPickBlv;
    private TextView hudTxtBlvPicker;
    private LinearLayout hudBtnStadiumVol;
    private TextView hudTxtStadiumVol;
    private LinearLayout hudBtnBlvVol;
    private TextView hudTxtBlvVol;
    private LinearLayout hudBtnSwitchMatch;
    private TextView hudTxtSwitchMatch;
    private TextView hudTxtHints;

    private final List<StreamSource> videoOptions = new ArrayList<>();
    private final List<StreamSource> commentaryOptions = new ArrayList<>();

    private FootballMatch activeMatch;
    private String screenTitle = "Bóng Đá TV";
    private int selectedVideoIndex = -1;
    private int selectedCommentaryIndex = -1;
    private int videoWidth = 16;
    private int videoHeight = 9;
    private float videoPixelRatio = 1.0f;
    private float reportedVideoFps = 0f;
    private int aspectMode = SyncPrefsStore.ASPECT_FIT;
    private boolean statsVisible = false;
    private boolean foreground = false;
    private int videoRetryCount = 0;
    private boolean retriedCurrentAudio = false;
    private long lastHoldRemainingMs = 0L;
    private final Set<Integer> failedVideoIndices = new HashSet<>();
    private final Set<Integer> failedCommentaryIndices = new HashSet<>();
    private Runnable pendingVideoRetryRunnable;
    private Runnable pendingAudioRetryRunnable;
    private boolean pendingVideoReloadOnResume = false;
    private boolean pendingAudioRetryOnResume = false;
    private Dialog activeDialog;

    private final Runnable hideHudRunnable = this::hideHud;
    private final Runnable clockTickRunnable = new Runnable() {
        @Override
        public void run() {
            updateHudClock();
            if (foreground) {
                mainHandler.postDelayed(this, CLOCK_TICK_MS);
            }
        }
    };
    private final Runnable hideToastRunnable = () -> {
        if (txtSyncToast != null) {
            txtSyncToast.setVisibility(View.GONE);
        }
    };
    private final Runnable statsTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!statsVisible || controller == null) return;
            renderStatsSnapshot();
            mainHandler.postDelayed(this, STATS_REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);

        bindViews();
        wireHudActions();

        aspectMode = SyncPrefsStore.getAspectMode(this);
        updateAspectLabel();

        httpClient = DohHttpClient.getShared();
        proxyServer = new LiveSyncHlsProxyServer(httpClient);
        controller = new DualSyncPlayerController(this, proxyServer, new PlayerCallbacksImpl());
        controller.attachSurfaceView(playerSurface);
        playerSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (controller != null) {
                    controller.onSurfaceRecreated();
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {}
        });
        updateQualityLabel();
        updateHudClock();

        playerRoot.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if ((right - left) != (oldRight - oldLeft)
                            || (bottom - top) != (oldBottom - oldTop)) {
                        applySurfaceAspectRatio();
                    }
                });
        syncMeterTrack.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> updateSyncMeter(controller.getCommentaryOffsetMs()));

        FootballMatch initial = readMatchFromIntent();
        if (initial != null) {
            loadMatch(initial);
        } else {
            showErrorState(getString(R.string.player_error_no_intent));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        FootballMatch m = readMatchFromIntent();
        if (m != null) {
            dismissActiveDialog();
            hideHud();
            loadMatch(m);
        }
    }

    @SuppressWarnings("deprecation")
    private FootballMatch readMatchFromIntent() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            return getIntent().getSerializableExtra(EXTRA_MATCH, FootballMatch.class);
        }
        Serializable matchSer = getIntent().getSerializableExtra(EXTRA_MATCH);
        return (matchSer instanceof FootballMatch) ? (FootballMatch) matchSer : null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        updateHudClock();
        mainHandler.removeCallbacks(clockTickRunnable);
        mainHandler.postDelayed(clockTickRunnable, CLOCK_TICK_MS);
        if (controller != null) {
            boolean snappedLive = controller.resumeFromBackground();
            if (snappedLive) {
                showQuickToast(getString(R.string.player_live_resumed));
            }
        }
        if (statsVisible) {
            mainHandler.removeCallbacks(statsTickRunnable);
            mainHandler.post(statsTickRunnable);
        }
        if (pendingVideoReloadOnResume) {
            pendingVideoReloadOnResume = false;
            scheduleVideoRetry(300L, () -> controller.reload());
        }
        if (pendingAudioRetryOnResume && selectedCommentaryIndex >= 0) {
            pendingAudioRetryOnResume = false;
            scheduleAudioRetry(300L, () -> {
                if (selectedCommentaryIndex >= 0) {
                    controller.reloadCommentaryOnly();
                }
            });
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        foreground = false;
        mainHandler.removeCallbacks(clockTickRunnable);
        mainHandler.removeCallbacks(hideHudRunnable);
        mainHandler.removeCallbacks(hideToastRunnable);
        mainHandler.removeCallbacks(statsTickRunnable);
        if (pendingVideoRetryRunnable != null) {
            pendingVideoReloadOnResume = true;
        }
        if (pendingAudioRetryRunnable != null) {
            pendingAudioRetryOnResume = true;
        }
        cancelPendingRetry();
        if (controller != null) {
            controller.pauseForBackground();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        dismissActiveDialog();
        mainHandler.removeCallbacksAndMessages(null);
        if (controller != null) {
            controller.release();
        }
        if (proxyServer != null) {
            proxyServer.stop();
        }
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            try {
                if (activeDialog.isShowing()) {
                    activeDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            activeDialog = null;
        }
    }

    private void bindViews() {
        playerRoot = findViewById(R.id.player_root);
        playerSurface = findViewById(R.id.player_surface);
        loadingBanner = findViewById(R.id.loading_banner);
        loadingSpinner = findViewById(R.id.loading_spinner);
        txtLoadingStatus = findViewById(R.id.txt_loading_status);
        errorActionsRow = findViewById(R.id.error_actions_row);
        btnErrorRetry = findViewById(R.id.btn_error_retry);
        btnErrorSwitch = findViewById(R.id.btn_error_switch);
        statsPanel = findViewById(R.id.stats_panel);
        txtStatsBody = findViewById(R.id.txt_stats_body);
        txtSyncToast = findViewById(R.id.txt_sync_toast);
        hudOverlay = findViewById(R.id.hud_overlay);

        hudHealthDot = findViewById(R.id.hud_health_dot);
        hudBtnBack = findViewById(R.id.hud_btn_back);
        hudMatchTitle = findViewById(R.id.hud_match_title);
        hudStreamSubtitle = findViewById(R.id.hud_stream_subtitle);
        hudTxtClock = findViewById(R.id.hud_txt_clock);
        hudBtnQuality = findViewById(R.id.hud_btn_quality);
        hudTxtQuality = findViewById(R.id.hud_txt_quality);
        hudBtnAspect = findViewById(R.id.hud_btn_aspect);
        hudTxtAspect = findViewById(R.id.hud_txt_aspect);
        hudBtnStats = findViewById(R.id.hud_btn_stats);
        hudBtnReload = findViewById(R.id.hud_btn_reload);

        hudSyncLabel = findViewById(R.id.hud_sync_label);
        syncMeterTrack = findViewById(R.id.sync_meter_track);
        syncMeterZeroTick = findViewById(R.id.sync_meter_zero_tick);
        syncMeterThumb = findViewById(R.id.sync_meter_thumb);
        hudBtnSyncM5 = findViewById(R.id.hud_btn_sync_m5);
        hudBtnSyncM1 = findViewById(R.id.hud_btn_sync_m1);
        hudBtnSyncM250 = findViewById(R.id.hud_btn_sync_m250);
        hudBtnSyncReset = findViewById(R.id.hud_btn_sync_reset);
        hudBtnSyncP250 = findViewById(R.id.hud_btn_sync_p250);
        hudBtnSyncP1 = findViewById(R.id.hud_btn_sync_p1);
        hudBtnSyncP5 = findViewById(R.id.hud_btn_sync_p5);
        hudBtnLiveEdge = findViewById(R.id.hud_btn_live_edge);
        hudTxtLiveEdge = findViewById(R.id.hud_txt_live_edge);

        hudBtnPlayPause = findViewById(R.id.hud_btn_play_pause);
        hudIconPlayPause = findViewById(R.id.hud_icon_play_pause);
        hudTxtPlayPause = findViewById(R.id.hud_txt_play_pause);
        hudBtnPickVideo = findViewById(R.id.hud_btn_pick_video);
        hudTxtVideoPicker = findViewById(R.id.hud_txt_video_picker);
        hudBtnPickBlv = findViewById(R.id.hud_btn_pick_blv);
        hudTxtBlvPicker = findViewById(R.id.hud_txt_blv_picker);
        hudBtnStadiumVol = findViewById(R.id.hud_btn_stadium_vol);
        hudTxtStadiumVol = findViewById(R.id.hud_txt_stadium_vol);
        hudBtnBlvVol = findViewById(R.id.hud_btn_blv_vol);
        hudTxtBlvVol = findViewById(R.id.hud_txt_blv_vol);
        hudBtnSwitchMatch = findViewById(R.id.hud_btn_switch_match);
        hudTxtSwitchMatch = findViewById(R.id.hud_txt_switch_match);
        hudTxtHints = findViewById(R.id.hud_txt_hints);
    }

    private void wireHudActions() {
        // Record semantic broadcast icon tints before focus listener modifies them
        recordIconTint(hudBtnPickVideo, ContextCompat.getColor(this, R.color.accent_sky));
        recordIconTint(hudBtnPickBlv, ContextCompat.getColor(this, R.color.accent_green));

        View[] focusTargets = {
                btnErrorRetry, btnErrorSwitch,
                hudBtnBack, hudBtnQuality, hudBtnAspect, hudBtnStats, hudBtnReload,
                hudBtnSyncM5, hudBtnSyncM1, hudBtnSyncM250, hudBtnSyncReset,
                hudBtnSyncP250, hudBtnSyncP1, hudBtnSyncP5, hudBtnLiveEdge,
                hudBtnPlayPause, hudBtnPickVideo, hudBtnPickBlv,
                hudBtnStadiumVol, hudBtnBlvVol, hudBtnSwitchMatch
        };
        for (View v : focusTargets) {
            attachFocusContrast(v);
        }

        btnErrorRetry.setOnClickListener(v -> {
            resetFailoverCounters();
            startCurrentPair();
        });
        btnErrorSwitch.setOnClickListener(v -> showVideoPickerDialog());

        hudBtnBack.setOnClickListener(v -> finish());
        hudBtnQuality.setOnClickListener(v -> {
            resetHudAutoHide();
            showQualityPickerDialog();
        });
        hudBtnAspect.setOnClickListener(v -> {
            resetHudAutoHide();
            aspectMode = (aspectMode + 1) % 3;
            SyncPrefsStore.setAspectMode(this, aspectMode);
            updateAspectLabel();
            applySurfaceAspectRatio();
            showQuickToast(getString(R.string.player_aspect_toast, hudTxtAspect.getText()));
        });
        hudBtnStats.setOnClickListener(v -> {
            resetHudAutoHide();
            toggleStatsPanel();
        });
        hudBtnReload.setOnClickListener(v -> {
            resetHudAutoHide();
            resetFailoverCounters();
            startCurrentPair();
        });

        hudBtnSyncM5.setOnClickListener(v -> adjustSyncWithFeedback(-5000L));
        hudBtnSyncM1.setOnClickListener(v -> adjustSyncWithFeedback(-1000L));
        hudBtnSyncM250.setOnClickListener(v -> adjustSyncWithFeedback(-250L));
        hudBtnSyncReset.setOnClickListener(v -> {
            resetHudAutoHide();
            if (isCurrentVod()) {
                showQuickToast(getString(R.string.player_vod_no_blv_sync_toast));
                return;
            }
            if (getSelectedCommentary() == null) {
                showQuickToast(getString(R.string.player_sync_orig_toast));
                return;
            }
            DualSyncPlayerController.SyncShiftPlan plan = controller.resetSyncOffset();
            showSyncShiftToast(plan, 0L, true);
        });
        hudBtnSyncP250.setOnClickListener(v -> adjustSyncWithFeedback(+250L));
        hudBtnSyncP1.setOnClickListener(v -> adjustSyncWithFeedback(+1000L));
        hudBtnSyncP5.setOnClickListener(v -> adjustSyncWithFeedback(+5000L));
        hudBtnLiveEdge.setOnClickListener(v -> {
            resetHudAutoHide();
            controller.seekToLiveEdge();
            showQuickToast(getString(isCurrentVod()
                    ? R.string.player_vod_restart_toast
                    : R.string.player_sync_live_toast));
        });

        hudBtnPlayPause.setOnClickListener(v -> {
            resetHudAutoHide();
            boolean paused = controller.togglePlayPause();
            showQuickToast(getString(paused
                    ? R.string.player_paused
                    : (isCurrentVod() ? R.string.player_playing_vod : R.string.player_playing)));
        });
        hudBtnPickVideo.setOnClickListener(v -> {
            resetHudAutoHide();
            showVideoPickerDialog();
        });
        hudBtnPickBlv.setOnClickListener(v -> {
            resetHudAutoHide();
            showCommentaryPickerDialog();
        });
        hudBtnStadiumVol.setOnClickListener(v -> {
            resetHudAutoHide();
            if (getSelectedCommentary() == null) {
                showQuickToast(getString(R.string.player_stadium_orig_toast));
                return;
            }
            controller.cycleStadiumVolume();
            updateHudLabels();
            showQuickToast(getString(R.string.player_stadium_vol_toast, controller.getStadiumVolumePercent()));
        });
        hudBtnBlvVol.setOnClickListener(v -> {
            resetHudAutoHide();
            if (getSelectedCommentary() == null) {
                showQuickToast(getString(R.string.player_blv_orig_toast));
                return;
            }
            controller.cycleCommentaryVolume();
            updateHudLabels();
            showQuickToast(getString(R.string.player_blv_vol_toast, controller.getCommentaryVolumePercent()));
        });
        hudBtnSwitchMatch.setOnClickListener(v -> {
            resetHudAutoHide();
            showQuickMatchSwitcherDialog();
        });
    }

    private void recordIconTint(ViewGroup container, int color) {
        if (container == null) return;
        for (int i = 0; i < container.getChildCount(); i++) {
            View child = container.getChildAt(i);
            if (child instanceof ImageView) {
                originalIconTints.put((ImageView) child, color);
            }
        }
    }

    private void updateHudClock() {
        if (hudTxtClock != null) {
            hudTxtClock.setText(clockFmt.format(new Date()));
        }
    }

    private void loadMatch(FootballMatch match) {
        this.activeMatch = match;
        this.videoWidth = 16;
        this.videoHeight = 9;
        this.videoPixelRatio = 1.0f;
        this.reportedVideoFps = 0f;
        cancelPendingRetry();
        MatchPrefsStore.setLastWatchedMatchId(this, match.id);
        resetFailoverCounters();

        Map<String, StreamSource> dedupVid = new LinkedHashMap<>();
        Map<String, StreamSource> dedupBlv = new LinkedHashMap<>();

        screenTitle = match.getTitle();
        if (!match.scoreText.isEmpty()) {
            screenTitle = screenTitle + "  (" + match.scoreText + ")";
        }
        if (match.live && !match.statusLabel.isEmpty()) {
            screenTitle = screenTitle + " · " + match.statusLabel;
        }

        for (StreamSource v : match.videoSources) {
            if (v != null && !v.url.isEmpty()) {
                dedupVid.putIfAbsent(v.url, v);
            }
        }
        for (StreamSource c : match.commentarySources) {
            if (c != null && !c.url.isEmpty()) {
                dedupVid.putIfAbsent(c.url, c);
                dedupBlv.putIfAbsent(c.url, c);
            }
        }

        videoOptions.clear();
        videoOptions.addAll(dedupVid.values());
        commentaryOptions.clear();
        commentaryOptions.addAll(dedupBlv.values());

        selectedVideoIndex = pickBestVideoIndex(
                videoOptions,
                controller != null ? controller.getDeviceCapabilities() : null,
                controller != null ? controller.getMaxQualityMode() : VideoQualityPolicy.MODE_AUTO);
        boolean hasDedicatedVideo = shouldAutoPairCommentary(match);
        selectedCommentaryIndex = hasDedicatedVideo
                ? pickBestCommentaryIndex(commentaryOptions, getSelectedVideo())
                : -1;
        hudMatchTitle.setText(screenTitle);
        startCurrentPair();
    }

    private void cancelPendingRetry() {
        cancelVideoRetry();
        cancelAudioRetry();
    }

    private void cancelVideoRetry() {
        if (pendingVideoRetryRunnable != null) {
            mainHandler.removeCallbacks(pendingVideoRetryRunnable);
            pendingVideoRetryRunnable = null;
        }
    }

    private void cancelAudioRetry() {
        if (pendingAudioRetryRunnable != null) {
            mainHandler.removeCallbacks(pendingAudioRetryRunnable);
            pendingAudioRetryRunnable = null;
        }
    }

    private void scheduleVideoRetry(long delayMs, Runnable action) {
        cancelVideoRetry();
        pendingVideoReloadOnResume = false;
        pendingVideoRetryRunnable = () -> {
            pendingVideoRetryRunnable = null;
            if (!isFinishing() && !isDestroyed()) {
                action.run();
            }
        };
        mainHandler.postDelayed(pendingVideoRetryRunnable, delayMs);
    }

    private void scheduleAudioRetry(long delayMs, Runnable action) {
        cancelAudioRetry();
        pendingAudioRetryOnResume = false;
        pendingAudioRetryRunnable = () -> {
            pendingAudioRetryRunnable = null;
            if (!isFinishing() && !isDestroyed()) {
                action.run();
            }
        };
        mainHandler.postDelayed(pendingAudioRetryRunnable, delayMs);
    }

    private void resetFailoverCounters() {
        cancelPendingRetry();
        pendingVideoReloadOnResume = false;
        pendingAudioRetryOnResume = false;
        videoRetryCount = 0;
        retriedCurrentAudio = false;
        failedVideoIndices.clear();
        failedCommentaryIndices.clear();
    }

    private int pickNextPlayableVideoIndex(int currentIndex) {
        int n = videoOptions.size();
        if (n <= 1) return -1;
        for (int step = 1; step < n; step++) {
            int idx = (currentIndex + step) % n;
            if (!failedVideoIndices.contains(idx) && videoOptions.get(idx).isPlayableHls()) {
                return idx;
            }
        }
        return -1;
    }

    private int pickNextPlayableCommentaryIndex(int currentIndex, StreamSource activeVideo) {
        int n = commentaryOptions.size();
        if (n == 0) return -1;
        int start = currentIndex < 0 ? 0 : currentIndex + 1;
        for (int step = 0; step < n; step++) {
            int idx = (start + step) % n;
            if (idx == currentIndex || failedCommentaryIndices.contains(idx)) continue;
            StreamSource cand = commentaryOptions.get(idx);
            if (cand.isPlayableHls() && (activeVideo == null || !cand.url.equals(activeVideo.url))) {
                return idx;
            }
        }
        return -1;
    }

    static int pickBestVideoIndex(
            List<StreamSource> options,
            VideoQualityPolicy.DeviceVideoCapabilities caps,
            int maxQualityMode) {
        if (options == null || options.isEmpty()) {
            return -1;
        }
        VideoQualityPolicy.DeviceVideoCapabilities effectiveCaps =
                caps != null ? caps : VideoQualityPolicy.DeviceVideoCapabilities.conservativeDefault();
        int maxH = effectiveCaps.effectiveMaxHeight(maxQualityMode);
        int maxTier = maxH >= VideoQualityPolicy.MODE_4K ? 4
                : (maxH >= 1440 ? 3 : (maxH >= VideoQualityPolicy.MODE_1080P ? 2 : 1));
        boolean prefer50Over60For4k = effectiveCaps.supports4k50 && !effectiveCaps.supports4k60;

        int bestIdx = -1;
        int bestTier = -1;
        int bestFpsRank = -1;
        float bestFps = -1f;

        int fbIdx = -1;
        int fbTier = Integer.MAX_VALUE;
        int fbFpsRank = -1;
        float fbFps = -1f;

        for (int i = 0; i < options.size(); i++) {
            StreamSource s = options.get(i);
            if (s == null || !s.isPlayableHls()) {
                continue;
            }
            int tier = VideoQualityPolicy.inferQualityTierScore(s.qualityLabel, s.label, s.url);
            float fps = VideoQualityPolicy.inferFpsHint(
                    s.fpsHint > 0f ? s.fpsHint : 0f,
                    (s.qualityLabel != null ? s.qualityLabel : "") + " " + (s.label != null ? s.label : ""),
                    s.url);
            int fpsRank = (tier == 4 && prefer50Over60For4k)
                    ? ((fps > 0f && fps <= 51f) ? 2 : (fps <= 0f ? 1 : 0))
                    : 0;
            if (tier <= maxTier) {
                if (bestIdx < 0
                        || tier > bestTier
                        || (tier == bestTier && fpsRank > bestFpsRank)
                        || (tier == bestTier && fpsRank == bestFpsRank && fps > bestFps)) {
                    bestIdx = i;
                    bestTier = tier;
                    bestFpsRank = fpsRank;
                    bestFps = fps;
                }
            } else {
                // Fallback only if every playable URL exceeds device/user cap: prefer lowest tier above cap
                if (fbIdx < 0
                        || tier < fbTier
                        || (tier == fbTier && fpsRank > fbFpsRank)
                        || (tier == fbTier && fpsRank == fbFpsRank && fps > fbFps)) {
                    fbIdx = i;
                    fbTier = tier;
                    fbFpsRank = fpsRank;
                    fbFps = fps;
                }
            }
        }
        if (bestIdx >= 0) {
            return bestIdx;
        }
        if (fbIdx >= 0) {
            return fbIdx;
        }
        return 0;
    }

    static boolean shouldAutoPairCommentary(FootballMatch match) {
        return match != null && match.getBestVideoSource() != null;
    }

    static int pickBestCommentaryIndex(List<StreamSource> options, StreamSource activeVideo) {
        if (options == null || options.isEmpty()) {
            return -1;
        }
        String activeUrl = (activeVideo != null && activeVideo.url != null) ? activeVideo.url : "";
        int firstVnAny = -1;
        int firstHlsAny = -1;
        for (int i = 0; i < options.size(); i++) {
            StreamSource s = options.get(i);
            if (s == null || !s.isPlayableHls()) {
                continue;
            }
            if (!activeUrl.isEmpty() && activeUrl.equals(s.url)) {
                continue;
            }
            if (s.vietnameseCommentator && s.streamLive) {
                return i;
            }
            if (s.vietnameseCommentator && firstVnAny < 0) {
                firstVnAny = i;
            }
            if (firstHlsAny < 0) {
                firstHlsAny = i;
            }
        }
        return firstVnAny >= 0 ? firstVnAny : firstHlsAny;
    }

    private StreamSource getSelectedVideo() {
        return (selectedVideoIndex >= 0 && selectedVideoIndex < videoOptions.size())
                ? videoOptions.get(selectedVideoIndex)
                : null;
    }

    private StreamSource getSelectedCommentary() {
        if (selectedCommentaryIndex < 0 || selectedCommentaryIndex >= commentaryOptions.size()) {
            return null;
        }
        StreamSource v = getSelectedVideo();
        StreamSource c = commentaryOptions.get(selectedCommentaryIndex);
        if (v != null && c.url.equals(v.url)) {
            return null;
        }
        return c;
    }

    private void startCurrentPair() {
        cancelPendingRetry();
        StreamSource vid = getSelectedVideo();
        StreamSource blv = getSelectedCommentary();
        if (vid == null) {
            showErrorState(getString(R.string.player_error_no_stream));
            return;
        }
        if (!vid.isPlayableHls()) {
            showErrorState(getString(R.string.player_error_flv_unsupported));
            return;
        }
        showLoadingState(blv != null
                ? getString(R.string.player_connecting_dual, vid.label, blv.label)
                : getString(R.string.player_connecting_single, vid.label));
        controller.loadStreams(vid, blv);
        updateQualityLabel();
        updateHudLabels();
    }

    private void showLoadingState(String message) {
        loadingSpinner.setVisibility(View.VISIBLE);
        errorActionsRow.setVisibility(View.GONE);
        txtLoadingStatus.setText(message);
        loadingBanner.setVisibility(View.VISIBLE);
    }

    private void showErrorState(String message) {
        hideHud();
        if (hudOverlay.getVisibility() == View.VISIBLE) {
            hudOverlay.animate().withEndAction(null).cancel();
            hudOverlay.setVisibility(View.GONE);
            hudOverlay.setAlpha(1f);
        }
        dismissActiveDialog();
        loadingSpinner.setVisibility(View.GONE);
        txtLoadingStatus.setText(message);
        errorActionsRow.setVisibility(View.VISIBLE);
        loadingBanner.setVisibility(View.VISIBLE);
        btnErrorRetry.post(() -> btnErrorRetry.requestFocus());
    }

    private void toggleStatsPanel() {
        statsVisible = !statsVisible;
        statsPanel.setVisibility(statsVisible ? View.VISIBLE : View.GONE);
        mainHandler.removeCallbacks(statsTickRunnable);
        if (statsVisible) {
            mainHandler.post(statsTickRunnable);
        }
    }

    private void renderStatsSnapshot() {
        DualSyncPlayerController.PlaybackStats s = controller.getPlaybackStats();
        StringBuilder sb = new StringBuilder();
        String badge = VideoQualityPolicy.formatResolutionBadge(s.width, s.height, s.fps, s.colorRange);
        sb.append(String.format(Locale.US, "VIDEO : %dx%d @ %.1f fps", s.width, s.height, s.fps));
        if (!badge.isEmpty()) {
            sb.append(" · ").append(badge);
        }
        sb.append('\n');
        if (!s.videoMime.isEmpty()) {
            sb.append("VCODEC: ").append(s.videoMime.replace("video/", "").toUpperCase(Locale.US));
            if (s.bitrateKbps > 0) sb.append(" · ").append(s.bitrateKbps).append(" kbps");
            sb.append('\n');
        }
        if (!s.decoderName.isEmpty()) {
            sb.append("DECODE: ").append(s.decoderName).append('\n');
        }
        if (!s.deviceCapSummary.isEmpty()) {
            sb.append("CAPS  : ").append(s.deviceCapSummary).append('\n');
        }
        if (!s.audioMime.isEmpty()) {
            sb.append("ACODEC: ").append(s.audioMime.replace("audio/", "").toUpperCase(Locale.US));
            if (s.audioBitrateKbps > 0) sb.append(" · ").append(s.audioBitrateKbps).append(" kbps");
            sb.append('\n');
        }
        sb.append(String.format(Locale.US, "AHEAD : V %.1fs · A %.1fs\n",
                s.videoBufferAheadMs / 1000.0d, s.audioBufferAheadMs / 1000.0d));
        sb.append(String.format(Locale.US, "LIVE  : lag %.1fs · sync %+.2fs\n",
                s.liveEdgeLagMs / 1000.0d, s.commentaryOffsetMs / 1000.0d));
        sb.append(String.format(Locale.US, "PANEL : %.1f Hz (HW: %s)\n",
                s.displayHz,
                s.hwPeriodMs > 0 ? String.format(Locale.US, "%.2f ms", s.hwPeriodMs) : "..."));
        sb.append(String.format(Locale.US, "PACER : %s · %+.1f ms\n",
                s.vsyncMismatch ? "BÙ LỆCH" : "KHỚP",
                s.phaseOffsetMs));
        sb.append(String.format(Locale.US, "DROP  : %d khung · Rebuf: %d\n",
                s.droppedFrames, s.rebufferCount));
        if (s.videoProxy != null) {
            sb.append(String.format(Locale.US, "V-BUF : %d/%d seg · %.1f MB · HTTP %d · %dms%s\n",
                    s.videoProxy.bufferedSegments,
                    s.videoProxy.maxWindowSegments,
                    s.videoProxy.cachedBytes / (1024.0 * 1024.0),
                    s.videoProxy.lastHttpCode,
                    s.videoProxy.lastLatencyMs,
                    s.videoProxy.consecutiveErrors > 0 ? (" · E" + s.videoProxy.consecutiveErrors) : ""));
        }
        if (s.audioProxy != null) {
            sb.append(String.format(Locale.US, "%s: %d/%d seg · %.1f MB · HTTP %d · %s%s",
                    s.audioProxyIsDemuxed ? "A-DMX " : "A-BUF ",
                    s.audioProxy.bufferedSegments,
                    s.audioProxy.maxWindowSegments,
                    s.audioProxy.cachedBytes / (1024.0 * 1024.0),
                    s.audioProxy.lastHttpCode,
                    s.audioProxy.repackMode,
                    s.audioProxy.consecutiveErrors > 0 ? (" · E" + s.audioProxy.consecutiveErrors) : ""));
        } else {
            sb.append("A-BUF : Native audio");
        }
        txtStatsBody.setText(sb.toString());
    }

    static final int QUALITY_LABEL_AUTO = 0;
    static final int QUALITY_LABEL_4K = 1;
    static final int QUALITY_LABEL_1080P = 2;
    static final int QUALITY_LABEL_720P = 3;
    static final int QUALITY_LABEL_1080P_FALLBACK = 4;

    static int resolveQualityLabelKey(int maxQualityMode, boolean autoFallbackTo1080p) {
        if (autoFallbackTo1080p) {
            return QUALITY_LABEL_1080P_FALLBACK;
        }
        switch (maxQualityMode) {
            case VideoQualityPolicy.MODE_4K:
                return QUALITY_LABEL_4K;
            case VideoQualityPolicy.MODE_1080P:
                return QUALITY_LABEL_1080P;
            case VideoQualityPolicy.MODE_720P:
                return QUALITY_LABEL_720P;
            default:
                return QUALITY_LABEL_AUTO;
        }
    }

    private void updateQualityLabel() {
        if (hudTxtQuality == null || hudBtnQuality == null || controller == null) return;
        int key = resolveQualityLabelKey(
                controller.getMaxQualityMode(), controller.isAutoFallbackTo1080p());
        int resId;
        switch (key) {
            case QUALITY_LABEL_1080P_FALLBACK:
                resId = R.string.btn_quality_1080p_fallback;
                break;
            case QUALITY_LABEL_4K:
                resId = R.string.btn_quality_4k;
                break;
            case QUALITY_LABEL_1080P:
                resId = R.string.btn_quality_1080p;
                break;
            case QUALITY_LABEL_720P:
                resId = R.string.btn_quality_720p;
                break;
            default:
                resId = R.string.btn_quality_auto;
                break;
        }
        hudTxtQuality.setText(resId);
        hudBtnQuality.setContentDescription(
                key == QUALITY_LABEL_1080P_FALLBACK
                        ? getString(R.string.cd_hud_quality_fallback)
                        : getString(R.string.cd_hud_quality, getString(resId)));
    }

    private void showQualityPickerDialog() {
        if (controller == null) return;
        int curMode = controller.getMaxQualityMode();
        boolean fallbackActive = controller.isAutoFallbackTo1080p();
        String capsSummary = controller.getDeviceCapabilities().summarize();
        List<PickerEntry> entries = new ArrayList<>(4);
        int[] modes = {
                VideoQualityPolicy.MODE_AUTO,
                VideoQualityPolicy.MODE_4K,
                VideoQualityPolicy.MODE_1080P,
                VideoQualityPolicy.MODE_720P
        };
        entries.add(new PickerEntry(
                getString(R.string.picker_quality_auto),
                getString(R.string.picker_badge_auto),
                !fallbackActive && curMode == VideoQualityPolicy.MODE_AUTO));
        entries.add(new PickerEntry(
                getString(R.string.picker_quality_4k),
                getString(R.string.picker_badge_uhd),
                !fallbackActive && curMode == VideoQualityPolicy.MODE_4K));
        entries.add(new PickerEntry(
                getString(R.string.picker_quality_1080p),
                getString(fallbackActive
                        ? R.string.picker_badge_fallback
                        : R.string.picker_badge_fhd),
                fallbackActive || curMode == VideoQualityPolicy.MODE_1080P));
        entries.add(new PickerEntry(
                getString(R.string.picker_quality_720p),
                getString(R.string.picker_badge_hd),
                !fallbackActive && curMode == VideoQualityPolicy.MODE_720P));
        String title = fallbackActive
                ? getString(R.string.picker_quality_title_fallback, capsSummary)
                : getString(R.string.picker_quality_title, capsSummary);
        showCustomPickerDialog(
                title,
                entries,
                which -> {
                    int next = modes[which];
                    controller.setMaxQualityMode(next);
                    updateQualityLabel();
                    showQuickToast(getString(R.string.player_quality_toast, hudTxtQuality.getText()));
                });
    }

    private void applyOptimalDisplayMode(int width, int height, float fps) {
        if (width <= 0 || height <= 0 || fps <= 1f || getWindow() == null) {
            return;
        }
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display def = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (def == null) return;
            Display.Mode[] rawModes = def.getSupportedModes();
            if (rawModes == null || rawModes.length <= 1) return;
            List<VideoQualityPolicy.DisplayModeSpec> specs = new ArrayList<>(rawModes.length);
            for (Display.Mode m : rawModes) {
                specs.add(new VideoQualityPolicy.DisplayModeSpec(
                        m.getModeId(),
                        m.getPhysicalWidth(),
                        m.getPhysicalHeight(),
                        m.getRefreshRate()));
            }
            int currentId = def.getMode() != null ? def.getMode().getModeId() : 0;
            int targetId = VideoQualityPolicy.computeBestDisplayModeId(specs, width, height, fps, currentId);
            if (targetId != 0 && targetId != currentId) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.preferredDisplayModeId = targetId;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateAspectLabel() {
        switch (aspectMode) {
            case SyncPrefsStore.ASPECT_FILL:
                hudTxtAspect.setText(R.string.btn_aspect_fill);
                break;
            case SyncPrefsStore.ASPECT_ZOOM:
                hudTxtAspect.setText(R.string.btn_aspect_zoom);
                break;
            default:
                hudTxtAspect.setText(R.string.btn_aspect_fit);
                break;
        }
        hudBtnAspect.setContentDescription(getString(R.string.cd_hud_aspect, hudTxtAspect.getText()));
    }

    private void updateHudLabels() {
        StreamSource vid = getSelectedVideo();
        StreamSource blv = getSelectedCommentary();
        String vidName = vid != null ? vid.label : getString(R.string.btn_pick_video_default);
        String resTag = "";
        if (videoWidth > 16 && videoHeight > 9) {
            String colorRange = controller != null ? controller.getPlaybackStats().colorRange : "";
            resTag = VideoQualityPolicy.formatResolutionBadge(
                    videoWidth, videoHeight, reportedVideoFps, colorRange);
        } else if (vid != null) {
            resTag = vid.qualityLabel;
            if (reportedVideoFps > 1f) {
                resTag = resTag + String.format(Locale.US, " @ %.0ffps", reportedVideoFps);
            }
        }
        String vidWithRes = resTag.isEmpty() ? vidName : (vidName + " [" + resTag + "]");

        if (blv != null) {
            hudStreamSubtitle.setText(getString(R.string.player_subtitle_dual, vidWithRes, blv.label));
            hudTxtBlvPicker.setText(getString(R.string.player_blv_btn, blv.label));
            hudBtnPickBlv.setContentDescription(getString(R.string.cd_hud_pick_blv, blv.label));
            hudTxtStadiumVol.setText(getString(R.string.player_vol_stadium_fmt, controller.getStadiumVolumePercent()));
            hudBtnStadiumVol.setContentDescription(
                    getString(R.string.cd_hud_stadium_vol, controller.getStadiumVolumePercent()));
            hudTxtBlvVol.setText(getString(R.string.player_vol_blv_fmt, controller.getCommentaryVolumePercent()));
            hudBtnBlvVol.setContentDescription(
                    getString(R.string.cd_hud_blv_vol, controller.getCommentaryVolumePercent()));
        } else {
            hudStreamSubtitle.setText(getString(R.string.player_subtitle_single, vidWithRes));
            int blvRes = vid != null && vid.vietnameseCommentator
                    ? R.string.player_blv_builtin
                    : R.string.player_blv_stadium;
            hudTxtBlvPicker.setText(blvRes);
            hudBtnPickBlv.setContentDescription(getString(R.string.cd_hud_pick_blv, getString(blvRes)));
            hudTxtStadiumVol.setText(R.string.player_vol_stadium_full);
            hudBtnStadiumVol.setContentDescription(getString(R.string.cd_hud_stadium_vol_full));
            hudTxtBlvVol.setText(R.string.player_vol_blv_orig);
            hudBtnBlvVol.setContentDescription(getString(R.string.cd_hud_blv_vol_orig));
        }
        hudTxtVideoPicker.setText(getString(R.string.player_video_btn, vidName));
        hudBtnPickVideo.setContentDescription(getString(R.string.cd_hud_pick_video, vidName));

        boolean ended = controller.isVideoEnded();
        boolean paused = controller.isUserPaused();
        hudIconPlayPause.setImageResource((paused || ended) ? R.drawable.ic_play : R.drawable.ic_pause);
        if (ended) {
            hudTxtPlayPause.setText(R.string.btn_replay);
            hudBtnPlayPause.setContentDescription(getString(R.string.cd_hud_replay));
        } else {
            hudTxtPlayPause.setText(paused ? R.string.btn_resume : R.string.btn_pause);
            hudBtnPlayPause.setContentDescription(getString(paused ? R.string.cd_hud_play : R.string.cd_hud_pause));
        }

        boolean vod = isCurrentVod();
        hudTxtLiveEdge.setText(vod ? R.string.btn_restart_vod : R.string.btn_live_edge);
        hudBtnLiveEdge.setContentDescription(
                getString(vod ? R.string.cd_hud_restart_vod : R.string.cd_hud_live_edge));
        hudTxtSwitchMatch.setText(R.string.btn_switch_match);
        hudBtnSwitchMatch.setContentDescription(getString(R.string.cd_hud_switch_match));
        hudTxtHints.setText(vod ? R.string.label_hud_hints_vod : R.string.label_hud_hints);

        long offMs = controller.getCommentaryOffsetMs();
        hudSyncLabel.setText(formatHudSyncLabel(offMs, lastHoldRemainingMs));
        updateSyncMeter(offMs);
    }

    private void updateSyncMeter(long offsetMs) {
        int trackW = syncMeterTrack.getWidth();
        if (trackW <= 0) return;
        float zeroFrac = 30_000f / 90_000f; // -30s .. 0 .. +60s
        syncMeterZeroTick.setTranslationX(trackW * zeroFrac);
        float frac = (Math.max(-30_000L, Math.min(60_000L, offsetMs)) + 30_000f) / 90_000f;
        int thumbW = syncMeterThumb.getWidth() > 0 ? syncMeterThumb.getWidth() : dp(14);
        float tx = Math.max(0f, Math.min(trackW - thumbW, (trackW * frac) - (thumbW / 2f)));
        syncMeterThumb.setTranslationX(tx);
    }

    private String formatHudSyncLabel(long offsetMs, long holdRemainingMs) {
        if (isCurrentVod() && getSelectedCommentary() == null) {
            return getString(R.string.label_vod_sync_disabled);
        }
        return formatSyncLabel(offsetMs, holdRemainingMs);
    }

    private String formatSyncLabel(long offsetMs, long holdRemainingMs) {
        double sec = offsetMs / 1000.0d;
        String base;
        if (offsetMs == 0L) {
            base = getString(R.string.label_sync_zero);
        } else if (offsetMs > 0L) {
            base = getString(R.string.player_sync_late, sec);
        } else {
            base = getString(R.string.player_sync_early, sec);
        }
        if (holdRemainingMs > 300L) {
            base = getString(R.string.player_sync_hold_suffix, base, holdRemainingMs / 1000.0d);
        }
        return base;
    }

    static final int SYNC_TOAST_RESET = 0;
    static final int SYNC_TOAST_LIMIT = 1;
    static final int SYNC_TOAST_BUFFER_LIMITED = 2;
    static final int SYNC_TOAST_HOLD = 3;
    static final int SYNC_TOAST_LATER = 4;
    static final int SYNC_TOAST_EARLIER = 5;

    static int classifySyncToast(
            DualSyncPlayerController.SyncShiftPlan plan, long deltaMs, boolean isReset) {
        if (plan == null) {
            return SYNC_TOAST_RESET;
        }
        if (plan.atClampLimit) {
            return SYNC_TOAST_LIMIT;
        }
        if (plan.bufferLimited) {
            return SYNC_TOAST_BUFFER_LIMITED;
        }
        if (plan.addedHoldMs > 300L) {
            return SYNC_TOAST_HOLD;
        }
        if (isReset) {
            return SYNC_TOAST_RESET;
        }
        return deltaMs > 0 ? SYNC_TOAST_LATER : SYNC_TOAST_EARLIER;
    }

    static boolean shouldHandleBufferingEvent(boolean errorActionsVisible) {
        return !errorActionsVisible;
    }

    private void showSyncShiftToast(
            DualSyncPlayerController.SyncShiftPlan plan, long deltaMs, boolean isReset) {
        double totalSec = plan.newOffsetMs / 1000.0d;
        switch (classifySyncToast(plan, deltaMs, isReset)) {
            case SYNC_TOAST_LIMIT:
                showQuickToast(getString(R.string.player_sync_limit_toast, totalSec));
                break;
            case SYNC_TOAST_BUFFER_LIMITED:
                showQuickToast(getString(R.string.player_sync_buffer_limited_toast, totalSec));
                break;
            case SYNC_TOAST_HOLD:
                showQuickToast(getString(
                        R.string.player_sync_later_hold_toast, totalSec, plan.addedHoldMs / 1000.0d));
                break;
            case SYNC_TOAST_LATER:
                showQuickToast(getString(R.string.player_sync_later_toast, totalSec));
                break;
            case SYNC_TOAST_EARLIER:
                showQuickToast(getString(R.string.player_sync_earlier_toast, totalSec));
                break;
            default:
                showQuickToast(getString(R.string.player_sync_reset_toast));
                break;
        }
    }

    static final long VOD_SEEK_STEP_MS = 10_000L;
    static final long VOD_SEEK_COARSE_MS = 30_000L;

    static long resolveKeyActionDeltaMs(boolean showcaseVod, boolean coarse, boolean forward) {
        long mag = showcaseVod
                ? (coarse ? VOD_SEEK_COARSE_MS : VOD_SEEK_STEP_MS)
                : (coarse ? 5000L : 1000L);
        return forward ? mag : -mag;
    }

    private void adjustSyncWithFeedback(long deltaMs) {
        resetHudAutoHide();
        if (isCurrentVod()) {
            showQuickToast(getString(R.string.player_vod_no_blv_sync_toast));
            return;
        }
        if (getSelectedCommentary() == null) {
            showQuickToast(getString(R.string.player_sync_orig_toast));
            return;
        }
        DualSyncPlayerController.SyncShiftPlan plan = controller.adjustCommentaryDelayMs(deltaMs);
        showSyncShiftToast(plan, deltaMs, false);
    }

    private void seekVodWithFeedback(long deltaMs) {
        resetHudAutoHide();
        long targetMs = controller.seekVodBy(deltaMs);
        if (targetMs < 0L) {
            showQuickToast(getString(R.string.player_vod_seek_not_ready_toast));
            return;
        }
        if (controller.isVideoEnded()) {
            showQuickToast(getString(R.string.player_vod_ended_toast));
            return;
        }
        updateHudLabels();
        long absSec = Math.max(1L, Math.abs(deltaMs) / 1000L);
        String dir = getString(
                deltaMs >= 0L ? R.string.player_vod_seek_fwd : R.string.player_vod_seek_back,
                absSec);
        String pos = DualSyncPlayerController.formatPlaybackTimeMs(targetMs);
        long durMs = controller.getCurrentDurationMs();
        if (durMs > 0L) {
            showQuickToast(getString(
                    R.string.player_vod_seek_pos_dur_toast,
                    dir, pos, DualSyncPlayerController.formatPlaybackTimeMs(durMs)));
        } else {
            showQuickToast(getString(R.string.player_vod_seek_pos_toast, dir, pos));
        }
    }

    private void showQuickToast(String msg) {
        txtSyncToast.setText(msg);
        txtSyncToast.setVisibility(View.VISIBLE);
        mainHandler.removeCallbacks(hideToastRunnable);
        mainHandler.postDelayed(hideToastRunnable, TOAST_AUTO_HIDE_MS);
    }

    static boolean shouldAnimateHud(boolean animatorsEnabled) {
        return animatorsEnabled;
    }

    private static boolean areAnimatorsEnabled() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled();
    }

    private void showHud() {
        hudOverlay.animate().withEndAction(null).cancel();
        hudOverlay.setVisibility(View.VISIBLE);
        if (!shouldAnimateHud(areAnimatorsEnabled())) {
            hudOverlay.setAlpha(1f);
        } else if (hudOverlay.getAlpha() < 0.99f) {
            hudOverlay.animate().alpha(1f).setDuration(180L).withEndAction(null).start();
        } else {
            hudOverlay.setAlpha(1f);
        }
        updateHudLabels();
        hudBtnPlayPause.requestFocus();
        resetHudAutoHide();
    }

    private void hideHud() {
        mainHandler.removeCallbacks(hideHudRunnable);
        hudOverlay.animate().withEndAction(null).cancel();
        if (hudOverlay.getVisibility() == View.VISIBLE) {
            if (!shouldAnimateHud(areAnimatorsEnabled())) {
                hudOverlay.setVisibility(View.GONE);
                hudOverlay.setAlpha(1f);
            } else {
                hudOverlay.animate().alpha(0f).setDuration(150L).withEndAction(() -> {
                    hudOverlay.setVisibility(View.GONE);
                    hudOverlay.setAlpha(1f);
                }).start();
            }
        }
        playerRoot.requestFocus();
    }

    private void resetHudAutoHide() {
        mainHandler.removeCallbacks(hideHudRunnable);
        if (hudOverlay.getVisibility() == View.VISIBLE) {
            mainHandler.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_MS);
        }
    }

    private void attachFocusContrast(View target) {
        if (target == null) return;
        target.setOnFocusChangeListener((v, hasFocus) -> {
            int fg = ContextCompat.getColor(
                    this, hasFocus ? R.color.on_accent_green : R.color.text_primary);
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(fg);
            } else if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View child = g.getChildAt(i);
                    if (child instanceof TextView) {
                        TextView tv = (TextView) child;
                        if (tv.getId() == R.id.picker_item_badge) {
                            // Keep badge pill's own dark-surface semantic text color for WCAG contrast
                            continue;
                        }
                        if (!hasFocus && tv == hudTxtQuality) {
                            tv.setTextColor(ContextCompat.getColor(this, R.color.accent_gold));
                        } else {
                            tv.setTextColor(fg);
                        }
                    } else if (child instanceof ImageView) {
                        ImageView iv = (ImageView) child;
                        if (hasFocus) {
                            iv.setColorFilter(fg);
                        } else {
                            Integer origTint = originalIconTints.get(iv);
                            if (origTint != null) {
                                iv.setColorFilter(origTint);
                            } else {
                                iv.clearColorFilter();
                            }
                        }
                    }
                }
            }
            if (hasFocus) {
                resetHudAutoHide();
            }
        });
    }

    static List<Integer> filterSelectableVideoIndices(List<StreamSource> options) {
        List<Integer> hls = new ArrayList<>();
        List<Integer> all = new ArrayList<>();
        if (options == null) {
            return hls;
        }
        for (int i = 0; i < options.size(); i++) {
            StreamSource s = options.get(i);
            if (s == null || s.url == null || s.url.isEmpty()) {
                continue;
            }
            all.add(i);
            if (s.isPlayableHls()) {
                hls.add(i);
            }
        }
        return !hls.isEmpty() ? hls : all;
    }

    private void showVideoPickerDialog() {
        List<Integer> selectableIndices = filterSelectableVideoIndices(videoOptions);
        if (selectableIndices.isEmpty()) {
            showQuickToast(getString(R.string.player_no_other_video));
            return;
        }
        List<PickerEntry> entries = new ArrayList<>();
        for (int idx : selectableIndices) {
            StreamSource s = videoOptions.get(idx);
            String badge = idx == selectedVideoIndex ? getString(R.string.picker_badge_playing)
                    : (!s.qualityLabel.isEmpty() ? s.qualityLabel : s.kind);
            entries.add(new PickerEntry(s.label, badge, idx == selectedVideoIndex));
        }
        showCustomPickerDialog(getString(R.string.picker_video_title), entries, which -> {
            selectedVideoIndex = selectableIndices.get(which);
            resetFailoverCounters();
            StreamSource pickedVid = videoOptions.get(selectedVideoIndex);
            StreamSource curBlv = (selectedCommentaryIndex >= 0 && selectedCommentaryIndex < commentaryOptions.size())
                    ? commentaryOptions.get(selectedCommentaryIndex)
                    : null;
            if (pickedVid.vietnameseCommentator
                    || (curBlv != null && curBlv.url.equals(pickedVid.url))) {
                selectedCommentaryIndex = -1;
            }
            startCurrentPair();
        });
    }

    static List<Integer> filterSelectableCommentaryIndices(
            List<StreamSource> options, StreamSource activeVideo) {
        List<Integer> result = new ArrayList<>();
        if (options == null) {
            return result;
        }
        String activeUrl = (activeVideo != null && activeVideo.url != null) ? activeVideo.url : "";
        for (int i = 0; i < options.size(); i++) {
            StreamSource s = options.get(i);
            if (s == null || s.url == null || s.url.isEmpty() || !s.isPlayableHls()) {
                continue;
            }
            if (!activeUrl.isEmpty() && activeUrl.equals(s.url)) {
                continue;
            }
            result.add(i);
        }
        return result;
    }

    private void showCommentaryPickerDialog() {
        StreamSource activeVid = getSelectedVideo();
        List<Integer> selectableIndices = filterSelectableCommentaryIndices(commentaryOptions, activeVid);
        boolean offSelected = selectedCommentaryIndex == -1
                || !selectableIndices.contains(selectedCommentaryIndex);
        List<PickerEntry> entries = new ArrayList<>();
        entries.add(new PickerEntry(
                getString(R.string.picker_blv_off),
                getString(offSelected
                        ? R.string.picker_badge_selected
                        : R.string.picker_badge_orig),
                offSelected));
        for (int idx : selectableIndices) {
            StreamSource s = commentaryOptions.get(idx);
            String badge = getString(idx == selectedCommentaryIndex
                    ? R.string.picker_badge_selected
                    : R.string.picker_badge_blv);
            entries.add(new PickerEntry(s.label, badge, idx == selectedCommentaryIndex));
        }
        showCustomPickerDialog(getString(R.string.picker_blv_title), entries, which -> {
            cancelAudioRetry();
            pendingAudioRetryOnResume = false;
            selectedCommentaryIndex = which == 0 ? -1 : selectableIndices.get(which - 1);
            failedCommentaryIndices.clear();
            retriedCurrentAudio = false;
            StreamSource picked = getSelectedCommentary();
            controller.switchCommentaryOnly(picked);
            updateHudLabels();
            showQuickToast(picked != null
                    ? getString(R.string.player_blv_switching, picked.label)
                    : getString(R.string.player_blv_off_seamless));
        });
    }

    private boolean isCurrentVod() {
        return controller != null && controller.isCurrentStreamVod();
    }

    private void showQuickMatchSwitcherDialog() {
        List<FootballMatch> playable = MatchSessionCache.getPlayableMatches();
        if (playable.isEmpty()) {
            showQuickToast(getString(R.string.player_no_other_match));
            return;
        }
        List<PickerEntry> entries = new ArrayList<>();
        for (FootballMatch m : playable) {
            boolean cur = activeMatch != null && activeMatch.id.equals(m.id);
            String badge;
            if (cur) {
                badge = getString(R.string.picker_badge_watching);
            } else if (m.live) {
                String scoreOrLive = m.scoreText.isEmpty() ? getString(R.string.label_live_short) : m.scoreText;
                badge = m.hasDualSyncStreams() ? (scoreOrLive + " · DUAL") : scoreOrLive;
            } else {
                badge = getString(R.string.picker_badge_upcoming);
            }
            entries.add(new PickerEntry(m.getTitle() + " · " + m.leagueName, badge, cur));
        }
        showCustomPickerDialog(
                getString(R.string.picker_match_title),
                entries,
                which -> {
                    FootballMatch next = playable.get(which);
                    if (activeMatch == null || !activeMatch.id.equals(next.id)) {
                        loadMatch(next);
                    }
                });
    }

    private static final class PickerEntry {
        final String title;
        final String badge;
        final boolean selected;

        PickerEntry(String title, String badge, boolean selected) {
            this.title = title;
            this.badge = badge;
            this.selected = selected;
        }
    }

    private interface OnPickListener {
        void onPick(int index);
    }

    private void showCustomPickerDialog(String titleText, List<PickerEntry> entries, OnPickListener onPick) {
        dismissActiveDialog();
        Dialog dlg = new Dialog(this);
        activeDialog = dlg;
        dlg.setOnDismissListener(d -> {
            if (activeDialog == d) {
                activeDialog = null;
            }
        });
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundResource(R.drawable.bg_dialog_surface);
        int pad = dp(20);
        container.setPadding(pad, pad, pad, pad);
        container.setMinimumWidth(dp(520));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        title.setTextSize(17f);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setPadding(dp(4), 0, dp(4), dp(12));
        container.addView(title);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        LayoutInflater inflater = LayoutInflater.from(this);
        View firstFocus = null;
        for (int i = 0; i < entries.size(); i++) {
            final int idx = i;
            PickerEntry e = entries.get(i);
            View row = inflater.inflate(R.layout.item_picker_option, list, false);
            TextView tvTitle = row.findViewById(R.id.picker_item_title);
            TextView tvBadge = row.findViewById(R.id.picker_item_badge);
            tvTitle.setText(e.title);
            if (!e.badge.isEmpty()) {
                tvBadge.setText(e.badge);
                tvBadge.setVisibility(View.VISIBLE);
                if (e.selected) {
                    tvBadge.setBackgroundResource(R.drawable.bg_badge_blv);
                    tvBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
                }
            }
            attachFocusContrast(row);
            row.setOnClickListener(v -> {
                dlg.dismiss();
                onPick.onPick(idx);
            });
            list.addView(row);
            if (e.selected || firstFocus == null) {
                firstFocus = row;
            }
        }
        scroll.addView(list);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        container.addView(scroll, scrollLp);

        dlg.setContentView(container);
        dlg.show();
        if (dlg.getWindow() != null) {
            int maxH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.72f);
            dlg.getWindow().setLayout(dp(540), Math.min(ViewGroup.LayoutParams.WRAP_CONTENT, maxH));
        }
        if (firstFocus != null) {
            firstFocus.post(firstFocus::requestFocus);
        }
    }

    private void applySurfaceAspectRatio() {
        int rootW = playerRoot.getWidth();
        int rootH = playerRoot.getHeight();
        if (rootW <= 0 || rootH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            return;
        }
        int targetW = rootW;
        int targetH = rootH;
        if (aspectMode == SyncPrefsStore.ASPECT_FIT) {
            double rootRatio = (double) rootW / (double) rootH;
            double videoRatio = ((double) videoWidth * videoPixelRatio) / (double) videoHeight;
            if (videoRatio > rootRatio) {
                targetW = rootW;
                targetH = (int) Math.round(rootW / videoRatio);
            } else {
                targetH = rootH;
                targetW = (int) Math.round(rootH * videoRatio);
            }
        } else if (aspectMode == SyncPrefsStore.ASPECT_ZOOM) {
            double rootRatio = (double) rootW / (double) rootH;
            double videoRatio = ((double) videoWidth * videoPixelRatio) / (double) videoHeight;
            if (videoRatio > rootRatio) {
                targetH = rootH;
                targetW = (int) Math.round(rootH * videoRatio);
            } else {
                targetW = rootW;
                targetH = (int) Math.round(rootW / videoRatio);
            }
        }
        ViewGroup.LayoutParams lp = playerSurface.getLayoutParams();
        if (lp != null && (lp.width != targetW || lp.height != targetH)) {
            lp.width = targetW;
            lp.height = targetH;
            playerSurface.setLayoutParams(lp);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event);
        }
        int code = event.getKeyCode();
        boolean hudVisible = hudOverlay.getVisibility() == View.VISIBLE;

        if (hudVisible) {
            resetHudAutoHide();
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) {
                hideHud();
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        if (errorActionsRow.getVisibility() == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK) {
                finish();
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
            boolean vod = isCurrentVod();
            long deltaMs = resolveKeyActionDeltaMs(vod, false, false);
            if (vod) seekVodWithFeedback(deltaMs);
            else adjustSyncWithFeedback(deltaMs);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            boolean vod = isCurrentVod();
            long deltaMs = resolveKeyActionDeltaMs(vod, false, true);
            if (vod) seekVodWithFeedback(deltaMs);
            else adjustSyncWithFeedback(deltaMs);
            return true;
        }
        if (code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP
                || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            boolean vod = isCurrentVod();
            long deltaMs = resolveKeyActionDeltaMs(vod, true, true);
            if (vod) seekVodWithFeedback(deltaMs);
            else adjustSyncWithFeedback(deltaMs);
            return true;
        }
        if (code == KeyEvent.KEYCODE_CHANNEL_DOWN || code == KeyEvent.KEYCODE_PAGE_DOWN
                || code == KeyEvent.KEYCODE_MEDIA_REWIND) {
            boolean vod = isCurrentVod();
            long deltaMs = resolveKeyActionDeltaMs(vod, true, false);
            if (vod) seekVodWithFeedback(deltaMs);
            else adjustSyncWithFeedback(deltaMs);
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
            controller.setPaused(false);
            showQuickToast(getString(isCurrentVod()
                    ? R.string.player_playing_vod
                    : R.string.player_playing));
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (controller.isVideoEnded()) {
                showQuickToast(getString(R.string.player_vod_ended_toast));
                return true;
            }
            controller.setPaused(true);
            showQuickToast(getString(R.string.player_paused));
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT) {
            zapAdjacentMatch(+1);
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            zapAdjacentMatch(-1);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_SPACE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            boolean paused = controller.togglePlayPause();
            showQuickToast(getString(paused
                    ? R.string.player_paused
                    : (isCurrentVod() ? R.string.player_playing_vod : R.string.player_playing)));
            return true;
        }
        if (code == KeyEvent.KEYCODE_INFO) {
            toggleStatsPanel();
            showHud();
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP
                || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_MENU) {
            showHud();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (statsVisible) {
                toggleStatsPanel();
                return true;
            }
            finish();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void zapAdjacentMatch(int delta) {
        List<FootballMatch> playable = MatchSessionCache.getPlayableMatches();
        if (playable.size() <= 1) {
            showQuickToast(getString(R.string.player_no_other_match));
            return;
        }
        int curIdx = -1;
        if (activeMatch != null) {
            for (int i = 0; i < playable.size(); i++) {
                if (activeMatch.id.equals(playable.get(i).id)) {
                    curIdx = i;
                    break;
                }
            }
        }
        int nextIdx = (curIdx + delta + playable.size()) % playable.size();
        FootballMatch next = playable.get(nextIdx);
        showQuickToast(getString(R.string.player_zap_match, next.getTitle()));
        loadMatch(next);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private final class PlayerCallbacksImpl implements DualSyncPlayerController.Callbacks {

        @Override
        public void onVideoFirstFrame(int width, int height, float fps) {
            loadingBanner.setVisibility(View.GONE);
            errorActionsRow.setVisibility(View.GONE);
            hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_ok);
            if (width > 0 && height > 0) {
                videoWidth = width;
                videoHeight = height;
                applySurfaceAspectRatio();
            }
            if (fps > 1f) {
                reportedVideoFps = fps;
            }
            applyOptimalDisplayMode(videoWidth, videoHeight, reportedVideoFps);
            cancelVideoRetry();
            pendingVideoReloadOnResume = false;
            videoRetryCount = 0;
            failedVideoIndices.clear();
            updateHudLabels();
        }

        @Override
        public void onVideoSizeChanged(int width, int height) {
            onVideoSizeChanged(width, height, 1.0f);
        }

        @Override
        public void onVideoSizeChanged(int width, int height, float pixelWidthHeightRatio) {
            if (width > 0 && height > 0) {
                videoWidth = width;
                videoHeight = height;
                videoPixelRatio = pixelWidthHeightRatio > 0f ? pixelWidthHeightRatio : 1.0f;
                applySurfaceAspectRatio();
                applyOptimalDisplayMode(videoWidth, videoHeight, reportedVideoFps);
                updateHudLabels();
            }
        }

        @Override
        public void onQualityFallbackTo1080p() {
            updateQualityLabel();
            updateHudLabels();
            showQuickToast(getString(R.string.player_quality_fallback_1080p));
        }

        @Override
        public void onCommentaryReady() {
            cancelAudioRetry();
            pendingAudioRetryOnResume = false;
            if (selectedCommentaryIndex >= 0) {
                failedCommentaryIndices.remove(selectedCommentaryIndex);
            }
            retriedCurrentAudio = false;
            showQuickToast(getString(R.string.player_blv_ready));
        }

        @Override
        public void onBufferingChanged(boolean isBuffering) {
            if (!shouldHandleBufferingEvent(errorActionsRow.getVisibility() == View.VISIBLE)) {
                return;
            }
            if (isBuffering) {
                showLoadingState(getString(R.string.player_rebuffering));
                hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_live);
            } else {
                loadingBanner.setVisibility(View.GONE);
                hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_ok);
            }
        }

        @Override
        public void onPlaybackEnded() {
            loadingBanner.setVisibility(View.GONE);
            updateHudLabels();
            showQuickToast(getString(R.string.player_vod_ended_toast));
        }

        @Override
        public void onSyncStateChanged(long offsetMs, long holdRemainingMs, boolean pausedByUser) {
            lastHoldRemainingMs = Math.max(0L, holdRemainingMs);
            hudSyncLabel.setText(formatHudSyncLabel(offsetMs, lastHoldRemainingMs));
            updateSyncMeter(offsetMs);
            boolean ended = controller.isVideoEnded();
            hudIconPlayPause.setImageResource((pausedByUser || ended) ? R.drawable.ic_play : R.drawable.ic_pause);
            if (ended) {
                hudTxtPlayPause.setText(R.string.btn_replay);
                hudBtnPlayPause.setContentDescription(getString(R.string.cd_hud_replay));
            } else {
                hudTxtPlayPause.setText(pausedByUser ? R.string.btn_resume : R.string.btn_pause);
                hudBtnPlayPause.setContentDescription(
                        getString(pausedByUser ? R.string.cd_hud_play : R.string.cd_hud_pause));
            }
        }

        @Override
        public void onPlayerError(boolean isVideo, String message) {
            if (isVideo) {
                hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_live);
                if (videoRetryCount < 2) {
                    long delayMs = videoRetryCount == 0 ? 1200L : 2500L;
                    videoRetryCount++;
                    showLoadingState(getString(R.string.player_reconnecting));
                    scheduleVideoRetry(delayMs, () -> controller.reload());
                    return;
                }
                failedVideoIndices.add(selectedVideoIndex);
                int nextVidIdx = pickNextPlayableVideoIndex(selectedVideoIndex);
                if (nextVidIdx >= 0) {
                    videoRetryCount = 0;
                    selectedVideoIndex = nextVidIdx;
                    StreamSource nextVid = videoOptions.get(selectedVideoIndex);
                    StreamSource curBlv = (selectedCommentaryIndex >= 0
                            && selectedCommentaryIndex < commentaryOptions.size())
                            ? commentaryOptions.get(selectedCommentaryIndex)
                            : null;
                    if (nextVid.vietnameseCommentator
                            || (curBlv != null && curBlv.url.equals(nextVid.url))) {
                        selectedCommentaryIndex = -1;
                    }
                    showQuickToast(getString(R.string.player_video_failover, nextVid.label));
                    startCurrentPair();
                    return;
                }
                showErrorState(message != null ? message : getString(R.string.player_error_video_fallback));
            } else {
                if (errorActionsRow.getVisibility() == View.VISIBLE) {
                    return;
                }
                if (!retriedCurrentAudio && selectedCommentaryIndex >= 0) {
                    retriedCurrentAudio = true;
                    showQuickToast(getString(R.string.player_blv_retry));
                    scheduleAudioRetry(1200L, () -> {
                        if (selectedCommentaryIndex >= 0) {
                            controller.reloadCommentaryOnly();
                        }
                    });
                    return;
                }
                if (selectedCommentaryIndex >= 0) {
                    failedCommentaryIndices.add(selectedCommentaryIndex);
                }
                StreamSource vid = getSelectedVideo();
                int nextIdx = pickNextPlayableCommentaryIndex(selectedCommentaryIndex, vid);
                if (nextIdx >= 0) {
                    retriedCurrentAudio = false;
                    selectedCommentaryIndex = nextIdx;
                    StreamSource nextBlv = commentaryOptions.get(nextIdx);
                    showQuickToast(getString(R.string.player_blv_failover));
                    controller.switchCommentaryOnly(nextBlv);
                    updateHudLabels();
                    return;
                }
                showQuickToast(getString(R.string.player_blv_fallback_orig));
                selectedCommentaryIndex = -1;
                retriedCurrentAudio = false;
                controller.switchCommentaryOnly(null);
                updateHudLabels();
            }
        }
    }
}
