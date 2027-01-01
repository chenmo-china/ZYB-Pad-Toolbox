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
 * 毛玻璃背景：取当前壁纸，两级缩小再放大得到低成本的「磨砂模糊」，
 * 上面叠一层深色渐变 scrim，保证任何壁纸上浅色文字都可读。
 *
 * <p>不用 RenderEffect / FLAG_BLUR_BEHIND：MTK 老机器对窗口模糊支持参差，
 * 位图缩放这条路全版本可用且开销一次性。
 */
final class GlassTheme {

    private GlassTheme() {
    }

    /** 页面背景：虚化壁纸 + scrim；取不到壁纸时退回深色渐变。 */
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
                    new int[]{0xFF1A2233, 0xFF0F141F});
        }
        GradientDrawable scrim = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x5C0D1420, 0x99121A28});
        return new LayerDrawable(new Drawable[]{blurred, scrim});
    }

    /**
     * 缩放模糊：先 /6 粗缩，再 /20 细缩，最后双线性放大到全屏。
     * 两次缩小让糊得更均匀，接近高斯模糊的观感。
     */
    private static Drawable blur(Drawable wall, Context ctx) {
        try {
            int dw = ctx.getResources().getDisplayMetrics().widthPixels;
            int dh = ctx.getResources().getDisplayMetrics().heightPixels;
            int w1 = Math.max(1, dw / 6);
            int h1 = Math.max(1, dh / 6);
            Bitmap b1 = Bitmap.createBitmap(w1, h1, Bitmap.Config.ARGB_8888);
            Canvas c1 = new Canvas(b1);
            wall.setBounds(0, 0, w1, h1);
            wall.draw(c1);

            int w2 = Math.max(1, dw / 20);
            int h2 = Math.max(1, dh / 20);
            Bitmap b2 = Bitmap.createBitmap(w2, h2, Bitmap.Config.ARGB_8888);
            new Canvas(b2).drawBitmap(b1, null, new Rect(0, 0, w2, h2),
                    new Paint(Paint.FILTER_BITMAP_FLAG));

            Bitmap out = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
            Canvas c3 = new Canvas(out);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            c3.drawBitmap(b2, null, new Rect(0, 0, dw, dh), p);
            b1.recycle();
            b2.recycle();
            return new BitmapDrawable(ctx.getResources(), out);
        } catch (Throwable t) {
            return null;
        }
    }
}
