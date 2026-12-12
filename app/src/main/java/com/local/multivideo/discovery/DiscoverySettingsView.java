package com.local.multivideo.discovery;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.local.multivideo.R;

import java.util.List;
import java.util.Locale;

/**
 * Full-screen configuration subpage for Auto Discovery:
 * - Auto-refill toggle, configurable low-watermark threshold (default 10), and per-run target
 * - User-managed initial seed webpages ("母网页") with per-seed prefer/block keywords & depth
 * - Inspectable implicit learning terms, manual scan trigger, and learning/dedupe reset controls
 */
public final class DiscoverySettingsView extends LinearLayout {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TOP_BAR_BG = 0xffffffff;
    private static final int NEGATIVE_BG = 0xfffff0f0;
    private static final int NEGATIVE_TEXT = 0xffd63b3b;
    private static final int POSITIVE_LEARN_BG = 0xffe9f7ef;
    private static final int POSITIVE_LEARN_TEXT = 0xff1e9e5a;

    private final Context context;
    private final Runnable onBack;
    private final DiscoveryConfigStore configStore;
    private final DiscoveryStore discoveryStore;
    private final InterestProfileStore interestStore;

    private final LinearLayout header;
    private Switch autoRefillSwitch;
    private SeekBar watermarkSeekBar;
    private TextView watermarkValueText;
    private TextView perRunValueText;
    private TextView statusSummaryText;
    private Button scanToggleBtn;
    private LinearLayout statusRow;
    private LinearLayout taskHost;
    private DiscoveryProgressView progressView;
    private TextView seedCountText;
    private LinearLayout seedsContainer;
    private LinearLayout learnedTermsContainer;
    private TextView learnedEmptyText;

    private boolean bindingControls;
    private int safeLeft;
    private int safeTop;
    private int safeRight;

    private final DiscoveryConfigStore.Listener configListener = () -> post(this::refresh);
    private final DiscoveryStore.Listener storeListener = () -> post(this::refresh);
    private final BackgroundDiscoveryService.StatusListener statusListener = snapshot -> post(this::refreshStatusStrip);

    public DiscoverySettingsView(Context context, Runnable onBack) {
        super(context);
        this.context = context;
        this.onBack = onBack;
        this.configStore = DiscoveryConfigStore.get(context);
        this.discoveryStore = DiscoveryStore.get(context);
        this.interestStore = InterestProfileStore.get(context);

        setOrientation(VERTICAL);
        setBackgroundColor(BACKGROUND);

        header = buildHeader();
        addView(header, new LayoutParams(MATCH, WRAP));
        addView(divider(context), new LayoutParams(MATCH, dp(context, 1)));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout content = column(context);
        content.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 28));

        content.addView(buildSectionLabel("补货策略与低水位"), sectionLabelLp(false));
        content.addView(buildStrategyCard(), new LayoutParams(MATCH, WRAP));
        Button limits = button(context, R.string.limit_settings, false);
        limits.setOnClickListener(v -> DiscoveryLimits.show(context));
        Button filters = button(context, R.string.discovery_filters, false);
        filters.setOnClickListener(v -> DiscoveryFilters.show(context,null));
        content.addView(filters, new LayoutParams(MATCH, dp(context, 42)));
        content.addView(limits, new LayoutParams(MATCH, dp(context, 42)));

        content.addView(buildSectionLabel("初始母网页（按站点配置偏好）"), sectionLabelLp(true));
        content.addView(buildSeedsCard(), new LayoutParams(MATCH, WRAP));

        content.addView(buildSectionLabel(context.getString(R.string.discovery_learned_section)), sectionLabelLp(true));
        content.addView(buildLearningCard(), new LayoutParams(MATCH, WRAP));

        scroll.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
        addView(scroll, new LayoutParams(MATCH, 0, 1f));

        refresh();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        configStore.addListener(configListener);
        discoveryStore.addListener(storeListener);
        BackgroundDiscoveryService.addStatusListener(statusListener);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        configStore.removeListener(configListener);
        discoveryStore.removeListener(storeListener);
        BackgroundDiscoveryService.removeStatusListener(statusListener);
        super.onDetachedFromWindow();
    }

    public void updateSafeInsets(int left, int top, int right) {
        safeLeft = left;
        safeTop = top;
        safeRight = right;
        if (header != null) {
            header.setPadding(
                    safeLeft + dp(context, 14),
                    safeTop + dp(context, 10),
                    safeRight + dp(context, 14),
                    dp(context, 10));
        }
    }

    public void refresh() {
        DiscoveryConfigStore.DiscoverySettings settings = configStore.getSettings();
        bindingControls = true;
        autoRefillSwitch.setChecked(settings.autoRefillEnabled);
        watermarkSeekBar.setProgress(Math.max(0, settings.lowWatermark - 1));
        watermarkValueText.setText(context.getString(R.string.discovery_low_watermark_value, settings.lowWatermark));
        perRunValueText.setText(context.getString(R.string.discovery_per_run_value, settings.videosPerRun));
        bindingControls = false;

        refreshStatusStrip();
        renderSeedsList();
        renderLearnedTerms();
    }

    private LinearLayout buildHeader() {
        LinearLayout bar = row(context);
        bar.setBackgroundColor(TOP_BAR_BG);
        bar.setElevation(dp(context, 1));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10));

        ImageButton backBtn = iconButton(context, Symbol.BACK, FOREGROUND);
        backBtn.setOnClickListener(v -> {
            if (onBack != null) {
                onBack.run();
            }
        });
        LayoutParams backLp = new LayoutParams(dp(context, 34), dp(context, 34));
        backLp.setMarginEnd(dp(context, 6));
        bar.addView(backBtn, backLp);

        TextView title = text(context, 17, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setText(R.string.discovery_settings_title);
        bar.addView(title, new LayoutParams(0, WRAP, 1f));

        Button addSeedBtn = button(context, R.string.discovery_add_seed, true);
        addSeedBtn.setTextSize(12);
        addSeedBtn.setOnClickListener(v -> showSeedEditorDialog(null));
        bar.addView(addSeedBtn, new LayoutParams(WRAP, dp(context, 32)));
        return bar;
    }

    private LinearLayout buildStrategyCard() {
        LinearLayout card = buildCard();

        autoRefillSwitch = styledSwitch(context, R.string.discovery_auto_refill_switch, true);
        autoRefillSwitch.setPadding(dp(context, 14), 0, dp(context, 12), 0);
        autoRefillSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (bindingControls) {
                return;
            }
            configStore.saveSettings(configStore.getSettings().withAutoRefill(isChecked));
        });
        card.addView(autoRefillSwitch, new LayoutParams(MATCH, dp(context, 48)));
        card.addView(buildInsetDivider(), new LayoutParams(MATCH, dp(context, 1)));

        // Low watermark threshold (1..50, default 10)
        LinearLayout wmSection = column(context);
        wmSection.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10));

        LinearLayout wmTop = row(context);
        TextView wmLabel = text(context, 13, FOREGROUND);
        wmLabel.setText(R.string.discovery_low_watermark_label);
        wmTop.addView(wmLabel, new LayoutParams(0, WRAP, 1f));

        watermarkValueText = text(context, 13, ACCENT);
        watermarkValueText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        wmTop.addView(watermarkValueText, new LayoutParams(WRAP, WRAP));
        wmSection.addView(wmTop, new LayoutParams(MATCH, WRAP));

        watermarkSeekBar = new SeekBar(context);
        watermarkSeekBar.setMax(49); // 0..49 -> 1..50
        styleSeekBar(context, watermarkSeekBar);
        watermarkSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int val = progress + 1;
                watermarkValueText.setText(context.getString(R.string.discovery_low_watermark_value, val));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (bindingControls) {
                    return;
                }
                int val = seekBar.getProgress() + 1;
                configStore.saveSettings(configStore.getSettings().withLowWatermark(val));
            }
        });
        LayoutParams seekLp = new LayoutParams(MATCH, dp(context, 30));
        seekLp.topMargin = dp(context, 4);
        wmSection.addView(watermarkSeekBar, seekLp);
        card.addView(wmSection, new LayoutParams(MATCH, WRAP));
        card.addView(buildInsetDivider(), new LayoutParams(MATCH, dp(context, 1)));

        // Videos per run stepper (1..15)
        LinearLayout perRunRow = row(context);
        perRunRow.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10));
        TextView perRunLabel = text(context, 13, FOREGROUND);
        perRunLabel.setText(R.string.discovery_per_run_label);
        perRunRow.addView(perRunLabel, new LayoutParams(0, WRAP, 1f));

        Button minusBtn = smallStepButton("-");
        minusBtn.setOnClickListener(v -> adjustVideosPerRun(-1));
        perRunRow.addView(minusBtn, new LayoutParams(dp(context, 30), dp(context, 28)));

        perRunValueText = text(context, 13, FOREGROUND);
        perRunValueText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        perRunValueText.setGravity(Gravity.CENTER);
        LayoutParams valLp = new LayoutParams(WRAP, WRAP);
        valLp.setMargins(dp(context, 8), 0, dp(context, 8), 0);
        perRunRow.addView(perRunValueText, valLp);

        Button plusBtn = smallStepButton("+");
        plusBtn.setOnClickListener(v -> adjustVideosPerRun(1));
        perRunRow.addView(plusBtn, new LayoutParams(dp(context, 30), dp(context, 28)));
        card.addView(perRunRow, new LayoutParams(MATCH, WRAP));
        card.addView(buildInsetDivider(), new LayoutParams(MATCH, dp(context, 1)));

        // Idle status + manual run trigger
        statusRow = row(context);
        statusRow.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10));
        statusSummaryText = text(context, 12, SECONDARY);
        statusRow.addView(statusSummaryText, new LayoutParams(0, WRAP, 1f));

        scanToggleBtn = button(context, R.string.discovery_start_scan, true);
        scanToggleBtn.setTextSize(12);
        scanToggleBtn.setOnClickListener(v -> toggleManualScan());
        statusRow.addView(scanToggleBtn, new LayoutParams(WRAP, dp(context, 32)));
        card.addView(statusRow, new LayoutParams(MATCH, WRAP));

        // Running task card (shown instead of the idle row while a crawl round is active)
        taskHost = column(context);
        taskHost.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 12));
        taskHost.setVisibility(GONE);
        progressView = new DiscoveryProgressView(context);
        taskHost.addView(progressView, new LayoutParams(MATCH, WRAP));

        Button stopBtn = button(context, R.string.discovery_stop_scan, false);
        stopBtn.setTextSize(12);
        stopBtn.setTextColor(NEGATIVE_TEXT);
        stopBtn.setBackground(shape(context, NEGATIVE_BG, 20, 0));
        stopBtn.setOnClickListener(v -> BackgroundDiscoveryService.stopRunning(context));
        LayoutParams stopLp = new LayoutParams(MATCH, dp(context, 34));
        stopLp.topMargin = dp(context, 10);
        taskHost.addView(stopBtn, stopLp);
        card.addView(taskHost, new LayoutParams(MATCH, WRAP));

        return card;
    }

    private LinearLayout buildSeedsCard() {
        LinearLayout card = buildCard();
        card.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 12));

        LinearLayout topRow = row(context);
        seedCountText = text(context, 12, SECONDARY);
        topRow.addView(seedCountText, new LayoutParams(0, WRAP, 1f));
        card.addView(topRow, new LayoutParams(MATCH, WRAP));

        seedsContainer = column(context);
        LayoutParams scLp = new LayoutParams(MATCH, WRAP);
        scLp.topMargin = dp(context, 6);
        card.addView(seedsContainer, scLp);
        return card;
    }

    private LinearLayout buildLearningCard() {
        LinearLayout card = buildCard();
        card.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12));

        learnedTermsContainer = column(context);
        card.addView(learnedTermsContainer, new LayoutParams(MATCH, WRAP));

        learnedEmptyText = text(context, 12, SECONDARY);
        learnedEmptyText.setText(R.string.discovery_learned_empty);
        card.addView(learnedEmptyText, new LayoutParams(MATCH, WRAP));

        LinearLayout actionRow = row(context);
        LayoutParams arLp = new LayoutParams(MATCH, WRAP);
        arLp.topMargin = dp(context, 12);

        Button resetLearnBtn = button(context, R.string.discovery_reset_learning, false);
        resetLearnBtn.setTextSize(12);
        resetLearnBtn.setOnClickListener(v -> confirmResetLearning());
        LayoutParams rlLp = new LayoutParams(0, dp(context, 34), 1f);
        rlLp.setMarginEnd(dp(context, 8));
        actionRow.addView(resetLearnBtn, rlLp);

        Button clearSeenBtn = button(context, R.string.discovery_clear_seen, false);
        clearSeenBtn.setTextSize(12);
        clearSeenBtn.setTextColor(NEGATIVE_TEXT);
        clearSeenBtn.setBackground(shape(context, NEGATIVE_BG, 20, 0));
        clearSeenBtn.setOnClickListener(v -> confirmClearSeen());
        actionRow.addView(clearSeenBtn, new LayoutParams(0, dp(context, 34), 1f));

        card.addView(actionRow, arLp);
        return card;
    }

    private void refreshStatusStrip() {
        boolean running = BackgroundDiscoveryService.isRunning();
        if (running) {
            statusRow.setVisibility(GONE);
            taskHost.setVisibility(VISIBLE);
            progressView.bind(BackgroundDiscoveryService.getLastSnapshot());
            return;
        }
        int unwatched = discoveryStore.getUnwatchedCount();
        int seen = discoveryStore.getSeenCount();
        statusRow.setVisibility(VISIBLE);
        taskHost.setVisibility(GONE);
        statusSummaryText.setTextColor(SECONDARY);
        statusSummaryText.setText(String.format(Locale.ROOT, "未看 %d 个 · 已去重 %d 条", unwatched, seen));
        scanToggleBtn.setText(R.string.discovery_start_scan);
        scanToggleBtn.setBackground(shape(context, ACCENT, 20, 0));
        scanToggleBtn.setTextColor(ON_ACCENT);
    }

    private void renderSeedsList() {
        List<DiscoverySeed> seeds = configStore.getAll();
        seedCountText.setText(context.getString(R.string.discovery_seeds_total, seeds.size()));
        seedsContainer.removeAllViews();

        if (seeds.isEmpty()) {
            TextView empty = text(context, 12, SECONDARY);
            empty.setText(R.string.discovery_seed_empty);
            empty.setPadding(dp(context, 2), dp(context, 6), dp(context, 2), dp(context, 4));
            seedsContainer.addView(empty, new LayoutParams(MATCH, WRAP));
            return;
        }

        for (int i = 0; i < seeds.size(); i++) {
            DiscoverySeed seed = seeds.get(i);
            LinearLayout item = column(context);
            item.setBackground(shape(context, SURFACE_SUBTLE, 12, 0));
            item.setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9));
            item.setOnClickListener(v -> showSeedEditorDialog(seed));

            LinearLayout top = row(context);
            TextView nameView = text(context, 13, FOREGROUND);
            nameView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setText(seed.name);
            top.addView(nameView, new LayoutParams(0, WRAP, 1f));

            TextView depthBadge = pillBadge(seed.maxDepth + "层 · HTTP", PANEL, SECONDARY, BORDER);
            LayoutParams dbLp = new LayoutParams(WRAP, WRAP);
            dbLp.setMarginEnd(dp(context, 6));
            top.addView(depthBadge, dbLp);

            Switch enableSwitch = styledSwitch(context, R.string.app_name, seed.enabled);
            enableSwitch.setText("");
            enableSwitch.setOnCheckedChangeListener((b, checked) -> configStore.setEnabled(seed.id, checked));
            top.addView(enableSwitch, new LayoutParams(WRAP, dp(context, 28)));
            item.addView(top, new LayoutParams(MATCH, WRAP));

            TextView urlView = text(context, 11, SECONDARY);
            urlView.setSingleLine(true);
            urlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            urlView.setText(seed.startUrl);
            LayoutParams uLp = new LayoutParams(MATCH, WRAP);
            uLp.topMargin = dp(context, 2);
            item.addView(urlView, uLp);

            if (!seed.preferKeywords.isEmpty() || !seed.blockKeywords.isEmpty()) {
                LinearLayout kwRow = row(context);
                LayoutParams kwLp = new LayoutParams(MATCH, WRAP);
                kwLp.topMargin = dp(context, 6);
                int shown = 0;
                for (String kw : seed.preferKeywords) {
                    if (shown >= 4) break;
                    TextView chip = pillBadge("+ " + kw, ACCENT_SOFT, ACCENT, 0);
                    LayoutParams cp = new LayoutParams(WRAP, WRAP);
                    cp.setMarginEnd(dp(context, 4));
                    kwRow.addView(chip, cp);
                    shown++;
                }
                for (String kw : seed.blockKeywords) {
                    if (shown >= 6) break;
                    TextView chip = pillBadge("- " + kw, NEGATIVE_BG, NEGATIVE_TEXT, 0);
                    LayoutParams cp = new LayoutParams(WRAP, WRAP);
                    cp.setMarginEnd(dp(context, 4));
                    kwRow.addView(chip, cp);
                    shown++;
                }
                item.addView(kwRow, kwLp);
            }

            LayoutParams itemLp = new LayoutParams(MATCH, WRAP);
            if (i > 0) {
                itemLp.topMargin = dp(context, 8);
            }
            seedsContainer.addView(item, itemLp);
        }
    }

    private void renderLearnedTerms() {
        List<InterestProfileStore.LearnedTerm> terms = interestStore.getTopLearnedTerms(null, 12);
        learnedTermsContainer.removeAllViews();
        if (terms.isEmpty()) {
            learnedEmptyText.setVisibility(VISIBLE);
            learnedTermsContainer.setVisibility(GONE);
            return;
        }
        learnedEmptyText.setVisibility(GONE);
        learnedTermsContainer.setVisibility(VISIBLE);

        LinearLayout currentRow = null;
        for (int i = 0; i < terms.size(); i++) {
            if (i % 3 == 0) {
                currentRow = row(context);
                LayoutParams rLp = new LayoutParams(MATCH, WRAP);
                if (i > 0) {
                    rLp.topMargin = dp(context, 6);
                }
                learnedTermsContainer.addView(currentRow, rLp);
            }
            InterestProfileStore.LearnedTerm t = terms.get(i);
            boolean positive = t.weight >= 0;
            String label = String.format(Locale.ROOT, "%s %+.1f", t.term, t.weight);
            TextView chip = pillBadge(
                    label,
                    positive ? POSITIVE_LEARN_BG : NEGATIVE_BG,
                    positive ? POSITIVE_LEARN_TEXT : NEGATIVE_TEXT,
                    0);
            LayoutParams cLp = new LayoutParams(WRAP, WRAP);
            cLp.setMarginEnd(dp(context, 6));
            currentRow.addView(chip, cLp);
        }
    }

    private void adjustVideosPerRun(int delta) {
        DiscoveryConfigStore.DiscoverySettings cur = configStore.getSettings();
        configStore.saveSettings(cur.withVideosPerRun(cur.videosPerRun + delta));
    }

    private void toggleManualScan() {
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
            refreshStatusStrip();
        }
    }

    private void showSeedEditorDialog(DiscoverySeed existing) {
        LinearLayout form = column(context);
        int pad = dp(context, 16);
        form.setPadding(pad, dp(context, 10), pad, dp(context, 4));

        EditText urlInput = formEdit(R.string.discovery_seed_url_hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                existing == null ? "" : existing.startUrl);
        form.addView(urlInput, new LayoutParams(MATCH, WRAP));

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

        EditText depthInput = formEdit(R.string.discovery_seed_depth_hint,
                InputType.TYPE_CLASS_NUMBER,
                String.valueOf(existing == null ? DiscoverySeed.DEFAULT_MAX_DEPTH : existing.maxDepth));
        form.addView(depthInput, spacedFieldLp());

        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(existing == null ? R.string.discovery_add_seed_title : R.string.discovery_edit_seed_title)
                .setView(form)
                .setPositiveButton(R.string.confirm, (dialog, which) -> {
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
                })
                .setNegativeButton(R.string.cancel, null);

        if (existing != null) {
            builder.setNeutralButton("删除", (dialog, which) -> {
                configStore.removeById(existing.id);
                interestStore.clearForSeed(existing.id);
                Toast.makeText(context, R.string.discovery_seed_deleted, Toast.LENGTH_SHORT).show();
            });
        }
        builder.show();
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

    private LayoutParams spacedFieldLp() {
        LayoutParams lp = new LayoutParams(MATCH, WRAP);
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

    private TextView buildSectionLabel(String label) {
        TextView tv = text(context, 12, SECONDARY);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setText(label);
        return tv;
    }

    private LayoutParams sectionLabelLp(boolean addTopMargin) {
        LayoutParams lp = new LayoutParams(MATCH, WRAP);
        lp.topMargin = addTopMargin ? dp(context, 16) : 0;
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
        View line = divider(context);
        LayoutParams lp = new LayoutParams(MATCH, dp(context, 1));
        lp.setMarginStart(dp(context, 14));
        lp.setMarginEnd(dp(context, 14));
        line.setLayoutParams(lp);
        return line;
    }
}
