package com.local.multivideo.discovery;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class InterestMatcherTest {
    @Test
    public void explicitPreferKeywordsPrioritizeWithoutStarvingUnmatchedCards() {
        DiscoverySeed seed = new DiscoverySeed(
                "seed-1", "Test", "https://example.com/",
                List.of("纪录片"), List.of("广告"), 3, true, 1L, 1L);

        ExtractedLink matched = new ExtractedLink(
                "https://example.com/video/1", "地球脉动自然纪录片", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink unmatched = new ExtractedLink(
                "https://example.com/video/2", "航拍雪山延时", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink blocked = new ExtractedLink(
                "https://example.com/video/3", "推广广告片", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);

        InterestMatcher.ScoreResult rMatched = InterestMatcher.scoreLink(seed, matched, Collections.emptyMap());
        InterestMatcher.ScoreResult rUnmatched = InterestMatcher.scoreLink(seed, unmatched, Collections.emptyMap());
        InterestMatcher.ScoreResult rBlocked = InterestMatcher.scoreLink(seed, blocked, Collections.emptyMap());

        assertTrue(rMatched.explicitMatched);
        assertTrue(rMatched.shouldSniffVideo);
        assertFalse(rUnmatched.explicitMatched);
        assertTrue(rUnmatched.shouldSniffVideo);
        assertTrue(rMatched.score > rUnmatched.score);
        assertTrue(rBlocked.blocked);
        assertFalse(rBlocked.shouldSniffVideo);
    }

    @Test
    public void compoundRulesWorkInPreferAndBlockKeywords() {
        DiscoverySeed seed = new DiscoverySeed(
                "seed-2", "Compound", "https://example.com/",
                DiscoverySeed.parseKeywords("舞蹈 + 4K -预告, /docu[0-9]+/i + site:example.com, -花絮"),
                DiscoverySeed.parseKeywords("site:ads.bad.com, 推广 + 广告, /[broken/"),
                3, true, 1L, 1L);

        ExtractedLink hitAnd = new ExtractedLink(
                "https://example.com/v/1", "4K 现代舞蹈舞台", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink excludedByInlineNot = new ExtractedLink(
                "https://example.com/v/2", "4K 现代舞蹈预告", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink excludedByGlobalNot = new ExtractedLink(
                "https://example.com/v/3", "4K 舞蹈排练花絮", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink hitRegexAndSite = new ExtractedLink(
                "https://sub.example.com/v/4", "Docu2026 Nature", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        ExtractedLink blockedBySite = new ExtractedLink(
                "https://track.ads.bad.com/v/5", "4K 舞蹈", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);

        InterestMatcher.ScoreResult rHitAnd = InterestMatcher.scoreLink(seed, hitAnd, Collections.emptyMap());
        InterestMatcher.ScoreResult rInlineNot = InterestMatcher.scoreLink(seed, excludedByInlineNot, Collections.emptyMap());
        InterestMatcher.ScoreResult rGlobalNot = InterestMatcher.scoreLink(seed, excludedByGlobalNot, Collections.emptyMap());
        InterestMatcher.ScoreResult rRegexSite = InterestMatcher.scoreLink(seed, hitRegexAndSite, Collections.emptyMap());
        InterestMatcher.ScoreResult rBlockedSite = InterestMatcher.scoreLink(seed, blockedBySite, Collections.emptyMap());

        assertTrue(rHitAnd.explicitMatched);
        assertFalse(rHitAnd.blocked);
        assertFalse(rInlineNot.explicitMatched);
        assertTrue(rGlobalNot.blocked);
        assertTrue(rRegexSite.explicitMatched);
        assertTrue(rBlockedSite.blocked);
    }

    @Test
    public void durationRulesInDiscoveryPreferKeywordsRespectKnownDuration() {
        DiscoverySeed seed = new DiscoverySeed(
                "seed-3", "Duration", "https://example.com/",
                DiscoverySeed.parseKeywords("纪录片 + min>=5"),
                Collections.emptyList(),
                3, true, 1L, 1L);

        ExtractedLink doc = new ExtractedLink(
                "https://example.com/v/10", "深海纪录片", "", true, true,
                ExtractedLink.LinkKind.VIDEO_CANDIDATE);

        InterestMatcher.ScoreResult longDoc = InterestMatcher.scoreLink(seed, doc, 10 * 60_000L, Collections.emptyMap());
        InterestMatcher.ScoreResult shortDoc = InterestMatcher.scoreLink(seed, doc, 60_000L, Collections.emptyMap());
        InterestMatcher.ScoreResult unknownDur = InterestMatcher.scoreLink(seed, doc, -1L, Collections.emptyMap());

        assertTrue(longDoc.explicitMatched);
        assertFalse(shortDoc.explicitMatched);
        assertTrue(unknownDur.explicitMatched);
    }
}
