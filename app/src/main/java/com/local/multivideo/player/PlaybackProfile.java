package com.local.multivideo.player;

/**
 * Pure policy calculations for multi-pane buffer sizing, adaptive video quality caps,
 * and background decoder release thresholds.
 */
final class PlaybackProfile {
    static final int IMMEDIATE_RELEASE_PANE_THRESHOLD = 4;
    static final long DEFERRED_EXIT_RELEASE_DELAY_MS = 5_000L;
    static final int UNLIMITED = Integer.MAX_VALUE;
    static final int NO_TARGET_BUFFER_BYTES = -1;

    static final VideoQualityCap UNLIMITED_VIDEO = new VideoQualityCap(UNLIMITED, UNLIMITED, UNLIMITED);

    record BufferProfile(
            int minBufferMs,
            int maxBufferMs,
            int bufferForPlaybackMs,
            int bufferForPlaybackAfterRebufferMs,
            int targetBufferBytes,
            int backBufferMs) {
    }

    record VideoQualityCap(int maxWidth, int maxHeight, int maxBitrate) {
        boolean isUnlimited() {
            return maxWidth == UNLIMITED && maxHeight == UNLIMITED && maxBitrate == UNLIMITED;
        }
    }

    private PlaybackProfile() {}

    static boolean shouldReleaseImmediatelyOnExit(int activePaneCount) {
        return activePaneCount > IMMEDIATE_RELEASE_PANE_THRESHOLD;
    }

    static BufferProfile bufferForPaneCount(int activePaneCount) {
        int count = Math.max(1, activePaneCount);
        if (count == 1) {
            return new BufferProfile(15_000, 50_000, 1_500, 3_000, NO_TARGET_BUFFER_BYTES, 5_000);
        }
        if (count <= 4) {
            return new BufferProfile(8_000, 20_000, 1_000, 2_000, 12 * 1024 * 1024, 0);
        }
        if (count <= 8) {
            return new BufferProfile(4_000, 10_000, 600, 1_200, 6 * 1024 * 1024, 0);
        }
        return new BufferProfile(2_500, 6_000, 400, 800, 3 * 1024 * 1024, 0);
    }

    /**
     * Computes a square bounding box (longEdge x longEdge) and bitrate cap so both landscape
     * and portrait streams at the target quality tier remain eligible without dropping portrait video.
     */
    static VideoQualityCap videoCapFor(int activePaneCount, int paneWidthPx, int paneHeightPx, boolean maximized) {
        int count = Math.max(1, activePaneCount);
        if (maximized || count <= 1) {
            return UNLIMITED_VIDEO;
        }
        int longEdge = Math.max(paneWidthPx, paneHeightPx);
        if (count <= 4) {
            if (longEdge > 0 && longEdge <= 540) {
                return new VideoQualityCap(960, 960, 1_800_000);
            }
            return new VideoQualityCap(1280, 1280, 3_000_000);
        }
        if (count <= 8) {
            if (longEdge > 0 && longEdge <= 420) {
                return new VideoQualityCap(854, 854, 1_200_000);
            }
            return new VideoQualityCap(960, 960, 1_800_000);
        }
        if (longEdge > 0 && longEdge <= 360) {
            return new VideoQualityCap(640, 640, 800_000);
        }
        return new VideoQualityCap(854, 854, 1_200_000);
    }
}
