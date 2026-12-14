package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Ui {
    static final int PAPER = 0xFFF8F6EF;
    static final int INK = 0xFF202E29;
    static final int MUTED = 0xFF52635B;
    static final int GREEN = 0xFF244D42;
    static final int PALE = 0xFFE7EBDF;
    static final int RULE = 0xFFD8DBCF;
    static final int MATCH = -1;
    static final int WRAP = -2;

    static int dp(Context context, float value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    static int accent(ReadingSettings appearance) { return appearance.dark() ? 0xFFAFD8C8 : GREEN; }
    static int danger(ReadingSettings appearance) { return appearance.dark() ? 0xFFFFB4A9 : 0xFFA43F37; }

    static void feedback(View anchor, ReadingSettings appearance, String message) {
        if (anchor == null || message == null || message.isEmpty()) return;
        View content = anchor.getRootView().findViewById(android.R.id.content);
        if (!(content instanceof FrameLayout)) return;
        FrameLayout host = (FrameLayout) content;
        View previous = host.findViewById(R.id.operation_feedback);
        if (previous != null) host.removeView(previous);

        Context c = host.getContext();
        TextView note = text(c, message, 15, appearance.dark() ? 0xFF142821 : 0xFFFFFFFF);
        note.setId(R.id.operation_feedback);
        note.setGravity(Gravity.CENTER);
        note.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        note.setBackground(surface(c, accent(appearance), 14));
        pad(note, 18, 12);
        note.setElevation(dp(c, 4));
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        position.setMargins(dp(c, 16), 0, dp(c, 16), dp(c, 20));
        host.addView(note, position);
        int timeout = 3500;
        if (Build.VERSION.SDK_INT >= 29) {
            AccessibilityManager manager = c.getSystemService(AccessibilityManager.class);
            if (manager != null) timeout = manager.getRecommendedTimeoutMillis(timeout,
                    AccessibilityManager.FLAG_CONTENT_TEXT);
        }
        note.postDelayed(() -> host.removeView(note), timeout);
    }

    static void pad(View view, int x, int y) {
        int h = dp(view.getContext(), x);
        int v = dp(view.getContext(), y);
        view.setPadding(h, v, h, v);
    }

    static LinearLayout column(Context c) {
        LinearLayout layout = new LinearLayout(c);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout row(Context c) {
        LinearLayout layout = new LinearLayout(c);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    static TextView text(Context c, String value, int sp, int color) {
        TextView view = new TextView(c);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    static void bold(TextView view) {
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
    }

    static GradientDrawable surface(Context c, int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(c, radius));
        return shape;
    }

    static void buttonColor(Button button, int fill, int ink) {
        RippleDrawable bg = new RippleDrawable(ColorStateList.valueOf(0x337F897C),
                surface(button.getContext(), fill, 12), null);
        button.setBackgroundTintList(null);
        button.setBackground(bg);
        button.setTextColor(ink);
    }

    static Button button(Context c, String label, int fill, int ink) {
        Button button = new Button(c);
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(c, 48));
        button.setMinimumHeight(dp(c, 48));
        button.setStateListAnimator(null);
        button.setElevation(0);
        buttonColor(button, fill, ink);
        pad(button, 12, 4);
        return button;
    }

    static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, WRAP, 1);
    }

    static void gap(LinearLayout layout, int dp) {
        View gap = new View(layout.getContext());
        if (layout.getOrientation() == LinearLayout.VERTICAL) {
            layout.addView(gap, 1, dp(layout.getContext(), dp));
        } else {
            layout.addView(gap, dp(layout.getContext(), dp), 1);
        }
    }

    static void rule(LinearLayout layout, int color) {
        View line = new View(layout.getContext());
        line.setBackgroundColor(color);
        layout.addView(line, MATCH, dp(layout.getContext(), 1));
    }

    private Ui() {}
}
