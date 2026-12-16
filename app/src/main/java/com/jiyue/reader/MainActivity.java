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
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
    private ReadingView openingReader;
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
    private int sourceSwitchRequest;
    private PendingBook pending;
    private SourceFileJob sourceJob;
    private BookRangeDownload.Listener rangeDownloadListener;
    private ActionSheet sourceProgress;
    private int chapter;
    private float progress;
    private boolean resumed;
    private ReadAloudService readAloud;
    private ReadAloudState listenState;
    private boolean readAloudBound;
    private boolean readAloudBindWanted;
    private ReadAloudPanel listenPanel;
    private ReadAloudFloat listenFloat;
    private boolean collapseListenOnPlay;
    private boolean seekPreview;
    private String pendingListenBook;
    private boolean listenIntentConsumed;
    private final ReadAloudService.Client readAloudClient = this::onReadAloudState;
    private final ServiceConnection readAloudConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (!readAloudBindWanted || !(binder instanceof ReadAloudService.LocalBinder)) return;
            ReadAloudService service = ((ReadAloudService.LocalBinder) binder).getService();
            readAloud = service;
            service.selectVoice(ReadAloudPreferences.selectedVoice(MainActivity.this));
            service.addClient(readAloudClient);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            readAloud = null;
            onReadAloudState(ReadAloudState.idle(ReadAloudPreferences.speed(MainActivity.this)));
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
        @Override public void selectVoice(ReadingVoice voice) {
            ReadAloudPreferences.saveSelectedVoice(MainActivity.this, voice);
            if (readAloud != null) readAloud.selectVoice(voice);
            refreshListenPanel();
        }
        @Override public void previewVoice(ReadingVoice voice, Runnable finished) {
            if (readAloud != null) {
                readAloud.previewVoice(voice, finished);
            } else {
                finished.run();
                message("听书服务尚未连接，请稍后再试。");
            }
        }
        @Override public void stopPreview() {
            if (readAloud != null) readAloud.stopPreview();
        }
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
        String listenTarget = listenIntentConsumed ? state.getString("pendingListenBook") : takeOpenListenBook(getIntent());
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
            pendingListenBook = listenTarget;
            showLoading(pending);
            pending.attach(this);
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
                    @Override public void read(NovelSearch.Hit hit) { startOnlineRead(hit); }
                    @Override public void read(NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
                        startOnlineRead(hit, editions);
                    }
                    @Override public void download(NovelSearch.Hit hit) { startDownload(hit); }
                });
        setContentView(shelf);
        search.attach(shelf);
        refreshListenControls();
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
            closeReader();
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
        PendingBook work = new PendingBook(false, hit, false);
        pending = work;
        showLoading(work);
        work.attach(this);
        work.start(() -> NovelDownloader.download(app, hit, work::progress));
    }

    private void startOnlineRead(NovelSearch.Hit hit) {
        startOnlineRead(hit, Collections.singletonList(hit));
    }

    private void startOnlineRead(NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
        startOnlineRead(hit, editions, null, 0);
    }

    private void startOnlineRead(NovelSearch.Hit hit, List<NovelSearch.Hit> editions,
                                 String resumePageLink, int resumePageOffset) {
        if (pending != null) return;
        Context app = getApplicationContext();
        search.stopKeepingResults();
        PendingBook work = new PendingBook(false, hit, true, editions);
        work.pageLink = resumePageLink;
        work.pageOffset = resumePageOffset;
        pending = work;
        showLoading(work);
        work.attach(this);
        work.start(() -> {
            Book book = NovelDownloader.openOnline(app, hit, work);
            try {
                List<NovelSearch.Hit> available = OnlineSourceSwitch.allCandidates(book);
                available.addAll(work.editions);
                OnlineSourceSwitch.saveCandidates(app, book, available);
            }
            catch (IOException ignored) { /* Reading remains available if alternate metadata cannot be saved. */ }
            return book;
        });
    }

    private void showLoading(PendingBook work) {
        closeOpeningPage();
        search.attach(null);
        shelf = null;
        if (listenFloat != null) listenFloat.setVisibility(View.GONE);
        int background = settings.shelfBackground();
        systemBars(background, settings.dark());
        if (work.hit != null) {
            downloadView = new DownloadView(this, settings, work.hit, work.onlineRead, () -> {
                if (pending != work) return;
                work.detach(this);
                pending = null;
                if (work.onlineRead) startOnlineRead(work.hit, work.editions); else startDownload(work.hit);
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
            if (openingReader != null) {
                showOpeningError(work);
                return;
            }
            if (work.onlineRead) {
                boolean hasAlternatives = !OnlineSourceSwitch.initialCandidates(work.hit, work.editions).isEmpty();
                downloadView.failed(work.error,
                        () -> restartPendingRead(work), hasAlternatives ? () -> chooseInitialAlternate(work) : null);
            } else downloadView.failed(work.error);
            return;
        }
        closeOpeningPage();
        pending = null;
        if (work.book == null) {
            pendingListenBook = null;
            showShelf();
            showError(work.importing, work.error);
            return;
        }
        search.cancel();
        downloadView = null;
        if (pendingListenBook != null) {
            if (!pendingListenBook.equals(work.book.id)) {
                library.opened(work.book);
                openStored(pendingListenBook);
                return;
            }
            pendingListenBook = null;
            restoreLayer = Layer.LISTEN;
        }
        openReader(work.book, work);
    }

    private void showOpeningPage(PendingBook work) {
        if (work != pending || openingReader != null || work.pageText == null) return;
        Book page = Book.openingPage(work.pageTitle, work.pageText.length());
        openingReader = new ReadingView(this, page, 0, work.pageOffset, new ReadingView.Listener() {
            @Override public void onPosition(int section, int offset) { work.pageOffset = offset; }
            @Override public void onChapterChanged(int section) { }
            @Override public void onReadError(String error) { message(error); }
            @Override public void onReaderBack() { onBackPressed(); }
            @Override public void onPageTapped() {
                if (work.finished && work.error != null) showOpeningError(work);
                else message("正在加载后续内容…");
            }
        }, work.pageText);
        settings.apply(openingReader);
        openingReader.hideIncompleteProgress();
        settings.applyWindow(this, true);
        setContentView(openingReader);
        systemBars(settings.background(), settings.dark());
    }

    private void showOpeningError(PendingBook work) {
        ActionSheet sheet = new ActionSheet(this, settings, "章节续页读取失败");
        sheet.message(work.hit.source.name + "\n" + work.error);
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "保留当前页", null);
        sheet.action(DialogInterface.BUTTON_NEUTRAL, "重试当前书源", () -> restartPendingRead(work));
        if (!OnlineSourceSwitch.initialCandidates(work.hit, work.editions).isEmpty()) {
            sheet.action(DialogInterface.BUTTON_POSITIVE, "选择其他书源", () -> chooseInitialAlternate(work));
        }
        sheet.show();
    }

    private void closeOpeningPage() {
        if (openingReader == null) return;
        openingReader.close();
        openingReader = null;
        settings.applyWindow(this, false);
    }

    private void restartPendingRead(PendingBook work) {
        if (pending != work) return;
        closeOpeningPage();
        work.detach(this);
        pending = null;
        startOnlineRead(work.hit, work.editions, work.pageLink, work.pageOffset);
    }

    private void chooseInitialAlternate(PendingBook work) {
        if (pending != work) return;
        List<NovelSearch.Hit> choices = OnlineSourceSwitch.initialCandidates(work.hit, work.editions);
        if (choices.isEmpty()) {
            ActionSheet unavailable = new ActionSheet(this, settings, "暂无其他书源");
            unavailable.message("可以重试当前书源，或返回搜索结果重新选择。");
            unavailable.action(DialogInterface.BUTTON_NEGATIVE, "保留当前书源", null);
            unavailable.show();
            return;
        }
        ActionSheet sheet = new ActionSheet(this, settings, "选择其他书源");
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).source.name;
        sheet.choices(labels, selected -> {
            if (pending != work) return;
            NovelSearch.Hit chosen = choices.get(selected);
            work.detach(this);
            pending = null;
            startOnlineRead(chosen, work.editions);
        });
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回原书源", null);
        sheet.show();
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
        openReader(book, null);
    }

    private void openReader(Book book, PendingBook work) {
        library.opened(book);
        current = book;
        int savedChapter = library.chapter(book.id);
        int linkedChapter = book.chapterForLink(library.chapterLink(book.id));
        if (linkedChapter >= 0) savedChapter = linkedChapter;
        chapter = Math.max(0, Math.min(savedChapter, book.chapterCount() - 1));
        int offset = library.offset(book.id);
        String initialText = null;
        if (work != null && work.initialChapter == chapter) {
            initialText = work.initialText;
            if (work.pageLink != null && work.pageLink.equals(book.stableChapterLink(chapter))) {
                offset = work.pageOffset;
            }
        }
        progress = book.bookProgress(chapter, offset / (float) book.chapterLength(chapter));
        screen = new FrameLayout(this);
        reader = new ReadingView(this, book, chapter, offset, new ReadingView.Listener() {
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
            @Override public void onReadError(int failedChapter, int failedOffset, float fraction, String error) {
                settings.stopAutoRead();
                scheduleAutoRead();
                showChapterReadError(book, failedChapter, failedOffset, fraction, error);
            }
            @Override public void onPageTapped() { showLayer(Layer.MENU); }
            @Override public void onReaderBack() { showShelf(); }
            @Override public void onManualDownload() { showManualDownload(); }
        }, initialText, localReadingOnly(restoreLayer));
        screen.addView(reader, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        menu = new ReadingMenu(this, book, new ReadingMenu.Callbacks() {
            @Override public void onShelf() { showShelf(); }
            @Override public void onDismiss() { showLayer(Layer.TEXT); }
            @Override public void onContents() { showLayer(Layer.DIRECTORY); }
            @Override public void onListen() { showLayer(Layer.LISTEN); }
            @Override public void onListenPosition() { jumpToReadAloud(); }
            @Override public void onListenHere() { startListenFromPage(); }
            @Override public void onSeekPreview(boolean showing) {
                seekPreview = showing;
                refreshListenControls();
            }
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

    private void showChapterReadError(Book failedBook, int failedChapter, int failedOffset,
                                      float fraction, String error) {
        if (current != failedBook || reader == null) return;
        List<NovelSearch.Hit> alternatives = OnlineSourceSwitch.candidates(failedBook);
        ActionSheet sheet = new ActionSheet(this, settings, "本章读取失败");
        NovelSearch.Hit currentEdition = OnlineSourceSwitch.currentEditionFor(failedBook);
        String sourceName = currentEdition == null ? "当前书源" : currentEdition.source.name;
        sheet.message(sourceName + "读取失败。\n" + error + "\n保留当前书源，或由你选择另一个书源。");
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "保留当前书源", null);
        sheet.action(DialogInterface.BUTTON_NEUTRAL, "重试当前书源", () -> reader.retryChapter(
                failedChapter, failedOffset, fraction));
        if (!alternatives.isEmpty()) sheet.action(DialogInterface.BUTTON_POSITIVE, "选择书源", () -> chooseAlternateSource(
                failedBook, failedChapter, failedOffset, fraction, alternatives));
        sheet.show();
    }

    private void chooseAlternateSource(Book oldBook, int oldChapter, int oldOffset, float fraction,
                                       List<NovelSearch.Hit> alternatives) {
        if (current != oldBook || reader == null) return;
        String[] labels = new String[alternatives.size()];
        for (int i = 0; i < alternatives.size(); i++) {
            NovelSearch.Hit hit = alternatives.get(i);
            labels[i] = hit.source.name + (hit.latest.isEmpty() ? "" : "\n最新：" + hit.latest);
        }
        ActionSheet sheet = new ActionSheet(this, settings, "选择同书书源");
        sheet.choices(labels, selected -> inspectAlternateSource(oldBook, oldChapter, oldOffset, fraction,
                alternatives.get(selected), alternatives));
        sheet.show();
    }

    private void inspectAlternateSource(Book oldBook, int oldChapter, int oldOffset, float fraction,
                                        NovelSearch.Hit hit, List<NovelSearch.Hit> alternatives) {
        if (current != oldBook || reader == null) return;
        int request = ++sourceSwitchRequest;
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        ActionSheet waiting = new ActionSheet(this, settings, "正在检查书源");
        waiting.message("正在读取目录并验证匹配章节…");
        waiting.show();
        Context app = getApplicationContext();
        Thread worker = new Thread(() -> {
            OnlineSourceSwitch.CandidateBook candidate = null;
            int matchingChapter = -1;
            String body = null;
            String failure = null;
            try {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
                candidate = OnlineSourceSwitch.inspect(app, oldBook, oldChapter, hit);
                if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
                if (candidate.matchingChapters.size() == 1) {
                    matchingChapter = candidate.matchingChapters.get(0);
                    body = OnlineSourceSwitch.verify(candidate, matchingChapter);
                }
            } catch (IOException | RuntimeException e) {
                failure = e.getMessage() == null ? "无法读取备用书源。" : e.getMessage();
            }
            OnlineSourceSwitch.CandidateBook resultBook = candidate;
            int resultChapter = matchingChapter;
            String resultBody = body, resultFailure = failure;
            clock.post(() -> {
                if (request != sourceSwitchRequest || cancelled.get() || current != oldBook || reader == null) return;
                waiting.dismiss();
                if (resultFailure != null || resultBook == null) {
                    showSourceSwitchFailure(oldBook, oldChapter, oldOffset, fraction, alternatives, resultFailure);
                } else if (resultBook.matchingChapters.size() == 1 && resultBody != null) {
                    commitSourceSwitch(oldBook, oldChapter, resultBook.book, resultChapter, oldOffset, fraction,
                            resultBody, alternatives);
                } else {
                    chooseChapterInAlternate(oldBook, oldChapter, oldOffset, fraction, resultBook, alternatives);
                }
            });
        }, "jiyue-source-check");
        waiting.setOnDismissListener(dialog -> {
            cancelled.set(true);
            worker.interrupt();
        });
        worker.start();
    }

    private void chooseChapterInAlternate(Book oldBook, int oldChapter, int oldOffset, float fraction,
                                          OnlineSourceSwitch.CandidateBook candidate,
                                          List<NovelSearch.Hit> alternatives) {
        String[] labels = new String[candidate.book.chapterCount()];
        for (int i = 0; i < labels.length; i++)
            labels[i] = candidate.book.chapterTitle(i) + "  ·  目录第 " + (i + 1) + " 章";
        ActionSheet sheet = new ActionSheet(this, settings, "选择对应章节");
        sheet.choices(labels, selected -> verifyAlternateChapter(oldBook, oldChapter, oldOffset, fraction,
                candidate, selected, alternatives));
        sheet.show();
    }

    private void verifyAlternateChapter(Book oldBook, int oldChapter, int oldOffset, float fraction,
                                        OnlineSourceSwitch.CandidateBook candidate, int selected,
                                        List<NovelSearch.Hit> alternatives) {
        if (current != oldBook || reader == null) return;
        int request = ++sourceSwitchRequest;
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        ActionSheet waiting = new ActionSheet(this, settings, "正在验证章节");
        waiting.message("正文验证通过后才会切换阅读位置。");
        waiting.show();
        Context app = getApplicationContext();
        Thread worker = new Thread(() -> {
            String body = null, failure = null;
            try {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
                body = OnlineSourceSwitch.verify(candidate, selected);
            }
            catch (IOException | RuntimeException e) {
                failure = e.getMessage() == null ? "所选章节无法读取。" : e.getMessage();
            }
            String resultBody = body, resultFailure = failure;
            clock.post(() -> {
                if (request != sourceSwitchRequest || cancelled.get() || current != oldBook || reader == null) return;
                waiting.dismiss();
                if (resultFailure != null) {
                    showSourceSwitchFailure(oldBook, oldChapter, oldOffset, fraction, alternatives, resultFailure);
                } else {
                    commitSourceSwitch(oldBook, oldChapter, candidate.book, selected, oldOffset, fraction,
                            resultBody, alternatives);
                }
            });
        }, "jiyue-source-verify");
        waiting.setOnDismissListener(dialog -> {
            cancelled.set(true);
            worker.interrupt();
        });
        worker.start();
    }

    private void showSourceSwitchFailure(Book oldBook, int oldChapter, int oldOffset, float fraction,
                                         List<NovelSearch.Hit> alternatives, String detail) {
        if (current != oldBook || reader == null) return;
        ActionSheet sheet = new ActionSheet(this, settings, "换源失败");
        sheet.message((detail == null || detail.isEmpty() ? "无法完成换源。" : detail)
                + "\n原书和阅读位置已保留。");
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回原文", null);
        sheet.action(DialogInterface.BUTTON_POSITIVE, "再选书源", () -> chooseAlternateSource(
                oldBook, oldChapter, oldOffset, fraction, alternatives));
        sheet.show();
    }

    private void commitSourceSwitch(Book oldBook, int oldChapter, Book nextBook, int nextChapter, int oldOffset,
                                    float requestedFraction, String verifiedBody,
                                    List<NovelSearch.Hit> alternatives) {
        if (current != oldBook || reader == null || verifiedBody == null) return;
        try { OnlineSourceSwitch.saveCandidates(this, nextBook, OnlineSourceSwitch.allCandidates(oldBook)); }
        catch (IOException e) {
            showSourceSwitchFailure(oldBook, oldChapter, oldOffset, requestedFraction, alternatives, e.getMessage());
            return;
        }
        int offset = requestedFraction >= 0f
                ? Math.round(verifiedBody.length() * Math.max(0f, Math.min(1f, requestedFraction)))
                : Math.max(0, Math.min(verifiedBody.length(), oldOffset));
        float fraction = verifiedBody.isEmpty() ? 0f : offset / (float) verifiedBody.length();
        String group = library.groupOf(oldBook.id);
        boolean pinned = library.isPinned(oldBook.id);
        library.opened(nextBook);
        if (library.format(nextBook.id).isEmpty()) library.setFormat(nextBook.id, "在线");
        library.savePosition(nextBook, nextChapter, offset, nextBook.bookProgress(nextChapter, fraction));
        if (!Library.UNGROUPED.equals(group)) library.moveBooks(Collections.singletonList(nextBook.id), group);
        if (pinned) library.setPinned(nextBook.id, true);
        closeReader();
        openReader(nextBook);
    }

    private void showManualDownload() {
        if (current == null) return;
        ActionSheet sheet = new ActionSheet(this, settings, "下载到本地");
        int currentChapter = Math.max(0, Math.min(chapter, current.chapterCount() - 1));
        BookRangeDownload.Snapshot downloadState = BookRangeDownload.snapshot(current.id);
        String status = downloadState == null ? "" : downloadState.running
                ? "\n后台进度：" + downloadState.finished + "/" + downloadState.total + " 章"
                : downloadState.error != null ? "\n上次未完成：" + downloadState.error
                : downloadState.total > 0 ? "\n已完成：" + downloadState.finished + "/" + downloadState.total + " 章" : "";
        sheet.message("选择下载范围\n全本：共 " + current.chapterCount() + " 章\n从当前章开始：第 "
                + (currentChapter + 1) + " 章至第 " + current.chapterCount() + " 章" + status);
        sheet.action(android.content.DialogInterface.BUTTON_NEGATIVE, "取消", null);
        sheet.action(android.content.DialogInterface.BUTTON_NEUTRAL, "从当前章下载", () ->
                downloadInBackground(current, currentChapter, current.chapterCount() - 1));
        sheet.action(android.content.DialogInterface.BUTTON_POSITIVE, "下载全本", () ->
                downloadInBackground(current, 0, current.chapterCount() - 1));
        sheet.show();
    }

    private void downloadInBackground(Book book, int first, int last) {
        if (!book.isOnline()) {
            message("这本书已是本地版本。");
            return;
        }
        String bookId = book.id;
        WeakReference<MainActivity> owner = new WeakReference<>(this);
        rangeDownloadListener = state -> {
            MainActivity activity = owner.get();
            if (activity == null || activity.current == null || !activity.current.id.equals(bookId)) return;
            if (state.running) return;
            activity.message(state.error == null ? "章节已下载到本地。"
                    : "下载未完成，可重试。" + state.error);
        };
        try {
            BookRangeDownload.Snapshot state = BookRangeDownload.request(getApplicationContext(), bookId,
                    book.chapterCount(), first, last, rangeDownloadListener);
            if (state.running) message("后台下载已开始，离开阅读页后仍会继续。");
        } catch (IOException e) {
            message("下载未开始。" + e.getMessage());
        }
    }

    private void showLayer(Layer next) {
        if (next != layer) collapseListenOnPlay = false;
        if (next != Layer.MENU) seekPreview = false;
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
        reader.setLocalOnly(localReadingOnly(layer));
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
        refreshListenControls();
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
        if (listenFloat != null && listenFloat.getVisibility() == View.VISIBLE) {
            listenFloat.position(layer == Layer.MENU, safeLeft, safeTop, safeRight, safeBottom);
        }
        if (directory != null) directory.setPadding(safeLeft, safeTop, safeRight, safeBottom);
        if (listenPanel != null) listenPanel.setSafeInsets(safeLeft, safeTop, safeRight, safeBottom);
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
        collapseListenOnPlay = layer == Layer.LISTEN || layer == Layer.MENU;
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
        reader.goToOffset(state.chapter, state.sentenceStart());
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

    private boolean localReadingOnly(Layer visibleLayer) {
        return visibleLayer == Layer.LISTEN || (current != null && hasListeningSession()
                && listenState.isFor(current.id));
    }

    private void onReadAloudState(ReadAloudState state) {
        listenState = state;
        if (collapseListenOnPlay && current != null && state.isFor(current.id)) {
            if (state.phase == ReadAloudState.Phase.PLAYING) {
                showLayer(Layer.TEXT);
                return;
            }
            if (state.phase == ReadAloudState.Phase.ERROR && layer == Layer.MENU) {
                showLayer(Layer.LISTEN);
                return;
            }
        }
        if (state.phase != ReadAloudState.Phase.PREPARING) collapseListenOnPlay = false;
        if (reader != null) reader.setLocalOnly(localReadingOnly(layer));
        if (layer == Layer.LISTEN) refreshListenPanel();
        refreshListenControls();
        clock.removeCallbacks(autoPage);
        if (layer == Layer.TEXT && resumed) scheduleAutoRead();
    }

    private void refreshListenControls() {
        boolean active = hasListeningSession();
        if (reader != null) reader.setReadAloudState(listenState, resumed && layer == Layer.TEXT);
        if (menu != null) menu.setListeningToBook(active && current != null && listenState.isFor(current.id));
        if (!active) {
            if (listenFloat != null && listenFloat.getParent() instanceof ViewGroup) {
                ((ViewGroup) listenFloat.getParent()).removeView(listenFloat);
            }
            listenFloat = null;
            return;
        }
        boolean show = pending == null && (shelf != null || (reader != null
                && (layer == Layer.TEXT || (layer == Layer.MENU && !seekPreview))));
        if (!show) {
            if (listenFloat != null) listenFloat.setVisibility(View.GONE);
            return;
        }
        if (listenFloat == null) {
            listenFloat = new ReadAloudFloat(this, () -> openListenPanelFor(listenState.bookId),
                    this::toggleReadAloud, listenActions::stop);
        }
        if (listenFloat.getParent() == null) {
            addContentView(listenFloat, new FrameLayout.LayoutParams(
                    Ui.dp(this, ReadAloudFloat.WIDTH_DP), Ui.dp(this, 48), Gravity.LEFT | Gravity.BOTTOM));
        }
        listenFloat.bind(listenState, settings);
        listenFloat.setVisibility(View.VISIBLE);
        if (menu == null) {
            listenFloat.position(false, 0, 0, 0, 0);
        } else {
            listenFloat.position(layer == Layer.MENU, menu.getPaddingLeft(), menu.getPaddingTop(),
                    menu.getPaddingRight(), menu.getPaddingBottom());
        }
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
        refreshListenControls();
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
        if (listenPanel != null) listenPanel.closeVoicePicker();
        unbindReadAloud();
        super.onStop();
    }

    @Override protected void onPause() {
        resumed = false;
        if (reader != null) reader.setReadAloudState(listenState, false);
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
        state.putString("pendingListenBook", pendingListenBook);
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
        closeOpeningPage();
        if (screen != null) screen.setOnApplyWindowInsetsListener(null);
        clock.removeCallbacks(autoPage);
        settings.stopAutoRead();
        settings.restorePage("main");
        layer = Layer.TEXT;
        collapseListenOnPlay = false;
        seekPreview = false;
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
    private static final class PendingBook implements NovelDownloader.Opening {
        final boolean importing;
        final NovelSearch.Hit hit;
        final boolean onlineRead;
        final List<NovelSearch.Hit> editions;
        int done, total;
        private final Handler main = new Handler(Looper.getMainLooper());
        private MainActivity owner;
        private Thread worker;
        private boolean finished;
        Book book;
        String error;
        int initialChapter = -1, pageOffset;
        String initialText, pageTitle, pageLink, pageText;
        private WeakReference<MainActivity> readerOwner;

        PendingBook(boolean importing, NovelSearch.Hit hit) { this(importing, hit, false, Collections.emptyList()); }
        PendingBook(boolean importing, NovelSearch.Hit hit, boolean onlineRead) {
            this(importing, hit, onlineRead,
                    hit == null ? Collections.emptyList() : Collections.singletonList(hit));
        }
        PendingBook(boolean importing, NovelSearch.Hit hit, boolean onlineRead, List<NovelSearch.Hit> editions) {
            this.importing = importing; this.hit = hit; this.onlineRead = onlineRead;
            this.editions = new ArrayList<>(editions);
        }

        void progress(int completed, int chapters) {
            main.post(() -> {
                done = completed;
                total = chapters;
                if (owner != null && owner.downloadView != null) owner.downloadView.progress(done, total);
            });
        }

        @Override public void firstPage(String link, String title, String text, int offset) {
            main.post(() -> {
                if (finished || pageText != null) return;
                if (!link.equals(pageLink)) pageOffset = offset;
                pageLink = link;
                pageTitle = title;
                pageText = text;
                if (owner != null) owner.showOpeningPage(this);
            });
        }

        @Override public void ready(Book result, int chapter, String text) {
            main.post(() -> {
                initialChapter = chapter;
                initialText = text;
                complete(result, null);
            });
        }

        @Override public void cacheFailed(Book result) {
            main.post(() -> {
                MainActivity activity = readerOwner == null ? null : readerOwner.get();
                if (activity != null && result == activity.current && !activity.isDestroyed()) {
                    activity.message("本章已打开，但未能保存到本机。");
                }
            });
        }

        void attach(MainActivity activity) {
            owner = activity;
            if (pageText != null && book == null) activity.showOpeningPage(this);
            deliver();
        }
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
            if (finished) return;
            book = result;
            error = detail;
            finished = true;
            deliver();
        }

        private void deliver() {
            if (!finished || owner == null || owner.isFinishing() || owner.isDestroyed()) return;
            MainActivity activity = owner;
            owner = null;
            if (onlineRead && book != null) readerOwner = new WeakReference<>(activity);
            activity.finishWork(this);
        }
    }
}
