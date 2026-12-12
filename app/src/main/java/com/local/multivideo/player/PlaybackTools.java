package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.widget.Toast;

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

    PlaybackTools(Context context, List<VideoPane> panes) {
        this.context = context;
        this.panes = panes;
    }

    void setAllPlaying(boolean playing) {
        for (VideoPane pane : panes) {
            pane.setPlaying(playing);
        }
    }

    void onPanesChanged() {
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
                .setItems(new String[]{action}, (d, i) -> toggleSolo(pane))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }
}
