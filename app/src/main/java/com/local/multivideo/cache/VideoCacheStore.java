package com.local.multivideo.cache;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.local.multivideo.core.VideoSource;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Persistent SQLite index and local folder store for offline-cached network videos.
 *
 * <p>Files are stored under {@code Android/data/<pkg>/files/video_cache/} (with internal fallback)
 * and indexed by normalized media fingerprint so token/CDN refreshes resolve to the same cache.
 */
public final class VideoCacheStore extends SQLiteOpenHelper {
    public interface Listener {
        void onCacheChanged();
    }

    private static final String DB_NAME = "video_cache.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "cached_videos";
    private static final String PREFS_NAME = "video_cache_prefs";
    private static final String KEY_AUTO_CACHE = "auto_cache_enabled";

    private static volatile VideoCacheStore instance;

    private final Context appContext;
    private final SharedPreferences prefs;
    private final File cacheRoot;
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean notifyPending;
    private final Runnable notifyTask = () -> {
        notifyPending = false;
        for (Listener listener : listeners) {
            listener.onCacheChanged();
        }
    };

    private VideoCacheStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.cacheRoot = resolveCacheDir(appContext);
        ensureNomedia(cacheRoot);
        reconcileOnInit();
    }

    public static VideoCacheStore get(Context context) {
        if (instance == null) {
            synchronized (VideoCacheStore.class) {
                if (instance == null) {
                    instance = new VideoCacheStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private static File resolveCacheDir(Context context) {
        File ext = context.getExternalFilesDir("video_cache");
        File dir = ext != null ? ext : new File(context.getFilesDir(), "video_cache");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static void ensureNomedia(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File nomedia = new File(dir, ".nomedia");
        if (!nomedia.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                nomedia.createNewFile();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.enableWriteAheadLogging();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE IF NOT EXISTS cached_videos (
                    cache_key TEXT PRIMARY KEY,
                    source_id TEXT NOT NULL,
                    remote_uri TEXT NOT NULL,
                    title TEXT NOT NULL,
                    mime_type TEXT,
                    format TEXT NOT NULL,
                    page_url TEXT,
                    local_path TEXT,
                    is_directory INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL,
                    progress INTEGER NOT NULL DEFAULT 0,
                    bytes_downloaded INTEGER NOT NULL DEFAULT 0,
                    total_bytes INTEGER NOT NULL DEFAULT -1,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_accessed_at INTEGER NOT NULL,
                    error_message TEXT,
                    source_json TEXT
                )
                """);
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cached_status ON cached_videos(status)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cached_updated ON cached_videos(updated_at)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cached_source_id ON cached_videos(source_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cached_status_created ON cached_videos(status, created_at ASC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
    }

    public File getCacheDir() {
        if (!cacheRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheRoot.mkdirs();
            ensureNomedia(cacheRoot);
        }
        return cacheRoot;
    }

    public String getCacheDirDisplayPath() {
        return getCacheDir().getAbsolutePath();
    }

    public boolean isAutoCacheEnabled() {
        return prefs.getBoolean(KEY_AUTO_CACHE, true);
    }

    public void setAutoCacheEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_CACHE, enabled).apply();
        notifyListenersImmediate();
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

    public synchronized VideoCacheEntry getByKey(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return null;
        }
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "cache_key = ?", new String[]{cacheKey}, null, null, null)) {
            if (c.moveToFirst()) {
                return readEntry(c);
            }
        }
        return null;
    }

    public synchronized VideoCacheEntry findBySource(VideoSource source) {
        if (source == null || source.uri == null || !source.isNetwork()) {
            return null;
        }
        String key = VideoCacheKey.keyFor(source);
        if (!key.isBlank()) {
            VideoCacheEntry entry = getByKey(key);
            if (entry != null) {
                return entry;
            }
        }
        if (source.id != null && !source.id.isBlank()) {
            try (Cursor c = getReadableDatabase().query(
                    TABLE, null, "source_id = ?", new String[]{source.id}, null, null, null)) {
                if (c.moveToFirst()) {
                    return readEntry(c);
                }
            }
        }
        return null;
    }

    /**
     * Resolves a ready, on-disk local URI for playback or preview. Returns {@code null}
     * if this source is not yet completely cached on disk.
     */
    public Uri resolvePlayableUri(VideoSource source) {
        VideoCacheEntry entry = findBySource(source);
        if (entry == null) {
            return null;
        }
        Uri local = entry.playableUri();
        if (local == null) {
            if (entry.status == VideoCacheEntry.Status.READY) {
                markMissingFile(entry.cacheKey);
            }
            return null;
        }
        touchLastAccessed(entry.cacheKey);
        return local;
    }

    public boolean isReady(VideoSource source) {
        VideoCacheEntry entry = findBySource(source);
        return entry != null && entry.isReadyOnDisk();
    }

    public synchronized List<VideoCacheEntry> getAll() {
        List<VideoCacheEntry> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, null, null, null, null, "updated_at DESC")) {
            while (c.moveToNext()) {
                result.add(readEntry(c));
            }
        }
        return Collections.unmodifiableList(result);
    }

    /** Batch snapshot of all cache entries keyed by {@code cacheKey} to avoid N+1 list lookups. */
    public synchronized Map<String, VideoCacheEntry> getAllEntriesByKey() {
        Map<String, VideoCacheEntry> result = new HashMap<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, null, null, null, null, null)) {
            while (c.moveToNext()) {
                VideoCacheEntry entry = readEntry(c);
                result.put(entry.cacheKey, entry);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /** Batch snapshot of all ready-on-disk cache keys to avoid N+1 SQLite queries during filtering. */
    public synchronized Set<String> getReadyCacheKeys() {
        Set<String> keys = new HashSet<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE,
                new String[]{"cache_key", "local_path"},
                "status = ?",
                new String[]{VideoCacheEntry.Status.READY.name()},
                null, null, null)) {
            while (c.moveToNext()) {
                String key = c.getString(0);
                String path = c.getString(1);
                if (key != null && !key.isBlank() && path != null && !path.isBlank()) {
                    File f = new File(path);
                    if (f.exists() && f.isFile() && f.length() > 0L) {
                        keys.add(key);
                    }
                }
            }
        }
        return Collections.unmodifiableSet(keys);
    }

    public synchronized List<VideoCacheEntry> getByStatus(VideoCacheEntry.Status status) {
        if (status == null) {
            return Collections.emptyList();
        }
        List<VideoCacheEntry> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "status = ?", new String[]{status.name()}, null, null, "created_at ASC")) {
            while (c.moveToNext()) {
                result.add(readEntry(c));
            }
        }
        return Collections.unmodifiableList(result);
    }

    public synchronized VideoCacheEntry upsertPending(VideoSource source, VideoCacheEntry.Status targetStatus) {
        if (source == null || source.uri == null || !source.isNetwork()) {
            return null;
        }
        String key = VideoCacheKey.keyFor(source);
        if (key.isBlank()) {
            return null;
        }
        long now = System.currentTimeMillis();
        VideoCacheEntry existing = getByKey(key);
        if (existing != null && existing.isReadyOnDisk()) {
            return existing;
        }
        String json = serializeSource(source);
        ContentValues cv = new ContentValues();
        cv.put("cache_key", key);
        cv.put("source_id", source.id);
        cv.put("remote_uri", source.uri.toString());
        cv.put("title", source.title);
        cv.put("mime_type", source.mimeType);
        cv.put("format", source.formatBadge());
        cv.put("page_url", source.pageUrl);
        cv.put("status", targetStatus.name());
        cv.put("updated_at", now);
        cv.put("error_message", "");
        cv.put("source_json", json);
        if (existing == null) {
            cv.put("local_path", (String) null);
            cv.put("is_directory", 0);
            cv.put("progress", 0);
            cv.put("bytes_downloaded", 0L);
            cv.put("total_bytes", -1L);
            cv.put("created_at", now);
            cv.put("last_accessed_at", now);
            getWritableDatabase().insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } else {
            getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{key});
        }
        VideoCacheEntry saved = getByKey(key);
        notifyListenersImmediate();
        return saved;
    }

    public synchronized void updateSourceMetadata(String cacheKey, VideoSource updated) {
        if (cacheKey == null || cacheKey.isBlank() || updated == null || updated.uri == null) {
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put("remote_uri", updated.uri.toString());
        cv.put("title", updated.title);
        cv.put("mime_type", updated.mimeType);
        cv.put("format", updated.formatBadge());
        cv.put("page_url", updated.pageUrl);
        cv.put("source_json", serializeSource(updated));
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
    }

    public synchronized void updateProgress(
            String cacheKey,
            String localPath,
            boolean isDirectory,
            int progress,
            long bytesDownloaded,
            long totalBytes) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put("status", VideoCacheEntry.Status.DOWNLOADING.name());
        if (localPath != null) {
            cv.put("local_path", localPath);
            cv.put("is_directory", isDirectory ? 1 : 0);
        }
        cv.put("progress", Math.max(0, Math.min(100, progress)));
        cv.put("bytes_downloaded", Math.max(0L, bytesDownloaded));
        cv.put("total_bytes", totalBytes);
        cv.put("updated_at", System.currentTimeMillis());
        cv.put("error_message", "");
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
        notifyListenersThrottled();
    }

    /**
     * Flushes progress/byte counters immediately on pause, cancel, or failure without clobbering status.
     */
    public synchronized void updateProgressSnapshot(
            String cacheKey,
            String localPath,
            boolean isDirectory,
            int progress,
            long bytesDownloaded,
            long totalBytes) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        ContentValues cv = new ContentValues();
        if (localPath != null) {
            cv.put("local_path", localPath);
            cv.put("is_directory", isDirectory ? 1 : 0);
        }
        cv.put("progress", Math.max(0, Math.min(100, progress)));
        cv.put("bytes_downloaded", Math.max(0L, bytesDownloaded));
        cv.put("total_bytes", totalBytes);
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
    }

    public synchronized void markReady(
            String cacheKey,
            String localPath,
            boolean isDirectory,
            String formatOverride,
            long totalBytes) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("status", VideoCacheEntry.Status.READY.name());
        cv.put("local_path", localPath);
        cv.put("is_directory", isDirectory ? 1 : 0);
        if (formatOverride != null && !formatOverride.isBlank()) {
            cv.put("format", formatOverride);
        }
        cv.put("progress", 100);
        cv.put("bytes_downloaded", Math.max(0L, totalBytes));
        cv.put("total_bytes", Math.max(0L, totalBytes));
        cv.put("updated_at", now);
        cv.put("last_accessed_at", now);
        cv.put("error_message", "");
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
        notifyListenersImmediate();
    }

    public synchronized void markStatus(String cacheKey, VideoCacheEntry.Status status, String errorMessage) {
        if (cacheKey == null || cacheKey.isBlank() || status == null) {
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put("status", status.name());
        cv.put("updated_at", System.currentTimeMillis());
        cv.put("error_message", errorMessage == null ? "" : errorMessage);
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
        notifyListenersImmediate();
    }

    public synchronized void touchLastAccessed(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put("last_accessed_at", System.currentTimeMillis());
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
    }

    private synchronized void markMissingFile(String cacheKey) {
        ContentValues cv = new ContentValues();
        cv.put("status", VideoCacheEntry.Status.FAILED.name());
        cv.put("progress", 0);
        cv.put("bytes_downloaded", 0L);
        cv.put("error_message", "本地缓存文件不存在");
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(TABLE, cv, "cache_key = ?", new String[]{cacheKey});
        notifyListenersImmediate();
    }

    public synchronized boolean deleteEntry(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return false;
        }
        VideoCacheEntry entry = getByKey(cacheKey);
        int rows = getWritableDatabase().delete(TABLE, "cache_key = ?", new String[]{cacheKey});
        deleteFilesForEntry(cacheKey, entry);
        if (rows > 0 || entry != null) {
            notifyListenersImmediate();
            return true;
        }
        return false;
    }

    public synchronized int deleteEntries(Collection<String> cacheKeys) {
        if (cacheKeys == null || cacheKeys.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String key : cacheKeys) {
                if (key == null || key.isBlank()) {
                    continue;
                }
                VideoCacheEntry entry = getByKey(key);
                int rows = db.delete(TABLE, "cache_key = ?", new String[]{key});
                deleteFilesForEntry(key, entry);
                if (rows > 0) {
                    deleted++;
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (deleted > 0) {
            notifyListenersImmediate();
        }
        return deleted;
    }

    public synchronized int clearAll() {
        List<VideoCacheEntry> all = getAll();
        int count = getWritableDatabase().delete(TABLE, null, null);
        File[] children = getCacheDir().listFiles();
        if (children != null) {
            for (File child : children) {
                if (".nomedia".equals(child.getName())) {
                    continue;
                }
                deleteRecursive(child);
            }
        }
        ensureNomedia(getCacheDir());
        if (count > 0 || !all.isEmpty()) {
            notifyListenersImmediate();
        }
        return count;
    }

    public synchronized CacheSummary getSummary() {
        int total = 0;
        int ready = 0;
        int active = 0;
        int waitingWifi = 0;
        int failed = 0;
        long totalBytes = 0L;
        try (Cursor c = getReadableDatabase().query(
                TABLE,
                new String[]{"status", "bytes_downloaded", "total_bytes"},
                null, null, null, null, null)) {
            while (c.moveToNext()) {
                total++;
                VideoCacheEntry.Status st = VideoCacheEntry.parseStatus(c.getString(0));
                long downloaded = Math.max(0L, c.getLong(1));
                switch (st) {
                    case READY -> {
                        ready++;
                        totalBytes += downloaded;
                    }
                    case DOWNLOADING, QUEUED -> {
                        active++;
                        totalBytes += downloaded;
                    }
                    case WAITING_WIFI -> {
                        waitingWifi++;
                        totalBytes += downloaded;
                    }
                    case FAILED -> {
                        failed++;
                        totalBytes += downloaded;
                    }
                    case PAUSED, SKIPPED -> totalBytes += downloaded;
                }
            }
        }
        return new CacheSummary(total, ready, active, waitingWifi, failed, totalBytes);
    }

    public static final class CacheSummary {
        public final int totalCount;
        public final int readyCount;
        public final int activeCount;
        public final int waitingWifiCount;
        public final int failedCount;
        public final long totalBytes;

        public CacheSummary(int totalCount, int readyCount, int activeCount,
                            int waitingWifiCount, int failedCount, long totalBytes) {
            this.totalCount = totalCount;
            this.readyCount = readyCount;
            this.activeCount = activeCount;
            this.waitingWifiCount = waitingWifiCount;
            this.failedCount = failedCount;
            this.totalBytes = totalBytes;
        }
    }

    private void deleteFilesForEntry(String cacheKey, VideoCacheEntry entry) {
        if (entry != null) {
            File target = entry.storageTarget(getCacheDir());
            if (target != null && target.exists()) {
                deleteRecursive(target);
            }
        }
        // Also remove any leftover .part or folder matching cacheKey
        File[] children = getCacheDir().listFiles();
        if (children != null) {
            for (File child : children) {
                String name = child.getName();
                if (name.equals(cacheKey) || name.startsWith(cacheKey + ".")) {
                    deleteRecursive(child);
                }
            }
        }
    }

    public static void deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    public static long computeDiskSize(File file) {
        if (file == null || !file.exists()) {
            return 0L;
        }
        if (file.isFile()) {
            return file.length();
        }
        long sum = 0L;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                sum += computeDiskSize(child);
            }
        }
        return sum;
    }

    private synchronized void reconcileOnInit() {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        // Reset interrupted downloads from a killed process to PAUSED so resume/retry is clean.
        ContentValues reset = new ContentValues();
        reset.put("status", VideoCacheEntry.Status.PAUSED.name());
        reset.put("updated_at", now);
        db.update(TABLE, reset, "status = ?", new String[]{VideoCacheEntry.Status.DOWNLOADING.name()});

        // Verify READY entries actually exist on disk.
        List<String> missingKeys = new ArrayList<>();
        try (Cursor c = db.query(TABLE, new String[]{"cache_key", "local_path"},
                "status = ?", new String[]{VideoCacheEntry.Status.READY.name()}, null, null, null)) {
            while (c.moveToNext()) {
                String key = c.getString(0);
                String path = c.getString(1);
                if (path == null || path.isBlank() || !new File(path).exists()) {
                    missingKeys.add(key);
                }
            }
        }
        for (String key : missingKeys) {
            ContentValues broken = new ContentValues();
            broken.put("status", VideoCacheEntry.Status.FAILED.name());
            broken.put("progress", 0);
            broken.put("bytes_downloaded", 0L);
            broken.put("error_message", "本地缓存文件已丢失");
            broken.put("updated_at", now);
            db.update(TABLE, broken, "cache_key = ?", new String[]{key});
        }
    }

    private static VideoCacheEntry readEntry(Cursor c) {
        return new VideoCacheEntry(
                c.getString(0),
                c.getString(1),
                c.getString(2),
                c.getString(3),
                c.getString(4),
                c.getString(5),
                c.getString(6),
                c.getString(7),
                c.getInt(8) != 0,
                VideoCacheEntry.parseStatus(c.getString(9)),
                c.getInt(10),
                c.getLong(11),
                c.getLong(12),
                c.getLong(13),
                c.getLong(14),
                c.getLong(15),
                c.getString(16),
                c.getString(17));
    }

    private static String serializeSource(VideoSource source) {
        try {
            return source.toJson().toString();
        } catch (JSONException ignored) {
            return "";
        }
    }

    private void notifyListenersImmediate() {
        mainHandler.removeCallbacks(notifyTask);
        notifyPending = false;
        mainHandler.post(notifyTask);
    }

    private void notifyListenersThrottled() {
        if (notifyPending) {
            return;
        }
        notifyPending = true;
        mainHandler.postDelayed(notifyTask, 350L);
    }
}
