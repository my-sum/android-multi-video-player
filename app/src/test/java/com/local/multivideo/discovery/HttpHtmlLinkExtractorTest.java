package com.local.multivideo.discovery;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HttpHtmlLinkExtractorTest {
    @Test
    public void extractsSiblingThumbnailCardsAndPromotesCustomUrls() {
        String html = """
                <html><head><title>演示站</title></head><body>
                  <div class="card"><img data-src="/t/1.jpg"><a href="/p/1001.html">4K 自然风光精选一</a></div>
                  <div class="card"><img data-src="/t/2.jpg"><a href="/p/1002.html">4K 自然风光精选二</a></div>
                  <div class="card"><img data-src="/t/3.jpg"><a href="/p/1003.html">4K 自然风光精选三</a></div>
                  <div class="card"><img data-src="/t/4.jpg"><a href="/p/1004.html">4K 自然风光精选四</a></div>
                </body></html>
                """;
        HttpHtmlLinkExtractor extractor = new HttpHtmlLinkExtractor();
        PageLinkExtractor.Result result = extractor.parseHtml("https://demo.example.com/", html);

        assertFalse(result.antiBotDetected);
        assertFalse(result.jsRenderedLikely);
        assertEquals(4, result.links.size());
        for (ExtractedLink link : result.links) {
            assertTrue(link.hasThumbnailHint);
            assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, link.kind);
        }
    }

    @Test
    public void detectsDirectVideoStreamsAndPlayerSignalsInSeedOrDetailPage() {
        String html = """
                <html><head><title>单页播放</title></head><body>
                  <script>
                    var cfg = { url: 'https://cdn.example.com/hls/live/index.m3u8?token=abc' };
                  </script>
                  <video poster="/cover.jpg"></video>
                </body></html>
                """;
        HttpHtmlLinkExtractor extractor = new HttpHtmlLinkExtractor();
        PageLinkExtractor.Result result = extractor.parseHtml("https://demo.example.com/single", html);

        assertTrue(result.hasDirectVideoSignal);
        assertEquals(List.of("https://cdn.example.com/hls/live/index.m3u8?token=abc"), result.directVideoUrls);
        assertFalse(LinkExtractorRegistry.shouldFallbackToWebView(result));
    }

    @Test
    public void flagsSpaShellAndAntiBotChallengeForWebViewFallback() {
        HttpHtmlLinkExtractor extractor = new HttpHtmlLinkExtractor();

        String spaHtml = "<html><head><title>SPA</title></head><body><div id=\"app\"></div><script src=\"/bundle.js\"></script></body></html>";
        PageLinkExtractor.Result spaResult = extractor.parseHtml("https://spa.example.com/", spaHtml);
        assertTrue(spaResult.jsRenderedLikely);
        assertTrue(LinkExtractorRegistry.shouldFallbackToWebView(spaResult));

        String cfHtml = "<html><head><title>Just a moment...</title></head><body><div id=\"cf-browser-verification\">Checking your browser</div></body></html>";
        PageLinkExtractor.Result cfResult = extractor.parseHtml("https://cf.example.com/", cfHtml, 503);
        assertTrue(cfResult.antiBotDetected);
        assertTrue(LinkExtractorRegistry.shouldFallbackToWebView(cfResult));
    }

    @Test
    public void extractsDataHrefAndOnclickLinks() {
        String html = """
                <html><body>
                  <div class="item" data-href="/video/901"><img src="/1.jpg"><span>演示视频A 05:20</span></div>
                  <div class="item" onclick="location.href='/video/902'"><img src="/2.jpg"><span>演示视频B 08:10</span></div>
                </body></html>
                """;
        HttpHtmlLinkExtractor extractor = new HttpHtmlLinkExtractor();
        PageLinkExtractor.Result result = extractor.parseHtml("https://site.example.com/", html);

        assertEquals(2, result.links.size());
        assertEquals("https://site.example.com/video/901", result.links.get(0).url);
        assertEquals("https://site.example.com/video/902", result.links.get(1).url);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, result.links.get(0).kind);
    }

    @Test
    public void extractsMetaDescriptionAndFiltersNavChromeWhileKeepingPureImageCards() {
        String html = """
                <html>
                  <head>
                    <title>精选视频站</title>
                    <meta name="description" content="高清纪录片与旅行风光视频合集展示页">
                  </head>
                  <body>
                    <header><nav>
                      <a href="/home">首页</a>
                      <a href="/login">登录</a>
                      <a href="/category/nature">自然分类</a>
                    </nav></header>
                    <main>
                      <div class="card">
                        <a href="/video/501" title="阿尔卑斯雪山延时摄影全记录"><img src="/cover/501.jpg" alt="阿尔卑斯雪山延时摄影封面说明"></a>
                        <span>12:34</span>
                      </div>
                    </main>
                  </body>
                </html>
                """;
        HttpHtmlLinkExtractor extractor = new HttpHtmlLinkExtractor();
        PageLinkExtractor.Result result = extractor.parseHtml("https://demo.example.com/", html);

        assertEquals("高清纪录片与旅行风光视频合集展示页", result.pageDescription);
        assertFalse(result.links.stream().anyMatch(l -> l.url.endsWith("/login")));
        assertFalse(result.links.stream().anyMatch(l -> l.url.endsWith("/home")));
        assertTrue(result.links.stream().anyMatch(l -> l.url.endsWith("/category/nature")
                && l.kind == ExtractedLink.LinkKind.CATEGORY));
        ExtractedLink videoCard = result.links.stream()
                .filter(l -> l.url.endsWith("/video/501"))
                .findFirst()
                .orElseThrow();
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, videoCard.kind);
        assertTrue(videoCard.hasThumbnailHint);
        assertTrue(videoCard.hasDurationHint);
        assertEquals("阿尔卑斯雪山延时摄影封面说明", videoCard.summaryHint);
        assertTrue(videoCard.videoFeatureScore >= 70);
    }
}
