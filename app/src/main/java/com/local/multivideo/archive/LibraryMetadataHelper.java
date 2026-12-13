package com.local.multivideo.archive;

import android.content.Context;
import android.content.SharedPreferences;

import com.local.multivideo.cache.VideoCacheEntry;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.UrlNormalizer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Batch metadata loader for library filtering &amp; sorting.
 *
 * <p>Reads offline cache status ({@link VideoCacheStore}), watch progress/duration from
 * {@code watch_history} SharedPreferences, and probed video durations from
 * {@code video_thumbs/*.txt} in a single background pass to eliminate N+1 SQLite/disk queries.
 */
public final class LibraryMetadataHelper {
    private static final String WATCH_PREFS_NAME = "watch_history";
    private static final String WATCH_KEY_ITEMS = "items";
    private static final String DISK_THUMB_DIR = "video_thumbs";

    public static final class WatchProgress {
        public final long positionMs;
        public final long durationMs;
        public final boolean done;

        public WatchProgress(long positionMs, long durationMs, boolean done) {
            this.positionMs = Math.max(0L, positionMs);
            this.durationMs = Math.max(0L, durationMs);
            this.done = done;
        }

        public boolean isFinished() {
            return done || (durationMs > 0L && positionMs >= durationMs - Math.min(1000L, durationMs / 20L));
        }

        public double progressRatio() {
            if (isFinished()) {
                return 1.0;
            }
            if (durationMs <= 0L) {
                return 0.0;
            }
            return Math.max(0.0, Math.min(1.0, (double) positionMs / (double) durationMs));
        }
    }

    public static final class Snapshot {
        public final Set<String> readyCacheKeys;
        public final Map<String, VideoCacheEntry> cacheEntriesByKey;
        public final Map<String, WatchProgress> watchByKey;
        public final File thumbDir;
        private final Map<String, Long> diskDurationCache = new HashMap<>();

        Snapshot(Set<String> readyCacheKeys,
                 Map<String, VideoCacheEntry> cacheEntriesByKey,
                 Map<String, WatchProgress> watchByKey,
                 File thumbDir) {
            this.readyCacheKeys = readyCacheKeys;
            this.cacheEntriesByKey = cacheEntriesByKey;
            this.watchByKey = watchByKey;
            this.thumbDir = thumbDir;
        }

        public VideoCacheEntry cacheEntryFor(VideoSource source) {
            if (source == null || source.uri == null || !source.isNetwork()) {
                return null;
            }
            String key = VideoCacheKey.keyFor(source);
            if (!key.isEmpty()) {
                VideoCacheEntry entry = cacheEntriesByKey.get(key);
                if (entry != null) {
                    return entry;
                }
            }
            return null;
        }

        public boolean isCachedReady(VideoSource source) {
            if (source == null || source.uri == null || !source.isNetwork()) {
                return false;
            }
            String key = VideoCacheKey.keyFor(source);
            return !key.isEmpty() && readyCacheKeys.contains(key);
        }

        public WatchProgress watchProgressFor(VideoSource source) {
            if (source == null || source.uri == null) {
                return null;
            }
            String watchKey = watchKeyOf(source);
            return watchKey.isEmpty() ? null : watchByKey.get(watchKey);
        }

        public long knownDurationMs(VideoSource source) {
            if (source == null || source.uri == null) {
                return 0L;
            }
            WatchProgress wp = watchProgressFor(source);
            if (wp != null && wp.durationMs > 0L) {
                return wp.durationMs;
            }
            String cacheKey = VideoCacheKey.keyFor(source);
            if (cacheKey.isEmpty() || thumbDir == null) {
                return 0L;
            }
            Long cached = diskDurationCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            long probed = readThumbDurationMs(thumbDir, cacheKey);
            diskDurationCache.put(cacheKey, probed);
            return probed;
        }
    }

    private LibraryMetadataHelper() {}

    /**
     * Loads cache entries, ready cache keys, and watch history in batch. Call on a background thread.
     */
    public static Snapshot loadSnapshot(Context context, boolean includeAllCacheEntries) {
        Context app = context.getApplicationContext();
        VideoCacheStore cacheStore = VideoCacheStore.get(app);
        Set<String> readyKeys = cacheStore.getReadyCacheKeys();
        Map<String, VideoCacheEntry> allEntries = includeAllCacheEntries
                ? cacheStore.getAllEntriesByKey()
                : Collections.emptyMap();
        Map<String, WatchProgress> watchMap = loadWatchHistory(app);
        File thumbDir = new File(app.getCacheDir(), DISK_THUMB_DIR);
        return new Snapshot(readyKeys, allEntries, watchMap, thumbDir);
    }

    public static Map<String, WatchProgress> loadWatchHistory(Context context) {
        if (context == null) {
            return Collections.emptyMap();
        }
        SharedPreferences prefs = context.getSharedPreferences(WATCH_PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(WATCH_KEY_ITEMS, "[]");
        if (raw == null || raw.isBlank() || "[]".equals(raw)) {
            return Collections.emptyMap();
        }
        Map<String, WatchProgress> map = new HashMap<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String key = item.optString("key", "");
                if (key.isEmpty()) {
                    continue;
                }
                map.put(key, new WatchProgress(
                        item.optLong("position", 0L),
                        item.optLong("duration", 0L),
                        item.optBoolean("done", false)));
            }
        } catch (JSONException ignored) {
        }
        return map;
    }

    /**
     * Reads known duration for a single source from local thumbnail metadata if present.
     */
    public static long readKnownDurationMs(Context context, VideoSource source) {
        if (context == null || source == null || source.uri == null) {
            return 0L;
        }
        String cacheKey = VideoCacheKey.keyFor(source);
        if (cacheKey.isEmpty()) {
            return 0L;
        }
        return readThumbDurationMs(new File(context.getApplicationContext().getCacheDir(), DISK_THUMB_DIR), cacheKey);
    }

    public static String watchKeyOf(VideoSource source) {
        if (source == null || source.uri == null) {
            return "";
        }
        return source.isNetwork()
                ? UrlNormalizer.normalizeMediaFingerprint(source.uri.toString())
                : source.uri.toString();
    }

    public static String effectiveHost(VideoSource source) {
        if (source == null || source.uri == null || !source.isNetwork()) {
            return "";
        }
        String pageHost = RuleMatcher.extractHost(source.pageUrl);
        if (!pageHost.isEmpty()) {
            return pageHost;
        }
        return RuleMatcher.extractHost(source.uri.toString());
    }

    private static long readThumbDurationMs(File thumbDir, String cacheKey) {
        if (thumbDir == null || !thumbDir.isDirectory() || cacheKey == null || cacheKey.isEmpty()) {
            return 0L;
        }
        File meta = new File(thumbDir, cacheKey + ".txt");
        if (!meta.isFile() || meta.length() <= 0L) {
            return 0L;
        }
        byte[] buf = new byte[(int) Math.min(meta.length(), 128L)];
        try (FileInputStream fis = new FileInputStream(meta)) {
            int read = fis.read(buf);
            if (read <= 0) {
                return 0L;
            }
            String text = new String(buf, 0, read, StandardCharsets.UTF_8);
            int nl = text.indexOf('\n');
            String firstLine = (nl >= 0 ? text.substring(0, nl) : text).trim();
            long val = Long.parseLong(firstLine);
            return Math.max(0L, val);
        } catch (IOException | NumberFormatException ignored) {
            return 0L;
        }
    }
}
