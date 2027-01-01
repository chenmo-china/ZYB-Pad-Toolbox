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

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 设置主界面。
 *
 * <p>卡片式布局：浅色底 + 白色圆角卡片，顶部一张渐变色头图（图标 + 名称 + 版本胶囊），
 * 下面是激活状态卡、分类卡片（图标 + 标题 + 摘要 + ›）、底部两个动作按钮。
 * 一级页是分类，点进去是二级页，返回即回一级页。
 *
 * <p>配色跟着系统的 Material You 取（{@code system_accent1_*}），取不到就退回内置蓝。
 */
public class MainActivity extends Activity {

    /** 应用显示名，和 res/values/strings.xml 的 app_name 保持一致。 */
    private static final String APP_NAME = "玩机工具箱 Pro";

    /** 心跳视为「刚注入」的有效期。 */
    private static final long HB_FRESH = 5 * 60 * 1000L;

    /** 页面底色（浅冷灰）与卡片白。 */
    private static final int BG = 0xFFF3F5FA;
    private static final int CARD = 0xFFFFFFFF;
    /** 卡片细描边：极淡的黑，让白卡片在亮壁纸/浅底上都有一条干净的轮廓。 */
    private static final int CARD_STROKE = 0x10000000;
    private static final int DIVIDER = 0xFFEFF1F7;
    private static final int TEXT = 0xFF12151B;
    private static final int SUB = 0xFF7A808C;
    private static final int CHEVRON = 0xFFB6BCC7;
    /** 取不到系统动态色时的兜底主色（蓝）。 */
    private static final int FALLBACK_ACCENT = 0xFF2563EB;

    private SharedPreferences prefs;
    private ScrollView scroll;
    private LinearLayout root;
    /** 当前是否在二级页（决定返回键行为）。 */
    private boolean inDetail;

    private int accent = FALLBACK_ACCENT;
    private int accentDeep = FALLBACK_ACCENT;
    private int accentLight = 0xFF60A5FA;
    private int accentSoft = 0xFFE8F2FE;

    /** 开关 key → 控件，用于「互斥」时把另一个关掉。 */
    private static final HashMap<String, Switch> sSwitches = new HashMap<>();
    /** 互斥联动时置 true，避免来回触发写两遍。 */
    private boolean sLinking;

    /** 宽屏（双栏）模式下右侧内容区的标题与内容容器。 */
    private TextView contentTitle;
    private LinearLayout contentBody;
    /** 宽屏侧边栏的分类条目与其标题，选中态高亮用。 */
    private final List<View> sidebarItems = new ArrayList<>();
    private final List<TextView> sidebarLabels = new ArrayList<>();
    /** 宽屏侧边栏当前选中的分类下标；-1 = 无（Intent 项不高亮）。 */
    private int sidebarSelected = -1;
    /** 宽屏侧边栏分类列表的宿主（FrameLayout，用来叠放选中指示条）。 */
    private FrameLayout navListHost;
    /** 侧边栏选中项左侧的小指示条，切分类时滑动过去。 */
    private View sidebarIndicator;

    /** 二级页内容构建器。 */
    private interface Page {
        void build(LinearLayout container);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        // 把上次的心跳时间读回内存：模块进程被杀过也能显示真实注入时间
        StatusStore.load(this);
        resolveColors();

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        if (useWideLayout()) {
            // 平板 / 宽窗口：左侧分类侧边栏常驻，右侧直接显示内容，不再点卡片进二级页
            buildWideShell();
            fadeIn(getWindow().getDecorView());
            return;
        }

        // 窄窗口（浮动窗口等）：退回「一级分类卡片 → 二级页」的单栏导航
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(24));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        fadeIn(getWindow().getDecorView());

        showHome();
    }

    /** 双栏（侧边栏）模式的门槛：内容宽度够放 224dp 侧边栏才用。 */
    private boolean useWideLayout() {
        return getResources().getConfiguration().screenWidthDp >= 600;
    }

    @Override
    public void onBackPressed() {
        if (inDetail) {
            showHome();
            return;
        }
        super.onBackPressed();
    }

    /** 清空页面（切页时用），顺便清掉开关引用避免互斥联动打到已移除的控件。 */
    private void clearRoot() {
        root.removeAllViews();
        sSwitches.clear();
        scroll.scrollTo(0, 0);
    }

    // ============================ 一级页 ============================

    private void showHome() {
        inDetail = false;
        clearRoot();
        buildQuickBar();
        buildHeader();
        buildStatusCard();

        // 分类列表（与宽屏侧边栏共用同一份数据，见 categories()）
        for (Category cat : categories()) {
            if (cat.page != null) {
                addFolder(cat.title, cat.desc, cat.icon, cat.page);
            } else {
                addFolder(cat.title, cat.desc, cat.icon, cat.intent);
            }
        }

        buildActions();
        animateIn(root);
    }

    private void showDetail(String title, Page page) {
        inDetail = true;
        clearRoot();

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(8), dp(4), dp(14));
        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(26);
        back.setTypeface(null, android.graphics.Typeface.BOLD);
        back.setTextColor(accent);
        back.setGravity(android.view.Gravity.CENTER);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showHome();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(28), dp(36)));
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(20);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setTextColor(TEXT);
        bar.addView(titleView);
        // 二级页右上角也放一套快捷操作：改完开关想立刻重启进程时不用先退回首页
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        bar.addView(quickPillsScroll(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(bar, matchWc());

        page.build(root);
        animateIn(root);
    }

    // ============================ 宽屏双栏（侧边栏） ============================

    /** 一个分类：要么是右侧内容页（{@link Page}），要么跳独立 Activity（{@link Intent}）。 */
    private static final class Category {
        final String title;
        final String desc;
        final String icon;
        final Page page;
        final Intent intent;

        Category(String title, String desc, String icon, Page page, Intent intent) {
            this.title = title;
            this.desc = desc;
            this.icon = icon;
            this.page = page;
            this.intent = intent;
        }
    }

    /** 全部分类（窄屏卡片与宽屏侧边栏共用同一份数据）。 */
    private Category[] categories() {
        Category[] base = new Category[]{
                new Category("设置界面", "原生主页 · 单栏 · 透明背景 · 隐藏入口",
                        "ic_cat_settings", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildSettingsPage(container);
                            }
                        }, null),
                new Category("锁屏", "状态栏 · 通知 · 重排 · 双行时钟",
                        "ic_cat_lock", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildLockPage(container);
                            }
                        }, null),
                new Category("快捷设置面板", "分页圆点 · 圆点位置 · 锁屏点铅笔",
                        "ic_cat_qs", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildQsPage(container);
                            }
                        }, null),
                new Category("桌面", "原生多任务 · 原生桌面界面",
                        "ic_cat_launcher", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildLauncherPage(container);
                            }
                        }, null),
                new Category("窗口", "自由窗口 · 浮动窗口模式",
                        "ic_cat_launcher", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildWindowPage(container);
                            }
                        }, null),
                new Category("动画", "打开应用 · 打开多任务 · 分屏 · 倍率",
                        "ic_cat_launcher", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildAnimPage(container);
                            }
                        }, null),
                // 竖屏设置是独立 Activity：那一页要的是原生设置的观感，卡片样式套不进去
                new Category("竖屏设置", "关闭 · 智能跟随 · 强制竖屏",
                        "ic_cat_portrait", null,
                        new Intent(this, PortraitActivity.class)),
                new Category("关于", "作者 · 致谢 · 开源许可",
                        "ic_cat_about", new Page() {
                            @Override
                            public void build(LinearLayout container) {
                                buildAboutPage(container);
                            }
                        }, null),
        };
        if (!Config.devUnlocked) {
            return base;
        }
        Category[] all = java.util.Arrays.copyOf(base, base.length + 1);
        all[base.length] = new Category("开发者选项", "隐藏页 · 重启桌面 · 清空快捷栏",
                "ic_cat_settings", new Page() {
                    @Override
                    public void build(LinearLayout container) {
                        buildDevPage(container);
                    }
                }, null);
        return all;
    }

    /**
     * 宽屏双栏：左侧 224dp 分类侧边栏常驻，右侧直接铺当前分类的内容。
     *
     * <p>和窄屏的「一级卡片 → 二级页」是同一份分类数据（{@link #categories()}），
     * 只是导航方式不同：侧边栏点一下就换右侧内容，没有「进入 / 返回」的层级。
     */
    private void buildWideShell() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setPadding(dp(12), dp(12), dp(12), dp(12));
        outer.setBackgroundColor(BG);

        // ---- 左侧边栏 ----
        LinearLayout sidebar = new LinearLayout(this);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sbBg = new GradientDrawable();
        sbBg.setCornerRadius(dp(22));
        sbBg.setColor(CARD);
        sbBg.setStroke(dp(1), CARD_STROKE);
        sidebar.setBackground(sbBg);
        sidebar.setElevation(dp(1.5f));
        sidebar.setPadding(dp(10), dp(16), dp(10), dp(12));
        outer.addView(sidebar, new LinearLayout.LayoutParams(
                dp(224), LinearLayout.LayoutParams.MATCH_PARENT));

        // 顶部小头：应用图标 + 名称 + 版本
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        head.setPadding(dp(8), 0, dp(8), dp(14));
        ImageView appIv = new ImageView(this);
        Drawable appD = appIcon();
        if (appD != null) {
            appIv.setImageDrawable(appD);
        }
        head.addView(appIv, new LinearLayout.LayoutParams(dp(30), dp(30)));
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htLp =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        htLp.leftMargin = dp(10);
        head.addView(headTexts, htLp);
        TextView appName = new TextView(this);
        appName.setText(APP_NAME);
        appName.setTextSize(15);
        appName.setTypeface(null, android.graphics.Typeface.BOLD);
        appName.setTextColor(TEXT);
        headTexts.addView(appName);
        TextView appVer = new TextView(this);
        appVer.setText("v" + BuildInfo.VERSION + " · LSPosed 模块");
        appVer.setTextSize(11);
        appVer.setTextColor(SUB);
        appVer.setPadding(0, dp(2), 0, 0);
        headTexts.addView(appVer);
        sidebar.addView(head);

        // 分类条目：包一层 FrameLayout 宿主，底部叠一条 3dp 的选中指示条，
        // 切分类时指示条平滑滑到目标行（positionIndicator）
        navListHost = new FrameLayout(this);
        LinearLayout navList = new LinearLayout(this);
        navList.setOrientation(LinearLayout.VERTICAL);
        Category[] cats = categories();
        for (int i = 0; i < cats.length; i++) {
            navList.addView(sidebarItem(cats[i], i));
        }
        navListHost.addView(navList, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        sidebarIndicator = new View(this);
        GradientDrawable indBg = new GradientDrawable();
        indBg.setColor(accent);
        indBg.setCornerRadius(dp(2));
        sidebarIndicator.setBackground(indBg);
        sidebarIndicator.setAlpha(0f);
        FrameLayout.LayoutParams indLp = new FrameLayout.LayoutParams(dp(3), dp(18));
        indLp.leftMargin = dp(3);
        navListHost.addView(sidebarIndicator, indLp);
        sidebar.addView(navListHost, matchWc());

        // 弹性空白 + 底部状态小卡
        sidebar.addView(new View(this),
                new LinearLayout.LayoutParams(1, 0, 1f));
        buildWideStatus(sidebar);

        // ---- 右侧内容区 ----
        LinearLayout contentWrap = new LinearLayout(this);
        contentWrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cwLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        cwLp.leftMargin = dp(12);
        outer.addView(contentWrap, cwLp);

        // 顶栏：当前分类标题 + 快捷操作胶囊
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(2), 0, dp(10));
        contentTitle = new TextView(this);
        contentTitle.setTextSize(22);
        contentTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        contentTitle.setTextColor(TEXT);
        bar.addView(contentTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(quickPillsScroll(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        contentWrap.addView(bar, matchWc());

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        contentBody = new LinearLayout(this);
        contentBody.setOrientation(LinearLayout.VERTICAL);
        contentBody.setPadding(0, 0, dp(4), dp(24));
        sv.addView(contentBody, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        contentWrap.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(outer);
        selectCategory(0);
    }

    /** 侧边栏里的一行分类：图标 + 标题，选中态用 accentSoft 圆角底。 */
    private View sidebarItem(final Category cat, final int index) {
        final LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(android.view.Gravity.CENTER_VERTICAL);
        item.setPadding(dp(12), dp(11), dp(12), dp(11));
        item.setClickable(true);
        item.setFocusable(true);

        ImageView icon = new ImageView(this);
        Drawable d = drawableByName(cat.icon);
        if (d != null) {
            icon.setImageDrawable(d);
        }
        item.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));

        TextView label = new TextView(this);
        label.setText(cat.title);
        label.setTextSize(15);
        label.setTextColor(TEXT);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.leftMargin = dp(10);
        item.addView(label, labelLp);

        item.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (cat.intent != null) {
                    // 独立 Activity 项：只负责打开，不高亮、不换右侧内容
                    startActivity(cat.intent);
                    return;
                }
                selectCategory(index);
            }
        });

        sidebarItems.add(item);
        sidebarLabels.add(label);
        LinearLayout.LayoutParams lp = matchWc();
        lp.topMargin = dp(2);
        item.setLayoutParams(lp);
        return item;
    }

    /** 切换右侧内容页，并同步侧边栏高亮。 */
    private void selectCategory(int index) {
        Category[] cats = categories();
        if (index < 0 || index >= cats.length || cats[index].page == null) {
            return;
        }
        sidebarSelected = index;
        contentTitle.setText(cats[index].title);
        contentBody.removeAllViews();
        sSwitches.clear();
        cats[index].page.build(contentBody);
        animateIn(contentBody);
        positionIndicator(index, true);

        for (int i = 0; i < sidebarItems.size(); i++) {
            boolean sel = (i == index);
            // 选中态和涟漪都画在同一个圆角底上：选中带 accentSoft 底色，
            // 未选中透明，按下时统一出 accent 水波纹
            GradientDrawable content = new GradientDrawable();
            content.setCornerRadius(dp(14));
            content.setColor(sel ? accentSoft : 0x00000000);
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(dp(14));
            mask.setColor(0xFFFFFFFF);
            sidebarItems.get(i).setBackground(new RippleDrawable(
                    ColorStateList.valueOf(alpha(accent, sel ? 46 : 70)), content, mask));
            TextView label = sidebarLabels.get(i);
            label.setTextColor(sel ? accentDeep : TEXT);
            label.setTypeface(null, sel
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    /**
     * 把侧边栏选中指示条平滑移动到 {@code index} 那一行。
     *
     * <p>指示条是一个 3dp 宽的 accent 圆角竖条，叠在分类列表的 FrameLayout 里；
     * 目标位置 = 行的 top + 垂直居中偏移。行还没完成布局时（首次进入）挂到
     * 布局完成之后再做，不带动画。
     */
    private void positionIndicator(final int index, final boolean animate) {
        if (sidebarIndicator == null || navListHost == null
                || index < 0 || index >= sidebarItems.size()) {
            return;
        }
        final View item = sidebarItems.get(index);
        final View ind = sidebarIndicator;
        Runnable place = new Runnable() {
            @Override
            public void run() {
                if (item.getHeight() <= 0 || ind.getHeight() <= 0) {
                    return;
                }
                int target = item.getTop() + (item.getHeight() - ind.getHeight()) / 2;
                if (animate) {
                    ind.animate().translationY(target).alpha(1f)
                            .setDuration(220)
                            .setInterpolator(new DecelerateInterpolator(1.6f))
                            .start();
                } else {
                    ind.animate().cancel();
                    ind.setTranslationY(target);
                    ind.setAlpha(1f);
                }
            }
        };
        if (item.getHeight() > 0) {
            place.run();
        } else {
            navListHost.post(place);
        }
    }

    /** 侧边栏底部的紧凑状态行（和首页状态卡同一套判定，只是尺寸收窄）。 */
    private void buildWideStatus(LinearLayout sidebar) {
        boolean self = isModuleActive();
        long settingsTs = StatusStore.sSettingsTs;
        long systemuiTs = StatusStore.sSystemuiTs;
        boolean anyHeartbeat = settingsTs > 0 || systemuiTs > 0;
        boolean active = self || fresh(settingsTs) || fresh(systemuiTs) || anyHeartbeat;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(active ? accentSoft : 0xFFFDECEC);
        row.setBackground(bg);

        View dot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setColor(active ? accent : 0xFFEF4444);
        dotBg.setCornerRadius(dp(5));
        dot.setBackground(dotBg);
        row.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        if (active) {
            pulse(dot);
        }

        TextView t = new TextView(this);
        t.setText(active ? "模块运行中" : "模块未激活");
        t.setTextSize(12);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setTextColor(active ? accentDeep : 0xFF991B1B);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = dp(8);
        row.addView(t, tLp);

        LinearLayout.LayoutParams lp = matchWc();
        lp.topMargin = dp(8);
        sidebar.addView(row, lp);
    }

    // ============================ 头图 / 状态 / 动作 ============================

    /**
     * 右上角快捷操作栏：重启桌面 / 重启设置 / 重启系统界面 / 打开设置。
     *
     * <p>改完开关后最常做的事就是「把那个进程重启一下让钩子重新加载」，
     * 所以放在首页最上面一行，不用滚到底部。
     *
     * <p>用 {@code View} 撑开左侧空白把按钮推到右边，而不是给每个按钮算固定宽度
     * —— 屏幕密度不一样时固定宽度会错位。
     */
    private void buildQuickBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, dp(2));
        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        row.addView(quickPillsScroll(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams lp = matchWc();
        lp.bottomMargin = dp(10);
        root.addView(row, lp);
    }

    /**
     * 胶囊条外面套一层横向滚动。
     *
     * <p>窗口窄的时候（比如把工具箱本身拖成 50% 浮动窗口）四个胶囊排不下，
     * 直接塞进 LinearLayout 会被裁掉右边两个 —— 用户看到的就是「右上角少了两个按钮」。
     * 套上 {@link HorizontalScrollView} 后宽度受限时它自己变成可滑动，一个都不会丢。
     */
    private View quickPillsScroll() {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hs.addView(quickPills());
        return hs;
    }

    /** 四个快捷操作胶囊，首页和二级页共用。 */
    private LinearLayout quickPills() {
        LinearLayout pills = new LinearLayout(this);
        pills.setOrientation(LinearLayout.HORIZONTAL);
        pills.setGravity(android.view.Gravity.CENTER_VERTICAL);

        pills.addView(quickPill("重启桌面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 同时支持原版 com.android.launcher3 与改包名共存版 com.zyb.pad.launcher3：
                // 装了共存版就重启共存版（实验主用），杀完再把它拉回前台
                // （共存版不是默认 HOME，不会像原版桌面那样被系统自动拉起）；
                // 没装共存版才按原版/默认 HOME 重启。
                if (isPackageInstalled("com.zyb.pad.launcher3")) {
                    restartProcess("com.zyb.pad.launcher3", "桌面",
                            "am start -n com.zyb.pad.launcher3/"
                                    + "com.zuoyebang.iot.pad.launcher.LauncherActivity");
                } else {
                    String home = defaultHomePackage();
                    String target = "com.android.launcher3".equals(home)
                            ? home : "com.android.launcher3";
                    restartProcess(target, "桌面", null);
                }
            }
        }), pillLp(0));

        pills.addView(quickPill("重启设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                restartProcess("com.android.settings", "设置", null);
            }
        }), pillLp(8));

        pills.addView(quickPill("重启界面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                restartProcess("com.android.systemui", "系统界面", null);
            }
        }), pillLp(8));

        pills.addView(quickPill("打开设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSystemSettings();
            }
        }), pillLp(8));

        return pills;
    }

    private LinearLayout.LayoutParams pillLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(leftMargin);
        return lp;
    }

    /** 右上角那种小胶囊按钮：白底 + 细边框 + 主色字，按下有水波纹和轻微缩放。 */
    private TextView quickPill(String text, View.OnClickListener listener) {
        TextView pill = new TextView(this);
        pill.setText(text);
        pill.setTextSize(12);
        pill.setIncludeFontPadding(false);
        pill.setTypeface(null, android.graphics.Typeface.BOLD);
        pill.setTextColor(accentDeep);
        pill.setGravity(android.view.Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(CARD);
        bg.setStroke(dp(1), alpha(accent, 64));
        pill.setBackground(ripple(bg, 14, alpha(accent, 70)));
        pill.setPadding(dp(13), dp(8), dp(13), dp(8));
        pill.setOnClickListener(listener);
        pressScale(pill, 0.95f);
        return pill;
    }

    /**
     * 用 root 杀掉某个系统进程，让它重新起来（钩子随之重新加载）。
     *
     * <p>桌面进程被杀后 ActivityManager 会自动把它拉起来（它是 HOME），
     * 所以不用额外 {@code am start}；设置和系统界面同理（SystemUI 是常驻进程，
     * 设置是被打开时才起，所以「重启设置」的实际效果是下次打开是新进程）。
     *
     * <p>{@code su -c} 后面那串是交给 shell 执行的，{@code $(pidof ...)} 才会展开。
     */
    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前默认桌面（HOME）的包名，拿不到返回 null。 */
    private String defaultHomePackage() {
        try {
            android.content.Intent home = new android.content.Intent(
                    android.content.Intent.ACTION_MAIN);
            home.addCategory(android.content.Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(
                    home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void restartProcess(final String pkg, final String label, final String extra) {
        Toast.makeText(this, "正在重启" + label + "…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                int code = -1;
                try {
                    code = Runtime.getRuntime().exec(new String[]{"su", "-c",
                            "kill -9 $(pidof " + pkg + ")"}).waitFor();
                } catch (Throwable ignored) {
                }
                if (extra != null) {
                    try {
                        Thread.sleep(700L);
                    } catch (InterruptedException ignored) {
                    }
                    try {
                        Runtime.getRuntime().exec(new String[]{"su", "-c", extra}).waitFor();
                    } catch (Throwable ignored) {
                    }
                }
                // su 被拒时告诉用户，不然「点了没反应」只会以为模块坏了
                if (code != 0) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this,
                                    "重启" + label + "失败：需要 root 权限",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }

    private void openSystemSettings() {
        Intent intent = getPackageManager().getLaunchIntentForPackage("com.android.settings");
        if (intent == null) {
            Toast.makeText(this, "没有找到设置应用", Toast.LENGTH_SHORT).show();
            return;
        }
        startActivity(intent);
    }

    private void buildHeader() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{accentDeep, accentLight});
        bg.setCornerRadius(dp(26));
        card.setBackground(bg);
        card.setPadding(dp(20), dp(20), dp(20), dp(18));

        TextView title = new TextView(this);
        title.setText(APP_NAME);
        title.setTextSize(24);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(CARD);
        title.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Drawable icon = appIcon();
        if (icon != null) {
            icon.setBounds(0, 0, dp(36), dp(36));
            title.setCompoundDrawables(icon, null, null, null);
            title.setCompoundDrawablePadding(dp(12));
        }
        card.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("设置界面 · 锁屏 · 快捷面板，一站式定制");
        subtitle.setTextSize(13);
        subtitle.setTextColor(0xD9FFFFFF);
        subtitle.setPadding(dp(2), dp(8), 0, dp(14));
        card.addView(subtitle);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        card.addView(chips);
        chips.addView(chip("v" + BuildInfo.VERSION));
        chips.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        chips.addView(chip("LSPosed 模块"));

        LinearLayout.LayoutParams lp = matchWc();
        root.addView(card, lp);
    }

    /**
     * 激活状态卡：三条证据取并集（自检 / 心跳新鲜 / 曾经有过心跳），
     * 只要有一条成立就算「在跑」——只靠自检的话，没把工具箱加进作用域的用户会误判未激活。
     */
    private void buildStatusCard() {
        boolean self = isModuleActive();
        long settingsTs = StatusStore.sSettingsTs;
        long systemuiTs = StatusStore.sSystemuiTs;
        boolean anyHeartbeat = settingsTs > 0 || systemuiTs > 0;
        boolean active = self || fresh(settingsTs) || fresh(systemuiTs) || anyHeartbeat;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(22));
        bg.setColor(active ? accentSoft : 0xFFFDECEC);
        bg.setStroke(dp(1), CARD_STROKE);
        card.setBackground(bg);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.addView(head);
        View dot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setColor(active ? accent : 0xFFEF4444);
        dotBg.setCornerRadius(dp(7));
        dot.setBackground(dotBg);
        head.addView(dot, new LinearLayout.LayoutParams(dp(14), dp(14)));
        if (active) {
            pulse(dot);
        }
        TextView state = new TextView(this);
        state.setText(active ? "模块运行中" : "模块未激活");
        state.setTextSize(16);
        state.setTypeface(null, android.graphics.Typeface.BOLD);
        state.setTextColor(active ? accentDeep : 0xFF991B1B);
        state.setPadding(dp(10), 0, 0, 0);
        head.addView(state);

        TextView desc = new TextView(this);
        if (self) {
            desc.setText("自检通过：LSPosed 已把模块加载进本应用进程");
        } else if (fresh(settingsTs) || fresh(systemuiTs)) {
            desc.setText("作用域进程刚上报过心跳，说明钩子已经在跑");
        } else if (anyHeartbeat) {
            desc.setText("作用域进程上报过心跳，但这轮还没重启过；需要时点下方「重启系统界面」");
        } else {
            desc.setText("还没收到任何注入标记：请在 LSPosed 中启用本模块，"
                    + "勾选「设置」和「系统界面」作用域，然后重启这两个进程");
        }
        desc.setTextSize(12);
        desc.setLineSpacing(dp(2), 1f);
        desc.setTextColor(active ? mix(accentDeep, CARD, 0.25f) : 0xFFB05B5B);
        desc.setPadding(dp(2), dp(6), 0, 0);
        card.addView(desc);

        LinearLayout scopeRow = new LinearLayout(this);
        scopeRow.setOrientation(LinearLayout.HORIZONTAL);
        scopeRow.setPadding(dp(2), dp(12), 0, 0);
        card.addView(scopeRow);
        scopeRow.addView(scopeChip("设置进程", settingsTs));
        scopeRow.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        scopeRow.addView(scopeChip("系统界面", systemuiTs));

        LinearLayout.LayoutParams lp = matchWc();
        lp.topMargin = dp(12);
        root.addView(card, lp);
    }

    /**
     * 首页底部只留一行说明文字。
     *
     * <p>原来这里有两个大按钮（打开设置 / 重启系统界面），现在全部搬到右上角的
     * 快捷操作栏里了，底部再放一遍是重复的，已经去掉。
     */
    private void buildActions() {
        TextView footer = new TextView(this);
        footer.setText("模块需在 LSPosed 中启用并勾选「设置」和「系统界面」作用域，"
                + "然后重启这两个进程，钩子才会加载。");
        footer.setTextSize(12);
        footer.setTextColor(SUB);
        footer.setGravity(android.view.Gravity.CENTER);
        footer.setLineSpacing(dp(2), 1f);
        footer.setPadding(0, dp(18), 0, 0);
        root.addView(footer);
    }

    // ============================ 各分类内容 ============================

    private void buildSettingsPage(LinearLayout container) {
        LinearLayout card = newCard();
        container.addView(card, matchWc());
        addSwitch(card, "设置主页用原生列表",
                "开：主页换成原生单栏列表（网络和互联网 / 应用 / 通知…），"
                        + "厂商入口收进「系统 → 其他」；关：保留厂商页面，只按下面的单栏规则去掉左栏",
                Config.KEY_NATIVE_HOME);
        addDivider(card);
        addSwitch(card, "横屏也用单栏",
                "单栏 = 藏掉左边那列分类栏，内容占满整宽。竖屏一直单栏；"
                        + "关掉这个开关，横屏会恢复成厂商原来的「左栏 + 右栏」双栏",
                Config.KEY_LANDSCAPE_SINGLE);
        addDivider(card);
        addSwitch(card, "透明背景", "设置窗口背景透明，露出后面的桌面/壁纸",
                Config.KEY_TRANSPARENT);
        addDivider(card);
        addSwitch(card, "浅色模式", "把设置界面从深色翻成浅色（侧边栏、列表、文字一起变）",
                Config.KEY_LIGHT);
        addDivider(card);
        addSwitch(card, "强制重染深色背景",
                "开：透明模式下，厂商色以外的深色背景也一起变透明"
                        + "（Android 14 动态取色的页面靠它才不会一半深灰一半透明）；"
                        + "关：只处理厂商写死的三个色值，第三方页面可能保持原样",
                Config.KEY_DEEP_RECOLOR);
        addDivider(card);
        addSwitch(card, "侧边栏按 AOSP 整理",
                "一级菜单只放 AOSP 顶层项，厂商专有页面和系统二级项收进「其他」二级菜单",
                Config.KEY_EXTRA_PAGE);
        addDivider(card);
        addSwitch(card, "隐藏「用户手册」", "从「其他」二级菜单里去掉用户手册入口",
                Config.KEY_HIDE_MANUAL);
        addDivider(card);
        addSwitch(card, "隐藏「问题反馈」", "从「其他」二级菜单里去掉问题反馈入口",
                Config.KEY_HIDE_FEEDBACK);

        container.addView(newHint("开关保存后立即生效；如果设置页面已经打开，退出重进一次即可。\n"
                + "「原生列表」关掉后主页还是厂商那一套，只是不再有左栏；"
                + "横屏想回到「左栏 + 右栏」，把「横屏也用单栏」关掉。"));
    }

    private void buildLockPage(LinearLayout container) {
        LinearLayout card = newCard();
        container.addView(card, matchWc());
        addSwitch(card, "隐藏锁屏状态栏",
                "隐藏锁屏顶部的时间、电池、信号那一行", Config.KEY_LOCK_STATUSBAR);
        addDivider(card);
        addSwitch(card, "隐藏锁屏通知",
                "锁屏不再显示通知卡片；解锁后下拉通知栏不受影响", Config.KEY_LOCK_NOTIFY);
        addDivider(card);
        addSwitch(card, "锁屏布局重排",
                "时钟移到左上角、通知放到时钟右侧、相机放到右下角", Config.KEY_LOCK_LAYOUT);
        addDivider(card);
        addSwitch(card, "通知卡片美化",
                "给锁屏通知加圆角半透明底板和内边距，看起来更整齐", Config.KEY_LOCK_NOTIFY_STYLE);
        addDivider(card);
        addSwitch(card, "锁屏时钟双行显示",
                "把一行 09:32 换成 07 / 31 这种两行堆叠的大时钟；关掉则保持系统默认的单行",
                Config.KEY_LOCK_CLOCK_DOUBLE);

        container.addView(newHint("锁屏相关开关跑在「系统界面」进程里，需要在 LSPosed 作用域里"
                + "额外勾选「系统界面 / com.android.systemui」，然后重启一次系统界面（或重启设备）"
                + "才生效。「布局重排」和「双行时钟」是两件独立的事，可以同时开：重排负责位置，"
                + "双行只改时钟的换行格式。"));
    }

    private void buildQsPage(LinearLayout container) {
        LinearLayout card = newCard();
        container.addView(card, matchWc());
        addSwitch(card, "隐藏分页圆点",
                "下拉面板磁贴下方那排小圆点不再显示，翻页仍可左右滑动", Config.KEY_QS_HIDE_DOTS);
        addDivider(card);
        addSwitch(card, "分页圆点移到时钟右侧",
                "小圆点从磁贴下方挪到顶部时间右边，和时钟同一行", Config.KEY_QS_DOTS_CLOCK);
        addDivider(card);
        addSwitch(card, "允许锁屏点铅笔（编辑磁贴）",
                "默认关闭：锁屏时铅笔会变暗、点了只弹提示不进编辑面板，防止误触或被别人改磁贴；"
                        + "勾选后锁屏也能直接编辑。此项改完立即生效，无需重启系统界面",
                Config.KEY_QS_EDIT_KEYGUARD);

        container.addView(newHint("这三项作用于「系统界面」进程，改完需要重启一次系统界面"
                + "（或重启设备）才生效。前两项互斥，打开一个会自动关掉另一个。"));
    }

    private void buildLauncherPage(LinearLayout container) {
        LinearLayout card = newCard();
        container.addView(card, matchWc());
        addSwitch(card, "原生多任务",
                "把多任务底部换成 LineageOS 的样式：屏幕截图 / 全部清除 / 拆分三个文字按钮居中一排，"
                        + "去掉作业帮那个圆形垃圾桶浮钮；同时修好「桌面不是默认桌面时，点卡片进不去应用」"
                        + "（系统只放行默认桌面调 startActivityFromRecents，失败时改用 moveTaskToFront 兜底）",
                Config.KEY_NATIVE_RECENTS);
        addDivider(card);
        addSwitch(card, "原生桌面界面",
                "作业帮的桌面本来就是 AOSP 的 QuickstepLauncher，它只在上面叠了一层自己的东西"
                        + "（顶部标题栏、加载进度条、负一屏、调试日志）。打开这个开关把叠上去的那层藏掉，"
                        + "露出原生桌面",
                Config.KEY_NATIVE_LAUNCHER);

        addDivider(card);
        addSwitch(card, "原生桌面抽屉",
                "按住桌面图标拖动时，屏幕顶部会出现原生的「× 移除」和「🗑 卸载」按钮，"
                        + "按钮样式和行为保持原生不变。拖到「× 移除」松手只把图标从桌面拿掉，"
                        + "应用仍留在抽屉里、不卸载、不隐藏；拖到「卸载」照旧卸载应用。\n\n"
                        + "打开这个开关时，被「移除」的桌面图标会被记下来；关掉这个开关后，"
                        + "之前被移除的图标会全部自动放回原来的位置。小组件的移除也统一用这个"
                        + "拖动「× 移除」样式（原生），不受这个开关控制。"
                        + "此开关即时生效（首次安装模块后需重启一次桌面进程加载钩子）",
                Config.KEY_NATIVE_DRAWER);

        addDivider(card);
        addSwitch(card, "抽屉 / 多任务背景透明",
                "原生桌面（Quickstep）的抽屉和多任务默认盖一层纯色背景（allAppsScrimColor / "
                        + "overviewScrimColor），作业帮桌面下模块自绘的抽屉也是整块实色底色，"
                        + "同样都把壁纸全挡住了。打开后按下面「背景不透明度」调节：原生桌面把纯色"
                        + "遮罩改成半透明/透明；作业帮桌面下模块自绘的抽屉则直接铺一张系统壁纸，"
                        + "再在上面盖可调透明度的遮罩（0% = 清晰看到系统壁纸，100% = 纯色），"
                        + "不会把桌面图标一起透出来。多任务也直接看到壁纸，"
                        + "原生抽屉顶部搜索栏区域的保护色和状态栏遮罩也一起去掉。"
                        + "关掉就回到原来的纯色背景。改完要重启桌面进程生效",
                Config.KEY_SCRIM_TRANSPARENT);
        addScrimOpacityRow(card);
        container.addView(newHint("「背景不透明度」0% = 完全透明直接露壁纸，100% = 原生实色，"
                + "中间值是半透明。这台设备的 SurfaceFlinger 没有背景模糊能力"
                + "（ro.surface_flinger.supports_background_blur 为空），做不了模糊，"
                + "只能靠不透明度调节。"));

        addDivider(card);
        addSwitch(card, "抽屉背景显示系统壁纸",
                "作业帮桌面的抽屉底下不画壁纸，透明后只会露出窗口底色。打开后抽屉（包括"
                        + "共存版 com.zyb.pad.launcher3）弹出来时会在最底层铺一张当前系统壁纸，"
                        + "上面再叠抽屉图标。和上面的「背景不透明度」配合使用：0% 就是完整壁纸，"
                        + "调高只是把壁纸压暗。关掉则保持原样",
                Config.KEY_DRAWER_WALLPAPER);
        addScaleRow(card, "桌面图标大小", Config.KEY_ICON_SCALE,
                Config.ICON_SCALE_DEFAULT, Config.ICON_SCALE_MIN, Config.ICON_SCALE_MAX);
        addScaleRow(card, "抽屉图标大小", Config.KEY_DRAWER_ICON_SCALE,
                Config.ICON_SCALE_DEFAULT, Config.ICON_SCALE_MIN, Config.ICON_SCALE_MAX);
        container.addView(newHint("图标大小 100% = 原生；默认 85% 比原来小一圈，"
                + "而格子尺寸保持原生不变，所以图标之间的间距看起来更大。改完要重启桌面进程生效。"
                + "「抽屉背景显示系统壁纸」默认开，只影响抽屉；不透明度 0% 时壁纸完整显示。"));

        addDivider(card);
        addSwitch(card, "快捷栏在「更多」页始终显示",
                "作业帮学习桌面底部那排快捷栏（名师课 / 练习 / 金牌备考 …）只画在学科页上，"
                        + "切到顶部「更多」（我的应用图标页）就消失了。打开后切到「更多」页时"
                        + "快捷栏会临时挪到最上层继续显示，离开再放回原位。关掉保持原样。"
                        + "改完要重启桌面进程生效",
                Config.KEY_DOCK_ALLAPPS);
        addDivider(card);
        addSwitch(card, "快捷栏自定义",
                "打开后可以关掉不想看的快捷栏项目、用 ↑↓ 调整先后顺序（在下面「快捷栏自定义」"
                        + "里编辑）。关掉则恢复作业帮原生快捷栏。改完要重启桌面进程生效",
                Config.KEY_DOCK_CUSTOM);
        addDivider(card);
        addActionRow(card, "快捷栏自定义（编辑）",
                "打开后可以关掉不想看的快捷栏项目、用 ↑↓ 调整先后顺序（需要先打开过一次"
                        + "作业帮桌面的「作业辅导」页，让模块记录下当前快捷栏有哪些项目）。"
                        + "记得在上面的开关里启用「快捷栏自定义」才会生效",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startActivity(new Intent(MainActivity.this, DockEditActivity.class));
                    }
                });

        addDivider(card);
        addSwitch(card, "桌面竖屏",
                "作业帮把桌面焊死在横屏，而多任务就跑在桌面这个界面里 —— 所以要让多任务能竖着用，"
                        + "必须先让桌面能竖。打开后桌面跟着重力方向走；竖着进多任务就是竖版布局。"
                        + "改完要重启桌面进程才生效",
                Config.KEY_LAUNCHER_PORTRAIT);

        addDivider(card);
        addSwitch(card, "LineageOS 对齐窗口",
                "多任务用网格排版：当前应用一张大卡居中，后台卡片缩到一半、贴着左边缘竖排一列，"
                        + "滑到最后一个就停住。关掉退回作业帮原本的横向翻页",
                Config.KEY_LOS_ALIGN);

        addDivider(card);
        addSwitch(card, "大卡高度对齐双小卡",
                "原生大卡只和一行小卡差不多高，右边会空出下半屏。打开后把大卡往下拉长，"
                        + "高度正好等于左边两行小卡加上中间那道行距 —— 右边整列填满，"
                        + "上沿和下沿都跟小卡齐平。关掉就回到原来的比例",
                Config.KEY_BIG_CARD_TALL);

        addDivider(card);
        addSwitch(card, "强制大卡 3 倍宽",
                "只把大卡宽度改成小卡的 3 倍，高度保持原生那一条 —— 适合不想让大卡变高、"
                        + "只想让它变宽的情况。和上面那个「对齐双小卡」互不影响："
                        + "那个本身就已经是 3 倍宽了，所以两个都开等于只开上面那个",
                Config.KEY_BIG_CARD_WIDE);

        addDivider(card);
        addSwitch(card, "空状态显示图标",
                "多任务里没有任务时，显示原生那个「三张卡片轮廓」的图标，"
                        + "图标在上、文字在下、整体居中。关掉后完全交给系统自己画"
                        + "（注意：这套 ROM 空状态会整体右移小半屏，那是它自己的问题）",
                Config.KEY_EMPTY_ICON);

        addDivider(card);
        addSwitch(card, "分屏（实验性）",
                "打开后多任务底部出现「拆分」按钮，长按卡片图标也会多出「左侧分屏 / 右侧分屏」。"
                        + "注意：这套 ROM 的 split-select 状态机是残的，进去后可能退不出来（要重启设备），"
                        + "所以默认关着",
                Config.KEY_SPLIT_EXPERIMENT);

        addDivider(card);
        addChoiceRow(card, "分屏落位",
                "点「拆分」后当前应用落在哪半边（仅分屏（实验性）打开时有效）。左侧 / 右侧只能选一个",
                Config.KEY_SPLIT_SIDE,
                new String[]{"左侧", "右侧"},
                new int[]{Config.SPLIT_LEFT, Config.SPLIT_RIGHT},
                Config.SPLIT_RIGHT);

        container.addView(newHint("这两项跑在桌面进程里（原版 com.android.launcher3 / "
                + "改包名共存版 com.zyb.pad.launcher3），需要在 LSPosed 作用域里勾选对应桌面，"
                + "然后重启一次桌面进程才生效。"
                + "也可用 root 重启：am force-stop <桌面包名>"));
    }

    /** 窗口页：自由窗口。 */
    private void buildWindowPage(LinearLayout container) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        container.addView(card, matchWc());

        addSwitch(card, "自由窗口模式",
                "打开后应用可以以可拖拽、可缩放的浮动窗口运行：在多任务里长按应用图标，"
                        + "或者从通知长按，会多出「自由窗口」入口。"
                        + "同时会把 force_resizable_activities 一起打开，"
                        + "否则很多应用进浮动窗口会黑屏",
                Config.KEY_FREEFORM);

        addDivider(card);
        addSwitch(card, "自定义窗口大小",
                "开：浮动窗口按下面设的宽高打开，居中摆放。"
                        + "关：交给系统自己算（大概是屏幕的 3/4，位置也由系统定）。"
                        + "注意：如果发起方自己带了尺寸（比如你手动拖过窗口），会优先用它的",
                Config.KEY_FREEFORM_CUSTOM);
        addPercentRow(card, "窗口宽度", Config.KEY_FREEFORM_W, Config.freeformW, 70);
        addPercentRow(card, "窗口高度", Config.KEY_FREEFORM_H, Config.freeformH, 70);

        addDivider(card);
        addSwitch(card, "小窗置顶",
                "开：按主页键回到桌面后，刚用过的那个小窗会自动浮回最上层，"
                        + "不会被桌面盖住。关：按主页键小窗就被桌面盖住（系统原生表现）。\n\n"
                        + "注意：系统的层级规则是「谁获得焦点谁在上面」，所以你点桌面空白处时，"
                        + "桌面会重新升到最前，小窗还是会被压下去——这一点绕不过去",
                Config.KEY_FREEFORM_ONTOP);

        addDivider(card);
        addSwitch(card, "导航栏透明",
                "开：三键导航栏背景永远透明，露出下面的桌面壁纸。"
                        + "有小窗或分屏浮在桌面上时，底部也不会变成一条黑边。\n\n"
                        + "关：交给系统自己判断——只有全屏应用时才透壁纸，"
                        + "小窗/分屏时系统会退回不透明背景（纯黑）。\n\n"
                        + "这项改的是系统界面进程里的导航栏背景，需要重启系统界面生效",
                Config.KEY_NAVBAR_TRANSPARENT);

        container.addView(newHint("这项改的是系统全局开关（enable_freeform_support + "
                + "force_resizable_activities），由「系统界面」进程写入。"
                + "改完需要重启一次系统界面或整机重启才生效：\n\n"
                + "su -c \"killall com.android.systemui\"\n\n"
                + "如果重启后长按图标仍然没有「自由窗口」，说明这套 ROM 的 "
                + "ActivityTaskManagerService 把 freeform 分支裁掉了，那就没办法了。"));
    }

    /** 动画加速页：三个开关 + 一个倍率。 */
    private void buildAnimPage(LinearLayout container) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        container.addView(card, matchWc());

        addSwitch(card, "打开应用动画",
                "图标放大、窗口从图标位置展开的那段。原生 450 毫秒",
                Config.KEY_ANIM_LAUNCH);

        addDivider(card);
        addSwitch(card, "打开多任务动画",
                "桌面缩放 + 卡片归位的那段。原生 380 毫秒（手势）/ 250 毫秒（三键）",
                Config.KEY_ANIM_RECENTS);

        addDivider(card);
        addSwitch(card, "分屏动画",
                "进入/退出分屏时两个窗口的移动。跑在 SystemUI 进程里",
                Config.KEY_ANIM_SPLIT);

        addDivider(card);
        addChoiceRow(card, "动画倍率",
                "按比例缩放，不是砍固定值。70 = 快 30%，130 = 慢 30%。"
                        + "三个开关都关掉时这个值不起作用。缩放后最短保留 80 毫秒，"
                        + "再快就看不清了",
                Config.KEY_ANIM_SCALE,
                new String[]{"快 40%", "快 30%", "快 15%", "原速", "慢 20%"},
                new int[]{60, 70, 85, 100, 120},
                100);

        container.addView(newHint("动画倍率和三个开关都是独立读的："
                + "打开应用 / 打开多任务跑在桌面进程（原版 com.android.launcher3 / "
                + "共存版 com.zyb.pad.launcher3），分屏跑在 SystemUI 进程。"
                + "改完要重启对应进程才生效。"));
    }

    private int devTapCount;
    private long devTapLast;

    private void buildAboutPage(LinearLayout container) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        container.addView(card, matchWc());

        TextView name = new TextView(this);
        name.setText(APP_NAME);
        name.setTextSize(17);
        name.setTypeface(null, android.graphics.Typeface.BOLD);
        name.setTextColor(TEXT);
        card.addView(name);
        TextView ver = creditLine("版本 " + BuildInfo.VERSION + " · LSPosed 模块");
        ver.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onVersionTap();
            }
        });
        card.addView(ver);
        card.addView(creditLine("作者 QQ：937856137"));
        card.addView(creditLine("由 WorkBuddy 协助完成"));
        card.addView(creditLine("开发者选项放行逻辑来自 QQ 84156360 的 Arashi"));
        card.addView(creditLine("本模块遵循 GPL-3.0 开源许可，源码随模块一起提供"));
        card.addView(creditLine(Config.devUnlocked
                ? "软件开发者选项已解锁：左侧栏「开发者选项」"
                : "连点上面的版本号 5 次可解锁软件开发者选项"));
    }

    /** 「关于」页版本号连点 5 次解锁软件开发者选项（隐藏分类）。 */
    private void onVersionTap() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - devTapLast > 2000L) {
            devTapCount = 0;
        }
        devTapLast = now;
        if (Config.devUnlocked) {
            Toast.makeText(this, "软件开发者选项已解锁", Toast.LENGTH_SHORT).show();
            return;
        }
        devTapCount++;
        int left = 5 - devTapCount;
        if (left > 0) {
            Toast.makeText(this, "再点 " + left + " 次解锁软件开发者选项", Toast.LENGTH_SHORT).show();
            return;
        }
        devTapCount = 0;
        Config.devUnlocked = true;
        prefs.edit().putBoolean(Config.KEY_DEV_UNLOCKED, true).apply();
        Toast.makeText(this, "已解锁软件开发者选项", Toast.LENGTH_SHORT).show();
        recreate();
    }

    /** 软件开发者选项（关于页连点版本号 5 次解锁的隐藏页）。 */
    private void buildDevPage(LinearLayout container) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        container.addView(card, matchWc());

        TextView title = new TextView(this);
        title.setText("软件开发者选项");
        title.setTextSize(17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(TEXT);
        card.addView(title);
        card.addView(creditLine("在「关于」页连点版本号 5 次解锁的隐藏页，放一些调试和重置工具。"));
        card.addView(creditLine("模块版本：" + BuildInfo.VERSION));
        card.addView(creditLine("设备：" + android.os.Build.MODEL + " / Android "
                + android.os.Build.VERSION.RELEASE));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(12), 0, 0);
        card.addView(btns);

        Button restart = actionButton("重启桌面进程", true);
        restart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String target = "com.android.launcher3";
                try {
                    if (getPackageManager().getPackageInfo("com.zyb.pad.launcher3", 0) != null) {
                        target = "com.zyb.pad.launcher3";
                    }
                } catch (Throwable ignored) {
                }
                restartProcess(target, "桌面", null);
            }
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(8);
        btns.addView(restart, lp1);

        Button clearDock = actionButton("清空快捷栏自定义", false);
        clearDock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clearDockCustom();
            }
        });
        btns.addView(clearDock, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        container.addView(newHint("说明：清空快捷栏自定义会恢复原生快捷栏项目、顺序，"
                + "并删掉手动添加的第三方应用（需要重启桌面进程生效）。"));
    }

    /** 清空快捷栏自定义的 prefs + Settings.System 镜像键。 */
    private void clearDockCustom() {
        prefs.edit().putString(Config.KEY_DOCK_ORDER, "")
                .putString(Config.KEY_DOCK_HIDDEN, "")
                .putString(Config.KEY_DOCK_EXTRA, "")
                .putBoolean(Config.KEY_DOCK_CUSTOM, false).apply();
        final String[] keys = {"se_dock_order", "se_dock_hidden", "se_dock_extra", "se_dock_custom"};
        final String[] vals = {"", "", "", "0"};
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < keys.length; i++) {
                    try {
                        Runtime.getRuntime().exec(new String[]{"su", "-c",
                                "settings put system " + keys[i] + " '" + vals[i] + "'"}).waitFor();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }).start();
        Toast.makeText(this, "已清空快捷栏自定义", Toast.LENGTH_SHORT).show();
    }

    // ============================ 卡片 / 行 ============================

    private void addFolder(String title, String desc, String iconName, final Page page) {
        addFolder(title, desc, iconName, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDetail(title, page);
            }
        });
    }

    private void addFolder(String title, String desc, String iconName, final Intent intent) {
        addFolder(title, desc, iconName, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(intent);
            }
        });
    }

    private void addFolder(String title, String desc, String iconName,
            View.OnClickListener click) {
        LinearLayout card = newCard();
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(16), dp(14), dp(16));
        card.setClickable(true);
        card.setFocusable(true);
        card.setBackground(ripple(plainCard(22), 22, alpha(accent, 60)));
        pressScale(card, 0.985f);

        ImageView icon = new ImageView(this);
        GradientDrawable iconBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{accentDeep, accentLight});
        iconBg.setCornerRadius(dp(13));
        icon.setBackground(iconBg);
        icon.setPadding(dp(10), dp(10), dp(10), dp(10));
        Drawable d = drawableByName(iconName);
        if (d != null) {
            icon.setImageDrawable(d);
        }
        card.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.leftMargin = dp(14);
        card.addView(texts, textsLp);

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setTextColor(TEXT);
        texts.addView(titleView);

        TextView descView = new TextView(this);
        descView.setText(desc);
        descView.setTextSize(12);
        descView.setTextColor(SUB);
        descView.setLineSpacing(dp(2), 1f);
        descView.setPadding(0, dp(4), dp(8), 0);
        texts.addView(descView);

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(22);
        arrow.setTextColor(CHEVRON);
        arrow.setGravity(android.view.Gravity.CENTER);
        card.addView(arrow, new LinearLayout.LayoutParams(dp(20), dp(20)));

        card.setOnClickListener(click);
        LinearLayout.LayoutParams lp = matchWc();
        lp.topMargin = dp(10);
        root.addView(card, lp);
    }

    private Switch addSwitch(LinearLayout card, String title, String desc, String key) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(16), dp(14), dp(16));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        texts.addView(titleView);

        TextView descView = new TextView(this);
        descView.setText(desc);
        descView.setTextSize(12);
        descView.setTextColor(SUB);
        descView.setLineSpacing(dp(2), 1f);
        descView.setPadding(0, dp(4), dp(10), 0);
        texts.addView(descView);

        Switch toggle = new Switch(this);
        toggle.setChecked(initialChecked(key));
        sSwitches.put(key, toggle);
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                onSwitchChanged(key, isChecked);
            }
        });
        row.addView(toggle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.setBackground(rippleTransparent(16));

        card.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return toggle;
    }

    /**
     * 抽屉 / 多任务背景不透明度滑块：0~100%，默认 0（完全透明）。
     *
     * <p>和 {@link #addPercentRow} 的区别是下限是 0 而不是 20——全透明必须可选。
     * 拖动过程只更新文字，松手才写 prefs + 镜像。
     */
    private void addScrimOpacityRow(LinearLayout card) {
        final String key = Config.KEY_SCRIM_OPACITY;
        final int init = Math.max(0, Math.min(100, currentInt(key, 0)));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(12), dp(18), dp(6));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        wrap.addView(head, matchWc());

        TextView titleView = new TextView(this);
        titleView.setText("背景不透明度");
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        head.addView(titleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final TextView valueView = new TextView(this);
        valueView.setText(init + "%");
        valueView.setTextSize(15);
        valueView.setTypeface(null, android.graphics.Typeface.BOLD);
        valueView.setTextColor(accentDeep);
        head.addView(valueView);

        SeekBar bar = new SeekBar(this);
        tintSeekBar(bar);
        bar.setMax(100);
        bar.setProgress(init);
        bar.setPadding(dp(2), dp(6), dp(2), dp(6));
        wrap.addView(bar, matchWc());

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int pct = Math.round(progress / 5f) * 5;
                if (pct > 100) {
                    pct = 100;
                }
                valueView.setText(pct + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int pct = Math.round(seekBar.getProgress() / 5f) * 5;
                if (pct > 100) {
                    pct = 100;
                }
                prefs.edit().putInt(key, pct).apply();
                syncSystemInt(key, pct);
            }
        });

        card.addView(wrap, matchWc());
    }

    /**
     * 图标大小百分比滑块：{@code min}~{@code max}，步长 5%，默认 {@code fallback}。
     *
     * <p>与 {@link #addPercentRow} 类似但上下限可配（图标大小 60%~120%），
     * 拖动只更新文字，松手才写 prefs + 系统镜像键。
     */
    private void addScaleRow(LinearLayout card, String title, final String key,
            int fallback, final int min, final int max) {
        final int init = Math.max(min, Math.min(max, currentInt(key, fallback)));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(12), dp(18), dp(6));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        wrap.addView(head, matchWc());

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        head.addView(titleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final TextView valueView = new TextView(this);
        valueView.setText(init + "%");
        valueView.setTextSize(15);
        valueView.setTypeface(null, android.graphics.Typeface.BOLD);
        valueView.setTextColor(accentDeep);
        head.addView(valueView);

        SeekBar bar = new SeekBar(this);
        tintSeekBar(bar);
        bar.setMax(max - min);
        bar.setProgress(Math.max(0, Math.min(max - min, init - min)));
        bar.setPadding(dp(2), dp(6), dp(2), dp(6));
        wrap.addView(bar, matchWc());

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int pct = min + Math.round(progress / 5f) * 5;
                if (pct > max) {
                    pct = max;
                }
                valueView.setText(pct + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int pct = min + Math.round(seekBar.getProgress() / 5f) * 5;
                if (pct > max) {
                    pct = max;
                }
                prefs.edit().putInt(key, pct).apply();
                syncSystemInt(key, pct);
            }
        });

        card.addView(wrap, matchWc());
    }

    /**
     * 百分比滑动条：标题 + 当前值 + SeekBar。
     *
     * <p>用于自由窗口的宽/高。范围 20%~100%，步长 5 —— 步长太细手指在平板上
     * 很难精确停住，而且 1% 的差别肉眼看不出。
     *
     * <p>拖动过程中只更新文字，松手（{@code onStopTrackingTouch}）才落盘，
     * 否则拖一次会往 Settings 写几十次，每次都走 binder。
     */
    private void addPercentRow(LinearLayout card, String title, final String key,
            int fallback, final int def) {
        // 镜像键里可能存着越界值（手 adb 改坏过），显示和滑块都要夹到 20~100，
        // 否则标题显示 150% 而滑块拉到头，看着像坏了
        final int init = Math.max(20, Math.min(100, currentInt(key, fallback)));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(12), dp(18), dp(6));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        wrap.addView(head, matchWc());

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        head.addView(titleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final TextView valueView = new TextView(this);
        valueView.setText(init + "%");
        valueView.setTextSize(15);
        valueView.setTypeface(null, android.graphics.Typeface.BOLD);
        valueView.setTextColor(accentDeep);
        head.addView(valueView);

        SeekBar bar = new SeekBar(this);
        tintSeekBar(bar);
        bar.setMax(100 - 20);          // 0 → 20%, 80 → 100%
        bar.setProgress(Math.max(0, Math.min(80, init - 20)));
        bar.setPadding(dp(2), dp(6), dp(2), dp(6));
        wrap.addView(bar, matchWc());

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                // 步长 5：四舍五入到最近的 5，避免出现 63% 这种数
                int pct = 20 + Math.round(progress / 5f) * 5;
                if (pct > 100) {
                    pct = 100;
                }
                valueView.setText(pct + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int pct = 20 + Math.round(seekBar.getProgress() / 5f) * 5;
                if (pct > 100) {
                    pct = 100;
                }
                prefs.edit().putInt(key, pct).apply();
                if (Config.KEY_FREEFORM_W.equals(key)) {
                    Config.freeformW = pct;
                } else if (Config.KEY_FREEFORM_H.equals(key)) {
                    Config.freeformH = pct;
                }
                syncSystemInt(key, pct);
            }
        });

        card.addView(wrap, matchWc());
    }

    /**
     * 二选一的行：点开弹单选对话框，只能选一个。
     * <p>不用两个 Switch 是因为「互斥」这件事用单选表达最直白——两个开关还能出现
     * 「都关」的状态，语义上说不通（分屏总得落在某一边）。
     */
    /** 可点击的跳转行：标题 + 说明 + 右侧 ›，点击执行 click（用来打开子页面）。 */
    private void addActionRow(LinearLayout card, String title, String desc,
            final View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(16), dp(18), dp(16));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        texts.addView(titleView);

        TextView descView = new TextView(this);
        descView.setText(desc);
        descView.setTextSize(12);
        descView.setTextColor(SUB);
        descView.setLineSpacing(dp(2), 1f);
        descView.setPadding(0, dp(4), dp(10), 0);
        texts.addView(descView);

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(22);
        arrow.setTextColor(SUB);
        row.addView(arrow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(click);
        row.setBackground(rippleTransparent(16));
        card.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void addChoiceRow(LinearLayout card, String title, String desc,
            final String key, final String[] labels, final int[] values, final int def) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(16), dp(18), dp(16));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(TEXT);
        texts.addView(titleView);

        TextView descView = new TextView(this);
        descView.setText(desc);
        descView.setTextSize(12);
        descView.setTextColor(SUB);
        descView.setLineSpacing(dp(2), 1f);
        descView.setPadding(0, dp(4), dp(10), 0);
        texts.addView(descView);

        final TextView valueView = new TextView(this);
        valueView.setTextSize(14);
        valueView.setTextColor(accent);
        // 用显式默认值而不是 values[最后一项]：动画倍率的选项表最后一项是「慢 20%」，
        // 而真实默认是 100（原速），取最后一项会让首次显示的和实际生效的不一致。
        valueView.setText(labelOf(labels, values, currentInt(key, def)));
        row.addView(valueView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int current = currentInt(key, def);
                int checked = 0;
                for (int i = 0; i < values.length; i++) {
                    if (values[i] == current) {
                        checked = i;
                    }
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(title)
                        .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                prefs.edit().putInt(key, values[which]).apply();
                                syncSystemInt(key, values[which]);
                                valueView.setText(labels[which]);
                                dialog.dismiss();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        row.setBackground(rippleTransparent(16));

        card.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private String labelOf(String[] labels, int[] values, int value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == value) {
                return labels[i];
            }
        }
        return labels[labels.length - 1];
    }

    /** 先读镜像键，没有就退回 prefs。 */
    private int currentInt(String key, int fallback) {
        String sysKey = Config.sysKeyOf(key);
        if (sysKey != null) {
            int v = Config.sysInt(this, sysKey, Integer.MIN_VALUE);
            if (v != Integer.MIN_VALUE) {
                return v;
            }
        }
        return prefs.contains(key) ? prefs.getInt(key, fallback) : fallback;
    }

    private void syncSystemInt(String key, final int value) {
        final String sysKey = Config.sysKeyOf(key);
        if (sysKey == null) {
            return;
        }
        execSu("settings put system " + sysKey + " " + value,
                "写入系统镜像失败：需要 root 权限，本次改动可能重启后丢失");
    }

    /**
     * 后台执行一条 su 命令；失败时弹提示而不是静默吞掉。
     *
     * <p>以前这里 catch (Throwable ignored)：su 被拒时开关看着拨过去了，
     * 实际镜像键没写进系统，被 hook 的进程读的还是旧值，用户完全看不出哪里不对。
     */
    private void execSu(final String cmd, final String failMsg) {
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
                            Toast.makeText(MainActivity.this, failMsg, Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }

    private LinearLayout newCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(plainCard(22));
        card.setElevation(dp(2));
        return card;
    }

    /**
     * 一张白底圆角卡片的背景：圆角 + 细描边。
     *
     * <p>纯 elevation 的阴影在这台平板的浅色壁纸上几乎看不见，
     * 加一条 6% 黑的描边后卡片轮廓才立得住，看起来干净不糊。
     */
    private GradientDrawable plainCard(float cornerDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(cornerDp));
        bg.setStroke(dp(1), CARD_STROKE);
        return bg;
    }

    private void addDivider(LinearLayout card) {
        View divider = new View(this);
        divider.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f)));
        lp.leftMargin = dp(18);
        lp.rightMargin = dp(18);
        card.addView(divider, lp);
    }

    private TextView newHint(String text) {
        TextView hint = new TextView(this);
        hint.setText(text);
        hint.setTextSize(12);
        hint.setTextColor(SUB);
        hint.setLineSpacing(dp(3), 1f);
        hint.setPadding(dp(4), dp(12), dp(4), 0);
        return hint;
    }

    private TextView creditLine(String text) {
        TextView line = new TextView(this);
        line.setText(text);
        line.setTextSize(13);
        line.setTextColor(SUB);
        line.setLineSpacing(dp(3), 1f);
        line.setPadding(0, dp(8), 0, 0);
        return line;
    }

    private Button actionButton(String text, boolean primary) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(null, android.graphics.Typeface.BOLD);
        button.setTextColor(primary ? CARD : accent);
        button.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        if (primary) {
            bg.setColors(new int[]{accentDeep, accentLight});
            bg.setOrientation(GradientDrawable.Orientation.TL_BR);
            button.setElevation(dp(3));
        } else {
            bg.setColor(CARD);
            bg.setStroke(dp(1), mix(accent, CARD, 0.82f));
        }
        button.setBackground(ripple(bg, 16, primary ? 0x33FFFFFF : alpha(accent, 70)));
        pressScale(button, 0.97f);
        return button;
    }

    private LinearLayout.LayoutParams matchWc() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    // ============================ 视觉 / 动画工具 ============================

    /**
     * 给圆角内容包一层水波纹按压反馈。
     *
     * <p>RippleDrawable 必须配一个同形状的 mask 才有圆角波纹，否则波纹会
     * 溢出圆角变成方角。
     */
    private RippleDrawable ripple(GradientDrawable content, float cornerDp, int tint) {
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(cornerDp));
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(tint), content, mask);
    }

    /** 透明内容的水波纹（给卡片里的开关行 / 选择行用，按下时行内泛起主色）。 */
    private RippleDrawable rippleTransparent(float cornerDp) {
        GradientDrawable content = new GradientDrawable();
        content.setCornerRadius(dp(cornerDp));
        content.setColor(0x00000000);
        return ripple(content, cornerDp, alpha(accent, 60));
    }

    /**
     * 按压缩放反馈：按下轻微缩小，抬起弹回。
     *
     * <p>{@code onTouch} 返回 false 不消费事件，点击照常触发；
     * scale 只改视觉，不影响布局。
     */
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

    /**
     * 内容切换入场：容器里的子视图交错淡入 + 轻微上移。
     *
     * <p>只在切页/返回时调一次；子视图超过 8 个时后面的不再加延迟，
     * 不然一长排开关要等好几秒才亮完。
     */
    private void animateIn(ViewGroup box) {
        int n = box.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = box.getChildAt(i);
            c.setAlpha(0f);
            c.setTranslationY(dp(12));
            c.animate().alpha(1f).translationY(0f)
                    .setDuration(230)
                    .setStartDelay(24L * Math.min(i, 8))
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .start();
        }
    }

    /** 整个窗口的淡入（首次打开时用，避免内容一帧闪出来）。 */
    private void fadeIn(View v) {
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(200)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    /** 滑块染主题色：进度条、拖块和底槽一起，不然默认的灰绿和界面主色脱节。 */
    private void tintSeekBar(SeekBar bar) {
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFFE4E8F0));
        bar.setThumbTintList(ColorStateList.valueOf(accentDeep));
    }

    /**
     * 「模块运行中」状态点的呼吸动画。
     *
     * <p>动画记在 view 的 tag 里；重复调用（比如刷新页面重建）会先取消旧的，
     * 不会叠加出多个 animator。
     */
    private void pulse(View dot) {
        ObjectAnimator old = (ObjectAnimator) dot.getTag();
        if (old != null) {
            old.cancel();
        }
        ObjectAnimator anim = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.4f, 1f);
        anim.setDuration(1800);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setRepeatMode(ValueAnimator.REVERSE);
        anim.start();
        dot.setTag(anim);
    }

    // ============================ 状态小件 ============================

    private TextView chip(String text) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(11);
        chip.setTextColor(CARD);
        chip.setIncludeFontPadding(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(dp(10));
        chip.setBackground(bg);
        chip.setPadding(dp(10), dp(5), dp(10), dp(5));
        return chip;
    }

    private TextView scopeChip(String name, long ts) {
        boolean fresh = fresh(ts);
        String text = ts > 0
                ? name + " · " + ago(ts) + (fresh ? "" : "（进程可能已退出）")
                : name + " · 未检测到";
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(12);
        chip.setIncludeFontPadding(false);
        chip.setTextColor(fresh ? accentDeep : SUB);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(fresh ? alpha(accent, 51) : alpha(0xFF8A8A8E, 20));
        bg.setStroke(dp(1), fresh ? alpha(accent, 68) : alpha(0xFF8A8A8E, 26));
        chip.setBackground(bg);
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        return chip;
    }

    private boolean fresh(long ts) {
        if (ts <= 0) {
            return false;
        }
        long diff = System.currentTimeMillis() - ts;
        return diff >= 0 && diff < HB_FRESH;
    }

    /** 「刚刚 / x 分钟前 / x 小时前」，没记录过返回「未检测到」。 */
    private String ago(long ts) {
        if (ts <= 0) {
            return "未检测到";
        }
        long diff = System.currentTimeMillis() - ts;
        if (diff < 0) {
            return "时间异常";
        }
        if (diff < 60000) {
            return "刚刚注入";
        }
        if (diff < 3600000) {
            return (diff / 60000) + " 分钟前注入";
        }
        return (diff / 3600000) + " 小时前注入";
    }

    // ============================ 开关逻辑 ============================

    /**
     * 开关初值：以 `Settings.System` 里的镜像为准，没有才用 prefs。
     *
     * <p>这台机器的 prefs 写不进磁盘（目录不可写），所以 prefs 读出来永远是旧值；
     * 不看镜像的话，用户上次打开的开关重启 App 后会显示成关着的。
     */
    private boolean initialChecked(String key) {
        // 「设置主页用原生列表」「横屏也用单栏」「侧边栏按 AOSP 整理」「原生多任务」
        // 「原生桌面界面」「原生桌面抽屉」「LineageOS 对齐」「空状态显示图标」
        // 「导航栏透明」「强制重染」「抽屉背景透明」默认开，其余开关默认关。
        // 必须和 ConfigProvider 里各键的默认值一致，否则界面显示和钩子行为会对不上。
        boolean fallback = Config.KEY_NATIVE_HOME.equals(key)
                || Config.KEY_LANDSCAPE_SINGLE.equals(key)
                || Config.KEY_EXTRA_PAGE.equals(key)
                || Config.KEY_NATIVE_RECENTS.equals(key)
                || Config.KEY_NATIVE_LAUNCHER.equals(key)
                || Config.KEY_NATIVE_DRAWER.equals(key)
                || Config.KEY_LOS_ALIGN.equals(key)
                || Config.KEY_EMPTY_ICON.equals(key)
                || Config.KEY_NAVBAR_TRANSPARENT.equals(key)
                || Config.KEY_DEEP_RECOLOR.equals(key)
                || Config.KEY_SCRIM_TRANSPARENT.equals(key)
                || Config.KEY_DOCK_ALLAPPS.equals(key)
                || Config.KEY_DRAWER_WALLPAPER.equals(key);
        boolean fromPrefs = prefs.contains(key) ? prefs.getBoolean(key, fallback) : fallback;
        String sysKey = Config.sysKeyOf(key);
        if (sysKey != null) {
            return Config.sysBool(this, sysKey, fromPrefs);
        }
        return fromPrefs;
    }

    /**
     * 统一的开关回调：写 prefs + 镜像到 Settings.System，并处理互斥。
     *
     * <p>「隐藏分页圆点」和「圆点移到时钟右侧」语义冲突（都开时前者优先），
     * 所以打开一个就把另一个关掉，避免出现「两个都开但看不出效果」的状态。
     */
    private void onSwitchChanged(String key, boolean isChecked) {
        prefs.edit().putBoolean(key, isChecked).apply();
        syncSystemSetting(key, isChecked);
        if (!isChecked || sLinking) {
            return;
        }
        String peer = null;
        if (Config.KEY_QS_HIDE_DOTS.equals(key)) {
            peer = Config.KEY_QS_DOTS_CLOCK;
        } else if (Config.KEY_QS_DOTS_CLOCK.equals(key)) {
            peer = Config.KEY_QS_HIDE_DOTS;
        }
        if (peer == null) {
            return;
        }
        Switch other = sSwitches.get(peer);
        if (other == null || !other.isChecked()) {
            return;
        }
        sLinking = true;
        other.setChecked(false);
        sLinking = false;
    }

    /**
     * 把开关同步一份到 `Settings.System`（被 hook 的进程和模块 App 自己都读它）。
     *
     * <p>需要 root（`su -c settings put ...`），失败就静默忽略，退回 prefs。
     * 关闭时也写 0 而不是 delete —— prefs 里可能是旧版本留下的 true，
     * 删掉镜像键会回退到那个陈旧值，看起来就像「关不掉」。
     */
    private void syncSystemSetting(String key, final boolean value) {
        final String sysKey = Config.sysKeyOf(key);
        if (sysKey == null) {
            return;
        }
        execSu("settings put system " + sysKey + " " + (value ? "1" : "0"),
                "开关已记录，但写入系统镜像失败（需要 root）；重启相关进程后可能不生效");
    }

    /**
     * 字符串型配置的镜像。用于 {@link Config#KEY_HIDE_TABS} 这种逗号分隔的下标表。
     *
     * <p>{@code settings put system} 对空串会写成空值，读回来是 {@code null}，
     * {@link Config#sysString} 会退回 fallback，所以「全部显示」等价于没写过。
     */
    private void syncSystemString(String key, final String value) {
        final String sysKey = Config.sysKeyOf(key);
        if (sysKey == null) {
            return;
        }
        final String safe = value == null ? "" : value.replace("'", "");
        execSu("settings put system " + sysKey + " '" + safe + "'",
                "写入系统镜像失败：需要 root 权限，本次改动可能重启后丢失");
    }

    // ============================ 激活状态 ============================
    /**
     * 模块自检（检测逻辑参考 Arashi）：LSPosed 会把模块加载进自己的进程，
     * 入口 HookEntry 收到自己包名时会把本方法 hook 成 true。
     * 所以这里返回 false —— 如果运行时读到 true，说明模块真的被加载了。
     */
    public boolean isModuleActive() {
        return false;
    }

    // ============================ 工具 ============================

    /** 取系统的 Material You 主色；取不到就用兜底蓝，深浅两档自己调。 */
    private void resolveColors() {
        try {
            accent = getColor(android.R.color.system_accent1_600);
        } catch (Throwable t) {
            accent = FALLBACK_ACCENT;
        }
        try {
            accentDeep = getColor(android.R.color.system_accent1_800);
        } catch (Throwable t) {
            accentDeep = accent;
        }
        try {
            accentLight = getColor(android.R.color.system_accent1_400);
        } catch (Throwable t) {
            accentLight = accent;
        }
        accentSoft = mix(accent, CARD, 0.86f);
    }

    private Drawable appIcon() {
        Drawable d = drawableByName("ic_launcher");
        if (d != null) {
            return d;
        }
        try {
            int id = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
            return id == 0 ? null : getResources().getDrawable(id);
        } catch (Throwable t) {
            return null;
        }
    }

    private Drawable drawableByName(String name) {
        try {
            int id = getResources().getIdentifier(name, "drawable", getPackageName());
            return id == 0 ? null : getResources().getDrawable(id);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int alpha(int color, int alpha) {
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

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
