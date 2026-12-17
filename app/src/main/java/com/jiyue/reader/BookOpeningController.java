package com.jiyue.reader;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.List;

/** Activity-scoped loading screen. Only the PendingBook survives a configuration change. */
final class BookOpeningController implements PendingBook.Listener {
    interface Host {
        void showLoading(View view, boolean preview);
        void finishOpening(PendingBook task);
        void cacheFailed(Book book);
    }

    private final Activity activity;
    private final ReadingSettings settings;
    private final Host host;
    private PendingBook pending;
    private DownloadView download;
    private ReadingView preview;
    private ActionSheet sheet;

    BookOpeningController(Activity activity, ReadingSettings settings, Host host) {
        this.activity = activity;
        this.settings = settings;
        this.host = host;
    }

    PendingBook pending() { return pending; }
    boolean busy() { return pending != null; }

    void attach(PendingBook task) {
        pending = task;
        if (task.hit != null) {
            download = new DownloadView(activity, settings, task.hit, activity::onBackPressed);
            host.showLoading(download, false);
        } else {
            host.showLoading(spinner(task.importing), false);
        }
        task.attach(this);
    }

    private View spinner(boolean importing) {
        LinearLayout panel = Ui.column(activity);
        panel.setGravity(Gravity.CENTER);
        panel.setBackgroundColor(settings.shelfBackground());
        ProgressBar spinner = new ProgressBar(activity);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(settings.panelText()));
        panel.addView(spinner, Ui.dp(activity, 32), Ui.dp(activity, 32));
        Ui.gap(panel, 14);
        TextView status = Ui.text(activity, importing ? "正在导入书籍…" : "正在打开书籍…", 16, settings.panelText());
        status.setGravity(Gravity.CENTER);
        panel.addView(status);
        return panel;
    }

    @Override public void preview(PendingBook task) {
        if (!current(task) || preview != null) return;
        Book page = Book.openingPage(task.pageTitle, task.pageText.length());
        preview = new ReadingView(activity, page, 0, task.pageOffset, new ReadingView.Listener() {
            @Override public void onPosition(int section, int offset) { task.pageOffset = offset; }
            @Override public void onChapterChanged(int section) {}
            @Override public void onReadError(String error) { Ui.feedback(preview, settings, error); }
            @Override public void onReaderBack() { activity.onBackPressed(); }
            @Override public void onPageTapped() {
                if (!current(task)) return;
                if (task.error != null) failed(task);
                else Ui.feedback(preview, settings, "正在加载后续内容…");
            }
        }, task.pageText);
        settings.apply(preview);
        preview.hideIncompleteProgress();
        settings.applyWindow(activity, true);
        host.showLoading(preview, true);
    }

    @Override public void finished(PendingBook task) {
        if (!current(task)) return;
        if (task.hit != null && task.book == null) {
            failed(task);
            return;
        }
        detach();
        host.finishOpening(task);
    }

    @Override public void cacheFailed(Book book) { host.cacheFailed(book); }

    private void failed(PendingBook task) {
        List<NovelSearch.Hit> choices = OnlineSourceSwitch.initialCandidates(task.hit, task.editions);
        Runnable retry = () -> {
            if (!current(task)) return;
            detach(); // Flush the preview's last offset before constructing the retry.
            attach(task.retry(activity));
        };
        Runnable alternate = choices.isEmpty() ? null : () -> chooseAlternate(task, choices);
        if (preview == null) {
            download.failed(task.error, retry, alternate);
            return;
        }
        sheet = new ActionSheet(activity, settings, "章节续页读取失败");
        sheet.message(task.hit.source.name + "\n" + task.error);
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "保留当前页", null);
        sheet.action(DialogInterface.BUTTON_NEUTRAL, "重试当前书源", retry);
        if (alternate != null) sheet.action(DialogInterface.BUTTON_POSITIVE, "选择其他书源", alternate);
        sheet.show();
    }

    private void chooseAlternate(PendingBook task, List<NovelSearch.Hit> choices) {
        if (!current(task)) return;
        sheet = new ActionSheet(activity, settings, "选择其他书源");
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).source.name;
        sheet.choices(labels, selected -> {
            if (!current(task)) return;
            detach();
            attach(PendingBook.online(activity, choices.get(selected), task.editions));
        });
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回原书源", null);
        sheet.show();
    }

    private boolean current(PendingBook task) {
        return task == pending && !activity.isFinishing() && !activity.isDestroyed();
    }

    void cancel() {
        if (pending != null) pending.cancel();
        detach();
    }

    void detach() {
        if (pending != null) pending.detach(this);
        pending = null;
        download = null;
        if (sheet != null) sheet.dismiss();
        sheet = null;
        if (preview != null) {
            preview.close();
            preview = null;
            settings.applyWindow(activity, false);
        }
    }
}
