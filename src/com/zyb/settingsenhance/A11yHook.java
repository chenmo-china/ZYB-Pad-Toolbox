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

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 修复「无障碍 → 点某个应用 → 打开开关 → 闪退」。
 *
 * <p>崩溃点在 `ToggleAccessibilityServicePreferenceFragment.onProcessArguments()`，字节码长这样：
 *
 * <pre>
 * 004d: mComponentName = args.getParcelable("component_name")
 * 007a: invoke-virtual getAccessibilityServiceInfo()      // 查不到就返回 null
 * 007e: invoke-virtual AccessibilityServiceInfo.getResolveInfo()   // ← NPE
 * 0086: ResolveInfo.loadLabel(pm) -> mPackageName
 * </pre>
 *
 * <p>`getAccessibilityServiceInfo()` 是在
 * `AccessibilityManager.getInstalledAccessibilityServiceList()` 里按包名+类名找的，
 * 找不到（服务被卸载、服务自身崩溃、被系统停用）就返回 null，AOSP 原版这里是有空值保护的
 * （Log + finish），厂商裁剪时把保护删了。
 *
 * <p><b>不要用 `setResult(null)` 跳过整个方法</b>——那会让 `mPackageName` / `mSettingsTitle` /
 * `mImageUri` 全是 null，页面看起来是开了，但 `onResume()` 里
 * `updateSwitchBarToggleSwitch()` 再查一次还是 NPE，等于把崩溃点挪了个位置（之前就是这个坑）。
 *
 * <p>正确做法：hook `getAccessibilityServiceInfo()`，查不到时用 PackageManager 现造一个
 * 带 `ResolveInfo` 的 `AccessibilityServiceInfo` 顶上。这样原方法能完整跑完，
 * 页面正常显示，开关也能用。
 */
public final class A11yHook {

    private static final String CLS_TOGGLE =
            "com.android.settings.accessibility.ToggleAccessibilityServicePreferenceFragment";

    private A11yHook() {
    }

    public static void install(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(CLS_TOGGLE, cl);
            hookInfoLookup(cls);
            hookToggleLoop(cls);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: a11y hook failed: " + t);
        }
    }

    /**
     * 防「卡死」：无障碍开关是一个经典的回环——
     *
     * <pre>
     * 拨开关 → onPreferenceToggled → 写 Settings.Secure
     *        → 本页注册的 SettingsContentObserver 收到变更
     *        → updateSwitchBarToggleSwitch → mSwitchBar.setChecked(...)
     *        → OnCheckedChangeListener → onPreferenceToggled → 再写一次 ...
     * </pre>
     *
     * AOSP 靠 `mSkipServiceSettingsUpdate` 之类标志位打断，厂商裁剪后标志位不生效，
     * 就变成同步死循环：主线程占满 → ANR（用户感知是「卡死」）→ 被系统杀掉。
     * 这种卡死不是异常，`dispatchUncaughtException` 抓不到，所以看不到 Toast。
     *
     * <p>这里用「300ms 内只允许一次」的节流打断回环：同步死循环跑在主线程上，
     * 后续调用全部落在 300ms 窗口内被挡掉，环就断了。
     */
    private static void hookToggleLoop(Class<?> cls) {
        try {
            XposedHelpers.findAndHookMethod(cls, "onPreferenceToggled",
                    String.class, boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            long now = android.os.SystemClock.elapsedRealtime();
                            if (now - sLastToggleAt < 300) {
                                sBlocked++;
                                SafeHook.setResult(param, null);
                                return;
                            }
                            if (sBlocked > 0) {
                                XposedBridge.log("SettingsEnhance: a11y toggle loop broken after "
                                        + sBlocked + " blocked calls");
                                sBlocked = 0;
                            }
                            sLastToggleAt = now;
                            XposedBridge.log("SettingsEnhance: a11y toggle "
                                    + param.args[0] + " -> " + param.args[1]);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: a11y toggle hook failed: " + t);
        }
    }

    private static long sLastToggleAt;
    private static int sBlocked;

    private static void hookInfoLookup(Class<?> cls) {
        try {
            // 让服务信息查询永不为 null，原方法就能完整跑完
            XposedHelpers.findAndHookMethod(cls, "getAccessibilityServiceInfo",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (param.getResult() != null) {
                                return;
                            }
                            try {
                                Object info = synthesize(param.thisObject);
                                if (info != null) {
                                    SafeHook.setResult(param, info);
                                    XposedBridge.log("SettingsEnhance: a11y info synthesized for "
                                            + XposedHelpers.getObjectField(param.thisObject,
                                            "mComponentName"));
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: a11y synthesize failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: a11y info hook failed: " + t);
        }
    }

    /**
     * 用 PackageManager 现造一个 AccessibilityServiceInfo。
     *
     * <p>`ResolveInfo.loadLabel(pm)` 需要 `serviceInfo.applicationInfo` 非空，
     * `PackageManager.getServiceInfo()` 返回的 ServiceInfo 是带 applicationInfo 的，够用。
     */
    private static Object synthesize(Object fragment) {
        try {
            Object raw = XposedHelpers.getObjectField(fragment, "mComponentName");
            if (!(raw instanceof ComponentName)) {
                return null;
            }
            ComponentName component = (ComponentName) raw;
            Object pmObj = XposedHelpers.callMethod(fragment, "getPackageManager");
            if (!(pmObj instanceof PackageManager)) {
                return null;
            }
            ServiceInfo serviceInfo = ((PackageManager) pmObj).getServiceInfo(component, 0);
            if (serviceInfo == null) {
                return null;
            }
            ResolveInfo resolveInfo = new ResolveInfo();
            resolveInfo.serviceInfo = serviceInfo;

            Object info = XposedHelpers.newInstance(AccessibilityServiceInfo.class);
            XposedHelpers.callMethod(info, "setResolveInfo", resolveInfo);
            return info;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: build a11y info failed: " + t);
            return null;
        }
    }
}
