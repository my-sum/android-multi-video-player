package com.local.multivideo.player;

import static com.local.multivideo.core.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.local.multivideo.R;
import com.local.multivideo.cache.VideoCacheEntry;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.discovery.DiscoveredVideo;
import com.local.multivideo.discovery.DiscoveryEngine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

final class PlaylistSidebarView extends LinearLayout {
    static final int TAB_MANUAL = 0;
    static final int TAB_DISCOVERY = 1;

    private static final int PLAYED_BADGE_BG = 0xffe9f7ef;
    private static final int PLAYED_BADGE_TEXT = 0xff1e9e5a;
    private static final int WAIT_WIFI_BG = 0xfffff5e6;
    private static final int WAIT_WIFI_TEXT = 0xffc97800;
    private static final int DISMISS_BG = 0xfffff0f0;
    private static final int DISMISS_TEXT = 0xffd63b3b;

    interface Callbacks {
        void onItemClick(VideoSource source);
        void onOpenInNewPane(VideoSource source);
        void onRemoveItem(VideoSource source);
        void onArchiveToCategory(VideoSource source);
        void onMoveItem(int fromIndex, int toIndex);
        void onClearPlaylist();
        void onPlayTogether();
        void onBatch(boolean discovered);
        void onOpenWebBrowser();
        void onOpenLocalPicker();
        void onCloseSidebar();

        void onDiscoveredItemClick(DiscoveredVideo item);
        void onOpenDiscoveredInNewPane(DiscoveredVideo item);
        void onPromoteDiscoveredItem(DiscoveredVideo item);
        void onDismissDiscoveredItem(DiscoveredVideo item);
        void onTriggerDiscoveryScan();
        void onOpenDiscoverySettings();
        void onClearDiscoveredList();
    }

    static final class DiscoveryUiState {
        final List<DiscoveredVideo> items;
        final int unwatchedCount;
        final int lowWatermark;
        final boolean hasEnabledSeeds;
        final DiscoveryEngine.RunSnapshot snapshot;

        DiscoveryUiState(List<DiscoveredVideo> items, int unwatchedCount, int lowWatermark,
                         boolean hasEnabledSeeds, DiscoveryEngine.RunSnapshot snapshot) {
            this.items = items == null ? Collections.emptyList() : items;
            this.unwatchedCount = unwatchedCount;
            this.lowWatermark = lowWatermark;
            this.hasEnabledSeeds = hasEnabledSeeds;
            this.snapshot = snapshot;
        }
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Callbacks callbacks;
    private final TextView headerTitle;
    private final ImageButton webBtn;
    private final ImageButton localBtn;
    private final Button tabManualBtn;
    private final Button tabDiscoveryBtn;
    private final LinearLayout targetBanner;
    private final TextView targetHeading;
    private final TextView targetSubtitle;
    private final LinearLayout discoveryStatusBar;
    private final TextView discoveryStatusText;
    private final Button discoveryScanBtn;
    private final ScrollView scrollView;
    private final LinearLayout itemsContainer;
    private final TextView emptyView;
    private final Button clearButton;
    private final Button playTogetherButton;

    private final List<VideoSource> renderedManualItems = new ArrayList<>();
    private final Drawable rowNormalBg;
    private final Drawable rowDraggingBg;

    private int activeTab = TAB_MANUAL;
    private boolean open;
    private int dragStartIndex = -1;
    private int dragCurrentIndex = -1;
    private View draggedView;
    private float dragLastRawY;
    private float dragVisualTop;
    private final int rowMarginBottomPx;

    // Cached latest render inputs so switching tabs re-renders immediately
    private List<VideoSource> latestManualItems = Collections.emptyList();
    private DiscoveryUiState latestDiscoveryState;
    private int latestTargetPaneIndex = -1;
    private String latestTargetPaneTitle;
    private Map<Uri, List<Integer>> latestActivePaneMap = Collections.emptyMap();
    private boolean latestCanAddNewPane;

    PlaylistSidebarView(Context context, Callbacks callbacks) {
        super(context);
        this.callbacks = callbacks;
        setOrientation(VERTICAL);
        setBackgroundColor(0xfaffffff);
        setElevation(dp(context, 14));
        setClickable(true);
        setFocusable(true);
        setVisibility(GONE);

        rowNormalBg = shape(context, SURFACE_SUBTLE, 12, 0);
        rowDraggingBg = shape(context, ACCENT_SOFT, 12, ACCENT);
        rowMarginBottomPx = dp(context, 6);

        // Top header
        LinearLayout header = row(context);
        header.setPadding(dp(context, 12), dp(context, 10), dp(context, 6), dp(context, 6));
        headerTitle = text(context, 15, FOREGROUND);
        headerTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(headerTitle, new LayoutParams(0, WRAP, 1f));

        int btnSize = dp(context, 34);
        webBtn = iconButton(context, Symbol.GLOBE, ACCENT);
        webBtn.setContentDescription(context.getString(R.string.add_web_videos));
        webBtn.setTooltipText(context.getString(R.string.add_web_videos));
        webBtn.setOnClickListener(v -> callbacks.onOpenWebBrowser());
        header.addView(webBtn, new LayoutParams(btnSize, btnSize));

        localBtn = iconButton(context, Symbol.FOLDER, FOREGROUND);
        localBtn.setContentDescription(context.getString(R.string.add_local_videos));
        localBtn.setTooltipText(context.getString(R.string.add_local_videos));
        localBtn.setOnClickListener(v -> callbacks.onOpenLocalPicker());
        header.addView(localBtn, new LayoutParams(btnSize, btnSize));

        ImageButton closeBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        closeBtn.setContentDescription(context.getString(android.R.string.cancel));
        closeBtn.setOnClickListener(v -> callbacks.onCloseSidebar());
        header.addView(closeBtn, new LayoutParams(btnSize, btnSize));
        addView(header, new LayoutParams(MATCH, WRAP));

        // Dual-tab segmented switcher: 待播 | 自动发现
        LinearLayout segWrap = row(context);
        segWrap.setBackground(shape(context, SURFACE_SUBTLE, 12, 0));
        segWrap.setPadding(dp(context, 3), dp(context, 3), dp(context, 3), dp(context, 3));

        tabManualBtn = buildSegmentTab(context, R.string.playlist);
        tabManualBtn.setOnClickListener(v -> switchTab(TAB_MANUAL));
        LayoutParams segLeftLp = new LayoutParams(0, dp(context, 30), 1f);
        segLeftLp.setMarginEnd(dp(context, 3));
        segWrap.addView(tabManualBtn, segLeftLp);

        tabDiscoveryBtn = buildSegmentTab(context, R.string.discovery_settings_title);
        tabDiscoveryBtn.setOnClickListener(v -> switchTab(TAB_DISCOVERY));
        segWrap.addView(tabDiscoveryBtn, new LayoutParams(0, dp(context, 30), 1f));

        LayoutParams segLp = new LayoutParams(MATCH, WRAP);
        segLp.setMargins(dp(context, 10), 0, dp(context, 10), dp(context, 8));
        addView(segWrap, segLp);

        // Target pane banner
        targetBanner = column(context);
        targetBanner.setPadding(dp(context, 10), dp(context, 7), dp(context, 10), dp(context, 7));
        targetHeading = text(context, 12, ACCENT);
        targetHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        targetBanner.addView(targetHeading, new LayoutParams(MATCH, WRAP));

        targetSubtitle = text(context, 11, SECONDARY);
        targetSubtitle.setSingleLine(true);
        targetSubtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LayoutParams subLp = new LayoutParams(MATCH, WRAP);
        subLp.topMargin = dp(context, 2);
        targetBanner.addView(targetSubtitle, subLp);

        LayoutParams bannerLp = new LayoutParams(MATCH, WRAP);
        bannerLp.setMargins(dp(context, 10), 0, dp(context, 10), dp(context, 8));
        addView(targetBanner, bannerLp);

        // Auto Discovery status + scan trigger strip (only visible in TAB_DISCOVERY)
        discoveryStatusBar = row(context);
        discoveryStatusBar.setBackground(shape(context, ACCENT_SOFT, 11, 0));
        discoveryStatusBar.setPadding(dp(context, 9), dp(context, 6), dp(context, 6), dp(context, 6));
        discoveryStatusBar.setVisibility(GONE);

        discoveryStatusText = text(context, 11, ACCENT);
        discoveryStatusText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        discoveryStatusText.setSingleLine(true);
        discoveryStatusText.setEllipsize(TextUtils.TruncateAt.END);
        discoveryStatusBar.addView(discoveryStatusText, new LayoutParams(0, WRAP, 1f));

        discoveryScanBtn = button(context, R.string.discovery_start_scan, true);
        discoveryScanBtn.setTextSize(11);
        discoveryScanBtn.setPadding(dp(context, 9), 0, dp(context, 9), 0);
        discoveryScanBtn.setOnClickListener(v -> callbacks.onTriggerDiscoveryScan());
        LayoutParams scanLp = new LayoutParams(WRAP, dp(context, 26));
        scanLp.setMarginStart(dp(context, 6));
        discoveryStatusBar.addView(discoveryScanBtn, scanLp);

        ImageButton cfgBtn = iconButton(context, Symbol.SETTINGS, ACCENT);
        cfgBtn.setContentDescription(context.getString(R.string.discovery_settings_title));
        cfgBtn.setTooltipText(context.getString(R.string.discovery_settings_title));
        cfgBtn.setOnClickListener(v -> callbacks.onOpenDiscoverySettings());
        LayoutParams cfgLp = new LayoutParams(dp(context, 28), dp(context, 28));
        cfgLp.setMarginStart(dp(context, 4));
        discoveryStatusBar.addView(cfgBtn, cfgLp);

        LayoutParams dsLp = new LayoutParams(MATCH, WRAP);
        dsLp.setMargins(dp(context, 10), 0, dp(context, 10), dp(context, 8));
        addView(discoveryStatusBar, dsLp);

        View topDiv = divider(context);
        addView(topDiv, new LayoutParams(MATCH, dp(context, 1)));

        // Scrollable items area
        FrameLayout listWrap = new FrameLayout(context);
        scrollView = new ScrollView(context);
        scrollView.setClipToPadding(false);
        scrollView.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        itemsContainer = column(context);
        itemsContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (draggedView != null) {
                draggedView.setTranslationY(dragVisualTop - draggedView.getTop());
            }
        });
        scrollView.addView(itemsContainer, new FrameLayout.LayoutParams(MATCH, WRAP));
        listWrap.addView(scrollView, new FrameLayout.LayoutParams(MATCH, MATCH));

        emptyView = text(context, 13, SECONDARY);
        emptyView.setText(R.string.playlist_empty);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(context, 18), dp(context, 24), dp(context, 18), dp(context, 24));
        listWrap.addView(emptyView, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER));
        addView(listWrap, new LayoutParams(MATCH, 0, 1f));

        View bottomDiv = divider(context);
        addView(bottomDiv, new LayoutParams(MATCH, dp(context, 1)));

        LinearLayout footer = row(context);
        footer.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        playTogetherButton = button(context, R.string.play_together, true);
        playTogetherButton.setOnClickListener(v -> callbacks.onPlayTogether());
        playTogetherButton.setTextSize(12);
        playTogetherButton.setPadding(dp(context, 5), 0, dp(context, 5), 0);
        LayoutParams togetherLp = new LayoutParams(0, dp(context, 34), 1f);
        togetherLp.setMarginEnd(dp(context, 4));
        footer.addView(playTogetherButton, togetherLp);
        Button batch = button(context, R.string.bulk_manage, false);
        batch.setOnClickListener(v -> callbacks.onBatch(activeTab == TAB_DISCOVERY));
        batch.setTextSize(12);
        batch.setPadding(dp(context, 5), 0, dp(context, 5), 0);
        footer.addView(batch, new LayoutParams(0, dp(context, 34), 1f));
        clearButton = button(context, R.string.playlist_clear, false);
        clearButton.setTextSize(12);
        clearButton.setPadding(dp(context, 5), 0, dp(context, 5), 0);
        clearButton.setOnClickListener(v -> {
            if (activeTab == TAB_MANUAL) {
                callbacks.onClearPlaylist();
            } else {
                callbacks.onClearDiscoveredList();
            }
        });
        LayoutParams clearLp = new LayoutParams(0, dp(context, 34), 1f);
        clearLp.setMarginStart(dp(context, 4));
        footer.addView(clearButton, clearLp);
        addView(footer, new LayoutParams(MATCH, WRAP));
    }

    private Button buildSegmentTab(Context context, int labelRes) {
        Button btn = button(context, labelRes, false);
        btn.setTextSize(12);
        btn.setPadding(dp(context, 6), 0, dp(context, 6), 0);
        return btn;
    }

    private void switchTab(int targetTab) {
        if (activeTab == targetTab) {
            return;
        }
        activeTab = targetTab;
        renderCurrentState();
    }

    boolean isOpen() {
        return open;
    }

    void setOpen(boolean open) {
        if (this.open == open) {
            return;
        }
        this.open = open;
        if (open) renderCurrentState();
        setVisibility(open ? VISIBLE : GONE);
    }

    void updateSafeInsets(int safeTop, int safeRight, int safeBottom) {
        setPadding(dp(getContext(), 1), safeTop, safeRight, safeBottom);
    }

    void render(List<VideoSource> manualItems, DiscoveryUiState discoveryState,
                int targetPaneIndex, String targetPaneTitle,
                Map<Uri, List<Integer>> activePaneMap, boolean canAddNewPane) {
        this.latestManualItems = manualItems == null ? Collections.emptyList() : manualItems;
        this.latestDiscoveryState = discoveryState;
        this.latestTargetPaneIndex = targetPaneIndex;
        this.latestTargetPaneTitle = targetPaneTitle;
        this.latestActivePaneMap = activePaneMap == null ? Collections.emptyMap() : activePaneMap;
        this.latestCanAddNewPane = canAddNewPane;
        if (open) renderCurrentState();
    }

    private void renderCurrentState() {
        Context ctx = getContext();
        int manualSize = latestManualItems.size();
        int discoverySize = latestDiscoveryState == null ? 0 : latestDiscoveryState.items.size();

        tabManualBtn.setText(ctx.getString(R.string.discovery_tab_manual, manualSize));
        tabDiscoveryBtn.setText(ctx.getString(R.string.discovery_tab_auto, discoverySize));
        styleSegmentTab(tabManualBtn, activeTab == TAB_MANUAL);
        styleSegmentTab(tabDiscoveryBtn, activeTab == TAB_DISCOVERY);

        boolean inManual = activeTab == TAB_MANUAL;
        playTogetherButton.setVisibility(inManual && manualSize > 0 ? VISIBLE : GONE);
        headerTitle.setText(inManual
                ? ctx.getString(R.string.playlist_title, manualSize)
                : ctx.getString(R.string.discovery_tab_auto, discoverySize));
        webBtn.setVisibility(inManual ? VISIBLE : GONE);
        localBtn.setVisibility(inManual ? VISIBLE : GONE);
        discoveryStatusBar.setVisibility(inManual ? GONE : VISIBLE);

        if (latestTargetPaneIndex >= 0) {
            targetBanner.setBackground(shape(ctx, ACCENT_SOFT, 12, ACCENT));
            targetHeading.setTextColor(ACCENT);
            targetHeading.setText(ctx.getString(R.string.playlist_replace_target, latestTargetPaneIndex + 1));
            targetSubtitle.setText(latestTargetPaneTitle == null ? "" : latestTargetPaneTitle);
            targetSubtitle.setVisibility(VISIBLE);
        } else {
            targetBanner.setBackground(shape(ctx, SURFACE_SUBTLE, 12, 0));
            targetHeading.setTextColor(SECONDARY);
            targetHeading.setText(R.string.playlist_browse_hint);
            targetSubtitle.setVisibility(GONE);
        }

        itemsContainer.removeAllViews();
        if (inManual) {
            renderManualList(ctx);
        } else {
            renderDiscoveryList(ctx);
        }
    }

    private void styleSegmentTab(Button btn, boolean active) {
        Context ctx = getContext();
        btn.setTextColor(active ? ACCENT : SECONDARY);
        btn.setBackground(active ? shape(ctx, PANEL, 9, BORDER) : null);
    }

    private void renderManualList(Context ctx) {
        renderedManualItems.clear();
        renderedManualItems.addAll(latestManualItems);
        boolean isEmpty = latestManualItems.isEmpty();
        emptyView.setText(R.string.playlist_empty);
        emptyView.setVisibility(isEmpty ? VISIBLE : GONE);
        clearButton.setVisibility(isEmpty ? GONE : VISIBLE);

        for (int i = 0; i < latestManualItems.size(); i++) {
            VideoSource source = latestManualItems.get(i);
            List<Integer> paneNumbers = latestActivePaneMap.get(source.uri);
            View rowView = buildManualItemRow(source, paneNumbers,
                    latestTargetPaneIndex >= 0, latestCanAddNewPane);
            itemsContainer.addView(rowView);
        }
    }

    private void renderDiscoveryList(Context ctx) {
        DiscoveryUiState state = latestDiscoveryState;
        List<DiscoveredVideo> items = state == null ? Collections.emptyList() : state.items;

        if (state != null) {
            boolean running = state.snapshot != null && state.snapshot.running;
            if (running) {
                discoveryStatusText.setText(ctx.getString(
                        R.string.discovery_status_scanning,
                        state.snapshot.videosFound,
                        state.snapshot.targetVideos,
                        state.snapshot.pagesVisited));
                discoveryScanBtn.setText(R.string.discovery_stop_scan);
                discoveryScanBtn.setBackground(shape(ctx, DISMISS_BG, 16, 0));
                discoveryScanBtn.setTextColor(DISMISS_TEXT);
            } else {
                discoveryStatusText.setText(state.hasEnabledSeeds
                        ? ctx.getString(R.string.discovery_status_idle, state.unwatchedCount, state.lowWatermark)
                        : ctx.getString(R.string.discovery_status_no_seeds));
                discoveryScanBtn.setText(R.string.discovery_start_scan);
                discoveryScanBtn.setBackground(shape(ctx, ACCENT, 16, 0));
                discoveryScanBtn.setTextColor(ON_ACCENT);
            }
        }

        boolean isEmpty = items.isEmpty();
        emptyView.setText(R.string.discovery_empty);
        emptyView.setVisibility(isEmpty ? VISIBLE : GONE);
        clearButton.setVisibility(isEmpty ? GONE : VISIBLE);

        for (DiscoveredVideo item : items) {
            if (item == null || item.source == null) {
                continue;
            }
            List<Integer> paneNumbers = latestActivePaneMap.get(item.source.uri);
            itemsContainer.addView(buildDiscoveryItemRow(item, paneNumbers,
                    latestTargetPaneIndex >= 0, latestCanAddNewPane));
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private View buildManualItemRow(VideoSource source, List<Integer> paneNumbers,
                                    boolean hasTargetPane, boolean canAddNewPane) {
        Context ctx = getContext();
        LinearLayout rowView = row(ctx);
        rowView.setBackground(rowNormalBg);
        rowView.setPadding(dp(ctx, 4), dp(ctx, 6), dp(ctx, 4), dp(ctx, 6));
        LayoutParams rowLp = new LayoutParams(MATCH, WRAP);
        rowLp.bottomMargin = rowMarginBottomPx;
        rowView.setLayoutParams(rowLp);

        ImageView dragHandle = new ImageView(ctx);
        dragHandle.setScaleType(ImageView.ScaleType.CENTER);
        dragHandle.setImageDrawable(new ControlIcon(ctx, Symbol.DRAG_HANDLE, SECONDARY, 16));
        dragHandle.setContentDescription(ctx.getString(R.string.playlist_drag_reorder));
        dragHandle.setOnTouchListener((v, event) -> handleDragTouch(rowView, event));
        rowView.addView(dragHandle, new LayoutParams(dp(ctx, 30), dp(ctx, 38)));

        LinearLayout body = column(ctx);
        body.setPadding(dp(ctx, 4), dp(ctx, 2), dp(ctx, 4), dp(ctx, 2));
        body.setOnClickListener(v -> callbacks.onItemClick(source));

        TextView titleView = text(ctx, 13, FOREGROUND);
        titleView.setText(source.title);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(titleView, new LayoutParams(MATCH, WRAP));

        body.addView(MediaPreview.strip(ctx, source));
        body.addView(buildMetaRow(ctx, source, paneNumbers, null, false), metaRowLp(ctx));
        rowView.addView(body, new LayoutParams(0, WRAP, 1f));

        if (hasTargetPane && canAddNewPane) {
            ImageButton addPaneBtn = iconButton(ctx, Symbol.PLUS, ACCENT);
            addPaneBtn.setContentDescription(ctx.getString(R.string.playlist_open_new_pane));
            addPaneBtn.setTooltipText(ctx.getString(R.string.playlist_open_new_pane));
            addPaneBtn.setOnClickListener(v -> callbacks.onOpenInNewPane(source));
            rowView.addView(addPaneBtn, new LayoutParams(dp(ctx, 30), dp(ctx, 34)));
        }

        ImageButton archiveBtn = iconButton(ctx, Symbol.FOLDER, ACCENT);
        archiveBtn.setContentDescription(ctx.getString(R.string.archive_save_to_category));
        archiveBtn.setTooltipText(ctx.getString(R.string.archive_save_to_category));
        archiveBtn.setOnClickListener(v -> callbacks.onArchiveToCategory(source));
        rowView.addView(archiveBtn, new LayoutParams(dp(ctx, 30), dp(ctx, 34)));

        ImageButton removeBtn = iconButton(ctx, Symbol.CLOSE, SECONDARY);
        removeBtn.setContentDescription(ctx.getString(R.string.playlist_remove_item));
        removeBtn.setOnClickListener(v -> callbacks.onRemoveItem(source));
        rowView.addView(removeBtn, new LayoutParams(dp(ctx, 30), dp(ctx, 34)));

        return rowView;
    }

    private View buildDiscoveryItemRow(DiscoveredVideo item, List<Integer> paneNumbers,
                                       boolean hasTargetPane, boolean canAddNewPane) {
        Context ctx = getContext();
        VideoSource source = item.source;
        boolean played = item.status == DiscoveredVideo.Status.PLAYED;

        LinearLayout card = column(ctx);
        card.setBackground(shape(ctx, SURFACE_SUBTLE, 12, 0));
        card.setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));
        card.setAlpha(played ? 0.72f : 1f);
        LayoutParams cardLp = new LayoutParams(MATCH, WRAP);
        cardLp.bottomMargin = rowMarginBottomPx;
        card.setLayoutParams(cardLp);

        LinearLayout clickArea = column(ctx);
        clickArea.setOnClickListener(v -> callbacks.onDiscoveredItemClick(item));

        LinearLayout titleRow = row(ctx);
        titleRow.setGravity(Gravity.TOP);
        if (!played) {
            View dot = new View(ctx);
            dot.setBackground(shape(ctx, ACCENT, 4, 0));
            LayoutParams dotLp = new LayoutParams(dp(ctx, 7), dp(ctx, 7));
            dotLp.topMargin = dp(ctx, 5);
            dotLp.setMarginEnd(dp(ctx, 6));
            titleRow.addView(dot, dotLp);
        }
        TextView titleView = text(ctx, 13, FOREGROUND);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleView.setText(source.title);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(titleView, new LayoutParams(0, WRAP, 1f));
        clickArea.addView(titleRow, new LayoutParams(MATCH, WRAP));

        clickArea.addView(MediaPreview.strip(ctx, source));
        clickArea.addView(buildMetaRow(ctx, source, paneNumbers, item.matchReason, played), metaRowLp(ctx));
        card.addView(clickArea, new LayoutParams(MATCH, WRAP));

        // Action strip: [+新窗格] [转入待播] [忽略]
        LinearLayout actions = row(ctx);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LayoutParams actLp = new LayoutParams(MATCH, WRAP);
        actLp.topMargin = dp(ctx, 7);

        if (hasTargetPane && canAddNewPane) {
            ImageButton newPaneBtn = iconButton(ctx, Symbol.PLUS, ACCENT);
            newPaneBtn.setContentDescription(ctx.getString(R.string.playlist_open_new_pane));
            newPaneBtn.setOnClickListener(v -> callbacks.onOpenDiscoveredInNewPane(item));
            LayoutParams npLp = new LayoutParams(dp(ctx, 28), dp(ctx, 28));
            npLp.setMarginEnd(dp(ctx, 4));
            actions.addView(newPaneBtn, npLp);
        }

        Button archiveBtn = button(ctx, R.string.archive_save_to_category, false);
        archiveBtn.setTextSize(11);
        archiveBtn.setTextColor(ACCENT);
        archiveBtn.setBackground(shape(ctx, ACCENT_SOFT, 14, 0));
        archiveBtn.setPadding(dp(ctx, 9), 0, dp(ctx, 9), 0);
        archiveBtn.setOnClickListener(v -> callbacks.onArchiveToCategory(source));
        LayoutParams arLp = new LayoutParams(WRAP, dp(ctx, 26));
        arLp.setMarginEnd(dp(ctx, 6));
        actions.addView(archiveBtn, arLp);

        Button promoteBtn = button(ctx, R.string.discovery_promote, false);
        promoteBtn.setTextSize(11);
        promoteBtn.setBackground(shape(ctx, PANEL, 14, BORDER));
        promoteBtn.setPadding(dp(ctx, 9), 0, dp(ctx, 9), 0);
        promoteBtn.setOnClickListener(v -> callbacks.onPromoteDiscoveredItem(item));
        LayoutParams prLp = new LayoutParams(WRAP, dp(ctx, 26));
        prLp.setMarginEnd(dp(ctx, 6));
        actions.addView(promoteBtn, prLp);

        Button dismissBtn = button(ctx, R.string.not_interested, false);
        dismissBtn.setTextSize(11);
        dismissBtn.setTextColor(DISMISS_TEXT);
        dismissBtn.setBackground(shape(ctx, DISMISS_BG, 14, 0));
        dismissBtn.setPadding(dp(ctx, 9), 0, dp(ctx, 9), 0);
        dismissBtn.setOnClickListener(v -> callbacks.onDismissDiscoveredItem(item));
        actions.addView(dismissBtn, new LayoutParams(WRAP, dp(ctx, 26)));

        card.addView(actions, actLp);
        return card;
    }

    private LinearLayout buildMetaRow(Context ctx, VideoSource source, List<Integer> paneNumbers,
                                      String matchReason, boolean playedBadge) {
        LinearLayout metaRow = row(ctx);

        TextView formatPill = text(ctx, 10, SECONDARY);
        formatPill.setText(source.formatBadge());
        formatPill.setBackground(shape(ctx, PANEL, 5, BORDER));
        formatPill.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
        LayoutParams pillLp = new LayoutParams(WRAP, WRAP);
        pillLp.setMarginEnd(dp(ctx, 5));
        metaRow.addView(formatPill, pillLp);

        if (source.isNetwork()) {
            VideoCacheEntry cacheEntry = VideoCacheStore.get(ctx).findBySource(source);
            if (cacheEntry != null) {
                TextView cachePill = buildCacheBadge(ctx, source, cacheEntry);
                if (cachePill != null) {
                    LayoutParams cpLp = new LayoutParams(WRAP, WRAP);
                    cpLp.setMarginEnd(dp(ctx, 5));
                    metaRow.addView(cachePill, cpLp);
                }
            }
        }

        if (matchReason != null && !matchReason.isBlank()) {
            TextView reasonPill = text(ctx, 10, ACCENT);
            reasonPill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            reasonPill.setText(matchReason);
            reasonPill.setSingleLine(true);
            reasonPill.setEllipsize(TextUtils.TruncateAt.END);
            reasonPill.setBackground(shape(ctx, ACCENT_SOFT, 5, 0));
            reasonPill.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
            LayoutParams rpLp = new LayoutParams(WRAP, WRAP);
            rpLp.setMarginEnd(dp(ctx, 5));
            metaRow.addView(reasonPill, rpLp);
        }

        if (playedBadge) {
            TextView playedPill = text(ctx, 10, PLAYED_BADGE_TEXT);
            playedPill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            playedPill.setText(R.string.discovery_played_badge);
            playedPill.setBackground(shape(ctx, PLAYED_BADGE_BG, 5, 0));
            playedPill.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
            LayoutParams plLp = new LayoutParams(WRAP, WRAP);
            plLp.setMarginEnd(dp(ctx, 5));
            metaRow.addView(playedPill, plLp);
        }

        if (paneNumbers != null && !paneNumbers.isEmpty()) {
            for (Integer paneNumber : paneNumbers) {
                TextView paneBadge = text(ctx, 10, ON_ACCENT);
                paneBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                paneBadge.setText(ctx.getString(R.string.playlist_pane_badge, paneNumber));
                paneBadge.setBackground(shape(ctx, ACCENT, 5, 0));
                paneBadge.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
                LayoutParams pbLp = new LayoutParams(WRAP, WRAP);
                pbLp.setMarginEnd(dp(ctx, 4));
                metaRow.addView(paneBadge, pbLp);
            }
        }

        String host = source.hostSummary();
        if (!host.isEmpty()) {
            TextView hostView = text(ctx, 10, SECONDARY);
            hostView.setText(host);
            hostView.setSingleLine(true);
            hostView.setEllipsize(TextUtils.TruncateAt.END);
            metaRow.addView(hostView, new LayoutParams(0, WRAP, 1f));
        }
        return metaRow;
    }

    private TextView buildCacheBadge(Context ctx, VideoSource source, VideoCacheEntry entry) {
        TextView pill = text(ctx, 10, SECONDARY);
        pill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        pill.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
        switch (entry.status) {
            case READY -> {
                String label = entry.bytesDownloaded > 0L
                        ? ctx.getString(R.string.cache_badge_ready_size, VideoCacheKey.formatBytes(entry.bytesDownloaded))
                        : ctx.getString(R.string.cache_badge_ready);
                pill.setText(label);
                pill.setTextColor(PLAYED_BADGE_TEXT);
                pill.setBackground(shape(ctx, PLAYED_BADGE_BG, 5, 0));
            }
            case DOWNLOADING -> {
                pill.setText(ctx.getString(R.string.cache_badge_downloading, entry.progress));
                pill.setTextColor(ACCENT);
                pill.setBackground(shape(ctx, ACCENT_SOFT, 5, 0));
            }
            case QUEUED -> {
                pill.setText(R.string.cache_badge_queued);
                pill.setTextColor(ACCENT);
                pill.setBackground(shape(ctx, ACCENT_SOFT, 5, 0));
            }
            case WAITING_WIFI -> {
                pill.setText(R.string.cache_badge_waiting_wifi);
                pill.setTextColor(WAIT_WIFI_TEXT);
                pill.setBackground(shape(ctx, WAIT_WIFI_BG, 5, 0));
                pill.setOnClickListener(v -> VideoCacheManager.requestCache(
                        ctx, Collections.singletonList(source), false));
            }
            case FAILED -> {
                pill.setText(R.string.cache_badge_failed);
                pill.setTextColor(DISMISS_TEXT);
                pill.setBackground(shape(ctx, DISMISS_BG, 5, 0));
                pill.setOnClickListener(v -> VideoCacheManager.requestCache(
                        ctx, Collections.singletonList(source), false));
            }
            case PAUSED -> {
                pill.setText(R.string.cache_badge_paused);
                pill.setTextColor(SECONDARY);
                pill.setBackground(shape(ctx, PANEL, 5, BORDER));
                pill.setOnClickListener(v -> VideoCacheManager.requestCache(
                        ctx, Collections.singletonList(source), false));
            }
            case SKIPPED -> {
                return null;
            }
        }
        return pill;
    }

    private LayoutParams metaRowLp(Context ctx) {
        LayoutParams metaLp = new LayoutParams(MATCH, WRAP);
        metaLp.topMargin = dp(ctx, 4);
        return metaLp;
    }

    private boolean handleDragTouch(View rowView, MotionEvent event) {
        if (activeTab != TAB_MANUAL) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                int idx = itemsContainer.indexOfChild(rowView);
                if (idx < 0 || itemsContainer.getChildCount() <= 1) {
                    return false;
                }
                scrollView.requestDisallowInterceptTouchEvent(true);
                dragStartIndex = idx;
                dragCurrentIndex = idx;
                draggedView = rowView;
                dragLastRawY = event.getRawY();
                dragVisualTop = rowView.getTop();
                rowView.setBackground(rowDraggingBg);
                rowView.setElevation(dp(getContext(), 8));
                rowView.setAlpha(0.95f);
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (draggedView != rowView || dragCurrentIndex < 0) {
                    return false;
                }
                float rawY = event.getRawY();
                float dy = rawY - dragLastRawY;
                dragLastRawY = rawY;
                dragVisualTop += dy;
                rowView.setTranslationY(dragVisualTop - rowView.getTop());

                float draggedMid = dragVisualTop + rowView.getHeight() / 2f;
                while (dragCurrentIndex > 0) {
                    View prev = itemsContainer.getChildAt(dragCurrentIndex - 1);
                    float prevTop = slotTopForIndex(dragCurrentIndex - 1);
                    float prevMid = prevTop + prev.getHeight() / 2f;
                    if (draggedMid < prevMid) {
                        swapContainerChildren(dragCurrentIndex, dragCurrentIndex - 1);
                        dragCurrentIndex--;
                    } else {
                        break;
                    }
                }
                while (dragCurrentIndex < itemsContainer.getChildCount() - 1) {
                    View next = itemsContainer.getChildAt(dragCurrentIndex + 1);
                    float nextTop = slotTopForIndex(dragCurrentIndex + 1);
                    float nextMid = nextTop + next.getHeight() / 2f;
                    if (draggedMid > nextMid) {
                        swapContainerChildren(dragCurrentIndex, dragCurrentIndex + 1);
                        dragCurrentIndex++;
                    } else {
                        break;
                    }
                }

                int[] scrollLoc = new int[2];
                scrollView.getLocationOnScreen(scrollLoc);
                float relY = rawY - scrollLoc[1];
                int edgeZone = dp(getContext(), 44);
                if (relY < edgeZone) {
                    scrollView.scrollBy(0, -dp(getContext(), 8));
                } else if (relY > scrollView.getHeight() - edgeZone) {
                    scrollView.scrollBy(0, dp(getContext(), 8));
                }
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggedView != rowView) {
                    return false;
                }
                scrollView.requestDisallowInterceptTouchEvent(false);
                rowView.setTranslationY(0f);
                rowView.setElevation(0f);
                rowView.setAlpha(1f);
                rowView.setBackground(rowNormalBg);
                int from = dragStartIndex;
                int to = dragCurrentIndex;
                draggedView = null;
                dragStartIndex = -1;
                dragCurrentIndex = -1;
                dragVisualTop = 0f;
                if (from >= 0 && to >= 0 && from != to) {
                    callbacks.onMoveItem(from, to);
                }
                return true;
            }
        }
        return false;
    }

    private float slotTopForIndex(int targetIndex) {
        float y = 0f;
        for (int i = 0; i < targetIndex && i < itemsContainer.getChildCount(); i++) {
            y += itemsContainer.getChildAt(i).getHeight() + rowMarginBottomPx;
        }
        return y;
    }

    private void swapContainerChildren(int from, int to) {
        View child = itemsContainer.getChildAt(from);
        itemsContainer.removeViewAt(from);
        itemsContainer.addView(child, to);
    }
}
