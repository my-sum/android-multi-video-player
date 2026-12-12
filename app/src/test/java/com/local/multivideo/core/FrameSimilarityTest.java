package com.local.multivideo.core;
import org.junit.Test;
import static org.junit.Assert.*;

public class FrameSimilarityTest {
    @Test public void similarFramesRequireComparableDurations() {
        int[] red = {0xffff0000};
        assertTrue(FrameSimilarity.similar(24000,red,24100,new int[]{0xfffd0101}));
        assertFalse(FrameSimilarity.similar(24000,red,27800,red));
        assertFalse(FrameSimilarity.similar(24000,red,24000,new int[]{0xff0000ff}));
        assertFalse(FrameSimilarity.similar(0,red,0,red));
    }
}
