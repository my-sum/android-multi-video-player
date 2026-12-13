package com.local.multivideo.archive;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java multi-dimensional library filter, sorter, and top-domain extractor shared by
 * {@link CategoryArchiveView} and {@code DiscoverySettingsView}.
 */
public final class LibraryFilterSort {
    public enum DurationBucket {
        ALL,
        SHORT,   // 0 < duration < 3 min (180s)
        MEDIUM,  // 3 min <= duration <= 15 min (180s..900s)
        LONG     // duration > 15 min (900s)
    }

    public enum FormatFilter {
        ALL,
        HLS,
        MP4,
        LOCAL
    }

    public enum SortOrder {
        NEWEST,
        INTEREST_SCORE,
        DURATION_DESC,
        TITLE_ASC,
        WATCH_PROGRESS
    }

    public static final class FilterState {
        public final boolean cachedOnly;
        public final boolean unwatchedOnly;
        public final DurationBucket durationBucket;
        public final FormatFilter formatFilter;
        public final String domainFilter;
        public final SortOrder sortOrder;

        public FilterState(boolean cachedOnly, boolean unwatchedOnly,
                           DurationBucket durationBucket, FormatFilter formatFilter,
                           String domainFilter, SortOrder sortOrder) {
            this.cachedOnly = cachedOnly;
            this.unwatchedOnly = unwatchedOnly;
            this.durationBucket = durationBucket == null ? DurationBucket.ALL : durationBucket;
            this.formatFilter = formatFilter == null ? FormatFilter.ALL : formatFilter;
            this.domainFilter = domainFilter == null ? "" : domainFilter.trim().toLowerCase(Locale.ROOT);
            this.sortOrder = sortOrder == null ? SortOrder.NEWEST : sortOrder;
        }

        public static FilterState defaults() {
            return new FilterState(false, false, DurationBucket.ALL, FormatFilter.ALL, "", SortOrder.NEWEST);
        }

        public boolean hasActiveFilters() {
            return cachedOnly
                    || unwatchedOnly
                    || durationBucket != DurationBucket.ALL
                    || formatFilter != FormatFilter.ALL
                    || !domainFilter.isEmpty();
        }

        public boolean isDefault() {
            return !hasActiveFilters() && sortOrder == SortOrder.NEWEST;
        }

        public FilterState withCachedOnly(boolean value) {
            return new FilterState(value, unwatchedOnly, durationBucket, formatFilter, domainFilter, sortOrder);
        }

        public FilterState withUnwatchedOnly(boolean value) {
            return new FilterState(cachedOnly, value, durationBucket, formatFilter, domainFilter, sortOrder);
        }

        public FilterState withDurationBucket(DurationBucket value) {
            return new FilterState(cachedOnly, unwatchedOnly, value, formatFilter, domainFilter, sortOrder);
        }

        public FilterState withFormatFilter(FormatFilter value) {
            return new FilterState(cachedOnly, unwatchedOnly, durationBucket, value, domainFilter, sortOrder);
        }

        public FilterState withDomainFilter(String value) {
            return new FilterState(cachedOnly, unwatchedOnly, durationBucket, formatFilter, value, sortOrder);
        }

        public FilterState withSortOrder(SortOrder value) {
            return new FilterState(cachedOnly, unwatchedOnly, durationBucket, formatFilter, domainFilter, value);
        }
    }

    public static final class ItemMeta<T> {
        public final T payload;
        public final String title;
        public final String searchableExtra;
        public final String formatBadge;
        public final String host;
        public final boolean localFile;
        public final boolean cachedReady;
        public final boolean watchFinished;
        public final double watchProgressRatio; // 0.0 .. 1.0
        public final long durationMs;           // <= 0 if unknown
        public final long addedAt;
        public final double interestScore;

        public ItemMeta(T payload, String title, String searchableExtra, String formatBadge,
                        String host, boolean localFile, boolean cachedReady,
                        boolean watchFinished, double watchProgressRatio,
                        long durationMs, long addedAt, double interestScore) {
            this.payload = payload;
            this.title = title == null ? "" : title;
            this.searchableExtra = searchableExtra == null ? "" : searchableExtra;
            this.formatBadge = formatBadge == null ? "" : formatBadge;
            this.host = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
            this.localFile = localFile;
            this.cachedReady = cachedReady;
            this.watchFinished = watchFinished;
            this.watchProgressRatio = Math.max(0.0, Math.min(1.0, watchProgressRatio));
            this.durationMs = Math.max(0L, durationMs);
            this.addedAt = addedAt;
            this.interestScore = interestScore;
        }
    }

    public static final class DomainCount {
        public final String domain;
        public final int count;

        public DomainCount(String domain, int count) {
            this.domain = domain;
            this.count = count;
        }
    }

    private static final long THREE_MINUTES_MS = 3L * 60L * 1000L;
    private static final long FIFTEEN_MINUTES_MS = 15L * 60L * 1000L;

    private LibraryFilterSort() {}

    /**
     * Filters and sorts items according to {@code state} and optional free-text {@code searchQuery}.
     */
    public static <T> List<T> apply(List<ItemMeta<T>> items, FilterState state, String searchQuery) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        FilterState effective = state == null ? FilterState.defaults() : state;
        String lowerQuery = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);

        List<ItemMeta<T>> matched = new ArrayList<>(items.size());
        for (ItemMeta<T> item : items) {
            if (item == null) {
                continue;
            }
            if (!matchesQuery(item, lowerQuery)) {
                continue;
            }
            if (effective.cachedOnly && !item.cachedReady) {
                continue;
            }
            if (effective.unwatchedOnly && item.watchFinished) {
                continue;
            }
            if (!matchesDuration(item.durationMs, effective.durationBucket)) {
                continue;
            }
            if (!matchesFormat(item, effective.formatFilter)) {
                continue;
            }
            if (!effective.domainFilter.isEmpty()
                    && !RuleMatcher.hostMatchesDomain(item.host, effective.domainFilter)) {
                continue;
            }
            matched.add(item);
        }

        sortItems(matched, effective.sortOrder);

        List<T> result = new ArrayList<>(matched.size());
        for (ItemMeta<T> item : matched) {
            result.add(item.payload);
        }
        return result;
    }

    /**
     * Extracts the top occurring source domains from {@code items}, ordered by frequency descending.
     */
    public static <T> List<DomainCount> extractTopDomains(List<ItemMeta<T>> items, int limit) {
        if (items == null || items.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ItemMeta<T> item : items) {
            if (item == null || item.host.isEmpty()) {
                continue;
            }
            counts.put(item.host, counts.getOrDefault(item.host, 0) + 1);
        }
        if (counts.isEmpty()) {
            return Collections.emptyList();
        }
        List<DomainCount> sorted = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            sorted.add(new DomainCount(entry.getKey(), entry.getValue()));
        }
        sorted.sort((a, b) -> {
            int cmp = Integer.compare(b.count, a.count);
            return cmp != 0 ? cmp : a.domain.compareToIgnoreCase(b.domain);
        });
        if (sorted.size() > limit) {
            return Collections.unmodifiableList(sorted.subList(0, limit));
        }
        return Collections.unmodifiableList(sorted);
    }

    public static boolean matchesDuration(long durationMs, DurationBucket bucket) {
        if (bucket == null || bucket == DurationBucket.ALL) {
            return true;
        }
        if (durationMs <= 0L) {
            return false;
        }
        return switch (bucket) {
            case SHORT -> durationMs < THREE_MINUTES_MS;
            case MEDIUM -> durationMs >= THREE_MINUTES_MS && durationMs <= FIFTEEN_MINUTES_MS;
            case LONG -> durationMs > FIFTEEN_MINUTES_MS;
            case ALL -> true;
        };
    }

    public static boolean matchesFormat(ItemMeta<?> item, FormatFilter formatFilter) {
        if (formatFilter == null || formatFilter == FormatFilter.ALL) {
            return true;
        }
        String badge = item.formatBadge.toUpperCase(Locale.ROOT);
        return switch (formatFilter) {
            case HLS -> "HLS".equals(badge);
            case MP4 -> "MP4".equals(badge);
            case LOCAL -> item.localFile || "本地".equals(item.formatBadge);
            case ALL -> true;
        };
    }

    private static boolean matchesQuery(ItemMeta<?> item, String lowerQuery) {
        if (lowerQuery.isEmpty()) {
            return true;
        }
        return item.title.toLowerCase(Locale.ROOT).contains(lowerQuery)
                || item.host.contains(lowerQuery)
                || item.searchableExtra.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    private static <T> void sortItems(List<ItemMeta<T>> list, SortOrder order) {
        if (list.size() <= 1) {
            return;
        }
        SortOrder effective = order == null ? SortOrder.NEWEST : order;
        Collator collator = effective == SortOrder.TITLE_ASC ? Collator.getInstance(Locale.CHINA) : null;
        if (collator != null) {
            collator.setStrength(Collator.PRIMARY);
        }

        Comparator<ItemMeta<T>> comparator = switch (effective) {
            case NEWEST -> (a, b) -> Long.compare(b.addedAt, a.addedAt);
            case INTEREST_SCORE -> (a, b) -> {
                int cmp = Double.compare(b.interestScore, a.interestScore);
                return cmp != 0 ? cmp : Long.compare(b.addedAt, a.addedAt);
            };
            case DURATION_DESC -> (a, b) -> {
                int cmp = Long.compare(b.durationMs, a.durationMs);
                return cmp != 0 ? cmp : Long.compare(b.addedAt, a.addedAt);
            };
            case TITLE_ASC -> (a, b) -> {
                int cmp = collator.compare(a.title, b.title);
                return cmp != 0 ? cmp : Long.compare(b.addedAt, a.addedAt);
            };
            case WATCH_PROGRESS -> (a, b) -> {
                int cmp = Double.compare(b.watchProgressRatio, a.watchProgressRatio);
                return cmp != 0 ? cmp : Long.compare(b.addedAt, a.addedAt);
            };
        };
        list.sort(comparator);
    }
}
