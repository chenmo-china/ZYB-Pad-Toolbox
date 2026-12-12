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
import android.content.pm.ActivityInfo;
import android.provider.Settings;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 让「设置」能竖着用。
 *
 * <p>这台平板的 {@code com.android.settings} 清单里有 146 个 Activity 写了
 * {@code android:screenOrientation="landscape"}（连 {@code SettingsActivity} 自己都是），
 * 等于把设置应用焊死在横屏。系统不会去管用户把设备转成什么姿势，所以只能在进程内
 * 用 {@link Activity#setRequestedOrientation(int)} 把请求覆盖掉 —— 这个调用会经
 * binder 报到 system_server，改的是 WMS 里那份真实的请求，不是本地糊一层。
 *
 * <p>三档语义：
 * <ul>
 *   <li>{@link Config#PORTRAIT_OFF}：不干预，保持 ROM 原本的横屏；</li>
 *   <li>{@link Config#PORTRAIT_AUTO}：{@code SCREEN_ORIENTATION_USER} —— 开了自动旋转就
 *       跟着重力方向走（竖着拿就是竖屏），关着自动旋转就按用户锁定的方向；</li>
 *   <li>{@link Config#PORTRAIT_FORCE}：{@code SCREEN_ORIENTATION_PORTRAIT} 强制竖屏。</li>
 * </ul>
 *
 * <p>为什么挂在 {@code Activity.onCreate}：所有设置页都是
 * {@code ZybSettings / SettingsActivity / SubSettings} 这一套，重写的 onCreate 里都会
 * 调 {@code super.onCreate}，钩框架的这一个方法就能全覆盖；而且在 onCreate 阶段发出
 * 方向请求，窗口还没测量，实际观感是直接以竖屏起来，不会先横后竖闪一下。
 */
public final class PortraitHook {

    private PortraitHook() {
    }

    public static void install(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate",
                    android.os.Bundle.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            apply((Activity) param.thisObject);
                        }
                    });
            XposedBridge.log("SettingsEnhance: portrait hook installed");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: portrait hook failed: " + t);
        }
    }

    private static void apply(Activity activity) {
        int mode = currentMode(activity);
        if (mode == Config.PORTRAIT_OFF) {
            return;
        }
        int orientation = mode == Config.PORTRAIT_FORCE
                ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_USER;
        try {
            if (activity.getRequestedOrientation() != orientation) {
                activity.setRequestedOrientation(orientation);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: setRequestedOrientation failed: " + t);
        }
    }

    /**
     * 每次进页面现读一次：模块 App 里改完开关，退出重进设置就生效，不用重启进程。
     * prefs 在这台机器上写不进磁盘，所以系统设置里的镜像值是唯一可信来源。
     */
    private static int currentMode(Context context) {
        int v = Config.sysInt(context, "se_settings_portrait", -1);
        if (v >= 0) {
            return v;
        }
        Config.refresh(context);
        return Config.settingsPortrait;
    }
}
