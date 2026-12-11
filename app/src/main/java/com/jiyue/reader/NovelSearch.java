package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

class NovelSearch {
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private static final int SOURCE_LIMIT = 30;
    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([a-zA-Z0-9_.:-]+)");
    private static final Pattern EMPTY = Pattern.compile("没有找到|未找到|没有搜索到|暂无搜索结果|没有相关|没有符合|无符合|无相关|no results|no records", Pattern.CASE_INSENSITIVE);

    static final class Source {
        final String id;
        final String name;
        final String defaultUrl;
        final String baseUrl;
        final boolean enabled;
        final JSONObject rule;

        Source(JSONObject rule, String id, String baseUrl, boolean enabled) {
            this.rule = rule;
            this.id = id;
            this.name = rule.optString("name");
            this.defaultUrl = validateBase(rule.optString("url"));
            this.baseUrl = validateBase(baseUrl);
            this.enabled = enabled;
        }

        Source withBaseUrl(String baseUrl, boolean enabled) {
            return new Source(rule, id, baseUrl, enabled);
        }
    }

    static final class Hit {
        final Source source;
        final String title;
        final String author;
        final String url;
        final String latest;

        Hit(Source source, String title, String author, String url, String latest) {
            this.source = source;
            this.title = title;
            this.author = author;
            this.url = url;
            this.latest = latest;
        }
    }

    static final class Report {
        final List<Hit> hits = new ArrayList<>();
        final Map<String, String> failures = new LinkedHashMap<>();
        int attempted;
        int completed;
    }

    static List<Source> loadSources(Context context) {
        SharedPreferences settings = context.getSharedPreferences("novel-sources", Context.MODE_PRIVATE);
        List<Source> sources = new ArrayList<>();
        try (InputStream in = context.getAssets().open("novel-sources.json")) {
            JSONArray rules = new JSONArray(new String(read(in, 256 * 1024, Long.MAX_VALUE), StandardCharsets.UTF_8));
            for (int i = 0; i < rules.length(); i++) {
                JSONObject rule = rules.getJSONObject(i);
                String id = rule.getString("id");
                sources.add(new Source(rule, id, settings.getString(id + ".url", rule.getString("url")),
                        settings.getBoolean(id + ".enabled", rule.optBoolean("enabled", true))));
            }
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("内置书源配置无法读取", e);
        }
        return sources;
    }

    static void saveSource(Context context, Source source, String url, boolean enabled) {
        Source updated = source.withBaseUrl(url, enabled);
        context.getSharedPreferences("novel-sources", Context.MODE_PRIVATE).edit()
                .putString(source.id + ".url", updated.baseUrl)
                .putBoolean(source.id + ".enabled", enabled).apply();
    }

    private static String validateBase(String input) {
        try {
            URI uri = URI.create(input.trim()).normalize();
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && uri.getPort() <= 65535) {
                String address = uri.toASCIIString();
                return address.endsWith("/") ? address : address + "/";
            }
        } catch (IllegalArgumentException ignored) {
            // Show the same actionable message for malformed and unsupported addresses.
        }
        throw new IllegalArgumentException("请输入有效的 HTTPS 书源地址，可包含目录，例如 https://example.com/");
    }

    Report aggregate(List<Source> sources, String input) throws IOException {
        return aggregate(sources, input, null);
    }

    Report aggregate(List<Source> sources, String input, Consumer<Report> onPartial) throws IOException {
        String query = input.trim();
        if (query.isEmpty()) return new Report();
        if (query.codePointCount(0, query.length()) > 200) throw new IOException("搜索词最多 200 字");
        List<Source> enabled = new ArrayList<>();
        for (Source source : sources) {
            if (source.enabled) enabled.add(source);
        }
        if (enabled.isEmpty()) return new Report();
        checkInterrupted();
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(enabled.size(), 4));
        CompletionService<List<Hit>> queue = new ExecutorCompletionService<>(workers);
        Map<Future<List<Hit>>, Source> waiting = new HashMap<>();
        Map<Source, List<Hit>> found = new HashMap<>();
        Map<Source, String> failed = new HashMap<>();
        String key = normalize(query);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            for (Source source : enabled) {
                waiting.put(queue.submit(() -> search(source, query)), source);
            }
            while (!waiting.isEmpty()) {
                Future<List<Hit>> ready = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (ready == null) {
                    for (Source source : waiting.values()) failed.put(source, "书源响应超时");
                    break;
                }
                Source source = waiting.remove(ready);
                try {
                    found.put(source, ready.get());
                } catch (ExecutionException e) {
                    String message = e.getCause().getMessage();
                    failed.put(source, message == null ? "书源请求失败" : message);
                }
                if (onPartial != null && !waiting.isEmpty()) onPartial.accept(snapshot(enabled, found, failed, key));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消搜索");
        } finally {
            workers.shutdownNow();
        }
        return snapshot(enabled, found, failed, key);
    }

    private static Report snapshot(List<Source> enabled, Map<Source, List<Hit>> found,
                                   Map<Source, String> failed, String key) {
        Report report = new Report();
        report.attempted = enabled.size();
        report.completed = found.size() + failed.size();
        // Stable sort preserves the configured source order for equally relevant hits.
        for (Source source : enabled) {
            if (found.containsKey(source)) report.hits.addAll(found.get(source));
            if (failed.containsKey(source)) report.failures.put(source.name, failed.get(source));
        }
        report.hits.sort((left, right) -> Integer.compare(score(right, key), score(left, key)));
        return report;
    }

    List<Hit> search(Source source, String query) throws IOException {
        JSONObject search = source.rule.optJSONObject("search");
        if (search == null) throw new IOException("书源缺少搜索规则");
        String encoding = search.optString("charset", "UTF-8");
        String pattern = search.optString("url");
        String url = resolve(source, source.baseUrl, pattern.replace("%s", URLEncoder.encode(query, encoding)));
        String method = search.optString("method", "get").toUpperCase(Locale.ROOT);
        String data = formData(search.optString("data"), query, encoding);
        if ("GET".equals(method) && !data.isEmpty()) {
            url += (url.contains("?") ? "&" : "?") + data;
            data = "";
        }
        Document doc = request(source, method, url, data, encoding);
        return parse(source, doc, query);
    }

    private static String formData(String template, String query, String encoding) throws IOException {
        if (template.isEmpty()) return "";
        try {
            // so-novel stores its flat form map as a lenient JSON object. Substitute after parsing
            // so punctuation in a book title cannot become a second form field.
            JSONObject fields = new JSONObject(template);
            StringBuilder form = new StringBuilder();
            for (Iterator<String> it = fields.keys(); it.hasNext(); ) {
                String name = it.next();
                if (form.length() > 0) form.append('&');
                form.append(URLEncoder.encode(name, encoding)).append('=')
                        .append(URLEncoder.encode(fields.getString(name).replace("%s", query), encoding));
            }
            return form.toString();
        } catch (JSONException e) {
            throw new IOException("书源搜索表单格式错误", e);
        }
    }

    List<Hit> parse(Source source, Document doc, String query) throws IOException {
        JSONObject rule = source.rule.optJSONObject("search");
        Elements rows = doc.select(rule.optString("result"));
        List<Hit> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String key = normalize(query);
        for (Element row : rows) {
            Element title = row.selectFirst(rule.optString("bookName"));
            if (title == null || title.text().isEmpty()) continue;
            Element link = title.hasAttr("href") ? title : title.selectFirst("a[href]");
            String linkSelector = rule.optString("bookUrl");
            if (!linkSelector.isEmpty()) link = row.selectFirst(linkSelector);
            if (link == null || link.attr("href").isEmpty()) continue;
            String url;
            try {
                url = resolve(source, doc.location(), link.attr("href"));
            } catch (IOException ignored) {
                continue;
            }
            if (!seen.add(url)) continue;
            String author = field(row, rule.optString("author")).replaceFirst("^\\s*(?:作者|作家)\\s*[：:]\\s*", "");
            Hit hit = new Hit(source, title.text(), author, url, field(row, rule.optString("latestChapter")));
            if (score(hit, key) > 0) result.add(hit);
        }
        if (seen.isEmpty()) {
            // Some so-novel sites return the book detail directly for an exact title.
            Element name = doc.selectFirst("meta[property='og:novel:book_name'][content]");
            if (name != null) {
                Element canonical = doc.selectFirst("link[rel=canonical][href], meta[property='og:url'][content]");
                String url = canonical == null ? doc.location() : canonical.hasAttr("href")
                        ? canonical.attr("href") : canonical.attr("content");
                String author = field(doc, "meta[property='og:novel:author']");
                String latest = field(doc, "meta[property='og:novel:latest_chapter_name'], meta[property='og:novel:lastest_chapter_name']");
                Hit direct = new Hit(source, name.attr("content").trim(), author,
                        resolve(source, doc.location(), url), latest);
                if (!direct.url.equals(source.baseUrl) && !direct.title.isEmpty() && score(direct, key) > 0) {
                    result.add(direct);
                    return result;
                }
            }
            if (!EMPTY.matcher(doc.text()).find()) throw new IOException("未识别搜索页面，书源规则可能已变更");
        }
        result.sort((left, right) -> Integer.compare(score(right, key), score(left, key)));
        return result.size() > SOURCE_LIMIT ? new ArrayList<>(result.subList(0, SOURCE_LIMIT)) : result;
    }

    private static String field(Element row, String selector) {
        if (selector.isEmpty()) return "";
        Element field = row.selectFirst(selector);
        return field == null ? "" : field.hasAttr("content") ? field.attr("content").trim() : field.text();
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{P}]+", "");
    }

    private static int score(Hit hit, String key) {
        if (key.isEmpty()) return 0;
        return Math.max(scoreField(normalize(hit.title), key), scoreField(normalize(hit.author), key));
    }

    private static int scoreField(String value, String key) {
        if (value.equals(key)) return 100;
        if (value.startsWith(key)) return 80;
        if (value.contains(key)) return 60;
        return 0;
    }

    String resolve(Source source, String pageUrl, String link) throws IOException {
        try {
            URI base = URI.create(source.baseUrl);
            URI original = URI.create(source.defaultUrl);
            URI page = URI.create(pageUrl);
            String target = link.trim().replace(" ", "%20");
            // URI.resolve("?page=2") drops the last path component on Android and the JVM.
            if (target.startsWith("?")) target = page.getRawPath() + target;
            URI uri = page.resolve(target).normalize();
            if (uri.getRawUserInfo() != null || !sameOrigin(uri, base) && !sameOrigin(uri, original)) {
                throw new IOException("书源链接指向了其他站点");
            }
            String path = uri.getRawPath();
            if (path == null) path = "";
            if (sameOrigin(uri, base) && path.startsWith(base.getRawPath())) {
                path = path.substring(base.getRawPath().length());
            } else if (path.startsWith(original.getRawPath())) {
                path = path.substring(original.getRawPath().length());
            }
            while (path.startsWith("/")) path = path.substring(1);
            String query = uri.getRawQuery();
            return base.toASCIIString() + path + (query == null ? "" : "?" + query);
        } catch (IllegalArgumentException e) {
            throw new IOException("书源链接格式错误", e);
        }
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                && "https".equalsIgnoreCase(a.getScheme()) && "https".equalsIgnoreCase(b.getScheme())
                && (a.getPort() == -1 ? 443 : a.getPort()) == (b.getPort() == -1 ? 443 : b.getPort());
    }

    Document get(Source source, String url) throws IOException {
        return request(source, "GET", resolve(source, source.baseUrl, url), "", "UTF-8");
    }

    Document request(Source source, String method, String url, String data, String encoding) throws IOException {
        if (!method.equals("POST") && !method.equals("GET")) throw new IOException("不支持该书源请求方式");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        for (int i = 0; i <= 4; i++) {
            checkInterrupted();
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) throw new SocketTimeoutException("书源响应超时");
            HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
            try {
                connection.setConnectTimeout((int) Math.min(8000, remaining));
                connection.setReadTimeout((int) Math.min(10000, remaining));
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setRequestProperty("User-Agent", "JiYue/0.4 (Android reader)");
                connection.setRequestProperty("Accept", "text/html,application/xhtml+xml");
                connection.setRequestMethod(method);
                if (method.equals("POST")) {
                    byte[] body = data.getBytes(StandardCharsets.US_ASCII);
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(body.length);
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=" + encoding);
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(body);
                    }
                }
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) throw new IOException("书源返回了无效跳转");
                    url = resolve(source, url, location);
                    if (status != 307 && status != 308) method = "GET";
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("书源返回 HTTP " + status);
                String type = connection.getContentType();
                String charset = null;
                if (type != null) {
                    Matcher charsetName = CHARSET.matcher(type);
                    if (charsetName.find()) {
                        try {
                            charset = Charset.forName(charsetName.group(1)).name();
                        } catch (IllegalArgumentException ignored) {
                            // Let jsoup detect the response's BOM/meta charset.
                        }
                    }
                }
                long declaredLength = connection.getContentLengthLong();
                if (declaredLength > MAX_BODY) throw new IOException("书源页面过大");
                try (InputStream in = connection.getInputStream()) {
                    byte[] bytes = read(in, MAX_BODY, deadline);
                    if (declaredLength >= 0 && bytes.length != declaredLength) {
                        throw new EOFException("书源页面未传输完整");
                    }
                    return Jsoup.parse(new ByteArrayInputStream(bytes), charset, url);
                }
            } catch (UnknownHostException e) {
                throw new IOException("无法解析书源地址，请检查网络或书源网址", e);
            } catch (SocketTimeoutException e) {
                throw new IOException("书源响应超时", e);
            } catch (SSLException e) {
                throw new IOException("无法与书源建立安全连接", e);
            } catch (SocketException e) {
                throw new IOException("书源连接失败，请稍后重试", e);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("书源跳转次数过多");
    }

    private static byte[] read(InputStream in, int limit, long deadline) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            checkInterrupted();
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException("书源响应超时");
            if (out.size() + n > limit) throw new IOException("书源页面过大");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
    }
}
