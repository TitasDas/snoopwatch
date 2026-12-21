package dev.titasdas.snoopwatch;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The look of the app in one place: colours, type sizes, spacing and the few
 * building blocks every screen uses. The same system is used by lanwatch.
 * Spacing is on a 4dp grid, cards have a 16dp corner and a hairline border,
 * and every button is at least 48dp tall.
 */
final class Ui {
    static final int TITLE = 20, SECTION = 18, HEADING = 16, BODY = 14, SMALL = 13, LABEL = 12, NUMBER = 26;
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    final Context c;
    final int bg, surface, surfaceAlt, hairline, outline, text, muted, primary, onPrimary;
    private final int[] fg = new int[4], tint = new int[4];

    Ui(Context c) {
        this.c = c;
        bg = c.getColor(R.color.bg);
        surface = c.getColor(R.color.surface);
        surfaceAlt = c.getColor(R.color.surface_alt);
        hairline = c.getColor(R.color.hairline);
        outline = c.getColor(R.color.outline);
        text = c.getColor(R.color.text);
        muted = c.getColor(R.color.text_muted);
        primary = c.getColor(R.color.primary);
        onPrimary = c.getColor(R.color.on_primary);
        fg[Scanner.INFO] = c.getColor(R.color.ok);             tint[Scanner.INFO] = c.getColor(R.color.ok_bg);
        fg[Scanner.MEDIUM] = c.getColor(R.color.check);        tint[Scanner.MEDIUM] = c.getColor(R.color.check_bg);
        fg[Scanner.HIGH] = c.getColor(R.color.high);           tint[Scanner.HIGH] = c.getColor(R.color.high_bg);
        fg[Scanner.CRITICAL] = c.getColor(R.color.critical);   tint[Scanner.CRITICAL] = c.getColor(R.color.critical_bg);
    }

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    private static int level(int severity) { return Math.max(Scanner.INFO, Math.min(Scanner.CRITICAL, severity)); }

    /** Text colour for a severity. */
    int fg(int severity) { return fg[level(severity)]; }

    /** Tinted surface for a severity. */
    int tint(int severity) { return tint[level(severity)]; }

    /** Each severity has its own shape, so it does not rely on colour: tick, diamond, triangle, octagon. */
    static int icon(int severity) {
        switch (level(severity)) {
            case Scanner.CRITICAL: return R.drawable.ic_status_critical;
            case Scanner.HIGH: return R.drawable.ic_status_high;
            case Scanner.MEDIUM: return R.drawable.ic_status_check;
            default: return R.drawable.ic_status_ok;
        }
    }

    static String label(int severity) {
        switch (level(severity)) {
            case Scanner.CRITICAL: return "Critical";
            case Scanner.HIGH: return "High";
            case Scanner.MEDIUM: return "Check";
            default: return "OK";
        }
    }

    GradientDrawable shape(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    /** A shape that shows a ripple when pressed. */
    Drawable pressable(int fill, int stroke, float radiusDp) {
        GradientDrawable mask = shape(0xFFFFFFFF, 0, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf((text & 0x00FFFFFF) | 0x24000000), shape(fill, stroke, radiusDp), mask);
    }

    TextView text(CharSequence s, int sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, sp >= HEADING ? 1.1f : 1.2f);
        return t;
    }

    TextView medium(CharSequence s, int sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(MEDIUM);
        return t;
    }

    /** Section heading, announced as a heading by screen readers. */
    TextView section(String s) {
        TextView t = medium(s, SECTION, text);
        t.setAccessibilityHeading(true);
        t.setLayoutParams(gap(28));
        return t;
    }

    ImageView icon(int res, int color, int sizeDp) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setImageTintList(ColorStateList.valueOf(color));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    /** A small label on a tinted background: the severity word, or a tag. */
    TextView pill(String s, int color, int fill) {
        TextView t = medium(s, LABEL, color);
        t.setBackground(shape(fill, 0, 8));
        t.setPadding(dp(8), dp(3), dp(8), dp(3));
        return t;
    }

    /** Severity marker: the shape icon and the word, side by side. */
    LinearLayout severity(int severity) {
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(icon(icon(severity), fg(severity), 20));
        TextView p = pill(label(severity), fg(severity), tint(severity));
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(8);
        row.addView(p, lp);
        return row;
    }

    /** Marker for something to read that has no severity. */
    LinearLayout note() {
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(icon(R.drawable.ic_status_info, muted, 20));
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(8);
        row.addView(pill("Note", muted, surfaceAlt), lp);
        return row;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    /** White card with a hairline border. */
    LinearLayout card() {
        LinearLayout l = column();
        l.setBackground(shape(surface, hairline, 16));
        l.setPadding(dp(16), dp(16), dp(16), dp(16));
        l.setLayoutParams(gap(12));
        return l;
    }

    static final int PRIMARY = 0, SECONDARY = 1, QUIET = 2;

    Button button(String label, int kind, Runnable action) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTypeface(MEDIUM);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setStateListAnimator(null);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setMinWidth(dp(96));
        b.setMinimumWidth(dp(96));
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        if (kind == PRIMARY) {
            b.setTextColor(onPrimary);
            b.setBackground(pressable(primary, 0, 12));
        } else if (kind == SECONDARY) {
            b.setTextColor(primary);
            b.setBackground(pressable(surface, outline, 12));
        } else {
            b.setTextColor(primary);
            b.setBackground(pressable(0, 0, 12));
        }
        b.setOnClickListener(v -> action.run());
        return b;
    }

    /** Buttons side by side with equal widths. */
    LinearLayout buttons(Button... bs) {
        LinearLayout r = row();
        r.setLayoutParams(gap(12));
        for (int i = 0; i < bs.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
            if (i > 0) lp.leftMargin = dp(12);
            r.addView(bs[i], lp);
        }
        return r;
    }

    LinearLayout.LayoutParams gap(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    LinearLayout.LayoutParams wrap(int topDp) {
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = dp(topDp);
        return lp;
    }
}
