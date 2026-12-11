package com.jiyue.reader;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Looper;
import android.view.ViewGroup;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class EpubCoverTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static byte[] coverImage() {
        Bitmap image = Bitmap.createBitmap(750, 1000, Bitmap.Config.ARGB_8888);
        image.eraseColor(Color.BLUE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes));
        image.recycle();
        return bytes.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String path, byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private File epub(boolean epub3, byte[] image) throws Exception {
        File source = temp.newFile("雾山.epub");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(source))) {
            entry(zip, "META-INF/container.xml", utf8("<container><rootfiles><rootfile full-path='OPS/book.opf'/>"
                    + "</rootfiles></container>"));
            String metadata = epub3 ? "" : "<meta name='cover' content='painting'/>";
            String properties = epub3 ? " properties='other cover-image'" : "";
            entry(zip, "OPS/book.opf", utf8("<package><metadata><title>雾山</title>" + metadata
                    + "</metadata><manifest><item id='ch' media-type='application/xhtml+xml' href='text.xhtml'/>"
                    + "<item id='painting' media-type='image/png' href='../art/front%20cover.png'" + properties
                    + "/></manifest><spine><itemref idref='ch'/></spine></package>"));
            entry(zip, "OPS/text.xhtml", utf8("<html><body><p>一场春雨。</p></body></html>"));
            entry(zip, "art/front cover.png", image);
        }
        return source;
    }

    private Book importBook(File source, File library) throws Exception {
        return BookImporter.index(source, library, source.getName(), "application/epub+zip", "mountain");
    }

    @Test public void fileFormatBadgesFollowImportedContentAcrossRenames() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Library library = new Library(context);
        File txt = temp.newFile("旧书.txt");
        Files.write(txt.toPath(), utf8("第一章\n山外有山。"));
        Book original = BookImporter.importBook(context, Uri.fromFile(txt));
        assertEquals("TXT", library.format(original.id));
        File misnamed = new File(txt.getParentFile(), "旧书.epub");
        Files.move(txt.toPath(), misnamed.toPath());
        Book copy = BookImporter.importBook(context, Uri.fromFile(misnamed));
        assertEquals(original.id, copy.id);
        assertEquals("TXT", library.format(copy.id));
        File epub = epub(true, coverImage());
        Files.move(epub.toPath(), txt.toPath());
        Book zipped = BookImporter.importBook(context, Uri.fromFile(txt));
        assertEquals("EPUB", library.format(zipped.id));
    }

    @Test public void epub3CoverUsesResolvedManifestPathAndIsDownsampled() throws Exception {
        File library = temp.newFolder("books");
        Book book = importBook(epub(true, coverImage()), library);
        assertEquals("一场春雨。", book.readChapter(0));
        Bitmap cover = BitmapFactory.decodeFile(CoverThumbnail.file(new File(library, book.id)).getPath());
        assertNotNull(cover);
        assertEquals(360, cover.getWidth());
        assertEquals(480, cover.getHeight());
        assertTrue(Color.blue(cover.getPixel(180, 240)) > 240);
    }

    @Test public void reimportRestoresLegacyDeclaredCoverToExistingBook() throws Exception {
        File library = temp.newFolder("books");
        File source = epub(false, coverImage());
        Book book = importBook(source, library);
        File thumb = CoverThumbnail.file(new File(library, book.id));
        assertTrue(thumb.isFile());
        Files.delete(thumb.toPath());
        Book reopened = importBook(source, library);
        assertTrue(thumb.isFile());
        assertEquals(book.id, reopened.id);
        assertEquals(1, library.list().length);
    }

    @Test public void malformedImageStillImportsReadableBook() throws Exception {
        File library = temp.newFolder("books");
        Book book = importBook(epub(true, utf8("损坏的图片")), library);
        assertEquals("一场春雨。", book.readChapter(0));
        assertFalse(CoverThumbnail.file(new File(library, book.id)).exists());
    }

    @Test public void recycledCoverShowsCurrentBookAfterAsyncLoad() throws Exception {
        String blueId = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        String plainId = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        ActivityController<Activity> host = Robolectric.buildActivity(Activity.class).setup();
        try {
            Activity activity = host.get();
            File directory = new File(Book.library(activity), blueId);
            assertTrue(directory.mkdirs());
            CoverThumbnail.write(directory, coverImage());
            ShelfCover cover = new ShelfCover(activity);
            activity.setContentView(cover, new ViewGroup.LayoutParams(60, 80));
            cover.layout(0, 0, 60, 80);
            cover.bind(blueId, "雾山");
            Bitmap frame = Bitmap.createBitmap(60, 80, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(frame);
            long timeout = System.nanoTime() + 5_000_000_000L;
            do {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                cover.draw(canvas);
                if (isBlue(frame.getPixel(30, 65))) break;
                Thread.sleep(10);
            } while (System.nanoTime() < timeout);
            assertTrue(isBlue(frame.getPixel(30, 65)));
            cover.bind(plainId, "月夜");
            cover.draw(canvas);
            assertFalse(isBlue(frame.getPixel(30, 65)));
        } finally {
            host.pause().stop().destroy();
        }
    }

    private static boolean isBlue(int color) { return Color.blue(color) > 240 && Color.red(color) < 15; }
}
