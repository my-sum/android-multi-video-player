package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.text.InputType;
import java.util.LinkedHashMap;
import java.util.Map;
import static com.local.multivideo.core.PlayerTheme.*;

import androidx.media3.common.util.UnstableApi;

import com.local.multivideo.R;

import java.util.ArrayList;
import java.util.List;

/** Canvas-scoped actions. The host owns the live list and releases the players. */
@UnstableApi
final class PlaybackTools {
    private final Context context;
    private final List<VideoPane> panes;
    private VideoPane solo;

    boolean swipeEnabled() {
        return context.getSharedPreferences("display", 0).getBoolean("swipe_video", false);
    }

    private void toggleSwipe() {
        boolean enable = !swipeEnabled();
        context.getSharedPreferences("display", 0).edit().putBoolean("swipe_video", enable).apply();
        Toast.makeText(context, enable ? R.string.swipe_help : R.string.swipe_off, Toast.LENGTH_LONG).show();
    }

    PlaybackTools(Context context, List<VideoPane> panes) {
        this.context = context;
        this.panes = panes;
    }

    private final Map<VideoPane, Long> group = new LinkedHashMap<>();
    private VideoPane master;
    private long lastCorrection;
    private record Loop(long start, long end) {}
    private final Map<VideoPane, Loop> loops = new LinkedHashMap<>();

    private void editLoop(VideoPane pane) {
        if (!pane.canLink()) {
            Toast.makeText(context, R.string.loop_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout body = column(context);
        int pad = dp(context, 18);
        body.setPadding(pad, pad, pad, pad);
        Loop saved = loops.get(pane);
        long position = pane.positionMs();
        long a = saved == null ? position : saved.start;
        long b = saved == null ? Math.min(a + 10000, pane.durationMs()) : saved.end;
        EditText start = loopInput(body, R.string.loop_from, a);
        EditText end = loopInput(body, R.string.loop_to, b);
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle(R.string.loop_ab).setView(body)
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.loop_off, (d, w) -> targets(pane).forEach(loops::remove))
                .setPositiveButton(R.string.confirm, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            long from = Math.round(android.text.TextUtils.isEmpty(start.getText()) ? 0 : seconds(start) * 1000);
            long to = Math.round(seconds(end) * 1000);
            Map<VideoPane, Loop> requested = new LinkedHashMap<>();
            for (VideoPane p : targets(pane)) {
                long offset = group.getOrDefault(p, 0L) - group.getOrDefault(pane, 0L);
                if (!PlaybackRange.master(p.durationMs()).acceptsLoop(from + offset, to + offset)) {
                    end.setError(context.getString(R.string.loop_invalid));
                    return;
                }
                requested.put(p, new Loop(from + offset, to + offset));
            }
            loops.putAll(requested);
            seek(pane, from);
            play(pane, true);
            dialog.dismiss();
        });
    }

    private double seconds(EditText input) {
        try { return Double.parseDouble(input.getText().toString().replace(',', '.')); }
        catch (NumberFormatException e) { return -1; }
    }

    private EditText loopInput(LinearLayout body, int title, long value) {
        var label = text(context, 14, FOREGROUND);
        label.setText(title);
        body.addView(label);
        EditText edit = new EditText(context);
        edit.setSingleLine();
        edit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        edit.setText(String.valueOf(value / 1000d));
        body.addView(edit);
        return edit;
    }

    private List<VideoPane> targets(VideoPane pane) {
        return group.containsKey(pane) ? List.copyOf(group.keySet()) : List.of(pane);
    }

    void onReplacing(VideoPane pane) {
        loops.remove(pane);
        unlink(pane);
        pane.setSpeed(1f);
    }

    private void unlink(VideoPane pane) {
        group.remove(pane);
        if (master == pane || group.size() < 2) {
            group.clear();
            master = null;
        }
    }

    private static PlaybackRange sharedRange(VideoPane leader, Map<VideoPane, Long> offsets) {
        PlaybackRange range = PlaybackRange.master(leader.durationMs());
        for (var entry : offsets.entrySet()) {
            range = range.intersect(entry.getKey().durationMs(), entry.getValue());
        }
        return range;
    }

    void seek(VideoPane pane, long target) {
        long base = target - group.getOrDefault(pane, 0L);
        if (group.containsKey(pane)) base = sharedRange(master, group).seek(base);
        for (VideoPane other : targets(pane)) {
            other.seekToMs(base + group.getOrDefault(other, 0L));
        }
    }

    void play(VideoPane pane, boolean playing) {
        if (playing && group.containsKey(pane)) {
            PlaybackRange range = sharedRange(master, group);
            seek(master, master.hasEnded() ? range.start() : range.resume(master.positionMs()));
        }
        for (VideoPane other : targets(pane)) other.setPlaying(playing);
    }

    void tick() {
        for (Map.Entry<VideoPane, Loop> entry : loops.entrySet()) {
            VideoPane p = entry.getKey();
            if (group.containsKey(p) && p != master) continue;
            Loop segment = entry.getValue();
            if ((p.advancing() || p.hasEnded()) && p.positionMs() >= segment.end) {
                seek(p, segment.start);
                for (VideoPane linked : targets(p)) linked.setPlaying(true);
            }
        }
        if (master == null) return;
        PlaybackRange range = sharedRange(master, group);
        if (!loops.containsKey(master) && (master.hasEnded() || master.positionMs() >= range.end())) {
            if (group.keySet().stream().anyMatch(VideoPane::isPlayRequested)) {
                play(master, false);
                seek(master, range.end());
            }
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!master.advancing() || now - lastCorrection < 1200) return;
        lastCorrection = now;
        for (VideoPane other : group.keySet()) {
            if (other == master || !other.advancing()) continue;
            long target = Math.max(0L, Math.min(other.durationMs(), master.positionMs() + group.get(other)));
            if (Math.abs(other.positionMs() - target) > 320) other.seekToMs(target);
        }
    }

    private void configureGroup(VideoPane leader) {
        if (!leader.canLink()) {
            Toast.makeText(context, R.string.sync_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout body = column(context);
        int pad = dp(context, 18);
        body.setPadding(pad, pad, pad, pad);
        var help = text(context, 14, SECONDARY);
        help.setText(R.string.sync_hint);
        body.addView(help);
        Map<VideoPane, CheckBox> checks = new LinkedHashMap<>();
        Map<VideoPane, EditText> offsets = new LinkedHashMap<>();
        for (VideoPane p : panes) {
            if (p == leader) continue;
            LinearLayout line = row(context);
            CheckBox use = new CheckBox(context);
            use.setText(name(p));
            use.setMaxLines(2);
            use.setEnabled(p.canLink());
            use.setChecked(p.canLink() && (master == null || group.containsKey(p)));
            checks.put(p, use);
            line.addView(use, new LinearLayout.LayoutParams(0, -2, 1f));
            EditText offset = new EditText(context);
            offset.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
            offset.setSingleLine();
            offset.setHint(R.string.offset_ms);
            offset.setEnabled(p.canLink());
            offset.setText(String.valueOf(group.getOrDefault(p, 0L) - group.getOrDefault(leader, 0L)));
            offsets.put(p, offset);
            line.addView(offset, new LinearLayout.LayoutParams(dp(context, 95), -2));
            body.addView(line);
        }
        ScrollView scroll = new ScrollView(context);
        scroll.addView(body);
        new AlertDialog.Builder(context).setTitle(context.getString(R.string.sync_master, name(leader)))
                .setView(scroll).setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.sync_off, (d, w) -> { group.clear(); master = null; })
                .setPositiveButton(R.string.confirm, (d, w) -> {
                    if (!panes.contains(leader) || !leader.canLink()) return;
                    Map<VideoPane, Long> selected = new LinkedHashMap<>();
                    selected.put(leader, 0L);
                    for (VideoPane p : checks.keySet()) {
                        if (!panes.contains(p) || !checks.get(p).isChecked() || !p.canLink()) continue;
                        try {
                            String raw = offsets.get(p).getText().toString().trim();
                            long delta = raw.isBlank() ? 0 : Integer.parseInt(raw);
                            if (delta >= p.durationMs() || delta <= -leader.durationMs()) throw new NumberFormatException();
                            selected.put(p, delta);
                        } catch (NumberFormatException ex) {
                            Toast.makeText(context, R.string.offset_invalid, Toast.LENGTH_SHORT).show();
                            return;
                        }
                    }
                    if (selected.size() < 2) {
                        Toast.makeText(context, R.string.sync_unavailable, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!sharedRange(leader, selected).playable()) {
                        Toast.makeText(context, R.string.offset_invalid, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    group.clear();
                    selected.keySet().forEach(loops::remove);
                    group.putAll(selected);
                    master = leader;
                    for (VideoPane p : selected.keySet()) p.setSpeed(leader.speed());
                    boolean playing = leader.isPlayRequested();
                    if (!playing) seek(leader, leader.positionMs());
                    play(leader, playing);
                    Toast.makeText(context, R.string.sync_ready, Toast.LENGTH_SHORT).show();
                }).show();
    }

    private void chooseSpeed(VideoPane pane) {
        float[] rates = {.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f};
        String[] labels = new String[rates.length];
        int current = 2;
        for (int i = 0; i < rates.length; i++) {
            labels[i] = rates[i] + "×";
            if (rates[i] == pane.speed()) current = i;
        }
        new AlertDialog.Builder(context).setTitle(R.string.play_speed)
                .setSingleChoiceItems(labels, current, (dialog, index) -> {
                    for (VideoPane p : targets(pane)) p.setSpeed(rates[index]);
                    dialog.dismiss();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    void setAllPlaying(boolean playing) {
        if (master != null) play(master, playing);
        for (VideoPane pane : panes) {
            if (!group.containsKey(pane)) pane.setPlaying(playing);
        }
    }

    void onPanesChanged() {
        loops.keySet().retainAll(panes);
        for (VideoPane member : List.copyOf(group.keySet())) {
            if (!panes.contains(member)) unlink(member);
        }
        if (solo != null && !panes.contains(solo)) {
            clearSolo();
        }
    }

    boolean isSolo(VideoPane pane) {
        return solo == pane;
    }

    void attach(VideoPane pane) {
        pane.setSoloOverride(solo == null ? null : solo == pane);
    }

    void toggleSolo(VideoPane pane) {
        if (!panes.contains(pane)) {
            return;
        }
        if (solo == pane) {
            clearSolo();
            Toast.makeText(context, R.string.pt_solo_restored, Toast.LENGTH_SHORT).show();
        } else {
            solo = pane;
            for (VideoPane other : panes) {
                if (other != pane) {
                    other.setSoloOverride(false);
                }
            }
            pane.setSoloOverride(true);
            Toast.makeText(context, context.getString(R.string.pt_solo_selected, panes.indexOf(pane) + 1),
                    Toast.LENGTH_SHORT).show();
        }
    }

    void clearSolo() {
        if (solo != null) {
            solo = null;
            for (VideoPane pane : panes) {
                pane.setSoloOverride(null);
            }
        }
    }

    private String name(VideoPane pane) {
        return context.getString(R.string.pt_pane_name, panes.indexOf(pane) + 1, pane.getSource().selectionLabel());
    }

    void show(VideoPane pane) {
        if (panes.isEmpty()) {
            Toast.makeText(context, R.string.pt_empty, Toast.LENGTH_SHORT).show();
        } else if (panes.contains(pane)) {
            showMenu(pane);
        } else if (panes.size() == 1) {
            showMenu(panes.get(0));
        } else {
            List<VideoPane> snapshot = new ArrayList<>(panes);
            String[] names = snapshot.stream().map(this::name).toArray(String[]::new);
            new AlertDialog.Builder(context)
                    .setTitle(R.string.pt_tools)
                    .setItems(names, (dialog, index) -> {
                        VideoPane target = snapshot.get(index);
                        if (panes.contains(target)) {
                            showMenu(target);
                        }
                    })
                    .setNegativeButton(R.string.cancel, null)
                    .show();
        }
    }

    private void showMenu(VideoPane pane) {
        String action = context.getString(isSolo(pane) ? R.string.pt_unsolo : R.string.pt_solo);
        new AlertDialog.Builder(context)
                .setTitle(name(pane))
                .setItems(new String[]{action, context.getString(swipeEnabled()
                        ? R.string.disable_swipe : R.string.enable_swipe),
                        context.getString(R.string.play_speed) + " · " + pane.speed() + "×",
                        context.getString(group.containsKey(pane) ? R.string.sync_edit : R.string.sync_link),
                        context.getString(loops.containsKey(pane) ? R.string.loop_active : R.string.loop_ab),
                        context.getString(R.string.related_videos)}, (d, i) -> {
                    if (i == 0) toggleSolo(pane);
                    else if (i == 1) toggleSwipe();
                    else if (i == 2) chooseSpeed(pane);
                    else if (i == 3) configureGroup(pane);
                    else if (i == 4) editLoop(pane);
                    else com.local.multivideo.discovery.DiscoverySuggestions.show(context, pane.getSource());
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
