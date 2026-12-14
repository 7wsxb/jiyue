package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        assertEquals(NovelSearch.SourceStatus.FAILED, report.sourceStates.get(0).status);
        assertEquals("失效页面", report.sourceStates.get(0).failure);
        assertEquals(NovelSearch.SourceStatus.SUCCEEDED, report.sourceStates.get(1).status);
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

    @Test public void rankedBookTitlesBeatAuthorAndPreferAnExactOrShorterContainingTitle() throws Exception {
        NovelSearch.Source source = bundled("so-10");
        String query = "我本无意成仙";
        String rows = row("山川游记", query, 1)
                + row("闲看" + query + "续篇", "乙", 2)
                + row("读" + query, "丙", 3)
                + row("[网游]" + query, "丁", 4)
                + row(query, "甲", 5);
        Document page = Jsoup.parse("<div class=menu><div><ul>" + rows + "</ul></div></div>", source.baseUrl);
        List<NovelSearch.Hit> hits = new NovelSearch().parse(source, page, query);
        List<String> urls = new ArrayList<>();
        for (NovelSearch.Hit hit : hits) urls.add(hit.url);
        assertEquals(Arrays.asList(source.baseUrl + "book/4/", source.baseUrl + "book/5/",
                source.baseUrl + "book/3/", source.baseUrl + "book/2/", source.baseUrl + "book/1/"), urls);
    }

    @Test public void exactTitleAtTheEndOfALargePageSurvivesTheSourceLimit() throws Exception {
        NovelSearch.Source source = bundled("so-10");
        String query = "斗破苍穹";
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < 35; i++) rows.append(row("同人选集" + i, query, i));
        rows.append(row("【玄幻】《斗破苍穹》", "天蚕土豆", 35));
        Document page = Jsoup.parse("<div class=menu><div><ul>" + rows + "</ul></div></div>", source.baseUrl);
        List<NovelSearch.Hit> hits = new NovelSearch().parse(source, page, query);
        assertEquals(30, hits.size());
        assertEquals("【玄幻】《斗破苍穹》", hits.get(0).title);
        assertEquals("同人选集0", hits.get(1).title);
    }

    @Test public void laterSourceReranksPartialResultsAndTiesFollowConfiguredOrder() throws Exception {
        NovelSearch.Source later = bundled("so-2"), early = bundled("so-10");
        NovelSearch.Source last = bundled("so-5").withBaseUrl("https://last.example", true);
        String query = "希灵帝国";
        NovelSearch.Hit exact = new NovelSearch.Hit(later, query, "甲", later.baseUrl + "1/", "");
        NovelSearch.Hit lateEdition = new NovelSearch.Hit(later, query + "后传", "乙", later.baseUrl + "2/", "");
        NovelSearch.Hit earlyEdition = new NovelSearch.Hit(early, query + "后传", "乙", early.baseUrl + "2/", "");
        NovelSearch.Hit authorOnly = new NovelSearch.Hit(early, "星际见闻", query, early.baseUrl + "3/", "");
        CountDownLatch releaseLater = new CountDownLatch(1), releaseLast = new CountDownLatch(1);
        NovelSearch engine = new NovelSearch() {
            @Override List<Hit> search(Source source, String unused) throws IOException {
                if (source == early) return Arrays.asList(authorOnly, earlyEdition);
                try {
                    if (!(source == later ? releaseLater : releaseLast).await(4, TimeUnit.SECONDS)) {
                        throw new IOException("等待上一批书源结果超时");
                    }
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return source == later ? Arrays.asList(lateEdition, exact) : Collections.emptyList();
            }
        };
        List<NovelSearch.Hit> firstOrder = Arrays.asList(earlyEdition, authorOnly);
        List<NovelSearch.Hit> combinedOrder = Arrays.asList(exact, lateEdition, earlyEdition, authorOnly);
        List<NovelSearch.Report> snapshots = new ArrayList<>();
        NovelSearch.Report result = engine.aggregate(Arrays.asList(later, early, last), query, partial -> {
            if (partial.completed == 1 && snapshots.isEmpty()) {
                snapshots.add(partial);
                releaseLater.countDown();
            } else if (partial.completed == 2 && snapshots.size() == 1) {
                snapshots.add(partial);
                releaseLast.countDown();
            }
        });
        assertEquals(2, snapshots.size());
        assertEquals(firstOrder, snapshots.get(0).hits);
        assertEquals(combinedOrder, snapshots.get(1).hits);
        assertEquals(combinedOrder, result.hits);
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

    @Test public void distinguishesEmptyResultsThrottlingVerificationAndUnmatchedMarkup() throws Exception {
        NovelSearch.Source source = bundled("so-2");
        NovelSearch search = new NovelSearch();
        assertTrue(search.parse(source, Jsoup.parse("<h1>搜索结果（共 0 条记录）</h1>"), "我本无意成仙").isEmpty());
        assertEquals("站点提示请求过于频繁", assertThrows(IOException.class,
                () -> search.parse(source, Jsoup.parse("<p>两次搜索的间隔必须大于十秒</p>"), "我本无意成仙")).getMessage());
        assertEquals("站点返回了访问验证页", assertThrows(IOException.class,
                () -> search.parse(source, Jsoup.parse("<form id='challenge-form'></form>"), "我本无意成仙")).getMessage());
        String unmatched = assertThrows(IOException.class,
                () -> search.parse(source, Jsoup.parse("<title>站点维护</title>"), "我本无意成仙")).getMessage();
        assertTrue(unmatched.contains("未匹配到结果列表") && unmatched.contains("站点维护"));
        assertThrows(IOException.class, () -> search.parse(source, Jsoup.parse("<title>未找到页面</title>"), "书"));
        String noLink = assertThrows(IOException.class,
                () -> search.parse(source, Jsoup.parse("<div id='sitembox'><dl><dd>没有链接</dd></dl></div>"), "书")).getMessage();
        assertTrue(noLink.contains("未识别到有效的站内书籍链接"));
    }

    @Test public void exactTitleMayRedirectToABookWithoutAResultList() throws Exception {
        NovelSearch.Source source = bundled("so-2");
        Document page = Jsoup.parse("<meta property='og:novel:book_name' content='山海记'>"
                + "<meta property='og:novel:author' content='林青'>"
                + "<link rel='canonical' href='/7/'>", source.baseUrl + "search.html");
        NovelSearch.Hit hit = new NovelSearch().parse(source, page, "山海记").get(0);
        assertEquals("山海记", hit.title);
        assertEquals("林青", hit.author);
        assertTrue(new NovelSearch().parse(source, page, "另一部书").isEmpty());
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
            if (partial.completed == 1 && !partial.hits.isEmpty()) {
                first.set(partial);
                releaseSlow.countDown();
            }
        });
        assertEquals(2, first.get().attempted);
        assertEquals(1, first.get().completed);
        assertEquals(1, first.get().hits.size());
        assertSame(fast, first.get().hits.get(0).source);
        assertEquals(2, result.completed);
        assertTrue(result.sourceStates.stream().allMatch(state -> state.status == NovelSearch.SourceStatus.SUCCEEDED));
        assertSame(slow, result.hits.get(0).source);
        assertSame(fast, result.hits.get(1).source);
    }

    @Test public void queuedSourcesStartAfterExpiredWorkersAndReceiveTheirOwnTimeout() throws Exception {
        NovelSearch.Source template = bundled("so-10");
        List<NovelSearch.Source> sources = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String name = (i < 4 ? "慢书源" : "快书源") + i;
            sources.add(new NovelSearch.Source(template.rule, name, name, template.defaultUrl, template.baseUrl, true));
        }
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger(), active = new AtomicInteger(), peak = new AtomicInteger();
        NovelSearch engine = new NovelSearch(300) {
            @Override List<Hit> search(Source source, String query) throws IOException {
                started.incrementAndGet();
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    if (source.name.startsWith("慢")) blocked.await(5, TimeUnit.SECONDS);
                    return Collections.singletonList(new Hit(source, query, "", source.baseUrl, ""));
                } catch (InterruptedException expected) {
                    throw new IOException(expected);
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        List<NovelSearch.Report> updates = new ArrayList<>();
        NovelSearch.Report result = engine.aggregate(sources, "书", updates::add);
        assertEquals(9, started.get());
        assertTrue(peak.get() <= 4);
        assertEquals(9, result.completed);
        assertEquals(4, result.sourceStates.stream().filter(state -> state.status == NovelSearch.SourceStatus.FAILED).count());
        assertEquals(5, result.hits.size());
        assertTrue(updates.stream().anyMatch(report -> report.sourceStates.stream()
                .filter(state -> state.status == NovelSearch.SourceStatus.RUNNING).count() == 4
                && report.sourceStates.get(8).status == NovelSearch.SourceStatus.QUEUED));
        for (int i = 0; i < 4; i++) {
            assertEquals("书源搜索总耗时已达 300 毫秒（从开始执行计时）", result.sourceStates.get(i).failure);
        }
        for (int i = 4; i < 9; i++) assertSame(sources.get(i), result.hits.get(i - 4).source);
    }

    @Test public void sourceStatesKeepNamesakesInOrderAndDistinguishNoMatchFromFailure() throws Exception {
        NovelSearch.Source base = bundled("so-10");
        NovelSearch.Source empty = new NovelSearch.Source(base.rule, "empty", "同名", base.defaultUrl, base.baseUrl, true);
        NovelSearch.Source failed = new NovelSearch.Source(base.rule, "failed", "同名", base.defaultUrl, base.baseUrl, true);
        NovelSearch.Source disabled = base.withBaseUrl(base.baseUrl, false);
        List<NovelSearch.Report> progress = new ArrayList<>();
        NovelSearch engine = new NovelSearch() {
            @Override List<Hit> search(Source source, String query) throws IOException {
                if (source == empty) return Collections.emptyList();
                throw new IOException("读取响应超时");
            }
        };
        NovelSearch.Report result = engine.aggregate(Arrays.asList(empty, disabled, failed), "书", progress::add);
        NovelSearch.Report initial = progress.get(0);
        assertEquals(0, initial.completed);
        assertEquals(2, initial.attempted);
        for (int i = 0; i < 2; i++) {
            final int index = i;
            assertEquals(NovelSearch.SourceStatus.QUEUED, initial.sourceStates.get(i).status);
            assertEquals(-1, initial.sourceStates.get(i).hitCount);
            assertTrue(progress.stream().anyMatch(report -> report.sourceStates.get(index).status == NovelSearch.SourceStatus.RUNNING));
        }
        assertEquals(2, result.completed);
        assertEquals(2, result.sourceStates.size());
        NovelSearch.SourceState first = result.sourceStates.get(0), second = result.sourceStates.get(1);
        assertSame(empty, first.source);
        assertEquals(NovelSearch.SourceStatus.SUCCEEDED, first.status);
        assertEquals(0, first.hitCount);
        assertEquals("", first.failure);
        assertSame(failed, second.source);
        assertEquals(NovelSearch.SourceStatus.FAILED, second.status);
        assertEquals(-1, second.hitCount);
        assertEquals("读取响应超时", second.failure);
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

    @Test public void deletingSourcePersistsByIdAndKeepsOtherSourcesUsingTheSameMirror() {
        NovelSearch.Source deleted = bundled("so-2"), kept = bundled("so-10");
        int originalCount = NovelSearch.loadSources(context).size();
        String mirror = "https://mirror.example/books/";
        // 0.4.6 allowed two entries to share a mirror. Both must still be individually editable/removable.
        context.getSharedPreferences("novel-sources", Context.MODE_PRIVATE).edit()
                .putString(deleted.id + ".url", mirror).putString(kept.id + ".url", mirror).apply();
        NovelSearch.saveSource(context, kept, mirror, false);

        NovelSearch.deleteSource(context, deleted);
        NovelSearch.deleteSource(context, deleted);
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.saveSource(context, deleted, mirror, true));

        Context reopened = context.createConfigurationContext(context.getResources().getConfiguration());
        List<NovelSearch.Source> remaining = NovelSearch.loadSources(reopened);
        assertEquals(originalCount - 1, remaining.size());
        assertFalse(remaining.stream().anyMatch(source -> source.id.equals(deleted.id)));
        NovelSearch.Source retained = bundled(kept.id);
        assertFalse(retained.enabled);
        assertEquals(mirror, retained.baseUrl);
        SharedPreferences prefs = reopened.getSharedPreferences("novel-sources", Context.MODE_PRIVATE);
        assertFalse(prefs.contains(deleted.id + ".url"));
        assertFalse(prefs.contains(deleted.id + ".enabled"));
    }

    @Test public void deletingAllSourcesLeavesAnEmptyCatalogAndMakesNoRequests() throws Exception {
        for (NovelSearch.Source source : NovelSearch.loadSources(context)) NovelSearch.deleteSource(context, source);
        List<NovelSearch.Source> remaining = NovelSearch.loadSources(context);
        assertTrue(remaining.isEmpty());
        NovelSearch.Report report = new NovelSearch().aggregate(remaining, "三国演义");
        assertEquals(0, report.attempted);
        assertTrue(report.hits.isEmpty());
    }

    @Test public void batchImportSkipsExistingAndWithinFileDuplicatesAndSurvivesReload() throws Exception {
        NovelSearch.Source original = bundled("so-10");
        JSONObject rule = new JSONObject(original.rule.toString()).put("url", "HTTPS://BOOKS.Example:443/feed/../Reads")
                .put("name", "新书源");
        JSONObject repeated = new JSONObject(rule.toString()).put("url", "https://books.example/Reads/")
                .put("id", "other").put("name", "相同地址");
        JSONObject path = new JSONObject(rule.toString()).put("url", "https://books.example/reads");
        JSONObject port = new JSONObject(rule.toString()).put("url", "https://books.example:8443/Reads");
        NovelSearch.ImportResult first = NovelSearch.importSources(context,
                new JSONArray().put(original.rule).put(rule).put(repeated).put(path).put(port).toString());
        assertEquals(3, first.added);
        assertEquals(2, first.duplicates);
        assertEquals(original.name, first.firstDuplicateName);
        Context reopened = context.createConfigurationContext(context.getResources().getConfiguration());
        List<NovelSearch.Source> all = NovelSearch.loadSources(reopened);
        NovelSearch.Source imported = all.get(all.size() - 3);
        assertEquals("新书源", imported.name);
        assertNotEquals(original.id, imported.id);
        assertEquals("https://books.example/reads/", all.get(all.size() - 2).baseUrl);
        assertEquals("https://books.example:8443/Reads/", all.get(all.size() - 1).baseUrl);
        assertNotEquals(imported.id, all.get(all.size() - 2).id);
        assertNotEquals(imported.id, all.get(all.size() - 1).id);
        NovelSearch.saveSource(context, imported, "https://mirror.example", false);
        assertEquals(imported.name, NovelSearch.importKnownSite(context, "https://mirror.example:443/").firstDuplicateName);
        NovelSearch.ImportResult second = NovelSearch.importSources(context, repeated.toString());
        assertEquals(0, second.added);
        assertEquals(1, second.duplicates);
        assertEquals("新书源", second.firstDuplicateName);
        assertFalse(bundled(imported.id).enabled);
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.saveSource(context, original, imported.defaultUrl, true));
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.saveSource(context, original, "https://mirror.example", true));
        NovelSearch.deleteSource(context, imported);
        assertNull(NovelSearch.importKnownSite(context, "https://mirror.example/"));
        assertEquals(1, NovelSearch.importSources(context, repeated.toString()).added);
        assertEquals("相同地址", bundled(imported.id).name);
    }

    @Test public void invalidBatchDoesNotCommitItsEarlierValidSource() throws Exception {
        JSONObject valid = new JSONObject(bundled("so-2").rule.toString()).put("url", "https://new.example");
        JSONObject invalid = new JSONObject().put("name", "无搜索规则").put("url", "https://other.example");
        String batch = new JSONArray().put(valid).put(invalid).toString();
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.importSources(context, batch));
        assertNull(NovelSearch.importKnownSite(context, "https://new.example"));
        assertThrows(IllegalArgumentException.class, () -> NovelSearch.importSources(context, valid + " trailing"));
    }

    @Test public void siteTemplateKeepsRulesAndMirrorAndDuplicateUsesFirstOwner() throws Exception {
        NovelSearch.Source template = bundled("so-10");
        NovelSearch.deleteSource(context, template);
        List<NovelSearch.Source> templates = NovelSearch.sourceTemplates(context);
        assertTrue(templates.stream().anyMatch(source -> source.id.equals(template.id)));
        assertEquals(1, NovelSearch.importSite(context, "https://example.net/novels", template).added);
        assertEquals(templates.size(), NovelSearch.sourceTemplates(context).size());
        List<NovelSearch.Source> active = NovelSearch.loadSources(context);
        NovelSearch.Source site = active.get(active.size() - 1);
        assertEquals(site.name, NovelSearch.importKnownSite(context, "HTTPS://EXAMPLE.NET:443/novels/.").firstDuplicateName);
        assertEquals("https://example.net/novels/", site.defaultUrl);
        assertEquals(template.defaultUrl, site.ruleBaseUrl);
        NovelSearch engine = new NovelSearch();
        assertEquals("https://example.net/novels/s.php", engine.resolve(site, site.baseUrl,
                site.rule.getJSONObject("search").getString("url")));
        assertEquals(1, NovelSearch.importSite(context, site.defaultUrl, template).duplicates);
        assertEquals(1, NovelSearch.importSources(context, template.rule.toString()).added);
        assertEquals(template.defaultUrl, bundled(template.id).baseUrl);
        NovelSearch.saveSource(context, site, "https://new-mirror.example/books", true);
        NovelSearch.Source moved = bundled(site.id);
        assertEquals("https://new-mirror.example/books/12", engine.resolve(moved, moved.baseUrl,
                "https://example.net/novels/12"));
    }

    @Test public void knownSiteRestoresBundledDefaultsOfflineEvenIfOriginallyDisabled() {
        NovelSearch.Source disabled = bundled("so-5");
        assertFalse(disabled.enabled);
        NovelSearch.ImportResult duplicate = NovelSearch.importKnownSite(context, "HTTPS://WWW.22BIQU.COM:443");
        assertEquals(1, duplicate.duplicates);
        assertEquals(disabled.name, duplicate.firstDuplicateName);
        NovelSearch.saveSource(context, disabled, "https://other.example/books", true);
        NovelSearch.deleteSource(context, disabled);
        assertEquals(1, NovelSearch.importKnownSite(context, disabled.defaultUrl).added);
        NovelSearch.Source restored = bundled(disabled.id);
        assertEquals(disabled.name, restored.name);
        assertEquals(disabled.defaultUrl, restored.baseUrl);
        assertFalse(restored.enabled);
        assertNull(NovelSearch.importKnownSite(context, "https://other.example/books"));
    }

    @Test public void canceledImportDoesNotRestoreDeletedSourceOrWriteNewRule() throws Exception {
        NovelSearch.Source removed = bundled("so-5");
        NovelSearch.deleteSource(context, removed);
        JSONObject rule = new JSONObject(removed.rule.toString()).put("url", "https://new.example");
        SourceCatalog catalog = new SourceCatalog(context);
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () -> catalog.importKnownSite(removed.defaultUrl));
            assertThrows(CancellationException.class, () -> catalog.importRules(rule.toString()));
            assertThrows(CancellationException.class, () -> catalog.importSite("https://cloned.example", removed));
        } finally {
            Thread.interrupted();
        }
        assertFalse(NovelSearch.loadSources(context).stream().anyMatch(s -> s.id.equals(removed.id)));
        assertNull(NovelSearch.importKnownSite(context, "https://new.example"));
        assertNull(NovelSearch.importKnownSite(context, "https://cloned.example"));
    }

    @Test public void cancelingAggregateInterruptsItsWorkersAndDropsQueuedSources() throws Exception {
        CountDownLatch started = new CountDownLatch(4), stopped = new CountDownLatch(4);
        AtomicInteger searches = new AtomicInteger();
        AtomicBoolean canceled = new AtomicBoolean();
        NovelSearch engine = new NovelSearch() {
            @Override List<Hit> search(Source source, String query) throws IOException {
                searches.incrementAndGet();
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
        List<NovelSearch.Source> sources = Collections.nCopies(12, bundled("so-2"));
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
        assertEquals(4, searches.get());
    }

    private NovelSearch.Source bundled(String id) {
        for (NovelSearch.Source source : NovelSearch.loadSources(context)) {
            if (id.equals(source.id)) return source;
        }
        throw new AssertionError("缺少测试书源 " + id);
    }
}
