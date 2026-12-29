package com.bongda.tv.ui;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bongda.tv.R;
import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.MatchSessionCache;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;
import com.bongda.tv.net.MatchDiskCache;
import com.bongda.tv.net.MatchFilterAndSorter;
import com.bongda.tv.net.MatchRepository;
import com.bongda.tv.net.TeamLogoLoader;
import com.bongda.tv.player.MatchPrefsStore;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Broadcast-grade Android TV home dashboard with instant cache-first boot, 60s live score
 * auto-refresh, dynamic league filter chips, featured Hero Spotlight banner, real club crests,
 * search overlay, and favorite pinning.
 */
public final class MainActivity extends AppCompatActivity {

    private static final long AUTO_REFRESH_INTERVAL_MS = 60_000L;
    private static final long CLOCK_TICK_MS = 15_000L;
    private static final String DISK_CACHE_NAME = "matches_cache_v1.json";

    private final DohHttpClient httpClient = DohHttpClient.getShared();
    private final MatchRepository matchRepository = new MatchRepository(httpClient);
    private final TeamLogoLoader logoLoader = new TeamLogoLoader(httpClient);
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private File diskCacheFile;
    private long lastFetchedAtMs = 0L;

    private TextView chipTabAll;
    private TextView chipTabLive;
    private TextView chipTabUpcoming;
    private TextView chipTabFavorites;
    private TextView txtClock;
    private LinearLayout btnSearch;
    private TextView txtSearchLabel;
    private LinearLayout btnRefresh;
    private LinearLayout containerLeagueChips;
    private TextView txtStatusSummary;
    private TextView txtSourceHealth;
    private ProgressBar progressLoading;

    private LinearLayout heroCard;
    private LinearLayout heroLiveBadge;
    private View heroLiveDot;
    private TextView heroLiveText;
    private TextView hero4kBadge;
    private TextView heroDualBadge;
    private TextView heroLeague;
    private ImageView heroHomeLogo;
    private TextView heroHomeName;
    private LinearLayout heroHomeRed;
    private TextView heroHomeRedTxt;
    private TextView heroScore;
    private TextView heroHtScore;
    private LinearLayout heroAwayRed;
    private TextView heroAwayRedTxt;
    private TextView heroAwayName;
    private ImageView heroAwayLogo;
    private TextView heroStreamInfo;
    private ImageView heroBtnFav;
    private LinearLayout heroBtnWatch;
    private TextView heroTxtWatch;

    private RecyclerView recyclerContent;
    private LinearLayout layoutEmptyState;
    private TextView txtEmptyState;
    private TextView btnEmptyRetry;

    private MatchAdapter matchAdapter;

    private final List<FootballMatch> cachedMatches = new ArrayList<>();
    private final List<String> activeSources = new ArrayList<>();
    private List<String> lastRenderedLeagues;
    private FootballMatch heroMatch;
    private int currentTab = MatchFilterAndSorter.TAB_ALL;
    private String selectedLeague = MatchFilterAndSorter.LEAGUE_ALL;
    private String searchQuery = "";
    private boolean loading = false;
    private boolean foreground = false;
    private long lastCountdownMinute = -1L;
    private Dialog activeSearchDialog;

    private final Runnable clockRunnable = new Runnable() {
        @Override
        public void run() {
            long nowMs = System.currentTimeMillis();
            updateClock();
            long minuteBucket = nowMs / 60_000L;
            if (minuteBucket != lastCountdownMinute) {
                lastCountdownMinute = minuteBucket;
                refreshUpcomingCountdowns(nowMs);
            }
            if (foreground) {
                mainHandler.postDelayed(this, CLOCK_TICK_MS);
            }
        }
    };

    private final Runnable autoRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (foreground && !loading) {
                refreshData(true);
            }
            if (foreground) {
                mainHandler.postDelayed(this, AUTO_REFRESH_INTERVAL_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();

        recyclerContent.setLayoutManager(new GridLayoutManager(this, 2));
        recyclerContent.setItemAnimator(null);

        matchAdapter = new MatchAdapter(logoLoader, new MatchAdapter.OnMatchActionListener() {
            @Override
            public void onMatchClick(FootballMatch match) {
                openMatchPlayer(match);
            }

            @Override
            public void onMatchLongClick(FootballMatch match) {
                toggleFavoriteMatch(match);
            }
        });
        recyclerContent.setAdapter(matchAdapter);

        attachTabChip(chipTabAll, MatchFilterAndSorter.TAB_ALL);
        attachTabChip(chipTabLive, MatchFilterAndSorter.TAB_LIVE);
        attachTabChip(chipTabUpcoming, MatchFilterAndSorter.TAB_UPCOMING);
        attachTabChip(chipTabFavorites, MatchFilterAndSorter.TAB_FAVORITES);

        attachFocusContrast(btnSearch);
        attachFocusContrast(btnRefresh);
        attachFocusContrast(heroBtnFav);
        attachFocusContrast(heroBtnWatch);
        attachFocusContrast(btnEmptyRetry);

        btnSearch.setOnClickListener(v -> showSearchDialog());
        btnRefresh.setOnClickListener(v -> refreshData(false));
        btnEmptyRetry.setOnClickListener(v -> {
            if (!searchQuery.isEmpty() || !MatchFilterAndSorter.LEAGUE_ALL.equals(selectedLeague)) {
                searchQuery = "";
                selectedLeague = MatchFilterAndSorter.LEAGUE_ALL;
                updateSearchButtonLabel();
                renderLeagueChips();
                renderCurrentView();
            } else {
                refreshData(false);
            }
        });

        heroBtnWatch.setOnClickListener(v -> {
            if (heroMatch != null) {
                openMatchPlayer(heroMatch);
            }
        });
        heroBtnFav.setOnClickListener(v -> {
            if (heroMatch != null) {
                toggleFavoriteMatch(heroMatch);
            }
        });

        // Instant cache-first render from memory, or atomic disk cache on cold boot
        diskCacheFile = new File(getCacheDir(), DISK_CACHE_NAME);
        renderLeagueChips();
        List<FootballMatch> warm = MatchSessionCache.getLatestMatches();
        if (!warm.isEmpty()) {
            cachedMatches.addAll(warm);
            activeSources.addAll(MatchSessionCache.getLatestSources());
            lastFetchedAtMs = MatchSessionCache.getLatestFetchMs();
            showCachedSourceStatus(false);
            renderLeagueChips();
            renderCurrentView();
        } else {
            loadDiskCacheAsync();
        }

        updateTabSelectionUi();
        updateClock();
        refreshData(false);
        chipTabAll.post(() -> chipTabAll.requestFocus());
    }

    private void loadDiskCacheAsync() {
        final File f = diskCacheFile;
        executor.execute(() -> {
            MatchDiskCache.Snapshot snap = MatchDiskCache.load(f);
            if (snap == null || snap.matches.isEmpty()) {
                return;
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !cachedMatches.isEmpty()) {
                    return;
                }
                cachedMatches.addAll(snap.matches);
                activeSources.addAll(snap.activeSources);
                lastFetchedAtMs = snap.fetchedAtMs;
                MatchSessionCache.update(snap.matches, snap.activeSources, snap.fetchedAtMs);
                showCachedSourceStatus(false);
                renderLeagueChips();
                renderCurrentView();
            });
        });
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            logoLoader.trimMemory();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        long nowMs = System.currentTimeMillis();
        updateClock();
        long minuteBucket = nowMs / 60_000L;
        if (minuteBucket != lastCountdownMinute) {
            lastCountdownMinute = minuteBucket;
            refreshUpcomingCountdowns(nowMs);
        }
        mainHandler.removeCallbacks(clockRunnable);
        mainHandler.postDelayed(clockRunnable, CLOCK_TICK_MS);
        mainHandler.removeCallbacks(autoRefreshRunnable);
        mainHandler.postDelayed(autoRefreshRunnable, AUTO_REFRESH_INTERVAL_MS);
    }

    @Override
    protected void onStop() {
        super.onStop();
        foreground = false;
        mainHandler.removeCallbacks(clockRunnable);
        mainHandler.removeCallbacks(autoRefreshRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (activeSearchDialog != null) {
            try {
                if (activeSearchDialog.isShowing()) {
                    activeSearchDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            activeSearchDialog = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        logoLoader.shutdown();
        executor.shutdownNow();
    }

    private void bindViews() {
        chipTabAll = findViewById(R.id.chip_tab_all);
        chipTabLive = findViewById(R.id.chip_tab_live);
        chipTabUpcoming = findViewById(R.id.chip_tab_upcoming);
        chipTabFavorites = findViewById(R.id.chip_tab_favorites);
        txtClock = findViewById(R.id.txt_clock);
        btnSearch = findViewById(R.id.btn_search);
        txtSearchLabel = findViewById(R.id.txt_search_label);
        btnRefresh = findViewById(R.id.btn_refresh);
        containerLeagueChips = findViewById(R.id.container_league_chips);
        txtStatusSummary = findViewById(R.id.txt_status_summary);
        txtSourceHealth = findViewById(R.id.txt_source_health);
        progressLoading = findViewById(R.id.progress_loading);

        heroCard = findViewById(R.id.hero_card);
        heroLiveBadge = findViewById(R.id.hero_live_badge);
        heroLiveDot = findViewById(R.id.hero_live_dot);
        heroLiveText = findViewById(R.id.hero_live_text);
        hero4kBadge = findViewById(R.id.hero_4k_badge);
        heroDualBadge = findViewById(R.id.hero_dual_badge);
        heroLeague = findViewById(R.id.hero_league);
        heroHomeLogo = findViewById(R.id.hero_home_logo);
        heroHomeName = findViewById(R.id.hero_home_name);
        heroHomeRed = findViewById(R.id.hero_home_red);
        heroHomeRedTxt = findViewById(R.id.hero_home_red_txt);
        heroScore = findViewById(R.id.hero_score);
        heroHtScore = findViewById(R.id.hero_ht_score);
        heroAwayRed = findViewById(R.id.hero_away_red);
        heroAwayRedTxt = findViewById(R.id.hero_away_red_txt);
        heroAwayName = findViewById(R.id.hero_away_name);
        heroAwayLogo = findViewById(R.id.hero_away_logo);
        heroStreamInfo = findViewById(R.id.hero_stream_info);
        heroBtnFav = findViewById(R.id.hero_btn_fav);
        heroBtnWatch = findViewById(R.id.hero_btn_watch);
        heroTxtWatch = findViewById(R.id.hero_txt_watch);

        recyclerContent = findViewById(R.id.recycler_content);
        layoutEmptyState = findViewById(R.id.layout_empty_state);
        txtEmptyState = findViewById(R.id.txt_empty_state);
        btnEmptyRetry = findViewById(R.id.btn_empty_retry);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_PROG_BLUE) {
                refreshData(false);
                return true;
            }
            if (code == KeyEvent.KEYCODE_SEARCH || code == KeyEvent.KEYCODE_PROG_GREEN) {
                showSearchDialog();
                return true;
            }
            if (code == KeyEvent.KEYCODE_PROG_YELLOW && heroMatch != null && heroCard.hasFocus()) {
                toggleFavoriteMatch(heroMatch);
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK) {
                if (!searchQuery.isEmpty()) {
                    searchQuery = "";
                    updateSearchButtonLabel();
                    renderCurrentView();
                    return true;
                }
                if (recyclerContent.hasFocus() || heroCard.hasFocus()) {
                    focusActiveTabChip();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void attachTabChip(TextView chip, int tabId) {
        chip.setOnClickListener(v -> {
            currentTab = tabId;
            updateTabSelectionUi();
            renderCurrentView();
        });
        chip.setOnFocusChangeListener((v, hasFocus) -> chip.setTextColor(ContextCompat.getColor(
                this, hasFocus ? R.color.on_accent_green : R.color.text_primary)));
    }

    private void attachFocusContrast(View target) {
        if (target == null) return;
        target.setOnFocusChangeListener((v, hasFocus) -> {
            int fg = ContextCompat.getColor(
                    this, hasFocus ? R.color.on_accent_green : R.color.text_primary);
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(fg);
            } else if (v instanceof ImageView) {
                if (v == heroBtnFav) {
                    // Preserve gold tint when favorited and unfocused
                    boolean fav = heroMatch != null
                            && MatchPrefsStore.isFavorite(this, MatchFilterAndSorter.favoriteKey(heroMatch));
                    if (hasFocus) {
                        ((ImageView) v).setColorFilter(fg);
                    } else if (fav) {
                        ((ImageView) v).setColorFilter(ContextCompat.getColor(this, R.color.accent_gold));
                    } else {
                        ((ImageView) v).clearColorFilter();
                    }
                }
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
        });
    }

    private void updateTabSelectionUi() {
        chipTabAll.setSelected(currentTab == MatchFilterAndSorter.TAB_ALL);
        chipTabLive.setSelected(currentTab == MatchFilterAndSorter.TAB_LIVE);
        chipTabUpcoming.setSelected(currentTab == MatchFilterAndSorter.TAB_UPCOMING);
        chipTabFavorites.setSelected(currentTab == MatchFilterAndSorter.TAB_FAVORITES);
    }

    private void syncLeagueChipSelectionUi() {
        for (int i = 0; i < containerLeagueChips.getChildCount(); i++) {
            View child = containerLeagueChips.getChildAt(i);
            if (child instanceof TextView) {
                Object tag = child.getTag();
                boolean sel = selectedLeague.equals(tag);
                child.setSelected(sel);
                if (!child.hasFocus()) {
                    ((TextView) child).setTextColor(ContextCompat.getColor(
                            this, sel ? R.color.accent_sky : R.color.text_secondary));
                }
            }
        }
    }

    private void focusActiveTabChip() {
        switch (currentTab) {
            case MatchFilterAndSorter.TAB_LIVE:
                chipTabLive.requestFocus();
                break;
            case MatchFilterAndSorter.TAB_UPCOMING:
                chipTabUpcoming.requestFocus();
                break;
            case MatchFilterAndSorter.TAB_FAVORITES:
                chipTabFavorites.requestFocus();
                break;
            default:
                chipTabAll.requestFocus();
                break;
        }
    }

    private void updateClock() {
        txtClock.setText(clockFmt.format(new Date()));
    }

    private void refreshUpcomingCountdowns(long nowMs) {
        if (heroMatch != null && !heroMatch.live && !heroMatch.ended
                && heroCard.getVisibility() == View.VISIBLE) {
            heroLiveText.setText(MatchFilterAndSorter.formatKickoffCountdown(
                    heroMatch.kickoffEpochMs, nowMs));
        }
        if (matchAdapter != null) {
            matchAdapter.refreshUpcomingCountdowns();
        }
    }

    private void updateSearchButtonLabel() {
        if (searchQuery.isEmpty()) {
            txtSearchLabel.setText(R.string.btn_search);
        } else {
            txtSearchLabel.setText(getString(R.string.search_chip_quoted, searchQuery));
        }
    }

    private void showCachedSourceStatus(boolean offline) {
        if (offline) {
            txtSourceHealth.setText(R.string.status_source_offline);
            txtSourceHealth.setTextColor(ContextCompat.getColor(this, R.color.accent_gold));
            return;
        }
        String age = MatchFilterAndSorter.formatAgeLabel(lastFetchedAtMs, System.currentTimeMillis());
        if (!age.isEmpty()) {
            txtSourceHealth.setText(getString(R.string.status_source_cached, age));
            txtSourceHealth.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        }
    }

    private void refreshData(boolean silent) {
        if (loading) {
            return;
        }
        loading = true;
        progressLoading.setVisibility(View.VISIBLE);
        if (!silent) {
            logoLoader.clearFailedCache();
            httpClient.evictDnsCache();
            if (cachedMatches.isEmpty()) {
                txtStatusSummary.setText(R.string.status_connecting_multi);
            }
        }

        final File f = diskCacheFile;
        executor.execute(() -> {
            MatchRepository.FetchReport report = matchRepository.fetchMatchesWithReport();
            if (!report.matches.isEmpty() && f != null) {
                MatchDiskCache.save(f, report.matches, report.activeSources, report.fetchedAtMs);
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                loading = false;
                progressLoading.setVisibility(View.GONE);
                if (!report.matches.isEmpty() || cachedMatches.isEmpty()) {
                    cachedMatches.clear();
                    cachedMatches.addAll(report.matches);
                    activeSources.clear();
                    activeSources.addAll(report.activeSources);
                    lastFetchedAtMs = report.fetchedAtMs;
                    MatchSessionCache.update(report.matches, report.activeSources, report.fetchedAtMs);
                    MatchPrefsStore.setLastFetchMs(this, report.fetchedAtMs);
                }
                if (!report.activeSources.isEmpty()) {
                    txtSourceHealth.setText(getString(
                            R.string.status_source_ok,
                            String.join(" + ", report.activeSources),
                            report.fetchDurationMs / 1000.0d));
                    txtSourceHealth.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
                } else if (!cachedMatches.isEmpty()) {
                    showCachedSourceStatus(true);
                } else {
                    txtSourceHealth.setText(R.string.status_source_slow);
                    txtSourceHealth.setTextColor(ContextCompat.getColor(this, R.color.accent_gold));
                }
                renderLeagueChips();
                renderCurrentView();
            });
        });
    }

    static boolean isLeagueListUnchanged(List<String> previous, List<String> next) {
        return previous != null && previous.equals(next);
    }

    static String resolveFocusRestoreLeagueKey(String previousFocusedKey, List<String> newLeagues) {
        if (previousFocusedKey == null) {
            return null;
        }
        if (MatchFilterAndSorter.LEAGUE_ALL.equals(previousFocusedKey)
                || (newLeagues != null && newLeagues.contains(previousFocusedKey))) {
            return previousFocusedKey;
        }
        return MatchFilterAndSorter.LEAGUE_ALL;
    }

    static int resolveLeagueChipNextFocusDownId(boolean heroVisible, boolean emptyVisible) {
        if (heroVisible) {
            return R.id.hero_btn_watch;
        }
        return emptyVisible ? R.id.btn_empty_retry : R.id.recycler_content;
    }

    private void updateLeagueChipNextFocusDown() {
        if (containerLeagueChips == null) {
            return;
        }
        boolean heroVisible = heroCard != null && heroCard.getVisibility() == View.VISIBLE;
        boolean emptyVisible = layoutEmptyState != null && layoutEmptyState.getVisibility() == View.VISIBLE;
        int nextDownId = resolveLeagueChipNextFocusDownId(heroVisible, emptyVisible);
        for (int i = 0; i < containerLeagueChips.getChildCount(); i++) {
            containerLeagueChips.getChildAt(i).setNextFocusDownId(nextDownId);
        }
    }

    private void renderLeagueChips() {
        List<String> leagues = MatchFilterAndSorter.extractTopLeagues(cachedMatches, 8);
        if (!MatchFilterAndSorter.LEAGUE_ALL.equals(selectedLeague)
                && !leagues.contains(selectedLeague)) {
            selectedLeague = MatchFilterAndSorter.LEAGUE_ALL;
        }
        if (isLeagueListUnchanged(lastRenderedLeagues, leagues)) {
            syncLeagueChipSelectionUi();
            updateLeagueChipNextFocusDown();
            return;
        }

        String focusedKey = null;
        for (int i = 0; i < containerLeagueChips.getChildCount(); i++) {
            View child = containerLeagueChips.getChildAt(i);
            if (child.hasFocus() && child.getTag() instanceof String) {
                focusedKey = (String) child.getTag();
                break;
            }
        }

        containerLeagueChips.removeAllViews();
        lastRenderedLeagues = new ArrayList<>(leagues);
        addLeagueChip(getString(R.string.league_all), MatchFilterAndSorter.LEAGUE_ALL);
        for (String league : leagues) {
            addLeagueChip(MatchFilterAndSorter.shortenLeagueLabel(league), league);
        }
        updateLeagueChipNextFocusDown();

        if (focusedKey != null) {
            String restoreKey = resolveFocusRestoreLeagueKey(focusedKey, leagues);
            for (int i = 0; i < containerLeagueChips.getChildCount(); i++) {
                View child = containerLeagueChips.getChildAt(i);
                if (restoreKey != null && restoreKey.equals(child.getTag())) {
                    child.requestFocus();
                    break;
                }
            }
        }
    }

    private void addLeagueChip(String label, String key) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextSize(13f);
        chip.setTypeface(chip.getTypeface(), android.graphics.Typeface.BOLD);
        chip.setSingleLine(true);
        chip.setGravity(Gravity.CENTER);
        int padH = dp(16);
        chip.setPadding(padH, 0, padH, 0);
        chip.setBackgroundResource(R.drawable.bg_league_chip);
        chip.setTag(key);
        chip.setFocusable(true);
        chip.setFocusableInTouchMode(true);
        boolean initiallySelected = key.equals(selectedLeague);
        chip.setSelected(initiallySelected);
        chip.setTextColor(ContextCompat.getColor(this,
                initiallySelected ? R.color.accent_sky : R.color.text_secondary));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        lp.setMarginEnd(dp(8));
        chip.setLayoutParams(lp);

        chip.setOnClickListener(v -> {
            selectedLeague = key;
            syncLeagueChipSelectionUi();
            renderCurrentView();
        });
        chip.setOnFocusChangeListener((v, hasFocus) -> {
            boolean sel = key.equals(selectedLeague);
            chip.setTextColor(ContextCompat.getColor(
                    this,
                    hasFocus ? R.color.on_accent_green
                            : (sel ? R.color.accent_sky : R.color.text_secondary)));
        });
        containerLeagueChips.addView(chip);
    }

    private void renderCurrentView() {
        Set<String> favs = MatchPrefsStore.getFavoriteKeys(this);
        int liveCount = 0;
        int playableCount = 0;
        for (FootballMatch m : cachedMatches) {
            if (m.live) liveCount++;
            if (m.hasAnyPlayableStream()) playableCount++;
        }

        List<FootballMatch> filtered = MatchFilterAndSorter.filter(
                cachedMatches, currentTab, selectedLeague, searchQuery, favs);

        // Hero Spotlight shown only when browsing; exclude it from grid when >=2 matches to prevent duplication
        List<FootballMatch> gridItems;
        if (searchQuery.isEmpty() && !filtered.isEmpty()) {
            heroMatch = MatchFilterAndSorter.pickHeroMatch(filtered, favs);
            bindHeroCard(heroMatch, favs);
            heroCard.setVisibility(View.VISIBLE);
            if (filtered.size() > 1 && heroMatch != null) {
                gridItems = new ArrayList<>(filtered.size() - 1);
                for (FootballMatch m : filtered) {
                    if (!(m.id.equals(heroMatch.id) && m.kickoffEpochMs == heroMatch.kickoffEpochMs)) {
                        gridItems.add(m);
                    }
                }
            } else {
                gridItems = new ArrayList<>();
            }
        } else {
            heroMatch = null;
            heroCard.setVisibility(View.GONE);
            heroLiveDot.clearAnimation();
            gridItems = filtered;
        }

        matchAdapter.setData(gridItems, favs);
        lastCountdownMinute = System.currentTimeMillis() / 60_000L;

        if (!searchQuery.isEmpty()) {
            txtStatusSummary.setText(getString(R.string.status_summary_search, searchQuery, filtered.size()));
            txtEmptyState.setText(getString(R.string.status_empty_search, searchQuery));
            btnEmptyRetry.setText(R.string.btn_clear_filter);
        } else if (currentTab == MatchFilterAndSorter.TAB_LIVE) {
            txtStatusSummary.setText(getString(R.string.status_summary_live, filtered.size()));
            txtEmptyState.setText(R.string.status_empty_live);
            btnEmptyRetry.setText(R.string.btn_retry);
        } else if (currentTab == MatchFilterAndSorter.TAB_FAVORITES) {
            txtStatusSummary.setText(getString(R.string.status_summary_fav, filtered.size()));
            txtEmptyState.setText(R.string.status_empty_favorites);
            btnEmptyRetry.setText(R.string.btn_retry);
        } else if (currentTab == MatchFilterAndSorter.TAB_UPCOMING) {
            txtStatusSummary.setText(getString(R.string.status_summary_upcoming, filtered.size()));
            txtEmptyState.setText(R.string.status_empty_upcoming);
            btnEmptyRetry.setText(R.string.btn_retry);
        } else {
            txtStatusSummary.setText(getString(R.string.status_summary_all, filtered.size(), liveCount, playableCount));
            txtEmptyState.setText(R.string.status_empty_retry);
            btnEmptyRetry.setText(R.string.btn_retry);
        }

        layoutEmptyState.setVisibility(!loading && filtered.isEmpty() ? View.VISIBLE : View.GONE);
        updateLeagueChipNextFocusDown();
    }

    private void bindHeroCard(FootballMatch m, Set<String> favs) {
        if (m == null) return;
        heroLeague.setText(m.sourceTag.isEmpty()
                ? m.leagueName
                : getString(R.string.card_league_with_source, m.leagueName, m.sourceTag));
        heroHomeName.setText(m.homeTeam);
        heroAwayName.setText(m.awayTeam);
        heroAwayName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        heroAwayName.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        heroAwayLogo.setVisibility(View.VISIBLE);
        hero4kBadge.setVisibility(m.has4kStream() ? View.VISIBLE : View.GONE);
        heroDualBadge.setVisibility(m.hasDualSyncStreams() ? View.VISIBLE : View.GONE);
        heroBtnFav.setVisibility(View.VISIBLE);

        int logoPx = dp(42);
        logoLoader.loadCrest(heroHomeLogo, m.homeLogo, m.homeTeam, logoPx);
        logoLoader.loadCrest(heroAwayLogo, m.awayLogo, m.awayTeam, logoPx);

        if (m.live) {
            heroLiveBadge.setBackgroundResource(R.drawable.bg_badge_live);
            heroLiveDot.setVisibility(View.VISIBLE);
            heroLiveText.setText(m.statusLabel.isEmpty()
                    ? getString(R.string.label_live)
                    : getString(R.string.hero_live_period, m.statusLabel));
            heroLiveText.setTextColor(ContextCompat.getColor(this, R.color.on_live_red));
            heroScore.setText(!m.scoreText.isEmpty()
                    ? m.scoreText
                    : getString(R.string.label_live_short));
            heroScore.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
            heroTxtWatch.setText(m.hasAnyPlayableStream() ? R.string.btn_watch_now : R.string.btn_wait_stream);
            startLiveDotPulse(heroLiveDot);
        } else if (m.ended) {
            heroLiveDot.clearAnimation();
            heroLiveDot.setVisibility(View.GONE);
            heroLiveBadge.setBackgroundResource(R.drawable.bg_badge_dual);
            heroLiveText.setText(m.statusLabel.isEmpty() ? getString(R.string.label_ft) : m.statusLabel);
            heroLiveText.setTextColor(ContextCompat.getColor(this, R.color.on_live_red));
            heroScore.setText(!m.scoreText.isEmpty() ? m.scoreText : getString(R.string.label_ft));
            heroScore.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            heroTxtWatch.setText(m.hasAnyPlayableStream() ? R.string.btn_open_stream : R.string.btn_match_ended);
        } else {
            heroLiveDot.clearAnimation();
            heroLiveDot.setVisibility(View.GONE);
            heroLiveBadge.setBackgroundResource(R.drawable.bg_badge_dual);
            heroLiveText.setText(MatchFilterAndSorter.formatKickoffCountdown(
                    m.kickoffEpochMs, System.currentTimeMillis()));
            heroLiveText.setTextColor(ContextCompat.getColor(this, R.color.on_live_red));
            heroScore.setText(R.string.label_vs);
            heroScore.setTextColor(ContextCompat.getColor(this, R.color.accent_gold));
            heroTxtWatch.setText(m.hasAnyPlayableStream() ? R.string.btn_open_stream : R.string.btn_wait_kickoff);
        }

        StreamSource v = m.getBestVideoSource();
        StreamSource b = v != null
                ? m.getBestCommentarySourceExcluding(v.url)
                : m.getBestCommentarySource();
        if (v != null && b != null) {
            heroStreamInfo.setText(getString(
                    R.string.hero_stream_dual, v.label, b.label, m.getPlayableStreamCount()));
        } else if (v != null) {
            heroStreamInfo.setText(getString(R.string.hero_stream_video_only, v.label));
        } else if (b != null) {
            heroStreamInfo.setText(getString(
                    R.string.hero_stream_blv_only, b.label, m.getPlayableCommentaryCountExcluding(null)));
        } else if (m.live) {
            heroStreamInfo.setText(R.string.hero_stream_live_pending);
        } else {
            heroStreamInfo.setText(R.string.hero_stream_upcoming_pending);
        }

        if (m.homeRedCards > 0) {
            heroHomeRedTxt.setText(getString(R.string.card_red_card_count, m.homeRedCards));
            heroHomeRed.setVisibility(View.VISIBLE);
        } else {
            heroHomeRed.setVisibility(View.GONE);
        }
        if (m.awayRedCards > 0) {
            heroAwayRedTxt.setText(getString(R.string.card_red_card_count, m.awayRedCards));
            heroAwayRed.setVisibility(View.VISIBLE);
        } else {
            heroAwayRed.setVisibility(View.GONE);
        }

        if (MatchFilterAndSorter.shouldShowHtScore(m)) {
            heroHtScore.setText(m.htScoreText);
            heroHtScore.setVisibility(View.VISIBLE);
        } else {
            heroHtScore.setVisibility(View.GONE);
        }

        boolean isFav = favs.contains(MatchFilterAndSorter.favoriteKey(m));
        heroBtnFav.setImageResource(isFav ? R.drawable.ic_star_filled : R.drawable.ic_star_outline);
        heroBtnFav.setContentDescription(getString(isFav ? R.string.btn_fav_remove_cd : R.string.btn_fav_cd));
        heroBtnWatch.setContentDescription(heroTxtWatch.getText() + " - " + m.getTitle());
        if (!heroBtnFav.hasFocus()) {
            if (isFav) {
                heroBtnFav.setColorFilter(ContextCompat.getColor(this, R.color.accent_gold));
            } else {
                heroBtnFav.clearColorFilter();
            }
        }
    }

    private void startLiveDotPulse(View dot) {
        dot.clearAnimation();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) {
            dot.setAlpha(1.0f);
            return;
        }
        AlphaAnimation pulse = new AlphaAnimation(1.0f, 0.25f);
        pulse.setDuration(750L);
        pulse.setRepeatMode(Animation.REVERSE);
        pulse.setRepeatCount(Animation.INFINITE);
        dot.startAnimation(pulse);
    }

    private void toggleFavoriteMatch(FootballMatch match) {
        if (match == null) {
            return;
        }
        String key = MatchFilterAndSorter.favoriteKey(match);
        boolean added = MatchPrefsStore.toggleFavorite(this, key);
        Toast.makeText(
                this,
                getString(added ? R.string.toast_fav_added : R.string.toast_fav_removed, match.getTitle()),
                Toast.LENGTH_SHORT).show();
        renderCurrentView();
    }

    private void showSearchDialog() {
        if (activeSearchDialog != null && activeSearchDialog.isShowing()) {
            activeSearchDialog.dismiss();
        }
        Dialog dlg = new Dialog(this);
        activeSearchDialog = dlg;
        dlg.setOnDismissListener(d -> {
            if (activeSearchDialog == d) {
                activeSearchDialog = null;
            }
        });
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_dialog_surface);
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);
        root.setMinimumWidth(dp(460));

        TextView title = new TextView(this);
        title.setText(R.string.search_dialog_title);
        title.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        title.setTextSize(18f);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        EditText input = new EditText(this);
        input.setHint(R.string.search_dialog_hint);
        input.setHintTextColor(ContextCompat.getColor(this, R.color.text_muted));
        input.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        input.setSingleLine(true);
        input.setText(searchQuery);
        input.setSelection(searchQuery.length());
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setBackgroundResource(R.drawable.bg_score_pill);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(14);
        inputLp.bottomMargin = dp(16);
        root.addView(input, inputLp);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);

        TextView btnClear = createDialogButton(getString(R.string.btn_clear_search), R.drawable.bg_cta_button);
        btnClear.setOnClickListener(v -> {
            searchQuery = "";
            updateSearchButtonLabel();
            renderCurrentView();
            dlg.dismiss();
        });
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        clearLp.setMarginEnd(dp(10));
        actions.addView(btnClear, clearLp);

        TextView btnApply = createDialogButton(getString(R.string.btn_apply_search), R.drawable.bg_cta_primary);
        Runnable applyAction = () -> {
            searchQuery = input.getText().toString().trim();
            updateSearchButtonLabel();
            renderCurrentView();
            dlg.dismiss();
        };
        btnApply.setOnClickListener(v -> applyAction.run());
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                applyAction.run();
                return true;
            }
            return false;
        });
        actions.addView(btnApply, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));

        root.addView(actions);
        dlg.setContentView(root);
        dlg.show();
        input.requestFocus();
    }

    private TextView createDialogButton(String label, int bgRes) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(14f);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(20), 0, dp(20), 0);
        tv.setBackgroundResource(bgRes);
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        tv.setFocusable(true);
        tv.setFocusableInTouchMode(true);
        attachFocusContrast(tv);
        return tv;
    }

    private void openMatchPlayer(FootballMatch match) {
        if (match == null) return;
        if (!match.hasAnyPlayableStream()) {
            Toast.makeText(
                    this,
                    match.live ? R.string.toast_stream_live_pending : R.string.toast_stream_upcoming_pending,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        MatchPrefsStore.setLastWatchedMatchId(this, match.id);
        Intent intent = new Intent(this, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_MATCH, match);
        startActivity(intent);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
