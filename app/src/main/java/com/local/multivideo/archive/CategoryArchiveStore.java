package com.local.multivideo.archive;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.UrlNormalizer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Independent permanent SQLite archive ({@code category_archive.db}) storing user categories
 * and archived videos. Completely isolated from temporary playlist/discovery clearing.
 * Supports archiving one video into multiple matching categories simultaneously.
 */
public final class CategoryArchiveStore extends SQLiteOpenHelper {
    public interface Listener {
        void onArchiveChanged();
    }

    private static final String DB_NAME = "category_archive.db";
    private static final int DB_VERSION = 3;

    private static final String TABLE_CATEGORIES = "categories";
    private static final String TABLE_VIDEOS = "archived_videos";

    private static volatile CategoryArchiveStore instance;
    private final Context appContext;
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();

    public static CategoryArchiveStore get(Context context) {
        if (instance == null) {
            synchronized (CategoryArchiveStore.class) {
                if (instance == null) {
                    instance = new CategoryArchiveStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private CategoryArchiveStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        this.appContext = context.getApplicationContext();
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
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_CATEGORIES + " ("
                + "id TEXT PRIMARY KEY, "
                + "name TEXT NOT NULL, "
                + "keywords_json TEXT NOT NULL, "
                + "auto_archive INTEGER NOT NULL DEFAULT 1, "
                + "sort_order INTEGER NOT NULL DEFAULT 0, "
                + "created_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_categories_sort ON " + TABLE_CATEGORIES
                + " (sort_order ASC, created_at ASC)");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_VIDEOS + " ("
                + "id TEXT PRIMARY KEY, "
                + "category_id TEXT NOT NULL, "
                + "dedupe_key TEXT NOT NULL, "
                + "page_url_key TEXT NOT NULL, "
                + "source_json TEXT NOT NULL, "
                + "matched_keyword TEXT NOT NULL, "
                + "archived_at INTEGER NOT NULL, "
                + "UNIQUE(category_id, dedupe_key))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_cat_time ON " + TABLE_VIDEOS
                + " (category_id, archived_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_time ON " + TABLE_VIDEOS
                + " (archived_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_page_key ON " + TABLE_VIDEOS
                + " (page_url_key)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_media_key ON " + TABLE_VIDEOS
                + " (dedupe_key)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
        if (oldVersion < 2) {
            // SQLiteOpenHelper wraps this migration in a transaction. A v1 category
            // had at most one entry per page. Only those keys need rebuilding.
            String lastId = "";
            while (true) {
                Map<String, String> batch = new LinkedHashMap<>();
                try (Cursor c = db.query(TABLE_VIDEOS, new String[]{"id", "source_json"},
                        "id > ? AND dedupe_key LIKE 'page:%'", new String[]{lastId},
                        null, null, "id ASC", "128")) {
                    if (!c.moveToFirst()) break;
                    do {
                        lastId = c.getString(0);
                        try {
                            VideoSource source = VideoSource.fromJson(new JSONObject(c.getString(1)));
                            if (source != null) batch.put(lastId, dedupeKeyOf(source));
                        } catch (JSONException ignored) {
                            // Preserve a malformed legacy row for manual recovery.
                        }
                    } while (c.moveToNext());
                }
                for (Map.Entry<String, String> entry : batch.entrySet()) {
                    ContentValues values = new ContentValues();
                    values.put("dedupe_key", entry.getValue());
                    db.updateWithOnConflict(TABLE_VIDEOS, values, "id = ?",
                            new String[]{entry.getKey()}, SQLiteDatabase.CONFLICT_IGNORE);
                }
            }
        }
    }

    // ---- Category CRUD ----

    public synchronized List<VideoCategory> getCategories() {
        List<VideoCategory> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE_CATEGORIES,
                new String[]{"id", "name", "keywords_json", "auto_archive", "sort_order", "created_at", "updated_at"},
                null, null, null, null,
                "sort_order ASC, created_at ASC")) {
            while (c.moveToNext()) {
                result.add(categoryFromCursor(c));
            }
        }
        return result;
    }

    public synchronized VideoCategory findCategoryById(String categoryId) {
        if (categoryId == null || categoryId.isBlank()) {
            return null;
        }
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE_CATEGORIES,
                new String[]{"id", "name", "keywords_json", "auto_archive", "sort_order", "created_at", "updated_at"},
                "id = ?",
                new String[]{categoryId.trim()},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                return categoryFromCursor(c);
            }
        }
        return null;
    }

    public synchronized int getCategoryCount() {
        return (int) DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE_CATEGORIES);
    }

    public synchronized int getTotalArchivedCount() {
        return (int) DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE_VIDEOS);
    }

    public synchronized Map<String, Integer> getCategoryCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT category_id, COUNT(*) FROM " + TABLE_VIDEOS + " GROUP BY category_id", null)) {
            while (c.moveToNext()) {
                counts.put(c.getString(0), c.getInt(1));
            }
        }
        return counts;
    }

    public VideoCategory createCategory(String name, List<String> keywords, boolean autoArchiveEnabled) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String cleanName = name.trim();
        VideoCategory created;
        synchronized (this) {
            SQLiteDatabase db = getWritableDatabase();
            int nextOrder = nextSortOrderLocked(db);
            long now = System.currentTimeMillis();
            created = new VideoCategory(
                    UUID.randomUUID().toString(),
                    cleanName,
                    keywords,
                    autoArchiveEnabled,
                    nextOrder,
                    now,
                    now);
            ContentValues values = new ContentValues();
            values.put("id", created.id);
            values.put("name", created.name);
            values.put("keywords_json", toJsonArray(created.keywords).toString());
            values.put("auto_archive", created.autoArchiveEnabled ? 1 : 0);
            values.put("sort_order", created.sortOrder);
            values.put("created_at", created.createdAt);
            values.put("updated_at", created.updatedAt);
            db.insert(TABLE_CATEGORIES, null, values);
        }
        notifyListeners();
        return created;
    }

    public boolean updateCategory(String categoryId, String name, List<String> keywords,
                                  boolean autoArchiveEnabled) {
        if (categoryId == null || categoryId.isBlank() || name == null || name.isBlank()) {
            return false;
        }
        boolean updated;
        synchronized (this) {
            VideoCategory sanitized = new VideoCategory(
                    categoryId.trim(), name.trim(), keywords, autoArchiveEnabled, 0, 0L, System.currentTimeMillis());
            ContentValues values = new ContentValues();
            values.put("name", sanitized.name);
            values.put("keywords_json", toJsonArray(sanitized.keywords).toString());
            values.put("auto_archive", sanitized.autoArchiveEnabled ? 1 : 0);
            values.put("updated_at", sanitized.updatedAt);
            updated = getWritableDatabase().update(
                    TABLE_CATEGORIES, values, "id = ?", new String[]{sanitized.id}) > 0;
        }
        if (updated) {
            notifyListeners();
        }
        return updated;
    }

    public boolean deleteCategory(String categoryId) {
        if (categoryId == null || categoryId.isBlank()) {
            return false;
        }
        boolean deleted;
        synchronized (this) {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                db.delete(TABLE_VIDEOS, "category_id = ?", new String[]{categoryId.trim()});
                deleted = db.delete(TABLE_CATEGORIES, "id = ?", new String[]{categoryId.trim()}) > 0;
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        if (deleted) {
            notifyListeners();
        }
        return deleted;
    }

    // ---- Archived Videos CRUD & Auto-Matching ----

    public synchronized List<ArchivedVideo> getVideosInCategory(String categoryId, String query) {
        if (categoryId == null || categoryId.isBlank()) {
            return Collections.emptyList();
        }
        return readVideos(categoryId.trim(), query);
    }

    public synchronized List<ArchivedVideo> getAllVideos() {
        return readVideos(null, "");
    }

    private List<ArchivedVideo> readVideos(String categoryId, String query) {
        List<ArchivedVideo> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE_VIDEOS,
                new String[]{"id", "category_id", "source_json", "matched_keyword", "archived_at"},
                categoryId == null ? null : "category_id = ?",
                categoryId == null ? null : new String[]{categoryId},
                null, null,
                "archived_at DESC")) {
            while (c.moveToNext()) {
                ArchivedVideo video = videoFromCursor(c);
                if (video == null || video.source == null) {
                    continue;
                }
                if (video.matches(query, "")) list.add(video);
            }
        }
        return list;
    }

    /**
     * Checks {@code source.title} against ALL auto-archive categories using partial substring matching.
     * Saves the video simultaneously into every matching category and returns matched category names.
     */
    public List<String> archiveToMatchingCategories(VideoSource source) {
        if (source == null || source.uri == null || source.title == null || source.title.isBlank()) {
            return Collections.emptyList();
        }
        List<String> matchedCategoryNames = new ArrayList<>();
        boolean anyInserted = false;
        synchronized (this) {
            List<VideoCategory> categories = getCategories();
            if (categories.isEmpty()) {
                return Collections.emptyList();
            }
            String dedupeKey = dedupeKeyOf(source);
            String pageUrlKey = pageKeyOf(source.pageUrl);
            if (dedupeKey.isEmpty()) {
                return Collections.emptyList();
            }
            String sourceJson;
            try {
                sourceJson = source.toJson().toString();
            } catch (JSONException ignored) {
                return Collections.emptyList();
            }
            long durationMs = LibraryMetadataHelper.readKnownDurationMs(appContext, source);
            SQLiteDatabase db = getWritableDatabase();
            long now = System.currentTimeMillis();
            db.beginTransaction();
            try {
                for (VideoCategory category : categories) {
                    String matchedKw = category.findMatchingKeyword(source, durationMs);
                    if (matchedKw == null) {
                        continue;
                    }
                    matchedCategoryNames.add(category.name);
                    if (insertVideoLocked(db, category.id, dedupeKey, pageUrlKey, sourceJson, matchedKw, now)) {
                        anyInserted = true;
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        if (anyInserted) {
            notifyListeners();
        }
        return matchedCategoryNames;
    }

    public boolean archiveToCategory(String categoryId, VideoSource source, String matchedKeyword) {
        if (categoryId == null || categoryId.isBlank() || source == null || source.uri == null) {
            return false;
        }
        String dedupeKey = dedupeKeyOf(source);
        if (dedupeKey.isEmpty()) {
            return false;
        }
        String sourceJson;
        try {
            sourceJson = source.toJson().toString();
        } catch (JSONException ignored) {
            return false;
        }
        boolean inserted;
        synchronized (this) {
            inserted = insertVideoLocked(
                    getWritableDatabase(),
                    categoryId.trim(),
                    dedupeKey,
                    pageKeyOf(source.pageUrl),
                    sourceJson,
                    matchedKeyword == null ? "" : matchedKeyword.trim(),
                    System.currentTimeMillis());
        }
        if (inserted) {
            notifyListeners();
        }
        return inserted;
    }

    /** Store a confirmed selection atomically and refresh the UI only once. */
    public int archiveBatch(String categoryId, List<VideoSource> sources, boolean requireTitleMatch) {
        int added = 0;
        synchronized (this) {
            VideoCategory category = findCategoryById(categoryId);
            if (category == null || sources == null || sources.isEmpty()) return 0;
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (VideoSource source : sources) {
                    String key = dedupeKeyOf(source);
                    if (key.isEmpty()) continue;
                    String keyword = requireTitleMatch
                            ? category.matchSource(source, LibraryMetadataHelper.readKnownDurationMs(appContext, source))
                            : "";
                    if (keyword != null && insertVideoLocked(db, categoryId, key,
                            pageKeyOf(source.pageUrl), source.toJson().toString(),
                            keyword, System.currentTimeMillis())) {
                        added++;
                    }
                }
                db.setTransactionSuccessful();
            } catch (JSONException malformedSource) {
                return 0;
            } finally {
                db.endTransaction();
            }
        }
        if (added > 0) notifyListeners();
        return added;
    }

    public synchronized Set<String> getCategoryIdsContaining(VideoSource source) {
        if (source == null || source.uri == null) {
            return Collections.emptySet();
        }
        String dedupeKey = dedupeKeyOf(source);
        if (dedupeKey.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE_VIDEOS,
                new String[]{"category_id"},
                "dedupe_key = ?",
                new String[]{dedupeKey},
                null, null, null)) {
            while (c.moveToNext()) {
                result.add(c.getString(0));
            }
        }
        return result;
    }

    public int setVideoCategories(VideoSource source, Set<String> targetCategoryIds) {
        if (source == null || source.uri == null) {
            return 0;
        }
        String dedupeKey = dedupeKeyOf(source);
        if (dedupeKey.isEmpty()) {
            return 0;
        }
        String sourceJson;
        try {
            sourceJson = source.toJson().toString();
        } catch (JSONException ignored) {
            return 0;
        }
        Set<String> safeTargets = targetCategoryIds == null ? Collections.emptySet() : targetCategoryIds;
        int addedCount = 0;
        boolean changed = false;
        synchronized (this) {
            Set<String> existing = getCategoryIdsContaining(source);
            SQLiteDatabase db = getWritableDatabase();
            long now = System.currentTimeMillis();
            String pageUrlKey = pageKeyOf(source.pageUrl);
            db.beginTransaction();
            try {
                for (String oldCatId : existing) {
                    if (!safeTargets.contains(oldCatId)) {
                        int removed = db.delete(
                                TABLE_VIDEOS,
                                "category_id = ? AND dedupe_key = ?",
                                new String[]{oldCatId, dedupeKey});
                        if (removed > 0) {
                            changed = true;
                        }
                    }
                }
                for (String targetId : safeTargets) {
                    if (targetId == null || targetId.isBlank() || existing.contains(targetId)) {
                        continue;
                    }
                    if (insertVideoLocked(db, targetId.trim(), dedupeKey, pageUrlKey, sourceJson, "", now)) {
                        addedCount++;
                        changed = true;
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        if (changed) {
            notifyListeners();
        }
        return addedCount;
    }

    /** Delete/move specific membership rows only; preserving a video in its other categories. */
    public boolean changeMemberships(List<ArchivedVideo> rows, String destination, boolean undoDelete) {
        if (rows.isEmpty()) return false;
        synchronized (this) {
            if (destination != null && findCategoryById(destination) == null) return false;
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (ArchivedVideo row : rows) {
                    if (row.categoryId.equals(destination)) continue;
                    String target = undoDelete ? row.categoryId : destination;
                    if (target != null) {
                        if (findCategoryById(target) == null) continue;
                        VideoSource source = row.source;
                        boolean added = insertVideoLocked(db, target, dedupeKeyOf(source),
                                pageKeyOf(source.pageUrl), source.toJson().toString(), row.matchedKeyword, row.archivedAt);
                        if (!added && !getCategoryIdsContaining(source).contains(target)) return false;
                    }
                    if (!undoDelete) db.delete(TABLE_VIDEOS, "id = ?", new String[]{row.id});
                }
                db.setTransactionSuccessful();
            } catch (JSONException error) {
                return false;
            } finally {
                db.endTransaction();
            }
        }
        notifyListeners();
        return true;
    }

    public boolean removeArchivedVideo(String archivedRowId) {
        if (archivedRowId == null || archivedRowId.isBlank()) {
            return false;
        }
        boolean deleted;
        synchronized (this) {
            deleted = getWritableDatabase().delete(
                    TABLE_VIDEOS, "id = ?", new String[]{archivedRowId.trim()}) > 0;
        }
        if (deleted) {
            notifyListeners();
        }
        return deleted;
    }

    public int clearCategoryVideos(String categoryId) {
        if (categoryId == null || categoryId.isBlank()) {
            return 0;
        }
        int deleted;
        synchronized (this) {
            deleted = getWritableDatabase().delete(
                    TABLE_VIDEOS, "category_id = ?", new String[]{categoryId.trim()});
        }
        if (deleted > 0) {
            notifyListeners();
        }
        return deleted;
    }

    /** A page can contain several independent streams. Never update by page alone. */
    public boolean updateRefreshedSource(VideoSource oldSource, VideoSource refreshedSource) {
        String oldKey = dedupeKeyOf(oldSource);
        String newKey = dedupeKeyOf(refreshedSource);
        if (oldKey.isEmpty() || newKey.isEmpty() || !oldSource.id.equals(refreshedSource.id)) {
            return false;
        }
        boolean updated;
        synchronized (this) {
            try {
                ContentValues values = new ContentValues();
                values.put("source_json", refreshedSource.toJson().toString());
                values.put("dedupe_key", newKey);
                values.put("page_url_key", pageKeyOf(refreshedSource.pageUrl));
                updated = getWritableDatabase().updateWithOnConflict(TABLE_VIDEOS, values,
                        "dedupe_key = ?", new String[]{oldKey}, SQLiteDatabase.CONFLICT_IGNORE) > 0;
            } catch (JSONException ignored) {
                return false;
            }
        }
        if (updated) {
            notifyListeners();
        }
        return updated;
    }

    // ---- Internal helpers ----

    private boolean insertVideoLocked(SQLiteDatabase db, String categoryId, String dedupeKey,
                                      String pageUrlKey, String sourceJson,
                                      String matchedKeyword, long archivedAt) {
        ContentValues values = new ContentValues();
        values.put("id", UUID.randomUUID().toString());
        values.put("category_id", categoryId);
        values.put("dedupe_key", dedupeKey);
        values.put("page_url_key", pageUrlKey);
        values.put("source_json", sourceJson);
        values.put("matched_keyword", matchedKeyword);
        values.put("archived_at", archivedAt);
        return db.insertWithOnConflict(TABLE_VIDEOS, null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L;
    }

    private int nextSortOrderLocked(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM " + TABLE_CATEGORIES, null)) {
            if (c.moveToFirst()) {
                return c.getInt(0);
            }
        }
        return 0;
    }

    private static VideoCategory categoryFromCursor(Cursor c) {
        List<String> keywords = fromJsonArray(c.getString(2));
        return new VideoCategory(
                c.getString(0),
                c.getString(1),
                keywords,
                c.getInt(3) != 0,
                c.getInt(4),
                c.getLong(5),
                c.getLong(6));
    }

    private static ArchivedVideo videoFromCursor(Cursor c) {
        try {
            VideoSource source = VideoSource.fromJson(new JSONObject(c.getString(2)));
            if (source == null) {
                return null;
            }
            return new ArchivedVideo(
                    c.getString(0),
                    c.getString(1),
                    source,
                    c.getString(3),
                    c.getLong(4));
        } catch (JSONException ignored) {
            return null;
        }
    }

    private static JSONArray toJsonArray(List<String> list) {
        JSONArray array = new JSONArray();
        if (list != null) {
            for (String item : list) {
                array.put(item);
            }
        }
        return array;
    }

    private static List<String> fromJsonArray(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        try {
            JSONArray array = new JSONArray(raw);
            List<String> result = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                String value = array.optString(i, "").trim();
                if (!value.isEmpty()) {
                    result.add(value);
                }
            }
            return result;
        } catch (JSONException ignored) {
            return Collections.emptyList();
        }
    }

    private static String pageKeyOf(String pageUrl) {
        String normalized = UrlNormalizer.normalizePageUrl(pageUrl);
        return normalized.isEmpty() ? "" : "page:" + normalized;
    }

    static String dedupeKeyOf(VideoSource source) {
        if (source == null || source.uri == null) {
            return "";
        }
        if (source.isNetwork()) {
            String mediaFp = UrlNormalizer.normalizeMediaFingerprint(source.uri.toString());
            if (!mediaFp.isEmpty()) {
                String pageKey = pageKeyOf(source.pageUrl);
                return pageKey.isEmpty() ? "media:" + mediaFp
                        : "stream:" + pageKey.length() + ":" + pageKey + mediaFp;
            }
        }
        return "uri:" + source.uri.toString();
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            listener.onArchiveChanged();
        }
    }
}
