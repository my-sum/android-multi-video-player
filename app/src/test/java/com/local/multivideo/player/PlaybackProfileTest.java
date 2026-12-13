package com.local.multivideo.player;

import org.junit.Test;

import static org.junit.Assert.*;

public class PlaybackProfileTest {

    @Test
    public void exitReleaseThresholdSplitsAtFourPanes() {
        assertFalse(PlaybackProfile.shouldReleaseImmediatelyOnExit(0));
        assertFalse(PlaybackProfile.shouldReleaseImmediatelyOnExit(1));
        assertFalse(PlaybackProfile.shouldReleaseImmediatelyOnExit(4));
        assertTrue(PlaybackProfile.shouldReleaseImmediatelyOnExit(5));
        assertTrue(PlaybackProfile.shouldReleaseImmediatelyOnExit(16));
    }

    @Test
    public void bufferProfileShrinksMonotonicallyAndSatisfiesMedia3Invariants() {
        PlaybackProfile.BufferProfile single = PlaybackProfile.bufferForPaneCount(1);
        PlaybackProfile.BufferProfile quad = PlaybackProfile.bufferForPaneCount(4);
        PlaybackProfile.BufferProfile eight = PlaybackProfile.bufferForPaneCount(8);
        PlaybackProfile.BufferProfile sixteen = PlaybackProfile.bufferForPaneCount(16);

        for (PlaybackProfile.BufferProfile b : new PlaybackProfile.BufferProfile[]{single, quad, eight, sixteen}) {
            assertTrue(b.bufferForPlaybackMs() >= 0);
            assertTrue(b.bufferForPlaybackAfterRebufferMs() >= 0);
            assertTrue(b.minBufferMs() >= b.bufferForPlaybackMs());
            assertTrue(b.minBufferMs() >= b.bufferForPlaybackAfterRebufferMs());
            assertTrue(b.maxBufferMs() >= b.minBufferMs());
            assertTrue(b.backBufferMs() >= 0);
        }

        assertEquals(PlaybackProfile.NO_TARGET_BUFFER_BYTES, single.targetBufferBytes());
        assertTrue(quad.maxBufferMs() < single.maxBufferMs());
        assertTrue(eight.maxBufferMs() < quad.maxBufferMs());
        assertTrue(sixteen.maxBufferMs() < eight.maxBufferMs());
        assertTrue(sixteen.bufferForPlaybackMs() < single.bufferForPlaybackMs());
        assertTrue(quad.targetBufferBytes() > eight.targetBufferBytes());
        assertTrue(eight.targetBufferBytes() > sixteen.targetBufferBytes());
        assertTrue(sixteen.targetBufferBytes() > 0);
    }

    @Test
    public void videoQualityCapUnlocksOnSinglePaneOrMaximized() {
        assertTrue(PlaybackProfile.videoCapFor(1, 320, 180, false).isUnlimited());
        assertTrue(PlaybackProfile.videoCapFor(4, 320, 180, true).isUnlimited());
        assertTrue(PlaybackProfile.videoCapFor(16, 200, 120, true).isUnlimited());
    }

    @Test
    public void videoQualityCapAdaptsByPaneCountAndSize() {
        PlaybackProfile.VideoQualityCap twoLarge = PlaybackProfile.videoCapFor(2, 900, 506, false);
        assertFalse(twoLarge.isUnlimited());
        assertEquals(1280, twoLarge.maxWidth());
        assertEquals(1280, twoLarge.maxHeight());
        assertEquals(3_000_000, twoLarge.maxBitrate());

        PlaybackProfile.VideoQualityCap fourSmall = PlaybackProfile.videoCapFor(4, 480, 270, false);
        assertEquals(960, fourSmall.maxWidth());
        assertEquals(1_800_000, fourSmall.maxBitrate());

        PlaybackProfile.VideoQualityCap eightNormal = PlaybackProfile.videoCapFor(6, 540, 304, false);
        assertEquals(960, eightNormal.maxWidth());

        PlaybackProfile.VideoQualityCap eightTiny = PlaybackProfile.videoCapFor(8, 360, 202, false);
        assertEquals(854, eightTiny.maxWidth());
        assertEquals(1_200_000, eightTiny.maxBitrate());

        PlaybackProfile.VideoQualityCap sixteenTiny = PlaybackProfile.videoCapFor(16, 280, 158, false);
        assertEquals(640, sixteenTiny.maxWidth());
        assertEquals(640, sixteenTiny.maxHeight());
        assertEquals(800_000, sixteenTiny.maxBitrate());
    }
}
