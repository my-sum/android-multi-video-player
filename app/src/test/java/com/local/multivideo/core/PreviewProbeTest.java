package com.local.multivideo.core;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.Assert.*;

public class PreviewProbeTest {
    @Test
    public void detectsBlackAndDarkFadeInFramesWithoutRejectingVisibleScenes() {
        int[] pureBlack = new int[160];
        Arrays.fill(pureBlack, 0xff000000);
        assertTrue(PreviewProbe.isDarkPixels(pureBlack));

        int[] dimFade = new int[160];
        Arrays.fill(dimFade, 0xff0c0c0c);
        assertTrue(PreviewProbe.isDarkPixels(dimFade));

        int[] nightWithSubject = new int[160];
        Arrays.fill(nightWithSubject, 0xff080808);
        for (int i = 0; i < 20; i++) {
            nightWithSubject[i] = 0xff90a0b0;
        }
        assertFalse(PreviewProbe.isDarkPixels(nightWithSubject));

        int[] normalBright = new int[160];
        Arrays.fill(normalBright, 0xff607080);
        assertFalse(PreviewProbe.isDarkPixels(normalBright));
    }

    @Test
    public void candidateTimestampsAvoidZeroFirstAndFallBackToZero() {
        long[] normal = PreviewProbe.candidateTimestampsUs(60_000L);
        assertEquals(3, normal.length);
        assertEquals(3_000_000L, normal[0]);
        assertEquals(12_000_000L, normal[1]);
        assertEquals(0L, normal[2]);

        long[] shortClip = PreviewProbe.candidateTimestampsUs(1_000L);
        assertEquals(2, shortClip.length);
        assertEquals(500_000L, shortClip[0]);
        assertEquals(0L, shortClip[1]);

        long[] unknown = PreviewProbe.candidateTimestampsUs(0L);
        assertArrayEquals(new long[]{1_000_000L, 0L}, unknown);
    }

    @Test
    public void masterPlaylistSelectsLowestBandwidthVariantForFastThumbnails() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
                high/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360
                low/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
                mid/index.m3u8
                """;
        PreviewProbe.HlsProbe probe = PreviewProbe.parseHlsForThumbnail(
                master, "https://cdn.example.com/vod/master.m3u8");
        assertTrue(probe.isMaster());
        assertEquals("https://cdn.example.com/vod/low/index.m3u8", probe.fastestVariantUrl());
    }

    @Test
    public void mediaPlaylistParsesDurationPrefersSecondSegmentAndCapturesKeyAndMap() {
        String media = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-MEDIA-SEQUENCE:10
                #EXT-X-KEY:METHOD=AES-128,URI="key_0.bin"
                #EXT-X-MAP:URI="init_0.mp4",BYTERANGE="720@0"
                #EXTINF:4.5,
                seg_00000.m4s
                #EXTINF:5.5,
                seg_00001.m4s
                #EXTINF:6.0,
                seg_00002.m4s
                #EXT-X-ENDLIST
                """;
        PreviewProbe.HlsProbe probe = PreviewProbe.parseHlsForThumbnail(
                media, "https://cdn.example.com/hls/index.m3u8");
        assertFalse(probe.isMaster());
        assertEquals(16_000L, probe.durationMs());
        assertEquals(2, probe.sampleSegments().size());

        PreviewProbe.HlsSegment preferred = probe.sampleSegments().get(0);
        assertEquals("https://cdn.example.com/hls/seg_00001.m4s", preferred.url());
        assertEquals(11L, preferred.mediaSequence());
        assertTrue(preferred.isAes128());
        assertEquals("https://cdn.example.com/hls/key_0.bin", preferred.keyUrl());
        assertTrue(preferred.hasMap());
        assertEquals("https://cdn.example.com/hls/init_0.mp4", preferred.mapUrl());
        assertEquals(0L, preferred.mapRangeStart());
        assertEquals(720L, preferred.mapRangeLength());

        PreviewProbe.HlsSegment fallback = probe.sampleSegments().get(1);
        assertEquals("https://cdn.example.com/hls/seg_00000.m4s", fallback.url());
        assertEquals(10L, fallback.mediaSequence());
    }

    @Test
    public void decryptsFullAndTruncatedAes128HlsSegments() throws Exception {
        byte[] key = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        byte[] iv = PreviewProbe.buildIv(null, 42L);
        byte[] plain = "0123456789abcdef0123456789abcdef_payload_bytes".getBytes(StandardCharsets.UTF_8);

        Cipher enc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] encrypted = enc.doFinal(plain);

        byte[] full = PreviewProbe.decryptAes128Cbc(encrypted, key, null, 42L, false);
        assertArrayEquals(plain, full);

        byte[] truncatedCipher = Arrays.copyOf(encrypted, 32);
        byte[] partial = PreviewProbe.decryptAes128Cbc(truncatedCipher, key, null, 42L, true);
        assertNotNull(partial);
        assertEquals(32, partial.length);
        assertArrayEquals(Arrays.copyOf(plain, 32), partial);
    }

    @Test
    public void detectsHlsUrlsAndMimeTypes() {
        assertTrue(PreviewProbe.isLikelyHls("https://cdn.example.com/v/index.m3u8?token=abc", null));
        assertTrue(PreviewProbe.isLikelyHls("https://cdn.example.com/play?id=1", "application/vnd.apple.mpegurl"));
        assertFalse(PreviewProbe.isLikelyHls("https://cdn.example.com/v/movie.mp4", "video/mp4"));
    }
}
