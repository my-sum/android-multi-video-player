package com.local.multivideo.sniffer;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Matches freshly sniffed stream candidates back to an expired {@code VideoSource}.
 *
 * <p>Uses tiered matching so CDN edge rotation and path-embedded expiry tokens recover
 * reliably in the background while still protecting multi-video pages from substituting
 * an unrelated clip.</p>
 */
public final class RefreshMatch {
    static final class Candidate {
        final String url;
        final String fingerprint;
        final String formatFamily;
        final boolean fromWebView;
        final boolean changed;

        Candidate(String url, String fingerprint, String formatFamily, boolean fromWebView, boolean changed) {
            this.url = url == null ? "" : url.trim();
            this.fingerprint = fingerprint == null ? "" : fingerprint.trim();
            this.formatFamily = formatFamily == null ? "" : formatFamily.trim().toUpperCase(Locale.ROOT);
            this.fromWebView = fromWebView;
            this.changed = changed;
        }
    }

    private static final Set<String> GENERIC_FILENAMES = Set.of(
            "index.m3u8", "master.m3u8", "playlist.m3u8", "main.m3u8", "play.m3u8",
            "chunklist.m3u8", "stream.m3u8", "video.m3u8", "hls.m3u8", "live.m3u8",
            "manifest.mpd", "index.mpd", "stream.mpd",
            "video.mp4", "play.mp4", "stream.mp4", "index.mp4", "media.mp4", "file.mp4",
            "video.webm", "stream.webm"
    );

    private static final Set<String> MULTI_PART_TLDS = Set.of(
            "co.uk", "org.uk", "ac.uk", "com.cn", "net.cn", "org.cn", "gov.cn",
            "com.tw", "com.hk", "co.jp", "ne.jp", "or.jp", "com.au", "com.br", "co.kr"
    );

    private static final String[] AD_URL_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adservice.google", "/preroll/", "/pre-roll/", "/midroll/", "/advert/",
            "/ads/", "adserver.", "vast.", "vpaid."
    };

    private static final Pattern PURE_HEX_TOKEN = Pattern.compile("^[0-9a-f]{16,}$");
    private static final Pattern ALNUM_TOKEN = Pattern.compile("^(?=.*[a-z])(?=.*\\d)[a-z0-9_-]{20,}$");
    private static final Pattern UNIX_TIMESTAMP = Pattern.compile("^1\\d{8,12}$");
    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern TOKEN_KV_SEGMENT = Pattern.compile(
            ".*(?:token|sign|sig|expire|exp|auth|hash|verify|nonce|hdnts|hdnea|secret|wssecret|wstime)[=:-].*");

    private RefreshMatch() {}

    static int unique(String original, List<String> fingerprints) {
        if (original == null || original.isBlank() || fingerprints == null) return -1;
        int match = -1;
        for (int i = 0; i < fingerprints.size(); i++) {
            if (original.equals(fingerprints.get(i))) {
                if (match >= 0) return -1;
                match = i;
            }
        }
        return match;
    }

    /**
     * Extracts a compact, non-ephemeral match hint from a stream URL so a page-only lite seed
     * can still disambiguate multi-video pages without storing the full signed URL.
     */
    public static String extractMatchHint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String file = meaningfulFilename(rawUrl);
        if (!file.isEmpty()) {
            return file.length() <= 48 ? file : file.substring(file.length() - 48);
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String path = uri.getPath();
            if (path == null || path.isBlank()) {
                return null;
            }
            String[] segments = path.split("/");
            for (int i = segments.length - 1; i >= 0; i--) {
                String seg = segments[i].trim().toLowerCase(Locale.ROOT);
                if (seg.isEmpty() || GENERIC_FILENAMES.contains(seg)) {
                    continue;
                }
                if (seg.length() >= 3 && seg.length() <= 48 && !isEphemeralPathSegment(seg)
                        && !isGenericDir(seg)) {
                    return seg;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isGenericDir(String seg) {
        return switch (seg) {
            case "hls", "dash", "vod", "live", "video", "videos", "stream", "media", "play",
                 "cdn", "static", "files", "uploads", "content", "v1", "v2", "api", "mp4", "m3u8" -> true;
            default -> false;
        };
    }

    /**
     * Selects the best candidate when resolving a page-only lite seed for the first time.
     * Unlike strict refresh matching, falls back to the primary playable stream when no hint matches.
     */
    static int selectForSeedResolve(
            String matchHint,
            String formatFamily,
            List<Candidate> hits,
            Set<String> excludedUrls) {
        if (hits == null || hits.isEmpty()) {
            return -1;
        }
        Set<String> excluded = excludedUrls == null ? Set.of() : excludedUrls;
        List<Integer> usable = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Candidate c = hits.get(i);
            if (c == null || c.url.isEmpty() || isLikelyAdUrl(c.url) || excluded.contains(c.url)) {
                continue;
            }
            usable.add(i);
        }
        if (usable.isEmpty()) {
            return -1;
        }

        Map<String, Integer> bestIndexByFp = new LinkedHashMap<>();
        for (int idx : usable) {
            Candidate c = hits.get(idx);
            String fpKey = c.fingerprint.isEmpty() ? c.url.toLowerCase(Locale.ROOT) : c.fingerprint;
            Integer prev = bestIndexByFp.get(fpKey);
            if (prev == null || (!hits.get(prev).fromWebView && c.fromWebView)) {
                bestIndexByFp.put(fpKey, idx);
            }
        }
        List<Integer> deduped = new ArrayList<>(bestIndexByFp.values());

        String normalizedHint = matchHint == null ? "" : matchHint.trim().toLowerCase(Locale.ROOT);
        if (!normalizedHint.isEmpty()) {
            int hintBest = -1;
            int hintScore = -1;
            for (int idx : deduped) {
                Candidate c = hits.get(idx);
                String lowerUrl = c.url.toLowerCase(Locale.ROOT);
                boolean exactFile = normalizedHint.equals(meaningfulFilename(c.url));
                boolean pathContains = lowerUrl.contains(normalizedHint);
                if (!exactFile && !pathContains) {
                    continue;
                }
                int score = (exactFile ? 100 : 50)
                        + (formatsCompatible(formatFamily, c.formatFamily) ? 20 : 0)
                        + (c.fromWebView ? 10 : 0);
                if (score > hintScore) {
                    hintScore = score;
                    hintBest = idx;
                }
            }
            if (hintBest >= 0) {
                return hintBest;
            }
        }

        if (deduped.size() == 1) {
            return deduped.get(0);
        }

        String wantedFormat = formatFamily == null ? "" : formatFamily.trim().toUpperCase(Locale.ROOT);
        int bestIdx = deduped.get(0);
        int bestScore = Integer.MIN_VALUE;
        for (int idx : deduped) {
            Candidate c = hits.get(idx);
            int score = 0;
            if (c.fromWebView) score += 40;
            if (!wantedFormat.isEmpty() && !"OTHER".equals(wantedFormat) && wantedFormat.equals(c.formatFamily)) {
                score += 30;
            }
            if ("HLS".equals(c.formatFamily) || "DASH".equals(c.formatFamily)) {
                score += 10;
            }
            if (score > bestScore) {
                bestScore = score;
                bestIdx = idx;
            }
        }
        return bestIdx;
    }

    /**
     * Selects the best refreshed candidate index, or {@code -1} if no safe match exists.
     */
    static int selectCandidate(Candidate original, List<Candidate> hits) {
        return selectCandidate(original, hits, Set.of());
    }

    static int selectCandidate(Candidate original, List<Candidate> hits, Set<String> excludedUrls) {
        if (original == null || hits == null || hits.isEmpty()) {
            return -1;
        }
        Set<String> excluded = excludedUrls == null ? Set.of() : excludedUrls;

        List<Integer> usable = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Candidate c = hits.get(i);
            if (c == null || c.url.isEmpty() || !c.changed || isLikelyAdUrl(c.url)) {
                continue;
            }
            if (excluded.contains(c.url)) {
                continue;
            }
            usable.add(i);
        }
        if (usable.isEmpty()) {
            return -1;
        }

        // Deduplicate candidates that share the exact same fingerprint, preferring live WebView hits.
        Map<String, Integer> bestIndexByFp = new LinkedHashMap<>();
        for (int idx : usable) {
            Candidate c = hits.get(idx);
            String fpKey = c.fingerprint.isEmpty() ? c.url.toLowerCase(Locale.ROOT) : c.fingerprint;
            Integer prev = bestIndexByFp.get(fpKey);
            if (prev == null || (!hits.get(prev).fromWebView && c.fromWebView)) {
                bestIndexByFp.put(fpKey, idx);
            }
        }
        List<Integer> deduped = new ArrayList<>(bestIndexByFp.values());

        // Tier 1: Exact media fingerprint match (same host + path + stable query params).
        if (!original.fingerprint.isEmpty()) {
            int exactMatch = -1;
            int exactCount = 0;
            for (int idx : deduped) {
                if (original.fingerprint.equals(hits.get(idx).fingerprint)) {
                    exactMatch = idx;
                    exactCount++;
                }
            }
            if (exactCount == 1) {
                return exactMatch;
            }
        }

        // Tier 2a: Structural URL match (same registrable domain + path ignoring rotating tokens/CDN edge host).
        String origStruct = structuralKey(original.url);
        if (!origStruct.isEmpty()) {
            int structMatch = -1;
            int structCount = 0;
            for (int idx : deduped) {
                if (origStruct.equals(structuralKey(hits.get(idx).url))) {
                    structMatch = idx;
                    structCount++;
                }
            }
            if (structCount == 1) {
                return structMatch;
            }
        }

        // Tier 2b: Same non-generic filename + compatible format family (e.g. CDN migrated domains completely).
        String origFile = meaningfulFilename(original.url);
        if (!origFile.isEmpty()) {
            int fileMatch = -1;
            int fileCount = 0;
            for (int idx : deduped) {
                Candidate c = hits.get(idx);
                if (origFile.equals(meaningfulFilename(c.url)) && formatsCompatible(original.formatFamily, c.formatFamily)) {
                    fileMatch = idx;
                    fileCount++;
                }
            }
            if (fileCount == 1) {
                return fileMatch;
            }
        }

        // Tier 3a: Dedicated single-video page (only 1 distinct playable stream exists on the page).
        if (deduped.size() == 1) {
            return deduped.get(0);
        }

        // Tier 3b: Multi-hit page where live WebView captured uniquely 1 distinct stream while others were static HTML noise.
        List<Integer> webViewOnly = new ArrayList<>();
        for (int idx : deduped) {
            if (hits.get(idx).fromWebView) {
                webViewOnly.add(idx);
            }
        }
        if (webViewOnly.size() == 1) {
            Candidate soleLive = hits.get(webViewOnly.get(0));
            if (formatsCompatible(original.formatFamily, soleLive.formatFamily)) {
                return webViewOnly.get(0);
            }
        }

        // Tier 3c: Unique format-family match (e.g., original is HLS and page has 1 HLS main stream + 1 MP4 background clip).
        if (!original.formatFamily.isEmpty() && !"OTHER".equals(original.formatFamily)) {
            List<Integer> pool = webViewOnly.isEmpty() ? deduped : webViewOnly;
            int formatMatch = -1;
            int formatCount = 0;
            for (int idx : pool) {
                if (original.formatFamily.equals(hits.get(idx).formatFamily)) {
                    formatMatch = idx;
                    formatCount++;
                }
            }
            if (formatCount == 1) {
                return formatMatch;
            }
        }

        // Tier 3d: Unique registrable-domain + format match if all other hits come from unrelated hosts.
        String origRoot = registrableDomain(original.url);
        if (!origRoot.isEmpty()) {
            List<Integer> pool = webViewOnly.isEmpty() ? deduped : webViewOnly;
            int hostMatch = -1;
            int hostCount = 0;
            for (int idx : pool) {
                Candidate c = hits.get(idx);
                if (origRoot.equals(registrableDomain(c.url)) && formatsCompatible(original.formatFamily, c.formatFamily)) {
                    hostMatch = idx;
                    hostCount++;
                }
            }
            if (hostCount == 1) {
                return hostMatch;
            }
        }

        // Multiple unrelated streams of the same format on a multi-video page -> refuse ambiguous substitution.
        return -1;
    }

    static boolean isLikelyAdUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        String lower = rawUrl.toLowerCase(Locale.ROOT);
        for (String kw : AD_URL_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    static String structuralKey(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String root = registrableDomainFromHost(uri.getHost());
            String path = uri.getPath();
            if (root.isEmpty() || path == null || path.isBlank()) {
                return "";
            }
            String[] segments = path.split("/");
            List<String> kept = new ArrayList<>();
            int lastNonEmpty = -1;
            for (int i = segments.length - 1; i >= 0; i--) {
                if (!segments[i].isBlank()) {
                    lastNonEmpty = i;
                    break;
                }
            }
            for (int i = 0; i < segments.length; i++) {
                String seg = segments[i].trim().toLowerCase(Locale.ROOT);
                if (seg.isEmpty()) {
                    continue;
                }
                boolean isLast = (i == lastNonEmpty);
                if (!isLast && isEphemeralPathSegment(seg)) {
                    continue;
                }
                kept.add(seg);
            }
            if (kept.isEmpty()) {
                return "";
            }
            return root + "/" + String.join("/", kept);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean isEphemeralPathSegment(String lowerSeg) {
        if (UNIX_TIMESTAMP.matcher(lowerSeg).matches()) {
            return true;
        }
        if (UUID_SEGMENT.matcher(lowerSeg).matches()) {
            return true;
        }
        if (PURE_HEX_TOKEN.matcher(lowerSeg).matches()) {
            return true;
        }
        if (ALNUM_TOKEN.matcher(lowerSeg).matches()) {
            return true;
        }
        return TOKEN_KV_SEGMENT.matcher(lowerSeg).matches();
    }

    static String meaningfulFilename(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String path = uri.getPath();
            if (path == null || path.isBlank()) {
                return "";
            }
            int slash = path.lastIndexOf('/');
            String file = (slash >= 0 ? path.substring(slash + 1) : path).trim().toLowerCase(Locale.ROOT);
            if (file.isEmpty() || !file.contains(".") || GENERIC_FILENAMES.contains(file)) {
                return "";
            }
            int dot = file.lastIndexOf('.');
            String stem = dot > 0 ? file.substring(0, dot) : file;
            if (stem.length() < 3 || isEphemeralPathSegment(stem)) {
                return "";
            }
            return file;
        } catch (Exception ignored) {
            return "";
        }
    }

    static String registrableDomain(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        try {
            return registrableDomainFromHost(URI.create(rawUrl.trim()).getHost());
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String registrableDomainFromHost(String host) {
        if (host == null || host.isBlank()) {
            return "";
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        String[] parts = lower.split("\\.");
        if (parts.length <= 2) {
            return lower;
        }
        String lastTwo = parts[parts.length - 2] + "." + parts[parts.length - 1];
        if (MULTI_PART_TLDS.contains(lastTwo) && parts.length >= 3) {
            return parts[parts.length - 3] + "." + lastTwo;
        }
        return lastTwo;
    }

    private static boolean formatsCompatible(String origFormat, String candFormat) {
        if (origFormat == null || origFormat.isEmpty() || "OTHER".equals(origFormat)) {
            return true;
        }
        if (candFormat == null || candFormat.isEmpty() || "OTHER".equals(candFormat)) {
            return true;
        }
        return origFormat.equalsIgnoreCase(candFormat);
    }
}
