package com.local.multivideo.discovery;

import static com.local.multivideo.core.PlayerTheme.*;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.local.multivideo.R;

/**
 * Live progress card for one running background discovery (crawl) round.
 *
 * <p>Shows the task kind (manual / auto refill), seed name, current stage message, the main
 * progress bar (videos found / target) and two secondary metrics (pages visited, sniffs attempted).
 * All numbers come straight from {@link DiscoveryEngine.RunSnapshot}; call {@link #bind} on every
 * status callback to refresh in place.
 */
public final class DiscoveryProgressView extends LinearLayout {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context context;
    private final TextView titleText;
    private final TextView countText;
    private final TextView subText;
    private final ProgressBar mainBar;
    private final Metric pages;
    private final Metric sniffs;

    public DiscoveryProgressView(Context context) {
        super(context);
        this.context = context;
        setOrientation(VERTICAL);
        setBackground(shape(context, ACCENT_SOFT, 14, 0));
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 12));

        LinearLayout head = row(context);
        ImageView icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageDrawable(new ControlIcon(context, Symbol.DOWNLOAD, ACCENT, 16));
        icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(context, 16), dp(context, 16));
        iconLp.setMarginEnd(dp(context, 6));
        head.addView(icon, iconLp);

        titleText = text(context, 13, FOREGROUND);
        titleText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        head.addView(titleText, new LinearLayout.LayoutParams(0, WRAP, 1f));

        countText = text(context, 12, ACCENT);
        countText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        head.addView(countText, new LinearLayout.LayoutParams(WRAP, WRAP));
        addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

        subText = text(context, 11, SECONDARY);
        subText.setLineSpacing(dp(context, 2), 1f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        subLp.topMargin = dp(context, 4);
        addView(subText, subLp);

        mainBar = thinBar(context, 6, ACCENT, PANEL);
        LinearLayout.LayoutParams mainLp = new LinearLayout.LayoutParams(MATCH, dp(context, 6));
        mainLp.topMargin = dp(context, 8);
        addView(mainBar, mainLp);

        pages = addMetric(R.string.discovery_metric_pages);
        sniffs = addMetric(R.string.discovery_metric_sniffs);
    }

    /** Refresh every number from the latest snapshot. Safe to call from the main thread only. */
    public void bind(DiscoveryEngine.RunSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        titleText.setText(snapshot.autoRefillMode
                ? R.string.discovery_task_auto
                : R.string.discovery_task_manual);

        int found = Math.max(0, snapshot.videosFound);
        int target = Math.max(1, snapshot.targetVideos);
        int percent = clampPercent(found * 100 / target);
        countText.setText(context.getString(R.string.discovery_task_count,
                found, snapshot.targetVideos, percent));
        mainBar.setProgress(percent, true);

        String seed = snapshot.currentSeedName == null ? "" : snapshot.currentSeedName.trim();
        String stage = snapshot.message == null ? "" : snapshot.message.trim();
        String sub = seed.isEmpty() ? stage : (stage.isEmpty() ? seed : seed + "\n" + stage);
        subText.setText(sub);
        subText.setVisibility(sub.isEmpty() ? GONE : VISIBLE);

        bindMetric(pages, snapshot.pagesVisited, snapshot.maxPages);
        bindMetric(sniffs, snapshot.sniffsAttempted, snapshot.maxSniffs);
    }

    private void bindMetric(Metric metric, int value, int max) {
        int safeMax = Math.max(1, max);
        metric.bar.setProgress(clampPercent(Math.max(0, value) * 100 / safeMax), true);
        metric.value.setText(context.getString(R.string.discovery_metric_value, Math.max(0, value), Math.max(0, max)));
    }

    private Metric addMetric(int labelRes) {
        LinearLayout line = row(context);

        TextView label = text(context, 11, SECONDARY);
        label.setText(labelRes);
        line.addView(label, new LinearLayout.LayoutParams(dp(context, 54), WRAP));

        ProgressBar bar = thinBar(context, 4, 0x8c2f6bff, PANEL);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, dp(context, 4), 1f);
        barLp.setMarginStart(dp(context, 8));
        barLp.setMarginEnd(dp(context, 8));
        line.addView(bar, barLp);

        TextView value = text(context, 11, FOREGROUND);
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        value.setGravity(Gravity.END);
        line.addView(value, new LinearLayout.LayoutParams(dp(context, 44), WRAP));

        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lineLp.topMargin = dp(context, 8);
        addView(line, lineLp);
        return new Metric(bar, value);
    }

    private static ProgressBar thinBar(Context context, int heightDp, int fillColor, int trackColor) {
        ProgressBar bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        int height = dp(context, heightDp);

        GradientDrawable track = new GradientDrawable();
        track.setColor(trackColor);
        track.setCornerRadius(height / 2f);
        track.setSize(-1, height);

        GradientDrawable fill = new GradientDrawable();
        fill.setColor(fillColor);
        fill.setCornerRadius(height / 2f);
        fill.setSize(-1, height);

        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{track, clip});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        layers.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        layers.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        layers.setLayerHeight(0, height);
        layers.setLayerHeight(1, height);
        bar.setProgressDrawable(layers);
        return bar;
    }

    private static int clampPercent(int value) {
        return Math.max(0, Math.min(100, value));
    }

    private static final class Metric {
        final ProgressBar bar;
        final TextView value;

        Metric(ProgressBar bar, TextView value) {
            this.bar = bar;
            this.value = value;
        }
    }
}
