package com.jiyue.reader;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static android.content.DialogInterface.BUTTON_NEGATIVE;
import static android.content.DialogInterface.BUTTON_NEUTRAL;
import static android.content.DialogInterface.BUTTON_POSITIVE;

/** Shelf actions operate on book IDs so layout and sort order can change independently. */
final class ShelfManagement {
    private final View shelf;
    private final Context context;
    private final Library library;
    private final ReadingSettings appearance;
    private final Runnable refresh;
    private ActionSheet current;

    ShelfManagement(View shelf, Library library, ReadingSettings appearance, Runnable refresh) {
        this.shelf = shelf;
        this.context = shelf.getContext();
        this.library = library;
        this.appearance = appearance;
        this.refresh = refresh;
    }

    void batch(List<String> visible) {
        if (visible.isEmpty()) {
            Ui.feedback(shelf, appearance, "当前没有可管理的书籍");
            return;
        }

        ActionSheet sheet = new ActionSheet(context, appearance, "已选 0 本");
        CheckBox all = new CheckBox(sheet.getContext());
        all.setText("全选");
        all.setTextSize(14);
        all.setMinHeight(Ui.dp(context, 48));
        all.setTextColor(sheet.accent());
        all.setButtonTintList(null);
        all.setButtonDrawable(sheet.checkMark());
        all.setPaddingRelative(Ui.dp(context, 6), 0, 0, 0);
        sheet.accessory(all);

        boolean[] checked = new boolean[visible.size()];
        String[] names = new String[visible.size()];
        for (int i = 0; i < names.length; i++) names[i] = library.title(visible.get(i));
        sheet.multiChoices(names, checked, (index, value) -> updateSelection(sheet, all, checked));
        sheet.action(BUTTON_POSITIVE, "移至分组", () -> move(selection(visible, checked)));
        sheet.action(BUTTON_NEUTRAL, "移出书架", () -> remove(selection(visible, checked)));
        sheet.destructive(BUTTON_NEUTRAL);
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        all.setOnClickListener(v -> {
            boolean selectAll = all.isChecked();
            for (int i = 0; i < checked.length; i++) {
                checked[i] = selectAll;
                sheet.getListView().setItemChecked(i, selectAll);
            }
            updateSelection(sheet, all, checked);
        });
        show(sheet);
        updateSelection(sheet, all, checked);
    }

    private static List<String> selection(List<String> books, boolean[] checked) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < checked.length; i++) if (checked[i]) result.add(books.get(i));
        return result;
    }

    private static void updateSelection(ActionSheet sheet, CheckBox all, boolean[] checked) {
        int selected = 0;
        for (boolean value : checked) if (value) selected++;
        sheet.setTitle("已选 " + selected + " 本");
        all.setChecked(selected == checked.length);
        sheet.getButton(BUTTON_POSITIVE).setEnabled(selected > 0);
        sheet.getButton(BUTTON_NEUTRAL).setEnabled(selected > 0);
    }

    void move(List<String> books) {
        List<Library.Group> groups = library.groups();
        String[] names = new String[groups.size() + 1];
        names[0] = "未分组";
        for (int i = 0; i < groups.size(); i++) names[i + 1] = groups.get(i).name;
        ActionSheet sheet = new ActionSheet(context, appearance, "移至分组");
        sheet.choices(names, which -> {
            String group = which == 0 ? Library.UNGROUPED : groups.get(which - 1).id;
            changeGroup(() -> library.moveBooks(books, group));
        });
        sheet.action(BUTTON_POSITIVE, "新建分组", () -> editName(null, books));
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        show(sheet);
    }

    void remove(List<String> books) {
        String subject = books.size() == 1 ? "《" + library.title(books.get(0)) + "》"
                : "选中的 " + books.size() + " 本书";
        ActionSheet sheet = new ActionSheet(context, appearance, "从书架移除？");
        sheet.message(subject + "将从书架移除，本机阅读进度和听书记录也会清除。手机里的原文件会保留。");
        sheet.action(BUTTON_POSITIVE, "确认移除", () -> {
            library.removeBooks(books);
            ReadAloudService.notifyBooksRemoved(books);
            refresh.run();
        });
        sheet.destructive(BUTTON_POSITIVE);
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        show(sheet);
    }

    void groups() {
        List<Library.Group> groups = library.groups();
        ActionSheet sheet = new ActionSheet(context, appearance, "分组管理");
        if (groups.isEmpty()) {
            sheet.message("还没有自定义分组。");
        } else {
            String[] names = new String[groups.size()];
            for (int i = 0; i < groups.size(); i++) names[i] = groups.get(i).name;
            sheet.choices(names, which -> groupActions(groups.get(which)));
        }
        sheet.action(BUTTON_POSITIVE, "新建分组", () -> editName(null, Collections.emptyList()));
        sheet.action(BUTTON_NEGATIVE, "关闭", null);
        show(sheet);
    }

    private void groupActions(Library.Group group) {
        ActionSheet sheet = new ActionSheet(context, appearance, group.name);
        sheet.choices(new String[]{"重命名", "解散分组，保留书籍", "删除分组及组内书籍"}, which -> {
            if (which == 0) editName(group, Collections.emptyList());
            else confirmGroupRemoval(group, which == 2);
        });
        sheet.destructiveChoice(2);
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        show(sheet);
    }

    private void editName(Library.Group existing, List<String> initialBooks) {
        String title = existing == null ? "新建分组" : "重命名分组";
        String action = existing != null ? "保存" : initialBooks.isEmpty() ? "创建" : "创建并移入";
        ActionSheet sheet = new ActionSheet(context, appearance, title);
        Context themed = sheet.getContext();
        LinearLayout form = Ui.column(themed);
        EditText input = new EditText(themed);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine();
        input.setHint("分组名称（最多 20 字）");
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        sheet.styleField(input);
        if (existing != null) {
            input.setText(existing.name);
            input.setSelectAllOnFocus(true);
        }
        form.addView(input, Ui.MATCH, Ui.WRAP);
        TextView error = Ui.text(themed, "", 13, sheet.danger());
        error.setPadding(0, Ui.dp(themed, 6), 0, 0);
        error.setVisibility(View.GONE);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(error, Ui.MATCH, Ui.WRAP);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                error.setVisibility(View.GONE);
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        sheet.content(form);
        sheet.action(BUTTON_POSITIVE, action, null);
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        show(sheet);
        sheet.getButton(BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString();
            try {
                if (existing == null) library.createGroup(name, initialBooks);
                else library.renameGroup(existing.id, name);
                sheet.dismiss();
                refresh.run();
            } catch (IllegalArgumentException e) {
                error.setVisibility(View.VISIBLE);
                error.setText(e.getMessage());
                input.requestFocus();
            }
        });
        input.setOnEditorActionListener((v, actionId, event) ->
                actionId == EditorInfo.IME_ACTION_DONE && sheet.getButton(BUTTON_POSITIVE).performClick());
    }

    private void confirmGroupRemoval(Library.Group group, boolean removeBooks) {
        List<String> members = library.books(group.id);
        int count = members.size();
        String title = removeBooks ? "删除分组及组内书籍？" : "解散分组？";
        String message = removeBooks
                ? "将删除「" + group.name + "」，并将组内 " + count + " 本书从书架移除。"
                    + "它们的本机阅读进度和听书记录将清除，手机里的原文件会保留。"
                : "解散「" + group.name + "」后，组内 " + count + " 本书将回到未分组，阅读进度会保留。";
        ActionSheet sheet = new ActionSheet(context, appearance, title);
        sheet.message(message);
        sheet.action(BUTTON_POSITIVE, removeBooks ? "确认删除" : "确认解散", () -> changeGroup(() -> {
            if (removeBooks) {
                library.deleteGroup(group.id, members);
                ReadAloudService.notifyBooksRemoved(members);
            } else {
                library.dissolveGroup(group.id);
            }
        }));
        sheet.destructive(BUTTON_POSITIVE);
        sheet.action(BUTTON_NEGATIVE, "取消", null);
        show(sheet);
    }

    void changeGroup(Runnable edit) {
        try {
            edit.run();
        } catch (IllegalArgumentException e) {
            Ui.feedback(shelf, appearance, e.getMessage());
        }
        refresh.run();
    }

    private void show(ActionSheet sheet) {
        close();
        current = sheet;
        sheet.setOnDismissListener(d -> { if (current == sheet) current = null; });
        sheet.show();
    }

    void close() {
        if (current != null) {
            current.dismiss();
            current = null;
        }
    }
}
