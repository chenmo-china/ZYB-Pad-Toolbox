/*
 * SettingsEnhance — 作业帮设置增强（LSPosed 模块）
 * Copyright (C) 2026 SettingsEnhance authors
 *
 * 本文件的「开发者选项放行」逻辑改写自 Arashi（作者 QQ 84156360，
 * 包名 com.lijinmu.arashi 的 DevOptionsHooks），原项目以 GPL-3.0 发布，
 * 因此本文件同样以 GPL-3.0-or-later 发布。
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
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 允许打开开发者选项（改写自 Arashi 的 DevOptionsHooks，GPL-3.0）。
 *
 * <p>作业帮把设置宿主换成了 `ZybSettings`，而 AOSP 的开发者选项页面到处假设
 * 宿主是 `SettingsActivity`，所以要处理四件事：
 *
 * <ol>
 *   <li>`sys.allow.development` 恒为 true，否则 `onCreate` 直接 finish</li>
 *   <li>`DevelopmentSettingsDashboardFragment.onActivityCreated` 强转宿主 →
 *       `ClassCastException` → 页面闪一下退回</li>
 *   <li>顶部「使用开发者选项」开关不见了：它在 `ZybSettings` 身上，
 *       但 Fragment 的 `mSwitchBar` 是空的，也没有 `DevelopmentSwitchBarController`</li>
 *   <li>`WirelessDebuggingFragment.onActivityCreated` 是同一个强转，点「无线调试」闪退</li>
 * </ol>
 *
 * <p><b>和 Arashi 的差异</b>：这台机器的设置版本比 Arashi 1.4.0 的目标版本旧，
 * `DevelopmentSettingsDashboardFragment` 没有覆写 `onResume`，
 * `ZybHeadList` 也没有 `isZybSettingsTopFragment`——直接照抄会抛
 * `NoSuchMethodError` 并且整块 hook 静默失效。
 * 所以这里统一改用 `onCreateView` + `postDelayed` 来触发布局调整。
 */
final class DevOptionsHook {

    private static final String TAG = "SettingsEnhance";
    private static final String PROP_ALLOW = "sys.allow.development";
    private static final String KEY_SPECIAL_ADB = "special_enable_adb_debug";
    private static final String ENABLER =
            "com.android.settingslib.development.DevelopmentSettingsEnabler";
    private static final String DEV_FRAGMENT =
            "com.android.settings.development.DevelopmentSettingsDashboardFragment";
    private static final String WIFI_DEBUG_FRAGMENT =
            "com.android.settings.development.WirelessDebuggingFragment";

    private DevOptionsHook() {
    }

    static void install(ClassLoader cl) {
        hookSysPropGet(cl);
        hookSysPropSet(cl);
        hookEnabler(cl);
        hookSpecialAdbDebug(cl);
        hookDeveloperPanel(cl);
        hookWirelessDebugging(cl);
        hookStraySwitchBar(cl);
    }

    /**
     * 清掉「跑到别的页面上的 SwitchBar」。
     *
     * <p>开发者选项 / 无线调试 用的是宿主 Activity 共享的那个 {@code @id/switch_bar}
     * ——ZybSettings 自己 setContentView，原生 {@code mSwitchBar} 是 null，
     * 只能复用布局里这个（见 {@code CompatHook.hookSwitchBar}）。打开它们时 show 出来，
     * 返回时靠 {@code Fragment.onPause} 里的 {@code hide()} 收尾。
     *
     * <p>问题在于返回路径太多（返回键、侧边栏跳转、搜索跳转、{@code switchToFragment}
     * 失败重入），onPause 不一定跑到，于是那条「使用"无线调试"」就永久挂在
     * 主页 / 关于手机 的顶上，开关还是个死的。
     *
     * <p>兜底策略：任何 <b>非 {@code .development.} 包</b>下的 Fragment 走到
     * {@code onResume}，都把它 hide 掉。dev 包下的页面自己要 show，不碰。
     * hide 是幂等的，只在当前是 VISIBLE 时才调，避免每帧白跑。
     */
    private static void hookStraySwitchBar(ClassLoader cl) {
        try {
            Class<?> fragment = XposedHelpers.findClass("androidx.fragment.app.Fragment", cl);
            XposedHelpers.findAndHookMethod(fragment, "onResume", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object self = param.thisObject;
                    if (self == null
                            || self.getClass().getName().contains(".development.")) {
                        return;
                    }
                    Object host = safeCall(self, "getActivity");
                    if (!isZybSettingsHost(host)) {
                        return;
                    }
                    Object bar = getHostSwitchBar(host);
                    if (bar instanceof View && ((View) bar).getVisibility() == View.VISIBLE) {
                        safeCall(bar, "hide");
                    }
                }
            });
            XposedBridge.log(TAG + ": stray switch bar cleaner installed");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": stray switch bar cleaner failed: " + t);
        }
    }

    /**
     * 主页 onResume 时兜底清掉残留的 SwitchBar。
     *
     * <p>和 {@link #hookStraySwitchBar} 是两条互补的路：那条管 Fragment 切换
     * （不触发 Activity.onResume），这条管 Activity 回到前台。
     */
    static void hideStrayBar(Activity activity) {
        try {
            Object bar = getHostSwitchBar(activity);
            if (bar instanceof View && ((View) bar).getVisibility() == View.VISIBLE) {
                safeCall(bar, "hide");
            }
        } catch (Throwable t) {
            SafeHook.log("hide stray bar: " + t);
        }
    }

    // ------------------------------------------------------------------ 放行

    private static void hookSysPropGet(ClassLoader cl) {
        try {
            Class<?> sp = XposedHelpers.findClass("android.os.SystemProperties", cl);
            XposedHelpers.findAndHookMethod(sp, "getBoolean", String.class, boolean.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (PROP_ALLOW.equals(param.args[0])) {
                                SafeHook.setResult(param, Boolean.TRUE);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": SystemProperties.getBoolean hook failed: " + t);
        }
    }

    private static void hookSysPropSet(ClassLoader cl) {
        try {
            Class<?> sp = XposedHelpers.findClass("android.os.SystemProperties", cl);
            XposedHelpers.findAndHookMethod(sp, "set", String.class, String.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (PROP_ALLOW.equals(param.args[0])
                                    && "false".equals(param.args[1])) {
                                SafeHook.setResult(param, null);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": SystemProperties.set hook failed: " + t);
        }
    }

    private static void hookEnabler(ClassLoader cl) {
        try {
            Class<?> enabler = XposedHelpers.findClass(ENABLER, cl);
            XposedHelpers.findAndHookMethod(enabler, "isDevelopmentSettingsEnabled",
                    Context.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            SafeHook.setResult(param, Boolean.TRUE);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": isDevelopmentSettingsEnabled hook failed: " + t);
        }
    }

    /** `special_enable_adb_debug` 默认 0 时会隐藏「无线调试」入口。 */
    private static void hookSpecialAdbDebug(ClassLoader cl) {
        try {
            Class<?> global = XposedHelpers.findClass("android.provider.Settings$Global", cl);
            XposedHelpers.findAndHookMethod(global, "getInt",
                    android.content.ContentResolver.class, String.class, int.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (KEY_SPECIAL_ADB.equals(param.args[1])) {
                                SafeHook.setResult(param, 1);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Settings.Global.getInt hook failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 开发者选项

    private static void hookDeveloperPanel(ClassLoader cl) {
        Class<?> fragment = XposedHelpers.findClassIfExists(DEV_FRAGMENT, cl);
        if (fragment == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(fragment, "onActivityCreated", Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            Object host = safeCall(param.thisObject, "getActivity");
                            if (!isZybSettingsHost(host)) {
                                return;
                            }
                            try {
                                attachSwitchBar(param.thisObject, (Activity) host, fragment);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": dev panel recovery failed: " + t);
                            }
                            markSuperCalled(param.thisObject);
                            SafeHook.setResult(param, null);
                            XposedBridge.log(TAG + ": dev panel skipped onActivityCreated, host="
                                    + host.getClass().getName());
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook dev panel onCreate failed: " + t);
        }

        // 布局调整放在 onCreateView 之后：这个版本没有覆写 onResume，
        // hook onResume 会直接 NoSuchMethodError。
        try {
            XposedHelpers.findAndHookMethod(fragment, "onCreateView",
                    android.view.LayoutInflater.class, ViewGroup.class, Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            Object result = param.getResult();
                            if (!(result instanceof View)) {
                                return;
                            }
                            final Object frag = param.thisObject;
                            ((View) result).postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                    setPanelSwitchVisible(frag,
                                            "developer_options_main_switch_title", false);
                                    } catch (Throwable t) {
                                        SafeHook.log("runnable failed: " + t);
                                    }
                                }
                            }, 700L);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook dev panel onCreateView failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(fragment, "onPause", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object host = safeCall(param.thisObject, "getActivity");
                    if (!isZybSettingsHost(host)) {
                        return;
                    }
                    Object bar = getHostSwitchBar(host);
                    if (bar != null) {
                        safeCall(bar, "hide");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook dev panel onPause failed: " + t);
        }
    }

    private static void hookWirelessDebugging(ClassLoader cl) {
        Class<?> fragment = XposedHelpers.findClassIfExists(WIFI_DEBUG_FRAGMENT, cl);
        if (fragment == null) {
            XposedBridge.log(TAG + ": WirelessDebuggingFragment not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(fragment, "onActivityCreated", Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            Object host = safeCall(param.thisObject, "getActivity");
                            if (!isZybSettingsHost(host)) {
                                return;
                            }
                            try {
                                attachWirelessDebugging(param.thisObject, (Activity) host, cl);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": wireless debug recovery failed: " + t);
                            }
                            markSuperCalled(param.thisObject);
                            SafeHook.setResult(param, null);
                            XposedBridge.log(TAG + ": wireless debug skipped onActivityCreated");
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook wireless debug onCreate failed: " + t);
        }

        // WirelessDebuggingFragment 自己不覆写 onCreateView（用的是
        // PreferenceFragmentCompat 的），而 hook 现在是「只认声明类」的严格语义，
        // 硬挂会抛 NoSuchMethodError。而且 fitSwitchBarToRightPanel 里已经做过
        // title 隐藏了，这一处只是双保险——先探再挂。
        if (XposedHelpers.findMethodExactIfExists(fragment, "onCreateView",
                android.view.LayoutInflater.class, ViewGroup.class, Bundle.class) != null) {
            try {
                XposedHelpers.findAndHookMethod(fragment, "onCreateView",
                        android.view.LayoutInflater.class, ViewGroup.class, Bundle.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                Object result = param.getResult();
                                if (!(result instanceof View)) {
                                    return;
                                }
                                final Object frag = param.thisObject;
                                ((View) result).postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            setPanelSwitchVisible(frag,
                                                    "wireless_debugging_main_switch_title", false);
                                        } catch (Throwable t) {
                                            SafeHook.log("runnable failed: " + t);
                                        }
                                    }
                                }, 700L);
                            }
                        });
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": hook wireless debug onCreateView failed: " + t);
            }
        }

        try {
            XposedHelpers.findAndHookMethod(fragment, "onPause", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object host = safeCall(param.thisObject, "getActivity");
                    if (!isZybSettingsHost(host)) {
                        return;
                    }
                    Object bar = getHostSwitchBar(host);
                    if (bar != null) {
                        safeCall(bar, "hide");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook wireless debug onPause failed: " + t);
        }
    }

    /** 开发者选项主页的开关绑定。 */
    private static void attachSwitchBar(Object fragment, Activity activity, Class<?> fragmentClass)
            throws Exception {
        Object switchBar = getHostSwitchBar(activity);
        if (switchBar == null) {
            throw new IllegalStateException("switch bar not found");
        }
        setField(fragment, "mSwitchBar", switchBar);
        applyTitle(switchBar, activity, "developer_options_main_switch_title");
        safeCall(switchBar, "show");

        Class<?> controllerClass = XposedHelpers.findClass(
                "com.android.settings.development.DevelopmentSwitchBarController",
                activity.getClassLoader());
        Class<?> barClass = XposedHelpers.findClass(
                "com.android.settings.widget.SettingsMainSwitchBar",
                activity.getClassLoader());
        Class<?> lifecycleClass = XposedHelpers.findClass(
                "com.android.settingslib.core.lifecycle.Lifecycle",
                activity.getClassLoader());
        Object lifecycle = safeCall(fragment, "getSettingsLifecycle");
        Constructor<?> ctor = controllerClass.getConstructor(
                fragmentClass, barClass, boolean.class, lifecycleClass);
        Object controller = ctor.newInstance(fragment, switchBar, true, lifecycle);
        setField(fragment, "mSwitchBarController", controller);
        safeCall(fragment, "enableDeveloperOptions");
        XposedBridge.log(TAG + ": dev switch bar bound with controller");
    }

    /** 无线调试的开关 + Enabler 绑定。 */
    private static void attachWirelessDebugging(Object fragment, Activity activity,
                                                ClassLoader cl) throws Exception {
        Object switchBar = getHostSwitchBar(activity);
        if (switchBar == null) {
            throw new IllegalStateException("switch bar not found");
        }
        applyTitle(switchBar, activity, "wireless_debugging_main_switch_title");
        safeCall(switchBar, "show");

        Class<?> controllerClass = XposedHelpers.findClass(
                "com.android.settings.widget.MainSwitchBarController", cl);
        Class<?> barClass = XposedHelpers.findClass(
                "com.android.settings.widget.SettingsMainSwitchBar", cl);
        Object controller = controllerClass.getConstructor(barClass).newInstance(switchBar);

        Class<?> enablerClass = XposedHelpers.findClass(
                "com.android.settings.development.WirelessDebuggingEnabler", cl);
        Class<?> widgetClass = XposedHelpers.findClass(
                "com.android.settings.widget.SwitchWidgetController", cl);
        Class<?> listenerClass = XposedHelpers.findClass(
                "com.android.settings.development.WirelessDebuggingEnabler$OnEnabledListener", cl);
        Class<?> lifecycleClass = XposedHelpers.findClass(
                "com.android.settingslib.core.lifecycle.Lifecycle", cl);
        Object lifecycle = safeCall(fragment, "getSettingsLifecycle");
        Constructor<?> ctor = enablerClass.getConstructor(
                Context.class, widgetClass, listenerClass, lifecycleClass);
        Object enabler = ctor.newInstance(activity, controller, fragment, lifecycle);
        setField(fragment, "mWifiDebuggingEnabler", enabler);
        XposedBridge.log(TAG + ": wireless debug enabler attached");
    }

    // ------------------------------------------------------------------ 开关位置

    private static void setPanelSwitchVisible(Object fragment, String titleRes, boolean hidden) {
        try {
            Object host = safeCall(fragment, "getActivity");
            if (!isZybSettingsHost(host)) {
                return;
            }
            Object switchBar = getHostSwitchBar(host);
            if (switchBar == null) {
                return;
            }
            if (hidden) {
                safeCall(switchBar, "hide");
                return;
            }
            if (switchBar instanceof View) {
                fitSwitchBarToRightPanel((Activity) host, (View) switchBar, fragment);
            }
            applyTitle(switchBar, (Activity) host, titleRes);
            safeCall(switchBar, "show");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": set panel switch visible failed: " + t);
        }
    }

    /**
     * 把 SwitchBar 塞进右侧面板上方（照抄 Arashi）。
     *
     * <p>关键：`switchParams` 用 `new LinearLayout.LayoutParams(原 LP)`，
     * 边距从原布局继承，**不要**自己算 margin——算了反而会把继承来的边距覆盖成 0。
     */
    private static void fitSwitchBarToRightPanel(Activity activity, View switchBar, Object fragment) {
        try {
            int contentId = activity.getResources().getIdentifier(
                    "main_content", "id", "com.android.settings");
            View content = contentId == 0 ? null : activity.findViewById(contentId);
            if (content == null || !(content.getParent() instanceof ViewGroup)) {
                return;
            }
            ViewGroup contentParent = (ViewGroup) content.getParent();
            if (switchBar.getParent() != contentParent) {
                if (!(switchBar.getParent() instanceof ViewGroup)) {
                    return;
                }
                ViewGroup switchParent = (ViewGroup) switchBar.getParent();
                int contentIndex = contentParent.indexOfChild(content);
                ViewGroup.LayoutParams panelParams = content.getLayoutParams();
                LinearLayout.LayoutParams switchParams =
                        new LinearLayout.LayoutParams(switchBar.getLayoutParams());
                switchParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
                switchParams.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                switchParams.weight = 0;

                LinearLayout column = new LinearLayout(activity);
                column.setOrientation(LinearLayout.VERTICAL);
                switchParent.removeView(switchBar);
                contentParent.removeView(content);
                column.addView(switchBar, switchParams);
                column.addView(content, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                contentParent.addView(column, contentIndex, panelParams);
                XposedBridge.log(TAG + ": switch bar moved into right panel");
            }

            Object viewObj = safeCall(fragment, "getView");
            if (!(viewObj instanceof View)) {
                return;
            }
            View fragmentView = (View) viewObj;
            int titleId = activity.getResources().getIdentifier(
                    "title_container", "id", "com.android.settings");
            View emptyTitle = titleId == 0 ? null : fragmentView.findViewById(titleId);
            if (emptyTitle == null) {
                int textId = activity.getResources().getIdentifier(
                        "tv_title", "id", "com.android.settings");
                View title = textId == 0 ? null : fragmentView.findViewById(textId);
                if (title != null && title.getParent() instanceof ViewGroup) {
                    ViewGroup header = (ViewGroup) title.getParent();
                    if (header != fragmentView
                            && header.findViewById(android.R.id.list_container) == null) {
                        emptyTitle = header;
                    }
                }
            }
            if (emptyTitle != null) {
                emptyTitle.setVisibility(View.GONE);
            }

            View list = fragmentView.findViewById(android.R.id.list_container);
            if (list != null && list.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams params =
                        (ViewGroup.MarginLayoutParams) list.getLayoutParams();
                if (params.topMargin != 0) {
                    params.topMargin = 0;
                    list.setLayoutParams(params);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fit switch bar failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static boolean isZybSettingsHost(Object host) {
        if (host == null) {
            return false;
        }
        for (Class<?> type = host.getClass(); type != null; type = type.getSuperclass()) {
            String name = type.getName();
            if ("com.android.settings.ZybSettings".equals(name)
                    || "com.android.settings.zyb.ZybSettings".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static Object getHostSwitchBar(Object host) {
        try {
            java.lang.reflect.Method getter = host.getClass().getMethod("getSwitchBar");
            Object bar = getter.invoke(host);
            if (bar != null) {
                return bar;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object bar = getObjectFieldDeep(host, "mMainSwitch");
            if (bar != null) {
                return bar;
            }
        } catch (Throwable ignored) {
        }
        if (host instanceof Activity) {
            Activity activity = (Activity) host;
            int id = activity.getResources().getIdentifier(
                    "switch_bar", "id", "com.android.settings");
            if (id != 0) {
                return activity.findViewById(id);
            }
        }
        return null;
    }

    private static void applyTitle(Object switchBar, Context context, String titleResource) {
        try {
            int id = context.getResources().getIdentifier(
                    titleResource, "string", "com.android.settings");
            if (id == 0) {
                return;
            }
            switchBar.getClass().getMethod("setTitle", CharSequence.class)
                    .invoke(switchBar, context.getString(id));
        } catch (Throwable ignored) {
        }
    }

    private static Object safeCall(Object instance, String method) {
        if (instance == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = findMethodDeep(instance.getClass(), method);
            if (m == null) {
                return null;
            }
            m.setAccessible(true);
            return m.invoke(instance);
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.lang.reflect.Method findMethodDeep(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Object getObjectFieldDeep(Object instance, String name) throws Exception {
        Class<?> type = instance.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(instance);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(Object instance, String name, Object value) throws Exception {
        Class<?> type = instance.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(instance, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /** 跳过 `onActivityCreated` 时补上 `super` 的效果（`mCalled = true`）。 */
    private static void markSuperCalled(Object fragment) {
        try {
            setField(fragment, "mCalled", Boolean.TRUE);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": mark mCalled failed: " + t);
        }
    }
}
