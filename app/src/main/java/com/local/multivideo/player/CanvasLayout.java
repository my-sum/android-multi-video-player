package com.local.multivideo.player;

final class CanvasLayout {
    record Box(float x, float y, float width, float height) {}
    static final int AUTO = 0, STACK = 1, FOCUS = 2, COMPACT = 3, GRID = 4;
    private CanvasLayout() {}

    static Box restore(float w, float h, float xRatio, float yRatio, float widthRatio,
                       float heightRatio, float aspect, boolean cropped) {
        float width = Math.max(1, Math.min(w * widthRatio, w));
        // Old saved canvases only have a width. Derive their height as before.
        if (heightRatio <= 0) width = Math.min(width, h * aspect);
        float height = heightRatio > 0 ? Math.max(1, Math.min(h * heightRatio, h)) : width / aspect;
        float x = Math.max(0, Math.min(xRatio * w, w - width));
        float y = Math.max(0, Math.min(yRatio * h, h - height));
        if (cropped) return new Box(x, y, width, height);
        float fitW = Math.min(width, height * aspect);
        float fitH = fitW / aspect;
        return new Box(x + (width - fitW) / 2, y + (height - fitH) / 2, fitW, fitH);
    }

    static Box cell(int mode, float w, float h, float gap, int index, int count, float[] ratios) {
        boolean wide = w > h;
        gap = Math.max(0, Math.min(gap, Math.min(w, h) / (2f * count)));
        if (mode == FOCUS && count > 1) {
            float large = (wide ? w : h) * (count > 4 ? .58f : .66f);
            if (index == 0) return wide ? new Box(0, 0, large, h) : new Box(0, 0, w, large);
            float x = wide ? large + gap : 0;
            float y = wide ? 0 : large + gap;
            int cols = count <= 4 ? (wide ? 1 : count - 1)
                    : bestColumns(w - x, h - y, gap, count - 1, ratios, 1);
            return grid(x, y, w - x, h - y, gap, index - 1, count - 1, cols, false, ratios);
        }
        if (mode == AUTO && count <= 4) {
            int horizontal = 0;
            for (float ratio : ratios) if (ratio > 1) horizontal++;
            mode = !wide && horizontal * 2 >= count ? STACK : GRID;
        }
        int longer = (int) Math.ceil(Math.sqrt(count));
        int shorter = (count + longer - 1) / longer;
        int cols = switch (mode) {
            case STACK -> 1;
            case AUTO -> bestColumns(w, h, gap, count, ratios, 0);
            default -> wide ? longer : shorter;
        };
        return grid(0, 0, w, h, gap, index, count, cols, mode == COMPACT, ratios);
    }

    // Compare actual visible areas after fitting each video without cropping.
    private static int bestColumns(float w, float h, float gap, int count, float[] ratios, int offset) {
        int best = 1;
        double bestArea = -1;
        for (int cols = 1; cols <= count; cols++) {
            int rows = (count + cols - 1) / cols;
            float cw = (w - gap * (cols - 1)) / cols;
            float ch = (h - gap * (rows - 1)) / rows;
            double area = 0;
            for (int i = 0; i < count; i++) {
                float ratio = i + offset < ratios.length ? ratios[i + offset] : 1f;
                float width = Math.min(cw, ch * ratio);
                area += width * width / ratio;
            }
            if (area > bestArea) {
                bestArea = area;
                best = cols;
            }
        }
        return best;
    }

    private static Box grid(float x, float y, float w, float h, float gap, int index,
                            int count, int cols, boolean compact, float[] ratios) {
        int rows = (count + cols - 1) / cols;
        int row = index / cols;
        float ch = (h - (rows - 1) * gap) / rows;
        if (compact) {
            float tallest = 0;
            float cw = (w - (cols - 1) * gap) / cols;
            for (float aspect : ratios) tallest = Math.max(tallest, cw / aspect);
            ch = Math.min(ch, tallest);
        }
        int rowCount = Math.min(cols, count - row * cols);
        float width = (w - (rowCount - 1) * gap) / rowCount;
        float top = (h - rows * ch - (rows - 1) * gap) / 2;
        return new Box(x + (index % cols) * (width + gap), y + top + row * (ch + gap), width, ch);
    }
}
