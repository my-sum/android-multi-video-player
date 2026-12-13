package com.local.multivideo.cache;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import com.local.multivideo.MainActivity;
import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.DiscoveryTasks;
import com.local.multivideo.sniffer.VideoLinkRefresher;
import com.local.multivideo.sniffer.VideoSniffer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Background dataSync foreground service that caches network videos (MP4/WebM/MKV & HLS .m3u8)
 * into {@code video_cache/} with resume support, live header/cookie injection, and 401/403/404
 * auto-refresh recovery.
 */
public final class BackgroundCacheService extends Service {
    private static final String ACTION_ENQUEUE = "com.local.multivideo.cache.ENQUEUE";
    private static final String ACTION_CANCEL_KEY = "com.local.multivideo.cache.CANCEL_KEY";
    private static final String ACTION_PAUSE_ALL = "com.local.multivideo.cache.PAUSE_ALL";
    private static final String EXTRA_KEYS = "cache_keys";
    private static final String EXTRA_KEY = "cache_key";
    private static final String EXTRA_ALLOW_CELLULAR = "allow_cellular";

    private static final String CHANNEL_ID = "video_cache_status";
    private static final int FOREGROUND_NOTIFICATION_ID = 1011;
    private static final int SUMMARY_NOTIFICATION_ID = 1012;

    private static final int MAX_CONCURRENT_VIDEOS = 2;
    private static final int HLS_SEGMENT_THREADS = 3;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 25_000;
    private static final int MAX_REDIRECTS = 6;
    private static final long MIN_FREE_SPACE_BYTES = 200L * 1024L * 1024L;
    private static final long REFRESH_WAIT_SECONDS = 15L;
    private static final long PROGRESS_DB_THROTTLE_MS = 500L;

    private static volatile BackgroundCacheService runningInstance;

    private final ConcurrentLinkedQueue<String> pendingQueue = new ConcurrentLinkedQueue<>();
    private final Set<String> queuedOrActiveKeys = ConcurrentHashMap.newKeySet();
    private final Set<String> cellularAllowedKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final AtomicInteger batchCompleted = new AtomicInteger(0);
    private final AtomicInteger batchFailed = new AtomicInteger(0);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private VideoCacheStore cacheStore;
    private NotificationManager notificationManager;
    private ExecutorService videoExecutor;
    private volatile String activeDisplayTitle = "";
    private volatile int activeDisplayProgress;
    private volatile long lastNotifUpdateMs;
    private volatile boolean stopping;

    public static void enqueueKeys(Context context, List<String> cacheKeys, boolean allowCellular) {
        if (context == null || cacheKeys == null || cacheKeys.isEmpty()) {
            return;
        }
        Intent intent = new Intent(context, BackgroundCacheService.class);
        intent.setAction(ACTION_ENQUEUE);
        intent.putStringArrayListExtra(EXTRA_KEYS, new ArrayList<>(cacheKeys));
        intent.putExtra(EXTRA_ALLOW_CELLULAR, allowCellular);
        try {
            context.startForegroundService(intent);
        } catch (IllegalStateException | SecurityException ignored) {
            // If foreground service launch is blocked in background, keep entries queued/paused cleanly.
        }
    }

    public static void cancelKey(Context context, String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return;
        }
        BackgroundCacheService service = runningInstance;
        if (service != null) {
            service.cancelSingleKey(cacheKey);
        }
    }

    public static void pauseAll(Context context) {
        BackgroundCacheService service = runningInstance;
        if (service != null) {
            service.pauseAllActive();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        runningInstance = this;
        cacheStore = VideoCacheStore.get(this);
        notificationManager = getSystemService(NotificationManager.class);
        videoExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_VIDEOS);
        ensureNotificationChannel();
        startForeground(
                FOREGROUND_NOTIFICATION_ID,
                buildProgressNotification(getString(R.string.cache_notif_preparing)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        stopping = false;
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_PAUSE_ALL.equals(action)) {
                pauseAllActive();
                return START_NOT_STICKY;
            }
            if (ACTION_CANCEL_KEY.equals(action)) {
                String key = intent.getStringExtra(EXTRA_KEY);
                if (key != null) {
                    cancelSingleKey(key);
                }
                checkIdleAndStop();
                return START_NOT_STICKY;
            }
            ArrayList<String> keys = intent.getStringArrayListExtra(EXTRA_KEYS);
            boolean allowCellular = intent.getBooleanExtra(EXTRA_ALLOW_CELLULAR, false);
            if (keys != null) {
                for (String key : keys) {
                    if (key == null || key.isBlank()) {
                        continue;
                    }
                    if (allowCellular) {
                        cellularAllowedKeys.add(key);
                    }
                    if (queuedOrActiveKeys.add(key)) {
                        pendingQueue.add(key);
                    }
                }
            }
        }
        pumpWorkers();
        updateProgressNotification(true);
        checkIdleAndStop();
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        pauseAllActive();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (runningInstance == this) {
            runningInstance = null;
        }
        for (AtomicBoolean flag : cancelFlags.values()) {
            flag.set(true);
        }
        cancelFlags.clear();
        if (videoExecutor != null) {
            videoExecutor.shutdownNow();
            videoExecutor = null;
        }
        super.onDestroy();
    }

    private void cancelSingleKey(String cacheKey) {
        pendingQueue.remove(cacheKey);
        queuedOrActiveKeys.remove(cacheKey);
        cellularAllowedKeys.remove(cacheKey);
        AtomicBoolean flag = cancelFlags.get(cacheKey);
        if (flag != null) {
            flag.set(true);
        }
    }

    private void pauseAllActive() {
        pendingQueue.clear();
        for (String key : new ArrayList<>(queuedOrActiveKeys)) {
            AtomicBoolean flag = cancelFlags.get(key);
            if (flag != null) {
                flag.set(true);
            }
            VideoCacheEntry entry = cacheStore.getByKey(key);
            if (entry != null && !entry.isReadyOnDisk()
                    && (entry.status == VideoCacheEntry.Status.QUEUED
                    || entry.status == VideoCacheEntry.Status.DOWNLOADING)) {
                cacheStore.markStatus(key, VideoCacheEntry.Status.PAUSED, "");
            }
        }
        queuedOrActiveKeys.clear();
        cellularAllowedKeys.clear();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void pumpWorkers() {
        if (stopping || videoExecutor == null || videoExecutor.isShutdown()) {
            return;
        }
        while (activeWorkers.get() < MAX_CONCURRENT_VIDEOS) {
            String nextKey = pendingQueue.poll();
            if (nextKey == null) {
                break;
            }
            activeWorkers.incrementAndGet();
            videoExecutor.execute(() -> runDownloadTask(nextKey));
        }
    }

    private void runDownloadTask(String cacheKey) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelFlags.put(cacheKey, cancelled);
        try {
            VideoCacheEntry entry = cacheStore.getByKey(cacheKey);
            if (entry == null || entry.isReadyOnDisk() || cancelled.get()) {
                return;
            }
            VideoSource source = entry.toVideoSource();
            if (source == null || !source.isNetwork()) {
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.FAILED, "无效的视频链接");
                batchFailed.incrementAndGet();
                return;
            }
            boolean allowCellular = cellularAllowedKeys.contains(cacheKey);
            if (!checkNetworkAllowed(cacheKey, allowCellular)) {
                return;
            }
            if (!hasEnoughFreeSpace()) {
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.PAUSED, "设备可用存储空间不足");
                return;
            }

            activeDisplayTitle = source.title;
            activeDisplayProgress = entry.progress;
            cacheStore.updateProgress(cacheKey, entry.localPath, entry.isDirectory,
                    entry.progress, entry.bytesDownloaded, entry.totalBytes);
            updateProgressNotification(true);

            downloadWithAutoRefreshRetry(cacheKey, source, allowCellular, cancelled);
        } finally {
            cancelFlags.remove(cacheKey);
            queuedOrActiveKeys.remove(cacheKey);
            cellularAllowedKeys.remove(cacheKey);
            activeWorkers.decrementAndGet();
            pumpWorkers();
            updateProgressNotification(true);
            checkIdleAndStop();
        }
    }

    private void downloadWithAutoRefreshRetry(
            String cacheKey,
            VideoSource source,
            boolean allowCellular,
            AtomicBoolean cancelled) {
        boolean refreshedOnce = false;
        VideoSource currentSource = source;
        while (true) {
            try {
                if (VideoCacheKey.isHlsCandidate(currentSource)) {
                    downloadHls(cacheKey, currentSource, allowCellular, cancelled);
                } else {
                    downloadProgressiveOrRedirectHls(cacheKey, currentSource, allowCellular, cancelled);
                }
                batchCompleted.incrementAndGet();
                return;
            } catch (CancelledException e) {
                if (e.waitingWifi) {
                    cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.WAITING_WIFI, "");
                } else if (e.lowSpace) {
                    cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.PAUSED, "设备可用存储空间不足");
                }
                return;
            } catch (SkipCacheException e) {
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.SKIPPED, e.getMessage());
                return;
            } catch (ExpiredStreamException e) {
                if (!refreshedOnce && currentSource.canRefreshFromPage() && !cancelled.get()) {
                    refreshedOnce = true;
                    VideoSource fresh = tryRefreshExpiredLink(currentSource);
                    if (fresh != null && fresh.uri != null) {
                        VideoLinkRefresher.persistRefresh(this, currentSource, fresh);
                        cacheStore.updateSourceMetadata(cacheKey, fresh);
                        currentSource = fresh;
                        continue;
                    }
                }
                String reason = e.getMessage() == null || e.getMessage().isBlank()
                        ? "视频链接已失效" : e.getMessage();
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.FAILED, reason);
                DiscoveryTasks.log(this, "缓存", "缓存失败：" + reason, currentSource.pageUrl, null, currentSource, true);
                batchFailed.incrementAndGet();
                return;
            } catch (HttpErrorException e) {
                if (!refreshedOnce && e.isLikelyExpired() && currentSource.canRefreshFromPage() && !cancelled.get()) {
                    refreshedOnce = true;
                    VideoSource fresh = tryRefreshExpiredLink(currentSource);
                    if (fresh != null && fresh.uri != null) {
                        VideoLinkRefresher.persistRefresh(this, currentSource, fresh);
                        cacheStore.updateSourceMetadata(cacheKey, fresh);
                        currentSource = fresh;
                        continue;
                    }
                }
                String reason = "HTTP " + e.statusCode + "（链接可能已失效）";
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.FAILED, reason);
                DiscoveryTasks.log(this, "缓存", "缓存失败：" + reason, currentSource.pageUrl, null, currentSource, true);
                batchFailed.incrementAndGet();
                return;
            } catch (Exception e) {
                if (cancelled.get()) {
                    return;
                }
                String msg = e.getMessage();
                String reason = (msg == null || msg.isBlank()) ? "网络下载异常" : msg;
                if (reason.length() > 80) {
                    reason = reason.substring(0, 80);
                }
                cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.FAILED, reason);
                DiscoveryTasks.log(this, "缓存", "缓存失败：" + reason, currentSource.pageUrl, null, currentSource, true);
                batchFailed.incrementAndGet();
                return;
            }
        }
    }

    private void downloadProgressiveOrRedirectHls(
            String cacheKey,
            VideoSource source,
            boolean allowCellular,
            AtomicBoolean cancelled) throws Exception {
        String ext = VideoCacheKey.fileExtensionFor(source.uri.toString(), source.mimeType);
        if (".m3u8".equals(ext)) {
            downloadHls(cacheKey, source, allowCellular, cancelled);
            return;
        }
        File cacheDir = cacheStore.getCacheDir();
        File finalFile = new File(cacheDir, cacheKey + ext);
        File partFile = new File(cacheDir, cacheKey + ext + ".part");
        long existingBytes = partFile.exists() ? partFile.length() : 0L;

        Map<String, String> headers = VideoSniffer.resolveLiveHeaders(source);
        HttpURLConnection conn = openConnectionFollowingRedirects(
                source.uri.toString(), headers, existingBytes > 0 ? "bytes=" + existingBytes + "-" : null);
        try {
            int code = conn.getResponseCode();
            if (code == 416 && existingBytes > 0) {
                conn.disconnect();
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                existingBytes = 0L;
                conn = openConnectionFollowingRedirects(source.uri.toString(), headers, null);
                code = conn.getResponseCode();
            }
            if (code >= 400) {
                throw new HttpErrorException(code);
            }
            String contentType = conn.getContentType();
            String finalUrl = conn.getURL().toString();
            if (VideoCacheKey.isHlsContentType(contentType) || finalUrl.toLowerCase(Locale.ROOT).contains(".m3u8")) {
                conn.disconnect();
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                VideoSource hlsSource = new VideoSource(
                        source.id, source.sourceType, android.net.Uri.parse(finalUrl),
                        source.title, "application/vnd.apple.mpegurl",
                        source.headers, source.pageUrl, source.posterUrl, source.detectedAt);
                downloadHls(cacheKey, hlsSource, allowCellular, cancelled);
                return;
            }
            if (isLikelyHtmlOrJsonContentType(contentType)) {
                throw new ExpiredStreamException("链接返回非视频页面（可能已失效）");
            }

            boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0);
            if (!append) {
                existingBytes = 0L;
            }
            long contentLength = conn.getContentLengthLong();
            long totalBytes = contentLength > 0 ? existingBytes + contentLength : -1L;

            long downloaded = existingBytes;
            long lastReportMs = 0L;
            boolean dirtyProgress = false;
            try (InputStream in = conn.getInputStream();
                 RandomAccessFile out = new RandomAccessFile(partFile, "rw")) {
                if (append) {
                    out.seek(existingBytes);
                } else {
                    out.setLength(0L);
                }
                byte[] buffer = new byte[32 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    checkAbortConditions(cacheKey, allowCellular, cancelled);
                    out.write(buffer, 0, read);
                    downloaded += read;
                    dirtyProgress = true;
                    long now = System.currentTimeMillis();
                    if (now - lastReportMs >= PROGRESS_DB_THROTTLE_MS) {
                        lastReportMs = now;
                        dirtyProgress = false;
                        int pct = totalBytes > 0 ? (int) Math.min(99L, (downloaded * 100L) / totalBytes) : 0;
                        activeDisplayTitle = source.title;
                        activeDisplayProgress = pct;
                        cacheStore.updateProgress(cacheKey, finalFile.getAbsolutePath(), false,
                                pct, downloaded, totalBytes);
                        updateProgressNotification(false);
                    }
                }
            } catch (Exception ex) {
                if (dirtyProgress && downloaded > 0L) {
                    int pct = totalBytes > 0 ? (int) Math.min(99L, (downloaded * 100L) / totalBytes) : 0;
                    cacheStore.updateProgressSnapshot(cacheKey, finalFile.getAbsolutePath(), false,
                            pct, downloaded, totalBytes);
                }
                throw ex;
            }

            if (downloaded <= 0L) {
                throw new IOException("下载内容为空");
            }
            if (finalFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                finalFile.delete();
            }
            if (!partFile.renameTo(finalFile)) {
                throw new IOException("写入缓存文件失败");
            }
            cacheStore.markReady(cacheKey, finalFile.getAbsolutePath(), false, source.formatBadge(), downloaded);
        } finally {
            conn.disconnect();
        }
    }

    private void downloadHls(
            String cacheKey,
            VideoSource source,
            boolean allowCellular,
            AtomicBoolean cancelled) throws Exception {
        Map<String, String> headers = VideoSniffer.resolveLiveHeaders(source);
        FetchTextResult first = fetchText(source.uri.toString(), headers);
        String mediaUrl = first.finalUrl;
        String mediaText = first.body;
        if (mediaText == null || !mediaText.contains("#EXTM3U")) {
            throw new ExpiredStreamException("HLS 列表内容无效（链接可能已失效）");
        }

        if (HlsPlaylistParser.isMasterPlaylist(mediaText)) {
            String variantUrl = HlsPlaylistParser.selectBestVariantUrl(mediaText, mediaUrl);
            if (variantUrl == null || variantUrl.isBlank()) {
                throw new ExpiredStreamException("未找到可用的 HLS 清晰度流（链接可能已失效）");
            }
            FetchTextResult variant = fetchText(variantUrl, headers);
            mediaUrl = variant.finalUrl;
            mediaText = variant.body;
            if (mediaText == null || !mediaText.contains("#EXTM3U")) {
                throw new ExpiredStreamException("HLS 清晰度列表无效（链接可能已失效）");
            }
        }

        HlsPlaylistParser.ParsedMediaPlaylist parsed =
                HlsPlaylistParser.parseAndRewriteMediaPlaylist(mediaText, mediaUrl);
        if (parsed.isLive) {
            throw new SkipCacheException("直播流不支持离线缓存");
        }
        if (parsed.resources.isEmpty()) {
            throw new ExpiredStreamException("HLS 播放列表无有效分片（链接可能已失效）");
        }

        File hlsDir = new File(cacheStore.getCacheDir(), cacheKey);
        if (!hlsDir.exists() && !hlsDir.mkdirs()) {
            throw new IOException("无法创建缓存目录");
        }
        File indexFile = new File(hlsDir, "index.m3u8");
        int totalItems = parsed.resources.size();
        AtomicInteger completedItems = new AtomicInteger(0);
        AtomicLong downloadedBytes = new AtomicLong(0L);
        AtomicLong lastProgressDbWriteMs = new AtomicLong(0L);
        AtomicBoolean progressDirty = new AtomicBoolean(false);
        AtomicReference<Exception> firstError = new AtomicReference<>();
        AtomicBoolean localAbort = new AtomicBoolean(false);

        ExecutorService segPool = Executors.newFixedThreadPool(HLS_SEGMENT_THREADS);
        List<Future<?>> futures = new ArrayList<>(totalItems);
        try {
            for (HlsPlaylistParser.ResourceItem item : parsed.resources) {
                futures.add(segPool.submit(() -> {
                    if (localAbort.get() || cancelled.get()) {
                        return;
                    }
                    try {
                        checkAbortConditions(cacheKey, allowCellular, cancelled);
                        File target = new File(hlsDir, item.localName);
                        if (target.exists() && target.length() > 0L) {
                            downloadedBytes.addAndGet(target.length());
                        } else {
                            long written = downloadSegmentFile(item, target, headers, cacheKey, allowCellular, cancelled);
                            downloadedBytes.addAndGet(written);
                        }
                        int done = completedItems.incrementAndGet();
                        int pct = Math.min(99, (done * 100) / totalItems);
                        activeDisplayTitle = source.title;
                        activeDisplayProgress = pct;
                        progressDirty.set(true);
                        long now = System.currentTimeMillis();
                        long prevWrite = lastProgressDbWriteMs.get();
                        if ((now - prevWrite >= PROGRESS_DB_THROTTLE_MS || done == totalItems)
                                && lastProgressDbWriteMs.compareAndSet(prevWrite, now)) {
                            progressDirty.set(false);
                            cacheStore.updateProgress(cacheKey, indexFile.getAbsolutePath(), true,
                                    pct, downloadedBytes.get(), -1L);
                        }
                        updateProgressNotification(false);
                    } catch (Exception ex) {
                        if (firstError.compareAndSet(null, ex)) {
                            localAbort.set(true);
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            segPool.shutdownNow();
        }

        Exception err = firstError.get();
        if (err != null) {
            if (progressDirty.getAndSet(false) && completedItems.get() > 0) {
                int pct = Math.min(99, (completedItems.get() * 100) / totalItems);
                cacheStore.updateProgressSnapshot(cacheKey, indexFile.getAbsolutePath(), true,
                        pct, downloadedBytes.get(), -1L);
            }
            throw err;
        }
        try {
            checkAbortConditions(cacheKey, allowCellular, cancelled);
        } catch (CancelledException abortEx) {
            if (progressDirty.getAndSet(false) && completedItems.get() > 0) {
                int pct = Math.min(99, (completedItems.get() * 100) / totalItems);
                cacheStore.updateProgressSnapshot(cacheKey, indexFile.getAbsolutePath(), true,
                        pct, downloadedBytes.get(), -1L);
            }
            throw abortEx;
        }

        File indexTmp = new File(hlsDir, "index.m3u8.tmp");
        try (FileOutputStream fos = new FileOutputStream(indexTmp)) {
            fos.write(parsed.rewrittenPlaylist.getBytes(StandardCharsets.UTF_8));
        }
        if (indexFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            indexFile.delete();
        }
        if (!indexTmp.renameTo(indexFile)) {
            throw new IOException("写入离线播放列表失败");
        }
        long diskBytes = VideoCacheStore.computeDiskSize(hlsDir);
        cacheStore.markReady(cacheKey, indexFile.getAbsolutePath(), true, "HLS", diskBytes);
    }

    private long downloadSegmentFile(
            HlsPlaylistParser.ResourceItem item,
            File targetFile,
            Map<String, String> headers,
            String cacheKey,
            boolean allowCellular,
            AtomicBoolean cancelled) throws Exception {
        String rangeHeader = null;
        if (item.hasByteRange()) {
            long end = item.rangeStart + item.rangeLength - 1L;
            rangeHeader = "bytes=" + item.rangeStart + "-" + end;
        }
        Exception lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            checkAbortConditions(cacheKey, allowCellular, cancelled);
            File part = new File(targetFile.getParentFile(), targetFile.getName() + ".part");
            HttpURLConnection conn = openConnectionFollowingRedirects(item.remoteUrl, headers, rangeHeader);
            try {
                int code = conn.getResponseCode();
                if (code >= 400) {
                    throw new HttpErrorException(code);
                }
                long written = 0L;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[16 * 1024];
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        checkAbortConditions(cacheKey, allowCellular, cancelled);
                        out.write(buf, 0, read);
                        written += read;
                    }
                }
                if (written <= 0L) {
                    throw new IOException("分片内容为空");
                }
                if (targetFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    targetFile.delete();
                }
                if (!part.renameTo(targetFile)) {
                    throw new IOException("分片落盘失败");
                }
                return written;
            } catch (HttpErrorException e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                if (e.isLikelyExpired()) {
                    throw e;
                }
                lastErr = e;
            } catch (CancelledException e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw e;
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                lastErr = e;
            } finally {
                conn.disconnect();
            }
        }
        throw lastErr != null ? lastErr : new IOException("分片下载失败");
    }

    private FetchTextResult fetchText(String rawUrl, Map<String, String> headers) throws Exception {
        HttpURLConnection conn = openConnectionFollowingRedirects(rawUrl, headers, null);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) {
                throw new HttpErrorException(code);
            }
            String finalUrl = conn.getURL().toString();
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int read;
                long total = 0L;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > 4L * 1024L * 1024L) {
                        throw new IOException("播放列表文件过大");
                    }
                    out.write(buf, 0, read);
                }
                return new FetchTextResult(finalUrl, out.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            conn.disconnect();
        }
    }

    private HttpURLConnection openConnectionFollowingRedirects(
            String startUrl,
            Map<String, String> headers,
            String rangeHeader) throws IOException {
        String currentUrl = startUrl;
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            if (rangeHeader != null && !rangeHeader.isBlank()) {
                conn.setRequestProperty("Range", rangeHeader);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isBlank()) {
                    throw new IOException("重定向目标为空");
                }
                currentUrl = HlsPlaylistParser.resolveUrl(currentUrl, location);
                continue;
            }
            return conn;
        }
        throw new IOException("重定向次数过多");
    }

    private static boolean isLikelyHtmlOrJsonContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("text/html")
                || lower.contains("application/xhtml")
                || lower.contains("application/json")
                || lower.contains("text/xml")
                || lower.contains("application/xml");
    }

    private VideoSource tryRefreshExpiredLink(VideoSource expired) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<VideoSource> result = new AtomicReference<>();
        Object refreshTag = new Object();
        VideoLinkRefresher refresher = VideoLinkRefresher.getShared(getApplicationContext());
        refresher.refresh(refreshTag, expired, new VideoLinkRefresher.Callback() {
            @Override
            public void onRefreshed(VideoSource refreshedSource) {
                result.set(refreshedSource);
                latch.countDown();
            }

            @Override
            public void onRefreshFailed() {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(REFRESH_WAIT_SECONDS, TimeUnit.SECONDS)) {
                refresher.cancelForTag(refreshTag);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            refresher.cancelForTag(refreshTag);
        }
        return result.get();
    }

    private boolean checkNetworkAllowed(String cacheKey, boolean allowCellular) {
        if (allowCellular) {
            return VideoCacheManager.hasNetwork(this);
        }
        if (VideoCacheManager.isWifiOrUnmetered(this)) {
            return true;
        }
        cacheStore.markStatus(cacheKey, VideoCacheEntry.Status.WAITING_WIFI, "");
        return false;
    }

    private void checkAbortConditions(String cacheKey, boolean allowCellular, AtomicBoolean cancelled)
            throws CancelledException {
        if (cancelled.get()) {
            throw new CancelledException(false, false);
        }
        if (!allowCellular && !VideoCacheManager.isWifiOrUnmetered(this)) {
            throw new CancelledException(true, false);
        }
        if (!hasEnoughFreeSpace()) {
            throw new CancelledException(false, true);
        }
    }

    private boolean hasEnoughFreeSpace() {
        try {
            long usable = cacheStore.getCacheDir().getUsableSpace();
            return usable <= 0L || usable >= MIN_FREE_SPACE_BYTES;
        } catch (Exception ignored) {
            return true;
        }
    }

    private void checkIdleAndStop() {
        if (activeWorkers.get() == 0 && pendingQueue.isEmpty() && !stopping) {
            stopping = true;
            mainHandler.post(() -> {
                if (activeWorkers.get() == 0 && pendingQueue.isEmpty()) {
                    postSummaryNotification();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                } else {
                    stopping = false;
                }
            });
        }
    }

    private void ensureNotificationChannel() {
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.cache_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    private void updateProgressNotification(boolean force) {
        if (notificationManager == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && now - lastNotifUpdateMs < 600L) {
            return;
        }
        lastNotifUpdateMs = now;
        int remaining = Math.max(1, pendingQueue.size() + activeWorkers.get());
        String title = activeDisplayTitle == null || activeDisplayTitle.isBlank()
                ? getString(R.string.unknown_video) : activeDisplayTitle;
        String text = activeDisplayProgress > 0
                ? getString(R.string.cache_notif_progress, title, activeDisplayProgress, remaining)
                : getString(R.string.cache_notif_running, title, remaining);
        notificationManager.notify(FOREGROUND_NOTIFICATION_ID, buildProgressNotification(text));
    }

    private void postSummaryNotification() {
        int ok = batchCompleted.getAndSet(0);
        int fail = batchFailed.getAndSet(0);
        if (notificationManager == null || (ok == 0 && fail == 0)) {
            return;
        }
        String text;
        if (ok > 0 && fail == 0) {
            text = getString(R.string.cache_notif_done, ok);
        } else if (ok > 0) {
            text = getString(R.string.cache_notif_partial, ok, fail);
        } else {
            text = getString(R.string.cache_notif_failed, fail);
        }
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.cache_notif_title))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(launchMainPendingIntent())
                .build();
        notificationManager.notify(SUMMARY_NOTIFICATION_ID, notification);
    }

    private Notification buildProgressNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.cache_notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(launchMainPendingIntent())
                .build();
    }

    private PendingIntent launchMainPendingIntent() {
        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 11, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static final class FetchTextResult {
        final String finalUrl;
        final String body;

        FetchTextResult(String finalUrl, String body) {
            this.finalUrl = finalUrl;
            this.body = body;
        }
    }

    private static final class CancelledException extends Exception {
        final boolean waitingWifi;
        final boolean lowSpace;

        CancelledException(boolean waitingWifi, boolean lowSpace) {
            this.waitingWifi = waitingWifi;
            this.lowSpace = lowSpace;
        }
    }

    private static final class SkipCacheException extends Exception {
        SkipCacheException(String message) {
            super(message);
        }
    }

    private static final class ExpiredStreamException extends Exception {
        ExpiredStreamException(String message) {
            super(message);
        }
    }

    private static final class HttpErrorException extends Exception {
        final int statusCode;

        HttpErrorException(int statusCode) {
            super("HTTP " + statusCode);
            this.statusCode = statusCode;
        }

        boolean isLikelyExpired() {
            return statusCode == 400
                    || statusCode == 401
                    || statusCode == 403
                    || statusCode == 404
                    || statusCode == 410
                    || statusCode == 412
                    || statusCode == 451
                    || statusCode == 502
                    || statusCode == 503;
        }
    }
}
