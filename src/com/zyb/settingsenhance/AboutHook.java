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
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 「关于本机」头部的头像修复。
 *
 * 原生 MyDeviceInfoFragment.initHeader() 里，只要 getArguments() 为 null 就直接 return，
 * 结果整个头部（头像 + 用户名）都是空的。侧边栏跳转传的 bundle 恰好是 null，
 * 所以这里在 initHeader 之后自己把头像和名字补上。
 */
public final class AboutHook {

    private static final String CLS_ABOUT =
            "com.android.settings.deviceinfo.aboutphone.MyDeviceInfoFragment";
    private static final String HEADER_KEY = "my_device_info_header";

    private AboutHook() {
    }

    public static void install(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(CLS_ABOUT, cl);
            XposedHelpers.findAndHookMethod(cls, "initHeader", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        fillHeader(param.thisObject);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: fill about header failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: about hook failed: " + t);
        }
    }

    private static void fillHeader(Object fragment) {
        Object screen = XposedHelpers.callMethod(fragment, "getPreferenceScreen");
        if (screen == null) {
            return;
        }
        Object pref = XposedHelpers.callMethod(screen, "findPreference", HEADER_KEY);
        if (pref == null) {
            return;
        }
        try {
            Object visible = XposedHelpers.callMethod(pref, "isVisible");
            if (visible instanceof Boolean && !((Boolean) visible)) {
                return;
            }
        } catch (Throwable ignored) {
        }

        int headerId = Res.id((Context) XposedHelpers.callMethod(fragment, "getContext"),
                "id", "entity_header");
        if (headerId == 0) {
            return;
        }
        Object headerObj = XposedHelpers.callMethod(pref, "findViewById", headerId);
        if (!(headerObj instanceof View)) {
            return;
        }
        View header = (View) headerObj;
        Context ctx = header.getContext();

        int iconId = Res.id(ctx, "id", "entity_header_icon");
        if (iconId != 0) {
            View icon = header.findViewById(iconId);
            if (icon instanceof ImageView && ((ImageView) icon).getDrawable() == null) {
                int fallback = Res.id(ctx, "drawable", "ic_account_circle_24dp");
                if (fallback != 0) {
                    ((ImageView) icon).setImageResource(fallback);
                    icon.setVisibility(View.VISIBLE);
                }
            }
        }

        int titleId = Res.id(ctx, "id", "entity_header_title");
        if (titleId != 0) {
            View title = header.findViewById(titleId);
            if (title instanceof TextView) {
                CharSequence current = ((TextView) title).getText();
                if (current == null || current.length() == 0) {
                    ((TextView) title).setText(userName(ctx));
                }
            }
        }
    }

    private static String userName(Context ctx) {
        try {
            Object userManager = ctx.getSystemService(Context.USER_SERVICE);
            Object name = XposedHelpers.callMethod(userManager, "getUserName");
            if (name instanceof String && ((String) name).length() > 0) {
                return (String) name;
            }
        } catch (Throwable ignored) {
        }
        return "用户";
    }
}
