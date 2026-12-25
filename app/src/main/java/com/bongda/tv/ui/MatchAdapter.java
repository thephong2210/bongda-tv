package com.bongda.tv.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.bongda.tv.R;
import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.MatchFilterAndSorter;
import com.bongda.tv.net.TeamLogoLoader;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * TV focusable scoreboard card adapter displaying real club crests, live status/minute badges,
 * red card indicators, favorite stars, dual-sync badges, and HD/BLV stream availability.
 */
public final class MatchAdapter extends RecyclerView.Adapter<MatchAdapter.Holder> {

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
        items.clear();
        if (matches != null) {
            items.addAll(matches);
        }
        favoriteKeys.clear();
        if (favorites != null) {
            favoriteKeys.addAll(favorites);
        }
        notifyDataSetChanged();
    }

    @Override
    public long getItemId(int position) {
        FootballMatch m = items.get(position);
        return (m.id + "|" + m.kickoffEpochMs).hashCode();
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

        h.txtLeague.setText(m.sourceTag.isEmpty()
                ? m.leagueName
                : (m.leagueName + " · " + m.sourceTag));
        h.txtDualBadge.setVisibility(m.hasDualSyncStreams() ? View.VISIBLE : View.GONE);
        h.imgFavStar.setVisibility(isFav ? View.VISIBLE : View.GONE);

        h.txtHomeTeam.setText(m.homeTeam);
        h.txtAwayTeam.setText(m.awayTeam);

        int logoPx = Math.round(34f * ctx.getResources().getDisplayMetrics().density);
        if (logoLoader != null) {
            logoLoader.loadCrest(h.imgHomeLogo, m.homeLogo, m.homeTeam, logoPx);
            logoLoader.loadCrest(h.imgAwayLogo, m.awayLogo, m.awayTeam, logoPx);
        }

        if (m.homeRedCards > 0) {
            h.txtHomeMeta.setText(m.homeRedCards + " thẻ đỏ");
            h.txtHomeMeta.setVisibility(View.VISIBLE);
        } else {
            h.txtHomeMeta.setVisibility(View.GONE);
        }
        if (m.awayRedCards > 0) {
            h.txtAwayMeta.setText(m.awayRedCards + " thẻ đỏ");
            h.txtAwayMeta.setVisibility(View.VISIBLE);
        } else {
            h.txtAwayMeta.setVisibility(View.GONE);
        }

        if (m.live) {
            h.badgeLive.setVisibility(View.VISIBLE);
            h.txtLiveBadge.setText(m.statusLabel.isEmpty() ? "LIVE" : m.statusLabel);
            h.txtTimeBadge.setVisibility(View.GONE);
            h.txtScore.setText(!m.scoreText.isEmpty() ? m.scoreText : "LIVE");
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green));
        } else if (m.ended) {
            h.badgeLive.setVisibility(View.GONE);
            h.txtTimeBadge.setText(m.statusLabel.isEmpty() ? "KT" : m.statusLabel);
            h.txtTimeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted));
            h.txtTimeBadge.setVisibility(View.VISIBLE);
            h.txtScore.setText(!m.scoreText.isEmpty() ? m.scoreText : "KT");
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
        } else {
            h.badgeLive.setVisibility(View.GONE);
            h.txtTimeBadge.setText(MatchFilterAndSorter.formatKickoffCountdown(m.kickoffEpochMs, nowMs));
            h.txtTimeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_gold));
            h.txtTimeBadge.setVisibility(View.VISIBLE);
            h.txtScore.setText("VS");
            h.txtScore.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
        }

        StreamSource bestVid = m.getBestVideoSource();
        StreamSource bestBlv = m.getBestCommentarySource();

        if (bestVid != null) {
            h.txtVideoBadge.setText(bestVid.label);
            h.txtVideoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
            h.pillVideo.setAlpha(1.0f);
        } else if (bestBlv != null) {
            String srcFam = bestBlv.sourceFamily.isEmpty() ? "Trực tiếp" : bestBlv.sourceFamily;
            h.txtVideoBadge.setText("Luồng trận (" + srcFam + ")");
            h.txtVideoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
            h.pillVideo.setAlpha(1.0f);
        } else {
            h.txtVideoBadge.setText(m.live ? "Chưa mở luồng hình" : "Chưa đến giờ chiếu");
            h.txtVideoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted));
            h.pillVideo.setAlpha(0.7f);
        }

        if (bestBlv != null) {
            int extra = m.commentarySources.size() - 1;
            String blvLabel = extra > 0
                    ? (bestBlv.label + " (+" + extra + ")")
                    : bestBlv.label;
            h.txtBlvBadge.setText(blvLabel);
            h.txtBlvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
            h.pillBlv.setAlpha(1.0f);
        } else if (bestVid != null) {
            h.txtBlvBadge.setText("Âm thanh sân gốc");
            h.txtBlvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
            h.pillBlv.setAlpha(0.85f);
        } else {
            h.txtBlvBadge.setText(m.live ? "Chờ cập nhật BLV" : "Hẹn sát giờ bóng lăn");
            h.txtBlvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted));
            h.pillBlv.setAlpha(0.7f);
        }

        h.itemView.setContentDescription(m.getTitle() + ", " + m.leagueName
                + (m.live ? ", đang trực tiếp " + m.scoreText : ""));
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
            v.animate().scaleX(scale).scaleY(scale).setDuration(140L).start();
            v.setElevation(hasFocus ? 14f : 2f);
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final TextView txtLeague;
        final TextView txtDualBadge;
        final ImageView imgFavStar;
        final LinearLayout badgeLive;
        final TextView txtLiveBadge;
        final TextView txtTimeBadge;
        final ImageView imgHomeLogo;
        final TextView txtHomeTeam;
        final TextView txtHomeMeta;
        final TextView txtScore;
        final ImageView imgAwayLogo;
        final TextView txtAwayTeam;
        final TextView txtAwayMeta;
        final LinearLayout pillVideo;
        final TextView txtVideoBadge;
        final LinearLayout pillBlv;
        final TextView txtBlvBadge;

        Holder(@NonNull View v) {
            super(v);
            txtLeague = v.findViewById(R.id.txt_league);
            txtDualBadge = v.findViewById(R.id.txt_dual_badge);
            imgFavStar = v.findViewById(R.id.img_fav_star);
            badgeLive = v.findViewById(R.id.badge_live);
            txtLiveBadge = v.findViewById(R.id.txt_live_badge);
            txtTimeBadge = v.findViewById(R.id.txt_time_badge);
            imgHomeLogo = v.findViewById(R.id.img_home_logo);
            txtHomeTeam = v.findViewById(R.id.txt_home_team);
            txtHomeMeta = v.findViewById(R.id.txt_home_meta);
            txtScore = v.findViewById(R.id.txt_score);
            imgAwayLogo = v.findViewById(R.id.img_away_logo);
            txtAwayTeam = v.findViewById(R.id.txt_away_team);
            txtAwayMeta = v.findViewById(R.id.txt_away_meta);
            pillVideo = v.findViewById(R.id.pill_video);
            txtVideoBadge = v.findViewById(R.id.txt_video_badge);
            pillBlv = v.findViewById(R.id.pill_blv);
            txtBlvBadge = v.findViewById(R.id.txt_blv_badge);
        }
    }
}
