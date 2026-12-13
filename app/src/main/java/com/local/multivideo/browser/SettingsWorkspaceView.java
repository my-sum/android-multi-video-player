package com.local.multivideo.browser;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.archive.CategoryArchiveView;
import com.local.multivideo.cache.CacheManagerView;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.discovery.BackgroundDiscoveryService;
import com.local.multivideo.discovery.DiscoveryConfigStore;
import com.local.multivideo.discovery.DiscoveryEngine;
import com.local.multivideo.discovery.DiscoverySettingsView;
import com.local.multivideo.discovery.DiscoveryStore;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Full-screen Settings workspace accessible directly from the bottom bar.
 * Hosts unlimited searchable browsing history, bookmark manager, browser preferences, and display settings.
 */
public final class SettingsWorkspaceView extends FrameLayout {
    public interface Callbacks {
        void onOpenUrlInBrowser(String url);
        void onBrowserPrefsChanged(boolean reloadUa);
        void onArchivedVideoQueued(boolean openPlayerNow);
        void onExitSettingsToOrigin();
        boolean isShowBottomBar();
        int getPaneLimit();
        void onChoosePaneLimit();
        boolean isShowControls();
        boolean isShowTitles();
        boolean isSnapToEdges();
        boolean isAlwaysShowResize();
        void onDisplaySettingChanged(boolean showBottomBar, boolean showControls,
                                     boolean showTitles, boolean snapToEdges, boolean alwaysShowResize);
        void onClearWebViewCacheRequested();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int OMNIBOX_BG = 0xfff3f5f8;
    private static final int[] ICON_TINTS = {
            0xffeaf1ff, 0xfffff2e8, 0xffeaf8f0, 0xfff3eeff
    };
    private static final int[] ICON_TEXT_COLORS = {
            0xff2f6bff, 0xffe67322, 0xff1e9e5a, 0xff7c4dff
    };

    private static final int PAGE_MAIN = 0;
    private static final int PAGE_HISTORY = 1;
    private static final int PAGE_BOOKMARKS = 2;
    private static final int PAGE_DISCOVERY = 3;
    private static final int PAGE_ARCHIVE = 4;
    private static final int PAGE_CACHE = 5;
    private static final long HISTORY_SEARCH_DEBOUNCE_MS = 200L;

    private final Context context;
    private final Callbacks callbacks;
    private final BrowserPrefsStore prefs;
    private final DiscoveryConfigStore discoveryConfigStore;
    private final DiscoveryStore discoveryStore;
    private final CategoryArchiveStore archiveStore;
    private final VideoCacheStore cacheStore;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger historyQuerySeq = new AtomicInteger(0);
    private final AtomicInteger historyCountSeq = new AtomicInteger(0);
    private final Runnable debouncedHistorySearch = this::refreshFilteredHistory;

    private int activePage = PAGE_MAIN;
    private boolean returnDirectlyToOrigin;
    private int safeLeft;
    private int safeTop;
    private int safeRight;

    // Main settings page
    private LinearLayout mainPage;
    private LinearLayout mainHeader;
    private TextView historyCountText;
    private TextView bookmarksCountText;
    private TextView archiveSummaryText;
    private TextView cacheSummaryText;
    private TextView discoverySummaryText;
    private ProgressBar discoveryProgressBar;
    private TextView engineValueText;
    private TextView paneLimitValue;
    private Switch desktopUaSwitch;
    private Switch adBlockSwitch;
    private Switch bottomBarSwitch;
    private Switch controlsSwitch;
    private Switch titlesSwitch;
    private Switch snapSwitch;
    private Switch resizeSwitch;
    private boolean bindingSwitches;
    private final BackgroundDiscoveryService.StatusListener discoveryStatusListener =
            snapshot -> post(this::refreshDiscoverySummary);
    private final VideoCacheStore.Listener cacheStatusListener =
            () -> post(this::refreshCacheSummary);

    // Full-screen searchable History subpage
    private LinearLayout historyPage;
    private LinearLayout historyHeader;
    private TextView historyHeaderTitle;
    private Button historyClearBtn;
    private LinearLayout historySearchBar;
    private EditText historySearchInput;
    private ImageButton historySearchClearBtn;
    private TextView historyEmptyView;
    private ListView historyListView;
    private final List<BrowserPrefsStore.HistoryEntry> visibleHistory = new ArrayList<>();
    private BaseAdapter historyAdapter;

    // Full-screen Bookmarks subpage
    private LinearLayout bookmarksPage;
    private LinearLayout bookmarksHeader;
    private TextView bookmarksHeaderTitle;
    private LinearLayout bookmarksListContainer;

    // Full-screen Auto Discovery configuration subpage
    private DiscoverySettingsView discoveryPage;

    // Full-screen Category Archive subpage (overview -> category video list)
    private CategoryArchiveView archivePage;

    // Full-screen Offline Cache Manager subpage
    private CacheManagerView cachePage;

    public SettingsWorkspaceView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.prefs = new BrowserPrefsStore(context);
        this.discoveryConfigStore = DiscoveryConfigStore.get(context);
        this.discoveryStore = DiscoveryStore.get(context);
        this.archiveStore = CategoryArchiveStore.get(context);
        this.cacheStore = VideoCacheStore.get(context);
        setBackgroundColor(BACKGROUND);

        buildMainPage();
        buildHistoryPage();
        buildBookmarksPage();
        buildDiscoveryPage();
        buildArchivePage();
        buildCachePage();
        showPage(PAGE_MAIN);
    }

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        applyHeaderInsets(mainHeader);
        applyHeaderInsets(historyHeader);
        applyHeaderInsets(bookmarksHeader);
        if (discoveryPage != null) {
            discoveryPage.updateSafeInsets(left, top, right);
        }
        if (archivePage != null) {
            archivePage.updateSafeInsets(left, top, right);
        }
        if (cachePage != null) {
            cachePage.updateSafeInsets(left, top, right);
        }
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

    public void refresh() {
        refreshMainSummary();
        if (activePage == PAGE_HISTORY) {
            refreshFilteredHistory();
        } else if (activePage == PAGE_BOOKMARKS) {
            refreshBookmarksPage();
        } else if (activePage == PAGE_DISCOVERY && discoveryPage != null) {
            discoveryPage.refresh();
        } else if (activePage == PAGE_ARCHIVE && archivePage != null) {
            archivePage.refresh();
        } else if (activePage == PAGE_CACHE && cachePage != null) {
            cachePage.refresh();
        }
    }

    public void openMainPage() {
        returnDirectlyToOrigin = false;
        showPage(PAGE_MAIN);
    }

    public void openHistorySubpage(boolean returnToOrigin) {
        returnDirectlyToOrigin = returnToOrigin;
        showPage(PAGE_HISTORY);
    }

    public void openDiscoverySubpage(boolean returnToOrigin) {
        returnDirectlyToOrigin = returnToOrigin;
        showPage(PAGE_DISCOVERY);
    }

    public void openArchiveSubpage(boolean returnToOrigin) {
        returnDirectlyToOrigin = returnToOrigin;
        showPage(PAGE_ARCHIVE);
    }

    public boolean handleBackPressed() {
        return navigateBackFromSubpage();
    }

    private boolean navigateBackFromSubpage() {
        if (activePage == PAGE_DISCOVERY && discoveryPage != null && discoveryPage.handleBackPressed()) {
            return true;
        }
        if (activePage == PAGE_ARCHIVE && archivePage != null && archivePage.handleBackPressed()) {
            return true;
        }
        if (activePage == PAGE_CACHE && cachePage != null && cachePage.handleBackPressed()) {
            return true;
        }
        if (activePage != PAGE_MAIN) {
            boolean exitToOrigin = returnDirectlyToOrigin;
            returnDirectlyToOrigin = false;
            showPage(PAGE_MAIN);
            if (exitToOrigin) {
                callbacks.onExitSettingsToOrigin();
            }
            return true;
        }
        return false;
    }

    private void showPage(int page) {
        if (activePage == PAGE_HISTORY && page != PAGE_HISTORY && historySearchInput != null) {
            hideKeyboard(historySearchInput);
        }
        activePage = page;
        mainPage.setVisibility(page == PAGE_MAIN ? VISIBLE : GONE);
        historyPage.setVisibility(page == PAGE_HISTORY ? VISIBLE : GONE);
        bookmarksPage.setVisibility(page == PAGE_BOOKMARKS ? VISIBLE : GONE);
        if (discoveryPage != null) {
            discoveryPage.setVisibility(page == PAGE_DISCOVERY ? VISIBLE : GONE);
        }
        if (archivePage != null) {
            archivePage.setVisibility(page == PAGE_ARCHIVE ? VISIBLE : GONE);
        }
        if (cachePage != null) {
            cachePage.setVisibility(page == PAGE_CACHE ? VISIBLE : GONE);
        }
        if (page == PAGE_MAIN) {
            refreshMainSummary();
        } else if (page == PAGE_HISTORY) {
            if (historySearchInput != null) {
                historySearchInput.setText("");
            }
            refreshFilteredHistory();
        } else if (page == PAGE_BOOKMARKS) {
            refreshBookmarksPage();
        } else if (page == PAGE_DISCOVERY && discoveryPage != null) {
            discoveryPage.resetToOverview();
        } else if (page == PAGE_ARCHIVE && archivePage != null) {
            archivePage.resetToOverview();
        } else if (page == PAGE_CACHE && cachePage != null) {
            cachePage.refresh();
        }
    }

    // ---- Main Settings Page ----

    private void buildMainPage() {
        mainPage = column(context);
        mainPage.setBackgroundColor(BACKGROUND);

        mainHeader = row(context);
        mainHeader.setBackgroundColor(TOP_BAR_BG);
        mainHeader.setElevation(dp(context, 1));
        mainHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(mainHeader);

        TextView title = text(context, 18, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(R.string.settings_title);
        mainHeader.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));
        mainPage.addView(mainHeader, new LinearLayout.LayoutParams(MATCH, WRAP));

        mainPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout content = column(context);
        content.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 28));

        // Section 1: History & Bookmarks
        content.addView(buildSectionLabel(R.string.settings_section_data), sectionLabelLp(false));
        LinearLayout dataCard = buildCard();

        historyCountText = text(context, 12, SECONDARY);
        dataCard.addView(buildNavRow(context.getString(R.string.browser_history), historyCountText,
                () -> {
                    returnDirectlyToOrigin = false;
                    showPage(PAGE_HISTORY);
                }), new LinearLayout.LayoutParams(MATCH, WRAP));

        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        bookmarksCountText = text(context, 12, SECONDARY);
        dataCard.addView(buildNavRow(context.getString(R.string.settings_bookmarks), bookmarksCountText,
                () -> {
                    returnDirectlyToOrigin = false;
                    showPage(PAGE_BOOKMARKS);
                }), new LinearLayout.LayoutParams(MATCH, WRAP));

        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        archiveSummaryText = text(context, 12, ACCENT);
        archiveSummaryText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        dataCard.addView(buildNavRow(context.getString(R.string.archive_title), archiveSummaryText,
                () -> {
                    returnDirectlyToOrigin = false;
                    showPage(PAGE_ARCHIVE);
                }), new LinearLayout.LayoutParams(MATCH, WRAP));

        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        cacheSummaryText = text(context, 12, ACCENT);
        cacheSummaryText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        dataCard.addView(buildNavRow(context.getString(R.string.cache_manager_title), cacheSummaryText,
                () -> {
                    returnDirectlyToOrigin = false;
                    showPage(PAGE_CACHE);
                }), new LinearLayout.LayoutParams(MATCH, WRAP));

        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        dataCard.addView(buildDiscoveryRow(), new LinearLayout.LayoutParams(MATCH, WRAP));

        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));
        dataCard.addView(buildNavRow(context.getString(R.string.task_history), text(context,12,ACCENT),
                () -> com.local.multivideo.discovery.DiscoveryTasks.show(context)));
        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));
        dataCard.addView(buildNavRow(context.getString(R.string.duplicate_check), text(context,12,ACCENT),
                () -> new AlertDialog.Builder(context).setMessage(R.string.duplicate_note)
                        .setPositiveButton(R.string.confirm,(d,i) -> com.local.multivideo.discovery.DuplicateHints.show(context))
                        .setNegativeButton(R.string.cancel,null).show()));
        dataCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));
        dataCard.addView(buildNavRow(context.getString(R.string.library_backup), text(context,12,ACCENT),
                () -> LibraryBackup.show((android.app.Activity) context)));
        content.addView(dataCard, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Section 2: Browser settings
        content.addView(buildSectionLabel(R.string.settings_section_browser), sectionLabelLp(true));
        LinearLayout browserCard = buildCard();

        engineValueText = text(context, 12, ACCENT);
        engineValueText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        browserCard.addView(buildNavRow("默认搜索引擎", engineValueText, () -> {
            int next = (prefs.getSearchEngine() + 1) % 3;
            prefs.setSearchEngine(next);
            refreshMainSummary();
            Toast.makeText(context,
                    context.getString(R.string.browser_engine_switched, prefs.getSearchEngineName()),
                    Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(MATCH, WRAP));

        browserCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        desktopUaSwitch = styledSwitch(context, R.string.browser_desktop_ua, prefs.isDesktopUa());
        desktopUaSwitch.setPadding(dp(context, 14), 0, dp(context, 12), 0);
        desktopUaSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (bindingSwitches) {
                return;
            }
            prefs.setDesktopUa(checked);
            callbacks.onBrowserPrefsChanged(true);
        });
        browserCard.addView(desktopUaSwitch, new LinearLayout.LayoutParams(MATCH, dp(context, 48)));

        browserCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        adBlockSwitch = styledSwitch(context, R.string.browser_ad_block, prefs.isAdBlockEnabled());
        adBlockSwitch.setPadding(dp(context, 14), 0, dp(context, 12), 0);
        adBlockSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (bindingSwitches) {
                return;
            }
            prefs.setAdBlockEnabled(checked);
            callbacks.onBrowserPrefsChanged(false);
        });
        browserCard.addView(adBlockSwitch, new LinearLayout.LayoutParams(MATCH, dp(context, 48)));

        browserCard.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        TextView clearDataSummary = text(context, 12, SECONDARY);
        clearDataSummary.setText(R.string.browser_clear_data_summary);
        browserCard.addView(buildNavRow(context.getString(R.string.browser_clear_data_title),
                clearDataSummary, this::showClearBrowsingDataDialog),
                new LinearLayout.LayoutParams(MATCH, WRAP));

        content.addView(browserCard, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Section 3: Player & display settings
        content.addView(buildSectionLabel(R.string.settings_section_player), sectionLabelLp(true));
        LinearLayout playerCard = buildCard();

        paneLimitValue = text(context, 13, ACCENT);
        playerCard.addView(buildNavRow(context.getString(R.string.pane_limit), paneLimitValue,
                callbacks::onChoosePaneLimit));
        bottomBarSwitch = addDisplaySwitch(playerCard, R.string.show_bottom_bar, true);
        controlsSwitch = addDisplaySwitch(playerCard, R.string.show_controls, true);
        titlesSwitch = addDisplaySwitch(playerCard, R.string.show_titles, true);
        snapSwitch = addDisplaySwitch(playerCard, R.string.snap_to_edges, true);
        resizeSwitch = addDisplaySwitch(playerCard, R.string.always_show_resize, true);

        content.addView(playerCard, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Footer brand card
        LinearLayout brandCard = row(context);
        brandCard.setGravity(Gravity.CENTER_VERTICAL);
        brandCard.setBackground(shape(context, PANEL, 16, BORDER));
        brandCard.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12));

        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.ic_duoniao_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(context, 40), dp(context, 40));
        logoLp.setMarginEnd(dp(context, 12));
        brandCard.addView(logo, logoLp);

        LinearLayout brandTextCol = column(context);
        TextView appTitle = text(context, 15, FOREGROUND);
        appTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        appTitle.setText(R.string.app_name);
        brandTextCol.addView(appTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView tagline = text(context, 11, SECONDARY);
        tagline.setText(R.string.settings_about_tagline);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        tagLp.topMargin = dp(context, 2);
        brandTextCol.addView(tagline, tagLp);

        brandCard.addView(brandTextCol, new LinearLayout.LayoutParams(0, WRAP, 1f));
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        brandLp.topMargin = dp(context, 20);
        content.addView(brandCard, brandLp);

        scroll.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
        mainPage.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(mainPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private Switch addDisplaySwitch(LinearLayout card, int labelRes, boolean addTopDivider) {
        if (addTopDivider) {
            card.addView(buildInsetDivider(), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));
        }
        Switch sw = styledSwitch(context, labelRes, false);
        sw.setPadding(dp(context, 14), 0, dp(context, 12), 0);
        sw.setOnCheckedChangeListener((b, checked) -> {
            if (bindingSwitches) {
                return;
            }
            callbacks.onDisplaySettingChanged(
                    bottomBarSwitch.isChecked(),
                    controlsSwitch.isChecked(),
                    titlesSwitch.isChecked(),
                    snapSwitch.isChecked(),
                    resizeSwitch.isChecked());
        });
        card.addView(sw, new LinearLayout.LayoutParams(MATCH, dp(context, 48)));
        return sw;
    }

    private void refreshMainSummary() {
        refreshHistoryCountAsync();

        int bookmarkCount = prefs.getBookmarks().size();
        bookmarksCountText.setText(context.getString(R.string.settings_count_bookmarks, bookmarkCount));

        int catCount = archiveStore.getCategoryCount();
        int archivedCount = archiveStore.getTotalArchivedCount();
        archiveSummaryText.setText(catCount == 0
                ? context.getString(R.string.archive_settings_empty_summary)
                : context.getString(R.string.archive_settings_summary, catCount, archivedCount));

        refreshCacheSummary();
        refreshDiscoverySummary();

        engineValueText.setText(prefs.getSearchEngineName());
        paneLimitValue.setText(context.getString(R.string.pane_limit_value, callbacks.getPaneLimit()));

        bindingSwitches = true;
        desktopUaSwitch.setChecked(prefs.isDesktopUa());
        adBlockSwitch.setChecked(prefs.isAdBlockEnabled());
        bottomBarSwitch.setChecked(callbacks.isShowBottomBar());
        controlsSwitch.setChecked(callbacks.isShowControls());
        titlesSwitch.setChecked(callbacks.isShowTitles());
        snapSwitch.setChecked(callbacks.isSnapToEdges());
        resizeSwitch.setChecked(callbacks.isAlwaysShowResize());
        bindingSwitches = false;
    }

    private void refreshHistoryCountAsync() {
        final int seq = historyCountSeq.incrementAndGet();
        prefs.runHistoryIoAsync(() -> {
            if (historyCountSeq.get() != seq) {
                return;
            }
            final int count = prefs.getHistoryCount();
            mainHandler.post(() -> {
                if (historyCountSeq.get() != seq || historyCountText == null) {
                    return;
                }
                historyCountText.setText(context.getString(R.string.settings_count_items, count));
            });
        });
    }

    private void showClearBrowsingDataDialog() {
        final String[] items = {
                context.getString(R.string.browser_clear_data_cookies),
                context.getString(R.string.browser_clear_data_cache),
                context.getString(R.string.browser_clear_data_storage),
                context.getString(R.string.browser_clear_data_history)
        };
        final boolean[] checked = {false, true, false, true};

        new AlertDialog.Builder(context)
                .setTitle(R.string.browser_clear_data_title)
                .setMultiChoiceItems(items, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.browser_clear_data_confirm, (dialog, which) -> {
                    boolean clearCookies = checked[0];
                    boolean clearCache = checked[1];
                    boolean clearStorage = checked[2];
                    boolean clearHistory = checked[3];
                    if (!clearCookies && !clearCache && !clearStorage && !clearHistory) {
                        Toast.makeText(context, R.string.browser_clear_data_none_selected, Toast.LENGTH_SHORT).show();
                        return;
                    }

                    List<String> clearedLabels = new ArrayList<>();
                    if (clearCookies) {
                        try {
                            CookieManager cm = CookieManager.getInstance();
                            cm.removeAllCookies(null);
                            cm.flush();
                        } catch (Exception ignored) {
                        }
                        clearedLabels.add(context.getString(R.string.browser_clear_data_item_cookies));
                    }
                    if (clearCache) {
                        try {
                            callbacks.onClearWebViewCacheRequested();
                        } catch (Exception ignored) {
                        }
                        clearedLabels.add(context.getString(R.string.browser_clear_data_item_cache));
                    }
                    if (clearStorage) {
                        try {
                            WebStorage.getInstance().deleteAllData();
                        } catch (Exception ignored) {
                        }
                        clearedLabels.add(context.getString(R.string.browser_clear_data_item_storage));
                    }
                    if (clearHistory) {
                        clearedLabels.add(context.getString(R.string.browser_clear_data_item_history));
                        prefs.clearHistoryAsync(() -> mainHandler.post(() -> {
                            refreshHistoryCountAsync();
                            if (activePage == PAGE_HISTORY) {
                                refreshFilteredHistory();
                            }
                        }));
                    }

                    String summary = TextUtils.join("、", clearedLabels);
                    Toast.makeText(context,
                            context.getString(R.string.browser_clear_data_done, summary),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        BackgroundDiscoveryService.addStatusListener(discoveryStatusListener);
        cacheStore.addListener(cacheStatusListener);
        refreshCacheSummary();
        refreshDiscoverySummary();
    }

    @Override
    protected void onDetachedFromWindow() {
        mainHandler.removeCallbacks(debouncedHistorySearch);
        historyQuerySeq.incrementAndGet();
        historyCountSeq.incrementAndGet();
        BackgroundDiscoveryService.removeStatusListener(discoveryStatusListener);
        cacheStore.removeListener(cacheStatusListener);
        super.onDetachedFromWindow();
    }

    private void refreshCacheSummary() {
        if (cacheSummaryText == null) {
            return;
        }
        VideoCacheStore.CacheSummary summary = cacheStore.getSummary();
        if (summary.activeCount > 0) {
            cacheSummaryText.setText(context.getString(
                    R.string.cache_manager_summary_active,
                    summary.activeCount,
                    summary.readyCount,
                    VideoCacheKey.formatBytes(summary.totalBytes)));
        } else if (summary.readyCount == 0 && summary.totalCount == 0) {
            cacheSummaryText.setText(R.string.cache_manager_summary_empty);
        } else {
            cacheSummaryText.setText(context.getString(
                    R.string.cache_manager_summary,
                    summary.readyCount,
                    VideoCacheKey.formatBytes(summary.totalBytes)));
        }
    }

    /** Settings entry row for Auto Discovery: summary text plus a thin live bar while crawling. */
    private View buildDiscoveryRow() {
        LinearLayout r = row(context);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(context, 14), dp(context, 14), dp(context, 14), dp(context, 14));

        TextView lbl = text(context, 14, FOREGROUND);
        lbl.setText(R.string.discovery_settings_title);
        r.addView(lbl, new LinearLayout.LayoutParams(0, WRAP, 1f));

        LinearLayout trailing = column(context);
        discoverySummaryText = text(context, 12, ACCENT);
        discoverySummaryText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        discoverySummaryText.setGravity(Gravity.END);
        trailing.addView(discoverySummaryText, new LinearLayout.LayoutParams(WRAP, WRAP));

        discoveryProgressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        discoveryProgressBar.setMax(100);
        discoveryProgressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        discoveryProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x00000000));
        discoveryProgressBar.setVisibility(GONE);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(context, 96), dp(context, 3));
        barLp.topMargin = dp(context, 5);
        trailing.addView(discoveryProgressBar, barLp);
        r.addView(trailing, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView chevron = text(context, 15, SECONDARY);
        chevron.setText("›");
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        chevLp.setMarginStart(dp(context, 8));
        r.addView(chevron, chevLp);

        r.setOnClickListener(v -> {
            returnDirectlyToOrigin = false;
            showPage(PAGE_DISCOVERY);
        });
        return r;
    }

    private void refreshDiscoverySummary() {
        if (discoverySummaryText == null || discoveryProgressBar == null) {
            return;
        }
        if (BackgroundDiscoveryService.isRunning()) {
            DiscoveryEngine.RunSnapshot snap = BackgroundDiscoveryService.getLastSnapshot();
            int target = Math.max(1, snap.targetVideos);
            int found = Math.max(0, snap.videosFound);
            discoverySummaryText.setText(context.getString(
                    R.string.discovery_running_summary, found, snap.targetVideos));
            discoveryProgressBar.setVisibility(VISIBLE);
            discoveryProgressBar.setProgress(Math.max(0, Math.min(100, found * 100 / target)), true);
        } else {
            int seedCount = discoveryConfigStore.size();
            int unwatchedCount = discoveryStore.getUnwatchedCount();
            discoverySummaryText.setText(context.getString(
                    R.string.discovery_settings_summary, seedCount, unwatchedCount));
            discoveryProgressBar.setVisibility(GONE);
        }
    }

    private void buildDiscoveryPage() {
        discoveryPage = new DiscoverySettingsView(context, new DiscoverySettingsView.Callbacks() {
            @Override
            public void onBackToSettings() {
                navigateBackFromSubpage();
            }

            @Override
            public void onDiscoveryVideoQueued(boolean openPlayerNow) {
                callbacks.onArchivedVideoQueued(openPlayerNow);
            }

            @Override
            public void onOpenUrlInBrowser(String url) {
                callbacks.onOpenUrlInBrowser(url);
            }
        });
        discoveryPage.setVisibility(GONE);
        addView(discoveryPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void buildArchivePage() {
        archivePage = new CategoryArchiveView(context, new CategoryArchiveView.Callbacks() {
            @Override
            public void onBackToSettings() {
                navigateBackFromSubpage();
            }

            @Override
            public void onArchivedVideoQueued(boolean openPlayerNow) {
                callbacks.onArchivedVideoQueued(openPlayerNow);
            }
        });
        archivePage.setVisibility(GONE);
        addView(archivePage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void buildCachePage() {
        cachePage = new CacheManagerView(context, new CacheManagerView.Callbacks() {
            @Override
            public void onBackToSettings() {
                navigateBackFromSubpage();
            }

            @Override
            public void onPlayCachedVideo(com.local.multivideo.core.VideoSource source) {
                callbacks.onArchivedVideoQueued(true);
            }
        });
        cachePage.setVisibility(GONE);
        addView(cachePage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    // ---- Full-screen Searchable History Subpage ----

    private void buildHistoryPage() {
        historyPage = column(context);
        historyPage.setBackgroundColor(BACKGROUND);

        historyHeader = row(context);
        historyHeader.setBackgroundColor(TOP_BAR_BG);
        historyHeader.setElevation(dp(context, 1));
        historyHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(historyHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> navigateBackFromSubpage());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        historyHeader.addView(backBtn, backLp);

        historyHeaderTitle = text(context, 16, FOREGROUND);
        historyHeaderTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        historyHeader.addView(historyHeaderTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

        historyClearBtn = button(context, R.string.browser_history_clear, false);
        historyClearBtn.setOnClickListener(v -> confirmClearHistory());
        historyHeader.addView(historyClearBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));

        historyPage.addView(historyHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        historyPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        // Search filter bar
        LinearLayout searchWrap = column(context);
        searchWrap.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 8));

        historySearchBar = row(context);
        historySearchBar.setGravity(Gravity.CENTER_VERTICAL);
        historySearchBar.setBackground(shape(context, TOP_BAR_BG, 16, BORDER));
        historySearchBar.setPadding(dp(context, 14), 0, dp(context, 6), 0);

        historySearchInput = new EditText(context);
        historySearchInput.setHint(R.string.browser_history_search_hint);
        historySearchInput.setHintTextColor(0xff9aa1ae);
        historySearchInput.setTextColor(FOREGROUND);
        historySearchInput.setTextSize(14);
        historySearchInput.setSingleLine(true);
        historySearchInput.setBackground(null);
        historySearchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        historySearchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        historySearchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                mainHandler.removeCallbacks(debouncedHistorySearch);
                refreshFilteredHistory();
                hideKeyboard(historySearchInput);
                return true;
            }
            return false;
        });
        historySearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (historySearchClearBtn != null) {
                    String q = s == null ? "" : s.toString().trim();
                    historySearchClearBtn.setVisibility(q.isEmpty() ? GONE : VISIBLE);
                }
                mainHandler.removeCallbacks(debouncedHistorySearch);
                mainHandler.postDelayed(debouncedHistorySearch, HISTORY_SEARCH_DEBOUNCE_MS);
            }
        });
        historySearchBar.addView(historySearchInput, new LinearLayout.LayoutParams(0, dp(context, 42), 1f));

        historySearchClearBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        historySearchClearBtn.setVisibility(GONE);
        historySearchClearBtn.setOnClickListener(v -> historySearchInput.setText(""));
        historySearchBar.addView(historySearchClearBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));

        searchWrap.addView(historySearchBar, new LinearLayout.LayoutParams(MATCH, WRAP));
        historyPage.addView(searchWrap, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Body host: empty state or virtualized ListView
        FrameLayout bodyHost = new FrameLayout(context);

        historyEmptyView = text(context, 13, SECONDARY);
        historyEmptyView.setGravity(Gravity.CENTER);
        historyEmptyView.setPadding(dp(context, 24), dp(context, 48), dp(context, 24), dp(context, 24));
        bodyHost.addView(historyEmptyView, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));

        historyListView = new ListView(context);
        historyListView.setDivider(null);
        historyListView.setDividerHeight(0);
        historyListView.setClipToPadding(false);
        historyListView.setPadding(dp(context, 14), dp(context, 2), dp(context, 14), dp(context, 20));
        historyAdapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return visibleHistory.size();
            }

            @Override
            public BrowserPrefsStore.HistoryEntry getItem(int position) {
                return visibleHistory.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                HistoryHolder holder;
                if (convertView == null) {
                    FrameLayout wrapper = new FrameLayout(context);
                    wrapper.setPadding(0, dp(context, 4), 0, dp(context, 4));

                    LinearLayout rowLayout = row(context);
                    rowLayout.setGravity(Gravity.CENTER_VERTICAL);
                    rowLayout.setBackground(shape(context, PANEL, 14, BORDER));
                    rowLayout.setPadding(dp(context, 10), dp(context, 10), dp(context, 6), dp(context, 10));

                    TextView badge = text(context, 13, ACCENT);
                    badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    badge.setGravity(Gravity.CENTER);
                    LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
                    badgeLp.setMarginEnd(dp(context, 10));
                    rowLayout.addView(badge, badgeLp);

                    LinearLayout info = column(context);
                    TextView rowTitle = text(context, 13, FOREGROUND);
                    rowTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                    rowTitle.setSingleLine();
                    rowTitle.setEllipsize(TextUtils.TruncateAt.END);
                    info.addView(rowTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

                    TextView rowMeta = text(context, 11, SECONDARY);
                    rowMeta.setSingleLine();
                    rowMeta.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    metaLp.topMargin = dp(context, 2);
                    info.addView(rowMeta, metaLp);

                    rowLayout.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1f));

                    ImageButton delBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
                    delBtn.setFocusable(false);
                    delBtn.setFocusableInTouchMode(false);
                    rowLayout.addView(delBtn, new LinearLayout.LayoutParams(dp(context, 32), dp(context, 32)));

                    wrapper.addView(rowLayout, new FrameLayout.LayoutParams(MATCH, WRAP));
                    holder = new HistoryHolder(rowLayout, badge, rowTitle, rowMeta, delBtn);
                    wrapper.setTag(holder);
                    convertView = wrapper;
                } else {
                    holder = (HistoryHolder) convertView.getTag();
                }

                BrowserPrefsStore.HistoryEntry entry = getItem(position);
                int tintBg = ICON_TINTS[position % ICON_TINTS.length];
                int tintFg = ICON_TEXT_COLORS[position % ICON_TEXT_COLORS.length];
                String labelSrc = entry.title.isBlank() ? formatDisplayHost(entry.url) : entry.title;
                String initial = labelSrc.isEmpty() ? "W" : labelSrc.substring(0, 1).toUpperCase(Locale.ROOT);

                holder.badge.setText(initial);
                holder.badge.setTextColor(tintFg);
                holder.badge.setBackground(shape(context, tintBg, 10, 0));
                holder.title.setText(labelSrc);
                String timeStr = formatHistoryTime(entry.visitedAt);
                String host = formatDisplayHost(entry.url);
                holder.meta.setText(timeStr.isEmpty() ? host : host + " · " + timeStr);

                holder.rowLayout.setOnClickListener(v -> {
                    hideKeyboard(historySearchInput);
                    callbacks.onOpenUrlInBrowser(entry.url);
                });
                holder.removeBtn.setOnClickListener(v -> {
                    prefs.removeHistoryAsync(entry.url, () -> mainHandler.post(() -> {
                        refreshFilteredHistory();
                        refreshHistoryCountAsync();
                    }));
                });
                return convertView;
            }
        };
        historyListView.setAdapter(historyAdapter);
        bodyHost.addView(historyListView, new FrameLayout.LayoutParams(MATCH, MATCH));

        historyPage.addView(bodyHost, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(historyPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void refreshFilteredHistory() {
        mainHandler.removeCallbacks(debouncedHistorySearch);
        final String query = historySearchInput != null ? historySearchInput.getText().toString().trim() : "";
        historySearchClearBtn.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        final int seq = historyQuerySeq.incrementAndGet();

        prefs.runHistoryIoAsync(() -> {
            if (historyQuerySeq.get() != seq) {
                return;
            }
            final int totalCount = prefs.getHistoryCount();
            final List<BrowserPrefsStore.HistoryEntry> matched = prefs.searchHistory(query);
            if (historyQuerySeq.get() != seq) {
                return;
            }
            mainHandler.post(() -> {
                if (historyQuerySeq.get() != seq) {
                    return;
                }
                visibleHistory.clear();
                visibleHistory.addAll(matched);
                historyAdapter.notifyDataSetChanged();

                historyHeaderTitle.setText(query.isEmpty()
                        ? context.getString(R.string.browser_history_count, totalCount)
                        : context.getString(R.string.browser_history) + " (" + matched.size() + "/" + totalCount + ")");
                historyClearBtn.setVisibility(totalCount > 0 ? VISIBLE : GONE);
                historySearchBar.setVisibility(totalCount > 0 ? VISIBLE : GONE);

                if (matched.isEmpty()) {
                    historyListView.setVisibility(GONE);
                    historyEmptyView.setVisibility(VISIBLE);
                    historyEmptyView.setText(totalCount == 0 ? R.string.browser_history_empty : R.string.browser_history_no_match);
                } else {
                    historyListView.setVisibility(VISIBLE);
                    historyEmptyView.setVisibility(GONE);
                }
            });
        });
    }

    private void confirmClearHistory() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.browser_history)
                .setMessage(R.string.browser_history_clear_confirm)
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    prefs.clearHistoryAsync(() -> mainHandler.post(() -> {
                        refreshHistoryCountAsync();
                        refreshFilteredHistory();
                        Toast.makeText(context, R.string.browser_history_cleared, Toast.LENGTH_SHORT).show();
                    }));
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- Full-screen Bookmarks Subpage ----

    private void buildBookmarksPage() {
        bookmarksPage = column(context);
        bookmarksPage.setBackgroundColor(BACKGROUND);

        bookmarksHeader = row(context);
        bookmarksHeader.setBackgroundColor(TOP_BAR_BG);
        bookmarksHeader.setElevation(dp(context, 1));
        bookmarksHeader.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets(bookmarksHeader);

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> navigateBackFromSubpage());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        bookmarksHeader.addView(backBtn, backLp);

        bookmarksHeaderTitle = text(context, 16, FOREGROUND);
        bookmarksHeaderTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        bookmarksHeader.addView(bookmarksHeaderTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

        bookmarksPage.addView(bookmarksHeader, new LinearLayout.LayoutParams(MATCH, WRAP));
        bookmarksPage.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        bookmarksListContainer = column(context);
        bookmarksListContainer.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 24));
        scroll.addView(bookmarksListContainer, new FrameLayout.LayoutParams(MATCH, WRAP));

        bookmarksPage.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        addView(bookmarksPage, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void refreshBookmarksPage() {
        bookmarksListContainer.removeAllViews();
        List<BrowserPrefsStore.Bookmark> bookmarks = prefs.getBookmarks();
        bookmarksHeaderTitle.setText(context.getString(R.string.settings_bookmarks_total, bookmarks.size()));

        if (bookmarks.isEmpty()) {
            TextView empty = text(context, 13, SECONDARY);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(context, 20), dp(context, 48), dp(context, 20), dp(context, 20));
            empty.setText(R.string.browser_bookmarks_empty);
            bookmarksListContainer.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }

        for (int i = 0; i < bookmarks.size(); i++) {
            BrowserPrefsStore.Bookmark bm = bookmarks.get(i);
            LinearLayout rowLayout = row(context);
            rowLayout.setGravity(Gravity.CENTER_VERTICAL);
            rowLayout.setBackground(shape(context, PANEL, 14, BORDER));
            rowLayout.setPadding(dp(context, 10), dp(context, 10), dp(context, 6), dp(context, 10));

            int tintBg = ICON_TINTS[i % ICON_TINTS.length];
            int tintFg = ICON_TEXT_COLORS[i % ICON_TEXT_COLORS.length];
            String initial = bm.title.isEmpty() ? "W" : bm.title.substring(0, 1).toUpperCase(Locale.ROOT);

            TextView badge = text(context, 14, tintFg);
            badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setText(initial);
            badge.setBackground(shape(context, tintBg, 10, 0));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
            badgeLp.setMarginEnd(dp(context, 10));
            rowLayout.addView(badge, badgeLp);

            LinearLayout info = column(context);
            TextView rowTitle = text(context, 13, FOREGROUND);
            rowTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            rowTitle.setSingleLine();
            rowTitle.setEllipsize(TextUtils.TruncateAt.END);
            rowTitle.setText(bm.title);
            info.addView(rowTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

            TextView rowUrl = text(context, 11, SECONDARY);
            rowUrl.setSingleLine();
            rowUrl.setEllipsize(TextUtils.TruncateAt.END);
            rowUrl.setText(bm.url);
            LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            urlLp.topMargin = dp(context, 2);
            info.addView(rowUrl, urlLp);

            rowLayout.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1f));

            ImageButton delBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
            delBtn.setOnClickListener(v -> {
                prefs.removeBookmark(bm.url);
                callbacks.onBrowserPrefsChanged(false);
                refreshBookmarksPage();
                refreshMainSummary();
            });
            rowLayout.addView(delBtn, new LinearLayout.LayoutParams(dp(context, 32), dp(context, 32)));

            rowLayout.setOnClickListener(v -> callbacks.onOpenUrlInBrowser(bm.url));

            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                rLp.topMargin = dp(context, 8);
            }
            bookmarksListContainer.addView(rowLayout, rLp);
        }
    }

    // ---- Helpers ----

    private TextView buildSectionLabel(int resId) {
        TextView tv = text(context, 12, SECONDARY);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setText(resId);
        return tv;
    }

    private LinearLayout.LayoutParams sectionLabelLp(boolean withTopGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = withTopGap ? dp(context, 18) : dp(context, 2);
        lp.bottomMargin = dp(context, 8);
        lp.setMarginStart(dp(context, 4));
        return lp;
    }

    private LinearLayout buildCard() {
        LinearLayout card = column(context);
        card.setBackground(shape(context, PANEL, 16, BORDER));
        return card;
    }

    private View buildInsetDivider() {
        View d = divider(context);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
        lp.setMarginStart(dp(context, 14));
        lp.setMarginEnd(dp(context, 14));
        d.setLayoutParams(lp);
        return d;
    }

    private View buildNavRow(String label, TextView trailingValue, Runnable onClick) {
        LinearLayout r = row(context);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(context, 14), dp(context, 14), dp(context, 14), dp(context, 14));

        TextView lbl = text(context, 14, FOREGROUND);
        lbl.setText(label);
        r.addView(lbl, new LinearLayout.LayoutParams(0, WRAP, 1f));

        r.addView(trailingValue, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView chevron = text(context, 15, SECONDARY);
        chevron.setText("›");
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        chevLp.setMarginStart(dp(context, 8));
        r.addView(chevron, chevLp);

        r.setOnClickListener(v -> onClick.run());
        return r;
    }

    private void hideKeyboard(View v) {
        InputMethodManager imm = context.getSystemService(InputMethodManager.class);
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    private static String formatDisplayHost(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = Uri.parse(url).getHost();
            if (host != null && !host.isBlank()) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Exception ignored) {
        }
        return url;
    }

    private static String formatHistoryTime(long visitedAt) {
        if (visitedAt <= 0L) {
            return "";
        }
        long diffMs = Math.max(0L, System.currentTimeMillis() - visitedAt);
        long minutes = diffMs / 60_000L;
        if (minutes < 1) {
            return "刚刚";
        }
        if (minutes < 60) {
            return minutes + "分钟前";
        }
        long hours = minutes / 60L;
        if (hours < 24) {
            return hours + "小时前";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(visitedAt));
    }

    private static final class HistoryHolder {
        final LinearLayout rowLayout;
        final TextView badge;
        final TextView title;
        final TextView meta;
        final ImageButton removeBtn;

        HistoryHolder(LinearLayout rowLayout, TextView badge, TextView title, TextView meta, ImageButton removeBtn) {
            this.rowLayout = rowLayout;
            this.badge = badge;
            this.title = title;
            this.meta = meta;
            this.removeBtn = removeBtn;
        }
    }
}
