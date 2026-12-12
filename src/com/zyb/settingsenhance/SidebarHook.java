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
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 侧边栏改造：
 *  1. 顶部插入「搜索」（结果直接显示在右侧，不跳全屏）
 *  2. 「锁屏密码」→「安全」（原生 SecuritySettings）
 *  3. 「关于设备」→ 原生 MyDeviceInfoFragment（带头像）
 *  4. 「应用与存储」→ 原生 AppDashboardFragment
 *  5. 按 AOSP 顶层顺序重排，并补齐 AOSP 有、作业帮没有的入口
 *     （通知 / 电池 / 存储 / 隐私 / 位置信息 / 账号 / 语言和输入法 / 用户 / 特殊应用权限 / 无障碍 / 系统）
 *  6. 可隐藏「用户手册」「问题反馈」
 *  7. 所有图标换成原生图标
 *  8. 取消「开发者选项」侧边栏（页面本身仍可从搜索进入）
 *
 * 只改 UI：点击仍然是走厂商自己的 switchToFragment，不新增/删除任何系统能力。
 */
public final class SidebarHook {

    public static final String TAG_SEARCH = "com.zyb.settingsenhance.SEARCH";

    /** 「其他」二级菜单的标题（覆盖厂商的「功能设置」） */
    public static final String EXTRA_TITLE = "其他";

    private static final String CLS_HEAD_LIST = "com.android.settings.zyb.ui.ZybHeadList";
    private static final String CLS_HEADER = "com.android.settings.zyb.ui.ZybSettingsHeader";
    private static final String CLS_ADAPTER = "com.android.settings.zyb.ui.ZybRecyclerViewAdapter";
    private static final String CLS_ZYB_SETTINGS = "com.android.settings.ZybSettings";

    /** 当前设备上 ZybSettings 的真实类名（4.0 / 4.0.1 不一样），install 时填。 */
    private static volatile String sZybSettings = CLS_ZYB_SETTINGS;

    /**
     * 运行时拿到的 fragment 名和模块里的常量比。
     *
     * <p>4.0.1 把一部分类挪了包，侧边栏读出来的是新名字，直接比永远不相等，
     * 所以先归一成 4.0 的写法再比。
     */
    private static boolean fragIs(String actual, String expected) {
        return expected.equals(SettingsRef.canonical(actual));
    }

    // 厂商原始条目
    private static final String FRAG_NUMERIC = "com.zuoyebang.iot.pad.lib.unlock.MainNumericFragment";
    private static final String FRAG_ZYB_ABOUT = "com.android.settings.zyb.ZybMyDeviceInfoFragment";
    private static final String FRAG_MANAGE_APPS =
            "com.android.settings.applications.manageapplications.ManageApplications";

    private static final String FRAG_WIFI = "com.android.settings.network.NetworkProviderSettings";
    private static final String FRAG_BT =
            "com.android.settings.connecteddevice.ConnectedDeviceDashboardFragment";
    private static final String FRAG_DISPLAY = "com.android.settings.DisplaySettings";
    private static final String FRAG_SOUND = "com.android.settings.notification.SoundSettings";
    private static final String FRAG_DATETIME = "com.android.settings.datetime.DateTimeSettings";
    private static final String FRAG_NAV =
            "com.android.settings.gestures.SystemNavigationGestureSettings";
    private static final String FRAG_GESTURE = "com.android.settings.gestures.GestureSettings";
    private static final String FRAG_APP_INFO =
            "com.android.settings.applications.appinfo.AppInfoDashboardFragment";

    // 厂商页面（本 APK 里没有等价的原生 Fragment，只能换图标）
    private static final String FRAG_ZYB_WALLPAPER =
            "com.zuoyebang.iot.pad.lib.wallpaper.WallpaperHomeFragment";
    private static final String FRAG_ZYB_FUNCTION =
            "com.android.settings.zyb.header.ZybDisplayFunctionFragment";
    private static final String FRAG_ZYB_POWER = "com.android.settings.zyb.ZybPowerSaveModeFragment";
    private static final String FRAG_ZYB_OTA =
            "com.zuoyebang.iot.pad.lib.ota.fragment.MainOTAFragment";
    private static final String FRAG_ZYB_WEB = "com.android.settings.zyb.ZybWebViewActivity";
    private static final String FRAG_ZYB_FEEDBACK =
            "com.zuoyebang.iot.pad.lib.feedback.ui.fragment.FeedbackHomeFragment";

    // 原生页面
    public static final String FRAG_SECURITY = "com.android.settings.security.SecuritySettings";
    public static final String FRAG_ACCESSIBILITY =
            "com.android.settings.accessibility.AccessibilitySettings";
    public static final String FRAG_SYSTEM =
            "com.android.settings.system.SystemDashboardFragment";
    public static final String FRAG_ABOUT_NATIVE =
            "com.android.settings.deviceinfo.aboutphone.MyDeviceInfoFragment";
    public static final String FRAG_DEV_OPTIONS =
            "com.android.settings.development.DevelopmentSettingsDashboardFragment";
    public static final String FRAG_APPS =
            "com.android.settings.applications.AppDashboardFragment";

    private static final String FRAG_NOTIFICATION =
            "com.android.settings.notification.ConfigureNotificationSettings";
    private static final String FRAG_BATTERY = "com.android.settings.fuelgauge.PowerUsageSummary";
    private static final String FRAG_STORAGE =
            "com.android.settings.deviceinfo.StorageDashboardFragment";
    private static final String FRAG_PRIVACY =
            "com.android.settings.privacy.PrivacyDashboardFragment";
    private static final String FRAG_LOCATION = "com.android.settings.location.LocationSettings";
    private static final String FRAG_ACCOUNTS =
            "com.android.settings.accounts.AccountDashboardFragment";
    private static final String FRAG_LANGUAGE =
            "com.android.settings.language.LanguageAndInputSettings";
    private static final String FRAG_USERS = "com.android.settings.users.UserSettings";
    private static final String FRAG_SPECIAL_ACCESS =
            "com.android.settings.applications.specialaccess.SpecialAccessSettings";

    /**
     * 一级菜单：只放 AOSP 顶层菜单里有的项（res/xml/top_level_settings.xml 的 android:order）。
     * 厂商专有页面 + AOSP 的「系统」二级项统一收进「其他」二级菜单（见 ExtraPage）。
     * 「其他」紧跟在「密码和账号」下面。
     */
    private static final String[] ORDER = {
            FRAG_WIFI,            // 网络和互联网
            FRAG_BT,              // 已连接的设备
            FRAG_APPS,            // 应用
            FRAG_NOTIFICATION,    // 通知
            FRAG_BATTERY,         // 电池
            FRAG_STORAGE,         // 存储
            FRAG_SOUND,           // 声音
            FRAG_DISPLAY,         // 显示与亮度
            FRAG_ZYB_WALLPAPER,   // 壁纸
            FRAG_SECURITY,        // 安全
            FRAG_PRIVACY,         // 隐私
            // 位置信息：厂商原始 16 项里就没有，LocationSettings 又硬性要求宿主是
            // SettingsActivity，加上学习机基本没有 GPS 模块，按要求直接移除。
            FRAG_ACCOUNTS,        // 密码和账号
            FRAG_ZYB_FUNCTION,    // 其他（二级菜单，内容由 ExtraPage 注入）
            FRAG_ACCESSIBILITY,   // 无障碍（按要求放在「其他」下面）
            FRAG_SYSTEM,          // 系统
            FRAG_ABOUT_NATIVE,    // 关于本机
    };

    private SidebarHook() {
    }

    public static void install(ClassLoader cl) {
        // 4.0 在 com.android.settings 根包，4.0.1 搬进了 com.android.settings.zyb
        sZybSettings = SettingsRef.real(cl, CLS_ZYB_SETTINGS);
        hookHeaderList(cl);
        hookAdapter(cl);
        hookItemClick(cl);
        hookIndexLookup(cl);
        hookBackPressed(cl);
        hookToggleFeature(cl);
        hookFaceSettings(cl);
    }

    // ------------------------------------------------------------------ 列表数据

    private static void hookHeaderList(ClassLoader cl) {
        Class<?> headList = XposedHelpers.findClass(CLS_HEAD_LIST, cl);
        XposedHelpers.findAndHookMethod(headList, "getZybSettingsHeaders", Context.class,
                new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        try {
                            Context ctx = (Context) param.args[0];
                            notifyLoaded(ctx);
                            List<?> origin = (List<?>) param.getResult();
                            SafeHook.setResult(param, buildHeaders(ctx, origin));
                        } catch (Throwable t) {
                            XposedBridge.log("SettingsEnhance: build headers failed: " + t);
                        }
                    }
                });
    }

    /** 每个进程只弹一次，用来一眼确认「模块到底加载没有」。 */
    private static boolean sNotified;

    private static void notifyLoaded(final Context ctx) {
        if (sNotified || ctx == null) {
            return;
        }
        sNotified = true;
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(ctx.getApplicationContext(),
                                "SettingsEnhance v" + BuildInfo.VERSION + " 已加载",
                                Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                }
            }, 600);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: notify failed: " + t);
        }
    }

    private static List<Object> buildHeaders(Context ctx, List<?> origin) {
        Config.refresh(ctx);
        Class<?> headerCls = XposedHelpers.findClass(CLS_HEADER, ctx.getClassLoader());
        List<Object> out = new ArrayList<>();

        // 搜索固定在最顶部（WLAN 之上）
        out.add(newHeader(headerCls, ctx, "search_settings", "ic_search_24dp", TAG_SEARCH));

        // 先把厂商条目规范化（换原生页面 + 换原生图标），保留插入顺序
        Map<String, Object> byFragment = new LinkedHashMap<>();
        if (origin != null) {
            for (Object header : origin) {
                String frag = (String) XposedHelpers.callMethod(header, "getFragmentName");
                if (frag == null) {
                    continue;
                }
                if (FRAG_ZYB_WEB.equals(frag) && Config.hideManual) {
                    continue;
                }
                if (FRAG_ZYB_FEEDBACK.equals(frag) && Config.hideFeedback) {
                    continue;
                }
                if (FRAG_NUMERIC.equals(frag)) {
                    // 密码 → 安全（原生）
                    frag = FRAG_SECURITY;
                    XposedHelpers.callMethod(header, "setFragmentName", FRAG_SECURITY);
                    XposedHelpers.callMethod(header, "setTitleResId",
                            Res.id(ctx, "string", "security_settings_title"));
                } else if (FRAG_ZYB_ABOUT.equals(frag)) {
                    frag = FRAG_ABOUT_NATIVE;
                    XposedHelpers.callMethod(header, "setFragmentName", FRAG_ABOUT_NATIVE);
                } else if (FRAG_MANAGE_APPS.equals(frag)) {
                    // 应用与存储 → 原生「应用」（原页面需要 args，从侧边栏进是空页）
                    frag = FRAG_APPS;
                    XposedHelpers.callMethod(header, "setFragmentName", FRAG_APPS);
                    XposedHelpers.callMethod(header, "setTitleResId",
                            Res.id(ctx, "string", "apps_dashboard_title"));
                }
                setIcon(ctx, header, iconFor(frag));
                byFragment.put(frag, header);
            }
        }

        if (!Config.extraPage) {
            // 开关关闭：保持厂商原顺序，只做「换原生页面 + 换图标」
            out.addAll(byFragment.values());
            return out;
        }

        // 按 AOSP 顺序输出，缺的补上新条目
        for (String fragment : ORDER) {
            Object existing = byFragment.remove(fragment);
            if (existing != null) {
                out.add(existing);
                continue;
            }
            Object created = createEntry(headerCls, ctx, fragment);
            if (created != null) {
                out.add(created);
            }
        }
        // 剩下的是厂商专有页 / AOSP 系统二级项，统一收进「其他」，不再占一级菜单
        if (!byFragment.isEmpty()) {
            XposedBridge.log("SettingsEnhance: moved to 其他: " + byFragment.keySet());
        }
        return out;
    }

    /** 补齐 AOSP 有、作业帮没有的侧边栏入口。 */
    private static Object createEntry(Class<?> headerCls, Context ctx, String fragment) {
        String title = titleFor(fragment);
        String icon = iconFor(fragment);
        if (title == null || icon == null) {
            return null;
        }
        int titleId = Res.id(ctx, "string", title);
        if (titleId == 0) {
            return null;
        }
        return newHeader(headerCls, ctx, title, icon, fragment);
    }

    private static String titleFor(String fragment) {
        if (FRAG_ACCESSIBILITY.equals(fragment)) {
            return "accessibility_settings";
        }
        if (FRAG_SYSTEM.equals(fragment)) {
            return "header_category_system";
        }
        if (FRAG_NOTIFICATION.equals(fragment)) {
            return "configure_notification_settings";
        }
        if (fragIs(fragment, FRAG_BATTERY)) {
            return "power_usage_summary_title";
        }
        if (FRAG_STORAGE.equals(fragment)) {
            return "storage_settings";
        }
        if (FRAG_PRIVACY.equals(fragment)) {
            return "privacy_dashboard_title";
        }
        if (FRAG_LOCATION.equals(fragment)) {
            return "location_settings_title";
        }
        if (FRAG_ACCOUNTS.equals(fragment)) {
            return "account_settings";
        }
        if (FRAG_LANGUAGE.equals(fragment)) {
            return "language_settings";
        }
        if (FRAG_USERS.equals(fragment)) {
            return "user_settings_title";
        }
        if (FRAG_SPECIAL_ACCESS.equals(fragment)) {
            return "special_access";
        }
        return null;
    }

    /** 原生图标映射（只列本 APK 里真实存在的 drawable）。 */
    private static String iconFor(String fragment) {
        if (fragment == null) {
            return null;
        }
        if (FRAG_WIFI.equals(fragment)) {
            return "ic_settings_wireless";
        }
        if (FRAG_BT.equals(fragment)) {
            // 原生包里没有 bluetooth 图标，绑定阶段用模块自带的图标顶上
            return null;
        }
        if (FRAG_APPS.equals(fragment)) {
            return "ic_apps";
        }
        if (FRAG_SPECIAL_ACCESS.equals(fragment)) {
            return "ic_apps_filter_settings_24dp";
        }
        if (FRAG_NOTIFICATION.equals(fragment)) {
            return "ic_notifications";
        }
        if (fragIs(fragment, FRAG_BATTERY)) {
            return "ic_settings_battery_white";
        }
        if (FRAG_ZYB_POWER.equals(fragment)) {
            return "ic_battery_saver_accent_24dp";
        }
        if (FRAG_STORAGE.equals(fragment)) {
            return "ic_storage";
        }
        if (FRAG_SOUND.equals(fragment)) {
            return "ic_settings_sound";
        }
        if (FRAG_DISPLAY.equals(fragment)) {
            return "ic_settings_display_white";
        }
        if (fragIs(fragment, FRAG_ZYB_FUNCTION)) {
            return "ic_settings_all";
        }
        if (FRAG_ZYB_WALLPAPER.equals(fragment)) {
            return "ic_settings_wallpaper_white";
        }
        if (FRAG_ACCESSIBILITY.equals(fragment)) {
            return "ic_settings_accessibility";
        }
        if (FRAG_SECURITY.equals(fragment)) {
            return "ic_settings_security_white";
        }
        if (FRAG_PRIVACY.equals(fragment)) {
            return "ic_settings_privacy";
        }
        if (FRAG_LOCATION.equals(fragment)) {
            return "ic_settings_location";
        }
        if (FRAG_ACCOUNTS.equals(fragment)) {
            return "ic_settings_accounts";
        }
        if (FRAG_LANGUAGE.equals(fragment)) {
            return "ic_settings_language";
        }
        if (FRAG_DATETIME.equals(fragment)) {
            return "ic_settings_date_time";
        }
        if (FRAG_NAV.equals(fragment)) {
            return "ic_settings_gestures";
        }
        if (FRAG_GESTURE.equals(fragment)) {
            return "ic_hand_gesture";
        }
        if (FRAG_USERS.equals(fragment)) {
            return "ic_account_circle_24dp";
        }
        if (FRAG_SYSTEM.equals(fragment)) {
            return "ic_settings_system_dashboard_white";
        }
        if (FRAG_ZYB_OTA.equals(fragment)) {
            return "ic_system_update";
        }
        if (FRAG_ABOUT_NATIVE.equals(fragment)) {
            return "ic_phone_info";
        }
        if (FRAG_ZYB_WEB.equals(fragment) || FRAG_ZYB_FEEDBACK.equals(fragment)) {
            return "ic_help";
        }
        return null;
    }

    private static void setIcon(Context ctx, Object header, String iconName) {
        if (iconName == null) {
            return;
        }
        int id = Res.id(ctx, "drawable", iconName);
        if (id != 0) {
            XposedHelpers.callMethod(header, "setImgResId", id);
        }
    }

    private static Object newHeader(Class<?> headerCls, Context ctx, String titleName,
            String iconName, String fragment) {
        Object header = XposedHelpers.newInstance(headerCls);
        XposedHelpers.callMethod(header, "setTitleResId", Res.id(ctx, "string", titleName));
        XposedHelpers.callMethod(header, "setImgResId", Res.id(ctx, "drawable", iconName));
        XposedHelpers.callMethod(header, "setCategoryResId",
                Res.id(ctx, "string", "zyb_head_category_network"));
        XposedHelpers.callMethod(header, "setFragmentName", fragment);
        XposedHelpers.callMethod(header, "setVisible", true);
        return header;
    }

    // ------------------------------------------------------------------ 列表项绑定

    private static void hookAdapter(ClassLoader cl) {
        Class<?> adapter = XposedHelpers.findClass(CLS_ADAPTER, cl);
        Class<?> holder = XposedHelpers.findClass(CLS_ADAPTER + "$MyViewHolder", cl);
        XposedHelpers.findAndHookMethod(adapter, "onBindViewHolder", holder, int.class,
                new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        try {
                            fixBind(param.thisObject, param.args[0], (Integer) param.args[1]);
                        } catch (Throwable t) {
                            XposedBridge.log("SettingsEnhance: bind fix failed: " + t);
                        }
                    }
                });
    }

    /**
     * 原代码把 position 0/1 当成 WLAN/蓝牙显示状态文字；插入搜索后位置整体后移，
     * 这里按 fragment 名重新判断，避免 WLAN 显示成蓝牙状态。
     */
    private static void fixBind(Object adapter, Object holder, int position) {
        Object tvStatusObj = XposedHelpers.getObjectField(holder, "tv_status");
        Object arrowObj = XposedHelpers.getObjectField(holder, "rightArrow");
        if (!(tvStatusObj instanceof TextView) || !(arrowObj instanceof View)) {
            return;
        }
        TextView tvStatus = (TextView) tvStatusObj;
        View arrow = (View) arrowObj;

        String frag = fragmentAt(adapter, position);
        if (FRAG_WIFI.equals(frag)) {
            tvStatus.setText(String.valueOf(XposedHelpers.getObjectField(adapter, "wifiStatus")));
            tvStatus.setVisibility(View.VISIBLE);
            arrow.setVisibility(View.GONE);
        } else if (FRAG_BT.equals(frag)) {
            tvStatus.setText(String.valueOf(XposedHelpers.getObjectField(adapter, "bleStatus")));
            tvStatus.setVisibility(View.VISIBLE);
            arrow.setVisibility(View.GONE);
        } else if (TAG_SEARCH.equals(frag)) {
            tvStatus.setVisibility(View.GONE);
            arrow.setVisibility(View.VISIBLE);
        }

        // 图标覆盖：蓝牙包里没有原生图标，WLAN/存储/声音的原生图标跟主题色跑偏，
        // 统一换成模块自带的纯白矢量图，跟旁边一堆 *_white 图标对齐。
        Drawable moduleIcon = moduleIcon(contextOf(adapter), frag);
        if (moduleIcon != null) {
            Object iconObj = XposedHelpers.getObjectField(holder, "iv_head_title_img");
            if (iconObj instanceof ImageView) {
                ((ImageView) iconObj).setImageDrawable(moduleIcon);
                XposedBridge.log("SettingsEnhance: icon overridden for " + frag);
            }
        }

        if (fragIs(frag, FRAG_ZYB_FUNCTION) && Config.extraPage) {
            // 「功能设置」当「其他」二级菜单的入口用
            Object titleObj = XposedHelpers.getObjectField(holder, "tv_head_title_name");
            if (titleObj instanceof TextView) {
                ((TextView) titleObj).setText(EXTRA_TITLE);
            }
        }
    }

    /**
     * 需要用模块自带图标顶替的侧边栏项。
     * 返回 null 表示沿用 header 里 setImgResId 设的原生图标。
     */
    private static Drawable moduleIcon(Context ctx, String frag) {
        if (ctx == null || frag == null) {
            return null;
        }
        String name;
        if (FRAG_BT.equals(frag)) {
            name = "ic_bt";          // 原生包里没有蓝牙图标
        } else if (FRAG_WIFI.equals(frag)) {
            name = "ic_wifi";        // 原生图标被 ?android:colorPrimary 染色
        } else if (FRAG_STORAGE.equals(frag)) {
            name = "ic_storage";     // 原生 ic_storage 偏实心，风格不一致
        } else if (FRAG_SOUND.equals(frag)) {
            name = "ic_sound";       // 原生 ic_settings_sound 带圆底
        } else if (fragIs(frag, FRAG_ZYB_FUNCTION)) {
            name = "ic_other";       // 原生 ic_settings_all 是纯黑，深色下几乎看不见
        } else {
            return null;
        }
        return ModuleRes.drawable(ctx, name);
    }

    // ------------------------------------------------------------------ 必须独立启动的页面

    /**
     * 必须放到独立 SettingsActivity 里跑的页面。
     *
     * 现在只剩「位置信息」——它在 onActivityCreated 里强转 SettingsActivity 后
     * 拿了一堆东西（不只是藏开关栏），没法用跳过的方式绕过，而且学习机本来就没 GPS，
     * 侧边栏入口已经移除，这里留着只是防止别处还能点进来。
     *
     * 无障碍详情页**不在**这里：它只是要藏 Activity 的开关栏，
     * 用 {@link #hookToggleFeature} 跳过那段就够了，可以正常内嵌。
     */
    private static final Set<String> STANDALONE = new HashSet<>(Arrays.asList(
            "com.android.settings.location.LocationSettings"));

    static boolean needsStandalone(String fragment) {
        return fragment != null && STANDALONE.contains(fragment);
    }

    /**
     * 用独立 SettingsActivity 打开某个 Fragment。
     *
     * 顺序很重要：显式拉 `SettingsActivity` 必须排第一。
     * 用 ZybSettings 当 context 调 `SubSettingLauncher.launch()` 时，它不会另起一个
     * SettingsActivity，而是直接把 Fragment 塞进 ZybSettings 的右栏——这正是无障碍
     * 详情页崩溃时的宿主。所以 SubSettingLauncher 只能降级当备胎，不能当首选。
     */
    static boolean launchStandalone(Activity act, String fragment, Bundle args) {
        // 1) 显式拉真正的 SettingsActivity（`:settings:show_fragment` 是它认的 key）
        try {
            // 模块里的常量按 4.0 命名，这里翻成当前版本真实存在的类名
            String dest = SettingsRef.real(act.getClassLoader(), fragment);
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.setClassName(act, "com.android.settings.SettingsActivity");
            intent.putExtra(":settings:show_fragment", dest);
            if (args != null) {
                intent.putExtra(":settings:show_fragment_args", args);
            }
            act.startActivity(intent);
            XposedBridge.log("SettingsEnhance: standalone (SettingsActivity) -> " + dest);
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: startActivity failed: " + t);
        }

        // 2) SubSettingLauncher：备胎。某些 ROM 上它确实会另起 Activity，但不保证
        try {
            Class<?> cls = Class.forName("com.android.settings.core.SubSettingLauncher",
                    true, act.getClassLoader());
            Object launcher = XposedHelpers.newInstance(cls, act);
            XposedHelpers.callMethod(launcher, "setDestination",
                    SettingsRef.real(act.getClassLoader(), fragment));
            if (args != null) {
                XposedHelpers.callMethod(launcher, "setArguments", args);
            }
            XposedHelpers.callMethod(launcher, "setSourceMetricsCategory", 0);
            XposedHelpers.callMethod(launcher, "launch");
            XposedBridge.log("SettingsEnhance: standalone (SubSettingLauncher) -> " + fragment);
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: SubSettingLauncher failed: " + t);
        }

        // 3) root：前面两条都被拦时（比如被 ROM 限制了同包跳转）用 su 从系统侧拉起
        return rootStart(fragment, args);
    }

    /**
     * 在 ZybSettings 右栏内打开一个 Fragment —— 效果等同「点了侧边栏那一项」。
     *
     * <p>A12 有 {@code switchToFragment(String, Bundle, boolean, int, CharSequence)}。
     * A14 把它删了，换成私有的 {@code showFragment(FragmentCreator, int)}，
     * 参数是 creator 不是类名，看起来没法按名字塞。
     *
     * <p>但 A14 的 {@code ZybSettings} 自己留了一个 {@code launchSettingFragment(String, Intent)}，
     * 反汇编出来就三句：
     * <pre>
     * Bundle args = intent.getBundleExtra(":settings:show_fragment_args");
     * MyFragmentCreator c = new MyFragmentCreator(this, fragmentName, args);
     * showFragment(c, R.id.main_content);
     * </pre>
     * 按类名进右栏，和 A12 的 {@code switchToFragment} 完全等价。
     * 比自己去造 {@code FragmentCreator} 动态代理稳得多 —— 那是拿宿主私有接口当契约，
     * 一旦内部签名变了就崩，而这里调的是宿主自己的入口。
     *
     * @return 成功塞进右栏返回 true；返回 false 表示这条 ROM 上没有可用的入口
     */
    static boolean openInContainer(Activity act, String fragment, Bundle args, CharSequence title) {
        if (act == null || fragment == null) {
            return false;
        }
        ClassLoader cl = act.getClassLoader();
        String dest = SettingsRef.real(cl, fragment);

        if (SettingsRef.hasMethod(cl, sZybSettings, "switchToFragment")) {
            try {
                XposedHelpers.callMethod(act, "switchToFragment",
                        new Class<?>[]{String.class, Bundle.class, boolean.class, int.class,
                                CharSequence.class},
                        dest, args, false, 0, title);
                return true;
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: switchToFragment failed: " + t);
            }
        }

        if (SettingsRef.hasMethod(cl, sZybSettings, "launchSettingFragment")) {
            try {
                Intent intent = new Intent();
                if (args != null) {
                    intent.putExtra(":settings:show_fragment_args", args);
                }
                XposedHelpers.callMethod(act, "launchSettingFragment", dest, intent);
                XposedBridge.log("SettingsEnhance: in-container -> " + dest);
                return true;
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: launchSettingFragment failed: " + t);
            }
        }
        return false;
    }

    /**
     * 无障碍服务详情页（开关页）在右栏内嵌时会崩，原因只有一行。
     *
     * AOSP 12 的 ToggleFeaturePreferenceFragment.onViewCreated 全文就四句：
     *
     *     super.onViewCreated(view, savedInstanceState);                        // ← 必须有
     *     final SettingsActivity activity = (SettingsActivity) getActivity();   // ← 崩在这
     *     final SettingsMainSwitchBar switchBar = activity.getSwitchBar();
     *     switchBar.hide();
     *     updatePreferenceOrder();
     *
     * 它强转成 SettingsActivity 的唯一目的，就是拿到 Activity 级的开关栏再 hide 掉
     * （因为 Fragment 内部已经有一个开关，不想重复显示）。而 ZybSettings 右栏根本
     * 没有那条开关栏，这一步对它完全多余。
     *
     * 但第一句 super.onViewCreated 不能少——RecyclerView 和 Preference 都是在那里
     * 初始化的，整段跳过会得到一个空白右栏。
     *
     * 所以做法是：手动跑一遍原方法（invokeOriginalMethod 绕过本钩子，不会递归），
     * 让 super 正常执行；它撞到强转抛 ClassCastException 时把异常吞掉，
     * 再补上后面唯一有意义的 updatePreferenceOrder()。
     * 结果是页面完整内嵌在右栏，侧边栏一直都在。
     */
    private static void hookToggleFeature(ClassLoader cl) {
        Class<?> base = XposedHelpers.findClassIfExists(
                "com.android.settings.accessibility.ToggleFeaturePreferenceFragment", cl);
        if (base == null) {
            XposedBridge.log("SettingsEnhance: ToggleFeaturePreferenceFragment not found, skip");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(base, "onViewCreated",
                    View.class, Bundle.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                Object fragment = param.thisObject;
                                Object actObj = XposedHelpers.callMethod(fragment, "getActivity");
                                if (!(actObj instanceof Activity)) {
                                    return;
                                }
                                Activity act = (Activity) actObj;
                                Class<?> settingsActivity = XposedHelpers.findClassIfExists(
                                        "com.android.settings.SettingsActivity",
                                        act.getClassLoader());
                                if (settingsActivity != null && settingsActivity.isInstance(act)) {
                                    return;   // 宿主本来就是 SettingsActivity，原样放行
                                }

                                // 宿主是 ZybSettings：自己跑一遍，替它把那次强转吞掉
                                SafeHook.setResult(param, null);
                                java.lang.reflect.Method m =
                                        findOnViewCreated(fragment.getClass());
                                if (m == null) {
                                    XposedBridge.log("SettingsEnhance: onViewCreated not found");
                                    return;
                                }
                                try {
                                    XposedBridge.invokeOriginalMethod(m, fragment,
                                            new Object[]{param.args[0], param.args[1]});
                                    XposedBridge.log("SettingsEnhance: onViewCreated ran fully for "
                                            + fragment.getClass().getSimpleName());
                                } catch (Throwable inner) {
                                    // 正常情况下这里就是那次 ClassCastException，
                                    // 说明 super.onViewCreated 已经跑完了，接着补后面那句
                                    XposedBridge.log("SettingsEnhance: swallowed "
                                            + inner.getClass().getSimpleName()
                                            + " in " + fragment.getClass().getSimpleName());
                                }
                                try {
                                    XposedHelpers.callMethod(fragment, "updatePreferenceOrder");
                                } catch (Throwable ignored) {
                                    // 厂商改过方法名就拉倒，顺序不对不影响使用
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: toggle guard failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook ToggleFeature failed: " + t);
        }
    }

    /**
     * 面容设置页（FaceSettings）一打开就崩，崩点在 createPreferenceControllers 里。
     *
     * 这个方法由 `DashboardFragment.onCreate()` 调用，所以是「页面一进去就执行」，
     * 里面遍历 controller 时有两处强转（AOSP 12 FaceSettings.java:301 / :305）：
     *
     *     mRemoveController.setActivity((SettingsActivity) getActivity());
     *     mEnrollController.setActivity((SettingsActivity) getActivity());
     *
     * 宿主是 ZybSettings（继承 SettingsBaseActivity）时必抛 ClassCastException，
     * 和之前无障碍详情页是同一类问题。
     *
     * 但这两次 setActivity 其实是死代码，看两个 controller 的 onClick 字节码：
     *
     *   EnrollButton.onClick: mListener != null ? mListener.onEnrollRequested(...)
     *                                          : this.startActivity(intent)
     *   RemoveButton.onClick: mListener != null ? mListener.onRemoveRequested(...)
     *                                          : ((FragmentActivity) mActivity).getSupportFragmentManager()
     *
     * 而 FaceSettings 在字段初始化时就已经把 mRemovalListener / mEnrollListener 都
     * setListener() 上去了，所以那两个 mActivity 永远走不到。
     *
     * 结论：宿主不是 SettingsActivity 时，自己调 buildPreferenceControllers() 拿列表，
     * 手动把三个 controller 字段和 listener 补上，跳过 setActivity 即可——
     * 页面完整可用，「添加面容」「删除面容」也照常工作。
     */
    private static void hookFaceSettings(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.settings.biometrics.face.FaceSettings", cl);
        if (cls == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "createPreferenceControllers",
                    Context.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                Object fragment = param.thisObject;
                                Object actObj = XposedHelpers.callMethod(fragment, "getActivity");
                                if (!(actObj instanceof Activity)) {
                                    return;
                                }
                                Activity act = (Activity) actObj;
                                Class<?> settingsActivity = XposedHelpers.findClassIfExists(
                                        "com.android.settings.SettingsActivity",
                                        act.getClassLoader());
                                if (settingsActivity != null && settingsActivity.isInstance(act)) {
                                    return;   // 宿主正常，原样放行
                                }
                                Context ctx = (Context) param.args[0];
                                Object lifecycle = XposedHelpers.callMethod(
                                        fragment, "getSettingsLifecycle");
                                Object raw = XposedHelpers.callStaticMethod(cls,
                                        "buildPreferenceControllers", ctx, lifecycle);
                                if (!(raw instanceof List)) {
                                    SafeHook.setResult(param, null);
                                    return;
                                }
                                List<?> controllers = (List<?>) raw;
                                // 原方法第一句就是 iput mControllers，跳过之后要自己补
                                XposedHelpers.setObjectField(fragment, "mControllers", controllers);
                                for (Object controller : controllers) {
                                    if (controller == null) {
                                        continue;
                                    }
                                    String name = controller.getClass().getSimpleName();
                                    if ("FaceSettingsAttentionPreferenceController".equals(name)) {
                                        XposedHelpers.setObjectField(
                                                fragment, "mAttentionController", controller);
                                    } else if ("FaceSettingsRemoveButtonPreferenceController"
                                            .equals(name)) {
                                        XposedHelpers.setObjectField(
                                                fragment, "mRemoveController", controller);
                                        bindListener(fragment, controller, "mRemovalListener");
                                    } else if ("FaceSettingsEnrollButtonPreferenceController"
                                            .equals(name)) {
                                        XposedHelpers.setObjectField(
                                                fragment, "mEnrollController", controller);
                                        bindListener(fragment, controller, "mEnrollListener");
                                    }
                                }
                                SafeHook.setResult(param, controllers);
                                XposedBridge.log("SettingsEnhance: face controllers built for "
                                        + act.getClass().getSimpleName()
                                        + " (skipped SettingsActivity cast)");
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: face settings guard failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook FaceSettings failed: " + t);
        }
    }

    /** 把 FaceSettings 里的 listener 字段转交给 controller（原方法在这之后才 setActivity）。 */
    private static void bindListener(Object fragment, Object controller, String field) {
        try {
            Object listener = XposedHelpers.getObjectField(fragment, field);
            if (listener != null) {
                XposedHelpers.callMethod(controller, "setListener", listener);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: bind " + field + " failed: " + t);
        }
    }

    /** 沿继承链找 onViewCreated(View, Bundle)，找不到返回 null。 */
    private static java.lang.reflect.Method findOnViewCreated(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    /** `su -c am start` 兜底。args 里只有基础类型，这里按字符串拼即可。 */
    private static boolean rootStart(String fragment, Bundle args) {
        fragment = SettingsRef.real(SidebarHook.class.getClassLoader(), fragment);
        StringBuilder cmd = new StringBuilder("am start -n com.android.settings/.SettingsActivity")
                .append(" --es ':settings:show_fragment' ").append(fragment);
        if (args != null && !args.isEmpty()) {
            cmd.append(" --es ':settings:show_fragment_args' ''");
        }
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd.toString()});
            int code = p.waitFor();
            XposedBridge.log("SettingsEnhance: root am start exit=" + code + " " + fragment);
            return code == 0;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: root am start failed: " + t);
            return false;
        }
    }

    private static Context contextOf(Object adapter) {
        try {
            Object ctx = XposedHelpers.getObjectField(adapter, "context");
            return ctx instanceof Context ? (Context) ctx : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fragmentAt(Object adapter, int position) {
        try {
            List<?> list = (List<?>) XposedHelpers.getObjectField(adapter, "headerList");
            if (list == null || position < 0 || position >= list.size()) {
                return null;
            }
            return (String) XposedHelpers.callMethod(list.get(position), "getFragmentName");
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 点击

    /**
     * 找出 ZybSettings 里那个「侧边栏条目点击」监听器。
     *
     * <p>它是 `new AdapterView.OnItemClickListener() {...}` 编译出来的匿名内部类，
     * 名字就是 `ZybSettings$序号`。序号会随厂商改代码整体漂移（4.0 是 `$4`，
     * 4.0.1 的 `$4` 已经是别的东西了），所以不写死序号，直接按接口找。
     */
    private static Class<?> findItemClickListener(ClassLoader cl) {
        for (int i = 1; i <= 40; i++) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(sZybSettings + "$" + i, cl);
            } catch (Throwable ignored) {
                continue;
            }
            if (!android.widget.AdapterView.OnItemClickListener.class.isAssignableFrom(c)) {
                continue;
            }
            try {
                c.getDeclaredMethod("onItemClick", View.class, int.class);
                return c;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void hookItemClick(ClassLoader cl) {
        // 以前这里写死 ZybSettings$4。4.0.1 里 $4 换成了别的监听器，
        // 序号不可靠——改成扫一遍内部类，按「实现了 OnItemClickListener」认。
        Class<?> listener = findItemClickListener(cl);
        if (listener == null) {
            XposedBridge.log("SettingsEnhance: item click listener not found, skip");
            return;
        }
        XposedBridge.log("SettingsEnhance: item click listener = " + listener.getName());
        XposedHelpers.findAndHookMethod(listener, "onItemClick", View.class, int.class,
                new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        try {
                            Object activity = XposedHelpers.getObjectField(param.thisObject, "this$0");
                            if (!(activity instanceof Activity)) {
                                return;
                            }
                            int position = (Integer) param.args[1];
                            Activity act = (Activity) activity;
                            if (position == 0) {
                                selectPosition(act, 0);
                                // 直接用系统的 Settings Suggestions，全屏拉起。
                                // 不再内嵌（VirtualDisplay 上跑的是
                                // com.android.settings.intelligence 的窗口，背景由它自己画，
                                // 模块改不动）；全屏后它就是普通 Activity，
                                // ThemeApplier 能像改设置页一样直接改它。
                                SearchSuggestions.launchFullscreen(act, null);
                                SafeHook.setResult(param, null);
                            } else {
                                SearchSuggestions.dismiss();
                                SearchOverlay.dismiss(act);
                                // 位置信息这类页面会 (SettingsActivity) getActivity() 强转，
                                // 塞进右栏必崩，改用独立 SettingsActivity 打开
                                Object adapter = findAdapter(act);
                                String frag = adapter == null ? null : fragmentAt(adapter, position);
                                if (needsStandalone(frag)
                                        && launchStandalone(act, frag, null)) {
                                    selectPosition(act, position);
                                    SafeHook.setResult(param, null);
                                }
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("SettingsEnhance: click hook failed: " + t);
                        }
                    }
                });
    }

    static void selectPosition(Activity activity, int position) {
        Object adapter = findAdapter(activity);
        if (adapter != null) {
            try {
                XposedHelpers.callMethod(adapter, "setSelectedPosition", position);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void hookBackPressed(ClassLoader cl) {
        Class<?> zyb = XposedHelpers.findClass(sZybSettings, cl);
        XposedHelpers.findAndHookMethod(zyb, "onBackPressed", new SafeHook() {
            @Override
            protected void safeBefore(MethodHookParam param) {
                try {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Activity act = (Activity) param.thisObject;
                    if (SearchSuggestions.dismiss()) {
                        SafeHook.setResult(param, null);
                        return;
                    }
                    if (SearchOverlay.dismiss(act)) {
                        SafeHook.setResult(param, null);
                    }
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: back hook failed: " + t);
                }
            }
        });
    }

    // ------------------------------------------------------------------ 索引修正

    private static void hookIndexLookup(ClassLoader cl) {
        Class<?> headList = XposedHelpers.findClass(CLS_HEAD_LIST, cl);
        XposedHelpers.findAndHookMethod(headList, "getIndexOfFragment", String.class, Context.class,
                new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        try {
                            int index = (Integer) param.getResult();
                            String frag = (String) param.args[0];
                            // 原方法找不到时返回 0，但现在 0 是搜索项，改成 -1（不高亮任何项）
                            if (index == 0 && !TAG_SEARCH.equals(frag)) {
                                SafeHook.setResult(param, -1);
                            } else if (FRAG_APP_INFO.equals(frag) && index > 0) {
                                // 原方法硬编码 11，侧边栏重排后这个值已经没有意义
                                SafeHook.setResult(param, -1);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    // ------------------------------------------------------------------ 工具

    static Object findAdapter(Activity activity) {
        try {
            return XposedHelpers.getObjectField(activity, "headAdapter");
        } catch (Throwable t) {
            return null;
        }
    }

    static int indexOfFragment(Activity activity, String fragment) {
        Object adapter = findAdapter(activity);
        if (adapter == null) {
            return -1;
        }
        try {
            List<?> list = (List<?>) XposedHelpers.getObjectField(adapter, "headerList");
            if (list == null) {
                return -1;
            }
            for (int i = 0; i < list.size(); i++) {
                if (fragment.equals(XposedHelpers.callMethod(list.get(i), "getFragmentName"))) {
                    return i;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
