package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

final class ShelfView extends LinearLayout {
    interface OnlineActions {
        void search(String query);
        void cancelSearch();
        void download(NovelSearch.Hit hit);
    }

    private final Library library;
    private final ReadingSettings appearance;
    private final Runnable importBook;
    private final Consumer<String> openBook;
    private final OnlineActions actions;
    private final LinearLayout header;
    private final LinearLayout scopes;
    private final FrameLayout body;
    private final OnlineResultsView online;
    private final SourceManager sources;
    private final List<String> visibleBooks = new ArrayList<>();
    private final BooksAdapter adapter = new BooksAdapter();
    private List<String> books;
    private AbsListView collection;
    private LinearLayout empty;
    private TextView emptyTitle, emptyHint;
    private Button choose;
    private EditText search;
    private PopupWindow popup;
    private boolean grid, searching, onlineMode = true;
    private String query = "";
    private String submitted = "";

    ShelfView(Context c, Library library, ReadingSettings appearance, Runnable pick, Consumer<String> open,
              OnlineActions actions) {
        super(c);
        this.library = library;
        this.appearance = appearance;
        importBook = pick;
        openBook = open;
        this.actions = actions;
        books = library.books();
        grid = library.gridMode();

        setId(R.id.shelf_screen);
        setOrientation(VERTICAL);
        setBackgroundColor(appearance.shelfBackground());
        header = Ui.row(c);
        header.setMinimumHeight(dp(44));
        addView(header, Ui.MATCH, Ui.WRAP);
        scopes = Ui.row(c);
        scopes.setPadding(dp(16), 0, dp(8), 0);
        addView(scopes, Ui.MATCH, Ui.WRAP);
        FrameLayout content = new FrameLayout(c);
        addView(content, new LayoutParams(Ui.MATCH, 0, 1));
        body = new FrameLayout(c);
        content.addView(body, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        online = new OnlineResultsView(c, appearance, actions::download);
        content.addView(online, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        sources = new SourceManager(c, appearance, this::clearOnlineResults);
        showHeader();
        buildCollection();
    }

    private void showHeader() {
        header.removeAllViews();
        showScopeControls();
        search = null;
        header.setPadding(dp(searching ? 4 : 16), 0, dp(4), 0);
        if (searching) {
            header.addView(icon(R.drawable.reader_back, "退出搜索", ink(), v -> handleBack()), dp(44), dp(44));
            search = new EditText(getContext());
            search.setSingleLine();
            search.setInputType(InputType.TYPE_CLASS_TEXT);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            search.setHint(onlineMode ? "输入书名或作者" : "搜索书架中的书");
            search.setContentDescription(search.getHint());
            search.setTextColor(ink());
            search.setHintTextColor(muted());
            search.setTextSize(14);
            search.setBackground(Ui.surface(getContext(), appearance.panelInk(16), 20));
            Ui.pad(search, 12, 4);
            search.setText(query);
            search.setSelection(query.length());
            header.addView(search, new LayoutParams(0, Ui.WRAP, 1));
            ImageButton clear = icon(R.drawable.shelf_close, "清空搜索", ink(), v -> search.setText(""));
            header.addView(clear, dp(44), dp(44));
            clear.setVisibility(query.isEmpty() ? INVISIBLE : VISIBLE);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    query = s.toString();
                    clear.setVisibility(query.isEmpty() ? INVISIBLE : VISIBLE);
                    if (onlineMode) {
                        if (!submitted.isEmpty() && !submitted.equals(query.trim())) clearOnlineResults();
                    } else {
                        filterBooks();
                        collection.setSelection(0);
                    }
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            search.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_SEARCH && (event == null ||
                        event.getKeyCode() != KeyEvent.KEYCODE_ENTER || event.getAction() != KeyEvent.ACTION_DOWN)) {
                    return false;
                }
                if (onlineMode) submitSearch(); else hideKeyboard();
                return true;
            });
            if (onlineMode) header.addView(textAction("搜索", this::submitSearch), Ui.WRAP, Ui.WRAP);
            return;
        }

        TextView title = label("书架", 16, ink());
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(title, Ui.WRAP, Ui.WRAP);
        Ui.gap(header, 12);

        LinearLayout chip = Ui.row(getContext());
        chip.setBackground(Ui.surface(getContext(), appearance.panelInk(16), 18));
        chip.setMinimumHeight(dp(30));
        Ui.pad(chip, 10, 3);
        ImageView glass = new ImageView(getContext());
        glass.setImageResource(R.drawable.shelf_search);
        glass.setColorFilter(muted());
        chip.addView(glass, dp(16), dp(16));
        Ui.gap(chip, 6);
        TextView hint = label("搜索书名或作者", 13, muted());
        hint.setSingleLine();
        hint.setEllipsize(TextUtils.TruncateAt.END);
        chip.addView(hint);
        FrameLayout searchTarget = new FrameLayout(getContext());
        searchTarget.setMinimumHeight(dp(44));
        searchTarget.addView(chip, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.CENTER_VERTICAL));
        searchTarget.setContentDescription("搜索书名或作者");
        searchTarget.setFocusable(true);
        searchTarget.setOnClickListener(v -> {
            searching = true;
            onlineMode = true;
            showHeader();
            search.requestFocus();
            keyboard().showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
        });
        header.addView(searchTarget, new LayoutParams(0, Ui.WRAP, 1));
        Ui.gap(header, 4);
        header.addView(icon(R.drawable.shelf_add, "导入本地书", ink(), v -> importBook.run()), dp(44), dp(44));
        header.addView(icon(R.drawable.shelf_more, "书架更多", ink(), this::shelfMenu), dp(44), dp(44));
    }

    private void showScopeControls() {
        scopes.removeAllViews();
        scopes.setVisibility(searching ? VISIBLE : GONE);
        body.setVisibility(searching && onlineMode ? GONE : VISIBLE);
        online.setVisibility(searching && onlineMode ? VISIBLE : GONE);
        if (!searching) return;
        addScope("在线搜书", true);
        Ui.gap(scopes, 6);
        addScope("本地书架", false);
        scopes.addView(new View(getContext()), new LayoutParams(0, 1, 1));
        scopes.addView(textAction("书源管理", this::openSources));
    }

    private TextView textAction(String title, Runnable action) {
        TextView view = label(title, 14, ink());
        view.setGravity(Gravity.CENTER);
        Ui.pad(view, 8, 2);
        view.setMinimumHeight(dp(44));
        view.setBackground(tapEffect());
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private void addScope(String name, boolean targetOnline) {
        TextView tab = textAction(name, () -> {
            if (targetOnline == onlineMode) return;
            hideKeyboard();
            clearOnlineResults();
            onlineMode = targetOnline;
            showHeader();
            if (!onlineMode) filterBooks();
        });
        boolean selected = targetOnline == onlineMode;
        if (selected) Ui.bold(tab);
        tab.setTextColor(selected ? ink() : muted());
        tab.setSelected(selected);
        scopes.addView(tab);
    }

    private void openSources() {
        hideKeyboard();
        sources.show();
    }

    private void hideKeyboard() {
        if (search != null) keyboard().hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private void submitSearch() {
        String term = query.trim();
        if (term.isEmpty()) {
            search.setError("请输入书名或作者");
            search.requestFocus();
            return;
        }
        hideKeyboard();
        submitted = term;
        online.display(java.util.Collections.emptyList(), "正在查询书源…");
        actions.search(term);
    }

    private void clearOnlineResults() {
        if (!submitted.isEmpty()) actions.cancelSearch();
        submitted = "";
        online.clear();
    }

    void restoreOnlineQuery(String term) {
        if (term == null || term.isEmpty()) return;
        searching = true;
        onlineMode = true;
        query = submitted = term;
        showHeader();
    }

    void showOnlineResults(String term, List<NovelSearch.Hit> hits, String status) {
        if (searching && onlineMode && !submitted.isEmpty() && submitted.equals(term)) online.display(hits, status);
    }

    boolean handleBack() {
        if (popup != null && popup.isShowing()) {
            popup.dismiss();
            return true;
        }
        if (!searching) return false;
        hideKeyboard();
        clearOnlineResults();
        searching = false;
        query = "";
        showHeader();
        filterBooks();
        return true;
    }

    private void buildCollection() {
        body.removeAllViews();
        if (grid) {
            GridView wall = new GridView(getContext());
            wall.setNumColumns(GridView.AUTO_FIT);
            wall.setColumnWidth(dp(96));
            wall.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            wall.setHorizontalSpacing(dp(16));
            wall.setPadding(dp(16), dp(8), dp(16), dp(8));
            collection = wall;
        } else {
            ListView list = new ListView(getContext());
            list.setItemsCanFocus(true);
            list.setDivider(null);
            collection = list;
        }
        collection.setClipToPadding(false);
        collection.setCacheColorHint(Color.TRANSPARENT);
        collection.setVerticalScrollBarEnabled(false);
        collection.setSelector(new ColorDrawable(Color.TRANSPARENT));
        collection.setAdapter(adapter);
        collection.setOnItemClickListener((parent, row, position, id) -> openBook.accept(adapter.getItem(position)));
        body.addView(collection, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        empty = Ui.column(getContext());
        empty.setGravity(Gravity.CENTER);
        Ui.pad(empty, 24, 12);
        emptyTitle = label("", 14, muted());
        emptyTitle.setGravity(Gravity.CENTER);
        empty.addView(emptyTitle);
        Ui.gap(empty, 6);
        emptyHint = label("从手机导入 TXT 或 EPUB 小说", 12, muted());
        emptyHint.setGravity(Gravity.CENTER);
        empty.addView(emptyHint);
        Ui.gap(empty, 12);
        choose = Ui.button(getContext(), "选择文件", appearance.dark() ? 0xFFBA3944 : 0xFFCA3541, Color.WHITE);
        choose.setMinHeight(dp(36));
        choose.setMinimumHeight(dp(36));
        choose.setTextSize(14);
        Ui.pad(choose, 22, 4);
        empty.addView(choose, Ui.WRAP, Ui.WRAP);
        choose.setOnClickListener(v -> importBook.run());
        body.addView(empty, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        collection.setEmptyView(empty);
        filterBooks();
    }

    private void filterBooks() {
        String term = query.trim().toLowerCase(Locale.ROOT);
        visibleBooks.clear();
        for (String id : books) {
            if (term.isEmpty() || library.title(id).toLowerCase(Locale.ROOT).contains(term)) visibleBooks.add(id);
        }
        emptyTitle.setText(term.isEmpty() ? "书架上还没有作品" : "没有找到相关书籍");
        emptyHint.setVisibility(term.isEmpty() ? VISIBLE : GONE);
        choose.setVisibility(term.isEmpty() ? VISIBLE : GONE);
        adapter.notifyDataSetChanged();
    }

    private void shelfMenu(View anchor) {
        LinearLayout options = Ui.column(getContext());
        menuOption(options, "导入本地书", importBook);
        menuOption(options, "书源管理", this::openSources);
        menuOption(options, grid ? "切换至列表模式" : "切换至图墙模式", () -> {
            int first = collection.getFirstVisiblePosition();
            grid = !grid;
            library.setGridMode(grid);
            buildCollection();
            collection.setSelection(first);
        });
        showPopup(anchor, options);
    }

    private void bookMenu(View anchor, String id) {
        LinearLayout options = Ui.column(getContext());
        boolean pinned = library.isPinned(id);
        menuOption(options, pinned ? "取消置顶" : "置顶", () -> {
            library.setPinned(id, !pinned);
            books = library.books();
            filterBooks();
        });
        showPopup(anchor, options);
    }

    private void menuOption(LinearLayout options, String title, Runnable action) {
        TextView option = label(title, 15, ink());
        Ui.pad(option, 16, 8);
        option.setGravity(Gravity.CENTER_VERTICAL);
        option.setMinHeight(dp(48));
        option.setBackground(tapEffect());
        option.setFocusable(true);
        option.setOnClickListener(v -> {
            popup.dismiss();
            action.run();
        });
        options.addView(option, Ui.MATCH, Ui.WRAP);
    }

    private void showPopup(View anchor, LinearLayout options) {
        if (popup != null) popup.dismiss();
        int background = appearance.shelfBackground();
        options.setBackgroundColor(background);
        options.setPadding(0, dp(4), 0, dp(4));
        options.setMinimumWidth(dp(152));
        options.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(8));
            }
        });
        options.setClipToOutline(true);
        options.measure(MeasureSpec.makeMeasureSpec(getWidth(), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        popup = new PopupWindow(options, options.getMeasuredWidth(), Ui.WRAP, true);
        popup.setBackgroundDrawable(Ui.surface(getContext(), background, 8));
        popup.setElevation(dp(8));
        popup.setOutsideTouchable(true);
        popup.setOnDismissListener(() -> popup = null);
        popup.showAsDropDown(anchor, 0, 0, Gravity.END);
    }

    @Override protected void onDetachedFromWindow() {
        if (popup != null) popup.dismiss();
        sources.close();
        super.onDetachedFromWindow();
    }

    @Override protected Parcelable onSaveInstanceState() {
        Bundle state = new Bundle();
        state.putParcelable("parent", super.onSaveInstanceState());
        state.putBoolean("search", searching);
        state.putBoolean("online", onlineMode);
        state.putString("query", query);
        state.putInt("first", collection.getFirstVisiblePosition());
        View first = collection.getChildAt(0);
        if (first != null) state.putInt("offset", first.getTop() - collection.getPaddingTop());
        return state;
    }

    @Override protected void onRestoreInstanceState(Parcelable saved) {
        if (!(saved instanceof Bundle)) {
            super.onRestoreInstanceState(saved);
            return;
        }
        Bundle state = (Bundle) saved;
        super.onRestoreInstanceState(state.getParcelable("parent"));
        if (submitted.isEmpty()) {
            searching = state.getBoolean("search");
            onlineMode = state.getBoolean("online", true);
            query = state.getString("query", "");
        }
        showHeader();
        filterBooks();
        collection.setSelectionFromTop(state.getInt("first"), state.getInt("offset"));
    }

    private final class BooksAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleBooks.size(); }
        @Override public String getItem(int position) { return visibleBooks.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            BookCell cell = recycled == null ? new BookCell() : (BookCell) recycled;
            cell.bind(getItem(position));
            return cell;
        }
    }

    private final class BookCell extends LinearLayout {
        private final ShelfCover cover;
        private final TextView title, progress, pin, format;
        private final ImageButton more;
        private String bookId;

        BookCell() {
            super(ShelfView.this.getContext());
            Context c = getContext();
            setOrientation(grid ? VERTICAL : HORIZONTAL);
            setGravity(grid ? Gravity.START : Gravity.CENTER_VERTICAL);
            setBackground(tapEffect());
            setFocusable(true);
            setOnClickListener(v -> openBook.accept(bookId));
            setLayoutParams(new AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP));
            cover = new ShelfCover(c);
            FrameLayout jacket = grid ? new WallJacket(c) : new FrameLayout(c);
            jacket.addView(cover, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
            pin = label("置顶", 10, Color.WHITE);
            pin.setGravity(Gravity.CENTER);
            Ui.pad(pin, 4, 1);
            pin.setBackground(Ui.surface(c, 0xBF323232, 3));
            jacket.addView(pin, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.START | Gravity.TOP));
            format = label("", 10, Color.WHITE);
            format.setGravity(Gravity.CENTER);
            format.setSingleLine();
            format.setMaxWidth(dp(grid ? 56 : 52));
            format.setEllipsize(TextUtils.TruncateAt.END);
            Ui.pad(format, 4, 1);
            format.setBackground(Ui.surface(c, 0xAE252525, 3));
            jacket.addView(format, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.START | Gravity.BOTTOM));
            more = icon(R.drawable.shelf_more, "", grid ? Color.WHITE : muted(), v -> bookMenu(v, bookId));
            title = label("", grid ? 14 : 16, ink());
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setMaxLines(grid ? 2 : 1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            progress = label("", 12, muted());
            progress.setSingleLine();
            progress.setEllipsize(TextUtils.TruncateAt.END);
            progress.setMinimumHeight(dp(20));
            if (grid) {
                setPadding(0, 0, 0, dp(16));
                addView(jacket, Ui.MATCH, Ui.WRAP);
                more.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF),
                        Ui.surface(c, 0xAA292929, 16), null));
                FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.END | Gravity.BOTTOM);
                corner.setMargins(0, 0, dp(3), dp(3));
                jacket.addView(more, corner);
                Ui.gap(this, 6);
                addView(title, Ui.MATCH, Ui.WRAP);
                addView(progress, Ui.MATCH, Ui.WRAP);
            } else {
                setMinimumHeight(dp(90));
                setPadding(dp(16), dp(8), dp(4), dp(6));
                addView(jacket, dp(56), dp(75));
                Ui.gap(this, 12);
                LinearLayout words = Ui.column(c);
                words.addView(title, Ui.MATCH, Ui.WRAP);
                Ui.gap(words, 6);
                words.addView(progress, Ui.MATCH, Ui.WRAP);
                addView(words, Ui.weight());
                addView(more, dp(44), dp(44));
            }
        }

        void bind(String id) {
            bookId = id;
            String name = library.title(id);
            cover.bind(id, name);
            title.setText(name);
            String position = library.progressLabel(id);
            String chapter = library.chapterLabel(id);
            progress.setText(grid || position.equals(chapter) ? position : chapter + "  ·  " + position);
            boolean pinned = library.isPinned(id);
            pin.setVisibility(pinned ? VISIBLE : GONE);
            String fileFormat = library.format(id);
            format.setText(fileFormat);
            format.setVisibility(fileFormat.isEmpty() ? GONE : VISIBLE);
            setContentDescription((pinned ? "已置顶，" : "") + name + "，"
                    + (fileFormat.isEmpty() ? "" : fileFormat + "，") + progress.getText());
            more.setContentDescription("《" + name + "》的更多操作");
        }
    }

    // The grid chooses its column width after applying the screen insets and spacing.
    private static final class WallJacket extends FrameLayout {
        WallJacket(Context c) { super(c); }
        @Override protected void onMeasure(int width, int height) {
            int coverHeight = Math.round(MeasureSpec.getSize(width) * 4f / 3f);
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(coverHeight, MeasureSpec.EXACTLY));
        }
    }

    private int ink() { return appearance.panelText(); }
    private int muted() { return appearance.panelInk(166); }
    private int dp(int n) { return Ui.dp(getContext(), n); }
    private InputMethodManager keyboard() { return (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE); }

    private TextView label(String text, int size, int color) {
        TextView view = Ui.text(getContext(), text, size, color);
        view.setIncludeFontPadding(false);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private RippleDrawable tapEffect() {
        return new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(32)), null, new ColorDrawable(Color.WHITE));
    }

    private ImageButton icon(int image, String description, int color, OnClickListener click) {
        ImageButton button = new ImageButton(getContext());
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setImageResource(image);
        button.setColorFilter(color);
        button.setContentDescription(description);
        button.setBackground(tapEffect());
        button.setOnClickListener(click);
        button.setTooltipText(description.isEmpty() ? null : description);
        return button;
    }
}
