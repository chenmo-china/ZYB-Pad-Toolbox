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
package com.zyb.padtoolbox;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 模块入口 —— 跑在 libxposed（LSPosed 新框架）上。
 *
 * <p>和老 {@code IXposedHookLoadPackage} 的关系：
 * <pre>
 * 老框架                                  libxposed
 * ────────────────────────────────────────────────────────────
 * handleLoadPackage(lpparam)       ←→    onPackageReady(param)
 * lpparam.packageName              ←→    param.getPackageName()
 * lpparam.classLoader              ←→    param.getClassLoader()
 * lpparam.processName              ←→    ModuleLoadedParam.getProcessName()
 *                                        （进程级，一个进程只回调一次）
 * </pre>
 *
 * <p><b>为什么还留着 {@code handleLoadPackage}。</b>进程名在 libxposed 里属于
 * {@link XposedModuleInterface.ModuleLoadedParam}，而包信息属于
 * {@link XposedModuleInterface.PackageReadyParam}，两者不在同一个回调里。
 * 与其把下面两百行分发逻辑里的 {@code lpparam.processName} 全部改成读一个字段，
 * 不如在 {@link #onPackageReady} 里拼一个 {@link XC_LoadPackage.LoadPackageParam}
 * 把两个来源合起来 —— 下游 {@code ModuleStatus.install(lpparam)} 之类
 * 一行都不用改。
 *
 * <p>{@link XposedBridge#setModule} 必须在任何 {@code findAndHookMethod} 之前调用：
 * {@code XposedHelpers} 靠它拿到 {@code hook()} 的实现。正常顺序是
 * {@code onModuleLoaded} → {@code onPackageReady}，但两个都设一遍更保险。
 */
public class HookEntry extends XposedModule {

    /** 进程名由 {@code onModuleLoaded} 带进来，{@code onPackageReady} 里拼 lpparam 要用。 */
    private String mProcessName;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        XposedBridge.setModule(this);
        try {
            mProcessName = param.getProcessName();
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: read process name failed: " + t);
        }
        XposedBridge.log("SettingsEnhance: module loaded in " + mProcessName
                + " (systemServer=" + param.isSystemServer() + ")");
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        XposedBridge.setModule(this);
        try {
            XC_LoadPackage.LoadPackageParam lp = new XC_LoadPackage.LoadPackageParam();
            lp.packageName = param.getPackageName();
            lp.classLoader = param.getClassLoader();
            lp.appInfo = param.getApplicationInfo();
            lp.isFirstApplication = param.isFirstPackage();
            // 进程名可能为空（极少数 ROM 的 onModuleLoaded 给 null），退回包名
            String process = mProcessName;
            if (process == null || process.isEmpty()) {
                process = lp.packageName;
            }
            lp.processName = process;
            handleLoadPackage(lp);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: onPackageReady failed: " + t);
        }
    }

    /**
     * 原 {@code IXposedHookLoadPackage} 的分发逻辑，一行没动。
     *
     * <p>改成普通方法而不是接口实现，是为了让 libxposed 的
     * {@link #onPackageReady} 能用合成的 lpparam 直接调它。
     */
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // 先验签名：被重新签名 / 改包重打的模块直接不干活。
        // 放在最前面是有意的——任何一个钩子装上之前就退出，改过的包等于没装。
        if (!Integrity.isIntact()) {
            XposedBridge.log("SettingsEnhance: signature mismatch, refuse to hook "
                    + lpparam.packageName);
            return;
        }
        // 模块自检（参考 Arashi 的检测逻辑）：LSPosed 会把模块加载进自己的进程，
        // 在这里把 MainActivity.isModuleActive() 从 false 改成 true。
        // 应用 UI 调这个方法就知道「LSPosed 是否真的在加载本模块」。
        if ("com.zyb.padtoolbox".equals(lpparam.packageName)) {
            try {
                de.robv.android.xposed.XposedHelpers.findAndHookMethod(
                        "com.zyb.padtoolbox.MainActivity", lpparam.classLoader,
                        "isModuleActive",
                        new de.robv.android.xposed.XC_MethodReplacement() {
                            @Override
                            protected Object replaceHookedMethod(
                                    de.robv.android.xposed.XC_MethodHook.MethodHookParam param) {
                                return Boolean.TRUE;
                            }
                        });
                XposedBridge.log("SettingsEnhance: self activation hook installed");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: self activation hook failed: " + t);
            }
            return;
        }
        // 搜索页（Settings Suggestions）是独立 App，只需要跟主题走，
        // 侧边栏 / 无障碍那些钩子跟它无关，别往里装。
        if ("com.android.settings.intelligence".equals(lpparam.packageName)) {
            try {
                ThemeApplier.install(lpparam.classLoader);
                XposedBridge.log("SettingsEnhance: theme loaded in " + lpparam.processName);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: theme hook failed: " + t);
            }
            // 搜索页（SearchActivity）在清单里也是 landscape，跟设置一起转竖屏
            try {
                PortraitHook.install(lpparam.classLoader);
                XposedBridge.log("SettingsEnhance: portrait loaded in " + lpparam.processName);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: portrait hook failed: " + t);
            }
            return;
        }
        // 无障碍菜单：Android 14 把它从 SystemUI 里拆出来，成了独立 APK / 独立进程
        // （com.android.systemui.accessibility.accessibilitymenu）。它自己那套界面
        // 和设置页要跟主题走，所以单独装一遍 ThemeApplier。
        // 注意它在 LSPosed 里要手动勾选作用域，默认不在推荐列表里。
        if ("com.android.systemui.accessibility.accessibilitymenu".equals(lpparam.packageName)) {
            try {
                ThemeApplier.install(lpparam.classLoader);
                XposedBridge.log("SettingsEnhance: a11y menu theme loaded");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: a11y menu theme failed: " + t);
            }
            // 悬浮菜单是 Service 挂的窗口，不是 Activity，主题钩子碰不到。
            // 先只装探测钩子把视图树打进日志，样式等真机日志回来再动。
            try {
                A11yMenuProbe.install(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: a11y menu probe failed: " + t);
            }
            return;
        }
        // 锁屏（SystemUI）跟设置完全是两套东西，只装锁屏相关的钩子
        if ("com.android.systemui".equals(lpparam.packageName)) {
            ModuleStatus.install(lpparam);
            try {
                LockScreenHook.install(lpparam.classLoader);
                XposedBridge.log("SettingsEnhance: lockscreen loaded in " + lpparam.processName);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: lockscreen hook failed: " + t);
            }
            // QS 面板：翻页 + 页码点 + 编辑铅笔（并入自 Lucent / QS工坊）
            try {
                com.zyb.padtoolbox.qs.QsHook.hookQsContainer(lpparam.classLoader);
                XposedBridge.log("SettingsEnhance: QS pager loaded");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: QS pager hook failed: " + t);
            }
            // 分屏动画：两半窗口的移动在 SystemUI 这边，桌面进程里没有
            try {
                AnimHook.installSystemUi(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: split anim hook failed: " + t);
            }
            // 自由窗口：写 Settings.Global 需要 WRITE_SECURE_SETTINGS，只有 SystemUI 有
            try {
                FreeformHook.install(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: freeform hook failed: " + t);
            }
            // 通知长按进浮动窗口也是从 SystemUI 发起的，尺寸得在这儿补
            try {
                FreeformSizeHook.install(lpparam.classLoader, false);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: freeform size hook failed: " + t);
            }
            // 三键导航栏背景透明：导航栏是小窗/分屏时变黑的问题在 SystemUI 这一层
            try {
                NavBarTransparentHook.install(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: navbar transparent hook failed: " + t);
            }
            return;
        }
        // 桌面（作业帮 6.3.2，AOSP 14 分支的 Launcher3 fork）：
        // 多任务点击修复 + 摘掉叠在原生桌面上的浮层
        // 桌面（作业帮 6.3.2，AOSP 14 分支的 Launcher3 fork）：
        // 原生包名是 com.android.launcher3；改包名共存版是 com.zyb.pad.launcher3。
        // 两者代码/类名完全一致，只是 applicationId（资源包名）不同。
        if ("com.android.launcher3".equals(lpparam.packageName)
                || "com.zyb.pad.launcher3".equals(lpparam.packageName)) {
            ModuleStatus.install(lpparam);
            // 原生桌面（Quickstep 12）抽屉 / 多任务背景透明：
            // 改 LauncherState.getWorkspaceScrimColor 的返回值，单独 try 避免被下面的 hook 拖累
            try {
                QuickstepScrimHook.install(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: quickstep scrim hook failed: " + t);
            }
            // 原生桌面抽屉：拖动图标到顶部「移除」松手时记下被删的图标，关掉开关后复原
            try {
                QuickstepDrawerHook.install(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: quickstep drawer hook failed: " + t);
            }
            // 多任务界面就在桌面进程里，而且它跑在 android.uid.system 下、
            // 持有 MANAGE_ACTIVITY_TASKS，可以直接 resizeTask 把浮动窗口掰到配置尺寸
            try {
                FreeformSizeHook.install(lpparam.classLoader, true);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: freeform size hook failed: " + t);
            }
            try {
                LauncherHook.install(lpparam.classLoader, lpparam.packageName);
                XposedBridge.log("SettingsEnhance: launcher loaded in " + lpparam.processName
                        + " (" + lpparam.packageName + ")");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: launcher hook failed: " + t);
            }
            try {
                AnimHook.installLauncher(lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: launcher anim hook failed: " + t);
            }
            return;
        }
        if (!"com.android.settings".equals(lpparam.packageName)) {
            return;
        }
        ClassLoader cl = lpparam.classLoader;
        ModuleStatus.install(lpparam);
        try {
            SidebarHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: sidebar hook failed: " + t);
        }
        try {
            ExtraPage.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: extra page install failed: " + t);
        }
        try {
            AboutHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: about hook install failed: " + t);
        }
        try {
            A11yHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: a11y hook install failed: " + t);
        }
        try {
            BiometricHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: biometric hook install failed: " + t);
        }
        try {
            CompatHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: compat hook install failed: " + t);
        }
        try {
            PortraitHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: portrait hook install failed: " + t);
        }
        try {
            HomeHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: home hook install failed: " + t);
        }
        try {
            ThemeApplier.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: theme hook failed: " + t);
        }
        try {
            DevOptionsHook.install(cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: dev options hook failed: " + t);
        }
        XposedBridge.log("SettingsEnhance: loaded in " + lpparam.processName);
    }
}
