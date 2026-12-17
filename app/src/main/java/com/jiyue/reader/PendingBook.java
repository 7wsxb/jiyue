package com.jiyue.reader;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A single opening attempt retained across rotation. All delivery and preview state lives on main. */
final class PendingBook implements NovelDownloader.Opening {
    interface Listener {
        void preview(PendingBook task);
        void finished(PendingBook task);
        void cacheFailed(Book book);
    }

    private interface Job { Book run() throws IOException; }

    final boolean importing;
    final NovelSearch.Hit hit;
    final List<NovelSearch.Hit> editions;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    private WeakReference<Listener> reader;
    private Thread worker;
    private boolean finished, delivered, cancelled, cacheFailed;
    private int initialChapter = -1;
    private String initialText, pageLink;
    int pageOffset;
    String pageTitle, pageText;
    Book book;
    String error;

    private PendingBook(boolean importing, NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
        this.importing = importing;
        this.hit = hit;
        this.editions = Collections.unmodifiableList(new ArrayList<>(editions));
    }

    static PendingBook stored(Context context, String id) {
        Context app = context.getApplicationContext();
        return new PendingBook(false, null, Collections.emptyList()).start(() -> Book.load(app, id));
    }

    static PendingBook document(Context context, Uri uri) {
        Context app = context.getApplicationContext();
        return new PendingBook(true, null, Collections.emptyList()).start(() -> BookImporter.importBook(app, uri));
    }

    static PendingBook online(Context context, NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
        return new PendingBook(false, hit, editions).openOnline(context.getApplicationContext());
    }

    PendingBook retry(Context context) {
        PendingBook next = new PendingBook(false, hit, editions);
        next.pageLink = pageLink;
        next.pageOffset = pageOffset;
        return next.openOnline(context.getApplicationContext());
    }

    private PendingBook openOnline(Context app) {
        return start(() -> {
            Book result = NovelDownloader.openOnline(app, hit, this);
            try {
                List<NovelSearch.Hit> available = OnlineSourceSwitch.allCandidates(result);
                available.addAll(editions);
                OnlineSourceSwitch.saveCandidates(result, available);
            } catch (IOException ignored) { /* Alternate metadata is optional on first open. */ }
            return result;
        });
    }

    private PendingBook start(Job job) {
        worker = new Thread(() -> {
            try {
                Book result = job.run();
                main.post(() -> complete(result, null));
            } catch (IOException | RuntimeException e) {
                String detail = e instanceof IOException ? e.getMessage() : null;
                String fallback = hit == null ? "文件读取失败，请重新选择。" : "未能从该书源读取，请重试或选择其他来源。";
                main.post(() -> complete(null, detail == null ? fallback : detail));
            }
        }, "jiyue-library");
        worker.start();
        return this;
    }

    @Override public void firstPage(String link, String title, String text, int offset) {
        main.post(() -> {
            if (cancelled || finished || pageText != null) return;
            if (!link.equals(pageLink)) pageOffset = offset;
            pageLink = link;
            pageTitle = title;
            pageText = text;
            if (listener != null) listener.preview(this);
        });
    }

    @Override public void ready(Book result, int chapter, String text) {
        main.post(() -> {
            if (cancelled || finished) return;
            initialChapter = chapter;
            initialText = text;
            complete(result, null);
        });
    }

    @Override public void cacheFailed(Book result) {
        main.post(() -> {
            if (cancelled || result != book) return;
            cacheFailed = true;
            Listener target = reader == null ? null : reader.get();
            if (target != null) target.cacheFailed(result);
        });
    }

    ReadingStart readingStart(Library library) {
        int chapter = library.resumeChapter(book);
        int offset = library.offset(book.id);
        if (initialChapter != chapter) return new ReadingStart(book, chapter, offset, null);
        if (pageLink != null && pageLink.equals(book.stableChapterLink(chapter))) offset = pageOffset;
        return new ReadingStart(book, chapter, offset, initialText);
    }

    void attach(Listener target) {
        if (cancelled || delivered) return;
        listener = target;
        if (pageText != null && book == null) target.preview(this);
        deliver();
    }

    void detach(Listener target) {
        if (listener == target) listener = null;
    }

    void cancel() {
        cancelled = true;
        listener = null;
        worker.interrupt();
    }

    private void complete(Book result, String detail) {
        // ready() may publish the chapter before the worker finishes writing its cache.
        if (finished || cancelled) return;
        book = result;
        error = detail;
        finished = true;
        deliver();
    }

    private void deliver() {
        if (!finished || listener == null) return;
        Listener target = listener;
        listener = null;
        // Online failures stay on the loading screen and must be rendered again on rotation.
        delivered = book != null || hit == null;
        if (hit != null && book != null) reader = new WeakReference<>(target);
        target.finished(this);
        if (cacheFailed) target.cacheFailed(book);
    }
}
