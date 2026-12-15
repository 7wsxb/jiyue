package com.jiyue.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class NovelDownloaderTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static final class Pages extends NovelSearch {
        final Map<String, String> html = new HashMap<>();
        final Map<String, List<IOException>> errors = new HashMap<>();
        final List<String> requests = new ArrayList<>();
        @Override Document get(Source source, String url) throws IOException {
            requests.add(url);
            List<IOException> queue = errors.get(url);
            if (queue != null && !queue.isEmpty()) throw queue.remove(0);
            if (!html.containsKey(url)) throw new IOException("模拟网络中断");
            return Jsoup.parse(html.get(url), url);
        }
    }

    private NovelSearch.Hit hit(String id, String mirror, String path) throws Exception {
        for (NovelSearch.Source original : NovelSearch.loadSources(RuntimeEnvironment.getApplication())) {
            if (original.id.equals(id)) {
                NovelSearch.Source source = new NovelSearch.Source(original.rule, id, mirror, true);
                return new NovelSearch.Hit(source, "航海记", "小周", mirror + path, "");
            }
        }
        throw new AssertionError("缺少书源 " + id);
    }

    @Test public void previewPrefersTheRuleIntroAndReusesASearchIntroOffline() throws Exception {
        NovelSearch.Hit hit = hit("so-2", "https://mirror.example/", "book/1/");
        Pages web = new Pages();
        web.html.put(hit.url, "<meta name='description' content='站点描述'><div id='intro'><p>简介：潮汐中的航程。</p></div>");
        assertEquals("潮汐中的航程。", NovelDownloader.preview(web, hit));
        assertEquals(Collections.singletonList(hit.url), web.requests);

        web.requests.clear();
        NovelSearch.Hit known = new NovelSearch.Hit(hit.source, hit.title, hit.author, hit.url, "", "远航的故事。");
        assertEquals("远航的故事。", NovelDownloader.preview(web, known));
        assertTrue(web.requests.isEmpty());
    }

    @Test public void previewFallsBackToAFilteredParagraphWithoutFollowingPagination() throws Exception {
        NovelSearch.Hit hit = hit("so-2", "https://mirror.example/", "book/1/");
        Pages web = new Pages();
        web.html.put(hit.url, "<meta name='description' content='航海记最新章节、全文免费阅读，无弹窗。'>"
                + "<div id='intro'><p>暂无简介。</p></div>"
                + "<dl><dt>最新</dt><dt>全部</dt><dd><a href='https://other.example/ad'>推广</a></dd>"
                + "<dd><a href='a'>出港</a></dd><dd><a href='b'>归航</a></dd></dl>");
        web.html.put(hit.url + "a", "<div id='content'><p>出港</p><div class='bottem2'>广告</div>"
                + "<p>天晴，帆起。</p><p>第二段。</p></div><a id='pager_next' href='a_2'>下一页</a>");
        assertEquals("天晴，帆起。\n第二段。", NovelDownloader.preview(web, hit));
        assertEquals(Arrays.asList(hit.url, hit.url + "a"), web.requests);
    }

    @Test public void previewUsesSeparateDirectoryWhenDetailIsUnavailable() throws Exception {
        String base = "https://mirror.example/";
        NovelSearch.Hit hit = hit("so-10", base, "book/567/");
        Pages web = new Pages();
        String directory = base + "newbook/567/";
        web.html.put(directory, "<div class='menu'><div class='border'><ul><li><a href='1'>出港</a></li></ul></div></div>");
        web.html.put(directory + "1", "<div id='txt'>打开帆。</div>");
        assertEquals("打开帆。", NovelDownloader.preview(web, hit));
        assertEquals(Arrays.asList(hit.url, directory, directory + "1"), web.requests);
    }

    @Test public void previewSkipsAnEmptyChapterAndTruncatesAtACodePointBoundary() throws Exception {
        NovelSearch.Hit hit = hit("so-2", "https://mirror.example/", "book/1/");
        Pages web = new Pages();
        web.html.put(hit.url, "<dl><dt>最新</dt><dt>全部</dt><dd><a href='a'>序</a></dd>"
                + "<dd><a href='b'>出港</a></dd><dd><a href='c'>归航</a></dd></dl>");
        web.html.put(hit.url + "a", "<div id='content'>章节正在加载中，请稍候。</div>");
        String longParagraph = String.join("", Collections.nCopies(281, "🌊"));
        web.html.put(hit.url + "b", "<div id='content'>" + longParagraph + "</div>");
        assertEquals(longParagraph.substring(0, 2 * 280) + "…", NovelDownloader.preview(web, hit));
        assertEquals(Arrays.asList(hit.url, hit.url + "a", hit.url + "b"), web.requests);
    }

    @Test public void previewSkipsARemovedChapterButStopsAfterTwoRequests() throws Exception {
        NovelSearch.Hit hit = hit("so-2", "https://mirror.example/", "book/1/");
        Pages web = new Pages();
        web.html.put(hit.url, "<dl><dt>最新</dt><dt>全部</dt><dd><a href='a'>序</a></dd>"
                + "<dd><a href='b'>出港</a></dd><dd><a href='c'>归航</a></dd></dl>");
        web.errors.put(hit.url + "a", new ArrayList<>(Arrays.asList(
                new FileNotFoundException("书源返回 HTTP 404"), new FileNotFoundException("书源返回 HTTP 404"))));
        web.html.put(hit.url + "b", "<div id='content'>潮声低回。</div>");
        assertEquals("潮声低回。", NovelDownloader.preview(web, hit));
        web.requests.clear();
        web.errors.put(hit.url + "b", new ArrayList<>(Collections.singletonList(new FileNotFoundException("书源返回 HTTP 410"))));
        assertEquals("", NovelDownloader.preview(web, hit));
        assertEquals(Arrays.asList(hit.url, hit.url + "a", hit.url + "b"), web.requests);
    }

    @Test public void directoryPagesAndChapterPartsPublishInOrderThenOpenCompletelyOffline() throws Exception {
        String base = "https://mirror.example/";
        NovelSearch.Hit hit = hit("so-5", base, "book/1/");
        String directory = base + "book/1/";
        String options = "<select id='indexselect'><option value='./'>一</option><option value='p2'>二</option></select>";
        String start = "<body><div></div><div></div><div></div><div><ul>";
        Pages web = new Pages();
        web.html.put(directory, start + "<li><a href='b'>最新</a></li>"
                + "<li><a href='a'>出港</a></li></ul></div>" + options);
        web.html.put(directory + "p2", start + "<li><a href='a'>出港</a></li>"
                + "<li><a href='b'>归航</a></li></ul></div>" + options);
        web.html.put(directory + "a", "<h1 class='title'>出港</h1><div id='content'><p>天晴。</p>"
                + "<p>潮平。</p></div><a id='next_url' href='a_2'>下一页</a>");
        web.html.put(directory + "a_2", "<div id='content'>帆起。(本章完)</div><a id='next_url' href='b'>下一页</a>");
        web.html.put(directory + "b", "<div id='content'>归来。</div><a id='next_url' href='other'>下一章</a>");
        File library = temp.newFolder();
        List<String> events = new ArrayList<>();
        Book book = NovelDownloader.download(library, web, hit, (n, total) -> events.add(n + "/" + total));

        assertEquals(Arrays.asList("0/0", "0/2", "1/2", "2/2"), events);
        assertEquals(2, book.chapterCount());
        assertEquals("天晴。\n潮平。\n帆起。", book.readChapter(0));
        assertEquals("归航", book.chapterTitle(1));
        assertEquals("归来。", book.readChapter(1));
        assertEquals(Arrays.asList(directory, directory + "p2", directory + "a", directory + "a_2", directory + "b"), web.requests);
        Pages offline = new Pages();
        Book reopened = NovelDownloader.download(library, offline, hit("so-5", "https://other.example/", "book/1/"), (n,t) -> {});
        assertEquals(book.id, reopened.id);
        assertEquals("归来。", reopened.readChapter(1));
        assertTrue(offline.requests.isEmpty());
    }

    @Test public void templateDirectoryUsesEditedOriginAndKeepsParagraphsWithoutPageFurniture() throws Exception {
        String mirror = "https://mirror.example/";
        NovelSearch.Hit hit = hit("so-10", mirror, "book/567/");
        Pages web = new Pages();
        web.html.put(mirror + "newbook/567/", "<div class='menu'><div class='border'><ul><li>"
                + "<a href='https://www.biquge365.net/read/567/1/'>第1章</a></li></ul></div></div>");
        web.html.put(mirror + "read/567/1/", "<div id='neirong'><h1>第一章 出港</h1>"
                + "<div id='txt'>天晴。<br><br>风轻。<p>推荐其他书</p></div></div>");
        File library = temp.newFolder();
        Book book = NovelDownloader.download(library, web, hit, (n,t) -> {});
        assertEquals("第一章 出港", book.chapterTitle(0));
        assertEquals("天晴。\n风轻。", book.readChapter(0));
        Pages offline = new Pages();
        Book byToc = NovelDownloader.download(library, offline, hit("so-10", mirror, "newbook/567/"), (n,t) -> {});
        assertEquals(book.id, byToc.id);
        assertTrue(offline.requests.isEmpty());
    }

    @Test public void oneTransientGetIsRetriedAndPersistentTimeoutKeepsChapterNumber() throws Exception {
        String mirror = "https://mirror.example/";
        NovelSearch.Hit hit = hit("so-2", mirror, "book/1/");
        String chapter = hit.url + "a";
        Pages web = new Pages();
        web.html.put(hit.url, "<dl><dt>最新</dt><dt>全部</dt><dd><a href='a'>初见</a></dd></dl>");
        web.html.put(chapter, "<div id='content'><p>春日。</p></div>");
        web.errors.put(chapter, new ArrayList<>(Arrays.asList(
                new IOException("连接失败", new SocketException("Connection reset")),
                new SocketTimeoutException("超时"))));
        File library = temp.newFolder();
        IOException timeout = assertThrows(IOException.class, () -> NovelDownloader.download(library, web, hit, (n,t) -> {}));
        assertTrue(timeout.getMessage().contains("第 1 章「初见」"));
        assertEquals(2, Collections.frequency(web.requests, chapter));
        assertEquals(0, library.list().length);

        web.requests.clear();
        web.errors.put(chapter, new ArrayList<>(Arrays.asList(new IOException("书源返回 HTTP 429"))));
        assertThrows(IOException.class, () -> NovelDownloader.download(library, web, hit, (n,t) -> {}));
        assertEquals(1, Collections.frequency(web.requests, chapter));

        web.requests.clear();
        web.errors.put(chapter, new ArrayList<>(Arrays.asList(new SocketTimeoutException("超时"))));
        Book book = NovelDownloader.download(library, web, hit, (n,t) -> {});
        assertEquals(2, Collections.frequency(web.requests, chapter));
        assertEquals("春日。", book.readChapter(0));
    }

    @Test public void midDownloadFailureAndCancellationLeaveNothingOnShelfAndCanRetry() throws Exception {
        String base = "https://mirror.example/";
        NovelSearch.Hit hit = hit("so-2", base, "book/1/");
        Pages web = new Pages();
        web.html.put(hit.url, "<dl><dt>最新</dt><dd><a href='b'>二</a></dd><dt>全部</dt>"
                + "<dd><a href='a'>一</a></dd><dd><a href='b'>二</a></dd></dl>");
        web.html.put(hit.url + "a", "<div id='content'><p>甲。</p><div class='bottem2'><a id='pager_next' href='a_2'>下一页</a></div></div>");
        web.html.put(hit.url + "a_2", "<div id='content'><p>乙。</p></div>");
        File library = temp.newFolder();
        IOException failure = assertThrows(IOException.class, () -> NovelDownloader.download(library, web, hit, (n,t) -> {}));
        assertTrue(failure.getMessage().contains("第 2 章"));
        assertEquals(0, library.list().length);
        try {
            assertThrows(InterruptedIOException.class, () -> NovelDownloader.download(library, web, hit, (n,t) -> {
                if (n == 1) Thread.currentThread().interrupt();
            }));
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, library.list().length);
        web.html.put(hit.url + "b", "<div id='content'><p>丙。</p></div>");
        Book complete = NovelDownloader.download(library, web, hit, (n,t) -> {});
        assertEquals(2, complete.chapterCount());
        assertEquals("甲。\n乙。", complete.readChapter(0));
        assertEquals("丙。", complete.readChapter(1));
    }
}
