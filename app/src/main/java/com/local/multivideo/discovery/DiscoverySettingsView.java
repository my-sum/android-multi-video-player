package com.local.multivideo.discovery;

import static com.local.multivideo.core.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.local.multivideo.R;
import com.local.multivideo.archive.ArchivedVideo;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.archive.LibraryFilterSort;
import com.local.multivideo.archive.LibraryMetadataHelper;
import com.local.multivideo.archive.RuleMatcher;
import com.local.multivideo.archive.VideoCategory;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;

import java.util.ArrayList;
import java.util.Collections;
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
 * Full-screen Web Crawl workspace embedded inside Settings (Scheme A):
 * <ol>
 *   <li>Overview screen: lists all user-added crawl webpages (seeds) with per-site video counts,
 *       keyword preferences, enable toggle, live crawl progress, and global strategy settings.</li>
 *   <li>Dedicated Webpage screen: one dedicated page per added webpage with per-site crawl trigger,
 *       search &amp; status filters, and the list of videos crawled from that webpage.
 *       Single-tap selects items (with floating batch action dock); double-tap opens the redesigned
 *       cinema preview dialog to browse videos smoothly.</li>
 * </ol>
 */
public final class DiscoverySettingsView extends FrameLayout {
    public interface Callbacks {
        void onBackToSettings();
        void onDiscoveryVideoQueued(boolean openPlayerNow);
        void onOpenUrlInBrowser(String url);
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int PAGE_BG = 0xfff5f7fa;
    private static final int NEGATIVE_BG = 0xfffff0f0;
    private static final int NEGATIVE_TEXT = 0xffd63b3b;
    private static final int POSITIVE_BG = 0xffe9f7ef;
    private static final int POSITIVE_TEXT = 0xff1e9e5a;
    private static final int SELECTED_CARD_BG = 0xfff2f6ff;
    private static final int DOCK_BG = 0xff141822;
    private static final int DOCK_TEXT = 0xfff5f7fa;
    private static final int DOCK_BTN_BG = 0x1cffffff;
    private static final int DOCK_DANGER_BG = 0x3ad63b3b;
    private static final int DOCK_DANGER_TEXT = 0xffff8f8f;
    private static final int[] ICON_TINTS = {
            0xffeaf1ff, 0xfffff2e8, 0xffeaf8f0, 0xfff3eeff
    };
    private static final int[] ICON_TEXT_COLORS = {
            0xff2f6bff, 0xffe67322, 0xff1e9e5a, 0xff7c4dff
    };

    private static final int FILTER_ALL = 0;
    private static final int FILTER_UNWATCHED = 1;
    private static final int FILTER_PLAYED = 2;
    private static final long SEARCH_DEBOUNCE_MS = 200L;
    private static final ExecutorService DISCOVERY_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "discovery-view-worker");
        t.setDaemon(true);
        return t;
    });

    private final Context context;
    private final Callbacks callbacks;
    private final DiscoveryConfigStore configStore;
    private final DiscoveryStore discoveryStore;
    private final InterestProfileStore interestStore;
    private final PlaylistStore playlistStore;
    private final CategoryArchiveStore archiveStore;
    private final VideoCacheStore cacheStore;

    private int safeLeft;
    private int safeTop;
    private int safeRight;

    // Navigation & filter state
    private String openSeedId;
    private int activeFilter = FILTER_ALL;
    private LibraryFilterSort.FilterState siteFilterState = LibraryFilterSort.FilterState.defaults();
    private List<LibraryFilterSort.DomainCount> siteTopDomains = Collections.emptyList();
    private Set<String> readyCacheKeys = Collections.emptySet();
    private final ConcurrentHashMap<String, String> urlKeyCache = new ConcurrentHashMap<>();
    private final AtomicInteger overviewLoadGen = new AtomicInteger(0);
    private final AtomicInteger siteLoadGen = new AtomicInteger(0);
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private final List<DiscoveredVideo> visibleSiteVideos = new ArrayList<>();
    private final Runnable debouncedSearchRunnable = () -> {
        if (openSeedId != null) {
            refreshSiteVideoList();
        }
    };

    // Overview views
    private LinearLayout overviewPage;
    private LinearLayout overviewHeader;
    private TextView overviewSubText;
    private LinearLayout overviewTaskHost;
    private DiscoveryProgressView overviewProgressView;
    private TextView overviewSummaryStats;
    private Button overviewScanAllBtn;
    private TextView seedSectionTitle;
    private LinearLayout seedsContainer;

    // Dedicated Site Page views
    private FrameLayout sitePage;
    private LinearLayout siteHeader;
    private TextView siteHeaderTitle;
    private TextView siteHeaderUrl;
    private Button siteCrawlBtn;
    private LinearLayout siteTaskHost;
    private DiscoveryProgressView siteProgressView;
    private TextView siteHeroStats;
    private TextView siteHeroAutoBadge;
    private LinearLayout siteHeroKeywords;
    private EditText siteSearchInput;
    private ImageButton siteSearchClearBtn;
    private Button filterAllBtn;
    private Button filterUnwatchedBtn;
    private Button filterPlayedBtn;
    private Button siteSortChipBtn;
    private Button siteCachedChipBtn;
    private Button siteUnwatchedChipBtn;
    private Button siteDurationChipBtn;
    private Button siteFormatChipBtn;
    private Button siteDomainChipBtn;
    private Button siteResetFilterBtn;
    private ListView siteListView;
    private TextView siteEmptyView;
    private BaseAdapter siteAdapter;

    // Floating Selection Dock
    private LinearLayout selectionDock;
    private TextView selCountText;
    private TextView selAllLink;

    private final DiscoveryConfigStore.Listener configListener = () -> post(this::refresh);
    private final DiscoveryStore.Listener storeListener = () -> post(this::refresh);
    private final BackgroundDiscoveryService.StatusListener statusListener = snapshot -> post(this::refreshProgressOnly);
    private final VideoCacheStore.Listener cacheListener = () -> post(() -> {
        if (openSeedId != null) {
            refreshSiteVideoList();
        }
    });

    public DiscoverySettingsView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.configStore = DiscoveryConfigStore.get(context);
        this.discoveryStore = DiscoveryStore.get(context);
        this.interestStore = InterestProfileStore.get(context);
        this.playlistStore = PlaylistStore.get(context);
        this.archiveStore = CategoryArchiveStore.get(context);
        this.cacheStore = VideoCacheStore.get(context);

        setBackgroundColor(PAGE_BG);
        buildOverviewPage();
        buildSitePage();
        showOverview();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        configStore.addListener(configListener);
        discoveryStore.addListener(storeListener);
        BackgroundDiscoveryService.addStatusListener(statusListener);
        cacheStore.addListener(cacheListener);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(debouncedSearchRunnable);
        overviewLoadGen.incrementAndGet();
        siteLoadGen.incrementAndGet();
        configStore.removeListener(configListener);
        discoveryStore.removeListener(storeListener);
        BackgroundDiscoveryService.removeStatusListener(statusListener);
        cacheStore.removeListener(cacheListener);
        super.onDetachedFromWindow();
    }

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        applyHeaderInsets(overviewHeader);
        applyHeaderInsets(siteHeader);
    }

    private void applyHeaderInsets(View header) {
        if (header != null) {
            header.setPadding(
                    safeLeft + dp(context, 12),
                    safeTop + dp(context, 10),
                    safeRight + dp(context, 12),
                    dp(context, 10));
        }
    }

    public boolean handleBackPressed() {
        if (openSeedId != null) {
            if (!selectedIds.isEmpty()) {
                selectedIds.clear();
                refreshSitePage();
                return true;
            }
            closeSitePage();
            return true;
        }
        return false;
    }

    public void resetToOverview() {
        removeCallbacks(debouncedSearchRunnable);
        siteLoadGen.incrementAndGet();
        openSeedId = null;
        selectedIds.clear();
        activeFilter = FILTER_ALL;
        siteFilterState = LibraryFilterSort.FilterState.defaults();
        siteTopDomains = Collections.emptyList();
        if (siteSearchInput != null) {
            hideKeyboard(siteSearchInput);
            siteSearchInput.setText("");
        }
        showOverview();
    }

    public void refresh() {
        if (openSeedId != null && configStore.findById(openSeedId) == null) {
            openSeedId = null;
            selectedIds.clear();
        }
        renderOverview();
        if (openSeedId != null) {
            renderSitePage();
        }
        overviewPage.setVisibility(openSeedId == null ? VISIBLE : GONE);
        sitePage.setVisibility(openSeedId != null ? VISIBLE : GONE);
    }

    private void refreshProgressOnly() {
        bindOverviewProgress();
        if (openSeedId != null) {
            bindSiteProgress();
        }
    }

    // =========================================================================
    // 1. Overview Page (List of Added Crawl Webpages)
    // =========================================================================

    private void buildOverviewPage() {
        overviewPage = column(context);
        overviewPage.setBackgroundColor(PAGE_BG);

        overviewHeader = row(context);
        overviewHeader.setBackgroundColor(TOP_BAR_BG);
        overviewHeader.setElevation(dp(context, 1));
        overviewHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(overviewHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> {
            if (callbacks != null) {
                callbacks.onBackToSettings();
            }
        });
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        overviewHeader.addView(backBtn, backLp);

        LinearLayout titleCol = column(context);
        TextView title = text(context, 17, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(R.string.discovery_workspace_title);
        titleCol.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));

        overviewSubText = text(context, 11, SECONDARY);
        overviewSubText.setSingleLine(true);
        overviewSubText.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(overviewSubText, new LinearLayout.LayoutParams(MATCH, WRAP));
        overviewHeader.addView(titleCol, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button strategyBtn = button(context, R.string.discovery_strategy_btn, false);
        strategyBtn.setTextSize(12);
        strategyBtn.setOnClickListener(v -> showStrategyDialog());
        LinearLayout.LayoutParams stratLp = new LinearLayout.LayoutParams(WRAP, dp(context, 32));
        stratLp.setMarginEnd(dp(context, 6));
        overviewHeader.addView(strategyBtn, stratLp);

        Button addSiteBtn = button(context, R.string.discovery_add_webpage, true);
        addSiteBtn.setTextSize(12);
        addSiteBtn.setOnClickListener(v -> showSeedEditorDialog(null, true));
        overviewHeader.addView(addSiteBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));

        overviewPage.addView(overviewHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        overviewPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout content = column(context);
        content.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 28));

        // Live crawl banner on overview
        overviewTaskHost = column(context);
        overviewTaskHost.setVisibility(GONE);
        overviewProgressView = new DiscoveryProgressView(context);
        overviewProgressView.setOnClickListener(v -> {
            DiscoveryEngine.RunSnapshot snap = BackgroundDiscoveryService.getLastSnapshot();
            if (snap != null && !TextUtils.isEmpty(snap.currentSeedId)
                    && configStore.findById(snap.currentSeedId) != null) {
                openSitePage(snap.currentSeedId);
            }
        });
        overviewTaskHost.addView(overviewProgressView, new LinearLayout.LayoutParams(MATCH, WRAP));

        Button overviewStopBtn = button(context, R.string.discovery_stop_scan, false);
        overviewStopBtn.setTextSize(12);
        overviewStopBtn.setTextColor(NEGATIVE_TEXT);
        overviewStopBtn.setBackground(shape(context, NEGATIVE_BG, 20, 0));
        overviewStopBtn.setOnClickListener(v -> BackgroundDiscoveryService.stopRunning(context));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(MATCH, dp(context, 34));
        stopLp.topMargin = dp(context, 8);
        overviewTaskHost.addView(overviewStopBtn, stopLp);

        LinearLayout.LayoutParams taskHostLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        taskHostLp.bottomMargin = dp(context, 12);
        content.addView(overviewTaskHost, taskHostLp);

        // Summary strip
        LinearLayout summaryCard = row(context);
        summaryCard.setBackground(shape(context, PANEL, 14, BORDER));
        summaryCard.setPadding(dp(context, 12), dp(context, 10), dp(context, 10), dp(context, 10));

        overviewSummaryStats = text(context, 12, FOREGROUND);
        summaryCard.addView(overviewSummaryStats, new LinearLayout.LayoutParams(0, WRAP, 1f));

        overviewScanAllBtn = button(context, R.string.discovery_crawl_all, false);
        overviewScanAllBtn.setTextSize(11);
        overviewScanAllBtn.setTextColor(ACCENT);
        overviewScanAllBtn.setBackground(shape(context, ACCENT_SOFT, 16, 0));
        overviewScanAllBtn.setOnClickListener(v -> toggleGlobalScan());
        summaryCard.addView(overviewScanAllBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 30)));

        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        sumLp.bottomMargin = dp(context, 12);
        content.addView(summaryCard, sumLp);

        // Section title row
        LinearLayout sectionRow = row(context);
        seedSectionTitle = text(context, 12, SECONDARY);
        seedSectionTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        sectionRow.addView(seedSectionTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView tapHint = text(context, 11, SECONDARY);
        tapHint.setText(R.string.discovery_tap_card_hint);
        sectionRow.addView(tapHint, new LinearLayout.LayoutParams(WRAP, WRAP));

        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        secLp.bottomMargin = dp(context, 8);
        secLp.setMarginStart(dp(context, 4));
        secLp.setMarginEnd(dp(context, 4));
        content.addView(sectionRow, secLp);

        seedsContainer = column(context);
        content.addView(seedsContainer, new LinearLayout.LayoutParams(MATCH, WRAP));

        scroll.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
        overviewPage.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(overviewPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void showOverview() {
        overviewPage.setVisibility(VISIBLE);
        sitePage.setVisibility(GONE);
        renderOverview();
    }

    private void renderOverview() {
        bindOverviewProgress();
        int gen = overviewLoadGen.incrementAndGet();
        DISCOVERY_WORKER.execute(() -> {
            List<DiscoverySeed> seeds = configStore.getAll();
            Map<String, DiscoveryStore.SeedVideoStats> statsBySeed = discoveryStore.getActiveStatsBySeed();
            int totalVideos = discoveryStore.getActiveCount();
            int totalUnwatched = discoveryStore.getUnwatchedCount();
            post(() -> {
                if (gen != overviewLoadGen.get()) {
                    return;
                }
                overviewSubText.setText(context.getString(R.string.discovery_overview_sub, seeds.size(), totalUnwatched));
                overviewSummaryStats.setText(context.getString(R.string.discovery_overview_stats, totalVideos, totalUnwatched));
                seedSectionTitle.setText(context.getString(R.string.discovery_webpages_section, seeds.size()));
                bindOverviewProgress();
                renderSiteCards(seeds, statsBySeed);
            });
        });
    }

    private void bindOverviewProgress() {
        boolean running = BackgroundDiscoveryService.isRunning();
        if (running) {
            overviewTaskHost.setVisibility(VISIBLE);
            overviewProgressView.bind(BackgroundDiscoveryService.getLastSnapshot());
            overviewScanAllBtn.setText(R.string.discovery_stop_scan);
            overviewScanAllBtn.setTextColor(NEGATIVE_TEXT);
            overviewScanAllBtn.setBackground(shape(context, NEGATIVE_BG, 16, 0));
        } else {
            overviewTaskHost.setVisibility(GONE);
            overviewScanAllBtn.setText(R.string.discovery_crawl_all);
            overviewScanAllBtn.setTextColor(ACCENT);
            overviewScanAllBtn.setBackground(shape(context, ACCENT_SOFT, 16, 0));
        }
    }

    private void renderSiteCards(List<DiscoverySeed> seeds, Map<String, DiscoveryStore.SeedVideoStats> statsBySeed) {
        seedsContainer.removeAllViews();
        if (seeds.isEmpty()) {
            LinearLayout emptyCard = column(context);
            emptyCard.setBackground(shape(context, PANEL, 16, BORDER));
            emptyCard.setGravity(Gravity.CENTER_HORIZONTAL);
            emptyCard.setPadding(dp(context, 20), dp(context, 32), dp(context, 20), dp(context, 28));

            TextView emptyText = text(context, 13, SECONDARY);
            emptyText.setGravity(Gravity.CENTER);
            emptyText.setText(R.string.discovery_webpages_empty);
            emptyCard.addView(emptyText, new LinearLayout.LayoutParams(MATCH, WRAP));

            Button cta = button(context, R.string.discovery_add_webpage, true);
            cta.setOnClickListener(v -> showSeedEditorDialog(null, true));
            LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(WRAP, dp(context, 36));
            ctaLp.topMargin = dp(context, 14);
            emptyCard.addView(cta, ctaLp);

            seedsContainer.addView(emptyCard, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }

        DiscoveryEngine.RunSnapshot snap = BackgroundDiscoveryService.getLastSnapshot();
        String crawlingSeedId = (BackgroundDiscoveryService.isRunning() && snap != null) ? snap.currentSeedId : "";

        for (int i = 0; i < seeds.size(); i++) {
            DiscoverySeed seed = seeds.get(i);
            DiscoveryStore.SeedVideoStats stats = statsBySeed.get(seed.id);
            int total = stats == null ? 0 : stats.totalCount;
            int unwatched = stats == null ? 0 : stats.unwatchedCount;
            boolean isCrawlingThis = !TextUtils.isEmpty(crawlingSeedId) && crawlingSeedId.equals(seed.id);

            LinearLayout card = column(context);
            card.setBackground(shape(context, PANEL, 16, isCrawlingThis ? ACCENT : BORDER));
            card.setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 10));
            card.setOnClickListener(v -> openSitePage(seed.id));

            // Top row: avatar + title/url + switch + chevron
            LinearLayout top = row(context);
            int tintBg = ICON_TINTS[i % ICON_TINTS.length];
            int tintFg = ICON_TEXT_COLORS[i % ICON_TEXT_COLORS.length];
            String initial = seed.name.isEmpty() ? "W" : seed.name.substring(0, 1).toUpperCase(Locale.ROOT);

            TextView avatar = text(context, 15, tintFg);
            avatar.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            avatar.setGravity(Gravity.CENTER);
            avatar.setText(initial);
            avatar.setBackground(shape(context, tintBg, 12, 0));
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(context, 38), dp(context, 38));
            avLp.setMarginEnd(dp(context, 10));
            top.addView(avatar, avLp);

            LinearLayout metaCol = column(context);
            LinearLayout nameRow = row(context);
            TextView nameView = text(context, 14, FOREGROUND);
            nameView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setText(seed.name);
            nameRow.addView(nameView, new LinearLayout.LayoutParams(0, WRAP, 1f));

            if (isCrawlingThis) {
                TextView livePill = pillBadge(context.getString(R.string.discovery_crawling_badge),
                        ACCENT_SOFT, ACCENT, 0);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
                lp.setMarginStart(dp(context, 6));
                nameRow.addView(livePill, lp);
            }
            metaCol.addView(nameRow, new LinearLayout.LayoutParams(MATCH, WRAP));

            TextView urlView = text(context, 11, SECONDARY);
            urlView.setSingleLine(true);
            urlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            urlView.setText(seed.startUrl);
            LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            uLp.topMargin = dp(context, 2);
            metaCol.addView(urlView, uLp);

            top.addView(metaCol, new LinearLayout.LayoutParams(0, WRAP, 1f));

            Switch enableSwitch = styledSwitch(context, R.string.app_name, seed.enabled);
            enableSwitch.setText("");
            enableSwitch.setOnCheckedChangeListener((b, checked) -> configStore.setEnabled(seed.id, checked));
            LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
            swLp.setMarginStart(dp(context, 6));
            top.addView(enableSwitch, swLp);

            TextView chevron = text(context, 18, SECONDARY);
            chevron.setText("›");
            LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(WRAP, WRAP);
            chLp.setMarginStart(dp(context, 4));
            top.addView(chevron, chLp);

            card.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

            // Keyword chips
            if (!seed.preferKeywords.isEmpty() || !seed.blockKeywords.isEmpty()) {
                LinearLayout kwRow = row(context);
                LinearLayout.LayoutParams kwLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                kwLp.topMargin = dp(context, 8);
                int shown = 0;
                for (String kw : seed.preferKeywords) {
                    if (shown >= 3) break;
                    TextView chip = pillBadge("+ " + kw, ACCENT_SOFT, ACCENT, 0);
                    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    cp.setMarginEnd(dp(context, 5));
                    kwRow.addView(chip, cp);
                    shown++;
                }
                for (String kw : seed.blockKeywords) {
                    if (shown >= 5) break;
                    TextView chip = pillBadge("- " + kw, NEGATIVE_BG, NEGATIVE_TEXT, 0);
                    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(WRAP, WRAP);
                    cp.setMarginEnd(dp(context, 5));
                    kwRow.addView(chip, cp);
                    shown++;
                }
                card.addView(kwRow, kwLp);
            }

            // Bottom metrics divider + row
            View sep = divider(context);
            LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
            sepLp.topMargin = dp(context, 10);
            sepLp.bottomMargin = dp(context, 8);
            card.addView(sep, sepLp);

            LinearLayout bottom = row(context);
            TextView countText = text(context, 11, SECONDARY);
            countText.setText(context.getString(R.string.discovery_site_card_counts, unwatched, total));
            bottom.addView(countText, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView depthText = text(context, 11, SECONDARY);
            depthText.setText(context.getString(R.string.discovery_site_depth_meta, seed.maxDepth));
            bottom.addView(depthText, new LinearLayout.LayoutParams(WRAP, WRAP));
            card.addView(bottom, new LinearLayout.LayoutParams(MATCH, WRAP));

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                cardLp.topMargin = dp(context, 10);
            }
            seedsContainer.addView(card, cardLp);
        }
    }

    // =========================================================================
    // 2. Dedicated Webpage Crawl Page (Per-Site Header, Controls & Video List)
    // =========================================================================

    private void buildSitePage() {
        sitePage = new FrameLayout(context);
        sitePage.setBackgroundColor(PAGE_BG);

        LinearLayout mainCol = column(context);

        // Header
        siteHeader = row(context);
        siteHeader.setBackgroundColor(TOP_BAR_BG);
        siteHeader.setElevation(dp(context, 1));
        siteHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(siteHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> closeSitePage());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        siteHeader.addView(backBtn, backLp);

        LinearLayout titleCol = column(context);
        siteHeaderTitle = text(context, 16, FOREGROUND);
        siteHeaderTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        siteHeaderTitle.setSingleLine(true);
        siteHeaderTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(siteHeaderTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

        siteHeaderUrl = text(context, 11, SECONDARY);
        siteHeaderUrl.setSingleLine(true);
        siteHeaderUrl.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titleCol.addView(siteHeaderUrl, new LinearLayout.LayoutParams(MATCH, WRAP));
        siteHeader.addView(titleCol, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button configBtn = button(context, R.string.discovery_site_config_btn, false);
        configBtn.setTextSize(12);
        configBtn.setOnClickListener(v -> {
            DiscoverySeed seed = openSeedId == null ? null : configStore.findById(openSeedId);
            if (seed != null) {
                showSeedEditorDialog(seed, false);
            }
        });
        LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(WRAP, dp(context, 32));
        cfgLp.setMarginEnd(dp(context, 6));
        siteHeader.addView(configBtn, cfgLp);

        siteCrawlBtn = button(context, R.string.discovery_start_scan, true);
        siteCrawlBtn.setTextSize(12);
        siteCrawlBtn.setOnClickListener(v -> toggleCurrentSiteCrawl());
        siteHeader.addView(siteCrawlBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));

        mainCol.addView(siteHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        mainCol.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        // Top controls block (progress + hero + search + filter chips)
        LinearLayout topControls = column(context);
        topControls.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 6));

        siteTaskHost = column(context);
        siteTaskHost.setVisibility(GONE);
        siteProgressView = new DiscoveryProgressView(context);
        siteTaskHost.addView(siteProgressView, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        stLp.bottomMargin = dp(context, 8);
        topControls.addView(siteTaskHost, stLp);

        // Compact Hero Card
        LinearLayout heroCard = column(context);
        heroCard.setBackground(shape(context, PANEL, 14, BORDER));
        heroCard.setPadding(dp(context, 12), dp(context, 9), dp(context, 12), dp(context, 9));

        LinearLayout heroTop = row(context);
        siteHeroStats = text(context, 12, FOREGROUND);
        heroTop.addView(siteHeroStats, new LinearLayout.LayoutParams(0, WRAP, 1f));

        siteHeroAutoBadge = pillBadge("", POSITIVE_BG, POSITIVE_TEXT, 0);
        heroTop.addView(siteHeroAutoBadge, new LinearLayout.LayoutParams(WRAP, WRAP));
        heroCard.addView(heroTop, new LinearLayout.LayoutParams(MATCH, WRAP));

        siteHeroKeywords = row(context);
        LinearLayout.LayoutParams hkLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hkLp.topMargin = dp(context, 6);
        heroCard.addView(siteHeroKeywords, hkLp);

        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        heroLp.bottomMargin = dp(context, 8);
        topControls.addView(heroCard, heroLp);

        // Search box
        LinearLayout searchBar = row(context);
        searchBar.setBackground(shape(context, PANEL, 12, BORDER));
        searchBar.setPadding(dp(context, 10), 0, dp(context, 6), 0);

        ImageView searchIcon = new ImageView(context);
        searchIcon.setImageDrawable(new ControlIcon(context, Symbol.SEARCH, SECONDARY, 15));
        LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(dp(context, 16), dp(context, 16));
        siLp.setMarginEnd(dp(context, 6));
        searchBar.addView(searchIcon, siLp);

        siteSearchInput = new EditText(context);
        siteSearchInput.setHint(R.string.discovery_site_search_hint);
        siteSearchInput.setHintTextColor(0xff9aa1ae);
        siteSearchInput.setTextColor(FOREGROUND);
        siteSearchInput.setTextSize(13);
        siteSearchInput.setSingleLine(true);
        siteSearchInput.setBackground(null);
        siteSearchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        siteSearchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        siteSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (openSeedId != null) {
                    String q = s == null ? "" : s.toString().trim();
                    siteSearchClearBtn.setVisibility(q.isEmpty() ? GONE : VISIBLE);
                    removeCallbacks(debouncedSearchRunnable);
                    postDelayed(debouncedSearchRunnable, SEARCH_DEBOUNCE_MS);
                }
            }
        });
        searchBar.addView(siteSearchInput, new LinearLayout.LayoutParams(0, dp(context, 36), 1f));

        siteSearchClearBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        siteSearchClearBtn.setVisibility(GONE);
        siteSearchClearBtn.setOnClickListener(v -> siteSearchInput.setText(""));
        searchBar.addView(siteSearchClearBtn, new LinearLayout.LayoutParams(dp(context, 28), dp(context, 28)));

        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        sbLp.bottomMargin = dp(context, 8);
        topControls.addView(searchBar, sbLp);

        // Filter chips + gesture hint
        LinearLayout filterRow = row(context);
        filterAllBtn = filterChipButton(FILTER_ALL);
        filterUnwatchedBtn = filterChipButton(FILTER_UNWATCHED);
        filterPlayedBtn = filterChipButton(FILTER_PLAYED);

        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
        fLp.setMarginEnd(dp(context, 5));
        filterRow.addView(filterAllBtn, fLp);
        filterRow.addView(filterUnwatchedBtn, new LinearLayout.LayoutParams(fLp));
        filterRow.addView(filterPlayedBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 28)));

        View spacer = new View(context);
        filterRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView gestureHint = pillBadge(context.getString(R.string.discovery_gesture_hint),
                0xffeaedf3, SECONDARY, 0);
        filterRow.addView(gestureHint, new LinearLayout.LayoutParams(WRAP, WRAP));

        topControls.addView(filterRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Multi-dimensional filter & sort chip bar
        HorizontalScrollView multiFilterScroll = new HorizontalScrollView(context);
        multiFilterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout multiRow = row(context);
        multiRow.setPadding(0, dp(context, 7), 0, dp(context, 2));

        siteSortChipBtn = compactChipButton();
        siteSortChipBtn.setOnClickListener(v -> showSiteSortPickerDialog());
        multiRow.addView(siteSortChipBtn, multiChipLp());

        siteCachedChipBtn = compactChipButton();
        siteCachedChipBtn.setOnClickListener(v -> {
            siteFilterState = siteFilterState.withCachedOnly(!siteFilterState.cachedOnly);
            updateSiteMultiFilterChipsUi();
            refreshSiteVideoList();
        });
        multiRow.addView(siteCachedChipBtn, multiChipLp());

        siteUnwatchedChipBtn = compactChipButton();
        siteUnwatchedChipBtn.setOnClickListener(v -> {
            siteFilterState = siteFilterState.withUnwatchedOnly(!siteFilterState.unwatchedOnly);
            updateSiteMultiFilterChipsUi();
            refreshSiteVideoList();
        });
        multiRow.addView(siteUnwatchedChipBtn, multiChipLp());

        siteDurationChipBtn = compactChipButton();
        siteDurationChipBtn.setOnClickListener(v -> showSiteDurationPickerDialog());
        multiRow.addView(siteDurationChipBtn, multiChipLp());

        siteFormatChipBtn = compactChipButton();
        siteFormatChipBtn.setOnClickListener(v -> showSiteFormatPickerDialog());
        multiRow.addView(siteFormatChipBtn, multiChipLp());

        siteDomainChipBtn = compactChipButton();
        siteDomainChipBtn.setOnClickListener(v -> showSiteDomainPickerDialog());
        multiRow.addView(siteDomainChipBtn, multiChipLp());

        siteResetFilterBtn = compactChipButton();
        siteResetFilterBtn.setText(R.string.lib_filter_reset);
        siteResetFilterBtn.setTextColor(NEGATIVE_TEXT);
        siteResetFilterBtn.setBackground(shape(context, NEGATIVE_BG, 99, 0));
        siteResetFilterBtn.setVisibility(GONE);
        siteResetFilterBtn.setOnClickListener(v -> {
            siteFilterState = LibraryFilterSort.FilterState.defaults();
            updateSiteMultiFilterChipsUi();
            refreshSiteVideoList();
        });
        multiRow.addView(siteResetFilterBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 28)));

        multiFilterScroll.addView(multiRow, new FrameLayout.LayoutParams(WRAP, WRAP));
        topControls.addView(multiFilterScroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        updateSiteMultiFilterChipsUi();

        mainCol.addView(topControls, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Body host: ListView + Empty State
        FrameLayout bodyHost = new FrameLayout(context);

        siteListView = new ListView(context);
        siteListView.setDivider(null);
        siteListView.setDividerHeight(0);
        siteListView.setClipToPadding(false);
        siteListView.setPadding(dp(context, 12), dp(context, 4), dp(context, 12), dp(context, 108));
        siteListView.setSelector(android.R.color.transparent);

        siteAdapter = new SiteVideoAdapter();
        siteListView.setAdapter(siteAdapter);
        bodyHost.addView(siteListView, new FrameLayout.LayoutParams(MATCH, MATCH));

        siteEmptyView = text(context, 13, SECONDARY);
        siteEmptyView.setGravity(Gravity.CENTER);
        siteEmptyView.setPadding(dp(context, 28), dp(context, 48), dp(context, 28), dp(context, 28));
        siteEmptyView.setVisibility(GONE);
        bodyHost.addView(siteEmptyView, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));

        mainCol.addView(bodyHost, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        sitePage.addView(mainCol, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Floating Dark Selection Dock
        buildSelectionDock();
        FrameLayout.LayoutParams dockLp = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        dockLp.setMargins(dp(context, 12), 0, dp(context, 12), dp(context, 12));
        sitePage.addView(selectionDock, dockLp);

        addView(sitePage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void buildSelectionDock() {
        selectionDock = column(context);
        selectionDock.setBackground(shape(context, DOCK_BG, 16, 0x1fffffff));
        selectionDock.setElevation(dp(context, 8));
        selectionDock.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));
        selectionDock.setVisibility(GONE);

        LinearLayout topRow = row(context);
        selCountText = text(context, 12, DOCK_TEXT);
        selCountText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        topRow.addView(selCountText, new LinearLayout.LayoutParams(0, WRAP, 1f));

        selAllLink = text(context, 12, 0xff8db2ff);
        selAllLink.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        selAllLink.setText(R.string.select_all);
        selAllLink.setPadding(dp(context, 8), dp(context, 2), dp(context, 8), dp(context, 2));
        selAllLink.setOnClickListener(v -> toggleSelectAllVisible());
        topRow.addView(selAllLink, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView clearLink = text(context, 12, 0xff9aa4b8);
        clearLink.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        clearLink.setText(R.string.cancel);
        clearLink.setPadding(dp(context, 8), dp(context, 2), dp(context, 2), dp(context, 2));
        clearLink.setOnClickListener(v -> {
            selectedIds.clear();
            refreshSelectionDock();
            siteAdapter.notifyDataSetChanged();
        });
        topRow.addView(clearLink, new LinearLayout.LayoutParams(WRAP, WRAP));
        selectionDock.addView(topRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout actionRow = row(context);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        actLp.topMargin = dp(context, 8);

        Button playBtn = dockActionButton(context.getString(R.string.archive_play_now), true, false);
        playBtn.setOnClickListener(v -> runBatchPlayNow());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(context, 34), 1.15f);
        b1.setMarginEnd(dp(context, 6));
        actionRow.addView(playBtn, b1);

        Button queueBtn = dockActionButton(context.getString(R.string.preview_add_queue), false, false);
        queueBtn.setOnClickListener(v -> runBatchPromote());
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        b2.setMarginEnd(dp(context, 6));
        actionRow.addView(queueBtn, b2);

        Button archiveBtn = dockActionButton(context.getString(R.string.archive_save_to_category), false, false);
        archiveBtn.setOnClickListener(v -> runBatchArchive());
        LinearLayout.LayoutParams b3 = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        b3.setMarginEnd(dp(context, 6));
        actionRow.addView(archiveBtn, b3);

        Button dismissBtn = dockActionButton(context.getString(R.string.preview_dismiss), false, true);
        dismissBtn.setOnClickListener(v -> runBatchDismiss());
        actionRow.addView(dismissBtn, new LinearLayout.LayoutParams(0, dp(context, 34), 0.9f));

        selectionDock.addView(actionRow, actLp);
    }

    private Button dockActionButton(String label, boolean primary, boolean danger) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextSize(11);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setMinHeight(0);
        btn.setMinWidth(0);
        btn.setMinimumHeight(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(context, 4), 0, dp(context, 4), 0);
        btn.setStateListAnimator(null);
        if (primary) {
            btn.setTextColor(ON_ACCENT);
            btn.setBackground(shape(context, ACCENT, 10, 0));
        } else if (danger) {
            btn.setTextColor(DOCK_DANGER_TEXT);
            btn.setBackground(shape(context, DOCK_DANGER_BG, 10, 0));
        } else {
            btn.setTextColor(DOCK_TEXT);
            btn.setBackground(shape(context, DOCK_BTN_BG, 10, 0));
        }
        return btn;
    }

    private Button filterChipButton(int filterMode) {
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
        btn.setOnClickListener(v -> {
            activeFilter = filterMode;
            refreshSiteVideoList();
        });
        return btn;
    }

    private void openSitePage(String seedId) {
        if (seedId == null || configStore.findById(seedId) == null) {
            return;
        }
        removeCallbacks(debouncedSearchRunnable);
        openSeedId = seedId;
        selectedIds.clear();
        activeFilter = FILTER_ALL;
        siteFilterState = LibraryFilterSort.FilterState.defaults();
        siteTopDomains = Collections.emptyList();
        siteSearchInput.setText("");
        updateSiteMultiFilterChipsUi();
        overviewPage.setVisibility(GONE);
        sitePage.setVisibility(VISIBLE);
        renderSitePage();
    }

    private void closeSitePage() {
        hideKeyboard(siteSearchInput);
        removeCallbacks(debouncedSearchRunnable);
        siteLoadGen.incrementAndGet();
        openSeedId = null;
        selectedIds.clear();
        overviewPage.setVisibility(VISIBLE);
        sitePage.setVisibility(GONE);
        renderOverview();
    }

    private void refreshSitePage() {
        if (openSeedId != null) {
            renderSitePage();
        }
    }

    private void renderSitePage() {
        DiscoverySeed seed = openSeedId == null ? null : configStore.findById(openSeedId);
        if (seed == null) {
            closeSitePage();
            return;
        }
        siteHeaderTitle.setText(seed.name);
        siteHeaderUrl.setText(seed.startUrl);

        siteHeroAutoBadge.setText(seed.enabled
                ? R.string.discovery_site_auto_on
                : R.string.discovery_site_manual_only);
        siteHeroAutoBadge.setBackground(shape(context,
                seed.enabled ? POSITIVE_BG : SURFACE_SUBTLE, 8, 0));
        siteHeroAutoBadge.setTextColor(seed.enabled ? POSITIVE_TEXT : SECONDARY);

        siteHeroKeywords.removeAllViews();
        if (seed.preferKeywords.isEmpty() && seed.blockKeywords.isEmpty()) {
            siteHeroKeywords.setVisibility(GONE);
        } else {
            siteHeroKeywords.setVisibility(VISIBLE);
            int shown = 0;
            for (String kw : seed.preferKeywords) {
                if (shown >= 4) break;
                TextView chip = pillBadge("+ " + kw, ACCENT_SOFT, ACCENT, 0);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
                lp.setMarginEnd(dp(context, 4));
                siteHeroKeywords.addView(chip, lp);
                shown++;
            }
            for (String kw : seed.blockKeywords) {
                if (shown >= 6) break;
                TextView chip = pillBadge("- " + kw, NEGATIVE_BG, NEGATIVE_TEXT, 0);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
                lp.setMarginEnd(dp(context, 4));
                siteHeroKeywords.addView(chip, lp);
                shown++;
            }
        }

        bindSiteProgress();
        refreshSiteVideoList();
    }

    private void bindSiteProgress() {
        boolean running = BackgroundDiscoveryService.isRunning();
        if (running) {
            siteTaskHost.setVisibility(VISIBLE);
            siteProgressView.bind(BackgroundDiscoveryService.getLastSnapshot());
            siteCrawlBtn.setText(R.string.discovery_stop_scan);
            siteCrawlBtn.setTextColor(NEGATIVE_TEXT);
            siteCrawlBtn.setBackground(shape(context, NEGATIVE_BG, 20, 0));
        } else {
            siteTaskHost.setVisibility(GONE);
            siteCrawlBtn.setText(R.string.discovery_start_scan);
            siteCrawlBtn.setTextColor(ON_ACCENT);
            siteCrawlBtn.setBackground(shape(context, ACCENT, 20, 0));
        }
    }

    private void refreshSiteVideoList() {
        String targetSeedId = openSeedId;
        DiscoverySeed seed = targetSeedId == null ? null : configStore.findById(targetSeedId);
        if (seed == null) {
            return;
        }
        String query = siteSearchInput.getText() == null ? "" : siteSearchInput.getText().toString().trim();
        siteSearchClearBtn.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        int statusFilter = activeFilter;
        LibraryFilterSort.FilterState stateSnapshot = siteFilterState;
        int gen = siteLoadGen.incrementAndGet();

        DISCOVERY_WORKER.execute(() -> {
            List<DiscoveredVideo> allForSeed = discoveryStore.getActiveItemsBySeed(seed.id);
            LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, false);
            Map<String, Double> learnedWeights =
                    stateSnapshot.sortOrder == LibraryFilterSort.SortOrder.INTEREST_SCORE
                            ? interestStore.getWeightsForSeed(seed.id)
                            : Collections.emptyMap();

            int totalCount = allForSeed.size();
            int unwatchedCount = 0;
            Set<String> validIds = new LinkedHashSet<>();
            List<LibraryFilterSort.ItemMeta<DiscoveredVideo>> allMetas = new ArrayList<>(totalCount);
            List<LibraryFilterSort.ItemMeta<DiscoveredVideo>> statusFilteredMetas = new ArrayList<>(totalCount);

            for (DiscoveredVideo item : allForSeed) {
                if (item == null || item.source == null) {
                    continue;
                }
                validIds.add(item.id);
                if (item.status == DiscoveredVideo.Status.UNWATCHED) {
                    unwatchedCount++;
                }
                VideoSource source = item.source;
                LibraryMetadataHelper.WatchProgress wp = metaSnap.watchProgressFor(source);
                boolean watchFinished = wp != null && wp.isFinished();
                double progressRatio = wp != null
                        ? wp.progressRatio()
                        : (item.status == DiscoveredVideo.Status.PLAYED ? 0.05 : 0.0);
                long durationMs = metaSnap.knownDurationMs(source);
                boolean cachedReady = source.isNetwork() && metaSnap.readyCacheKeys.contains(cachedKeyFor(source));
                String host = LibraryMetadataHelper.effectiveHost(source);
                double interestScore = item.score;
                if (stateSnapshot.sortOrder == LibraryFilterSort.SortOrder.INTEREST_SCORE) {
                    InterestMatcher.ScoreResult live = InterestMatcher.scoreVideoSource(
                            seed, source, item.categoryContext, durationMs, learnedWeights);
                    if (!live.blocked && Double.isFinite(live.score)) {
                        interestScore = live.score;
                    }
                }
                String extra = (item.matchReason == null ? "" : item.matchReason)
                        + " " + source.hostSummary();
                LibraryFilterSort.ItemMeta<DiscoveredVideo> meta = new LibraryFilterSort.ItemMeta<>(
                        item,
                        source.title,
                        extra,
                        source.formatBadge(),
                        host,
                        !source.isNetwork(),
                        cachedReady,
                        watchFinished,
                        progressRatio,
                        durationMs,
                        item.discoveredAt,
                        interestScore);
                allMetas.add(meta);

                if (statusFilter == FILTER_UNWATCHED && item.status != DiscoveredVideo.Status.UNWATCHED) {
                    continue;
                }
                if (statusFilter == FILTER_PLAYED && item.status != DiscoveredVideo.Status.PLAYED) {
                    continue;
                }
                statusFilteredMetas.add(meta);
            }

            List<LibraryFilterSort.DomainCount> topDomains = LibraryFilterSort.extractTopDomains(allMetas, 12);
            List<DiscoveredVideo> filtered = LibraryFilterSort.apply(statusFilteredMetas, stateSnapshot, query);
            int playedCount = totalCount - unwatchedCount;
            final int finalUnwatched = unwatchedCount;

            post(() -> {
                if (gen != siteLoadGen.get() || !targetSeedId.equals(openSeedId)) {
                    return;
                }
                selectedIds.retainAll(validIds);
                readyCacheKeys = metaSnap.readyCacheKeys;
                siteTopDomains = topDomains;

                siteHeroStats.setText(context.getString(R.string.discovery_site_hero_stats,
                        finalUnwatched, totalCount, seed.maxDepth));

                styleFilterChip(filterAllBtn, activeFilter == FILTER_ALL,
                        context.getString(R.string.discovery_filter_all, totalCount));
                styleFilterChip(filterUnwatchedBtn, activeFilter == FILTER_UNWATCHED,
                        context.getString(R.string.discovery_filter_unwatched, finalUnwatched));
                styleFilterChip(filterPlayedBtn, activeFilter == FILTER_PLAYED,
                        context.getString(R.string.discovery_filter_played, playedCount));
                updateSiteMultiFilterChipsUi();

                visibleSiteVideos.clear();
                visibleSiteVideos.addAll(filtered);
                siteAdapter.notifyDataSetChanged();
                if (visibleSiteVideos.isEmpty()) {
                    siteListView.setVisibility(GONE);
                    siteEmptyView.setVisibility(VISIBLE);
                    siteEmptyView.setText(totalCount == 0
                            ? R.string.discovery_site_empty
                            : R.string.discovery_site_no_match);
                } else {
                    siteListView.setVisibility(VISIBLE);
                    siteEmptyView.setVisibility(GONE);
                }
                refreshSelectionDock();
            });
        });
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

    private LinearLayout.LayoutParams multiChipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, dp(context, 28));
        lp.setMarginEnd(dp(context, 6));
        return lp;
    }

    private void updateSiteMultiFilterChipsUi() {
        if (siteSortChipBtn == null) {
            return;
        }
        String sortLabel = switch (siteFilterState.sortOrder) {
            case INTEREST_SCORE -> context.getString(R.string.lib_sort_interest);
            case DURATION_DESC -> context.getString(R.string.lib_sort_duration);
            case TITLE_ASC -> context.getString(R.string.lib_sort_az);
            case WATCH_PROGRESS -> context.getString(R.string.lib_sort_progress);
            default -> context.getString(R.string.lib_sort_discovered);
        };
        boolean customSort = siteFilterState.sortOrder != LibraryFilterSort.SortOrder.NEWEST;
        siteSortChipBtn.setText(context.getString(R.string.lib_sort_prefix, sortLabel) + " ▾");
        siteSortChipBtn.setTextColor(customSort ? ON_ACCENT : ACCENT);
        siteSortChipBtn.setBackground(shape(context, customSort ? ACCENT : ACCENT_SOFT, 99, 0));

        styleFilterChip(siteCachedChipBtn, siteFilterState.cachedOnly,
                context.getString(R.string.lib_filter_cached));
        styleFilterChip(siteUnwatchedChipBtn, siteFilterState.unwatchedOnly,
                context.getString(R.string.lib_filter_unwatched));

        String durLabel = switch (siteFilterState.durationBucket) {
            case SHORT -> context.getString(R.string.lib_filter_dur_short);
            case MEDIUM -> context.getString(R.string.lib_filter_dur_medium);
            case LONG -> context.getString(R.string.lib_filter_dur_long);
            case ALL -> context.getString(R.string.lib_filter_duration) + " ▾";
        };
        styleFilterChip(siteDurationChipBtn,
                siteFilterState.durationBucket != LibraryFilterSort.DurationBucket.ALL, durLabel);

        String fmtLabel = switch (siteFilterState.formatFilter) {
            case HLS -> context.getString(R.string.lib_filter_fmt_hls);
            case MP4 -> context.getString(R.string.lib_filter_fmt_mp4);
            case LOCAL -> context.getString(R.string.lib_filter_fmt_local);
            case ALL -> context.getString(R.string.lib_filter_format) + " ▾";
        };
        styleFilterChip(siteFormatChipBtn,
                siteFilterState.formatFilter != LibraryFilterSort.FormatFilter.ALL, fmtLabel);

        String domLabel = siteFilterState.domainFilter.isEmpty()
                ? context.getString(R.string.lib_filter_domain) + " ▾"
                : siteFilterState.domainFilter;
        styleFilterChip(siteDomainChipBtn, !siteFilterState.domainFilter.isEmpty(), domLabel);

        siteResetFilterBtn.setVisibility(siteFilterState.isDefault() ? GONE : VISIBLE);
    }

    private void showSiteSortPickerDialog() {
        LibraryFilterSort.SortOrder[] options = {
                LibraryFilterSort.SortOrder.NEWEST,
                LibraryFilterSort.SortOrder.INTEREST_SCORE,
                LibraryFilterSort.SortOrder.DURATION_DESC,
                LibraryFilterSort.SortOrder.TITLE_ASC,
                LibraryFilterSort.SortOrder.WATCH_PROGRESS
        };
        String[] labels = {
                context.getString(R.string.lib_sort_discovered),
                context.getString(R.string.lib_sort_interest),
                context.getString(R.string.lib_sort_duration),
                context.getString(R.string.lib_sort_az),
                context.getString(R.string.lib_sort_progress)
        };
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == siteFilterState.sortOrder) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_sort_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    siteFilterState = siteFilterState.withSortOrder(options[which]);
                    updateSiteMultiFilterChipsUi();
                    refreshSiteVideoList();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showSiteDurationPickerDialog() {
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
            if (options[i] == siteFilterState.durationBucket) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_duration)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    siteFilterState = siteFilterState.withDurationBucket(options[which]);
                    updateSiteMultiFilterChipsUi();
                    refreshSiteVideoList();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showSiteFormatPickerDialog() {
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
            if (options[i] == siteFilterState.formatFilter) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_format)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    siteFilterState = siteFilterState.withFormatFilter(options[which]);
                    updateSiteMultiFilterChipsUi();
                    refreshSiteVideoList();
                    d.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showSiteDomainPickerDialog() {
        List<String> domainValues = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        domainValues.add("");
        labels.add(context.getString(R.string.lib_filter_domain_all));
        for (LibraryFilterSort.DomainCount dc : siteTopDomains) {
            domainValues.add(dc.domain);
            labels.add(context.getString(R.string.lib_filter_domain_item, dc.domain, dc.count));
        }
        int checked = Math.max(0, domainValues.indexOf(siteFilterState.domainFilter));
        new AlertDialog.Builder(context)
                .setTitle(R.string.lib_filter_domain)
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    siteFilterState = siteFilterState.withDomainFilter(domainValues.get(which));
                    updateSiteMultiFilterChipsUi();
                    refreshSiteVideoList();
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

    private void styleFilterChip(Button btn, boolean active, String label) {
        btn.setText(label);
        btn.setTextColor(active ? ON_ACCENT : SECONDARY);
        btn.setBackground(shape(context, active ? ACCENT : PANEL, 99, active ? 0 : BORDER));
    }

    private void toggleVideoSelection(String videoId) {
        if (videoId == null) {
            return;
        }
        if (!selectedIds.remove(videoId)) {
            selectedIds.add(videoId);
        }
        refreshSelectionDock();
        siteAdapter.notifyDataSetChanged();
    }

    private void toggleSelectAllVisible() {
        boolean allSelected = !visibleSiteVideos.isEmpty();
        for (DiscoveredVideo item : visibleSiteVideos) {
            if (!selectedIds.contains(item.id)) {
                allSelected = false;
                break;
            }
        }
        if (allSelected) {
            for (DiscoveredVideo item : visibleSiteVideos) {
                selectedIds.remove(item.id);
            }
        } else {
            for (DiscoveredVideo item : visibleSiteVideos) {
                selectedIds.add(item.id);
            }
        }
        refreshSelectionDock();
        siteAdapter.notifyDataSetChanged();
    }

    private void refreshSelectionDock() {
        int count = selectedIds.size();
        selectionDock.setVisibility(count > 0 ? VISIBLE : GONE);
        if (count > 0) {
            selCountText.setText(context.getString(R.string.discovery_selected_count, count));
            boolean allSelected = !visibleSiteVideos.isEmpty();
            for (DiscoveredVideo item : visibleSiteVideos) {
                if (!selectedIds.contains(item.id)) {
                    allSelected = false;
                    break;
                }
            }
            selAllLink.setText(allSelected ? R.string.cache_action_unselect_all : R.string.select_all);
        }
    }

    private List<DiscoveredVideo> collectSelectedItems() {
        if (selectedIds.isEmpty() || openSeedId == null) {
            return Collections.emptyList();
        }
        List<DiscoveredVideo> result = new ArrayList<>();
        for (DiscoveredVideo item : discoveryStore.getActiveItemsBySeed(openSeedId)) {
            if (selectedIds.contains(item.id)) {
                result.add(item);
            }
        }
        return result;
    }

    // =========================================================================
    // Batch Actions & Cinema Preview Integration
    // =========================================================================

    private void runBatchPlayNow() {
        List<DiscoveredVideo> selected = collectSelectedItems();
        if (selected.isEmpty()) return;

        List<VideoSource> rest = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            DiscoveredVideo item = selected.get(i);
            discoveryStore.markPlayed(item.id, interestStore);
            if (i == 0) {
                playlistStore.addOrStage(item.source);
            } else {
                rest.add(item.source);
            }
        }
        if (!rest.isEmpty()) {
            playlistStore.addAll(rest, true);
        }
        selectedIds.clear();
        refreshSelectionDock();
        siteAdapter.notifyDataSetChanged();
        Toast.makeText(context, context.getString(R.string.discovery_batch_play_toast, selected.size()),
                Toast.LENGTH_SHORT).show();
        if (callbacks != null) {
            callbacks.onDiscoveryVideoQueued(true);
        }
    }

    private void runBatchPromote() {
        List<DiscoveredVideo> selected = collectSelectedItems();
        if (selected.isEmpty()) return;
        for (DiscoveredVideo item : selected) {
            discoveryStore.promoteToPlaylist(item.id, playlistStore, interestStore);
        }
        selectedIds.clear();
        Toast.makeText(context, context.getString(R.string.discovery_batch_promoted_toast, selected.size()),
                Toast.LENGTH_SHORT).show();
        if (callbacks != null) {
            callbacks.onDiscoveryVideoQueued(false);
        }
        refreshSiteVideoList();
    }

    private void runBatchArchive() {
        List<DiscoveredVideo> selected = collectSelectedItems();
        if (selected.isEmpty()) return;
        List<VideoSource> sources = new ArrayList<>();
        for (DiscoveredVideo item : selected) {
            sources.add(item.source);
        }
        showArchivePicker(sources, () -> {
            selectedIds.clear();
            refreshSelectionDock();
            siteAdapter.notifyDataSetChanged();
        });
    }

    private void runBatchDismiss() {
        List<DiscoveredVideo> selected = collectSelectedItems();
        if (selected.isEmpty()) return;
        discoveryStore.hideSelected(selected, false);
        selectedIds.clear();
        refreshSiteVideoList();
        new AlertDialog.Builder(context)
                .setMessage(context.getString(R.string.removed_total, selected.size()))
                .setPositiveButton(R.string.undo, (d, w) -> {
                    discoveryStore.hideSelected(selected, true);
                    refreshSiteVideoList();
                })
                .setNegativeButton(R.string.overlay_close, null)
                .show();
    }

    private void openCinemaPreviewAt(int position) {
        if (position < 0 || position >= visibleSiteVideos.size()) {
            return;
        }
        DiscoverySeed seed = openSeedId == null ? null : configStore.findById(openSeedId);
        String siteName = seed == null ? "" : seed.name;
        List<MediaPreview.PreviewItem> previewItems = new ArrayList<>(visibleSiteVideos.size());
        for (DiscoveredVideo item : visibleSiteVideos) {
            previewItems.add(new MediaPreview.PreviewItem(
                    item.source,
                    siteName,
                    item.matchReason,
                    item.status == DiscoveredVideo.Status.PLAYED,
                    true,
                    item));
        }

        MediaPreview.previewItems(context, previewItems, position, new MediaPreview.PreviewCallbacks() {
            @Override
            public void onPlayNow(MediaPreview.PreviewItem item) {
                if (item.payload instanceof DiscoveredVideo dv) {
                    discoveryStore.markPlayed(dv.id, interestStore);
                }
                playlistStore.addOrStage(item.source);
                if (callbacks != null) {
                    callbacks.onDiscoveryVideoQueued(true);
                }
            }

            @Override
            public void onAddToPlaylist(MediaPreview.PreviewItem item) {
                if (item.payload instanceof DiscoveredVideo dv) {
                    discoveryStore.promoteToPlaylist(dv.id, playlistStore, interestStore);
                } else {
                    playlistStore.add(item.source, false);
                }
                Toast.makeText(context, R.string.discovery_promoted_toast, Toast.LENGTH_SHORT).show();
                if (callbacks != null) {
                    callbacks.onDiscoveryVideoQueued(false);
                }
            }

            @Override
            public void onArchive(MediaPreview.PreviewItem item) {
                showArchivePicker(Collections.singletonList(item.source), null);
            }

            @Override
            public void onOpenSourcePage(MediaPreview.PreviewItem item) {
                if (callbacks != null && item.source.pageUrl != null && !item.source.pageUrl.isBlank()) {
                    callbacks.onOpenUrlInBrowser(item.source.pageUrl);
                }
            }

            @Override
            public boolean onDismiss(MediaPreview.PreviewItem item) {
                if (item.payload instanceof DiscoveredVideo dv) {
                    boolean removed = discoveryStore.dismissItem(dv.id, interestStore);
                    if (removed) {
                        selectedIds.remove(dv.id);
                        Toast.makeText(context, R.string.discovery_dismissed_toast, Toast.LENGTH_SHORT).show();
                    }
                    return removed;
                }
                return false;
            }
        });
    }

    private void showArchivePicker(List<VideoSource> sources, Runnable onSaved) {
        List<VideoCategory> categories = archiveStore.getCategories();
        if (categories.isEmpty()) {
            Toast.makeText(context, R.string.archive_pick_categories_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[categories.size()];
        boolean[] checked = new boolean[categories.size()];
        Set<String> existing = sources.size() == 1
                ? archiveStore.getCategoryIdsContaining(sources.get(0))
                : Collections.emptySet();
        for (int i = 0; i < categories.size(); i++) {
            names[i] = categories.get(i).name;
            checked[i] = existing.contains(categories.get(i).id);
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.archive_pick_categories_title)
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    if (sources.size() == 1) {
                        Set<String> targetIds = new LinkedHashSet<>();
                        for (int i = 0; i < categories.size(); i++) {
                            if (checked[i]) targetIds.add(categories.get(i).id);
                        }
                        archiveStore.setVideoCategories(sources.get(0), targetIds);
                    } else {
                        for (int i = 0; i < categories.size(); i++) {
                            if (checked[i]) {
                                archiveStore.archiveBatch(categories.get(i).id, sources, false);
                            }
                        }
                    }
                    Toast.makeText(context, R.string.archive_pick_categories_saved, Toast.LENGTH_SHORT).show();
                    if (onSaved != null) {
                        onSaved.run();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // =========================================================================
    // Crawl Triggers, Seed Editor & Global Strategy Dialog
    // =========================================================================

    private void toggleGlobalScan() {
        if (BackgroundDiscoveryService.isRunning()) {
            BackgroundDiscoveryService.stopRunning(context);
            return;
        }
        if (configStore.getEnabled().isEmpty()) {
            Toast.makeText(context, R.string.discovery_scan_need_seed_toast, Toast.LENGTH_SHORT).show();
            return;
        }
        if (BackgroundDiscoveryService.startManualRun(context)) {
            Toast.makeText(context, R.string.discovery_scan_started_toast, Toast.LENGTH_SHORT).show();
            bindOverviewProgress();
        }
    }

    private void toggleCurrentSiteCrawl() {
        if (BackgroundDiscoveryService.isRunning()) {
            BackgroundDiscoveryService.stopRunning(context);
            return;
        }
        if (openSeedId == null) {
            return;
        }
        if (BackgroundDiscoveryService.startManualRun(context, openSeedId)) {
            Toast.makeText(context, R.string.discovery_scan_started_toast, Toast.LENGTH_SHORT).show();
            bindSiteProgress();
        }
    }

    private void showSeedEditorDialog(DiscoverySeed existing, boolean openPageAfterCreate) {
        ScrollView scroll = new ScrollView(context);
        LinearLayout form = column(context);
        int pad = dp(context, 16);
        form.setPadding(pad, dp(context, 10), pad, dp(context, 8));

        EditText urlInput = formEdit(R.string.discovery_seed_url_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                existing == null ? "" : existing.startUrl);
        form.addView(urlInput, new LinearLayout.LayoutParams(MATCH, WRAP));

        EditText nameInput = formEdit(R.string.discovery_seed_name_hint,
                InputType.TYPE_CLASS_TEXT,
                existing == null ? "" : existing.name);
        form.addView(nameInput, spacedFieldLp());

        EditText preferInput = formEdit(R.string.discovery_seed_prefer_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                existing == null ? "" : DiscoverySeed.formatKeywords(existing.preferKeywords));
        form.addView(preferInput, spacedFieldLp());

        EditText blockInput = formEdit(R.string.discovery_seed_block_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                existing == null ? "" : DiscoverySeed.formatKeywords(existing.blockKeywords));
        form.addView(blockInput, spacedFieldLp());

        TextView syntaxHint = text(context, 11, SECONDARY);
        syntaxHint.setText(R.string.rule_syntax_hint);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        shLp.topMargin = dp(context, 4);
        form.addView(syntaxHint, shLp);

        LinearLayout previewRow = row(context);
        LinearLayout.LayoutParams prRowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        prRowLp.topMargin = dp(context, 8);
        Button previewBtn = button(context, R.string.rule_preview_btn, false);
        previewBtn.setTextSize(12);
        previewBtn.setTextColor(ACCENT);
        previewBtn.setBackground(shape(context, ACCENT_SOFT, 14, 0));
        previewBtn.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        previewRow.addView(previewBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 30)));
        form.addView(previewRow, prRowLp);

        TextView previewText = text(context, 11, FOREGROUND);
        previewText.setBackground(shape(context, SURFACE_SUBTLE, 10, BORDER));
        previewText.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        previewText.setVisibility(GONE);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ptLp.topMargin = dp(context, 6);
        form.addView(previewText, ptLp);

        previewBtn.setOnClickListener(v -> {
            String rawUrl = urlInput.getText().toString().trim();
            String safeUrl = rawUrl.isEmpty() ? "https://preview.local/" : rawUrl;
            List<String> prefer = DiscoverySeed.parseKeywords(preferInput.getText().toString());
            List<String> block = DiscoverySeed.parseKeywords(blockInput.getText().toString());
            DiscoverySeed draftSeed = new DiscoverySeed(
                    existing == null ? "preview" : existing.id,
                    nameInput.getText().toString().trim(),
                    safeUrl,
                    prefer,
                    block,
                    DiscoverySeed.DEFAULT_MAX_DEPTH,
                    true, 1L, 1L);
            List<String> invalidRegexes = new ArrayList<>();
            invalidRegexes.addAll(RuleMatcher.findInvalidRegexes(prefer));
            invalidRegexes.addAll(RuleMatcher.findInvalidRegexes(block));

            previewText.setVisibility(VISIBLE);
            previewText.setText(R.string.rule_preview_scanning);

            DISCOVERY_WORKER.execute(() -> {
                LibraryMetadataHelper.Snapshot metaSnap = LibraryMetadataHelper.loadSnapshot(context, false);
                Map<String, Double> weights = existing == null
                        ? Collections.emptyMap()
                        : interestStore.getWeightsForSeed(existing.id);

                Map<String, VideoSource> pool = new LinkedHashMap<>();
                Map<String, String> contexts = new LinkedHashMap<>();
                List<DiscoveredVideo> seedItems = existing == null
                        ? Collections.emptyList()
                        : discoveryStore.getActiveItemsBySeed(existing.id);
                List<DiscoveredVideo> discPool = seedItems.isEmpty()
                        ? discoveryStore.getActiveItems()
                        : seedItems;
                for (DiscoveredVideo dv : discPool) {
                    if (dv != null && dv.source != null) {
                        String key = dv.source.id;
                        if (pool.putIfAbsent(key, dv.source) == null) {
                            contexts.put(key, dv.categoryContext);
                        }
                    }
                }
                if (pool.isEmpty()) {
                    for (ArchivedVideo av : archiveStore.getAllVideos()) {
                        if (av != null && av.source != null) {
                            pool.putIfAbsent(av.source.id, av.source);
                        }
                    }
                    for (VideoSource s : playlistStore.getAll()) {
                        if (s != null) {
                            pool.putIfAbsent(s.id, s);
                        }
                    }
                }
                int total = pool.size();
                int preferHits = 0;
                int blockedHits = 0;
                List<String> samples = new ArrayList<>(5);
                for (Map.Entry<String, VideoSource> entry : pool.entrySet()) {
                    VideoSource source = entry.getValue();
                    long dur = metaSnap.knownDurationMs(source);
                    InterestMatcher.ScoreResult res = InterestMatcher.scoreVideoSource(
                            draftSeed, source, contexts.getOrDefault(entry.getKey(), ""), dur, weights);
                    if (res.blocked) {
                        blockedHits++;
                    } else if (res.explicitMatched) {
                        preferHits++;
                        if (samples.size() < 5) {
                            samples.add(source.title);
                        }
                    }
                }
                final int finalPrefer = preferHits;
                final int finalBlocked = blockedHits;
                post(() -> {
                    StringBuilder sb = new StringBuilder();
                    if (!invalidRegexes.isEmpty()) {
                        sb.append(context.getString(R.string.rule_preview_invalid_regex,
                                String.join(" ", invalidRegexes))).append('\n');
                    }
                    sb.append(context.getString(R.string.rule_preview_discovery_result,
                            finalPrefer, finalBlocked, total));
                    for (String title : samples) {
                        sb.append("\n• ").append(title);
                    }
                    previewText.setText(sb.toString());
                });
            });
        });

        EditText depthInput = formEdit(R.string.discovery_seed_depth_hint,
                InputType.TYPE_CLASS_NUMBER,
                String.valueOf(existing == null ? DiscoverySeed.DEFAULT_MAX_DEPTH : existing.maxDepth));
        form.addView(depthInput, spacedFieldLp());

        scroll.addView(form, new FrameLayout.LayoutParams(MATCH, WRAP));

        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(existing == null ? R.string.discovery_add_seed_title : R.string.discovery_edit_seed_title)
                .setView(scroll)
                .setPositiveButton(existing == null && openPageAfterCreate
                        ? R.string.discovery_save_and_enter
                        : R.string.confirm, (dialog, which) -> {
                    String rawUrl = urlInput.getText().toString().trim();
                    if (rawUrl.isEmpty()) {
                        Toast.makeText(context, R.string.discovery_seed_url_invalid, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int depth = DiscoverySeed.DEFAULT_MAX_DEPTH;
                    try {
                        depth = Integer.parseInt(depthInput.getText().toString().trim());
                    } catch (NumberFormatException ignored) {
                    }
                    String name = nameInput.getText().toString().trim();
                    List<String> prefer = DiscoverySeed.parseKeywords(preferInput.getText().toString());
                    List<String> block = DiscoverySeed.parseKeywords(blockInput.getText().toString());

                    DiscoverySeed updated = existing == null
                            ? DiscoverySeed.create(rawUrl, name, preferInput.getText().toString(),
                                    blockInput.getText().toString(), depth)
                            : existing.withUpdatedPreferences(name, rawUrl, prefer, block, depth);
                    if (!updated.isValid()) {
                        Toast.makeText(context, R.string.discovery_seed_url_invalid, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    configStore.upsert(updated);
                    Toast.makeText(context, R.string.discovery_seed_saved, Toast.LENGTH_SHORT).show();
                    if (existing == null && openPageAfterCreate) {
                        openSitePage(updated.id);
                    }
                })
                .setNegativeButton(R.string.cancel, null);

        if (existing != null) {
            builder.setNeutralButton(R.string.delete, (dialog, which) -> {
                configStore.removeById(existing.id);
                interestStore.clearForSeed(existing.id);
                Toast.makeText(context, R.string.discovery_seed_deleted, Toast.LENGTH_SHORT).show();
                if (existing.id.equals(openSeedId)) {
                    closeSitePage();
                }
            });
        }
        builder.show();
    }

    private void showStrategyDialog() {
        ScrollView scroll = new ScrollView(context);
        LinearLayout body = column(context);
        body.setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10));

        DiscoveryConfigStore.DiscoverySettings current = configStore.getSettings();

        Switch autoRefillSwitch = styledSwitch(context, R.string.discovery_auto_refill_switch, current.autoRefillEnabled);
        autoRefillSwitch.setOnCheckedChangeListener((btn, checked) ->
                configStore.saveSettings(configStore.getSettings().withAutoRefill(checked)));
        body.addView(autoRefillSwitch, new LinearLayout.LayoutParams(MATCH, dp(context, 44)));

        // Low watermark
        LinearLayout wmTop = row(context);
        LinearLayout.LayoutParams wmLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        wmLp.topMargin = dp(context, 8);
        TextView wmLabel = text(context, 13, FOREGROUND);
        wmLabel.setText(R.string.discovery_low_watermark_label);
        wmTop.addView(wmLabel, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView wmVal = text(context, 13, ACCENT);
        wmVal.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        wmVal.setText(context.getString(R.string.discovery_low_watermark_value, current.lowWatermark));
        wmTop.addView(wmVal, new LinearLayout.LayoutParams(WRAP, WRAP));
        body.addView(wmTop, wmLp);

        SeekBar wmSeek = new SeekBar(context);
        wmSeek.setMax(49);
        wmSeek.setProgress(Math.max(0, current.lowWatermark - 1));
        styleSeekBar(context, wmSeek);
        wmSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                wmVal.setText(context.getString(R.string.discovery_low_watermark_value, progress + 1));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                configStore.saveSettings(configStore.getSettings().withLowWatermark(seekBar.getProgress() + 1));
            }
        });
        body.addView(wmSeek, new LinearLayout.LayoutParams(MATCH, dp(context, 30)));

        // Videos per run stepper
        LinearLayout perRunRow = row(context);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        prLp.topMargin = dp(context, 8);
        TextView prLabel = text(context, 13, FOREGROUND);
        prLabel.setText(R.string.discovery_per_run_label);
        perRunRow.addView(prLabel, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView prVal = text(context, 13, FOREGROUND);
        prVal.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        prVal.setText(context.getString(R.string.discovery_per_run_value, current.videosPerRun));

        Button minusBtn = smallStepButton("-");
        minusBtn.setOnClickListener(v -> {
            DiscoveryConfigStore.DiscoverySettings s = configStore.getSettings().withVideosPerRun(
                    configStore.getSettings().videosPerRun - 1);
            configStore.saveSettings(s);
            prVal.setText(context.getString(R.string.discovery_per_run_value, s.videosPerRun));
        });
        perRunRow.addView(minusBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 28)));

        LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        valLp.setMargins(dp(context, 8), 0, dp(context, 8), 0);
        perRunRow.addView(prVal, valLp);

        Button plusBtn = smallStepButton("+");
        plusBtn.setOnClickListener(v -> {
            DiscoveryConfigStore.DiscoverySettings s = configStore.getSettings().withVideosPerRun(
                    configStore.getSettings().videosPerRun + 1);
            configStore.saveSettings(s);
            prVal.setText(context.getString(R.string.discovery_per_run_value, s.videosPerRun));
        });
        perRunRow.addView(plusBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 28)));
        body.addView(perRunRow, prLp);

        // Filters & Limits
        Button filtersBtn = button(context, R.string.discovery_filters, false);
        filtersBtn.setOnClickListener(v -> DiscoveryFilters.show(context, null));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(MATCH, dp(context, 38));
        btnLp.topMargin = dp(context, 12);
        body.addView(filtersBtn, btnLp);

        Button limitsBtn = button(context, R.string.limit_settings, false);
        limitsBtn.setOnClickListener(v -> DiscoveryLimits.show(context));
        LinearLayout.LayoutParams btn2Lp = new LinearLayout.LayoutParams(MATCH, dp(context, 38));
        btn2Lp.topMargin = dp(context, 8);
        body.addView(limitsBtn, btn2Lp);

        // Learned preferences preview
        TextView learnLabel = text(context, 12, SECONDARY);
        learnLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        learnLabel.setText(R.string.discovery_learned_section);
        LinearLayout.LayoutParams llLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        llLp.topMargin = dp(context, 14);
        llLp.bottomMargin = dp(context, 6);
        body.addView(learnLabel, llLp);

        List<InterestProfileStore.LearnedTerm> terms = interestStore.getTopLearnedTerms(null, 9);
        if (terms.isEmpty()) {
            TextView empty = text(context, 12, SECONDARY);
            empty.setText(R.string.discovery_learned_empty);
            body.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
        } else {
            LinearLayout currentRow = null;
            for (int i = 0; i < terms.size(); i++) {
                if (i % 3 == 0) {
                    currentRow = row(context);
                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    if (i > 0) rLp.topMargin = dp(context, 5);
                    body.addView(currentRow, rLp);
                }
                InterestProfileStore.LearnedTerm t = terms.get(i);
                boolean positive = t.weight >= 0;
                TextView chip = pillBadge(String.format(Locale.ROOT, "%s %+.1f", t.term, t.weight),
                        positive ? POSITIVE_BG : NEGATIVE_BG,
                        positive ? POSITIVE_TEXT : NEGATIVE_TEXT, 0);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                cLp.setMarginEnd(dp(context, 6));
                currentRow.addView(chip, cLp);
            }
        }

        // Reset buttons
        LinearLayout resetRow = row(context);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rrLp.topMargin = dp(context, 12);

        Button resetLearnBtn = button(context, R.string.discovery_reset_learning, false);
        resetLearnBtn.setTextSize(12);
        resetLearnBtn.setOnClickListener(v -> confirmResetLearning());
        LinearLayout.LayoutParams rlLp = new LinearLayout.LayoutParams(0, dp(context, 34), 1f);
        rlLp.setMarginEnd(dp(context, 8));
        resetRow.addView(resetLearnBtn, rlLp);

        Button clearSeenBtn = button(context, R.string.discovery_clear_seen, false);
        clearSeenBtn.setTextSize(12);
        clearSeenBtn.setTextColor(NEGATIVE_TEXT);
        clearSeenBtn.setBackground(shape(context, NEGATIVE_BG, 20, 0));
        clearSeenBtn.setOnClickListener(v -> confirmClearSeen());
        resetRow.addView(clearSeenBtn, new LinearLayout.LayoutParams(0, dp(context, 34), 1f));
        body.addView(resetRow, rrLp);

        TextView dedupeInfo = text(context, 11, SECONDARY);
        dedupeInfo.setText(String.format(Locale.ROOT, "已去重记录：%d 条", discoveryStore.getSeenCount()));
        LinearLayout.LayoutParams diLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        diLp.topMargin = dp(context, 8);
        body.addView(dedupeInfo, diLp);

        scroll.addView(body, new FrameLayout.LayoutParams(MATCH, WRAP));

        new AlertDialog.Builder(context)
                .setTitle(R.string.discovery_strategy_title)
                .setView(scroll)
                .setPositiveButton(R.string.overlay_close, null)
                .show();
    }

    private void confirmResetLearning() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.discovery_reset_learning)
                .setMessage(R.string.discovery_reset_learning_confirm)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    interestStore.clearAll();
                    refresh();
                    Toast.makeText(context, R.string.discovery_reset_learning_done, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmClearSeen() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.discovery_clear_seen)
                .setMessage(R.string.discovery_clear_seen_confirm)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
                    discoveryStore.clearSeenHistory();
                    refresh();
                    Toast.makeText(context, R.string.discovery_clear_seen_done, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // =========================================================================
    // Adapter for Dedicated Webpage Video List (Single-tap Select, Double-tap Preview)
    // =========================================================================

    private final class SiteVideoAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleSiteVideos.size(); }
        @Override public DiscoveredVideo getItem(int position) { return visibleSiteVideos.get(position); }
        @Override public long getItemId(int position) { return visibleSiteVideos.get(position).id.hashCode(); }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            VideoCardHolder holder;
            if (convertView == null) {
                FrameLayout wrapper = new FrameLayout(context);
                wrapper.setPadding(0, 0, 0, dp(context, 9));

                LinearLayout card = row(context);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(context, 9), dp(context, 9), dp(context, 10), dp(context, 9));
                card.setClickable(true);

                // Left 116dp x 68dp thumbnail box
                FrameLayout thumbWrap = new FrameLayout(context);
                thumbWrap.setClipToOutline(true);
                thumbWrap.setBackground(shape(context, VIDEO, 10, 0));

                ImageView thumbImage = new ImageView(context);
                thumbImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumbWrap.addView(thumbImage, new FrameLayout.LayoutParams(MATCH, MATCH));

                TextView formatBadge = text(context, 9, ON_VIDEO);
                formatBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                formatBadge.setBackground(shape(context, 0xb00a0d14, 5, 0));
                formatBadge.setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1));
                FrameLayout.LayoutParams fmtLp = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START);
                fmtLp.setMargins(dp(context, 5), dp(context, 5), 0, 0);
                thumbWrap.addView(formatBadge, fmtLp);

                TextView durationBadge = text(context, 9, ON_VIDEO);
                durationBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                durationBadge.setBackground(shape(context, 0xc80a0d14, 5, 0));
                durationBadge.setPadding(dp(context, 5), dp(context, 1), dp(context, 5), dp(context, 1));
                durationBadge.setVisibility(GONE);
                FrameLayout.LayoutParams durLp = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
                durLp.setMargins(0, 0, dp(context, 5), dp(context, 5));
                thumbWrap.addView(durationBadge, durLp);

                TextView selectCheck = text(context, 11, ON_ACCENT);
                selectCheck.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                selectCheck.setGravity(Gravity.CENTER);
                FrameLayout.LayoutParams chkLp = new FrameLayout.LayoutParams(
                        dp(context, 20), dp(context, 20), Gravity.TOP | Gravity.END);
                chkLp.setMargins(0, dp(context, 5), dp(context, 5), 0);
                thumbWrap.addView(selectCheck, chkLp);

                LinearLayout.LayoutParams twLp = new LinearLayout.LayoutParams(dp(context, 116), dp(context, 68));
                twLp.setMarginEnd(dp(context, 10));
                card.addView(thumbWrap, twLp);

                // Right info column
                LinearLayout infoCol = column(context);

                LinearLayout titleRow = row(context);
                titleRow.setGravity(Gravity.TOP);

                View unreadDot = new View(context);
                unreadDot.setBackground(shape(context, ACCENT, 4, 0));
                LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(context, 7), dp(context, 7));
                dotLp.topMargin = dp(context, 5);
                dotLp.setMarginEnd(dp(context, 5));
                titleRow.addView(unreadDot, dotLp);

                TextView titleView = text(context, 13, FOREGROUND);
                titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                titleView.setMaxLines(2);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                titleRow.addView(titleView, new LinearLayout.LayoutParams(0, WRAP, 1f));
                infoCol.addView(titleRow, new LinearLayout.LayoutParams(MATCH, WRAP));

                TextView metaLine = text(context, 10, SECONDARY);
                metaLine.setSingleLine(true);
                metaLine.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                mLp.topMargin = dp(context, 3);
                infoCol.addView(metaLine, mLp);

                LinearLayout bottomRow = row(context);
                LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                brLp.topMargin = dp(context, 5);

                TextView reasonChip = pillBadge("", ACCENT_SOFT, ACCENT, 0);
                reasonChip.setSingleLine(true);
                reasonChip.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                rcLp.setMarginEnd(dp(context, 5));
                bottomRow.addView(reasonChip, rcLp);

                TextView cachedChip = pillBadge(context.getString(R.string.cache_badge_ready),
                        POSITIVE_BG, POSITIVE_TEXT, 0);
                LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                ccLp.setMarginEnd(dp(context, 5));
                bottomRow.addView(cachedChip, ccLp);

                View spacer = new View(context);
                bottomRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

                TextView cueText = text(context, 10, SECONDARY);
                bottomRow.addView(cueText, new LinearLayout.LayoutParams(WRAP, WRAP));

                infoCol.addView(bottomRow, brLp);
                card.addView(infoCol, new LinearLayout.LayoutParams(0, WRAP, 1f));
                wrapper.addView(card, new FrameLayout.LayoutParams(MATCH, WRAP));

                holder = new VideoCardHolder(card, thumbImage, formatBadge, durationBadge,
                        selectCheck, unreadDot, titleView, metaLine, reasonChip, cachedChip, cueText);
                wrapper.setTag(holder);
                convertView = wrapper;
            } else {
                holder = (VideoCardHolder) convertView.getTag();
            }

            DiscoveredVideo item = getItem(position);
            boolean selected = selectedIds.contains(item.id);
            boolean played = item.status == DiscoveredVideo.Status.PLAYED;

            holder.boundPosition = position;
            holder.boundVideoId = item.id;

            holder.card.setAlpha(played && !selected ? 0.78f : 1f);
            holder.card.setBackground(selected
                    ? shapeWithStroke(SELECTED_CARD_BG, 14, ACCENT, 2)
                    : shape(context, PANEL, 14, BORDER));

            holder.unreadDot.setVisibility(played ? GONE : VISIBLE);
            holder.titleView.setText(item.source.title);
            holder.formatBadge.setText(item.source.formatBadge());

            if (selected) {
                holder.selectCheck.setText("✓");
                holder.selectCheck.setBackground(shapeWithStroke(ACCENT, 10, ON_ACCENT, 1));
                holder.cueText.setText(R.string.discovery_item_selected_cue);
                holder.cueText.setTextColor(ACCENT);
            } else {
                holder.selectCheck.setText("");
                holder.selectCheck.setBackground(shapeWithStroke(0x700d1016, 10, 0xd9ffffff, 1));
                holder.cueText.setText(R.string.discovery_item_dbltap_cue);
                holder.cueText.setTextColor(SECONDARY);
            }

            if (item.matchReason != null && !item.matchReason.isBlank()) {
                holder.reasonChip.setText(item.matchReason);
                holder.reasonChip.setVisibility(VISIBLE);
            } else {
                holder.reasonChip.setVisibility(GONE);
            }

            boolean cached = item.source.isNetwork() && readyCacheKeys.contains(cachedKeyFor(item.source));
            holder.cachedChip.setVisibility(cached ? VISIBLE : GONE);

            MediaPreview.bindThumbnail(holder.thumbImage, holder.durationBadge, holder.metaLine,
                    item.source, false);

            holder.card.setOnTouchListener((v, event) -> holder.gestureDetector.onTouchEvent(event));
            return convertView;
        }
    }

    private final class VideoCardHolder {
        final LinearLayout card;
        final ImageView thumbImage;
        final TextView formatBadge;
        final TextView durationBadge;
        final TextView selectCheck;
        final View unreadDot;
        final TextView titleView;
        final TextView metaLine;
        final TextView reasonChip;
        final TextView cachedChip;
        final TextView cueText;
        final GestureDetector gestureDetector;

        int boundPosition = -1;
        String boundVideoId;

        VideoCardHolder(LinearLayout card, ImageView thumbImage, TextView formatBadge,
                        TextView durationBadge, TextView selectCheck, View unreadDot,
                        TextView titleView, TextView metaLine, TextView reasonChip,
                        TextView cachedChip, TextView cueText) {
            this.card = card;
            this.thumbImage = thumbImage;
            this.formatBadge = formatBadge;
            this.durationBadge = durationBadge;
            this.selectCheck = selectCheck;
            this.unreadDot = unreadDot;
            this.titleView = titleView;
            this.metaLine = metaLine;
            this.reasonChip = reasonChip;
            this.cachedChip = cachedChip;
            this.cueText = cueText;
            this.gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (boundVideoId != null) {
                        toggleVideoSelection(boundVideoId);
                    }
                    return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                    if (boundPosition >= 0) {
                        openCinemaPreviewAt(boundPosition);
                    }
                    return true;
                }
            });
        }
    }

    // =========================================================================
    // UI Helpers
    // =========================================================================

    private android.graphics.drawable.GradientDrawable shapeWithStroke(int fill, int radiusDp, int strokeColor, int strokeDp) {
        android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(context, radiusDp));
        if (strokeColor != 0 && strokeDp > 0) {
            drawable.setStroke(dp(context, strokeDp), strokeColor);
        }
        return drawable;
    }

    private EditText formEdit(int hintRes, int inputType, String initialValue) {
        EditText edit = new EditText(context);
        edit.setHint(hintRes);
        edit.setInputType(inputType);
        edit.setTextSize(13);
        if (initialValue != null && !initialValue.isEmpty()) {
            edit.setText(initialValue);
        }
        return edit;
    }

    private LinearLayout.LayoutParams spacedFieldLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = dp(context, 8);
        return lp;
    }

    private Button smallStepButton(String label) {
        Button btn = button(context, R.string.app_name, false);
        btn.setText(label);
        btn.setTextSize(14);
        btn.setPadding(0, 0, 0, 0);
        return btn;
    }

    private TextView pillBadge(String label, int bgColor, int textColor, int borderColor) {
        TextView tv = text(context, 10, textColor);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setText(label);
        tv.setBackground(shape(context, bgColor, 8, borderColor));
        tv.setPadding(dp(context, 7), dp(context, 2), dp(context, 7), dp(context, 2));
        return tv;
    }

    private void hideKeyboard(View v) {
        InputMethodManager imm = context.getSystemService(InputMethodManager.class);
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }
}
