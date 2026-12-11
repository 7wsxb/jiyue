package com.jiyue.reader;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** Imports the selected document once. The reader never needs access to the source URI again. */
public final class BookImporter {
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private enum Format { TXT, EPUB, INVALID_EPUB }

    private BookImporter() { }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消导入。");
    }

    public static synchronized Book importBook(Context context, Uri uri) throws IOException {
        checkInterrupted();
        ContentResolver resolver = context.getContentResolver();
        // One import runs at a time. Retrying after process death reuses the temporary file.
        File source = new File(context.getCacheDir(), "selected-book.import");
        try {
            String name = displayName(resolver, uri);
            String id;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException("无法打开所选文件。");
                id = copyAndHash(in, source);
            }
            Format format = formatOf(source, name, resolver.getType(uri));
            Book book = index(source, Book.library(context), name, format, id);
            if (format == Format.TXT || format == Format.EPUB) {
                Library library = new Library(context);
                // A content hash keeps its original format even if the picker later mislabels it.
                if (library.format(book.id).isEmpty()) library.setFormat(book.id, format.name());
            }
            return book;
        } catch (SecurityException e) {
            throw new IOException("无法访问所选文件，请重新选择。", e);
        } finally {
            source.delete();
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (RuntimeException ignored) {
            // Some document providers expose only a MIME type.
        }
        String last = uri.getLastPathSegment();
        if (last == null) return "";
        return last.substring(last.lastIndexOf('/') + 1);
    }

    private static String copyAndHash(InputStream in, File source) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        byte[] buffer = new byte[32768];
        int count;
        long total = 0;
        try (FileOutputStream out = new FileOutputStream(source)) {
            while ((count = in.read(buffer)) != -1) {
                checkInterrupted();
                total += count;
                if (total > MAX_BYTES) throw new IOException("请选择 128 MiB 以内的文件。");
                out.write(buffer, 0, count);
                digest.update(buffer, 0, count);
            }
        }
        StringBuilder id = new StringBuilder(64);
        for (byte b : digest.digest()) {
            id.append(Character.forDigit((b >>> 4) & 15, 16));
            id.append(Character.forDigit(b & 15, 16));
        }
        return id.toString();
    }

    static Book index(File source, File library, String name, String mime, String id) throws IOException {
        return index(source, library, name, formatOf(source, name, mime), id);
    }

    private static Book index(File source, File library, String name, Format format, String id) throws IOException {
        checkInterrupted();
        if (!library.isDirectory() && !library.mkdirs()) throw new IOException("无法创建本地书架。");
        File stage = new File(library, ".importing");
        discardStage(stage);
        File dest = new File(library, id);
        if (dest.isDirectory()) {
            Book existing = Book.load(dest);
            if (format == Format.EPUB && !CoverThumbnail.file(dest).isFile()) EpubText.restoreCover(source, dest);
            return existing;
        }
        if (!stage.mkdir()) throw new IOException("无法创建书籍目录。");
        try {
            int dot = name.lastIndexOf('.');
            String title = dot > 0 ? name.substring(0, dot) : name;
            ChapterWriter writer = new ChapterWriter(stage);
            if (format == Format.EPUB) {
                title = EpubText.read(source, writer, title, stage);
            } else if (format == Format.TXT) {
                PlainText.read(source, writer);
            } else if (format == Format.INVALID_EPUB) {
                throw new IOException("无法解析 EPUB，请选择完整的电子书文件。");
            } else {
                throw new IOException("请选择 TXT 或 EPUB 格式的小说文件。");
            }
            writer.finish(title);
            checkInterrupted();
            if (!stage.renameTo(dest)) throw new IOException("无法保存书籍，请检查剩余空间后重试。");
            return Book.load(dest);
        } finally {
            discardStage(stage);
        }
    }

    private static Format formatOf(File source, String name, String mime) throws IOException {
        checkInterrupted();
        String lower = name.toLowerCase(Locale.ROOT);
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(source))) {
            if (in.read() == 'P' && in.read() == 'K' && in.read() == 3 && in.read() == 4) return Format.EPUB;
        }
        if (lower.endsWith(".epub") || "application/epub+zip".equals(mime)) return Format.INVALID_EPUB;
        if (lower.endsWith(".txt") || "text/plain".equals(mime)) return Format.TXT;
        return null;
    }

    private static void discardStage(File stage) {
        File[] files = stage.listFiles();
        if (files != null) for (File file : files) file.delete();
        if (stage.exists()) stage.delete();
    }
}
