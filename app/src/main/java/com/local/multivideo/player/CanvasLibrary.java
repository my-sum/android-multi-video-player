package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.Toast;

import androidx.media3.common.util.UnstableApi;
import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

@UnstableApi
final class CanvasLibrary {
    private static final String LAST = "last";
    private static final String USER_PREFIX = "user:";
    private static final String SESSION_PREFS = "canvas_session";
    private static final String SESSION_PANES = "panes_v1";
    private final Context context;
    private final SharedPreferences prefs;
    private final SharedPreferences sessionPrefs;
    private final List<VideoPane> panes;
    private final Consumer<Bundle> restore;

    CanvasLibrary(Context context, List<VideoPane> panes, Consumer<Bundle> restore) {
        this.context = context;
        this.panes = panes;
        this.restore = restore;
        prefs = context.getSharedPreferences("saved_canvases", 0);
        sessionPrefs = context.getSharedPreferences(SESSION_PREFS, 0);
    }

    void checkpoint(int width, int height) {
        String encoded = encodePanes(width, height);
        if (encoded == null) return;
        sessionPrefs.edit().putString(SESSION_PANES, encoded).apply();
        if (!panes.isEmpty() && width > 0 && height > 0) {
            prefs.edit().putString(LAST, encoded).apply();
        }
    }

    Bundle loadLastSession() {
        String sessionRaw = sessionPrefs.getString(SESSION_PANES, null);
        String legacyLastRaw = prefs.getString(LAST, null);
        String raw = resolveSessionJson(sessionRaw, legacyLastRaw);
        if (sessionRaw == null && legacyLastRaw != null) {
            sessionPrefs.edit().putString(SESSION_PANES, legacyLastRaw).apply();
        }
        if (raw == null) return null;
        ArrayList<Bundle> saved = decodePanes(raw);
        if (saved.isEmpty()) return null;
        Bundle state = new Bundle();
        state.putParcelableArrayList("panes", saved);
        return state;
    }

    static String resolveSessionJson(String sessionRaw, String legacyLastRaw) {
        if (sessionRaw != null) return sessionRaw;
        return legacyLastRaw;
    }

    private String encodePanes(int width, int height) {
        JSONArray array = new JSONArray();
        try {
            for (VideoPane pane : panes) {
                Bundle b = pane.save(width, height);
                JSONObject item = new JSONObject().put("source", pane.getSource().toJson());
                for (String field : List.of("position", "audible", "volume", "aspectRatio",
                        "aspectResolved", "userAdjusted", "hasSavedRatios", "xRatio", "yRatio", "widthRatio",
                        "heightRatio", "scaleMode", "rotationDegrees", "mirrored")) {
                    if (b.containsKey(field)) item.put(field, b.get(field));
                }
                if (pane.hasEnded()) item.put("position", 0);
                array.put(item);
            }
            return array.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    private void save(String key, int width, int height) {
        String encoded = encodePanes(width, height);
        if (encoded == null) {
            Toast.makeText(context, R.string.canvas_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        prefs.edit().putString(key, encoded).apply();
        if (!LAST.equals(key)) Toast.makeText(context, R.string.canvas_saved, Toast.LENGTH_SHORT).show();
    }

    private ArrayList<Bundle> decodePanes(String raw) {
        ArrayList<Bundle> saved = new ArrayList<>();
        if (raw == null || raw.isBlank()) return saved;
        try {
            JSONArray data = new JSONArray(raw);
            for (int i = 0; i < data.length() && saved.size() < CanvasLimit.MAX; i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null) continue;
                VideoSource source = VideoSource.fromJson(item.optJSONObject("source"));
                if (source == null) continue;
                VideoSource latest = PlaylistStore.get(context).findById(source.id);
                Bundle b = (latest != null ? latest : source).toBundle();
                b.putLong("position", item.optLong("position"));
                b.putBoolean("play", false);
                b.putInt("volume", item.optInt("volume", 100));
                for (String name : List.of("audible", "aspectResolved", "userAdjusted", "hasSavedRatios"))
                    b.putBoolean(name, item.optBoolean(name));
                for (String name : List.of("aspectRatio", "xRatio", "yRatio", "widthRatio", "heightRatio"))
                    b.putFloat(name, (float) item.optDouble(name, 0));
                b.putString("scaleMode", item.optString("scaleMode", VideoTransform.ScaleMode.FILL.name()));
                b.putInt("rotationDegrees", item.optInt("rotationDegrees", 0));
                b.putBoolean("mirrored", item.optBoolean("mirrored", false));
                saved.add(b);
            }
        } catch (JSONException ignored) { }
        return saved;
    }

    private void open(String key) {
        ArrayList<Bundle> saved = decodePanes(prefs.getString(key, "[]"));
        if (saved.isEmpty()) {
            Toast.makeText(context, R.string.canvas_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        Bundle state = new Bundle();
        state.putParcelableArrayList("panes", saved);
        restore.accept(state);
    }

    private void nameCanvas(int width, int height) {
        EditText name = new EditText(context);
        name.setSingleLine();
        name.setHint(R.string.canvas_name);
        new AlertDialog.Builder(context).setView(name).setTitle(R.string.canvas_save)
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    String label = name.getText().toString().trim();
                    if (label.isEmpty()) return;
                    String key = USER_PREFIX + label;
                    if (prefs.contains(key)) {
                        new AlertDialog.Builder(context).setMessage(R.string.canvas_overwrite)
                                .setPositiveButton(R.string.confirm, (a, b) -> save(key, width, height))
                                .setNegativeButton(R.string.cancel, null).show();
                    } else save(key, width, height);
                }).setNegativeButton(R.string.cancel, null).show();
    }

    static List<String> visibleLibraryKeys(Collection<String> rawKeys) {
        List<String> keys = new ArrayList<>();
        if (rawKeys != null) {
            for (String key : rawKeys) {
                if (LAST.equals(key) || (key != null && key.startsWith(USER_PREFIX))) {
                    keys.add(key);
                }
            }
        }
        keys.sort(String::compareTo);
        return keys;
    }

    void show(int width, int height) {
        List<String> keys = visibleLibraryKeys(prefs.getAll().keySet());
        String[] labels = keys.stream().map(k -> LAST.equals(k) ? context.getString(R.string.canvas_last)
                : k.substring(USER_PREFIX.length())).toArray(String[]::new);
        AlertDialog.Builder dialog = new AlertDialog.Builder(context).setTitle(R.string.canvas_library)
                .setNegativeButton(R.string.cancel, null);
        if (!panes.isEmpty()) dialog.setPositiveButton(R.string.canvas_save, (d, i) -> nameCanvas(width, height));
        if (keys.isEmpty()) dialog.setMessage(R.string.canvas_hint);
        else dialog.setItems(labels, (d, i) -> {
            String key = keys.get(i);
            if (panes.isEmpty() && LAST.equals(key)) { open(key); return; }
            new AlertDialog.Builder(context).setTitle(labels[i]).setMessage(R.string.canvas_replace)
                    .setPositiveButton(R.string.canvas_open, (a, w) -> open(key))
                    .setNeutralButton(R.string.archive_delete_video, (a, w) ->
                            new AlertDialog.Builder(context).setMessage(R.string.canvas_delete)
                                    .setPositiveButton(R.string.confirm, (x, y) -> prefs.edit().remove(key).apply())
                                    .setNegativeButton(R.string.cancel, null).show())
                    .setNegativeButton(R.string.cancel, null).show();
        });
        dialog.show();
    }
}
