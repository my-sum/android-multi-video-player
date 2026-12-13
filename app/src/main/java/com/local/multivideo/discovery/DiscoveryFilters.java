package com.local.multivideo.discovery;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.archive.VideoCategory;
import java.util.*;
import static com.local.multivideo.core.PlayerTheme.*;

public final class DiscoveryFilters {
    private final Set<String> hosts;
    private final Set<String> words;
    private final List<VideoCategory> categories = new ArrayList<>();

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("discovery_filters",0);
    }

    public DiscoveryFilters(Context c) {
        hosts = prefs(c).getStringSet("hosts", Set.of());
        words = prefs(c).getStringSet("words", Set.of());
        Set<String> names = prefs(c).getStringSet("categories", Set.of());
        if (!names.isEmpty()) {
            for (VideoCategory category : CategoryArchiveStore.get(c).getCategories()) {
                if (names.contains(category.name)) categories.add(category);
            }
        }
    }

    static boolean enabled(Context c) {
        return !prefs(c).getStringSet("hosts", Set.of()).isEmpty()
                || !prefs(c).getStringSet("words", Set.of()).isEmpty()
                || !prefs(c).getStringSet("categories", Set.of()).isEmpty();
    }

    boolean blocks(String url, String title) {
        String host = url == null ? null : Uri.parse(url).getHost();
        if (host != null) {
            host = host.toLowerCase(Locale.ROOT);
            for (String entry : hosts) if (host.equals(entry) || host.endsWith("." + entry)) return true;
        }
        String text = title == null ? "" : title.toLowerCase(Locale.ROOT);
        for (String keyword : words) if (text.contains(keyword)) return true;
        for (VideoCategory category : categories) if (category.matchContext(title, url, url, -1L) != null) return true;
        return false;
    }

    boolean blocks(DiscoveredVideo item) {
        return blocks(item.getPageUrl(),item.source.title) || blocks(item.getMediaUrl(),item.source.title);
    }

    public static void options(Context c, DiscoveredVideo item, Runnable dismiss) {
        String host = Uri.parse(item.getPageUrl()).getHost();
        new AlertDialog.Builder(c).setTitle(R.string.not_interested)
                .setItems(new String[]{"只忽略这条", "屏蔽来源 · " + host, "按关键词或分类屏蔽"},
                        (d,i) -> {
                            if (i == 0) dismiss.run();
                            else show(c, i == 1 ? host : null);
                        }).setNegativeButton(R.string.cancel,null).show();
    }

    private static Set<String> tokens(EditText edit) {
        return new LinkedHashSet<>(DiscoverySeed.parseKeywords(edit.getText().toString().toLowerCase(Locale.ROOT)));
    }

    public static void show(Context c, String extraHost) {
        SharedPreferences prefs = prefs(c);
        LinearLayout body = column(c);
        int pad = dp(c,16);
        body.setPadding(pad,pad,pad,pad);
        var hint = text(c,14,FOREGROUND);
        hint.setText(R.string.filter_hint);
        body.addView(hint);
        EditText words = new EditText(c);
        words.setHint(R.string.filter_terms);
        words.setText(String.join(", ",prefs.getStringSet("words",Set.of())));
        body.addView(words);
        EditText hosts = new EditText(c);
        hosts.setHint(R.string.filter_hosts);
        Set<String> list = new LinkedHashSet<>(prefs.getStringSet("hosts",Set.of()));
        if (extraHost != null) list.add(extraHost);
        hosts.setText(String.join(", ", list));
        body.addView(hosts);
        Set<String> blocked = new LinkedHashSet<>(prefs.getStringSet("categories",Set.of()));
        for (VideoCategory category : CategoryArchiveStore.get(c).getCategories()) {
            android.widget.CheckBox use = new android.widget.CheckBox(c);
            use.setText(category.name);
            use.setChecked(blocked.contains(category.name));
            use.setOnCheckedChangeListener((v,yes) -> {
                if (yes) blocked.add(category.name); else blocked.remove(category.name);
            });
            body.addView(use);
        }
        ScrollView scroll = new ScrollView(c);
        scroll.addView(body);
        new AlertDialog.Builder(c).setTitle(R.string.discovery_filters).setView(scroll)
                .setNeutralButton(R.string.browser_history_clear,(a,i) -> {
                    prefs.edit().clear().apply();
                    DiscoveryStore.get(c).filtersChanged();
                })
                .setPositiveButton(R.string.confirm,(a,i) -> {
                    prefs.edit().putStringSet("hosts",tokens(hosts)).putStringSet("words",tokens(words))
                            .putStringSet("categories",blocked).apply();
                    DiscoveryStore.get(c).filtersChanged();
                }).setNegativeButton(R.string.cancel,null).show();
    }
}
