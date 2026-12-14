package com.jiyue.reader;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LegacyStorageCleanupTest {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    @Rule public final TemporaryFolder storage = new TemporaryFolder();

    @Test public void upgradeReleasesOnlyFormerStorageGrantsAndPreservesLibrary() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File parent = storage.newFolder("Documents");
        File directory = new File(parent, "极阅");
        assertTrue(directory.mkdir());
        File source = new File(directory, "山间.txt");
        String text = "山外有山";
        Files.write(source.toPath(), text.getBytes(StandardCharsets.UTF_8));
        Book book = BookImporter.importBook(context, Uri.fromFile(source));
        Library shelf = new Library(context);
        shelf.opened(book);
        String group = shelf.createGroup("已读", Collections.singletonList(book.id));
        shelf.savePosition(book, 0, 2, .5f);
        SharedPreferences importCache = ImportDocument.cache(context);
        String importRecord = importCache.getString(Uri.fromFile(source).toString(), null);
        assertNotNull(importRecord);

        String authority = "com.android.externalstorage.documents";
        Uri tree = DocumentsContract.buildTreeDocumentUri(authority, "primary:Documents");
        Uri owned = DocumentsContract.buildDocumentUri(authority, "primary:Downloads/山间.txt");
        Uri other = DocumentsContract.buildDocumentUri(authority, "primary:Downloads/另一份.txt");
        ContentResolver resolver = context.getContentResolver();
        resolver.takePersistableUriPermission(tree, READ | WRITE);
        resolver.takePersistableUriPermission(owned, READ | WRITE);
        resolver.takePersistableUriPermission(other, READ);
        SharedPreferences location = context.getSharedPreferences("bookStorage", Context.MODE_PRIVATE);
        location.edit().putString("tree", tree.toString()).apply();
        SharedPreferences origins = context.getSharedPreferences("local_book_origins", Context.MODE_PRIVATE);
        origins.edit().putString("book." + book.id, owned.toString()).putInt("owned." + owned, WRITE).apply();

        LegacyStorageCleanup.run(context);
        assertEquals(0, modes(resolver, tree));
        assertEquals(READ, modes(resolver, owned));
        assertEquals(READ, modes(resolver, other));
        assertTrue(location.getAll().isEmpty());
        assertTrue(origins.getAll().isEmpty());

        // A grant reacquired by a new owner after the upgrade must survive another launch.
        resolver.takePersistableUriPermission(owned, WRITE);
        LegacyStorageCleanup.run(context);
        assertEquals(READ | WRITE, modes(resolver, owned));
        assertEquals(importRecord, importCache.getString(Uri.fromFile(source).toString(), null));
        assertEquals(Collections.singletonList(book.id), new Library(context).books(group));
        assertEquals(2, shelf.offset(book.id));
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(source.toPath()));
        Files.delete(source.toPath());
        assertEquals(text, Book.load(context, book.id).readChapter(0));
    }

    private static int modes(ContentResolver resolver, Uri uri) {
        for (UriPermission grant : resolver.getPersistedUriPermissions()) {
            if (uri.equals(grant.getUri())) {
                return (grant.isReadPermission() ? READ : 0) | (grant.isWritePermission() ? WRITE : 0);
            }
        }
        return 0;
    }
}
