package com.local.multivideo.sniffer;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.assertEquals;

public class RefreshMatchTest {
    @Test public void onePageCanContainIndependentVideos() {
        List<String> hits = List.of("cdn/blue.mp4", "cdn/red.mp4");
        assertEquals(1, RefreshMatch.unique("cdn/red.mp4", hits));
        assertEquals(0, RefreshMatch.unique("cdn/blue.mp4", hits));
    }
    @Test public void missingOrAmbiguousClipCannotReplaceTheOriginal() {
        assertEquals(-1, RefreshMatch.unique("a", List.of("b")));
        assertEquals(-1, RefreshMatch.unique("a", List.of("a", "b", "a")));
        assertEquals(-1, RefreshMatch.unique("", List.of("")));
    }
}
