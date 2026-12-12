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
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 「其他」二级菜单。
 *
 * 一级菜单只放 AOSP 顶层菜单里有的项；厂商专有页面（功能设置 / 省电设置 / 系统升级 /
 * 用户手册 / 问题反馈）和 AOSP 的「系统」二级项（时间与日期 / 系统导航 / 特殊应用权限）
 * 都收进这里。
 *
 * 实现方式是复用厂商的「功能设置」页：把它的布局包进 ScrollView，在原有卡片后面
 * 追加入口卡片。不新增 Fragment 类，避免跨 ClassLoader 的问题。
 */
public final class ExtraPage {

    private static final String CLS_FUNCTION =
            "com.android.settings.zyb.header.ZybDisplayFunctionFragment";

    private static final String FRAG_DATETIME = "com.android.settings.datetime.DateTimeSettings";
    private static final String FRAG_NAV =
            "com.android.settings.gestures.SystemNavigationGestureSettings";
    private static final String FRAG_SPECIAL_ACCESS =
            "com.android.settings.applications.specialaccess.SpecialAccessSettings";
    private static final String FRAG_ZYB_POWER =
            "com.android.settings.zyb.ZybPowerSaveModeFragment";
    private static final String FRAG_ZYB_OTA =
            "com.zuoyebang.iot.pad.lib.ota.fragment.MainOTAFragment";
    private static final String FRAG_ZYB_WEB = "com.android.settings.zyb.ZybWebViewActivity";
    private static final String FRAG_ZYB_FEEDBACK =
            "com.zuoyebang.iot.pad.lib.feedback.ui.fragment.FeedbackHomeFragment";

    private ExtraPage() {
    }

    public static void install(ClassLoader cl) {
        try {
            // 4.0 在 zyb.header 下，4.0.1 挪进了 zyb
            Class<?> cls = XposedHelpers.findClass(SettingsRef.real(cl, CLS_FUNCTION), cl);
            XposedHelpers.findAndHookMethod(cls, "onCreateView", LayoutInflater.class,
                    ViewGroup.class, Bundle.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object result = param.getResult();
                                if (!(result instanceof View)) {
                                    return;
                                }
                                Config.refresh(((View) result).getContext());
                                if (!Config.extraPage) {
                                    return;
                                }
                                SafeHook.setResult(param, build((View) result));
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: extra page failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: extra page hook failed: " + t);
        }
    }

    private static View build(View origin) {
        if (!(origin instanceof LinearLayout)) {
            return origin;
        }
        final LinearLayout column = (LinearLayout) origin;
        final Context ctx = column.getContext();

        // 页面标题「功能设置」→「其他」
        replaceHeaderTitle(column);

        if (Config.transparent || Config.acrylic) {
            column.setBackgroundColor(Color.TRANSPARENT);
        } else if (Config.light) {
            column.setBackgroundColor(0xFFF5F6F8);
        }

        // AOSP「系统」下面的二级项
        addRow(column, ctx, "时间与日期", "自动时间、时区、时间格式", FRAG_DATETIME, false);
        addRow(column, ctx, "系统导航", "手势导航、三键导航", FRAG_NAV, false);
        addRow(column, ctx, "特殊应用权限", "悬浮窗、安装应用、修改系统设置", FRAG_SPECIAL_ACCESS, false);

        // 厂商专有页面
        addRow(column, ctx, "省电设置", "省电模式、自动省电", FRAG_ZYB_POWER, false);
        addRow(column, ctx, "系统升级", "检查更新、OTA 升级", FRAG_ZYB_OTA, false);
        if (!Config.hideManual) {
            addRow(column, ctx, "用户手册", "使用指南", FRAG_ZYB_WEB, true);
        }
        if (!Config.hideFeedback) {
            addRow(column, ctx, "问题反馈", "提交问题和建议", FRAG_ZYB_FEEDBACK, false);
        }

        // 版本水印：进设置就能确认模块是不是真的加载了
        TextView stamp = new TextView(ctx);
        stamp.setText("SettingsEnhance v" + BuildInfo.VERSION);
        stamp.setTextSize(11f);
        stamp.setTextColor(0x66FFFFFF);
        stamp.setGravity(android.view.Gravity.CENTER);
        stamp.setPadding(0, dp(ctx, 30), 0, dp(ctx, 14));
        column.addView(stamp);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        if (origin.getParent() instanceof ViewGroup) {
            ((ViewGroup) origin.getParent()).removeView(origin);
        }
        scroll.addView(origin, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /** 布局里那个大标题 TextView 没有 id，按文本内容找。 */
    private static void replaceHeaderTitle(LinearLayout column) {
        int headerRes = Res.id(column.getContext(), "string", "zyb_head_title_function");
        if (headerRes == 0) {
            return;
        }
        String old = column.getContext().getString(headerRes);
        TextView header = findText(column, old, 0);
        if (header != null) {
            header.setText(SidebarHook.EXTRA_TITLE);
        }
    }

    private static TextView findText(View view, String text, int depth) {
        if (depth > 4) {
            return null;
        }
        if (view instanceof TextView) {
            CharSequence current = ((TextView) view).getText();
            if (current != null && text.contentEquals(current)) {
                return (TextView) view;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findText(group.getChildAt(i), text, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void addRow(LinearLayout parent, Context ctx, String title, String desc,
            final String fragment, final boolean fingerpost) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 20), dp(ctx, 22), dp(ctx, 20), dp(ctx, 22));
        int bg = Res.id(ctx, "drawable", "zyb_device_info_item_bg");
        if (bg != 0) {
            row.setBackgroundResource(bg);
        } else {
            row.setBackgroundColor(0xFF2F333C);
        }
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(ctx);
        titleView.setText(title);
        titleView.setTextSize(18f);
        titleView.setTextColor(0xFFFFFFFF);
        texts.addView(titleView);

        TextView descView = new TextView(ctx);
        descView.setText(desc);
        descView.setTextSize(14f);
        descView.setTextColor(0x99FFFFFF);
        descView.setPadding(0, dp(ctx, 10), dp(ctx, 12), 0);
        texts.addView(descView);

        ImageView arrow = new ImageView(ctx);
        int arrowRes = Res.id(ctx, "drawable", "ic_zyb_right_arrow");
        if (arrowRes != 0) {
            arrow.setImageResource(arrowRes);
        }
        // 借用侧边栏箭头的 id，浅色模式下会自动被反色
        int arrowId = Res.id(ctx, "id", "iv_right_arrow");
        if (arrowId != 0) {
            arrow.setId(arrowId);
        }
        row.addView(arrow, new LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28)));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 16);
        parent.addView(row, lp);

        final String crumb = title;
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (fingerpost) {
                    openFingerpost(v.getContext());
                } else {
                    open(v.getContext(), fragment, crumb);
                }
            }
        });
    }

    private static void open(Context ctx, String fragment, String title) {
        if (!(ctx instanceof Activity)) {
            return;
        }
        try {
            XposedHelpers.callMethod(ctx, "switchToFragment",
                    new Class<?>[]{String.class, Bundle.class, boolean.class, int.class,
                            CharSequence.class},
                    fragment, null, false, 0, title);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: open extra entry failed: " + t);
        }
    }

    /** 用户手册是 Activity（ZybWebViewActivity），走厂商自己的启动逻辑。 */
    private static void openFingerpost(Context ctx) {
        if (!(ctx instanceof Activity)) {
            return;
        }
        try {
            XposedHelpers.callMethod(ctx, "startFingerpostActivity");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: open user manual failed: " + t);
        }
    }

    private static int dp(Context ctx, float value) {
        return Res.dp(ctx, value);
    }
}
