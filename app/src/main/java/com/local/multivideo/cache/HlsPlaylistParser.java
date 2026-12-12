package com.local.multivideo.cache;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java HLS (.m3u8) parser and offline playlist rewriter.
 *
 * <p>Supports:
 * <ul>
 *   <li>Master playlist variant selection (highest bandwidth playable variant).</li>
 *   <li>Media playlist parsing with VOD/live detection, {@code #EXT-X-KEY},
 *       {@code #EXT-X-MAP}, {@code #EXT-X-BYTERANGE}, and relative URI resolution.</li>
 *   <li>Rewriting a fully self-contained offline {@code index.m3u8} referencing local
 *       relative filenames ({@code key_0.bin}, {@code init_0.mp4}, {@code seg_00000.ts}).</li>
 * </ul>
 */
public final class HlsPlaylistParser {
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern BANDWIDTH_ATTR = Pattern.compile("BANDWIDTH=(\\d+)");

    private HlsPlaylistParser() {}

    public static final class Variant {
        public final String url;
        public final long bandwidth;

        public Variant(String url, long bandwidth) {
            this.url = url;
            this.bandwidth = bandwidth;
        }
    }

    public static final class ResourceItem {
        public final String remoteUrl;
        public final String localName;
        public final long rangeStart;
        public final long rangeLength;

        public ResourceItem(String remoteUrl, String localName, long rangeStart, long rangeLength) {
            this.remoteUrl = remoteUrl;
            this.localName = localName;
            this.rangeStart = rangeStart;
            this.rangeLength = rangeLength;
        }

        public boolean hasByteRange() {
            return rangeLength > 0 && rangeStart >= 0;
        }
    }

    public static final class ParsedMediaPlaylist {
        public final boolean isLive;
        public final List<ResourceItem> resources;
        public final String rewrittenPlaylist;

        public ParsedMediaPlaylist(boolean isLive, List<ResourceItem> resources, String rewrittenPlaylist) {
            this.isLive = isLive;
            this.resources = Collections.unmodifiableList(resources);
            this.rewrittenPlaylist = rewrittenPlaylist;
        }
    }

    public static boolean isMasterPlaylist(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return text.contains("#EXT-X-STREAM-INF");
    }

    public static String selectBestVariantUrl(String masterText, String baseUrl) {
        List<Variant> variants = parseMasterVariants(masterText, baseUrl);
        if (variants.isEmpty()) {
            return null;
        }
        Variant best = variants.get(0);
        for (int i = 1; i < variants.size(); i++) {
            Variant candidate = variants.get(i);
            if (candidate.bandwidth > best.bandwidth) {
                best = candidate;
            }
        }
        return best.url;
    }

    public static List<Variant> parseMasterVariants(String masterText, String baseUrl) {
        if (masterText == null || masterText.isBlank()) {
            return Collections.emptyList();
        }
        String[] lines = masterText.split("\\r?\\n");
        List<Variant> result = new ArrayList<>();
        long pendingBandwidth = -1L;
        boolean expectingUrl = false;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = extractBandwidth(line);
                expectingUrl = true;
            } else if (!line.startsWith("#") && expectingUrl) {
                String resolved = resolveUrl(baseUrl, line);
                if (!resolved.isBlank()) {
                    result.add(new Variant(resolved, Math.max(0L, pendingBandwidth)));
                }
                expectingUrl = false;
                pendingBandwidth = -1L;
            }
        }
        return result;
    }

    public static ParsedMediaPlaylist parseAndRewriteMediaPlaylist(String playlistText, String baseUrl) {
        if (playlistText == null || playlistText.isBlank()) {
            return new ParsedMediaPlaylist(true, Collections.emptyList(), "");
        }
        String[] lines = playlistText.split("\\r?\\n");
        boolean hasEndList = false;
        boolean declaredVod = false;
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.equals("#EXT-X-ENDLIST")) {
                hasEndList = true;
            } else if (trimmed.equalsIgnoreCase("#EXT-X-PLAYLIST-TYPE:VOD")) {
                declaredVod = true;
            }
        }
        boolean isLive = !hasEndList && !declaredVod;

        List<ResourceItem> resources = new ArrayList<>();
        Map<String, String> keyUrlToLocal = new LinkedHashMap<>();
        Map<String, String> mapUrlToLocal = new LinkedHashMap<>();
        StringBuilder rewritten = new StringBuilder(playlistText.length() + 256);

        long pendingRangeLength = -1L;
        long pendingRangeStart = -1L;
        long lastRangeEnd = 0L;
        int segmentIndex = 0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                String spec = line.substring("#EXT-X-BYTERANGE:".length()).trim();
                int at = spec.indexOf('@');
                try {
                    if (at > 0) {
                        pendingRangeLength = Long.parseLong(spec.substring(0, at).trim());
                        pendingRangeStart = Long.parseLong(spec.substring(at + 1).trim());
                    } else {
                        pendingRangeLength = Long.parseLong(spec);
                        pendingRangeStart = lastRangeEnd;
                    }
                    lastRangeEnd = pendingRangeStart + pendingRangeLength;
                } catch (NumberFormatException ignored) {
                    pendingRangeLength = -1L;
                    pendingRangeStart = -1L;
                }
                // Omit BYTERANGE in rewritten offline playlist because each segment is materialized cleanly.
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                String updatedLine = rewriteUriAttribute(line, baseUrl, keyUrlToLocal, resources, "key_", ".bin");
                rewritten.append(updatedLine).append('\n');
                continue;
            }
            if (line.startsWith("#EXT-X-MAP:")) {
                String updatedLine = rewriteMapAttribute(line, baseUrl, mapUrlToLocal, resources);
                rewritten.append(updatedLine).append('\n');
                continue;
            }
            if (line.startsWith("#")) {
                rewritten.append(line).append('\n');
                continue;
            }
            String resolved = resolveUrl(baseUrl, line);
            if (resolved.isBlank()) {
                pendingRangeLength = -1L;
                pendingRangeStart = -1L;
                continue;
            }
            String ext = segmentExtension(resolved);
            String localName = String.format(Locale.US, "seg_%05d%s", segmentIndex++, ext);
            resources.add(new ResourceItem(resolved, localName, pendingRangeStart, pendingRangeLength));
            pendingRangeLength = -1L;
            pendingRangeStart = -1L;
            rewritten.append(localName).append('\n');
        }

        if (!hasEndList && declaredVod) {
            rewritten.append("#EXT-X-ENDLIST\n");
        }
        return new ParsedMediaPlaylist(isLive, resources, rewritten.toString());
    }

    private static String rewriteUriAttribute(
            String line,
            String baseUrl,
            Map<String, String> urlToLocal,
            List<ResourceItem> resources,
            String prefix,
            String ext) {
        Matcher m = URI_ATTR.matcher(line);
        if (!m.find()) {
            return line;
        }
        String rawUri = m.group(1);
        String resolved = resolveUrl(baseUrl, rawUri);
        if (resolved.isBlank()) {
            return line;
        }
        String localName = urlToLocal.get(resolved);
        if (localName == null) {
            localName = prefix + urlToLocal.size() + ext;
            urlToLocal.put(resolved, localName);
            resources.add(new ResourceItem(resolved, localName, -1L, -1L));
        }
        return m.replaceFirst(Matcher.quoteReplacement("URI=\"" + localName + "\""));
    }

    private static String rewriteMapAttribute(
            String line,
            String baseUrl,
            Map<String, String> urlToLocal,
            List<ResourceItem> resources) {
        Matcher m = URI_ATTR.matcher(line);
        if (!m.find()) {
            return line;
        }
        String rawUri = m.group(1);
        String resolved = resolveUrl(baseUrl, rawUri);
        if (resolved.isBlank()) {
            return line;
        }
        long rangeStart = -1L;
        long rangeLength = -1L;
        String cleanLine = line;
        Matcher br = Pattern.compile(",?\\s*BYTERANGE=\"(\\d+)(?:@(\\d+))?\"").matcher(line);
        if (br.find()) {
            try {
                rangeLength = Long.parseLong(br.group(1));
                rangeStart = br.group(2) != null ? Long.parseLong(br.group(2)) : 0L;
            } catch (NumberFormatException ignored) {
                rangeLength = -1L;
                rangeStart = -1L;
            }
            cleanLine = br.replaceFirst("");
        }
        String mapKey = resolved + "|" + rangeStart + "|" + rangeLength;
        String localName = urlToLocal.get(mapKey);
        if (localName == null) {
            localName = "init_" + urlToLocal.size() + ".mp4";
            urlToLocal.put(mapKey, localName);
            resources.add(new ResourceItem(resolved, localName, rangeStart, rangeLength));
        }
        Matcher m2 = URI_ATTR.matcher(cleanLine);
        if (m2.find()) {
            return m2.replaceFirst(Matcher.quoteReplacement("URI=\"" + localName + "\""));
        }
        return cleanLine;
    }

    private static long extractBandwidth(String line) {
        Matcher m = BANDWIDTH_ATTR.matcher(line);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0L;
    }

    private static String segmentExtension(String url) {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        int h = path.indexOf('#');
        if (h >= 0) {
            path = path.substring(0, h);
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".m4s")) return ".m4s";
        if (lower.endsWith(".mp4")) return ".mp4";
        if (lower.endsWith(".aac")) return ".aac";
        return ".ts";
    }

    public static String resolveUrl(String baseUrl, String ref) {
        if (ref == null || ref.isBlank()) {
            return "";
        }
        String trimmed = ref.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            return trimmed;
        }
        try {
            URI base = URI.create(baseUrl.trim());
            if (trimmed.startsWith("//")) {
                String scheme = base.getScheme() == null ? "https" : base.getScheme();
                return scheme + ":" + trimmed;
            }
            return base.resolve(trimmed).toString();
        } catch (Exception ignored) {
            return trimmed;
        }
    }
}
