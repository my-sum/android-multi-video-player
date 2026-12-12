package com.local.multivideo.discovery;

import android.net.Uri;
import android.webkit.CookieManager;

import com.local.multivideo.sniffer.VideoSniffer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight HTTP/HTML implementation of {@link PageLinkExtractor}.
 *
 * <p>Fetches HTML directly with bounded memory, shares cookies with the built-in browser's
 * {@link CookieManager}, extracts same-site candidate links, merges duplicate thumbnail/title
 * anchors pointing to the same URL, and classifies them heuristically into category vs video
 * detail candidates.
 *
 * <p>TODO: When {@link Result#jsRenderedLikely} is true, callers can later fall back to an
 * offscreen WebView JS link extractor once implemented in {@link LinkExtractorRegistry}.
 */
public final class HttpHtmlLinkExtractor implements PageLinkExtractor {
    public static final String NAME = "http_html";

    private static final int CONNECT_TIMEOUT_MS = 6_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final int MAX_REDIRECTS = 4;
    private static final int MAX_HTML_BYTES = 256 * 1024;
    private static final int MAX_LINKS_PER_PAGE = 180;
    private static final int CONTEXT_WINDOW_CHARS = 160;

    private static final Pattern STRIP_NOISE_BLOCKS = Pattern.compile(
            "<(script|style|noscript|svg|template)\\b[^>]*>[\\s\\S]*?</\\1>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_PATTERN = Pattern.compile(
            "<title[^>]*>([\\s\\S]*?)</title>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BASE_HREF_PATTERN = Pattern.compile(
            "<base\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)'|([^\\s>]+))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANCHOR_PATTERN = Pattern.compile(
            "<a\\b([^>]*)>([\\s\\S]*?)</a>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HREF_ATTR_PATTERN = Pattern.compile(
            "\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_ATTR_PATTERN = Pattern.compile(
            "\\b(?:title|aria-label)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG_ALT_PATTERN = Pattern.compile(
            "<img\\b[^>]*\\balt\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern THUMB_HINT_PATTERN = Pattern.compile(
            "<img\\b|\\bdata-(?:src|original|lazy|poster)\\s*=|background-image\\s*:",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DURATION_HINT_PATTERN = Pattern.compile(
            "(?<!\\d)(?:\\d{1,2}:)?\\d{1,2}:\\d{2}(?!\\d)");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern CHARSET_PATTERN = Pattern.compile(
            "charset\\s*=\\s*\"?([A-Za-z0-9._-]+)\"?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SPA_SHELL_PATTERN = Pattern.compile(
            "id\\s*=\\s*[\"'](?:app|root|__next|__nuxt)[\"']|__NEXT_DATA__|__NUXT__|window\\.__INITIAL_STATE__",
            Pattern.CASE_INSENSITIVE);

    private static final String[] IGNORED_PATH_KEYWORDS = {
            "/login", "/signin", "/sign-in", "/logout", "/register", "/signup", "/sign-up",
            "/account", "/settings", "/privacy", "/terms", "/about", "/contact", "/help",
            "/feedback", "/download", "/app", "/cart", "/checkout", "/comment", "/report"
    };

    private static final String[] IGNORED_EXTENSIONS = {
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg", ".ico", ".avif",
            ".css", ".js", ".mjs", ".json", ".xml", ".rss", ".atom", ".pdf", ".zip",
            ".rar", ".7z", ".apk", ".exe", ".dmg", ".woff", ".woff2", ".ttf", ".eot",
            ".mp3", ".aac", ".wav", ".ogg", ".flac"
    };

    private static final String[] VIDEO_PATH_HINTS = {
            "/video/", "/videos/", "/watch", "/play/", "/play?", "/vod/", "/vodplay/",
            "/v/", "/av", "/bv", "/movie/", "/movies/", "/episode/", "/ep/", "/media/",
            "/detail/", "/view/", "/clip/", "/shorts/"
    };

    private static final String[] CATEGORY_PATH_HINTS = {
            "/category", "/categories", "/cat/", "/tag/", "/tags/", "/channel", "/channels",
            "/list", "/type/", "/types/", "/sort/", "/topic", "/topics", "/column",
            "/search", "/hot", "/new", "/latest", "/popular", "/trending", "/recommend",
            "/rank", "/ranking", "/top", "/explore", "/discover", "/page/"
    };

    private static final String[] CATEGORY_TEXT_HINTS = {
            "分类", "频道", "分区", "标签", "合集", "专题", "热门", "最新", "推荐", "排行",
            "全部", "更多", "下一页", "下页", "上一页", "首页", "精选",
            "category", "categories", "channel", "tag", "trending", "popular",
            "latest", "recent", "next", "more", "all", "explore"
    };

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean supports(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    @Override
    public Result extract(String url, Map<String, String> headers) throws IOException {
        if (!supports(url)) {
            throw new IOException("Unsupported URL for HttpHtmlLinkExtractor: " + url);
        }
        FetchResponse response = fetchHtml(url.trim(), headers);
        return parseHtml(response.finalUrl, response.html);
    }

    /**
     * Pure HTML parsing entry point (also convenient for offline testing without network I/O).
     */
    Result parseHtml(String pageUrl, String rawHtml) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return new Result(pageUrl, "", List.of(), NAME, true);
        }

        String pageTitle = extractTitle(rawHtml);
        String baseUrl = resolveBaseUrl(pageUrl, rawHtml);
        String pageHost = hostOf(baseUrl);
        String cleanHtml = STRIP_NOISE_BLOCKS.matcher(rawHtml).replaceAll(" ");

        Map<String, ExtractedLink> mergedByUrl = new LinkedHashMap<>();
        Matcher matcher = ANCHOR_PATTERN.matcher(cleanHtml);
        while (matcher.find()) {
            String attrs = matcher.group(1);
            String innerHtml = matcher.group(2);
            String rawHref = extractAttr(HREF_ATTR_PATTERN, attrs);
            if (rawHref == null || rawHref.isBlank()) {
                continue;
            }
            String resolved = resolveHttpUrl(baseUrl, rawHref);
            if (resolved == null || isSelfPageUrl(pageUrl, resolved)) {
                continue;
            }
            if (!isSameSiteHost(pageHost, hostOf(resolved)) || shouldSkipCandidateUrl(resolved)) {
                continue;
            }

            String anchorText = cleanText(innerHtml);
            if (anchorText.isBlank()) {
                anchorText = cleanText(extractAttr(TITLE_ATTR_PATTERN, attrs));
            }
            if (anchorText.isBlank()) {
                anchorText = cleanText(extractAttr(IMG_ALT_PATTERN, innerHtml));
            }

            int start = Math.max(0, matcher.start() - CONTEXT_WINDOW_CHARS);
            int end = Math.min(cleanHtml.length(), matcher.end() + CONTEXT_WINDOW_CHARS);
            String contextText = cleanText(cleanHtml.substring(start, end));
            if (contextText.length() > 220) {
                contextText = contextText.substring(0, 220).trim();
            }

            boolean hasThumb = THUMB_HINT_PATTERN.matcher(innerHtml).find();
            boolean hasDuration = DURATION_HINT_PATTERN.matcher(anchorText).find()
                    || DURATION_HINT_PATTERN.matcher(contextText).find();
            ExtractedLink.LinkKind kind = classifyLink(resolved, anchorText, hasDuration, hasThumb);

            ExtractedLink candidate = new ExtractedLink(
                    resolved, anchorText, contextText, hasDuration, hasThumb, kind);
            ExtractedLink existing = mergedByUrl.get(resolved);
            if (existing != null) {
                mergedByUrl.put(resolved, existing.mergeWith(candidate));
            } else if (mergedByUrl.size() < MAX_LINKS_PER_PAGE) {
                mergedByUrl.put(resolved, candidate);
            }
        }

        List<ExtractedLink> links = new ArrayList<>(mergedByUrl.values());
        boolean jsRenderedLikely = links.size() < 4 && SPA_SHELL_PATTERN.matcher(rawHtml).find();
        return new Result(pageUrl, pageTitle, links, NAME, jsRenderedLikely);
    }

    private static final class FetchResponse {
        final String finalUrl;
        final String html;

        FetchResponse(String finalUrl, String html) {
            this.finalUrl = finalUrl;
            this.html = html;
        }
    }

    private FetchResponse fetchHtml(String startUrl, Map<String, String> headers) throws IOException {
        String currentUrl = startUrl;
        String ua = VideoSniffer.cleanMobileUserAgent(null);

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", ua);
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5");
                conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");

                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        if (entry.getKey() != null && !entry.getKey().isBlank()
                                && entry.getValue() != null && !entry.getValue().isBlank()) {
                            conn.setRequestProperty(entry.getKey(), entry.getValue());
                        }
                    }
                }
                if (headers == null || !hasHeaderIgnoreCase(headers, "Cookie")) {
                    String cookie = getBrowserCookieSafely(currentUrl);
                    if (cookie != null && !cookie.isBlank()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                }

                int code = conn.getResponseCode();
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("Redirect without Location header from " + currentUrl);
                    }
                    String nextUrl = resolveHttpUrl(currentUrl, location);
                    if (nextUrl == null) {
                        throw new IOException("Invalid redirect target: " + location);
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " fetching " + currentUrl);
                }

                String contentType = conn.getContentType();
                if (contentType != null && !isHtmlContentType(contentType)) {
                    return new FetchResponse(currentUrl, "");
                }

                byte[] bytes = readBoundedBytes(conn.getInputStream(), MAX_HTML_BYTES);
                Charset charset = detectCharset(contentType, bytes);
                return new FetchResponse(currentUrl, new String(bytes, charset));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw new IOException("Too many redirects while fetching " + startUrl);
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static boolean isHtmlContentType(String contentType) {
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("text/html")
                || lower.contains("application/xhtml")
                || lower.contains("text/plain");
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while (total < maxBytes && (read = stream.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                out.write(buf, 0, read);
                total += read;
            }
            return out.toByteArray();
        }
    }

    private static Charset detectCharset(String contentType, byte[] bytes) {
        Charset fromHeader = parseCharset(contentType);
        if (fromHeader != null) {
            return fromHeader;
        }
        int sniffLen = Math.min(bytes.length, 2048);
        String head = new String(bytes, 0, sniffLen, StandardCharsets.ISO_8859_1);
        Charset fromMeta = parseCharset(head);
        return fromMeta != null ? fromMeta : StandardCharsets.UTF_8;
    }

    private static Charset parseCharset(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = CHARSET_PATTERN.matcher(text);
        if (m.find()) {
            try {
                return Charset.forName(m.group(1).trim());
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String key) {
        for (String k : headers.keySet()) {
            if (key.equalsIgnoreCase(k)) {
                return true;
            }
        }
        return false;
    }

    private static String getBrowserCookieSafely(String url) {
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String extractTitle(String html) {
        Matcher m = TITLE_PATTERN.matcher(html);
        if (m.find()) {
            return cleanText(m.group(1));
        }
        return "";
    }

    private static String resolveBaseUrl(String pageUrl, String html) {
        Matcher m = BASE_HREF_PATTERN.matcher(html);
        if (m.find()) {
            String rawBase = firstNonNullGroup(m, 1, 2, 3);
            if (rawBase != null && !rawBase.isBlank()) {
                String resolved = resolveHttpUrl(pageUrl, rawBase);
                if (resolved != null) {
                    return resolved;
                }
            }
        }
        return pageUrl;
    }

    private static String extractAttr(Pattern pattern, String source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        Matcher m = pattern.matcher(source);
        if (!m.find()) {
            return null;
        }
        return firstNonNullGroup(m, 1, 2, 3);
    }

    private static String firstNonNullGroup(Matcher m, int... groups) {
        for (int g : groups) {
            if (g <= m.groupCount()) {
                String val = m.group(g);
                if (val != null) {
                    return val;
                }
            }
        }
        return null;
    }

    static String resolveHttpUrl(String baseUrl, String rawHref) {
        if (rawHref == null) {
            return null;
        }
        String trimmed = decodeBasicEntities(rawHref.trim());
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("javascript:") || lower.startsWith("mailto:")
                || lower.startsWith("tel:") || lower.startsWith("data:")
                || lower.startsWith("blob:") || lower.startsWith("about:")) {
            return null;
        }
        try {
            URL resolved = new URL(new URL(baseUrl), trimmed);
            String protocol = resolved.getProtocol();
            if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
                return null;
            }
            String full = resolved.toString();
            int hashIdx = full.indexOf('#');
            if (hashIdx >= 0) {
                full = full.substring(0, hashIdx);
            }
            return full.isBlank() ? null : full;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return "";
        }
    }

    static boolean isSameSiteHost(String baseHost, String candidateHost) {
        if (baseHost == null || baseHost.isBlank() || candidateHost == null || candidateHost.isBlank()) {
            return false;
        }
        if (baseHost.equals(candidateHost)) {
            return true;
        }
        String baseRoot = registrableDomain(baseHost);
        String candRoot = registrableDomain(candidateHost);
        return !baseRoot.isEmpty() && baseRoot.equals(candRoot);
    }

    private static String registrableDomain(String host) {
        String[] parts = host.split("\\.");
        if (parts.length <= 2) {
            return host;
        }
        String last = parts[parts.length - 1];
        String secondLast = parts[parts.length - 2];
        if (last.length() == 2 && (secondLast.equals("co") || secondLast.equals("com")
                || secondLast.equals("net") || secondLast.equals("org") || secondLast.equals("gov"))) {
            return parts[parts.length - 3] + "." + secondLast + "." + last;
        }
        return secondLast + "." + last;
    }

    private static boolean isSelfPageUrl(String pageUrl, String candidateUrl) {
        return stripTrailingSlash(pageUrl).equalsIgnoreCase(stripTrailingSlash(candidateUrl));
    }

    private static String stripTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static boolean shouldSkipCandidateUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int queryIdx = lower.indexOf('?');
        String pathPart = queryIdx >= 0 ? lower.substring(0, queryIdx) : lower;
        for (String ext : IGNORED_EXTENSIONS) {
            if (pathPart.endsWith(ext)) {
                return true;
            }
        }
        for (String ignored : IGNORED_PATH_KEYWORDS) {
            if (pathPart.contains(ignored)) {
                return true;
            }
        }
        return false;
    }

    static ExtractedLink.LinkKind classifyLink(String url, String anchorText,
                                               boolean hasDuration, boolean hasThumb) {
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        if (VideoSniffer.detectMimeFromUrl(Uri.parse(url)) != null) {
            return ExtractedLink.LinkKind.VIDEO_CANDIDATE;
        }
        for (String hint : VIDEO_PATH_HINTS) {
            if (lowerUrl.contains(hint)) {
                return ExtractedLink.LinkKind.VIDEO_CANDIDATE;
            }
        }
        if (hasDuration && hasThumb) {
            return ExtractedLink.LinkKind.VIDEO_CANDIDATE;
        }

        for (String hint : CATEGORY_PATH_HINTS) {
            if (lowerUrl.contains(hint)) {
                return ExtractedLink.LinkKind.CATEGORY;
            }
        }
        if (lowerUrl.contains("page=") || lowerUrl.contains("p=") || lowerUrl.contains("cat=")
                || lowerUrl.contains("cid=") || lowerUrl.contains("tag=")) {
            return ExtractedLink.LinkKind.CATEGORY;
        }

        String lowerText = anchorText == null ? "" : anchorText.toLowerCase(Locale.ROOT).trim();
        if (!lowerText.isEmpty() && lowerText.length() <= 16) {
            for (String hint : CATEGORY_TEXT_HINTS) {
                if (lowerText.contains(hint)) {
                    return ExtractedLink.LinkKind.CATEGORY;
                }
            }
        }
        if (hasDuration) {
            return ExtractedLink.LinkKind.VIDEO_CANDIDATE;
        }
        return ExtractedLink.LinkKind.UNKNOWN;
    }

    private static String cleanText(String htmlOrText) {
        if (htmlOrText == null || htmlOrText.isBlank()) {
            return "";
        }
        String noTags = HTML_TAG_PATTERN.matcher(htmlOrText).replaceAll(" ");
        String unescaped = decodeBasicEntities(noTags);
        return WHITESPACE_PATTERN.matcher(unescaped).replaceAll(" ").trim();
    }

    private static String decodeBasicEntities(String text) {
        return text
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ");
    }
}
