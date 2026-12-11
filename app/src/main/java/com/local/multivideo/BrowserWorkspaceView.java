package com.local.multivideo;

import static com.local.multivideo.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Patterns;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen Chrome-style built-in browser with:
 * - Edge-to-edge top address bar (blends seamlessly behind status bar, zero black gap, zero back header)
 * - Multi-tab WebView with cleaned mobile/desktop UA, ad-host blocker, shared cookies
 * - Real-time 0ms in-process video sniffing (network requests + DOM/iframe/fetch/XHR)
 * - Draggable translucent floating bubble ("透明气泡") + video-only keep/discard overlay card
 */
final class BrowserWorkspaceView extends LinearLayout {
    interface Callbacks {
        void onNavigationStateChanged(boolean canGoBack, boolean canGoForward, boolean onHome);
        void onVideosKept(int newlyAdded, boolean openPlayerNow);
        void onToggleBottomBarRequested();
        void onOpenSettingsRequested(boolean openHistoryDirectly);
        void onShowWebCustomView(View view, WebChromeClient.CustomViewCallback callback);
        void onHideWebCustomView();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int OMNIBOX_BG = 0xfff3f5f8;
    private static final int[] SHORTCUT_TINTS = {
            0xffeaf1ff, 0xfffff2e8, 0xffeaf8f0, 0xfff3eeff
    };
    private static final int[] SHORTCUT_TEXT_COLORS = {
            0xff2f6bff, 0xffe67322, 0xff1e9e5a, 0xff7c4dff
    };
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final String[] AD_HOST_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "google-analytics.com", "googletagmanager.com", "adservice.google",
            "hm.baidu.com", "pos.baidu.com", "cpro.baidu.com", "cnzz.com",
            "umeng.com", "adserver.", "pagead2."
    };

    private static final class BrowserTab {
        final WebView webView;
        final List<VideoSource> detectedVideos = new ArrayList<>();
        String url = "";
        String title = "";
        String userAgent = "";
        boolean showingHome = true;
        boolean hasLoadedPage = false;
        boolean waitingForNewPageCommit = false;
        boolean loading = false;
        int progress = 100;

        BrowserTab(WebView webView) {
            this.webView = webView;
        }
    }

    private final Context context;
    private final Callbacks callbacks;
    private final BrowserPrefsStore prefs;
    private final PlaylistStore playlistStore;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<BrowserTab> tabs = new ArrayList<>();

    private LinearLayout topBar;
    private EditText urlInput;
    private ImageButton reloadStopBtn;
    private TextView tabCountBadge;
    private ImageButton menuBtn;
    private ProgressBar progressBar;

    private FrameLayout contentStage;
    private FrameLayout webContainer;
    private ScrollView homeView;
    private LinearLayout homeBookmarksContainer;
    private EditText homeSearchInput;

    private CaptureBubbleView captureBubble;
    private FrameLayout captureCardHost;
    private FrameLayout tabSheetHost;
    private PopupWindow menuPopup;

    private int activeTabIndex = -1;
    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private boolean bubblePositioned;
    private boolean captureCardVisible;
    private final Set<String> cardSelectedIds = new LinkedHashSet<>();

    BrowserWorkspaceView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.prefs = new BrowserPrefsStore(context);
        this.playlistStore = PlaylistStore.get(context);
        setOrientation(VERTICAL);
        setBackgroundColor(BACKGROUND);

        buildTopAddressBar();
        buildContentStage();
        createNewTab(null, true);
    }

    // ---- Public API for MainActivity ----

    void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        if (topBar != null) {
            topBar.setPadding(
                    safeLeft + dp(context, 10),
                    safeTop + dp(context, 6),
                    safeRight + dp(context, 10),
                    dp(context, 8));
        }
    }

    void goBack() {
        BrowserTab tab = activeTab();
        if (tab == null) {
            return;
        }
        if (tab.showingHome) {
            return;
        }
        if (tab.webView.canGoBack()) {
            tab.webView.goBack();
        } else {
            navigateTabToHome(tab);
        }
    }

    void goForward() {
        BrowserTab tab = activeTab();
        if (tab == null) {
            return;
        }
        if (tab.showingHome && !tab.url.isBlank()) {
            tab.showingHome = false;
            tab.waitingForNewPageCommit = false;
            tab.webView.onResume();
            syncActiveTabUi();
        } else if (tab.webView.canGoForward()) {
            tab.webView.goForward();
        }
    }

    void goHome() {
        BrowserTab current = activeTab();
        if (current != null && current.showingHome) {
            hideCaptureCard();
            refreshHomeBookmarks();
            syncActiveTabUi();
            return;
        }
        int existingBlankHome = findBlankHomeTabIndex();
        if (existingBlankHome >= 0) {
            selectTab(existingBlankHome);
            refreshHomeBookmarks();
            return;
        }
        createNewTab(null, true);
    }

    void onExternalPrefsChanged(boolean reloadUa) {
        refreshHomeBookmarks();
        if (reloadUa) {
            for (BrowserTab t : tabs) {
                applyUserAgent(t);
            }
            BrowserTab current = activeTab();
            if (current != null && !current.showingHome) {
                current.webView.reload();
            }
        }
    }

    private int findBlankHomeTabIndex() {
        for (int i = 0; i < tabs.size(); i++) {
            BrowserTab t = tabs.get(i);
            if (t.showingHome && t.url.isBlank()) {
                return i;
            }
        }
        return -1;
    }

    void openUrl(String url) {
        BrowserTab tab = activeTab();
        if (tab == null) {
            createNewTab(url, true);
        } else {
            loadInputInTab(tab, url);
        }
    }

    boolean handleBackPressed() {
        if (menuPopup != null && menuPopup.isShowing()) {
            menuPopup.dismiss();
            return true;
        }
        if (tabSheetHost != null && tabSheetHost.getVisibility() == VISIBLE) {
            hideTabSheet();
            return true;
        }
        if (captureCardVisible) {
            hideCaptureCard();
            return true;
        }
        if (urlInput != null && urlInput.hasFocus()) {
            urlInput.clearFocus();
            hideKeyboard(urlInput);
            syncOmniboxText();
            return true;
        }
        BrowserTab tab = activeTab();
        if (tab != null && !tab.showingHome) {
            if (tab.webView.canGoBack()) {
                tab.webView.goBack();
            } else {
                navigateTabToHome(tab);
            }
            return true;
        }
        return false;
    }

    void onHostResume() {
        BrowserTab tab = activeTab();
        if (tab != null && !tab.showingHome) {
            tab.webView.onResume();
        }
    }

    void onHostPause() {
        BrowserTab tab = activeTab();
        if (tab != null) {
            tab.webView.onPause();
        }
    }

    void destroyAll() {
        if (menuPopup != null) {
            menuPopup.dismiss();
            menuPopup = null;
        }
        for (BrowserTab tab : tabs) {
            try {
                tab.webView.stopLoading();
                tab.webView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
                tab.webView.destroy();
            } catch (Exception ignored) {
            }
        }
        tabs.clear();
        activeTabIndex = -1;
    }

    // ---- Top Chrome-Style Address Bar (Zero Black Bar!) ----

    private void buildTopAddressBar() {
        topBar = column(context);
        topBar.setBackgroundColor(TOP_BAR_BG);
        topBar.setElevation(dp(context, 1));
        topBar.setPadding(dp(context, 12), dp(context, 6), dp(context, 10), dp(context, 8));

        LinearLayout barRow = row(context);

        // Quark-style soft gray flat omnibox pill
        LinearLayout omnibox = row(context);
        omnibox.setBackground(shape(context, OMNIBOX_BG, 22, 0));
        omnibox.setPadding(dp(context, 12), 0, dp(context, 4), 0);

        ImageButton globeIcon = iconButton(context, Symbol.GLOBE, SECONDARY);
        globeIcon.setClickable(false);
        globeIcon.setFocusable(false);
        omnibox.addView(globeIcon, new LinearLayout.LayoutParams(dp(context, 22), dp(context, 22)));

        urlInput = new EditText(context);
        urlInput.setHint(R.string.browser_omnibox_hint);
        urlInput.setHintTextColor(0xff9aa1ae);
        urlInput.setTextColor(FOREGROUND);
        urlInput.setTextSize(14);
        urlInput.setSingleLine(true);
        urlInput.setBackground(null);
        urlInput.setPadding(dp(context, 8), 0, dp(context, 6), 0);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setSelectAllOnFocus(true);
        urlInput.setOnFocusChangeListener((v, hasFocus) -> {
            BrowserTab tab = activeTab();
            if (hasFocus) {
                if (tab != null && !tab.showingHome && !tab.url.isBlank()) {
                    urlInput.setText(tab.url);
                    urlInput.selectAll();
                } else {
                    urlInput.setText("");
                }
            } else {
                syncOmniboxText();
            }
        });
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                String query = urlInput.getText().toString().trim();
                urlInput.clearFocus();
                hideKeyboard(urlInput);
                if (!query.isEmpty()) {
                    BrowserTab tab = activeTab();
                    if (tab != null) {
                        loadInputInTab(tab, query);
                    }
                }
                return true;
            }
            return false;
        });
        omnibox.addView(urlInput, new LinearLayout.LayoutParams(0, MATCH, 1f));

        reloadStopBtn = iconButton(context, Symbol.RETRY, SECONDARY);
        reloadStopBtn.setContentDescription(context.getString(R.string.browser_reload));
        reloadStopBtn.setOnClickListener(v -> {
            BrowserTab tab = activeTab();
            if (tab == null || tab.showingHome) {
                return;
            }
            if (tab.loading) {
                tab.webView.stopLoading();
                tab.loading = false;
                tab.progress = 100;
                if (tab.waitingForNewPageCommit) {
                    tab.waitingForNewPageCommit = false;
                }
                syncActiveTabUi();
            } else {
                tab.webView.reload();
            }
        });
        omnibox.addView(reloadStopBtn, new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34)));

        barRow.addView(omnibox, new LinearLayout.LayoutParams(0, dp(context, 40), 1f));

        // Tab count square button [N]
        tabCountBadge = text(context, 12, FOREGROUND);
        tabCountBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tabCountBadge.setGravity(Gravity.CENTER);
        tabCountBadge.setBackground(borderStroke(context, 7, FOREGROUND, 1));
        tabCountBadge.setText("1");
        tabCountBadge.setContentDescription(context.getString(R.string.browser_tabs));
        tabCountBadge.setOnClickListener(v -> showTabSheet());
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(dp(context, 28), dp(context, 28));
        tabLp.setMarginStart(dp(context, 10));
        barRow.addView(tabCountBadge, tabLp);

        // Overflow menu button ⋮
        menuBtn = iconButton(context, Symbol.MORE, FOREGROUND);
        menuBtn.setContentDescription(context.getString(R.string.browser_menu));
        menuBtn.setOnClickListener(this::showBrowserMenu);
        LinearLayout.LayoutParams menuLp = new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34));
        menuLp.setMarginStart(dp(context, 4));
        barRow.addView(menuBtn, menuLp);

        topBar.addView(barRow, new LinearLayout.LayoutParams(MATCH, WRAP));
        addView(topBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        View hairline = divider(context);
        addView(hairline, new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        // Slim 2dp Quark-blue progress hairline directly beneath top bar
        progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x00000000));
        progressBar.setVisibility(GONE);
        addView(progressBar, new LinearLayout.LayoutParams(MATCH, dp(context, 2)));
    }

    // ---- Main Content Stage + Home Screen + Transparent Floating Bubble ----

    @SuppressLint("ClickableViewAccessibility")
    private void buildContentStage() {
        contentStage = new FrameLayout(context);
        contentStage.setBackgroundColor(BACKGROUND);

        webContainer = new FrameLayout(context);
        contentStage.addView(webContainer, new FrameLayout.LayoutParams(MATCH, MATCH));

        homeView = buildHomeView();
        contentStage.addView(homeView, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Draggable transparent capture bubble ("透明气泡")
        int bubbleSize = dp(context, 48);
        captureBubble = new CaptureBubbleView(context);
        setupCaptureBubbleTouch(captureBubble, bubbleSize);
        contentStage.addView(captureBubble, new FrameLayout.LayoutParams(bubbleSize, bubbleSize));

        contentStage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
            int w = r - l;
            int h = b - t;
            if (w <= 0 || h <= 0) {
                return;
            }
            if (!bubblePositioned) {
                bubblePositioned = true;
                positionBubbleFromPrefs(w, h, bubbleSize);
            } else {
                clampBubbleInsideStage(w, h, bubbleSize);
            }
        });

        // Floating video keep/discard confirmation card host
        captureCardHost = new FrameLayout(context);
        captureCardHost.setVisibility(GONE);
        contentStage.addView(captureCardHost, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Tab switcher sheet host
        tabSheetHost = new FrameLayout(context);
        tabSheetHost.setBackgroundColor(0x4d000000);
        tabSheetHost.setVisibility(GONE);
        tabSheetHost.setOnClickListener(v -> hideTabSheet());
        contentStage.addView(tabSheetHost, new FrameLayout.LayoutParams(MATCH, MATCH));

        addView(contentStage, new LinearLayout.LayoutParams(MATCH, 0, 1f));
    }

    private ScrollView buildHomeView() {
        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFillViewport(true);

        LinearLayout inner = column(context);
        inner.setGravity(Gravity.CENTER_HORIZONTAL);
        inner.setPadding(dp(context, 24), dp(context, 72), dp(context, 24), dp(context, 36));

        // Duoniao minimalist brand mark (transparent Van Gogh artwork + title)
        LinearLayout brandRow = row(context);
        brandRow.setGravity(Gravity.CENTER);
        ImageView brandLogo = new ImageView(context);
        brandLogo.setImageResource(R.drawable.ic_duoniao_logo);
        brandLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        brandLogo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(context, 42), dp(context, 42));
        logoLp.setMarginEnd(dp(context, 10));
        brandRow.addView(brandLogo, logoLp);

        TextView title = text(context, 26, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(R.string.browser_home_title);
        brandRow.addView(title, new LinearLayout.LayoutParams(WRAP, WRAP));
        inner.addView(brandRow, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView subtitle = text(context, 12, SECONDARY);
        subtitle.setText(R.string.browser_home_subtitle);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        subLp.topMargin = dp(context, 8);
        inner.addView(subtitle, subLp);

        // Signature Quark pure-white elevated search capsule
        LinearLayout searchBox = row(context);
        searchBox.setBackground(shape(context, PANEL, 26, 0xffdde3ee));
        searchBox.setElevation(dp(context, 3));
        searchBox.setPadding(dp(context, 18), dp(context, 5), dp(context, 6), dp(context, 5));
        homeSearchInput = new EditText(context);
        homeSearchInput.setHint(R.string.browser_omnibox_hint);
        homeSearchInput.setHintTextColor(0xff9aa1ae);
        homeSearchInput.setTextColor(FOREGROUND);
        homeSearchInput.setTextSize(15);
        homeSearchInput.setSingleLine(true);
        homeSearchInput.setBackground(null);
        homeSearchInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        homeSearchInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        homeSearchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                String q = homeSearchInput.getText().toString().trim();
                homeSearchInput.setText("");
                homeSearchInput.clearFocus();
                hideKeyboard(homeSearchInput);
                if (!q.isEmpty()) {
                    BrowserTab tab = activeTab();
                    if (tab != null) {
                        loadInputInTab(tab, q);
                    }
                }
                return true;
            }
            return false;
        });
        searchBox.addView(homeSearchInput, new LinearLayout.LayoutParams(0, dp(context, 42), 1f));

        Button goBtn = button(context, R.string.browser_go, true);
        goBtn.setPadding(dp(context, 16), 0, dp(context, 16), 0);
        goBtn.setOnClickListener(v -> {
            String q = homeSearchInput.getText().toString().trim();
            homeSearchInput.setText("");
            homeSearchInput.clearFocus();
            hideKeyboard(homeSearchInput);
            if (!q.isEmpty()) {
                BrowserTab tab = activeTab();
                if (tab != null) {
                    loadInputInTab(tab, q);
                }
            }
        });
        searchBox.addView(goBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 36)));

        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        searchLp.topMargin = dp(context, 28);
        inner.addView(searchBox, searchLp);

        // Quick bookmarks 4-column Quark icon grid
        homeBookmarksContainer = column(context);
        LinearLayout.LayoutParams bmGridLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        bmGridLp.topMargin = dp(context, 30);
        inner.addView(homeBookmarksContainer, bmGridLp);

        scroll.addView(inner, new FrameLayout.LayoutParams(MATCH, WRAP));
        refreshHomeBookmarks();
        return scroll;
    }

    private void refreshHomeBookmarks() {
        if (homeBookmarksContainer == null) {
            return;
        }
        homeBookmarksContainer.removeAllViews();
        List<BrowserPrefsStore.Bookmark> bookmarks = prefs.getBookmarks();
        if (bookmarks.isEmpty()) {
            TextView empty = text(context, 12, SECONDARY);
            empty.setGravity(Gravity.CENTER);
            empty.setText(R.string.browser_bookmarks_empty);
            homeBookmarksContainer.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }
        // Quark-style clean 4-column squircle icon grid
        int cols = 4;
        for (int i = 0; i < bookmarks.size(); i += cols) {
            LinearLayout rowLayout = row(context);
            rowLayout.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < bookmarks.size()) {
                    rowLayout.addView(buildBookmarkTile(bookmarks.get(idx), idx),
                            new LinearLayout.LayoutParams(0, WRAP, 1f));
                } else {
                    rowLayout.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1f));
                }
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                rowLp.topMargin = dp(context, 18);
            }
            homeBookmarksContainer.addView(rowLayout, rowLp);
        }
    }

    private View buildBookmarkTile(BrowserPrefsStore.Bookmark bm, int index) {
        LinearLayout tile = column(context);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4));

        int tintBg = SHORTCUT_TINTS[index % SHORTCUT_TINTS.length];
        int tintFg = SHORTCUT_TEXT_COLORS[index % SHORTCUT_TEXT_COLORS.length];

        TextView icon = text(context, 17, tintFg);
        icon.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        icon.setGravity(Gravity.CENTER);
        String initial = bm.title.isEmpty() ? "W" : bm.title.substring(0, 1).toUpperCase(Locale.ROOT);
        icon.setText(initial);
        icon.setBackground(shape(context, tintBg, 15, 0));
        tile.addView(icon, new LinearLayout.LayoutParams(dp(context, 46), dp(context, 46)));

        TextView label = text(context, 11, FOREGROUND);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setText(bm.title);
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lblLp.topMargin = dp(context, 7);
        tile.addView(label, lblLp);

        tile.setOnClickListener(v -> openUrl(bm.url));
        tile.setOnLongClickListener(v -> {
            new AlertDialog.Builder(context)
                    .setTitle(R.string.browser_remove_bookmark_title)
                    .setMessage(bm.title + "\n" + bm.url)
                    .setPositiveButton(R.string.confirm, (d, w) -> {
                        prefs.removeBookmark(bm.url);
                        refreshHomeBookmarks();
                    })
                    .setNegativeButton(R.string.cancel, null)
                    .show();
            return true;
        });
        return tile;
    }

    // ---- Tab Management ----

    private BrowserTab activeTab() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return null;
        }
        return tabs.get(activeTabIndex);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private BrowserTab createNewTab(String initialUrl, boolean switchTo) {
        WebView wv = new WebView(context);
        BrowserTab tab = new BrowserTab(wv);
        configureWebView(tab);
        tabs.add(tab);
        if (switchTo || activeTabIndex < 0) {
            selectTab(tabs.size() - 1);
        } else {
            updateTabCountBadge();
        }
        if (initialUrl != null && !initialUrl.isBlank()) {
            loadInputInTab(tab, initialUrl);
        }
        return tab;
    }

    private void selectTab(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        BrowserTab prev = activeTab();
        if (prev != null && prev != tabs.get(index)) {
            prev.webView.onPause();
        }
        activeTabIndex = index;
        BrowserTab current = tabs.get(index);
        webContainer.removeAllViews();
        if (current.webView.getParent() instanceof ViewGroup parent) {
            parent.removeView(current.webView);
        }
        webContainer.addView(current.webView, new FrameLayout.LayoutParams(MATCH, MATCH));
        if (!current.showingHome) {
            current.webView.onResume();
        } else {
            refreshHomeBookmarks();
        }
        hideCaptureCard();
        syncActiveTabUi();
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        BrowserTab removed = tabs.remove(index);
        try {
            webContainer.removeView(removed.webView);
            removed.webView.stopLoading();
            removed.webView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
            removed.webView.destroy();
        } catch (Exception ignored) {
        }
        if (tabs.isEmpty()) {
            activeTabIndex = -1;
            createNewTab(null, true);
        } else {
            int nextIndex = Math.min(index, tabs.size() - 1);
            activeTabIndex = -1;
            selectTab(nextIndex);
        }
    }

    private void navigateTabToHome(BrowserTab tab) {
        tab.showingHome = true;
        tab.waitingForNewPageCommit = false;
        tab.loading = false;
        tab.progress = 100;
        tab.detectedVideos.clear();
        tab.webView.stopLoading();
        tab.webView.onPause();
        hideCaptureCard();
        refreshHomeBookmarks();
        syncActiveTabUi();
    }

    private void loadInputInTab(BrowserTab tab, String rawInput) {
        String targetUrl = resolveUserInputToUrl(rawInput);
        if (targetUrl == null) {
            return;
        }
        boolean wasShowingHome = tab.showingHome;
        boolean hadPreviousPage = tab.hasLoadedPage || !tab.url.isBlank();
        tab.showingHome = false;
        tab.hasLoadedPage = true;
        tab.waitingForNewPageCommit = wasShowingHome && hadPreviousPage;
        tab.url = targetUrl;
        tab.title = "";
        tab.loading = true;
        tab.progress = 15;
        tab.detectedVideos.clear();
        tab.webView.onResume();
        hideCaptureCard();
        syncActiveTabUi();
        tab.webView.loadUrl(targetUrl);
    }

    private String resolveUserInputToUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return trimmed;
        }
        if (!trimmed.contains(" ") && trimmed.contains(".")) {
            int slash = trimmed.indexOf('/');
            String hostPart = slash > 0 ? trimmed.substring(0, slash) : trimmed;
            int colon = hostPart.indexOf(':');
            if (colon > 0) {
                hostPart = hostPart.substring(0, colon);
            }
            if (Patterns.DOMAIN_NAME.matcher(hostPart).matches()) {
                return "https://" + trimmed;
            }
        }
        return prefs.buildSearchUrl(trimmed);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView(BrowserTab tab) {
        WebView wv = tab.webView;
        wv.setBackgroundColor(BACKGROUND);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        applyUserAgent(tab);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, true);

        wv.addJavascriptInterface(new TabSnifferBridge(tab), VideoSniffer.JS_BRIDGE_NAME);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    boolean changed = !url.equals(tab.url);
                    tab.url = url;
                    tab.showingHome = false;
                    tab.hasLoadedPage = true;
                    if (changed) {
                        tab.detectedVideos.clear();
                    }
                }
                tab.loading = true;
                tab.progress = 15;
                if (tab == activeTab()) {
                    syncActiveTabUi();
                }
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                if (tab.waitingForNewPageCommit) {
                    tab.waitingForNewPageCommit = false;
                    if (tab == activeTab()) {
                        syncActiveTabUi();
                    } else {
                        tab.webView.setVisibility(VISIBLE);
                    }
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    tab.url = url;
                }
                String title = view.getTitle();
                if (title != null && !title.isBlank()) {
                    tab.title = title;
                }
                tab.waitingForNewPageCommit = false;
                tab.loading = false;
                tab.progress = 100;
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    prefs.recordHistory(tab.title, url);
                }
                injectSnifferJs(tab);
                if (tab == activeTab()) {
                    syncActiveTabUi();
                } else {
                    tab.webView.setVisibility(VISIBLE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame() && tab.waitingForNewPageCommit) {
                    tab.waitingForNewPageCommit = false;
                    if (tab == activeTab()) {
                        syncActiveTabUi();
                    } else {
                        tab.webView.setVisibility(VISIBLE);
                    }
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) {
                    return false;
                }
                String scheme = request.getUrl().getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    return false;
                }
                // Block deep-link hijack schemes (like mttbrowser://, baiduboxapp://, etc.)
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                Uri reqUri = request.getUrl();
                if (!request.isForMainFrame()) {
                    VideoSource candidate = VideoSniffer.inspectRequest(
                            request, tab.url, tab.title, tab.userAgent);
                    if (candidate != null) {
                        mainHandler.post(() -> recordTabVideo(tab, candidate));
                    } else if (prefs.isAdBlockEnabled() && isBlockedAdHost(reqUri)) {
                        return new WebResourceResponse(
                                "text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                tab.progress = newProgress;
                tab.loading = newProgress < 100;
                if (tab == activeTab()) {
                    updateProgressAndReload(tab);
                }
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title != null && !title.isBlank()) {
                    tab.title = title;
                    if (!tab.showingHome && !tab.url.isBlank()) {
                        prefs.recordHistory(title, tab.url);
                    }
                    if (tab == activeTab()) {
                        syncOmniboxText();
                    }
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                WebView.HitTestResult hit = view.getHitTestResult();
                String extra = hit != null ? hit.getExtra() : null;
                if (extra != null && (extra.startsWith("http://") || extra.startsWith("https://"))) {
                    createNewTab(extra, true);
                    return true;
                }
                // Handle JS window.open() in a new tab cleanly
                BrowserTab newTab = createNewTab(null, true);
                newTab.showingHome = false;
                syncActiveTabUi();
                if (resultMsg != null && resultMsg.obj instanceof WebView.WebViewTransport transport) {
                    transport.setWebView(newTab.webView);
                    resultMsg.sendToTarget();
                    return true;
                }
                return false;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                callbacks.onShowWebCustomView(view, callback);
            }

            @Override
            public void onHideCustomView() {
                callbacks.onHideWebCustomView();
            }
        });
    }

    private void applyUserAgent(BrowserTab tab) {
        WebSettings s = tab.webView.getSettings();
        String ua = prefs.isDesktopUa()
                ? DESKTOP_UA
                : VideoSniffer.cleanMobileUserAgent(WebSettings.getDefaultUserAgent(context));
        tab.userAgent = ua;
        s.setUserAgentString(ua);
    }

    private static boolean isBlockedAdHost(Uri uri) {
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        for (String kw : AD_HOST_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private void injectSnifferJs(BrowserTab tab) {
        if (tab == null || tab.showingHome) {
            return;
        }
        try {
            tab.webView.evaluateJavascript(VideoSniffer.DOM_SCAN_JS, null);
        } catch (Exception ignored) {
        }
    }

    private void recordTabVideo(BrowserTab tab, VideoSource candidate) {
        if (candidate == null || !tabs.contains(tab) || tab.showingHome) {
            return;
        }
        for (VideoSource existing : tab.detectedVideos) {
            if (existing.uri.equals(candidate.uri)) {
                return;
            }
        }
        if (tab.detectedVideos.size() >= 15) {
            return;
        }
        String badge = candidate.formatBadge();
        if ("HLS".equals(badge) || "DASH".equals(badge)) {
            tab.detectedVideos.add(0, candidate);
        } else {
            tab.detectedVideos.add(candidate);
        }
        if (tab == activeTab()) {
            updateCaptureBubbleState();
            if (captureCardVisible) {
                renderCaptureCardContent(tab);
            }
        }
    }

    // ---- Sync UI ----

    private void syncActiveTabUi() {
        BrowserTab tab = activeTab();
        if (tab == null) {
            return;
        }
        homeView.setVisibility(tab.showingHome ? VISIBLE : GONE);
        webContainer.setVisibility(tab.showingHome ? GONE : VISIBLE);
        tab.webView.setVisibility((!tab.showingHome && tab.waitingForNewPageCommit) ? INVISIBLE : VISIBLE);
        captureBubble.setVisibility(tab.showingHome ? GONE : VISIBLE);

        syncOmniboxText();
        updateProgressAndReload(tab);
        updateTabCountBadge();
        updateCaptureBubbleState();

        boolean canBack = !tab.showingHome;
        boolean canFwd = (!tab.showingHome && tab.webView.canGoForward())
                || (tab.showingHome && !tab.url.isBlank());
        callbacks.onNavigationStateChanged(canBack, canFwd, tab.showingHome);
    }

    private void syncOmniboxText() {
        if (urlInput == null || urlInput.hasFocus()) {
            return;
        }
        BrowserTab tab = activeTab();
        if (tab == null || tab.showingHome) {
            urlInput.setText("");
            return;
        }
        if (tab.title != null && !tab.title.isBlank() && !tab.title.equalsIgnoreCase("about:blank")) {
            urlInput.setText(tab.title);
        } else {
            urlInput.setText(formatDisplayHost(tab.url));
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

    private void updateProgressAndReload(BrowserTab tab) {
        if (tab.showingHome || !tab.loading || tab.progress >= 100) {
            progressBar.setVisibility(GONE);
            reloadStopBtn.setImageDrawable(new ControlIcon(context, Symbol.RETRY, SECONDARY));
        } else {
            progressBar.setVisibility(VISIBLE);
            progressBar.setProgress(Math.max(8, tab.progress));
            reloadStopBtn.setImageDrawable(new ControlIcon(context, Symbol.CLOSE, SECONDARY));
        }
    }

    private void updateTabCountBadge() {
        if (tabCountBadge != null) {
            tabCountBadge.setText(String.valueOf(Math.max(1, tabs.size())));
        }
    }

    private void updateCaptureBubbleState() {
        BrowserTab tab = activeTab();
        int count = (tab == null || tab.showingHome) ? 0 : tab.detectedVideos.size();
        captureBubble.setDetectedCount(count);
    }

    // ---- Transparent Capture Bubble Touch & Video Keep/Discard Card ----

    @SuppressLint("ClickableViewAccessibility")
    private void setupCaptureBubbleTouch(CaptureBubbleView view, int bubbleSize) {
        int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        final float[] down = new float[4]; // rawX, rawY, startTransX, startTransY
        final boolean[] dragging = new boolean[1];

        view.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    down[0] = event.getRawX();
                    down[1] = event.getRawY();
                    down[2] = v.getTranslationX();
                    down[3] = v.getTranslationY();
                    dragging[0] = false;
                    view.setPressedVisual(true);
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dx = event.getRawX() - down[0];
                    float dy = event.getRawY() - down[1];
                    if (!dragging[0] && Math.hypot(dx, dy) > touchSlop) {
                        dragging[0] = true;
                    }
                    if (dragging[0]) {
                        int maxX = Math.max(0, contentStage.getWidth() - bubbleSize);
                        int maxY = Math.max(0, contentStage.getHeight() - bubbleSize);
                        v.setTranslationX(clamp(down[2] + dx, dp(context, 6), Math.max(dp(context, 6), maxX - dp(context, 6))));
                        v.setTranslationY(clamp(down[3] + dy, dp(context, 10), Math.max(dp(context, 10), maxY - dp(context, 10))));
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP -> {
                    view.setPressedVisual(false);
                    if (dragging[0]) {
                        snapBubbleToSide(bubbleSize);
                    } else {
                        onCaptureBubbleClicked();
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL -> {
                    view.setPressedVisual(false);
                    return true;
                }
            }
            return false;
        });
    }

    private void positionBubbleFromPrefs(int stageW, int stageH, int size) {
        int marginX = dp(context, 10);
        int marginY = dp(context, 12);
        int maxX = Math.max(marginX, stageW - size - marginX);
        int maxY = Math.max(marginY, stageH - size - marginY);
        float x = prefs.getBubbleXRatio() * maxX;
        float y = prefs.getBubbleYRatio() * maxY;
        captureBubble.setTranslationX(clamp(x, marginX, maxX));
        captureBubble.setTranslationY(clamp(y, marginY, maxY));
    }

    private void clampBubbleInsideStage(int stageW, int stageH, int size) {
        int marginX = dp(context, 10);
        int marginY = dp(context, 12);
        int maxX = Math.max(marginX, stageW - size - marginX);
        int maxY = Math.max(marginY, stageH - size - marginY);
        captureBubble.setTranslationX(clamp(captureBubble.getTranslationX(), marginX, maxX));
        captureBubble.setTranslationY(clamp(captureBubble.getTranslationY(), marginY, maxY));
    }

    private void snapBubbleToSide(int size) {
        int stageW = contentStage.getWidth();
        int stageH = contentStage.getHeight();
        if (stageW <= 0 || stageH <= 0) {
            return;
        }
        int marginX = dp(context, 10);
        int maxX = Math.max(marginX, stageW - size - marginX);
        float centerX = captureBubble.getTranslationX() + size * 0.5f;
        float targetX = centerX < stageW * 0.5f ? marginX : maxX;
        captureBubble.animate().translationX(targetX).setDuration(140).start();
        prefs.saveBubblePosition(targetX / Math.max(1f, maxX),
                captureBubble.getTranslationY() / Math.max(1f, stageH - size));
    }

    private void onCaptureBubbleClicked() {
        BrowserTab tab = activeTab();
        if (tab == null || tab.showingHome) {
            return;
        }
        // Trigger an immediate DOM/iframe scan right now in case a lazy player just loaded.
        injectSnifferJs(tab);
        cardSelectedIds.clear();
        for (VideoSource src : tab.detectedVideos) {
            if (!playlistStore.containsUri(src.uri)) {
                cardSelectedIds.add(src.id);
                break;
            }
        }
        if (cardSelectedIds.isEmpty() && !tab.detectedVideos.isEmpty()) {
            cardSelectedIds.add(tab.detectedVideos.get(0).id);
        }
        showCaptureCard(tab);
    }

    private void showCaptureCard(BrowserTab tab) {
        captureCardVisible = true;
        captureCardHost.setVisibility(VISIBLE);
        renderCaptureCardContent(tab);
    }

    private void hideCaptureCard() {
        captureCardVisible = false;
        if (captureCardHost != null) {
            captureCardHost.removeAllViews();
            captureCardHost.setVisibility(GONE);
        }
    }

    private void renderCaptureCardContent(BrowserTab tab) {
        captureCardHost.removeAllViews();

        LinearLayout card = column(context);
        card.setBackground(shape(context, 0xfcffffff, 20, BORDER));
        card.setElevation(dp(context, 14));
        card.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14));

        // Header
        LinearLayout header = row(context);
        TextView titleView = text(context, 15, FOREGROUND);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        int count = tab.detectedVideos.size();
        titleView.setText(count > 0
                ? context.getString(R.string.overlay_found_title, count)
                : context.getString(R.string.overlay_no_video_title));
        header.addView(titleView, new LinearLayout.LayoutParams(0, WRAP, 1f));

        ImageButton closeBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        closeBtn.setOnClickListener(v -> hideCaptureCard());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));
        card.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Ensure at least 1 selected when hits arrive live while card is open
        if (cardSelectedIds.isEmpty() && !tab.detectedVideos.isEmpty()) {
            cardSelectedIds.add(tab.detectedVideos.get(0).id);
        }

        if (tab.detectedVideos.isEmpty()) {
            TextView empty = text(context, 12, SECONDARY);
            empty.setText(R.string.browser_capture_empty_hint);
            empty.setLineSpacing(dp(context, 2), 1f);
            LinearLayout.LayoutParams empLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            empLp.topMargin = dp(context, 10);
            card.addView(empty, empLp);
        } else {
            ScrollView scroll = new ScrollView(context);
            LinearLayout list = column(context);
            for (int i = 0; i < tab.detectedVideos.size(); i++) {
                VideoSource src = tab.detectedVideos.get(i);
                View item = buildCaptureHitRow(tab, src);
                LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                if (i > 0) {
                    itemLp.topMargin = dp(context, 6);
                }
                list.addView(item, itemLp);
            }
            scroll.addView(list, new FrameLayout.LayoutParams(MATCH, WRAP));
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    MATCH, tab.detectedVideos.size() > 3 ? dp(context, 210) : WRAP);
            scrollLp.topMargin = dp(context, 10);
            card.addView(scroll, scrollLp);
        }

        View div = divider(context);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
        divLp.topMargin = dp(context, 12);
        divLp.bottomMargin = dp(context, 10);
        card.addView(div, divLp);

        // Actions
        LinearLayout actions = row(context);
        if (tab.detectedVideos.isEmpty()) {
            Button closeAction = button(context, R.string.overlay_close, false);
            closeAction.setOnClickListener(v -> hideCaptureCard());
            actions.addView(closeAction, new LinearLayout.LayoutParams(0, dp(context, 38), 1f));

            Button rescanBtn = button(context, R.string.overlay_retry, true);
            rescanBtn.setOnClickListener(v -> {
                injectSnifferJs(tab);
                mainHandler.postDelayed(() -> {
                    if (captureCardVisible && tab == activeTab()) {
                        renderCaptureCardContent(tab);
                    }
                }, 450);
            });
            LinearLayout.LayoutParams rescanLp = new LinearLayout.LayoutParams(0, dp(context, 38), 1f);
            rescanLp.setMarginStart(dp(context, 8));
            actions.addView(rescanBtn, rescanLp);
        } else {
            Button discardBtn = button(context, R.string.overlay_discard, false);
            discardBtn.setOnClickListener(v -> hideCaptureCard());
            actions.addView(discardBtn, new LinearLayout.LayoutParams(0, dp(context, 38), 0.9f));

            int selectedCount = countCardSelected(tab);
            Button keepBtn = button(context, R.string.overlay_keep, true);
            keepBtn.setText(selectedCount > 1
                    ? context.getString(R.string.overlay_keep_count, selectedCount)
                    : context.getString(R.string.overlay_keep));
            keepBtn.setEnabled(selectedCount > 0);
            keepBtn.setAlpha(selectedCount > 0 ? 1f : 0.45f);
            keepBtn.setOnClickListener(v -> commitSelectedVideos(tab, false));
            LinearLayout.LayoutParams keepLp = new LinearLayout.LayoutParams(0, dp(context, 38), 1.1f);
            keepLp.setMarginStart(dp(context, 8));
            actions.addView(keepBtn, keepLp);

            Button keepPlayBtn = button(context, R.string.browser_keep_and_play, false);
            keepPlayBtn.setEnabled(selectedCount > 0);
            keepPlayBtn.setAlpha(selectedCount > 0 ? 1f : 0.45f);
            keepPlayBtn.setOnClickListener(v -> commitSelectedVideos(tab, true));
            LinearLayout.LayoutParams kpLp = new LinearLayout.LayoutParams(0, dp(context, 38), 1.1f);
            kpLp.setMarginStart(dp(context, 8));
            actions.addView(keepPlayBtn, kpLp);
        }
        card.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                Math.min(dp(context, 344), Math.max(dp(context, 280), contentStage.getWidth() - dp(context, 28))),
                WRAP,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        cardLp.topMargin = dp(context, 16);
        captureCardHost.addView(card, cardLp);
    }

    private View buildCaptureHitRow(BrowserTab tab, VideoSource src) {
        boolean selected = cardSelectedIds.contains(src.id);
        boolean alreadySaved = playlistStore.containsUri(src.uri);

        LinearLayout item = row(context);
        item.setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9));
        item.setBackground(shape(context,
                selected ? ACCENT_SOFT : SURFACE_SUBTLE,
                14,
                selected ? ACCENT : 0));

        TextView check = text(context, 12, selected ? ON_ACCENT : SECONDARY);
        check.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        check.setGravity(Gravity.CENTER);
        check.setText(selected ? "✓" : "");
        check.setBackground(shape(context,
                selected ? ACCENT : PANEL,
                11,
                selected ? 0 : BORDER));
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(dp(context, 22), dp(context, 22));
        checkLp.setMarginEnd(dp(context, 10));
        item.addView(check, checkLp);

        LinearLayout info = column(context);
        TextView title = text(context, 13, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setText(src.title);
        info.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout meta = row(context);
        TextView badge = text(context, 10, ACCENT);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setText(src.formatBadge());
        badge.setPadding(dp(context, 6), dp(context, 1), dp(context, 6), dp(context, 1));
        badge.setBackground(shape(context, ACCENT_SOFT, 6, 0));
        meta.addView(badge, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView host = text(context, 11, SECONDARY);
        host.setSingleLine();
        host.setEllipsize(TextUtils.TruncateAt.END);
        host.setText(src.hostSummary());
        LinearLayout.LayoutParams hostLp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        hostLp.setMarginStart(dp(context, 6));
        meta.addView(host, hostLp);

        if (alreadySaved) {
            TextView saved = text(context, 10, ACCENT);
            saved.setText(R.string.overlay_already_saved);
            LinearLayout.LayoutParams savedLp = new LinearLayout.LayoutParams(WRAP, WRAP);
            savedLp.setMarginStart(dp(context, 6));
            meta.addView(saved, savedLp);
        }

        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        metaLp.topMargin = dp(context, 4);
        info.addView(meta, metaLp);

        item.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1f));
        item.setOnClickListener(v -> {
            if (cardSelectedIds.contains(src.id)) {
                cardSelectedIds.remove(src.id);
            } else {
                cardSelectedIds.add(src.id);
            }
            renderCaptureCardContent(tab);
        });
        return item;
    }

    private int countCardSelected(BrowserTab tab) {
        int n = 0;
        for (VideoSource src : tab.detectedVideos) {
            if (cardSelectedIds.contains(src.id)) {
                n++;
            }
        }
        return n;
    }

    private void commitSelectedVideos(BrowserTab tab, boolean openPlayerNow) {
        int newlyAdded = 0;
        for (VideoSource src : tab.detectedVideos) {
            if (cardSelectedIds.contains(src.id) && playlistStore.add(src, true)) {
                newlyAdded++;
            }
        }
        hideCaptureCard();
        if (newlyAdded > 0) {
            Toast.makeText(context,
                    context.getString(R.string.overlay_kept_toast, newlyAdded, playlistStore.size()),
                    Toast.LENGTH_SHORT).show();
        } else if (!openPlayerNow) {
            Toast.makeText(context, R.string.share_already_exists, Toast.LENGTH_SHORT).show();
        }
        callbacks.onVideosKept(newlyAdded, openPlayerNow);
    }

    // ---- Tab Switcher Sheet ----

    private void showTabSheet() {
        hideCaptureCard();
        tabSheetHost.removeAllViews();

        LinearLayout sheet = column(context);
        sheet.setBackground(shape(context, PANEL, 20, BORDER));
        sheet.setElevation(dp(context, 12));
        sheet.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14));
        sheet.setOnClickListener(v -> {}); // consume clicks inside sheet

        LinearLayout header = row(context);
        TextView title = text(context, 15, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(context.getString(R.string.browser_tabs_count, tabs.size()));
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button newTabBtn = button(context, R.string.browser_new_tab, true);
        newTabBtn.setOnClickListener(v -> {
            hideTabSheet();
            createNewTab(null, true);
        });
        header.addView(newTabBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));
        sheet.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(context);
        LinearLayout list = column(context);
        for (int i = 0; i < tabs.size(); i++) {
            final int idx = i;
            BrowserTab t = tabs.get(i);
            boolean current = i == activeTabIndex;

            LinearLayout row = row(context);
            row.setPadding(dp(context, 12), dp(context, 10), dp(context, 8), dp(context, 10));
            row.setBackground(shape(context, current ? ACCENT_SOFT : SURFACE_SUBTLE, 14, current ? ACCENT : 0));

            LinearLayout info = column(context);
            TextView tabTitle = text(context, 13, FOREGROUND);
            tabTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            tabTitle.setSingleLine();
            tabTitle.setEllipsize(TextUtils.TruncateAt.END);
            tabTitle.setText(t.showingHome
                    ? context.getString(R.string.browser_new_tab)
                    : (t.title.isBlank() ? formatDisplayHost(t.url) : t.title));
            info.addView(tabTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

            if (!t.showingHome && !t.url.isBlank()) {
                TextView sub = text(context, 11, SECONDARY);
                sub.setSingleLine();
                sub.setEllipsize(TextUtils.TruncateAt.END);
                String videoTag = t.detectedVideos.isEmpty()
                        ? ""
                        : " · " + context.getString(R.string.browser_tab_videos_badge, t.detectedVideos.size());
                sub.setText(formatDisplayHost(t.url) + videoTag);
                info.addView(sub, new LinearLayout.LayoutParams(MATCH, WRAP));
            }
            row.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1f));

            ImageButton close = iconButton(context, Symbol.CLOSE, SECONDARY);
            close.setOnClickListener(v -> {
                closeTab(idx);
                if (tabSheetHost.getVisibility() == VISIBLE) {
                    showTabSheet();
                }
            });
            row.addView(close, new LinearLayout.LayoutParams(dp(context, 32), dp(context, 32)));

            row.setOnClickListener(v -> {
                hideTabSheet();
                selectTab(idx);
            });
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                rLp.topMargin = dp(context, 6);
            }
            list.addView(row, rLp);
        }
        scroll.addView(list, new FrameLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                MATCH, tabs.size() > 5 ? dp(context, 280) : WRAP);
        scLp.topMargin = dp(context, 10);
        sheet.addView(scroll, scLp);

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                Math.min(dp(context, 344), Math.max(dp(context, 280), contentStage.getWidth() - dp(context, 28))),
                WRAP,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        sheetLp.topMargin = dp(context, 14);
        tabSheetHost.addView(sheet, sheetLp);
        tabSheetHost.setVisibility(VISIBLE);
    }

    private void hideTabSheet() {
        tabSheetHost.removeAllViews();
        tabSheetHost.setVisibility(GONE);
    }

    // ---- Browser Overflow Menu ----

    private void showBrowserMenu(View anchor) {
        LinearLayout panel = column(context);
        panel.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 12));

        BrowserTab tab = activeTab();
        boolean onPage = tab != null && !tab.showingHome && !tab.url.isBlank();

        addMenuAction(panel, context.getString(R.string.browser_new_tab), false, () -> createNewTab(null, true));

        if (onPage) {
            boolean saved = prefs.isBookmarked(tab.url);
            addMenuAction(panel,
                    context.getString(saved ? R.string.browser_unbookmark : R.string.browser_bookmark_page),
                    false,
                    () -> {
                        if (saved) {
                            prefs.removeBookmark(tab.url);
                            Toast.makeText(context, R.string.browser_bookmark_removed, Toast.LENGTH_SHORT).show();
                        } else {
                            prefs.addBookmark(tab.title, tab.url);
                            Toast.makeText(context, R.string.browser_bookmark_added, Toast.LENGTH_SHORT).show();
                        }
                        refreshHomeBookmarks();
                    });
        }

        addMenuAction(panel, context.getString(R.string.browser_history), false,
                () -> callbacks.onOpenSettingsRequested(true));
        addMenuAction(panel, context.getString(R.string.settings_title), false,
                () -> callbacks.onOpenSettingsRequested(false));
        addMenuAction(panel, context.getString(R.string.browser_toggle_bottom_bar), false,
                callbacks::onToggleBottomBarRequested);

        menuPopup = panelPopup(panel, 196);
        menuPopup.setOnDismissListener(() -> menuPopup = null);
        menuPopup.showAsDropDown(anchor, 0, dp(context, 8), Gravity.END);
    }

    private void addMenuAction(LinearLayout panel, String label, boolean primary, Runnable action) {
        Button btn = button(context, R.string.confirm, primary);
        btn.setText(label);
        btn.setOnClickListener(v -> {
            if (menuPopup != null) {
                menuPopup.dismiss();
            }
            action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, dp(context, 36));
        lp.bottomMargin = dp(context, 6);
        panel.addView(btn, lp);
    }

    private void hideKeyboard(View v) {
        InputMethodManager imm = context.getSystemService(InputMethodManager.class);
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    // ---- JS Bridge ----

    private final class TabSnifferBridge {
        private final BrowserTab tab;

        TabSnifferBridge(BrowserTab tab) {
            this.tab = tab;
        }

        @JavascriptInterface
        public void onVideoFound(String mediaUrl, String domTitle, String posterUrl, String mimeType) {
            String effectiveTitle = (domTitle != null && !domTitle.isBlank()) ? domTitle : tab.title;
            VideoSource candidate = VideoSniffer.inspectDomVideo(
                    mediaUrl, effectiveTitle, posterUrl, mimeType, tab.url, tab.userAgent);
            if (candidate != null) {
                mainHandler.post(() -> recordTabVideo(tab, candidate));
            }
        }
    }

    // ---- Translucent Glass Capture Bubble ("透明气泡") ----

    private static final class CaptureBubbleView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path playPath = new Path();
        private final float density;

        private int detectedCount;
        private boolean pressed;

        CaptureBubbleView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            fillPaint.setStyle(Paint.Style.FILL);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(1.6f * density);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
            badgeBgPaint.setStyle(Paint.Style.FILL);
            badgeBgPaint.setColor(ACCENT);
            badgeTextPaint.setColor(ON_ACCENT);
            badgeTextPaint.setTextSize(10f * density);
            badgeTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
            badgeTextPaint.setTextAlign(Paint.Align.CENTER);
            setContentDescription(context.getString(R.string.overlay_bubble_desc));
            updateAlpha();
        }

        void setDetectedCount(int count) {
            if (this.detectedCount != count) {
                this.detectedCount = count;
                updateAlpha();
                invalidate();
            }
        }

        void setPressedVisual(boolean isPressed) {
            if (this.pressed != isPressed) {
                this.pressed = isPressed;
                updateAlpha();
                invalidate();
            }
        }

        private void updateAlpha() {
            if (pressed) {
                setAlpha(1.0f);
            } else if (detectedCount > 0) {
                setAlpha(0.90f);
            } else {
                setAlpha(0.62f);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float radius = Math.min(w, h) * 0.5f - 2.4f * density;
            boolean hasVideo = detectedCount > 0;

            // Frosted pearl-white glass bubble (crisp on white pages AND dark videos)
            fillPaint.setColor(hasVideo ? 0xebffffff : 0xc8ffffff);
            canvas.drawCircle(cx, cy, radius, fillPaint);

            ringPaint.setColor(hasVideo ? ACCENT : 0x551a1d24);
            canvas.drawCircle(cx, cy, radius, ringPaint);

            float s = radius * 0.50f;
            iconPaint.setColor(hasVideo ? ACCENT : 0xcc1a1d24);
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(1.6f * density);
            float corner = s * 0.45f;
            canvas.drawLine(cx - s, cy - s + corner, cx - s, cy - s, iconPaint);
            canvas.drawLine(cx - s, cy - s, cx - s + corner, cy - s, iconPaint);
            canvas.drawLine(cx + s - corner, cy - s, cx + s, cy - s, iconPaint);
            canvas.drawLine(cx + s, cy - s, cx + s, cy - s + corner, iconPaint);
            canvas.drawLine(cx - s, cy + s - corner, cx - s, cy + s, iconPaint);
            canvas.drawLine(cx - s, cy + s, cx - s + corner, cy + s, iconPaint);
            canvas.drawLine(cx + s - corner, cy + s, cx + s, cy + s, iconPaint);
            canvas.drawLine(cx + s, cy + s, cx + s, cy + s - corner, iconPaint);

            iconPaint.setStyle(Paint.Style.FILL);
            float tri = s * 0.48f;
            playPath.reset();
            playPath.moveTo(cx - tri * 0.65f, cy - tri);
            playPath.lineTo(cx + tri * 1.05f, cy);
            playPath.lineTo(cx - tri * 0.65f, cy + tri);
            playPath.close();
            canvas.drawPath(playPath, iconPaint);

            if (hasVideo) {
                float bx = cx + radius * 0.62f;
                float by = cy - radius * 0.62f;
                float br = 7.5f * density;
                canvas.drawCircle(bx, by, br, badgeBgPaint);
                String label = detectedCount > 9 ? "9+" : String.valueOf(detectedCount);
                Paint.FontMetrics fm = badgeTextPaint.getFontMetrics();
                float ty = by - (fm.ascent + fm.descent) * 0.5f;
                canvas.drawText(label, bx, ty, badgeTextPaint);
            }
        }
    }
}
