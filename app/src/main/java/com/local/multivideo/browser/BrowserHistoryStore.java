package com.local.multivideo.browser;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unlimited local SQLite store for browser history with indexed ordering and keyword search.
 */
final class BrowserHistoryStore extends SQLiteOpenHelper {
    static final class Entry {
        final String title;
        final String url;
        final long visitedAt;

        Entry(String title, String url, long visitedAt) {
            this.title = title;
            this.url = url;
            this.visitedAt = visitedAt;
        }
    }

    private static final String DB_NAME = "browser_history.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "history";

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "browser-history-io");
        t.setDaemon(true);
        return t;
    });

    private static volatile BrowserHistoryStore instance;
    private final Object writeLock = new Object();

    static BrowserHistoryStore get(Context context) {
        if (instance == null) {
            synchronized (BrowserHistoryStore.class) {
                if (instance == null) {
                    instance = new BrowserHistoryStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private BrowserHistoryStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.enableWriteAheadLogging();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "url_key TEXT PRIMARY KEY, "
                + "url TEXT NOT NULL, "
                + "title TEXT NOT NULL, "
                + "visited_at INTEGER NOT NULL)");
        ensureIndexes(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
    }

    private static void ensureIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_visited_at ON " + TABLE + " (visited_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_url ON " + TABLE + " (url)");
    }

    static void runAsync(Runnable task) {
        if (task == null) {
            return;
        }
        IO_EXECUTOR.execute(() -> {
            try {
                task.run();
            } catch (Exception ignored) {
            }
        });
    }

    void recordAsync(String title, String url) {
        final long now = System.currentTimeMillis();
        runAsync(() -> record(title, url, now));
    }

    void record(String title, String url, long visitedAt) {
        if (url == null) {
            return;
        }
        String cleanUrl = url.trim();
        if (cleanUrl.isEmpty() || "about:blank".equalsIgnoreCase(cleanUrl)) {
            return;
        }
        String lower = cleanUrl.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return;
        }
        synchronized (writeLock) {
            SQLiteDatabase db = getWritableDatabase();
            String existingTitle = null;
            try (Cursor c = db.query(TABLE, new String[]{"title"}, "url_key = ?", new String[]{lower},
                    null, null, null, "1")) {
                if (c.moveToFirst()) {
                    existingTitle = c.getString(0);
                }
            }
            String cleanTitle;
            if (title != null && !title.isBlank() && !"about:blank".equalsIgnoreCase(title.trim())) {
                cleanTitle = title.trim();
            } else if (existingTitle != null && !existingTitle.isBlank()) {
                cleanTitle = existingTitle;
            } else {
                cleanTitle = hostOrUrl(cleanUrl);
            }

            ContentValues values = new ContentValues();
            values.put("url_key", lower);
            values.put("url", cleanUrl);
            values.put("title", cleanTitle);
            values.put("visited_at", visitedAt > 0L ? visitedAt : System.currentTimeMillis());
            db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    void record(String title, String url) {
        record(title, url, System.currentTimeMillis());
    }

    List<Entry> getRecent(int limit) {
        return query(null, limit);
    }

    List<Entry> search(String keyword) {
        return query(keyword, -1);
    }

    int count() {
        return (int) DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE);
    }

    void remove(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        String key = url.trim().toLowerCase(Locale.ROOT);
        synchronized (writeLock) {
            getWritableDatabase().delete(TABLE, "url_key = ?", new String[]{key});
        }
    }

    void clear() {
        synchronized (writeLock) {
            getWritableDatabase().delete(TABLE, null, null);
        }
    }

    private List<Entry> query(String keyword, int limit) {
        List<Entry> results = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String selection = null;
        String[] args = null;
        if (keyword != null && !keyword.trim().isEmpty()) {
            String escaped = escapeLike(keyword.trim().toLowerCase(Locale.ROOT));
            String pattern = "%" + escaped + "%";
            selection = "LOWER(title) LIKE ? ESCAPE '\\' OR url_key LIKE ? ESCAPE '\\'";
            args = new String[]{pattern, pattern};
        }
        String limitStr = limit > 0 ? String.valueOf(limit) : null;
        try (Cursor c = db.query(TABLE, new String[]{"title", "url", "visited_at"},
                selection, args, null, null, "visited_at DESC", limitStr)) {
            while (c.moveToNext()) {
                results.add(new Entry(c.getString(0), c.getString(1), c.getLong(2)));
            }
        }
        return results;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static String hostOrUrl(String url) {
        try {
            String host = Uri.parse(url).getHost();
            if (host != null && !host.isBlank()) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Exception ignored) {
        }
        return url;
    }
}
