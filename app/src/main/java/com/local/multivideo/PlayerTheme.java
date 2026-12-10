package com.local.multivideo;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

final class PlayerTheme {
    static final int BACKGROUND = 0xff111719;
    static final int PANEL = 0xff1c2527;
    static final int VIDEO = 0xff080b0c;
    static final int BORDER = 0xff334144;
    static final int FOREGROUND = 0xfff0f5ef;
    static final int SECONDARY = 0xffb7c5be;
    static final int ACCENT = 0xffbef486;
    static final int ON_ACCENT = 0xff172310;

    private PlayerTheme() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout row(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    static TextView text(Context context, int size, int color) {
        TextView view = new TextView(context);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    static GradientDrawable shape(Context context, int color, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radius));
        if (border != 0) {
            drawable.setStroke(dp(context, 1), border);
        }
        return drawable;
    }

    static GradientDrawable borderStroke(Context context, int radius, int border, int widthDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(0x00000000);
        drawable.setCornerRadius(dp(context, radius));
        drawable.setStroke(dp(context, widthDp), border);
        return drawable;
    }

    static Button button(Context context, int label, boolean primary) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(14);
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
        int fill = primary ? ACCENT : PANEL;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44000000),
                shape(context, fill, 12, primary ? 0 : BORDER), null));
        return button;
    }

    static ImageButton iconButton(Context context, Symbol symbol, int color) {
        ImageButton button = new ImageButton(context);
        button.setPadding(0, 0, 0, 0);
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null,
                shape(context, 0xffffffff, 10, 0)));
        button.setImageDrawable(new ControlIcon(context, symbol, color));
        return button;
    }

    static PopupWindow panelPopup(View content, int widthDp) {
        Context context = content.getContext();
        PopupWindow popup = new PopupWindow(content, dp(context, widthDp),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(shape(context, PANEL, 12, BORDER));
        popup.setElevation(dp(context, 8));
        popup.setOutsideTouchable(true);
        return popup;
    }

    enum Symbol { PLAY, PAUSE, SOUND, MUTE, CLOSE, RETRY, RESIZE }

    static final class ControlIcon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int size;
        private final Symbol symbol;

        ControlIcon(Context context, Symbol symbol, int color) {
            this.symbol = symbol;
            size = dp(context, 20);
            paint.setColor(color);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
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
                    path.moveTo(7, 4);
                    path.lineTo(20, 12);
                    path.lineTo(7, 20);
                    path.close();
                    canvas.drawPath(path, paint);
                }
                case PAUSE -> {
                    canvas.drawRoundRect(6, 4, 10, 20, 1, 1, paint);
                    canvas.drawRoundRect(14, 4, 18, 20, 1, 1, paint);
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
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(19, 9, 9, 19, paint);
                    canvas.drawLine(19, 15, 15, 19, paint);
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
