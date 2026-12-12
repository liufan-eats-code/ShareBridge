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
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * A segmented picker that matches the app's dark card language.
 * Used for connection count and self-test size instead of a spinner:
 * every option stays visible, one tap selects, the chosen pill is filled.
 */
public final class ChoiceRow extends LinearLayout {
    public interface OnPick { void onPick(int index, String label); }

    private final List<TextView> cells = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private int selected = 0;
    private OnPick callback;

    public ChoiceRow(Context c, String[] options, int initial) {
        super(c);
        setOrientation(HORIZONTAL);
        GradientDrawable track = Theme.round(c, 0xFF101721, 13);
        track.setStroke(Theme.dp(c, 1), Theme.LINE_SOFT);
        setBackground(track);
        setPadding(Theme.dp(c, 4), Theme.dp(c, 4), Theme.dp(c, 4), Theme.dp(c, 4));

        selected = Math.max(0, Math.min(options.length - 1, initial));
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            labels.add(options[i]);
            TextView cell = Ui.text(c, options[i], 12, Theme.TEXT_DIM, Theme.mono());
            cell.setGravity(Gravity.CENTER);
            int pv = Theme.dp(c, 9);
            cell.setPadding(Theme.dp(c, 4), pv, Theme.dp(c, 4), pv);
            cell.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cell.setClickable(true);
            cell.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    setSelected(idx, true);
                }
            });
            addView(cell);
            cells.add(cell);
        }
        paint();
    }

    public void setOnPick(OnPick p) { callback = p; }

    public int selected() { return selected; }

    public String label() { return labels.get(selected); }

    public void setSelected(int index, boolean notify) {
        if (index < 0 || index >= cells.size()) return;
        selected = index;
        paint();
        if (notify && callback != null) callback.onPick(index, labels.get(index));
    }

    private void paint() {
        for (int i = 0; i < cells.size(); i++) {
            TextView cell = cells.get(i);
            boolean on = i == selected;
            if (on) {
                GradientDrawable d = Theme.round(getContext(), 0xFF1E3557, 10);
                d.setStroke(Theme.dp(getContext(), 1), 0xFF3C6CA8);
                cell.setBackground(d);
                cell.setTextColor(0xFFEAF2FF);
            } else {
                cell.setBackground(null);
                cell.setTextColor(Theme.TEXT_MUTE);
            }
        }
    }
}