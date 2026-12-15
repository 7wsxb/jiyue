package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

final class DownloadView extends ScrollView {
    private final TextView status;
    private final ProgressBar bar;
    private final Button retry, back;
    private final boolean onlineRead;

    DownloadView(Context c, ReadingSettings style, NovelSearch.Hit hit, Runnable retryAction, Runnable backAction) {
        this(c, style, hit, false, retryAction, backAction);
    }

    DownloadView(Context c, ReadingSettings style, NovelSearch.Hit hit, boolean onlineRead,
                 Runnable retryAction, Runnable backAction) {
        super(c);
        this.onlineRead = onlineRead;
        setFillViewport(true);
        setBackgroundColor(style.shelfBackground());
        LinearLayout content = Ui.column(c);
        content.setGravity(Gravity.CENTER);
        Ui.pad(content, 32, 24);
        addView(content);
        TextView title = Ui.text(c, hit.title, 22, style.panelText());
        Ui.bold(title);
        title.setGravity(Gravity.CENTER);
        content.addView(title);
        Ui.gap(content, 6);
        content.addView(Ui.text(c, hit.source.name, 14, style.panelInk(180)));
        Ui.gap(content, 26);
        bar = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(ColorStateList.valueOf(style.panelText()));
        bar.setIndeterminateTintList(ColorStateList.valueOf(style.panelText()));
        content.addView(bar, Ui.MATCH, Ui.dp(c, 8));
        Ui.gap(content, 12);
        status = Ui.text(c, "", 15, style.panelText());
        status.setGravity(Gravity.CENTER);
        content.addView(status);
        Ui.gap(content, 20);
        retry = Ui.button(c, onlineRead ? "重试当前书源" : "重新下载", style.panelText(), style.shelfBackground());
        retry.setOnClickListener(v -> retryAction.run());
        retry.setVisibility(GONE);
        content.addView(retry, Ui.MATCH, Ui.WRAP);
        back = Ui.button(c, onlineRead ? "取消阅读" : "取消下载", style.shelfBackground(), style.panelText());
        back.setOnClickListener(v -> backAction.run());
        content.addView(back, Ui.MATCH, Ui.WRAP);
        progress(0, 0);
    }

    void progress(int finished, int total) {
        bar.setIndeterminate(total == 0);
        if (total > 0) {
            bar.setMax(total);
            bar.setProgress(finished);
        }
        status.setText(total == 0 ? "正在获取目录…" : "正在下载 · " + finished + " / " + total + " 章");
    }

    void failed(String reason) {
        bar.setVisibility(GONE);
        status.setText((onlineRead ? "当前书源读取失败\n" : "下载失败\n") + reason);
        retry.setVisibility(VISIBLE);
        back.setText(onlineRead ? "选择其他书源" : "返回搜索结果");
    }

    void failed(String reason, Runnable retryAction, Runnable alternateAction) {
        failed(reason);
        retry.setOnClickListener(v -> retryAction.run());
        if (onlineRead && alternateAction != null) {
            back.setOnClickListener(v -> alternateAction.run());
        } else if (onlineRead) {
            back.setText("返回搜索结果");
        }
    }
}
