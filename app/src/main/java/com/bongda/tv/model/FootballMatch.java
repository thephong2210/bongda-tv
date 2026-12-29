package com.bongda.tv.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
        return getBestVideoSource() != null || getBestCommentarySource() != null;
    }

    public boolean hasDualSyncStreams() {
        StreamSource bestVideo = getBestVideoSource();
        return bestVideo != null && getBestCommentarySourceExcluding(bestVideo.url) != null;
    }

    public int getTotalStreamCount() {
        return videoSources.size() + commentarySources.size();
    }

    public int getPlayableStreamCount() {
        Set<String> urls = new HashSet<>();
        for (StreamSource src : videoSources) {
            if (src != null && src.isPlayableHls()) {
                urls.add(src.url);
            }
        }
        for (StreamSource src : commentarySources) {
            if (src != null && src.isPlayableHls()) {
                urls.add(src.url);
            }
        }
        return urls.size();
    }

    public int getPlayableCommentaryCountExcluding(String excludeUrl) {
        Set<String> urls = new HashSet<>();
        for (StreamSource src : commentarySources) {
            if (isSelectableCommentary(src, excludeUrl)) {
                urls.add(src.url);
            }
        }
        return urls.size();
    }

    public boolean has4kStream() {
        for (StreamSource src : videoSources) {
            if (src != null && src.isPlayableHls()
                    && com.bongda.tv.player.VideoQualityPolicy.is4kSource(
                            src.qualityLabel, src.label, src.url)) {
                return true;
            }
        }
        return false;
    }

    public StreamSource getBestVideoSource() {
        StreamSource best = null;
        int bestTier = -1;
        float bestFps = -1f;
        for (StreamSource src : videoSources) {
            if (src == null || !src.isPlayableHls()) {
                continue;
            }
            int tier = com.bongda.tv.player.VideoQualityPolicy.inferQualityTierScore(
                    src.qualityLabel, src.label, src.url);
            float fps = src.fpsHint > 0f ? src.fpsHint : 0f;
            if (best == null || tier > bestTier || (tier == bestTier && fps > bestFps)) {
                best = src;
                bestTier = tier;
                bestFps = fps;
            }
        }
        return best;
    }

    public StreamSource getBestCommentarySource() {
        return getBestCommentarySourceExcluding(null);
    }

    public StreamSource getBestCommentarySourceExcluding(String excludeUrl) {
        for (StreamSource src : commentarySources) {
            if (isSelectableCommentary(src, excludeUrl) && src.vietnameseCommentator && src.streamLive) {
                return src;
            }
        }
        for (StreamSource src : commentarySources) {
            if (isSelectableCommentary(src, excludeUrl) && src.vietnameseCommentator) {
                return src;
            }
        }
        for (StreamSource src : commentarySources) {
            if (isSelectableCommentary(src, excludeUrl)) {
                return src;
            }
        }
        return null;
    }

    private static boolean isSelectableCommentary(StreamSource src, String excludeUrl) {
        if (src == null || !src.isPlayableHls()) {
            return false;
        }
        return excludeUrl == null || excludeUrl.isEmpty() || !src.url.equals(excludeUrl);
    }
}
