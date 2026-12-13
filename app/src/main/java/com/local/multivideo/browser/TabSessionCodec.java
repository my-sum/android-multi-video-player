package com.local.multivideo.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java JSON serializer/deserializer for browser tab sessions.
 * Deliberately free of Android framework dependencies so it can be unit-tested on the JVM.
 */
final class TabSessionCodec {
    static final int MAX_SAVED_TABS = 16;

    static final class TabRecord {
        final String url;
        final String title;
        final boolean desktopMode;
        final boolean incognito;

        TabRecord(String url, String title, boolean desktopMode) {
            this(url, title, desktopMode, false);
        }

        TabRecord(String url, String title, boolean desktopMode, boolean incognito) {
            this.url = url == null ? "" : url.trim();
            this.title = title == null ? "" : title.trim();
            this.desktopMode = desktopMode;
            this.incognito = incognito;
        }
    }

    static final class TabSession {
        static final TabSession EMPTY = new TabSession(Collections.emptyList(), -1);

        final List<TabRecord> tabs;
        final int activeIndex;

        TabSession(List<TabRecord> tabs, int activeIndex) {
            if (tabs == null || tabs.isEmpty()) {
                this.tabs = Collections.emptyList();
                this.activeIndex = -1;
            } else {
                this.tabs = Collections.unmodifiableList(new ArrayList<>(tabs));
                this.activeIndex = Math.max(0, Math.min(activeIndex, this.tabs.size() - 1));
            }
        }
    }

    private TabSessionCodec() {}

    static boolean isPersistableUrl(String url) {
        if (url == null) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty() || "about:blank".equalsIgnoreCase(trimmed)) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    static String encode(List<TabRecord> inputTabs, int activeIndex) {
        List<TabRecord> kept = new ArrayList<>();
        int mappedActive = -1;

        if (inputTabs != null) {
            for (int i = 0; i < inputTabs.size(); i++) {
                TabRecord rec = inputTabs.get(i);
                if (rec == null || rec.incognito || !isPersistableUrl(rec.url)) {
                    continue;
                }
                if (i == activeIndex) {
                    mappedActive = kept.size();
                }
                kept.add(new TabRecord(rec.url, rec.title, rec.desktopMode, false));
            }
        }

        if (kept.isEmpty()) {
            return "{\"version\":1,\"activeIndex\":-1,\"tabs\":[]}";
        }

        if (mappedActive < 0) {
            mappedActive = Math.max(0, Math.min(activeIndex, kept.size() - 1));
        }

        if (kept.size() > MAX_SAVED_TABS) {
            int start;
            if (mappedActive >= MAX_SAVED_TABS) {
                start = mappedActive - MAX_SAVED_TABS + 1;
                mappedActive = MAX_SAVED_TABS - 1;
            } else {
                start = 0;
            }
            kept = new ArrayList<>(kept.subList(start, start + MAX_SAVED_TABS));
        }

        StringBuilder sb = new StringBuilder(128 + kept.size() * 96);
        sb.append("{\"version\":1,\"activeIndex\":").append(mappedActive).append(",\"tabs\":[");
        for (int i = 0; i < kept.size(); i++) {
            TabRecord r = kept.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"url\":");
            appendJsonString(sb, r.url);
            sb.append(",\"title\":");
            appendJsonString(sb, r.title);
            sb.append(",\"desktop\":").append(r.desktopMode ? "true" : "false").append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    static TabSession decode(String json) {
        if (json == null || json.isBlank()) {
            return TabSession.EMPTY;
        }
        Object parsed;
        try {
            JsonParser parser = new JsonParser(json);
            parsed = parser.parseValue();
            parser.skipWhitespace();
            if (!parser.isAtEnd()) {
                return TabSession.EMPTY;
            }
        } catch (RuntimeException ignored) {
            return TabSession.EMPTY;
        }

        if (!(parsed instanceof Map<?, ?> root)) {
            return TabSession.EMPTY;
        }
        Object tabsObj = root.get("tabs");
        if (!(tabsObj instanceof List<?> rawTabs) || rawTabs.isEmpty()) {
            return TabSession.EMPTY;
        }

        int rawActive = asInt(root.get("activeIndex"), 0);
        List<TabRecord> restored = new ArrayList<>();
        int mappedActive = -1;

        for (int i = 0; i < rawTabs.size(); i++) {
            Object item = rawTabs.get(i);
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            if (asBoolean(map.get("incognito"), false)) {
                continue;
            }
            String url = asString(map.get("url"));
            if (!isPersistableUrl(url)) {
                continue;
            }
            String title = asString(map.get("title"));
            boolean desktop = asBoolean(map.get("desktop"), false);
            if (i == rawActive) {
                mappedActive = restored.size();
            }
            restored.add(new TabRecord(url, title, desktop, false));
            if (restored.size() >= MAX_SAVED_TABS) {
                break;
            }
        }

        if (restored.isEmpty()) {
            return TabSession.EMPTY;
        }
        int finalActive = mappedActive >= 0
                ? mappedActive
                : Math.max(0, Math.min(rawActive, restored.size() - 1));
        return new TabSession(restored, finalActive);
    }

    private static void appendJsonString(StringBuilder sb, String raw) {
        sb.append('"');
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : "";
    }

    private static boolean asBoolean(Object value, boolean fallback) {
        return value instanceof Boolean b ? b : fallback;
    }

    private static int asInt(Object value, int fallback) {
        if (value instanceof Number n) {
            long lv = n.longValue();
            if (lv < Integer.MIN_VALUE) {
                return Integer.MIN_VALUE;
            }
            if (lv > Integer.MAX_VALUE) {
                return Integer.MAX_VALUE;
            }
            return (int) lv;
        }
        return fallback;
    }

    /** Minimal strict RFC-8259 JSON parser for pure-JVM compatibility without org.json. */
    private static final class JsonParser {
        private final String src;
        private int pos;

        JsonParser(String src) {
            this.src = src;
        }

        boolean isAtEnd() {
            return pos >= src.length();
        }

        void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWhitespace();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char: " + c);
                }
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key");
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':'");
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWhitespace();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated object");
                }
                char next = src.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}'");
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated array");
                }
                char next = src.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']'");
                }
            }
        }

        private String parseString() {
            pos++; // opening '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            String hex = src.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape: " + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Object parseLiteral(String literal, Object value) {
            if (src.startsWith(literal, pos)) {
                pos += literal.length();
                return value;
            }
            throw new IllegalArgumentException("Expected " + literal);
        }

        private Number parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
        }
    }
}
