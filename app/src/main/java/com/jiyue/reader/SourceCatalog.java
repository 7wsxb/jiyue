package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;

/** One snapshot of the bundled rules, imported definitions and user overrides. */
final class SourceCatalog {
    private static final String IMPORTED = "imported.rules";
    private final SharedPreferences prefs;
    private final Map<String, NovelSearch.Source> sources = new LinkedHashMap<>();
    private final Map<String, String> bundledIds = new HashMap<>();
    private final Map<String, JSONObject> imported = new LinkedHashMap<>();

    SourceCatalog(Context context) {
        prefs = context.getSharedPreferences("novel-sources", Context.MODE_PRIVATE);
        try (InputStream input = context.getAssets().open("novel-sources.json")) {
            JSONArray bundled = new JSONArray(new String(NovelSearch.read(input, 256 * 1024, Long.MAX_VALUE),
                    StandardCharsets.UTF_8));
            for (int i = 0; i < bundled.length(); i++) {
                JSONObject rule = bundled.getJSONObject(i);
                String url = rule.getString("url");
                String id = rule.getString("id");
                bundledIds.put(key(url), id);
                load(rule, id, rule.getString("name"), url, rule.optBoolean("enabled", true));
            }
            JSONArray entries = new JSONArray(prefs.getString(IMPORTED, "[]"));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                String id = entry.getString("id");
                imported.put(id, entry);
                load(entry.getJSONObject("rule"), id, entry.getString("name"), entry.getString("url"),
                        entry.getBoolean("enabled"));
            }
        } catch (IOException | JSONException e) {
            checkCancellation();
            throw new IllegalStateException("无法读取书源配置", e);
        }
    }

    private void load(JSONObject rule, String id, String name, String url, boolean enabled) {
        sources.put(id, new NovelSearch.Source(rule, id, name, url, prefs.getString(id + ".url", url),
                prefs.getBoolean(id + ".enabled", enabled)));
    }

    List<NovelSearch.Source> visible() {
        List<NovelSearch.Source> result = new ArrayList<>();
        for (NovelSearch.Source source : sources.values()) {
            if (!prefs.getBoolean(source.id + ".deleted", false)) result.add(source);
        }
        return result;
    }

    List<NovelSearch.Source> templates() {
        List<NovelSearch.Source> templates = new ArrayList<>();
        Set<String> rules = new HashSet<>();
        for (NovelSearch.Source source : sources.values()) {
            if (rules.add(source.rule.toString())) templates.add(source);
        }
        return templates;
    }

    NovelSearch.ImportResult importKnownSite(String url) {
        checkCancellation();
        String address = key(url);
        NovelSearch.Source existing = findOther(address, null);
        if (existing != null) return new NovelSearch.ImportResult(0, 1, existing.name);
        String id = bundledIds.get(address);
        if (id == null) return null;
        checkCancellation();
        prefs.edit().remove(id + ".deleted").remove(id + ".url").remove(id + ".enabled").apply();
        return new NovelSearch.ImportResult(1, 0, "");
    }

    private NovelSearch.Source findOther(String key, String exceptId) {
        for (NovelSearch.Source source : visible()) {
            if (!source.id.equals(exceptId) && (key.equals(key(source.baseUrl)) || key.equals(key(source.defaultUrl)))) {
                return source;
            }
        }
        return null;
    }

    void save(NovelSearch.Source source, String url, boolean enabled) {
        NovelSearch.Source current = sources.get(source.id);
        if (current == null || prefs.getBoolean(source.id + ".deleted", false)) {
            throw new IllegalArgumentException("该书源已删除");
        }
        String base = NovelSearch.validateBase(url);
        String key = key(base);
        // Older installations could assign the same mirror to several sources. Their switches remain editable.
        if (!key.equals(key(current.baseUrl))) {
            NovelSearch.Source other = findOther(key, source.id);
            if (other != null) throw new IllegalArgumentException("书源地址重复，已用于「" + other.name + "」。");
        }
        prefs.edit().putString(source.id + ".url", base).putBoolean(source.id + ".enabled", enabled).apply();
    }

    void delete(String id) {
        SharedPreferences.Editor edit = prefs.edit().remove(id + ".url").remove(id + ".enabled");
        if (imported.remove(id) != null) edit.putString(IMPORTED, new JSONArray(imported.values()).toString());
        if (bundledIds.containsValue(id)) edit.putBoolean(id + ".deleted", true);
        edit.apply();
    }

    NovelSearch.ImportResult importRules(String json) {
        checkCancellation();
        try {
            JSONTokener reader = new JSONTokener(json);
            Object root = reader.nextValue();
            if (reader.nextClean() != 0) throw new JSONException("Unexpected trailing text");
            JSONArray rules;
            if (root instanceof JSONObject) rules = new JSONArray().put(root);
            else if (root instanceof JSONArray) rules = (JSONArray) root;
            else throw new IllegalArgumentException("请选择极阅格式的书源 JSON 对象或数组。");
            if (rules.length() == 0) throw new IllegalArgumentException("文件中没有书源。");
            Batch batch = new Batch();
            for (int i = 0; i < rules.length(); i++) {
                checkCancellation();
                JSONObject rule = rules.getJSONObject(i);
                batch.add(rule, required(rule, "name"), required(rule, "url"), rule.optBoolean("enabled", true));
            }
            return batch.finish();
        } catch (JSONException e) {
            throw new IllegalArgumentException("书源 JSON 格式有误，请检查文件。", e);
        }
    }

    NovelSearch.ImportResult importSite(String url, NovelSearch.Source template) {
        String base = NovelSearch.validateBase(url);
        try {
            Batch batch = new Batch();
            batch.add(template.rule, URI.create(base).getHost(), base, true);
            return batch.finish();
        } catch (JSONException e) {
            throw new IllegalArgumentException("书源模板格式有误。", e);
        }
    }

    private final class Batch {
        final Map<String, String> names = new HashMap<>();
        final SharedPreferences.Editor edit = prefs.edit();
        int added, duplicates;
        String firstDuplicateName = "";

        Batch() {
            for (NovelSearch.Source source : visible()) {
                names.putIfAbsent(key(source.baseUrl), source.name);
                names.putIfAbsent(key(source.defaultUrl), source.name);
            }
        }

        void add(JSONObject rule, String name, String url, boolean enabled) throws JSONException {
            String address = key(url);
            String existing = names.get(address);
            if (existing != null) {
                if (duplicates++ == 0) firstDuplicateName = existing;
                return;
            }
            required(rule.optJSONObject("search"), "url");
            required(rule.optJSONObject("search"), "result");
            required(rule.optJSONObject("search"), "bookName");
            required(rule.optJSONObject("toc"), "item");
            required(rule.optJSONObject("chapter"), "content");
            String id = bundledIds.get(address);
            if (id == null) {
                // File-provided IDs need not be globally unique. Stable local IDs also identify downloaded books.
                id = "import-" + UUID.nameUUIDFromBytes(address.getBytes(StandardCharsets.UTF_8));
            }
            JSONObject entry = new JSONObject().put("id", id).put("url", url).put("name", name)
                    .put("enabled", enabled).put("rule", rule);
            imported.put(id, entry);
            edit.remove(id + ".deleted");
            names.put(address, name);
            added++;
        }

        NovelSearch.ImportResult finish() {
            if (added > 0) {
                String records = new JSONArray(imported.values()).toString();
                checkCancellation();
                edit.putString(IMPORTED, records).apply();
            }
            return new NovelSearch.ImportResult(added, duplicates, firstDuplicateName);
        }
    }

    private static void checkCancellation() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("操作已取消");
    }

    private static String required(JSONObject object, String field) {
        Object value = object == null ? null : object.opt(field);
        if (value instanceof String && !((String) value).trim().isEmpty()) return ((String) value).trim();
        throw new IllegalArgumentException("书源规则缺少有效的 " + field + " 字段。");
    }

    private static String key(String url) {
        URI uri = URI.create(NovelSearch.validateBase(url));
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        return "https://" + host + (port == -1 || port == 443 ? "" : ":" + port) + uri.getRawPath();
    }
}
