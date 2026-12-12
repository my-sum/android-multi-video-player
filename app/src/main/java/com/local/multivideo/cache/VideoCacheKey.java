package com.local.multivideo.cache;

import android.net.Uri;

import com.local.multivideo.core.VideoSource;
import com.local.multivideo.discovery.UrlNormalizer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Computes stable, filesystem-safe cache keys and formatting helpers.
 */
public final class VideoCacheKey {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private VideoCacheKey() {}

    public static String keyFor(VideoSource source) {
        if (source == null || source.uri == null) {
            return "";
        }
        String raw = source.uri.toString();
        String fingerprint = UrlNormalizer.normalizeMediaFingerprint(raw);
        if (fingerprint.isBlank()) {
            fingerprint = raw.trim().toLowerCase(Locale.ROOT);
        }
        return hashFingerprint(fingerprint);
    }

    public static String hashFingerprint(String normalizedFingerprint) {
        if (normalizedFingerprint == null || normalizedFingerprint.isBlank()) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(normalizedFingerprint.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[32];
            for (int i = 0; i < 16; i++) {
                int v = bytes[i] & 0xff;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0f];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(normalizedFingerprint.hashCode());
        }
    }

    public static String fileExtensionFor(String url, String mimeType) {
        if (mimeType != null) {
            String lowerMime = mimeType.toLowerCase(Locale.ROOT);
            if (lowerMime.contains("webm")) {
                return ".webm";
            }
            if (lowerMime.contains("matroska") || lowerMime.contains("mkv")) {
                return ".mkv";
            }
            if (lowerMime.contains("mp4") || lowerMime.contains("m4v")) {
                return ".mp4";
            }
            if (lowerMime.contains("mpegurl") || lowerMime.contains("m3u8")) {
                return ".m3u8";
            }
        }
        if (url != null) {
            String path = url;
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }
            int h = path.indexOf('#');
            if (h >= 0) {
                path = path.substring(0, h);
            }
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".webm")) return ".webm";
            if (lower.endsWith(".mkv")) return ".mkv";
            if (lower.endsWith(".m4v")) return ".m4v";
            if (lower.endsWith(".mov")) return ".mov";
            if (lower.endsWith(".ts")) return ".ts";
            if (lower.endsWith(".m3u8")) return ".m3u8";
        }
        return ".mp4";
    }

    public static boolean isHlsCandidate(VideoSource source) {
        if (source == null || source.uri == null) {
            return false;
        }
        if ("HLS".equals(source.formatBadge())) {
            return true;
        }
        String mime = source.mimeType == null ? "" : source.mimeType.toLowerCase(Locale.ROOT);
        if (mime.contains("mpegurl") || mime.contains("m3u8")) {
            return true;
        }
        String raw = source.uri.toString().toLowerCase(Locale.ROOT);
        return raw.contains(".m3u8") || raw.contains("format=m3u8");
    }

    public static boolean isDashCandidate(VideoSource source) {
        if (source == null || source.uri == null) {
            return false;
        }
        if ("DASH".equals(source.formatBadge())) {
            return true;
        }
        String mime = source.mimeType == null ? "" : source.mimeType.toLowerCase(Locale.ROOT);
        if (mime.contains("dash+xml")) {
            return true;
        }
        String raw = source.uri.toString().toLowerCase(Locale.ROOT);
        return raw.contains(".mpd");
    }

    public static boolean isHlsContentType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("mpegurl") || lower.contains("m3u8");
    }

    public static String formatBytes(long bytes) {
        if (bytes <= 0) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    public static String safeHost(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host;
        } catch (Exception ignored) {
            return "";
        }
    }
}
