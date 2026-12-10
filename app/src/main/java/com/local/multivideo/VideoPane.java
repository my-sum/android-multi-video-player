package com.local.multivideo;

import static com.local.multivideo.PlayerTheme.*;

import android.content.Context;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

import java.util.function.Consumer;

@UnstableApi
final class VideoPane {
    private static final int SEEK_STEPS = 1000;
    private static final int MAX_VOLUME = 100;
    private static final int OVERLAY_TIMEOUT_MS = 4000;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    static final AudioAttributes MEDIA_AUDIO = new AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build();

    final Uri uri;
    final LinearLayout view;

    private final Context context;
    private final String name;
    private final Runnable playbackChanged;
    private final int titleHeight;
    private final int controlHeight;
    private final LinearLayout header;
    private final LinearLayout rail;
    private final LinearLayout controls;
    private final FrameLayout picture;
    private final FrameLayout floatingClose;
    private final View pictureTap;
    private final PlayerView surface;
    private final SeekBar progress;
    private final ImageButton playButton;
    private final ImageButton audioButton;
    private final ImageButton closeButton;
    private final TextView message;
    private final Runnable hideOverlay = () -> setOverlayVisible(false);

    private ExoPlayer player;
    private Symbol playbackIcon;
    private long position;
    private boolean playWhenStarted = true;
    private boolean audible = true;
    private int volumePercent = MAX_VOLUME;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean pausedForFocus;
    private boolean scrubbing;
    private boolean showControls;
    private boolean showTitle;
    private boolean overlayVisible;
    private PopupWindow volumePopup;

    VideoPane(Context context, Uri uri, String name, boolean compact, boolean sideControls,
              boolean showControls, boolean showTitle,
              Runnable playbackChanged, Consumer<VideoPane> remove) {
        this.context = context;
        this.uri = uri;
        this.name = name;
        this.playbackChanged = playbackChanged;

        view = column(context);
        view.setBackground(shape(context, PANEL, 14, BORDER));
        view.setClipToOutline(true);
        titleHeight = dp(context, compact ? 32 : 40);
        controlHeight = dp(context, compact ? 38 : 48);

        header = row(context);
        header.setPadding(dp(context, 10), 0, 0, 0);
        TextView title = text(context, 13, FOREGROUND);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setText(name);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        closeButton = iconButton(context, Symbol.CLOSE, SECONDARY);
        closeButton.setContentDescription(context.getString(R.string.remove_video, name));
        closeButton.setOnClickListener(clicked -> remove.accept(this));

        picture = new FrameLayout(context);
        picture.setBackgroundColor(VIDEO);
        surface = (PlayerView) LayoutInflater.from(context).inflate(R.layout.video_surface, picture, false);
        picture.addView(surface);
        pictureTap = new View(context);
        pictureTap.setFocusable(true);
        pictureTap.setOnClickListener(clicked -> setOverlayVisible(!overlayVisible));
        picture.addView(pictureTap, new FrameLayout.LayoutParams(MATCH, MATCH));
        message = text(context, 12, FOREGROUND);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4));
        message.setBackground(shape(context, 0xe6222c2e, 8, 0));
        message.setVisibility(View.GONE);
        FrameLayout.LayoutParams messageLayout = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER);
        messageLayout.setMargins(dp(context, 5), 0, dp(context, 5), 0);
        picture.addView(message, messageLayout);

        floatingClose = new FrameLayout(context);
        floatingClose.setBackground(shape(context, 0xf01c2527, 10, 0));
        FrameLayout.LayoutParams closeLayout = new FrameLayout.LayoutParams(
                controlHeight, controlHeight, Gravity.TOP | Gravity.END);
        closeLayout.topMargin = dp(context, 6);
        closeLayout.setMarginEnd(dp(context, 6));
        picture.addView(floatingClose, closeLayout);

        controls = row(context);
        playButton = iconButton(context, Symbol.PLAY, ACCENT);
        playButton.setOnClickListener(clicked -> {
            setPlaying(!isPlayRequested());
            scheduleOverlayHide();
        });
        controls.addView(playButton);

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

        audioButton = iconButton(context, Symbol.SOUND, ACCENT);
        audioButton.setOnClickListener(clicked -> showVolumePopup());
        controls.addView(audioButton);

        rail = sideControls ? column(context) : null;
        if (sideControls) {
            LinearLayout body = row(context);
            body.addView(picture, new LinearLayout.LayoutParams(0, MATCH, 1));
            body.addView(rail, new LinearLayout.LayoutParams(dp(context, 112), MATCH));
            view.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));
        } else {
            view.addView(picture, new LinearLayout.LayoutParams(MATCH, 0, 1));
        }

        setDisplaySettings(showControls, showTitle);
        updateControls();
        updateAudioButton();
    }

    void setDisplaySettings(boolean showControls, boolean showTitle) {
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        this.showControls = showControls;
        this.showTitle = showTitle;

        detach(header);
        detach(closeButton);
        detach(controls);
        detach(progress);
        boolean dockInRail = rail != null && showControls;
        if (rail != null) {
            rail.setVisibility(dockInRail ? View.VISIBLE : View.GONE);
        }
        LinearLayout titleParent = dockInRail ? rail : view;
        titleParent.addView(header, 0, new LinearLayout.LayoutParams(MATCH, titleHeight));
        header.setVisibility(showTitle ? View.VISIBLE : View.GONE);
        if (showTitle) {
            header.addView(closeButton, new LinearLayout.LayoutParams(
                    dockInRail ? dp(context, 32) : controlHeight, MATCH));
        } else {
            floatingClose.addView(closeButton, new FrameLayout.LayoutParams(MATCH, MATCH));
        }

        playButton.setLayoutParams(controlButtonLayout(dockInRail));
        audioButton.setLayoutParams(controlButtonLayout(dockInRail));
        controls.setBackground(showControls ? null : shape(context, 0xf01c2527, 10, 0));
        if (dockInRail) {
            rail.addView(progress, new LinearLayout.LayoutParams(MATCH, 0, 1));
            rail.addView(controls, new LinearLayout.LayoutParams(MATCH, controlHeight));
        } else {
            controls.addView(progress, 1, new LinearLayout.LayoutParams(0, MATCH, 1));
            if (showControls) {
                view.addView(controls, new LinearLayout.LayoutParams(MATCH, controlHeight));
            } else {
                FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(MATCH, controlHeight, Gravity.BOTTOM);
                int margin = dp(context, 6);
                layout.setMargins(margin, 0, margin, margin);
                picture.addView(controls, layout);
            }
        }
        pictureTap.setVisibility(showControls && showTitle ? View.GONE : View.VISIBLE);
        setOverlayVisible(false);
    }

    private LinearLayout.LayoutParams controlButtonLayout(boolean dockInRail) {
        return dockInRail ? new LinearLayout.LayoutParams(0, MATCH, 1)
                : new LinearLayout.LayoutParams(controlHeight, MATCH);
    }

    private static void detach(View child) {
        if (child.getParent() instanceof ViewGroup parent) {
            parent.removeView(child);
        }
    }

    private void setOverlayVisible(boolean visible) {
        overlayVisible = visible;
        controls.setVisibility(showControls || visible ? View.VISIBLE : View.GONE);
        floatingClose.setVisibility(!showTitle && visible ? View.VISIBLE : View.GONE);
        pictureTap.setContentDescription(context.getString(
                visible ? R.string.dismiss_controls : R.string.reveal_controls, name));
        updateProgress();
        scheduleOverlayHide();
    }

    private void scheduleOverlayHide() {
        view.removeCallbacks(hideOverlay);
        if (overlayVisible && !scrubbing && volumePopup == null) {
            AccessibilityManager accessibility = context.getSystemService(AccessibilityManager.class);
            int timeout = accessibility.getRecommendedTimeoutMillis(OVERLAY_TIMEOUT_MS,
                    AccessibilityManager.FLAG_CONTENT_CONTROLS | AccessibilityManager.FLAG_CONTENT_ICONS);
            view.postDelayed(hideOverlay, timeout);
        }
    }

    private SeekBar slider(int max, int description) {
        SeekBar slider = new SeekBar(context);
        slider.setMax(max);
        slider.setPadding(dp(context, 4), 0, dp(context, 4), 0);
        slider.setProgressTintList(ColorStateList.valueOf(ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(ACCENT));
        slider.setContentDescription(context.getString(description, name));
        return slider;
    }

    private void showVolumePopup() {
        LinearLayout panel = column(context);
        panel.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 4));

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
        panel.addView(adjustment, new LinearLayout.LayoutParams(MATCH, dp(context, 48)));

        Runnable refreshMute = () -> {
            updateAudioIcon(mute);
            mute.setContentDescription(context.getString(audible ? R.string.mute_video : R.string.unmute_video, name));
        };
        refreshMute.run();
        volume.setProgress(audible ? volumePercent : 0);
        percentage.setText(volumeText());
        mute.setOnClickListener(clicked -> {
            setAudible(!audible);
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
                boolean wasAudible = audible;
                setVolumeLevel(level);
                if (wasAudible != audible) {
                    refreshMute.run();
                }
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
        if (player != null) {
            return;
        }
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(context, renderers)
                .setAudioAttributes(MEDIA_AUDIO, false)
                .build();
        applyAudio();
        player.addListener(new Player.Listener() {
            @Override
            public void onEvents(Player source, Player.Events events) {
                updateControls();
                playbackChanged.run();
            }
        });
        surface.setPlayer(player);
        player.setMediaItem(MediaItem.fromUri(uri), position);
        applyPlayRequest(playWhenStarted);
        player.prepare();
        updateControls();
    }

    void stop() {
        if (volumePopup != null) {
            volumePopup.dismiss();
        }
        setOverlayVisible(false);
        if (player == null) {
            return;
        }
        position = player.getCurrentPosition();
        playWhenStarted = isPlayRequested();
        pausedForFocus = false;
        scrubbing = false;
        surface.setPlayer(null);
        ExoPlayer previous = player;
        player = null;
        previous.release();
    }

    void setPlaying(boolean play) {
        playWhenStarted = play;
        if (player == null) {
            return;
        }
        if (play && player.getPlayerError() != null) {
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
        return audible && isPlayRequested() && player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_AUDIO);
    }

    void setAudioFocus(float volume, boolean suspended) {
        boolean suspensionChanged = focusSuspended != suspended;
        focusVolume = volume;
        focusSuspended = suspended;
        if (player != null && audible) {
            applyVolume();
            if (suspensionChanged) {
                applyPlayRequest(isPlayRequested());
            }
        }
    }

    private void setAudible(boolean enabled) {
        if (audible != enabled) {
            audible = enabled;
            if (player != null) {
                applyAudio();
                applyPlayRequest(isPlayRequested());
                playbackChanged.run();
            }
            updateAudioButton();
        }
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

    Bundle save() {
        Bundle state = new Bundle();
        state.putParcelable("uri", uri);
        state.putString("name", name);
        state.putLong("position", player == null ? position : player.getCurrentPosition());
        state.putBoolean("play", player == null ? playWhenStarted : isPlayRequested());
        state.putBoolean("audible", audible);
        state.putInt("volume", volumePercent);
        return state;
    }

    void restore(Bundle state, boolean wasAudible) {
        position = state.getLong("position");
        playWhenStarted = state.getBoolean("play");
        volumePercent = Math.max(1, Math.min(state.getInt("volume", MAX_VOLUME), MAX_VOLUME));
        setAudible(state.getBoolean("audible", wasAudible));
        audioButton.setStateDescription(volumeText());
    }

    void updateProgress() {
        if (!showControls && !overlayVisible) {
            return;
        }
        long duration = player == null ? 0 : player.getDuration();
        boolean canSeek = duration > 0 && player.isCurrentMediaItemSeekable()
                && player.getPlayerError() == null;
        progress.setEnabled(canSeek);
        if (!canSeek) {
            progress.setProgress(0);
            progress.setStateDescription(null);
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
        if (scrubbing) {
            setMessage(time);
        }
    }

    private boolean isPlayRequested() {
        return player != null && (player.getPlayWhenReady() || pausedForFocus)
                && player.getPlaybackState() != Player.STATE_ENDED && player.getPlayerError() == null;
    }

    private void applyPlayRequest(boolean play) {
        pausedForFocus = play && audible && focusSuspended;
        player.setPlayWhenReady(play && !pausedForFocus);
    }

    private void applyAudio() {
        applyVolume();
        player.setHandleAudioBecomingNoisy(audible);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audible).build());
    }

    private void applyVolume() {
        player.setVolume(audible ? focusVolume * volumePercent / MAX_VOLUME : 0f);
    }

    private void updateAudioButton() {
        updateAudioIcon(audioButton);
        audioButton.setContentDescription(context.getString(R.string.volume_video, name));
        audioButton.setStateDescription(volumeText());
    }

    private String volumeText() {
        return context.getString(R.string.volume_percent, audible ? volumePercent : 0);
    }

    private void updateAudioIcon(ImageButton button) {
        button.setImageDrawable(new ControlIcon(context, audible ? Symbol.SOUND : Symbol.MUTE,
                audible ? ACCENT : SECONDARY));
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
            playButton.setContentDescription(context.getString(label, name));
        }
        updateProgress();
        if (!scrubbing) {
            updateMessage();
        }
    }

    private void updateMessage() {
        int label = 0;
        if (player != null) {
            PlaybackException error = player.getPlayerError();
            if (error != null) {
                label = switch (error.errorCode) {
                    case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                         PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                         PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> R.string.cannot_read;
                    case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                         PlaybackException.ERROR_CODE_DECODING_FAILED,
                         PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                         PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> R.string.cannot_decode;
                    default -> R.string.playback_failed;
                };
            } else if (player.getPlaybackState() == Player.STATE_BUFFERING) {
                label = R.string.buffering;
            }
        }
        setMessage(label == 0 ? null : context.getString(label));
    }

    private void setMessage(String text) {
        message.setText(text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private void seekToProgress() {
        if (player != null && progress.isEnabled()) {
            player.seekTo(progressPosition(player.getDuration()));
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
