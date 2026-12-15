package com.jiyue.reader;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** In-app mini player. Only its capsule intercepts book and shelf gestures. */
final class ReadAloudFloat extends LinearLayout {
    static final int WIDTH_DP = 124;
    private final ShelfCover cover;
    private final FrameLayout open;
    private final Control play, close;
    private final ObjectAnimator rotation;
    private final int slop;
    private String bookId = "";
    private boolean rotating, docked, dragging;
    private float downX, downY, startX, startY, savedY;
    private int safeTop, safeRight;
    private Boolean dark;

    ReadAloudFloat(Context context, Runnable showPanel, Runnable toggle, Runnable stop) {
        super(context);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setGravity(Gravity.CENTER_VERTICAL);
        setElevation(dp(4));
        setClipToOutline(true);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();

        cover = new ShelfCover(context);
        open = new FrameLayout(context) {
            private final Path disc = new Path();

            @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
                super.onSizeChanged(w, h, oldW, oldH);
                disc.reset();
                disc.addCircle(w / 2f, h / 2f, dp(40) / 2f, Path.Direction.CW);
            }

            @Override protected void dispatchDraw(Canvas canvas) {
                // Keep the mask stationary while the jacket rotates, including on software canvases.
                canvas.save();
                canvas.clipPath(disc);
                super.dispatchDraw(canvas);
                canvas.restore();
            }
        };
        open.setOnClickListener(v -> showPanel.run());
        open.setFocusable(true);
        open.addView(cover, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
        addView(open, dp(48), dp(48));

        play = new Control(context, false);
        play.setOnClickListener(v -> toggle.run());
        addView(play, dp(44), dp(48));
        close = new Control(context, true);
        close.setContentDescription("结束听书");
        close.setOnClickListener(v -> stop.run());
        addView(close, dp(32), dp(48));

        rotation = ObjectAnimator.ofFloat(cover, View.ROTATION, 0, 360);
        rotation.setDuration(6000);
        rotation.setInterpolator(new LinearInterpolator());
        rotation.setRepeatCount(ValueAnimator.INFINITE);
    }

    void bind(ReadAloudState state, ReadingSettings settings) {
        if (!bookId.equals(state.bookId)) {
            bookId = state.bookId;
            rotation.cancel();
            cover.setRotation(0);
            cover.bind(bookId, state.bookTitle);
        }
        String description = "打开听书面板，" + state.bookTitle + "，" + state.chapterTitle;
        if (!description.equals(open.getContentDescription())) {
            open.setContentDescription(description);
        }
        if (dark == null || dark != settings.dark()) {
            dark = settings.dark();
            GradientDrawable shape = Ui.surface(getContext(), dark ? 0xFF303030 : 0xFFFFFFFF, 24);
            shape.setStroke(1, dark ? 0x20FFFFFF : 0x14000000);
            setBackground(shape);
            play.ink = dark ? 0xD8FFFFFF : 0xCC191919;
            close.ink = dark ? 0x88FFFFFF : 0x7F191919;
            close.invalidate();
        }
        play.paused = state.phase == ReadAloudState.Phase.PAUSED;
        play.setContentDescription(play.paused ? "继续听书" : "暂停听书");
        play.progress = state.textLength > 0
                ? Math.min(1f, Math.max(0f, state.offset / (float) state.textLength)) : 0;
        play.invalidate();
        rotating = state.phase == ReadAloudState.Phase.PLAYING;
        updateRotation(isShown() && getWindowVisibility() == VISIBLE);
    }

    private void updateRotation(boolean visible) {
        if (rotating && visible && isAttachedToWindow()) {
            if (rotation.isPaused()) rotation.resume();
            else if (!rotation.isStarted()) rotation.start();
        } else if (rotation.isRunning()) {
            rotation.pause();
        }
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        updateRotation(visible);
    }

    @Override protected void onDetachedFromWindow() {
        rotation.cancel();
        animate().cancel();
        dragging = false;
        super.onDetachedFromWindow();
    }

    void position(boolean menu, int left, int top, int right, int bottom) {
        safeTop = top;
        safeRight = right;
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) getLayoutParams();
        int margin = bottom + dp(menu ? ReadingMenu.BAR_HEIGHT_DP + 16 : 60);
        if (docked == menu && p.leftMargin == left + dp(12) && p.bottomMargin == margin) return;
        docked = menu;
        dragging = false;
        animate().cancel();
        setTranslationX(0);
        setTranslationY(menu ? 0 : savedY);
        p.leftMargin = left + dp(12);
        p.bottomMargin = margin;
        setLayoutParams(p);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (!docked && !dragging) {
            savedY = clampY(savedY);
            setTranslationY(savedY);
        }
    }

    private float clampY(float value) {
        return Math.max(Math.min(0, safeTop + dp(50) - getTop()), Math.min(dp(10), value));
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (docked) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getRawX();
                downY = event.getRawY();
                startY = getTranslationY();
                dragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(event.getRawX() - downX) > slop || Math.abs(event.getRawY() - downY) > slop) {
                    animate().cancel();
                    startX = getTranslationX();
                    dragging = true;
                    move(event);
                    return true;
                }
                break;
        }
        return false;
    }

    private void move(MotionEvent event) {
        View parent = (View) getParent();
        float limit = parent.getWidth() - getRight() - safeRight - dp(12);
        setTranslationX(Math.max(0, Math.min(limit, startX + event.getRawX() - downX)));
        setTranslationY(clampY(startY + event.getRawY() - downY));
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!dragging) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                move(event);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                savedY = getTranslationY();
                animate().translationX(0).setDuration(200).start();
                break;
        }
        return true;
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }

    private static final class Control extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path triangle = new Path();
        final boolean close;
        boolean paused;
        int ink;
        float progress;

        Control(Context c, boolean close) {
            super(c);
            this.close = close;
            setFocusable(true);
            paint.setStrokeCap(Paint.Cap.ROUND);
            triangle.moveTo(-4, -7);
            triangle.lineTo(6.5f, 0);
            triangle.lineTo(-4, 7);
            triangle.close();
        }

        @Override protected void onDraw(Canvas canvas) {
            float density = getResources().getDisplayMetrics().density;
            canvas.save();
            canvas.translate(getWidth() / 2f - (close ? 2 * density : 0), getHeight() / 2f);
            canvas.scale(density, density);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.6f);
            paint.setColor(ink);
            if (close) {
                canvas.drawLine(-5.5f, -5.5f, 5.5f, 5.5f, paint);
                canvas.drawLine(-5.5f, 5.5f, 5.5f, -5.5f, paint);
            } else {
                paint.setAlpha(32);
                canvas.drawCircle(0, 0, 15, paint);
                paint.setAlpha(140);
                if (progress > 0) canvas.drawArc(-15, -15, 15, 15, -90, 360 * progress, false, paint);
                paint.setColor(ink);
                paint.setStyle(Paint.Style.FILL);
                if (paused) canvas.drawPath(triangle, paint);
                else {
                    canvas.drawRoundRect(-5, -6, -1.6f, 6, 1, 1, paint);
                    canvas.drawRoundRect(1.6f, -6, 5, 6, 1, 1, paint);
                }
            }
            canvas.restore();
        }
    }
}
