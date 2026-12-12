/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.zyb.settingsenhance;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.XC_MethodHook;

/**
 * 自由窗口（freeform）总开关。
 *
 * <p>系统侧只认两个 {@code Settings.Global} 键：
 * <pre>
 * enable_freeform_support     = 1   打开 freeform 窗口管理
 * force_resizable_activities  = 1   强制所有 Activity 可缩放（否则很多应用在
 *                                   freeform 里直接黑屏 / 退化成全屏）
 * </pre>
 * 两个都得是 1，只开第一个的话大部分应用拖不进浮动窗口。
 *
 * <p><b>为什么跑在 SystemUI 进程。</b>写 {@code Settings.Global} 需要
 * {@code WRITE_SECURE_SETTINGS}，模块 App 自己是普通应用拿不到（它不是系统签名），
 * 而 SystemUI 有这个权限。所以模块 App 只负责把开关状态镜像到
 * {@code Settings.System.se_freeform}，这里监听那个镜像键，再落到 Global 上。
 *
 * <p><b>生效时机。</b>{@code ActivityTaskManagerService} 在构造时读一次
 * {@code force_resizable_activities}，改完必须重启 SystemUI 或整机重启才认。
 * 这里写完会顺手 kill 一次 SystemUI —— 不这么做用户会以为「开关没反应」。
 */
final class FreeformHook {

    /** 模块 App 写的镜像键（Settings.System）。 */
    private static final String SYS_KEY = "se_freeform";

    /** 系统读的那两个键（Settings.Global）。 */
    private static final String GLOBAL_FREEFORM = "enable_freeform_support";

    private static final String GLOBAL_RESIZABLE = "force_resizable_activities";

    /** 已经挂过观察者就不再挂（SystemUI 里 onCreate 可能被调多次）。 */
    private static volatile boolean sWatching;

    private FreeformHook() {
    }

    /** SystemUI 进程入口。 */
    static void install(ClassLoader cl) {
        // 优先 hook SystemUIApplication.onCreate —— 那里 Context 一定可用。
        boolean hooked = false;
        String[] appClasses = {
                "com.android.systemui.SystemUIApplication",
                "com.android.systemui.SystemUIApp",
        };
        for (String name : appClasses) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls == null) {
                continue;
            }
            try {
                XposedHelpers.findAndHookMethod(cls, "onCreate", new SafeHook() {
                    @Override
                    protected void safeAfter(XC_MethodHook.MethodHookParam param) {
                        try {
                            Context ctx = (Context) param.thisObject;
                            start(ctx);
                        } catch (Throwable t) {
                            SafeHook.log("freeform onCreate: " + t);
                        }
                    }
                });
                hooked = true;
                XposedBridge.log("SettingsEnhance: freeform hooked on " + name);
                break;
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: freeform hook " + name + " failed: " + t);
            }
        }
        if (!hooked) {
            // 退路：SystemUIApplication 被厂商换掉时，靠延迟取 Application 兜底
            XposedBridge.log("SettingsEnhance: freeform falls back to delayed attach");
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        // stub 里 currentApplication() 的返回类型是 Object（为了不依赖
                        // android.jar），运行时才是 Application —— 必须显式转。
                        Context ctx = (Context) de.robv.android.xposed.AndroidAppHelper
                                .currentApplication();
                        if (ctx != null) {
                            start(ctx);
                        }
                    } catch (Throwable t) {
                        SafeHook.log("freeform delayed: " + t);
                    }
                }
            }, 3000L);
        }
    }

    /**
     * 挂观察者 + 立刻同步一次。
     *
     * <p>同步这一步不能省：用户可能在上次开机时就打开了开关，
     * 但那时 SystemUI 还没起来，Global 键是空的。
     */
    private static void start(final Context ctx) {
        if (ctx == null || sWatching) {
            return;
        }
        sWatching = true;
        final ContentResolver cr = ctx.getContentResolver();
        try {
            cr.registerContentObserver(
                    Settings.System.getUriFor(SYS_KEY), false,
                    new ContentObserver(new Handler(Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            try {
                                apply(cr, Settings.System.getInt(cr, SYS_KEY, 0) == 1);
                            } catch (Throwable t) {
                                SafeHook.log("freeform observer: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: freeform observer failed: " + t);
        }
        try {
            apply(cr, Settings.System.getInt(cr, SYS_KEY, 0) == 1);
        } catch (Throwable t) {
            SafeHook.log("freeform initial apply: " + t);
        }
    }

    /**
     * 把两个 Global 键写成目标值。
     *
     * <p>只写「值真的变了」的那一次：{@code Settings.Global.putInt} 会走
     * binder 到 system_server，每帧写一次是没必要的开销，
     * 而且每次写都会触发系统里的 {@code onSettingsChanged} 广播。
     */
    private static void apply(ContentResolver cr, boolean on) {
        int want = on ? 1 : 0;
        boolean changed = false;
        changed |= putIfChanged(cr, GLOBAL_FREEFORM, want);
        changed |= putIfChanged(cr, GLOBAL_RESIZABLE, want);
        if (!changed) {
            return;
        }
        XposedBridge.log("SettingsEnhance: freeform " + (on ? "on" : "off"));
        if (on) {
            // 打开时提示用户：ATMS 只在启动时读一次这个值，不重启不生效。
            // 不自动 kill SystemUI —— 那会让用户正在看的界面闪一下，
            // 交给设置页里的提示去引导重启更稳。
            XposedBridge.log("SettingsEnhance: freeform needs a SystemUI restart to take effect");
        }
    }

    private static boolean putIfChanged(ContentResolver cr, String key, int want) {
        try {
            int cur = Settings.Global.getInt(cr, key, -1);
            if (cur == want) {
                return false;
            }
            Settings.Global.putInt(cr, key, want);
            return true;
        } catch (Throwable t) {
            SafeHook.log("freeform put " + key + ": " + t);
            return false;
        }
    }
}
