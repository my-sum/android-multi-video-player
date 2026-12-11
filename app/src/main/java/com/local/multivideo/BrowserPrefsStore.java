package com.local.multivideo;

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

    static final int ENGINE_BING = 0;
    static final int ENGINE_BAIDU = 1;
    static final int ENGINE_GOOGLE = 2;

    private static final String PREFS = "browser_workspace_prefs";
    private static final String KEY_BOOKMARKS = "bookmarks_v1";
    private static final String KEY_ENGINE = "search_engine";
    private static final String KEY_DESKTOP_UA = "desktop_ua";
    private static final String KEY_AD_BLOCK = "ad_block";
    private static final String KEY_BUBBLE_X = "bubble_x_ratio";
    private static final String KEY_BUBBLE_Y = "bubble_y_ratio";

    private final SharedPreferences prefs;

    BrowserPrefsStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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
