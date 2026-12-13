package com.local.multivideo.player;

import static com.local.multivideo.core.PlayerTheme.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import androidx.media3.common.util.UnstableApi;

import java.util.List;

/**
 * Edge/center snapping math and visual alignment guide overlay for the player stage.
 */
@UnstableApi
final class StageSnapHelper {
    static final class SnapResult {
        final float value;
        final float guide;

        SnapResult(float value, float guide) {
            this.value = value;
            this.guide = guide;
        }
    }

    static final class CornerSnapResult {
        final float width;
        final float guideX;
        final float guideY;

        CornerSnapResult(float width, float guideX, float guideY) {
            this.width = width;
            this.guideX = guideX;
            this.guideY = guideY;
        }
    }

    static final class SnapGuideView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float guideX = Float.NaN;
        private float guideY = Float.NaN;

        SnapGuideView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setColor(0xd8bef486);
            paint.setStrokeWidth(Math.max(1f, dp(context, 1)));
        }

        void setGuides(float x, float y) {
            if (Float.compare(guideX, x) != 0 || Float.compare(guideY, y) != 0) {
                guideX = x;
                guideY = y;
                invalidate();
            }
        }

        void clear() {
            setGuides(Float.NaN, Float.NaN);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!Float.isNaN(guideX)) {
                float drawX = clamp(guideX, paint.getStrokeWidth() / 2f, getWidth() - paint.getStrokeWidth() / 2f);
                canvas.drawLine(drawX, 0f, drawX, getHeight(), paint);
            }
            if (!Float.isNaN(guideY)) {
                float drawY = clamp(guideY, paint.getStrokeWidth() / 2f, getHeight() - paint.getStrokeWidth() / 2f);
                canvas.drawLine(0f, drawY, getWidth(), drawY, paint);
            }
        }
    }

    private StageSnapHelper() {}

    static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    static SnapResult snapPositionX(List<VideoPane> panes, VideoPane active,
                                    float candidateX, float width, int stageWidth, float threshold) {
        float bestX = candidateX;
        float bestGuide = Float.NaN;
        float bestDist = threshold + 1f;

        float[] targets = new float[2 + panes.size() * 2];
        int countTargets = 0;
        targets[countTargets++] = 0f;
        targets[countTargets++] = stageWidth;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            targets[countTargets++] = other.x;
            targets[countTargets++] = other.right();
        }

        for (int i = 0; i < countTargets; i++) {
            float target = targets[i];
            float distLeft = Math.abs(candidateX - target);
            if (distLeft < bestDist) {
                bestDist = distLeft;
                bestX = target;
                bestGuide = target;
            }
            float distRight = Math.abs((candidateX + width) - target);
            if (distRight < bestDist) {
                bestDist = distRight;
                bestX = target - width;
                bestGuide = target;
            }
        }
        float centerX = (stageWidth - width) / 2f;
        float distCenter = Math.abs(candidateX - centerX);
        if (distCenter < bestDist) {
            bestX = centerX;
            bestGuide = stageWidth / 2f;
        }
        return new SnapResult(bestX, bestGuide);
    }

    static SnapResult snapPositionY(List<VideoPane> panes, VideoPane active,
                                    float candidateY, float height, int stageHeight, float threshold) {
        float bestY = candidateY;
        float bestGuide = Float.NaN;
        float bestDist = threshold + 1f;

        float[] targets = new float[2 + panes.size() * 2];
        int countTargets = 0;
        targets[countTargets++] = 0f;
        targets[countTargets++] = stageHeight;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            targets[countTargets++] = other.y;
            targets[countTargets++] = other.bottom();
        }

        for (int i = 0; i < countTargets; i++) {
            float target = targets[i];
            float distTop = Math.abs(candidateY - target);
            if (distTop < bestDist) {
                bestDist = distTop;
                bestY = target;
                bestGuide = target;
            }
            float distBottom = Math.abs((candidateY + height) - target);
            if (distBottom < bestDist) {
                bestDist = distBottom;
                bestY = target - height;
                bestGuide = target;
            }
        }
        float centerY = (stageHeight - height) / 2f;
        float distCenter = Math.abs(candidateY - centerY);
        if (distCenter < bestDist) {
            bestY = centerY;
            bestGuide = stageHeight / 2f;
        }
        return new SnapResult(bestY, bestGuide);
    }

    static CornerSnapResult snapCornerResizeWidth(List<VideoPane> panes, VideoPane active,
                                                  float candidateW, float minW, float maxW,
                                                  int stageWidth, int stageHeight, float threshold) {
        float ar = active.effectiveBoxAspect();
        float bestW = candidateW;
        float bestGuideX = Float.NaN;
        float bestGuideY = Float.NaN;
        float bestDist = threshold + 1f;

        float[] xTargets = new float[1 + panes.size() * 2];
        int xCount = 0;
        xTargets[xCount++] = stageWidth;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            xTargets[xCount++] = other.x;
            xTargets[xCount++] = other.right();
        }
        float candidateRight = active.x + candidateW;
        for (int i = 0; i < xCount; i++) {
            float dist = Math.abs(candidateRight - xTargets[i]);
            float snappedW = xTargets[i] - active.x;
            if (dist < bestDist && snappedW >= minW && snappedW <= maxW) {
                bestDist = dist;
                bestW = snappedW;
                bestGuideX = xTargets[i];
                bestGuideY = Float.NaN;
            }
        }

        float[] yTargets = new float[1 + panes.size() * 2];
        int yCount = 0;
        yTargets[yCount++] = stageHeight;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            yTargets[yCount++] = other.y;
            yTargets[yCount++] = other.bottom();
        }
        float candidateBottom = active.y + candidateW / ar;
        for (int i = 0; i < yCount; i++) {
            float dist = Math.abs(candidateBottom - yTargets[i]);
            float snappedW = (yTargets[i] - active.y) * ar;
            if (dist < bestDist && snappedW >= minW && snappedW <= maxW) {
                bestDist = dist;
                bestW = snappedW;
                bestGuideX = Float.NaN;
                bestGuideY = yTargets[i];
            }
        }

        return new CornerSnapResult(bestW, bestGuideX, bestGuideY);
    }
}
