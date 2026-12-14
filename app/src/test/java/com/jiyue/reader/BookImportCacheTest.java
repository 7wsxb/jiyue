package com.jiyue.reader;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BookImportCacheTest {
    private static final String AUTHORITY = "com.jiyue.reader.importtest";
    private static final Uri URI = Uri.parse("content://" + AUTHORITY + "/document/1");
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();
    private final TestProvider provider = new TestProvider();
    private Context context;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        provider.file = tmp.newFile("春天.txt");
        write("山外有山");
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.applicationInfo = context.getApplicationInfo();
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider);
    }

    private void write(String text) throws IOException {
        Files.write(provider.file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void unchangedUriSkipsOriginalButModifiedOrNewUriReadsAndHashes() throws Exception {
        Book first = BookImporter.importBook(context, URI);
        assertEquals(first.id, BookImporter.importBook(context, URI).id);
        assertEquals(1, provider.opens);
        write("海上生花"); // Same length.
        provider.modified++;
        Book changed = BookImporter.importBook(context, URI);
        assertNotEquals(first.id, changed.id);
        assertEquals("海上生花", changed.readChapter(0));
        Uri moved = URI.buildUpon().appendPath("新位置").build();
        assertEquals(changed.id, BookImporter.importBook(context, moved).id);
        assertEquals(3, provider.opens);
        write("春江花月夜"); // Now only the length differs.
        assertNotEquals(changed.id, BookImporter.importBook(context, URI).id);
        assertEquals(4, provider.opens);
    }

    @Test public void missingOrUnsupportedMetadataAlwaysUsesFullImport() throws Exception {
        provider.modified = 0L;
        Book first = BookImporter.importBook(context, URI);
        write("海上生花");
        Book next = BookImporter.importBook(context, URI);
        assertNotEquals(first.id, next.id);
        provider.rejectModified = true;
        assertEquals(next.id, BookImporter.importBook(context, URI).id);
        assertEquals(next.id, BookImporter.importBook(context, URI).id);
        assertEquals(4, provider.opens);
    }

    @Test public void lostIndexOrChapterIsRebuiltFromOriginal() throws Exception {
        Book book = BookImporter.importBook(context, URI);
        File dir = new File(Book.library(context), book.id);
        assertTrue(new File(dir, "index").delete());
        assertEquals(book.id, BookImporter.importBook(context, URI).id);
        assertTrue(Book.chapterFile(dir, 0).delete());
        assertEquals("山外有山", BookImporter.importBook(context, URI).readChapter(0));
        assertEquals(3, provider.opens);
        assertEquals(book.id, BookImporter.importBook(context, URI).id);
        assertEquals(3, provider.opens);
    }

    @Test public void sourceChangedDuringReadCannotPoisonCache() throws Exception {
        provider.changeOnOpen = true;
        assertThrows(IOException.class, () -> BookImporter.importBook(context, URI));
        provider.changeOnOpen = false;
        Book book = BookImporter.importBook(context, URI);
        assertEquals(book.id, BookImporter.importBook(context, URI).id);
        assertEquals(2, provider.opens);
    }

    public static class TestProvider extends ContentProvider {
        File file;
        long modified = 918273645000L;
        int opens;
        boolean changeOnOpen, rejectModified;

        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return "text/plain"; }

        @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
            MatrixCursor result = new MatrixCursor(columns);
            MatrixCursor.RowBuilder row = result.newRow();
            for (String col : columns) {
                if (OpenableColumns.DISPLAY_NAME.equals(col)) row.add(file.getName());
                else if (OpenableColumns.SIZE.equals(col)) row.add(file.length());
                else if (rejectModified) throw new IllegalArgumentException("Unsupported column");
                else if (Document.COLUMN_LAST_MODIFIED.equals(col)) row.add(modified);
                else row.add(null);
            }
            return result;
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            opens++;
            if (changeOnOpen) modified++;
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
            throw new UnsupportedOperationException();
        }
        @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    }
}
