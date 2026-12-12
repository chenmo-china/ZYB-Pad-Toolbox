/* SPDX-License-Identifier: GPL-3.0-or-later */
package de.robv.android.xposed;

import java.lang.reflect.Member;

import io.github.libxposed.api.XposedInterface;

/**
 * 老 API 的日志 / 挂钩入口 —— <b>本工程自实现，底层转给 libxposed</b>。
 *
 * <p>它现在只做两件事：
 * <ol>
 *   <li>持有当前进程里的 {@link XposedInterface}（由 {@code HookEntry} 在
 *       {@code onModuleLoaded} 里灌进来），供 {@link XposedHelpers} 调 {@code hook()}。</li>
 *   <li>把 {@code log} 转成 libxposed 的日志；万一还没初始化就退回
 *       {@code android.util.Log}，保证早期日志不丢。</li>
 * </ol>
 *
 * <p>之所以不直接把调用点改成 {@code module.log(...)}：模块里有 200 多处
 * {@code XposedBridge.log}，而且散落在静态方法里 —— 那些地方根本拿不到 module 实例。
 * 用一个静态持有者是最小改动。
 */
public final class XposedBridge {

    /** libxposed 的 Android 日志优先级常量，和 android.util.Log.INFO 同值。 */
    private static final int PRIORITY_INFO = 4;

    private static final int PRIORITY_ERROR = 6;

    private static final String TAG = "SettingsEnhance";

    private static volatile XposedInterface sModule;

    private XposedBridge() {
    }

    /** 由模块入口注入。允许重复调用（热重载时会换新实例）。 */
    public static void setModule(XposedInterface module) {
        sModule = module;
    }

    public static XposedInterface module() {
        return sModule;
    }

    public static void log(String text) {
        XposedInterface m = sModule;
        if (m != null) {
            try {
                m.log(PRIORITY_INFO, TAG, text);
                return;
            } catch (Throwable ignored) {
                // 掉到下面的 Log 兜底
            }
        }
        try {
            android.util.Log.i(TAG, text);
        } catch (Throwable ignored) {
            // 连 Log 都用不了，只能放弃
        }
    }

    public static void log(Throwable t) {
        if (t == null) {
            return;
        }
        XposedInterface m = sModule;
        if (m != null) {
            try {
                m.log(PRIORITY_ERROR, TAG, "thrown: " + t, t);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            android.util.Log.e(TAG, "thrown: " + t, t);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------- 挂钩转发

    public static XC_MethodHook.Unhook hookAllMethods(Class<?> hookClass, String methodName,
            XC_MethodHook callback) {
        return XposedHelpers.hookAllMethodsInternal(hookClass, methodName, callback);
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        return XposedHelpers.hookMethodInternal(hookMethod, callback);
    }

    public static java.util.Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> hookClass,
            XC_MethodHook callback) {
        return XposedHelpers.hookAllConstructorsInternal(hookClass, callback);
    }

    /**
     * 绕过钩子直接调原方法。
     *
     * <p>libxposed 的 Invoker 才有这个能力，这里用最朴素的反射实现 —— 够用，
     * 而且不依赖框架版本。代价是「会重新进入钩子链」，但本模块目前没有这种用法。
     */
    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args)
            throws Throwable {
        return XposedHelpers.invokeMember(method, thisObject, args);
    }
}
