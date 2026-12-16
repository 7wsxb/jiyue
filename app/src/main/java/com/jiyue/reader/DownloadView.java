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

    DownloadView(Context c, ReadingSettings style, NovelSearch.Hit hit, Runnable backAction) {
        super(c);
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
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(style.panelText()));
        content.addView(bar, Ui.MATCH, Ui.dp(c, 8));
        Ui.gap(content, 12);
        status = Ui.text(c, "正在获取目录…", 15, style.panelText());
        status.setGravity(Gravity.CENTER);
        content.addView(status);
        Ui.gap(content, 20);
        retry = Ui.button(c, "重试当前书源", style.panelText(), style.shelfBackground());
        retry.setVisibility(GONE);
        content.addView(retry, Ui.MATCH, Ui.WRAP);
        back = Ui.button(c, "取消阅读", style.shelfBackground(), style.panelText());
        back.setOnClickListener(v -> backAction.run());
        content.addView(back, Ui.MATCH, Ui.WRAP);
    }

    void failed(String reason, Runnable retryAction, Runnable alternateAction) {
        bar.setVisibility(GONE);
        status.setText("当前书源读取失败\n" + reason);
        retry.setVisibility(VISIBLE);
        retry.setOnClickListener(v -> retryAction.run());
        if (alternateAction != null) {
            back.setText("选择其他书源");
            back.setOnClickListener(v -> alternateAction.run());
        } else {
            back.setText("返回搜索结果");
        }
    }
}
