package com.jiyue.reader;

import org.junit.Test;

import java.text.BreakIterator;
import java.util.Locale;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SpeechPhrasingTest {
    @Test public void automaticBreaksRequireWholeWordsOnBothSides() {
        assertNull(SpeechPhrasing.breaks("明天出发。下午开会。在校学习。微风拂面。"));
        BreakIterator words = BreakIterator.getWordInstance(Locale.CHINESE);
        for (String line : new String[]{"她在图书馆读书", "他们今天启程", "远处传来悠扬的钟声",
                "满天星光映照着安静的湖面", "故事刚刚开始"}) {
            words.setText(line);
            byte[] before = SpeechPhrasing.breaks(line);
            // A runtime without Chinese dictionary segmentation can return a single word.
            if (before == null) continue;
            int last = 0;
            for (int i = 0; i < before.length; i++) {
                if (before[i] == 0) continue;
                assertTrue(line, words.isBoundary(i));
                if (before[i] == SpeechPhrasing.WORD) continue;
                assertEquals(SpeechPhrasing.PHRASE, before[i]);
                assertTrue(line, words.following(i) > i + 1);
                assertTrue(line, i - last >= 3 && line.length() - i >= 2);
                last = i;
            }
        }
    }

    @Test public void usesDictionaryBoundariesWhenAvailable() {
        String text = "远处传来钟声";
        BreakIterator words = BreakIterator.getWordInstance(Locale.CHINESE);
        words.setText(text);
        if (words.following(0) == 2 && words.next() == 4 && words.next() == text.length()) {
            assertArrayEquals(new byte[]{0, 0, 2, 0, 1, 0}, SpeechPhrasing.breaks(text));
        }
    }

    @Test public void shortWordsHaveContextWithoutAnAutomaticPause() {
        // Desktop JDKs may lack a Chinese word dictionary. Exercise the same
        // decisions for known word boundaries independently of that dictionary.
        assertEquals(SpeechPhrasing.WORD, SpeechPhrasing.boundaryLevel("雪终于停了", 1, 1, 1, 2));
        assertEquals(SpeechPhrasing.PHRASE, SpeechPhrasing.boundaryLevel("长夜后阳光灿烂", 3, 3, 1, 2));
        assertEquals(0, SpeechPhrasing.boundaryLevel("湖畔的树林", 2, 2, 2, 1));
        assertEquals(0, SpeechPhrasing.boundaryLevel("从山谷回来", 1, 1, 1, 2));
    }

    @Test public void aspectParticlesAndLocativeSuffixesRemainAttached() {
        for (String particle : new String[]{"着", "过", "了"}) {
            String line = "听见" + particle + "脚步声";
            assertEquals(0, SpeechPhrasing.boundaryLevel(line, 2, 2, 2, 1));
            assertEquals(SpeechPhrasing.WORD, SpeechPhrasing.boundaryLevel(line, 3, 3, 1, 3));
        }
        assertEquals(0, SpeechPhrasing.boundaryLevel("树林里有人", 2, 2, 2, 1));
    }

    @Test public void explicitSpacesUseOriginalUtf16OffsetsAcrossDialogueAndBatches() {
        String text = "🌙“风停了 雨也停了。”" + SpeechSegmenter.JOIN + "灯𠀀　𠀀远。";
        byte[] expected = new byte[text.length()];
        expected[text.indexOf(' ')] = expected[text.indexOf('　')] = 1;
        assertArrayEquals(expected, SpeechPhrasing.breaks(text));
    }

    @Test public void voiceAiReceivesWordExtentsWithoutSyntheticSpaces() {
        String text = "清晨的阳光 照进小院。" + SpeechSegmenter.JOIN + "🌙屋里很安静";
        byte[] hints = SpeechPhrasing.breaks(text, true);
        byte[] expected = new byte[text.length()];
        BreakIterator words = BreakIterator.getWordInstance(Locale.CHINESE);
        boolean found = false;
        for (String line : new String[]{"清晨的阳光", "照进小院", "屋里很安静"}) {
            words.setText(line);
            for (int i = words.next(); i != BreakIterator.DONE && i < line.length(); i = words.next()) {
                expected[text.indexOf(line) + i] = SpeechPhrasing.WORD;
                found = true;
            }
        }
        assertArrayEquals(found ? expected : null, hints);
    }

    @Test public void leavesNumbersAndExistingPunctuationAlone() {
        assertNull(SpeechPhrasing.breaks("风停了， 雨也停了。\n“走吧！”"));
        assertNull(SpeechPhrasing.breaks("二零二六年十二月十八日，12:30 PM，￥12.50元。"));
    }
}
