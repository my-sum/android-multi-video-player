package com.local.multivideo.discovery;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pluggable strategy interface for extracting navigable child links (and direct video signals)
 * from a webpage.
 *
 * <p>Registered in {@link LinkExtractorRegistry}:
 * <ul>
 *   <li>{@link HttpHtmlLinkExtractor} — fast HTTP/HTML extractor with JSON/script/cluster analysis.</li>
 *   <li>{@link WebViewJsLinkExtractor} — offscreen WebView fallback for SPA / JS-rendered / protected pages.</li>
 * </ul>
 */
public interface PageLinkExtractor {
    final class Result {
        public final String finalUrl;
        public final String pageTitle;
        public final String pageDescription;
        public final List<ExtractedLink> links;
        public final String extractorName;
        public final boolean jsRenderedLikely;
        public final int httpStatus;
        public final boolean antiBotDetected;
        public final boolean hasDirectVideoSignal;
        public final List<String> directVideoUrls;

        public Result(String finalUrl, String pageTitle, List<ExtractedLink> links,
                      String extractorName, boolean jsRenderedLikely) {
            this(finalUrl, pageTitle, "", links, extractorName, jsRenderedLikely,
                    200, false, false, Collections.emptyList());
        }

        public Result(String finalUrl, String pageTitle, List<ExtractedLink> links,
                      String extractorName, boolean jsRenderedLikely,
                      int httpStatus, boolean antiBotDetected,
                      boolean hasDirectVideoSignal, List<String> directVideoUrls) {
            this(finalUrl, pageTitle, "", links, extractorName, jsRenderedLikely,
                    httpStatus, antiBotDetected, hasDirectVideoSignal, directVideoUrls);
        }

        public Result(String finalUrl, String pageTitle, String pageDescription,
                      List<ExtractedLink> links, String extractorName, boolean jsRenderedLikely,
                      int httpStatus, boolean antiBotDetected,
                      boolean hasDirectVideoSignal, List<String> directVideoUrls) {
            this.finalUrl = finalUrl == null ? "" : finalUrl.trim();
            this.pageTitle = pageTitle == null ? "" : pageTitle.trim();
            this.pageDescription = pageDescription == null ? "" : pageDescription.trim();
            this.links = links == null ? Collections.emptyList() : Collections.unmodifiableList(links);
            this.extractorName = extractorName == null ? "" : extractorName;
            this.jsRenderedLikely = jsRenderedLikely;
            this.httpStatus = httpStatus;
            this.antiBotDetected = antiBotDetected;
            this.hasDirectVideoSignal = hasDirectVideoSignal
                    || (directVideoUrls != null && !directVideoUrls.isEmpty());
            this.directVideoUrls = directVideoUrls == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(directVideoUrls);
        }
    }

    String name();

    boolean supports(String url);

    Result extract(String url, Map<String, String> headers) throws IOException;
}
