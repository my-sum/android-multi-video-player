package com.local.multivideo.cache;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Full-screen Settings subpage dedicated to managing locally cached videos:
 * inspect storage folder and usage, toggle auto-cache, pause/resume/fill playlist cache,
 * and manually delete individual or multi-selected cache files.
 */
public final class CacheManagerView extends LinearLayout {
    public interface Callbacks {
        void onBackToSettings();
        void onPlayCachedVideo(VideoSource source);
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int READY_BG = 0xffe9f7ef;
    private static final int READY_TEXT = 0xff1e9e5a;
    private static final int WAIT_BG = 0xfffff5e6;
    private static final int WAIT_TEXT = 0xffc97800;
    private static final int DELETE_BG = 0xfffff0f0;
    private static final int DELETE_TEXT = 0xffd63b3b;

    private final Context context;
    private final Callbacks callbacks;
    private final VideoCacheStore cacheStore;
    private final PlaylistStore playlistStore;
    private final CategoryArchiveStore archiveStore;

    private final LinearLayout header;
    private final Button selectModeBtn;
    private final Switch autoCacheSwitch;
    private final TextView folderPathText;
    private final TextView statsText;
    private final Button fillBtn;
    private final Button pauseResumeBtn;
    private final Button clearAllBtn;
    private final EditText searchInput;
    private final ImageButton searchClearBtn;
    private final LinearLayout multiSelectBar;
    private final Button selectAllBtn;
    private final Button deleteSelectedBtn;
    private final ListView listView;
    private final TextView emptyView;
    private final BaseAdapter adapter;

    private static final ExecutorService REFRESH_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cache-mgr-refresh");
        t.setDaemon(true);
        return t;
    });
    private static final int MAX_URL_KEY_CACHE_SIZE = 2048;

    private final List<VideoCacheEntry> allEntries = new ArrayList<>();
    private final List<VideoCacheEntry> visibleEntries = new ArrayList<>();
    private final Set<String> selectedKeys = new LinkedHashSet<>();
    private final Set<String> playlistKeys = new HashSet<>();
    private final Set<String> archiveKeys = new HashSet<>();
    private final ConcurrentHashMap<String, String> urlKeyCache = new ConcurrentHashMap<>();
    private final AtomicInteger refreshGen = new AtomicInteger(0);
    private volatile boolean playlistKeysDirty = true;
    private volatile boolean archiveKeysDirty = true;

    private boolean selectMode;
    private boolean bindingSwitch;
    private int safeLeft;
    private int safeTop;
    private int safeRight;

    private final VideoCacheStore.Listener cacheListener = () -> post(this::refresh);
    private final PlaylistStore.Listener playlistListener = () -> {
        playlistKeysDirty = true;
        post(this::refresh);
    };
    private final CategoryArchiveStore.Listener archiveListener = () -> {
        archiveKeysDirty = true;
        post(this::refresh);
    };

    public CacheManagerView(Context context, Callbacks callbacks) {
        super(context);
        this.context = context;
        this.callbacks = callbacks;
        this.cacheStore = VideoCacheStore.get(context);
        this.playlistStore = PlaylistStore.get(context);
        this.archiveStore = CategoryArchiveStore.get(context);

        setOrientation(VERTICAL);
        setBackgroundColor(BACKGROUND);

        // Header
        header = row(context);
        header.setBackgroundColor(TOP_BAR_BG);
        header.setElevation(dp(context, 1));
        header.setGravity(Gravity.CENTER_VERTICAL);
        applyHeaderInsets();

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> {
            if (selectMode) {
                exitSelectMode();
            } else {
                hideSearchKeyboard();
                callbacks.onBackToSettings();
            }
        });
        LayoutParams backLp = new LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        header.addView(backBtn, backLp);

        TextView titleView = text(context, 16, FOREGROUND);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleView.setText(R.string.cache_manager_title);
        header.addView(titleView, new LayoutParams(0, WRAP, 1f));

        selectModeBtn = button(context, R.string.cache_action_select_mode, false);
        selectModeBtn.setTextSize(12);
        selectModeBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        selectModeBtn.setOnClickListener(v -> toggleSelectMode());
        header.addView(selectModeBtn, new LayoutParams(WRAP, dp(context, 32)));

        addView(header, new LayoutParams(MATCH, WRAP));
        addView(divider(context), new LayoutParams(MATCH, dp(context, 1)));

        // Top summary & settings card
        LinearLayout topWrap = column(context);
        topWrap.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 8));

        LinearLayout summaryCard = column(context);
        summaryCard.setBackground(shape(context, PANEL, 14, BORDER));
        summaryCard.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));

        LinearLayout switchRow = row(context);
        switchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout switchLabels = column(context);
        TextView swTitle = text(context, 14, FOREGROUND);
        swTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        swTitle.setText(R.string.cache_auto_switch);
        switchLabels.addView(swTitle, new LayoutParams(MATCH, WRAP));

        TextView swSub = text(context, 11, SECONDARY);
        swSub.setText(R.string.cache_auto_switch_sub);
        LayoutParams swSubLp = new LayoutParams(MATCH, WRAP);
        swSubLp.topMargin = dp(context, 2);
        switchLabels.addView(swSub, swSubLp);
        switchRow.addView(switchLabels, new LayoutParams(0, WRAP, 1f));

        autoCacheSwitch = new Switch(context);
        autoCacheSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (!bindingSwitch) {
                cacheStore.setAutoCacheEnabled(checked);
            }
        });
        LayoutParams swLp = new LayoutParams(WRAP, WRAP);
        swLp.setMarginStart(dp(context, 8));
        switchRow.addView(autoCacheSwitch, swLp);
        summaryCard.addView(switchRow, new LayoutParams(MATCH, WRAP));

        View sep = divider(context);
        LayoutParams sepLp = new LayoutParams(MATCH, dp(context, 1));
        sepLp.topMargin = dp(context, 8);
        sepLp.bottomMargin = dp(context, 8);
        summaryCard.addView(sep, sepLp);

        statsText = text(context, 12, ACCENT);
        statsText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        summaryCard.addView(statsText, new LayoutParams(MATCH, WRAP));

        folderPathText = text(context, 11, SECONDARY);
        folderPathText.setMaxLines(2);
        folderPathText.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LayoutParams fpLp = new LayoutParams(MATCH, WRAP);
        fpLp.topMargin = dp(context, 3);
        summaryCard.addView(folderPathText, fpLp);

        LinearLayout actionsRow = row(context);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams actLp = new LayoutParams(MATCH, WRAP);
        actLp.topMargin = dp(context, 10);

        fillBtn = button(context, R.string.cache_action_fill_playlist, true);
        fillBtn.setTextSize(11);
        fillBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        fillBtn.setOnClickListener(v -> {
            int count = VideoCacheManager.cacheAllUncachedInPlaylist(context, false);
            Toast.makeText(context,
                    count == 0 ? context.getString(R.string.cache_fill_none)
                            : context.getString(R.string.cache_fill_started, count),
                    Toast.LENGTH_SHORT).show();
        });
        LayoutParams b1 = new LayoutParams(0, dp(context, 30), 1f);
        b1.setMarginEnd(dp(context, 6));
        actionsRow.addView(fillBtn, b1);

        pauseResumeBtn = button(context, R.string.cache_action_pause, false);
        pauseResumeBtn.setTextSize(11);
        pauseResumeBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        pauseResumeBtn.setOnClickListener(v -> handlePauseOrResumeAll());
        LayoutParams b2 = new LayoutParams(0, dp(context, 30), 1f);
        b2.setMarginEnd(dp(context, 6));
        actionsRow.addView(pauseResumeBtn, b2);

        clearAllBtn = button(context, R.string.cache_action_clear_all, false);
        clearAllBtn.setTextSize(11);
        clearAllBtn.setTextColor(DELETE_TEXT);
        clearAllBtn.setBackground(shape(context, DELETE_BG, 15, 0));
        clearAllBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        clearAllBtn.setOnClickListener(v -> confirmClearAll());
        actionsRow.addView(clearAllBtn, new LayoutParams(WRAP, dp(context, 30)));

        summaryCard.addView(actionsRow, actLp);
        topWrap.addView(summaryCard, new LayoutParams(MATCH, WRAP));

        // Search input
        LinearLayout searchBar = row(context);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackground(shape(context, TOP_BAR_BG, 14, BORDER));
        searchBar.setPadding(dp(context, 12), 0, dp(context, 4), 0);
        LayoutParams sbLp = new LayoutParams(MATCH, dp(context, 38));
        sbLp.topMargin = dp(context, 8);

        searchInput = new EditText(context);
        searchInput.setHint(R.string.cache_search_hint);
        searchInput.setHintTextColor(0xff9aa1ae);
        searchInput.setTextColor(FOREGROUND);
        searchInput.setTextSize(13);
        searchInput.setSingleLine(true);
        searchInput.setBackground(null);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { applyFilter(); }
        });
        searchBar.addView(searchInput, new LayoutParams(0, MATCH, 1f));

        searchClearBtn = iconButton(context, Symbol.CLOSE, SECONDARY);
        searchClearBtn.setVisibility(GONE);
        searchClearBtn.setOnClickListener(v -> searchInput.setText(""));
        searchBar.addView(searchClearBtn, new LayoutParams(dp(context, 32), dp(context, 32)));
        topWrap.addView(searchBar, sbLp);

        addView(topWrap, new LayoutParams(MATCH, WRAP));

        // Multi-select action strip
        multiSelectBar = row(context);
        multiSelectBar.setGravity(Gravity.CENTER_VERTICAL);
        multiSelectBar.setBackgroundColor(ACCENT_SOFT);
        multiSelectBar.setPadding(dp(context, 14), dp(context, 6), dp(context, 14), dp(context, 6));
        multiSelectBar.setVisibility(GONE);

        selectAllBtn = button(context, R.string.cache_action_select_all, false);
        selectAllBtn.setTextSize(12);
        selectAllBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
        selectAllBtn.setOnClickListener(v -> toggleSelectAllVisible());
        multiSelectBar.addView(selectAllBtn, new LayoutParams(WRAP, dp(context, 30)));

        View spacer = new View(context);
        multiSelectBar.addView(spacer, new LayoutParams(0, 1, 1f));

        deleteSelectedBtn = button(context, R.string.cache_delete_selected_empty, false);
        deleteSelectedBtn.setTextSize(12);
        deleteSelectedBtn.setTextColor(0xffffffff);
        deleteSelectedBtn.setBackground(shape(context, DELETE_TEXT, 15, 0));
        deleteSelectedBtn.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        deleteSelectedBtn.setOnClickListener(v -> confirmDeleteSelected());
        multiSelectBar.addView(deleteSelectedBtn, new LayoutParams(WRAP, dp(context, 30)));
        addView(multiSelectBar, new LayoutParams(MATCH, WRAP));

        // List container
        FrameLayout bodyHost = new FrameLayout(context);
        emptyView = text(context, 13, SECONDARY);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(context, 28), dp(context, 40), dp(context, 28), dp(context, 40));
        emptyView.setText(R.string.cache_empty);
        bodyHost.addView(emptyView, new FrameLayout.LayoutParams(MATCH, MATCH));

        listView = new ListView(context);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setClipToPadding(false);
        listView.setPadding(dp(context, 14), dp(context, 4), dp(context, 14), dp(context, 24));
        adapter = new CacheAdapter();
        listView.setAdapter(adapter);
        bodyHost.addView(listView, new FrameLayout.LayoutParams(MATCH, MATCH));

        addView(bodyHost, new LayoutParams(MATCH, 0, 1f));
        refresh();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        cacheStore.addListener(cacheListener);
        playlistStore.addListener(playlistListener);
        archiveStore.addListener(archiveListener);
        playlistKeysDirty = true;
        archiveKeysDirty = true;
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        cacheStore.removeListener(cacheListener);
        playlistStore.removeListener(playlistListener);
        archiveStore.removeListener(archiveListener);
        refreshGen.incrementAndGet();
        super.onDetachedFromWindow();
    }

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        applyHeaderInsets();
    }

    public boolean handleBackPressed() {
        if (selectMode) {
            exitSelectMode();
            return true;
        }
        return false;
    }

    public void refresh() {
        bindingSwitch = true;
        autoCacheSwitch.setChecked(cacheStore.isAutoCacheEnabled());
        bindingSwitch = false;

        int gen = refreshGen.incrementAndGet();
        boolean needPlaylist = playlistKeysDirty;
        boolean needArchive = archiveKeysDirty;

        REFRESH_EXECUTOR.execute(() -> {
            VideoCacheStore.CacheSummary summary = cacheStore.getSummary();
            String cacheDirPath = cacheStore.getCacheDirDisplayPath();
            List<VideoCacheEntry> entries = cacheStore.getAll();

            Set<String> newPlaylistKeys = null;
            if (needPlaylist) {
                playlistKeysDirty = false;
                newPlaylistKeys = new HashSet<>();
                for (VideoSource s : playlistStore.getAll()) {
                    if (s != null && s.isNetwork()) {
                        String key = cachedKeyFor(s);
                        if (!key.isEmpty()) {
                            newPlaylistKeys.add(key);
                        }
                    }
                }
            }

            Set<String> newArchiveKeys = null;
            if (needArchive) {
                archiveKeysDirty = false;
                newArchiveKeys = new HashSet<>();
                for (var row : archiveStore.getAllVideos()) {
                    if (row != null && row.source != null && row.source.isNetwork()) {
                        String key = cachedKeyFor(row.source);
                        if (!key.isEmpty()) {
                            newArchiveKeys.add(key);
                        }
                    }
                }
            }

            final Set<String> finalPlaylistKeys = newPlaylistKeys;
            final Set<String> finalArchiveKeys = newArchiveKeys;
            post(() -> {
                if (gen != refreshGen.get()) {
                    return;
                }
                statsText.setText(context.getString(
                        R.string.cache_stats_line,
                        summary.readyCount,
                        VideoCacheKey.formatBytes(summary.totalBytes),
                        summary.activeCount,
                        summary.waitingWifiCount,
                        summary.failedCount));
                folderPathText.setText(context.getString(R.string.cache_folder_label, cacheDirPath));

                boolean hasActive = summary.activeCount > 0;
                pauseResumeBtn.setText(hasActive ? R.string.cache_action_pause : R.string.cache_action_resume);
                clearAllBtn.setVisibility(summary.totalCount > 0 ? VISIBLE : GONE);
                selectModeBtn.setVisibility(summary.totalCount > 0 ? VISIBLE : GONE);

                if (finalPlaylistKeys != null) {
                    playlistKeys.clear();
                    playlistKeys.addAll(finalPlaylistKeys);
                }
                if (finalArchiveKeys != null) {
                    archiveKeys.clear();
                    archiveKeys.addAll(finalArchiveKeys);
                }

                allEntries.clear();
                allEntries.addAll(entries);
                Set<String> validKeys = new HashSet<>();
                for (VideoCacheEntry e : allEntries) {
                    validKeys.add(e.cacheKey);
                }
                selectedKeys.retainAll(validKeys);
                if (allEntries.isEmpty() && selectMode) {
                    selectMode = false;
                }
                applyFilter();
                updateSelectModeUi();
            });
        });
    }

    private String cachedKeyFor(VideoSource source) {
        if (source == null || source.uri == null) {
            return "";
        }
        String rawUri = source.uri.toString();
        String cached = urlKeyCache.get(rawUri);
        if (cached != null) {
            return cached;
        }
        String computed = VideoCacheKey.keyFor(source);
        if (urlKeyCache.size() >= MAX_URL_KEY_CACHE_SIZE) {
            urlKeyCache.clear();
        }
        urlKeyCache.put(rawUri, computed);
        return computed;
    }

    private void applyFilter() {
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        searchClearBtn.setVisibility(query.isEmpty() ? GONE : VISIBLE);
        visibleEntries.clear();
        for (VideoCacheEntry entry : allEntries) {
            if (query.isEmpty()
                    || entry.title.toLowerCase(Locale.ROOT).contains(query)
                    || entry.remoteUri.toLowerCase(Locale.ROOT).contains(query)
                    || VideoCacheKey.safeHost(entry.remoteUri).toLowerCase(Locale.ROOT).contains(query)) {
                visibleEntries.add(entry);
            }
        }
        adapter.notifyDataSetChanged();
        boolean empty = visibleEntries.isEmpty();
        emptyView.setVisibility(empty ? VISIBLE : GONE);
        listView.setVisibility(empty ? GONE : VISIBLE);
        updateSelectModeUi();
    }

    private void toggleSelectMode() {
        selectMode = !selectMode;
        if (!selectMode) {
            selectedKeys.clear();
        }
        updateSelectModeUi();
        adapter.notifyDataSetChanged();
    }

    private void exitSelectMode() {
        selectMode = false;
        selectedKeys.clear();
        updateSelectModeUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelectAllVisible() {
        boolean allSelected = !visibleEntries.isEmpty();
        for (VideoCacheEntry entry : visibleEntries) {
            if (!selectedKeys.contains(entry.cacheKey)) {
                allSelected = false;
                break;
            }
        }
        if (allSelected) {
            for (VideoCacheEntry entry : visibleEntries) {
                selectedKeys.remove(entry.cacheKey);
            }
        } else {
            for (VideoCacheEntry entry : visibleEntries) {
                selectedKeys.add(entry.cacheKey);
            }
        }
        updateSelectModeUi();
        adapter.notifyDataSetChanged();
    }

    private void updateSelectModeUi() {
        selectModeBtn.setText(selectMode ? R.string.cache_action_done : R.string.cache_action_select_mode);
        multiSelectBar.setVisibility(selectMode ? VISIBLE : GONE);
        if (!selectMode) {
            return;
        }
        boolean allSelected = !visibleEntries.isEmpty();
        for (VideoCacheEntry entry : visibleEntries) {
            if (!selectedKeys.contains(entry.cacheKey)) {
                allSelected = false;
                break;
            }
        }
        selectAllBtn.setText(allSelected ? R.string.cache_action_unselect_all : R.string.cache_action_select_all);

        long selectedBytes = computeSelectedBytes();
        if (selectedKeys.isEmpty()) {
            deleteSelectedBtn.setText(R.string.cache_delete_selected_empty);
            deleteSelectedBtn.setAlpha(0.55f);
        } else {
            deleteSelectedBtn.setText(context.getString(
                    R.string.cache_delete_selected,
                    selectedKeys.size(),
                    VideoCacheKey.formatBytes(selectedBytes)));
            deleteSelectedBtn.setAlpha(1f);
        }
    }

    private long computeSelectedBytes() {
        long bytes = 0L;
        for (VideoCacheEntry entry : allEntries) {
            if (selectedKeys.contains(entry.cacheKey)) {
                bytes += Math.max(0L, entry.bytesDownloaded);
            }
        }
        return bytes;
    }

    private void handlePauseOrResumeAll() {
        VideoCacheStore.CacheSummary summary = cacheStore.getSummary();
        if (summary.activeCount > 0) {
            VideoCacheManager.pauseAll(context);
        } else {
            VideoCacheManager.resumePendingEntries(context, false);
        }
    }

    private void confirmDeleteOne(VideoCacheEntry entry) {
        new AlertDialog.Builder(context)
                .setTitle(R.string.cache_delete)
                .setMessage(context.getString(R.string.cache_delete_one_confirm, entry.title))
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    VideoCacheManager.deleteEntry(context, entry.cacheKey);
                    Toast.makeText(context, context.getString(R.string.cache_deleted_toast, 1),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmDeleteSelected() {
        if (selectedKeys.isEmpty()) {
            Toast.makeText(context, R.string.cache_delete_selected_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> keys = new ArrayList<>(selectedKeys);
        long bytes = computeSelectedBytes();
        new AlertDialog.Builder(context)
                .setTitle(R.string.cache_delete)
                .setMessage(context.getString(
                        R.string.cache_delete_many_confirm,
                        keys.size(),
                        VideoCacheKey.formatBytes(bytes)))
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    int deleted = VideoCacheManager.deleteEntries(context, keys);
                    exitSelectMode();
                    Toast.makeText(context, context.getString(R.string.cache_deleted_toast, deleted),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmClearAll() {
        VideoCacheStore.CacheSummary summary = cacheStore.getSummary();
        new AlertDialog.Builder(context)
                .setTitle(R.string.cache_action_clear_all)
                .setMessage(context.getString(
                        R.string.cache_clear_all_confirm,
                        VideoCacheKey.formatBytes(summary.totalBytes)))
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    int deleted = VideoCacheManager.clearAll(context);
                    exitSelectMode();
                    Toast.makeText(context, context.getString(R.string.cache_deleted_toast, deleted),
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyHeaderInsets() {
        header.setPadding(
                safeLeft + dp(context, 14),
                safeTop + dp(context, 10),
                safeRight + dp(context, 14),
                dp(context, 10));
    }

    private void hideSearchKeyboard() {
        hideKeyboard(searchInput);
    }

    private void hideKeyboard(View v) {
        InputMethodManager imm = context.getSystemService(InputMethodManager.class);
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    private static String formatTime(long millis) {
        if (millis <= 0L) {
            return "";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    private final class CacheAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return visibleEntries.size();
        }

        @Override
        public VideoCacheEntry getItem(int position) {
            return visibleEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                FrameLayout wrapper = new FrameLayout(context);
                wrapper.setPadding(0, dp(context, 4), 0, dp(context, 4));

                LinearLayout card = column(context);
                card.setBackground(shape(context, PANEL, 14, BORDER));
                card.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));

                LinearLayout topRow = row(context);
                topRow.setGravity(Gravity.CENTER_VERTICAL);

                CheckBox checkBox = new CheckBox(context);
                checkBox.setFocusable(false);
                checkBox.setFocusableInTouchMode(false);
                LayoutParams cbLp = new LayoutParams(WRAP, WRAP);
                cbLp.setMarginEnd(dp(context, 6));
                topRow.addView(checkBox, cbLp);

                TextView title = text(context, 14, FOREGROUND);
                title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                title.setMaxLines(2);
                title.setEllipsize(TextUtils.TruncateAt.END);
                topRow.addView(title, new LayoutParams(0, WRAP, 1f));
                card.addView(topRow, new LayoutParams(MATCH, WRAP));

                LinearLayout pills = row(context);
                pills.setGravity(Gravity.CENTER_VERTICAL);
                LayoutParams pillsLp = new LayoutParams(MATCH, WRAP);
                pillsLp.topMargin = dp(context, 6);

                TextView formatPill = pill(context, SECONDARY, SURFACE_SUBTLE, BORDER);
                TextView statusPill = pill(context, READY_TEXT, READY_BG, 0);
                TextView sizePill = pill(context, FOREGROUND, SURFACE_SUBTLE, 0);
                TextView membershipPill = pill(context, ACCENT, ACCENT_SOFT, 0);
                pills.addView(formatPill, pillLp(context));
                pills.addView(statusPill, pillLp(context));
                pills.addView(sizePill, pillLp(context));
                pills.addView(membershipPill, pillLp(context));
                card.addView(pills, pillsLp);

                TextView meta = text(context, 11, SECONDARY);
                meta.setMaxLines(2);
                meta.setEllipsize(TextUtils.TruncateAt.END);
                LayoutParams metaLp = new LayoutParams(MATCH, WRAP);
                metaLp.topMargin = dp(context, 5);
                card.addView(meta, metaLp);

                LinearLayout actions = row(context);
                actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                LayoutParams actLp = new LayoutParams(MATCH, WRAP);
                actLp.topMargin = dp(context, 8);

                Button playBtn = button(context, R.string.cache_play_offline, true);
                playBtn.setTextSize(11);
                playBtn.setFocusable(false);
                playBtn.setFocusableInTouchMode(false);
                playBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                LayoutParams playLp = new LayoutParams(WRAP, dp(context, 28));
                playLp.setMarginEnd(dp(context, 6));
                actions.addView(playBtn, playLp);

                Button retryBtn = button(context, R.string.cache_retry, false);
                retryBtn.setTextSize(11);
                retryBtn.setFocusable(false);
                retryBtn.setFocusableInTouchMode(false);
                retryBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                LayoutParams retryLp = new LayoutParams(WRAP, dp(context, 28));
                retryLp.setMarginEnd(dp(context, 6));
                actions.addView(retryBtn, retryLp);

                Button deleteBtn = button(context, R.string.cache_delete, false);
                deleteBtn.setTextSize(11);
                deleteBtn.setTextColor(DELETE_TEXT);
                deleteBtn.setBackground(shape(context, DELETE_BG, 14, 0));
                deleteBtn.setFocusable(false);
                deleteBtn.setFocusableInTouchMode(false);
                deleteBtn.setPadding(dp(context, 10), 0, dp(context, 10), 0);
                actions.addView(deleteBtn, new LayoutParams(WRAP, dp(context, 28)));

                card.addView(actions, actLp);
                wrapper.addView(card, new FrameLayout.LayoutParams(MATCH, WRAP));

                h = new Holder(card, checkBox, title, formatPill, statusPill, sizePill,
                        membershipPill, meta, actions, playBtn, retryBtn, deleteBtn);
                wrapper.setTag(h);
                convertView = wrapper;
            } else {
                h = (Holder) convertView.getTag();
            }

            VideoCacheEntry entry = getItem(position);
            boolean checked = selectedKeys.contains(entry.cacheKey);
            h.checkBox.setVisibility(selectMode ? VISIBLE : GONE);
            h.checkBox.setOnCheckedChangeListener(null);
            h.checkBox.setChecked(checked);
            h.checkBox.setOnCheckedChangeListener((b, isChecked) -> {
                if (isChecked) selectedKeys.add(entry.cacheKey);
                else selectedKeys.remove(entry.cacheKey);
                updateSelectModeUi();
            });
            h.card.setBackground(shape(context, PANEL, 14, checked && selectMode ? ACCENT : BORDER));
            h.card.setOnClickListener(v -> {
                if (selectMode) {
                    if (selectedKeys.contains(entry.cacheKey)) selectedKeys.remove(entry.cacheKey);
                    else selectedKeys.add(entry.cacheKey);
                    updateSelectModeUi();
                    notifyDataSetChanged();
                }
            });

            h.title.setText(entry.title);
            h.formatPill.setText(entry.format);
            bindStatusPill(h.statusPill, entry);

            if (entry.bytesDownloaded > 0L) {
                h.sizePill.setText(VideoCacheKey.formatBytes(entry.bytesDownloaded));
                h.sizePill.setVisibility(VISIBLE);
            } else {
                h.sizePill.setVisibility(GONE);
            }

            boolean inPlaylist = playlistKeys.contains(entry.cacheKey);
            boolean inArchive = archiveKeys.contains(entry.cacheKey);
            if (inPlaylist && inArchive) {
                h.membershipPill.setText(context.getString(R.string.cache_in_playlist_tag)
                        + " · " + context.getString(R.string.cache_in_archive_tag));
                h.membershipPill.setVisibility(VISIBLE);
            } else if (inPlaylist) {
                h.membershipPill.setText(R.string.cache_in_playlist_tag);
                h.membershipPill.setVisibility(VISIBLE);
            } else if (inArchive) {
                h.membershipPill.setText(R.string.cache_in_archive_tag);
                h.membershipPill.setVisibility(VISIBLE);
            } else {
                h.membershipPill.setVisibility(GONE);
            }

            String host = VideoCacheKey.safeHost(entry.remoteUri);
            String time = formatTime(entry.updatedAt);
            StringBuilder metaText = new StringBuilder();
            if (!host.isEmpty()) metaText.append(host);
            if (!time.isEmpty()) {
                if (metaText.length() > 0) metaText.append(" · ");
                metaText.append(time);
            }
            if (!entry.errorMessage.isEmpty() && entry.status != VideoCacheEntry.Status.READY) {
                if (metaText.length() > 0) metaText.append("\n");
                metaText.append(entry.errorMessage);
            }
            h.meta.setText(metaText.toString());

            h.actions.setVisibility(selectMode ? GONE : VISIBLE);
            VideoSource source = entry.toVideoSource();
            h.playBtn.setVisibility(source != null ? VISIBLE : GONE);
            h.playBtn.setOnClickListener(v -> {
                if (source != null) {
                    playlistStore.addOrStage(source);
                    callbacks.onPlayCachedVideo(source);
                }
            });

            boolean canRetry = entry.status == VideoCacheEntry.Status.FAILED
                    || entry.status == VideoCacheEntry.Status.PAUSED
                    || entry.status == VideoCacheEntry.Status.WAITING_WIFI;
            h.retryBtn.setVisibility(canRetry ? VISIBLE : GONE);
            h.retryBtn.setText(entry.status == VideoCacheEntry.Status.WAITING_WIFI
                    ? R.string.cache_now : R.string.cache_retry);
            h.retryBtn.setOnClickListener(v -> VideoCacheManager.retryEntry(context, entry, false));

            h.deleteBtn.setOnClickListener(v -> confirmDeleteOne(entry));
            return convertView;
        }
    }

    private void bindStatusPill(TextView pill, VideoCacheEntry entry) {
        switch (entry.status) {
            case READY -> {
                pill.setText(R.string.cache_badge_ready);
                pill.setTextColor(READY_TEXT);
                pill.setBackground(shape(context, READY_BG, 5, 0));
            }
            case DOWNLOADING -> {
                pill.setText(context.getString(R.string.cache_badge_downloading, entry.progress));
                pill.setTextColor(ACCENT);
                pill.setBackground(shape(context, ACCENT_SOFT, 5, 0));
            }
            case QUEUED -> {
                pill.setText(R.string.cache_badge_queued);
                pill.setTextColor(ACCENT);
                pill.setBackground(shape(context, ACCENT_SOFT, 5, 0));
            }
            case WAITING_WIFI -> {
                pill.setText(R.string.cache_badge_waiting_wifi);
                pill.setTextColor(WAIT_TEXT);
                pill.setBackground(shape(context, WAIT_BG, 5, 0));
            }
            case PAUSED -> {
                pill.setText(R.string.cache_badge_paused);
                pill.setTextColor(SECONDARY);
                pill.setBackground(shape(context, SURFACE_SUBTLE, 5, BORDER));
            }
            case SKIPPED -> {
                pill.setText(R.string.cache_badge_skipped);
                pill.setTextColor(SECONDARY);
                pill.setBackground(shape(context, SURFACE_SUBTLE, 5, BORDER));
            }
            case FAILED -> {
                pill.setText(R.string.cache_badge_failed);
                pill.setTextColor(DELETE_TEXT);
                pill.setBackground(shape(context, DELETE_BG, 5, 0));
            }
        }
    }

    private static TextView pill(Context ctx, int textColor, int bgColor, int strokeColor) {
        TextView tv = text(ctx, 10, textColor);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setBackground(shape(ctx, bgColor, 5, strokeColor));
        tv.setPadding(dp(ctx, 6), dp(ctx, 1), dp(ctx, 6), dp(ctx, 1));
        return tv;
    }

    private static LayoutParams pillLp(Context ctx) {
        LayoutParams lp = new LayoutParams(WRAP, WRAP);
        lp.setMarginEnd(dp(ctx, 5));
        return lp;
    }

    private static final class Holder {
        final LinearLayout card;
        final CheckBox checkBox;
        final TextView title;
        final TextView formatPill;
        final TextView statusPill;
        final TextView sizePill;
        final TextView membershipPill;
        final TextView meta;
        final LinearLayout actions;
        final Button playBtn;
        final Button retryBtn;
        final Button deleteBtn;

        Holder(LinearLayout card, CheckBox checkBox, TextView title,
               TextView formatPill, TextView statusPill, TextView sizePill,
               TextView membershipPill, TextView meta, LinearLayout actions,
               Button playBtn, Button retryBtn, Button deleteBtn) {
            this.card = card;
            this.checkBox = checkBox;
            this.title = title;
            this.formatPill = formatPill;
            this.statusPill = statusPill;
            this.sizePill = sizePill;
            this.membershipPill = membershipPill;
            this.meta = meta;
            this.actions = actions;
            this.playBtn = playBtn;
            this.retryBtn = retryBtn;
            this.deleteBtn = deleteBtn;
        }
    }
}
