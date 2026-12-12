package com.local.multivideo.cache;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinates automatic caching on playlist additions, Wi-Fi/cellular policy,
 * foreground cellular confirmation prompts, and Wi-Fi reconnection auto-resume.
 */
public final class VideoCacheManager {
    public interface CellularPromptHost {
        void onPromptCellularCache(List<VideoSource> pendingSources);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object PROMPT_LOCK = new Object();
    private static final Map<String, VideoSource> coalescedCellularSources = new LinkedHashMap<>();
    private static volatile CellularPromptHost promptHost;
    private static volatile boolean networkWatcherRegistered;
    private static boolean promptScheduled;

    private static final Runnable dispatchPromptTask = () -> {
        List<VideoSource> batch;
        CellularPromptHost host = promptHost;
        synchronized (PROMPT_LOCK) {
            promptScheduled = false;
            if (host == null || coalescedCellularSources.isEmpty()) {
                coalescedCellularSources.clear();
                return;
            }
            batch = new ArrayList<>(coalescedCellularSources.values());
            coalescedCellularSources.clear();
        }
        host.onPromptCellularCache(batch);
    };

    private VideoCacheManager() {}

    public static void setCellularPromptHost(CellularPromptHost host) {
        promptHost = host;
    }

    public static void clearCellularPromptHost(CellularPromptHost host) {
        if (promptHost == host) {
            promptHost = null;
        }
    }

    public static void registerNetworkWatcher(Context context) {
        if (networkWatcherRegistered || context == null) {
            return;
        }
        synchronized (VideoCacheManager.class) {
            if (networkWatcherRegistered) {
                return;
            }
            Context app = context.getApplicationContext();
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm == null) {
                return;
            }
            try {
                cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        if (isCapabilitiesWifiOrUnmetered(caps)) {
                            resumeWaitingIfOnWifi(app);
                        }
                    }

                    @Override
                    public void onAvailable(Network network) {
                        if (isWifiOrUnmetered(app)) {
                            resumeWaitingIfOnWifi(app);
                        }
                    }
                });
                networkWatcherRegistered = true;
            } catch (Exception ignored) {
            }
        }
    }

    public static boolean hasNetwork(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network active = cm.getActiveNetwork();
        if (active == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    public static boolean isWifiOrUnmetered(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network active = cm.getActiveNetwork();
        if (active == null) {
            return false;
        }
        return isCapabilitiesWifiOrUnmetered(cm.getNetworkCapabilities(active));
    }

    public static boolean isCellular(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network active = cm.getActiveNetwork();
        if (active == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return false;
        }
        if (isCapabilitiesWifiOrUnmetered(caps)) {
            return false;
        }
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
    }

    private static boolean isCapabilitiesWifiOrUnmetered(NetworkCapabilities caps) {
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return false;
        }
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
    }

    /**
     * Called automatically whenever new sources are inserted into {@link PlaylistStore}.
     */
    public static void onSourcesAddedToPlaylist(Context context, List<VideoSource> addedSources) {
        if (context == null || addedSources == null || addedSources.isEmpty()) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        if (!store.isAutoCacheEnabled()) {
            return;
        }
        requestCache(app, addedSources, false);
    }

    /**
     * Called when {@code VideoLinkRefresher} successfully obtains a fresh stream URL.
     * If the video is in the playlist and not yet cached, immediately attempt caching while fresh.
     */
    public static void onLinkRefreshed(Context context, VideoSource original, VideoSource updated) {
        if (context == null || updated == null || !updated.isNetwork()) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        VideoCacheEntry existing = store.findBySource(updated);
        if (existing == null && original != null) {
            existing = store.findBySource(original);
        }
        if (existing != null) {
            store.updateSourceMetadata(existing.cacheKey, updated);
            if (existing.isReadyOnDisk()
                    || existing.status == VideoCacheEntry.Status.DOWNLOADING
                    || existing.status == VideoCacheEntry.Status.QUEUED) {
                return;
            }
        }
        if (!store.isAutoCacheEnabled()) {
            return;
        }
        PlaylistStore playlist = PlaylistStore.get(app);
        boolean inPlaylist = playlist.findById(updated.id) != null
                || playlist.containsUri(updated.uri)
                || (original != null && playlist.containsUri(original.uri));
        if (inPlaylist) {
            requestCache(app, Collections.singletonList(updated), false);
        }
    }

    /**
     * Requests caching for one or more network sources, applying Wi-Fi auto / cellular prompt policy.
     *
     * @param forceCellular if true, starts immediately even on cellular without prompting.
     */
    public static void requestCache(Context context, Collection<VideoSource> sources, boolean forceCellular) {
        if (context == null || sources == null || sources.isEmpty()) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);

        List<VideoSource> candidates = new ArrayList<>();
        for (VideoSource source : sources) {
            if (source == null || source.uri == null || !source.isNetwork()) {
                continue;
            }
            VideoCacheEntry existing = store.findBySource(source);
            if (existing != null && (existing.isReadyOnDisk()
                    || existing.status == VideoCacheEntry.Status.DOWNLOADING
                    || existing.status == VideoCacheEntry.Status.QUEUED)) {
                continue;
            }
            if (VideoCacheKey.isDashCandidate(source)) {
                VideoCacheEntry entry = store.upsertPending(source, VideoCacheEntry.Status.SKIPPED);
                if (entry != null) {
                    store.markStatus(entry.cacheKey, VideoCacheEntry.Status.SKIPPED, "DASH 流暂不支持本地缓存");
                }
                continue;
            }
            candidates.add(source);
        }
        if (candidates.isEmpty()) {
            return;
        }

        if (forceCellular || isWifiOrUnmetered(app)) {
            List<String> keys = new ArrayList<>(candidates.size());
            for (VideoSource source : candidates) {
                VideoCacheEntry entry = store.upsertPending(source, VideoCacheEntry.Status.QUEUED);
                if (entry != null) {
                    keys.add(entry.cacheKey);
                }
            }
            if (!keys.isEmpty()) {
                BackgroundCacheService.enqueueKeys(app, keys, forceCellular);
            }
            return;
        }

        if (isCellular(app)) {
            for (VideoSource source : candidates) {
                store.upsertPending(source, VideoCacheEntry.Status.WAITING_WIFI);
            }
            scheduleCellularPrompt(candidates);
            return;
        }

        // Offline / unknown network: save as waiting for Wi-Fi so it auto-starts once Wi-Fi connects.
        for (VideoSource source : candidates) {
            store.upsertPending(source, VideoCacheEntry.Status.WAITING_WIFI);
        }
    }

    public static void approveCellularCache(Context context, List<VideoSource> sources) {
        if (context == null || sources == null || sources.isEmpty()) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        List<String> keys = new ArrayList<>(sources.size());
        for (VideoSource source : sources) {
            if (source == null || !source.isNetwork()) {
                continue;
            }
            VideoCacheEntry entry = store.upsertPending(source, VideoCacheEntry.Status.QUEUED);
            if (entry != null && !entry.isReadyOnDisk()) {
                keys.add(entry.cacheKey);
            }
        }
        if (!keys.isEmpty()) {
            BackgroundCacheService.enqueueKeys(app, keys, true);
        }
    }

    public static void keepWaitingForWifi(Context context, List<VideoSource> sources) {
        if (context == null || sources == null || sources.isEmpty()) {
            return;
        }
        VideoCacheStore store = VideoCacheStore.get(context);
        for (VideoSource source : sources) {
            if (source == null || !source.isNetwork()) {
                continue;
            }
            VideoCacheEntry entry = store.findBySource(source);
            if (entry != null && !entry.isReadyOnDisk()) {
                store.markStatus(entry.cacheKey, VideoCacheEntry.Status.WAITING_WIFI, "");
            }
        }
    }

    public static void declineCellularCache(Context context, List<VideoSource> sources) {
        if (context == null || sources == null || sources.isEmpty()) {
            return;
        }
        VideoCacheStore store = VideoCacheStore.get(context);
        for (VideoSource source : sources) {
            if (source == null || !source.isNetwork()) {
                continue;
            }
            VideoCacheEntry entry = store.findBySource(source);
            if (entry != null && !entry.isReadyOnDisk()) {
                store.markStatus(entry.cacheKey, VideoCacheEntry.Status.PAUSED, "已取消使用移动流量缓存");
            }
        }
    }

    public static void resumeWaitingIfOnWifi(Context context) {
        if (context == null || !isWifiOrUnmetered(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        List<VideoCacheEntry> waiting = store.getByStatus(VideoCacheEntry.Status.WAITING_WIFI);
        if (waiting.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(waiting.size());
        for (VideoCacheEntry entry : waiting) {
            store.markStatus(entry.cacheKey, VideoCacheEntry.Status.QUEUED, "");
            keys.add(entry.cacheKey);
        }
        BackgroundCacheService.enqueueKeys(app, keys, false);
    }

    public static void retryEntry(Context context, VideoCacheEntry entry, boolean forceCellular) {
        if (context == null || entry == null) {
            return;
        }
        VideoSource source = entry.toVideoSource();
        if (source != null) {
            requestCache(context, Collections.singletonList(source), forceCellular);
        }
    }

    public static int cacheAllUncachedInPlaylist(Context context, boolean forceCellular) {
        if (context == null) {
            return 0;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        List<VideoSource> playlist = PlaylistStore.get(app).getAll();
        List<VideoSource> missing = new ArrayList<>();
        for (VideoSource source : playlist) {
            if (source == null || !source.isNetwork()) {
                continue;
            }
            VideoCacheEntry entry = store.findBySource(source);
            if (entry == null || (!entry.isReadyOnDisk()
                    && entry.status != VideoCacheEntry.Status.DOWNLOADING
                    && entry.status != VideoCacheEntry.Status.QUEUED
                    && entry.status != VideoCacheEntry.Status.SKIPPED)) {
                missing.add(source);
            }
        }
        if (!missing.isEmpty()) {
            requestCache(app, missing, forceCellular);
        }
        return missing.size();
    }

    public static void resumePendingEntries(Context context, boolean forceCellular) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        VideoCacheStore store = VideoCacheStore.get(app);
        List<VideoSource> toResume = new ArrayList<>();
        for (VideoCacheEntry entry : store.getAll()) {
            if (entry.status == VideoCacheEntry.Status.PAUSED
                    || entry.status == VideoCacheEntry.Status.WAITING_WIFI
                    || entry.status == VideoCacheEntry.Status.FAILED) {
                VideoSource source = entry.toVideoSource();
                if (source != null) {
                    toResume.add(source);
                }
            }
        }
        if (!toResume.isEmpty()) {
            requestCache(app, toResume, forceCellular);
        }
    }

    public static void pauseAll(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        BackgroundCacheService.pauseAll(app);
        VideoCacheStore store = VideoCacheStore.get(app);
        for (VideoCacheEntry entry : store.getAll()) {
            if (entry.status == VideoCacheEntry.Status.QUEUED
                    || entry.status == VideoCacheEntry.Status.DOWNLOADING) {
                store.markStatus(entry.cacheKey, VideoCacheEntry.Status.PAUSED, "");
            }
        }
    }

    public static void deleteEntry(Context context, String cacheKey) {
        if (context == null || cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        Context app = context.getApplicationContext();
        BackgroundCacheService.cancelKey(app, cacheKey);
        VideoCacheStore.get(app).deleteEntry(cacheKey);
    }

    public static int deleteEntries(Context context, Collection<String> cacheKeys) {
        if (context == null || cacheKeys == null || cacheKeys.isEmpty()) {
            return 0;
        }
        Context app = context.getApplicationContext();
        for (String key : cacheKeys) {
            BackgroundCacheService.cancelKey(app, key);
        }
        return VideoCacheStore.get(app).deleteEntries(cacheKeys);
    }

    public static int clearAll(Context context) {
        if (context == null) {
            return 0;
        }
        Context app = context.getApplicationContext();
        BackgroundCacheService.pauseAll(app);
        return VideoCacheStore.get(app).clearAll();
    }

    private static void scheduleCellularPrompt(List<VideoSource> sources) {
        if (promptHost == null || sources.isEmpty()) {
            return;
        }
        synchronized (PROMPT_LOCK) {
            for (VideoSource source : sources) {
                String key = VideoCacheKey.keyFor(source);
                if (!key.isBlank()) {
                    coalescedCellularSources.put(key, source);
                }
            }
            if (!promptScheduled) {
                promptScheduled = true;
                MAIN.postDelayed(dispatchPromptTask, 260L);
            }
        }
    }
}
