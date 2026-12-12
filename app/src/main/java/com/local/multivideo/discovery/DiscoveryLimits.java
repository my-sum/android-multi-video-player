package com.local.multivideo.discovery;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.local.multivideo.R;
import static com.local.multivideo.core.PlayerTheme.*;

final class DiscoveryLimits {
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("discovery_limits", 0); }

    static boolean allowed(Context c) {
        return !prefs(c).getBoolean("paused", false) && resourcesAvailable(c);
    }

    static boolean resourcesAvailable(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean("wifi", false)) {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            NetworkCapabilities network = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (network == null || !network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
        }
        BatteryManager battery = c.getSystemService(BatteryManager.class);
        if (p.getBoolean("battery", true) && battery != null && !battery.isCharging()) {
            int level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            if (level >= 0 && level < 20) return false;
        }
        return true;
    }

    static void show(Context c) {
        SharedPreferences prefs = prefs(c);
        LinearLayout panel = column(c);
        int padding = dp(c,18);
        panel.setPadding(padding,padding,padding,padding);
        CheckBox wifi = new CheckBox(c);
        wifi.setText(R.string.discovery_wifi);
        wifi.setChecked(prefs.getBoolean("wifi",false));
        panel.addView(wifi);
        CheckBox battery = new CheckBox(c);
        battery.setText(R.string.discovery_battery);
        battery.setChecked(prefs.getBoolean("battery",true));
        panel.addView(battery);
        TextView note = text(c,13,SECONDARY);
        note.setText(R.string.discovery_serial);
        panel.addView(note);
        new AlertDialog.Builder(c).setTitle(R.string.limit_settings).setView(panel)
                .setNegativeButton(R.string.cancel,null)
                .setPositiveButton(R.string.confirm,(d,i)->prefs.edit().putBoolean("wifi",wifi.isChecked())
                        .putBoolean("battery",battery.isChecked()).apply()).show();
    }
}
