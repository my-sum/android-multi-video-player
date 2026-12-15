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
 * Background video sniffer combining pure-HTTP extraction and an offscreen WebView pass:
 * <ul>
 *   <li>Stage 0: Direct media URL instant recognition.</li>
 *   <li>Stage 1: Pure background-thread HTTP extraction ({@link HttpPageVideoExtractor}).</li>
 *   <li>Stage 2: Compact offscreen WebView with:
 *       <ul>
 *         <li>{@code fetch} / {@code XHR} request URL, Content-Type MIME, and JSON/text response-body sniffing</li>
 *         <li>Smart lazy-player activation (scroll + safe single click on common play overlays)</li>
 *         <li>Automatic cross-origin player {@code <iframe>} follow-up with original Referer</li>
 *       </ul>
 *   </li>
 * </ul>
 */
public final class PageVideoSniffer {
    public interface Listener {
        void onHitsUpdated(List<VideoSource> hits);
        void onCompleted(List<VideoSource> hits, boolean timedOut);
    }

    private static final long PAGE_TIMEOUT_MS = 12_000L;
    private static final long SETTLE_AFTER_HIT_MS = 1_000L;
    private static final long EARLY_STOP_AFTER_LOAD_MS = 4_500L;
    private static final long IFRAME_STOP_AFTER_LOAD_MS = 3_500L;
    private static final int MAX_HITS = 10;
    private static final int MAX_IFRAME_FOLLOWS = 2;

    // Note: Keep .css unblocked because some modern web players require non-zero layout dimensions
    // before initializing HLS/DASH playback. Still block heavy images, fonts, ads, and segments.
    private static final String[] BLOCKED_EXTENSIONS = {
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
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

    private static final String[] IGNORED_IFRAME_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "googletagmanager.com",
            "googleadservices.com", "facebook.com/plugins", "ads.", "adserver.",
            "analytics.", "tracker.", "recaptcha", "hcaptcha", "turnstile", "comment",
            "disqus", "about:blank"
    };

    private static final String[] PLAYER_IFRAME_HINTS = {
            "player", "embed", "video", "/play", "stream", "vod", "hls", "m3u8",
            "dplayer", "artplayer", "jwplayer", "iframe", "media", "watch"
    };

    // JS hook: captures fetch/XHR media URLs, Content-Type MIME streams, AND media URLs embedded
    // inside JSON/text API response bodies (e.g. /api/video/info returning {"m3u8": "..."}).
    private static final String LIGHT_HOOK_JS = """
            (function() {
              if (!window.MultiVideoSniffer || window.__mvLightHooked) return;
              window.__mvLightHooked = true;
              var MEDIA_RE = /(?:https?(?:\\\\u002[fF]|\\\\\\/|\\/){2}|\\/\\/)[^\\s"'<>\\\\]+?\\.(?:m3u8|mpd|mp4|webm|m4v)(?:(?:\\?|\\\\u003[fF])[^\\s"'<>\\\\]*)?/gi;
              function unescapeUrl(raw) {
                return raw.replace(/\\\\\\//g, '/').replace(/\\\\u002[fF]/g, '/').replace(/\\\\u0026/g, '&').replace(/\\\\u003[fF]/g, '?').replace(/\\\\u003[dD]/g, '=');
              }
              function looksLikeMedia(u) {
                if (!u || typeof u !== 'string') return false;
                var l = u.toLowerCase();
                return l.indexOf('.m3u8') >= 0 || l.indexOf('.mpd') >= 0
                  || l.indexOf('.mp4') >= 0 || l.indexOf('.webm') >= 0
                  || l.indexOf('.m4v') >= 0 || l.indexOf('format=m3u8') >= 0
                  || l.indexOf('type=m3u8') >= 0 || l.indexOf('mime=video') >= 0;
              }
              function isMediaMime(ct) {
                if (!ct || typeof ct !== 'string') return false;
                var l = ct.toLowerCase();
                return l.indexOf('mpegurl') >= 0 || l.indexOf('dash+xml') >= 0 || l.indexOf('video/') === 0;
              }
              function isTextLikeMime(ct) {
                if (!ct || typeof ct !== 'string') return true;
                var l = ct.toLowerCase();
                return l.indexOf('json') >= 0 || l.indexOf('text') >= 0 || l.indexOf('javascript') >= 0
                  || l.indexOf('xml') >= 0 || l.indexOf('mpegurl') >= 0;
              }
              function report(u, mime) {
                if (!u || typeof u !== 'string') return;
                var t = unescapeUrl(u.trim());
                if (!t || t.startsWith('blob:') || t.startsWith('data:')) return;
                try {
                  var full = new URL(t, window.location.href).href;
                  if (mime || looksLikeMedia(full)) {
                    window.MultiVideoSniffer.onVideoFound(full, document.title || '', '', mime || '');
                  }
                } catch (e) {}
              }
              function scanTextBody(txt) {
                if (!txt || typeof txt !== 'string' || txt.length > 320000) return;
                if (txt.indexOf('#EXTM3U') === 0) return;
                var matches = txt.match(MEDIA_RE);
                if (!matches) return;
                var limit = Math.min(matches.length, 8);
                for (var i = 0; i < limit; i++) {
                  report(matches[i], '');
                }
              }
              try {
                var origFetch = window.fetch;
                if (typeof origFetch === 'function') {
                  window.fetch = function(input) {
                    var reqUrl = (typeof input === 'string') ? input : (input && input.url);
                    try { report(reqUrl, ''); } catch (e) {}
                    var p = origFetch.apply(this, arguments);
                    try {
                      if (p && typeof p.then === 'function') {
                        p.then(function(res) {
                          try {
                            if (!res) return;
                            var ct = res.headers ? (res.headers.get('content-type') || '') : '';
                            var finalUrl = res.url || reqUrl || '';
                            if (isMediaMime(ct)) {
                              report(finalUrl, ct.split(';')[0].trim());
                              return;
                            }
                            if (isTextLikeMime(ct) && res.clone) {
                              res.clone().text().then(function(body) {
                                if (body && body.indexOf('#EXTM3U') === 0 && finalUrl) {
                                  report(finalUrl, 'application/vnd.apple.mpegurl');
                                } else {
                                  scanTextBody(body);
                                }
                              }).catch(function() {});
                            }
                          } catch (e) {}
                        }).catch(function() {});
                      }
                    } catch (e) {}
                    return p;
                  };
                }
              } catch (e) {}
              try {
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                  try {
                    this.__mvUrl = String(url || '');
                    report(this.__mvUrl, '');
                  } catch (e) {}
                  return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                  try {
                    if (!this.__mvLoadBound) {
                      this.__mvLoadBound = true;
                      this.addEventListener('load', function() {
                        try {
                          var ct = this.getResponseHeader ? (this.getResponseHeader('content-type') || '') : '';
                          var finalUrl = this.responseURL || this.__mvUrl || '';
                          if (isMediaMime(ct)) {
                            report(finalUrl, ct.split(';')[0].trim());
                            return;
                          }
                          if ((!this.responseType || this.responseType === 'text') && this.responseText) {
                            if (this.responseText.indexOf('#EXTM3U') === 0 && finalUrl) {
                              report(finalUrl, 'application/vnd.apple.mpegurl');
                            } else if (isTextLikeMime(ct)) {
                              scanTextBody(this.responseText);
                            }
                          }
                        } catch (e) {}
                      });
                    }
                  } catch (e) {}
                  return origSend.apply(this, arguments);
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
              var foundAnyMediaSrc = false;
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
                    if (u1) {
                      foundAnyMediaSrc = true;
                      window.MultiVideoSniffer.onVideoFound(u1, title, resolveUrl(poster, base), '');
                    }
                  }
                  if (v.src) {
                    var u2 = resolveUrl(v.src, base);
                    if (u2) {
                      foundAnyMediaSrc = true;
                      window.MultiVideoSniffer.onVideoFound(u2, title, resolveUrl(poster, base), '');
                    }
                  }
                  var sources = v.querySelectorAll('source');
                  for (var j = 0; j < sources.length; j++) {
                    var s = sources[j];
                    if (s.src) {
                      var u3 = resolveUrl(s.src, base);
                      if (u3) {
                        foundAnyMediaSrc = true;
                        window.MultiVideoSniffer.onVideoFound(u3, title, resolveUrl(poster, base), s.type || '');
                      }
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
                var metas = doc.querySelectorAll('meta[property^="og:video"], meta[name="twitter:player:stream"]');
                for (var m = 0; m < metas.length; m++) {
                  var mc = resolveUrl(metas[m].getAttribute('content') || '', base);
                  if (mc) window.MultiVideoSniffer.onVideoFound(mc, docTitle, '', '');
                }
                if (doc === document && window.MultiVideoSniffer.onPageDescription) {
                  var descEl = doc.querySelector('meta[name="description"], meta[property="og:description"], meta[name="twitter:description"]');
                  if (descEl) {
                    var dc = (descEl.getAttribute('content') || '').replace(/\\s+/g, ' ').trim();
                    if (dc) window.MultiVideoSniffer.onPageDescription(dc.substring(0, 160));
                  }
                }
                var iframes = doc.querySelectorAll('iframe');
                for (var f = 0; f < iframes.length; f++) {
                  var frame = iframes[f];
                  var fsrc = resolveUrl(frame.getAttribute('src') || frame.getAttribute('data-src') || '', base);
                  if (fsrc && window.MultiVideoSniffer.onIframeFound) {
                    var w = frame.offsetWidth || parseInt(frame.getAttribute('width') || '0', 10) || 0;
                    var h = frame.offsetHeight || parseInt(frame.getAttribute('height') || '0', 10) || 0;
                    window.MultiVideoSniffer.onIframeFound(fsrc, w, h);
                  }
                  try {
                    if (frame.contentDocument) scanDoc(frame.contentDocument, fsrc || base);
                  } catch (e) {}
                }
              }
              try { scanDoc(document, window.location.href); } catch (e) {}
              if (!foundAnyMediaSrc && !window.__mvPlayActivated) {
                window.__mvPlayActivated = true;
                try {
                  var selectors = [
                    '.vjs-big-play-button', '.dplayer-play-icon', '.dplayer-bezel-icon',
                    '.art-state', '.plyr__control--overlaid', '.xgplayer-start', '.jw-display-icon-container',
                    '[class*="play-btn"]', '[class*="playBtn"]', '[class*="play_btn"]',
                    '[class*="play-icon"]', '[aria-label*="Play" i]', '[aria-label*="播放"]',
                    'button[title*="播放"]', 'video'
                  ];
                  for (var k = 0; k < selectors.length; k++) {
                    var el = document.querySelector(selectors[k]);
                    if (el && typeof el.click === 'function') {
                      el.click();
                      break;
                    }
                  }
                } catch (e) {}
              }
            })();
            """;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
    private final List<VideoSource> activeHits = new ArrayList<>();
    private final Set<String> webViewHitUrls = new LinkedHashSet<>();
    private final List<String> candidateIframes = new ArrayList<>();
    private final Set<String> triedIframeUrls = new LinkedHashSet<>();

    private WebView hiddenWebView;
    private String defaultMobileUa;
    private volatile String webUserAgent = VideoSniffer.cleanMobileUserAgent(null);
    private volatile String activePageUrl = "";
    private volatile String activePageTitle = "";
    private volatile String activePageDescription = "";
    private volatile boolean inIframeFollow;
    private int iframeFollowsUsed;

    private volatile long activeSessionId;
    private volatile boolean running;
    private boolean settleScheduled;
    private Listener activeListener;

    private final Runnable timeoutRunnable = () -> completeActiveSession(true);
    private final Runnable settleRunnable = () -> completeActiveSession(false);
    private final Runnable earlyStopRunnable = this::onStageQuiet;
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
                    hiddenWebView.onPause();
                } catch (Exception ignored) {
                }
            }
        });
    }

    public boolean isLiveWebViewHit(VideoSource source) {
        return source != null && source.uri != null && webViewHitUrls.contains(source.uri.toString());
    }

    public String getLastPageDescription() {
        return activePageDescription == null ? "" : activePageDescription;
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
        inIframeFollow = false;
        iframeFollowsUsed = 0;
        activeListener = listener;
        activeHits.clear();
        webViewHitUrls.clear();
        candidateIframes.clear();
        triedIframeUrls.clear();
        activePageUrl = url;
        activePageTitle = titleHint == null ? "" : titleHint.trim();
        activePageDescription = "";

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
                HttpPageVideoExtractor.PageExtractionResult httpResult =
                        HttpPageVideoExtractor.extractDetailedFromPageUrl(
                                url, activePageTitle, safeHeaders, webUserAgent);
                List<VideoSource> httpHits = httpResult.sources;
                if (sessionId != activeSessionId) {
                    return;
                }
                if (httpResult.pageDescription != null && !httpResult.pageDescription.isBlank()) {
                    activePageDescription = httpResult.pageDescription;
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
        inIframeFollow = false;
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
        mainHandler.postDelayed(delayedProbe1, 1_000L);
        mainHandler.postDelayed(delayedProbe2, 2_400L);
        mainHandler.postDelayed(delayedProbe3, 4_000L);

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

    /**
     * Called when the current page finishes loading and remains quiet without any video hits.
     * Before giving up, follows up to {@link #MAX_IFRAME_FOLLOWS} cross-origin player iframes.
     */
    private void onStageQuiet() {
        if (!running) {
            return;
        }
        if (!activeHits.isEmpty()) {
            completeActiveSession(false);
            return;
        }
        String nextIframe = pollNextCandidateIframe();
        if (nextIframe != null && hiddenWebView != null) {
            inIframeFollow = true;
            iframeFollowsUsed++;
            mainHandler.removeCallbacks(earlyStopRunnable);
            mainHandler.removeCallbacks(delayedProbe1);
            mainHandler.removeCallbacks(delayedProbe2);
            mainHandler.removeCallbacks(delayedProbe3);
            mainHandler.postDelayed(delayedProbe1, 900L);
            mainHandler.postDelayed(delayedProbe2, 2_200L);
            mainHandler.postDelayed(earlyStopRunnable, IFRAME_STOP_AFTER_LOAD_MS + 1_500L);
            Map<String, String> iframeHeaders = new LinkedHashMap<>();
            if (activePageUrl != null && !activePageUrl.isBlank()) {
                iframeHeaders.put("Referer", activePageUrl);
            }
            try {
                hiddenWebView.stopLoading();
                hiddenWebView.loadUrl(nextIframe, iframeHeaders);
                return;
            } catch (Exception ignored) {
            }
        }
        completeActiveSession(false);
    }

    private String pollNextCandidateIframe() {
        if (iframeFollowsUsed >= MAX_IFRAME_FOLLOWS) {
            return null;
        }
        while (!candidateIframes.isEmpty()) {
            String url = candidateIframes.remove(0);
            if (url != null && !url.isBlank()
                    && !url.equalsIgnoreCase(activePageUrl)
                    && triedIframeUrls.add(url)) {
                return url;
            }
        }
        return null;
    }

    private void registerCandidateIframe(String iframeUrl, int width, int height) {
        if (!running || iframeUrl == null || iframeUrl.isBlank()) {
            return;
        }
        String lower = iframeUrl.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return;
        }
        if (iframeUrl.equalsIgnoreCase(activePageUrl) || triedIframeUrls.contains(iframeUrl)
                || candidateIframes.contains(iframeUrl)) {
            return;
        }
        for (String ignored : IGNORED_IFRAME_KEYWORDS) {
            if (lower.contains(ignored)) {
                return;
            }
        }
        boolean hasPlayerHint = false;
        for (String hint : PLAYER_IFRAME_HINTS) {
            if (lower.contains(hint)) {
                hasPlayerHint = true;
                break;
            }
        }
        boolean largeBox = width >= 220 && height >= 140;
        if (!hasPlayerHint && !largeBox) {
            return;
        }
        if (hasPlayerHint) {
            candidateIframes.add(0, iframeUrl);
        } else if (candidateIframes.size() < 4) {
            candidateIframes.add(iframeUrl);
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
        int wSpec = View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY);
        hiddenWebView.measure(wSpec, hSpec);
        hiddenWebView.layout(0, 0, 390, 844);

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
                if (!inIframeFollow && url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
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
                if (!inIframeFollow && url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    activePageUrl = url;
                }
                if (!inIframeFollow) {
                    String title = view.getTitle();
                    if (title != null && !title.isBlank() && activePageTitle.isBlank()) {
                        activePageTitle = title;
                    }
                }
                triggerDomProbe();
                mainHandler.removeCallbacks(earlyStopRunnable);
                if (activeHits.isEmpty()) {
                    mainHandler.postDelayed(earlyStopRunnable,
                            inIframeFollow ? IFRAME_STOP_AFTER_LOAD_MS : EARLY_STOP_AFTER_LOAD_MS);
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
                    // 2. Block heavy fonts, images, ads, trackers, and media segments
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
        inIframeFollow = false;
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
                mainHandler.post(() -> recordHit(sid, candidate, true, true));
            }
        }

        @JavascriptInterface
        public void onIframeFound(String iframeUrl, int width, int height) {
            final long sid = activeSessionId;
            if (!running || inIframeFollow) {
                return;
            }
            mainHandler.post(() -> {
                if (sid == activeSessionId && running && !inIframeFollow) {
                    registerCandidateIframe(iframeUrl, width, height);
                }
            });
        }

        @JavascriptInterface
        public void onPageDescription(String description) {
            if (!running || inIframeFollow || description == null || description.isBlank()) {
                return;
            }
            String trimmed = description.trim();
            if (trimmed.length() > activePageDescription.length()) {
                activePageDescription = trimmed;
            }
        }
    }
}
