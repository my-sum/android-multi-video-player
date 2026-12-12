package com.local.multivideo.player;

/** Shared portion of linked videos, in master milliseconds. */
record PlaybackRange(long start, long end) {
    static PlaybackRange master(long duration) {
        return new PlaybackRange(0, duration);
    }

    PlaybackRange intersect(long duration, long offset) {
        return new PlaybackRange(Math.max(start, -offset), Math.min(end, duration - offset));
    }

    boolean playable() {
        return start < end;
    }

    long seek(long position) {
        return Math.max(start, Math.min(end, position));
    }

    long resume(long position) {
        return position >= end ? start : seek(position);
    }

    boolean acceptsLoop(long from, long to) {
        return from >= start && to <= end && to - from >= 500;
    }
}
