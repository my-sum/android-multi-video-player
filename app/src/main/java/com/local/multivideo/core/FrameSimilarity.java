package com.local.multivideo.core;

public final class FrameSimilarity {
    private FrameSimilarity() {}
    public static boolean similar(long leftMs, int[] left, long rightMs, int[] right) {
        if (leftMs <= 0 || rightMs <= 0 || Math.abs(leftMs - rightMs) > 1000
                || left == null || right == null || left.length == 0 || left.length != right.length) return false;
        long difference = 0;
        for (int i = 0; i < left.length; i++) {
            for (int shift = 0; shift <= 16; shift += 8) {
                difference += Math.abs(((left[i] >>> shift) & 255) - ((right[i] >>> shift) & 255));
            }
        }
        return difference <= 12L * left.length * 3;
    }
}
