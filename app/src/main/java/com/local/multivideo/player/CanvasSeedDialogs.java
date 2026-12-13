package com.local.multivideo.player;

import static com.local.multivideo.core.PlayerTheme.*;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.PersistableBundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;

import com.local.multivideo.R;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.sniffer.RefreshMatch;
import com.local.multivideo.sniffer.VideoSniffer;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.zip.DataFormatException;

@UnstableApi
final class CanvasSeedDialogs {
    private static final int MUTED = 0xff606b7e;
    private static final int FIELD_RADIUS = 14;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private record SeedDialog(AlertDialog window, Button primary, Button secondary) {}

    private final Context context;
    private final ViewGroup stage;
    private final List<VideoPane> panes;
    private final PlaybackTools tools;

    CanvasSeedDialogs(ViewGroup stage, List<VideoPane> panes, PlaybackTools tools) {
        this.context = stage.getContext();
        this.stage = stage;
        this.panes = panes;
        this.tools = tools;
    }

    void generate() {
        LinearLayout body = column(context);
        LinearLayout selection = row(context);
        TextView counter = text(context, 14, MUTED);
        selection.addView(counter, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button all = button(context, R.string.select_all, false);
        all.setTextColor(ACCENT);
        selection.addView(all, new LinearLayout.LayoutParams(WRAP, dp(context, 40)));
        body.addView(selection);

        Map<VideoPane, CheckBox> choices = new LinkedHashMap<>();
        for (VideoPane pane : panes) {
            VideoSource source = pane.getSource();
            boolean local = source.sourceType == VideoSource.SourceType.LOCAL_FILE || !source.isNetwork();
            boolean allowed = !local && (pane.isPendingSeedResolve()
                    ? CanvasSeed.isWebUrl(source.pageUrl)
                    : CanvasSeed.isWebUrl(source.uri.toString()));
            CheckBox check = new CheckBox(context);
            String label = context.getString(R.string.pt_pane_name, panes.indexOf(pane) + 1, source.selectionLabel());
            if (!allowed) label = context.getString(local ? R.string.canvas_seed_local : R.string.canvas_seed_url_invalid)
                    + "\n" + label;
            check.setText(label);
            check.setMaxLines(3);
            check.setEllipsize(TextUtils.TruncateAt.END);
            check.setEnabled(allowed);
            check.setChecked(allowed);
            check.setButtonDrawable(null);
            check.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.seed_check, 0);
            styleChoice(check);
            if (!allowed) check.setAlpha(.56f);
            if (allowed) choices.put(pane, check);
            body.addView(check, spaced(8));
        }
        Switch lite = styledSwitch(context, R.string.canvas_seed_lite, false);
        lite.setMinHeight(dp(context, 44));
        lite.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        body.addView(lite, spaced(10));
        note(body, R.string.canvas_seed_lite_tip, 0);

        Switch state = styledSwitch(context, R.string.canvas_seed_state, false);
        state.setMinHeight(dp(context, 44));
        state.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        state.setEnabled(!choices.isEmpty());
        body.addView(state, spaced(10));
        note(body, R.string.canvas_seed_state_tip, 0);
        note(body, R.string.canvas_seed_privacy, 12);

        SeedDialog dialog = dialog(context.getString(R.string.canvas_seed_generate), body,
                R.string.canvas_seed_generate, R.string.cancel);
        Button generate = dialog.primary();
        Runnable update = () -> {
            List<VideoPane> picked = choices.keySet().stream().filter(p -> choices.get(p).isChecked()).toList();
            int selected = picked.size();
            boolean anyLite = picked.stream().anyMatch(CanvasSeedDialogs::isLiteEligible);
            lite.setEnabled(anyLite);
            lite.setAlpha(anyLite ? 1f : .48f);
            if (!anyLite && lite.isChecked()) lite.setChecked(false);
            counter.setText(choices.isEmpty() ? context.getString(R.string.canvas_seed_none)
                    : context.getString(R.string.canvas_seed_selected, selected, choices.size()));
            all.setVisibility(choices.isEmpty() ? View.GONE : View.VISIBLE);
            all.setText(selected == choices.size() ? R.string.canvas_seed_clear : R.string.select_all);
            generate.setEnabled(selected > 0);
            generate.setAlpha(selected > 0 ? 1f : .42f);
        };
        choices.values().forEach(c -> c.setOnCheckedChangeListener((v, checked) -> update.run()));
        all.setOnClickListener(v -> {
            boolean select = choices.values().stream().anyMatch(c -> !c.isChecked());
            choices.values().forEach(c -> c.setChecked(select));
        });
        update.run();
        generate.setOnClickListener(v -> {
            List<VideoPane> selected = choices.keySet().stream().filter(p -> choices.get(p).isChecked()).toList();
            try {
                String seed = capture(selected, state.isChecked(), lite.isChecked()).encode();
                dialog.window().dismiss();
                showResult(seed, selected.size());
            } catch (IOException | IllegalArgumentException invalid) {
                toast(R.string.canvas_seed_encode_error);
            }
        });
    }

    private static boolean isLiteEligible(VideoPane pane) {
        return isLiteEligible(pane.getSource(), pane.isPendingSeedResolve());
    }

    private static boolean isLiteEligible(VideoSource source, boolean pendingResolve) {
        if (pendingResolve) {
            return CanvasSeed.isWebUrl(source.pageUrl);
        }
        return source.canRefreshFromPage()
                && CanvasSeed.isWebUrl(source.pageUrl)
                && VideoSniffer.detectMimeFromUrl(Uri.parse(source.pageUrl)) == null;
    }

    private static String trimSeedTitle(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() <= 64) return trimmed;
        return trimmed.substring(0, 64).trim();
    }

    private static String compactLiteHint(String streamUrl, String pageUrl) {
        String hint = RefreshMatch.extractMatchHint(streamUrl);
        if (hint == null || hint.isBlank()) return null;
        if (pageUrl != null && pageUrl.toLowerCase(java.util.Locale.ROOT)
                .contains(hint.toLowerCase(java.util.Locale.ROOT))) {
            return null;
        }
        return hint.length() <= 24 ? hint : hint.substring(hint.length() - 24);
    }

    private static Map<String, String> filterPageHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return Map.of();
        for (var entry : headers.entrySet()) {
            if ("User-Agent".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null && !CanvasSeed.isDefaultMobileUa(entry.getValue())) {
                return Map.of("User-Agent", entry.getValue());
            }
        }
        return Map.of();
    }

    private CanvasSeed capture(List<VideoPane> selected, boolean includeState, boolean liteMode) {
        float width = stage.getWidth(), height = stage.getHeight();
        Map<VideoPane, CanvasSeed.Playback> states = includeState ? tools.snapshot(selected) : Map.of();
        List<CanvasSeed.Window> windows = new ArrayList<>();
        for (VideoPane pane : selected) {
            VideoSource source = pane.getSource();
            boolean pendingResolve = pane.isPendingSeedResolve();
            if (!pendingResolve) {
                // The background cache can refresh a link while this pane plays from disk.
                VideoSource latest = PlaylistStore.get(context).findById(source.id);
                if (latest != null && latest.detectedAt > source.detectedAt) source = latest;
            }
            if (!pane.placed || source.sourceType != VideoSource.SourceType.WEB_SNIFFED)
                throw new IllegalArgumentException();
            CanvasSeed.Media media;
            if (pendingResolve) {
                media = new CanvasSeed.Media(null, null, source.mimeType,
                        source.pageUrl, pane.getSeedMatchHint(), filterPageHeaders(source.headers));
            } else if (liteMode && isLiteEligible(source, false)) {
                String hint = compactLiteHint(source.uri.toString(), source.pageUrl);
                media = new CanvasSeed.Media(null, null, source.mimeType,
                        source.pageUrl, hint, filterPageHeaders(source.headers));
            } else {
                media = new CanvasSeed.Media(source.uri.toString(), trimSeedTitle(source.title), source.mimeType,
                        source.pageUrl, null, source.headers);
            }
            windows.add(new CanvasSeed.Window(media, pane.x / width, pane.y / height, pane.width / width,
                    Math.min(1f, pane.height() / height), pane.aspectRatio, stage.indexOfChild(pane.view),
                    pane.getVideoTransform(), states.get(pane)));
        }
        return new CanvasSeed(windows);
    }

    private void showResult(String seed, int count) {
        LinearLayout body = column(context);
        TextView summary = text(context, 14, MUTED);
        summary.setText(context.getString(R.string.canvas_seed_summary, count, seed.length()));
        body.addView(summary);
        TextView preview = text(context, 13, ACCENT);
        preview.setText(seed.substring(0, Math.min(seed.length(), 160)));
        preview.setMaxLines(2);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        preview.setTypeface(Typeface.MONOSPACE);
        preview.setLineSpacing(dp(context, 2), 1);
        int pad = dp(context, 14);
        preview.setPadding(pad, pad, pad, pad);
        preview.setBackground(shape(context, ACCENT_SOFT, FIELD_RADIUS, 0));
        body.addView(preview, spaced(12));
        note(body, R.string.canvas_seed_privacy, 12);
        SeedDialog dialog = dialog(context.getString(R.string.canvas_seed_ready), body,
                R.string.canvas_seed_copy, R.string.canvas_seed_share);
        dialog.primary().setOnClickListener(v -> {
            try {
                ClipData clip = ClipData.newPlainText(context.getString(R.string.canvas_seed_ready), seed);
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(extras);
                context.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                toast(R.string.canvas_seed_copied);
                dialog.window().dismiss();
            } catch (RuntimeException unavailable) {
                toast(R.string.canvas_seed_copy_error);
            }
        });
        dialog.secondary().setOnClickListener(v -> {
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, seed);
            try {
                context.startActivity(Intent.createChooser(share, context.getString(R.string.canvas_seed_share)));
            } catch (RuntimeException unavailable) {
                toast(R.string.canvas_seed_share_error);
            }
        });
    }

    void showImport(int capacity, BiConsumer<CanvasSeed, Boolean> apply) {
        EditText input = new EditText(context);
        input.setHint(R.string.canvas_seed_paste);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setMinLines(4);
        input.setMaxLines(6);
        input.setTextSize(14);
        input.setTextColor(FOREGROUND);
        input.setHintTextColor(MUTED);
        input.setLineSpacing(dp(context, 2), 1);
        StateListDrawable field = new StateListDrawable();
        field.addState(new int[]{android.R.attr.state_focused}, shape(context, PANEL, FIELD_RADIUS, ACCENT));
        field.addState(new int[]{}, shape(context, SURFACE_SUBTLE, FIELD_RADIUS, BORDER));
        input.setBackground(field);
        int pad = dp(context, 14);
        input.setPadding(pad, pad, pad, pad);
        LinearLayout body = column(context);
        body.addView(input);
        TextView error = text(context, 13, 0xffb3261e);
        error.setVisibility(View.GONE);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(error, spaced(8));
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { error.setVisibility(View.GONE); }
        });
        SeedDialog dialog = dialog(context.getString(R.string.canvas_seed_import), body,
                R.string.canvas_seed_preview, R.string.canvas_seed_paste_action);
        dialog.secondary().setOnClickListener(v -> {
            input.requestFocus();
            input.selectAll();
            if (!input.onTextContextMenuItem(android.R.id.pasteAsPlainText)) toast(R.string.canvas_seed_no_clip);
        });
        dialog.primary().setOnClickListener(v -> {
            CanvasSeed seed;
            try {
                seed = CanvasSeed.decode(input.getText().toString());
                for (CanvasSeed.Window window : seed.windows()) {
                    CanvasSeed.Media media = window.source();
                    if (media.isPageOnly()) continue;
                    int type = Util.inferContentTypeForUriAndMimeType(Uri.parse(media.uri()), media.mimeType());
                    if (type != C.CONTENT_TYPE_DASH && type != C.CONTENT_TYPE_HLS && type != C.CONTENT_TYPE_OTHER) {
                        error.setText(R.string.canvas_seed_unsupported);
                        error.setVisibility(View.VISIBLE);
                        return;
                    }
                }
            } catch (DataFormatException | RuntimeException invalid) {
                error.setText(R.string.canvas_seed_invalid);
                error.setVisibility(View.VISIBLE);
                input.requestFocus();
                return;
            }
            dialog.window().dismiss();
            confirm(seed, capacity, apply);
        });
    }

    private void confirm(CanvasSeed seed, int capacity, BiConsumer<CanvasSeed, Boolean> apply) {
        int count = seed.windows().size();
        int current = panes.size();
        LinearLayout body = column(context);
        note(body, seed.hasPlayback() ? R.string.canvas_seed_includes_state : R.string.canvas_seed_layout_only, 0);
        if (seed.hasPageOnly()) note(body, R.string.canvas_seed_page_only_hint, 6);
        RadioGroup modes = new RadioGroup(context);
        RadioButton append = option(modes, R.string.canvas_seed_append);
        RadioButton replace = option(modes, R.string.canvas_seed_replace);
        append.setEnabled(current + count <= CanvasLimit.MAX);
        if (current > 0) body.addView(modes);
        TextView impact = text(context, 13, MUTED);
        impact.setLineSpacing(dp(context, 2), 1);
        body.addView(impact, spaced(8));
        modes.setOnCheckedChangeListener((group, id) -> {
            boolean keep = id == append.getId();
            List<String> info = new ArrayList<>();
            if (current > 0) info.add(keep ? context.getString(R.string.canvas_seed_append_hint)
                    : context.getString(R.string.canvas_seed_replace_hint, current));
            if (!append.isEnabled()) info.add(context.getString(R.string.canvas_seed_full, CanvasLimit.MAX));
            if (keep && tools.hasGroup() && seed.hasGroup()) info.add(context.getString(R.string.canvas_seed_group_hint));
            int needed = count + (keep ? current : 0);
            if (needed > capacity) info.add(context.getString(R.string.canvas_seed_limit, capacity, needed));
            impact.setText(String.join("\n", info));
            impact.setVisibility(info.isEmpty() ? View.GONE : View.VISIBLE);
        });
        modes.check(current > 0 && append.isEnabled() ? append.getId() : replace.getId());
        note(body, R.string.canvas_seed_trust, 12);
        LinearLayout videos = column(context);
        int inset = dp(context, 14);
        videos.setPadding(inset, 0, inset, 0);
        videos.setBackground(shape(context, SURFACE_SUBTLE, FIELD_RADIUS, 0));
        body.addView(videos, spaced(14));
        for (CanvasSeed.Window window : seed.windows()) {
            CanvasSeed.Media source = window.source();
            if (videos.getChildCount() > 0) {
                videos.addView(divider(context), new LinearLayout.LayoutParams(MATCH, dp(context, 1)));
            }
            TextView name = text(context, 15, FOREGROUND);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setText(source.title());
            videos.addView(name, spaced(10));
            TextView origin = text(context, 13, MUTED);
            if (source.isPageOnly()) {
                origin.setText(context.getString(R.string.canvas_seed_page_only_host, source.displayHost()));
            } else {
                String host = URI.create(source.uri()).getHost();
                String pageHost = source.pageUrl() == null ? null : URI.create(source.pageUrl()).getHost();
                origin.setText(pageHost == null || host.equalsIgnoreCase(pageHost) ? host
                        : context.getString(R.string.canvas_seed_hosts, host, pageHost));
            }
            origin.setPadding(0, dp(context, 2), 0, dp(context, 10));
            videos.addView(origin);
        }
        SeedDialog dialog = dialog(context.getString(R.string.canvas_seed_confirm, count), body,
                R.string.canvas_seed_import, R.string.cancel);
        dialog.primary().setOnClickListener(v -> {
            dialog.window().dismiss();
            if (current != panes.size()) {
                toast(R.string.canvas_seed_changed);
                confirm(seed, capacity, apply);
            } else apply.accept(seed, append.isChecked());
        });
    }

    private RadioButton option(RadioGroup modes, int title) {
        RadioButton button = new RadioButton(context);
        button.setId(View.generateViewId());
        button.setText(title);
        var indicator = button.getButtonDrawable();
        button.setButtonDrawable(null);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, indicator, null);
        styleChoice(button);
        RadioGroup.LayoutParams params = new RadioGroup.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(context, 8);
        modes.addView(button, params);
        return button;
    }

    private void styleChoice(CompoundButton choice) {
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_checked}, shape(context, ACCENT_SOFT, FIELD_RADIUS, 0));
        background.addState(new int[]{}, shape(context, SURFACE_SUBTLE, FIELD_RADIUS, 0));
        choice.setBackground(new RippleDrawable(ColorStateList.valueOf(0x162f6bff), background, null));
        choice.setTextSize(14);
        choice.setMinHeight(dp(context, 48));
        choice.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        choice.setCompoundDrawablePadding(dp(context, 10));
        int horizontal = dp(context, 14), vertical = dp(context, 10);
        choice.setPaddingRelative(horizontal, vertical, horizontal, vertical);
    }

    private void note(LinearLayout body, int message, int topMargin) {
        TextView text = text(context, 13, MUTED);
        text.setText(message);
        text.setLineSpacing(dp(context, 2), 1);
        body.addView(text, spaced(topMargin));
    }

    private LinearLayout.LayoutParams spaced(int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(context, top);
        return params;
    }

    private SeedDialog dialog(String title, LinearLayout body, int action, int alternate) {
        LinearLayout panel = column(context);
        int pad = dp(context, 20);
        panel.setPadding(pad, dp(context, 12), pad, pad);
        LinearLayout header = row(context);
        TextView heading = text(context, 20, FOREGROUND);
        heading.setText(title);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setAccessibilityHeading(true);
        header.setMinimumHeight(dp(context, 48));
        header.addView(heading, new LinearLayout.LayoutParams(0, WRAP, 1f));
        panel.addView(header);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(body);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(context, 12));
        LinearLayout.LayoutParams content = spaced(8);
        content.weight = 1;
        panel.addView(scroll, content);

        LinearLayout footer = row(context);
        Button secondary = button(context, alternate, false);
        Button primary = button(context, action, true);
        int height = dp(context, 48);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, height, 1f);
        left.setMarginEnd(dp(context, 10));
        footer.addView(secondary, left);
        footer.addView(primary, new LinearLayout.LayoutParams(0, height, 1.35f));
        panel.addView(footer, spaced(18));

        AlertDialog window = new AlertDialog.Builder(context).setView(panel).create();
        if (alternate == R.string.cancel) {
            secondary.setOnClickListener(v -> window.cancel());
        } else {
            ImageButton close = iconButton(context, Symbol.CLOSE, MUTED);
            close.setContentDescription(context.getString(R.string.overlay_close));
            close.setOnClickListener(v -> window.cancel());
            header.addView(close, new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)));
        }
        window.show();
        return new SeedDialog(window, primary, secondary);
    }

    private void toast(int message) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    }
}
