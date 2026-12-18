package com.jiyue.reader;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Single app-wide TTS playback service with foreground notification and media controls. */
public final class ReadAloudService extends Service {
    interface Client {
        void onReadAloudState(ReadAloudState state);
    }

    static final String ACTION_START = "com.jiyue.reader.action.READ_ALOUD_START";
    static final String ACTION_PAUSE = "com.jiyue.reader.action.READ_ALOUD_PAUSE";
    static final String ACTION_RESUME = "com.jiyue.reader.action.READ_ALOUD_RESUME";
    static final String ACTION_STOP = "com.jiyue.reader.action.READ_ALOUD_STOP";
    static final String ACTION_NEXT = "com.jiyue.reader.action.READ_ALOUD_NEXT";
    static final String ACTION_PREVIOUS = "com.jiyue.reader.action.READ_ALOUD_PREVIOUS";
    static final String EXTRA_BOOK_ID = "com.jiyue.reader.extra.READ_ALOUD_BOOK_ID";
    static final String EXTRA_BOOK_TITLE = "com.jiyue.reader.extra.READ_ALOUD_BOOK_TITLE";
    static final String EXTRA_CHAPTER = "com.jiyue.reader.extra.READ_ALOUD_CHAPTER";
    static final String EXTRA_OFFSET = "com.jiyue.reader.extra.READ_ALOUD_OFFSET";
    static final String EXTRA_FROM_BOOKMARK = "com.jiyue.reader.extra.READ_ALOUD_FROM_BOOKMARK";
    static final String EXTRA_CHAPTER_TITLE = "com.jiyue.reader.extra.READ_ALOUD_CHAPTER_TITLE";
    static final String EXTRA_CHAPTER_COUNT = "com.jiyue.reader.extra.READ_ALOUD_CHAPTER_COUNT";
    static final String EXTRA_OPEN_LISTEN_BOOK = "com.jiyue.reader.extra.OPEN_LISTEN_BOOK";

    private static final long TTS_INIT_TIMEOUT_MS = 12000;
    private static final long UTTERANCE_START_TIMEOUT_MS = 15000;

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<Client> clients = new ArrayList<>();
    private final AudioAttributes audioAttributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();

    private Library library;
    private ReadAloudMedia media;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private ReadAloudState state;
    private ReadAloudSession session;
    private ReadAloudSession.Listener sessionListener;
    private Book book;
    private List<String> chapterTitles = Collections.emptyList();
    private Request pendingRequest;
    private boolean atSentenceStart;
    private boolean bookLoading;
    private String bookError;
    private Future<?> bookTask;
    private int requestToken;
    private float speed;
    private boolean destroyed;
    private boolean focusHeld, resumeOnFocus;
    private boolean noisyRegistered;
    private BroadcastReceiver noisyReceiver;
    private ReadingVoice selectedVoice;
    private JiyueSpeech localSpeech;
    private MediaPlayer preview;
    private int previewGeneration;
    private LoudnessEnhancer previewEffect;
    private Runnable previewFinished;
    private TextToSpeech tts;
    private boolean ttsReady, ttsChecked;
    private String ttsProblem;
    private boolean voiceMissing;
    private int ttsGeneration;
    private Runnable ttsInitTimeout;
    private String activeUtteranceId;
    private int activeUtteranceLength;
    private String timedUtterance;
    private final Runnable utteranceTimeout = new Runnable() {
        @Override public void run() {
            String id = timedUtterance;
            timedUtterance = null;
            if (id != null && !destroyed && session != null) session.onSentenceTimeout(id);
        }
    };
    private static ReadAloudService active;

    final class LocalBinder extends Binder {
        ReadAloudService getService() { return ReadAloudService.this; }
    }

    private static final class Request {
        final String bookId, bookTitle, chapterTitle;
        final int chapter, chapterCount, offset;

        Request(String bookId, String bookTitle, String chapterTitle, int chapter,
                int chapterCount, int offset) {
            this.bookId = bookId == null ? "" : bookId;
            this.bookTitle = bookTitle == null ? "" : bookTitle;
            this.chapterTitle = chapterTitle == null ? "" : chapterTitle;
            this.chapter = Math.max(0, chapter);
            this.chapterCount = Math.max(0, chapterCount);
            this.offset = Math.max(0, offset);
        }

        static Request from(Intent intent) {
            if (intent == null) return null;
            String id = intent.getStringExtra(EXTRA_BOOK_ID);
            if (id == null || !id.matches("[0-9a-f]{64}")) return null;
            return new Request(id, intent.getStringExtra(EXTRA_BOOK_TITLE),
                    intent.getStringExtra(EXTRA_CHAPTER_TITLE),
                    intent.getIntExtra(EXTRA_CHAPTER, 0),
                    intent.getIntExtra(EXTRA_CHAPTER_COUNT, 0),
                    intent.getIntExtra(EXTRA_OFFSET, 0));
        }
    }

    /** Stops playback when a book is removed from the shelf. Called in the same process. */
    static void notifyBooksRemoved(Collection<String> ids) {
        final ReadAloudService service = active;
        if (service == null || ids == null || ids.isEmpty()) return;
        service.main.post(() -> service.stopIfRemoved(ids));
    }

    @Override public void onCreate() {
        super.onCreate();
        active = this;
        library = new Library(this);
        speed = ReadAloudPreferences.speed(this);
        selectedVoice = ReadAloudPreferences.selectedVoice(this);
        state = ReadAloudState.idle(speed);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        media = new ReadAloudMedia(this, main, new MediaSession.Callback() {
            @Override public void onPlay() { main.post(ReadAloudService.this::onMediaPlay); }
            @Override public void onPause() { main.post(ReadAloudService.this::pauseListening); }
            @Override public void onSkipToNext() { main.post(ReadAloudService.this::nextChapter); }
            @Override public void onSkipToPrevious() { main.post(ReadAloudService.this::previousChapter); }
            @Override public void onStop() { main.post(ReadAloudService.this::stopListening); }
        });
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(this::onAudioFocusChange, main)
                .build();
        noisyReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                main.post(ReadAloudService.this::pauseListening);
            }
        };
        sessionListener = new ReadAloudSession.Listener() {
            @Override public void onState(ReadAloudState next) {
                if (destroyed || session == null) return;
                // Keep a known sentence boundary through voice changes and async reloads.
                if (!next.sentence.isEmpty()) atSentenceStart = true;
                else if (state.chapter != next.chapter || state.offset != next.offset) atSentenceStart = false;
                applyState(next);
            }

            @Override public void onBookmark(String bookId, int chapter, int offset, boolean finished) {
                if (destroyed) return;
                library.saveListenBookmark(bookId, chapter, offset, finished);
            }
        };
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_START.equals(action)) {
            Request request = Request.from(intent);
            if (request != null) {
                atSentenceStart = intent.getBooleanExtra(EXTRA_FROM_BOOKMARK, false);
                startRequest(request);
            }
        } else if (ACTION_PAUSE.equals(action)) {
            pauseListening();
        } else if (ACTION_RESUME.equals(action)) {
            resumeListening();
        } else if (ACTION_STOP.equals(action)) {
            stopListening();
        } else if (ACTION_NEXT.equals(action)) {
            nextChapter();
        } else if (ACTION_PREVIOUS.equals(action)) {
            previousChapter();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (active == this) active = null;
        pendingRequest = null;
        if (bookTask != null) {
            bookTask.cancel(true);
            bookTask = null;
        }
        stopPreview();
        if (session != null) session.stop();
        session = null;
        shutdownTts();
        abandonFocus();
        unregisterNoisy();
        media.close();
        worker.shutdownNow();
        super.onDestroy();
    }

    void addClient(Client target) {
        if (target == null || clients.contains(target)) return;
        clients.add(target);
        target.onReadAloudState(state);
    }

    void removeClient(Client target) {
        clients.remove(target);
        if (clients.isEmpty() && state.isTerminal()) stopSelf();
    }

    void pauseListening() {
        if (destroyed) return;
        stopPreview();
        resumeOnFocus = false;
        if (session != null && state.isPlayingOrPreparing()) {
            abandonFocus();
            session.pause();
        } else if (pendingRequest != null && state.phase == ReadAloudState.Phase.PREPARING) {
            // The page may still be loading when the user opens a preview.
            pendingRequest = null;
            if (bookTask != null) bookTask.cancel(true);
            shutdownTts();
            abandonFocus();
            applyState(new ReadAloudState(ReadAloudState.Phase.PAUSED, state.bookId,
                    state.bookTitle, state.chapterTitle, "", "", state.chapter,
                    state.chapterCount, state.offset, speed, false));
        }
    }

    void resumeListening() {
        if (destroyed) return;
        stopPreview();
        if (state.phase != ReadAloudState.Phase.PAUSED) return;
        if (session == null || !ttsReady) {
            startRequest(currentRequest());
            return;
        }
        if (!requestFocus()) {
            session.fail("无法获得音频焦点，请重试。", false);
            return;
        }
        if (!media.ensureForegroundForResume(state)) {
            abandonFocus();
            return;
        }
        resumeOnFocus = false;
        session.resume();
    }

    void stopListening() {
        if (destroyed) return;
        stopPreview();
        resumeOnFocus = false;
        pendingRequest = null;
        if (bookTask != null) {
            bookTask.cancel(true);
            bookTask = null;
        }
        bookLoading = false;
        bookError = null;
        book = null;
        chapterTitles = Collections.emptyList();
        if (session != null) {
            session.stop();
            session = null;
        }
        abandonFocus();
        unregisterNoisy();
        clearTimeout();
        activeUtteranceId = null;
        if (tts != null) tts.stop();
        if (state.phase != ReadAloudState.Phase.IDLE) applyState(ReadAloudState.idle(speed));
        stopSelf();
    }

    void nextChapter() {
        if (!destroyed && session != null && state.isActive()) session.nextChapter();
    }

    void previousChapter() {
        if (!destroyed && session != null && state.isActive()) session.previousChapter();
    }

    boolean seekTo(String bookId, int chapter, int offset) {
        if (destroyed || session == null || !state.isActive() || !state.isFor(bookId)) return false;
        session.seekTo(chapter, offset);
        return true;
    }

    void setSpeed(float value) {
        if (destroyed) return;
        float selected = ReadAloudPreferences.normalize(value);
        if (speed == selected) return;
        speed = selected;
        ReadAloudPreferences.saveSpeed(this, speed);
        if (session != null) {
            session.setSpeed(speed);
        } else {
            applyState(state.withSpeed(speed));
        }
    }

    private Request currentRequest() {
        return new Request(state.bookId, state.bookTitle, state.chapterTitle, state.chapter,
                state.chapterCount, state.offset);
    }

    void retry() {
        if (!destroyed && state.phase == ReadAloudState.Phase.ERROR) startRequest(currentRequest());
    }

    void selectVoice(ReadingVoice voice) {
        if (destroyed || selectedVoice.equals(voice)) return;
        stopPreview();
        if (selectedVoice.builtIn() != voice.builtIn()) shutdownTts();
        selectedVoice = voice;
        if (session != null) session.setPausedVoice(voice);
        if (state.isPlayingOrPreparing() || state.phase == ReadAloudState.Phase.ERROR) {
            startRequest(currentRequest());
        }
    }

    void previewVoice(ReadingVoice voice, Runnable finished) {
        if (destroyed || !voice.builtIn()) {
            finished.run();
            return;
        }
        pauseListening();
        if (!requestFocus()) {
            finished.run();
            Toast.makeText(this, "无法获得音频焦点，请稍后再试。", Toast.LENGTH_SHORT).show();
            return;
        }
        registerNoisy();
        previewFinished = finished;
        if (JiyueVoiceData.tencent(voice.sid)) {
            int token = ++previewGeneration;
            worker.execute(() -> {
                int rate = TencentVoiceQuality.sampleRate();
                main.post(() -> {
                    if (!destroyed && token == previewGeneration) startPreview(voice, rate);
                });
            });
        } else {
            startPreview(voice, 16000);
        }
    }

    private void startPreview(ReadingVoice voice, int rate) {
        try (AssetFileDescriptor clip = getAssets().openFd(JiyueVoiceData.preview(voice.sid, rate))) {
            MediaPlayer player = new MediaPlayer();
            preview = player;
            player.setAudioAttributes(audioAttributes);
            player.setDataSource(clip.getFileDescriptor(), clip.getStartOffset(), clip.getLength());
            player.setOnPreparedListener(mp -> {
                if (mp != preview) return;
                previewEffect = VoiceLoudness.attach(mp::getAudioSessionId, voice.sid);
                try { mp.start(); } catch (RuntimeException e) { previewFailed(); }
            });
            player.setOnCompletionListener(mp -> {
                if (mp == preview) stopPreview();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (mp == preview) previewFailed();
                return true;
            });
            player.prepareAsync();
        } catch (IOException | RuntimeException e) {
            previewFailed();
        }
    }

    private void previewFailed() {
        stopPreview();
        Toast.makeText(this, "无法播放该音色的试听片段。", Toast.LENGTH_SHORT).show();
    }

    void stopPreview() {
        if (previewFinished == null) return;
        Runnable finished = previewFinished;
        ++previewGeneration;
        previewFinished = null;
        MediaPlayer player = preview;
        preview = null;
        VoiceLoudness.release(previewEffect);
        previewEffect = null;
        if (player != null) player.release();
        abandonFocus();
        unregisterNoisy();
        finished.run();
    }

    private void startRequest(Request request) {
        if (destroyed) return;
        stopPreview();
        resumeOnFocus = false;
        abandonFocus();
        unregisterNoisy();
        clearTimeout();
        activeUtteranceId = null;
        if (session != null) {
            ReadAloudSession old = session;
            session = null;
            old.stop();
        }
        if (bookTask != null) {
            bookTask.cancel(true);
            bookTask = null;
        }
        book = null;
        chapterTitles = Collections.emptyList();
        pendingRequest = request;
        bookLoading = false;
        bookError = null;
        ttsChecked = false;
        ttsProblem = null;
        voiceMissing = false;
        applyState(ReadAloudState.preparing(request.bookId, request.bookTitle,
                request.chapterTitle, request.chapter, request.chapterCount, request.offset, speed));
        loadBook(request);
        if (tts != null && ttsReady) {
            applyVoice();
            ttsChecked = true;
            maybeStartSession();
        } else {
            initTts();
        }
    }

    private void loadBook(final Request request) {
        bookLoading = true;
        bookError = null;
        final int token = ++requestToken;
        bookTask = worker.submit(() -> {
            String error = null;
            Book loaded = null;
            List<String> titles = Collections.emptyList();
            try {
                loaded = Book.load(getApplicationContext(), request.bookId);
                titles = new ArrayList<>(loaded.chapterCount());
                for (int i = 0; i < loaded.chapterCount(); i++) titles.add(loaded.chapterTitle(i));
            } catch (IOException e) {
                error = e.getMessage() == null ? "无法打开这本书。" : e.getMessage();
            } catch (RuntimeException e) {
                error = "无法打开这本书。";
            }
            final Book value = loaded;
            final List<String> names = titles;
            final String failure = error;
            main.post(() -> {
                if (destroyed || token != requestToken || pendingRequest != request) return;
                bookLoading = false;
                if (failure != null) {
                    bookError = failure;
                } else {
                    book = value;
                    chapterTitles = names;
                }
                maybeStartSession();
            });
        });
    }

    private void initTts() {
        ttsChecked = false;
        ttsReady = false;
        ttsProblem = null;
        voiceMissing = false;
        final int token = ++ttsGeneration;
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (RuntimeException ignored) {}
            tts = null;
        }
        if (ttsInitTimeout != null) main.removeCallbacks(ttsInitTimeout);
        if (selectedVoice.builtIn()) {
            // The model itself loads on the synthesis thread only after local text is available.
            ttsInitTimeout = null;
            ttsChecked = ttsReady = true;
            maybeStartSession();
            return;
        }
        ttsInitTimeout = () -> {
            if (destroyed || token != ttsGeneration || ttsChecked) return;
            ttsGeneration++;
            ttsChecked = true;
            ttsReady = false;
            ttsProblem = "语音引擎初始化超时，请重试。";
            voiceMissing = false;
            if (tts != null) {
                try { tts.stop(); tts.shutdown(); } catch (RuntimeException ignored) {}
                tts = null;
            }
            maybeStartSession();
        };
        main.postDelayed(ttsInitTimeout, TTS_INIT_TIMEOUT_MS);
        try {
            tts = new TextToSpeech(this, status -> onTtsInit(token, status));
        } catch (RuntimeException e) {
            main.removeCallbacks(ttsInitTimeout);
            ttsChecked = true;
            ttsProblem = "语音引擎初始化失败，请重试。";
            maybeStartSession();
        }
    }

    private void onTtsInit(int token, int status) {
        if (destroyed || token != ttsGeneration) return;
        main.removeCallbacks(ttsInitTimeout);
        ttsInitTimeout = null;
        if (status == TextToSpeech.SUCCESS && tts != null) {
            ttsReady = true;
            try {
                tts.setAudioAttributes(audioAttributes);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {
                        main.post(() -> onUtteranceStart(id));
                    }

                    @Override public void onRangeStart(String id, int start, int end, int frame) {
                        main.post(() -> {
                            if (!destroyed && session != null) session.onSentenceRange(id, start);
                        });
                    }

                    @Override public void onDone(String id) {
                        main.post(() -> onUtteranceDone(id));
                    }

                    @Override public void onError(String id) {
                        main.post(() -> onUtteranceError(id));
                    }

                    @Override public void onError(String id, int code) {
                        main.post(() -> onUtteranceError(id));
                    }

                    @Override public void onStop(String id, boolean interrupted) {
                        main.post(() -> onUtteranceStop(id));
                    }
                });
                applyVoice();
            } catch (RuntimeException e) {
                ttsReady = false;
                ttsProblem = "语音引擎配置失败，请重试。";
                voiceMissing = false;
            }
        } else {
            ttsReady = false;
            ttsProblem = "语音引擎初始化失败，请重试。";
            voiceMissing = false;
        }
        ttsChecked = true;
        maybeStartSession();
    }

    private void applyVoice() {
        ttsProblem = null;
        voiceMissing = false;
        if (tts == null) {
            ttsProblem = "语音引擎尚未准备好。";
            return;
        }
        try {
            if (!SystemVoiceSelector.apply(this, tts)) {
                ttsProblem = "此设备尚无可用的中文离线语音";
                voiceMissing = true;
            }
        } catch (RuntimeException e) {
            ttsProblem = "未能读取系统语音，请重试。";
        }
    }

    private void maybeStartSession() {
        if (destroyed || session != null || pendingRequest == null) return;
        if (bookLoading) return;
        if (bookError != null) {
            applyState(ReadAloudState.error(pendingRequest.bookId, pendingRequest.bookTitle,
                    pendingRequest.chapterTitle, pendingRequest.chapter, pendingRequest.chapterCount,
                    pendingRequest.offset, speed, bookError, false));
            return;
        }
        if (book == null || chapterTitles == null) return;
        if (!ttsChecked) return;
        if (ttsProblem != null) {
            applyState(ReadAloudState.error(pendingRequest.bookId, pendingRequest.bookTitle,
                    pendingRequest.chapterTitle, pendingRequest.chapter, pendingRequest.chapterCount,
                    pendingRequest.offset, speed, ttsProblem, voiceMissing));
            return;
        }
        if (!requestFocus()) {
            applyState(ReadAloudState.error(pendingRequest.bookId, pendingRequest.bookTitle,
                    pendingRequest.chapterTitle, pendingRequest.chapter, pendingRequest.chapterCount,
                    pendingRequest.offset, speed, "无法获得音频焦点，请重试。", false));
            return;
        }
        ReadAloudSession created = new ReadAloudSession(new SessionSpeech(),
                new BookChapters(book), sessionListener, selectedVoice, speed);
        session = created;
        Request request = pendingRequest;
        pendingRequest = null;
        created.start(request.bookId, book.title, chapterTitles, request.chapter, request.offset,
                atSentenceStart);
    }

    private void stopIfRemoved(Collection<String> ids) {
        if (destroyed) return;
        boolean affected = state != null && ids.contains(state.bookId);
        if (!affected && pendingRequest != null) affected = ids.contains(pendingRequest.bookId);
        if (affected) stopListening();
    }

    private boolean requestFocus() {
        if (focusHeld) return true;
        if (audio == null) return false;
        int result = audio.requestAudioFocus(focusRequest);
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return focusHeld;
    }

    private void abandonFocus() {
        if (audio != null && focusHeld) audio.abandonAudioFocusRequest(focusRequest);
        focusHeld = false;
    }

    private void onAudioFocusChange(int change) {
        if (destroyed) return;
        if (preview != null && change < 0) {
            stopPreview();
            return;
        }
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (resumeOnFocus && state.phase == ReadAloudState.Phase.PAUSED) resumeListening();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (session != null && state.isPlayingOrPreparing()) {
                resumeOnFocus = true;
                session.pause();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocus = false;
            if (session != null && state.isPlayingOrPreparing()) session.pause();
            abandonFocus();
        }
    }

    private void registerNoisy() {
        if (noisyRegistered || noisyReceiver == null) return;
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        noisyRegistered = true;
    }

    private void unregisterNoisy() {
        if (!noisyRegistered || noisyReceiver == null) return;
        try { unregisterReceiver(noisyReceiver); } catch (RuntimeException ignored) {}
        noisyRegistered = false;
    }

    private void applyState(ReadAloudState next) {
        if (destroyed) return;
        state = next;
        if (next.isPlayingOrPreparing()) registerNoisy();
        else unregisterNoisy();
        if (next.isTerminal()) {
            resumeOnFocus = false;
            abandonFocus();
            shutdownTts();
        }
        media.update(next, resumeOnFocus);
        for (Client target : new ArrayList<>(clients)) target.onReadAloudState(next);
        if (clients.isEmpty() && next.isTerminal()) stopSelf();
    }

    private void onMediaPlay() {
        if (state.phase == ReadAloudState.Phase.ERROR) retry();
        else if (state.phase == ReadAloudState.Phase.PAUSED) resumeListening();
    }

    private void shutdownTts() {
        clearTimeout();
        activeUtteranceId = null;
        if (localSpeech != null) {
            localSpeech.close();
            localSpeech = null;
        }
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (RuntimeException ignored) {}
            tts = null;
        }
        ttsReady = false;
        ttsChecked = false;
        ttsProblem = null;
        voiceMissing = false;
        if (ttsInitTimeout != null) {
            main.removeCallbacks(ttsInitTimeout);
            ttsInitTimeout = null;
        }
        ++ttsGeneration;
    }

    private void clearTimeout() {
        main.removeCallbacks(utteranceTimeout);
        timedUtterance = null;
    }

    private void armTimeout(String id, long delay) {
        main.removeCallbacks(utteranceTimeout);
        timedUtterance = id;
        main.postDelayed(utteranceTimeout, delay);
    }

    private void onUtteranceStart(String id) {
        if (destroyed) return;
        if (id != null && id.equals(activeUtteranceId)) armPlaybackTimeout(id);
        if (session != null) session.onSentenceStart(id);
    }

    private void armPlaybackTimeout(String id) {
        long delay = Math.min(180000L, Math.max(20000L,
                15000L + (long) (activeUtteranceLength * 600L / Math.max(0.5f, speed))));
        armTimeout(id, delay);
    }

    private void onUtteranceDone(String id) {
        if (destroyed) return;
        if (id != null && id.equals(activeUtteranceId)) {
            activeUtteranceId = null;
            clearTimeout();
        }
        if (session != null) session.onSentenceDone(id);
    }

    private void onUtteranceError(String id) {
        if (destroyed) return;
        if (id != null && id.equals(activeUtteranceId)) {
            activeUtteranceId = null;
            clearTimeout();
        }
        if (session != null) session.onSentenceError(id, TextToSpeech.ERROR);
    }

    private void onUtteranceStop(String id) {
        // stop() clears the active ID before asking the system engine to stop.
        if (id != null && id.equals(activeUtteranceId)) onUtteranceError(id);
    }

    private final class SessionSpeech implements ReadAloudSession.Speech {
        @Override public void setSpeed(float value) {
            if (tts != null) tts.setSpeechRate(value);
        }

        @Override public boolean changeSpeed(float value) {
            if (localSpeech == null || !selectedVoice.builtIn() || !localSpeech.changeSpeed(value)) return false;
            if (state.phase == ReadAloudState.Phase.PLAYING && activeUtteranceId != null) {
                armPlaybackTimeout(activeUtteranceId);
            }
            return true;
        }

        @Override public int restartOffset(String utteranceId) {
            return localSpeech != null && utteranceId.equals(activeUtteranceId)
                    ? localSpeech.restartOffset() : 0;
        }

        @Override public boolean speak(String text, String utteranceId) {
            if (destroyed || !ttsReady || (!selectedVoice.builtIn() && tts == null)) return false;
            clearTimeout();
            activeUtteranceId = utteranceId;
            activeUtteranceLength = text.length();
            if (selectedVoice.builtIn()) {
                if (localSpeech == null) localSpeech = new JiyueSpeech(main, getAssets());
                localSpeech.speak(text, selectedVoice.sid, speed,
                        () -> onUtteranceStart(utteranceId), () -> onUtteranceDone(utteranceId),
                        () -> {
                            if (session != null) session.restartUtterance(utteranceId);
                        },
                        () -> {
                            if (utteranceId.equals(activeUtteranceId) && session != null) {
                                session.fail("内置语音朗读失败，请重试或切换到系统语音。", false);
                            }
                        },
                        begin -> {
                            if (session == null || !utteranceId.equals(activeUtteranceId)) return;
                            // A long slow batch can outlive the timeout. Renew it only on
                            // progress reported by the playback head, never by synthesis.
                            if (begin > 0) armPlaybackTimeout(utteranceId);
                            session.onSentenceRange(utteranceId, begin);
                        });
                armTimeout(utteranceId, 90000L);
                return true;
            }
            int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            if (result != TextToSpeech.SUCCESS) {
                activeUtteranceId = null;
                return false;
            }
            armTimeout(utteranceId, UTTERANCE_START_TIMEOUT_MS);
            return true;
        }

        @Override public void prepareNext(String text) {
            if (selectedVoice.builtIn() && localSpeech != null) {
                localSpeech.prepareNext(text, selectedVoice.sid, speed);
            }
        }

        @Override public void stop() {
            clearTimeout();
            if (localSpeech != null) localSpeech.stop();
            activeUtteranceId = null;
            if (tts != null) tts.stop();
        }
    }

    private final class BookChapters implements ReadAloudSession.ChapterSource {
        private final Book source;
        private int generation;
        private Future<?> task;

        BookChapters(Book source) { this.source = source; }

        @Override public void load(int chapter, LoadCallback callback) {
            final int token = ++generation;
            if (task != null) task.cancel(true);
            task = worker.submit(() -> {
                String value = null;
                String reason = null;
                try {
                    value = source.readLocalText(chapter);
                } catch (CharacterCodingException e) {
                    reason = "正文无法解码，请重新导入。";
                } catch (IOException e) {
                    reason = e.getMessage() == null ? "正文读取失败。" : e.getMessage();
                } catch (RuntimeException e) {
                    reason = "正文读取失败。";
                }
                final String content = value;
                final String failure = reason;
                main.post(() -> {
                    if (destroyed || token != generation || session == null) return;
                    if (content != null) callback.loaded(content);
                    else callback.failed(failure == null ? "正文读取失败。" : failure);
                });
            });
        }

        @Override public void cancel() {
            ++generation;
            if (task != null) {
                task.cancel(true);
                task = null;
            }
        }
    }
}
