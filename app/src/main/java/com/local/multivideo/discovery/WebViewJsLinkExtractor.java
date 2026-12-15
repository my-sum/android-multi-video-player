package com.local.multivideo.discovery;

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

import com.local.multivideo.sniffer.HttpPageVideoExtractor;
import com.local.multivideo.sniffer.VideoSniffer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Offscreen WebView JS-capable {@link PageLinkExtractor} used as an adaptive fallback when
 * {@link HttpHtmlLinkExtractor} encounters SPA shells, lazy-loaded lists, or anti-bot challenges.
 *
 * <p>Shares {@link CookieManager} with the built-in browser so user login/verification cookies carry
 * over automatically, scrolls lightly to trigger lazy cards, extracts structured card links +
 * embedded video signals from the live DOM, and applies {@link LinkPatternClusterer}.</p>
 */
public final class WebViewJsLinkExtractor implements PageLinkExtractor {
    public static final String NAME = "webview_js";

    private static final long TOTAL_TIMEOUT_MS = 11_000L;
    private static final long FIRST_PROBE_DELAY_MS = 1_200L;
    private static final long SECOND_PROBE_DELAY_MS = 3_200L;
    private static final long FINAL_PROBE_DELAY_MS = 5_500L;
    private static final int MAX_LINKS = 220;
    private static final int SUFFICIENT_LINKS = 6;

    private static final String[] BLOCKED_EXTENSIONS = {
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg", ".ico", ".avif",
            ".ts", ".m4s", ".m4a", ".aac", ".mp3", ".ogg", ".wav", ".flac", ".map"
    };

    private static final String[] BLOCKED_AD_HOSTS = {
            "doubleclick.net", "googlesyndication.com", "google-analytics.com",
            "googletagmanager.com", "googleadservices.com", "adservice.google",
            "facebook.net", "connect.facebook.", "hm.baidu.com", "pos.baidu.com",
            "cpro.baidu.com", "cnzz.com", "umeng.com", "growingio.com",
            "sensorsdata.", "ads.", "adserver.", "analytics.", "telemetry.", "tracker."
    };

    private static final String JS_BRIDGE_NAME = "MvLinkExtractorBridge";

    private static final String DOM_LINK_EXTRACT_JS = """
            (function() {
              if (!window.MvLinkExtractorBridge) return;
              function absUrl(raw) {
                if (!raw || typeof raw !== 'string') return '';
                var t = raw.trim();
                if (!t || t.startsWith('#') || t.startsWith('javascript:') || t.startsWith('mailto:') || t.startsWith('tel:') || t.startsWith('data:') || t.startsWith('blob:')) return '';
                try { return new URL(t, window.location.href).href.split('#')[0]; } catch (e) { return ''; }
              }
              function clean(s) {
                return (s || '').replace(/\\s+/g, ' ').trim();
              }
              function findCard(el) {
                var cur = el;
                for (var d = 0; d < 4 && cur && cur.parentElement; d++) {
                  cur = cur.parentElement;
                  var tag = (cur.tagName || '').toLowerCase();
                  var cls = (cur.className && typeof cur.className === 'string') ? cur.className.toLowerCase() : '';
                  if (tag === 'article' || tag === 'li'
                      || cls.indexOf('card') >= 0 || cls.indexOf('item') >= 0
                      || cls.indexOf('video') >= 0 || cls.indexOf('vod') >= 0
                      || cls.indexOf('movie') >= 0 || cls.indexOf('post') >= 0
                      || cls.indexOf('thumb') >= 0 || cls.indexOf('clip') >= 0) {
                    return cur;
                  }
                }
                return el.parentElement || el;
              }
              function hasImgIn(node) {
                if (!node) return false;
                if (node.querySelector && node.querySelector('img, picture, video, [data-src], [data-original], [data-lazy], [style*="background-image"]')) {
                  return true;
                }
                return false;
              }
              function isInNavChrome(el) {
                var cur = el;
                for (var d = 0; d < 6 && cur; d++) {
                  var tag = (cur.tagName || '').toLowerCase();
                  if (tag === 'nav' || tag === 'header' || tag === 'footer' || tag === 'aside') return true;
                  var role = (cur.getAttribute && cur.getAttribute('role')) ? cur.getAttribute('role').toLowerCase() : '';
                  if (role === 'navigation' || role === 'banner' || role === 'contentinfo') return true;
                  var cls = (cur.className && typeof cur.className === 'string') ? cur.className.toLowerCase() : '';
                  if (cls.indexOf('navbar') >= 0 || cls.indexOf('footer') >= 0 || cls.indexOf('breadcrumb') >= 0) return true;
                  cur = cur.parentElement;
                }
                return false;
              }
              var links = [];
              var seen = Object.create(null);
              function pushCandidate(rawHref, el) {
                var u = absUrl(rawHref);
                if (!u || links.length >= 260) return;
                var card = findCard(el);
                var titleAttr = clean(el.getAttribute('title') || el.getAttribute('aria-label') || '');
                var imgAlt = '';
                var img = el.querySelector ? el.querySelector('img[alt]') : null;
                if (!img && card && card.querySelector) img = card.querySelector('img[alt]');
                if (img) imgAlt = clean(img.getAttribute('alt') || '');
                var altOrTitle = imgAlt || titleAttr;
                var text = clean(el.innerText || el.textContent || titleAttr || '');
                if (!text && imgAlt) {
                  text = imgAlt;
                }
                if (!text && card) {
                  var heading = card.querySelector ? card.querySelector('h1,h2,h3,h4,h5,[class*="title"],[class*="name"]') : null;
                  if (heading) text = clean(heading.innerText || heading.textContent || '');
                }
                var desc = '';
                if (card && card.querySelector) {
                  var descEl = card.querySelector('[class*="desc"],[class*="summary"],[class*="intro"],p');
                  if (descEl) desc = clean(descEl.innerText || descEl.textContent || '');
                }
                if (desc.length > 160) desc = desc.substring(0, 160);
                var ctx = clean((card ? (card.innerText || card.textContent) : text) || '');
                if (ctx.length > 240) ctx = ctx.substring(0, 240);
                if (text.length > 160) text = text.substring(0, 160);
                var thumb = hasImgIn(el) || hasImgIn(card);
                var nav = isInNavChrome(el);
                var key = u;
                if (seen[key]) {
                  var prev = seen[key];
                  if (text.length > prev.t.length) prev.t = text;
                  if (ctx.length > prev.c.length) prev.c = ctx;
                  if (altOrTitle.length > prev.a.length) prev.a = altOrTitle;
                  if (desc.length > prev.d.length) prev.d = desc;
                  if (thumb) prev.i = true;
                  if (!nav) prev.n = false;
                  return;
                }
                var item = { u: u, t: text, c: ctx, i: thumb, n: nav, a: altOrTitle, d: desc };
                seen[key] = item;
                links.push(item);
              }
              var anchors = document.querySelectorAll('a[href]');
              for (var a = 0; a < anchors.length; a++) {
                pushCandidate(anchors[a].getAttribute('href'), anchors[a]);
              }
              var dataEls = document.querySelectorAll('[data-href],[data-url],[data-link]');
              for (var b = 0; b < dataEls.length; b++) {
                var de = dataEls[b];
                pushCandidate(de.getAttribute('data-href') || de.getAttribute('data-url') || de.getAttribute('data-link'), de);
              }
              var videos = [];
              var videoSeen = Object.create(null);
              function addVideo(raw) {
                var u = absUrl(raw);
                if (u && !videoSeen[u] && videos.length < 12) {
                  videoSeen[u] = true;
                  videos.push(u);
                }
              }
              var hasPlayer = false;
              var vTags = document.querySelectorAll('video');
              if (vTags.length > 0) hasPlayer = true;
              for (var v = 0; v < vTags.length; v++) {
                if (vTags[v].currentSrc) addVideo(vTags[v].currentSrc);
                if (vTags[v].src) addVideo(vTags[v].src);
                var srcs = vTags[v].querySelectorAll('source');
                for (var s = 0; s < srcs.length; s++) {
                  if (srcs[s].src) addVideo(srcs[s].src);
                }
              }
              var iframes = document.querySelectorAll('iframe');
              for (var f = 0; f < iframes.length; f++) {
                var isrc = (iframes[f].getAttribute('src') || iframes[f].getAttribute('data-src') || '').toLowerCase();
                if (isrc.indexOf('player') >= 0 || isrc.indexOf('embed') >= 0 || isrc.indexOf('video') >= 0
                    || isrc.indexOf('/play') >= 0 || isrc.indexOf('vod') >= 0 || isrc.indexOf('stream') >= 0) {
                  hasPlayer = true;
                  break;
                }
              }
              var metaDescEl = document.querySelector('meta[name="description"], meta[property="og:description"], meta[name="twitter:description"]');
              var metaDesc = metaDescEl ? clean(metaDescEl.getAttribute('content') || '') : '';
              if (metaDesc.length > 160) metaDesc = metaDesc.substring(0, 160);
              var payload = JSON.stringify({
                finalUrl: window.location.href || '',
                title: clean(document.title || ''),
                description: metaDesc,
                links: links,
                directVideos: videos,
                hasPlayer: hasPlayer
              });
              window.MvLinkExtractorBridge.onDomExtracted(payload);
            })();
            """;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private WebView hiddenWebView;
    private volatile long activeSessionId;
    private volatile CountDownLatch activeLatch;
    private volatile boolean sessionRunning;
    private volatile int probeStage;
    private final AtomicReference<Result> bestResultRef = new AtomicReference<>();

    private final Runnable probe1Runnable = () -> runProbeStage(1);
    private final Runnable probe2Runnable = () -> runProbeStage(2);
    private final Runnable finalProbeRunnable = () -> runProbeStage(3);

    public WebViewJsLinkExtractor(Context context) {
        this.appContext = context.getApplicationContext();
    }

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
            throw new IOException("Unsupported URL for WebViewJsLinkExtractor: " + url);
        }
        cancelled.set(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final Map<String, String> safeHeaders = headers == null
                ? Collections.emptyMap()
                : new LinkedHashMap<>(headers);
        bestResultRef.set(null);
        activeLatch = latch;

        mainHandler.post(() -> startSessionOnMain(url.trim(), safeHeaders));

        try {
            boolean completed = latch.await(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!completed) {
                mainHandler.post(this::stopSessionOnMain);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cancel();
            throw new IOException("WebView link extraction interrupted", interrupted);
        } finally {
            activeLatch = null;
        }

        Result result = bestResultRef.get();
        if (result != null) {
            return result;
        }
        if (cancelled.get()) {
            throw new IOException("WebView link extraction cancelled");
        }
        return new Result(url, "", Collections.emptyList(), NAME, true, 200, false, false, Collections.emptyList());
    }

    public void cancel() {
        cancelled.set(true);
        CountDownLatch latch = activeLatch;
        if (latch != null) {
            latch.countDown();
        }
        mainHandler.post(this::stopSessionOnMain);
    }

    public void destroy() {
        cancel();
        mainHandler.post(() -> {
            if (hiddenWebView != null) {
                try {
                    hiddenWebView.stopLoading();
                    hiddenWebView.removeJavascriptInterface(JS_BRIDGE_NAME);
                    hiddenWebView.destroy();
                } catch (Exception ignored) {
                }
                hiddenWebView = null;
            }
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startSessionOnMain(String url, Map<String, String> headers) {
        if (cancelled.get()) {
            releaseLatch();
            return;
        }
        ensureWebViewOnMain();
        clearTimersOnMain();
        activeSessionId++;
        sessionRunning = true;
        probeStage = 0;

        mainHandler.postDelayed(probe1Runnable, FIRST_PROBE_DELAY_MS + 1_200L);
        mainHandler.postDelayed(probe2Runnable, SECOND_PROBE_DELAY_MS + 1_500L);
        mainHandler.postDelayed(finalProbeRunnable, FINAL_PROBE_DELAY_MS + 2_000L);

        try {
            hiddenWebView.onResume();
            if (headers.isEmpty()) {
                hiddenWebView.loadUrl(url);
            } else {
                hiddenWebView.loadUrl(url, headers);
            }
        } catch (Exception e) {
            stopSessionOnMain();
            releaseLatch();
        }
    }

    private void runProbeStage(int stage) {
        if (!sessionRunning || hiddenWebView == null || cancelled.get()) {
            return;
        }
        probeStage = stage;
        try {
            if (stage == 1) {
                hiddenWebView.evaluateJavascript("try{window.scrollTo(0, 600);}catch(e){}", null);
            } else if (stage == 2) {
                hiddenWebView.evaluateJavascript("try{window.scrollTo(0, 1400);}catch(e){}", null);
            }
            hiddenWebView.evaluateJavascript(DOM_LINK_EXTRACT_JS, null);
        } catch (Exception ignored) {
            if (stage >= 3) {
                finishSessionOnMain();
            }
        }
    }

    private void stopSessionOnMain() {
        sessionRunning = false;
        activeSessionId++;
        clearTimersOnMain();
        if (hiddenWebView != null) {
            try {
                hiddenWebView.stopLoading();
                hiddenWebView.loadUrl("about:blank");
                hiddenWebView.onPause();
            } catch (Exception ignored) {
            }
        }
    }

    private void finishSessionOnMain() {
        stopSessionOnMain();
        VideoSniffer.flushCookiesSafely();
        releaseLatch();
    }

    private void releaseLatch() {
        CountDownLatch latch = activeLatch;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void clearTimersOnMain() {
        mainHandler.removeCallbacks(probe1Runnable);
        mainHandler.removeCallbacks(probe2Runnable);
        mainHandler.removeCallbacks(finalProbeRunnable);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureWebViewOnMain() {
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            return;
        }
        hiddenWebView = new WebView(appContext);
        int wSpec = View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY);
        hiddenWebView.measure(wSpec, hSpec);
        hiddenWebView.layout(0, 0, 390, 844);

        WebSettings settings = hiddenWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setLoadsImagesAutomatically(false);
        settings.setBlockNetworkImage(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setUserAgentString(VideoSniffer.cleanMobileUserAgent(settings.getUserAgentString()));

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(hiddenWebView, true);

        hiddenWebView.addJavascriptInterface(new DomBridge(), JS_BRIDGE_NAME);
        hiddenWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (!sessionRunning || url == null || "about:blank".equalsIgnoreCase(url)) {
                    return;
                }
                clearTimersOnMain();
                mainHandler.postDelayed(probe1Runnable, FIRST_PROBE_DELAY_MS);
                mainHandler.postDelayed(probe2Runnable, SECOND_PROBE_DELAY_MS);
                mainHandler.postDelayed(finalProbeRunnable, FINAL_PROBE_DELAY_MS);
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (!sessionRunning || request == null || request.getUrl() == null || request.isForMainFrame()) {
                    return super.shouldInterceptRequest(view, request);
                }
                if (shouldBlockAsset(request.getUrl())) {
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
    }

    private static boolean shouldBlockAsset(Uri uri) {
        String host = uri.getHost();
        if (host != null) {
            String lowerHost = host.toLowerCase(Locale.ROOT);
            for (String blocked : BLOCKED_AD_HOSTS) {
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

    private final class DomBridge {
        @JavascriptInterface
        public void onDomExtracted(String payloadJson) {
            final long sid = activeSessionId;
            if (!sessionRunning || payloadJson == null || payloadJson.isBlank()) {
                return;
            }
            Result parsed = parseDomPayload(payloadJson);
            if (parsed == null) {
                return;
            }
            Result prev = bestResultRef.get();
            if (prev == null
                    || parsed.links.size() > prev.links.size()
                    || (!prev.hasDirectVideoSignal && parsed.hasDirectVideoSignal)) {
                bestResultRef.set(parsed);
            }
            boolean enough = parsed.links.size() >= SUFFICIENT_LINKS
                    || !parsed.directVideoUrls.isEmpty()
                    || (parsed.hasDirectVideoSignal && parsed.links.size() >= 1);
            if (enough || probeStage >= 3) {
                mainHandler.post(() -> {
                    if (sid == activeSessionId && sessionRunning) {
                        finishSessionOnMain();
                    }
                });
            }
        }
    }

    /**
     * Pure-Java parser for DOM JSON emitted by {@link #DOM_LINK_EXTRACT_JS} (also unit-testable).
     */
    static Result parseDomPayload(String payloadJson) {
        try {
            JSONObject root = new JSONObject(payloadJson);
            String finalUrl = root.optString("finalUrl", "").trim();
            String pageTitle = root.optString("title", "").trim();
            String pageDescription = root.optString("description", "").trim();
            String pageHost = HttpHtmlLinkExtractor.hostOf(finalUrl);

            Map<String, ExtractedLink> merged = new LinkedHashMap<>();
            JSONArray rawLinks = root.optJSONArray("links");
            if (rawLinks != null) {
                for (int i = 0; i < rawLinks.length() && merged.size() < MAX_LINKS; i++) {
                    JSONObject item = rawLinks.optJSONObject(i);
                    if (item == null) continue;
                    String url = item.optString("u", "").trim();
                    if (url.isEmpty() || HttpHtmlLinkExtractor.isSelfPageUrl(finalUrl, url)) {
                        continue;
                    }
                    if (!HttpHtmlLinkExtractor.isSameSiteHost(pageHost, HttpHtmlLinkExtractor.hostOf(url))
                            || HttpHtmlLinkExtractor.shouldSkipCandidateUrl(url)) {
                        continue;
                    }
                    String text = item.optString("t", "").trim();
                    String ctx = item.optString("c", "").trim();
                    String altOrTitle = item.optString("a", "").trim();
                    String cardDesc = item.optString("d", "").trim();
                    boolean hasThumb = item.optBoolean("i", false);
                    boolean inNavChrome = item.optBoolean("n", false);
                    boolean hasDuration = LinkHeuristicScorer.hasDurationHint(text, ctx);
                    if (LinkHeuristicScorer.shouldExcludeLink(url, text, hasThumb, hasDuration, inNavChrome)) {
                        continue;
                    }
                    String summaryHint = LinkHeuristicScorer.resolveListSummary(altOrTitle, cardDesc, ctx, text);
                    LinkHeuristicScorer.Classification classified = LinkHeuristicScorer.classifyAndScore(
                            url, text, ctx, hasDuration, hasThumb, inNavChrome);
                    ExtractedLink candidate = new ExtractedLink(
                            url, text, ctx, hasDuration, hasThumb, classified.kind,
                            inNavChrome, summaryHint, classified.videoFeatureScore);
                    ExtractedLink existing = merged.get(url);
                    if (existing != null) {
                        merged.put(url, existing.mergeWith(candidate));
                    } else {
                        merged.put(url, candidate);
                    }
                }
            }

            Set<String> directVideos = new LinkedHashSet<>();
            JSONArray rawVideos = root.optJSONArray("directVideos");
            if (rawVideos != null) {
                for (int i = 0; i < rawVideos.length(); i++) {
                    String v = rawVideos.optString(i, "").trim();
                    if (!v.isEmpty() && HttpPageVideoExtractor.looksLikeMediaUrl(v)) {
                        directVideos.add(v);
                    }
                }
            }

            boolean hasPlayer = root.optBoolean("hasPlayer", false) || !directVideos.isEmpty();
            List<ExtractedLink> promoted = LinkPatternClusterer.promoteVideoCandidates(
                    new ArrayList<>(merged.values()));

            boolean antiBot = HttpHtmlLinkExtractor.detectAntiBotPage("", pageTitle, 200);
            return new Result(
                    finalUrl,
                    pageTitle,
                    pageDescription,
                    promoted,
                    NAME,
                    false,
                    200,
                    antiBot,
                    hasPlayer,
                    new ArrayList<>(directVideos));
        } catch (Exception ignored) {
            return null;
        }
    }
}
