package com.bongda.tv.model;

import java.io.Serializable;
import java.util.Locale;

/**
 * Playable video or Vietnamese commentary stream endpoint attached to a match or IPTV channel.
 */
public final class StreamSource implements Serializable {
    private static final long serialVersionUID = 1L;

    public static final String KIND_HLS = "HLS";
    public static final String KIND_FLV = "FLV";

    public final String id;
    public final String label;
    public final String url;
    public final String referer;
    public final String origin;
    public final String kind;
    public final String qualityLabel;
    public final float fpsHint;
    public final boolean vietnameseCommentator;
    public final String sourceFamily;
    public final boolean streamLive;
    public final int viewerCount;
    public final String avatarUrl;

    public StreamSource(
            String id,
            String label,
            String url,
            String referer,
            String origin,
            String kind,
            String qualityLabel,
            float fpsHint,
            boolean vietnameseCommentator,
            String sourceFamily) {
        this(id, label, url, referer, origin, kind, qualityLabel, fpsHint,
                vietnameseCommentator, sourceFamily, true, 0, "");
    }

    public StreamSource(
            String id,
            String label,
            String url,
            String referer,
            String origin,
            String kind,
            String qualityLabel,
            float fpsHint,
            boolean vietnameseCommentator,
            String sourceFamily,
            boolean streamLive,
            int viewerCount,
            String avatarUrl) {
        this.id = id != null ? id : "";
        this.label = label != null ? label : "Nguồn phát";
        this.url = url != null ? url.trim() : "";
        this.referer = referer != null ? referer.trim() : "";
        this.origin = origin != null ? origin.trim() : "";
        this.kind = (kind != null && !kind.isEmpty()) ? kind : KIND_HLS;
        this.qualityLabel = qualityLabel != null ? qualityLabel : "";
        this.fpsHint = fpsHint;
        this.vietnameseCommentator = vietnameseCommentator;
        this.sourceFamily = sourceFamily != null ? sourceFamily : "";
        this.streamLive = streamLive;
        this.viewerCount = Math.max(0, viewerCount);
        this.avatarUrl = avatarUrl != null ? avatarUrl.trim() : "";
    }

    public boolean isPlayableHls() {
        if (url.isEmpty()) {
            return false;
        }
        return KIND_HLS.equalsIgnoreCase(kind) || url.toLowerCase(Locale.ROOT).contains(".m3u8");
    }
}
