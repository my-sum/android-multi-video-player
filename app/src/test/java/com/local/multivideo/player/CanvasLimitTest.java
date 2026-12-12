package com.local.multivideo.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class CanvasLimitTest {
    @Test public void customCountsIncludeValuesOutsidePresets() {
        assertEquals(4, CanvasLimit.DEFAULT);
        for (int n = 1; n <= CanvasLimit.MAX; n++) {
            assertEquals(n, CanvasLimit.parse(" " + n + " "));
        }
    }

    @Test public void invalidInputsCannotCreateAnEmptyOrUnboundedCanvas() {
        for (String bad : new String[]{"", "0", "-1", "2.5", "17", "99999999999999", "ABC"}) {
            assertEquals(0, CanvasLimit.parse(bad));
        }
    }
}
