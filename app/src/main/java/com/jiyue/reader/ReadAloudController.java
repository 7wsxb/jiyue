package com.jiyue.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.provider.Settings;

/** Activity-side playback commands. The service owns the session even while the UI is unbound. */
final class ReadAloudController implements ReadAloudService.Client, ReadAloudPanel.Actions {
    interface Host {
        Book currentBook();
        ReadingView.VisiblePosition visiblePosition();
        void playbackChanged(ReadAloudState state, boolean startedHere);
        void showText();
        void jumpTo(int chapter, int offset);
        void shelf();
        void message(String text);
    }

    private final Activity activity;
    private final Library library;
    private final Host host;
    private ServiceConnection connection;
    private ReadAloudService service;
    private ReadAloudState state;

    ReadAloudController(Activity activity, Library library, Host host) {
        this.activity = activity;
        this.library = library;
        this.host = host;
        state = ReadAloudState.idle(ReadAloudPreferences.speed(activity));
    }

    ReadAloudState state() { return state; }

    @Override public void onReadAloudState(ReadAloudState next) {
        state = next;
        host.playbackChanged(next, false);
    }

    void bind() {
        if (connection != null) return;
        // A late callback from a previous onStart must not reattach the old service.
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (connection != this || !(binder instanceof ReadAloudService.LocalBinder)) return;
                service = ((ReadAloudService.LocalBinder) binder).getService();
                service.setSpeed(ReadAloudPreferences.speed(activity));
                service.selectVoice(ReadAloudPreferences.selectedVoice(activity));
                service.addClient(ReadAloudController.this);
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                if (connection != this) return;
                service = null;
                onReadAloudState(ReadAloudState.idle(ReadAloudPreferences.speed(activity)));
            }
        };
        try {
            if (!activity.bindService(new Intent(activity, ReadAloudService.class), connection,
                    Context.BIND_AUTO_CREATE)) connection = null;
        } catch (RuntimeException e) {
            connection = null;
        }
    }

    void unbind() {
        ServiceConnection old = connection;
        connection = null;
        if (service != null) service.removeClient(this);
        service = null;
        if (old != null) {
            try { activity.unbindService(old); } catch (RuntimeException ignored) {}
        }
    }

    @Override public void startFromPage() {
        Book book = host.currentBook();
        if (book == null) return;
        ReadingView.VisiblePosition visible = host.visiblePosition();
        if (visible == null) host.message("正文尚未完成排版，请稍后再试。");
        else start(book, visible.chapter, visible.offset, false);
    }

    @Override public void continueBookmark() {
        Book book = host.currentBook();
        if (book == null) return;
        Library.ListenBookmark bookmark = library.listenBookmark(book.id);
        if (bookmark == null || bookmark.finished) return;
        if (bookmark.chapter < 0 || bookmark.chapter >= book.chapterCount()) {
            host.message("听书记录已失效，请从当前页开始。");
            return;
        }
        start(book, bookmark.chapter, bookmark.offset, true);
    }

    @Override public void position(int chapter, int offset) {
        Book book = host.currentBook();
        if (book == null || chapter < 0 || chapter >= book.chapterCount()) return;
        if (service != null && service.seekTo(book.id, chapter, offset)) return;
        start(book, chapter, offset, false);
    }

    private void start(Book book, int chapter, int offset, boolean fromBookmark) {
        String title = book.chapterTitle(chapter);
        Intent intent = new Intent(activity, ReadAloudService.class)
                .setAction(ReadAloudService.ACTION_START)
                .putExtra(ReadAloudService.EXTRA_BOOK_ID, book.id)
                .putExtra(ReadAloudService.EXTRA_BOOK_TITLE, book.title)
                .putExtra(ReadAloudService.EXTRA_CHAPTER, chapter)
                .putExtra(ReadAloudService.EXTRA_OFFSET, offset)
                .putExtra(ReadAloudService.EXTRA_FROM_BOOKMARK, fromBookmark)
                .putExtra(ReadAloudService.EXTRA_CHAPTER_COUNT, book.chapterCount())
                .putExtra(ReadAloudService.EXTRA_CHAPTER_TITLE, title);
        try {
            activity.startForegroundService(intent);
        } catch (RuntimeException e) {
            host.message("无法开始听书。");
            return;
        }
        state = ReadAloudState.preparing(book.id, book.title, title, chapter, book.chapterCount(),
                offset, ReadAloudPreferences.speed(activity));
        host.playbackChanged(state, true);
    }

    @Override public void toggle() {
        if (service == null) host.message("听书服务尚未连接，请稍后再试。");
        else if (state.phase == ReadAloudState.Phase.PAUSED) service.resumeListening();
        else if (state.isPlayingOrPreparing()) service.pauseListening();
        else if (state.phase == ReadAloudState.Phase.ERROR) service.retry();
    }

    @Override public void jump() {
        Book book = host.currentBook();
        if (book == null || !state.isFor(book.id) || state.chapter < 0 || state.chapter >= book.chapterCount()) return;
        host.jumpTo(state.chapter, state.sentenceStart());
    }

    @Override public void dismiss() { host.showText(); }
    @Override public void shelf() { host.shelf(); }
    @Override public void stop() { if (service != null) service.stopListening(); }
    @Override public void retry() { if (service != null) service.retry(); }
    @Override public void retryVoice() { retry(); }

    @Override public void speed(float value) {
        if (service != null) service.setSpeed(value);
        else {
            ReadAloudPreferences.saveSpeed(activity, value);
            onReadAloudState(state.withSpeed(ReadAloudPreferences.normalize(value)));
        }
    }

    @Override public void selectVoice(ReadingVoice voice) {
        ReadAloudPreferences.saveSelectedVoice(activity, voice);
        if (service != null) service.selectVoice(voice);
        host.playbackChanged(state, false);
    }

    @Override public void previewVoice(ReadingVoice voice, Runnable finished) {
        if (service != null) service.previewVoice(voice, finished);
        else {
            finished.run();
            host.message("听书服务尚未连接，请稍后再试。");
        }
    }

    @Override public void stopPreview() { if (service != null) service.stopPreview(); }

    @Override public void installVoice() {
        for (String action : new String[] {"android.speech.tts.engine.INSTALL_TTS_DATA",
                "com.android.settings.TTS_SETTINGS", Settings.ACTION_SETTINGS}) {
            try {
                activity.startActivity(new Intent(action));
                return;
            } catch (ActivityNotFoundException ignored) {}
        }
        host.message("请在系统设置中安装或切换语音引擎。");
    }
}
