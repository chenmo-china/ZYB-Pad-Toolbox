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

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * 给被 hook 的设置进程读取配置用。只暴露开关状态，不涉及隐私数据。
 */
public class ConfigProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        Context ctx = getContext();
        if (ctx == null) {
            return out;
        }
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);

        // 作用域进程心跳：设置 / 系统界面启动完成后各打一次点。
        // 内存 + files 目录落盘双写：模块进程被杀后 UI 仍能读到上次注入时间，
        // 不会再把「进程还带着旧钩子在跑」误报成「未注入」。
        if ("heartbeat".equals(method)) {
            String pkg = arg == null ? "" : arg;
            long now = System.currentTimeMillis();
            StatusStore.record(ctx, pkg, now);
            try {
                // 只给设置 / 系统界面两个已知包写时间戳：以前是「非设置就写 systemui」，
                // 设置建议（settings.intelligence）之类的应用一打点就把系统界面的时间覆盖掉
                String key = null;
                if ("com.android.settings".equals(pkg)) {
                    key = "hb_settings_ts";
                } else if ("com.android.systemui".equals(pkg)) {
                    key = "hb_systemui_ts";
                }
                if (key != null) {
                    sp.edit().putLong(key, now).apply();
                }
            } catch (Throwable ignored) {
            }
            return out;
        }
        // 供 shell/调试查询当前心跳：content call --method heartbeat_query
        if ("heartbeat_query".equals(method)) {
            StatusStore.load(ctx);
            out.putLong("hb_settings_ts", StatusStore.sSettingsTs);
            out.putLong("hb_systemui_ts", StatusStore.sSystemuiTs);
            android.util.Log.i("SettingsEnhanceHB", "query: settings="
                    + StatusStore.sSettingsTs + " systemui=" + StatusStore.sSystemuiTs);
            return out;
        }
        // 桌面进程（被 hook 的 launcher）把当前快捷栏项导出到这里，工具箱「快捷栏自定义」页据此列项目。
        // 桌面进程没有 WRITE_SETTINGS，直接写 Settings.System 会失败，所以由本进程用 root 写镜像。
        if ("putDockItems".equals(method)) {
            String items = extras == null ? null : extras.getString("items");
            if (items != null && !items.isEmpty()) {
                final String safe = items.replace("'", "");
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "su", "-c", "settings put system " + Config.SYS_DOCK_ITEMS
                                    + " '" + safe + "'"});
                    p.waitFor();
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
        out.putBoolean(Config.KEY_TRANSPARENT, sp.getBoolean(Config.KEY_TRANSPARENT, false));
        out.putBoolean(Config.KEY_LIGHT, sp.getBoolean(Config.KEY_LIGHT, false));
        out.putBoolean(Config.KEY_DEEP_RECOLOR,
                sp.getBoolean(Config.KEY_DEEP_RECOLOR, true));
        out.putBoolean(Config.KEY_ACRYLIC, sp.getBoolean(Config.KEY_ACRYLIC, false));
        out.putBoolean(Config.KEY_HIDE_MANUAL, sp.getBoolean(Config.KEY_HIDE_MANUAL, false));
        out.putBoolean(Config.KEY_HIDE_FEEDBACK, sp.getBoolean(Config.KEY_HIDE_FEEDBACK, false));
        out.putBoolean(Config.KEY_EXTRA_PAGE, sp.getBoolean(Config.KEY_EXTRA_PAGE, true));
        out.putBoolean(Config.KEY_SEARCH_SUGG, sp.getBoolean(Config.KEY_SEARCH_SUGG, false));
        out.putBoolean(Config.KEY_LOCK_HINT, sp.getBoolean(Config.KEY_LOCK_HINT, false));
        out.putBoolean(Config.KEY_LOCK_SHORTCUT, sp.getBoolean(Config.KEY_LOCK_SHORTCUT, false));
        out.putBoolean(Config.KEY_LOCK_STATUSBAR, sp.getBoolean(Config.KEY_LOCK_STATUSBAR, false));
        out.putBoolean(Config.KEY_LOCK_NOTIFY, sp.getBoolean(Config.KEY_LOCK_NOTIFY, false));
        out.putBoolean(Config.KEY_LOCK_CARRIER, sp.getBoolean(Config.KEY_LOCK_CARRIER, false));
        out.putBoolean(Config.KEY_LOCK_LAYOUT, sp.getBoolean(Config.KEY_LOCK_LAYOUT, false));
        out.putBoolean(Config.KEY_LOCK_NOTIFY_STYLE,
                sp.getBoolean(Config.KEY_LOCK_NOTIFY_STYLE, false));
        out.putBoolean(Config.KEY_LOCK_CLOCK_DOUBLE,
                sp.getBoolean(Config.KEY_LOCK_CLOCK_DOUBLE, false));
        out.putInt(Config.KEY_SETTINGS_PORTRAIT,
                sp.getInt(Config.KEY_SETTINGS_PORTRAIT, Config.PORTRAIT_OFF));
        out.putBoolean(Config.KEY_NATIVE_HOME, sp.getBoolean(Config.KEY_NATIVE_HOME, true));
        out.putBoolean(Config.KEY_LANDSCAPE_SINGLE,
                sp.getBoolean(Config.KEY_LANDSCAPE_SINGLE, true));
        out.putBoolean(Config.KEY_NATIVE_RECENTS,
                sp.getBoolean(Config.KEY_NATIVE_RECENTS, true));
        out.putBoolean(Config.KEY_NATIVE_LAUNCHER,
                sp.getBoolean(Config.KEY_NATIVE_LAUNCHER, true));
        out.putInt(Config.KEY_SPLIT_SIDE,
                sp.getInt(Config.KEY_SPLIT_SIDE, Config.SPLIT_RIGHT));
        out.putBoolean(Config.KEY_SPLIT_EXPERIMENT,
                sp.getBoolean(Config.KEY_SPLIT_EXPERIMENT, false));
        out.putBoolean(Config.KEY_LOS_ALIGN, sp.getBoolean(Config.KEY_LOS_ALIGN, true));
        out.putBoolean(Config.KEY_ANIM_LAUNCH,
                sp.getBoolean(Config.KEY_ANIM_LAUNCH, false));
        out.putBoolean(Config.KEY_ANIM_RECENTS,
                sp.getBoolean(Config.KEY_ANIM_RECENTS, false));
        out.putBoolean(Config.KEY_ANIM_SPLIT,
                sp.getBoolean(Config.KEY_ANIM_SPLIT, false));
        out.putInt(Config.KEY_ANIM_SCALE, sp.getInt(Config.KEY_ANIM_SCALE, 100));
        out.putBoolean(Config.KEY_EMPTY_ICON,
                sp.getBoolean(Config.KEY_EMPTY_ICON, true));
        out.putBoolean(Config.KEY_FREEFORM,
                sp.getBoolean(Config.KEY_FREEFORM, false));
        out.putString(Config.KEY_HIDE_TABS, sp.getString(Config.KEY_HIDE_TABS, ""));
        out.putString(Config.KEY_HIDE_CARDS, sp.getString(Config.KEY_HIDE_CARDS, ""));
        out.putBoolean(Config.KEY_FREEFORM_CUSTOM,
                sp.getBoolean(Config.KEY_FREEFORM_CUSTOM, false));
        out.putInt(Config.KEY_FREEFORM_W, sp.getInt(Config.KEY_FREEFORM_W, 70));
        out.putInt(Config.KEY_FREEFORM_H, sp.getInt(Config.KEY_FREEFORM_H, 70));
        out.putBoolean(Config.KEY_FREEFORM_ONTOP,
                sp.getBoolean(Config.KEY_FREEFORM_ONTOP, false));
        out.putBoolean(Config.KEY_NAVBAR_TRANSPARENT,
                sp.getBoolean(Config.KEY_NAVBAR_TRANSPARENT, true));
        out.putBoolean(Config.KEY_DEV_UNLOCKED,
                sp.getBoolean(Config.KEY_DEV_UNLOCKED, false));
        out.putBoolean(Config.KEY_DISCLAIMER_OK,
                sp.getBoolean(Config.KEY_DISCLAIMER_OK, false));
        // 下面这些键以前漏了：readFromProvider 会读，包里却没有，
        // 读到的永远是 Bundle 默认值（把 prefs 里的真值冲掉）。
        out.putBoolean(Config.KEY_NATIVE_DRAWER,
                sp.getBoolean(Config.KEY_NATIVE_DRAWER, true));
        out.putBoolean(Config.KEY_LAUNCHER_PORTRAIT,
                sp.getBoolean(Config.KEY_LAUNCHER_PORTRAIT, false));
        out.putBoolean(Config.KEY_SCRIM_TRANSPARENT,
                sp.getBoolean(Config.KEY_SCRIM_TRANSPARENT, true));
        out.putInt(Config.KEY_SCRIM_OPACITY, sp.getInt(Config.KEY_SCRIM_OPACITY, 0));
        out.putInt(Config.KEY_ICON_SCALE,
                sp.getInt(Config.KEY_ICON_SCALE, Config.ICON_SCALE_DEFAULT));
        out.putInt(Config.KEY_DRAWER_ICON_SCALE,
                sp.getInt(Config.KEY_DRAWER_ICON_SCALE, Config.ICON_SCALE_DEFAULT));
        out.putBoolean(Config.KEY_DRAWER_WALLPAPER,
                sp.getBoolean(Config.KEY_DRAWER_WALLPAPER, true));
        out.putBoolean(Config.KEY_BIG_CARD_TALL,
                sp.getBoolean(Config.KEY_BIG_CARD_TALL, false));
        out.putBoolean(Config.KEY_BIG_CARD_WIDE,
                sp.getBoolean(Config.KEY_BIG_CARD_WIDE, false));
        out.putBoolean(Config.KEY_DOCK_CUSTOM,
                sp.getBoolean(Config.KEY_DOCK_CUSTOM, false));
        out.putString(Config.KEY_DOCK_HIDDEN,
                sp.getString(Config.KEY_DOCK_HIDDEN, ""));
        out.putString(Config.KEY_DOCK_ORDER,
                sp.getString(Config.KEY_DOCK_ORDER, ""));
        out.putBoolean(Config.KEY_DOCK_ALLAPPS,
                sp.getBoolean(Config.KEY_DOCK_ALLAPPS, true));

        // 快捷设置（QS 面板）的配置走一条 json，原因是 SystemUI 侧用的是另一套
        // QsConfig（字段名/默认值都不一样），直接塞 Boolean 会互相污染。
        // 以前 provider 完全没实现这个分支，SystemUI 只能退回 XSharedPreferences。
        try {
            com.zyb.padtoolbox.qs.QsConfig qs =
                    com.zyb.padtoolbox.qs.QsConfig.fromPrefs(
                            ctx.getSharedPreferences(
                                    com.zyb.padtoolbox.qs.QsConfig.PREFS,
                                    Context.MODE_PRIVATE));
            qs.hideDots = sp.getBoolean(Config.KEY_QS_HIDE_DOTS, qs.hideDots);
            qs.dotsOnClock = sp.getBoolean(Config.KEY_QS_DOTS_CLOCK, qs.dotsOnClock);
            qs.allowKeyguardEdit = sp.getBoolean(Config.KEY_QS_EDIT_KEYGUARD,
                    qs.allowKeyguardEdit);
            out.putString("json", qs.toJson().toString());
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
