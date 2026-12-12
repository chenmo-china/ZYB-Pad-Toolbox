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
import android.os.Bundle;
import android.widget.Toast;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 生物识别入口的硬件守卫。
 *
 * <p>这台学习机（ZPD1201）没有任何生物识别硬件——`pm list features` 里既没有
 * `android.hardware.fingerprint` 也没有 `android.hardware.face`，所以
 * `Utils.getFingerprintManagerOrNull()` / `getFaceManagerOrNull()` 都返回 null。
 * 而 AOSP 这两个页面完全没做判空，实测两处：
 *
 * <pre>
 *   FingerprintSettings.java:298  onCreate
 *     mSensorProperties = mFingerprintManager.getSensorPropertiesInternal();   // NPE
 *
 *   FingerprintSettings.java:636  onDestroy
 *     mFingerprintManager.revokeChallenge(...)                                 // NPE
 * </pre>
 *
 * <p>onCreate 那次的 NPE 发生在 `SettingsActivity.onCreate()` 的
 * `switchToFragment()` 里，属于「Activity 启动阶段」异常，Activity 起不来；
 * 加上本模块的进程级兜底会吞掉异常，于是从「闪退」进一步变成「卡死 + ANR」。
 *
 * <p>面容那边 `FaceSettings.createPreferenceControllers()` 在
 * `isFaceHardwareDetected()` 为 false 时直接返回 null，页面随即 finish，
 * 表现是「一闪就没了」。
 *
 * <p>两种都不是模块造成的，但模块可以把它变成一句明确的提示：
 * 检测到没有硬件就弹 Toast 并正常退出，而不是崩溃 / 莫名消失。
 *
 * <p>注意实现细节：不能直接 `SafeHook.setResult(param, null)` 跳过 onCreate。
 * androidx 的 `Fragment.performCreate()` 会检查 `mCalled`，发现没调
 * `super.onCreate()` 就抛 `SuperNotCalledException`——换个地方崩而已。
 * 所以必须「跑一遍原方法、在空指针处吞掉异常」，super 调用就已经完成了。
 */
public final class BiometricHook {

    private static final String CLS_FP_FRAGMENT =
            "com.android.settings.biometrics.fingerprint.FingerprintSettings$FingerprintSettingsFragment";
    private static final String CLS_FACE = "com.android.settings.biometrics.face.FaceSettings";
    private static final String CLS_UTILS = "com.android.settings.Utils";

    private BiometricHook() {
    }

    public static void install(ClassLoader cl) {
        guard(cl, CLS_FP_FRAGMENT, "getFingerprintManagerOrNull", "本机没有指纹硬件");
        guard(cl, CLS_FACE, "getFaceManagerOrNull", "本机没有面容硬件");
    }

    /**
     * 给一个 Fragment 的 onCreate / onDestroy 都挂上守卫。
     * 有硬件时原样放行，一个字节都不改。
     */
    private static void guard(ClassLoader cl, String className, String utilsMethod,
                              String message) {
        Class<?> cls = XposedHelpers.findClassIfExists(className, cl);
        if (cls == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "onCreate", Bundle.class, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    Object fragment = param.thisObject;
                    if (hasManager(fragment, utilsMethod)) {
                        return;
                    }
                    SafeHook.setResult(param, null);
                    runOriginal(fragment, "onCreate", new Class<?>[]{Bundle.class},
                            new Object[]{param.args[0]});
                    bail(fragment, message);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: guard onCreate of " + className + " failed: " + t);
        }
        // 有些子类只覆写 onCreate 不覆写 onDestroy（比如 FaceSettings）。
        // 那种情况下 NPE 根本不会发生，没有 guard 的必要；而且现在 hook 是
        // 「只认声明类」的严格语义，硬挂会抛 NoSuchMethodError。先探再挂。
        if (XposedHelpers.findMethodExactIfExists(cls, "onDestroy") != null) {
            try {
                XposedHelpers.findAndHookMethod(cls, "onDestroy", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        Object fragment = param.thisObject;
                        if (hasManager(fragment, utilsMethod)) {
                            return;
                        }
                        // 页面退出时还会再空指针一次（revokeChallenge），这里同样吞掉
                        SafeHook.setResult(param, null);
                        runOriginal(fragment, "onDestroy", new Class<?>[0], new Object[0]);
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: guard onDestroy of " + className
                        + " failed: " + t);
            }
        }
    }

    /**
     * 手动执行一遍原方法，把里面的空指针吞掉。
     * super.xxx() 在 NPE 之前就执行完了，所以 Fragment 的 mCalled 标记是正常的。
     */
    private static void runOriginal(Object fragment, String name, Class<?>[] types,
                                    Object[] args) {
        java.lang.reflect.Method method = findMethod(fragment.getClass(), name, types);
        if (method == null) {
            return;
        }
        try {
            XposedBridge.invokeOriginalMethod(method, fragment, args);
            XposedBridge.log("SettingsEnhance: " + name + " ran fully for "
                    + fragment.getClass().getSimpleName());
        } catch (Throwable inner) {
            XposedBridge.log("SettingsEnhance: swallowed "
                    + inner.getClass().getSimpleName() + " in "
                    + fragment.getClass().getSimpleName() + "." + name);
        }
    }

    /** 沿继承链找指定签名的方法，找不到返回 null。 */
    private static java.lang.reflect.Method findMethod(Class<?> cls, String name,
                                                       Class<?>... types) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, types);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    /**
     * 反射调 `Utils.getXxxManagerOrNull(Activity)`，非 null 说明有硬件。
     * 任何一步失败都返回 true（放行），宁可保持原行为也不要误伤有硬件的机器。
     */
    private static boolean hasManager(Object fragment, String utilsMethod) {
        try {
            Object actObj = XposedHelpers.callMethod(fragment, "getActivity");
            if (!(actObj instanceof Activity)) {
                return true;
            }
            Activity act = (Activity) actObj;
            Class<?> utils = XposedHelpers.findClassIfExists(CLS_UTILS, act.getClassLoader());
            if (utils == null) {
                return true;
            }
            return XposedHelpers.callStaticMethod(utils, utilsMethod, act) != null;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 弹提示并结束当前 Activity，避免留下半初始化的页面。 */
    private static void bail(Object fragment, String message) {
        try {
            Object actObj = XposedHelpers.callMethod(fragment, "getActivity");
            if (actObj instanceof Activity) {
                Activity act = (Activity) actObj;
                Toast.makeText((Context) act, message, Toast.LENGTH_LONG).show();
                act.finish();
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: bail failed: " + t);
        }
        XposedBridge.log("SettingsEnhance: " + message + " -> finished "
                + fragment.getClass().getSimpleName());
    }
}
