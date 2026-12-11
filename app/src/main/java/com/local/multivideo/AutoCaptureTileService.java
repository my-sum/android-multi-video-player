package com.local.multivideo;

import android.app.PendingIntent;
import android.content.Intent;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

public final class AutoCaptureTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        syncTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (!AutoCapturePrefs.isServiceConnected(this)) {
            Toast.makeText(getApplicationContext(), R.string.auto_capture_need_accessibility, Toast.LENGTH_LONG).show();
            Intent settingsIntent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pending = PendingIntent.getActivity(
                    this, 0, settingsIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pending);
            return;
        }
        boolean next = !AutoCapturePrefs.isEnabled(this);
        AutoCapturePrefs.setEnabled(this, next);
        Toast.makeText(getApplicationContext(),
                next ? R.string.auto_capture_enabled_toast : R.string.auto_capture_disabled_toast,
                Toast.LENGTH_SHORT).show();
        syncTileState();
    }

    private void syncTileState() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        boolean connected = AutoCapturePrefs.isServiceConnected(this);
        boolean enabled = connected && AutoCapturePrefs.isEnabled(this);
        tile.setLabel(getString(R.string.tile_auto_capture));
        if (!connected) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setSubtitle(getString(R.string.tile_subtitle_need_perm));
        } else if (enabled) {
            tile.setState(Tile.STATE_ACTIVE);
            int count = AutoCapturePrefs.getSessionCapturedCount();
            tile.setSubtitle(count > 0
                    ? getString(R.string.tile_subtitle_captured, count)
                    : getString(R.string.tile_subtitle_listening));
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setSubtitle(getString(R.string.tile_subtitle_off));
        }
        tile.updateTile();
    }
}
