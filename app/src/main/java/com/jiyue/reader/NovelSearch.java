package com.jiyue.reader;

import android.content.Context;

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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

class NovelSearch {
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private static final int SOURCE_LIMIT = 30;
    private static final ScheduledThreadPoolExecutor TIMEOUTS = new ScheduledThreadPoolExecutor(1);
    static {
        TIMEOUTS.setRemoveOnCancelPolicy(true);
        TIMEOUTS.setKeepAliveTime(30, TimeUnit.SECONDS);
        TIMEOUTS.allowCoreThreadTimeOut(true);
    }
    private final long sourceTimeoutMillis;
    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([a-zA-Z0-9_.:-]+)");
    private static final Pattern EMPTY = Pattern.compile(
            "(?:没有找到|未找到|没有搜索到)\\s*(?:相关|符合|匹配|任何|您|与|书籍|作品|记录|结果|《|[！!。]|$)|"
                    + "(?:暂无|没有|无)\\s*(?:搜索结果|相关(?:书籍|作品|小说|记录|结果)|符合条件的(?:书籍|记录|作品))|"
                    + "共\\s*0\\s*(?:条记录|条结果|本书)|\\bno (?:results|records)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern THROTTLED = Pattern.compile("(搜索|查询|请求|访问)(过于频繁|太频繁)|两次搜索.{0,12}间隔|请.{0,4}不要在短时间内.{0,8}搜索|too many requests", Pattern.CASE_INSENSITIVE);

    NovelSearch() {
        this(TimeUnit.SECONDS.toMillis(20));
    }

    NovelSearch(long sourceTimeoutMillis) {
        this.sourceTimeoutMillis = sourceTimeoutMillis;
    }

    static final class Source {
        final String id;
        final String name;
        final String ruleBaseUrl;
        final String defaultUrl;
        final String baseUrl;
        final boolean enabled;
        final JSONObject rule;

        Source(JSONObject rule, String id, String baseUrl, boolean enabled) {
            this(rule, id, rule.optString("name"), rule.optString("url"), baseUrl, enabled);
        }

        Source(JSONObject rule, String id, String name, String defaultUrl, String baseUrl, boolean enabled) {
            this.rule = rule;
            this.id = id;
            this.name = name;
            this.ruleBaseUrl = validateBase(rule.optString("url"));
            this.defaultUrl = validateBase(defaultUrl);
            this.baseUrl = validateBase(baseUrl);
            this.enabled = enabled;
        }

        Source withBaseUrl(String baseUrl, boolean enabled) {
            return new Source(rule, id, name, defaultUrl, baseUrl, enabled);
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
        final List<SourceState> sourceStates = new ArrayList<>();
        int attempted;
        int completed;
    }

    enum SourceStatus { QUEUED, RUNNING, SUCCEEDED, FAILED }

    static final class SourceState {
        final Source source;
        final SourceStatus status;
        final int hitCount;
        final String failure;

        SourceState(Source source, SourceStatus status, int hitCount, String failure) {
            this.source = source;
            this.status = status;
            this.hitCount = hitCount;
            this.failure = failure;
        }
    }

    static final class ImportResult {
        final int added, duplicates;
        final String firstDuplicateName;

        ImportResult(int added, int duplicates, String firstDuplicateName) {
            this.added = added;
            this.duplicates = duplicates;
            this.firstDuplicateName = firstDuplicateName;
        }
    }

    static synchronized List<Source> loadSources(Context context) {
        return new SourceCatalog(context).visible();
    }

    static synchronized List<Source> sourceTemplates(Context context) {
        return new SourceCatalog(context).templates();
    }

    static synchronized ImportResult importKnownSite(Context context, String address) {
        return new SourceCatalog(context).importKnownSite(address);
    }

    static synchronized ImportResult importSources(Context context, String json) {
        return new SourceCatalog(context).importRules(json);
    }

    static synchronized ImportResult importSite(Context context, String url, Source template) {
        return new SourceCatalog(context).importSite(url, template);
    }

    static synchronized void saveSource(Context context, Source source, String url, boolean enabled) {
        new SourceCatalog(context).save(source, url, enabled);
    }

    static synchronized void deleteSource(Context context, Source source) {
        new SourceCatalog(context).delete(source.id);
    }

    static String validateBase(String input) {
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
        BlockingQueue<SearchUpdate> updates = new LinkedBlockingQueue<>();
        List<SourceSearch> searches = new ArrayList<>();
        for (Source source : sources) {
            if (source.enabled) searches.add(new SourceSearch(source, query, updates));
        }
        if (searches.isEmpty()) return new Report();
        checkInterrupted();
        SearchOrder order = new SearchOrder(query);
        if (onPartial != null) onPartial.accept(snapshot(searches, order));
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(searches.size(), 4));
        try {
            for (SourceSearch search : searches) {
                checkInterrupted();
                workers.execute(search);
            }
            int finished = 0;
            while (finished < searches.size()) {
                SearchUpdate update = updates.take();
                SourceSearch search = update.search;
                if (update.finished) {
                    search.collect();
                    finished++;
                } else {
                    search.state = new SourceState(search.source, SourceStatus.RUNNING, -1, "");
                }
                if (onPartial != null && finished < searches.size()) onPartial.accept(snapshot(searches, order));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消搜索");
        } finally {
            workers.shutdownNow();
        }
        return snapshot(searches, order);
    }

    private static final class SearchUpdate {
        final SourceSearch search;
        final boolean finished;

        SearchUpdate(SourceSearch search, boolean finished) {
            this.search = search;
            this.finished = finished;
        }
    }

    private final class SourceSearch extends FutureTask<List<Hit>> {
        final Source source;
        final BlockingQueue<SearchUpdate> updates;
        // Only the aggregate caller updates these fields, including when a timeout races a result.
        SourceState state;
        List<Hit> hits = Collections.emptyList();

        SourceSearch(Source source, String query, BlockingQueue<SearchUpdate> updates) {
            super(() -> search(source, query));
            this.source = source;
            this.updates = updates;
            state = new SourceState(source, SourceStatus.QUEUED, -1, "");
        }

        @Override public void run() {
            // A queued source gets its full time budget when a worker is available.
            updates.add(new SearchUpdate(this, false));
            Future<?> alarm = TIMEOUTS.schedule(() -> cancel(true), sourceTimeoutMillis, TimeUnit.MILLISECONDS);
            try {
                super.run();
            } finally {
                alarm.cancel(false);
            }
        }

        @Override protected void done() {
            updates.add(new SearchUpdate(this, true));
        }

        void collect() throws InterruptedException {
            try {
                hits = get();
                state = new SourceState(source, SourceStatus.SUCCEEDED, hits.size(), "");
            } catch (CancellationException e) {
                String budget = sourceTimeoutMillis % 1000 == 0 ? sourceTimeoutMillis / 1000 + " 秒" : sourceTimeoutMillis + " 毫秒";
                state = new SourceState(source, SourceStatus.FAILED, -1, "书源搜索总耗时已达 " + budget + "（从开始执行计时）");
            } catch (ExecutionException e) {
                String message = e.getCause().getMessage();
                state = new SourceState(source, SourceStatus.FAILED, -1, message == null || message.isEmpty() ? "书源请求失败" : message);
            }
        }
    }

    private static Report snapshot(List<SourceSearch> searches, SearchOrder order) {
        Report report = new Report();
        report.attempted = searches.size();
        // Stable sort preserves the configured source order for equally relevant hits.
        for (SourceSearch search : searches) {
            SourceState state = search.state;
            report.sourceStates.add(state);
            if (state.status == SourceStatus.FAILED || state.status == SourceStatus.SUCCEEDED) report.completed++;
            report.hits.addAll(search.hits);
        }
        report.hits.sort(order);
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
        SearchOrder order = new SearchOrder(query);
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
            if (order.matches(hit)) result.add(hit);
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
                if (!direct.url.equals(source.baseUrl) && !direct.title.isEmpty()) {
                    if (order.matches(direct)) result.add(direct);
                    return result;
                }
            }
            String pageText = doc.text();
            if (THROTTLED.matcher(pageText).find()) throw new IOException("站点提示请求过于频繁");
            if (doc.selectFirst("form#challenge-form") != null || pageText.contains("请先完成人机验证")
                    || doc.title().equalsIgnoreCase("Just a moment...")) {
                throw new IOException("站点返回了访问验证页");
            }
            if (!EMPTY.matcher(pageText).find()) {
                String reason = rows.isEmpty() ? "已收到页面，书源规则未匹配到结果列表"
                        : "已收到结果列表，未识别到有效的站内书籍链接";
                String title = doc.title();
                if (title.length() > 60) title = title.substring(0, 60) + "…";
                throw new IOException(title.isEmpty() ? reason : reason + "（页面标题：" + title + "）");
            }
        }
        result.sort(order);
        return result.size() > SOURCE_LIMIT ? new ArrayList<>(result.subList(0, SOURCE_LIMIT)) : result;
    }

    private static String field(Element row, String selector) {
        if (selector.isEmpty()) return "";
        Element field = row.selectFirst(selector);
        return field == null ? "" : field.hasAttr("content") ? field.attr("content").trim() : field.text();
    }

    private static final class SearchOrder implements Comparator<Hit> {
        private static final Pattern SEPARATORS = Pattern.compile("[\\s\\p{Z}\\p{P}]+");
        private static final Pattern GENRE_TAG = Pattern.compile(
                "^\\s*[\\[【](?:玄幻|奇幻|武侠|仙侠|都市|言情|历史|军事|科幻|游戏|网游|体育|悬疑|灵异|"
                        + "轻小说|二次元|其他|其它)(?:小说)?[\\]】]\\s*(?=\\S)");
        private static final Match NONE = new Match(false, Integer.MAX_VALUE, Integer.MAX_VALUE);
        private static final Comparator<Match> BEST_FIRST = Comparator
                .comparing((Match m) -> !m.inTitle)
                .thenComparingInt(m -> m.fieldLength)
                .thenComparingInt(m -> m.position);

        private final String query;
        private final Map<Hit, Match> ranks = new IdentityHashMap<>();

        SearchOrder(String query) {
            this.query = fold(Normalizer.normalize(query, Normalizer.Form.NFKC));
        }

        private static String fold(String text) {
            return SEPARATORS.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
        }

        boolean matches(Hit hit) { return rank(hit) != NONE; }

        @Override public int compare(Hit left, Hit right) {
            return BEST_FIRST.compare(rank(left), rank(right));
        }

        private Match rank(Hit hit) {
            Match cached = ranks.get(hit);
            if (cached != null) return cached;
            if (query.isEmpty()) return NONE;
            String title = Normalizer.normalize(hit.title, Normalizer.Form.NFKC);
            String plain = GENRE_TAG.matcher(title).replaceFirst("");
            Match match = find(fold(plain), true);
            if (match == NONE && !plain.equals(title)) match = find(fold(title), true);
            if (match == NONE) match = find(fold(Normalizer.normalize(hit.author, Normalizer.Form.NFKC)), false);
            if (match != NONE) ranks.put(hit, match);
            return match;
        }

        private Match find(String field, boolean inTitle) {
            int position = field.indexOf(query);
            if (position < 0) return NONE;
            // For a contained query, each extra code point is one insertion away from an exact match.
            return new Match(inTitle, field.codePointCount(0, field.length()), field.codePointCount(0, position));
        }
    }

    private static final class Match {
        final boolean inTitle;
        final int fieldLength;
        final int position;

        Match(boolean inTitle, int fieldLength, int position) {
            this.inTitle = inTitle;
            this.fieldLength = fieldLength;
            this.position = position;
        }
    }

    String resolve(Source source, String pageUrl, String link) throws IOException {
        try {
            URI base = URI.create(source.baseUrl);
            URI original = URI.create(source.defaultUrl);
            URI ruleBase = URI.create(source.ruleBaseUrl);
            URI page = URI.create(pageUrl);
            String target = link.trim().replace(" ", "%20");
            // URI.resolve("?page=2") drops the last path component on Android and the JVM.
            if (target.startsWith("?")) target = page.getRawPath() + target;
            URI uri = page.resolve(target).normalize();
            if (uri.getRawUserInfo() != null || !sameOrigin(uri, base) && !sameOrigin(uri, original) && !sameOrigin(uri, ruleBase)) {
                throw new IOException("书源链接指向了其他站点");
            }
            String path = uri.getRawPath();
            if (path == null) path = "";
            if (sameOrigin(uri, base) && path.startsWith(base.getRawPath())) {
                path = path.substring(base.getRawPath().length());
            } else if (sameOrigin(uri, original) && path.startsWith(original.getRawPath())) {
                path = path.substring(original.getRawPath().length());
            } else if (sameOrigin(uri, ruleBase) && path.startsWith(ruleBase.getRawPath())) {
                path = path.substring(ruleBase.getRawPath().length());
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
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sourceTimeoutMillis);
        for (int i = 0; i <= 4; i++) {
            checkInterrupted();
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) throw new SocketTimeoutException("书源响应超时");
            HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
            String timeoutReason = "连接书源超时";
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
                    connection.connect();
                    timeoutReason = "发送请求超时";
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(body);
                    }
                } else {
                    connection.connect();
                }
                timeoutReason = "等待书源响应超时";
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) throw new IOException("书源返回了无效跳转");
                    url = resolve(source, url, location);
                    if (status != 307 && status != 308) method = "GET";
                    continue;
                }
                if (status == 429) throw new IOException("书源返回 HTTP 429（请求过于频繁）");
                if (status == 403) throw new IOException("书源返回 HTTP 403（拒绝访问）");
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
                timeoutReason = "读取书源页面超时";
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
                throw new IOException(timeoutReason, e);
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

    static byte[] read(InputStream in, int limit, long deadline) throws IOException {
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
