package com.local.multivideo;

import static com.local.multivideo.core.PlayerTheme.*;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebChromeClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;

import com.local.multivideo.browser.BrowserWorkspaceView;
import com.local.multivideo.browser.SettingsWorkspaceView;
import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.BackgroundDiscoveryService;
import com.local.multivideo.player.PlayerWorkspaceView;
import com.local.multivideo.player.PlaylistStore;

import java.util.LinkedHashSet;

/**
 * Thin application shell hosting the 3 top-level workspaces (Browser, Player, Settings),
 * the bottom navigation bar, immersive system bar state, and system back routing.
 */
@OptIn(markerClass = UnstableApi.class)
public final class MainActivity extends Activity
        implements BrowserWorkspaceView.Callbacks,
        PlayerWorkspaceView.Callbacks,
        SettingsWorkspaceView.Callbacks,
        VideoCacheManager.CellularPromptHost {
    private static final int MODE_BROWSER = 0;
    private static final int MODE_PLAYER = 1;
    private static final int MODE_SETTINGS = 2;
    private static final int PICK_VIDEOS = 1;
    private static final int REQ_NOTIFICATIONS = 2;
    private static final String ASKED_NOTIFICATIONS = "asked_notifications";
    private static final String SHOW_BOTTOM_BAR = "show_bottom_bar";
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int BAR_LIGHT_BG = 0xffffffff;
    private static final int BAR_LIGHT_BORDER = 0xffeceff4;
    private static final int BAR_LIGHT_OMNI_BG = 0xfff1f4f8;
    private static final int BAR_LIGHT_ICON = 0xff2c3342;
    private static final int BAR_LIGHT_HINT = 0xff8d96a6;
    private static final int BAR_DARK_BG = 0xff131720;
    private static final int BAR_DARK_BORDER = 0xff232a38;
    private static final int BAR_DARK_OMNI_BG = 0xff1f2533;
    private static final int BAR_DARK_ICON = 0xffc7d0e0;
    private static final int BAR_DARK_HINT = 0xff8d98ad;
    private static final int BAR_DARK_ACCENT = 0xff6ea0ff;
    private static final int BAR_DARK_ACCENT_SOFT = 0x2e2f6bff;

    private FrameLayout root;
    private FrameLayout modeHost;
    private BrowserWorkspaceView browserWorkspace;
    private PlayerWorkspaceView playerWorkspace;
    private SettingsWorkspaceView settingsWorkspace;
    private LinearLayout bottomBar;
    private View bottomBarDivider;
    private ImageButton navLeftBtn;
    private ImageButton navForwardBtn;
    private FrameLayout playNavBtn;
    private ImageView playNavIcon;
    private TextView playNavBadge;
    private FrameLayout tabsNavBtn;
    private TextView tabsNavBox;
    private ImageButton menuNavBtn;
    private ImageButton bottomBarRevealChip;
    private FrameLayout webFullscreenHost;
    private View webCustomView;
    private WebChromeClient.CustomViewCallback webCustomViewCallback;

    private PlaylistStore playlistStore;
    private SharedPreferences displayPreferences;
    private boolean backCallbackRegistered;
    private final OnBackInvokedCallback appBackCallback = this::handleSystemBack;

    private int appMode = MODE_BROWSER;
    private boolean showBottomBar;
    private boolean started;
    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private int safeBottom;
    private int imeBottom;
    private boolean browserOnHome = true;
    private boolean browserCanGoBack;
    private boolean browserCanGoForward;
    private boolean browserLoading;
    private boolean browserBookmarked;
    private String browserDisplayLabel = "";
    private String browserRawUrl = "";
    private int browserTabCount = 1;
    private int settingsReturnMode = MODE_BROWSER;
    private android.app.AlertDialog cellularCacheDialog;
    private final java.util.List<VideoSource> pendingCellularSources = new java.util.ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowManager.LayoutParams winParams = getWindow().getAttributes();
        winParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(winParams);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);

        displayPreferences = getSharedPreferences("display", MODE_PRIVATE);
        showBottomBar = displayPreferences.getBoolean(SHOW_BOTTOM_BAR, true);
        playlistStore = PlaylistStore.get(this);
        VideoCacheManager.registerNetworkWatcher(this);

        Configuration config = getResources().getConfiguration();
        boolean landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean compact = config.screenHeightDp < 480;

        buildScreen(landscape, compact);
        if (state != null) {
            playerWorkspace.restoreState(state, false);
            appMode = state.getInt("app_mode", state.getBoolean("in_player_mode", false) ? MODE_PLAYER : MODE_BROWSER);
        } else {
            playerWorkspace.restoreLastSession();
        }
        syncAppModeUi();
        applyImmersiveSystemBars();
        registerAppBackCallback();
        requestNotificationPermissionOnce();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean compact = newConfig.screenHeightDp < 480;
        if (playerWorkspace != null) {
            playerWorkspace.onConfigurationUpdated(landscape, compact);
        }
        updateChromeInsets();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (playerWorkspace != null) {
            playerWorkspace.onHostStart(appMode == MODE_PLAYER);
        }
        updateScreenAwake();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (playerWorkspace != null) {
            playerWorkspace.onHostResume(appMode == MODE_PLAYER);
        }
        if (appMode == MODE_BROWSER && browserWorkspace != null) {
            browserWorkspace.onHostResume();
        } else if (appMode == MODE_SETTINGS && settingsWorkspace != null) {
            settingsWorkspace.refresh();
        }
        applyImmersiveSystemBars();
        syncAppModeUi();
        VideoCacheManager.setCellularPromptHost(this);
        VideoCacheManager.resumeWaitingIfOnWifi(this);
        BackgroundDiscoveryService.triggerAutoRefillIfNeeded(this);
    }

    @Override
    protected void onPause() {
        VideoCacheManager.clearCellularPromptHost(this);
        if (cellularCacheDialog != null && cellularCacheDialog.isShowing()) {
            cellularCacheDialog.dismiss();
            cellularCacheDialog = null;
            pendingCellularSources.clear();
        }
        if (browserWorkspace != null) {
            browserWorkspace.onHostPause();
        }
        super.onPause();
    }

    @Override
    public void onPromptCellularCache(java.util.List<VideoSource> pendingSources) {
        if (isFinishing() || isDestroyed() || pendingSources == null || pendingSources.isEmpty()) {
            return;
        }
        for (VideoSource src : pendingSources) {
            boolean exists = false;
            for (VideoSource cur : pendingCellularSources) {
                if (cur.uri.equals(src.uri)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                pendingCellularSources.add(src);
            }
        }
        if (pendingCellularSources.isEmpty()) {
            return;
        }
        if (cellularCacheDialog != null && cellularCacheDialog.isShowing()) {
            cellularCacheDialog.dismiss();
        }
        final java.util.List<VideoSource> snapshot = new java.util.ArrayList<>(pendingCellularSources);
        String message = snapshot.size() == 1
                ? getString(R.string.cache_cellular_message_one, snapshot.get(0).title)
                : getString(R.string.cache_cellular_message_many, snapshot.size());
        cellularCacheDialog = new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.cache_cellular_title)
                .setMessage(message)
                .setPositiveButton(R.string.cache_cellular_use_data, (d, w) -> {
                    pendingCellularSources.clear();
                    VideoCacheManager.approveCellularCache(this, snapshot);
                })
                .setNeutralButton(R.string.cache_cellular_wait_wifi, (d, w) -> {
                    pendingCellularSources.clear();
                    VideoCacheManager.keepWaitingForWifi(this, snapshot);
                })
                .setNegativeButton(R.string.cache_cellular_skip, (d, w) -> {
                    pendingCellularSources.clear();
                    VideoCacheManager.declineCellularCache(this, snapshot);
                })
                .setOnCancelListener(d -> {
                    pendingCellularSources.clear();
                    VideoCacheManager.keepWaitingForWifi(this, snapshot);
                })
                .show();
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
        if (playerWorkspace != null) {
            playerWorkspace.onHostStop();
        }
        if (browserWorkspace != null) {
            browserWorkspace.saveSessionNow();
        }
        root.setKeepScreenOn(false);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        unregisterAppBackCallback();
        if (playerWorkspace != null) {
            playerWorkspace.onHostDestroy();
        }
        if (browserWorkspace != null) {
            browserWorkspace.destroyAll();
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (playerWorkspace != null) {
            playerWorkspace.saveState(state);
        }
        if (browserWorkspace != null) {
            browserWorkspace.saveSessionNow();
        }
        state.putInt("app_mode", appMode);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildScreen(boolean landscape, boolean compact) {
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            safeLeft = safe.left;
            safeTop = safe.top;
            safeRight = safe.right;
            safeBottom = safe.bottom;
            imeBottom = ime.bottom;
            updateChromeInsets();
            return insets;
        });

        LinearLayout mainColumn = column(this);
        modeHost = new FrameLayout(this);

        // 1. Default primary view: Chrome-style full-screen browser with transparent capture bubble
        browserWorkspace = new BrowserWorkspaceView(this, this);
        modeHost.addView(browserWorkspace, new FrameLayout.LayoutParams(MATCH, MATCH));

        // 2. Embedded multi-video player workspace
        playerWorkspace = new PlayerWorkspaceView(this, this, landscape, compact);
        playerWorkspace.setVisibility(View.GONE);
        modeHost.addView(playerWorkspace, new FrameLayout.LayoutParams(MATCH, MATCH));

        // 3. Dedicated full-screen Settings & Browsing History workspace
        settingsWorkspace = new SettingsWorkspaceView(this, this);
        settingsWorkspace.setVisibility(View.GONE);
        modeHost.addView(settingsWorkspace, new FrameLayout.LayoutParams(MATCH, MATCH));

        mainColumn.addView(modeHost, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        // Sleek hideable bottom navigation & mode switcher bar
        bottomBar = buildBottomBar();
        mainColumn.addView(bottomBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        root.addView(mainColumn, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Floating corner reveal button when user chooses to hide the bottom bar
        bottomBarRevealChip = iconButton(this, Symbol.SHOW_BAR, FOREGROUND);
        bottomBarRevealChip.setBackground(shape(this, 0xeeffffff, 21, BAR_LIGHT_BORDER));
        bottomBarRevealChip.setAlpha(0.9f);
        bottomBarRevealChip.setElevation(dp(this, 8));
        bottomBarRevealChip.setContentDescription(getString(R.string.show_bottom_bar));
        bottomBarRevealChip.setOnClickListener(v -> setBottomBarVisible(true));
        FrameLayout.LayoutParams revealChipLp = new FrameLayout.LayoutParams(
                dp(this, 42), dp(this, 42), Gravity.BOTTOM | Gravity.END);
        revealChipLp.setMarginEnd(dp(this, 14));
        revealChipLp.bottomMargin = dp(this, 14);
        root.addView(bottomBarRevealChip, revealChipLp);

        // Fullscreen host for HTML5 webpage video fullscreen playback
        webFullscreenHost = new FrameLayout(this);
        webFullscreenHost.setBackgroundColor(0xff000000);
        webFullscreenHost.setVisibility(View.GONE);
        root.addView(webFullscreenHost, new FrameLayout.LayoutParams(MATCH, MATCH));

        setContentView(root);
        root.requestApplyInsets();
    }

    private LinearLayout buildBottomBar() {
        LinearLayout bar = column(this);
        bar.setBackgroundColor(BAR_LIGHT_BG);
        bar.setElevation(dp(this, 6));

        bottomBarDivider = divider(this);
        bottomBarDivider.setBackgroundColor(BAR_LIGHT_BORDER);
        bar.addView(bottomBarDivider, new LinearLayout.LayoutParams(MATCH, dp(this, 1)));

        LinearLayout inner = row(this);
        inner.setGravity(Gravity.CENTER_VERTICAL);
        inner.setPadding(dp(this, 12), dp(this, 6), dp(this, 12), dp(this, 6));

        // 1. Back — leaves Player/Settings for the browser, otherwise walks page history
        navLeftBtn = iconButton(this, Symbol.BACK, BAR_LIGHT_ICON);
        navLeftBtn.setContentDescription(getString(R.string.browser_back));
        navLeftBtn.setOnClickListener(v -> {
            clearOmniboxFocus();
            if (appMode != MODE_BROWSER) {
                switchAppMode(MODE_BROWSER);
                return;
            }
            browserWorkspace.goBack();
        });
        inner.addView(wrapBottomSlot(navLeftBtn, dp(this, 44), dp(this, 40)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1f));

        // 2. Forward — only active while browsing with forward history
        navForwardBtn = iconButton(this, Symbol.FORWARD, BAR_LIGHT_ICON);
        navForwardBtn.setContentDescription(getString(R.string.browser_forward));
        navForwardBtn.setOnClickListener(v -> {
            clearOmniboxFocus();
            if (appMode == MODE_BROWSER) {
                browserWorkspace.goForward();
            }
        });
        inner.addView(wrapBottomSlot(navForwardBtn, dp(this, 44), dp(this, 40)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1f));

        // 2. Multi-video Player Button with live count badge
        playNavBtn = new FrameLayout(this);
        playNavBtn.setClickable(true);
        playNavBtn.setFocusable(true);
        playNavBtn.setContentDescription(getString(R.string.nav_tab_player));
        playNavBtn.setOnClickListener(v -> {
            clearOmniboxFocus();
            switchAppMode(MODE_PLAYER);
        });
        playNavIcon = new ImageView(this);
        playNavIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        playNavIcon.setImageDrawable(new ControlIcon(this, Symbol.VIDEO_SCREEN, BAR_LIGHT_ICON, 22));
        playNavBtn.addView(playNavIcon, new FrameLayout.LayoutParams(dp(this, 22), dp(this, 22), Gravity.CENTER));

        playNavBadge = text(this, 9, ON_ACCENT);
        playNavBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        playNavBadge.setGravity(Gravity.CENTER);
        playNavBadge.setPadding(dp(this, 4), 0, dp(this, 4), 0);
        playNavBadge.setMinWidth(dp(this, 16));
        playNavBadge.setBackground(shape(this, ACCENT, 8, 0));
        playNavBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(WRAP, dp(this, 16), Gravity.TOP | Gravity.END);
        badgeLp.topMargin = dp(this, 2);
        badgeLp.setMarginEnd(dp(this, 2));
        playNavBtn.addView(playNavBadge, badgeLp);
        inner.addView(wrapBottomSlot(playNavBtn, dp(this, 48), dp(this, 40)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1f));

        // 3. Tabs Square [N] Button
        tabsNavBtn = new FrameLayout(this);
        tabsNavBtn.setClickable(true);
        tabsNavBtn.setFocusable(true);
        tabsNavBtn.setContentDescription(getString(R.string.browser_tabs));
        tabsNavBtn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x18000000), null, shape(this, 0xffffffff, 12, 0)));
        tabsNavBtn.setOnClickListener(v -> {
            clearOmniboxFocus();
            if (appMode != MODE_BROWSER) {
                switchAppMode(MODE_BROWSER);
            }
            browserWorkspace.toggleTabSheet();
        });
        tabsNavBox = text(this, 11, BAR_LIGHT_ICON);
        tabsNavBox.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tabsNavBox.setGravity(Gravity.CENTER);
        tabsNavBox.setBackground(borderStroke(this, 6, BAR_LIGHT_ICON, 2));
        tabsNavBox.setText("1");
        tabsNavBtn.addView(tabsNavBox, new FrameLayout.LayoutParams(dp(this, 22), dp(this, 22), Gravity.CENTER));
        inner.addView(wrapBottomSlot(tabsNavBtn, dp(this, 44), dp(this, 40)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1f));

        // 5. Browser Menu — opens the browser menu sheet (sniffing, crawl, history, home, settings)
        menuNavBtn = iconButton(this, Symbol.SHOW_BAR, BAR_LIGHT_ICON);
        menuNavBtn.setContentDescription(getString(R.string.browser_menu));
        menuNavBtn.setOnClickListener(v -> {
            clearOmniboxFocus();
            if (browserWorkspace == null) {
                return;
            }
            if (appMode != MODE_BROWSER) {
                switchAppMode(MODE_BROWSER);
            }
            browserWorkspace.dismissOverlays();
            browserWorkspace.toggleQuickMenu();
        });
        inner.addView(wrapBottomSlot(menuNavBtn, dp(this, 44), dp(this, 40)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1f));

        bar.addView(inner, new LinearLayout.LayoutParams(MATCH, WRAP));
        return bar;
    }

    private FrameLayout wrapBottomSlot(View child, int childW, int childH) {
        FrameLayout slot = new FrameLayout(this);
        slot.addView(child, new FrameLayout.LayoutParams(childW, childH, Gravity.CENTER));
        return slot;
    }

    private void clearOmniboxFocus() {
        if (browserWorkspace != null) {
            browserWorkspace.clearAddressBarFocusIfNeeded();
        }
    }

    private void switchAppMode(int targetMode) {
        if (appMode == targetMode) {
            if (targetMode == MODE_SETTINGS && settingsWorkspace != null) {
                settingsWorkspace.handleBackPressed();
            }
            return;
        }
        int prevMode = appMode;
        appMode = targetMode;

        if (prevMode == MODE_BROWSER && browserWorkspace != null) {
            browserWorkspace.onHostPause();
        }
        if (prevMode == MODE_PLAYER && playerWorkspace != null) {
            playerWorkspace.onWorkspaceExited();
        }

        if (targetMode == MODE_PLAYER && playerWorkspace != null) {
            playerWorkspace.onWorkspaceEntered();
        } else if (targetMode == MODE_BROWSER && browserWorkspace != null) {
            browserWorkspace.onHostResume();
        } else if (targetMode == MODE_SETTINGS && settingsWorkspace != null) {
            settingsWorkspace.refresh();
        }

        syncAppModeUi();
        applyImmersiveSystemBars();
        updateScreenAwake();
    }

    private void syncAppModeUi() {
        boolean inBrowser = appMode == MODE_BROWSER;
        boolean inPlayer = appMode == MODE_PLAYER;
        boolean inSettings = appMode == MODE_SETTINGS;

        if (browserWorkspace != null) {
            browserWorkspace.setVisibility(inBrowser ? View.VISIBLE : View.GONE);
        }
        if (playerWorkspace != null) {
            playerWorkspace.setVisibility(inPlayer ? View.VISIBLE : View.GONE);
        }
        if (settingsWorkspace != null) {
            settingsWorkspace.setVisibility(inSettings ? View.VISIBLE : View.GONE);
        }
        boolean darkBar = inPlayer && playerWorkspace != null && playerWorkspace.hasVideos();
        int barBg = darkBar ? BAR_DARK_BG : BAR_LIGHT_BG;
        int borderCol = darkBar ? BAR_DARK_BORDER : BAR_LIGHT_BORDER;
        int omniBg = darkBar ? BAR_DARK_OMNI_BG : BAR_LIGHT_OMNI_BG;
        int iconCol = darkBar ? BAR_DARK_ICON : BAR_LIGHT_ICON;
        int hintCol = darkBar ? BAR_DARK_HINT : BAR_LIGHT_HINT;
        int activeFg = darkBar ? BAR_DARK_ACCENT : ACCENT;
        int activeBg = darkBar ? BAR_DARK_ACCENT_SOFT : ACCENT_SOFT;

        if (bottomBar != null) {
            bottomBar.setBackgroundColor(barBg);
        }
        if (bottomBarDivider != null) {
            bottomBarDivider.setBackgroundColor(borderCol);
        }
        if (navLeftBtn != null) {
            boolean backEnabled = !inBrowser || browserCanGoBack;
            navLeftBtn.setImageDrawable(new ControlIcon(this, Symbol.BACK, iconCol, 20));
            navLeftBtn.setEnabled(backEnabled);
            navLeftBtn.setAlpha(backEnabled ? 1f : 0.35f);
        }
        if (navForwardBtn != null) {
            boolean forwardEnabled = inBrowser && browserCanGoForward;
            navForwardBtn.setImageDrawable(new ControlIcon(this, Symbol.FORWARD, iconCol, 20));
            navForwardBtn.setEnabled(forwardEnabled);
            navForwardBtn.setAlpha(forwardEnabled ? 1f : 0.35f);
        }

        if (playNavBtn != null && playNavIcon != null && playNavBadge != null) {
            int count = playlistStore == null ? 0 : playlistStore.size();
            playNavIcon.setImageDrawable(new ControlIcon(this, Symbol.VIDEO_SCREEN,
                    inPlayer ? activeFg : iconCol, 22));
            playNavBtn.setBackground(inPlayer
                    ? shape(this, activeBg, 12, 0)
                    : new RippleDrawable(ColorStateList.valueOf(darkBar ? 0x22ffffff : 0x16000000),
                    null, shape(this, 0xffffffff, 12, 0)));
            if (count > 0) {
                playNavBadge.setText(count > 99 ? "99+" : String.valueOf(count));
                playNavBadge.setVisibility(View.VISIBLE);
            } else {
                playNavBadge.setVisibility(View.GONE);
            }
        }
        if (tabsNavBox != null) {
            tabsNavBox.setText(String.valueOf(Math.max(1, browserTabCount)));
            tabsNavBox.setTextColor(iconCol);
            tabsNavBox.setBackground(borderStroke(this, 6, iconCol, 2));
        }
        if (menuNavBtn != null) {
            menuNavBtn.setImageDrawable(new ControlIcon(this, Symbol.SHOW_BAR, iconCol, 20));
            menuNavBtn.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(darkBar ? 0x22ffffff : 0x16000000),
                    null, shape(this, 0xffffffff, 12, 0)));
        }
        if (bottomBarRevealChip != null) {
            bottomBarRevealChip.setImageDrawable(new ControlIcon(this, Symbol.SHOW_BAR,
                    darkBar ? ON_VIDEO : FOREGROUND, 18));
            bottomBarRevealChip.setBackground(shape(this,
                    darkBar ? 0xe6131720 : 0xeeffffff,
                    21,
                    darkBar ? BAR_DARK_BORDER : BAR_LIGHT_BORDER));
        }
        if (inBrowser && browserWorkspace != null) {
            browserWorkspace.refreshHomeShortcuts();
        }
        updateBottomBarVisibility();
    }

    private void setBottomBarVisible(boolean visible) {
        if (showBottomBar == visible) {
            return;
        }
        showBottomBar = visible;
        displayPreferences.edit().putBoolean(SHOW_BOTTOM_BAR, visible).apply();
        updateBottomBarVisibility();
        applyImmersiveSystemBars();
    }

    private void updateBottomBarVisibility() {
        if (bottomBar == null || bottomBarRevealChip == null) {
            return;
        }
        boolean playerHasVideos = playerWorkspace != null && playerWorkspace.hasVideos();
        boolean playerToolbarVisible = playerWorkspace == null || playerWorkspace.isShowToolbar();
        boolean playerImmersive = appMode == MODE_PLAYER && playerHasVideos && !playerToolbarVisible;
        boolean visible = showBottomBar && !playerImmersive && webCustomView == null;
        bottomBar.setVisibility(visible ? View.VISIBLE : View.GONE);

        boolean showRevealChip = !visible && !playerImmersive && webCustomView == null;
        bottomBarRevealChip.setVisibility(showRevealChip ? View.VISIBLE : View.GONE);
    }

    private void updateChromeInsets() {
        if (browserWorkspace != null) {
            browserWorkspace.updateSafeInsets(safeLeft, safeTop, safeRight);
        }
        if (playerWorkspace != null) {
            playerWorkspace.updateSafeInsets(safeLeft, safeTop, safeRight, safeBottom);
        }
        if (settingsWorkspace != null) {
            settingsWorkspace.updateSafeInsets(safeLeft, safeTop, safeRight);
        }
        if (bottomBar != null) {
            bottomBar.setPadding(
                    safeLeft,
                    0,
                    safeRight,
                    Math.max(safeBottom, imeBottom));
        }
        if (bottomBarRevealChip != null) {
            FrameLayout.LayoutParams chipLp = (FrameLayout.LayoutParams) bottomBarRevealChip.getLayoutParams();
            chipLp.setMarginEnd(safeRight + dp(this, 14));
            chipLp.bottomMargin = Math.max(safeBottom, imeBottom) + dp(this, 14);
            bottomBarRevealChip.setLayoutParams(chipLp);
        }
    }

    private void applyImmersiveSystemBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) {
            return;
        }
        controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        boolean inPlayer = appMode == MODE_PLAYER;
        boolean playerHasVideos = playerWorkspace != null && playerWorkspace.hasVideos();
        boolean playerToolbarVisible = playerWorkspace == null || playerWorkspace.isShowToolbar();

        boolean darkCanvasTop = webCustomView != null || (inPlayer && playerHasVideos);
        int lightFlags = 0;
        if (!darkCanvasTop) {
            lightFlags |= WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
        }
        if (!darkCanvasTop) {
            lightFlags |= WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        }
        controller.setSystemBarsAppearance(
                lightFlags,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);

        boolean immersive = webCustomView != null || (inPlayer && playerHasVideos && !playerToolbarVisible);
        if (immersive) {
            controller.hide(WindowInsets.Type.systemBars());
        } else {
            controller.show(WindowInsets.Type.systemBars());
        }
    }

    private void registerAppBackCallback() {
        if (!backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, appBackCallback);
            backCallbackRegistered = true;
        }
    }

    private void unregisterAppBackCallback() {
        if (backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(appBackCallback);
            backCallbackRegistered = false;
        }
    }

    private void handleSystemBack() {
        if (appMode == MODE_BROWSER && browserWorkspace != null
                && browserWorkspace.clearAddressBarFocusIfNeeded()) {
            return;
        }
        if (webCustomView != null) {
            onHideWebCustomView();
            return;
        }
        if (appMode == MODE_PLAYER) {
            if (playerWorkspace != null && playerWorkspace.handleBackPressed()) {
                return;
            }
            switchAppMode(MODE_BROWSER);
            return;
        }
        if (appMode == MODE_SETTINGS) {
            if (settingsWorkspace != null && settingsWorkspace.handleBackPressed()) {
                return;
            }
            switchAppMode(MODE_BROWSER);
            return;
        }
        if (browserWorkspace != null && browserWorkspace.handleBackPressed()) {
            return;
        }
        finish();
    }

    private void requestNotificationPermissionOnce() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (!displayPreferences.getBoolean(ASKED_NOTIFICATIONS, false)) {
            displayPreferences.edit().putBoolean(ASKED_NOTIFICATIONS, true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    private void openVideoPicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        try {
            startActivityForResult(picker, PICK_VIDEOS);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, getString(R.string.picker_missing), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (com.local.multivideo.browser.LibraryBackup.handle(this, request, result, data)) return;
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
        if (playerWorkspace != null) {
            playerWorkspace.addLocalVideos(selection);
        }
        if (appMode != MODE_PLAYER && !selection.isEmpty()) {
            switchAppMode(MODE_PLAYER);
        }
    }

    private void updateScreenAwake() {
        if (root == null) {
            return;
        }
        boolean playerAwake = appMode == MODE_PLAYER && playerWorkspace != null && playerWorkspace.keepsScreenAwake();
        root.setKeepScreenOn(started && (playerAwake || webCustomView != null));
    }

    // ---- PlayerWorkspaceView.Callbacks ----

    @Override
    public void onOpenBrowserRequested() {
        switchAppMode(MODE_BROWSER);
    }

    @Override
    public void onOpenLocalPickerRequested() {
        openVideoPicker();
    }

    @Override
    public void onOpenDiscoverySettingsRequested() {
        settingsReturnMode = appMode;
        switchAppMode(MODE_SETTINGS);
        if (settingsWorkspace != null) {
            settingsWorkspace.openDiscoverySubpage(true);
        }
    }

    @Override
    public void onPlayerChromeChanged() {
        syncAppModeUi();
        applyImmersiveSystemBars();
        updateScreenAwake();
    }

    @Override
    public void onSetBottomBarVisible(boolean visible) {
        setBottomBarVisible(visible);
    }

    // ---- BrowserWorkspaceView.Callbacks ----

    @Override
    public void onBrowserBarStateChanged(boolean canGoBack, boolean canGoForward, boolean onHome,
                                         boolean loading, boolean bookmarked, String displayLabel,
                                         String rawUrl, int tabCount) {
        browserOnHome = onHome;
        browserCanGoBack = canGoBack;
        browserCanGoForward = canGoForward;
        browserLoading = loading;
        browserBookmarked = bookmarked;
        browserDisplayLabel = displayLabel == null ? "" : displayLabel;
        browserRawUrl = rawUrl == null ? "" : rawUrl;
        browserTabCount = Math.max(1, tabCount);
        syncAppModeUi();
    }

    @Override
    public void onOpenPlayerRequested() {
        switchAppMode(MODE_PLAYER);
    }

    @Override
    public void onOpenArchiveRequested() {
        settingsReturnMode = appMode;
        switchAppMode(MODE_SETTINGS);
        if (settingsWorkspace != null) {
            settingsWorkspace.openArchiveSubpage(true);
        }
    }

    @Override
    public void onOpenDiscoveryRequested() {
        settingsReturnMode = appMode;
        switchAppMode(MODE_SETTINGS);
        if (settingsWorkspace != null) {
            settingsWorkspace.openDiscoverySubpage(true);
        }
    }

    @Override
    public void onVideosKept(int newlyAdded, boolean openPlayerNow) {
        syncAppModeUi();
        if (openPlayerNow) {
            switchAppMode(MODE_PLAYER);
        }
    }

    @Override
    public void onToggleBottomBarRequested() {
        setBottomBarVisible(!showBottomBar);
    }

    @Override
    public void onOpenSettingsRequested(boolean openHistoryDirectly) {
        if (openHistoryDirectly) {
            settingsReturnMode = appMode;
            switchAppMode(MODE_SETTINGS);
            if (settingsWorkspace != null) {
                settingsWorkspace.openHistorySubpage(true);
            }
        } else {
            if (settingsWorkspace != null) {
                settingsWorkspace.openMainPage();
            }
            switchAppMode(MODE_SETTINGS);
        }
    }

    @Override
    public void onShowWebCustomView(View view, WebChromeClient.CustomViewCallback callback) {
        if (webCustomView != null) {
            onHideWebCustomView();
        }
        webCustomView = view;
        webCustomViewCallback = callback;
        webFullscreenHost.removeAllViews();
        webFullscreenHost.addView(view, new FrameLayout.LayoutParams(MATCH, MATCH));
        webFullscreenHost.setVisibility(View.VISIBLE);
        updateBottomBarVisibility();
        applyImmersiveSystemBars();
        updateScreenAwake();
    }

    @Override
    public void onHideWebCustomView() {
        if (webCustomView == null) {
            return;
        }
        webFullscreenHost.removeAllViews();
        webFullscreenHost.setVisibility(View.GONE);
        WebChromeClient.CustomViewCallback cb = webCustomViewCallback;
        webCustomView = null;
        webCustomViewCallback = null;
        if (cb != null) {
            try {
                cb.onCustomViewHidden();
            } catch (Exception ignored) {
            }
        }
        updateBottomBarVisibility();
        applyImmersiveSystemBars();
        updateScreenAwake();
    }

    // ---- SettingsWorkspaceView.Callbacks ----

    @Override
    public void onOpenUrlInBrowser(String url) {
        switchAppMode(MODE_BROWSER);
        if (browserWorkspace != null) {
            browserWorkspace.openUrl(url);
        }
    }

    @Override
    public void onBrowserPrefsChanged(boolean reloadUa) {
        if (browserWorkspace != null) {
            browserWorkspace.onExternalPrefsChanged(reloadUa);
        }
    }

    @Override
    public void onArchivedVideoQueued(boolean openPlayerNow) {
        syncAppModeUi();
        if (openPlayerNow) {
            switchAppMode(MODE_PLAYER);
        }
    }

    @Override
    public void onExitSettingsToOrigin() {
        int target = (settingsReturnMode == MODE_PLAYER) ? MODE_PLAYER : MODE_BROWSER;
        settingsReturnMode = MODE_BROWSER;
        switchAppMode(target);
    }

    @Override
    public boolean isShowBottomBar() {
        return showBottomBar;
    }

    @Override
    public int getPaneLimit() {
        return playerWorkspace.getCapacity();
    }

    @Override
    public void onChoosePaneLimit() {
        playerWorkspace.showCapacityDialog(settingsWorkspace::refresh);
    }

    @Override
    public boolean isShowControls() {
        return playerWorkspace == null || playerWorkspace.isShowControls();
    }

    @Override
    public boolean isShowTitles() {
        return playerWorkspace == null || playerWorkspace.isShowTitles();
    }

    @Override
    public boolean isSnapToEdges() {
        return playerWorkspace == null || playerWorkspace.isSnapToEdges();
    }

    @Override
    public boolean isAlwaysShowResize() {
        return playerWorkspace != null && playerWorkspace.isAlwaysShowResize();
    }

    @Override
    public void onDisplaySettingChanged(boolean showBottomBarVal, boolean showControlsVal,
                                        boolean showTitlesVal, boolean snapToEdgesVal,
                                        boolean alwaysShowResizeVal) {
        setBottomBarVisible(showBottomBarVal);
        if (playerWorkspace != null) {
            playerWorkspace.applyDisplaySettings(showControlsVal, showTitlesVal, snapToEdgesVal, alwaysShowResizeVal);
        }
    }

    @Override
    public void onClearWebViewCacheRequested() {
        if (browserWorkspace != null) {
            browserWorkspace.clearWebCache();
        }
    }
}
