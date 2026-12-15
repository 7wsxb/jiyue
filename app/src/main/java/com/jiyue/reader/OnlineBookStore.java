package com.jiyue.reader;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.BitSet;
import java.util.concurrent.CopyOnWriteArrayList;

/** On-demand chapter storage for online books. Complete files are published atomically. */
final class OnlineBookStore {
    static final long MAX_CHAPTER_BYTES = 128L * 1024 * 1024;

    interface Listener {
        void onChapterAvailable(String bookId, int chapter);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final int LOCK_COUNT = 256;
    private static final Object[] CHAPTER_LOCKS = new Object[LOCK_COUNT];
    static {
        for (int i = 0; i < CHAPTER_LOCKS.length; i++) CHAPTER_LOCKS[i] = new Object();
    }

    private OnlineBookStore() {}

    /** Open under the same lock used to promote a cache file to a permanent download. */
    static Reader openLocal(Context context, Book book, int chapter) throws IOException {
        File directory = book.directory();
        synchronized (chapterLock(directory, chapter)) {
            File file = Book.chapterFile(directory, chapter);
            if (!isReadable(file) && context != null) {
                File cached = Book.chapterFile(cacheDirectory(context, book), chapter);
                if (!file.isFile() || isReadable(cached)) file = cached;
            }
            return Book.openText(file, MAX_CHAPTER_BYTES);
        }
    }

    static String fetch(Context context, Book book, int chapter) throws IOException {
        return fetch(context, book, chapter, null);
    }

    static String fetch(Context context, Book book, int chapter, NovelDownloader.Opening opening) throws IOException {
        File bookDirectory = book.directory();
        Object lock = chapterLock(bookDirectory, chapter);
        synchronized (lock) {
            File persistent = Book.chapterFile(bookDirectory, chapter);
            File root = cacheDirectory(context, book);
            File cached = Book.chapterFile(root, chapter);
            boolean downloaded = isReadable(persistent);
            if (downloaded || isReadable(cached)) {
                String text = read(downloaded ? persistent : cached);
                if (opening != null) opening.ready(book, chapter, text);
                return text;
            }
            String text = NovelDownloader.readOnlineChapter(context, book, chapter, opening);
            if (opening != null) opening.ready(book, chapter, text);
            try {
                ensureDirectory(root);
                writeAtomically(cached, root, text, "chapter-");
            } catch (IOException writeError) {
                if (opening == null) throw writeError;
                opening.cacheFailed(book);
                return text;
            }
            notifyAvailable(book.id, chapter);
            return text;
        }
    }

    static void downloadPersistent(Context context, Book book, int chapter) throws IOException {
        File directory = book.directory();
        File destination = Book.chapterFile(directory, chapter);
        synchronized (chapterLock(directory, chapter)) {
            if (isReadable(destination)) return;

            File cached = Book.chapterFile(cacheDirectory(context, book), chapter);
            if (isReadable(cached)) {
                ensureDirectory(directory);
                moveAtomically(cached, destination);
                notifyAvailable(book.id, chapter);
                return;
            }

            String text = NovelDownloader.readOnlineChapter(context, book, chapter);
            ensureDirectory(directory);
            writeAtomically(destination, directory, text, "manual-");
            notifyAvailable(book.id, chapter);
        }
    }

    private static File cacheDirectory(Context context, Book book) {
        return new File(new File(context.getCacheDir(), "online-chapters"), book.id);
    }

    static boolean isChapterAvailable(Context context, Book book, int chapter) {
        return isReadable(Book.chapterFile(book.directory(), chapter))
                || isReadable(Book.chapterFile(cacheDirectory(context, book), chapter));
    }

    /** Reads file metadata only. Called on a worker when an online directory opens. */
    static BitSet availableChapters(Context context, Book book) {
        BitSet available = new BitSet(book.chapterCount());
        for (File directory : new File[] {cacheDirectory(context, book), book.directory()}) {
            File[] files = directory.listFiles();
            if (files == null) continue;
            for (File file : files) {
                if (Thread.currentThread().isInterrupted()) return available;
                String name = file.getName();
                if (!name.endsWith(".txt")) continue;
                try {
                    int chapter = Integer.parseInt(name.substring(0, name.length() - 4));
                    if (chapter >= 0 && chapter < book.chapterCount() && name.equals(chapter + ".txt")
                            && isReadable(file)) available.set(chapter);
                } catch (NumberFormatException ignored) {
                    // Only canonical chapter filenames represent published content.
                }
            }
        }
        return available;
    }

    static void addListener(Listener listener) { LISTENERS.addIfAbsent(listener); }
    static void removeListener(Listener listener) { LISTENERS.remove(listener); }

    private static void notifyAvailable(String id, int chapter) {
        for (Listener listener : LISTENERS) listener.onChapterAvailable(id, chapter);
    }

    private static Object chapterLock(File directory, int chapter) {
        int hash = 31 * directory.getAbsolutePath().hashCode() + chapter;
        return CHAPTER_LOCKS[(hash & 0x7fffffff) % LOCK_COUNT];
    }

    private static boolean isReadable(File file) {
        long length = file.length();
        return length > 0 && length <= MAX_CHAPTER_BYTES && file.isFile();
    }

    private static String read(File file) throws IOException {
        long length = file.length();
        if (length <= 0 || length > MAX_CHAPTER_BYTES) throw new IOException("正文不完整，请重新导入。");
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void ensureDirectory(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("无法创建章节缓存。");
    }

    private static void writeAtomically(File destination, File directory, String text, String prefix) throws IOException {
        File temp = File.createTempFile(prefix, ".tmp", directory);
        try {
            Files.write(temp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            moveAtomically(temp, destination);
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    private static void moveAtomically(File source, File destination) throws IOException {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException noAtomicMove) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
