package com.zyb.padtoolbox;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;

/**
 * 亮色毛玻璃背景：取当前壁纸做高质量模糊（三遍可分离盒式模糊，接近高斯），
 * 再叠一层白霜 scrim——壁纸色块透出来，深色文字在任何壁纸上都读得清。
 *
 * <p>为什么不用 Window.setBackgroundBlurRadius / FLAG_BLUR_BEHIND：
 * 跨窗口模糊要求窗口半透明+浮动，且依赖 OEM 在 SurfaceFlinger 打开
 * ro.surface_flinger.supports_background_blur，省电/视频时还会被运行时禁用。
 * 本工具箱是全屏常驻界面，在 MTK 等未开模糊开关的机器上开了反而会透出未模糊的桌面。
 * 自行模糊壁纸一次成图，不依赖 ROM 开关、无持续 GPU 开销、任何状态都稳定。
 */
final class GlassTheme {

    private GlassTheme() {
    }

    /** 页面背景：模糊壁纸 + 白霜 scrim；取不到壁纸时退回亮色渐变。 */
    static Drawable background(Context ctx) {
        Drawable blurred = null;
        try {
            Drawable wall = WallpaperManager.getInstance(ctx).getDrawable();
            if (wall != null) {
                blurred = blur(wall, ctx);
            }
        } catch (Throwable ignored) {
        }
        if (blurred == null) {
            return new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFFE8F0FB, 0xFFF7FAFF});
        }
        // 顶部透一点（44%），往下渐厚（78%），既有壁纸感又保住正文对比度
        GradientDrawable scrim = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x70FFFFFF, 0xC7FFFFFF});
        return new LayerDrawable(new Drawable[]{blurred, scrim});
    }

    /**
     * 在 1/4 分辨率上做三遍横竖盒式模糊，再双线性放大回全屏。
     * 三遍盒式模糊按中心极限定理近似高斯，比「缩小再放大」平滑得多，没有方块感。
     */
    private static Drawable blur(Drawable wall, Context ctx) {
        try {
            int dw = ctx.getResources().getDisplayMetrics().widthPixels;
            int dh = ctx.getResources().getDisplayMetrics().heightPixels;
            int w = Math.max(1, dw / 4);
            int h = Math.max(1, dh / 4);

            Bitmap small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(small);
            wall.setBounds(0, 0, w, h);
            wall.draw(c);

            boxBlur(small, Math.max(4, w / 48), 3);

            Bitmap out = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
            Canvas c2 = new Canvas(out);
            c2.drawBitmap(small, null, new Rect(0, 0, dw, dh),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            small.recycle();
            return new BitmapDrawable(ctx.getResources(), out);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 三遍可分离盒式模糊（O(N)，滑动窗口，无额外大数组分配）。 */
    private static void boxBlur(Bitmap bmp, int radius, int passes) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int n = w * h;
        int[] buf = new int[n];
        int[] tmp = new int[n];
        bmp.getPixels(buf, 0, w, 0, 0, w, h);
        for (int p = 0; p < passes; p++) {
            blurHorizontal(buf, tmp, w, h, radius);
            blurVertical(tmp, buf, w, h, radius);
        }
        bmp.setPixels(buf, 0, w, 0, 0, w, h);
    }

    private static void blurHorizontal(int[] src, int[] dst, int w, int h, int r) {
        int win = r * 2 + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int sr = 0, sg = 0, sb = 0;
            for (int k = -r; k <= r; k++) {
                int px = src[row + clamp(k, w)];
                sr += (px >> 16) & 0xFF;
                sg += (px >> 8) & 0xFF;
                sb += px & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000
                        | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int out = src[row + clamp(x - r, w)];
                int in = src[row + clamp(x + r + 1, w)];
                sr += ((in >> 16) & 0xFF) - ((out >> 16) & 0xFF);
                sg += ((in >> 8) & 0xFF) - ((out >> 8) & 0xFF);
                sb += (in & 0xFF) - (out & 0xFF);
            }
        }
    }

    private static void blurVertical(int[] src, int[] dst, int w, int h, int r) {
        int win = r * 2 + 1;
        for (int x = 0; x < w; x++) {
            int sr = 0, sg = 0, sb = 0;
            for (int k = -r; k <= r; k++) {
                int px = src[clamp(k, h) * w + x];
                sr += (px >> 16) & 0xFF;
                sg += (px >> 8) & 0xFF;
                sb += px & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000
                        | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int out = src[clamp(y - r, h) * w + x];
                int in = src[clamp(y + r + 1, h) * w + x];
                sr += ((in >> 16) & 0xFF) - ((out >> 16) & 0xFF);
                sg += ((in >> 8) & 0xFF) - ((out >> 8) & 0xFF);
                sb += (in & 0xFF) - (out & 0xFF);
            }
        }
    }

    private static int clamp(int v, int max) {
        return v < 0 ? 0 : (v >= max ? max - 1 : v);
    }
}
