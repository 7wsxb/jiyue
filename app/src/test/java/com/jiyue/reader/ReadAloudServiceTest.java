package com.jiyue.reader;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowTextToSpeech;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ReadAloudServiceTest {
    private Context app;
    private Book book;
    private ServiceController<ReadAloudService> controller;
    private ReadAloudService service;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        ShadowTextToSpeech.reset();
        StringBuilder idBuilder = new StringBuilder();
        for (int i = 0; i < 64; i++) idBuilder.append('d');
        String id = idBuilder.toString();
        File dir = new File(new File(app.getFilesDir(), "books"), id);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        String text = "第一句。第二句！";
        Files.write(new File(dir, "0.txt").toPath(), text.getBytes(StandardCharsets.UTF_8));
        Book.writeIndex(new File(dir, "index"), "听书测试",
                Collections.singletonList("第1章"), new int[]{0, text.length()});
        book = Book.load(dir);
        new Library(app).opened(book);
    }

    @After public void destroy() {
        if (controller != null) controller.destroy();
        ShadowTextToSpeech.reset();
    }

    private Intent startIntent() {
        return new Intent(app, ReadAloudService.class)
                .setAction(ReadAloudService.ACTION_START)
                .putExtra(ReadAloudService.EXTRA_BOOK_ID, book.id)
                .putExtra(ReadAloudService.EXTRA_BOOK_TITLE, book.title)
                .putExtra(ReadAloudService.EXTRA_CHAPTER, 0)
                .putExtra(ReadAloudService.EXTRA_OFFSET, 0)
                .putExtra(ReadAloudService.EXTRA_CHAPTER_COUNT, book.chapterCount())
                .putExtra(ReadAloudService.EXTRA_CHAPTER_TITLE, book.chapterTitle(0));
    }

    private void await(BooleanSupplier arrived) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (arrived.getAsBoolean()) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("等待听书服务状态超时");
    }

    private void initTts() throws Exception {
        await(() -> ShadowTextToSpeech.getLastTextToSpeechInstance() != null);
        TextToSpeech tts = ShadowTextToSpeech.getLastTextToSpeechInstance();
        Shadows.shadowOf(tts).getOnInitListener().onInit(TextToSpeech.SUCCESS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void serviceReportsMissingOfflineChineseVoiceAndKeepsBookmark() throws Exception {
        assertTrue("Service 必须可被 Android 框架反射实例化",
                Modifier.isPublic(ReadAloudService.class.getModifiers()));
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent(), 0, 1);
        initTts();
        await(() -> !states.isEmpty()
                && states.get(states.size() - 1).phase == ReadAloudState.Phase.ERROR);
        ReadAloudState last = states.get(states.size() - 1);
        assertTrue(last.voiceMissing);
        assertEquals("此设备尚无可用的中文离线语音", last.message);
        assertEquals(64, last.bookId.length());
        assertNull(new Library(app).listenBookmark(book.id));
    }

    @Test public void serviceStartsSpeakingWithOfflineChineseVoice() throws Exception {
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE);
        ShadowTextToSpeech.addVoice(new Voice("zh-CN-test", Locale.SIMPLIFIED_CHINESE,
                400, 100, false, Collections.<String>emptySet()));
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent(), 0, 1);
        initTts();
        await(() -> !states.isEmpty() && states.get(states.size() - 1).phase
                == ReadAloudState.Phase.FINISHED);
        boolean spokeFirst = false;
        for (ReadAloudState state : states) {
            if (state.phase == ReadAloudState.Phase.PLAYING
                    && "第一句。".equals(state.sentence)) spokeFirst = true;
        }
        assertTrue(spokeFirst);
        ReadAloudState last = states.get(states.size() - 1);
        assertEquals(book.id, last.bookId);
        assertEquals(ReadAloudState.Phase.FINISHED, last.phase);
        assertEquals(book.chapterTitle(0), last.chapterTitle);
        TextToSpeech tts = ShadowTextToSpeech.getLastTextToSpeechInstance();
        if (tts != null) {
            assertEquals(java.util.Arrays.asList("第一句。", "第二句！"),
                    Shadows.shadowOf(tts).getSpokenTextList());
        }
        Library.ListenBookmark bookmark = new Library(app).listenBookmark(book.id);
        assertTrue(bookmark.finished);
        assertEquals(8, bookmark.offset);
    }

    @Test public void retryAfterMissingVoiceCanFinishTheBook() throws Exception {
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent(), 0, 1);
        initTts();
        await(() -> !states.isEmpty()
                && states.get(states.size() - 1).phase == ReadAloudState.Phase.ERROR);
        TextToSpeech first = ShadowTextToSpeech.getLastTextToSpeechInstance();
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE);
        ShadowTextToSpeech.addVoice(new Voice("zh-CN-test", Locale.SIMPLIFIED_CHINESE,
                400, 100, false, Collections.<String>emptySet()));
        service.retry();
        await(() -> ShadowTextToSpeech.getLastTextToSpeechInstance() != first);
        TextToSpeech next = ShadowTextToSpeech.getLastTextToSpeechInstance();
        Shadows.shadowOf(next).getOnInitListener().onInit(TextToSpeech.SUCCESS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        await(() -> !states.isEmpty()
                && states.get(states.size() - 1).phase == ReadAloudState.Phase.FINISHED);
        Library.ListenBookmark bookmark = new Library(app).listenBookmark(book.id);
        assertTrue(bookmark.finished);
    }
}
