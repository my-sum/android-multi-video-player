package com.local.multivideo.sniffer;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.discovery.DiscoveryStore;
import com.local.multivideo.discovery.UrlNormalizer;
import com.local.multivideo.player.PlaylistStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serialized, deduplicated link refresher backed by {@link PageVideoSniffer}.
 * When multiple playback panes encounter expired CDN URLs after an app restart,
 * this class queues their {@code pageUrl} re-sniffing requests cleanly without
 * cancelling one another.
 */
public final class VideoLinkRefresher {
    public interface Callback {
        void onRefreshed(VideoSource refreshedSource);
        void onRefreshFailed();
    }

    private static final class PendingJob {
        final String pageUrl;
        final VideoSource sampleSource;
        final List<Waiter> waiters = new ArrayList<>();

        PendingJob(String pageUrl, VideoSource sampleSource) {
            this.pageUrl = pageUrl;
            this.sampleSource = sampleSource;
        }
    }

    private static final class Waiter {
        final Object tag;
        final VideoSource originalSource;
        final Callback callback;

        Waiter(Object tag, VideoSource originalSource, Callback callback) {
            this.tag = tag;
            this.originalSource = originalSource;
            this.callback = callback;
        }
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Deque<PendingJob> queue = new ArrayDeque<>();
    private final Map<String, PendingJob> jobsByPageUrl = new LinkedHashMap<>();

    private PageVideoSniffer sniffer;
    private PendingJob activeJob;
    private boolean destroyed;

    public VideoLinkRefresher(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void refresh(Object tag, VideoSource expiredSource, Callback callback) {
        if (callback == null) {
            return;
        }
        if (destroyed || expiredSource == null || !expiredSource.canRefreshFromPage()) {
            mainHandler.post(callback::onRefreshFailed);
            return;
        }
        String pageUrl = expiredSource.pageUrl.trim();
        if (VideoSniffer.detectMimeFromUrl(Uri.parse(pageUrl)) != null) {
            mainHandler.post(callback::onRefreshFailed);
            return;
        }
        runOnMain(() -> enqueueLocked(tag, expiredSource, pageUrl, callback));
    }

    public void cancelForTag(Object tag) {
        if (tag == null) {
            return;
        }
        runOnMain(() -> {
            if (activeJob != null) {
                activeJob.waiters.removeIf(w -> w.tag == tag);
                if (activeJob.waiters.isEmpty()) {
                    jobsByPageUrl.remove(activeJob.pageUrl);
                    activeJob = null;
                    if (sniffer != null) {
                        sniffer.cancel();
                    }
                    pumpNext();
                }
            }
            List<PendingJob> emptyQueued = new ArrayList<>();
            for (PendingJob job : queue) {
                job.waiters.removeIf(w -> w.tag == tag);
                if (job.waiters.isEmpty()) {
                    emptyQueued.add(job);
                }
            }
            for (PendingJob dead : emptyQueued) {
                queue.remove(dead);
                jobsByPageUrl.remove(dead.pageUrl);
            }
        });
    }

    public void cancelAll() {
        runOnMain(() -> {
            activeJob = null;
            queue.clear();
            jobsByPageUrl.clear();
            if (sniffer != null) {
                sniffer.cancel();
            }
        });
    }

    public void destroy() {
        runOnMain(() -> {
            destroyed = true;
            activeJob = null;
            queue.clear();
            jobsByPageUrl.clear();
            if (sniffer != null) {
                sniffer.destroy();
                sniffer = null;
            }
        });
    }

    private void enqueueLocked(Object tag, VideoSource expiredSource, String pageUrl, Callback callback) {
        if (destroyed) {
            callback.onRefreshFailed();
            return;
        }
        PendingJob existing = jobsByPageUrl.get(pageUrl);
        if (existing != null) {
            existing.waiters.removeIf(w -> w.tag == tag);
            existing.waiters.add(new Waiter(tag, expiredSource, callback));
            return;
        }
        PendingJob job = new PendingJob(pageUrl, expiredSource);
        job.waiters.add(new Waiter(tag, expiredSource, callback));
        jobsByPageUrl.put(pageUrl, job);
        queue.addLast(job);
        pumpNext();
    }

    private void pumpNext() {
        if (destroyed || activeJob != null || queue.isEmpty()) {
            return;
        }
        PendingJob next = queue.pollFirst();
        if (next == null) {
            return;
        }
        if (next.waiters.isEmpty()) {
            jobsByPageUrl.remove(next.pageUrl);
            pumpNext();
            return;
        }
        activeJob = next;
        if (sniffer == null) {
            sniffer = new PageVideoSniffer(appContext);
        }
        Map<String, String> sniffHeaders = buildPageRequestHeaders(next.sampleSource);
        sniffer.sniff(next.pageUrl, next.sampleSource.title, sniffHeaders, new PageVideoSniffer.Listener() {
            @Override
            public void onHitsUpdated(List<VideoSource> hits) {
                // Wait until settle/completion to pick the best fresh stream.
            }

            @Override
            public void onCompleted(List<VideoSource> hits, boolean timedOut) {
                finishJob(next, hits);
            }
        });
    }

    private void finishJob(PendingJob job, List<VideoSource> hits) {
        if (activeJob == job) {
            activeJob = null;
        }
        jobsByPageUrl.remove(job.pageUrl);
        List<Waiter> waiters = new ArrayList<>(job.waiters);
        job.waiters.clear();

        if (!destroyed) {
            for (Waiter waiter : waiters) {
                VideoSource best = pickBestCandidate(waiter.originalSource, hits);
                if (best != null) {
                    waiter.callback.onRefreshed(waiter.originalSource.withRefreshedStream(best));
                } else {
                    waiter.callback.onRefreshFailed();
                }
            }
            pumpNext();
        }
    }

    private static Map<String, String> buildPageRequestHeaders(VideoSource source) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (source == null || source.headers.isEmpty()) {
            return headers;
        }
        for (Map.Entry<String, String> entry : source.headers.entrySet()) {
            if ("User-Agent".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null && !entry.getValue().isBlank()) {
                headers.put("User-Agent", entry.getValue());
                break;
            }
        }
        return headers;
    }

    public static void persistRefresh(Context context, VideoSource original, VideoSource updated) {
        if (original == null || updated == null || !original.id.equals(updated.id)
                || !fingerprint(original).equals(fingerprint(updated))) {
            return;
        }
        PlaylistStore.get(context).updateSource(original.id, original.uri, updated);
        DiscoveryStore.get(context).updateRefreshedSource(original, updated);
        CategoryArchiveStore.get(context).updateRefreshedSource(original, updated);
        VideoCacheManager.onLinkRefreshed(context, original, updated);
    }

    private static String fingerprint(VideoSource source) {
        return UrlNormalizer.normalizeMediaFingerprint(source.uri.toString());
    }

    // Never substitute the first same-format hit. A page may host unrelated streams.
    private static VideoSource pickBestCandidate(VideoSource original, List<VideoSource> hits) {
        if (original == null || hits == null || hits.isEmpty()) return null;
        List<String> keys = new ArrayList<>();
        for (VideoSource hit : hits) {
            keys.add(hit == null || hit.uri == null || !hit.isNetwork() ? "" : fingerprint(hit));
        }
        int index = RefreshMatch.unique(fingerprint(original), keys);
        if (index < 0) return null;
        VideoSource match = hits.get(index);
        // A retry without a new address or credentials will repeat the same error.
        return match.uri.equals(original.uri) && match.headers.equals(original.headers) ? null : match;
    }

    private void runOnMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }
}
