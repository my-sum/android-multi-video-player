package com.local.multivideo.archive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, pure-Java compound rule parser and matcher shared by category auto-archiving
 * ({@link VideoCategory}) and discovery scoring ({@code DiscoverySeed} / {@code InterestMatcher}).
 *
 * <p>100% backward compatible with legacy plain keyword lists (e.g. {@code "舞蹈, 教学"} or
 * {@code "航拍 纪录片 4K"}), while seamlessly supporting compound expressions within each
 * comma/newline-separated {@code OR} rule group:
 * <ul>
 *   <li><b>AND ({@code +})</b>: {@code 舞蹈 + 4K} (all terms must match)</li>
 *   <li><b>NOT ({@code -})</b>: {@code 舞蹈 -预告 -花絮} (excludes matching items; a standalone
 *       pure-exclusion rule such as {@code -广告} applies globally to the entire rule list)</li>
 *   <li><b>Regex ({@code /pattern/} or {@code /pattern/i})</b>: invalid regex degrades safely
 *       to non-matching without throwing</li>
 *   <li><b>Domain ({@code site:example.com})</b>: matches media URL or page URL host suffix</li>
 *   <li><b>Duration ({@code dur>=60}, {@code dur<=600}, {@code min>=5}, {@code min<=30})</b>:
 *       strictly evaluated when {@code durationMs > 0}. When duration is unknown
 *       ({@code durationMs <= 0}), duration constraints combined with other positive conditions
 *       do not falsely reject unprobed videos, whereas a duration-only rule requires known
 *       duration so it does not match every unprobed video.</li>
 * </ul>
 */
public final class RuleMatcher {
    public static final class Candidate {
        public final String title;
        public final String extraText;
        public final String mediaUrl;
        public final String pageUrl;
        public final long durationMs;
        public final boolean matchTextInUrl;

        private final String lowerTitle;
        private final String lowerExtra;
        private final String combinedUrl;
        private final String lowerCombinedUrl;
        private final String mediaHost;
        private final String pageHost;

        public Candidate(String title, String extraText, String mediaUrl, String pageUrl,
                         long durationMs, boolean matchTextInUrl) {
            this.title = title == null ? "" : title;
            this.extraText = extraText == null ? "" : extraText;
            this.mediaUrl = mediaUrl == null ? "" : mediaUrl;
            this.pageUrl = pageUrl == null ? "" : pageUrl;
            this.durationMs = durationMs;
            this.matchTextInUrl = matchTextInUrl;

            this.lowerTitle = this.title.toLowerCase(Locale.ROOT);
            this.lowerExtra = this.extraText.toLowerCase(Locale.ROOT);
            if (this.mediaUrl.isEmpty()) {
                this.combinedUrl = this.pageUrl;
            } else if (this.pageUrl.isEmpty() || this.pageUrl.equals(this.mediaUrl)) {
                this.combinedUrl = this.mediaUrl;
            } else {
                this.combinedUrl = this.mediaUrl + " " + this.pageUrl;
            }
            this.lowerCombinedUrl = this.combinedUrl.toLowerCase(Locale.ROOT);
            this.mediaHost = extractHost(this.mediaUrl);
            this.pageHost = extractHost(this.pageUrl);
        }

        public static Candidate ofTitle(String title) {
            return new Candidate(title, "", "", "", -1L, false);
        }

        public static Candidate of(String title, String mediaUrl, String pageUrl, long durationMs) {
            return new Candidate(title, "", mediaUrl, pageUrl, durationMs, false);
        }

        public static Candidate ofDiscovery(String anchorText, String contextText, String url,
                                            long durationMs, boolean matchTextInUrl) {
            return new Candidate(anchorText, contextText, url, url, durationMs, matchTextInUrl);
        }

        public boolean hasAnyContent() {
            return !title.isBlank() || !extraText.isBlank() || !mediaUrl.isBlank() || !pageUrl.isBlank();
        }
    }

    public static final class MatchResult {
        public final boolean matched;
        public final String matchedRule;
        public final boolean rejectedByExclusion;
        public final String rejectedRule;

        private MatchResult(boolean matched, String matchedRule,
                            boolean rejectedByExclusion, String rejectedRule) {
            this.matched = matched;
            this.matchedRule = matchedRule;
            this.rejectedByExclusion = rejectedByExclusion;
            this.rejectedRule = rejectedRule;
        }

        static MatchResult matched(String rule) {
            return new MatchResult(true, rule, false, null);
        }

        static MatchResult rejected(String rule) {
            return new MatchResult(false, null, true, rule);
        }

        static MatchResult noMatch() {
            return new MatchResult(false, null, false, null);
        }
    }

    private enum ClauseKind {
        TEXT,
        REGEX,
        INVALID_REGEX,
        SITE,
        DURATION
    }

    private enum CompareOp {
        GTE,
        LTE,
        GT,
        LT
    }

    private static final class Clause {
        final ClauseKind kind;
        final boolean negated;
        final String value;
        final Pattern pattern;
        final CompareOp op;
        final long durationThresholdMs;

        Clause(ClauseKind kind, boolean negated, String value, Pattern pattern,
               CompareOp op, long durationThresholdMs) {
            this.kind = kind;
            this.negated = negated;
            this.value = value;
            this.pattern = pattern;
            this.op = op;
            this.durationThresholdMs = durationThresholdMs;
        }
    }

    private static final class CompiledRule {
        final String raw;
        final boolean compound;
        final List<Clause> positiveClauses;
        final List<Clause> negativeClauses;
        final List<String> invalidRegexes;
        final boolean hasNonDurationPositive;

        CompiledRule(String raw, boolean compound, List<Clause> positiveClauses,
                     List<Clause> negativeClauses, List<String> invalidRegexes) {
            this.raw = raw;
            this.compound = compound;
            this.positiveClauses = positiveClauses;
            this.negativeClauses = negativeClauses;
            this.invalidRegexes = invalidRegexes;
            boolean nonDur = false;
            for (Clause c : positiveClauses) {
                if (c.kind != ClauseKind.DURATION) {
                    nonDur = true;
                    break;
                }
            }
            this.hasNonDurationPositive = nonDur;
        }

        boolean isPureExclusion() {
            return positiveClauses.isEmpty() && !negativeClauses.isEmpty();
        }
    }

    private static final Pattern DURATION_TOKEN = Pattern.compile(
            "^(dur|min)(>=|<=|>|<)(\\d+(?:\\.\\d+)?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DURATION_INLINE_CHECK = Pattern.compile(
            "(?:^|[\\s+\\-])(?:dur|min)(?:>=|<=|>|<)\\d", Pattern.CASE_INSENSITIVE);
    private static final Pattern SITE_INLINE_CHECK = Pattern.compile(
            "(?:^|[\\s+\\-])site:\\S", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCLUDE_INLINE_CHECK = Pattern.compile(
            "(?:^|[\\s+])-[^\\s+]");
    private static final Pattern REGEX_INLINE_CHECK = Pattern.compile(
            "(?:^|[\\s+\\-])/(?:\\\\.|[^/\\r\\n])+/[imsux]*");

    private static final int MAX_COMPILED_CACHE = 512;
    private static final ConcurrentHashMap<String, CompiledRule> COMPILED_CACHE = new ConcurrentHashMap<>();

    private RuleMatcher() {}

    /**
     * Parses raw rule text into OR-separated rule entries.
     *
     * <p>Major separators ({@code , ， ; ； 、 \r \n}) always split OR groups (except inside
     * {@code /regex/} or {@code "quoted"} spans). Within each segment, if compound syntax
     * ({@code +}, leading {@code -}, {@code /regex/}, {@code site:}, {@code dur}/{@code min})
     * is present, the segment is preserved as one compound rule; otherwise whitespace also
     * splits legacy plain keywords for 100% backward compatibility.
     */
    public static List<String> parseRules(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        List<String> segments = splitMajorSegments(raw);
        List<String> result = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();

        for (String segment : segments) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (containsCompoundSyntax(trimmed)) {
                String normalized = normalizeSpacesOutsideLiterals(trimmed);
                if (!normalized.isEmpty() && seenLower.add(normalized.toLowerCase(Locale.ROOT))) {
                    result.add(normalized);
                }
            } else {
                String[] words = trimmed.split("\\s+");
                for (String w : words) {
                    String clean = w.trim();
                    if (!clean.isEmpty() && seenLower.add(clean.toLowerCase(Locale.ROOT))) {
                        result.add(clean);
                    }
                }
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Returns whether a single rule expression uses compound syntax rather than a plain keyword.
     */
    public static boolean containsCompoundSyntax(String rule) {
        if (rule == null || rule.isBlank()) {
            return false;
        }
        String trimmed = rule.trim();
        if (trimmed.indexOf('+') >= 0) {
            return true;
        }
        if (EXCLUDE_INLINE_CHECK.matcher(trimmed).find()) {
            return true;
        }
        if (SITE_INLINE_CHECK.matcher(trimmed).find()) {
            return true;
        }
        if (DURATION_INLINE_CHECK.matcher(trimmed).find()) {
            return true;
        }
        if (REGEX_INLINE_CHECK.matcher(trimmed).find()) {
            return true;
        }
        // Also recognize an unclosed /pattern attempt so it is safely handled as invalid regex
        // instead of crashing or splitting awkwardly.
        return trimmed.startsWith("/") || trimmed.startsWith("-/") || trimmed.contains(" /") || trimmed.contains(" -/");
    }

    public static boolean isPureExclusionRule(String rule) {
        if (rule == null || rule.isBlank()) {
            return false;
        }
        return compileRule(rule).isPureExclusion();
    }

    public static List<String> findInvalidRegexes(List<String> rules) {
        if (rules == null || rules.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> invalid = new ArrayList<>();
        for (String rule : rules) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            CompiledRule compiled = compileRule(rule);
            invalid.addAll(compiled.invalidRegexes);
        }
        return invalid;
    }

    public static String findFirstMatch(List<String> rules, Candidate candidate) {
        MatchResult res = evaluate(rules, candidate);
        return res.matched ? res.matchedRule : null;
    }

    public static MatchResult evaluate(List<String> rules, Candidate candidate) {
        if (rules == null || rules.isEmpty() || candidate == null || !candidate.hasAnyContent()) {
            return MatchResult.noMatch();
        }
        List<CompiledRule> positiveRules = new ArrayList<>();
        List<CompiledRule> globalExclusions = new ArrayList<>();

        for (String raw : rules) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            CompiledRule compiled = compileRule(raw);
            if (compiled.isPureExclusion()) {
                globalExclusions.add(compiled);
            } else if (!compiled.positiveClauses.isEmpty()) {
                positiveRules.add(compiled);
            }
        }

        // Global pure-exclusion rules reject the candidate immediately if triggered.
        for (CompiledRule excl : globalExclusions) {
            for (Clause c : excl.negativeClauses) {
                if (matchesClause(c, candidate, true)) {
                    return MatchResult.rejected(excl.raw);
                }
            }
        }

        if (positiveRules.isEmpty()) {
            if (!globalExclusions.isEmpty()) {
                return MatchResult.matched(globalExclusions.get(0).raw);
            }
            return MatchResult.noMatch();
        }

        for (CompiledRule rule : positiveRules) {
            if (matchesCompiledRule(rule, candidate)) {
                return MatchResult.matched(rule.raw);
            }
        }
        return MatchResult.noMatch();
    }

    public static boolean matchesSingleRule(String rule, Candidate candidate) {
        if (rule == null || rule.isBlank() || candidate == null || !candidate.hasAnyContent()) {
            return false;
        }
        CompiledRule compiled = compileRule(rule);
        if (compiled.isPureExclusion()) {
            for (Clause c : compiled.negativeClauses) {
                if (matchesClause(c, candidate, true)) {
                    return false;
                }
            }
            return true;
        }
        return matchesCompiledRule(compiled, candidate);
    }

    /**
     * Pure-Java host extraction that works identically on Android runtime and plain JVM tests.
     */
    public static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String s = rawUrl.trim();
        int schemeIdx = s.indexOf("://");
        if (schemeIdx >= 0) {
            s = s.substring(schemeIdx + 3);
        } else if (s.startsWith("//")) {
            s = s.substring(2);
        }
        int end = s.length();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') {
                end = i;
                break;
            }
        }
        String authority = s.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        // Strip port (handling IPv6 brackets safely)
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close > 0) {
                authority = authority.substring(1, close);
            }
        } else {
            int colon = authority.indexOf(':');
            if (colon >= 0) {
                authority = authority.substring(0, colon);
            }
        }
        String host = authority.trim().toLowerCase(Locale.ROOT);
        while (host.startsWith(".")) {
            host = host.substring(1);
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    public static boolean hostMatchesDomain(String host, String domain) {
        if (host == null || host.isEmpty() || domain == null || domain.isEmpty()) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        String d = domain.toLowerCase(Locale.ROOT);
        return h.equals(d) || h.endsWith("." + d);
    }

    // ---- Internal compilation & matching ----

    private static boolean matchesCompiledRule(CompiledRule rule, Candidate candidate) {
        if (rule.positiveClauses.isEmpty()) {
            return false;
        }
        for (Clause pos : rule.positiveClauses) {
            if (!matchesPositiveClause(pos, candidate, rule.hasNonDurationPositive)) {
                return false;
            }
        }
        for (Clause neg : rule.negativeClauses) {
            if (matchesClause(neg, candidate, true)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesPositiveClause(Clause clause, Candidate candidate,
                                                 boolean hasNonDurationPositive) {
        if (clause.kind == ClauseKind.DURATION) {
            if (candidate.durationMs <= 0L) {
                // Do not falsely kill unprobed videos when combined with other positive conditions;
                // require known duration for standalone duration-only rules.
                return hasNonDurationPositive;
            }
            return compareDuration(candidate.durationMs, clause.op, clause.durationThresholdMs);
        }
        return matchesClause(clause, candidate, false);
    }

    private static boolean matchesClause(Clause clause, Candidate candidate, boolean forExclusion) {
        return switch (clause.kind) {
            case TEXT -> candidate.lowerTitle.contains(clause.value)
                    || (!candidate.lowerExtra.isEmpty() && candidate.lowerExtra.contains(clause.value))
                    || (candidate.matchTextInUrl && !candidate.lowerCombinedUrl.isEmpty()
                    && candidate.lowerCombinedUrl.contains(clause.value));
            case REGEX -> clause.pattern != null && (
                    clause.pattern.matcher(candidate.title).find()
                            || (!candidate.extraText.isEmpty() && clause.pattern.matcher(candidate.extraText).find())
                            || (candidate.matchTextInUrl && !candidate.combinedUrl.isEmpty()
                            && clause.pattern.matcher(candidate.combinedUrl).find()));
            case INVALID_REGEX -> false;
            case SITE -> hostMatchesDomain(candidate.mediaHost, clause.value)
                    || hostMatchesDomain(candidate.pageHost, clause.value);
            case DURATION -> {
                if (candidate.durationMs <= 0L) {
                    yield !forExclusion;
                }
                yield compareDuration(candidate.durationMs, clause.op, clause.durationThresholdMs);
            }
        };
    }

    private static boolean compareDuration(long durationMs, CompareOp op, long thresholdMs) {
        return switch (op) {
            case GTE -> durationMs >= thresholdMs;
            case LTE -> durationMs <= thresholdMs;
            case GT -> durationMs > thresholdMs;
            case LT -> durationMs < thresholdMs;
        };
    }

    private static CompiledRule compileRule(String raw) {
        String key = raw.trim();
        CompiledRule cached = COMPILED_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        CompiledRule compiled = doCompileRule(key);
        if (COMPILED_CACHE.size() >= MAX_COMPILED_CACHE) {
            COMPILED_CACHE.clear();
        }
        COMPILED_CACHE.put(key, compiled);
        return compiled;
    }

    private static CompiledRule doCompileRule(String raw) {
        if (!containsCompoundSyntax(raw)) {
            Clause plain = new Clause(ClauseKind.TEXT, false, raw.toLowerCase(Locale.ROOT), null, null, 0L);
            return new CompiledRule(raw, false, Collections.singletonList(plain),
                    Collections.emptyList(), Collections.emptyList());
        }

        List<Clause> positives = new ArrayList<>();
        List<Clause> negatives = new ArrayList<>();
        List<String> invalidRegexes = new ArrayList<>();

        int len = raw.length();
        int i = 0;
        while (i < len) {
            // Skip whitespace and '+' connectors
            while (i < len && (Character.isWhitespace(raw.charAt(i)) || raw.charAt(i) == '+')) {
                i++;
            }
            if (i >= len) {
                break;
            }

            boolean negated = false;
            if (raw.charAt(i) == '-' && i + 1 < len
                    && !Character.isWhitespace(raw.charAt(i + 1)) && raw.charAt(i + 1) != '+') {
                negated = true;
                i++;
            }

            char startCh = raw.charAt(i);
            Clause clause;
            if (startCh == '/') {
                int start = i;
                i++; // skip opening '/'
                StringBuilder body = new StringBuilder();
                boolean closed = false;
                while (i < len) {
                    char ch = raw.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        char next = raw.charAt(i + 1);
                        if (next == '/') {
                            body.append('/');
                        } else {
                            body.append(ch).append(next);
                        }
                        i += 2;
                        continue;
                    }
                    if (ch == '/') {
                        closed = true;
                        i++;
                        break;
                    }
                    body.append(ch);
                    i++;
                }
                StringBuilder flags = new StringBuilder();
                if (closed) {
                    while (i < len && Character.isLetter(raw.charAt(i))) {
                        flags.append(raw.charAt(i));
                        i++;
                    }
                }
                String rawToken = raw.substring(start, i);
                clause = buildRegexClause(rawToken, body.toString(), flags.toString(), closed, negated, invalidRegexes);
            } else if (startCh == '"') {
                i++; // skip opening quote
                StringBuilder quoted = new StringBuilder();
                while (i < len && raw.charAt(i) != '"') {
                    quoted.append(raw.charAt(i));
                    i++;
                }
                if (i < len && raw.charAt(i) == '"') {
                    i++;
                }
                String text = quoted.toString().trim();
                if (text.isEmpty()) {
                    continue;
                }
                clause = new Clause(ClauseKind.TEXT, negated, text.toLowerCase(Locale.ROOT), null, null, 0L);
            } else {
                int start = i;
                while (i < len && !Character.isWhitespace(raw.charAt(i)) && raw.charAt(i) != '+') {
                    i++;
                }
                String token = raw.substring(start, i).trim();
                if (token.isEmpty()) {
                    continue;
                }
                clause = buildTokenClause(token, negated);
            }

            if (clause != null) {
                if (clause.negated) {
                    negatives.add(clause);
                } else {
                    positives.add(clause);
                }
            }
        }

        return new CompiledRule(raw, true,
                Collections.unmodifiableList(positives),
                Collections.unmodifiableList(negatives),
                Collections.unmodifiableList(invalidRegexes));
    }

    private static Clause buildRegexClause(String rawToken, String body, String flags,
                                           boolean closed, boolean negated,
                                           List<String> invalidRegexes) {
        if (!closed || body.isEmpty()) {
            invalidRegexes.add(rawToken);
            return new Clause(ClauseKind.INVALID_REGEX, negated, rawToken, null, null, 0L);
        }
        int flagBits = 0;
        String lowerFlags = flags.toLowerCase(Locale.ROOT);
        if (lowerFlags.indexOf('i') >= 0) {
            flagBits |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        }
        if (lowerFlags.indexOf('m') >= 0) {
            flagBits |= Pattern.MULTILINE;
        }
        if (lowerFlags.indexOf('s') >= 0) {
            flagBits |= Pattern.DOTALL;
        }
        try {
            Pattern compiled = Pattern.compile(body, flagBits);
            return new Clause(ClauseKind.REGEX, negated, rawToken, compiled, null, 0L);
        } catch (IllegalArgumentException e) {
            invalidRegexes.add(rawToken);
            return new Clause(ClauseKind.INVALID_REGEX, negated, rawToken, null, null, 0L);
        }
    }

    private static Clause buildTokenClause(String token, boolean negated) {
        String lower = token.toLowerCase(Locale.ROOT);
        if (lower.startsWith("site:")) {
            String rawDomain = token.substring(5).trim();
            String domain = extractHost(rawDomain);
            if (domain.isEmpty()) {
                return null;
            }
            return new Clause(ClauseKind.SITE, negated, domain, null, null, 0L);
        }
        Matcher durMatcher = DURATION_TOKEN.matcher(token);
        if (durMatcher.matches()) {
            String unit = durMatcher.group(1).toLowerCase(Locale.ROOT);
            String opStr = durMatcher.group(2);
            double value;
            try {
                value = Double.parseDouble(durMatcher.group(3));
            } catch (NumberFormatException ignored) {
                return null;
            }
            long multiplier = "min".equals(unit) ? 60_000L : 1_000L;
            long thresholdMs = Math.round(value * multiplier);
            CompareOp op = switch (opStr) {
                case ">=" -> CompareOp.GTE;
                case "<=" -> CompareOp.LTE;
                case ">" -> CompareOp.GT;
                default -> CompareOp.LT;
            };
            return new Clause(ClauseKind.DURATION, negated, token, null, op, thresholdMs);
        }
        return new Clause(ClauseKind.TEXT, negated, lower, null, null, 0L);
    }

    private static List<String> splitMajorSegments(String raw) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inRegex = false;
        boolean inQuotes = false;
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char ch = raw.charAt(i);
            if (inRegex) {
                current.append(ch);
                if (ch == '\\' && i + 1 < len) {
                    current.append(raw.charAt(++i));
                } else if (ch == '/') {
                    inRegex = false;
                } else if (ch == '\r' || ch == '\n') {
                    inRegex = false;
                    segments.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            if (inQuotes) {
                current.append(ch);
                if (ch == '"') {
                    inQuotes = false;
                }
                continue;
            }
            if (ch == '/' && isRegexStartPosition(raw, i)) {
                inRegex = true;
                current.append(ch);
                continue;
            }
            if (ch == '"') {
                inQuotes = true;
                current.append(ch);
                continue;
            }
            if (isMajorSeparator(ch)) {
                if (current.length() > 0) {
                    segments.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (current.length() > 0) {
            segments.add(current.toString());
        }
        return segments;
    }

    private static boolean isRegexStartPosition(String raw, int idx) {
        if (idx == 0) {
            return true;
        }
        char prev = raw.charAt(idx - 1);
        return Character.isWhitespace(prev) || prev == '+' || prev == '-' || isMajorSeparator(prev);
    }

    private static boolean isMajorSeparator(char ch) {
        return ch == ',' || ch == '，' || ch == ';' || ch == '；' || ch == '、'
                || ch == '\r' || ch == '\n';
    }

    private static String normalizeSpacesOutsideLiterals(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean inRegex = false;
        boolean inQuotes = false;
        boolean lastWasSpace = false;
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char ch = raw.charAt(i);
            if (inRegex) {
                out.append(ch);
                if (ch == '\\' && i + 1 < len) {
                    out.append(raw.charAt(++i));
                } else if (ch == '/') {
                    inRegex = false;
                }
                lastWasSpace = false;
                continue;
            }
            if (inQuotes) {
                out.append(ch);
                if (ch == '"') {
                    inQuotes = false;
                }
                lastWasSpace = false;
                continue;
            }
            if (ch == '/' && isRegexStartPosition(raw, i)) {
                inRegex = true;
                out.append(ch);
                lastWasSpace = false;
                continue;
            }
            if (ch == '"') {
                inQuotes = true;
                out.append(ch);
                lastWasSpace = false;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (!lastWasSpace && out.length() > 0) {
                    out.append(' ');
                    lastWasSpace = true;
                }
            } else {
                out.append(ch);
                lastWasSpace = false;
            }
        }
        return out.toString().trim();
    }
}
