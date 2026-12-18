package com.jiyue.reader;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.media.MediaPlayer;
import android.os.Handler;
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
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.ShadowTextToSpeech;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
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
        ReadAloudPreferences.saveSelectedVoice(app, ReadingVoice.SYSTEM);
        ShadowTextToSpeech.reset();
        storeChapter("第一句。第二句！");
    }

    private void storeChapter(String text) throws Exception {
        StringBuilder idBuilder = new StringBuilder();
        for (int i = 0; i < 64; i++) idBuilder.append('d');
        String id = idBuilder.toString();
        File dir = new File(new File(app.getFilesDir(), "books"), id);
        assertTrue(dir.isDirectory() || dir.mkdirs());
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

    @Test public void systemVoiceOrderHonorsSavedAndDefaultOnlyForInstalledOfflineChinese() {
        Voice saved = new Voice("saved", Locale.TAIWAN, 400, 100, false, Collections.emptySet());
        Voice preferred = new Voice("default", Locale.CHINESE, 400, 100, false, Collections.emptySet());
        Voice local = new Voice("local", Locale.CHINA, 400, 100, false, Collections.emptySet());
        Voice online = new Voice("net", Locale.CHINA, 400, 100, true, Collections.emptySet());
        Voice missing = new Voice("missing", Locale.CHINA, 400, 100, false,
                Collections.singleton(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED));
        Voice english = new Voice("en", Locale.US, 400, 100, false, Collections.emptySet());
        HashSet<Voice> voices = new HashSet<>(Arrays.asList(online, english, local, saved, preferred, missing));
        assertEquals(Arrays.asList(saved, preferred, local),
                SystemVoiceSelector.candidates(voices, preferred, "saved"));
        assertEquals(Arrays.asList(local, preferred, saved),
                SystemVoiceSelector.candidates(voices, online, "missing"));
        assertEquals(Collections.singletonList(preferred),
                SystemVoiceSelector.candidates(null, preferred, ""));
    }

    @Test public void notificationFollowsPreparationPauseStopAndRestart() {
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        NotificationManager manager = (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
        service.onStartCommand(startIntent(), 0, 1);
        assertEquals(1, manager.getActiveNotifications().length);
        Notification preparing = manager.getActiveNotifications()[0].getNotification();
        assertEquals("取消", preparing.actions[0].title.toString());
        assertEquals(ReadAloudService.ACTION_STOP,
                Shadows.shadowOf(preparing.actions[0].actionIntent).getSavedIntent().getAction());
        assertEquals(book.id, Shadows.shadowOf(preparing.contentIntent).getSavedIntent()
                .getStringExtra(ReadAloudService.EXTRA_OPEN_LISTEN_BOOK));
        service.pauseListening();
        Notification paused = manager.getActiveNotifications()[0].getNotification();
        assertEquals("继续", paused.actions[0].title.toString());
        assertEquals(0, paused.flags & Notification.FLAG_ONGOING_EVENT);
        service.stopListening();
        assertEquals(0, manager.getActiveNotifications().length);
        service.onStartCommand(startIntent(), 0, 2);
        assertEquals(1, manager.getActiveNotifications().length);
        controller.destroy();
        controller = null;
        assertEquals(0, manager.getActiveNotifications().length);
    }

    @Test public void previewReplacesPreviousClipWithoutStartingTts() throws Exception {
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(7000, 0));
        List<Integer> completed = new ArrayList<>();
        service.previewVoice(ReadingVoice.local(0), () -> completed.add(0));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        MediaPlayer first = ReflectionHelpers.getField(service, "preview");
        assertTrue(first.isPlaying());
        service.previewVoice(ReadingVoice.local(9), () -> completed.add(9));
        await(() -> {
            MediaPlayer player = ReflectionHelpers.getField(service, "preview");
            return player != null && player.isPlaying();
        });
        MediaPlayer second = ReflectionHelpers.getField(service, "preview");
        assertNotSame(first, second);
        assertEquals(Collections.singletonList(0), completed);
        Shadows.shadowOf(second).invokeCompletionListener();
        assertEquals(java.util.Arrays.asList(0, 9), completed);
        assertNull(ReflectionHelpers.getField(service, "preview"));
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
        assertEquals(ReadingVoice.SYSTEM, ReadAloudPreferences.selectedVoice(app));
    }

    @Test public void stoppedTencentPreviewDoesNotStartAfterTheWorkerReturns() throws Exception {
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(7000, 0));
        List<Integer> completed = new ArrayList<>();
        service.previewVoice(ReadingVoice.local(8), () -> completed.add(8));
        service.stopPreview();
        // Drain the serial worker before running its posted callbacks on the main thread.
        ExecutorService worker = ReflectionHelpers.getField(service, "worker");
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(ReflectionHelpers.getField(service, "preview"));
        assertEquals(Collections.singletonList(8), completed);
    }

    @Test public void embeddedReadingResumesWithSelectedVoiceAndSpeedWithoutSystemTts() throws Exception {
        storeChapter("第一句。第二句！\n\n第三句。");
        String batch = "第一句。" + SpeechSegmenter.JOIN + "第二句！";
        ReadAloudPreferences.saveSelectedVoice(app, ReadingVoice.local(0));
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        List<String> generated = new CopyOnWriteArrayList<>();
        JiyueSpeech.Model model = new JiyueSpeech.Model() {
            @Override public boolean generate(String text, int sid, float rate, JiyueTts.Sink sink) {
                generated.add(text + sid + "/" + rate);
                if (text.equals(batch)) {
                    return sink.onPcm(new short[] { 100 }, 0, 4)
                            && sink.onPcm(new short[] { 200, 201 }, 5, text.length());
                }
                return sink.onPcm(new short[] { 100, 200 }, 0, text.length());
            }
            @Override public void release() {}
        };
        AtomicInteger headLimit = new AtomicInteger(1);
        List<Float> liveSpeeds = new CopyOnWriteArrayList<>();
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> new SpeechPcmPlayer.Output() {
            boolean started;
            int written;
            @Override public int bufferFrames() { return 2; }
            @Override public int write(short[] data, int offset, int count) { written += count; return count; }
            @Override public void start() { started = true; }
            @Override public void setSpeed(float factor) throws SpeechPcmPlayer.SpeedRejected {
                if (factor == 2f) throw new SpeechPcmPlayer.SpeedRejected(new IllegalArgumentException());
                liveSpeeds.add(factor);
            }
            @Override public long played() { return !started ? 0 : Math.min(written, headLimit.get()); }
            @Override public void close(boolean discard) {}
        });
        ReflectionHelpers.setField(service, "localSpeech",
                new JiyueSpeech(new Handler(Looper.getMainLooper())::post, model, player));
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent(), 0, 1);
        await(() -> states.get(states.size() - 1).phase == ReadAloudState.Phase.PLAYING);
        assertEquals(batch + "0/1.0", generated.get(0));
        service.setSpeed(1.25f);
        await(() -> liveSpeeds.contains(1.25f) && generated.contains("第三句。0/1.25"));
        assertEquals(1.25f, ReadAloudPreferences.speed(app), .001f);
        assertEquals(ReadAloudState.Phase.PLAYING, states.get(states.size() - 1).phase);
        assertEquals(0, states.get(states.size() - 1).offset);
        assertFalse(generated.contains(batch + "0/1.25"));
        // A device that rejects the live factor must recover without a manual stop/start.
        service.setSpeed(2f);
        await(() -> generated.contains(batch + "0/2.0")
                && states.get(states.size() - 1).phase == ReadAloudState.Phase.PLAYING);
        assertEquals("第一句。", states.get(states.size() - 1).sentence);
        service.pauseListening();
        service.selectVoice(ReadingVoice.local(9));
        service.setSpeed(.75f);
        assertEquals(ReadAloudState.Phase.PAUSED, states.get(states.size() - 1).phase);
        assertFalse(liveSpeeds.contains(.75f));
        headLimit.set(2);
        service.resumeListening();
        await(() -> liveSpeeds.contains(.75f) && states.get(states.size() - 1).offset == 4);
        assertTrue(generated.contains(batch + "9/1.0"));
        // One of two frames in the second span has played. Only its suffix is regenerated.
        service.setSpeed(1.5f);
        await(() -> states.get(states.size() - 1).phase == ReadAloudState.Phase.FINISHED);
        assertFalse(liveSpeeds.contains(1.5f));
        assertEquals("句！9/1.5", generated.get(generated.size() - 2));
        assertEquals("第三句。9/1.5", generated.get(generated.size() - 1));
        assertTrue(states.stream().anyMatch(s -> s.phase == ReadAloudState.Phase.PLAYING
                && s.offset == 4 && s.sentence.equals("第二句！")));
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
        assertTrue(new Library(app).listenBookmark(book.id).finished);
    }

    @Test public void localModelFailureKeepsCurrentPositionWithoutStartingSystemTts() throws Exception {
        ReadAloudPreferences.saveSelectedVoice(app, ReadingVoice.local(8));
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        JiyueSpeech.Model unavailable = new JiyueSpeech.Model() {
            @Override public boolean generate(String text, int sid, float rate, JiyueTts.Sink sink) {
                throw new UnsatisfiedLinkError("Missing local engine");
            }
            @Override public void release() {}
        };
        ReflectionHelpers.setField(service, "localSpeech",
                new JiyueSpeech(new Handler(Looper.getMainLooper())::post, unavailable,
                        new SpeechPcmPlayer(rate -> { throw new AssertionError("No audio expected"); })));
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent(), 0, 1);
        await(() -> states.get(states.size() - 1).phase == ReadAloudState.Phase.ERROR);
        assertTrue(states.get(states.size() - 1).message.contains("内置语音"));
        assertEquals(ReadingVoice.local(8), ReadAloudPreferences.selectedVoice(app));
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance());
        Library.ListenBookmark bookmark = new Library(app).listenBookmark(book.id);
        assertEquals(0, bookmark.offset);
        assertFalse(bookmark.finished);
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

    @Test public void restartingSystemVoiceHonorsAnEarlierShorterVoicesBookmark() throws Exception {
        String text = new String(new char[42]).replace('\0', '云') + "山脚下有一条小路。";
        storeChapter(text);
        ShadowTextToSpeech.addLanguageAvailability(Locale.SIMPLIFIED_CHINESE);
        ShadowTextToSpeech.addVoice(new Voice("zh-CN-test", Locale.SIMPLIFIED_CHINESE,
                400, 100, false, Collections.emptySet()));
        controller = Robolectric.buildService(ReadAloudService.class).create();
        service = controller.get();
        List<ReadAloudState> states = new ArrayList<>();
        service.addClient(states::add);
        service.onStartCommand(startIntent().putExtra(ReadAloudService.EXTRA_OFFSET, 42)
                .putExtra(ReadAloudService.EXTRA_FROM_BOOKMARK, true), 0, 1);
        initTts();
        await(() -> states.get(states.size() - 1).phase == ReadAloudState.Phase.FINISHED);
        assertTrue(states.stream().anyMatch(s -> s.phase == ReadAloudState.Phase.PLAYING
                && s.offset == 42 && s.sentence.equals(text.substring(42))));
        assertFalse(states.stream().anyMatch(s -> s.phase == ReadAloudState.Phase.PLAYING
                && s.offset < 42));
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
