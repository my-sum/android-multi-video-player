package com.local.multivideo.archive;

import com.local.multivideo.core.VideoSource;

import java.util.UUID;

/**
 * A permanently archived video stored under a specific {@link VideoCategory}.
 */
public final class ArchivedVideo {
    public final String id;
    public final String categoryId;
    public final VideoSource source;
    public final String matchedKeyword;
    public final long archivedAt;

    public ArchivedVideo(String id, String categoryId, VideoSource source,
                         String matchedKeyword, long archivedAt) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id.trim();
        this.categoryId = categoryId == null ? "" : categoryId.trim();
        this.source = source;
        this.matchedKeyword = matchedKeyword == null ? "" : matchedKeyword.trim();
        this.archivedAt = archivedAt > 0L ? archivedAt : System.currentTimeMillis();
    }
}
