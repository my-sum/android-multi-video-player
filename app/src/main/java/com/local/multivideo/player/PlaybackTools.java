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

    private List<VideoPane> targets(VideoPane pane) {
        return group.containsKey(pane) ? List.copyOf(group.keySet()) : List.of(pane);
    }

    void onReplacing(VideoPane pane) {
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

    void seek(VideoPane pane, long target) {
        long base = target - group.getOrDefault(pane, 0L);
        for (VideoPane other : targets(pane)) {
            other.seekToMs(base + group.getOrDefault(other, 0L));
        }
    }

    void play(VideoPane pane, boolean playing) {
        if (playing && group.containsKey(pane)) {
            seek(master, master.hasEnded() ? 0 : master.positionMs());
        }
        for (VideoPane other : targets(pane)) other.setPlaying(playing);
    }

    void tick() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (master == null || !master.advancing() || now - lastCorrection < 1200) return;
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
                    group.clear();
                    group.putAll(selected);
                    master = leader;
                    for (VideoPane p : selected.keySet()) p.setSpeed(leader.speed());
                    seek(leader, leader.positionMs());
                    play(leader, leader.isPlayRequested());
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
        if (playing && master != null) seek(master, master.hasEnded() ? 0 : master.positionMs());
        for (VideoPane pane : panes) {
            pane.setPlaying(playing);
        }
    }

    void onPanesChanged() {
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
        return context.getString(R.string.pt_pane_name, panes.indexOf(pane) + 1, pane.getTitle());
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
                        context.getString(group.containsKey(pane) ? R.string.sync_edit : R.string.sync_link)}, (d, i) -> {
                    if (i == 0) toggleSolo(pane);
                    else if (i == 1) toggleSwipe();
                    else if (i == 2) chooseSpeed(pane);
                    else if (i == 3) configureGroup(pane);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
