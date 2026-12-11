package com.local.multivideo;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.service.quicksettings.TileService;

final class AutoCapturePrefs {
    private static final String PREFS = "auto_capture_prefs";
    private static final String KEY_ENABLED = "enabled";

    private static volatile boolean serviceBound;
    private static volatile int sessionCapturedCount;
    private static volatile long sessionGeneration;

    private AutoCapturePrefs() {}

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        boolean changed = isEnabled(context) != enabled;
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (enabled && changed) {
            sessionCapturedCount = 0;
            sessionGeneration++;
        }
        requestTileRefresh(context);
    }

    static boolean isServiceConnected(Context context) {
        if (serviceBound) {
            return true;
        }
        String enabledServices = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabledServices == null || enabledServices.isBlank()) {
            return false;
        }
        String target = new ComponentName(context, BrowserUrlAccessibilityService.class).flattenToString();
        String shortTarget = new ComponentName(context, BrowserUrlAccessibilityService.class).flattenToShortString();
        return enabledServices.contains(target) || enabledServices.contains(shortTarget);
    }

    static void setServiceBound(Context context, boolean bound) {
        serviceBound = bound;
        requestTileRefresh(context);
    }

    static int getSessionCapturedCount() {
        return sessionCapturedCount;
    }

    static long getSessionGeneration() {
        return sessionGeneration;
    }

    static void recordAutoCaptured(Context context) {
        sessionCapturedCount++;
        requestTileRefresh(context);
    }

    static void requestTileRefresh(Context context) {
        try {
            TileService.requestListeningState(
                    context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), AutoCaptureTileService.class));
        } catch (Exception ignored) {
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
