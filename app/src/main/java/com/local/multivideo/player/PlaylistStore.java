package com.local.multivideo.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.core.VideoSource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

public final class PlaylistStore {
    public interface Listener {
        void onPlaylistChanged();
    }

    private static final String PREFS_NAME = "playlist_store";
    private static final String KEY_ITEMS = "items_v1";
    private static final String KEY_PENDING_STAGE = "pending_stage_v1";

    private static volatile PlaylistStore instance;

    private final Context appContext;
    private final SharedPreferences prefs;
    private final List<VideoSource> items = new ArrayList<>();
    private final LinkedHashSet<String> pendingStageIds = new LinkedHashSet<>();
    // An explicit play action is only valid in this process. Never autoplay a stale request on launch.
    private final LinkedHashSet<String> playNow = new LinkedHashSet<>();
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();

    private PlaylistStore(Context appContext) {
        this.appContext = appContext.getApplicationContext();
        this.prefs = this.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        load();
    }

    public static PlaylistStore get(Context context) {
        if (instance == null) {
            synchronized (PlaylistStore.class) {
                if (instance == null) {
                    instance = new PlaylistStore(context.getApplicationContext());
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

    public synchronized List<VideoSource> getAll() {
        return Collections.unmodifiableList(new ArrayList<>(items));
    }

    public synchronized int size() {
        return items.size();
    }

    public synchronized boolean containsUri(Uri uri) {
        return findByUri(uri) != null;
    }

    public synchronized VideoSource findById(String id) {
        if (id == null) {
            return null;
        }
        for (VideoSource item : items) {
            if (id.equals(item.id)) {
                return item;
            }
        }
        return null;
    }

    public synchronized VideoSource findByUri(Uri uri) {
        if (uri == null) {
            return null;
        }
        for (VideoSource item : items) {
            if (item.uri.equals(uri)) {
                return item;
            }
        }
        return null;
    }

    public boolean add(VideoSource source, boolean markPendingForStage) {
        boolean changed;
        synchronized (this) {
            if (source == null || containsUri(source.uri)) {
                return false;
            }
            items.add(source);
            if (markPendingForStage) {
                pendingStageIds.add(source.id);
            }
            persist();
            changed = true;
        }
        if (changed) {
            notifyListeners();
            VideoCacheManager.onSourcesAddedToPlaylist(appContext, Collections.singletonList(source));
        }
        return true;
    }

    /**
     * Ensures {@code source} is in the playlist and queued to appear on the player stage.
     * Returns true if newly inserted into the playlist, false if it was already present.
     */
    public boolean addOrStage(VideoSource source) {
        if (source == null || source.uri == null) {
            return false;
        }
        boolean newlyAdded = false;
        synchronized (this) {
            VideoSource existing = findByUri(source.uri);
            playNow.add(existing == null ? source.id : existing.id);
            if (existing == null) {
                items.add(source);
                pendingStageIds.add(source.id);
                persist();
                newlyAdded = true;
            } else {
                pendingStageIds.add(existing.id);
                persistPending();
            }
        }
        notifyListeners();
        if (newlyAdded) {
            VideoCacheManager.onSourcesAddedToPlaylist(appContext, Collections.singletonList(source));
        }
        return newlyAdded;
    }

    public List<VideoSource> addAll(Collection<VideoSource> sources, boolean markPendingForStage) {
        List<VideoSource> added = new ArrayList<>();
        synchronized (this) {
            for (VideoSource source : sources) {
                if (source == null || containsUri(source.uri)) {
                    continue;
                }
                items.add(source);
                added.add(source);
                if (markPendingForStage) {
                    pendingStageIds.add(source.id);
                }
            }
            if (!added.isEmpty()) {
                persist();
            }
        }
        if (!added.isEmpty()) {
            notifyListeners();
            VideoCacheManager.onSourcesAddedToPlaylist(appContext, added);
        }
        return added;
    }

    public boolean updateSource(String id, Uri oldUri, VideoSource updated) {
        if (updated == null || updated.uri == null) {
            return false;
        }
        boolean changed = false;
        synchronized (this) {
            int targetIndex = -1;
            if (id != null && !id.isBlank()) {
                for (int i = 0; i < items.size(); i++) {
                    if (id.equals(items.get(i).id)) {
                        targetIndex = i;
                        break;
                    }
                }
            }
            if (targetIndex < 0 && oldUri != null) {
                for (int i = 0; i < items.size(); i++) {
                    if (oldUri.equals(items.get(i).uri)) {
                        targetIndex = i;
                        break;
                    }
                }
            }
            if (targetIndex >= 0) {
                VideoSource previous = items.get(targetIndex);
                if (oldUri != null && !oldUri.equals(previous.uri)) return false;
                VideoSource collision = findByUri(updated.uri);
                if (collision != null && collision != previous) return false;
                items.set(targetIndex, previous.withRefreshedStream(updated));
                persist();
                changed = true;
            }
        }
        if (changed) {
            notifyListeners();
        }
        return changed;
    }

    /** Return an undo operation that restores prior positions without discarding new arrivals. */
    public Runnable removeSelected(List<VideoSource> selected) {
        List<VideoSource> before = getAll();
        Set<String> ids = new LinkedHashSet<>();
        for (VideoSource item : selected) ids.add(item.id);
        synchronized (this) {
            items.removeIf(item -> ids.contains(item.id));
            pendingStageIds.removeAll(ids);
            playNow.removeAll(ids);
            persist();
        }
        notifyListeners();
        return () -> {
            synchronized (this) {
                for (int i = 0; i < before.size(); i++) {
                    VideoSource item = before.get(i);
                    if (ids.contains(item.id) && !containsUri(item.uri) && findById(item.id) == null)
                        items.add(Math.min(i, items.size()), item);
                }
                persist();
            }
            notifyListeners();
        };
    }

    public boolean removeById(String id) {
        boolean removed = false;
        synchronized (this) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).id.equals(id)) {
                    items.remove(i);
                    pendingStageIds.remove(id);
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

    public boolean removeByUri(Uri uri) {
        boolean removed = false;
        synchronized (this) {
            for (int i = 0; i < items.size(); i++) {
                VideoSource item = items.get(i);
                if (item.uri.equals(uri)) {
                    items.remove(i);
                    pendingStageIds.remove(item.id);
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

    public boolean move(int fromIndex, int toIndex) {
        boolean moved;
        synchronized (this) {
            if (fromIndex < 0 || fromIndex >= items.size()
                    || toIndex < 0 || toIndex >= items.size()
                    || fromIndex == toIndex) {
                return false;
            }
            VideoSource item = items.remove(fromIndex);
            items.add(toIndex, item);
            persist();
            moved = true;
        }
        if (moved) {
            notifyListeners();
        }
        return true;
    }

    public void clear() {
        boolean hadItems;
        synchronized (this) {
            hadItems = !items.isEmpty();
            items.clear();
            playNow.clear();
            pendingStageIds.clear();
            persist();
        }
        if (hadItems) {
            notifyListeners();
        }
    }

    synchronized Set<String> takePlayRequests() {
        Set<String> requested = new LinkedHashSet<>(playNow);
        playNow.clear();
        return requested;
    }

    public synchronized List<VideoSource> consumePendingForStage() {
        if (pendingStageIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<VideoSource> result = new ArrayList<>();
        for (String id : pendingStageIds) {
            VideoSource source = findById(id);
            if (source != null) {
                result.add(source);
            }
        }
        pendingStageIds.clear();
        persistPending();
        return result;
    }

    private void load() {
        String raw = prefs.getString(KEY_ITEMS, null);
        if (raw != null && !raw.isBlank()) {
            try {
                JSONArray array = new JSONArray(raw);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject obj = array.optJSONObject(i);
                    VideoSource source = VideoSource.fromJson(obj);
                    if (source != null && !containsUri(source.uri)) {
                        items.add(source);
                    }
                }
            } catch (JSONException ignored) {
                // Ignore corrupted saved playlist and start clean.
            }
        }
        String rawPending = prefs.getString(KEY_PENDING_STAGE, null);
        if (rawPending != null && !rawPending.isBlank()) {
            try {
                JSONArray array = new JSONArray(rawPending);
                for (int i = 0; i < array.length(); i++) {
                    String id = array.optString(i, "");
                    if (!id.isBlank() && findById(id) != null) {
                        pendingStageIds.add(id);
                    }
                }
            } catch (JSONException ignored) {
            }
        }
    }

    private void persist() {
        JSONArray array = new JSONArray();
        for (VideoSource item : items) {
            try {
                array.put(item.toJson());
            } catch (JSONException ignored) {
            }
        }
        JSONArray pendingArray = new JSONArray();
        for (String id : pendingStageIds) {
            pendingArray.put(id);
        }
        prefs.edit()
                .putString(KEY_ITEMS, array.toString())
                .putString(KEY_PENDING_STAGE, pendingArray.toString())
                .apply();
    }

    private void persistPending() {
        JSONArray pendingArray = new JSONArray();
        for (String id : pendingStageIds) {
            pendingArray.put(id);
        }
        prefs.edit().putString(KEY_PENDING_STAGE, pendingArray.toString()).apply();
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            listener.onPlaylistChanged();
        }
    }
}
