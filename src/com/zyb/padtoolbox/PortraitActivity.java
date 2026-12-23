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
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.res.TypedArray;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 竖屏设置页。
 *
 * <p>这一页刻意不复用工具箱那套卡片 UI：布局、行高、内边距、字号全部照系统设置的
 * preference 行来（{@code res/layout/native_pref_row.xml} 是从
 * {@code com.android.settings/res/layout/preference_material.xml} 抄的结构，
 * 尺寸取 framework 的 {@code ?android:attr/listPreferredItemHeight} 等属性），
 * 主题用 {@link R.style#Theme_NativeSettings}，父主题就是系统设置主题的父主题
 * {@code Theme.DeviceDefault.Settings}，所以看起来跟原生设置是同一套。
 */
public class PortraitActivity extends Activity {

    private static final String SYS_KEY = "se_settings_portrait";

    private static final String[] LABELS = {
            "关闭",
            "智能跟随",
            "强制竖屏",
    };

    private static final String[] DESCRIPTIONS = {
            "不干预，保持系统原本的横屏",
            "开了自动旋转就跟着重力方向走，竖着拿就是竖屏；关着自动旋转就按锁定的方向",
            "设置始终竖屏，不管怎么拿",
    };

    private SharedPreferences prefs;
    private TextView summaryView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        setContentView(R.layout.act_native_page);

        ImageView back = findViewById(R.id.bar_back);
        // 返回箭头直接用当前主题的 homeAsUpIndicator，和系统设置同款
        TypedArray ta = getTheme().obtainStyledAttributes(
                new int[]{android.R.attr.homeAsUpIndicator});
        Drawable up = ta.getDrawable(0);
        ta.recycle();
        if (up != null) {
            back.setImageDrawable(up);
        }
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        LinearLayout rows = findViewById(R.id.rows);
        addRow(rows, "竖屏模式", currentMode(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showModeDialog();
            }
        });
        addFooter(rows);
    }

    /** 一行原生样式的 preference：标题 + 摘要，整行可点。 */
    private void addRow(LinearLayout parent, String title, int mode, View.OnClickListener click) {
        View row = getLayoutInflater().inflate(R.layout.native_pref_row, parent, false);
        TextView titleView = row.findViewById(R.id.row_title);
        titleView.setText(title);
        summaryView = row.findViewById(R.id.row_summary);
        summaryView.setText(LABELS[mode] + " · " + DESCRIPTIONS[mode]);
        row.setOnClickListener(click);
        parent.addView(row);
        addDivider(parent);
    }

    /** 底部灰字说明，和设置页里那种 footer 提示同款。 */
    private void addFooter(LinearLayout parent) {
        TextView footer = new TextView(this);
        footer.setText("这台平板的设置应用在清单里把 146 个页面写死成横屏，"
                + "这里是在运行时把方向请求改掉。改完重新打开设置就生效，不用重启设备；"
                + "「智能跟随」需要系统里打开自动旋转。");
        footer.setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small);
        TypedArray ta = getTheme().obtainStyledAttributes(
                new int[]{android.R.attr.textColorSecondary});
        footer.setTextColor(ta.getColor(0, 0xFF808080));
        ta.recycle();
        int pad = dp(24);
        footer.setPadding(pad, dp(16), dp(16), 0);
        footer.setLineSpacing(dp(3), 1f);
        parent.addView(footer);
    }

    private void addDivider(LinearLayout parent) {
        View divider = new View(this);
        TypedArray ta = getTheme().obtainStyledAttributes(
                new int[]{android.R.attr.listDivider});
        Drawable d = ta.getDrawable(0);
        if (d != null) {
            divider.setBackground(d);
        }
        ta.recycle();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.leftMargin = dp(24);
        parent.addView(divider, lp);
    }

    private void showModeDialog() {
        final int current = currentMode();
        new AlertDialog.Builder(this)
                .setTitle("竖屏模式")
                .setSingleChoiceItems(LABELS, current, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        apply(which);
                        dialog.dismiss();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void apply(int mode) {
        if (mode < Config.PORTRAIT_OFF || mode > Config.PORTRAIT_FORCE) {
            return;
        }
        prefs.edit().putInt(Config.KEY_SETTINGS_PORTRAIT, mode).apply();
        Config.settingsPortrait = mode;
        if (summaryView != null) {
            summaryView.setText(LABELS[mode] + " · " + DESCRIPTIONS[mode]);
        }
        final String cmd = "settings put system " + SYS_KEY + " " + mode;
        final boolean turningOff = mode == Config.PORTRAIT_OFF;
        new Thread(new Runnable() {
            @Override
            public void run() {
                int code = -1;
                try {
                    code = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd}).waitFor();
                } catch (Throwable ignored) {
                }
                if (code != 0) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(PortraitActivity.this,
                                    "写入失败：需要 root 权限，设置不会生效",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
        Toast.makeText(this, turningOff
                ? "已关闭，设置恢复横屏"
                : "已应用，重新打开设置生效", Toast.LENGTH_SHORT).show();
    }

    /**
     * 现读系统设置里的镜像值。prefs 在这台机器上写不进磁盘（目录不可写），
     * 所以开关状态只有 Settings.System 那份是可信的。
     */
    private int currentMode() {
        int v = Config.sysInt(this, SYS_KEY, -1);
        if (v >= 0 && v <= Config.PORTRAIT_FORCE) {
            return v;
        }
        int p = prefs.getInt(Config.KEY_SETTINGS_PORTRAIT, Config.PORTRAIT_OFF);
        return (p >= 0 && p <= Config.PORTRAIT_FORCE) ? p : Config.PORTRAIT_OFF;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
