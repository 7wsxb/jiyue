package com.jiyue.reader;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;

final class SourceManager {
    private final Context context;
    private final ReadingSettings appearance;
    private final Runnable changed;
    private AlertDialog dialog;
    private Probe test;
    private TextView feedback;

    SourceManager(Context context, ReadingSettings appearance, Runnable changed) {
        this.context = context;
        this.appearance = appearance;
        this.changed = changed;
    }

    private AlertDialog.Builder builder() {
        return new AlertDialog.Builder(context, appearance.dark()
                ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    void show() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(context);
        String[] labels = new String[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            NovelSearch.Source source = sources.get(i);
            labels[i] = source.name + (source.enabled ? "  ·  已启用" : "  ·  已停用") + "\n" + source.baseUrl;
        }
        showDialog(builder().setTitle("书源管理").setItems(labels, (d, index) -> edit(sources.get(index)))
                .setNegativeButton("关闭", null).create());
    }

    private void edit(NovelSearch.Source source) {
        AlertDialog.Builder builder = builder();
        Context themed = builder.getContext();
        LinearLayout panel = Ui.column(themed);
        Ui.pad(panel, 20, 12);
        panel.setFocusableInTouchMode(true);
        panel.addView(Ui.text(themed, "站点地址", 14, appearance.panelText()));
        EditText url = input(themed, source.baseUrl, InputType.TYPE_TEXT_VARIATION_URI);
        url.setContentDescription("站点地址");
        panel.addView(url);
        panel.addView(Ui.text(themed, "可更换为使用相同规则的镜像地址。", 12, appearance.panelInk(174)));
        TextView reset = Ui.text(themed, "恢复默认地址", 14, appearance.panelText());
        reset.setGravity(Gravity.CENTER_VERTICAL);
        reset.setMinHeight(Ui.dp(themed, 44));
        reset.setFocusable(true);
        reset.setOnClickListener(v -> {
            url.setText(source.defaultUrl);
            url.setSelection(url.length());
        });
        panel.addView(reset);
        Switch enabled = new Switch(themed);
        enabled.setText("参与聚合搜索");
        enabled.setMinHeight(Ui.dp(themed, 48));
        enabled.setChecked(source.enabled);
        panel.addView(enabled);
        Ui.gap(panel, 12);
        panel.addView(Ui.text(themed, "测试关键词", 14, appearance.panelText()));
        EditText keyword = input(themed, "三国演义", InputType.TYPE_TEXT_VARIATION_NORMAL);
        keyword.setContentDescription("测试关键词");
        panel.addView(keyword);
        TextView status = Ui.text(themed, "", 13, appearance.panelInk(180));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        TextWatcher invalidateTest = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                stopTest();
                status.setText("");
            }
            @Override public void afterTextChanged(Editable s) {}
        };
        url.addTextChangedListener(invalidateTest);
        keyword.addTextChangedListener(invalidateTest);
        ScrollView content = new ScrollView(themed);
        content.addView(panel);

        AlertDialog editor = builder.setTitle(source.name).setView(content)
                .setPositiveButton("保存", null).setNegativeButton("返回", (d, which) -> show())
                .setNeutralButton("测试搜索", null).create();
        showDialog(editor);
        feedback = status;
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                NovelSearch.saveSource(context, source, url.getText().toString().trim(), enabled.isChecked());
            } catch (IllegalArgumentException error) {
                url.setError(error.getMessage());
                return;
            }
            changed.run();
            show();
        });
        Button runTest = editor.getButton(AlertDialog.BUTTON_NEUTRAL);
        runTest.setOnClickListener(v -> {
            String term = keyword.getText().toString().trim();
            if (term.isEmpty()) {
                keyword.setError("请输入测试关键词");
                return;
            }
            NovelSearch.Source candidate;
            try {
                candidate = source.withBaseUrl(url.getText().toString().trim(), true);
            } catch (IllegalArgumentException error) {
                url.setError(error.getMessage());
                return;
            }
            stopTest();
            status.setText("正在搜索「" + term + "」…");
            test = new Probe(this, candidate, term);
            test.start();
        });
    }

    private static EditText input(Context context, String value, int variation) {
        EditText field = new EditText(context);
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        field.setSelectAllOnFocus(true);
        field.setText(value);
        return field;
    }

    private void showDialog(AlertDialog next) {
        close();
        dialog = next;
        next.setOnDismissListener(d -> {
            if (dialog != next) return;
            stopTest();
            feedback = null;
            dialog = null;
        });
        next.show();
    }

    void close() {
        stopTest();
        feedback = null;
        AlertDialog old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    private void stopTest() {
        if (test != null) test.interrupt();
        test = null;
    }

    private void complete(Probe finished, String message) {
        if (test == finished && feedback != null) {
            feedback.setText(message);
            test = null;
        }
    }

    private static final class Probe extends Thread {
        private final WeakReference<SourceManager> owner;
        private final NovelSearch.Source source;
        private final String term;

        Probe(SourceManager owner, NovelSearch.Source source, String term) {
            super("jiyue-source-test");
            this.owner = new WeakReference<>(owner);
            this.source = source;
            this.term = term;
        }

        @Override public void run() {
            String status;
            try {
                NovelSearch.Report report = new NovelSearch().aggregate(Collections.singletonList(source), term);
                if (!report.failures.isEmpty()) status = report.failures.values().iterator().next();
                else if (report.hits.isEmpty()) status = "搜索「" + term + "」返回 0 条，可更换关键词再试。";
                else status = "搜索「" + term + "」找到 " + report.hits.size() + " 条结果，含《"
                            + report.hits.get(0).title + "》。";
            } catch (IOException e) {
                status = e.getMessage() == null ? "连接失败，请检查地址和网络。" : e.getMessage();
            }
            if (isInterrupted()) return;
            String message = status;
            new Handler(Looper.getMainLooper()).post(() -> {
                SourceManager manager = owner.get();
                if (manager != null) manager.complete(this, message);
            });
        }
    }
}
