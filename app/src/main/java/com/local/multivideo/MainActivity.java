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
import android.widget.FrameLayout;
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
    private static final String SHOW_CONTROLS = "show_controls";
    private static final String SHOW_TITLES = "show_titles";
    private static final String SNAP_TO_EDGES = "snap_to_edges";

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

    private LinearLayout root;
    private FrameLayout stage;
    private LinearLayout empty;
    private LinearLayout footer;
    private TextView count;
    private Button add;
    private SharedPreferences displayPreferences;
    private PopupWindow displayMenu;
    private boolean showControls;
    private boolean showTitles;
    private boolean snapToEdges;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean audioFocusRequested;
    private float focusVolume;
    private boolean focusSuspended;
    private boolean started;
    private boolean landscape;
    private boolean compact;
    private boolean wideToolbar;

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
        displayPreferences = getSharedPreferences("display", MODE_PRIVATE);
        showControls = displayPreferences.getBoolean(SHOW_CONTROLS, true);
        showTitles = displayPreferences.getBoolean(SHOW_TITLES, true);
        snapToEdges = displayPreferences.getBoolean(SNAP_TO_EDGES, true);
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

        stage = new FrameLayout(this);
        stage.setClipChildren(true);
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
                stage.post(this::syncStageLayout);
            }
        });
        root.addView(stage, new LinearLayout.LayoutParams(MATCH, 0, 1));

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
        panel.setPadding(dp(this, 14), dp(this, 6), dp(this, 14), dp(this, 10));

        Switch controls = new Switch(this);
        controls.setText(R.string.show_controls);
        controls.setChecked(showControls);
        panel.addView(controls, new LinearLayout.LayoutParams(MATCH, dp(this, 46)));

        Switch titles = new Switch(this);
        titles.setText(R.string.show_titles);
        titles.setChecked(showTitles);
        panel.addView(titles, new LinearLayout.LayoutParams(MATCH, dp(this, 46)));

        Switch snap = new Switch(this);
        snap.setText(R.string.snap_to_edges);
        snap.setChecked(snapToEdges);
        panel.addView(snap, new LinearLayout.LayoutParams(MATCH, dp(this, 46)));

        controls.setOnCheckedChangeListener((button, checked) -> applyDisplaySettings(checked, showTitles, snapToEdges));
        titles.setOnCheckedChangeListener((button, checked) -> applyDisplaySettings(showControls, checked, snapToEdges));
        snap.setOnCheckedChangeListener((button, checked) -> applyDisplaySettings(showControls, showTitles, checked));

        if (!panes.isEmpty()) {
            Button reset = button(this, R.string.reset_layout, false);
            reset.setOnClickListener(view -> {
                if (displayMenu != null) {
                    displayMenu.dismiss();
                }
                arrangeAllInSlots();
            });
            LinearLayout.LayoutParams resetLayout = new LinearLayout.LayoutParams(MATCH, dp(this, 38));
            resetLayout.topMargin = dp(this, 6);
            panel.addView(reset, resetLayout);
        }

        displayMenu = panelPopup(panel, 224);
        displayMenu.setOnDismissListener(() -> displayMenu = null);
        displayMenu.showAsDropDown(anchor, 0, dp(this, 6), Gravity.END);
    }

    private void applyDisplaySettings(boolean controls, boolean titles, boolean snap) {
        boolean overlayChanged = showControls != controls || showTitles != titles;
        showControls = controls;
        showTitles = titles;
        snapToEdges = snap;
        displayPreferences.edit()
                .putBoolean(SHOW_CONTROLS, controls)
                .putBoolean(SHOW_TITLES, titles)
                .putBoolean(SNAP_TO_EDGES, snap)
                .apply();
        if (overlayChanged) {
            for (VideoPane pane : panes) {
                pane.setDisplaySettings(controls, titles);
            }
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

    private void updateStageChrome() {
        boolean hasVideos = !panes.isEmpty();
        empty.setVisibility(hasVideos ? View.GONE : View.VISIBLE);
        add.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        footer.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        stage.setVisibility(hasVideos ? View.VISIBLE : View.GONE);
        count.setText(getString(R.string.pane_count, panes.size(), CAPACITY));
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
        float gap = dp(this, 6);
        float cellW = Math.max(1f, (stageWidth - gap * (columns - 1)) / columns);
        float cellH = Math.max(1f, (stageHeight - gap * (rows - 1)) / rows);

        int row = slotIndex / columns;
        int col = slotIndex % columns;
        int itemsInRow = (row == rows - 1) ? (slotTotal - row * columns) : columns;
        float rowCellW = itemsInRow == 1 ? stageWidth : cellW;
        float cellX = itemsInRow == 1 ? 0f : col * (cellW + gap);
        float cellY = row * (cellH + gap);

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
        // Keep the center steady while adapting to the true aspect ratio.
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
        if (snapToEdges) {
            float snapPx = dp(this, 10);
            finalX = snapPositionX(pane, dragRawX, w, snapPx);
            finalY = snapPositionY(pane, dragRawY, h, snapPx);
        }
        pane.applyBounds(clamp(finalX, 0f, maxX), clamp(finalY, 0f, maxY), w);
    }

    @Override
    public void onDragEnd(VideoPane pane) {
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
        if (snapToEdges) {
            float snapPx = dp(this, 10);
            if (Math.abs(finalW - maxW) <= snapPx) {
                finalW = maxW;
            }
            float finalH = finalW / ar;
            finalX = snapPositionX(pane, clamp(finalX, 0f, Math.max(0f, stageWidth - finalW)), finalW, snapPx);
            finalY = snapPositionY(pane, clamp(finalY, 0f, Math.max(0f, stageHeight - finalH)), finalH, snapPx);
        }
        float finalH = finalW / ar;
        pane.applyBounds(
                clamp(finalX, 0f, Math.max(0f, stageWidth - finalW)),
                clamp(finalY, 0f, Math.max(0f, stageHeight - finalH)),
                finalW);
    }

    @Override
    public void onPinchEnd(VideoPane pane) {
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

        if (snapToEdges) {
            float snapPx = dp(this, 10);
            width = snapCornerResizeWidth(pane, width, minW, effectiveMax, snapPx);
        }
        float height = width / ar;
        float clampedX = clamp(pane.x, 0f, Math.max(0f, stageWidth - width));
        float clampedY = clamp(pane.y, 0f, Math.max(0f, stageHeight - height));
        pane.applyBounds(clampedX, clampedY, width);
    }

    @Override
    public void onCornerResizeEnd(VideoPane pane) {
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

    private float snapPositionX(VideoPane active, float candidateX, float width, float threshold) {
        float bestX = candidateX;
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
            }
            float distRight = Math.abs((candidateX + width) - target);
            if (distRight < bestDist) {
                bestDist = distRight;
                bestX = target - width;
            }
        }
        float centerX = (stageWidth - width) / 2f;
        float distCenter = Math.abs(candidateX - centerX);
        if (distCenter < bestDist) {
            bestX = centerX;
        }
        return bestX;
    }

    private float snapPositionY(VideoPane active, float candidateY, float height, float threshold) {
        float bestY = candidateY;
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
            }
            float distBottom = Math.abs((candidateY + height) - target);
            if (distBottom < bestDist) {
                bestDist = distBottom;
                bestY = target - height;
            }
        }
        float centerY = (stageHeight - height) / 2f;
        float distCenter = Math.abs(candidateY - centerY);
        if (distCenter < bestDist) {
            bestY = centerY;
        }
        return bestY;
    }

    private float snapCornerResizeWidth(VideoPane active, float candidateW,
                                        float minW, float maxW, float threshold) {
        float ar = active.aspectRatio;
        float bestW = candidateW;
        float bestDist = threshold + 1f;

        // Check right-edge snap targets.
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
            }
        }

        // Check bottom-edge snap targets.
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
            }
        }

        return bestW;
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
                showControls, showTitles,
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
