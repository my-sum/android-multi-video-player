package com.local.multivideo.discovery;

import com.local.multivideo.core.VideoSource;

import java.util.UUID;

/**
 * Immutable entry stored in the independent auto-discovery video list.
 */
public final class DiscoveredVideo {
    public enum Status {
        UNWATCHED,
        PLAYED,
        PROMOTED,
        DISMISSED
    }

    public final String id;
    public final String seedId;
    public final VideoSource source;
    public final String categoryContext;
    public final String matchReason;
    public final double score;
    public final Status status;
    public final long discoveredAt;
    public final long updatedAt;

    public DiscoveredVideo(String id, String seedId, VideoSource source,
                           String categoryContext, String matchReason, double score,
                           Status status, long discoveredAt, long updatedAt) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id.trim();
        this.seedId = seedId == null ? "" : seedId.trim();
        this.source = source;
        this.categoryContext = categoryContext == null ? "" : categoryContext.trim();
        this.matchReason = matchReason == null ? "" : matchReason.trim();
        this.score = score;
        this.status = status == null ? Status.UNWATCHED : status;
        long now = System.currentTimeMillis();
        this.discoveredAt = discoveredAt > 0L ? discoveredAt : now;
        this.updatedAt = updatedAt > 0L ? updatedAt : now;
    }

    public static DiscoveredVideo create(String seedId, VideoSource source,
                                         String categoryContext, String matchReason, double score) {
        long now = System.currentTimeMillis();
        return new DiscoveredVideo(
                null, seedId, source, categoryContext, matchReason, score, Status.UNWATCHED, now, now);
    }

    public DiscoveredVideo withStatus(Status newStatus) {
        return new DiscoveredVideo(id, seedId, source, categoryContext, matchReason,
                score, newStatus, discoveredAt, System.currentTimeMillis());
    }

    public DiscoveredVideo withRefreshedSource(VideoSource refreshedSource) {
        return new DiscoveredVideo(id, seedId, refreshedSource, categoryContext, matchReason,
                score, status, discoveredAt, System.currentTimeMillis());
    }

    public String getPageUrl() {
        if (source == null) {
            return "";
        }
        if (source.pageUrl != null && !source.pageUrl.isBlank()) {
            return source.pageUrl;
        }
        return source.uri == null ? "" : source.uri.toString();
    }

    public String getMediaUrl() {
        return (source == null || source.uri == null) ? "" : source.uri.toString();
    }
}
