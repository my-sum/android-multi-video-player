package com.local.multivideo.discovery;

import com.local.multivideo.sniffer.HttpPageVideoExtractor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java 3-layer heuristic engine ("hard exclusion + feature scoring + waterfall summary")
 * shared by both {@link HttpHtmlLinkExtractor} and {@link WebViewJsLinkExtractor}:
 *
 * <ol>
 *   <li><b>Layer 1 (Hard exclusion):</b> drops empty/non-HTTP links, static assets, obvious
 *       non-video paths ({@code login/register/about/privacy/ads/...}), and bare nav links without
 *       thumbnail/duration signals.</li>
 *   <li><b>Layer 2 (Feature scoring):</b> scores "how video-like is this link" (thumbnail +20,
 *       duration +30, video URL hint +20, cluster promotion +25, nav chrome -40, spam/ad penalty
 *       -100) and computes Top-N per-page candidate selection.</li>
 *   <li><b>Layer 3 (Waterfall description):</b> prefers detail-page {@code meta description /
 *       og:description}, falls back to list-page {@code img alt / link title}, and finally takes
 *       the first 60 characters of cleaned card text.</li>
 * </ol>
 */
public final class LinkHeuristicScorer {
    public static final int SCORE_DIRECT_MEDIA = 80;
    public static final int SCORE_HAS_THUMB = 20;
    public static final int SCORE_HAS_DURATION = 30;
    public static final int SCORE_VIDEO_URL_HINT = 20;
    public static final int SCORE_DESCRIPTIVE_TITLE = 5;
    public static final int SCORE_CLUSTER_PROMOTED = 25;
    public static final int SCORE_NAV_CHROME_PENALTY = -40;
    public static final int SCORE_CATEGORY_URL_PENALTY = -35;
    public static final int SCORE_HEAVY_NOISE_PENALTY = -100;
    public static final int SCORE_SOFT_NOISE_PENALTY = -15;

    public static final int VIDEO_CANDIDATE_SCORE_THRESHOLD = 30;
    public static final int MAX_CARD_FALLBACK_SUMMARY_CHARS = 60;
    public static final int MAX_META_DESCRIPTION_CHARS = 160;

    static final Pattern DURATION_HINT_PATTERN = Pattern.compile(
            "(?<!\\d)(?:\\d{1,2}:)?\\d{1,2}:\\d{2}(?!\\d)");
    private static final Pattern DIGITS_ONLY_PATTERN = Pattern.compile("^\\d+$");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    private static final String[] HARD_EXCLUDED_PATH_KEYWORDS = {
            "/login", "/signin", "/sign-in", "/logout", "/register", "/signup", "/sign-up",
            "/account", "/settings", "/privacy", "/terms", "/about", "/contact", "/help",
            "/feedback", "/download", "/app", "/cart", "/checkout", "/comment", "/report",
            "/ads", "/ad/", "/promo", "/sponsor", "/banner", "/vip", "/pay", "/recharge",
            "/notice", "/faq", "/sitemap", "/disclaimer", "/dmca", "/copyright"
    };

    private static final String[] IGNORED_EXTENSIONS = {
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg", ".ico", ".avif",
            ".css", ".js", ".mjs", ".json", ".xml", ".rss", ".atom", ".pdf", ".zip",
            ".rar", ".7z", ".apk", ".exe", ".dmg", ".woff", ".woff2", ".ttf", ".eot",
            ".mp3", ".aac", ".wav", ".ogg", ".flac"
    };

    private static final String[] VIDEO_PATH_HINTS = {
            "/video/", "/video-", "/videos/", "/watch", "/play/", "/play-", "/play?",
            "/vod/", "/vod-", "/vodplay/", "/voddetail/", "/v/", "/v-", "/av", "/bv",
            "/movie/", "/movies/", "/episode/", "/ep/", "/media/", "/detail/", "/detail-",
            "/view/", "/view-", "/clip/", "/shorts/", "/reel/", "/reels/", "/film/",
            "/anime/", "/drama/", "/tv/", "/show/"
    };

    private static final String[] CATEGORY_PATH_HINTS = {
            "/category", "/categories", "/cat/", "/tag/", "/tags/", "/channel", "/channels",
            "/list", "/type/", "/types/", "/sort/", "/topic", "/topics", "/column",
            "/search", "/hot", "/new", "/latest", "/popular", "/trending", "/recommend",
            "/rank", "/ranking", "/top", "/explore", "/discover", "/page/"
    };

    private static final String[] CATEGORY_TEXT_HINTS = {
            "分类", "频道", "分区", "标签", "合集", "专题", "热门", "最新", "推荐", "排行",
            "全部", "更多", "下一页", "下页", "上一页", "首页", "精选",
            "category", "categories", "channel", "tag", "trending", "popular",
            "latest", "recent", "next", "more", "all", "explore"
    };

    private static final String[] TRIVIAL_NAV_CHROME_TEXTS = {
            "首页", "主页", "登录", "登陆", "注册", "关于", "关于我们", "联系我们",
            "隐私", "隐私政策", "条款", "免责声明", "帮助", "反馈", "下载app",
            "下载客户端", "客户端", "投稿", "充值", "开通vip", "返回顶部",
            "home", "login", "sign in", "sign up", "register", "about", "privacy",
            "terms", "contact", "help", "download", "app"
    };

    private static final String[] HEAVY_NOISE_TERMS = {
            "广告", "推广", "赞助", "下载app", "app下载", "下载客户端", "扫码下载",
            "官方下载", "立即下载", "免费下载app", "博彩", "开户", "澳门", "葡京",
            "棋牌", "贷款", "借钱", "广告位", "招商合作",
            "advertisement", "sponsored", "download app", "install app"
    };

    private static final String[] SOFT_NOISE_TERMS = {
            "合集", "专题", "下载"
    };

    public static final class Classification {
        public final ExtractedLink.LinkKind kind;
        public final int videoFeatureScore;

        public Classification(ExtractedLink.LinkKind kind, int videoFeatureScore) {
            this.kind = kind == null ? ExtractedLink.LinkKind.UNKNOWN : kind;
            this.videoFeatureScore = videoFeatureScore;
        }
    }

    private LinkHeuristicScorer() {}

    /**
     * Layer 1: Hard URL exclusion (extensions + obvious non-video paths).
     */
    public static boolean shouldExcludeUrl(String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        String lower = url.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return true;
        }
        int queryIdx = lower.indexOf('?');
        String pathPart = queryIdx >= 0 ? lower.substring(0, queryIdx) : lower;
        for (String ext : IGNORED_EXTENSIONS) {
            if (pathPart.endsWith(ext)) {
                return true;
            }
        }
        for (String ignored : HARD_EXCLUDED_PATH_KEYWORDS) {
            if (pathPart.contains(ignored)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Layer 1: Drops bare, non-image, non-category/video links whose text is < 2 chars or pure
     * site-chrome navigation (while protecting pure-image video cards and category/pagination links).
     */
    public static boolean shouldExcludeLink(String url, String anchorText,
                                            boolean hasThumb, boolean hasDuration,
                                            boolean inNavChrome) {
        if (shouldExcludeUrl(url)) {
            return true;
        }
        if (hasThumb || hasDuration) {
            return false;
        }
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        if (hasVideoUrlHint(lowerUrl) || HttpPageVideoExtractor.looksLikeMediaUrl(url)) {
            return false;
        }
        String trimmed = cleanWhitespace(anchorText);
        if (hasCategoryUrlHint(lowerUrl)) {
            // Keep pagination/category links even if text is short (e.g. "2", "更多"), except bare chrome.
            return inNavChrome && isTrivialChromeText(trimmed);
        }
        if (trimmed.length() < 2) {
            return true;
        }
        return inNavChrome && isTrivialChromeText(trimmed);
    }

    /**
     * Layer 2a: Pure "how video-like is this link" structural score (without noise penalty, so
     * {@link InterestMatcher} can apply user-preference-aware noise penalties without double counting).
     */
    public static int scoreVideoFeatures(String url, String anchorText,
                                         boolean hasDuration, boolean hasThumb,
                                         boolean inNavChrome) {
        String safeUrl = url == null ? "" : url.trim();
        String lowerUrl = safeUrl.toLowerCase(Locale.ROOT);
        String trimmedText = cleanWhitespace(anchorText);
        String lowerText = trimmedText.toLowerCase(Locale.ROOT);

        boolean directMedia = HttpPageVideoExtractor.looksLikeMediaUrl(safeUrl);
        boolean videoUrlHint = hasVideoUrlHint(lowerUrl);
        boolean categoryUrlHint = hasCategoryUrlHint(lowerUrl);
        boolean categoryTextHint = !hasThumb && isShortCategoryText(lowerText);

        int score = 0;
        if (directMedia) {
            score += SCORE_DIRECT_MEDIA;
        } else if (videoUrlHint) {
            score += SCORE_VIDEO_URL_HINT;
        }
        if (hasThumb) {
            score += SCORE_HAS_THUMB;
        }
        if (hasDuration) {
            score += SCORE_HAS_DURATION;
        }
        if (!inNavChrome && !categoryTextHint && isDescriptiveTitle(trimmedText)) {
            score += SCORE_DESCRIPTIVE_TITLE;
        }
        if (inNavChrome && !hasDuration && !directMedia) {
            score += SCORE_NAV_CHROME_PENALTY;
        }
        if (categoryUrlHint && !videoUrlHint && !directMedia) {
            score += SCORE_CATEGORY_URL_PENALTY;
        }
        return score;
    }

    /**
     * Layer 2a: Computes "how likely is this link a video" score and derives its {@link ExtractedLink.LinkKind}.
     */
    public static Classification classifyAndScore(String url, String anchorText, String contextText,
                                                  boolean hasDuration, boolean hasThumb,
                                                  boolean inNavChrome) {
        String safeUrl = url == null ? "" : url.trim();
        String lowerUrl = safeUrl.toLowerCase(Locale.ROOT);
        String trimmedText = cleanWhitespace(anchorText);
        String lowerText = trimmedText.toLowerCase(Locale.ROOT);

        boolean directMedia = HttpPageVideoExtractor.looksLikeMediaUrl(safeUrl);
        boolean videoUrlHint = hasVideoUrlHint(lowerUrl);
        boolean categoryUrlHint = hasCategoryUrlHint(lowerUrl);
        boolean categoryTextHint = !hasThumb && isShortCategoryText(lowerText);

        int featureScore = scoreVideoFeatures(safeUrl, trimmedText, hasDuration, hasThumb, inNavChrome);
        int noisePenalty = computeNoisePenalty(safeUrl, trimmedText, contextText, null);
        int combinedScore = featureScore + noisePenalty;

        if (noisePenalty <= SCORE_HEAVY_NOISE_PENALTY) {
            return new Classification(ExtractedLink.LinkKind.UNKNOWN, featureScore);
        }
        if (directMedia) {
            return new Classification(ExtractedLink.LinkKind.VIDEO_CANDIDATE, featureScore);
        }
        if (categoryUrlHint && !videoUrlHint && !(hasDuration && hasThumb)) {
            return new Classification(ExtractedLink.LinkKind.CATEGORY, featureScore);
        }
        if (combinedScore >= VIDEO_CANDIDATE_SCORE_THRESHOLD) {
            return new Classification(ExtractedLink.LinkKind.VIDEO_CANDIDATE, featureScore);
        }
        if (videoUrlHint && !inNavChrome && !categoryUrlHint) {
            return new Classification(ExtractedLink.LinkKind.VIDEO_CANDIDATE, Math.max(featureScore, SCORE_VIDEO_URL_HINT));
        }
        if (categoryTextHint) {
            return new Classification(ExtractedLink.LinkKind.CATEGORY, featureScore);
        }
        return new Classification(ExtractedLink.LinkKind.UNKNOWN, featureScore);
    }

    /**
     * Computes built-in spam/ad/low-value penalty for a link.
     * Any term explicitly requested in {@code userPreferKeywords} is exempt from soft penalties.
     */
    public static int computeNoisePenalty(String url, String anchorText, String contextText,
                                          List<String> userPreferKeywords) {
        String lowerAnchor = safeLower(anchorText);
        String lowerUrl = safeLower(url);
        String lowerContext = safeLower(contextText);
        String anchorAndUrl = lowerAnchor + " " + lowerUrl;

        for (String term : HEAVY_NOISE_TERMS) {
            if (isExplicitlyPreferred(term, userPreferKeywords)) {
                continue;
            }
            if (anchorAndUrl.contains(term)) {
                return SCORE_HEAVY_NOISE_PENALTY;
            }
            // Only apply context-level ad hit for unambiguous ad words to avoid neighbor card spillover
            if ((term.equals("广告") || term.equals("advertisement") || term.equals("sponsored")
                    || term.equals("下载app") || term.equals("app下载") || term.equals("扫码下载"))
                    && lowerContext.contains(term) && lowerAnchor.length() < 8) {
                return SCORE_HEAVY_NOISE_PENALTY;
            }
        }

        int softPenalty = 0;
        for (String term : SOFT_NOISE_TERMS) {
            if (isExplicitlyPreferred(term, userPreferKeywords)) {
                continue;
            }
            if (lowerAnchor.contains(term)) {
                softPenalty = Math.min(softPenalty, SCORE_SOFT_NOISE_PENALTY);
            }
        }
        return softPenalty;
    }

    public static boolean hasDurationHint(String textA, String textB) {
        return (textA != null && DURATION_HINT_PATTERN.matcher(textA).find())
                || (textB != null && DURATION_HINT_PATTERN.matcher(textB).find());
    }

    public static boolean hasVideoUrlHint(String lowerUrl) {
        if (lowerUrl == null || lowerUrl.isEmpty()) {
            return false;
        }
        for (String hint : VIDEO_PATH_HINTS) {
            if (lowerUrl.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasCategoryUrlHint(String lowerUrl) {
        if (lowerUrl == null || lowerUrl.isEmpty()) {
            return false;
        }
        for (String hint : CATEGORY_PATH_HINTS) {
            if (lowerUrl.contains(hint)) {
                return true;
            }
        }
        return lowerUrl.contains("page=") || lowerUrl.contains("p=") || lowerUrl.contains("cat=")
                || lowerUrl.contains("cid=") || lowerUrl.contains("tag=");
    }

    /**
     * Layer 3 (list-page stage): picks list-page summary using waterfall priority:
     * <ol>
     *   <li>Image {@code alt} or link {@code title}/{@code aria-label}</li>
     *   <li>Dedicated card description text</li>
     *   <li>First {@value #MAX_CARD_FALLBACK_SUMMARY_CHARS} chars of cleaned card text</li>
     * </ol>
     */
    public static String resolveListSummary(String altOrTitle, String cardDesc,
                                            String cardText, String anchorText) {
        String p1 = cleanWhitespace(altOrTitle);
        if (p1.length() >= 4 && !p1.equalsIgnoreCase(cleanWhitespace(anchorText))) {
            return truncate(p1, MAX_META_DESCRIPTION_CHARS);
        }
        String p2 = cleanWhitespace(cardDesc);
        if (p2.length() >= 4) {
            return truncate(p2, MAX_META_DESCRIPTION_CHARS);
        }
        if (p1.length() >= 2) {
            return truncate(p1, MAX_META_DESCRIPTION_CHARS);
        }
        String p3 = cleanWhitespace(cardText);
        if (!p3.isEmpty()) {
            return truncate(p3, MAX_CARD_FALLBACK_SUMMARY_CHARS);
        }
        return truncate(cleanWhitespace(anchorText), MAX_CARD_FALLBACK_SUMMARY_CHARS);
    }

    /**
     * Layer 3 (detail-page stage): final waterfall description selector:
     * <ol>
     *   <li>Detail page {@code <meta name="description">} / {@code og:description}</li>
     *   <li>List page {@code alt} / {@code title} / summary</li>
     *   <li>Fallback truncated card text (first 60 chars)</li>
     * </ol>
     */
    public static String resolveVideoDescription(String detailMetaDescription,
                                                 String listSummaryOrContext,
                                                 String fallbackText) {
        String meta = cleanWhitespace(detailMetaDescription);
        if (meta.length() >= 4) {
            return truncate(meta, MAX_META_DESCRIPTION_CHARS);
        }
        String list = cleanWhitespace(listSummaryOrContext);
        if (!list.isEmpty()) {
            return truncate(list, MAX_META_DESCRIPTION_CHARS);
        }
        String fallback = cleanWhitespace(fallbackText);
        return truncate(fallback, MAX_CARD_FALLBACK_SUMMARY_CHARS);
    }

    /**
     * Extracts {@code <meta name="description">}, {@code <meta property="og:description">}, or
     * {@code <meta name="twitter:description">} from raw HTML.
     */
    public static String extractMetaDescriptionFromHtml(String rawHtml) {
        return truncate(HttpPageVideoExtractor.extractPageDescription(rawHtml), MAX_META_DESCRIPTION_CHARS);
    }

    /**
     * Selects Top-N scored candidates per page (sorted descending by score), keeping video
     * candidates and category/navigation links in separate budgets so low-score clutter never
     * crowds out high-value video pages or category hubs.
     */
    public static List<DiscoveryStore.FrontierCandidate> selectTopCandidates(
            List<DiscoveryStore.FrontierCandidate> candidates,
            int maxVideoCandidates,
            int maxCategoryCandidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<DiscoveryStore.FrontierCandidate> videos = new ArrayList<>();
        List<DiscoveryStore.FrontierCandidate> others = new ArrayList<>();
        for (DiscoveryStore.FrontierCandidate c : candidates) {
            if (c == null || c.link == null) {
                continue;
            }
            if (c.link.kind == ExtractedLink.LinkKind.VIDEO_CANDIDATE) {
                videos.add(c);
            } else {
                others.add(c);
            }
        }
        Comparator<DiscoveryStore.FrontierCandidate> byScoreDesc =
                (a, b) -> Double.compare(b.score, a.score);
        videos.sort(byScoreDesc);
        others.sort(byScoreDesc);

        int vLimit = Math.max(0, Math.min(maxVideoCandidates, videos.size()));
        int oLimit = Math.max(0, Math.min(maxCategoryCandidates, others.size()));
        List<DiscoveryStore.FrontierCandidate> result = new ArrayList<>(vLimit + oLimit);
        for (int i = 0; i < vLimit; i++) {
            result.add(videos.get(i));
        }
        for (int i = 0; i < oLimit; i++) {
            result.add(others.get(i));
        }
        return result;
    }

    /**
     * Splits a multi-word / compound CJK+ASCII preference keyword into sub-tokens for partial
     * keyword matching (Layer 2: full match +50, partial split match +20).
     */
    public static Set<String> splitPreferenceSubTokens(String keyword) {
        return InterestMatcher.extractTerms(keyword);
    }

    private static boolean isDescriptiveTitle(String trimmedText) {
        if (trimmedText.length() < 6) {
            return false;
        }
        return !DIGITS_ONLY_PATTERN.matcher(trimmedText).matches();
    }

    private static boolean isShortCategoryText(String lowerText) {
        if (lowerText.isEmpty() || lowerText.length() > 10) {
            return false;
        }
        for (String hint : CATEGORY_TEXT_HINTS) {
            if (lowerText.equals(hint) || (lowerText.length() <= 6 && lowerText.contains(hint))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTrivialChromeText(String trimmedText) {
        if (trimmedText.isEmpty()) {
            return true;
        }
        String lower = trimmedText.toLowerCase(Locale.ROOT);
        for (String chrome : TRIVIAL_NAV_CHROME_TEXTS) {
            if (lower.equals(chrome)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExplicitlyPreferred(String term, List<String> userPreferKeywords) {
        if (userPreferKeywords == null || userPreferKeywords.isEmpty()) {
            return false;
        }
        for (String kw : userPreferKeywords) {
            if (kw != null && kw.toLowerCase(Locale.ROOT).contains(term)) {
                return true;
            }
        }
        return false;
    }

    static String cleanWhitespace(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return WHITESPACE_PATTERN.matcher(text).replaceAll(" ").trim();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.isEmpty() || maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars).trim();
    }

    private static String decodeBasicEntities(String text) {
        if (text == null) {
            return "";
        }
        return text
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ");
    }

    private static String safeLower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
