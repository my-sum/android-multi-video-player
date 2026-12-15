package com.local.multivideo.discovery;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LinkHeuristicScorerTest {
    @Test
    public void layer1ExcludesJunkWhileProtectingImageCardsAndCategories() {
        // Hard-excluded URLs
        assertTrue(LinkHeuristicScorer.shouldExcludeLink("https://site.test/login", "登录", false, false, true));
        assertTrue(LinkHeuristicScorer.shouldExcludeLink("https://site.test/privacy", "隐私政策", false, false, true));
        assertTrue(LinkHeuristicScorer.shouldExcludeLink("https://site.test/ads/banner", "限时活动", true, false, false));
        // Bare < 2 char non-image non-category link excluded
        assertTrue(LinkHeuristicScorer.shouldExcludeLink("https://site.test/misc/foo", "»", false, false, false));
        // Nav chrome trivial link excluded
        assertTrue(LinkHeuristicScorer.shouldExcludeLink("https://site.test/index", "首页", false, false, true));

        // Pure-image video card (0 text chars!) MUST NOT be excluded
        assertFalse(LinkHeuristicScorer.shouldExcludeLink("https://site.test/item/991", "", true, false, false));
        // Category / pagination links MUST remain crawlable for multi-level discovery
        assertFalse(LinkHeuristicScorer.shouldExcludeLink("https://site.test/category/travel", "旅行", false, false, false));
        assertFalse(LinkHeuristicScorer.shouldExcludeLink("https://site.test/list?page=2", "2", false, false, false));
    }

    @Test
    public void layer2ScoresVideoFeaturesAndPenalizesNavAndAds() {
        LinkHeuristicScorer.Classification strongCard = LinkHeuristicScorer.classifyAndScore(
                "https://site.test/watch/123", "冰岛自驾航拍风景", "08:42 冰岛自驾", true, true, false);
        assertEquals(ExtractedLink.LinkKind.VIDEO_CANDIDATE, strongCard.kind);
        // +20 videoUrl +20 thumb +30 duration +5 descriptiveTitle = 75
        assertEquals(75, strongCard.videoFeatureScore);

        LinkHeuristicScorer.Classification navLogo = LinkHeuristicScorer.classifyAndScore(
                "https://site.test/home", "网站Logo", "", false, true, true);
        assertEquals(ExtractedLink.LinkKind.UNKNOWN, navLogo.kind);
        // +20 thumb -40 navChrome = -20
        assertEquals(-20, navLogo.videoFeatureScore);

        LinkHeuristicScorer.Classification adCard = LinkHeuristicScorer.classifyAndScore(
                "https://site.test/watch/ad1", "点击广告下载App领福利", "", true, true, false);
        assertEquals(ExtractedLink.LinkKind.UNKNOWN, adCard.kind);
    }

    @Test
    public void layer2SelectTopCandidatesKeepsHighestScoredVideoAndCategoryBudgets() {
        List<DiscoveryStore.FrontierCandidate> input = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            ExtractedLink video = new ExtractedLink(
                    "https://site.test/video/" + i, "视频 " + i, "", true, true,
                    ExtractedLink.LinkKind.VIDEO_CANDIDATE);
            input.add(new DiscoveryStore.FrontierCandidate(video, 1, i * 2.0));
        }
        for (int i = 1; i <= 10; i++) {
            ExtractedLink cat = new ExtractedLink(
                    "https://site.test/category/" + i, "分类 " + i, "", false, false,
                    ExtractedLink.LinkKind.CATEGORY);
            input.add(new DiscoveryStore.FrontierCandidate(cat, 1, i * 3.0));
        }

        List<DiscoveryStore.FrontierCandidate> selected = LinkHeuristicScorer.selectTopCandidates(input, 10, 4);
        assertEquals(14, selected.size());
        // Highest video candidate (score 50.0) first, 10th is score 32.0
        assertEquals("https://site.test/video/25", selected.get(0).link.url);
        assertEquals("https://site.test/video/16", selected.get(9).link.url);
        // Highest category (score 30.0) at index 10
        assertEquals("https://site.test/category/10", selected.get(10).link.url);
        assertEquals("https://site.test/category/7", selected.get(13).link.url);
    }

    @Test
    public void layer3WaterfallResolvesMetaThenAltTitleThenCard60Chars() {
        String longCard = "这是一段非常非常长的列表页卡片原始纯文本内容，里面包含了各种标题信息和播放数据，用来验证兜底截取前六十个字是否准确生效且不会超长溢出。";

        // Priority 1: detail page meta description wins
        assertEquals("详情页精准简介信息",
                LinkHeuristicScorer.resolveVideoDescription("  详情页精准简介信息  ", "封面alt描述", longCard));

        // Priority 2: list-page alt/title summary wins when meta is blank
        String listFromAlt = LinkHeuristicScorer.resolveListSummary("冰岛极光4K实拍封面说明", "", longCard, "冰岛极光");
        assertEquals("冰岛极光4K实拍封面说明", listFromAlt);
        assertEquals("冰岛极光4K实拍封面说明",
                LinkHeuristicScorer.resolveVideoDescription("", listFromAlt, longCard));

        // Priority 3: card text fallback truncated to <= 60 chars
        String fallback = LinkHeuristicScorer.resolveListSummary("", "", longCard, "");
        assertTrue(fallback.length() <= LinkHeuristicScorer.MAX_CARD_FALLBACK_SUMMARY_CHARS);
        assertTrue(fallback.startsWith("这是一段非常非常长的列表页卡片"));
    }

    @Test
    public void partialSplitKeywordsAndBuiltInNoisePenaltyWorkInInterestMatcher() {
        DiscoverySeed seed = new DiscoverySeed(
                "seed-score", "Camping", "https://example.com/",
                List.of("户外露营美食"), Collections.emptyList(), 3, true, 1L, 1L);

        ExtractedLink fullHit = new ExtractedLink(
                "https://example.com/video/1", "周末户外露营美食实拍", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink partialHit = new ExtractedLink(
                "https://example.com/video/2", "山野露营野炊日记", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink noHit = new ExtractedLink(
                "https://example.com/video/3", "城市地铁早高峰记录", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink spamAd = new ExtractedLink(
                "https://example.com/video/4", "户外露营美食 官方下载App广告", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);

        InterestMatcher.ScoreResult rFull = InterestMatcher.scoreLink(seed, fullHit, Collections.emptyMap());
        InterestMatcher.ScoreResult rPartial = InterestMatcher.scoreLink(seed, partialHit, Collections.emptyMap());
        InterestMatcher.ScoreResult rNoHit = InterestMatcher.scoreLink(seed, noHit, Collections.emptyMap());
        InterestMatcher.ScoreResult rSpam = InterestMatcher.scoreLink(seed, spamAd, Collections.emptyMap());

        assertTrue(rFull.explicitMatched);
        assertTrue(rPartial.explicitMatched);
        assertFalse(rNoHit.explicitMatched);
        assertTrue(rFull.score > rPartial.score);
        assertTrue(rPartial.score > rNoHit.score);
        assertFalse(rSpam.shouldSniffVideo);
        assertFalse(rSpam.shouldFollow);
    }

    @Test
    public void softNoiseTermIsExemptWhenExplicitlyPreferredByUser() {
        DiscoverySeed normalSeed = new DiscoverySeed(
                "s1", "Normal", "https://example.com/",
                Collections.emptyList(), Collections.emptyList(), 2, true, 1L, 1L);
        DiscoverySeed collectionSeed = new DiscoverySeed(
                "s2", "Collection", "https://example.com/",
                List.of("合集"), Collections.emptyList(), 2, true, 1L, 1L);

        ExtractedLink single = new ExtractedLink(
                "https://example.com/video/1", "经典纪录片第一集", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink bundle = new ExtractedLink(
                "https://example.com/video/2", "经典纪录片合集", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);

        double singleNormal = InterestMatcher.scoreLink(normalSeed, single, Collections.emptyMap()).score;
        double bundleNormal = InterestMatcher.scoreLink(normalSeed, bundle, Collections.emptyMap()).score;
        assertTrue(singleNormal > bundleNormal);

        double bundlePreferred = InterestMatcher.scoreLink(collectionSeed, bundle, Collections.emptyMap()).score;
        double singlePreferred = InterestMatcher.scoreLink(collectionSeed, single, Collections.emptyMap()).score;
        assertTrue(bundlePreferred > singlePreferred);
    }
}
