package com.local.multivideo.archive;

import com.local.multivideo.core.VideoSource;

import java.util.Locale;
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

    boolean matches(String query, String categoryName) {
        if (query == null || query.isBlank()) return true;
        String key = query.trim().toLowerCase(Locale.ROOT);
        String file = source.uri.getLastPathSegment();
        return source.title.toLowerCase(Locale.ROOT).contains(key)
                || source.hostSummary().toLowerCase(Locale.ROOT).contains(key)
                || matchedKeyword.toLowerCase(Locale.ROOT).contains(key)
                || categoryName.toLowerCase(Locale.ROOT).contains(key)
                || (file != null && file.toLowerCase(Locale.ROOT).contains(key));
    }
}
