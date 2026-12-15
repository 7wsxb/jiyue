package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;
import org.jsoup.select.NodeVisitor;

import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A selected search result is published only after every chapter has been indexed. */
final class NovelDownloader {
    interface Progress {
        void onProgress(int finished, int total);
    }

    interface Opening {
        void firstPage(String chapterLink, String title, String text, int offset);
        void ready(Book book, int chapter, String text);
        default void cacheFailed(Book book) {}
    }

    private static final int MAX_TOC_PAGES = 512;
    private static final int MAX_CHAPTER_PAGES = 128;
    private static final long MAX_TEXT_BYTES = 128L * 1024 * 1024;
    private static final int EXCERPT_LENGTH = 280;
    private static final int MAX_PREVIEW_PAGE_CHARS = 64 * 1024;
    private static final long PREVIEW_PAGE_LIFETIME_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final AtomicReference<PreviewedPart> LAST_PREVIEW = new AtomicReference<>();
    private static final Pattern PAGE_RANGE = Pattern.compile(
            "^第?\\s*([1-9]\\d{0,4})\\s*(?:章|节|節|回)?\\s*[-－~～至]\\s*([1-9]\\d{0,4})\\s*(?:章|节|節|回)?$");
    private static final Pattern CHAPTER_ONE = Pattern.compile("^第\\s*[1一１]\\s*[章回节節]");
    private static final Pattern CHAPTER_TWO = Pattern.compile("^第\\s*[2二２]\\s*[章回节節]");
    private static final Pattern CHAPTER_PLACEHOLDER = Pattern.compile(
            "^(?:正文|章节(?:内容)?|本章(?:节|内容)?)?(?:正在(?:加载|更新|手打)中?|暂(?:无正文|无内容|未更新))"
                    + "|^(?:请先登录|登录后(?:继续)?阅读|订阅后(?:继续)?阅读|本章(?:节)?为VIP)", Pattern.CASE_INSENSITIVE);
    private static final Map<Book, OnlineChapterSession> ONLINE_SESSIONS = new WeakHashMap<>();
    private final NovelSearch web;
    private final NovelSearch.Hit hit;
    private final JSONObject toc;
    private final JSONObject chapter;
    private final String directoryUrl;
    private long textBytes;
    private ChapterPart openingPart;

    private NovelDownloader(NovelSearch web, NovelSearch.Hit hit) throws IOException {
        this.web = web;
        this.hit = hit;
        toc = hit.source.rule.optJSONObject("toc");
        chapter = hit.source.rule.optJSONObject("chapter");
        if (toc == null || toc.optString("item").isEmpty()
                || chapter == null || chapter.optString("content").isEmpty()) {
            throw new IOException("此书源缺少目录或正文规则。");
        }
        String url = toc.optString("url");
        directoryUrl = url.isEmpty() ? hit.url : fromBookTemplate(url);
    }

    static Book download(Context context, NovelSearch.Hit hit, Progress progress) throws IOException {
        String id = stableBookId(hit);
        File existingDirectory = new File(Book.library(context), id);
        if (existingDirectory.isDirectory()) {
            Book existing = null;
            try {
                existing = Book.load(context, id);
            } catch (IOException invalidOrPartial) { /* Continue through the legacy repair path. */ }
            if (existing != null && existing.isOnline()) {
                downloadRange(context, existing, 0, existing.chapterCount() - 1, progress);
                new Library(context).setFormat(existing.id, "离线");
                return existing;
            }
            if (existing != null && existing.hasEveryChapter()) return existing;
        }
        Book book = download(Book.library(context), new NovelSearch(), hit, progress);
        new Library(context).setFormat(book.id, "离线");
        return book;
    }

    static Book openOnline(Context context, NovelSearch.Hit hit) throws IOException {
        return openOnline(context, hit, null);
    }

    static Book openOnline(Context context, NovelSearch.Hit hit, Opening opening) throws IOException {
        NovelDownloader downloader = new NovelDownloader(new NovelSearch(), hit);
        return downloader.open(context, downloader.bookId(), opening);
    }

    private Book open(Context context, String id, Opening opening) throws IOException {
        Library library = new Library(context);
        boolean newStart = library.chapter(id) == 0 && library.offset(id) == 0 && library.chapterLink(id).isEmpty();
        Book book = prepare(context, id, newStart ? opening : null);
        int resume = book.chapterForLink(library.chapterLink(id));
        if (resume < 0) resume = Math.max(0, Math.min(library.chapter(id), book.chapterCount() - 1));
        if (book.isOnline()) {
            OnlineBookStore.fetch(context, book, resume, opening);
            if (library.format(id).isEmpty()) library.setFormat(id, "在线");
        } else if (opening != null) {
            opening.ready(book, resume, book.readChapter(resume));
        }
        return book;
    }

    static Book prepareOnlineAt(Context context, NovelSearch.Hit hit, String id) throws IOException {
        return new NovelDownloader(new NovelSearch(), hit).prepare(context, id, null);
    }

    private Book prepare(Context context, String id, Opening firstOpen) throws IOException {
        File directory = new File(Book.library(context), id);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建本地书架。");
        File index = new File(directory, "index");
        if (index.isFile() && !new File(directory, "online.json").isFile()) {
            try {
                Book existing = Book.load(directory);
                if (existing.hasEveryChapter()) return Book.load(context, existing.id);
            } catch (IOException invalidOrPartial) {
                // Build a fresh online index below; incomplete old staging is not a readable book.
            }
        }
        boolean remoteIndex = false;
        if (index.isFile()) {
            try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(index))) {
                remoteIndex = in.readInt() == 0x4a593033;
            } catch (IOException ignored) { }
        }
        if (!remoteIndex || !new File(directory, "online.json").isFile()) {
            LinkedHashMap<String, String> entries = readDirectory(firstOpen);
            List<String> ordered = new ArrayList<>(entries.keySet());
            if (toc.optBoolean("isDesc")) Collections.reverse(ordered);
            List<String> urls = new ArrayList<>(ordered.size()), titles = new ArrayList<>(ordered.size());
            for (String url : ordered) {
                urls.add(relativeUrl(url));
                titles.add(entries.get(url));
            }
            JSONObject metadata = new JSONObject();
            try {
                metadata.put("sourceId", hit.source.id).put("sourceName", hit.source.name)
                        .put("sourceBase", hit.source.baseUrl).put("rule", hit.source.rule)
                        .put("title", hit.title).put("author", hit.author).put("bookUrl", hit.url)
                        .put("latest", hit.latest).put("intro", hit.intro).put("category", hit.category)
                        .put("status", hit.status).put("cover", hit.coverUrl).put("wordCount", hit.wordCount);
            } catch (org.json.JSONException e) { throw new IOException("无法保存书源信息。", e); }
            File metaTemp = File.createTempFile("online-", ".tmp", directory);
            try {
                Files.write(metaTemp.toPath(), metadata.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(metaTemp.toPath(), new File(directory, "online.json").toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { if (metaTemp.exists()) metaTemp.delete(); }
            File indexTemp = File.createTempFile("index-", ".tmp", directory);
            try {
                Book.writeOnlineIndex(indexTemp, hit.title, titles, urls);
                Files.move(indexTemp.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally { if (indexTemp.exists()) indexTemp.delete(); }
            Book book = Book.load(context, id);
            // The fresh directory already contains resolved, source-checked URLs in reading order.
            synchronized (ONLINE_SESSIONS) {
                ONLINE_SESSIONS.put(book, new OnlineChapterSession(context.getApplicationContext(),
                        book, hit, ordered, entries, openingPart));
            }
            return book;
        }
        return Book.load(context, directory.getName());
    }

    static String stableBookId(NovelSearch.Hit hit) throws IOException {
        return new NovelDownloader(new NovelSearch(), hit).bookId();
    }

    static void downloadRange(Context context, Book book, int first, int last, Progress progress) throws IOException {
        if (!book.isOnline()) return;
        if (first < 0 || last >= book.chapterCount() || first > last) throw new IOException("下载范围有误。");
        progress.onProgress(0, last - first + 1);
        int done = 0;
        for (int chapter = first; chapter <= last; chapter++) {
            checkCancelled();
            OnlineBookStore.downloadPersistent(context, book, chapter);
            progress.onProgress(++done, last - first + 1);
        }
        boolean complete = true;
        for (int i = 0; i < book.chapterCount(); i++) {
            if (!Book.chapterFile(book.directory(), i).isFile()) { complete = false; break; }
        }
        if (complete) new Library(context).setFormat(book.id, "离线");
    }

    static String readOnlineChapter(Context context, Book book, int index) throws IOException {
        return readOnlineChapter(context, book, index, null);
    }

    static String readOnlineChapter(Context context, Book book, int index, Opening opening) throws IOException {
        OnlineChapterSession session;
        synchronized (ONLINE_SESSIONS) {
            session = ONLINE_SESSIONS.get(book);
            if (session == null || !session.isCurrent()) {
                if (session != null) session.close();
                session = OnlineChapterSession.restore(context.getApplicationContext(), book);
                ONLINE_SESSIONS.put(book, session);
            }
        }
        int offset = opening == null ? 0 : new Library(context).offset(book.id);
        return session.read(book, index, opening, offset);
    }

    private static final class OnlineChapterSession {
        final NovelSearch.Hit hit;
        final Map<String, String> titles;
        final List<String> urls;
        final File metadataFile;
        final long metadataModified, metadataLength;
        final SharedPreferences preferences;
        final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener;
        volatile boolean stale;
        ChapterPart firstPart;

        OnlineChapterSession(Context app, Book book, NovelSearch.Hit hit, List<String> urls,
                             Map<String, String> titles, ChapterPart firstPart) {
            this.hit = hit;
            this.urls = urls;
            this.titles = titles;
            this.firstPart = firstPart;
            metadataFile = new File(book.directory(), "online.json");
            metadataModified = metadataFile.lastModified();
            metadataLength = metadataFile.length();
            preferences = app.getSharedPreferences("novel-sources", Context.MODE_PRIVATE);
            WeakReference<OnlineChapterSession> weak = new WeakReference<>(this);
            preferenceListener = (prefs, key) -> {
                OnlineChapterSession current = weak.get();
                if (current != null) current.stale = true;
            };
            preferences.registerOnSharedPreferenceChangeListener(preferenceListener);
        }

        static OnlineChapterSession restore(Context app, Book book) throws IOException {
            File metadataFile = new File(book.directory(), "online.json");
            JSONObject meta;
            try { meta = new JSONObject(new String(Files.readAllBytes(metadataFile.toPath()), StandardCharsets.UTF_8)); }
            catch (org.json.JSONException e) { throw new IOException("在线书籍来源信息有误。", e); }
            JSONObject rule = meta.optJSONObject("rule");
            if (rule == null) throw new IOException("在线书籍来源信息有误。");
            NovelSearch.Source source = null;
            for (NovelSearch.Source candidate : NovelSearch.loadSources(app)) {
                if (candidate.id.equals(meta.optString("sourceId"))) { source = candidate; break; }
            }
            if (source == null) source = new NovelSearch.Source(rule, meta.optString("sourceId"),
                    meta.optString("sourceName"), rule.optString("url"), meta.optString("sourceBase"), true);
            String bookUrl = rebase(meta.optString("bookUrl"), meta.optString("sourceBase"), source.baseUrl);
            NovelSearch.Hit hit = new NovelSearch.Hit(source, meta.optString("title"), meta.optString("author"), bookUrl,
                    meta.optString("latest"), meta.optString("intro"), meta.optString("category"),
                    meta.optString("status"), meta.optString("cover"), meta.optString("wordCount"));
            NovelSearch web = new NovelSearch();
            LinkedHashMap<String, String> titles = new LinkedHashMap<>();
            List<String> urls = new ArrayList<>(book.chapterCount());
            for (int i = 0; i < book.chapterCount(); i++) {
                String resolved = web.resolve(source, source.baseUrl, book.remoteUrl(i));
                urls.add(resolved);
                titles.put(resolved, book.chapterTitle(i));
            }
            return new OnlineChapterSession(app, book, hit, urls, titles, null);
        }

        boolean isCurrent() {
            return !stale && metadataFile.isFile() && metadataModified == metadataFile.lastModified()
                    && metadataLength == metadataFile.length();
        }

        void close() { preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener); }

        String read(Book book, int index, Opening opening, int offset) throws IOException {
            if (index < 0 || index >= urls.size()) throw new IOException("找不到这一节。");
            String first = urls.get(index);
            ChapterPart seed = null;
            synchronized (this) {
                if (firstPart != null && first.equals(firstPart.url)) {
                    seed = firstPart;
                    firstPart = null;
                }
            }
            if (seed == null && opening != null) seed = takePreviewedPart(hit, first);
            StringBuilder text = new StringBuilder();
            NovelDownloader downloader = new NovelDownloader(new NovelSearch(), hit);
            boolean[] presented = {seed != null && seed.presented};
            downloader.readChapterParts(first, titles, seed, (part, firstPage, hasMore) -> {
                if (!firstPage) text.append('\n');
                text.append(part.body);
                if (opening != null && hasMore && !presented[0] && offset < text.length()) {
                    opening.firstPage(book.stableChapterLink(index), book.chapterTitle(index), text.toString(), offset);
                    presented[0] = true;
                }
            });
            return text.toString();
        }
    }

    static String preview(NovelSearch web, NovelSearch.Hit hit) throws IOException {
        checkCancelled();
        if (!hit.intro.isEmpty()) return hit.intro;
        Document detail;
        try {
            detail = web.get(hit.source, hit.url);
        } catch (IOException e) {
            checkCancelled();
            NovelDownloader book = new NovelDownloader(web, hit);
            if (book.directoryUrl.equals(hit.url)) throw e;
            return book.directoryPreview();
        }
        String intro = NovelSearch.bookIntro(hit.source, detail, hit.title);
        if (!intro.isEmpty()) return intro;
        checkCancelled();
        NovelDownloader book = new NovelDownloader(web, hit);
        if (book.directoryUrl.equals(hit.url) || book.directoryUrl.equals(detail.location())) return book.excerpt(detail);
        return book.directoryPreview();
    }

    private String directoryPreview() throws IOException {
        Document directory = web.get(hit.source, directoryUrl);
        String intro = NovelSearch.bookIntro(hit.source, directory, hit.title);
        return intro.isEmpty() ? excerpt(directory) : intro;
    }

    private String excerpt(Document directory) throws IOException {
        String baseRule = toc.optString("baseUri");
        String base = baseRule.isEmpty() ? directory.location() : fromBookTemplate(baseRule);
        Elements links = directory.select(toc.optString("item"));
        if (toc.optBoolean("isDesc")) Collections.reverse(links);
        Set<String> tried = new HashSet<>();
        for (Element link : links) {
            checkCancelled();
            String href = link.attr("href").trim();
            if (isPlaceholder(href)) continue;
            String url;
            try {
                url = web.resolve(hit.source, base, href);
            } catch (IOException invalidLink) {
                continue;
            }
            if (tried.size() >= 2) break;
            if (!tried.add(url)) continue;
            try {
                Document page = web.get(hit.source, url);
                String body = paragraphs(page);
                String sample = excerptText(body, link.text());
                if (!sample.isEmpty()) {
                    // Only a complete, unredirected response from this edition can seed the actual chapter.
                    if (url.equals(page.location()) && chapter.optString("nextPage").isEmpty()
                            && body.length() <= MAX_PREVIEW_PAGE_CHARS) {
                        checkCancelled();
                        LAST_PREVIEW.set(new PreviewedPart(hit, new ChapterPart(url, url, link.text(), body, null)));
                    }
                    return sample;
                }
            } catch (FileNotFoundException missingChapter) {
                // A removed chapter can still appear in the directory.
            }
        }
        return "";
    }

    private static final class PreviewedPart {
        final NovelSearch.Hit hit;
        final String rule;
        final ChapterPart part;
        final long received = System.nanoTime();

        PreviewedPart(NovelSearch.Hit hit, ChapterPart part) {
            this.hit = hit;
            this.rule = hit.source.rule.toString();
            this.part = part;
        }
    }

    private static ChapterPart takePreviewedPart(NovelSearch.Hit hit, String url) {
        PreviewedPart candidate = LAST_PREVIEW.get();
        if (candidate == null) return null;
        if (System.nanoTime() - candidate.received >= PREVIEW_PAGE_LIFETIME_NANOS) {
            LAST_PREVIEW.compareAndSet(candidate, null);
            return null;
        }
        NovelSearch.Hit previous = candidate.hit;
        if (!candidate.part.url.equals(url) || !previous.url.equals(hit.url)
                || !previous.title.equals(hit.title) || !previous.author.equals(hit.author)
                || !previous.source.id.equals(hit.source.id) || !previous.source.baseUrl.equals(hit.source.baseUrl)
                || !candidate.rule.equals(hit.source.rule.toString())) return null;
        return LAST_PREVIEW.compareAndSet(candidate, null) ? candidate.part : null;
    }

    private String excerptText(String body, String heading) {
        StringBuilder sample = new StringBuilder();
        for (String paragraph : body.split("\\n")) {
            if (paragraph.isEmpty() || paragraph.equals(heading) || paragraph.equals(hit.title)
                    || CHAPTER_PLACEHOLDER.matcher(paragraph).find()) continue;
            if (sample.length() > 0) sample.append('\n');
            int remaining = EXCERPT_LENGTH - sample.codePointCount(0, sample.length());
            if (paragraph.codePointCount(0, paragraph.length()) > remaining) {
                sample.append(paragraph, 0, paragraph.offsetByCodePoints(0, remaining)).append("…");
                break;
            }
            sample.append(paragraph);
            if (sample.codePointCount(0, sample.length()) >= 40) break;
        }
        return sample.toString();
    }

    // One foreground download at a time. A retry also removes staging files left by process death.
    static synchronized Book download(File library, NovelSearch web, NovelSearch.Hit hit,
                                      Progress progress) throws IOException {
        checkCancelled();
        if (!library.isDirectory() && !library.mkdirs() && !library.isDirectory()) {
            throw new IOException("无法创建本地书架。");
        }
        File stage = new File(library, ".downloading");
        discardStage(stage);
        NovelDownloader downloader = new NovelDownloader(web, hit);
        File destination = new File(library, downloader.bookId());
        if (destination.isDirectory()) {
            try {
                Book existing = Book.load(destination);
                if (!existing.isOnline() && existing.hasEveryChapter()) return existing;
            } catch (IOException incomplete) { /* Retry as a fresh complete download. */ }
        }
        if (!stage.mkdir()) throw new IOException("无法创建下载目录，请检查剩余空间。");
        try {
            downloader.write(stage, progress);
            checkCancelled();
            File previous = new File(library, ".previous-" + downloader.bookId());
            discardStage(previous);
            boolean movedOld = destination.exists() && destination.renameTo(previous);
            if (destination.exists() && !movedOld) throw new IOException("无法保存书籍，请检查剩余空间。");
            if (!stage.renameTo(destination)) {
                if (movedOld) previous.renameTo(destination);
                throw new IOException("无法保存书籍，请检查剩余空间。");
            }
            if (movedOld) discardStage(previous);
            return Book.load(destination);
        } finally {
            discardStage(stage);
        }
    }

    private void write(File stage, Progress progress) throws IOException {
        progress.onProgress(0, 0);
        LinkedHashMap<String, String> chapters = readDirectory(null);
        List<String> order = new ArrayList<>(chapters.keySet());
        if (toc.optBoolean("isDesc")) Collections.reverse(order);
        ChapterWriter writer = new ChapterWriter(stage);
        progress.onProgress(0, order.size());
        int finished = 0;
        for (String url : order) {
            checkCancelled();
            try {
                writeChapter(writer, url, chapters);
            } catch (IOException e) {
                checkCancelled();
                throw new IOException("第 " + (finished + 1) + " 章「" + chapters.get(url) + "」下载失败。"
                        + e.getMessage(), e);
            }
            progress.onProgress(++finished, order.size());
        }
        checkCancelled();
        writer.finish(hit.title);
    }

    private LinkedHashMap<String, String> readDirectory(Opening opening) throws IOException {
        LinkedHashMap<String, String> chapters = new LinkedHashMap<>();
        String baseRule = toc.optString("baseUri");
        String chapterBase = baseRule.isEmpty() ? null : fromBookTemplate(baseRule);
        List<String> pages = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        pages.add(directoryUrl);
        seen.add(directoryUrl);
        String verifiedFirst = null;
        for (int index = 0; index < pages.size(); index++) {
            checkCancelled();
            Document page = fetchPage(pages.get(index));
            seen.add(page.location());
            Elements items = page.select(toc.optString("item"));
            int count = 0;
            for (Element item : items) {
                String href = item.attr("href").trim();
                if (isPlaceholder(href)) continue;
                String url = web.resolve(hit.source, chapterBase == null ? page.location() : chapterBase, href);
                // A latest-chapters preview can precede the ordered list on the same page.
                if (!url.equals(verifiedFirst)) chapters.remove(url);
                chapters.put(url, ChapterWriter.label(item.text(), "正文"));
                count++;
                if (chapters.size() > Book.MAX_SECTIONS) throw new IOException("这本书的章节过多。");
            }
            if (count == 0) throw new IOException("书源的目录页没有返回章节，请检查书源或换源。");
            String selector = toc.optString("nextPage");
            if (selector.isEmpty()) continue;
            Elements navigation = page.select(selector);
            for (Element next : navigation) {
                String link = next.attr(next.normalName().equals("option") ? "value" : "href").trim();
                if (isPlaceholder(link)) continue;
                String url = web.resolve(hit.source, page.location(), link);
                if (seen.add(url)) {
                    if (pages.size() >= MAX_TOC_PAGES) throw new IOException("书源的目录分页过多。");
                    pages.add(url);
                }
            }
            if (index == 0 && !toc.optBoolean("isDesc") && pages.size() > 1
                    && count == chapters.size() && beginsWithFirstRange(page, navigation, chapters)) {
                Map.Entry<String, String> first = chapters.entrySet().iterator().next();
                // A subsequent page may repeat the proven first chapter in its own "latest" list.
                verifiedFirst = first.getKey();
                if (opening != null) {
                    openingPart = takePreviewedPart(hit, verifiedFirst);
                    if (openingPart == null) openingPart = fetchPart(verifiedFirst, first.getValue(), chapters);
                    // A redirect needs to be checked against the complete directory before showing its body.
                    if (openingPart.url.equals(openingPart.location)) {
                        opening.firstPage(relativeUrl(verifiedFirst), first.getValue(), openingPart.body, 0);
                        openingPart.presented = true;
                    }
                }
            }
        }
        return chapters;
    }

    private boolean beginsWithFirstRange(Document page, Elements navigation, Map<String, String> chapters)
            throws IOException {
        if (chapters.size() < 2) return false;
        java.util.Iterator<String> titles = chapters.values().iterator();
        if (!CHAPTER_ONE.matcher(titles.next()).find() || !CHAPTER_TWO.matcher(titles.next()).find()) return false;
        int nextStart = 1;
        for (Element option : navigation) {
            if (!option.normalName().equals("option")) return false;
            String value = option.attr("value").trim();
            if (isPlaceholder(value)) continue;
            Matcher range = PAGE_RANGE.matcher(option.text().trim());
            if (!range.matches()) return false;
            int start = Integer.parseInt(range.group(1)), end = Integer.parseInt(range.group(2));
            if (start != nextStart || end < start || end > Book.MAX_SECTIONS) return false;
            if (start == 1 && (end != chapters.size()
                    || !web.resolve(hit.source, page.location(), value).equals(page.location()))) return false;
            nextStart = end + 1;
        }
        return nextStart > chapters.size() + 1;
    }

    /** so-novel captures the book id from book.url and substitutes it in toc.url or toc.baseUri. */
    private String fromBookTemplate(String template) throws IOException {
        if (template.contains("%s")) {
            JSONObject book = hit.source.rule.optJSONObject("book");
            String expression = book == null ? "" : book.optString("url");
            String declaredBase = hit.source.ruleBaseUrl;
            if (expression.startsWith(declaredBase)) expression = expression.substring(declaredBase.length());
            String location = pathInSource(hit.url);
            Matcher match = Pattern.compile(expression).matcher(location);
            if (!match.matches() || match.groupCount() < 1) {
                // Some search results already link to the full directory instead of the book detail.
                if (template.startsWith(declaredBase)) {
                    String[] parts = template.substring(declaredBase.length()).split("%s", -1);
                    if (parts.length == 2 && location.matches(Pattern.quote(parts[0]) + "[^/?#]+"
                            + Pattern.quote(parts[1]))) return hit.url;
                }
                throw new IOException("书籍地址与书源目录规则不匹配。");
            }
            template = template.replace("%s", match.group(1));
        }
        return web.resolve(hit.source, hit.url, template);
    }

    private interface PartConsumer {
        void append(ChapterPart part, boolean firstPage, boolean hasMore) throws IOException;
    }

    private static final class ChapterPart {
        final String url, location, title, body, next;
        boolean presented;

        ChapterPart(String url, String location, String title, String body, String next) {
            this.url = url;
            this.location = location;
            this.title = title;
            this.body = body;
            this.next = next;
        }
    }

    private void writeChapter(ChapterWriter writer, String first, Map<String, String> chapters) throws IOException {
        readChapterParts(first, chapters, null, (part, firstPage, hasMore) -> {
            if (firstPage) writer.start(part.title);
            else writer.append("\n");
            writer.append(part.body);
        });
    }

    private ChapterPart fetchPart(String url, String title, Map<String, String> chapters) throws IOException {
        Document page = fetchPage(url);
        if (!page.location().equals(url) && chapters.containsKey(page.location())) {
            throw new IOException("书源将正文跳转到了其他章节。");
        }
        String selector = chapter.optString("title");
        Element heading = selector.isEmpty() ? null : page.selectFirst(selector);
        String next = continuation(page, chapters);
        String body = paragraphs(page);
        if (body.isEmpty()) throw new IOException("书源未返回章节正文。");
        return new ChapterPart(url, page.location(), heading == null ? title : ChapterWriter.label(heading.text(), title),
                body, next);
    }

    private void readChapterParts(String first, Map<String, String> chapters, ChapterPart seed, PartConsumer consumer)
            throws IOException {
        Set<String> seen = new HashSet<>();
        String url = first;
        while (url != null) {
            checkCancelled();
            if (!seen.add(url) || seen.size() > MAX_CHAPTER_PAGES) throw new IOException("章节分页重复或过多。");
            boolean firstPage = url.equals(first);
            ChapterPart part = firstPage && seed != null ? seed : fetchPart(url, chapters.get(first), chapters);
            if (!part.location.equals(url) && chapters.containsKey(part.location)) {
                throw new IOException("书源将正文跳转到了其他章节。");
            }
            textBytes += part.body.getBytes(StandardCharsets.UTF_8).length + 1L;
            if (textBytes > MAX_TEXT_BYTES) throw new IOException("书籍正文超过 128 MiB。");
            // A first page fetched before the rest of the catalog may point at a later chapter.
            url = part.next != null && !chapters.containsKey(part.next) ? part.next : null;
            consumer.append(part, firstPage, url != null);
        }
    }

    private Document fetchPage(String url) throws IOException {
        try {
            return web.get(hit.source, url);
        } catch (IOException failure) {
            checkCancelled();
            if (!isTransientConnectionError(failure)) throw failure;
        }
        try {
            Thread.sleep(350L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消下载。");
        }
        checkCancelled();
        return web.get(hit.source, url);
    }

    private static boolean isTransientConnectionError(IOException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException || cause instanceof EOFException) return true;
            if (cause instanceof SocketException && cause.getMessage() != null) {
                String reason = cause.getMessage().toLowerCase(Locale.ROOT);
                if (reason.contains("reset") || reason.contains("broken pipe")
                        || reason.contains("econnaborted")) return true;
            }
        }
        return false;
    }

    private static boolean isPlaceholder(String link) {
        return link.isEmpty() || link.startsWith("#") || link.regionMatches(true, 0, "javascript:", 0, 11);
    }

    private String continuation(Document page, Map<String, String> chapters) throws IOException {
        String selector = chapter.optString("nextPage");
        Element next = selector.isEmpty() ? null : page.selectFirst(selector);
        if (next == null) return null;
        String href = next.attr("href").trim();
        if (isPlaceholder(href)) return null;
        // Several sources reuse this link for both the next part and the next chapter.
        String label = next.text() + next.attr("title");
        if (label.matches(".*(?:[上下][一个個]?[章節节回]|上[一個个]?[頁页]|目[錄录]|返回[书書][页頁]).*")) return null;
        String url = web.resolve(hit.source, page.location(), href);
        return chapters.containsKey(url) ? null : url;
    }

    private String paragraphs(Document page) {
        StringBuilder raw = new StringBuilder();
        for (Element content : page.select(chapter.optString("content"))) {
            String filter = chapter.optString("filterTag");
            if (!filter.isEmpty()) content.select(filter).remove();
            content.select("script,style,noscript").remove();
            content.traverse(new NodeVisitor() {
                @Override public void head(Node node, int depth) {
                    if (node instanceof TextNode) raw.append(((TextNode) node).text());
                    else if (node instanceof Element) {
                        Element e = (Element) node;
                        if (e.isBlock() || e.normalName().equals("br")) raw.append('\n');
                    }
                }

                @Override public void tail(Node node, int depth) {
                    if (node instanceof Element && ((Element) node).isBlock()) raw.append('\n');
                }
            });
            raw.append('\n');
        }
        String text = raw.toString().replace('\u00a0', ' ');
        String filter = chapter.optString("filterTxt");
        if (!filter.isEmpty()) text = text.replaceAll(filter, "");
        StringBuilder cleaned = new StringBuilder(text.length());
        for (String line : text.split("\\n+")) {
            String paragraph = line.trim();
            if (paragraph.isEmpty()) continue;
            if (cleaned.length() > 0) cleaned.append('\n');
            cleaned.append(paragraph);
        }
        return cleaned.toString();
    }

    private String pathInSource(String url) throws IOException {
        URL address = new URL(url);
        String path = address.getFile();
        String base = new URL(hit.source.baseUrl).getPath();
        if (path.startsWith(base)) path = path.substring(base.length());
        return path.startsWith("/") ? path.substring(1) : path;
    }

    private String relativeUrl(String url) throws IOException {
        try {
            java.net.URI address = java.net.URI.create(url);
            String path = address.getRawPath();
            String basePath = java.net.URI.create(hit.source.baseUrl).getRawPath();
            if (path.startsWith(basePath)) path = path.substring(basePath.length());
            while (path.startsWith("/")) path = path.substring(1);
            return path + (address.getRawQuery() == null ? "" : "?" + address.getRawQuery());
        } catch (IllegalArgumentException e) { throw new IOException("书源章节地址格式有误。", e); }
    }

    private static String rebase(String address, String oldBase, String newBase) throws IOException {
        try {
            java.net.URI uri = java.net.URI.create(address);
            String path = uri.getRawPath();
            String oldPath = java.net.URI.create(oldBase).getRawPath();
            if (path.startsWith(oldPath)) path = path.substring(oldPath.length());
            while (path.startsWith("/")) path = path.substring(1);
            return newBase + path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        } catch (IllegalArgumentException e) { throw new IOException("书籍地址格式有误。", e); }
    }

    private String bookId() throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("remote\n" + hit.source.id + "\n" + pathInSource(directoryUrl)).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >>> 4) & 15, 16));
                hex.append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消下载。");
    }

    private static void discardStage(File stage) {
        File[] files = stage.listFiles();
        if (files != null) for (File file : files) file.delete();
        if (stage.exists()) stage.delete();
    }
}
