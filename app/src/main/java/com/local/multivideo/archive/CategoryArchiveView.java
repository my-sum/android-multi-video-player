package com.local.multivideo.archive;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.local.multivideo.R;
import com.local.multivideo.cache.VideoCacheEntry;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.discovery.DiscoveredVideo;
import com.local.multivideo.discovery.DiscoveryStore;
import com.local.multivideo.player.PlaylistStore;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Full-screen Category Archive workspace embedded inside Settings:
 * <ol>
 *   <li>Overview screen: lists all user categories with video counts, partial-title keywords, and CRUD.</li>
 *   <li>Detail screen: virtualized searchable list of permanently archived videos in one category,
 *       with one-tap "Add to Playlist", "Play Now", "Match Existing", and manual deletion.</li>
 * </ol>
 */
public final class CategoryArchiveView extends FrameLayout {
    public interface Callbacks {
        void onBackToSettings();
        void onArchivedVideoQueued(boolean openPlayerNow);
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int DELETE_BG = 0xfffff0f0;
    private static final int DELETE_TEXT = 0xffd63b3b;
    private static final int SAVED_BG = 0xffe9f7ef;
    private static final int SAVED_TEXT = 0xff1e9e5a;
    private static final int[] ICON_TINTS = {
            0xffeaf1ff, 0xfffff2e8, 0xffeaf8f0, 0xfff3eeff
    };
    private static final int[] ICON_TEXT_COLORS = {
            0xff2f6bff, 0xffe67322, 0xff1e9e5a, 0xff7c4dff
    };

    private final Context context;
    private final Callbacks callbacks;
    private final CategoryArchiveStore archiveStore;
    private final PlaylistStore playlistStore;
    private final DiscoveryStore discoveryStore;

    private final CategoryArchiveStore.Listener archiveListener = () -> post(this::refresh);
    private final PlaylistStore.Listener playlistListener = () -> post(this::refreshDetailIfVisible);
    private final VideoCacheStore.Listener cacheListener = () -> post(this::refreshDetailIfVisible);

    private static final long SEARCH_DEBOUNCE_MS = 200L;
    private static final ExecutorService ARCHIVE_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "archive-view-worker");
        t.setDaemon(true);
        return t;
    });

    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private String openCategoryId;
    // An empty ID opens the aggregate list. Null always denotes the overview.
    private static final String ALL_CATEGORIES = "";
    private final Map<String, String> categoryNames = new LinkedHashMap<>();
    private List<ArchivedVideo> detailVideos = List.of();
    private Map<String, VideoCacheEntry> cachedEntriesByKey = Collections.emptyMap();
    private List<LibraryFilterSort.DomainCount> detailTopDomains = Collections.emptyList();
    private LibraryFilterSort.FilterState filterState = LibraryFilterSort.FilterState.defaults();
    private final ConcurrentHashMap<String, String> urlKeyCache = new ConcurrentHashMap<>();
    private final AtomicInteger detailLoadGen = new AtomicInteger(0);
    private final Runnable debouncedFilterRunnable = () -> {
        if (openCategoryId != null) {
            applyDetailFilterAsync();
        }
    };

    // Overview page
    private LinearLayout overviewPage;
    private LinearLayout overviewHeader;
    private TextView overviewHeaderTitle;
    private LinearLayout categoriesContainer;

    // Detail page
    private LinearLayout detailPage;
    private LinearLayout detailHeader;
    private TextView detailHeaderTitle;
    private Button detailAddAllBtn;
    private Button editRuleBtn;
    private LinearLayout detailRuleStrip;
    private TextView detailRuleText;
    private LinearLayout detailSearchWrap;
    private EditText detailSearchInput;
    private ImageButton detailSearchClearBtn;
    private HorizontalScrollView detailFilterBar;
    private Button sortChipBtn;
    private Button cachedChipBtn;
    private Button unwatchedChipBtn;
    private Button durationChipBtn;
    private Button formatChipBtn;
    private Button domainChipBtn;
    private Button resetFilterBtn;
    private TextView detailEmptyView;
    private ListView detailListView;
    private final List<ArchivedVideo> visibleVideos = new ArrayList<>();
    private BaseAdapter detailAdapter;

    public CategoryArchiveView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.archiveStore = CategoryArchiveStore.get(context);
        this.playlistStore = PlaylistStore.get(context);
        this.discoveryStore = DiscoveryStore.get(context);

        setBackgroundColor(BACKGROUND);
        buildOverviewPage();
        buildDetailPage();
        showOverview();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        archiveStore.addListener(archiveListener);
        playlistStore.addListener(playlistListener);
        VideoCacheStore.get(context).addListener(cacheListener);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(debouncedFilterRunnable);
        detailLoadGen.incrementAndGet();
        archiveStore.removeListener(archiveListener);
        playlistStore.removeListener(playlistListener);
        VideoCacheStore.get(context).removeListener(cacheListener);
        super.onDetachedFromWindow();
    }

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        applyHeaderInsets(overviewHeader);
        applyHeaderInsets(detailHeader);
    }

    private void applyHeaderInsets(View header) {
        if (header != null) {
            header.setPadding(
                    safeLeft + dp(context, 14),
                    safeTop + dp(context, 10),
                    safeRight + dp(context, 14),
                    dp(context, 10));
        }
    }

    public void resetToOverview() {
        showOverview();
    }

    public boolean handleBackPressed() {
        if (openCategoryId != null) {
            showOverview();
            return true;
        }
        return false;
    }

    public void refresh() {
        if (openCategoryId != null) {
            refreshDetailIfVisible();
        } else {
            refreshOverviewPage();
        }
    }

    private void refreshDetailIfVisible() {
        if (openCategoryId != null && detailPage.getVisibility() == VISIBLE) {
            VideoCategory current = archiveStore.findCategoryById(openCategoryId);
            if (current != null || ALL_CATEGORIES.equals(openCategoryId)) {
                refreshDetailPage(current);
            } else {
                showOverview();
            }
        }
    }

    private void showOverview() {
        hideKeyboard(detailSearchInput);
        removeCallbacks(debouncedFilterRunnable);
        detailLoadGen.incrementAndGet();
        openCategoryId = null;
        detailVideos = List.of();
        detailTopDomains = Collections.emptyList();
        filterState = LibraryFilterSort.FilterState.defaults();
        visibleVideos.clear();
        detailAdapter.notifyDataSetChanged();
        overviewPage.setVisibility(VISIBLE);
        detailPage.setVisibility(GONE);
        refreshOverviewPage();
    }

    private void openCategoryDetail(String categoryId) {
        VideoCategory category = archiveStore.findCategoryById(categoryId);
        if (category == null && !ALL_CATEGORIES.equals(categoryId)) {
            showOverview();
            return;
        }
        openCategoryId = categoryId;
        filterState = LibraryFilterSort.FilterState.defaults();
        overviewPage.setVisibility(GONE);
        detailPage.setVisibility(VISIBLE);
        if (detailSearchInput != null) {
            detailSearchInput.setText("");
        }
        refreshDetailPage(category);
    }

    // ---- Overview Page (Categories List) ----

    private void buildOverviewPage() {
        overviewPage = column(context);
        overviewPage.setBackgroundColor(BACKGROUND);

        overviewHeader = row(context);
        overviewHeader.setBackgroundColor(TOP_BAR_BG);
        overviewHeader.setElevation(dp(context, 1));
        overviewHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(overviewHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> callbacks.onBackToSettings());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        overviewHeader.addView(backBtn, backLp);

        overviewHeaderTitle = text(context, 16, FOREGROUND);
        overviewHeaderTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        overviewHeaderTitle.setText(R.string.archive_title);
        overviewHeader.addView(overviewHeaderTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button addBtn = button(context, R.string.archive_new_category, true);
        addBtn.setTextSize(12);
        addBtn.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        addBtn.setOnClickListener(v -> showCategoryEditorDialog(null));
        overviewHeader.addView(addBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));

        overviewPage.addView(overviewHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        overviewPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);

        LinearLayout content = column(context);
        content.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 28));

        TextView hintBanner = text(context, 12, ACCENT);
        hintBanner.setText(R.string.archive_overview_hint);
        hintBanner.setBackground(shape(context, ACCENT_SOFT, 12, 0));
        hintBanner.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hintLp.bottomMargin = dp(context, 12);
        content.addView(hintBanner, hintLp);

        categoriesContainer = column(context);
        content.addView(categoriesContainer, new LinearLayout.LayoutParams(MATCH, WRAP));

        scroll.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
        overviewPage.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(overviewPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void refreshOverviewPage() {
        categoriesContainer.removeAllViews();
        List<VideoCategory> categories = archiveStore.getCategories();
        Map<String, Integer> counts = archiveStore.getCategoryCounts();
        overviewHeaderTitle.setText(context.getString(R.string.archive_count_title,
                context.getString(R.string.archive_title), categories.size()));

        if (categories.isEmpty()) {
            LinearLayout emptyCard = column(context);
            emptyCard.setGravity(Gravity.CENTER);
            emptyCard.setBackground(shape(context, PANEL, 16, BORDER));
            emptyCard.setPadding(dp(context, 20), dp(context, 32), dp(context, 20), dp(context, 28));

            TextView emptyText = text(context, 13, SECONDARY);
            emptyText.setGravity(Gravity.CENTER);
            emptyText.setText(R.string.archive_categories_empty);
            emptyCard.addView(emptyText, new LinearLayout.LayoutParams(MATCH, WRAP));

            Button createNowBtn = button(context, R.string.archive_new_category, true);
            createNowBtn.setPadding(dp(context, 18), 0, dp(context, 18), 0);
            createNowBtn.setOnClickListener(v -> showCategoryEditorDialog(null));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(WRAP, dp(context, 38));
            btnLp.topMargin = dp(context, 16);
            emptyCard.addView(createNowBtn, btnLp);

            categoriesContainer.addView(emptyCard, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }

        Button all = button(context, R.string.archive_search_all, false);
        all.setOnClickListener(v -> openCategoryDetail(ALL_CATEGORIES));
        LinearLayout.LayoutParams allLp = new LinearLayout.LayoutParams(MATCH, dp(context, 42));
        allLp.bottomMargin = dp(context, 10);
        categoriesContainer.addView(all, allLp);
        for (int i = 0; i < categories.size(); i++) {
            VideoCategory cat = categories.get(i);
            int videoCount = counts.getOrDefault(cat.id, 0);
            View card = buildCategoryRow(cat, videoCount, i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                lp.topMargin = dp(context, 8);
            }
            categoriesContainer.addView(card, lp);
        }
    }

    private View buildCategoryRow(VideoCategory category, int videoCount, int index) {
        LinearLayout rowLayout = row(context);
        rowLayout.setGravity(Gravity.CENTER_VERTICAL);
        rowLayout.setBackground(shape(context, PANEL, 14, BORDER));
        rowLayout.setPadding(dp(context, 12), dp(context, 12), dp(context, 10), dp(context, 12));

        int tintBg = ICON_TINTS[index % ICON_TINTS.length];
        int tintFg = ICON_TEXT_COLORS[index % ICON_TEXT_COLORS.length];
        String initial = category.name.isEmpty() ? "C" : category.name.substring(0, 1).toUpperCase(Locale.ROOT);

        TextView badge = text(context, 15, tintFg);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setText(initial);
        badge.setBackground(shape(context, tintBg, 11, 0));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(context, 38), dp(context, 38));
        badgeLp.setMarginEnd(dp(context, 12));
        rowLayout.addView(badge, badgeLp);

        LinearLayout info = column(context);
        LinearLayout titleRow = row(context);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameView = text(context, 15, FOREGROUND);
        nameView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        nameView.setSingleLine();
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        nameView.setText(category.name);
        titleRow.addView(nameView, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView countPill = text(context, 11, ACCENT);
        countPill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        countPill.setText(context.getString(R.string.archive_count_videos, videoCount));
        countPill.setBackground(shape(context, ACCENT_SOFT, 8, 0));
        countPill.setPadding(dp(context, 6), dp(context, 1), dp(context, 6), dp(context, 1));
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        countLp.setMarginStart(dp(context, 8));
        titleRow.addView(countPill, countLp);

        info.addView(titleRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView ruleView = text(context, 12, SECONDARY);
        ruleView.setSingleLine();
        ruleView.setEllipsize(TextUtils.TruncateAt.END);
        ruleView.setText(formatCategoryRuleSummary(category));
        LinearLayout.LayoutParams ruleLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ruleLp.topMargin = dp(context, 3);
        info.addView(ruleView, ruleLp);

        rowLayout.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button editBtn = button(context, R.string.archive_edit_category, false);
        editBtn.setTextSize(11);
        editBtn.setPadding(dp(context, 9), 0, dp(context, 9), 0);
        editBtn.setBackground(shape(context, SURFACE_SUBTLE, 12, 0));
        editBtn.setOnClickListener(v -> showCategoryEditorDialog(category));
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
        editLp.setMarginStart(dp(context, 6));
        rowLayout.addView(editBtn, editLp);

        ImageButton delBtn = iconButton(context, Symbol.CLOSE, DELETE_TEXT);
        delBtn.setContentDescription(context.getString(R.string.archive_delete_video));
        delBtn.setOnClickListener(v -> confirmDeleteCategory(category, videoCount));
        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30));
        delLp.setMarginStart(dp(context, 2));
        rowLayout.addView(delBtn, delLp);

        TextView chevron = text(context, 16, SECONDARY);
        chevron.setText("›");
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        chevLp.setMarginStart(dp(context, 4));
        rowLayout.addView(chevron, chevLp);

        rowLayout.setOnClickListener(v -> openCategoryDetail(category.id));
        return rowLayout;
    }

    private String formatCategoryRuleSummary(VideoCategory category) {
        if (!category.autoArchiveEnabled) {
            return context.getString(R.string.archive_manual_only);
        }
        String joined = String.join("、", category.effectiveKeywords());
        return context.getString(R.string.archive_keywords_prefix, joined);
    }

    // ---- Detail Page (Videos List inside a Category) ----

    private void buildDetailPage() {
        detailPage = column(context);
        detailPage.setBackgroundColor(BACKGROUND);

        detailHeader = row(context);
        detailHeader.setBackgroundColor(TOP_BAR_BG);
        detailHeader.setElevation(dp(context, 1));
        detailHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(detailHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> showOverview());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        detailHeader.addView(backBtn, backLp);

        detailHeaderTitle = text(context, 16, FOREGROUND);
        detailHeaderTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        detailHeaderTitle.setSingleLine();
        detailHeaderTitle.setEllipsize(TextUtils.TruncateAt.END);
        detailHeader.addView(detailHeaderTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

        editRuleBtn = button(context, R.string.archive_edit_category, false);
        editRuleBtn.setTextSize(11);
        editRuleBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        editRuleBtn.setOnClickListener(v -> {
            VideoCategory current = archiveStore.findCategoryById(openCategoryId);
            if (current != null) {
                showCategoryEditorDialog(current);
            }
        });
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(WRAP, dp(context, 30));
        editLp.setMarginEnd(dp(context, 6));
        detailHeader.addView(editRuleBtn, editLp);

        detailAddAllBtn = button(context, R.string.bulk_manage, true);
        detailAddAllBtn.setTextSize(11);
        detailAddAllBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        detailAddAllBtn.setOnClickListener(v ->
                new AlertDialog.Builder(context).setItems(new String[]{"全部加入待播", "多选管理"},
                        (d, i) -> { if (i == 0) addAllVisibleToPlaylist(); else chooseRows(); }).show());
        detailHeader.addView(detailAddAllBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 30)));

        detailPage.addView(detailHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        detailPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        // Rule summary + scan existing strip
        detailRuleStrip = row(context);
        detailRuleStrip.setGravity(Gravity.CENTER_VERTICAL);
        detailRuleStrip.setBackgroundColor(TOP_BAR_BG);
        detailRuleStrip.setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8));

        detailRuleText = text(context, 11, SECONDARY);
        detailRuleText.setSingleLine();
        detailRuleText.setEllipsize(TextUtils.TruncateAt.END);
        detailRuleStrip.addView(detailRuleText, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button scanExistingBtn = button(context, R.string.archive_scan_existing, false);
        scanExistingBtn.setTextSize(11);
        scanExistingBtn.setTextColor(ACCENT);
        scanExistingBtn.setBackground(shape(context, ACCENT_SOFT, 12, 0));
        scanExistingBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        scanExistingBtn.setOnClickListener(v -> scanExistingListsIntoCurrentCategory());
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(WRAP, dp(context, 26));
        scanLp.setMarginStart(dp(context, 8));
        detailRuleStrip.addView(scanExistingBtn, scanLp);

        detailPage.addView(detailRuleStrip, new LinearLayout.LayoutParams(MATCH, WRAP));
        detailPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        // Search filter bar
        detailSearchWrap = column(context);
        detailSearchWrap.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 6));

        LinearLayout searchBar = row(context);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(shape(context, TOP_BAR_BG, 16, BORDER));
        searchBar.setPadding(dp(context, 14), 0, dp(context, 6), 0);

        detailSearchInput = new EditText(context);
        detailSearchInput.setHint(R.string.archive_search_hint);
        detailSearchInput.setHintTextColor(0xff9aa1ae);
        detailSearchInput.setTextColor(FOREGROUND);
        detailSearchInput.setTextSize(14);
        detailSearchInput.setSingleLine(true);
        detailSearchInput.setBackground(null);
        detailSearchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        detailSearchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        detailSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                if (openCategoryId != null) {
                    String q = s == null ? "" : s.toString().trim();
                    detailSearchClearBtn.setVisibility(q.isEmpty() ? GONE : VISIBLE);
                    removeCallbacks(debouncedFilterRunnable);
                    postDelayed(debouncedFilterRunnable, SEARCH_DEBOUNCE_MS);
                }
            }
        });
        searchBar.addView(detailSearchInput, new LinearLayout.LayoutParams(0, dp(context, 40), 1f));

        detailSearchClearBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        detailSearchClearBtn.setVisibility(GONE);
        detailSearchClearBtn.setOnClickListener(v -> detailSearchInput.setText(""));
        searchBar.addView(detailSearchClearBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));

        detailSearchWrap.addView(searchBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Compact horizontal multi-dimensional filter & sort chip bar
        detailFilterBar = new HorizontalScrollView(context);
        detailFilterBar.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = row(context);
        chipRow.setPadding(0, dp(context, 8), 0, dp(context, 2));

        sortChipBtn = compactChipButton();
        sortChipBtn.setOnClickListener(v -> showSortPickerDialog());
        chipRow.addView(sortChipBtn, chipLayoutParams());

        cachedChipBtn = compactChipButton();
        cachedChipBtn.setOnClickListener(v -> {
            filterState = filterState.withCachedOnly(!filterState.cachedOnly);
            updateFilterChipsUi();
            applyDetailFilterAsync();
        });
        chipRow.addView(cachedChipBtn, chipLayoutParams());

        unwatchedChipBtn = compactChipButton();
        unwatchedChipBtn.setOnClickListener(v -> {
            filterState = filterState.withUnwatchedOnly(!filterState.unwatchedOnly);
            updateFilterChipsUi();
            applyDetailFilterAsync();
        });
        chipRow.addView(unwatchedChipBtn, chipLayoutParams());

        durationChipBtn = compactChipButton();
        durationChipBtn.setOnClickListener(v -> showDurationPickerDialog());
        chipRow.addView(durationChipBtn, chipLayoutParams());

        formatChipBtn = compactChipButton();
        formatChipBtn.setOnClickListener(v -> showFormatPickerDialog());
        chipRow.addView(formatChipBtn, chipLayoutParams());

        domainChipBtn = compactChipButton();
        domainChipBtn.setOnClickListener(v -> showDomainPickerDialog());
        chipRow.addView(domainChipBtn, chipLayoutParams());

        resetFilterBtn = compactChipButton();
        resetFilterBtn.setText(R.string.lib_filter_reset);
        resetFilterBtn.setTextColor(DELETE_TEXT);
        resetFilterBtn.setBackground(shape(context, DELETE_BG, 99, 0));
        resetFilterBtn.setVisibility(GONE);
        resetFilterBtn.setOnClickListener(v -> {
            filterState = LibraryFilterSort.FilterState.defaults();
            updateFilterChipsUi();
            applyDetailFilterAsync();
        });
        chipRow.addView(resetFilterBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 28)));

        detailFilterBar.addView(chipRow, new FrameLayout.LayoutParams(WRAP, WRAP));
        detailSearchWrap.addView(detailFilterBar, new LinearLayout.LayoutParams(MATCH, WRAP));
        updateFilterChipsUi();

        detailPage.addView(detailSearchWrap, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Body host: empty state or virtualized ListView
        FrameLayout bodyHost = new FrameLayout(context);

        detailEmptyView = text(context, 13, SECONDARY);
        detailEmptyView.setGravity(Gravity.CENTER);
        detailEmptyView.setPadding(dp(context, 24), dp(context, 48), dp(context, 24), dp(context, 24));
        bodyHost.addView(detailEmptyView, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));

        detailListView = new ListView(context);
        detailListView.setDivider(null);
        detailListView.setDividerHeight(0);
        detailListView.setClipToPadding(false);
        detailListView.setPadding(dp(context, 14), dp(context, 4), dp(context, 14), dp(context, 24));
        detailAdapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return visibleVideos.size();
            }

            @Override
            public ArchivedVideo getItem(int position) {
                return visibleVideos.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                VideoHolder holder;
                if (convertView == null) {
                    FrameLayout wrapper = new FrameLayout(context);
                    wrapper.setPadding(0, dp(context, 4), 0, dp(context, 4));

                    LinearLayout card = column(context);
                    card.setBackground(shape(context, PANEL, 14, BORDER));
                    card.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));

                    TextView titleView = text(context, 14, FOREGROUND);
                    titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    titleView.setMaxLines(2);
                    titleView.setEllipsize(TextUtils.TruncateAt.END);
                    card.addView(titleView, new LinearLayout.LayoutParams(MATCH, WRAP));

                    LinearLayout preview = row(context);
                    card.addView(preview);
                    LinearLayout metaRow = row(context);
                    metaRow.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams metaRowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    metaRowLp.topMargin = dp(context, 5);

                    TextView formatPill = text(context, 10, SECONDARY);
                    formatPill.setBackground(shape(context, SURFACE_SUBTLE, 5, BORDER));
                    formatPill.setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1));
                    LinearLayout.LayoutParams fmtLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    fmtLp.setMarginEnd(dp(context, 6));
                    metaRow.addView(formatPill, fmtLp);

                    TextView cachePill = text(context, 10, SAVED_TEXT);
                    cachePill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    cachePill.setBackground(shape(context, SAVED_BG, 5, 0));
                    cachePill.setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1));
                    cachePill.setVisibility(GONE);
                    LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    cpLp.setMarginEnd(dp(context, 6));
                    metaRow.addView(cachePill, cpLp);

                    TextView matchPill = text(context, 10, ACCENT);
                    matchPill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    matchPill.setSingleLine();
                    matchPill.setEllipsize(TextUtils.TruncateAt.END);
                    matchPill.setBackground(shape(context, ACCENT_SOFT, 5, 0));
                    matchPill.setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1));
                    LinearLayout.LayoutParams mpLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    mpLp.setMarginEnd(dp(context, 6));
                    metaRow.addView(matchPill, mpLp);

                    TextView metaText = text(context, 11, SECONDARY);
                    metaText.setSingleLine();
                    metaText.setEllipsize(TextUtils.TruncateAt.END);
                    metaRow.addView(metaText, new LinearLayout.LayoutParams(0, WRAP, 1f));
                    card.addView(metaRow, metaRowLp);

                    LinearLayout actions = row(context);
                    actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    actLp.topMargin = dp(context, 9);

                    Button addPlaylistBtn = button(context, R.string.archive_add_to_playlist, false);
                    addPlaylistBtn.setTextSize(11);
                    addPlaylistBtn.setFocusable(false);
                    addPlaylistBtn.setFocusableInTouchMode(false);
                    addPlaylistBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                    LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
                    apLp.setMarginEnd(dp(context, 6));
                    actions.addView(addPlaylistBtn, apLp);

                    Button playNowBtn = button(context, R.string.archive_play_now, true);
                    playNowBtn.setTextSize(11);
                    playNowBtn.setFocusable(false);
                    playNowBtn.setFocusableInTouchMode(false);
                    playNowBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                    LinearLayout.LayoutParams pnLp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
                    pnLp.setMarginEnd(dp(context, 6));
                    actions.addView(playNowBtn, pnLp);

                    Button deleteBtn = button(context, R.string.archive_delete_video, false);
                    deleteBtn.setTextSize(11);
                    deleteBtn.setTextColor(DELETE_TEXT);
                    deleteBtn.setBackground(shape(context, DELETE_BG, 14, 0));
                    deleteBtn.setFocusable(false);
                    deleteBtn.setFocusableInTouchMode(false);
                    deleteBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                    actions.addView(deleteBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 28)));

                    card.addView(actions, actLp);
                    wrapper.addView(card, new FrameLayout.LayoutParams(MATCH, WRAP));
                    holder = new VideoHolder(titleView, formatPill, cachePill, matchPill, metaText,
                            addPlaylistBtn, playNowBtn, deleteBtn);
                    holder.preview = preview;
                    wrapper.setTag(holder);
                    convertView = wrapper;
                } else {
                    holder = (VideoHolder) convertView.getTag();
                }

                ArchivedVideo item = getItem(position);
                VideoSource source = item.source;
                holder.preview.removeAllViews();
                holder.preview.addView(MediaPreview.strip(context, source), new LinearLayout.LayoutParams(MATCH, WRAP));
                holder.title.setText(ALL_CATEGORIES.equals(openCategoryId)
                        ? context.getString(R.string.archive_category_and_title,
                                categoryNames.getOrDefault(item.categoryId, ""), source.title)
                        : source.title);
                holder.formatPill.setText(source.formatBadge());

                VideoCacheEntry cacheEntry = source.isNetwork()
                        ? cachedEntriesByKey.get(cachedKeyFor(source)) : null;
                if (cacheEntry != null && cacheEntry.isReadyOnDisk()) {
                    holder.cachePill.setText(R.string.cache_badge_ready);
                    holder.cachePill.setTextColor(SAVED_TEXT);
                    holder.cachePill.setBackground(shape(context, SAVED_BG, 5, 0));
                    holder.cachePill.setVisibility(VISIBLE);
                } else if (cacheEntry != null && cacheEntry.status == VideoCacheEntry.Status.DOWNLOADING) {
                    holder.cachePill.setText(context.getString(R.string.cache_badge_downloading, cacheEntry.progress));
                    holder.cachePill.setTextColor(ACCENT);
                    holder.cachePill.setBackground(shape(context, ACCENT_SOFT, 5, 0));
                    holder.cachePill.setVisibility(VISIBLE);
                } else {
                    holder.cachePill.setVisibility(GONE);
                }

                if (!item.matchedKeyword.isEmpty()) {
                    holder.matchPill.setText(context.getString(R.string.archive_matched_badge, item.matchedKeyword));
                    holder.matchPill.setVisibility(VISIBLE);
                } else {
                    holder.matchPill.setVisibility(GONE);
                }

                String host = source.hostSummary();
                String timeStr = formatArchiveTime(item.archivedAt);
                if (host.isEmpty()) {
                    holder.meta.setText(timeStr);
                } else if (timeStr.isEmpty()) {
                    holder.meta.setText(host);
                } else {
                    holder.meta.setText(context.getString(R.string.metadata_pair, host, timeStr));
                }

                boolean inPlaylist = playlistStore.containsUri(source.uri);
                if (inPlaylist) {
                    holder.addPlaylistBtn.setText(R.string.archive_in_playlist);
                    holder.addPlaylistBtn.setTextColor(SAVED_TEXT);
                    holder.addPlaylistBtn.setBackground(shape(context, SAVED_BG, 14, 0));
                } else {
                    holder.addPlaylistBtn.setText(R.string.archive_add_to_playlist);
                    holder.addPlaylistBtn.setTextColor(FOREGROUND);
                    holder.addPlaylistBtn.setBackground(shape(context, SURFACE_SUBTLE, 14, BORDER));
                }

                holder.addPlaylistBtn.setOnClickListener(v -> addSingleToPlaylist(source, false));
                holder.playNowBtn.setOnClickListener(v -> addSingleToPlaylist(source, true));
                holder.deleteBtn.setOnClickListener(v -> confirmDeleteVideo(item));
                return convertView;
            }
        };
        detailListView.setAdapter(detailAdapter);
        bodyHost.addView(detailListView, new FrameLayout.LayoutParams(MATCH, MATCH));

        detailPage.addView(bodyHost, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(detailPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void refreshDetailPage(VideoCategory category) {
        String targetCatId = openCategoryId;
        if (targetCatId == null) {
            return;
        }
        boolean all = ALL_CATEGORIES.equals(targetCatId);
        editRuleBtn.setVisibility(all ? GONE : VISIBLE);
        detailRuleStrip.setVisibility(all ? GONE : VISIBLE);
        if (!all && category != null) detailRuleText.setText(formatCategoryRuleSummary(category));
        detailSearchInput.setHint(all ? R.string.archive_search_all_hint : R.string.archive_search_hint);
        updateFilterChipsUi();

        int gen = detailLoadGen.incrementAndGet();
        String query = detailSearchInput.getText() == null ? "" : detailSearchInput.getText().toString().trim();
        LibraryFilterSort.FilterState stateSnapshot = filterState;

        ARCHIVE_WORKER.execute(() -> {
            Map<String, String> names = new LinkedHashMap<>();
            for (VideoCategory c : archiveStore.getCategories()) {
                names.put(c.id, c.name);
            }
            List<ArchivedVideo> loaded = all
                    ? archiveStore.getAllVideos()
                    : archiveStore.getVideosInCategory(targetCatId, "");
            LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, true);
            List<LibraryFilterSort.ItemMeta<ArchivedVideo>> items = buildArchiveItemMetas(loaded, names, all, metaSnap);
            List<LibraryFilterSort.DomainCount> domains = LibraryFilterSort.extractTopDomains(items, 12);
            List<ArchivedVideo> filtered = LibraryFilterSort.apply(items, stateSnapshot, query);

            post(() -> {
                if (gen != detailLoadGen.get() || !targetCatId.equals(openCategoryId)) {
                    return;
                }
                categoryNames.clear();
                categoryNames.putAll(names);
                detailVideos = loaded;
                cachedEntriesByKey = metaSnap.cacheEntriesByKey;
                detailTopDomains = domains;
                bindFilteredDetailResult(filtered, query, all);
            });
        });
    }

    private void applyDetailFilterAsync() {
        String targetCatId = openCategoryId;
        if (targetCatId == null) {
            return;
        }
        boolean all = ALL_CATEGORIES.equals(targetCatId);
        String query = detailSearchInput.getText() == null ? "" : detailSearchInput.getText().toString().trim();
        detailSearchClearBtn.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        List<ArchivedVideo> videosSnapshot = detailVideos;
        Map<String, String> namesSnapshot = new LinkedHashMap<>(categoryNames);
        LibraryFilterSort.FilterState stateSnapshot = filterState;
        int gen = detailLoadGen.incrementAndGet();

        ARCHIVE_WORKER.execute(() -> {
            LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, true);
            List<LibraryFilterSort.ItemMeta<ArchivedVideo>> items =
                    buildArchiveItemMetas(videosSnapshot, namesSnapshot, all, metaSnap);
            List<LibraryFilterSort.DomainCount> domains = LibraryFilterSort.extractTopDomains(items, 12);
            List<ArchivedVideo> filtered = LibraryFilterSort.apply(items, stateSnapshot, query);

            post(() -> {
                if (gen != detailLoadGen.get() || !targetCatId.equals(openCategoryId)) {
                    return;
                }
                cachedEntriesByKey = metaSnap.cacheEntriesByKey;
                detailTopDomains = domains;
                bindFilteredDetailResult(filtered, query, all);
            });
        });
    }

    private List<LibraryFilterSort.ItemMeta<ArchivedVideo>> buildArchiveItemMetas(
            List<ArchivedVideo> videos, Map<String, String> names, boolean allCategories,
            LibraryMetadataHelper.Snapshot metaSnap) {
        List<LibraryFilterSort.ItemMeta<ArchivedVideo>> result = new ArrayList<>(videos.size());
        for (ArchivedVideo video : videos) {
            if (video == null || video.source == null) {
                continue;
            }
            VideoSource source = video.source;
            String catName = allCategories ? names.getOrDefault(video.categoryId, "") : "";
            String file = source.uri == null ? null : source.uri.getLastPathSegment();
            String extra = video.matchedKeyword + " " + catName + " " + (file == null ? "" : file)
                    + " " + source.hostSummary();
            LibraryMetadataHelper.WatchProgress wp = metaSnap.watchProgressFor(source);
            boolean watchFinished = wp != null && wp.isFinished();
            double progressRatio = wp == null ? 0.0 : wp.progressRatio();
            long durationMs = metaSnap.knownDurationMs(source);
            boolean cachedReady = source.isNetwork() && metaSnap.readyCacheKeys.contains(cachedKeyFor(source));
            String host = LibraryMetadataHelper.effectiveHost(source);
            result.add(new LibraryFilterSort.ItemMeta<>(
                    video,
                    source.title,
                    extra,
                    source.formatBadge(),
                    host,
                    !source.isNetwork(),
                    cachedReady,
                    watchFinished,
                    progressRatio,
                    durationMs,
                    video.archivedAt,
                    0.0));
        }
        return result;
    }

    private void bindFilteredDetailResult(List<ArchivedVideo> filtered, String query, boolean all) {
        detailSearchClearBtn.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        visibleVideos.clear();
        visibleVideos.addAll(filtered);
        detailAdapter.notifyDataSetChanged();
        String title = all ? context.getString(R.string.archive_all)
                : categoryNames.getOrDefault(openCategoryId, "");
        boolean hasFilter = !query.isEmpty() || filterState.hasActiveFilters();
        detailHeaderTitle.setText(!hasFilter
                ? context.getString(R.string.archive_count_title, title, detailVideos.size())
                : context.getString(R.string.archive_filter_title, title, visibleVideos.size(), detailVideos.size()));
        detailAddAllBtn.setVisibility(visibleVideos.isEmpty() ? GONE : VISIBLE);
        detailSearchWrap.setVisibility(detailVideos.isEmpty() ? GONE : VISIBLE);
        if (visibleVideos.isEmpty()) {
            detailListView.setVisibility(GONE);
            detailEmptyView.setVisibility(VISIBLE);
            detailEmptyView.setText(detailVideos.isEmpty() ? R.string.archive_detail_empty : R.string.archive_detail_no_match);
        } else {
            detailListView.setVisibility(VISIBLE);
            detailEmptyView.setVisibility(GONE);
        }
        updateFilterChipsUi();
    }

    private Button compactChipButton() {
        Button btn = new Button(context);
        btn.setTextSize(11);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setMinHeight(0);
        btn.setMinWidth(0);
        btn.setMinimumHeight(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        btn.setStateListAnimator(null);
        return btn;
    }

    private LinearLayout.LayoutParams chipLayoutParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
        lp.setMarginEnd(dp(context, 6));
        return lp;
    }

    private void styleChip(Button btn, boolean active, String label) {
        btn.setText(label);
        btn.setTextColor(active ? ON_ACCENT : SECONDARY);
        btn.setBackground(shape(context, active ? ACCENT : PANEL, 99, active ? 0 : BORDER));
    }

    private void updateFilterChipsUi() {
        if (sortChipBtn == null) {
            return;
        }
        String sortLabel = switch (filterState.sortOrder) {
            case DURATION_DESC -> context.getString(R.string.lib_sort_duration);
            case TITLE_ASC -> context.getString(R.string.lib_sort_az);
            case WATCH_PROGRESS -> context.getString(R.string.lib_sort_progress);
            default -> context.getString(R.string.lib_sort_newest);
        };
        boolean customSort = filterState.sortOrder != LibraryFilterSort.SortOrder.NEWEST;
        sortChipBtn.setText(context.getString(R.string.lib_sort_prefix, sortLabel) + " ▾");
        sortChipBtn.setTextColor(customSort ? ON_ACCENT : ACCENT);
        sortChipBtn.setBackground(shape(context, customSort ? ACCENT : ACCENT_SOFT, 99, 0));

        styleChip(cachedChipBtn, filterState.cachedOnly, context.getString(R.string.lib_filter_cached));
        styleChip(unwatchedChipBtn, filterState.unwatchedOnly, context.getString(R.string.lib_filter_unwatched));

        String durLabel = switch (filterState.durationBucket) {
            case SHORT -> context.getString(R.string.lib_filter_dur_short);
            case MEDIUM -> context.getString(R.string.lib_filter_dur_medium);
            case LONG -> context.getString(R.string.lib_filter_dur_long);
            case ALL -> context.getString(R.string.lib_filter_duration) + " ▾";
        };
        styleChip(durationChipBtn, filterState.durationBucket != LibraryFilterSort.DurationBucket.ALL, durLabel);

        String fmtLabel = switch (filterState.formatFilter) {
            case HLS -> context.getString(R.string.lib_filter_fmt_hls);
            case MP4 -> context.getString(R.string.lib_filter_fmt_mp4);
            case LOCAL -> context.getString(R.string.lib_filter_fmt_local);
            case ALL -> context.getString(R.string.lib_filter_format) + " ▾";
        };
        styleChip(formatChipBtn, filterState.formatFilter != LibraryFilterSort.FormatFilter.ALL, fmtLabel);

        String domLabel = filterState.domainFilter.isEmpty()
                ? context.getString(R.string.lib_filter_domain) + " ▾"
                : filterState.domainFilter;
        styleChip(domainChipBtn, !filterState.domainFilter.isEmpty(), domLabel);

        resetFilterBtn.setVisibility(filterState.isDefault() ? GONE : VISIBLE);
    }

    private void showSortPickerDialog() {
        LibraryFilterSort.SortOrder[] options = {
                LibraryFilterSort.SortOrder.NEWEST,
                LibraryFilterSort.SortOrder.DURATION_DESC,
                LibraryFilterSort.SortOrder.TITLE_ASC,
                LibraryFilterSort.SortOrder.WATCH_PROGRESS
        };
        String[] labels = {
                context.getString(R.string.lib_sort_newest),
                context.getString(R.string.lib_sort_duration),
                context.getString(R.string.lib_sort_az),
                context.getString(R.string.lib_sort_progress)
        };
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == filterState.sortOrder) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_sort_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    filterState = filterState.withSortOrder(options[which]);
                    updateFilterChipsUi();
                    applyDetailFilterAsync();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showDurationPickerDialog() {
        LibraryFilterSort.DurationBucket[] options = {
                LibraryFilterSort.DurationBucket.ALL,
                LibraryFilterSort.DurationBucket.SHORT,
                LibraryFilterSort.DurationBucket.MEDIUM,
                LibraryFilterSort.DurationBucket.LONG
        };
        String[] labels = {
                context.getString(R.string.lib_filter_dur_all),
                context.getString(R.string.lib_filter_dur_short),
                context.getString(R.string.lib_filter_dur_medium),
                context.getString(R.string.lib_filter_dur_long)
        };
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == filterState.durationBucket) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_duration)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    filterState = filterState.withDurationBucket(options[which]);
                    updateFilterChipsUi();
                    applyDetailFilterAsync();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showFormatPickerDialog() {
        LibraryFilterSort.FormatFilter[] options = {
                LibraryFilterSort.FormatFilter.ALL,
                LibraryFilterSort.FormatFilter.HLS,
                LibraryFilterSort.FormatFilter.MP4,
                LibraryFilterSort.FormatFilter.LOCAL
        };
        String[] labels = {
                context.getString(R.string.lib_filter_fmt_all),
                context.getString(R.string.lib_filter_fmt_hls),
                context.getString(R.string.lib_filter_fmt_mp4),
                context.getString(R.string.lib_filter_fmt_local)
        };
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == filterState.formatFilter) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_format)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    filterState = filterState.withFormatFilter(options[which]);
                    updateFilterChipsUi();
                    applyDetailFilterAsync();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showDomainPickerDialog() {
        List<String> domainValues = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        domainValues.add("");
        labels.add(context.getString(R.string.lib_filter_domain_all));
        for (LibraryFilterSort.DomainCount dc : detailTopDomains) {
            domainValues.add(dc.domain);
            labels.add(context.getString(R.string.lib_filter_domain_item, dc.domain, dc.count));
        }
        int checked = Math.max(0, domainValues.indexOf(filterState.domainFilter));
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_domain)
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    filterState = filterState.withDomainFilter(domainValues.get(which));
                    updateFilterChipsUi();
                    applyDetailFilterAsync();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String cachedKeyFor(VideoSource source) {
        if (source == null || source.uri == null) {
            return "";
        }
        String raw = source.uri.toString();
        String cached = urlKeyCache.get(raw);
        if (cached != null) {
            return cached;
        }
        String computed = VideoCacheKey.keyFor(source);
        if (urlKeyCache.size() >= 2048) {
            urlKeyCache.clear();
        }
        urlKeyCache.put(raw, computed);
        return computed;
    }

    private void addSingleToPlaylist(VideoSource source, boolean openPlayerNow) {
        if (source == null) {
            return;
        }
        if (openPlayerNow) {
            playlistStore.addOrStage(source);
            callbacks.onArchivedVideoQueued(true);
            return;
        }
        boolean added = playlistStore.add(source, false);
        callbacks.onArchivedVideoQueued(false);
        Toast.makeText(context,
                added ? R.string.archive_added_one_to_playlist : R.string.archive_already_in_playlist,
                Toast.LENGTH_SHORT).show();
    }

    private void addAllVisibleToPlaylist() {
        if (visibleVideos.isEmpty()) {
            return;
        }
        List<VideoSource> batch = new ArrayList<>(visibleVideos.size());
        for (ArchivedVideo item : visibleVideos) {
            if (item != null && item.source != null) {
                batch.add(item.source);
            }
        }
        List<VideoSource> newlyAdded = playlistStore.addAll(batch, false);
        callbacks.onArchivedVideoQueued(false);
        if (newlyAdded.isEmpty()) {
            Toast.makeText(context, R.string.archive_all_already_in_playlist, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(context,
                    context.getString(R.string.archive_added_many_to_playlist, newlyAdded.size()),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void scanExistingListsIntoCurrentCategory() {
        VideoCategory category = archiveStore.findCategoryById(openCategoryId);
        if (category == null) {
            return;
        }
        Set<String> alreadySaved = new LinkedHashSet<>();
        for (ArchivedVideo video : archiveStore.getVideosInCategory(category.id, "")) {
            alreadySaved.add(CategoryArchiveStore.dedupeKeyOf(video.source));
        }
        List<VideoSource> candidates = new ArrayList<>(playlistStore.getAll());
        for (DiscoveredVideo item : discoveryStore.getActiveItems()) {
            if (item != null && item.source != null) candidates.add(item.source);
        }
        LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, false);
        List<VideoSource> matches = new ArrayList<>();
        List<String> matchedRules = new ArrayList<>();
        for (VideoSource source : candidates) {
            long dur = metaSnap.knownDurationMs(source);
            String matched = category.matchSource(source, dur);
            if (matched != null && alreadySaved.add(CategoryArchiveStore.dedupeKeyOf(source))) {
                matches.add(source);
                matchedRules.add(matched);
            }
        }
        if (matches.isEmpty()) {
            Toast.makeText(context, R.string.archive_scan_existing_none, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[matches.size()];
        boolean[] selected = new boolean[matches.size()];
        for (int i = 0; i < matches.size(); i++) {
            VideoSource source = matches.get(i);
            String file = source.uri.getLastPathSegment();
            labels[i] = source.title + "\n" + context.getString(R.string.archive_matched_badge,
                    matchedRules.get(i)) + (file == null ? "" : " · " + file);
            selected[i] = true;
        }
        new AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.archive_match_preview, category.name, matches.size()))
                .setMultiChoiceItems(labels, selected, (dialog, which, checked) -> selected[which] = checked)
                .setPositiveButton(R.string.archive_confirm_selection, (dialog, which) -> {
                    List<VideoSource> chosen = new ArrayList<>();
                    for (int i = 0; i < selected.length; i++) {
                        if (selected[i]) chosen.add(matches.get(i));
                    }
                    if (chosen.isEmpty()) return;
                    int added = archiveStore.archiveBatch(category.id, chosen, true);
                    Toast.makeText(context, context.getString(R.string.archive_scan_existing_done, added),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- Dialogs ----

    private void showCategoryEditorDialog(VideoCategory existing) {
        ScrollView scroll = new ScrollView(context);
        LinearLayout form = column(context);
        int pad = dp(context, 18);
        form.setPadding(pad, dp(context, 12), pad, dp(context, 8));

        EditText nameInput = new EditText(context);
        nameInput.setHint(R.string.archive_category_name_hint);
        nameInput.setSingleLine(true);
        if (existing != null) {
            nameInput.setText(existing.name);
        }
        form.addView(nameInput, new LinearLayout.LayoutParams(MATCH, WRAP));

        EditText keywordsInput = new EditText(context);
        keywordsInput.setHint(R.string.archive_category_keywords_hint);
        keywordsInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        keywordsInput.setMaxLines(4);
        if (existing != null) {
            keywordsInput.setText(VideoCategory.formatKeywords(existing.keywords));
        }
        LinearLayout.LayoutParams kwLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        kwLp.topMargin = dp(context, 10);
        form.addView(keywordsInput, kwLp);

        TextView syntaxHint = text(context, 11, SECONDARY);
        syntaxHint.setText(R.string.rule_syntax_hint);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hintLp.topMargin = dp(context, 4);
        form.addView(syntaxHint, hintLp);

        LinearLayout previewActionRow = row(context);
        previewActionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams paLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        paLp.topMargin = dp(context, 8);

        Button previewBtn = button(context, R.string.rule_preview_btn, false);
        previewBtn.setTextSize(12);
        previewBtn.setTextColor(ACCENT);
        previewBtn.setBackground(shape(context, ACCENT_SOFT, 14, 0));
        previewBtn.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        previewActionRow.addView(previewBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 30)));
        form.addView(previewActionRow, paLp);

        TextView previewResultText = text(context, 11, FOREGROUND);
        previewResultText.setBackground(shape(context, SURFACE_SUBTLE, 10, BORDER));
        previewResultText.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        previewResultText.setVisibility(GONE);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        prLp.topMargin = dp(context, 6);
        form.addView(previewResultText, prLp);

        previewBtn.setOnClickListener(v -> {
            String draftName = nameInput.getText().toString().trim();
            List<String> draftRules = VideoCategory.parseKeywords(keywordsInput.getText().toString());
            VideoCategory draftCat = new VideoCategory("preview", draftName, draftRules, true, 0, 1L, 1L);
            List<String> effective = draftCat.effectiveKeywords();
            if (effective.isEmpty()) {
                Toast.makeText(context, R.string.archive_category_name_empty, Toast.LENGTH_SHORT).show();
                return;
            }
            previewResultText.setVisibility(VISIBLE);
            previewResultText.setText(R.string.rule_preview_scanning);
            List<String> invalidRegexes = RuleMatcher.findInvalidRegexes(effective);

            ARCHIVE_WORKER.execute(() -> {
                LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, false);
                Map<String, VideoSource> uniquePool = new LinkedHashMap<>();
                for (ArchivedVideo av : archiveStore.getAllVideos()) {
                    if (av != null && av.source != null) {
                        uniquePool.putIfAbsent(CategoryArchiveStore.dedupeKeyOf(av.source), av.source);
                    }
                }
                for (VideoSource s : playlistStore.getAll()) {
                    if (s != null) {
                        uniquePool.putIfAbsent(CategoryArchiveStore.dedupeKeyOf(s), s);
                    }
                }
                for (DiscoveredVideo dv : discoveryStore.getActiveItems()) {
                    if (dv != null && dv.source != null) {
                        uniquePool.putIfAbsent(CategoryArchiveStore.dedupeKeyOf(dv.source), dv.source);
                    }
                }
                int total = uniquePool.size();
                int hitCount = 0;
                List<String> sampleTitles = new ArrayList<>(5);
                for (VideoSource source : uniquePool.values()) {
                    long dur = metaSnap.knownDurationMs(source);
                    if (draftCat.matchSource(source, dur) != null) {
                        hitCount++;
                        if (sampleTitles.size() < 5) {
                            sampleTitles.add(source.title);
                        }
                    }
                }
                final int finalHits = hitCount;
                post(() -> {
                    StringBuilder sb = new StringBuilder();
                    if (!invalidRegexes.isEmpty()) {
                        sb.append(context.getString(R.string.rule_preview_invalid_regex,
                                String.join(" ", invalidRegexes))).append('\n');
                    }
                    if (finalHits == 0) {
                        sb.append(context.getString(R.string.rule_preview_none, total));
                    } else {
                        sb.append(context.getString(R.string.rule_preview_result, finalHits, total));
                        for (String title : sampleTitles) {
                            sb.append("\n• ").append(title);
                        }
                    }
                    previewResultText.setText(sb.toString());
                });
            });
        });

        Switch autoSwitch = styledSwitch(
                context,
                R.string.archive_category_auto_switch,
                existing == null || existing.autoArchiveEnabled);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(MATCH, dp(context, 44));
        swLp.topMargin = dp(context, 10);
        form.addView(autoSwitch, swLp);

        scroll.addView(form, new FrameLayout.LayoutParams(MATCH, WRAP));

        new AlertDialog.Builder(context)
                .setTitle(existing == null ? R.string.archive_add_category_title : R.string.archive_edit_category_title)
                .setView(scroll)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    String name = nameInput.getText().toString().trim();
                    if (name.isEmpty()) {
                        Toast.makeText(context, R.string.archive_category_name_empty, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    List<String> keywords = VideoCategory.parseKeywords(keywordsInput.getText().toString());
                    boolean autoEnabled = autoSwitch.isChecked();
                    if (existing == null) {
                        archiveStore.createCategory(name, keywords, autoEnabled);
                    } else {
                        archiveStore.updateCategory(existing.id, name, keywords, autoEnabled);
                    }
                    Toast.makeText(context,
                            context.getString(R.string.archive_category_saved, name),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmDeleteCategory(VideoCategory category, int videoCount) {
        new AlertDialog.Builder(context)
                .setTitle(R.string.archive_title)
                .setMessage(context.getString(R.string.archive_category_delete_confirm, category.name, videoCount))
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    archiveStore.deleteCategory(category.id);
                    Toast.makeText(context,
                            context.getString(R.string.archive_category_deleted, category.name),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void chooseRows() {
        List<ArchivedVideo> rows = new ArrayList<>(visibleVideos);
        String[] names = rows.stream().map(item -> categoryNames.getOrDefault(item.categoryId, "")
                + " · " + item.source.selectionLabel()).toArray(String[]::new);
        boolean[] checked = new boolean[rows.size()];
        new AlertDialog.Builder(context).setTitle(R.string.bulk_manage)
                .setMultiChoiceItems(names, checked, (d, i, value) -> checked[i] = value)
                .setNeutralButton(R.string.select_all, (d,w) -> rowActions(rows))
                .setPositiveButton(R.string.confirm, (d,w) -> {
                    List<ArchivedVideo> selected = new ArrayList<>();
                    for (int i = 0; i < rows.size(); i++) if (checked[i]) selected.add(rows.get(i));
                    if (!selected.isEmpty()) rowActions(selected);
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void rowActions(List<ArchivedVideo> rows) {
        new AlertDialog.Builder(context).setTitle(context.getString(R.string.selected_total, rows.size()))
                .setItems(new String[]{"加入待播", "复制到分类", "移动到分类", "从原分类删除"}, (d, action) -> {
                    List<VideoSource> items = new ArrayList<>();
                    for (ArchivedVideo row : rows) items.add(row.source);
                    if (action == 0) {
                        int added = playlistStore.addAll(items, false).size();
                        callbacks.onArchivedVideoQueued(false);
                        Toast.makeText(context, context.getString(R.string.archive_added_many_to_playlist, added),
                                Toast.LENGTH_SHORT).show();
                    } else if (action == 3) {
                        new AlertDialog.Builder(context).setMessage(R.string.bulk_delete_confirm)
                                .setPositiveButton(R.string.confirm, (a,b) -> deleteRows(rows))
                                .setNegativeButton(R.string.cancel, null).show();
                    } else {
                        List<VideoCategory> categories = archiveStore.getCategories();
                        new AlertDialog.Builder(context).setTitle(R.string.archive_pick_categories_title)
                                .setItems(categories.stream().map(c -> c.name).toArray(String[]::new), (a,i) -> {
                                    String id = categories.get(i).id;
                                    if (action == 1) archiveStore.archiveBatch(id, items, false);
                                    else archiveStore.changeMemberships(rows, id, false);
                                }).setNegativeButton(R.string.cancel, null).show();
                    }
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void deleteRows(List<ArchivedVideo> rows) {
        if (archiveStore.changeMemberships(rows, null, false)) {
            new AlertDialog.Builder(context).setMessage(context.getString(R.string.removed_total, rows.size()))
                    .setPositiveButton(R.string.undo, (d,w) -> archiveStore.changeMemberships(rows, null, true))
                    .setNegativeButton(R.string.overlay_close, null).show();
        }
    }

    private void confirmDeleteVideo(ArchivedVideo item) {
        VideoCategory category = archiveStore.findCategoryById(item.categoryId);
        String catName = category == null ? "" : category.name;
        String videoTitle = item.source == null ? "" : item.source.selectionLabel();
        new AlertDialog.Builder(context)
                .setTitle(R.string.archive_delete_video)
                .setMessage(context.getString(R.string.archive_delete_video_confirm, catName, videoTitle))
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    deleteRows(List.of(item));
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- Helpers ----

    private void hideKeyboard(View v) {
        InputMethodManager imm = context.getSystemService(InputMethodManager.class);
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    private static String formatArchiveTime(long millis) {
        if (millis <= 0L) {
            return "";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    private static final class VideoHolder {
        LinearLayout preview;
        final TextView title;
        final TextView formatPill;
        final TextView cachePill;
        final TextView matchPill;
        final TextView meta;
        final Button addPlaylistBtn;
        final Button playNowBtn;
        final Button deleteBtn;

        VideoHolder(TextView title, TextView formatPill, TextView cachePill, TextView matchPill, TextView meta,
                    Button addPlaylistBtn, Button playNowBtn, Button deleteBtn) {
            this.title = title;
            this.formatPill = formatPill;
            this.cachePill = cachePill;
            this.matchPill = matchPill;
            this.meta = meta;
            this.addPlaylistBtn = addPlaylistBtn;
            this.playNowBtn = playNowBtn;
            this.deleteBtn = deleteBtn;
        }
    }
}
