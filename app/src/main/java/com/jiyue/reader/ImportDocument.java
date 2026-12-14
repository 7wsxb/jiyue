package com.jiyue.reader;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;

import java.io.File;

/** A provider's size and modification time can identify an unchanged selection at the same URI. */
final class ImportDocument {
    final String name;
    final long size;
    final long modified;

    private ImportDocument(String name, long size, long modified) {
        this.name = name;
        this.size = size;
        this.modified = modified;
    }

    static ImportDocument inspect(ContentResolver resolver, Uri uri) {
        String last = uri.getLastPathSegment();
        String name = last == null ? "" : last.substring(last.lastIndexOf('/') + 1);
        if (ContentResolver.SCHEME_FILE.equals(uri.getScheme()) && uri.getPath() != null) {
            File file = new File(uri.getPath());
            return new ImportDocument(name, file.length(), file.lastModified());
        }
        String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, Document.COLUMN_LAST_MODIFIED};
        try (Cursor row = resolver.query(uri, columns, null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int col = row.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0 && !row.isNull(col)) name = row.getString(col);
                return new ImportDocument(name, number(row, OpenableColumns.SIZE),
                        number(row, Document.COLUMN_LAST_MODIFIED));
            }
        } catch (RuntimeException ignored) {
            // Some file providers reject projections containing an unfamiliar column.
            try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (row != null && row.moveToFirst() && !row.isNull(0)) name = row.getString(0);
            } catch (RuntimeException unavailable) {
                // The URI and MIME type can still be used for a full import.
            }
        }
        return new ImportDocument(name, -1, -1);
    }

    private static long number(Cursor row, String column) {
        int index = row.getColumnIndex(column);
        return index >= 0 && row.getType(index) == Cursor.FIELD_TYPE_INTEGER ? row.getLong(index) : -1;
    }

    boolean hasVersion() { return size > 0 && modified > 0; }

    boolean sameVersion(ImportDocument other) {
        return hasVersion() && size == other.size && modified == other.modified;
    }

    private String prefix() { return size + ":" + modified + ":"; }

    static SharedPreferences cache(Context context) {
        return context.getSharedPreferences("imported_documents", Context.MODE_PRIVATE);
    }

    String cachedId(SharedPreferences cache, Uri uri, File library) {
        if (!hasVersion()) return null;
        String record = cache.getString(uri.toString(), "");
        String prefix = prefix();
        if (!record.startsWith(prefix)) return null;
        String id = record.substring(prefix.length());
        boolean hadCover = id.endsWith(":cover");
        if (hadCover) id = id.substring(0, id.length() - ":cover".length());
        if (!id.matches("[0-9a-f]{64}")) return null;
        if (hadCover && !CoverThumbnail.file(new File(library, id)).isFile()) return null;
        return id;
    }

    void remember(SharedPreferences cache, Uri uri, Book book, File library) {
        boolean hasCover = CoverThumbnail.file(new File(library, book.id)).isFile();
        cache.edit().putString(uri.toString(), prefix() + book.id + (hasCover ? ":cover" : "")).apply();
    }
}
