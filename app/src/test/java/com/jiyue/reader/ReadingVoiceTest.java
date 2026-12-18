package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ReadingVoiceTest {
    @Test public void defaultsToFirstVoiceAndRemembersSwitchesToAndFromSystem() {
        Context context = RuntimeEnvironment.getApplication();
        assertEquals(ReadingVoice.local(0), ReadAloudPreferences.selectedVoice(context));
        assertEquals("小燕 · 讯飞", ReadAloudPreferences.selectedVoice(context).label());
        for (ReadingVoice voice : new ReadingVoice[] {
                ReadingVoice.local(9), ReadingVoice.SYSTEM, ReadingVoice.local(3)}) {
            ReadAloudPreferences.saveSelectedVoice(context, voice);
            assertEquals(voice, ReadAloudPreferences.selectedVoice(context));
        }
    }

    @Test public void previousBuiltInSlotsNeverSelectUnrelatedVoicesAfterUpgrade() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("read-aloud", Context.MODE_PRIVATE);
        for (int old = 0; old < 16; old++) {
            prefs.edit().clear().putInt("kokoro16.sid", old).putFloat("speed", 1.25f).apply();
            assertEquals(ReadingVoice.local(0), ReadAloudPreferences.selectedVoice(context));
            assertEquals(0, prefs.getInt("jiyue.sid", -1));
            assertFalse(prefs.contains("kokoro16.sid"));
            assertEquals(1.25f, ReadAloudPreferences.speed(context), 0f);
        }
    }

    @Test public void systemPreferenceMigratesOnceWithoutOverridingNewChoice() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("read-aloud", Context.MODE_PRIVATE);
        prefs.edit().putInt("kokoro16.sid", -1).apply();
        ReadAloudPreferences.saveVoice(context, "engine", "voice");
        assertEquals(ReadingVoice.SYSTEM, ReadAloudPreferences.selectedVoice(context));
        assertFalse(prefs.contains("kokoro16.sid"));
        assertEquals("engine", ReadAloudPreferences.engine(context));
        assertEquals("voice", ReadAloudPreferences.voice(context));
        ReadAloudPreferences.saveSelectedVoice(context, ReadingVoice.local(8));
        prefs.edit().putInt("kokoro16.sid", -1).apply();
        assertEquals(ReadingVoice.local(8), ReadAloudPreferences.selectedVoice(context));
    }

    @Test public void invalidPreferencesUseDefaultWhileDirectInvalidSlotsAreRejected() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("read-aloud", Context.MODE_PRIVATE);
        for (int bad : new int[] {-2, ReadingVoice.COUNT, Integer.MAX_VALUE}) {
            prefs.edit().putInt("jiyue.sid", bad).apply();
            assertEquals(ReadingVoice.local(0), ReadAloudPreferences.selectedVoice(context));
            assertThrows(IllegalArgumentException.class, () -> ReadingVoice.local(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> ReadingVoice.local(-1));
    }

    @Test public void displayOrderIsIndependentFromStableModelAndPreviewSlots() {
        assertEquals(10, ReadingVoice.COUNT);
        String[] labels = {"小燕 · 讯飞", "小张 · 讯飞", "一菲 · 讯飞", "云龙 · 搜狗", "诡叔 · 搜狗",
                "嘉林 · 搜狗", "铃兰 · 搜狗", "雅欣 · 搜狗", "师兄 · 腾讯", "师妹 · 腾讯"};
        for (int sid = 0; sid < labels.length; sid++) {
            ReadingVoice voice = ReadingVoice.local(sid);
            assertEquals(labels[sid], voice.label());
            assertTrue(voice.builtIn());
            assertEquals(102, voice.segmentLength());
            assertEquals(sid >= 3 && sid < 8 ? 20 : 300, voice.batchTarget());
            assertEquals(sid >= 8, JiyueVoiceData.resynthesizeOnSpeedChange(sid));
            assertEquals(sid < 3 ? 1.24f : 1.25f, JiyueVoiceData.modelSpeed(sid, 1.25f), 0f);
            assertEquals(0.75f, JiyueVoiceData.modelSpeed(sid, 0.75f), 0f);
            assertEquals(sid, JiyueVoiceData.slot(JiyueVoiceData.position(sid)));
        }
        assertFalse(ReadingVoice.SYSTEM.builtIn());
        assertEquals(-1, JiyueVoiceData.position(ReadingVoice.SYSTEM.sid));
        assertEquals(SpeechSegmenter.DEFAULT_MAX_LENGTH, ReadingVoice.SYSTEM.segmentLength());
        assertEquals(0, ReadingVoice.SYSTEM.batchTarget());
    }
}
