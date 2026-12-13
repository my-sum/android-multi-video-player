package com.local.multivideo.player;

import android.graphics.Matrix;

import java.util.Locale;

/**
 * Immutable per-pane video display transform (scale mode, clockwise rotation, horizontal mirror)
 * with pure TextureView matrix parameter math for unit testing.
 */
record VideoTransform(ScaleMode scaleMode, int rotationDegrees, boolean mirrored) {
    enum ScaleMode {
        FIT,
        ZOOM,
        FILL;

        ScaleMode next() {
            return switch (this) {
                case FIT -> ZOOM;
                case ZOOM -> FILL;
                case FILL -> FIT;
            };
        }

        static ScaleMode fromName(String raw) {
            if (raw == null || raw.isBlank()) {
                return FILL;
            }
            try {
                return ScaleMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return FILL;
            }
        }
    }

    record MatrixParams(
            float rotationDegrees,
            float scaleX,
            float scaleY,
            float pivotX,
            float pivotY,
            float targetWidth,
            float targetHeight) {
        boolean isIdentity() {
            return rotationDegrees == 0f
                    && Math.abs(scaleX - 1f) < 1e-4f
                    && Math.abs(scaleY - 1f) < 1e-4f;
        }
    }

    static final VideoTransform DEFAULT = new VideoTransform(ScaleMode.FILL, 0, false);

    VideoTransform {
        scaleMode = scaleMode == null ? ScaleMode.FILL : scaleMode;
        rotationDegrees = normalizeRotation(rotationDegrees);
    }

    static int normalizeRotation(int degrees) {
        int snapped = Math.round(degrees / 90f) * 90;
        return Math.floorMod(snapped, 360);
    }

    boolean isDefault() {
        return scaleMode == ScaleMode.FILL && rotationDegrees == 0 && !mirrored;
    }

    boolean swapsDimensions() {
        return rotationDegrees == 90 || rotationDegrees == 270;
    }

    VideoTransform withScaleMode(ScaleMode nextMode) {
        return new VideoTransform(nextMode, rotationDegrees, mirrored);
    }

    VideoTransform nextScaleMode() {
        return new VideoTransform(scaleMode.next(), rotationDegrees, mirrored);
    }

    VideoTransform rotateClockwise90() {
        return new VideoTransform(scaleMode, rotationDegrees + 90, mirrored);
    }

    VideoTransform toggleMirrored() {
        return new VideoTransform(scaleMode, rotationDegrees, !mirrored);
    }

    VideoTransform reset() {
        return DEFAULT;
    }

    /**
     * Computes the displayed aspect ratio (width / height) of the video after applying both
     * stream metadata rotation and the user's transform rotation.
     */
    float orientedAspectRatio(
            float rawVideoWidth,
            float rawVideoHeight,
            float pixelWidthHeightRatio,
            int unappliedRotationDegrees,
            float minAspect,
            float maxAspect) {
        if (rawVideoWidth <= 0f || rawVideoHeight <= 0f) {
            return Float.NaN;
        }
        float par = pixelWidthHeightRatio > 0f ? pixelWidthHeightRatio : 1f;
        float srcW = rawVideoWidth * par;
        float srcH = rawVideoHeight;
        int totalRot = normalizeRotation(unappliedRotationDegrees + rotationDegrees);
        boolean swapped = totalRot == 90 || totalRot == 270;
        float ratio = swapped ? (srcH / srcW) : (srcW / srcH);
        if (Float.isNaN(ratio) || Float.isInfinite(ratio)) {
            return Float.NaN;
        }
        return Math.max(minAspect, Math.min(maxAspect, ratio));
    }

    /**
     * Computes exact TextureView matrix parameters for a TextureView sized to (viewWidth, viewHeight)
     * under RESIZE_MODE_FILL.
     *
     * Raw decoded pixels (videoWidth * par, videoHeight) are initially stretched by TextureView onto
     * [0..viewWidth] x [0..viewHeight]. Rotating around center and applying postScale maps the
     * oriented video cleanly to (targetWidth, targetHeight) without distortion in FIT/ZOOM modes,
     * and applies user-facing horizontal mirroring after rotation.
     */
    MatrixParams computeMatrix(
            float viewWidth,
            float viewHeight,
            float videoWidth,
            float videoHeight,
            float pixelWidthHeightRatio,
            int unappliedRotationDegrees) {
        if (viewWidth <= 0f || viewHeight <= 0f) {
            return new MatrixParams(0f, 1f, 1f, 0f, 0f, Math.max(0f, viewWidth), Math.max(0f, viewHeight));
        }
        float cx = viewWidth * 0.5f;
        float cy = viewHeight * 0.5f;
        int totalRot = normalizeRotation(unappliedRotationDegrees + rotationDegrees);
        boolean swapped = totalRot == 90 || totalRot == 270;

        float par = pixelWidthHeightRatio > 0f ? pixelWidthHeightRatio : 1f;
        float srcW = videoWidth > 0f ? videoWidth * par : viewWidth;
        float srcH = videoHeight > 0f ? videoHeight : viewHeight;
        float rotW = swapped ? srcH : srcW;
        float rotH = swapped ? srcW : srcH;

        float targetW;
        float targetH;
        switch (scaleMode) {
            case FIT -> {
                float uniform = Math.min(viewWidth / rotW, viewHeight / rotH);
                targetW = rotW * uniform;
                targetH = rotH * uniform;
            }
            case ZOOM -> {
                float uniform = Math.max(viewWidth / rotW, viewHeight / rotH);
                targetW = rotW * uniform;
                targetH = rotH * uniform;
            }
            default -> {
                targetW = viewWidth;
                targetH = viewHeight;
            }
        }

        float sx = swapped ? (targetW / viewHeight) : (targetW / viewWidth);
        float sy = swapped ? (targetH / viewWidth) : (targetH / viewHeight);
        if (mirrored) {
            sx = -sx;
        }
        return new MatrixParams(totalRot, sx, sy, cx, cy, targetW, targetH);
    }

    void applyToMatrix(
            Matrix out,
            float viewWidth,
            float viewHeight,
            float videoWidth,
            float videoHeight,
            float pixelWidthHeightRatio,
            int unappliedRotationDegrees) {
        MatrixParams params = computeMatrix(
                viewWidth, viewHeight, videoWidth, videoHeight, pixelWidthHeightRatio, unappliedRotationDegrees);
        out.reset();
        if (params.rotationDegrees() != 0f) {
            out.setRotate(params.rotationDegrees(), params.pivotX(), params.pivotY());
        }
        if (params.scaleX() != 1f || params.scaleY() != 1f) {
            out.postScale(params.scaleX(), params.scaleY(), params.pivotX(), params.pivotY());
        }
    }
}
