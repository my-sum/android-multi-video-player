package com.local.multivideo.discovery;

import com.local.multivideo.archive.RuleMatcher;
import com.local.multivideo.core.VideoSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic interest scorer and pruner combining:
 * 1. Hard block keywords (immediate prune)
 * 2. User-entered explicit preference keywords (highest priority)
 * 3. Bounded implicit learned weights from {@link InterestProfileStore}
 * 4. Page-structure hints (video duration/thumbnail vs generic category hubs)
 */
public final class InterestMatcher {
    public static final class ScoreResult {
        public final boolean blocked;
        public final boolean shouldFollow;
        public final boolean shouldSniffVideo;
        public final boolean explicitMatched;
        public final double score;
        public final String reason;

        public ScoreResult(boolean blocked, boolean shouldFollow, boolean shouldSniffVideo,
                           double score, String reason) {
            this(blocked, shouldFollow, shouldSniffVideo, false, score, reason);
        }

        public ScoreResult(boolean blocked, boolean shouldFollow, boolean shouldSniffVideo,
                           boolean explicitMatched, double score, String reason) {
            this.blocked = blocked;
            this.shouldFollow = shouldFollow;
            this.shouldSniffVideo = shouldSniffVideo;
            this.explicitMatched = explicitMatched;
            this.score = score;
            this.reason = reason == null ? "" : reason;
        }
    }

    private static final double EXPLICIT_ANCHOR_SCORE = 6.0;
    private static final double EXPLICIT_CONTEXT_SCORE = 3.5;
    private static final double EXPLICIT_URL_SCORE = 2.5;
    private static final double IMPLICIT_MIN_CAP = -4.0;
    private static final double IMPLICIT_MAX_CAP = 4.5;
    private static final double FOLLOW_MIN_SCORE = -1.5;
    private static final double VIDEO_SNIFF_OPEN_THRESHOLD = -1.0;

    private static final Pattern ASCII_TOKEN_PATTERN = Pattern.compile("[a-z0-9]{2,24}");
    private static final Pattern CJK_RUN_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]{2,}");

    private static final String[] GENERIC_HUB_WORDS = {
            "热门", "最新", "推荐", "精选", "发现", "全部", "排行", "热播",
            "popular", "trending", "latest", "recent", "featured", "recommended"
    };

    private static final Set<String> STOP_WORDS = new HashSet<>(Arrays.asList(
            "the", "and", "for", "with", "from", "this", "that", "video", "videos",
            "watch", "play", "online", "free", "full", "hd", "mp4", "m3u8", "www",
            "http", "https", "html", "index", "page", "list",
            "视频", "在线", "观看", "播放", "高清", "免费", "完整", "完整版", "最新",
            "热门", "推荐", "首页", "分类", "频道", "全部", "更多", "合集", "专题",
            "更新", "第", "集", "期", "小时", "分钟"
    ));

    private InterestMatcher() {}

    /**
     * Scores an extracted link from a seed or category page to decide:
     * - whether to follow it in the frontier queue ({@link ScoreResult#shouldFollow}),
     * - whether it is strong enough to sniff as a video detail page ({@link ScoreResult#shouldSniffVideo}),
     * - and its priority queue rank ({@link ScoreResult#score}).
     */
    public static ScoreResult scoreLink(DiscoverySeed seed, ExtractedLink link,
                                        Map<String, Double> learnedWeights) {
        return scoreLink(seed, link, -1L, learnedWeights);
    }

    /**
     * Scores an extracted link with optional known duration metadata, supporting compound rules
     * ({@code +}, {@code -}, {@code /regex/i}, {@code site:}, {@code dur>=}/{@code min<=}) in
     * both {@link DiscoverySeed#preferKeywords} and {@link DiscoverySeed#blockKeywords}.
     */
    public static ScoreResult scoreLink(DiscoverySeed seed, ExtractedLink link, long durationMs,
                                        Map<String, Double> learnedWeights) {
        if (seed == null || link == null || link.url.isBlank()) {
            return new ScoreResult(true, false, false, Double.NEGATIVE_INFINITY, "无效链接");
        }
        String lowerAnchor = safeLower(link.anchorText);
        String lowerContext = safeLower(link.contextText);
        String lowerUrl = safeLower(link.url);

        RuleMatcher.Candidate fullCandidate = RuleMatcher.Candidate.ofDiscovery(
                link.anchorText, link.contextText, link.url, durationMs, true);
        String blockedKeyword = findFirstMatch(seed.blockKeywords, fullCandidate);
        if (blockedKeyword != null) {
            return new ScoreResult(true, false, false, Double.NEGATIVE_INFINITY,
                    "命中屏蔽词: " + blockedKeyword);
        }

        // Pure-exclusion rules placed inside preferKeywords (e.g. "纪录片, -预告") act as hard exclusions.
        for (String rule : seed.preferKeywords) {
            if (RuleMatcher.isPureExclusionRule(rule)
                    && !RuleMatcher.matchesSingleRule(rule, fullCandidate)) {
                return new ScoreResult(true, false, false, Double.NEGATIVE_INFINITY,
                        "命中排除规则: " + rule);
            }
        }

        ExplicitMatch explicit = evaluateExplicitPreferences(
                seed.preferKeywords, link.anchorText, link.contextText, link.url,
                lowerAnchor, lowerContext, lowerUrl, durationMs);
        ImplicitMatch implicit = evaluateImplicitWeights(
                lowerAnchor + " " + lowerContext, learnedWeights);

        double structuralBonus = 0.0;
        if (link.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
            structuralBonus += 0.8;
            if (link.hasDurationHint) {
                structuralBonus += 1.2;
            }
            if (link.hasThumbnailHint) {
                structuralBonus += 0.6;
            }
        } else if (link.kind == ExtractedLink.LinkKind.CATEGORY) {
            if (containsAny(lowerAnchor, GENERIC_HUB_WORDS)) {
                structuralBonus += 0.5;
            }
        }

        double totalScore = explicit.score + implicit.score + structuralBonus;
        boolean hasExplicitPrefs = !seed.preferKeywords.isEmpty();

        // Category/navigation links use a relaxed threshold so generic hubs ("热门/最新") remain explorable.
        boolean shouldFollow = totalScore >= FOLLOW_MIN_SCORE;

        // Preference keywords strongly prioritize matching candidates without starving a site to
        // zero output when list-page thumbnails omit full titles or use different wording.
        boolean shouldSniffVideo = totalScore >= VIDEO_SNIFF_OPEN_THRESHOLD;

        String reason = buildReason(explicit, implicit, link.kind, hasExplicitPrefs);
        return new ScoreResult(false, shouldFollow, shouldSniffVideo,
                explicit.matchedCount > 0, totalScore, reason);
    }

    /**
     * Re-scores a fetched video detail page using its full HTML title and metadata before deciding
     * whether to spend bandwidth sniffing its media stream.
     */
    public static ScoreResult scoreVideoPage(DiscoverySeed seed, String pageUrl, String pageTitle,
                                             String extraContext, Map<String, Double> learnedWeights) {
        return scoreVideoPage(seed, pageUrl, pageTitle, extraContext, -1L, learnedWeights);
    }

    public static ScoreResult scoreVideoPage(DiscoverySeed seed, String pageUrl, String pageTitle,
                                             String extraContext, long durationMs,
                                             Map<String, Double> learnedWeights) {
        ExtractedLink synthetic = new ExtractedLink(
                pageUrl, pageTitle, extraContext, true, false, ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        return scoreLink(seed, synthetic, durationMs, learnedWeights);
    }

    /**
     * Evaluates a {@link VideoSource} (with known duration if available) for live sorting or preview.
     */
    public static ScoreResult scoreVideoSource(DiscoverySeed seed, VideoSource source,
                                               String extraContext, long durationMs,
                                               Map<String, Double> learnedWeights) {
        if (seed == null || source == null) {
            return new ScoreResult(false, false, false, 0.0, "");
        }
        String url = (source.pageUrl != null && !source.pageUrl.isBlank())
                ? source.pageUrl
                : (source.uri == null ? "" : source.uri.toString());
        if (url.isBlank()) {
            url = "https://local.invalid/";
        }
        return scoreVideoPage(seed, url, source.title, extraContext, durationMs, learnedWeights);
    }

    /**
     * Extracts normalized tokens from Chinese and English titles/context for lightweight implicit learning.
     */
    public static Set<String> extractTerms(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptySet();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Set<String> terms = new LinkedHashSet<>();

        Matcher ascii = ASCII_TOKEN_PATTERN.matcher(lower);
        while (ascii.find() && terms.size() < 24) {
            String token = ascii.group();
            if (!STOP_WORDS.contains(token) && !isAllDigits(token)) {
                terms.add(token);
            }
        }

        Matcher cjk = CJK_RUN_PATTERN.matcher(lower);
        while (cjk.find() && terms.size() < 24) {
            String run = cjk.group();
            if (run.length() <= 4) {
                if (!STOP_WORDS.contains(run)) {
                    terms.add(run);
                }
            } else {
                // For longer CJK phrases, emit sliding 2-char and 3-char chunks to keep matching general.
                for (int i = 0; i + 2 <= run.length() && terms.size() < 24; i += 2) {
                    String bi = run.substring(i, i + 2);
                    if (!STOP_WORDS.contains(bi)) {
                        terms.add(bi);
                    }
                    if (i + 3 <= run.length() && terms.size() < 24) {
                        String tri = run.substring(i, i + 3);
                        if (!STOP_WORDS.contains(tri)) {
                            terms.add(tri);
                        }
                    }
                }
            }
        }
        return terms;
    }

    private static final class ExplicitMatch {
        final double score;
        final int matchedCount;
        final String topKeyword;

        ExplicitMatch(double score, int matchedCount, String topKeyword) {
            this.score = score;
            this.matchedCount = matchedCount;
            this.topKeyword = topKeyword;
        }
    }

    private static final class ImplicitMatch {
        final double score;
        final String topTerm;

        ImplicitMatch(double score, String topTerm) {
            this.score = score;
            this.topTerm = topTerm;
        }
    }

    private static ExplicitMatch evaluateExplicitPreferences(List<String> preferKeywords,
                                                             String anchorText,
                                                             String contextText,
                                                             String url,
                                                             String lowerAnchor,
                                                             String lowerContext,
                                                             String lowerUrl,
                                                             long durationMs) {
        if (preferKeywords == null || preferKeywords.isEmpty()) {
            return new ExplicitMatch(0.0, 0, null);
        }
        double score = 0.0;
        int matchedCount = 0;
        String topKeyword = null;
        RuleMatcher.Candidate anchorOnly = null;
        RuleMatcher.Candidate anchorAndContext = null;
        RuleMatcher.Candidate allFields = null;

        for (String keyword : preferKeywords) {
            if (keyword == null || keyword.isBlank() || RuleMatcher.isPureExclusionRule(keyword)) {
                continue;
            }
            double kwScore = 0.0;
            if (!RuleMatcher.containsCompoundSyntax(keyword)) {
                String lowerKw = keyword.toLowerCase(Locale.ROOT);
                if (lowerAnchor.contains(lowerKw)) {
                    kwScore = EXPLICIT_ANCHOR_SCORE;
                } else if (lowerContext.contains(lowerKw)) {
                    kwScore = EXPLICIT_CONTEXT_SCORE;
                } else if (lowerUrl.contains(lowerKw)) {
                    kwScore = EXPLICIT_URL_SCORE;
                }
            } else {
                if (anchorOnly == null) {
                    anchorOnly = RuleMatcher.Candidate.ofDiscovery(anchorText, "", url, durationMs, false);
                    anchorAndContext = RuleMatcher.Candidate.ofDiscovery(anchorText, contextText, url, durationMs, false);
                    allFields = RuleMatcher.Candidate.ofDiscovery(anchorText, contextText, url, durationMs, true);
                }
                if (RuleMatcher.matchesSingleRule(keyword, anchorOnly)) {
                    kwScore = EXPLICIT_ANCHOR_SCORE;
                } else if (RuleMatcher.matchesSingleRule(keyword, anchorAndContext)) {
                    kwScore = EXPLICIT_CONTEXT_SCORE;
                } else if (RuleMatcher.matchesSingleRule(keyword, allFields)) {
                    kwScore = EXPLICIT_URL_SCORE;
                }
            }
            if (kwScore > 0.0) {
                score += kwScore;
                matchedCount++;
                if (topKeyword == null) {
                    topKeyword = keyword;
                }
            }
        }
        return new ExplicitMatch(score, matchedCount, topKeyword);
    }

    private static ImplicitMatch evaluateImplicitWeights(String lowerText,
                                                         Map<String, Double> learnedWeights) {
        if (lowerText == null || lowerText.isBlank() || learnedWeights == null || learnedWeights.isEmpty()) {
            return new ImplicitMatch(0.0, null);
        }
        double sum = 0.0;
        double bestAbs = 0.0;
        String topTerm = null;
        for (Map.Entry<String, Double> entry : learnedWeights.entrySet()) {
            String term = entry.getKey();
            Double weight = entry.getValue();
            if (term == null || term.isEmpty() || weight == null || weight == 0.0) {
                continue;
            }
            if (lowerText.contains(term)) {
                sum += weight;
                if (Math.abs(weight) > bestAbs) {
                    bestAbs = Math.abs(weight);
                    topTerm = term;
                }
            }
        }
        double capped = Math.max(IMPLICIT_MIN_CAP, Math.min(IMPLICIT_MAX_CAP, sum));
        return new ImplicitMatch(capped, topTerm);
    }

    private static String findFirstMatch(List<String> keywords, RuleMatcher.Candidate candidate) {
        if (keywords == null || keywords.isEmpty() || candidate == null) {
            return null;
        }
        for (String kw : keywords) {
            if (kw == null || kw.isBlank() || RuleMatcher.isPureExclusionRule(kw)) {
                continue;
            }
            if (RuleMatcher.matchesSingleRule(kw, candidate)) {
                return kw;
            }
        }
        return null;
    }

    private static String buildReason(ExplicitMatch explicit, ImplicitMatch implicit,
                                      ExtractedLink.LinkKind kind, boolean hasExplicitPrefs) {
        if (explicit.topKeyword != null) {
            return "命中偏好: " + explicit.topKeyword;
        }
        if (implicit.topTerm != null && implicit.score > 0.5) {
            return "隐式偏好: " + implicit.topTerm;
        }
        if (implicit.topTerm != null && implicit.score < -0.5) {
            return "历史不感兴趣: " + implicit.topTerm;
        }
        if (!hasExplicitPrefs && kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
            return "常规视频候选";
        }
        if (kind == ExtractedLink.LinkKind.CATEGORY) {
            return "分类/列表入口";
        }
        return "待探索链接";
    }

    private static boolean containsAny(String text, String[] words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllDigits(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String safeLower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
