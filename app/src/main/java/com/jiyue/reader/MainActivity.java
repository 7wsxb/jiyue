package com.jiyue.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.IOException;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int PICK_BOOK = 41;
    private Library library;
    private ShelfView shelf;
    private ShelfSearch search;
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
    private SourceSwitchController sourceSwitch;
    private BookOpeningController opening;
    private SourceFileJob sourceJob;
    private BookRangeDownload.Listener rangeDownloadListener;
    private ActionSheet sourceProgress;
    private int chapter;
    private float progress;
    private boolean resumed;
    private ReadAloudController readAloudClient;
    private ReadAloudPanel listenPanel;
    private ReadAloudFloat listenFloat;
    private boolean startingFromMenu, restoreListenText;
    private boolean seekPreview;
    private String pendingListenBook;
    private boolean listenIntentConsumed;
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
        createControllers();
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
            restoreListenText = state.getBoolean("listenText");
            restoreSettingsPage = state.getString("settingsPage", "main");
        }
        if (previous != null && previous.work != null) {
            pendingListenBook = listenTarget;
            opening.attach(previous.work);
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

    private void createControllers() {
        opening = new BookOpeningController(this, settings, new BookOpeningController.Host() {
            @Override public void showLoading(View view, boolean preview) {
                search.attach(null);
                shelf = null;
                if (listenFloat != null) listenFloat.setVisibility(View.GONE);
                systemBars(preview ? settings.background() : settings.shelfBackground(), settings.dark());
                setContentView(view);
            }
            @Override public void finishOpening(PendingBook task) { finishWork(task); }
            @Override public void cacheFailed(Book book) {
                if (current == book && !isDestroyed()) message("本章已打开，但未能保存到本机。");
            }
        });
        readAloudClient = new ReadAloudController(this, library, new ReadAloudController.Host() {
            @Override public Book currentBook() { return current; }
            @Override public ReadingView.VisiblePosition visiblePosition() {
                return reader == null ? null : reader.visiblePosition();
            }
            @Override public void playbackChanged(ReadAloudState state, boolean startedHere) {
                if (startedHere) startingFromMenu = layer == Layer.MENU;
                onReadAloudState(state);
            }
            @Override public void showText() { showLayer(Layer.TEXT); }
            @Override public void jumpTo(int chapter, int offset) {
                showText();
                reader.goToOffset(chapter, offset);
            }
            @Override public void shelf() {
                addOrVisitShelf();
                refreshListenPanel();
            }
            @Override public void message(String text) { MainActivity.this.message(text); }
        });
    }

    private void showShelf() {
        closeReader();
        library.backToShelf();
        systemBars(settings.shelfBackground(), settings.dark());
        shelf = new ShelfView(this, library, settings, this::pickBook, this::openStored,
                new ShelfView.OnlineActions() {
                    @Override public void search(String term) { search.submit(term); }
                    @Override public void cancelSearch() { search.cancel(); }
                    @Override public void read(NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
                        if (opening.busy()) return;
                        search.stopKeepingResults();
                        opening.attach(PendingBook.online(MainActivity.this, hit, editions));
                    }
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
        if (current != null && current.id.equals(bookId) && !opening.busy()) {
            showLayer(Layer.LISTEN);
        } else if (opening.busy()) {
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
        if (request == SourceManager.PICK_SOURCE) {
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
        if (!opening.busy()) opening.attach(PendingBook.document(this, data.getData()));
    }

    private void openStored(String id) {
        if (!opening.busy()) opening.attach(PendingBook.stored(this, id));
    }

    private void attachSourceImport(SourceFileJob job) {
        sourceJob = job;
        sourceProgress = new ActionSheet(this, settings, "正在导入书源");
        sourceProgress.message("正在读取书源文件并检查重复地址…");
        sourceProgress.setCancelable(false);
        sourceProgress.show();
        if (resumed) job.attach(this::finishSourceImport);
    }

    private void finishSourceImport(NovelSearch.ImportResult result, String error) {
        sourceJob = null;
        sourceProgress.dismiss();
        sourceProgress = null;
        if (isFinishing() || isDestroyed()) return;
        if (shelf == null) {
            message(result == null ? error : "已导入 " + result.added + " 个书源。");
        } else if (result != null) {
            shelf.sources.showImportResult(result);
        } else {
            shelf.sources.showImportError(error);
        }
    }

    private void finishWork(PendingBook work) {
        if (work.book == null) {
            pendingListenBook = null;
            showShelf();
            showError(work.importing, work.error);
            return;
        }
        search.cancel();
        library.opened(work.book, work.importing);
        if (pendingListenBook != null) {
            if (!pendingListenBook.equals(work.book.id)) {
                openStored(pendingListenBook);
                return;
            }
            pendingListenBook = null;
            restoreLayer = Layer.LISTEN;
        }
        openReader(work.readingStart(library));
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

    private void openReader(ReadingStart start) {
        Book book = start.book;
        current = book;
        chapter = start.chapter;
        progress = start.progress();
        screen = new FrameLayout(this);
        reader = new ReadingView(this, book, chapter, start.offset, new ReadingView.Listener() {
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
        }, start.text, localReadingOnly(restoreLayer));
        screen.addView(reader, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        menu = new ReadingMenu(this, book, new ReadingMenu.Callbacks() {
            @Override public void onShelf() { showShelf(); }
            @Override public void onDownload() { showManualDownload(); }
            @Override public void onShelfAction() { addOrVisitShelf(); }
            @Override public void onDismiss() { showLayer(Layer.TEXT); }
            @Override public void onContents() { showLayer(Layer.DIRECTORY); }
            @Override public void onListen() { showLayer(Layer.LISTEN); }
            @Override public void onListenPosition() { readAloudClient.jump(); }
            @Override public void onListenHere() { readAloudClient.startFromPage(); }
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
        if (book.isOnline()) {
            rangeDownloadListener = state -> {
                if (current != book || state.running) return;
                refreshReadingMenuActions();
                message(state.error == null ? "章节已下载到本地。" : "下载未完成，可重试。" + state.error);
            };
            BookRangeDownload.listenIfRunning(book.id, rangeDownloadListener);
        }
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
        if (sourceSwitch != null) sourceSwitch.close();
        sourceSwitch = new SourceSwitchController(this, settings, failedBook, failedChapter, failedOffset, fraction,
                () -> reader.retryChapter(failedChapter, failedOffset, fraction), start -> {
                    library.openAlternate(failedBook, start);
                    closeReader();
                    openReader(start);
                });
        sourceSwitch.show(error);
    }

    private void addOrVisitShelf() {
        if (!library.onShelf(current.id)) {
            library.opened(current);
            refreshReadingMenuActions();
            return;
        }
        String selected = library.selectedGroup();
        if (!Library.ALL.equals(selected) && !selected.equals(library.groupOf(current.id))) {
            library.selectGroup(Library.ALL);
        }
        showShelf();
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

    private void refreshReadingMenuActions() {
        if (menu == null || current == null) return;
        boolean downloaded = "离线".equals(library.format(current.id));
        boolean visible = current.isOnline() || downloaded;
        BookRangeDownload.Snapshot state = BookRangeDownload.snapshot(current.id);
        menu.setBookActions(visible, visible && library.onShelf(current.id), downloaded,
                state != null && state.running);
    }

    private void downloadInBackground(Book book, int first, int last) {
        if (!book.isOnline()) {
            message("这本书已是本地版本。");
            return;
        }
        try {
            BookRangeDownload.Snapshot state = BookRangeDownload.request(getApplicationContext(), book.id,
                    book.chapterCount(), first, last, rangeDownloadListener);
            refreshReadingMenuActions();
            if (state.running) message("后台下载已开始，离开阅读页后仍会继续。");
        } catch (IOException e) {
            message("下载未开始。" + e.getMessage());
        }
    }

    private void showLayer(Layer next) {
        if (next != layer) startingFromMenu = false;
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
        if (toolsVisible) refreshReadingMenuActions();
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
            listenPanel = new ReadAloudPanel(this, settings, current, readAloudClient);
            listenPanel.setFollowing(restoreListenText);
            restoreListenText = false;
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
        Library.ListenBookmark bookmark = library.listenBookmark(current.id);
        ReadingView.VisiblePosition visible = reader.visiblePosition();
        listenPanel.render(readAloudClient.state(), bookmark, visible == null ? chapter : visible.chapter,
                visible == null ? "" : visible.sentence, visible != null, library.onShelf(current.id));
    }

    private boolean localReadingOnly(Layer visibleLayer) {
        return visibleLayer == Layer.LISTEN || (current != null && readAloudClient.state().isActive()
                && readAloudClient.state().isFor(current.id));
    }

    private void onReadAloudState(ReadAloudState state) {
        if (startingFromMenu && current != null && state.isFor(current.id)) {
            if (state.phase == ReadAloudState.Phase.PLAYING) {
                showLayer(Layer.TEXT);
                return;
            }
            if (state.phase == ReadAloudState.Phase.ERROR && layer == Layer.MENU) {
                showLayer(Layer.LISTEN);
                return;
            }
        }
        if (state.phase != ReadAloudState.Phase.PREPARING) startingFromMenu = false;
        if (reader != null) reader.setLocalOnly(localReadingOnly(layer));
        if (layer == Layer.LISTEN) refreshListenPanel();
        refreshListenControls();
        clock.removeCallbacks(autoPage);
        if (layer == Layer.TEXT && resumed) scheduleAutoRead();
    }

    private void refreshListenControls() {
        ReadAloudState state = readAloudClient.state();
        boolean active = state.isActive();
        if (reader != null) reader.setReadAloudState(state, resumed && layer == Layer.TEXT);
        if (menu != null) menu.setListeningToBook(active && current != null && state.isFor(current.id));
        if (!active) {
            if (listenFloat != null && listenFloat.getParent() instanceof ViewGroup) {
                ((ViewGroup) listenFloat.getParent()).removeView(listenFloat);
            }
            listenFloat = null;
            return;
        }
        boolean show = !opening.busy() && (shelf != null || (reader != null
                && (layer == Layer.TEXT || (layer == Layer.MENU && !seekPreview))));
        if (!show) {
            if (listenFloat != null) listenFloat.setVisibility(View.GONE);
            return;
        }
        if (listenFloat == null) {
            listenFloat = new ReadAloudFloat(this, () -> openListenPanelFor(readAloudClient.state().bookId),
                    readAloudClient::toggle, readAloudClient::stop);
        }
        if (listenFloat.getParent() == null) {
            addContentView(listenFloat, new FrameLayout.LayoutParams(
                    Ui.dp(this, ReadAloudFloat.WIDTH_DP), Ui.dp(this, 48), Gravity.LEFT | Gravity.BOTTOM));
        }
        listenFloat.bind(state, settings);
        listenFloat.setVisibility(View.VISIBLE);
        if (menu == null) {
            listenFloat.position(false, 0, 0, 0, 0);
        } else {
            listenFloat.position(layer == Layer.MENU, menu.getPaddingLeft(), menu.getPaddingTop(),
                    menu.getPaddingRight(), menu.getPaddingBottom());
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
        if (listenPanel != null) systemBars(Color.TRANSPARENT, true);
        else systemBars(settings.background(), settings.dark());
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
                && !readAloudClient.state().isPlayingOrPreparing();
    }

    private void scheduleAutoRead() {
        clock.removeCallbacks(autoPage);
        if (canAutoRead()) clock.postDelayed(autoPage, settings.autoIntervalMillis());
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (reader != null && layer == Layer.TEXT && settings.volumeTurns()
                && !readAloudClient.state().isActive()
                && (key == KeyEvent.KEYCODE_VOLUME_DOWN || key == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                reader.turnPage(key == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (opening.busy()) {
            opening.cancel();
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
        if (sourceJob != null) sourceJob.attach(this::finishSourceImport);
        scheduleAutoRead();
    }

    @Override protected void onStart() {
        super.onStart();
        readAloudClient.bind();
    }

    @Override protected void onStop() {
        if (listenPanel != null) listenPanel.closeVoicePicker();
        readAloudClient.unbind();
        super.onStop();
    }

    @Override protected void onPause() {
        resumed = false;
        if (sourceJob != null) sourceJob.detach();
        if (reader != null) reader.setReadAloudState(readAloudClient.state(), false);
        settings.stopAutoRead();
        clock.removeCallbacks(autoPage);
        if (reader != null) reader.flushPosition();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("stateVersion", 1);
        state.putBoolean("importingSource", sourceJob != null);
        state.putString("readerLayer", layer.name());
        state.putBoolean("listenText", listenPanel != null && listenPanel.isFollowing());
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
        return new Retained(opening.pending(), search, sourceJob);
    }

    private void closeReader() {
        if (sourceSwitch != null) sourceSwitch.close();
        sourceSwitch = null;
        if (screen != null) screen.setOnApplyWindowInsetsListener(null);
        clock.removeCallbacks(autoPage);
        settings.stopAutoRead();
        settings.restorePage("main");
        layer = Layer.TEXT;
        startingFromMenu = false;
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
        rangeDownloadListener = null;
        screen = null;
        menu = null;
    }

    @Override protected void onDestroy() {
        readAloudClient.unbind();
        search.attach(null);
        if (!isChangingConfigurations()) search.cancel();
        if (opening.busy()) {
            if (isChangingConfigurations()) opening.detach();
            else opening.cancel();
        }
        if (errorDialog != null) errorDialog.dismiss();
        if (sourceJob != null) {
            sourceJob.detach();
            if (!isChangingConfigurations()) sourceJob.interrupt();
        }
        if (sourceProgress != null) sourceProgress.dismiss();
        closeReader();
        super.onDestroy();
    }

    private void message(String value) { Ui.feedback(getWindow().getDecorView(), settings, value); }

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
}
