package com.jiyue.reader;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.rules.TemporaryFolder;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class OnlineSourceSwitchTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void alternativesPersistAcrossReopenAndMirrorsShareTheStableEditionId() throws Exception {
        NovelSearch.Hit current = hit("so-1", "https://one.test/", "https://one.test/book/");
        String currentId = NovelDownloader.stableBookId(current);
        File directory = new File(temporary.getRoot(), currentId);
        assertTrue(directory.mkdir());
        Book book = onlineBook(directory, "第一章 出港", "第二章 归航");
        NovelSearch.Hit alternate = hit("so-2", "https://two.test/", "https://two.test/book/");
        NovelSearch.Hit mirror = hit("so-1", "https://mirror.test/", "https://mirror.test/book/");
        JSONObject metadata = new JSONObject().put("sourceId", current.source.id)
                .put("sourceBase", current.source.baseUrl).put("bookUrl", current.url);
        JSONObject storedCurrent = metadata.put("rule", current.source.rule)
                .put("title", current.title).put("author", current.author).put("bookUrl", current.url);
        Files.write(new File(book.directory(), "online.json").toPath(),
                storedCurrent.toString().getBytes(StandardCharsets.UTF_8));

        OnlineSourceSwitch.saveCandidates(null, book, Arrays.asList(current, alternate, mirror));

        Book reopened = Book.load(book.directory());
        assertEquals(2, OnlineSourceSwitch.allCandidates(reopened).size());
        assertEquals(1, OnlineSourceSwitch.candidates(reopened).size());
        assertEquals("so-2", OnlineSourceSwitch.candidates(reopened).get(0).source.id);
        assertEquals("https://two.test/", OnlineSourceSwitch.candidates(reopened).get(0).source.baseUrl);
        assertEquals("https://two.test/", OnlineSourceSwitch.allCandidates(reopened).get(1).source.baseUrl);
        java.util.List<NovelSearch.Hit> legacy = Arrays.asList(current, alternate, mirror);
        JSONArray fixture = new JSONArray();
        for (NovelSearch.Hit hit : legacy) fixture.put(new JSONObject().put("rule", hit.source.rule)
                .put("sourceId", hit.source.id).put("sourceName", hit.source.name)
                .put("baseUrl", hit.source.baseUrl).put("title", hit.title).put("author", hit.author)
                .put("url", hit.url));
        Files.write(new File(book.directory(), "alternates.json").toPath(), fixture.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(2, OnlineSourceSwitch.allCandidates(reopened).size());
    }

    @Test public void uniqueMissingAndAmbiguousChapterTitlesAreDistinguished() throws Exception {
        Book book = onlineBook(temporary.newFolder("match"), "第一章 出港", "第二章 归航", "第一章 出港");

        assertEquals(Collections.singletonList(1), OnlineSourceSwitch.matchingChapters(book, "第二章　归航"));
        assertTrue(OnlineSourceSwitch.matchingChapters(book, "第三章 暴雨").isEmpty());
        assertEquals(Arrays.asList(0, 2), OnlineSourceSwitch.matchingChapters(book, "第一章 出港"));
    }

    private static Book onlineBook(File directory, String... titles) throws Exception {
        java.util.List<String> urls = new java.util.ArrayList<>();
        for (int i = 0; i < titles.length; i++) urls.add("https://source.test/chapter/" + i);
        Book.writeOnlineIndex(new File(directory, "index"), "海上来信", Arrays.asList(titles), urls);
        return Book.load(directory);
    }

    private static NovelSearch.Hit hit(String id, String base, String url) throws Exception {
        JSONObject rule = new JSONObject().put("name", id).put("url", base)
                .put("toc", new JSONObject().put("item", "a"))
                .put("chapter", new JSONObject().put("content", "#content"));
        NovelSearch.Source source = new NovelSearch.Source(rule, id, id, base, base, true);
        return new NovelSearch.Hit(source, "海上来信", "林舟", url, "最新章");
    }
}
