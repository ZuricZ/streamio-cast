package app.streamiocast.extension;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * The subtitle panel of the cast screen, in the style of the "Cast to" list: the subtitle's name,
 * then timing and size, each with − and + buttons, and Reset / Done. Framework views only.
 */
final class CastSubtitlesView extends LinearLayout {
    private static final int CARD = 0xFF1E1C26;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int TEXT_DIM = 0x99FFFFFF;
    private static final int BUTTON = 0x1FFFFFFF;

    interface Listener {
        /** @param direction -1 for earlier, 1 for later */
        void onDelayStep(int direction);

        /** @param direction -1 for smaller, 1 for bigger */
        void onSizeStep(int direction);

        void onReset();

        void onDone();
    }

    private final Typeface regular;
    private final Typeface bold;
    private final TextView name;
    private final TextView delayValue;
    private final TextView delayNote;
    private final View delayMinus;
    private final View delayPlus;
    private final TextView sizeValue;

    CastSubtitlesView(Context context, Listener listener) {
        super(context);
        regular = font(context, "plusjakartasans_medium", Typeface.DEFAULT);
        bold = font(context, "plusjakartasans_bold", Typeface.DEFAULT_BOLD);
        setOrientation(VERTICAL);
        GradientDrawable card = new GradientDrawable();
        card.setColor(CARD);
        card.setCornerRadius(dp(24));
        setBackground(card);
        setPadding(0, 0, 0, dp(14));

        TextView title = text(20, TEXT, bold);
        title.setText("Subtitles");
        title.setPadding(dp(24), dp(22), dp(24), 0);
        addView(title);
        name = text(13, TEXT_DIM, regular);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(dp(24), dp(2), dp(24), dp(10));
        addView(name);

        delayValue = text(16, TEXT, bold);
        delayMinus = stepButton("−", "Earlier", v -> listener.onDelayStep(-1));
        delayPlus = stepButton("+", "Later", v -> listener.onDelayStep(1));
        addView(row("Timing", delayMinus, delayValue, delayPlus));
        delayNote = text(12, TEXT_DIM, regular);
        delayNote.setPadding(dp(24), 0, dp(24), dp(6));
        addView(delayNote);

        sizeValue = text(16, TEXT, bold);
        addView(row("Size", stepButton("−", "Smaller", v -> listener.onSizeStep(-1)), sizeValue,
                stepButton("+", "Bigger", v -> listener.onSizeStep(1))));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(dp(12), dp(10), dp(12), 0);
        actions.addView(action("Reset", v -> listener.onReset()));
        actions.addView(new View(context), new LayoutParams(0, 1, 1));
        actions.addView(action("Done", v -> listener.onDone()));
        addView(actions);
    }

    /**
     * @param delayMs subtitle delay; positive shows them later
     * @param delayAvailable whether the receiver can change the timing while playing
     */
    void setValues(String subtitle, long delayMs, boolean delayAvailable, int sizePercent) {
        name.setText(TextUtils.isEmpty(subtitle) ? "From Stremio's player" : subtitle);
        delayValue.setText(String.format(Locale.ROOT, "%+.2f s", delayMs / 1000.0).replace("+0.00", "0.00"));
        delayMinus.setEnabled(delayAvailable);
        delayPlus.setEnabled(delayAvailable);
        delayMinus.setAlpha(delayAvailable ? 1f : 0.3f);
        delayPlus.setAlpha(delayAvailable ? 1f : 0.3f);
        delayValue.setAlpha(delayAvailable ? 1f : 0.5f);
        delayNote.setText(delayAvailable
                ? "− if the subtitles come too late, + if too early."
                : "Google's receiver cannot change the timing while playing. Set it in Stremio's player before casting.");
        sizeValue.setText(sizePercent + "%");
    }

    private View row(String label, View minus, TextView value, View plus) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(6), dp(20), dp(6));
        TextView labelView = text(16, TEXT, regular);
        labelView.setText(label);
        row.addView(labelView, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(minus, new LayoutParams(dp(44), dp(44)));
        value.setGravity(Gravity.CENTER);
        row.addView(value, new LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(plus, new LayoutParams(dp(44), dp(44)));
        return row;
    }

    private View stepButton(String label, String description, OnClickListener click) {
        TextView view = text(22, TEXT, bold);
        view.setText(label);
        view.setGravity(Gravity.CENTER);
        view.setContentDescription(description);
        view.setIncludeFontPadding(false);
        view.setPadding(0, 0, 0, dp(2));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(BUTTON);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), circle, null));
        view.setOnClickListener(click);
        return view;
    }

    private TextView action(String label, OnClickListener click) {
        TextView view = text(14, CastRemoteView.ACCENT, bold);
        view.setText(label);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        view.setPadding(dp(12), 0, dp(12), 0);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(20));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, mask));
        view.setOnClickListener(click);
        return view;
    }

    private TextView text(int sp, int color, Typeface typeface) {
        TextView view = new TextView(getContext());
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(typeface);
        return view;
    }

    private static Typeface font(Context context, String name, Typeface fallback) {
        try {
            int id = context.getResources().getIdentifier(name, "font", context.getPackageName());
            if (id != 0) return context.getResources().getFont(id);
        } catch (RuntimeException e) {
            Log.w(CastHook.TAG, "Font " + name + " failed", e);
        }
        return fallback;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
