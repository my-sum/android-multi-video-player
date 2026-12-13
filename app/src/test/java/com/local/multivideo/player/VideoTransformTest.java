package com.local.multivideo.player;

import org.junit.Test;

import static org.junit.Assert.*;

public class VideoTransformTest {
    private static final float EPS = 1e-3f;

    @Test
    public void defaultStateAndTransitions() {
        VideoTransform t = VideoTransform.DEFAULT;
        assertEquals(VideoTransform.ScaleMode.FILL, t.scaleMode());
        assertEquals(0, t.rotationDegrees());
        assertFalse(t.mirrored());
        assertTrue(t.isDefault());
        assertFalse(t.swapsDimensions());

        VideoTransform rotated = t.rotateClockwise90();
        assertEquals(90, rotated.rotationDegrees());
        assertFalse(rotated.isDefault());
        assertTrue(rotated.swapsDimensions());

        VideoTransform r180 = rotated.rotateClockwise90();
        assertEquals(180, r180.rotationDegrees());
        assertFalse(r180.swapsDimensions());

        VideoTransform r270 = r180.rotateClockwise90();
        assertEquals(270, r270.rotationDegrees());
        assertTrue(r270.swapsDimensions());

        VideoTransform r360 = r270.rotateClockwise90();
        assertEquals(0, r360.rotationDegrees());
        assertTrue(r360.isDefault());

        VideoTransform mirrored = t.toggleMirrored();
        assertTrue(mirrored.mirrored());
        assertFalse(mirrored.isDefault());
        assertTrue(mirrored.toggleMirrored().isDefault());

        VideoTransform zoom = t.withScaleMode(VideoTransform.ScaleMode.ZOOM);
        assertEquals(VideoTransform.ScaleMode.ZOOM, zoom.scaleMode());
        assertEquals(VideoTransform.ScaleMode.FILL, zoom.nextScaleMode().scaleMode());
        assertEquals(VideoTransform.ScaleMode.FIT, zoom.nextScaleMode().nextScaleMode().scaleMode());
        assertEquals(VideoTransform.DEFAULT, zoom.rotateClockwise90().toggleMirrored().reset());
    }

    @Test
    public void scaleModeFromNameFallsBackSafely() {
        assertEquals(VideoTransform.ScaleMode.FIT, VideoTransform.ScaleMode.fromName("fit"));
        assertEquals(VideoTransform.ScaleMode.ZOOM, VideoTransform.ScaleMode.fromName("ZOOM"));
        assertEquals(VideoTransform.ScaleMode.FILL, VideoTransform.ScaleMode.fromName("FILL"));
        assertEquals(VideoTransform.ScaleMode.FILL, VideoTransform.ScaleMode.fromName(null));
        assertEquals(VideoTransform.ScaleMode.FILL, VideoTransform.ScaleMode.fromName(""));
        assertEquals(VideoTransform.ScaleMode.FILL, VideoTransform.ScaleMode.fromName("unknown"));
    }

    @Test
    public void normalizeRotationHandlesNegativesAndMultiples() {
        assertEquals(0, VideoTransform.normalizeRotation(0));
        assertEquals(90, VideoTransform.normalizeRotation(90));
        assertEquals(270, VideoTransform.normalizeRotation(-90));
        assertEquals(180, VideoTransform.normalizeRotation(540));
        assertEquals(0, VideoTransform.normalizeRotation(360));
    }

    @Test
    public void defaultFillAtZeroRotationIsIdentity() {
        VideoTransform.MatrixParams p = VideoTransform.DEFAULT.computeMatrix(1600f, 900f, 1920f, 1080f, 1f, 0);
        assertTrue(p.isIdentity());
        assertEquals(0f, p.rotationDegrees(), EPS);
        assertEquals(1f, p.scaleX(), EPS);
        assertEquals(1f, p.scaleY(), EPS);
        assertEquals(800f, p.pivotX(), EPS);
        assertEquals(450f, p.pivotY(), EPS);
        assertEquals(1600f, p.targetWidth(), EPS);
        assertEquals(900f, p.targetHeight(), EPS);
    }

    @Test
    public void fitAndZoomPreserveAspectRatioWithoutDistortion() {
        // 16:9 video in 4:3 view (400 x 300)
        VideoTransform fit = new VideoTransform(VideoTransform.ScaleMode.FIT, 0, false);
        VideoTransform.MatrixParams fp = fit.computeMatrix(400f, 300f, 1920f, 1080f, 1f, 0);
        assertEquals(400f, fp.targetWidth(), EPS);
        assertEquals(225f, fp.targetHeight(), EPS);
        assertEquals(1.0f, fp.scaleX(), EPS);
        assertEquals(0.75f, fp.scaleY(), EPS);
        assertEquals(16f / 9f, fp.targetWidth() / fp.targetHeight(), EPS);

        VideoTransform zoom = new VideoTransform(VideoTransform.ScaleMode.ZOOM, 0, false);
        VideoTransform.MatrixParams zp = zoom.computeMatrix(400f, 300f, 1920f, 1080f, 1f, 0);
        assertEquals(300f * 16f / 9f, zp.targetWidth(), EPS);
        assertEquals(300f, zp.targetHeight(), EPS);
        assertEquals(4f / 3f, zp.scaleX(), EPS);
        assertEquals(1.0f, zp.scaleY(), EPS);
        assertEquals(16f / 9f, zp.targetWidth() / zp.targetHeight(), EPS);
    }

    @Test
    public void rotation90And270ScaleCorrectlyForFitZoomAndFill() {
        // 16:9 video rotated 90 deg inside a 1600x900 landscape view -> oriented video is 9:16
        VideoTransform fit90 = new VideoTransform(VideoTransform.ScaleMode.FIT, 90, false);
        VideoTransform.MatrixParams fp = fit90.computeMatrix(1600f, 900f, 1920f, 1080f, 1f, 0);
        assertEquals(90f, fp.rotationDegrees(), EPS);
        assertEquals(900f, fp.targetHeight(), EPS);
        assertEquals(506.25f, fp.targetWidth(), EPS);
        assertEquals(9f / 16f, fp.targetWidth() / fp.targetHeight(), EPS);
        assertEquals(506.25f / 900f, fp.scaleX(), EPS);
        assertEquals(900f / 1600f, fp.scaleY(), EPS);

        VideoTransform zoom90 = new VideoTransform(VideoTransform.ScaleMode.ZOOM, 90, false);
        VideoTransform.MatrixParams zp = zoom90.computeMatrix(1600f, 900f, 1920f, 1080f, 1f, 0);
        assertEquals(90f, zp.rotationDegrees(), EPS);
        assertEquals(1600f, zp.targetWidth(), EPS);
        assertEquals(1600f * 16f / 9f, zp.targetHeight(), EPS);
        assertEquals(9f / 16f, zp.targetWidth() / zp.targetHeight(), EPS);
        assertEquals(1600f / 900f, zp.scaleX(), EPS);
        assertEquals((1600f * 16f / 9f) / 1600f, zp.scaleY(), EPS);

        // 16:9 video rotated 270 deg inside a matching 9:16 portrait view (900x1600)
        VideoTransform fit270 = new VideoTransform(VideoTransform.ScaleMode.FIT, 270, false);
        VideoTransform.MatrixParams p270 = fit270.computeMatrix(900f, 1600f, 1920f, 1080f, 1f, 0);
        assertEquals(270f, p270.rotationDegrees(), EPS);
        assertEquals(900f, p270.targetWidth(), EPS);
        assertEquals(1600f, p270.targetHeight(), EPS);
        assertEquals(900f / 1600f, p270.scaleX(), EPS);
        assertEquals(1600f / 900f, p270.scaleY(), EPS);
    }

    @Test
    public void mirrorCombinesWithRotationAndScaleMode() {
        VideoTransform mirroredZoom90 = new VideoTransform(VideoTransform.ScaleMode.ZOOM, 90, true);
        VideoTransform.MatrixParams p = mirroredZoom90.computeMatrix(1600f, 900f, 1920f, 1080f, 1f, 0);
        assertEquals(90f, p.rotationDegrees(), EPS);
        assertTrue("Horizontal mirror must negate post-rotation scaleX", p.scaleX() < 0f);
        assertTrue("Vertical scale must stay positive", p.scaleY() > 0f);
        assertEquals(1600f / 900f, Math.abs(p.scaleX()), EPS);

        // Combine unapplied stream rotation (90) + user rotation (90) = 180
        VideoTransform.MatrixParams p180 = mirroredZoom90.computeMatrix(1600f, 900f, 1920f, 1080f, 1f, 90);
        assertEquals(180f, p180.rotationDegrees(), EPS);
        assertEquals(-1f, p180.scaleX(), EPS);
        assertEquals(1f, p180.scaleY(), EPS);
    }

    @Test
    public void orientedAspectRatioSwapsOnQuarterTurns() {
        VideoTransform normal = VideoTransform.DEFAULT;
        assertEquals(16f / 9f, normal.orientedAspectRatio(1920f, 1080f, 1f, 0, 0.2f, 5f), EPS);
        assertEquals(9f / 16f, normal.orientedAspectRatio(1920f, 1080f, 1f, 90, 0.2f, 5f), EPS);

        VideoTransform rot90 = normal.rotateClockwise90();
        assertEquals(9f / 16f, rot90.orientedAspectRatio(1920f, 1080f, 1f, 0, 0.2f, 5f), EPS);
        assertEquals(16f / 9f, rot90.orientedAspectRatio(1920f, 1080f, 1f, 90, 0.2f, 5f), EPS);
    }
}
