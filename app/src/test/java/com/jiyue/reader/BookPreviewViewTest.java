package com.jiyue.reader;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class BookPreviewViewTest {
    private BookPreviewView preview;
    private FrameLayout host;

    @Before public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        preview = new BookPreviewView(context, new ReadingSettings(context));
        host = new FrameLayout(context);
        host.addView(preview, Ui.MATCH, Ui.WRAP);
    }

    @Test public void tappingEllipsizedTextExpandsAndCollapsesTheSameDescription() {
        String description = "春天上山\n夏日过桥\n秋风入林\n冬雪归家";
        preview.setPreview(description);
        layoutAt(400);
        assertEquals(2, preview.getMaxLines());
        assertEquals(TextUtils.TruncateAt.END, preview.getEllipsize());
        assertEquals(2, preview.getLineCount());
        assertTrue(preview.getLayout().getEllipsisCount(1) > 0);
        assertEquals("展开简介", clickActionLabel());
        int collapsedHeight = preview.getHeight();

        preview.setPressed(true);
        assertNull(preview.getBackground());
        assertNull(preview.getForeground());
        preview.setPressed(false);
        assertTrue(preview.performClick());
        layoutAt(400);
        assertEquals(4, preview.getLineCount());
        assertEquals(0, preview.getLayout().getEllipsisCount(3));
        assertTrue(preview.getHeight() > collapsedHeight);
        assertEquals(description, preview.getText().toString());
        assertEquals("收起简介", clickActionLabel());

        assertTrue(preview.performClick());
        layoutAt(400);
        assertEquals(collapsedHeight, preview.getHeight());
        assertTrue(preview.getLayout().getEllipsisCount(1) > 0);
    }

    @Test public void twoFullLinesAndUnavailableTextHaveNoClickAction() {
        preview.setPreview("共两行\n下半段");
        layoutAt(400);
        assertEquals(2, preview.getLineCount());
        assertEquals(0, preview.getLayout().getEllipsisCount(1));
        assertFalse(preview.isClickable());
        assertFalse(preview.performClick());

        preview.setLoading();
        layoutAt(20);
        assertFalse(preview.isClickable());
        preview.setPreview("  ");
        layoutAt(20);
        assertEquals("暂无简介", preview.getText().toString());
        assertFalse(preview.isClickable());
    }

    @Test public void fullerDescriptionPreservesReadersExpansionChoice() {
        String partial = "渡口来信\n船靠岸时\n旅人读到…";
        String full = "渡口来信\n船靠岸时\n旅人读到了回信\n他决定在渡口等。";
        preview.setPreview(partial);
        layoutAt(400);
        assertTrue(preview.performClick());
        preview.replacePreview(full);
        layoutAt(400);
        assertEquals(full, preview.getText().toString());
        assertEquals(4, preview.getLineCount());
        assertEquals("收起简介", clickActionLabel());

        assertTrue(preview.performClick());
        String longer = full + "\n第二封信也寄到了。";
        preview.replacePreview(longer);
        layoutAt(400);
        assertEquals(longer, preview.getText().toString());
        assertEquals(2, preview.getLineCount());
        assertTrue(preview.getLayout().getEllipsisCount(1) > 0);
        assertEquals("展开简介", clickActionLabel());
    }

    @Test public void widthFontSizeAndNewSourceUpdateTheToggle() {
        String description = "春风吹绿河岸，旅人穿过山门，沿着溪水走进山谷。";
        preview.setPreview(description);
        int fullWidth = (int) Math.ceil(preview.getPaint().measureText(description)) + 10;
        layoutAt(fullWidth);
        assertFalse(preview.isClickable());
        layoutAt(fullWidth / 4);
        assertTrue(preview.isClickable());
        assertTrue(preview.getLayout().getEllipsisCount(1) > 0);

        layoutAt(fullWidth);
        assertFalse(preview.isClickable());
        preview.setTextSize(34);
        layoutAt(fullWidth);
        assertTrue(preview.isClickable());
        assertTrue(preview.performClick());
        layoutAt(fullWidth);
        assertTrue(preview.getLineCount() > 2);

        preview.setPreview("另一个来源\n对应的简介\n第三行");
        layoutAt(400);
        assertEquals(2, preview.getLineCount());
        assertEquals("展开简介", clickActionLabel());
        preview.setPreview("短简介");
        layoutAt(400);
        assertFalse(preview.isClickable());
        assertFalse(preview.isFocusable());
    }

    private CharSequence clickActionLabel() {
        AccessibilityNodeInfo info = preview.createAccessibilityNodeInfo();
        for (AccessibilityNodeInfo.AccessibilityAction action : info.getActionList()) {
            if (action.getId() == AccessibilityNodeInfo.ACTION_CLICK) return action.getLabel();
        }
        return null;
    }

    private void layoutAt(int width) {
        host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        host.layout(0, 0, width, host.getMeasuredHeight());
    }
}
