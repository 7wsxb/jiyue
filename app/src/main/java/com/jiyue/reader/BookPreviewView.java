package com.jiyue.reader;

import android.content.Context;
import android.graphics.text.LineBreaker;
import android.text.Layout;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

/** The description or chapter excerpt in the download sheet. */
final class BookPreviewView extends TextView {
    private static final int COLLAPSED_LINES = 2;
    private boolean hasPreview;
    private boolean expanded;
    private final OnClickListener toggle = view -> setExpanded(!expanded);

    BookPreviewView(Context context, ReadingSettings appearance) {
        super(context);
        setIncludeFontPadding(false);
        setTextSize(14);
        setTextColor(appearance.panelInk(202));
        setLineSpacing(Ui.dp(context, 2), 1f);
        setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE);
        setBackground(null);
        setLoading();
    }

    void setLoading() {
        show("正在加载简介…", false);
    }

    void setPreview(String value) {
        String preview = value == null ? "" : value.trim();
        show(preview.isEmpty() ? "暂无简介" : preview, !preview.isEmpty());
    }

    void replacePreview(String value) {
        String preview = value == null ? "" : value.trim();
        if (!preview.isEmpty()) updateText(preview, true);
    }

    private void show(String value, boolean available) {
        enableToggle(false);
        setExpanded(false);
        updateText(value, available);
    }

    private void updateText(String value, boolean available) {
        hasPreview = available;
        setText(value);
        requestLayout();
    }

    private void setExpanded(boolean expand) {
        expanded = expand;
        setMaxLines(expand ? Integer.MAX_VALUE : COLLAPSED_LINES);
        setEllipsize(expand ? null : TextUtils.TruncateAt.END);
    }

    @Override protected void onMeasure(int width, int height) {
        super.onMeasure(width, height);
        Layout layout = getLayout();
        int lines = layout == null ? 0 : layout.getLineCount();
        enableToggle(hasPreview && lines > 0
                && (lines > COLLAPSED_LINES || layout.getEllipsisCount(lines - 1) > 0));
    }

    private void enableToggle(boolean enabled) {
        if (isClickable() == enabled) return;
        setOnClickListener(enabled ? toggle : null);
        setClickable(enabled);
        setFocusable(enabled);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (isClickable()) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,
                    expanded ? "收起简介" : "展开简介"));
        }
    }
}
