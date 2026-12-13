package com.local.multivideo.sniffer;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.DiscoveryStore;
import com.local.multivideo.discovery.UrlNormalizer;
import com.local.multivideo.player.PlaylistStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * App-wide serialized, deduplicated, HTTP-first background link refresher.
 *
 * <p>Uses the saved main webpage URL ({@code pageUrl}) to recover expired video links smoothly:
 * <ol>
 *   <li>{@link Stage#HTTP}: pure background-thread HTTP + HTML/JSON/iframe extraction
 *       (zero UI thread work, zero WebView overhead).</li>
 *   <li>{@link Stage#LIGHT_JS}: single shared, resource-blocked, 360×640 offscreen WebView
 *       fallback only when Stage 1 finds no matching stream, immediately paused when idle.</li>
 * </ol>
 * Sharing one singleton instance across the player, cache service, and task retry prevents
 * multiple concurrent hidden WebViews from competing on the main thread.</p>
 */
public final class VideoLinkRefresher {
    public enum Stage {
        HTTP,
        LIGHT_JS
    }

    public interface Callback {
        void onRefreshed(VideoSource refreshedSource);
        void onRefreshFailed();
        default void onStageChanged(Stage stage) {}
    }

    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static volatile VideoLinkRefresher sharedInstance;

    public static VideoLinkRefresher getShared(Context context) {
        VideoLinkRefresher existing = sharedInstance;
        if (existing != null) {
            return existing;
        }
        synchronized (VideoLinkRefresher.class) {
            if (sharedInstance == null) {
                sharedInstance = new VideoLinkRefresher(context.getApplicationContext());
            }
            return sharedInstance;
        }
    }

    private static final class PendingJob {
        final String pageUrl;
        final VideoSource sampleSource;
        final List<Waiter> waiters = new ArrayList<>();
        boolean skipHttpStage;

        PendingJob(String pageUrl, VideoSource sampleSource, boolean skipHttpStage) {
            this.pageUrl = pageUrl;
            this.sampleSource = sampleSource;
            this.skipHttpStage = skipHttpStage;
        }
    }

    private static final class Waiter {
        final Object tag;
        final VideoSource originalSource;
        final Set<String> excludedUrls;
        final boolean initialResolve;
        final String matchHint;
        final Callback callback;

        Waiter(Object tag, VideoSource originalSource, Set<String> excludedUrls,
               boolean initialResolve, String matchHint, Callback callback) {
            this.tag = tag;
            this.originalSource = originalSource;
            this.excludedUrls = excludedUrls == null ? Collections.emptySet() : new LinkedHashSet<>(excludedUrls);
            this.initialResolve = initialResolve;
            this.matchHint = matchHint;
            this.callback = callback;
        }
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService httpExecutor = Executors.newSingleThreadExecutor();
    private final Deque<PendingJob> queue = new ArrayDeque<>();
    private final Map<String, PendingJob> jobsByPageUrl = new LinkedHashMap<>();

    private PageVideoSniffer sniffer;
    private PendingJob activeJob;
    private long activeJobGeneration;
    private boolean destroyed;

    public VideoLinkRefresher(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void refresh(Object tag, VideoSource expiredSource, Callback callback) {
        refresh(tag, expiredSource, false, Collections.emptySet(), callback);
    }

    public void refresh(
            Object tag,
            VideoSource expiredSource,
            boolean preferJsFallback,
            Set<String> excludedUrls,
            Callback callback) {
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
        runOnMain(() -> enqueueLocked(tag, expiredSource, pageUrl, preferJsFallback, excludedUrls, false, null, callback));
    }

    /**
     * Resolves a stream URL for a page-only lite seed that only carries {@code pageUrl}
     * (and an optional compact {@code matchHint}).
     */
    public void resolveFromPage(
            Object tag,
            VideoSource placeholderSource,
            String matchHint,
            boolean preferJsFallback,
            Set<String> excludedUrls,
            Callback callback) {
        if (callback == null) {
            return;
        }
        if (destroyed || placeholderSource == null || placeholderSource.pageUrl == null
                || placeholderSource.pageUrl.isBlank()) {
            mainHandler.post(callback::onRefreshFailed);
            return;
        }
        String pageUrl = placeholderSource.pageUrl.trim();
        Uri parsed = Uri.parse(pageUrl);
        String scheme = parsed.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || VideoSniffer.detectMimeFromUrl(parsed) != null) {
            mainHandler.post(callback::onRefreshFailed);
            return;
        }
        runOnMain(() -> enqueueLocked(tag, placeholderSource, pageUrl, preferJsFallback, excludedUrls,
                true, matchHint, callback));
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
                    activeJobGeneration++;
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
            activeJobGeneration++;
            queue.clear();
            jobsByPageUrl.clear();
            if (sniffer != null) {
                sniffer.cancel();
            }
        });
    }

    public void destroy() {
        if (this == sharedInstance) {
            cancelAll();
            return;
        }
        runOnMain(() -> {
            destroyed = true;
            activeJob = null;
            activeJobGeneration++;
            queue.clear();
            jobsByPageUrl.clear();
            if (sniffer != null) {
                sniffer.destroy();
                sniffer = null;
            }
            httpExecutor.shutdownNow();
        });
    }

    private void enqueueLocked(
            Object tag,
            VideoSource expiredSource,
            String pageUrl,
            boolean preferJsFallback,
            Set<String> excludedUrls,
            boolean initialResolve,
            String matchHint,
            Callback callback) {
        if (destroyed) {
            callback.onRefreshFailed();
            return;
        }
        PendingJob existing = jobsByPageUrl.get(pageUrl);
        if (existing != null) {
            existing.waiters.removeIf(w -> w.tag == tag);
            existing.waiters.add(new Waiter(tag, expiredSource, excludedUrls, initialResolve, matchHint, callback));
            return;
        }
        PendingJob job = new PendingJob(pageUrl, expiredSource, preferJsFallback);
        job.waiters.add(new Waiter(tag, expiredSource, excludedUrls, initialResolve, matchHint, callback));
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
        long gen = ++activeJobGeneration;
        if (next.skipHttpStage) {
            runLightJsStage(next, gen);
        } else {
            runHttpStage(next, gen);
        }
    }

    /**
     * Stage 1: Pure background-thread HTTP fetch & extraction using saved main pageUrl.
     * Zero UI thread work, zero WebView startup.
     */
    private void runHttpStage(PendingJob job, long generation) {
        if (destroyed || activeJob != job || generation != activeJobGeneration) {
            return;
        }
        for (Waiter waiter : new ArrayList<>(job.waiters)) {
            waiter.callback.onStageChanged(Stage.HTTP);
        }
        Map<String, String> headers = buildPageRequestHeaders(appContext, job.sampleSource);
        String fallbackUa = resolveDefaultUa(headers);
        httpExecutor.execute(() -> {
            List<VideoSource> hits = HttpPageVideoExtractor.extractFromPageUrl(
                    job.pageUrl, job.sampleSource.title, headers, fallbackUa);
            mainHandler.post(() -> {
                if (destroyed || activeJob != job || generation != activeJobGeneration) {
                    return;
                }
                handleStageCompleted(job, generation, Stage.HTTP, hits, false);
            });
        });
    }

    /**
     * Stage 2: Lightweight, resource-blocked offscreen WebView fallback for JS-only sites.
     */
    private void runLightJsStage(PendingJob job, long generation) {
        if (destroyed || activeJob != job || generation != activeJobGeneration) {
            return;
        }
        for (Waiter waiter : new ArrayList<>(job.waiters)) {
            waiter.callback.onStageChanged(Stage.LIGHT_JS);
        }
        if (sniffer == null) {
            sniffer = new PageVideoSniffer(appContext);
        }
        Map<String, String> headers = buildPageRequestHeaders(appContext, job.sampleSource);
        sniffer.sniffWebViewOnly(job.pageUrl, job.sampleSource.title, headers, new PageVideoSniffer.Listener() {
            @Override
            public void onHitsUpdated(List<VideoSource> hits) {
                // Wait for settle/completion.
            }

            @Override
            public void onCompleted(List<VideoSource> hits, boolean timedOut) {
                if (destroyed || activeJob != job || generation != activeJobGeneration) {
                    return;
                }
                handleStageCompleted(job, generation, Stage.LIGHT_JS, hits, true);
            }
        });
    }

    private void handleStageCompleted(
            PendingJob job,
            long generation,
            Stage stage,
            List<VideoSource> hits,
            boolean fromWebViewStage) {
        List<Waiter> unresolved = new ArrayList<>();
        List<Waiter> snapshot = new ArrayList<>(job.waiters);
        for (Waiter waiter : snapshot) {
            VideoSource best = waiter.initialResolve
                    ? pickBestForSeedResolve(
                            waiter.originalSource,
                            waiter.matchHint,
                            hits,
                            waiter.excludedUrls,
                            fromWebViewStage ? sniffer : null)
                    : pickBestCandidate(
                            waiter.originalSource,
                            hits,
                            waiter.excludedUrls,
                            fromWebViewStage ? sniffer : null);
            if (best != null) {
                job.waiters.remove(waiter);
                VideoSource refreshed = waiter.originalSource.withRefreshedStream(best);
                if (waiter.initialResolve && best.title != null && !best.title.isBlank()
                        && !best.title.equals(waiter.originalSource.title)) {
                    refreshed = new VideoSource(
                            refreshed.id, refreshed.sourceType, refreshed.uri, best.title,
                            refreshed.mimeType, refreshed.headers, refreshed.pageUrl,
                            refreshed.posterUrl, refreshed.detectedAt);
                }
                waiter.callback.onRefreshed(refreshed);
            } else {
                unresolved.add(waiter);
            }
        }

        // If pure-HTTP couldn't resolve all waiters, fall back to lightweight JS sniffer.
        if (stage == Stage.HTTP && !unresolved.isEmpty() && !job.waiters.isEmpty()) {
            runLightJsStage(job, generation);
            return;
        }

        if (activeJob == job) {
            activeJob = null;
        }
        jobsByPageUrl.remove(job.pageUrl);
        List<Waiter> failedWaiters = new ArrayList<>(job.waiters);
        job.waiters.clear();
        for (Waiter waiter : failedWaiters) {
            waiter.callback.onRefreshFailed();
        }
        pumpNext();
    }

    private static Map<String, String> buildPageRequestHeaders(Context appContext, VideoSource source) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (source != null && !source.headers.isEmpty()) {
            for (Map.Entry<String, String> entry : source.headers.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(entry.getKey())
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    headers.put("User-Agent", entry.getValue());
                    return headers;
                }
            }
        }
        try {
            boolean desktopUa = appContext
                    .getSharedPreferences("browser_workspace_prefs", Context.MODE_PRIVATE)
                    .getBoolean("desktop_ua", false);
            if (desktopUa) {
                headers.put("User-Agent", DESKTOP_UA);
            }
        } catch (Exception ignored) {
        }
        return headers;
    }

    private static String resolveDefaultUa(Map<String, String> headers) {
        String ua = headers.get("User-Agent");
        return (ua != null && !ua.isBlank()) ? ua : VideoSniffer.cleanMobileUserAgent(null);
    }

    public static void persistRefresh(Context context, VideoSource original, VideoSource updated) {
        if (context == null || original == null || updated == null || updated.uri == null
                || !original.id.equals(updated.id)) {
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

    private static String formatFamilyOf(VideoSource source) {
        if (source == null) {
            return "OTHER";
        }
        String badge = source.formatBadge();
        if (badge == null) {
            return "OTHER";
        }
        return switch (badge.toUpperCase(Locale.ROOT)) {
            case "HLS", "DASH", "MP4", "WEBM", "MKV" -> badge.toUpperCase(Locale.ROOT);
            default -> "OTHER";
        };
    }

    private static VideoSource pickBestCandidate(
            VideoSource original,
            List<VideoSource> hits,
            Set<String> excludedUrls,
            PageVideoSniffer activeSniffer) {
        if (original == null || original.uri == null || hits == null || hits.isEmpty()) {
            return null;
        }
        RefreshMatch.Candidate origCand = new RefreshMatch.Candidate(
                original.uri.toString(),
                fingerprint(original),
                formatFamilyOf(original),
                true,
                true);
        List<RefreshMatch.Candidate> candidates = new ArrayList<>(hits.size());
        for (VideoSource hit : hits) {
            if (hit == null || hit.uri == null || !hit.isNetwork()) {
                candidates.add(null);
                continue;
            }
            boolean fromWebView = activeSniffer != null && activeSniffer.isLiveWebViewHit(hit);
            boolean changed = !hit.uri.equals(original.uri) || !hit.headers.equals(original.headers);
            candidates.add(new RefreshMatch.Candidate(
                    hit.uri.toString(),
                    fingerprint(hit),
                    formatFamilyOf(hit),
                    fromWebView,
                    changed));
        }
        int index = RefreshMatch.selectCandidate(origCand, candidates, excludedUrls);
        return index >= 0 ? hits.get(index) : null;
    }

    private static VideoSource pickBestForSeedResolve(
            VideoSource placeholder,
            String matchHint,
            List<VideoSource> hits,
            Set<String> excludedUrls,
            PageVideoSniffer activeSniffer) {
        if (placeholder == null || hits == null || hits.isEmpty()) {
            return null;
        }
        List<RefreshMatch.Candidate> candidates = new ArrayList<>(hits.size());
        for (VideoSource hit : hits) {
            if (hit == null || hit.uri == null || !hit.isNetwork()) {
                candidates.add(null);
                continue;
            }
            boolean fromWebView = activeSniffer != null && activeSniffer.isLiveWebViewHit(hit);
            candidates.add(new RefreshMatch.Candidate(
                    hit.uri.toString(),
                    fingerprint(hit),
                    formatFamilyOf(hit),
                    fromWebView,
                    true));
        }
        String formatFamily = placeholder.mimeType == null ? "OTHER" : formatFamilyOf(placeholder);
        int index = RefreshMatch.selectForSeedResolve(matchHint, formatFamily, candidates, excludedUrls);
        return index >= 0 ? hits.get(index) : null;
    }

    private void runOnMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }
}
