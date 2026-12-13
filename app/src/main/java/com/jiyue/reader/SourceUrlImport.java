package com.jiyue.reader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

import static android.content.DialogInterface.BUTTON_NEGATIVE;
import static android.content.DialogInterface.BUTTON_NEUTRAL;
import static android.content.DialogInterface.BUTTON_POSITIVE;

final class SourceUrlImport {
    private final Context context;
    private final ReadingSettings appearance;
    private final Consumer<NovelSearch.ImportResult> imported;
    private final Runnable back;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ActionSheet current;
    private Thread worker;

    SourceUrlImport(Context context, ReadingSettings appearance,
                    Consumer<NovelSearch.ImportResult> imported, Runnable back) {
        this.context = context;
        this.appearance = appearance;
        this.imported = imported;
        this.back = back;
    }

    void show() { entry(""); }

    private void entry(String value) {
        ActionSheet sheet = new ActionSheet(context, appearance, "粘贴书源网址");
        Context themed = sheet.getContext();
        LinearLayout form = Ui.column(themed);
        EditText field = new EditText(themed);
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setContentDescription("书源网址");
        field.setHint("https://");
        field.setText(value);
        field.setSelection(field.length());
        sheet.styleField(field);
        form.addView(field);
        Ui.gap(form, 8);
        TextView status = Ui.text(themed, "粘贴配置链接可直接导入。只有网站地址时，请选择与网站兼容的书源规则。",
                14, appearance.panelInk(180));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(status);
        sheet.content(form);
        sheet.action(BUTTON_NEGATIVE, "返回", back);
        sheet.action(BUTTON_NEUTRAL, "按网站添加", null);
        sheet.action(BUTTON_POSITIVE, "继续", null);
        sheet.getButton(BUTTON_NEUTRAL).setOnClickListener(v -> start(sheet, field, status, true));
        sheet.getButton(BUTTON_POSITIVE).setOnClickListener(v -> start(sheet, field, status, false));
        present(sheet);
    }

    private void start(ActionSheet sheet, EditText field, TextView status, boolean siteOnly) {
        if (worker != null) return;
        URI address;
        try {
            address = SourceImportText.address(field.getText().toString());
        } catch (IllegalArgumentException invalid) {
            status.setTextColor(sheet.danger());
            status.setText(invalid.getMessage());
            field.requestFocus();
            return;
        }
        field.setEnabled(false);
        sheet.getButton(BUTTON_POSITIVE).setEnabled(false);
        sheet.getButton(BUTTON_NEUTRAL).setEnabled(false);
        status.setTextColor(sheet.accent());
        status.setText(siteOnly ? "正在检查书源地址…" : "正在读取书源…");
        run(sheet, () -> resolve(address, siteOnly), failure -> {
            field.setEnabled(true);
            sheet.getButton(BUTTON_POSITIVE).setEnabled(true);
            sheet.getButton(BUTTON_NEUTRAL).setEnabled(true);
            status.setTextColor(sheet.danger());
            status.setText(failure);
        });
    }

    private void run(ActionSheet sheet, Callable<Runnable> task, Consumer<String> reportError) {
        worker = new Thread(() -> {
            Runnable outcome;
            try {
                outcome = task.call();
            } catch (Exception failure) {
                String detail = failure.getLocalizedMessage();
                outcome = () -> reportError.accept(detail == null ? "无法导入书源，请检查后重试。" : "无法导入：" + detail);
            }
            Runnable finish = outcome;
            main.post(() -> {
                if (current != sheet || !sheet.isShowing()) return;
                worker = null;
                finish.run();
            });
        }, "source-url-import");
        worker.start();
    }

    private Runnable resolve(URI address, boolean siteOnly) throws IOException {
        Context app = context.getApplicationContext();
        String base = SourceImportText.siteAddress(address);
        // A query can identify a different configuration document at the same website.
        if (siteOnly || address.getRawQuery() == null) {
            NovelSearch.ImportResult known = NovelSearch.importKnownSite(app, base);
            if (known != null) return () -> imported.accept(known);
        }
        if (!siteOnly) {
            SourceImportText.Download download = SourceImportText.fetch(address);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (download.json != null) {
                NovelSearch.ImportResult result = NovelSearch.importSources(app, download.json);
                return () -> imported.accept(result);
            }
            base = SourceImportText.siteAddress(download.address);
            NovelSearch.ImportResult known = NovelSearch.importKnownSite(app, base);
            if (known != null) return () -> imported.accept(known);
        }
        String target = base;
        List<NovelSearch.Source> templates = NovelSearch.sourceTemplates(app);
        return () -> chooseTemplate(target, templates);
    }

    private void chooseTemplate(String target, List<NovelSearch.Source> templates) {
        ActionSheet sheet = new ActionSheet(context, appearance, "为 " + URI.create(target).getHost() + " 选择规则");
        String[] labels = new String[templates.size()];
        for (int i = 0; i < templates.size(); i++) {
            NovelSearch.Source template = templates.get(i);
            labels[i] = template.name + "\n" + template.ruleBaseUrl;
        }
        sheet.choices(labels, i -> {
            ActionSheet saving = new ActionSheet(context, appearance, "添加网站书源");
            TextView status = Ui.text(saving.getContext(), "正在添加书源…", 16, appearance.panelText());
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            saving.content(status);
            saving.action(BUTTON_NEGATIVE, "返回", () -> chooseTemplate(target, templates));
            present(saving);
            run(saving, () -> {
                NovelSearch.ImportResult result = NovelSearch.importSite(context.getApplicationContext(), target, templates.get(i));
                return () -> imported.accept(result);
            }, status::setText);
        });
        sheet.action(BUTTON_NEGATIVE, "返回", () -> entry(target));
        present(sheet);
    }

    private void present(ActionSheet next) {
        close();
        current = next;
        next.setOnDismissListener(d -> {
            if (current == next) close();
        });
        next.show();
    }

    void close() {
        if (worker != null) worker.interrupt();
        worker = null;
        ActionSheet old = current;
        current = null;
        if (old != null) old.dismiss();
    }
}
