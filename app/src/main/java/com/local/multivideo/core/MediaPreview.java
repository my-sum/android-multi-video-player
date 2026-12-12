package com.local.multivideo.core;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.util.LruCache;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import com.local.multivideo.R;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import static com.local.multivideo.core.PlayerTheme.*;

@OptIn(markerClass = UnstableApi.class)
public final class MediaPreview {
    private record Cover(Bitmap frame, String info, long duration) {}
    private static final LruCache<String, Cover> cache = new LruCache<>(72);
    private static final ExecutorService workers = Executors.newFixedThreadPool(2);
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Map<String, List<Consumer<Cover>>> pending = new HashMap<>();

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
        Context ctx = image.getContext();
        String file = source.uri.getLastPathSegment();
        String fallback = file == null || file.isBlank() ? source.formatBadge() : file;
        String key = source.uri.toString();
        image.setTag(key);
        image.setContentDescription(ctx.getString(R.string.preview_video, source.title));
        image.setBackground(shape(ctx, VIDEO, 6, 0));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER);
        image.setImageDrawable(new ControlIcon(ctx, Symbol.PLAY, ON_VIDEO, 18));
        image.setOnClickListener(v -> preview(ctx, source));
        image.setOnLongClickListener(v -> { preview(ctx, source); return true; });
        if (info != null) info.setText(fallback);
        var observer = image.getViewTreeObserver();
        observer.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            public boolean onPreDraw() {
                boolean current = key.equals(image.getTag());
                if (current && !image.getGlobalVisibleRect(new Rect())) return true;
                image.getViewTreeObserver().removeOnPreDrawListener(this);
                if (current) load(ctx.getApplicationContext(), source, key, cover -> {
                    if (!key.equals(image.getTag()) || !image.isAttachedToWindow()) return;
                    if (cover.frame != null) {
                        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        image.setImageBitmap(cover.frame);
                    }
                    if (info != null && !cover.info.isEmpty()) info.setText(cover.info);
                });
                return true;
            }
        });
    }

    private static void load(Context ctx, VideoSource source, String key, Consumer<Cover> callback) {
        Cover existing = cache.get(key);
        if (existing != null) { callback.accept(existing); return; }
        List<Consumer<Cover>> waiting = pending.computeIfAbsent(key, k -> new ArrayList<>());
        waiting.add(callback);
        if (waiting.size() > 1) return;
        workers.execute(() -> {
            Cover cover = read(ctx, source);
            main.post(() -> {
                cache.put(key, cover);
                for (Consumer<Cover> cb : pending.remove(key)) cb.accept(cover);
            });
        });
    }

    private static Cover read(Context ctx, VideoSource source) {
        Bitmap frame = null;
        long duration = 0;
        String metadata = "";
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            if (source.isNetwork()) reader.setDataSource(source.uri.toString(), source.headers);
            else reader.setDataSource(ctx, source.uri);
            String time = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (time != null) duration = Long.parseLong(time);
            if (duration > 0) metadata = DateUtils.formatElapsedTime(duration / 1000);
            if (width != null && height != null) metadata += (metadata.isEmpty() ? "" : " · ") + width + "×" + height;
            frame = reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 192, 120);
        } catch (Exception ignored) {
            // Streams may not expose a seekable frame. The manual preview remains available.
        }
        return new Cover(frame, metadata, duration);
    }

    public static void signature(Context c, VideoSource source, java.util.function.BiConsumer<Bitmap,Long> callback) {
        load(c.getApplicationContext(), source, source.uri.toString(), cover -> callback.accept(cover.frame,cover.duration));
    }

    public static void preview(Context context, VideoSource source) {
        var http = new DefaultHttpDataSource.Factory().setDefaultRequestProperties(source.headers);
        var factory = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(context, http));
        ExoPlayer player = new ExoPlayer.Builder(context).setMediaSourceFactory(factory).build();
        PlayerView surface = new PlayerView(context);
        surface.setMinimumHeight(dp(context, 192));
        surface.setPlayer(player);
        surface.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        player.setVolume(0f);
        player.setMediaItem(source.toMediaItem());
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle(source.title)
                .setView(surface).setNegativeButton(R.string.overlay_close, null).create();
        dialog.setOnDismissListener(d -> {
            surface.setPlayer(null);
            player.release();
        });
        dialog.show();
        player.prepare();
        player.play();
        surface.postDelayed(dialog::dismiss, 12000);
    }
}
