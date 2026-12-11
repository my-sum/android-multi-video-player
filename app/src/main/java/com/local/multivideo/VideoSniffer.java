package com.local.multivideo;

import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;

import androidx.media3.common.MimeTypes;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class VideoSniffer {
    static final String JS_BRIDGE_NAME = "MultiVideoSniffer";

    static final String DOM_SCAN_JS = """
            (function() {
              if (!window.MultiVideoSniffer) return;
              function resolveUrl(raw) {
                if (!raw || typeof raw !== 'string') return '';
                var trimmed = raw.trim();
                if (!trimmed || trimmed.startsWith('blob:') || trimmed.startsWith('data:') || trimmed.startsWith('javascript:')) return '';
                try { return new URL(trimmed, window.location.href).href; } catch (e) { return ''; }
              }
              function report(url, title, poster, mime) {
                var full = resolveUrl(url);
                if (!full) return;
                window.MultiVideoSniffer.onVideoFound(full, title || document.title || '', resolveUrl(poster || ''), mime || '');
              }
              function scanDoc(doc) {
                if (!doc) return;
                var videos = doc.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  var title = v.getAttribute('title') || v.getAttribute('aria-label') || doc.title || '';
                  var poster = v.poster || '';
                  if (v.currentSrc) report(v.currentSrc, title, poster, '');
                  if (v.src) report(v.src, title, poster, '');
                  var sources = v.querySelectorAll('source');
                  for (var j = 0; j < sources.length; j++) {
                    var s = sources[j];
                    if (s.src) report(s.src, title, poster, s.type || '');
                  }
                }
              }
              scanDoc(document);
              if (!window.__mvSnifferBound) {
                window.__mvSnifferBound = true;
                var timer = null;
                function scheduleScan() {
                  if (timer) return;
                  timer = setTimeout(function() {
                    timer = null;
                    scanDoc(document);
                  }, 400);
                }
                document.addEventListener('play', scheduleScan, true);
                document.addEventListener('loadedmetadata', scheduleScan, true);
                document.addEventListener('loadeddata', scheduleScan, true);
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

    private VideoSniffer() {}

    static VideoSource inspectRequest(WebResourceRequest request, String pageUrl,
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
        String mimeType = detectMimeFromUrl(uri);
        if (mimeType == null && !hasVideoQueryHint(uri)) {
            return null;
        }
        Map<String, String> headers = collectHeaders(url, request.getRequestHeaders(), pageUrl, fallbackUserAgent);
        String title = resolveTitle(pageTitle, uri);
        return VideoSource.web(url, title, mimeType, headers, pageUrl, null);
    }

    static VideoSource inspectDomVideo(String mediaUrl, String domTitle, String posterUrl,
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

    static boolean isHttpUrl(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static boolean isIgnoredResource(Uri uri) {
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

    static String detectMimeFromUrl(Uri uri) {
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

    private static String normalizeMime(String raw) {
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

    private static Map<String, String> collectHeaders(String mediaUrl, Map<String, String> requestHeaders,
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
                }
            }
        }
        if (!headers.containsKey("Referer") && pageUrl != null && !pageUrl.isBlank()) {
            headers.put("Referer", pageUrl);
        }
        if (!headers.containsKey("User-Agent") && fallbackUserAgent != null && !fallbackUserAgent.isBlank()) {
            headers.put("User-Agent", fallbackUserAgent);
        }
        if (!headers.containsKey("Cookie")) {
            try {
                String cookie = CookieManager.getInstance().getCookie(mediaUrl);
                if ((cookie == null || cookie.isBlank()) && pageUrl != null && !pageUrl.isBlank()) {
                    cookie = CookieManager.getInstance().getCookie(pageUrl);
                }
                if (cookie != null && !cookie.isBlank()) {
                    headers.put("Cookie", cookie);
                }
            } catch (Exception ignored) {
            }
        }
        return headers;
    }

    private static String resolveTitle(String pageTitle, Uri uri) {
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
}
