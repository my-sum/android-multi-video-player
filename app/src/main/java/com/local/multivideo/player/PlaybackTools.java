package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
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

    private static final String PREF_CUE_STEP_MS = "cue_step_ms";

    PlaybackTools(Context context, List<VideoPane> panes) {
        this.context = context;
        this.panes = panes;
        long savedStep = context.getSharedPreferences("display", 0)
                .getLong(PREF_CUE_STEP_MS, SyncCueAlignment.defaultStepMs());
        this.stepMs = savedStep > 0 ? savedStep : SyncCueAlignment.defaultStepMs();
    }

    private final Map<VideoPane, Long> group = new LinkedHashMap<>();
    private VideoPane master;
    private long lastCorrection;
    private final Map<VideoPane, PlaybackRange> loops = new LinkedHashMap<>();
    private final Map<VideoPane, Long> cues = new LinkedHashMap<>();
    private boolean groupManagedByCues;
    private long stepMs;
    private long lastStepMasterTargetMs = -1L;
    private long lastStepElapsedMs;
    private Runnable stateListener;

    void setStateListener(Runnable listener) {
        this.stateListener = listener;
    }

    private void notifyStateChanged() {
        if (stateListener != null) {
            stateListener.run();
        }
    }

    boolean hasCue(VideoPane pane) {
        return cues.containsKey(pane);
    }

    Long cueMs(VideoPane pane) {
        return cues.get(pane);
    }

    int cueCount() {
        return cues.size();
    }

    long stepMs() {
        return stepMs;
    }

    void setStepMs(long ms) {
        if (ms <= 0) return;
        stepMs = ms;
        context.getSharedPreferences("display", 0).edit().putLong(PREF_CUE_STEP_MS, ms).apply();
        notifyStateChanged();
    }

    void chooseStepGear() {
        long[] presets = SyncCueAlignment.STEP_PRESETS_MS;
        String[] labels = new String[presets.length];
        int current = SyncCueAlignment.DEFAULT_STEP_INDEX;
        for (int i = 0; i < presets.length; i++) {
            labels[i] = SyncCueAlignment.formatStepLabel(presets[i]);
            if (presets[i] == stepMs) {
                current = i;
            }
        }
        new AlertDialog.Builder(context)
                .setTitle(R.string.cue_step_gear_title)
                .setSingleChoiceItems(labels, current, (dialog, index) -> {
                    setStepMs(presets[index]);
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void toggleCue(VideoPane pane) {
        if (pane == null) return;
        if (hasCue(pane)) {
            clearCue(pane);
        } else {
            markCue(pane);
        }
    }

    boolean areAllLinkableMarked() {
        int linkable = 0;
        for (VideoPane pane : panes) {
            if (pane.canLink()) {
                linkable++;
                if (!cues.containsKey(pane)) {
                    return false;
                }
            }
        }
        return linkable > 0;
    }

    void toggleAllCues() {
        if (areAllLinkableMarked()) {
            clearAllCues();
        } else {
            markAllCues();
        }
    }

    void markCue(VideoPane pane) {
        if (pane == null || !panes.contains(pane) || !pane.canLink()) {
            Toast.makeText(context, R.string.cue_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        long pos = Math.max(0L, pane.positionMs());
        cues.put(pane, pos);
        lastStepMasterTargetMs = -1L;
        syncGroupFromCues();
        pane.updateCueState();
        notifyStateChanged();
        Toast.makeText(context,
                context.getString(R.string.cue_marked_toast, panes.indexOf(pane) + 1, formatCueTime(pos)),
                Toast.LENGTH_SHORT).show();
    }

    void markAllCues() {
        int marked = 0;
        for (VideoPane pane : panes) {
            if (pane.canLink()) {
                cues.put(pane, Math.max(0L, pane.positionMs()));
                pane.updateCueState();
                marked++;
            }
        }
        if (marked == 0) {
            Toast.makeText(context, R.string.cue_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        lastStepMasterTargetMs = -1L;
        syncGroupFromCues();
        notifyStateChanged();
        Toast.makeText(context, context.getString(R.string.cue_marked_all_toast, marked),
                Toast.LENGTH_SHORT).show();
    }

    void clearCue(VideoPane pane) {
        if (pane == null || cues.remove(pane) == null) {
            return;
        }
        lastStepMasterTargetMs = -1L;
        syncGroupFromCues();
        pane.updateCueState();
        notifyStateChanged();
        int index = panes.indexOf(pane);
        if (index >= 0) {
            Toast.makeText(context, context.getString(R.string.cue_cleared_one_toast, index + 1),
                    Toast.LENGTH_SHORT).show();
        }
    }

    void clearAllCues() {
        if (cues.isEmpty()) {
            return;
        }
        cues.clear();
        lastStepMasterTargetMs = -1L;
        if (groupManagedByCues) {
            group.clear();
            master = null;
            groupManagedByCues = false;
        }
        for (VideoPane p : panes) {
            p.updateCueState();
        }
        notifyStateChanged();
        Toast.makeText(context, R.string.cue_cleared_all_toast, Toast.LENGTH_SHORT).show();
    }

    void jumpToCues() {
        if (cues.isEmpty()) {
            return;
        }
        lastStepMasterTargetMs = -1L;
        syncGroupFromCues();
        for (Map.Entry<VideoPane, Long> entry : cues.entrySet()) {
            VideoPane p = entry.getKey();
            if (panes.contains(p) && p.canLink()) {
                p.seekToMs(entry.getValue());
            }
        }
        notifyStateChanged();
    }

    void stepBackAllCues() {
        if (cues.isEmpty()) {
            return;
        }
        Map<VideoPane, SyncCueAlignment.Track> validTracks = new LinkedHashMap<>();
        for (Map.Entry<VideoPane, Long> entry : cues.entrySet()) {
            VideoPane p = entry.getKey();
            if (panes.contains(p) && p.canLink()) {
                validTracks.put(p, new SyncCueAlignment.Track(entry.getValue(), p.durationMs()));
            }
        }
        if (validTracks.isEmpty()) {
            Toast.makeText(context, R.string.cue_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        if (validTracks.size() >= 2) {
            syncGroupFromCues();
        }
        VideoPane leader = (master != null && validTracks.containsKey(master))
                ? master
                : validTracks.keySet().iterator().next();
        long leaderCue = validTracks.get(leader).cueMs();
        long earliest = SyncCueAlignment.earliestMasterMs(leaderCue, validTracks.values());
        long now = android.os.SystemClock.elapsedRealtime();

        long baseMasterMs;
        if (lastStepMasterTargetMs >= 0L && (!leader.advancing() || now - lastStepElapsedMs < 600L)) {
            baseMasterMs = lastStepMasterTargetMs;
        } else if (validTracks.size() >= 2 && !areTracksAligned(leader, leaderCue, validTracks)) {
            // First step after marking out-of-sync panes snaps everyone relative to their marked cues.
            baseMasterMs = leaderCue;
        } else {
            baseMasterMs = Math.max(0L, leader.positionMs());
        }

        SyncCueAlignment.StepResult step = SyncCueAlignment.stepBack(baseMasterMs, earliest, stepMs);
        long targetMaster = step.masterTargetMs();
        for (Map.Entry<VideoPane, SyncCueAlignment.Track> entry : validTracks.entrySet()) {
            VideoPane p = entry.getKey();
            long offset = entry.getValue().cueMs() - leaderCue;
            p.seekToMs(targetMaster + offset);
        }
        lastStepMasterTargetMs = targetMaster;
        lastStepElapsedMs = now;
        notifyStateChanged();
        if (step.hitLimit()) {
            Toast.makeText(context, R.string.cue_step_limit_toast, Toast.LENGTH_SHORT).show();
        }
    }

    private static boolean areTracksAligned(VideoPane leader, long leaderCue,
                                            Map<VideoPane, SyncCueAlignment.Track> tracks) {
        long leaderPos = Math.max(0L, leader.positionMs());
        for (Map.Entry<VideoPane, SyncCueAlignment.Track> entry : tracks.entrySet()) {
            VideoPane p = entry.getKey();
            if (p == leader) continue;
            long expected = leaderPos + (entry.getValue().cueMs() - leaderCue);
            if (Math.abs(p.positionMs() - expected) > 500L) {
                return false;
            }
        }
        return true;
    }

    private void syncGroupFromCues() {
        Map<VideoPane, SyncCueAlignment.Track> valid = new LinkedHashMap<>();
        for (Map.Entry<VideoPane, Long> entry : cues.entrySet()) {
            VideoPane p = entry.getKey();
            if (panes.contains(p) && p.canLink()) {
                valid.put(p, new SyncCueAlignment.Track(entry.getValue(), p.durationMs()));
            }
        }
        if (valid.size() < 2) {
            if (groupManagedByCues) {
                group.clear();
                master = null;
                groupManagedByCues = false;
            }
            return;
        }
        VideoPane leader = (master != null && valid.containsKey(master))
                ? master
                : valid.keySet().iterator().next();
        Map<VideoPane, Long> offsets = SyncCueAlignment.buildOffsets(leader, valid);
        if (!sharedRange(leader, offsets).playable()) {
            return;
        }
        group.clear();
        offsets.keySet().forEach(loops::remove);
        group.putAll(offsets);
        master = leader;
        groupManagedByCues = true;
        for (VideoPane p : offsets.keySet()) {
            p.setSpeed(leader.speed());
        }
    }

    Long remainingToCueMs() {
        if (cues.isEmpty()) {
            return null;
        }
        VideoPane leader = (master != null && cues.containsKey(master) && panes.contains(master))
                ? master
                : null;
        if (leader == null) {
            for (VideoPane p : cues.keySet()) {
                if (panes.contains(p)) {
                    leader = p;
                    break;
                }
            }
        }
        if (leader == null) {
            return null;
        }
        long leaderCue = cues.get(leader);
        long now = android.os.SystemClock.elapsedRealtime();
        long current = (lastStepMasterTargetMs >= 0L && (!leader.advancing() || now - lastStepElapsedMs < 600L))
                ? lastStepMasterTargetMs
                : Math.max(0L, leader.positionMs());
        return leaderCue - current;
    }

    static String formatCueTime(long ms) {
        long clamped = Math.max(0L, ms);
        long tenths = (clamped % 1000L) / 100L;
        long totalSec = clamped / 1000L;
        long hours = totalSec / 3600L;
        long mins = (totalSec / 60L) % 60L;
        long secs = totalSec % 60L;
        if (hours > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d.%d", hours, mins, secs, tenths);
        }
        return String.format(java.util.Locale.US, "%02d:%02d.%d", mins, secs, tenths);
    }

    boolean hasGroup() {
        return master != null;
    }

    Map<VideoPane, CanvasSeed.Playback> snapshot(List<VideoPane> selected) {
        List<VideoPane> linked = selected.stream().filter(group::containsKey).toList();
        // A partial export may omit the original leader. Keep the relative offsets.
        VideoPane leader = linked.size() < 2 ? null : linked.contains(master) ? master : linked.get(0);
        Map<VideoPane, CanvasSeed.Playback> result = new LinkedHashMap<>();
        for (VideoPane pane : selected) {
            Long offset = leader != null && group.containsKey(pane) ? group.get(pane) - group.get(leader) : null;
            result.put(pane, new CanvasSeed.Playback(pane.hasEnded() ? 0 : Math.max(0, pane.positionMs()),
                    pane.isAudible(), pane.volumePercent(), pane.speed(), loops.get(pane), offset, pane == leader));
        }
        return result;
    }

    void restoreSeed(CanvasSeed seed, List<VideoPane> imported) {
        if (!seed.hasPlayback()) return;
        boolean restoreGroup = !hasGroup();
        for (int i = 0; i < imported.size(); i++) {
            VideoPane pane = imported.get(i);
            CanvasSeed.Playback state = seed.windows().get(i).playback();
            pane.setSpeed(state.speed());
            if (state.loop() != null) loops.put(pane, state.loop());
            if (restoreGroup && state.offset() != null) {
                group.put(pane, state.offset());
                if (state.leader()) master = pane;
            }
        }
    }

    private void editLoop(VideoPane pane) {
        if (!pane.canLink()) {
            Toast.makeText(context, R.string.loop_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout body = column(context);
        int pad = dp(context, 18);
        body.setPadding(pad, pad, pad, pad);
        PlaybackRange saved = loops.get(pane);
        long position = pane.positionMs();
        long a = saved == null ? position : saved.start();
        long b = saved == null ? Math.min(a + 10000, pane.durationMs()) : saved.end();
        EditText start = loopInput(body, R.string.loop_from, a);
        EditText end = loopInput(body, R.string.loop_to, b);
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle(R.string.loop_ab).setView(body)
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.loop_off, (d, w) -> targets(pane).forEach(loops::remove))
                .setPositiveButton(R.string.confirm, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            long from = Math.round(android.text.TextUtils.isEmpty(start.getText()) ? 0 : seconds(start) * 1000);
            long to = Math.round(seconds(end) * 1000);
            Map<VideoPane, PlaybackRange> requested = new LinkedHashMap<>();
            for (VideoPane p : targets(pane)) {
                long offset = group.getOrDefault(p, 0L) - group.getOrDefault(pane, 0L);
                if (!PlaybackRange.master(p.durationMs()).acceptsLoop(from + offset, to + offset)) {
                    end.setError(context.getString(R.string.loop_invalid));
                    return;
                }
                requested.put(p, new PlaybackRange(from + offset, to + offset));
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
        cues.remove(pane);
        lastStepMasterTargetMs = -1L;
        unlink(pane);
        syncGroupFromCues();
        pane.setSpeed(1f);
        pane.updateCueState();
        notifyStateChanged();
    }

    private void unlink(VideoPane pane) {
        group.remove(pane);
        if (master == pane || group.size() < 2) {
            group.clear();
            master = null;
            groupManagedByCues = false;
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
        lastStepMasterTargetMs = -1L;
        long base = target - group.getOrDefault(pane, 0L);
        if (group.containsKey(pane)) {
            PlaybackRange range = sharedRange(master, group);
            if (range.playable()) base = range.seek(base);
        }
        for (VideoPane other : targets(pane)) {
            other.seekToMs(base + group.getOrDefault(other, 0L));
        }
    }

    void play(VideoPane pane, boolean playing) {
        lastStepMasterTargetMs = -1L;
        if (playing && group.containsKey(pane)) {
            PlaybackRange range = sharedRange(master, group);
            if (range.playable()) seek(master, master.hasEnded() ? range.start() : range.resume(master.positionMs()));
        }
        for (VideoPane other : targets(pane)) other.setPlaying(playing);
    }

    void tick() {
        for (Map.Entry<VideoPane, PlaybackRange> entry : loops.entrySet()) {
            VideoPane p = entry.getKey();
            if (group.containsKey(p) && p != master) continue;
            PlaybackRange segment = entry.getValue();
            if (p.canLink() && segment.end() <= p.durationMs()
                    && (p.advancing() || p.hasEnded()) && p.positionMs() >= segment.end()) {
                seek(p, segment.start());
                for (VideoPane linked : targets(p)) linked.setPlaying(true);
            }
        }
        if (master == null) return;
        // Imported players prepare asynchronously. A missing duration is not the end of the group.
        if (group.keySet().stream().anyMatch(p -> !p.canLink())) return;
        PlaybackRange range = sharedRange(master, group);
        if (!range.playable()) {
            group.clear();
            master = null;
            return;
        }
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
                    groupManagedByCues = false;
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
        boolean cuesChanged = cues.keySet().retainAll(panes);
        for (VideoPane member : List.copyOf(group.keySet())) {
            if (!panes.contains(member)) unlink(member);
        }
        if (cuesChanged) {
            lastStepMasterTargetMs = -1L;
            syncGroupFromCues();
            notifyStateChanged();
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

    private String transformSummary(VideoTransform transform) {
        if (transform == null || transform.isDefault()) {
            return "";
        }
        List<String> parts = new ArrayList<>(3);
        if (transform.scaleMode() == VideoTransform.ScaleMode.FIT) {
            parts.add(context.getString(R.string.pt_scale_fit));
        } else if (transform.scaleMode() == VideoTransform.ScaleMode.ZOOM) {
            parts.add(context.getString(R.string.pt_scale_zoom));
        }
        if (transform.rotationDegrees() != 0) {
            parts.add(transform.rotationDegrees() + "°");
        }
        if (transform.mirrored()) {
            parts.add(context.getString(R.string.pt_mirror_short));
        }
        return String.join(" · ", parts);
    }

    private void styleOptionPill(Button btn, boolean active) {
        btn.setTextColor(active ? ON_ACCENT : FOREGROUND);
        int fill = active ? ACCENT : SURFACE_SUBTLE;
        btn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(active ? 0x26000000 : 0x16000000),
                shape(context, fill, 18, active ? 0 : BORDER),
                null));
    }

    private void showTransformDialog(VideoPane pane) {
        LinearLayout body = column(context);
        int pad = dp(context, 16);
        body.setPadding(pad, dp(context, 12), pad, dp(context, 12));

        TextView statusView = text(context, 12, SECONDARY);
        statusView.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
        statusView.setBackground(shape(context, SURFACE_SUBTLE, 10, BORDER));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-1, -2);
        statusLp.bottomMargin = dp(context, 12);
        body.addView(statusView, statusLp);

        TextView scaleLabel = text(context, 12, SECONDARY);
        scaleLabel.setText(R.string.pt_scale_mode);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(-1, -2);
        labelLp.bottomMargin = dp(context, 6);
        body.addView(scaleLabel, labelLp);

        LinearLayout modeRow = row(context);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        Button fitBtn = button(context, R.string.pt_scale_fit, false);
        Button zoomBtn = button(context, R.string.pt_scale_zoom, false);
        Button fillBtn = button(context, R.string.pt_scale_fill, false);
        int pillH = dp(context, 38);
        LinearLayout.LayoutParams fitLp = new LinearLayout.LayoutParams(0, pillH, 1f);
        fitLp.setMarginEnd(dp(context, 6));
        LinearLayout.LayoutParams zoomLp = new LinearLayout.LayoutParams(0, pillH, 1f);
        zoomLp.setMarginEnd(dp(context, 6));
        LinearLayout.LayoutParams fillLp = new LinearLayout.LayoutParams(0, pillH, 1f);
        modeRow.addView(fitBtn, fitLp);
        modeRow.addView(zoomBtn, zoomLp);
        modeRow.addView(fillBtn, fillLp);
        body.addView(modeRow, new LinearLayout.LayoutParams(-1, -2));

        View div1 = divider(context);
        LinearLayout.LayoutParams div1Lp = new LinearLayout.LayoutParams(-1, dp(context, 1));
        div1Lp.topMargin = dp(context, 12);
        div1Lp.bottomMargin = dp(context, 12);
        body.addView(div1, div1Lp);

        Button rotateBtn = button(context, R.string.pt_rotate_90, false);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(-1, dp(context, 40));
        actionLp.bottomMargin = dp(context, 8);
        body.addView(rotateBtn, actionLp);

        Button mirrorBtn = button(context, R.string.pt_mirror_off, false);
        LinearLayout.LayoutParams mirrorLp = new LinearLayout.LayoutParams(-1, dp(context, 40));
        mirrorLp.bottomMargin = dp(context, 8);
        body.addView(mirrorBtn, mirrorLp);

        Button resetBtn = button(context, R.string.pt_transform_reset, false);
        body.addView(resetBtn, new LinearLayout.LayoutParams(-1, dp(context, 40)));

        Runnable refresh = () -> {
            VideoTransform t = pane.getVideoTransform();
            boolean isDefault = t.isDefault();
            statusView.setText(isDefault
                    ? context.getString(R.string.pt_transform_state_default)
                    : context.getString(R.string.pt_transform_state_active, transformSummary(t)));
            statusView.setTextColor(isDefault ? SECONDARY : ACCENT);
            statusView.setBackground(shape(context, isDefault ? SURFACE_SUBTLE : ACCENT_SOFT, 10, BORDER));

            styleOptionPill(fitBtn, t.scaleMode() == VideoTransform.ScaleMode.FIT);
            styleOptionPill(zoomBtn, t.scaleMode() == VideoTransform.ScaleMode.ZOOM);
            styleOptionPill(fillBtn, t.scaleMode() == VideoTransform.ScaleMode.FILL);

            rotateBtn.setText(context.getString(R.string.pt_rotate_90, t.rotationDegrees()));
            styleOptionPill(rotateBtn, t.rotationDegrees() != 0);

            mirrorBtn.setText(t.mirrored() ? R.string.pt_mirror_on : R.string.pt_mirror_off);
            styleOptionPill(mirrorBtn, t.mirrored());

            resetBtn.setEnabled(!isDefault);
            resetBtn.setAlpha(isDefault ? 0.45f : 1f);
        };

        fitBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.setScaleMode(VideoTransform.ScaleMode.FIT);
            refresh.run();
        });
        zoomBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.setScaleMode(VideoTransform.ScaleMode.ZOOM);
            refresh.run();
        });
        fillBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.setScaleMode(VideoTransform.ScaleMode.FILL);
            refresh.run();
        });
        rotateBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.rotateClockwise90();
            refresh.run();
        });
        mirrorBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.toggleMirrored();
            refresh.run();
        });
        resetBtn.setOnClickListener(v -> {
            if (!panes.contains(pane)) return;
            pane.resetVideoTransform();
            refresh.run();
            Toast.makeText(context, R.string.pt_transform_reset_done, Toast.LENGTH_SHORT).show();
        });

        refresh.run();

        new AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.pt_transform) + " · " + name(pane))
                .setView(body)
                .setNegativeButton(R.string.overlay_close, null)
                .show();
    }

    private void showMenu(VideoPane pane) {
        String action = context.getString(isSolo(pane) ? R.string.pt_unsolo : R.string.pt_solo);
        String summary = transformSummary(pane.getVideoTransform());
        String transformLabel = summary.isEmpty()
                ? context.getString(R.string.pt_transform)
                : context.getString(R.string.pt_transform_summary, summary);
        Long savedCue = cues.get(pane);
        String cueLabel = savedCue == null
                ? context.getString(R.string.cue_mark_action)
                : context.getString(R.string.cue_update_action, formatCueTime(savedCue));
        List<String> items = new ArrayList<>();
        items.add(cueLabel);
        if (savedCue != null) {
            items.add(context.getString(R.string.cue_clear_one));
        }
        items.add(action);
        items.add(transformLabel);
        items.add(context.getString(swipeEnabled() ? R.string.disable_swipe : R.string.enable_swipe));
        items.add(context.getString(R.string.play_speed) + " · " + pane.speed() + "×");
        items.add(context.getString(group.containsKey(pane) ? R.string.sync_edit : R.string.sync_link));
        items.add(context.getString(loops.containsKey(pane) ? R.string.loop_active : R.string.loop_ab));
        items.add(context.getString(R.string.related_videos));
        final int offset = savedCue != null ? 2 : 1;
        new AlertDialog.Builder(context)
                .setTitle(name(pane))
                .setItems(items.toArray(new String[0]), (d, i) -> {
                    if (i == 0) markCue(pane);
                    else if (savedCue != null && i == 1) clearCue(pane);
                    else if (i == offset) toggleSolo(pane);
                    else if (i == offset + 1) showTransformDialog(pane);
                    else if (i == offset + 2) toggleSwipe();
                    else if (i == offset + 3) chooseSpeed(pane);
                    else if (i == offset + 4) configureGroup(pane);
                    else if (i == offset + 5) editLoop(pane);
                    else com.local.multivideo.discovery.DiscoverySuggestions.show(context, pane.getSource());
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
