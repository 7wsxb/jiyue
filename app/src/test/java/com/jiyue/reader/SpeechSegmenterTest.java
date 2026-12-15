package com.jiyue.reader;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SpeechSegmenterTest {
    private static List<SpeechSegmenter.Segment> scan(String text, int maxLength) {
        List<SpeechSegmenter.Segment> segments = new ArrayList<>();
        SpeechSegmenter.scan(text, maxLength, segments::add);
        return segments;
    }

    @Test public void quotesAndRepeatedPunctuationStayWithTheSentence() {
        String text = "他说：“好！”然后走了。";
        List<SpeechSegmenter.Segment> segments = scan(text, 160);
        assertEquals(2, segments.size());
        assertEquals("他说：“好！”", segments.get(0).text);
        assertEquals("然后走了。", segments.get(1).text);
        assertEquals(0, segments.get(0).start);
        assertEquals(segments.get(0).end, segments.get(1).start);
        assertEquals(text.length(), segments.get(1).end);
    }

    @Test public void newlinesAndBlankLinesSeparateAndSkipWhitespace() {
        String text = "第一句。\n\n   \n第二句！\n第三句";
        List<SpeechSegmenter.Segment> segments = scan(text, 160);
        assertEquals(3, segments.size());
        assertEquals("第一句。", segments.get(0).text);
        assertEquals("第二句！", segments.get(1).text);
        assertEquals("第三句", segments.get(2).text);
        assertTrue(segments.get(1).start > segments.get(0).end);
        assertTrue(segments.get(2).end == text.length());
    }

    @Test public void decimalsAndAbbreviationsDoNotEndSentences() {
        String text = "圆周率是 3.14。Mr. Smith 来了！真的吗……是的.";
        List<SpeechSegmenter.Segment> segments = scan(text, 160);
        assertEquals(4, segments.size());
        assertEquals("圆周率是 3.14。", segments.get(0).text);
        assertEquals("Mr. Smith 来了！", segments.get(1).text);
        assertEquals("真的吗……", segments.get(2).text);
        assertEquals("是的.", segments.get(3).text);
    }

    @Test public void longSentenceSplitsAtPunctuationAndRespectsLimit() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 40; i++) builder.append("很长的分句").append(i % 5 == 4 ? "，" : "");
        String text = builder.toString();
        List<SpeechSegmenter.Segment> segments = scan(text, 30);
        assertTrue(segments.size() > 1);
        StringBuilder joined = new StringBuilder();
        for (SpeechSegmenter.Segment segment : segments) {
            assertTrue(segment.text.length() <= 30);
            joined.append(segment.text);
        }
        assertEquals(text, joined.toString());
    }

    @Test public void emojiSurrogatesAreNeverSplit() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 40; i++) builder.append("🌙");
        String text = builder.toString();
        List<SpeechSegmenter.Segment> segments = scan(text, 9);
        assertTrue(segments.size() > 1);
        StringBuilder joined = new StringBuilder();
        for (SpeechSegmenter.Segment segment : segments) {
            assertTrue(segment.text.length() <= 9);
            assertFalse(Character.isLowSurrogate(segment.text.charAt(0)));
            assertFalse(Character.isHighSurrogate(segment.text.charAt(segment.text.length() - 1)));
            joined.append(segment.text);
        }
        assertEquals(text, joined.toString());
    }

    @Test public void chunkedInputProducesTheSameOffsets() {
        String text = "他说：“第一句！”\n第二句 3.14 结束。";
        List<SpeechSegmenter.Segment> whole = scan(text, 160);
        List<SpeechSegmenter.Segment> fed = new ArrayList<>();
        SpeechSegmenter segmenter = new SpeechSegmenter(160);
        for (int i = 0; i < text.length(); i += 3) {
            int end = Math.min(text.length(), i + 3);
            segmenter.feed(text.substring(i, end), i);
        }
        segmenter.finish(fed::add);
        assertEquals(whole.size(), fed.size());
        for (int i = 0; i < whole.size(); i++) {
            assertEquals(whole.get(i).start, fed.get(i).start);
            assertEquals(whole.get(i).end, fed.get(i).end);
            assertEquals(whole.get(i).text, fed.get(i).text);
        }
    }

    @Test public void firstAtOrAfterFindsContainingSentenceAndNextChapterEnd() {
        String text = "第一句。第二句！";
        SpeechSegmenter.Segment segment = SpeechSegmenter.firstAtOrAfter(text, 5, 160);
        assertNotNull(segment);
        assertEquals("第二句！", segment.text);
        assertEquals(4, segment.start);
        assertNull(SpeechSegmenter.firstAtOrAfter("只读", 100, 160));
        assertTrue(scan("   \n\n", 160).isEmpty());
    }

    @Test public void readingTwoShortSegmentsDoesNotScanTheRestOfALongChapter() {
        CharSequence chapter = new CharSequence() {
            @Override public int length() { return 1_000_000; }
            @Override public char charAt(int index) {
                assertTrue("lookahead exceeded two segments", index <= 72);
                return '书';
            }
            @Override public CharSequence subSequence(int start, int end) {
                return new String(new char[end - start]).replace('\0', '书');
            }
        };
        SpeechSegmenter.Segment first = SpeechSegmenter.firstAtOrAfter(chapter, 0, 36);
        SpeechSegmenter.Segment next = SpeechSegmenter.next(chapter, first.end, 36);
        assertEquals(36, next.start);
        assertEquals(72, next.end);
    }
}
