package com.local.multivideo.sniffer;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.local.multivideo.core.VideoSource;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight, non-blocking background video sniffer:
 * <ul>
 *   <li>Runs pure background-thread HTTP extraction ({@link HttpPageVideoExtractor}) first or in
 *       parallel without touching the UI thread.</li>
 *   <li>When JS execution is needed, uses a tiny (360×640), resource-blocked offscreen WebView
 *       (no images, no CSS, no fonts, no media segments, no ads, no layout reflows, no
 *       MutationObserver storms) and immediately pauses Chromium when idle.</li>
 * </ul>
 */
public final class PageVideoSniffer {
    public interface Listener {
        void onHitsUpdated(List<VideoSource> hits);
        void onCompleted(List<VideoSource> hits, boolean timedOut);
    }

    private static final long PAGE_TIMEOUT_MS = 7_500L;
    private static final long SETTLE_AFTER_HIT_MS = 1_000L;
    private static final long EARLY_STOP_AFTER_LOAD_MS = 2_800L;
    private static final int MAX_HITS = 10;

    private static final String[] BLOCKED_EXTENSIONS = {
            ".css", ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg", ".ico", ".avif",
            ".ts", ".m4s", ".m4a", ".aac", ".mp3", ".ogg", ".wav", ".flac",
            ".vtt", ".srt", ".ass", ".map"
    };

    private static final String[] BLOCKED_AD_HOST_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "google-analytics.com",
            "googletagmanager.com", "googleadservices.com", "adservice.google",
            "facebook.net", "connect.facebook.", "hm.baidu.com", "pos.baidu.com",
            "cpro.baidu.com", "cnzz.com", "umeng.com", "growingio.com",
            "sensorsdata.", "byteoversea.com/monitor", "ads.", "adserver.",
            "analytics.", "telemetry.", "tracker."
    };

    // Lightweight JS hook: captures fetch/XHR media URLs and inspects <video>/<source>
    // WITHOUT MutationObserver storms or getBoundingClientRect() layout reflows.
    private static final String LIGHT_HOOK_JS = """
            (function() {
              if (!window.MultiVideoSniffer || window.__mvLightHooked) return;
              window.__mvLightHooked = true;
              function looksLikeMedia(u) {
                if (!u || typeof u !== 'string') return false;
                var l = u.toLowerCase();
                return l.indexOf('.m3u8') >= 0 || l.indexOf('.mpd') >= 0
                  || l.indexOf('.mp4') >= 0 || l.indexOf('.webm') >= 0
                  || l.indexOf('.m4v') >= 0 || l.indexOf('format=m3u8') >= 0
                  || l.indexOf('mime=video') >= 0;
              }
              function report(u) {
                if (!u || typeof u !== 'string') return;
                var t = u.trim();
                if (!t || t.startsWith('blob:') || t.startsWith('data:')) return;
                try {
                  var full = new URL(t, window.location.href).href;
                  if (looksLikeMedia(full)) {
                    window.MultiVideoSniffer.onVideoFound(full, document.title || '', '', '');
                  }
                } catch (e) {}
              }
              try {
                var origFetch = window.fetch;
                if (typeof origFetch === 'function') {
                  window.fetch = function(input) {
                    try { report(typeof input === 'string' ? input : (input && input.url)); } catch (e) {}
                    return origFetch.apply(this, arguments);
                  };
                }
              } catch (e) {}
              try {
                var origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                  try { report(String(url)); } catch (e) {}
                  return origOpen.apply(this, arguments);
                };
              } catch (e) {}
            })();
            """;

    private static final String LIGHT_PROBE_JS = LIGHT_HOOK_JS + """
            (function() {
              if (!window.MultiVideoSniffer) return;
              function resolveUrl(raw, base) {
                if (!raw || typeof raw !== 'string') return '';
                var t = raw.trim();
                if (!t || t.startsWith('blob:') || t.startsWith('data:') || t.startsWith('javascript:')) return '';
                try { return new URL(t, base || window.location.href).href; } catch (e) { return ''; }
              }
              function scanDoc(doc, base) {
                if (!doc) return;
                var docTitle = doc.title || document.title || '';
                var videos = doc.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  var title = v.getAttribute('title') || v.getAttribute('aria-label') || docTitle;
                  var poster = v.poster || '';
                  if (v.currentSrc) {
                    var u1 = resolveUrl(v.currentSrc, base);
                    if (u1) window.MultiVideoSniffer.onVideoFound(u1, title, resolveUrl(poster, base), '');
                  }
                  if (v.src) {
                    var u2 = resolveUrl(v.src, base);
                    if (u2) window.MultiVideoSniffer.onVideoFound(u2, title, resolveUrl(poster, base), '');
                  }
                  var sources = v.querySelectorAll('source');
                  for (var j = 0; j < sources.length; j++) {
                    var s = sources[j];
                    if (s.src) {
                      var u3 = resolveUrl(s.src, base);
                      if (u3) window.MultiVideoSniffer.onVideoFound(u3, title, resolveUrl(poster, base), s.type || '');
                    }
                  }
                  try {
                    v.muted = true;
                    if (v.paused && typeof v.play === 'function') {
                      var p = v.play();
                      if (p && typeof p.catch === 'function') p.catch(function(){});
                    }
                  } catch (e) {}
                }
                var iframes = doc.querySelectorAll('iframe');
                for (var f = 0; f < iframes.length; f++) {
                  try {
                    if (iframes[f].contentDocument) scanDoc(iframes[f].contentDocument, iframes[f].src || base);
                  } catch (e) {}
                }
              }
              try { scanDoc(document, window.location.href); } catch (e) {}
            })();
            """;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
    private final List<VideoSource> activeHits = new ArrayList<>();
    private final Set<String> webViewHitUrls = new LinkedHashSet<>();

    private WebView hiddenWebView;
    private String defaultMobileUa;
    private volatile String webUserAgent = VideoSniffer.cleanMobileUserAgent(null);
    private volatile String activePageUrl = "";
    private volatile String activePageTitle = "";

    private volatile long activeSessionId;
    private volatile boolean running;
    private boolean settleScheduled;
    private Listener activeListener;

    private final Runnable timeoutRunnable = () -> completeActiveSession(true);
    private final Runnable settleRunnable = () -> completeActiveSession(false);
    private final Runnable earlyStopRunnable = () -> completeActiveSession(false);
    private final Runnable delayedProbe1 = this::triggerDomProbe;
    private final Runnable delayedProbe2 = this::triggerDomProbe;

    public PageVideoSniffer(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /**
     * Pre-initializes Chromium WebView while idle so the first user tap has zero cold-start lag.
     */
    public void warmUp() {
        mainHandler.post(() -> {
            if (hiddenWebView == null) {
                try {
                    ensureHiddenWebView();
                    hiddenWebView.onPause();
                } catch (Exception ignored) {
                }
            }
        });
    }

    public boolean isLiveWebViewHit(VideoSource source) {
        return source != null && source.uri != null && webViewHitUrls.contains(source.uri.toString());
    }

    /**
     * Standard sniff: tries pure-background HTTP extraction first, and only falls back to
     * the lightweight offscreen WebView when pure HTTP yields no video streams.
     */
    public void sniff(String url, String titleHint, Map<String, String> headers, Listener listener) {
        sniffInternal(url, titleHint, headers, true, listener);
    }

    /**
     * Lightweight offscreen WebView pass without re-running HTTP extraction
     * (used by {@link VideoLinkRefresher} after Stage 1 pure-HTTP already ran).
     */
    void sniffWebViewOnly(String url, String titleHint, Map<String, String> headers, Listener listener) {
        sniffInternal(url, titleHint, headers, false, listener);
    }

    private void sniffInternal(
            String url,
            String titleHint,
            Map<String, String> headers,
            boolean tryHttpFirst,
            Listener listener) {
        cancel();
        if (url == null || url.isBlank()) {
            if (listener != null) {
                listener.onCompleted(Collections.emptyList(), false);
            }
            return;
        }
        final long sessionId = ++activeSessionId;
        running = true;
        settleScheduled = false;
        activeListener = listener;
        activeHits.clear();
        webViewHitUrls.clear();
        activePageUrl = url;
        activePageTitle = titleHint == null ? "" : titleHint.trim();

        Map<String, String> safeHeaders = headers == null ? Collections.emptyMap() : new LinkedHashMap<>(headers);

        // Stage 0: Instant direct media URL check (0ms, no network)
        Uri uri = Uri.parse(url);
        String directMime = VideoSniffer.detectMimeFromUrl(uri);
        if (directMime != null) {
            String title = VideoSniffer.resolveTitle(activePageTitle, uri);
            Map<String, String> merged = VideoSniffer.collectHeaders(url, safeHeaders, url, webUserAgent);
            VideoSource source = VideoSource.web(url, title, directMime, merged, url, null);
            recordHit(sessionId, source, false, false);
            completeActiveSession(false);
            return;
        }

        if (tryHttpFirst) {
            probeExecutor.execute(() -> {
                List<VideoSource> httpHits = HttpPageVideoExtractor.extractFromPageUrl(
                        url, activePageTitle, safeHeaders, webUserAgent);
                if (sessionId != activeSessionId) {
                    return;
                }
                mainHandler.post(() -> {
                    if (sessionId != activeSessionId || !running) {
                        return;
                    }
                    if (!httpHits.isEmpty()) {
                        for (VideoSource hit : httpHits) {
                            recordHit(sessionId, hit, false, false);
                        }
                        completeActiveSession(false);
                        return;
                    }
                    startHeadlessWebView(sessionId, url, safeHeaders);
                });
            });
        } else {
            startHeadlessWebView(sessionId, url, safeHeaders);
        }
    }

    public void cancel() {
        activeSessionId++;
        running = false;
        settleScheduled = false;
        activeListener = null;
        clearTimers();
        if (hiddenWebView != null) {
            try {
                hiddenWebView.stopLoading();
                hiddenWebView.loadUrl("about:blank");
                hiddenWebView.onPause();
            } catch (Exception ignored) {
            }
        }
    }

    public void destroy() {
        cancel();
        if (hiddenWebView != null) {
            try {
                hiddenWebView.stopLoading();
                hiddenWebView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
                hiddenWebView.destroy();
            } catch (Exception ignored) {
            }
            hiddenWebView = null;
        }
        probeExecutor.shutdownNow();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startHeadlessWebView(long sessionId, String url, Map<String, String> headers) {
        ensureHiddenWebView();
        applyRequestUserAgent(headers);
        clearTimers();
        mainHandler.postDelayed(timeoutRunnable, PAGE_TIMEOUT_MS);
        mainHandler.postDelayed(delayedProbe1, 1_100L);
        mainHandler.postDelayed(delayedProbe2, 2_400L);

        if (sessionId != activeSessionId || !running) {
            return;
        }
        try {
            hiddenWebView.onResume();
            if (headers.isEmpty()) {
                hiddenWebView.loadUrl(url);
            } else {
                hiddenWebView.loadUrl(url, headers);
            }
        } catch (Exception e) {
            completeActiveSession(false);
        }
    }

    private void applyRequestUserAgent(Map<String, String> headers) {
        if (hiddenWebView == null) {
            return;
        }
        String requestedUa = null;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(entry.getKey())
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    requestedUa = entry.getValue().trim();
                    break;
                }
            }
        }
        String effectiveUa = requestedUa != null
                ? requestedUa
                : (defaultMobileUa != null ? defaultMobileUa : VideoSniffer.cleanMobileUserAgent(null));
        if (!effectiveUa.equals(webUserAgent)) {
            webUserAgent = effectiveUa;
            hiddenWebView.getSettings().setUserAgentString(effectiveUa);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureHiddenWebView() {
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            return;
        }
        hiddenWebView = new WebView(appContext);
        // Compact offscreen viewport minimizes Chromium layout/raster overhead on the main thread.
        int wSpec = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY);
        hiddenWebView.measure(wSpec, hSpec);
        hiddenWebView.layout(0, 0, 360, 640);

        WebSettings settings = hiddenWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setLoadsImagesAutomatically(false);
        settings.setBlockNetworkImage(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        defaultMobileUa = VideoSniffer.cleanMobileUserAgent(settings.getUserAgentString());
        webUserAgent = defaultMobileUa;
        settings.setUserAgentString(webUserAgent);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(hiddenWebView, true);

        hiddenWebView.addJavascriptInterface(new HiddenSnifferBridge(), VideoSniffer.JS_BRIDGE_NAME);
        hiddenWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (!running) {
                    return;
                }
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    activePageUrl = url;
                }
                try {
                    view.evaluateJavascript(LIGHT_HOOK_JS, null);
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!running) {
                    return;
                }
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    activePageUrl = url;
                }
                String title = view.getTitle();
                if (title != null && !title.isBlank() && activePageTitle.isBlank()) {
                    activePageTitle = title;
                }
                triggerDomProbe();
                mainHandler.removeCallbacks(earlyStopRunnable);
                if (activeHits.isEmpty()) {
                    mainHandler.postDelayed(earlyStopRunnable, EARLY_STOP_AFTER_LOAD_MS);
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                final long sid = activeSessionId;
                if (!running || request == null || request.getUrl() == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                Uri reqUri = request.getUrl();
                if (!request.isForMainFrame()) {
                    // 1. Check if this request is a playable video candidate
                    VideoSource candidate = VideoSniffer.inspectRequest(
                            request, activePageUrl, activePageTitle, webUserAgent);
                    if (candidate != null) {
                        mainHandler.post(() -> recordHit(sid, candidate, true, true));
                        String badge = candidate.formatBadge();
                        if (!"HLS".equals(badge) && !"DASH".equals(badge)) {
                            return emptyResponse();
                        }
                        return super.shouldInterceptRequest(view, request);
                    }
                    // 2. Always block CSS, fonts, images, ads, trackers, and media segments
                    if (shouldBlockNonVideoResource(reqUri)) {
                        return emptyResponse();
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
    }

    private static boolean shouldBlockNonVideoResource(Uri uri) {
        String host = uri.getHost();
        if (host != null) {
            String lowerHost = host.toLowerCase(Locale.ROOT);
            for (String blocked : BLOCKED_AD_HOST_KEYWORDS) {
                if (lowerHost.contains(blocked)) {
                    return true;
                }
            }
        }
        String path = uri.getPath();
        if (path != null) {
            String lowerPath = path.toLowerCase(Locale.ROOT);
            for (String ext : BLOCKED_EXTENSIONS) {
                if (lowerPath.endsWith(ext)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
    }

    private void triggerDomProbe() {
        if (hiddenWebView != null && running) {
            try {
                hiddenWebView.evaluateJavascript(LIGHT_PROBE_JS, null);
            } catch (Exception ignored) {
            }
        }
    }

    private void recordHit(long sessionId, VideoSource candidate, boolean scheduleSettleTimer, boolean fromWebView) {
        if (sessionId != activeSessionId || !running || candidate == null) {
            return;
        }
        if (fromWebView) {
            webViewHitUrls.add(candidate.uri.toString());
        }
        for (int i = 0; i < activeHits.size(); i++) {
            VideoSource existing = activeHits.get(i);
            if (existing.uri.equals(candidate.uri)) {
                if (fromWebView && candidate.headers.size() > existing.headers.size()) {
                    activeHits.set(i, candidate);
                }
                return;
            }
        }
        if (activeHits.size() >= MAX_HITS) {
            return;
        }
        String badge = candidate.formatBadge();
        if ("HLS".equals(badge) || "DASH".equals(badge)) {
            activeHits.add(0, candidate);
        } else {
            activeHits.add(candidate);
        }
        mainHandler.removeCallbacks(earlyStopRunnable);
        if (activeListener != null) {
            activeListener.onHitsUpdated(Collections.unmodifiableList(new ArrayList<>(activeHits)));
        }
        if (scheduleSettleTimer && !settleScheduled) {
            settleScheduled = true;
            mainHandler.postDelayed(settleRunnable, SETTLE_AFTER_HIT_MS);
        }
    }

    private void completeActiveSession(boolean timedOut) {
        if (!running) {
            return;
        }
        running = false;
        settleScheduled = false;
        clearTimers();
        if (hiddenWebView != null) {
            try {
                hiddenWebView.stopLoading();
                hiddenWebView.loadUrl("about:blank");
                hiddenWebView.onPause();
            } catch (Exception ignored) {
            }
        }
        Listener listener = activeListener;
        activeListener = null;
        if (!activeHits.isEmpty()) {
            VideoSniffer.flushCookiesSafely();
        }
        if (listener != null) {
            listener.onCompleted(Collections.unmodifiableList(new ArrayList<>(activeHits)), timedOut);
        }
    }

    private void clearTimers() {
        mainHandler.removeCallbacks(timeoutRunnable);
        mainHandler.removeCallbacks(settleRunnable);
        mainHandler.removeCallbacks(earlyStopRunnable);
        mainHandler.removeCallbacks(delayedProbe1);
        mainHandler.removeCallbacks(delayedProbe2);
    }

    private final class HiddenSnifferBridge {
        @JavascriptInterface
        public void onVideoFound(String mediaUrl, String domTitle, String posterUrl, String mimeType) {
            final long sid = activeSessionId;
            if (!running) {
                return;
            }
            String effectiveTitle = (domTitle != null && !domTitle.isBlank()) ? domTitle : activePageTitle;
            VideoSource candidate = VideoSniffer.inspectDomVideo(
                    mediaUrl, effectiveTitle, posterUrl, mimeType, activePageUrl, webUserAgent);
            if (candidate != null) {
                mainHandler.post(() -> recordHit(sid, candidate, true, true));
            }
        }
    }
}
