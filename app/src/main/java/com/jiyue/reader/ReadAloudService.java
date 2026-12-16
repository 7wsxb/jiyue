package com.jiyue.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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

    private static final int NOTIFICATION_ID = 2107;
    private static final String CHANNEL_ID = "read-aloud";
    private static final int REQUEST_CONTENT = 2100;
    private static final int REQUEST_PAUSE = 2101;
    private static final int REQUEST_STOP = 2102;
    private static final int REQUEST_NEXT = 2103;
    private static final int REQUEST_PREVIOUS = 2104;
    private static final int REQUEST_PLAY = 2105;
    private static final long TTS_INIT_TIMEOUT_MS = 12000;
    private static final long UTTERANCE_START_TIMEOUT_MS = 15000;
    private static final int PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT
            | PendingIntent.FLAG_IMMUTABLE;

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<Client> clients = new ArrayList<>();
    private final AudioAttributes audioAttributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();

    private Library library;
    private NotificationManager notifications;
    private AudioManager audio;
    private MediaSession mediaSession;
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
    private boolean foreground;
    private boolean destroyed;
    private boolean focusHeld, resumeOnFocus;
    private boolean noisyRegistered;
    private BroadcastReceiver noisyReceiver;
    private ReadingVoice selectedVoice;
    private JiyueSpeech localSpeech;
    private MediaPlayer preview;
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
        notifications = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();
        createMediaSession();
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
        updateMediaSession(state);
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
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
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
        if (clients.isEmpty() && (state.phase == ReadAloudState.Phase.IDLE
                || state.phase == ReadAloudState.Phase.FINISHED
                || state.phase == ReadAloudState.Phase.ERROR)) stopSelf();
    }

    void pauseListening() {
        if (destroyed) return;
        stopPreview();
        resumeOnFocus = false;
        if (session != null && (state.phase == ReadAloudState.Phase.PLAYING
                || state.phase == ReadAloudState.Phase.PREPARING)) {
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
        if (!ensureForegroundForResume()) {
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
        if (state.phase == ReadAloudState.Phase.PLAYING
                || state.phase == ReadAloudState.Phase.PREPARING
                || state.phase == ReadAloudState.Phase.ERROR) {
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
        try (AssetFileDescriptor clip = getAssets().openFd("voice-previews/" + voice.sid + ".wav")) {
            MediaPlayer player = new MediaPlayer();
            preview = player;
            player.setAudioAttributes(audioAttributes);
            player.setDataSource(clip.getFileDescriptor(), clip.getStartOffset(), clip.getLength());
            player.setOnPreparedListener(mp -> {
                if (mp != preview) return;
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
        previewFinished = null;
        MediaPlayer player = preview;
        preview = null;
        if (player != null) player.release();
        abandonFocus();
        unregisterNoisy();
        finished.run();
    }

    private void startRequest(Request request) {
        if (destroyed) return;
        stopPreview();
        ensureMediaSession();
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
            Set<Voice> available = null;
            try { available = tts.getVoices(); } catch (RuntimeException ignored) {}
            List<Voice> candidates = new ArrayList<>();
            if (available != null) {
                for (Voice voice : available) if (isOfflineChinese(voice)) candidates.add(voice);
            }
            Voice defaultVoice = null;
            try { defaultVoice = tts.getDefaultVoice(); } catch (RuntimeException ignored) {}
            if (defaultVoice != null && isOfflineChinese(defaultVoice)
                    && !hasVoice(candidates, defaultVoice)) candidates.add(0, defaultVoice);
            candidates.sort(Comparator.comparingInt(this::voiceRank)
                    .thenComparing(voice -> voice.getName() == null ? "" : voice.getName()));
            String previousEngine = ReadAloudPreferences.engine(this);
            String previousVoice = ReadAloudPreferences.voice(this);
            String engine = "";
            try {
                String value = tts.getDefaultEngine();
                if (value != null) engine = value;
            } catch (RuntimeException ignored) {}
            if (candidates.isEmpty()) {
                ttsProblem = "此设备尚无可用的中文离线语音";
                voiceMissing = true;
                return;
            }
            List<Voice> attempts = new ArrayList<>();
            if (engine.equals(previousEngine) && !previousVoice.isEmpty()) {
                for (Voice voice : candidates) {
                    if (previousVoice.equals(voice.getName())) {
                        attempts.add(voice);
                        break;
                    }
                }
            }
            if (defaultVoice != null && isOfflineChinese(defaultVoice)) attempts.add(defaultVoice);
            attempts.addAll(candidates);
            for (Voice voice : attempts) {
                try {
                    int language = tts.setLanguage(voice.getLocale());
                    if (language == TextToSpeech.LANG_MISSING_DATA
                            || language == TextToSpeech.LANG_NOT_SUPPORTED) continue;
                    if (tts.setVoice(voice) == TextToSpeech.SUCCESS) {
                        ReadAloudPreferences.saveVoice(this, engine, voice.getName());
                        return;
                    }
                } catch (RuntimeException ignored) {
                    // Try the next local Chinese voice.
                }
            }
            ttsProblem = "此设备尚无可用的中文离线语音";
            voiceMissing = true;
        } catch (RuntimeException e) {
            ttsProblem = "未能读取系统语音，请重试。";
            voiceMissing = false;
        }
    }

    private boolean isOfflineChinese(Voice voice) {
        if (voice == null || voice.getLocale() == null) return false;
        Locale locale = voice.getLocale();
        if (!"zh".equals(locale.getLanguage())) return false;
        try {
            if (voice.isNetworkConnectionRequired()) return false;
            Set<String> features = voice.getFeatures();
            return features == null || !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean hasVoice(List<Voice> voices, Voice candidate) {
        for (Voice voice : voices) {
            if (voice.getName() != null && voice.getName().equals(candidate.getName())
                    && voice.getLocale().equals(candidate.getLocale())) return true;
        }
        return false;
    }

    private int voiceRank(Voice voice) {
        Locale locale = voice.getLocale();
        if (locale == null || !"zh".equals(locale.getLanguage())) return 3;
        String country = locale.getCountry();
        String script = locale.getScript();
        if ("CN".equals(country) || "Hans".equals(script)) return 0;
        if ("TW".equals(country) || "HK".equals(country) || "Hant".equals(script)) return 2;
        return 1;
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
            if (session != null && (state.phase == ReadAloudState.Phase.PLAYING
                    || state.phase == ReadAloudState.Phase.PREPARING)) {
                resumeOnFocus = true;
                session.pause();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocus = false;
            if (session != null && (state.phase == ReadAloudState.Phase.PLAYING
                    || state.phase == ReadAloudState.Phase.PREPARING)) session.pause();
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
        if (next.phase == ReadAloudState.Phase.PLAYING || next.phase == ReadAloudState.Phase.PREPARING) {
            registerNoisy();
        } else {
            unregisterNoisy();
        }
        boolean terminal = next.phase == ReadAloudState.Phase.ERROR
                || next.phase == ReadAloudState.Phase.FINISHED
                || next.phase == ReadAloudState.Phase.IDLE;
        if (terminal) {
            resumeOnFocus = false;
            abandonFocus();
            shutdownTts();
        }
        updateMediaSession(next);
        updateNotification(next);
        if (terminal) releaseMediaSession();
        for (Client target : new ArrayList<>(clients)) target.onReadAloudState(next);
        if (clients.isEmpty() && (next.phase == ReadAloudState.Phase.IDLE
                || next.phase == ReadAloudState.Phase.FINISHED
                || next.phase == ReadAloudState.Phase.ERROR)) stopSelf();
    }

    private void updateNotification(ReadAloudState current) {
        if (notifications == null) return;
        if (current.phase == ReadAloudState.Phase.IDLE
                || current.phase == ReadAloudState.Phase.FINISHED
                || current.phase == ReadAloudState.Phase.ERROR) {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                foreground = false;
            }
            notifications.cancel(NOTIFICATION_ID);
            return;
        }
        Notification notification = buildNotification(current);
        if (current.phase == ReadAloudState.Phase.PLAYING || current.phase == ReadAloudState.Phase.PREPARING
                || (current.phase == ReadAloudState.Phase.PAUSED && resumeOnFocus)) {
            if (!foreground) {
                startForegroundSafely(notification);
            }
            notifications.notify(NOTIFICATION_ID, notification);
        } else {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_DETACH);
                foreground = false;
            }
            notifications.notify(NOTIFICATION_ID, notification);
        }
    }

    private boolean startForegroundSafely(Notification notification) {
        if (foreground) return true;
        try {
            startForeground(NOTIFICATION_ID, notification);
            foreground = true;
            return true;
        } catch (RuntimeException e) {
            foreground = false;
            return false;
        }
    }

    private boolean ensureForegroundForResume() {
        if (foreground) return true;
        if (state.phase == ReadAloudState.Phase.IDLE
                || state.phase == ReadAloudState.Phase.FINISHED) return false;
        return startForegroundSafely(buildNotification(state));
    }

    private void createChannel() {
        if (notifications == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "听书播放",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("离线听书的后台朗读与播放控制");
        channel.setSound(null, null);
        channel.enableVibration(false);
        notifications.createNotificationChannel(channel);
    }

    private Notification buildNotification(ReadAloudState current) {
        String title = current.bookTitle.isEmpty() ? "极阅听书" : current.bookTitle;
        String text;
        if (current.phase == ReadAloudState.Phase.PREPARING) text = "正在准备听书…";
        else if (current.phase == ReadAloudState.Phase.ERROR) text = current.message;
        else if (current.phase == ReadAloudState.Phase.PAUSED) text = current.chapterTitle + " · 已暂停";
        else text = current.chapterTitle;
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_read_aloud_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPanelIntent(current.bookId))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(current.phase == ReadAloudState.Phase.PLAYING
                        || current.phase == ReadAloudState.Phase.PREPARING);
        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken());
        List<Integer> compact = new ArrayList<>();
        if (current.phase == ReadAloudState.Phase.PLAYING
                || current.phase == ReadAloudState.Phase.PREPARING) {
            if (current.chapter > 0) {
                compact.add(0);
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "上一章",
                        serviceAction(ACTION_PREVIOUS, REQUEST_PREVIOUS)).build());
            }
            int main = compact.size();
            if (current.phase == ReadAloudState.Phase.PLAYING) {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "暂停",
                        serviceAction(ACTION_PAUSE, REQUEST_PAUSE)).build());
            } else {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "取消",
                        serviceAction(ACTION_STOP, REQUEST_STOP)).build());
            }
            compact.add(main);
            if (current.chapterCount > 0 && current.chapter + 1 < current.chapterCount) {
                compact.add(compact.size());
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "下一章",
                        serviceAction(ACTION_NEXT, REQUEST_NEXT)).build());
            }
        } else if (current.phase == ReadAloudState.Phase.PAUSED) {
            builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_media_play, "继续",
                    openPanelIntent(current.bookId, REQUEST_PLAY)).build());
            compact.add(0);
        }
        if (!compact.isEmpty()) {
            int[] indices = new int[Math.min(3, compact.size())];
            for (int i = 0; i < indices.length; i++) indices[i] = compact.get(i);
            style.setShowActionsInCompactView(indices);
        }
        builder.setStyle(style);
        return builder.build();
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(this, ReadAloudService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, intent, PENDING_FLAGS);
    }

    private PendingIntent openPanelIntent(String bookId) {
        return openPanelIntent(bookId, REQUEST_CONTENT);
    }

    private PendingIntent openPanelIntent(String bookId, int requestCode) {
        Intent intent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_OPEN_LISTEN_BOOK, bookId);
        return PendingIntent.getActivity(this, requestCode, intent, PENDING_FLAGS);
    }

    private void updateMediaSession(ReadAloudState current) {
        if (mediaSession == null) return;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP;
        if (current.chapter > 0) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (current.chapterCount > 0 && current.chapter + 1 < current.chapterCount) {
            actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        }
        int playback;
        switch (current.phase) {
            case PREPARING: playback = PlaybackState.STATE_BUFFERING; break;
            case PLAYING: playback = PlaybackState.STATE_PLAYING; break;
            case PAUSED: playback = PlaybackState.STATE_PAUSED; break;
            case ERROR: playback = PlaybackState.STATE_ERROR; break;
            case FINISHED: playback = PlaybackState.STATE_STOPPED; break;
            default: playback = PlaybackState.STATE_NONE;
        }
        float rate = current.phase == ReadAloudState.Phase.PLAYING ? current.speed : 0f;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, rate)
                .build());
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, current.bookTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, current.chapterTitle)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "极阅听书");
        mediaSession.setMetadata(metadata.build());
        mediaSession.setSessionActivity(openPanelIntent(current.bookId));
        boolean active = current.phase == ReadAloudState.Phase.PREPARING
                || current.phase == ReadAloudState.Phase.PLAYING
                || current.phase == ReadAloudState.Phase.PAUSED
                || current.phase == ReadAloudState.Phase.ERROR;
        mediaSession.setActive(active);
    }

    private void onMediaPlay() {
        if (state.phase == ReadAloudState.Phase.ERROR) retry();
        else if (state.phase == ReadAloudState.Phase.PAUSED) resumeListening();
    }

    private void createMediaSession() {
        if (mediaSession != null) return;
        mediaSession = new MediaSession(this, "JiyueReadAloud");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { main.post(ReadAloudService.this::onMediaPlay); }
            @Override public void onPause() { main.post(ReadAloudService.this::pauseListening); }
            @Override public void onSkipToNext() { main.post(ReadAloudService.this::nextChapter); }
            @Override public void onSkipToPrevious() { main.post(ReadAloudService.this::previousChapter); }
            @Override public void onStop() { main.post(ReadAloudService.this::stopListening); }
        }, main);
    }

    private void ensureMediaSession() {
        createMediaSession();
    }

    private void releaseMediaSession() {
        if (mediaSession == null) return;
        mediaSession.setActive(false);
        mediaSession.release();
        mediaSession = null;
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
                            if (session != null) session.onSentenceRange(utteranceId, begin);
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
