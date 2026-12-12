package com.local.multivideo.discovery;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Central registry that dispatches webpage link extraction to registered {@link PageLinkExtractor}
 * strategies in priority order.
 *
 * <p>V1 registers {@link HttpHtmlLinkExtractor} only. Future link-recognition strategies can be
 * registered here without touching the discovery engine:
 * <ul>
 *   <li>TODO: Register domain-specific extractors ahead of the generic HTTP strategy.</li>
 *   <li>TODO: Register an offscreen WebView JS link extractor as fallback when
 *       {@link PageLinkExtractor.Result#jsRenderedLikely} is true.</li>
 * </ul>
 */
public final class LinkExtractorRegistry {
    private final List<PageLinkExtractor> extractors = new ArrayList<>();

    public LinkExtractorRegistry() {
        register(new HttpHtmlLinkExtractor());
    }

    public void register(PageLinkExtractor extractor) {
        if (extractor != null) {
            extractors.add(extractor);
        }
    }

    public List<PageLinkExtractor> getExtractors() {
        return Collections.unmodifiableList(extractors);
    }

    public PageLinkExtractor.Result extract(String url, Map<String, String> headers) throws IOException {
        IOException lastError = null;
        for (PageLinkExtractor extractor : extractors) {
            if (!extractor.supports(url)) {
                continue;
            }
            try {
                PageLinkExtractor.Result result = extractor.extract(url, headers);
                // TODO: If result.jsRenderedLikely is true and a WebViewJsLinkExtractor is registered,
                //       delegate to the JS-capable fallback strategy before returning.
                return result;
            } catch (IOException error) {
                lastError = error;
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new IOException("No registered PageLinkExtractor supports URL: " + url);
    }
}
