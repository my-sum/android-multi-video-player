package com.local.multivideo.discovery;

import android.net.Uri;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Normalizes webpage URLs and media stream URLs into stable deduplication keys.
 *
 * <p>Crucially separates:
 * <ul>
 *   <li>{@link #normalizePageUrl(String)} — strips fragments and analytics/share tracking params.</li>
 *   <li>{@link #normalizeMediaFingerprint(String)} — strips dynamic auth/expiry tokens commonly
 *       attached to HLS/MP4 CDN URLs so the same video is not collected repeatedly.</li>
 * </ul>
 */
public final class UrlNormalizer {
    private static final Set<String> TRACKING_PARAMS = new HashSet<>(Arrays.asList(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
            "spm", "spm_id_from", "from", "from_source", "ref", "referer", "referrer",
            "share_id", "share_source", "share_medium", "share_session_id", "share_from",
            "fbclid", "gclid", "msclkid", "ttclid", "yclid", "igshid",
            "vd_source", "buvid", "is_story_h5", "mid", "p_id", "timestamp", "_t", "t"
    ));

    private static final Set<String> EPHEMERAL_MEDIA_PARAMS = new HashSet<>(Arrays.asList(
            "token", "access_token", "auth", "auth_key", "key", "sign", "sig", "signature",
            "expires", "expire", "exp", "e", "ts", "timestamp", "t", "st", "et",
            "hdnts", "hdnea", "policy", "key-pair-id", "verify", "nonce", "salt",
            "wssecret", "wstime", "m3u8_token", "play_token", "session", "sid",
            "x-amz-signature", "x-amz-date", "x-amz-expires", "x-amz-credential",
            "x-amz-security-token", "x-oss-signature", "x-oss-expires", "ossaccesskeyid"
    ));

    private UrlNormalizer() {}

    public static String normalizePageUrl(String rawUrl) {
        return normalize(rawUrl, TRACKING_PARAMS, false);
    }

    public static String normalizeMediaFingerprint(String rawMediaUrl) {
        return normalize(rawMediaUrl, EPHEMERAL_MEDIA_PARAMS, true);
    }

    private static String normalize(String rawUrl, Set<String> dropParams, boolean mediaMode) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String trimmed = rawUrl.trim();
        try {
            Uri uri = Uri.parse(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return trimmed.toLowerCase(Locale.ROOT);
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            String lowerHost = host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = (port <= 0)
                    || ("http".equals(lowerScheme) && port == 80)
                    || ("https".equals(lowerScheme) && port == 443);

            String path = uri.getEncodedPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            } else if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            StringBuilder out = new StringBuilder();
            if (!mediaMode) {
                out.append(lowerScheme).append("://");
            }
            out.append(lowerHost);
            if (!defaultPort) {
                out.append(':').append(port);
            }
            out.append(path);

            Set<String> names = uri.getQueryParameterNames();
            if (names != null && !names.isEmpty()) {
                List<String> kept = new ArrayList<>();
                for (String name : names) {
                    if (name == null || name.isBlank()) {
                        continue;
                    }
                    String lowerName = name.toLowerCase(Locale.ROOT);
                    if (dropParams.contains(lowerName) || lowerName.startsWith("utm_")) {
                        continue;
                    }
                    if (mediaMode && isLikelyDynamicTokenParam(lowerName)) {
                        continue;
                    }
                    kept.add(name);
                }
                if (!kept.isEmpty()) {
                    Collections.sort(kept);
                    out.append('?');
                    boolean first = true;
                    for (String name : kept) {
                        List<String> values = uri.getQueryParameters(name);
                        if (values == null || values.isEmpty()) {
                            if (!first) {
                                out.append('&');
                            }
                            out.append(name);
                            first = false;
                        } else {
                            for (String val : values) {
                                if (!first) {
                                    out.append('&');
                                }
                                out.append(name).append('=').append(val == null ? "" : val);
                                first = false;
                            }
                        }
                    }
                }
            }
            return out.toString();
        } catch (Exception ignored) {
            int hashIdx = trimmed.indexOf('#');
            String noHash = hashIdx >= 0 ? trimmed.substring(0, hashIdx) : trimmed;
            return noHash.toLowerCase(Locale.ROOT);
        }
    }

    private static boolean isLikelyDynamicTokenParam(String lowerName) {
        return lowerName.contains("token")
                || lowerName.contains("sign")
                || lowerName.contains("expire")
                || lowerName.contains("auth")
                || lowerName.contains("secret")
                || lowerName.contains("nonce");
    }
}
