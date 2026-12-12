package com.local.multivideo.discovery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

import com.local.multivideo.MainActivity;
import com.local.multivideo.R;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dedicated Android 16 {@code shortService} foreground service driving background video discovery.
 *
 * <p>Supports two trigger modes:
 * <ol>
 *   <li>Manual trigger: {@link #startManualRun(Context)} / {@link #startManualRun(Context, String)}.</li>
 *   <li>Foreground low-watermark auto-refill: {@link #triggerAutoRefillIfNeeded(Context)} — runs
 *       silently when auto-refill is enabled, at least one seed is active, and unwatched items drop
 *       below the user-configurable {@code lowWatermark} (default 10).</li>
 * </ol>
 */
public final class BackgroundDiscoveryService extends Service {
    public interface StatusListener {
        void onDiscoveryStatusChanged(DiscoveryEngine.RunSnapshot snapshot);
    }

    private static final String ACTION_START = "com.local.multivideo.discovery.START";
    private static final String ACTION_STOP = "com.local.multivideo.discovery.STOP";
    private static final String EXTRA_SEED_ID = "seed_id";
    private static final String EXTRA_AUTO_REFILL = "auto_refill";

    private static final String CHANNEL_ID = "video_discovery_status";
    private static final int FOREGROUND_NOTIFICATION_ID = 2001;
    private static final int SUMMARY_NOTIFICATION_ID = 2002;
    private static final long AUTO_REFILL_ANTI_THRASH_MS = 5L * 60L * 1000L;

    // Lifecycle changes are serialized on the main thread. An older service may still be
    // completing network I/O when a new one is started, so serialize work across instances.
    private static volatile DiscoveryEngine active;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Set<StatusListener> STATUS_LISTENERS = new CopyOnWriteArraySet<>();
    private static volatile long lastAutoRefillAttemptAt;
    private static volatile DiscoveryEngine.RunSnapshot lastSnapshot = new DiscoveryEngine.RunSnapshot(
            false, false, "", 0, 0, 0, 0, 0, 0, "");

    private NotificationManager notificationManager;
    private DiscoveryEngine engine;
    private DiscoveryStore discoveryStore;

    public static void addStatusListener(StatusListener listener) {
        if (listener != null) {
            STATUS_LISTENERS.add(listener);
        }
    }

    public static void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            STATUS_LISTENERS.remove(listener);
        }
    }

    public static boolean isRunning() {
        return active != null;
    }

    public static DiscoveryEngine.RunSnapshot getLastSnapshot() {
        return lastSnapshot;
    }

    /**
     * Trigger mode 1: manually start a discovery round across all enabled seeds.
     */
    public static boolean startManualRun(Context context) {
        return startManualRun(context, null);
    }

    /**
     * Trigger mode 1: manually start a discovery round for a specific seed (or all enabled if null).
     */
    public static boolean startManualRun(Context context, String seedId) {
        if (context == null) {
            return false;
        }
        if (isRunning()) return false;
        if (!DiscoveryLimits.resourcesAvailable(context)) {
            android.widget.Toast.makeText(context, R.string.limit_blocked, android.widget.Toast.LENGTH_LONG).show();
            return false;
        }
        DiscoveryConfigStore config = DiscoveryConfigStore.get(context);
        if (seedId == null || seedId.isBlank()) {
            if (config.getEnabled().isEmpty()) {
                return false;
            }
        } else if (config.findById(seedId) == null) {
            return false;
        }
        Intent intent = new Intent(context, BackgroundDiscoveryService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_AUTO_REFILL, false);
        if (seedId != null && !seedId.isBlank()) {
            intent.putExtra(EXTRA_SEED_ID, seedId);
        }
        try {
            context.startForegroundService(intent);
            return true;
        } catch (IllegalStateException | SecurityException ignored) {
            return false;
        }
    }

    /**
     * Trigger mode 2: called when app returns to foreground. Starts a budgeted refill round only if
     * auto-refill is enabled, at least one seed is enabled, and unwatched count is below lowWatermark.
     */
    public static boolean triggerAutoRefillIfNeeded(Context context) {
        if (context == null || isRunning() || !DiscoveryLimits.allowed(context)) {
            return false;
        }
        DiscoveryConfigStore configStore = DiscoveryConfigStore.get(context);
        DiscoveryConfigStore.DiscoverySettings settings = configStore.getSettings();
        if (!settings.autoRefillEnabled || configStore.getEnabled().isEmpty()) {
            return false;
        }
        int unwatched = DiscoveryStore.get(context).getUnwatchedCount();
        if (unwatched >= settings.lowWatermark) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - lastAutoRefillAttemptAt < AUTO_REFILL_ANTI_THRASH_MS) {
            return false;
        }
        lastAutoRefillAttemptAt = now;

        Intent intent = new Intent(context, BackgroundDiscoveryService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_AUTO_REFILL, true);
        try {
            context.startForegroundService(intent);
            return true;
        } catch (IllegalStateException | SecurityException ignored) {
            return false;
        }
    }

    public static void stopRunning(Context context) {
        if (context == null || !isRunning()) {
            return;
        }
        Intent intent = new Intent(context, BackgroundDiscoveryService.class);
        DiscoveryLimits.prefs(context).edit().putBoolean("paused", true).apply();
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (IllegalStateException | SecurityException ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = getSystemService(NotificationManager.class);
        discoveryStore = DiscoveryStore.get(this);
        ensureNotificationChannel();
        startForeground(
                FOREGROUND_NOTIFICATION_ID,
                buildProgressNotification(getString(R.string.discovery_notif_starting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            cancelAndStop();
            return START_NOT_STICKY;
        }
        if (isRunning()) return START_NOT_STICKY;
        final DiscoveryEngine round = new DiscoveryEngine(this);
        engine = active = round;
        final String seedId = intent == null ? null : intent.getStringExtra(EXTRA_SEED_ID);
        final boolean autoRefill = intent != null && intent.getBooleanExtra(EXTRA_AUTO_REFILL, false);

        var state = DiscoveryLimits.prefs(this);
        if (autoRefill && state.getBoolean("paused", false)) {
            cancelAndStop();
            return START_NOT_STICKY;
        }
        state.edit().putBoolean("paused", false).putString("resume_seed", seedId == null ? "" : seedId).apply();
        WORKER.execute(() -> {
            if (active != round) return;
            DiscoveryEngine.RunOutcome outcome = new DiscoveryEngine.RunOutcome(0, 0, 0, true, null);
            try {
                outcome = round.runRound(seedId, autoRefill, snapshot -> getMainExecutor().execute(() -> {
                    if (active != round) return;
                    publishStatus(snapshot);
                    if (snapshot.running) updateProgressNotification(snapshot);
                }));
            } finally {
                DiscoveryTasks.log(this, "发现", (outcome.cancelled ? "暂停或中断" : "完成")
                        + " · 访问 " + outcome.pagesVisited + " 页，新增 " + outcome.videosFound + " 个视频",
                        null,seedId,null,false);
                DiscoveryEngine.RunOutcome result = outcome;
                getMainExecutor().execute(() -> {
                    if (active != round) return;
                    if (!result.cancelled && result.videosFound > 0) postSummaryNotification(result);
                    releaseRound();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
            }
        });
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        cancelAndStop();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        releaseRound();
        super.onDestroy();
    }

    private void releaseRound() {
        if (engine == null) return;
        if (active == engine) active = null;
        engine.destroy();
        engine = null;
    }

    private void cancelAndStop() {
        releaseRound();
        publishStatus(new DiscoveryEngine.RunSnapshot(
                false, lastSnapshot.autoRefillMode, lastSnapshot.currentSeedName,
                lastSnapshot.pagesVisited, lastSnapshot.maxPages,
                lastSnapshot.sniffsAttempted, lastSnapshot.maxSniffs,
                lastSnapshot.videosFound, lastSnapshot.targetVideos, "已停止"));
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void ensureNotificationChannel() {
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.discovery_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    private void updateProgressNotification(DiscoveryEngine.RunSnapshot snapshot) {
        if (notificationManager == null) {
            return;
        }
        String text = getString(
                R.string.discovery_notif_progress,
                snapshot.videosFound,
                snapshot.targetVideos,
                snapshot.pagesVisited);
        notificationManager.notify(FOREGROUND_NOTIFICATION_ID, buildProgressNotification(text));
    }

    private Notification buildProgressNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.discovery_notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openAppIntent())
                .build();
    }

    private void postSummaryNotification(DiscoveryEngine.RunOutcome outcome) {
        if (notificationManager == null || outcome.videosFound <= 0) {
            return;
        }
        int totalUnwatched = discoveryStore.getUnwatchedCount();
        String text = outcome.videosFound == 1 && outcome.lastAddedTitle != null && !outcome.lastAddedTitle.isBlank()
                ? getString(R.string.discovery_notif_done_one, outcome.lastAddedTitle, totalUnwatched)
                : getString(R.string.discovery_notif_done_many, outcome.videosFound, totalUnwatched);
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_duoniao)
                .setContentTitle(getString(R.string.discovery_notif_title))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build();
        notificationManager.notify(SUMMARY_NOTIFICATION_ID, notif);
    }

    private PendingIntent openAppIntent() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void publishStatus(DiscoveryEngine.RunSnapshot snapshot) {
        lastSnapshot = snapshot;
        for (StatusListener listener : STATUS_LISTENERS) {
            listener.onDiscoveryStatusChanged(snapshot);
        }
    }
}
