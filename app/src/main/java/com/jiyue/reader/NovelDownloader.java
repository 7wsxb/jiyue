package com.jiyue.reader;

import android.content.Context;

import org.json.JSONObject;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;
import org.jsoup.select.NodeVisitor;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A selected search result is published only after every chapter has been indexed. */
final class NovelDownloader {
    interface Progress {
        void onProgress(int finished, int total);
    }

    private static final int MAX_TOC_PAGES = 512;
    private static final int MAX_CHAPTER_PAGES = 128;
    private static final long MAX_TEXT_BYTES = 128L * 1024 * 1024;
    private final NovelSearch web;
    private final NovelSearch.Hit hit;
    private final JSONObject toc;
    private final JSONObject chapter;
    private final String directoryUrl;
    private long textBytes;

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
        Book book = download(Book.library(context), new NovelSearch(), hit, progress);
        new Library(context).setFormat(book.id, "离线");
        return book;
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
        if (destination.isDirectory()) return Book.load(destination);
        if (!stage.mkdir()) throw new IOException("无法创建下载目录，请检查剩余空间。");
        try {
            downloader.write(stage, progress);
            checkCancelled();
            if (!stage.renameTo(destination)) throw new IOException("无法保存书籍，请检查剩余空间。");
            return Book.load(destination);
        } finally {
            discardStage(stage);
        }
    }

    private void write(File stage, Progress progress) throws IOException {
        progress.onProgress(0, 0);
        LinkedHashMap<String, String> chapters = readDirectory();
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

    private LinkedHashMap<String, String> readDirectory() throws IOException {
        LinkedHashMap<String, String> chapters = new LinkedHashMap<>();
        String baseRule = toc.optString("baseUri");
        String chapterBase = baseRule.isEmpty() ? null : fromBookTemplate(baseRule);
        List<String> pages = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        pages.add(directoryUrl);
        seen.add(directoryUrl);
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
                chapters.remove(url);
                chapters.put(url, ChapterWriter.label(item.text(), "正文"));
                count++;
                if (chapters.size() > Book.MAX_SECTIONS) throw new IOException("这本书的章节过多。");
            }
            if (count == 0) throw new IOException("书源的目录页没有返回章节，请检查书源或换源。");
            String selector = toc.optString("nextPage");
            if (selector.isEmpty()) continue;
            for (Element next : page.select(selector)) {
                String link = next.attr(next.normalName().equals("option") ? "value" : "href").trim();
                if (isPlaceholder(link)) continue;
                String url = web.resolve(hit.source, page.location(), link);
                if (seen.add(url)) {
                    if (pages.size() >= MAX_TOC_PAGES) throw new IOException("书源的目录分页过多。");
                    pages.add(url);
                }
            }
        }
        return chapters;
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

    private void writeChapter(ChapterWriter writer, String first, Map<String, String> chapters) throws IOException {
        Set<String> seen = new HashSet<>();
        String url = first;
        while (url != null) {
            checkCancelled();
            if (!seen.add(url) || seen.size() > MAX_CHAPTER_PAGES) throw new IOException("章节分页重复或过多。");
            Document page = fetchPage(url);
            if (!page.location().equals(url) && chapters.containsKey(page.location())) {
                throw new IOException("书源将正文跳转到了其他章节。");
            }
            if (url.equals(first)) {
                String selector = chapter.optString("title");
                Element title = selector.isEmpty() ? null : page.selectFirst(selector);
                writer.start(title == null ? chapters.get(first) : ChapterWriter.label(title.text(), chapters.get(first)));
            }
            String next = continuation(page, chapters);
            String body = paragraphs(page);
            if (body.isEmpty()) throw new IOException("书源未返回章节正文。");
            textBytes += body.getBytes(StandardCharsets.UTF_8).length + 1L;
            if (textBytes > MAX_TEXT_BYTES) throw new IOException("书籍正文超过 128 MiB。");
            if (!url.equals(first)) writer.append("\n");
            writer.append(body);
            url = next;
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
