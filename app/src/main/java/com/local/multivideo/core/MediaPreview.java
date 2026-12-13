package com.local.multivideo.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.format.DateUtils;
import android.util.LruCache;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;

import com.local.multivideo.R;
import com.local.multivideo.cache.VideoCacheKey;
import com.local.multivideo.cache.VideoCacheStore;
import com.local.multivideo.sniffer.VideoSniffer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static com.local.multivideo.core.PlayerTheme.*;

@OptIn(markerClass = UnstableApi.class)
public final class MediaPreview {
    private static final int THUMB_WIDTH = 240;
    private static final int THUMB_HEIGHT = 150;
    private static final int SAMPLE_W = 16;
    private static final int SAMPLE_H = 10;
    private static final long FAILED_RETRY_COOLDOWN_MS = 15_000L;
    private static final int HTTP_CONNECT_TIMEOUT_MS = 6_000;
    private static final int HTTP_READ_TIMEOUT_MS = 8_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_PLAYLIST_BYTES = 512 * 1024;
    private static final int MAX_POSTER_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SEGMENT_BYTES = 2_500 * 1024;
    private static final int MAX_MAP_BYTES = 512 * 1024;
    private static final int MAX_DISK_THUMBS = 240;
    private static final int PRUNE_TARGET_THUMBS = 180;
    private static final String DISK_THUMB_DIR = "video_thumbs";

    private record Cover(Bitmap frame, String info, long duration) {}

    private record Key(Uri uri, Map<String, String> headers, String posterUrl) {
        Key(VideoSource source) {
            this(source.uri, source.headers, source.posterUrl);
        }
    }

    private record HttpBytes(byte[] data, String finalUrl, String contentType, boolean truncated) {}

    private static final Cover EMPTY = new Cover(null, "", 0L);
    private static final LruCache<Key, Cover> cache = new LruCache<>(72);
    private static final Map<Key, Long> failedUntil = new HashMap<>();
    private static final ExecutorService workers = Executors.newFixedThreadPool(2);
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Map<Key, List<Consumer<Cover>>> pending = new HashMap<>();

    private MediaPreview() {}

    public static LinearLayout strip(Context context, VideoSource source) {
        LinearLayout line = row(context);
        ImageView image = new ImageView(context);
        line.addView(image, new LinearLayout.LayoutParams(dp(context, 66), dp(context, 42)));
        TextView info = text(context, 11, SECONDARY);
        info.setPadding(dp(context, 6), 0, 0, 0);
        info.setMaxLines(2);
        info.setEllipsize(android.text.TextUtils.TruncateAt.END);
        line.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));
        bind(image, info, source);
        return line;
    }

    public static void bind(ImageView image, TextView info, VideoSource source) {
        bindThumbnail(image, null, info, source, true);
    }

    public static void bindThumbnail(ImageView image, TextView durationBadge, TextView info,
                                     VideoSource source, boolean attachPreviewOnClick) {
        Context ctx = image.getContext();
        String file = source.uri.getLastPathSegment();
        String fallback = file == null || file.isBlank() ? source.formatBadge() : file;
        if (image.getTag() instanceof Binding old) old.dispose();
        image.setContentDescription(ctx.getString(R.string.preview_video, source.title));
        image.setBackground(shape(ctx, VIDEO, 8, 0));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER);
        image.setImageDrawable(new ControlIcon(ctx, Symbol.PLAY, ON_VIDEO, 18));
        if (attachPreviewOnClick) {
            image.setOnClickListener(v -> preview(ctx, source));
            image.setOnLongClickListener(v -> { preview(ctx, source); return true; });
        } else {
            image.setOnClickListener(null);
            image.setOnLongClickListener(null);
            image.setClickable(false);
            image.setLongClickable(false);
        }
        if (durationBadge != null) {
            durationBadge.setText("");
            durationBadge.setVisibility(View.GONE);
        }
        if (info != null) info.setText(fallback);
        Binding binding = new Binding(image, durationBadge, info, source);
        image.setTag(binding);
        image.addOnAttachStateChangeListener(binding);
        if (image.isAttachedToWindow()) binding.onViewAttachedToWindow(image);
    }

    public static boolean hasFrame(VideoSource source) {
        if (source == null || source.uri == null) {
            return false;
        }
        Cover existing = cache.get(new Key(source));
        return existing != null && existing.frame != null;
    }

    public static boolean isDarkFrame(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
            return true;
        }
        Bitmap sample = Bitmap.createScaledBitmap(bitmap, SAMPLE_W, SAMPLE_H, true);
        int[] pixels = new int[SAMPLE_W * SAMPLE_H];
        sample.getPixels(pixels, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H);
        if (sample != bitmap) {
            sample.recycle();
        }
        return PreviewProbe.isDarkPixels(pixels);
    }

    /**
     * Records a live rendered frame (e.g. from VideoPane's TextureView) into memory and disk caches.
     */
    public static void recordFrame(
            Context context,
            VideoSource source,
            Bitmap frame,
            long durationMs,
            int width,
            int height) {
        if (context == null || source == null || source.uri == null || frame == null || frame.isRecycled()) {
            return;
        }
        Context app = context.getApplicationContext();
        String metadata = formatMetadata(durationMs, width, height);
        Cover cover = new Cover(frame, metadata, Math.max(0L, durationMs));
        Key key = new Key(source);
        Runnable updateMemory = () -> {
            failedUntil.remove(key);
            cache.put(key, cover);
            List<Consumer<Cover>> waiting = pending.remove(key);
            if (waiting != null) {
                for (Consumer<Cover> cb : waiting) {
                    cb.accept(cover);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateMemory.run();
        } else {
            main.post(updateMemory);
        }
        workers.execute(() -> saveDiskCover(app, source, cover));
    }

    private static final class Binding implements View.OnAttachStateChangeListener,
            ViewTreeObserver.OnPreDrawListener, Consumer<Cover> {
        private final ImageView image;
        private final TextView durationBadge;
        private final TextView info;
        private final VideoSource source;
        private final Key key;
        private final Rect bounds = new Rect();
        private ViewTreeObserver observer;

        Binding(ImageView image, TextView durationBadge, TextView info, VideoSource source) {
            this.image = image;
            this.durationBadge = durationBadge;
            this.info = info;
            this.source = source;
            this.key = new Key(source);
        }

        @Override public void onViewAttachedToWindow(View view) {
            observer = view.getViewTreeObserver();
            observer.addOnPreDrawListener(this);
        }

        private void stopObserving() {
            if (observer != null && observer.isAlive()) observer.removeOnPreDrawListener(this);
            observer = null;
        }

        @Override public void onViewDetachedFromWindow(View view) {
            stopObserving();
            List<Consumer<Cover>> waiting = pending.get(key);
            if (waiting != null) waiting.remove(this);
        }

        void dispose() {
            onViewDetachedFromWindow(image);
            image.removeOnAttachStateChangeListener(this);
            if (image.getTag() == this) image.setTag(null);
        }

        @Override public boolean onPreDraw() {
            if (observer != null && image.getGlobalVisibleRect(bounds)) {
                stopObserving();
                load(image.getContext().getApplicationContext(), source, key, this);
            }
            return true;
        }

        @Override public void accept(Cover cover) {
            if (image.getTag() != this) return;
            dispose();
            if (cover.frame != null) {
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setImageBitmap(cover.frame);
            }
            if (durationBadge != null && cover.duration > 0L) {
                durationBadge.setText(DateUtils.formatElapsedTime(cover.duration / 1000L));
                durationBadge.setVisibility(View.VISIBLE);
            }
            if (info != null && !cover.info.isEmpty()) info.setText(cover.info);
        }
    }

    private static void load(Context ctx, VideoSource source, Key key, Consumer<Cover> callback) {
        Cover existing = cache.get(key);
        if (existing != null && existing.frame != null) {
            callback.accept(existing);
            return;
        }
        Long retryAfter = failedUntil.get(key);
        if (retryAfter != null && SystemClock.elapsedRealtime() < retryAfter) {
            boolean newlyCached = source.isNetwork() && VideoCacheStore.get(ctx).isReady(source);
            if (!newlyCached) {
                callback.accept(EMPTY);
                return;
            }
            failedUntil.remove(key);
        }
        // An empty list still represents an active read whose last view has detached.
        List<Consumer<Cover>> waiting = pending.get(key);
        if (waiting != null) {
            waiting.add(callback);
            return;
        }
        waiting = new ArrayList<>();
        waiting.add(callback);
        pending.put(key, waiting);
        workers.execute(() -> {
            Cover cover = read(ctx, source);
            main.post(() -> {
                if (cover.frame != null) {
                    failedUntil.remove(key);
                    cache.put(key, cover);
                } else {
                    failedUntil.put(key, SystemClock.elapsedRealtime() + FAILED_RETRY_COOLDOWN_MS);
                }
                List<Consumer<Cover>> callbacks = pending.remove(key);
                if (callbacks != null) {
                    for (Consumer<Cover> cb : callbacks) {
                        cb.accept(cover);
                    }
                }
            });
        });
    }

    private static Cover read(Context ctx, VideoSource source) {
        if (source == null || source.uri == null) {
            return EMPTY;
        }
        // 1. Reuse previously persisted thumbnail on disk (instant, works offline & survives link rotation).
        Cover diskCover = loadDiskCover(ctx, source);
        if (diskCover != null && diskCover.frame != null) {
            return diskCover;
        }

        Cover result = EMPTY;

        // 2. Local file or locally cached offline copy (supports MP4/MKV/WebM and cached HLS .m3u8).
        Uri localUri = source.isNetwork()
                ? VideoCacheStore.get(ctx).resolvePlayableUri(source)
                : source.uri;
        if (localUri != null) {
            if (isLocalM3u8(localUri)) {
                result = extractFromLocalHls(ctx, localUri);
            } else {
                result = extractWithRetriever(ctx, localUri, null, null);
            }
            if (result.frame != null) {
                saveDiskCover(ctx, source, result);
                return result;
            }
        }

        if (!source.isNetwork()) {
            return result;
        }

        // 3. Network video: use fresh cookies / UA / Referer just like VideoPane.
        Map<String, String> liveHeaders = VideoSniffer.resolveLiveHeaders(source);

        // 3a. Use sniffed web poster image if present and visible (fast & low bandwidth).
        if (source.posterUrl != null && !source.posterUrl.isBlank()) {
            Bitmap poster = downloadPoster(source.posterUrl, liveHeaders);
            if (poster != null && !isDarkFrame(poster)) {
                Cover posterCover = new Cover(poster, result.info, result.duration);
                saveDiskCover(ctx, source, posterCover);
                return posterCover;
            }
            if (poster != null) {
                poster.recycle();
            }
        }

        // 3b. Remote HLS (.m3u8): parse playlist + fetch 1 segment (handles master, AES-128, fMP4).
        String url = source.uri.toString();
        if (PreviewProbe.isLikelyHls(url, source.mimeType)) {
            Cover hlsCover = extractFromRemoteHls(ctx, url, liveHeaders);
            if (hlsCover.frame != null) {
                saveDiskCover(ctx, source, hlsCover);
                return hlsCover;
            }
            if (!hlsCover.info.isEmpty() || hlsCover.duration > 0L) {
                result = hlsCover;
            }
        } else {
            // 3c. Remote direct video (.mp4 / .webm / etc.) via MediaMetadataRetriever with live headers.
            Cover directCover = extractWithRetriever(ctx, null, url, liveHeaders);
            if (directCover.frame != null) {
                saveDiskCover(ctx, source, directCover);
                return directCover;
            }
            // Retry after following cross-protocol redirects, or switch to HLS if Content-Type is m3u8.
            HttpBytes probeHead = probeRedirectAndType(url, liveHeaders);
            if (probeHead != null) {
                if (PreviewProbe.isLikelyHls(probeHead.finalUrl, probeHead.contentType)) {
                    Cover hlsCover = extractFromRemoteHls(ctx, probeHead.finalUrl, liveHeaders);
                    if (hlsCover.frame != null) {
                        saveDiskCover(ctx, source, hlsCover);
                        return hlsCover;
                    }
                    if (!hlsCover.info.isEmpty() || hlsCover.duration > 0L) {
                        result = hlsCover;
                    }
                } else if (probeHead.finalUrl != null && !probeHead.finalUrl.equals(url)) {
                    Cover redirectedCover = extractWithRetriever(ctx, null, probeHead.finalUrl, liveHeaders);
                    if (redirectedCover.frame != null) {
                        saveDiskCover(ctx, source, redirectedCover);
                        return redirectedCover;
                    }
                }
            }
        }

        return result;
    }

    private static boolean isLocalM3u8(Uri uri) {
        if (uri == null) {
            return false;
        }
        String path = uri.getPath();
        return path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
    }

    private static Cover extractWithRetriever(
            Context ctx,
            Uri localUri,
            String pathOrUrl,
            Map<String, String> headers) {
        Bitmap frame = null;
        long duration = 0L;
        int width = 0;
        int height = 0;
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            if (localUri != null) {
                reader.setDataSource(ctx, localUri);
            } else if (headers != null) {
                reader.setDataSource(pathOrUrl, headers);
            } else if (pathOrUrl != null) {
                reader.setDataSource(pathOrUrl);
            } else {
                return EMPTY;
            }
            duration = parsePositiveLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            width = (int) parsePositiveLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = (int) parsePositiveLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            frame = extractBestFrame(reader, duration);
        } catch (Exception ignored) {
        }
        return new Cover(frame, formatMetadata(duration, width, height), duration);
    }

    private static Bitmap extractBestFrame(MediaMetadataRetriever reader, long durationMs) {
        long[] candidates = PreviewProbe.candidateTimestampsUs(durationMs);
        Bitmap fallback = null;
        double fallbackLuma = -1d;
        for (long timeUs : candidates) {
            Bitmap candidate = grabFrame(reader, timeUs);
            if (candidate == null) {
                continue;
            }
            if (!isDarkFrame(candidate)) {
                if (fallback != null) {
                    fallback.recycle();
                }
                return candidate;
            }
            double luma = frameLuma(candidate);
            if (luma > fallbackLuma) {
                if (fallback != null) {
                    fallback.recycle();
                }
                fallback = candidate;
                fallbackLuma = luma;
            } else {
                candidate.recycle();
            }
        }
        return fallback;
    }

    private static Bitmap grabFrame(MediaMetadataRetriever reader, long timeUs) {
        try {
            Bitmap scaled = reader.getScaledFrameAtTime(
                    timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_WIDTH, THUMB_HEIGHT);
            if (scaled != null) {
                return scaled;
            }
        } catch (Exception ignored) {
        }
        try {
            Bitmap raw = reader.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (raw != null) {
                Bitmap resized = downscaleBitmap(raw, THUMB_WIDTH, THUMB_HEIGHT);
                if (resized != raw) {
                    raw.recycle();
                }
                return resized;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Cover extractFromLocalHls(Context ctx, Uri localM3u8Uri) {
        String path = localM3u8Uri.getPath();
        if (path == null) {
            return EMPTY;
        }
        File indexFile = new File(path);
        File hlsDir = indexFile.getParentFile();
        if (!indexFile.isFile() || hlsDir == null || !hlsDir.isDirectory()) {
            return EMPTY;
        }
        String text;
        try {
            byte[] raw = readFileCapped(indexFile, MAX_PLAYLIST_BYTES);
            if (raw == null || raw.length == 0) {
                return EMPTY;
            }
            text = new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return EMPTY;
        }
        PreviewProbe.HlsProbe probe = PreviewProbe.parseHlsForThumbnail(text, "");
        long totalDuration = probe.durationMs();
        for (PreviewProbe.HlsSegment seg : probe.sampleSegments()) {
            if (seg.hasUnsupportedEncryption()) {
                continue;
            }
            File segFile = new File(hlsDir, seg.url());
            if (!segFile.isFile() || segFile.length() <= 0L) {
                continue;
            }
            Cover decoded = decodeLocalHlsSegment(ctx, hlsDir, seg, segFile, totalDuration);
            if (decoded.frame != null) {
                return decoded;
            }
        }
        return new Cover(null, formatMetadata(totalDuration, 0, 0), totalDuration);
    }

    private static Cover decodeLocalHlsSegment(
            Context ctx,
            File hlsDir,
            PreviewProbe.HlsSegment seg,
            File segFile,
            long totalDurationMs) {
        if (!seg.isAes128() && !seg.hasMap()) {
            Cover raw = extractWithRetriever(ctx, null, segFile.getAbsolutePath(), null);
            if (raw.frame != null) {
                return mergeHlsDuration(raw, totalDurationMs);
            }
            return EMPTY;
        }
        File tempFile = null;
        try {
            byte[] segBytes = readFileCapped(segFile, MAX_SEGMENT_BYTES);
            if (segBytes == null || segBytes.length == 0) {
                return EMPTY;
            }
            boolean truncated = segFile.length() > MAX_SEGMENT_BYTES;
            if (seg.isAes128()) {
                File keyFile = new File(hlsDir, seg.keyUrl());
                byte[] keyBytes = readFileCapped(keyFile, 64);
                segBytes = PreviewProbe.decryptAes128Cbc(
                        segBytes, keyBytes, seg.keyIvHex(), seg.mediaSequence(), truncated);
                if (segBytes == null || segBytes.length == 0) {
                    return EMPTY;
                }
            }
            byte[] mapBytes = null;
            if (seg.hasMap()) {
                File mapFile = new File(hlsDir, seg.mapUrl());
                mapBytes = readFileCapped(mapFile, MAX_MAP_BYTES);
            }
            String ext = seg.hasMap() ? ".mp4" : ".ts";
            tempFile = writeTempSegment(ctx, mapBytes, segBytes, ext);
            Cover raw = extractWithRetriever(ctx, null, tempFile.getAbsolutePath(), null);
            return raw.frame != null ? mergeHlsDuration(raw, totalDurationMs) : EMPTY;
        } catch (Exception ignored) {
            return EMPTY;
        } finally {
            deleteQuietly(tempFile);
        }
    }

    private static Cover extractFromRemoteHls(Context ctx, String playlistUrl, Map<String, String> headers) {
        HttpBytes resp = httpGetBytes(playlistUrl, headers, -1L, -1L, MAX_PLAYLIST_BYTES);
        if (resp == null || resp.data == null || resp.data.length == 0) {
            return EMPTY;
        }
        String text = new String(resp.data, StandardCharsets.UTF_8);
        String baseUrl = resp.finalUrl != null ? resp.finalUrl : playlistUrl;
        PreviewProbe.HlsProbe probe = PreviewProbe.parseHlsForThumbnail(text, baseUrl);
        if (probe.isMaster()) {
            if (probe.fastestVariantUrl() == null || probe.fastestVariantUrl().isBlank()) {
                return EMPTY;
            }
            HttpBytes variantResp = httpGetBytes(probe.fastestVariantUrl(), headers, -1L, -1L, MAX_PLAYLIST_BYTES);
            if (variantResp == null || variantResp.data == null || variantResp.data.length == 0) {
                return EMPTY;
            }
            String variantBase = variantResp.finalUrl != null ? variantResp.finalUrl : probe.fastestVariantUrl();
            probe = PreviewProbe.parseHlsForThumbnail(
                    new String(variantResp.data, StandardCharsets.UTF_8), variantBase);
        }

        long totalDuration = probe.durationMs();
        for (PreviewProbe.HlsSegment seg : probe.sampleSegments()) {
            if (seg.hasUnsupportedEncryption()) {
                continue;
            }
            File tempFile = null;
            try {
                HttpBytes segResp = httpGetBytes(
                        seg.url(), headers, seg.rangeStart(), seg.rangeLength(), MAX_SEGMENT_BYTES);
                if (segResp == null || segResp.data == null || segResp.data.length == 0) {
                    continue;
                }
                byte[] segBytes = segResp.data;
                if (seg.isAes128()) {
                    HttpBytes keyResp = httpGetBytes(seg.keyUrl(), headers, -1L, -1L, 64);
                    if (keyResp == null || keyResp.data == null || keyResp.data.length != 16) {
                        continue;
                    }
                    segBytes = PreviewProbe.decryptAes128Cbc(
                            segBytes, keyResp.data, seg.keyIvHex(), seg.mediaSequence(), segResp.truncated);
                    if (segBytes == null || segBytes.length == 0) {
                        continue;
                    }
                }
                byte[] mapBytes = null;
                if (seg.hasMap()) {
                    HttpBytes mapResp = httpGetBytes(
                            seg.mapUrl(), headers, seg.mapRangeStart(), seg.mapRangeLength(), MAX_MAP_BYTES);
                    if (mapResp == null || mapResp.data == null || mapResp.data.length == 0) {
                        continue;
                    }
                    mapBytes = mapResp.data;
                }
                String ext = seg.hasMap() ? ".mp4" : ".ts";
                tempFile = writeTempSegment(ctx, mapBytes, segBytes, ext);
                Cover raw = extractWithRetriever(ctx, null, tempFile.getAbsolutePath(), null);
                if (raw.frame != null) {
                    return mergeHlsDuration(raw, totalDuration);
                }
            } catch (Exception ignored) {
            } finally {
                deleteQuietly(tempFile);
            }
        }
        return new Cover(null, formatMetadata(totalDuration, 0, 0), totalDuration);
    }

    private static Cover mergeHlsDuration(Cover segmentCover, long playlistDurationMs) {
        long finalDuration = playlistDurationMs > 0L ? playlistDurationMs : segmentCover.duration;
        String resolution = extractResolutionSuffix(segmentCover.info);
        String meta = finalDuration > 0L ? DateUtils.formatElapsedTime(finalDuration / 1000L) : "";
        if (!resolution.isEmpty()) {
            meta = meta.isEmpty() ? resolution : (meta + " · " + resolution);
        }
        return new Cover(segmentCover.frame, meta, finalDuration);
    }

    private static String extractResolutionSuffix(String info) {
        if (info == null || info.isBlank()) {
            return "";
        }
        int sep = info.lastIndexOf(" · ");
        String tail = sep >= 0 ? info.substring(sep + 3).trim() : info.trim();
        return tail.contains("×") ? tail : "";
    }

    private static Bitmap downloadPoster(String posterUrl, Map<String, String> headers) {
        HttpBytes resp = httpGetBytes(posterUrl, headers, -1L, -1L, MAX_POSTER_BYTES);
        if (resp == null || resp.data == null || resp.data.length == 0) {
            return null;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(resp.data, 0, resp.data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= THUMB_WIDTH
                    && bounds.outHeight / (sample * 2) >= THUMB_HEIGHT) {
                sample *= 2;
            }
            opts.inSampleSize = sample;
            Bitmap decoded = BitmapFactory.decodeByteArray(resp.data, 0, resp.data.length, opts);
            if (decoded == null) {
                return null;
            }
            Bitmap resized = downscaleBitmap(decoded, THUMB_WIDTH, THUMB_HEIGHT);
            if (resized != decoded) {
                decoded.recycle();
            }
            return resized;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static HttpBytes probeRedirectAndType(String startUrl, Map<String, String> headers) {
        String current = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = openConnection(current, headers, 0L, 1L);
                int code = conn.getResponseCode();
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        return null;
                    }
                    current = resolveRedirect(current, location);
                    continue;
                }
                if (code >= 200 && code < 300) {
                    return new HttpBytes(null, current, conn.getContentType(), false);
                }
                return null;
            } catch (Exception ignored) {
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static HttpBytes httpGetBytes(
            String startUrl,
            Map<String, String> headers,
            long rangeStart,
            long rangeLength,
            int maxBytes) {
        String current = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = openConnection(current, headers, rangeStart, rangeLength);
                int code = conn.getResponseCode();
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        return null;
                    }
                    current = resolveRedirect(current, location);
                    continue;
                }
                if (code < 200 || code >= 300) {
                    return null;
                }
                String contentType = conn.getContentType();
                try (InputStream in = conn.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 65536));
                    byte[] buf = new byte[16384];
                    int total = 0;
                    boolean truncated = false;
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        int remaining = maxBytes - total;
                        if (read > remaining) {
                            if (remaining > 0) {
                                out.write(buf, 0, remaining);
                                total += remaining;
                            }
                            truncated = true;
                            break;
                        }
                        out.write(buf, 0, read);
                        total += read;
                    }
                    return new HttpBytes(out.toByteArray(), current, contentType, truncated);
                }
            } catch (Exception ignored) {
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static HttpURLConnection openConnection(
            String urlStr,
            Map<String, String> headers,
            long rangeStart,
            long rangeLength) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(HTTP_READ_TIMEOUT_MS);
        conn.setRequestMethod("GET");
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    conn.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
        }
        if (rangeStart >= 0L && rangeLength > 0L) {
            long end = rangeStart + rangeLength - 1L;
            conn.setRequestProperty("Range", "bytes=" + rangeStart + "-" + end);
        }
        return conn;
    }

    private static boolean isRedirect(int code) {
        return code == HttpURLConnection.HTTP_MOVED_PERM
                || code == HttpURLConnection.HTTP_MOVED_TEMP
                || code == HttpURLConnection.HTTP_SEE_OTHER
                || code == 307
                || code == 308;
    }

    private static String resolveRedirect(String baseUrl, String location) {
        try {
            return URI.create(baseUrl).resolve(location.trim()).toString();
        } catch (Exception ignored) {
            return location.trim();
        }
    }

    private static File writeTempSegment(Context ctx, byte[] mapBytes, byte[] segBytes, String ext)
            throws IOException {
        File tmp = File.createTempFile("mv_thumb_", ext, ctx.getCacheDir());
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            if (mapBytes != null && mapBytes.length > 0) {
                fos.write(mapBytes);
            }
            fos.write(segBytes);
        }
        return tmp;
    }

    private static byte[] readFileCapped(File file, int maxBytes) {
        if (file == null || !file.isFile() || file.length() <= 0L) {
            return null;
        }
        int target = (int) Math.min(file.length(), maxBytes);
        byte[] out = new byte[target];
        try (FileInputStream fis = new FileInputStream(file)) {
            int offset = 0;
            while (offset < target) {
                int r = fis.read(out, offset, target - offset);
                if (r < 0) {
                    break;
                }
                offset += r;
            }
            return offset == target ? out : Arrays.copyOf(out, offset);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null) {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } catch (Exception ignored) {
            }
        }
    }

    private static Cover loadDiskCover(Context ctx, VideoSource source) {
        File jpg = diskThumbFile(ctx, source, ".jpg");
        if (jpg == null || !jpg.isFile() || jpg.length() <= 0L) {
            return null;
        }
        try {
            Bitmap bmp = BitmapFactory.decodeFile(jpg.getAbsolutePath());
            if (bmp == null) {
                deleteQuietly(jpg);
                return null;
            }
            long duration = 0L;
            String info = "";
            File metaFile = diskThumbFile(ctx, source, ".txt");
            if (metaFile != null && metaFile.isFile()) {
                byte[] metaBytes = readFileCapped(metaFile, 4096);
                String metaText = metaBytes == null ? "" : new String(metaBytes, StandardCharsets.UTF_8);
                String[] parts = metaText.split("\\r?\\n", 2);
                if (parts.length >= 1) {
                    duration = parsePositiveLong(parts[0].trim());
                }
                if (parts.length >= 2) {
                    info = parts[1].trim();
                }
            }
            return new Cover(bmp, info, duration);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void saveDiskCover(Context ctx, VideoSource source, Cover cover) {
        if (cover == null || cover.frame == null || cover.frame.isRecycled()) {
            return;
        }
        File dir = new File(ctx.getCacheDir(), DISK_THUMB_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return;
        }
        File jpg = diskThumbFile(ctx, source, ".jpg");
        File meta = diskThumbFile(ctx, source, ".txt");
        if (jpg == null || meta == null) {
            return;
        }
        File tmpJpg = new File(dir, jpg.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmpJpg)) {
            if (cover.frame.compress(Bitmap.CompressFormat.JPEG, 82, fos)) {
                fos.flush();
                if (!tmpJpg.renameTo(jpg)) {
                    deleteQuietly(tmpJpg);
                }
            } else {
                deleteQuietly(tmpJpg);
            }
        } catch (Exception ignored) {
            deleteQuietly(tmpJpg);
        }
        if (cover.duration > 0L || (cover.info != null && !cover.info.isEmpty())) {
            File tmpMeta = new File(dir, meta.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmpMeta)) {
                String content = cover.duration + "\n" + (cover.info == null ? "" : cover.info);
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                if (!tmpMeta.renameTo(meta)) {
                    deleteQuietly(tmpMeta);
                }
            } catch (Exception ignored) {
                deleteQuietly(tmpMeta);
            }
        }
        pruneDiskThumbs(dir);
    }

    private static File diskThumbFile(Context ctx, VideoSource source, String ext) {
        String key = VideoCacheKey.keyFor(source);
        if (key == null || key.isBlank()) {
            return null;
        }
        return new File(new File(ctx.getCacheDir(), DISK_THUMB_DIR), key + ext);
    }

    private static void pruneDiskThumbs(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".jpg"));
        if (files == null || files.length <= MAX_DISK_THUMBS) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        int toDelete = files.length - PRUNE_TARGET_THUMBS;
        for (int i = 0; i < toDelete; i++) {
            File jpg = files[i];
            String base = jpg.getName().substring(0, jpg.getName().length() - 4);
            deleteQuietly(jpg);
            deleteQuietly(new File(dir, base + ".txt"));
        }
    }

    private static double frameLuma(Bitmap bitmap) {
        Bitmap sample = Bitmap.createScaledBitmap(bitmap, SAMPLE_W, SAMPLE_H, true);
        int[] pixels = new int[SAMPLE_W * SAMPLE_H];
        sample.getPixels(pixels, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H);
        if (sample != bitmap) {
            sample.recycle();
        }
        return PreviewProbe.averageLuma(pixels);
    }

    private static Bitmap downscaleBitmap(Bitmap src, int maxW, int maxH) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0 || (w <= maxW && h <= maxH)) {
            return src;
        }
        float scale = Math.min(maxW / (float) w, maxH / (float) h);
        int outW = Math.max(1, Math.round(w * scale));
        int outH = Math.max(1, Math.round(h * scale));
        return Bitmap.createScaledBitmap(src, outW, outH, true);
    }

    private static long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return Math.max(0L, value);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String formatMetadata(long durationMs, int width, int height) {
        String meta = durationMs > 0L ? DateUtils.formatElapsedTime(durationMs / 1000L) : "";
        if (width > 0 && height > 0) {
            meta += (meta.isEmpty() ? "" : " · ") + width + "×" + height;
        }
        return meta;
    }

    public static void signature(Context c, VideoSource source, java.util.function.BiConsumer<Bitmap, Long> callback) {
        load(c.getApplicationContext(), source, new Key(source), cover -> callback.accept(cover.frame, cover.duration));
    }

    public static final class PreviewItem {
        public final VideoSource source;
        public final String sourceLabel;
        public final String tagText;
        public final boolean played;
        public final boolean showStatusChip;
        public final Object payload;

        public PreviewItem(VideoSource source, String sourceLabel, String tagText,
                           boolean played, boolean showStatusChip, Object payload) {
            this.source = source;
            this.sourceLabel = sourceLabel == null ? "" : sourceLabel;
            this.tagText = tagText == null ? "" : tagText;
            this.played = played;
            this.showStatusChip = showStatusChip;
            this.payload = payload;
        }
    }

    public interface PreviewCallbacks {
        void onPlayNow(PreviewItem item);
        void onAddToPlaylist(PreviewItem item);
        void onArchive(PreviewItem item);
        void onOpenSourcePage(PreviewItem item);
        boolean onDismiss(PreviewItem item);
    }

    public static void preview(Context context, VideoSource source) {
        if (context == null || source == null || source.uri == null) {
            return;
        }
        PreviewItem single = new PreviewItem(source, source.hostSummary(), "", false, false, null);
        CinemaPreviewDialog.show(context, List.of(single), 0, null);
    }

    public static void previewItems(Context context, List<PreviewItem> items,
                                    int startIndex, PreviewCallbacks callbacks) {
        CinemaPreviewDialog.show(context, items, startIndex, callbacks);
    }
}
