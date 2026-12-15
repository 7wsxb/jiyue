package com.jiyue.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;

public final class MainActivity extends Activity {
    private static final int PICK_BOOK = 41;
    static final int PICK_SOURCE = 43;
    private Library library;
    private ShelfView shelf;
    private ShelfSearch search;
    private DownloadView downloadView;
    private ReadingSettings settings;
    private Book current;
    private ReadingView reader;
    private FrameLayout screen;
    private ReadingMenu menu;
    private View settingsPanel;
    private ChapterDirectory directory;
    private enum Layer { TEXT, MENU, SETTINGS, DIRECTORY, LISTEN }
    private Layer layer = Layer.TEXT;
    private Layer restoreLayer = Layer.TEXT;
    private String restoreSettingsPage = "main";
    private ActionSheet errorDialog;
    private String errorDetails;
    private boolean importError;
    private PendingBook pending;
    private SourceFileJob sourceJob;
    private ActionSheet sourceProgress;
    private int chapter;
    private float progress;
    private boolean resumed;
    private ReadAloudService readAloud;
    private ReadAloudState listenState;
    private boolean readAloudBound;
    private boolean readAloudBindWanted;
    private ReadAloudPanel listenPanel;
    private String pendingListenBook;
    private boolean listenIntentConsumed;
    private final ReadAloudService.Client readAloudClient = this::onReadAloudState;
    private final ServiceConnection readAloudConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (!readAloudBindWanted || !(binder instanceof ReadAloudService.LocalBinder)) return;
            ReadAloudService service = ((ReadAloudService.LocalBinder) binder).getService();
            readAloud = service;
            service.addClient(readAloudClient);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            readAloud = null;
        }
    };
    private final ReadAloudPanel.Actions listenActions = new ReadAloudPanel.Actions() {
        @Override public void dismiss() { showLayer(Layer.TEXT); }
        @Override public void startFromPage() { startListenFromPage(); }
        @Override public void continueBookmark() { continueListenBookmark(); }
        @Override public void toggle() { toggleReadAloud(); }
        @Override public void previous() { if (readAloud != null) readAloud.previousChapter(); }
        @Override public void next() { if (readAloud != null) readAloud.nextChapter(); }
        @Override public void jump() { jumpToReadAloud(); }
        @Override public void stop() { if (readAloud != null) readAloud.stopListening(); }
        @Override public void speed(float value) { if (readAloud != null) readAloud.setSpeed(value); }
        @Override public void installVoice() { installVoiceData(); }
        @Override public void retryVoice() { if (readAloud != null) readAloud.retry(); }
        @Override public void retry() { if (readAloud != null) readAloud.retry(); }
    };
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable autoPage = new Runnable() {
        @Override public void run() {
            if (!canAutoRead()) return;
            if (!reader.turnPage(1)) settings.stopAutoRead();
            scheduleAutoRead();
        }
    };

    @Override protected void onCreate(Bundle state) {
        if (state != null && state.getInt("stateVersion") == 0) {
            // The only platform fragments saved through 0.4.2 were the retired file dialogs.
            state.remove("android:fragments");
        }
        super.onCreate(state);
        library = new Library(this);
        settings = new ReadingSettings(this);
        listenState = ReadAloudState.idle(ReadAloudPreferences.speed(this));
        listenIntentConsumed = state != null && state.getBoolean("listenIntentConsumed", false);
        String listenTarget = listenIntentConsumed ? null : takeOpenListenBook(getIntent());
        if (listenTarget != null) listenIntentConsumed = true;
        Retained previous = (Retained) getLastNonConfigurationInstance();
        if (previous == null) {
            Context app = getApplicationContext();
            new Thread(() -> LegacyStorageCleanup.run(app), "release-legacy-grants").start();
        }
        search = previous == null ? new ShelfSearch(this) : previous.search;
        boolean reconfigured = state != null && previous != null;
        if (reconfigured) {
            restoreLayer = Layer.valueOf(state.getString("readerLayer", "TEXT"));
            restoreSettingsPage = state.getString("settingsPage", "main");
        }
        if (previous != null && previous.work != null) {
            pending = previous.work;
            showLoading(pending);
            pending.attach(this);
            if (listenTarget != null) pendingListenBook = listenTarget;
        } else if (listenTarget != null) {
            pendingListenBook = listenTarget;
            openStored(listenTarget);
        } else if (!library.active().isEmpty()) {
            openStored(library.active());
        } else {
            showShelf();
            if (previous != null && previous.sourceJob != null) {
                attachSourceImport(previous.sourceJob);
            } else if (state != null && state.getBoolean("importingSource")) {
                shelf.sources.showImportError("上次导入被中断，请查看书源列表后重试。");
            }
            if (state != null && state.containsKey("error")) {
                showError(state.getBoolean("importError"), state.getString("error"));
            }
        }
    }

    private void showShelf() {
        closeReader();
        library.backToShelf();
        systemBars(settings.shelfBackground(), settings.dark());
        downloadView = null;
        shelf = new ShelfView(this, library, settings, this::pickBook, this::openStored,
                new ShelfView.OnlineActions() {
                    @Override public void search(String term) { search.submit(term); }
                    @Override public void cancelSearch() { search.cancel(); }
                    @Override public void download(NovelSearch.Hit hit) { startDownload(hit); }
                });
        setContentView(shelf);
        search.attach(shelf);
    }

    private static String takeOpenListenBook(Intent intent) {
        if (intent == null) return null;
        String book = intent.getStringExtra(ReadAloudService.EXTRA_OPEN_LISTEN_BOOK);
        if (book != null) intent.removeExtra(ReadAloudService.EXTRA_OPEN_LISTEN_BOOK);
        return book;
    }

    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String target = takeOpenListenBook(intent);
        if (target == null) return;
        listenIntentConsumed = true;
        openListenPanelFor(target);
    }

    private void openListenPanelFor(String bookId) {
        if (bookId == null || bookId.isEmpty()) return;
        if (current != null && current.id.equals(bookId) && pending == null) {
            showLayer(Layer.LISTEN);
        } else if (pending != null) {
            pendingListenBook = bookId;
        } else {
            pendingListenBook = bookId;
            openStored(bookId);
        }
    }

    private void pickBook() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                // Some file managers label TXT and EPUB as application/octet-stream.
                .setType("*/*");
        try {
            startActivityForResult(picker, PICK_BOOK);
        } catch (ActivityNotFoundException e) {
            message("这台设备未能打开系统文件选择器。");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_SOURCE) {
            if (shelf == null || sourceJob != null) return;
            if (result != RESULT_OK || data == null || data.getData() == null) {
                shelf.sources.show();
            } else {
                SourceFileJob job = new SourceFileJob(getApplicationContext(), data.getData());
                attachSourceImport(job);
                job.start();
            }
            return;
        }
        if (request != PICK_BOOK || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        Context app = getApplicationContext();
        startWork(true, () -> BookImporter.importBook(app, uri));
    }

    private void openStored(String id) {
        Context app = getApplicationContext();
        startWork(false, () -> Book.load(app, id));
    }

    private void attachSourceImport(SourceFileJob job) {
        sourceJob = job;
        sourceProgress = new ActionSheet(this, settings, "正在导入书源");
        sourceProgress.message("正在读取书源文件并检查重复地址…");
        sourceProgress.setCancelable(false);
        sourceProgress.show();
        job.owner = this;
        job.deliver();
    }

    private void startWork(boolean importing, BookJob job) {
        if (pending != null) return;
        pending = new PendingBook(importing, null);
        showLoading(pending);
        pending.attach(this);
        pending.start(job);
    }

    private void startDownload(NovelSearch.Hit hit) {
        if (pending != null) return;
        Context app = getApplicationContext();
        PendingBook work = new PendingBook(false, hit);
        pending = work;
        showLoading(work);
        work.attach(this);
        work.start(() -> NovelDownloader.download(app, hit, work::progress));
    }

    private void showLoading(PendingBook work) {
        search.attach(null);
        shelf = null;
        int background = settings.shelfBackground();
        systemBars(background, settings.dark());
        if (work.hit != null) {
            downloadView = new DownloadView(this, settings, work.hit, () -> {
                if (pending != work) return;
                work.detach(this);
                pending = null;
                startDownload(work.hit);
            }, this::onBackPressed);
            setContentView(downloadView);
            downloadView.progress(work.done, work.total);
            return;
        }
        LinearLayout panel = Ui.column(this);
        panel.setGravity(Gravity.CENTER);
        panel.setBackgroundColor(background);
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(settings.panelText()));
        panel.addView(spinner, Ui.dp(this, 32), Ui.dp(this, 32));
        Ui.gap(panel, 14);
        TextView status = Ui.text(this, work.importing ? "正在导入书籍…" : "正在打开书籍…", 16, settings.panelText());
        status.setGravity(Gravity.CENTER);
        panel.addView(status);
        setContentView(panel);
    }

    private void finishWork(PendingBook work) {
        if (work != pending) return;
        if (work.hit != null && work.book == null) {
            downloadView.failed(work.error);
            return;
        }
        pending = null;
        if (work.book == null) {
            pendingListenBook = null;
            showShelf();
            showError(work.importing, work.error);
            return;
        }
        search.cancel();
        downloadView = null;
        openReader(work.book);
        if (pendingListenBook != null) {
            String target = pendingListenBook;
            pendingListenBook = null;
            if (target.equals(work.book.id)) showLayer(Layer.LISTEN);
            else openStored(target);
        }
    }

    private void showError(boolean importing, String details) {
        importError = importing;
        errorDetails = details;
        errorDialog = new ActionSheet(this, settings, importing ? "导入失败" : "打开失败");
        errorDialog.message(details);
        errorDialog.action(DialogInterface.BUTTON_NEGATIVE, "返回书架", null);
        errorDialog.action(DialogInterface.BUTTON_POSITIVE, "重新选择文件", this::pickBook);
        errorDialog.show();
    }

    private void openReader(Book book) {
        library.opened(book);
        current = book;
        chapter = Math.max(0, Math.min(library.chapter(book.id), book.chapterCount() - 1));
        progress = book.bookProgress(chapter, library.offset(book.id) / (float) book.chapterLength(chapter));
        screen = new FrameLayout(this);
        reader = new ReadingView(this, book, chapter, library.offset(book.id), new ReadingView.Listener() {
            @Override public void onPosition(int section, int offset) {
                library.savePosition(book, section, offset, progress);
            }
            @Override public void onChapterChanged(int section) {
                chapter = section;
                refreshListenPanelPosted();
            }
            @Override public void onBookProgress(float bookFraction) {
                progress = bookFraction;
                menu.setPosition(chapter, progress);
                refreshListenPanelPosted();
            }
            @Override public void onReadError(String error) {
                settings.stopAutoRead();
                scheduleAutoRead();
                message(error);
            }
            @Override public void onPageTapped() { showLayer(Layer.MENU); }
            @Override public void onReaderBack() { showShelf(); }
        });
        screen.addView(reader, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        menu = new ReadingMenu(this, book, new ReadingMenu.Callbacks() {
            @Override public void onShelf() { showShelf(); }
            @Override public void onDismiss() { showLayer(Layer.TEXT); }
            @Override public void onContents() { showLayer(Layer.DIRECTORY); }
            @Override public void onListen() { showLayer(Layer.LISTEN); }
            @Override public void onNight() { settings.toggleNight(); refreshStyle(); }
            @Override public void onSettings() {
                showLayer(layer == Layer.SETTINGS ? Layer.MENU : Layer.SETTINGS);
            }
            @Override public void onStep(int dir) {
                int target = reader.navigationChapter() + dir;
                if (target >= 0 && target < book.chapterCount()) reader.goToChapter(target);
            }
            @Override public void onSeek(float fraction) {
                int target = book.chapterAtProgress(fraction);
                reader.goToPosition(target, book.fractionInChapter(target, fraction));
            }
        });
        screen.addView(menu, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        setCutoutMode(true);
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            applyInsets(insets);
            return insets;
        });
        setContentView(screen);
        settings.restorePage(restoreSettingsPage);
        showLayer(restoreLayer);
        restoreLayer = Layer.TEXT;
        restoreSettingsPage = "main";
        refreshStyle();
    }

    private void showLayer(Layer next) {
        if (directory != null) {
            screen.removeView(directory);
            directory = null;
        }
        if (layer == Layer.LISTEN && next != Layer.LISTEN && listenPanel != null) {
            screen.removeView(listenPanel);
            listenPanel = null;
        }
        if (layer == Layer.SETTINGS && next != Layer.SETTINGS) {
            menu.setSettingsPanel(null, false);
            settingsPanel = null;
            settings.restorePage("main");
        }
        layer = next;
        boolean toolsVisible = layer == Layer.MENU || layer == Layer.SETTINGS;
        menu.setVisibility(toolsVisible ? View.VISIBLE : View.GONE);
        reader.setImportantForAccessibility(layer == Layer.TEXT ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        menu.setPosition(chapter, progress);
        if (next == Layer.SETTINGS && settingsPanel == null) {
            settingsPanel = settings.panel(this, this::refreshStyle, () -> showLayer(Layer.TEXT));
            menu.setSettingsPanel(settingsPanel, !"main".equals(settings.page()));
        } else if (next == Layer.DIRECTORY) {
            directory = new ChapterDirectory(this, current, chapter, settings,
                    () -> showLayer(Layer.TEXT), target -> {
                        showLayer(Layer.TEXT);
                        reader.goToChapter(target);
                    });
            screen.addView(directory, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        } else if (next == Layer.LISTEN && listenPanel == null && current != null) {
            listenPanel = new ReadAloudPanel(this, settings, current, listenActions);
            screen.addView(listenPanel, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
            refreshListenPanel();
            screen.post(() -> {
                if (layer == Layer.LISTEN) refreshListenPanel();
            });
        }
        updateReadingWindow();
        scheduleAutoRead();
    }

    private void applyInsets(WindowInsets insets) {
        if (insets == null || reader == null) return;
        int left = 0, top = 0, right = 0, bottom = 0;
        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                left = cutout.getSafeInsetLeft();
                top = cutout.getSafeInsetTop();
                right = cutout.getSafeInsetRight();
                bottom = cutout.getSafeInsetBottom();
            }
        }
        int safeLeft = Math.max(left, insets.getStableInsetLeft());
        int safeRight = Math.max(right, insets.getStableInsetRight());
        int safeTop = Math.max(top, insets.getStableInsetTop());
        int safeBottom = Math.max(bottom, insets.getStableInsetBottom());
        reader.setPadding(settings.showNavigationBar() ? safeLeft : left,
                settings.showStatusBar() ? safeTop : top,
                settings.showNavigationBar() ? safeRight : right,
                settings.showNavigationBar() ? safeBottom : bottom);
        menu.setPadding(safeLeft, safeTop, safeRight, safeBottom);
        if (directory != null) directory.setPadding(safeLeft, safeTop, safeRight, safeBottom);
    }

    private void refreshListenPanelPosted() {
        if (screen == null || layer != Layer.LISTEN) return;
        screen.post(() -> {
            if (layer == Layer.LISTEN) refreshListenPanel();
        });
    }

    private void refreshListenPanel() {
        if (listenPanel == null || current == null || reader == null) return;
        ReadAloudState state = listenState == null
                ? ReadAloudState.idle(ReadAloudPreferences.speed(this)) : listenState;
        Library.ListenBookmark bookmark = library.listenBookmark(current.id);
        String bookmarkTitle = "";
        if (bookmark != null) {
            int index = Math.max(0, Math.min(bookmark.chapter, current.chapterCount() - 1));
            bookmarkTitle = current.chapterTitle(index);
        }
        ReadingView.VisiblePosition visible = reader.visiblePosition();
        int fallback = Math.max(0, Math.min(chapter, current.chapterCount() - 1));
        String visibleTitle = current.chapterTitle(fallback);
        if (visible != null) {
            int index = Math.max(0, Math.min(visible.chapter, current.chapterCount() - 1));
            visibleTitle = current.chapterTitle(index);
        }
        listenPanel.render(state, bookmark, bookmarkTitle,
                visible == null ? "" : visible.sentence, visibleTitle, visible != null);
    }

    private void startListenFromPage() {
        if (current == null || reader == null) return;
        ReadingView.VisiblePosition visible = reader.visiblePosition();
        if (visible == null) {
            message("正文尚未完成排版，请稍后再试。");
            return;
        }
        clock.removeCallbacks(autoPage);
        startReadAloud(current.id, visible.chapter, visible.offset);
    }

    private void continueListenBookmark() {
        if (current == null) return;
        Library.ListenBookmark bookmark = library.listenBookmark(current.id);
        if (bookmark == null || bookmark.finished) return;
        if (bookmark.chapter < 0 || bookmark.chapter >= current.chapterCount()) {
            message("听书记录已失效，请从当前页开始。");
            return;
        }
        clock.removeCallbacks(autoPage);
        startReadAloud(current.id, bookmark.chapter, bookmark.offset);
    }

    private void startReadAloud(String bookId, int chapterIndex, int offset) {
        if (current == null) return;
        String chapterTitle = chapterIndex >= 0 && chapterIndex < current.chapterCount()
                ? current.chapterTitle(chapterIndex) : "";
        Intent intent = new Intent(this, ReadAloudService.class)
                .setAction(ReadAloudService.ACTION_START)
                .putExtra(ReadAloudService.EXTRA_BOOK_ID, bookId)
                .putExtra(ReadAloudService.EXTRA_BOOK_TITLE, current.title)
                .putExtra(ReadAloudService.EXTRA_CHAPTER, chapterIndex)
                .putExtra(ReadAloudService.EXTRA_OFFSET, offset)
                .putExtra(ReadAloudService.EXTRA_CHAPTER_COUNT, current.chapterCount())
                .putExtra(ReadAloudService.EXTRA_CHAPTER_TITLE, chapterTitle);
        try {
            startForegroundService(intent);
        } catch (RuntimeException e) {
            message("无法开始听书。");
            return;
        }
        listenState = ReadAloudState.preparing(bookId, current.title, chapterTitle,
                chapterIndex, current.chapterCount(), offset, ReadAloudPreferences.speed(this));
        clock.removeCallbacks(autoPage);
        if (layer == Layer.LISTEN) refreshListenPanel();
    }

    private void toggleReadAloud() {
        if (readAloud == null) {
            message("听书服务尚未连接，请稍后再试。");
            return;
        }
        ReadAloudState state = listenState;
        if (state.phase == ReadAloudState.Phase.PAUSED) readAloud.resumeListening();
        else if (state.phase == ReadAloudState.Phase.PLAYING
                || state.phase == ReadAloudState.Phase.PREPARING) readAloud.pauseListening();
        else if (state.phase == ReadAloudState.Phase.ERROR) readAloud.retry();
    }

    private void jumpToReadAloud() {
        ReadAloudState state = listenState;
        if (current == null || reader == null || state == null || !current.id.equals(state.bookId)) return;
        if (state.chapter < 0 || state.chapter >= current.chapterCount()) return;
        showLayer(Layer.TEXT);
        reader.goToOffset(state.chapter, Math.max(0, state.offset));
    }

    private void installVoiceData() {
        try {
            startActivity(new Intent("android.speech.tts.engine.INSTALL_TTS_DATA"));
            return;
        } catch (ActivityNotFoundException ignored) {}
        try {
            startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
            return;
        } catch (ActivityNotFoundException ignored) {}
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
            return;
        } catch (ActivityNotFoundException ignored) {}
        message("请在系统设置中安装或切换语音引擎。");
    }

    private void onReadAloudState(ReadAloudState state) {
        listenState = state;
        if (layer == Layer.LISTEN) refreshListenPanel();
        clock.removeCallbacks(autoPage);
        if (layer == Layer.TEXT && resumed) scheduleAutoRead();
    }

    private void bindReadAloud() {
        if (readAloudBound) return;
        readAloudBindWanted = true;
        try {
            readAloudBound = bindService(new Intent(this, ReadAloudService.class),
                    readAloudConnection, BIND_AUTO_CREATE);
        } catch (RuntimeException e) {
            readAloudBound = false;
            readAloudBindWanted = false;
        }
    }

    private void unbindReadAloud() {
        readAloudBindWanted = false;
        if (readAloud != null) {
            readAloud.removeClient(readAloudClient);
            readAloud = null;
        }
        if (readAloudBound) {
            try { unbindService(readAloudConnection); } catch (RuntimeException ignored) {}
            readAloudBound = false;
        }
    }

    private void setCutoutMode(boolean reading) {
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode = reading
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            getWindow().setAttributes(attrs);
        }
    }

    private void refreshStyle() {
        if (reader == null) return;
        int bg = settings.background();
        settings.apply(reader);
        settings.applyWindow(this, true);
        screen.setBackgroundColor(bg);
        menu.applyColors(settings);
        if (layer == Layer.SETTINGS && settingsPanel != null) {
            menu.setSettingsPanel(settingsPanel, !"main".equals(settings.page()));
        }
        updateReadingWindow();
        scheduleAutoRead();
    }

    private void updateReadingWindow() {
        systemBars(settings.background(), settings.dark());
        applyInsets(screen.getRootWindowInsets());
    }

    private void systemBars(int background, boolean dark) {
        getWindow().setStatusBarColor(background);
        getWindow().setNavigationBarColor(background);
        int flags = dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (reader != null) {
            flags |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (layer == Layer.TEXT) {
                flags |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                if (!settings.showStatusBar()) flags |= View.SYSTEM_UI_FLAG_FULLSCREEN;
                if (!settings.showNavigationBar()) flags |= View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && reader != null) updateReadingWindow();
    }

    private boolean canAutoRead() {
        return resumed && reader != null && layer == Layer.TEXT && settings.autoRead()
                && !isListeningAudible();
    }

    private boolean isListeningAudible() {
        return listenState != null && (listenState.phase == ReadAloudState.Phase.PLAYING
                || listenState.phase == ReadAloudState.Phase.PREPARING);
    }

    private boolean hasListeningSession() {
        return listenState != null && listenState.isActive();
    }

    private void scheduleAutoRead() {
        clock.removeCallbacks(autoPage);
        if (canAutoRead()) clock.postDelayed(autoPage, settings.autoIntervalMillis());
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (reader != null && layer == Layer.TEXT && settings.volumeTurns()
                && !hasListeningSession()
                && (key == KeyEvent.KEYCODE_VOLUME_DOWN || key == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                reader.turnPage(key == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (pending != null) {
            pending.cancel();
            pending = null;
            pendingListenBook = null;
            restoreLayer = Layer.TEXT;
            restoreSettingsPage = "main";
            showShelf();
        } else if (layer == Layer.SETTINGS) {
            if (!settings.back()) showLayer(Layer.MENU);
        } else if (layer != Layer.TEXT) {
            showLayer(Layer.TEXT);
        } else if (reader != null) {
            showShelf();
        } else if (shelf == null || !shelf.handleBack()) {
            super.onBackPressed();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (sourceJob != null) sourceJob.deliver();
        scheduleAutoRead();
    }

    @Override protected void onStart() {
        super.onStart();
        bindReadAloud();
    }

    @Override protected void onStop() {
        unbindReadAloud();
        super.onStop();
    }

    @Override protected void onPause() {
        resumed = false;
        settings.stopAutoRead();
        clock.removeCallbacks(autoPage);
        if (reader != null) reader.flushPosition();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("stateVersion", 1);
        state.putBoolean("importingSource", sourceJob != null);
        state.putString("readerLayer", layer.name());
        state.putString("settingsPage", settings.page());
        state.putBoolean("listenIntentConsumed", listenIntentConsumed);
        if (errorDialog != null && errorDialog.isShowing()) {
            state.putString("error", errorDetails);
            state.putBoolean("importError", importError);
        }
        super.onSaveInstanceState(state);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        // Restore controls across rotations, but start a fresh reading session with text alone.
        return new Retained(pending, search, sourceJob);
    }

    private void closeReader() {
        if (screen != null) screen.setOnApplyWindowInsetsListener(null);
        clock.removeCallbacks(autoPage);
        settings.stopAutoRead();
        settings.restorePage("main");
        layer = Layer.TEXT;
        settingsPanel = null;
        directory = null;
        listenPanel = null;
        if (reader != null) {
            reader.close();
            settings.applyWindow(this, false);
            setCutoutMode(false);
        }
        reader = null;
        current = null;
        screen = null;
        menu = null;
    }

    @Override protected void onDestroy() {
        unbindReadAloud();
        search.attach(null);
        if (!isChangingConfigurations()) search.cancel();
        if (pending != null) {
            pending.detach(this);
            if (!isChangingConfigurations()) pending.cancel();
        }
        if (errorDialog != null) errorDialog.dismiss();
        if (sourceJob != null) {
            sourceJob.owner = null;
            if (!isChangingConfigurations()) sourceJob.interrupt();
        }
        if (sourceProgress != null) sourceProgress.dismiss();
        closeReader();
        super.onDestroy();
    }

    private void message(String value) { Ui.feedback(getWindow().getDecorView(), settings, value); }

    private interface BookJob { Book run() throws IOException; }

    private static final class Retained {
        final PendingBook work;
        final ShelfSearch search;
        final SourceFileJob sourceJob;
        Retained(PendingBook work, ShelfSearch search, SourceFileJob sourceJob) {
            this.work = work;
            this.search = search;
            this.sourceJob = sourceJob;
        }
    }

    private static final class SourceFileJob extends Thread {
        private final Context app;
        private final Uri uri;
        private MainActivity owner;
        private boolean finished;
        private String error;
        private NovelSearch.ImportResult result;

        SourceFileJob(Context app, Uri uri) {
            super("jiyue-source-import");
            this.app = app;
            this.uri = uri;
        }

        @Override public void run() {
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("无法读取所选文件，请重新选择。");
                String json = SourceImportText.read(in);
                if (!isInterrupted()) result = NovelSearch.importSources(app, json);
            } catch (SecurityException e) {
                error = "无法访问所选文件，请重新选择。";
            } catch (IOException | IllegalArgumentException e) {
                error = e.getLocalizedMessage();
            } catch (RuntimeException e) {
                error = "无法读取或保存书源，请重试。";
            }
            new Handler(Looper.getMainLooper()).post(() -> {
                finished = true;
                deliver();
            });
        }

        void deliver() {
            if (!finished || owner == null || !owner.resumed || owner.isFinishing() || owner.isDestroyed()) return;
            MainActivity target = owner;
            owner = null;
            target.sourceJob = null;
            target.sourceProgress.dismiss();
            target.sourceProgress = null;
            if (result != null) target.shelf.sources.showImportResult(result);
            else target.shelf.sources.showImportError(error == null ? "无法读取所选书源文件。" : error);
        }
    }

    /** Keeps an in-flight import attached to the replacement activity after a rotation. */
    private static final class PendingBook {
        final boolean importing;
        final NovelSearch.Hit hit;
        int done, total;
        private final Handler main = new Handler(Looper.getMainLooper());
        private MainActivity owner;
        private Thread worker;
        private boolean finished;
        Book book;
        String error;

        PendingBook(boolean importing, NovelSearch.Hit hit) { this.importing = importing; this.hit = hit; }

        void progress(int completed, int chapters) {
            main.post(() -> {
                done = completed;
                total = chapters;
                if (owner != null && owner.downloadView != null) owner.downloadView.progress(done, total);
            });
        }

        void attach(MainActivity activity) { owner = activity; deliver(); }
        void detach(MainActivity activity) { if (owner == activity) owner = null; }

        void cancel() {
            owner = null;
            if (worker != null) worker.interrupt();
        }

        void start(BookJob job) {
            worker = new Thread(() -> {
                try {
                    Book result = job.run();
                    main.post(() -> complete(result, null));
                } catch (IOException e) {
                    String detail = e.getMessage();
                    main.post(() -> complete(null, detail == null ? fallbackError() : detail));
                } catch (RuntimeException e) {
                    main.post(() -> complete(null, fallbackError()));
                }
            }, "jiyue-library");
            worker.start();
        }

        private String fallbackError() {
            return hit == null ? "文件读取失败，请重新选择。" : "未能从该书源下载，请重试或选择其他来源。";
        }

        private void complete(Book result, String detail) {
            book = result;
            error = detail;
            finished = true;
            deliver();
        }

        private void deliver() {
            if (!finished || owner == null || owner.isFinishing() || owner.isDestroyed()) return;
            MainActivity activity = owner;
            owner = null;
            activity.finishWork(this);
        }
    }
}
