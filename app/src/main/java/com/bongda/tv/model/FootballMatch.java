package com.bongda.tv.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Football fixture / live match aggregating HD video feeds and Vietnamese commentary streams
 * belonging strictly to this match.
 */
public final class FootballMatch implements Serializable {
    private static final long serialVersionUID = 1L;

    public final String id;
    public final String homeTeam;
    public final String awayTeam;
    public final String homeLogo;
    public final String awayLogo;
    public final String leagueName;
    public final long kickoffEpochMs;
    public final boolean live;
    public final String scoreText;
    public final String sourceTag;
    public final List<StreamSource> videoSources;
    public final List<StreamSource> commentarySources;
    public final String competitionLogo;
    public final String statusLabel;
    public final String htScoreText;
    public final int homeRedCards;
    public final int awayRedCards;
    public final boolean ended;

    public FootballMatch(
            String id,
            String homeTeam,
            String awayTeam,
            String homeLogo,
            String awayLogo,
            String leagueName,
            long kickoffEpochMs,
            boolean live,
            String scoreText,
            String sourceTag,
            List<StreamSource> videoSources,
            List<StreamSource> commentarySources) {
        this(id, homeTeam, awayTeam, homeLogo, awayLogo, leagueName, kickoffEpochMs,
                live, scoreText, sourceTag, videoSources, commentarySources,
                "", live ? "LIVE" : "", "", 0, 0, false);
    }

    public FootballMatch(
            String id,
            String homeTeam,
            String awayTeam,
            String homeLogo,
            String awayLogo,
            String leagueName,
            long kickoffEpochMs,
            boolean live,
            String scoreText,
            String sourceTag,
            List<StreamSource> videoSources,
            List<StreamSource> commentarySources,
            String competitionLogo,
            String statusLabel,
            String htScoreText,
            int homeRedCards,
            int awayRedCards,
            boolean ended) {
        this.id = id != null ? id : "";
        this.homeTeam = homeTeam != null ? homeTeam : "";
        this.awayTeam = awayTeam != null ? awayTeam : "";
        this.homeLogo = homeLogo != null ? homeLogo : "";
        this.awayLogo = awayLogo != null ? awayLogo : "";
        this.leagueName = leagueName != null ? leagueName : "Bóng đá";
        this.kickoffEpochMs = kickoffEpochMs;
        this.live = live;
        this.scoreText = scoreText != null ? scoreText : "";
        this.sourceTag = sourceTag != null ? sourceTag : "";
        this.videoSources = videoSources == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(videoSources));
        this.commentarySources = commentarySources == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(commentarySources));
        this.competitionLogo = competitionLogo != null ? competitionLogo : "";
        this.statusLabel = statusLabel != null ? statusLabel : "";
        this.htScoreText = htScoreText != null ? htScoreText : "";
        this.homeRedCards = Math.max(0, homeRedCards);
        this.awayRedCards = Math.max(0, awayRedCards);
        this.ended = ended;
    }

    public String getTitle() {
        if (!homeTeam.isEmpty() && !awayTeam.isEmpty()) {
            return homeTeam + " vs " + awayTeam;
        }
        return !homeTeam.isEmpty() ? homeTeam : awayTeam;
    }

    public boolean hasAnyPlayableStream() {
        return !videoSources.isEmpty() || !commentarySources.isEmpty();
    }

    public boolean hasDualSyncStreams() {
        return !videoSources.isEmpty() && !commentarySources.isEmpty();
    }

    public int getTotalStreamCount() {
        return videoSources.size() + commentarySources.size();
    }

    public StreamSource getBestVideoSource() {
        for (StreamSource src : videoSources) {
            if (src != null && src.isPlayableHls()) {
                return src;
            }
        }
        return videoSources.isEmpty() ? null : videoSources.get(0);
    }

    public StreamSource getBestCommentarySource() {
        for (StreamSource src : commentarySources) {
            if (src != null && src.isPlayableHls() && src.vietnameseCommentator && src.streamLive) {
                return src;
            }
        }
        for (StreamSource src : commentarySources) {
            if (src != null && src.isPlayableHls() && src.vietnameseCommentator) {
                return src;
            }
        }
        for (StreamSource src : commentarySources) {
            if (src != null && src.isPlayableHls()) {
                return src;
            }
        }
        return commentarySources.isEmpty() ? null : commentarySources.get(0);
    }
}
