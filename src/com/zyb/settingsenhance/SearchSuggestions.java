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
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * 把系统自带的 Settings Suggestions 搜索界面嵌到设置右侧。
 *
 * <p>为什么必须嵌：设置 APK 里**没有**搜索界面代码（只有 `SearchFeatureProviderImpl`、
 * `SearchResultTrampoline` 这类索引/跳转类，没有 SearchActivity / SearchFragment），
 * 真正的搜索 UI 在 `com.android.settings.intelligence` 里，是个独立 Activity。
 * 而设置是平板双栏布局（左边栏 + 右内容区），直接把单栏的 SearchActivity 铺满全屏很跳。
 *
 * <p>为什么能嵌：`SearchActivity` 虽然是 `exported="false"`，但设置应用是
 * `android.uid.system` + `coreApp="true"`，持有系统签名，具备
 * `ACTIVITY_EMBEDDING` / `START_ANY_ACTIVITY` 这类 signature 权限。
 *
 * <p>两条嵌入路径，逐条尝试：
 * <ol>
 *   <li><b>ActivityView</b>（@SystemApi，反射创建）：内部自己建 VirtualDisplay + ActivityStack。
 *       注意它的 `mActivityStack` 在 `onAttachedToWindow()` 里才创建，
 *       必须 addView 之后 post 一帧再 startActivity，同步调用会抛
 *       `IllegalStateException: ActivityView is not attached`。</li>
 *   <li><b>SurfaceView + VirtualDisplay</b>：ActivityView 被 ROM 阉掉/隐藏 API 拦截时的备胎。
 *       自己 `DisplayManager.createVirtualDisplay()` 挂到 SurfaceView 的 Surface 上，
 *       再用 `ActivityOptions.setLaunchDisplayId()` 把 SearchActivity 扔到那个虚拟屏。</li>
 * </ol>
 *
 * <p>全挂了才降级：全屏 startActivity → root `am start` → 模块自带面板，
 * 并且弹 Toast 说明失败原因（不再静默跳全屏，否则没法定位）。
 */
public final class SearchSuggestions {

    private static final String PKG = "com.android.settings.intelligence";
    private static final String CLS_SEARCH = PKG + ".search.SearchActivity";

    /** 已经嵌进去的 View，复用避免反复创建 VirtualDisplay。 */
    private static View sEmbedded;
    private static VirtualDisplay sVirtualDisplay;

    private SearchSuggestions() {
    }

    /**
     * 在右侧内容区打开 Settings Suggestions。
     *
     * @param fallback 连全屏都拉不起来时的兜底（模块自带面板）
     * @return true 表示已开始内嵌（启动结果是异步的，失败会自动往下降级）
     */
    public static boolean show(final Activity activity, final Runnable fallback) {
        if (sEmbedded != null) {
            if (sEmbedded.getParent() instanceof ViewGroup) {
                sEmbedded.setVisibility(View.VISIBLE);
                return true;
            }
            sEmbedded = null;
        }

        XposedBridge.log("SettingsEnhance: search perms " + permissions(activity));

        final ViewGroup parent = contentParent(activity);
        if (parent == null) {
            XposedBridge.log("SettingsEnhance: no content container");
            toast(activity, "搜索内嵌失败：找不到内容容器");
            return false;
        }
        attemptActivityView(activity, parent, fallback);
        return true;
    }

    /** 收起内嵌的搜索界面。 */
    public static boolean dismiss() {
        if (sEmbedded == null) {
            return false;
        }
        View view = sEmbedded;
        view.setVisibility(View.GONE);
        if (view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
        releaseVirtualDisplay();
        releaseActivityView(view);
        sEmbedded = null;
        return true;
    }

    public static boolean isShowing() {
        return sEmbedded != null && sEmbedded.getParent() instanceof ViewGroup;
    }

    // ------------------------------------------------------------------ 路径 1：ActivityView

    private static void attemptActivityView(final Activity activity, final ViewGroup parent,
            final Runnable fallback) {
        final Object view = createActivityView(activity);
        if (view == null) {
            attemptVirtualDisplay(activity, parent, fallback, "ActivityView 不可用");
            return;
        }
        final View asView = (View) view;
        try {
            parent.addView(asView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: addView failed: " + t);
            attemptVirtualDisplay(activity, parent, fallback, "addView 失败");
            return;
        }

        sEmbedded = asView;
        // 等 attach 完成（下一帧）再启动，这是能不能内嵌的关键
        asView.post(new Runnable() {
            @Override
            public void run() {
                try {
                String err = startInView(view, activity);
                if (err == null) {
                    XposedBridge.log("SettingsEnhance: Settings Suggestions embedded (ActivityView)");
                    return;
                }
                XposedBridge.log("SettingsEnhance: ActivityView path failed: " + err);
                drop(parent, asView, view);
                attemptVirtualDisplay(activity, parent, fallback, err);
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        });
    }

    private static Object createActivityView(Activity activity) {
        try {
            Class<?> cls = Class.forName("android.app.ActivityView");
            Constructor<?> ctor = cls.getConstructor(Context.class);
            Object view = ctor.newInstance(activity);
            attachCallback(cls, view);
            return view;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: ActivityView unavailable: " + t);
            return null;
        }
    }

    /** StateCallback 不设也能 startActivity，但设了能避免部分机型在首帧前卡住。 */
    private static void attachCallback(Class<?> cls, Object view) {
        try {
            Class<?> cb = Class.forName("android.app.ActivityView$StateCallback");
            Object proxy = Proxy.newProxyInstance(cb.getClassLoader(), new Class<?>[]{cb},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method method, Object[] args) {
                            return null;
                        }
                    });
            cls.getMethod("setCallback", cb).invoke(view, proxy);
        } catch (Throwable ignored) {
        }
    }

    /** @return null 表示成功，否则返回失败原因（给 Toast / 日志用） */
    private static String startInView(Object view, Activity activity) {
        try {
            view.getClass().getMethod("startActivity", Intent.class)
                    .invoke(view, buildIntent(activity));
            return null;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    // ------------------------------------------------------------------ 路径 2：SurfaceView + VirtualDisplay

    /**
     * ActivityView 是 @SystemApi，很多 ROM 直接把它从 hiddenapi 白名单里摘掉，
     * 或者干脆不给 ACTIVITY_EMBEDDING 权限。这条路用公开 API 自己搭：
     * SurfaceView 的 Surface 交给 createVirtualDisplay，再把 Activity 扔到那个 display 上。
     */
    private static void attemptVirtualDisplay(final Activity activity, final ViewGroup parent,
            final Runnable fallback, final String previousError) {
        final SurfaceView surface = new SurfaceView(activity);
        try {
            parent.addView(surface, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable t) {
            giveUp(activity, fallback, previousError + " / SurfaceView 添加失败");
            return;
        }
        sEmbedded = surface;

        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                try {
                    DisplayManager dm = (DisplayManager) activity.getSystemService(
                            Context.DISPLAY_SERVICE);
                    int width = Math.max(1, surface.getWidth());
                    int height = Math.max(1, surface.getHeight());
                    int density = activity.getResources().getDisplayMetrics().densityDpi;
                    sVirtualDisplay = dm.createVirtualDisplay("enh-search", width, height, density,
                            holder.getSurface(),
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
                    if (sVirtualDisplay == null) {
                        throw new IllegalStateException("createVirtualDisplay returned null");
                    }
                    ActivityOptions options = ActivityOptions.makeBasic();
                    options.setLaunchDisplayId(sVirtualDisplay.getDisplay().getDisplayId());
                    Intent intent = buildIntent(activity);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(intent, options.toBundle());
                    XposedBridge.log("SettingsEnhance: Settings Suggestions embedded (VirtualDisplay)");
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: VirtualDisplay path failed: " + t);
                    giveUp(activity, fallback, previousError + " / " + t.getClass().getSimpleName());
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                releaseVirtualDisplay();
            }
        });
    }

    // ------------------------------------------------------------------ 收尾 / 降级

    private static void drop(ViewGroup parent, View view, Object activityView) {
        try {
            parent.removeView(view);
        } catch (Throwable ignored) {
        }
        releaseActivityView(activityView);
        if (sEmbedded == view) {
            sEmbedded = null;
        }
    }

    private static void giveUp(final Activity activity, final Runnable fallback, String reason) {
        XposedBridge.log("SettingsEnhance: embed gave up: " + reason);
        final View embedded = sEmbedded;
        sEmbedded = null;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                if (embedded != null && embedded.getParent() instanceof ViewGroup) {
                    ((ViewGroup) embedded.getParent()).removeView(embedded);
                }
                releaseVirtualDisplay();
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        });
        toast(activity, "搜索内嵌失败：" + reason);
        launchFullscreen(activity, fallback);
    }

    /** 内嵌失败时的兜底：全屏拉起，再不行走 root。 */
    public static void launchFullscreen(final Activity activity, final Runnable fallback) {
        try {
            activity.startActivity(buildIntent(activity));
            return;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: startActivity rejected: " + t);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                final boolean ok = rootStart();
                if (!ok && fallback != null) {
                    activity.runOnUiThread(fallback);
                }
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        }, "SettingsEnhance-search").start();
    }

    private static boolean rootStart() {
        // root 这条路没有 Activity 上下文，但 Config 的静态值已经在设置进程里读好了，
        // 一样用 --ez 把主题状态带过去
        String extras = " --ez " + ThemeApplier.EXTRA_TRANSPARENT + " " + Config.transparent
                + " --ez " + ThemeApplier.EXTRA_LIGHT + " " + Config.light
                + " --ez " + ThemeApplier.EXTRA_ACRYLIC + " " + Config.acrylic;
        String[] commands = {
                "am start --user current -a android.settings.APP_SEARCH_SETTINGS -n "
                        + PKG + "/" + CLS_SEARCH + extras,
                "am start -n " + PKG + "/" + CLS_SEARCH + extras,
        };
        for (String command : commands) {
            Process process = null;
            try {
                process = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
                if (!process.waitFor(4, TimeUnit.SECONDS)) {
                    process.destroy();
                    continue;
                }
                if (process.exitValue() == 0) {
                    return true;
                }
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: root start failed: " + t);
            } finally {
                if (process != null) {
                    process.destroy();
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 内部

    private static ViewGroup contentParent(Activity activity) {
        int mainId = Res.id(activity, "id", "main_content");
        if (mainId == 0) {
            return null;
        }
        View main = activity.findViewById(mainId);
        if (main == null || !(main.getParent() instanceof ViewGroup)) {
            return null;
        }
        return (ViewGroup) main.getParent();
    }

    private static Intent buildIntent(Activity activity) {
        Intent intent = new Intent();
        intent.setClassName(PKG, CLS_SEARCH);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // 搜索页是独立 App，跨进程读模块配置不可靠（实测在那边 transparent 会读成 false），
        // 所以由设置进程把当前主题状态直接塞进 Intent 带过去。
        Config.refresh(activity);
        intent.putExtra(ThemeApplier.EXTRA_TRANSPARENT, Config.transparent);
        intent.putExtra(ThemeApplier.EXTRA_LIGHT, Config.light);
        intent.putExtra(ThemeApplier.EXTRA_ACRYLIC, Config.acrylic);
        return intent;
    }

    private static void releaseActivityView(Object view) {
        try {
            view.getClass().getMethod("release").invoke(view);
        } catch (Throwable ignored) {
        }
    }

    private static void releaseVirtualDisplay() {
        if (sVirtualDisplay != null) {
            try {
                sVirtualDisplay.release();
            } catch (Throwable ignored) {
            }
            sVirtualDisplay = null;
        }
    }

    /** 关键权限探测：出问题时日志里一眼能看出是权限没给还是 API 被拦。 */
    private static String permissions(Activity activity) {
        String[] names = {
                "android.permission.ACTIVITY_EMBEDDING",
                "android.permission.START_ANY_ACTIVITY",
                "android.permission.MANAGE_ACTIVITY_TASKS",
        };
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            boolean granted;
            try {
                granted = activity.checkSelfPermission(name) == 0;
            } catch (Throwable t) {
                granted = false;
            }
            sb.append(name.substring(name.lastIndexOf('.') + 1)).append('=')
                    .append(granted ? "yes" : "no").append(' ');
        }
        return sb.toString();
    }

    private static void toast(final Activity activity, final String text) {
        try {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                    Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                        SafeHook.log("runnable failed: " + t);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
