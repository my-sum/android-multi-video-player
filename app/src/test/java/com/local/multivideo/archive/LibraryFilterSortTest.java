package com.local.multivideo.archive;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.List;

public final class LibraryFilterSortTest {

    private List<LibraryFilterSort.ItemMeta<String>> sampleItems() {
        return List.of(
                new LibraryFilterSort.ItemMeta<>(
                        "v1", "Beta 舞蹈 4K", "舞蹈", "HLS", "alpha.tv",
                        false, true, false, 0.45, 120_000L, 1000L, 4.5),
                new LibraryFilterSort.ItemMeta<>(
                        "v2", "Alpha 纪录片", "自然", "MP4", "beta.org",
                        false, false, true, 1.0, 600_000L, 3000L, 9.2),
                new LibraryFilterSort.ItemMeta<>(
                        "v3", "Gamma 本地剪辑", "本地", "本地", "",
                        true, false, false, 0.15, 1_200_000L, 2000L, 1.0),
                new LibraryFilterSort.ItemMeta<>(
                        "v4", "Delta 航拍", "航拍", "HLS", "alpha.tv",
                        false, true, false, 0.0, 0L, 4000L, 7.8)
        );
    }

    @Test
    public void filtersStackCorrectlyAcrossAllDimensions() {
        List<LibraryFilterSort.ItemMeta<String>> items = sampleItems();

        // Cached only
        LibraryFilterSort.FilterState cached = LibraryFilterSort.FilterState.defaults().withCachedOnly(true);
        assertEquals(List.of("v4", "v1"), LibraryFilterSort.apply(items, cached, ""));

        // Unwatched only (excludes finished v2)
        LibraryFilterSort.FilterState unwatched = LibraryFilterSort.FilterState.defaults().withUnwatchedOnly(true);
        assertEquals(List.of("v4", "v3", "v1"), LibraryFilterSort.apply(items, unwatched, ""));

        // Duration buckets (unknown duration v4 excluded when a specific bucket is chosen)
        assertEquals(List.of("v1"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withDurationBucket(LibraryFilterSort.DurationBucket.SHORT), ""));
        assertEquals(List.of("v2"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withDurationBucket(LibraryFilterSort.DurationBucket.MEDIUM), ""));
        assertEquals(List.of("v3"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withDurationBucket(LibraryFilterSort.DurationBucket.LONG), ""));

        // Format filter
        assertEquals(List.of("v4", "v1"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withFormatFilter(LibraryFilterSort.FormatFilter.HLS), ""));
        assertEquals(List.of("v2"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withFormatFilter(LibraryFilterSort.FormatFilter.MP4), ""));
        assertEquals(List.of("v3"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withFormatFilter(LibraryFilterSort.FormatFilter.LOCAL), ""));

        // Domain filter + cached + search query stacked together
        LibraryFilterSort.FilterState stacked = LibraryFilterSort.FilterState.defaults()
                .withCachedOnly(true)
                .withDomainFilter("alpha.tv")
                .withFormatFilter(LibraryFilterSort.FormatFilter.HLS);
        assertEquals(List.of("v1"), LibraryFilterSort.apply(items, stacked, "舞蹈"));
    }

    @Test
    public void allSortOrdersProduceExpectedSequence() {
        List<LibraryFilterSort.ItemMeta<String>> items = sampleItems();

        // NEWEST (default): addedAt DESC -> v4 (4000), v2 (3000), v3 (2000), v1 (1000)
        assertEquals(List.of("v4", "v2", "v3", "v1"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults(), ""));

        // INTEREST_SCORE: v2 (9.2), v4 (7.8), v1 (4.5), v3 (1.0)
        assertEquals(List.of("v2", "v4", "v1", "v3"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withSortOrder(LibraryFilterSort.SortOrder.INTEREST_SCORE), ""));

        // DURATION_DESC: v3 (1200s), v2 (600s), v1 (120s), v4 (0s)
        assertEquals(List.of("v3", "v2", "v1", "v4"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withSortOrder(LibraryFilterSort.SortOrder.DURATION_DESC), ""));

        // TITLE_ASC: Alpha (v2), Beta (v1), Delta (v4), Gamma (v3)
        assertEquals(List.of("v2", "v1", "v4", "v3"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withSortOrder(LibraryFilterSort.SortOrder.TITLE_ASC), ""));

        // WATCH_PROGRESS: v2 (1.0), v1 (0.45), v3 (0.15), v4 (0.0)
        assertEquals(List.of("v2", "v1", "v3", "v4"), LibraryFilterSort.apply(items,
                LibraryFilterSort.FilterState.defaults().withSortOrder(LibraryFilterSort.SortOrder.WATCH_PROGRESS), ""));
    }

    @Test
    public void extractTopDomainsOrdersByFrequencyDescending() {
        List<LibraryFilterSort.DomainCount> domains = LibraryFilterSort.extractTopDomains(sampleItems(), 5);
        assertEquals(2, domains.size());
        assertEquals("alpha.tv", domains.get(0).domain);
        assertEquals(2, domains.get(0).count);
        assertEquals("beta.org", domains.get(1).domain);
        assertEquals(1, domains.get(1).count);
    }
}
