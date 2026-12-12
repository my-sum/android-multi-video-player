package com.local.multivideo.sniffer;

import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;

import androidx.annotation.OptIn;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import com.local.multivideo.core.VideoSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class VideoSniffer {
    public static final String JS_BRIDGE_NAME = "MultiVideoSniffer";
    private static final Pattern SHARED_URL_PATTERN = Pattern.compile("https?://[^\\s<>\"'\\u4e00-\\u9fff]+",
            Pattern.CASE_INSENSITIVE);

    public static final String DOM_SCAN_JS = """
            (function() {
              if (!window.MultiVideoSniffer) return;
              function resolveUrl(raw, base) {
                if (!raw || typeof raw !== 'string') return '';
                var trimmed = raw.trim();
                if (!trimmed || trimmed.startsWith('blob:') || trimmed.startsWith('data:') || trimmed.startsWith('javascript:')) return '';
                try { return new URL(trimmed, base || window.location.href).href; } catch (e) { return ''; }
              }
              function report(url, title, poster, mime, base) {
                var full = resolveUrl(url, base);
                if (!full) return;
                window.MultiVideoSniffer.onVideoFound(full, title || document.title || '', resolveUrl(poster || '', base), mime || '');
              }
              function looksLikeMedia(u) {
                if (!u || typeof u !== 'string') return false;
                var l = u.toLowerCase();
                return l.indexOf('.m3u8') >= 0 || l.indexOf('.mpd') >= 0
                  || l.indexOf('.mp4') >= 0 || l.indexOf('.webm') >= 0
                  || l.indexOf('.m4v') >= 0 || l.indexOf('.flv') >= 0
                  || l.indexOf('format=m3u8') >= 0 || l.indexOf('mime=video') >= 0;
              }
              function scanDoc(doc, base) {
                if (!doc) return;
                var docTitle = doc.title || document.title || '';
                var videos = doc.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  var title = v.getAttribute('title') || v.getAttribute('aria-label') || docTitle;
                  var poster = v.poster || '';
                  if (v.currentSrc) report(v.currentSrc, title, poster, '', base);
                  if (v.src) report(v.src, title, poster, '', base);
                  var sources = v.querySelectorAll('source');
                  for (var j = 0; j < sources.length; j++) {
                    var s = sources[j];
                    if (s.src) report(s.src, title, poster, s.type || '', base);
                  }
                }
                var metas = doc.querySelectorAll('meta[property^="og:video"], meta[name="twitter:player:stream"]');
                for (var m = 0; m < metas.length; m++) {
                  var content = metas[m].getAttribute('content');
                  if (content && looksLikeMedia(content)) {
                    report(content, docTitle, '', '', base);
                  }
                }
                var ldScripts = doc.querySelectorAll('script[type="application/ld+json"]');
                for (var k = 0; k < ldScripts.length; k++) {
                  try {
                    var txt = ldScripts[k].textContent || '';
                    if (txt.indexOf('contentUrl') >= 0) {
                      var match = txt.match(/"contentUrl"\\s*:\\s*"([^"]+)"/);
                      if (match && match[1]) report(match[1].replace(/\\\\\\//g, '/'), docTitle, '', '', base);
                    }
                  } catch (e) {}
                }
                var iframes = doc.querySelectorAll('iframe');
                for (var f = 0; f < iframes.length; f++) {
                  try {
                    var childDoc = iframes[f].contentDocument;
                    if (childDoc) scanDoc(childDoc, iframes[f].src || base);
                  } catch (e) {}
                }
              }
              scanDoc(document, window.location.href);
              if (!window.__mvNetHooked) {
                window.__mvNetHooked = true;
                try {
                  var origFetch = window.fetch;
                  if (typeof origFetch === 'function') {
                    window.fetch = function(input, init) {
                      try {
                        var u = (typeof input === 'string') ? input : (input && input.url);
                        if (u && looksLikeMedia(u)) report(u, document.title || '', '', '', window.location.href);
                      } catch (e) {}
                      return origFetch.apply(this, arguments);
                    };
                  }
                } catch (e) {}
                try {
                  var origOpen = XMLHttpRequest.prototype.open;
                  XMLHttpRequest.prototype.open = function(method, url) {
                    try {
                      if (url && looksLikeMedia(String(url))) report(String(url), document.title || '', '', '', window.location.href);
                    } catch (e) {}
                    return origOpen.apply(this, arguments);
                  };
                } catch (e) {}
              }
              if (!window.__mvSnifferBound) {
                window.__mvSnifferBound = true;
                var timer = null;
                function scheduleScan() {
                  if (timer) return;
                  timer = setTimeout(function() {
                    timer = null;
                    scanDoc(document, window.location.href);
                  }, 400);
                }
                document.addEventListener('play', scheduleScan, true);
                document.addEventListener('loadedmetadata', scheduleScan, true);
                document.addEventListener('loadeddata', scheduleScan, true);
                document.addEventListener('canplay', scheduleScan, true);
                if (window.MutationObserver && document.documentElement) {
                  new MutationObserver(scheduleScan).observe(document.documentElement, {
                    childList: true, subtree: true, attributes: true, attributeFilter: ['src']
                  });
                }
              }
            })();
            """;

    private static final String[] IGNORED_EXTENSIONS = {
            ".ts", ".m4s", ".m4a", ".aac", ".mp3", ".ogg", ".wav", ".flac",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg", ".ico", ".avif",
            ".css", ".js", ".mjs", ".map", ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".vtt", ".srt", ".ass", ".json", ".html", ".htm", ".txt", ".pdf", ".zip"
    };

    private static final Pattern HTML_TITLE_PATTERN = Pattern.compile(
            "<title[^>]*>([^<]{1,200})</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern HTML_META_VIDEO_PATTERN = Pattern.compile(
            "<meta[^>]+(?:property|name)=[\"'](?:og:video|og:video:url|og:video:secure_url|twitter:player:stream)[\"'][^>]+content=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern HTML_MEDIA_URL_PATTERN = Pattern.compile(
            "https?(?:\\\\u002F|\\\\/|/){2}[^\\s\"'<>\\\\]+\\.(?:m3u8|mpd|mp4|webm|m4v)(?:\\?[^\\s\"'<>\\\\]*)?",
            Pattern.CASE_INSENSITIVE);

    private VideoSniffer() {}

    public static String cleanMobileUserAgent(String rawUa) {
        if (rawUa == null || rawUa.isBlank()) {
            return "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
        }
        return rawUa.replace("; wv)", ")").replace("; wv;", ";");
    }

    public static VideoSource inspectRequest(WebResourceRequest request, String pageUrl,
                                      String pageTitle, String fallbackUserAgent) {
        if (request == null || request.getUrl() == null) {
            return null;
        }
        String method = request.getMethod();
        if (method != null && !"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return null;
        }
        Uri uri = request.getUrl();
        String url = uri.toString();
        if (!isHttpUrl(uri) || isIgnoredResource(uri)) {
            return null;
        }
        Map<String, String> reqHeaders = request.getRequestHeaders();
        String mimeType = detectMimeFromUrl(uri);
        if (mimeType == null && !hasVideoQueryHint(uri) && !hasMediaRangeAndPathHint(uri, reqHeaders)) {
            return null;
        }
        Map<String, String> headers = collectHeaders(url, reqHeaders, pageUrl, fallbackUserAgent);
        String title = resolveTitle(pageTitle, uri);
        return VideoSource.web(url, title, mimeType, headers, pageUrl, null);
    }

    public static VideoSource inspectDomVideo(String mediaUrl, String domTitle, String posterUrl,
                                       String rawMime, String pageUrl, String userAgent) {
        if (mediaUrl == null || mediaUrl.isBlank()) {
            return null;
        }
        Uri uri = Uri.parse(mediaUrl.trim());
        if (!isHttpUrl(uri) || isIgnoredResource(uri)) {
            return null;
        }
        String mimeType = normalizeMime(rawMime);
        if (mimeType == null) {
            mimeType = detectMimeFromUrl(uri);
        }
        Map<String, String> headers = collectHeaders(uri.toString(), null, pageUrl, userAgent);
        String title = resolveTitle(domTitle, uri);
        return VideoSource.web(uri.toString(), title, mimeType, headers, pageUrl, posterUrl);
    }

    public static List<VideoSource> extractFromHtmlSnippet(String html, String pageUrl,
                                                    String titleHint, String userAgent) {
        if (html == null || html.isBlank()) {
            return List.of();
        }
        String effectiveTitle = titleHint;
        if (effectiveTitle == null || effectiveTitle.isBlank()) {
            Matcher tm = HTML_TITLE_PATTERN.matcher(html);
            if (tm.find()) {
                effectiveTitle = decodeBasicHtmlEntities(tm.group(1).replaceAll("\\s+", " ").trim());
            }
        }
        LinkedHashSet<String> urls = new LinkedHashSet<>();

        Matcher metaMatcher = HTML_META_VIDEO_PATTERN.matcher(html);
        while (metaMatcher.find() && urls.size() < 6) {
            String candidate = cleanExtractedUrl(metaMatcher.group(1));
            if (candidate != null) {
                Uri uri = Uri.parse(candidate);
                if (isHttpUrl(uri) && !isIgnoredResource(uri) && detectMimeFromUrl(uri) != null) {
                    urls.add(candidate);
                }
            }
        }

        Matcher mediaMatcher = HTML_MEDIA_URL_PATTERN.matcher(html);
        while (mediaMatcher.find() && urls.size() < 8) {
            String candidate = cleanExtractedUrl(mediaMatcher.group());
            if (candidate != null) {
                Uri uri = Uri.parse(candidate);
                if (isHttpUrl(uri) && !isIgnoredResource(uri) && detectMimeFromUrl(uri) != null) {
                    urls.add(candidate);
                }
            }
        }

        if (urls.isEmpty()) {
            return List.of();
        }
        List<VideoSource> result = new ArrayList<>(urls.size());
        for (String mediaUrl : urls) {
            Uri uri = Uri.parse(mediaUrl);
            String mime = detectMimeFromUrl(uri);
            Map<String, String> headers = collectHeaders(mediaUrl, null, pageUrl, userAgent);
            String title = resolveTitle(effectiveTitle, uri);
            result.add(VideoSource.web(mediaUrl, title, mime, headers, pageUrl, null));
        }
        return result;
    }

    private static String cleanExtractedUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim()
                .replace("\\/", "/")
                .replace("\\u002F", "/")
                .replace("\\u002f", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&");
        while (!s.isEmpty() && (s.endsWith("\\") || s.endsWith("\"") || s.endsWith("'") || s.endsWith(")"))) {
            s = s.substring(0, s.length() - 1);
        }
        return s.isBlank() ? null : s;
    }

    private static String decodeBasicHtmlEntities(String text) {
        return text.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    public static boolean isHttpUrl(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    public static boolean isIgnoredResource(Uri uri) {
        String path = uri.getPath();
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        for (String ext : IGNORED_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    @OptIn(markerClass = UnstableApi.class)
    public static String detectMimeFromUrl(Uri uri) {
        if (uri == null) {
            return null;
        }
        String path = uri.getPath();
        String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lowerPath.endsWith(".mpd")) {
            return MimeTypes.APPLICATION_MPD;
        }
        if (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".m4v")) {
            return MimeTypes.VIDEO_MP4;
        }
        if (lowerPath.endsWith(".webm")) {
            return MimeTypes.VIDEO_WEBM;
        }
        if (lowerPath.endsWith(".mkv")) {
            return MimeTypes.VIDEO_MATROSKA;
        }
        if (lowerPath.endsWith(".flv")) {
            return MimeTypes.VIDEO_FLV;
        }
        if (lowerPath.endsWith(".mov") || lowerPath.endsWith(".3gp")) {
            return MimeTypes.VIDEO_MP4;
        }
        String full = uri.toString().toLowerCase(Locale.ROOT);
        if (full.contains(".m3u8?") || full.contains(".m3u8&") || full.contains("format=m3u8")
                || full.contains("type=m3u8") || full.contains("application/vnd.apple.mpegurl")
                || full.contains("application/x-mpegurl")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (full.contains(".mpd?") || full.contains(".mpd&") || full.contains("format=mpd")
                || full.contains("application/dash+xml")) {
            return MimeTypes.APPLICATION_MPD;
        }
        if (full.contains(".mp4?") || full.contains(".mp4&") || full.contains("mime=video%2fmp4")
                || full.contains("mime=video/mp4")) {
            return MimeTypes.VIDEO_MP4;
        }
        if (full.contains(".webm?") || full.contains("mime=video%2fwebm") || full.contains("mime=video/webm")) {
            return MimeTypes.VIDEO_WEBM;
        }
        return null;
    }

    private static boolean hasVideoQueryHint(Uri uri) {
        String query = uri.getEncodedQuery();
        if (query == null || query.isBlank()) {
            return false;
        }
        String lower = query.toLowerCase(Locale.ROOT);
        return lower.contains("mime=video/") || lower.contains("mime=video%2f")
                || lower.contains("content_type=video") || lower.contains("content-type=video");
    }

    private static boolean hasMediaRangeAndPathHint(Uri uri, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        boolean hasRange = false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("Range".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null
                    && entry.getValue().toLowerCase(Locale.ROOT).startsWith("bytes=")) {
                hasRange = true;
                break;
            }
        }
        if (!hasRange) {
            return false;
        }
        String path = uri.getPath();
        String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lowerPath.contains("videoplayback")
                || lowerPath.contains("/video/")
                || lowerPath.contains("/videos/")
                || lowerPath.contains("/stream/")
                || lowerPath.contains("/play/")
                || lowerPath.contains("/media/");
    }

    @OptIn(markerClass = UnstableApi.class)
    public static String normalizeMime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi > 0) {
            lower = lower.substring(0, semi).trim();
        }
        if (lower.contains("mpegurl")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lower.contains("dash+xml")) {
            return MimeTypes.APPLICATION_MPD;
        }
        if (lower.equals("video/mp4") || lower.equals("video/x-m4v")) {
            return MimeTypes.VIDEO_MP4;
        }
        if (lower.equals("video/webm")) {
            return MimeTypes.VIDEO_WEBM;
        }
        if (lower.equals("video/x-matroska")) {
            return MimeTypes.VIDEO_MATROSKA;
        }
        if (lower.startsWith("video/")) {
            return lower;
        }
        return null;
    }

    public static Map<String, String> collectHeaders(String mediaUrl, Map<String, String> requestHeaders,
                                              String pageUrl, String fallbackUserAgent) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (requestHeaders != null) {
            for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || v.isBlank()) {
                    continue;
                }
                if ("Referer".equalsIgnoreCase(k)) {
                    headers.put("Referer", v);
                } else if ("User-Agent".equalsIgnoreCase(k)) {
                    headers.put("User-Agent", v);
                } else if ("Origin".equalsIgnoreCase(k)) {
                    headers.put("Origin", v);
                } else if ("Cookie".equalsIgnoreCase(k)) {
                    headers.put("Cookie", v);
                } else if ("Authorization".equalsIgnoreCase(k)) {
                    headers.put("Authorization", v);
                }
            }
        }
        if (!headers.containsKey("Referer") && pageUrl != null && !pageUrl.isBlank()) {
            headers.put("Referer", pageUrl);
        }
        if (!headers.containsKey("User-Agent") && fallbackUserAgent != null && !fallbackUserAgent.isBlank()) {
            headers.put("User-Agent", fallbackUserAgent);
        }
        String liveCookie = readLiveCookie(mediaUrl, pageUrl);
        if (liveCookie != null) {
            String merged = mergeCookies(headers.get("Cookie"), liveCookie);
            if (!merged.isBlank()) {
                headers.put("Cookie", merged);
            }
        }
        return headers;
    }

    /**
     * Merges a saved {@link VideoSource}'s static request headers with live WebView cookies
     * so playback after an app restart uses up-to-date session/clearance cookies.
     */
    public static Map<String, String> resolveLiveHeaders(VideoSource source) {
        if (source == null || !source.isNetwork()) {
            return java.util.Collections.emptyMap();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        String savedCookie = null;
        for (Map.Entry<String, String> entry : source.headers.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null || v.isBlank()) {
                continue;
            }
            if ("Cookie".equalsIgnoreCase(k)) {
                savedCookie = v;
            } else {
                headers.put(k, v);
            }
        }
        if (!hasHeaderIgnoreCase(headers, "Referer") && source.pageUrl != null && !source.pageUrl.isBlank()) {
            headers.put("Referer", source.pageUrl);
        }
        if (!hasHeaderIgnoreCase(headers, "User-Agent")) {
            headers.put("User-Agent", cleanMobileUserAgent(null));
        }
        String liveCookie = readLiveCookie(source.uri == null ? null : source.uri.toString(), source.pageUrl);
        String finalCookie = mergeCookies(savedCookie, liveCookie);
        if (!finalCookie.isBlank()) {
            headers.put("Cookie", finalCookie);
        }
        return headers;
    }

    public static void flushCookiesSafely() {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }
    }

    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String targetKey) {
        for (String key : headers.keySet()) {
            if (targetKey.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static String readLiveCookie(String mediaUrl, String pageUrl) {
        try {
            CookieManager cm = CookieManager.getInstance();
            String mediaCookie = (mediaUrl != null && !mediaUrl.isBlank()) ? cm.getCookie(mediaUrl) : null;
            String pageCookie = (pageUrl != null && !pageUrl.isBlank()) ? cm.getCookie(pageUrl) : null;
            String combined = mergeCookies(pageCookie, mediaCookie);
            return combined.isBlank() ? null : combined;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String mergeCookies(String baseCookie, String overrideCookie) {
        if ((baseCookie == null || baseCookie.isBlank()) && (overrideCookie == null || overrideCookie.isBlank())) {
            return "";
        }
        if (baseCookie == null || baseCookie.isBlank()) {
            return overrideCookie.trim();
        }
        if (overrideCookie == null || overrideCookie.isBlank()) {
            return baseCookie.trim();
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        putCookiePairs(pairs, baseCookie);
        putCookiePairs(pairs, overrideCookie);
        if (pairs.isEmpty()) {
            return overrideCookie.trim();
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : pairs.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    private static void putCookiePairs(Map<String, String> target, String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isBlank()) {
            return;
        }
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                String name = trimmed.substring(0, eq).trim();
                String value = trimmed.substring(eq + 1).trim();
                if (!name.isEmpty()) {
                    target.put(name, value);
                }
            }
        }
    }

    public static String resolveTitle(String pageTitle, Uri uri) {
        if (pageTitle != null && !pageTitle.isBlank()) {
            String clean = pageTitle.trim();
            if (!clean.equalsIgnoreCase("about:blank")) {
                return clean;
            }
        }
        String last = uri.getLastPathSegment();
        if (last != null && !last.isBlank()) {
            return last;
        }
        String host = uri.getHost();
        return (host != null && !host.isBlank()) ? host : "网页视频";
    }

    public static String extractFirstUrl(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = SHARED_URL_PATTERN.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        String url = matcher.group();
        while (url.endsWith(".") || url.endsWith(",") || url.endsWith(")") || url.endsWith("]")
                || url.endsWith("。") || url.endsWith("，") || url.endsWith("；") || url.endsWith(";")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.isBlank() ? null : url;
    }

    public static String extractTitleFromSharedText(String fullText, String url) {
        String remainder = fullText.replace(url, "").trim();
        remainder = remainder.replaceAll("[\\r\\n]+", " ").trim();
        if (remainder.length() > 80) {
            remainder = remainder.substring(0, 80).trim();
        }
        return remainder.isBlank() ? null : remainder;
    }
}
