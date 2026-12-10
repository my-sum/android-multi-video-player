package com.local.multivideo;

import static com.local.multivideo.PlayerTheme.*;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.util.UnstableApi;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

@UnstableApi
public final class MainActivity extends Activity {
    private static final int CAPACITY = 4;
    private static final int PICK_VIDEOS = 1;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String SHOW_CONTROLS = "show_controls";
    private static final String SHOW_TITLES = "show_titles";

    private final List<VideoPane> panes = new ArrayList<>(CAPACITY);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable updateProgress = new Runnable() {
        @Override
        public void run() {
            for (VideoPane pane : panes) {
                pane.updateProgress();
            }
            handler.postDelayed(this, 250);
        }
    };

    private LinearLayout root;
    private LinearLayout grid;
    private LinearLayout empty;
    private LinearLayout footer;
    private TextView count;
    private Button add;
    private SharedPreferences displayPreferences;
    private PopupWindow displayMenu;
    private boolean showControls;
    private boolean showTitles;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean audioFocusRequested;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean started;
    private boolean landscape;
    private boolean compact;
    private boolean wideToolbar;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        displayPreferences = getSharedPreferences("display", MODE_PRIVATE);
        showControls = displayPreferences.getBoolean(SHOW_CONTROLS, true);
        showTitles = displayPreferences.getBoolean(SHOW_TITLES, true);
        audioManager = getSystemService(AudioManager.class);
        // Share one focus request across all of the app's audio tracks.
        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(VideoPane.MEDIA_AUDIO.getPlatformAudioAttributes())
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this::onAudioFocusChanged, handler)
                .build();
        Configuration config = getResources().getConfiguration();
        landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
        compact = config.screenHeightDp < 480;
        wideToolbar = landscape && config.screenWidthDp >= 560;
        buildScreen();
        if (state != null) {
            restorePanes(state);
        }
        renderGrid();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        for (VideoPane pane : panes) {
            pane.start();
        }
        updateScreenAwake();
        handler.post(updateProgress);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAudioFocus();
    }

    @Override
    protected void onStop() {
        started = false;
        handler.removeCallbacks(updateProgress);
        if (displayMenu != null) {
            displayMenu.dismiss();
        }
        for (VideoPane pane : panes) {
            pane.stop();
        }
        abandonAudioFocus();
        root.setKeepScreenOn(false);
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        ArrayList<Bundle> saved = new ArrayList<>(panes.size());
        for (VideoPane pane : panes) {
            saved.add(pane.save());
        }
        state.putParcelableArrayList("panes", saved);
    }

    private void restorePanes(Bundle state) {
        List<Bundle> saved = state.getParcelableArrayList("panes", Bundle.class);
        if (saved == null) {
            return;
        }
        int legacyAudio = state.getInt("audio", -1);
        for (int index = 0; index < saved.size() && panes.size() < CAPACITY; index++) {
            Bundle item = saved.get(index);
            Uri uri = item.getParcelable("uri", Uri.class);
            if (uri != null) {
                VideoPane pane = createPane(uri, item.getString("name", getString(R.string.unknown_video)));
                pane.restore(item, index == legacyAudio);
                panes.add(pane);
            }
        }
    }

    private void buildScreen() {
        int gap = dp(this, compact ? 8 : 12);
        int horizontal = dp(this, compact ? 12 : 14);
        int actionHeight = dp(this, compact ? 38 : 46);
        root = column(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + horizontal, safe.top + gap, safe.right + horizontal, safe.bottom + gap);
            return insets;
        });

        LinearLayout header = row(this);
        int logoSize = dp(this, compact ? 30 : 36);
        LinearLayout.LayoutParams logoLayout = new LinearLayout.LayoutParams(logoSize, logoSize);
        logoLayout.setMarginEnd(dp(this, 10));
        header.addView(logo(), logoLayout);
        TextView title = text(this, 19, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(R.string.app_name);
        title.setAccessibilityHeading(true);
        title.setMaxLines(compact ? 1 : 2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button display = button(this, R.string.display_settings, false);
        display.setOnClickListener(this::showDisplayMenu);
        LinearLayout.LayoutParams displayLayout = new LinearLayout.LayoutParams(WRAP, MATCH);
        displayLayout.setMarginEnd(gap);
        header.addView(display, displayLayout);
        add = button(this, R.string.add_videos, true);
        add.setOnClickListener(view -> openVideoPicker());
        header.addView(add, new LinearLayout.LayoutParams(WRAP, MATCH));
        LinearLayout.LayoutParams headerLayout = new LinearLayout.LayoutParams(MATCH, actionHeight);
        headerLayout.bottomMargin = gap;
        root.addView(header, headerLayout);

        empty = createEmptyState(actionHeight, gap);
        root.addView(empty, new LinearLayout.LayoutParams(MATCH, 0, 1));
        grid = column(this);
        root.addView(grid, new LinearLayout.LayoutParams(MATCH, 0, 1));

        footer = row(this);
        Button playAll = button(this, R.string.play_all, false);
        playAll.setOnClickListener(view -> setAllPlaying(true));
        footer.addView(playAll, new LinearLayout.LayoutParams(0, MATCH, 1));
        Button pauseAll = button(this, R.string.pause_all, false);
        pauseAll.setOnClickListener(view -> setAllPlaying(false));
        LinearLayout.LayoutParams pauseLayout = new LinearLayout.LayoutParams(0, MATCH, 1);
        pauseLayout.setMarginStart(gap);
        footer.addView(pauseAll, pauseLayout);
        count = text(this, 13, SECONDARY);
        count.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams countLayout = new LinearLayout.LayoutParams(dp(this, 46), MATCH);
        countLayout.setMarginStart(gap);
        footer.addView(count, countLayout);
        if (wideToolbar) {
            LinearLayout.LayoutParams toolsLayout = new LinearLayout.LayoutParams(dp(this, 226), MATCH);
            toolsLayout.setMarginStart(gap);
            header.addView(footer, toolsLayout);
        } else {
            LinearLayout.LayoutParams footerLayout = new LinearLayout.LayoutParams(MATCH, actionHeight);
            footerLayout.topMargin = gap;
            root.addView(footer, footerLayout);
        }

        setContentView(root);
        root.requestApplyInsets();
    }

    private void showDisplayMenu(View anchor) {
        LinearLayout panel = column(this);
        panel.setPadding(dp(this, 14), dp(this, 4), dp(this, 14), dp(this, 4));
        Switch controls = new Switch(this);
        controls.setText(R.string.show_controls);
        controls.setChecked(showControls);
        panel.addView(controls, new LinearLayout.LayoutParams(MATCH, dp(this, 48)));
        Switch titles = new Switch(this);
        titles.setText(R.string.show_titles);
        titles.setChecked(showTitles);
        panel.addView(titles, new LinearLayout.LayoutParams(MATCH, dp(this, 48)));
        controls.setOnCheckedChangeListener((button, checked) -> applyDisplaySettings(checked, showTitles));
        titles.setOnCheckedChangeListener((button, checked) -> applyDisplaySettings(showControls, checked));

        displayMenu = panelPopup(panel, 212);
        displayMenu.setOnDismissListener(() -> displayMenu = null);
        displayMenu.showAsDropDown(anchor, 0, dp(this, 6), Gravity.END);
    }

    private void applyDisplaySettings(boolean controls, boolean titles) {
        showControls = controls;
        showTitles = titles;
        displayPreferences.edit().putBoolean(SHOW_CONTROLS, controls).putBoolean(SHOW_TITLES, titles).apply();
        for (VideoPane pane : panes) {
            pane.setDisplaySettings(controls, titles);
        }
    }

    private LinearLayout createEmptyState(int actionHeight, int gap) {
        LinearLayout state = column(this);
        state.setGravity(Gravity.CENTER);
        state.setPadding(dp(this, 18), 0, dp(this, 18), 0);
        state.setBackground(shape(this, PANEL, 20, BORDER));
        int iconSize = dp(this, compact ? 48 : 80);
        state.addView(logo(), new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView heading = text(this, compact ? 20 : 24, FOREGROUND);
        heading.setText(R.string.empty_title);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        headingLayout.topMargin = gap;
        state.addView(heading, headingLayout);

        TextView detail = text(this, 14, SECONDARY);
        detail.setText(getString(R.string.empty_description, CAPACITY));
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detailLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        detailLayout.topMargin = dp(this, 4);
        state.addView(detail, detailLayout);

        Button choose = button(this, R.string.choose_videos, true);
        choose.setOnClickListener(view -> openVideoPicker());
        choose.setMinimumWidth(dp(this, 128));
        LinearLayout.LayoutParams chooseLayout = new LinearLayout.LayoutParams(WRAP, actionHeight);
        chooseLayout.topMargin = gap;
        state.addView(choose, chooseLayout);
        return state;
    }

    private ImageView logo() {
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private void renderGrid() {
        boolean hasVideos = !panes.isEmpty();
        empty.setVisibility(hasVideos ? View.GONE : View.VISIBLE);
        add.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        footer.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        grid.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        count.setText(getString(R.string.pane_count, panes.size(), CAPACITY));

        for (VideoPane pane : panes) {
            if (pane.view.getParent() instanceof ViewGroup parent) {
                parent.removeView(pane.view);
            }
        }
        grid.removeAllViews();
        int columns = panes.size() >= 3 || (landscape && panes.size() == 2) ? 2 : 1;
        int gutter = dp(this, 8);
        for (int first = 0; first < panes.size(); first += columns) {
            LinearLayout lane = row(this);
            LinearLayout.LayoutParams laneLayout = new LinearLayout.LayoutParams(MATCH, 0, 1);
            laneLayout.topMargin = first == 0 ? 0 : gutter;
            grid.addView(lane, laneLayout);
            int end = Math.min(first + columns, panes.size());
            for (int index = first; index < end; index++) {
                LinearLayout.LayoutParams paneLayout = new LinearLayout.LayoutParams(0, MATCH, 1);
                paneLayout.setMarginStart(index == first ? 0 : gutter);
                lane.addView(panes.get(index).view, paneLayout);
            }
        }
    }

    private void openVideoPicker() {
        if (panes.size() == CAPACITY) {
            toast(R.string.capacity_reached, CAPACITY);
            return;
        }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        try {
            startActivityForResult(picker, PICK_VIDEOS);
        } catch (ActivityNotFoundException error) {
            toast(R.string.picker_missing);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_VIDEOS || result != RESULT_OK || data == null) {
            return;
        }
        LinkedHashSet<Uri> selection = new LinkedHashSet<>();
        if (data.getData() != null) {
            selection.add(data.getData());
        }
        ClipData clips = data.getClipData();
        if (clips != null) {
            for (int index = 0; index < clips.getItemCount(); index++) {
                Uri uri = clips.getItemAt(index).getUri();
                if (uri != null) {
                    selection.add(uri);
                }
            }
        }
        addVideos(selection);
    }

    private void addVideos(LinkedHashSet<Uri> selection) {
        int originalSize = panes.size();
        boolean overflow = false;
        for (Uri uri : selection) {
            if (panes.stream().anyMatch(pane -> pane.uri.equals(uri))) {
                continue;
            }
            if (panes.size() == CAPACITY) {
                overflow = true;
                break;
            }
            panes.add(createPane(uri, displayName(uri)));
        }
        if (panes.size() > originalSize) {
            renderGrid();
            if (started) {
                for (int index = originalSize; index < panes.size(); index++) {
                    panes.get(index).start();
                }
            }
        }
        if (overflow) {
            toast(R.string.some_skipped, CAPACITY);
        } else if (!selection.isEmpty() && panes.size() == originalSize) {
            toast(R.string.duplicates_skipped);
        }
    }

    private VideoPane createPane(Uri uri, String name) {
        VideoPane pane = new VideoPane(this, uri, name, compact, compact && wideToolbar,
                showControls, showTitles,
                this::onPlaybackChanged, this::remove);
        pane.setAudioFocus(focusVolume, focusSuspended);
        return pane;
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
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
        return getString(R.string.unknown_video);
    }

    private void setAllPlaying(boolean playing) {
        for (VideoPane pane : panes) {
            pane.setPlaying(playing);
        }
        onPlaybackChanged();
    }

    private void onPlaybackChanged() {
        updateScreenAwake();
        updateAudioFocus();
    }

    private void updateAudioFocus() {
        if (!started || panes.stream().noneMatch(VideoPane::wantsAudio)) {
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
        panes.remove(pane);
        pane.stop();
        renderGrid();
        onPlaybackChanged();
    }

    private void updateScreenAwake() {
        root.setKeepScreenOn(started && panes.stream().anyMatch(VideoPane::keepsScreenAwake));
    }

    private void toast(int resource, Object... arguments) {
        Toast.makeText(this, getString(resource, arguments), Toast.LENGTH_SHORT).show();
    }
}
