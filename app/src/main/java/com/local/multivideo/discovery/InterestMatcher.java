package com.local.multivideo.discovery;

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
        public final double score;
        public final String reason;

        public ScoreResult(boolean blocked, boolean shouldFollow, boolean shouldSniffVideo,
                           double score, String reason) {
            this.blocked = blocked;
            this.shouldFollow = shouldFollow;
            this.shouldSniffVideo = shouldSniffVideo;
            this.score = score;
            this.reason = reason == null ? "" : reason;
        }
    }

    private static final double EXPLICIT_ANCHOR_SCORE = 5.0;
    private static final double EXPLICIT_CONTEXT_SCORE = 3.0;
    private static final double EXPLICIT_URL_SCORE = 2.0;
    private static final double IMPLICIT_MIN_CAP = -4.0;
    private static final double IMPLICIT_MAX_CAP = 4.5;
    private static final double FOLLOW_MIN_SCORE = -1.5;
    private static final double VIDEO_SNIFF_STRICT_THRESHOLD = 2.5;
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
        if (seed == null || link == null || link.url.isBlank()) {
            return new ScoreResult(true, false, false, Double.NEGATIVE_INFINITY, "无效链接");
        }
        String lowerAnchor = safeLower(link.anchorText);
        String lowerContext = safeLower(link.contextText);
        String lowerUrl = safeLower(link.url);

        String blockedKeyword = findFirstMatch(seed.blockKeywords, lowerAnchor, lowerContext, lowerUrl);
        if (blockedKeyword != null) {
            return new ScoreResult(true, false, false, Double.NEGATIVE_INFINITY,
                    "命中屏蔽词: " + blockedKeyword);
        }

        ExplicitMatch explicit = evaluateExplicitPreferences(
                seed.preferKeywords, lowerAnchor, lowerContext, lowerUrl);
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

        // Video detail sniffing uses a stricter threshold when the user entered explicit preferences.
        boolean shouldSniffVideo;
        if (hasExplicitPrefs) {
            shouldSniffVideo = explicit.matchedCount > 0 || implicit.score >= VIDEO_SNIFF_STRICT_THRESHOLD;
        } else {
            shouldSniffVideo = totalScore >= VIDEO_SNIFF_OPEN_THRESHOLD;
        }

        String reason = buildReason(explicit, implicit, link.kind, hasExplicitPrefs);
        return new ScoreResult(false, shouldFollow, shouldSniffVideo, totalScore, reason);
    }

    /**
     * Re-scores a fetched video detail page using its full HTML title and metadata before deciding
     * whether to spend bandwidth sniffing its media stream.
     */
    public static ScoreResult scoreVideoPage(DiscoverySeed seed, String pageUrl, String pageTitle,
                                             String extraContext, Map<String, Double> learnedWeights) {
        ExtractedLink synthetic = new ExtractedLink(
                pageUrl, pageTitle, extraContext, true, false, ExtractedLink.LinkKind.VIDEO_CANDIDATE);
        return scoreLink(seed, synthetic, learnedWeights);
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
                                                             String lowerAnchor,
                                                             String lowerContext,
                                                             String lowerUrl) {
        if (preferKeywords == null || preferKeywords.isEmpty()) {
            return new ExplicitMatch(0.0, 0, null);
        }
        double score = 0.0;
        int matchedCount = 0;
        String topKeyword = null;
        for (String keyword : preferKeywords) {
            String lowerKw = keyword.toLowerCase(Locale.ROOT);
            double kwScore = 0.0;
            if (lowerAnchor.contains(lowerKw)) {
                kwScore = EXPLICIT_ANCHOR_SCORE;
            } else if (lowerContext.contains(lowerKw)) {
                kwScore = EXPLICIT_CONTEXT_SCORE;
            } else if (lowerUrl.contains(lowerKw)) {
                kwScore = EXPLICIT_URL_SCORE;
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

    private static String findFirstMatch(List<String> keywords,
                                         String lowerAnchor, String lowerContext, String lowerUrl) {
        if (keywords == null || keywords.isEmpty()) {
            return null;
        }
        for (String kw : keywords) {
            String lowerKw = kw.toLowerCase(Locale.ROOT);
            if (lowerAnchor.contains(lowerKw) || lowerContext.contains(lowerKw) || lowerUrl.contains(lowerKw)) {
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
