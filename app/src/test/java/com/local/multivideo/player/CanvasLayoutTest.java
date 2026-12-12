package com.local.multivideo.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class CanvasLayoutTest {
    @Test public void cellsStayInsideCanvasWithoutOverlap() {
        for (int mode = 0; mode <= 4; mode++) for (int count = 1; count <= 4; count++)
            for (int w : new int[]{360, 720}) {
                int h = 1080 - w;
                float[] ratios = new float[count];
                java.util.Arrays.fill(ratios, 16f / 9);
                for (int i = 0; i < count; i++) {
                    var a = CanvasLayout.cell(mode,w,h,6,i,count,ratios);
                    assertTrue(a.x() >= -.001 && a.y() >= -.001 && a.x()+a.width() <= w+.001 && a.y()+a.height() <= h+.001);
                    for (int j = 0; j < i; j++) {
                        var b = CanvasLayout.cell(mode,w,h,6,j,count,ratios);
                        assertTrue(a.x() >= b.x()+b.width() || a.y() >= b.y()+b.height());
                    }
                }
            }
    }
}
