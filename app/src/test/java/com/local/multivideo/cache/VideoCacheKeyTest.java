package com.local.multivideo.cache;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public class VideoCacheKeyTest {
    @Test
    public void hashesFingerprintDeterministically() {
        String a = VideoCacheKey.hashFingerprint("cdn.example.com/video/123.mp4");
        String b = VideoCacheKey.hashFingerprint("cdn.example.com/video/123.mp4");
        String c = VideoCacheKey.hashFingerprint("cdn.example.com/video/456.mp4");
        assertEquals(32, a.length());
        assertEquals(a, b);
        assertNotEquals(a, c);
    }

    @Test
    public void detectsExpectedExtensions() {
        assertEquals(".webm", VideoCacheKey.fileExtensionFor("https://a.com/clip.webm?token=1", null));
        assertEquals(".mkv", VideoCacheKey.fileExtensionFor("https://a.com/clip", "video/x-matroska"));
        assertEquals(".m3u8", VideoCacheKey.fileExtensionFor("https://a.com/live/play", "application/vnd.apple.mpegurl"));
        assertEquals(".mp4", VideoCacheKey.fileExtensionFor("https://a.com/stream?id=42", null));
    }

    @Test
    public void formatsByteSizesCleanly() {
        assertEquals("0 B", VideoCacheKey.formatBytes(0));
        assertEquals("512 B", VideoCacheKey.formatBytes(512));
        assertEquals("2 KB", VideoCacheKey.formatBytes(2048));
        assertEquals("1.5 MB", VideoCacheKey.formatBytes(1572864));
    }
}
