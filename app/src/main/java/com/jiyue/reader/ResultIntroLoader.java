package com.jiyue.reader;

import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Shares edition lookups across result rows, prefetch and the download sheet. */
final class ResultIntroLoader {
    static final int CONCURRENCY = 2;
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(CONCURRENCY, CONCURRENCY, 15L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "jiyue-result-intro"));
    static { WORKERS.allowCoreThreadTimeOut(true); }
    // A retained search reuses its Hits when the Activity recreates the results view.
    static final ResultIntroLoader SHARED = new ResultIntroLoader();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<NovelSearch.Hit, String> resolved = new WeakHashMap<>();
    private final Map<NovelSearch.Hit, Request> pending = new HashMap<>();

    // Null means untried. An empty result lets the row try another edition.
    String known(NovelSearch.Hit hit) {
        return hit.intro.isEmpty() ? resolved.get(hit) : hit.intro;
    }

    // Prefer an available synopsis from any edition, then try the first unexamined edition.
    NovelSearch.Hit selectEdition(List<NovelSearch.Hit> editions) {
        NovelSearch.Hit untried = null;
        for (NovelSearch.Hit hit : editions) {
            String intro = known(hit);
            if (intro != null && !intro.isEmpty()) return hit;
            if (intro == null && untried == null) untried = hit;
        }
        return untried;
    }

    boolean isLoading(NovelSearch.Hit hit) { return pending.containsKey(hit); }

    void prioritize(NovelSearch.Hit hit, Executor foreground) {
        Request request = pending.get(hit);
        if (request != null && WORKERS.remove(request)) foreground.execute(request);
    }

    void subscribe(NovelSearch.Hit hit, Runnable listener) {
        Request request = pending.get(hit);
        if (request == null) {
            request = new Request(hit);
            pending.put(hit, request);
            WORKERS.execute(request);
        }
        request.listeners.add(listener);
    }

    void unsubscribe(NovelSearch.Hit hit, Runnable listener) {
        Request request = pending.get(hit);
        if (request == null) return;
        request.listeners.remove(listener);
        if (request.listeners.isEmpty() && WORKERS.remove(request)) pending.remove(hit);
    }

    private final class Request implements Runnable {
        final NovelSearch.Hit hit;
        final Set<Runnable> listeners = new LinkedHashSet<>();

        Request(NovelSearch.Hit hit) { this.hit = hit; }

        @Override public void run() {
            String intro;
            try {
                intro = new NovelSearch().resultIntro(hit);
            } catch (IOException | RuntimeException e) {
                intro = "";
            }
            String result = intro;
            main.post(() -> {
                resolved.put(hit, result);
                pending.remove(hit);
                for (Runnable listener : listeners) listener.run();
            });
        }
    }
}
