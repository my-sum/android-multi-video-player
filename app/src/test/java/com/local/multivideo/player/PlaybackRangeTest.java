package com.local.multivideo.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackRangeTest {
    @Test public void bothSignsConstrainMasterAndRestart() {
        PlaybackRange shared = PlaybackRange.master(24000)
                .intersect(20000, 2000).intersect(24000, -3000);
        assertTrue(shared.playable());
        assertEquals(3000, shared.seek(0));
        assertEquals(18000, shared.seek(24000));
        assertEquals(3000, shared.resume(18000));
        assertEquals(12000, shared.resume(12000));
    }

    @Test public void individuallyValidTracksMayHaveNoCommonTime() {
        PlaybackRange first = PlaybackRange.master(24000).intersect(5000, 1000);
        assertTrue(first.playable());
        assertFalse(first.intersect(24000, -4000).playable());
        assertFalse(first.intersect(24000, -12000).playable());
    }

    @Test public void loopsMustFitAndLastAtLeastHalfASecond() {
        PlaybackRange shared = PlaybackRange.master(10000).intersect(8000, -1000);
        assertTrue(shared.acceptsLoop(1000, 9000));
        assertTrue(shared.acceptsLoop(1000, 1500));
        assertFalse(shared.acceptsLoop(1000, 1499));
        assertFalse(shared.acceptsLoop(999, 9000));
        assertFalse(shared.acceptsLoop(1000, 9001));
        assertFalse(shared.acceptsLoop(Long.MAX_VALUE, Long.MAX_VALUE));
    }
}
