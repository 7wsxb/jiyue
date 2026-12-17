package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class Library {
    static final String ALL = "all";
    static final String UNGROUPED = "";
    private static final String[] SHELF_RECORD_KEYS = {
            "title.", "sections.", "chapter.", "offset.", "chapterTitle.", "chapterLink.", "progress.",
            "pinned.", "group.", "listen."
    };
    // Foreground activities and import workers can own separate Library instances.
    private static final Object SHELF_LOCK = new Object();
    private final SharedPreferences prefs;

    static final class Group {
        final String id, name;
        Group(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static final class ListenBookmark {
        final int chapter, offset;
        final boolean finished;
        ListenBookmark(int chapter, int offset, boolean finished) {
            this.chapter = chapter;
            this.offset = offset;
            this.finished = finished;
        }
    }

    Library(Context context) {
        prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE);
    }

    List<String> books() {
        return books(ALL);
    }

    List<String> books(String groupId) {
        synchronized (SHELF_LOCK) {
            List<String> pinned = new ArrayList<>();
            List<String> others = new ArrayList<>();
            for (String id : ids("books")) {
                if (!ALL.equals(groupId) && !groupOf(id).equals(groupId)) continue;
                if (isPinned(id)) pinned.add(id);
                else others.add(id);
            }
            pinned.addAll(others);
            return pinned;
        }
    }

    private List<String> ids(String key) {
        List<String> ids = new ArrayList<>();
        try {
            JSONArray list = new JSONArray(prefs.getString(key, "[]"));
            for (int i = 0; i < list.length(); i++) {
                ids.add(list.getString(i));
            }
        } catch (JSONException ignored) {
            // Preserve any readable IDs from an older or damaged index.
        }
        return ids;
    }

    boolean onShelf(String id) {
        synchronized (SHELF_LOCK) {
            return ids("books").contains(id);
        }
    }

    void opened(Book book) { opened(book, true); }

    /** An active reading session can have a saved position without a shelf entry. */
    void opened(Book book, boolean addToShelf) {
        synchronized (SHELF_LOCK) {
            opening(book, addToShelf).apply();
        }
    }

    private SharedPreferences.Editor opening(Book book, boolean addToShelf) {
        List<String> ids = ids("books");
        SharedPreferences.Editor edit = prefs.edit();
        if (ids.remove(book.id) || addToShelf) {
            ids.add(0, book.id);
            edit.putString("books", new JSONArray(ids).toString());
        }
        return edit.putString("title." + book.id, book.title)
                .putInt("sections." + book.id, book.chapterCount())
                .putString("active", book.id);
    }

    /** Publish a verified edition, its shelf metadata and its position in one edit. */
    void openAlternate(Book original, ReadingStart start) {
        synchronized (SHELF_LOCK) {
            Book next = start.book;
            boolean shelved = onShelf(original.id);
            SharedPreferences.Editor edit = opening(next, shelved);
            if (format(next.id).isEmpty()) edit.putString("format." + next.id, "在线");
            if (shelved) {
                String group = groupOf(original.id);
                if (!UNGROUPED.equals(group)) edit.putString("group." + next.id, group);
                if (isPinned(original.id)) edit.putBoolean("pinned." + next.id, true);
            }
            putPosition(edit, next, start.chapter, start.offset, start.progress());
            edit.apply();
        }
    }

    String groupOf(String bookId) { return prefs.getString("group." + bookId, UNGROUPED); }

    List<Group> groups() {
        synchronized (SHELF_LOCK) {
            List<Group> groups = new ArrayList<>();
            for (String id : ids("groups")) {
                String name = prefs.getString("groupName." + id, null);
                if (name != null) groups.add(new Group(id, name));
            }
            return groups;
        }
    }

    String selectedGroup() {
        synchronized (SHELF_LOCK) {
            String selected = prefs.getString("selectedGroup", ALL);
            return UNGROUPED.equals(selected) || prefs.contains("groupName." + selected) ? selected : ALL;
        }
    }

    void selectGroup(String id) {
        synchronized (SHELF_LOCK) {
            if (!ALL.equals(id) && !UNGROUPED.equals(id)) requireGroup(id);
            prefs.edit().putString("selectedGroup", id).apply();
        }
    }

    String createGroup(String name) { return createGroup(name, Collections.emptyList()); }

    String createGroup(String name, Collection<String> initialBooks) {
        synchronized (SHELF_LOCK) {
            String validName = checkedName(name, null);
            List<String> groups = ids("groups");
            if (groups.size() >= 50) throw new IllegalArgumentException("最多可以创建 50 个分组。");
            String id = UUID.randomUUID().toString();
            groups.add(id);
            SharedPreferences.Editor edit = prefs.edit().putString("groups", new JSONArray(groups).toString())
                    .putString("groupName." + id, validName);
            assignBooks(edit, initialBooks, id);
            edit.apply();
            return id;
        }
    }

    void renameGroup(String id, String name) {
        synchronized (SHELF_LOCK) {
            requireGroup(id);
            prefs.edit().putString("groupName." + id, checkedName(name, id)).apply();
        }
    }

    private String checkedName(String input, String exceptId) {
        String name = input == null ? "" : input.replaceAll("^[\\s\\p{Z}]+|[\\s\\p{Z}]+$", "");
        if (name.isEmpty()) throw new IllegalArgumentException("请输入分组名称。");
        if (name.length() > 20) throw new IllegalArgumentException("分组名称最多 20 个字。");
        if ("全部".equals(name) || "未分组".equals(name)) throw new IllegalArgumentException("这是内置分组的名称。");
        for (Group existing : groups()) {
            if (!existing.id.equals(exceptId) && existing.name.equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("已存在同名分组。");
            }
        }
        return name;
    }

    private void requireGroup(String id) {
        if (!prefs.contains("groupName." + id)) throw new IllegalArgumentException("这个分组已不存在。");
    }

    void moveBooks(Collection<String> bookIds, String groupId) {
        synchronized (SHELF_LOCK) {
            if (!UNGROUPED.equals(groupId)) requireGroup(groupId);
            SharedPreferences.Editor edit = prefs.edit();
            assignBooks(edit, bookIds, groupId);
            edit.apply();
        }
    }

    private void assignBooks(SharedPreferences.Editor edit, Collection<String> bookIds, String groupId) {
        if (bookIds.isEmpty()) return;
        Set<String> onShelf = new HashSet<>(ids("books"));
        for (String book : bookIds) {
            if (!onShelf.contains(book)) continue;
            if (UNGROUPED.equals(groupId)) edit.remove("group." + book);
            else edit.putString("group." + book, groupId);
        }
    }

    void dissolveGroup(String id) { removeGroup(id, null); }

    void deleteGroup(String id, Collection<String> confirmedMembers) {
        if (confirmedMembers == null) throw new IllegalArgumentException("请确认将移除的书籍。");
        removeGroup(id, confirmedMembers);
    }

    private void removeGroup(String id, Collection<String> confirmedMembers) {
        synchronized (SHELF_LOCK) {
            requireGroup(id);
            List<String> members = books(id);
            if (confirmedMembers != null && !new HashSet<>(members).equals(new HashSet<>(confirmedMembers))) {
                throw new IllegalArgumentException("分组内的书籍已变动，请重新确认。");
            }
            List<String> groups = ids("groups");
            groups.remove(id);
            SharedPreferences.Editor edit = prefs.edit().remove("groupName." + id)
                    .putString("groups", new JSONArray(groups).toString());
            if (id.equals(selectedGroup())) edit.remove("selectedGroup");
            if (confirmedMembers != null) {
                removeBooks(edit, members);
            } else {
                for (String book : members) edit.remove("group." + book);
            }
            edit.apply();
        }
    }

    void removeBooks(Collection<String> bookIds) {
        synchronized (SHELF_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            removeBooks(edit, bookIds);
            edit.apply();
        }
    }

    private void removeBooks(SharedPreferences.Editor edit, Collection<String> bookIds) {
        Set<String> removed = new HashSet<>(bookIds);
        List<String> retained = ids("books");
        for (Iterator<String> it = retained.iterator(); it.hasNext();) {
            String id = it.next();
            if (!removed.contains(id)) continue;
            it.remove();
            for (String prefix : SHELF_RECORD_KEYS) edit.remove(prefix + id);
        }
        if (removed.contains(active())) edit.remove("active");
        // The immutable parsed content and its format are reusable if the user imports it again.
        edit.putString("books", new JSONArray(retained).toString());
    }

    String title(String id) { return prefs.getString("title." + id, "未命名书籍"); }
    String format(String id) { return prefs.getString("format." + id, ""); }
    void setFormat(String id, String format) {
        prefs.edit().putString("format." + id, format).apply();
    }
    int sections(String id) { return prefs.getInt("sections." + id, 1); }
    int chapter(String id) { return prefs.getInt("chapter." + id, 0); }
    int offset(String id) { return prefs.getInt("offset." + id, 0); }
    String chapterLink(String id) { return prefs.getString("chapterLink." + id, ""); }
    int resumeChapter(Book book) {
        int linked = book.chapterForLink(chapterLink(book.id));
        return linked >= 0 ? linked : Math.max(0, Math.min(chapter(book.id), book.chapterCount() - 1));
    }

    String active() { return prefs.getString("active", ""); }
    void backToShelf() { prefs.edit().remove("active").apply(); }

    boolean gridMode() { return prefs.getBoolean("grid", false); }
    void setGridMode(boolean grid) { prefs.edit().putBoolean("grid", grid).apply(); }

    boolean isPinned(String id) { return prefs.getBoolean("pinned." + id, false); }
    void setPinned(String id, boolean pinned) {
        synchronized (SHELF_LOCK) {
            if (ids("books").contains(id)) {
                prefs.edit().putBoolean("pinned." + id, pinned).apply();
            }
        }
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
        synchronized (SHELF_LOCK) {
            if (!prefs.contains("sections." + id) && !ids("books").contains(id)) return;
            SharedPreferences.Editor edit = prefs.edit();
            putPosition(edit, book, chapter, offset, progress);
            edit.apply();
        }
    }

    private static void putPosition(SharedPreferences.Editor edit, Book book, int chapter, int offset, float progress) {
        String id = book.id;
        edit.putInt("chapter." + id, chapter).putInt("offset." + id, offset)
                .putString("chapterTitle." + id, book.chapterTitle(chapter))
                .putFloat("progress." + id, progress);
        String link = book.stableChapterLink(chapter);
        if (link.isEmpty()) edit.remove("chapterLink." + id); else edit.putString("chapterLink." + id, link);
    }

    ListenBookmark listenBookmark(String id) {
        synchronized (SHELF_LOCK) {
            String raw = prefs.getString("listen." + id, null);
            if (raw == null) return null;
            try {
                JSONObject value = new JSONObject(raw);
                if (value.optInt("version", 0) != 1) return null;
                return new ListenBookmark(Math.max(0, value.optInt("chapter", 0)),
                        Math.max(0, value.optInt("offset", 0)), value.optBoolean("finished", false));
            } catch (JSONException e) {
                return null;
            }
        }
    }

    /** Ignore stale callbacks after removal, but allow bookmarks for direct reads. */
    boolean saveListenBookmark(String id, int chapter, int offset, boolean finished) {
        if (id == null || !id.matches("[0-9a-f]{64}")) return false;
        synchronized (SHELF_LOCK) {
            if (!ids("books").contains(id) && !prefs.contains("sections." + id)) return false;
            JSONObject value = new JSONObject();
            try {
                value.put("version", 1);
                value.put("chapter", Math.max(0, chapter));
                value.put("offset", Math.max(0, offset));
                value.put("finished", finished);
            } catch (JSONException ignored) {
                return false;
            }
            prefs.edit().putString("listen." + id, value.toString()).apply();
            return true;
        }
    }
}
