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
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/** Dual-ring progress dial on the dark sheet with a live speed sparkline underneath. */
public final class DialView extends View {

    private final Paint ringBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringFg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint spark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sparkFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final RectF sparkBox = new RectF();

    private float progress = 0f;
    private float live = 0f;
    private String big = "0%";
    private String small = "";
    private final float[] samples = new float[72];
    private int sampleCount = 0;

    public DialView(Context c) {
        super(c);
        ringBg.setStyle(Paint.Style.STROKE);
        ringBg.setStrokeWidth(Theme.dp(c, 10));
        ringBg.setColor(Theme.DARK_LINE);
        ringBg.setStrokeCap(Paint.Cap.ROUND);

        ringFg.setStyle(Paint.Style.STROKE);
        ringFg.setStrokeWidth(Theme.dp(c, 10));
        ringFg.setStrokeCap(Paint.Cap.ROUND);
        ringFg.setColor(Theme.NEON);

        arcGlow.setStyle(Paint.Style.STROKE);
        arcGlow.setStrokeWidth(Theme.dp(c, 18));
        arcGlow.setStrokeCap(Paint.Cap.ROUND);
        arcGlow.setColor(0x2EA6E82E);

        spark.setStyle(Paint.Style.STROKE);
        spark.setStrokeWidth(Theme.dp(c, 2));
        spark.setColor(Theme.NEON);
        spark.setStrokeCap(Paint.Cap.ROUND);
        spark.setStrokeJoin(Paint.Join.ROUND);

        sparkFill.setStyle(Paint.Style.FILL);

        label.setColor(Theme.DARK_TEXT);
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(Theme.display());

        sub.setColor(Theme.DARK_DIM);
        sub.setTextAlign(Paint.Align.CENTER);
        sub.setTypeface(Theme.mono());
    }

    public void setState(float progress, String big, String small) {
        this.progress = Math.max(0f, Math.min(1f, progress));
        this.big = big;
        this.small = small == null ? "" : small;
        invalidate();
    }

    /** Feeds one sample of instantaneous bytes/sec (0 for idle). */
    public void pushSpeed(double bytesPerSec) {
        if (sampleCount < samples.length) {
            samples[sampleCount++] = (float) Math.max(0, bytesPerSec);
        } else {
            System.arraycopy(samples, 1, samples, 0, samples.length - 1);
            samples[samples.length - 1] = (float) Math.max(0, bytesPerSec);
        }
        invalidate();
    }

    public void resetSpeed() {
        sampleCount = 0;
        for (int i = 0; i < samples.length; i++) samples[i] = 0;
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        float ringZone = Math.min(w, h) * 0.72f;
        float cx = w / 2f;
        float cy = ringZone / 2f + Theme.dp(getContext(), 8);
        float r = ringZone / 2f - Theme.dp(getContext(), 14);
        box.set(cx - r, cy - r, cx + r, cy + r);

        float sweep = 360f * progress;
        if (progress > 0.001f) {
            c.drawArc(box, -90f, sweep, false, arcGlow);
            c.drawArc(box, -90f, sweep, false, ringFg);
        }
        c.drawArc(box, -90f, 359.99f, false, ringBg);

        label.setTextSize(Theme.sp(getContext(), 40));
        float ty = cy + Theme.dp(getContext(), 6);
        c.drawText(big, cx, ty, label);

        if (!small.isEmpty()) {
            sub.setTextSize(Theme.sp(getContext(), 12));
            c.drawText(small, cx, ty + Theme.dp(getContext(), 24), sub);
        }

        // sparkline in the lower band
        float top = ringZone;
        float bh = h - top - Theme.dp(getContext(), 4);
        if (bh > Theme.dp(getContext(), 24) && sampleCount > 1) {
            sparkBox.set(Theme.dp(getContext(), 6), top, w - Theme.dp(getContext(), 6), top + bh);
            float max = 1;
            for (int i = 0; i < sampleCount; i++) max = Math.max(max, samples[i]);
            float stepX = sparkBox.width() / Math.max(1, sampleCount - 1);
            android.graphics.Path p = new android.graphics.Path();
            for (int i = 0; i < sampleCount; i++) {
                float x = sparkBox.left + i * stepX;
                float y = sparkBox.bottom - (samples[i] / max) * (sparkBox.height() - Theme.dp(getContext(), 4));
                if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
            }
            android.graphics.Path fill = new android.graphics.Path(p);
            fill.lineTo(sparkBox.right, sparkBox.bottom);
            fill.lineTo(sparkBox.left, sparkBox.bottom);
            fill.close();
            sparkFill.setShader(new LinearGradient(0, sparkBox.top, 0, sparkBox.bottom,
                    0x2EA6E82E, 0x00A6E82E, Shader.TileMode.CLAMP));
            c.drawPath(fill, sparkFill);
            sparkFill.setShader(null);
            c.drawPath(p, spark);
        }
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        if (h == 0) h = Theme.dp(getContext(), 220);
        setMeasuredDimension(w, h);
    }
}