package com.jiyue.reader;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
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

    @Test public void longerVoicesKeepTheWholeClauseAndProtectAmountsAndWords() {
        String prefix = String.join("", Collections.nCopies(35, "山"));
        String line = prefix + "石桥的另一头传来清脆的脚步声。";
        for (int sid : new int[] {0, 3}) {
            assertEquals(line, scan(line, ReadingVoice.local(sid).segmentLength()).get(0).text);
        }
        for (String token : new String[] {"12,345.67元", "2026年12月15日", "well-known", "1234567890"}) {
            String text = prefix + token + "后面是一段很长的说明文字。";
            List<SpeechSegmenter.Segment> parts = scan(text, 42);
            assertEquals(prefix, parts.get(0).text);
            assertTrue(parts.get(1).text.startsWith(token));
            assertEquals(text, parts.get(0).text + parts.get(1).text);
        }
    }

    @Test public void longNarrationKeepsEveryCharacterInOrderAcrossVoiceWindows() {
        String sample = "云层逐渐散开的时候他终于看清远处那座藏在群山深处的陌生小镇和横跨山谷的石桥"
                + "都沐浴在夕阳里，桥下的小河像一条闪亮的银丝带。";
        for (int sid : new int[] {0, 3}) {
            assertEquals(sample, scan(sample, ReadingVoice.local(sid).segmentLength()).get(0).text);
        }
        String text = String.join("", Collections.nCopies(5, sample.replace("，", "").replace("。", "")));
        for (int sid : new int[] {0, 3, 8}) {
            int limit = ReadingVoice.local(sid).segmentLength();
            StringBuilder joined = new StringBuilder();
            for (SpeechSegmenter.Segment part : scan(text, limit)) {
                assertEquals(joined.length(), part.start);
                assertTrue(part.text.length() >= 8 && part.text.length() <= limit);
                joined.append(part.text);
            }
            assertEquals(text, joined.toString());
        }
    }

    @Test public void longClauseAvoidsTinyPrefixAndStrandedClosingPunctuation() {
        String prefix = "他说，“" + String.join("", Collections.nCopies(38, "云"));
        String text = prefix + "。”";
        List<SpeechSegmenter.Segment> pieces = scan(text, 42);
        assertEquals(2, pieces.size());
        assertTrue(pieces.get(0).text.length() > 20);
        assertTrue(pieces.get(1).text.length() >= 8);
        assertEquals(text, pieces.get(0).text + pieces.get(1).text);
    }

    @Test public void protectsNumericSuffixesAndPrefixesOnTheWindowEdge() {
        for (String token : new String[] {"12.50元", "25%", "２５％", "2026年12月15日", "￥123.45", "-42"}) {
            for (int cut = 1; cut < token.length(); cut++) {
                String prefix = String.join("", Collections.nCopies(42 - cut, "山"));
                String text = prefix + token + "这段文字还会继续读下去。";
                List<SpeechSegmenter.Segment> parts = scan(text, 42);
                assertEquals(token + " at " + cut, prefix, parts.get(0).text);
                assertTrue(parts.get(1).text.startsWith(token));
            }
        }
    }

    @Test public void indentationAndFollowingSentencesDoNotDistortTheWindow() {
        String prefix = String.join("", Collections.nCopies(41, "山"));
        String chapter = "　　" + prefix + "。\r\n" + prefix + "尽头。后面还有一段很长的正文。";
        List<SpeechSegmenter.Segment> parts = scan(chapter, 42);
        assertEquals(0, parts.get(0).start);
        assertEquals(prefix + "。", parts.get(0).text);
        assertEquals(chapter.indexOf(prefix, 3), parts.get(1).start);
        assertTrue(parts.get(2).text.length() >= 8);
        assertEquals(prefix + "尽头。", parts.get(1).text + parts.get(2).text);
        assertEquals(prefix + "尽", scan(prefix + "尽\n下一行。", 42).get(0).text);
    }

    @Test public void batchesPreserveOriginalRangesAndStopAtBlankLinesAndStandalonePauses() {
        String text = "　甲。  乙！\r\n　丙？\r\n\r\n丁。……\n……\n戊。";
        ReadingVoice voice = ReadingVoice.local(0);
        SpeechSegmenter.Batch first = new SpeechSegmenter.Batch(text, first(text, voice), voice);
        assertEquals("甲。\n乙！\n丙？", first.text);
        assertEquals(3, first.sentences.size());
        assertEquals(text.indexOf("  乙"), first.sentences.get(1).start);
        assertEquals(text.indexOf("　丙"), first.sentences.get(2).start);
        assertEquals("丁。……", first.next.text);
        SpeechSegmenter.Batch second = new SpeechSegmenter.Batch(text, first.next, voice);
        assertEquals("丁。……", second.text);
        assertEquals("……", second.next.text);
        SpeechSegmenter.Batch pause = new SpeechSegmenter.Batch(text, second.next, voice);
        assertEquals("……", pause.text);
        assertEquals("戊。", pause.next.text);
    }

    @Test public void thresholdAccumulatesWholeSentencesAndDoesNotTruncateTheLastOne() {
        String two = "远山渐渐消失在雾气里。";
        String text = two + two + "天亮了。";
        ReadingVoice sogou = ReadingVoice.local(3);
        SpeechSegmenter.Batch batch = new SpeechSegmenter.Batch(text, first(text, sogou), sogou);
        assertEquals(two + SpeechSegmenter.JOIN + two, batch.text);
        assertEquals("天亮了。", batch.next.text);
        assertEquals(two, new SpeechSegmenter.Batch(text, first(text, ReadingVoice.SYSTEM),
                ReadingVoice.SYSTEM).text);
    }

    private static SpeechSegmenter.Segment first(String text, ReadingVoice voice) {
        return SpeechSegmenter.firstAtOrAfter(text, 0, 0, voice);
    }

    @Test public void offlineBatchesCountWholeSentencesAndKeepOneUnitPerMarker() {
        String phrase = "山风吹过寂静的树林。";
        String hundred = String.join("", Collections.nCopies(10, phrase));
        for (int sid = 0; sid < ReadingVoice.COUNT; sid++) {
            ReadingVoice voice = ReadingVoice.local(sid);
            boolean sogou = sid >= 3 && sid < 8;
            String chapter = hundred + hundred + hundred + phrase;
            SpeechSegmenter.Batch batch = new SpeechSegmenter.Batch(chapter, first(chapter, voice), voice);
            int count = sogou ? 2 : 30;
            assertEquals(count, batch.sentences.size());
            assertEquals(count * 10, batch.next.start);
            assertEquals(String.join(String.valueOf(SpeechSegmenter.JOIN),
                    Collections.nCopies(count, phrase)), batch.text);
            batch = new SpeechSegmenter.Batch(hundred, first(hundred, voice), voice);
            assertEquals(sogou ? 2 : 10, batch.sentences.size());
        }
    }

    @Test public void offlineBoundariesProtectTimeMoneyAndOriginalOffsets() {
        ReadingVoice voice = ReadingVoice.local(8);
        String head = String.join("", Collections.nCopies(16, "山"));
        for (String punctuation : new String[]{"，", "、", "：", ","}) {
            String line = head + punctuation + "后半句。";
            assertEquals(head + punctuation, first(line, voice).text);
            assertEquals(line.substring(1), first(line.substring(1), voice).text);
            assertEquals(line, first(line, ReadingVoice.SYSTEM).text);
        }
        String text = "　" + head + "08：05付了12,345.67元；”他说。";
        SpeechSegmenter.Segment first = first(text, voice);
        assertEquals(head + "08：05付了12,345.67元；”", first.text);
        assertEquals(text.indexOf("他说"), first.end);
        assertEquals("他说。", SpeechSegmenter.firstAtOrAfter(text, 0, first.end, voice).text);
        assertEquals("甲;", first("甲;乙。", voice).text);
        assertEquals("甲...", first("甲...乙。", voice).text);
        assertEquals(head + head, first(head + head + " 天亮了。", voice).text);
        assertEquals(102, first(String.join("", Collections.nCopies(120, "山")), voice).end);
    }

    @Test public void onlyJoinAcrossNaturalPunctuationWithinAParagraph() {
        ReadingVoice voice = ReadingVoice.local(0);
        String text = "甲。”乙？\n丙！　丁。";
        SpeechSegmenter.Batch batch = new SpeechSegmenter.Batch(text, first(text, voice), voice);
        assertEquals("甲。”" + SpeechSegmenter.JOIN + "乙？\n丙！\n丁。", batch.text);
        assertEquals(4, batch.sentences.size());
        assertEquals(text.indexOf('乙'), batch.sentences.get(1).start);
        assertEquals(text.indexOf('丙'), batch.sentences.get(2).start);
        String broken = "甲，\r\n乙。";
        assertEquals("甲，\n乙。", new SpeechSegmenter.Batch(broken, first(broken, voice), voice).text);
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
                assertTrue("lookahead exceeded two segments and the short tail", index < 72 + 8);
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
