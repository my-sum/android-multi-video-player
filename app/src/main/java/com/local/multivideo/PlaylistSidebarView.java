package com.local.multivideo;

import static com.local.multivideo.PlayerTheme.*;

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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class PlaylistSidebarView extends LinearLayout {
    interface Callbacks {
        void onItemClick(VideoSource source);
        void onOpenInNewPane(VideoSource source);
        void onRemoveItem(VideoSource source);
        void onMoveItem(int fromIndex, int toIndex);
        void onClearPlaylist();
        void onOpenWebBrowser();
        void onOpenLocalPicker();
        void onCloseSidebar();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Callbacks callbacks;
    private final TextView headerTitle;
    private final LinearLayout targetBanner;
    private final TextView targetHeading;
    private final TextView targetSubtitle;
    private final ScrollView scrollView;
    private final LinearLayout itemsContainer;
    private final TextView emptyView;
    private final Button clearButton;

    private final List<VideoSource> renderedItems = new ArrayList<>();
    private final Drawable rowNormalBg;
    private final Drawable rowDraggingBg;

    private boolean open;
    private int dragStartIndex = -1;
    private int dragCurrentIndex = -1;
    private View draggedView;
    private float dragLastRawY;
    private float dragVisualTop;
    private int rowMarginBottomPx;

    PlaylistSidebarView(Context context, Callbacks callbacks) {
        super(context);
        this.callbacks = callbacks;
        setOrientation(VERTICAL);
        setBackgroundColor(0xf2161f22);
        setElevation(dp(context, 14));
        setClickable(true);
        setFocusable(true);
        setVisibility(GONE);

        rowNormalBg = shape(context, BACKGROUND, 10, BORDER);
        rowDraggingBg = shape(context, 0xff1e2d22, 10, ACCENT);
        rowMarginBottomPx = dp(context, 6);

        LinearLayout header = row(context);
        header.setPadding(dp(context, 12), dp(context, 10), dp(context, 6), dp(context, 8));
        headerTitle = text(context, 15, FOREGROUND);
        headerTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(headerTitle, new LayoutParams(0, WRAP, 1f));

        int btnSize = dp(context, 34);
        ImageButton webBtn = iconButton(context, Symbol.GLOBE, ACCENT);
        webBtn.setContentDescription(context.getString(R.string.add_web_videos));
        webBtn.setTooltipText(context.getString(R.string.add_web_videos));
        webBtn.setOnClickListener(v -> callbacks.onOpenWebBrowser());
        header.addView(webBtn, new LayoutParams(btnSize, btnSize));

        ImageButton localBtn = iconButton(context, Symbol.FOLDER, FOREGROUND);
        localBtn.setContentDescription(context.getString(R.string.add_local_videos));
        localBtn.setTooltipText(context.getString(R.string.add_local_videos));
        localBtn.setOnClickListener(v -> callbacks.onOpenLocalPicker());
        header.addView(localBtn, new LayoutParams(btnSize, btnSize));

        ImageButton closeBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        closeBtn.setContentDescription(context.getString(android.R.string.cancel));
        closeBtn.setOnClickListener(v -> callbacks.onCloseSidebar());
        header.addView(closeBtn, new LayoutParams(btnSize, btnSize));
        addView(header, new LayoutParams(MATCH, WRAP));

        targetBanner = column(context);
        targetBanner.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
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

        View topDiv = divider(context);
        addView(topDiv, new LayoutParams(MATCH, dp(context, 1)));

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
        clearButton = button(context, R.string.playlist_clear, false);
        clearButton.setOnClickListener(v -> callbacks.onClearPlaylist());
        footer.addView(clearButton, new LayoutParams(WRAP, dp(context, 34)));
        addView(footer, new LayoutParams(MATCH, WRAP));
    }

    boolean isOpen() {
        return open;
    }

    void setOpen(boolean open) {
        if (this.open == open) {
            return;
        }
        this.open = open;
        setVisibility(open ? VISIBLE : GONE);
    }

    void updateSafeInsets(int safeTop, int safeRight, int safeBottom) {
        setPadding(dp(getContext(), 1), safeTop, safeRight, safeBottom);
    }

    void render(List<VideoSource> items, int targetPaneIndex, String targetPaneTitle,
                Map<Uri, List<Integer>> activePaneMap, boolean canAddNewPane) {
        Context ctx = getContext();
        headerTitle.setText(ctx.getString(R.string.playlist_title, items.size()));

        if (targetPaneIndex >= 0) {
            targetBanner.setBackground(shape(ctx, 0xff1e2d22, 10, ACCENT));
            targetHeading.setTextColor(ACCENT);
            targetHeading.setText(ctx.getString(R.string.playlist_replace_target, targetPaneIndex + 1));
            targetSubtitle.setText(targetPaneTitle == null ? "" : targetPaneTitle);
            targetSubtitle.setVisibility(VISIBLE);
        } else {
            targetBanner.setBackground(shape(ctx, BACKGROUND, 10, BORDER));
            targetHeading.setTextColor(SECONDARY);
            targetHeading.setText(R.string.playlist_browse_hint);
            targetSubtitle.setVisibility(GONE);
        }

        renderedItems.clear();
        renderedItems.addAll(items);
        itemsContainer.removeAllViews();

        boolean isEmpty = items.isEmpty();
        emptyView.setVisibility(isEmpty ? VISIBLE : GONE);
        clearButton.setVisibility(isEmpty ? GONE : VISIBLE);

        for (int i = 0; i < items.size(); i++) {
            VideoSource source = items.get(i);
            List<Integer> paneNumbers = activePaneMap.get(source.uri);
            View rowView = buildItemRow(source, paneNumbers, targetPaneIndex >= 0, canAddNewPane);
            itemsContainer.addView(rowView);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private View buildItemRow(VideoSource source, List<Integer> paneNumbers,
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

        LinearLayout metaRow = row(ctx);
        LayoutParams metaLp = new LayoutParams(MATCH, WRAP);
        metaLp.topMargin = dp(ctx, 3);

        TextView formatPill = text(ctx, 10, SECONDARY);
        formatPill.setText(source.formatBadge());
        formatPill.setBackground(shape(ctx, PANEL, 5, BORDER));
        formatPill.setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1));
        LayoutParams pillLp = new LayoutParams(WRAP, WRAP);
        pillLp.setMarginEnd(dp(ctx, 5));
        metaRow.addView(formatPill, pillLp);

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
        body.addView(metaRow, metaLp);

        rowView.addView(body, new LayoutParams(0, WRAP, 1f));

        if (hasTargetPane && canAddNewPane) {
            ImageButton addPaneBtn = iconButton(ctx, Symbol.PLUS, ACCENT);
            addPaneBtn.setContentDescription(ctx.getString(R.string.playlist_open_new_pane));
            addPaneBtn.setTooltipText(ctx.getString(R.string.playlist_open_new_pane));
            addPaneBtn.setOnClickListener(v -> callbacks.onOpenInNewPane(source));
            rowView.addView(addPaneBtn, new LayoutParams(dp(ctx, 30), dp(ctx, 34)));
        }

        ImageButton removeBtn = iconButton(ctx, Symbol.CLOSE, SECONDARY);
        removeBtn.setContentDescription(ctx.getString(R.string.playlist_remove_item));
        removeBtn.setOnClickListener(v -> callbacks.onRemoveItem(source));
        rowView.addView(removeBtn, new LayoutParams(dp(ctx, 30), dp(ctx, 34)));

        return rowView;
    }

    private boolean handleDragTouch(View rowView, MotionEvent event) {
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
                // Check upward swap using cumulative slot positions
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
                // Check downward swap using cumulative slot positions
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

                // Gentle auto-scroll near ScrollView edges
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
