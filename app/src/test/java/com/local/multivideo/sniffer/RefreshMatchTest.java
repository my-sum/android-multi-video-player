package com.local.multivideo.sniffer;

import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;

public class RefreshMatchTest {
    @Test public void onePageCanContainIndependentVideos() {
        List<String> hits = List.of("cdn/blue.mp4", "cdn/red.mp4");
        assertEquals(1, RefreshMatch.unique("cdn/red.mp4", hits));
        assertEquals(0, RefreshMatch.unique("cdn/blue.mp4", hits));
    }

    @Test public void missingOrAmbiguousClipCannotReplaceTheOriginal() {
        assertEquals(-1, RefreshMatch.unique("a", List.of("b")));
        assertEquals(-1, RefreshMatch.unique("a", List.of("a", "b", "a")));
        assertEquals(-1, RefreshMatch.unique("", List.of("")));
    }

    @Test public void cdnEdgeAndPathTokenRotationMatchesStructurally() {
        RefreshMatch.Candidate original = new RefreshMatch.Candidate(
                "https://cdn01.video.example.com/1734012345/a1b2c3d4e5f6a7b8/vod/ep12/index.m3u8?token=old",
                "cdn01.video.example.com/1734012345/a1b2c3d4e5f6a7b8/vod/ep12/index.m3u8",
                "HLS", true, true);
        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate(
                        "https://cdn09.video.example.com/1734099999/fedcba9876543210/vod/ep12/index.m3u8?token=new",
                        "cdn09.video.example.com/1734099999/fedcba9876543210/vod/ep12/index.m3u8",
                        "HLS", true, true),
                new RefreshMatch.Candidate(
                        "https://cdn09.video.example.com/1734099999/fedcba9876543210/vod/ep13/index.m3u8?token=new2",
                        "cdn09.video.example.com/1734099999/fedcba9876543210/vod/ep13/index.m3u8",
                        "HLS", true, true)
        );
        assertEquals(0, RefreshMatch.selectCandidate(original, hits));
    }

    @Test public void singleVideoPageRecoversCompletelyRotatedUrl() {
        RefreshMatch.Candidate original = new RefreshMatch.Candidate(
                "https://old-cdn.net/stream/old_key.m3u8",
                "old-cdn.net/stream/old_key.m3u8",
                "HLS", true, true);
        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate(
                        "https://ads.doubleclick.net/preroll/ad.mp4",
                        "ads.doubleclick.net/preroll/ad.mp4",
                        "MP4", true, true),
                new RefreshMatch.Candidate(
                        "https://fresh-edge.othercdn.org/hls/99887766/master.m3u8?exp=999",
                        "fresh-edge.othercdn.org/hls/99887766/master.m3u8",
                        "HLS", true, true)
        );
        assertEquals(1, RefreshMatch.selectCandidate(original, hits));
    }

    @Test public void uniqueFormatFamilyWinsOverUnrelatedBackgroundMp4() {
        RefreshMatch.Candidate original = new RefreshMatch.Candidate(
                "https://cdn-a.site.com/old/master.m3u8",
                "cdn-a.site.com/old/master.m3u8",
                "HLS", true, true);
        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate(
                        "https://static.site.com/hero-bg.mp4",
                        "static.site.com/hero-bg.mp4",
                        "MP4", true, true),
                new RefreshMatch.Candidate(
                        "https://cdn-b.other.com/new/playlist.m3u8",
                        "cdn-b.other.com/new/playlist.m3u8",
                        "HLS", true, true)
        );
        assertEquals(1, RefreshMatch.selectCandidate(original, hits));
    }

    @Test public void multiVideoPageStillRefusesAmbiguousSameFormatStreams() {
        RefreshMatch.Candidate original = new RefreshMatch.Candidate(
                "https://cdn.site.com/clips/yellow.mp4",
                "cdn.site.com/clips/yellow.mp4",
                "MP4", true, true);
        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate(
                        "https://cdn.site.com/clips/blue.mp4",
                        "cdn.site.com/clips/blue.mp4",
                        "MP4", true, true),
                new RefreshMatch.Candidate(
                        "https://cdn.site.com/clips/red.mp4",
                        "cdn.site.com/clips/red.mp4",
                        "MP4", true, true)
        );
        assertEquals(-1, RefreshMatch.selectCandidate(original, hits));
    }

    @Test public void prefersLiveWebViewOverStaticHtmlAndRespectsExcludedAndUnchanged() {
        RefreshMatch.Candidate original = new RefreshMatch.Candidate(
                "https://cdn.site.com/v/1.m3u8?token=old",
                "cdn.site.com/v/1.m3u8",
                "HLS", true, true);
        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate(
                        "https://cdn.site.com/v/1.m3u8?token=old",
                        "cdn.site.com/v/1.m3u8",
                        "HLS", false, false),
                new RefreshMatch.Candidate(
                        "https://cdn.site.com/v/1.m3u8?token=static",
                        "cdn.site.com/v/1.m3u8",
                        "HLS", false, true),
                new RefreshMatch.Candidate(
                        "https://cdn.site.com/v/1.m3u8?token=live",
                        "cdn.site.com/v/1.m3u8",
                        "HLS", true, true)
        );
        assertEquals(2, RefreshMatch.selectCandidate(original, hits));
        assertEquals(1, RefreshMatch.selectCandidate(original, hits, Set.of("https://cdn.site.com/v/1.m3u8?token=live")));
    }

    @Test public void extractMatchHintAndSeedResolveDisambiguateMultiVideoPages() {
        assertEquals("ep02_1080p.mp4",
                RefreshMatch.extractMatchHint("https://cdn.site.com/a1b2c3d4e5f6a7b8/ep02_1080p.mp4?token=xyz"));
        assertEquals("episode_03",
                RefreshMatch.extractMatchHint("https://cdn.site.com/hls/episode_03/index.m3u8?sign=abc"));

        List<RefreshMatch.Candidate> hits = List.of(
                new RefreshMatch.Candidate("https://ads.doubleclick.net/preroll/ad.mp4", "ad", "MP4", true, true),
                new RefreshMatch.Candidate("https://cdn.site.com/hls/episode_02/index.m3u8?t=1", "fp2", "HLS", false, true),
                new RefreshMatch.Candidate("https://cdn.site.com/hls/episode_03/index.m3u8?t=2", "fp3", "HLS", false, true)
        );
        assertEquals(2, RefreshMatch.selectForSeedResolve("episode_03", "HLS", hits, Set.of()));
        // Without hint, falls back to primary playable non-ad HLS stream rather than failing.
        assertEquals(1, RefreshMatch.selectForSeedResolve(null, "HLS", hits, Set.of()));
    }
}
