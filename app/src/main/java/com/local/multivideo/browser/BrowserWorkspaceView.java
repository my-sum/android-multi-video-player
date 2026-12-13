package com.local.multivideo.browser;

import static com.local.multivideo.core.PlayerTheme.*;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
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
import android.webkit.WebViewDatabase;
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

import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.discovery.BackgroundDiscoveryService;
import com.local.multivideo.discovery.DiscoveryConfigStore;
import com.local.multivideo.discovery.DiscoveryEngine;
import com.local.multivideo.discovery.DiscoveryProgressView;
import com.local.multivideo.discovery.DiscoverySeed;
import com.local.multivideo.player.PlaylistStore;
import com.local.multivideo.sniffer.VideoSniffer;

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
public final class BrowserWorkspaceView extends LinearLayout {
    public interface Callbacks {
        void onBrowserBarStateChanged(boolean canGoBack, boolean canGoForward, boolean onHome,
                                      boolean loading, boolean bookmarked, String displayLabel,
                                      String rawUrl, int tabCount);
        void onVideosKept(int newlyAdded, boolean openPlayerNow);
        void onToggleBottomBarRequested();
        void onOpenPlayerRequested();
        void onOpenArchiveRequested();
        void onOpenDiscoveryRequested();
        void onOpenSettingsRequested(boolean openHistoryDirectly);
        void onShowWebCustomView(View view, WebChromeClient.CustomViewCallback callback);
        void onHideWebCustomView();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int HOME_BG = 0xfffafbfc;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int TOP_BAR_BORDER = 0xffeceff4;
    private static final int TOP_OMNI_BG = 0xfff1f4f8;
    private static final int TOP_HINT = 0xff8d96a6;
    private static final int NEGATIVE_BG = 0xfffff0f0;
    private static final int NEGATIVE_TEXT = 0xffd63b3b;
    private static final int[] SHORTCUT_TINTS = {
            0xffeaf1ff, 0xfffff2e8, 0xffeaf8f0, 0xfff3eeff
    };
    private static final int[] SHORTCUT_TEXT_COLORS = {
            0xff2f6bff, 0xffe67322, 0xff1e9e5a, 0xff7c4dff
    };
    private static final int[] TAB_THUMB_COLORS = {
            0xff1f4068, 0xff40739e, 0xff3a1c71, 0xff134e5e
    };
    private static final int INCOGNITO_BAR_BG = 0xff1f1b2e;
    private static final int INCOGNITO_BAR_BORDER = 0xff342d4a;
    private static final int INCOGNITO_OMNI_BG = 0xff2c2640;
    private static final int INCOGNITO_FG = 0xfff3f0ff;
    private static final int INCOGNITO_HINT = 0xffaba3c4;
    private static final int INCOGNITO_ACCENT = 0xffa78bfa;
    private static final int INCOGNITO_BADGE_BG = 0xff5b3fa6;
    private static final int INCOGNITO_HOME_BG = 0xff181524;
    private static final int INCOGNITO_CARD_BG = 0xff231e33;
    private static final int INCOGNITO_CARD_ACTIVE_BG = 0xff2d2546;
    private static final int INCOGNITO_CARD_BORDER = 0xff423861;
    private static final int THUMB_TARGET_WIDTH_PX = 240;
    private static final long UNDO_BANNER_TIMEOUT_MS = 6000L;
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final String[] AD_HOST_KEYWORDS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "google-analytics.com", "googletagmanager.com", "adservice.google",
            "hm.baidu.com", "pos.baidu.com", "cpro.baidu.com", "cnzz.com",
            "umeng.com", "adserver.", "pagead2."
    };

    private static final class BrowserTab {
        WebView webView;
        final boolean incognito;
        final List<VideoSource> detectedVideos = new ArrayList<>();
        String url = "";
        String title = "";
        String userAgent = "";
        String pendingRestoreUrl = "";
        boolean desktopMode = false;
        boolean showingHome = true;
        boolean hasLoadedPage = false;
        boolean waitingForNewPageCommit = false;
        boolean loading = false;
        boolean bubbleVisible = false;
        int progress = 100;
        Bitmap thumbnail;

        BrowserTab(WebView webView, boolean incognito, boolean desktopMode) {
            this.webView = webView;
            this.incognito = incognito;
            this.desktopMode = desktopMode;
        }
    }

    private static final class ClosedTabSnapshot {
        final String url;
        final String title;
        final boolean desktopMode;

        ClosedTabSnapshot(String url, String title, boolean desktopMode) {
            this.url = url;
            this.title = title;
            this.desktopMode = desktopMode;
        }
    }

    private final Context context;
    private final Callbacks callbacks;
    private final BrowserPrefsStore prefs;
    private final PlaylistStore playlistStore;
    private final DiscoveryConfigStore discoveryConfigStore;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<BrowserTab> tabs = new ArrayList<>();

    private LinearLayout topAddressBar;
    private View topAddressBarBorder;
    private LinearLayout topOmniboxCapsule;
    private TextView topIncognitoBadge;
    private ImageView topOmniboxSearchIcon;
    private TextView topInsecureTag;
    private TextView topTabsBox;
    private EditText topOmniboxInput;
    private ImageButton topOmniboxReloadBtn;
    private FrameLayout pageActionsBtnHost;
    private ImageButton pageActionsBtn;
    private View pageActionsDot;
    private ProgressBar progressBar;

    private FrameLayout contentStage;
    private FrameLayout webContainer;
    private ScrollView homeView;
    private LinearLayout incognitoHomeBanner;
    private TextView homeTitleView;
    private TextView homeSubtitleView;
    private LinearLayout homeBookmarksContainer;

    private CaptureBubbleView captureBubble;
    private FrameLayout captureCardHost;
    private ScrollView captureCardScrollView;
    private Button captureKeepBtn;
    private Button captureKeepPlayBtn;
    private FrameLayout tabSheetHost;
    private FrameLayout menuSheetHost;
    private LinearLayout floatingUndoBanner;

    private int activeTabIndex = -1;
    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private boolean bubblePositioned;
    private boolean captureCardVisible;
    private final Set<String> cardSelectedIds = new LinkedHashSet<>();
    private final List<ClosedTabSnapshot> lastClosedBatch = new ArrayList<>();
    private final Runnable hideFloatingUndoRunnable = this::hideFloatingUndoBanner;
    private final BackgroundDiscoveryService.StatusListener discoveryStatusListener =
            snapshot -> mainHandler.post(this::updatePageActionsIndicator);

    public BrowserWorkspaceView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.prefs = new BrowserPrefsStore(context);
        this.playlistStore = PlaylistStore.get(context);
        this.discoveryConfigStore = DiscoveryConfigStore.get(context);
        setOrientation(VERTICAL);
        setBackgroundColor(HOME_BG);

        buildTopAddressBar();
        buildTopProgressLine();
        buildContentStage();
        restoreSavedTabSessionOrCreateDefault();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        BackgroundDiscoveryService.addStatusListener(discoveryStatusListener);
        updatePageActionsIndicator();
    }

    @Override
    protected void onDetachedFromWindow() {
        BackgroundDiscoveryService.removeStatusListener(discoveryStatusListener);
        super.onDetachedFromWindow();
    }

    // ---- Public API for MainActivity ----

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        if (topAddressBar != null) {
            topAddressBar.setPadding(safeLeft, safeTop, safeRight, 0);
        }
        if (contentStage != null) {
            contentStage.setPadding(safeLeft, 0, safeRight, 0);
        }
    }

    public boolean clearAddressBarFocusIfNeeded() {
        if (topOmniboxInput != null && topOmniboxInput.hasFocus()) {
            clearAddressBarFocus();
            syncTopAddressBar(activeTab());
            return true;
        }
        return false;
    }

    private void clearAddressBarFocus() {
        if (topOmniboxInput != null && topOmniboxInput.hasFocus()) {
            topOmniboxInput.clearFocus();
            hideKeyboard(topOmniboxInput);
        }
    }

    public void submitInput(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return;
        }
        dismissOverlays();
        BrowserTab tab = activeTab();
        if (tab == null) {
            createNewTab(rawInput, true);
        } else {
            loadInputInTab(tab, rawInput);
        }
    }

    public void reloadOrStop() {
        BrowserTab tab = activeTab();
        if (tab == null || tab.showingHome || tab.webView == null) {
            return;
        }
        if (tab.loading) {
            tab.webView.stopLoading();
            tab.loading = false;
            tab.progress = 100;
            tab.waitingForNewPageCommit = false;
            syncActiveTabUi();
        } else {
            tab.webView.reload();
        }
    }

    public void toggleCurrentPageBookmark() {
        BrowserTab tab = activeTab();
        if (tab == null || tab.showingHome || tab.url == null || tab.url.isBlank()) {
            return;
        }
        if (prefs.isBookmarked(tab.url)) {
            prefs.removeBookmark(tab.url);
            Toast.makeText(context, R.string.browser_bookmark_removed, Toast.LENGTH_SHORT).show();
        } else {
            prefs.addBookmark(tab.title, tab.url);
            Toast.makeText(context, R.string.browser_bookmark_added, Toast.LENGTH_SHORT).show();
        }
        refreshHomeBookmarks();
        syncActiveTabUi();
    }

    public void toggleTabSheet() {
        if (tabSheetHost != null && tabSheetHost.getVisibility() == VISIBLE) {
            hideTabSheet();
        } else {
            hideMenuSheet();
            showTabSheet();
        }
    }

    public void toggleQuickMenu() {
        if (menuSheetHost != null && menuSheetHost.getVisibility() == VISIBLE) {
            hideMenuSheet();
        } else {
            hideTabSheet();
            showMenuSheet();
        }
    }

    public void dismissOverlays() {
        hideMenuSheet();
        hideTabSheet();
        hideCaptureCard();
    }

    public void refreshHomeShortcuts() {
        refreshHomeBookmarks();
    }

    public String getActiveTabRawUrl() {
        BrowserTab tab = activeTab();
        return (tab == null || tab.showingHome) ? "" : tab.url;
    }

    public String getActiveTabDisplayLabel() {
        BrowserTab tab = activeTab();
        if (tab == null || tab.showingHome) {
            return "";
        }
        if (tab.title != null && !tab.title.isBlank() && !tab.title.equalsIgnoreCase("about:blank")) {
            return tab.title;
        }
        return formatDisplayHost(tab.url);
    }

    public boolean isActiveTabOnHome() {
        BrowserTab tab = activeTab();
        return tab == null || tab.showingHome;
    }

    public int getTabCount() {
        return Math.max(1, tabs.size());
    }

    public void goBack() {
        BrowserTab tab = activeTab();
        if (tab == null) {
            return;
        }
        if (tab.showingHome) {
            return;
        }
        if (tab.webView != null && tab.webView.canGoBack()) {
            tab.webView.goBack();
        } else {
            navigateTabToHome(tab);
        }
    }

    public void goForward() {
        BrowserTab tab = activeTab();
        if (tab == null) {
            return;
        }
        if (tab.showingHome && !tab.url.isBlank()) {
            ensureWebView(tab);
            tab.showingHome = false;
            tab.waitingForNewPageCommit = false;
            if (!tab.pendingRestoreUrl.isBlank()) {
                String restore = tab.pendingRestoreUrl;
                tab.pendingRestoreUrl = "";
                loadRestoredUrlInTab(tab, restore);
                return;
            }
            tab.webView.onResume();
            syncActiveTabUi();
        } else if (tab.webView != null && tab.webView.canGoForward()) {
            tab.webView.goForward();
        }
    }

    public void goHome() {
        BrowserTab current = activeTab();
        if (current != null && current.showingHome) {
            hideCaptureCard();
            refreshHomeBookmarks();
            syncActiveTabUi();
            return;
        }
        boolean incognito = current != null && current.incognito;
        int existingBlankHome = findBlankHomeTabIndex(incognito);
        if (existingBlankHome >= 0) {
            selectTab(existingBlankHome);
            refreshHomeBookmarks();
            return;
        }
        createNewTab(null, true, incognito);
    }

    public void onExternalPrefsChanged(boolean reloadUa) {
        refreshHomeBookmarks();
        if (reloadUa) {
            boolean desktopUa = prefs.isDesktopUa();
            for (BrowserTab t : tabs) {
                t.desktopMode = desktopUa;
                if (t.webView != null) {
                    applyUserAgent(t);
                }
            }
            BrowserTab current = activeTab();
            if (current != null && !current.showingHome && current.webView != null) {
                current.webView.reload();
            }
            persistTabSession();
        }
    }

    private int findBlankHomeTabIndex(boolean incognito) {
        for (int i = 0; i < tabs.size(); i++) {
            BrowserTab t = tabs.get(i);
            if (t.incognito == incognito && t.showingHome && t.url.isBlank()) {
                return i;
            }
        }
        return -1;
    }

    public void openUrl(String url) {
        BrowserTab tab = activeTab();
        if (tab == null) {
            createNewTab(url, true, false);
        } else {
            loadInputInTab(tab, url);
        }
    }

    public boolean handleBackPressed() {
        if (menuSheetHost != null && menuSheetHost.getVisibility() == VISIBLE) {
            hideMenuSheet();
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
        BrowserTab tab = activeTab();
        if (tab != null && !tab.showingHome) {
            if (tab.webView != null && tab.webView.canGoBack()) {
                tab.webView.goBack();
            } else {
                navigateTabToHome(tab);
            }
            return true;
        }
        return false;
    }

    public void onHostResume() {
        refreshHomeBookmarks();
        BrowserTab tab = activeTab();
        if (tab != null && !tab.showingHome && tab.webView != null) {
            tab.webView.onResume();
        }
    }

    public void onHostPause() {
        BrowserTab tab = activeTab();
        if (tab != null && tab.webView != null) {
            tab.webView.onPause();
        }
        persistTabSession();
        VideoSniffer.flushCookiesSafely();
    }

    public void saveSessionNow() {
        persistTabSession();
    }

    public void clearWebCache() {
        boolean clearedDisk = false;
        for (BrowserTab tab : tabs) {
            if (tab.webView != null) {
                try {
                    tab.webView.clearCache(!clearedDisk);
                    clearedDisk = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (!clearedDisk) {
            WebView temp = null;
            try {
                temp = new WebView(context);
                temp.clearCache(true);
            } catch (Exception ignored) {
            } finally {
                if (temp != null) {
                    try {
                        temp.destroy();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    public void destroyAll() {
        persistTabSession();
        VideoSniffer.flushCookiesSafely();
        mainHandler.removeCallbacks(hideFloatingUndoRunnable);
        hideMenuSheet();
        for (BrowserTab tab : tabs) {
            recycleTabThumbnail(tab);
            if (tab.webView != null) {
                try {
                    tab.webView.stopLoading();
                    tab.webView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
                    tab.webView.destroy();
                } catch (Exception ignored) {
                }
            }
        }
        tabs.clear();
        activeTabIndex = -1;
    }

    // ---- Top Address Bar + Page Action Menu Trigger (≡) ----

    private void buildTopAddressBar() {
        topAddressBar = column(context);
        topAddressBar.setBackgroundColor(TOP_BAR_BG);
        topAddressBar.setElevation(dp(context, 1));

        LinearLayout inner = row(context);
        inner.setGravity(Gravity.CENTER_VERTICAL);
        inner.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));

        topOmniboxCapsule = row(context);
        topOmniboxCapsule.setGravity(Gravity.CENTER_VERTICAL);
        topOmniboxCapsule.setBackground(shape(context, TOP_OMNI_BG, 20, 0));
        topOmniboxCapsule.setPadding(dp(context, 12), 0, dp(context, 6), 0);

        topIncognitoBadge = text(context, 10, ON_ACCENT);
        topIncognitoBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        topIncognitoBadge.setText(R.string.browser_incognito_badge);
        topIncognitoBadge.setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2));
        topIncognitoBadge.setBackground(shape(context, INCOGNITO_BADGE_BG, 8, 0));
        topIncognitoBadge.setVisibility(GONE);
        LinearLayout.LayoutParams incogBadgeLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        incogBadgeLp.setMarginEnd(dp(context, 6));
        topOmniboxCapsule.addView(topIncognitoBadge, incogBadgeLp);

        topOmniboxSearchIcon = new ImageView(context);
        topOmniboxSearchIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        topOmniboxSearchIcon.setImageDrawable(new ControlIcon(context, Symbol.SEARCH, TOP_HINT, 16));
        topOmniboxSearchIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams sIcoLp = new LinearLayout.LayoutParams(dp(context, 16), dp(context, 16));
        sIcoLp.setMarginEnd(dp(context, 7));
        topOmniboxCapsule.addView(topOmniboxSearchIcon, sIcoLp);

        topInsecureTag = text(context, 10, NEGATIVE_TEXT);
        topInsecureTag.setText(R.string.browser_insecure);
        topInsecureTag.setVisibility(GONE);
        LinearLayout.LayoutParams insecureLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        insecureLp.setMarginEnd(dp(context, 6));
        topOmniboxCapsule.addView(topInsecureTag, insecureLp);

        topOmniboxInput = new EditText(context);
        topOmniboxInput.setHint(R.string.browser_omnibox_hint);
        topOmniboxInput.setHintTextColor(TOP_HINT);
        topOmniboxInput.setTextColor(FOREGROUND);
        topOmniboxInput.setTextSize(13.5f);
        topOmniboxInput.setSingleLine(true);
        topOmniboxInput.setBackground(null);
        topOmniboxInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        topOmniboxInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        topOmniboxInput.setSelectAllOnFocus(true);
        topOmniboxInput.setOnFocusChangeListener((v, hasFocus) -> {
            BrowserTab tab = activeTab();
            if (hasFocus) {
                hideMenuSheet();
                hideTabSheet();
                if (tab != null && !tab.showingHome && !tab.url.isBlank()) {
                    topOmniboxInput.setText(tab.url);
                    topOmniboxInput.selectAll();
                } else {
                    topOmniboxInput.setText("");
                }
                if (topOmniboxReloadBtn != null) {
                    topOmniboxReloadBtn.setVisibility(GONE);
                }
            } else {
                syncTopAddressBar(tab);
            }
        });
        topOmniboxInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                String query = topOmniboxInput.getText().toString().trim();
                clearAddressBarFocus();
                if (!query.isEmpty()) {
                    submitInput(query);
                } else {
                    syncTopAddressBar(activeTab());
                }
                return true;
            }
            return false;
        });
        topOmniboxCapsule.addView(topOmniboxInput, new LinearLayout.LayoutParams(0, MATCH, 1f));

        topOmniboxReloadBtn = iconButton(context, Symbol.RETRY, TOP_HINT);
        topOmniboxReloadBtn.setContentDescription(context.getString(R.string.browser_reload));
        topOmniboxReloadBtn.setVisibility(GONE);
        topOmniboxReloadBtn.setOnClickListener(v -> reloadOrStop());
        topOmniboxCapsule.addView(topOmniboxReloadBtn, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));

        inner.addView(topOmniboxCapsule, new LinearLayout.LayoutParams(0, dp(context, 40), 1f));

        // Tab count button — always visible beside the address capsule
        FrameLayout tabsBtn = new FrameLayout(context);
        tabsBtn.setClickable(true);
        tabsBtn.setFocusable(true);
        tabsBtn.setContentDescription(context.getString(R.string.browser_tabs));
        tabsBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x18000000), null,
                shape(context, 0xffffffff, 12, 0)));
        tabsBtn.setOnClickListener(v -> {
            clearAddressBarFocus();
            toggleTabSheet();
        });
        topTabsBox = text(context, 11, FOREGROUND);
        topTabsBox.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        topTabsBox.setGravity(Gravity.CENTER);
        topTabsBox.setBackground(borderStroke(context, 6, FOREGROUND, 2));
        topTabsBox.setText("1");
        tabsBtn.addView(topTabsBox, new FrameLayout.LayoutParams(dp(context, 22), dp(context, 22), Gravity.CENTER));
        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(dp(context, 40), dp(context, 40));
        tabsLp.setMarginStart(dp(context, 6));
        inner.addView(tabsBtn, tabsLp);

        // Three-bar (≡) menu button — always visible
        pageActionsBtnHost = new FrameLayout(context);
        pageActionsBtn = iconButton(context, Symbol.SHOW_BAR, FOREGROUND);
        pageActionsBtn.setContentDescription(context.getString(R.string.browser_page_actions_desc));
        pageActionsBtn.setOnClickListener(v -> {
            clearAddressBarFocus();
            toggleQuickMenu();
        });
        pageActionsBtnHost.addView(pageActionsBtn, new FrameLayout.LayoutParams(MATCH, MATCH));

        pageActionsDot = new View(context);
        pageActionsDot.setBackground(shape(context, ACCENT, 4, TOP_BAR_BG));
        pageActionsDot.setVisibility(GONE);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(context, 8), dp(context, 8), Gravity.TOP | Gravity.END);
        dotLp.topMargin = dp(context, 7);
        dotLp.setMarginEnd(dp(context, 6));
        pageActionsBtnHost.addView(pageActionsDot, dotLp);

        LinearLayout.LayoutParams menuLp = new LinearLayout.LayoutParams(dp(context, 40), dp(context, 40));
        menuLp.setMarginStart(dp(context, 6));
        inner.addView(pageActionsBtnHost, menuLp);

        topAddressBar.addView(inner, new LinearLayout.LayoutParams(MATCH, WRAP));

        topAddressBarBorder = divider(context);
        topAddressBarBorder.setBackgroundColor(TOP_BAR_BORDER);
        topAddressBar.addView(topAddressBarBorder, new LinearLayout.LayoutParams(MATCH, dp(context, 1)));

        addView(topAddressBar, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void syncTopAddressBar(BrowserTab tab) {
        if (topOmniboxInput == null) {
            return;
        }
        boolean incognito = tab != null && tab.incognito;
        boolean focused = topOmniboxInput.hasFocus();
        boolean onPage = tab != null && !tab.showingHome && !tab.url.isBlank();

        int barBg = incognito ? INCOGNITO_BAR_BG : TOP_BAR_BG;
        int borderCol = incognito ? INCOGNITO_BAR_BORDER : TOP_BAR_BORDER;
        int omniBg = incognito ? INCOGNITO_OMNI_BG : TOP_OMNI_BG;
        int fgCol = incognito ? INCOGNITO_FG : FOREGROUND;
        int hintCol = incognito ? INCOGNITO_HINT : TOP_HINT;
        int tabsCol = incognito ? INCOGNITO_ACCENT : FOREGROUND;

        if (topAddressBar != null) {
            topAddressBar.setBackgroundColor(barBg);
        }
        if (topAddressBarBorder != null) {
            topAddressBarBorder.setBackgroundColor(borderCol);
        }
        if (topOmniboxCapsule != null) {
            topOmniboxCapsule.setBackground(shape(context, omniBg, 20, incognito ? INCOGNITO_CARD_BORDER : 0));
        }
        if (topIncognitoBadge != null) {
            topIncognitoBadge.setVisibility(incognito ? VISIBLE : GONE);
        }
        topOmniboxInput.setTextColor(fgCol);
        topOmniboxInput.setHintTextColor(hintCol);
        topOmniboxInput.setHint(incognito ? R.string.browser_incognito_omnibox_hint : R.string.browser_omnibox_hint);

        if (!focused) {
            topOmniboxInput.setText(onPage ? buildOmniboxLabel(tab.url, hintCol) : "");
        }
        boolean secure = onPage && tab.url.startsWith("https://");
        if (topOmniboxSearchIcon != null) {
            topOmniboxSearchIcon.setImageDrawable(new ControlIcon(
                    context, onPage ? Symbol.LOCK : Symbol.SEARCH, incognito ? INCOGNITO_ACCENT : TOP_HINT, 16));
        }
        if (topInsecureTag != null) {
            topInsecureTag.setVisibility(onPage && !secure ? VISIBLE : GONE);
        }
        if (topOmniboxReloadBtn != null) {
            boolean showReload = onPage && !focused;
            topOmniboxReloadBtn.setVisibility(showReload ? VISIBLE : GONE);
            if (showReload) {
                boolean isLoading = tab.loading && tab.progress < 100;
                topOmniboxReloadBtn.setImageDrawable(new ControlIcon(
                        context, isLoading ? Symbol.CLOSE : Symbol.RETRY, hintCol, 16));
            }
        }
        if (topTabsBox != null) {
            topTabsBox.setText(String.valueOf(Math.max(1, tabs.size())));
            topTabsBox.setTextColor(tabsCol);
            topTabsBox.setBackground(borderStroke(context, 6, tabsCol, 2));
        }
        if (progressBar != null) {
            progressBar.setProgressTintList(ColorStateList.valueOf(incognito ? INCOGNITO_ACCENT : ACCENT));
        }
        updatePageActionsIndicator();
    }

    /** Address-bar label: bold host followed by the grey path (+ query), truncated for long URLs. */
    private CharSequence buildOmniboxLabel(String url, int pathColor) {
        String host = formatDisplayHost(url);
        String rest = "";
        try {
            Uri uri = Uri.parse(url);
            String path = uri.getPath() == null ? "" : uri.getPath();
            String query = uri.getQuery();
            if (query != null && !query.isEmpty()) {
                path = path + "?" + query;
            }
            rest = path;
        } catch (Exception ignored) {
        }
        if ("/".equals(rest)) {
            rest = "";
        }
        if (rest.length() > 40) {
            rest = rest.substring(0, 40) + "…";
        }
        SpannableString label = new SpannableString(host + rest);
        label.setSpan(new StyleSpan(Typeface.BOLD), 0, host.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!rest.isEmpty()) {
            label.setSpan(new ForegroundColorSpan(pathColor), host.length(), label.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return label;
    }

    private void updatePageActionsIndicator() {
        if (pageActionsDot == null || pageActionsBtn == null) {
            return;
        }
        BrowserTab tab = activeTab();
        boolean incognito = tab != null && tab.incognito;
        boolean onPage = tab != null && !tab.showingHome;
        boolean crawlRunning = BackgroundDiscoveryService.isRunning();
        boolean bubbleActive = onPage && tab.bubbleVisible;
        boolean hasPassiveHits = onPage && !tab.detectedVideos.isEmpty();
        boolean highlight = crawlRunning || bubbleActive;
        int defaultColor = incognito ? INCOGNITO_FG : FOREGROUND;
        int activeColor = incognito ? INCOGNITO_ACCENT : ACCENT;
        pageActionsBtn.setImageDrawable(new ControlIcon(
                context, Symbol.SHOW_BAR, highlight ? activeColor : defaultColor, 20));
        pageActionsDot.setVisibility((crawlRunning || bubbleActive || hasPassiveHits) ? VISIBLE : GONE);
    }

    // ---- Slim Top Loading Progress Hairline ----

    private void buildTopProgressLine() {
        progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x00000000));
        progressBar.setVisibility(GONE);
        addView(progressBar, new LinearLayout.LayoutParams(MATCH, dp(context, 3)));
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

        // Tab switcher sheet host (bottom-anchored for one-hand reach)
        tabSheetHost = new FrameLayout(context);
        tabSheetHost.setBackgroundColor(0x4d000000);
        tabSheetHost.setVisibility(GONE);
        tabSheetHost.setOnClickListener(v -> hideTabSheet());
        contentStage.addView(tabSheetHost, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Quick menu sheet host (bottom-anchored for one-hand reach)
        menuSheetHost = new FrameLayout(context);
        menuSheetHost.setBackgroundColor(0x4d000000);
        menuSheetHost.setVisibility(GONE);
        menuSheetHost.setOnClickListener(v -> hideMenuSheet());
        contentStage.addView(menuSheetHost, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Floating undo-close snackbar (shown briefly when tabs are closed outside the tab sheet)
        floatingUndoBanner = row(context);
        floatingUndoBanner.setGravity(Gravity.CENTER_VERTICAL);
        floatingUndoBanner.setBackground(shape(context, 0xee1f2533, 14, 0));
        floatingUndoBanner.setElevation(dp(context, 10));
        floatingUndoBanner.setPadding(dp(context, 14), dp(context, 10), dp(context, 10), dp(context, 10));
        floatingUndoBanner.setVisibility(GONE);
        FrameLayout.LayoutParams undoLp = new FrameLayout.LayoutParams(
                MATCH, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        undoLp.setMarginStart(dp(context, 14));
        undoLp.setMarginEnd(dp(context, 14));
        undoLp.bottomMargin = dp(context, 14);
        contentStage.addView(floatingUndoBanner, undoLp);

        addView(contentStage, new LinearLayout.LayoutParams(MATCH, 0, 1f));
    }

    private ScrollView buildHomeView() {
        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(HOME_BG);
        scroll.setFillViewport(true);

        LinearLayout inner = column(context);
        inner.setGravity(Gravity.CENTER_HORIZONTAL);
        inner.setPadding(dp(context, 22), dp(context, 36), dp(context, 22), dp(context, 32));

        // Incognito notice banner (visible only on incognito tabs)
        incognitoHomeBanner = row(context);
        incognitoHomeBanner.setGravity(Gravity.CENTER_VERTICAL);
        incognitoHomeBanner.setBackground(shape(context, INCOGNITO_CARD_ACTIVE_BG, 14, INCOGNITO_CARD_BORDER));
        incognitoHomeBanner.setPadding(dp(context, 12), dp(context, 9), dp(context, 12), dp(context, 9));
        incognitoHomeBanner.setVisibility(GONE);
        TextView incogTag = text(context, 10, ON_ACCENT);
        incogTag.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        incogTag.setText(R.string.browser_incognito_badge);
        incogTag.setPadding(dp(context, 7), dp(context, 2), dp(context, 7), dp(context, 2));
        incogTag.setBackground(shape(context, INCOGNITO_BADGE_BG, 8, 0));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        tagLp.setMarginEnd(dp(context, 8));
        incognitoHomeBanner.addView(incogTag, tagLp);
        TextView incogHint = text(context, 11, INCOGNITO_FG);
        incogHint.setText(R.string.browser_incognito_banner_hint);
        incognitoHomeBanner.addView(incogHint, new LinearLayout.LayoutParams(0, WRAP, 1f));
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        bannerLp.bottomMargin = dp(context, 20);
        inner.addView(incognitoHomeBanner, bannerLp);

        // Clean minimalist Duoniao brand mark
        LinearLayout brandRow = row(context);
        brandRow.setGravity(Gravity.CENTER);
        ImageView brandLogo = new ImageView(context);
        brandLogo.setImageResource(R.drawable.ic_duoniao_logo);
        brandLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        brandLogo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(context, 44), dp(context, 44));
        logoLp.setMarginEnd(dp(context, 10));
        brandRow.addView(brandLogo, logoLp);

        homeTitleView = text(context, 28, FOREGROUND);
        homeTitleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        homeTitleView.setText(R.string.browser_home_title);
        brandRow.addView(homeTitleView, new LinearLayout.LayoutParams(WRAP, WRAP));
        inner.addView(brandRow, new LinearLayout.LayoutParams(WRAP, WRAP));

        homeSubtitleView = text(context, 12, SECONDARY);
        homeSubtitleView.setText(R.string.browser_home_subtitle);
        homeSubtitleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        subLp.topMargin = dp(context, 8);
        inner.addView(homeSubtitleView, subLp);

        // Unified 4-column squircle icon grid (App quick entries + User bookmarks)
        homeBookmarksContainer = column(context);
        LinearLayout.LayoutParams bmGridLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        bmGridLp.topMargin = dp(context, 40);
        inner.addView(homeBookmarksContainer, bmGridLp);

        scroll.addView(inner, new FrameLayout.LayoutParams(MATCH, WRAP));
        refreshHomeBookmarks();
        return scroll;
    }

    private void updateHomeIncognitoStyle(boolean incognito) {
        if (homeView == null) {
            return;
        }
        homeView.setBackgroundColor(incognito ? INCOGNITO_HOME_BG : HOME_BG);
        if (incognitoHomeBanner != null) {
            incognitoHomeBanner.setVisibility(incognito ? VISIBLE : GONE);
        }
        if (homeTitleView != null) {
            homeTitleView.setText(incognito ? R.string.browser_incognito_home_title : R.string.browser_home_title);
            homeTitleView.setTextColor(incognito ? INCOGNITO_FG : FOREGROUND);
        }
        if (homeSubtitleView != null) {
            homeSubtitleView.setText(incognito ? R.string.browser_incognito_home_subtitle : R.string.browser_home_subtitle);
            homeSubtitleView.setTextColor(incognito ? INCOGNITO_HINT : SECONDARY);
        }
    }

    private void refreshHomeBookmarks() {
        if (homeBookmarksContainer == null) {
            return;
        }
        homeBookmarksContainer.removeAllViews();

        List<View> tiles = new ArrayList<>();
        int playlistCount = playlistStore == null ? 0 : playlistStore.size();
        tiles.add(buildActionTile(Symbol.VIDEO_SCREEN, 0xffeaf1ff, ACCENT,
                "多路播放", playlistCount > 0 ? String.valueOf(playlistCount) : null,
                callbacks::onOpenPlayerRequested));
        tiles.add(buildActionTile(Symbol.FOLDER, 0xfffff3e6, 0xffe67322,
                context.getString(R.string.archive_title), null,
                callbacks::onOpenArchiveRequested));

        List<BrowserPrefsStore.Bookmark> bookmarks = prefs.getBookmarks();
        for (int i = 0; i < bookmarks.size(); i++) {
            tiles.add(buildBookmarkTile(bookmarks.get(i), i));
        }

        int cols = 4;
        for (int i = 0; i < tiles.size(); i += cols) {
            LinearLayout rowLayout = row(context);
            rowLayout.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < tiles.size()) {
                    rowLayout.addView(tiles.get(idx), new LinearLayout.LayoutParams(0, WRAP, 1f));
                } else {
                    rowLayout.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1f));
                }
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                rowLp.topMargin = dp(context, 20);
            }
            homeBookmarksContainer.addView(rowLayout, rowLp);
        }
    }

    private View buildActionTile(Symbol symbol, int tintBg, int tintFg, String labelText,
                                 String badgeText, Runnable onClick) {
        LinearLayout tile = column(context);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4));

        FrameLayout iconHost = new FrameLayout(context);
        iconHost.setClipChildren(false);
        FrameLayout iconBox = new FrameLayout(context);
        iconBox.setBackground(shape(context, tintBg, 16, 0));
        ImageView iv = new ImageView(context);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setImageDrawable(new ControlIcon(context, symbol, tintFg, 22));
        iconBox.addView(iv, new FrameLayout.LayoutParams(dp(context, 22), dp(context, 22), Gravity.CENTER));
        iconHost.addView(iconBox, new FrameLayout.LayoutParams(dp(context, 48), dp(context, 48), Gravity.CENTER));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView badge = text(context, 10, ON_ACCENT);
            badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setText(badgeText);
            badge.setPadding(dp(context, 5), 0, dp(context, 5), 0);
            badge.setBackground(shape(context, ACCENT, 9, HOME_BG));
            FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(WRAP, dp(context, 18), Gravity.TOP | Gravity.END);
            iconHost.addView(badge, bLp);
        }
        tile.addView(iconHost, new LinearLayout.LayoutParams(dp(context, 54), dp(context, 52)));

        TextView label = text(context, 11, isActiveTabIncognito() ? INCOGNITO_FG : FOREGROUND);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setText(labelText);
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lblLp.topMargin = dp(context, 5);
        tile.addView(label, lblLp);

        tile.setOnClickListener(v -> onClick.run());
        return tile;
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

        TextView label = text(context, 11, isActiveTabIncognito() ? INCOGNITO_FG : FOREGROUND);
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

    // ---- Tab Management & Session Persistence ----

    private BrowserTab activeTab() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return null;
        }
        return tabs.get(activeTabIndex);
    }

    private boolean isActiveTabIncognito() {
        BrowserTab t = activeTab();
        return t != null && t.incognito;
    }

    private void restoreSavedTabSessionOrCreateDefault() {
        TabSessionCodec.TabSession session = prefs.loadTabSession();
        if (session.tabs.isEmpty()) {
            createNewTab(null, true, false);
            return;
        }
        for (TabSessionCodec.TabRecord rec : session.tabs) {
            BrowserTab lazyTab = new BrowserTab(null, false, rec.desktopMode);
            lazyTab.url = rec.url;
            lazyTab.title = rec.title;
            lazyTab.showingHome = false;
            lazyTab.hasLoadedPage = false;
            lazyTab.pendingRestoreUrl = rec.url;
            tabs.add(lazyTab);
        }
        // Cold-start speedup: only instantiate WebView & load URL for the single active tab.
        selectTab(session.activeIndex);
    }

    private void persistTabSession() {
        List<TabSessionCodec.TabRecord> records = new ArrayList<>(tabs.size());
        for (BrowserTab tab : tabs) {
            String effectiveUrl = tab.showingHome ? "" : tab.url;
            records.add(new TabSessionCodec.TabRecord(
                    effectiveUrl, tab.title, tab.desktopMode, tab.incognito));
        }
        prefs.saveTabSession(records, activeTabIndex);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureWebView(BrowserTab tab) {
        if (tab == null || tab.webView != null) {
            return;
        }
        tab.webView = new WebView(context);
        configureWebView(tab);
    }

    private BrowserTab createNewTab(String initialUrl, boolean switchTo) {
        return createNewTab(initialUrl, switchTo, false);
    }

    private BrowserTab createNewIncognitoTab(String initialUrl, boolean switchTo) {
        return createNewTab(initialUrl, switchTo, true);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private BrowserTab createNewTab(String initialUrl, boolean switchTo, boolean incognito) {
        BrowserTab tab = new BrowserTab(null, incognito, prefs.isDesktopUa());
        if (switchTo || activeTabIndex < 0 || (initialUrl != null && !initialUrl.isBlank())) {
            ensureWebView(tab);
        }
        tabs.add(tab);
        if (switchTo || activeTabIndex < 0) {
            selectTab(tabs.size() - 1);
        } else {
            syncActiveTabUi();
            persistTabSession();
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
            captureTabThumbnail(prev);
            if (prev.webView != null) {
                prev.webView.onPause();
            }
        }
        activeTabIndex = index;
        BrowserTab current = tabs.get(index);
        ensureWebView(current);
        webContainer.removeAllViews();
        if (current.webView.getParent() instanceof ViewGroup parent) {
            parent.removeView(current.webView);
        }
        webContainer.addView(current.webView, new FrameLayout.LayoutParams(MATCH, MATCH));
        if (!current.pendingRestoreUrl.isBlank()) {
            String urlToLoad = current.pendingRestoreUrl;
            current.pendingRestoreUrl = "";
            loadRestoredUrlInTab(current, urlToLoad);
        } else if (!current.showingHome) {
            current.webView.onResume();
        } else {
            refreshHomeBookmarks();
        }
        hideCaptureCard();
        syncActiveTabUi();
        persistTabSession();
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        BrowserTab removed = tabs.remove(index);
        boolean wasIncognito = removed.incognito;
        if (!wasIncognito && !removed.showingHome && !removed.url.isBlank()) {
            lastClosedBatch.clear();
            lastClosedBatch.add(new ClosedTabSnapshot(removed.url, removed.title, removed.desktopMode));
        }

        boolean lastIncognitoClosed = wasIncognito && !hasAnyIncognitoTab();
        destroyTabResources(removed, lastIncognitoClosed);

        if (lastIncognitoClosed) {
            Toast.makeText(context, R.string.browser_incognito_closed_cleaned, Toast.LENGTH_SHORT).show();
        }

        if (tabs.isEmpty()) {
            activeTabIndex = -1;
            createNewTab(null, true, false);
        } else {
            int nextIndex = Math.min(index, tabs.size() - 1);
            activeTabIndex = -1;
            selectTab(nextIndex);
        }
        persistTabSession();
        if (!wasIncognito && !lastClosedBatch.isEmpty()
                && (tabSheetHost == null || tabSheetHost.getVisibility() != VISIBLE)) {
            showFloatingUndoBanner();
        }
    }

    private void closeAllNormalTabs() {
        List<ClosedTabSnapshot> closed = new ArrayList<>();
        List<BrowserTab> remaining = new ArrayList<>();
        for (BrowserTab tab : tabs) {
            if (tab.incognito) {
                remaining.add(tab);
            } else {
                if (!tab.showingHome && !tab.url.isBlank()) {
                    closed.add(new ClosedTabSnapshot(tab.url, tab.title, tab.desktopMode));
                }
                destroyTabResources(tab, false);
            }
        }
        if (!closed.isEmpty()) {
            lastClosedBatch.clear();
            lastClosedBatch.addAll(closed);
        }
        tabs.clear();
        tabs.addAll(remaining);
        if (tabs.isEmpty()) {
            activeTabIndex = -1;
            createNewTab(null, true, false);
        } else {
            activeTabIndex = -1;
            selectTab(0);
        }
        persistTabSession();
    }

    private void undoLastClosedTabs() {
        if (lastClosedBatch.isEmpty()) {
            return;
        }
        List<ClosedTabSnapshot> toRestore = new ArrayList<>(lastClosedBatch);
        lastClosedBatch.clear();
        hideFloatingUndoBanner();

        // Replace solitary blank normal home tab so undo feels instant and tidy.
        if (tabs.size() == 1) {
            BrowserTab only = tabs.get(0);
            if (!only.incognito && only.showingHome && only.url.isBlank()) {
                destroyTabResources(only, false);
                tabs.clear();
                activeTabIndex = -1;
            }
        }

        int targetSelectIndex = -1;
        for (int i = 0; i < toRestore.size(); i++) {
            ClosedTabSnapshot snap = toRestore.get(i);
            BrowserTab tab = new BrowserTab(null, false, snap.desktopMode);
            tab.url = snap.url;
            tab.title = snap.title;
            tab.showingHome = false;
            tab.hasLoadedPage = false;
            tab.pendingRestoreUrl = snap.url;
            tabs.add(tab);
            targetSelectIndex = tabs.size() - 1;
        }
        if (targetSelectIndex >= 0) {
            selectTab(targetSelectIndex);
        }
        persistTabSession();
    }

    private boolean hasAnyIncognitoTab() {
        for (BrowserTab tab : tabs) {
            if (tab.incognito) {
                return true;
            }
        }
        return false;
    }

    private int countNormalTabs() {
        int count = 0;
        for (BrowserTab tab : tabs) {
            if (!tab.incognito) {
                count++;
            }
        }
        return count;
    }

    private boolean hasClosableNormalTabs() {
        int normalCount = countNormalTabs();
        if (normalCount == 0) {
            return false;
        }
        if (normalCount > 1) {
            return true;
        }
        for (BrowserTab tab : tabs) {
            if (!tab.incognito) {
                return !tab.showingHome || !tab.url.isBlank();
            }
        }
        return false;
    }

    private void destroyTabResources(BrowserTab tab, boolean cleanLastIncognitoState) {
        if (tab == null) {
            return;
        }
        recycleTabThumbnail(tab);
        if (tab.webView != null) {
            try {
                webContainer.removeView(tab.webView);
                tab.webView.stopLoading();
                if (tab.incognito) {
                    tab.webView.clearFormData();
                    tab.webView.clearHistory();
                    tab.webView.clearSslPreferences();
                    if (cleanLastIncognitoState) {
                        tab.webView.clearCache(false);
                    }
                }
                tab.webView.removeJavascriptInterface(VideoSniffer.JS_BRIDGE_NAME);
                tab.webView.destroy();
            } catch (Exception ignored) {
            }
            tab.webView = null;
        }
        if (cleanLastIncognitoState) {
            try {
                WebViewDatabase.getInstance(context).clearFormData();
            } catch (Exception ignored) {
            }
        }
    }

    private void captureTabThumbnail(BrowserTab tab) {
        if (tab == null || tab.showingHome || tab.webView == null || tab.waitingForNewPageCommit) {
            return;
        }
        int srcW = tab.webView.getWidth();
        int srcH = tab.webView.getHeight();
        if (srcW <= 0 || srcH <= 0 || tab.webView.getVisibility() != VISIBLE) {
            return;
        }
        int targetW = Math.min(THUMB_TARGET_WIDTH_PX, srcW);
        float scale = targetW / (float) srcW;
        int targetH = Math.max(120, Math.min(360, Math.round(srcH * scale)));
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565);
            Canvas canvas = new Canvas(bmp);
            canvas.scale(scale, scale);
            canvas.translate(-tab.webView.getScrollX(), -tab.webView.getScrollY());
            tab.webView.draw(canvas);
            recycleTabThumbnail(tab);
            tab.thumbnail = bmp;
        } catch (Throwable ignored) {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    private void recycleTabThumbnail(BrowserTab tab) {
        if (tab != null && tab.thumbnail != null) {
            if (!tab.thumbnail.isRecycled()) {
                tab.thumbnail.recycle();
            }
            tab.thumbnail = null;
        }
    }

    private String formatUndoClosedMessage() {
        if (lastClosedBatch.isEmpty()) {
            return "";
        }
        if (lastClosedBatch.size() == 1) {
            ClosedTabSnapshot one = lastClosedBatch.get(0);
            String label = one.title.isBlank() ? formatDisplayHost(one.url) : one.title;
            return context.getString(R.string.browser_tabs_closed_undo_msg, label);
        }
        return context.getString(R.string.browser_tabs_closed_many_undo_msg, lastClosedBatch.size());
    }

    private void showFloatingUndoBanner() {
        if (floatingUndoBanner == null || lastClosedBatch.isEmpty()) {
            return;
        }
        floatingUndoBanner.removeAllViews();
        TextView msg = text(context, 12, ON_ACCENT);
        msg.setSingleLine();
        msg.setEllipsize(TextUtils.TruncateAt.END);
        msg.setText(formatUndoClosedMessage());
        floatingUndoBanner.addView(msg, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView undoBtn = text(context, 12, 0xff8ab4ff);
        undoBtn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        undoBtn.setText(R.string.browser_tabs_undo_action);
        undoBtn.setPadding(dp(context, 10), dp(context, 4), dp(context, 6), dp(context, 4));
        undoBtn.setOnClickListener(v -> undoLastClosedTabs());
        floatingUndoBanner.addView(undoBtn, new LinearLayout.LayoutParams(WRAP, WRAP));

        floatingUndoBanner.setVisibility(VISIBLE);
        mainHandler.removeCallbacks(hideFloatingUndoRunnable);
        mainHandler.postDelayed(hideFloatingUndoRunnable, UNDO_BANNER_TIMEOUT_MS);
    }

    private void hideFloatingUndoBanner() {
        mainHandler.removeCallbacks(hideFloatingUndoRunnable);
        if (floatingUndoBanner != null) {
            floatingUndoBanner.setVisibility(GONE);
        }
    }

    private void navigateTabToHome(BrowserTab tab) {
        recycleTabThumbnail(tab);
        tab.showingHome = true;
        tab.pendingRestoreUrl = "";
        tab.waitingForNewPageCommit = false;
        tab.loading = false;
        tab.bubbleVisible = false;
        tab.progress = 100;
        tab.detectedVideos.clear();
        if (tab.webView != null) {
            tab.webView.stopLoading();
            tab.webView.onPause();
        }
        hideMenuSheet();
        hideCaptureCard();
        refreshHomeBookmarks();
        syncActiveTabUi();
        persistTabSession();
    }

    private void loadRestoredUrlInTab(BrowserTab tab, String targetUrl) {
        ensureWebView(tab);
        tab.showingHome = false;
        tab.hasLoadedPage = true;
        tab.waitingForNewPageCommit = false;
        tab.url = targetUrl;
        tab.loading = true;
        tab.progress = 15;
        tab.detectedVideos.clear();
        tab.webView.onResume();
        tab.webView.loadUrl(targetUrl);
    }

    private void loadInputInTab(BrowserTab tab, String rawInput) {
        String targetUrl = resolveUserInputToUrl(rawInput);
        if (targetUrl == null) {
            return;
        }
        ensureWebView(tab);
        recycleTabThumbnail(tab);
        boolean wasShowingHome = tab.showingHome;
        boolean hadPreviousPage = tab.hasLoadedPage || !tab.url.isBlank();
        tab.showingHome = false;
        tab.hasLoadedPage = true;
        tab.pendingRestoreUrl = "";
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
        persistTabSession();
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
    @SuppressWarnings("deprecation")
    private void configureWebView(BrowserTab tab) {
        WebView wv = tab.webView;
        wv.setBackgroundColor(BACKGROUND);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(!tab.incognito);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        if (tab.incognito) {
            s.setSaveFormData(false);
            s.setGeolocationEnabled(false);
            s.setCacheMode(WebSettings.LOAD_NO_CACHE);
            wv.setSaveEnabled(false);
        }
        applyUserAgent(tab);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, !tab.incognito);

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
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                if (url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    boolean changed = !url.equals(tab.url);
                    tab.url = url;
                    tab.showingHome = false;
                    tab.hasLoadedPage = true;
                    if (changed && tab == activeTab()) {
                        syncActiveTabUi();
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
                if (!tab.incognito && url != null && !url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    prefs.recordHistoryAsync(tab.title, url);
                }
                if (!tab.incognito) {
                    persistTabSession();
                }
                injectSnifferJs(tab);
                if (tab == activeTab()) {
                    syncActiveTabUi();
                } else if (tab.webView != null) {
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
                    if (!tab.incognito && !tab.showingHome && !tab.url.isBlank()) {
                        prefs.recordHistoryAsync(title, tab.url);
                        persistTabSession();
                    }
                    if (tab == activeTab()) {
                        syncActiveTabUi();
                    }
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                WebView.HitTestResult hit = view.getHitTestResult();
                String extra = hit != null ? hit.getExtra() : null;
                if (extra != null && (extra.startsWith("http://") || extra.startsWith("https://"))) {
                    createNewTab(extra, true, tab.incognito);
                    return true;
                }
                // Handle JS window.open() in a new tab cleanly
                BrowserTab newTab = createNewTab(null, true, tab.incognito);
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
        if (tab == null || tab.webView == null) {
            return;
        }
        WebSettings s = tab.webView.getSettings();
        String ua = tab.desktopMode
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
        if (tab == null || tab.showingHome || tab.webView == null) {
            return;
        }
        try {
            tab.webView.evaluateJavascript(VideoSniffer.DOM_SCAN_JS, null);
        } catch (Exception ignored) {
        }
    }

    private VideoSource ensureMainPageUrl(VideoSource candidate, BrowserTab tab) {
        if (candidate == null || tab == null) {
            return candidate;
        }
        String liveUrl = null;
        if (tab.webView != null) {
            try {
                liveUrl = tab.webView.getUrl();
            } catch (Exception ignored) {
            }
        }
        String mainPage = (liveUrl != null && !liveUrl.isBlank() && !"about:blank".equalsIgnoreCase(liveUrl))
                ? liveUrl.trim()
                : (tab.url != null && !tab.url.isBlank() && !"about:blank".equalsIgnoreCase(tab.url)
                ? tab.url.trim() : null);
        if (mainPage == null || (candidate.uri != null && mainPage.equalsIgnoreCase(candidate.uri.toString()))) {
            return candidate;
        }
        if (candidate.pageUrl != null && !candidate.pageUrl.isBlank()
                && !"about:blank".equalsIgnoreCase(candidate.pageUrl)
                && (candidate.uri == null || !candidate.pageUrl.equalsIgnoreCase(candidate.uri.toString()))) {
            return candidate;
        }
        return new VideoSource(
                candidate.id,
                candidate.sourceType,
                candidate.uri,
                candidate.title,
                candidate.mimeType,
                candidate.headers,
                mainPage,
                candidate.posterUrl,
                candidate.detectedAt);
    }

    private void recordTabVideo(BrowserTab tab, VideoSource candidate) {
        if (candidate == null || !tabs.contains(tab) || tab.showingHome) {
            return;
        }
        candidate = ensureMainPageUrl(candidate, tab);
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
        if (tab.showingHome) {
            updateHomeIncognitoStyle(tab.incognito);
            refreshHomeBookmarks();
        }
        webContainer.setVisibility(tab.showingHome ? GONE : VISIBLE);
        if (tab.webView != null) {
            tab.webView.setVisibility((!tab.showingHome && tab.waitingForNewPageCommit) ? INVISIBLE : VISIBLE);
        }
        captureBubble.setVisibility((!tab.showingHome && tab.bubbleVisible) ? VISIBLE : GONE);

        syncTopAddressBar(tab);
        updateProgressAndReload(tab);
        updateCaptureBubbleState();

        boolean canBack = !tab.showingHome;
        boolean canFwd = (!tab.showingHome && tab.webView != null && tab.webView.canGoForward())
                || (tab.showingHome && !tab.url.isBlank());
        String displayLabel = tab.showingHome
                ? ""
                : ((tab.title != null && !tab.title.isBlank() && !tab.title.equalsIgnoreCase("about:blank"))
                ? tab.title : formatDisplayHost(tab.url));
        boolean bookmarked = !tab.showingHome && tab.url != null && !tab.url.isBlank()
                && prefs.isBookmarked(tab.url);
        callbacks.onBrowserBarStateChanged(
                canBack, canFwd, tab.showingHome, tab.loading && tab.progress < 100,
                bookmarked, displayLabel, tab.showingHome ? "" : tab.url, Math.max(1, tabs.size()));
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
        } else {
            progressBar.setVisibility(VISIBLE);
            progressBar.setProgress(Math.max(8, tab.progress), true);
        }
        if (topOmniboxReloadBtn != null && !tab.showingHome && topOmniboxInput != null && !topOmniboxInput.hasFocus()) {
            boolean isLoading = tab.loading && tab.progress < 100;
            topOmniboxReloadBtn.setImageDrawable(new ControlIcon(
                    context, isLoading ? Symbol.CLOSE : Symbol.RETRY,
                    tab.incognito ? INCOGNITO_HINT : TOP_HINT, 16));
        }
    }

    private void updateCaptureBubbleState() {
        BrowserTab tab = activeTab();
        int count = (tab == null || tab.showingHome) ? 0 : tab.detectedVideos.size();
        captureBubble.setDetectedCount(count);
        updatePageActionsIndicator();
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
        captureCardScrollView = null;
        captureKeepBtn = null;
        captureKeepPlayBtn = null;
        if (captureCardHost != null) {
            captureCardHost.removeAllViews();
            captureCardHost.setVisibility(GONE);
        }
    }

    private void renderCaptureCardContent(BrowserTab tab) {
        int prevScrollY = captureCardScrollView != null ? captureCardScrollView.getScrollY() : 0;
        captureCardScrollView = null;
        captureKeepBtn = null;
        captureKeepPlayBtn = null;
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
            captureCardScrollView = scroll;
            if (prevScrollY > 0) {
                final int restoreY = prevScrollY;
                scroll.post(() -> scroll.scrollTo(0, restoreY));
            }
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

            Button keepBtn = button(context, R.string.overlay_keep, true);
            keepBtn.setOnClickListener(v -> commitSelectedVideos(tab, false));
            LinearLayout.LayoutParams keepLp = new LinearLayout.LayoutParams(0, dp(context, 38), 1.1f);
            keepLp.setMarginStart(dp(context, 8));
            actions.addView(keepBtn, keepLp);

            Button keepPlayBtn = button(context, R.string.browser_keep_and_play, false);
            keepPlayBtn.setOnClickListener(v -> commitSelectedVideos(tab, true));
            LinearLayout.LayoutParams kpLp = new LinearLayout.LayoutParams(0, dp(context, 38), 1.1f);
            kpLp.setMarginStart(dp(context, 8));
            actions.addView(keepPlayBtn, kpLp);

            captureKeepBtn = keepBtn;
            captureKeepPlayBtn = keepPlayBtn;
            updateCaptureCardButtons(tab);
        }
        card.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                Math.min(dp(context, 344), Math.max(dp(context, 280), contentStage.getWidth() - dp(context, 28))),
                WRAP,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        cardLp.topMargin = dp(context, 16);
        captureCardHost.addView(card, cardLp);
    }

    private void bindCaptureHitRowSelection(LinearLayout item, TextView check, boolean selected) {
        item.setBackground(shape(context,
                selected ? ACCENT_SOFT : SURFACE_SUBTLE,
                14,
                selected ? ACCENT : 0));
        check.setTextColor(selected ? ON_ACCENT : SECONDARY);
        check.setText(selected ? "✓" : "");
        check.setBackground(shape(context,
                selected ? ACCENT : PANEL,
                11,
                selected ? 0 : BORDER));
    }

    private void updateCaptureCardButtons(BrowserTab tab) {
        int selectedCount = countCardSelected(tab);
        if (captureKeepBtn != null) {
            captureKeepBtn.setText(selectedCount > 1
                    ? context.getString(R.string.overlay_keep_count, selectedCount)
                    : context.getString(R.string.overlay_keep));
            captureKeepBtn.setEnabled(selectedCount > 0);
            captureKeepBtn.setAlpha(selectedCount > 0 ? 1f : 0.45f);
        }
        if (captureKeepPlayBtn != null) {
            captureKeepPlayBtn.setEnabled(selectedCount > 0);
            captureKeepPlayBtn.setAlpha(selectedCount > 0 ? 1f : 0.45f);
        }
    }

    private View buildCaptureHitRow(BrowserTab tab, VideoSource src) {
        boolean selected = cardSelectedIds.contains(src.id);
        boolean alreadySaved = playlistStore.containsUri(src.uri);

        LinearLayout item = row(context);
        item.setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9));

        TextView check = text(context, 12, selected ? ON_ACCENT : SECONDARY);
        check.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        check.setGravity(Gravity.CENTER);
        bindCaptureHitRowSelection(item, check, selected);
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
        info.addView(MediaPreview.strip(context, src));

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
            boolean nowSelected;
            if (cardSelectedIds.contains(src.id)) {
                cardSelectedIds.remove(src.id);
                nowSelected = false;
            } else {
                cardSelectedIds.add(src.id);
                nowSelected = true;
            }
            bindCaptureHitRowSelection(item, check, nowSelected);
            updateCaptureCardButtons(tab);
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
        for (VideoSource rawSrc : tab.detectedVideos) {
            VideoSource src = ensureMainPageUrl(rawSrc, tab);
            if (cardSelectedIds.contains(src.id)
                    && (openPlayerNow ? playlistStore.addOrStage(src) : playlistStore.add(src, false))) {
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
        hideFloatingUndoBanner();
        captureTabThumbnail(activeTab());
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

        Button newIncogBtn = button(context, R.string.browser_new_incognito_short, false);
        newIncogBtn.setTextColor(ON_ACCENT);
        newIncogBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x28ffffff),
                shape(context, INCOGNITO_BADGE_BG, 20, 0), null));
        newIncogBtn.setOnClickListener(v -> {
            hideTabSheet();
            createNewIncognitoTab(null, true);
        });
        LinearLayout.LayoutParams incogLp = new LinearLayout.LayoutParams(WRAP, dp(context, 32));
        incogLp.setMarginEnd(dp(context, 6));
        header.addView(newIncogBtn, incogLp);

        Button newTabBtn = button(context, R.string.browser_new_tab, true);
        newTabBtn.setOnClickListener(v -> {
            hideTabSheet();
            createNewTab(null, true, false);
        });
        header.addView(newTabBtn, new LinearLayout.LayoutParams(WRAP, dp(context, 32)));
        sheet.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Lightweight inline Undo-Close bar when recent normal tab(s) were closed
        if (!lastClosedBatch.isEmpty()) {
            LinearLayout undoBar = row(context);
            undoBar.setGravity(Gravity.CENTER_VERTICAL);
            undoBar.setBackground(shape(context, 0xff202634, 12, 0));
            undoBar.setPadding(dp(context, 12), dp(context, 8), dp(context, 8), dp(context, 8));

            TextView undoMsg = text(context, 12, ON_ACCENT);
            undoMsg.setSingleLine();
            undoMsg.setEllipsize(TextUtils.TruncateAt.END);
            undoMsg.setText(formatUndoClosedMessage());
            undoBar.addView(undoMsg, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView undoAction = text(context, 12, 0xff8ab4ff);
            undoAction.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            undoAction.setText(R.string.browser_tabs_undo_action);
            undoAction.setPadding(dp(context, 10), dp(context, 4), dp(context, 6), dp(context, 4));
            undoAction.setOnClickListener(v -> {
                undoLastClosedTabs();
                hideTabSheet();
            });
            undoBar.addView(undoAction, new LinearLayout.LayoutParams(WRAP, WRAP));

            LinearLayout.LayoutParams undoLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            undoLp.topMargin = dp(context, 10);
            sheet.addView(undoBar, undoLp);
        }

        ScrollView scroll = new ScrollView(context);
        LinearLayout grid = column(context);
        final int cols = 2;
        for (int i = 0; i < tabs.size(); i += cols) {
            LinearLayout rowLayout = row(context);
            rowLayout.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, WRAP, 1f);
                if (c > 0) {
                    cellLp.setMarginStart(dp(context, 10));
                }
                if (idx < tabs.size()) {
                    rowLayout.addView(buildTabCard(idx), cellLp);
                } else {
                    rowLayout.addView(new View(context), cellLp);
                }
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                rowLp.topMargin = dp(context, 10);
            }
            grid.addView(rowLayout, rowLp);
        }
        scroll.addView(grid, new FrameLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                MATCH, tabs.size() > 4 ? dp(context, 310) : WRAP);
        scLp.topMargin = dp(context, 12);
        sheet.addView(scroll, scLp);

        if (hasClosableNormalTabs()) {
            View footerDiv = divider(context);
            LinearLayout.LayoutParams fdLp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
            fdLp.topMargin = dp(context, 10);
            fdLp.bottomMargin = dp(context, 8);
            sheet.addView(footerDiv, fdLp);

            TextView closeAllNormal = text(context, 12, NEGATIVE_TEXT);
            closeAllNormal.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            closeAllNormal.setGravity(Gravity.CENTER);
            closeAllNormal.setText(R.string.browser_tabs_close_all_normal);
            closeAllNormal.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
            closeAllNormal.setBackground(new RippleDrawable(ColorStateList.valueOf(0x18d63b3b),
                    shape(context, NEGATIVE_BG, 12, 0), null));
            closeAllNormal.setOnClickListener(v -> {
                closeAllNormalTabs();
                if (tabSheetHost.getVisibility() == VISIBLE) {
                    showTabSheet();
                }
            });
            sheet.addView(closeAllNormal, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                Math.min(dp(context, 344), Math.max(dp(context, 280), contentStage.getWidth() - dp(context, 28))),
                WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sheetLp.bottomMargin = dp(context, 12);
        tabSheetHost.addView(sheet, sheetLp);
        tabSheetHost.setVisibility(VISIBLE);
    }

    /** One tab card in the grid switcher: thumbnail, title, host + detected videos, close button. */
    private View buildTabCard(int idx) {
        BrowserTab t = tabs.get(idx);
        boolean current = idx == activeTabIndex;
        boolean onPage = !t.showingHome && !t.url.isBlank();
        boolean hasThumb = onPage && t.thumbnail != null && !t.thumbnail.isRecycled();

        int cardBg;
        int cardBorder;
        if (t.incognito) {
            cardBg = current ? INCOGNITO_CARD_ACTIVE_BG : INCOGNITO_CARD_BG;
            cardBorder = current ? INCOGNITO_ACCENT : INCOGNITO_CARD_BORDER;
        } else {
            cardBg = current ? ACCENT_SOFT : SURFACE_SUBTLE;
            cardBorder = current ? ACCENT : 0;
        }

        LinearLayout card = column(context);
        card.setBackground(shape(context, cardBg, 14, cardBorder));
        card.setClipToOutline(true);

        FrameLayout thumb = new FrameLayout(context);
        if (hasThumb) {
            ImageView preview = new ImageView(context);
            preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
            preview.setImageBitmap(t.thumbnail);
            preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            thumb.addView(preview, new FrameLayout.LayoutParams(MATCH, MATCH));
        } else if (onPage) {
            thumb.setBackgroundColor(t.incognito ? 0xff2d2246 : TAB_THUMB_COLORS[idx % TAB_THUMB_COLORS.length]);
            String label = t.title.isBlank() ? formatDisplayHost(t.url) : t.title;
            TextView letter = text(context, 22, ON_ACCENT);
            letter.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            letter.setGravity(Gravity.CENTER);
            letter.setText(label.isEmpty() ? "W" : label.substring(0, 1).toUpperCase(Locale.ROOT));
            thumb.addView(letter, new FrameLayout.LayoutParams(MATCH, MATCH));
        } else {
            thumb.setBackgroundColor(t.incognito ? INCOGNITO_HOME_BG : PANEL);
            ImageView logo = new ImageView(context);
            logo.setImageResource(R.drawable.ic_duoniao_logo);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            thumb.addView(logo, new FrameLayout.LayoutParams(dp(context, 30), dp(context, 30), Gravity.CENTER));
        }

        if (t.incognito) {
            TextView incogPill = text(context, 9, ON_ACCENT);
            incogPill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            incogPill.setText(R.string.browser_incognito_badge);
            incogPill.setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2));
            incogPill.setBackground(shape(context, INCOGNITO_BADGE_BG, 8, 0));
            FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START);
            pillLp.topMargin = dp(context, 5);
            pillLp.setMarginStart(dp(context, 5));
            thumb.addView(incogPill, pillLp);
        } else if (onPage && !t.pendingRestoreUrl.isBlank()) {
            TextView lazyPill = text(context, 9, ON_ACCENT);
            lazyPill.setText(R.string.browser_tabs_lazy_hint);
            lazyPill.setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2));
            lazyPill.setBackground(shape(context, 0x88000000, 8, 0));
            FrameLayout.LayoutParams lazyLp = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.START);
            lazyLp.bottomMargin = dp(context, 5);
            lazyLp.setMarginStart(dp(context, 5));
            thumb.addView(lazyPill, lazyLp);
        }

        if (onPage && t.loading && t.progress < 100) {
            ProgressBar line = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            line.setMax(100);
            line.setProgress(Math.max(8, t.progress));
            line.setProgressTintList(ColorStateList.valueOf(t.incognito ? INCOGNITO_ACCENT : ACCENT));
            line.setProgressBackgroundTintList(ColorStateList.valueOf(0x33000000));
            thumb.addView(line, new FrameLayout.LayoutParams(MATCH, dp(context, 3), Gravity.BOTTOM));
        }

        ImageButton close = iconButton(context, Symbol.CLOSE, ON_ACCENT);
        close.setBackground(shape(context, 0x99000000, 13, 0));
        close.setOnClickListener(v -> {
            closeTab(idx);
            if (tabSheetHost.getVisibility() == VISIBLE) {
                showTabSheet();
            }
        });
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(
                dp(context, 26), dp(context, 26), Gravity.TOP | Gravity.END);
        closeLp.topMargin = dp(context, 5);
        closeLp.setMarginEnd(dp(context, 5));
        thumb.addView(close, closeLp);
        card.addView(thumb, new LinearLayout.LayoutParams(MATCH, dp(context, 92)));

        LinearLayout info = column(context);
        info.setPadding(dp(context, 9), dp(context, 7), dp(context, 9), dp(context, 9));
        TextView tabTitle = text(context, 11, t.incognito ? INCOGNITO_FG : FOREGROUND);
        tabTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tabTitle.setSingleLine();
        tabTitle.setEllipsize(TextUtils.TruncateAt.END);
        tabTitle.setText(t.showingHome
                ? context.getString(t.incognito ? R.string.browser_tab_incognito_label : R.string.browser_new_tab)
                : (t.title.isBlank() ? formatDisplayHost(t.url) : t.title));
        info.addView(tabTitle, new LinearLayout.LayoutParams(MATCH, WRAP));

        if (onPage) {
            TextView sub = text(context, 10, t.incognito ? INCOGNITO_HINT : SECONDARY);
            sub.setSingleLine();
            sub.setEllipsize(TextUtils.TruncateAt.END);
            String host = formatDisplayHost(t.url);
            sub.setText(t.detectedVideos.isEmpty() ? host : context.getString(R.string.metadata_pair,
                    host, context.getString(R.string.browser_tab_videos_badge, t.detectedVideos.size())));
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            subLp.topMargin = dp(context, 2);
            info.addView(sub, subLp);
        }
        card.addView(info, new LinearLayout.LayoutParams(MATCH, WRAP));

        card.setOnClickListener(v -> {
            hideTabSheet();
            selectTab(idx);
        });
        return card;
    }

    private void hideTabSheet() {
        if (tabSheetHost != null) {
            tabSheetHost.removeAllViews();
            tabSheetHost.setVisibility(GONE);
        }
    }

    // ---- Bottom-Anchored Browser Menu Sheet (triggered by ≡ in the top bar or bottom bar) ----

    private void showMenuSheet() {
        hideCaptureCard();
        menuSheetHost.removeAllViews();

        BrowserTab tab = activeTab();
        boolean onPage = tab != null && !tab.showingHome && tab.url != null && !tab.url.isBlank();

        LinearLayout sheet = column(context);
        sheet.setBackground(shape(context, PANEL, 18, BORDER));
        sheet.setElevation(dp(context, 14));
        sheet.setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 8));
        sheet.setOnClickListener(v -> {});

        // 1. Resource Sniffing (reveal / hide floating capture bubble)
        int detectedCount = onPage ? tab.detectedVideos.size() : 0;
        boolean bubbleShown = onPage && tab.bubbleVisible;
        String sniffTitle = context.getString(
                bubbleShown ? R.string.browser_action_sniff_hide : R.string.browser_action_sniff_show);
        String sniffSub;
        if (bubbleShown) {
            sniffSub = context.getString(R.string.browser_action_sniff_sub_shown);
        } else if (detectedCount > 0) {
            sniffSub = context.getString(R.string.browser_action_sniff_sub_found, detectedCount);
        } else {
            sniffSub = context.getString(R.string.browser_action_sniff_sub_idle);
        }
        String sniffBadge = (!bubbleShown && detectedCount > 0) ? String.valueOf(detectedCount) : null;
        addMenuRow(sheet, Symbol.CAPTURE, sniffTitle, sniffSub, sniffBadge, -1, false, onPage,
                () -> toggleSniffBubble(tab));

        // 2. Background Video Auto-Crawl (silently binds current page URL as start URL)
        boolean crawlRunning = BackgroundDiscoveryService.isRunning();
        DiscoveryEngine.RunSnapshot snap = BackgroundDiscoveryService.getLastSnapshot();
        String crawlTitle = context.getString(
                crawlRunning ? R.string.browser_action_crawl_running : R.string.browser_action_crawl);
        String crawlSub;
        int crawlPercent = -1;
        if (crawlRunning) {
            crawlSub = context.getString(R.string.browser_action_crawl_running_sub,
                    snap.videosFound, snap.targetVideos, snap.pagesVisited);
            crawlPercent = Math.max(0, Math.min(100,
                    Math.max(0, snap.videosFound) * 100 / Math.max(1, snap.targetVideos)));
        } else {
            crawlSub = context.getString(R.string.browser_action_crawl_sub);
        }
        addMenuRow(sheet, Symbol.DOWNLOAD, crawlTitle, crawlSub, null, crawlPercent, crawlRunning,
                onPage || crawlRunning, () -> showPageAutoCrawlDialog(tab));

        addMenuSeparator(sheet);

        // 3. Page actions
        boolean saved = onPage && prefs.isBookmarked(tab.url);
        addMenuRow(sheet, Symbol.STAR,
                context.getString(saved ? R.string.browser_unbookmark : R.string.browser_bookmark_page),
                null, null, -1, false, onPage, this::toggleCurrentPageBookmark);

        boolean desktopUa = prefs.isDesktopUa();
        addMenuRow(sheet, Symbol.GLOBE,
                desktopUa ? "切回移动版网页" : context.getString(R.string.browser_desktop_ua),
                null, null, -1, false, true, () -> {
                    prefs.setDesktopUa(!desktopUa);
                    onExternalPrefsChanged(true);
                });

        addMenuRow(sheet, Symbol.HISTORY, context.getString(R.string.browser_history),
                null, null, -1, false, true, () -> callbacks.onOpenSettingsRequested(true));

        addMenuRow(sheet, Symbol.LOCK, context.getString(R.string.browser_new_incognito_tab),
                context.getString(R.string.browser_incognito_banner_hint),
                null, -1, false, true, () -> createNewIncognitoTab(null, true));

        addMenuSeparator(sheet);

        // 4. App entries
        addMenuRow(sheet, Symbol.HOME, context.getString(R.string.browser_home),
                null, null, -1, false, true, this::goHome);
        addMenuRow(sheet, Symbol.SETTINGS, context.getString(R.string.settings_title),
                null, null, -1, false, true, () -> callbacks.onOpenSettingsRequested(false));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                Math.min(dp(context, 344), Math.max(dp(context, 280), contentStage.getWidth() - dp(context, 28))),
                WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sheetLp.bottomMargin = dp(context, 12);
        menuSheetHost.addView(sheet, sheetLp);
        menuSheetHost.setVisibility(VISIBLE);
    }

    private void toggleSniffBubble(BrowserTab tab) {
        if (tab == null || tab.showingHome) {
            return;
        }
        tab.bubbleVisible = !tab.bubbleVisible;
        if (tab.bubbleVisible) {
            injectSnifferJs(tab);
            Toast.makeText(context, R.string.browser_action_sniff_shown_toast, Toast.LENGTH_SHORT).show();
        } else {
            hideCaptureCard();
            Toast.makeText(context, R.string.browser_action_sniff_hidden_toast, Toast.LENGTH_SHORT).show();
        }
        syncActiveTabUi();
    }

    private void showPageAutoCrawlDialog(BrowserTab tab) {
        if (tab == null || tab.showingHome || tab.url == null || tab.url.isBlank()) {
            Toast.makeText(context, R.string.browser_crawl_invalid_page_toast, Toast.LENGTH_SHORT).show();
            return;
        }

        if (BackgroundDiscoveryService.isRunning()) {
            LinearLayout box = column(context);
            int pad = dp(context, 18);
            box.setPadding(pad, dp(context, 10), pad, dp(context, 4));
            DiscoveryProgressView progressView = new DiscoveryProgressView(context);
            progressView.bind(BackgroundDiscoveryService.getLastSnapshot());
            box.addView(progressView, new LinearLayout.LayoutParams(MATCH, WRAP));

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle(R.string.browser_action_crawl_running)
                    .setView(box)
                    .setPositiveButton(R.string.browser_crawl_stop_btn, (d, w) -> {
                        BackgroundDiscoveryService.stopRunning(context);
                        Toast.makeText(context, R.string.browser_crawl_stopped_toast, Toast.LENGTH_SHORT).show();
                    })
                    .setNeutralButton(R.string.discovery_open_page, (d, w) -> callbacks.onOpenDiscoveryRequested())
                    .setNegativeButton(R.string.overlay_close, null)
                    .create();
            BackgroundDiscoveryService.StatusListener liveListener =
                    snapshot -> mainHandler.post(() -> {
                        if (dialog.isShowing()) {
                            progressView.bind(snapshot);
                        }
                    });
            BackgroundDiscoveryService.addStatusListener(liveListener);
            dialog.setOnDismissListener(d -> BackgroundDiscoveryService.removeStatusListener(liveListener));
            dialog.show();
            return;
        }

        // Capture current webpage URL internally; never display the raw URL in the frontend dialog.
        final String startUrl = tab.url.trim();
        final String pageTitle = tab.title == null ? "" : tab.title.trim();
        final DiscoverySeed existingSeed = discoveryConfigStore.findByStartUrl(startUrl);
        final DiscoveryConfigStore.DiscoverySettings curSettings = discoveryConfigStore.getSettings();

        final int[] targetCount = {curSettings.videosPerRun};
        final int[] maxDepth = {existingSeed != null ? existingSeed.maxDepth : 2};

        LinearLayout form = column(context);
        int pad = dp(context, 18);
        form.setPadding(pad, dp(context, 10), pad, dp(context, 4));

        TextView hint = text(context, 12, SECONDARY);
        hint.setText(R.string.browser_crawl_dialog_hint);
        hint.setLineSpacing(dp(context, 2), 1f);
        form.addView(hint, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Stepper 1: Target video count
        TextView countValue = text(context, 13, FOREGROUND);
        countValue.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        countValue.setText(context.getString(R.string.discovery_low_watermark_value, targetCount[0]));
        form.addView(buildCrawlStepperRow(
                context.getString(R.string.browser_crawl_target_label),
                countValue,
                () -> {
                    targetCount[0] = Math.max(1, targetCount[0] - 1);
                    countValue.setText(context.getString(R.string.discovery_low_watermark_value, targetCount[0]));
                },
                () -> {
                    targetCount[0] = Math.min(15, targetCount[0] + 1);
                    countValue.setText(context.getString(R.string.discovery_low_watermark_value, targetCount[0]));
                }),
                spacedCrawlLp(12));

        // Stepper 2: Crawl depth
        TextView depthValue = text(context, 13, FOREGROUND);
        depthValue.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        depthValue.setText(context.getString(R.string.discovery_depth_value, maxDepth[0]));
        form.addView(buildCrawlStepperRow(
                context.getString(R.string.browser_crawl_depth_label),
                depthValue,
                () -> {
                    maxDepth[0] = Math.max(DiscoverySeed.MIN_DEPTH, maxDepth[0] - 1);
                    depthValue.setText(context.getString(R.string.discovery_depth_value, maxDepth[0]));
                },
                () -> {
                    maxDepth[0] = Math.min(DiscoverySeed.MAX_DEPTH, maxDepth[0] + 1);
                    depthValue.setText(context.getString(R.string.discovery_depth_value, maxDepth[0]));
                }),
                spacedCrawlLp(8));

        // Optional video prefer keywords
        EditText preferInput = new EditText(context);
        preferInput.setHint(R.string.browser_crawl_prefer_hint);
        preferInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        preferInput.setTextSize(13);
        if (existingSeed != null && !existingSeed.preferKeywords.isEmpty()) {
            preferInput.setText(DiscoverySeed.formatKeywords(existingSeed.preferKeywords));
        }
        form.addView(preferInput, spacedCrawlLp(10));

        // Optional block keywords
        EditText blockInput = new EditText(context);
        blockInput.setHint(R.string.browser_crawl_block_hint);
        blockInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        blockInput.setTextSize(13);
        if (existingSeed != null && !existingSeed.blockKeywords.isEmpty()) {
            blockInput.setText(DiscoverySeed.formatKeywords(existingSeed.blockKeywords));
        }
        form.addView(blockInput, spacedCrawlLp(6));

        new AlertDialog.Builder(context)
                .setTitle(R.string.browser_crawl_dialog_title)
                .setView(form)
                .setPositiveButton(R.string.browser_crawl_start_btn, (d, w) -> {
                    String rawPrefer = preferInput.getText().toString();
                    String rawBlock = blockInput.getText().toString();
                    DiscoverySeed seed;
                    if (existingSeed != null) {
                        seed = existingSeed.withUpdatedPreferences(
                                existingSeed.name,
                                startUrl,
                                DiscoverySeed.parseKeywords(rawPrefer),
                                DiscoverySeed.parseKeywords(rawBlock),
                                maxDepth[0]).withEnabled(true);
                    } else {
                        String seedName = !pageTitle.isBlank() ? pageTitle : formatDisplayHost(startUrl);
                        seed = DiscoverySeed.create(startUrl, seedName, rawPrefer, rawBlock, maxDepth[0]);
                    }
                    if (!seed.isValid()) {
                        Toast.makeText(context, R.string.browser_crawl_invalid_page_toast, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    discoveryConfigStore.saveSettings(curSettings.withVideosPerRun(targetCount[0]));
                    discoveryConfigStore.upsert(seed);
                    if (BackgroundDiscoveryService.startManualRun(context, seed.id)) {
                        Toast.makeText(context, R.string.browser_crawl_started_toast, Toast.LENGTH_SHORT).show();
                        updatePageActionsIndicator();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private LinearLayout buildCrawlStepperRow(String label, TextView valueView,
                                              Runnable onMinus, Runnable onPlus) {
        LinearLayout r = row(context);
        r.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        r.setBackground(shape(context, SURFACE_SUBTLE, 12, 0));

        TextView lbl = text(context, 13, FOREGROUND);
        lbl.setText(label);
        r.addView(lbl, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button minus = button(context, R.string.app_name, false);
        minus.setText("-");
        minus.setTextSize(14);
        minus.setPadding(0, 0, 0, 0);
        minus.setBackground(shape(context, PANEL, 14, BORDER));
        minus.setOnClickListener(v -> onMinus.run());
        r.addView(minus, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 28)));

        valueView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(dp(context, 48), WRAP);
        r.addView(valueView, valLp);

        Button plus = button(context, R.string.app_name, false);
        plus.setText("+");
        plus.setTextSize(14);
        plus.setPadding(0, 0, 0, 0);
        plus.setBackground(shape(context, PANEL, 14, BORDER));
        plus.setOnClickListener(v -> onPlus.run());
        r.addView(plus, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 28)));
        return r;
    }

    private LinearLayout.LayoutParams spacedCrawlLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = dp(context, topDp);
        return lp;
    }

    private void hideMenuSheet() {
        if (menuSheetHost != null) {
            menuSheetHost.removeAllViews();
            menuSheetHost.setVisibility(GONE);
        }
    }

    /**
     * One browser-menu row: icon + title + optional subtitle / thin progress bar + optional badge.
     *
     * @param progressPercent 0..100 draws a thin progress bar under the subtitle, -1 hides it
     * @param accentTint      highlights the row as an active background task
     * @param enabled         disabled rows are dimmed and do not react to taps
     */
    private void addMenuRow(LinearLayout panel, Symbol symbol, String titleText, String subtitleText,
                            String badgeText, int progressPercent, boolean accentTint,
                            boolean enabled, Runnable action) {
        LinearLayout row = row(context);
        row.setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x16000000),
                shape(context, accentTint ? ACCENT_SOFT : 0x00000000, 12, 0), null));
        row.setEnabled(enabled);
        row.setAlpha(enabled ? 1f : 0.4f);

        ImageView icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageDrawable(new ControlIcon(context, symbol, accentTint ? ACCENT : FOREGROUND, 20));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(context, 20), dp(context, 20));
        iconLp.setMarginEnd(dp(context, 12));
        row.addView(icon, iconLp);

        LinearLayout texts = column(context);
        TextView title = text(context, 13, accentTint ? ACCENT : FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setText(titleText);
        texts.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));

        if (subtitleText != null && !subtitleText.isEmpty()) {
            TextView sub = text(context, 11, SECONDARY);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setText(subtitleText);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            subLp.topMargin = dp(context, 2);
            texts.addView(sub, subLp);
        }

        if (progressPercent >= 0) {
            ProgressBar bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgress(progressPercent);
            bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x00000000));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(MATCH, dp(context, 3));
            barLp.topMargin = dp(context, 5);
            texts.addView(bar, barLp);
        }

        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView badge = text(context, 10, ON_ACCENT);
            badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            badge.setText(badgeText);
            badge.setPadding(dp(context, 7), dp(context, 2), dp(context, 7), dp(context, 2));
            badge.setBackground(shape(context, ACCENT, 10, 0));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(WRAP, WRAP);
            bLp.setMarginStart(dp(context, 6));
            row.addView(badge, bLp);
        }

        if (enabled) {
            row.setOnClickListener(v -> {
                hideMenuSheet();
                action.run();
            });
        }
        panel.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void addMenuSeparator(LinearLayout panel) {
        View sep = divider(context);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(MATCH, dp(context, 1));
        sepLp.topMargin = dp(context, 4);
        sepLp.bottomMargin = dp(context, 4);
        panel.addView(sep, sepLp);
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
