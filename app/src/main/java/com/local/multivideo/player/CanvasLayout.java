package com.local.multivideo.player;

final class CanvasLayout {
    record Box(float x, float y, float width, float height) {}
    static final int AUTO = 0, STACK = 1, FOCUS = 2, COMPACT = 3, GRID = 4;
    private CanvasLayout() {}

    static Box cell(int mode, float w, float h, float gap, int index, int count, float[] ratios) {
        boolean wide = w > h;
        if (mode == AUTO) {
            int horizontal = 0;
            for (float ratio : ratios) if (ratio > 1) horizontal++;
            mode = !wide && horizontal * 2 >= count ? STACK : GRID;
        }
        gap = Math.max(0, Math.min(gap, Math.min(w, h) / 10f));
        if (mode == FOCUS && count > 1) {
            float large = (wide ? w : h) * .66f;
            float small = ((wide ? h : w) - gap * (count - 2)) / (count - 1);
            float pos = (small + gap) * (index - 1);
            if (wide) return index == 0 ? new Box(0, 0, large, h)
                    : new Box(large + gap, pos, w - large - gap, small);
            return index == 0 ? new Box(0, 0, w, large)
                    : new Box(pos, large + gap, small, h - large - gap);
        }
        int cols = mode == STACK ? 1 : (count >= 3 || (wide && count == 2) ? 2 : 1);
        int rows = (count + cols - 1) / cols;
        int row = index / cols;
        float cw = (w - (cols - 1) * gap) / cols;
        float ch = (h - (rows - 1) * gap) / rows;
        if (mode == COMPACT) {
            float tallest = 0;
            for (float aspect : ratios) tallest = Math.max(tallest, cw / aspect);
            ch = Math.min(ch, tallest);
        }
        boolean lastSingle = cols == 2 && count % 2 == 1 && index == count - 1;
        float top = (h - rows * ch - (rows - 1) * gap) / 2;
        return new Box((index % cols) * (cw + gap), top + row * (ch + gap), lastSingle ? w : cw, ch);
    }
}
