package com.local.multivideo.discovery;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;
import com.local.multivideo.sniffer.PageVideoSniffer;
import com.local.multivideo.sniffer.VideoSniffer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Budgeted, multi-level focused crawler engine:
 * <pre>
 * Seed (depth=0) -> Category subpages (depth 1..maxDepth-1) -> Video detail pages (sniff 1 main video)
 * </pre>
 * Combines {@link LinkExtractorRegistry}, {@link InterestMatcher}, {@link InterestProfileStore},
 * {@link DiscoveryStore} (3-layer deduplication + prioritized frontier), and {@link PageVideoSniffer}.
 */
public final class DiscoveryEngine {
    public interface ProgressListener {
        void onProgress(RunSnapshot snapshot);
    }

    public static final class RunSnapshot {
        public final boolean running;
        public final boolean autoRefillMode;
        public final String currentSeedId;
        public final String currentSeedName;
        public final int pagesVisited;
        public final int maxPages;
        public final int sniffsAttempted;
        public final int maxSniffs;
        public final int videosFound;
        public final int targetVideos;
        public final String message;

        public RunSnapshot(boolean running, boolean autoRefillMode, String currentSeedName,
                           int pagesVisited, int maxPages, int sniffsAttempted, int maxSniffs,
                           int videosFound, int targetVideos, String message) {
            this(running, autoRefillMode, "", currentSeedName,
                    pagesVisited, maxPages, sniffsAttempted, maxSniffs,
                    videosFound, targetVideos, message);
        }

        public RunSnapshot(boolean running, boolean autoRefillMode, String currentSeedId,
                           String currentSeedName, int pagesVisited, int maxPages,
                           int sniffsAttempted, int maxSniffs, int videosFound,
                           int targetVideos, String message) {
            this.running = running;
            this.autoRefillMode = autoRefillMode;
            this.currentSeedId = currentSeedId == null ? "" : currentSeedId;
            this.currentSeedName = currentSeedName == null ? "" : currentSeedName;
            this.pagesVisited = pagesVisited;
            this.maxPages = maxPages;
            this.sniffsAttempted = sniffsAttempted;
            this.maxSniffs = maxSniffs;
            this.videosFound = videosFound;
            this.targetVideos = targetVideos;
            this.message = message == null ? "" : message;
        }
    }

    public static final class RunOutcome {
        public final int videosFound;
        public final int pagesVisited;
        public final int sniffsAttempted;
        public final boolean cancelled;
        public final String lastAddedTitle;

        RunOutcome(int videosFound, int pagesVisited, int sniffsAttempted,
                   boolean cancelled, String lastAddedTitle) {
            this.videosFound = videosFound;
            this.pagesVisited = pagesVisited;
            this.sniffsAttempted = sniffsAttempted;
            this.cancelled = cancelled;
            this.lastAddedTitle = lastAddedTitle;
        }
    }

    private static final long SNIFF_WAIT_TIMEOUT_MS = 18_000L;
    private static final int MAX_UNKNOWN_PROBE_PROMOTIONS_PER_PAGE = 8;
    private static final int MAX_VIDEO_CANDIDATES_PER_PAGE = 15;
    private static final int MAX_CATEGORY_LINKS_PER_PAGE = 6;

    private final Context appContext;
    private final DiscoveryConfigStore configStore;
    private final DiscoveryStore discoveryStore;
    private final InterestProfileStore interestStore;
    private final PlaylistStore playlistStore;
    private final CategoryArchiveStore categoryArchiveStore;
    private final LinkExtractorRegistry extractorRegistry;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private volatile PageVideoSniffer activeSniffer;
    private volatile CountDownLatch activeSniffLatch;

    public DiscoveryEngine(Context context) {
        this.appContext = context.getApplicationContext();
        this.configStore = DiscoveryConfigStore.get(appContext);
        this.discoveryStore = DiscoveryStore.get(appContext);
        this.interestStore = InterestProfileStore.get(appContext);
        this.playlistStore = PlaylistStore.get(appContext);
        this.categoryArchiveStore = CategoryArchiveStore.get(appContext);
        this.extractorRegistry = new LinkExtractorRegistry(appContext);
    }

    public void cancel() {
        cancelled.set(true);
        extractorRegistry.cancel();
        CountDownLatch latch = activeSniffLatch;
        if (latch != null) {
            latch.countDown();
        }
        mainHandler.post(() -> {
            PageVideoSniffer sniffer = activeSniffer;
            if (sniffer != null) {
                sniffer.cancel();
            }
        });
    }

    public void destroy() {
        cancel();
        extractorRegistry.destroy();
        mainHandler.post(() -> {
            PageVideoSniffer sniffer = activeSniffer;
            activeSniffer = null;
            if (sniffer != null) {
                sniffer.destroy();
            }
        });
    }

    /**
     * Executes one budgeted discovery round synchronously. Must be called on a background thread.
     */
    public RunOutcome runRound(String onlySeedId, boolean autoRefillMode, ProgressListener listener) {
        DiscoveryConfigStore.DiscoverySettings settings = configStore.getSettings();
        List<DiscoverySeed> seeds = new ArrayList<>(resolveTargetSeeds(onlySeedId));
        if (seeds.isEmpty()) {
            return new RunOutcome(0, 0, 0, false, null);
        }

        DiscoveryFilters filters = new DiscoveryFilters(appContext);
        seeds.removeIf(s -> filters.blocks(s.startUrl, ""));
        if (seeds.isEmpty()) return new RunOutcome(0, 0, 0, false, null);
        int currentUnwatched = discoveryStore.getUnwatchedCount();
        int targetVideos = computeTargetVideos(settings, currentUnwatched, autoRefillMode);
        if (targetVideos <= 0) {
            return new RunOutcome(0, 0, 0, false, null);
        }

        // Seed frontiers and preload per-seed implicit weights.
        // Any manual run (single-site or scan-all) immediately refreshes seed roots without 6h cooldown lock.
        long rootCooldownMs = !autoRefillMode
                ? 0L
                : settings.categoryRevisitCooldownMs;
        Map<String, Map<String, Double>> weightsBySeed = new LinkedHashMap<>();
        for (DiscoverySeed seed : seeds) {
            configStore.prepareIfCurrent(seed, rootCooldownMs);
            weightsBySeed.put(seed.id, interestStore.getWeightsForSeed(seed.id));
        }

        int pagesVisited = 0;
        int sniffsAttempted = 0;
        int videosFound = 0;
        String lastAddedTitle = null;
        boolean madeNetworkRequest = false;

        notifyProgress(listener, true, autoRefillMode, seeds.get(0).id, seeds.get(0).name,
                pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                videosFound, targetVideos, "准备开始搜索…");

        int seedIndex = 0;
        int consecutiveEmptyPolls = 0;

        while (!cancelled.get()
                && videosFound < targetVideos
                && sniffsAttempted < settings.maxSniffsPerRun
                && consecutiveEmptyPolls < seeds.size()) {
            if (!DiscoveryLimits.allowed(appContext)) {
                cancelled.set(true);
                break;
            }
            DiscoverySeed seed = seeds.get(seedIndex);
            seedIndex = (seedIndex + 1) % seeds.size();

            if (configStore.findById(seed.id) != seed) {
                consecutiveEmptyPolls++;
                continue;
            }
            boolean canFetchMorePages = pagesVisited < settings.maxPagesPerRun;
            boolean canSniffMoreVideos = sniffsAttempted < settings.maxSniffsPerRun;
            DiscoveryStore.FrontierEntry entry = discoveryStore.pollNextFrontier(
                    seed.id, canFetchMorePages, canSniffMoreVideos);
            if (entry == null) {
                consecutiveEmptyPolls++;
                continue;
            }
            consecutiveEmptyPolls = 0;
            if (filters.blocks(entry.url,entry.anchorText)) {
                discoveryStore.finishFrontier(entry.urlKey,false);
                continue;
            }

            Map<String, Double> learnedWeights = weightsBySeed.getOrDefault(seed.id, Collections.emptyMap());

            boolean treatAsVideoCandidate = entry.depth > 0
                    && entry.linkKind == ExtractedLink.LinkKind.VIDEO_CANDIDATE;

            if (treatAsVideoCandidate) {
                if (discoveryStore.isPageSeen(entry.url)) {
                    discoveryStore.finishFrontier(entry.urlKey, true);
                    continue;
                }
                boolean hasDuration = LinkHeuristicScorer.hasDurationHint(entry.anchorText, entry.contextText);
                int baseFeatureScore = Math.max(
                        LinkHeuristicScorer.VIDEO_CANDIDATE_SCORE_THRESHOLD,
                        LinkHeuristicScorer.scoreVideoFeatures(
                                entry.url, entry.anchorText, hasDuration, false, false));
                ExtractedLink synthetic = new ExtractedLink(
                        entry.url, entry.anchorText, entry.contextText,
                        hasDuration, false, ExtractedLink.LinkKind.VIDEO_CANDIDATE,
                        false, entry.contextText, baseFeatureScore);
                InterestMatcher.ScoreResult scoreResult = InterestMatcher.scoreLink(seed, synthetic, learnedWeights);
                if (scoreResult.blocked || !scoreResult.shouldSniffVideo) {
                    discoveryStore.finishFrontier(entry.urlKey, true);
                    continue;
                }

                if (madeNetworkRequest && !sleepRespectingCancel(settings.requestDelayMs)) {
                    break;
                }
                if (configStore.findById(seed.id) != seed) {
                    continue;
                }
                madeNetworkRequest = true;
                sniffsAttempted++;

                notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                        pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                        videosFound, targetVideos, "正在识别视频页…");

                SniffResult result = sniffBestVideoOnMainThread(entry.url, entry.anchorText);
                VideoSource best = result.source;
                if (cancelled.get()) {
                    break;
                }
                if (configStore.findById(seed.id) != seed) {
                    continue;
                }
                if (best != null) {
                    VideoSource normalized = applyTitleFallback(best, entry.anchorText);
                    if (filters.blocks(entry.url, normalized.title) || filters.blocks(normalized.uri.toString(), normalized.title)) {
                        discoveryStore.finishFrontier(entry.urlKey,false);
                        continue;
                    }
                    List<String> archivedCats = categoryArchiveStore.archiveToMatchingCategories(normalized);
                    String resolvedDesc = LinkHeuristicScorer.resolveVideoDescription(
                            result.pageDescription, entry.contextText, entry.anchorText);
                    DiscoveredVideo discovered = DiscoveredVideo.create(
                            seed.id, normalized, resolvedDesc, scoreResult.reason, entry.score);
                    if (discoveryStore.addDiscovered(discovered, playlistStore)) {
                        videosFound++;
                        lastAddedTitle = normalized.title;
                        String progressMsg = archivedCats.isEmpty()
                                ? "已发现：" + normalized.title
                                : "已归档[" + String.join("/", archivedCats) + "]：" + normalized.title;
                        notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                                pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                                videosFound, targetVideos, progressMsg);
                    }
                }
                // Empty pages (including timeouts) get another chance in a later round.
                discoveryStore.finishFrontier(entry.urlKey, best != null);
                if (best == null) DiscoveryTasks.log(appContext, "发现", result.timedOut ? "页面识别超时" : "未识别到视频",
                        entry.url, seed.id, null, true);
                continue;
            }

            // Category / hub / root page: extract child links and enqueue prioritized candidates.
            if (madeNetworkRequest && !sleepRespectingCancel(settings.requestDelayMs)) {
                break;
            }
            if (configStore.findById(seed.id) != seed) {
                continue;
            }
            madeNetworkRequest = true;
            pagesVisited++;

            notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                    pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                    videosFound, targetVideos, "正在浏览分类页…");

            PageLinkExtractor.Result extracted;
            try {
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Referer", seed.startUrl);
                extracted = extractorRegistry.extract(entry.url, headers);
            } catch (IOException error) {
                if (!cancelled.get()) {
                    discoveryStore.finishFrontier(entry.urlKey, false);
                    DiscoveryTasks.log(appContext,"发现","页面访问失败",entry.url,seed.id,null,true);
                }
                continue;
            }
            if (cancelled.get()) {
                break;
            }

            if (configStore.findById(seed.id) != seed) {
                continue;
            }

            // Dual-track extraction: check if this page itself (including depth=0 seed pages or
            // UNKNOWN detail pages) already contains direct video streams or an embedded player.
            String effectivePageUrl = extracted.finalUrl.isBlank() ? entry.url : extracted.finalUrl;
            String pageTitleHint = !extracted.pageTitle.isBlank() ? extracted.pageTitle : entry.anchorText;
            boolean pageProducedVideo = false;
            if (extracted.hasDirectVideoSignal && !discoveryStore.isPageSeen(effectivePageUrl)) {
                String directDesc = LinkHeuristicScorer.resolveVideoDescription(
                        extracted.pageDescription, entry.contextText, pageTitleHint);
                VideoSource directBest = buildBestDirectVideo(extracted, effectivePageUrl, pageTitleHint);
                if (directBest != null) {
                    pageProducedVideo = trySaveDiscoveredVideo(
                            seed, effectivePageUrl, pageTitleHint, directDesc,
                            "页面直出视频", entry.score, directBest, filters);
                    if (pageProducedVideo) {
                        videosFound++;
                        lastAddedTitle = applyTitleFallback(directBest, pageTitleHint).title;
                        notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                                pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                                videosFound, targetVideos, "已发现：" + lastAddedTitle);
                    }
                }
                if (!pageProducedVideo
                        && videosFound < targetVideos
                        && sniffsAttempted < settings.maxSniffsPerRun
                        && !cancelled.get()) {
                    sniffsAttempted++;
                    notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                            pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                            videosFound, targetVideos, "检测到播放器，正在深度嗅探…");
                    SniffResult dualSniff = sniffBestVideoOnMainThread(effectivePageUrl, pageTitleHint);
                    if (!cancelled.get() && configStore.findById(seed.id) == seed && dualSniff.source != null) {
                        String dualDesc = LinkHeuristicScorer.resolveVideoDescription(
                                !dualSniff.pageDescription.isBlank()
                                        ? dualSniff.pageDescription
                                        : extracted.pageDescription,
                                entry.contextText, pageTitleHint);
                        pageProducedVideo = trySaveDiscoveredVideo(
                                seed, effectivePageUrl, pageTitleHint, dualDesc,
                                "页面播放器识别", entry.score, dualSniff.source, filters);
                        if (pageProducedVideo) {
                            videosFound++;
                            lastAddedTitle = applyTitleFallback(dualSniff.source, pageTitleHint).title;
                            notifyProgress(listener, true, autoRefillMode, seed.id, seed.name,
                                    pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                                    videosFound, targetVideos, "已发现：" + lastAddedTitle);
                        }
                    }
                }
            }

            if (cancelled.get() || videosFound >= targetVideos) {
                if (!cancelled.get()) {
                    discoveryStore.finishFrontier(entry.urlKey, true);
                }
                break;
            }

            int nextDepth = entry.depth + 1;
            String parentContext = !extracted.pageTitle.isBlank() ? extracted.pageTitle : entry.anchorText;
            boolean hasExplicitVideoCandidates = false;
            for (ExtractedLink rawChild : extracted.links) {
                if (rawChild.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
                    hasExplicitVideoCandidates = true;
                    break;
                }
            }
            List<DiscoveryStore.FrontierCandidate> rawBatch = new ArrayList<>(extracted.links.size());
            List<DiscoveryStore.FrontierCandidate> unknownProbePool = new ArrayList<>();

            for (ExtractedLink rawChild : extracted.links) {
                if (cancelled.get()) {
                    break;
                }
                ExtractedLink child = enrichContext(rawChild, parentContext);
                if (filters.blocks(child.url, child.anchorText)) continue;
                InterestMatcher.ScoreResult scoreResult = InterestMatcher.scoreLink(seed, child, learnedWeights);
                if (scoreResult.blocked) {
                    continue;
                }
                if (child.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
                    if (nextDepth <= seed.maxDepth && scoreResult.shouldSniffVideo) {
                        rawBatch.add(new DiscoveryStore.FrontierCandidate(child, nextDepth, scoreResult.score));
                    }
                } else if (child.kind == ExtractedLink.LinkKind.UNKNOWN
                        && !hasExplicitVideoCandidates
                        && !child.inNavChrome
                        && (child.hasThumbnailHint || child.anchorText.length() >= 8)
                        && nextDepth <= seed.maxDepth
                        && scoreResult.shouldSniffVideo) {
                    // Fallback probe: collect UNKNOWN thumbnail/titled cards, then promote highest-scored Top-K.
                    ExtractedLink probed = child.withKind(ExtractedLink.LinkKind.VIDEO_CANDIDATE);
                    unknownProbePool.add(new DiscoveryStore.FrontierCandidate(probed, nextDepth, scoreResult.score - 5.0));
                } else if (nextDepth < seed.maxDepth && scoreResult.shouldFollow) {
                    rawBatch.add(new DiscoveryStore.FrontierCandidate(child, nextDepth, scoreResult.score));
                }
            }
            if (!unknownProbePool.isEmpty()) {
                unknownProbePool.sort((a, b) -> Double.compare(b.score, a.score));
                int promoteCount = Math.min(MAX_UNKNOWN_PROBE_PROMOTIONS_PER_PAGE, unknownProbePool.size());
                for (int i = 0; i < promoteCount; i++) {
                    rawBatch.add(unknownProbePool.get(i));
                }
            }
            List<DiscoveryStore.FrontierCandidate> frontierBatch = LinkHeuristicScorer.selectTopCandidates(
                    rawBatch, MAX_VIDEO_CANDIDATES_PER_PAGE, MAX_CATEGORY_LINKS_PER_PAGE);
            if (!cancelled.get() && !frontierBatch.isEmpty()) {
                configStore.enqueueBatchIfCurrent(seed, frontierBatch);
            }
            if (!cancelled.get()) {
                boolean success = !extracted.antiBotDetected || !extracted.links.isEmpty() || pageProducedVideo;
                discoveryStore.finishFrontier(entry.urlKey, success);
                if (extracted.antiBotDetected && extracted.links.isEmpty() && !pageProducedVideo) {
                    DiscoveryTasks.log(appContext, "发现", "页面疑似反爬或需浏览器验证", entry.url, seed.id, null, true);
                }
            }
        }

        notifyProgress(listener, false, autoRefillMode, "", "",
                pagesVisited, settings.maxPagesPerRun, sniffsAttempted, settings.maxSniffsPerRun,
                videosFound, targetVideos, "本轮搜索结束");

        return new RunOutcome(videosFound, pagesVisited, sniffsAttempted, cancelled.get(), lastAddedTitle);
    }

    private List<DiscoverySeed> resolveTargetSeeds(String onlySeedId) {
        if (onlySeedId != null && !onlySeedId.isBlank()) {
            DiscoverySeed single = configStore.findById(onlySeedId);
            return (single != null && single.isValid()) ? Collections.singletonList(single) : Collections.emptyList();
        }
        return new ArrayList<>(configStore.getEnabled());
    }

    private static int computeTargetVideos(DiscoveryConfigStore.DiscoverySettings settings,
                                           int currentUnwatched, boolean autoRefillMode) {
        if (autoRefillMode) {
            if (currentUnwatched >= settings.lowWatermark) {
                return 0;
            }
            int neededToReachWatermark = settings.lowWatermark - currentUnwatched;
            int poolSpace = Math.max(0, settings.maxUnwatchedPool - currentUnwatched);
            return Math.min(settings.videosPerRun, Math.min(neededToReachWatermark, poolSpace));
        }
        return settings.videosPerRun;
    }

    private record SniffResult(VideoSource source, boolean timedOut, String pageDescription) {}

    private SniffResult sniffBestVideoOnMainThread(String pageUrl, String titleHint) {
        CountDownLatch latch = new CountDownLatch(1);
        activeSniffLatch = latch;
        AtomicReference<SniffResult> bestRef = new AtomicReference<>(new SniffResult(null, true, ""));

        mainHandler.post(() -> {
            if (cancelled.get()) {
                latch.countDown();
                return;
            }
            if (activeSniffer == null) {
                activeSniffer = new PageVideoSniffer(appContext);
            }
            final PageVideoSniffer snifferRef = activeSniffer;
            snifferRef.sniff(pageUrl, titleHint, null, new PageVideoSniffer.Listener() {
                @Override
                public void onHitsUpdated(List<VideoSource> hits) {
                    // Wait for settle/completion to pick the highest-ranked main video.
                }

                @Override
                public void onCompleted(List<VideoSource> hits, boolean timedOut) {
                    String pageDesc = snifferRef.getLastPageDescription();
                    bestRef.set(new SniffResult(
                            hits == null || hits.isEmpty() ? null : hits.get(0),
                            timedOut,
                            pageDesc == null ? "" : pageDesc));
                    latch.countDown();
                }
            });
        });

        try {
            boolean finished = latch.await(SNIFF_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                mainHandler.post(() -> {
                    PageVideoSniffer sniffer = activeSniffer;
                    if (sniffer != null) {
                        sniffer.cancel();
                    }
                });
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cancelled.set(true);
        } finally {
            activeSniffLatch = null;
        }
        return bestRef.get();
    }

    private VideoSource buildBestDirectVideo(PageLinkExtractor.Result extracted,
                                             String pageUrl, String titleHint) {
        if (extracted == null || extracted.directVideoUrls.isEmpty()) {
            return null;
        }
        String ua = VideoSniffer.cleanMobileUserAgent(null);
        VideoSource fallback = null;
        for (String mediaUrl : extracted.directVideoUrls) {
            if (mediaUrl == null || mediaUrl.isBlank()) {
                continue;
            }
            Uri uri = Uri.parse(mediaUrl);
            if (!VideoSniffer.isHttpUrl(uri) || VideoSniffer.isIgnoredResource(uri)) {
                continue;
            }
            String mime = VideoSniffer.detectMimeFromUrl(uri);
            Map<String, String> headers = VideoSniffer.collectHeaders(mediaUrl, null, pageUrl, ua);
            String title = VideoSniffer.resolveTitle(titleHint, uri);
            VideoSource candidate = VideoSource.web(mediaUrl, title, mime, headers, pageUrl, null);
            String badge = candidate.formatBadge();
            if ("HLS".equals(badge) || "DASH".equals(badge)) {
                return candidate;
            }
            if (fallback == null) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    private boolean trySaveDiscoveredVideo(DiscoverySeed seed, String pageUrl, String titleHint,
                                           String contextText, String matchReason, double score,
                                           VideoSource rawSource, DiscoveryFilters filters) {
        VideoSource normalized = applyTitleFallback(rawSource, titleHint);
        if (filters.blocks(pageUrl, normalized.title)
                || filters.blocks(normalized.uri.toString(), normalized.title)) {
            return false;
        }
        categoryArchiveStore.archiveToMatchingCategories(normalized);
        DiscoveredVideo discovered = DiscoveredVideo.create(
                seed.id, normalized, contextText, matchReason, score);
        return discoveryStore.addDiscovered(discovered, playlistStore);
    }

    private static VideoSource applyTitleFallback(VideoSource source, String anchorHint) {
        if (anchorHint == null || anchorHint.isBlank()) {
            return source;
        }
        boolean genericTitle = source.title == null
                || source.title.isBlank()
                || source.title.equals("网页视频")
                || source.title.equals(source.hostSummary());
        if (!genericTitle) {
            return source;
        }
        return new VideoSource(
                source.id, source.sourceType, source.uri, anchorHint.trim(),
                source.mimeType, source.headers, source.pageUrl, source.posterUrl, source.detectedAt);
    }

    private static ExtractedLink enrichContext(ExtractedLink child, String parentContext) {
        String baseSummary = !child.summaryHint.isBlank()
                ? child.summaryHint
                : LinkHeuristicScorer.resolveListSummary("", "", child.contextText, child.anchorText);
        String combined = baseSummary;
        if (parentContext != null && !parentContext.isBlank() && !combined.contains(parentContext)) {
            combined = combined.isBlank()
                    ? parentContext
                    : (parentContext + " · " + combined);
        }
        if (combined.length() > LinkHeuristicScorer.MAX_META_DESCRIPTION_CHARS) {
            combined = combined.substring(0, LinkHeuristicScorer.MAX_META_DESCRIPTION_CHARS).trim();
        }
        return new ExtractedLink(child.url, child.anchorText, combined,
                child.hasDurationHint, child.hasThumbnailHint, child.kind,
                child.inNavChrome, baseSummary, child.videoFeatureScore);
    }

    private boolean sleepRespectingCancel(long delayMs) {
        long remaining = delayMs;
        while (remaining > 0 && !cancelled.get()) {
            long step = Math.min(remaining, 200L);
            try {
                Thread.sleep(step);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelled.set(true);
                return false;
            }
            remaining -= step;
        }
        return !cancelled.get();
    }

    private void notifyProgress(ProgressListener listener, boolean running, boolean autoRefillMode,
                                String seedId, String seedName, int pagesVisited, int maxPages,
                                int sniffsAttempted, int maxSniffs, int videosFound,
                                int targetVideos, String message) {
        if (listener == null) {
            return;
        }
        listener.onProgress(new RunSnapshot(
                running, autoRefillMode, seedId, seedName,
                pagesVisited, maxPages, sniffsAttempted, maxSniffs,
                videosFound, targetVideos, message));
    }
}
