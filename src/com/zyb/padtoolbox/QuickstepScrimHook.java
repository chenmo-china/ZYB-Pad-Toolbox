/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.zyb.padtoolbox;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 原生桌面（AOSP Quickstep 12）抽屉 / 多任务背景透明。
 *
 * <p><b>背景为什么会是实色。</b>Launcher3 的抽屉（AllApps）和多任务（Overview）
 * 共用 DragLayer 底下那一层 {@code ScrimView}。每次状态切换，
 * {@code WorkspaceStateTransitionAnimation.setScrim()} 都会调
 * {@code LauncherState.getWorkspaceScrimColor(Launcher)} 取色，再用
 * {@code PropertySetter.setViewBackgroundColor()} 设成 ScrimView 的背景。
 * 反汇编 Quickstep 12 的各个状态类：
 * <pre>
 *   AllAppsState.getWorkspaceScrimColor       -> R.attr.allAppsScrimColor
 *                                                (?android:colorBackgroundFloating，实色)
 *   OverviewState.getWorkspaceScrimColor      -> R.attr.overviewScrimColor
 *   HintState.getWorkspaceScrimColor          -> overviewScrimColor + alpha 100
 *   QuickSwitchState.getWorkspaceScrimColor   -> overviewScrimColor
 *   BackgroundAppState.getWorkspaceScrimColor -> 0（本来就透明）
 * </pre>
 * 多任务那边 {@code LauncherActivityInterface.getOverviewScrimColorForState()}
 * 也是转调同一个方法，所以改这一处抽屉和多任务一起生效。
 *
 * <p><b>做法。</b>
 * <ol>
 *   <li>hook 上面四个状态类的 {@code getWorkspaceScrimColor}，按「背景不透明度」
 *       配置（{@code se_scrim_opacity}，0~100，默认 0 = 完全透明）重算 alpha：
 *       {@code newAlpha = origAlpha * opacity / 100}。RGB 保留原色。</li>
 *   <li>hook {@code AllAppsContainerView} 构造函数，把 {@code mScrimColor} 和
 *       {@code mHeaderProtectionColor} 清 0；再 hook {@code updateHeaderScroll(int)}
 *       把 {@code mHeaderColor} 归零 —— 否则 {@code setAlphaComponent(blendARGB(0,0), alpha)}
 *       会算出纯黑，顶部 header 被 {@code drawOnScrim} 画成一条黑带。</li>
 *   <li>hook {@code SysUiScrim.draw(Canvas)} 跳过绘制 —— 抽屉状态下它会画
 *       {@code workspaceStatusBarScrim}（顶部深色渐变）和底部遮罩，整层透明后
 *       这一层也必须一起去掉。</li>
 * </ol>
 *
 * <p><b>模糊。</b>设备没有背景模糊能力（{@code ro.surface_flinger.supports_background_blur}
 * 为空，SurfaceFlinger 里 {@code backgroundBlurRadius=0}），做不了真实模糊，
 * 只能靠不透明度露出壁纸。
 *
 * <p><b>配置。</b>总开关镜像键 {@code se_scrim_transparent}（默认开），
 * 不透明度镜像键 {@code se_scrim_opacity}（0~100，默认 0），
 * 对应 {@link Config#KEY_SCRIM_TRANSPARENT} / {@link Config#KEY_SCRIM_OPACITY}。
 */
final class QuickstepScrimHook {

    /** 镜像键，跟 {@link Config#KEY_SCRIM_TRANSPARENT} 对应。 */
    private static final String SYS_KEY = "se_scrim_transparent";

    /** 镜像键，跟 {@link Config#KEY_SCRIM_OPACITY} 对应：0 = 全透明，100 = 原生实色。 */
    private static final String SYS_KEY_OPACITY = "se_scrim_opacity";

    private static final String CLS_LAUNCHER = "com.android.launcher3.Launcher";

    /** 需要改 scrim 颜色的状态类（BackgroundAppState 返回 0，不用管）。 */
    private static final String[] STATE_CLASSES = {
            "com.android.launcher3.uioverrides.states.AllAppsState",
            "com.android.launcher3.uioverrides.states.OverviewState",
            "com.android.launcher3.states.HintState",
            "com.android.launcher3.uioverrides.states.QuickSwitchState",
    };

    private static final String CLS_ALLAPPS_CONTAINER =
            "com.android.launcher3.allapps.AllAppsContainerView";

    private QuickstepScrimHook() {
    }

    static void install(ClassLoader cl) {
        Class<?> launcherCls = XposedHelpers.findClassIfExists(CLS_LAUNCHER, cl);
        if (launcherCls == null) {
            XposedBridge.log("SettingsEnhance: scrim: Launcher class not found");
            return;
        }
        int hooked = 0;
        for (String name : STATE_CLASSES) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls == null) {
                XposedBridge.log("SettingsEnhance: scrim: " + name + " not found");
                continue;
            }
            try {
                XposedHelpers.findAndHookMethod(cls, "getWorkspaceScrimColor", launcherCls,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    if (!(param.getResult() instanceof Integer)) {
                                        return;
                                    }
                                    int color = (Integer) param.getResult();
                                    if (color == 0) {
                                        return;   // 本来就透明
                                    }
                                    if (!enabled(param.args[0])) {
                                        return;
                                    }
                                    // 按不透明度重算 alpha（0 = 全透明，100 = 原生实色），RGB 保留
                                    int origAlpha = (color >>> 24) & 0xFF;
                                    int opacity = opacityOf(param.args[0]);
                                    int newAlpha = Math.round(origAlpha * opacity / 100f);
                                    param.setResult((color & 0x00FFFFFF) | (newAlpha << 24));
                                } catch (Throwable t) {
                                    XposedBridge.log("SettingsEnhance: scrim color: " + t);
                                }
                            }
                        });
                hooked++;
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: scrim hook " + name + " failed: " + t);
            }
        }
        XposedBridge.log("SettingsEnhance: scrim states hooked (" + hooked + "/"
                + STATE_CLASSES.length + ")");
        hookAllAppsContainer(cl);
        hookSysUiScrim(cl);
    }

    /**
     * 抽屉顶部 header 的保护色。
     *
     * <p>{@code AllAppsContainerView.updateHeaderScroll(int)} 会拿 {@code mScrimColor}
     * 和 {@code mHeaderProtectionColor} 做 blendARGB 得到 {@code mHeaderColor}，
     * 再画到顶部 header 区域和搜索框背景上。
     *
     * <p><b>踩过的坑：</b>把两个源色都清 0 之后，{@code blendARGB(0, 0, f)} = 0，
     * 接着 {@code ColorUtils.setAlphaComponent(0, alpha)} 得到的是
     * {@code 0xFF000000}（纯黑），{@code drawOnScrim} 就照着 {@code mHeaderColor}
     * 在顶部画了一整条黑带。所以 {@code updateHeaderScroll} 之后还要把
     * {@code mHeaderColor} 归零，让 {@code drawOnScrim} 里
     * {@code mHeaderPaint.getColor() != 0} 的判断直接跳过绘制。
     */
    private static void hookAllAppsContainer(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_ALLAPPS_CONTAINER, cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: scrim: AllAppsContainerView not found");
            return;
        }
        try {
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!enabled(param.thisObject)) {
                            return;
                        }
                        Object self = param.thisObject;
                        XposedHelpers.setIntField(self, "mScrimColor", 0);
                        XposedHelpers.setIntField(self, "mHeaderProtectionColor", 0);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: scrim container: " + t);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(cls, "updateHeaderScroll", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!enabled(param.thisObject)) {
                                    return;
                                }
                                XposedHelpers.setIntField(param.thisObject, "mHeaderColor", 0);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: scrim header: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: scrim container hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: scrim container hook failed: " + t);
        }
    }

    /**
     * 跳过 {@code SysUiScrim.draw(Canvas)}。
     *
     * <p>它负责画三块东西：顶部状态栏遮罩（{@code workspaceStatusBarScrim}，
     * 就是 {@code workspace_bg} 那张从上到下渐隐的深色 9-patch）、底部导航栏
     * 渐变遮罩、以及壁纸遮罩。抽屉状态下 {@code AllAppsState} 带
     * {@code FLAG_HAS_SYS_UI_SCRIM}，进度拉满，顶部就会盖一层深色渐变。
     * 整层透明后这些遮罩都得去掉，否则顶上还是发暗。
     */
    private static void hookSysUiScrim(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.launcher3.graphics.SysUiScrim", cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: scrim: SysUiScrim not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "draw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!enabled(param.thisObject)) {
                            return;
                        }
                        param.setResult(null);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: scrim sysui: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: scrim sysui hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: scrim sysui hook failed: " + t);
        }
    }

    /** 开关状态；拿不到 Context 时按默认开处理。 */
    private static boolean enabled(Object maybeContext) {
        Context ctx = contextOf(maybeContext);
        if (ctx == null) {
            return true;
        }
        return Config.sysBool(ctx, SYS_KEY, true);
    }

    /** 背景不透明度（0~100）；拿不到 Context 时按 0（全透明）处理。 */
    private static int opacityOf(Object maybeContext) {
        Context ctx = contextOf(maybeContext);
        if (ctx == null) {
            return 0;
        }
        int v = Config.sysInt(ctx, SYS_KEY_OPACITY, 0);
        if (v < 0) {
            v = 0;
        } else if (v > 100) {
            v = 100;
        }
        return v;
    }

    private static Context contextOf(Object maybeContext) {
        if (maybeContext instanceof Context) {
            return (Context) maybeContext;
        }
        if (maybeContext instanceof View) {
            return ((View) maybeContext).getContext();
        }
        return null;
    }
}
