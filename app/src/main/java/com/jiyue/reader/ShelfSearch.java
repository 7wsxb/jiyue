package com.jiyue.reader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Retains a submitted search across rotation and while its download is on screen. */
final class ShelfSearch {
    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ShelfView shelf;
    private Thread worker;
    private long generation;
    private String query = "";
    private List<NovelSearch.Hit> hits = Collections.emptyList();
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
                NovelSearch.Report result = new NovelSearch().aggregate(NovelSearch.loadSources(app), term,
                        partial -> main.post(() -> {
                            if (request == generation) update(partial.hits, describe(partial));
                        }));
                main.post(() -> finish(request, result.hits, describe(result)));
            } catch (IOException | RuntimeException err) {
                main.post(() -> finish(request, Collections.emptyList(), "搜索失败：" +
                        (err.getMessage() == null ? "请检查网络后重试。" : err.getMessage())));
            }
        }, "jiyue-search");
        worker.start();
    }

    void cancel() {
        generation++;
        if (worker != null) worker.interrupt();
        worker = null;
        query = status = "";
        hits = Collections.emptyList();
    }

    private void finish(long request, List<NovelSearch.Hit> found, String message) {
        if (request != generation) return;
        worker = null;
        update(found, message);
    }

    private void update(List<NovelSearch.Hit> found, String message) {
        hits = found;
        status = message;
        render();
    }

    private static String describe(NovelSearch.Report report) {
        if (report.attempted == 0) return "请在书源管理中启用书源。";
        StringBuilder message = new StringBuilder();
        if (!report.hits.isEmpty()) message.append("找到 ").append(report.hits.size()).append(" 条结果");
        else if (report.completed < report.attempted) message.append("正在搜索");
        else if (report.failures.size() == report.attempted) message.append("本次查询的书源均未成功响应");
        else message.append("没有找到相关书籍");
        if (report.completed < report.attempted) message.append(" · 已查 ")
                .append(report.completed).append(" / ").append(report.attempted).append(" 个书源");
        for (Map.Entry<String, String> error : report.failures.entrySet()) {
            message.append('\n').append(error.getKey()).append("：").append(error.getValue());
        }
        return message.toString();
    }

    private void render() {
        if (shelf != null) shelf.showOnlineResults(query, hits, status);
    }
}
