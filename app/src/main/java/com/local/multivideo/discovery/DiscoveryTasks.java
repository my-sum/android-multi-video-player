package com.local.multivideo.discovery;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import com.local.multivideo.R;
import com.local.multivideo.MainActivity;
import com.local.multivideo.cache.VideoCacheManager;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.sniffer.BackgroundSniffService;
import com.local.multivideo.sniffer.VideoLinkRefresher;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import static com.local.multivideo.core.PlayerTheme.*;

public final class DiscoveryTasks {
    private static final int LIMIT = 60;
    private DiscoveryTasks() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("task_history", 0);
    }

    private static JSONArray load(Context c) {
        try { return new JSONArray(prefs(c).getString("events", "[]")); }
        catch (JSONException invalid) { return new JSONArray(); }
    }

    public static synchronized void log(Context c, String kind, String status, String page,
                                       String seed, VideoSource source, boolean retry) {
        try {
            JSONObject item = new JSONObject().put("time", System.currentTimeMillis()).put("kind", kind)
                    .put("status", status).put("page", page).put("seed", seed).put("retry", retry);
            if (source != null) {
                JSONObject json = source.toJson();
                json.remove("headers");
                item.put("source", json);
            }
            JSONArray history = load(c);
            while (history.length() >= LIMIT) history.remove(0);
            history.put(item);
            prefs(c).edit().putString("events", history.toString()).apply();
        } catch (JSONException ignored) { }
    }

    public static void recordRefreshFailure(Context context, VideoSource source) {
        log(context,"刷新","未找到唯一可用的原片地址",source.pageUrl,null,source,true);
    }

    private static void retry(Context c, JSONObject event) {
        String page = event.optString("page");
        String seed = event.optString("seed");
        switch (event.optString("kind")) {
            case "发现" -> {
                if (BackgroundDiscoveryService.isRunning()) {
                    Toast.makeText(c, "发现任务正在运行，请完成后重试", Toast.LENGTH_SHORT).show();
                    return;
                }
                DiscoveryStore.get(c).retryPage(seed, page);
                if (!BackgroundDiscoveryService.startManualRun(c, seed))
                    Toast.makeText(c, "请检查来源与运行条件", Toast.LENGTH_SHORT).show();
            }
            case "分享" -> BackgroundSniffService.enqueue(c,page,null,Map.of());
            case "缓存" -> {
                VideoSource original = VideoSource.fromJson(event.optJSONObject("source"));
                if (original == null) return;
                VideoCacheManager.requestCache(c, java.util.Collections.singletonList(original), false);
                Toast.makeText(c, R.string.cache_badge_queued, Toast.LENGTH_SHORT).show();
            }
            case "刷新" -> {
                VideoSource original = VideoSource.fromJson(event.optJSONObject("source"));
                if (original == null) return;
                Context app = c.getApplicationContext();
                VideoLinkRefresher refresher = new VideoLinkRefresher(app);
                refresher.refresh(event, original, new VideoLinkRefresher.Callback() {
                    @Override public void onRefreshed(VideoSource updated) {
                        VideoLinkRefresher.persistRefresh(app, original, updated);
                        log(app,"刷新","已找到原片，请重新打开视频",page,null,null,false);
                        Toast.makeText(app, "已匹配原片，请重新打开视频", Toast.LENGTH_SHORT).show();
                        refresher.destroy();
                    }
                    @Override public void onRefreshFailed() {
                        recordRefreshFailure(app,original);
                        Toast.makeText(app, R.string.link_refresh_failed,Toast.LENGTH_SHORT).show();
                        refresher.destroy();
                    }
                });
            }
        }
    }

    private static void details(Context c, JSONObject item) {
        String url = item.optString("page");
        AlertDialog.Builder d = new AlertDialog.Builder(c).setTitle(item.optString("kind"))
                .setMessage(item.optString("status") + (url.isEmpty() ? "" : "\n" + Uri.parse(url).getHost()))
                .setNegativeButton(R.string.cancel,null);
        if (item.optBoolean("retry")) d.setPositiveButton(R.string.retry_task,(dialog,i) -> retry(c,item));
        if (!url.isBlank() && c instanceof MainActivity activity)
            d.setNeutralButton(R.string.open_source_page,(dialog,i) -> activity.onOpenUrlInBrowser(url));
        d.show();
    }

    public static void show(Context c) {
        LinearLayout body = column(c);
        int pad = dp(c,16);
        body.setPadding(pad,pad,pad,0);
        TextView summary = text(c,14,FOREGROUND);
        body.addView(summary);
        ListView list = new ListView(c);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(c,android.R.layout.simple_list_item_1);
        list.setAdapter(adapter);
        body.addView(list,new LinearLayout.LayoutParams(-1,dp(c,320)));
        AlertDialog dialog = new AlertDialog.Builder(c).setTitle(R.string.task_history).setView(body)
                .setNegativeButton(R.string.overlay_close,null)
                .setPositiveButton(R.string.discovery_start_scan,null)
                .setNeutralButton(R.string.browser_history_clear,null).show();
        var action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        action.setOnClickListener(v -> {
            if (BackgroundDiscoveryService.isRunning()) {
                BackgroundDiscoveryService.stopRunning(c);
            } else {
                String id = DiscoveryLimits.prefs(c).getString("resume_seed", "");
                boolean resume = DiscoveryLimits.prefs(c).getBoolean("paused",false);
                if (!BackgroundDiscoveryService.startManualRun(c, resume ? id : null))
                    Toast.makeText(c,"请检查发现来源和运行条件",Toast.LENGTH_SHORT).show();
            }
        });
        SimpleDateFormat time = new SimpleDateFormat("MM-dd HH:mm",Locale.getDefault());
        Runnable tick = new Runnable() {
            String previous;
            @Override public void run() {
                if (!dialog.isShowing()) return;
                DiscoveryEngine.RunSnapshot snapshot = BackgroundDiscoveryService.getLastSnapshot();
                boolean running = BackgroundDiscoveryService.isRunning();
                boolean paused = DiscoveryLimits.prefs(c).getBoolean("paused",false);
                action.setText(running ? "暂停发现" : paused ? "继续发现" : "立即发现");
                summary.setText(running ? snapshot.currentSeedName + " · " + snapshot.videosFound + "/"
                        + snapshot.targetVideos + " · 已扫描 " + snapshot.pagesVisited + " 页"
                        : (paused ? "已暂停，队列已保留" : "最近 60 条任务记录，点击查看详情"));
                String raw = prefs(c).getString("events", "[]");
                if (!raw.equals(previous)) {
                    previous = raw;
                    JSONArray items = load(c);
                    adapter.clear();
                    for (int i = items.length()-1; i >= 0; i--) {
                        JSONObject item = items.optJSONObject(i);
                        adapter.add(time.format(new Date(item.optLong("time"))) + "　" + item.optString("kind")
                                + (item.optBoolean("retry") ? " · 可重试" : "") + "\n" + item.optString("status"));
                    }
                    list.setOnItemClickListener((a,v,position,id) -> {
                        dialog.dismiss();
                        details(c,items.optJSONObject(items.length()-1-position));
                    });
                }
                summary.postDelayed(this,650);
            }
        };
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                new AlertDialog.Builder(c).setMessage(R.string.clear_task_log)
                        .setPositiveButton(R.string.confirm,(a,i) -> prefs(c).edit().remove("events").apply())
                        .setNegativeButton(R.string.cancel,null).show());
        dialog.setOnDismissListener(d -> summary.removeCallbacks(tick));
        tick.run();
    }
}
