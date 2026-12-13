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

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 兼容层：让 AOSP 原生页面能在厂商的 ZybSettings 宿主里跑起来。
 *
 * <p>两个坑：
 *
 * <ol>
 *   <li><b>SwitchBar 为 null</b>。`SettingsActivity.onCreate` 只在 `mIsShowingDashboard` 分支里
 *       `findViewById(R.id.switch_bar)` 赋给 `mMainSwitch`；ZybSettings 自己 setContentView，
 *       走不到那个分支，于是 `mMainSwitch` 永远是 null。而 `LocationSettings.onActivityCreated()`
 *       直接 `getSwitchBar().setTitle(...)`，一进「位置信息」就 NPE 闪退。
 *       其实布局 `zyb_settings_main_prefs.xml` 里就有 `@id/switch_bar`，从视图树上捞回来即可。</li>
 *
 *   <li><b>DashboardFragment 的控制器表没填满</b>（电池 / 存储闪退的真正原因）。
 *       `DashboardFragment.onAttach()` 里把 `createPreferenceControllers()` 和 xml 里的 controller
 *       都塞进了 `mControllers`，但只把前者注册进 `mPreferenceControllers`（Map）。
 *       厂商裁剪时把「遍历 mControllers 逐个注册」那段删了，于是 xml 声明的 controller
 *       （`BatteryHeaderPreferenceController` / `StorageSelectionPreferenceController` …）
 *       永远查不到。`PowerUsageSummary.onAttach()` 里 `use(BatteryHeaderPreferenceController.class)`
 *       返回 null，紧接着 `.setActivity()` 就是 NPE。</li>
 *
 *   <li><b>LocationSettings 的 mExt 是 null</b>。MTK 定制版在 `onActivityCreated()` 里调
 *       `mExt.customizeAGPRS(getPreferenceScreen())`，而 `mExt` 这个 static 字段的初始化
 *       被裁掉了，于是「位置信息」一进去就 NPE。这里补一个空实现顶上。</li>
 *
 *   <li><b>进程级兜底</b>。`switchToFragment()` 最后会同步调 `executePendingTransactions()`，
 *       fragment 的 onCreate / onCreateView 都在这里面跑，任何 NPE 都会一路抛到主线程，
 *       把整个设置进程带走。这里 hook `Thread.dispatchUncaughtException` 兜住异常：
 *       记完整堆栈 + 不再闪退。（注意：不要在 FragmentManager 内部 hook 里调
 *       `invokeOriginalMethod`，那样会递归回自己，直接 ANR。）</li>
 * </ol>
 */
public final class CompatHook {

    private static final String CLS_SETTINGS_ACTIVITY = "com.android.settings.SettingsActivity";
    private static final String CLS_FM_IMPL = "androidx.fragment.app.FragmentManagerImpl";
    private static final String CLS_DASHBOARD = "com.android.settings.dashboard.DashboardFragment";
    private static final String CLS_LOCATION = "com.android.settings.location.LocationSettings";
    private static final String CLS_MISC_EXT = "com.mediatek.settings.ext.ISettingsMiscExt";

    private CompatHook() {
    }

    public static void install(ClassLoader cl) {
        hookSwitchBar(cl);
        hookDashboardControllers(cl);
        hookLocationExt(cl);
        hookFragmentArgs(cl);
        hookBatteryPage(cl);
        hookInnerFragmentHost(cl);
        hookUncaught();
    }

    // ------------------------------------------------------------------ 二级页宿主

    /**
     * 二级页面的正确宿主：`SettingsActivity`。
     *
     * <p>这台 ROM 的类层级是
     * `ZybSettings extends SettingsBaseActivity`、`SubSettings extends ZybSettings`、
     * 而 `SettingsActivity extends SettingsBaseActivity` —— 三者是**兄弟**，谁也不继承谁。
     * 但 AOSP 的原生页面里到处写着 `(SettingsActivity) getActivity()`
     * （全 APK 共 30 处，电池页是其中之一），一旦被挂在 ZybSettings 里就必然
     * `ClassCastException`，主线程直接崩：表现就是「点二级菜单闪退」。
     *
     * <p>强转拦不住（`checkcast` 是虚拟机指令，Xposed 改不了），唯一的稳妥做法是
     * **别把这类页面挂在 ZybSettings 上**：改由真正的 `SettingsActivity` 承载。
     * 它本身就是 AOSP 的二级页容器（`launchSettingFragment` →
     * `switchToFragment(类名, args, …)`，可加载任意 Fragment），
     * 所以同一个 Intent 丢过去，页面照常打开、强转自然成立、后续层级也一路正常。
     */
    /**
     * dashboard 类页面在 ROM 里可能有自己的专用宿主 Activity
     * （`Settings$XxxDashboardActivity`，都是 `SettingsActivity` 的子类）。
     *
     * <p>为什么必须用它们：二级页的跳转是这个形状——
     * `Intent(ACTION_MAIN) + FLAG_ACTIVITY_NEW_TASK + cmp=<宿主类>`
     * （真机日志：`START u0 {act=android.intent.action.MAIN flg=0x10000000
     * cmp=com.android.settings/.SettingsActivity (has extras)}`）。
     * 如果宿主本身就是 `SettingsActivity`、而且它正好是所在任务栈的**根**，
     * 这个 NEW_TASK 启动会被系统判成「任务已经存在」：不新建实例，
     * 只把任务提到前台并把 Intent 交给根 Activity 的 `onNewIntent`。
     * AOSP 的 `SettingsActivity.onNewIntent` 是空实现，什么都不做——
     * 于是「无线调试」「快捷设置开发者图块」这类二级页点了毫无反应，
     * 也就是用户说的「无法点击」（`dumpsys activity` 里 `launchCount` 始终是 1，
     * 栈里也没有新记录，可复现）。
     *
     * <p>换成 ROM 自带的专用 Activity 当根之后，二级页的目标类不再是根 Activity，
     * 系统就会正常新建实例压栈（真机已验证：无线调试页、快捷设置图块页都能打开，
     * 返回也能一层层退回开发者选项）。
     */
    private static final java.util.HashMap<String, String> DEDICATED_HOST =
            new java.util.HashMap<>();

    static {
        DEDICATED_HOST.put(
                "com.android.settings.development.DevelopmentSettingsDashboardFragment",
                "com.android.settings.Settings$DevelopmentSettingsDashboardActivity");
    }

    /** 统一构造「把某个二级页交给谁承载」的 Intent，三处路由共用。 */
    private static android.content.Intent buildHostIntent(Activity host, String fragmentName,
            android.content.Intent base, Bundle args, int titleRes, CharSequence title) {
        android.content.Intent out = base == null
                ? new android.content.Intent() : new android.content.Intent(base);
        String dedicated = DEDICATED_HOST.get(fragmentName);
        if (dedicated != null) {
            out.setClassName(host.getPackageName(), dedicated);
            // 专用宿主自己就会加载对应的 dashboard，把「加载哪个 Fragment」的指令去掉，
            // 免得跟它的默认内容打架
            out.removeExtra(":settings:show_fragment");
            out.removeExtra(":settings:show_fragment_title_resid");
            out.removeExtra(":settings:show_fragment_title");
            out.putExtra(":settings:show_fragment_as_subsetting", true);
            return out;
        }
        out.setClassName(host.getPackageName(), "com.android.settings.SettingsActivity");
        out.putExtra(":settings:show_fragment", fragmentName);
        // 二级页在新 Activity 里应显示返回箭头
        out.putExtra(":settings:show_fragment_as_subsetting", true);
        if (args != null) {
            out.putExtra(":settings:show_fragment_args", args);
        }
        if (titleRes != 0) {
            out.putExtra(":settings:show_fragment_title_resid", titleRes);
        }
        if (title != null) {
            out.putExtra(":settings:show_fragment_title", title);
        }
        return out;
    }

    private static void hookInnerFragmentHost(ClassLoader cl) {
        final java.util.HashSet<String> risky = new java.util.HashSet<>();
        String[] names = {
                "AllInOneTetherSettings",
                "accessibility.ToggleFeaturePreferenceFragment",
                "applications.AppInfoBase",
                "applications.ProcessStatsUi",
                "applications.specialaccess.notificationaccess.NotificationAccessDetails",
                "backup.ToggleBackupSettingFragment",
                "biometrics.face.FaceSettings",
                "connecteddevice.BluetoothDashboardFragment",
                "dashboard.profileselector.ProfileSelectLocationFragment",
                "datausage.DataSaverSummary",
                "deletionhelper.AutomaticStorageManagerSettings",
                "development.DevelopmentSettingsDashboardFragment",
                "development.WirelessDebuggingFragment",
                "development.graphicsdriver.GraphicsDriverDashboard",
                "display.SmartAutoRotatePreferenceFragment",
                "fuelgauge.AdvancedPowerUsageDetail",
                "fuelgauge.PowerUsageAdvanced",
                "fuelgauge.PowerUsageSummary",
                "fuelgauge.SmartBatterySettings",
                "fuelgauge.batterytip.BatteryTipDialogFragment",
                "inputmethod.SpellCheckersSettings",
                "location.LocationSettings",
                "nfc.AndroidBeam",
                "print.PrintServiceSettingsFragment",
                "security.CryptKeeperSettings",
                "security.ScreenPinningSettings",
                "users.UserSettings",
                "wifi.WifiSettings",
                "wifi.calling.WifiCallingSettingsForSub",
                "wifi.tether.WifiTetherSettings",
        };
        for (String n : names) {
            risky.add("com.android.settings." + n);
        }
        try {
            XposedHelpers.findAndHookMethod(
                    SettingsRef.real(cl, "com.android.settings.ZybSettings"), cl,
                    "launchInnerSettingFragment", android.content.Intent.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                android.content.Intent in =
                                        (android.content.Intent) param.args[0];
                                Object nameObj = XposedHelpers.callMethod(
                                        param.thisObject, "getInitialFragmentName", in);
                                if (!(nameObj instanceof String)) {
                                    return;
                                }
                                String name = (String) nameObj;
                                if (!risky.contains(name)) {
                                    return;
                                }
                                Activity host = (Activity) param.thisObject;
                                android.content.Intent out =
                                        buildHostIntent(host, name, in, null, 0, null);
                                host.startActivity(out);
                                // 原方法整个跳过：不再往 ZybSettings 里塞这个 Fragment
                                SafeHook.setResult(param, null);
                                XposedBridge.log("SettingsEnhance: 二级页改由 "
                                        + out.getComponent().getClassName() + " 承载: " + name);
                            } catch (Throwable t) {
                                // 路由失败就退回原逻辑，最多是原来的闪退，不会更糟
                                XposedBridge.log("SettingsEnhance: 二级页路由失败: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: inner fragment host hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook inner fragment host failed: " + t);
        }
        // 侧边栏点击走的是另一条路径：`launchSettingFragment(String, Intent)`
        // （intent 里没有 :settings:show_fragment 时由 onNewIntent 调用），
        // 同样需要按「会强转的页面」分流到 SettingsActivity。
        try {
            XposedHelpers.findAndHookMethod(
                    SettingsRef.real(cl, "com.android.settings.ZybSettings"), cl,
                    "launchSettingFragment", String.class, android.content.Intent.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                Object nameObj = param.args[0];
                                if (!(nameObj instanceof String)) {
                                    return;
                                }
                                String name = (String) nameObj;
                                if (!risky.contains(name)) {
                                    return;
                                }
                                Activity host = (Activity) param.thisObject;
                                android.content.Intent in =
                                        (android.content.Intent) param.args[1];
                                android.content.Intent out =
                                        buildHostIntent(host, name, in, null, 0, null);
                                host.startActivity(out);
                                SafeHook.setResult(param, null);
                                XposedBridge.log("SettingsEnhance: 侧边栏页改由 "
                                        + out.getComponent().getClassName() + " 承载: " + name);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: 侧边栏路由失败: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: sidebar fragment host hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook sidebar fragment host failed: " + t);
        }
        // 侧边栏真正落点：ZybSettings 的头部列表点击后直接调
        // `switchToFragment(类名, args, …)`（ZybSettings.java:390），
        // 不经过上面两个方法，所以这里必须再挂一次。
        try {
            XposedHelpers.findAndHookMethod(
                    SettingsRef.real(cl, "com.android.settings.ZybSettings"), cl,
                    "switchToFragment", String.class, Bundle.class, boolean.class,
                    int.class, CharSequence.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                Object nameObj = param.args[0];
                                if (!(nameObj instanceof String)) {
                                    return;
                                }
                                String name = (String) nameObj;
                                if (!risky.contains(name)) {
                                    return;
                                }
                                Activity host = (Activity) param.thisObject;
                                Bundle args = param.args[1] instanceof Bundle
                                        ? (Bundle) param.args[1] : null;
                                int titleRes = param.args[3] instanceof Integer
                                        ? (Integer) param.args[3] : 0;
                                CharSequence title = param.args[4] instanceof CharSequence
                                        ? (CharSequence) param.args[4] : null;
                                android.content.Intent out =
                                        buildHostIntent(host, name, null, args, titleRes, title);
                                host.startActivity(out);
                                SafeHook.setResult(param, null);
                                XposedBridge.log("SettingsEnhance: 侧边栏 switchToFragment 改由 "
                                        + out.getComponent().getClassName() + " 承载: " + name);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: switchToFragment 路由失败: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: switchToFragment host hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook switchToFragment failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 空 bundle

    /**
     * 侧边栏跳转传的 bundle 是 null，于是 `getArguments()` 返回 null。
     * AOSP 页面里大量 `getArguments().getXxx(...)` 是没做判空的（从 SettingsActivity
     * 正常启动时至少会有一个空 Bundle），这里统一补上，让行为贴近原生启动路径。
     */
    private static void hookFragmentArgs(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    SettingsRef.real(cl, "com.android.settings.ZybSettings"), cl);
            XposedHelpers.findAndHookMethod(cls, "switchToFragment", String.class, Bundle.class,
                    boolean.class, int.class, CharSequence.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (param.args[1] == null) {
                                param.args[1] = new Bundle();
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: fragment args hook failed: " + t);
        }
        // SettingsActivity 是另一条路径：从「系统」页点「开发者选项」走的就是它。
        // 它的 switchToFragment 同样可能传 null 的 Bundle，
        // 导致 fragment 里 getArguments().getXxx() 直接 NPE——
        // 异常被进程级兜底吞掉后 Activity 停在半初始化，系统随即 finish，
        // 表现就是「闪一下、然后向上滑退回」。
        try {
            Class<?> sa = XposedHelpers.findClass("com.android.settings.SettingsActivity", cl);
            XposedHelpers.findAndHookMethod(sa, "switchToFragment", String.class, Bundle.class,
                    boolean.class, int.class, CharSequence.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (param.args[1] == null) {
                                param.args[1] = new Bundle();
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: SettingsActivity args hook failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 电池页

    /** 电池页 onAttach 替换时的重入标记（见 {@link #hookBatteryPage} 里的说明）。 */
    private static final ThreadLocal<Boolean> sBatteryAttachGuard = new ThreadLocal<>();

    /**
     * 修「设置 → 电池」闪退/无响应。
     *
     * <p>根因（真机异常栈已确认）：
     * <pre>
     * Caused by: java.lang.ClassCastException:
     *   com.android.settings.ZybSettings cannot be cast to com.android.settings.SettingsActivity
     *   at com.android.settings.fuelgauge.PowerUsageSummary.onAttach(PowerUsageSummary.java:99)
     * </pre>
     * 厂商的宿主 Activity 是 `ZybSettings`（不是 AOSP 的 `SettingsActivity`），
     * 而 `PowerUsageSummary.onAttach` 第一行就 `(SettingsActivity) getActivity()` 强转。
     * 这个异常被 {@link #hookUncaught} 吞掉后，主线程的 `Looper.loop()` 直接返回、
     * 进程停在 `DestroyJavaVM` 等非守护线程——窗口还在、没人处理输入，
     * 表现就是「设置无响应」（ANR 抓到的主线程栈正是 DestroyJavaVM）。
     *
     * <p>这里的修法是把 `onAttach` 整体替换成等价实现，只把强转放宽成 `Activity`：
     * 先反射调用父类 `DashboardFragment.onAttach`（顺带触发 {@link #registerControllers}
     * 补齐 controller 表），再按原逻辑把两个 controller 挂上去。
     *
     * <p>唯一做不到的是 `BatteryTipPreferenceController.setActivity(SettingsActivity)`：
     * 参数类型写死成 SettingsActivity，宿主给不了，这部分跳过——只影响
     * 「电池建议卡片」里的跳转，不影响页面打开和电量展示。
     */
    private static void hookBatteryPage(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.settings.fuelgauge.PowerUsageSummary", cl);
            XposedHelpers.findAndHookMethod(cls, "onAttach", Context.class, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    // 重入判定：下面 attachBatterySummary 会反射 invoke 父类实现，
                    // 而反射是**虚方法分派**，会再次进到本 hook（上一版就是在这里
                    // 无限递归 → StackOverflowError）。
                    // 内层必须「什么都不做」：让原方法本体真跑一遍，它第一句
                    // super.onAttach 才是 DashboardFragment 的初始化（补 controller 表），
                    // 第二句才是那个必定抛 CCE 的强转；那个 CCE 由外层捕获后忽略。
                    if (Boolean.TRUE.equals(sBatteryAttachGuard.get())) {
                        return;
                    }
                    // 宿主本身就是 SettingsActivity（二级页已改由它承载）时，
                    // 原实现那句强转完全合法，直接放行跑原生逻辑，不需要我们代劳。
                    try {
                        Object act = XposedHelpers.callMethod(param.thisObject, "getActivity");
                        if (act != null && act.getClass().getName()
                                .equals("com.android.settings.SettingsActivity")) {
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                    sBatteryAttachGuard.set(Boolean.TRUE);
                    try {
                        attachBatterySummary(param);
                        // 原实现整体跳过：它那句强转必然抛 ClassCastException。
                        SafeHook.setResult(param, null);
                    } catch (Throwable t) {
                        // 替换失败就让原方法照常跑：宁可闪退，也不要停在一个
                        // 半初始化、主线程已死的僵尸进程里。
                        XposedBridge.log("SettingsEnhance: battery onAttach replace failed\n"
                                + android.util.Log.getStackTraceString(t));
                    } finally {
                        sBatteryAttachGuard.remove();
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: battery page hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: battery page hook failed: " + t);
        }
    }

    /** 等价于 PowerUsageSummary.onAttach，但 activity 不限定 SettingsActivity。 */
    private static void attachBatterySummary(XC_MethodHook.MethodHookParam param) throws Throwable {
        final Object fragment = param.thisObject;
        final Context context = (Context) param.args[0];
        ClassLoader cl = fragment.getClass().getClassLoader();

        // 1) 走一遍父类实现。注意反射调用是虚分派，实际进到的是被 hook 的
        //    PowerUsageSummary.onAttach 本体（内层已由 guard 放行）：
        //    super.onAttach(context) 正常完成 → 下一句 (SettingsActivity) getActivity()
        //    抛 CCE → 在这里捕获并忽略。super 已经跑完了，状态是完整的。
        Class<?> dashboard = XposedHelpers.findClass(
                "com.android.settings.dashboard.DashboardFragment", cl);
        Method superAttach = dashboard.getDeclaredMethod("onAttach", Context.class);
        superAttach.setAccessible(true);
        try {
            superAttach.invoke(fragment, context);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (!(cause instanceof ClassCastException)) {
                // 不是那句强转引起的，说明是别的问题：照旧上报，别掩盖
                throw e;
            }
            // 就是 (SettingsActivity) getActivity()，按预期忽略
        }

        Object activity = XposedHelpers.callMethod(fragment, "getActivity");

        // 2) 电池头部 controller
        Class<?> headerCls = XposedHelpers.findClass(
                "com.android.settings.fuelgauge.BatteryHeaderPreferenceController", cl);
        Object header = XposedHelpers.callMethod(fragment, "use", headerCls);
        if (header == null) {
            // controller 表没补上时兜底自建（key 与 power_usage_summary.xml 一致）
            header = XposedHelpers.newInstance(headerCls, context, "battery_header");
        }
        XposedHelpers.setObjectField(fragment, "mBatteryHeaderPreferenceController", header);
        XposedHelpers.callMethod(header, "setActivity", activity);
        XposedHelpers.callMethod(header, "setFragment", fragment);
        XposedHelpers.callMethod(header, "setLifecycle",
                XposedHelpers.callMethod(fragment, "getSettingsLifecycle"));

        // 3) 电池建议 controller（setActivity 只能收 SettingsActivity，跳过）
        Class<?> tipCls = XposedHelpers.findClass(
                "com.android.settings.fuelgauge.batterytip.BatteryTipPreferenceController", cl);
        Object tip = XposedHelpers.callMethod(fragment, "use", tipCls);
        if (tip == null) {
            tip = XposedHelpers.newInstance(tipCls, context, "battery_tip");
        }
        XposedHelpers.setObjectField(fragment, "mBatteryTipPreferenceController", tip);
        XposedHelpers.callMethod(tip, "setFragment", fragment);
        try {
            Class<?> listenerCls = XposedHelpers.findClass(
                    "com.android.settings.fuelgauge.batterytip.BatteryTipPreferenceController"
                            + "$BatteryTipListener", cl);
            Object listener = Proxy.newProxyInstance(cl, new Class<?>[]{listenerCls},
                    new BatteryTipForwarder(fragment));
            XposedHelpers.callMethod(tip, "setBatteryTipListener", listener);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: battery tip listener skipped: " + t);
        }
        XposedBridge.log("SettingsEnhance: battery onAttach replaced (host="
                + (activity == null ? "null" : activity.getClass().getSimpleName()) + ")");
    }

    /** 把 BatteryTipListener 回调转给 PowerUsageSummary.onBatteryTipHandled。 */
    private static final class BatteryTipForwarder implements InvocationHandler {
        private final Object mTarget;

        BatteryTipForwarder(Object target) {
            mTarget = target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                String name = method.getName();
                if ("toString".equals(name)) {
                    return "SettingsEnhanceBatteryTipListener";
                }
                if ("hashCode".equals(name)) {
                    return System.identityHashCode(proxy);
                }
                if ("equals".equals(name)) {
                    return proxy == (args == null ? null : args[0]);
                }
                return null;
            }
            if ("onBatteryTipHandled".equals(method.getName()) && args != null
                    && args.length == 1) {
                try {
                    XposedHelpers.callMethod(mTarget, "onBatteryTipHandled", args[0]);
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: onBatteryTipHandled failed: " + t);
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ 进程级兜底

    /**
     * 最后一道防线：fragment 之外的异常（Loader 后台线程、Handler 回调）不会经过
     * executePendingTransactions，只能在这里拦。吞掉异常，让设置进程活着，
     * 同时把完整堆栈写进 LSPosed 日志，并在屏幕上弹一句异常摘要——
     * 没有日志工具也能直接看到是哪一行崩的。
     */
    private static void hookUncaught() {
        try {
            XposedHelpers.findAndHookMethod(Thread.class, "dispatchUncaughtException",
                    Throwable.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            Throwable t = (Throwable) param.args[0];
                            if (t == null || t instanceof OutOfMemoryError) {
                                return;
                            }
                            // 主线程绝对不能吞：dispatchUncaughtException 返回后
                            // Looper.loop() 会直接结束，进程挂在 DestroyJavaVM 等非守护线程，
                            // 窗口还在但没人收输入 → 用户看到的是「设置无响应」，
                            // 比闪退更难恢复（真机 ANR 栈已证实）。
                            // 交给系统默认处理：进程重启，至少能继续用。
                            if (isMainThread()) {
                                XposedBridge.log("SettingsEnhance: uncaught on main thread,"
                                        + " let it crash\n" + android.util.Log.getStackTraceString(t));
                                return;
                            }
                            // 同一处异常可能每帧都抛，日志和 Toast 都必须限流，
                            // 否则光弹 Toast 就能把主线程刷死（表现就是「卡死」）
                            String signature = signatureOf(t);
                            if (shouldReport(signature)) {
                                XposedBridge.log("SettingsEnhance: uncaught exception\n"
                                        + android.util.Log.getStackTraceString(t));
                                toastCrash(t);
                            }
                            SafeHook.setResult(param, null);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: uncaught hook failed: " + t);
        }
    }

    /** 当前线程是不是主线程（主线程的 Looper 一旦退出，整个进程就成了僵尸）。 */
    private static boolean isMainThread() {
        try {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable t) {
            return "main".equals(Thread.currentThread().getName());
        }
    }

    /** 用「异常类 + 顶层栈帧」当签名，用来识别是不是同一个坑反复抛。 */
    private static String signatureOf(Throwable t) {
        StackTraceElement[] frames = t.getStackTrace();
        if (frames.length == 0) {
            return t.getClass().getName();
        }
        return t.getClass().getName() + "@" + frames[0].getClassName()
                + "." + frames[0].getMethodName() + ":" + frames[0].getLineNumber();
    }

    private static String sLastSignature;
    private static long sLastReportAt;
    private static int sRepeatCount;

    /** 同一签名 3 秒内只报一次；连续出现就累计次数，避免刷屏。 */
    private static boolean shouldReport(String signature) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (signature.equals(sLastSignature) && now - sLastReportAt < 3000) {
            sRepeatCount++;
            return false;
        }
        if (sRepeatCount > 0) {
            XposedBridge.log("SettingsEnhance: previous exception repeated "
                    + sRepeatCount + " more times");
            sRepeatCount = 0;
        }
        sLastSignature = signature;
        sLastReportAt = now;
        return true;
    }

    /** 把异常摘要弹出来（异常类 + 前 3 个栈帧），方便一眼定位。 */
    private static void toastCrash(final Throwable t) {
        try {
            final Context ctx = appContext();
            if (ctx == null) {
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) {
                String msg = t.getMessage();
                sb.append(": ").append(msg.length() > 90 ? msg.substring(0, 90) : msg);
            }
            StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < frames.length && i < 3; i++) {
                StackTraceElement f = frames[i];
                sb.append('\n').append(f.getClassName()
                        .substring(f.getClassName().lastIndexOf('.') + 1))
                        .append('.').append(f.getMethodName())
                        .append(':').append(f.getLineNumber());
            }
            final String text = sb.toString();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(ctx, text, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static Context appContext() {
        try {
            Class<?> cls = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(cls, "currentApplication");
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ SwitchBar

    private static void hookSwitchBar(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(CLS_SETTINGS_ACTIVITY, cl);
            XposedHelpers.findAndHookMethod(cls, "getSwitchBar", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object self = param.thisObject;
                    if (!(self instanceof Activity)) {
                        return;
                    }
                    Activity activity = (Activity) self;
                    // 原字段可能指向第一次 setContentView 的旧布局，那种 bar 已经 detach，
                    // show()/setChecked() 会作用在不在视图树上的 view，进而触发状态错乱
                    Object result = param.getResult();
                    if (result instanceof View && ((View) result).isAttachedToWindow()) {
                        return;
                    }
                    try {
                        int id = Res.id(activity, "id", "switch_bar");
                        if (id == 0) {
                            return;
                        }
                        View bar = activity.findViewById(id);
                        if (bar == null) {
                            return;
                        }
                        XposedHelpers.setObjectField(activity, "mMainSwitch", bar);
                        SafeHook.setResult(param, bar);
                        XposedBridge.log("SettingsEnhance: switch bar rebound for "
                                + activity.getClass().getName());
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: switch bar fix failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: switch bar hook failed: " + t);
        }
    }

    // ------------------------------------------------------------------ DashboardFragment 控制器表

    private static void hookDashboardControllers(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(CLS_DASHBOARD, cl);
            XposedHelpers.findAndHookMethod(cls, "onAttach", Context.class, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        registerControllers(param.thisObject);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: register controllers failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: dashboard controllers hook failed: " + t);
        }
    }

    /**
     * 把 mControllers（List）里还没注册的 controller 补进 mPreferenceControllers（Map）。
     *
     * <p>时机很关键：hook 的是父类 `DashboardFragment.onAttach()` 的 after，此时 `mControllers`
     * 已经填好（createPreferenceControllers + xml），而子类 `onAttach()` 里的 `use(...)`
     * 还没执行，正好赶在前面。
     */
    @SuppressWarnings("unchecked")
    private static void registerControllers(Object fragment) {
        Object rawControllers = XposedHelpers.getObjectField(fragment, "mControllers");
        if (!(rawControllers instanceof List)) {
            return;
        }
        Object rawMap = XposedHelpers.getObjectField(fragment, "mPreferenceControllers");
        if (!(rawMap instanceof Map)) {
            return;
        }
        Map<Object, Object> map = (Map<Object, Object>) rawMap;
        int added = 0;
        for (Object controller : (List<?>) rawControllers) {
            if (controller == null) {
                continue;
            }
            Class<?> key = controller.getClass();
            Object existing = map.get(key);
            List<Object> list;
            if (existing instanceof List) {
                list = (List<Object>) existing;
            } else {
                list = new ArrayList<>();
                map.put(key, list);
            }
            if (!list.contains(controller)) {
                list.add(controller);
                added++;
            }
        }
        if (added > 0) {
            XposedBridge.log("SettingsEnhance: registered " + added + " controllers for "
                    + fragment.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ LocationSettings 的 mExt

    private static void hookLocationExt(ClassLoader cl) {
        try {
            final Class<?> locationCls = XposedHelpers.findClass(CLS_LOCATION, cl);
            final Class<?> extCls = XposedHelpers.findClass(CLS_MISC_EXT, cl);
            XposedHelpers.findAndHookMethod(locationCls, "onActivityCreated", Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (XposedHelpers.getStaticObjectField(locationCls, "mExt") != null) {
                                    return;
                                }
                                Object stub = Proxy.newProxyInstance(extCls.getClassLoader(),
                                        new Class<?>[]{extCls}, new ExtDefaults());
                                XposedHelpers.setStaticObjectField(locationCls, "mExt", stub);
                                XposedBridge.log("SettingsEnhance: filled empty ISettingsMiscExt");
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: location ext fix failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: location ext hook failed: " + t);
        }
    }

    /** ISettingsMiscExt 的空实现：所有方法返回类型默认值，不做任何定制。 */
    private static final class ExtDefaults implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == char.class) {
                return (char) 0;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == short.class) {
                return (short) 0;
            }
            return null;
        }
    }

}
