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

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 作用域进程心跳：被 hook 的进程（设置 / 系统界面）启动完成后，
 * 通过模块的 ConfigProvider 打一次点，应用 UI 据此显示
 * 「设置进程 / 系统界面 已注入（x 分钟前）」。
 *
 * <p>handleLoadPackage 阶段 Application 往往还没建好（SystemUI 尤其早），
 * 没法直接拿 Context，所以挂在 ActivityThread.handleBindApplication 之后——
 * 那时 Application 一定已经就绪。
 */
public final class ModuleStatus {

    private ModuleStatus() {
    }

    /** 在 handleLoadPackage 里调用：给本进程装一个「应用创建完成」回调。 */
    public static void install(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            // 注意时序：handleLoadPackage 本身就发生在 handleBindApplication 的过程里，
            // 挂在 bind 上对本次启动无效（要等下次重启才触发）。
            // callApplicationOnCreate 在 handleLoadPackage 之后、Application 创建时调用，
            // 本次进程就能打上点，而且 args[0] 直接就是 Application 对象。
            XposedHelpers.findAndHookMethod("android.app.Instrumentation",
                    lpparam.classLoader, "callApplicationOnCreate",
                    "android.app.Application",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object app = param.args.length > 0 ? param.args[0] : null;
                                if (app instanceof Context) {
                                    report((Context) app);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: heartbeat callback failed: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: heartbeat installed for " + lpparam.packageName);
        } catch (Throwable t) {
            // 心跳只影响状态展示，失败不影响功能
            XposedBridge.log("SettingsEnhance: heartbeat hook failed: " + t);
        }
    }

    private static void report(Context ctx) {
        try {
            ctx.getContentResolver().call(
                    Uri.parse("content://com.zyb.settingsenhance.config"),
                    "heartbeat", ctx.getPackageName(), new Bundle());
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: heartbeat report failed: " + t);
        }
    }
}
