package com.jiyue.reader;

import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;

/** The sheet stays open across sentence updates in the player. */
final class VoicePicker extends BaseAdapter {
    private static final int PER_GROUP = ReadingVoice.COUNT / 2;
    private final Context context;
    private final ReadingSettings appearance;
    private final ReadAloudPanel.Actions actions;
    private ActionSheet sheet;
    private ReadingVoice selected, preview;
    private int first, previewGeneration;

    VoicePicker(Context context, ReadingSettings appearance, ReadAloudPanel.Actions actions) {
        this.context = context;
        this.appearance = appearance;
        this.actions = actions;
    }

    void show() {
        if (sheet != null && sheet.isShowing()) return;
        close();
        selected = ReadAloudPreferences.selectedVoice(context);
        int position = JiyueVoiceData.position(selected.sid);
        first = position >= PER_GROUP ? PER_GROUP : 0;
        ActionSheet owner = new ActionSheet(context, appearance, "朗读音色");
        owner.dockAtBottom();
        sheet = owner;
        LinearLayout tabs = Ui.row(owner.getContext());
        Button female = tab(tabs, "女声");
        Ui.gap(tabs, 4);
        Button male = tab(tabs, "男声");
        owner.accessory(tabs);
        styleTab(female, first == 0);
        styleTab(male, first == PER_GROUP);
        female.setOnClickListener(v -> switchGroup(0, female, male));
        male.setOnClickListener(v -> switchGroup(PER_GROUP, male, female));

        ListView list = owner.choiceList();
        list.setItemsCanFocus(true);
        list.setAdapter(this);
        owner.action(DialogInterface.BUTTON_NEGATIVE, "取消", null);
        owner.action(DialogInterface.BUTTON_NEUTRAL,
                selected.equals(ReadingVoice.SYSTEM) ? "✓ 系统语音" : "使用系统语音",
                () -> choose(ReadingVoice.SYSTEM));
        owner.setOnDismissListener(dialog -> {
            if (sheet == owner) close();
        });
        owner.show();
        if (position >= 0) list.setSelectionFromTop(position - first, 0);
    }

    private Button tab(LinearLayout tabs, String title) {
        Button button = Ui.button(tabs.getContext(), title, Color.TRANSPARENT, appearance.panelText());
        Ui.pad(button, 8, 0);
        tabs.addView(button, Ui.dp(context, 56), Ui.WRAP);
        return button;
    }

    private void styleTab(Button tab, boolean active) {
        tab.setSelected(active);
        Ui.buttonColor(tab, active ? Ui.accent(appearance) : appearance.panelInk(15),
                active ? (appearance.dark() ? 0xFF142821 : Color.WHITE) : appearance.panelText());
    }

    private void switchGroup(int start, Button active, Button other) {
        if (first == start) return;
        stopPreview();
        first = start;
        styleTab(active, true);
        styleTab(other, false);
        notifyDataSetChanged();
        sheet.getListView().setSelectionFromTop(0, 0);
    }

    @Override public int getCount() { return PER_GROUP; }
    @Override public ReadingVoice getItem(int position) {
        return ReadingVoice.local(JiyueVoiceData.slot(first + position));
    }
    @Override public long getItemId(int position) { return JiyueVoiceData.slot(first + position); }

    @Override public View getView(int position, View reusable, ViewGroup parent) {
        Context c = parent.getContext();
        LinearLayout row = (LinearLayout) reusable;
        if (row == null) {
            row = Ui.row(c);
            Ui.pad(row, 6, 4);
            RadioButton name = new RadioButton(c);
            name.setButtonTintList(ColorStateList.valueOf(Ui.accent(appearance)));
            name.setTextSize(15);
            name.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            name.setMinHeight(Ui.dp(c, 48));
            Ui.pad(name, 4, 2);
            row.addView(name, Ui.weight());
            Button play = Ui.button(c, "", appearance.panelInk(18), Ui.accent(appearance));
            Ui.pad(play, 4, 0);
            row.addView(play, Ui.dp(c, 62), Ui.WRAP);
        }
        ReadingVoice voice = getItem(position);
        RadioButton name = (RadioButton) row.getChildAt(0);
        name.setChecked(selected.equals(voice));
        name.setText(voice.label());
        name.setTextColor(name.isChecked() ? Ui.accent(appearance) : appearance.panelText());
        name.setOnClickListener(v -> choose(voice));
        Button play = (Button) row.getChildAt(1);
        boolean playing = voice.equals(preview);
        play.setText(playing ? "停止" : "试听");
        play.setContentDescription((playing ? "停止试听" : "试听") + voice.label());
        play.setOnClickListener(v -> togglePreview(voice));
        return row;
    }

    private void choose(ReadingVoice voice) {
        close();
        actions.selectVoice(voice);
    }

    private void togglePreview(ReadingVoice voice) {
        boolean stop = voice.equals(preview);
        stopPreview();
        if (!stop) {
            preview = voice;
            int token = ++previewGeneration;
            actions.previewVoice(voice, () -> {
                if (token != previewGeneration) return;
                preview = null;
                notifyDataSetChanged();
            });
        }
        notifyDataSetChanged();
    }

    private void stopPreview() {
        if (preview == null) return;
        ++previewGeneration;
        preview = null;
        actions.stopPreview();
    }

    void close() {
        stopPreview();
        if (sheet != null) {
            sheet.getListView().setAdapter(null);
            sheet.dismiss();
            sheet = null;
        }
    }
}
