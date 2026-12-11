package com.local.multivideo;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Patterns;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

public final class BrowserUrlAccessibilityService extends AccessibilityService {
    private static final long URL_DEBOUNCE_MS = 900L;
    private static final int MAX_SEEN_URLS = 150;

    private static final Set<String> BROWSER_PACKAGES = new HashSet<>();
    private static final Map<String, String[]> KNOWN_URL_BAR_IDS = new HashMap<>();

    static {
        addBrowser("com.android.chrome", "com.android.chrome:id/url_bar");
        addBrowser("com.chrome.beta", "com.chrome.beta:id/url_bar");
        addBrowser("com.chrome.dev", "com.chrome.dev:id/url_bar");
        addBrowser("com.chrome.canary", "com.chrome.canary:id/url_bar");
        addBrowser("com.microsoft.emmx", "com.microsoft.emmx:id/url_bar");
        addBrowser("org.mozilla.firefox", "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
                "org.mozilla.firefox:id/url_bar_title");
        addBrowser("org.mozilla.firefox_beta", "org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view");
        addBrowser("org.mozilla.fenix", "org.mozilla.fenix:id/mozac_browser_toolbar_url_view");
        addBrowser("com.brave.browser", "com.brave.browser:id/url_bar");
        addBrowser("com.kiwibrowser.browser", "com.kiwibrowser.browser:id/url_bar");
        addBrowser("com.lemurbrowser.exts", "com.lemurbrowser.exts:id/url_bar");
        addBrowser("com.sec.android.app.sbrowser", "com.sec.android.app.sbrowser:id/location_bar_edit_text");
        addBrowser("com.opera.browser", "com.opera.browser:id/url_field");
        addBrowser("com.opera.mini.native", "com.opera.mini.native:id/url_field");
        addBrowser("mark.via", "mark.via:id/url");
        addBrowser("mark.via.gp", "mark.via.gp:id/url");
        addBrowser("com.mmbox.xbrowser", "com.mmbox.xbrowser:id/url");
        addBrowser("com.xbrowser.play", "com.xbrowser.play:id/url");
        addBrowser("com.quark.browser", "com.quark.browser:id/url_bar");
        addBrowser("com.UCMobile", "com.UCMobile:id/url_bar");
        addBrowser("com.uc.browser.en", "com.uc.browser.en:id/url_bar");
        addBrowser("com.android.browser");
        addBrowser("com.mi.globalbrowser");
        addBrowser("com.huawei.browser");
        addBrowser("com.heytap.browser");
        addBrowser("com.vivo.browser");
        addBrowser("com.coloros.browser");
        addBrowser("com.duckduckgo.mobile.android", "com.duckduckgo.mobile.android:id/omnibarTextInput");
        addBrowser("com.alook.browser");
        addBrowser("com.soul.browser");
    }

    private static void addBrowser(String pkg, String... viewIds) {
        BROWSER_PACKAGES.add(pkg);
        if (viewIds != null && viewIds.length > 0) {
            KNOWN_URL_BAR_IDS.put(pkg, viewIds);
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinkedHashSet<String> seenUrls = new LinkedHashSet<>();

    private long trackedSessionGeneration = -1L;
    private String pendingUrl;
    private final Runnable dispatchPendingRunnable = this::dispatchPendingUrl;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AutoCapturePrefs.setServiceBound(this, true);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        AutoCapturePrefs.setServiceBound(this, false);
        handler.removeCallbacks(dispatchPendingRunnable);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        AutoCapturePrefs.setServiceBound(this, false);
        handler.removeCallbacks(dispatchPendingRunnable);
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        handler.removeCallbacks(dispatchPendingRunnable);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !AutoCapturePrefs.isEnabled(this)) {
            return;
        }
        CharSequence pkgSeq = event.getPackageName();
        if (pkgSeq == null) {
            return;
        }
        String pkg = pkgSeq.toString();
        if (!BROWSER_PACKAGES.contains(pkg)) {
            return;
        }

        long gen = AutoCapturePrefs.getSessionGeneration();
        if (gen != trackedSessionGeneration) {
            trackedSessionGeneration = gen;
            seenUrls.clear();
            pendingUrl = null;
            handler.removeCallbacks(dispatchPendingRunnable);
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        String rawUrl = extractAddressBarText(root, pkg);
        if (rawUrl == null) {
            return;
        }
        String normalized = normalizeBrowserUrl(rawUrl);
        if (normalized == null || shouldSkipUrl(normalized) || seenUrls.contains(normalized)) {
            return;
        }
        if (normalized.equals(pendingUrl)) {
            return;
        }
        pendingUrl = normalized;
        handler.removeCallbacks(dispatchPendingRunnable);
        handler.postDelayed(dispatchPendingRunnable, URL_DEBOUNCE_MS);
    }

    private void dispatchPendingUrl() {
        String url = pendingUrl;
        pendingUrl = null;
        if (url == null || !AutoCapturePrefs.isEnabled(this) || seenUrls.contains(url)) {
            return;
        }
        if (seenUrls.size() >= MAX_SEEN_URLS) {
            String first = seenUrls.iterator().next();
            seenUrls.remove(first);
        }
        seenUrls.add(url);

        Uri uri = Uri.parse(url);
        String directMime = VideoSniffer.detectMimeFromUrl(uri);
        if (directMime != null) {
            PlaylistStore store = PlaylistStore.get(this);
            VideoSource source = VideoSource.web(url, null, directMime, null, url, null);
            if (store.add(source, true)) {
                AutoCapturePrefs.recordAutoCaptured(this);
            }
            return;
        }
        BackgroundSniffService.enqueue(this, url, null, null, true);
    }

    private String extractAddressBarText(AccessibilityNodeInfo root, String pkg) {
        String[] ids = KNOWN_URL_BAR_IDS.get(pkg);
        if (ids != null) {
            for (String viewId : ids) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(viewId);
                if (nodes != null) {
                    for (AccessibilityNodeInfo node : nodes) {
                        String text = readCandidateNodeText(node);
                        if (text != null) {
                            return text;
                        }
                    }
                }
            }
        }
        // Fallback: shallow BFS looking for an unfocused top-bar URL EditText/TextView.
        int maxTopPx = Math.round(getResources().getDisplayMetrics().heightPixels * 0.25f);
        Queue<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int visited = 0;
        Rect bounds = new Rect();
        while (!q.isEmpty() && visited < 70) {
            AccessibilityNodeInfo node = q.poll();
            visited++;
            if (node == null) {
                continue;
            }
            CharSequence cls = node.getClassName();
            String clsName = cls == null ? "" : cls.toString();
            if (clsName.contains("EditText") || clsName.contains("TextView")) {
                node.getBoundsInScreen(bounds);
                if (bounds.top >= 0 && bounds.top <= maxTopPx) {
                    String text = readCandidateNodeText(node);
                    if (text != null && looksLikeUrlOrDomain(text)) {
                        return text;
                    }
                }
            }
            int childCount = node.getChildCount();
            for (int i = 0; i < childCount && visited + q.size() < 90; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    q.add(child);
                }
            }
        }
        return null;
    }

    private String readCandidateNodeText(AccessibilityNodeInfo node) {
        if (node == null || node.isFocused()) {
            // Skip while the user is actively typing in the address bar.
            return null;
        }
        CharSequence seq = node.getText();
        if (seq == null) {
            return null;
        }
        String text = seq.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private boolean looksLikeUrlOrDomain(String text) {
        if (text.contains(" ") || text.contains("\n") || text.length() < 4 || text.length() > 2000) {
            return false;
        }
        if (text.startsWith("http://") || text.startsWith("https://")) {
            return true;
        }
        int slash = text.indexOf('/');
        String hostPart = slash > 0 ? text.substring(0, slash) : text;
        int colon = hostPart.indexOf(':');
        if (colon > 0) {
            hostPart = hostPart.substring(0, colon);
        }
        return hostPart.contains(".") && Patterns.DOMAIN_NAME.matcher(hostPart).matches();
    }

    private String normalizeBrowserUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.contains(" ") || trimmed.contains("\n")) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("chrome://") || lower.startsWith("chrome-native://")
                || lower.startsWith("edge://") || lower.startsWith("about:")
                || lower.startsWith("file://") || lower.startsWith("javascript:")
                || lower.startsWith("data:") || lower.startsWith("blob:")) {
            return null;
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return trimmed;
        }
        if (looksLikeUrlOrDomain(trimmed)) {
            return "https://" + trimmed;
        }
        return null;
    }

    private boolean shouldSkipUrl(String url) {
        Uri uri = Uri.parse(url);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return true;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        String path = uri.getPath();
        String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
        String query = uri.getQuery();
        String lowerQuery = query == null ? "" : query.toLowerCase(Locale.ROOT);

        // Skip common search engine result pages and blank search homepages.
        boolean isSearchHost = lowerHost.contains("google.")
                || lowerHost.endsWith("bing.com")
                || lowerHost.endsWith("baidu.com")
                || lowerHost.endsWith("duckduckgo.com")
                || lowerHost.endsWith("sogou.com")
                || lowerHost.endsWith("so.com")
                || lowerHost.contains("yandex.")
                || lowerHost.endsWith("sm.cn");
        if (isSearchHost) {
            if (lowerPath.isEmpty() || "/".equals(lowerPath)
                    || lowerPath.startsWith("/search")
                    || lowerPath.equals("/s")
                    || lowerPath.equals("/web")
                    || lowerQuery.contains("q=")
                    || lowerQuery.contains("wd=")
                    || lowerQuery.contains("word=")) {
                return true;
            }
        }
        return false;
    }
}
