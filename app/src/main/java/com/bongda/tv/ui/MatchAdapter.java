package com.bongda.tv.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.bongda.tv.R;
import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.MatchFilterAndSorter;
import com.bongda.tv.net.TeamLogoLoader;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * TV focusable scoreboard card adapter with {@link DiffUtil} updates (zero flicker & preserved
 * D-pad focus across live score auto-refreshes), real club crests, HT score, broadcast red-card
 * indicators, favorite stars, dual-sync badges, and calm empty-stream states.
 */
public final class MatchAdapter extends RecyclerView.Adapter<MatchAdapter.Holder> {

    private static final Object PAYLOAD_COUNTDOWN = new Object();
    static final int STREAM_CD_NONE = 0;
    static final int STREAM_CD_DUAL = 1;
    static final int STREAM_CD_VIDEO_ONLY = 2;
    static final int STREAM_CD_BLV_ONLY = 3;

    public interface OnMatchActionListener {
        void onMatchClick(FootballMatch match);

        void onMatchLongClick(FootballMatch match);
    }

    private final List<FootballMatch> items = new ArrayList<>();
    private final Set<String> favoriteKeys = new HashSet<>();
    private final TeamLogoLoader logoLoader;
    private final OnMatchActionListener listener;

    public MatchAdapter(TeamLogoLoader logoLoader, OnMatchActionListener listener) {
        this.logoLoader = logoLoader;
        this.listener = listener;
        setHasStableIds(true);
    }

    public void setData(List<FootballMatch> matches, Set<String> favorites) {
        final List<FootballMatch> nextItems = matches == null
                ? new ArrayList<>()
                : new ArrayList<>(matches);
        final Set<String> nextFavs = favorites == null
                ? new HashSet<>()
                : new HashSet<>(favorites);
        final List<FootballMatch> oldItems = new ArrayList<>(items);
        final Set<String> oldFavs = new HashSet<>(favoriteKeys);

        DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return oldItems.size();
            }

            @Override
            public int getNewListSize() {
                return nextItems.size();
            }

            @Override
            public boolean areItemsTheSame(int oldPos, int newPos) {
                FootballMatch a = oldItems.get(oldPos);
                FootballMatch b = nextItems.get(newPos);
                return Objects.equals(a.id, b.id) && a.kickoffEpochMs == b.kickoffEpochMs;
            }

            @Override
            public boolean areContentsTheSame(int oldPos, int newPos) {
                FootballMatch a = oldItems.get(oldPos);
                FootballMatch b = nextItems.get(newPos);
                boolean favA = oldFavs.contains(MatchFilterAndSorter.favoriteKey(a));
                boolean favB = nextFavs.contains(MatchFilterAndSorter.favoriteKey(b));
                StreamSource av = a.getBestVideoSource();
                StreamSource bv = b.getBestVideoSource();
                StreamSource ac = av != null ? a.getBestCommentarySourceExcluding(av.url) : a.getBestCommentarySource();
                StreamSource bc = bv != null ? b.getBestCommentarySourceExcluding(bv.url) : b.getBestCommentarySource();
                return favA == favB
                        && a.live == b.live
                        && a.ended == b.ended
                        && a.has4kStream() == b.has4kStream()
                        && a.homeRedCards == b.homeRedCards
                        && a.awayRedCards == b.awayRedCards
                        && a.getPlayableStreamCount() == b.getPlayableStreamCount()
                        && a.getPlayableCommentaryCountExcluding(av != null ? av.url : null)
                                == b.getPlayableCommentaryCountExcluding(bv != null ? bv.url : null)
                        && Objects.equals(a.homeTeam, b.homeTeam)
                        && Objects.equals(a.awayTeam, b.awayTeam)
                        && Objects.equals(a.scoreText, b.scoreText)
                        && Objects.equals(a.statusLabel, b.statusLabel)
                        && Objects.equals(a.htScoreText, b.htScoreText)
                        && Objects.equals(a.sourceTag, b.sourceTag)
                        && Objects.equals(a.homeLogo, b.homeLogo)
                        && Objects.equals(a.awayLogo, b.awayLogo)
                        && Objects.equals(a.leagueName, b.leagueName)
                        && Objects.equals(av != null ? av.label : "", bv != null ? bv.label : "")
                        && Objects.equals(av != null ? av.url : "", bv != null ? bv.url : "")
                        && Objects.equals(ac != null ? ac.label : "", bc != null ? bc.label : "")
                        && Objects.equals(ac != null ? ac.url : "", bc != null ? bc.url : "");
            }
        });

        items.clear();
        items.addAll(nextItems);
        favoriteKeys.clear();
        favoriteKeys.addAll(nextFavs);
        diff.dispatchUpdatesTo(this);
    }

    @Override
    public long getItemId(int position) {
        FootballMatch m = items.get(position);
        return stableItemId(m.id, m.kickoffEpochMs);
    }

    /**
     * 64-bit FNV-1a hash eliminating 32-bit {@code String.hashCode()} RecyclerView ID collisions.
     */
    static long stableItemId(String id, long kickoffEpochMs) {
        long h = 0xcbf29ce484222325L;
        if (id != null) {
            for (int i = 0; i < id.length(); i++) {
                h ^= id.charAt(i);
                h *= 0x100000001b3L;
            }
        }
        h ^= kickoffEpochMs;
        h *= 0x100000001b3L;
        return h;
    }

    public void refreshUpcomingCountdowns() {
        for (int i = 0; i < items.size(); i++) {
            FootballMatch m = items.get(i);
            if (!m.live && !m.ended) {
                notifyItemChanged(i, PAYLOAD_COUNTDOWN);
            }
        }
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position, @NonNull List<Object> payloads) {
        if (!payloads.isEmpty() && payloads.contains(PAYLOAD_COUNTDOWN)) {
            FootballMatch m = items.get(position);
            if (!m.live && !m.ended) {
                Context ctx = h.itemView.getContext();
                long nowMs = System.currentTimeMillis();
                boolean isFav = favoriteKeys.contains(MatchFilterAndSorter.favoriteKey(m));
                h.txtTimeBadge.setText(MatchFilterAndSorter.formatKickoffCountdown(m.kickoffEpochMs, nowMs));
                h.itemView.setContentDescription(buildCardContentDescription(ctx, m, isFav, nowMs));
            }
            return;
        }
        onBindViewHolder(h, position);
    }

    static int classifyStreamAvailability(FootballMatch m) {
        if (m == null) return STREAM_CD_NONE;
        if (m.hasDualSyncStreams()) return STREAM_CD_DUAL;
        if (m.getBestVideoSource() != null) return STREAM_CD_VIDEO_ONLY;
        if (m.getBestCommentarySource() != null) return STREAM_CD_BLV_ONLY;
        return STREAM_CD_NONE;
    }

    static String assembleContentDescription(
            String baseState,
            String streamSummary,
            int totalRedCards,
            String redCardsText,
            boolean isFav,
            String favSuffix) {
        StringBuilder cd = new StringBuilder();
        cd.append(baseState != null ? baseState : "");
        if (streamSummary != null && !streamSummary.isEmpty()) {
            cd.append(streamSummary);
        }
        if (totalRedCards > 0 && redCardsText != null && !redCardsText.isEmpty()) {
            cd.append(redCardsText);
        }
        if (isFav && favSuffix != null && !favSuffix.isEmpty()) {
            cd.append(favSuffix);
        }
        return cd.toString();
    }

    private static String buildCardContentDescription(
            Context ctx, FootballMatch m, boolean isFav, long nowMs) {
        String baseState;
        if (m.live) {
            String scoreAndStatus = m.scoreText.isEmpty()
                    ? m.statusLabel
                    : (m.statusLabel.isEmpty() ? m.scoreText : (m.statusLabel + ", " + m.scoreText));
            baseState = scoreAndStatus.isEmpty()
                    ? ctx.getString(R.string.card_cd_live_plain, m.getTitle(), m.leagueName)
                    : ctx.getString(R.string.card_cd_live_score, m.getTitle(), m.leagueName, scoreAndStatus);
        } else if (m.ended) {
            baseState = m.scoreText.isEmpty()
                    ? ctx.getString(R.string.card_cd_ended_plain, m.getTitle(), m.leagueName)
                    : ctx.getString(R.string.card_cd_ended_score, m.getTitle(), m.leagueName, m.scoreText);
        } else {
            String countdown = MatchFilterAndSorter.formatKickoffCountdown(m.kickoffEpochMs, nowMs);
            baseState = ctx.getString(R.string.card_cd_upcoming, m.getTitle(), m.leagueName, countdown);
        }

        int streamKind = classifyStreamAvailability(m);
        String streamSummary;
        switch (streamKind) {
            case STREAM_CD_DUAL:
                streamSummary = ctx.getString(R.string.card_cd_stream_dual);
                break;
            case STREAM_CD_VIDEO_ONLY:
                streamSummary = ctx.getString(R.string.card_cd_stream_video);
                break;
            case STREAM_CD_BLV_ONLY:
                streamSummary = ctx.getString(R.string.card_cd_stream_blv);
                break;
            default:
                streamSummary = ctx.getString(R.string.card_cd_stream_none);
                break;
        }
        int totalRedCards = m.homeRedCards + m.awayRedCards;
        String redCardsText = totalRedCards > 0
                ? ctx.getString(R.string.card_cd_red_cards, totalRedCards)
                : "";
        return assembleContentDescription(
                baseState, streamSummary, totalRedCards, redCardsText,
                isFav, ctx.getString(R.string.card_cd_fav));
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_match_card, parent, false);
        return new Holder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        FootballMatch m = items.get(position);
        Context ctx = h.itemView.getContext();
        long nowMs = System.currentTimeMillis();
        boolean isFav = favoriteKeys.contains(MatchFilterAndSorter.favoriteKey(m));

        // Reset recycled ViewHolder focus transform cleanly so no card stays enlarged
        h.itemView.animate().cancel();
        boolean focused = h.itemView.hasFocus();
        h.itemView.setScaleX(focused ? 1.022f : 1.0f);
        h.itemView.setScaleY(focused ? 1.022f : 1.0f);
        h.itemView.setElevation(focused ? 14f : 2f);

        h.txtLeague.setText(m.sourceTag.isEmpty()
                ? m.leagueName
                : ctx.getString(R.string.card_league_with_source, m.leagueName, m.sourceTag));
        h.txt4kBadge.setVisibility(m.has4kStream() ? View.VISIBLE : View.GONE);
        h.txtDualBadge.setVisibility(m.hasDualSyncStreams() ? View.VISIBLE : View.GONE);
        h.imgFavStar.setVisibility(isFav ? View.VISIBLE : View.GONE);

        h.txtHomeTeam.setText(m.homeTeam);
        h.txtAwayTeam.setText(m.awayTeam);
        h.txtAwayTeam.setTextSize(15f);
        h.txtAwayTeam.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
        h.imgAwayLogo.setVisibility(View.VISIBLE);

        int logoPx = Math.round(36f * ctx.getResources().getDisplayMetrics().density);
        if (logoLoader != null) {
            logoLoader.loadCrest(h.imgHomeLogo, m.homeLogo, m.homeTeam, logoPx);
            logoLoader.loadCrest(h.imgAwayLogo, m.awayLogo, m.awayTeam, logoPx);
        }

        if (m.homeRedCards > 0) {
            h.txtHomeMeta.setText(ctx.getString(R.string.card_red_card_count, m.homeRedCards));
            h.rowHomeRed.setVisibility(View.VISIBLE);
        } else {
            h.rowHomeRed.setVisibility(View.GONE);
        }
        if (m.awayRedCards > 0) {
            h.txtAwayMeta.setText(ctx.getString(R.string.card_red_card_count, m.awayRedCards));
            h.rowAwayRed.setVisibility(View.VISIBLE);
        } else {
            h.rowAwayRed.setVisibility(View.GONE);
        }

        if (m.live) {
            h.badgeLive.setVisibility(View.VISIBLE);
            h.txtLiveBadge.setText(m.statusLabel.isEmpty()
                    ? ctx.getString(R.string.label_live_short)
                    : m.statusLabel);
            h.txtTimeBadge.setVisibility(View.GONE);
            h.txtScore.setText(!m.scoreText.isEmpty()
                    ? m.scoreText
                    : ctx.getString(R.string.label_live_short));
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green));
        } else if (m.ended) {
            h.badgeLive.setVisibility(View.GONE);
            h.txtTimeBadge.setText(m.statusLabel.isEmpty()
                    ? ctx.getString(R.string.label_ft)
                    : m.statusLabel);
            h.txtTimeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted));
            h.txtTimeBadge.setVisibility(View.VISIBLE);
            h.txtScore.setText(!m.scoreText.isEmpty()
                    ? m.scoreText
                    : ctx.getString(R.string.label_ft));
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
        } else {
            h.badgeLive.setVisibility(View.GONE);
            h.txtTimeBadge.setText(MatchFilterAndSorter.formatKickoffCountdown(m.kickoffEpochMs, nowMs));
            h.txtTimeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_gold));
            h.txtTimeBadge.setVisibility(View.VISIBLE);
            h.txtScore.setText(R.string.label_vs);
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
        }

        if (MatchFilterAndSorter.shouldShowHtScore(m)) {
            h.txtHtScore.setText(m.htScoreText);
            h.txtHtScore.setVisibility(View.VISIBLE);
        } else {
            h.txtHtScore.setVisibility(View.GONE);
        }

        StreamSource bestVid = m.getBestVideoSource();
        StreamSource bestBlv = bestVid != null
                ? m.getBestCommentarySourceExcluding(bestVid.url)
                : m.getBestCommentarySource();

        if (bestVid == null && bestBlv == null) {
            h.rowStreams.setVisibility(View.GONE);
            h.txtNoStreamHint.setVisibility(View.VISIBLE);
            h.txtNoStreamHint.setText(m.live
                    ? R.string.card_no_stream_live
                    : R.string.card_no_stream_upcoming);
        } else {
            h.rowStreams.setVisibility(View.VISIBLE);
            h.txtNoStreamHint.setVisibility(View.GONE);

            if (bestVid != null) {
                h.txtVideoBadge.setText(bestVid.label);
                h.txtVideoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
                h.pillVideo.setAlpha(1.0f);
            } else {
                String srcFam = bestBlv.sourceFamily.isEmpty()
                        ? ctx.getString(R.string.tab_live_only)
                        : bestBlv.sourceFamily;
                h.txtVideoBadge.setText(ctx.getString(R.string.card_stream_from, srcFam));
                h.txtVideoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
                h.pillVideo.setAlpha(1.0f);
            }

            if (bestBlv != null) {
                int extra = m.getPlayableCommentaryCountExcluding(
                        bestVid != null ? bestVid.url : null) - 1;
                h.imgBlvIcon.setImageResource(R.drawable.ic_mic);
                h.txtBlvBadge.setText(extra > 0
                        ? ctx.getString(R.string.card_blv_more, bestBlv.label, extra)
                        : bestBlv.label);
                h.txtBlvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
                h.pillBlv.setAlpha(1.0f);
            } else {
                h.imgBlvIcon.setImageResource(R.drawable.ic_mic);
                h.txtBlvBadge.setText(R.string.card_audio_stadium);
                h.txtBlvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
                h.pillBlv.setAlpha(0.88f);
            }
        }

        h.itemView.setContentDescription(buildCardContentDescription(ctx, m, isFav, nowMs));

        h.itemView.setOnClickListener(v -> {
            if (listener != null) {
                listener.onMatchClick(m);
            }
        });
        h.itemView.setOnLongClickListener(v -> {
            if (listener != null) {
                listener.onMatchLongClick(m);
                return true;
            }
            return false;
        });
        h.itemView.setOnFocusChangeListener((v, hasFocus) -> {
            float scale = hasFocus ? 1.022f : 1.0f;
            v.animate().cancel();
            if (shouldAnimateFocus(areAnimatorsEnabled())) {
                v.animate().scaleX(scale).scaleY(scale).setDuration(140L).start();
            } else {
                v.setScaleX(scale);
                v.setScaleY(scale);
            }
            v.setElevation(hasFocus ? 14f : 2f);
        });
    }

    static boolean shouldAnimateFocus(boolean animatorsEnabled) {
        return animatorsEnabled;
    }

    private static boolean areAnimatorsEnabled() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled();
    }

    @Override
    public void onViewRecycled(@NonNull Holder h) {
        super.onViewRecycled(h);
        h.itemView.animate().cancel();
        h.itemView.setScaleX(1.0f);
        h.itemView.setScaleY(1.0f);
        h.itemView.setElevation(2f);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final TextView txtLeague;
        final TextView txt4kBadge;
        final TextView txtDualBadge;
        final ImageView imgFavStar;
        final LinearLayout badgeLive;
        final TextView txtLiveBadge;
        final TextView txtTimeBadge;
        final ImageView imgHomeLogo;
        final TextView txtHomeTeam;
        final LinearLayout rowHomeRed;
        final TextView txtHomeMeta;
        final TextView txtScore;
        final TextView txtHtScore;
        final ImageView imgAwayLogo;
        final TextView txtAwayTeam;
        final LinearLayout rowAwayRed;
        final TextView txtAwayMeta;
        final LinearLayout rowStreams;
        final LinearLayout pillVideo;
        final TextView txtVideoBadge;
        final LinearLayout pillBlv;
        final ImageView imgBlvIcon;
        final TextView txtBlvBadge;
        final TextView txtNoStreamHint;

        Holder(@NonNull View v) {
            super(v);
            txtLeague = v.findViewById(R.id.txt_league);
            txt4kBadge = v.findViewById(R.id.txt_4k_badge);
            txtDualBadge = v.findViewById(R.id.txt_dual_badge);
            imgFavStar = v.findViewById(R.id.img_fav_star);
            badgeLive = v.findViewById(R.id.badge_live);
            txtLiveBadge = v.findViewById(R.id.txt_live_badge);
            txtTimeBadge = v.findViewById(R.id.txt_time_badge);
            imgHomeLogo = v.findViewById(R.id.img_home_logo);
            txtHomeTeam = v.findViewById(R.id.txt_home_team);
            rowHomeRed = v.findViewById(R.id.row_home_red);
            txtHomeMeta = v.findViewById(R.id.txt_home_meta);
            txtScore = v.findViewById(R.id.txt_score);
            txtHtScore = v.findViewById(R.id.txt_ht_score);
            imgAwayLogo = v.findViewById(R.id.img_away_logo);
            txtAwayTeam = v.findViewById(R.id.txt_away_team);
            rowAwayRed = v.findViewById(R.id.row_away_red);
            txtAwayMeta = v.findViewById(R.id.txt_away_meta);
            rowStreams = v.findViewById(R.id.row_streams);
            pillVideo = v.findViewById(R.id.pill_video);
            txtVideoBadge = v.findViewById(R.id.txt_video_badge);
            pillBlv = v.findViewById(R.id.pill_blv);
            imgBlvIcon = v.findViewById(R.id.img_blv_icon);
            txtBlvBadge = v.findViewById(R.id.txt_blv_badge);
            txtNoStreamHint = v.findViewById(R.id.txt_no_stream_hint);
        }
    }
}
