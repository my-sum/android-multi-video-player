package com.local.multivideo.archive;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.List;

public final class RuleMatcherTest {

    @Test
    public void legacyPlainKeywordsRemainBackwardCompatible() {
        assertEquals(List.of("舞蹈", "教学"), RuleMatcher.parseRules("舞蹈, 教学"));
        assertEquals(List.of("航拍", "纪录片", "4K"), RuleMatcher.parseRules("航拍 纪录片 4K"));
        assertEquals(List.of("舞蹈", "街舞", "独舞"), RuleMatcher.parseRules("舞蹈，街舞；独舞"));
        assertEquals(List.of("舞蹈", "教学"), RuleMatcher.parseRules("舞蹈\n教学"));

        VideoCategory cat = new VideoCategory("c1", "舞蹈", VideoCategory.parseKeywords("舞蹈, 教学"), true, 0, 1L, 1L);
        assertEquals("舞蹈", cat.matchTitle("现代舞蹈欣赏"));
        assertEquals("教学", cat.matchTitle("基础教学视频"));
        assertTrue(cat.matches("基础教学视频"));
        assertFalse(cat.matches("无关视频"));
    }

    @Test
    public void andConditionRequiresAllPositiveTerms() {
        List<String> rules = RuleMatcher.parseRules("舞蹈 + 4K, 航拍+延时");
        assertEquals(List.of("舞蹈 + 4K", "航拍+延时"), rules);

        assertEquals("舞蹈 + 4K", RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("4k 现代舞蹈现场")));
        assertNull(RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("现代舞蹈现场")));
        assertNull(RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("4K 美食记录")));
        assertEquals("航拍+延时", RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("雪山航拍延时摄影")));
    }

    @Test
    public void inlineAndGlobalExclusionsRejectMatchingItems() {
        List<String> inline = RuleMatcher.parseRules("舞蹈 -预告 -花絮");
        assertEquals(List.of("舞蹈 -预告 -花絮"), inline);

        assertEquals("舞蹈 -预告 -花絮", RuleMatcher.findFirstMatch(inline, RuleMatcher.Candidate.ofTitle("完整舞蹈舞台")));
        assertNull(RuleMatcher.findFirstMatch(inline, RuleMatcher.Candidate.ofTitle("舞蹈演出预告片")));
        assertNull(RuleMatcher.findFirstMatch(inline, RuleMatcher.Candidate.ofTitle("舞蹈排练花絮")));

        // Global pure-exclusion rule applies across all positive OR branches
        List<String> withGlobal = RuleMatcher.parseRules("舞蹈, 音乐, -广告");
        assertEquals(List.of("舞蹈", "音乐", "-广告"), withGlobal);
        assertEquals("音乐", RuleMatcher.findFirstMatch(withGlobal, RuleMatcher.Candidate.ofTitle("交响音乐会")));
        assertNull(RuleMatcher.findFirstMatch(withGlobal, RuleMatcher.Candidate.ofTitle("音乐广告宣传")));

        // Pure-exclusion-only rule list accepts everything not excluded
        List<String> onlyExclusion = RuleMatcher.parseRules("-预告, -花絮");
        assertNotNull(RuleMatcher.findFirstMatch(onlyExclusion, RuleMatcher.Candidate.ofTitle("完整正片")));
        assertNull(RuleMatcher.findFirstMatch(onlyExclusion, RuleMatcher.Candidate.ofTitle("最新预告")));
    }

    @Test
    public void regexMatchingAndInvalidRegexDegradeSafely() {
        List<String> rules = RuleMatcher.parseRules("/\\b4k\\b/i + 舞蹈, /Live[0-9]+/");
        assertEquals(2, rules.size());

        assertEquals("/\\b4k\\b/i + 舞蹈",
                RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("4K 街舞舞蹈")));
        assertEquals("/Live[0-9]+/",
                RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("Studio Live2026")));
        // Case-sensitive regex without /i should not match lowercase
        assertNull(RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("studio live2026")));

        // Invalid regex must never throw and must safely degrade to non-matching while preserving valid OR rules
        List<String> brokenAndValid = RuleMatcher.parseRules("/[unclosed/, /(?invalid/, 航拍");
        assertFalse(RuleMatcher.findInvalidRegexes(brokenAndValid).isEmpty());
        assertNull(RuleMatcher.findFirstMatch(brokenAndValid, RuleMatcher.Candidate.ofTitle("普通视频")));
        assertEquals("航拍", RuleMatcher.findFirstMatch(brokenAndValid, RuleMatcher.Candidate.ofTitle("海边航拍")));
    }

    @Test
    public void siteDomainMatchingMatchesMediaAndPageHosts() {
        List<String> rules = RuleMatcher.parseRules("舞蹈 site:example.com, site:cdn.media.org -预告");
        assertEquals("舞蹈 site:example.com", RuleMatcher.findFirstMatch(rules,
                RuleMatcher.Candidate.of("现代舞蹈", "https://stream.other.net/a.m3u8", "https://sub.example.com/watch/1", -1L)));
        assertNull(RuleMatcher.findFirstMatch(rules,
                RuleMatcher.Candidate.of("现代舞蹈", "https://stream.other.net/a.m3u8", "https://notexample.com/watch/1", -1L)));
        assertEquals("site:cdn.media.org -预告", RuleMatcher.findFirstMatch(rules,
                RuleMatcher.Candidate.of("风景集锦", "https://v1.cdn.media.org:8443/v.mp4", "", -1L)));
        assertNull(RuleMatcher.findFirstMatch(rules,
                RuleMatcher.Candidate.of("风景预告", "https://v1.cdn.media.org/v.mp4", "", -1L)));
    }

    @Test
    public void durationRulesRespectKnownAndUnknownDurationSemantics() {
        List<String> combined = RuleMatcher.parseRules("舞蹈 dur>=60 dur<=600");
        // Known duration in range -> match
        assertEquals("舞蹈 dur>=60 dur<=600", RuleMatcher.findFirstMatch(combined,
                RuleMatcher.Candidate.of("舞蹈教学", "", "", 180_000L)));
        // Known duration out of range -> reject
        assertNull(RuleMatcher.findFirstMatch(combined,
                RuleMatcher.Candidate.of("舞蹈教学", "", "", 30_000L)));
        assertNull(RuleMatcher.findFirstMatch(combined,
                RuleMatcher.Candidate.of("舞蹈教学", "", "", 900_000L)));
        // Unknown duration (-1) combined with positive title condition -> do not falsely kill
        assertEquals("舞蹈 dur>=60 dur<=600", RuleMatcher.findFirstMatch(combined,
                RuleMatcher.Candidate.of("舞蹈教学", "", "", -1L)));

        // Standalone duration-only rule requires known duration
        List<String> durationOnly = RuleMatcher.parseRules("min>=5 min<=30");
        assertNull(RuleMatcher.findFirstMatch(durationOnly,
                RuleMatcher.Candidate.of("任意视频", "", "", 0L)));
        assertNull(RuleMatcher.findFirstMatch(durationOnly,
                RuleMatcher.Candidate.of("任意视频", "", "", 2 * 60_000L)));
        assertEquals("min>=5 min<=30", RuleMatcher.findFirstMatch(durationOnly,
                RuleMatcher.Candidate.of("任意视频", "", "", 10 * 60_000L)));
        assertNull(RuleMatcher.findFirstMatch(durationOnly,
                RuleMatcher.Candidate.of("任意视频", "", "", 45 * 60_000L)));
    }

    @Test
    public void videoCategoryMatchesOverloadsWorkWithFullContext() {
        VideoCategory cat = new VideoCategory(
                "c2", "精选",
                VideoCategory.parseKeywords("纪录片 + site:docu.tv + min>=5 -预告"),
                true, 0, 1L, 1L);

        assertTrue(cat.matches("深海纪录片", "https://cdn.other.com/a.mp4", "https://www.docu.tv/v/1", 600_000L));
        assertFalse(cat.matches("深海纪录片", "https://cdn.other.com/a.mp4", "https://www.docu.tv/v/1", 60_000L));
        assertFalse(cat.matches("深海纪录片预告", "https://cdn.other.com/a.mp4", "https://www.docu.tv/v/1", 600_000L));
        assertFalse(cat.matches("深海纪录片", "https://cdn.other.com/a.mp4", "https://other.tv/v/1", 600_000L));
    }

    @Test
    public void hyphenInsideWordIsNotTreatedAsExclusion() {
        List<String> rules = RuleMatcher.parseRules("k-pop, full-hd");
        assertEquals(List.of("k-pop", "full-hd"), rules);
        assertEquals("k-pop", RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("Best K-Pop Stage")));
        assertEquals("full-hd", RuleMatcher.findFirstMatch(rules, RuleMatcher.Candidate.ofTitle("Full-HD Demo")));
    }
}
