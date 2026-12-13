package com.local.multivideo.discovery;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Persists user-configured discovery seeds ("母网页" + per-seed preferences).
 */
public final class DiscoveryConfigStore {
    public interface Listener {
        void onDiscoveryConfigChanged();
    }

    /**
     * User-configurable background discovery trigger & budget settings.
     */
    public static final class DiscoverySettings {
        public static final boolean DEFAULT_AUTO_REFILL = true;
        public static final int DEFAULT_LOW_WATERMARK = 10;
        public static final int DEFAULT_MAX_UNWATCHED_POOL = 30;
        public static final int DEFAULT_VIDEOS_PER_RUN = 5;
        public static final int DEFAULT_MAX_PAGES_PER_RUN = 25;
        public static final int DEFAULT_MAX_SNIFFS_PER_RUN = 10;
        public static final long DEFAULT_REQUEST_DELAY_MS = 1_500L;
        public static final long DEFAULT_CATEGORY_COOLDOWN_MS = 6L * 60L * 60L * 1000L;

        public final boolean autoRefillEnabled;
        public final int lowWatermark;
        public final int maxUnwatchedPool;
        public final int videosPerRun;
        public final int maxPagesPerRun;
        public final int maxSniffsPerRun;
        public final long requestDelayMs;
        public final long categoryRevisitCooldownMs;

        public DiscoverySettings(boolean autoRefillEnabled, int lowWatermark, int maxUnwatchedPool,
                                 int videosPerRun, int maxPagesPerRun, int maxSniffsPerRun,
                                 long requestDelayMs, long categoryRevisitCooldownMs) {
            this.autoRefillEnabled = autoRefillEnabled;
            this.lowWatermark = clampInt(lowWatermark, 1, 50);
            this.maxUnwatchedPool = clampInt(Math.max(maxUnwatchedPool, this.lowWatermark), 5, 100);
            this.videosPerRun = clampInt(videosPerRun, 1, 15);
            this.maxPagesPerRun = clampInt(maxPagesPerRun, 5, 80);
            this.maxSniffsPerRun = clampInt(maxSniffsPerRun, 2, 30);
            this.requestDelayMs = Math.max(500L, Math.min(10_000L, requestDelayMs));
            this.categoryRevisitCooldownMs = Math.max(15L * 60L * 1000L, categoryRevisitCooldownMs);
        }

        public static DiscoverySettings defaults() {
            return new DiscoverySettings(
                    DEFAULT_AUTO_REFILL,
                    DEFAULT_LOW_WATERMARK,
                    DEFAULT_MAX_UNWATCHED_POOL,
                    DEFAULT_VIDEOS_PER_RUN,
                    DEFAULT_MAX_PAGES_PER_RUN,
                    DEFAULT_MAX_SNIFFS_PER_RUN,
                    DEFAULT_REQUEST_DELAY_MS,
                    DEFAULT_CATEGORY_COOLDOWN_MS);
        }

        public DiscoverySettings withAutoRefill(boolean enabled) {
            return new DiscoverySettings(enabled, lowWatermark, maxUnwatchedPool,
                    videosPerRun, maxPagesPerRun, maxSniffsPerRun, requestDelayMs, categoryRevisitCooldownMs);
        }

        public DiscoverySettings withLowWatermark(int newLowWatermark) {
            return new DiscoverySettings(autoRefillEnabled, newLowWatermark,
                    Math.max(maxUnwatchedPool, newLowWatermark),
                    videosPerRun, maxPagesPerRun, maxSniffsPerRun, requestDelayMs, categoryRevisitCooldownMs);
        }

        public DiscoverySettings withVideosPerRun(int newVideosPerRun) {
            return new DiscoverySettings(autoRefillEnabled, lowWatermark, maxUnwatchedPool,
                    newVideosPerRun, maxPagesPerRun, maxSniffsPerRun, requestDelayMs, categoryRevisitCooldownMs);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("autoRefillEnabled", autoRefillEnabled);
            obj.put("lowWatermark", lowWatermark);
            obj.put("maxUnwatchedPool", maxUnwatchedPool);
            obj.put("videosPerRun", videosPerRun);
            obj.put("maxPagesPerRun", maxPagesPerRun);
            obj.put("maxSniffsPerRun", maxSniffsPerRun);
            obj.put("requestDelayMs", requestDelayMs);
            obj.put("categoryRevisitCooldownMs", categoryRevisitCooldownMs);
            return obj;
        }

        public static DiscoverySettings fromJson(JSONObject obj) {
            if (obj == null) {
                return defaults();
            }
            return new DiscoverySettings(
                    obj.optBoolean("autoRefillEnabled", DEFAULT_AUTO_REFILL),
                    obj.optInt("lowWatermark", DEFAULT_LOW_WATERMARK),
                    obj.optInt("maxUnwatchedPool", DEFAULT_MAX_UNWATCHED_POOL),
                    obj.optInt("videosPerRun", DEFAULT_VIDEOS_PER_RUN),
                    obj.optInt("maxPagesPerRun", DEFAULT_MAX_PAGES_PER_RUN),
                    obj.optInt("maxSniffsPerRun", DEFAULT_MAX_SNIFFS_PER_RUN),
                    obj.optLong("requestDelayMs", DEFAULT_REQUEST_DELAY_MS),
                    obj.optLong("categoryRevisitCooldownMs", DEFAULT_CATEGORY_COOLDOWN_MS));
        }

        private static int clampInt(int value, int min, int max) {
            return Math.max(min, Math.min(max, value));
        }
    }

    private static final String PREFS_NAME = "discovery_config";
    private static final String KEY_SEEDS = "seeds_v1";
    private static final String KEY_SETTINGS = "settings_v1";

    private static volatile DiscoveryConfigStore instance;

    private final SharedPreferences prefs;
    private final DiscoveryStore discovery;
    private final List<DiscoverySeed> seeds = new ArrayList<>();
    private DiscoverySettings settings = DiscoverySettings.defaults();
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();

    private DiscoveryConfigStore(Context appContext) {
        this.discovery = DiscoveryStore.get(appContext);
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        load();
    }

    public static DiscoveryConfigStore get(Context context) {
        if (instance == null) {
            synchronized (DiscoveryConfigStore.class) {
                if (instance == null) {
                    instance = new DiscoveryConfigStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public synchronized List<DiscoverySeed> getAll() {
        return Collections.unmodifiableList(new ArrayList<>(seeds));
    }

    public synchronized List<DiscoverySeed> getEnabled() {
        List<DiscoverySeed> active = new ArrayList<>();
        for (DiscoverySeed seed : seeds) {
            if (seed.enabled) {
                active.add(seed);
            }
        }
        return Collections.unmodifiableList(active);
    }

    public synchronized DiscoverySettings getSettings() {
        return settings;
    }

    public void saveSettings(DiscoverySettings newSettings) {
        if (newSettings == null) {
            return;
        }
        synchronized (this) {
            this.settings = newSettings;
            persistSettings();
        }
        notifyListeners();
    }

    public synchronized int size() {
        return seeds.size();
    }

    public synchronized DiscoverySeed findById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        for (DiscoverySeed seed : seeds) {
            if (id.equals(seed.id)) {
                return seed;
            }
        }
        return null;
    }

    public synchronized DiscoverySeed findByStartUrl(String startUrl) {
        if (startUrl == null || startUrl.isBlank()) {
            return null;
        }
        String targetKey = UrlNormalizer.normalizePageUrl(startUrl);
        if (targetKey.isEmpty()) {
            return null;
        }
        for (DiscoverySeed seed : seeds) {
            if (targetKey.equals(UrlNormalizer.normalizePageUrl(seed.startUrl))) {
                return seed;
            }
        }
        return null;
    }

    /** Keep check and enqueue atomic with respect to replacing the seed while a fetch is in flight. */
    synchronized void enqueueIfCurrent(DiscoverySeed seed, ExtractedLink link, int depth, double score) {
        if (findById(seed.id) == seed) {
            discovery.enqueueFrontierCandidate(seed.id, link, depth, score, settings.categoryRevisitCooldownMs);
        }
    }

    /** Atomically enqueues a page's extracted candidates in a single SQLite transaction if seed is still current. */
    synchronized int enqueueBatchIfCurrent(DiscoverySeed seed, List<DiscoveryStore.FrontierCandidate> candidates) {
        if (candidates == null || candidates.isEmpty() || findById(seed.id) != seed) {
            return 0;
        }
        return discovery.enqueueFrontier(seed.id, candidates, settings.categoryRevisitCooldownMs);
    }

    synchronized void prepareIfCurrent(DiscoverySeed seed, long cooldownMs) {
        if (findById(seed.id) == seed) {
            discovery.seedFrontierIfNeeded(seed, cooldownMs);
        }
    }

    public boolean upsert(DiscoverySeed seed) {
        if (seed == null || !seed.isValid()) {
            return false;
        }
        synchronized (this) {
            int existingIndex = -1;
            for (int i = 0; i < seeds.size(); i++) {
                if (seeds.get(i).id.equals(seed.id)) {
                    existingIndex = i;
                    break;
                }
            }
            if (existingIndex >= 0) {
                DiscoverySeed old = seeds.get(existingIndex);
                if (!old.startUrl.equals(seed.startUrl) || old.maxDepth != seed.maxDepth
                        || !old.blockKeywords.equals(seed.blockKeywords)
                        || !old.preferKeywords.equals(seed.preferKeywords)) {
                    discovery.clearFrontierForSeed(seed.id);
                }
                seeds.set(existingIndex, seed);
            } else {
                seeds.add(seed);
            }
            persist();
        }
        notifyListeners();
        return true;
    }

    public boolean setEnabled(String id, boolean enabled) {
        boolean changed = false;
        synchronized (this) {
            for (int i = 0; i < seeds.size(); i++) {
                DiscoverySeed current = seeds.get(i);
                if (current.id.equals(id)) {
                    if (current.enabled != enabled) {
                        seeds.set(i, current.withEnabled(enabled));
                        persist();
                        changed = true;
                    }
                    break;
                }
            }
        }
        if (changed) {
            notifyListeners();
        }
        return changed;
    }

    public boolean removeById(String id) {
        boolean removed = false;
        synchronized (this) {
            for (int i = 0; i < seeds.size(); i++) {
                if (seeds.get(i).id.equals(id)) {
                    seeds.remove(i);
                    discovery.clearFrontierForSeed(id);
                    persist();
                    removed = true;
                    break;
                }
            }
        }
        if (removed) {
            notifyListeners();
        }
        return removed;
    }

    private void load() {
        String rawSettings = prefs.getString(KEY_SETTINGS, null);
        if (rawSettings != null && !rawSettings.isBlank()) {
            try {
                settings = DiscoverySettings.fromJson(new JSONObject(rawSettings));
            } catch (JSONException ignored) {
                settings = DiscoverySettings.defaults();
            }
        }
        String raw = prefs.getString(KEY_SEEDS, null);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                DiscoverySeed seed = DiscoverySeed.fromJson(array.optJSONObject(i));
                if (seed != null && findById(seed.id) == null) {
                    seeds.add(seed);
                }
            }
        } catch (JSONException ignored) {
            // Start clean if persisted config is corrupted.
        }
    }

    private void persist() {
        JSONArray array = new JSONArray();
        for (DiscoverySeed seed : seeds) {
            try {
                array.put(seed.toJson());
            } catch (JSONException ignored) {
            }
        }
        prefs.edit().putString(KEY_SEEDS, array.toString()).apply();
    }

    private void persistSettings() {
        try {
            prefs.edit().putString(KEY_SETTINGS, settings.toJson().toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            listener.onDiscoveryConfigChanged();
        }
    }
}
