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
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 右侧内容区里的搜索面板。不新开 Activity，侧边栏与当前 Activity 都保持不变。
 */
public final class SearchOverlay {

    private static final Map<Activity, FrameLayout> SHOWN = new WeakHashMap<>();
    private static final List<Item> BASE_INDEX = buildBaseIndex();

    private SearchOverlay() {
    }

    static final class Item {
        final String title;
        final String summary;
        final String fragment;
        final Object pref;

        Item(String title, String summary, String fragment, Object pref) {
            this.title = title;
            this.summary = summary;
            this.fragment = fragment;
            this.pref = pref;
        }
    }

    // ------------------------------------------------------------------ 显示 / 关闭

    public static boolean isShowing(Activity activity) {
        FrameLayout view = SHOWN.get(activity);
        return view != null && view.getParent() != null;
    }

    public static boolean dismiss(Activity activity) {
        FrameLayout view = SHOWN.remove(activity);
        if (view == null) {
            return false;
        }
        // 透明模式下建面板时把 main_content 藏了，这里恢复
        Object hidden = view.getTag();
        if (hidden instanceof View) {
            ((View) hidden).setVisibility(View.VISIBLE);
            view.setTag(null);
        }
        ViewParent parent = view.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(view);
            return true;
        }
        return false;
    }

    public static void show(Activity activity) {
        dismiss(activity);
        int mainId = Res.id(activity, "id", "main_content");
        View main = mainId == 0 ? null : activity.findViewById(mainId);
        if (main == null) {
            XposedBridge.log("SettingsEnhance: main_content not found, skip search");
            return;
        }
        ViewParent parent = main.getParent();
        if (!(parent instanceof ViewGroup)) {
            return;
        }

        Config.refresh(activity);
        boolean light = Config.light;
        // 背景要跟 ThemeApplier 的模式一致，否则透明/亚克力下搜索面板会是一块不透明的板子
        int bg;
        if (Config.acrylic) {
            bg = light ? 0x66FFFFFF : 0x66101418;
        } else if (Config.transparent) {
            bg = Color.TRANSPARENT;
        } else {
            bg = light ? 0xFFF7F8FA : 0xFF1B1D22;
        }
        int fg = light ? 0xFF1B1B1F : 0xFFEDEDF0;
        int sub = light ? 0xFF6E6E76 : 0xFF9A9AA2;

        FrameLayout overlay = new FrameLayout(activity);
        overlay.setBackgroundColor(bg);
        overlay.setClickable(true);
        overlay.setFocusable(true);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(activity, 28), dp(activity, 20), dp(activity, 28), 0);
        overlay.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setHint("搜索设置");
        input.setTextSize(17f);
        input.setTextColor(fg);
        input.setHintTextColor(sub);
        input.setBackgroundColor(light ? 0x12000000 : 0x22FFFFFF);
        input.setPadding(dp(activity, 18), dp(activity, 12), dp(activity, 18), dp(activity, 12));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(input, inputLp);

        TextView close = new TextView(activity);
        close.setText("关闭");
        close.setTextSize(15f);
        close.setTextColor(light ? 0xFF2F6FED : 0xFF8AB4F8);
        close.setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 8), dp(activity, 12));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss(activity);
            }
        });
        bar.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(activity);
        divider.setBackgroundColor(light ? 0x1A000000 : 0x1AFFFFFF);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(activity, 0.7f)));
        dividerLp.topMargin = dp(activity, 12);
        root.addView(divider, dividerLp);

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout results = new LinearLayout(activity);
        results.setOrientation(LinearLayout.VERTICAL);
        results.setPadding(0, dp(activity, 8), 0, dp(activity, 24));
        scroll.addView(results, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        ViewGroup.LayoutParams lp = parent instanceof FrameLayout
                ? new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT)
                : new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
        ((ViewGroup) parent).addView(overlay, lp);
        if (Config.transparent) {
            // 面板是全透明的，底下的设置内容会透上来和结果糊成一片，
            // 先把它藏起来，关闭时在 dismiss() 里恢复
            main.setVisibility(View.INVISIBLE);
            overlay.setTag(main);
        }
        SHOWN.put(activity, overlay);

        List<Item> index = new ArrayList<>(BASE_INDEX);
        index.addAll(currentPagePreferences(activity, mainId));

        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                render(activity, results, index, s.toString(), fg, sub, light);
            }
        });

        render(activity, results, index, "", fg, sub, light);
        input.requestFocus();
    }

    // ------------------------------------------------------------------ 渲染结果

    private static void render(Activity activity, LinearLayout container, List<Item> index,
            String query, int fg, int sub, boolean light) {
        container.removeAllViews();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int shown = 0;
        for (Item item : index) {
            if (!matches(item, q)) {
                continue;
            }
            container.addView(buildRow(activity, item, fg, sub, light));
            if (++shown >= 40) {
                break;
            }
        }
        if (shown == 0) {
            TextView empty = new TextView(activity);
            empty.setText("没有找到相关设置");
            empty.setTextSize(15f);
            empty.setTextColor(sub);
            empty.setPadding(0, dp(activity, 24), 0, 0);
            container.addView(empty);
        }
    }

    private static boolean matches(Item item, String q) {
        if (q.isEmpty()) {
            return true;
        }
        if (item.title != null && item.title.toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        return item.summary != null && item.summary.toLowerCase(Locale.ROOT).contains(q);
    }

    private static View buildRow(Activity activity, Item item, int fg, int sub, boolean light) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14));
        row.setBackgroundColor(Color.TRANSPARENT);
        row.setClickable(true);
        row.setFocusable(true);
        row.setBackground(selectable(activity));

        TextView title = new TextView(activity);
        title.setText(item.title);
        title.setTextSize(16f);
        title.setTextColor(fg);
        row.addView(title);

        if (item.summary != null && !item.summary.isEmpty()) {
            TextView summary = new TextView(activity);
            summary.setText(item.summary);
            summary.setTextSize(12f);
            summary.setTextColor(sub);
            summary.setPadding(0, dp(activity, 3), 0, 0);
            row.addView(summary);
        }

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                open(activity, item);
            }
        });
        return row;
    }

    private static android.graphics.drawable.Drawable selectable(Context ctx) {
        try {
            android.util.TypedValue value = new android.util.TypedValue();
            ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true);
            if (value.resourceId != 0) {
                return ctx.getDrawable(value.resourceId);
            }
        } catch (Throwable ignored) {
        }
        return new ColorDrawable(Color.TRANSPARENT);
    }

    // ------------------------------------------------------------------ 打开结果

    private static void open(Activity activity, Item item) {
        if (item.fragment != null) {
            dismiss(activity);
            // 用户手册是 Activity 不是 Fragment，走 switchToFragment 会抛
            // InstantiationException（not a Fragment class），交给厂商自己的启动逻辑
            if ("com.android.settings.zyb.ZybWebViewActivity".equals(item.fragment)) {
                try {
                    XposedHelpers.callMethod(activity, "startFingerpostActivity");
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: open user manual failed: " + t);
                }
                return;
            }
            int index = SidebarHook.indexOfFragment(activity, item.fragment);
            if (index >= 0) {
                Object adapter = SidebarHook.findAdapter(activity);
                if (adapter != null) {
                    try {
                        XposedHelpers.callMethod(adapter, "setSelectedPosition", index);
                    } catch (Throwable ignored) {
                    }
                }
            }
            try {
                // 优先塞回右栏（和点侧边栏一个效果）。A12 走 switchToFragment，
                // A14 走 launchSettingFragment —— 由 openInContainer 自己挑。
                // 两条都不通才退化成独立 SettingsActivity（全屏，但页面完全一样）。
                if (SidebarHook.needsStandalone(item.fragment)
                        || !SidebarHook.openInContainer(activity, item.fragment, null, item.title)) {
                    SidebarHook.launchStandalone(activity, item.fragment, null);
                }
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: open fragment failed: " + t);
            }
            return;
        }
        if (item.pref != null) {
            dismiss(activity);
            Object fragment = currentFragment(activity);
            if (fragment != null) {
                try {
                    XposedHelpers.callMethod(fragment, "scrollToPreference", item.pref);
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: scroll to preference failed: " + t);
                }
            }
        }
    }

    private static Object currentFragment(Activity activity) {
        try {
            Object fm = XposedHelpers.callMethod(activity, "getSupportFragmentManager");
            int mainId = Res.id(activity, "id", "main_content");
            return XposedHelpers.callMethod(fm, "findFragmentById", mainId);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前页面的偏好项也纳入搜索，命中后滚动定位。 */
    private static List<Item> currentPagePreferences(Activity activity, int mainId) {
        List<Item> items = new ArrayList<>();
        Object fragment = currentFragment(activity);
        if (fragment == null) {
            return items;
        }
        try {
            Object screen = XposedHelpers.callMethod(fragment, "getPreferenceScreen");
            if (screen == null) {
                return items;
            }
            int count = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            for (int i = 0; i < count && i < 60; i++) {
                try {
                    Object pref = XposedHelpers.callMethod(screen, "getPreference", i);
                    CharSequence title = (CharSequence) XposedHelpers.callMethod(pref, "getTitle");
                    if (title == null || title.length() == 0) {
                        continue;
                    }
                    CharSequence summary = null;
                    try {
                        summary = (CharSequence) XposedHelpers.callMethod(pref, "getSummary");
                    } catch (Throwable ignored) {
                    }
                    String summaryText = summary == null ? "当前页面"
                            : "当前页面 · " + summary.toString();
                    items.add(new Item(title.toString(), summaryText, null, pref));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return items;
    }

    // ------------------------------------------------------------------ 静态索引

    private static List<Item> buildBaseIndex() {
        List<Item> list = new ArrayList<>();
        add(list, "WLAN", "wifi wi-fi 无线网络 网络 热点", "com.android.settings.network.NetworkProviderSettings");
        add(list, "蓝牙", "bluetooth 蓝牙 配对", "com.android.settings.connecteddevice.ConnectedDeviceDashboardFragment");
        add(list, "显示与亮度", "display 亮度 屏幕 护眼 深色", "com.android.settings.DisplaySettings");
        add(list, "壁纸", "wallpaper 壁纸 桌面", "com.zuoyebang.iot.pad.lib.wallpaper.WallpaperHomeFragment");
        add(list, "声音", "sound 音量 铃声 振动", "com.android.settings.notification.SoundSettings");
        add(list, "时间与日期", "date time 时间 日期 时区", "com.android.settings.datetime.DateTimeSettings");
        add(list, "安全", "security 密码 锁屏 加密", SidebarHook.FRAG_SECURITY);
        add(list, "系统导航", "navigation 导航 手势 虚拟按键", "com.android.settings.gestures.SystemNavigationGestureSettings");
        add(list, "功能设置", "function 功能 显示 信箱模式 letterbox", "com.android.settings.zyb.header.ZybDisplayFunctionFragment");
        add(list, "省电设置", "battery power 电池 省电 电量", "com.android.settings.zyb.ZybPowerSaveModeFragment");
        add(list, "快捷操作", "gesture 手势 快捷", "com.android.settings.gestures.GestureSettings");
        add(list, "应用与存储", "apps storage 应用 存储 空间 卸载", SidebarHook.FRAG_APPS);
        add(list, "无障碍", "accessibility 无障碍 辅助 放大 字体", SidebarHook.FRAG_ACCESSIBILITY);
        add(list, "系统", "system 系统 语言 输入法 重置", SidebarHook.FRAG_SYSTEM);
        add(list, "关于设备", "about 关于本机 版本 型号 序列号 设备信息", SidebarHook.FRAG_ABOUT_NATIVE);
        add(list, "开发者选项", "developer adb usb调试 调试 开发者", SidebarHook.FRAG_DEV_OPTIONS);
        add(list, "系统升级", "update ota 升级 更新 版本", "com.zuoyebang.iot.pad.lib.ota.fragment.MainOTAFragment");
        add(list, "问题反馈", "feedback 反馈 建议 报错", "com.zuoyebang.iot.pad.lib.feedback.ui.fragment.FeedbackHomeFragment");
        add(list, "语言和输入法", "language input 语言 输入法 键盘", "com.android.settings.language.LanguageAndInputSettings");
        add(list, "位置信息", "location gps 定位 位置", "com.android.settings.location.LocationSettings");
        add(list, "隐私", "privacy 隐私 权限", "com.android.settings.privacy.PrivacyDashboardFragment");
        add(list, "账号", "account 账号 账户 同步", "com.android.settings.accounts.AccountDashboardFragment");
        add(list, "通知", "notification 通知 提醒", "com.android.settings.notification.ConfigureNotificationSettings");
        add(list, "存储", "storage 存储 空间 内存", "com.android.settings.deviceinfo.StorageDashboardFragment");
        add(list, "应用", "apps 应用 程序 列表", "com.android.settings.applications.AppDashboardFragment");
        add(list, "电池", "battery 电池 耗电 电量", "com.android.settings.fuelgauge.PowerUsageSummary");
        add(list, "用户", "user 用户 多用户 访客", "com.android.settings.users.UserSettings");
        add(list, "特殊应用权限", "special access 权限 悬浮窗 安装应用 修改系统设置", "com.android.settings.applications.specialaccess.SpecialAccessSettings");
        add(list, "网络和互联网", "network internet 网络 互联网 流量", "com.android.settings.network.NetworkDashboardFragment");
        return list;
    }

    private static void add(List<Item> list, String title, String keywords, String fragment) {
        list.add(new Item(title, keywords, fragment, null));
    }

    private static int dp(Context ctx, float value) {
        return Res.dp(ctx, value);
    }
}
