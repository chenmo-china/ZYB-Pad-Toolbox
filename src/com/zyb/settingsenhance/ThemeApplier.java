/*
 * SettingsEnhance — 作业帮设置增强（LSPosed 模块）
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
package com.zyb.settingsenhance;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 透明背景 / 浅色模式 / 亚克力（背景模糊）。
 * 所有效果都在模块里开关，不改系统设置。
 *
 * 关键点：作业帮的页面背景不是一个 windowBackground 就能解决的，
 * 每个 Fragment 的布局自己写死了 @color/zyb_settings_content_color_bg，
 * 所以这里做的是「整棵 View 树按颜色映射」——把厂商写死的深色背景/白色文字
 * 统一映射到目标配色，透明和浅色才不会出现一块白一块黑。
 */
public final class ThemeApplier {

    /** 由设置进程塞进搜索页 Intent 的主题状态（搜索页是独立 App，读不到模块配置）。 */
    public static final String EXTRA_TRANSPARENT = "SettingsEnhance.transparent";
    public static final String EXTRA_LIGHT = "SettingsEnhance.light";
    public static final String EXTRA_ACRYLIC = "SettingsEnhance.acrylic";

    private static final int FLAG_BLUR_BEHIND = 0x00000004;

    // 厂商写死的颜色（res/values/colors.xml + ic_zyb_header_selected_item）
    private static final int DARK_CONTENT = 0xFF1F2127;
    private static final int DARK_HEADER = 0xFF181A1F;
    private static final int DARK_CARD = 0xFF2F333C;

    // 浅色目标
    private static final int LIGHT_CONTENT = 0xFFF5F6F8;
    private static final int LIGHT_HEADER = 0xFFEDEFF3;
    private static final int LIGHT_CARD = 0xFFF2F3F6;
    private static final int LIGHT_PILL = 0xFFE3E7EF;
    private static final int LIGHT_TEXT = 0xFF1B1B1F;
    private static final int LIGHT_SUB = 0xFF6E6E76;
    private static final int LIGHT_ICON = 0xFF3A3A42;

    // 亚克力
    private static final int ACRYLIC_CONTENT_DARK = 0x66101418;
    private static final int ACRYLIC_CONTENT_LIGHT = 0x66FFFFFF;
    private static final int ACRYLIC_HEADER_DARK = 0x590A0C10;
    private static final int ACRYLIC_HEADER_LIGHT = 0x59FFFFFF;

    private static final Map<Activity, Boolean> LISTENER_ADDED = new WeakHashMap<>();
    private static final Map<View, Integer> TINTED = new WeakHashMap<>();
    private static final Map<TextView, Integer> TEXT_COLORED = new WeakHashMap<>();
    private static final Map<TextView, Integer> ORIGINAL_TEXT = new WeakHashMap<>();

    private ThemeApplier() {
    }

    public static void install(ClassLoader cl) {
        XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class,
                new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        if (!isSettingsActivity(activity)) {
                            return;
                        }
                        try {
                            // 必须在这里就读到最新配置，窗口透明只能在 setContentView 之前设
                            android.content.Intent intent = activity.getIntent();
                            if (intent != null && intent.hasExtra(EXTRA_TRANSPARENT)) {
                                // 搜索页那种独立 App：配置从 Intent 里拿，别去跨进程读
                                Config.transparent = intent.getBooleanExtra(EXTRA_TRANSPARENT, false);
                                Config.light = intent.getBooleanExtra(EXTRA_LIGHT, false);
                                Config.acrylic = intent.getBooleanExtra(EXTRA_ACRYLIC, false);
                                Config.forced = true;
                            } else {
                                Config.forceRefresh(activity);
                            }
                            XposedBridge.log("SettingsEnhance: prep "
                                    + activity.getClass().getName()
                                    + " transparent=" + Config.transparent
                                    + " acrylic=" + Config.acrylic
                                    + " light=" + Config.light
                                    + (Config.forced ? " (from intent)" : ""));
                            prepareWindow(activity);
                        } catch (Throwable t) {
                            XposedBridge.log("SettingsEnhance: prepareWindow failed: " + t);
                        }
                    }

                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        if (!isSettingsActivity(activity)) {
                            return;
                        }
                        apply(activity);
                        // Fragment 的布局是后面才挂进来的，decor 再来一轮
                        final WeakReference<Activity> ref = new WeakReference<>(activity);
                        activity.getWindow().getDecorView().post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                Activity a = ref.get();
                                if (a != null) {
                                    apply(a);
                                }
                                } catch (Throwable t) {
                                    SafeHook.log("runnable failed: " + t);
                                }
                            }
                        });
                    }
                });

        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                Activity activity = (Activity) param.thisObject;
                if (isSettingsActivity(activity)) {
                    // 从模块设置页切回来时，Config.refresh 的 1.5 秒节流很可能还在窗口内，
                    // 于是这里读到的是切开关之前的旧值 —— 表现就是「开关明明开了，
                    // 页面还是旧主题」。onResume 是用户回到页面的那一刻，强制读一次。
                    Config.forceRefresh(activity);
                    apply(activity);
                }
            }
        });

        XposedHelpers.findAndHookMethod(Activity.class, "onWindowFocusChanged", boolean.class,
                new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        if (!isSettingsActivity(activity) || !((Boolean) param.args[0])) {
                            return;
                        }
                        try {
                            Config.refresh(activity);
                            applyColors(activity);
                        } catch (Throwable t) {
                            XposedBridge.log("SettingsEnhance: focus apply failed: " + t);
                        }
                    }
                });

        hookBackgroundSet();
    }

    /**
     * 在「背景被设置的那一刻」就把厂商写死的深色换掉。
     *
     * 只靠布局回调重绘是不够的：WiFi 页每次扫描结果更新都会重新 inflate / 重绑列表项，
     * 这些新视图带着布局里写死的 #1F2127 回来，要等下一次 onGlobalLayout（还被限流 200ms）
     * 才被改回透明——中间那一帧就是「会闪」。
     *
     * 这里挂在 View.setBackground 之后：只要新设置的背景正好是厂商那三个写死的深色，
     * 立刻对这一个视图跑一遍映射。判色很严格，不会误伤别的颜色，开销也只有一次 instanceof。
     */
    private static void hookBackgroundSet() {
        try {
            XposedHelpers.findAndHookMethod(View.class, "setBackground", Drawable.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (recoloring) {
                                return;
                            }
                            if (!Config.transparent && !Config.acrylic && !Config.light) {
                                return;
                            }
                            try {
                                Object arg = param.args[0];
                                if (!(arg instanceof Drawable)) {
                                    return;
                                }
                                Drawable drawable = (Drawable) arg;
                                // 不再只认厂商那三个写死的色值。
                                // A14 的设置整体换成 Material You 动态取色，卡片的深灰
                                // 来自 ?attr/colorSurface（#1F2124 一类的值），跟厂商色
                                // 对不上，老判定直接放行 —— 于是 RecyclerView 复用 item
                                // 时重新 setBackground，颜色又被还原成深灰，
                                // 屏幕上就出现「一半透明、一半还是深色卡片」。
                                // 现在改成问 mapColor 本人：它会改，才值得跑一遍。
                                int color = drawableColor(drawable);
                                if (color == NO_COLOR) {
                                    return;
                                }
                                // 关掉「强制重染」时退回原判定：只认厂商写死的三个色值。
                                if (!Config.deepRecolor && !isVendorColor(color)) {
                                    return;
                                }
                                boolean translucent = Config.transparent || Config.acrylic;
                                if (mapColor(color, Config.light, translucent,
                                        cornerRadius(drawable)) == color) {
                                    return;
                                }
                                View view = (View) param.thisObject;
                                recolor(view, view.getContext());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook setBackground failed: " + t);
        }
    }

    /** drawableColor 的「读不出颜色」哨兵值。 */
    private static final int NO_COLOR = 0x01000000;

    /** 每个 drawable 类的 getFillColor 方法缓存（A14 的 MaterialShapeDrawable）。 */
    private static final Map<Class<?>, java.lang.reflect.Method> FILL_GETTER = new WeakHashMap<>();
    /** 背景原始 alpha，降透明后要能还原。 */
    private static final Map<View, Integer> ORIGINAL_ALPHA = new WeakHashMap<>();

    /**
     * 从背景 drawable 里读出实际填充色。
     *
     * <p>认三种：
     * <ul>
     *   <li>{@link ColorDrawable} —— 纯色；</li>
     *   <li>{@link GradientDrawable} —— shape 卡片，带圆角；</li>
     *   <li>{@code MaterialShapeDrawable} —— A14 的设置卡片大量用它，
     *       填充色藏在 {@code getFillColor()} 里，不是 {@code getColor()}。</li>
     * </ul>
     * 别的类型（RippleDrawable / LayerDrawable / 图片）返回 {@link #NO_COLOR}，
     * 让调用方跳过 —— 宁可不动，也不要猜错颜色把界面搞花。
     */
    private static int drawableColor(Drawable drawable) {
        if (drawable == null) {
            return NO_COLOR;
        }
        if (drawable instanceof ColorDrawable) {
            return ((ColorDrawable) drawable).getColor();
        }
        if (drawable instanceof GradientDrawable) {
            try {
                ColorStateList state = ((GradientDrawable) drawable).getColor();
                if (state != null) {
                    return state.getDefaultColor();
                }
            } catch (Throwable ignored) {
            }
            return NO_COLOR;
        }
        try {
            java.lang.reflect.Method getter = FILL_GETTER.get(drawable.getClass());
            if (getter == null) {
                getter = drawable.getClass().getMethod("getFillColor");
                FILL_GETTER.put(drawable.getClass(), getter);
            }
            Object state = getter.invoke(drawable);
            if (state instanceof ColorStateList) {
                return ((ColorStateList) state).getDefaultColor();
            }
        } catch (Throwable ignored) {
        }
        return NO_COLOR;
    }

    /** 复合 drawable（MaterialShapeDrawable 一类）：换背景会丢圆角，只能改 alpha / tint。 */
    private static boolean isComposite(Drawable drawable) {
        return drawable != null
                && drawable.getClass().getName().endsWith("MaterialShapeDrawable");
    }

    /**
     * 降背景 alpha，保留形状和圆角。
     *
     * <p>{@code Drawable.setAlpha} 是基类方法，ColorDrawable / GradientDrawable /
     * MaterialShapeDrawable 都支持，比 {@code setBackgroundColor} 安全得多。
     */
    private static void applyBgAlpha(View view, Drawable bg, int alpha) {
        if (bg == null || alpha <= 0 || alpha >= 255) {
            return;
        }
        Integer original = ORIGINAL_ALPHA.get(view);
        if (original == null) {
            original = bg.getAlpha();
            ORIGINAL_ALPHA.put(view, original);
        }
        int want = original * alpha / 255;
        if (bg.getAlpha() != want) {
            bg.setAlpha(want);
        }
    }

    /** 给复合 drawable 上 tint，等价于换填充色但不丢圆角；传 0 表示摘掉 tint。 */
    private static void applyBgTint(Drawable bg, int color) {
        try {
            bg.setTintList(color == 0 ? null : ColorStateList.valueOf(color));
        } catch (Throwable ignored) {
        }
    }

    /** 是不是厂商那三个写死的深色（保守模式下唯一会处理的目标）。 */
    private static boolean isVendorColor(int color) {
        return color == DARK_CONTENT || color == DARK_HEADER || color == DARK_CARD;
    }

    /** 卡片圆角，用来区分「胶囊条」和「普通卡片」；读不到按 0 算。 */
    private static float cornerRadius(Drawable drawable) {
        if (drawable instanceof GradientDrawable) {
            try {
                return ((GradientDrawable) drawable).getCornerRadius();
            } catch (Throwable ignored) {
            }
        }
        return 0f;
    }

    private static boolean isSettingsActivity(Activity activity) {
        String name = activity.getClass().getName();
        if (name.startsWith("com.android.settings.")) {
            return true;
        }
        // Android 14 把「无障碍菜单」从 SystemUI 拆成了独立 APK / 独立进程
        // （com.android.systemui.accessibility.accessibilitymenu），
        // 它自己的设置页也要跟主题走，不然跟旁边几个页面完全两个色系。
        return name.startsWith("com.android.systemui.accessibility.accessibilitymenu.");
    }

    /**
     * 必须在 setContentView 之前把窗口设为半透明，否则透明背景不会生效。
     *
     * 两个 flag 缺一不可：
     *  - `setFormat(TRANSLUCENT)`：让窗口 surface 带 alpha 通道，这是「允许透出去」；
     *  - `FLAG_SHOW_WALLPAPER`：让系统真的在窗口**后面铺一层壁纸**。
     *
     * 只设前者的话，窗口确实是半透明的（多任务里的缩略图能透出后面的桌面），
     * 但系统不会给它垫壁纸，透出来的就是纯黑——正是「设置背景变黑、多任务才透明」的成因。
     * `dumpsys window` 里能看到 `fmt=TRANSLUCENT` 而 flags 中没有 SHOW_WALLPAPER。
     */
    private static void prepareWindow(Activity activity) {
        Window window = activity.getWindow();
        if (!Config.transparent && !Config.acrylic) {
            // 关掉透明时把残留的 flag 清掉，免得同一个 window 被复用还继续要壁纸
            try {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            } catch (Throwable ignored) {
            }
            return;
        }
        window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
    }

    public static void apply(Activity activity) {
        try {
            Config.refresh(activity);
            applyWindow(activity);
            applyColors(activity);
            addLayoutListener(activity);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: apply theme failed: " + t);
        }
    }

    private static void applyWindow(Activity activity) {
        Window window = activity.getWindow();
        if (!Config.transparent && !Config.acrylic) {
            try {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            } catch (Throwable ignored) {
            }
            return;
        }
        // 配置如果是在 onCreate 之后才读到，这里再补一次窗口格式
        try {
            window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        } catch (Throwable ignored) {
        }
        Drawable current = window.getDecorView().getBackground();
        if (!(current instanceof ColorDrawable)
                || ((ColorDrawable) current).getColor() != Color.TRANSPARENT) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        // 少了这个 flag 就只会透出纯黑，见 prepareWindow 的注释
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Config.acrylic) {
            try {
                window.addFlags(FLAG_BLUR_BEHIND);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    window.setBackgroundBlurRadius(Res.dp(activity, 32));
                }
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: blur not supported: " + t);
            }
        }
    }

    // ------------------------------------------------------------------ 配色

    private static void applyColors(Activity activity) {
        boolean light = Config.light;
        boolean translucent = Config.transparent || Config.acrylic;

        int content = contentColor(light, translucent);
        int header = headerColor(light, translucent);

        setBackgroundColor(activity, "main_content", content);
        setBackgroundColor(activity, "layout_head_list", header);
        setBackgroundColor(activity, "layout_title", header);

        View decor = activity.getWindow().getDecorView();
        int decorColor = translucent ? Color.TRANSPARENT : content;
        if (!(decor.getBackground() instanceof ColorDrawable)
                || ((ColorDrawable) decor.getBackground()).getColor() != decorColor) {
            decor.setBackgroundColor(decorColor);
        }
        recolor(decor, activity);
    }

    private static int contentColor(boolean light, boolean translucent) {
        if (!translucent) {
            return light ? LIGHT_CONTENT : DARK_CONTENT;
        }
        if (Config.acrylic) {
            return light ? ACRYLIC_CONTENT_LIGHT : ACRYLIC_CONTENT_DARK;
        }
        return Color.TRANSPARENT;
    }

    private static int headerColor(boolean light, boolean translucent) {
        if (!translucent) {
            return light ? LIGHT_HEADER : DARK_HEADER;
        }
        if (Config.acrylic) {
            return light ? ACRYLIC_HEADER_LIGHT : ACRYLIC_HEADER_DARK;
        }
        return Color.TRANSPARENT;
    }

    private static void setBackgroundColor(Activity activity, String idName, int color) {
        int id = Res.id(activity, "id", idName);
        if (id == 0) {
            return;
        }
        View view = activity.findViewById(id);
        if (view == null) {
            return;
        }
        Drawable bg = view.getBackground();
        if (bg instanceof ColorDrawable && ((ColorDrawable) bg).getColor() == color) {
            return;
        }
        view.setBackgroundColor(color);
    }

    /** 厂商写死的深色 → 目标色。认不出来的颜色原样返回。 */
    private static int mapColor(int color, boolean light, boolean translucent, float radius) {
        if (color == DARK_CONTENT) {
            return contentColor(light, translucent);
        }
        if (color == DARK_HEADER) {
            return headerColor(light, translucent);
        }
        if (color == DARK_CARD) {
            boolean pill = radius >= 40f;
            if (translucent) {
                if (Config.acrylic) {
                    return light ? ACRYLIC_CONTENT_LIGHT : 0x662A2E36;
                }
                return pill ? 0x33FFFFFF : Color.TRANSPARENT;
            }
            if (light) {
                return pill ? LIGHT_PILL : LIGHT_CARD;
            }
            return DARK_CARD;
        }
        if (light && isDarkOpaque(color)) {
            return LIGHT_CARD;
        }
        // 透明模式下，任何「完全不透明且很暗」的背景一律抹成透明。
        // 上面三条只认厂商写死的那三个色值，接不住别的 App——
        // 系统搜索页（com.android.settings.intelligence）用的是它自己那套深色主题，
        // 颜色对不上，只能靠这条通用规则兜住。
        //
        // 但这条规则是「猜」出来的，不是认出来的：任何深色背景都会被抹掉，
        // 万一某个页面靠深色背景衬托白色内容，就会被误伤成一片空。
        // 所以用「强制重染深色背景」开关兜底，关掉就只处理厂商写死的三个色值。
        // 透明模式下，任何「完全不透明且很暗」的背景都降成 60% 不透明。
        //
        // 早先这里是 return Color.TRANSPARENT，等于把整块卡片抹掉 ——
        // 结果就是 WLAN 页「已保存的网络」那几行：没有底、白字直接压在壁纸上，
        // 而旁边读不出颜色的复合 drawable（MaterialShapeDrawable 一类）还保持深灰，
        // 一眼看过去就像列表只剩一个 WiFi 有卡片。
        //
        // 改成保留原色、只降 alpha：圆角还在、卡片边界还在、壁纸也能透出来，
        // 读得出颜色的和读不出颜色的至少在「有没有底」这件事上一致了。
        if (Config.deepRecolor && translucent && !Config.acrylic && isVeryDarkOpaque(color)) {
            return (color & 0x00FFFFFF) | 0x99000000;
        }
        return color;
    }

    /** 完全不透明 + 很暗（透明模式下要抹成透明的目标）。 */
    private static boolean isVeryDarkOpaque(int color) {
        return Color.alpha(color) == 255 && luminance(color) < 0.25f;
    }

    // ------------------------------------------------------------------ 整棵 View 树

    private static boolean recoloring;

    /** 诊断计数：读不出填充色的背景，最多打 6 条类型日志。 */
    private static int sBgLogged;

    private static void recolor(View view, Context ctx) {
        if (view == null || recoloring) {
            return;
        }
        recoloring = true;
        try {
            recolorInternal(view, ctx, Config.light, Config.transparent || Config.acrylic);
        } finally {
            recoloring = false;
        }
    }

    private static void recolorInternal(View view, Context ctx, boolean light,
            boolean translucent) {
        if (view == null) {
            return;
        }
        String idName = Res.name(ctx, view.getId());

        Drawable bg = view.getBackground();
        int current = drawableColor(bg);
        // 诊断：A14 的卡片很可能不是 ColorDrawable/GradientDrawable，
        // 而是 MaterialShapeDrawable 一类的复合 drawable，读不出填充色就等于没处理。
        // 前 6 个漏网的打印一次类型，够定位了，不刷屏。
        if (current == NO_COLOR && bg != null && sBgLogged < 6) {
            sBgLogged++;
            XposedBridge.log("SettingsEnhance: unhandled bg[" + sBgLogged + "] "
                    + bg.getClass().getName() + " id=" + idName
                    + " light=" + light + " translucent=" + translucent);
        }
        if (current != NO_COLOR) {
            float radius = cornerRadius(bg);
            int target = mapColor(current, light, translucent, radius);
            if (target != current) {
                if (isComposite(bg)) {
                    // MaterialShapeDrawable 换不掉（换掉就丢圆角和描边），只能：
                    // 变淡 → 降 alpha；变色（浅色模式）→ 上 tint。
                    if (Color.alpha(target) < Color.alpha(current)) {
                        applyBgAlpha(view, bg, Color.alpha(target));
                    } else {
                        applyBgTint(bg, target);
                    }
                } else if (bg instanceof GradientDrawable) {
                    // 卡片/胶囊靠 shape 画圆角，setBackgroundColor 会把圆角一起抹掉，
                    // 所以这里重建一个同圆角的 GradientDrawable。
                    GradientDrawable replacement = new GradientDrawable();
                    replacement.setColor(target);
                    if (radius > 0f) {
                        replacement.setCornerRadius(radius);
                    }
                    view.setBackground(replacement);
                } else {
                    view.setBackgroundColor(target);
                }
            } else if (isComposite(bg) && !translucent && !light) {
                // 关掉透明/浅色后把 tint 摘掉，否则上一轮的浅色卡片会一直留着
                applyBgTint(bg, 0);
            }
        }

        if (view instanceof TextView) {
            TextView text = (TextView) view;
            if (light) {
                int color = text.getCurrentTextColor();
                if (isLight(color)) {
                    applyTextColor(text,
                            Color.alpha(color) < 230 ? LIGHT_SUB : LIGHT_TEXT);
                }
            } else {
                applyTextColor(text, 0);
            }
        } else if (view instanceof ImageView) {
            ImageView image = (ImageView) view;
            Drawable drawable = image.getDrawable();
            // 只给矢量图标/箭头着色：应用图标、用户头像是位图，保持原样
            boolean tintable = drawable instanceof android.graphics.drawable.VectorDrawable
                    || "iv_head_title_img".equals(idName)
                    || "iv_inner_back".equals(idName)
                    || idName.contains("arrow");
            if (drawable != null) {
                applyTint(image, light && tintable ? LIGHT_ICON : 0);
            }
        }

        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                // 每个子 View 单独兜住：A14 的设置树比 A12 深得多，中间某一个节点
                // 抛异常（资源 id 解析、自定义 View 的 getBackground）会让整棵树
                // 后半段全部漏染 —— 屏幕上就出现「这一半变了、那一半没变」。
                try {
                    recolorInternal(group.getChildAt(i), ctx, light, translucent);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 只在颜色真的变化时才改文字色，避免反复 invalidate 触发布局死循环。 */
    private static void applyTextColor(TextView view, int color) {
        if (color == 0) {
            Integer original = ORIGINAL_TEXT.remove(view);
            if (original != null) {
                view.setTextColor(original);
            }
            TEXT_COLORED.remove(view);
            return;
        }
        Integer applied = TEXT_COLORED.get(view);
        if (applied != null && applied == color) {
            return;
        }
        if (!ORIGINAL_TEXT.containsKey(view)) {
            ORIGINAL_TEXT.put(view, view.getCurrentTextColor());
        }
        view.setTextColor(color);
        TEXT_COLORED.put(view, color);
    }

    /** 只在颜色真的变化时才 setColorFilter，避免反复重绘。 */
    private static void applyTint(ImageView view, int color) {
        Integer applied = TINTED.get(view);
        if (applied != null && applied == color) {
            return;
        }
        if (color == 0) {
            view.setColorFilter(null);
        } else {
            view.setColorFilter(color);
        }
        TINTED.put(view, color);
    }

    private static void addLayoutListener(final Activity activity) {
        if (LISTENER_ADDED.containsKey(activity)) {
            return;
        }
        LISTENER_ADDED.put(activity, Boolean.TRUE);
        final WeakReference<Activity> ref = new WeakReference<>(activity);
        activity.getWindow().getDecorView().getViewTreeObserver()
                .addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                    private long lastPass;

                    @Override
                    public void onGlobalLayout() {
                        long now = System.currentTimeMillis();
                        if (now - lastPass < 200L) {
                            return;
                        }
                        lastPass = now;
                        Activity a = ref.get();
                        if (a == null) {
                            return;
                        }
                        try {
                            Config.refresh(a);
                            applyColors(a);
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    private static boolean isLight(int color) {
        if (Color.alpha(color) < 40) {
            return false;
        }
        return luminance(color) > 0.62f;
    }

    private static boolean isDarkOpaque(int color) {
        if (Color.alpha(color) < 200) {
            return false;
        }
        return luminance(color) < 0.28f;
    }

    private static float luminance(int color) {
        return (0.2126f * Color.red(color) + 0.7152f * Color.green(color)
                + 0.0722f * Color.blue(color)) / 255f;
    }
}
