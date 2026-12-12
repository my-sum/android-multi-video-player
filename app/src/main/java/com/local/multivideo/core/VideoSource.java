package com.local.multivideo.core;

import android.net.Uri;
import android.os.Bundle;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class VideoSource {
    public enum SourceType {
        LOCAL_FILE,
        WEB_SNIFFED
    }

    public final String id;
    public final SourceType sourceType;
    public final Uri uri;
    public final String title;
    public final String mimeType;
    public final Map<String, String> headers;
    public final String pageUrl;
    public final String posterUrl;
    public final long detectedAt;

    public VideoSource(String id, SourceType sourceType, Uri uri, String title, String mimeType,
                Map<String, String> headers, String pageUrl, String posterUrl, long detectedAt) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        this.sourceType = sourceType == null ? SourceType.LOCAL_FILE : sourceType;
        this.uri = uri;
        this.title = (title == null || title.isBlank()) ? defaultTitleFromUri(uri) : title.trim();
        this.mimeType = (mimeType == null || mimeType.isBlank()) ? null : mimeType.trim();
        if (headers == null || headers.isEmpty()) {
            this.headers = Collections.emptyMap();
        } else {
            Map<String, String> copy = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank()
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    copy.put(entry.getKey(), entry.getValue());
                }
            }
            this.headers = Collections.unmodifiableMap(copy);
        }
        this.pageUrl = (pageUrl == null || pageUrl.isBlank()) ? null : pageUrl.trim();
        this.posterUrl = (posterUrl == null || posterUrl.isBlank()) ? null : posterUrl.trim();
        this.detectedAt = detectedAt > 0 ? detectedAt : System.currentTimeMillis();
    }

    public static VideoSource local(Uri uri, String title) {
        return new VideoSource(null, SourceType.LOCAL_FILE, uri, title, null,
                Collections.emptyMap(), null, null, System.currentTimeMillis());
    }

    public static VideoSource web(String mediaUrl, String title, String mimeType,
                           Map<String, String> headers, String pageUrl, String posterUrl) {
        return new VideoSource(null, SourceType.WEB_SNIFFED, Uri.parse(mediaUrl), title, mimeType,
                headers, pageUrl, posterUrl, System.currentTimeMillis());
    }

    public boolean isNetwork() {
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    public boolean canRefreshFromPage() {
        if (!isNetwork() || pageUrl == null || pageUrl.isBlank()) {
            return false;
        }
        String trimmedPage = pageUrl.trim();
        if (trimmedPage.equalsIgnoreCase(uri.toString())) {
            return false;
        }
        Uri parsed = Uri.parse(trimmedPage);
        String scheme = parsed.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    public VideoSource withRefreshedStream(VideoSource fresh) {
        if (fresh == null || fresh.uri == null) {
            return this;
        }
        String mergedTitle = (this.title != null && !this.title.isBlank()) ? this.title : fresh.title;
        String mergedMime = (fresh.mimeType != null && !fresh.mimeType.isBlank()) ? fresh.mimeType : this.mimeType;
        String mergedPage = (this.pageUrl != null && !this.pageUrl.isBlank()) ? this.pageUrl : fresh.pageUrl;
        String mergedPoster = (this.posterUrl != null && !this.posterUrl.isBlank()) ? this.posterUrl : fresh.posterUrl;
        Map<String, String> mergedHeaders = (fresh.headers != null && !fresh.headers.isEmpty())
                ? fresh.headers : this.headers;
        return new VideoSource(
                this.id,
                SourceType.WEB_SNIFFED,
                fresh.uri,
                mergedTitle,
                mergedMime,
                mergedHeaders,
                mergedPage,
                mergedPoster,
                System.currentTimeMillis());
    }

    @OptIn(markerClass = UnstableApi.class)
    public String formatBadge() {
        if (sourceType == SourceType.LOCAL_FILE) {
            return "本地";
        }
        if (MimeTypes.APPLICATION_M3U8.equalsIgnoreCase(mimeType)) {
            return "HLS";
        }
        if (MimeTypes.APPLICATION_MPD.equalsIgnoreCase(mimeType)) {
            return "DASH";
        }
        if (MimeTypes.VIDEO_MP4.equalsIgnoreCase(mimeType)) {
            return "MP4";
        }
        if (MimeTypes.VIDEO_WEBM.equalsIgnoreCase(mimeType)) {
            return "WEBM";
        }
        if (MimeTypes.VIDEO_MATROSKA.equalsIgnoreCase(mimeType)) {
            return "MKV";
        }
        String lower = uri.toString().toLowerCase(Locale.ROOT);
        if (lower.contains(".m3u8")) {
            return "HLS";
        }
        if (lower.contains(".mpd")) {
            return "DASH";
        }
        if (lower.contains(".mp4") || lower.contains(".m4v")) {
            return "MP4";
        }
        if (lower.contains(".webm")) {
            return "WEBM";
        }
        return "网络";
    }

    /** Keep a filename visible when several clips have the same page title. */
    public String selectionLabel() {
        String file = uri.getLastPathSegment();
        if (file == null || file.isBlank() || title.equalsIgnoreCase(file)) return title;
        file = file.replace('\n', ' ').replace('\r', ' ').trim();
        if (file.length() > 40) file = file.substring(0, 18) + "…" + file.substring(file.length() - 18);
        return title + " · " + file;
    }

    public String hostSummary() {
        if (!isNetwork()) {
            return "";
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return uri.toString();
        }
        return host;
    }

    public MediaItem toMediaItem() {
        MediaItem.Builder builder = new MediaItem.Builder()
                .setMediaId(id)
                .setUri(uri);
        if (mimeType != null) {
            builder.setMimeType(mimeType);
        }
        return builder.build();
    }

    @OptIn(markerClass = UnstableApi.class)
    public MediaItem toLocalMediaItem(Uri localUri) {
        if (localUri == null) {
            return toMediaItem();
        }
        MediaItem.Builder builder = new MediaItem.Builder()
                .setMediaId(id)
                .setUri(localUri);
        String lower = localUri.toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".m3u8")) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (mimeType != null && !MimeTypes.APPLICATION_M3U8.equalsIgnoreCase(mimeType)
                && !MimeTypes.APPLICATION_MPD.equalsIgnoreCase(mimeType)) {
            builder.setMimeType(mimeType);
        }
        return builder.build();
    }

    public Bundle toBundle() {
        Bundle b = new Bundle();
        b.putString("id", id);
        b.putString("sourceType", sourceType.name());
        b.putParcelable("uri", uri);
        b.putString("name", title);
        if (mimeType != null) {
            b.putString("mimeType", mimeType);
        }
        if (pageUrl != null) {
            b.putString("pageUrl", pageUrl);
        }
        if (posterUrl != null) {
            b.putString("posterUrl", posterUrl);
        }
        b.putLong("detectedAt", detectedAt);
        if (!headers.isEmpty()) {
            Bundle headerBundle = new Bundle();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                headerBundle.putString(entry.getKey(), entry.getValue());
            }
            b.putBundle("headers", headerBundle);
        }
        return b;
    }

    public static VideoSource fromBundle(Bundle b, String fallbackTitle) {
        if (b == null) {
            return null;
        }
        Uri uri = b.getParcelable("uri", Uri.class);
        if (uri == null) {
            return null;
        }
        String id = b.getString("id");
        SourceType type = parseType(b.getString("sourceType"), uri);
        String title = b.getString("name", fallbackTitle);
        String mimeType = b.getString("mimeType");
        String pageUrl = b.getString("pageUrl");
        String posterUrl = b.getString("posterUrl");
        long detectedAt = b.getLong("detectedAt", System.currentTimeMillis());
        Map<String, String> headers = new LinkedHashMap<>();
        Bundle headerBundle = b.getBundle("headers");
        if (headerBundle != null) {
            for (String key : headerBundle.keySet()) {
                String value = headerBundle.getString(key);
                if (value != null && !value.isBlank()) {
                    headers.put(key, value);
                }
            }
        }
        return new VideoSource(id, type, uri, title, mimeType, headers, pageUrl, posterUrl, detectedAt);
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("sourceType", sourceType.name());
        obj.put("uri", uri.toString());
        obj.put("title", title);
        if (mimeType != null) {
            obj.put("mimeType", mimeType);
        }
        if (pageUrl != null) {
            obj.put("pageUrl", pageUrl);
        }
        if (posterUrl != null) {
            obj.put("posterUrl", posterUrl);
        }
        obj.put("detectedAt", detectedAt);
        if (!headers.isEmpty()) {
            JSONObject headerObj = new JSONObject();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                headerObj.put(entry.getKey(), entry.getValue());
            }
            obj.put("headers", headerObj);
        }
        return obj;
    }

    public static VideoSource fromJson(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        String uriStr = obj.optString("uri", "");
        if (uriStr.isBlank()) {
            return null;
        }
        Uri uri = Uri.parse(uriStr);
        String id = obj.optString("id", null);
        SourceType type = parseType(obj.optString("sourceType", null), uri);
        String title = obj.optString("title", "");
        String mimeType = obj.optString("mimeType", null);
        String pageUrl = obj.optString("pageUrl", null);
        String posterUrl = obj.optString("posterUrl", null);
        long detectedAt = obj.optLong("detectedAt", System.currentTimeMillis());
        Map<String, String> headers = new LinkedHashMap<>();
        JSONObject headerObj = obj.optJSONObject("headers");
        if (headerObj != null) {
            Iterator<String> keys = headerObj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String val = headerObj.optString(key, "");
                if (!val.isBlank()) {
                    headers.put(key, val);
                }
            }
        }
        return new VideoSource(id, type, uri, title, mimeType, headers, pageUrl, posterUrl, detectedAt);
    }

    private static SourceType parseType(String raw, Uri uri) {
        if (raw != null) {
            try {
                return SourceType.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
            }
        }
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            return SourceType.WEB_SNIFFED;
        }
        return SourceType.LOCAL_FILE;
    }

    private static String defaultTitleFromUri(Uri uri) {
        if (uri == null) {
            return "视频";
        }
        String last = uri.getLastPathSegment();
        if (last != null && !last.isBlank()) {
            return last;
        }
        String host = uri.getHost();
        return (host != null && !host.isBlank()) ? host : "视频";
    }
}
