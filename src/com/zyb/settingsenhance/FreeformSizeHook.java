/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.zyb.settingsenhance;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;

import java.util.List;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 让浮动窗口按配置的宽高打开。
 *
 * <p><b>走过的弯路（别再试）。</b>一开始在发起方进程里给
 * {@code ActivityOptions} 补 {@code setLaunchBounds()}，日志证明值算对了
 * （{@code Rect(544, 380 - 1632, 1140)}，50% 居中），但窗口照样是全屏。
 * 原因是「多任务 → 长按 → 小窗」走的是
 * {@code ActivityTaskManagerService.startActivityFromRecents}：
 * 目标任务**已经存在**，系统只是把它 reparent 成 freeform 再摆上来，
 * {@code ActivityOptions} 里的 launch bounds 对这种「复活已有任务」的路径根本没人读。
 *
 * <p><b>Arashi 1.5.1 的做法</b>印证了这一点：它的 {@code FreeformHooks} 装在
 * <b>system_server</b> 里，钩的正是 {@code startActivityFromRecents}，
 * 而且只做「把 windowing mode 掰回 freeform」，不碰尺寸 —— 因为它也拿不到有效的 bounds。
 *
 * <p><b>本类的做法。</b>不进 system_server，而是在桌面进程里「事后 resize」。
 * 桌面（{@code com.android.launcher3}，作业帮 zplauncher）跑在
 * {@code android.uid.system} 下，实测
 * {@code android.permission.MANAGE_ACTIVITY_TASKS: granted=true}，
 * 也就是说它能直接调 {@code ActivityTaskManager.resizeTask()}，
 * 不需要 root、不需要广播、不用碰系统框架进程。多任务界面本身就在这个进程里，
 * 用户点「小窗」的那一刻我们正好在场。
 *
 * <p>时序：{@code setLaunchWindowingMode(FREEFORM)} 返回时窗口还没建好，
 * 所以隔几百毫秒再查一次栈顶任务，确认它真的是 freeform 且尺寸不对，才动手改。
 */
final class FreeformSizeHook {

    /** {@code WindowConfiguration.WINDOWING_MODE_FREEFORM}。 */
    private static final int WINDOWING_MODE_FREEFORM = 5;

    /** {@code ActivityTaskManager.RESIZE_MODE_FORCED}。 */
    private static final int RESIZE_MODE_FORCED = 2;

    /** 自定义尺寸的下限，太小了没法用（也防止配置写坏成 0）。 */
    private static final int MIN_PERCENT = 20;

    /** 窗口建好需要一点时间，分几次看，第一次成功就不再管。 */
    private static final long[] ENFORCE_DELAYS = {300L, 700L, 1300L, 2000L};

    /** 只有桌面进程能 resize，SystemUI 那边装这个类时置 false。 */
    private static boolean sCanResize;

    private FreeformSizeHook() {
    }

    static void install(ClassLoader cl, boolean canResize) {
        sCanResize = canResize;
        Class<?> opts = XposedHelpers.findClassIfExists("android.app.ActivityOptions", cl);
        if (opts == null) {
            XposedBridge.log("SettingsEnhance: ActivityOptions not found, skip freeform size");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(opts, "setLaunchWindowingMode", int.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(XC_MethodHook.MethodHookParam param) {
                            int mode = (Integer) param.args[0];
                            if (mode != WINDOWING_MODE_FREEFORM) {
                                return;
                            }
                            // 新建任务时 launch bounds 还是有人读的，顺手补上；
                            // 复活已有任务时它会被忽略，真正的兜底是下面的 resize。
                            applyBounds(param.thisObject);
                            if (sCanResize) {
                                scheduleEnforce();
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: freeform size hook installed (resize="
                    + canResize + ")");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: freeform size hook failed: " + t);
        }
        // 有的发起方在 setLaunchWindowingMode 之后还会再调一次 setLaunchBounds
        // （实测作业帮的「小窗」就是拿全屏 bounds 覆盖）。这里把「全屏大小」换掉，
        // 用户自己拖出来的尺寸则原样放过。
        try {
            XposedHelpers.findAndHookMethod(opts, "setLaunchBounds", Rect.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(XC_MethodHook.MethodHookParam param) {
                            Rect r = (Rect) param.args[0];
                            if (r == null || r.isEmpty() || isFullDisplay(r)) {
                                Rect mine = desiredBounds();
                                if (mine != null) {
                                    param.args[0] = mine;
                                }
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: setLaunchBounds hook failed: " + t);
        }
    }

    // ---------------------------------------------------------------- resize

    private static void scheduleEnforce() {
        try {
            Handler h = new Handler(Looper.getMainLooper());
            for (final long delay : ENFORCE_DELAYS) {
                h.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        enforceOnce(delay);
                    }
                }, delay);
            }
        } catch (Throwable t) {
            SafeHook.log("freeform schedule: " + t);
        }
    }

    /** 看一眼栈顶任务，是浮动窗口且尺寸不对就改。 */
    private static void enforceOnce(long delay) {
        try {
            Rect want = desiredBounds();
            if (want == null) {
                return;   // 没开自定义尺寸
            }
            Object task = topTask();
            if (task == null) {
                return;
            }
            int id = XposedHelpers.getIntField(task, "taskId");
            // Configuration.windowConfiguration 是 @hide，编译期没有符号，只能反射
            Object cfg = XposedHelpers.getObjectField(task, "configuration");
            if (cfg == null) {
                return;
            }
            Object winCfg = XposedHelpers.getObjectField(cfg, "windowConfiguration");
            if (winCfg == null) {
                return;
            }
            int mode = (Integer) XposedHelpers.callMethod(winCfg, "getWindowingMode");
            if (mode != WINDOWING_MODE_FREEFORM) {
                return;   // 不是浮动窗口，别乱动
            }
            Rect now = (Rect) XposedHelpers.callMethod(winCfg, "getBounds");
            if (now != null && now.equals(want)) {
                return;   // 已经是目标尺寸
            }
            boolean ok = resizeTask(id, want);
            XposedBridge.log("SettingsEnhance: freeform resize #" + id + " " + now
                    + " -> " + want + " @" + delay + "ms ok=" + ok);
        } catch (Throwable t) {
            SafeHook.log("freeform enforce: " + t);
        }
    }

    /** 栈顶任务（{@code ActivityTaskManager.getTasks(1)}）。 */
    private static Object topTask() {
        try {
            Class<?> atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", null);
            Object atm = XposedHelpers.callStaticMethod(atmClass, "getService");
            Object result = null;
            // Android 12 起签名加过 displayId，几套都试一遍
            String[][] variants = {
                    {"int", "boolean", "boolean", "int"},
                    {"int", "boolean", "boolean"},
                    {"int"},
            };
            for (String[] sig : variants) {
                try {
                    Object r = callBySignature(atm, "getTasks", sig);
                    if (r instanceof List && !((List<?>) r).isEmpty()) {
                        result = r;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!(result instanceof List)) {
                return null;
            }
            List<?> list = (List<?>) result;
            return list.isEmpty() ? null : list.get(0);
        } catch (Throwable t) {
            SafeHook.log("freeform topTask: " + t);
            return null;
        }
    }

    private static Object callBySignature(Object target, String name, String[] sig)
            throws Exception {
        Class<?>[] types = new Class<?>[sig.length];
        Object[] args = new Object[sig.length];
        for (int i = 0; i < sig.length; i++) {
            switch (sig[i]) {
                case "int":
                    types[i] = int.class;
                    args[i] = (i == 0) ? 1 : 0;   // maxNum=1，displayId=0
                    break;
                case "boolean":
                    types[i] = boolean.class;
                    args[i] = Boolean.FALSE;
                    break;
                default:
                    types[i] = null;
            }
        }
        java.lang.reflect.Method m = target.getClass().getMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static boolean resizeTask(int taskId, Rect bounds) {
        try {
            Class<?> atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", null);
            Object atm = XposedHelpers.callStaticMethod(atmClass, "getService");
            Object r = XposedHelpers.callMethod(atm, "resizeTask", taskId, bounds,
                    RESIZE_MODE_FORCED);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) {
            SafeHook.log("freeform resizeTask: " + t);
            return false;
        }
    }

    // ---------------------------------------------------------------- bounds

    /** 这个矩形是不是整块屏幕（说明发起方只是随手传了个全屏）。 */
    private static boolean isFullDisplay(Rect r) {
        DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
        int sw = dm.widthPixels;
        int sh = dm.heightPixels;
        return r.width() >= sw - 8 && r.height() >= sh - 8;
    }

    /** 按当前配置算目标 bounds；没开自定义就返回 null。 */
    private static Rect desiredBounds() {
        try {
            Context ctx = (Context) AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return null;
            }
            if (!Config.sysBool(ctx, "se_freeform_custom", false)) {
                return null;
            }
            int wPct = Config.sysInt(ctx, "se_freeform_w", 70);
            int hPct = Config.sysInt(ctx, "se_freeform_h", 70);
            return computeBounds(wPct, hPct);
        } catch (Throwable t) {
            SafeHook.log("freeform desired: " + t);
            return null;
        }
    }

    /**
     * 给这个 ActivityOptions 补上居中、按比例算出来的 bounds。
     *
     * <p>配置每次现读 {@code Settings.System}，不依赖 {@link Config} 的静态缓存 ——
     * 桌面/系统界面进程可能比设置页活得久，缓存不会自动更新。
     */
    private static void applyBounds(Object options) {
        try {
            Context ctx = (Context) AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return;
            }
            if (!Config.sysBool(ctx, "se_freeform_custom", false)) {
                return;   // 用系统默认大小
            }
            Object cur = XposedHelpers.callMethod(options, "getLaunchBounds");
            if (cur instanceof Rect && !((Rect) cur).isEmpty()) {
                return;   // 发起方自己带了尺寸，让给它
            }
            Rect r = computeBounds(
                    Config.sysInt(ctx, "se_freeform_w", 70),
                    Config.sysInt(ctx, "se_freeform_h", 70));
            if (r == null) {
                return;
            }
            XposedHelpers.callMethod(options, "setLaunchBounds", r);
        } catch (Throwable t) {
            SafeHook.log("freeform bounds: " + t);
        }
    }

    /** 按屏幕百分比算一个居中的矩形。 */
    private static Rect computeBounds(int wPct, int hPct) {
        try {
            DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
            int sw = dm.widthPixels;
            int sh = dm.heightPixels;
            if (sw <= 0 || sh <= 0) {
                return null;
            }
            int w = sw * clamp(wPct) / 100;
            int h = sh * clamp(hPct) / 100;
            int left = (sw - w) / 2;
            int top = (sh - h) / 2;
            return new Rect(left, top, left + w, top + h);
        } catch (Throwable t) {
            SafeHook.log("freeform compute: " + t);
            return null;
        }
    }

    private static int clamp(int pct) {
        if (pct < MIN_PERCENT) {
            return MIN_PERCENT;
        }
        return Math.min(pct, 100);
    }
}
