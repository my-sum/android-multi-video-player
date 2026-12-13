package com.local.multivideo.discovery;

import android.webkit.CookieManager;

import com.local.multivideo.sniffer.HttpPageVideoExtractor;
import com.local.multivideo.sniffer.VideoSniffer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Fast HTTP/HTML implementation of {@link PageLinkExtractor}.
 *
 * <p>Upgraded capabilities:
 * <ul>
 *   <li>GZIP-aware fetching up to 1 MB with browser cookies and realistic mobile headers.</li>
 *   <li>Anti-bot / challenge / SPA shell detection so {@link LinkExtractorRegistry} can seamlessly
 *       fall back to {@link WebViewJsLinkExtractor}.</li>
 *   <li>Dual-track detection: extracts direct video URLs and embedded player signals from raw HTML
 *       before stripping scripts, so detail pages or player-bearing seeds are never missed.</li>
 *   <li>Extracts links from {@code <a>}, {@code data-href}/{@code data-url}/{@code onclick}, and
 *       embedded hydration/LD-JSON payloads, then applies {@link LinkPatternClusterer} to promote
 *       repeated content-card URLs into {@link ExtractedLink.LinkKind#VIDEO_CANDIDATE}.</li>
 * </ul>
 */
public final class HttpHtmlLinkExtractor implements PageLinkExtractor {
    public static final String NAME = "http_html";

    private static final int CONNECT_TIMEOUT_MS = 6_000;
    private static final int READ_TIMEOUT_MS = 9_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_HTML_BYTES = 1024 * 1024;
    private static final int MAX_LINKS_PER_PAGE = 220;
    private static final int CONTEXT_WINDOW_CHARS = 220;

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
    private static final Pattern DATA_LINK_ATTR_PATTERN = Pattern.compile(
            "\\b(?:data-href|data-url|data-link|data-target-url)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ONCLICK_URL_PATTERN = Pattern.compile(
            "\\bonclick\\s*=\\s*[\"'][^\"']*(?:location\\.href|window\\.open|location\\.assign)\\s*(?:=|\\()\\s*['\"]([^'\"]+)['\"]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SCRIPT_JSON_LINK_PATTERN = Pattern.compile(
            "\"(?:url|link|href|webUrl|detailUrl|videoUrl|pageUrl|playUrl)\"\\s*:\\s*\"((?:https?:\\\\?/\\\\?/|/)[^\"\\s]{4,320})\"",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_ATTR_PATTERN = Pattern.compile(
            "\\b(?:title|aria-label|data-title)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG_ALT_PATTERN = Pattern.compile(
            "<img\\b[^>]*\\balt\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern THUMB_HINT_PATTERN = Pattern.compile(
            "<img\\b|\\bdata-(?:src|original|lazy|poster|bg|thumb)\\s*=|background-image\\s*:",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DURATION_HINT_PATTERN = Pattern.compile(
            "(?<!\\d)(?:\\d{1,2}:)?\\d{1,2}:\\d{2}(?!\\d)");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern CHARSET_PATTERN = Pattern.compile(
            "charset\\s*=\\s*\"?([A-Za-z0-9._-]+)\"?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SPA_SHELL_PATTERN = Pattern.compile(
            "id\\s*=\\s*[\"'](?:app|root|__next|__nuxt|main-app)[\"']|__NEXT_DATA__|__NUXT__|window\\.__INITIAL_STATE__|webpackChunk|vite/client",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANTI_BOT_PATTERN = Pattern.compile(
            "cf-browser-verification|_cf_chl_opt|challenge-platform|just a moment|attention required!|enable javascript and cookies|checking your browser|ddos-guard|access denied",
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
            "/video/", "/video-", "/videos/", "/watch", "/play/", "/play-", "/play?",
            "/vod/", "/vod-", "/vodplay/", "/voddetail/", "/v/", "/v-", "/av", "/bv",
            "/movie/", "/movies/", "/episode/", "/ep/", "/media/", "/detail/", "/detail-",
            "/view/", "/view-", "/clip/", "/shorts/", "/reel/", "/reels/", "/film/",
            "/anime/", "/drama/", "/tv/", "/show/"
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
        if (response.httpStatus == 403 || response.httpStatus == 429 || response.httpStatus == 503) {
            return new Result(response.finalUrl, extractTitle(response.html), Collections.emptyList(),
                    NAME, true, response.httpStatus, true, false, Collections.emptyList());
        }
        return parseHtml(response.finalUrl, response.html, response.httpStatus);
    }

    /**
     * Pure HTML parsing entry point (also convenient for offline testing without network I/O).
     */
    Result parseHtml(String pageUrl, String rawHtml) {
        return parseHtml(pageUrl, rawHtml, 200);
    }

    Result parseHtml(String pageUrl, String rawHtml, int httpStatus) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return new Result(pageUrl, "", List.of(), NAME, true,
                    httpStatus, httpStatus == 403 || httpStatus == 429 || httpStatus == 503,
                    false, Collections.emptyList());
        }

        String pageTitle = extractTitle(rawHtml);
        String baseUrl = resolveBaseUrl(pageUrl, rawHtml);
        String pageHost = hostOf(baseUrl);

        boolean antiBot = detectAntiBotPage(rawHtml, pageTitle, httpStatus);
        List<String> directVideoUrls = HttpPageVideoExtractor.extractMediaUrlsFromHtml(rawHtml, baseUrl);
        boolean hasDirectVideoSignal = !directVideoUrls.isEmpty()
                || HttpPageVideoExtractor.hasVideoPlayerSignal(rawHtml, baseUrl);

        String cleanHtml = STRIP_NOISE_BLOCKS.matcher(rawHtml).replaceAll(" ");
        Map<String, ExtractedLink> mergedByUrl = new LinkedHashMap<>();

        // 1. Standard <a> anchors with surrounding-card thumbnail & duration awareness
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
            String rawContextSlice = cleanHtml.substring(start, end);
            String contextText = cleanText(rawContextSlice);
            if (contextText.length() > 240) {
                contextText = contextText.substring(0, 240).trim();
            }

            boolean hasThumb = THUMB_HINT_PATTERN.matcher(innerHtml).find()
                    || THUMB_HINT_PATTERN.matcher(rawContextSlice).find();
            boolean hasDuration = DURATION_HINT_PATTERN.matcher(anchorText).find()
                    || DURATION_HINT_PATTERN.matcher(contextText).find();
            ExtractedLink.LinkKind kind = classifyLink(resolved, anchorText, hasDuration, hasThumb);

            addOrMerge(mergedByUrl, new ExtractedLink(
                    resolved, anchorText, contextText, hasDuration, hasThumb, kind));
        }

        // 2. Non-<a> interactive elements (data-href / data-url / onclick)
        extractAttributeLinks(cleanHtml, DATA_LINK_ATTR_PATTERN, pageUrl, baseUrl, pageHost, mergedByUrl);
        extractAttributeLinks(cleanHtml, ONCLICK_URL_PATTERN, pageUrl, baseUrl, pageHost, mergedByUrl);

        // 3. Embedded hydration / LD-JSON page links when <a> tags are sparse
        if (mergedByUrl.size() < 20) {
            extractScriptJsonLinks(rawHtml, pageUrl, baseUrl, pageHost, mergedByUrl);
        }

        // 4. URL skeleton clustering: automatically promote repeated content-card links
        List<ExtractedLink> links = LinkPatternClusterer.promoteVideoCandidates(
                new ArrayList<>(mergedByUrl.values()));

        boolean jsRenderedLikely = antiBot
                || (links.size() < 4 && !hasDirectVideoSignal && SPA_SHELL_PATTERN.matcher(rawHtml).find())
                || (links.size() < 2 && !hasDirectVideoSignal && rawHtml.length() > 800);

        return new Result(pageUrl, pageTitle, links, NAME, jsRenderedLikely,
                httpStatus, antiBot, hasDirectVideoSignal, directVideoUrls);
    }

    private void extractAttributeLinks(String cleanHtml, Pattern pattern, String pageUrl,
                                       String baseUrl, String pageHost,
                                       Map<String, ExtractedLink> mergedByUrl) {
        Matcher m = pattern.matcher(cleanHtml);
        while (m.find() && mergedByUrl.size() < MAX_LINKS_PER_PAGE) {
            String rawHref = firstNonNullGroup(m, 1, 2);
            String resolved = resolveHttpUrl(baseUrl, rawHref);
            if (resolved == null || isSelfPageUrl(pageUrl, resolved)) {
                continue;
            }
            if (!isSameSiteHost(pageHost, hostOf(resolved)) || shouldSkipCandidateUrl(resolved)) {
                continue;
            }
            int start = Math.max(0, m.start() - 180);
            int end = Math.min(cleanHtml.length(), m.end() + 220);
            String slice = cleanHtml.substring(start, end);
            String contextText = cleanText(slice);
            if (contextText.length() > 200) {
                contextText = contextText.substring(0, 200).trim();
            }
            boolean hasThumb = THUMB_HINT_PATTERN.matcher(slice).find();
            boolean hasDuration = DURATION_HINT_PATTERN.matcher(contextText).find();
            ExtractedLink.LinkKind kind = classifyLink(resolved, contextText, hasDuration, hasThumb);
            addOrMerge(mergedByUrl, new ExtractedLink(
                    resolved, contextText.length() <= 80 ? contextText : contextText.substring(0, 80),
                    contextText, hasDuration, hasThumb, kind));
        }
    }

    private void extractScriptJsonLinks(String rawHtml, String pageUrl, String baseUrl,
                                        String pageHost, Map<String, ExtractedLink> mergedByUrl) {
        Matcher m = SCRIPT_JSON_LINK_PATTERN.matcher(rawHtml);
        int added = 0;
        while (m.find() && mergedByUrl.size() < MAX_LINKS_PER_PAGE && added < 60) {
            String raw = m.group(1)
                    .replace("\\/", "/")
                    .replace("\\u002F", "/")
                    .replace("\\u002f", "/");
            if (HttpPageVideoExtractor.looksLikeMediaUrl(raw)) {
                continue;
            }
            String resolved = resolveHttpUrl(baseUrl, raw);
            if (resolved == null || isSelfPageUrl(pageUrl, resolved)) {
                continue;
            }
            if (!isSameSiteHost(pageHost, hostOf(resolved)) || shouldSkipCandidateUrl(resolved)) {
                continue;
            }
            ExtractedLink.LinkKind kind = classifyLink(resolved, "", false, false);
            if (addOrMerge(mergedByUrl, new ExtractedLink(resolved, "", "", false, false, kind))) {
                added++;
            }
        }
    }

    private static boolean addOrMerge(Map<String, ExtractedLink> map, ExtractedLink candidate) {
        ExtractedLink existing = map.get(candidate.url);
        if (existing != null) {
            map.put(candidate.url, existing.mergeWith(candidate));
            return false;
        }
        if (map.size() < MAX_LINKS_PER_PAGE) {
            map.put(candidate.url, candidate);
            return true;
        }
        return false;
    }

    static boolean detectAntiBotPage(String rawHtml, String pageTitle, int httpStatus) {
        if (httpStatus == 403 || httpStatus == 429 || httpStatus == 503) {
            return true;
        }
        String head = rawHtml.length() > 6000 ? rawHtml.substring(0, 6000) : rawHtml;
        if (ANTI_BOT_PATTERN.matcher(head).find()) {
            return true;
        }
        if (pageTitle != null && !pageTitle.isBlank()) {
            String lowerTitle = pageTitle.toLowerCase(Locale.ROOT);
            return lowerTitle.contains("just a moment")
                    || lowerTitle.contains("attention required")
                    || lowerTitle.contains("access denied")
                    || lowerTitle.contains("verify you are human")
                    || lowerTitle.contains("安全验证");
        }
        return false;
    }

    private static final class FetchResponse {
        final String finalUrl;
        final String html;
        final int httpStatus;

        FetchResponse(String finalUrl, String html, int httpStatus) {
            this.finalUrl = finalUrl;
            this.html = html;
            this.httpStatus = httpStatus;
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
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("Upgrade-Insecure-Requests", "1");

                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        if (entry.getKey() != null && !entry.getKey().isBlank()
                                && entry.getValue() != null && !entry.getValue().isBlank()
                                && !"Accept-Encoding".equalsIgnoreCase(entry.getKey())) {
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

                if (code == 403 || code == 429 || code == 503) {
                    InputStream errStream = conn.getErrorStream();
                    String errHtml = "";
                    if (errStream != null) {
                        boolean isGzip = "gzip".equalsIgnoreCase(conn.getContentEncoding());
                        byte[] errBytes = readBoundedBytes(isGzip ? new GZIPInputStream(errStream) : errStream, 32 * 1024);
                        errHtml = new String(errBytes, StandardCharsets.UTF_8);
                    }
                    return new FetchResponse(currentUrl, errHtml, code);
                }

                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " fetching " + currentUrl);
                }

                String contentType = conn.getContentType();
                if (contentType != null && !isHtmlContentType(contentType)) {
                    return new FetchResponse(currentUrl, "", code);
                }

                InputStream rawStream = conn.getInputStream();
                boolean isGzip = "gzip".equalsIgnoreCase(conn.getContentEncoding());
                InputStream decodedStream = isGzip ? new GZIPInputStream(rawStream) : rawStream;
                byte[] bytes = readBoundedBytes(decodedStream, MAX_HTML_BYTES);
                Charset charset = detectCharset(contentType, bytes);
                return new FetchResponse(currentUrl, new String(bytes, charset), code);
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
                || lower.contains("text/plain")
                || lower.contains("application/xml");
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
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractTitle(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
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

    static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = URI.create(url.trim()).getHost();
            if (host == null || host.isBlank()) {
                host = new URL(url.trim()).getHost();
            }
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

    static boolean isSelfPageUrl(String pageUrl, String candidateUrl) {
        return stripTrailingSlash(pageUrl).equalsIgnoreCase(stripTrailingSlash(candidateUrl));
    }

    private static String stripTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    static boolean shouldSkipCandidateUrl(String url) {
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
        if (HttpPageVideoExtractor.looksLikeMediaUrl(url)) {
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
        // Only treat short, non-thumbnail text links as category/navigation entries so video cards
        // whose titles include words like "精选"/"合集"/"热门"/"最新" are never misclassified as categories.
        if (!hasThumb && !lowerText.isEmpty() && lowerText.length() <= 10) {
            for (String hint : CATEGORY_TEXT_HINTS) {
                if (lowerText.equals(hint) || (lowerText.length() <= 6 && lowerText.contains(hint))) {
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
