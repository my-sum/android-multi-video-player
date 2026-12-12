package com.local.multivideo.cache;

import android.net.Uri;

import com.local.multivideo.core.VideoSource;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

/**
 * Immutable snapshot of one cached (or pending) network video entry.
 */
public final class VideoCacheEntry {
    public enum Status {
        QUEUED,
        WAITING_WIFI,
        DOWNLOADING,
        READY,
        PAUSED,
        FAILED,
        SKIPPED
    }

    public final String cacheKey;
    public final String sourceId;
    public final String remoteUri;
    public final String title;
    public final String mimeType;
    public final String format;
    public final String pageUrl;
    public final String localPath;
    public final boolean isDirectory;
    public final Status status;
    public final int progress;
    public final long bytesDownloaded;
    public final long totalBytes;
    public final long createdAt;
    public final long updatedAt;
    public final long lastAccessedAt;
    public final String errorMessage;
    public final String sourceJson;

    public VideoCacheEntry(
            String cacheKey,
            String sourceId,
            String remoteUri,
            String title,
            String mimeType,
            String format,
            String pageUrl,
            String localPath,
            boolean isDirectory,
            Status status,
            int progress,
            long bytesDownloaded,
            long totalBytes,
            long createdAt,
            long updatedAt,
            long lastAccessedAt,
            String errorMessage,
            String sourceJson) {
        this.cacheKey = cacheKey == null ? "" : cacheKey;
        this.sourceId = sourceId == null ? "" : sourceId;
        this.remoteUri = remoteUri == null ? "" : remoteUri;
        this.title = (title == null || title.isBlank()) ? "视频" : title.trim();
        this.mimeType = (mimeType == null || mimeType.isBlank()) ? null : mimeType.trim();
        this.format = (format == null || format.isBlank()) ? "网络" : format.trim();
        this.pageUrl = (pageUrl == null || pageUrl.isBlank()) ? null : pageUrl.trim();
        this.localPath = (localPath == null || localPath.isBlank()) ? null : localPath.trim();
        this.isDirectory = isDirectory;
        this.status = status == null ? Status.QUEUED : status;
        this.progress = Math.max(0, Math.min(100, progress));
        this.bytesDownloaded = Math.max(0L, bytesDownloaded);
        this.totalBytes = totalBytes;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.lastAccessedAt = lastAccessedAt;
        this.errorMessage = errorMessage == null ? "" : errorMessage.trim();
        this.sourceJson = sourceJson == null ? "" : sourceJson;
    }

    public boolean isReadyOnDisk() {
        if (status != Status.READY || localPath == null || localPath.isBlank()) {
            return false;
        }
        File f = new File(localPath);
        return f.exists() && f.isFile() && f.length() > 0;
    }

    public File playableFile() {
        return isReadyOnDisk() ? new File(localPath) : null;
    }

    public Uri playableUri() {
        File file = playableFile();
        return file == null ? null : Uri.fromFile(file);
    }

    /**
     * Returns the disk file or folder owned by this cache entry (for size calculation or deletion).
     */
    public File storageTarget(File cacheRoot) {
        if (localPath != null && !localPath.isBlank()) {
            File f = new File(localPath);
            if (isDirectory) {
                File parent = f.getParentFile();
                if (parent != null) {
                    return parent;
                }
            }
            return f;
        }
        if (cacheRoot != null && !cacheKey.isBlank()) {
            return new File(cacheRoot, cacheKey);
        }
        return null;
    }

    public VideoSource toVideoSource() {
        if (sourceJson != null && !sourceJson.isBlank()) {
            try {
                VideoSource parsed = VideoSource.fromJson(new JSONObject(sourceJson));
                if (parsed != null) {
                    return parsed;
                }
            } catch (JSONException ignored) {
            }
        }
        if (remoteUri == null || remoteUri.isBlank()) {
            return null;
        }
        return new VideoSource(
                sourceId.isBlank() ? null : sourceId,
                VideoSource.SourceType.WEB_SNIFFED,
                Uri.parse(remoteUri),
                title,
                mimeType,
                null,
                pageUrl,
                null,
                createdAt > 0 ? createdAt : System.currentTimeMillis());
    }

    public static Status parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return Status.QUEUED;
        }
        try {
            return Status.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return Status.FAILED;
        }
    }
}
