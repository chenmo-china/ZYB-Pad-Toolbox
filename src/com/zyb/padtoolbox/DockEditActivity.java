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
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 快捷栏自定义页。
 *
 * <p>作业帮学习桌面底部那排快捷入口（名师课 / 练习 / 金牌备考 / 中小学阅读 …）
 * 在 {@code DockDataSource} 里是写死的，按年级选一组。模块在桌面填充快捷栏时
 * （{@code fillDockContainerView}）把实际项目导出成 {@code pkg|label} 列表，
 * 由 {@code ConfigProvider.putDockItems} 用 root 写进 {@code Settings.System}
 * 的 {@code se_dock_items}（base64，避免中文和引号在 settings 命令里出问题）。
 *
 * <p>本页读这份导出列表：每个项目可以关掉（隐藏）、用 ↑↓ 调整顺序；
 * 页面顶部的「启用快捷栏自定义」对应 {@code se_dock_custom}，关着时模块不改快捷栏。
 * 改完要重启桌面进程生效（重新打开桌面即可）。
 */
public class DockEditActivity extends Activity {

    /** 亮色通透玻璃：白玻璃卡叠在虚化壁纸 + 白霜 scrim 上，和主界面同一套视觉。 */
    private static final int CARD = 0xC8FFFFFF;
    private static final int CARD_STROKE = 0x1A000000;
    private static final int DIVIDER = 0x24000000;
    private static final int TEXT = 0xFF1B2230;
    private static final int SUB = 0xFF667084;
    /** 取不到系统动态色时的兜底主色（深蓝，亮色玻璃上够沉稳）。 */
    private static final int FALLBACK_ACCENT = 0xFF2563EB;

    private int accent = FALLBACK_ACCENT;
    private int accentDeep = FALLBACK_ACCENT;
    private int accentSoft = 0x1F2563EB;

    /** 一行（一个快捷栏项）。 */
    private static final class Item {
        String pkg;
        String label;
        boolean shown = true;
        /** true = 手动添加的第三方应用（来自 se_dock_extra，可移除）。 */
        boolean extra;
    }

    private final List<Item> items = new ArrayList<Item>();
    private LinearLayout listBox;
    private LinearLayout contentBox;
    private TextView emptyView;
    private Switch enableSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        resolveColors();
        setContentView(buildRoot());
        reload();
        animateIn(contentBox);
    }

    /** 取系统的 Material You 主色；亮色玻璃上用常规深浅档（600/800），文字才够沉稳。 */
    private void resolveColors() {
        try {
            accent = getColor(android.R.color.system_accent1_600);
            accentDeep = getColor(android.R.color.system_accent1_800);
        } catch (Throwable t) {
            accent = FALLBACK_ACCENT;
            accentDeep = accent;
        }
        accentSoft = alphaOf(accent, 30);
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    // ============================ 视图搭建 ============================

    private View buildRoot() {
        // 亮色玻璃：状态栏/导航栏半透明白，深色图标
        getWindow().setStatusBarColor(0x66FFFFFF);
        getWindow().setNavigationBarColor(0x66FFFFFF);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(GlassTheme.background(this));
        root.setPadding(dp(16), dp(12), dp(16), dp(24));

        // ---- 顶部标题栏 ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(4), dp(4), dp(10));
        root.addView(bar, matchW());

        TextView back = new TextView(this);
        back.setText("‹ 返回");
        back.setTextSize(16);
        back.setTextColor(accent);
        back.setPadding(dp(8), dp(8), dp(16), dp(8));
        back.setBackground(rippleTransparent(12));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back);

        TextView title = new TextView(this);
        title.setText("快捷栏自定义");
        title.setTextSize(20);
        title.setTextColor(TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView reset = new TextView(this);
        reset.setText("恢复默认");
        reset.setTextSize(14);
        reset.setTextColor(accent);
        reset.setPadding(dp(12), dp(8), dp(8), dp(8));
        reset.setBackground(rippleTransparent(12));
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetAll();
            }
        });
        bar.addView(reset);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        contentBox = content;
        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        // ---- 总开关 ----
        LinearLayout switchCard = card();
        LinearLayout switchRow = new LinearLayout(this);
        switchRow.setOrientation(LinearLayout.HORIZONTAL);
        switchRow.setGravity(Gravity.CENTER_VERTICAL);
        switchRow.setPadding(dp(16), dp(14), dp(12), dp(14));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        switchRow.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView swTitle = new TextView(this);
        swTitle.setText("启用快捷栏自定义");
        swTitle.setTextSize(16);
        swTitle.setTextColor(TEXT);
        texts.addView(swTitle);

        TextView swDesc = new TextView(this);
        swDesc.setText("打开后按下面的开关隐藏项目、按上下箭头排序、添加第三方应用；"
                + "关掉恢复作业帮原生快捷栏。改完回桌面即时生效");
        swDesc.setTextSize(12);
        swDesc.setTextColor(SUB);
        swDesc.setLineSpacing(dp(2), 1f);
        swDesc.setPadding(0, dp(4), dp(10), 0);
        texts.addView(swDesc);

        enableSwitch = new Switch(this);
        enableSwitch.setChecked(Config.sysBool(this, "se_dock_custom", false));
        enableSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs().edit().putBoolean(Config.KEY_DOCK_CUSTOM, isChecked).apply();
                putSystem("se_dock_custom", isChecked ? "1" : "0");
            }
        });
        switchRow.addView(enableSwitch);
        switchRow.setBackground(rippleTransparent(16));
        switchCard.addView(switchRow, matchW());
        content.addView(switchCard, matchWcTop(dp(8)));

        // ---- 添加第三方应用 ----
        LinearLayout addCard = card();
        addCard.setClickable(true);
        addCard.setFocusable(true);
        addCard.setBackground(ripple(plainCard(18), 18, alphaOf(accent, 60)));
        pressScale(addCard, 0.985f);
        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        addRow.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView addTv = new TextView(this);
        addTv.setText("＋ 添加应用（第三方）");
        addTv.setTextSize(16);
        addTv.setTextColor(accent);
        addRow.addView(addTv, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView addHint = new TextView(this);
        addHint.setText("从已安装应用里选一个加到快捷栏");
        addHint.setTextSize(12);
        addHint.setTextColor(SUB);
        addRow.addView(addHint);
        addCard.addView(addRow, matchW());
        addCard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAppPicker();
            }
        });
        content.addView(addCard, matchWcTop(dp(10)));

        // ---- 列表容器 ----
        LinearLayout listCard = card();
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(listBox, matchW());

        emptyView = new TextView(this);
        emptyView.setText("还没有记录到快捷栏项目。\n\n"
                + "请先回到桌面（作业帮桌面首页，停在「作业辅导」页），"
                + "等底部快捷栏显示出来后再回到这里。");
        emptyView.setTextSize(14);
        emptyView.setTextColor(SUB);
        emptyView.setLineSpacing(dp(3), 1f);
        emptyView.setPadding(dp(16), dp(18), dp(16), dp(18));
        emptyView.setVisibility(View.GONE);
        listCard.addView(emptyView, matchW());
        content.addView(listCard, matchWcTop(dp(12)));

        TextView hint = new TextView(this);
        hint.setText("说明：列表前面是作业帮桌面按当前年级下发的快捷栏项目（名师课 / 练习 …）；"
                + "后面带「自定义」标记的是手动添加的第三方应用，可以点「移除」删掉。"
                + "每个项目都能开关显示、按上下箭头调整顺序；改完回到桌面即时生效，"
                + "不需要重启桌面进程。总开关关掉时快捷栏恢复作业帮原生样式。");
        hint.setTextSize(12);
        hint.setTextColor(SUB);
        hint.setLineSpacing(dp(2), 1f);
        hint.setPadding(dp(6), dp(12), dp(6), 0);
        content.addView(hint, matchW());

        return root;
    }

    // ============================ 数据 ============================

    /** 从 Settings.System 读导出列表 + 当前隐藏/顺序，组装成 items。 */
    private void reload() {
        items.clear();
        if (enableSwitch != null) {
            enableSwitch.setChecked(Config.sysBool(this, "se_dock_custom", false));
        }
        String raw = Config.sysString(this, Config.SYS_DOCK_ITEMS, "");
        List<Item> parsed = parseItems(raw);
        // 追加手动添加的第三方应用（se_dock_extra）
        Set<String> have = new HashSet<String>();
        for (Item it : parsed) {
            have.add(it.pkg);
        }
        for (Item ex : parseItems(Config.sysString(this, Config.SYS_DOCK_EXTRA, ""))) {
            if (ex.pkg.isEmpty() || have.contains(ex.pkg)) {
                continue;
            }
            ex.extra = true;
            parsed.add(ex);
            have.add(ex.pkg);
        }
        if (parsed.isEmpty()) {
            rebuildList();
            return;
        }

        // 隐藏集合
        Set<String> hidden = splitSet(Config.sysString(this, "se_dock_hidden", ""));
        // 顺序：先按 order 排，不在 order 里的保持原顺序接在后面
        List<String> order = splitList(Config.sysString(this, "se_dock_order", ""));
        if (!order.isEmpty()) {
            List<Item> ordered = new ArrayList<Item>();
            Set<String> used = new HashSet<String>();
            for (String pkg : order) {
                for (Item it : parsed) {
                    if (it.pkg.equals(pkg) && !used.contains(pkg)) {
                        ordered.add(it);
                        used.add(pkg);
                    }
                }
            }
            for (Item it : parsed) {
                if (!used.contains(it.pkg)) {
                    ordered.add(it);
                }
            }
            parsed = ordered;
        }
        for (Item it : parsed) {
            it.shown = !hidden.contains(it.pkg);
        }
        items.addAll(parsed);
        rebuildList();
    }

    /** 解析导出的 base64（{@code pkg|label;pkg|label}）。 */
    private List<Item> parseItems(String raw) {
        List<Item> out = new ArrayList<Item>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        String text;
        try {
            text = new String(Base64.decode(raw, Base64.NO_WRAP), "UTF-8");
        } catch (Throwable t) {
            // 不是 base64 就当明文处理（调试时手动 settings put 过明文）
            text = raw;
        }
        Set<String> seen = new HashSet<String>();
        for (String part : text.split(";")) {
            if (part.isEmpty()) {
                continue;
            }
            String[] kv = part.split("\\|", 2);
            String pkg = kv[0].trim();
            if (pkg.isEmpty() || !seen.add(pkg)) {
                continue;
            }
            Item it = new Item();
            it.pkg = pkg;
            it.label = (kv.length > 1 && kv[1].trim().length() > 0) ? kv[1].trim() : pkg;
            out.add(it);
        }
        return out;
    }

    private void rebuildList() {
        listBox.removeAllViews();
        if (items.isEmpty()) {
            emptyView.setVisibility(View.VISIBLE);
            return;
        }
        emptyView.setVisibility(View.GONE);
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            final Item it = items.get(i);
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(DIVIDER);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
                dlp.leftMargin = dp(16);
                listBox.addView(div, dlp);
            }
            listBox.addView(buildItemRow(it, idx));
        }
    }

    private View buildItemRow(final Item it, final int idx) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(10), dp(8), dp(10));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        texts.addView(nameRow);

        TextView name = new TextView(this);
        name.setText(it.label);
        name.setTextSize(16);
        name.setTextColor(it.shown ? TEXT : SUB);
        nameRow.addView(name);

        if (it.extra) {
            TextView tag = new TextView(this);
            tag.setText("自定义");
            tag.setTextSize(10);
            tag.setTextColor(accentDeep);
            GradientDrawable tg = new GradientDrawable();
            tg.setColor(accentSoft);
            tg.setCornerRadius(dp(7));
            tag.setBackground(tg);
            tag.setPadding(dp(6), dp(2), dp(6), dp(2));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(8);
            nameRow.addView(tag, tlp);
        }

        TextView pkg = new TextView(this);
        pkg.setText(it.pkg);
        pkg.setTextSize(11);
        pkg.setTextColor(SUB);
        texts.addView(pkg);

        // ↑
        TextView up = arrowButton("↑", idx > 0);
        up.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                moveItem(idx, idx - 1);
            }
        });
        row.addView(up);

        // ↓
        TextView down = arrowButton("↓", idx < items.size() - 1);
        down.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                moveItem(idx, idx + 1);
            }
        });
        row.addView(down);

        Switch sw = new Switch(this);
        sw.setChecked(it.shown);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                it.shown = isChecked;
                saveCurrent();
                rebuildList();
            }
        });
        if (it.extra) {
            TextView del = new TextView(this);
            del.setText("移除");
            del.setTextSize(13);
            del.setTextColor(0xFFE5484D);
            del.setPadding(dp(8), dp(6), dp(4), dp(6));
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    removeExtra(it);
                }
            });
            row.addView(del);
        }
        row.addView(sw);
        row.setBackground(rippleTransparent(14));
        return row;
    }

    private TextView arrowButton(String text, boolean enabled) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(18);
        v.setTextColor(enabled ? accent : 0x591B2230);
        v.setGravity(Gravity.CENTER);
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.4f);
        if (enabled) {
            v.setBackground(rippleTransparent(17));
            pressScale(v, 0.88f);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(34), dp(34));
        v.setLayoutParams(lp);
        return v;
    }

    private void moveItem(int from, int to) {
        if (from < 0 || to < 0 || from >= items.size() || to >= items.size()) {
            return;
        }
        Item tmp = items.remove(from);
        items.add(to, tmp);
        saveCurrent();
        rebuildList();
    }

    /** 把当前列表写回 prefs + Settings.System 镜像。 */
    private void saveCurrent() {
        StringBuilder order = new StringBuilder();
        StringBuilder hidden = new StringBuilder();
        for (Item it : items) {
            if (order.length() > 0) {
                order.append(',');
            }
            order.append(it.pkg);
            if (!it.shown) {
                if (hidden.length() > 0) {
                    hidden.append(',');
                }
                hidden.append(it.pkg);
            }
        }
        String orderStr = order.toString();
        String hiddenStr = hidden.toString();
        prefs().edit().putString(Config.KEY_DOCK_ORDER, orderStr)
                .putString(Config.KEY_DOCK_HIDDEN, hiddenStr).apply();
        putSystem("se_dock_order", orderStr);
        putSystem("se_dock_hidden", hiddenStr);
        saveExtra();
        Toast.makeText(this, "已保存，回桌面即生效", Toast.LENGTH_SHORT).show();
    }

    /** 把手动添加的第三方应用写回 prefs + Settings.System（se_dock_extra，base64）。 */
    private void saveExtra() {
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            if (!it.extra) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(it.pkg).append('|').append(it.label);
        }
        String b64 = "";
        try {
            b64 = Base64.encodeToString(sb.toString().getBytes("UTF-8"), Base64.NO_WRAP);
        } catch (Throwable ignored) {
        }
        prefs().edit().putString(Config.KEY_DOCK_EXTRA, b64).apply();
        putSystem("se_dock_extra", b64);
    }

    /** 添加第三方应用：弹已安装应用列表。 */
    private void showAppPicker() {
        final List<String[]> apps = loadAddableApps();
        if (apps.isEmpty()) {
            Toast.makeText(this, "没有可添加的应用", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            labels[i] = apps.get(i)[1] + "\n" + apps.get(i)[0];
        }
        new AlertDialog.Builder(this)
                .setTitle("添加应用到快捷栏")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        addExtra(apps.get(which)[0], apps.get(which)[1]);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 已安装的桌面应用（排除桌面自身和已在列表里的）。 */
    private List<String[]> loadAddableApps() {
        final List<String[]> out = new ArrayList<String[]>();
        try {
            Set<String> exist = new HashSet<String>();
            for (Item it : items) {
                exist.add(it.pkg);
            }
            Intent intent = new Intent(Intent.ACTION_MAIN, null);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = getPackageManager().queryIntentActivities(intent, 0);
            if (ris != null) {
                Set<String> seen = new HashSet<String>();
                for (ResolveInfo ri : ris) {
                    if (ri == null || ri.activityInfo == null) {
                        continue;
                    }
                    String pkg = ri.activityInfo.packageName;
                    if (pkg == null || pkg.equals(getPackageName())) {
                        continue;
                    }
                    if (pkg.equals("com.android.launcher3")
                            || pkg.equals("com.zyb.pad.launcher3")) {
                        continue;
                    }
                    if (exist.contains(pkg) || !seen.add(pkg)) {
                        continue;
                    }
                    CharSequence cs = null;
                    try {
                        cs = ri.loadLabel(getPackageManager());
                    } catch (Throwable ignored) {
                    }
                    String label = cs == null ? pkg : String.valueOf(cs).trim();
                    if (label.isEmpty()) {
                        label = pkg;
                    }
                    out.add(new String[]{pkg, label});
                }
            }
            Collections.sort(out, new Comparator<String[]>() {
                @Override
                public int compare(String[] a, String[] b) {
                    return a[1].compareToIgnoreCase(b[1]);
                }
            });
        } catch (Throwable ignored) {
        }
        return out;
    }

    private void addExtra(String pkg, String label) {
        for (Item it : items) {
            if (it.pkg.equals(pkg)) {
                Toast.makeText(this, "已经在列表里了", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Item it = new Item();
        it.pkg = pkg;
        it.label = label == null || label.isEmpty() ? pkg
                : label.replace("|", "/").replace(";", ",").trim();
        it.shown = true;
        it.extra = true;
        items.add(it);
        // 添加第三方应用属于自定义范围，总开关没开就顺手打开
        if (enableSwitch != null && !enableSwitch.isChecked()) {
            enableSwitch.setChecked(true);
        }
        saveCurrent();
        rebuildList();
        Toast.makeText(this, "已添加，回桌面即时生效", Toast.LENGTH_SHORT).show();
    }

    private void removeExtra(Item it) {
        items.remove(it);
        saveCurrent();
        rebuildList();
        Toast.makeText(this, "已移除", Toast.LENGTH_SHORT).show();
    }

    /** 清空自定义：恢复原生全部显示 + 原生顺序，并清掉手动添加的第三方应用。 */
    private void resetAll() {
        prefs().edit().putString(Config.KEY_DOCK_ORDER, "")
                .putString(Config.KEY_DOCK_HIDDEN, "")
                .putString(Config.KEY_DOCK_EXTRA, "")
                .putBoolean(Config.KEY_DOCK_CUSTOM, false).apply();
        putSystem("se_dock_order", "");
        putSystem("se_dock_hidden", "");
        putSystem("se_dock_extra", "");
        putSystem("se_dock_custom", "0");
        reload();
        Toast.makeText(this, "已恢复默认", Toast.LENGTH_SHORT).show();
    }

    // ============================ 工具 ============================

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences(Config.PREFS, MODE_PRIVATE);
    }

    /** 用 root 写 Settings.System 镜像（和 MainActivity 的 syncSystemString 同一套路）。 */
    private void putSystem(final String key, final String value) {
        final String safe = value == null ? "" : value.replace("'", "");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String cmd = "settings put system " + key + " '" + safe + "'";
                    Runtime.getRuntime().exec(new String[]{"su", "-c", cmd}).waitFor();
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    private static List<String> splitList(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) {
            return out;
        }
        for (String p : s.split(",")) {
            String v = p.trim();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private static Set<String> splitSet(String s) {
        return new HashSet<String>(splitList(s));
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(plainCard(18));
        // 玻璃卡片不叠阴影：半透明底 + 描边已经足够分层
        c.setElevation(dp(1.5f));
        return c;
    }

    // ============================ 视觉 / 动画工具 ============================

    /** 白底圆角卡片背景：圆角 + 细描边（和主界面同一套）。 */
    private GradientDrawable plainCard(float cornerDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(cornerDp));
        bg.setStroke(dp(1), CARD_STROKE);
        return bg;
    }

    /** 给圆角内容包一层水波纹按压反馈（mask 同形状才有圆角波纹）。 */
    private RippleDrawable ripple(GradientDrawable content, float cornerDp, int tint) {
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(cornerDp));
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(tint), content, mask);
    }

    /** 透明内容的水波纹（行 / 按钮的按压反馈）。 */
    private RippleDrawable rippleTransparent(float cornerDp) {
        GradientDrawable content = new GradientDrawable();
        content.setCornerRadius(dp(cornerDp));
        content.setColor(0x00000000);
        return ripple(content, cornerDp, alphaOf(accent, 60));
    }

    /** 按压缩放反馈：按下轻微缩小，抬起弹回。 */
    private void pressScale(final View v, final float pressed) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View vv, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        vv.animate().scaleX(pressed).scaleY(pressed)
                                .setDuration(80)
                                .setInterpolator(new DecelerateInterpolator())
                                .start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        vv.animate().scaleX(1f).scaleY(1f)
                                .setDuration(180)
                                .setInterpolator(new OvershootInterpolator(1.8f))
                                .start();
                        break;
                }
                return false;
            }
        });
    }

    /** 子视图交错淡入 + 轻微上移（页面首次打开时用）。 */
    private void animateIn(ViewGroup box) {
        int n = box.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = box.getChildAt(i);
            c.setAlpha(0f);
            c.setTranslationY(dp(12));
            c.animate().alpha(1f).translationY(0f)
                    .setDuration(230)
                    .setStartDelay(30L * Math.min(i, 6))
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .start();
        }
    }

    private static int alphaOf(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    /** 把 color 往 target 混 f（0~1），用于浅色底上的同色系文字。 */
    private static int mix(int color, int target, float f) {
        float g = 1f - f;
        int r = (int) (((color >> 16) & 0xFF) * g + ((target >> 16) & 0xFF) * f);
        int gr = (int) (((color >> 8) & 0xFF) * g + ((target >> 8) & 0xFF) * f);
        int b = (int) ((color & 0xFF) * g + (target & 0xFF) * f);
        return 0xFF000000 | (r << 16) | (gr << 8) | b;
    }

    private LinearLayout.LayoutParams matchW() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams matchWcTop(int topMargin) {
        LinearLayout.LayoutParams lp = matchW();
        lp.topMargin = topMargin;
        return lp;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
