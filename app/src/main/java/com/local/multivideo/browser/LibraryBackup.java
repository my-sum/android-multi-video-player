package com.local.multivideo.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.Toast;
import com.local.multivideo.R;
import com.local.multivideo.archive.*;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.DiscoveryConfigStore;
import com.local.multivideo.discovery.DiscoverySeed;
import com.local.multivideo.player.PlaylistStore;
import com.local.multivideo.player.CanvasLimit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LibraryBackup {
    private static final int EXPORT = 6401, IMPORT = 6402, MAX = 16 * 1024 * 1024;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Map<String, List<String>> OPTIONS = Map.of(
            "display", List.of("show_controls","show_titles","show_bottom_bar","show_toolbar",
                    "snap_to_edges","always_show_resize","swipe_video","canvas_landscape","canvas_portrait", CanvasLimit.KEY),
            "browser_workspace_prefs", List.of("search_engine","desktop_ua","ad_block"),
            "discovery_limits", List.of("wifi","battery"),
            "discovery_filters", List.of("hosts","words","categories"));

    public static void show(Activity activity) {
        new AlertDialog.Builder(activity).setTitle(R.string.library_backup)
                .setMessage(R.string.backup_notice)
                .setPositiveButton(R.string.backup_export,(d,w) -> {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                            .putExtra(Intent.EXTRA_TITLE,"多鸟备份.json");
                    activity.startActivityForResult(intent,EXPORT);
                }).setNeutralButton(R.string.backup_import,(d,w) ->
                        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),IMPORT))
                .setNegativeButton(R.string.cancel,null).show();
    }

    public static boolean handle(Activity activity, int request, int result, Intent data) {
        if (request != EXPORT && request != IMPORT) return false;
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        Uri file = data.getData();
        Context app = activity.getApplicationContext();
        worker.execute(() -> {
            try {
                if (request == EXPORT) {
                    byte[] bytes = exportData(app).toString().getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > MAX) throw new IOException();
                    try (OutputStream out = app.getContentResolver().openOutputStream(file,"wt")) {
                        if (out == null) throw new IOException();
                        out.write(bytes);
                    }
                    message(activity, R.string.backup_ok);
                } else {
                    JSONObject json;
                    try (InputStream in = app.getContentResolver().openInputStream(file)) {
                        if (in == null) throw new IOException();
                        byte[] bytes = in.readNBytes(MAX + 1);
                        if (bytes.length > MAX) throw new IOException();
                        json = new JSONObject(new String(bytes,StandardCharsets.UTF_8));
                    }
                    if (!"duoniao/1".equals(json.optString("format"))) throw new IOException();
                    String description = activity.getString(R.string.backup_confirmation,
                            json.getJSONArray("playlist").length(),json.getJSONArray("categories").length(),
                            json.getJSONArray("bookmarks").length(),json.getJSONArray("seeds").length());
                    validate(json);
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        new AlertDialog.Builder(activity).setTitle(R.string.backup_import).setMessage(description)
                                .setPositiveButton(R.string.confirm,(d,w) -> worker.execute(() -> {
                                    try {
                                        merge(app,json);
                                        message(activity,R.string.backup_restored);
                                        activity.runOnUiThread(() -> {
                                            if (!activity.isDestroyed() && !activity.isFinishing()) activity.recreate();
                                        });
                                    } catch (Exception error) { message(activity,R.string.backup_merge_error); }
                                })).setNegativeButton(R.string.cancel,null).show();
                    });
                }
            } catch (Exception error) { message(activity,R.string.backup_error); }
        });
        return true;
    }

    private static void message(Activity a, int res) {
        a.runOnUiThread(() -> Toast.makeText(a.getApplicationContext(),res,Toast.LENGTH_LONG).show());
    }

    private static String clean(String raw) {
        if (raw == null || raw.isBlank()) return "";
        Uri u = Uri.parse(raw);
        if ("content".equals(u.getScheme())) return raw;
        if (!isWeb(raw)) return "";
        Uri.Builder result = u.buildUpon().clearQuery().fragment(null);
        for (String key : u.getQueryParameterNames()) {
            if (key.toLowerCase(Locale.ROOT).matches(".*(token|secret|pass|authorization|credential|sig|session|auth|cookie|key|expires|nonce|policy|jwt|access|ticket|hdnts|hdnea).*")) continue;
            for (String value : u.getQueryParameters(key)) result.appendQueryParameter(key,value);
        }
        return result.build().toString();
    }

    private static boolean isWeb(String url) {
        if (url == null || url.isBlank()) return false;
        Uri u = Uri.parse(url);
        return ("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))
                && u.getHost() != null && u.getUserInfo() == null;
    }

    private static JSONObject encode(VideoSource source) throws JSONException {
        String uri = clean(source.uri.toString());
        if (uri.isBlank()) return null;
        return new JSONObject().put("uri",uri).put("title", source.title).put("mimeType",source.mimeType)
                .put("pageUrl", clean(source.pageUrl));
    }

    private static JSONArray encodeAll(List<VideoSource> sources) throws JSONException {
        JSONArray list = new JSONArray();
        for (VideoSource source : sources) {
            JSONObject v = encode(source);
            if (v != null) list.put(v);
        }
        return list;
    }

    static JSONObject exportData(Context c) throws JSONException {
        JSONObject root = new JSONObject().put("format","duoniao/1");
        root.put("playlist",encodeAll(PlaylistStore.get(c).getAll()));
        CategoryArchiveStore archive = CategoryArchiveStore.get(c);
        JSONArray categories = new JSONArray();
        for (VideoCategory category : archive.getCategories()) {
            List<VideoSource> videos = new ArrayList<>();
            for (ArchivedVideo row : archive.getVideosInCategory(category.id,"")) videos.add(row.source);
            categories.put(new JSONObject().put("name",category.name).put("keywords",new JSONArray(category.keywords))
                    .put("auto",category.autoArchiveEnabled).put("videos",encodeAll(videos)));
        }
        root.put("categories",categories);
        JSONArray marks = new JSONArray();
        for (var mark : new BrowserPrefsStore(c).getBookmarks()) {
            String url = clean(mark.url);
            if (isWeb(url)) marks.put(new JSONObject().put("title",mark.title).put("url",url));
        }
        root.put("bookmarks",marks);
        DiscoveryConfigStore config = DiscoveryConfigStore.get(c);
        root.put("discovery",config.getSettings().toJson());
        JSONArray seeds = new JSONArray();
        for (DiscoverySeed seed : config.getAll()) {
            String url = clean(seed.startUrl);
            if (isWeb(url)) seeds.put(seed.toJson().put("startUrl",url));
        }
        root.put("seeds",seeds);
        for (var group : OPTIONS.entrySet()) {
            JSONObject entries = new JSONObject();
            Map<String,?> values = c.getSharedPreferences(group.getKey(),0).getAll();
            for (String key : group.getValue()) {
                Object value = values.get(key);
                if (value != null) entries.put(key,value instanceof Set<?> set ? new JSONArray(set) : value);
            }
            root.put(group.getKey(),entries);
        }
        return root;
    }

    private static List<String> values(JSONArray array) throws JSONException {
        List<String> result = new ArrayList<>();
        for (int i=0; i<array.length(); i++) result.add(array.getString(i));
        return result;
    }

    private static List<VideoSource> decode(JSONArray data) throws JSONException {
        List<VideoSource> rows = new ArrayList<>();
        for (int i=0; i<data.length(); i++) {
            JSONObject item = data.getJSONObject(i);
            String raw = item.getString("uri");
            if (isWeb(raw)) {
                String page = item.optString("pageUrl");
                rows.add(VideoSource.web(raw,item.optString("title"),item.optString("mimeType",null),
                        null,isWeb(page) ? page : null,null));
            } else if ("content".equals(Uri.parse(raw).getScheme())) {
                rows.add(VideoSource.local(Uri.parse(raw),item.optString("title")));
            } else throw new JSONException("Unsupported video address");
        }
        return rows;
    }

    private static void validate(JSONObject json) throws JSONException {
        decode(json.getJSONArray("playlist"));
        JSONArray categories = json.getJSONArray("categories");
        for (int i=0; i<categories.length(); i++) {
            JSONObject item = categories.getJSONObject(i);
            if (item.getString("name").isBlank()) throw new JSONException("Missing category");
            values(item.getJSONArray("keywords"));
            decode(item.getJSONArray("videos"));
        }
        JSONArray marks = json.getJSONArray("bookmarks");
        for (int i=0; i<marks.length(); i++) if (!isWeb(marks.getJSONObject(i).getString("url")))
            throw new JSONException("Invalid bookmark");
        JSONArray seeds = json.getJSONArray("seeds");
        for (int i=0; i<seeds.length(); i++) if (!isWeb(seeds.getJSONObject(i).getString("startUrl")))
            throw new JSONException("Invalid source");
        json.getJSONObject("discovery");
        for (var group : OPTIONS.entrySet()) {
            JSONObject settings = json.getJSONObject(group.getKey());
            for (String key : group.getValue()) {
                if (!settings.has(key)) continue;
                Object value = settings.get(key);
                if (group.getKey().equals("discovery_filters")) {
                    JSONArray filters = settings.getJSONArray(key);
                    for (int i = 0; i < filters.length(); i++)
                        if (!(filters.get(i) instanceof String)) throw new JSONException("Invalid filter");
                } else if (key.equals(CanvasLimit.KEY)) {
                    if (!(value instanceof Integer limit) || !CanvasLimit.valid(limit))
                        throw new JSONException("Invalid pane limit");
                } else if (key.startsWith("canvas_") || key.equals("search_engine")) {
                    if (!(value instanceof Integer index) || index < 0 || index > (key.startsWith("canvas_") ? 4 : 2))
                        throw new JSONException("Invalid selection");
                } else if (!(value instanceof Boolean)) throw new JSONException("Invalid option");
            }
        }
    }

    static void merge(Context c, JSONObject json) throws JSONException {
        validate(json);
        PlaylistStore.get(c).addAll(decode(json.getJSONArray("playlist")),false);
        CategoryArchiveStore archive = CategoryArchiveStore.get(c);
        JSONArray categories = json.getJSONArray("categories");
        Map<String,VideoCategory> existing = new HashMap<>();
        for (VideoCategory category : archive.getCategories()) existing.put(category.name,category);
        for (int i=0; i<categories.length(); i++) {
            JSONObject item = categories.getJSONObject(i);
            String name = item.getString("name");
            VideoCategory category = existing.get(name);
            if (category == null) {
                category = archive.createCategory(name,values(item.getJSONArray("keywords")),item.optBoolean("auto"));
                existing.put(name,category);
            }
            if (category != null) archive.archiveBatch(category.id,decode(item.getJSONArray("videos")),false);
        }
        BrowserPrefsStore browser = new BrowserPrefsStore(c);
        JSONArray marks = json.getJSONArray("bookmarks");
        for (int i=0; i<marks.length(); i++) {
            JSONObject item = marks.getJSONObject(i);
            browser.addBookmark(item.optString("title"),item.getString("url"));
        }
        DiscoveryConfigStore config = DiscoveryConfigStore.get(c);
        JSONArray seeds = json.getJSONArray("seeds");
        for (int i=0; i<seeds.length(); i++) {
            JSONObject record = seeds.getJSONObject(i);
            record.remove("id");
            DiscoverySeed seed = DiscoverySeed.fromJson(record);
            if (seed != null && config.findByStartUrl(seed.startUrl)==null) config.upsert(seed);
        }
        config.saveSettings(DiscoveryConfigStore.DiscoverySettings.fromJson(json.getJSONObject("discovery")));
        for (var group : OPTIONS.entrySet()) {
            JSONObject settings = json.getJSONObject(group.getKey());
            SharedPreferences.Editor editor = c.getSharedPreferences(group.getKey(),0).edit();
            for (String key : group.getValue()) {
                // Version 1 stores only explicitly changed settings. Missing keys use app defaults.
                if (!settings.has(key)) {
                    editor.remove(key);
                    continue;
                }
                if (group.getKey().equals("discovery_filters")) {
                    editor.putStringSet(key,new LinkedHashSet<>(values(settings.getJSONArray(key))));
                } else if (key.equals(CanvasLimit.KEY) || key.startsWith("canvas_") || key.equals("search_engine")) {
                    editor.putInt(key, settings.getInt(key));
                } else editor.putBoolean(key, settings.getBoolean(key));
            }
            editor.apply();
        }
    }
}