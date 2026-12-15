package com.local.multivideo.player;

import static com.local.multivideo.core.PlayerTheme.*;
import static com.local.multivideo.player.StageSnapHelper.clamp;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;

import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.archive.VideoCategory;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.BackgroundDiscoveryService;
import com.local.multivideo.discovery.DiscoveredVideo;
import com.local.multivideo.discovery.DiscoveryConfigStore;
import com.local.multivideo.discovery.DiscoveryEngine;
import com.local.multivideo.discovery.DiscoveryStore;
import com.local.multivideo.discovery.InterestProfileStore;
import com.local.multivideo.sniffer.BackgroundSniffService;
import com.local.multivideo.sniffer.VideoLinkRefresher;
import com.local.multivideo.sniffer.VideoSniffer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Self-contained freeform multi-video player workspace:
 * - Freeform stage with drag, pinch-zoom, corner resize, edge snapping, and auto-tiling
 * - Shared audio focus coordination across concurrent ExoPlayer panes
 * - Floating toolbar, draggable reveal pill, add/display popups, and manual playlist sidebar
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlayerWorkspaceView extends FrameLayout implements VideoPane.StageCallbacks {
    public interface Callbacks {
        void onOpenBrowserRequested();
        void onOpenUrlInBrowser(String url);
        void onOpenLocalPickerRequested();
        void onOpenDiscoverySettingsRequested();
        void onPlayerChromeChanged();
        boolean isShowBottomBar();
        void onSetBottomBarVisible(boolean visible);
    }

    private int capacity;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String DISPLAY_PREFS = "display";
    private static final String SHOW_TOOLBAR = "show_toolbar";
    private static final String SHOW_CONTROLS = "show_controls";
    private static final String SHOW_TITLES = "show_titles";
    private static final String SNAP_TO_EDGES = "snap_to_edges";
    private static final String ALWAYS_SHOW_RESIZE = "always_show_resize";

    private final Context context;
    private final Callbacks callbacks;
    private final List<VideoPane> panes = new ArrayList<>();
    private final int[] stageScreenLocation = new int[2];
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable deferredReleaseTask = this::releasePanesForBackground;
    private final Runnable updateProgress = new Runnable() {
        @Override
        public void run() {
            for (VideoPane pane : panes) {
                pane.updateProgress();
            }
            playbackTools.tick();
            if (playbackTools.cueCount() > 0) {
                updateCueBarStatus();
            }
            if (android.os.SystemClock.elapsedRealtime() >= nextCheckpoint) {
                nextCheckpoint = android.os.SystemClock.elapsedRealtime() + 5000;
                panes.forEach(history::record);
            }
            handler.postDelayed(this, 250);
        }
    };

    private final SharedPreferences displayPreferences;
    private final PlaylistStore playlistStore;
    private final DiscoveryStore discoveryStore;
    private final DiscoveryConfigStore discoveryConfigStore;
    private final InterestProfileStore interestProfileStore;
    private final CategoryArchiveStore categoryArchiveStore;
    private final VideoLinkRefresher linkRefresher;
    private final PlaybackTools playbackTools;
    private final WatchHistory history;
    private final CanvasLibrary library;
    private final CanvasSeedDialogs seedDialogs;
    private long nextCheckpoint;
    private final PlaylistStore.Listener playlistListener = () -> handler.post(this::onPlaylistUpdated);
    private final VideoCacheStore.Listener cacheListener = () -> handler.post(this::onCacheUpdated);
    private final DiscoveryStore.Listener discoveryListener = () -> handler.post(this::onDiscoveryUpdated);
    private final DiscoveryConfigStore.Listener discoveryConfigListener = () -> handler.post(this::refreshSidebar);
    private final BackgroundDiscoveryService.StatusListener discoveryStatusListener =
            snapshot -> handler.post(this::refreshSidebar);
    private final AudioManager audioManager;
    private final AudioFocusRequest audioFocusRequest;

    private final FrameLayout stage;
    private final StageSnapHelper.SnapGuideView snapGuide;
    private final LinearLayout empty;
    private Button emptyPlaylistButton;
    private Button emptyPlayTogether;
    private Button emptyCapacity;
    private TextView emptyDescription;
    private final LinearLayout floatingToolbar;
    private final LinearLayout cueBar;
    private ImageButton cueModeButton;
    private android.graphics.drawable.Drawable normalCueModeBg;
    private TextView cueStatusView;
    private Button cueMarkAllButton;
    private Button cueGearButton;
    private Button cueStepBackButton;
    private boolean cueBarOpen;
    private Button add;
    private ImageButton playlistButton;
    private ImageButton displayButton;
    private final ImageButton revealPill;
    private final PlaylistSidebarView sidebar;

    private VideoPane selectedPane;
    private PopupWindow displayMenu;
    private PopupWindow addMenu;

    private boolean showToolbar;
    private boolean showControls;
    private boolean showTitles;
    private boolean snapToEdges;
    private boolean alwaysShowResize;
    private boolean audioFocusRequested;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean hostStarted;
    private boolean active;
    private boolean landscape;
    private boolean compact;

    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private int safeBottom;
    private final int toolbarHeight;
    private final int revealPillSize;
    private boolean revealPillDragged;
    private int stageWidth;
    private int stageHeight;
    private float dragRawX;
    private float dragRawY;
    private float pinchRawX;
    private float pinchRawY;
    private float pinchRawW;

    @SuppressLint("ClickableViewAccessibility")
    public PlayerWorkspaceView(Context context, Callbacks callbacks, boolean landscape, boolean compact) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.landscape = landscape;
        this.compact = compact;

        displayPreferences = context.getSharedPreferences(DISPLAY_PREFS, Context.MODE_PRIVATE);
        int savedLimit = displayPreferences.getInt(CanvasLimit.KEY, CanvasLimit.DEFAULT);
        capacity = CanvasLimit.valid(savedLimit) ? savedLimit : CanvasLimit.DEFAULT;
        showToolbar = displayPreferences.getBoolean(SHOW_TOOLBAR, true);
        showControls = displayPreferences.getBoolean(SHOW_CONTROLS, true);
        showTitles = displayPreferences.getBoolean(SHOW_TITLES, true);
        snapToEdges = displayPreferences.getBoolean(SNAP_TO_EDGES, true);
        alwaysShowResize = displayPreferences.getBoolean(ALWAYS_SHOW_RESIZE, false);

        audioManager = context.getSystemService(AudioManager.class);
        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(VideoPane.MEDIA_AUDIO.getPlatformAudioAttributes())
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this::onAudioFocusChanged, handler)
                .build();

        playlistStore = PlaylistStore.get(context);
        playlistStore.addListener(playlistListener);
        VideoCacheStore.get(context).addListener(cacheListener);
        discoveryStore = DiscoveryStore.get(context);
        discoveryStore.addListener(discoveryListener);
        discoveryConfigStore = DiscoveryConfigStore.get(context);
        discoveryConfigStore.addListener(discoveryConfigListener);
        interestProfileStore = InterestProfileStore.get(context);
        categoryArchiveStore = CategoryArchiveStore.get(context);
        linkRefresher = VideoLinkRefresher.getShared(context);
        playbackTools = new PlaybackTools(context, panes);
        playbackTools.setStateListener(this::updateCueBar);
        history = new WatchHistory(context);
        library = new CanvasLibrary(context, panes, this::openSavedCanvas);
        BackgroundDiscoveryService.addStatusListener(discoveryStatusListener);

        int gap = dp(context, compact ? 8 : 12);
        int actionHeight = dp(context, compact ? 40 : 46);
        toolbarHeight = dp(context, compact ? 40 : 44);
        revealPillSize = dp(context, 38);

        setBackgroundColor(BACKGROUND);

        stage = new FrameLayout(context);
        seedDialogs = new CanvasSeedDialogs(stage, panes, playbackTools);
        stage.setBackgroundColor(VIDEO);
        stage.setClipChildren(true);
        stage.setOnClickListener(view -> onStageClick());
        stage.addOnLayoutChangeListener((view, left, top, right, bottom,
                                         oldLeft, oldTop, oldRight, oldBottom) -> {
            int newW = right - left;
            int newH = bottom - top;
            if (newW <= 0 || newH <= 0) {
                return;
            }
            boolean sizeChanged = newW != stageWidth || newH != stageHeight;
            if (sizeChanged || hasUnplacedPanes()) {
                if (sizeChanged && stageWidth > 0 && stageHeight > 0) {
                    for (VideoPane pane : panes) {
                        pane.captureRatios(stageWidth, stageHeight);
                    }
                }
                stageWidth = newW;
                stageHeight = newH;
                updateSidebarWidth();
                if (!revealPillDragged) {
                    positionRevealPillDefault();
                } else {
                    clampRevealPill();
                }
                stage.post(this::syncStageLayout);
            }
        });
        addView(stage, new FrameLayout.LayoutParams(MATCH, MATCH));

        snapGuide = new StageSnapHelper.SnapGuideView(context);
        addView(snapGuide, new FrameLayout.LayoutParams(MATCH, MATCH));

        empty = createEmptyState(actionHeight, gap);
        android.widget.ScrollView emptyScroll = new android.widget.ScrollView(context);
        emptyScroll.setFillViewport(true);
        emptyScroll.addView(empty);
        addView(emptyScroll, new FrameLayout.LayoutParams(MATCH, MATCH));

        floatingToolbar = buildFloatingToolbar();
        FrameLayout.LayoutParams toolbarLayout = new FrameLayout.LayoutParams(
                WRAP, toolbarHeight, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        addView(floatingToolbar, toolbarLayout);

        cueBar = buildCueBar();
        FrameLayout.LayoutParams cueBarLayout = new FrameLayout.LayoutParams(
                WRAP, dp(context, compact ? 36 : 38), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        addView(cueBar, cueBarLayout);

        revealPill = buildRevealPill();
        addView(revealPill, new FrameLayout.LayoutParams(revealPillSize, revealPillSize));

        sidebar = buildSidebar();
        int initialSidebarWidth = computeSidebarWidth(getResources().getDisplayMetrics().widthPixels);
        addView(sidebar, new FrameLayout.LayoutParams(initialSidebarWidth, MATCH, Gravity.END));

        updateStageChrome();
        refreshSidebar();
    }

    // ---- Public API for MainActivity ----

    private void openSavedCanvas(Bundle state) {
        List<Bundle> saved = state.getParcelableArrayList("panes", Bundle.class);
        if (saved != null && saved.size() > capacity) {
            new AlertDialog.Builder(context)
                    .setMessage(context.getString(R.string.limit_restore, saved.size(), capacity))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.confirm, (dialog, which) -> {
                        saveCapacity(saved.size());
                        replaceCanvas(state);
                    }).show();
            return;
        }
        replaceCanvas(state);
    }

    private void cancelPaneRefreshes() {
        for (VideoPane pane : panes) {
            linkRefresher.cancelForTag(pane);
        }
    }

    private void replaceCanvas(Bundle state) {
        clearCanvas();
        restoreState(state, false);
        if (active && hostStarted) panes.forEach(VideoPane::start);
        stage.post(this::syncStageLayout);
        library.checkpoint(stageWidth, stageHeight);
    }

    private void clearCanvas() {
        closeSidebar();
        cancelPaneRefreshes();
        for (VideoPane pane : panes) {
            history.record(pane);
            pane.stop();
        }
        panes.clear();
        playbackTools.onPanesChanged();
        stage.removeAllViews();
    }

    private void showSeedImport() {
        seedDialogs.showImport(capacity, this::importSeed);
    }

    private void importSeed(CanvasSeed seed, boolean append) {
        int needed = seed.windows().size() + (append ? panes.size() : 0);
        if (!CanvasLimit.valid(needed)) {
            toast(R.string.canvas_seed_full, CanvasLimit.MAX);
            return;
        }
        List<VideoSource> sources = new ArrayList<>();
        List<VideoSource> directSources = new ArrayList<>();
        for (CanvasSeed.Window window : seed.windows()) {
            CanvasSeed.Media media = window.source();
            String mediaUri = media.isPageOnly() ? media.pageUrl() : media.uri();
            VideoSource source = VideoSource.web(mediaUri, media.title(), media.mimeType(),
                    media.headers(), media.pageUrl(), null);
            sources.add(source);
            if (!media.isPageOnly()) {
                directSources.add(source);
            }
        }
        if (needed > capacity) saveCapacity(needed);
        if (!append) clearCanvas();
        else closeSidebar();

        // Keep window numbering independent of the visual stacking order.
        List<VideoPane> imported = new ArrayList<>();
        Map<Integer, VideoPane> layers = new TreeMap<>();
        for (int i = 0; i < sources.size(); i++) {
            CanvasSeed.Window window = seed.windows().get(i);
            VideoPane pane = createPane(sources.get(i));
            pane.restoreSeed(window);
            imported.add(pane);
            layers.put(window.layer(), pane);
        }
        panes.addAll(imported);
        layers.values().forEach(pane -> stage.addView(pane.view));
        playbackTools.restoreSeed(seed, imported);
        syncPaneCounts();
        updateStageChrome();
        if (stageWidth > 0 && stageHeight > 0) imported.forEach(this::applySavedBounds);
        if (active && hostStarted) imported.forEach(VideoPane::start);
        library.checkpoint(stageWidth, stageHeight);
        if (!directSources.isEmpty()) playlistStore.addAll(directSources, false);
        refreshSidebar();
    }

    public void restoreLastSession() {
        if (!panes.isEmpty()) {
            return;
        }
        Bundle saved = library.loadLastSession();
        if (saved != null) {
            restoreState(saved, false);
        }
    }

    public void restoreState(Bundle state) {
        restoreState(state, true);
    }

    public void restoreState(Bundle state, boolean restorePlayback) {
        if (state == null) {
            return;
        }
        List<Bundle> saved = state.getParcelableArrayList("panes", Bundle.class);
        if (saved == null) {
            return;
        }
        int legacyAudio = state.getInt("audio", -1);
        for (int index = 0; index < saved.size() && panes.size() < capacity; index++) {
            Bundle item = saved.get(index);
            VideoSource source = VideoSource.fromBundle(item, context.getString(R.string.unknown_video));
            if (source != null) {
                VideoPane pane = createPane(source);
                Bundle paneState = restorePlayback ? item : new Bundle(item);
                if (!restorePlayback) {
                    paneState.putBoolean("play", false);
                }
                pane.restore(paneState, index == legacyAudio);
                panes.add(pane);
                stage.addView(pane.view);
            }
        }
        syncPaneCounts();
        updateStageChrome();
        refreshSidebar();
    }

    public void saveState(Bundle outState) {
        ArrayList<Bundle> saved = new ArrayList<>(panes.size());
        for (VideoPane pane : panes) {
            saved.add(pane.save(stageWidth, stageHeight));
        }
        outState.putParcelableArrayList("panes", saved);
    }

    public void onConfigurationUpdated(boolean landscape, boolean compact) {
        this.landscape = landscape;
        this.compact = compact;
        stage.post(this::arrangeIfAutomatic);
    }

    public void updateSafeInsets(int left, int top, int right, int bottom) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        safeBottom = bottom;

        int padH = dp(context, 18);
        int padV = dp(context, 16);
        empty.setPadding(safeLeft + padH, safeTop + padV, safeRight + padH, safeBottom + padV);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatingToolbar.getLayoutParams();
        int topMargin = safeTop + dp(context, 8);
        if (lp.topMargin != topMargin) {
            lp.topMargin = topMargin;
            floatingToolbar.setLayoutParams(lp);
        }
        updateCueBarPosition();
        if (!revealPillDragged && stageWidth > 0 && stageHeight > 0) {
            positionRevealPillDefault();
        }
        sidebar.updateSafeInsets(safeTop, safeRight, safeBottom);
    }

    public void onHostStart(boolean isActiveWorkspace) {
        hostStarted = true;
        active = isActiveWorkspace;
        if (active) {
            handler.removeCallbacks(deferredReleaseTask);
            syncPaneCounts();
            for (VideoPane pane : panes) {
                pane.resumeFromWorkspaceEnter();
            }
            handler.removeCallbacks(updateProgress);
            handler.post(updateProgress);
        }
    }

    public void onHostResume(boolean isActiveWorkspace) {
        active = isActiveWorkspace;
        if (active) {
            consumePendingBrowserVideos();
            updateAudioFocus();
        }
        updateStageChrome();
        refreshSidebar();
    }

    public void onHostStop() {
        library.checkpoint(stageWidth, stageHeight);
        panes.forEach(history::record);
        history.flush();
        hostStarted = false;
        handler.removeCallbacks(updateProgress);
        handler.removeCallbacks(deferredReleaseTask);
        if (displayMenu != null) {
            displayMenu.dismiss();
        }
        if (addMenu != null) {
            addMenu.dismiss();
        }
        for (VideoPane pane : panes) {
            pane.stop();
        }
        cancelPaneRefreshes();
        abandonAudioFocus();
    }

    private void onCacheUpdated() {
        if (sidebar != null && sidebar.isOpen()) {
            refreshSidebar();
        }
    }

    public void onHostDestroy() {
        handler.removeCallbacks(deferredReleaseTask);
        history.flush();
        cancelPaneRefreshes();
        playlistStore.removeListener(playlistListener);
        VideoCacheStore.get(context).removeListener(cacheListener);
        discoveryStore.removeListener(discoveryListener);
        discoveryConfigStore.removeListener(discoveryConfigListener);
        BackgroundDiscoveryService.removeStatusListener(discoveryStatusListener);
    }

    public void onWorkspaceEntered() {
        handler.removeCallbacks(deferredReleaseTask);
        active = true;
        if (hostStarted) {
            syncPaneCounts();
            for (VideoPane pane : panes) {
                pane.resumeFromWorkspaceEnter();
            }
            handler.removeCallbacks(updateProgress);
            handler.post(updateProgress);
        }
        consumePendingBrowserVideos();
        updateAudioFocus();
        updateStageChrome();
        refreshSidebar();
    }

    /** For direct player shortcuts only. Explicit single-video requests keep their own selection. */
    public void openPlaylistCanvas(boolean playTogether) {
        closeSidebar();
        if ((panes.isEmpty() || playTogether) && panes.size() < capacity) {
            // A saved queue can outlive its one-shot pending stage requests.
            if (attachSourcesToStage(playlistStore.getAll()) > 0) refreshSidebar();
        }
        if (playTogether && !panes.isEmpty()) setAllPlaying(true);
    }

    public void onWorkspaceExited() {
        library.checkpoint(stageWidth, stageHeight);
        panes.forEach(history::record);
        history.flush();
        active = false;
        closeSidebar();
        handler.removeCallbacks(updateProgress);
        handler.removeCallbacks(deferredReleaseTask);
        boolean releaseNow = PlaybackProfile.shouldReleaseImmediatelyOnExit(panes.size());
        for (VideoPane pane : panes) {
            pane.suspendForWorkspaceExit(releaseNow);
        }
        if (!releaseNow && !panes.isEmpty()) {
            handler.postDelayed(deferredReleaseTask, PlaybackProfile.DEFERRED_EXIT_RELEASE_DELAY_MS);
        }
        abandonAudioFocus();
    }

    private void releasePanesForBackground() {
        if (active || panes.isEmpty()) {
            return;
        }
        for (VideoPane pane : panes) {
            pane.releasePlayerForBackground();
        }
    }

    private void syncPaneCounts() {
        int count = Math.max(1, panes.size());
        for (VideoPane pane : panes) {
            pane.setActivePaneCount(count);
        }
    }

    public boolean handleBackPressed() {
        if (sidebar != null && sidebar.isOpen()) {
            closeSidebar();
            return true;
        }
        return false;
    }

    public boolean hasVideos() {
        return !panes.isEmpty();
    }

    public boolean isShowToolbar() {
        return showToolbar;
    }

    public boolean isShowControls() {
        return showControls;
    }

    public boolean isShowTitles() {
        return showTitles;
    }

    public boolean isSnapToEdges() {
        return snapToEdges;
    }

    public boolean isAlwaysShowResize() {
        return alwaysShowResize;
    }

    public boolean keepsScreenAwake() {
        return panes.stream().anyMatch(VideoPane::keepsScreenAwake);
    }

    public int getCapacity() {
        return capacity;
    }

    public void showCapacityDialog(Runnable onSaved) {
        CanvasLimit.show(context, capacity, active && playlistStore.size() > 0, (limit, play) -> {
            Runnable apply = () -> {
                closeSidebar();
                while (panes.size() > limit) remove(panes.get(panes.size() - 1));
                saveCapacity(limit);
                if (play && active) openPlaylistCanvas(true);
                onSaved.run();
            };
            if (limit < panes.size()) {
                new AlertDialog.Builder(context)
                        .setMessage(context.getString(R.string.limit_reduce, limit, panes.size() - limit))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.confirm, (d, w) -> apply.run()).show();
            } else {
                apply.run();
            }
        });
    }

    private void saveCapacity(int limit) {
        capacity = limit;
        displayPreferences.edit().putInt(CanvasLimit.KEY, limit).apply();
        updateStageChrome();
        refreshSidebar();
    }

    private void chooseCapacity() {
        showCapacityDialog(() -> {});
    }

    public void applyDisplaySettings(boolean controls, boolean titles, boolean snap, boolean alwaysResize) {
        boolean paneChanged = showControls != controls || showTitles != titles || alwaysShowResize != alwaysResize;
        showControls = controls;
        showTitles = titles;
        snapToEdges = snap;
        alwaysShowResize = alwaysResize;
        displayPreferences.edit()
                .putBoolean(SHOW_CONTROLS, controls)
                .putBoolean(SHOW_TITLES, titles)
                .putBoolean(SNAP_TO_EDGES, snap)
                .putBoolean(ALWAYS_SHOW_RESIZE, alwaysResize)
                .apply();
        if (paneChanged) {
            for (VideoPane pane : panes) {
                pane.setDisplaySettings(controls, titles, alwaysResize);
            }
        }
    }

    public void addLocalVideos(LinkedHashSet<Uri> selection) {
        if (selection == null || selection.isEmpty()) {
            return;
        }
        List<VideoSource> picked = new ArrayList<>(selection.size());
        for (Uri uri : selection) {
            try {
                context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // Temporary permission is still valid for the current session.
            }
            VideoSource existing = playlistStore.findByUri(uri);
            picked.add(existing != null ? existing : VideoSource.local(uri, displayName(uri)));
        }
        List<VideoSource> newlyAddedToPlaylist = playlistStore.addAll(picked, false);
        int addedOnStage = attachSourcesToStage(picked);
        refreshSidebar();

        if (addedOnStage > 0 && addedOnStage < picked.size() && panes.size() == capacity) {
            toast(R.string.some_skipped, capacity);
        } else if (addedOnStage > 0) {
            toast(R.string.added_to_playlist, playlistStore.size());
        } else if (!newlyAddedToPlaylist.isEmpty()) {
            toast(R.string.added_to_playlist_only, playlistStore.size());
        } else {
            toast(R.string.duplicates_skipped);
        }
    }

    // ---- Floating toolbar, reveal pill & popups ----

    private LinearLayout buildFloatingToolbar() {
        LinearLayout bar = row(context);
        bar.setBackground(shape(context, PANEL_TRANSLUCENT, 22, BORDER));
        bar.setElevation(dp(context, 8));
        bar.setPadding(dp(context, 6), dp(context, 4), dp(context, 6), dp(context, 4));

        int btnSize = dp(context, compact ? 32 : 36);
        int pillBtnHeight = dp(context, compact ? 30 : 34);

        add = button(context, R.string.add_videos, true);
        add.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        add.setOnClickListener(this::showAddMenu);
        bar.addView(add, new LinearLayout.LayoutParams(WRAP, pillBtnHeight));

        View sep = divider(context);
        LinearLayout.LayoutParams sepLayout = new LinearLayout.LayoutParams(dp(context, 1), dp(context, 20));
        sepLayout.setMarginStart(dp(context, 6));
        sepLayout.setMarginEnd(dp(context, 4));
        bar.addView(sep, sepLayout);

        ImageButton playAll = iconButton(context, Symbol.PLAY, FOREGROUND);
        playAll.setContentDescription(context.getString(R.string.play_all));
        playAll.setTooltipText(context.getString(R.string.play_all));
        playAll.setOnClickListener(view -> setAllPlaying(true));
        bar.addView(playAll, new LinearLayout.LayoutParams(btnSize, btnSize));

        ImageButton pauseAll = iconButton(context, Symbol.PAUSE, FOREGROUND);
        pauseAll.setContentDescription(context.getString(R.string.pause_all));
        pauseAll.setTooltipText(context.getString(R.string.pause_all));
        pauseAll.setOnClickListener(view -> setAllPlaying(false));
        bar.addView(pauseAll, new LinearLayout.LayoutParams(btnSize, btnSize));

        cueModeButton = iconButton(context, Symbol.CUE, FOREGROUND);
        normalCueModeBg = cueModeButton.getBackground();
        cueModeButton.setContentDescription(context.getString(R.string.cue_align_mode));
        cueModeButton.setTooltipText(context.getString(R.string.cue_align_mode));
        cueModeButton.setOnClickListener(view -> toggleCueBar());
        bar.addView(cueModeButton, new LinearLayout.LayoutParams(btnSize, btnSize));

        playlistButton = iconButton(context, Symbol.PLAYLIST, FOREGROUND);
        playlistButton.setContentDescription(context.getString(R.string.playlist));
        playlistButton.setTooltipText(context.getString(R.string.playlist));
        playlistButton.setOnClickListener(view -> {
            if (sidebar.isOpen()) {
                closeSidebar();
            } else {
                openSidebar(selectedPane);
            }
        });
        bar.addView(playlistButton, new LinearLayout.LayoutParams(btnSize, btnSize));

        displayButton = iconButton(context, Symbol.SETTINGS, FOREGROUND);
        displayButton.setContentDescription(context.getString(R.string.display_settings));
        displayButton.setTooltipText(context.getString(R.string.display_settings));
        displayButton.setOnClickListener(this::showDisplayMenu);
        bar.addView(displayButton, new LinearLayout.LayoutParams(btnSize, btnSize));

        ImageButton hideBar = iconButton(context, Symbol.HIDE_BAR, SECONDARY);
        hideBar.setContentDescription(context.getString(R.string.hide_toolbar));
        hideBar.setTooltipText(context.getString(R.string.hide_toolbar));
        hideBar.setOnClickListener(view -> setToolbarVisible(false));
        bar.addView(hideBar, new LinearLayout.LayoutParams(btnSize, btnSize));

        return bar;
    }

    private LinearLayout buildCueBar() {
        LinearLayout bar = row(context);
        bar.setBackground(shape(context, PANEL_TRANSLUCENT, 20, BORDER));
        bar.setElevation(dp(context, 7));
        bar.setPadding(dp(context, 8), dp(context, 3), dp(context, 4), dp(context, 3));
        bar.setVisibility(View.GONE);

        int ctrlH = dp(context, compact ? 28 : 30);

        cueStatusView = text(context, 12, FOREGROUND);
        cueStatusView.setSingleLine();
        cueStatusView.setPadding(dp(context, 4), 0, dp(context, 6), 0);
        cueStatusView.setTooltipText(context.getString(R.string.cue_jump_to_mark));
        cueStatusView.setOnClickListener(v -> {
            if (playbackTools.cueCount() > 0) {
                playbackTools.jumpToCues();
            }
        });
        bar.addView(cueStatusView, new LinearLayout.LayoutParams(WRAP, WRAP));

        cueMarkAllButton = button(context, R.string.cue_mark_all, false);
        cueMarkAllButton.setTextSize(12);
        cueMarkAllButton.setPadding(dp(context, 8), 0, dp(context, 8), 0);
        cueMarkAllButton.setOnClickListener(v -> playbackTools.toggleAllCues());
        LinearLayout.LayoutParams markAllLp = new LinearLayout.LayoutParams(WRAP, ctrlH);
        markAllLp.setMarginEnd(dp(context, 4));
        bar.addView(cueMarkAllButton, markAllLp);

        cueGearButton = button(context, R.string.cue_step_back, false);
        cueGearButton.setTextSize(12);
        cueGearButton.setPadding(dp(context, 8), 0, dp(context, 8), 0);
        cueGearButton.setOnClickListener(v -> playbackTools.chooseStepGear());
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(WRAP, ctrlH);
        gearLp.setMarginEnd(dp(context, 4));
        bar.addView(cueGearButton, gearLp);

        cueStepBackButton = button(context, R.string.cue_step_back, true);
        cueStepBackButton.setTextSize(12);
        cueStepBackButton.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        cueStepBackButton.setOnClickListener(v -> playbackTools.stepBackAllCues());
        LinearLayout.LayoutParams stepLp = new LinearLayout.LayoutParams(WRAP, ctrlH);
        stepLp.setMarginEnd(dp(context, 2));
        bar.addView(cueStepBackButton, stepLp);

        ImageButton collapseBtn = iconButton(context, Symbol.CHEVRON_DOWN, SECONDARY);
        collapseBtn.setRotation(180f);
        collapseBtn.setContentDescription(context.getString(R.string.cue_collapse_bar));
        collapseBtn.setTooltipText(context.getString(R.string.cue_collapse_bar));
        collapseBtn.setOnClickListener(v -> {
            cueBarOpen = false;
            updateCueBar();
        });
        bar.addView(collapseBtn, new LinearLayout.LayoutParams(ctrlH, ctrlH));

        return bar;
    }

    private void toggleCueBar() {
        cueBarOpen = !cueBarOpen;
        updateCueBar();
    }

    private void updateCueBarPosition() {
        if (cueBar == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) cueBar.getLayoutParams();
        int topMargin = safeTop + dp(context, 8) + (showToolbar ? toolbarHeight + dp(context, 6) : 0);
        if (lp.topMargin != topMargin) {
            lp.topMargin = topMargin;
            cueBar.setLayoutParams(lp);
        }
    }

    private void updateCueBar() {
        if (cueBar == null) return;
        if (panes.isEmpty()) {
            cueBarOpen = false;
        }
        boolean visible = !panes.isEmpty() && showToolbar && cueBarOpen;
        cueBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (cueModeButton != null) {
            boolean hasMarks = playbackTools.cueCount() > 0;
            boolean activeMode = visible || hasMarks;
            cueModeButton.setImageDrawable(new ControlIcon(context, Symbol.CUE, activeMode ? ACCENT : FOREGROUND));
            cueModeButton.setBackground(visible ? shape(context, ACCENT_SOFT, 18, 0) : normalCueModeBg);
        }
        for (VideoPane pane : panes) {
            pane.setCueModeActive(visible);
        }
        if (!visible) return;
        updateCueBarPosition();
        String gear = SyncCueAlignment.formatStepLabel(playbackTools.stepMs());
        cueGearButton.setText(gear + " ▾");
        cueStepBackButton.setText(context.getString(R.string.cue_step_back_btn, gear));
        boolean hasCues = playbackTools.cueCount() > 0;
        boolean allMarked = playbackTools.areAllLinkableMarked();
        cueMarkAllButton.setText(allMarked ? R.string.cue_unmark_all : R.string.cue_mark_all);
        cueMarkAllButton.setTextColor(allMarked ? ACCENT : FOREGROUND);
        cueMarkAllButton.setBackground(shape(context, allMarked ? ACCENT_SOFT : SURFACE_SUBTLE, 20, 0));
        cueStepBackButton.setEnabled(hasCues);
        cueStepBackButton.setAlpha(hasCues ? 1f : 0.45f);
        updateCueBarStatus();
    }

    private void updateCueBarStatus() {
        if (cueStatusView == null) return;
        int count = playbackTools.cueCount();
        Long remaining = playbackTools.remainingToCueMs();
        if (count <= 0 || remaining == null) {
            String emptyText = context.getString(R.string.cue_bar_empty);
            if (!android.text.TextUtils.equals(cueStatusView.getText(), emptyText)) {
                cueStatusView.setText(emptyText);
            }
            return;
        }
        String label;
        if (remaining > 150L) {
            label = context.getString(R.string.cue_bar_waiting, count,
                    String.format(java.util.Locale.US, "%.1fs", remaining / 1000d));
        } else if (remaining >= -400L) {
            label = context.getString(R.string.cue_bar_at_cue, count);
        } else {
            label = context.getString(R.string.cue_bar_passed, count,
                    String.format(java.util.Locale.US, "%.1fs", (-remaining) / 1000d));
        }
        if (!android.text.TextUtils.equals(cueStatusView.getText(), label)) {
            cueStatusView.setText(label);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private ImageButton buildRevealPill() {
        ImageButton pill = iconButton(context, Symbol.SHOW_BAR, FOREGROUND);
        pill.setBackground(shape(context, 0xe8ffffff, 19, BORDER));
        pill.setElevation(dp(context, 6));
        pill.setAlpha(0.82f);
        pill.setContentDescription(context.getString(R.string.reveal_toolbar));
        pill.setTooltipText(context.getString(R.string.reveal_toolbar));

        int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        final float[] dragState = new float[4];
        final boolean[] dragging = new boolean[1];
        pill.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    dragState[0] = event.getRawX();
                    dragState[1] = event.getRawY();
                    dragState[2] = v.getTranslationX();
                    dragState[3] = v.getTranslationY();
                    dragging[0] = false;
                    v.setAlpha(1f);
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dx = event.getRawX() - dragState[0];
                    float dy = event.getRawY() - dragState[1];
                    if (!dragging[0] && Math.hypot(dx, dy) > touchSlop) {
                        dragging[0] = true;
                    }
                    if (dragging[0]) {
                        float maxX = Math.max(0f, stageWidth - revealPillSize);
                        float maxY = Math.max(0f, stageHeight - revealPillSize);
                        v.setTranslationX(clamp(dragState[2] + dx, 0f, maxX));
                        v.setTranslationY(clamp(dragState[3] + dy, 0f, maxY));
                        revealPillDragged = true;
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP -> {
                    v.setAlpha(0.65f);
                    if (!dragging[0]) {
                        setToolbarVisible(true);
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL -> {
                    v.setAlpha(0.65f);
                    return true;
                }
            }
            return false;
        });
        return pill;
    }

    private void positionRevealPillDefault() {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        int margin = dp(context, 12);
        float x = Math.max(0f, stageWidth - revealPillSize - Math.max(margin, safeRight + dp(context, 6)));
        float y = Math.max(margin, safeTop + dp(context, 8));
        revealPill.setTranslationX(x);
        revealPill.setTranslationY(Math.min(y, Math.max(0f, stageHeight - revealPillSize)));
    }

    private void clampRevealPill() {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        float maxX = Math.max(0f, stageWidth - revealPillSize);
        float maxY = Math.max(0f, stageHeight - revealPillSize);
        revealPill.setTranslationX(clamp(revealPill.getTranslationX(), 0f, maxX));
        revealPill.setTranslationY(clamp(revealPill.getTranslationY(), 0f, maxY));
    }

    private void onStageClick() {
        if (sidebar != null && sidebar.isOpen()) {
            closeSidebar();
        } else if (!panes.isEmpty()) {
            setToolbarVisible(!showToolbar);
        }
    }

    private void setToolbarVisible(boolean visible) {
        if (showToolbar == visible) {
            return;
        }
        showToolbar = visible;
        displayPreferences.edit().putBoolean(SHOW_TOOLBAR, visible).apply();
        updateStageChrome();
    }

    private void showDisplayMenu(View anchor) {
        LinearLayout panel = column(context);
        panel.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 12));

        TextView displayHeader = text(context, 11, SECONDARY);
        displayHeader.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        displayHeader.setText(R.string.section_display);
        LinearLayout.LayoutParams sectionLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
        sectionLayout.bottomMargin = dp(context, 4);
        panel.addView(displayHeader, sectionLayout);

        menuAction(panel, R.string.pane_limit, this::chooseCapacity)
                .setText(context.getString(R.string.pane_limit_action, capacity));
        int switchHeight = dp(context, 42);
        Switch toolbarSwitch = styledSwitch(context, R.string.show_toolbar, showToolbar);
        panel.addView(toolbarSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch controlsSwitch = styledSwitch(context, R.string.show_controls, showControls);
        panel.addView(controlsSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch titlesSwitch = styledSwitch(context, R.string.show_titles, showTitles);
        panel.addView(titlesSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch snapSwitch = styledSwitch(context, R.string.snap_to_edges, snapToEdges);
        panel.addView(snapSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch resizeSwitch = styledSwitch(context, R.string.always_show_resize, alwaysShowResize);
        panel.addView(resizeSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch bottomBarSwitch = styledSwitch(context, R.string.show_bottom_bar, callbacks.isShowBottomBar());
        panel.addView(bottomBarSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        toolbarSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (!checked && displayMenu != null) {
                displayMenu.dismiss();
            }
            setToolbarVisible(checked);
        });
        controlsSwitch.setOnCheckedChangeListener((button, checked) ->
                applyDisplaySettings(checked, showTitles, snapToEdges, alwaysShowResize));
        titlesSwitch.setOnCheckedChangeListener((button, checked) ->
                applyDisplaySettings(showControls, checked, snapToEdges, alwaysShowResize));
        snapSwitch.setOnCheckedChangeListener((button, checked) ->
                applyDisplaySettings(showControls, showTitles, checked, alwaysShowResize));
        resizeSwitch.setOnCheckedChangeListener((button, checked) ->
                applyDisplaySettings(showControls, showTitles, snapToEdges, checked));
        bottomBarSwitch.setOnCheckedChangeListener((button, checked) -> callbacks.onSetBottomBarVisible(checked));

        if (!panes.isEmpty()) {
            View line = divider(context);
            LinearLayout.LayoutParams divLayout = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
            divLayout.topMargin = dp(context, 6);
            divLayout.bottomMargin = dp(context, 8);
            panel.addView(line, divLayout);

            TextView actionsHeader = text(context, 11, SECONDARY);
            actionsHeader.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            actionsHeader.setText(R.string.section_actions);
            LinearLayout.LayoutParams actHeaderLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            actHeaderLayout.bottomMargin = dp(context, 6);
            panel.addView(actionsHeader, actHeaderLayout);

            boolean anyAudible = panes.stream().anyMatch(VideoPane::isAudible);
            Button muteToggle = button(context, anyAudible ? R.string.mute_all : R.string.unmute_all, false);
            muteToggle.setOnClickListener(view -> {
                boolean muteAll = panes.stream().anyMatch(VideoPane::isAudible);
                for (VideoPane pane : panes) {
                    pane.setMutedByGlobal(muteAll);
                }
                if (displayMenu != null) {
                    displayMenu.dismiss();
                }
            });
            LinearLayout.LayoutParams muteLayout = new LinearLayout.LayoutParams(MATCH, dp(context, 36));
            muteLayout.bottomMargin = dp(context, 6);
            panel.addView(muteToggle, muteLayout);

            Button reset = button(context, R.string.reset_layout, false);
            reset.setOnClickListener(view -> {
                if (displayMenu != null) {
                    displayMenu.dismiss();
                }
                arrangeAllInSlots();
            });
            panel.addView(reset, new LinearLayout.LayoutParams(MATCH, dp(context, 36)));
        }

        menuAction(panel, R.string.canvas_seed_generate, seedDialogs::generate);
        menuAction(panel, R.string.canvas_seed_import, this::showSeedImport);
        menuAction(panel, R.string.layout_title, this::chooseLayout);
        menuAction(panel, R.string.cue_align_mode, this::toggleCueBar);
        menuAction(panel, R.string.pt_tools, () -> playbackTools.show(selectedPane));
        menuAction(panel, R.string.canvas_library, () -> library.show(stageWidth, stageHeight));
        menuAction(panel, R.string.watch_history, this::showHistory);
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        scroll.addView(panel);
        displayMenu = panelPopup(scroll, 236);
        int available = getHeight() - safeTop - toolbarHeight - dp(context, 26);
        if (available > 0) displayMenu.setHeight(Math.min(available, dp(context, 614)));
        displayMenu.setOnDismissListener(() -> displayMenu = null);
        displayMenu.showAsDropDown(anchor, 0, dp(context, 8), Gravity.END);
    }

    private void showHistory() {
        panes.forEach(history::record);
        history.show(context, source -> {
            VideoSource current = playlistStore.findById(source.id);
            playlistStore.addOrStage(current == null ? source : current);
        });
    }

    private Button menuAction(LinearLayout panel, int label, Runnable action) {
        Button item = button(context, label, false);
        item.setOnClickListener(v -> {
            if (displayMenu != null) displayMenu.dismiss();
            if (addMenu != null) addMenu.dismiss();
            action.run();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(context, 38));
        params.topMargin = dp(context, 6);
        panel.addView(item, params);
        return item;
    }

    private LinearLayout createEmptyState(int actionHeight, int gap) {
        LinearLayout outer = column(context);
        outer.setGravity(Gravity.CENTER);

        LinearLayout card = column(context);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(context, 24), dp(context, 28), dp(context, 24), dp(context, 28));
        card.setBackground(shape(context, PANEL, 22, BORDER));
        int iconSize = dp(context, compact ? 52 : 76);
        card.addView(logo(), new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView heading = text(context, compact ? 20 : 22, FOREGROUND);
        heading.setText(R.string.empty_title);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        headingLayout.topMargin = gap;
        card.addView(heading, headingLayout);

        TextView detail = text(context, 14, SECONDARY);
        emptyDescription = detail;
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detailLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        detailLayout.topMargin = dp(context, 6);
        card.addView(detail, detailLayout);

        LinearLayout actions = row(context);
        actions.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams actionsLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        actionsLayout.topMargin = dp(context, 18);

        Button choose = button(context, R.string.choose_videos, true);
        choose.setOnClickListener(view -> callbacks.onOpenLocalPickerRequested());
        choose.setMinimumWidth(dp(context, 132));
        LinearLayout.LayoutParams chooseLayout = new LinearLayout.LayoutParams(WRAP, actionHeight);
        chooseLayout.setMarginEnd(dp(context, 10));
        actions.addView(choose, chooseLayout);

        Button browseWeb = button(context, R.string.add_web_videos, false);
        browseWeb.setOnClickListener(view -> callbacks.onOpenBrowserRequested());
        browseWeb.setMinimumWidth(dp(context, 132));
        actions.addView(browseWeb, new LinearLayout.LayoutParams(WRAP, actionHeight));
        card.addView(actions, actionsLayout);

        emptyPlayTogether = button(context, R.string.play_together, true);
        emptyPlayTogether.setOnClickListener(v -> openPlaylistCanvas(true));
        LinearLayout.LayoutParams togetherLayout = new LinearLayout.LayoutParams(MATCH, actionHeight);
        togetherLayout.topMargin = dp(context, 12);
        card.addView(emptyPlayTogether, togetherLayout);

        emptyPlaylistButton = button(context, R.string.playlist, false);
        emptyPlaylistButton.setOnClickListener(view -> openSidebar(null));
        LinearLayout.LayoutParams plLayout = new LinearLayout.LayoutParams(WRAP, dp(context, 38));
        plLayout.topMargin = dp(context, 12);
        card.addView(emptyPlaylistButton, plLayout);
        emptyCapacity = menuAction(card, R.string.pane_limit, this::chooseCapacity);
        menuAction(card, R.string.canvas_library, () -> library.show(stageWidth, stageHeight));
        menuAction(card, R.string.canvas_seed_import, this::showSeedImport);
        menuAction(card, R.string.watch_history, this::showHistory);

        LinearLayout.LayoutParams cardLayout = new LinearLayout.LayoutParams(
                compact ? WRAP : MATCH, WRAP);
        outer.addView(card, cardLayout);
        return outer;
    }

    private ImageView logo() {
        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.ic_duoniao_logo);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private void updateStageChrome() {
        boolean hasVideos = !panes.isEmpty();
        ((View) empty.getParent()).setVisibility(hasVideos ? View.GONE : View.VISIBLE);
        stage.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        floatingToolbar.setVisibility(hasVideos && showToolbar ? View.VISIBLE : View.GONE);
        revealPill.setVisibility(hasVideos && !showToolbar ? View.VISIBLE : View.GONE);
        updateCueBar();
        add.setText(context.getString(R.string.add_count, panes.size(), capacity));
        emptyCapacity.setText(context.getString(R.string.pane_limit_action, capacity));
        emptyDescription.setText(context.getString(R.string.empty_description, capacity));
        if (emptyPlaylistButton != null && playlistStore != null) {
            int plCount = playlistStore.size();
            emptyPlayTogether.setVisibility(plCount > 0 ? View.VISIBLE : View.GONE);
            emptyPlayTogether.setText(context.getString(R.string.play_together_count, Math.min(plCount, capacity)));
            int discCount = discoveryStore == null ? 0 : discoveryStore.getActiveCount();
            boolean hasSeeds = discoveryConfigStore != null && discoveryConfigStore.size() > 0;
            emptyPlaylistButton.setVisibility((plCount > 0 || discCount > 0 || hasSeeds) ? View.VISIBLE : View.GONE);
            emptyPlaylistButton.setText(context.getString(R.string.queue_split_count, plCount, discCount));
        }
        callbacks.onPlayerChromeChanged();
    }

    // ---- Stage layout & auto-tiling ----

    private boolean hasUnplacedPanes() {
        for (VideoPane pane : panes) {
            if (!pane.placed) {
                return true;
            }
        }
        return false;
    }

    private void syncStageLayout() {
        if (stageWidth <= 0 || stageHeight <= 0 || panes.isEmpty()) {
            return;
        }
        boolean allUnplacedFresh = true;
        for (VideoPane pane : panes) {
            if (pane.placed || pane.hasSavedRatios) {
                allUnplacedFresh = false;
                break;
            }
        }
        if (allUnplacedFresh || panes.stream().allMatch(p -> !p.userAdjusted && !p.maximized && p.slotIndex >= 0)) {
            arrangeAllInSlots();
            return;
        }
        for (int index = 0; index < panes.size(); index++) {
            VideoPane pane = panes.get(index);
            if (pane.hasSavedRatios) {
                applySavedBounds(pane);
            } else if (!pane.placed) {
                placeAdditionalPane(pane, index);
            }
        }
    }

    private void applySavedBounds(VideoPane pane) {
        boolean cropped = pane.savedHeightRatio > 0 && pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM;
        CanvasLayout.Box box = CanvasLayout.restore(stageWidth, stageHeight, pane.savedXRatio,
                pane.savedYRatio, pane.savedWidthRatio, pane.savedHeightRatio, pane.aspectRatio, cropped);
        pane.hasSavedRatios = false;
        pane.maximized = false;
        pane.applyBounds(box.x(), box.y(), box.width(), cropped ? box.height() : 0f);
    }

    private void arrangeIfAutomatic() {
        if (panes.stream().noneMatch(p -> p.userAdjusted || p.maximized)) arrangeAllInSlots();
    }

    private void arrangeAllInSlots() {
        if (stageWidth <= 0 || stageHeight <= 0 || panes.isEmpty()) {
            return;
        }
        int total = panes.size();
        for (int index = 0; index < total; index++) {
            VideoPane pane = panes.get(index);
            pane.maximized = false;
            pane.userAdjusted = false;
            pane.hasSavedRatios = false;
            pane.slotIndex = index;
            pane.slotTotal = total;
            fitPaneIntoSlot(pane, index, total);
        }
    }

    private void fitPaneIntoSlot(VideoPane pane, int slotIndex, int slotTotal) {
        float gap = dp(context, 4);

        float areaLeft = showToolbar ? safeLeft : 0f;
        float areaRight = showToolbar ? Math.max(areaLeft + 1f, stageWidth - safeRight) : stageWidth;
        float areaTop = showToolbar ? safeTop + toolbarHeight + dp(context, 14) : 0f;
        float areaBottom = showToolbar ? Math.max(areaTop + 1f, stageHeight - safeBottom - dp(context, 4)) : stageHeight;
        float areaW = Math.max(1f, areaRight - areaLeft);
        float areaH = Math.max(1f, areaBottom - areaTop);

        float[] ratios = new float[panes.size()];
        for (int i = 0; i < panes.size(); i++) ratios[i] = panes.get(i).aspectRatio;
        CanvasLayout.Box box = CanvasLayout.cell(displayPreferences.getInt(layoutKey(), 0),
                areaW, areaH, gap, slotIndex, slotTotal, ratios);
        if (pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
            pane.applyBounds(areaLeft + box.x(), areaTop + box.y(),
                    Math.max(1f, box.width()), Math.max(1f, box.height()));
        } else {
            float fitW = Math.max(1f, Math.min(box.width(), box.height() * pane.aspectRatio));
            float fitH = fitW / pane.aspectRatio;
            pane.applyBounds(areaLeft + box.x() + (box.width() - fitW) / 2,
                    areaTop + box.y() + (box.height() - fitH) / 2, fitW);
        }
    }

    private String layoutKey() {
        return landscape ? "canvas_landscape" : "canvas_portrait";
    }

    private void chooseLayout() {
        String[] options = {"智能排列", "竖向单列", "一大多小", "紧凑网格", "均分网格"};
        new AlertDialog.Builder(context).setTitle(R.string.layout_title)
                .setSingleChoiceItems(options, displayPreferences.getInt(layoutKey(), 0), (d, index) -> {
                    displayPreferences.edit().putInt(layoutKey(), index).apply();
                    arrangeAllInSlots();
                    d.dismiss();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void placeAdditionalPane(VideoPane pane, int index) {
        int slot = Math.min(index, capacity - 1);
        pane.slotIndex = slot;
        pane.slotTotal = Math.max(2, panes.size());
        fitPaneIntoSlot(pane, pane.slotIndex, pane.slotTotal);
        stage.bringChildToFront(pane.view);
    }

    private float minPaneWidth(float aspectRatio) {
        float minByWidth = dp(context, 128);
        float minByHeight = dp(context, 80) * aspectRatio;
        float maxW = maxPaneWidth(aspectRatio);
        return Math.min(maxW, Math.max(minByWidth, minByHeight));
    }

    private float maxPaneWidth(float aspectRatio) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return dp(context, 240);
        }
        return Math.max(1f, Math.min(stageWidth, stageHeight * aspectRatio));
    }

    private float clampWidth(float aspectRatio, float width) {
        return clamp(width, minPaneWidth(aspectRatio), maxPaneWidth(aspectRatio));
    }

    // ---- VideoPane.StageCallbacks ----

    @Override
    public void onBringToFront(VideoPane pane) {
        stage.bringChildToFront(pane.view);
    }

    @Override
    public void onVideoAspectChanged(VideoPane pane, float aspectRatio) {
        if (stageWidth <= 0 || stageHeight <= 0 || !pane.placed) {
            return;
        }
        if (pane.userAdjusted && pane.hasExplicitHeight() && pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
            return;
        }
        if (pane.maximized) {
            if (pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
                pane.applyBounds(0f, 0f, stageWidth, stageHeight);
            } else {
                float maxW = maxPaneWidth(aspectRatio);
                float maxH = maxW / aspectRatio;
                pane.applyBounds((stageWidth - maxW) / 2f, (stageHeight - maxH) / 2f, maxW);
            }
            return;
        }
        if (!pane.userAdjusted && pane.slotIndex >= 0 && pane.slotTotal > 0) {
            if (panes.stream().anyMatch(p -> p.userAdjusted || p.maximized))
                fitPaneIntoSlot(pane, pane.slotIndex, pane.slotTotal);
            else arrangeAllInSlots();
            return;
        }
        float oldHeight = pane.view.getHeight() > 0 ? pane.view.getHeight() : pane.height();
        float centerX = pane.x + pane.width / 2f;
        float centerY = pane.y + oldHeight / 2f;
        float newW = clampWidth(aspectRatio, pane.width);
        float newH = newW / aspectRatio;
        float newX = clamp(centerX - newW / 2f, 0f, Math.max(0f, stageWidth - newW));
        float newY = clamp(centerY - newH / 2f, 0f, Math.max(0f, stageHeight - newH));
        pane.applyBounds(newX, newY, newW);
    }

    @Override
    public void onVideoTransformChanged(VideoPane pane) {
        if (stageWidth <= 0 || stageHeight <= 0 || !pane.placed) {
            return;
        }
        if (pane.maximized) {
            if (pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
                pane.applyBounds(0f, 0f, stageWidth, stageHeight);
            } else {
                float maxW = maxPaneWidth(pane.aspectRatio);
                float maxH = maxW / pane.aspectRatio;
                pane.applyBounds((stageWidth - maxW) / 2f, (stageHeight - maxH) / 2f, maxW);
            }
            return;
        }
        if (!pane.userAdjusted && pane.slotIndex >= 0 && pane.slotTotal > 0) {
            if (panes.stream().anyMatch(p -> p.userAdjusted || p.maximized)) {
                fitPaneIntoSlot(pane, pane.slotIndex, pane.slotTotal);
            } else {
                arrangeAllInSlots();
            }
            return;
        }
        float oldHeight = pane.view.getHeight() > 0 ? pane.view.getHeight() : pane.height();
        float centerX = pane.x + pane.width / 2f;
        float centerY = pane.y + oldHeight / 2f;
        float newW = clampWidth(pane.aspectRatio, pane.width);
        float newH = newW / pane.aspectRatio;
        float newX = clamp(centerX - newW / 2f, 0f, Math.max(0f, stageWidth - newW));
        float newY = clamp(centerY - newH / 2f, 0f, Math.max(0f, stageHeight - newH));
        pane.applyBounds(newX, newY, newW);
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onDragStart(VideoPane pane) {
        boolean wasMaximized = pane.maximized;
        pane.maximized = false;
        pane.userAdjusted = true;
        if (wasMaximized) {
            pane.onMaximizeStateChanged();
        }
        dragRawX = pane.x;
        dragRawY = pane.y;
    }

    @Override
    public void onDragBy(VideoPane pane, float dx, float dy) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        float w = pane.width;
        float h = pane.height();
        float maxX = Math.max(0f, stageWidth - w);
        float maxY = Math.max(0f, stageHeight - h);
        dragRawX = clamp(dragRawX + dx, 0f, maxX);
        dragRawY = clamp(dragRawY + dy, 0f, maxY);

        float finalX = dragRawX;
        float finalY = dragRawY;
        float guideX = Float.NaN;
        float guideY = Float.NaN;
        if (snapToEdges) {
            float snapPx = dp(context, 10);
            StageSnapHelper.SnapResult sx = StageSnapHelper.snapPositionX(panes, pane, dragRawX, w, stageWidth, snapPx);
            StageSnapHelper.SnapResult sy = StageSnapHelper.snapPositionY(panes, pane, dragRawY, h, stageHeight, snapPx);
            finalX = sx.value;
            finalY = sy.value;
            guideX = sx.guide;
            guideY = sy.guide;
        }
        snapGuide.setGuides(guideX, guideY);
        pane.applyBounds(clamp(finalX, 0f, maxX), clamp(finalY, 0f, maxY), w, pane.explicitHeight);
    }

    @Override
    public void onDragEnd(VideoPane pane) {
        snapGuide.clear();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onPinchStart(VideoPane pane) {
        boolean wasMaximized = pane.maximized;
        pane.maximized = false;
        pane.userAdjusted = true;
        if (wasMaximized) {
            pane.onMaximizeStateChanged();
        }
        pinchRawX = pane.x;
        pinchRawY = pane.y;
        pinchRawW = pane.width;
    }

    @Override
    public void onPinchScale(VideoPane pane, float scaleFactor, float focusRawX, float focusRawY) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        stage.getLocationOnScreen(stageScreenLocation);
        float focusX = focusRawX - stageScreenLocation[0];
        float focusY = focusRawY - stageScreenLocation[1];

        float ar = pane.effectiveBoxAspect();
        boolean preserveExplicit = pane.hasExplicitHeight();
        float oldW = Math.max(1f, pinchRawW);
        float oldH = oldW / ar;
        float maxW = maxPaneWidth(ar);
        float minW = minPaneWidth(ar);

        float newW = clamp(oldW * scaleFactor, minW, maxW);
        float newH = newW / ar;
        float relX = (focusX - pinchRawX) / oldW;
        float relY = (focusY - pinchRawY) / oldH;
        pinchRawW = newW;
        pinchRawX = clamp(focusX - relX * newW, 0f, Math.max(0f, stageWidth - newW));
        pinchRawY = clamp(focusY - relY * newH, 0f, Math.max(0f, stageHeight - newH));

        float finalW = pinchRawW;
        float finalX = pinchRawX;
        float finalY = pinchRawY;
        float guideX = Float.NaN;
        float guideY = Float.NaN;
        if (snapToEdges) {
            float snapPx = dp(context, 10);
            if (Math.abs(finalW - maxW) <= snapPx) {
                finalW = maxW;
            }
            float finalH = finalW / ar;
            StageSnapHelper.SnapResult sx = StageSnapHelper.snapPositionX(
                    panes, pane, clamp(finalX, 0f, Math.max(0f, stageWidth - finalW)), finalW, stageWidth, snapPx);
            StageSnapHelper.SnapResult sy = StageSnapHelper.snapPositionY(
                    panes, pane, clamp(finalY, 0f, Math.max(0f, stageHeight - finalH)), finalH, stageHeight, snapPx);
            finalX = sx.value;
            finalY = sy.value;
            guideX = sx.guide;
            guideY = sy.guide;
        }
        snapGuide.setGuides(guideX, guideY);
        float finalH = finalW / ar;
        pane.applyBounds(
                clamp(finalX, 0f, Math.max(0f, stageWidth - finalW)),
                clamp(finalY, 0f, Math.max(0f, stageHeight - finalH)),
                finalW,
                preserveExplicit ? finalH : 0f);
    }

    @Override
    public void onPinchEnd(VideoPane pane) {
        snapGuide.clear();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onCornerResizeStart(VideoPane pane) {
        boolean wasMaximized = pane.maximized;
        pane.maximized = false;
        pane.userAdjusted = true;
        if (wasMaximized) {
            pane.onMaximizeStateChanged();
        }
    }

    @Override
    public void onCornerResizeTo(VideoPane pane, float targetWidth) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        float ar = pane.effectiveBoxAspect();
        boolean preserveExplicit = pane.hasExplicitHeight();
        float minW = minPaneWidth(ar);
        float maxWAtAnchor = Math.min(stageWidth - pane.x, (stageHeight - pane.y) * ar);
        float effectiveMax = Math.max(minW, Math.min(maxPaneWidth(ar), maxWAtAnchor));
        float width = clamp(targetWidth, minW, effectiveMax);

        float guideX = Float.NaN;
        float guideY = Float.NaN;
        if (snapToEdges) {
            float snapPx = dp(context, 10);
            StageSnapHelper.CornerSnapResult sr = StageSnapHelper.snapCornerResizeWidth(
                    panes, pane, width, minW, effectiveMax, stageWidth, stageHeight, snapPx);
            width = sr.width;
            guideX = sr.guideX;
            guideY = sr.guideY;
        }
        snapGuide.setGuides(guideX, guideY);
        float height = width / ar;
        float clampedX = clamp(pane.x, 0f, Math.max(0f, stageWidth - width));
        float clampedY = clamp(pane.y, 0f, Math.max(0f, stageHeight - height));
        pane.applyBounds(clampedX, clampedY, width, preserveExplicit ? height : 0f);
    }

    @Override
    public void onCornerResizeEnd(VideoPane pane) {
        snapGuide.clear();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onToggleMaximize(VideoPane pane) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        stage.bringChildToFront(pane.view);
        if (!pane.maximized) {
            pane.wasUserAdjusted = pane.userAdjusted;
            pane.userAdjusted = true;
            pane.restoreX = pane.x;
            pane.restoreY = pane.y;
            pane.restoreWidth = pane.width;
            pane.restoreExplicitHeight = pane.explicitHeight;
            pane.maximized = true;
            if (pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
                pane.applyBounds(0f, 0f, stageWidth, stageHeight);
            } else {
                float maxW = maxPaneWidth(pane.aspectRatio);
                float maxH = maxW / pane.aspectRatio;
                pane.applyBounds((stageWidth - maxW) / 2f, (stageHeight - maxH) / 2f, maxW);
            }
        } else {
            pane.maximized = false;
            pane.userAdjusted = pane.wasUserAdjusted;
            if (pane.restoreExplicitHeight > 0f && pane.getScaleMode() == VideoTransform.ScaleMode.ZOOM) {
                float w = clamp(pane.restoreWidth, 1f, stageWidth);
                float h = clamp(pane.restoreExplicitHeight, 1f, stageHeight);
                float x = clamp(pane.restoreX, 0f, Math.max(0f, stageWidth - w));
                float y = clamp(pane.restoreY, 0f, Math.max(0f, stageHeight - h));
                pane.applyBounds(x, y, w, h);
            } else {
                float w = clamp(pane.restoreWidth, 1f, maxPaneWidth(pane.aspectRatio));
                float h = w / pane.aspectRatio;
                float x = clamp(pane.restoreX, 0f, Math.max(0f, stageWidth - w));
                float y = clamp(pane.restoreY, 0f, Math.max(0f, stageHeight - h));
                pane.applyBounds(x, y, w);
            }
        }
        pane.onMaximizeStateChanged();
        if (!pane.maximized) arrangeIfAutomatic();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onPaneSelected(VideoPane pane) {
        if (pane != null && panes.contains(pane)) {
            stage.bringChildToFront(pane.view);
            openSidebar(pane);
        }
    }

    @Override
    public void onRequestSourceRefresh(
            VideoPane pane,
            VideoSource expiredSource,
            boolean manualRetry,
            java.util.Set<String> excludedUrls) {
        if (pane == null || expiredSource == null || !panes.contains(pane)) {
            return;
        }
        final String sourceId = expiredSource.id;
        final Uri oldUri = expiredSource.uri;
        linkRefresher.refresh(pane, expiredSource, false, excludedUrls, new VideoLinkRefresher.Callback() {
            @Override
            public void onStageChanged(VideoLinkRefresher.Stage stage) {
                if (panes.contains(pane) && sourceId.equals(pane.getSource().id)
                        && oldUri.equals(pane.getUri())) {
                    pane.onSourceRefreshStageChanged(stage == VideoLinkRefresher.Stage.LIGHT_JS);
                }
            }

            @Override
            public void onRefreshed(VideoSource refreshedSource) {
                if (panes.contains(pane) && sourceId.equals(pane.getSource().id)
                        && oldUri.equals(pane.getUri())) {
                    VideoLinkRefresher.persistRefresh(context, expiredSource, refreshedSource);
                    pane.applyRefreshedSource(refreshedSource);
                    refreshSidebar();
                }
            }

            @Override
            public void onRefreshFailed() {
                if (panes.contains(pane) && sourceId.equals(pane.getSource().id)) {
                    com.local.multivideo.discovery.DiscoveryTasks.recordRefreshFailure(context, expiredSource);
                    pane.onSourceRefreshFailed();
                }
            }
        });
    }

    @Override
    public void onRequestSeedResolve(
            VideoPane pane,
            VideoSource placeholderSource,
            String matchHint,
            boolean manualRetry) {
        if (pane == null || placeholderSource == null || !panes.contains(pane)) {
            return;
        }
        final String sourceId = placeholderSource.id;
        linkRefresher.resolveFromPage(pane, placeholderSource, matchHint, manualRetry, java.util.Set.of(),
                new VideoLinkRefresher.Callback() {
                    @Override
                    public void onStageChanged(VideoLinkRefresher.Stage stage) {
                        if (panes.contains(pane) && sourceId.equals(pane.getSource().id)
                                && pane.isPendingSeedResolve()) {
                            pane.onSourceRefreshStageChanged(stage == VideoLinkRefresher.Stage.LIGHT_JS);
                        }
                    }

                    @Override
                    public void onRefreshed(VideoSource refreshedSource) {
                        if (panes.contains(pane) && sourceId.equals(pane.getSource().id)
                                && pane.isPendingSeedResolve()) {
                            pane.applyRefreshedSource(refreshedSource);
                            playlistStore.addAll(List.of(refreshedSource), false);
                            refreshSidebar();
                        }
                    }

                    @Override
                    public void onRefreshFailed() {
                        if (panes.contains(pane) && sourceId.equals(pane.getSource().id)
                                && pane.isPendingSeedResolve()) {
                            pane.onSourceRefreshFailed();
                        }
                    }
                });
    }

    @Override
    public void onOpenSourcePage(String pageUrl) {
        if (pageUrl != null && !pageUrl.isBlank()) {
            callbacks.onOpenUrlInBrowser(pageUrl);
        }
    }

    @Override
    public boolean isSidebarOpen() {
        return sidebar != null && sidebar.isOpen();
    }

    // ---- Sidebar & playlist management ----

    private PlaylistSidebarView buildSidebar() {
        return new PlaylistSidebarView(context, new PlaylistSidebarView.Callbacks() {
            @Override
            public void onItemClick(VideoSource source) {
                handlePlaylistItemClick(source);
            }

            @Override
            public void onOpenInNewPane(VideoSource source) {
                openSourceInNewPane(source);
            }

            @Override
            public void onRemoveItem(VideoSource source) {
                showUndo(1, playlistStore.removeSelected(List.of(source)));
            }

            @Override
            public void onArchiveToCategory(VideoSource source) {
                showPickCategoriesDialog(source);
            }

            @Override
            public void onMoveItem(int fromIndex, int toIndex) {
                playlistStore.move(fromIndex, toIndex);
            }

            @Override
            public void onPlayTogether() {
                openPlaylistCanvas(true);
            }

            @Override
            public void onBatch(boolean discovered) {
                chooseBatch(discovered);
            }

            @Override
            public void onClearPlaylist() {
                confirmClearPlaylist();
            }

            @Override
            public void onOpenWebBrowser() {
                closeSidebar();
                callbacks.onOpenBrowserRequested();
            }

            @Override
            public void onOpenLocalPicker() {
                callbacks.onOpenLocalPickerRequested();
            }

            @Override
            public void onCloseSidebar() {
                closeSidebar();
            }

            @Override
            public void onDiscoveredItemClick(DiscoveredVideo item) {
                handleDiscoveredItemClick(item);
            }

            @Override
            public void onOpenDiscoveredInNewPane(DiscoveredVideo item) {
                openDiscoveredInNewPane(item);
            }

            @Override
            public void onPromoteDiscoveredItem(DiscoveredVideo item) {
                if (item != null && discoveryStore.promoteToPlaylist(item.id, playlistStore, interestProfileStore)) {
                    toast(R.string.discovery_promoted_toast);
                }
            }

            @Override
            public void onDismissDiscoveredItem(DiscoveredVideo item) {
                if (item != null) com.local.multivideo.discovery.DiscoveryFilters.options(context, item, () -> {
                    if (discoveryStore.dismissItem(item.id, interestProfileStore)) toast(R.string.discovery_dismissed_toast);
                });
            }

            @Override
            public void onTriggerDiscoveryScan() {
                handleTriggerDiscoveryScan();
            }

            @Override
            public void onOpenDiscoverySettings() {
                closeSidebar();
                callbacks.onOpenDiscoverySettingsRequested();
            }

            @Override
            public void onClearDiscoveredList() {
                confirmClearDiscoveredList();
            }
        });
    }

    private int computeSidebarWidth(int containerWidth) {
        int preferred = dp(context, 296);
        int maxAllowed = Math.max(dp(context, 220), Math.round(containerWidth * 0.78f));
        return Math.min(preferred, maxAllowed);
    }

    private void updateSidebarWidth() {
        if (sidebar == null || stageWidth <= 0) {
            return;
        }
        int targetW = computeSidebarWidth(stageWidth);
        ViewGroup.LayoutParams lp = sidebar.getLayoutParams();
        if (lp != null && lp.width != targetW) {
            lp.width = targetW;
            sidebar.setLayoutParams(lp);
        }
    }

    private void openSidebar(VideoPane targetPane) {
        setSelectedPane(targetPane);
        if (!sidebar.isOpen()) {
            sidebar.setOpen(true);
        }
        refreshSidebar();
    }

    private void closeSidebar() {
        setSelectedPane(null);
        if (sidebar != null && sidebar.isOpen()) {
            sidebar.setOpen(false);
        }
    }

    private void setSelectedPane(VideoPane pane) {
        if (selectedPane == pane) {
            return;
        }
        if (selectedPane != null) {
            selectedPane.setSelected(false);
        }
        selectedPane = (pane != null && panes.contains(pane)) ? pane : null;
        if (selectedPane != null) {
            selectedPane.setSelected(true);
        }
    }

    private void onPlaylistUpdated() {
        if (hostStarted && active) {
            consumePendingBrowserVideos();
        }
        updateStageChrome();
        refreshSidebar();
    }

    private void onDiscoveryUpdated() {
        updateStageChrome();
        refreshSidebar();
    }

    private void refreshSidebar() {
        if (sidebar == null || playlistStore == null) {
            return;
        }
        if (selectedPane != null && !panes.contains(selectedPane)) {
            selectedPane.setSelected(false);
            selectedPane = null;
        }
        int targetIndex = selectedPane == null ? -1 : panes.indexOf(selectedPane);
        String targetTitle = selectedPane == null ? null : selectedPane.getTitle();
        Map<Uri, List<Integer>> activeMap = new LinkedHashMap<>();
        for (int i = 0; i < panes.size(); i++) {
            Uri uri = panes.get(i).getUri();
            activeMap.computeIfAbsent(uri, k -> new ArrayList<>()).add(i + 1);
        }
        DiscoveryConfigStore.DiscoverySettings settings = discoveryConfigStore.getSettings();
        DiscoveryEngine.RunSnapshot snap = BackgroundDiscoveryService.getLastSnapshot();
        PlaylistSidebarView.DiscoveryUiState discState = new PlaylistSidebarView.DiscoveryUiState(
                discoveryStore.getActiveItems(),
                discoveryStore.getUnwatchedCount(),
                settings.lowWatermark,
                !discoveryConfigStore.getEnabled().isEmpty(),
                snap);
        sidebar.render(playlistStore.getAll(), discState, targetIndex, targetTitle, activeMap, panes.size() < capacity);
    }

    private void handleDiscoveredItemClick(DiscoveredVideo item) {
        if (item == null || item.source == null) {
            return;
        }
        if (selectedPane == null && panes.size() >= capacity && findPane(item.source) == null) {
            offerReplacement(item.source, item, false);
            return;
        }
        handlePlaylistItemClick(item.source);
    }

    private void openDiscoveredInNewPane(DiscoveredVideo item) {
        if (item == null || item.source == null) {
            return;
        }
        openSourceInNewPane(item.source);
    }

    @Override
    public void onActualPlayback(VideoPane pane) {
        if (!panes.contains(pane)) return;
        history.begin(pane);
        for (DiscoveredVideo candidate : discoveryStore.getActiveItems()) {
            if (candidate.source != null && candidate.source.id.equals(pane.getSource().id)
                    && candidate.status == DiscoveredVideo.Status.UNWATCHED) {
                discoveryStore.markPlayed(candidate.id, interestProfileStore);
                break;
            }
        }
    }

    @Override
    public void onStepRequested(VideoPane pane, int delta) {
        if (!panes.contains(pane)) return;
        List<VideoSource> queue = new ArrayList<>(playlistStore.getAll());
        for (DiscoveredVideo item : discoveryStore.getActiveItems()) {
            if (item.source != null && !playlistStore.containsUri(item.source.uri)) queue.add(item.source);
        }
        int current = -1;
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).uri.equals(pane.getUri())) { current = i; break; }
        }
        if (current < 0 && delta < 0) current = 0;
        for (int i = 1; i <= queue.size(); i++) {
            VideoSource next = queue.get(Math.floorMod(current + i * delta, queue.size()));
            if (findPane(next) == null) {
                replacePane(pane, next, pane.isPlayRequested() || pane.hasEnded());
                return;
            }
        }
        toast(R.string.no_more_sources);
    }

    private VideoPane findPane(VideoSource source) {
        for (VideoPane pane : panes) {
            if (pane.getUri().equals(source.uri)) return pane;
        }
        return null;
    }

    private void offerReplacement(VideoSource source, DiscoveredVideo discovery, boolean playNow) {
        List<VideoPane> targets = new ArrayList<>(panes);
        int extra = capacity < CanvasLimit.MAX ? 1 : 0;
        String[] labels = new String[targets.size() + extra];
        if (extra > 0) labels[0] = context.getString(R.string.limit_one_more, capacity + 1);
        for (int i = 0; i < targets.size(); i++) {
            labels[i + extra] = context.getString(R.string.replace_target_named, i + 1, targets.get(i).getSource().selectionLabel());
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.full_choose_target, source.selectionLabel()))
                .setItems(labels, (dialog, i) -> {
                    if (i < extra) {
                        if (panes.size() >= capacity && capacity < CanvasLimit.MAX) saveCapacity(capacity + 1);
                        openSourceInNewPane(source);
                        VideoPane added = findPane(source);
                        if (playNow && added != null) added.setPlaying(true);
                        return;
                    }
                    VideoPane target = targets.get(i - extra);
                    if (!panes.contains(target)) return;
                    replacePane(target, source, playNow);
                    closeSidebar();
                }).setNegativeButton(R.string.cancel, null);
        if (discovery != null) {
            builder.setNeutralButton(R.string.discovery_promote, (dialog, which) -> {
                if (discoveryStore.promoteToPlaylist(discovery.id, playlistStore, interestProfileStore)
                        && playlistStore.containsUri(source.uri)) toast(R.string.discovery_promoted_toast);
            });
        }
        builder.show();
    }

    private void replacePane(VideoPane pane, VideoSource source, boolean playNow) {
        linkRefresher.cancelForTag(pane);
        history.record(pane);
        playbackTools.onReplacing(pane);
        pane.replaceSource(source);
        pane.seekToMs(history.resumeAt(source));
        if (playNow) pane.setPlaying(true);
        library.checkpoint(stageWidth, stageHeight);
        refreshSidebar();
    }

    private void handleTriggerDiscoveryScan() {
        if (BackgroundDiscoveryService.isRunning()) {
            BackgroundDiscoveryService.stopRunning(context);
            return;
        }
        if (discoveryConfigStore.getEnabled().isEmpty()) {
            toast(R.string.discovery_scan_need_seed_toast);
            closeSidebar();
            callbacks.onOpenDiscoverySettingsRequested();
            return;
        }
        if (BackgroundDiscoveryService.startManualRun(context)) {
            toast(R.string.discovery_scan_started_toast);
            refreshSidebar();
        }
    }

    private void confirmClearDiscoveredList() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.playlist_clear)
                .setMessage(R.string.discovery_clear_list_confirm)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    List<DiscoveredVideo> items = discoveryStore.getActiveItems();
                    discoveryStore.hideSelected(items, false);
                    showUndo(items.size(), () -> discoveryStore.hideSelected(items, true));
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void handlePlaylistItemClick(VideoSource source) {
        if (source == null) {
            return;
        }
        if (selectedPane != null && panes.contains(selectedPane)) {
            int paneNum = panes.indexOf(selectedPane) + 1;
            replacePane(selectedPane, source, false);
            closeSidebar();
            toast(R.string.replaced_pane_toast, paneNum);
        } else {
            openSourceInNewPane(source);
        }
    }

    private void openSourceInNewPane(VideoSource source) {
        if (source == null) {
            return;
        }
        VideoPane existing = findPane(source);
        if (existing != null) {
            stage.bringChildToFront(existing.view);
            closeSidebar();
            return;
        }
        if (panes.size() >= capacity) {
            offerReplacement(source, null, false);
            return;
        }
        List<VideoSource> single = new ArrayList<>(1);
        single.add(source);
        int addedOnStage = attachSourcesToStage(single);
        if (addedOnStage > 0) {
            closeSidebar();
            refreshSidebar();
        } else {
            toast(R.string.duplicates_skipped);
        }
    }

    private void showUndo(int count, Runnable undo) {
        new AlertDialog.Builder(context).setMessage(context.getString(R.string.removed_total, count))
                .setPositiveButton(R.string.undo, (d, w) -> undo.run())
                .setNegativeButton(R.string.overlay_close, null).show();
    }

    private void chooseBatch(boolean auto) {
        List<DiscoveredVideo> found = auto ? discoveryStore.getActiveItems() : List.of();
        List<VideoSource> all = new ArrayList<>();
        if (auto) for (DiscoveredVideo item : found) all.add(item.source);
        else all.addAll(playlistStore.getAll());
        if (all.isEmpty()) { toast(R.string.playlist_empty); return; }
        String[] labels = all.stream().map(VideoSource::selectionLabel).toArray(String[]::new);
        boolean[] checked = new boolean[labels.length];
        Runnable next = () -> {
            List<VideoSource> sources = new ArrayList<>();
            List<DiscoveredVideo> selected = new ArrayList<>();
            for (int i = 0; i < checked.length; i++) if (checked[i]) {
                sources.add(all.get(i));
                if (auto) selected.add(found.get(i));
            }
            if (sources.isEmpty()) return;
            String[] actions = auto ? new String[]{"批量存分类", "从发现移除", "转入待播"}
                    : new String[]{"批量存分类", "从待播移除"};
            new AlertDialog.Builder(context).setTitle(context.getString(R.string.selected_total, sources.size()))
                    .setItems(actions, (d, choice) -> {
                        if (choice == 0) {
                            List<VideoCategory> categories = categoryArchiveStore.getCategories();
                            if (categories.isEmpty()) { toast(R.string.archive_pick_categories_empty); return; }
                            new AlertDialog.Builder(context).setTitle(R.string.archive_pick_categories_title)
                                    .setItems(categories.stream().map(c -> c.name).toArray(String[]::new),
                                            (a,i) -> toast(R.string.archive_scan_existing_done,
                                                    categoryArchiveStore.archiveBatch(categories.get(i).id, sources, false)))
                                    .setNegativeButton(R.string.cancel, null).show();
                        } else if (choice == 2) {
                            for (DiscoveredVideo item : selected)
                                discoveryStore.promoteToPlaylist(item.id, playlistStore, interestProfileStore);
                        } else if (auto) {
                            discoveryStore.hideSelected(selected, false);
                            showUndo(selected.size(), () -> discoveryStore.hideSelected(selected, true));
                        } else showUndo(sources.size(), playlistStore.removeSelected(sources));
                    }).setNegativeButton(R.string.cancel, null).show();
        };
        new AlertDialog.Builder(context).setTitle(R.string.bulk_manage)
                .setMultiChoiceItems(labels, checked, (d,i,value) -> checked[i] = value)
                .setPositiveButton(R.string.confirm, (d,w) -> next.run())
                .setNeutralButton(R.string.select_all, (d,w) -> { java.util.Arrays.fill(checked, true); next.run(); })
                .setNegativeButton(R.string.cancel, null).show();
    }

    private void confirmClearPlaylist() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.playlist_clear)
                .setMessage(R.string.playlist_clear_confirm)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    List<VideoSource> items = playlistStore.getAll();
                    showUndo(items.size(), playlistStore.removeSelected(items));
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showPickCategoriesDialog(VideoSource source) {
        if (source == null) {
            return;
        }
        List<VideoCategory> categories = categoryArchiveStore.getCategories();
        if (categories.isEmpty()) {
            showQuickCreateCategoryDialog(source);
            return;
        }
        java.util.Set<String> existingIds = categoryArchiveStore.getCategoryIdsContaining(source);
        String[] labels = new String[categories.size()];
        boolean[] checked = new boolean[categories.size()];
        for (int i = 0; i < categories.size(); i++) {
            VideoCategory cat = categories.get(i);
            labels[i] = cat.name;
            checked[i] = existingIds.contains(cat.id);
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.archive_pick_categories_title)
                .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    java.util.Set<String> targetIds = new LinkedHashSet<>();
                    for (int i = 0; i < categories.size(); i++) {
                        if (checked[i]) {
                            targetIds.add(categories.get(i).id);
                        }
                    }
                    categoryArchiveStore.setVideoCategories(source, targetIds);
                    toast(R.string.archive_pick_categories_saved);
                })
                .setNeutralButton(R.string.archive_new_category, (dialog, which) ->
                        showQuickCreateCategoryDialog(source))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showQuickCreateCategoryDialog(VideoSource sourceToArchive) {
        LinearLayout form = column(context);
        int pad = dp(context, 18);
        form.setPadding(pad, dp(context, 12), pad, dp(context, 4));

        EditText nameInput = new EditText(context);
        nameInput.setHint(R.string.archive_category_name_hint);
        nameInput.setSingleLine(true);
        form.addView(nameInput, new LinearLayout.LayoutParams(MATCH, WRAP));

        EditText keywordsInput = new EditText(context);
        keywordsInput.setHint(R.string.archive_category_keywords_hint);
        keywordsInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        keywordsInput.setMaxLines(3);
        LinearLayout.LayoutParams kwLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        kwLp.topMargin = dp(context, 10);
        form.addView(keywordsInput, kwLp);

        new AlertDialog.Builder(context)
                .setTitle(R.string.archive_add_category_title)
                .setView(form)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    String name = nameInput.getText().toString().trim();
                    if (name.isEmpty()) {
                        toast(R.string.archive_category_name_empty);
                        return;
                    }
                    List<String> keywords = VideoCategory.parseKeywords(keywordsInput.getText().toString());
                    VideoCategory created = categoryArchiveStore.createCategory(name, keywords, true);
                    if (created != null && sourceToArchive != null) {
                        categoryArchiveStore.archiveToCategory(created.id, sourceToArchive, "");
                        toast(R.string.archive_pick_categories_saved);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- Add menu, paste links & pane playback management ----

    private void showAddMenu(View anchor) {
        LinearLayout panel = column(context);
        panel.setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10));

        Button localBtn = button(context, R.string.add_local_videos, false);
        localBtn.setOnClickListener(v -> {
            if (addMenu != null) {
                addMenu.dismiss();
            }
            callbacks.onOpenLocalPickerRequested();
        });
        LinearLayout.LayoutParams localLp = new LinearLayout.LayoutParams(MATCH, dp(context, 38));
        localLp.bottomMargin = dp(context, 8);
        panel.addView(localBtn, localLp);

        Button webBtn = button(context, R.string.add_web_videos, true);
        webBtn.setOnClickListener(v -> {
            if (addMenu != null) {
                addMenu.dismiss();
            }
            callbacks.onOpenBrowserRequested();
        });
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(MATCH, dp(context, 38));
        webLp.bottomMargin = dp(context, 8);
        panel.addView(webBtn, webLp);

        Button pasteBtn = button(context, R.string.add_paste_links, false);
        pasteBtn.setOnClickListener(v -> {
            if (addMenu != null) {
                addMenu.dismiss();
            }
            showPasteLinksDialog();
        });
        panel.addView(pasteBtn, new LinearLayout.LayoutParams(MATCH, dp(context, 38)));
        menuAction(panel, R.string.canvas_seed_import, this::showSeedImport);
        Button limit = menuAction(panel, R.string.pane_limit, this::chooseCapacity);
        limit.setText(context.getString(R.string.pane_limit_action, capacity));

        addMenu = panelPopup(panel, 212);
        addMenu.setOnDismissListener(() -> addMenu = null);
        addMenu.showAsDropDown(anchor, 0, dp(context, 8), Gravity.START);
    }

    private void showPasteLinksDialog() {
        EditText input = new EditText(context);
        input.setHint(R.string.paste_links_hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setGravity(Gravity.TOP | Gravity.START);
        int pad = dp(context, 16);
        input.setPadding(pad, dp(context, 12), pad, dp(context, 12));

        new AlertDialog.Builder(context)
                .setTitle(R.string.paste_links_title)
                .setView(input)
                .setPositiveButton(R.string.confirm, (dialog, which) -> handlePastedLinks(input.getText().toString()))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void handlePastedLinks(String raw) {
        if (raw == null || raw.isBlank()) {
            toast(R.string.paste_links_empty);
            return;
        }
        String[] lines = raw.split("\\r?\\n");
        List<VideoSource> directSources = new ArrayList<>();
        int sniffQueued = 0;
        for (String line : lines) {
            String url = VideoSniffer.extractFirstUrl(line);
            if (url == null) {
                continue;
            }
            String title = VideoSniffer.extractTitleFromSharedText(line, url);
            String mime = VideoSniffer.detectMimeFromUrl(Uri.parse(url));
            if (mime != null) {
                directSources.add(VideoSource.web(url, title, mime, null, null, null));
            } else {
                BackgroundSniffService.enqueue(context, url, title, null);
                sniffQueued++;
            }
        }
        if (directSources.isEmpty() && sniffQueued == 0) {
            toast(R.string.paste_links_empty);
            return;
        }
        if (!directSources.isEmpty()) {
            List<VideoSource> newlyAdded = playlistStore.addAll(directSources, false);
            int addedOnStage = attachSourcesToStage(directSources);
            refreshSidebar();
            if (addedOnStage > 0) {
                toast(R.string.added_to_playlist, playlistStore.size());
            } else if (!newlyAdded.isEmpty()) {
                toast(R.string.added_to_playlist_only, playlistStore.size());
            }
        }
        if (sniffQueued > 0) {
            toast(R.string.share_sniffing_background);
        }
    }

    private void consumePendingBrowserVideos() {
        List<VideoSource> pending = playlistStore.consumePendingForStage();
        if (pending.isEmpty()) {
            return;
        }
        java.util.Set<String> playNow = playlistStore.takePlayRequests();
        pending.sort(java.util.Comparator.comparing(source -> !playNow.contains(source.id)));
        int addedOnStage = attachSourcesToStage(pending);
        if (!playNow.isEmpty()) {
            VideoSource overflow = null;
            for (VideoSource source : pending) {
                if (!playNow.contains(source.id)) continue;
                VideoPane pane = findPane(source);
                if (pane == null) {
                    if (overflow == null) overflow = source;
                } else {
                    stage.bringChildToFront(pane.view);
                    pane.setPlaying(true);
                }
            }
            if (overflow != null) offerReplacement(overflow, null, true);
            return;
        }
        if (addedOnStage > 0 && addedOnStage < pending.size()) {
            toast(R.string.some_skipped, capacity);
        } else if (addedOnStage > 0) {
            toast(R.string.added_to_playlist, playlistStore.size());
        } else {
            toast(R.string.added_to_playlist_only, playlistStore.size());
        }
    }

    private int attachSourcesToStage(List<VideoSource> sources) {
        int originalSize = panes.size();
        for (VideoSource source : sources) {
            if (panes.stream().anyMatch(pane -> pane.getUri().equals(source.uri))) {
                continue;
            }
            if (panes.size() >= capacity) {
                break;
            }
            VideoPane pane = createPane(source);
            panes.add(pane);
            stage.addView(pane.view);
        }
        int addedCount = panes.size() - originalSize;
        if (addedCount > 0) {
            syncPaneCounts();
            updateStageChrome();
            if (stageWidth > 0 && stageHeight > 0) {
                if (originalSize == 0 || panes.stream().noneMatch(p -> p.userAdjusted || p.maximized)) {
                    arrangeAllInSlots();
                } else {
                    for (int index = originalSize; index < panes.size(); index++) {
                        placeAdditionalPane(panes.get(index), index);
                    }
                }
            }
            if (hostStarted && active) {
                for (int index = originalSize; index < panes.size(); index++) {
                    panes.get(index).start();
                }
            }
            library.checkpoint(stageWidth, stageHeight);
        }
        return addedCount;
    }

    private VideoPane createPane(VideoSource source) {
        VideoPane pane = new VideoPane(context, source, compact,
                showControls, showTitles, alwaysShowResize,
                this::onPlaybackChanged, this::remove, this);
        pane.setTools(playbackTools);
        pane.setCueModeActive(cueBarOpen);
        pane.seekToMs(history.resumeAt(source));
        pane.setAudioFocus(focusVolume, focusSuspended);
        return pane;
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // The playback surface can report a problem opening the URI.
        }
        return context.getString(R.string.unknown_video);
    }

    private void setAllPlaying(boolean playing) {
        playbackTools.setAllPlaying(playing);
        onPlaybackChanged();
    }

    private void onPlaybackChanged() {
        callbacks.onPlayerChromeChanged();
        updateAudioFocus();
    }

    private void updateAudioFocus() {
        if (!hostStarted || !active || panes.stream().noneMatch(VideoPane::wantsAudio)) {
            abandonAudioFocus();
        } else if (!audioFocusRequested) {
            int result = audioManager.requestAudioFocus(audioFocusRequest);
            audioFocusRequested = result != AudioManager.AUDIOFOCUS_REQUEST_FAILED;
            setAudioFocus(result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? 1f : 0f,
                    result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED);
        }
    }

    private void onAudioFocusChanged(int change) {
        if (!audioFocusRequested) {
            return;
        }
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN -> setAudioFocus(1f, false);
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setAudioFocus(0.2f, false);
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> setAudioFocus(0f, true);
            case AudioManager.AUDIOFOCUS_LOSS -> {
                for (VideoPane pane : panes) {
                    if (pane.wantsAudio()) {
                        pane.setPlaying(false);
                    }
                }
                abandonAudioFocus();
            }
        }
    }

    private void abandonAudioFocus() {
        if (audioFocusRequested) {
            audioFocusRequested = false;
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
            setAudioFocus(0f, false);
        }
    }

    private void setAudioFocus(float volume, boolean suspended) {
        if (focusVolume != volume || focusSuspended != suspended) {
            focusVolume = volume;
            focusSuspended = suspended;
            for (VideoPane pane : panes) {
                pane.setAudioFocus(volume, suspended);
            }
        }
    }

    private void remove(VideoPane pane) {
        if (pane == selectedPane) {
            setSelectedPane(null);
        }
        linkRefresher.cancelForTag(pane);
        history.record(pane);
        panes.remove(pane);
        syncPaneCounts();
        playbackTools.onPanesChanged();
        pane.stop();
        stage.removeView(pane.view);
        arrangeIfAutomatic();
        library.checkpoint(stageWidth, stageHeight);
        updateStageChrome();
        refreshSidebar();
        onPlaybackChanged();
    }

    private void toast(int resource, Object... arguments) {
        Toast.makeText(context, context.getString(resource, arguments), Toast.LENGTH_SHORT).show();
    }
}
