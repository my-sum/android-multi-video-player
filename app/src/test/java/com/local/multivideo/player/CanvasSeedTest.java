package com.local.multivideo.player;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;

public class CanvasSeedTest {
    private static final String PAGE = "https://example.org/watch?id=2";
    private static final String URI = "https://video.example.org/一.mp4?sig=a%2Bb&expires=99";

    private static CanvasSeed.Window window(int z, CanvasSeed.Playback playback) {
        var media = new CanvasSeed.Media(URI, "第一幕 🎞", "video/mp4", PAGE, null,
                Map.of("cOoKiE", "secret", "authorization", "Bearer secret", "X-Api-Key", "secret",
                        "uSeR-AGENT", "Media/1.0", "referer", PAGE, "Origin", "https://example.org"));
        var transform = new VideoTransform(VideoTransform.ScaleMode.ZOOM, 270, true);
        return new CanvasSeed.Window(media, .18f, .42f, .64f, .33f, .5625f, z, transform, playback);
    }

    @Test public void base85RoundTripsAllByteLengthsAndRejectsMalformedInput() {
        assertEquals(85, CanvasSeed.BASE85_ALPHABET.length());
        assertEquals(85, CanvasSeed.BASE85_ALPHABET.chars().distinct().count());
        for (char forbidden : " \t\r\n\"'`\\<>*_~".toCharArray()) {
            assertEquals(-1, CanvasSeed.BASE85_ALPHABET.indexOf(forbidden));
        }

        Random rng = new Random(42);
        for (int len = 0; len <= 37; len++) {
            byte[] src = new byte[len];
            rng.nextBytes(src);
            String encoded = CanvasSeed.encodeBase85(src);
            assertArrayEquals("len=" + len, src, CanvasSeed.decodeBase85(encoded));
        }
        for (int len : new int[]{1, 2, 3, 4, 5, 7, 8}) {
            byte[] zeros = new byte[len];
            byte[] ones = new byte[len];
            java.util.Arrays.fill(ones, (byte) 0xFF);
            assertArrayEquals(zeros, CanvasSeed.decodeBase85(CanvasSeed.encodeBase85(zeros)));
            assertArrayEquals(ones, CanvasSeed.decodeBase85(CanvasSeed.encodeBase85(ones)));
        }
        assertThrows(IllegalArgumentException.class, () -> CanvasSeed.decodeBase85("A"));
        assertThrows(IllegalArgumentException.class, () -> CanvasSeed.decodeBase85("00000A"));
        assertThrows(IllegalArgumentException.class, () -> CanvasSeed.decodeBase85("}}}}}"));
        assertThrows(IllegalArgumentException.class, () -> CanvasSeed.decodeBase85("}}"));
        assertThrows(IllegalArgumentException.class, () -> CanvasSeed.decodeBase85("AB*CD"));
    }

    @Test public void layoutOnlyKeepsWindowOrderAndLayersAndDropsSecretsAndRedundantReferer() throws Exception {
        var original = new CanvasSeed(List.of(window(7, null), window(0, null)));
        String text = original.encode();
        assertTrue(text.startsWith(CanvasSeed.PREFIX));
        assertFalse(text.contains("secret"));
        CanvasSeed pasted = CanvasSeed.decode("  " + text.substring(0, 20) + "\r\n" + text.substring(20) + "\n");
        assertEquals(original, pasted);
        assertFalse(pasted.hasPlayback());
        assertFalse(pasted.hasGroup());
        assertFalse(pasted.hasPageOnly());
        // Referer==pageUrl is omitted (auto-restored by VideoSniffer.resolveLiveHeaders); custom UA and Origin remain.
        assertEquals(Map.of("User-Agent", "Media/1.0", "Origin", "https://example.org"),
                pasted.windows().get(0).source().headers());
    }

    @Test public void defaultMobileUaIsOmittedWhileDesktopUaAndCustomRefererSurvive() throws Exception {
        var mobileMedia = new CanvasSeed.Media(URI, "视频A", "application/x-mpegURL", PAGE, null,
                Map.of("User-Agent", CanvasSeed.DEFAULT_MOBILE_UA,
                        "Referer", "https://example.org/",
                        "Origin", "https://example.org"));
        var desktopMedia = new CanvasSeed.Media(URI, "视频B", "application/dash+xml", PAGE, null,
                Map.of("User-Agent", CanvasSeed.DESKTOP_UA,
                        "Referer", PAGE,
                        "Origin", "https://example.org"));
        var seed = new CanvasSeed(List.of(
                new CanvasSeed.Window(mobileMedia, 0f, 0f, .5f, 0f, 16f / 9f, 0, VideoTransform.DEFAULT, null),
                new CanvasSeed.Window(desktopMedia, .5f, 0f, .5f, 0f, 1.375f, 1, VideoTransform.DEFAULT, null)
        ));
        CanvasSeed decoded = CanvasSeed.decode(seed.encode());
        assertEquals(seed, decoded);
        assertFalse(decoded.windows().get(0).source().headers().containsKey("User-Agent"));
        assertEquals("https://example.org/", decoded.windows().get(0).source().headers().get("Referer"));
        assertEquals(CanvasSeed.DESKTOP_UA, decoded.windows().get(1).source().headers().get("User-Agent"));
        assertEquals(16f / 9f, decoded.windows().get(0).aspectRatio(), 1e-4f);
        assertEquals(1.375f, decoded.windows().get(1).aspectRatio(), 1e-3f);
    }

    @Test public void pageOnlyLiteModeRoundTripsWithMatchHintAndMixedDirectWindow() throws Exception {
        var liteMedia = new CanvasSeed.Media(null, null, "application/x-mpegURL",
                "https://site.example.com/watch/ep01", "ep01_1080p.m3u8", Map.of());
        var directMedia = new CanvasSeed.Media(URI, "直链视频", "video/mp4", null, null, Map.of());
        var original = new CanvasSeed(List.of(
                new CanvasSeed.Window(liteMedia, 0f, 0f, .5f, .5f, 16f / 9f, 0, VideoTransform.DEFAULT, null),
                new CanvasSeed.Window(directMedia, .5f, 0f, .5f, .5f, 9f / 16f, 1, VideoTransform.DEFAULT, null)
        ));
        String encoded = original.encode();
        CanvasSeed decoded = CanvasSeed.decode(encoded);
        assertEquals(original, decoded);
        assertTrue(decoded.hasPageOnly());
        assertTrue(decoded.windows().get(0).source().isPageOnly());
        assertNull(decoded.windows().get(0).source().uri());
        assertEquals("https://site.example.com/watch/ep01", decoded.windows().get(0).source().pageUrl());
        assertEquals("ep01_1080p.m3u8", decoded.windows().get(0).source().matchHint());
        assertEquals("ep01", decoded.windows().get(0).source().title());
        assertEquals("site.example.com", decoded.windows().get(0).source().displayHost());
        assertFalse(decoded.windows().get(1).source().isPageOnly());
        assertEquals(URI, decoded.windows().get(1).source().uri());
    }

    @Test public void uniformGrid3x2PreservesExactFractionsWithMinimalBytes() throws Exception {
        List<CanvasSeed.Window> windows = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String page = "https://m.bilibili.com/video/BV1xx411c7m" + i;
            windows.add(new CanvasSeed.Window(
                    new CanvasSeed.Media(null, null, null, page, null, Map.of()),
                    (i % 3) / 3f, (i / 3) / 2f, 1f / 3f, 0.5f, 16f / 9f, i, VideoTransform.DEFAULT, null));
        }
        CanvasSeed seed = new CanvasSeed(windows);
        String encoded = seed.encode();
        CanvasSeed decoded = CanvasSeed.decode(encoded);
        assertEquals(seed, decoded);
        // 6 bilibili videos in a 3x2 grid should be super short (< 90 chars)
        assertTrue("6-video bilibili lite seed too long: " + encoded.length() + " (" + encoded + ")",
                encoded.length() < 90);
    }

    @Test public void playbackAndOffsetsSurviveRoundTripWithLeaderInSecondWindow() throws Exception {
        var first = new CanvasSeed.Playback(500, false, 37, 1.5f, new PlaybackRange(300, 1300), -500L, false);
        var leader = new CanvasSeed.Playback(1000, true, 80, 1.5f, new PlaybackRange(800, 1800), 0L, true);
        var original = new CanvasSeed(List.of(window(1, first), window(0, leader)));
        CanvasSeed pasted = CanvasSeed.decode(original.encode());
        assertTrue(pasted.hasPlayback());
        assertTrue(pasted.hasGroup());
        assertEquals(original, pasted);
    }

    @Test public void invalidMediaAndUnsafeUrlsAreRejected() {
        for (String url : List.of("content://local/1", "file:///video.mp4", "javascript:alert(1)",
                "http:///missing-host", "https://", "https://user:pass@example.org/a", "http://site/a\nb")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new CanvasSeed.Media(url, "t", null, null, null, Map.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new CanvasSeed.Media(null, "t", null, url, null, Map.of()));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new CanvasSeed.Media(null, "t", null, null, null, Map.of()));

        var cleaned = new CanvasSeed.Media(URI, "ok", null, "file:///private", null,
                Map.of("Cookie", "bad", "AUTHORIZATION", "bad",
                        "User-Agent", "a\r\nCookie: bad", "Origin", "https://user:pass@site.com",
                        "X-Auth-Token", "bad", "Referer", PAGE));
        assertNull(cleaned.pageUrl());
        assertEquals(Map.of("Referer", PAGE), cleaned.headers());
    }

    @Test public void rejectsCorruptTruncatedWrongPrefixWrongVersionAndOverlargePayloads() throws Exception {
        String seed = new CanvasSeed(List.of(window(0, null))).encode();
        char flipped = seed.charAt(seed.length() - 2) == '0' ? '1' : '0';
        String corrupted = seed.substring(0, seed.length() - 2) + flipped + seed.charAt(seed.length() - 1);
        String wrongVersion = CanvasSeed.PREFIX + CanvasSeed.encodeBase85(new byte[]{1, 0, 0});

        for (String invalid : List.of("", "MVSEED:abc", "MV:abc", "other:" + seed,
                seed.substring(0, seed.length() - 3), seed + "00000", corrupted,
                wrongVersion, "M:*invalid*", "M:" + "a".repeat(120 * 1024))) {
            assertThrows("Expected failure for: " + invalid.substring(0, Math.min(24, invalid.length())),
                    Exception.class, () -> CanvasSeed.decode(invalid));
        }
    }

    @Test public void capacityAndPlaybackConstraintsAreEnforced() throws Exception {
        var windows = new ArrayList<CanvasSeed.Window>();
        assertThrows(IllegalArgumentException.class, () -> new CanvasSeed(windows));
        for (int z = 0; z < CanvasLimit.MAX; z++) windows.add(window(z, null));
        CanvasSeed full = new CanvasSeed(windows);
        assertEquals(full, CanvasSeed.decode(full.encode()));

        var lone = new CanvasSeed.Playback(100, true, 50, 1f, null, 0L, true);
        assertThrows(IllegalArgumentException.class, () -> new CanvasSeed(List.of(window(0, lone))));
        assertThrows(IllegalArgumentException.class, () ->
                new CanvasSeed.Playback(0, false, 100, 1f, new PlaybackRange(1000, 1499), null, false));
        assertThrows(IllegalArgumentException.class, () ->
                new CanvasSeed.Playback(0, true, 101, 1f, null, null, false));
        assertThrows(IllegalArgumentException.class, () ->
                new CanvasSeed.Playback(1000, true, 80, Float.NaN, null, null, false));
    }

    @Test public void ultraCompactCompressionShrinksDirectAndLiteSeeds() throws Exception {
        String[] distinctTokens = {
                "K9mQp2Lx8NvR4tYz7WjB3cDf6GhJ1kMn5PqS0uVw2XyZ8aBc",
                "R7tYv4Nm1KqL9pZx3WbC8fGh2JkM6nPr0QsT5uVx7YzA4dEf",
                "W3xZb8Cq5DfG2hJk9LmN1pQr6StV4wXy7ZaB0cDe3FgH8iJk",
                "M6nPq1Rs4TuV9wXy2ZaC7dEf0GhI5jKl8MnO3pQr6StU1vWx"
        };
        String[] distinctSigns = {
                "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d",
                "1f2e3d4c5b6a79887766554433221100",
                "ab12cd34ef567890fedcba9876543210",
                "0192837465aabbccddeeff1122334455"
        };
        List<CanvasSeed.Window> directWindows = new ArrayList<>();
        List<CanvasSeed.Window> liteLayoutWindows = new ArrayList<>();
        List<CanvasSeed.Window> litePlaybackWindows = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String page = "https://movies.example.com/watch/season2/ep0" + (i + 1);
            String stream = "https://cdn01.movies.example.com/hls/2026/12/ep0" + (i + 1)
                    + "_1080p/index.m3u8?token=" + distinctTokens[i]
                    + "&expires=179999999" + i + "&sign=" + distinctSigns[i];
            Map<String, String> headers = Map.of(
                    "User-Agent", CanvasSeed.DEFAULT_MOBILE_UA,
                    "Referer", page,
                    "Origin", "https://movies.example.com");
            var pb = new CanvasSeed.Playback(120_000L * (i + 1), i == 0, 100, 1f, null, null, false);
            directWindows.add(new CanvasSeed.Window(
                    new CanvasSeed.Media(stream, "第" + (i + 1) + "集", "application/x-mpegURL", page, null, headers),
                    (i % 2) * 0.5f, (i / 2) * 0.5f, 0.5f, 0.5f, 16f / 9f, i, VideoTransform.DEFAULT, pb));
            liteLayoutWindows.add(new CanvasSeed.Window(
                    new CanvasSeed.Media(null, null, "application/x-mpegURL", page, null, Map.of()),
                    (i % 2) * 0.5f, (i / 2) * 0.5f, 0.5f, 0.5f, 16f / 9f, i, VideoTransform.DEFAULT, null));
            litePlaybackWindows.add(new CanvasSeed.Window(
                    new CanvasSeed.Media(null, null, "application/x-mpegURL", page, null, Map.of()),
                    (i % 2) * 0.5f, (i / 2) * 0.5f, 0.5f, 0.5f, 16f / 9f, i, VideoTransform.DEFAULT, pb));
        }
        String directSeed = new CanvasSeed(directWindows).encode();
        String liteLayoutSeed = new CanvasSeed(liteLayoutWindows).encode();
        String litePlaybackSeed = new CanvasSeed(litePlaybackWindows).encode();
        String singleLiteSeed = new CanvasSeed(List.of(liteLayoutWindows.get(0))).encode();

        assertEquals(new CanvasSeed(directWindows), CanvasSeed.decode(directSeed));
        assertEquals(new CanvasSeed(liteLayoutWindows), CanvasSeed.decode(liteLayoutSeed));
        assertEquals(new CanvasSeed(litePlaybackWindows), CanvasSeed.decode(litePlaybackSeed));
        assertEquals(new CanvasSeed(List.of(liteLayoutWindows.get(0))), CanvasSeed.decode(singleLiteSeed));

        assertTrue("direct4 too long: " + directSeed.length(), directSeed.length() < 600);
        assertTrue("lite4_playback too long: " + litePlaybackSeed.length(), litePlaybackSeed.length() < 110);
        assertTrue("lite4_layout too long: " + liteLayoutSeed.length(), liteLayoutSeed.length() < 90);
        assertTrue("lite1_layout too long: " + singleLiteSeed.length(), singleLiteSeed.length() < 60);
    }

    @Test public void relativeLayoutScalesAndCroppedBoxesKeepTheirIndependentHeight() {
        var fit = CanvasLayout.restore(800, 1200, .25f, .5f, .5f, 0, 2f, false);
        assertEquals(new CanvasLayout.Box(200, 600, 400, 200), fit);
        var cropped = CanvasLayout.restore(800, 1200, .25f, .5f, .5f, .25f, 2f, true);
        assertEquals(new CanvasLayout.Box(200, 600, 400, 300), cropped);
        var rotated = CanvasLayout.restore(1200, 800, .9f, .5f, .5f, 0, .5f, false);
        assertEquals(new CanvasLayout.Box(800, 0, 400, 800), rotated);
    }

    @Test public void portraitStackKeepsDistinctRowsWhenImportedInLandscape() {
        float aspect = 16f / 9;
        var top = CanvasLayout.restore(1920, 1080, 0, .15f, 1f, .3f, aspect, false);
        var bottom = CanvasLayout.restore(1920, 1080, 0, .55f, 1f, .3f, aspect, false);
        assertTrue(top.y() + top.height() <= bottom.y());
        assertEquals(aspect, top.width() / top.height(), .001);
        assertEquals(960, bottom.x() + bottom.width() / 2, .001);
        assertTrue(bottom.y() + bottom.height() <= 1080);
    }
}
