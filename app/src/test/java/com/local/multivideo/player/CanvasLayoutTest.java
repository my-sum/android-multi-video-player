package com.local.multivideo.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class CanvasLayoutTest {
    @Test public void squareGridsAndWideAutoLayoutsUseMoreThanTwoColumns() {
        for (int side = 3; side <= 4; side++) {
            float[] ratios = new float[side * side];
            java.util.Arrays.fill(ratios, 16f / 9);
            var grid = CanvasLayout.cell(CanvasLayout.GRID, 800, 800, 0, 0, ratios.length, ratios);
            assertEquals(800f / side, grid.width(), .001);
            assertEquals(grid.width(), grid.height(), .001);
            var auto = CanvasLayout.cell(CanvasLayout.AUTO, 1600, 900, 0, 0, ratios.length, ratios);
            assertEquals(1600f / side, auto.width(), .001);
        }
    }

    @Test public void cellsStayInsideCanvasWithoutOverlap() {
        for (int mode = CanvasLayout.AUTO; mode <= CanvasLayout.GRID; mode++) for (int count = 1; count <= CanvasLimit.MAX; count++)
            for (boolean mixed : new boolean[]{true, false}) for (int w : new int[]{100, 360, 720, 980}) {
                int h = 1080 - w;
                float[] ratios = new float[count];
                for (int k = 0; k < count; k++) ratios[k] = mixed && k % 2 == 0 ? 9f/16 : 16f/9;
                for (int i = 0; i < count; i++) {
                    var a = CanvasLayout.cell(mode,w,h,6,i,count,ratios);
                    assertTrue(a.width() > 0 && a.height() > 0);
                    assertTrue(a.x() >= -.001 && a.y() >= -.001 && a.x()+a.width() <= w+.001 && a.y()+a.height() <= h+.001);
                    for (int j = 0; j < i; j++) {
                        var b = CanvasLayout.cell(mode,w,h,6,j,count,ratios);
                        assertTrue(a.x() >= b.x()+b.width() || a.y() >= b.y()+b.height());
                    }
                }
            }
    }
}
