/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.zyb.padtoolbox;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;

import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 三键导航栏背景始终透明。
 *
 * <p><b>问题。</b>桌面上底部是透出壁纸的，一旦有小窗（自由窗口）或分屏浮到最前，
 * 底部就变成深色/纯黑。实测像素：桌面 {@code (48,103,125)}，有小窗时 {@code (0,4,13)}。
 *
 * <p><b>为什么只改 {@code transitionTo} 没用。</b>第一版钩的是
 * {@code BarTransitions.transitionTo(int, boolean)}，把 {@code MODE_OPAQUE} 改写成
 * {@code MODE_TRANSPARENT}。但日志显示 mode 一直是 0，背景照画不误 ——
 * 反汇编 {@code BarBackgroundDrawable.draw(Canvas)} 才看清：
 * <b>alpha 是在 draw 里按 {@code mMode} 现算的</b>，{@code transitionTo} 只记了个状态，
 * 真正决定画不画的是 draw 开头那段分支：
 * <pre>
 *   if (mMode == MODE_WARNING)         color = mWarning;
 *   else if (mWarning == 2)            color = mSemiTransparent;
 *   else if (mSemiTransparent == 1)    color = mSemiTransparent;
 *   else if (mSemiTransparent == 0
 *         || mSemiTransparent == 6)    color = mOpaque;
 *   else                               color = mTransparent;
 *   ... 最后 if (Color.alpha(mColor) &gt; 0) canvas.drawRect(...)
 * </pre>
 *
 * <p><b>另一个诱因。</b>{@code NavigationBarTransitions} 还有
 * {@code mAutoDim}、{@code mWallpaperVisible}、{@code mAllowAutoDimWallpaperNotVisible}
 * 三个字段 —— 「壁纸不可见时自动把导航栏调暗」。小窗浮起时壁纸被系统撤下
 * （{@code mWallpaperTarget=null}），这条逻辑就把背景压成深色。
 * 所以只要壁纸不可见，导航栏就一定会自己上色，光改 mode 是治不住的。
 *
 * <p><b>做法。</b>不再纠正 mode，而是<b>直接不让它画</b>：
 * <ol>
 *   <li>钩 {@code BarTransitions} 的所有构造函数，构造完成后判断
 *       {@code thisObject} 的实际类名是不是 {@code NavigationBarTransitions}；
 *       是就把它的 {@code mBarBackground} 对象和 {@code mView} 的 Context 记进
 *       {@link #sNavBg}。状态栏那个 {@code PhoneStatusBarTransitions} 不登记，不受影响。</li>
 *   <li>钩 {@code BarBackgroundDrawable.draw(Canvas)}，命中登记表就把结果置空，
 *       整个背景层不画，露出后面的桌面/壁纸/应用内容。</li>
 * </ol>
 *
 * <p><b>为什么用 {@link WeakHashMap}。</b>SystemUI 里导航栏会随配置变更重建，
 * 旧的 {@code BarBackgroundDrawable} 必须能被回收，否则每次旋转/改分辨率都漏一个。
 * 对象没重写 {@code equals}/{@code hashCode}，正好按 identity 比较，符合需求。
 *
 * <p><b>副作用。</b>背景完全不画之后，全屏应用如果没把内容延伸到导航栏下面
 * （window 只到 appBounds），导航栏区域就会露出屏幕底色。这是「透明」的必然结果，
 * 不是钩子的问题 —— 要补背景得另外在导航栏位置画壁纸。
 */
final class NavBarTransparentHook {

    /** {@code BarTransitions} 基类，状态栏和导航栏共用。 */
    private static final String CLS_BAR =
            "com.android.systemui.statusbar.phone.BarTransitions";

    /** 真正画背景的那层 Drawable，是 {@code BarTransitions} 的内部类。 */
    private static final String CLS_BG =
            "com.android.systemui.statusbar.phone.BarTransitions$BarBackgroundDrawable";

    /** 只认这个子类，状态栏那个 {@code PhoneStatusBarTransitions} 不动。 */
    private static final String CLS_NAV =
            "com.android.systemui.navigationbar.NavigationBarTransitions";

    /** 镜像键，跟 {@link Config#KEY_NAVBAR_TRANSPARENT} 对应。 */
    private static final String SYS_KEY = "se_navbar_transparent";

    /**
     * 导航栏的背景对象 → 它的 Context。
     *
     * <p>用对象本身当 key：{@code BarBackgroundDrawable} 没重写 equals/hashCode，
     * 走的就是 identity 语义，正是我们要的。value 存 Context 是为了在 draw 里
     * 能读到开关状态（{@code BarBackgroundDrawable} 自己不带 Context）。
     */
    private static final WeakHashMap<Object, Context> sNavBg = new WeakHashMap<>();

    /**
     * 导航栏那个 {@code NavigationBarTransitions} 实例（全系统只有一条，单例）。
     *
     * <p>为什么需要它：{@code BarBackgroundDrawable} 自己不持有 View/Context，
     * 而构造和 {@code init()} 的时候 {@code mView} 都还是 null（真机日志验证过，
     * 两次都拿到 {@code ctx=false}）。所以这里把宿主实例存下来，
     * 等 {@code draw} 真正发生时再去读 {@code mView} —— 那时候一定已经挂好了。
     */
    private static volatile Object sNavTransitions;

    /** 日志别刷屏：前几次把拦截打出来，确认钩子确实生效了就安静。 */
    private static int sLogLeft = 6;

    private NavBarTransparentHook() {
    }

    static void install(ClassLoader cl) {
        Class<?> bar = XposedHelpers.findClassIfExists(CLS_BAR, cl);
        if (bar == null) {
            XposedBridge.log("SettingsEnhance: navbar transparent: BarTransitions not found");
            return;
        }
        Class<?> bg = XposedHelpers.findClassIfExists(CLS_BG, cl);
        if (bg == null) {
            XposedBridge.log("SettingsEnhance: navbar transparent: BarBackgroundDrawable not found");
            return;
        }

        hookConstructor(bar);
        // init() 是 NavigationBarTransitions 自己声明的，基类 BarTransitions 没有。
        // 挂到基类上会抛 NoSuchMethodError: BarTransitions#init（真机已验证）。
        Class<?> nav = XposedHelpers.findClassIfExists(CLS_NAV, cl);
        if (nav != null) {
            hookInit(nav);
        }
        hookDraw(bg);
    }

    /**
     * 在 {@code init()} 之后再登记一次。
     *
     * <p>构造函数里 {@code mView} 还没赋值，{@link #contextOf} 只能拿到 null，
     * 结果就是 {@code draw} 里读不到开关，只能按「默认透明」跑 —— 开关等于失效。
     * {@code BarTransitions.init()} 是在 {@code mView} 挂好之后调的，
     * 这里补一次登记，把 Context 填上。
     *
     * <p>用 {@code hookAllMethods} 而不是写死签名：基类的 {@code init} 可能带参
     * （tag、mode 之类），不同 ROM 版本还不一样，写死容易装不上。
     */
    private static void hookInit(Class<?> bar) {
        try {
            XposedBridge.hookAllMethods(bar, "init", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        if (self == null || !CLS_NAV.equals(self.getClass().getName())) {
                            return;
                        }
                        Object background = XposedHelpers.getObjectField(self, "mBarBackground");
                        Context ctx = contextOf(self);
                        if (background == null || ctx == null) {
                            return;   // 还是拿不到，保留构造时那条记录
                        }
                        synchronized (sNavBg) {
                            sNavBg.put(background, ctx);
                        }
                        XposedBridge.log("SettingsEnhance: navbar bg re-registered");
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: navbar bg re-register: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: navbar init hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: navbar init hook failed: " + t);
        }
    }

    /**
     * 构造完成后登记导航栏的背景对象。
     *
     * <p>用 {@code hookAllConstructors} 而不是 {@code findAndHookMethod}：
     * 这个 ROM 的 {@code BarTransitions} 可能有几个不同签名的构造函数
     * （带/不带 tag、带/不带 mode），写死签名一旦对不上就整个钩子装不上。
     */
    private static void hookConstructor(Class<?> bar) {
        try {
            XposedBridge.hookAllConstructors(bar, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        if (self == null) {
                            return;
                        }
                        if (!CLS_NAV.equals(self.getClass().getName())) {
                            return;   // 状态栏那条，不登记
                        }
                        Object background = XposedHelpers.getObjectField(self, "mBarBackground");
                        if (background == null) {
                            return;
                        }
                        sNavTransitions = self;   // draw 时从这里实时读 mView
                        Context ctx = contextOf(self);
                        synchronized (sNavBg) {
                            sNavBg.put(background, ctx);
                        }
                        XposedBridge.log("SettingsEnhance: navbar bg registered (ctx="
                                + (ctx != null) + ")");
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: navbar bg register: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: navbar ctor hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: navbar ctor hook failed: " + t);
        }
    }

    /** 导航栏画背景时直接跳过，整层不画。 */
    private static void hookDraw(Class<?> bg) {
        try {
            XposedHelpers.findAndHookMethod(bg, "draw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!isRegistered(param.thisObject)) {
                            return;   // 不是导航栏那层（状态栏或没登记），放行
                        }
                        // 实时从宿主拿 Context：构造和 init 时 mView 都还是 null，
                        // 只有到 draw 这一步它才一定挂好了
                        Object nt = sNavTransitions;
                        Context ctx = nt != null ? contextOf(nt) : null;
                        if (ctx == null) {
                            synchronized (sNavBg) {
                                ctx = sNavBg.get(param.thisObject);
                            }
                        }
                        if (ctx != null && !Config.sysBool(ctx, SYS_KEY, true)) {
                            return;   // 开关关了，交还原逻辑
                        }
                        param.setResult(null);   // 不画背景
                        if (sLogLeft > 0) {
                            sLogLeft--;
                            XposedBridge.log("SettingsEnhance: navbar bg draw skipped");
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: navbar draw skip: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: navbar draw hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: navbar draw hook failed: " + t);
        }
    }

    /**
     * 登记表里有这个对象吗。
     *
     * <p>单独写一个是因为 {@link #sNavBg} 的 value 可能是 {@code null}
     * （构造时拿不到 Context），那种情况 {@code get()} 返回 null 但对象确实在表里，
     * 不能当成「没登记」。
     */
    private static boolean isRegistered(Object background) {
        if (background == null) {
            return false;
        }
        synchronized (sNavBg) {
            return sNavBg.containsKey(background);
        }
    }

    /** {@code BarTransitions.mView} 是它挂着的那个 View，从它拿 Context 最稳。 */
    private static Context contextOf(Object barTransitions) {
        try {
            Object v = XposedHelpers.getObjectField(barTransitions, "mView");
            if (v instanceof View) {
                return ((View) v).getContext();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
