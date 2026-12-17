package com.jiyue.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;

final class SourceManager {
    static final int PICK_SOURCE = 43;
    private final Context context;
    private final ReadingSettings appearance;
    private final Runnable changed;
    private ActionSheet dialog;
    private ActionSheet confirmation;
    private SourceUrlImport urlImport;
    private String resultTitle, resultMessage;
    private Probe test;
    private TextView feedback;

    SourceManager(Context context, ReadingSettings appearance, Runnable changed) {
        this.context = context;
        this.appearance = appearance;
        this.changed = changed;
    }

    void show() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(context);
        ActionSheet sheet = new ActionSheet(context, appearance, "书源管理");
        if (sources.isEmpty()) {
            sheet.message("暂无书源");
        } else {
            ListView list = sheet.choiceList();
            list.setItemsCanFocus(true);
            list.setAdapter(new ArrayAdapter<NovelSearch.Source>(sheet.getContext(), 0, sources) {
                @Override public View getView(int position, View recycled, ViewGroup parent) {
                    SourceRow row = recycled == null ? new SourceRow(sheet) : (SourceRow) recycled;
                    row.bind(getItem(position), sheet);
                    return row;
                }
            });
            list.setOnItemClickListener((parent, view, position, id) -> edit(sources.get(position)));
        }
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "关闭", null);
        sheet.action(DialogInterface.BUTTON_POSITIVE, "导入书源", this::chooseImportMethod);
        showDialog(sheet);
    }

    private void chooseImportMethod() {
        ActionSheet sheet = new ActionSheet(context, appearance, "导入书源");
        sheet.choices(new String[]{"选择本地文件", "粘贴网址"}, index -> {
            if (index == 0) {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                        .setType("*/*");
                try {
                    ((Activity) context).startActivityForResult(pick, PICK_SOURCE);
                } catch (ActivityNotFoundException e) {
                    showImportError("无法打开系统文件选择器。");
                }
            } else {
                close();
                urlImport = new SourceUrlImport(context, appearance, this::showImportResult, this::show);
                urlImport.show();
            }
        });
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回", this::show);
        showDialog(sheet);
    }

    void showImportResult(NovelSearch.ImportResult result) {
        if (result.added > 0) changed.run();
        String message = result.added == 0 ? "" : "已导入 " + result.added + " 个书源。";
        if (result.duplicates > 0) {
            message += "已跳过 " + result.duplicates + " 个重复书源。已有书源：「" + result.firstDuplicateName + "」。";
        }
        showReport(result.added == 0 && result.duplicates > 0 ? "书源重复" : "导入完成", message);
    }

    void showImportError(String error) { showReport("书源导入失败", error); }

    private void showReport(String title, String message) {
        ActionSheet sheet = new ActionSheet(context, appearance, title);
        sheet.message(message);
        sheet.action(DialogInterface.BUTTON_POSITIVE, "返回书源管理", this::show);
        sheet.setOnCancelListener(d -> { if (dialog == sheet) show(); });
        showDialog(sheet);
        resultTitle = title;
        resultMessage = message;
    }

    void saveReport(Bundle state) {
        if (resultTitle != null && dialog != null && dialog.isShowing()) {
            state.putString("sourceImportTitle", resultTitle);
            state.putString("sourceImportMessage", resultMessage);
        }
    }

    void restoreReport(Bundle state) {
        if (state.containsKey("sourceImportTitle")) {
            showReport(state.getString("sourceImportTitle"), state.getString("sourceImportMessage"));
        }
    }

    private final class SourceRow extends LinearLayout {
        private final TextView label;
        private final ImageButton delete;
        private NovelSearch.Source source;

        SourceRow(ActionSheet sheet) {
            super(sheet.getContext());
            setGravity(Gravity.CENTER_VERTICAL);
            label = Ui.text(getContext(), "", 16, appearance.panelText());
            label.setMinHeight(Ui.dp(getContext(), 56));
            label.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            Ui.pad(label, 14, 10);
            label.setFocusable(true);
            label.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(28)),
                    null, Ui.surface(getContext(), 0xFFFFFFFF, 8)));
            label.setOnClickListener(v -> edit(source));
            addView(label, Ui.weight());
            delete = deleteButton(sheet);
            delete.setOnClickListener(v -> confirmDeletion(source));
            int target = Ui.dp(getContext(), 48);
            addView(delete, target, target);
        }

        void bind(NovelSearch.Source item, ActionSheet sheet) {
            source = item;
            String state = item.enabled ? "已启用" : "已停用";
            label.setText(sheet.labelWithDetail(item.name + "\n" + state + "  ·  " + item.baseUrl));
            label.setContentDescription("编辑书源：" + item.name + "，" + state + "，" + item.baseUrl);
            delete.setContentDescription("删除书源：" + item.name);
        }
    }

    private ImageButton deleteButton(ActionSheet sheet) {
        Context themed = sheet.getContext();
        ImageButton button = new ImageButton(themed);
        button.setImageResource(R.drawable.shelf_menu_remove);
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setColorFilter(sheet.danger());
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(28)),
                null, Ui.surface(themed, 0xFFFFFFFF, 12)));
        int target = Ui.dp(themed, 48);
        button.setMinimumWidth(target);
        button.setMinimumHeight(target);
        Ui.pad(button, 0, 0);
        button.setTooltipText("删除书源");
        return button;
    }

    private void edit(NovelSearch.Source source) {
        ActionSheet editor = new ActionSheet(context, appearance, source.name);
        ImageButton delete = deleteButton(editor);
        delete.setContentDescription("删除书源：" + source.name);
        delete.setOnClickListener(v -> confirmDeletion(source));
        editor.accessory(delete);
        Context themed = editor.getContext();
        LinearLayout panel = Ui.column(themed);
        panel.setFocusableInTouchMode(true);
        LinearLayout addressHeader = Ui.row(themed);
        addressHeader.addView(label(themed, "站点地址"), Ui.weight());
        TextView reset = Ui.text(themed, "恢复默认地址", 14, editor.accent());
        reset.setGravity(Gravity.CENTER);
        reset.setMinHeight(Ui.dp(themed, 48));
        Ui.pad(reset, 8, 0);
        reset.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(28)),
                null, Ui.surface(themed, 0xFFFFFFFF, 8)));
        reset.setFocusable(true);
        addressHeader.addView(reset);
        panel.addView(addressHeader);
        EditText url = input(editor, source.baseUrl, InputType.TYPE_TEXT_VARIATION_URI, "站点地址");
        panel.addView(url);
        reset.setOnClickListener(v -> {
            url.setText(source.defaultUrl);
            url.setSelection(url.length());
        });
        Ui.gap(panel, 6);
        panel.addView(Ui.text(themed, "可更换为使用相同规则的镜像地址。", 13, appearance.panelInk(185)));
        Ui.gap(panel, 16);
        Switch enabled = new Switch(themed);
        enabled.setText("参与聚合搜索");
        enabled.setTextSize(15);
        enabled.setTextColor(appearance.panelText());
        enabled.setMinHeight(Ui.dp(themed, 52));
        enabled.setSwitchPadding(Ui.dp(themed, 12));
        Ui.pad(enabled, 12, 4);
        enabled.setBackground(Ui.surface(themed, appearance.panelInk(12), 12));
        int[][] switchStates = {{android.R.attr.state_checked}, {}};
        enabled.setThumbTintList(new ColorStateList(switchStates,
                new int[]{editor.accent(), appearance.dark() ? 0xFFC3C5C3 : 0xFFFAFAF7}));
        enabled.setTrackTintList(new ColorStateList(switchStates,
                new int[]{(editor.accent() & 0x00ffffff) | 0x66000000, appearance.panelInk(68)}));
        enabled.setChecked(source.enabled);
        panel.addView(enabled);
        Ui.gap(panel, 18);
        panel.addView(label(themed, "测试关键词"));
        Ui.gap(panel, 8);
        EditText keyword = input(editor, "三国演义", InputType.TYPE_TEXT_VARIATION_NORMAL, "测试关键词");
        panel.addView(keyword);
        TextView status = Ui.text(themed, "", 13, appearance.panelInk(180));
        status.setPadding(0, Ui.dp(themed, 8), 0, 0);
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        TextWatcher invalidateTest = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                stopTest();
                status.setText("");
                status.setVisibility(View.GONE);
            }
            @Override public void afterTextChanged(Editable s) {}
        };
        url.addTextChangedListener(invalidateTest);
        keyword.addTextChangedListener(invalidateTest);
        editor.content(panel);
        editor.action(DialogInterface.BUTTON_POSITIVE, "保存", null);
        editor.action(DialogInterface.BUTTON_NEGATIVE, "返回", this::show);
        editor.action(DialogInterface.BUTTON_NEUTRAL, "测试搜索", null);
        showDialog(editor);
        feedback = status;
        editor.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                NovelSearch.saveSource(context, source, url.getText().toString().trim(), enabled.isChecked());
            } catch (IllegalArgumentException error) {
                showStatus(status, error.getMessage(), editor.danger());
                return;
            }
            changed.run();
            show();
        });
        Button runTest = editor.getButton(DialogInterface.BUTTON_NEUTRAL);
        runTest.setOnClickListener(v -> {
            String term = keyword.getText().toString().trim();
            if (term.isEmpty()) {
                showStatus(status, "请输入测试关键词", editor.danger());
                return;
            }
            NovelSearch.Source candidate;
            try {
                candidate = source.withBaseUrl(url.getText().toString().trim(), true);
            } catch (IllegalArgumentException error) {
                showStatus(status, error.getMessage(), editor.danger());
                return;
            }
            stopTest();
            showStatus(status, "正在搜索「" + term + "」…", editor.accent());
            test = new Probe(this, candidate, term);
            test.start();
        });
    }

    private TextView label(Context c, String value) {
        TextView label = Ui.text(c, value, 15, appearance.panelText());
        Ui.bold(label);
        return label;
    }

    private static EditText input(ActionSheet sheet, String value, int variation, String label) {
        EditText field = new EditText(sheet.getContext());
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        field.setContentDescription(label);
        field.setSelectAllOnFocus(true);
        sheet.styleField(field);
        field.setText(value);
        return field;
    }

    private static void showStatus(TextView status, String message, int color) {
        status.setTextColor(color);
        status.setText(message);
        status.setVisibility(View.VISIBLE);
        status.post(() -> {
            Rect bounds = new Rect();
            status.getDrawingRect(bounds);
            status.requestRectangleOnScreen(bounds);
        });
    }

    private void confirmDeletion(NovelSearch.Source source) {
        if (confirmation != null) return;
        ActionSheet owner = dialog;
        ActionSheet prompt = new ActionSheet(context, appearance, "删除书源？");
        prompt.message("删除「" + source.name + "」后，后续搜索将跳过这个书源。已下载的书仍可阅读。");
        prompt.action(DialogInterface.BUTTON_NEGATIVE, "取消", null);
        prompt.action(DialogInterface.BUTTON_POSITIVE, "确认删除", () -> {
            NovelSearch.deleteSource(context, source);
            changed.run();
            show();
        });
        prompt.destructive(DialogInterface.BUTTON_POSITIVE);
        confirmation = prompt;
        // Keep the editor and its draft alive while the user decides.
        owner.hide();
        prompt.setOnDismissListener(d -> {
            if (confirmation != prompt) return;
            confirmation = null;
            if (dialog == owner) owner.show();
        });
        prompt.show();
    }

    private void showDialog(ActionSheet next) {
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
        resultTitle = resultMessage = null;
        if (urlImport != null) {
            urlImport.close();
            urlImport = null;
        }
        ActionSheet prompt = confirmation;
        confirmation = null;
        if (prompt != null) prompt.dismiss();
        ActionSheet old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    private void stopTest() {
        if (test != null) test.interrupt();
        test = null;
    }

    private void complete(Probe finished, String message, boolean failed) {
        if (test == finished && feedback != null) {
            showStatus(feedback, message, failed ? dialog.danger() : dialog.accent());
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
            boolean failed;
            try {
                NovelSearch.Report report = new NovelSearch().aggregate(Collections.singletonList(source), term);
                NovelSearch.SourceState state = report.sourceStates.get(0);
                failed = state.status == NovelSearch.SourceStatus.FAILED;
                if (failed) status = state.failure;
                else if (report.hits.isEmpty()) status = "搜索「" + term + "」返回 0 条，可更换关键词再试。";
                else status = "搜索「" + term + "」找到 " + report.hits.size() + " 条结果，含《"
                            + report.hits.get(0).title + "》。";
            } catch (IOException e) {
                status = e.getMessage() == null ? "连接失败，请检查地址和网络。" : e.getMessage();
                failed = true;
            }
            if (isInterrupted()) return;
            String message = status;
            boolean reportFailed = failed;
            new Handler(Looper.getMainLooper()).post(() -> {
                SourceManager manager = owner.get();
                if (manager != null) manager.complete(this, message, reportFailed);
            });
        }
    }
}
