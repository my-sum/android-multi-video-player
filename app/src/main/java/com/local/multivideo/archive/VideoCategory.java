package com.local.multivideo.archive;

import com.local.multivideo.core.VideoSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * User-defined permanent archive category with partial-title keyword and compound rule matching.
 */
public final class VideoCategory {
    public final String id;
    public final String name;
    public final List<String> keywords;
    public final boolean autoArchiveEnabled;
    public final int sortOrder;
    public final long createdAt;
    public final long updatedAt;

    public VideoCategory(String id, String name, List<String> keywords,
                         boolean autoArchiveEnabled, int sortOrder,
                         long createdAt, long updatedAt) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id.trim();
        this.name = name == null ? "" : name.trim();
        this.keywords = sanitizeKeywords(keywords);
        this.autoArchiveEnabled = autoArchiveEnabled;
        this.sortOrder = sortOrder;
        long now = System.currentTimeMillis();
        this.createdAt = createdAt > 0L ? createdAt : now;
        this.updatedAt = updatedAt > 0L ? updatedAt : now;
    }

    /**
     * Effective keywords used for partial title matching:
     * uses explicit {@link #keywords} when configured, otherwise falls back to {@link #name}.
     */
    public List<String> effectiveKeywords() {
        if (!keywords.isEmpty()) {
            return keywords;
        }
        if (!name.isEmpty()) {
            return Collections.singletonList(name);
        }
        return Collections.emptyList();
    }

    /**
     * Returns the first keyword/rule matching {@code title},
     * or {@code null} if auto-archiving is disabled or nothing matches.
     */
    public String findMatchingKeyword(String title) {
        return autoArchiveEnabled ? matchTitle(title) : null;
    }

    /**
     * Returns the first keyword/rule matching {@code source} (using title, media URL, page URL),
     * or {@code null} if auto-archiving is disabled or nothing matches.
     */
    public String findMatchingKeyword(VideoSource source) {
        return findMatchingKeyword(source, -1L);
    }

    /**
     * Returns the first keyword/rule matching {@code source} with optional known duration metadata,
     * or {@code null} if auto-archiving is disabled or nothing matches.
     */
    public String findMatchingKeyword(VideoSource source, long durationMs) {
        return autoArchiveEnabled ? matchSource(source, durationMs) : null;
    }

    /** An explicit scan uses the current keywords/rules even for a manual-only category. */
    public String matchTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        return RuleMatcher.findFirstMatch(effectiveKeywords(), RuleMatcher.Candidate.ofTitle(title));
    }

    public String matchSource(VideoSource source) {
        return matchSource(source, -1L);
    }

    public String matchSource(VideoSource source, long durationMs) {
        if (source == null) {
            return null;
        }
        String mediaUrl = source.uri == null ? "" : source.uri.toString();
        return matchContext(source.title, mediaUrl, source.pageUrl, durationMs);
    }

    public String matchContext(String title, String mediaUrl, String pageUrl, long durationMs) {
        RuleMatcher.Candidate candidate = RuleMatcher.Candidate.of(title, mediaUrl, pageUrl, durationMs);
        if (!candidate.hasAnyContent()) {
            return null;
        }
        return RuleMatcher.findFirstMatch(effectiveKeywords(), candidate);
    }

    public boolean matches(String title) {
        return matchTitle(title) != null;
    }

    public boolean matches(VideoSource source) {
        return matchSource(source, -1L) != null;
    }

    public boolean matches(VideoSource source, long durationMs) {
        return matchSource(source, durationMs) != null;
    }

    public boolean matches(String title, String mediaUrl, String pageUrl, long durationMs) {
        return matchContext(title, mediaUrl, pageUrl, durationMs) != null;
    }

    public static List<String> parseKeywords(String raw) {
        return RuleMatcher.parseRules(raw);
    }

    public static String formatKeywords(List<String> keywords) {
        if (keywords == null || keywords.isEmpty()) {
            return "";
        }
        return String.join(", ", keywords);
    }

    private static List<String> sanitizeKeywords(List<String> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> cleaned = new ArrayList<>(rawList.size());
        Set<String> seenLower = new LinkedHashSet<>();
        for (String item : rawList) {
            if (item == null) {
                continue;
            }
            String trimmed = item.trim();
            if (!trimmed.isEmpty() && seenLower.add(trimmed.toLowerCase(Locale.ROOT))) {
                cleaned.add(trimmed);
            }
        }
        return Collections.unmodifiableList(cleaned);
    }
}
