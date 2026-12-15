package com.jiyue.reader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class CoverThumbnail {
    private static final int MAX_EDGE = 480;

    static File file(File directory) { return new File(directory, "cover.webp"); }

    static Bitmap decode(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int width = options.outWidth, height = options.outHeight;
        if (width < 1 || height < 1 || width > 16384 || height > 16384
                || (long) width * height > 64_000_000) return null;

        int edge = Math.max(width, height);
        options.inSampleSize = 1;
        while (edge / options.inSampleSize >= 2 * MAX_EDGE) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap source = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (source == null || edge <= MAX_EDGE) return source;
        float scale = MAX_EDGE / (float) edge;
        Bitmap thumb = Bitmap.createScaledBitmap(source, Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)), true);
        if (thumb != source) source.recycle();
        return thumb;
    }

    @SuppressWarnings("deprecation") // WEBP is available on all supported Android versions.
    static void write(File directory, byte[] bytes) throws IOException {
        Bitmap thumb = decode(bytes);
        if (thumb == null) return;
        File temp = null;
        try {
            temp = File.createTempFile("cover-", ".tmp", directory);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                if (!thumb.compress(Bitmap.CompressFormat.WEBP, 86, out)) return;
            }
            BookImporter.checkInterrupted();
            Files.move(temp.toPath(), file(directory).toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            if (temp != null) temp.delete();
            thumb.recycle();
        }
    }
}
