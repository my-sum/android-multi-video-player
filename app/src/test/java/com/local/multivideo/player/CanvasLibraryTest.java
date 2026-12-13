package com.local.multivideo.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public final class CanvasLibraryTest {

    @Test
    public void emptySessionOverridesLegacyLastSnapshot() {
        String legacy = "[{\"source\":{\"uri\":\"https://example.com/1.mp4\"}}]";
        assertEquals("[]", CanvasLibrary.resolveSessionJson("[]", legacy));
    }

    @Test
    public void explicitSessionTakesPrecedenceOverLegacyLastSnapshot() {
        String current = "[{\"source\":{\"uri\":\"https://example.com/2.mp4\"}}]";
        String legacy = "[{\"source\":{\"uri\":\"https://example.com/1.mp4\"}},"
                + "{\"source\":{\"uri\":\"https://example.com/2.mp4\"}}]";
        assertEquals(current, CanvasLibrary.resolveSessionJson(current, legacy));
    }

    @Test
    public void missingSessionFallsBackToLegacyLastSnapshotOrNull() {
        String legacy = "[{\"source\":{\"uri\":\"https://example.com/1.mp4\"}}]";
        assertEquals(legacy, CanvasLibrary.resolveSessionJson(null, legacy));
        assertNull(CanvasLibrary.resolveSessionJson(null, null));
    }

    @Test
    public void visibleLibraryKeysFiltersUnexpectedEntriesAndSorts() {
        List<String> keys = CanvasLibrary.visibleLibraryKeys(
                Arrays.asList("user:beta", "unknown_meta", "last", null, "user:alpha"));
        assertEquals(List.of("last", "user:alpha", "user:beta"), keys);
    }
}
