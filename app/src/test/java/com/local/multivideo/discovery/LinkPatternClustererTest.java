package com.local.multivideo.discovery;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class LinkPatternClustererTest {
    @Test
    public void promotesRepeatedCustomDetailUrlClusterWithThumbnails() {
        List<ExtractedLink> input = List.of(
                new ExtractedLink("https://demo.site/archives/1001.html", "海边日落延时摄影", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/archives/1002.html", "城市夜景航拍集锦", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/archives/1003.html", "雪山徒步记录完整版", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/archives/1004.html", "森林溪流白噪音", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/tag/travel", "旅行", "", false, false, ExtractedLink.LinkKind.CATEGORY),
                new ExtractedLink("https://demo.site/tag/nature", "自然", "", false, false, ExtractedLink.LinkKind.CATEGORY)
        );

        List<ExtractedLink> promoted = LinkPatternClusterer.promoteVideoCandidates(input);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, promoted.get(0).kind);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, promoted.get(1).kind);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, promoted.get(2).kind);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, promoted.get(3).kind);
        assertEquals(ExtractedLink.LinkKind.CATEGORY, promoted.get(4).kind);
        assertEquals(ExtractedLink.LinkKind.CATEGORY, promoted.get(5).kind);
    }

    @Test
    public void doesNotPromoteNavigationOrPaginationClusters() {
        List<ExtractedLink> input = List.of(
                new ExtractedLink("https://demo.site/page/1", "1", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/page/2", "2", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/page/3", "3", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/page/4", "4", "", false, true, ExtractedLink.LinkKind.UNKNOWN)
        );

        List<ExtractedLink> out = LinkPatternClusterer.promoteVideoCandidates(input);
        for (ExtractedLink link : out) {
            assertEquals(ExtractedLink.LinkKind.UNKNOWN, link.kind);
        }
    }

    @Test
    public void promotesQueryIdCluster() {
        List<ExtractedLink> input = List.of(
                new ExtractedLink("https://demo.site/index.php?m=content&id=101", "第一集精彩片段合集", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/index.php?m=content&id=102", "第二集幕后花絮纪录", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/index.php?m=content&id=103", "第三集特辑高清回顾", "", false, true, ExtractedLink.LinkKind.UNKNOWN),
                new ExtractedLink("https://demo.site/index.php?m=content&id=104", "第四集终章完整放映", "", false, true, ExtractedLink.LinkKind.UNKNOWN)
        );

        List<ExtractedLink> out = LinkPatternClusterer.promoteVideoCandidates(input);
        for (ExtractedLink link : out) {
            assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, link.kind);
        }
    }
}
