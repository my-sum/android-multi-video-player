package com.local.multivideo.sniffer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import com.local.multivideo.discovery.DiscoveryTasks;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.IBinder;

import com.local.multivideo.MainActivity;
import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

public final class BackgroundSniffService extends Service {
    private static final String EXTRA_URL = "url";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_HEADERS = "headers";
    private static final String EXTRA_AUTO_CAPTURE = "auto_capture";
    private static final String CHANNEL_ID = "video_sniff_status";
    private static final int FOREGROUND_NOTIFICATION_ID = 1001;
    private static final int RESULT_NOTIFICATION_ID = 1002;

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

    private final Queue<SniffTask> queue = new ArrayDeque<>();

    private PlaylistStore playlistStore;
    private NotificationManager notificationManager;
    private PageVideoSniffer sniffer;

    private SniffTask currentTask;
    private boolean taskRunning;
    private int batchAddedCount;
    private int batchFailedCount;
    private int batchDuplicates;
    private String lastAddedTitle;

    public static void enqueue(Context context, String url, String title, Map<String, String> headers) {
        enqueue(context, url, title, headers, false);
    }

    public static void enqueue(Context context, String url, String title,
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
            DiscoveryTasks.log(context,"分享","后台启动失败",url,null,null,true);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        playlistStore = PlaylistStore.get(this);
        notificationManager = getSystemService(NotificationManager.class);
        sniffer = new PageVideoSniffer(this);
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
        if (sniffer != null) {
            sniffer.destroy();
            sniffer = null;
        }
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
        updateProgressNotification();

        final SniffTask task = currentTask;
        DiscoveryTasks.log(this,"分享","正在识别网页",task.url,null,null,false);
        sniffer.sniff(task.url, task.titleHint, task.headers, new PageVideoSniffer.Listener() {
            @Override
            public void onHitsUpdated(List<VideoSource> hits) {
                // Wait for settle/completion in silent batch mode.
            }

            @Override
            public void onCompleted(List<VideoSource> hits, boolean timedOut) {
                if (currentTask != task) {
                    return;
                }
                if (!hits.isEmpty()) {
                    VideoSource best = hits.get(0);
                    String keptTitle = (task.titleHint != null && !task.titleHint.isBlank()
                            && (best.title == null || best.title.equals("网页视频")
                            || best.title.equals(best.hostSummary())))
                            ? task.titleHint : best.title;
                    String keptPageUrl = (best.pageUrl != null && !best.pageUrl.isBlank()
                            && !best.pageUrl.equalsIgnoreCase(best.uri.toString()))
                            ? best.pageUrl : task.url;
                    if (!keptTitle.equals(best.title)
                            || (keptPageUrl != null && !keptPageUrl.equals(best.pageUrl))) {
                        best = new VideoSource(best.id, best.sourceType, best.uri, keptTitle,
                                best.mimeType, best.headers, keptPageUrl, best.posterUrl, best.detectedAt);
                    }
                    boolean added = playlistStore.add(best, true);
                    DiscoveryTasks.log(BackgroundSniffService.this,"分享",added ? "已加入待播" : "已在待播",
                            task.url,null,null,false);
                    if (added) {
                        batchAddedCount++;
                        lastAddedTitle = best.title;
                    } else if (!task.autoCapture) {
                        batchDuplicates++;
                    }
                } else if (!task.autoCapture) {
                    DiscoveryTasks.log(BackgroundSniffService.this,"分享",timedOut ? "识别超时" : "未找到视频",
                            task.url,null,null,true);
                    batchFailedCount++;
                }
                currentTask = null;
                processNextTask();
            }
        });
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
        if (currentTask != null && !currentTask.autoCapture) {
            batchFailedCount++;
        }
        for (SniffTask task : queue) {
            if (!task.autoCapture) {
                batchFailedCount++;
            }
        }
        currentTask = null;
        queue.clear();
        if (sniffer != null) {
            sniffer.cancel();
        }
        taskRunning = false;
        postBatchSummaryNotification();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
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
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openPlayerIntent())
                .build();
    }

    private void postBatchSummaryNotification() {
        if (notificationManager == null || (batchAddedCount == 0 && batchFailedCount == 0 && batchDuplicates == 0)) {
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
        } else if (batchFailedCount == 0) {
            text = getString(R.string.share_already_exists);
        } else {
            text = getString(R.string.sniff_notif_failed);
        }
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openPlayerIntent())
                .build();
        notificationManager.notify(RESULT_NOTIFICATION_ID, notif);
        batchAddedCount = 0;
        batchFailedCount = 0;
        batchDuplicates = 0;
        lastAddedTitle = null;
    }

    private PendingIntent openPlayerIntent() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
