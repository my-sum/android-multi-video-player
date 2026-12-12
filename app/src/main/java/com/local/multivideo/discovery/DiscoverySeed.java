package com.local.multivideo.discovery;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * User-configured discovery seed ("母网页") with targeted preference and block keywords.
 */
public final class DiscoverySeed {
    public static final int DEFAULT_MAX_DEPTH = 3;
    public static final int MIN_DEPTH = 1;
    public static final int MAX_DEPTH = 5;

    public final String id;
    public final String name;
    public final String startUrl;
    public final List<String> preferKeywords;
    public final List<String> blockKeywords;
    public final int maxDepth;
    public final boolean enabled;
    public final long createdAt;
    public final long updatedAt;

    public DiscoverySeed(String id, String name, String startUrl,
                         List<String> preferKeywords, List<String> blockKeywords,
                         int maxDepth, boolean enabled, long createdAt, long updatedAt) {
        String normalizedUrl = normalizeStartUrl(startUrl);
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id.trim();
        this.startUrl = normalizedUrl;
        this.name = (name == null || name.isBlank()) ? defaultNameFromUrl(normalizedUrl) : name.trim();
        this.preferKeywords = sanitizeKeywords(preferKeywords);
        this.blockKeywords = sanitizeKeywords(blockKeywords);
        this.maxDepth = Math.max(MIN_DEPTH, Math.min(MAX_DEPTH, maxDepth <= 0 ? DEFAULT_MAX_DEPTH : maxDepth));
        this.enabled = enabled;
        long now = System.currentTimeMillis();
        this.createdAt = createdAt > 0L ? createdAt : now;
        this.updatedAt = updatedAt > 0L ? updatedAt : now;
    }

    public static DiscoverySeed create(String startUrl, String name,
                                       String rawPreferKeywords, String rawBlockKeywords,
                                       int maxDepth) {
        long now = System.currentTimeMillis();
        return new DiscoverySeed(
                null,
                name,
                startUrl,
                parseKeywords(rawPreferKeywords),
                parseKeywords(rawBlockKeywords),
                maxDepth,
                true,
                now,
                now);
    }

    public DiscoverySeed withEnabled(boolean newEnabled) {
        return new DiscoverySeed(id, name, startUrl, preferKeywords, blockKeywords,
                maxDepth, newEnabled, createdAt, System.currentTimeMillis());
    }

    public DiscoverySeed withUpdatedPreferences(String newName, String newStartUrl,
                                                List<String> newPrefer, List<String> newBlock,
                                                int newMaxDepth) {
        return new DiscoverySeed(id, newName, newStartUrl, newPrefer, newBlock,
                newMaxDepth, enabled, createdAt, System.currentTimeMillis());
    }

    public boolean isValid() {
        String lower = startUrl.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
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

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("name", name);
        obj.put("startUrl", startUrl);
        obj.put("preferKeywords", toJsonArray(preferKeywords));
        obj.put("blockKeywords", toJsonArray(blockKeywords));
        obj.put("maxDepth", maxDepth);
        obj.put("enabled", enabled);
        obj.put("createdAt", createdAt);
        obj.put("updatedAt", updatedAt);
        return obj;
    }

    public static DiscoverySeed fromJson(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        String startUrl = obj.optString("startUrl", "");
        if (startUrl.isBlank()) {
            return null;
        }
        DiscoverySeed seed = new DiscoverySeed(
                obj.optString("id", null),
                obj.optString("name", null),
                startUrl,
                fromJsonArray(obj.optJSONArray("preferKeywords")),
                fromJsonArray(obj.optJSONArray("blockKeywords")),
                obj.optInt("maxDepth", DEFAULT_MAX_DEPTH),
                obj.optBoolean("enabled", true),
                obj.optLong("createdAt", 0L),
                obj.optLong("updatedAt", 0L));
        return seed.isValid() ? seed : null;
    }

    private static JSONArray toJsonArray(List<String> list) {
        JSONArray array = new JSONArray();
        for (String item : list) {
            array.put(item);
        }
        return array;
    }

    private static List<String> fromJsonArray(JSONArray array) {
        if (array == null || array.length() == 0) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "").trim();
            if (!value.isEmpty()) {
                list.add(value);
            }
        }
        return list;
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

    private static String normalizeStartUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "https://" + trimmed;
        }
        return trimmed;
    }

    private static String defaultNameFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "视频源";
        }
        try {
            String host = Uri.parse(url).getHost();
            if (host != null && !host.isBlank()) {
                return host;
            }
        } catch (Exception ignored) {
        }
        return url;
    }
}
