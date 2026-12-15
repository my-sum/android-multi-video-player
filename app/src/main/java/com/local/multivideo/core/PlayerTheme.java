package com.local.multivideo.core;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

public final class PlayerTheme {
    public static final int BACKGROUND = 0xffffffff;
    public static final int SURFACE_SUBTLE = 0xfff4f5f7;
    public static final int PANEL = 0xffffffff;
    public static final int PANEL_TRANSLUCENT = 0xf2ffffff;
    public static final int VIDEO = 0xff0d1016;
    public static final int ON_VIDEO = 0xfff5f7fa;
    public static final int BORDER = 0xffe6e9ef;
    public static final int DIVIDER = 0xffeceef2;
    public static final int FOREGROUND = 0xff1a1d24;
    public static final int SECONDARY = 0xff7b8290;
    public static final int ACCENT = 0xff2f6bff;
    public static final int ACCENT_SOFT = 0xffeaf1ff;
    public static final int ON_ACCENT = 0xffffffff;

    private PlayerTheme() {}

    public static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    public static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    public static LinearLayout row(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    public static TextView text(Context context, int size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    public static GradientDrawable shape(Context context, int color, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radius));
        if (border != 0) {
            drawable.setStroke(dp(context, 1), border);
        }
        return drawable;
    }

    public static GradientDrawable borderStroke(Context context, int radius, int border, int widthDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(0x00000000);
        drawable.setCornerRadius(dp(context, radius));
        drawable.setStroke(dp(context, widthDp), border);
        return drawable;
    }

    public static GradientDrawable gradientScrim(boolean topDown) {
        GradientDrawable.Orientation orientation = topDown
                ? GradientDrawable.Orientation.TOP_BOTTOM
                : GradientDrawable.Orientation.BOTTOM_TOP;
        return new GradientDrawable(orientation, new int[]{0xd60b1012, 0x6e0b1012, 0x000b1012});
    }

    public static Button button(Context context, int label, boolean primary) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(13);
        button.setTextColor(primary ? ON_ACCENT : FOREGROUND);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setAllCaps(false);
        button.setSingleLine();
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        button.setStateListAnimator(null);
        int fill = primary ? ACCENT : SURFACE_SUBTLE;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x26000000 : 0x16000000),
                shape(context, fill, 20, 0), null));
        return button;
    }

    public static ImageButton iconButton(Context context, Symbol symbol, int color) {
        ImageButton button = new ImageButton(context);
        button.setPadding(0, 0, 0, 0);
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x18000000), null,
                shape(context, 0xffffffff, 18, 0)));
        button.setImageDrawable(new ControlIcon(context, symbol, color));
        return button;
    }

    public static Switch styledSwitch(Context context, int labelRes, boolean checked) {
        Switch sw = new Switch(context);
        sw.setText(labelRes);
        sw.setTextColor(FOREGROUND);
        sw.setTextSize(14);
        sw.setChecked(checked);
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        sw.setThumbTintList(new ColorStateList(states, new int[]{ACCENT, 0xffffffff}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{0x552f6bff, 0xffd5dae3}));
        return sw;
    }

    public static View divider(Context context) {
        View line = new View(context);
        line.setBackgroundColor(DIVIDER);
        return line;
    }

    public static void styleSeekBar(Context context, SeekBar bar) {
        int trackHeight = dp(context, 3);
        int thumbSize = dp(context, 12);

        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(0x55d8e4df);
        trackBg.setCornerRadius(trackHeight);
        trackBg.setSize(-1, trackHeight);

        GradientDrawable trackFill = new GradientDrawable();
        trackFill.setColor(ACCENT);
        trackFill.setCornerRadius(trackHeight);
        trackFill.setSize(-1, trackHeight);

        ClipDrawable progressClip = new ClipDrawable(trackFill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{trackBg, progressClip});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        layers.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        layers.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        layers.setLayerHeight(0, trackHeight);
        layers.setLayerHeight(1, trackHeight);

        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(ACCENT);
        thumb.setSize(thumbSize, thumbSize);

        bar.setProgressDrawable(layers);
        bar.setThumb(thumb);
        bar.setSplitTrack(false);
        bar.setPadding(dp(context, 6), 0, dp(context, 6), 0);
    }

    public static PopupWindow panelPopup(View content, int widthDp) {
        Context context = content.getContext();
        PopupWindow popup = new PopupWindow(content, dp(context, widthDp),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(shape(context, PANEL, 16, BORDER));
        popup.setElevation(dp(context, 12));
        popup.setOutsideTouchable(true);
        return popup;
    }

    public enum Symbol {
        PLAY, PAUSE, SOUND, MUTE, CLOSE, RETRY, RESIZE, SETTINGS, HIDE_BAR, SHOW_BAR,
        PLAYLIST, GLOBE, DRAG_HANDLE, PLUS, BACK, FORWARD, FOLDER, HOME, MORE, STAR, GRID,
        VIDEO_SCREEN, CHEVRON_DOWN, SEARCH, LOCK, DOWNLOAD, CAPTURE, HISTORY, CUE, REWIND
    }

    public static final class ControlIcon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int size;
        private final Symbol symbol;

        public ControlIcon(Context context, Symbol symbol, int color) {
            this(context, symbol, color, 18);
        }

        public ControlIcon(Context context, Symbol symbol, int color, int sizeDp) {
            this.symbol = symbol;
            size = dp(context, sizeDp);
            paint.setColor(color);
            paint.setStrokeWidth(1.9f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);

            shadowPaint.setColor(0x99000000);
            shadowPaint.setStyle(Paint.Style.STROKE);
            shadowPaint.setStrokeWidth(3.4f);
            shadowPaint.setStrokeCap(Paint.Cap.ROUND);
            shadowPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
            paint.setStyle(Paint.Style.FILL);
            path.reset();
            switch (symbol) {
                case PLAY -> {
                    path.moveTo(7, 4.5f);
                    path.lineTo(19.5f, 12);
                    path.lineTo(7, 19.5f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case PAUSE -> {
                    canvas.drawRoundRect(6, 4.5f, 10, 19.5f, 1.2f, 1.2f, paint);
                    canvas.drawRoundRect(14, 4.5f, 18, 19.5f, 1.2f, 1.2f, paint);
                }
                case SOUND, MUTE -> {
                    path.moveTo(3, 9);
                    path.lineTo(7, 9);
                    path.lineTo(12, 5);
                    path.lineTo(12, 19);
                    path.lineTo(7, 15);
                    path.lineTo(3, 15);
                    path.close();
                    canvas.drawPath(path, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    if (symbol == Symbol.SOUND) {
                        canvas.drawArc(9, 7, 19, 17, -45, 90, false, paint);
                        canvas.drawArc(6, 4, 22, 20, -45, 90, false, paint);
                    } else {
                        canvas.drawLine(16, 9, 22, 15, paint);
                        canvas.drawLine(22, 9, 16, 15, paint);
                    }
                }
                case CLOSE -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(7, 7, 17, 17, paint);
                    canvas.drawLine(17, 7, 7, 17, paint);
                }
                case RETRY -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawArc(5, 5, 19, 19, -45, 305, false, paint);
                    path.moveTo(5, 6);
                    path.lineTo(5, 11);
                    path.lineTo(10, 11);
                    canvas.drawPath(path, paint);
                }
                case RESIZE -> {
                    canvas.drawLine(19, 8.5f, 8.5f, 19, shadowPaint);
                    canvas.drawLine(19, 14.5f, 14.5f, 19, shadowPaint);
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(19, 8.5f, 8.5f, 19, paint);
                    canvas.drawLine(19, 14.5f, 14.5f, 19, paint);
                }
                case SETTINGS -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(4, 7, 20, 7, paint);
                    canvas.drawLine(4, 12, 20, 12, paint);
                    canvas.drawLine(4, 17, 20, 17, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(9, 7, 2.2f, paint);
                    canvas.drawCircle(15, 12, 2.2f, paint);
                    canvas.drawCircle(10, 17, 2.2f, paint);
                }
                case HIDE_BAR -> {
                    paint.setStyle(Paint.Style.STROKE);
                    // Four corner brackets pointing outward (enter fullscreen/immersive)
                    canvas.drawLine(4, 9, 4, 4, paint);
                    canvas.drawLine(4, 4, 9, 4, paint);
                    canvas.drawLine(15, 4, 20, 4, paint);
                    canvas.drawLine(20, 4, 20, 9, paint);
                    canvas.drawLine(4, 15, 4, 20, paint);
                    canvas.drawLine(4, 20, 9, 20, paint);
                    canvas.drawLine(15, 20, 20, 20, paint);
                    canvas.drawLine(20, 20, 20, 15, paint);
                }
                case SHOW_BAR -> {
                    paint.setStyle(Paint.Style.STROKE);
                    // Three clean horizontal menu lines / exit immersive trigger
                    canvas.drawLine(5, 8, 19, 8, paint);
                    canvas.drawLine(5, 12, 19, 12, paint);
                    canvas.drawLine(5, 16, 19, 16, paint);
                }
                case PLAYLIST -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(4, 7, 15, 7, paint);
                    canvas.drawLine(4, 12, 13, 12, paint);
                    canvas.drawLine(4, 17, 11, 17, paint);
                    paint.setStyle(Paint.Style.FILL);
                    path.moveTo(15, 11.5f);
                    path.lineTo(20.5f, 15f);
                    path.lineTo(15, 18.5f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case GLOBE -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawCircle(12, 12, 8.5f, paint);
                    canvas.drawLine(3.8f, 12, 20.2f, 12, paint);
                    canvas.drawOval(8.2f, 3.5f, 15.8f, 20.5f, paint);
                }
                case DRAG_HANDLE -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(6, 9, 18, 9, paint);
                    canvas.drawLine(6, 15, 18, 15, paint);
                }
                case PLUS -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(12, 5.5f, 12, 18.5f, paint);
                    canvas.drawLine(5.5f, 12, 18.5f, 12, paint);
                }
                case BACK -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(15, 5.5f);
                    path.lineTo(8.5f, 12);
                    path.lineTo(15, 18.5f);
                    canvas.drawPath(path, paint);
                }
                case FORWARD -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(9, 5.5f);
                    path.lineTo(15.5f, 12);
                    path.lineTo(9, 18.5f);
                    canvas.drawPath(path, paint);
                }
                case FOLDER -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(3.5f, 7.5f);
                    path.lineTo(9.5f, 7.5f);
                    path.lineTo(11.5f, 9.5f);
                    path.lineTo(20.5f, 9.5f);
                    path.lineTo(20.5f, 18.5f);
                    path.lineTo(3.5f, 18.5f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case HOME -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(4, 11.5f);
                    path.lineTo(12, 4.5f);
                    path.lineTo(20, 11.5f);
                    canvas.drawPath(path, paint);
                    path.reset();
                    path.moveTo(6.5f, 10.5f);
                    path.lineTo(6.5f, 19.5f);
                    path.lineTo(17.5f, 19.5f);
                    path.lineTo(17.5f, 10.5f);
                    canvas.drawPath(path, paint);
                }
                case MORE -> {
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(12, 6, 1.8f, paint);
                    canvas.drawCircle(12, 12, 1.8f, paint);
                    canvas.drawCircle(12, 18, 1.8f, paint);
                }
                case STAR -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(12, 3.8f);
                    path.lineTo(14.5f, 9.0f);
                    path.lineTo(20.2f, 9.8f);
                    path.lineTo(16.0f, 13.8f);
                    path.lineTo(17.0f, 19.5f);
                    path.lineTo(12, 16.8f);
                    path.lineTo(7.0f, 19.5f);
                    path.lineTo(8.0f, 13.8f);
                    path.lineTo(3.8f, 9.8f);
                    path.lineTo(9.5f, 9.0f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case GRID -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(4.2f, 4.2f, 10.6f, 10.6f, 1.6f, 1.6f, paint);
                    canvas.drawRoundRect(13.4f, 4.2f, 19.8f, 10.6f, 1.6f, 1.6f, paint);
                    canvas.drawRoundRect(4.2f, 13.4f, 10.6f, 19.8f, 1.6f, 1.6f, paint);
                    canvas.drawRoundRect(13.4f, 13.4f, 19.8f, 19.8f, 1.6f, 1.6f, paint);
                }
                case VIDEO_SCREEN -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(3.2f, 4.5f, 20.8f, 19.5f, 3.0f, 3.0f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    path.moveTo(10.0f, 8.8f);
                    path.lineTo(16.0f, 12.0f);
                    path.lineTo(10.0f, 15.2f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case CHEVRON_DOWN -> {
                    paint.setStyle(Paint.Style.STROKE);
                    path.moveTo(6.5f, 9.5f);
                    path.lineTo(12.0f, 15.0f);
                    path.lineTo(17.5f, 9.5f);
                    canvas.drawPath(path, paint);
                }
                case SEARCH -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawCircle(10.8f, 10.8f, 6.2f, paint);
                    canvas.drawLine(15.4f, 15.4f, 20.0f, 20.0f, paint);
                }
                case LOCK -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(5.5f, 10.5f, 18.5f, 19.5f, 2.2f, 2.2f, paint);
                    canvas.drawArc(8.2f, 4.5f, 15.8f, 12.5f, 180, 180, false, paint);
                }
                case DOWNLOAD -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(12, 4.5f, 12, 14.5f, paint);
                    path.moveTo(8, 10.8f);
                    path.lineTo(12, 14.8f);
                    path.lineTo(16, 10.8f);
                    canvas.drawPath(path, paint);
                    canvas.drawLine(5, 19, 19, 19, paint);
                }
                case CAPTURE -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(4, 9, 4, 4, paint);
                    canvas.drawLine(4, 4, 9, 4, paint);
                    canvas.drawLine(15, 4, 20, 4, paint);
                    canvas.drawLine(20, 4, 20, 9, paint);
                    canvas.drawLine(4, 15, 4, 20, paint);
                    canvas.drawLine(4, 20, 9, 20, paint);
                    canvas.drawLine(15, 20, 20, 20, paint);
                    canvas.drawLine(20, 20, 20, 15, paint);
                    paint.setStyle(Paint.Style.FILL);
                    path.moveTo(10, 8.8f);
                    path.lineTo(15.2f, 12);
                    path.lineTo(10, 15.2f);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case HISTORY -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawCircle(12, 12, 8.2f, paint);
                    canvas.drawLine(12, 7.5f, 12, 12, paint);
                    canvas.drawLine(12, 12, 15, 14, paint);
                }
                case CUE -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(6.5f, 4.5f, 6.5f, 19.5f, paint);
                    path.moveTo(6.5f, 5.5f);
                    path.lineTo(18.5f, 5.5f);
                    path.lineTo(15.2f, 9.5f);
                    path.lineTo(18.5f, 13.5f);
                    path.lineTo(6.5f, 13.5f);
                    canvas.drawPath(path, paint);
                }
                case REWIND -> {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawArc(5.2f, 5.2f, 18.8f, 18.8f, -35, 295, false, paint);
                    path.moveTo(5.2f, 5.8f);
                    path.lineTo(5.2f, 10.6f);
                    path.lineTo(10.0f, 10.6f);
                    canvas.drawPath(path, paint);
                }
            }
            canvas.restore();
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
