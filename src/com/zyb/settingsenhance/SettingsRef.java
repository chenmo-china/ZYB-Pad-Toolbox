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

import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 设置 APK 两版之间的类名差异，运行时自动对齐。
 *
 * <p>这台机器上的「设置」有两个版本：
 * <ul>
 *   <li><b>4.0</b>（Android 12，compileSdk 31）——作业帮定制层散落在
 *       {@code com.android.settings} 根包和 {@code com.android.settings.zyb.header}；</li>
 *   <li><b>4.0.1</b>（Android 14，compileSdk 34）——定制层整体收进了
 *       {@code com.android.settings.zyb}，{@code ZybSettings} 本身也按 AOSP 14 重写了。</li>
 * </ul>
 *
 * <p>模块里到处是写死的类名字符串，一份代码要同时认这两版，所以统一走这里：
 * <ul>
 *   <li>{@link #real} —— 把「4.0 的写法」翻成当前设备上真实存在的类名。
 *       加载类、拼 Intent 之前调；</li>
 *   <li>{@link #canonical} —— 把运行时拿到的类名翻回「4.0 的写法」。
 *       只用于比较：模块里的常量一律按 4.0 命名，比较前先归一。</li>
 * </ul>
 *
 * <p>两版都认不出来时原样返回，让上层按原来的方式失败并打日志——不静默吞掉。
 */
public final class SettingsRef {

    /**
     * 迁移表：{4.0 的类名, 4.0.1 的类名}。
     *
     * <p>只列模块真正用到、且两版位置不一样的；其余类两版一致，不需要动。
     */
    private static final String[][] MOVES = {
            {
                    "com.android.settings.ZybSettings",
                    "com.android.settings.zyb.ZybSettings",
            },
            {
                    "com.android.settings.ZybSettingsApplication",
                    "com.android.settings.SettingsApplication",
            },
            {
                    "com.android.settings.zyb.header.ZybDisplayFunctionFragment",
                    "com.android.settings.zyb.ZybDisplayFunctionFragment",
            },
            {
                    "com.android.settings.fuelgauge.PowerUsageSummary",
                    "com.android.settings.fuelgauge.batteryusage.PowerUsageAdvanced",
            },
    };

    /** 类名 → 是否存在，省掉重复的 findClass。 */
    private static final Map<String, Boolean> EXISTS = new HashMap<>();

    private SettingsRef() {
    }

    /**
     * 把 4.0 的类名翻成当前设备上真正存在的那个。
     *
     * <p>先看原名在不在——在就直接用（老设备零开销）；不在再按迁移表找新名字。
     *
     * @return 解析出来的类名；两版都没有时返回原名，由调用方照常失败
     */
    public static String real(ClassLoader cl, String name) {
        if (name == null) {
            return null;
        }
        if (exists(cl, name)) {
            return name;
        }
        for (String[] move : MOVES) {
            if (move[0].equals(name) && exists(cl, move[1])) {
                return move[1];
            }
        }
        return name;
    }

    /**
     * 把运行时拿到的类名翻回模块内部统一的「4.0 写法」。
     *
     * <p>侧边栏的条目是从适配器里读出来的，新版本读到的是新类名，
     * 直接和模块里的常量比会永远不相等，所以比较前先过这里。
     */
    public static String canonical(String name) {
        if (name == null) {
            return null;
        }
        for (String[] move : MOVES) {
            if (move[1].equals(name)) {
                return move[0];
            }
        }
        return name;
    }

    /** 类在这个进程的 ClassLoader 里存不存在。 */
    public static boolean exists(ClassLoader cl, String name) {        if (name == null) {
            return false;
        }
        String key = name;
        Boolean cached = EXISTS.get(key);
        if (cached != null) {
            return cached;
        }
        boolean ok;
        try {
            XposedHelpers.findClass(name, cl);
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        EXISTS.put(key, ok);
        if (!ok) {
            XposedBridge.log("SettingsEnhance: class not found: " + name);
        }
        return ok;
    }

    /**
     * 类里有没有这个方法（只看自己声明的，和 {@code XposedHelpers.findAndHookMethod} 的口径一致）。
     *
     * <p>4.0.1 把 {@code ZybSettings} 按 AOSP 14 重写了，{@code switchToFragment} 直接没了，
     * 调用方得先问一句再决定走哪条路，不然就是 {@code NoSuchMethodError}。
     */
    public static boolean hasMethod(ClassLoader cl, String className, String method) {
        try {
            Class<?> cls = XposedHelpers.findClass(real(cl, className), cl);
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if (method.equals(m.getName())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
