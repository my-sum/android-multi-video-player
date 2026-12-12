package com.local.multivideo.discovery;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pluggable strategy interface for extracting navigable child links from a webpage.
 *
 * <p>V1 ships with {@link HttpHtmlLinkExtractor} for standard HTTP/HTML pages.
 * Future extensions can plug into {@link LinkExtractorRegistry} without modifying callers:
 * <ul>
 *   <li>TODO: WebViewJsLinkExtractor — render JS-driven SPA / infinite-scroll pages offscreen.</li>
 *   <li>TODO: SiteRuleLinkExtractor — domain-specific selectors or JSON API extractors.</li>
 * </ul>
 */
public interface PageLinkExtractor {
    final class Result {
        public final String finalUrl;
        public final String pageTitle;
        public final List<ExtractedLink> links;
        public final String extractorName;
        public final boolean jsRenderedLikely;

        public Result(String finalUrl, String pageTitle, List<ExtractedLink> links,
                      String extractorName, boolean jsRenderedLikely) {
            this.finalUrl = finalUrl == null ? "" : finalUrl.trim();
            this.pageTitle = pageTitle == null ? "" : pageTitle.trim();
            this.links = links == null ? Collections.emptyList() : Collections.unmodifiableList(links);
            this.extractorName = extractorName == null ? "" : extractorName;
            this.jsRenderedLikely = jsRenderedLikely;
        }
    }

    String name();

    boolean supports(String url);

    Result extract(String url, Map<String, String> headers) throws IOException;
}
