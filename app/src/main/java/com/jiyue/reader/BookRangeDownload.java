package com.jiyue.reader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Process-local range downloads keyed by stable book id. */
final class BookRangeDownload {
    interface Listener { void changed(Snapshot state); }

    static final class Snapshot {
        final int finished, total;
        final int first, last;
        final boolean running;
        final String error;
        Snapshot(int finished, int total, int first, int last, boolean running, String error) {
            this.finished = finished;
            this.total = total;
            this.first = first;
            this.last = last;
            this.running = running;
            this.error = error;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2);
    private static final Map<String, Job> JOBS = new ConcurrentHashMap<>();
    private static final LinkedHashMap<String, Snapshot> RECENT = new LinkedHashMap<String, Snapshot>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Snapshot> eldest) { return size() > 32; }
    };

    private BookRangeDownload() {}

    /** UI-safe: merges the requested interval in memory and returns immediately. */
    static Snapshot request(Context context, String bookId, int chapterCount, int first, int last,
                            Listener listener) throws IOException {
        if (bookId == null || chapterCount < 1 || first < 0 || last >= chapterCount || first > last)
            throw new IOException("下载范围有误。");
        Context app = context.getApplicationContext();
        Job job;
        Snapshot snapshot;
        synchronized (JOBS) {
            synchronized (RECENT) {
                Snapshot recent = RECENT.get(bookId);
                if (recent != null && recent.error == null && !recent.running
                        && recent.first >= 0 && recent.first <= first && recent.last >= last) {
                    if (listener != null) MAIN.post(() -> listener.changed(recent));
                    return recent;
                }
            }
            job = JOBS.computeIfAbsent(bookId, ignored -> new Job(app, bookId, chapterCount));
            synchronized (job) {
                if (job.chapterCount != chapterCount) throw new IOException("书籍目录已变化，请重新打开阅读页。");
                job.listen(listener);
                job.merge(first, last);
                job.error = null;
                if (!job.running && job.hasPending()) {
                    job.running = true;
                    EXECUTOR.execute(job);
                }
                snapshot = job.snapshot();
            }
        }
        job.publish(snapshot);
        return snapshot;
    }

    /** Returns current or recent state without touching book files. */
    static Snapshot snapshot(String bookId) {
        Job job = JOBS.get(bookId);
        if (job != null) return job.snapshot();
        synchronized (RECENT) { return RECENT.get(bookId); }
    }

    /** A reader reopened during a download can follow the job without requesting it again. */
    static void listenIfRunning(String bookId, Listener listener) {
        Job job = JOBS.get(bookId);
        if (job != null) job.listen(listener);
    }

    private static final class Job implements Runnable {
        final Context app;
        final String bookId;
        final int chapterCount;
        final List<WeakReference<Listener>> listeners = new ArrayList<>();
        int requestedFirst = -1, requestedLast = -1;
        int pendingFirst = -1, pendingLast = -1;
        int activeFirst = -1, activeLast = -1;
        int finished, total;
        boolean running;
        String error;

        Job(Context app, String bookId, int chapterCount) {
            this.app = app;
            this.bookId = bookId;
            this.chapterCount = chapterCount;
        }

        synchronized void listen(Listener listener) {
            if (listener == null) return;
            listeners.removeIf(reference -> reference.get() == null || reference.get() == listener);
            listeners.add(new WeakReference<>(listener));
        }

        void merge(int first, int last) {
            int oldFirst = requestedFirst, oldLast = requestedLast;
            requestedFirst = oldFirst < 0 ? first : Math.min(oldFirst, first);
            requestedLast = Math.max(oldLast, last);
            int previousTotal = total;
            total = requestedLast - requestedFirst + 1;
            int addedFirst = oldFirst < 0 ? first : Math.max(0, Math.min(first, oldFirst));
            int addedLast = oldFirst < 0 ? last : Math.max(last, oldLast);
            if (activeFirst >= 0) {
                if (addedFirst < activeFirst) enqueue(addedFirst, Math.min(addedLast, activeFirst - 1));
                if (addedLast > activeLast) enqueue(Math.max(addedFirst, activeLast + 1), addedLast);
            } else enqueue(addedFirst, addedLast);
            if (total < previousTotal) total = previousTotal;
        }

        private void enqueue(int first, int last) {
            if (first > last) return;
            if (pendingFirst < 0) { pendingFirst = first; pendingLast = last; }
            else { pendingFirst = Math.min(pendingFirst, first); pendingLast = Math.max(pendingLast, last); }
        }

        boolean hasPending() { return pendingFirst >= 0; }
        synchronized Snapshot snapshot() {
            return new Snapshot(finished, total, requestedFirst, requestedLast, running, error);
        }

        void publish(Snapshot state) {
            MAIN.post(() -> {
                List<Listener> live = new ArrayList<>();
                synchronized (Job.this) {
                    listeners.removeIf(reference -> reference.get() == null);
                    for (WeakReference<Listener> reference : listeners) {
                        Listener listener = reference.get();
                        if (listener != null) live.add(listener);
                    }
                }
                for (Listener listener : live) listener.changed(state);
            });
        }

        @Override public void run() {
            try {
                Book book = Book.load(app, bookId);
                if (!book.isOnline() || book.chapterCount() != chapterCount)
                    throw new IOException("书籍目录已变化，请重新打开阅读页。");
                while (true) {
                    int first, last;
                    Snapshot done = null;
                    synchronized (JOBS) {
                        synchronized (this) {
                            if (!hasPending()) {
                                running = false;
                                activeFirst = activeLast = -1;
                                done = snapshot();
                                JOBS.remove(bookId, this);
                                synchronized (RECENT) { RECENT.put(bookId, done); }
                                first = last = -1;
                            } else {
                                first = pendingFirst;
                                last = pendingLast;
                                pendingFirst = pendingLast = -1;
                                activeFirst = first;
                                activeLast = last;
                            }
                        }
                    }
                    if (done != null) { publish(done); return; }
                    final int batchFirst = first;
                    final int[] lastReported = {0};
                    NovelDownloader.downloadRange(app, book, first, last, (completed, batchTotal) -> {
                        Snapshot state;
                        synchronized (Job.this) {
                            int delta = Math.max(0, completed - lastReported[0]);
                            lastReported[0] = completed;
                            finished = Math.min(total, finished + delta);
                            state = snapshot();
                        }
                        publish(state);
                    });
                    synchronized (this) { activeFirst = activeLast = -1; }
                }
            } catch (IOException e) {
                Snapshot failed;
                synchronized (JOBS) {
                    synchronized (this) {
                        if (activeFirst >= 0) enqueue(activeFirst, activeLast);
                        activeFirst = activeLast = -1;
                        running = false;
                        error = e.getMessage() == null ? "下载未完成，可重试。" : e.getMessage();
                        failed = snapshot();
                        JOBS.remove(bookId, this);
                        synchronized (RECENT) { RECENT.put(bookId, failed); }
                    }
                }
                publish(failed);
            }
        }
    }
}
