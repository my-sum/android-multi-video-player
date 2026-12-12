package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.format.DateUtils;
import androidx.media3.common.util.UnstableApi;
import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.UrlNormalizer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

@UnstableApi
final class WatchHistory {
    private final SharedPreferences prefs;
    private final Map<String, JSONObject> entries = new LinkedHashMap<>();
    private final Map<VideoPane, String> started = new java.util.WeakHashMap<>();

    WatchHistory(Context context) {
        prefs = context.getSharedPreferences("watch_history", 0);
        try {
            JSONArray data = new JSONArray(prefs.getString("items", "[]"));
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item != null && item.has("key")) entries.put(item.optString("key"), item);
            }
        } catch (JSONException ignored) { }
    }

    private String key(VideoSource source) {
        return source.isNetwork() ? UrlNormalizer.normalizeMediaFingerprint(source.uri.toString())
                : source.uri.toString();
    }

    long resumeAt(VideoSource source) {
        JSONObject item = entries.get(key(source));
        return item == null || item.optBoolean("done") ? 0 : item.optLong("position");
    }

    void begin(VideoPane pane) {
        started.put(pane, pane.getSource().id);
        record(pane);
    }

    void record(VideoPane pane) {
        VideoSource source = pane.getSource();
        if (!source.id.equals(started.get(pane))) return;
        String key = key(source);
        long duration = pane.durationMs();
        long pos = pane.positionMs();
        boolean done = pane.hasEnded() || (duration > 0 && pos >= duration - Math.min(1000, duration / 20));
        JSONObject old = entries.get(key);
        if (old != null && old.optLong("position") == pos && old.optBoolean("done") == done
                && old.optLong("duration") == duration) return;
        try {
            JSONObject item = new JSONObject().put("key", key).put("source", source.toJson())
                    .put("position", duration > 0 ? pos : 0).put("duration", duration).put("done", done);
            entries.remove(key);
            entries.put(key, item);
            if (entries.size() > 100) entries.remove(entries.keySet().iterator().next());
            prefs.edit().putString("items", new JSONArray(entries.values()).toString()).apply();
        } catch (JSONException ignored) { }
    }

    void show(Context context, Consumer<VideoSource> play) {
        List<VideoSource> sources = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        for (JSONObject item : entries.values()) {
            VideoSource source = VideoSource.fromJson(item.optJSONObject("source"));
            if (source == null) continue;
            long duration = item.optLong("duration"), pos = item.optLong("position");
            String info = item.optBoolean("done") ? "已看完" : DateUtils.formatElapsedTime(pos / 1000);
            if (duration > 0) info += " / " + DateUtils.formatElapsedTime(duration / 1000)
                    + " · " + Math.min(100, Math.round(100.0 * pos / duration)) + "%";
            titles.add(0, source.selectionLabel() + "\n" + info);
            sources.add(0, source);
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(context).setTitle(R.string.watch_history)
                .setNegativeButton(R.string.cancel, null);
        if (titles.isEmpty()) dialog.setMessage(R.string.watch_empty);
        else dialog.setItems(titles.toArray(new String[0]), (d, i) -> play.accept(sources.get(i)))
                .setNeutralButton(R.string.browser_history_clear, (d, i) ->
                    new AlertDialog.Builder(context).setMessage(R.string.clear_watch_history)
                            .setPositiveButton(R.string.confirm, (a, b) -> {
                                entries.clear();
                                started.clear();
                                prefs.edit().remove("items").apply();
                            }).setNegativeButton(R.string.cancel, null).show());
        dialog.show();
    }
}
