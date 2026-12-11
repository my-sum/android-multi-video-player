package com.local.multivideo;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.media3.common.MimeTypes;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class BackgroundSniffService extends Service {
    private static final String EXTRA_URL = "url";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_HEADERS = "headers";
    private static final String EXTRA_AUTO_CAPTURE = "auto_capture";
    private static final String CHANNEL_ID = "video_sniff_status";
    private static final int FOREGROUND_NOTIFICATION_ID = 1001;
    private static final int RESULT_NOTIFICATION_ID = 1002;
    private static final long PAGE_TIMEOUT_MS = 14_000L;
    private static final long SETTLE_AFTER_HIT_MS = 1_400L;

    private static final String AUTO_PROBE_JS = VideoSniffer.DOM_SCAN_JS + """
            (function() {
              try {
                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  v.muted = true;
                  if (v.paused && typeof v.play === 'function') {
                    var p = v.play();
                    if (p && typeof p.catch === 'function') p.catch(function(){});
                  }
                }
              } catch (e) {}
            })();
            """;

    private static final class SniffTask {
        final String url;
        final String titleHint;
        final Map<String, String> headers;
        final boolean autoCapture;

        SniffTask(String url, String titleHint, Map<String, String> headers, boolean autoCapture) {
            this.url = url;
            this.titleHint = titleHint;
            this.headers = headers;
            this.autoCapture = autoCapture;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
    private final Queue<SniffTask> queue = new ArrayDeque<>();
    private final List<VideoSource> activeHits = new ArrayList<>();

    private PlaylistStore playlistStore;
    private NotificationManager notificationManager;
    private WebView hiddenWebView;
    private volatile String webUserAgent = "";
    private volatile String activePageUrl = "";
    private volatile String activePageTitle = "";

    private SniffTask currentTask;
    private boolean taskRunning;
    private int batchAddedCount;
    private int batchFailedCount;
    private String lastAddedTitle;

    private final Runnable timeoutRunnable = () -> finishCurrentTask(true);
    private final Runnable settleRunnable = () -> finishCurrentTask(false);

    static void enqueue(Context context, String url, String title, Map<String, String> headers) {
        enqueue(context, url, title, headers, false);
    }

    static void enqueue(Context context, String url, String title,
                        Map<String, String> headers, boolean autoCapture) {
        Intent intent = new Intent(context, BackgroundSniffService.class);
        intent.putExtra(EXTRA_URL, url);
        intent.putExtra(EXTRA_AUTO_CAPTURE, autoCapture);
        if (title != null && !title.isBlank()) {
            intent.putExtra(EXTRA_TITLE, title);
        }
        if (headers != null && !headers.isEmpty()) {
            Bundle b = new Bundle();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                b.putString(entry.getKey(), entry.getValue());
            }
            intent.putExtra(EXTRA_HEADERS, b);
        }
        try {
            context.startForegroundService(intent);
        } catch (IllegalStateException | SecurityException ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        playlistStore = PlaylistStore.get(this);
        notificationManager = getSystemService(NotificationManager.class);
        ensureNotificationChannel();
        startForeground(
                FOREGROUND_NOTIFICATION_ID,
                buildProgressNotification(getString(R.string.sniff_notif_running, 1)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String url = intent.getStringExtra(EXTRA_URL);
            String title = intent.getStringExtra(EXTRA_TITLE);
            boolean autoCapture = intent.getBooleanExtra(EXTRA_AUTO_CAPTURE, false);
            Map<String, String> headers = new LinkedHashMap<>();
            Bundle b = intent.getBundleExtra(EXTRA_HEADERS);
            if (b != null) {
                for (String k : b.keySet()) {
                    String v = b.getString(k);
                    if (v != null && !v.isBlank()) {
                        headers.put(k, v);
                    }
                }
            }
            if (url != null && !url.isBlank() && !isUrlAlreadyPendingOrRunning(url)) {
                queue.add(new SniffTask(url, title, headers, autoCapture));
            }
        }
        if (!taskRunning) {
            processNextTask();
        } else {
            updateProgressNotification();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        finishAllAndStop();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(timeoutRunnable);
        mainHandler.removeCallbacks(settleRunnable);
        destroyWebView();
        probeExecutor.shutdownNow();
        super.onDestroy();
    }

    private void processNextTask() {
        currentTask = queue.poll();
        if (currentTask == null) {
            taskRunning = false;
            postBatchSummaryNotification();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        taskRunning = true;
        activeHits.clear();
        activePageUrl = currentTask.url;
        activePageTitle = currentTask.titleHint != null ? currentTask.titleHint : "";
        updateProgressNotification();

        final SniffTask task = currentTask;
        probeExecutor.execute(() -> {
            VideoSource direct = fastProbeDirectStream(task);
            mainHandler.post(() -> {
                if (currentTask != task) {
                    return;
                }
                if (direct != null) {
                    recordHit(direct);
                    finishCurrentTask(false);
                } else {
                    startHeadlessWebViewSniff(task);
                }
            });
        });
    }

    private VideoSource fastProbeDirectStream(SniffTask task) {
        HttpURLConnection conn = null;
        try {
            URL target = new URL(task.url);
            conn = (HttpURLConnection) target.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(4_000);
            conn.setReadTimeout(4_000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Range", "bytes=0-1");
            for (Map.Entry<String, String> entry : task.headers.entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 400) {
                String finalUrl = conn.getURL().toString();
                String contentType = conn.getContentType();
                String mime = resolveDirectMime(finalUrl, contentType);
                if (mime != null) {
                    Map<String, String> mergedHeaders = new LinkedHashMap<>(task.headers);
                    if (!mergedHeaders.containsKey("Referer")) {
                        mergedHeaders.put("Referer", task.url);
                    }
                    String title = (task.titleHint != null && !task.titleHint.isBlank())
                            ? task.titleHint
                            : Uri.parse(finalUrl).getLastPathSegment();
                    return VideoSource.web(finalUrl, title, mime, mergedHeaders, task.url, null);
                }
            }
        } catch (Exception ignored) {
            // Fall back to headless WebView sniffing.
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return null;
    }

    private String resolveDirectMime(String finalUrl, String contentType) {
        String byUrl = VideoSniffer.detectMimeFromUrl(Uri.parse(finalUrl));
        if (byUrl != null) {
            return byUrl;
        }
        if (contentType == null) {
            return null;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi > 0) {
            lower = lower.substring(0, semi).trim();
        }
        if (lower.contains("mpegurl")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lower.contains("dash+xml")) {
            return MimeTypes.APPLICATION_MPD;
        }
        if (lower.equals("video/mp4") || lower.equals("video/x-m4v")) {
            return MimeTypes.VIDEO_MP4;
        }
        if (lower.equals("video/webm")) {
            return MimeTypes.VIDEO_WEBM;
        }
        if (lower.startsWith("video/")) {
            return lower;
        }
        return null;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startHeadlessWebViewSniff(SniffTask task) {
        ensureHiddenWebView();
        mainHandler.removeCallbacks(timeoutRunnable);
        mainHandler.removeCallbacks(settleRunnable);
        mainHandler.postDelayed(timeoutRunnable, PAGE_TIMEOUT_MS);

        if (task.headers.isEmpty()) {
            hiddenWebView.loadUrl(task.url);
        } else {
            hiddenWebView.loadUrl(task.url, task.headers);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureHiddenWebView() {
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            return;
        }
        hiddenWebView = new WebView(getApplicationContext());
        WebSettings settings = hiddenWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setLoadsImagesAutomatically(false);
        settings.setBlockNetworkImage(true);
        webUserAgent = settings.getUserAgentString();

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(hiddenWebView, true);

        hiddenWebView.addJavascriptInterface(new HiddenSnifferBridge(), VideoSniffer.JS_BRIDGE_NAME);
        hiddenWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    activePageUrl = url;
                }
                String title = view.getTitle();
                if (title != null && !title.isBlank() && activePageTitle.isBlank()) {
                    activePageTitle = title;
                }
                if (hiddenWebView != null && taskRunning) {
                    hiddenWebView.evaluateJavascript(AUTO_PROBE_JS, null);
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                VideoSource candidate = VideoSniffer.inspectRequest(
                        request, activePageUrl, activePageTitle, webUserAgent);
                if (candidate != null) {
                    mainHandler.post(() -> recordHit(candidate));
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
    }

    private void recordHit(VideoSource candidate) {
        if (!taskRunning || candidate == null) {
            return;
        }
        for (VideoSource existing : activeHits) {
            if (existing.uri.equals(candidate.uri)) {
                return;
            }
        }
        String badge = candidate.formatBadge();
        if ("HLS".equals(badge) || "DASH".equals(badge)) {
            activeHits.add(0, candidate);
        } else {
            activeHits.add(candidate);
        }
        mainHandler.removeCallbacks(settleRunnable);
        mainHandler.postDelayed(settleRunnable, SETTLE_AFTER_HIT_MS);
    }

    private void finishCurrentTask(boolean timedOut) {
        mainHandler.removeCallbacks(timeoutRunnable);
        mainHandler.removeCallbacks(settleRunnable);
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            hiddenWebView.loadUrl("about:blank");
        }
        if (!activeHits.isEmpty()) {
            VideoSource best = activeHits.get(0);
            if (currentTask != null && currentTask.titleHint != null && !currentTask.titleHint.isBlank()
                    && (best.title == null || best.title.equals("网页视频") || best.title.equals(best.hostSummary()))) {
                best = new VideoSource(best.id, best.sourceType, best.uri, currentTask.titleHint,
                        best.mimeType, best.headers, best.pageUrl, best.posterUrl, best.detectedAt);
            }
            boolean added = playlistStore.add(best, true);
            if (added) {
                batchAddedCount++;
                lastAddedTitle = best.title;
                if (currentTask != null && currentTask.autoCapture) {
                    AutoCapturePrefs.recordAutoCaptured(this);
                }
            }
        } else if (timedOut && (currentTask == null || !currentTask.autoCapture)) {
            batchFailedCount++;
        }
        currentTask = null;
        processNextTask();
    }

    private boolean isUrlAlreadyPendingOrRunning(String url) {
        if (currentTask != null && url.equals(currentTask.url)) {
            return true;
        }
        for (SniffTask queued : queue) {
            if (url.equals(queued.url)) {
                return true;
            }
        }
        return false;
    }

    private void finishAllAndStop() {
        queue.clear();
        taskRunning = false;
        postBatchSummaryNotification();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void destroyWebView() {
        if (hiddenWebView != null) {
            hiddenWebView.stopLoading();
            hiddenWebView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
            hiddenWebView.destroy();
            hiddenWebView = null;
        }
    }

    private void ensureNotificationChannel() {
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.sniff_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    private void updateProgressNotification() {
        if (notificationManager == null) {
            return;
        }
        int remaining = queue.size() + (taskRunning ? 1 : 0);
        notificationManager.notify(
                FOREGROUND_NOTIFICATION_ID,
                buildProgressNotification(getString(R.string.sniff_notif_running, remaining)));
    }

    private Notification buildProgressNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openPlayerIntent())
                .build();
    }

    private void postBatchSummaryNotification() {
        if (notificationManager == null || (batchAddedCount == 0 && batchFailedCount == 0)) {
            return;
        }
        String text;
        if (batchAddedCount > 0 && batchFailedCount == 0) {
            if (batchAddedCount == 1 && lastAddedTitle != null && !lastAddedTitle.isBlank()) {
                text = getString(R.string.sniff_notif_added_one, lastAddedTitle, playlistStore.size());
            } else {
                text = getString(R.string.sniff_notif_added_many, batchAddedCount, playlistStore.size());
            }
        } else if (batchAddedCount > 0) {
            text = getString(R.string.sniff_notif_partial, batchAddedCount, batchFailedCount, playlistStore.size());
        } else {
            text = getString(R.string.sniff_notif_failed);
        }
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openPlayerIntent())
                .build();
        notificationManager.notify(RESULT_NOTIFICATION_ID, notif);
        batchAddedCount = 0;
        batchFailedCount = 0;
        lastAddedTitle = null;
    }

    private PendingIntent openPlayerIntent() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private final class HiddenSnifferBridge {
        @JavascriptInterface
        public void onVideoFound(String mediaUrl, String domTitle, String posterUrl, String mimeType) {
            String effectiveTitle = (domTitle != null && !domTitle.isBlank()) ? domTitle : activePageTitle;
            VideoSource candidate = VideoSniffer.inspectDomVideo(
                    mediaUrl, effectiveTitle, posterUrl, mimeType, activePageUrl, webUserAgent);
            if (candidate != null) {
                mainHandler.post(() -> recordHit(candidate));
            }
        }
    }
}
