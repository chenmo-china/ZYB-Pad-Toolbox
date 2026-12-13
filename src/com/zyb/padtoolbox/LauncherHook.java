/*
 * SettingsEnhance — 作业帮设置增强（LSPosed 模块）
 * Copyright (C) 2026 SettingsEnhance authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.zyb.padtoolbox;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 桌面（{@code com.android.launcher3}）增强：LineageOS 风格多任务 + 原生桌面界面。
 *
 * <p>这台设备上的桌面是作业帮 6.3.2，基于 AOSP 14 分支的 Launcher3 fork。
 * 关键点是它<b>没有重写桌面</b>：
 * <ul>
 *   <li>home 是 {@code com.zuoyebang.iot.pad.launcher.LauncherActivity}，
 *       它直接 {@code extends com.android.launcher3.uioverrides.QuickstepLauncher}，
 *       用的还是原生 {@code R.layout.launcher}（Workspace / Hotseat / 抽屉 / ScrimView）；</li>
 *   <li>定制是往 {@code launcher.xml} 里那个全屏 {@code custom_container} 上叠一层
 *       {@code activity_launcher}：顶部标题栏、进度条、负一屏、调试日志。</li>
 * </ul>
 * 所以「原生桌面界面」不需要移植 AOSP 的整套 UI，只要把叠上去的那层摘掉，
 * 底下露出来的就是原生桌面。
 *
 * <p>多任务这一块，作业帮只改了底部动作栏：把原生的「截图 / 分享」两个文字按钮
 * 一直藏着（{@code visibility=gone} 且代码里没再显示），换成一个 60dp 的圆形
 * 垃圾桶浮钮 {@code clear_all_btn}。LineageOS 19.1 的做法是三个文字按钮
 * 「屏幕截图 / 全部清除 / 拆分」，居中排一行。这里就照 LineageOS 重排。
 */
public final class LauncherHook {

    private static final String PKG = "com.android.launcher3";

    /** 作业帮的 home，继承 AOSP 的 QuickstepLauncher。 */
    private static final String CLS_HOME =
            "com.zuoyebang.iot.pad.launcher.LauncherActivity";

    /** 多任务底部的动作栏。 */
    private static final String CLS_ACTIONS =
            "com.android.quickstep.views.OverviewActionsView";

    /** 多任务卡片容器。 */
    private static final String CLS_RECENTS =
            "com.android.quickstep.views.RecentsView";

    /** 共享库里的任务启动封装（LineageOS / AOSP 都在这里打 binder）。 */
    private static final String CLS_AMW =
            "com.android.systemui.shared.system.ActivityManagerWrapper";

    /** 最近任务里单个任务的模型，卡片尺寸就按它的快照宽高比算。 */
    private static final String CLS_TASK =
            "com.android.systemui.shared.recents.model.Task";

    /** 单张任务卡。{@code isFocusedTask()} 决定它是大卡还是小卡。 */
    private static final String CLS_TASK_VIEW =
            "com.android.quickstep.views.TaskView";

    /**
     * 叠在原生桌面上的作业帮浮层，按 id 名匹配。
     *
     * <p>故意不动 {@code launcher_content_rl} / {@code launcher_content_inner}：
     * 那两个是内容容器，作业帮的页面跳转可能还挂着引用，先留着。
     */
    private static final String[] OVERLAY_IDS = {
            "home_back",
            "home_title",
            "home_progressBar",
            "home_head_right_tips",
            "neg_screen",
            "logtv",
    };

    /** 我们自己那一行动作栏的标记，防止重复添加。 */
    private static final String TAG_ACTIONS = "settingsenhance_actions";

    /** 桌面进程的 Context，动作栏建好后存下来，给启动兜底用。 */
    private static volatile Context sContext;

    /** 「LineageOS 对齐窗口」开关的短时缓存（滚动时会高频读）。 */
    private static volatile boolean sAlignValue;

    private static volatile long sAlignStamp;

    private static volatile boolean sSplitValue;

    private static volatile long sSplitStamp;

    /** 网格调试日志的节流时间戳（{@code settings put system se_grid_debug 1} 才输出）。 */
    private static volatile long sDebugStamp;

    /** 「网格调试日志」开关的缓存值与其读取时间戳。 */
    private static volatile boolean sGridDebug;
    private static volatile long sGridDebugStamp;

    // ---- onLayout 流水线的脏检查基准 ----
    //
    // 流水线里每一步都可能 requestLayout（改尺寸、改可见性、改 scroll、
    // setGridProgress），于是这一轮改完，下一轮 onLayout 立刻又被叫醒 ——
    // 而输入根本没变。同样的计算再做一遍，再 requestLayout 一次，循环往复。
    //
    // 实测进一次多任务 onLayout 连跑 5 轮、每轮 40~80ms，铺满整个 1 秒，
    // 用户看到的就是「进多任务有延迟」。
    private static int sPipeCount = -1;
    private static float sPipeProg = -1f;
    private static int sPipeScroll = Integer.MIN_VALUE;
    private static long sPipeStamp;

    /**
     * 读「网格调试日志」开关，带 1 秒缓存。
     *
     * <p>{@code Settings.System.getInt()} 走的是 ContentResolver —— 即使
     * SettingsProvider 有内存缓存，也是一次 binder 往返。{@code onLayout}
     * 在进场动画期间每帧都跑，直接调它等于每帧一次 IPC。
     * 这个开关只用来决定「要不要打日志」，1 秒的延迟完全无所谓。
     */
    private static boolean gridDebug(Context ctx) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sGridDebugStamp > 1000L) {
            sGridDebugStamp = now;
            try {
                sGridDebug = Config.sysInt(ctx, "se_grid_debug", 0) == 1;
            } catch (Throwable ignored) {
                sGridDebug = false;
            }
        }
        return sGridDebug;
    }

    private static volatile long sEmptyStamp;

    /**
     * 「刚进多任务、还没对准大卡」标记。
     *
     * <p>进多任务时原生只是 {@code setCurrentPage(getRunningTaskIndex())}，滚到那一页的
     * 页偏移就完事——网格下那个位置大卡只露出右边一角，看起来像停在了一堆小窗口上。
     * 这里在 {@code setOverviewStateEnabled(true)} 时打个标记，等下一次布局把
     * 滚动范围算好之后，一次性滚到最右端（大卡整张露出来的位置），然后清标记，
     * 不会跟用户后续的滑动打架。
     */
    private static volatile boolean sAlignToFocused;

    /**
     * 当前是不是还在多任务里。
     *
     * <p>三个按钮的 {@code animateActionsViewOut} 只在「划掉最后一张卡」时应该拦；
     * 离开多任务回桌面时必须放行，否则按钮会浮在桌面上。这个状态由
     * {@code setOverviewStateEnabled(boolean)} 同步维护。
     */
    private static volatile boolean sInOverview;

    /**
     * {@link #sAlignToFocused} 已经重试了几帧。
     *
     * <p>对齐不再「滚一次就撒手」：第一帧大卡的 {@code translationX} 还没写进去，
     * 按那一帧的几何滚完是错的，得等几何稳定了再对一次。
     * 但不能无限试，超过 {@link #ALIGN_MAX_TRIES} 就放弃这一轮，
     * 免得某个异常状态下每帧都滚、把主线程拖住。
     */
    private static volatile int sAlignTries;

    /** 对齐最多重试几帧。约等于进场动画的长度，再多就没意义了。 */
    private static final int ALIGN_MAX_TRIES = 8;

    /**
     * 模块自己认定的「该当大卡的那个任务 id」，-1 表示还没定。
     *
     * <p><b>为什么不能只依赖 {@code RecentsView.mFocusedTaskId}。</b>
     * 反汇编确认它只有 {@code <init>} / {@code reset()}（写 -1）/ {@code setFocusedTask()}
     * 三处写入，而划卡整条链路会调 {@code reset()} 把它清掉。
     * 实测 {@code setFocusedTask(50)} 之后读回来是 {@code stored=47}（更早的死 id），
     * 于是原生每一次 {@code updateTaskSize()} 都判 {@code isFocusedTask()==false}，
     * 顶替上来的那张卡永远停在 485 的小卡尺寸。
     *
     * <p>所以「谁是大卡」这件事由模块自己记：进场时定一次，划卡后改一次，
     * 然后 {@link #hookFocusedTaskView} 和 {@link #hookIsFocusedTask} 都按它回答。
     * 两个出口口径一致，原生怎么重算都不会算错。
     */
    private static volatile int sFocusTargetId = -1;

    /**
     * 「网格进度疑似卡住」的复查任务是否已经挂出去了。
     *
     * <p>不能一看到进度 &lt; 1 就补：进场动画本来就是 0→1，补早了会把动画吃掉。
     * 所以先挂一个 {@link #STUCK_TIMEOUT_MS} 之后才跑的复查任务，
     * 到那时候还没自己涨上去，才认定是真卡住了。
     */
    private static volatile boolean sRepairScheduled;

    /**
     * clampScroll 的振荡保护。
     *
     * <p>clampScroll 在 onLayout 之后调 scrollTo，而 scrollTo 会触发 onScrollChanged →
     * requestLayout → onLayout → 又调 clampScroll。几何正常时第二次算出来
     * clamped == scrollX，自然停下；但边界一旦不可信（网格里混了尺寸异常的卡），
     * 两边就会互相拽：A 夹到 B、重排后 B 又该夹到 A，主线程被这个循环吃满，
     * 表现就是「手势上滑没反应、三键导航也点不动」——两者都要等主线程。
     *
     * <p>这里给一个窗口限流：1 秒内最多夹 6 次，超了就停手，交给
     * {@link #repairGridProgress} 那条更重的修复路径，而不是在原地死磕。
     */
    private static volatile long sClampWindowStart;
    private static volatile int sClampInWindow;

    /** 大卡露出比例低于此值时动作栏完全隐藏。 */
    private static final float BAR_HIDE_RATIO = 0.55f;

    /** 大卡露出比例高于此值时动作栏完全显示。 */
    private static final float BAR_SHOW_RATIO = 0.90f;

    /** 内容右端与屏幕右边留的空隙（dp）。 */
    private static final int EDGE_GAP_DP = 5;

    /**
     * 所有任务卡片共用的宽高比（标准小卡 485×357 → 1.358）。
     *
     * <p>原生 {@code TaskView.updateTaskSize()} 是按<b>任务自己</b>的快照宽高比算卡片
     * 尺寸的：横屏任务 485×357，竖屏任务（比如时钟）就被算成 327×490。
     * 网格里混进一张竖卡，整排布局就歪了——小卡被挤到第二行、滚动范围也算不出来。
     *
     * <p>这里把它统一成「标准小卡」的宽高比，谁都不许搞特殊。数值由
     * {@code RecentsView.onLayout()} 之后的 {@code mLastComputedGridTaskSize} 刷新，
     * 首次布局前用默认值兜底。
     */
    private static volatile float sCardRatio = 1.358f;

    /** 网格进度低于这个值就认为动画没跑完、卡住了。 */
    private static final float GRID_PROGRESS_MIN = 0.95f;

    /**
     * 进度一直上不去多久之后才动手补（毫秒）。
     *
     * <p>实测：正常进场动画 300ms 左右就跑完了，700ms 太保守 ——
     * 动画真没跑的时候，用户要盯着「卡片全在屏幕外」的空画面等一秒多。
     * 这里压到 350ms：动画正常的话那时进度已经接近 1，复查直接放行；
     * 动画没跑的话，350ms 就补上，体感上是「进场稍慢」，不是「卡住」。
     */
    private static final long STUCK_TIMEOUT_MS = 350L;

    /** 分屏落位：0 = 上/左，1 = 下/右。 */
    private static final int STAGE_POSITION_BOTTOM_OR_RIGHT = 1;

    /** 分屏阶段类型：0 = main，1 = side。 */
    private static final int STAGE_TYPE_MAIN = 0;

    /** 要强制打开的 FeatureFlags（按 key 匹配，避免碰 FeatureFlags 的静态初始化）。 */
    private static final String FLAG_SPLIT = "ENABLE_SPLIT_SELECT";

    private static final String FLAG_GRID = "ENABLE_OVERVIEW_GRID";

    private LauncherHook() {
    }

    /**
     * 让桌面能竖起来。
     *
     * <p>作业帮在清单里把 {@code LauncherActivity} 写死 {@code screenOrientation="landscape"}，
     * 而多任务（Quickstep）就跑在这个 Activity 里 —— 桌面不竖，多任务永远不是竖的。
     * 这里在 {@code onCreate} 之后改一次方向请求，改的是 WMS 里那份真实请求，不是本地糊一层。
     *
     * <p>开关关着时显式写回 landscape：用户在模块里关掉开关、重启桌面后要能还原，
     * 不能靠「不再调用」—— 进程里上一次的请求还在。
     */
    private static void hookLauncherOrientation(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_HOME, cl, "onCreate", Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Activity a = (Activity) param.thisObject;
                                boolean on = Config.sysBool(a, "se_launcher_portrait", false);
                                int want = on
                                        ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER
                                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
                                if (a.getRequestedOrientation() != want) {
                                    a.setRequestedOrientation(want);
                                    XposedBridge.log("SettingsEnhance: launcher orientation -> "
                                            + (on ? "user" : "landscape"));
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: launcher orientation: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: launcher orientation hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: launcher orientation hook failed: " + t);
        }
    }

    /** {@link #alignActionsBar} 复用，避免每帧 new int[2]。 */
    private static final int[] sBarLoc = new int[2];
    private static final int[] sRvLoc = new int[2];

    /**
     * 把底部动作栏（屏幕截图 / 全部清除 / 拆分）摆到屏幕水平居中、贴着卡片下沿。
     *
     * <p><b>为什么要自己摆。</b>这行按钮是加在 {@code OverviewActionsView} 上、
     * {@code gravity = BOTTOM | CENTER_HORIZONTAL}。两个问题：
     * <ol>
     *   <li>{@code OverviewActionsView} 是 {@code RecentsView} 的子视图，而
     *       {@code RecentsView} 左边有约 1016px 的 padding（给左侧那列小卡留的位置）。
     *       「在父容器里居中」实际落到屏幕上就偏右 440 多像素 —— 实测按钮中心
     *       在 x≈1535，屏幕中心是 1088。</li>
     *   <li>原生把动作栏钉在「大卡底部」。开了「大卡对齐双小卡」之后大卡变高，
     *       动作栏跟着上移，正好压到卡片下边缘上。</li>
     * </ol>
     *
     * <p>这里不去改构建时定的 gravity，而是每轮布局后按屏幕坐标补一个
     * translation，差多少补多少；收敛后差值为 0，自然停手。
     */
    private static void alignActionsBar(Object recents) {
        if (!(recents instanceof View)) {
            return;
        }
        View rv = (View) recents;
        try {
            Object av = SafeHook.field(recents, "mActionsView");
            if (!(av instanceof View)) {
                return;
            }
            View actions = (View) av;
            View row = actions.findViewWithTag(TAG_ACTIONS);
            if (row == null || row.getVisibility() != View.VISIBLE
                    || row.getWidth() <= 0 || row.getHeight() <= 0) {
                return;
            }
            rv.getLocationOnScreen(sRvLoc);
            row.getLocationOnScreen(sBarLoc);

            // 水平：以「大卡的中心」为基准，而不是屏幕中心。
            // 这一行按钮操作的是当前那张大卡（截图 / 清空 / 拆分都作用于它），
            // 所以视觉上它该跟着大卡走 —— 原生 Launcher3 也是挂在 focused 卡下面的。
            // 按屏幕居中会明显偏左：大卡占右侧 2/3，屏幕中心落在它左半边。
            int targetCx = sRvLoc[0] + rv.getWidth() / 2;
            View bigForX = focusedCard(recents);
            if (bigForX != null && bigForX.getWidth() > 0) {
                bigForX.getLocationOnScreen(sBigLoc);
                targetCx = sBigLoc[0] + bigForX.getWidth() / 2;
            }
            int curCx = sBarLoc[0] + row.getWidth() / 2;
            int dx = targetCx - curCx;

            // 垂直：只在开了「大卡对齐双小卡」时兜底 —— 保证这一行不压在卡片上，
            // 至少留出 gap。没开的时候完全交给原生，避免把原本正常的位置改坏。
            int dy = 0;
            if (Config.bigCardTall) {
                View big = focusedCard(recents);
                if (big != null) {
                    int[] bigLoc = sBigLoc;
                    big.getLocationOnScreen(bigLoc);
                    int bigBottom = bigLoc[1] + big.getHeight();
                    int gap = dp(rv.getContext(), 14);
                    int want = bigBottom + gap - sBarLoc[1];
                    if (want > 0) {
                        dy = want;   // 只往下推，不往上拉
                    }
                }
            }

            if (Math.abs(dx) > 1) {
                actions.setTranslationX(actions.getTranslationX() + dx);
            }
            if (dy > 1) {
                actions.setTranslationY(actions.getTranslationY() + dy);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void install(ClassLoader cl) {
        hookLauncherOrientation(cl);
        hookHomeOverlay(cl);
        hookFeatureFlags(cl);
        hookRecentsBar(cl);
        hookRecentsGrid(cl);
        hookCardAspect(cl);
        // hookFocusedTaskRatio 不再安装，原因见该方法的注释：它和
        // hookLastComputedTaskSize 互相喂数据，ratio 与 side 同时带上宽度，
        // 算出来是平方关系。大卡高度统一交给 applyBigCardSize 直接写 LayoutParams。
        hookLastComputedTaskSize(cl);
        hookRecentsScroll(cl);
        hookTaskLongPress(cl);
        hookRecentsLayout(cl);
        hookRecentsLaunch(cl);
        hookFreeformOnTop(cl);
        hookFocusedTaskView(cl);
        hookGridProgress(cl);
        hookDismissEnd(cl);
        hookIsFocusedTask(cl);
        hookSetFocusedTask(cl);
        hookActionsHidden(cl);
        probeLauncherStructure(cl);
    }

    // ==================== 桌面结构探针（摸清作业帮桌面用） ====================

    /**
     * 沿父类链找真正声明了这个方法的类；找不到返回 null。
     *
     * <p>兼容层收紧成「只认声明类」之后，拿子类去 hook 继承来的方法会抛
     * {@code NoSuchMethodError}（{@code LauncherScrollViewPager.setCurrentItem}
     * 就是这么踩的），所以要先找到声明它的那个类。
     */
    private static Class<?> declaringClass(Class<?> start, String name, Class<?>... types) {
        for (Class<?> k = start; k != null; k = k.getSuperclass()) {
            try {
                k.getDeclaredMethod(name, types);
                return k;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 把作业帮桌面的视图结构、ViewPager adapter、AllApps 容器状态打进日志。
     *
     * <p>桌面不是 AOSP Launcher3 的 {@code Launcher}，而是
     * {@code com.zuoyebang.iot.pad.launcher.LauncherActivity} 自己拼的：
     * {@code MySubjectGroupRootView}（ConstraintLayout）里套一个 ViewPager，
     * 第 0 页是学科功能卡（顶部 tab + 宣传卡 + 专项提升），后面几页是应用图标。
     *
     * <p>要做「逐个功能卡开关」和「原生 AllApps 抽屉」，必须先知道三件事：
     * <ol>
     *   <li>ViewPager 的 adapter 是什么类、几页、每页什么 Fragment</li>
     *   <li>功能卡容器的层级和 id，才能按卡片粒度隐藏</li>
     *   <li>{@code all_app_container} 里有没有 {@code AllAppsContainerView}，能不能直接用</li>
     * </ol>
     *
     * <p>只在 {@code se_grid_debug=1} 时 dump，避免日常刷日志。
     */
    private static void probeLauncherStructure(ClassLoader cl) {
        Class<?> act = XposedHelpers.findClassIfExists(
                "com.zuoyebang.iot.pad.launcher.LauncherActivity", cl);
        if (act == null) {
            XposedBridge.log("SettingsEnhance: launcher probe: LauncherActivity not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(act, "onCreate", android.os.Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            final android.app.Activity a = (android.app.Activity) param.thisObject;
                            final View decor = a.getWindow().getDecorView();
                            // 按需 dump 结构（只在 se_grid_debug=1 时）
                            decor.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        if (!gridDebug(a)) {
                                            return;
                                        }
                                        dumpStructure(decor);
                                    } catch (Throwable t) {
                                        SafeHook.log("probe dump: " + t);
                                    }
                                }
                            }, 6000L);
                        }
                    });
            XposedBridge.log("SettingsEnhance: launcher probe installed");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: launcher probe failed: " + t);
        }
        // 切页时也 dump 一次：逐页摸清卡片结构要靠这个（只在 se_grid_debug=1 时）
        try {
            Class<?> pager = XposedHelpers.findClassIfExists(
                    "com.zuoyebang.iot.pad.launcher.mysubject.presentation.view.LauncherScrollViewPager",
                    cl);
            if (pager != null) {
                SafeHook dumper = new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        if (!pager.isInstance(param.thisObject)) {
                            return;
                        }
                        try {
                            final View vp = (View) param.thisObject;
                            final View root = vp.getRootView();
                            if (!gridDebug(vp.getContext())) {
                                return;
                            }
                            root.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        emit("PAGE switched -> "
                                                + XposedHelpers.callMethod(vp, "getCurrentItem"));
                                        dumpVisiblePage(root);
                                    } catch (Throwable t) {
                                        SafeHook.log("page dump: " + t);
                                    }
                                }
                            }, 2500L);
                        } catch (Throwable t) {
                            SafeHook.log("page switch hook: " + t);
                        }
                    }
                };
                Class<?> d1 = declaringClass(pager, "setCurrentItem", int.class);
                Class<?> d2 = declaringClass(pager, "setCurrentItem", int.class, boolean.class);
                if (d1 != null) {
                    try {
                        XposedHelpers.findAndHookMethod(d1, "setCurrentItem", int.class, dumper);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: page dump hook1: " + t);
                    }
                }
                if (d2 != null) {
                    try {
                        XposedHelpers.findAndHookMethod(d2, "setCurrentItem", int.class,
                                boolean.class, dumper);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: page dump hook2: " + t);
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: page switch dump failed: " + t);
        }
    }

    private static void dumpStructure(View root) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- LAUNCHER DUMP START ---");
        emit(sb.toString());
        StringBuilder body = new StringBuilder();
        walk(root, 0, body, new int[]{0});
        emit(body.toString());
        dumpVisiblePage(root);
        try {
            int id = root.getResources().getIdentifier(
                    "pagertabcontent", "id", "com.android.launcher3");
            View vp = id == 0 ? null : root.findViewById(id);
            if (vp != null) {
                emit("PAGER class=" + vp.getClass().getName());
                Object adapter = XposedHelpers.callMethod(vp, "getAdapter");
                if (adapter == null) {
                    emit("PAGER adapter=null");
                } else {
                    emit("PAGER adapter=" + adapter.getClass().getName()
                            + " count=" + XposedHelpers.callMethod(adapter, "getCount"));
                    dumpAdapterFields(adapter);
                }
            }
        } catch (Throwable t) {
            emit("PAGER probe err: " + t);
        }
        // 试一下原生 AllApps：把 apps_view 点亮，看列表里有没有数据。
        try {
            int aid = root.getResources().getIdentifier(
                    "apps_view", "id", "com.android.launcher3");
            View apps = aid == 0 ? null : root.findViewById(aid);
            if (apps != null) {
                emit("ALLAPPS class=" + apps.getClass().getName()
                        + " before vis=" + apps.getVisibility());
                apps.setVisibility(View.VISIBLE);
                int lid = root.getResources().getIdentifier(
                        "apps_list_view", "id", "com.android.launcher3");
                View list = lid == 0 ? null : root.findViewById(lid);
                if (list != null) {
                    Object ad = XposedHelpers.callMethod(list, "getAdapter");
                    emit("ALLAPPS list=" + list.getClass().getSimpleName()
                            + " vis=" + list.getVisibility()
                            + " adapter=" + (ad == null ? "null" : ad.getClass().getName())
                            + " items=" + (ad == null ? "?"
                                    : XposedHelpers.callMethod(ad, "getItemCount")));
                } else {
                    emit("ALLAPPS list not found");
                }
            } else {
                emit("ALLAPPS apps_view not found");
            }
        } catch (Throwable t) {
            emit("ALLAPPS probe err: " + t);
        }
        // 每个 tab 页对应什么 Fragment：这是「按 tab 关功能卡」的依据。
        try {
            int id = root.getResources().getIdentifier(
                    "pagertabcontent", "id", "com.android.launcher3");
            View vp = id == 0 ? null : root.findViewById(id);
            Object adapter = vp == null ? null : XposedHelpers.callMethod(vp, "getAdapter");
            if (adapter != null) {
                int n = (Integer) XposedHelpers.callMethod(adapter, "getCount");
                for (int i = 0; i < n; i++) {
                    try {
                        Object f = XposedHelpers.callMethod(adapter, "getItem", i);
                        emit("PAGER item[" + i + "]=" + (f == null ? "null"
                                : f.getClass().getName()));
                    } catch (Throwable t) {
                        emit("PAGER item[" + i + "] err: " + t);
                    }
                }
                try {
                    Object title = XposedHelpers.callMethod(adapter, "getPageTitle", 0);
                    emit("PAGER title[0]=" + title);
                } catch (Throwable ignored) {
                }
            }
            int tid = root.getResources().getIdentifier(
                    "tablayout_id", "id", "com.android.launcher3");
            View tabs = tid == 0 ? null : root.findViewById(tid);
            if (tabs instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) tabs;
                emit("TABS count=" + g.getChildCount()
                        + " child0=" + (g.getChildCount() > 0
                                ? g.getChildAt(0).getClass().getSimpleName() : "-"));
                android.view.ViewGroup strip = null;
                for (int i = 0; i < g.getChildCount(); i++) {
                    if (g.getChildAt(i) instanceof android.view.ViewGroup) {
                        strip = (android.view.ViewGroup) g.getChildAt(i);
                        break;
                    }
                }
                if (strip != null) {
                    emit("TABS strip children=" + strip.getChildCount());
                    for (int i = 0; i < Math.min(strip.getChildCount(), 12); i++) {
                        View c = strip.getChildAt(i);
                        String txt = c instanceof android.widget.TextView
                                ? String.valueOf(((android.widget.TextView) c).getText()) : "";
                        emit("TABS tab[" + i + "]=" + c.getClass().getSimpleName()
                                + " [" + txt + "]");
                    }
                }
            }
        } catch (Throwable t) {
            emit("PAGER items probe err: " + t);
        }
        emit("--- LAUNCHER DUMP END ---");
    }

    /**
     * 深挖当前可见页的内部结构。
     *
     * <p>总结构 dump 的深度上限是 9，到 {@code LauncherScrollViewPager} 的子 View
     * 就截断了，看不到页面里到底有哪些卡片。这里单独把可见页挖到 18 层，
     * 目的是拿到每张功能卡的容器 id，才能做「逐卡开关」。
     */
    /**
     * 把 adapter 的所有字段（含父类）打出来。
     *
     * <p>要做「关掉开关就把这一页从 ViewPager 里删掉」，必须先知道页数据存在哪个
     * 字段里、是 List 还是数组、元素是什么类型。靠猜不行，只能反射看一眼。
     */
    private static void dumpAdapterFields(Object adapter) {
        for (Class<?> k = adapter.getClass(); k != null && k != Object.class;
                k = k.getSuperclass()) {
            java.lang.reflect.Field[] fs = k.getDeclaredFields();
            for (java.lang.reflect.Field f : fs) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(adapter);
                    emit("ADAPTER " + k.getSimpleName() + "." + f.getName()
                            + " (" + f.getType().getSimpleName() + ") = " + describe(v));
                } catch (Throwable t) {
                    emit("ADAPTER " + k.getSimpleName() + "." + f.getName()
                            + " <err " + t.getClass().getSimpleName() + ">");
                }
            }
        }
    }

    private static String describe(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof java.util.List) {
            java.util.List<?> l = (java.util.List<?>) v;
            String first = l.isEmpty() ? "-" : String.valueOf(l.get(0));
            if (first.length() > 60) {
                first = first.substring(0, 60);
            }
            return "List size=" + l.size() + " first=" + first;
        }
        String s = String.valueOf(v);
        if (s.length() > 80) {
            s = s.substring(0, 80);
        }
        return s;
    }

    private static void dumpVisiblePage(View root) {
        try {
            int id = root.getResources().getIdentifier(
                    "pagertabcontent", "id", "com.android.launcher3");
            View vp = id == 0 ? null : root.findViewById(id);
            if (!(vp instanceof android.view.ViewGroup)) {
                emit("PAGE pager not found");
                return;
            }
            android.view.ViewGroup g = (android.view.ViewGroup) vp;
            emit("--- PAGE DUMP START (children=" + g.getChildCount() + ") ---");
            for (int i = 0; i < g.getChildCount(); i++) {
                View child = g.getChildAt(i);
                // ViewPager 里所有页都是 VISIBLE，只是靠平移挪到屏幕外，所以不能按
                // visibility 过滤，必须看它当前是不是停在 x=0（也就是用户看到的这页）。
                int[] xy = new int[2];
                child.getLocationOnScreen(xy);
                if (xy[0] < -100 || xy[0] > 100) {
                    continue;
                }
                emit("PAGE[" + i + "] " + child.getClass().getSimpleName()
                        + " id=" + idOf(child));
                StringBuilder sb = new StringBuilder();
                walkDeep(child, 0, sb, new int[]{0});
                emit(sb.toString());
            }
            emit("--- PAGE DUMP END ---");
        } catch (Throwable t) {
            emit("PAGE dump err: " + t);
        }
    }

    private static String idOf(View v) {
        try {
            int rid = v.getId();
            if (rid == View.NO_ID) {
                return "";
            }
            return v.getResources().getResourceEntryName(rid);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void walkDeep(View v, int depth, StringBuilder sb, int[] budget) {
        if (depth > 18 || budget[0] > 500) {
            return;
        }
        budget[0]++;
        String text = "";
        if (v instanceof android.widget.TextView) {
            CharSequence c = ((android.widget.TextView) v).getText();
            if (c != null) {
                text = c.toString().replace('\n', ' ');
                if (text.length() > 20) {
                    text = text.substring(0, 20);
                }
            }
        }
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(v.getClass().getSimpleName())
                .append(" id=").append(idOf(v))
                .append(" vis=").append(v.getVisibility());
        if (v.getWidth() > 0) {
            sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        }
        int[] xy = new int[2];
        v.getLocationOnScreen(xy);
        sb.append(" @").append(xy[0]).append(',').append(xy[1]);
        if (!text.isEmpty()) {
            sb.append(" [").append(text).append(']');
        }
        sb.append('\n');
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walkDeep(g.getChildAt(i), depth + 1, sb, budget);
            }
        }
    }

    /** 按行发日志：logcat 单条上限约 4KB，整块发会被截断。 */
    private static void emit(String block) {
        for (String line : block.split("\n")) {
            XposedBridge.log("SEPROBE " + line);
        }
    }

    private static void walk(View v, int depth, StringBuilder sb, int[] budget) {
        if (depth > 9 || budget[0] > 240) {
            return;
        }
        budget[0]++;
        String id = "";
        try {
            int rid = v.getId();
            if (rid != View.NO_ID) {
                id = v.getResources().getResourceEntryName(rid);
            }
        } catch (Throwable ignored) {
        }
        String text = "";
        if (v instanceof android.widget.TextView) {
            CharSequence c = ((android.widget.TextView) v).getText();
            if (c != null) {
                text = c.toString().replace('\n', ' ');
                if (text.length() > 18) {
                    text = text.substring(0, 18);
                }
            }
        }
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(v.getClass().getSimpleName())
                .append(" id=").append(id)
                .append(" vis=").append(v.getVisibility());
        if (v.getWidth() > 0) {
            sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        }
        if (!text.isEmpty()) {
            sb.append(" [").append(text).append(']');
        }
        sb.append('\n');
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walk(g.getChildAt(i), depth + 1, sb, budget);
            }
        }
    }

    // ====================== 卡片尺寸：竖屏任务也不许撑歪网格 ======================

    /**
     * 把所有任务卡片的宽高比钉死成同一个值。
     *
     * <p>{@code TaskView.updateTaskSize()} 里那段是这么写的：
     * <pre>
     * float ratio = task.getVisibleThumbnailRatio(false);   // 快照 宽/高
     * int w = Math.max(gridW, gridH);
     * if (ratio == 0)      { h = gridH + margin; w = gridW; }
     * else if (ratio &gt; 1) { h = (int)(w / ratio) + margin; }   // 横屏：485 → 485×357
     * else                 { h = w + margin; w = (int)(w * ratio); } // 竖屏：485×0.665=322 → 322×490
     * </pre>
     * 竖屏应用的快照比小于 1，卡片就被算成竖的。实测「时钟」是 327×490，其它卡
     * 485×357 —— 一张竖卡混进网格，布局直接乱掉，滚动范围也会算出 min==max 的
     * 退化值，于是 {@code clampScroll} 把整排卡片甩出屏幕。
     *
     * <p>这个方法全 apk 只有一个调用方（就是上面那段），改成常量不影响别处。
     */
    private static void hookCardAspect(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_TASK, cl,
                    "getVisibleThumbnailRatio", boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            // Task 不是 View，只能从进程上下文拿方向/开关。
                            // 网格关掉（或还拿不到上下文）就别钉比例，交回任务自己的快照比例。
                            Context ctx = appContext();
                            if (ctx == null || !gridActive(ctx)) {
                                return;
                            }
                            SafeHook.setResult(param, sCardRatio);
                        }
                    });
            XposedBridge.log("SettingsEnhance: card aspect unified");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: card aspect hook failed: " + t);
        }
    }

    /**
     * 大卡宽度是小卡的几倍。
     *
     * <p>3 倍（1455px）配两行小卡的高度，高宽比约 0.72，比小卡自己的 1.36
     * 宽一倍，右边那一列的视觉重量才压得住左边两列小卡。
     */
    private static final float BIG_CARD_WIDTH_RATIO = 3f;

    /** 小卡两行之间的间距（像素）。{@link #measureGridRowGap} 实测填入，-1 表示还没量到。 */
    private static volatile int sGridRowGap = -1;

    /**
     * 两行小卡的实测总高：第一行上沿 → 第二行下沿。0 表示还没量到。
     *
     * <p>为什么不拿 {@code smallH * 2 + rowGap} 算：那条路要经过
     * {@code ratio → height} 的换算，中间还夹着
     * {@code overviewTaskThumbnailTopMarginPx}，实测算出来 1063、真正渲染成 1104，
     * 差 41px，上沿就比第一行小卡高出一截。这里直接量真实像素，
     * 再原样写进 LayoutParams，绕开整条公式。
     */
    private static volatile int sTwoRowHeight;

    /** 第一行小卡（上沿最靠上的那张）。对齐大卡位置时拿它当基准。 */
    private static volatile View sFirstRowCard;

    /** {@link #applyBigCardSize} 里复用，避免每帧 new int[2]。 */
    private static final int[] sBigLoc = new int[2];
    private static final int[] sSmallLoc = new int[2];

    /** 上一次看到的「大卡对齐双小卡」开关值，用来检测开关切换。 */
    private static volatile boolean sLastTallFlag;

    /**
     * 钩 {@code RecentsView.getFocusedTaskRatio()}，把大卡拉长到「两行小卡」那么高。
     *
     * <p><b>当前已停用，{@link #install} 里不再调用。</b>原因不是钩点选错了，而是
     * 它和 {@link #hookLastComputedTaskSize} 会互相喂数据，最终变成平方关系：
     * <pre>
     *   本方法：bigW = getLastComputedTaskSize().width()   // ← 已被下一个钩子改成 3×小卡宽
     *          ratio = bigW / bodyH
     *   updateTaskSize()：side = max(w, h)                 // ← w 也是 3×小卡宽
     *                     height = side * ratio           // ← 宽度进了两次
     * </pre>
     * 实测「算出来 1063、渲染成 1104」这种对不上的数字就是这么来的。
     *
     * <p>现在大卡高度统一由 {@link #applyBigCardSize} 直接写 {@code LayoutParams}，
     * 宽度仍由 {@link #hookLastComputedTaskSize} 提供基准。保留本方法是为了留下
     * 反汇编结论，将来若要回到 ratio 路线，必须改成从字段读原始高度、绕开钩子。
     *
     * <p>下面这段结论仍然有效：大卡和小卡走两个完全不同的比例入口，
     * <pre>
     *   Rect r = recentsView.getLastComputedTaskSize();
     *   float ratio = isFocusedTask()
     *           ? recentsView.getFocusedTaskRatio()          // ← 大卡
     *           : mTask.getVisibleThumbnailRatio(false);     // ← 小卡
     *   int side = Math.max(w, h);
     *   height = ratio &lt;= 1 ? (int) (side / ratio) : (int) (side * ratio);
     * </pre>
     * 只钩 {@code getVisibleThumbnailRatio} 是管不到大卡的。
     */
    private static void hookFocusedTaskRatio(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "getFocusedTaskRatio",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                if (!Config.bigCardTall) {
                                    return;   // 关：交回原生
                                }
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                // 竖屏是「全小卡」，没有大卡，别插手
                                if (ctx == null || !gridGeom(ctx)) {
                                    return;
                                }
                                int targetH = tallCardHeight(param.thisObject);
                                if (targetH <= 0) {
                                    return;   // 量不出来就别猜
                                }
                                Object big = XposedHelpers.callMethod(
                                        param.thisObject, "getLastComputedTaskSize");
                                if (!(big instanceof android.graphics.Rect)) {
                                    return;
                                }
                                int bigW = ((android.graphics.Rect) big).width();
                                if (bigW <= 0) {
                                    return;
                                }
                                // 原生公式是 height = side / ratio + margin，
                                // 那个 margin 是 DeviceProfile.overviewTaskThumbnailTopMarginPx
                                // （实测 240dpi 下约 47px）。不减掉它，大卡会比
                                // 两行小卡高出这么一截，上沿对不齐。
                                int margin = 0;
                                try {
                                    Object act = SafeHook.field(param.thisObject, "mActivity");
                                    if (act != null) {
                                        Object dp = XposedHelpers.callMethod(act, "getDeviceProfile");
                                        margin = SafeHook.intField(
                                                dp, 0, "overviewTaskThumbnailTopMarginPx");
                                    }
                                } catch (Throwable ignored) {
                                }
                                int bodyH = targetH - margin;
                                if (bodyH <= 0) {
                                    bodyH = targetH;
                                }
                                if (gridDebug(ctx)) {
                                    XposedBridge.log("SettingsEnhance: tall card -> ratio="
                                            + (bigW / (float) bodyH) + " (w=" + bigW
                                            + " target=" + targetH + " margin=" + margin + ")");
                                }
                                SafeHook.setResult(param, bigW / (float) bodyH);
                            } catch (Throwable t) {
                                SafeHook.log("focused ratio: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: focused task ratio hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: focused ratio hook failed: " + t);
        }
    }

    /**
     * 钩 {@code RecentsView.getLastComputedTaskSize()}，把大卡的「基准宽度」改成小卡的两倍。
     *
     * <p>反汇编 {@code TaskView.updateTaskSize()} 之后才确认：大卡最终写进
     * LayoutParams 的宽度就是 {@code Math.max(基准宽, 基准高)}，而基准来自
     * {@code RecentsView.getLastComputedTaskSize()}。想改大卡宽度只能从这一个入口动
     * —— 直接改 LayoutParams 会在下一次 {@code updateTaskSize()} 时被覆盖回去。
     *
     * <p>返回的是<b>副本</b>：原 Rect 是 {@code mLastComputedTaskSize} 本体，
     * 被滚动边界、padding、缩略图矩阵一堆地方共享，就地改会把它们全带偏。
     */
    private static void hookLastComputedTaskSize(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "getLastComputedTaskSize",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                if (!Config.bigCardTall && !Config.bigCardWide) {
                                    return;   // 都关：交回原生
                                }
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                // 竖屏没有大卡，别插手
                                if (ctx == null || !gridGeom(ctx)) {
                                    return;
                                }
                                Object res = param.getResult();
                                if (!(res instanceof android.graphics.Rect)) {
                                    return;
                                }
                                int smallW = gridSmallWidth(param.thisObject);
                                if (smallW <= 0) {
                                    return;
                                }
                                int targetW = Math.round(smallW * BIG_CARD_WIDTH_RATIO);
                                android.graphics.Rect r = (android.graphics.Rect) res;
                                if (r.width() == targetW) {
                                    return;
                                }
                                SafeHook.setResult(param, new android.graphics.Rect(
                                        r.left, r.top, r.left + targetW, r.bottom));
                            } catch (Throwable t) {
                                SafeHook.log("last computed size: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: last computed task size hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: last computed size hook failed: " + t);
        }
    }


    /** 「两行小卡 + 中间那道行距」的总高度；量不出来返回 -1。 */
    private static int tallCardHeight(Object recents) {
        try {
            Object gs = XposedHelpers.getObjectField(recents, "mLastComputedGridTaskSize");
            if (!(gs instanceof android.graphics.Rect)) {
                return -1;
            }
            int smallH = ((android.graphics.Rect) gs).height();
            if (smallH <= 0 || sGridRowGap < 0) {
                return -1;
            }
            return smallH * 2 + sGridRowGap;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 量一下网格里两行小卡之间的间距。
     *
     * <p>行距没有现成字段可读 —— 反汇编里 {@code updateGridProperties()} 是拿
     * {@code DeviceProfile} 的 cell 尺寸现算的，没有留中间结果。所以直接看
     * 两张小卡的实际位置：同一列上下两张，{@code top + translationY} 的差值
     * 减去一张卡的高度，就是行距。
     *
     * <p>量不到（只有一行小卡、或者卡片还没布局）就保持 -1，
     * {@link #tallCardHeight} 会据此拒绝改高度 —— 宁可不动，也不要算错。
     */
    private static void measureGridRowGap(Object recents) {
        try {
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            if (count < 2) {
                return;
            }
            // 这里不再读 mLastComputedGridTaskSize 当标准高：它跟卡片的
            // getHeight() 对不上，拿它过滤会把所有卡筛掉（实测 sTwoRowHeight
            // 恒为 0）。标准高改由下面「非大卡里最矮的那张」现算。
            Object big = bigTaskView(recents);
            // 「大卡」可能不止一张：自由窗口（小窗）的任务在最近任务里也是一张
            // 宽卡，实测宽度 1455，正好和我们 3×小卡宽撞上。只排除一张的话，
            // 另一张会被当成小卡混进统计，把 twoRow 算成 516（真实 1221）。
            // 所以这里按宽度排除所有宽卡，而不是按对象排除一张。
            int smallW = gridSmallWidth(recents);

            // 先扫一遍，收集所有「非大卡」的卡片和它们的实际高度。
            // 标准小卡高度取其中**最矮**的那个 —— 不能用
            // mLastComputedGridTaskSize.height()：那个值跟卡片的 getHeight()
            // 对不上（实测差得挺多），拿它当过滤标准会把所有卡都筛掉，
            // 于是 sTwoRowHeight 永远是 0，齐平完全不生效。
            int n = 0;
            View[] vs = new View[count];
            int[] tops = new int[count];
            int[] hs = new int[count];
            int stdH = Integer.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
                if (!(tv instanceof View)) {
                    continue;
                }
                if (tv == big) {
                    continue;   // 大卡不参与，它的高度正是要改的东西
                }
                if (smallW > 0 && ((View) tv).getWidth() >= smallW * 1.25f) {
                    continue;   // 另一张宽卡（小窗），同样不参与
                }
                View v = (View) tv;
                if (v.getVisibility() != View.VISIBLE || v.getHeight() <= 0) {
                    continue;
                }
                vs[n] = v;
                // 必须用 top + translationY：网格布局里所有 TaskView 的 top 都是 0，
                // 真正的位置全在 translationY 上。只用 getTop() 会得到
                // 「每张卡都在 y=0」，量出来的总高永远等于一张卡的高度。
                tops[n] = v.getTop() + Math.round(v.getTranslationY());
                hs[n] = v.getHeight();
                if (hs[n] < stdH) {
                    stdH = hs[n];
                }
                n++;
            }
            if (n < 2 || stdH == Integer.MAX_VALUE) {
                return;   // 小卡不到两张，量不出两行
            }

            java.util.TreeSet<Integer> rows = new java.util.TreeSet<Integer>();
            int minTop = Integer.MAX_VALUE;
            int maxBottom = Integer.MIN_VALUE;
            View firstRow = null;
            for (int i = 0; i < n; i++) {
                // 只认标准小卡高度。过渡帧里尺寸异常的卡不参与，
                // 否则它们的 translationY 和高度会把 maxBottom 撑大
                // （实测量出 1221，真实只有 1050，大卡就整体偏 20px）。
                if (Math.abs(hs[i] - stdH) > 8) {
                    continue;
                }
                rows.add(tops[i]);
                int bottom = tops[i] + hs[i];
                if (tops[i] < minTop) {
                    minTop = tops[i];
                    firstRow = vs[i];   // 上沿最靠上的那张 = 第一行
                }
                if (bottom > maxBottom) {
                    maxBottom = bottom;
                }
            }
            if (firstRow != null) {
                sFirstRowCard = firstRow;
            }
            // 两行小卡的总高（第一行上沿 → 第二行下沿）
            if (minTop != Integer.MAX_VALUE && maxBottom > minTop) {
                int h = maxBottom - minTop;
                // 只有一行时 h ≈ stdH，没意义；超过 4 行高也不正常
                if (h > stdH && h < stdH * 4) {
                    sTwoRowHeight = h;
                }
            }
            if (rows.size() < 2) {
                return;   // 只有一行，量不出行距
            }
            Integer first = rows.first();
            Integer second = rows.higher(first);
            if (first == null || second == null) {
                return;
            }
            int gap = second - first - stdH;
            // 合理范围 0 ~ 两倍小卡高。超出说明这两个不是同一列的上下两张，别用。
            if (gap >= 0 && gap <= stdH * 2) {
                sGridRowGap = gap;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 该被当成「大卡」的那一张：优先用原生认定的 focused 卡，取不到再退回「最宽的那张」。
     *
     * <p><b>为什么不能只用最宽的。</b>自由窗口（小窗）的任务在最近任务里也是一张宽卡，
     * 实测宽度 1455，和「3×小卡宽」撞在一起。这时 {@code biggestTaskView()} 会返回
     * 小窗那张（先遍历到），于是尺寸和垂直偏移全被套到错的卡上 ——
     * 表现就是大卡悬在半空、和小卡完全不对齐。
     */
    private static View focusedCard(Object recents) {
        try {
            Object f = XposedHelpers.callMethod(recents, "getFocusedTaskView");
            if (f instanceof View) {
                View fv = (View) f;
                if (fv.getVisibility() == View.VISIBLE && fv.getWidth() > 0) {
                    return fv;
                }
            }
        } catch (Throwable ignored) {
        }
        return biggestTaskView(recents);
    }

    /**
     * 直接在布局里把大卡的 {@code LayoutParams} 改成「小卡宽 × 倍数」和「两行小卡总高」。
     *
     * <p><b>为什么不靠 {@code updateTaskSize} 的钩子。</b>那个方法只在卡片 bind、
     * 或「还没有大卡」时才被调用 —— 等它跑完再改已经晚了一拍，而且它内部算出来的
     * 高度还夹着一层 {@code overviewTaskThumbnailTopMarginPx}，实测比目标多 47px，
     * 上沿就比第一行小卡高出一截，也就是「没齐平」。
     *
     * <p>这里每轮布局直接比对 {@code LayoutParams}，不一致才改；改完下一轮就一致，
     * 不会和 requestLayout 互相拉扯。
     */
    private static void applyBigCardSize(Object recents) {
        if (!Config.bigCardTall && !Config.bigCardWide) {
            return;
        }
        try {
            int smallW = gridSmallWidth(recents);
            int dbgCtx2 = 0;
            Context dctx = recents instanceof View ? ((View) recents).getContext() : null;
            if (dctx != null && gridDebug(dctx)) {
                XposedBridge.log("SettingsEnhance: apply big probe tall=" + Config.bigCardTall
                        + " wide=" + Config.bigCardWide
                        + " twoRow=" + sTwoRowHeight
                        + " smallW=" + smallW);
            }
            if (smallW <= 0) {
                return;
            }
            int targetW = Math.round(smallW * BIG_CARD_WIDTH_RATIO);
            int targetH;
            if (Config.bigCardTall) {
                // 「对齐双小卡」：高度 = 两行小卡实测总高
                targetH = sTwoRowHeight;
            } else {
                // 只开「强制 3 倍宽」：高度保持原生那一条，不跟着放大
                targetH = nativeBigCardHeight(recents);
            }
            if (targetH <= 0) {
                return;   // 还没量到，等下一轮
            }
            View big = focusedCard(recents);
            if (big == null) {
                return;
            }
            // 大卡还没长起来（过渡帧里全是小卡）时别动，否则会把一张小卡撑大
            if (big.getWidth() < smallW * 1.2f) {
                return;
            }
            ViewGroup.LayoutParams lp = big.getLayoutParams();
            if (lp == null) {
                return;
            }

            // 分两轮做，不能挤在一轮里：
            //   第 1 轮改 LayoutParams，然后立刻 return，等这一轮布局真正跑完；
            //   第 2 轮（尺寸已经对上了）才拿屏幕坐标补垂直偏移。
            // 挤在一轮里的后果是 setLayoutParams 之后视图还没重新测量，
            // getLocationOnScreen 读到的仍是旧高度的位置，算出来的偏移是错的；
            // 而且以前把补偿写在「尺寸变化」的分支里，尺寸一旦稳定就再也不校正，
            // 于是偏移永远停在第一次算错的那个值上 —— 表现就是「还是没齐平」。
            if (lp.width != targetW || lp.height != targetH) {
                lp.width = targetW;
                lp.height = targetH;
                big.setLayoutParams(lp);
                if (gridDebug(big.getContext())) {
                    XposedBridge.log("SettingsEnhance: apply big size -> "
                            + targetW + "x" + targetH + " (twoRow=" + targetH
                            + " smallW=" + smallW + ")");
                }
                return;   // 位置留到下一轮再对
            }

            // 尺寸已经正确，这一轮只负责把上沿对齐到第一行小卡。
            // 大卡按自己整格居中、小卡按两行整体居中，基准本来就不同，
            // 实测差 40px 左右，差多少补多少。
            View ref = sFirstRowCard;
            if (ref == null || ref == big
                    || ref.getWindowToken() == null || big.getWindowToken() == null) {
                return;
            }
            big.getLocationOnScreen(sBigLoc);
            ref.getLocationOnScreen(sSmallLoc);
            int delta = sSmallLoc[1] - sBigLoc[1];
            if (Math.abs(delta) > 2) {
                big.setTranslationY(big.getTranslationY() + delta);
                if (gridDebug(big.getContext())) {
                    XposedBridge.log("SettingsEnhance: align big card dy=" + delta
                            + " -> translationY=" + big.getTranslationY());
                }
            }
        } catch (Throwable t) {
            SafeHook.log("apply big card size: " + t);
        }
    }

    /** 原生大卡高度（{@code mLastComputedTaskSize} 的 height）。只开「3 倍宽」时用它。 */
    private static int nativeBigCardHeight(Object recents) {
        try {
            Object r = XposedHelpers.callMethod(recents, "getLastComputedTaskSize");
            if (r instanceof android.graphics.Rect) {
                return ((android.graphics.Rect) r).height();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // ====================== 特性开关（分屏 / 网格）======================
    /**
     * 打开作业帮关掉的两个 Launcher3 特性开关。
     *
     * <p>{@code FeatureFlags} 里这两个都是 {@code getDebugFlag(name, false, ...)}：
     * <ul>
     *   <li>{@code ENABLE_SPLIT_SELECT} —— 「分屏选择」那套 overview UI。
     *       关着的时候 {@code OVERVIEW_SPLIT_SELECT} 状态根本进不去，
     *       所以 {@code initiateSplitSelect} 摆好占位也没用，状态机把
     *       {@code goToState} 直接吞掉（实测 before=Overview / after=Overview）。
     *       这也是长按菜单里没有「分屏」的原因。</li>
     *   <li>{@code ENABLE_OVERVIEW_GRID} —— 平板上的网格多任务（当前应用大卡 +
     *       后台卡片缩一半排在左侧），就是 LineageOS 那个样子。</li>
     * </ul>
     * 两个开关都是 {@code DebugFlag} 实例，{@code get()} 读的是 {@code mCurrentValue}，
     * 所以按实例把它掰成 true，别去改全局的 defaultValue。
     */
    private static void hookFeatureFlags(ClassLoader cl) {
        XC_MethodHook hook = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                Object key = SafeHook.field(param.thisObject, "key", "d");
                if (!FLAG_SPLIT.equals(key) && !FLAG_GRID.equals(key)) {
                    return;
                }
                if (!Boolean.TRUE.equals(param.getResult())) {
                    SafeHook.setResult(param, Boolean.TRUE);
                }
            }
        };
        // DebugFlag 覆写了 get()，两个都得挂。
        //
        // 桌面 7.13.2 开了 R8，这几个内部类全改名了（反汇编确认）：
        //   FeatureFlags            → z7.c
        //   FeatureFlags$BooleanFlag→ z7.b      （字段 d=key、g=value，get() → k()）
        //   FeatureFlags$DebugFlag  → com.android.launcher3.uioverrides.b（继承 z7.b，同样 k()）
        // 老版本仍是原名。两套都试，谁在就用谁。
        int hooked = 0;
        for (String[] pair : new String[][]{
                {"com.android.launcher3.config.FeatureFlags$BooleanFlag", "get"},
                {"com.android.launcher3.config.FeatureFlags$DebugFlag", "get"},
                {"z7.b", "k"},
                {"com.android.launcher3.uioverrides.b", "k"}}) {
            if (hookOneFlag(cl, pair[0], pair[1], hook)) {
                hooked++;
            }
        }
        XposedBridge.log("SettingsEnhance: feature flags hooked=" + hooked);
    }

    private static boolean hookOneFlag(ClassLoader cl, String className, String method,
            XC_MethodHook hook) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(className, cl);
            if (cls == null) {
                return false;
            }
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if (method.equals(m.getName())) {
                    XposedBridge.hookMethod(m, hook);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ======================= 多任务：网格排版 =======================

    /**
     * 让多任务走 AOSP 的「网格模式」——就是 LineageOS 那个样子：
     * 当前应用一张大卡居中，后台的几张缩到一半大小、在左边竖着排一列。
     *
     * <p>两边的 {@code showAsGrid()} 实现完全一样：
     * <pre>
     * return mOverviewGridEnabled
     *     || mSizeStrategy.stateFromGestureEndTarget(target)
     *            .displayOverviewTasksAsGrid(mActivity.getDeviceProfile());
     * </pre>
     * 差别在于这个 ROM 上两个条件都没成立，于是退回传统的横向翻页。
     * 网格排版本身的代码（{@code mGridProgress} / {@code mTopRowIdSet} /
     * {@code TaskView.setGridProgress} / {@code getSizeAdjustment}）在作业帮这版里是完整的，
     * 所以直接把返回值改成 true 就能拿到原生那套排布。
     */
    private static void hookRecentsGrid(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "showAsGrid",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                if (Boolean.TRUE.equals(param.getResult())) {
                                    return;
                                }
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                SafeHook.setResult(param, Boolean.TRUE);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: grid: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: recents grid hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents grid hook failed: " + t);
        }
    }

    // ======================= 多任务：滚动边界 =======================

    /**
     * 修正网格多任务的可滚动范围——「划到最后一个就停住」。
     *
     * <p>原生的 {@code computeMinScroll} / {@code computeMaxScroll} 是按「页」算的：
     * <pre>
     * min = showAsGrid() &amp;&amp; focused != null ? focused : 第一页
     * max = mDisallowScrollToClearAll ? 最后一个任务 : 清空按钮
     * </pre>
     * 实测这版网格下两个端点都错（8 张卡、横屏 2176 宽）：
     * <pre>
     *   #6{scroll=-2666,focus=true}   ← 最近打开的大卡，页偏移是最大值
     *   #7{scroll=-5251}              ← 最老那张，页偏移是最小值
     * </pre>
     * 于是 {@code min} 取到 focused 的 -2666，正好等于 {@code max}，
     * 左边所有小卡被锁死（窗口一多就滑不过去）；而 {@code max} 落在圆形清空钮上
     * （清空钮在网格里排在所有卡之后），滑到最老那列还能再往右滑出一段空白。
     *
     * <p>而且 {@code getScrollForPage()} 在网格下是「基准位置 + 网格平移」，
     * 并不等于「这张卡贴到屏幕左边该滚多少」。实测某一帧：最左那张
     * {@code l=1016, tx=1991, scroll=1397}，当前 {@code x=2987} 时它才正好画在
     * {@code draw=20}；按 {@code scroll=1397} 当边界会把整排卡片推到右边、
     * 左边留一大块空白。
     *
     * <p>所以这里不用页偏移，直接用几何算：一张卡的实际绘制位置是
     * {@code left + translationX - scrollX}，于是
     * <ul>
     *   <li>内容左端贴屏幕左边：{@code x = min(left + tx)}</li>
     *   <li>内容右端贴屏幕右边：{@code x = max(left + tx + width) - 视图宽}</li>
     * </ul>
     * 两端之间就是「所有卡都能看全、且两端不留空白」的范围。内容比屏幕窄时
     * （卡片少）不做居中，直接钉在右端——大窗口永远靠右。
     *
     * <p>另外把 {@code setDisallowScrollToClearAll} 掰成 true：我们自建了动作栏，
     * 原生圆形清空钮一直是 GONE，不该再算作一页。
     */
    private static void hookRecentsScroll(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "setDisallowScrollToClearAll",
                    boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                param.args[0] = Boolean.TRUE;
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: disallow clear all: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: recents scroll hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents scroll hook failed: " + t);
        }

        // 网格模式下，划掉一张卡后 RecentsView 会把整条动作栏淡出：
        //   if (showAsGrid() && getFocusedTaskView() == null) animateActionsViewOut();
        // 我们自建的三个按钮就长在这条动作栏里，跟着一起没了。
        // 这条动作栏是我们自己的，别让它被淡出。
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "animateActionsViewOut",
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                // 只有「还在多任务里」才留：离开概览时原生这次淡出必须放行，
                                // 否则三个按钮就浮到桌面上了
                                if (ctx != null && gridActive(ctx)
                                        && inOverview(param.thisObject)) {
                                    SafeHook.setResult(param, null);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: actions keep: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: animateActionsViewOut hook failed: " + t);
        }

        // 进多任务时打标记：等布局把范围算好，一次性滚到大卡那里
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "setOverviewStateEnabled",                    boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            // 先翻状态：方法体内部可能回调 updateActionsView / animateActionsViewOut，
                            // 那时读到的必须已经是新值
                            sInOverview = Boolean.TRUE.equals(param.args[0]);
                        }

                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                if (!sInOverview) {
                                    // 离开概览：主动把我们那排按钮收掉，不指望原生路径一定跑到
                                    hideCustomActions(param.thisObject);
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                // 两种朝向都要做的准备：缓存和脏检查基准都属于
                                // 「一次多任务会话」的粒度，进场必须清干净。
                                if (ctx != null && gridActive(ctx)) {
                                    // 进场读一次最新开关：用户很可能刚在设置页
                                    // 切了「大卡高度对齐双小卡」，不刷新就得重启桌面。
                                    Config.refresh(ctx);
                                    // 作废「刚才用的哪个应用」的缓存 ——
                                    // 本次会话只问系统一次，但又一定是最新值
                                    invalidateRecentAppCache();
                                    // 脏检查基准清零：上次退出时的卡片数/scrollX
                                    // 很可能和这次一样，不清就会把第一次布局误判成
                                    // 「没变化」直接跳过，大卡位置全错。
                                    sPipeCount = -1;
                                    sPipeProg = -1f;
                                    sPipeScroll = Integer.MIN_VALUE;
                                    // 两行小卡的高度也重新量：上次可能只有一行，
                                    // 或者任务数变了、行数变了，旧值不能再用。
                                    sTwoRowHeight = 0;
                                    sGridRowGap = -1;
                                    sFirstRowCard = null;
                                }
                                // 「滚到大卡那儿」是横屏几何，竖屏没有大卡，别做
                                if (ctx != null && gridGeom(ctx)) {
                                    sAlignToFocused = true;
                                    sAlignTries = 0;
                                    // 每次进场重新认定「谁是大卡」：
                                    // 上次退出多任务时留下的 id 可能已经失效
                                    sFocusTargetId = -1;
                                    focusRunningTask(param.thisObject);
                                    // 进度由 hookGridProgress 持续压在 1 上，
                                    // 这里不用再手动顶一次 —— 顶了也会被原生动画拉回 0。
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: overview enter: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: setOverviewStateEnabled hook failed: " + t);
        }

        // 滚动时按「离 focused 大卡多远」把动作栏淡出（原生实现，见下），这里换成几何判断。
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "computeScrollHelper",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                // 动作栏的显隐是按「大卡露出多少」算的，竖屏没有大卡
                                if (ctx == null || !gridGeom(ctx)) {
                                    return;
                                }
                                syncActionsAlpha(param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: sync actions: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: computeScrollHelper hook failed: " + t);
        }

        XC_MethodHook bounds = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                try {
                    if (!(param.thisObject instanceof View)) {
                        return;
                    }
                    View self = (View) param.thisObject;
                    Context ctx = self.getContext();
                    // 滚动边界只有横屏那套几何算得对，竖屏交回原生
                    if (ctx == null || !gridGeom(ctx)) {
                        return;
                    }
                    int[] range = contentScrollRange(param.thisObject);
                    if (range == null) {
                        return;
                    }
                    boolean isMax = "computeMaxScroll".equals(param.method.getName());
                    SafeHook.setResult(param, isMax ? range[1] : range[0]);
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: scroll bounds: " + t);
                }
            }
        };
        for (String m : new String[]{"computeMinScroll", "computeMaxScroll"}) {
            try {
                XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, m, bounds);
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: hook " + m + " failed: " + t);
            }
        }
    }

    /**
     * 按卡片实际几何算出可滚动范围 {@code {min, max}}；没有卡片时返回 null。
     *
     * <p>取的是 {@code left + translationX}，即卡片在当前布局下的真实横向位置，
     * 不含 {@code scrollX}。
     */
    private static int[] contentScrollRange(Object recents) {
        if (!(recents instanceof View)) {
            return null;
        }
        View view = (View) recents;
        int viewWidth = view.getWidth();
        if (viewWidth <= 0) {
            return null;
        }
        int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
        if (count <= 0) {
            return null;
        }

        // 基准尺寸：大卡（focused）和小卡（mLastComputedGridTaskSize）。
        // 网格里只该有这两种框，尺寸对不上的（浮窗 / freeform / 还没布局完的）
        // 一律不参与边界计算——否则一张异常宽的卡就能把右边界撑出去，
        // 大卡再也贴不到右边。
        //
        // 大卡必须走 bigTaskView（按「最宽的那张」认），不能用 getFocusedTaskView()。
        // 后者读的是 mFocusedTaskId，那个字段每次 reset() 都被清成 -1，
        // 任务一多（>=4 张）就经常指回一张 485 的小卡：
        //   bigWidth 于是变成 485 → 真正的 1079 大卡在下面被 sizeLooksNormal
        //   判成「异常宽度」直接 continue 掉 → right 只算到小卡右缘
        //   → max 偏小 → 视口停在一堆卡片中间，大卡露在屏幕外。
        // 这就是「后台任务多时启动多任务，界面停在卡片中间」。
        Object focused = bigTaskView(recents);
        int bigWidth = focused instanceof View ? ((View) focused).getWidth() : 0;
        int smallWidth = 0;
        try {
            Object gridSize = XposedHelpers.getObjectField(recents, "mLastComputedGridTaskSize");
            if (gridSize instanceof android.graphics.Rect) {
                smallWidth = ((android.graphics.Rect) gridSize).width();
            }
        } catch (Throwable ignored) {
        }

        int left = Integer.MAX_VALUE;
        int right = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
            if (!(tv instanceof View)) {
                continue;
            }
            View v = (View) tv;
            int width = v.getWidth();
            if (width <= 0 || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            boolean isFocused = v == focused;
            if (!isFocused && !sizeLooksNormal(width, bigWidth, smallWidth)) {
                // 每帧都会走到，别刷屏：只在网格调试打开时输出
                Context dbgCtx = view.getContext();
                if (dbgCtx != null && gridDebug(dbgCtx)) {
                    XposedBridge.log("SettingsEnhance: skip odd task width=" + width
                            + " big=" + bigWidth + " small=" + smallWidth);
                }
                continue;
            }
            int start = v.getLeft() + Math.round(v.getTranslationX());
            int end = start + width;
            if (start < left) {
                left = start;
            }
            if (end > right) {
                right = end;
            }
        }
        if (left == Integer.MAX_VALUE) {
            return null;
        }
        int min = left;
        // scrollX 越大内容越往左。原生 max = right - viewWidth 正好把最后一张卡
        // 贴死在屏幕右边缘，这里 +gap 让内容再往左退一点，右边就留出空隙了。
        int max = right - viewWidth + edgeGap(recents);
        // 左边同样要留 gap，而且必须留够。
        // 之前 min = left（没减 gap）会让 scrollX 被夹到 min 上，
        // 大卡的实际绘制位置 = left + tx - scrollX 就比 max 时往右多出一个 gap，
        // 实测 draw=1150、w=1079 → 1150+1079=2229 > 2176，大卡右边被切掉 53px。
        // 左右对称地留出 gap，min/max 两个位置下大卡都不会被切。
        min = left - edgeGap(recents);
        if (max < min) {
            // 卡片加起来还没一屏宽：不居中，照样右对齐。
            // 「大窗口」永远是最右边那一张——哪怕整个多任务里只有它一张，
            // 它也得站在右边、和右边缘留那条缝，而不是飘到屏幕中间。
            // 这时 scrollX 会是负的，PagedView 照样能滚（它只按 min/max 夹）。
            min = max;
        }
        return new int[]{min, max};
    }

    /**
     * 这张卡的宽度是不是「网格该有的尺寸」。
     *
     * <p>只认两种：大卡宽度、标准小卡宽度，各允许 25% 误差（动画中间态会差一点）。
     * 两个基准都拿不到时不筛，免得把正常布局全挡掉。
     */
    private static boolean sizeLooksNormal(int width, int bigWidth, int smallWidth) {
        if (bigWidth <= 0 && smallWidth <= 0) {
            return true;
        }
        if (bigWidth > 0 && Math.abs(width - bigWidth) <= bigWidth / 4) {
            return true;
        }
        return smallWidth > 0 && Math.abs(width - smallWidth) <= smallWidth / 4;
    }

    /**
     * 内容右端和屏幕右边留的空隙。
     *
     * <p>原生算 {@code max = right - viewWidth}，最后一张卡正好贴死右边缘，
     * 大卡的圆角和阴影全被切在屏幕外。这里退回来一点。
     */
    private static int edgeGap(Object recents) {
        try {
            if (recents instanceof View) {
                float density = ((View) recents).getResources().getDisplayMetrics().density;
                return Math.max(1, Math.round(EDGE_GAP_DP * density));
            }
        } catch (Throwable ignored) {
        }
        return EDGE_GAP_DP;
    }

    /**
     * 按「大卡还剩多少露在屏幕上」决定动作栏的显隐。
     *
     * <p>原生那段（{@code RecentsView.computeScrollHelper()}）是这么写的：
     * <pre>
     * TaskView focused = getFocusedTaskView();
     * if (focused != null) {
     *     float abs = Math.abs(getScrollForPage(indexOfChild(focused)) - primaryScroll);
     *     int margin = mGridSideMargin;                       // overview_grid_side_margin，很小
     *     mActionsView.getScrollAlpha().setValue(bound((margin - abs) / margin, 0, 1));
     * }
     * </pre>
     * 它拿「focused 那一页的滚动量」和当前滚动量比，可网格模式下
     * {@code getScrollForPage()} 已经把 {@code mGridTranslationX} 算进去了
     * （见 {@code TaskView.getScrollAdjustment}），大卡对到屏幕右边时
     * {@code scrollX=3500} 而 {@code getScrollForPage(focused)=3581}，差 81px，
     * 比 {@code mGridSideMargin} 还大 → 明明已经贴着大卡，它却算出 alpha=0。
     * 这就是「滑出去再滑回来按钮就没了」。
     *
     * <p>所以这里不看页偏移，直接看几何：一张卡的实际绘制区间是
     * {@code [left + translationX - scrollX, + width]}，和视口的交集占它自己宽度的
     * 比例就是「露出来多少」。比例 {@value #BAR_HIDE_RATIO} 以下全隐，
     * {@value #BAR_SHOW_RATIO} 以上全显，中间线性过渡——滑到小卡那边按钮消失，
     * 滑回大卡立刻回来。
     */
    private static void syncActionsAlpha(Object recents) {
        if (!(recents instanceof View)) {
            return;
        }
        if (!inOverview(recents)) {
            // 已经回桌面了：别再按「大卡露出多少」去算 alpha，
            // 那套几何在桌面态是上一次多任务留下的，会把按钮重新点亮
            hideCustomActions(recents);
            return;
        }
        try {
            View rv = (View) recents;
            Object actions = XposedHelpers.getObjectField(recents, "mActionsView");
            if (actions == null) {
                return;
            }
            // 认卡统一走 bigTaskView：只有它才和 alignToFocused /
            // focusedFullyVisible 认的是同一张。
            View card = bigTaskView(recents);
            if (card == null) {
                // 这一帧还没有大卡（过渡态 / 卡片全被划掉）：维持原样，别乱改
                return;
            }
            int cardWidth = card.getWidth();
            int viewWidth = rv.getWidth();
            if (cardWidth <= 0 || viewWidth <= 0) {
                return;
            }
            int left = card.getLeft() + Math.round(card.getTranslationX()) - rv.getScrollX();
            int right = left + cardWidth;
            int overlap = Math.min(right, viewWidth) - Math.max(left, 0);
            float visible = overlap <= 0 ? 0f : Math.min(1f, overlap / (float) cardWidth);
            float target = (visible - BAR_HIDE_RATIO) / (BAR_SHOW_RATIO - BAR_HIDE_RATIO);
            if (target < 0f) {
                target = 0f;
            } else if (target > 1f) {
                target = 1f;
            }
            boolean fullyVisible = visible >= 0.999f;

            // ⓪ 大卡整张露出来时，确保动作栏这个 View 本身是 VISIBLE。
            //
            // 实测 uiautomator dump 里连 OverviewActionsView 的节点都没有
            // （整个视图树只有 overview_panel + 4 张 snapshot），
            // 说明它被设成了 GONE —— uiautomator 会跳过非 VISIBLE 节点。
            // 光清 mHiddenFlags 只影响 alpha，GONE 的 View 根本不参与绘制。
            if (fullyVisible) {
                ensureActionsVisible(actions);
            }

            // ① 清掉「因为滚动所以隐藏」这条原生标志。
            //
            // 这才是「只有两张卡时截图/分屏/锁定按钮不出现」的真正原因：
            // OverviewActionsView 的 alpha 是四路相乘——
            //   CONTENT_ALPHA × FULLSCREEN_ALPHA × HIDDEN_FLAGS_ALPHA × VISIBILITY_ALPHA
            // 而 HIDDEN_FLAGS_ALPHA 由 mHiddenFlags 是否为 0 决定。
            // 原生 updateActionsView() 里有：
            //   updateHiddenFlags(HIDDEN_FOCUSED_SCROLL, mFocusedTaskId != -1 && 滚动量 != 0)
            // 模块把 gridProgress 钉死成 1 之后，大卡靠 mGridTranslationX 推到最右，
            // 滚动量恒为非 0（实测 scrollX 在 -3920~0 之间），这条标志就一直开着，
            // HIDDEN_FLAGS_ALPHA 恒 0 —— View 明明 VISIBLE，整行按钮却透明看不见。
            //
            // 大卡整张露出来时就没有理由再隐藏，直接把这位置 0。
            if (fullyVisible) {
                clearHiddenFocusedScroll(actions);
            }

            // ② 滑动淡入淡出交给 CONTENT_ALPHA。
            //
            // 老代码走的是 actions.getScrollAlpha()，但这个方法在
            // OverviewActionsView 里根本不存在 —— 全 dex 只有 ClearAllButton 有个
            // float 字段叫 mScrollAlpha。也就是说那条 callMethod 每帧都在抛
            // NoSuchMethodError 被 catch 吞掉，alpha 从来没被同步过。
            // 真正能写的是 mMultiValueAlpha.mMyProperties[INDEX_CONTENT_ALPHA]。
            setActionsContentAlpha(actions, target);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: sync actions alpha: " + t);
        }
    }

    /** {@code OverviewActionsView.HIDDEN_FOCUSED_SCROLL} 的运行时取值（反射读，不猜位）。 */
    private static volatile int sHiddenFocusedScroll = -1;

    /** 动作栏诊断日志只打一次。 */
    private static volatile boolean sActionsDiagDone;

    /**
     * 把 {@code HIDDEN_FOCUSED_SCROLL} 这一位从 {@code mHiddenFlags} 里摘掉，
     * 让 HIDDEN_FLAGS_ALPHA 回到 1。
     *
     * <p>不调 {@code updateHiddenFlags(flag, false)}：那又要处理
     * {@code (IZ)V} 的装箱陷阱。这里直接改字段 + 通知一次 alpha 属性，
     * 而且只在「位还开着」时才动手，避免每帧重复写。
     */
    private static void clearHiddenFocusedScroll(Object actions) {
        try {
            Class<?> cls = actions.getClass();
            int flag = hiddenFocusedScrollFlag(cls);
            if (flag <= 0) {
                return;   // 常量读不到，宁可不改
            }
            Object raw = SafeHook.field(actions, "mHiddenFlags");
            if (!(raw instanceof Integer)) {
                return;
            }
            int hidden = (Integer) raw;
            if ((hidden & flag) == 0) {
                return;   // 本来就没开，什么都不用做
            }
            XposedHelpers.setIntField(actions, "mHiddenFlags", hidden & ~flag);
            // mHiddenFlags 归零 → HIDDEN_FLAGS_ALPHA 该是 1
            setAlphaIndex(actions, "INDEX_HIDDEN_FLAGS_ALPHA",
                    (hidden & ~flag) == 0 ? 1f : 0f);
        } catch (Throwable t) {
            SafeHook.log("clear hidden focused scroll: " + t);
        }
    }

    /**
     * 取 {@code HIDDEN_FOCUSED_SCROLL} 的位值，读不到返回 0。
     *
     * <p>返回值必须 &gt; 0 才能拿去做 {@code &}/{@code ~} 运算：
     * 读失败如果是 -1，{@code flags & ~(-1)} 等于 0，会把
     * {@code mHiddenFlags} 里所有位一起清掉，动作栏就变成「永远显示」，
     * 连「没有任务」和「分屏选择中」该隐藏的时候都藏着不走了。
     */
    private static int hiddenFocusedScrollFlag(Class<?> cls) {
        int flag = sHiddenFocusedScroll;
        if (flag > 0) {
            return flag;
        }
        flag = staticIntField(cls, "HIDDEN_FOCUSED_SCROLL");
        if (flag <= 0) {
            // R8 有可能把这个 public static final int 内联掉，反射读不到。
            // AOSP Launcher3 的定义是 1 << 4，这套 ROM 的字段顺序一致，兜底用它。
            flag = 1 << 4;
        }
        sHiddenFocusedScroll = flag;
        return flag;
    }

    /**
     * 读 {@code public static final int} 常量。
     *
     * <p>Xposed stub 里没有 {@code getStaticIntField}，只有
     * {@code getStaticObjectField} —— 它返回装箱的 Integer，自己拆。
     * 读不到返回 -1，调用方据此跳过（宁可不改，也不要瞎改）。
     */
    private static int staticIntField(Class<?> cls, String name) {
        try {
            Object v = XposedHelpers.getStaticObjectField(cls, name);
            if (v instanceof Number) {
                return ((Number) v).intValue();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /**
     * 当前是不是还在多任务里。
     *
     * <p>以 {@code RecentsView.mOverviewStateEnabled} 为准（原生
     * {@code animateActionsViewOut} 判的就是这个字段），钩子里缓存的
     * {@link #sInOverview} 只做兜底 —— 万一某条手势路径没走到
     * {@code setOverviewStateEnabled}，这里也能纠正回来。
     */
    private static boolean inOverview(Object recents) {
        Object f = SafeHook.field(recents, "mOverviewStateEnabled");
        if (f instanceof Boolean) {
            sInOverview = (Boolean) f;
        }
        return sInOverview;
    }

    /** 把我们自建的那排按钮收起来（只动自己的行，不碰原生动作栏的可见性）。 */
    private static void hideCustomActions(Object recents) {
        try {
            Object av = SafeHook.field(recents, "mActionsView");
            if (!(av instanceof ViewGroup)) {
                return;
            }
            View row = ((ViewGroup) av).findViewWithTag(TAG_ACTIONS);
            if (row != null && row.getVisibility() != View.GONE) {
                row.setVisibility(View.GONE);
            }
        } catch (Throwable t) {
            SafeHook.log("hide custom actions: " + t);
        }
    }

    /**
     * 把动作栏这个 View 拉回 VISIBLE，并确保我们自建的那排按钮也在。
     *
     * <p>这套 ROM 的 {@code updateActionsView()} 会在大卡滚到位时把整个
     * {@code OverviewActionsView} 设成 GONE（不是 alpha=0，是真的 GONE），
     * 我们的 {@code row} 是它的子 View，跟着一起消失。
     *
     * <p>只在「大卡整张可见」时调用，所以不会出现「没任务时动作栏乱闪」。
     * 每次都会顺手确认 {@code row} 还在 —— 原生 {@code onFinishInflate}
     * 重建视图树时子 View 会被清掉。
     */
    private static void ensureActionsVisible(Object actions) {
        if (!(actions instanceof View)) {
            return;
        }
        if (!sInOverview) {
            return;   // 不在多任务里就别点亮，否则按钮会浮在桌面上
        }
        try {
            View av = (View) actions;
            if (!sActionsDiagDone) {
                sActionsDiagDone = true;
                Object mva = SafeHook.field(av, "mMultiValueAlpha");
                Object hidden = SafeHook.field(av, "mHiddenFlags");
                XposedBridge.log("SettingsEnhance: actions diag vis=" + av.getVisibility()
                        + " alpha=" + av.getAlpha()
                        + " w=" + av.getWidth() + " h=" + av.getHeight()
                        + " x=" + av.getLeft() + " y=" + av.getTop()
                        + " hidden=" + hidden
                        + " childCount=" + ((android.view.ViewGroup) av).getChildCount()
                        + " mva=" + mva);
            }
            if (av.getVisibility() != View.VISIBLE) {
                av.setVisibility(View.VISIBLE);
                if (gridDebug(av.getContext())) {
                    XposedBridge.log("SettingsEnhance: actions view restored to VISIBLE");
                }
            }
            if (av.getAlpha() < 1f) {
                av.setAlpha(1f);
            }
            // 自建那排按钮：不在了就补建，被我们收起来过就拉回来。
            // （离开多任务时 hideCustomActions 会把它设成 GONE，回来必须能恢复）
            if (av instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) av;
                View row = group.findViewWithTag(TAG_ACTIONS);
                if (row == null && av.getWidth() > 0) {
                    buildActionsBar(av);
                    row = group.findViewWithTag(TAG_ACTIONS);
                }
                if (row != null && row.getVisibility() != View.VISIBLE) {
                    row.setVisibility(View.VISIBLE);
                }
            }
        } catch (Throwable t) {
            SafeHook.log("ensure actions visible: " + t);
        }
    }

    /** 写 {@code mMultiValueAlpha.mMyProperties[INDEX_CONTENT_ALPHA]}。 */
    private static void setActionsContentAlpha(Object actions, float value) {
        setAlphaIndex(actions, "INDEX_CONTENT_ALPHA", value);
    }

    /**
     * 按 {@code OverviewActionsView} 里的静态下标写对应的 AlphaProperty。
     *
     * <p>三个坑都在这里：
     * <ol>
     *   <li>{@code MultiValueAlpha} 没有 {@code getProperty(int)}，只有
     *       {@code mMyProperties[]} 数组，得自己按下标取。</li>
     *   <li>{@code AlphaProperty.setValue(F)V} 是原始 float 参数，
     *       {@code XposedHelpers.callMethod} 传 Float 会按 {@code Float.class} 找方法
     *       直接抛 NoSuchMethodError —— 必须 {@code findMethodExact(..., float.class)}。</li>
     *   <li>值没变就别写，否则每帧都触发一次 invalidate。</li>
     * </ol>
     */
    private static void setAlphaIndex(Object actions, String indexField, float value) {
        try {
            Object mva = SafeHook.field(actions, "mMultiValueAlpha");
            if (mva == null) {
                return;
            }
            Object raw = SafeHook.field(mva, "mMyProperties");
            if (!(raw instanceof Object[])) {
                return;
            }
            Object[] props = (Object[]) raw;
            int index = staticIntField(actions.getClass(), indexField);
            if (index < 0 || index >= props.length || props[index] == null) {
                return;
            }
            Object prop = props[index];
            java.lang.reflect.Method get = prop.getClass().getMethod("getValue");
            Object cur = get.invoke(prop);
            if (cur instanceof Float && Math.abs((Float) cur - value) < 0.01f) {
                return;
            }
            java.lang.reflect.Method set = prop.getClass().getMethod("setValue", float.class);
            set.invoke(prop, value);
        } catch (Throwable t) {
            SafeHook.log("set alpha " + indexField + ": " + t);
        }
    }

    /**
     * 拦截 {@code OverviewActionsView.updateHiddenFlags(int, boolean)}，
     * 永远不因为「滚动过」而隐藏动作栏。
     *
     * <p>只在 {@code syncActionsAlpha} 里清位不够：原生 {@code updateActionsView()}
     * 会在每次滚动/布局后重新把 {@code HIDDEN_FOCUSED_SCROLL} 打开，
     * 时序上经常排在模块之后。在入口拦掉才是唯一稳的做法。
     *
     * <p>位值运行时反射读 {@code HIDDEN_FOCUSED_SCROLL}，不硬编码 ——
     * 这个 ROM 是作业帮改过的 Launcher3，位定义未必和 AOSP 一致。
     */
    private static void hookActionsHidden(ClassLoader cl) {
        // 这台设备的 launcher 是 MTK 的 com.android.launcher3，但 OverviewActionsView
        // 通常随 quickstep 库一起打包，类名未必和 AOSP Trebuchet 一致。逐个试。
        String[] candidates = {
                "com.android.quickstep.views.OverviewActionsView",
                "com.android.launcher3.views.OverviewActionsView",
                "com.android.launcher3.uioverrides.OverviewActionsView",
        };
        Class<?> found = null;
        for (String name : candidates) {
            try {
                found = XposedHelpers.findClass(name, cl);
                if (found != null) {
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (found == null) {
            XposedBridge.log("SettingsEnhance: OverviewActionsView not found");
            return;
        }
        final Class<?> cls = found;
        try {
            XposedHelpers.findAndHookMethod(cls, "updateHiddenFlags",
                    int.class, boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                int flag = hiddenFocusedScrollFlag(cls);
                                if (flag <= 0) {
                                    return;
                                }
                                int flags = (Integer) param.args[0];
                                if ((flags & flag) != 0) {
                                    // 只剩这一位就变成 0，原方法就成了空操作
                                    param.args[0] = flags & ~flag;
                                }
                            } catch (Throwable t) {
                                SafeHook.log("actions hidden: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: actions hidden flag stripped on " + cls.getName());
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: actions hidden hook failed: " + t);
        }
    }

    /**
     * 把「最后一次打开的那个应用」标成 focused，让它渲染成大卡。
     *
     * <p>作业帮这版只有 {@code showCurrentTask()} 里会调 {@code setFocusedTask()}，
     * 而且还得 {@code isTablet && ENABLE_OVERVIEW_GRID.get()} 同时成立：
     * <pre>
     * if (mActivity.getDeviceProfile().isTablet &amp;&amp; FeatureFlags.ENABLE_OVERVIEW_GRID.get()) {
     *     setFocusedTask(i2);
     * }
     * </pre>
     * 问题是按键/手势进多任务不一定走 {@code showCurrentTask()}（那是手势动画那条路），
     * 走 {@code applyLoadPlan()} 时 {@code mFocusedTaskId} 一直是 -1，
     * 结果所有卡片都是小卡，根本没有「大窗口」。
     *
     * <p>所以进多任务时补一刀：拿 {@code getRunningTaskId()} 喂给 {@code setFocusedTask()}，
     * 再请求一次布局。任务视图还没绑上也没关系——{@code getFocusedTaskView()}
     * 是按 taskId 找的，绑上之后自然就命中。
     */
    /**
     * 钩 {@code RecentsView.getFocusedTaskView()}，原方法返回 null 时兜底给一张卡。
     *
     * <p><b>为什么必须钩这里。</b>它的实现只有一行：
     * <pre>return getTaskView(mFocusedTaskId);</pre>
     * 而 {@code mFocusedTaskId} 是个易失字段——{@code reset()} 会把它写回 -1，
     * {@code createTaskDismissAnimation()} 也会改它。模块在 {@code onLayout} 里
     * {@code setFocusedTask(13)} 设上去，下一次布局前就被 {@code reset()} 清掉，
     * 于是 {@code getFocusedTaskView()} 永远返回 null，8 张卡全是 485 的小卡，
     * 一张大卡都没有。
     *
     * <p>直接改这个方法的返回值，就绕开了「字段被谁清掉」这整条链：
     * 不管 {@code mFocusedTaskId} 是什么值，调用方拿到的都是网格里最后一张卡
     * ——也就是「最近打开的那个应用」，正好是该当大窗口的那一张。
     *
     * <p>只在原方法返回 null 时兜底，原生有值时一律不碰，
     * 所以「划掉大卡后下一张顶替」这类原生流程不受影响。
     */
    private static void hookFocusedTaskView(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "getFocusedTaskView",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                // 竖屏是「全小卡」，没有大卡：直接回答 null
                                if (param.thisObject instanceof View) {
                                    Context c = ((View) param.thisObject).getContext();
                                    if (c != null && gridActive(c) && !isLandscape(c)) {
                                        SafeHook.setResult(param, null);
                                        return;
                                    }
                                }
                                if (param.getResult() != null) {
                                    // 原生有值也未必对（mFocusedTaskId 易失、可能停在旧任务上）。
                                    // 只要我们已经定了「谁该是大卡」，就以我们为准，
                                    // 否则 getFocusedTaskView 和 isFocusedTask 会各说各话，
                                    // 屏幕上出现两个大卡。
                                    int target = sFocusTargetId;
                                    if (target != -1) {
                                        Object mine = XposedHelpers.callMethod(
                                                param.thisObject, "getTaskView", target);
                                        if (mine != null) {
                                            SafeHook.setResult(param, mine);
                                        }
                                    }
                                    return;
                                }
                                Object rv = param.thisObject;
                                if (!(rv instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) rv).getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                int count = (Integer) XposedHelpers.callMethod(rv, "getTaskViewCount");
                                if (count <= 0) {
                                    return;
                                }
                                // 进场时 focusRunningTask() 已经认定过「谁该是大卡」，
                                // 这里直接用，绝不再问系统。
                                //
                                // getFocusedTaskView() 在进场动画期间每帧会被问好几次，
                                // 每次走一遍跨进程 getTasks() 就把 UI 线程钉死了
                                // —— 实测 19 帧全部 janky、90 分位 350ms。
                                int known = sFocusTargetId;
                                if (known != -1) {
                                    Object t = XposedHelpers.callMethod(rv, "getTaskView", known);
                                    if (t != null) {
                                        SafeHook.setResult(param, t);
                                        return;
                                    }
                                }
                                // 先问系统「刚才用的是哪个应用」——runningTaskId 只在
                                // 从多任务点开时才更新，从桌面连开两个应用会指错
                                int appId = recentAppTaskId();
                                if (appId != -1) {
                                    Object t = XposedHelpers.callMethod(rv, "getTaskView", appId);
                                    if (t != null) {
                                        sFocusTargetId = appId;
                                        SafeHook.setResult(param, t);
                                        return;
                                    }
                                }
                                // 再看 running task 在不在列表里
                                int runningId = (Integer) XposedHelpers.callMethod(rv, "getRunningTaskId");
                                if (runningId != -1) {
                                    Object t = XposedHelpers.callMethod(rv, "getTaskView", runningId);
                                    if (t != null) {
                                        sFocusTargetId = runningId;
                                        SafeHook.setResult(param, t);
                                        return;
                                    }
                                }
                                // 退而取最后一张：网格里最右边那张是最近打开的
                                Object last = XposedHelpers.callMethod(rv, "getTaskViewAt", count - 1);
                                if (last != null) {
                                    sFocusTargetId = taskIdOf(last);
                                    SafeHook.setResult(param, last);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: focused task fallback: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: focused task fallback hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: focused task fallback failed: " + t);
        }
    }

    /**
     * 钩住 {@code RecentsView.setGridProgress(float)}，把它收到的任何进度都当成 1。
     *
     * <p><b>这是「大卡出现在中间而不是最右」的根因。</b>
     *
     * <p>实测进场时序（开了调试日志）：
     * <pre>
     * 第 1 帧  prog=0.0  x=3637  #7{focus=true, w=1079, tx=0}      ← 大卡 tx=0，在中间偏左
     * 第 2 帧  prog=1.0  x=4761  #7{tx=4834}                       ← tx 涨上来才归位
     * </pre>
     *
     * <p>模块在 {@code setOverviewStateEnabled} 里调过一次 {@code setGridProgress(1f)}，
     * 但那只是「顶了一次」——原生随后的展开动画会从 0 开始驱动
     * {@code setGridProgress(0 → 1)}，把 {@code translationX} 从 4834 拉回 0 再慢慢涨。
     * 所以即使我在进场时把进度设成 1，动画一跑又回到 0，卡片还是从中间出现。
     *
     * <p>这里直接改参数：动画每推一帧，进来的是 0.3 / 0.6 / 0.9，
     * 出去的全是 1.0。{@code mGridProgress} 恒为 1，每张卡的 {@code getGridTrans()}
     * 算出来的就是最终位置，第一次布局就站在最右边。
     *
     * <p>副作用：进场那 300ms 的展开动画被跳过。这套 ROM 上这个动画本来就是坏的
     * （进度会停在 0 不走），跳过它反而不会出现「卡片先在中间晃一下再归位」。
     *
     * <p>只在 {@code losAlign} 打开时生效；关掉就是原生动画。
     */
    private static void hookGridProgress(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "setGridProgress",
                    float.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) param.thisObject).getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                param.args[0] = 1f;
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: grid progress pin: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: grid progress pinned");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: grid progress pin failed: " + t);
        }
    }

    /**
     * 跟随原生 {@code RecentsView.setFocusedTask(int)}，把 {@link #sFocusTargetId} 同步过去。
     *
     * <p><b>为什么必须有。</b>{@code hookIsFocusedTask} 是「原生说 false 时我说 true」，
     * 它靠 {@code sFocusTargetId} 这个模块私有字段记「谁该是大卡」。
     * 但原生自己也会改聚焦：用户在多任务里点某张小卡、滑动让某张成为焦点、
     * 或者进多任务时原生 {@code setFocusedTask(最后一张)} —— 这些时候
     * 原生的 {@code mFocusedTaskId} 变了，模块的 {@code sFocusTargetId} 还停在旧值。
     *
     * <p>结果就是<b>两张卡同时被判成大卡</b>：原生说是的那张（返回 true 直接放行）
     * 加上模块记的那张（原生说 false 被改成 true）。表现是两张卡并排都撑成 1079 宽，
     * 网格被撑爆、滚动范围算错、右边那张被切掉半个。
     *
     * <p>所以只要原生真的改了聚焦目标，模块就跟着改；原生写 -1（reset）时不跟，
     * 因为那正是「需要模块自己记」的场景 —— {@code reset()} 每帧都清，跟了等于没记。
     */
    private static void hookSetFocusedTask(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "setFocusedTask",
                    int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object rv = param.thisObject;
                                if (!(rv instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) rv).getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                int id = (Integer) param.args[0];
                                if (id == -1) {
                                    return;   // reset() 的清零不跟，那是模块自己要接管的场景
                                }
                                if (id != sFocusTargetId) {
                                    sFocusTargetId = id;
                                }
                            } catch (Throwable t) {
                                SafeHook.log("set focused sync: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: focused target synced");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: focused target sync failed: " + t);
        }
    }

    /**
     * 钩 {@code TaskView.isFocusedTask()}，按模块自己记的 {@link #sFocusTargetId} 回答。
     *
     * <p><b>这是「划掉大卡后顶替的小窗不放大」的最终解法。</b>
     *
     * <p>{@code TaskView.updateTaskSize()} 里第一件事就是问
     * {@code isFocusedTask()}：true 用大卡尺寸，false 用 485 的小卡尺寸。
     * 而原生那个判断最终落到 {@code RecentsView.mFocusedTaskId} 上 ——
     * 那个字段被 {@code reset()} 清掉、{@code setFocusedTask()} 又存不住
     * （实测 set 50 之后读回来是 47）。
     *
     * <p>与其跟这个字段缠斗，不如直接在最终出口上回答：
     * 「这张卡就是 {@link #sFocusTargetId} 那张」→ 返回 true。
     * 这样不管原生在哪个时机重算尺寸、重算几次，算出来的都是大卡尺寸。
     *
     * <p>只在 {@code sFocusTargetId} 有效时才插手；没定过就完全交回原生。
     */
    private static void hookIsFocusedTask(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_TASK_VIEW, cl, "isFocusedTask",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                // 竖屏是「全小卡」：谁都不许当大卡
                                if (param.thisObject instanceof View) {
                                    Context c = ((View) param.thisObject).getContext();
                                    if (c != null && gridActive(c) && !isLandscape(c)) {
                                        SafeHook.setResult(param, Boolean.FALSE);
                                        return;
                                    }
                                }
                                // 有明确目标就以我们为准 —— 既能把目标说成 true，
                                // 也能把**别人**说成 false。
                                // 只加 true 不否 false 的话，原生那边还认着一张旧的大卡，
                                // 于是同时出现两个大卡。
                                int target = sFocusTargetId;
                                if (target == -1 || !(param.thisObject instanceof View)) {
                                    return;
                                }
                                View v = (View) param.thisObject;
                                Context ctx = v.getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                SafeHook.setResult(param, taskIdOf(param.thisObject) == target);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: is focused task: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: focused size pinned");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: focused size pin failed: " + t);
        }
    }

    /**
     * 划掉卡片之后，把「下一张」扶正成大卡。
     *
     * <p><b>为什么必须有这一步。</b>反汇编确认 {@code RecentsView.mFocusedTaskId}
     * 全 dex 只有三处写入：{@code <init>}、{@code reset()}（写 -1）、
     * {@code setFocusedTask(int)}。而划卡整条链路——
     * {@code $15.onEnd} → {@code resetTaskVisuals()} → {@code removeViewInLayout()}
     * → {@code snapToPageImmediately()} → {@code updateGridProperties()}
     * → {@code onDismissAnimationEnds()}——<b>全程只读不写</b>。
     *
     * <p>所以划掉 focused 那张之后，{@code mFocusedTaskId} 仍然指着已删除的任务 id：
     * {@code getFocusedTaskView()} 返回 null，所有卡 {@code isFocusedTask()} 都是 false，
     * 于是全部退回小卡 —— 就是「顶替的小窗口没有放大成大卡」。
     * AOSP 里这一步本该由 dismiss 收尾做，这个 ROM 把它删了。
     *
     * <p>钩 {@code onDismissAnimationEnds()}：它在划卡链路的最末尾，
     * 本 ROM 的基类实现是空方法（{@code return-void}），
     * {@code LauncherRecentsView} 覆写并先调 {@code super}，所以钩基类就能命中。
     */
    private static void hookDismissEnd(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "onDismissAnimationEnds",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                final Object rv = param.thisObject;
                                if (!(rv instanceof View)) {
                                    return;
                                }
                                final View view = (View) rv;
                                Context ctx = view.getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                // 改视图树要排到下一帧：这里还在划卡动画的收尾调用栈里
                                view.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            refocusAfterDismiss(rv, view);
                                        } catch (Throwable t) {
                                            SafeHook.log("runnable failed: " + t);
                                        }
                                    }
                                });
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: dismiss end: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: dismiss refocus hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: dismiss refocus hook failed: " + t);
        }
    }

    /**
     * 重新挑一张卡当大卡。本身就是幂等的：focused 还指着活着的卡就什么都不做。
     *
     * <p>不用时间窗去重：「全部清除」会连发几次回调，但那时 {@code count} 已经到 0，
     * 上面直接返回；用户连续快划时反而需要每次都重新聚焦，
     * 加了时间窗会把第 2、3 次吞掉。靠「目标卡是否还活着」判断就够。
     */
    private static void refocusAfterDismiss(Object rv, View view) {
        try {
            int count = (Integer) XposedHelpers.callMethod(rv, "getTaskViewCount");
            if (count <= 0) {
                // 全清空了，原生 startHome() 已经处理
                return;
            }
            int focusedId = focusedTaskIdOf(rv);
            Object alive = focusedId == -1 ? null
                    : XposedHelpers.callMethod(rv, "getTaskView", focusedId);
            if (alive != null) {
                // focused 还指着一张活着的卡，不用重挑；
                // 如果它尺寸没跟上，交给 onLayout 里的 selfHealFocusedSize
                return;
            }
            // 顶替者：网格里最后一张（最靠右 = 最近打开的那个）
            Object next = XposedHelpers.callMethod(rv, "getTaskViewAt", count - 1);
            if (next == null) {
                return;
            }
            int id = taskIdOf(next);
            if (id == -1) {
                return;
            }
            // 先改「谁是大卡」这个判断，再调 updateTaskSize ——
            // 顺序反了的话，updateTaskSize 还会按旧的 sFocusTargetId 算成小卡。
            sFocusTargetId = id;
            callSetFocusedTask(rv, id);
            // 立刻把这一张的尺寸重算掉。
            //
            // 不能只 requestLayout 等下一帧：实测下一帧的 selfHealFocusedSize 里
            // 上一次 heal 刚跑过（同一帧内），会被防重入挡掉，
            // 结果卡片一直是 485 的小卡 —— 就是「顶替的小窗口没放大」。
            // 这里已经明确知道该大的是哪一张，直接调它的 updateTaskSize()。
            try {
                XposedHelpers.callMethod(next, "updateTaskSize");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: refocus resize: " + t);
            }
            try {
                Object nowFocused = XposedHelpers.callMethod(rv, "getFocusedTaskView");
                XposedBridge.log("SettingsEnhance: refocus check id=" + id
                        + " stored=" + focusedTaskIdOf(rv)
                        + " focusedIsTarget=" + (nowFocused == next)
                        + " w=" + ((View) next).getWidth());
            } catch (Throwable ignored) {
            }
            try {
                XposedHelpers.callMethod(rv, "updateGridProperties");
            } catch (Throwable ignored) {
            }
            // 重新对齐：新大卡的位置和旧的不一样
            sAlignToFocused = true;
            sAlignTries = 0;
            view.requestLayout();
            // 延时再自愈几次。
            //
            // 实测：这里 updateTaskSize() 当场把卡放大到 1079 了，但紧接着原生
            // 又会跑一次布局 —— 那一刻 {@code mFocusedTaskId} 还是 -1
            // （setFocusedTask 写进去之后被 reset() 清掉了），
            // 如果正好撞上「子 View 已移除、还没加回来」的窗口，
            // getFocusedTaskView() 拿到 null，卡片就被缩回 485。
            //
            // 所以隔几拍再补。selfHealFocusedSize 内部有收敛判断
            // （已经有真大卡就直接返回），补几次不会有害。
            for (long delay : new long[]{80L, 200L, 450L}) {
                view.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            selfHealFocusedSize(rv);
                        } catch (Throwable t) {
                            SafeHook.log("runnable failed: " + t);
                        }
                    }
                }, delay);
            }
            XposedBridge.log("SettingsEnhance: dismiss refocus -> " + id
                    + " (remaining=" + count + ")");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: dismiss refocus: " + t);
        }
    }

    /**
     * 取「刚刚用过的那个应用」的 taskId。
     *
     * <p><b>为什么不能只用 {@code RecentsView.getRunningTaskId()}。</b>那个字段只在
     * 「从多任务里点开某个任务」时才更新；从桌面直接打开应用 A、再打开应用 B，
     * 它仍然停在上一次的值上，于是进多任务时大卡给的是 A —— 就是
     * 「大卡不是刚刚打开的应用」。
     *
     * <p>桌面进程跑在 {@code android.uid.system} 下、持有
     * {@code MANAGE_ACTIVITY_TASKS}（实测 granted=true），所以能直接问
     * {@code ActivityTaskManager.getTasks()} 要任务栈。列表按最近使用排序，
     * 跳过 type=home 的桌面自己，第一条就是刚才那个应用。
     */
    // ---- 「刚才用的是哪个应用」的会话缓存 ----
    //
    // 这个方法原来每次调用都要做三件重活：
    //   1. Class.forName + 遍历 ActivityTaskManager 的 100 多个方法找 getTasks
    //   2. 一次跨进程 binder 调用 getTasks()，系统要遍历所有 task 再 Parcel 回来
    //   3. 每个 task 反射两次 getObjectField + 一次 callMethod
    //
    // 而它被 getFocusedTaskView() 的钩子调用，那个方法在进场动画期间
    // **每帧会被问好几次**。实测进多任务 19 帧全部 janky、UI 线程 19 次超时、
    // 90 分位 350ms —— 就是这么来的。
    //
    // 正确做法：一次多任务会话内只问系统一次。进场时作废缓存，
    // 于是每次进多任务拿到的都是「最新的那个应用」，但整个过程只付一次 IPC。
    private static volatile boolean sRecentAppValid;
    private static volatile int sRecentAppCached = -1;

    /** ActivityTaskManager 的服务代理与 getTasks 方法，只解析一次。 */
    private static volatile Object sAtmService;
    private static volatile java.lang.reflect.Method sAtmGetTasks;
    private static volatile boolean sAtmWithDisplay;

    /** 进多任务时作废缓存 —— 保证下一次问系统拿到的是最新的那个应用。 */
    private static void invalidateRecentAppCache() {
        sRecentAppValid = false;
    }

    private static int recentAppTaskId() {
        if (sRecentAppValid) {
            return sRecentAppCached;
        }
        int id = queryRecentAppTaskId();
        sRecentAppCached = id;
        sRecentAppValid = true;
        return id;
    }

    private static int queryRecentAppTaskId() {
        try {
            Object atm = sAtmService;
            java.lang.reflect.Method getTasks = sAtmGetTasks;
            if (atm == null || getTasks == null) {
                Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
                atm = XposedHelpers.callStaticMethod(atmClass, "getService");
                if (atm == null) {
                    return -1;
                }
                java.lang.reflect.Method found = null;
                boolean withDisplay = false;
                for (java.lang.reflect.Method cand : atm.getClass().getMethods()) {
                    if (!"getTasks".equals(cand.getName())) {
                        continue;
                    }
                    Class<?>[] p = cand.getParameterTypes();
                    if (p.length == 3 && p[0] == int.class) {
                        found = cand;
                        withDisplay = false;
                    } else if (p.length == 4 && p[0] == int.class) {
                        found = cand;
                        withDisplay = true;
                    }
                }
                if (found == null) {
                    return -1;
                }
                sAtmService = atm;
                sAtmGetTasks = found;
                sAtmWithDisplay = withDisplay;
                getTasks = found;
            }
            Object raw = sAtmWithDisplay
                    ? getTasks.invoke(atm, 64, false, false, 0)
                    : getTasks.invoke(atm, 64, false, false);
            if (!(raw instanceof java.util.List)) {
                return -1;
            }
            for (Object task : (java.util.List<?>) raw) {
                Object cfg = XposedHelpers.getObjectField(task, "configuration");
                if (cfg != null) {
                    Object winCfg = XposedHelpers.getObjectField(cfg, "windowConfiguration");
                    if (winCfg != null) {
                        Object type = XposedHelpers.callMethod(winCfg, "getActivityType");
                        if (type instanceof Integer && (Integer) type == 2) {
                            continue;   // ACTIVITY_TYPE_HOME：桌面自己，跳过
                        }
                    }
                }
                return XposedHelpers.getIntField(task, "taskId");
            }
        } catch (Throwable t) {
            SafeHook.log("recent app task: " + t);
        }
        return -1;
    }

    private static void focusRunningTask(Object recents) {
        try {
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            if (count <= 0) {
                return;
            }
            // 先问系统「刚才用的是哪个应用」；runningTaskId 只在从多任务点开时才更新
            int appId = recentAppTaskId();
            Object target = appId == -1 ? null
                    : XposedHelpers.callMethod(recents, "getTaskView", appId);
            if (target == null) {
                int runningId = (Integer) XposedHelpers.callMethod(recents, "getRunningTaskId");
                // runningTaskId 不一定在列表里：从桌面按「最近任务」时，running task 是
                // 桌面自己，getTaskView() 查不到，于是所有卡都退回小卡尺寸
                // ——「只开了一个应用，它却显示成小窗口」就是这么来的。
                target = runningId == -1 ? null
                        : XposedHelpers.callMethod(recents, "getTaskView", runningId);
            }
            if (target == null) {
                // 退而取最后一张卡：网格里最右边那张才是「最后打开的那个」。
                target = XposedHelpers.callMethod(recents, "getTaskViewAt", count - 1);
            }
            if (target == null) {
                return;
            }
            int id = taskIdOf(target);
            if (id == -1) {
                return;
            }
            int focused = focusedTaskIdOf(recents);
            if (focused == id) {
                return;
            }
            // 记下「该当大卡的是谁」，hookIsFocusedTask 会照这个回答
            sFocusTargetId = id;
            // setFocusedTask 的签名是 (I)V —— 原始类型 int，跟 setGridProgress 一样的坑：
            // callMethod 传 int 会装箱成 Integer，按 Integer.class 匹配不到 int.class，
            // 抛 NoSuchMethodError 后被这里的 catch 吞掉，于是日志打了「focused task -> 12」
            // 但聚焦其实一次都没设成功。必须显式传 int.class。
            callSetFocusedTask(recents, id);
            // 只 requestLayout 不够：卡片尺寸是在 updateTaskSize() 里按 isFocusedTask()
            // 一次性算好的。那两个方法都是 private（而且被 R8 改过名，callMethod 会
            // NoSuchMethodError），所以这里补一次 public 的 updateGridProperties()，
            // 再 requestLayout 让下一次 onLayout 重走 updatePageOffsets()。
            try {
                XposedHelpers.callMethod(recents, "updateGridProperties");
            } catch (Throwable ignored) {
                // 这个方法不存在就算了，靠 requestLayout 也能收敛
            }
            ((View) recents).requestLayout();
            XposedBridge.log("SettingsEnhance: focused task -> " + id
                    + " (recentApp=" + appId + ")");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: focus running: " + t);
        }
    }

    /**
     * 读「当前聚焦的任务 id」。
     *
     * <p>A12 的 {@code RecentsView} 存的是 {@code int mFocusedTaskId}；
     * A14 改名成 {@code mFocusedTask}，而且类型是对象（TaskView / Task）不是 int。
     * 两个都试，读不到返回 -1 —— 绝不能因为字段改名把整条链路带崩。
     */
    private static int focusedTaskIdOf(Object recents) {
        if (recents == null) {
            return -1;
        }
        Object v = SafeHook.field(recents, "mFocusedTaskId");
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        Object t = SafeHook.field(recents, "mFocusedTask");
        if (t == null) {
            return -1;
        }
        int id = taskIdOf(t);   // t 是 TaskView
        if (id != -1) {
            return id;
        }
        try {                    // t 是 Task
            return XposedHelpers.getIntField(XposedHelpers.getObjectField(t, "key"), "id");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * 调 {@code RecentsView.setFocusedTask(int)}，按原始类型匹配。
     *
     * <p>签名是 {@code (I)V}。跟 {@link #callSetGridProgress} 同一个坑：装箱成
     * {@link Integer} 就匹配不到 {@code int.class}，抛 {@link NoSuchMethodError}。
     */
    private static boolean callSetFocusedTask(Object recents, int id) {
        if (recents == null) {
            return false;
        }
        try {
            java.lang.reflect.Method m =
                    recents.getClass().getDeclaredMethod("setFocusedTask", int.class);
            m.setAccessible(true);
            m.invoke(recents, id);
            return true;
        } catch (Throwable ignored) {
        }
        // A14 改名了的话按签名扫
        try {
            for (java.lang.reflect.Method m : recents.getClass().getDeclaredMethods()) {
                if (m.getParameterCount() != 1
                        || m.getParameterTypes()[0] != int.class
                        || m.getReturnType() != void.class) {
                    continue;
                }
                m.setAccessible(true);
                m.invoke(recents, id);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 调 {@code RecentsView.setGridProgress(float)}，按原始类型匹配。
     *
     * <p>这个方法的签名是 {@code (F)V}。用 {@code callMethod(recents, "setGridProgress", 1f)}
     * 会把 {@code 1f} 装箱成 {@link Float}，XposedHelpers 拿 {@code Float.class} 去
     * {@code findMethodBestMatch}，跟 {@code float.class} 不是同一个类型，直接抛
     * {@link NoSuchMethodError}。实测日志里就是这一行报错，兜底修复从上线起一次都没生效。
     *
     * <p>这里显式传 {@code float.class}；方法名被 R8 改过时按候选名再试一轮。
     *
     * @return 调成功返回 true
     */
    private static boolean callSetGridProgress(Object recents, float value) {
        if (recents == null) {
            return false;
        }
        try {
            java.lang.reflect.Method m =
                    recents.getClass().getDeclaredMethod("setGridProgress", float.class);
            m.setAccessible(true);
            m.invoke(recents, value);
            return true;
        } catch (Throwable ignored) {
        }
        // A14 的桌面如果把方法改名了，退一步按签名扫
        try {
            for (java.lang.reflect.Method m : recents.getClass().getDeclaredMethods()) {
                if (m.getParameterCount() != 1) {
                    continue;
                }
                if (m.getParameterTypes()[0] != float.class
                        || m.getReturnType() != void.class) {
                    continue;
                }
                m.setAccessible(true);
                m.invoke(recents, value);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 读 TaskView 里那个 {@code mTask.key.id}；TaskView 没暴露 getTaskId()。 */
    private static int taskIdOf(Object taskView) {        try {
            Object task = XposedHelpers.getObjectField(taskView, "mTask");
            if (task == null) {
                return -1;
            }
            Object key = XposedHelpers.getObjectField(task, "key");
            return XposedHelpers.getIntField(key, "id");
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 把卡在 0 的网格进度补到 1。
     *
     * <p>从分屏回到多任务时，原生没走完 {@code mGridProgress} 的动画，它停在 0。
     * 而每张卡的平移是 {@code getGridTrans(mGridTranslationX)}——里面乘了这个进度，
     * 进度 0 就意味着所有卡片的网格平移都是 0：大卡缩回左边和小卡叠在一起，
     * 屏幕上只剩零星一两张卡，背景是糊的桌面。
     *
     * <p>进多任务 300ms 后动画本该结束，这时进度还小于 {@link #GRID_PROGRESS_MIN}
     * 就认定卡住了，直接 {@code setGridProgress(1f)} 补上（它会立刻重算每张卡的平移）。
     * 正常进场时进度早就到 1，这里不会插手，动画不受影响。
     */
    private static void repairGridProgress(Object recents) {
        if (sRepairScheduled || !(recents instanceof View)) {
            return;
        }
        View view = (View) recents;
        if (!gridProgressLooksStuck(recents, view)) {
            return;
        }
        sRepairScheduled = true;
        // 不能用「下次 onLayout 再看一眼」：进场那几百毫秒里 onLayout 连着来几次，
        // 之后就彻底安静了，等不到第二次。这里直接挂一个延时任务自己复查。
        //
        // 用 getHandler() 而不是 view.postDelayed()：后者绑在 View 的 attach 状态上，
        // View 一旦 detach（多任务退出、Launcher 重建）Runnable 会被直接丢掉，
        // 于是「该修的一次都没修」。
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                sRepairScheduled = false;
                try {
                    if (!gridProgressLooksStuck(recents, view)) {
                        return;
                    }
                    // 先重算一遍网格平移（它会顺带用当前进度 0 再应用一次），
                    // 再把进度顶到 1 —— 顺序反过来的话，最后应用的还是 0。
                    try {
                        XposedHelpers.callMethod(recents, "updateGridProperties");
                    } catch (Throwable ignored) {
                    }
                    // setGridProgress 的签名是 (F)V —— 原始类型 float。
                    // callMethod(recents, "setGridProgress", 1f) 会把 1f 装箱成 Float，
                    // XposedHelpers 拿 Float.class 去 findMethodBestMatch 就找不到，
                    // 实测抛 NoSuchMethodError，兜底修复一次都没生效过。必须显式传 float.class。
                    callSetGridProgress(recents, 1f);
                    view.requestLayout();
                    // 进度补上之后大卡才算真正就位，这时滚动范围也才可信。
                    // 立刻再对齐一次，否则大卡会停在屏幕右边缘外面被切掉一截。
                    sAlignToFocused = true;
                    View probe = biggestTaskView(recents);
                    if (gridDebug(view.getContext())) {
                        XposedBridge.log("SettingsEnhance: grid progress repaired prog="
                                + gridProgressOf(recents) + " tx="
                                + (probe == null ? "?" : String.valueOf(probe.getTranslationX()))
                                + " scrollX=" + view.getScrollX());
                    }
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: repair grid progress: " + t);
                }
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        };
        android.os.Handler handler = view.getHandler();
        if (handler != null) {
            handler.postDelayed(task, STUCK_TIMEOUT_MS);
        } else {
            view.postDelayed(task, STUCK_TIMEOUT_MS);
        }
    }

    /** 网格进度是不是「疑似卡住」：在网格里、有卡片，但进度还是 0 或大卡跑到屏幕外。 */
    private static boolean gridProgressLooksStuck(Object recents, View view) {
        try {
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(recents, "showAsGrid"))) {
                return false;
            }
            // 这里原来有一句 `scrollX <= 0 → 返回 false`，是错的。
            // 网格模式下 contentScrollRange 常常是负值（实测 min=-3920 max=-2889），
            // 正常状态 scrollX 就是 -2889。那句话把「正常」判成了「不用修」，
            // 于是 prog=0 的真故障永远修不到 —— 表现就是进多任务后卡片全在屏幕外，
            // 要等一两秒动画自己跑完才回来。
            if ((Integer) XposedHelpers.callMethod(recents, "getTaskViewCount") <= 1) {
                return false;
            }
            // 只看 prog 不够：实测 prog 可能已经爬到 0.96（超过阈值），
            // 但 updatePageOffsets 没跑过，卡片整排被推到屏幕外面。这种也得算卡住。
            //
            // 判断方式用「大卡的绘制位置是否整张都在屏幕外」。
            //
            // 这里原来写的是 `Math.abs(tx) > view.getWidth()` —— 那是错的：
            // tx 是内容坐标系里的绝对平移，正常状态下大卡 tx 就是 4834，
            // 而视口只有 2176，4834 > 2176 永远成立。于是每次布局都判成「卡住」，
            // 修完状态没变又判一次，日志被 `grid progress repaired` 刷爆。
            View probe = biggestTaskView(recents);
            if (probe != null && probe.getWidth() > 0) {
                int drawX = probe.getLeft() + Math.round(probe.getTranslationX())
                        - view.getScrollX();
                int drawRight = drawX + probe.getWidth();
                if (drawRight <= 0 || drawX >= view.getWidth()) {
                    return true;   // 整张都在屏幕左/右外侧
                }
            }
            return gridProgressOf(recents) < GRID_PROGRESS_MIN;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把 {@link #sCardRatio} 刷新成当前网格小卡的真实宽高比。
     *
     * <p>{@code mLastComputedGridTaskSize} 是 {@code updateSizeAndPadding()} 里
     * {@code calculateGridTaskSize()} 算出来的，横屏下 485×357、竖屏下 357×485，
     * 拿它的 {@code w/h} 正好是公式要的那个数（两种朝向都对得上）。
     */
    private static void refreshCardRatio(Object recents) {
        try {
            Object size = XposedHelpers.getObjectField(recents, "mLastComputedGridTaskSize");
            if (!(size instanceof android.graphics.Rect)) {
                return;
            }
            android.graphics.Rect r = (android.graphics.Rect) size;
            if (r.width() > 0 && r.height() > 0) {
                sCardRatio = r.width() / (float) r.height();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 当前网格展开进度（0=全小卡，1=大卡+网格）。字段缺失按 1 处理。
     *
     * <p>必须用 {@link SafeHook#field} 走反射，不能 {@code XposedHelpers.getObjectField}：
     * {@code mGridProgress} 是基本类型 {@code float}，Xposed 那个重载在部分版本上
     * 会直接抛异常，被 catch 掉之后返回兜底值 1 —— 门禁就永远放行，
     * 实测表现为 clampScroll 在 prog=0 时照样乱夹。
     */
    private static float gridProgressOf(Object recents) {
        Object raw = SafeHook.field(recents, "mGridProgress");
        return raw instanceof Number ? ((Number) raw).floatValue() : 1f;
    }

    /**
     * 把 scrollX 夹回合法范围。
     *
     * <p>划掉一张卡之后内容变窄，{@code max} 会跟着变小，但 {@code scrollX}
     * 还停在旧值上——不夹回来的话右边会露出一大块空白，新的大卡也站不到该站的位置。
     * 夹完之后新大卡正好落在原来那张的位置上，就是「下一个窗口顶替」的效果。
     *
     * <p>但夹错了代价很大：实测出现过 {@code min=max=457} 而 {@code scrollX=2325}
     * 的退化范围（网格里混了竖屏卡，边界只按两张正常卡算），一夹就把整排卡片
     * 甩到屏幕外，只剩一张小卡卡在右边缘、背景全是糊的桌面——就是「分屏后异常」。
     * 所以先做三道体检，不合格就不碰：
     * <ol>
     *   <li>网格还没展开完（{@code mGridProgress < 0.95}）→ 边界是退化值，跳过；</li>
     *   <li>有任何一张卡的宽度不是标准尺寸 → 边界不可信，跳过；</li>
     *   <li>大卡本来就整张露在屏幕里 → 没有要修的东西，跳过。</li>
     * </ol>
     *
     * <p>第一条是实测补的：刚进多任务时 {@code prog=0}，四张卡全是 485 宽的小卡，
     * 而 {@code contentScrollRange} 返回 {@code -2296/-2296}（min=max）。
     * 拿这个去夹，scrollX 被拽到 -2296，下一帧重排后范围又变，两边互相拉扯——
     * 日志里的 {@code -721 → -1789 → -293 → -213} 就是这么来的。
     */
    private static void clampScroll(Object rv) {
        if (!(rv instanceof View)) {
            return;
        }
        try {
            View view = (View) rv;
            if (gridProgressOf(rv) < GRID_PROGRESS_MIN) {
                // 跟 alignToFocused 一样：进度不够就自己顶一次，别干等原生那个
                // 走不完的动画。顶不上去才放弃这一帧。
                try {
                    callSetGridProgress(rv, 1f);
                } catch (Throwable ignored) {
                    return;
                }
            }
            if (!allCardSizesNormal(rv)) {
                return;
            }
            if (focusedFullyVisible(rv, view)) {
                return;
            }
            int[] range = contentScrollRange(rv);
            if (range == null) {
                return;
            }
            // 退化区间（min == max）说明「卡片加起来刚好一屏」或者边界算不出来。
            // 这时候夹取等于把 scrollX 钉死在一个点上，用户滑一下就被拽回来——
            // 实测就是这个症状（cr=3171/3171，左滑完全没反应）。
            // 退化就交给 PagedView 自己的边界处理，我们别插手。
            if (range[0] >= range[1]) {
                return;
            }
            int x = view.getScrollX();
            int clamped = Math.min(Math.max(x, range[0]), range[1]);
            if (clamped == x) {
                sClampInWindow = 0;
                return;
            }
            // 振荡保护：见 sClampWindowStart 的注释。几何正常时这里永远进不来，
            // 只有「夹了又被重排拽回去」的病态状态才会连续命中。
            long now = android.os.SystemClock.uptimeMillis();
            if (now - sClampWindowStart > 1000L) {
                sClampWindowStart = now;
                sClampInWindow = 0;
            }
            if (++sClampInWindow > 6) {
                if (sClampInWindow == 7) {
                    XposedBridge.log("SettingsEnhance: clamp scroll oscillating at "
                            + clamped + ", stop to avoid main-thread spin");
                }
                return;
            }
            view.scrollTo(clamped, view.getScrollY());
            if (gridDebug(view.getContext())) {
                XposedBridge.log("SettingsEnhance: clamp scroll " + x + " -> " + clamped);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: clamp scroll: " + t);
        }
    }

    /** 所有可见卡片的宽度是不是都在标准尺寸上（大卡或小卡，±25%）。 */
    private static boolean allCardSizesNormal(Object recents) {
        int smallWidth = 0;
        try {
            Object size = XposedHelpers.getObjectField(recents, "mLastComputedGridTaskSize");
            if (size instanceof android.graphics.Rect) {
                smallWidth = ((android.graphics.Rect) size).width();
            }
        } catch (Throwable ignored) {
        }
        int count;
        try {
            count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
        } catch (Throwable t) {
            return false;
        }
        // 大卡宽度不能用 getFocusedTaskView() 取。
        // 实测 prog=0 的中间态里，mFocusedTaskId 指向的卡还是 485 的小卡，
        // 而真正被画成 1079 大卡的是另一张 —— 拿 485 当基准，1079 就成了
        // 「异常尺寸」，整个体检直接判 false，clampScroll 于是永远不敢夹，
        // 大卡一直躺在屏幕外，用户必须左滑才看得见。
        // 这里改成取「所有卡里最宽的那张」，谁被画成大卡就以谁为准。
        int bigWidth = 0;
        int visible = 0;
        for (int i = 0; i < count; i++) {
            Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
            if (!(tv instanceof View)) {
                continue;
            }
            View v = (View) tv;
            if (v.getVisibility() != View.VISIBLE) {
                continue;
            }
            int width = v.getWidth();
            if (width <= 0) {
                continue;
            }
            visible++;
            if (width > bigWidth) {
                bigWidth = width;
            }
        }
        if (visible == 0 || bigWidth <= 0 || smallWidth <= 0) {
            return false;   // 基准都拿不到，宁可不夹
        }
        for (int i = 0; i < count; i++) {
            Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
            if (!(tv instanceof View)) {
                continue;
            }
            View v = (View) tv;
            int width = v.getWidth();
            if (width <= 0 || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (!sizeLooksNormal(width, bigWidth, smallWidth)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 每帧检查一次「该大的那张卡是不是真的大了」，没大就补一次。
     *
     * <p><b>为什么需要这一步。</b>卡片是大是小完全由 {@code TaskView.updateTaskSize()}
     * 决定，而它只在 {@code bind()} 时被调一次（读 {@code isFocusedTask()}）。
     * 划掉大卡之后，新的 focused 卡是「已经在屏幕上的旧卡」，
     * 没有任何地方会再调它一次 {@code updateTaskSize()}，
     * 于是它永远停在 485 的小卡尺寸 —— 就是「顶替的小窗口没有放大成大卡」。
     *
     * <p>{@code updateGridProperties()} 帮不上忙：反汇编确认它只调
     * {@code isFocusedTask()} + {@code setGridTranslationX(...)}，不碰尺寸。
     *
     * <p>也不能反射 {@code RecentsView.updateTaskSize()}（private）：它读
     * {@code mLastComputedTaskSize}，{@code removeViewInLayout()} 之后这个值没刷新，
     * 算出来还是错的。所以直接调 {@code TaskView.updateTaskSize()}（public）。
     *
     * <p>收敛后就停：只有「最大那张卡的宽度还不到小卡宽的 1.25 倍」才动手。
     */
    private static void selfHealFocusedSize(Object recents) {
        if (!(recents instanceof View)) {
            return;
        }
        // 时间戳节流，不用 post 清标记：
        // 原来用 post 排一个「下一帧解锁」的任务，但 onLayout 常常在 post 之前就跑，
        // 那一帧会被防重入挡掉；而划卡之后恰恰就是这一帧需要补尺寸。
        // 一帧约 16ms，这里按 32ms 放行一次，够用也不会在单帧里反复触发。
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sHealStamp < 32L) {
            return;
        }
        try {
            View view = (View) recents;
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            if (count <= 0) {
                return;
            }
            int small = gridSmallWidth(recents);
            if (small <= 0) {
                return;   // 基准拿不到，不猜
            }
            View biggest = biggestTaskView(recents);
            // 开了「大卡对齐双小卡」时，已有大卡还不够 —— 高度也得对得上。
            // 大卡是 bind 时算的尺寸，那时 sTwoRowHeight 往往还没量出来（第一轮
            // 布局里全是小卡，量不到第二行），所以要等量到之后再补一次。
            //
            // 注意：这里**绝对不能**调 updateTaskSize()。那个方法会按原生公式
            // 重写 LayoutParams，把 applyBigCardSize 刚写进去的目标尺寸撤销，
            // 于是每 32ms 一次「改大 → 改回 → 改大」，永远收敛不了，看起来
            // 就是「没齐平」+ 多任务进场发卡。只请求布局，尺寸交给
            // applyBigCardSize 在下一轮处理。
            if (biggest != null && Config.bigCardTall && sTwoRowHeight > 0
                    && Math.abs(biggest.getHeight() - sTwoRowHeight) > 8) {
                ViewGroup.LayoutParams blp = biggest.getLayoutParams();
                boolean lpAlreadyRight = blp != null
                        && Math.abs(blp.height - sTwoRowHeight) <= 8;
                if (lpAlreadyRight) {
                    // LP 已经写对了、只是还没重新测量，催一次布局就够。
                    // LP 还不对时什么都不做，等 applyBigCardSize 写。
                    sHealStamp = now;
                    view.requestLayout();
                }
                return;
            }
            if (biggest == null) {
                return;
            }
            // 「有没有大卡」要按 LayoutParams 判，不能按 getWidth() 判。
            // applyBigCardSize 刚把 LP 写成大卡尺寸时，视图还没重新测量，
            // getWidth() 仍是小卡宽；按它判会误以为「没有大卡」，
            // 于是调 updateTaskSize() 把刚写好的 LP 撤销 —— 又是一次拉锯。
            ViewGroup.LayoutParams blp0 = biggest.getLayoutParams();
            boolean lpIsBig = blp0 != null && blp0.width >= small * 1.25f;            if (lpIsBig || biggest.getWidth() >= small * 1.25f) {
                // 尺寸已经由 applyBigCardSize 接管，这里只负责催布局，不再重算尺寸
                if (biggest.getWidth() < small * 1.25f) {
                    sHealStamp = now;
                    view.requestLayout();
                }
                return;
            }
            // 这一帧确实一张大卡都没有（LP 和实测都是小卡）：
            // 把每张卡都重算一次尺寸，isFocusedTask() 会自己挑出该大的那张。
            // 这一步不能省 —— 它是「该大的卡没长大」的唯一补救。
            // 长大之后 applyBigCardSize 会在下一轮把尺寸改成 3 倍宽 / 两行高。
            sHealStamp = now;
            boolean healed = false;
            for (int i = 0; i < count; i++) {
                Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
                if (!(tv instanceof View)) {
                    continue;
                }
                try {
                    XposedHelpers.callMethod(tv, "updateTaskSize");
                    healed = true;
                } catch (Throwable ignored) {
                }
            }
            if (healed) {
                view.requestLayout();
                if (gridDebug(view.getContext())) {
                    XposedBridge.log("SettingsEnhance: heal focused size (small=" + small
                            + " biggest=" + biggest.getWidth() + ")");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: heal focused size: " + t);
        }
    }

    /** {@link #selfHealFocusedSize} 的节流时间戳。 */
    private static volatile long sHealStamp;

    /**
     * 当前被画成大卡的那张 TaskView。
     *
     * <p>不能用 {@code getFocusedTaskView()}：实测 {@code prog=0} 的中间态里，
     * 它返回的还是 485 的小卡，真正 1079 的大卡是另一张。
     * 所以按「宽度最大的那张」认，跟视觉上看到的一致。
     */
    private static View biggestTaskView(Object recents) {
        View best = null;
        int bestWidth = 0;
        try {
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            for (int i = 0; i < count; i++) {
                Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
                if (!(tv instanceof View)) {
                    continue;
                }
                View v = (View) tv;
                if (v.getVisibility() != View.VISIBLE) {
                    continue;
                }
                int width = v.getWidth();
                if (width > bestWidth) {
                    bestWidth = width;
                    best = v;
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    /** 小卡宽度（{@code mLastComputedGridTaskSize.width()}），读不到返回 0。 */
    private static int gridSmallWidth(Object recents) {
        try {
            Object size = XposedHelpers.getObjectField(recents, "mLastComputedGridTaskSize");
            if (size instanceof android.graphics.Rect) {
                return ((android.graphics.Rect) size).width();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 真正被画成大卡的那张 TaskView；这一帧还没有大卡时返回 null。
     *
     * <p>光取「宽度最大的那张」不够：过渡帧里所有卡都还是 485 的小卡，
     * 最大那张也照样是小卡，拿它当大卡去对齐会滚到错的位置。
     * 所以加一道判定——宽度必须超过小卡宽的 1.25 倍才算大卡。
     *
     * <p>{@code alignToFocused}、{@code focusedFullyVisible}、{@code syncActionsAlpha}
     * 全部走这一个入口，保证三处认的是同一张卡。以前前者用
     * {@code biggestTaskView}、后者用 {@code getFocusedTaskView()}，
     * 两张不同的卡互相打架，对齐永远收敛不了。
     */
    private static View bigTaskView(Object recents) {
        View best = biggestTaskView(recents);
        if (best == null) {
            return null;
        }
        int small = gridSmallWidth(recents);
        if (small > 0 && best.getWidth() < small * 1.25f) {
            return null;   // 还没有真正的大卡
        }
        return best;
    }

    /** 大卡是不是整张（允许左右各差一条缝的误差）都在视口里。 */
    private static boolean focusedFullyVisible(Object recents, View view) {
        try {
            View f = bigTaskView(recents);
            if (f == null) {
                return false;
            }
            int width = f.getWidth();
            if (width <= 0) {
                return false;
            }
            int drawX = f.getLeft() + Math.round(f.getTranslationX()) - view.getScrollX();
            int gap = edgeGap(recents);
            return drawX >= -gap && drawX + width <= view.getWidth() + gap;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 刚进多任务时把视图滚到「大卡整张可见」的那一端。
     *
     * <p><b>为什么要重试而不是只做一次。</b>进多任务的第一帧，
     * {@code updatePageOffsets()} 还没把网格平移（{@code translationX}）写进每张卡，
     * 实测那一帧大卡的 {@code tx=0}、{@code draw=-477}（在屏幕外）；
     * 等 {@code updatePageOffsets} 写完，{@code tx} 才变成 4834。
     *
     * <p>原来的写法是「滚一次就清标记」，于是拿第一帧的旧几何滚完就撒手，
     * 后面几何变了也没人再对齐——表现就是「原地按多任务键，打开的位置不是大卡的位置」。
     *
     * <p>现在改成：滚完再看一眼 {@link #focusedFullyVisible}，
     * 真可见了才清标记；不可见就留着，下一帧布局继续试。
     * 加 {@link #ALIGN_MAX_TRIES} 上限兜底，防止某些状态下无限重试。
     */
    private static void alignToFocused(Object rv) {
        if (!sAlignToFocused || !(rv instanceof View)) {
            return;
        }
        try {
            int count = (Integer) XposedHelpers.callMethod(rv, "getTaskViewCount");
            if (count <= 0) {
                // 卡片还没加进来，等下一次布局
                return;
            }
            // 网格没展开完时 contentScrollRange 是退化值，滚过去只会滚错。
            // 进度不够就自己顶一次——原生那个 0→1 的动画在这套 ROM 上会停住。
            if (gridProgressOf(rv) < GRID_PROGRESS_MIN) {
                try {
                    callSetGridProgress(rv, 1f);
                } catch (Throwable ignored) {
                    return;   // 顶不上去就还是等下一帧
                }
            }
            // 卡片尺寸还在过渡态（大卡还没长出来）时别滚：这时候算出来的边界
            // 是按小卡尺寸算的，滚过去大卡会露在屏幕外面。
            if (!allCardSizesNormal(rv)) {
                return;
            }
            int[] range = contentScrollRange(rv);
            if (range == null) {
                return;
            }
            View view = (View) rv;
            // 退化区间（min == max）也要滚。
            //
            // 原来这里是 `if (range[0] >= range[1]) return;`，理由是「退化就没有
            // 该对齐到哪」。但退化时 max 仍然是「内容右对齐」的那个唯一位置——
            // 两张卡时内容不足一屏，min 被抬成 max，于是这里直接返回，
            // 永远不产生滚动，大卡整张停在屏外，动作栏 alpha 被算成 0，
            // 底部三个按钮就不显示了。
            if (view.getScrollX() != range[1]) {
                view.scrollTo(range[1], view.getScrollY());
                if (gridDebug(view.getContext())) {
                    XposedBridge.log("SettingsEnhance: align to focused -> " + range[1]
                            + " (try " + sAlignTries + ")");
                }
            }
            // 光改 scrollX 不够：PagedView 还记着自己的 mCurrentPage，
            // 每次 onLayout 收尾都会 snapToPage(mCurrentPage) 把视口拽回去。
            // 实测 11 个任务时 page=0 而大卡在 idx=10：
            //   align 把 x 推到 6351 → snap 拽回 5755 → align 再推 → 来回振荡，
            //   停在屏幕上就是「界面卡在一堆卡片中间，大卡在右边只露一条」。
            // 把页号也指到大卡那一页，snap 的目标才和 align 一致。
            syncCurrentPageToFocused(rv);
            // 滚完再确认一次：大卡真整张可见了才撒手，否则留到下一帧。
            if (focusedFullyVisible(rv, view) || ++sAlignTries >= ALIGN_MAX_TRIES) {
                sAlignToFocused = false;
                sAlignTries = 0;
            }
            syncActionsAlpha(rv);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: align to focused: " + t);
        }
    }

    /**
     * 把 {@code PagedView.mCurrentPage} 指到大卡那一页。
     *
     * <p>{@code PagedView.onLayout()} 收尾会 {@code snapToPage(mCurrentPage, ...)}，
     * 拿的是「模块已经对齐好的 scrollX」还是「页号算出来的 scroll」并不确定 ——
     * 实测是后者：11 个任务时 {@code page=0}，align 推到 6351 之后下一帧又被拽到 5755，
     * 于是界面停在一堆卡片中间，大卡在右边只露一条边。
     *
     * <p>只改 {@code scrollX} 不改页号，这两套坐标就永远打架。
     * 这里用 {@code indexOfChild} 取大卡的子 View 下标 —— 和
     * {@code getScrollForPage(idx)} 用的是同一套编号。
     *
     * <p>不用 {@code setCurrentPage(int)}：那个方法内部会自己起 snapToPage 动画，
     * 进多任务时会看到视口先滑一下再到位。直接写字段没有副作用。
     */
    private static void syncCurrentPageToFocused(Object rv) {
        try {
            View big = bigTaskView(rv);
            if (big == null || !(rv instanceof android.view.ViewGroup)) {
                return;
            }
            int idx = ((android.view.ViewGroup) rv).indexOfChild(big);
            if (idx < 0) {
                return;
            }
            Object cur = SafeHook.field(rv, "mCurrentPage");
            if (cur instanceof Integer && (Integer) cur == idx) {
                return;
            }
            XposedHelpers.setIntField(rv, "mCurrentPage", idx);
            if (rv instanceof View) {
                Context ctx = ((View) rv).getContext();
                if (ctx != null && gridDebug(ctx)) {
                    XposedBridge.log("SettingsEnhance: current page -> " + idx
                            + " (was " + cur + ")");
                }
            }
        } catch (Throwable t) {
            SafeHook.log("sync current page: " + t);
        }
    }

    // ================= 多任务：布局后重算边界 / 调试日志 =================

    /**
     * 每次布局完再算一遍滚动范围，并按需打一行现场数据。
     *
     * <p>时序很关键：{@code RecentsView.onLayout()} 是先 {@code super.onLayout()}
     * （里面 {@code getPageScrolls()} → {@code updateMinAndMaxScrollX()}），
     * 之后才调 {@code updatePageOffsets()} 把 {@code setGridTranslationX()} 写进去。
     * 也就是说 PagedView 算边界时用的是**上一次**布局的网格平移。
     * 所以这里在 onLayout 返回之后再补一次 {@code updateMinAndMaxScrollX()}，
     * 让边界用的是这一帧的真实几何。
     *
     * <p>日志默认关闭，用 {@code adb shell settings put system se_grid_debug 1} 打开，
     * 关掉用 {@code settings put system se_grid_debug 0}。打开后在
     * {@code logcat -s Xposed} 里能看到每张卡的 {@code left / tx / draw}
     * 和当前 min/max——「滑到哪停」这类问题只看代码推不出来，得拿真实数字对。
     */
    private static void hookRecentsLayout(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object rv = param.thisObject;
                                if (!(rv instanceof View)) {
                                    return;
                                }
                                Context ctx = ((View) rv).getContext();
                                if (ctx == null) {
                                    return;
                                }
                                // 已经回桌面：把自建那排按钮收掉（原生那条路径不一定跑到）
                                if (!inOverview(rv)) {
                                    hideCustomActions(rv);
                                }
                                // ---- 脏检查：挡住「自己触发的 requestLayout」引起的连锁布局 ----
                                //
                                // 卡片数、网格进度、scrollX 三个输入都没变，就说明这次布局
                                // 没有带来任何新信息 —— 上一轮算出来的结果仍然成立，
                                // 再算一遍只会再 requestLayout 一次，把循环续下去。
                                //
                                // 唯一例外是 sAlignToFocused：那表示「还有对齐任务没做完」，
                                // 必须放行，否则进场时大卡永远对不准。
                                if (gridActive(ctx)) {
                                    int dirtyCount = (Integer)
                                            XposedHelpers.callMethod(rv, "getTaskViewCount");
                                    float dirtyProg = gridProgressOf(rv);
                                    int dirtyScroll = ((View) rv).getScrollX();
                                    if (!sAlignToFocused
                                            && dirtyCount == sPipeCount
                                            && dirtyScroll == sPipeScroll
                                            && Math.abs(dirtyProg - sPipeProg) < 0.01f) {
                                        // 状态没变：贵的几何计算（重算边界、对齐、
                                        // 夹取、算动作栏透明度）全部跳过。
                                        //
                                        // 但「该大的卡有没有真的大」必须每轮查：
                                        // 卡片是异步 bind 的，第一轮流水线跑完时
                                        // 大卡往往还没长出来，全靠后面的轮次补。
                                        // 把这一步一起跳掉的后果实测就是
                                        // 「横屏一张大卡都没有，全是小卡」。
                                        refreshCardRatio(rv);
                                        measureGridRowGap(rv);
                                        applyBigCardSize(rv);
                                        repairGridProgress(rv);
                                        alignActionsBar(rv);
                                        selfHealFocusedSize(rv);
                                        return;
                                    }
                                }
                                // 开关刚切换：所有卡都要按新比例重算一遍尺寸。
                                // 只在「值变了」的那一次触发，所以不会和
                                // selfHealFocusedSize 一起把布局搅成死循环。
                                if (gridActive(ctx) && Config.bigCardTall != sLastTallFlag) {
                                    sLastTallFlag = Config.bigCardTall;
                                    int n = (Integer)
                                            XposedHelpers.callMethod(rv, "getTaskViewCount");
                                    for (int i = 0; i < n; i++) {
                                        Object tv = XposedHelpers.callMethod(rv, "getTaskViewAt", i);
                                        if (!(tv instanceof View)) {
                                            continue;
                                        }
                                        try {
                                            XposedHelpers.callMethod(tv, "updateTaskSize");
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    ((View) rv).requestLayout();
                                }
                                // 分段计时：调试开关打开时把每一步的耗时打出来。
                                // 单帧 69ms 到底是哪一步吃的，只能这么量。
                                long[] ts = gridDebug(ctx) ? new long[9] : null;
                                if (ts != null) {
                                    ts[0] = android.os.SystemClock.uptimeMillis();
                                }
                                if (gridGeom(ctx)) {
                                    // 横屏：顺序与以前完全一致，别动
                                    XposedHelpers.callMethod(rv, "updateMinAndMaxScrollX");
                                    if (ts != null) ts[1] = android.os.SystemClock.uptimeMillis();
                                    refreshCardRatio(rv);
                                    if (ts != null) ts[2] = android.os.SystemClock.uptimeMillis();
                                    measureGridRowGap(rv);
                                    applyBigCardSize(rv);
                                    repairGridProgress(rv);
                                    alignActionsBar(rv);
                                    if (ts != null) ts[3] = android.os.SystemClock.uptimeMillis();
                                    applyNativeClearAll(rv, true);
                                    if (ts != null) ts[4] = android.os.SystemClock.uptimeMillis();
                                    // 划卡之后新顶替的那张卡不会被任何人重新量尺寸，
                                    // 会一直停在小卡大小 —— 这里每帧自愈一次。
                                    selfHealFocusedSize(rv);
                                    if (ts != null) ts[5] = android.os.SystemClock.uptimeMillis();
                                    alignToFocused(rv);
                                    if (ts != null) ts[6] = android.os.SystemClock.uptimeMillis();
                                    clampScroll(rv);
                                    if (ts != null) ts[7] = android.os.SystemClock.uptimeMillis();
                                    syncActionsAlpha(rv);
                                    if (ts != null) ts[8] = android.os.SystemClock.uptimeMillis();
                                } else if (gridActive(ctx)) {
                                    // 竖屏：只留「网格能跑起来」的必需品，
                                    // 滚动边界/对齐/淡出全交给原生（我们的几何只算 X 轴）
                                    refreshCardRatio(rv);
                                    if (ts != null) ts[2] = android.os.SystemClock.uptimeMillis();
                                    measureGridRowGap(rv);
                                    repairGridProgress(rv);
                                    if (ts != null) ts[3] = android.os.SystemClock.uptimeMillis();
                                    selfHealFocusedSize(rv);
                                    if (ts != null) ts[5] = android.os.SystemClock.uptimeMillis();
                                    applyNativeClearAll(rv, false);
                                    if (ts != null) ts[8] = android.os.SystemClock.uptimeMillis();
                                }
                                if (ts != null) {
                                    long total = ts[8] - ts[0];
                                    if (total >= 4L) {
                                        // 名字和上面的步骤一一对应
                                        XposedBridge.log("SettingsEnhance: ONLAYOUT " + total + "ms"
                                                + " scrollX=" + (ts[1] - ts[0])
                                                + " ratio=" + (ts[2] - ts[1])
                                                + " repair=" + (ts[3] - ts[2])
                                                + " clearAll=" + (ts[4] - ts[3])
                                                + " heal=" + (ts[5] - ts[4])
                                                + " align=" + (ts[6] - ts[5])
                                                + " clamp=" + (ts[7] - ts[6])
                                                + " alpha=" + (ts[8] - ts[7]));
                                    }
                                }
                                // 记下本轮**结束**时的状态，作为下一轮的比较基准。
                                // 记开始状态是不行的：alignToFocused / clampScroll 会改
                                // scrollX，下一轮一比对就永远判成「变了」，脏检查形同虚设。
                                if (gridActive(ctx)) {
                                    sPipeCount = (Integer)
                                            XposedHelpers.callMethod(rv, "getTaskViewCount");
                                    sPipeProg = gridProgressOf(rv);
                                    sPipeScroll = ((View) rv).getScrollX();
                                }
                                if (!gridDebug(ctx)) {
                                    return;
                                }
                                long now = android.os.SystemClock.uptimeMillis();
                                if (now - sDebugStamp < 400L) {
                                    return;
                                }
                                sDebugStamp = now;
                                XposedBridge.log("SettingsEnhance: GRIDDBG " + gridSnapshot(rv));
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: griddbg: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: recents layout hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents layout hook failed: " + t);
        }

        // 空状态「当前没有任务」：作业帮给 RecentsView 塞了巨大的左 padding
        // （实测 padLeft=1016，是给网格里那列小卡留的位置），而原生绘制时是这么算的：
        //   canvas.translate(scrollX + (padLeft - padRight) / 2, (padTop - padBottom) / 2)
        // 它把这半个 padding 差值当成了偏移直接加进去 → (1016 - 81) / 2 = +467px，
        // 图标和文字一起右移小半屏。
        //
        // 顺带一个问题：原生是把「图标 + 文字」两段都画的
        //   mEmptyIcon.draw(canvas) → translate(mEmptyMessagePadding, EMPTY_MESSAGE_TOP)
        //   → mEmptyTextLayout.draw(canvas)
        // 而老版本这里用 setResult(null) 把整个方法吞掉、只重画文字，
        // 结果原生那个 ic_empty_recents 图标（三张卡片轮廓）被整个丢掉了。
        //
        // 现在两种行为都由开关控制：
        //   开（默认）→ 接管，自绘「图标在上、文字在下、整体垂直居中」
        //   关        → 完全不接管，交给原生（会右移 467px，那是 ROM 自己的 bug）
        try {
            XposedHelpers.findAndHookMethod(CLS_RECENTS, cl, "maybeDrawEmptyMessage",
                    android.graphics.Canvas.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                View v = (View) param.thisObject;
                                Context ctx = v.getContext();
                                // 这段是按横屏 padLeft 重算居中位置的，竖屏交回原生
                                if (ctx == null || !gridGeom(ctx)) {
                                    return;
                                }
                                if (!Config.emptyIcon) {
                                    return;   // 开关关：交回原生，一个字节都不碰
                                }
                                Object layout = XposedHelpers.getObjectField(v, "mEmptyTextLayout");
                                if (!(layout instanceof android.text.Layout)) {
                                    return;  // 没在显示空状态，交回原生
                                }
                                if (!XposedHelpers.getBooleanField(v, "mShowEmptyMessage")) {
                                    return;
                                }
                                android.text.Layout text = (android.text.Layout) layout;
                                android.graphics.Canvas canvas =
                                        (android.graphics.Canvas) param.args[0];
                                SafeHook.setResult(param, null);
                                drawEmptyState(v, canvas, text);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: empty message: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: empty message centered");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: empty message hook failed: " + t);
        }
    }

    /**
     * 画空状态：图标在上、文字在下、整体在视图里垂直居中、水平居中。
     *
     * <p>图标用 {@code mEmptyIcon}（原生 {@code ic_empty_recents}），
     * 尺寸取 {@code getIntrinsic*()} —— <b>不能读 {@code getBounds()}</b>：
     * 原生 {@code updateEmptyStateUi()} 会把 bounds 改成「按 padLeft 算出来的位置」，
     * 那正是右移 467px 的来源。自己 setBounds 到正中才准。
     *
     * <p>也不硬编码 {@code EMPTY_MESSAGE_TOP}（本 ROM 里是 388dp）：
     * 那个值配合原生的固定 y 偏移用，这里改成按内容总高算，横竖屏都对。
     *
     * <p>x 方向要减 {@code scrollX}：canvas 的坐标系已经被 PagedView 平移过，
     * 不抵掉的话卡片滚动时会跟着漂。
     */
    private static void drawEmptyState(View v, android.graphics.Canvas canvas,
            android.text.Layout text) {
        int viewWidth = v.getWidth();
        int viewHeight = v.getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        android.graphics.drawable.Drawable icon = null;
        try {
            Object raw = XposedHelpers.getObjectField(v, "mEmptyIcon");
            if (raw instanceof android.graphics.drawable.Drawable) {
                icon = (android.graphics.drawable.Drawable) raw;
            }
        } catch (Throwable ignored) {
        }
        int iconW = 0;
        int iconH = 0;
        if (icon != null) {
            iconW = icon.getIntrinsicWidth();
            iconH = icon.getIntrinsicHeight();
            if (iconW <= 0 || iconH <= 0) {
                android.graphics.Rect b = icon.getBounds();
                iconW = b.width();
                iconH = b.height();
            }
            if (iconW <= 0 || iconH <= 0) {
                icon = null;
            }
        }
        // 本 ROM 的 ic_empty_recents 是个全透明占位矢量（唯一 path 的
        // fillColor 是 #00000000，也没有 stroke），画出来什么都没有 ——
        // 所以就算拿到了 drawable 也要判一下是不是「空图」，是的话改用自绘。
        boolean needFallback = icon == null || emptyIconBlank(icon, iconW, iconH);
        if (needFallback) {
            iconW = dp(v.getContext(), 92);
            iconH = dp(v.getContext(), 80);
        }
        int gap = dp(v.getContext(), 24);
        int textH = text.getHeight();
        int textW = 0;
        try {
            textW = (int) Math.ceil(text.getWidth());
        } catch (Throwable ignored) {
        }
        int groupH = iconH + gap + textH;
        int top = Math.max(0, (viewHeight - groupH) / 2);
        int cx = viewWidth / 2;

        canvas.save();
        // canvas 已经被 PagedView 平移过，抵掉才和视图坐标对齐
        canvas.translate(-v.getScrollX(), 0f);
        int iconLeft = cx - iconW / 2;
        if (!needFallback) {
            icon.setBounds(iconLeft, top, iconLeft + iconW, top + iconH);
            icon.draw(canvas);
        } else {
            drawFallbackEmptyIcon(canvas, iconLeft, top, iconW, iconH,
                    (text.getPaint().getColor() & 0x00FFFFFF) | 0x55000000);
        }
        canvas.translate(cx - textW / 2f, top + iconH + gap);
        text.draw(canvas);
        canvas.restore();
    }

    /** {@link #emptyIconBlank} 的缓存：-1 未知、0 有内容、1 全透明。 */
    private static volatile int sEmptyIconBlank = -1;

    /**
     * 判断一个 drawable 画出来是不是「什么都没有」。
     *
     * <p>做法是把它画到 8×8 的位图上数非透明像素。只做一次并缓存 ——
     * 空状态是静止画面，这点开销可以忽略，但每帧重算就没必要了。
     *
     * <p>判不出来（异常）时返回 false，也就是「当它不空」，宁可少改也不乱改。
     */
    private static boolean emptyIconBlank(android.graphics.drawable.Drawable icon,
            int w, int h) {
        if (sEmptyIconBlank >= 0) {
            return sEmptyIconBlank == 1;
        }
        try {
            int tw = 8;
            int th = 8;
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    tw, th, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(bmp);
            android.graphics.Rect old = icon.copyBounds();
            icon.setBounds(0, 0, tw, th);
            icon.draw(c);
            icon.setBounds(old);
            boolean blank = true;
            for (int y = 0; y < th && blank; y++) {
                for (int x = 0; x < tw; x++) {
                    if ((bmp.getPixel(x, y) >>> 24) != 0) {
                        blank = false;
                        break;
                    }
                }
            }
            bmp.recycle();
            sEmptyIconBlank = blank ? 1 : 0;
            return blank;
        } catch (Throwable t) {
            sEmptyIconBlank = 0;
            return false;
        }
    }

    /**
     * 自绘空状态图标：三张竖着的卡片，中间一张最高、左右两张略矮。
     *
     * <p>比例直接照搬原生 {@code ic_empty_recents} 的 pathData（viewport 92×80）：
     * 左卡 x 0~20 / y 6~76，中卡 x 24~68 / y 0~80，右卡 x 72~92 / y 6~76。
     * 那张图在本 ROM 里被挖成了全透明，所以这里用同样的几何形状自己画一遍。
     */
    private static void drawFallbackEmptyIcon(android.graphics.Canvas canvas,
            int left, int top, int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        android.graphics.Paint p = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setStyle(android.graphics.Paint.Style.FILL);
        p.setColor(color);
        float sx = w / 92f;
        float sy = h / 80f;
        float radius = 2.5f * sx;
        float baseX = left;
        float baseY = top;
        // 左卡 0~20 / 6~76
        canvas.drawRoundRect(baseX, baseY + 6 * sy, baseX + 20 * sx, baseY + 76 * sy,
                radius, radius, p);
        // 右卡 72~92 / 6~76
        canvas.drawRoundRect(baseX + 72 * sx, baseY + 6 * sy, baseX + 92 * sx,
                baseY + 76 * sy, radius, radius, p);
        // 中卡 24~68 / 0~80
        canvas.drawRoundRect(baseX + 24 * sx, baseY, baseX + 68 * sx, baseY + 80 * sy,
                radius, radius, p);
    }

    private static String gridSnapshot(Object rv) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("grid=").append(XposedHelpers.callMethod(rv, "showAsGrid"));
            sb.append(" disallow=").append(SafeHook.field(rv, "mDisallowScrollToClearAll"));
            sb.append(" focusedId=").append(focusedTaskIdOf(rv));
            sb.append(" modal=").append(SafeHook.field(rv, "mTaskModalness"));
            sb.append(" prog=").append(SafeHook.field(rv, "mGridProgress"));
            int[] cr = contentScrollRange(rv);
            sb.append(" cr=").append(cr == null ? "null" : cr[0] + "/" + cr[1]);
            sb.append(" page=").append(SafeHook.field(rv, "mCurrentPage"));
            sb.append(" min=").append(SafeHook.field(rv, "mMinScroll"));
            sb.append(" max=").append(SafeHook.field(rv, "mMaxScroll"));
            sb.append(" x=").append(((View) rv).getScrollX());
            sb.append(" w=").append(((View) rv).getWidth());
            int count = (Integer) XposedHelpers.callMethod(rv, "getTaskViewCount");
            sb.append(" tasks=").append(count);
            int scrollX = ((View) rv).getScrollX();
            for (int i = 0; i < count; i++) {
                Object tv = XposedHelpers.callMethod(rv, "getTaskViewAt", i);
                if (!(tv instanceof View)) {
                    continue;
                }
                View v = (View) tv;
                int idx = ((ViewGroup) rv).indexOfChild(v);
                // 实际绘制位置 = left + translationX - scrollX
                int drawX = v.getLeft() + Math.round(v.getTranslationX()) - scrollX;
                sb.append(" #").append(i)
                        .append("{idx=").append(idx)
                        .append(",scroll=").append(
                                XposedHelpers.callMethod(rv, "getScrollForPage", idx))
                        .append(",focus=").append(XposedHelpers.callMethod(tv, "isFocusedTask"))
                        .append(",l=").append(v.getLeft())
                        .append(",w=").append(v.getWidth())
                        .append(",tx=").append(Math.round(v.getTranslationX()))
                        .append(",ty=").append(Math.round(v.getTranslationY()))
                        .append(",draw=").append(drawX)
                        .append("}");
            }
        } catch (Throwable t) {
            sb.append(" !").append(t);
        }
        return sb.toString();
    }

    // ======================= 多任务：长按菜单 =======================

    /**
     * 让长按卡片图标能弹出菜单（应用信息 / 锁定 / 分屏 / 悬浮窗…）。
     *
     * <p>作业帮这版 {@code TaskView.showTaskMenu()} 头一行就是：
     * <pre>
     * if (!getRecentsView().isClearAllHidden()) {
     *     getRecentsView().snapToPage(indexOfChild(this));
     *     return false;
     * }
     * </pre>
     * 而 {@code isClearAllHidden()} 判的是 {@code mClearAllButton.getAlpha() != 1}——
     * 只看透明度，不看可见性。我们自建动作栏时只是把那个圆形清空钮
     * {@code setVisibility(GONE)}，alpha 还是 1，于是这里永远判定「清空钮可见」，
     * 直接 return false，长按菜单一次都弹不出来。
     *
     * <p>修法：长按进这个方法时，只要不在分屏选择状态、并且原生浮钮确实是被我们
     * 藏起来的那种情况，就跳过它那套早退逻辑，直接自己调
     * {@code TaskMenuView.showForTask(this)}。
     */
    private static void hookTaskLongPress(ClassLoader cl) {
        final String clsTask = "com.android.quickstep.views.TaskView";
        final String clsMenu = "com.android.quickstep.views.TaskMenuView";
        try {
            XposedHelpers.findClass(clsTask, cl);
            XposedHelpers.findClass(clsMenu, cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: no TaskView/TaskMenuView, skip long press");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(clsTask, cl, "showTaskMenu", new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    try {
                        View self = (View) param.thisObject;
                        Context ctx = self.getContext();
                        XposedBridge.log("SettingsEnhance: showTaskMenu enter, ctx=" + (ctx != null));
                        if (ctx == null || !recentsEnabled(ctx)) {
                            return;
                        }
                        Object rv = XposedHelpers.callMethod(self, "getRecentsView");
                        if (rv == null) {
                            return;
                        }
                        if (isSplitSelecting(rv)) {
                            // 分屏选择时长按本来就不该弹菜单，交回原生
                            SafeHook.setResult(param, Boolean.TRUE);
                            return;
                        }
                        if (Boolean.TRUE.equals(
                                XposedHelpers.callMethod(rv, "isClearAllHidden"))) {
                            // 原生浮钮真的不在了，原生分支本来就能弹
                            return;
                        }
                        Object shown = XposedHelpers.callStaticMethod(
                                XposedHelpers.findClass(clsMenu, cl),
                                "showForTask", param.thisObject);
                        SafeHook.setResult(param, shown);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: task long press: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: task long press hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: task long press hook failed: " + t);
        }

        // 长按卡片图标弹菜单。
        //
        // 原生是 {@code mIconView.setOnLongClickListener(...)} → {@code showTaskMenu()}，
        // 但这版里那个 listener 是空的（setIcon 走不到，实测 performLongClick 明明触发了，
        // showTaskMenu 却一次都没进来），所以直接在这一层接管：
        // IconView 的 performLongClick 一响，就往上找 TaskView，自己弹菜单。
        try {
            final Class<?> menuCls = XposedHelpers.findClass(clsMenu, cl);
            XposedHelpers.findAndHookMethod(android.view.View.class, "performLongClick",
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof View)) {
                                    return;
                                }
                                View v = (View) param.thisObject;
                                if (!v.getClass().getName().endsWith("IconView")) {
                                    return;
                                }
                                Context ctx = v.getContext();
                                if (ctx == null || !gridActive(ctx)) {
                                    return;
                                }
                                ViewParent parent = v.getParent();
                                int guard = 0;
                                while (parent instanceof View && guard++ < 8
                                        && !parent.getClass().getName().equals(clsTask)) {
                                    parent = ((View) parent).getParent();
                                }
                                if (!(parent instanceof View)) {
                                    return;
                                }
                                SafeHook.setResult(param, showTaskMenuFor(menuCls, parent));
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: icon long click: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: icon long press hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: icon long press hook failed: " + t);
        }

        // 菜单里的「左侧分屏 / 右侧分屏」走的是 TaskView.initiateSplitSelect()，
        // 那是 launcher 自己的 split-select 流程（会被吞）。这里截下来，改走系统分屏。
        //
        // 按方法名挂，不按签名挂：参数类型是 SplitConfigurationOptions$SplitPositionOption，
        // 7.13.2 里它被改名成 o9.n0，写死签名就挂不上了。hookAllMethods 不需要知道参数类型，
        // 反正我们只用 args[0] 这个对象。
        try {
            int n = 0;
            Class<?> taskCls = XposedHelpers.findClass(clsTask, cl);
            for (java.lang.reflect.Method m : taskCls.getDeclaredMethods()) {
                if (!"initiateSplitSelect".equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        if (!(param.thisObject instanceof View)) {
                            return;
                        }
                        View self = (View) param.thisObject;
                        Context ctx = self.getContext();
                        if (ctx == null || !gridActive(ctx)) {
                            return;
                        }
                        int side = param.args.length == 0 ? 0
                                : SafeHook.intField(param.args[0], 0, "mStagePosition", "b");
                        SafeHook.setResult(param, null);
                        XposedBridge.log("SettingsEnhance: menu split side=" + side);
                        startSystemSplit(ctx, param.thisObject, side);
                    }
                });
                n++;
            }
            XposedBridge.log(n > 0
                    ? "SettingsEnhance: split select hooked"
                    : "SettingsEnhance: initiateSplitSelect not found");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: split select hook failed: " + t);
        }

        // 菜单项文案是英文的：TaskMenuView 里的几项来自 SystemShortcut.setIconAndLabelFor()，
        // 作业帮这套 apk 只带默认的 values/ 资源，没有 values-zh，所以中文系统下也回退成
        // "App info / Pin to left / Pin to right"。这里在每项加进去之后把 TextView 换掉。
        //
        // 同样按方法名挂：参数类型 SystemShortcut 在 7.13.2 里被改名了，
        // 写死签名会挂不上，而这里根本用不到那个参数。
        try {
            int n = 0;
            Class<?> menuCls = XposedHelpers.findClass(clsMenu, cl);
            for (java.lang.reflect.Method m : menuCls.getDeclaredMethods()) {
                if (!"addMenuOption".equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object options = XposedHelpers.getObjectField(
                                        param.thisObject, "mOptionLayout");
                                if (!(options instanceof ViewGroup)) {
                                    return;
                                }
                                ViewGroup group = (ViewGroup) options;
                                View item = group.getChildAt(group.getChildCount() - 1);
                                if (item == null) {
                                    return;
                                }
                                android.widget.TextView label = firstTextView(item, 0);
                                if (label == null) {
                                    return;
                                }
                                String raw = String.valueOf(label.getText());
                                Context menuCtx = ((View) param.thisObject).getContext();
                                if (menuCtx != null && !splitExperiment(menuCtx)
                                        && isSplitLabel(raw)) {
                                    // 分屏是实验性功能，关着就把这两项整个拿掉
                                    group.removeView(item);
                                    return;
                                }
                                String zh = localizeMenuLabel(raw);
                                if (zh != null) {
                                    label.setText(zh);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: menu label: " + t);
                            }
                        }
                    });
                n++;
            }
            XposedBridge.log(n > 0
                    ? "SettingsEnhance: task menu labels hooked"
                    : "SettingsEnhance: addMenuOption not found");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: task menu label hook failed: " + t);
        }
    }

    /** 这一项是不是分屏（左侧/右侧分屏、Split screen 之类）。 */
    private static boolean isSplitLabel(String label) {
        if (label == null) {
            return false;
        }
        return label.startsWith("Pin to") || label.contains("Split");
    }

    /** 长按菜单里的英文文案 → 中文。没收录的原样返回。 */
    private static String localizeMenuLabel(String label) {
        if (label == null) {
            return null;
        }
        switch (label) {
            case "App info":
                return "应用信息";
            case "Pin to left":
                return "左侧分屏";
            case "Pin to right":
                return "右侧分屏";
            case "Split screen":
                return "分屏";
            case "Split top":
                return "分屏（上）";
            case "Split bottom":
                return "分屏（下）";
            case "Pause app":
                return "暂停应用";
            case "Freeform":
                return "小窗";
            case "Install":
                return "安装";
            case "Uninstall":
                return "卸载";
            case "Lock":
                return "锁定";
            default:
                return null;
        }
    }

    /** 递归找第一个有文字的 TextView（菜单项是 icon + text 两兄弟）。 */
    private static android.widget.TextView firstTextView(View root, int depth) {
        if (depth > 4) {
            return null;
        }
        if (root instanceof android.widget.TextView) {
            return (android.widget.TextView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.widget.TextView found = firstTextView(group.getChildAt(i), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** 给某个 TaskView 弹长按菜单；分屏选择状态下不弹（和原生一致）。 */
    private static boolean showTaskMenuFor(Class<?> menuCls, Object taskView) {
        try {
            Object rv = XposedHelpers.callMethod(taskView, "getRecentsView");
            if (rv != null && isSplitSelecting(rv)) {
                return true;
            }
            Object shown = XposedHelpers.callStaticMethod(menuCls, "showForTask", taskView);
            XposedBridge.log("SettingsEnhance: task menu shown=" + shown);
            return Boolean.TRUE.equals(shown);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: show task menu: " + t);
            return false;
        }
    }

    // ========================== 多任务：动作栏 ==========================

    /**
     * 把底部动作栏换成 LineageOS 19.1 的样式：屏幕截图 / 全部清除 / 拆分。
     *
     * <p>作业帮的 {@code OverviewActionsView} 是 {@code FrameLayout}，里面那行
     * {@code action_buttons} 塞了截图和分享两个按钮，但两者在布局里都是
     * {@code visibility=gone}，代码里也只在 {@code ENABLE_OVERVIEW_SHARE} 打开时
     * 才显示分享——所以实际只剩一个圆形垃圾桶浮钮。
     *
     * <p>这里把原生的那行整个藏掉，自己排一行三个文字按钮。按钮点击仍然复用
     * 原生的实现：截图走 {@code action_screenshot.performClick()}，
     * 全部清除走 {@code recentsView.getClearAllButton().performClick()}，
     * 拆分走 {@code recentsView.initiateSplitSelect(...)}。
     */
    private static void hookRecentsBar(ClassLoader cl) {
        try {
            XposedHelpers.findClass(CLS_ACTIONS, cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: no OverviewActionsView, skip recents bar");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(CLS_ACTIONS, cl, "onFinishInflate",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            final View actions = (View) param.thisObject;
                            sContext = actions.getContext();
                            // onFinishInflate 期间不能改视图树，排到下一个消息再动
                            actions.post(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        if (recentsEnabled(actions.getContext())) {
                                            buildActionsBar(actions);
                                        }
                                    } catch (Throwable t) {
                                        XposedBridge.log("SettingsEnhance: recents bar: " + t);
                                    }
                                }
                            });
                        }
                    });
            XposedBridge.log("SettingsEnhance: recents bar hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents bar hook failed: " + t);
        }
    }

    private static void buildActionsBar(View actions) {
        if (actions.findViewWithTag(TAG_ACTIONS) != null) {
            return;
        }
        Context ctx = actions.getContext();
        ViewGroup parent = (ViewGroup) actions;

        // 原来的那行（截图 + 分享）和圆形清空钮都收起来
        hideById(actions, "action_buttons");
        hideById(actions, "clear_all_btn");

        LinearLayout row = new LinearLayout(ctx);
        row.setTag(TAG_ACTIONS);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        Button shot = makeActionButton(ctx, "屏幕截图", "ic_screenshot");
        Button clear = makeActionButton(ctx, "全部清除", "zyb_clear_all_btn");
        Button split = makeActionButton(ctx, "拆分", "ic_split_screen");

        int gap = dp(ctx, 20);
        row.addView(shot, wrap());
        row.addView(gapView(ctx, gap));
        row.addView(clear, wrap());
        if (splitExperiment(ctx)) {
            row.addView(gapView(ctx, gap));
            row.addView(split, wrap());
        } else {
            split.setVisibility(View.GONE);
        }

        shot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clickById(v, "action_screenshot");
            }
        });
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Object rv = getRecents(v);
                    if (rv == null) {
                        return;
                    }
                    Object btn = XposedHelpers.callMethod(rv, "getClearAllButton");
                    XposedHelpers.callMethod(btn, "performClick");
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: clear all: " + t);
                }
            }
        });
        split.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startSplit(v);
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: split: " + t);
                }
            }
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = copyBottomMargin(actions);
        parent.addView(row, lp);
        // 建出来先藏着：这是 launcher 启动 inflate 时建的，此刻在桌面，
        // 等真正进多任务由 ensureActionsVisible 点亮。
        row.setVisibility(View.GONE);
        // 原生那个圆形清空钮不在 OverviewActionsView 里，它是 RecentsView 的子 View，
        // 上面按 id 找（hideById(actions, "clear_all_btn")）是找不到的，得从 RecentsView 拿。
        applyNativeClearAll(getRecents(actions), true);
        XposedBridge.log("SettingsEnhance: recents bar built");
    }

    /** 桌面现在是不是处在分屏里。 */
    private static boolean isInSplit(Object recents) {
        try {
            Object activity = XposedHelpers.getObjectField(recents, "mActivity");
            Object dp = XposedHelpers.callMethod(activity, "getDeviceProfile");
            if (dp != null) {
                Object multi = XposedHelpers.getObjectField(dp, "isMultiWindowMode");
                if (Boolean.TRUE.equals(multi)) {
                    return true;
                }
            }
            return Boolean.TRUE.equals(
                    XposedHelpers.callMethod(activity, "isInMultiWindowMode"));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 退出分屏：把桌面自己的 task 以全屏模式重新拉到前台。
     *
     * <p>Shell 的 {@code ISplitScreen} 没有 dismiss 之类的接口，所以只能反过来做——
     * 用一个 {@code WINDOWING_MODE_FULLSCREEN} 的启动把当前窗口撑回全屏，
     * 系统发现没有第二个窗口了，就会把 split 的 RootTask 解散。
     */
    private static void exitSplit(Context ctx, Object recents) {
        try {
            Object activity = XposedHelpers.getObjectField(recents, "mActivity");
            int taskId = (Integer) XposedHelpers.callMethod(activity, "getTaskId");
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            // 1 = WINDOWING_MODE_FULLSCREEN
            XposedHelpers.callMethod(opts, "setLaunchWindowingMode", 1);
            Class<?> amwCls = XposedHelpers.findClass(
                    "com.android.systemui.shared.system.ActivityManagerWrapper",
                    ctx.getClassLoader());
            Object amw = XposedHelpers.callStaticMethod(amwCls, "getInstance");
            Object ok = XposedHelpers.callMethod(amw, "startActivityFromRecents", taskId, opts);
            XposedBridge.log("SettingsEnhance: exit split task=" + taskId + " ok=" + ok);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: exit split failed: " + t);
        }
    }

    /**
     * 底部「拆分」按钮：把当前这张大卡送进分屏。
     *
     * <p>以前是照 LineageOS 那套走 {@code initiateSplitSelect} + 切
     * {@code OVERVIEW_SPLIT_SELECT} 状态，但这套 ROM 的状态机进不去，界面会卡在
     * overview 和半个应用的混合态。现在直接交给系统分屏，见 {@link #startSystemSplit}。
     */
    private static void startSplit(View v) {
        Object rv = getRecents(v);
        Context ctx = v.getContext();
        // 已经在分屏里：再点一次就是「退出分屏」。
        // 这套 ROM 的 Shell 没有 dismiss 接口，只能把桌面自己用全屏模式重新拉到前台，
        // 让系统把 split 的 RootTask 解散掉。
        if (isInSplit(rv)) {
            exitSplit(ctx, rv);
            return;
        }
        Object task = pickCenterTask(rv);
        if (task == null) {
            XposedBridge.log("SettingsEnhance: split no task, count="
                    + XposedHelpers.callMethod(rv, "getTaskViewCount"));
            return;
        }
        int side = splitSide(ctx);
        XposedBridge.log("SettingsEnhance: split clicked side=" + side + " task=" + task);
        startSystemSplit(ctx, task, side);
    }

    private static String stateName(Object recents, Context ctx) {
        try {
            Object activity = XposedHelpers.getObjectField(recents, "mActivity");
            Object sm = XposedHelpers.callMethod(activity, "getStateManager");
            Object state = XposedHelpers.callMethod(sm, "getState");
            return String.valueOf(state);
        } catch (Throwable t) {
            return "?(" + t + ")";
        }
    }

    /**
     * 挑「当前这张」卡片：优先取大卡，取不到再按屏幕中心找。
     *
     * <p>不能直接用 {@code getCurrentPageTaskView()}——网格模式下它不是按页算的，
     * 实测会返回一张已经滚到屏幕外（left=1813 / right=3173，屏幕才 2176 宽）的卡片，
     * 拿它进分屏，占位框和用户看到的那张对不上，看起来就像「分屏失败」。
     *
     * <p><b>「拆分」就该拆大卡。</b>用户看到的是那张 1079 宽的大窗口，
     * 点「拆分」期待的就是把它和另一张并排。所以第一优先级是
     * {@code getFocusedTaskView()}——它已经被 {@code hookFocusedTaskView} 兜住，
     * 拿到的就是屏幕上那张大卡。
     *
     * <p>第二优先级才是「离屏幕中心最近」，而且必须把 {@code translationX}
     * 算进去：网格模式下大卡的 {@code left} 是布局坐标（实测 l=4726），
     * 真正的屏幕位置是 {@code left + translationX - scrollX}。
     * 只用 {@code getLeft()} 的话，8 张卡里 {@code left} 最接近中心的那张
     * 其实是屏幕外的卡 —— 这就是「点了拆分没反应 / 分屏的对象不对」的来源。
     */
    private static Object pickCenterTask(Object recents) {
        try {
            if (!(recents instanceof View)) {
                return null;
            }
            View rv = (View) recents;
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            if (count <= 0) {
                return null;
            }
            // 第一优先：大卡
            try {
                Object focused = XposedHelpers.callMethod(recents, "getFocusedTaskView");
                if (focused instanceof View && ((View) focused).getVisibility() == View.VISIBLE) {
                    return focused;
                }
            } catch (Throwable ignored) {
            }
            // 第二优先：离屏幕中心最近的一张，位置要算上 translationX 和 scrollX
            int center = rv.getWidth() / 2;
            int scrollX = rv.getScrollX();
            Object best = null;
            int bestDist = Integer.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
                if (!(tv instanceof View)) {
                    continue;
                }
                View v = (View) tv;
                if (v.getVisibility() != View.VISIBLE) {
                    continue;
                }
                int drawLeft = v.getLeft() + Math.round(v.getTranslationX()) - scrollX;
                int mid = drawLeft + v.getWidth() / 2;
                int dist = Math.abs(mid - center);
                if (dist < bestDist) {
                    bestDist = dist;
                    best = tv;
                }
            }
            return best;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: pick task: " + t);
            return null;
        }
    }

    /**
     * 直接让系统做分屏，绕开 launcher 那套 OVERVIEW_SPLIT_SELECT 状态机。
     *
     * <p>这套 ROM 里 {@code goToState(OVERVIEW_SPLIT_SELECT)} 会被吞掉
     * （实测 before=Overview / after=Overview），而 {@code initiateSplitSelect}
     * 已经把占位框、隐藏卡片都摆好了，于是桌面停在「overview + 半个应用」的混合态
     * —— 就是「分屏没成功，多任务还坏了」。
     *
     * <p>所以这里不走它的状态机：先把桌面拉回 NORMAL（overview 收起来），
     * 再用 {@code ActivityOptions.setLaunchWindowingMode()} 让系统自己把任务摆进
     * 左/右半屏（3 = WINDOWING_MODE_SPLIT_SCREEN_PRIMARY，4 = SECONDARY）。
     * 系统那边不支持分屏时它就是个普通全屏启动，至少不会留下半吊子界面。
     */
    private static void startSystemSplit(final Context ctx, final Object taskView, final int side) {
        try {
            final int taskId = taskIdOf(taskView);
            if (taskId == -1) {
                XposedBridge.log("SettingsEnhance: split: no task id");
                return;
            }
            Object rv = XposedHelpers.callMethod(taskView, "getRecentsView");
            // 另一张卡：分屏要有两个窗口，只启动一个的话系统只会全屏打开它
            final int otherId = otherTaskId(rv, taskId);
            XposedBridge.log("SettingsEnhance: split task=" + taskId + " other=" + otherId
                    + " side=" + side);
            // 先把桌面从 overview 拉回 NORMAL，否则两个窗口会被 overview 盖住
            goToNormalState(rv, ctx.getClassLoader());
            if (otherId == -1) {
                // 只有一个任务，没法分屏，就当普通启动
                XposedBridge.log("SettingsEnhance: split: only one task, launch fullscreen");
                launchInWindowMode(ctx, taskId, 0);
                return;
            }
            // 谁在左谁在右：side == 0 表示当前这张卡放左边
            final int left = side == 0 ? taskId : otherId;
            final int right = side == 0 ? otherId : taskId;
            if (startTasksSplit(ctx, left, right)) {
                return;
            }
            // 兜底：Shell 的 startTasks 用不了，就退回「先 primary 再 secondary」
            launchInWindowMode(ctx, left, 3);
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                    launchInWindowMode(ctx, right, 4);
                    } catch (Throwable t) {
                        SafeHook.log("runnable failed: " + t);
                    }
                }
            }, 400L);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: system split failed: " + t);
        }
    }

    /**
     * 用 Shell 的 {@code ISplitScreen.startTasks()} 一次性把两个任务摆进左右分屏。
     *
     * <p>这是 AOSP 自己的做法（见 {@code SplitSelectStateController.setSecondTaskId}）：
     * 原子操作，系统直接算好两边边界，不会出现「先起一个、另一个被桌面占了」的情况。
     * 也正因为它是底层接口，绕开了 launcher 那个坏掉的 OVERVIEW_SPLIT_SELECT 状态机。
     *
     * @return true 表示调用成功
     */
    private static boolean startTasksSplit(Context ctx, int taskId1, int taskId2) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.quickstep.SystemUiProxy", ctx.getClassLoader());
            Object instance = XposedHelpers.getStaticObjectField(cls, "INSTANCE");
            Object proxy = XposedHelpers.callMethod(instance, "get", ctx);
            Object split = XposedHelpers.getObjectField(proxy, "mSplitScreen");
            if (split == null) {
                XposedBridge.log("SettingsEnhance: split: mSplitScreen null");
                return false;
            }
            // startTasks(taskId1, bundle1, taskId2, bundle2, splitPosition, remoteTransition)
            XposedHelpers.callMethod(split, "startTasks", taskId1, null, taskId2, null, 1, null);
            XposedBridge.log("SettingsEnhance: startTasks ok " + taskId1 + " | " + taskId2);
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: startTasks failed: " + t);
            return false;
        }
    }

    /** 用指定 windowingMode 从最近任务里拉起一个任务。 */
    private static void launchInWindowMode(Context ctx, int taskId, int windowingMode) {
        try {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            // setLaunchWindowingMode 是 @hide（公开 SDK 里没有），走反射
            XposedHelpers.callMethod(opts, "setLaunchWindowingMode", windowingMode);
            Class<?> amwCls = XposedHelpers.findClass(
                    "com.android.systemui.shared.system.ActivityManagerWrapper",
                    ctx.getClassLoader());
            Object amw = XposedHelpers.callStaticMethod(amwCls, "getInstance");
            Object started = XposedHelpers.callMethod(amw, "startActivityFromRecents", taskId, opts);
            XposedBridge.log("SettingsEnhance: launch task=" + taskId
                    + " mode=" + windowingMode + " started=" + started);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: launch mode " + windowingMode + ": " + t);
        }
    }

    /**
     * 找分屏的另一半。
     *
     * <p>网格里「大窗口」永远是最右那一张（index 最大），所以「下一个大窗口」
     * 就是它前面那张。分屏要的是「大卡 + 顶替它的那张」，不是随便挑一张：
     * 从最后一张往前找，跳过自己。
     */
    private static int otherTaskId(Object recents, int excludeId) {
        try {
            int count = (Integer) XposedHelpers.callMethod(recents, "getTaskViewCount");
            for (int i = count - 1; i >= 0; i--) {
                Object tv = XposedHelpers.callMethod(recents, "getTaskViewAt", i);
                int id = taskIdOf(tv);
                if (id != -1 && id != excludeId) {
                    return id;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: other task: " + t);
        }
        return -1;
    }

    /**
     * 现在是不是正处在「分屏选择」状态。
     *
     * <p>以前是拿 {@code LauncherState.OVERVIEW_SPLIT_SELECT} 去问
     * {@code Launcher.isInState()}。桌面 7.13.2 开了 R8，{@code Launcher} /
     * {@code LauncherState} 这些不是自定义 View 的类全被改名，那条路直接断。
     *
     * <p>好在 {@code RecentsView} 自己有个 {@code isSplitSelectionActive()}：
     * 它是 XML 里声明的自定义 View，名字必须保留，老版本和新版本都有（两版都反汇编确认过）。
     * 语义和「是不是 OVERVIEW_SPLIT_SELECT 状态」完全一致，而且不用碰状态机。
     */
    private static boolean isSplitSelecting(Object recents) {
        if (recents == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(
                    XposedHelpers.callMethod(recents, "isSplitSelectionActive"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 取一个 {@code LauncherState} 实例（只用来 {@code goToState}）。
     *
     * <p>老版本：{@code LauncherState.NORMAL}。
     * 7.13.2：{@code LauncherState} 改名成 {@code a9.a}，常量搬到了
     * {@code com.android.launcher3.g3}，{@code NORMAL} 是它的 {@code o} 字段
     * （反汇编里 "state != LauncherState.NORMAL" 那句日志比的就是 {@code g3.o}）。
     *
     * @return 找不到返回 null —— 调用方必须容忍，别拿 null 去 goToState
     */
    private static Object launcherState(ClassLoader cl, String[] classNames, String[] fieldNames) {
        for (String cn : classNames) {
            Class<?> cls = null;
            try {
                cls = XposedHelpers.findClassIfExists(cn, cl);
            } catch (Throwable ignored) {
            }
            if (cls == null) {
                continue;
            }
            for (String fn : fieldNames) {
                try {
                    Object state = XposedHelpers.getStaticObjectField(cls, fn);
                    if (state != null) {
                        return state;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static void goToNormalState(Object recents, ClassLoader cl) {
        try {
            Object activity = XposedHelpers.getObjectField(recents, "mActivity");
            Object stateManager = XposedHelpers.callMethod(activity, "getStateManager");
            Object normal = launcherState(cl,
                    new String[]{"com.android.launcher3.LauncherState", "com.android.launcher3.g3"},
                    new String[]{"NORMAL", "o"});
            if (normal == null) {
                XposedBridge.log("SettingsEnhance: NORMAL state not found, skip goToState");
                return;
            }
            XposedHelpers.callMethod(stateManager, "goToState", normal, false);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: split exit overview: " + t);
        }
    }

    private static Object getRecents(View any) {
        try {
            View actions = any;
            while (actions != null && !CLS_ACTIONS.equals(actions.getClass().getName())) {
                ViewGroup p = (ViewGroup) actions.getParent();
                actions = (p instanceof View) ? (View) p : null;
            }
            if (actions == null) {
                return null;
            }
            return XposedHelpers.getObjectField(actions, "recentsView");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void clickById(View any, String idName) {
        try {
            View actions = any;
            while (actions != null && !CLS_ACTIONS.equals(actions.getClass().getName())) {
                ViewGroup p = (ViewGroup) actions.getParent();
                actions = (p instanceof View) ? (View) p : null;
            }
            if (actions == null) {
                return;
            }
            int id = actions.getResources().getIdentifier(idName, "id", PKG);
            if (id == 0) {
                return;
            }
            View target = actions.findViewById(id);
            if (target != null) {
                target.performClick();
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: click " + idName + ": " + t);
        }
    }

    /** 我们是否把原生圆形清空钮藏过（用来决定要不要还回去）。 */
    private static volatile boolean sNativeClearAllHidden;

    /**
     * 原生圆形清空钮的显隐（它是 {@code RecentsView} 的子 View，不是动作栏的子 View）。
     *
     * <p><b>必须双向。</b>以前只有「藏」没有「还」：一旦竖屏不再用我们自建的动作栏，
     * 原生圆钮就永远回不来，用户会以为「全部清除」消失了。
     */
    private static void applyNativeClearAll(Object recents, boolean hide) {
        try {
            if (recents == null) {
                return;
            }
            Object btn = XposedHelpers.callMethod(recents, "getClearAllButton");
            if (!(btn instanceof View)) {
                return;
            }
            View v = (View) btn;
            if (hide) {
                if (v.getVisibility() != View.GONE) {
                    v.setVisibility(View.GONE);
                    sNativeClearAllHidden = true;
                }
            } else if (sNativeClearAllHidden && v.getVisibility() == View.GONE) {
                v.setVisibility(View.VISIBLE);
                sNativeClearAllHidden = false;
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: native clear all: " + t);
        }
    }

    private static void hideById(View root, String idName) {
        int id = root.getResources().getIdentifier(idName, "id", PKG);
        if (id == 0) {
            return;
        }
        View v = root.findViewById(id);
        if (v != null) {
            v.setVisibility(View.GONE);
        }
    }

    /** 原生那行有 inset 处理出来的底部间距，照抄一份，别让按钮贴到导航栏上。 */
    private static int copyBottomMargin(View actions) {
        try {
            int id = actions.getResources().getIdentifier("action_buttons", "id", PKG);
            if (id != 0) {
                View src = actions.findViewById(id);
                if (src != null && src.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                    return ((FrameLayout.LayoutParams) src.getLayoutParams()).bottomMargin;
                }
            }
        } catch (Throwable ignored) {
        }
        return dp(actions.getContext(), 24);
    }

    /**
     * 动作栏按钮。
     *
     * <p>颜色不能直接吃主题的 {@code textColorPrimary}：多任务这一层的主题
     * 会跟着桌面主题走，桌面换成浅色主题时这里解析出来是深灰，
     * 叠在深色的多任务背景上几乎看不见（实测只剩一层淡淡的重影）。
     * 多任务背景永远是模糊截图 + 深色 scrim，所以这里直接钉成浅色，
     * 只有解析出来的颜色本身够亮时才用它。
     */
    private static Button makeActionButton(Context ctx, String text, String iconName) {
        Button b = new Button(ctx, null, 0, android.R.style.Widget_Material_Button_Borderless);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        int color = lightOnDark(ctx, 0xFFF2F2F2);
        b.setTextColor(color);
        int icon = ctx.getResources().getIdentifier(iconName, "drawable", PKG);
        if (icon != 0) {
            try {
                Drawable d = ctx.getDrawable(icon);
                if (d != null) {
                    int size = dp(ctx, 18);
                    d.setBounds(0, 0, size, size);
                    d.setTint(color);
                    b.setCompoundDrawablesRelative(d, null, null, null);
                    b.setCompoundDrawablePadding(dp(ctx, 6));
                }
            } catch (Throwable ignored) {
            }
        }
        return b;
    }

    /** 取一个在深色背景上看得清的颜色：主题色太暗就退回浅色。 */
    private static int lightOnDark(Context ctx, int fallback) {
        int c = textColor(ctx, fallback);
        int r = (c >> 16) & 0xFF;
        int g = (c >> 8) & 0xFF;
        int b = c & 0xFF;
        int luminance = (r * 299 + g * 587 + b * 114) / 1000;
        return luminance < 150 ? fallback : c;
    }

    private static View gapView(Context ctx, int width) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(width, 1));
        return v;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static int dp(Context ctx, int value) {
        return (int) (ctx.getResources().getDisplayMetrics().density * value + 0.5f);
    }

    private static int textColor(Context ctx, int fallback) {
        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.textColorPrimary, tv, true)) {
                if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT
                        && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data;
                }
                if (tv.resourceId != 0) {
                    ColorStateList csl = ctx.getColorStateList(tv.resourceId);
                    if (csl != null) {
                        return csl.getDefaultColor();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    // ===================== 多任务：启动失败兜底 =====================

    /**
     * 桌面不是默认桌面时，多任务点卡片进不去应用。
     *
     * <p>{@code startActivityFromRecents} 在系统侧只放行「最近任务组件」，
     * 而这个 ROM 没有单独配 recents 组件，等于只认默认桌面。默认桌面换成别的之后，
     * 桌面进程的 uid 不再匹配，调用被拒，但 {@code ActivityManagerWrapper} 既不
     * catch 也不看返回值（直接 {@code return true}），于是点了毫无反应。
     * 分屏走 SystemUI 的 system uid 通道，不受影响，所以「分屏能进」。
     *
     * <p>兜底方案：调用失败或抛异常时改用 {@code moveTaskToFront}（
     * {@code REORDER_TASKS} 是普通权限，桌面在前台时可用）。
     */
    private static void hookRecentsLaunch(ClassLoader cl) {
        try {
            XposedHelpers.findClass(CLS_AMW, cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: no ActivityManagerWrapper, skip launch fix");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(CLS_AMW, cl, "startActivityFromRecents",
                    int.class, android.app.ActivityOptions.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                boolean ok = !param.hasThrowable()
                                        && Boolean.TRUE.equals(param.getResult());
                                if (ok) {
                                    return;
                                }
                                Context ctx = appContext();
                                if (ctx == null || !recentsEnabled(ctx)) {
                                    return;
                                }
                                int taskId = (Integer) param.args[0];
                                param.setThrowable(null);
                                SafeHook.setResult(param, Boolean.TRUE);
                                ActivityManager am = (ActivityManager) ctx
                                        .getSystemService(Context.ACTIVITY_SERVICE);
                                am.moveTaskToFront(taskId, 0);
                                XposedBridge.log("SettingsEnhance: moveTaskToFront " + taskId);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: launch fallback: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: recents launch hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents launch hook failed: " + t);
        }
    }

    // ===================== 小窗置顶：回桌面后把小窗提回最前 =====================

    /** {@code WindowConfiguration.WINDOWING_MODE_FREEFORM}。 */
    private static final int WM_FREEFORM = 5;

    /** 桌面切回来之后等多久再提小窗：盖住原生那一下层级变化，又不至于让用户察觉延迟。 */
    private static final long ONTOP_DELAY_MS = 320L;

    /** 同一个任务两次提回的最小间隔，防止连按主页时来回抢。 */
    private static final long ONTOP_MIN_GAP_MS = 1200L;

    /** 上一次提回的是哪个任务、什么时候提的。 */
    private static volatile int sOntopTaskId = -1;
    private static volatile long sOntopStamp;

    /**
     * 「小窗置顶」：按主页键回到桌面后，把刚用过的那个自由窗口重新提到最前。
     *
     * <p><b>为什么需要这个。</b>系统的层级规则是「谁获得焦点谁在上面」。按主页键时
     * 桌面根任务被提到最前并拿到焦点，自由窗口随即被置 {@code visible=false}
     * （任务本身还在，只是不显示）——真机实测三次都是这个结果。
     * 系统里真正「永远浮着」的只有画中画和系统级悬浮窗，自由窗口不在其列。
     *
     * <p><b>怎么判断「该提回哪一个」。</b>不猜、不轮询：桌面 {@code onResume} 之后问系统
     * 要一次任务列表（按最近使用排序），跳过桌面自己，取第一个别的任务——
     * 那正是「用户刚才待着的那个」。只有它是自由窗口时才提回，
     * 所以「从全屏应用按主页回桌面」不会被误触发。
     *
     * <p><b>已知局限。</b>提回之后小窗重新拿到焦点；用户点桌面空白处时桌面会再次升到最前，
     * 小窗还是会被压下去。这是「焦点决定层级」的必然结果，在桌面进程里绕不过去。
     */
    private static void hookFreeformOnTop(ClassLoader cl) {
        Class<?> home = XposedHelpers.findClassIfExists(CLS_HOME, cl);
        if (home == null) {
            XposedBridge.log("SettingsEnhance: freeform ontop: LauncherActivity not found");
            return;
        }
        Class<?> decl = declaringClass(home, "onResume");
        if (decl == null) {
            XposedBridge.log("SettingsEnhance: freeform ontop: onResume not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(decl, "onResume", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) {
                            return;
                        }
                        Activity act = (Activity) param.thisObject;
                        // onResume 很可能挂在 Activity 上，那样进程里所有 Activity 都会走到；
                        // 只认桌面自己，别的页面一律放过。
                        if (!CLS_HOME.equals(act.getClass().getName())) {
                            return;
                        }
                        // 每次现读镜像值：用户可能刚在设置页关掉这个开关
                        if (!Config.sysBool(act, "se_freeform_ontop", false)) {
                            return;
                        }
                        // 等桌面切换动画走完、任务可见性稳定下来再动手，
                        // 否则会被系统紧接着那一下「把桌面提到最前」覆盖掉。
                        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                raiseRecentFreeform(act);
                            }
                        }, ONTOP_DELAY_MS);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: freeform ontop resume: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: freeform ontop hooked via " + decl.getName());
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: freeform ontop hook failed: " + t);
        }
    }

    private static void raiseRecentFreeform(Context ctx) {
        try {
            List<?> tasks = recentTaskList();
            if (tasks == null || tasks.isEmpty()) {
                return;
            }
            // 找「最靠前的那个自由窗口任务」。
            //
            // 不能只取第一个非桌面任务再判断它是不是小窗：实测从全屏应用回桌面时，
            // 列表第一个非桌面任务是那个全屏应用（比如微信），小窗排在它后面，
            // 一眼看过去就是「没有小窗」，提回永远不触发。
            // 所以这里跳过所有非 freeform 的任务，只认窗口模式。
            Object prev = null;
            for (int i = 0; i < tasks.size(); i++) {
                Object t = tasks.get(i);
                if (t == null) {
                    continue;
                }
                String p = basePackageOf(t);
                if (p != null && (PKG.equals(p) || p.equals(ctx.getPackageName()))) {
                    continue;   // 桌面自己
                }
                if (windowingModeOf(t) != WM_FREEFORM) {
                    continue;   // 全屏 / 分屏任务，不是小窗
                }
                prev = t;
                break;
            }
            if (prev == null) {
                return;
            }
            String pkg = basePackageOf(prev);
            int id = recentTaskIdOf(prev);
            if (id < 0) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (id == sOntopTaskId && now - sOntopStamp < ONTOP_MIN_GAP_MS) {
                return;
            }
            sOntopTaskId = id;
            sOntopStamp = now;
            boolean ok = bringTaskToFront(ctx, id);
            XposedBridge.log("SettingsEnhance: freeform ontop raise #" + id
                    + " (" + pkg + ") ok=" + ok);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: freeform ontop raise: " + t);
        }
    }

    /** 把任务提到最前。先走最近任务通道（保留窗口模式），失败再退回 moveTaskToFront。 */
    private static boolean bringTaskToFront(Context ctx, int taskId) {
        try {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            XposedHelpers.callMethod(opts, "setLaunchWindowingMode", WM_FREEFORM);
            Class<?> atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", null);
            Object atm = XposedHelpers.callStaticMethod(atmClass, "getService");
            Object r = XposedHelpers.callMethod(atm, "startActivityFromRecents",
                    taskId, opts.toBundle());
            if (!(r instanceof Integer) || (Integer) r == 0) {
                return true;   // START_SUCCESS
            }
            XposedBridge.log("SettingsEnhance: ontop startFromRecents r=" + r);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: ontop startFromRecents: " + t);
        }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            am.moveTaskToFront(taskId, 0);
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: ontop moveTaskToFront: " + t);
            return false;
        }
    }

    /** 拿一份按最近使用排序的任务列表；签名在 Android 12 上有几种变体，逐个试。 */
    private static List<?> recentTaskList() {
        try {
            Class<?> atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", null);
            Object atm = XposedHelpers.callStaticMethod(atmClass, "getService");
            // Android 12 实测是 3 个参数（int, boolean, boolean），先试它，
            // 免得每次都要靠 NoSuchMethodException 兜一圈。
            String[][] variants = {
                    {"int", "boolean", "boolean"},
                    {"int", "boolean", "boolean", "int"},
                    {"int"},
            };
            for (String[] sig : variants) {
                try {
                    Class<?>[] types = new Class<?>[sig.length];
                    Object[] args = new Object[sig.length];
                    for (int i = 0; i < sig.length; i++) {
                        if ("int".equals(sig[i])) {
                            types[i] = int.class;
                            args[i] = (i == 0) ? 12 : 0;   // maxNum=12，displayId=0
                        } else {
                            types[i] = boolean.class;
                            args[i] = Boolean.FALSE;
                        }
                    }
                    java.lang.reflect.Method m = atm.getClass().getMethod("getTasks", types);
                    m.setAccessible(true);
                    Object r = m.invoke(atm, args);
                    if (r instanceof List && !((List<?>) r).isEmpty()) {
                        return (List<?>) r;
                    }
                } catch (Throwable ignored) {
                    // 这套签名不存在（Android 12 是 3 个参数），换下一套
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: ontop getTasks: " + t);
        }
        return null;
    }

    /** 从 {@code ActivityManager.RecentTaskInfo} 里读窗口模式。 */
    private static int windowingModeOf(Object recentTask) {
        try {
            Object cfg = XposedHelpers.getObjectField(recentTask, "configuration");
            if (cfg == null) {
                return -1;
            }
            Object winCfg = XposedHelpers.getObjectField(cfg, "windowConfiguration");
            if (winCfg == null) {
                return -1;
            }
            return (Integer) XposedHelpers.callMethod(winCfg, "getWindowingMode");
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 从 {@code ActivityManager.RecentTaskInfo} 里读任务 id。 */
    private static int recentTaskIdOf(Object recentTask) {
        try {
            return XposedHelpers.getIntField(recentTask, "taskId");
        } catch (Throwable ignored) {
        }
        try {
            return XposedHelpers.getIntField(recentTask, "id");
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** 从 {@code ActivityManager.RecentTaskInfo} 里读根 Intent 的包名。 */
    private static String basePackageOf(Object recentTask) {
        try {
            Object intent = XposedHelpers.getObjectField(recentTask, "baseIntent");
            if (intent instanceof android.content.Intent) {
                android.content.ComponentName cn = ((android.content.Intent) intent).getComponent();
                if (cn != null) {
                    return cn.getPackageName();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Context appContext() {
        if (sContext != null) {
            return sContext;
        }
        // 兜底：ActivityThread.currentApplication()（模块的 xposed-stub 里没有 AndroidAppHelper）
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
            if (app instanceof Context) {
                sContext = (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return sContext;
    }

    // ============================ 桌面界面 ============================

    /**
     * 在 {@code LauncherActivity.onCreate} 之后把叠加层藏掉。
     *
     * <p>inflate 是在 onCreate 里同步做的，所以 after 就能拿到；
     * 但 {@code LauncherStarter} 之类可能在之后异步再往容器里加东西，
     * 所以再补一次延迟隐藏。
     */
    private static void hookHomeOverlay(ClassLoader cl) {
        // 作业帮那版才有这个 Activity；换成 AOSP 原生 launcher 后类不存在，
        // 桌面本来就是原生，没什么可摘的。
        try {
            XposedHelpers.findClass(CLS_HOME, cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: no zyb LauncherActivity, skip home overlay");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(CLS_HOME, cl, "onCreate",
                    Bundle.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                final Activity activity = (Activity) param.thisObject;
                                if (!launcherEnabled(activity)) {
                                    return;
                                }
                                hideOverlay(activity);
                                activity.getWindow().getDecorView().postDelayed(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                try {
                                                    hideOverlay(activity);
                                                } catch (Throwable ignored) {
                                                }
                                            }
                                        }, 1500L);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: home overlay: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: home overlay hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: home overlay hook failed: " + t);
        }
    }

    private static void hideOverlay(Activity activity) {
        View root = activity.getWindow().getDecorView();
        int hidden = 0;
        for (String name : OVERLAY_IDS) {
            int id = activity.getResources().getIdentifier(name, "id", PKG);
            if (id == 0) {
                continue;
            }
            View v = root.findViewById(id);
            if (v != null && v.getVisibility() != View.GONE) {
                v.setVisibility(View.GONE);
                hidden++;
            }
        }
        if (hidden > 0) {
            XposedBridge.log("SettingsEnhance: home overlay hidden=" + hidden);
        }
    }

    // ============================== 开关 ==============================

    private static boolean recentsEnabled(Context ctx) {
        int v = Config.sysInt(ctx, "se_native_recents", -1);
        if (v >= 0) {
            return v == 1;
        }
        Config.refresh(ctx);
        return Config.nativeRecents;
    }

    private static boolean launcherEnabled(Context ctx) {
        int v = Config.sysInt(ctx, "se_native_launcher", -1);
        if (v >= 0) {
            return v == 1;
        }
        Config.refresh(ctx);
        return Config.nativeLauncher;
    }

    /** 「LineageOS 对齐窗口」：大卡居中、小卡贴左，滑到最后一个就停。 */
    private static boolean losAlign(Context ctx) {
        // computeMinScroll / computeMaxScroll 在滚动过程中会被反复调用，
        // 每次都去 ContentResolver 查一遍设置太重，缓存两秒。
        long now = android.os.SystemClock.uptimeMillis();
        if (sAlignStamp != 0L && now - sAlignStamp < 2000L) {
            return sAlignValue;
        }
        int v = Config.sysInt(ctx, "se_los_align", -1);
        boolean value;
        if (v >= 0) {
            value = v == 1;
        } else {
            Config.refresh(ctx);
            value = Config.losAlign;
        }
        sAlignValue = value;
        sAlignStamp = now;
        return value;
    }

    /**
     * 当前是不是横屏。
     *
     * <p>读不到就按横屏处理 —— 这台机器桌面是横屏锁定的，横屏是常态，
     * 万一取不到值，退回原行为比乱改安全。
     */
    private static boolean isLandscape(Context ctx) {
        if (ctx == null) {
            return true;
        }
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            return dm.widthPixels >= dm.heightPixels;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 网格多任务是不是开着。<b>只看开关，与方向无关。</b>
     *
     * <p>认大卡、压网格进度、接管长按这些是「网格能跑起来」的必需品，
     * 竖屏也要留着，所以它们用这个门禁。
     */
    private static boolean gridActive(Context ctx) {
        return ctx != null && losAlign(ctx);
    }

    /**
     * 横屏专属的几何。
     *
     * <p>{@code contentScrollRange} / {@code clampScroll} / {@code alignToFocused}
     * 只算 X 轴、并且假定「大卡永远贴右边缘」，竖屏下算出来的边界不可信，
     * 一夹就把整排卡甩出屏幕。所以竖屏一律让位给原生。
     */
    private static boolean gridGeom(Context ctx) {
        return gridActive(ctx) && isLandscape(ctx);
    }

    /**
     * 分屏是不是开着（实验性功能，默认关）。
     *
     * <p>这套 ROM 的 split-select 状态机是残的：进去之后 RootTask 会卡在
     * {@code mode=split-screen-*} 上退不出来，只能重启设备。所以做成实验性开关，
     * 默认不显示「拆分」按钮和长按菜单里的左右分屏。
     */
    private static boolean splitExperiment(Context ctx) {
        long now = android.os.SystemClock.uptimeMillis();
        if (sSplitStamp != 0L && now - sSplitStamp < 2000L) {
            return sSplitValue;
        }
        int v = Config.sysInt(ctx, "se_split_exp", -1);
        boolean value;
        if (v >= 0) {
            value = v == 1;
        } else {
            Config.refresh(ctx);
            value = Config.splitExperiment;
        }
        sSplitValue = value;
        sSplitStamp = now;
        return value;
    }

    /** 分屏落位：0 = 左/上，1 = 右/下。 */
    private static int splitSide(Context ctx) {
        int v = Config.sysInt(ctx, "se_split_side", -1);
        if (v >= 0) {
            return v == Config.SPLIT_LEFT ? Config.SPLIT_LEFT : Config.SPLIT_RIGHT;
        }
        Config.refresh(ctx);
        return Config.splitSide == Config.SPLIT_LEFT
                ? Config.SPLIT_LEFT : Config.SPLIT_RIGHT;
    }
}
