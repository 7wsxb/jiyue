package com.jiyue.reader;

import android.content.Context;

import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "zh-rCN")
public class NovelSearchTest {
    private final Context context = RuntimeEnvironment.getApplication();

    @Test public void bundledPostFormsEncodeUserInputAsOneValueAndFollowEditedBasePath() throws Exception {
        NovelSearch.Source source = bundled("so-2").withBaseUrl("https://mirror.example/books", true);
        AtomicReference<String> body = new AtomicReference<>();
        NovelSearch engine = new NovelSearch() {
            @Override Document request(Source selected, String method, String url, String data, String encoding) {
                assertEquals("POST", method);
                assertEquals("https://mirror.example/books/search.html", url);
                body.set(data);
                return Jsoup.parse("<div id=sitembox><dl><dt></dt><dd><h3><a href='/42/'>"
                        + "书 &amp; 息</a></h3></dd><dd><span>作者：罗贯中</span></dd><dd></dd><dd><a>终章</a></dd>"
                        + "</dl></div>", url);
            }
        };
        String query = "书 & 息";
        NovelSearch.Hit hit = engine.search(source, query).get(0);
        assertTrue(Arrays.asList(body.get().split("&")).contains("searchkey=%E4%B9%A6+%26+%E6%81%AF"));
        assertTrue(Arrays.asList(body.get().split("&")).contains("searchtype=all"));
        assertEquals("罗贯中", hit.author);
        assertEquals("终章", hit.latest);
        assertEquals("https://mirror.example/books/42/", hit.url);
        assertEquals(hit.url, engine.resolve(source, hit.url, "https://www.shuhaige.net/42/#chapter"));
        assertEquals("https://mirror.example/books/42/1", engine.resolve(source, hit.url, "1"));
    }

    @Test public void aggregateKeepsDifferentEditionsRanksAndIsolatesFailedOrDisabledSources() throws Exception {
        NovelSearch.Source a = bundled("so-2"), b = bundled("so-10"), c = bundled("so-5");
        NovelSearch engine = new NovelSearch() {
            @Override Document request(Source source, String method, String url, String body, String encoding) {
                if (!source.id.equals(b.id)) throw new IllegalArgumentException("失效页面");
                return Jsoup.parse("<div class=menu><div><ul>"
                        + row("三国演义续集", "张三", 2) + row("三国演义", "罗贯中", 1)
                        + row("无关", "张三", 3) + row("三国演义", "罗贯中", 1)
                        + "</ul></div></div>", url);
            }
        };
        NovelSearch.Report report = engine.aggregate(Arrays.asList(a, b, c), "三国演义");
        assertEquals(2, report.attempted);
        assertEquals(1, report.failures.size());
        assertEquals("失效页面", report.failures.get(a.name));
        assertEquals(2, report.hits.size());
        assertEquals("三国演义", report.hits.get(0).title);
        assertEquals("三国演义续集", report.hits.get(1).title);
        assertEquals("三国演义", engine.aggregate(Collections.singletonList(b), "罗贯中").hits.get(0).title);

        NovelSearch.Source mirror = b.withBaseUrl("https://mirror.example", true);
        report = engine.aggregate(Arrays.asList(b, mirror), "三国演义");
        assertEquals(4, report.hits.size());
        assertEquals(b, report.hits.get(0).source);
        assertEquals(mirror, report.hits.get(1).source);
    }

    private String row(String title, String author, int id) {
        return "<li><span class=name><a href=/book/" + id + "/>" + title + "</a></span>"
                + "<span class=zuo><a>" + author + "</a></span></li>";
    }

    @Test public void getTemplatesSupportEncodingNoResultsAndUnexpectedPages() throws Exception {
        JSONObject rule = new JSONObject("{name:'测试',url:'https://query.example/',"
                + "search:{url:'https://query.example/search?q=%s',method:get,result:'ul > li',bookName:'a'}}");
        NovelSearch.Source source = new NovelSearch.Source(rule, "test", "https://new.example/", true);
        NovelSearch engine = new NovelSearch() {
            @Override Document request(Source selected, String method, String url, String data, String encoding) throws IOException {
                assertEquals("GET", method);
                assertTrue(url.startsWith("https://new.example/search?q="));
                assertEquals("红 + &", URLDecoder.decode(url.substring(url.indexOf('=') + 1), "UTF-8"));
                assertEquals("", data);
                return Jsoup.parse("没有找到相关书籍", url);
            }
        };
        assertTrue(engine.search(source, "红 + &").isEmpty());
        assertThrows(IOException.class, () -> engine.parse(source, Jsoup.parse("<title>Domain for sale</title>"), "红"));
        assertThrows(IOException.class, () -> engine.resolve(source, source.baseUrl, "https://off.example/"));
        assertThrows(IOException.class, () -> engine.resolve(source, source.baseUrl, "javascript:void(0)"));
    }

    @Test public void exactTitleMayRedirectToABookWithoutAResultList() throws Exception {
        NovelSearch.Source source = bundled("so-2");
        Document page = Jsoup.parse("<meta property='og:novel:book_name' content='山海记'>"
                + "<meta property='og:novel:author' content='林青'>"
                + "<link rel='canonical' href='/7/'>", source.baseUrl + "search.html");
        NovelSearch.Hit hit = new NovelSearch().parse(source, page, "山海记").get(0);
        assertEquals("山海记", hit.title);
        assertEquals("林青", hit.author);
        assertEquals(source.baseUrl + "7/", hit.url);
    }

    @Test public void aFinishedSourceIsPublishedBeforeASlowSourceInAnIndependentSnapshot() throws Exception {
        NovelSearch.Source slow = bundled("so-2"), fast = bundled("so-10");
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicReference<NovelSearch.Report> first = new AtomicReference<>();
        NovelSearch engine = new NovelSearch() {
            @Override List<Hit> search(Source source, String query) throws IOException {
                if (source == slow) {
                    try {
                        if (!releaseSlow.await(4, TimeUnit.SECONDS)) throw new IOException("等待首批结果超时");
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                return Collections.singletonList(new Hit(source, query, "罗贯中", source.baseUrl + "7/", ""));
            }
        };
        NovelSearch.Report result = engine.aggregate(Arrays.asList(slow, fast), "三国演义", partial -> {
            first.set(partial);
            releaseSlow.countDown();
        });
        assertEquals(2, first.get().attempted);
        assertEquals(1, first.get().completed);
        assertEquals(1, first.get().hits.size());
        assertSame(fast, first.get().hits.get(0).source);
        assertEquals(2, result.completed);
        assertTrue(result.failures.isEmpty());
        assertSame(slow, result.hits.get(0).source);
        assertSame(fast, result.hits.get(1).source);
    }

    @Test public void sourcePreferencesPersistAndCanRestoreDefaults() {
        NovelSearch.Source source = bundled("so-10");
        NovelSearch.saveSource(context, source, "https://mirror.example", false);
        NovelSearch.Source updated = bundled("so-10");
        assertFalse(updated.enabled);
        assertEquals("https://mirror.example/", updated.baseUrl);
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.saveSource(context, source, "file:///books", true));
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.saveSource(context, source, "https://user@host/", true));
        NovelSearch.saveSource(context, updated, updated.defaultUrl, true);
        assertEquals(source.baseUrl, bundled("so-10").baseUrl);
    }

    @Test public void cancelingAggregateInterruptsItsWorkers() throws Exception {
        CountDownLatch started = new CountDownLatch(1), stopped = new CountDownLatch(1);
        AtomicBoolean canceled = new AtomicBoolean();
        NovelSearch engine = new NovelSearch() {
            @Override List<Hit> search(Source source, String query) throws IOException {
                started.countDown();
                try {
                    new CountDownLatch(1).await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    stopped.countDown();
                }
                throw new IOException("已取消");
            }
        };
        List<NovelSearch.Source> sources = Collections.singletonList(bundled("so-2"));
        Thread owner = new Thread(() -> {
            try {
                engine.aggregate(sources, "书");
            } catch (IOException expected) {
                canceled.set(Thread.currentThread().isInterrupted());
            }
        });
        owner.start();
        assertTrue(started.await(3, TimeUnit.SECONDS));
        owner.interrupt();
        owner.join(3000);
        assertTrue(stopped.await(3, TimeUnit.SECONDS));
        assertTrue(canceled.get());
    }

    private NovelSearch.Source bundled(String id) {
        for (NovelSearch.Source source : NovelSearch.loadSources(context)) {
            if (id.equals(source.id)) return source;
        }
        throw new AssertionError("缺少测试书源 " + id);
    }
}
