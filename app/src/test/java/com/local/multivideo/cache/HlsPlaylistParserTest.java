package com.local.multivideo.cache;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HlsPlaylistParserTest {
    @Test
    public void selectsHighestBandwidthVariantAndResolvesRelativeUrls() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
                low/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1920x1080
                /hls/1080p/video.m3u8?token=abc
                #EXT-X-STREAM-INF:BANDWIDTH=1400000,RESOLUTION=1280x720
                //cdn2.example.com/720p/stream.m3u8
                """;
        assertTrue(HlsPlaylistParser.isMasterPlaylist(master));
        String best = HlsPlaylistParser.selectBestVariantUrl(master, "https://video.example.com/watch/master.m3u8");
        assertEquals("https://video.example.com/hls/1080p/video.m3u8?token=abc", best);
    }

    @Test
    public void rewritesVodMediaPlaylistWithKeyMapAndSegmentsLocally() {
        String media = """
                #EXTM3U
                #EXT-X-VERSION:6
                #EXT-X-TARGETDURATION:6
                #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key",IV=0x00000000000000000000000000000001
                #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
                #EXTINF:6.0,
                #EXT-X-BYTERANGE:1000@720
                media.m4s
                #EXTINF:5.5,
                #EXT-X-BYTERANGE:900
                media.m4s
                #EXT-X-ENDLIST
                """;
        HlsPlaylistParser.ParsedMediaPlaylist parsed =
                HlsPlaylistParser.parseAndRewriteMediaPlaylist(media, "https://cdn.example.com/v/1080/index.m3u8");
        assertFalse(parsed.isLive);
        assertEquals(4, parsed.resources.size());

        // Key
        assertEquals("https://cdn.example.com/v/1080/keys/enc.key", parsed.resources.get(0).remoteUrl);
        assertEquals("key_0.bin", parsed.resources.get(0).localName);

        // Init map with byte range
        assertEquals("https://cdn.example.com/v/1080/init.mp4", parsed.resources.get(1).remoteUrl);
        assertEquals("init_0.mp4", parsed.resources.get(1).localName);
        assertTrue(parsed.resources.get(1).hasByteRange());
        assertEquals(0L, parsed.resources.get(1).rangeStart);
        assertEquals(720L, parsed.resources.get(1).rangeLength);

        // Segments with explicit and implicit byte ranges
        assertEquals("seg_00000.m4s", parsed.resources.get(2).localName);
        assertEquals(720L, parsed.resources.get(2).rangeStart);
        assertEquals(1000L, parsed.resources.get(2).rangeLength);

        assertEquals("seg_00001.m4s", parsed.resources.get(3).localName);
        assertEquals(1720L, parsed.resources.get(3).rangeStart);
        assertEquals(900L, parsed.resources.get(3).rangeLength);

        assertTrue(parsed.rewrittenPlaylist.contains("URI=\"key_0.bin\""));
        assertTrue(parsed.rewrittenPlaylist.contains("URI=\"init_0.mp4\""));
        assertTrue(parsed.rewrittenPlaylist.contains("seg_00000.m4s"));
        assertTrue(parsed.rewrittenPlaylist.contains("seg_00001.m4s"));
        assertFalse(parsed.rewrittenPlaylist.contains("#EXT-X-BYTERANGE"));
    }

    @Test
    public void detectsLivePlaylistWithoutEndList() {
        String live = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-MEDIA-SEQUENCE:120
                #EXTINF:4.0,
                chunk_120.ts
                #EXTINF:4.0,
                chunk_121.ts
                """;
        HlsPlaylistParser.ParsedMediaPlaylist parsed =
                HlsPlaylistParser.parseAndRewriteMediaPlaylist(live, "https://live.example.com/stream.m3u8");
        assertTrue(parsed.isLive);
    }
}
