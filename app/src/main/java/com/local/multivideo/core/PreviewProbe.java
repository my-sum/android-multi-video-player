package com.local.multivideo.core;

import com.local.multivideo.cache.HlsPlaylistParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java helpers for thumbnail frame analysis, probe timestamp selection,
 * and lightweight single-segment HLS inspection/decryption.
 */
final class PreviewProbe {
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern METHOD_ATTR = Pattern.compile("METHOD=([^,\\s]+)");
    private static final Pattern IV_ATTR = Pattern.compile("IV=0[xX]([0-9a-fA-F]+)");
    private static final Pattern MAP_BYTERANGE_ATTR = Pattern.compile("BYTERANGE=\"(\\d+)(?:@(\\d+))?\"");

    private PreviewProbe() {}

    record HlsSegment(
            String url,
            long rangeStart,
            long rangeLength,
            String mapUrl,
            long mapRangeStart,
            long mapRangeLength,
            String keyMethod,
            String keyUrl,
            String keyIvHex,
            long mediaSequence) {
        boolean hasByteRange() {
            return rangeLength > 0 && rangeStart >= 0;
        }

        boolean hasMap() {
            return mapUrl != null && !mapUrl.isBlank();
        }

        boolean isAes128() {
            return "AES-128".equalsIgnoreCase(keyMethod) && keyUrl != null && !keyUrl.isBlank();
        }

        boolean hasUnsupportedEncryption() {
            return keyMethod != null
                    && !keyMethod.isBlank()
                    && !"NONE".equalsIgnoreCase(keyMethod)
                    && !"AES-128".equalsIgnoreCase(keyMethod);
        }
    }

    record HlsProbe(
            boolean isMaster,
            String fastestVariantUrl,
            long durationMs,
            List<HlsSegment> sampleSegments) {}

    static boolean isLikelyHls(String url, String mimeType) {
        if (mimeType != null) {
            String lowerMime = mimeType.toLowerCase(Locale.ROOT);
            if (lowerMime.contains("mpegurl")) {
                return true;
            }
        }
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains(".m3u8")
                || lower.contains("format=m3u8")
                || lower.contains("type=m3u8");
    }

    /**
     * Picks probe timestamps (in microseconds) that avoid common black fade-in frames at t=0.
     */
    static long[] candidateTimestampsUs(long durationMs) {
        if (durationMs <= 0L) {
            return new long[]{1_000_000L, 0L};
        }
        if (durationMs < 2_000L) {
            long mid = (durationMs * 1000L) / 2L;
            return mid > 0L ? new long[]{mid, 0L} : new long[]{0L};
        }
        long first = Math.min(durationMs * 150L, 3_000_000L);
        long second = Math.min(durationMs * 350L, 12_000_000L);
        if (second <= first + 250_000L) {
            return new long[]{first, 0L};
        }
        return new long[]{first, second, 0L};
    }

    static double averageLuma(int[] argbPixels) {
        if (argbPixels == null || argbPixels.length == 0) {
            return 0d;
        }
        long sum = 0L;
        for (int pixel : argbPixels) {
            sum += pixelLuma(pixel);
        }
        return sum / (double) argbPixels.length;
    }

    /**
     * Returns true when a sampled thumbnail frame is essentially pure black or near-black fade-in.
     */
    static boolean isDarkPixels(int[] argbPixels) {
        if (argbPixels == null || argbPixels.length == 0) {
            return true;
        }
        long sum = 0L;
        int max = 0;
        int visibleCount = 0;
        for (int pixel : argbPixels) {
            int luma = pixelLuma(pixel);
            sum += luma;
            if (luma > max) {
                max = luma;
            }
            if (luma >= 32) {
                visibleCount++;
            }
        }
        double avg = sum / (double) argbPixels.length;
        double visibleRatio = visibleCount / (double) argbPixels.length;
        if (avg < 14.0 && max < 45) {
            return true;
        }
        return avg < 18.0 && visibleRatio < 0.05;
    }

    private static int pixelLuma(int argb) {
        int r = (argb >> 16) & 0xff;
        int g = (argb >> 8) & 0xff;
        int b = argb & 0xff;
        return (77 * r + 150 * g + 29 * b) >> 8;
    }

    static HlsProbe parseHlsForThumbnail(String playlistText, String baseUrl) {
        if (playlistText == null || playlistText.isBlank()) {
            return new HlsProbe(false, null, 0L, Collections.emptyList());
        }
        if (HlsPlaylistParser.isMasterPlaylist(playlistText)) {
            List<HlsPlaylistParser.Variant> variants = HlsPlaylistParser.parseMasterVariants(playlistText, baseUrl);
            if (variants.isEmpty()) {
                return new HlsProbe(true, null, 0L, Collections.emptyList());
            }
            HlsPlaylistParser.Variant chosen = variants.get(0);
            for (int i = 1; i < variants.size(); i++) {
                HlsPlaylistParser.Variant candidate = variants.get(i);
                if (candidate.bandwidth > 0L
                        && (chosen.bandwidth <= 0L || candidate.bandwidth < chosen.bandwidth)) {
                    chosen = candidate;
                }
            }
            return new HlsProbe(true, chosen.url, 0L, Collections.emptyList());
        }

        String[] lines = playlistText.split("\\r?\\n");
        long mediaSequence = 0L;
        double totalSeconds = 0d;
        String currentKeyMethod = null;
        String currentKeyUrl = null;
        String currentKeyIv = null;
        String currentMapUrl = null;
        long currentMapStart = -1L;
        long currentMapLength = -1L;
        long pendingRangeStart = -1L;
        long pendingRangeLength = -1L;
        long lastRangeEnd = 0L;

        List<HlsSegment> allSegments = new ArrayList<>();
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    mediaSequence = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                String body = line.substring("#EXTINF:".length()).trim();
                int comma = body.indexOf(',');
                if (comma >= 0) {
                    body = body.substring(0, comma).trim();
                }
                try {
                    double sec = Double.parseDouble(body);
                    if (sec > 0d && Double.isFinite(sec)) {
                        totalSeconds += sec;
                    }
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                Matcher methodMatcher = METHOD_ATTR.matcher(line);
                currentKeyMethod = methodMatcher.find() ? methodMatcher.group(1).trim() : null;
                if ("NONE".equalsIgnoreCase(currentKeyMethod)) {
                    currentKeyUrl = null;
                    currentKeyIv = null;
                } else {
                    Matcher uriMatcher = URI_ATTR.matcher(line);
                    currentKeyUrl = uriMatcher.find()
                            ? resolvePath(baseUrl, uriMatcher.group(1))
                            : null;
                    Matcher ivMatcher = IV_ATTR.matcher(line);
                    currentKeyIv = ivMatcher.find() ? ivMatcher.group(1) : null;
                }
                continue;
            }
            if (line.startsWith("#EXT-X-MAP:")) {
                Matcher uriMatcher = URI_ATTR.matcher(line);
                currentMapUrl = uriMatcher.find() ? resolvePath(baseUrl, uriMatcher.group(1)) : null;
                Matcher br = MAP_BYTERANGE_ATTR.matcher(line);
                if (br.find()) {
                    try {
                        currentMapLength = Long.parseLong(br.group(1));
                        currentMapStart = br.group(2) != null ? Long.parseLong(br.group(2)) : 0L;
                    } catch (NumberFormatException ignored) {
                        currentMapStart = -1L;
                        currentMapLength = -1L;
                    }
                } else {
                    currentMapStart = -1L;
                    currentMapLength = -1L;
                }
                continue;
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                String spec = line.substring("#EXT-X-BYTERANGE:".length()).trim();
                int at = spec.indexOf('@');
                try {
                    if (at > 0) {
                        pendingRangeLength = Long.parseLong(spec.substring(0, at).trim());
                        pendingRangeStart = Long.parseLong(spec.substring(at + 1).trim());
                    } else {
                        pendingRangeLength = Long.parseLong(spec);
                        pendingRangeStart = lastRangeEnd;
                    }
                    lastRangeEnd = pendingRangeStart + pendingRangeLength;
                } catch (NumberFormatException ignored) {
                    pendingRangeStart = -1L;
                    pendingRangeLength = -1L;
                }
                continue;
            }
            if (line.startsWith("#")) {
                continue;
            }
            String resolved = resolvePath(baseUrl, line);
            if (!resolved.isBlank()) {
                long seq = mediaSequence + allSegments.size();
                allSegments.add(new HlsSegment(
                        resolved,
                        pendingRangeStart,
                        pendingRangeLength,
                        currentMapUrl,
                        currentMapStart,
                        currentMapLength,
                        currentKeyMethod,
                        currentKeyUrl,
                        currentKeyIv,
                        seq));
            }
            pendingRangeStart = -1L;
            pendingRangeLength = -1L;
        }

        List<HlsSegment> samples = new ArrayList<>(2);
        if (!allSegments.isEmpty()) {
            // Prefer segment 1 (when at least 3 segments exist) to skip common black intros,
            // falling back to segment 0 if needed.
            int preferred = allSegments.size() >= 3 ? 1 : 0;
            samples.add(allSegments.get(preferred));
            if (preferred != 0) {
                samples.add(allSegments.get(0));
            }
        }
        return new HlsProbe(false, null, Math.round(totalSeconds * 1000d), Collections.unmodifiableList(samples));
    }

    private static String resolvePath(String baseUrl, String ref) {
        if (ref == null || ref.isBlank()) {
            return "";
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            return ref.trim();
        }
        return HlsPlaylistParser.resolveUrl(baseUrl, ref);
    }

    /**
     * Decrypts an HLS AES-128 CBC segment (supports truncated partial downloads via NoPadding fallback).
     */
    static byte[] decryptAes128Cbc(byte[] encrypted, byte[] key16, String ivHex, long mediaSequence, boolean truncated)
            throws Exception {
        if (encrypted == null || encrypted.length < 16 || key16 == null || key16.length != 16) {
            return null;
        }
        byte[] iv = buildIv(ivHex, mediaSequence);
        SecretKeySpec keySpec = new SecretKeySpec(key16, "AES");
        IvParameterSpec ivSpec = new IvParameterSpec(iv);
        if (!truncated && encrypted.length % 16 == 0) {
            try {
                Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
                return cipher.doFinal(encrypted);
            } catch (Exception ignored) {
                // Fall back to NoPadding when trailing padding is missing or non-standard.
            }
        }
        int aligned = encrypted.length & ~15;
        if (aligned <= 0) {
            return null;
        }
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
        return cipher.doFinal(encrypted, 0, aligned);
    }

    static byte[] buildIv(String ivHex, long mediaSequence) {
        byte[] iv = new byte[16];
        if (ivHex != null && !ivHex.isBlank()) {
            String clean = ivHex.trim();
            if (clean.startsWith("0x") || clean.startsWith("0X")) {
                clean = clean.substring(2);
            }
            if (clean.length() > 32) {
                clean = clean.substring(clean.length() - 32);
            }
            while (clean.length() < 32) {
                clean = "0" + clean;
            }
            for (int i = 0; i < 16; i++) {
                int hi = Character.digit(clean.charAt(i * 2), 16);
                int lo = Character.digit(clean.charAt(i * 2 + 1), 16);
                iv[i] = (byte) ((Math.max(0, hi) << 4) | Math.max(0, lo));
            }
            return iv;
        }
        long seq = Math.max(0L, mediaSequence);
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (seq & 0xffL);
            seq >>>= 8;
        }
        return iv;
    }
}
