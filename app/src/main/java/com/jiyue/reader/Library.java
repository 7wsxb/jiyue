package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class Library {
    private final SharedPreferences prefs;

    Library(Context context) {
        prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE);
    }

    List<String> books() {
        List<String> pinned = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (String id : recentBooks()) {
            if (isPinned(id)) pinned.add(id);
            else others.add(id);
        }
        pinned.addAll(others);
        return pinned;
    }

    private List<String> recentBooks() {
        List<String> ids = new ArrayList<>();
        try {
            JSONArray list = new JSONArray(prefs.getString("books", "[]"));
            for (int i = 0; i < list.length(); i++) {
                ids.add(list.getString(i));
            }
        } catch (JSONException ignored) {
            // A subsequent successful import will rebuild the shelf index.
        }
        return ids;
    }

    void opened(Book book) {
        List<String> ids = recentBooks();
        ids.remove(book.id);
        ids.add(0, book.id);
        prefs.edit().putString("books", new JSONArray(ids).toString())
                .putString("title." + book.id, book.title)
                .putInt("sections." + book.id, book.chapterCount())
                .putString("active", book.id).apply();
    }

    String title(String id) { return prefs.getString("title." + id, "未命名书籍"); }
    String format(String id) { return prefs.getString("format." + id, ""); }
    void setFormat(String id, String format) {
        prefs.edit().putString("format." + id, format).apply();
    }
    int sections(String id) { return prefs.getInt("sections." + id, 1); }
    int chapter(String id) { return prefs.getInt("chapter." + id, 0); }
    int offset(String id) { return prefs.getInt("offset." + id, 0); }
    String active() { return prefs.getString("active", ""); }
    void backToShelf() { prefs.edit().remove("active").apply(); }

    boolean gridMode() { return prefs.getBoolean("grid", false); }
    void setGridMode(boolean grid) { prefs.edit().putBoolean("grid", grid).apply(); }

    boolean isPinned(String id) { return prefs.getBoolean("pinned." + id, false); }
    void setPinned(String id, boolean pinned) {
        prefs.edit().putBoolean("pinned." + id, pinned).apply();
    }

    String chapterLabel(String id) {
        String name = prefs.getString("chapterTitle." + id, null);
        return name == null ? sectionPosition(id) : name;
    }

    String progressLabel(String id) {
        float fraction = prefs.getFloat("progress." + id, -1f);
        if (fraction < 0f) return sectionPosition(id);
        return String.format(Locale.getDefault(), "已读 %.1f%%", fraction * 100f);
    }

    private String sectionPosition(String id) {
        return String.format(Locale.getDefault(), "第 %d / %d 节", chapter(id) + 1, sections(id));
    }

    void savePosition(Book book, int chapter, int offset, float progress) {
        String id = book.id;
        prefs.edit().putInt("chapter." + id, chapter).putInt("offset." + id, offset)
                .putString("chapterTitle." + id, book.chapterTitle(chapter))
                .putFloat("progress." + id, progress).apply();
    }
}
