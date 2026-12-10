package com.local.multivideo;

import static com.local.multivideo.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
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
public final class MainActivity extends Activity implements VideoPane.StageCallbacks {
    private static final int CAPACITY = 4;
    private static final int PICK_VIDEOS = 1;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String SHOW_TOOLBAR = "show_toolbar";
    private static final String SHOW_CONTROLS = "show_controls";
    private static final String SHOW_TITLES = "show_titles";
    private static final String SNAP_TO_EDGES = "snap_to_edges";
    private static final String ALWAYS_SHOW_RESIZE = "always_show_resize";

    private final List<VideoPane> panes = new ArrayList<>(CAPACITY);
    private final int[] stageScreenLocation = new int[2];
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

    private FrameLayout root;
    private FrameLayout stage;
    private SnapGuideView snapGuide;
    private LinearLayout empty;
    private LinearLayout floatingToolbar;
    private Button add;
    private ImageButton displayButton;
    private ImageButton revealPill;
    private SharedPreferences displayPreferences;
    private PopupWindow displayMenu;
    private boolean showToolbar;
    private boolean showControls;
    private boolean showTitles;
    private boolean snapToEdges;
    private boolean alwaysShowResize;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean audioFocusRequested;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean started;
    private boolean landscape;
    private boolean compact;

    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private int safeBottom;
    private int toolbarHeight;
    private int revealPillSize;
    private boolean revealPillDragged;
    private int stageWidth;
    private int stageHeight;
    private float dragRawX;
    private float dragRawY;
    private float pinchRawX;
    private float pinchRawY;
    private float pinchRawW;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowManager.LayoutParams winParams = getWindow().getAttributes();
        winParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(winParams);
        getWindow().setDecorFitsSystemWindows(false);

        displayPreferences = getSharedPreferences("display", MODE_PRIVATE);
        showToolbar = displayPreferences.getBoolean(SHOW_TOOLBAR, true);
        showControls = displayPreferences.getBoolean(SHOW_CONTROLS, true);
        showTitles = displayPreferences.getBoolean(SHOW_TITLES, true);
        snapToEdges = displayPreferences.getBoolean(SNAP_TO_EDGES, true);
        alwaysShowResize = displayPreferences.getBoolean(ALWAYS_SHOW_RESIZE, false);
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
        buildScreen();
        if (state != null) {
            restorePanes(state);
        }
        updateStageChrome();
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
        applyImmersiveSystemBars();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveSystemBars();
        }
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
            saved.add(pane.save(stageWidth, stageHeight));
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
                stage.addView(pane.view);
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildScreen() {
        int gap = dp(this, compact ? 8 : 12);
        int actionHeight = dp(this, compact ? 40 : 46);
        toolbarHeight = dp(this, compact ? 40 : 44);
        revealPillSize = dp(this, 38);

        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            safeLeft = safe.left;
            safeTop = safe.top;
            safeRight = safe.right;
            safeBottom = safe.bottom;
            updateChromeInsets();
            return insets;
        });

        stage = new FrameLayout(this);
        stage.setClipChildren(true);
        stage.setOnClickListener(view -> {
            if (!panes.isEmpty()) {
                setToolbarVisible(!showToolbar);
            }
        });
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
                if (!revealPillDragged) {
                    positionRevealPillDefault();
                } else {
                    clampRevealPill();
                }
                stage.post(this::syncStageLayout);
            }
        });
        root.addView(stage, new FrameLayout.LayoutParams(MATCH, MATCH));

        snapGuide = new SnapGuideView(this);
        root.addView(snapGuide, new FrameLayout.LayoutParams(MATCH, MATCH));

        empty = createEmptyState(actionHeight, gap);
        root.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));

        floatingToolbar = buildFloatingToolbar();
        FrameLayout.LayoutParams toolbarLayout = new FrameLayout.LayoutParams(
                WRAP, toolbarHeight, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        root.addView(floatingToolbar, toolbarLayout);

        revealPill = buildRevealPill();
        root.addView(revealPill, new FrameLayout.LayoutParams(revealPillSize, revealPillSize));

        setContentView(root);
        root.requestApplyInsets();
    }

    private LinearLayout buildFloatingToolbar() {
        LinearLayout bar = row(this);
        bar.setBackground(shape(this, PANEL_TRANSLUCENT, 22, BORDER));
        bar.setElevation(dp(this, 8));
        bar.setPadding(dp(this, 6), dp(this, 4), dp(this, 6), dp(this, 4));

        int btnSize = dp(this, compact ? 32 : 36);
        int pillBtnHeight = dp(this, compact ? 30 : 34);

        add = button(this, R.string.add_videos, true);
        add.setPadding(dp(this, 12), 0, dp(this, 12), 0);
        add.setOnClickListener(view -> openVideoPicker());
        bar.addView(add, new LinearLayout.LayoutParams(WRAP, pillBtnHeight));

        View sep = divider(this);
        LinearLayout.LayoutParams sepLayout = new LinearLayout.LayoutParams(dp(this, 1), dp(this, 20));
        sepLayout.setMarginStart(dp(this, 6));
        sepLayout.setMarginEnd(dp(this, 4));
        bar.addView(sep, sepLayout);

        ImageButton playAll = iconButton(this, Symbol.PLAY, FOREGROUND);
        playAll.setContentDescription(getString(R.string.play_all));
        playAll.setTooltipText(getString(R.string.play_all));
        playAll.setOnClickListener(view -> setAllPlaying(true));
        bar.addView(playAll, new LinearLayout.LayoutParams(btnSize, btnSize));

        ImageButton pauseAll = iconButton(this, Symbol.PAUSE, FOREGROUND);
        pauseAll.setContentDescription(getString(R.string.pause_all));
        pauseAll.setTooltipText(getString(R.string.pause_all));
        pauseAll.setOnClickListener(view -> setAllPlaying(false));
        bar.addView(pauseAll, new LinearLayout.LayoutParams(btnSize, btnSize));

        displayButton = iconButton(this, Symbol.SETTINGS, FOREGROUND);
        displayButton.setContentDescription(getString(R.string.display_settings));
        displayButton.setTooltipText(getString(R.string.display_settings));
        displayButton.setOnClickListener(this::showDisplayMenu);
        bar.addView(displayButton, new LinearLayout.LayoutParams(btnSize, btnSize));

        ImageButton hideBar = iconButton(this, Symbol.HIDE_BAR, SECONDARY);
        hideBar.setContentDescription(getString(R.string.hide_toolbar));
        hideBar.setTooltipText(getString(R.string.hide_toolbar));
        hideBar.setOnClickListener(view -> setToolbarVisible(false));
        bar.addView(hideBar, new LinearLayout.LayoutParams(btnSize, btnSize));

        return bar;
    }

    @SuppressLint("ClickableViewAccessibility")
    private ImageButton buildRevealPill() {
        ImageButton pill = iconButton(this, Symbol.SHOW_BAR, FOREGROUND);
        pill.setBackground(shape(this, 0x88161f22, 19, 0x773d4f54));
        pill.setElevation(dp(this, 6));
        pill.setAlpha(0.65f);
        pill.setContentDescription(getString(R.string.reveal_toolbar));
        pill.setTooltipText(getString(R.string.reveal_toolbar));

        int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final float[] dragState = new float[4]; // downRawX, downRawY, startTransX, startTransY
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
        int margin = dp(this, 12);
        float x = Math.max(0f, stageWidth - revealPillSize - Math.max(margin, safeRight + dp(this, 6)));
        float y = Math.max(margin, safeTop + dp(this, 8));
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

    private void updateChromeInsets() {
        int padH = dp(this, 18);
        int padV = dp(this, 16);
        empty.setPadding(safeLeft + padH, safeTop + padV, safeRight + padH, safeBottom + padV);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatingToolbar.getLayoutParams();
        int topMargin = safeTop + dp(this, 8);
        if (lp.topMargin != topMargin) {
            lp.topMargin = topMargin;
            floatingToolbar.setLayoutParams(lp);
        }
        if (!revealPillDragged && stageWidth > 0 && stageHeight > 0) {
            positionRevealPillDefault();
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

    private void applyImmersiveSystemBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) {
            return;
        }
        controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        boolean immersive = !panes.isEmpty() && !showToolbar;
        if (immersive) {
            controller.hide(WindowInsets.Type.systemBars());
        } else {
            controller.show(WindowInsets.Type.systemBars());
        }
    }

    private void showDisplayMenu(View anchor) {
        LinearLayout panel = column(this);
        panel.setPadding(dp(this, 14), dp(this, 10), dp(this, 14), dp(this, 12));

        TextView displayHeader = text(this, 11, SECONDARY);
        displayHeader.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        displayHeader.setText(R.string.section_display);
        LinearLayout.LayoutParams sectionLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
        sectionLayout.bottomMargin = dp(this, 4);
        panel.addView(displayHeader, sectionLayout);

        int switchHeight = dp(this, 42);
        Switch toolbarSwitch = styledSwitch(this, R.string.show_toolbar, showToolbar);
        panel.addView(toolbarSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch controlsSwitch = styledSwitch(this, R.string.show_controls, showControls);
        panel.addView(controlsSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch titlesSwitch = styledSwitch(this, R.string.show_titles, showTitles);
        panel.addView(titlesSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch snapSwitch = styledSwitch(this, R.string.snap_to_edges, snapToEdges);
        panel.addView(snapSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

        Switch resizeSwitch = styledSwitch(this, R.string.always_show_resize, alwaysShowResize);
        panel.addView(resizeSwitch, new LinearLayout.LayoutParams(MATCH, switchHeight));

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

        if (!panes.isEmpty()) {
            View line = divider(this);
            LinearLayout.LayoutParams divLayout = new LinearLayout.LayoutParams(MATCH, dp(this, 1));
            divLayout.topMargin = dp(this, 6);
            divLayout.bottomMargin = dp(this, 8);
            panel.addView(line, divLayout);

            TextView actionsHeader = text(this, 11, SECONDARY);
            actionsHeader.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            actionsHeader.setText(R.string.section_actions);
            LinearLayout.LayoutParams actHeaderLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            actHeaderLayout.bottomMargin = dp(this, 6);
            panel.addView(actionsHeader, actHeaderLayout);

            boolean anyAudible = panes.stream().anyMatch(VideoPane::isAudible);
            Button muteToggle = button(this, anyAudible ? R.string.mute_all : R.string.unmute_all, false);
            muteToggle.setOnClickListener(view -> {
                boolean muteAll = panes.stream().anyMatch(VideoPane::isAudible);
                for (VideoPane pane : panes) {
                    pane.setMutedByGlobal(muteAll);
                }
                if (displayMenu != null) {
                    displayMenu.dismiss();
                }
            });
            LinearLayout.LayoutParams muteLayout = new LinearLayout.LayoutParams(MATCH, dp(this, 36));
            muteLayout.bottomMargin = dp(this, 6);
            panel.addView(muteToggle, muteLayout);

            Button reset = button(this, R.string.reset_layout, false);
            reset.setOnClickListener(view -> {
                if (displayMenu != null) {
                    displayMenu.dismiss();
                }
                arrangeAllInSlots();
            });
            panel.addView(reset, new LinearLayout.LayoutParams(MATCH, dp(this, 36)));
        }

        displayMenu = panelPopup(panel, 236);
        displayMenu.setOnDismissListener(() -> displayMenu = null);
        displayMenu.showAsDropDown(anchor, 0, dp(this, 8), Gravity.END);
    }

    private void applyDisplaySettings(boolean controls, boolean titles, boolean snap, boolean alwaysResize) {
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

    private LinearLayout createEmptyState(int actionHeight, int gap) {
        LinearLayout outer = column(this);
        outer.setGravity(Gravity.CENTER);

        LinearLayout card = column(this);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(this, 24), dp(this, 28), dp(this, 24), dp(this, 28));
        card.setBackground(shape(this, PANEL, 22, BORDER));
        int iconSize = dp(this, compact ? 52 : 76);
        card.addView(logo(), new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView heading = text(this, compact ? 20 : 22, FOREGROUND);
        heading.setText(R.string.empty_title);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        headingLayout.topMargin = gap;
        card.addView(heading, headingLayout);

        TextView detail = text(this, 14, SECONDARY);
        detail.setText(getString(R.string.empty_description, CAPACITY));
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detailLayout = new LinearLayout.LayoutParams(WRAP, WRAP);
        detailLayout.topMargin = dp(this, 6);
        card.addView(detail, detailLayout);

        Button choose = button(this, R.string.choose_videos, true);
        choose.setOnClickListener(view -> openVideoPicker());
        choose.setMinimumWidth(dp(this, 144));
        LinearLayout.LayoutParams chooseLayout = new LinearLayout.LayoutParams(WRAP, actionHeight);
        chooseLayout.topMargin = dp(this, 18);
        card.addView(choose, chooseLayout);

        LinearLayout.LayoutParams cardLayout = new LinearLayout.LayoutParams(
                compact ? WRAP : MATCH, WRAP);
        outer.addView(card, cardLayout);
        return outer;
    }

    private ImageView logo() {
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private void updateStageChrome() {
        boolean hasVideos = !panes.isEmpty();
        empty.setVisibility(hasVideos ? View.GONE : View.VISIBLE);
        stage.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        floatingToolbar.setVisibility(hasVideos && showToolbar ? View.VISIBLE : View.GONE);
        revealPill.setVisibility(hasVideos && !showToolbar ? View.VISIBLE : View.GONE);
        add.setText(getString(R.string.add_count, panes.size(), CAPACITY));
        applyImmersiveSystemBars();
    }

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
        if (allUnplacedFresh) {
            arrangeAllInSlots();
            return;
        }
        for (int index = 0; index < panes.size(); index++) {
            VideoPane pane = panes.get(index);
            if (pane.hasSavedRatios) {
                float targetW = clampWidth(pane.aspectRatio, pane.savedWidthRatio * stageWidth);
                float targetH = targetW / pane.aspectRatio;
                float targetX = clamp(pane.savedXRatio * stageWidth, 0f, Math.max(0f, stageWidth - targetW));
                float targetY = clamp(pane.savedYRatio * stageHeight, 0f, Math.max(0f, stageHeight - targetH));
                pane.hasSavedRatios = false;
                pane.maximized = false;
                pane.applyBounds(targetX, targetY, targetW);
            } else if (!pane.placed) {
                placeAdditionalPane(pane, index);
            } else {
                float targetW = clampWidth(pane.aspectRatio, pane.width);
                float targetH = targetW / pane.aspectRatio;
                float targetX = clamp(pane.x, 0f, Math.max(0f, stageWidth - targetW));
                float targetY = clamp(pane.y, 0f, Math.max(0f, stageHeight - targetH));
                pane.applyBounds(targetX, targetY, targetW);
            }
        }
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
        int columns = slotTotal >= 3 || (landscape && slotTotal == 2) ? 2 : 1;
        int rows = (slotTotal + columns - 1) / columns;
        float gap = dp(this, 4);

        float areaLeft = showToolbar ? safeLeft : 0f;
        float areaRight = showToolbar ? Math.max(areaLeft + 1f, stageWidth - safeRight) : stageWidth;
        float areaTop = showToolbar ? safeTop + toolbarHeight + dp(this, 14) : 0f;
        float areaBottom = showToolbar ? Math.max(areaTop + 1f, stageHeight - safeBottom - dp(this, 4)) : stageHeight;
        float areaW = Math.max(1f, areaRight - areaLeft);
        float areaH = Math.max(1f, areaBottom - areaTop);

        float cellW = Math.max(1f, (areaW - gap * (columns - 1)) / columns);
        float cellH = Math.max(1f, (areaH - gap * (rows - 1)) / rows);

        int row = slotIndex / columns;
        int col = slotIndex % columns;
        int itemsInRow = (row == rows - 1) ? (slotTotal - row * columns) : columns;
        float rowCellW = itemsInRow == 1 ? areaW : cellW;
        float cellX = areaLeft + (itemsInRow == 1 ? 0f : col * (cellW + gap));
        float cellY = areaTop + row * (cellH + gap);

        float fitW = Math.min(rowCellW, cellH * pane.aspectRatio);
        fitW = clampWidth(pane.aspectRatio, fitW);
        float fitH = fitW / pane.aspectRatio;
        float x = clamp(cellX + (rowCellW - fitW) / 2f, 0f, Math.max(0f, stageWidth - fitW));
        float y = clamp(cellY + (cellH - fitH) / 2f, 0f, Math.max(0f, stageHeight - fitH));
        pane.applyBounds(x, y, fitW);
    }

    private void placeAdditionalPane(VideoPane pane, int index) {
        int slot = Math.min(index, CAPACITY - 1);
        pane.slotIndex = slot;
        pane.slotTotal = Math.max(2, panes.size());
        fitPaneIntoSlot(pane, pane.slotIndex, pane.slotTotal);
        stage.bringChildToFront(pane.view);
    }

    private float minPaneWidth(float aspectRatio) {
        float minByWidth = dp(this, 128);
        float minByHeight = dp(this, 80) * aspectRatio;
        float maxW = maxPaneWidth(aspectRatio);
        return Math.min(maxW, Math.max(minByWidth, minByHeight));
    }

    private float maxPaneWidth(float aspectRatio) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return dp(this, 240);
        }
        return Math.max(1f, Math.min(stageWidth, stageHeight * aspectRatio));
    }

    private float clampWidth(float aspectRatio, float width) {
        return clamp(width, minPaneWidth(aspectRatio), maxPaneWidth(aspectRatio));
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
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
        if (pane.maximized) {
            float maxW = maxPaneWidth(aspectRatio);
            float maxH = maxW / aspectRatio;
            pane.applyBounds((stageWidth - maxW) / 2f, (stageHeight - maxH) / 2f, maxW);
            return;
        }
        if (!pane.userAdjusted && pane.slotIndex >= 0 && pane.slotTotal > 0) {
            fitPaneIntoSlot(pane, pane.slotIndex, pane.slotTotal);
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
    public void onDragStart(VideoPane pane) {
        pane.maximized = false;
        pane.userAdjusted = true;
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
            float snapPx = dp(this, 10);
            SnapResult sx = snapPositionX(pane, dragRawX, w, snapPx);
            SnapResult sy = snapPositionY(pane, dragRawY, h, snapPx);
            finalX = sx.value;
            finalY = sy.value;
            guideX = sx.guide;
            guideY = sy.guide;
        }
        snapGuide.setGuides(guideX, guideY);
        pane.applyBounds(clamp(finalX, 0f, maxX), clamp(finalY, 0f, maxY), w);
    }

    @Override
    public void onDragEnd(VideoPane pane) {
        snapGuide.clear();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onPinchStart(VideoPane pane) {
        pane.maximized = false;
        pane.userAdjusted = true;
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

        float ar = pane.aspectRatio;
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
            float snapPx = dp(this, 10);
            if (Math.abs(finalW - maxW) <= snapPx) {
                finalW = maxW;
            }
            float finalH = finalW / ar;
            SnapResult sx = snapPositionX(pane, clamp(finalX, 0f, Math.max(0f, stageWidth - finalW)), finalW, snapPx);
            SnapResult sy = snapPositionY(pane, clamp(finalY, 0f, Math.max(0f, stageHeight - finalH)), finalH, snapPx);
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
                finalW);
    }

    @Override
    public void onPinchEnd(VideoPane pane) {
        snapGuide.clear();
        pane.captureRatios(stageWidth, stageHeight);
    }

    @Override
    public void onCornerResizeStart(VideoPane pane) {
        pane.maximized = false;
        pane.userAdjusted = true;
    }

    @Override
    public void onCornerResizeTo(VideoPane pane, float targetWidth) {
        if (stageWidth <= 0 || stageHeight <= 0) {
            return;
        }
        float ar = pane.aspectRatio;
        float minW = minPaneWidth(ar);
        float maxWAtAnchor = Math.min(stageWidth - pane.x, (stageHeight - pane.y) * ar);
        float effectiveMax = Math.max(minW, Math.min(maxPaneWidth(ar), maxWAtAnchor));
        float width = clamp(targetWidth, minW, effectiveMax);

        float guideX = Float.NaN;
        float guideY = Float.NaN;
        if (snapToEdges) {
            float snapPx = dp(this, 10);
            CornerSnapResult sr = snapCornerResizeWidth(pane, width, minW, effectiveMax, snapPx);
            width = sr.width;
            guideX = sr.guideX;
            guideY = sr.guideY;
        }
        snapGuide.setGuides(guideX, guideY);
        float height = width / ar;
        float clampedX = clamp(pane.x, 0f, Math.max(0f, stageWidth - width));
        float clampedY = clamp(pane.y, 0f, Math.max(0f, stageHeight - height));
        pane.applyBounds(clampedX, clampedY, width);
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
        pane.userAdjusted = true;
        if (!pane.maximized) {
            pane.restoreX = pane.x;
            pane.restoreY = pane.y;
            pane.restoreWidth = pane.width;
            pane.maximized = true;
            float maxW = maxPaneWidth(pane.aspectRatio);
            float maxH = maxW / pane.aspectRatio;
            pane.applyBounds((stageWidth - maxW) / 2f, (stageHeight - maxH) / 2f, maxW);
        } else {
            pane.maximized = false;
            float w = clampWidth(pane.aspectRatio, pane.restoreWidth);
            float h = w / pane.aspectRatio;
            float x = clamp(pane.restoreX, 0f, Math.max(0f, stageWidth - w));
            float y = clamp(pane.restoreY, 0f, Math.max(0f, stageHeight - h));
            pane.applyBounds(x, y, w);
        }
        pane.captureRatios(stageWidth, stageHeight);
    }

    private SnapResult snapPositionX(VideoPane active, float candidateX, float width, float threshold) {
        float bestX = candidateX;
        float bestGuide = Float.NaN;
        float bestDist = threshold + 1f;

        float[] targets = new float[2 + panes.size() * 2];
        int countTargets = 0;
        targets[countTargets++] = 0f;
        targets[countTargets++] = stageWidth;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            targets[countTargets++] = other.x;
            targets[countTargets++] = other.right();
        }

        for (int i = 0; i < countTargets; i++) {
            float target = targets[i];
            float distLeft = Math.abs(candidateX - target);
            if (distLeft < bestDist) {
                bestDist = distLeft;
                bestX = target;
                bestGuide = target;
            }
            float distRight = Math.abs((candidateX + width) - target);
            if (distRight < bestDist) {
                bestDist = distRight;
                bestX = target - width;
                bestGuide = target;
            }
        }
        float centerX = (stageWidth - width) / 2f;
        float distCenter = Math.abs(candidateX - centerX);
        if (distCenter < bestDist) {
            bestX = centerX;
            bestGuide = stageWidth / 2f;
        }
        return new SnapResult(bestX, bestGuide);
    }

    private SnapResult snapPositionY(VideoPane active, float candidateY, float height, float threshold) {
        float bestY = candidateY;
        float bestGuide = Float.NaN;
        float bestDist = threshold + 1f;

        float[] targets = new float[2 + panes.size() * 2];
        int countTargets = 0;
        targets[countTargets++] = 0f;
        targets[countTargets++] = stageHeight;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            targets[countTargets++] = other.y;
            targets[countTargets++] = other.bottom();
        }

        for (int i = 0; i < countTargets; i++) {
            float target = targets[i];
            float distTop = Math.abs(candidateY - target);
            if (distTop < bestDist) {
                bestDist = distTop;
                bestY = target;
                bestGuide = target;
            }
            float distBottom = Math.abs((candidateY + height) - target);
            if (distBottom < bestDist) {
                bestDist = distBottom;
                bestY = target - height;
                bestGuide = target;
            }
        }
        float centerY = (stageHeight - height) / 2f;
        float distCenter = Math.abs(candidateY - centerY);
        if (distCenter < bestDist) {
            bestY = centerY;
            bestGuide = stageHeight / 2f;
        }
        return new SnapResult(bestY, bestGuide);
    }

    private CornerSnapResult snapCornerResizeWidth(VideoPane active, float candidateW,
                                                   float minW, float maxW, float threshold) {
        float ar = active.aspectRatio;
        float bestW = candidateW;
        float bestGuideX = Float.NaN;
        float bestGuideY = Float.NaN;
        float bestDist = threshold + 1f;

        float[] xTargets = new float[1 + panes.size() * 2];
        int xCount = 0;
        xTargets[xCount++] = stageWidth;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            xTargets[xCount++] = other.x;
            xTargets[xCount++] = other.right();
        }
        float candidateRight = active.x + candidateW;
        for (int i = 0; i < xCount; i++) {
            float dist = Math.abs(candidateRight - xTargets[i]);
            float snappedW = xTargets[i] - active.x;
            if (dist < bestDist && snappedW >= minW && snappedW <= maxW) {
                bestDist = dist;
                bestW = snappedW;
                bestGuideX = xTargets[i];
                bestGuideY = Float.NaN;
            }
        }

        float[] yTargets = new float[1 + panes.size() * 2];
        int yCount = 0;
        yTargets[yCount++] = stageHeight;
        for (VideoPane other : panes) {
            if (other == active || !other.placed) {
                continue;
            }
            yTargets[yCount++] = other.y;
            yTargets[yCount++] = other.bottom();
        }
        float candidateBottom = active.y + candidateW / ar;
        for (int i = 0; i < yCount; i++) {
            float dist = Math.abs(candidateBottom - yTargets[i]);
            float snappedW = (yTargets[i] - active.y) * ar;
            if (dist < bestDist && snappedW >= minW && snappedW <= maxW) {
                bestDist = dist;
                bestW = snappedW;
                bestGuideX = Float.NaN;
                bestGuideY = yTargets[i];
            }
        }

        return new CornerSnapResult(bestW, bestGuideX, bestGuideY);
    }

    private static final class SnapResult {
        final float value;
        final float guide;

        SnapResult(float value, float guide) {
            this.value = value;
            this.guide = guide;
        }
    }

    private static final class CornerSnapResult {
        final float width;
        final float guideX;
        final float guideY;

        CornerSnapResult(float width, float guideX, float guideY) {
            this.width = width;
            this.guideX = guideX;
            this.guideY = guideY;
        }
    }

    private static final class SnapGuideView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float guideX = Float.NaN;
        private float guideY = Float.NaN;

        SnapGuideView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setColor(0xd8bef486);
            paint.setStrokeWidth(Math.max(1f, dp(context, 1)));
        }

        void setGuides(float x, float y) {
            if (Float.compare(guideX, x) != 0 || Float.compare(guideY, y) != 0) {
                guideX = x;
                guideY = y;
                invalidate();
            }
        }

        void clear() {
            setGuides(Float.NaN, Float.NaN);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!Float.isNaN(guideX)) {
                float drawX = clamp(guideX, paint.getStrokeWidth() / 2f, getWidth() - paint.getStrokeWidth() / 2f);
                canvas.drawLine(drawX, 0f, drawX, getHeight(), paint);
            }
            if (!Float.isNaN(guideY)) {
                float drawY = clamp(guideY, paint.getStrokeWidth() / 2f, getHeight() - paint.getStrokeWidth() / 2f);
                canvas.drawLine(0f, drawY, getWidth(), drawY, paint);
            }
        }
    }

    // ---- Video picker & playback management ----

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
            VideoPane pane = createPane(uri, displayName(uri));
            panes.add(pane);
            stage.addView(pane.view);
        }
        if (panes.size() > originalSize) {
            updateStageChrome();
            if (stageWidth > 0 && stageHeight > 0) {
                if (originalSize == 0) {
                    arrangeAllInSlots();
                } else {
                    for (int index = originalSize; index < panes.size(); index++) {
                        placeAdditionalPane(panes.get(index), index);
                    }
                }
            }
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
        VideoPane pane = new VideoPane(this, uri, name, compact,
                showControls, showTitles, alwaysShowResize,
                this::onPlaybackChanged, this::remove, this);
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
        stage.removeView(pane.view);
        updateStageChrome();
        onPlaybackChanged();
    }

    private void updateScreenAwake() {
        root.setKeepScreenOn(started && panes.stream().anyMatch(VideoPane::keepsScreenAwake));
    }

    private void toast(int resource, Object... arguments) {
        Toast.makeText(this, getString(resource, arguments), Toast.LENGTH_SHORT).show();
    }
}
