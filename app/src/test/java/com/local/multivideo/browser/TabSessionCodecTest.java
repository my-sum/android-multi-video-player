package com.local.multivideo.browser;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class TabSessionCodecTest {

    @Test
    public void roundTripPreservesNormalTabsTitleEscapingAndActiveIndex() {
        List<TabSessionCodec.TabRecord> input = List.of(
                new TabSessionCodec.TabRecord("https://example.com/a?x=1&y=2", "Example \"A\" \\ Line\n1", false, false),
                new TabSessionCodec.TabRecord("http://video.test/watch/42", "中文标题 · 4K", true, false)
        );
        String json = TabSessionCodec.encode(input, 1);
        TabSessionCodec.TabSession decoded = TabSessionCodec.decode(json);

        assertEquals(2, decoded.tabs.size());
        assertEquals(1, decoded.activeIndex);

        assertEquals("https://example.com/a?x=1&y=2", decoded.tabs.get(0).url);
        assertEquals("Example \"A\" \\ Line\n1", decoded.tabs.get(0).title);
        assertFalse(decoded.tabs.get(0).desktopMode);
        assertFalse(decoded.tabs.get(0).incognito);

        assertEquals("http://video.test/watch/42", decoded.tabs.get(1).url);
        assertEquals("中文标题 · 4K", decoded.tabs.get(1).title);
        assertTrue(decoded.tabs.get(1).desktopMode);
        assertFalse(decoded.tabs.get(1).incognito);
    }

    @Test
    public void filtersOutIncognitoAndInvalidUrlsAndRemapsActiveIndex() {
        List<TabSessionCodec.TabRecord> input = List.of(
                new TabSessionCodec.TabRecord("https://secret.example/1", "Secret", false, true),
                new TabSessionCodec.TabRecord("about:blank", "Blank", false, false),
                new TabSessionCodec.TabRecord("", "Home", false, false),
                new TabSessionCodec.TabRecord("javascript:alert(1)", "JS", false, false),
                new TabSessionCodec.TabRecord("https://normal-1.example", "Normal 1", false, false),
                new TabSessionCodec.TabRecord("https://secret.example/2", "Secret 2", true, true),
                new TabSessionCodec.TabRecord("https://normal-2.example", "Normal 2", true, false)
        );

        String json = TabSessionCodec.encode(input, 6);
        assertFalse(json.contains("secret.example"));
        assertFalse(json.contains("about:blank"));
        assertFalse(json.contains("javascript:"));

        TabSessionCodec.TabSession decoded = TabSessionCodec.decode(json);
        assertEquals(2, decoded.tabs.size());
        assertEquals(1, decoded.activeIndex);
        assertEquals("https://normal-1.example", decoded.tabs.get(0).url);
        assertEquals("https://normal-2.example", decoded.tabs.get(1).url);
        assertTrue(decoded.tabs.get(1).desktopMode);
    }

    @Test
    public void decodeFiltersManualIncognitoEntriesAndClampsOutOfBoundsActiveIndex() {
        String rawHigh = "{\"version\":1,\"activeIndex\":99,\"tabs\":["
                + "{\"url\":\"https://a.example\",\"title\":\"A\",\"desktop\":false,\"incognito\":false},"
                + "{\"url\":\"https://secret.example\",\"title\":\"S\",\"desktop\":false,\"incognito\":true},"
                + "{\"url\":\"https://b.example\",\"title\":\"B\",\"desktop\":true}"
                + "]}";
        TabSessionCodec.TabSession high = TabSessionCodec.decode(rawHigh);
        assertEquals(2, high.tabs.size());
        assertEquals(1, high.activeIndex);
        assertEquals("https://a.example", high.tabs.get(0).url);
        assertEquals("https://b.example", high.tabs.get(1).url);

        String rawNegative = "{\"version\":1,\"activeIndex\":-5,\"tabs\":["
                + "{\"url\":\"https://a.example\",\"title\":\"A\",\"desktop\":false},"
                + "{\"url\":\"https://b.example\",\"title\":\"B\",\"desktop\":false}"
                + "]}";
        TabSessionCodec.TabSession neg = TabSessionCodec.decode(rawNegative);
        assertEquals(2, neg.tabs.size());
        assertEquals(0, neg.activeIndex);
    }

    @Test
    public void handlesEmptyNullAndMalformedInputsSafely() {
        String emptyJson = TabSessionCodec.encode(Collections.emptyList(), 0);
        TabSessionCodec.TabSession emptyDecoded = TabSessionCodec.decode(emptyJson);
        assertTrue(emptyDecoded.tabs.isEmpty());
        assertEquals(-1, emptyDecoded.activeIndex);

        TabSessionCodec.TabSession onlyIncognito = TabSessionCodec.decode(
                TabSessionCodec.encode(List.of(
                        new TabSessionCodec.TabRecord("https://private.example", "P", false, true)
                ), 0));
        assertTrue(onlyIncognito.tabs.isEmpty());
        assertEquals(-1, onlyIncognito.activeIndex);

        assertTrue(TabSessionCodec.decode(null).tabs.isEmpty());
        assertEquals(-1, TabSessionCodec.decode(null).activeIndex);
        assertTrue(TabSessionCodec.decode("").tabs.isEmpty());
        assertTrue(TabSessionCodec.decode("{not-json").tabs.isEmpty());
        assertTrue(TabSessionCodec.decode("[]").tabs.isEmpty());
        assertTrue(TabSessionCodec.decode("{\"tabs\":\"oops\"}").tabs.isEmpty());
    }

    @Test
    public void capsSavedTabsAtMaxLimitWhileKeepingActiveTab() {
        List<TabSessionCodec.TabRecord> many = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            many.add(new TabSessionCodec.TabRecord("https://site-" + i + ".example", "Site " + i, i % 2 == 0, false));
        }

        // Active tab beyond cap (index 20) must be preserved within the 16-tab window
        String json = TabSessionCodec.encode(many, 20);
        TabSessionCodec.TabSession decoded = TabSessionCodec.decode(json);

        assertEquals(TabSessionCodec.MAX_SAVED_TABS, decoded.tabs.size());
        assertEquals(TabSessionCodec.MAX_SAVED_TABS - 1, decoded.activeIndex);
        assertEquals("https://site-20.example", decoded.tabs.get(decoded.activeIndex).url);
        assertEquals("https://site-5.example", decoded.tabs.get(0).url);
    }
}
