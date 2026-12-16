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
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * A row of discrete ticks representing file segments, used as the transfer
 * "film strip". Segments fill as their byte range lands. Reads as a progress
 * meter that also communicates how many parallel streams are working.
 */
public final class SegmentBar extends View {
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float progress = 0;
    private int segments = 48;

    public SegmentBar(Context c) {
        super(c);
        bg.setColor(Theme.SURFACE_HI);
        fg.setColor(Theme.ACCENT);
        hi.setColor(Theme.GREEN);
    }

    /** Recolor for placement on the near-black sheet. */
    public void setOnDark(boolean dark) {
        bg.setColor(dark ? Theme.DARK_LINE : Theme.SURFACE_HI);
        fg.setColor(dark ? Theme.NEON : Theme.ACCENT);
        hi.setColor(dark ? Theme.NEON : Theme.GREEN);
        invalidate();
    }

    public void setProgress(float p) {
        progress = Math.max(0, Math.min(1, p));
        invalidate();
    }

    public void setComplete(boolean done) {
        hi.setAlpha(done ? 255 : 0);
        invalidate();
    }

    public void setSegments(int n) {
        segments = Math.max(8, n);
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        float gap = Math.max(Theme.dp(getContext(), 1.5f), w * 0.004f);
        float segW = (w - gap * (segments - 1)) / segments;
        float radius = Math.min(segW / 2f, Theme.dp(getContext(), 2.5f));
        float filled = progress * segments;
        for (int i = 0; i < segments; i++) {
            float left = i * (segW + gap);
            r.set(left, 0, left + segW, h);
            float f = Math.max(0, Math.min(1, filled - i));
            c.drawRoundRect(r, radius, radius, bg);
            if (f > 0) {
                float wl = r.left, wr = r.left + segW * f;
                RectF fill = new RectF(wl, 0, wr, h);
                Paint p = hi.getAlpha() > 0 && f >= 1 ? hi : fg;
                c.drawRoundRect(fill, radius, radius, p);
            }
        }
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        setMeasuredDimension(w, Theme.dp(getContext(), 8));
    }
}