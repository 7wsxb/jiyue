package com.jiyue.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.View;
import android.view.ViewOutlineProvider;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Shows the book's thumbnail, or a typeset jacket until a thumbnail is available. */
final class ShelfCover extends View {
    private static final int[] CLOTH = {0xFF415D65, 0xFF665470, 0xFF83705C, 0xFF4E6963,
            0xFF725959, 0xFF4A5770, 0xFF805E48, 0xFF5C664A};
    private static final Pattern BOOK_ID = Pattern.compile("[0-9a-f]{64}");
    private static final ThreadPoolExecutor LOADER = new ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "jiyue-shelf-covers"));
    private static final ThreadPoolExecutor ONLINE_LOADER = new ThreadPoolExecutor(3, 3, 15L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "jiyue-search-covers"));
    static {
        LOADER.allowCoreThreadTimeOut(true);
        ONLINE_LOADER.allowCoreThreadTimeOut(true);
    }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint letters = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF destination = new RectF();
    private String id = "", title = "";
    private Bitmap image;
    private StaticLayout typeset;
    private int cloth = CLOTH[0];
    private Runnable pending;
    private NovelSearch.Source coverSource;
    private Consumer<Bitmap> onThumbnail;

    ShelfCover(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        letters.setTypeface(Typeface.create("serif", Typeface.BOLD));
        letters.setColor(0xFFF6EFE0);
        int radius = Ui.dp(context, 4);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        setClipToOutline(true);
    }

    static int jacketColor(String id) {
        return CLOTH[Math.floorMod(id.hashCode(), CLOTH.length)];
    }

    void bind(String bookId, String bookTitle) {
        bind(bookId, bookTitle, null);
    }

    void onThumbnail(Consumer<Bitmap> listener) {
        onThumbnail = listener;
        if (image != null) listener.accept(image);
    }

    void bindSearchResult(String bookTitle, NovelSearch.Hit edition) {
        if (edition.coverUrl.isEmpty()) bind("search:" + bookTitle, bookTitle, null);
        else bind(edition.coverUrl, bookTitle, edition.source);
    }

    private void bind(String bookId, String bookTitle, NovelSearch.Source source) {
        if (id.equals(bookId) && title.equals(bookTitle)) return;
        cancelLoad();
        coverSource = source;
        id = bookId;
        title = bookTitle;
        image = CACHE.get(id);
        cloth = jacketColor(id);
        int count = title.codePointCount(0, title.length());
        int lines = count <= 4 ? 1 : count <= 8 ? 2 : 3;
        int perLine = Math.min(4, (count + lines - 1) / lines);
        letters.setTextSize(21);
        float prefixWidth = letters.measureText(title, 0, title.offsetByCodePoints(0, perLine));
        if (prefixWidth > 71) letters.setTextSize(21 * 71 / prefixWidth);
        typeset = StaticLayout.Builder.obtain(title, 0, title.length(), letters, 72)
                .setIncludePad(false).setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).build();
        if (isAttachedToWindow()) load();
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        load();
    }

    @Override protected void onDetachedFromWindow() {
        cancelLoad();
        super.onDetachedFromWindow();
    }

    private void cancelLoad() {
        if (pending != null) (coverSource == null ? LOADER : ONLINE_LOADER).remove(pending);
        pending = null;
    }

    private void load() {
        if (image != null || pending != null || (coverSource == null && !BOOK_ID.matcher(id).matches())) return;
        String requested = id;
        NovelSearch.Source source = coverSource;
        Context app = getContext().getApplicationContext();
        pending = new Runnable() {
            @Override public void run() {
                Bitmap bitmap = CACHE.get(requested);
                if (bitmap == null) {
                    if (source == null) {
                        File file = CoverThumbnail.file(new File(Book.library(app), requested));
                        if (file.isFile()) bitmap = BitmapFactory.decodeFile(file.getPath());
                    } else {
                        try {
                            bitmap = CoverThumbnail.decode(new NovelSearch().cover(source, requested));
                        } catch (IOException ignored) {
                            // The typeset jacket stays visible when a source cannot supply an image.
                        }
                    }
                    if (bitmap != null) CACHE.put(requested, bitmap);
                }
                Bitmap result = bitmap;
                MAIN.post(() -> {
                    if (pending != this) return;
                    pending = null;
                    image = result;
                    if (image != null && onThumbnail != null) onThumbnail.accept(image);
                    if (image != null) invalidate();
                });
            }
        };
        (source == null ? LOADER : ONLINE_LOADER).execute(pending);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth(), height = getHeight();
        if (width <= 0 || height <= 0) return;
        if (image != null) {
            float scale = Math.max(width / (float) image.getWidth(), height / (float) image.getHeight());
            float w = image.getWidth() * scale, h = image.getHeight() * scale;
            destination.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2);
            paint.setColor(0xFFFFFFFF);
            canvas.drawBitmap(image, null, destination, paint);
            return;
        }
        // Keep the spine, typesetting and rules proportional in both shelf layouts.
        canvas.drawColor(cloth);
        canvas.save();
        float unit = width / 100f;
        float h = height / unit;
        canvas.scale(unit, unit);
        paint.setColor(0x30000000);
        canvas.drawRect(0, 0, 5, h, paint);
        paint.setColor(0x37FFFFFF);
        canvas.drawRect(5, 0, 5.8f, h, paint);
        paint.setColor(0x8CE8D9BC);
        canvas.drawRect(15, 13, 90, 14.2f, paint);
        canvas.drawRect(15, h - 14, 90, h - 13.3f, paint);
        if (typeset != null) {
            canvas.translate(16, (h - typeset.getHeight()) * .43f);
            typeset.draw(canvas);
        }
        canvas.restore();
    }
}
