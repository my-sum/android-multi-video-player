package com.local.multivideo.sniffer;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HttpPageVideoExtractorTest {
    @Test
    public void extractsEscapedJsonAndRelativeMediaUrls() {
        String html = """
                <html><head><title>Test Clip</title></head>
                <body>
                  <script>
                    window.__DATA__ = {
                      "playUrl": "https:\\/\\/cdn2.example.com\\/vod\\/123\\/index.m3u8?token=fresh\\u0026exp=999",
                      "poster": "https:\\/\\/cdn2.example.com\\/img\\/cover.jpg"
                    };
                  </script>
                  <video><source src="/media/backup.mp4?sig=abc" type="video/mp4"></video>
                </body></html>
                """;
        List<String> urls = HttpPageVideoExtractor.extractMediaUrlsFromHtml(html, "https://video.example.com/watch/123");
        assertTrue(urls.contains("https://cdn2.example.com/vod/123/index.m3u8?token=fresh&exp=999"));
        assertTrue(urls.contains("https://video.example.com/media/backup.mp4?sig=abc"));
        assertEquals(2, urls.size());
    }

    @Test
    public void extractsUrlEncodedAndProtocolRelativeStreamsWhileSkippingAds() {
        String html = """
                <div data-cfg="url=https%3A%2F%2Fedge.site.org%2Fhls%2Fmain.m3u8%3Fexp%3D12345"></div>
                <script>
                  var ad = "https://ads.doubleclick.net/preroll/promo.mp4";
                  var stream = "//cdn.site.org/videos/clip.mp4";
                </script>
                """;
        List<String> urls = HttpPageVideoExtractor.extractMediaUrlsFromHtml(html, "https://www.site.org/v/9");
        assertTrue(urls.contains("https://edge.site.org/hls/main.m3u8?exp=12345"));
        assertTrue(urls.contains("https://cdn.site.org/videos/clip.mp4"));
        assertEquals(2, urls.size());
    }

    @Test
    public void prioritizesPlayerEmbedIframesOverAds() {
        String html = """
                <iframe src="https://ads.doubleclick.net/frame.html"></iframe>
                <iframe src="/embed/player.html?id=42"></iframe>
                <iframe src="https://comments.example.com/widget"></iframe>
                """;
        List<String> iframes = HttpPageVideoExtractor.extractPlayerIframeUrls(html, "https://site.example.com/watch/42");
        assertEquals(List.of("https://site.example.com/embed/player.html?id=42"), iframes);
    }

    @Test
    public void extractsSingleQuotedAndBase64EncodedPlayerUrls() {
        // Base64 of "https://cdn.demo.net/hls/ep1/index.m3u8"
        String b64 = java.util.Base64.getEncoder().encodeToString(
                "https://cdn.demo.net/hls/ep1/index.m3u8".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String html = "<script>var player_aaaa = { url: '" + b64 + "', backup: 'https://cdn.demo.net/v/alt.mp4' };</script>";
        List<String> urls = HttpPageVideoExtractor.extractMediaUrlsFromHtml(html, "https://site.demo.net/play/1");

        assertTrue(urls.contains("https://cdn.demo.net/hls/ep1/index.m3u8"));
        assertTrue(urls.contains("https://cdn.demo.net/v/alt.mp4"));
        assertTrue(HttpPageVideoExtractor.hasVideoPlayerSignal(html, "https://site.demo.net/play/1"));
    }

    @Test
    public void extractsMetaAndOgPageDescriptionInBothAttributeOrders() {
        String html1 = "<html><head><meta name=\"description\" content=\"冰岛环岛自驾纪录片 &amp; 航拍\"></head></html>";
        assertEquals("冰岛环岛自驾纪录片 & 航拍", HttpPageVideoExtractor.extractPageDescription(html1));

        String html2 = "<html><head><meta content='OpenGraph 视频详情页简介' property='og:description'></head></html>";
        assertEquals("OpenGraph 视频详情页简介", HttpPageVideoExtractor.extractPageDescription(html2));
    }
}
