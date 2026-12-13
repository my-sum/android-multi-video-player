package com.local.multivideo.discovery;

import android.content.Context;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adaptive registry that dispatches webpage link extraction in Crawlee-style HTTP-first order with
 * automatic fallback to {@link WebViewJsLinkExtractor} and per-host strategy memory.
 *
 * <p>Strategy:
 * <ol>
 *   <li>If a host recently required JS rendering (SPA / anti-bot / empty HTTP), route directly to
 *       {@link WebViewJsLinkExtractor} for the next 30 minutes to avoid wasting round-trips.</li>
 *   <li>Otherwise try {@link HttpHtmlLinkExtractor} first (fast, low memory).</li>
 *   <li>If HTTP fails with a network/HTTP error, hits an anti-bot challenge, detects an SPA shell,
 *       or yields sparse links (&lt; 4) with no direct video signal, automatically fall back to
 *       {@link WebViewJsLinkExtractor} and remember the host if WebView produces richer output.</li>
 * </ol>
 */
public final class LinkExtractorRegistry {
    private static final long HOST_JS_MEMORY_TTL_MS = 30L * 60L * 1000L;
    private static final int SPARSE_LINK_THRESHOLD = 4;

    private static final ConcurrentHashMap<String, Long> JS_REQUIRED_HOSTS = new ConcurrentHashMap<>();

    private final List<PageLinkExtractor> extractors = new ArrayList<>();
    private final WebViewJsLinkExtractor webViewFallback;

    public LinkExtractorRegistry() {
        this((Context) null);
    }

    public LinkExtractorRegistry(Context context) {
        register(new HttpHtmlLinkExtractor());
        this.webViewFallback = context == null ? null : new WebViewJsLinkExtractor(context);
    }

    LinkExtractorRegistry(PageLinkExtractor primary, WebViewJsLinkExtractor fallback) {
        if (primary != null) {
            register(primary);
        }
        this.webViewFallback = fallback;
    }

    public void register(PageLinkExtractor extractor) {
        if (extractor != null) {
            extractors.add(extractor);
        }
    }

    public List<PageLinkExtractor> getExtractors() {
        return Collections.unmodifiableList(extractors);
    }

    public void cancel() {
        if (webViewFallback != null) {
            webViewFallback.cancel();
        }
    }

    public void destroy() {
        if (webViewFallback != null) {
            webViewFallback.destroy();
        }
    }

    public PageLinkExtractor.Result extract(String url, Map<String, String> headers) throws IOException {
        String host = HttpHtmlLinkExtractor.hostOf(url);
        boolean preferJs = webViewFallback != null && isJsRememberedHost(host);

        if (preferJs && webViewFallback.supports(url)) {
            try {
                PageLinkExtractor.Result jsResult = webViewFallback.extract(url, headers);
                if (jsResult != null && (!jsResult.links.isEmpty() || jsResult.hasDirectVideoSignal)) {
                    return jsResult;
                }
            } catch (IOException ignored) {
                // Fall through to HTTP extractors if WebView fails unexpectedly.
            }
        }

        IOException lastError = null;
        PageLinkExtractor.Result bestHttp = null;

        for (PageLinkExtractor extractor : extractors) {
            if (!extractor.supports(url)) {
                continue;
            }
            try {
                PageLinkExtractor.Result result = extractor.extract(url, headers);
                if (result != null) {
                    bestHttp = result;
                    if (!shouldFallbackToWebView(result)) {
                        return result;
                    }
                    break;
                }
            } catch (IOException error) {
                lastError = error;
            }
        }

        if (webViewFallback != null && webViewFallback.supports(url) && !preferJs) {
            try {
                PageLinkExtractor.Result jsResult = webViewFallback.extract(url, headers);
                if (isRicher(jsResult, bestHttp)) {
                    rememberJsHost(host);
                    return jsResult;
                }
                if (bestHttp == null && jsResult != null) {
                    return jsResult;
                }
            } catch (IOException jsError) {
                if (lastError == null) {
                    lastError = jsError;
                }
            }
        }

        if (bestHttp != null) {
            return bestHttp;
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new IOException("No registered PageLinkExtractor supports URL: " + url);
    }

    static boolean shouldFallbackToWebView(PageLinkExtractor.Result result) {
        if (result == null) {
            return true;
        }
        if (result.antiBotDetected || result.jsRenderedLikely) {
            return true;
        }
        if (result.hasDirectVideoSignal) {
            return false;
        }
        return result.links.size() < SPARSE_LINK_THRESHOLD;
    }

    private static boolean isRicher(PageLinkExtractor.Result candidate, PageLinkExtractor.Result baseline) {
        if (candidate == null) {
            return false;
        }
        if (baseline == null) {
            return !candidate.links.isEmpty() || candidate.hasDirectVideoSignal;
        }
        if (!baseline.hasDirectVideoSignal && candidate.hasDirectVideoSignal) {
            return true;
        }
        if (baseline.antiBotDetected && !candidate.antiBotDetected && !candidate.links.isEmpty()) {
            return true;
        }
        return candidate.links.size() > baseline.links.size();
    }

    private static boolean isJsRememberedHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        Long markedAt = JS_REQUIRED_HOSTS.get(host);
        if (markedAt == null) {
            return false;
        }
        if (System.currentTimeMillis() - markedAt > HOST_JS_MEMORY_TTL_MS) {
            JS_REQUIRED_HOSTS.remove(host);
            return false;
        }
        return true;
    }

    private static void rememberJsHost(String host) {
        if (host != null && !host.isBlank()) {
            JS_REQUIRED_HOSTS.put(host, System.currentTimeMillis());
        }
    }

    static void clearHostMemoryForTests() {
        JS_REQUIRED_HOSTS.clear();
    }
}
