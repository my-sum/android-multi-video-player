package com.local.multivideo.discovery;

import android.app.AlertDialog;
import android.content.Context;
import android.widget.Toast;
import com.local.multivideo.R;
import com.local.multivideo.archive.CategoryArchiveStore;
import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;
import java.util.*;

/** On-device ranking. No browsing history or video data leaves the device. */
public final class DiscoverySuggestions {
    private record Suggestion(VideoSource source, double score, String reason) {}
    private DiscoverySuggestions() {}

    public static void show(Context c, VideoSource current) {
        var playlist = PlaylistStore.get(c);
        var archive = CategoryArchiveStore.get(c);
        var discovery = DiscoveryStore.get(c);
        var preferences = InterestProfileStore.get(c);
        var filters = new DiscoveryFilters(c);
        Map<String, VideoSource> pool = new LinkedHashMap<>();
        Map<String, String> seeds = new HashMap<>();
        Map<String, Set<String>> membership = new HashMap<>();
        for (DiscoveredVideo d : discovery.getActiveItems()) {
            pool.put(key(d.source), d.source);
            seeds.put(key(d.source), d.seedId);
        }
        for (var row : archive.getAllVideos()) {
            String k = key(row.source);
            pool.putIfAbsent(k,row.source);
            membership.computeIfAbsent(k, a -> new HashSet<>()).add(row.categoryId);
        }
        for (VideoSource s : playlist.getAll()) pool.putIfAbsent(key(s),s);
        pool.remove(key(current));
        Set<String> words = InterestMatcher.extractTerms(current.title);
        Set<String> categories = membership.getOrDefault(key(current), Set.of());
        List<Suggestion> results = new ArrayList<>();
        Map<String, Map<String, Double>> weights = new HashMap<>();
        for (var entry : pool.entrySet()) {
            VideoSource s = entry.getValue();
            String k = entry.getKey();
            if (filters.blocks(s.pageUrl,s.title) || filters.blocks(s.uri.toString(),s.title)) continue;
            boolean same = !Collections.disjoint(categories, membership.getOrDefault(k,Set.of()));
            var learned = weights.computeIfAbsent(seeds.getOrDefault(k,""),preferences::getWeightsForSeed);
            double score = same ? 5 : 0;
            String match = "";
            for (String term : InterestMatcher.extractTerms(s.title)) {
                if (words.contains(term)) {
                    match = term;
                    score += 3;
                }
                score += Math.max(-2, Math.min(2, learned.getOrDefault(term,0d)));
            }
            if (score > 0) results.add(new Suggestion(s, score, same ? "相同分类" :
                    match.isEmpty() ? "观看偏好" : "共同关键词 · " + match));
        }
        results.sort(Comparator.comparingDouble(Suggestion::score).reversed());
        if (results.isEmpty()) {
            Toast.makeText(c, R.string.no_related, Toast.LENGTH_LONG).show();
            return;
        }
        String[] names = results.stream().limit(20).map(s -> s.source.selectionLabel() + "\n" + s.reason)
                .toArray(String[]::new);
        new AlertDialog.Builder(c).setTitle(R.string.related_videos).setItems(names,(dialog,i) -> {
            VideoSource source = results.get(i).source;
            new AlertDialog.Builder(c).setTitle(source.title).setMessage(results.get(i).reason)
                    .setPositiveButton(R.string.archive_play_now,(a,b) -> playlist.addOrStage(source))
                    .setNeutralButton(R.string.discovery_promote,(a,b) ->
                            Toast.makeText(c,playlist.add(source,false) ? R.string.discovery_promoted_toast
                                    : R.string.share_already_exists,Toast.LENGTH_SHORT).show())
                    .setNegativeButton(R.string.cancel,null).show();
        }).setNegativeButton(R.string.cancel,null).show();
    }

    private static String key(VideoSource s) {
        return s.isNetwork() ? UrlNormalizer.normalizeMediaFingerprint(s.uri.toString()) : s.uri.toString();
    }
}
