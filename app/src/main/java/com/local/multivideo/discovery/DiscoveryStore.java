package com.local.multivideo.discovery;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Independent SQLite store ({@code discovery.db}) for automatic video discovery:
 * <ol>
 *   <li>{@code discovered_items} — separate auto-discovered playlist (isolated from manual PlaylistStore).</li>
 *   <li>{@code seen_registry} — permanent 3-layer deduplication registry (page URL + media fingerprint +
 *       dismissed/played memory).</li>
 *   <li>{@code crawl_frontier} — prioritized category/video URL queue with revisit cooldown & loop prevention.</li>
 * </ol>
 */
public final class DiscoveryStore extends SQLiteOpenHelper {
    public interface Listener {
        void onDiscoveredListChanged();
    }

    public static final class FrontierEntry {
        public final String urlKey;
        public final String seedId;
        public final String url;
        public final int depth;
        public final ExtractedLink.LinkKind linkKind;
        public final String anchorText;
        public final String contextText;
        public final double score;

        FrontierEntry(String urlKey, String seedId, String url, int depth,
                      ExtractedLink.LinkKind linkKind, String anchorText, String contextText, double score) {
            this.urlKey = urlKey;
            this.seedId = seedId;
            this.url = url;
            this.depth = depth;
            this.linkKind = linkKind;
            this.anchorText = anchorText == null ? "" : anchorText;
            this.contextText = contextText == null ? "" : contextText;
            this.score = score;
        }
    }

    public static final class FrontierCandidate {
        public final ExtractedLink link;
        public final int depth;
        public final double score;

        public FrontierCandidate(ExtractedLink link, int depth, double score) {
            this.link = link;
            this.depth = depth;
            this.score = score;
        }
    }

    private static final String DB_NAME = "discovery.db";
    private static final int DB_VERSION = 3;

    private static final String TABLE_ITEMS = "discovered_items";
    private static final String TABLE_SEEN = "seen_registry";
    private static final String TABLE_FRONTIER = "crawl_frontier";

    private static final String PREFIX_PAGE = "page:";
    private static final String PREFIX_MEDIA = "media:";

    private static final String STATE_PENDING = "PENDING";
    private static final String STATE_VISITED = "VISITED";
    private static final String STATE_FAILED = "FAILED";

    private static final int MAX_FRONTIER_PER_SEED = 400;

    private static volatile DiscoveryStore instance;
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();

    public static DiscoveryStore get(Context context) {
        if (instance == null) {
            synchronized (DiscoveryStore.class) {
                if (instance == null) {
                    instance = new DiscoveryStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private final Context appContext;
    void filtersChanged() { notifyListeners(); }

    private DiscoveryStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        appContext = context;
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

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.enableWriteAheadLogging();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_ITEMS + " ("
                + "id TEXT PRIMARY KEY, "
                + "seed_id TEXT NOT NULL, "
                + "source_json TEXT NOT NULL, "
                + "page_url_key TEXT NOT NULL, "
                + "media_key TEXT NOT NULL, "
                + "category_context TEXT NOT NULL, "
                + "match_reason TEXT NOT NULL, "
                + "score REAL NOT NULL, "
                + "status TEXT NOT NULL, "
                + "discovered_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_disc_items_status_time ON " + TABLE_ITEMS
                + " (status, discovered_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_disc_items_seed_status_time ON " + TABLE_ITEMS
                + " (seed_id, status, discovered_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_disc_items_page_key ON " + TABLE_ITEMS
                + " (page_url_key)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_disc_items_media_key ON " + TABLE_ITEMS
                + " (media_key)");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_SEEN + " ("
                + "dedupe_key TEXT PRIMARY KEY, "
                + "key_type TEXT NOT NULL, "
                + "seed_id TEXT, "
                + "reason TEXT NOT NULL, "
                + "created_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_FRONTIER + " ("
                + "url_key TEXT PRIMARY KEY, "
                + "seed_id TEXT NOT NULL, "
                + "url TEXT NOT NULL, "
                + "depth INTEGER NOT NULL, "
                + "link_kind TEXT NOT NULL, "
                + "anchor_text TEXT NOT NULL, "
                + "context_text TEXT NOT NULL, "
                + "score REAL NOT NULL, "
                + "state TEXT NOT NULL, "
                + "last_visited_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_frontier_pick ON " + TABLE_FRONTIER
                + " (seed_id, state, score DESC, depth ASC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_frontier_seed_state_visit ON " + TABLE_FRONTIER
                + " (seed_id, state, last_visited_at)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
        if (oldVersion < 2) {
            // Version 1 mixed timeouts with genuinely empty pages and marked work visited before I/O.
            db.delete(TABLE_SEEN, "reason = ?", new String[]{"NO_VIDEO"});
            db.execSQL("UPDATE " + TABLE_FRONTIER + " SET state = 'FAILED', last_visited_at = 0 "
                    + "WHERE link_kind = 'VIDEO_CANDIDATE' AND state = 'VISITED' "
                    + "AND NOT EXISTS (SELECT 1 FROM " + TABLE_SEEN
                    + " WHERE dedupe_key = 'page:' || substr(crawl_frontier.url_key, length(crawl_frontier.seed_id) + 2))");
        }
    }

    // ---- Auto-discovered playlist operations ----

    public static final class SeedVideoStats {
        public final int totalCount;
        public final int unwatchedCount;

        public SeedVideoStats(int totalCount, int unwatchedCount) {
            this.totalCount = totalCount;
            this.unwatchedCount = unwatchedCount;
        }
    }

    public synchronized List<DiscoveredVideo> getActiveItems() {
        List<DiscoveredVideo> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String orderBy = "CASE status WHEN 'UNWATCHED' THEN 0 ELSE 1 END ASC, discovered_at DESC";
        try (Cursor c = db.query(
                TABLE_ITEMS,
                new String[]{"id", "seed_id", "source_json", "category_context", "match_reason",
                        "score", "status", "discovered_at", "updated_at"},
                "status IN (?, ?)",
                new String[]{DiscoveredVideo.Status.UNWATCHED.name(), DiscoveredVideo.Status.PLAYED.name()},
                null, null, orderBy)) {
            while (c.moveToNext()) {
                DiscoveredVideo item = fromCursor(c);
                if (item != null) {
                    list.add(item);
                }
            }
        }
        if (DiscoveryFilters.enabled(appContext)) list.removeIf(new DiscoveryFilters(appContext)::blocks);
        return list;
    }

    public synchronized List<DiscoveredVideo> getActiveItemsBySeed(String seedId) {
        String normalized = seedId == null ? "" : seedId.trim();
        List<DiscoveredVideo> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String orderBy = "CASE status WHEN 'UNWATCHED' THEN 0 ELSE 1 END ASC, discovered_at DESC";
        try (Cursor c = db.query(
                TABLE_ITEMS,
                new String[]{"id", "seed_id", "source_json", "category_context", "match_reason",
                        "score", "status", "discovered_at", "updated_at"},
                "seed_id = ? AND status IN (?, ?)",
                new String[]{normalized, DiscoveredVideo.Status.UNWATCHED.name(), DiscoveredVideo.Status.PLAYED.name()},
                null, null, orderBy)) {
            while (c.moveToNext()) {
                DiscoveredVideo item = fromCursor(c);
                if (item != null) {
                    list.add(item);
                }
            }
        }
        if (DiscoveryFilters.enabled(appContext)) list.removeIf(new DiscoveryFilters(appContext)::blocks);
        return list;
    }

    public synchronized java.util.Map<String, SeedVideoStats> getActiveStatsBySeed() {
        java.util.Map<String, int[]> counters = new java.util.HashMap<>();
        for (DiscoveredVideo item : getActiveItems()) {
            String key = item.seedId == null ? "" : item.seedId.trim();
            int[] pair = counters.computeIfAbsent(key, k -> new int[2]);
            pair[0]++;
            if (item.status == DiscoveredVideo.Status.UNWATCHED) {
                pair[1]++;
            }
        }
        java.util.Map<String, SeedVideoStats> stats = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, int[]> e : counters.entrySet()) {
            stats.put(e.getKey(), new SeedVideoStats(e.getValue()[0], e.getValue()[1]));
        }
        return stats;
    }

    public synchronized int getUnwatchedCount() {
        if (DiscoveryFilters.enabled(appContext)) return (int) getActiveItems().stream()
                .filter(item -> item.status == DiscoveredVideo.Status.UNWATCHED).count();
        return (int) DatabaseUtils.queryNumEntries(
                getReadableDatabase(),
                TABLE_ITEMS,
                "status = ?",
                new String[]{DiscoveredVideo.Status.UNWATCHED.name()});
    }

    public synchronized int getActiveCount() {
        if (DiscoveryFilters.enabled(appContext)) return getActiveItems().size();
        return (int) DatabaseUtils.queryNumEntries(
                getReadableDatabase(),
                TABLE_ITEMS,
                "status IN (?, ?)",
                new String[]{DiscoveredVideo.Status.UNWATCHED.name(), DiscoveredVideo.Status.PLAYED.name()});
    }

    public synchronized DiscoveredVideo findById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE_ITEMS,
                new String[]{"id", "seed_id", "source_json", "category_context", "match_reason",
                        "score", "status", "discovered_at", "updated_at"},
                "id = ?",
                new String[]{id.trim()},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                return fromCursor(c);
            }
        }
        return null;
    }

    /**
     * Atomically enforces 3-layer deduplication (page URL key, media stream fingerprint,
     * and existing manual playlist) before inserting a newly discovered video.
     */
    public boolean addDiscovered(DiscoveredVideo video, PlaylistStore manualPlaylist) {
        if (video == null || video.source == null || video.source.uri == null) {
            return false;
        }
        if (manualPlaylist != null && manualPlaylist.containsUri(video.source.uri)) {
            markSeenInternal(video.getPageUrl(), video.getMediaUrl(), video.seedId, "IN_MANUAL_PLAYLIST");
            return false;
        }

        String pageKey = pageKeyOf(video.getPageUrl());
        String mediaKey = mediaKeyOf(video.getMediaUrl());
        if (pageKey.isEmpty() && mediaKey.isEmpty()) {
            return false;
        }

        boolean inserted = false;
        synchronized (this) {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                if ((!pageKey.isEmpty() && hasSeenKey(db, pageKey))
                        || (!mediaKey.isEmpty() && hasSeenKey(db, mediaKey))) {
                    return false;
                }
                ContentValues itemValues = new ContentValues();
                itemValues.put("id", video.id);
                itemValues.put("seed_id", video.seedId);
                itemValues.put("source_json", video.source.toJson().toString());
                itemValues.put("page_url_key", pageKey);
                itemValues.put("media_key", mediaKey);
                itemValues.put("category_context", video.categoryContext);
                itemValues.put("match_reason", video.matchReason);
                itemValues.put("score", video.score);
                itemValues.put("status", video.status.name());
                itemValues.put("discovered_at", video.discoveredAt);
                itemValues.put("updated_at", video.updatedAt);

                long rowId = db.insertWithOnConflict(TABLE_ITEMS, null, itemValues, SQLiteDatabase.CONFLICT_IGNORE);
                if (rowId != -1L) {
                    if (!pageKey.isEmpty()) {
                        insertSeenKey(db, pageKey, "PAGE", video.seedId, "DISCOVERED", video.discoveredAt);
                    }
                    if (!mediaKey.isEmpty()) {
                        insertSeenKey(db, mediaKey, "MEDIA", video.seedId, "DISCOVERED", video.discoveredAt);
                    }
                    db.setTransactionSuccessful();
                    inserted = true;
                }
            } catch (JSONException ignored) {
                return false;
            } finally {
                db.endTransaction();
            }
        }
        if (inserted) {
            notifyListeners();
        }
        return inserted;
    }

    public boolean markPlayed(String id, InterestProfileStore interestStore) {
        DiscoveredVideo target;
        boolean changed = false;
        synchronized (this) {
            target = findById(id);
            if (target == null) {
                return false;
            }
            if (target.status == DiscoveredVideo.Status.UNWATCHED) {
                changed = updateItemStatusLocked(target.id, DiscoveredVideo.Status.PLAYED);
            }
        }
        if (changed && interestStore != null && target.source != null) {
            interestStore.recordFeedback(
                    target.seedId, target.source.title, target.categoryContext,
                    InterestProfileStore.FeedbackType.PLAYED);
        }
        if (changed) {
            notifyListeners();
        }
        return changed;
    }

    public boolean promoteToPlaylist(String id, PlaylistStore playlistStore,
                                     InterestProfileStore interestStore) {
        DiscoveredVideo target;
        boolean changed;
        synchronized (this) {
            target = findById(id);
            if (target == null || target.source == null) {
                return false;
            }
            changed = updateItemStatusLocked(target.id, DiscoveredVideo.Status.PROMOTED);
        }
        if (playlistStore != null) {
            playlistStore.add(target.source, false);
        }
        if (interestStore != null) {
            interestStore.recordFeedback(
                    target.seedId, target.source.title, target.categoryContext,
                    InterestProfileStore.FeedbackType.PROMOTED_TO_PLAYLIST);
        }
        if (changed) {
            notifyListeners();
        }
        return true;
    }

    public boolean dismissItem(String id, InterestProfileStore interestStore) {
        DiscoveredVideo target;
        boolean changed;
        synchronized (this) {
            target = findById(id);
            if (target == null) {
                return false;
            }
            changed = updateItemStatusLocked(target.id, DiscoveredVideo.Status.DISMISSED);
            markSeenInternal(target.getPageUrl(), target.getMediaUrl(), target.seedId, "DISMISSED");
        }
        if (interestStore != null && target.source != null) {
            interestStore.recordFeedback(
                    target.seedId, target.source.title, target.categoryContext,
                    InterestProfileStore.FeedbackType.DISMISSED);
        }
        if (changed) {
            notifyListeners();
        }
        return changed;
    }

    public boolean updateRefreshedSource(String id, VideoSource refreshedSource) {
        if (id == null || id.isBlank() || refreshedSource == null) {
            return false;
        }
        boolean updated = false;
        synchronized (this) {
            try {
                ContentValues values = new ContentValues();
                values.put("source_json", refreshedSource.toJson().toString());
                values.put("media_key", mediaKeyOf(refreshedSource.uri.toString()));
                values.put("updated_at", System.currentTimeMillis());
                updated = getWritableDatabase().update(
                        TABLE_ITEMS, values, "id = ?", new String[]{id.trim()}) > 0;
            } catch (JSONException ignored) {
                return false;
            }
        }
        if (updated) {
            notifyListeners();
        }
        return updated;
    }

    /** Match the source that actually failed. A web page can contain several unrelated clips. */
    public boolean updateRefreshedSource(VideoSource original, VideoSource refreshed) {
        if (original == null || original.uri == null || refreshed == null || refreshed.uri == null
                || !original.id.equals(refreshed.id)) {
            return false;
        }
        return updateMatchingSource(original.pageUrl, original, refreshed);
    }

    /** Older callers can only update a record with the exact same source ID. */
    public boolean updateRefreshedSourceByPageUrl(String pageUrl, VideoSource refreshed) {
        return updateMatchingSource(pageUrl, null, refreshed);
    }

    private boolean updateMatchingSource(String pageUrl, VideoSource original, VideoSource refreshed) {
        String pageKey = pageKeyOf(pageUrl);
        if (pageKey.isEmpty() || refreshed == null || refreshed.uri == null
                || !pageKey.equals(pageKeyOf(refreshed.pageUrl))) {
            return false;
        }
        String rowId = null;
        VideoSource matched = null;
        synchronized (this) {
            try (Cursor c = getReadableDatabase().query(TABLE_ITEMS, new String[]{"id", "source_json"},
                    "page_url_key = ?", new String[]{pageKey}, null, null, null)) {
                while (c.moveToNext()) {
                    VideoSource stored = VideoSource.fromJson(new JSONObject(c.getString(1)));
                    if (stored == null || (original != null ? !stored.uri.equals(original.uri)
                            : !stored.id.equals(refreshed.id))) {
                        continue;
                    }
                    if (matched != null) {
                        return false;
                    }
                    rowId = c.getString(0);
                    matched = stored;
                }
            } catch (JSONException ignored) {
                return false;
            }
        }
        return matched != null && updateRefreshedSource(rowId, matched.withRefreshedStream(refreshed));
    }

    public void hideSelected(List<DiscoveredVideo> selected, boolean undo) {
        synchronized (this) {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (DiscoveredVideo item : selected) {
                    ContentValues values = new ContentValues();
                    values.put("status", undo ? item.status.name() : DiscoveredVideo.Status.DISMISSED.name());
                    values.put("updated_at", System.currentTimeMillis());
                    db.update(TABLE_ITEMS, values, "id=? AND status=?", new String[]{item.id,
                            undo ? DiscoveredVideo.Status.DISMISSED.name() : item.status.name()});
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
        notifyListeners();
    }

    public void clearActiveItems() {
        boolean hadActive;
        synchronized (this) {
            hadActive = getActiveCount() > 0;
            if (hadActive) {
                ContentValues values = new ContentValues();
                values.put("status", DiscoveredVideo.Status.DISMISSED.name());
                values.put("updated_at", System.currentTimeMillis());
                getWritableDatabase().update(
                        TABLE_ITEMS,
                        values,
                        "status IN (?, ?)",
                        new String[]{DiscoveredVideo.Status.UNWATCHED.name(), DiscoveredVideo.Status.PLAYED.name()});
            }
        }
        if (hadActive) {
            notifyListeners();
        }
    }

    // ---- Deduplication registry operations ----

    public synchronized boolean isPageSeen(String pageUrl) {
        String key = pageKeyOf(pageUrl);
        return !key.isEmpty() && hasSeenKey(getReadableDatabase(), key);
    }

    public synchronized boolean isMediaSeen(String mediaUrl) {
        String key = mediaKeyOf(mediaUrl);
        return !key.isEmpty() && hasSeenKey(getReadableDatabase(), key);
    }

    public synchronized void markPageSeen(String pageUrl, String seedId, String reason) {
        String key = pageKeyOf(pageUrl);
        if (!key.isEmpty()) {
            insertSeenKey(getWritableDatabase(), key, "PAGE", seedId, reason, System.currentTimeMillis());
        }
    }

    public synchronized int getSeenCount() {
        return (int) DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE_SEEN);
    }

    public synchronized void clearSeenHistory() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_SEEN, null, null);
        db.delete(TABLE_FRONTIER, null, null);
    }

    // ---- Frontier queue operations (multi-level category traversal + resume) ----

    public synchronized void seedFrontierIfNeeded(DiscoverySeed seed, long revisitCooldownMs) {
        if (seed == null || !seed.isValid()) {
            return;
        }
        long now = System.currentTimeMillis();
        String urlKey = frontierKeyOf(seed.id, seed.startUrl);
        SQLiteDatabase db = getWritableDatabase();
        // Retry failed entries at round boundaries (immediately on manual trigger, after 60s on auto refill).
        long failedRetryCutoff = revisitCooldownMs == 0L ? now : (now - 60_000L);
        ContentValues retry = new ContentValues();
        retry.put("state", STATE_PENDING);
        db.update(TABLE_FRONTIER, retry, "seed_id = ? AND state = ? AND last_visited_at <= ?",
                new String[]{seed.id, STATE_FAILED, String.valueOf(failedRetryCutoff)});
        try (Cursor c = db.query(
                TABLE_FRONTIER,
                new String[]{"state", "last_visited_at"},
                "url_key = ?",
                new String[]{urlKey},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                String state = c.getString(0);
                long lastVisited = c.getLong(1);
                if (STATE_PENDING.equals(state)) {
                    return;
                }
                if (now - lastVisited < revisitCooldownMs) {
                    return;
                }
            }
        }
        ContentValues values = new ContentValues();
        values.put("url_key", urlKey);
        values.put("seed_id", seed.id);
        values.put("url", seed.startUrl);
        values.put("depth", 0);
        values.put("link_kind", ExtractedLink.LinkKind.CATEGORY.name());
        values.put("anchor_text", seed.name);
        values.put("context_text", seed.name);
        values.put("score", 10.0);
        values.put("state", STATE_PENDING);
        values.put("last_visited_at", 0L);
        values.put("updated_at", now);
        db.insertWithOnConflict(TABLE_FRONTIER, null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized boolean enqueueFrontierCandidate(String seedId, ExtractedLink link,
                                                         int depth, double score,
                                                         long categoryRevisitCooldownMs) {
        if (seedId == null || seedId.isBlank() || link == null || link.url.isBlank()) {
            return false;
        }
        String trimmedSeed = seedId.trim();
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        boolean inserted = enqueueFrontierCandidateLocked(
                db, trimmedSeed, link, depth, score, categoryRevisitCooldownMs, now);
        if (inserted) {
            trimFrontierIfNeeded(db, trimmedSeed);
        }
        return inserted;
    }

    /**
     * Enqueues a batch of frontier candidates for one seed inside a single SQLite transaction
     * and trims the seed's frontier queue at most once per batch.
     */
    public synchronized int enqueueFrontier(String seedId, List<FrontierCandidate> candidates,
                                            long categoryRevisitCooldownMs) {
        if (seedId == null || seedId.isBlank() || candidates == null || candidates.isEmpty()) {
            return 0;
        }
        String trimmedSeed = seedId.trim();
        long now = System.currentTimeMillis();
        int insertedCount = 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (FrontierCandidate candidate : candidates) {
                if (candidate == null || candidate.link == null || candidate.link.url.isBlank()) {
                    continue;
                }
                if (enqueueFrontierCandidateLocked(db, trimmedSeed, candidate.link, candidate.depth,
                        candidate.score, categoryRevisitCooldownMs, now)) {
                    insertedCount++;
                }
            }
            if (insertedCount > 0) {
                trimFrontierIfNeeded(db, trimmedSeed);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return insertedCount;
    }

    private boolean enqueueFrontierCandidateLocked(SQLiteDatabase db, String trimmedSeed,
                                                   ExtractedLink link, int depth, double score,
                                                   long categoryRevisitCooldownMs, long now) {
        if (link.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
            String pageKey = pageKeyOf(link.url);
            if (!pageKey.isEmpty() && hasSeenKey(db, pageKey)) {
                return false;
            }
        }
        String urlKey = frontierKeyOf(trimmedSeed, link.url);

        try (Cursor c = db.query(
                TABLE_FRONTIER,
                new String[]{"state", "last_visited_at", "score", "depth", "link_kind", "anchor_text"},
                "url_key = ?",
                new String[]{urlKey},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                String state = c.getString(0);
                long lastVisited = c.getLong(1);
                double existingScore = c.getDouble(2);
                int existingDepth = c.getInt(3);
                ExtractedLink.LinkKind existingKind = parseLinkKind(c.getString(4));
                String existingAnchor = c.getString(5);

                boolean upgradedToVideo = link.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE
                        && existingKind != ExtractedLink.LinkKind.VIDEO_CANDIDATE;

                if (STATE_PENDING.equals(state)) {
                    if (score > existingScore || depth < existingDepth || upgradedToVideo) {
                        ContentValues update = new ContentValues();
                        update.put("score", Math.max(score, existingScore));
                        update.put("depth", Math.min(depth, existingDepth));
                        if (upgradedToVideo) {
                            update.put("link_kind", link.kind.name());
                        }
                        if (link.anchorText.length() > (existingAnchor == null ? 0 : existingAnchor.length())) {
                            update.put("anchor_text", link.anchorText);
                        }
                        update.put("updated_at", now);
                        db.update(TABLE_FRONTIER, update, "url_key = ?", new String[]{urlKey});
                    }
                    return false;
                }
                // Allow a page previously visited only as UNKNOWN/CATEGORY (without being sniffed)
                // to re-enter once promoted to VIDEO_CANDIDATE (e.g. by URL clustering).
                String pageKey = pageKeyOf(link.url);
                boolean pageSeen = !pageKey.isEmpty() && hasSeenKey(db, pageKey);
                if (upgradedToVideo && !pageSeen) {
                    // Fall through to replace entry as PENDING VIDEO_CANDIDATE
                } else if (link.kind != ExtractedLink.LinkKind.CATEGORY) {
                    return false;
                } else if (now - lastVisited < categoryRevisitCooldownMs) {
                    return false;
                }
            }
        }

        ContentValues values = new ContentValues();
        values.put("url_key", urlKey);
        values.put("seed_id", trimmedSeed);
        values.put("url", link.url);
        values.put("depth", depth);
        values.put("link_kind", link.kind.name());
        values.put("anchor_text", link.anchorText);
        values.put("context_text", link.contextText);
        values.put("score", score);
        values.put("state", STATE_PENDING);
        values.put("last_visited_at", 0L);
        values.put("updated_at", now);
        db.insertWithOnConflict(TABLE_FRONTIER, null, values, SQLiteDatabase.CONFLICT_REPLACE);
        return true;
    }

    public synchronized FrontierEntry pollNextFrontier(String seedId,
                                                       boolean allowCategoryPages,
                                                       boolean allowVideoCandidates) {
        if (seedId == null || seedId.isBlank() || (!allowCategoryPages && !allowVideoCandidates)) {
            return null;
        }
        String selection;
        String[] args;
        if (allowCategoryPages && allowVideoCandidates) {
            selection = "seed_id = ? AND state = ?";
            args = new String[]{seedId.trim(), STATE_PENDING};
        } else if (allowVideoCandidates) {
            selection = "seed_id = ? AND state = ? AND depth > 0 AND link_kind = ?";
            args = new String[]{seedId.trim(), STATE_PENDING, ExtractedLink.LinkKind.VIDEO_CANDIDATE.name()};
        } else {
            selection = "seed_id = ? AND state = ? AND (depth = 0 OR link_kind != ?)";
            args = new String[]{seedId.trim(), STATE_PENDING, ExtractedLink.LinkKind.VIDEO_CANDIDATE.name()};
        }
        SQLiteDatabase db = getWritableDatabase();
        FrontierEntry next = null;
        try (Cursor c = db.query(
                TABLE_FRONTIER,
                new String[]{"url_key", "seed_id", "url", "depth", "link_kind",
                        "anchor_text", "context_text", "score"},
                selection,
                args,
                null, null,
                "score DESC, depth ASC, updated_at DESC",
                "1")) {
            if (c.moveToFirst()) {
                ExtractedLink.LinkKind kind = parseLinkKind(c.getString(4));
                next = new FrontierEntry(
                        c.getString(0),
                        c.getString(1),
                        c.getString(2),
                        c.getInt(3),
                        kind,
                        c.getString(5),
                        c.getString(6),
                        c.getDouble(7));
            }
        }
        // The serial worker commits its result after I/O. Cancellation and process death leave it pending.
        return next;
    }

    synchronized void retryPage(String seedId, String pageUrl) {
        ContentValues values = new ContentValues();
        values.put("state", STATE_PENDING);
        values.put("score", 1000);
        getWritableDatabase().update(TABLE_FRONTIER, values, "url_key=? AND state=?",
                new String[]{frontierKeyOf(seedId, pageUrl), STATE_FAILED});
    }

    public synchronized void finishFrontier(String urlKey, boolean success) {
        if (urlKey == null || urlKey.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        ContentValues values = new ContentValues();
        values.put("state", success ? STATE_VISITED : STATE_FAILED);
        values.put("last_visited_at", now);
        values.put("updated_at", now);
        getWritableDatabase().update(TABLE_FRONTIER, values, "url_key = ? AND state = ?",
                new String[]{urlKey, STATE_PENDING});
    }

    public synchronized void clearFrontierForSeed(String seedId) {
        if (seedId == null || seedId.isBlank()) {
            return;
        }
        getWritableDatabase().delete(TABLE_FRONTIER, "seed_id = ?", new String[]{seedId.trim()});
    }

    // ---- Internal helpers ----

    private boolean updateItemStatusLocked(String id, DiscoveredVideo.Status status) {
        ContentValues values = new ContentValues();
        values.put("status", status.name());
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE_ITEMS, values, "id = ?", new String[]{id}) > 0;
    }

    private void markSeenInternal(String pageUrl, String mediaUrl, String seedId, String reason) {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        String pageKey = pageKeyOf(pageUrl);
        if (!pageKey.isEmpty()) {
            insertSeenKey(db, pageKey, "PAGE", seedId, reason, now);
        }
        String mediaKey = mediaKeyOf(mediaUrl);
        if (!mediaKey.isEmpty()) {
            insertSeenKey(db, mediaKey, "MEDIA", seedId, reason, now);
        }
    }

    private boolean hasSeenKey(SQLiteDatabase db, String dedupeKey) {
        try (Cursor c = db.query(TABLE_SEEN, new String[]{"1"}, "dedupe_key = ?",
                new String[]{dedupeKey}, null, null, null, "1")) {
            return c.moveToFirst();
        }
    }

    private void insertSeenKey(SQLiteDatabase db, String dedupeKey, String keyType,
                               String seedId, String reason, long now) {
        ContentValues values = new ContentValues();
        values.put("dedupe_key", dedupeKey);
        values.put("key_type", keyType);
        values.put("seed_id", seedId == null ? "" : seedId);
        values.put("reason", reason == null ? "" : reason);
        values.put("created_at", now);
        db.insertWithOnConflict(TABLE_SEEN, null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private void trimFrontierIfNeeded(SQLiteDatabase db, String seedId) {
        db.execSQL("DELETE FROM " + TABLE_FRONTIER + " WHERE seed_id = ? AND state = ? AND url_key NOT IN ("
                + "SELECT url_key FROM " + TABLE_FRONTIER
                + " WHERE seed_id = ? AND state = ? ORDER BY score DESC, depth ASC LIMIT "
                + MAX_FRONTIER_PER_SEED + ")",
                new Object[]{seedId, STATE_PENDING, seedId, STATE_PENDING});
    }

    private static DiscoveredVideo fromCursor(Cursor c) {
        try {
            VideoSource source = VideoSource.fromJson(new JSONObject(c.getString(2)));
            if (source == null) {
                return null;
            }
            DiscoveredVideo.Status status = parseStatus(c.getString(6));
            return new DiscoveredVideo(
                    c.getString(0),
                    c.getString(1),
                    source,
                    c.getString(3),
                    c.getString(4),
                    c.getDouble(5),
                    status,
                    c.getLong(7),
                    c.getLong(8));
        } catch (JSONException ignored) {
            return null;
        }
    }

    private static DiscoveredVideo.Status parseStatus(String raw) {
        if (raw != null) {
            try {
                return DiscoveredVideo.Status.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return DiscoveredVideo.Status.UNWATCHED;
    }

    private static ExtractedLink.LinkKind parseLinkKind(String raw) {
        if (raw != null) {
            try {
                return ExtractedLink.LinkKind.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return ExtractedLink.LinkKind.UNKNOWN;
    }

    private static String pageKeyOf(String pageUrl) {
        String normalized = UrlNormalizer.normalizePageUrl(pageUrl);
        return normalized.isEmpty() ? "" : PREFIX_PAGE + normalized;
    }

    private static String mediaKeyOf(String mediaUrl) {
        String normalized = UrlNormalizer.normalizeMediaFingerprint(mediaUrl);
        return normalized.isEmpty() ? "" : PREFIX_MEDIA + normalized;
    }

    private static String frontierKeyOf(String seedId, String url) {
        return seedId.trim() + "|" + UrlNormalizer.normalizePageUrl(url);
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            listener.onDiscoveredListChanged();
        }
    }
}
