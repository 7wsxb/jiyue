package com.jiyue.reader;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.rules.TemporaryFolder;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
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

        OnlineSourceSwitch.saveCandidates(book, Arrays.asList(current, alternate, mirror));

        Book reopened = Book.load(book.directory());
        assertEquals(2, OnlineSourceSwitch.allCandidates(reopened).size());
        OnlineSourceSwitch.Editions editions = new OnlineSourceSwitch.Editions(reopened);
        assertEquals("so-1", editions.current.source.id);
        assertEquals(1, editions.alternatives.size());
        assertEquals("so-2", editions.alternatives.get(0).source.id);
        assertEquals("https://two.test/", editions.alternatives.get(0).source.baseUrl);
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

    @Test public void verifiedChapterCarriesRealTextAndCommitsShelfAndPositionTogether() throws Exception {
        Library library = new Library(RuntimeEnvironment.getApplication());
        Book original = onlineBook(temporary.newFolder("old"), "起航", "回港");
        Book next = onlineBook(temporary.newFolder("new"), "序", "起航", "回港");
        library.opened(original);
        library.savePosition(original, 0, 5, .2f);
        String group = library.createGroup("在读", Collections.singleton(original.id));
        library.setPinned(original.id, true);
        library.setFormat(next.id, "离线");
        OnlineSourceSwitch.CandidateBook candidate =
                new OnlineSourceSwitch.CandidateBook(next, Collections.singletonList(1));
        String body = "海风吹过甲板。";
        Files.write(Book.chapterFile(next.directory(), 1).toPath(), body.getBytes(StandardCharsets.UTF_8));
        ReadingStart verified = OnlineSourceSwitch.verify(original, candidate, 1, 42, .5f);
        assertEquals(original.id, library.active());
        assertFalse(library.onShelf(next.id));
        assertEquals(body, verified.text);
        assertEquals(4, verified.offset);
        assertEquals(next.bookProgress(1, 4f / body.length()), verified.progress(), .0001f);
        assertEquals(body.length(), OnlineSourceSwitch.verify(original, candidate, 1, 42, -1f).offset);

        library.openAlternate(original, verified);
        assertEquals(next.id, library.active());
        assertEquals(Arrays.asList(next.id, original.id), library.books(group));
        assertTrue(library.isPinned(next.id));
        assertEquals("离线", library.format(next.id));
        assertEquals(next.stableChapterLink(1), library.chapterLink(next.id));
        assertEquals(4, library.offset(next.id));
        assertEquals(5, library.offset(original.id));
    }

    @Test public void invalidBodyDoesNotPublishCandidateMetadata() throws Exception {
        Book original = onlineBook(temporary.newFolder("old"), "起航");
        Book next = onlineBook(temporary.newFolder("new"), "起航");
        OnlineSourceSwitch.CandidateBook candidate =
                new OnlineSourceSwitch.CandidateBook(next, Collections.singletonList(0));
        Files.write(Book.chapterFile(next.directory(), 0).toPath(), "  ".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> OnlineSourceSwitch.verify(original, candidate, 0, 0, 0f));
        assertFalse(new File(next.directory(), "alternates.json").exists());
    }

    @Test public void resumeFollowsStableLinkThenClampsIndexIfLinkDisappears() throws Exception {
        Library library = new Library(RuntimeEnvironment.getApplication());
        File dir = temporary.newFolder("reordered");
        Book original = onlineBook(dir, "序", "起航", "回港");
        library.opened(original, false);
        library.savePosition(original, 2, 3, .8f);
        Book.writeOnlineIndex(new File(dir, "index"), original.title, Arrays.asList("回港", "序"),
                Arrays.asList(original.stableChapterLink(2), original.stableChapterLink(0)));
        assertEquals(0, library.resumeChapter(Book.load(dir)));
        assertEquals(1, library.resumeChapter(onlineBook(dir, "序", "起航")));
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
