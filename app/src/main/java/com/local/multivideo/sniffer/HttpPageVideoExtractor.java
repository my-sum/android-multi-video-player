package com.local.multivideo.sniffer;

import android.net.Uri;
import android.webkit.CookieManager;

import com.local.multivideo.core.VideoSource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Pure background-thread HTTP video extractor driven by a saved main page URL ({@code pageUrl}).
 *
 * <p>Runs 100% off the UI thread with zero WebView overhead: fetches full page HTML (gzip-aware,
 * up to 512 KB) with live session cookies, extracts direct/escaped/JSON/DOM video URLs, and
 * optionally follows up to two embedded player {@code <iframe>} URLs over pure HTTP.</p>
 */
public final class HttpPageVideoExtractor {
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 7_000;
    private static final int MAX_HTML_BYTES = 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_IFRAME_HOPS = 2;
    private static final int MAX_URLS = 16;

    private static final Pattern TITLE_PATTERN = Pattern.compile(
            "<title[^>]*>([^<]{1,200})</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern META_DESC_ATTR_FIRST = Pattern.compile(
            "<meta\\b[^>]*\\b(?:name|property)\\s*=\\s*[\"'](?:description|og:description|twitter:description)[\"'][^>]*\\bcontent\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern META_DESC_CONTENT_FIRST = Pattern.compile(
            "<meta\\b[^>]*\\bcontent\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')[^>]*\\b(?:name|property)\\s*=\\s*[\"'](?:description|og:description|twitter:description)[\"']",
            Pattern.CASE_INSENSITIVE);

    public static final class PageExtractionResult {
        public final List<VideoSource> sources;
        public final String pageDescription;

        public PageExtractionResult(List<VideoSource> sources, String pageDescription) {
            this.sources = sources == null ? Collections.emptyList() : sources;
            this.pageDescription = pageDescription == null ? "" : pageDescription.trim();
        }
    }

    private static final Pattern META_VIDEO_PATTERN = Pattern.compile(
            "<meta[^>]+(?:property|name)=[\"'](?:og:video|og:video:url|og:video:secure_url|twitter:player:stream)[\"'][^>]+content=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TAG_SRC_PATTERN = Pattern.compile(
            "<(?:video|source)[^>]+(?:src|data-src|data-url|data-video-url)=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern JSON_MEDIA_FIELD_PATTERN = Pattern.compile(
            "[\"']?(?:contentUrl|playUrl|videoUrl|video_url|hlsUrl|hls_url|m3u8Url|m3u8_url|streamUrl|stream_url|mp4Url|play_url|src|file|url)[\"']?\\s*:\\s*[\"']([^\"']{8,1200})[\"']",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BASE64_HTTP_URL_PATTERN = Pattern.compile(
            "[\"'](aHR0c[A-Za-z0-9+/=_-]{16,1000})[\"']");

    private static final Pattern VIDEO_TAG_SIGNAL_PATTERN = Pattern.compile(
            "<video\\b|<meta[^>]+property=[\"']og:video",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ABSOLUTE_MEDIA_URL_PATTERN = Pattern.compile(
            "(?:https?(?:\\\\u002[fF]|\\\\/|/){2}|//)[^\\s\"'<>\\\\]+?\\.(?:m3u8|mpd|mp4|webm|m4v)(?:(?:\\?|\\\\u003[fF])[^\\s\"'<>\\\\]*)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ENCODED_MEDIA_URL_PATTERN = Pattern.compile(
            "https?%3[aA]%2[fF]%2[fF][^\\s\"'<>\\\\&]+?\\.(?:m3u8|mpd|mp4|webm|m4v)(?:%3[fF][^\\s\"'<>\\\\]*)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern IFRAME_SRC_PATTERN = Pattern.compile(
            "<iframe[^>]+(?:src|data-src)=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    private static final String[] IGNORED_IFRAME_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "googletagmanager.com",
            "googleadservices.com", "facebook.com/plugins", "ads.", "adserver.",
            "analytics.", "tracker.", "recaptcha", "hcaptcha", "turnstile", "comment"
    };

    private static final String[] PLAYER_IFRAME_HINTS = {
            "player", "embed", "video", "/play", "stream", "vod", "hls", "m3u8", "dp", "artplayer"
    };

    private HttpPageVideoExtractor() {}

    public static List<VideoSource> extractFromPageUrl(
            String pageUrl,
            String titleHint,
            Map<String, String> requestHeaders,
            String fallbackUserAgent) {
        return extractDetailedFromPageUrl(pageUrl, titleHint, requestHeaders, fallbackUserAgent).sources;
    }

    public static PageExtractionResult extractDetailedFromPageUrl(
            String pageUrl,
            String titleHint,
            Map<String, String> requestHeaders,
            String fallbackUserAgent) {
        if (pageUrl == null || pageUrl.isBlank()) {
            return new PageExtractionResult(Collections.emptyList(), "");
        }
        String effectiveUa = resolveUserAgent(requestHeaders, fallbackUserAgent);
        FetchResult mainPage = fetchUrl(pageUrl, requestHeaders, null, effectiveUa);
        if (mainPage == null) {
            return new PageExtractionResult(Collections.emptyList(), "");
        }

        // Direct media redirect (pageUrl itself redirects straight to a video stream).
        String directMime = VideoSniffer.detectMimeFromUrl(Uri.parse(mainPage.finalUrl));
        if (directMime == null) {
            directMime = VideoSniffer.normalizeMime(mainPage.contentType);
        }
        if (directMime != null) {
            Map<String, String> merged = VideoSniffer.collectHeaders(
                    mainPage.finalUrl, requestHeaders, pageUrl, effectiveUa);
            String title = VideoSniffer.resolveTitle(titleHint, Uri.parse(mainPage.finalUrl));
            return new PageExtractionResult(
                    Collections.singletonList(
                            VideoSource.web(mainPage.finalUrl, title, directMime, merged, pageUrl, null)),
                    "");
        }

        if (mainPage.body == null || mainPage.body.isBlank()) {
            return new PageExtractionResult(Collections.emptyList(), "");
        }

        String resolvedTitle = resolvePageTitle(titleHint, mainPage.body);
        String pageDescription = extractPageDescription(mainPage.body);
        Set<String> foundUrls = new LinkedHashSet<>(extractMediaUrlsFromHtml(mainPage.body, mainPage.finalUrl));

        // If main HTML didn't expose direct video URLs, follow up to 2 player embed iframes over pure HTTP.
        if (foundUrls.isEmpty()) {
            List<String> iframeUrls = extractPlayerIframeUrls(mainPage.body, mainPage.finalUrl);
            int tried = 0;
            for (String iframeUrl : iframeUrls) {
                if (tried >= MAX_IFRAME_HOPS || foundUrls.size() >= MAX_URLS) {
                    break;
                }
                tried++;
                FetchResult iframePage = fetchUrl(iframeUrl, requestHeaders, mainPage.finalUrl, effectiveUa);
                if (iframePage == null) {
                    continue;
                }
                String iframeDirectMime = VideoSniffer.detectMimeFromUrl(Uri.parse(iframePage.finalUrl));
                if (iframeDirectMime == null) {
                    iframeDirectMime = VideoSniffer.normalizeMime(iframePage.contentType);
                }
                if (iframeDirectMime != null) {
                    foundUrls.add(iframePage.finalUrl);
                } else if (iframePage.body != null && !iframePage.body.isBlank()) {
                    foundUrls.addAll(extractMediaUrlsFromHtml(iframePage.body, iframePage.finalUrl));
                }
            }
        }

        if (foundUrls.isEmpty()) {
            return new PageExtractionResult(Collections.emptyList(), pageDescription);
        }

        List<VideoSource> sources = new ArrayList<>(foundUrls.size());
        for (String mediaUrl : foundUrls) {
            Uri uri = Uri.parse(mediaUrl);
            if (!VideoSniffer.isHttpUrl(uri) || VideoSniffer.isIgnoredResource(uri)) {
                continue;
            }
            String mime = VideoSniffer.detectMimeFromUrl(uri);
            Map<String, String> mergedHeaders = VideoSniffer.collectHeaders(
                    mediaUrl, requestHeaders, pageUrl, effectiveUa);
            String title = VideoSniffer.resolveTitle(resolvedTitle, uri);
            VideoSource source = VideoSource.web(mediaUrl, title, mime, mergedHeaders, pageUrl, null);
            if ("HLS".equals(source.formatBadge()) || "DASH".equals(source.formatBadge())) {
                sources.add(0, source);
            } else {
                sources.add(source);
            }
        }
        return new PageExtractionResult(sources, pageDescription);
    }

    /**
     * Extracts {@code <meta name="description">}, {@code og:description}, or
     * {@code twitter:description} from raw HTML (unit-testable without Android runtime).
     */
    public static String extractPageDescription(String rawHtml) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return "";
        }
        String head = rawHtml.length() > 24_000 ? rawHtml.substring(0, 24_000) : rawHtml;
        String found = findBestMetaDescription(META_DESC_ATTR_FIRST, head);
        if (found.isEmpty()) {
            found = findBestMetaDescription(META_DESC_CONTENT_FIRST, head);
        }
        if (found.length() > 160) {
            found = found.substring(0, 160).trim();
        }
        return found;
    }

    private static String findBestMetaDescription(Pattern pattern, String html) {
        Matcher m = pattern.matcher(html);
        String best = "";
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : m.group(2);
            if (raw == null) {
                continue;
            }
            String cleaned = raw
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace("&apos;", "'")
                    .replace("&nbsp;", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (cleaned.length() > best.length()) {
                best = cleaned;
            }
        }
        return best;
    }

    /**
     * Pure-Java HTML media extractor (unit-testable without Android runtime).
     */
    public static List<String> extractMediaUrlsFromHtml(String html, String baseUrl) {
        if (html == null || html.isBlank()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> urls = new LinkedHashSet<>();

        collectMatches(META_VIDEO_PATTERN.matcher(html), 1, baseUrl, urls, false);
        collectMatches(TAG_SRC_PATTERN.matcher(html), 1, baseUrl, urls, false);
        collectMatches(JSON_MEDIA_FIELD_PATTERN.matcher(html), 1, baseUrl, urls, true);
        collectMatches(ABSOLUTE_MEDIA_URL_PATTERN.matcher(html), 0, baseUrl, urls, true);

        Matcher encMatcher = ENCODED_MEDIA_URL_PATTERN.matcher(html);
        while (encMatcher.find() && urls.size() < MAX_URLS) {
            try {
                String decoded = URLDecoder.decode(encMatcher.group(), StandardCharsets.UTF_8.name());
                String resolved = cleanAndResolveUrl(decoded, baseUrl);
                if (resolved != null && looksLikeMediaUrl(resolved) && !RefreshMatch.isLikelyAdUrl(resolved)) {
                    urls.add(resolved);
                }
            } catch (Exception ignored) {
            }
        }

        Matcher b64Matcher = BASE64_HTTP_URL_PATTERN.matcher(html);
        while (b64Matcher.find() && urls.size() < MAX_URLS) {
            String decoded = tryDecodeBase64Url(b64Matcher.group(1));
            if (decoded != null) {
                String resolved = cleanAndResolveUrl(decoded, baseUrl);
                if (resolved != null && looksLikeMediaUrl(resolved) && !RefreshMatch.isLikelyAdUrl(resolved)) {
                    urls.add(resolved);
                }
            }
        }
        return new ArrayList<>(urls);
    }

    /**
     * Checks whether raw HTML strongly indicates an embedded video player (even if the final stream
     * URL is fetched dynamically via JS/API).
     */
    public static boolean hasVideoPlayerSignal(String html, String baseUrl) {
        if (html == null || html.isBlank()) {
            return false;
        }
        if (VIDEO_TAG_SIGNAL_PATTERN.matcher(html).find()) {
            return true;
        }
        if (!extractMediaUrlsFromHtml(html, baseUrl).isEmpty()) {
            return true;
        }
        List<String> iframes = extractPlayerIframeUrls(html, baseUrl);
        for (String iframe : iframes) {
            if (containsAny(iframe.toLowerCase(Locale.ROOT), PLAYER_IFRAME_HINTS)) {
                return true;
            }
        }
        String lower = html.toLowerCase(Locale.ROOT);
        return lower.contains("player_aaaa") || lower.contains("dplayer")
                || lower.contains("artplayer") || lower.contains("video-js")
                || lower.contains("hls.min.js") || lower.contains("jwplayer")
                || lower.contains("xgplayer") || lower.contains("plyr");
    }

    private static String tryDecodeBase64Url(String raw) {
        if (raw == null || raw.length() < 16) {
            return null;
        }
        try {
            String normalized = raw.replace('-', '+').replace('_', '/');
            int mod = normalized.length() % 4;
            if (mod != 0) {
                normalized = normalized + "====".substring(mod);
            }
            byte[] decoded = java.util.Base64.getDecoder().decode(normalized);
            String text = new String(decoded, StandardCharsets.UTF_8).trim();
            if (text.contains("%3A") || text.contains("%3a")) {
                text = URLDecoder.decode(text, StandardCharsets.UTF_8.name()).trim();
            }
            String lower = text.toLowerCase(Locale.ROOT);
            return (lower.startsWith("http://") || lower.startsWith("https://")) ? text : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<String> extractPlayerIframeUrls(String html, String baseUrl) {
        if (html == null || html.isBlank()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> prioritized = new LinkedHashSet<>();
        LinkedHashSet<String> others = new LinkedHashSet<>();
        Matcher matcher = IFRAME_SRC_PATTERN.matcher(html);
        while (matcher.find() && (prioritized.size() + others.size()) < 8) {
            String resolved = cleanAndResolveUrl(matcher.group(1), baseUrl);
            if (resolved == null || resolved.equalsIgnoreCase(baseUrl)) {
                continue;
            }
            String lower = resolved.toLowerCase(Locale.ROOT);
            if (containsAny(lower, IGNORED_IFRAME_KEYWORDS)) {
                continue;
            }
            if (containsAny(lower, PLAYER_IFRAME_HINTS)) {
                prioritized.add(resolved);
            } else {
                others.add(resolved);
            }
        }
        List<String> result = new ArrayList<>(prioritized);
        if (result.isEmpty()) {
            result.addAll(others);
        }
        return result;
    }

    private static void collectMatches(
            Matcher matcher,
            int group,
            String baseUrl,
            Set<String> out,
            boolean requireMediaLook) {
        while (matcher.find() && out.size() < MAX_URLS) {
            String raw = matcher.group(group);
            String resolved = cleanAndResolveUrl(raw, baseUrl);
            if (resolved == null || RefreshMatch.isLikelyAdUrl(resolved)) {
                continue;
            }
            if (requireMediaLook && !looksLikeMediaUrl(resolved)) {
                continue;
            }
            if (!looksLikeNonVideoAsset(resolved)) {
                out.add(resolved);
            }
        }
    }

    public static String cleanAndResolveUrl(String raw, String baseUrl) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim()
                .replace("\\/", "/")
                .replace("\\u002F", "/")
                .replace("\\u002f", "/")
                .replace("\\u0026", "&")
                .replace("\\u003F", "?")
                .replace("\\u003f", "?")
                .replace("\\u003D", "=")
                .replace("\\u003d", "=")
                .replace("&amp;", "&");
        while (!s.isEmpty() && (s.endsWith("\\") || s.endsWith("\"") || s.endsWith("'")
                || s.endsWith(")") || s.endsWith(",") || s.endsWith(";"))) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isBlank() || s.startsWith("blob:") || s.startsWith("data:")
                || s.startsWith("javascript:") || s.startsWith("about:")) {
            return null;
        }
        try {
            if (s.startsWith("//")) {
                URI base = URI.create(baseUrl);
                String scheme = base.getScheme() == null ? "https" : base.getScheme();
                s = scheme + ":" + s;
            }
            URI resolved = (baseUrl != null && !baseUrl.isBlank())
                    ? URI.create(baseUrl).resolve(s)
                    : URI.create(s);
            String scheme = resolved.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            return resolved.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean looksLikeMediaUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (looksLikeNonVideoAsset(lower)) {
            return false;
        }
        return lower.contains(".m3u8") || lower.contains(".mpd")
                || lower.contains(".mp4") || lower.contains(".webm")
                || lower.contains(".m4v") || lower.contains(".mkv")
                || lower.contains("format=m3u8") || lower.contains("type=m3u8")
                || lower.contains("mime=video/") || lower.contains("mime=video%2f");
    }

    private static boolean looksLikeNonVideoAsset(String url) {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css")
                || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg")
                || lower.endsWith(".ico") || lower.endsWith(".woff") || lower.endsWith(".woff2")
                || lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".vtt")
                || lower.endsWith(".srt") || lower.endsWith(".json") || lower.endsWith(".html")
                || lower.endsWith(".htm") || lower.endsWith(".mp3") || lower.endsWith(".m4a");
    }

    private static boolean containsAny(String text, String[] keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String resolvePageTitle(String titleHint, String html) {
        if (titleHint != null && !titleHint.isBlank()) {
            return titleHint.trim();
        }
        Matcher m = TITLE_PATTERN.matcher(html);
        if (m.find()) {
            return m.group(1)
                    .replaceAll("\\s+", " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .trim();
        }
        return "";
    }

    private static String resolveUserAgent(Map<String, String> headers, String fallbackUserAgent) {
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(entry.getKey())
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    return entry.getValue().trim();
                }
            }
        }
        return (fallbackUserAgent != null && !fallbackUserAgent.isBlank())
                ? fallbackUserAgent
                : VideoSniffer.cleanMobileUserAgent(null);
    }

    private static final class FetchResult {
        final String finalUrl;
        final String contentType;
        final String body;

        FetchResult(String finalUrl, String contentType, String body) {
            this.finalUrl = finalUrl;
            this.contentType = contentType;
            this.body = body;
        }
    }

    private static FetchResult fetchUrl(
            String startUrl,
            Map<String, String> requestHeaders,
            String refererOverride,
            String userAgent) {
        String currentUrl = startUrl;
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                if (refererOverride != null && !refererOverride.isBlank()) {
                    conn.setRequestProperty("Referer", refererOverride);
                }
                if (requestHeaders != null) {
                    for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                        String k = entry.getKey();
                        String v = entry.getValue();
                        if (k != null && v != null && !v.isBlank()
                                && !"Accept-Encoding".equalsIgnoreCase(k)
                                && !("Referer".equalsIgnoreCase(k) && refererOverride != null)) {
                            conn.setRequestProperty(k, v);
                        }
                    }
                }
                try {
                    String cookie = CookieManager.getInstance().getCookie(currentUrl);
                    if (cookie != null && !cookie.isBlank()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                } catch (Exception ignored) {
                }

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (location == null || location.isBlank()) {
                        return null;
                    }
                    String next = cleanAndResolveUrl(location, currentUrl);
                    if (next == null) {
                        return null;
                    }
                    currentUrl = next;
                    continue;
                }
                if (code < 200 || code >= 400) {
                    return null;
                }
                String finalUrl = conn.getURL().toString();
                String contentType = conn.getContentType();
                String directMime = VideoSniffer.detectMimeFromUrl(Uri.parse(finalUrl));
                if (directMime == null) {
                    directMime = VideoSniffer.normalizeMime(contentType);
                }
                if (directMime != null) {
                    return new FetchResult(finalUrl, contentType, "");
                }
                if (contentType != null) {
                    String lowerCt = contentType.toLowerCase(Locale.ROOT);
                    if (!lowerCt.contains("html") && !lowerCt.contains("text")
                            && !lowerCt.contains("json") && !lowerCt.contains("xml")) {
                        return null;
                    }
                }
                InputStream rawStream = conn.getInputStream();
                boolean isGzip = "gzip".equalsIgnoreCase(conn.getContentEncoding());
                String body = readBoundedUtf8(isGzip ? new GZIPInputStream(rawStream) : rawStream, MAX_HTML_BYTES);
                return new FetchResult(finalUrl, contentType, body);
            } catch (Exception ignored) {
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(32768, maxBytes));
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while (total < maxBytes
                    && (read = stream.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                out.write(buf, 0, read);
                total += read;
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            return "";
        }
    }
}
