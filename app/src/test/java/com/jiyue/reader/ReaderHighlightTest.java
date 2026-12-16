package com.jiyue.reader;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 34})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ReaderHighlightTest {
    private final ReaderHighlight highlight = new ReaderHighlight();

    private static Layout layout(String text, int columns) {
        TextPaint paint = new TextPaint();
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(22);
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint,
                        (int) Math.ceil(paint.measureText("a") * columns))
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setIncludePad(false).setLineSpacing(12, 1f).build();
    }

    private static ReadAloudState playing(String text, int offset, String spoken) {
        return new ReadAloudState(ReadAloudState.Phase.PLAYING, "book", "", "", spoken, "",
                1, 2, offset, 1f, false, text.length(), text);
    }

    private Bitmap draw(Layout layout, int chapter) {
        Bitmap bitmap = Bitmap.createBitmap(layout.getWidth(), layout.getHeight(), Bitmap.Config.ARGB_8888);
        highlight.draw(new Canvas(bitmap), chapter, layout);
        return bitmap;
    }

    @Test public void rangeStartsAtSecondOccurrenceAndSkipsIndentAndLineSpacing() {
        String text = "Repeat.\n  Repeat.\nAfter.";
        Layout layout = layout(text, 16);
        ReadAloudState state = playing(text, 8, "Repeat.");
        assertEquals(10, state.sentenceStart());
        assertEquals(18, state.neighborOffset(1));
        highlight.set(state);
        Bitmap image = draw(layout, 1);
        int x = (int) layout.getPrimaryHorizontal(11);
        int y = layout.getLineBaseline(1);
        assertEquals(0, image.getPixel(x, layout.getLineBaseline(0)));
        assertEquals(0, image.getPixel(2, y));
        assertEquals(38, Color.alpha(image.getPixel(x, y)));
        assertEquals(0, image.getPixel((int) layout.getPrimaryHorizontal(17) + 2, y));
        assertEquals(0, image.getPixel(x, layout.getLineBottom(1) - 2));
        assertEquals(0, draw(layout, 0).getPixel(x, y));
        assertEquals(0, draw(layout(text.replace("Repeat", "Edited"), 16), 1).getPixel(x, y));
        highlight.set(null);
        assertEquals(0, draw(layout, 1).getPixel(x, y));
    }

    @Test public void softWrapsStopAtTextEdgesAndUseTheSelectedPaperColor() {
        String text = "abcdefghijklmnopqrstuvw";
        Layout layout = layout(text, 10);
        int end = layout.getLineStart(1) + 3;
        highlight.set(playing(text, 5, text.substring(5, end)));
        int right = layout.getWidth() - 4;
        for (ReadingSettings.Paper paper : ReadingSettings.Paper.values()) {
            highlight.setColor(paper.highlight);
            Bitmap image = draw(layout, 1);
            int first = layout.getLineBaseline(0), second = layout.getLineBaseline(1);
            assertEquals(0, image.getPixel(2, first));
            int color = image.getPixel(right, first);
            assertEquals(38, Color.alpha(color));
            // Sample an identically premultiplied swatch, since alpha 38 quantizes RGB.
            Paint swatch = new Paint();
            swatch.setColor((paper.highlight & 0xffffff) | 0x26000000);
            new Canvas(image).drawRect(0, 0, 1, 1, swatch);
            assertEquals(image.getPixel(0, 0), color);
            assertEquals(color, image.getPixel(2, second));
            assertEquals(0, image.getPixel(right, second));
            assertEquals(0, image.getPixel(2, layout.getLineBaseline(2)));
        }
    }

    @Test public void longSplitAndSurrogatePairUseOriginalUtf16Positions() {
        String text = "　🌙山风吹过山坡。\r\n　🌙山风吹过山坡。";
        int second = text.lastIndexOf('　');
        SpeechSegmenter.Segment segment = SpeechSegmenter.firstAtOrAfter(text, second, 5);
        ReadAloudState state = playing(text, segment.start, segment.text);
        assertEquals("🌙山风", state.sentence);
        assertEquals(second + 1, state.sentenceStart());
        assertEquals(second + 5, state.neighborOffset(1));
        assertTrue(state.matchesSentence(text));
        assertFalse(state.matchesSentence(text.substring(0, second)));
        assertTrue(playing(text, segment.end, "吹过山坡。").continuesAfter(state));
    }
}
