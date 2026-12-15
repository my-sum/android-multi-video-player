package com.local.multivideo.player;

import static com.local.multivideo.core.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import com.local.multivideo.R;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.sniffer.VideoSniffer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

@UnstableApi
final class VideoPane {
    interface StageCallbacks {
        void onBringToFront(VideoPane pane);
        void onVideoAspectChanged(VideoPane pane, float aspectRatio);
        void onDragStart(VideoPane pane);
        void onDragBy(VideoPane pane, float dx, float dy);
        void onDragEnd(VideoPane pane);
        void onPinchStart(VideoPane pane);
        void onPinchScale(VideoPane pane, float scaleFactor, float focusRawX, float focusRawY);
        void onPinchEnd(VideoPane pane);
        void onCornerResizeStart(VideoPane pane);
        void onCornerResizeTo(VideoPane pane, float targetWidth);
        void onCornerResizeEnd(VideoPane pane);
        void onToggleMaximize(VideoPane pane);
        void onPaneSelected(VideoPane pane);
        void onRequestSourceRefresh(VideoPane pane, VideoSource expiredSource, boolean manualRetry, Set<String> excludedUrls);
        default void onRequestSeedResolve(VideoPane pane, VideoSource placeholderSource, String matchHint, boolean manualRetry) {}
        void onOpenSourcePage(String pageUrl);
        /** Fired once per source after the player actually starts advancing. */
        default void onActualPlayback(VideoPane pane) {}
        default void onStepRequested(VideoPane pane, int delta) {}
        default void onVideoTransformChanged(VideoPane pane) {}
        boolean isSidebarOpen();
    }

    private static final int SEEK_STEPS = 1000;
    private static final int MAX_VOLUME = 100;
    private static final int OVERLAY_TIMEOUT_MS = 4000;
    private static final float DEFAULT_ASPECT_RATIO = 16f / 9f;
    private static final float MIN_ASPECT_RATIO = 0.2f;
    private static final float MAX_ASPECT_RATIO = 5f;
    private static final int CORNER_RADIUS_DP = 10;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    static final AudioAttributes MEDIA_AUDIO = new AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build();

    final FrameLayout view;

    private VideoSource source;

    float aspectRatio = DEFAULT_ASPECT_RATIO;
    boolean aspectResolved;
    boolean placed;
    boolean userAdjusted;
    int slotIndex = -1;
    int slotTotal;
    float x;
    float y;
    float width;
    float explicitHeight;
    boolean maximized;
    boolean wasUserAdjusted;
    private boolean thumbnailMode;
    float restoreX;
    float restoreY;
    float restoreWidth;
    float restoreExplicitHeight;
    boolean hasSavedRatios;
    float savedXRatio;
    float savedYRatio;
    float savedWidthRatio;
    float savedHeightRatio;

    private final Context context;
    private final Runnable playbackChanged;
    private final StageCallbacks stageCallbacks;
    private final int titleHeight;
    private final int controlHeight;
    private final int resizeHandleSize;
    private final int timeLabelMinWidthPx;
    private final int touchSlop;
    private final Drawable idleBorder;
    private final Drawable activeBorder;
    private final LinearLayout header;
    private final TextView titleView;
    private final LinearLayout controls;
    private final LinearLayout seekRow;
    private final LinearLayout actionRow;
    private final FrameLayout floatingClose;
    private final View gestureLayer;
    private final ImageView resizeHandle;
    private final PlayerView surface;
    private final ImageView placeholderView;
    private final SeekBar progress;
    private final TextView timeLabel;
    private final ImageButton playButton;
    private final ImageButton swapButton;
    private final ImageButton audioButton;
    private final Drawable normalAudioBackground;
    private final ImageButton cueButton;
    private final Drawable normalCueBackground;
    private final ImageButton toolsButton;
    private final ImageButton closeButton;
    private final LinearLayout messageBox;
    private final TextView message;
    private final LinearLayout messageActionsRow;
    private final TextView retryRefreshButton;
    private final TextView openPageButton;
    private final Runnable hideOverlay = () -> setOverlayVisible(false);
    private final Runnable retryThumbCapture = () -> capturePreviewFrame(true);
    private final Runnable applyTransformTask = this::applyVideoTransform;

    private ExoPlayer player;
    private PlaybackTools tools;
    private float speed = 1f;
    private Bitmap placeholderBitmap;
    private boolean suspendedInBackground;
    private int activePaneCount = 1;
    private PlaybackProfile.VideoQualityCap appliedVideoCap;
    private Boolean appliedAudioDisabled;
    private VideoTransform videoTransform = VideoTransform.DEFAULT;
    private final Matrix transformMatrix = new Matrix();
    private int rawVideoWidth;
    private int rawVideoHeight;
    private float rawPixelRatio = 1f;
    private int unappliedRotationDegrees;
    private final View.OnLayoutChangeListener surfaceLayoutListener = (v, left, top, right, bottom,
                                                                       oldLeft, oldTop, oldRight, oldBottom) -> {
        if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
                || !videoTransform.isDefault() || unappliedRotationDegrees != 0) {
            applyVideoTransform();
        }
    };

    float speed() { return speed; }

    void setSpeed(float rate) {
        speed = rate;
        if (player != null) player.setPlaybackSpeed(rate);
    }

    boolean canLink() {
        return player != null && player.getPlayerError() == null && !player.isCurrentMediaItemLive()
                && player.isCurrentMediaItemSeekable() && durationMs() > 0;
    }

    boolean advancing() { return player != null && player.isPlaying() && !scrubbing; }
    private boolean playbackReported;
    private boolean thumbCaptured;
    private boolean ended;
    private long knownDuration;
    private Symbol playbackIcon;
    private long position;
    private boolean playWhenStarted = false;
    private boolean autoRefreshAttempted;
    private boolean refreshingLink;
    private boolean refreshingDeep;
    private boolean refreshFailed;
    private boolean resumeAfterRefresh;
    private boolean pendingSeedResolve;
    private String seedMatchHint;
    private final Set<String> failedStreamUrls = new LinkedHashSet<>();
    private boolean playingFromCache;
    private boolean bypassCacheOnce;
    private boolean audible = true;
    private Boolean soloOverride;
    private int volumePercent = MAX_VOLUME;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean pausedForFocus;
    private boolean scrubbing;
    private boolean interacting;
    private boolean selected;
    private boolean showControls;
    private boolean showTitle;
    private boolean alwaysShowResize;
    private boolean cueModeActive;
    private boolean overlayVisible;
    private boolean wideEnoughForTime;
    private boolean allowResizeHandle = true;
    private int currentHeaderHeight;
    private ChromeSpec currentChrome;
    private PopupWindow volumePopup;

    private record ChromeSpec(
            boolean stackedSeek,
            int headerHeight,
            int headerPadStart,
            int headerPadEnd,
            int seekHeight,
            int rowHeight,
            int buttonWidth,
            boolean equalButtons,
            boolean showSwap,
            boolean allowResize,
            int resizeSize) {}

    @SuppressLint("ClickableViewAccessibility")
    VideoPane(Context context, VideoSource source, boolean compact,
              boolean showControls, boolean showTitle, boolean alwaysShowResize,
              Runnable playbackChanged, Consumer<VideoPane> remove,
              StageCallbacks stageCallbacks) {
        this.context = context;
        this.source = source;
        this.playbackChanged = playbackChanged;
        this.stageCallbacks = stageCallbacks;

        titleHeight = dp(context, compact ? 30 : 34);
        currentHeaderHeight = titleHeight;
        controlHeight = dp(context, compact ? 34 : 38);
        resizeHandleSize = dp(context, compact ? 28 : 32);
        timeLabelMinWidthPx = dp(context, 250);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        idleBorder = borderStroke(context, CORNER_RADIUS_DP, BORDER, 1);
        activeBorder = borderStroke(context, CORNER_RADIUS_DP, ACCENT, 2);

        view = new FrameLayout(context);
        view.setBackground(shape(context, VIDEO, CORNER_RADIUS_DP, 0));
        view.setClipToOutline(true);
        view.setForeground(idleBorder);

        surface = (PlayerView) LayoutInflater.from(context).inflate(R.layout.video_surface, view, false);
        surface.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FILL);
        surface.addOnLayoutChangeListener(surfaceLayoutListener);
        View videoSurfaceView = surface.getVideoSurfaceView();
        if (videoSurfaceView != null) {
            videoSurfaceView.addOnLayoutChangeListener(surfaceLayoutListener);
        }
        view.addView(surface, new FrameLayout.LayoutParams(MATCH, MATCH));

        placeholderView = new ImageView(context);
        placeholderView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        placeholderView.setVisibility(View.GONE);
        placeholderView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.addView(placeholderView, new FrameLayout.LayoutParams(MATCH, MATCH));

        gestureLayer = new View(context);
        gestureLayer.setFocusable(true);
        attachCanvasGestures(gestureLayer);
        view.addView(gestureLayer, new FrameLayout.LayoutParams(MATCH, MATCH));

        messageBox = column(context);
        messageBox.setGravity(Gravity.CENTER);
        messageBox.setVisibility(View.GONE);

        message = text(context, 12, ON_VIDEO);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(context, 10), dp(context, 5), dp(context, 10), dp(context, 5));
        message.setBackground(shape(context, 0xd812161d, 10, 0x44ffffff));
        messageBox.addView(message, new LinearLayout.LayoutParams(WRAP, WRAP));

        messageActionsRow = row(context);
        messageActionsRow.setGravity(Gravity.CENTER);
        messageActionsRow.setVisibility(View.GONE);

        retryRefreshButton = text(context, 12, ON_ACCENT);
        retryRefreshButton.setText(R.string.retry_refresh_background);
        retryRefreshButton.setGravity(Gravity.CENTER);
        retryRefreshButton.setPadding(dp(context, 12), dp(context, 5), dp(context, 12), dp(context, 5));
        retryRefreshButton.setBackground(shape(context, ACCENT, 14, 0));
        retryRefreshButton.setOnClickListener(clicked -> {
            stageCallbacks.onBringToFront(this);
            if (!refreshingLink && this.source != null
                    && (pendingSeedResolve || this.source.canRefreshFromPage())) {
                beginSourceRefresh(true);
            }
        });
        messageActionsRow.addView(retryRefreshButton, new LinearLayout.LayoutParams(WRAP, WRAP));

        openPageButton = text(context, 12, ON_VIDEO);
        openPageButton.setText(R.string.open_source_page);
        openPageButton.setGravity(Gravity.CENTER);
        openPageButton.setPadding(dp(context, 12), dp(context, 5), dp(context, 12), dp(context, 5));
        openPageButton.setBackground(shape(context, 0xd81f2633, 14, 0x55ffffff));
        openPageButton.setOnClickListener(clicked -> {
            String page = this.source.pageUrl;
            if (page != null && !page.isBlank()) {
                stageCallbacks.onOpenSourcePage(page);
            }
        });
        LinearLayout.LayoutParams openPageLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        openPageLp.setMarginStart(dp(context, 8));
        messageActionsRow.addView(openPageButton, openPageLp);

        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        actionsLp.topMargin = dp(context, 6);
        messageBox.addView(messageActionsRow, actionsLp);

        FrameLayout.LayoutParams messageLayout = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER);
        messageLayout.setMargins(dp(context, 6), 0, dp(context, 6), 0);
        view.addView(messageBox, messageLayout);

        header = row(context);
        header.setBackground(gradientScrim(true));
        header.setPadding(dp(context, 10), 0, dp(context, 2), dp(context, 2));
        titleView = text(context, 12, ON_VIDEO);
        titleView.setSingleLine();
        titleView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titleView.setShadowLayer(3f, 0f, 1f, 0xbb000000);
        titleView.setText(source.title);
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        attachHeaderDrag(titleView);
        header.addView(titleView, new LinearLayout.LayoutParams(0, MATCH, 1));
        cueButton = iconButton(context, Symbol.CUE, ON_VIDEO);
        normalCueBackground = cueButton.getBackground();
        cueButton.setVisibility(View.GONE);
        cueButton.setContentDescription(context.getString(R.string.cue_mark_desc, source.title));
        cueButton.setOnClickListener(v -> {
            stageCallbacks.onBringToFront(this);
            if (tools != null) tools.toggleCue(this);
            scheduleOverlayHide();
        });
        cueButton.setOnLongClickListener(v -> {
            if (tools != null && tools.hasCue(this)) {
                tools.clearCue(this);
                scheduleOverlayHide();
                return true;
            }
            return false;
        });
        header.addView(cueButton, new LinearLayout.LayoutParams(titleHeight, MATCH));
        toolsButton = iconButton(context, Symbol.MORE, ON_VIDEO);
        toolsButton.setVisibility(View.GONE);
        toolsButton.setOnClickListener(v -> {
            stageCallbacks.onBringToFront(this);
            tools.show(this);
            scheduleOverlayHide();
        });
        header.addView(toolsButton, new LinearLayout.LayoutParams(titleHeight, MATCH));
        closeButton = iconButton(context, Symbol.CLOSE, ON_VIDEO);
        closeButton.setContentDescription(context.getString(R.string.remove_video, source.title));
        closeButton.setOnClickListener(clicked -> remove.accept(this));
        view.addView(header, new FrameLayout.LayoutParams(MATCH, titleHeight, Gravity.TOP));

        floatingClose = new FrameLayout(context);
        floatingClose.setBackground(shape(context, 0xb8111719, 16, 0));
        FrameLayout.LayoutParams closeLayout = new FrameLayout.LayoutParams(
                titleHeight, titleHeight, Gravity.TOP | Gravity.END);
        closeLayout.topMargin = dp(context, 4);
        closeLayout.setMarginEnd(dp(context, 4));
        view.addView(floatingClose, closeLayout);

        controls = column(context);
        controls.setBackground(gradientScrim(false));
        seekRow = row(context);
        seekRow.setPadding(dp(context, 2), dp(context, 2), dp(context, 2), 0);
        seekRow.setVisibility(View.GONE);
        controls.addView(seekRow, new LinearLayout.LayoutParams(MATCH, dp(context, 18)));

        actionRow = row(context);
        actionRow.setPadding(dp(context, 2), dp(context, 2), resizeHandleSize, 0);
        playButton = iconButton(context, Symbol.PLAY, ACCENT);
        playButton.setOnClickListener(clicked -> {
            stageCallbacks.onBringToFront(this);
            if (tools != null) tools.play(this, !isPlayRequested());
            else setPlaying(!isPlayRequested());
            scheduleOverlayHide();
        });
        actionRow.addView(playButton, new LinearLayout.LayoutParams(controlHeight, MATCH));

        progress = slider(SEEK_STEPS, R.string.seek_video);
        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser) {
                    if (scrubbing) {
                        updateProgress();
                    } else {
                        seekToProgress();
                        scheduleOverlayHide();
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                stageCallbacks.onBringToFront(VideoPane.this);
                scrubbing = true;
                scheduleOverlayHide();
                updateProgress();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                scrubbing = false;
                seekToProgress();
                updateMessage();
                scheduleOverlayHide();
            }
        });
        actionRow.addView(progress, new LinearLayout.LayoutParams(0, MATCH, 1));

        timeLabel = text(context, 11, ON_VIDEO);
        timeLabel.setSingleLine();
        timeLabel.setGravity(Gravity.CENTER_VERTICAL);
        timeLabel.setShadowLayer(3f, 0f, 1f, 0xbb000000);
        timeLabel.setPadding(dp(context, 4), 0, dp(context, 2), 0);
        timeLabel.setVisibility(View.GONE);
        actionRow.addView(timeLabel, new LinearLayout.LayoutParams(WRAP, MATCH));

        swapButton = iconButton(context, Symbol.PLAYLIST, ON_VIDEO);
        swapButton.setContentDescription(context.getString(R.string.swap_video, source.title));
        swapButton.setOnClickListener(clicked -> {
            stageCallbacks.onBringToFront(this);
            stageCallbacks.onPaneSelected(this);
            scheduleOverlayHide();
        });
        actionRow.addView(swapButton, new LinearLayout.LayoutParams(controlHeight, MATCH));

        audioButton = iconButton(context, Symbol.SOUND, ACCENT);
        normalAudioBackground = audioButton.getBackground();
        audioButton.setOnLongClickListener(v -> {
            if (tools == null) return false;
            tools.toggleSolo(this);
            scheduleOverlayHide();
            return true;
        });
        audioButton.setOnClickListener(clicked -> {
            stageCallbacks.onBringToFront(this);
            showVolumePopup();
        });
        actionRow.addView(audioButton, new LinearLayout.LayoutParams(controlHeight, MATCH));
        controls.addView(actionRow, new LinearLayout.LayoutParams(MATCH, controlHeight));
        view.addView(controls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM));

        resizeHandle = new ImageView(context);
        resizeHandle.setScaleType(ImageView.ScaleType.CENTER);
        resizeHandle.setImageDrawable(new ControlIcon(context, Symbol.RESIZE, ON_VIDEO, 16));
        resizeHandle.setAlpha(0.85f);
        resizeHandle.setContentDescription(context.getString(R.string.resize_video, source.title));
        attachCornerResize(resizeHandle);
        view.addView(resizeHandle, new FrameLayout.LayoutParams(
                resizeHandleSize, resizeHandleSize, Gravity.BOTTOM | Gravity.END));

        setDisplaySettings(showControls, showTitle, alwaysShowResize);
        updateControls();
        updateAudioButton();
    }

    void setTools(PlaybackTools playbackTools) {
        tools = playbackTools;
        tools.attach(this);
        cueButton.setVisibility(View.VISIBLE);
        toolsButton.setVisibility(View.VISIBLE);
        updateCueState();
        updateAudioButton();
    }

    void updateCueState() {
        boolean marked = tools != null && tools.hasCue(this);
        cueButton.setImageDrawable(new ControlIcon(context, Symbol.CUE, marked ? ACCENT : ON_VIDEO));
        cueButton.setBackground(marked ? shape(context, ACCENT_SOFT, 18, 0) : normalCueBackground);
    }

    void setCueModeActive(boolean active) {
        if (cueModeActive != active) {
            cueModeActive = active;
            header.setVisibility((showTitle || cueModeActive) && (!thumbnailMode || overlayVisible || cueModeActive)
                    ? View.VISIBLE : View.GONE);
        }
    }

    VideoSource getSource() {
        return source;
    }

    Uri getUri() {
        return source.uri;
    }

    String getTitle() {
        return source.title;
    }

    long positionMs() {
        return player == null ? position : player.getCurrentPosition();
    }

    long durationMs() {
        return player != null && player.getDuration() > 0 ? player.getDuration() : knownDuration;
    }

    boolean hasEnded() {
        return player == null ? ended : player.getPlaybackState() == Player.STATE_ENDED;
    }

    void seekToMs(long milliseconds) {
        long duration = durationMs();
        position = Math.max(0L, duration > 0 ? Math.min(duration, milliseconds) : milliseconds);
        ended = false;
        if (player != null) {
            player.seekTo(position);
        }
    }

    void setSelected(boolean selected) {
        if (this.selected != selected) {
            this.selected = selected;
            updateBorder();
        }
    }

    void replaceSource(VideoSource newSource) {
        if (newSource == null) {
            return;
        }
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        this.source = newSource;
        this.pendingSeedResolve = false;
        this.seedMatchHint = null;
        this.position = 0;
        this.knownDuration = 0;
        this.ended = false;
        this.playbackReported = false;
        this.thumbCaptured = false;
        view.removeCallbacks(retryThumbCapture);
        surface.removeCallbacks(applyTransformTask);
        this.suspendedInBackground = false;
        clearPlaceholder();
        this.playbackIcon = null;
        this.playWhenStarted = false;
        this.aspectResolved = false;
        this.rawVideoWidth = 0;
        this.rawVideoHeight = 0;
        this.rawPixelRatio = 1f;
        this.unappliedRotationDegrees = 0;
        this.explicitHeight = 0f;
        this.videoTransform = VideoTransform.DEFAULT;
        updateToolsButtonState();
        applyVideoTransform();
        this.autoRefreshAttempted = false;
        this.refreshingLink = false;
        this.refreshingDeep = false;
        this.refreshFailed = false;
        this.resumeAfterRefresh = false;
        this.failedStreamUrls.clear();
        this.appliedVideoCap = null;
        this.appliedAudioDisabled = null;

        titleView.setText(newSource.title);
        cueButton.setContentDescription(context.getString(R.string.cue_mark_desc, newSource.title));
        closeButton.setContentDescription(context.getString(R.string.remove_video, newSource.title));
        swapButton.setContentDescription(context.getString(R.string.swap_video, newSource.title));
        resizeHandle.setContentDescription(context.getString(R.string.resize_video, newSource.title));
        progress.setContentDescription(context.getString(R.string.seek_video, newSource.title));
        updateAudioButton();
        gestureLayer.setContentDescription(context.getString(
                overlayVisible ? R.string.dismiss_controls : R.string.reveal_controls, newSource.title));

        if (player != null) {
            surface.setPlayer(null);
            ExoPlayer previous = player;
            player = null;
            appliedVideoCap = null;
            appliedAudioDisabled = null;
            previous.release();
            start();
        } else {
            updateControls();
        }
        playbackChanged.run();
    }

    float height() {
        return explicitHeight > 0f ? explicitHeight : width / aspectRatio;
    }

    boolean hasExplicitHeight() {
        return explicitHeight > 0f;
    }

    float effectiveBoxAspect() {
        if (explicitHeight > 0f && width > 0f) {
            return Math.max(MIN_ASPECT_RATIO, Math.min(MAX_ASPECT_RATIO, width / explicitHeight));
        }
        return aspectRatio;
    }

    VideoTransform getVideoTransform() {
        return videoTransform;
    }

    VideoTransform.ScaleMode getScaleMode() {
        return videoTransform.scaleMode();
    }

    void setVideoTransform(VideoTransform next) {
        VideoTransform resolved = next == null ? VideoTransform.DEFAULT : next;
        if (resolved.equals(videoTransform)) {
            return;
        }
        boolean rotationParityChanged = resolved.swapsDimensions() != videoTransform.swapsDimensions();
        boolean scaleModeChanged = resolved.scaleMode() != videoTransform.scaleMode();
        videoTransform = resolved;
        updateToolsButtonState();
        if (rotationParityChanged) {
            recomputeAspectForRotation();
        }
        applyVideoTransform();
        surface.post(applyTransformTask);
        if (rotationParityChanged || scaleModeChanged) {
            stageCallbacks.onVideoTransformChanged(this);
        }
    }

    void setScaleMode(VideoTransform.ScaleMode mode) {
        setVideoTransform(videoTransform.withScaleMode(mode));
    }

    void rotateClockwise90() {
        setVideoTransform(videoTransform.rotateClockwise90());
    }

    void toggleMirrored() {
        setVideoTransform(videoTransform.toggleMirrored());
    }

    void resetVideoTransform() {
        setVideoTransform(VideoTransform.DEFAULT);
    }

    void setActivePaneCount(int count) {
        int clamped = Math.max(1, count);
        if (activePaneCount != clamped) {
            activePaneCount = clamped;
            applyTrackSelectionParameters();
        }
    }

    void onMaximizeStateChanged() {
        applyTrackSelectionParameters();
    }

    private void recomputeAspectForRotation() {
        if (rawVideoWidth > 0 && rawVideoHeight > 0) {
            float resolved = videoTransform.orientedAspectRatio(
                    rawVideoWidth, rawVideoHeight, rawPixelRatio, unappliedRotationDegrees,
                    MIN_ASPECT_RATIO, MAX_ASPECT_RATIO);
            if (!Float.isNaN(resolved)) {
                aspectRatio = resolved;
                aspectResolved = true;
                return;
            }
        }
        if (aspectRatio > 0f) {
            aspectRatio = Math.max(MIN_ASPECT_RATIO, Math.min(MAX_ASPECT_RATIO, 1f / aspectRatio));
        }
    }

    void applyVideoTransform() {
        View videoView = surface.getVideoSurfaceView();
        if (!(videoView instanceof TextureView tv)) {
            return;
        }
        int viewW = tv.getWidth();
        int viewH = tv.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return;
        }
        videoTransform.applyToMatrix(
                transformMatrix,
                viewW,
                viewH,
                rawVideoWidth,
                rawVideoHeight,
                rawPixelRatio,
                unappliedRotationDegrees);
        tv.setTransform(transformMatrix);
        tv.invalidate();
    }

    private void updateToolsButtonState() {
        int color = videoTransform.isDefault() ? ON_VIDEO : ACCENT;
        toolsButton.setImageDrawable(new ControlIcon(context, Symbol.MORE, color));
    }

    float right() {
        return x + width;
    }

    float bottom() {
        return y + height();
    }

    boolean isAudible() {
        return soloOverride == null ? audible : soloOverride;
    }

    int volumePercent() {
        return volumePercent;
    }

    // Solo only masks the saved mix. Switching or removing the solo pane leaves it intact.
    void setSoloOverride(Boolean enabled) {
        boolean wasAudible = isAudible();
        soloOverride = enabled;
        if (wasAudible != isAudible()) {
            refreshAudio();
        } else {
            updateAudioButton();
        }
    }

    void setMutedByGlobal(boolean muted) {
        if (tools != null) tools.clearSolo();
        setAudible(!muted);
    }

    void applyBounds(float newX, float newY, float newWidth) {
        applyBounds(newX, newY, newWidth, 0f);
    }

    void applyBounds(float newX, float newY, float newWidth, float newHeight) {
        x = newX;
        y = newY;
        width = newWidth;
        explicitHeight = newHeight > 0f ? newHeight : 0f;
        placed = true;
        int pixelW = Math.max(1, Math.round(newWidth));
        int pixelH = Math.max(1, Math.round(height()));
        ViewGroup.LayoutParams current = view.getLayoutParams();
        if (!(current instanceof FrameLayout.LayoutParams lp)) {
            view.setLayoutParams(new FrameLayout.LayoutParams(pixelW, pixelH));
        } else if (lp.width != pixelW || lp.height != pixelH) {
            lp.width = pixelW;
            lp.height = pixelH;
            view.setLayoutParams(lp);
        }
        view.setTranslationX(newX);
        view.setTranslationY(newY);
        boolean small = !maximized && (pixelW < dp(context, 160) || pixelH < dp(context, 88));
        if (small != thumbnailMode) {
            thumbnailMode = small;
            setDisplaySettings(showControls, showTitle, alwaysShowResize);
        }
        updateChromeLayout(pixelW, pixelH);
        boolean shouldShowTime = pixelW >= timeLabelMinWidthPx;
        if (wideEnoughForTime != shouldShowTime) {
            wideEnoughForTime = shouldShowTime;
            updateProgress();
        }
        applyVideoTransform();
        applyTrackSelectionParameters();
    }

    void captureRatios(int stageWidth, int stageHeight) {
        if (!placed || stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        savedXRatio = x / stageWidth;
        savedYRatio = y / stageHeight;
        savedWidthRatio = width / stageWidth;
        savedHeightRatio = Math.min(1f, height() / stageHeight);
        hasSavedRatios = true;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachCanvasGestures(View target) {
        final boolean[] swiping = new boolean[1];
        final float[] downRaw = new float[2];
        final float[] lastRaw = new float[2];
        final boolean[] dragging = new boolean[1];
        final boolean[] scaling = new boolean[1];
        final int[] location = new int[2];

        ScaleGestureDetector scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        if (dragging[0]) {
                            dragging[0] = false;
                            stageCallbacks.onDragEnd(VideoPane.this);
                        }
                        scaling[0] = true;
                        setInteracting(true);
                        stageCallbacks.onPinchStart(VideoPane.this);
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float factor = detector.getScaleFactor();
                        if (Float.isNaN(factor) || Float.isInfinite(factor) || factor <= 0f) {
                            return false;
                        }
                        view.getLocationOnScreen(location);
                        float focusRawX = location[0] + detector.getFocusX();
                        float focusRawY = location[1] + detector.getFocusY();
                        stageCallbacks.onPinchScale(VideoPane.this, factor, focusRawX, focusRawY);
                        return true;
                    }

                    @Override
                    public void onScaleEnd(ScaleGestureDetector detector) {
                        stageCallbacks.onPinchEnd(VideoPane.this);
                    }
                });
        scaleDetector.setQuickScaleEnabled(false);

        GestureDetector tapDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        if (stageCallbacks.isSidebarOpen()) {
                            stageCallbacks.onPaneSelected(VideoPane.this);
                        } else if (thumbnailMode || !showControls || !showTitle) {
                            setOverlayVisible(!overlayVisible);
                        } else {
                            stageCallbacks.onPaneSelected(VideoPane.this);
                        }
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        stageCallbacks.onToggleMaximize(VideoPane.this);
                        return true;
                    }
                });

        target.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            boolean inScale = scaling[0] || scaleDetector.isInProgress();
            if (!inScale) {
                tapDetector.onTouchEvent(event);
            }

            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    stageCallbacks.onBringToFront(this);
                    swiping[0] = false;
                    downRaw[0] = lastRaw[0] = event.getRawX();
                    downRaw[1] = lastRaw[1] = event.getRawY();
                    dragging[0] = false;
                    scaling[0] = false;
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN -> {
                    swiping[0] = false;
                    if (dragging[0]) {
                        dragging[0] = false;
                        stageCallbacks.onDragEnd(this);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (!scaling[0] && !scaleDetector.isInProgress() && event.getPointerCount() == 1) {
                        float rawX = event.getRawX();
                        float rawY = event.getRawY();
                        if (swiping[0]) return true;
                        if (!dragging[0] && tools != null && tools.swipeEnabled()
                                && Math.abs(rawY - downRaw[1]) > Math.max(touchSlop, Math.abs(rawX - downRaw[0]) * 1.4f)) {
                            swiping[0] = true;
                            return true;
                        }
                        if (!dragging[0]) {
                            if (Math.hypot(rawX - downRaw[0], rawY - downRaw[1]) > touchSlop) {
                                dragging[0] = true;
                                setInteracting(true);
                                stageCallbacks.onDragStart(this);
                                stageCallbacks.onDragBy(this, rawX - downRaw[0], rawY - downRaw[1]);
                                lastRaw[0] = rawX;
                                lastRaw[1] = rawY;
                            }
                        } else {
                            stageCallbacks.onDragBy(this, rawX - lastRaw[0], rawY - lastRaw[1]);
                            lastRaw[0] = rawX;
                            lastRaw[1] = rawY;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    float delta = event.getRawY() - downRaw[1];
                    if (swiping[0] && event.getActionMasked() == MotionEvent.ACTION_UP
                            && Math.abs(delta) >= dp(context, 42)) {
                        stageCallbacks.onStepRequested(this, delta < 0 ? 1 : -1);
                    }
                    swiping[0] = false;
                    if (dragging[0]) {
                        dragging[0] = false;
                        stageCallbacks.onDragEnd(this);
                    }
                    scaling[0] = false;
                    setInteracting(false);
                    return true;
                }
            }
            return true;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachHeaderDrag(View target) {
        final float[] downRaw = new float[2];
        final float[] lastRaw = new float[2];
        final boolean[] dragging = new boolean[1];

        GestureDetector headerTap = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        stageCallbacks.onPaneSelected(VideoPane.this);
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        stageCallbacks.onToggleMaximize(VideoPane.this);
                        return true;
                    }
                });

        target.setOnTouchListener((v, event) -> {
            headerTap.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    stageCallbacks.onBringToFront(this);
                    downRaw[0] = lastRaw[0] = event.getRawX();
                    downRaw[1] = lastRaw[1] = event.getRawY();
                    dragging[0] = false;
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (event.getPointerCount() == 1) {
                        float rawX = event.getRawX();
                        float rawY = event.getRawY();
                        if (!dragging[0]) {
                            if (Math.hypot(rawX - downRaw[0], rawY - downRaw[1]) > touchSlop) {
                                dragging[0] = true;
                                setInteracting(true);
                                stageCallbacks.onDragStart(this);
                                stageCallbacks.onDragBy(this, rawX - downRaw[0], rawY - downRaw[1]);
                                lastRaw[0] = rawX;
                                lastRaw[1] = rawY;
                            }
                        } else {
                            stageCallbacks.onDragBy(this, rawX - lastRaw[0], rawY - lastRaw[1]);
                            lastRaw[0] = rawX;
                            lastRaw[1] = rawY;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging[0]) {
                        dragging[0] = false;
                        stageCallbacks.onDragEnd(this);
                    }
                    setInteracting(false);
                    return true;
                }
            }
            return true;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachCornerResize(View handle) {
        final float[] startState = new float[3]; // downRawX, downRawY, startWidth
        handle.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    stageCallbacks.onBringToFront(this);
                    startState[0] = event.getRawX();
                    startState[1] = event.getRawY();
                    startState[2] = width;
                    setInteracting(true);
                    handle.setAlpha(1f);
                    stageCallbacks.onCornerResizeStart(this);
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dx = event.getRawX() - startState[0];
                    float dy = event.getRawY() - startState[1];
                    float ar = effectiveBoxAspect();
                    float deltaW = (dx * ar * ar + dy * ar) / (ar * ar + 1f);
                    stageCallbacks.onCornerResizeTo(this, startState[2] + deltaW);
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stageCallbacks.onCornerResizeEnd(this);
                    handle.setAlpha(0.85f);
                    setInteracting(false);
                    return true;
                }
            }
            return true;
        });
    }

    private void setInteracting(boolean active) {
        if (interacting == active) {
            return;
        }
        interacting = active;
        updateBorder();
        updateResizeHandleVisibility();
        if (active) {
            view.removeCallbacks(hideOverlay);
        } else {
            scheduleOverlayHide();
        }
    }

    private void updateBorder() {
        view.setForeground(interacting || selected ? activeBorder : idleBorder);
    }

    void setDisplaySettings(boolean showControls, boolean showTitle, boolean alwaysShowResize) {
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        this.showControls = showControls;
        this.showTitle = showTitle;
        this.alwaysShowResize = alwaysShowResize;

        detach(closeButton);
        if (showTitle) {
            header.addView(closeButton, new LinearLayout.LayoutParams(currentHeaderHeight, MATCH));
        } else {
            floatingClose.addView(closeButton, new FrameLayout.LayoutParams(MATCH, MATCH));
        }
        setOverlayVisible(false);
    }

    private void updateChromeLayout(int pixelW, int pixelH) {
        ChromeSpec spec = computeChromeSpec(pixelW, pixelH);
        if (spec.equals(currentChrome)) {
            return;
        }
        currentChrome = spec;
        currentHeaderHeight = spec.headerHeight;
        allowResizeHandle = spec.allowResize;

        header.setPadding(spec.headerPadStart, 0, spec.headerPadEnd,
                spec.headerHeight < titleHeight ? 0 : dp(context, 2));
        setFrameSize(header, MATCH, spec.headerHeight);
        setLinearWidth(cueButton, spec.headerHeight, 0f);
        setLinearWidth(toolsButton, spec.headerHeight, 0f);
        if (closeButton.getParent() == header) {
            setLinearWidth(closeButton, spec.headerHeight, 0f);
        }

        FrameLayout.LayoutParams closeLp = (FrameLayout.LayoutParams) floatingClose.getLayoutParams();
        int closeMargin = dp(context, spec.headerHeight < titleHeight ? 2 : 4);
        if (closeLp.width != spec.headerHeight || closeLp.height != spec.headerHeight
                || closeLp.topMargin != closeMargin || closeLp.getMarginEnd() != closeMargin) {
            closeLp.width = spec.headerHeight;
            closeLp.height = spec.headerHeight;
            closeLp.topMargin = closeMargin;
            closeLp.setMarginEnd(closeMargin);
            floatingClose.setLayoutParams(closeLp);
        }

        if (spec.stackedSeek) {
            if (progress.getParent() != seekRow) {
                detach(progress);
                seekRow.addView(progress, new LinearLayout.LayoutParams(MATCH, MATCH));
            }
            setLinearHeight(seekRow, spec.seekHeight);
            seekRow.setVisibility(View.VISIBLE);
        } else {
            if (progress.getParent() != actionRow) {
                detach(progress);
                actionRow.addView(progress, 1, new LinearLayout.LayoutParams(0, MATCH, 1));
            }
            seekRow.setVisibility(View.GONE);
        }

        actionRow.setPadding(dp(context, 2), spec.stackedSeek ? 0 : dp(context, 2),
                spec.allowResize ? spec.resizeSize : 0, 0);
        setLinearHeight(actionRow, spec.rowHeight);

        int btnW = spec.equalButtons ? 0 : spec.buttonWidth;
        float btnWeight = spec.equalButtons ? 1f : 0f;
        setLinearWidth(playButton, btnW, btnWeight);
        setLinearWidth(swapButton, btnW, btnWeight);
        setLinearWidth(audioButton, btnW, btnWeight);
        swapButton.setVisibility(spec.showSwap ? View.VISIBLE : View.GONE);

        setFrameSize(resizeHandle, spec.resizeSize, spec.resizeSize);
        updateResizeHandleVisibility();
    }

    private ChromeSpec computeChromeSpec(int pixelW, int pixelH) {
        if (pixelH < dp(context, 62)) {
            int compactBtn = dp(context, 22);
            return new ChromeSpec(
                    false,
                    compactBtn,
                    dp(context, 4),
                    0,
                    0,
                    dp(context, 24),
                    compactBtn,
                    false,
                    pixelW >= dp(context, 115),
                    pixelW >= dp(context, 160),
                    compactBtn);
        }
        if (pixelW < dp(context, 160)) {
            boolean tightH = pixelH < dp(context, 78);
            int headerH = dp(context, tightH ? 22 : 26);
            int seekH = dp(context, tightH ? 16 : 18);
            int rowH = dp(context, tightH ? 22 : 26);
            boolean fitResize = pixelW >= dp(context, 128);
            int resizeSize = dp(context, tightH ? 22 : 24);
            return new ChromeSpec(
                    true,
                    headerH,
                    dp(context, 4),
                    dp(context, 2),
                    seekH,
                    rowH,
                    0,
                    true,
                    true,
                    fitResize,
                    resizeSize);
        }
        boolean shortH = pixelH < dp(context, 80);
        int headerH = shortH ? dp(context, 26) : titleHeight;
        int rowH = shortH ? dp(context, 28) : controlHeight;
        int btnW = shortH ? dp(context, 28) : (pixelW < dp(context, 210) ? dp(context, 30) : controlHeight);
        return new ChromeSpec(
                false,
                headerH,
                dp(context, shortH ? 6 : 10),
                dp(context, 2),
                0,
                rowH,
                btnW,
                false,
                true,
                true,
                shortH ? dp(context, 26) : resizeHandleSize);
    }

    private static void setFrameSize(View view, int width, int height) {
        if (view.getLayoutParams() instanceof FrameLayout.LayoutParams lp
                && (lp.width != width || lp.height != height)) {
            lp.width = width;
            lp.height = height;
            view.setLayoutParams(lp);
        }
    }

    private static void setLinearWidth(View view, int width, float weight) {
        if (view.getLayoutParams() instanceof LinearLayout.LayoutParams lp
                && (lp.width != width || lp.weight != weight)) {
            lp.width = width;
            lp.weight = weight;
            view.setLayoutParams(lp);
        }
    }

    private static void setLinearHeight(View view, int height) {
        if (view.getLayoutParams() instanceof LinearLayout.LayoutParams lp && lp.height != height) {
            lp.height = height;
            view.setLayoutParams(lp);
        }
    }

    private boolean isControlsVisible() {
        return (!thumbnailMode && showControls) || overlayVisible;
    }

    private void updateResizeHandleVisibility() {
        boolean visible = allowResizeHandle && (thumbnailMode
                ? (overlayVisible || interacting)
                : (alwaysShowResize || showControls || overlayVisible || interacting));
        resizeHandle.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private static void detach(View child) {
        if (child.getParent() instanceof ViewGroup parent) {
            parent.removeView(child);
        }
    }

    private void setOverlayVisible(boolean visible) {
        overlayVisible = visible;
        header.setVisibility((showTitle || cueModeActive) && (!thumbnailMode || visible || cueModeActive)
                ? View.VISIBLE : View.GONE);
        controls.setVisibility(isControlsVisible() ? View.VISIBLE : View.GONE);
        floatingClose.setVisibility(!showTitle && visible ? View.VISIBLE : View.GONE);
        updateResizeHandleVisibility();
        gestureLayer.setContentDescription(context.getString(
                visible ? R.string.dismiss_controls : R.string.reveal_controls, source.title));
        updateProgress();
        scheduleOverlayHide();
    }

    private void scheduleOverlayHide() {
        view.removeCallbacks(hideOverlay);
        if (overlayVisible && !scrubbing && !interacting && volumePopup == null) {
            AccessibilityManager accessibility = context.getSystemService(AccessibilityManager.class);
            int timeout = accessibility.getRecommendedTimeoutMillis(OVERLAY_TIMEOUT_MS,
                    AccessibilityManager.FLAG_CONTENT_CONTROLS | AccessibilityManager.FLAG_CONTENT_ICONS);
            view.postDelayed(hideOverlay, timeout);
        }
    }

    private SeekBar slider(int max, int description) {
        SeekBar slider = new SeekBar(context);
        slider.setMax(max);
        styleSeekBar(context, slider);
        slider.setContentDescription(context.getString(description, source.title));
        return slider;
    }

    private void showVolumePopup() {
        LinearLayout panel = column(context);
        panel.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 6));

        LinearLayout heading = row(context);
        TextView label = text(context, 14, FOREGROUND);
        label.setText(R.string.volume);
        heading.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView percentage = text(context, 14, ACCENT);
        heading.addView(percentage);
        panel.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout adjustment = row(context);
        ImageButton mute = iconButton(context, Symbol.MUTE, SECONDARY);
        adjustment.addView(mute, new LinearLayout.LayoutParams(dp(context, 42), MATCH));
        SeekBar volume = slider(MAX_VOLUME, R.string.volume_video);
        adjustment.addView(volume, new LinearLayout.LayoutParams(0, MATCH, 1));
        panel.addView(adjustment, new LinearLayout.LayoutParams(MATCH, dp(context, 46)));

        Runnable refreshMute = () -> {
            updateAudioIcon(mute);
            mute.setContentDescription(context.getString(isAudible() ? R.string.mute_video : R.string.unmute_video, source.title));
        };
        refreshMute.run();
        volume.setProgress(isAudible() ? volumePercent : 0);
        percentage.setText(volumeText());
        var solo = button(context, tools != null && tools.isSolo(this) ? R.string.pt_unsolo : R.string.pt_solo, false);
        if (tools != null) {
            panel.addView(solo, new LinearLayout.LayoutParams(MATCH, dp(context, 40)));
            solo.setOnClickListener(v -> {
                volumePopup.dismiss();
                tools.toggleSolo(this);
            });
        }
        mute.setOnClickListener(clicked -> {
            boolean enable = !isAudible();
            if (tools != null) tools.clearSolo();
            solo.setText(R.string.pt_solo);
            setAudible(enable);
            refreshMute.run();
            volume.setProgress(audible ? volumePercent : 0);
            percentage.setText(volumeText());
        });
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int level, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                if (tools != null) tools.clearSolo();
                solo.setText(R.string.pt_solo);
                setVolumeLevel(level);
                refreshMute.run();
                percentage.setText(volumeText());
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });

        volumePopup = panelPopup(panel, 236);
        volumePopup.setOnDismissListener(() -> {
            volumePopup = null;
            scheduleOverlayHide();
        });
        volumePopup.showAsDropDown(audioButton, 0, dp(context, 4), Gravity.END);
        scheduleOverlayHide();
    }

    void start() {
        if (pendingSeedResolve) {
            if (!refreshingLink) {
                beginSourceRefresh(false);
            }
            return;
        }
        if (player != null) {
            return;
        }
        Uri cachedUri = (!bypassCacheOnce && source != null && source.isNetwork())
                ? VideoCacheStore.get(context).resolvePlayableUri(source)
                : null;
        bypassCacheOnce = false;
        playingFromCache = cachedUri != null;

        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true);
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000);
        if (!playingFromCache) {
            Map<String, String> liveHeaders = VideoSniffer.resolveLiveHeaders(source);
            if (!liveHeaders.isEmpty()) {
                Map<String, String> props = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : liveHeaders.entrySet()) {
                    if ("User-Agent".equalsIgnoreCase(entry.getKey())) {
                        httpFactory.setUserAgent(entry.getValue());
                    } else {
                        props.put(entry.getKey(), entry.getValue());
                    }
                }
                if (!props.isEmpty()) {
                    httpFactory.setDefaultRequestProperties(props);
                }
            }
        }
        DefaultDataSource.Factory dataSourceFactory = new DefaultDataSource.Factory(context, httpFactory);
        DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(dataSourceFactory);

        PlaybackProfile.BufferProfile bufferProfile = PlaybackProfile.bufferForPaneCount(activePaneCount);
        DefaultLoadControl.Builder loadControlBuilder = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        bufferProfile.minBufferMs(),
                        bufferProfile.maxBufferMs(),
                        bufferProfile.bufferForPlaybackMs(),
                        bufferProfile.bufferForPlaybackAfterRebufferMs())
                .setBackBuffer(bufferProfile.backBufferMs(), false);
        if (bufferProfile.targetBufferBytes() > 0) {
            loadControlBuilder
                    .setTargetBufferBytes(bufferProfile.targetBufferBytes())
                    .setPrioritizeTimeOverSizeThresholds(false);
        }
        DefaultLoadControl loadControl = loadControlBuilder.build();

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(context);
        trackSelector.setParameters(trackSelector.buildUponParameters()
                .setExceedVideoConstraintsIfNecessary(true));

        appliedVideoCap = null;
        appliedAudioDisabled = null;
        suspendedInBackground = false;
        player = new ExoPlayer.Builder(context, renderers)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setTrackSelector(trackSelector)
                .setAudioAttributes(MEDIA_AUDIO, false)
                .build();
        applyAudio();
        player.setPlaybackSpeed(speed);
        ExoPlayer current = player;
        player.addListener(new Player.Listener() {
            @Override
            public void onEvents(Player sourcePlayer, Player.Events events) {
                if (sourcePlayer != player) {
                    return;
                }
                if (sourcePlayer.getDuration() > 0) {
                    knownDuration = sourcePlayer.getDuration();
                }
                if (!playbackReported && sourcePlayer.isPlaying()) {
                    playbackReported = true;
                    stageCallbacks.onActualPlayback(VideoPane.this);
                }
                updateControls();
                playbackChanged.run();
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (player == current) {
                    updateVideoAspectRatio(videoSize);
                    applyVideoTransform();
                    surface.post(applyTransformTask);
                }
            }

            @Override
            public void onRenderedFirstFrame() {
                if (player == current) {
                    clearPlaceholder();
                    applyVideoTransform();
                    surface.post(applyTransformTask);
                    capturePreviewFrame(false);
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (player == current && playbackState == Player.STATE_READY) {
                    autoRefreshAttempted = false;
                    refreshingDeep = false;
                    refreshFailed = false;
                    failedStreamUrls.clear();
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (player != current) {
                    return;
                }
                if (playingFromCache) {
                    // Local cached file may have been manually deleted; fall back to remote stream.
                    long currentPos = Math.max(0L, player.getCurrentPosition());
                    if (currentPos > 0L) {
                        position = currentPos;
                    }
                    playWhenStarted = playWhenStarted || player.getPlayWhenReady();
                    bypassCacheOnce = true;
                    restartPlayerLocked();
                    return;
                }
                if (source != null && source.isNetwork()
                        && VideoCacheStore.get(context).resolvePlayableUri(source) != null) {
                    // Cache finished while streaming; switch seamlessly to local offline cache.
                    long currentPos = Math.max(0L, player.getCurrentPosition());
                    if (currentPos > 0L) {
                        position = currentPos;
                    }
                    playWhenStarted = playWhenStarted || player.getPlayWhenReady();
                    restartPlayerLocked();
                    return;
                }
                if (source != null && source.uri != null && source.isNetwork()) {
                    failedStreamUrls.add(source.uri.toString());
                }
                if (!autoRefreshAttempted && !refreshingLink && isRefreshableError(error)) {
                    autoRefreshAttempted = true;
                    beginSourceRefresh(false);
                } else {
                    clearPlaceholder();
                }
            }
        });
        surface.setPlayer(player);
        applyVideoTransform();
        surface.post(applyTransformTask);
        player.setMediaItem(playingFromCache ? source.toLocalMediaItem(cachedUri) : source.toMediaItem(), position);
        applyPlayRequest(playWhenStarted);
        player.prepare();
        updateControls();
    }

    private void capturePreviewFrame(boolean allowDark) {
        if (thumbCaptured || player == null || source == null) {
            return;
        }
        if (MediaPreview.hasFrame(source)) {
            thumbCaptured = true;
            return;
        }
        View videoView = surface.getVideoSurfaceView();
        if (!(videoView instanceof TextureView tv) || !tv.isAvailable()) {
            return;
        }
        Bitmap snapshot = tv.getBitmap(240, 150);
        if (snapshot == null) {
            return;
        }
        if (!allowDark && MediaPreview.isDarkFrame(snapshot)) {
            snapshot.recycle();
            view.removeCallbacks(retryThumbCapture);
            view.postDelayed(retryThumbCapture, 1500);
            return;
        }
        thumbCaptured = true;
        VideoSize vs = player.getVideoSize();
        MediaPreview.recordFrame(context, source, snapshot, durationMs(), vs.width, vs.height);
    }

    private void restartPlayerLocked() {
        if (player != null) {
            surface.setPlayer(null);
            ExoPlayer previous = player;
            player = null;
            appliedVideoCap = null;
            appliedAudioDisabled = null;
            previous.release();
        }
        start();
    }

    private void updateVideoAspectRatio(VideoSize videoSize) {
        if (videoSize == null || videoSize.width <= 0 || videoSize.height <= 0) {
            return;
        }
        rawVideoWidth = videoSize.width;
        rawVideoHeight = videoSize.height;
        rawPixelRatio = videoSize.pixelWidthHeightRatio > 0f ? videoSize.pixelWidthHeightRatio : 1f;
        unappliedRotationDegrees = VideoTransform.normalizeRotation(videoSize.unappliedRotationDegrees);

        float resolved = videoTransform.orientedAspectRatio(
                rawVideoWidth, rawVideoHeight, rawPixelRatio, unappliedRotationDegrees,
                MIN_ASPECT_RATIO, MAX_ASPECT_RATIO);
        if (Float.isNaN(resolved)) {
            return;
        }
        if (!aspectResolved || Math.abs(resolved - aspectRatio) > 0.005f) {
            aspectRatio = resolved;
            aspectResolved = true;
            stageCallbacks.onVideoAspectChanged(this, resolved);
        }
    }

    void suspendForWorkspaceExit(boolean releaseImmediately) {
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        setOverlayVisible(false);
        setInteracting(false);
        if (!suspendedInBackground) {
            suspendedInBackground = true;
            if (player != null) {
                position = Math.max(0L, player.getCurrentPosition());
                ended = hasEnded();
                playWhenStarted = isPlayRequested();
                capturePlaceholderFrame();
            }
        }
        if (releaseImmediately) {
            releasePlayerForBackground();
        } else if (player != null) {
            pausedForFocus = false;
            player.setPlayWhenReady(false);
            updateControls();
        }
    }

    void releasePlayerForBackground() {
        view.removeCallbacks(retryThumbCapture);
        surface.removeCallbacks(applyTransformTask);
        if (player == null) {
            return;
        }
        if (!suspendedInBackground) {
            suspendedInBackground = true;
            position = Math.max(0L, player.getCurrentPosition());
            ended = hasEnded();
            playWhenStarted = isPlayRequested();
        }
        if (placeholderBitmap == null) {
            capturePlaceholderFrame();
        }
        showPlaceholderIfReady();
        pausedForFocus = false;
        scrubbing = false;
        appliedVideoCap = null;
        appliedAudioDisabled = null;
        surface.setPlayer(null);
        ExoPlayer previous = player;
        player = null;
        previous.release();
        updateControls();
    }

    void resumeFromWorkspaceEnter() {
        boolean wasSuspended = suspendedInBackground;
        suspendedInBackground = false;
        if (player == null) {
            start();
            return;
        }
        clearPlaceholder();
        if (wasSuspended) {
            applyTrackSelectionParameters();
            applyPlayRequest(playWhenStarted);
            applyVideoTransform();
            surface.post(applyTransformTask);
            updateControls();
        }
    }

    private void capturePlaceholderFrame() {
        View videoView = surface.getVideoSurfaceView();
        if (!(videoView instanceof TextureView tv) || !tv.isAvailable()) {
            return;
        }
        int viewW = tv.getWidth();
        int viewH = tv.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return;
        }
        int maxSide = 320;
        float scale = Math.min(1f, maxSide / (float) Math.max(viewW, viewH));
        int snapW = Math.max(2, Math.round(viewW * scale));
        int snapH = Math.max(2, Math.round(viewH * scale));
        Bitmap captured = tv.getBitmap(snapW, snapH);
        if (captured == null) {
            return;
        }
        if (MediaPreview.isDarkFrame(captured)) {
            captured.recycle();
            return;
        }
        Bitmap previous = placeholderBitmap;
        placeholderBitmap = captured;
        if (placeholderView.getVisibility() == View.VISIBLE) {
            placeholderView.setImageBitmap(captured);
        }
        if (previous != null && previous != captured && !previous.isRecycled()) {
            previous.recycle();
        }
    }

    private void showPlaceholderIfReady() {
        if (placeholderBitmap != null && !placeholderBitmap.isRecycled()) {
            placeholderView.setScaleType(switch (videoTransform.scaleMode()) {
                case ZOOM -> ImageView.ScaleType.CENTER_CROP;
                case FIT -> ImageView.ScaleType.FIT_CENTER;
                case FILL -> ImageView.ScaleType.FIT_XY;
            });
            placeholderView.setImageBitmap(placeholderBitmap);
            placeholderView.setVisibility(View.VISIBLE);
        }
    }

    private void clearPlaceholder() {
        placeholderView.setImageDrawable(null);
        placeholderView.setVisibility(View.GONE);
        if (placeholderBitmap != null) {
            Bitmap toRecycle = placeholderBitmap;
            placeholderBitmap = null;
            if (!toRecycle.isRecycled()) {
                toRecycle.recycle();
            }
        }
    }

    void stop() {
        view.removeCallbacks(retryThumbCapture);
        surface.removeCallbacks(applyTransformTask);
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        setOverlayVisible(false);
        setInteracting(false);
        refreshingLink = false;
        refreshingDeep = false;
        autoRefreshAttempted = false;
        boolean wasSuspended = suspendedInBackground;
        suspendedInBackground = false;
        clearPlaceholder();
        if (player == null) {
            return;
        }
        if (!wasSuspended) {
            position = player.getCurrentPosition();
            ended = hasEnded();
            playWhenStarted = isPlayRequested();
        }
        pausedForFocus = false;
        scrubbing = false;
        appliedVideoCap = null;
        appliedAudioDisabled = null;
        surface.setPlayer(null);
        ExoPlayer previous = player;
        player = null;
        previous.release();
    }

    void applyRefreshedSource(VideoSource refreshed) {
        if (refreshed == null || refreshed.uri == null) {
            onSourceRefreshFailed();
            return;
        }
        boolean wasPendingResolve = pendingSeedResolve;
        pendingSeedResolve = false;
        seedMatchHint = null;
        refreshingLink = false;
        refreshingDeep = false;
        refreshFailed = false;
        this.thumbCaptured = false;
        view.removeCallbacks(retryThumbCapture);
        this.source = refreshed;
        this.playWhenStarted = resumeAfterRefresh;
        titleView.setText(refreshed.title);
        if (player != null) {
            surface.setPlayer(null);
            ExoPlayer previous = player;
            player = null;
            appliedVideoCap = null;
            appliedAudioDisabled = null;
            previous.release();
            start();
        } else if (wasPendingResolve) {
            start();
        } else {
            updateControls();
        }
        playbackChanged.run();
    }

    void onSourceRefreshStageChanged(boolean deepMode) {
        if (!refreshingLink) {
            return;
        }
        if (refreshingDeep != deepMode) {
            refreshingDeep = deepMode;
            if (!scrubbing) {
                updateMessage();
            }
        }
    }

    void onSourceRefreshFailed() {
        refreshingLink = false;
        refreshingDeep = false;
        refreshFailed = true;
        updateControls();
        playbackChanged.run();
    }

    private void beginSourceRefresh(boolean manualRetry) {
        refreshingLink = true;
        refreshingDeep = false;
        refreshFailed = false;
        if (player != null) {
            long currentPos = player.getCurrentPosition();
            if (currentPos > 0) {
                position = currentPos;
            }
            resumeAfterRefresh = manualRetry || playWhenStarted || player.getPlayWhenReady();
        } else {
            resumeAfterRefresh = manualRetry || playWhenStarted;
        }
        updateControls();
        if (pendingSeedResolve) {
            stageCallbacks.onRequestSeedResolve(this, source, seedMatchHint, manualRetry);
            return;
        }
        Set<String> excluded = manualRetry
                ? Collections.unmodifiableSet(new LinkedHashSet<>(failedStreamUrls))
                : Collections.emptySet();
        stageCallbacks.onRequestSourceRefresh(this, source, manualRetry, excluded);
    }

    private boolean isRefreshableError(PlaybackException error) {
        if (error == null || source == null || !source.canRefreshFromPage()) {
            return false;
        }
        return switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                 PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                 PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                 PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                 PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                 PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                 PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                 PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                 PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                 PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> true;
            default -> false;
        };
    }

    void setPlaying(boolean play) {
        playWhenStarted = play;
        if (refreshingLink) {
            resumeAfterRefresh = play;
            return;
        }
        if (pendingSeedResolve) {
            if (play) {
                beginSourceRefresh(true);
            }
            return;
        }
        if (player == null) {
            return;
        }
        if (play && player.getPlayerError() != null) {
            if (isRefreshableError(player.getPlayerError())) {
                beginSourceRefresh(true);
                return;
            }
            player.prepare();
        }
        if (play && player.getPlaybackState() == Player.STATE_ENDED) {
            player.seekTo(0);
        }
        applyPlayRequest(play);
        updateControls();
    }

    boolean keepsScreenAwake() {
        if (!isPlayRequested()) {
            return false;
        }
        return player.getPlaybackState() == Player.STATE_BUFFERING || player.isPlaying();
    }

    boolean wantsAudio() {
        return isAudible() && isPlayRequested() && player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_AUDIO);
    }

    void setAudioFocus(float volume, boolean suspended) {
        boolean suspensionChanged = focusSuspended != suspended;
        focusVolume = volume;
        focusSuspended = suspended;
        if (player != null && isAudible()) {
            applyVolume();
            if (suspensionChanged) {
                applyPlayRequest(isPlayRequested());
            }
        }
    }

    private void setAudible(boolean enabled) {
        if (audible != enabled) {
            audible = enabled;
            refreshAudio();
        }
    }

    private void refreshAudio() {
        if (player != null) {
            applyAudio();
            applyPlayRequest(isPlayRequested());
            playbackChanged.run();
        }
        updateAudioButton();
    }

    private void setVolumeLevel(int level) {
        if (level == 0) {
            setAudible(false);
            return;
        }
        volumePercent = level;
        if (!audible) {
            setAudible(true);
        } else {
            if (player != null) {
                applyVolume();
            }
            audioButton.setStateDescription(volumeText());
        }
    }

    Bundle save(int stageWidth, int stageHeight) {
        captureRatios(stageWidth, stageHeight);
        Bundle state = source.toBundle();
        state.putLong("position", player == null ? position : player.getCurrentPosition());
        state.putBoolean("play", player == null ? playWhenStarted : isPlayRequested());
        state.putBoolean("audible", audible);
        state.putInt("volume", volumePercent);
        state.putFloat("aspectRatio", aspectRatio);
        state.putBoolean("aspectResolved", aspectResolved);
        state.putBoolean("userAdjusted", userAdjusted);
        state.putBoolean("hasSavedRatios", hasSavedRatios);
        if (hasSavedRatios) {
            state.putFloat("xRatio", savedXRatio);
            state.putFloat("yRatio", savedYRatio);
            state.putFloat("widthRatio", savedWidthRatio);
            if (savedHeightRatio > 0) state.putFloat("heightRatio", savedHeightRatio);
        }
        state.putString("scaleMode", videoTransform.scaleMode().name());
        state.putInt("rotationDegrees", videoTransform.rotationDegrees());
        state.putBoolean("mirrored", videoTransform.mirrored());
        return state;
    }

    boolean isPendingSeedResolve() {
        return pendingSeedResolve;
    }

    String getSeedMatchHint() {
        return seedMatchHint;
    }

    void restoreSeed(CanvasSeed.Window window) {
        pendingSeedResolve = window.source().isPageOnly();
        seedMatchHint = window.source().matchHint();
        Bundle state = new Bundle();
        state.putBoolean("hasSavedRatios", true);
        state.putBoolean("userAdjusted", true);
        state.putBoolean("aspectResolved", true);
        state.putFloat("xRatio", window.xRatio());
        state.putFloat("yRatio", window.yRatio());
        state.putFloat("widthRatio", window.widthRatio());
        state.putFloat("heightRatio", window.heightRatio());
        state.putFloat("aspectRatio", window.aspectRatio());
        state.putString("scaleMode", window.transform().scaleMode().name());
        state.putInt("rotationDegrees", window.transform().rotationDegrees());
        state.putBoolean("mirrored", window.transform().mirrored());
        CanvasSeed.Playback playback = window.playback();
        if (playback != null) {
            state.putLong("position", playback.position());
            state.putBoolean("audible", playback.audible());
            state.putInt("volume", playback.volume());
        }
        restore(state, true);
    }

    void restore(Bundle state, boolean wasAudible) {
        position = state.getLong("position");
        playWhenStarted = state.getBoolean("play");
        volumePercent = Math.max(1, Math.min(state.getInt("volume", MAX_VOLUME), MAX_VOLUME));
        setAudible(state.getBoolean("audible", wasAudible));
        audioButton.setStateDescription(volumeText());
        float savedAspect = state.getFloat("aspectRatio", DEFAULT_ASPECT_RATIO);
        if (savedAspect >= MIN_ASPECT_RATIO && savedAspect <= MAX_ASPECT_RATIO) {
            aspectRatio = savedAspect;
        }
        aspectResolved = state.getBoolean("aspectResolved", false);
        userAdjusted = state.getBoolean("userAdjusted", false);
        hasSavedRatios = state.getBoolean("hasSavedRatios", false);
        if (hasSavedRatios) {
            savedXRatio = state.getFloat("xRatio", 0f);
            savedYRatio = state.getFloat("yRatio", 0f);
            savedWidthRatio = state.getFloat("widthRatio", 0.5f);
            savedHeightRatio = state.getFloat("heightRatio", 0f);
        }
        VideoTransform.ScaleMode savedScale = VideoTransform.ScaleMode.fromName(state.getString("scaleMode"));
        int savedRotation = state.getInt("rotationDegrees", 0);
        boolean savedMirrored = state.getBoolean("mirrored", false);
        videoTransform = new VideoTransform(savedScale, savedRotation, savedMirrored);
        updateToolsButtonState();
        applyVideoTransform();
    }

    void updateProgress() {
        if (!isControlsVisible()) {
            return;
        }
        long duration = player == null ? 0 : player.getDuration();
        boolean canSeek = duration > 0 && player.isCurrentMediaItemSeekable()
                && player.getPlayerError() == null;
        progress.setEnabled(canSeek);
        if (!canSeek) {
            progress.setProgress(0);
            progress.setStateDescription(null);
            timeLabel.setVisibility(View.GONE);
            return;
        }
        long shownPosition = scrubbing ? progressPosition(duration) : player.getCurrentPosition();
        if (!scrubbing) {
            progress.setProgress((int) Math.round(shownPosition * (double) SEEK_STEPS / duration));
        }
        String time = context.getString(R.string.time_progress, formatTime(shownPosition), formatTime(duration));
        if (!TextUtils.equals(progress.getStateDescription(), time)) {
            progress.setStateDescription(time);
        }
        if (wideEnoughForTime) {
            if (!TextUtils.equals(timeLabel.getText(), time)) {
                timeLabel.setText(time);
            }
            timeLabel.setVisibility(View.VISIBLE);
        } else {
            timeLabel.setVisibility(View.GONE);
        }
        if (scrubbing) {
            setMessage(time);
        }
    }

    boolean isPlayRequested() {
        return player != null && (player.getPlayWhenReady() || pausedForFocus)
                && player.getPlaybackState() != Player.STATE_ENDED && player.getPlayerError() == null;
    }

    private void applyPlayRequest(boolean play) {
        pausedForFocus = play && isAudible() && focusSuspended;
        player.setPlayWhenReady(play && !pausedForFocus);
    }

    private void applyAudio() {
        applyVolume();
        player.setHandleAudioBecomingNoisy(isAudible());
        applyTrackSelectionParameters();
    }

    private void applyTrackSelectionParameters() {
        if (player == null) {
            return;
        }
        int paneW = Math.max(view.getWidth(), Math.round(width));
        int paneH = Math.max(view.getHeight(), Math.round(height()));
        PlaybackProfile.VideoQualityCap cap = PlaybackProfile.videoCapFor(
                activePaneCount, paneW, paneH, maximized);
        boolean audioDisabled = !isAudible();
        if (cap.equals(appliedVideoCap) && appliedAudioDisabled != null && appliedAudioDisabled == audioDisabled) {
            return;
        }
        appliedVideoCap = cap;
        appliedAudioDisabled = audioDisabled;
        TrackSelectionParameters.Builder builder = player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, audioDisabled);
        if (cap.isUnlimited()) {
            builder.clearVideoSizeConstraints()
                    .setMaxVideoBitrate(Integer.MAX_VALUE);
        } else {
            builder.setMaxVideoSize(cap.maxWidth(), cap.maxHeight())
                    .setMaxVideoBitrate(cap.maxBitrate());
        }
        player.setTrackSelectionParameters(builder.build());
    }

    private void applyVolume() {
        player.setVolume(isAudible() ? focusVolume * volumePercent / MAX_VOLUME : 0f);
    }

    private void updateAudioButton() {
        updateAudioIcon(audioButton);
        toolsButton.setContentDescription(context.getString(R.string.pt_tools_for, source.title));
        audioButton.setContentDescription(context.getString(R.string.pt_volume_action, source.title));
        audioButton.setBackground(tools != null && tools.isSolo(this)
                ? shape(context, ACCENT_SOFT, 18, 0) : normalAudioBackground);
        audioButton.setStateDescription(volumeText());
    }

    private String volumeText() {
        return context.getString(R.string.volume_percent, isAudible() ? volumePercent : 0);
    }

    private void updateAudioIcon(ImageButton button) {
        button.setImageDrawable(new ControlIcon(context, isAudible() ? Symbol.SOUND : Symbol.MUTE,
                isAudible() ? ACCENT : SECONDARY));
    }

    private void updateControls() {
        Symbol symbol = Symbol.PLAY;
        int label = R.string.play_video;
        if (isPlayRequested()) {
            symbol = Symbol.PAUSE;
            label = R.string.pause_video;
        } else if (player != null && player.getPlayerError() != null) {
            symbol = Symbol.RETRY;
            label = R.string.retry_video;
        }
        if (symbol != playbackIcon) {
            playbackIcon = symbol;
            playButton.setImageDrawable(new ControlIcon(context, symbol, ACCENT));
            playButton.setContentDescription(context.getString(label, source.title));
        }
        updateProgress();
        if (!scrubbing) {
            updateMessage();
        }
    }

    private void updateMessage() {
        int label = 0;
        boolean showRecoveryActions = false;
        if (refreshingLink) {
            if (pendingSeedResolve) {
                label = refreshingDeep ? R.string.canvas_seed_resolving_deep : R.string.canvas_seed_resolving;
            } else {
                label = refreshingDeep ? R.string.refreshing_expired_link_deep : R.string.refreshing_expired_link;
            }
        } else if (pendingSeedResolve && refreshFailed) {
            label = R.string.canvas_seed_resolve_failed;
            showRecoveryActions = true;
        } else if (player != null) {
            PlaybackException error = player.getPlayerError();
            if (error != null) {
                boolean canRecover = source != null && source.canRefreshFromPage() && isRefreshableError(error);
                showRecoveryActions = canRecover;
                if (refreshFailed && canRecover) {
                    label = R.string.link_refresh_failed;
                } else {
                    label = switch (error.errorCode) {
                        case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                             PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                             PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> R.string.cannot_read;
                        case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                             PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> R.string.cannot_network;
                        case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                             PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                             PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> R.string.cannot_http_denied;
                        case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                             PlaybackException.ERROR_CODE_DECODING_FAILED,
                             PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                             PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> R.string.cannot_decode;
                        default -> R.string.playback_failed;
                    };
                }
            } else if (player.getPlaybackState() == Player.STATE_BUFFERING) {
                label = R.string.buffering;
            }
        }
        setMessage(label == 0 ? null : context.getString(label), showRecoveryActions);
    }

    private void setMessage(String text) {
        setMessage(text, false);
    }

    private void setMessage(String text, boolean showRecoveryActions) {
        message.setText(text);
        messageActionsRow.setVisibility(text != null && showRecoveryActions ? View.VISIBLE : View.GONE);
        messageBox.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private void seekToProgress() {
        if (player != null && progress.isEnabled()) {
            long target = progressPosition(player.getDuration());
            if (tools != null) tools.seek(this, target);
            else seekToMs(target);
        }
    }

    private long progressPosition(long duration) {
        return Math.round(duration * (progress.getProgress() / (double) SEEK_STEPS));
    }

    private String formatTime(long milliseconds) {
        long seconds = milliseconds / 1000;
        long hours = seconds / 3600;
        return hours > 0
                ? context.getString(R.string.time_hours, hours, (seconds / 60) % 60, seconds % 60)
                : context.getString(R.string.time_minutes, seconds / 60, seconds % 60);
    }
}
