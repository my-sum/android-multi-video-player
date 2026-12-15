package com.local.multivideo.discovery;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Automatically identifies video/content detail pages on sites whose URL structure does not
 * contain obvious keywords like {@code /video/} or {@code /watch}.
 *
 * <p>Groups same-page extracted links by their normalized URL skeleton (e.g.
 * {@code /archives/{num}.html}, {@code /item/{slug}}, {@code /index.php?id={val}&m=detail}).
 * When a dynamic-variable skeleton repeats across multiple items (&ge; 4 cards) and exhibits
 * content-card signals (thumbnails, durations, or descriptive titles) rather than pagination/nav,
 * {@link ExtractedLink.LinkKind#UNKNOWN} links in that cluster are promoted to
 * {@link ExtractedLink.LinkKind#VIDEO_CANDIDATE}.</p>
 */
public final class LinkPatternClusterer {
    private static final int MIN_CLUSTER_SIZE = 4;

    private static final Pattern DIGITS_ONLY = Pattern.compile("^\\d+$");
    private static final Pattern HEX_OR_UUID = Pattern.compile("^[0-9a-f]{8,}$|^[0-9a-f]{8}-[0-9a-f-]{16,}$");
    private static final Pattern ALNUM_ID = Pattern.compile("^(?=.*[a-z])(?=.*\\d)[a-z0-9_-]{5,}$");
    private static final Pattern LONG_SLUG = Pattern.compile("^[a-z0-9_-]{10,}$");
    private static final Pattern TRAILING_DIGITS = Pattern.compile("^([a-z_-]{1,16})\\d{2,}$");

    private static final String[] PAGINATION_PARAMS = {
            "page", "p", "pg", "pn", "offset", "cursor", "start", "sort", "order", "tab"
    };

    private static final String[] NAV_PATH_SEGMENTS = {
            "category", "categories", "cat", "tag", "tags", "channel", "channels",
            "page", "list", "type", "types", "sort", "author", "user", "users",
            "actor", "actors", "star", "stars", "search", "login", "register", "help", "about"
    };

    private LinkPatternClusterer() {}

    /**
     * Promotes {@link ExtractedLink.LinkKind#UNKNOWN} links belonging to repeated content-card URL
     * clusters into {@link ExtractedLink.LinkKind#VIDEO_CANDIDATE}.
     */
    public static List<ExtractedLink> promoteVideoCandidates(List<ExtractedLink> links) {
        if (links == null || links.size() < MIN_CLUSTER_SIZE) {
            return links == null ? Collections.emptyList() : links;
        }

        Map<String, List<Integer>> clusters = new LinkedHashMap<>();
        for (int i = 0; i < links.size(); i++) {
            ExtractedLink link = links.get(i);
            if (link == null || link.url.isEmpty()) {
                continue;
            }
            String skeleton = urlSkeleton(link.url);
            if (skeleton == null) {
                continue;
            }
            clusters.computeIfAbsent(skeleton, k -> new ArrayList<>()).add(i);
        }

        boolean[] promote = new boolean[links.size()];
        for (Map.Entry<String, List<Integer>> entry : clusters.entrySet()) {
            String skeleton = entry.getKey();
            List<Integer> indices = entry.getValue();
            if (indices.size() < MIN_CLUSTER_SIZE || isLikelyNavOrPaginationSkeleton(skeleton)) {
                continue;
            }

            int thumbCount = 0;
            int durationCount = 0;
            int descriptiveTitleCount = 0;
            int categoryCount = 0;
            int alreadyVideoCount = 0;

            for (int idx : indices) {
                ExtractedLink link = links.get(idx);
                if (link.hasThumbnailHint) thumbCount++;
                if (link.hasDurationHint) durationCount++;
                if (isDescriptiveTitle(link.anchorText)) descriptiveTitleCount++;
                if (link.kind == ExtractedLink.LinkKind.CATEGORY) categoryCount++;
                if (link.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) alreadyVideoCount++;
            }

            int n = indices.size();
            // Do not override clusters that are predominantly category/navigation links.
            if (categoryCount * 2 > n) {
                continue;
            }

            boolean strongCardSignals = durationCount >= 2
                    || (thumbCount * 5 >= n * 2) // >= 40% have thumbnail hints
                    || (alreadyVideoCount >= 2)
                    || (descriptiveTitleCount * 5 >= n * 3 && n >= 5); // >= 60% descriptive titles

            if (!strongCardSignals) {
                continue;
            }

            for (int idx : indices) {
                ExtractedLink link = links.get(idx);
                if (link.kind == ExtractedLink.LinkKind.UNKNOWN
                        && !link.inNavChrome
                        && link.videoFeatureScore > LinkHeuristicScorer.SCORE_HEAVY_NOISE_PENALTY) {
                    promote[idx] = true;
                }
            }
        }

        List<ExtractedLink> result = new ArrayList<>(links.size());
        for (int i = 0; i < links.size(); i++) {
            ExtractedLink link = links.get(i);
            if (promote[i]) {
                int boostedScore = link.videoFeatureScore + LinkHeuristicScorer.SCORE_CLUSTER_PROMOTED;
                result.add(link.withKindAndScore(ExtractedLink.LinkKind.VIDEO_CANDIDATE, boostedScore));
            } else {
                result.add(link);
            }
        }
        return result;
    }

    /**
     * Produces a structural skeleton for URLs containing at least one dynamic identifier segment or
     * query parameter. Returns {@code null} for static hub URLs without dynamic segments.
     */
    static String urlSkeleton(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            String path = uri.getPath();
            if (path == null) {
                path = "/";
            }

            boolean hasDynamic = false;
            String[] segments = path.split("/");
            StringBuilder pathOut = new StringBuilder();
            for (String rawSeg : segments) {
                if (rawSeg.isEmpty()) {
                    continue;
                }
                String lower = rawSeg.toLowerCase(Locale.ROOT);
                String normalizedSeg = normalizeSegment(lower);
                if (!normalizedSeg.equals(lower)) {
                    hasDynamic = true;
                }
                pathOut.append('/').append(normalizedSeg);
            }
            if (pathOut.length() == 0) {
                pathOut.append('/');
            }

            String query = uri.getRawQuery();
            StringBuilder queryOut = new StringBuilder();
            if (query != null && !query.isBlank()) {
                String[] pairs = query.split("&");
                List<String> keys = new ArrayList<>();
                for (String pair : pairs) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String k = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT).trim();
                    String v = eq >= 0 ? pair.substring(eq + 1).trim() : "";
                    if (k.isEmpty() || isPaginationParam(k)) {
                        continue;
                    }
                    if (!v.isEmpty() && isDynamicValue(v.toLowerCase(Locale.ROOT))) {
                        keys.add(k + "={val}");
                        hasDynamic = true;
                    } else if (!v.isEmpty()) {
                        keys.add(k + "=" + v.toLowerCase(Locale.ROOT));
                    } else {
                        keys.add(k);
                    }
                }
                if (!keys.isEmpty()) {
                    Collections.sort(keys);
                    queryOut.append('?').append(String.join("&", keys));
                }
            }

            if (!hasDynamic) {
                return null;
            }
            return host.toLowerCase(Locale.ROOT) + pathOut + queryOut;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeSegment(String lowerSeg) {
        String ext = "";
        String stem = lowerSeg;
        int dot = lowerSeg.lastIndexOf('.');
        if (dot > 0 && dot < lowerSeg.length() - 1) {
            String maybeExt = lowerSeg.substring(dot + 1);
            if (maybeExt.equals("html") || maybeExt.equals("htm") || maybeExt.equals("php")
                    || maybeExt.equals("aspx") || maybeExt.equals("jsp")) {
                ext = "." + maybeExt;
                stem = lowerSeg.substring(0, dot);
            }
        }
        if (DIGITS_ONLY.matcher(stem).matches()) {
            return "{num}" + ext;
        }
        if (HEX_OR_UUID.matcher(stem).matches()) {
            return "{hex}" + ext;
        }
        if (ALNUM_ID.matcher(stem).matches()) {
            return "{id}" + ext;
        }
        var trailing = TRAILING_DIGITS.matcher(stem);
        if (trailing.matches()) {
            return trailing.group(1) + "{num}" + ext;
        }
        if (LONG_SLUG.matcher(stem).matches() && (stem.contains("-") || stem.contains("_"))) {
            return "{slug}" + ext;
        }
        // Encoded UTF-8 titles (e.g. %E4%B8%AD%E6%96%87) in detail paths
        if (stem.contains("%") && stem.length() >= 9) {
            return "{slug}" + ext;
        }
        return lowerSeg;
    }

    private static boolean isDynamicValue(String lowerVal) {
        return DIGITS_ONLY.matcher(lowerVal).matches()
                || HEX_OR_UUID.matcher(lowerVal).matches()
                || ALNUM_ID.matcher(lowerVal).matches()
                || lowerVal.length() >= 8;
    }

    private static boolean isPaginationParam(String lowerKey) {
        for (String p : PAGINATION_PARAMS) {
            if (p.equals(lowerKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLikelyNavOrPaginationSkeleton(String skeleton) {
        int queryIdx = skeleton.indexOf('?');
        String path = queryIdx >= 0 ? skeleton.substring(0, queryIdx) : skeleton;
        String[] parts = path.split("/");
        // parts[0] is host
        for (int i = 1; i < parts.length; i++) {
            String seg = parts[i];
            for (String nav : NAV_PATH_SEGMENTS) {
                if (seg.equals(nav)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isDescriptiveTitle(String anchorText) {
        if (anchorText == null || anchorText.isBlank()) {
            return false;
        }
        String trimmed = anchorText.trim();
        if (trimmed.length() < 6) {
            return false;
        }
        return !DIGITS_ONLY.matcher(trimmed).matches();
    }
}
