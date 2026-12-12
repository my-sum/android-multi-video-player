package com.local.multivideo.player;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.local.multivideo.R;

import java.util.function.BiConsumer;

import static com.local.multivideo.core.PlayerTheme.*;

/** User-selected number of simultaneous players. Older installations default to four. */
public final class CanvasLimit {
    public static final String KEY = "pane_limit";
    public static final int MIN = 1, DEFAULT = 4, MAX = 16;

    private CanvasLimit() {}

    public static boolean valid(int value) {
        return value >= MIN && value <= MAX;
    }

    static int parse(String text) {
        try {
            int value = Integer.parseInt(text.trim());
            return valid(value) ? value : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static void show(Context context, int current, boolean canPlay, BiConsumer<Integer, Boolean> apply) {
        LinearLayout body = column(context);
        int padding = dp(context, 20);
        body.setPadding(padding, dp(context, 12), padding, dp(context, 8));
        LinearLayout stepper = row(context);
        int size = dp(context, 44);
        Button minus = button(context, R.string.limit_minus, false);
        minus.setContentDescription(context.getString(R.string.limit_lower));
        stepper.addView(minus, new LinearLayout.LayoutParams(size, size));

        EditText input = new EditText(context);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setGravity(Gravity.CENTER);
        input.setSelectAllOnFocus(true);
        input.setContentDescription(context.getString(R.string.pane_limit));
        input.setText(String.valueOf(current));
        stepper.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        Button plus = button(context, R.string.limit_plus, false);
        plus.setContentDescription(context.getString(R.string.limit_raise));
        stepper.addView(plus, new LinearLayout.LayoutParams(size, size));
        body.addView(stepper);
        minus.setOnClickListener(v -> adjust(input, current, -1));
        plus.setOnClickListener(v -> adjust(input, current, 1));

        LinearLayout presets = row(context);
        for (int preset : new int[]{DEFAULT, 6, 9, 12, MAX}) {
            Button pick = button(context, R.string.pane_limit, false);
            pick.setText(String.valueOf(preset));
            pick.setContentDescription(context.getString(R.string.pane_limit_value, preset));
            pick.setPadding(0, 0, 0, 0);
            pick.setOnClickListener(v -> setValue(input, preset));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(context, 36), 1);
            lp.setMargins(dp(context, 2), dp(context, 10), dp(context, 2), dp(context, 12));
            presets.addView(pick, lp);
        }
        body.addView(presets);
        TextView hint = text(context, 13, SECONDARY);
        hint.setText(context.getString(R.string.pane_limit_hint, MIN, MAX, DEFAULT));
        body.addView(hint);
        ScrollView scroll = new ScrollView(context);
        scroll.addView(body);
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(R.string.pane_limit).setView(scroll)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(canPlay ? R.string.limit_play : R.string.limit_save, null);
        if (canPlay) builder.setNeutralButton(R.string.limit_save_only, null);
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                v -> submit(dialog, input, canPlay, apply));
        if (canPlay) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(
                v -> submit(dialog, input, false, apply));
    }

    private static void adjust(EditText input, int current, int step) {
        int value = parse(input.getText().toString());
        setValue(input, Math.max(MIN, Math.min(MAX, (value == 0 ? current : value) + step)));
    }

    private static void setValue(EditText input, int value) {
        input.setError(null);
        input.setText(String.valueOf(value));
        input.setSelection(input.length());
    }

    private static void submit(AlertDialog dialog, EditText input, boolean play,
                               BiConsumer<Integer, Boolean> apply) {
        int value = parse(input.getText().toString());
        if (value == 0) {
            input.requestFocus();
            input.setError(input.getContext().getString(R.string.invalid_pane_limit, MIN, MAX));
            return;
        }
        dialog.dismiss();
        apply.accept(value, play);
    }
}
