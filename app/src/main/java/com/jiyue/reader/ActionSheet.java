package com.jiyue.reader;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

/** An app-styled dialog with a scrollable body and persistent actions. */
final class ActionSheet extends Dialog {
    private final ReadingSettings appearance;
    private final Context themed;
    private final LinearLayout header, footer, card;
    private final FrameLayout body;
    private final TextView heading;
    private final Button[] actions = new Button[3];
    private ListView list;
    private int dangerRow = -1;

    ActionSheet(Context context, ReadingSettings appearance, String title) {
        super(context, appearance.dark() ? R.style.JiyueSheetNight : R.style.JiyueSheetDay);
        this.appearance = appearance;
        themed = getContext();
        Configuration config = context.getResources().getConfiguration();
        int verticalMarginDp = config.orientation == Configuration.ORIENTATION_LANDSCAPE ? 8 : 16;
        card = new LinearLayout(themed) {
            @Override protected void onMeasure(int width, int height) {
                int available = MeasureSpec.getSize(height);
                int limit = dp(config.screenHeightDp - 2 * verticalMarginDp);
                if (limit > 0) {
                    available = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED ? limit : Math.min(available, limit);
                    height = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST);
                }
                super.onMeasure(width, height);
            }
        };
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.surface(themed, appearance.shelfBackground(), 22));
        card.setClipToOutline(true);
        card.setFocusableInTouchMode(true);

        header = Ui.row(themed);
        header.setPadding(dp(20), dp(18), dp(20), dp(14));
        heading = Ui.text(themed, title, 21, appearance.panelText());
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        header.addView(heading, Ui.weight());
        card.addView(header, Ui.MATCH, Ui.WRAP);
        setTitle(title);

        body = new FrameLayout(themed);
        body.setPadding(dp(20), 0, dp(20), 0);
        card.addView(body, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP, 1));

        footer = Ui.row(themed);
        footer.setPadding(dp(20), dp(16), dp(20), dp(18));
        card.addView(footer, Ui.MATCH, Ui.WRAP);
        setContentView(card);
        setCanceledOnTouchOutside(true);
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        WindowManager.LayoutParams params = window.getAttributes();
        params.width = dp(Math.max(1, Math.min(config.screenWidthDp - 24, 480)));
        params.height = Ui.WRAP;
        params.gravity = Gravity.CENTER;
        params.dimAmount = appearance.dark() ? 0.56f : 0.32f;
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setAttributes(params);
    }

    void dockAtBottom() {
        Window window = getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setLayout(Math.min(dp(600), dp(themed.getResources().getConfiguration().screenWidthDp)), Ui.WRAP);
        GradientDrawable surface = Ui.surface(themed, appearance.shelfBackground(), 0);
        int r = dp(20);
        surface.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(surface);
        heading.setTextSize(18);
    }

    @Override public void setTitle(CharSequence title) {
        super.setTitle(title);
        if (heading != null) heading.setText(title);
    }

    void accessory(View view) {
        Ui.gap(header, 8);
        header.addView(view, Ui.WRAP, Ui.WRAP);
    }

    void message(String text) {
        TextView message = Ui.text(themed, text, 16, appearance.panelInk(220));
        message.setLineSpacing(dp(3), 1f);
        content(message);
    }

    void content(View view) {
        body.removeAllViews();
        if (view instanceof AbsListView || view instanceof ScrollView) {
            body.addView(view, Ui.MATCH, Ui.WRAP);
        } else {
            ScrollView scroll = new ScrollView(themed);
            scroll.setVerticalFadingEdgeEnabled(false);
            scroll.addView(view);
            body.addView(scroll, Ui.MATCH, Ui.WRAP);
        }
    }

    int accent() { return Ui.accent(appearance); }
    int danger() { return Ui.danger(appearance); }
    private int dp(int value) { return Ui.dp(themed, value); }

    void styleField(EditText field) {
        GradientDrawable normal = Ui.surface(themed, appearance.panelInk(9), 12);
        normal.setStroke(dp(1), appearance.panelInk(60));
        GradientDrawable focused = Ui.surface(themed, appearance.panelInk(9), 12);
        focused.setStroke(dp(2), accent());
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, focused);
        background.addState(new int[0], normal);
        field.setBackgroundTintList(null);
        field.setBackground(background);
        field.setTextColor(appearance.panelText());
        field.setHintTextColor(appearance.panelInk(165));
        field.setTextSize(16);
        field.setMinHeight(dp(48));
        Ui.pad(field, 14, 9);
    }

    void choices(String[] labels, IntConsumer selected) {
        createList(labels, false);
        list.setOnItemClickListener((parent, view, position, id) -> {
            dismiss();
            selected.accept(position);
        });
    }

    void multiChoices(String[] labels, boolean[] checked, BiConsumer<Integer, Boolean> changed) {
        createList(labels, true);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        for (int i = 0; i < checked.length; i++) if (checked[i]) list.setItemChecked(i, true);
        list.setOnItemClickListener((parent, view, position, id) -> {
            boolean selected = list.isItemChecked(position);
            checked[position] = selected;
            changed.accept(position, selected);
        });
    }

    ListView getListView() { return list; }

    void destructiveChoice(int index) {
        dangerRow = index;
        if (list != null) ((BaseAdapter) list.getAdapter()).notifyDataSetChanged();
    }

    ListView choiceList() {
        list = new ListView(themed);
        list.setBackground(Ui.surface(themed, appearance.panelInk(10), 14));
        list.setClipToOutline(true);
        list.setDivider(new ColorDrawable(appearance.panelInk(22)));
        list.setDividerHeight(dp(1));
        list.setSelector(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(32)), null,
                new ColorDrawable(Color.WHITE)));
        content(list);
        return list;
    }

    private void createList(String[] labels, boolean multiple) {
        choiceList();
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return labels.length; }
            @Override public String getItem(int position) { return labels[position]; }
            @Override public long getItemId(int position) { return position; }

            @Override public View getView(int position, View reusable, ViewGroup parent) {
                TextView row = (TextView) reusable;
                if (row == null) {
                    row = multiple ? new CheckedTextView(themed) : new TextView(themed);
                    row.setMinHeight(dp(54));
                    row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    row.setTextSize(16);
                    Ui.pad(row, 14, 12);
                    row.setCompoundDrawablePadding(dp(10));
                    if (multiple) {
                        CheckedTextView check = (CheckedTextView) row;
                        check.setCheckMarkTintList(null);
                        boolean rtl = list.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                        check.setCheckMarkDrawable(new InsetDrawable(checkMark(),
                                rtl ? 0 : dp(8), 0, rtl ? dp(8) : 0, 0));
                    } else {
                        Drawable next = themed.getDrawable(R.drawable.sheet_next).mutate();
                        next.setTint(appearance.panelInk(130));
                        row.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, next, null);
                    }
                }
                row.setTextColor(position == dangerRow ? danger() : appearance.panelText());
                row.setText(labelWithDetail(labels[position]));
                if (multiple) ((CheckedTextView) row).setChecked(list.isItemChecked(position));
                return row;
            }
        });
    }

    CharSequence labelWithDetail(String value) {
        int split = value.indexOf('\n');
        if (split < 0 || split == value.length() - 1) return value;
        SpannableString label = new SpannableString(value);
        label.setSpan(new RelativeSizeSpan(.84f), split + 1, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new ForegroundColorSpan(appearance.panelInk(175)), split + 1, value.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return label;
    }

    Drawable checkMark() {
        GradientDrawable outline = Ui.surface(themed, Color.TRANSPARENT, 6);
        outline.setStroke(dp(1), appearance.panelInk(138));
        outline.setSize(dp(22), dp(22));
        GradientDrawable fill = Ui.surface(themed, accent(), 6);
        fill.setSize(dp(22), dp(22));
        Drawable tick = themed.getDrawable(R.drawable.sheet_tick).mutate();
        LayerDrawable checked = new LayerDrawable(new Drawable[]{fill, tick});
        checked.setLayerGravity(1, Gravity.CENTER);
        checked.setLayerSize(1, dp(16), dp(16));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_checked}, checked);
        states.addState(new int[0], outline);
        return states;
    }

    void action(int which, String label, Runnable callback) {
        Button button = Ui.button(themed, label, Color.TRANSPARENT, accent());
        button.setSingleLine(false);
        button.setGravity(Gravity.CENTER);
        Ui.pad(button, 6, 8);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setOnClickListener(v -> {
            dismiss();
            if (callback != null) callback.run();
        });
        actions[index(which)] = button;
        styleButton(which, false);

        footer.removeAllViews();
        for (Button item : actions) {
            if (item == null) continue;
            if (footer.getChildCount() > 0) Ui.gap(footer, 8);
            footer.addView(item, Ui.weight());
        }
    }

    void destructive(int which) { styleButton(which, true); }
    Button getButton(int which) { return actions[index(which)]; }

    private static int index(int which) {
        if (which == DialogInterface.BUTTON_NEGATIVE) return 0;
        if (which == DialogInterface.BUTTON_NEUTRAL) return 1;
        if (which == DialogInterface.BUTTON_POSITIVE) return 2;
        throw new IllegalArgumentException("Unknown dialog button: " + which);
    }

    private void styleButton(int which, boolean destructive) {
        boolean primary = which == DialogInterface.BUTTON_POSITIVE;
        int tint = destructive ? danger() : accent();
        int fill = primary ? tint : appearance.panelInk(16);
        int ink = primary ? (appearance.dark() ? 0xFF142821 : Color.WHITE)
                : (destructive ? danger() : appearance.panelText());
        int[][] states = {new int[]{-android.R.attr.state_enabled}, new int[0]};
        GradientDrawable surface = Ui.surface(themed, fill, 12);
        surface.setColor(new ColorStateList(states, new int[]{appearance.panelInk(13), fill}));
        Button button = getButton(which);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(42)), surface, null));
        button.setTextColor(new ColorStateList(states, new int[]{appearance.panelInk(112), ink}));
    }
}
