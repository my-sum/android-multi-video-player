package com.local.multivideo.archive;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.List;

public final class VideoCategoryTest {
    @Test public void manualScanDoesNotReenableAutoArchive() {
        VideoCategory category = new VideoCategory("id", "风景", List.of("4K", "航拍"), false, 0, 1, 1);
        assertNull(category.findMatchingKeyword("航拍风景"));
        assertEquals("航拍", category.matchTitle("海边航拍"));
        assertEquals("4K", category.matchTitle("4k video"));
        assertNull(category.matchTitle(null));
        assertNull(category.matchTitle("无关视频"));
        assertNull(category.findMatchingKeyword("海边航拍"));
    }

    @Test public void bothScansUseNameWhenNoKeywordsAreSet() {
        VideoCategory category = new VideoCategory("id", "风景", List.of(), true, 0, 1, 1);
        assertEquals("风景", category.findMatchingKeyword("湖边风景"));
        assertEquals("风景", category.matchTitle("山间风景"));
    }
}
