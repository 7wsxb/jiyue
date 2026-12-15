package com.jiyue.reader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.List;

/** Retains a submitted search across rotation and while its download is on screen. */
final class ShelfSearch {
    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ShelfView shelf;
    private Thread worker;
    private long generation;
    private String query = "";
    private NovelSearch.Report report = new NovelSearch.Report();
    private String status = "";

    ShelfSearch(Context context) { app = context.getApplicationContext(); }

    void attach(ShelfView view) {
        shelf = view;
        if (view != null && !query.isEmpty()) {
            view.restoreOnlineQuery(query);
            render();
        }
    }

    void submit(String term) {
        cancel();
        long request = generation;
        query = term;
        status = "正在查询书源…";
        render();
        worker = new Thread(() -> {
            try {
                List<NovelSearch.Source> sources = NovelSearch.loadSources(app);
                NovelSearch.Report result = new NovelSearch().aggregate(sources, term,
                        partial -> main.post(() -> {
                            if (request == generation) update(partial, describe(partial));
                        }));
                String message = sources.isEmpty() ? "暂无书源，无法在线搜书。" : describe(result);
                main.post(() -> finish(request, result, message));
            } catch (IOException | RuntimeException err) {
                main.post(() -> finish(request, new NovelSearch.Report(), "搜索失败：" +
                        (err.getMessage() == null ? "请检查网络后重试。" : err.getMessage())));
            }
        }, "jiyue-search");
        worker.start();
    }

    void cancel() {
        stopKeepingResults();
        query = status = "";
        report = new NovelSearch.Report();
    }

    void stopKeepingResults() {
        generation++;
        if (worker != null) worker.interrupt();
        worker = null;
        if (!query.isEmpty() && report.completed < report.attempted) {
            status = report.hits.isEmpty() ? "搜索已停止" : "找到 " + report.hits.size() + " 条结果";
        }
    }

    private void finish(long request, NovelSearch.Report snapshot, String message) {
        if (request != generation) return;
        worker = null;
        update(snapshot, message);
    }

    private void update(NovelSearch.Report snapshot, String message) {
        report = snapshot;
        status = message;
        render();
    }

    private static String describe(NovelSearch.Report report) {
        if (report.attempted == 0) return "请在书源管理中启用书源。";
        boolean searching = report.completed < report.attempted;
        if (!report.hits.isEmpty()) {
            return "找到 " + report.hits.size() + " 条结果" + (searching ? " · 搜索中" : "");
        }
        if (searching) return "正在搜索";
        if (report.sourceStates.stream().allMatch(s -> s.status == NovelSearch.SourceStatus.FAILED)) {
            return "本次搜索未取得结果";
        }
        return "没有找到相关书籍";
    }

    private void render() {
        if (shelf != null) shelf.showOnlineResults(query, report, status);
    }
}
