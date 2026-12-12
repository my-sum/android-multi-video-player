package com.local.multivideo.sniffer;

import android.annotation.SuppressLint;
import android.content.Context;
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
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * High-speed, video-only sniffer:
 * - Pre-warmable offscreen WebView (eliminates cold-start delay on first tap)
 * - Runs Fast HTTP Probe AND offscreen WebView in parallel (race mode)
 * - Aggressively blocks CSS, fonts, images, audio, ads/trackers, media segments, and large video payloads
 *   inside shouldInterceptRequest so only HTML/JS/API/video-manifest requests use bandwidth
 * - Fast non-resetting settle after first video hit + early stop after page load
 */
public final class PageVideoSniffer {
    public interface Listener {
        void onHitsUpdated(List<VideoSource> hits);
        void onCompleted(List<VideoSource> hits, boolean timedOut);
    }

    private static final long PAGE_TIMEOUT_MS = 9_000L;
    private static final long SETTLE_AFTER_HIT_MS = 1_100L;
    private static final long EARLY_STOP_AFTER_LOAD_MS = 3_500L;
    private static final int HTTP_PROBE_TIMEOUT_MS = 2_500;
    private static final int MAX_HTML_PROBE_BYTES = 64 * 1024;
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

    private static final String AUTO_PROBE_JS = VideoSniffer.DOM_SCAN_JS + """
            (function() {
              try {
                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  v.muted = true;
                  if (v.paused && typeof v.play === 'function') {
                    var p = v.play();
                    if (p && typeof p.catch === 'function') p.catch(function(){});
                  }
                }
              } catch (e) {}
            })();
            """;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
    private final List<VideoSource> activeHits = new ArrayList<>();

    private WebView hiddenWebView;
    private volatile String webUserAgent = VideoSniffer.cleanMobileUserAgent(null);
    private volatile String activePageUrl = "";
    private volatile String activePageTitle = "";

    private volatile long activeSessionId;
    private boolean running;
    private boolean settleScheduled;
    private Listener activeListener;

    private final Runnable timeoutRunnable = () -> completeActiveSession(true);
    private final Runnable settleRunnable = () -> completeActiveSession(false);
    private final Runnable earlyStopRunnable = () -> completeActiveSession(false);
    private final Runnable delayedProbe1 = this::triggerDomProbe;
    private final Runnable delayedProbe2 = this::triggerDomProbe;
    private final Runnable delayedProbe3 = this::triggerDomProbe;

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
                } catch (Exception ignored) {
                }
            }
        });
    }

    public void sniff(String url, String titleHint, Map<String, String> headers, Listener listener) {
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
        activePageUrl = url;
        activePageTitle = titleHint == null ? "" : titleHint.trim();

        Map<String, String> safeHeaders = headers == null ? Collections.emptyMap() : new LinkedHashMap<>(headers);

        // Stage 0: Instant direct media URL check (0ms)
        Uri uri = Uri.parse(url);
        String directMime = VideoSniffer.detectMimeFromUrl(uri);
        if (directMime != null) {
            String title = VideoSniffer.resolveTitle(activePageTitle, uri);
            Map<String, String> merged = VideoSniffer.collectHeaders(url, safeHeaders, url, webUserAgent);
            VideoSource source = VideoSource.web(url, title, directMime, merged, url, null);
            recordHit(sessionId, source, false);
            completeActiveSession(false);
            return;
        }

        // Launch Stage 1 (Fast HTTP probe) AND Stage 2 (Resource-blocked WebView) IN PARALLEL!
        // Whichever detects video(s) first immediately updates the UI.
        startHeadlessWebView(sessionId, url, safeHeaders);

        probeExecutor.execute(() -> {
            ProbeOutcome outcome = fastHttpProbe(sessionId, url, activePageTitle, safeHeaders);
            if (sessionId != activeSessionId) {
                return;
            }
            if (outcome.directHit == null && outcome.htmlHits.isEmpty()) {
                return;
            }
            mainHandler.post(() -> {
                if (sessionId != activeSessionId || !running) {
                    return;
                }
                if (outcome.directHit != null) {
                    recordHit(sessionId, outcome.directHit, false);
                    completeActiveSession(false);
                    return;
                }
                for (VideoSource hit : outcome.htmlHits) {
                    recordHit(sessionId, hit, true);
                }
            });
        });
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

    private static final class ProbeOutcome {
        final VideoSource directHit;
        final List<VideoSource> htmlHits;

        ProbeOutcome(VideoSource directHit, List<VideoSource> htmlHits) {
            this.directHit = directHit;
            this.htmlHits = htmlHits;
        }
    }

    private ProbeOutcome fastHttpProbe(long sessionId, String targetUrl, String titleHint, Map<String, String> headers) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(HTTP_PROBE_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_PROBE_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", webUserAgent);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.9");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
            int code = conn.getResponseCode();
            if (sessionId != activeSessionId) {
                return new ProbeOutcome(null, Collections.emptyList());
            }
            if (code >= 200 && code < 400) {
                String finalUrl = conn.getURL().toString();
                String contentType = conn.getContentType();
                String directMime = VideoSniffer.detectMimeFromUrl(Uri.parse(finalUrl));
                if (directMime == null) {
                    directMime = VideoSniffer.normalizeMime(contentType);
                }
                if (directMime != null) {
                    Map<String, String> merged = VideoSniffer.collectHeaders(finalUrl, headers, targetUrl, webUserAgent);
                    String title = VideoSniffer.resolveTitle(titleHint, Uri.parse(finalUrl));
                    return new ProbeOutcome(
                            VideoSource.web(finalUrl, title, directMime, merged, targetUrl, null),
                            Collections.emptyList());
                }
                if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("html")) {
                    String snippet = readBoundedUtf8(conn.getInputStream(), MAX_HTML_PROBE_BYTES, sessionId);
                    if (sessionId != activeSessionId) {
                        return new ProbeOutcome(null, Collections.emptyList());
                    }
                    List<VideoSource> htmlHits = VideoSniffer.extractFromHtmlSnippet(
                            snippet, finalUrl, titleHint, webUserAgent);
                    if (!htmlHits.isEmpty()) {
                        return new ProbeOutcome(null, htmlHits);
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return new ProbeOutcome(null, Collections.emptyList());
    }

    private String readBoundedUtf8(InputStream in, int maxBytes, long sessionId) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(16384, maxBytes));
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while (total < maxBytes && sessionId == activeSessionId
                    && (read = stream.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                out.write(buf, 0, read);
                total += read;
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            return "";
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startHeadlessWebView(long sessionId, String url, Map<String, String> headers) {
        ensureHiddenWebView();
        clearTimers();
        mainHandler.postDelayed(timeoutRunnable, PAGE_TIMEOUT_MS);
        mainHandler.postDelayed(delayedProbe1, 700L);
        mainHandler.postDelayed(delayedProbe2, 1_700L);
        mainHandler.postDelayed(delayedProbe3, 3_000L);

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

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureHiddenWebView() {
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            return;
        }
        hiddenWebView = new WebView(appContext);
        int wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY);
        hiddenWebView.measure(wSpec, hSpec);
        hiddenWebView.layout(0, 0, 1080, 1920);

        WebSettings settings = hiddenWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setLoadsImagesAutomatically(false);
        settings.setBlockNetworkImage(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        webUserAgent = VideoSniffer.cleanMobileUserAgent(settings.getUserAgentString());
        settings.setUserAgentString(webUserAgent);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(hiddenWebView, true);

        hiddenWebView.addJavascriptInterface(new HiddenSnifferBridge(), VideoSniffer.JS_BRIDGE_NAME);
        hiddenWebView.setWebViewClient(new WebViewClient() {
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
                // If page finished loading and still no hits after 3.5s, stop early instead of waiting full timeout.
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
                        mainHandler.post(() -> recordHit(sid, candidate, true));
                        // Once a direct progressive video file (.mp4/.webm/etc.) is captured, block the hidden
                        // WebView from downloading megabytes of video bytes!
                        String badge = candidate.formatBadge();
                        if (!"HLS".equals(badge) && !"DASH".equals(badge)) {
                            return emptyResponse();
                        }
                        return super.shouldInterceptRequest(view, request);
                    }
                    // 2. Aggressively block CSS, fonts, images, ads, trackers, and media segments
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
                hiddenWebView.evaluateJavascript(AUTO_PROBE_JS, null);
            } catch (Exception ignored) {
            }
        }
    }

    private void recordHit(long sessionId, VideoSource candidate, boolean scheduleSettleTimer) {
        if (sessionId != activeSessionId || !running || candidate == null) {
            return;
        }
        for (VideoSource existing : activeHits) {
            if (existing.uri.equals(candidate.uri)) {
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
        // Schedule settle ONCE after first hit so sniffing closes briskly instead of resetting endlessly.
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
        mainHandler.removeCallbacks(delayedProbe3);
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
                mainHandler.post(() -> recordHit(sid, candidate, true));
            }
        }
    }
}
