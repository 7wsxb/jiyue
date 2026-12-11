package com.jiyue.reader;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RectShape;

import java.util.Random;

/** A repeatable paper surface shared by the stationary page and animated page leaves. */
final class PaperTexture {
    private static final int SIDE = 128;
    private static final PaperTexture[] cache = new PaperTexture[ReadingSettings.Paper.values().length];
    private final int baseColor;
    private final Paint surface = new Paint();

    static PaperTexture forPaper(ReadingSettings.Paper theme, int background) {
        if (theme != ReadingSettings.Paper.WHITE && theme != ReadingSettings.Paper.KRAFT
                && theme != ReadingSettings.Paper.WOOD) return null;
        int index = theme.ordinal();
        if (cache[index] == null || cache[index].baseColor != background) {
            cache[index] = new PaperTexture(theme, background);
        }
        return cache[index];
    }

    private PaperTexture(ReadingSettings.Paper theme, int background) {
        baseColor = background;
        int[] pixels = new int[SIDE * SIDE];
        Random grain = new Random(76213L + theme.ordinal());
        int amplitude = theme == ReadingSettings.Paper.WHITE ? 1 : 3;
        int red = Color.red(background), green = Color.green(background), blue = Color.blue(background);
        for (int y = 0; y < SIDE; y++) {
            for (int x = 0; x < SIDE; x++) {
                int shade = grain.nextInt(2 * amplitude + 1) - amplitude;
                if (theme == ReadingSettings.Paper.WOOD) {
                    double wave = 2 * Math.PI / SIDE;
                    shade += (int) Math.round(3 * Math.sin(5 * y * wave + 1.5 * Math.sin(x * wave)));
                }
                pixels[y * SIDE + x] = Color.rgb(red + shade, green + shade, blue + shade);
            }
        }
        Bitmap tile = Bitmap.createBitmap(pixels, SIDE, SIDE, Bitmap.Config.ARGB_8888);
        surface.setShader(new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
    }

    Drawable drawable() {
        ShapeDrawable fill = new ShapeDrawable(new RectShape());
        fill.getPaint().setShader(surface.getShader());
        return fill;
    }

    void draw(Canvas canvas, int width, int height) {
        canvas.drawRect(0, 0, width, height, surface);
    }
}
