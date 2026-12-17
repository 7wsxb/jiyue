package com.jiyue.reader;

import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/** One failed navigation. Only the current attempt can replace the visible book. */
final class SourceSwitchController {
    private final Context context;
    private final Context app;
    private final ReadingSettings settings;
    private final Book original;
    private final int chapter, offset;
    private final float fraction;
    private final Runnable retry;
    private final Consumer<ReadingStart> open;
    private final Handler main = new Handler(Looper.getMainLooper());
    private List<NovelSearch.Hit> alternatives;
    private ActionSheet sheet;
    private Thread worker;
    private boolean closed;

    SourceSwitchController(Context context, ReadingSettings settings, Book original,
                           int chapter, int offset, float fraction, Runnable retry, Consumer<ReadingStart> open) {
        this.context = context;
        app = context.getApplicationContext();
        this.settings = settings;
        this.original = original;
        this.chapter = chapter;
        this.offset = offset;
        this.fraction = fraction;
        this.retry = retry;
        this.open = open;
    }

    void show(String error) {
        run(null, "无法读取备用书源。", () -> {
            OnlineSourceSwitch.Editions editions = new OnlineSourceSwitch.Editions(original);
            return () -> showError(error, editions);
        });
    }

    private void showError(String error, OnlineSourceSwitch.Editions editions) {
        alternatives = editions.alternatives;
        String source = editions.current == null ? "当前书源" : editions.current.source.name;
        sheet = new ActionSheet(context, settings, "本章读取失败");
        sheet.message(source + "读取失败。\n" + error + "\n保留当前书源，或由你选择另一个书源。");
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "保留当前书源", null);
        sheet.action(DialogInterface.BUTTON_NEUTRAL, "重试当前书源", () -> {
            if (!closed) retry.run();
        });
        if (!editions.alternatives.isEmpty()) {
            sheet.action(DialogInterface.BUTTON_POSITIVE, "选择书源", this::chooseSource);
        }
        sheet.show();
    }

    private void chooseSource() {
        if (closed) return;
        String[] labels = new String[alternatives.size()];
        for (int i = 0; i < alternatives.size(); i++) {
            NovelSearch.Hit hit = alternatives.get(i);
            labels[i] = hit.source.name + (hit.latest.isEmpty() ? "" : "\n最新：" + hit.latest);
        }
        sheet = new ActionSheet(context, settings, "选择同书书源");
        sheet.choices(labels, selected -> {
            ActionSheet waiting = new ActionSheet(context, settings, "正在检查书源");
            waiting.message("正在读取目录并验证匹配章节…");
            run(waiting, "无法读取备用书源。", () -> {
                OnlineSourceSwitch.CandidateBook candidate =
                        OnlineSourceSwitch.inspect(app, original, chapter, alternatives.get(selected));
                if (candidate.matchingChapters.size() == 1) {
                    return verify(candidate, candidate.matchingChapters.get(0));
                }
                return () -> chooseChapter(candidate);
            });
        });
        sheet.show();
    }

    private void chooseChapter(OnlineSourceSwitch.CandidateBook candidate) {
        String[] labels = new String[candidate.book.chapterCount()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = candidate.book.chapterTitle(i) + "  ·  目录第 " + (i + 1) + " 章";
        }
        sheet = new ActionSheet(context, settings, "选择对应章节");
        sheet.choices(labels, selected -> {
            ActionSheet waiting = new ActionSheet(context, settings, "正在验证章节");
            waiting.message("正文验证通过后才会切换阅读位置。");
            run(waiting, "所选章节无法读取。", () -> verify(candidate, selected));
        });
        sheet.show();
    }

    private Runnable verify(OnlineSourceSwitch.CandidateBook candidate, int selected) throws IOException {
        ReadingStart start = OnlineSourceSwitch.verify(original, candidate, selected, offset, fraction);
        return () -> open.accept(start);
    }

    private void showFailure(String detail) {
        sheet = new ActionSheet(context, settings, "换源失败");
        sheet.message(detail + "\n原书和阅读位置已保留。");
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回原文", null);
        if (alternatives != null && !alternatives.isEmpty()) {
            sheet.action(DialogInterface.BUTTON_POSITIVE, "再选书源", this::chooseSource);
        }
        sheet.show();
    }

    /** Do file/network work off the UI thread and return only the next UI action. */
    private interface Check { Runnable execute() throws IOException; }

    private void run(ActionSheet waiting, String fallback, Check check) {
        if (closed) return;
        cancelWorker();
        Thread request = new Thread(() -> {
            Runnable next;
            try {
                next = check.execute();
            } catch (IOException | RuntimeException e) {
                String detail = e.getMessage();
                next = () -> showFailure(detail == null || detail.isEmpty() ? fallback : detail);
            }
            Thread completed = Thread.currentThread();
            Runnable deliver = next;
            main.post(() -> {
                if (worker != completed) return;
                worker = null;
                if (waiting != null) {
                    if (!waiting.isShowing()) return;
                    waiting.dismiss();
                }
                deliver.run();
            });
        }, "jiyue-source-check");
        worker = request;
        if (waiting != null) {
            sheet = waiting;
            waiting.setOnDismissListener(dialog -> {
                if (worker == request) cancelWorker();
            });
            waiting.show();
        }
        request.start();
    }

    private void cancelWorker() {
        if (worker != null) worker.interrupt();
        worker = null;
    }

    void close() {
        closed = true;
        cancelWorker();
        if (sheet != null) sheet.dismiss();
    }
}
