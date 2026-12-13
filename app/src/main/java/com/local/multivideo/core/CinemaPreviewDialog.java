package com.local.multivideo.core;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import com.local.multivideo.R;
import com.local.multivideo.cache.VideoCacheStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Polished dark-cinema video preview dialog replacing the legacy bare AlertDialog.
 *
 * <p>Supports sound toggle (default muted), interactive seekbar, play/pause, playback speed,
 * prev/next browsing within a list, and quick actions (play now, add to playlist, archive,
 * open source webpage, dismiss).
 */
@OptIn(markerClass = UnstableApi.class)
final class CinemaPreviewDialog {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final int CARD_BG = 0xff131722;
    private static final int CARD_BORDER = 0x1fffffff;
    private static final int TOP_BAR_BG = 0x0affffff;
    private static final int STAGE_BG = 0xff080b10;
    private static final int TEXT_PRIMARY = 0xfff7f9fc;
    private static final int TEXT_SECONDARY = 0xffaeb8cc;
    private static final int TEXT_MUTED = 0xff8f9bb3;
    private static final int PILL_DARK = 0x18ffffff;
    private static final int PILL_STAGE = 0xb50a0d14;
    private static final int PILL_BLUE_BG = 0x382f6bff;
    private static final int PILL_BLUE_TEXT = 0xff8eb4ff;
    private static final int DANGER_BG = 0x24d63b3b;
    private static final int DANGER_BORDER = 0x4ad63b3b;
    private static final int DANGER_TEXT = 0xffff8e8e;
    private static final float[] SPEEDS = {1.0f, 1.5f, 2.0f};
    private static final long PROGRESS_POLL_MS = 250L;

    private final Context context;
    private final List<MediaPreview.PreviewItem> items;
    private final MediaPreview.PreviewCallbacks callbacks;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private ExoPlayer player;
    private PlayerView playerView;

    private TextView sourcePill;
    private TextView counterText;
    private TextView streamBadge;
    private LinearLayout mutePill;
    private ImageView muteIcon;
    private TextView muteLabel;
    private ProgressBar bufferingSpinner;
    private FrameLayout centerPlayBadge;
    private LinearLayout errorOverlay;
    private TextView errorText;
    private ImageButton playPauseBtn;
    private SeekBar scrubber;
    private TextView timeReadout;
    private TextView speedChip;
    private TextView titleView;
    private LinearLayout metaChipsRow;
    private LinearLayout navRow;
    private Button prevBtn;
    private Button nextBtn;
    private Button webBtn;

    private int currentIndex;
    private boolean muted = true;
    private int speedIndex = 0;
    private boolean userSeeking = false;
    private boolean released = false;
    private int currentVideoWidth = 0;
    private int currentVideoHeight = 0;

    private final Runnable pollProgress = new Runnable() {
        @Override
        public void run() {
            if (released || player == null) {
                return;
            }
            updateProgressUi();
            handler.postDelayed(this, PROGRESS_POLL_MS);
        }
    };

    private CinemaPreviewDialog(Context context, List<MediaPreview.PreviewItem> sourceItems,
                                int startIndex, MediaPreview.PreviewCallbacks callbacks) {
        this.context = context;
        this.items = new ArrayList<>();
        if (sourceItems != null) {
            for (MediaPreview.PreviewItem item : sourceItems) {
                if (item != null && item.source != null && item.source.uri != null) {
                    this.items.add(item);
                }
            }
        }
        this.currentIndex = Math.max(0, Math.min(startIndex, Math.max(0, this.items.size() - 1)));
        this.callbacks = callbacks;
    }

    static void show(Context context, List<MediaPreview.PreviewItem> items,
                     int startIndex, MediaPreview.PreviewCallbacks callbacks) {
        if (context == null || items == null || items.isEmpty()) {
            return;
        }
        CinemaPreviewDialog controller = new CinemaPreviewDialog(context, items, startIndex, callbacks);
        if (controller.items.isEmpty()) {
            return;
        }
        controller.launch();
    }

    private void launch() {
        dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        player = new ExoPlayer.Builder(context).build();
        player.setRepeatMode(Player.REPEAT_MODE_ONE);
        player.setVolume(0f);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (released) return;
                bufferingSpinner.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
                if (state == Player.STATE_READY) {
                    errorOverlay.setVisibility(View.GONE);
                    updateMetadataChips();
                    updateProgressUi();
                }
                updatePlayPauseIcons();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (released) return;
                updatePlayPauseIcons();
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (released || videoSize == null) return;
                if (videoSize.width > 0 && videoSize.height > 0) {
                    currentVideoWidth = videoSize.width;
                    currentVideoHeight = videoSize.height;
                    updateStreamBadge();
                    updateMetadataChips();
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (released) return;
                bufferingSpinner.setVisibility(View.GONE);
                errorText.setText(R.string.preview_load_failed);
                errorOverlay.setVisibility(View.VISIBLE);
                updatePlayPauseIcons();
            }
        });

        View content = buildContentView();
        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> release());

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            int maxWidth = Math.min((int) (dm.widthPixels * 0.93f), dp(context, 440));
            lp.width = maxWidth;
            lp.height = WRAP;
            lp.dimAmount = 0.72f;
            window.setAttributes(lp);
        }

        dialog.show();
        bindCurrentItem();
        handler.post(pollProgress);
    }

    private View buildContentView() {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout card = column(context);
        card.setBackground(shape(context, CARD_BG, 22, CARD_BORDER));
        card.setClipToOutline(true);

        card.addView(buildTopBar(), new LinearLayout.LayoutParams(MATCH, WRAP));
        card.addView(buildVideoStage(), new LinearLayout.LayoutParams(MATCH, computeStageHeightPx()));
        card.addView(buildInfoBlock(), new LinearLayout.LayoutParams(MATCH, WRAP));

        navRow = buildNavRow();
        card.addView(navRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        if (callbacks != null) {
            card.addView(buildActionDock(), new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        scroll.addView(card, new FrameLayout.LayoutParams(MATCH, WRAP));
        return scroll;
    }

    private int computeStageHeightPx() {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int cardWidth = Math.min((int) (dm.widthPixels * 0.93f), dp(context, 440));
        int ideal16by10 = Math.round(cardWidth * 10f / 16f);
        int maxAllowed = Math.round(dm.heightPixels * 0.42f);
        return Math.max(dp(context, 180), Math.min(ideal16by10, maxAllowed));
    }

    private LinearLayout buildTopBar() {
        LinearLayout bar = row(context);
        bar.setBackgroundColor(TOP_BAR_BG);
        bar.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));

        sourcePill = text(context, 11, TEXT_SECONDARY);
        sourcePill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        sourcePill.setSingleLine(true);
        sourcePill.setEllipsize(TextUtils.TruncateAt.END);
        sourcePill.setBackground(shape(context, PILL_DARK, 99, 0));
        sourcePill.setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4));
        LinearLayout.LayoutParams srcLp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        srcLp.setMarginEnd(dp(context, 8));
        bar.addView(sourcePill, srcLp);

        counterText = text(context, 11, TEXT_MUTED);
        counterText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        LinearLayout.LayoutParams cntLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        cntLp.setMarginEnd(dp(context, 10));
        bar.addView(counterText, cntLp);

        ImageButton closeBtn = iconButton(context, Symbol.CLOSE, TEXT_PRIMARY);
        closeBtn.setBackground(shape(context, PILL_DARK, 15, 0));
        closeBtn.setContentDescription(context.getString(R.string.overlay_close));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        bar.addView(closeBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));

        return bar;
    }

    private FrameLayout buildVideoStage() {
        FrameLayout stage = new FrameLayout(context);
        stage.setBackgroundColor(STAGE_BG);

        playerView = new PlayerView(context);
        playerView.setUseController(false);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShutterBackgroundColor(STAGE_BG);
        playerView.setPlayer(player);
        stage.addView(playerView, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Tap anywhere on video stage to toggle play/pause
        stage.setOnClickListener(v -> togglePlayPause());

        // Top overlay row: stream badge (left) + mute pill (right)
        LinearLayout topOverlay = row(context);
        topOverlay.setPadding(dp(context, 10), dp(context, 10), dp(context, 10), 0);

        streamBadge = text(context, 10, TEXT_PRIMARY);
        streamBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        streamBadge.setBackground(shape(context, PILL_STAGE, 99, CARD_BORDER));
        streamBadge.setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4));
        topOverlay.addView(streamBadge, new LinearLayout.LayoutParams(WRAP, WRAP));

        View spacer = new View(context);
        topOverlay.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        mutePill = row(context);
        mutePill.setPadding(dp(context, 9), dp(context, 4), dp(context, 10), dp(context, 4));
        muteIcon = new ImageView(context);
        muteIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams miLp = new LinearLayout.LayoutParams(dp(context, 14), dp(context, 14));
        miLp.setMarginEnd(dp(context, 4));
        mutePill.addView(muteIcon, miLp);
        muteLabel = text(context, 11, TEXT_PRIMARY);
        muteLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        mutePill.addView(muteLabel, new LinearLayout.LayoutParams(WRAP, WRAP));
        mutePill.setOnClickListener(v -> toggleMute());
        topOverlay.addView(mutePill, new LinearLayout.LayoutParams(WRAP, WRAP));

        stage.addView(topOverlay, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));

        // Center buffering spinner
        bufferingSpinner = new ProgressBar(context);
        bufferingSpinner.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        FrameLayout.LayoutParams spinLp = new FrameLayout.LayoutParams(dp(context, 36), dp(context, 36), Gravity.CENTER);
        stage.addView(bufferingSpinner, spinLp);

        // Center paused indicator
        centerPlayBadge = new FrameLayout(context);
        centerPlayBadge.setBackground(shape(context, PILL_STAGE, 26, 0x55ffffff));
        ImageView centerPlayIcon = new ImageView(context);
        centerPlayIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        centerPlayIcon.setImageDrawable(new ControlIcon(context, Symbol.PLAY, TEXT_PRIMARY, 22));
        centerPlayBadge.addView(centerPlayIcon, new FrameLayout.LayoutParams(dp(context, 24), dp(context, 24), Gravity.CENTER));
        centerPlayBadge.setVisibility(View.GONE);
        stage.addView(centerPlayBadge, new FrameLayout.LayoutParams(dp(context, 52), dp(context, 52), Gravity.CENTER));

        // Error overlay
        errorOverlay = column(context);
        errorOverlay.setGravity(Gravity.CENTER);
        errorOverlay.setBackgroundColor(0xcc080b10);
        errorOverlay.setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16));
        errorOverlay.setVisibility(View.GONE);

        errorText = text(context, 12, TEXT_SECONDARY);
        errorText.setGravity(Gravity.CENTER);
        errorOverlay.addView(errorText, new LinearLayout.LayoutParams(WRAP, WRAP));

        Button retryBtn = button(context, R.string.retry_task, true);
        retryBtn.setTextSize(12);
        retryBtn.setOnClickListener(v -> loadMediaForCurrentItem());
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(WRAP, dp(context, 32));
        retryLp.topMargin = dp(context, 10);
        errorOverlay.addView(retryBtn, retryLp);
        stage.addView(errorOverlay, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Bottom gradient controls overlay
        LinearLayout bottomControls = row(context);
        bottomControls.setBackground(gradientScrim(false));
        bottomControls.setPadding(dp(context, 8), dp(context, 18), dp(context, 10), dp(context, 8));
        bottomControls.setOnClickListener(v -> {
            // Consume taps on the control bar so they don't pause the video
        });

        playPauseBtn = iconButton(context, Symbol.PAUSE, TEXT_PRIMARY);
        playPauseBtn.setOnClickListener(v -> togglePlayPause());
        bottomControls.addView(playPauseBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));

        scrubber = new SeekBar(context);
        scrubber.setMax(1000);
        styleSeekBar(context, scrubber);
        scrubber.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && player != null) {
                    long duration = player.getDuration();
                    if (duration > 0L) {
                        long pos = (duration * progress) / 1000L;
                        timeReadout.setText(formatTimeRange(pos, duration));
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                userSeeking = false;
                if (player != null) {
                    long duration = player.getDuration();
                    if (duration > 0L) {
                        long target = (duration * seekBar.getProgress()) / 1000L;
                        player.seekTo(target);
                    }
                }
            }
        });
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        seekLp.setMarginEnd(dp(context, 4));
        bottomControls.addView(scrubber, seekLp);

        timeReadout = text(context, 10, TEXT_PRIMARY);
        timeReadout.setText("00:00 / --:--");
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        timeLp.setMarginEnd(dp(context, 6));
        bottomControls.addView(timeReadout, timeLp);

        speedChip = text(context, 10, TEXT_PRIMARY);
        speedChip.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        speedChip.setText("1.0×");
        speedChip.setBackground(shape(context, PILL_DARK, 6, CARD_BORDER));
        speedChip.setPadding(dp(context, 6), dp(context, 3), dp(context, 6), dp(context, 3));
        speedChip.setOnClickListener(v -> cycleSpeed());
        bottomControls.addView(speedChip, new LinearLayout.LayoutParams(WRAP, WRAP));

        stage.addView(bottomControls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM));

        updateMuteUi();
        return stage;
    }

    private LinearLayout buildInfoBlock() {
        LinearLayout info = column(context);
        info.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 10));

        titleView = text(context, 14, TEXT_PRIMARY);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setLineSpacing(dp(context, 2), 1f);
        info.addView(titleView, new LinearLayout.LayoutParams(MATCH, WRAP));

        metaChipsRow = row(context);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        chipLp.topMargin = dp(context, 8);
        info.addView(metaChipsRow, chipLp);

        return info;
    }

    private LinearLayout buildNavRow() {
        LinearLayout row = row(context);
        row.setPadding(dp(context, 14), 0, dp(context, 14), dp(context, 10));

        prevBtn = darkSecondaryButton(context.getString(R.string.preview_prev_video), false);
        prevBtn.setOnClickListener(v -> stepItem(-1));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        pLp.setMarginEnd(dp(context, 8));
        row.addView(prevBtn, pLp);

        nextBtn = darkSecondaryButton(context.getString(R.string.preview_next_video), false);
        nextBtn.setOnClickListener(v -> stepItem(1));
        row.addView(nextBtn, new LinearLayout.LayoutParams(0, dp(context, 34), 1f));

        return row;
    }

    private LinearLayout buildActionDock() {
        LinearLayout dock = column(context);
        dock.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 14));

        View topDivider = new View(context);
        topDivider.setBackgroundColor(0x14ffffff);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
        divLp.bottomMargin = dp(context, 10);
        dock.addView(topDivider, divLp);

        Button playNowBtn = button(context, R.string.preview_play_now, true);
        playNowBtn.setTextSize(13);
        playNowBtn.setBackground(shape(context, ACCENT, 12, 0));
        playNowBtn.setOnClickListener(v -> {
            MediaPreview.PreviewItem item = currentItem();
            if (item != null) {
                dialog.dismiss();
                callbacks.onPlayNow(item);
            }
        });
        dock.addView(playNowBtn, new LinearLayout.LayoutParams(MATCH, dp(context, 40)));

        LinearLayout secRow = row(context);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        secLp.topMargin = dp(context, 8);

        Button queueBtn = darkSecondaryButton(context.getString(R.string.preview_add_queue), false);
        queueBtn.setOnClickListener(v -> {
            MediaPreview.PreviewItem item = currentItem();
            if (item != null) {
                callbacks.onAddToPlaylist(item);
            }
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        b1.setMarginEnd(dp(context, 6));
        secRow.addView(queueBtn, b1);

        Button archiveBtn = darkSecondaryButton(context.getString(R.string.archive_save_to_category), false);
        archiveBtn.setOnClickListener(v -> {
            MediaPreview.PreviewItem item = currentItem();
            if (item != null) {
                callbacks.onArchive(item);
            }
        });
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        b2.setMarginEnd(dp(context, 6));
        secRow.addView(archiveBtn, b2);

        webBtn = darkSecondaryButton(context.getString(R.string.preview_open_web), false);
        webBtn.setOnClickListener(v -> {
            MediaPreview.PreviewItem item = currentItem();
            if (item != null) {
                dialog.dismiss();
                callbacks.onOpenSourcePage(item);
            }
        });
        LinearLayout.LayoutParams b3 = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        b3.setMarginEnd(dp(context, 6));
        secRow.addView(webBtn, b3);

        Button dismissBtn = darkSecondaryButton(context.getString(R.string.preview_dismiss), true);
        dismissBtn.setOnClickListener(v -> handleDismissCurrent());
        secRow.addView(dismissBtn, new LinearLayout.LayoutParams(0, dp(context, 34), 1f));

        dock.addView(secRow, secLp);
        return dock;
    }

    private Button darkSecondaryButton(String label, boolean danger) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextSize(11);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setMinHeight(0);
        btn.setMinWidth(0);
        btn.setMinimumHeight(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(context, 4), 0, dp(context, 4), 0);
        btn.setStateListAnimator(null);
        btn.setTextColor(danger ? DANGER_TEXT : TEXT_PRIMARY);
        btn.setBackground(shape(context, danger ? DANGER_BG : PILL_DARK, 10, danger ? DANGER_BORDER : CARD_BORDER));
        return btn;
    }

    private MediaPreview.PreviewItem currentItem() {
        if (items.isEmpty() || currentIndex < 0 || currentIndex >= items.size()) {
            return null;
        }
        return items.get(currentIndex);
    }

    private void bindCurrentItem() {
        MediaPreview.PreviewItem item = currentItem();
        if (item == null) {
            dialog.dismiss();
            return;
        }

        currentVideoWidth = 0;
        currentVideoHeight = 0;

        String label = !TextUtils.isEmpty(item.sourceLabel)
                ? context.getString(R.string.preview_from_site, item.sourceLabel)
                : item.source.hostSummary();
        if (TextUtils.isEmpty(label)) {
            label = item.source.formatBadge();
        }
        sourcePill.setText(label);

        boolean hasMultiple = items.size() > 1;
        counterText.setVisibility(hasMultiple ? View.VISIBLE : View.GONE);
        if (hasMultiple) {
            counterText.setText(String.format(Locale.ROOT, "%d / %d", currentIndex + 1, items.size()));
        }

        navRow.setVisibility(hasMultiple ? View.VISIBLE : View.GONE);
        prevBtn.setEnabled(currentIndex > 0);
        prevBtn.setAlpha(currentIndex > 0 ? 1f : 0.36f);
        nextBtn.setEnabled(currentIndex < items.size() - 1);
        nextBtn.setAlpha(currentIndex < items.size() - 1 ? 1f : 0.36f);

        titleView.setText(item.source.title);
        if (webBtn != null) {
            boolean hasPageUrl = item.source.pageUrl != null && !item.source.pageUrl.isBlank();
            webBtn.setEnabled(hasPageUrl);
            webBtn.setAlpha(hasPageUrl ? 1f : 0.38f);
        }

        updateStreamBadge();
        updateMetadataChips();
        loadMediaForCurrentItem();
    }

    private void loadMediaForCurrentItem() {
        MediaPreview.PreviewItem item = currentItem();
        if (item == null || player == null) {
            return;
        }
        errorOverlay.setVisibility(View.GONE);
        bufferingSpinner.setVisibility(View.VISIBLE);
        scrubber.setProgress(0);
        timeReadout.setText("00:00 / --:--");

        VideoSource source = item.source;
        Uri localUri = source.isNetwork()
                ? VideoCacheStore.get(context).resolvePlayableUri(source)
                : null;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(source.headers);
        DefaultMediaSourceFactory factory = new DefaultMediaSourceFactory(
                new DefaultDataSource.Factory(context, http));
        MediaItem mediaItem = localUri != null ? source.toLocalMediaItem(localUri) : source.toMediaItem();
        MediaSource mediaSource = factory.createMediaSource(mediaItem);

        player.stop();
        player.setMediaSource(mediaSource);
        player.setPlaybackSpeed(SPEEDS[speedIndex]);
        player.setVolume(muted ? 0f : 1f);
        player.prepare();
        player.play();
        updatePlayPauseIcons();
    }

    private void stepItem(int delta) {
        int target = currentIndex + delta;
        if (target < 0 || target >= items.size()) {
            return;
        }
        currentIndex = target;
        bindCurrentItem();
    }

    private void handleDismissCurrent() {
        MediaPreview.PreviewItem item = currentItem();
        if (item == null || callbacks == null) {
            return;
        }
        if (callbacks.onDismiss(item)) {
            items.remove(currentIndex);
            if (items.isEmpty()) {
                dialog.dismiss();
                return;
            }
            if (currentIndex >= items.size()) {
                currentIndex = items.size() - 1;
            }
            bindCurrentItem();
        }
    }

    private void togglePlayPause() {
        if (player == null) {
            return;
        }
        if (player.isPlaying()) {
            player.pause();
        } else {
            if (player.getPlaybackState() == Player.STATE_IDLE) {
                loadMediaForCurrentItem();
            } else {
                player.play();
            }
        }
        updatePlayPauseIcons();
    }

    private void toggleMute() {
        muted = !muted;
        if (player != null) {
            player.setVolume(muted ? 0f : 1f);
        }
        updateMuteUi();
    }

    private void cycleSpeed() {
        speedIndex = (speedIndex + 1) % SPEEDS.length;
        float speed = SPEEDS[speedIndex];
        if (player != null) {
            player.setPlaybackSpeed(speed);
        }
        speedChip.setText(String.format(Locale.ROOT, "%.1f×", speed));
    }

    private void updateMuteUi() {
        muteIcon.setImageDrawable(new ControlIcon(context, muted ? Symbol.MUTE : Symbol.SOUND, TEXT_PRIMARY, 14));
        muteLabel.setText(muted ? R.string.preview_muted : R.string.preview_sound_on);
        GradientDrawable bg = shape(context, muted ? PILL_STAGE : 0xd92f6bff, 99,
                muted ? CARD_BORDER : 0x669abdff);
        mutePill.setBackground(bg);
    }

    private void updatePlayPauseIcons() {
        if (player == null) {
            return;
        }
        boolean playing = player.isPlaying();
        boolean buffering = player.getPlaybackState() == Player.STATE_BUFFERING;
        boolean hasError = errorOverlay.getVisibility() == View.VISIBLE;
        playPauseBtn.setImageDrawable(new ControlIcon(context,
                playing ? Symbol.PAUSE : Symbol.PLAY, TEXT_PRIMARY, 16));
        centerPlayBadge.setVisibility((!playing && !buffering && !hasError) ? View.VISIBLE : View.GONE);
    }

    private void updateStreamBadge() {
        MediaPreview.PreviewItem item = currentItem();
        if (item == null) return;
        String format = item.source.formatBadge();
        if (currentVideoWidth > 0 && currentVideoHeight > 0) {
            streamBadge.setText(format + " · " + currentVideoWidth + "×" + currentVideoHeight);
        } else {
            streamBadge.setText(format);
        }
    }

    private void updateMetadataChips() {
        MediaPreview.PreviewItem item = currentItem();
        if (item == null) return;
        metaChipsRow.removeAllViews();

        if (!TextUtils.isEmpty(item.tagText)) {
            addDarkChip(item.tagText, PILL_BLUE_BG, PILL_BLUE_TEXT);
        }
        long duration = player != null ? player.getDuration() : 0L;
        if (duration > 0L) {
            addDarkChip(DateUtils.formatElapsedTime(duration / 1000L), PILL_DARK, TEXT_SECONDARY);
        }
        if (item.source.isNetwork() && VideoCacheStore.get(context).isReady(item.source)) {
            addDarkChip(context.getString(R.string.cache_badge_ready), 0x2a1e9e5a, 0xff7ce3a9);
        }
        if (item.showStatusChip) {
            addDarkChip(context.getString(item.played ? R.string.discovery_status_played : R.string.discovery_status_unwatched),
                    PILL_DARK, TEXT_SECONDARY);
        }
    }

    private void addDarkChip(String text, int bg, int fg) {
        TextView chip = text(context, 10, fg);
        chip.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        chip.setText(text);
        chip.setBackground(shape(context, bg, 6, 0));
        chip.setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
        lp.setMarginEnd(dp(context, 6));
        metaChipsRow.addView(chip, lp);
    }

    private void updateProgressUi() {
        if (player == null || userSeeking) {
            return;
        }
        long duration = player.getDuration();
        long pos = Math.max(0L, player.getCurrentPosition());
        if (duration > 0L) {
            int progress = (int) Math.max(0L, Math.min(1000L, (pos * 1000L) / duration));
            scrubber.setEnabled(true);
            scrubber.setProgress(progress);
            timeReadout.setText(formatTimeRange(pos, duration));
        } else {
            scrubber.setEnabled(false);
            scrubber.setProgress(0);
            timeReadout.setText(DateUtils.formatElapsedTime(pos / 1000L));
        }
    }

    private static String formatTimeRange(long posMs, long durationMs) {
        String cur = DateUtils.formatElapsedTime(Math.max(0L, posMs) / 1000L);
        String total = DateUtils.formatElapsedTime(Math.max(0L, durationMs) / 1000L);
        return cur + " / " + total;
    }

    private void release() {
        if (released) {
            return;
        }
        released = true;
        handler.removeCallbacks(pollProgress);
        if (playerView != null) {
            playerView.setPlayer(null);
        }
        if (player != null) {
            player.release();
            player = null;
        }
    }
}
