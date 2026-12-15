package com.local.multivideo.player;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure math for multi-video cue-point alignment and synchronized pre-roll stepping.
 *
 * <p>Each marked video declares a target cue timestamp {@code cueMs}. When multiple videos are
 * marked, their relative offsets ({@code cue_i - cue_master}) lock them together so that stepping
 * back by the same duration causes every video to reach its own cue point simultaneously.</p>
 */
final class SyncCueAlignment {
    static final long[] STEP_PRESETS_MS = {500L, 1_000L, 3_000L, 5_000L, 10_000L, 30_000L};
    static final int DEFAULT_STEP_INDEX = 2; // 3s

    record Track(long cueMs, long durationMs) {}

    record StepResult(long masterTargetMs, boolean hitLimit) {}

    private SyncCueAlignment() {}

    static long defaultStepMs() {
        return STEP_PRESETS_MS[DEFAULT_STEP_INDEX];
    }

    /**
     * Computes relative offsets (in ms) from the first track as master.
     * For every track {@code i}, {@code masterCue + offset_i == cue_i}.
     */
    static <K> Map<K, Long> buildOffsets(K master, Map<K, Track> tracks) {
        Map<K, Long> offsets = new LinkedHashMap<>();
        Track masterTrack = tracks.get(master);
        if (master == null || masterTrack == null) {
            return offsets;
        }
        long masterCue = Math.max(0L, masterTrack.cueMs());
        offsets.put(master, 0L);
        for (Map.Entry<K, Track> entry : tracks.entrySet()) {
            if (entry.getKey().equals(master)) {
                continue;
            }
            long cue = Math.max(0L, entry.getValue().cueMs());
            offsets.put(entry.getKey(), cue - masterCue);
        }
        return offsets;
    }

    /**
     * Maximum uniform rewind distance from the marked cue points without going below 0 on any
     * marked video: {@code min_i(cue_i)}.
     */
    static long maxRewindMs(Iterable<Track> tracks) {
        long minCue = Long.MAX_VALUE;
        for (Track track : tracks) {
            if (track == null) continue;
            long cue = Math.max(0L, track.cueMs());
            if (cue < minCue) {
                minCue = cue;
            }
        }
        return minCue == Long.MAX_VALUE ? 0L : minCue;
    }

    /**
     * Earliest master timestamp where every marked track is at {@code >= 0}.
     * Equals {@code masterCue - min_i(cue_i)}.
     */
    static long earliestMasterMs(long masterCueMs, Iterable<Track> tracks) {
        long clampedCue = Math.max(0L, masterCueMs);
        long maxRewind = maxRewindMs(tracks);
        return Math.max(0L, clampedCue - maxRewind);
    }

    /**
     * Computes the next master timestamp after stepping backward by {@code stepMs}, clamped to
     * {@code earliestMasterMs} so all marked videos rewind by the exact same duration.
     */
    static StepResult stepBack(long currentMasterMs, long earliestMasterMs, long stepMs) {
        long safeStep = Math.max(1L, stepMs);
        long safeEarliest = Math.max(0L, earliestMasterMs);
        if (currentMasterMs <= safeEarliest) {
            return new StepResult(safeEarliest, true);
        }
        long next = currentMasterMs - safeStep;
        if (next <= safeEarliest) {
            return new StepResult(safeEarliest, true);
        }
        return new StepResult(next, false);
    }

    /**
     * Formats a step gear label such as {@code 0.5s}, {@code 3s}, {@code 10s}.
     */
    static String formatStepLabel(long stepMs) {
        if (stepMs % 1_000L == 0L) {
            return (stepMs / 1_000L) + "s";
        }
        double seconds = stepMs / 1_000d;
        return String.format(java.util.Locale.US, "%.1fs", seconds);
    }
}
