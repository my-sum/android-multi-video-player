package com.local.multivideo.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Persists browser settings (bookmarks, search engine, desktop UA, ad-blocker, bubble position).
 */
final class BrowserPrefsStore {
    static final class Bookmark {
        final String title;
        final String url;

        Bookmark(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    static final class HistoryEntry {
        final String title;
        final String url;
        final long visitedAt;

        HistoryEntry(String title, String url, long visitedAt) {
            this.title = title;
            this.url = url;
            this.visitedAt = visitedAt;
        }
    }

    static final int ENGINE_BING = 0;
    static final int ENGINE_BAIDU = 1;
    static final int ENGINE_GOOGLE = 2;

    private static final String PREFS = "browser_workspace_prefs";
    private static final String KEY_BOOKMARKS = "bookmarks_v1";
    private static final String KEY_HISTORY_LEGACY = "history_v1";
    private static final String KEY_ENGINE = "search_engine";
    private static final String KEY_DESKTOP_UA = "desktop_ua";
    private static final String KEY_AD_BLOCK = "ad_block";
    private static final String KEY_BUBBLE_X = "bubble_x_ratio";
    private static final String KEY_BUBBLE_Y = "bubble_y_ratio";
    private static final String KEY_TAB_SESSION = "tab_session_v1";

    private final SharedPreferences prefs;
    private final BrowserHistoryStore historyStore;

    BrowserPrefsStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.historyStore = BrowserHistoryStore.get(context);
        migrateLegacyHistoryIfNeeded();
    }

    int getSearchEngine() {
        return prefs.getInt(KEY_ENGINE, ENGINE_BING);
    }

    void setSearchEngine(int engine) {
        prefs.edit().putInt(KEY_ENGINE, engine).apply();
    }

    String buildSearchUrl(String query) {
        String encoded = Uri.encode(query.trim());
        return switch (getSearchEngine()) {
            case ENGINE_BAIDU -> "https://m.baidu.com/s?word=" + encoded;
            case ENGINE_GOOGLE -> "https://www.google.com/search?q=" + encoded;
            default -> "https://cn.bing.com/search?q=" + encoded;
        };
    }

    String getSearchEngineName() {
        return switch (getSearchEngine()) {
            case ENGINE_BAIDU -> "百度";
            case ENGINE_GOOGLE -> "Google";
            default -> "必应";
        };
    }

    boolean isDesktopUa() {
        return prefs.getBoolean(KEY_DESKTOP_UA, false);
    }

    void setDesktopUa(boolean desktop) {
        prefs.edit().putBoolean(KEY_DESKTOP_UA, desktop).apply();
    }

    boolean isAdBlockEnabled() {
        return prefs.getBoolean(KEY_AD_BLOCK, true);
    }

    void setAdBlockEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AD_BLOCK, enabled).apply();
    }

    float getBubbleXRatio() {
        return prefs.getFloat(KEY_BUBBLE_X, 1.0f);
    }

    float getBubbleYRatio() {
        return prefs.getFloat(KEY_BUBBLE_Y, 0.56f);
    }

    void saveBubblePosition(float xRatio, float yRatio) {
        prefs.edit()
                .putFloat(KEY_BUBBLE_X, Math.max(0f, Math.min(1f, xRatio)))
                .putFloat(KEY_BUBBLE_Y, Math.max(0f, Math.min(1f, yRatio)))
                .apply();
    }

    List<Bookmark> getBookmarks() {
        String raw = prefs.getString(KEY_BOOKMARKS, null);
        if (raw == null) {
            List<Bookmark> defaults = defaultBookmarks();
            saveBookmarks(defaults);
            return defaults;
        }
        List<Bookmark> list = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) {
                    continue;
                }
                String title = obj.optString("title", "");
                String url = obj.optString("url", "");
                if (!url.isBlank()) {
                    list.add(new Bookmark(title.isBlank() ? url : title, url));
                }
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    boolean isBookmarked(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        for (Bookmark b : getBookmarks()) {
            if (url.equalsIgnoreCase(b.url)) {
                return true;
            }
        }
        return false;
    }

    boolean addBookmark(String title, String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        List<Bookmark> list = getBookmarks();
        for (Bookmark b : list) {
            if (url.equalsIgnoreCase(b.url)) {
                return false;
            }
        }
        String cleanTitle = (title == null || title.isBlank()) ? hostOrUrl(url) : title.trim();
        list.add(new Bookmark(cleanTitle, url.trim()));
        saveBookmarks(list);
        return true;
    }

    void removeBookmark(String url) {
        if (url == null) {
            return;
        }
        List<Bookmark> list = getBookmarks();
        list.removeIf(b -> url.equalsIgnoreCase(b.url));
        saveBookmarks(list);
    }

    private void saveBookmarks(List<Bookmark> list) {
        JSONArray array = new JSONArray();
        for (Bookmark b : list) {
            try {
                JSONObject obj = new JSONObject();
                obj.put("title", b.title);
                obj.put("url", b.url);
                array.put(obj);
            } catch (JSONException ignored) {
            }
        }
        prefs.edit().putString(KEY_BOOKMARKS, array.toString()).apply();
    }

    List<HistoryEntry> getHistory() {
        return searchHistory(null);
    }

    List<HistoryEntry> getRecentHistory(int limit) {
        return toHistoryEntries(historyStore.getRecent(limit));
    }

    List<HistoryEntry> searchHistory(String keyword) {
        return toHistoryEntries(historyStore.search(keyword));
    }

    int getHistoryCount() {
        return historyStore.count();
    }

    void recordHistory(String title, String url) {
        historyStore.record(title, url);
    }

    void recordHistoryAsync(String title, String url) {
        historyStore.recordAsync(title, url);
    }

    void removeHistory(String url) {
        historyStore.remove(url);
    }

    void removeHistoryAsync(String url, Runnable onDone) {
        BrowserHistoryStore.runAsync(() -> {
            historyStore.remove(url);
            if (onDone != null) {
                onDone.run();
            }
        });
    }

    void clearHistory() {
        historyStore.clear();
    }

    void clearHistoryAsync(Runnable onDone) {
        BrowserHistoryStore.runAsync(() -> {
            historyStore.clear();
            if (onDone != null) {
                onDone.run();
            }
        });
    }

    void runHistoryIoAsync(Runnable task) {
        BrowserHistoryStore.runAsync(task);
    }

    void saveTabSession(List<TabSessionCodec.TabRecord> tabs, int activeIndex) {
        String encoded = TabSessionCodec.encode(tabs, activeIndex);
        prefs.edit().putString(KEY_TAB_SESSION, encoded).apply();
    }

    TabSessionCodec.TabSession loadTabSession() {
        String raw = prefs.getString(KEY_TAB_SESSION, null);
        return TabSessionCodec.decode(raw);
    }

    void clearTabSession() {
        prefs.edit().remove(KEY_TAB_SESSION).apply();
    }

    private void migrateLegacyHistoryIfNeeded() {
        final String raw = prefs.getString(KEY_HISTORY_LEGACY, null);
        if (raw == null || raw.isBlank()) {
            return;
        }
        prefs.edit().remove(KEY_HISTORY_LEGACY).apply();
        BrowserHistoryStore.runAsync(() -> {
            try {
                JSONArray array = new JSONArray(raw);
                for (int i = array.length() - 1; i >= 0; i--) {
                    JSONObject obj = array.optJSONObject(i);
                    if (obj == null) {
                        continue;
                    }
                    String url = obj.optString("url", "");
                    if (!url.isBlank()) {
                        historyStore.record(obj.optString("title", ""), url, obj.optLong("visitedAt", 0L));
                    }
                }
            } catch (JSONException ignored) {
            }
        });
    }

    private static List<HistoryEntry> toHistoryEntries(List<BrowserHistoryStore.Entry> entries) {
        List<HistoryEntry> list = new ArrayList<>(entries.size());
        for (BrowserHistoryStore.Entry e : entries) {
            list.add(new HistoryEntry(e.title, e.url, e.visitedAt));
        }
        return list;
    }

    private static List<Bookmark> defaultBookmarks() {
        List<Bookmark> list = new ArrayList<>();
        list.add(new Bookmark("必应搜索", "https://cn.bing.com"));
        list.add(new Bookmark("百度", "https://m.baidu.com"));
        list.add(new Bookmark("哔哩哔哩", "https://m.bilibili.com"));
        list.add(new Bookmark("YouTube", "https://m.youtube.com"));
        return list;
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
