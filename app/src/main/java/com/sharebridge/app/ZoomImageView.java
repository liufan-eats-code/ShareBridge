/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * Full-screen photo preview surface: fit-to-screen bitmap with pinch zoom,
 * drag pan while zoomed, double-tap zoom toggle, and horizontal swipe to
 * the previous/next item while at fit scale. Hand-rolled on Matrix +
 * gesture detectors (no third-party image library); the pure scale/swipe
 * decisions live in {@link MediaLibrary} so they are host testable.
 *
 * The view does not own the bitmap: the caller recycles it after handing
 * over a replacement or clearing it.
 */
public final class ZoomImageView extends View {
    public interface OnSwipe {
        /** dx &lt; 0: swiped left (next), dx &gt; 0: swiped right (previous). */
        void onSwipe(float dx, float dy);
    }

    private static final float MAX_SCALE = 4f;
    private static final float DOUBLE_TAP_SCALE = 2.5f;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private OnSwipe swipeListener;

    private Bitmap bitmap;
    /** Multiplier over the fit-to-screen scale; 1 = whole photo visible. */
    private float userScale = 1f;
    private float panX;
    private float panY;
    private float downX;
    private float downY;
    private boolean multiTouch;

    public ZoomImageView(Context c) {
        super(c);
        setClickable(true);
        scaleDetector = new ScaleGestureDetector(c,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector d) {
                        float before = userScale;
                        userScale = MediaLibrary.clampScale(
                                userScale * d.getScaleFactor(), 1f, MAX_SCALE);
                        if (userScale != before) {
                            // Keep the focal point roughly stationary.
                            float ratio = userScale / before;
                            panX = (panX + getWidth() / 2f - d.getFocusX()) * ratio
                                    + d.getFocusX() - getWidth() / 2f;
                            panY = (panY + getHeight() / 2f - d.getFocusY()) * ratio
                                    + d.getFocusY() - getHeight() / 2f;
                            clampPan();
                            invalidate();
                        }
                        return true;
                    }
                });
        gestureDetector = new GestureDetector(c,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(MotionEvent e) { return true; }

                    @Override public boolean onDoubleTap(MotionEvent e) {
                        userScale = MediaLibrary.doubleTapScale(
                                userScale, DOUBLE_TAP_SCALE, MAX_SCALE);
                        if (userScale == 1f) {
                            panX = 0;
                            panY = 0;
                        } else {
                            panX = getWidth() / 2f - e.getX();
                            panY = getHeight() / 2f - e.getY();
                            clampPan();
                        }
                        invalidate();
                        return true;
                    }

                    @Override public boolean onScroll(MotionEvent e1, MotionEvent e2,
                                                      float distanceX, float distanceY) {
                        if (userScale > 1f && !multiTouch) {
                            panX -= distanceX;
                            panY -= distanceY;
                            clampPan();
                            invalidate();
                            return true;
                        }
                        return false;
                    }
                });
    }

    public void setOnSwipe(OnSwipe listener) { swipeListener = listener; }

    /** Shows a bitmap at fit scale; null clears the surface. */
    public void setBitmap(Bitmap bmp) {
        bitmap = bmp;
        userScale = 1f;
        panX = 0;
        panY = 0;
        invalidate();
    }

    public Bitmap bitmap() { return bitmap; }
    public boolean isZoomed() { return userScale > 1.01f; }

    private float fitScale() {
        if (bitmap == null || getWidth() == 0 || getHeight() == 0) return 1f;
        return Math.min((float) getWidth() / bitmap.getWidth(),
                (float) getHeight() / bitmap.getHeight());
    }

    private void clampPan() {
        if (bitmap == null) {
            panX = 0;
            panY = 0;
            return;
        }
        float scale = fitScale() * userScale;
        float drawnW = bitmap.getWidth() * scale;
        float drawnH = bitmap.getHeight() * scale;
        float maxX = Math.max(0f, (drawnW - getWidth()) / 2f);
        float maxY = Math.max(0f, (drawnH - getHeight()) / 2f);
        panX = Math.max(-maxX, Math.min(maxX, panX));
        panY = Math.max(-maxY, Math.min(maxY, panY));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bitmap == null || bitmap.isRecycled()) return;
        float scale = fitScale() * userScale;
        float dx = (getWidth() - bitmap.getWidth() * scale) / 2f + panX;
        float dy = (getHeight() - bitmap.getHeight() * scale) / 2f + panY;
        matrix.reset();
        matrix.postScale(scale, scale);
        matrix.postTranslate(dx, dy);
        canvas.drawBitmap(bitmap, matrix, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            multiTouch = false;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            multiTouch = true;
        }
        boolean handled = scaleDetector.onTouchEvent(e);
        handled = gestureDetector.onTouchEvent(e) || handled;
        if (action == MotionEvent.ACTION_UP && !multiTouch && !isZoomed()
                && swipeListener != null) {
            float dx = e.getX() - downX;
            float dy = e.getY() - downY;
            if (Math.abs(dx) > Theme.dp(getContext(), 64)) {
                swipeListener.onSwipe(dx, dy);
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (userScale < 1.01f) {
                userScale = 1f;
                panX = 0;
                panY = 0;
                invalidate();
            }
        }
        return handled || true;
    }
}
