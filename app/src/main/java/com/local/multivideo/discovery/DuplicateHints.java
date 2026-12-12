package com.local.multivideo.discovery;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.core.FrameSimilarity;
import com.local.multivideo.core.MediaPreview;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;
import java.util.*;

public final class DuplicateHints {
    private record Sample(VideoSource source, String key, int[] pixels, long duration) {}
    private record Pair(VideoSource a, VideoSource b, String reason) {}

    public static void show(Context c) {
        Map<String,VideoSource> sources = new LinkedHashMap<>();
        for (VideoSource s : PlaylistStore.get(c).getAll()) sources.put(s.uri.toString(),s);
        for (var d : DiscoveryStore.get(c).getActiveItems()) sources.put(d.source.uri.toString(),d.source);
        for (var row : CategoryArchiveStore.get(c).getAllVideos()) sources.put(row.source.uri.toString(),row.source);
        List<VideoSource> queue = new ArrayList<>(sources.values());
        List<Sample> samples = new ArrayList<>();
        List<Pair> matches = new ArrayList<>();
        ListView list = new ListView(c);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(c,android.R.layout.simple_list_item_1);
        list.setAdapter(adapter);
        AlertDialog dialog = new AlertDialog.Builder(c).setTitle(R.string.duplicate_check)
                .setView(list).setNegativeButton(R.string.overlay_close,null).show();
        list.setOnItemClickListener((parent,v,pos,id) -> {
            Pair pair = matches.get(pos);
            String[] names = {label(pair.a), label(pair.b)};
            new AlertDialog.Builder(c).setTitle(pair.reason + " · 选择预览")
                    .setItems(names,(d,i) -> MediaPreview.preview(c,i == 0 ? pair.a : pair.b))
                    .setNegativeButton(R.string.cancel,null).show();
        });
        Runnable scan = new Runnable() {
            int index;
            @Override public void run() {
                if (!dialog.isShowing()) return;
                if (index >= queue.size()) {
                    dialog.setTitle("检查完成 · " + matches.size() + " 对相似视频");
                    return;
                }
                VideoSource source = queue.get(index++);
                dialog.setTitle("正在比对 " + index + "/" + queue.size());
                MediaPreview.signature(c,source,(frame,duration) -> {
                    if (!dialog.isShowing()) return;
                    int[] pixels = null;
                    if (frame != null) {
                        pixels = new int[64];
                        Bitmap.createScaledBitmap(frame,8,8,true).getPixels(pixels,0,8,0,0,8,8);
                    }
                    String key = source.isNetwork() ? UrlNormalizer.normalizeMediaFingerprint(source.uri.toString())
                            : source.uri.toString();
                    for (Sample previous : samples) {
                        boolean exact = previous.key.equals(key);
                        if (!exact && !FrameSimilarity.similar(previous.duration,previous.pixels,duration,pixels)) continue;
                        String reason = exact ? "媒体指纹相同" : "时长与首帧接近";
                        matches.add(new Pair(previous.source,source,reason));
                        adapter.add(reason + "\n" + previous.source.title + " / " + source.title);
                        break;
                    }
                    samples.add(new Sample(source,key,pixels,duration));
                    list.post(this);
                });
            }
        };
        list.post(scan);
    }

    private static String label(VideoSource s) {
        return s.title + "\n" + s.hostSummary() + " · " + s.uri.getLastPathSegment();
    }
}
