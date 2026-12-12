package com.zyb.settingsenhance.qs;

import de.robv.android.xposed.XposedBridge;

/* loaded from: classes.dex */
public final class XLog {
    public static final String TAG = "QS工坊";

    /**
     * 详细日志开关。
     *
     * <p>模块已经正式发布，正常使用时不应该往 logcat 里写流水账 ——
     * 下拉一次面板就打五六条「压制原生翻页控件」，翻一页打一条「滑动翻页 dx=」，
     * 很快就把缓冲区填满，真出问题时的异常反而被挤掉。
     *
     * <p>所以详细日志统一走 {@link #d(String)}，默认关。
     * 排查时用 {@code adb shell settings put system se_qs_debug 1} 打开。
     */
    private static volatile boolean sDebug;

    private XLog() {
    }

    public static void setDebug(boolean on) {
        sDebug = on;
    }

    public static boolean debugEnabled() {
        return sDebug;
    }

    public static void i(String str) {
        try {
            XposedBridge.log("[QS工坊] " + str);
        } catch (Throwable unused) {
        }
    }

    /** 详细日志：只在 se_qs_debug=1 时输出。 */
    public static void d(String str) {
        if (!sDebug) {
            return;
        }
        i(str);
    }

    public static void e(String str) {
        try {
            XposedBridge.log("[QS工坊] ERROR: " + str);
        } catch (Throwable unused) {
        }
    }

    public static void e(String str, Throwable th) {
        try {
            XposedBridge.log("[QS工坊] ERROR: " + str);
            XposedBridge.log(th);
        } catch (Throwable unused) {
        }
    }
}
