package com.local.multivideo.player;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class SyncCueAlignmentTest {
    @Test
    public void offsetsAlignAllTracksAtTheirCuePoints() {
        Map<String, SyncCueAlignment.Track> tracks = new LinkedHashMap<>();
        tracks.put("v1", new SyncCueAlignment.Track(60_000, 120_000));
        tracks.put("v2", new SyncCueAlignment.Track(30_000, 90_000));
        tracks.put("v3", new SyncCueAlignment.Track(80_000, 100_000));

        Map<String, Long> offsets = SyncCueAlignment.buildOffsets("v1", tracks);
        assertEquals(0L, offsets.get("v1").longValue());
        assertEquals(-30_000L, offsets.get("v2").longValue());
        assertEquals(20_000L, offsets.get("v3").longValue());

        // When master is at 60s, every track lands on its exact cue.
        long masterCue = 60_000L;
        assertEquals(60_000L, masterCue + offsets.get("v1"));
        assertEquals(30_000L, masterCue + offsets.get("v2"));
        assertEquals(80_000L, masterCue + offsets.get("v3"));

        // Max rewind is limited by the smallest cue (v2 = 30s).
        assertEquals(30_000L, SyncCueAlignment.maxRewindMs(tracks.values()));
        assertEquals(30_000L, SyncCueAlignment.earliestMasterMs(masterCue, tracks.values()));

        // Shared PlaybackRange start matches earliestMasterMs.
        PlaybackRange range = PlaybackRange.master(120_000)
                .intersect(90_000, offsets.get("v2"))
                .intersect(100_000, offsets.get("v3"));
        assertTrue(range.playable());
        assertEquals(30_000L, range.start());
        assertEquals(80_000L, range.end());
    }

    @Test
    public void continuousStepBackClampsAtEarliestAlignedPoint() {
        long masterCue = 20_000L;
        List<SyncCueAlignment.Track> tracks = List.of(
                new SyncCueAlignment.Track(20_000, 60_000),
                new SyncCueAlignment.Track(7_000, 40_000)
        );
        long earliest = SyncCueAlignment.earliestMasterMs(masterCue, tracks);
        assertEquals(13_000L, earliest); // 20s - 7s

        // Step 1: 20s -> 17s (v2: 7s -> 4s)
        SyncCueAlignment.StepResult s1 = SyncCueAlignment.stepBack(20_000L, earliest, 3_000L);
        assertEquals(17_000L, s1.masterTargetMs());
        assertFalse(s1.hitLimit());

        // Step 2: 17s -> 14s (v2: 4s -> 1s)
        SyncCueAlignment.StepResult s2 = SyncCueAlignment.stepBack(s1.masterTargetMs(), earliest, 3_000L);
        assertEquals(14_000L, s2.masterTargetMs());
        assertFalse(s2.hitLimit());

        // Step 3: 14s -> clamped at 13s (v2: 0s)
        SyncCueAlignment.StepResult s3 = SyncCueAlignment.stepBack(s2.masterTargetMs(), earliest, 3_000L);
        assertEquals(13_000L, s3.masterTargetMs());
        assertTrue(s3.hitLimit());

        // Step 4: already at limit
        SyncCueAlignment.StepResult s4 = SyncCueAlignment.stepBack(s3.masterTargetMs(), earliest, 3_000L);
        assertEquals(13_000L, s4.masterTargetMs());
        assertTrue(s4.hitLimit());
    }

    @Test
    public void stepLabelFormattingCoversSubSecondAndWholeSeconds() {
        assertEquals("0.5s", SyncCueAlignment.formatStepLabel(500L));
        assertEquals("1s", SyncCueAlignment.formatStepLabel(1_000L));
        assertEquals("3s", SyncCueAlignment.formatStepLabel(3_000L));
        assertEquals("10s", SyncCueAlignment.formatStepLabel(10_000L));
    }
}
