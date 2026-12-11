package com.jiyue.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import android.widget.Toast;

import java.io.IOException;

public final class MainActivity extends Activity {
    private static final int PICK_BOOK = 41;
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
    private enum Layer { TEXT, MENU, SETTINGS, DIRECTORY }
    private Layer layer = Layer.TEXT;
    private Layer restoreLayer = Layer.TEXT;
    private String restoreSettingsPage = "main";
    private AlertDialog errorDialog;
    private String errorDetails;
    private boolean importError;
    private PendingBook pending;
    private int chapter;
    private float progress;
    private boolean resumed;
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable autoPage = new Runnable() {
        @Override public void run() {
            if (!canAutoRead()) return;
            if (!reader.turnPage(1)) settings.stopAutoRead();
            scheduleAutoRead();
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        library = new Library(this);
        settings = new ReadingSettings(this);
        Retained previous = (Retained) getLastNonConfigurationInstance();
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
        } else if (!library.active().isEmpty()) {
            openStored(library.active());
        } else {
            showShelf();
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
        if (request != PICK_BOOK || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        Context app = getApplicationContext();
        startWork(true, () -> BookImporter.importBook(app, uri));
    }

    private void openStored(String id) {
        Context app = getApplicationContext();
        startWork(false, () -> Book.load(app, id));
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
            showShelf();
            showError(work.importing, work.error);
            return;
        }
        search.cancel();
        downloadView = null;
        openReader(work.book);
    }

    private void showError(boolean importing, String details) {
        importError = importing;
        errorDetails = details;
        errorDialog = new AlertDialog.Builder(this)
                .setTitle(importing ? "导入失败" : "打开失败")
                .setMessage(details)
                .setPositiveButton("重新选择文件", (dialog, which) -> pickBook())
                .setNegativeButton("返回书架", null).show();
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
            }
            @Override public void onBookProgress(float bookFraction) {
                progress = bookFraction;
                menu.setPosition(chapter, progress);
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
        return resumed && reader != null && layer == Layer.TEXT && settings.autoRead();
    }

    private void scheduleAutoRead() {
        clock.removeCallbacks(autoPage);
        if (canAutoRead()) clock.postDelayed(autoPage, settings.autoIntervalMillis());
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (reader != null && layer == Layer.TEXT && settings.volumeTurns()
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
        scheduleAutoRead();
    }

    @Override protected void onPause() {
        resumed = false;
        settings.stopAutoRead();
        clock.removeCallbacks(autoPage);
        if (reader != null) reader.flushPosition();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("readerLayer", layer.name());
        state.putString("settingsPage", settings.page());
        if (errorDialog != null && errorDialog.isShowing()) {
            state.putString("error", errorDetails);
            state.putBoolean("importError", importError);
        }
        super.onSaveInstanceState(state);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        // Restore controls across rotations, but start a fresh reading session with text alone.
        return new Retained(pending, search);
    }

    private void closeReader() {
        if (screen != null) screen.setOnApplyWindowInsetsListener(null);
        clock.removeCallbacks(autoPage);
        settings.stopAutoRead();
        settings.restorePage("main");
        layer = Layer.TEXT;
        settingsPanel = null;
        directory = null;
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
        search.attach(null);
        if (!isChangingConfigurations()) search.cancel();
        if (pending != null) {
            pending.detach(this);
            if (!isChangingConfigurations()) pending.cancel();
        }
        if (errorDialog != null) errorDialog.dismiss();
        closeReader();
        super.onDestroy();
    }

    private void message(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }

    private interface BookJob { Book run() throws IOException; }

    private static final class Retained {
        final PendingBook work;
        final ShelfSearch search;
        Retained(PendingBook work, ShelfSearch search) { this.work = work; this.search = search; }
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
