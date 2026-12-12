package com.local.multivideo.archive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * User-defined permanent archive category with partial-title keyword matching rules.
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
     * Returns the first keyword partially contained (case-insensitive substring) in {@code title},
     * or {@code null} if auto-archiving is disabled or nothing matches.
     */
    public String findMatchingKeyword(String title) {
        return autoArchiveEnabled ? matchTitle(title) : null;
    }

    /** An explicit scan uses the current keywords even for a manual-only category. */
    public String matchTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        for (String kw : effectiveKeywords()) {
            if (kw == null || kw.isBlank()) {
                continue;
            }
            if (lowerTitle.contains(kw.toLowerCase(Locale.ROOT))) {
                return kw;
            }
        }
        return null;
    }

    public static List<String> parseKeywords(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        String[] parts = raw.split("[,，;；、\\r\\n\\t]+|\\s+");
        List<String> result = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        for (String part : parts) {
            String clean = part.trim();
            if (clean.isEmpty()) {
                continue;
            }
            String lower = clean.toLowerCase(Locale.ROOT);
            if (seenLower.add(lower)) {
                result.add(clean);
            }
        }
        return Collections.unmodifiableList(result);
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
