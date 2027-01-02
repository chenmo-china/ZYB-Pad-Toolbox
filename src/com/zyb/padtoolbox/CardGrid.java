/*
 * AeroPad — 自适应网格容器
 * Copyright (C) 2026 SettingsEnhance authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.zyb.padtoolbox;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

/**
 * 自适应列数的网格容器，兼容调用方传入的 {@link android.widget.LinearLayout.LayoutParams}。
 *
 * <p>列数由容器实际宽度决定：每列至少 {@code minColDp}，最多 {@code maxCols} 列，
 * 所以同一份代码在 10 寸平板上排 2~4 列，缩成浮动小窗时自动退回单列。
 *
 * <p>{@code decorateChildren = true} 时，每个子项自动获得圆角白玻璃卡片背景与涟漪，
 * 于是设置页里每一行开关/滑块都是一张独立的小玻璃卡，整齐且层次分明。
 */
final class CardGrid extends ViewGroup {

    private final int maxCols;
    private final int minColPx;
    private final int gapPx;
    private final boolean decorateChildren;
    private final int accent;

    CardGrid(Context ctx, int maxCols, float minColDp, float gapDp, boolean decorateChildren) {
        super(ctx);
        this.maxCols = maxCols;
        this.minColPx = dp(ctx, minColDp);
        this.gapPx = dp(ctx, gapDp);
        this.decorateChildren = decorateChildren;
        int a;
        try {
            a = ctx.getColor(android.R.color.system_accent1_600);
        } catch (Throwable t) {
            a = 0xFF2563EB;
        }
        this.accent = a;
    }

    private static int dp(Context ctx, float v) {
        return Math.round(ctx.getResources().getDisplayMetrics().density * v);
    }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
        return new MarginLayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
    }

    /** 让 {@code card.addView(row, new LinearLayout.LayoutParams(...))} 直接可用。 */
    @Override
    protected LayoutParams generateLayoutParams(ViewGroup.LayoutParams p) {
        return new MarginLayoutParams(p);
    }

    @Override
    public LayoutParams generateLayoutParams(AttributeSet attrs) {
        return new MarginLayoutParams(getContext(), attrs);
    }

    @Override
    protected boolean checkLayoutParams(ViewGroup.LayoutParams p) {
        return p instanceof MarginLayoutParams;
    }

    @Override
    public void addView(View child, int index, ViewGroup.LayoutParams params) {
        super.addView(child, index, params);
        if (decorateChildren) {
            decorate(child);
        }
    }

    /** 把一行设置包成独立玻璃卡片：圆角 + 细描边 + 淡投影 + 主题色涟漪。 */
    private void decorate(View child) {
        int corner = dp(getContext(), 20);
        GradientDrawable content = new GradientDrawable();
        content.setColor(0xC8FFFFFF);
        content.setCornerRadius(corner);
        content.setStroke(Math.max(1, dp(getContext(), 1)), 0x1A000000);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(corner);
        mask.setColor(0xFFFFFFFF);
        child.setBackground(new RippleDrawable(
                ColorStateList.valueOf((46 << 24) | (accent & 0x00FFFFFF)), content, mask));
        child.setElevation(dp(getContext(), 1.2f));
    }

    private int columns(int width) {
        int c = (width + gapPx) / (minColPx + gapPx);
        if (c < 1) {
            c = 1;
        }
        return Math.min(c, maxCols);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.EXACTLY) {
            w = getSuggestedMinimumWidth();
        }
        int c = columns(w);
        int colW = Math.max(1, (w - gapPx * (c - 1)) / c);
        int rowH = 0;
        int totalH = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) {
                continue;
            }
            if (i % c == 0 && i > 0) {
                totalH += rowH + gapPx;
                rowH = 0;
            }
            child.measure(MeasureSpec.makeMeasureSpec(colW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            rowH = Math.max(rowH, child.getMeasuredHeight());
        }
        totalH += rowH;
        setMeasuredDimension(w, totalH);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l;
        int c = columns(w);
        int colW = Math.max(1, (w - gapPx * (c - 1)) / c);
        int rowH = 0;
        int y = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) {
                continue;
            }
            if (i % c == 0 && i > 0) {
                y += rowH + gapPx;
                rowH = 0;
            }
            int x = (i % c) * (colW + gapPx);
            child.layout(x, y, x + colW, y + child.getMeasuredHeight());
            rowH = Math.max(rowH, child.getMeasuredHeight());
        }
    }
}
