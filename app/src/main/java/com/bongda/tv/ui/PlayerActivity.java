package com.bongda.tv.ui;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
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
import com.bongda.tv.proxy.LiveSyncHlsProxyServer;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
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

    private final List<StreamSource> videoOptions = new ArrayList<>();
    private final List<StreamSource> commentaryOptions = new ArrayList<>();

    private FootballMatch activeMatch;
    private String screenTitle = "Bóng Đá TV";
    private int selectedVideoIndex = -1;
    private int selectedCommentaryIndex = -1;
    private int videoWidth = 16;
    private int videoHeight = 9;
    private float reportedVideoFps = 0f;
    private int aspectMode = SyncPrefsStore.ASPECT_FIT;
    private boolean statsVisible = false;
    private int videoFailoverCount = 0;
    private int audioFailoverCount = 0;
    private boolean retriedCurrentVideo = false;

    private final Runnable hideHudRunnable = this::hideHud;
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

        httpClient = new DohHttpClient();
        proxyServer = new LiveSyncHlsProxyServer(httpClient);
        controller = new DualSyncPlayerController(this, proxyServer, new PlayerCallbacksImpl());
        controller.attachSurfaceView(playerSurface);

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
            showErrorState("Không nhận được dữ liệu trận đấu.");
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
        if (controller != null) {
            controller.resumeFromBackground();
        }
        if (statsVisible) {
            mainHandler.removeCallbacks(statsTickRunnable);
            mainHandler.post(statsTickRunnable);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        mainHandler.removeCallbacks(hideHudRunnable);
        mainHandler.removeCallbacks(hideToastRunnable);
        mainHandler.removeCallbacks(statsTickRunnable);
        if (controller != null) {
            controller.pauseForBackground();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        if (controller != null) {
            controller.release();
        }
        if (proxyServer != null) {
            proxyServer.stop();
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
    }

    private void wireHudActions() {
        View[] focusTargets = {
                btnErrorRetry, btnErrorSwitch,
                hudBtnBack, hudBtnAspect, hudBtnStats, hudBtnReload,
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
        hudBtnAspect.setOnClickListener(v -> {
            resetHudAutoHide();
            aspectMode = (aspectMode + 1) % 3;
            SyncPrefsStore.setAspectMode(this, aspectMode);
            updateAspectLabel();
            applySurfaceAspectRatio();
            showQuickToast("Tỷ lệ màn hình: " + hudTxtAspect.getText());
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
            if (getSelectedCommentary() == null) {
                showQuickToast("Luồng đang đồng bộ gốc sẵn");
                return;
            }
            controller.resetSyncOffset();
            showQuickToast("Đã đặt lại đồng bộ BLV: 0s");
        });
        hudBtnSyncP250.setOnClickListener(v -> adjustSyncWithFeedback(+250L));
        hudBtnSyncP1.setOnClickListener(v -> adjustSyncWithFeedback(+1000L));
        hudBtnSyncP5.setOnClickListener(v -> adjustSyncWithFeedback(+5000L));
        hudBtnLiveEdge.setOnClickListener(v -> {
            resetHudAutoHide();
            controller.seekToLiveEdge();
            showQuickToast("Đã bắt kịp thời điểm LIVE mới nhất");
        });

        hudBtnPlayPause.setOnClickListener(v -> {
            resetHudAutoHide();
            boolean paused = controller.togglePlayPause();
            showQuickToast(paused ? "Đã tạm dừng" : "Đang phát trực tiếp");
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
                showQuickToast("Đang phát âm thanh gốc của luồng (100%)");
                return;
            }
            controller.cycleStadiumVolume();
            updateHudLabels();
            showQuickToast("Tiếng sân gốc: " + controller.getStadiumVolumePercent() + "%");
        });
        hudBtnBlvVol.setOnClickListener(v -> {
            resetHudAutoHide();
            if (getSelectedCommentary() == null) {
                showQuickToast("Luồng gốc không có kênh BLV tách riêng");
                return;
            }
            controller.cycleCommentaryVolume();
            updateHudLabels();
            showQuickToast("Tiếng BLV: " + controller.getCommentaryVolumePercent() + "%");
        });
        hudBtnSwitchMatch.setOnClickListener(v -> {
            resetHudAutoHide();
            showQuickMatchSwitcherDialog();
        });
    }

    private void loadMatch(FootballMatch match) {
        this.activeMatch = match;
        this.videoWidth = 16;
        this.videoHeight = 9;
        this.reportedVideoFps = 0f;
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

        selectedVideoIndex = pickBestVideoIndex();
        boolean hasDedicatedVideo = !match.videoSources.isEmpty();
        selectedCommentaryIndex = hasDedicatedVideo ? pickBestCommentaryIndex() : -1;
        hudMatchTitle.setText(screenTitle);
        startCurrentPair();
    }

    private void resetFailoverCounters() {
        videoFailoverCount = 0;
        audioFailoverCount = 0;
        retriedCurrentVideo = false;
    }

    private int pickBestVideoIndex() {
        for (int i = 0; i < videoOptions.size(); i++) {
            if (videoOptions.get(i).isPlayableHls()) {
                return i;
            }
        }
        return videoOptions.isEmpty() ? -1 : 0;
    }

    private int pickBestCommentaryIndex() {
        StreamSource vid = getSelectedVideo();
        for (int i = 0; i < commentaryOptions.size(); i++) {
            StreamSource s = commentaryOptions.get(i);
            if (s.isPlayableHls() && (vid == null || !s.url.equals(vid.url))) {
                return i;
            }
        }
        return -1;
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
        StreamSource vid = getSelectedVideo();
        StreamSource blv = getSelectedCommentary();
        if (vid == null) {
            showErrorState("Trận đấu hiện chưa có luồng phát khả dụng.");
            return;
        }
        showLoadingState(blv != null
                ? ("Đang kết nối " + vid.label + " + " + blv.label + "...")
                : ("Đang kết nối " + vid.label + "..."));
        updateHudLabels();
        controller.loadStreams(vid, blv);
    }

    private void showLoadingState(String message) {
        loadingSpinner.setVisibility(View.VISIBLE);
        errorActionsRow.setVisibility(View.GONE);
        txtLoadingStatus.setText(message);
        loadingBanner.setVisibility(View.VISIBLE);
    }

    private void showErrorState(String message) {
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
        sb.append(String.format(Locale.US, "VIDEO : %dx%d @ %.1f fps\n", s.width, s.height, s.fps));
        if (!s.videoMime.isEmpty()) {
            sb.append("CODEC : ").append(s.videoMime.replace("video/", "").toUpperCase(Locale.US));
            if (s.bitrateKbps > 0) sb.append(" · ").append(s.bitrateKbps).append(" kbps");
            sb.append('\n');
        }
        sb.append(String.format(Locale.US, "PANEL : %.1f Hz (HW: %s)\n",
                s.displayHz,
                s.hwPeriodMs > 0 ? String.format(Locale.US, "%.2f ms", s.hwPeriodMs) : "Đo..."));
        sb.append(String.format(Locale.US, "PACER : %s · Phase %+.1f ms\n",
                s.vsyncMismatch ? "LỆCH TẦN SỐ (BÙ)" : "KHỚP MƯỢT",
                s.phaseOffsetMs));
        sb.append(String.format(Locale.US, "DROP  : %d khung · Rebuf: %d\n",
                s.droppedFrames, s.rebufferCount));
        if (s.videoProxy != null) {
            sb.append(String.format(Locale.US, "V-BUF : %d/%d seg · %.1f MB · %dms\n",
                    s.videoProxy.bufferedSegments,
                    s.videoProxy.maxWindowSegments,
                    s.videoProxy.cachedBytes / (1024.0 * 1024.0),
                    s.videoProxy.lastLatencyMs));
        }
        if (s.audioProxy != null) {
            sb.append(String.format(Locale.US, "A-BUF : %d/%d seg · %.1f MB · %s",
                    s.audioProxy.bufferedSegments,
                    s.audioProxy.maxWindowSegments,
                    s.audioProxy.cachedBytes / (1024.0 * 1024.0),
                    s.audioProxy.repackMode));
        } else {
            sb.append("A-BUF : Native audio (tích hợp)");
        }
        txtStatsBody.setText(sb.toString());
    }

    private void updateAspectLabel() {
        switch (aspectMode) {
            case SyncPrefsStore.ASPECT_FILL:
                hudTxtAspect.setText("Lấp đầy");
                break;
            case SyncPrefsStore.ASPECT_ZOOM:
                hudTxtAspect.setText("Phóng to");
                break;
            default:
                hudTxtAspect.setText("Vừa khung");
                break;
        }
    }

    private void updateHudLabels() {
        StreamSource vid = getSelectedVideo();
        StreamSource blv = getSelectedCommentary();
        String vidName = vid != null ? vid.label : "Chưa chọn";
        String resTag = (videoWidth > 16 && videoHeight > 9)
                ? String.format(Locale.US, "%dx%d", videoWidth, videoHeight)
                : (vid != null ? vid.qualityLabel : "");
        if (reportedVideoFps > 1f) {
            resTag = resTag + String.format(Locale.US, " @ %.0ffps", reportedVideoFps);
        }

        if (blv != null) {
            hudStreamSubtitle.setText("Hình: " + vidName + (resTag.isEmpty() ? "" : " [" + resTag + "]")
                    + "  ·  BLV ghép: " + blv.label);
            hudTxtBlvPicker.setText("BLV: " + blv.label);
            hudTxtStadiumVol.setText("Sân: " + controller.getStadiumVolumePercent() + "%");
            hudTxtBlvVol.setText("BLV: " + controller.getCommentaryVolumePercent() + "%");
        } else {
            hudStreamSubtitle.setText("Đang phát: " + vidName + (resTag.isEmpty() ? "" : " [" + resTag + "]")
                    + "  ·  Âm thanh tích hợp");
            hudTxtBlvPicker.setText(vid != null && vid.vietnameseCommentator
                    ? "BLV: Có sẵn"
                    : "BLV: Tiếng sân");
            hudTxtStadiumVol.setText("Sân: 100%");
            hudTxtBlvVol.setText("BLV: Gốc");
        }
        hudTxtVideoPicker.setText("Hình: " + vidName);

        boolean paused = controller.isUserPaused();
        hudIconPlayPause.setImageResource(paused ? R.drawable.ic_play : R.drawable.ic_pause);
        hudTxtPlayPause.setText(paused ? "Tiếp tục" : "Tạm dừng");

        long offMs = controller.getCommentaryOffsetMs();
        hudSyncLabel.setText(formatSyncLabel(offMs, 0L));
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

    private static String formatSyncLabel(long offsetMs, long holdRemainingMs) {
        double sec = offsetMs / 1000.0d;
        String base;
        if (offsetMs == 0L) {
            base = "Đồng bộ BLV: 0.00s";
        } else if (offsetMs > 0L) {
            base = String.format(Locale.US, "BLV trễ +%.2fs", sec);
        } else {
            base = String.format(Locale.US, "BLV sớm %.2fs", sec);
        }
        if (holdRemainingMs > 300L) {
            base = base + String.format(Locale.US, " (đợi %.1fs)", holdRemainingMs / 1000.0d);
        }
        return base;
    }

    private void adjustSyncWithFeedback(long deltaMs) {
        resetHudAutoHide();
        if (getSelectedCommentary() == null) {
            showQuickToast("Luồng gốc đã đồng bộ Hình + BLV sẵn");
            return;
        }
        controller.adjustCommentaryDelayMs(deltaMs);
        long total = controller.getCommentaryOffsetMs();
        String dir = deltaMs > 0
                ? String.format(Locale.US, "BLV lùi (%+.2fs)", total / 1000.0d)
                : String.format(Locale.US, "BLV nhanh (%+.2fs)", total / 1000.0d);
        showQuickToast(dir);
    }

    private void showQuickToast(String msg) {
        txtSyncToast.setText(msg);
        txtSyncToast.setVisibility(View.VISIBLE);
        mainHandler.removeCallbacks(hideToastRunnable);
        mainHandler.postDelayed(hideToastRunnable, TOAST_AUTO_HIDE_MS);
    }

    private void showHud() {
        if (hudOverlay.getVisibility() != View.VISIBLE) {
            hudOverlay.setAlpha(0f);
            hudOverlay.setVisibility(View.VISIBLE);
            hudOverlay.animate().alpha(1f).setDuration(180L).start();
        }
        updateHudLabels();
        hudBtnPlayPause.requestFocus();
        resetHudAutoHide();
    }

    private void hideHud() {
        mainHandler.removeCallbacks(hideHudRunnable);
        if (hudOverlay.getVisibility() == View.VISIBLE) {
            hudOverlay.animate().alpha(0f).setDuration(150L).withEndAction(() -> {
                hudOverlay.setVisibility(View.GONE);
                hudOverlay.setAlpha(1f);
            }).start();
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
                        ((TextView) child).setTextColor(fg);
                    } else if (child instanceof ImageView) {
                        ((ImageView) child).setColorFilter(fg);
                    }
                }
            }
            if (hasFocus) {
                resetHudAutoHide();
            }
        });
    }

    private void showVideoPickerDialog() {
        if (videoOptions.isEmpty()) {
            showQuickToast("Không có luồng hình nào khác.");
            return;
        }
        List<PickerEntry> entries = new ArrayList<>();
        for (int i = 0; i < videoOptions.size(); i++) {
            StreamSource s = videoOptions.get(i);
            String badge = i == selectedVideoIndex ? "ĐANG PHÁT"
                    : (!s.qualityLabel.isEmpty() ? s.qualityLabel : s.kind);
            entries.add(new PickerEntry(s.label, badge, i == selectedVideoIndex));
        }
        showCustomPickerDialog("Chọn luồng hình HD", entries, which -> {
            selectedVideoIndex = which;
            resetFailoverCounters();
            if (videoOptions.get(which).vietnameseCommentator) {
                selectedCommentaryIndex = -1;
            }
            startCurrentPair();
        });
    }

    private void showCommentaryPickerDialog() {
        List<PickerEntry> entries = new ArrayList<>();
        entries.add(new PickerEntry(
                "Tắt BLV ghép riêng (dùng âm thanh luồng chính)",
                selectedCommentaryIndex == -1 ? "ĐANG CHỌN" : "GỐC",
                selectedCommentaryIndex == -1));
        for (int i = 0; i < commentaryOptions.size(); i++) {
            StreamSource s = commentaryOptions.get(i);
            String badge = i == selectedCommentaryIndex ? "ĐANG CHỌN" : "BLV VN";
            entries.add(new PickerEntry(s.label, badge, i == selectedCommentaryIndex));
        }
        showCustomPickerDialog("Chọn BLV Tiếng Việt", entries, which -> {
            selectedCommentaryIndex = which - 1;
            audioFailoverCount = 0;
            startCurrentPair();
        });
    }

    private void showQuickMatchSwitcherDialog() {
        List<FootballMatch> playable = MatchSessionCache.getPlayableMatches();
        if (playable.isEmpty()) {
            showQuickToast("Không có trận đấu khác đang có luồng phát.");
            return;
        }
        List<PickerEntry> entries = new ArrayList<>();
        for (FootballMatch m : playable) {
            boolean cur = activeMatch != null && activeMatch.id.equals(m.id);
            String badge = cur ? "ĐANG XEM" : (m.live ? (m.scoreText.isEmpty() ? "LIVE" : m.scoreText) : "SẮP ĐÁ");
            entries.add(new PickerEntry(m.getTitle() + " · " + m.leagueName, badge, cur));
        }
        showCustomPickerDialog("Chuyển nhanh trận đấu", entries, which -> {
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
        Dialog dlg = new Dialog(this);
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
            double videoRatio = (double) videoWidth / (double) videoHeight;
            if (videoRatio > rootRatio) {
                targetW = rootW;
                targetH = (int) Math.round(rootW / videoRatio);
            } else {
                targetH = rootH;
                targetW = (int) Math.round(rootH * videoRatio);
            }
        } else if (aspectMode == SyncPrefsStore.ASPECT_ZOOM) {
            double rootRatio = (double) rootW / (double) rootH;
            double videoRatio = (double) videoWidth / (double) videoHeight;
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
            adjustSyncWithFeedback(-1000L);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            adjustSyncWithFeedback(+1000L);
            return true;
        }
        if (code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP
                || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            adjustSyncWithFeedback(+5000L);
            return true;
        }
        if (code == KeyEvent.KEYCODE_CHANNEL_DOWN || code == KeyEvent.KEYCODE_PAGE_DOWN
                || code == KeyEvent.KEYCODE_MEDIA_REWIND) {
            adjustSyncWithFeedback(-5000L);
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_SPACE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            boolean paused = controller.togglePlayPause();
            showQuickToast(paused ? "Đã tạm dừng" : "Đang phát trực tiếp");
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
            resetFailoverCounters();
            updateHudLabels();
        }

        @Override
        public void onVideoSizeChanged(int width, int height) {
            if (width > 0 && height > 0) {
                videoWidth = width;
                videoHeight = height;
                applySurfaceAspectRatio();
                updateHudLabels();
            }
        }

        @Override
        public void onCommentaryReady() {
            audioFailoverCount = 0;
            showQuickToast("Đã ghép âm thanh BLV Tiếng Việt");
        }

        @Override
        public void onBufferingChanged(boolean isBuffering) {
            if (isBuffering) {
                showLoadingState("Đang đệm lại luồng trực tiếp...");
                hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_live);
            } else {
                loadingBanner.setVisibility(View.GONE);
                hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_ok);
            }
        }

        @Override
        public void onSyncStateChanged(long offsetMs, long holdRemainingMs, boolean pausedByUser) {
            hudSyncLabel.setText(formatSyncLabel(offsetMs, holdRemainingMs));
            updateSyncMeter(offsetMs);
            hudIconPlayPause.setImageResource(pausedByUser ? R.drawable.ic_play : R.drawable.ic_pause);
            hudTxtPlayPause.setText(pausedByUser ? "Tiếp tục" : "Tạm dừng");
        }

        @Override
        public void onPlayerError(boolean isVideo, String message) {
            hudHealthDot.setBackgroundResource(R.drawable.bg_status_dot_live);
            if (isVideo) {
                if (!retriedCurrentVideo) {
                    retriedCurrentVideo = true;
                    showLoadingState("Tín hiệu gián đoạn — đang tự kết nối lại...");
                    mainHandler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            controller.reload();
                        }
                    }, 1200L);
                    return;
                }
                if (videoOptions.size() > 1 && videoFailoverCount < videoOptions.size() - 1) {
                    videoFailoverCount++;
                    retriedCurrentVideo = false;
                    selectedVideoIndex = (selectedVideoIndex + 1) % videoOptions.size();
                    StreamSource nextVid = videoOptions.get(selectedVideoIndex);
                    if (nextVid.vietnameseCommentator) {
                        selectedCommentaryIndex = -1;
                    }
                    showQuickToast("Chuyển sang nguồn dự phòng: " + nextVid.label);
                    startCurrentPair();
                    return;
                }
                showErrorState(message != null ? message : "Không kết nối được nguồn Video.");
            } else {
                if (commentaryOptions.size() > 1 && audioFailoverCount < commentaryOptions.size() - 1) {
                    audioFailoverCount++;
                    int nextIdx = (selectedCommentaryIndex + 1) % commentaryOptions.size();
                    StreamSource vid = getSelectedVideo();
                    if (vid == null || !commentaryOptions.get(nextIdx).url.equals(vid.url)) {
                        selectedCommentaryIndex = nextIdx;
                        showQuickToast("Thử nguồn BLV dự phòng...");
                        startCurrentPair();
                        return;
                    }
                }
                showQuickToast("BLV ghép gián đoạn — dùng âm thanh gốc của luồng");
                selectedCommentaryIndex = -1;
                startCurrentPair();
            }
        }
    }
}
