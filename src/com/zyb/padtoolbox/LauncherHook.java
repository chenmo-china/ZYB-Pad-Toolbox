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

    /**
     * 资源包名：Resources.getIdentifier 的第三个参数必须传 resources.arsc 里
     * 记录的包名，也就是编译时的 package（{@code com.android.launcher3}）。
     *
     * <p><b>不能</b>用宿主当前 applicationId 代替：改包名共存版
     * （{@code com.zyb.pad.launcher3}）只重写了 manifest 的 package，
     * resources.arsc 的包名还是原来的 {@code com.android.launcher3}。
     * 传宿主包名会全部查不到（返回 0）。
     */
    private static volatile String sResPkg = PKG;

    /** 宿主桌面的 applicationId（原版 com.android.launcher3 / 共存版 com.zyb.pad.launcher3）。 */
    private static volatile String sHostPkg = PKG;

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

    /**
     * 判断宿主是不是作业帮桌面。
     *
     * <p>作业帮桌面伪装成 {@code com.android.launcher3}，但保留了自己的
     * {@code com.zuoyebang.iot.pad.launcher.LauncherActivity}。AOSP 原生 Quickstep
     * 没有这个类，用类是否存在就能区分，比读 versionCode 更直接。
     */
    private static boolean isZybLauncher(ClassLoader cl) {
        try {
            XposedHelpers.findClass("com.zuoyebang.iot.pad.launcher.LauncherActivity", cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void install(ClassLoader cl) {
        install(cl, PKG);
    }

    /** hostPkg 传 LoadPackageParam.packageName，兼容原版与改包名共存版。 */
    public static void install(ClassLoader cl, String hostPkg) {
        if (hostPkg != null && !hostPkg.isEmpty()) {
            // 注意：改包名共存版（com.zyb.pad.launcher3）只改了 manifest 的 package，
            // resources.arsc 里的资源包名还是编译时的 com.android.launcher3（PKG）。
            // getIdentifier(name, defType, defPackage) 认的是资源包名，传 hostPkg
            // 会全部查不到（返回 0），搜索框注入 / custom_container / header 全失效。
            // 所以 sResPkg 保持资源包名，hostPkg 仅在本文件别处做包名判断时使用。
            sHostPkg = hostPkg;
        }
        hookLauncherOrientation(cl);
        hookHomeOverlay(cl);
        hookFeatureFlags(cl);
        hookRecentsBar(cl);
        hookRecentsGrid(cl);
        hookCardAspect(cl);
        // 桌面 / 抽屉图标大小（默认 85%）：在 DeviceProfile.updateIconSize 之后缩放
        // iconSizePx / allAppsIconSizePx，格子尺寸保持原生不变，于是间距自然变大。
        hookIconScale(cl);
        // hookFocusedTaskRatio 不再安装，原因见该方法的注释：它和
        // hookLastComputedTaskSize 互相喂数据，ratio 与 side 同时带上宽度，
        // 算出来是平方关系。大卡高度统一交给 applyBigCardSize 直接写 LayoutParams。
        hookLastComputedTaskSize(cl);
        hookRecentsScroll(cl);
        hookTaskLongPress(cl);
        // 下面两个是「补偿」型 hook：作业帮桌面把图标长按弹菜单和空白长按弹菜单的
        // 代码删了，这里补回来。AOSP 原生桌面（Quickstep）这两段是完好的，
        // 再补一次会重复弹菜单，所以先认一下宿主。
        // 判别依据：只有作业帮桌面有 com.zuoyebang.iot.pad.launcher.LauncherActivity。
        if (isZybLauncher(cl)) {
            // 图标长按菜单：照 AOSP 的做法补回 Workspace.beginDragShared 里
            // 被删掉的那十几行（弹 popup + 装 preDragCondition），
            // 不去碰 ItemLongClickListener，原生拖拽流程原样保留。
            hookBeginDragShared(cl);
            hookWorkspaceBlankLongPress(cl);
            // 作业帮桌面把 resources 里的中文整包删了，只剩英文。这里把 AOSP 的
            // 官方译文接到 TextView.setText 上，图标/空白长按弹窗、微件选择器、
            // 主屏幕设置页一次全部覆盖。AOSP 桌面自带中文，不需要也不该装。
            hookGlobalLocalization(cl);
            // 深链图标查错了资源表（见 applyShortcutIcon 注释），在填充完成后按源包重载
            hookShortcutIconFix(cl);
            // 长按菜单里补一项「自由窗口」（作业帮桌面本来没有）
            hookPopupFreeform(cl);
            // 弹窗样式：小圆角 + 行间无缝 + 深色模式
            hookPopupStyle(cl);
            // 恢复「拖到顶部删除」：作业帮把 DeleteDropTarget.supportsDrop 写死成 false，
            // 放任不管的话拖动桌面图标时只有「卸载」没有「移除」。放开后顶部重新出现原生
            // 「× 移除 / 🗑 卸载」两个按钮，拖到「× 移除」只把图标从桌面拿掉（由
            // QuickstepDrawerHook 在 completeDrop 前记录，关掉「原生桌面抽屉」开关后复原）。
            hookDeleteDropTarget(cl);
            // 作业帮把 drop_target_text_size 资源写成了 73sp，顶部「移除 / 卸载」
            // 文字大得离谱；这里在 DropTargetBar.setInsets 之后统一压回 14sp。
            hookDropTargetTextSize(cl);
            // 离开原生抽屉时，作业帮主页会把 ViewPager 切回「作业辅导」页
            // （MyAppRootView.slideToSubjectTab 写死 childCount-2）；这里在切回
            // 的瞬间拦一下，并把进入抽屉前所在的页面还原。
            hookZybSubjectTabGuard(cl);
            // MyAppFragment.fragmentShow() 在 SDK==31 写死 goToState(NORMAL)，
            // 抽屉打开时被 ViewPager 页面回调触发会把抽屉当场关掉（闪一下）。
            hookMyAppFragmentGuard(cl);
            // 底部快捷栏（名师课 / 练习 / 金牌备考…）：可隐藏/排序，且切到「更多」页时始终显示
            hookDockCustom(cl);
            hookDockInMyApp(cl);
            // 原生应用抽屉：作业帮把抽屉藏起来了（include 1dp+gone、setVisibility 写死
            // GONE、onFinishInflate 没了 rebindAdapters、TransitionController 的
            // setProgress 没了位移）。这里把这几处补回去，让原生 AllApps 能显示、
            // 能长按拖动图标到桌面（见 hookNativeAllApps）。
            hookNativeAllApps(cl);
            // 应用抽屉入口/手势/返回：走原生 AllApps 状态机；原生补不出来时 AppDrawer 兜底
            hookAllAppsEntry(cl);
            hookAllAppsGesture(cl);
            hookAllAppsBack(cl);
        } else {
            XposedBridge.log("SettingsEnhance: 非作业帮桌面（AOSP 原生），"
                    + "图标/空白长按原生可用，跳过补偿 hook");
            // 原生桌面（AOSP Android 12 Launcher3）自己的 AllApps 增强：
            // 抽屉固定 5 列、右侧常显可拖滑块、顶部可见搜索框、背景透明。
            hookAospAllAppsEnhance(cl);
        }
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
                    "pagertabcontent", "id", sResPkg);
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
                    "apps_view", "id", sResPkg);
            View apps = aid == 0 ? null : root.findViewById(aid);
            if (apps != null) {
                emit("ALLAPPS class=" + apps.getClass().getName()
                        + " before vis=" + apps.getVisibility());
                apps.setVisibility(View.VISIBLE);
                int lid = root.getResources().getIdentifier(
                        "apps_list_view", "id", sResPkg);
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
                    "pagertabcontent", "id", sResPkg);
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
                    "tablayout_id", "id", sResPkg);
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
                    "pagertabcontent", "id", sResPkg);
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
            int count = taskViewCount(recents);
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
                Object tv = taskViewAt(recents, i);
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
     *       后台卡片缩一半排在左侧），就是 LineageOS 那个样子。这个开关不是自带的，
     *       原生默认 false；现在只在「LineageOS 对齐窗口」开着时覆盖为 true，
     *       关掉就强制 false 回到原生横排翻页。</li>
     * </ul>
     * 两个开关都是 {@code DebugFlag} 实例，{@code get()} 读的是 {@code mCurrentValue}，
     * 所以按实例把它掰成 true，别去改全局的 defaultValue。
     */
    private static void hookFeatureFlags(ClassLoader cl) {
        XC_MethodHook hook = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                Object key = SafeHook.field(param.thisObject, "key", "d");
                if (FLAG_SPLIT.equals(key)) {
                    if (!Boolean.TRUE.equals(param.getResult())) {
                        SafeHook.setResult(param, Boolean.TRUE);
                    }
                    return;
                }
                if (FLAG_GRID.equals(key)) {
                    // 网格多任务（大卡 + 小卡阵列）不是 AOSP 自带的：原生默认 false，
                    // 之前这里无条件掰成 true，导致「LineageOS 对齐窗口」「原生多任务」
                    // 关掉以后多任务仍是网格。改成跟随「LineageOS 对齐窗口」开关，
                    // 关掉就强制 false，回到原生横排翻页卡片。
                    boolean on;
                    Context ctx = appContext();
                    if (ctx != null) {
                        on = losAlign(ctx);
                    } else {
                        on = Config.losAlign;
                    }
                    boolean cur = Boolean.TRUE.equals(param.getResult());
                    if (cur != on) {
                        SafeHook.setResult(param, on);
                    }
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
        int count = taskViewCount(recents);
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
            Object tv = taskViewAt(recents, i);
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
                                int count = taskViewCount(rv);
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
                                Object last = taskViewAt(rv, count - 1);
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
            int count = taskViewCount(rv);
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
            Object next = taskViewAt(rv, count - 1);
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
            int count = taskViewCount(recents);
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
                target = taskViewAt(recents, count - 1);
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
            if (taskViewCount(recents) <= 1) {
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
        android.graphics.Rect r = gridSmallSize(recents);
        if (r != null && r.width() > 0 && r.height() > 0) {
            sCardRatio = r.width() / (float) r.height();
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

    // 同一帧内尺寸体检只做一次：alignToFocused 和 clampScroll 都要问，
    // 原来各算一遍、每遍还遍历两次（先找最大宽、再逐张比对）。
    private static int sSizesFrameId = -1;
    private static boolean sSizesOk;

    /** 所有可见卡片的宽度是不是都在标准尺寸上（大卡或小卡，±25%）。 */
    private static boolean allCardSizesNormal(Object recents) {
        if (sSizesFrameId == sFrameId) {
            return sSizesOk;
        }
        sSizesOk = computeCardSizesNormal(recents);
        sSizesFrameId = sFrameId;
        return sSizesOk;
    }

    private static boolean computeCardSizesNormal(Object recents) {
        int smallWidth = gridSmallWidth(recents);
        int count = taskViewCount(recents);
        if (count <= 0 || smallWidth <= 0) {
            return false;
        }
        // 一遍扫完：顺便把每张卡的宽度记下来，第二遍不用再走反射取 View。
        int[] widths = new int[count];
        int n = 0;
        int bigWidth = 0;
        for (int i = 0; i < count; i++) {
            View v = taskViewAt(recents, i);
            if (v == null || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            int width = v.getWidth();
            if (width <= 0) {
                continue;
            }
            widths[n++] = width;
            if (width > bigWidth) {
                bigWidth = width;
            }
        }
        // 大卡宽度不能用 getFocusedTaskView() 取。
        // 实测 prog=0 的中间态里，mFocusedTaskId 指向的卡还是 485 的小卡，
        // 而真正被画成 1079 大卡的是另一张 —— 拿 485 当基准，1079 就成了
        // 「异常尺寸」，整个体检直接判 false，clampScroll 于是永远不敢夹，
        // 大卡一直躺在屏幕外，用户必须左滑才看得见。
        // 所以取「所有卡里最宽的那张」，谁被画成大卡就以谁为准。
        if (n == 0 || bigWidth <= 0) {
            return false;   // 基准都拿不到，宁可不夹
        }
        for (int i = 0; i < n; i++) {
            if (!sizeLooksNormal(widths[i], bigWidth, smallWidth)) {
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
            int count = taskViewCount(recents);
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
                Object tv = taskViewAt(recents, i);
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
    // ====================== 反射方法缓存 ======================
    //
    // onLayout 每帧都要遍历所有 TaskView，而 XposedHelpers.callMethod 每次都先
    // findMethodBestMatch（把候选类的所有方法签名挨个比一遍）再 invoke。
    // 21 张卡时单帧光这一项就是上百次方法查找，实测 onLayout 能到 200ms+。
    // 这里把两个最热的调用缓存成 Method 直接 invoke，遍历开销只剩 invoke 本身。
    //
    // 只缓存 (Class, name, 参数类型) 固定、无重载歧义的方法，签名不变。

    private static Class<?> sRecentsCls;
    private static java.lang.reflect.Method sMTaskCount;
    private static java.lang.reflect.Method sMTaskAt;

    private static void ensureTaskViewMethods(Object recents) {
        Class<?> cls = recents.getClass();
        if (cls == sRecentsCls && sMTaskCount != null && sMTaskAt != null) {
            return;
        }
        java.lang.reflect.Method c = findMethodUpward(cls, "getTaskViewCount");
        java.lang.reflect.Method a = findMethodUpward(cls, "getTaskViewAt", int.class);
        if (c == null || a == null) {
            sRecentsCls = null;
            return;
        }
        c.setAccessible(true);
        a.setAccessible(true);
        sMTaskCount = c;
        sMTaskAt = a;
        sRecentsCls = cls;
    }

    /** 从 {@code cls} 往上找方法（含 private），找不到返回 null。 */
    private static java.lang.reflect.Method findMethodUpward(
            Class<?> cls, String name, Class<?>... types) {
        Class<?> k = cls;
        while (k != null) {
            try {
                return k.getDeclaredMethod(name, types);
            } catch (NoSuchMethodException ignored) {
                k = k.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 卡片数量；拿不到返回 0。 */
    private static int taskViewCount(Object recents) {
        if (recents == null) {
            return 0;
        }
        ensureTaskViewMethods(recents);
        if (sMTaskCount == null) {
            return 0;
        }
        try {
            Object r = sMTaskCount.invoke(recents);
            return r instanceof Integer ? (Integer) r : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 第 {@code i} 张卡；拿不到返回 null。 */
    private static View taskViewAt(Object recents, int i) {
        if (recents == null) {
            return null;
        }
        ensureTaskViewMethods(recents);
        if (sMTaskAt == null) {
            return null;
        }
        try {
            Object r = sMTaskAt.invoke(recents, i);
            return r instanceof View ? (View) r : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // 同一帧内「最大卡」只算一次。alignToFocused 的调用链里
    // syncCurrentPageToFocused / focusedFullyVisible / syncActionsAlpha
    // 都要问「大卡是哪张」，原来每问一次就完整遍历一遍所有卡片，
    // 21 张卡时一帧要遍历四五遍。sFrameId 由 onLayout 每帧自增。
    private static int sFrameId;
    private static int sBigFrameId = -1;
    private static View sBigView;

    private static View biggestTaskView(Object recents) {
        if (sBigFrameId == sFrameId) {
            return sBigView;
        }
        View best = null;
        int bestWidth = 0;
        try {
            int count = taskViewCount(recents);
            for (int i = 0; i < count; i++) {
                View v = taskViewAt(recents, i);
                if (v == null || v.getVisibility() != View.VISIBLE) {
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
        sBigView = best;
        sBigFrameId = sFrameId;
        return best;
    }

    /** 小卡宽度（{@code mLastComputedGridTaskSize.width()}），读不到返回 0。 */
    // mLastComputedGridTaskSize 是每帧都要读好几次的热字段，
    // XposedHelpers.getObjectField 每次都 findField，这里缓存成 Field。
    private static Class<?> sSizeCls;
    private static java.lang.reflect.Field sSizeField;

    private static android.graphics.Rect gridSmallSize(Object recents) {
        if (recents == null) {
            return null;
        }
        Class<?> cls = recents.getClass();
        if (cls != sSizeCls) {
            java.lang.reflect.Field f = null;
            Class<?> k = cls;
            while (k != null && f == null) {
                try {
                    f = k.getDeclaredField("mLastComputedGridTaskSize");
                } catch (NoSuchFieldException ignored) {
                    k = k.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
            if (f != null) {
                f.setAccessible(true);
            }
            sSizeField = f;
            sSizeCls = cls;
        }
        if (sSizeField == null) {
            return null;
        }
        try {
            Object o = sSizeField.get(recents);
            return o instanceof android.graphics.Rect ? (android.graphics.Rect) o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int gridSmallWidth(Object recents) {
        android.graphics.Rect r = gridSmallSize(recents);
        return r == null ? 0 : r.width();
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
            int count = taskViewCount(rv);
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
                                // 新的一帧：让「最大卡」这类每帧多次查询的缓存失效。
                                sFrameId++;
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
                                    int dirtyCount = taskViewCount(rv);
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
                                    int n = taskViewCount(rv);
                                    for (int i = 0; i < n; i++) {
                                        Object tv = taskViewAt(rv, i);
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
                                    sPipeCount = taskViewCount(rv);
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
            int count = taskViewCount(rv);
            sb.append(" tasks=").append(count);
            int scrollX = ((View) rv).getScrollX();
            for (int i = 0; i < count; i++) {
                Object tv = taskViewAt(rv, i);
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

    // ======================= 桌面：图标长按快捷菜单 =======================

    /**
     * 恢复应用列表（Workspace）上长按图标的快捷菜单。
     *
     * <p>现象：长按任意图标毫无反应 —— 不弹菜单，也不进入拖拽。
     *
     * <p>根因（classes4/classes5 dex 反编译确认，整条链断了三段）：
     * <ol>
     *   <li>{@code ItemLongClickListener.onWorkspaceItemLongClick(View)} 第一步就调
     *       {@code ZybLauncherBridge.canMoveForAppIcon(v)}。它对「fake app」
     *       （作业帮塞进桌面的占位图标，{@code WorkSpaceIconController.KEY_FAKE_ICON}）
     *       返回 false，于是走「{@code checkAndShowUninstallDialog} → 包名不在
     *       {@code notMoveToFolderPackageList} 就 {@code return false}」这条支路，
     *       长按当场结束。</li>
     *   <li>就算过了这一关，后面也只是 {@code beginDrag} 开始拖拽，本身不弹菜单。</li>
     *   <li>原生「松手弹快捷菜单」的入口 {@code Launcher.showItemInfoPopup} 被整个删了：
     *       全 APK 里 {@code PopupContainerWithArrow.showForIcon} 只剩
     *       {@code LauncherAccessibilityDelegate.performAction}（无障碍那条路）还在调。</li>
     * </ol>
     *
     * <p>修法：不碰拖拽（也就不动作业帮的桌面布局锁定），直接复用还活着的
     * {@code PopupContainerWithArrow.showForIcon(BubbleTextView)} 自己弹菜单。
     * 它内部先过 {@code canShow()}：图标必须是 {@code BubbleTextView} 且
     * {@code ShortcutUtil.supportsShortcuts(itemInfo)}；不满足会返回 null，
     * 这时不接管，交回原逻辑，行为与改动前完全一致（文件夹、小部件照旧）。
     *
     * <p>菜单项来自 {@code SystemShortcut.Factory}，这版 ROM 里只剩
     * {@code AppInfo}（应用信息）、{@code Widgets}（小部件）、{@code Install}，
     * 卸载/移除/壁纸那几项作业帮没保留，所以弹出来不会带它们。
     */
    /**
     * 长按菜单里的英文文案 → 中文。
     *
     * <p>这版 launcher 把中文翻译整包删了，`resources.arsc` 里
     * `string/app_info_drop_target_label` 和 `string/widget_button_text`
     * 只剩 default 的 "App info" / "Widgets"（外加 en-rXA、ar-rXB 两个伪语言），
     * 中文系统下菜单就是英文。这里按显示文字替换，不动资源表。
     */
    private static final java.util.HashMap<String, String> POPUP_LABELS =
            new java.util.HashMap<>();

    static {
        // 文案全部取自 AOSP 原生桌面 Quickstep_12.apk 的 values-zh-rCN（共 221 条），
        // 用 aapt2 dump resources 导出后生成，不是手写翻译。
        java.util.HashMap<String, String> M = POPUP_LABELS;
        M.put("%1$d wide by %2$d high", "宽 %1$d，高 %2$d");
        M.put("%1$s downloading, %2$s complete", "正在下载%1$s，已完成 %2$s");
        M.put("%1$s installing, %2$s complete", "正在安装%1$s，已完成 %2$s");
        M.put("%1$s is not allowed to make phone calls", "不允许使用“%1$s”拨打电话");
        M.put("%1$s left today", "今天还可使用 %1$s");
        M.put("%1$s waiting to install", "%1$s正在等待安装");
        M.put("%1$s wants to show %2$s slices", "“%1$s”想要显示“%2$s”图块");
        M.put("%1$s widget", "“%1$s”微件");
        M.put("%1$s widget added to home screen", "已将“%1$s”微件添加到主屏幕");
        M.put("%1$s, %2$s", "%1$s、%2$s");
        M.put("- It can read information from %1$s", "- 可以读取“%1$s”中的信息");
        M.put("- It can take actions inside %1$s", "- 可以在“%1$s”内执行操作");
        M.put("< 1 minute", "不到 1 分钟");
        M.put("Add app icons to Home screen", "将应用图标添加到主屏幕");
        M.put("Add to Home screen", "添加到主屏幕");
        M.put("Add to folder with %1$s", "添加到“%1$s”所在文件夹");
        M.put("Add to folder: %1$s", "添加到“%1$s”文件夹");
        M.put("Advanced", "高级");
        M.put("All apps", "所有应用");
        M.put("All set", "大功告成");
        M.put("All set!", "大功告成！");
        M.put("Allow", "允许");
        M.put("Allow %1$s to show %2$s slices?", "要允许“%1$s”显示“%2$s”图块吗？");
        M.put("Allow %1$s to show slices from any app", "允许“%1$s”显示任何应用的图块");
        M.put("Allow Home screen rotation", "允许旋转主屏幕");
        M.put("Allows an app to add shortcuts without user intervention.", "允许应用自行添加快捷方式。");
        M.put("Allows the app to change the settings and shortcuts in Home.", "允许应用更改主屏幕中的设置和快捷方式。");
        M.put("Allows the app to read the settings and shortcuts in Home.", "允许应用读取主屏幕中的设置和快捷方式。");
        M.put("App", "应用");
        M.put("App info", "应用信息");
        M.put("App isn't available", "应用不可用");
        M.put("App isn't installed.", "未安装该应用。");
        M.put("App suggestions", "应用建议");
        M.put("App suggestions added to empty space", "应用建议已添加到空白区域");
        M.put("App suggestions are disabled", "已停用应用建议");
        M.put("App suggestions enabled", "已启用应用建议");
        M.put("App usage settings", "应用使用设置");
        M.put("Apps list", "应用列表");
        M.put("Can't load widget", "无法加载微件");
        M.put("Cancel", "取消");
        M.put("Change settings", "更改设置");
        M.put("Change widget settings", "更改微件设置");
        M.put("Choose an app", "选择应用");
        M.put("Clear all", "全部清除");
        M.put("Clear query", "清除查询");
        M.put("Clear text from search box", "清除搜索框中的文字");
        M.put("Close", "关闭");
        M.put("Collapse", "收起");
        M.put("Conversations", "对话");
        M.put("Copy", "复制");
        M.put("Couldn't connect", "无法连接");
        M.put("Create folder with: %1$s", "创建“%1$s”文件夹");
        M.put("Decrease height", "减小高度");
        M.put("Decrease width", "减小宽度");
        M.put("Deny", "拒绝");
        M.put("Disabled %1$s", "已停用%1$s");
        M.put("Disabled by your admin", "已被您的管理员停用");
        M.put("Dismiss", "关闭");
        M.put("Don't suggest app", "不要提供应用建议");
        M.put("Done", "完成");
        M.put("Double-tap & hold to move a shortcut or use custom actions.", "点按两次并按住快捷方式即可移动该快捷方式或使用自定义操作。");
        M.put("Double-tap & hold to move a widget or use custom actions.", "点按两次并按住微件即可移动该微件或使用自定义操作。");
        M.put("Downloaded app disabled in Safe mode", "安全模式下不允许使用下载的此应用");
        M.put("Drag apps off the bottom row to get app suggestions", "将应用拖离底部，以获取应用建议");
        M.put("Easily access your most-used apps right on the Home screen. Suggestions will change based on your routines. Apps in favorites row will move to your Home screen.", "直接在主屏幕上轻松访问您最常用的应用。建议会因您的日常安排而变化，收藏行中的应用将移到主屏幕上。");
        M.put("Easily access your most-used apps right on the Home screen. Suggestions will change based on your routines. Apps on the bottom row will move up to your Home screen.", "直接在主屏幕上轻松访问您最常用的应用。系统会根据您的日常安排提供不同的建议。最下面一排中的应用会向上移动到主屏幕中。");
        M.put("Easily access your most-used apps, right on the Home screen. Suggestions will change based on your routines. Apps on the bottom row will move to a new folder.", "直接在主屏幕上轻松访问您最常用的应用。系统会根据您的日常安排提供不同的建议。最下面一排中的应用会移到新文件夹中。");
        M.put("Edit Name", "修改名称");
        M.put("Failed: %1$s", "失败：%1$s");
        M.put("Filter", "过滤器");
        M.put("Folder closed", "文件夹已关闭");
        M.put("Folder created", "文件夹已创建");
        M.put("Folder opened, %1$d by %2$d", "文件夹已打开，大小为%1$d×%2$d");
        M.put("Folder renamed to %1$s", "已将文件夹重命名为“%1$s”");
        M.put("Folder: %1$s, %2$d items", "文件夹：%1$s，%2$d 个项目");
        M.put("Folder: %1$s, %2$d or more items", "文件夹：%1$s，%2$d 个或更多项目");
        M.put("For new apps", "适用于新应用");
        M.put("Freeform", "自由窗口");
        M.put("Function+", "Fn+");
        M.put("Get app suggestions", "获取应用建议");
        M.put("Get app suggestions on favorites row of your Home screen", "在主屏幕的收藏行获取应用建议");
        M.put("Get app suggestions on the bottom row of your Home screen", "在主屏幕底部获取应用建议");
        M.put("Got it", "知道了");
        M.put("Home", "主屏幕");
        M.put("Home screen %1$d of %2$d", "主屏幕：第%1$d屏，共%2$d屏");
        M.put("Home settings", "主屏幕设置");
        M.put("Increase height", "增加高度");
        M.put("Increase width", "增加宽度");
        M.put("Install", "安装");
        M.put("Item added to folder", "项目已添加到文件夹");
        M.put("Item added to home screen", "已将项目添加到主屏幕");
        M.put("Item moved", "已移动项目");
        M.put("Item removed", "项目已移除");
        M.put("Loading apps…", "正在加载应用…");
        M.put("Make sure you don't pause before letting go.", "松开手指前，请确保不要停下来。");
        M.put("Make sure you don't swipe too close to the bottom of the screen.", "请确保滑动时手的位置不要太靠近屏幕底部。");
        M.put("Make sure you swipe from the far-right or far-left edge.", "请从最右侧或最左侧边缘开始滑动。");
        M.put("Make sure you swipe from the right or left edge to the middle of the screen and let go.", "请从右侧或左侧边缘滑动到屏幕中间位置后再松开手指。");
        M.put("Make sure you swipe straight up, then pause.", "请确保直接向上滑动，然后停住。");
        M.put("Make sure you swipe straight up.", "请确保直接向上滑动。");
        M.put("Make sure you swipe up from the bottom edge of the screen.", "请确保从屏幕底部边缘向上滑动。");
        M.put("More", "更多");
        M.put("More options", "更多选项");
        M.put("Most-used apps appear here, and change based on routines", "最常用的应用会显示在此处，显示的项目会根据日常安排而发生变化");
        M.put("Move item", "移动项目");
        M.put("Move item here", "将项目移至此处");
        M.put("Move to Home screen", "移至主屏幕");
        M.put("Move to favorites position %1$s", "移至收藏夹第 %1$s 个位置");
        M.put("Move to position %1$s", "移至第 %1$s 个位置");
        M.put("Move to row %1$s column %2$s", "移至第 %1$s 行第 %2$s 列");
        M.put("Navigate home", "转到首页");
        M.put("Navigate up", "转到上一层级");
        M.put("New home screen page", "主屏幕新页面");
        M.put("Nice!", "很好！");
        M.put("No apps found matching ", "未找到与“%1$s”相符的应用");
        M.put("No more room in the Favorites tray", "收藏栏已满");
        M.put("No recent items", "近期没有任何内容");
        M.put("No room on this Home screen", "此主屏幕上已没有空间");
        M.put("No thanks", "不用了");
        M.put("No widgets or shortcuts found", "未找到任何微件或快捷方式");
        M.put("Not set", "未设置");
        M.put("Notification access needed", "需要获取通知使用权");
        M.put("Notification dismissed", "已关闭通知");
        M.put("Notification dots", "通知圆点");
        M.put("Notifications", "通知");
        M.put("OFF", "关闭");
        M.put("ON", "开启");
        M.put("Off", "已关闭");
        M.put("On", "已开启");
        M.put("Page %1$d of %2$d", "第%1$d页，共%2$d页");
        M.put("Personal", "个人");
        M.put("Personal apps list", "个人应用列表");
        M.put("Pin", "固定");
        M.put("Pin Prediction", "固定预测的应用");
        M.put("Predicted app: %1$s", "预测的应用：%1$s");
        M.put("Recent apps", "最近用过的应用");
        M.put("Remove", "移除");
        M.put("Resize", "调整大小");
        M.put("Screenshot", "屏幕截图");
        M.put("Search", "搜索");
        M.put("Search apps", "搜索应用");
        M.put("Search for more apps", "搜索更多应用");
        M.put("Search query", "搜索查询");
        M.put("Search…", "搜索…");
        M.put("See all", "查看全部");
        M.put("Settings", "设置");
        M.put("Share", "分享");
        M.put("Share with", "分享对象");
        M.put("Share with %s", "与%s分享");
        M.put("Shortcut isn't available", "无法使用快捷方式");
        M.put("Shortcuts", "快捷方式");
        M.put("Shortcuts and notifications", "快捷方式和通知");
        M.put("Show more", "显示更多");
        M.put("Show notification dots", "显示通知圆点");
        M.put("Skip", "跳过");
        M.put("Skip navigation tutorial?", "要跳过导航教程吗？");
        M.put("Split screen", "分屏");
        M.put("Submit query", "提交查询");
        M.put("Swipe to go back", "滑动即可返回");
        M.put("Swipe to go home", "上滑可转到主屏幕");
        M.put("Swipe to switch apps", "滑动即可切换应用");
        M.put("Swipe up from the bottom of your screen. This gesture always takes you to the Home screen.", "从屏幕底部向上滑动。这个手势会一律将您转到主屏幕。");
        M.put("Swipe up to go Home", "向上滑动即可转到主屏幕");
        M.put("Tap to change widget settings", "点按即可更改微件设置");
        M.put("Tap to close folder", "点按可关闭文件夹");
        M.put("Tap to finish setup", "点按即可完成设置");
        M.put("Tap to save rename", "点按可保存新名称");
        M.put("The app for this icon isn't installed. You can remove it, or search for the app and install it manually.", "未安装此图标对应的应用。您可以移除此图标，也可以尝试搜索相应的应用并手动安装。");
        M.put("This action isn't allowed by the app or your organization", "该应用或您所在的单位不允许执行此操作");
        M.put("This app is not installed", "未安装此应用");
        M.put("This is a system app and can't be uninstalled.", "这是系统应用，无法卸载。");
        M.put("To change the sensitivity of the back gesture, go to Settings", "如要调节“返回”手势的灵敏度，请转到“设置”");
        M.put("To get info without opening apps, you can add widgets to your Home screen", "要想不打开应用就能获取信息，您可以将相应微件添加到主屏幕");
        M.put("To go back to the last screen, swipe from the left or right edge to the middle of the screen.", "如要返回上一个屏幕，请从左侧或右侧边缘滑动到屏幕中间位置。");
        M.put("To show Notification Dots, turn on app notifications for %1$s", "要显示通知圆点，请开启%1$s的应用通知功能");
        M.put("To switch between apps, swipe up from the bottom of your screen, hold, then release.", "如需在应用之间切换，请从屏幕底部向上滑动后按住，然后松开。");
        M.put("Touch & hold the widget to move it around the Home screen", "轻触并按住该微件即可将其在主屏幕上四处移动");
        M.put("Touch & hold to move a shortcut.", "轻触并按住快捷方式即可移动该快捷方式。");
        M.put("Touch & hold to move a widget.", "轻触并按住微件即可移动该微件。");
        M.put("Try again", "重试");
        M.put("Try holding the window for longer before releasing.", "请尝试按住窗口较长时间，然后再松开手指。");
        M.put("Turn off work apps", "关闭工作应用");
        M.put("Turn on work apps", "开启工作应用");
        M.put("Tutorial %1$d/%2$d", "教程 %1$d/%2$d");
        M.put("Undo", "撤消");
        M.put("Uninstall", "卸载");
        M.put("Unknown", "未知");
        M.put("Updated %1$s", "更新时间：%1$s");
        M.put("Useful info at your fingertips", "实用信息触手可及");
        M.put("Voice search", "语音搜索");
        M.put("Wallpaper & style", "壁纸和样式");
        M.put("Wallpapers", "壁纸");
        M.put("When phone is rotated", "手机旋转时");
        M.put("Widget resized to width %1$s height %2$s", "微件尺寸已调整为：宽度 %1$s，高度 %2$s");
        M.put("Widgets", "微件");
        M.put("Widgets and shortcuts aren't available", "无法使用微件和快捷方式");
        M.put("Widgets disabled in Safe mode", "安全模式下不允许使用微件");
        M.put("Widgets list", "微件列表");
        M.put("Widgets list closed", "微件列表已关闭");
        M.put("Work", "工作");
        M.put("Work apps are badged and visible to your IT admin", "工作应用带有标志，您的 IT 管理员可以看到工作应用");
        M.put("Work apps are off. Your work apps can’t send you notifications, use your battery, or access your location", "工作应用已关闭。工作应用无法向您发送通知、不能耗用电池电量，也无法获取您的位置信息");
        M.put("Work apps are paused", "工作应用已暂停");
        M.put("Work apps list", "工作应用列表");
        M.put("Work profile", "工作资料");
        M.put("You can find this later in the %1$s app", "您之后可以在“%1$s”应用中找到此教程");
        M.put("You completed the go Home gesture.", "您完成了“转到主屏幕”手势教程。");
        M.put("You completed the go Home gesture. Next up, learn how to go back.", "您完成了“转到主屏幕”手势教程。接下来了解如何返回。");
        M.put("You completed the go back gesture.", "您完成了“返回”手势教程。");
        M.put("You completed the switch apps gesture.", "您完成了“切换应用”手势教程。");
        M.put("You learned how to swipe from the right to go back. Next up, learn how to switch apps.", "您已了解如何使用“从右侧向左滑动”手势返回。接下来了解如何切换应用。");
        M.put("You learned how to use gestures. To turn off gestures, go to Settings.", "您已了解如何使用手势了。如要关闭手势，请转到“设置”。");
        M.put("Your predicted apps", "您可能想要使用的应用");
        M.put("Your work apps can’t send you notifications, use your battery, or access your location", "工作应用无法向您发送通知、不能耗用电池电量，也无法获取您的位置信息");
        M.put("You’re ready to start using your phone", "您可以开始使用手机了");
        M.put("delete", "Delete 键");
        M.put("enter", "Enter 键");
        M.put("install shortcuts", "安装快捷方式");
        M.put("read Home settings and shortcuts", "读取主屏幕设置和快捷方式");
        M.put("space", "空格键");
        M.put("write Home settings and shortcuts", "写入主屏幕设置和快捷方式");
        // Widgets 一律沿用 AOSP 的译法「微件」，和上面 Widgets list / Can't load widget
        // 等条目保持一致。别再单独覆盖成「小部件」——那会让同一个菜单里出现两种叫法。
    }

    /**
     * 把整条查表翻译装到 {@code TextView.setText} / {@code setHint} /
     * {@code View.setContentDescription} 上，覆盖桌面进程里的<b>所有</b>界面。
     *
     * <p><b>为什么不再用 {@link #localizePopup} 那种「拿到 View 再递归替换」。</b>
     * 那种做法只能处理「我们主动去遍历」的那一棵树。实际需要汉化的界面有三处：
     * 图标长按弹窗、空白长按弹窗、<b>微件选择器（WidgetsFullSheet）</b>、
     * <b>主屏幕设置页（SettingsActivity$LauncherSettingsFragment）</b>。
     * 后两个是独立 Activity / 独立浮层，生命周期和弹窗完全无关，
     * 想在弹窗的时机顺手替换根本够不着 —— 这就是之前「汉化未完成」的根因。
     *
     * <p>换成拦 setText 之后，谁渲染文案都会经过这里，一次覆盖全部界面，
     * 也不用关心各页面的 inflate 时机。
     *
     * <p><b>只钩 2 参重载。</b> {@code TextView} 里所有写文字的入口最终都收敛到
     * {@code setText(CharSequence, BufferType)}：
     * <pre>
     * setText(int resId)        → setText(getContext().getResources().getText(resId))
     * setText(CharSequence)     → setText(text, mBufferType)
     * setText(int, BufferType)  → setText(getContext().getResources().getText(resId), type)
     * </pre>
     * 只钩这一个就够，钩 1 参重载反而会在「1 参调 2 参」的链路上翻倍执行。
     *
     * <p>用反射遍历 {@code getDeclaredMethods()} 而不是
     * {@code findAndHookMethod("android.widget.TextView", ...)}：{@code BufferType}
     * 是 framework 里的嵌套类，拿模块自己的 ClassLoader 解析容易踩坑，
     * 直接从宿主 ClassLoader 拿到的方法对象最稳。
     */
    private static void hookGlobalLocalization(ClassLoader cl) {
        int hooked = 0;
        try {
            Class<?> tv = XposedHelpers.findClass("android.widget.TextView", cl);
            for (java.lang.reflect.Method m : tv.getDeclaredMethods()) {
                if (!"setText".equals(m.getName()) || m.getParameterTypes().length != 2) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt[0] != CharSequence.class) {
                    continue;
                }
                XposedBridge.hookMethod(m, new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        param.args[0] = translateText(param.args[0]);
                    }
                });
                hooked++;
            }
        } catch (Throwable t) {
            SafeHook.log("全局 setText 钩子失败: " + t);
        }

        try {
            Class<?> tv = XposedHelpers.findClass("android.widget.TextView", cl);
            XposedBridge.hookMethod(
                    tv.getDeclaredMethod("setHint", CharSequence.class), new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            param.args[0] = translateText(param.args[0]);
                        }
                    });
            hooked++;
        } catch (Throwable t) {
            SafeHook.log("setHint 钩子失败: " + t);
        }

        try {
            Class<?> v = XposedHelpers.findClass("android.view.View", cl);
            XposedBridge.hookMethod(
                    v.getDeclaredMethod("setContentDescription", CharSequence.class),
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            param.args[0] = translateText(param.args[0]);
                        }
                    });
            hooked++;
        } catch (Throwable t) {
            SafeHook.log("setContentDescription 钩子失败: " + t);
        }

        SafeHook.log("全局汉化钩子已装: " + hooked + " 个");
    }

    /**
     * plurals 资源的替换规则。
     *
     * <p>带数量的文案走 {@code Resources.getQuantityString()}，返回的是已经格式化好的
     * 成品字符串（例如 {@code "3 widgets"}），查表命中不了 —— 表里存的是
     * {@code "%1$d widgets"} 这种模板。AOSP 的 zh-rCN 里这 6 条 plurals 全都有译文，
     * 所以这里用正则把「数字 + 量词」的形式兜住。
     *
     * <p>规则只认「整个字符串就是这条数量短语」的情况（{@code matches()} 而非
     * {@code find()}），避免误伤「3 widgets available in Settings」这类长句。
     */
    private static final class PluralRule {
        final java.util.regex.Pattern pattern;
        final String replacement;

        PluralRule(String regex, String replacement) {
            this.pattern = java.util.regex.Pattern.compile(regex);
            this.replacement = replacement;
        }
    }

    private static final PluralRule[] PLURAL_RULES = {
            // plurals/widgets_count
            new PluralRule("^(\\d+) widgets?$", "$1 个微件"),
            // plurals/shortcuts_count
            new PluralRule("^(\\d+) shortcuts?$", "$1 个快捷方式"),
            // plurals/dotted_app_label
            new PluralRule("^(.+), has (\\d+) notifications?$", "$1，有 $2 个通知"),
            // plurals/abc_slice_duration_days
            new PluralRule("^(\\d+) days? ago$", "$1 天前"),
            // plurals/abc_slice_duration_min
            new PluralRule("^(\\d+) min ago$", "$1 分钟前"),
            // plurals/abc_slice_duration_years
            new PluralRule("^(\\d+) yr ago$", "$1 年前"),
    };

    /**
     * 查表把英文换成中文，查不到原样返回。
     *
     * <p>{@code o instanceof String} 先走一遍快路径：{@code setText} 是高频调用，
     * 每次 {@code toString()} 在非 String 的 CharSequence 上都会新建对象，
     * 桌面滑动时这些分配会变成 GC 压力。
     *
     * <p>正则兜底只在「表里没有 + 长度短 + 含数字」时才跑。三个条件同时成立才进正则，
     * 是因为 {@code setText} 在列表滚动时每秒能进上千次，无脑跑 6 条正则
     * 会把 UI 线程拖垮。
     */
    private static Object translateText(Object o) {
        if (!(o instanceof CharSequence)) {
            return o;
        }
        String key = o instanceof String ? (String) o : o.toString();
        String cn = POPUP_LABELS.get(key);
        if (cn != null) {
            return cn;
        }
        if (key.length() > 60 || !hasDigit(key)) {
            return o;
        }
        for (PluralRule rule : PLURAL_RULES) {
            java.util.regex.Matcher m = rule.pattern.matcher(key);
            if (m.matches()) {
                return m.replaceFirst(rule.replacement);
            }
        }
        return o;
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                return true;
            }
        }
        return false;
    }

    /** 深链行视图的类名，遍历时靠它认出来。 */
    private static final String DEEP_SHORTCUT_VIEW =
            "com.android.launcher3.shortcuts.DeepShortcutView";

    /** 图标修正成功只记一条日志，否则每次弹菜单都会刷屏。 */
    private static boolean sIconFixLogged;

    /**
     * 修正深链行的图标。
     *
     * <p><b>为什么要修。</b>这版 ROM 把 {@code ShortcutInfo} 里的 {@code iconResId}
     * 直接拿去<b>桌面自己的</b> {@code Resources} 查了。设置应用的快捷方式图标叫
     * {@code ic_shortcut_data_usage}，ID 是 {@code 0x7F08030B}；而 {@code 0x7F08xxxx}
     * 正好落在桌面 APK 自己的 drawable 段里，于是查出来是打印机、电源键这类无关图形。
     * 真机实测：WLAN 查成空白图形、流量使用情况查成打印机、电池查成电源键。
     *
     * <p>这里从 {@code DeepShortcutView.mDetail}（{@link android.content.pm.ShortcutInfo}）
     * 取回真实包名和图标资源 ID，再用<b>那个包自己的</b> {@code Resources} 加载，
     * 写回 {@code mIconView} 的背景。对所有应用的深链都生效，不是只针对设置。
     *
     * <p>字段名按 {@code mDetail} / {@code mIconView} 取，这两个名字在本机
     * {@code classes5.dex} 里用 dexdump 核对过。{@code iconResId} 在
     * {@code ShortcutInfo} 里跨版本改过名，所以两种写法都试。
     */
    private static void applyShortcutIcon(View row) {
        try {
            Object detail = XposedHelpers.getObjectField(row, "mDetail");
            if (detail == null) {
                return;
            }
            String pkg = null;
            try {
                pkg = (String) XposedHelpers.callMethod(detail, "getPackage");
            } catch (Throwable ignored) {
                // 走下面的字段兜底
            }
            if (pkg == null) {
                try {
                    pkg = (String) XposedHelpers.getObjectField(detail, "mPackageName");
                } catch (Throwable ignored) {
                    // 拿不到包名就没法定位资源表，直接放弃
                }
            }
            if (pkg == null) {
                return;
            }

            int resId = 0;
            try {
                resId = XposedHelpers.getIntField(detail, "mIconResId");
            } catch (Throwable ignored) {
                // 换下一个名字
            }
            if (resId == 0) {
                try {
                    resId = XposedHelpers.getIntField(detail, "iconResId");
                } catch (Throwable ignored) {
                    // 两个名字都没有，说明这条快捷方式是位图图标，不用管
                }
            }
            if (resId == 0) {
                return;
            }

            Object iconViewObj = XposedHelpers.getObjectField(row, "mIconView");
            if (!(iconViewObj instanceof View)) {
                return;
            }
            View iconView = (View) iconViewObj;

            android.content.Context ctx = iconView.getContext();
            android.content.res.Resources res =
                    ctx.getPackageManager().getResourcesForApplication(pkg);
            android.graphics.drawable.Drawable d;
            try {
                d = res.getDrawable(resId, null);
            } catch (Throwable t) {
                d = res.getDrawable(resId);
            }
            if (d == null) {
                return;
            }
            // 深色模式适配：设置应用的 ic_shortcut_* 是带 ?attr/colorControlNormal 着色的
            // 矢量图，跨包取出来时拿不到宿主的主题，会固定成浅色模式下的深灰，
            // 放在深色弹窗上基本看不见。这里只对矢量图按行内文字颜色重新着色 ——
            // 文字颜色本身是跟着主题走的，用它能同时保证浅色/深色下的对比度。
            // 位图和自适应图标（例如 Gmail 的彩色圆形图标）不动，否则会把原色毁掉。
            try {
                if (d instanceof android.graphics.drawable.VectorDrawable) {
                    Object bubble = XposedHelpers.getObjectField(row, "mBubbleText");
                    if (bubble instanceof android.widget.TextView) {
                        int color = ((android.widget.TextView) bubble).getCurrentTextColor();
                        d = d.mutate();
                        d.setTint(color);
                    }
                }
            } catch (Throwable ignored) {
                // 着色失败就按原样用
            }
            iconView.setBackground(d);
            if (!sIconFixLogged) {
                sIconFixLogged = true;
                SafeHook.log("深链图标已按源包重载: " + pkg + " 0x"
                        + Integer.toHexString(resId));
            }
        } catch (Throwable t) {
            SafeHook.log("深链图标修正失败: " + t);
        }
    }

    /**
     * 在 {@code DeepShortcutView.applyShortcutInfo()} 之后修图标。
     *
     * <p>这是唯一可靠的时机。{@code showForIcon()} 返回时行虽然 inflate 好了，
     * 但 {@code mDetail} 还是 null（真机 dump 已确认：那一刻 {@code bubble_text} 是空串）。
     * 而 {@code applyShortcutInfo(WorkspaceItemInfo, ShortcutInfo, PopupContainerWithArrow)}
     * 执行完，{@code mDetail} 必然已经赋值，不用靠 postDelayed 猜时间。
     *
     * <p>方法签名从本机 {@code classes5.dex} 用 dexdump 核对过。
     */
    private static void hookShortcutIconFix(ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClass(DEEP_SHORTCUT_VIEW, cl);
            int hooked = 0;
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!"applyShortcutInfo".equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        if (param.thisObject instanceof View) {
                            View row = (View) param.thisObject;
                            applyShortcutIcon(row);
                            // 深链行是异步补进来的，晚于弹窗那次统一排版，
                            // 这里重新排一次：新行要接上末行的直角/圆角，行数也变了
                            restyleOwningPopup(row);
                        }
                    }
                });
                hooked++;
            }
            SafeHook.log("深链图标修正钩子: " + hooked + " 个");
        } catch (Throwable t) {
            SafeHook.log("深链图标修正钩子安装失败: " + t);
        }
    }

    // ======================= 长按菜单：自由窗口 =======================

    /** 我们自己插进去的「自由窗口」行标记，用来防止重复插入。 */
    private static final String TAG_FREEFORM = "settingsenhance_freeform";

    /** 菜单里的显示名。 */
    private static final String FREEFORM_LABEL = "自由窗口";

    /** 新开窗口时占屏幕的比例（沿用 AOSP 任务菜单里自由窗口的大致尺寸）。 */
    private static final float FREEFORM_W_RATIO = 0.62f;
    private static final float FREEFORM_H_RATIO = 0.72f;

    /**
     * 给图标的弹出菜单加一项「自由窗口」。
     *
     * <p><b>为什么钩 {@code onInflationComplete} 而不是 {@code show()}。</b>
     * 图标的弹出菜单走的不是 {@code ArrowPopup.show()}，而是
     * {@code PopupContainerWithArrow.populateAndShow()} 末尾的
     * {@code reorderAndShow(int)}（dexdump 核对过：全 dex 里
     * {@code ArrowPopup.show()} 只有一个调用点，在空白长按的
     * {@code OptionsPopupView} 里）。两条路径的顺序都是：
     * <pre>
     * setupForDisplay();                   // addView + orientAboutObject()
     * reverseOrder(i);                     // 按对齐方向翻转行序
     * onInflationComplete(true);           // ← 这里插
     * assignMarginsAndBackgrounds(this);   // 给每个子行配背景 + 间距
     * addArrow();
     * animateOpen();
     * </pre>
     * 插在 {@code reverseOrder} 之后，行序不会被翻；插在
     * {@code assignMarginsAndBackgrounds} 之前，新行的背景和边距由原生代码配好。
     *
     * <p>唯一的副作用是位置：{@code orientAboutObject()} 在 {@code setupForDisplay}
     * 里就按当时的测量高度算完了，多一行会顶出屏幕上沿。这个交给
     * {@link #stylePopupRows} 结尾那次重排补回来。
     */
    private static void hookPopupFreeform(ClassLoader cl) {
        try {
            Class<?> popup = XposedHelpers.findClass(
                    "com.android.launcher3.popup.PopupContainerWithArrow", cl);
            Class<?> decl = declaringClass(popup, "onInflationComplete", boolean.class);
            if (decl == null) {
                SafeHook.log("自由窗口：找不到 onInflationComplete，跳过");
                return;
            }
            XposedHelpers.findAndHookMethod(decl, "onInflationComplete", boolean.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (param.thisObject == null) {
                                return;
                            }
                            // 只有图标的弹出菜单才加；OptionsPopupView 之类不走这里
                            if (!"com.android.launcher3.popup.PopupContainerWithArrow"
                                    .equals(param.thisObject.getClass().getName())) {
                                return;
                            }
                            injectFreeformRow(param.thisObject);
                        }
                    });
            SafeHook.log("自由窗口菜单项已安装");
        } catch (Throwable t) {
            SafeHook.log("自由窗口菜单项安装失败: " + t);
        }
    }

    /**
     * 真正把「自由窗口」这一行塞进菜单。
     *
     * <p>只对能启动的图标生效：文件夹、小部件、还在下载的图标在
     * {@code ItemInfo.getIntent()} 上都拿不到 Intent，插了也是死项，直接不插。
     */
    private static void injectFreeformRow(Object popup) {
        if (!(popup instanceof View)) {
            return;
        }
        View popupView = (View) popup;
        Context ctx = popupView.getContext();

        Object iconObj = null;
        try {
            iconObj = XposedHelpers.getObjectField(popup, "mOriginalIcon");
        } catch (Throwable ignored) {
            // 字段名对不上就算了，下面没图标也插不了
        }
        if (!(iconObj instanceof View)) {
            return;
        }
        Object item = ((View) iconObj).getTag();
        if (item == null) {
            return;
        }
        android.content.Intent intent = null;
        try {
            Object r = XposedHelpers.callMethod(item, "getIntent");
            if (r instanceof android.content.Intent) {
                intent = (android.content.Intent) r;
            }
        } catch (Throwable ignored) {
            // 没有 getIntent() 说明不是可启动项
        }
        if (intent == null) {
            return;
        }

        ViewGroup container = freeformContainer(popup, popupView, ctx);
        if (container == null) {
            return;
        }
        if (container.findViewWithTag(TAG_FREEFORM) != null) {
            return;   // 已经插过了
        }

        int layoutId = ctx.getResources().getIdentifier("system_shortcut", "layout", sResPkg);
        if (layoutId == 0) {
            SafeHook.log("自由窗口：找不到 system_shortcut 布局");
            return;
        }

        View row = null;
        try {
            // 用带下标的那个重载，插到第 0 位 —— 深链容器里它上面就是「微件」，
            // 这样「应用信息 / 微件 / 自由窗口 / 各应用的深链」顺序才顺。
            Object r = XposedHelpers.callMethod(popup, "inflateAndAdd", layoutId, container, 0);
            if (r instanceof View) {
                row = (View) r;
            }
        } catch (Throwable t) {
            SafeHook.log("自由窗口：inflate 失败 " + t);
        }
        if (row == null) {
            return;
        }

        android.widget.TextView bubble = null;
        View iconView = null;
        try {
            Object r = XposedHelpers.callMethod(row, "getBubbleText");
            if (r instanceof android.widget.TextView) {
                bubble = (android.widget.TextView) r;
            }
        } catch (Throwable ignored) {
            // 下面两个都拿不到就把这行撤掉
        }
        try {
            Object r = XposedHelpers.callMethod(row, "getIconView");
            if (r instanceof View) {
                iconView = (View) r;
            }
        } catch (Throwable ignored) {
            // 同上
        }
        if (bubble == null || iconView == null) {
            container.removeView(row);
            SafeHook.log("自由窗口：布局不是 DeepShortcutView，已撤掉");
            return;
        }

        bubble.setText(FREEFORM_LABEL);
        // 图标颜色取行内文字颜色：文字本身跟着主题走，浅色/深色下都不会糊在背景里
        int color = bubble.getCurrentTextColor();
        if (color == 0) {
            color = 0xFF202124;
        }
        iconView.setBackground(new FreeformGlyph(color));
        row.setTag(TAG_FREEFORM);

        final Object fPopup = popup;
        final Context fCtx = ctx;
        final android.content.Intent fIntent = new android.content.Intent(intent);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 先把菜单关掉再起窗口，否则小窗会顶在菜单下面
                try {
                    XposedHelpers.callMethod(fPopup, "close", false);
                } catch (Throwable ignored) {
                    // 关不掉也不影响启动，用户点空白处同样能收起来
                }
                launchInFreeform(fCtx, fIntent);
            }
        });
        // 这一行不支持拖动换位，别让它进拖拽流程
        row.setLongClickable(false);
        // 关键：只把容器自己设成 VISIBLE 不够。真机日志实测
        // {@code container=LinearLayout vis=0 n=2 parentVis=4} —— 行插进去了、
        // 容器也是可见的，但容器的<b>父</b>容器是 INVISIBLE，整行照样不显示。
        // updateHiddenShortcuts() 在行加进来之前就按「空容器」把它藏掉了，
        // 所以要把从容器到弹窗根这一路的可见性都放开。
        showUpTo(container, popupView);
        SafeHook.log("自由窗口：已插入 " + intent + " container="
                + container.getClass().getSimpleName()
                + " n=" + container.getChildCount());
    }

    /** 从 {@code v} 一路往上到 {@code top}（不含），把沿途的可见性都放开。 */
    private static void showUpTo(View v, View top) {
        View p = v;
        while (p != null && p != top) {
            if (p.getVisibility() != View.VISIBLE) {
                p.setVisibility(View.VISIBLE);
            }
            ViewParent parent = p.getParent();
            p = parent instanceof View ? (View) parent : null;
        }
    }

    /**
     * 找放行的容器。
     *
     * <p><b>不能插 {@code mWidgetContainer}。</b>那是「微件」那一行所在的容器，
     * 它是个<b>横向</b> LinearLayout（真机实测：插进去之后「微件」和「自由窗口」
     * 会各占一半宽度并排挤在一行里）。真正纵向排列的是
     * {@code mDeepShortcutContainer}，也就是 {@code deep_shortcuts_container}，
     * 深链快捷方式一行一个都排在里面。
     */
    private static ViewGroup freeformContainer(Object popup, View popupView, Context ctx) {
        try {
            Object c = XposedHelpers.getObjectField(popup, "mDeepShortcutContainer");
            if (c instanceof ViewGroup) {
                return (ViewGroup) c;
            }
        } catch (Throwable ignored) {
            // 换 id 兜底
        }
        int id = ctx.getResources().getIdentifier("deep_shortcuts_container", "id", sResPkg);
        if (id != 0) {
            View v = popupView.findViewById(id);
            if (v instanceof ViewGroup) {
                return (ViewGroup) v;
            }
        }
        return null;
    }

    /**
     * 把目标应用放进一个自由窗口。
     *
     * <p>分两种情况，顺序不能反：
     * <ol>
     *   <li><b>已经有任务</b>：必须走 {@code startActivityFromRecents(taskId, options)}。
     *       这时 {@code options} 里的窗口模式才会真正落到那个任务上；如果直接
     *       {@code startActivity}，系统只把老任务提到前台，还是全屏，看着像没生效。</li>
     *   <li><b>没有任务</b>：才用 {@code startActivity(intent, options)} 新开一个。</li>
     * </ol>
     * 窗口模式常量 {@link #WM_FREEFORM}，和设备上「小窗置顶」用的是同一个。
     */
    private static void launchInFreeform(Context ctx, android.content.Intent intent) {
        String pkg = intent.getPackage();
        if (pkg == null && intent.getComponent() != null) {
            pkg = intent.getComponent().getPackageName();
        }
        android.graphics.Rect bounds = freeformBounds(ctx);

        if (pkg != null) {
            List<?> tasks = recentTaskList();
            if (tasks != null) {
                for (int i = 0; i < tasks.size(); i++) {
                    Object t = tasks.get(i);
                    if (t == null || !pkg.equals(basePackageOf(t))) {
                        continue;
                    }
                    int id = recentTaskIdOf(t);
                    if (id >= 0 && startTaskFreeform(id, bounds)) {
                        SafeHook.log("自由窗口：复用任务 #" + id + " " + pkg);
                        return;
                    }
                }
            }
        }
        try {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            XposedHelpers.callMethod(opts, "setLaunchWindowingMode", WM_FREEFORM);
            if (bounds != null) {
                opts.setLaunchBounds(bounds);
            }
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent, opts.toBundle());
            SafeHook.log("自由窗口：新开 " + pkg);
        } catch (Throwable t) {
            SafeHook.log("自由窗口启动失败: " + t);
        }
    }

    /** 按自由窗口模式从最近任务里拉起指定任务；成功返回 true。 */
    private static boolean startTaskFreeform(int taskId, android.graphics.Rect bounds) {
        try {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            XposedHelpers.callMethod(opts, "setLaunchWindowingMode", WM_FREEFORM);
            if (bounds != null) {
                opts.setLaunchBounds(bounds);
            }
            Class<?> atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", null);
            Object atm = XposedHelpers.callStaticMethod(atmClass, "getService");
            Object r = XposedHelpers.callMethod(atm, "startActivityFromRecents",
                    taskId, opts.toBundle());
            // START_SUCCESS == 0
            if (r instanceof Integer && (Integer) r == 0) {
                return true;
            }
            SafeHook.log("自由窗口 startFromRecents r=" + r);
        } catch (Throwable t) {
            SafeHook.log("自由窗口 startFromRecents: " + t);
        }
        return false;
    }

    /** 居中、占屏幕约六成宽七成高的窗口区域。 */
    private static android.graphics.Rect freeformBounds(Context ctx) {
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int w = (int) (dm.widthPixels * FREEFORM_W_RATIO);
            int h = (int) (dm.heightPixels * FREEFORM_H_RATIO);
            int x = (dm.widthPixels - w) / 2;
            int y = (dm.heightPixels - h) / 2;
            return new android.graphics.Rect(x, y, x + w, y + h);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 「自由窗口」图标：一个圆角外框 + 右下角一个实心小窗。
     *
     * <p>不用资源图标：桌面 APK 里没有现成的自由窗口图形，最接近的
     * {@code ic_split_screen} 是分屏的竖切图，语义不对。这里按 Material 的
     * picture-in-picture 造型手绘，边长按视图尺寸等比缩放（1 单位 = 1/24 边长），
     * 所以换分辨率不会变形。
     */
    private static final class FreeformGlyph extends Drawable {
        private final int mColor;

        FreeformGlyph(int color) {
            mColor = color;
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float u = Math.min(b.width(), b.height()) / 24f;
            float w = 19f * u;
            float h = 14f * u;
            float x = b.left + (b.width() - w) / 2f;
            float y = b.top + (b.height() - h) / 2f;
            android.graphics.Paint p = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(mColor);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(1.8f * u);
            float r = 2.6f * u;
            canvas.drawRoundRect(x, y, x + w, y + h, r, r, p);

            p.setStyle(android.graphics.Paint.Style.FILL);
            float iw = 8f * u;
            float ih = 6f * u;
            float ix = x + w - iw - 2.4f * u;
            float iy = y + h - ih - 2.4f * u;
            canvas.drawRoundRect(ix, iy, ix + iw, iy + ih, 1.2f * u, 1.2f * u, p);
        }

        @Override
        public void setAlpha(int alpha) {
            // 单色图形，整体透明度由宿主控制，这里不需要单独处理
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            // 同上
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    // ======================= 长按菜单：圆角方形 =======================

    /**
     * 菜单每一行的圆角半径（dp）。
     *
     * <p>原生是「两端全圆的药丸」：{@code assignMarginsAndBackgrounds} 给首行配
     * {@code mRoundedTop}、末行配 {@code mRoundedBottom}，圆角直接取行高的一半。
     * 这里统一改成小圆角方形，视觉上和设置页那些卡片一致。
     */
    private static final float POPUP_CORNER_DP = 12f;

    /** 夜间模式下行的底色（Material 深色面板色）。 */
    private static final int NIGHT_ROW_COLOR = 0xFF303134;

    /** 夜间模式下文字与图标色。 */
    private static final int NIGHT_TEXT_COLOR = 0xFFE8EAED;

    /**
     * 把一行的药丸背景改成小圆角矩形。
     *
     * <p>不换 drawable，只改它的圆角：{@code assignMarginsAndBackgrounds} 结尾会跑
     * 一段颜色动画（{@code setChildColor}），换掉 drawable 等于把动画对象丢了，
     * 颜色会停在中间帧。原地 {@code setCornerRadii} 就只动形状，颜色照旧。
     *
     * <p>{@code mutate()} 必须先调：各行背景都是 {@code getConstantState().newDrawable()}
     * 造出来的，共享同一个 state，不 mutate 会把所有行一起改（结果一样但语义不清）。
     */
    private static void applyRowCorner(View row, float[] radii) {
        if (row == null) {
            return;
        }
        try {
            Drawable bg = row.getBackground();
            if (!(bg instanceof android.graphics.drawable.GradientDrawable)) {
                return;
            }
            bg.mutate();
            ((android.graphics.drawable.GradientDrawable) bg).setCornerRadii(radii);
        } catch (Throwable ignored) {
            // 个别行的背景不是 GradientDrawable（比如资源图），保持原样
        }
    }

    /**
     * 在弹窗<b>显示出来之前</b>就把样式改好，避免「先看到药丸、再跳成圆角方形」的闪动。
     *
     * <p>{@code assignMarginsAndBackgrounds} 是 {@code show()} / {@code reorderAndShow()}
     * 里给每行配背景的那一步，紧跟着才是 {@code addArrow()} 和 {@code animateOpen()}。
     * 在它之后立刻改圆角，改的是还没淡入的视图，用户看不到中间态。
     *
     * <p>之前只在弹窗弹出后 {@code postDelayed(80ms)} 改，所以会先亮一帧原生药丸
     * 再跳成新样式，看起来就是「闪一下」。
     */
    private static void hookPopupStyle(ClassLoader cl) {
        try {
            Class<?> arrow = XposedHelpers.findClass("com.android.launcher3.popup.ArrowPopup", cl);
            Class<?> decl = declaringClass(arrow, "assignMarginsAndBackgrounds", ViewGroup.class);
            if (decl == null) {
                SafeHook.log("菜单样式：找不到 assignMarginsAndBackgrounds，跳过");
                return;
            }
            XposedHelpers.findAndHookMethod(decl, "assignMarginsAndBackgrounds",
                    ViewGroup.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            Object self = param.thisObject;
                            if (self instanceof View) {
                                stylePopupRows(self, (View) self);
                            }
                        }
                    });
            SafeHook.log("菜单样式钩子已安装");

            // 出屏兜底。原生 orientAboutObject() 是在 show() 里调用的，
            // 而它算位置时「自由窗口」那行还没插进来，菜单比它以为的高一截，
            // 贴着屏幕上下沿时就会顶出去（设置那个 6 项菜单顶得最明显）。
            // 这里在 orient 之后再量一次实际位置拉回来。
            try {
                Class<?> oc = declaringClass(arrow, "orientAboutObject");
                if (oc != null) {
                    XposedHelpers.findAndHookMethod(oc, "orientAboutObject", new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            final Object self = param.thisObject;
                            if (!(self instanceof View)) {
                                return;
                            }
                            final View v = (View) self;
                            v.post(new Runnable() {
                                @Override
                                public void run() {
                                    placePopupOnScreen(self, v);
                                }
                            });
                        }
                    });
                    SafeHook.log("菜单出屏兜底已安装");
                } else {
                    SafeHook.log("菜单出屏兜底：找不到 orientAboutObject");
                }
            } catch (Throwable t) {
                SafeHook.log("菜单出屏兜底安装失败: " + t);
            }

            // animateOpen 是整套流程的最后一步（此时 addArrow / 定位 / 行插入
            // 全都做完了），在这里做最后一次校正，用户看到的第一帧就是对的。
            try {
                Class<?> ac = declaringClass(arrow, "animateOpen");
                if (ac != null) {
                    XposedHelpers.findAndHookMethod(ac, "animateOpen", new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            Object self = param.thisObject;
                            if (self instanceof View) {
                                placePopupOnScreen(self, (View) self);
                            }
                        }
                    });
                    SafeHook.log("菜单最终定位校正已安装");
                }
            } catch (Throwable t) {
                SafeHook.log("菜单最终定位校正安装失败: " + t);
            }
        } catch (Throwable t) {
            SafeHook.log("菜单样式钩子安装失败: " + t);
        }
    }

    // ==================== 原生桌面尺寸 / 抽屉壁纸 / 页面还原 状态 ====================

    /** 进入原生抽屉前主页 ViewPager 所在页面；-1 表示没有记录。 */
    private static int sPagerSavedIndex = -1;
    /** 离开抽屉后的一小段时间内，拦截 MyAppRootView 自动切回学科 tab。 */
    private static long sPagerGuardUntil = 0L;
    /** 抽屉打开时铺在 apps_view 下面的系统壁纸 View。 */
    private static View sDrawerWallpaper;

    private static int clampPct(int v, int min, int max) {
        if (v < min) {
            return min;
        }
        if (v > max) {
            return max;
        }
        return v;
    }

    /** 当前进程的 Application Context（DeviceProfile 钩子里拿不到 Context 时用）。 */
    private static Context currentAppContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                Object a2 = at.getMethod("getApplication").invoke(thread);
                if (a2 instanceof Context) {
                    return (Context) a2;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 桌面 / 抽屉图标大小缩放（默认 85%）。
     *
     * <p>在 {@code DeviceProfile.updateIconSize(float, Resources)} 之后改：
     * <ul>
     *   <li>{@code iconSizePx}：桌面 / 热座 / 文件夹预览的基准图标尺寸；</li>
     *   <li>{@code allAppsIconSizePx}：抽屉网格图标尺寸；</li>
     *   <li>{@code BaseIconFactory.workSpaceIconSize}：图标位图生成尺寸（同步改，
     *       否则图标还是按旧尺寸生成再被缩着画，会发虚）。</li>
     * </ul>
     * 单元格（cellWidthPx/cellHeightPx/allAppsCellHeightPx）是在原尺寸下算好的，
     * 这里<b>不动</b>他们 —— 图标变小而格子不变，间距自然就变大了。
     */
    private static void hookIconScale(final ClassLoader cl) {
        try {
            Class<?> dp = XposedHelpers.findClass("com.android.launcher3.DeviceProfile", cl);
            XposedHelpers.findAndHookMethod(dp, "updateIconSize", float.class,
                    android.content.res.Resources.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Context ctx = currentAppContext();
                                if (ctx == null) {
                                    return;
                                }
                                int ws = Config.sysInt(ctx, "se_icon_scale",
                                        Config.ICON_SCALE_DEFAULT);
                                int dr = Config.sysInt(ctx, "se_drawer_icon_scale",
                                        Config.ICON_SCALE_DEFAULT);
                                ws = clampPct(ws, 50, 150);
                                dr = clampPct(dr, 50, 150);
                                Object self = param.thisObject;
                                if (ws != 100) {
                                    int old = XposedHelpers.getIntField(self, "iconSizePx");
                                    int nw = Math.max(1, Math.round(old * ws / 100f));
                                    XposedHelpers.setIntField(self, "iconSizePx", nw);
                                    try {
                                        Class<?> bif = XposedHelpers.findClassIfExists(
                                                "com.android.launcher3.icons.BaseIconFactory", cl);
                                        if (bif != null) {
                                            XposedHelpers.setStaticIntField(
                                                    bif, "workSpaceIconSize", nw);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    try {
                                        XposedHelpers.callMethod(self,
                                                "updateHotseatIconSize", nw);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                if (dr != 100) {
                                    int oldA = XposedHelpers.getIntField(
                                            self, "allAppsIconSizePx");
                                    XposedHelpers.setIntField(self, "allAppsIconSizePx",
                                            Math.max(1, Math.round(oldA * dr / 100f)));
                                }
                                SafeHook.log("图标缩放: 桌面 " + ws + "% -> iconSizePx="
                                        + XposedHelpers.getIntField(self, "iconSizePx")
                                        + " 抽屉 " + dr + "% -> allAppsIconSizePx="
                                        + XposedHelpers.getIntField(self, "allAppsIconSizePx"));
                                // 拖放条高度：作业帮把 dynamic_grid_drop_target_size 从原生 52dp
                                // 改成 100dp，导致「移除/卸载」按钮被拉成 80dp 高的方块。
                                // 改回原生 52dp，按钮才能是扁药丸。
                                try {
                                    int barPx = Math.round(
                                            52f * ctx.getResources().getDisplayMetrics().density);
                                    XposedHelpers.setIntField(self,
                                            "dropTargetBarSizePx", barPx);
                                } catch (Throwable ignored) {
                                }
                            } catch (Throwable t) {
                                SafeHook.log("图标缩放失败: " + t);
                            }
                        }
                    });
            SafeHook.log("图标大小 hook 已挂上（默认桌面/抽屉 85%）");
        } catch (Throwable t) {
            SafeHook.log("图标大小 hook 失败: " + t);
        }
    }

    /**
     * 把顶部「× 移除 / 🗑 卸载」文字压回 14sp。
     *
     * <p>作业帮把 {@code dimen/drop_target_text_size} 改成了 {@code 73sp}，
     * {@code DeviceProfile.dropTargetTextSizePx} 读的正是它，然后
     * {@code DropTargetBar.setInsets} 给每个 {@code ButtonDropTarget} 调
     * {@code setTextSize(0, dropTargetTextSizePx)}，字体才会大得离谱。
     */
    private static void hookDropTargetTextSize(ClassLoader cl) {
        try {
            Class<?> bar = XposedHelpers.findClass(
                    "com.android.launcher3.DropTargetBar", cl);
            XposedHelpers.findAndHookMethod(bar, "setInsets",
                    android.graphics.Rect.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object[] targets = (Object[]) XposedHelpers.getObjectField(
                                        param.thisObject, "mDropTargets");
                                if (targets == null) {
                                    return;
                                }
                                for (Object o : targets) {
                                    if (o instanceof android.widget.TextView) {
                                        shrinkDropTarget((android.widget.TextView) o);
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            SafeHook.log("删除目标文字大小已压回 14sp");
        } catch (Throwable t) {
            SafeHook.log("删除目标文字大小 hook 失败: " + t);
        }
        // 作业帮的 DropTargetBar.onLayout 把每个拖放按钮的 top 写成 dpToPx(20)，
        // bottom 仍是 measuredHeight。条高 100dp 时按钮高 80dp（方块）；条高改回原生
        // 52dp 后只剩 32dp，文字会被裁。这里在 onLayout 之后把子按钮的 top 校正回 0，
        // 高度 = 条高 52dp，配合 28dp 圆角就是原生的扁药丸。
        try {
            Class<?> bar = XposedHelpers.findClass(
                    "com.android.launcher3.DropTargetBar", cl);
            XposedHelpers.findAndHookMethod(bar, "onLayout", boolean.class,
                    int.class, int.class, int.class, int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                Object[] targets = (Object[]) XposedHelpers.getObjectField(
                                        param.thisObject, "mDropTargets");
                                if (targets == null) {
                                    return;
                                }
                                for (Object o : targets) {
                                    if (o instanceof android.view.View) {
                                        android.view.View v = (android.view.View) o;
                                        if (v.getVisibility() == android.view.View.GONE) {
                                            continue;
                                        }
                                        int h52 = Math.round(52f
                                        * v.getResources().getDisplayMetrics().density);
                                if (v.getTop() != 0 || v.getBottom() != h52) {
                                    v.layout(v.getLeft(), 0, v.getRight(), h52);
                                }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            SafeHook.log("拖放条 onLayout 校正 hook 失败: " + t);
        }
        // 图标：ButtonDropTarget 构造时把 mDrawableSize 也读成了 drop_target_text_size(73sp)，
        // setDrawable() 里 setBounds(0,0,mDrawableSize,mDrawableSize) → 图标跟文字一起变得巨大。
        // 拖拽开始时还会再 setDrawable 一次，所以也 hook 它，保证 bounds 一直是 14sp。
        try {
            Class<?> bdt = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.ButtonDropTarget", cl);
            if (bdt != null) {
                XposedHelpers.findAndHookMethod(bdt, "setDrawable", int.class, new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        if (param.thisObject instanceof android.widget.TextView) {
                            shrinkDropTarget((android.widget.TextView) param.thisObject);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            SafeHook.log("删除目标图标尺寸 hook 失败: " + t);
        }
        // 「卸载」按钮：作业帮把 SecondaryDropTarget.setupUi(UNINSTALL) 里的原生图标
        // (ic_uninstall_no_shadow，垃圾桶) 换成了灰圆底 webp，还删掉了 updateText("卸载")，
        // 拖拽时只剩一个灰点里的迷你垃圾桶、没有文字、也不成药丸。这里还原成原生：
        // 垃圾桶图标 + "卸载"文字，其余药丸样式交给 shrinkDropTarget 统一处理。
        try {
            Class<?> sec = XposedHelpers.findClass(
                    "com.android.launcher3.SecondaryDropTarget", cl);
            Class<?> del = XposedHelpers.findClass(
                    "com.android.launcher3.accessibility.LauncherAccessibilityDelegate", cl);
            final int uninstall = XposedHelpers.getStaticIntField(del, "UNINSTALL");
            XposedHelpers.findAndHookMethod(sec, "setupUi", int.class, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        if (!(param.args[0] instanceof Integer)
                                || (Integer) param.args[0] != uninstall) {
                            return;
                        }
                        android.widget.TextView tv = (android.widget.TextView) param.thisObject;
                        tv.setText("卸载");
                        tv.setContentDescription("卸载");
                        try {
                            XposedHelpers.setObjectField(tv, "mText", "卸载");
                        } catch (Throwable ignored) {
                        }
                        android.graphics.drawable.Drawable trash = makeTrashDrawable(tv);
                        if (trash != null) {
                            try {
                                XposedHelpers.setObjectField(tv, "mDrawable", trash);
                            } catch (Throwable ignored) {
                            }
                            tv.setCompoundDrawablesRelative(trash, null, null, null);
                        }
                        shrinkDropTarget(tv);
                        SafeHook.log("卸载按钮已还原原生样式（垃圾桶+卸载）");
                    } catch (Throwable t) {
                        SafeHook.log("卸载按钮样式还原失败: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            SafeHook.log("卸载按钮样式 hook 失败: " + t);
        }
    }

    /**
     * 用原生 AOSP 的 ic_uninstall_no_shadow 造型画一个垃圾桶图标（按当前主题配色）。
     * 作业帮删掉了该资源、也没法在宿主里 inflate 模块自带的 vector，所以直接用 Canvas 画：
     * 手柄 + 盖条 + 桶身描边框 + 两条竖槽，坐标系 24×24。
     */
    private static android.graphics.drawable.Drawable makeTrashDrawable(
            android.widget.TextView tv) {
        try {
            boolean dark = isWorkspaceDark(tv.getContext());
            int accent = dropTargetAccent(tv.getContext(), dark);
            return new TrashDrawable(accent);
        } catch (Throwable t) {
            SafeHook.log("构造垃圾桶图标失败: " + t);
            return null;
        }
    }

    /** 原生垃圾桶图标（ic_uninstall_no_shadow）的自绘 Drawable。 */
    private static final class TrashDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint mPaint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path mPath = new android.graphics.Path();
        private final android.graphics.RectF mRect = new android.graphics.RectF();

        TrashDrawable(int color) {
            mPaint.setColor(color);
            mPaint.setStyle(android.graphics.Paint.Style.FILL);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 24f;
            if (s <= 0f) {
                return;
            }
            canvas.save();
            canvas.translate(b.left, b.top);
            canvas.scale(s, s);
            // 手柄
            canvas.drawRect(9f, 3f, 15f, 4.6f, mPaint);
            // 盖条
            canvas.drawRoundRect(4f, 4.4f, 20f, 6.4f, 1.2f, 1.2f, mPaint);
            // 桶身描边（外框 + 内孔，even-odd）
            mPath.reset();
            mPath.setFillType(android.graphics.Path.FillType.EVEN_ODD);
            mRect.set(6f, 6f, 18f, 20f);
            mPath.addRoundRect(mRect, 2f, 2f, android.graphics.Path.Direction.CW);
            mRect.set(7.4f, 7.4f, 16.6f, 18.6f);
            mPath.addRoundRect(mRect, 1.2f, 1.2f, android.graphics.Path.Direction.CW);
            canvas.drawPath(mPath, mPaint);
            // 两条竖槽
            canvas.drawRect(9f, 8.6f, 11f, 17.4f, mPaint);
            canvas.drawRect(13f, 8.6f, 15f, 17.4f, mPaint);
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            mPaint.setColorFilter(cf);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * 把单个拖放目标（ButtonDropTarget，TextView 子类）恢复成原生 Launcher3 的药丸样式。
     *
     * <p>作业帮把 {@code drop_target_text_size} 改成 73sp，并且从
     * {@code DropTargetButtonBase} 里删掉了 padding(14dp) / drawablePadding(8dp)，
     * 还把 {@code drop_target_frame} 的 2dp 描边和 28dp 圆角改没了、把
     * {@code SecondaryDropTarget} 写死成 74dp 方块。只缩字号的话就剩一个很小的
     * 图标+文字。这里按原生参数把这四样一起还原：
     * <ul>
     *   <li>文字 16sp、图标 16sp、图文间距 8dp</li>
     *   <li>内边距 14dp（长宽恢复 wrap_content）</li>
     *   <li>28dp 圆角药丸：常态透明 + 2dp 强调色描边，selected 时填充强调色</li>
     * </ul>
     */
    private static void shrinkDropTarget(android.widget.TextView tv) {
        final float d = tv.getResources().getDisplayMetrics().density;
        try {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        } catch (Throwable ignored) {
        }
        try {
            int iconPx = Math.max(1, Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 16f,
                    tv.getResources().getDisplayMetrics())));
            try {
                XposedHelpers.setIntField(tv, "mDrawableSize", iconPx);
            } catch (Throwable ignored) {
            }
            Object dObj = XposedHelpers.getObjectField(tv, "mDrawable");
            if (dObj instanceof android.graphics.drawable.Drawable) {
                android.graphics.drawable.Drawable dr =
                        (android.graphics.drawable.Drawable) dObj;
                dr.setBounds(0, 0, iconPx, iconPx);
                tv.setCompoundDrawablesRelative(dr, null, null, null);
            }
            tv.setCompoundDrawablePadding(Math.round(8f * d));
        } catch (Throwable ignored) {
        }
        try {
            // 文字颜色也按原生 drop_target_text 走：常态=accent（浅蓝），选中=hover 文字色（黑/白）。
            // 不能用作业帮主题的 workspaceAccentColor —— 被他们改成了 #3bffffff 半透明白。
            boolean dark = isWorkspaceDark(tv.getContext());
            int accent = dropTargetAccent(tv.getContext(), dark);
            int hoverText = sysColor(tv.getContext(),
                    dark ? "system_neutral1_0" : "system_neutral1_1000",
                    dark ? 0xffffffff : 0xff000000);
            tv.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_selected}, {}},
                    new int[]{hoverText, accent}));
        } catch (Throwable ignored) {
        }
        try {
            int pad = Math.round(14f * d);
            tv.setPadding(pad, pad, pad, pad);
        } catch (Throwable ignored) {
        }
        try {
            android.view.ViewGroup.LayoutParams lp = tv.getLayoutParams();
            if (lp != null && (lp.width > 0 || lp.height > 0)) {
                lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                tv.setLayoutParams(lp);
            }
        } catch (Throwable ignored) {
        }
        try {
            boolean darkBg = isWorkspaceDark(tv.getContext());
            int accent = dropTargetAccent(tv.getContext(), darkBg);
            int radius = Math.round(28f * d);
            int stroke = Math.max(1, Math.round(2f * d));
            android.graphics.drawable.GradientDrawable normal =
                    new android.graphics.drawable.GradientDrawable();
            normal.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            normal.setColor(0x00000000);
            normal.setCornerRadius(radius);
            normal.setStroke(stroke, accent);
            android.graphics.drawable.GradientDrawable hover =
                    new android.graphics.drawable.GradientDrawable();
            hover.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            hover.setColor(accent);
            hover.setCornerRadius(radius);
            android.graphics.drawable.StateListDrawable bg =
                    new android.graphics.drawable.StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_selected}, hover);
            bg.addState(new int[0], normal);
            tv.setBackground(bg);
        } catch (Throwable ignored) {
        }
    }

    /** 当前桌面主题是不是暗色（原生 LauncherTheme.Dark 的 isWorkspaceDarkText=true）。 */
    private static boolean isWorkspaceDark(android.content.Context ctx) {
        try {
            int attr = resId(ctx, "isWorkspaceDarkText", "attr");
            if (attr != 0) {
                TypedValue v = new TypedValue();
                if (ctx.getTheme().resolveAttribute(attr, v, true)) {
                    return v.data != 0;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 按名字读 framework 里的原生颜色（system_accent1_100 等），读不到用兜底值。 */
    private static int sysColor(android.content.Context ctx, String name, int fallback) {
        try {
            int id = ctx.getResources().getIdentifier(name, "color", "android");
            if (id != 0) {
                return ctx.getColor(id);
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /**
     * 原生药丸的描边/填充/文字强调色：亮色主题 = system_accent1_100(#ffc1e8ff)，
     * 暗色主题 = system_accent2_600(#ff4e616c)。
     *
     * <p>必须直接取 framework 颜色，不能解析作业帮主题的 workspaceAccentColor：
     * 作业帮把 workspace_accent_color_light/dark 改成了 #3bffffff（23% 白），
     * 照它画出来药丸几乎透明，不是原生那种浅蓝扁药丸。
     */
    private static int dropTargetAccent(android.content.Context ctx, boolean dark) {
        return sysColor(ctx,
                dark ? "system_accent2_600" : "system_accent1_100",
                dark ? 0xff4e616c : 0xffc1e8ff);
    }

    /** fragmentShow 执行中标志：用于拦它内部同步调用的 goToState(NORMAL)。 */
    private static boolean sInMyAppFragmentShow = false;

    /**
     * 拦掉 {@code MyAppFragment.fragmentShow()} 里的 {@code goToState(NORMAL)}。
     *
     * <p>作业帮在 SDK==31 时写死：fragmentShow() 里只要当前状态不是 OVERVIEW 就
     * {@code goToState(NORMAL)}。打开抽屉时我们（或作业帮自己的手势）会切到 ViewPager
     * 的「我的应用」页（索引 count-1），ViewPager 的页面回调随即调 fragmentShow ——
     * 此时状态已经是 ALL_APPS，这一句把刚打开的抽屉当场切回 NORMAL：表现就是
     * 「上拉/下拉抽屉闪一下又关上」。只在 fragmentShow 同步执行窗口内、目标是 NORMAL
     * 时才拦，用户按返回键等其它关闭路径不受影响。
     */
    private static void hookMyAppFragmentGuard(ClassLoader cl) {
        try {
            Class<?> frag = XposedHelpers.findClass(
                    "com.zuoyebang.iot.pad.launcher.mysubject.presentation.fragment"
                            + ".MyAppFragment", cl);
            XposedHelpers.findAndHookMethod(frag, "fragmentShow", new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    sInMyAppFragmentShow = true;
                }

                @Override
                protected void safeAfter(MethodHookParam param) {
                    sInMyAppFragmentShow = false;
                }
            });
            Class<?> sm = XposedHelpers.findClass(
                    "com.android.launcher3.statemanager.StateManager", cl);
            Class<?> base = XposedHelpers.findClass(
                    "com.android.launcher3.statemanager.BaseState", cl);
            final Class<?> ls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherState", cl);
            XposedHelpers.findAndHookMethod(sm, "goToState", base, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (!sInMyAppFragmentShow) {
                        return;
                    }
                    Object normal = XposedHelpers.getStaticObjectField(ls, "NORMAL");
                    if (param.args[0] == normal) {
                        SafeHook.log("原生抽屉: 忽略 MyAppFragment.fragmentShow "
                                + "里的 goToState(NORMAL)");
                        param.setResult(null);
                    }
                }
            });
            SafeHook.log("MyAppFragment 自动回 NORMAL 守卫已挂上");
        } catch (Throwable t) {
            SafeHook.log("MyAppFragment 守卫 hook 失败: " + t);
        }
    }

    /**
     * 拦截作业帮主页的 {@code MyAppRootView.slideToSubjectTab()}。
     *
     * <p>这个方法把主页 ViewPager 切到 {@code childCount - 2}（即「作业辅导」），
     * 是作业帮处理左滑手势的兜底。抽屉收起后 {@code custom_container} 恢复
     * VISIBLE，残留的抬手事件会触发它，表现就是「返回抽屉后跳到作业辅导，
     * 而不是原来那一页」。离开抽屉的 1.5 秒内把它拦掉。
     */
    private static void hookZybSubjectTabGuard(ClassLoader cl) {
        try {
            Class<?> root = XposedHelpers.findClass(
                    "com.zuoyebang.iot.pad.launcher.mysubject.presentation.view.MyAppRootView",
                    cl);
            XposedHelpers.findAndHookMethod(root, "slideToSubjectTab", new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (SystemClock.uptimeMillis() < sPagerGuardUntil) {
                        SafeHook.log("主页切页: 忽略 slideToSubjectTab（抽屉返回还原页面中）");
                        param.setResult(null);
                    }
                }
            });
            SafeHook.log("主页切页守卫已挂上");
        } catch (Throwable t) {
            SafeHook.log("主页切页守卫 hook 失败: " + t);
        }
    }

    // ==================== 快捷栏（作业帮学习桌面底部 Dock） ====================

    /** 上次导出给工具箱的快捷栏项（base64）；没变化就不再调 provider。 */
    private static volatile String sDockItemsExported;

    /** 最近一次 fillDockContainerView 传入的完整项目列表（过滤前），供 after 导出。 */
    private static volatile java.util.List<?> sDockAllItems;

    /** 最近一次 fillDockContainerView 的宿主 fragment / scope / 原始列表：设置变更时即时重刷用。 */
    private static volatile Object sDockFragment;
    private static volatile Object sDockScope;
    private static volatile java.util.List<?> sDockOrigList;
    private static volatile boolean sDockObserverRegistered;
    private static volatile android.os.Handler sDockMainHandler;
    private static final Runnable sDockRefreshTask = new Runnable() {
        @Override
        public void run() {
            refreshDockCustom();
        }
    };

    /** DockElement 类与构造器（构造第三方应用的快捷栏项用）。 */
    private static volatile Class<?> sDockElementCls;
    private static volatile java.lang.reflect.Constructor<?> sDockElementCtor;
    private static volatile ClassLoader sDockCl;

    /** 「更多」页期间被临时借到顶层的快捷栏视图，及其原始位置（离开时还回去）。 */
    private static View sLeasedDock;
    private static ViewGroup sLeasedDockParent;
    private static int sLeasedDockIndex = -1;
    private static ViewGroup.LayoutParams sLeasedDockLp;

    /** 「更多」页（MyAppFragment）的根视图，用于判断它此刻是否还在屏幕里。 */
    private static volatile View sMyAppView;

    /**
     * 快捷栏自定义：hook {@code MySubjectK12GroupFragment.fillDockContainerView}。
     *
     * <p>作业帮把底部快捷栏（名师课 / 练习 / 金牌备考 …）的数据写死在
     * {@code DockDataSource}，按年级选一组，fragment 拿到 {@code List<DockElement>}
     * 后逐个 new {@code DockView} 塞进容器。这里在 list 进 fragment 之前做过滤
     * （隐藏项）和排序（自定义顺序），再把结果写回参数。
     *
     * <p>同时把当前实际项目（包名 + 显示名）导出给工具箱：桌面进程没有写
     * {@code Settings.System} 的权限，所以走模块 App 的 ContentProvider
     * （{@code putDockItems}），由那边用 root 写镜像键 {@code se_dock_items}。
     */
    private static void hookDockCustom(ClassLoader cl) {
        try {
            sDockCl = cl;
            Class<?> frag = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.mysubject.presentation.fragment"
                            + ".MySubjectK12GroupFragment", cl);
            if (frag == null) {
                SafeHook.log("快捷栏自定义: 找不到 MySubjectK12GroupFragment");
                return;
            }
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method m : frag.getDeclaredMethods()) {
                if ("fillDockContainerView".equals(m.getName())) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                SafeHook.log("快捷栏自定义: 找不到 fillDockContainerView");
                return;
            }
            XposedBridge.hookMethod(target, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2
                            || !(param.args[1] instanceof java.util.List)) {
                        return;
                    }
                    Context ctx = dockContext(param.thisObject);
                    if (ctx == null) {
                        return;
                    }
                    java.util.List<?> src = (java.util.List<?>) param.args[1];
                    if (src.isEmpty()) {
                        return;
                    }
                    try {
                        sDockFragment = param.thisObject;
                        sDockScope = param.args[0];
                        sDockAllItems = new java.util.ArrayList<Object>(src);
                        sDockOrigList = new java.util.ArrayList<Object>(src);
                    } catch (Throwable ignored) {
                    }
                    registerDockObserver(ctx);
                    if (!Config.sysBool(ctx, "se_dock_custom", false)) {
                        return;
                    }
                    try {
                        java.util.Set<String> hidden = splitPkgs(
                                Config.sysString(ctx, "se_dock_hidden", ""));
                        final java.util.Map<String, Integer> rank =
                                new java.util.HashMap<String, Integer>();
                        java.util.List<String> order = splitPkgList(
                                Config.sysString(ctx, "se_dock_order", ""));
                        for (int i = 0; i < order.size(); i++) {
                            rank.put(order.get(i), i);
                        }
                        java.util.List<Object> kept = new java.util.ArrayList<Object>();
                        java.util.List<Object> dividers = new java.util.ArrayList<Object>();
                        for (Object el : src) {
                            if (el == null) {
                                continue;
                            }
                            boolean divider = false;
                            try {
                                Object d = XposedHelpers.callMethod(el, "isDivider");
                                divider = Boolean.TRUE.equals(d);
                            } catch (Throwable ignored) {
                            }
                            if (divider) {
                                dividers.add(el);
                                continue;
                            }
                            String pkg = dockPkg(el);
                            if (pkg != null && hidden.contains(pkg)) {
                                continue;
                            }
                            kept.add(el);
                        }
                        // 额外添加的第三方应用（se_dock_extra）：构造 DockElement 追加进列表
                        try {
                            java.util.List<String[]> extras = parseDockPairs(base64Text(
                                    Config.sysString(ctx, "se_dock_extra", "")));
                            if (!extras.isEmpty()) {
                                java.util.Set<String> have = new java.util.HashSet<String>();
                                for (Object el : kept) {
                                    String p = dockPkg(el);
                                    if (p != null) {
                                        have.add(p);
                                    }
                                }
                                for (String[] pair : extras) {
                                    String pkg = pair[0];
                                    if (have.contains(pkg) || hidden.contains(pkg)) {
                                        continue;
                                    }
                                    Object el = newDockElement(pkg, pair[1]);
                                    if (el != null) {
                                        kept.add(el);
                                        have.add(pkg);
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            SafeHook.log("快捷栏自定义: 处理额外应用失败 " + t);
                        }
                        if (!rank.isEmpty()) {
                            java.util.Collections.sort(kept, new java.util.Comparator<Object>() {
                                @Override
                                public int compare(Object a, Object b) {
                                    String pa = dockPkg(a);
                                    String pb = dockPkg(b);
                                    int ra = pa != null && rank.containsKey(pa)
                                            ? rank.get(pa) : Integer.MAX_VALUE;
                                    int rb = pb != null && rank.containsKey(pb)
                                            ? rank.get(pb) : Integer.MAX_VALUE;
                                    return ra < rb ? -1 : (ra > rb ? 1 : 0);
                                }
                            });
                        }
                        java.util.List<Object> out = new java.util.ArrayList<Object>(kept);
                        out.addAll(dividers);
                        param.args[1] = out;
                        SafeHook.log("快捷栏自定义: 过滤排序 " + src.size()
                                + " -> " + out.size());
                    } catch (Throwable t) {
                        SafeHook.log("快捷栏自定义: 处理失败 " + t);
                    }
                }

                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        exportDockItems(dockActivity(param.thisObject), sDockAllItems);
                    } catch (Throwable ignored) {
                    }
                }
            });
            SafeHook.log("快捷栏自定义 hook 已挂上");
        } catch (Throwable t) {
            SafeHook.log("快捷栏自定义 hook 失败: " + t);
        }
    }

    /** fragment 的 activity，取不到退回当前 Application。 */
    private static Context dockContext(Object fragment) {
        try {
            Object a = XposedHelpers.callMethod(fragment, "getActivity");
            if (a instanceof Context) {
                return (Context) a;
            }
        } catch (Throwable ignored) {
        }
        return currentAppContext();
    }

    private static Activity dockActivity(Object fragment) {
        try {
            Object a = XposedHelpers.callMethod(fragment, "getActivity");
            if (a instanceof Activity) {
                return (Activity) a;
            }
        } catch (Throwable ignored) {
        }
        Context c = currentAppContext();
        return c instanceof Activity ? (Activity) c : null;
    }

    private static String dockPkg(Object dockElement) {
        try {
            Object v = XposedHelpers.callMethod(dockElement, "getPackageName");
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.util.List<String> splitPkgList(String s) {
        java.util.List<String> out = new java.util.ArrayList<String>();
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

    private static java.util.Set<String> splitPkgs(String s) {
        return new java.util.HashSet<String>(splitPkgList(s));
    }

    /** 设置变化监听：编辑页改完 se_dock_* 后不等重启桌面，立刻按新配置重刷快捷栏。 */
    private static void registerDockObserver(Context ctx) {
        if (sDockObserverRegistered) {
            return;
        }
        sDockObserverRegistered = true;
        try {
            sDockMainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            android.database.ContentObserver obs =
                    new android.database.ContentObserver(sDockMainHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            onChange(selfChange, null);
                        }

                        @Override
                        public void onChange(boolean selfChange, android.net.Uri uri) {
                            try {
                                sDockMainHandler.removeCallbacks(sDockRefreshTask);
                                sDockMainHandler.postDelayed(sDockRefreshTask, 150L);
                            } catch (Throwable ignored) {
                            }
                        }
                    };
            android.content.ContentResolver cr = ctx.getContentResolver();
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_dock_custom"), false, obs);
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_dock_hidden"), false, obs);
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_dock_order"), false, obs);
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_dock_extra"), false, obs);
            SafeHook.log("快捷栏自定义: 设置监听已注册（改完即时生效）");
        } catch (Throwable t) {
            SafeHook.log("快捷栏自定义: 注册监听失败 " + t);
        }
    }

    /** 用保存的 fragment / scope / 原始列表，重新调用 fillDockContainerView 套用最新自定义。 */
    private static void refreshDockCustom() {
        try {
            Object fragment = sDockFragment;
            Object scope = sDockScope;
            java.util.List<?> orig = sDockOrigList;
            if (fragment == null || scope == null || orig == null) {
                return;
            }
            Object a = XposedHelpers.callMethod(fragment, "getActivity");
            if (!(a instanceof Activity)) {
                return;
            }
            XposedHelpers.callMethod(fragment, "fillDockContainerView", scope,
                    new java.util.ArrayList<Object>(orig));
            SafeHook.log("快捷栏自定义: 已即时刷新");
        } catch (Throwable t) {
            SafeHook.log("快捷栏自定义: 即时刷新失败 " + t);
        }
    }

    private static String base64Text(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        try {
            return new String(android.util.Base64.decode(raw, android.util.Base64.NO_WRAP),
                    "UTF-8");
        } catch (Throwable t) {
            return raw;
        }
    }

    /** 解析 {@code pkg|label;pkg|label} 成 [pkg, label] 列表。 */
    private static java.util.List<String[]> parseDockPairs(String text) {
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        for (String part : text.split(";")) {
            if (part.isEmpty()) {
                continue;
            }
            String[] kv = part.split("\\|", 2);
            String pkg = kv[0].trim();
            if (pkg.isEmpty()) {
                continue;
            }
            String label = kv.length > 1 && kv[1].trim().length() > 0
                    ? kv[1].trim() : pkg;
            out.add(new String[]{pkg, label});
        }
        return out;
    }

    /**
     * 构造一个指向第三方应用的 {@code DockElement}：
     * {@code (false, 0, 0, label, pkg, "", null, null)} ——
     * drawableId=0/iconUrl=null/appInfo=null 时 DockView 会走 loadAppInfo() 从包管理器
     * 取应用图标和名称；点击由 doDockerJumpClick 用包名启动。
     */
    private static Object newDockElement(String pkg, String label) {
        try {
            ClassLoader cl = sDockCl;
            if (cl == null) {
                return null;
            }
            if (sDockElementCls == null) {
                sDockElementCls = XposedHelpers.findClassIfExists(
                        "com.zuoyebang.iot.pad.launcher.mysubject.domain.model.DockElement", cl);
                if (sDockElementCls == null) {
                    SafeHook.log("快捷栏自定义: 找不到 DockElement");
                    return null;
                }
            }
            if (sDockElementCtor == null) {
                Class<?> appInfoCls = XposedHelpers.findClassIfExists(
                        "com.zuoyebang.iot.tools.AppUtils$AppInfo", cl);
                sDockElementCtor = sDockElementCls.getDeclaredConstructor(
                        boolean.class, int.class, int.class,
                        String.class, String.class, String.class, String.class,
                        appInfoCls);
            }
            String text = (label == null || label.isEmpty()) ? pkg : label;
            return sDockElementCtor.newInstance(Boolean.FALSE, Integer.valueOf(0),
                    Integer.valueOf(0), text, pkg, "", null, null);
        } catch (Throwable t) {
            SafeHook.log("快捷栏自定义: 构造第三方项失败 " + pkg + " " + t);
            return null;
        }
    }

    /**
     * 把当前快捷栏的项目（包名 + 显示名）收集起来导出给工具箱。
     *
     * <p>注意 {@code ExpandableDockView.addElementView} 内部是 {@code post(...)} 异步
     * addView，{@code fillDockContainerView} 返回时子视图还没真正加进容器，所以优先用
     * 传入项目的完整列表（过滤前，{@link #sDockAllItems}）同步构建；列表不可用时再
     * 退回从 {@code dock_navi_container} 的子视图读（{@code dockElement}/{@code textView}）。
     */
    private static void exportDockItems(Activity act, java.util.List<?> items) {
        if (act == null) {
            SafeHook.log("快捷栏自定义: 收集跳过 activity=null");
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            java.util.Set<String> seen = new java.util.HashSet<String>();
            if (items != null) {
                for (Object el : items) {
                    if (el == null) {
                        continue;
                    }
                    try {
                        if (Boolean.TRUE.equals(XposedHelpers.callMethod(el, "isDivider"))) {
                            continue;
                        }
                    } catch (Throwable ignored) {
                    }
                    String pkg = dockPkg(el);
                    if (pkg == null || pkg.isEmpty() || !seen.add(pkg)) {
                        continue;
                    }
                    String label = dockLabel(act, pkg, el);
                    if (sb.length() > 0) {
                        sb.append(';');
                    }
                    sb.append(pkg).append('|').append(label);
                }
            }
            if (sb.length() == 0) {
                int dockId = idOf(act, "dock_navi_container");
                View dock = dockId == 0 ? null
                        : act.getWindow().getDecorView().findViewById(dockId);
                if (dock instanceof ViewGroup) {
                    ViewGroup box = (ViewGroup) dock;
                    for (int i = 0; i < box.getChildCount(); i++) {
                        View child = box.getChildAt(i);
                        if (child == null) {
                            continue;
                        }
                        String pkg = null;
                        try {
                            Object el = XposedHelpers.getObjectField(child, "dockElement");
                            if (el != null) {
                                pkg = dockPkg(el);
                            }
                        } catch (Throwable ignored) {
                        }
                        if (pkg == null || pkg.isEmpty() || !seen.add(pkg)) {
                            continue;
                        }
                        String label = "";
                        try {
                            Object tv = XposedHelpers.getObjectField(child, "textView");
                            if (tv instanceof android.widget.TextView) {
                                label = String.valueOf(((android.widget.TextView) tv).getText());
                            }
                        } catch (Throwable ignored) {
                        }
                        label = cleanDockLabel(label, pkg);
                        if (sb.length() > 0) {
                            sb.append(';');
                        }
                        sb.append(pkg).append('|').append(label);
                    }
                }
            }
            if (sb.length() == 0) {
                SafeHook.log("快捷栏自定义: 收集跳过 无有效项");
                return;
            }
            String b64 = android.util.Base64.encodeToString(
                    sb.toString().getBytes("UTF-8"), android.util.Base64.NO_WRAP);
            if (b64.equals(sDockItemsExported)) {
                return;
            }
            sDockItemsExported = b64;
            final Context app = act.getApplicationContext();
            final String payload = b64;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Bundle b = new Bundle();
                        b.putString("items", payload);
                        app.getContentResolver().call(
                                android.net.Uri.parse("content://com.zyb.padtoolbox.config"),
                                "putDockItems", null, b);
                        SafeHook.log("快捷栏自定义: 已导出当前项目");
                    } catch (Throwable t) {
                        SafeHook.log("快捷栏自定义: 导出失败 " + t);
                    }
                }
            }, "se-dock-export").start();
        } catch (Throwable t) {
            SafeHook.log("快捷栏自定义: 收集失败 " + t);
        }
    }

    /** 取 DockElement 的显示名：先 getText()，不行再从 dock 的 elementMap 拿 DockView.textView。 */
    private static String dockLabel(Activity act, String pkg, Object el) {
        String label = "";
        if (el != null) {
            try {
                Object t = XposedHelpers.callMethod(el, "getText");
                if (t != null) {
                    label = String.valueOf(t);
                }
            } catch (Throwable ignored) {
            }
        }
        if (label.trim().isEmpty()) {
            try {
                int dockId = idOf(act, "dock_navi_container");
                View dock = dockId == 0 ? null
                        : act.getWindow().getDecorView().findViewById(dockId);
                if (dock != null) {
                    Object map = XposedHelpers.getObjectField(dock, "elementMap");
                    if (map instanceof java.util.Map) {
                        Object dv = ((java.util.Map<?, ?>) map).get(pkg);
                        if (dv != null) {
                            Object tv = XposedHelpers.getObjectField(dv, "textView");
                            if (tv instanceof android.widget.TextView) {
                                label = String.valueOf(((android.widget.TextView) tv).getText());
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (label.trim().isEmpty()) {
            try {
                android.content.pm.PackageManager pm = act.getPackageManager();
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                CharSequence cs = pm.getApplicationLabel(ai);
                if (cs != null) {
                    label = String.valueOf(cs);
                }
            } catch (Throwable ignored) {
            }
        }
        return cleanDockLabel(label, pkg);
    }

    private static String cleanDockLabel(String label, String pkg) {
        String s = label == null ? "" : label;
        s = s.replace("|", "/").replace(";", ",").trim();
        return s.isEmpty() ? pkg : s;
    }

    /**
     * 快捷栏在「更多」（我的应用）页始终显示。
     *
     * <p>快捷栏（ExpandableDockView，id {@code dock_navi_container}）挂在学科页
     * fragment 的布局里；切到「更多」tab 时整页被藏起来，快捷栏跟着消失。
     * 这里在 MyAppFragment 显示时把快捷栏视图从原父级摘下来临时挂到窗口最顶层
     * （按原位置贴底居中），离开「更多」页（fragmentHide / 学科页 onResume）再还回原位。
     */
    private static void hookDockInMyApp(ClassLoader cl) {
        try {
            Class<?> frag = XposedHelpers.findClassIfExists(
                    "com.zuoyebang.iot.pad.launcher.mysubject.presentation.fragment"
                            + ".MyAppFragment", cl);
            if (frag == null) {
                SafeHook.log("更多页快捷栏: 找不到 MyAppFragment");
                return;
            }
            XposedHelpers.findAndHookMethod(frag, "fragmentShow", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    final Activity act = dockActivity(param.thisObject);
                    if (act == null) {
                        return;
                    }
                    try {
                        Object v = XposedHelpers.callMethod(param.thisObject, "getView");
                        if (v instanceof View) {
                            sMyAppView = (View) v;
                        }
                        SafeHook.log("更多页快捷栏: fragmentShow getView="
                                + (v == null ? "null" : v.getClass().getSimpleName())
                                + " shown=" + (v instanceof View && ((View) v).isShown()));
                    } catch (Throwable t) {
                        SafeHook.log("更多页快捷栏: fragmentShow 取 view 失败 " + t);
                    }
                    if (!Config.sysBool(act, "se_dock_allapps", true)) {
                        return;
                    }
                    attachDockToMyApp(act);
                    // 首次进入时快捷栏可能还没完成测量，稍后再试一次（已挂上会直接返回）
                    try {
                        act.getWindow().getDecorView().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    attachDockToMyApp(act);
                                } catch (Throwable ignored) {
                                }
                            }
                        }, 400L);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedHelpers.findAndHookMethod(frag, "fragmentHide", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    // 「更多」内部翻页 / 切 tab 时也可能走到这里：延迟到布局稳定后，
                    // 只有「更多」页真的滑出屏幕（回学科页 / 别的 tab）才把快捷栏还回去。
                    SafeHook.log("更多页快捷栏: 触发点 fragmentHide");
                    restoreIfLeft(dockActivity(param.thisObject));
                }
            });
            // 回到学科页时兜底还原（tab 切换如果没走 MyAppFragment.fragmentHide）
            Class<?> subject = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.mysubject.presentation.fragment"
                            + ".MySubjectK12GroupFragment", cl);
            if (subject != null) {
                try {
                    XposedHelpers.findAndHookMethod(subject, "onResume", new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            SafeHook.log("更多页快捷栏: 触发点 学科页 onResume");
                            restoreIfLeft(dockActivity(param.thisObject));
                        }
                    });
                } catch (Throwable t) {
                    SafeHook.log("更多页快捷栏: 学科页 onResume hook 失败 " + t);
                }
            }
            SafeHook.log("更多页快捷栏常驻 hook 已挂上");
        } catch (Throwable t) {
            SafeHook.log("更多页快捷栏常驻 hook 失败: " + t);
        }
    }

    private static void attachDockToMyApp(Activity act) {
        try {
            View decorView = act.getWindow().getDecorView();
            if (!(decorView instanceof ViewGroup)) {
                return;
            }
            ViewGroup decor = (ViewGroup) decorView;
            if (sLeasedDock != null && sLeasedDock.getParent() == decor) {
                sLeasedDock.setVisibility(View.VISIBLE);
                return;
            }
            if (sLeasedDock != null) {
                restoreLeasedDock();
            }
            int dockId = idOf(act, "dock_navi_container");
            View dock = dockId == 0 ? null : decor.findViewById(dockId);
            if (dock == null) {
                SafeHook.log("更多页快捷栏: 找不到 dock 视图");
                return;
            }
            ViewParent p = dock.getParent();
            if (p == decor) {
                return;
            }
            if (!(p instanceof ViewGroup)) {
                return;
            }
            int w = dock.getWidth();
            int h = dock.getHeight();
            if (w <= 0 || h <= 0) {
                SafeHook.log("更多页快捷栏: dock 尚未测量 " + w + "x" + h);
                return;
            }
            ViewGroup parent = (ViewGroup) p;
            int[] loc = new int[2];
            int[] dloc = new int[2];
            dock.getLocationOnScreen(loc);
            decor.getLocationOnScreen(dloc);
            int bottomMargin = decor.getHeight() - ((loc[1] - dloc[1]) + h);
            if (bottomMargin < 0) {
                bottomMargin = 0;
            }
            sLeasedDock = dock;
            sLeasedDockParent = parent;
            sLeasedDockIndex = parent.indexOfChild(dock);
            sLeasedDockLp = dock.getLayoutParams();
            parent.removeView(dock);
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    w, h, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            flp.bottomMargin = bottomMargin;
            decor.addView(dock, flp);
            dock.setVisibility(View.VISIBLE);
            SafeHook.log("更多页快捷栏: 已挪到顶层显示 bottomMargin=" + bottomMargin
                    + " size=" + w + "x" + h);
        } catch (Throwable t) {
            SafeHook.log("更多页快捷栏: 显示失败 " + t);
        }
    }

    /**
     * 「更多」页是否仍在屏幕内（主页 ViewPager 当前页是不是「更多」）。
     *
     * <p>「更多」页里上下翻的其实是 Workspace 的多页（页码圆点在快捷栏上方），
     * 翻页不移动 MyAppFragment 自己的根视图；只有离开「更多」回学科页/别的 tab 时，
     * 根视图才会被 ViewPager 滑出屏幕。
     */
    private static boolean isMyAppOnScreen() {
        View v = sMyAppView;
        if (v == null) {
            SafeHook.log("更多页快捷栏: 判定 off-screen (view=null)");
            return false;
        }
        if (!v.isAttachedToWindow() || !v.isShown()) {
            SafeHook.log("更多页快捷栏: 判定 off-screen (att=" + v.isAttachedToWindow()
                    + " shown=" + v.isShown() + ")");
            return false;
        }
        try {
            int w = v.getWidth();
            if (w <= 0) {
                SafeHook.log("更多页快捷栏: 判定 off-screen (w=" + w + ")");
                return false;
            }
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int sw = v.getResources().getDisplayMetrics().widthPixels;
            boolean in = loc[0] > -w / 2 && loc[0] < sw - w / 2;
            SafeHook.log("更多页快捷栏: 判定 " + (in ? "on-screen" : "off-screen")
                    + " x=" + loc[0] + " w=" + w + " sw=" + sw);
            return in;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 延迟到页面切换动画结束后检查：还在「更多」页就不还原，真离开了才把快捷栏还回原位。 */
    private static void restoreIfLeft(final Activity act) {
        if (sLeasedDock == null) {
            return;
        }
        Activity a = act;
        if (a == null) {
            Context c = currentAppContext();
            if (c instanceof Activity) {
                a = (Activity) c;
            }
        }
        if (a == null) {
            restoreLeasedDock();
            return;
        }
        try {
            a.getWindow().getDecorView().postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!isMyAppOnScreen()) {
                            restoreLeasedDock();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, 350L);
        } catch (Throwable t) {
            restoreLeasedDock();
        }
    }

    private static void restoreLeasedDock() {
        View dock = sLeasedDock;
        ViewGroup parent = sLeasedDockParent;
        int index = sLeasedDockIndex;
        ViewGroup.LayoutParams lp = sLeasedDockLp;
        sLeasedDock = null;
        sLeasedDockParent = null;
        sLeasedDockIndex = -1;
        sLeasedDockLp = null;
        if (dock == null) {
            return;
        }
        try {
            ViewParent p = dock.getParent();
            if (p instanceof ViewGroup) {
                ((ViewGroup) p).removeView(dock);
            }
            if (parent != null && lp != null) {
                if (index < 0 || index > parent.getChildCount()) {
                    index = parent.getChildCount();
                }
                parent.addView(dock, index, lp);
                SafeHook.log("更多页快捷栏: 已还回原位 index=" + index);
            }
        } catch (Throwable t) {
            SafeHook.log("更多页快捷栏: 还回失败 " + t);
        }
    }

    /** 沿 Workspace 的父链找到作业帮主页的 ViewPager（BugFixViewPager）。 */
    private static View findLauncherPager(Object launcher) {
        try {
            Object ws = XposedHelpers.callMethod(launcher, "getWorkspace");
            if (!(ws instanceof View)) {
                return null;
            }
            ViewParent p = ((View) ws).getParent();
            while (p != null) {
                if (p instanceof View && p.getClass().getName().contains("ViewPager")) {
                    return (View) p;
                }
                p = (p instanceof View) ? ((View) p).getParent() : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void applyPagerItem(View pager, int item) {
        try {
            Object adapter = XposedHelpers.callMethod(pager, "getAdapter");
            int count = adapter == null ? -1
                    : (Integer) XposedHelpers.callMethod(adapter, "getCount");
            if (count > 0 && item >= 0 && item < count) {
                XposedHelpers.callMethod(pager, "setCurrentItem", item, false);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 离开抽屉后把主页 ViewPager 还原到进入前那一页。 */
    private static void restoreLauncherPager(android.app.Activity launcher) {
        final int saved = sPagerSavedIndex;
        sPagerSavedIndex = -1;
        if (saved < 0) {
            return;
        }
        try {
            final View pager = findLauncherPager(launcher);
            if (pager == null) {
                SafeHook.log("原生抽屉: 还原页面失败，没找到 ViewPager");
                return;
            }
            sPagerGuardUntil = SystemClock.uptimeMillis() + 1500L;
            applyPagerItem(pager, saved);
            pager.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyPagerItem(pager, saved);
                }
            }, 80L);
            pager.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyPagerItem(pager, saved);
                }
            }, 260L);
            SafeHook.log("原生抽屉: 离开后还原页面 -> " + saved);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 还原页面失败: " + t);
        }
    }

    /** 抽屉打开时在 apps_view 下面铺一层当前系统壁纸（放在 apps_view 前一个 child）。 */
    private static void showDrawerWallpaper(android.app.Activity launcher, View apps) {
        try {
            boolean on = Config.sysBool(launcher, "se_drawer_wallpaper", true);
            if (!on) {
                hideDrawerWallpaper(launcher);
                return;
            }
            hideDrawerWallpaper(launcher);
            Drawable wp = null;
            try {
                android.app.WallpaperManager wm =
                        android.app.WallpaperManager.getInstance(launcher);
                if (wm != null) {
                    try {
                        wp = wm.getDrawable();
                    } catch (Throwable ignored) {
                    }
                    if (wp == null) {
                        try {
                            wp = wm.peekDrawable();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable t) {
                SafeHook.log("抽屉壁纸: 取系统壁纸失败: " + t);
            }
            if (wp == null) {
                SafeHook.log("抽屉壁纸: 系统壁纸为空，跳过");
                return;
            }
            ViewParent parent = apps.getParent();
            if (!(parent instanceof ViewGroup)) {
                return;
            }
            ViewGroup drag = (ViewGroup) parent;
            android.widget.ImageView iv = new android.widget.ImageView(launcher);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            iv.setImageDrawable(wp);
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            int idx = drag.indexOfChild(apps);
            if (idx < 0) {
                idx = 0;
            }
            drag.addView(iv, idx, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            sDrawerWallpaper = iv;
            SafeHook.log("抽屉壁纸: 已铺在 apps_view 下方 idx=" + idx);
        } catch (Throwable t) {
            SafeHook.log("抽屉壁纸: 显示失败: " + t);
        }
    }

    private static void hideDrawerWallpaper(android.app.Activity launcher) {
        try {
            if (sDrawerWallpaper != null) {
                ViewParent p = sDrawerWallpaper.getParent();
                if (p instanceof ViewGroup) {
                    ((ViewGroup) p).removeView(sDrawerWallpaper);
                }
                sDrawerWallpaper = null;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 往作业帮抽屉里补回被删掉的搜索框。
     *
     * <p>作业帮把 {@code layout/all_apps.xml} 里的
     * {@code <include layout="@layout/search_container_all_apps"/>} 整段删了，
     * 还把 {@code AllAppsContainerView} 的 {@code mSearchContainer} 字段去掉；
     * 但 {@code AppsSearchContainerLayout} / {@code AllAppsSearchBarController} /
     * {@code DefaultAppSearchAlgorithm} 这些类都还在。这里用反射 new 一个
     * {@code AppsSearchContainerLayout}，按原生属性配好样式，加进 apps_view
     * （RelativeLayout）并调 {@code initializeSearch(appsView)}，布局里原本就留着的
     * {@code layout_below=@id/search_container_all_apps} 会让 header 和列表自动排到
     * 搜索框下面。
     */
    private static void ensureNativeSearchBar(View apps) {
        if (apps == null) {
            return;
        }
        try {
            Context ctx = apps.getContext();
            if (ctx == null) {
                return;
            }
            int sid = idOf(ctx, "search_container_all_apps");
            if (sid == 0) {
                return;
            }
            if (apps.findViewById(sid) != null) {
                return;
            }
            Object rv = null;
            try {
                rv = XposedHelpers.callMethod(apps, "getActiveRecyclerView");
            } catch (Throwable ignored) {
            }
            if (rv == null) {
                // RecyclerView 还没建好时先不注入，onMeasure 会 NPE；等下次 onResume/重绑再补
                return;
            }
            Class<?> cls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.allapps.search.AppsSearchContainerLayout",
                    ctx.getClassLoader());
            if (cls == null) {
                SafeHook.log("搜索框注入: 找不到 AppsSearchContainerLayout");
                return;
            }
            View sv = (View) XposedHelpers.newInstance(cls, ctx);
            sv.setId(sid);
            float d = ctx.getResources().getDisplayMetrics().density;
            if (sv instanceof android.widget.TextView) {
                android.widget.TextView tv = (android.widget.TextView) sv;
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                try {
                    TypedValue a = new TypedValue();
                    boolean ok = ctx.getTheme().resolveAttribute(
                            android.R.attr.textColorPrimary, a, true);
                    if (ok) {
                        tv.setTextColor(a.resourceId != 0
                                ? ctx.getColor(a.resourceId) : a.data);
                    }
                } catch (Throwable ignored) {
                }
                tv.setHintTextColor(0x99000000);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setMaxLines(1);
                tv.setHorizontallyScrolling(true);
                tv.setFocusableInTouchMode(true);
                tv.setSaveEnabled(false);
                tv.setImeOptions(0x10000003);
                tv.setInputType(0x00082001);
                tv.setPadding((int) (8 * d), 0, (int) (8 * d), 0);
                tv.setElevation(d);
                String hint = null;
                try {
                    int hid = resId(ctx, "all_apps_search_bar_hint", "string");
                    if (hid != 0) {
                        hint = ctx.getResources().getString(hid);
                    }
                } catch (Throwable ignored) {
                }
                if (hint == null || hint.trim().length() == 0
                        || "Search apps".equalsIgnoreCase(hint.trim())
                        || "Search".equalsIgnoreCase(hint.trim())) {
                    // 作业帮把资源里的中文删了，all_apps_search_bar_hint 取到的是英文
                    // 「Search apps」；界面是中文的，统一显示中文提示。
                    hint = "搜索应用";
                }
                try {
                    int iconId = resId(ctx, "ic_allapps_search", "drawable");
                    Class<?> util = XposedHelpers.findClassIfExists(
                            "com.android.launcher3.Utilities", ctx.getClassLoader());
                    Object cs = null;
                    if (util != null && iconId != 0) {
                        cs = XposedHelpers.callStaticMethod(util, "prefixTextWithIcon",
                                ctx, iconId, hint);
                    }
                    tv.setHint(cs instanceof CharSequence ? (CharSequence) cs : hint);
                } catch (Throwable t) {
                    tv.setHint(hint);
                }
            }
            int bgId = resId(ctx, "bg_all_apps_searchbox", "drawable");
            if (bgId != 0) {
                sv.setBackgroundResource(bgId);
            }
            int h = 0;
            try {
                int hid = resId(ctx, "all_apps_search_bar_field_height", "dimen");
                if (hid != 0) {
                    h = ctx.getResources().getDimensionPixelSize(hid);
                }
            } catch (Throwable ignored) {
            }
            if (h <= 0) {
                h = (int) (48 * d);
            }
            android.widget.RelativeLayout.LayoutParams lp =
                    new android.widget.RelativeLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, h);
            lp.addRule(android.widget.RelativeLayout.CENTER_HORIZONTAL,
                    android.widget.RelativeLayout.TRUE);
            ViewGroup parent = (ViewGroup) apps;
            int idx = parent.getChildCount();
            int fscId = idOf(ctx, "fast_scroller");
            if (fscId != 0) {
                View fsc = parent.findViewById(fscId);
                if (fsc != null) {
                    int fi = parent.indexOfChild(fsc);
                    if (fi >= 0) {
                        idx = fi;
                    }
                }
            }
            parent.addView(sv, idx, lp);
            XposedHelpers.callMethod(sv, "initializeSearch", apps);
            try {
                Object store = XposedHelpers.callMethod(apps, "getAppsStore");
                if (store != null) {
                    XposedHelpers.callMethod(store, "addUpdateListener", sv);
                }
            } catch (Throwable ignored) {
            }
            styleAospSearchBox(sv);
            SafeHook.log("搜索框注入: 已补回 search_container_all_apps h=" + h + " idx=" + idx);
        } catch (Throwable t) {
            SafeHook.log("搜索框注入失败: " + t);
        }
    }

    private static void hookDeleteDropTarget(ClassLoader cl) {
        try {
            Class<?> ddt = XposedHelpers.findClass(
                    "com.android.launcher3.DeleteDropTarget", cl);
            Class<?> itemInfo = XposedHelpers.findClass(
                    "com.android.launcher3.model.data.ItemInfo", cl);
            XposedHelpers.findAndHookMethod(ddt, "supportsDrop", itemInfo,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (Boolean.TRUE.equals(param.getResult())) {
                                return;   // 原生已经放行
                            }
                            Object info = param.args[0];
                            if (info == null) {
                                return;
                            }
                            try {
                                int id = XposedHelpers.getIntField(info, "id");
                                int itemType = XposedHelpers.getIntField(info, "itemType");
                                int container = XposedHelpers.getIntField(info, "container");
                                if (canRemoveItem(id, itemType, container)) {
                                    param.setResult(Boolean.TRUE);
                                }
                            } catch (Throwable ignored) {
                                // 字段取不到就维持原生结果
                            }
                        }
                    });
            SafeHook.log("删除目标已放开（微件/快捷方式可拖到顶部移除）");
        } catch (Throwable t) {
            SafeHook.log("删除目标放开失败: " + t);
        }
    }

    /**
     * 判断这个 item 能不能被删除。规则与 Arashi 1.5.1 的
     * {@code LauncherShortcutRemovalHooks.canRemove} 一致。
     *
     * <p>itemType 取值（{@code ItemInfo}）：
     * 0 应用 / 1 快捷方式 / 2 文件夹 / 4 微件 / 5 自定义微件 / 6 深链。
     * 允许 0 / 1 / 4 / 5 / 6：桌面应用图标、快捷方式、微件、深链都能拖到「移除」。
     */
    private static boolean canRemoveItem(int id, int itemType, int container) {
        if (id == -1) {
            return false;
        }
        // -100 桌面 / -101 热座 / >= 0 文件夹内
        if (container == -100 || container == -101 || container >= 0) {
            // 0 应用 / 1 快捷方式 / 4 微件 / 5 自定义微件 / 6 深链
            return itemType == 0 || itemType == 1 || itemType == 4 || itemType == 5 || itemType == 6;
        }
        return false;
    }

    /**
     * 应用抽屉入口（{@code ACTION_ALL_APPS}）。
     *
     * <p>AOSP 的 {@code Launcher.onNewIntent} 里有一段 {@code ACTION_ALL_APPS} 分支，
     * 作业帮删了。而 {@code LauncherActivity} 自己覆写了 {@code onNewIntent}
     * 且不回调父类，所以两层都要挂。
     *
     * <p>入口补回来了，走的是补全后的原生 {@code LauncherState.ALL_APPS}
     * （见 {@link #hookNativeAllApps}），只有原生打开失败时才回退到
     * {@link AppDrawer} 自绘抽屉。
     */
    private static void hookAllAppsEntry(final ClassLoader cl) {
        final SafeHook entry = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                android.content.Intent it = (android.content.Intent) param.args[0];
                if (it == null
                        || !android.content.Intent.ACTION_ALL_APPS.equals(it.getAction())) {
                    return;
                }
                openAllApps(param.thisObject);
            }
        };
        boolean ok = false;
        try {
            Class<?> act = XposedHelpers.findClass(
                    "com.zuoyebang.iot.pad.launcher.LauncherActivity", cl);
            XposedHelpers.findAndHookMethod(act, "onNewIntent",
                    android.content.Intent.class, entry);
            ok = true;
        } catch (Throwable t) {
            SafeHook.log("应用抽屉入口（Activity 层）失败: " + t);
        }
        try {
            Class<?> launcher = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(launcher, "onNewIntent",
                    android.content.Intent.class, entry);
            ok = true;
        } catch (Throwable t) {
            SafeHook.log("应用抽屉入口（Launcher 层）失败: " + t);
        }
        if (ok) {
            SafeHook.log("应用抽屉入口已挂上（ACTION_ALL_APPS）");
        }

        // 临时验证通道：se_allapps_test=1 时，进桌面 2.5 秒后自动打开一次。
        try {
            Class<?> launcher2 = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(launcher2, "onResume", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    final Object self = param.thisObject;
                    if (!(self instanceof android.app.Activity)) {
                        return;
                    }
                    ((android.app.Activity) self).getWindow().getDecorView()
                            .postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        android.content.Context ctx =
                                                (android.content.Context) self;
                                        int on = android.provider.Settings.System.getInt(
                                                ctx.getContentResolver(),
                                                "se_allapps_test", 0);
                                        if (on == 1) {
                                            openAllApps(self);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }, 2500L);
                }
            });
        } catch (Throwable t) {
            SafeHook.log("应用抽屉验证通道失败: " + t);
        }
    }

    /**
     * 桌面底部上滑打开应用抽屉。
     *
     * <p>AOSP 里这个手势由 {@code AllAppsSwipeController} 处理，作业帮的
     * {@code createTouchControllers()} 里其实还在 new 它，但 Workspace 先一步
     * 把竖直滑动当成翻页吃掉了，事件根本传不到 controller。
     *
     * <p>所以不挂在 Workspace 上，改从 Activity 的 {@code dispatchTouchEvent}
     * 最高层旁听：<b>不改动事件分发</b>，只在「从屏幕下部起手、快速向上划、
     * 基本竖直」时把抽屉拉起来。判定用 {@code getRawX/getRawY}（窗口坐标），
     * 不受各个 View 自己 transform 的影响。
     */
    private static float sDownX;
    private static float sDownY;
    private static long sDownTime;
    private static boolean sSwiping;

    private static void hookAllAppsGesture(final ClassLoader cl) {
        try {
            Class<?> launcher = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(launcher, "dispatchTouchEvent",
                    android.view.MotionEvent.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Activity)) {
                                return;
                            }
                            android.app.Activity act = (android.app.Activity) param.thisObject;
                            if (AppDrawer.isShowing(act) || isNativeAllAppsOpen(act)) {
                                return;
                            }
                            android.view.MotionEvent ev =
                                    (android.view.MotionEvent) param.args[0];
                            if (ev == null) {
                                return;
                            }
                            int action = ev.getActionMasked();
                            if (action == android.view.MotionEvent.ACTION_DOWN) {
                                sDownX = ev.getRawX();
                                sDownY = ev.getRawY();
                                sDownTime = ev.getEventTime();
                                sSwiping = true;
                                return;
                            }
                            if (action != android.view.MotionEvent.ACTION_UP
                                    && action != android.view.MotionEvent.ACTION_CANCEL) {
                                return;
                            }
                            boolean wasSwiping = sSwiping;
                            sSwiping = false;
                            if (!wasSwiping || action == android.view.MotionEvent.ACTION_CANCEL) {
                                return;
                            }
                            float dy = ev.getRawY() - sDownY;
                            float dx = Math.abs(ev.getRawX() - sDownX);
                            long dt = ev.getEventTime() - sDownTime;
                            float d = act.getResources().getDisplayMetrics().density;
                            int h = act.getResources().getDisplayMetrics().heightPixels;
                            // 起手点必须在屏幕下部（避开桌面卡片区），
                            // 向上划够远、够快、方向基本竖直。
                            if (sDownY > h * 0.76f
                                    && dy < -90 * d
                                    && dx < Math.abs(dy) * 0.7f
                                    && dt < 700) {
                                if (openAllApps(act)) {
                                    param.setResult(true);
                                }
                            }
                        }
                    });
            SafeHook.log("应用抽屉上滑手势已挂上");
        } catch (Throwable t) {
            SafeHook.log("应用抽屉上滑手势失败: " + t);
        }
    }

    /** 抽屉开着时按返回键先收起抽屉，不退出桌面。 */
    private static void hookAllAppsBack(final ClassLoader cl) {
        try {
            Class<?> launcher = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(launcher, "onBackPressed", new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (!(param.thisObject instanceof android.app.Activity)) {
                        return;
                    }
                    android.app.Activity act = (android.app.Activity) param.thisObject;
                    if (AppDrawer.dismiss(act)) {
                        param.setResult(null);
                        return;
                    }
                    if (isNativeAllAppsOpen(act)) {
                        closeNativeAllApps(act);
                        param.setResult(null);
                    }
                }
            });
        } catch (Throwable t) {
            SafeHook.log("应用抽屉返回键失败: " + t);
        }
    }

    /**
     * 打开应用抽屉：优先走原生 AllApps 状态机（这样抽屉里的图标长按后是原生
     * {@code ItemLongClickListener.INSTANCE_ALL_APPS → Workspace.beginDragShared}，
     * 能直接拖到桌面落格）；原生出不来才退回模块自绘的 {@link AppDrawer}。
     */
    private static boolean openAllApps(Object launcher) {
        if (!(launcher instanceof android.app.Activity)) {
            return false;
        }
        android.app.Activity act = (android.app.Activity) launcher;
        if (openNativeAllApps(act)) {
            return true;
        }
        try {
            AppDrawer.show(act);
            return true;
        } catch (Throwable t) {
            SafeHook.log("打开应用抽屉失败: " + t);
            return false;
        }
    }

    // ==================== 原生 AllApps 抽屉补全 ====================

    private static final String CLS_ALL_APPS_CONTAINER =
            "com.android.launcher3.allapps.AllAppsContainerView";
    private static final String CLS_LAUNCHER_ALL_APPS =
            "com.android.launcher3.allapps.LauncherAllAppsContainerView";
    private static final String CLS_ALL_APPS_TRANSITION =
            "com.android.launcher3.allapps.AllAppsTransitionController";
    private static final String CLS_LAUNCHER_STATE =
            "com.android.launcher3.LauncherState";

    /** 记录原生抽屉打开前被我们隐藏的作业帮主界面（custom_container）。 */
    private static final java.util.Map<View, Boolean> ZYB_CUSTOM_HIDDEN =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /** 按资源包名查 id，查不到再用宿主包名兜底（兼容原生 AOSP 第三方改包名桌面）。 */
    private static int resId(android.content.Context ctx, String name, String type) {
        try {
            android.content.res.Resources r = ctx.getResources();
            int id = r.getIdentifier(name, type, sResPkg);
            if (id == 0) {
                id = r.getIdentifier(name, type, PKG);
            }
            if (id == 0 && !PKG.equals(ctx.getPackageName())) {
                id = r.getIdentifier(name, type, ctx.getPackageName());
            }
            return id;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int idOf(android.content.Context ctx, String name) {
        return resId(ctx, name, "id");
    }

    /**
     * 补全作业帮拆掉的原生 AllApps 抽屉。
     *
     * <p>反编译确认作业帮没有改 AOSP 的 AllApps 数据/适配器逻辑，只是把它藏起来并拆了几处：
     * <ol>
     *   <li>{@code launcher.xml} 里 {@code @id/apps_view} 那个 include 被改成
     *       {@code layout_height=1dp + visibility=gone}，而且被挪到 DragLayer 最底层
     *       （原生在 ScrimView 之后、最上层）；</li>
     *   <li>{@code LauncherAllAppsContainerView.setVisibility(int)} 写死
     *       {@code super.setVisibility(GONE)}；</li>
     *   <li>{@code AllAppsContainerView.onFinishInflate()} 删掉了
     *       {@code rebindAdapters(mUsingTabs, true)}，RecyclerView/适配器一直是 null；</li>
     *   <li>{@code AllAppsTransitionController.setProgress(float)} 删掉了
     *       {@code mAppsView.setTranslationY(mShiftRange * progress)}，
     *       {@code setStateWithAnimation} 删掉了 {@code builder.add(anim)}。</li>
     * </ol>
     * 这里按顺序在模块里补回这四刀，并补上作业帮主界面（custom_container）的显隐管理。
     */
    private static void hookNativeAllApps(final ClassLoader cl) {
        final Class<?> launcherCls =
                XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
        final Class<?> aacCls = XposedHelpers.findClassIfExists(CLS_ALL_APPS_CONTAINER, cl);
        final Class<?> laacCls = XposedHelpers.findClassIfExists(CLS_LAUNCHER_ALL_APPS, cl);
        final Class<?> atcCls = XposedHelpers.findClassIfExists(CLS_ALL_APPS_TRANSITION, cl);
        if (launcherCls == null || aacCls == null) {
            SafeHook.log("原生抽屉补全: 找不到 AllApps 类，跳过");
            return;
        }

        // 1) onFinishInflate 之后补 rebindAdapters(false, true)
        try {
            XposedHelpers.findAndHookMethod(aacCls, "onFinishInflate", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object self = param.thisObject;
                    try {
                        Object rv = XposedHelpers.callMethod(self, "getActiveRecyclerView");
                        if (rv != null) {
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        XposedHelpers.callMethod(self, "rebindAdapters", false, true);
                        restoreSetupHeader((View) self);
                        ensureNativeSearchBar((View) self);
                        Object rv = XposedHelpers.callMethod(self, "getActiveRecyclerView");
                        SafeHook.log("原生抽屉补全: rebindAdapters 完成，RecyclerView=" + rv);
                    } catch (Throwable t) {
                        SafeHook.log("原生抽屉补全: rebindAdapters 失败: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: hook onFinishInflate 失败: " + t);
        }

        // 2) 解除 LauncherAllAppsContainerView.setVisibility 写死的 GONE
        if (laacCls != null) {
            try {
                XposedHelpers.findAndHookMethod(laacCls, "setVisibility", int.class,
                        new SafeHook() {
                            @Override
                            protected void safeBefore(MethodHookParam param) {
                                View v = (View) param.thisObject;
                                int vis = (Integer) param.args[0];
                                SafeHook.log("原生抽屉: setVisibility(" + vis + ")");
                                applyRawVisibility(v, vis);
                                param.setResult(null);
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉补全: hook setVisibility 失败: " + t);
            }
        }

        // 3) setupViews 之后修 apps_view 的尺寸/初始状态/层级
        try {
            XposedHelpers.findAndHookMethod(launcherCls, "setupViews", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    fixNativeAppsView((android.app.Activity) param.thisObject, true);
                    ensureAllAppsHandler((android.app.Activity) param.thisObject);
                }
            });
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: hook setupViews 失败: " + t);
        }
        // 作业帮把 Launcher.collectStateHandlers 里的 getAllAppsController() 删了，
        // 状态机切换时 AllAppsTransitionController 的 setProgress/setAlphas 根本不会被调。
        try {
            XposedHelpers.findAndHookMethod(launcherCls, "collectStateHandlers",
                    java.util.List.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                java.util.List<?> out = (java.util.List<?>) param.args[0];
                                Object ctrl = XposedHelpers.callMethod(
                                        param.thisObject, "getAllAppsController");
                                if (out != null && ctrl != null && !out.contains(ctrl)) {
                                    ((java.util.List<Object>) out).add(0, ctrl);
                                    SafeHook.log("原生抽屉补全: 已把 AllAppsTransitionController "
                                            + "加回状态处理器");
                                }
                            } catch (Throwable t) {
                                SafeHook.log("原生抽屉补全: 补状态处理器失败: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: hook collectStateHandlers 失败: " + t);
        }
        // 有些设备 setupViews 之后还会再 setInsets/onResume 重置布局，这里兜一下（不动当前动画状态）
        try {
            XposedHelpers.findAndHookMethod(launcherCls, "onResume", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    if (param.thisObject instanceof android.app.Activity) {
                        fixNativeAppsView((android.app.Activity) param.thisObject, false);
                        ensureAllAppsHandler((android.app.Activity) param.thisObject);
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        // 4) AllAppsTransitionController.setProgress 补 translationY
        if (atcCls != null) {
            try {
                XposedHelpers.findAndHookMethod(atcCls, "setProgress", float.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                Object self = param.thisObject;
                                try {
                                    Object apps = XposedHelpers.getObjectField(self, "mAppsView");
                                    if (!(apps instanceof View)) {
                                        return;
                                    }
                                    float progress = XposedHelpers.getFloatField(self, "mProgress");
                                    float range = XposedHelpers.getFloatField(self, "mShiftRange");
                                    ((View) apps).setTranslationY(range * progress);
                                    SafeHook.log("原生抽屉: setProgress=" + progress
                                            + " range=" + range);
                                } catch (Throwable t) {
                                    SafeHook.log("原生抽屉补全: setProgress 位移失败: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉补全: hook setProgress 失败: " + t);
            }
            // 5) setStateWithAnimation 补 builder.add(anim)（原方法里动画建了没挂上）
            try {
                Class<?> pendingCls =
                        XposedHelpers.findClass("com.android.launcher3.anim.PendingAnimation", cl);
                XposedHelpers.findAndHookMethod(atcCls, "setStateWithAnimation",
                        XposedHelpers.findClass(CLS_LAUNCHER_STATE, cl),
                        XposedHelpers.findClass(
                                "com.android.launcher3.states.StateAnimationConfig", cl),
                        pendingCls,
                        new SafeHook() {
                            @Override
                            protected void safeBefore(MethodHookParam param) {
                                try {
                                    Object self = param.thisObject;
                                    Object launcher = XposedHelpers.getObjectField(
                                            self, "mLauncher");
                                    Object state = param.args[0];
                                    Object builder = param.args[2];
                                    float target = ((Float) XposedHelpers.callMethod(
                                            state, "getVerticalProgress", launcher));
                                    float cur = XposedHelpers.getFloatField(self, "mProgress");
                                    SafeHook.log("原生抽屉: setStateWithAnimation cur=" + cur
                                            + " target=" + target);
                                    if (Float.compare(cur, target) == 0) {
                                        return;
                                    }
                                    Object anim = XposedHelpers.callMethod(self,
                                            "createSpringAnimation",
                                            new float[]{cur, target});
                                    if (anim != null && builder != null) {
                                        XposedHelpers.callMethod(builder, "add", anim);
                                    }
                                } catch (Throwable t) {
                                    SafeHook.log("原生抽屉补全: 补进度动画失败: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉补全: hook setStateWithAnimation 失败: " + t);
            }
            // 6) setAlphas 补 propertySetter.setViewAlpha(mAppsView, ...)：作业帮把这句删了，
            //    缺了它则状态切换时抽屉透明度永远不会变（一直 alpha=1 或 0）。
            try {
                Class<?> lsCls = XposedHelpers.findClass(CLS_LAUNCHER_STATE, cl);
                Class<?> configCls = XposedHelpers.findClass(
                        "com.android.launcher3.states.StateAnimationConfig", cl);
                Class<?> setterCls = XposedHelpers.findClass(
                        "com.android.launcher3.anim.PropertySetter", cl);
                XposedHelpers.findAndHookMethod(atcCls, "setAlphas",
                        lsCls, configCls, setterCls, new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                Object self = param.thisObject;
                                Object apps = XposedHelpers.getObjectField(self, "mAppsView");
                                if (!(apps instanceof View)) {
                                    return;
                                }
                                Object launcher = XposedHelpers.getObjectField(self, "mLauncher");
                                Object state = param.args[0];
                                Object config = param.args[1];
                                Object setter = param.args[2];
                                int elems = (Integer) XposedHelpers.callMethod(
                                        state, "getVisibleElements", launcher);
                                float alpha = (elems & 2) != 0 ? 1.0f : 0.0f;
                                SafeHook.log("原生抽屉: setAlphas elems=" + elems
                                        + " alpha=" + alpha + " setter=" + setter);
                                Object fade = null;
                                try {
                                    fade = XposedHelpers.callMethod(config, "getInterpolator",
                                            10, new android.view.animation.LinearInterpolator());
                                } catch (Throwable ignored) {
                                }
                                if (fade == null) {
                                    fade = new android.view.animation.LinearInterpolator();
                                }
                                try {
                                    XposedHelpers.callMethod(setter, "setViewAlpha",
                                            apps, alpha, fade);
                                } catch (Throwable t) {
                                    ((View) apps).setAlpha(alpha);
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉补全: hook setAlphas 失败: " + t);
            }
        }
        // 7) 状态开始/结束后管理作业帮主界面（custom_container）与 ViewPager 页面
        try {
            final Class<?> lsCls = XposedHelpers.findClass(CLS_LAUNCHER_STATE, cl);
            XposedHelpers.findAndHookMethod(launcherCls, "onStateSetStart", lsCls,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Activity)) {
                                return;
                            }
                            Object allApps = XposedHelpers.getStaticObjectField(lsCls, "ALL_APPS");
                            if (param.args[0] == allApps) {
                                enterNativeAllApps((android.app.Activity) param.thisObject);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(launcherCls, "onStateSetEnd", lsCls,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Activity)) {
                                return;
                            }
                            Object allApps = XposedHelpers.getStaticObjectField(lsCls, "ALL_APPS");
                            if (param.args[0] != allApps) {
                                leaveNativeAllApps((android.app.Activity) param.thisObject);
                            }
                        }
                    });
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: hook 状态监听失败: " + t);
        }
        // 8) 诊断：观察全部应用列表有没有被绑定进 Launcher/AllAppsStore
        try {
            Class<?> appInfoArrCls = Class.forName(
                    "[Lcom.android.launcher3.model.data.AppInfo;", false, cl);
            XposedHelpers.findAndHookMethod(launcherCls, "bindAllApplications",
                    appInfoArrCls, int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            Object arr = param.args[0];
                            SafeHook.log("原生抽屉诊断: bindAllApplications len="
                                    + (arr instanceof Object[]
                                    ? ((Object[]) arr).length : String.valueOf(arr)));
                        }
                    });
        } catch (Throwable t) {
            SafeHook.log("原生抽屉诊断: hook bindAllApplications 失败: " + t);
        }
        SafeHook.log("原生抽屉补全: hook 已挂上");
        hookNativeDragDiag(cl);
    }

    /**
     * 补回作业帮删掉的 {@code AllAppsContainerView.setupHeader()}。
     *
     * <p>原生实现在 rebindAdapters 末尾调用，作用是把 FloatingHeaderView 的
     * mParent / mCurrentRV 初始化好并按 header 高度给每个 AdapterHolder 加
     * padding。作业帮把 setupHeader 改成空方法后，FloatingHeaderView.onInterceptTouchEvent
     * 里 calcOffset 会 NPE（mParent 为 null），整个抽屉一碰就崩。
     */
    private static void restoreSetupHeader(View apps) {
        try {
            int hid = idOf(apps.getContext(), "all_apps_header");
            View header = hid == 0 ? null : apps.findViewById(hid);
            if (header == null) {
                SafeHook.log("原生抽屉补全: setupHeader 跳过，header=null hid=" + hid);
                return;
            }
            Object[] ah = (Object[]) XposedHelpers.getObjectField(apps, "mAH");
            if (ah == null || ah.length < 2) {
                SafeHook.log("原生抽屉补全: setupHeader 跳过，mAH=" + (ah == null ? "null" : ah.length));
                return;
            }
            Object rv1 = ah[1] == null ? null : XposedHelpers.getObjectField(ah[1], "recyclerView");
            boolean tabsHidden = rv1 == null;
            try {
                java.lang.reflect.Method m = header.getClass().getMethod(
                        "setup", ah.getClass(), boolean.class);
                m.invoke(header, ah, tabsHidden);
            } catch (Throwable t) {
                SafeHook.log("原生抽屉补全: header.setup 失败: " + t);
                return;
            }
            int padding = (Integer) XposedHelpers.callMethod(header, "getMaxTranslation");
            for (Object h : ah) {
                try {
                    Object pad = XposedHelpers.getObjectField(h, "padding");
                    if (pad instanceof android.graphics.Rect) {
                        ((android.graphics.Rect) pad).top = padding;
                    }
                    XposedHelpers.callMethod(h, "applyPadding");
                } catch (Throwable ignored) {
                }
            }
            try {
                XposedHelpers.setFloatField(apps, "mHeaderTop", header.getTop());
            } catch (Throwable ignored) {
            }
            SafeHook.log("原生抽屉补全: setupHeader 已补齐 padding=" + padding
                    + " tabsHidden=" + tabsHidden);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: setupHeader 失败: " + t);
        }
    }

    /** 诊断：记录拖拽从开始到松手的完整链路。 */
    private static void hookNativeDragDiag(final ClassLoader cl) {
        try {
            Class<?> dc = XposedHelpers.findClass(
                    "com.android.launcher3.dragndrop.DragController", cl);
            Class<?> ws = XposedHelpers.findClass("com.android.launcher3.Workspace", cl);
            Class<?> dt = XposedHelpers.findClass("com.android.launcher3.DropTarget", cl);
            Class<?> dto = XposedHelpers.findClass(
                    "com.android.launcher3.DropTarget$DragObject", cl);
            Class<?> dop = XposedHelpers.findClass(
                    "com.android.launcher3.dragndrop.DragOptions", cl);
            XposedHelpers.findAndHookMethod(dc, "onDriverDragEnd", float.class, float.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            SafeHook.log("拖拽诊断: onDriverDragEnd x=" + param.args[0]
                                    + " y=" + param.args[1]);
                        }
                    });
            XposedHelpers.findAndHookMethod(dc, "drop", dt, Runnable.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            Object tgt = param.args[0];
                            boolean pre = XposedHelpers.getBooleanField(
                                    param.thisObject, "mIsInPreDrag");
                            SafeHook.log("拖拽诊断: drop target="
                                    + (tgt == null ? "null" : tgt.getClass().getName())
                                    + " preDrag=" + pre);
                        }
                    });
            XposedHelpers.findAndHookMethod(dc, "cancelDrag", new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    SafeHook.log("拖拽诊断: cancelDrag");
                }
            });
            XposedHelpers.findAndHookMethod(dc, "callOnDragStart", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    SafeHook.log("拖拽诊断: 正式开始拖动（preDrag 已放行）");
                }
            });
            XposedHelpers.findAndHookMethod(ws, "acceptDrop", dto, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    Object self = param.thisObject;
                    StringBuilder sb = new StringBuilder("拖拽诊断: acceptDrop 现场 ");
                    try {
                        Object dropLayout = XposedHelpers.getObjectField(self, "mDropToLayout");
                        sb.append("dropLayout=")
                                .append(dropLayout == null ? "null" : ((View) dropLayout).getId())
                                .append(' ');
                    } catch (Throwable t) {
                        sb.append("dropLayoutErr ");
                    }
                    try {
                        Object tgt = XposedHelpers.getObjectField(self, "mDragTargetLayout");
                        sb.append("targetLayout=")
                                .append(tgt == null ? "null" : ((View) tgt).getId())
                                .append(' ');
                    } catch (Throwable t) {
                        sb.append("targetLayoutErr ");
                    }
                    try {
                        sb.append("switching=")
                                .append(XposedHelpers.getBooleanField(self, "mIsSwitchingState"))
                                .append(" tp=")
                                .append(XposedHelpers.getFloatField(self, "mTransitionProgress"))
                                .append(' ');
                    } catch (Throwable t) {
                        sb.append("stateErr ");
                    }
                    try {
                        sb.append("curPage=")
                                .append(XposedHelpers.callMethod(self, "getCurrentPage"))
                                .append(" nextPage=")
                                .append(XposedHelpers.callMethod(self, "getNextPage"))
                                .append(" pages=")
                                .append(XposedHelpers.callMethod(self, "getPageCount"))
                                .append(" pageTrans=")
                                .append(XposedHelpers.callMethod(self, "isPageInTransition"))
                                .append(' ');
                    } catch (Throwable t) {
                        sb.append("pageErr=").append(t).append(' ');
                    }
                    try {
                        Object launcher = XposedHelpers.getObjectField(self, "mLauncher");
                        Object sm = XposedHelpers.callMethod(launcher, "getStateManager");
                        Object st = XposedHelpers.callMethod(sm, "getState");
                        sb.append("state=")
                                .append(st == null ? "null" : st.getClass().getName())
                                .append(' ');
                    } catch (Throwable t) {
                        sb.append("stateErr ");
                    }
                    try {
                        int[] tc = (int[]) XposedHelpers.getObjectField(self, "mTargetCell");
                        sb.append("targetCell=")
                                .append(tc == null ? "null" : tc[0] + "," + tc[1]);
                    } catch (Throwable t) {
                        sb.append("tcErr");
                    }
                    SafeHook.log(sb.toString());
                }

                @Override
                protected void safeAfter(MethodHookParam param) {
                    SafeHook.log("拖拽诊断: acceptDrop -> " + param.getResult());
                }
            });
            XposedHelpers.findAndHookMethod(ws, "onDrop", dto, dop, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    SafeHook.log("拖拽诊断: onDrop 被调用");
                }
            });
            XposedHelpers.findAndHookMethod(ws, "onNoCellFound", View.class, new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    SafeHook.log("拖拽诊断: onNoCellFound 被调用");
                }
            });
            Class<?> cellCls = XposedHelpers.findClass(
                    "com.android.launcher3.CellLayout", cl);
            XposedHelpers.findAndHookMethod(cellCls, "performReorder",
                    int.class, int.class, int.class, int.class, int.class, int.class,
                    View.class, int[].class, int[].class, int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                int[] r = (int[]) param.getResult();
                                if (r == null || (r[0] >= 0 && r[1] >= 0)) {
                                    return;
                                }
                                StringBuilder sb = new StringBuilder(
                                        "拖拽诊断: performReorder 失败 xy=")
                                        .append(param.args[0]).append(',').append(param.args[1])
                                        .append(" min=")
                                        .append(param.args[2]).append('x').append(param.args[3])
                                        .append(" span=")
                                        .append(param.args[4]).append('x').append(param.args[5])
                                        .append(" mode=").append(param.args[9]);
                                try {
                                    sb.append(" grid=")
                                            .append(XposedHelpers.callMethod(
                                                    param.thisObject, "getCountX"))
                                            .append('x')
                                            .append(XposedHelpers.callMethod(
                                                    param.thisObject, "getCountY"));
                                } catch (Throwable ignored) {
                                }
                                try {
                                    Object cont = XposedHelpers.getObjectField(
                                            param.thisObject, "mShortcutsAndWidgets");
                                    sb.append(" items=")
                                            .append(((ViewGroup) cont).getChildCount());
                                } catch (Throwable ignored) {
                                }
                                SafeHook.log(sb.toString());
                            } catch (Throwable t) {
                                SafeHook.log("拖拽诊断: performReorder 日志失败: " + t);
                            }
                        }
                    });
            SafeHook.log("拖拽诊断: hook 已挂上");
        } catch (Throwable t) {
            SafeHook.log("拖拽诊断: hook 失败: " + t);
        }
    }

    private static void applyRawVisibility(View v, int vis) {
        if (v == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(v, "setFlags", vis, 0x0000000C);
        } catch (Throwable t) {
            try {
                int flags = XposedHelpers.getIntField(v, "mViewFlags");
                int nf = (flags & ~0x0000000C) | (vis & 0x0000000C);
                if (nf != flags) {
                    XposedHelpers.setIntField(v, "mViewFlags", nf);
                    v.requestLayout();
                    v.invalidate();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 进入原生 AllApps：把作业帮主界面（custom_container）临时藏起来、切到应用页。 */
    private static void enterNativeAllApps(android.app.Activity launcher) {
        try {
            View root = launcher.getWindow().getDecorView();
            int customId = idOf(launcher, "custom_container");
            View custom = customId == 0 ? null : root.findViewById(customId);
            if (custom != null && custom.getVisibility() == View.VISIBLE) {
                ZYB_CUSTOM_HIDDEN.put(custom, Boolean.TRUE);
                custom.setVisibility(View.INVISIBLE);
            }
            int appsId = idOf(launcher, "apps_view");
            if (appsId == 0) {
                appsId = 0x7f0a00b2;
            }
            View apps = root.findViewById(appsId);
            if (apps != null) {
                bringAppsToFront(apps);
                ensureNativeSearchBar(apps);
                ensureAppPageShown(launcher, apps);
                showDrawerWallpaper(launcher, apps);
                try {
                    int sid = idOf(launcher, "search_container_all_apps");
                    View sv = sid == 0 ? null : apps.findViewById(sid);
                    if (sv != null) {
                        styleAospSearchBox(sv);
                    }
                } catch (Throwable ignored) {
                }
            }
            SafeHook.log("原生抽屉: 进入 ALL_APPS，custom_container=" + custom);
            final android.app.Activity a = launcher;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        View root = a.getWindow().getDecorView();
                        int appsId = idOf(a, "apps_view");
                        if (appsId == 0) {
                            appsId = 0x7f0a00b2;
                        }
                        View apps = root.findViewById(appsId);
                        String info;
                        if (apps == null) {
                            info = "apps=null";
                        } else {
                            info = "vis=" + apps.getVisibility()
                                    + " alpha=" + apps.getAlpha()
                                    + " ty=" + apps.getTranslationY()
                                    + " size=" + apps.getWidth() + "x" + apps.getHeight();
                            try {
                                Object store = XposedHelpers.callMethod(apps, "getAppsStore");
                                if (store != null) {
                                    Object sa = XposedHelpers.callMethod(store, "getApps");
                                    info += " storeApps="
                                            + (sa instanceof Object[]
                                            ? ((Object[]) sa).length : String.valueOf(sa));
                                }
                            } catch (Throwable t) {
                                info += " storeErr=" + t;
                            }
                            try {
                                Object rv = XposedHelpers.callMethod(
                                        apps, "getActiveRecyclerView");
                                if (rv != null) {
                                    Object ad = XposedHelpers.callMethod(rv, "getAdapter");
                                    info += " rv=" + ((View) rv).getWidth() + "x"
                                            + ((View) rv).getHeight() + " items="
                                            + (ad == null ? "null"
                                            : XposedHelpers.callMethod(ad, "getItemCount"));
                                } else {
                                    info += " rv=null";
                                }
                            } catch (Throwable t) {
                                info += " rvErr=" + t;
                            }
                        }
                        SafeHook.log("原生抽屉诊断: " + info);
                    } catch (Throwable t) {
                        SafeHook.log("原生抽屉诊断失败: " + t);
                    }
                }
            }, 600L);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 进入处理失败: " + t);
        }
    }

    /** 离开原生 AllApps：恢复作业帮主界面。 */
    private static void leaveNativeAllApps(android.app.Activity launcher) {
        try {
            hideDrawerWallpaper(launcher);
            // 清掉抽屉里可能输入的搜索词，下次打开还是完整应用列表
            try {
                int appsId = idOf(launcher, "apps_view");
                View apps = appsId == 0 ? null
                        : launcher.getWindow().getDecorView().findViewById(appsId);
                int sid = idOf(launcher, "search_container_all_apps");
                View sv = (apps == null || sid == 0) ? null : apps.findViewById(sid);
                if (sv != null) {
                    XposedHelpers.callMethod(sv, "resetSearch");
                }
            } catch (Throwable ignored) {
            }
            View root = launcher.getWindow().getDecorView();
            int customId = idOf(launcher, "custom_container");
            View custom = customId == 0 ? null : root.findViewById(customId);
            if (custom != null && ZYB_CUSTOM_HIDDEN.remove(custom) != null) {
                custom.setVisibility(View.VISIBLE);
                SafeHook.log("原生抽屉: 离开 ALL_APPS，恢复 custom_container");
            }
            // 进入前主页停在哪一页（学科页 / 我的应用）就还原回哪一页，别让它落到作业辅导
            restoreLauncherPager(launcher);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 离开处理失败: " + t);
        }
    }

    private static void bringAppsToFront(View apps) {
        try {
            ViewParent p = apps.getParent();
            if (p instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) p;
                if (g.getChildAt(g.getChildCount() - 1) != apps) {
                    g.bringChildToFront(apps);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 把 ViewPager 切到「我的应用」那一页，保证 Workspace 在可见页面内。 */
    private static void ensureAppPageShown(Object launcher, View apps) {
        try {
            Object ws = XposedHelpers.callMethod(launcher, "getWorkspace");
            if (!(ws instanceof View)) {
                SafeHook.log("原生抽屉: 切应用页失败: getWorkspace=" + ws);
                return;
            }
            android.view.ViewParent p = ((View) ws).getParent();
            StringBuilder chain = new StringBuilder();
            while (p != null) {
                chain.append(p.getClass().getSimpleName()).append("<-");
                if (p.getClass().getName().contains("ViewPager")) {
                    Object adapter = XposedHelpers.callMethod(p, "getAdapter");
                    int count = -1;
                    if (adapter != null) {
                        count = (Integer) XposedHelpers.callMethod(adapter, "getCount");
                    }
                    int cur = -1;
                    try {
                        cur = (Integer) XposedHelpers.callMethod(p, "getCurrentItem");
                    } catch (Throwable ignored) {
                    }
                    SafeHook.log("原生抽屉: 找到 ViewPager " + p.getClass().getName()
                            + " count=" + count + " cur=" + cur + " chain=" + chain);
                    if (count > 0) {
                        if (sPagerSavedIndex < 0 && cur >= 0) {
                            sPagerSavedIndex = cur;
                            SafeHook.log("原生抽屉: 记录进入前页面 " + cur);
                        }
                        XposedHelpers.callMethod(p, "setCurrentItem", count - 1, false);
                        int after = -1;
                        try {
                            after = (Integer) XposedHelpers.callMethod(p, "getCurrentItem");
                        } catch (Throwable ignored) {
                        }
                        SafeHook.log("原生抽屉: setCurrentItem -> " + after);
                    }
                    return;
                }
                p = (p instanceof View) ? ((View) p).getParent() : null;
            }
            SafeHook.log("原生抽屉: 没找到 ViewPager, chain=" + chain);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 切应用页失败: " + t);
        }
    }

    /** 修 apps_view 的 LayoutParams（1dp → match_parent）并把层级提到 DragLayer 最上层。 */
    private static void fixNativeAppsView(android.app.Activity launcher, boolean init) {
        try {
            View root = launcher.getWindow().getDecorView();
            int id = idOf(launcher, "apps_view");
            if (id == 0) {
                id = 0x7f0a00b2;
            }
            View apps = root.findViewById(id);
            if (apps == null) {
                return;
            }
            ensureNativeSearchBar(apps);
            ViewGroup.LayoutParams lp = apps.getLayoutParams();
            boolean changed = false;
            if (lp != null) {
                if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    changed = true;
                }
                if (lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    changed = true;
                }
                if (changed) {
                    apps.setLayoutParams(lp);
                }
            }
            if (init) {
                // 原生抽屉初始在屏幕下方、全透明（原生靠 TransitionController 的
                // setProgress 驱动；作业帮那套被删了，这里先把初始态摆对）
                applyRawVisibility(apps, View.VISIBLE);
                apps.setAlpha(0f);
                apps.setTranslationY(
                        launcher.getResources().getDisplayMetrics().heightPixels);
                changed = true;
            }
            ViewParent p = apps.getParent();
            if (p instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) p;
                if (g.getChildAt(g.getChildCount() - 1) != apps) {
                    g.bringChildToFront(apps);
                    changed = true;
                }
            }
            if (changed) {
                SafeHook.log("原生抽屉补全: apps_view 尺寸/层级/初始态已修正");
            }
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: 修 apps_view 失败: " + t);
        }
    }

    /**
     * 确保 StateManager 缓存的 StateHandler 数组里有 AllAppsTransitionController。
     *
     * <p>{@code StateManager.getStateHandlers()} 首次调用时会 {@code collectStateHandlers}
     * 并缓存结果。如果作业帮在 hook 挂上之前就缓存过（或钩子没赶上），这里检查缓存，
     * 没有就把缓存清空重新收集（重新收集会走我们补的 collectStateHandlers）。
     */
    private static void ensureAllAppsHandler(android.app.Activity launcher) {
        try {
            Object sm = stateManager(launcher);
            if (sm == null) {
                return;
            }
            Object ctrl = XposedHelpers.callMethod(launcher, "getAllAppsController");
            if (ctrl == null) {
                return;
            }
            Object arrObj = XposedHelpers.getObjectField(sm, "mStateHandlers");
            if (arrObj == null) {
                // 还没缓存；下次 getStateHandlers 会走 collectStateHandlers（已 hook）
                return;
            }
            if (arrObj instanceof Object[]) {
                for (Object o : (Object[]) arrObj) {
                    if (o == ctrl) {
                        return;
                    }
                }
            }
            XposedHelpers.setObjectField(sm, "mStateHandlers", null);
            Object fresh = XposedHelpers.callMethod(sm, "getStateHandlers");
            boolean ok = false;
            if (fresh instanceof Object[]) {
                for (Object o : (Object[]) fresh) {
                    if (o == ctrl) {
                        ok = true;
                        break;
                    }
                }
            }
            SafeHook.log("原生抽屉补全: 重置 StateManager handlers，controller=" + ok);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉补全: ensureAllAppsHandler 失败: " + t);
        }
    }

    private static Object stateManager(Object launcher) {
        try {
            return XposedHelpers.callMethod(launcher, "getStateManager");
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isNativeAllAppsOpen(android.app.Activity act) {
        try {
            Object sm = stateManager(act);
            if (sm == null) {
                return false;
            }
            Object state = XposedHelpers.callMethod(sm, "getState");
            Class<?> ls = XposedHelpers.findClassIfExists(CLS_LAUNCHER_STATE,
                    act.getClassLoader());
            Object allApps = ls == null ? null
                    : XposedHelpers.getStaticObjectField(ls, "ALL_APPS");
            return state != null && state == allApps;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean openNativeAllApps(android.app.Activity act) {
        try {
            Object sm = stateManager(act);
            if (sm == null) {
                return false;
            }
            // 先把 ViewPager 切到「我的应用」页：必须在 NORMAL 状态下切——
            // MyAppFragment.fragmentShow() 在 SDK==31 时会无条件 goToState(NORMAL)，
            // 若等进入 ALL_APPS 后再切页，会把刚打开的抽屉当场关掉。
            try {
                View root = act.getWindow().getDecorView();
                int appsId = idOf(act, "apps_view");
                if (appsId == 0) {
                    appsId = 0x7f0a00b2;
                }
                View apps = root.findViewById(appsId);
                if (apps != null) {
                    ensureAppPageShown(act, apps);
                }
            } catch (Throwable t) {
                SafeHook.log("原生抽屉: 预切应用页失败: " + t);
            }
            XposedHelpers.callMethod(act, "showAllAppsFromIntent", true);
            SafeHook.log("原生抽屉: 请求打开 ALL_APPS");
            return true;
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 打开失败，回退自绘: " + t);
            return false;
        }
    }

    private static void closeNativeAllApps(android.app.Activity act) {
        try {
            Object sm = stateManager(act);
            if (sm == null) {
                return;
            }
            Class<?> ls = XposedHelpers.findClassIfExists(CLS_LAUNCHER_STATE,
                    act.getClassLoader());
            Object normal = ls == null ? null
                    : XposedHelpers.getStaticObjectField(ls, "NORMAL");
            if (normal != null) {
                XposedHelpers.callMethod(sm, "goToState", normal, true);
            }
        } catch (Throwable t) {
            SafeHook.log("原生抽屉: 关闭失败: " + t);
        }
    }
    /**
     * 把菜单里所有行拼成一整块：行与行之间不留缝，只有最上/最下两行外沿是圆角。
     *
     * <p>原生是「一行一颗药丸、彼此留间距」，这里要的是 iOS 设置页那种分组列表：
     * 首行只圆上两角、末行只圆下两角、中间行直角，竖直 margin 全部清零。
     *
     * <p>行是分散在 {@code system_shortcut_icons} / {@code system_shortcut_full} /
     * {@code deep_shortcuts_container} 三个容器里的，所以先按视图树顺序把它们
     * 收集成一条，再统一定圆角；容器自身的竖直 margin 也要清，否则三组之间还有缝。
     *
     * <p>深色模式下顺手把底色和文字反色 —— 弹窗底色是
     * {@code ArrowPopup.assignMarginsAndBackgrounds} 从图标配色里<b>抽色</b>出来的，
     * 跟系统主题无关，所以开了深色模式它还是浅色。这里直接按夜间模式覆盖掉。
     *
     * <p>高度变了之后原来的位置就不准了（弹窗会离图标远一截），所以最后重排一次。
     * 但<b>只在行数变化时</b>才重排：深链是异步一条条补进来的，每来一条都重排会把
     * 正在拖动的行甩掉，表现就是「按住 ≡ 拖不动」。
     */
    private static void stylePopupRows(Object popup, View popupView) {
        try {
            java.util.ArrayList<View> rows = new java.util.ArrayList<>();
            // 每次排版都先确认「自由窗口」那一行的整条父链是可见的：
            // 桌面的 LiveUpdateHandler 会在快捷方式变化时重新算一遍容器可见性，
            // 把只有我们自己那一行的容器再藏一次。
            View ff = popupView.findViewWithTag(TAG_FREEFORM);
            if (ff != null) {
                showUpTo(ff, popupView);
            }
            collectRows(popupView, rows);
            if (rows.isEmpty()) {
                return;
            }
            boolean night = isNightMode(popupView.getContext());
            float r = POPUP_CORNER_DP * popupView.getResources().getDisplayMetrics().density;
            float[] onlyTop = {r, r, r, r, 0f, 0f, 0f, 0f};
            float[] onlyBottom = {0f, 0f, 0f, 0f, r, r, r, r};
            float[] none = {0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f};
            float[] all = {r, r, r, r, r, r, r, r};

            for (int i = 0; i < rows.size(); i++) {
                View row = rows.get(i);
                zeroVerticalMargin(row);
                float[] radii;
                if (rows.size() == 1) {
                    radii = all;
                } else if (i == 0) {
                    radii = onlyTop;
                } else if (i == rows.size() - 1) {
                    radii = onlyBottom;
                } else {
                    radii = none;
                }
                applyRowCorner(row, radii);
                if (night) {
                    applyNightRow(row);
                    if (TAG_FREEFORM.equals(row.getTag())) {
                        // 这一行的图标是我们自己画的，注入时取的是当时的文字色
                        // （深色模式下还没刷，是黑的），这里按夜间色重画一遍。
                        try {
                            Object iv = XposedHelpers.getObjectField(row, "mIconView");
                            if (iv instanceof View) {
                                ((View) iv).setBackground(new FreeformGlyph(NIGHT_TEXT_COLOR));
                            }
                        } catch (Throwable ignored) {
                            // 拿不到就维持原样
                        }
                    } else if (DEEP_SHORTCUT_VIEW.equals(row.getClass().getName())) {
                        // 文字刚刷白，单色矢量图标要跟着重染一次。
                        // applyShortcutIcon 只对 VectorDrawable 动手，深链那几个
                        // 彩色图标（WLAN / 流量 / 电池）不受影响。
                        applyShortcutIcon(row);
                    }
                }
            }

            // 三个行容器自己也可能带竖直 margin
            if (popupView instanceof ViewGroup) {
                ViewGroup root = (ViewGroup) popupView;
                for (int i = 0; i < root.getChildCount(); i++) {
                    zeroVerticalMargin(root.getChildAt(i));
                }
            }

            // 只有行数变了才重算位置；行数没变说明只是样式刷新，别打断拖动。
            //
            // 这里刻意<b>不</b>调 orientAboutObject()：它内部会 reverseOrder()，
            // 而原生已经在插行之前调过一次，再调一次会把行的上下顺序翻回去。
            // 菜单之所以会顶出屏幕，是因为原生那次 orient 时还没有「自由窗口」
            // 这一行，按旧高度算出来的位置偏了——所以只需要事后平移拉回屏幕内。
            installPopupClamp(popupView);
            int before = rowCountOf(popupView);
            if (before != rows.size()) {
                sRowCount.put(popupView, rows.size());
            }
        } catch (Throwable t) {
            SafeHook.log("菜单拼接失败: " + t);
        }
    }

    private static final java.util.WeakHashMap<View, Boolean> sClampInstalled =
            new java.util.WeakHashMap<>();

    /**
     * 给菜单装一个「不许出屏」的兜底。
     *
     * <p>为什么不能只 post 一次：菜单插进「自由窗口」那行之后还要再走一轮
     * measure/layout，高度是后变的。post 出去的 Runnable 往往在 layout
     * 之前就跑了，那时 {@code getHeight()} 还是 0，算出来的偏移量是错的。
     * 挂 layout 监听才能保证每次尺寸变化后都按真实高度校正一遍。
     *
     * <p>只调 {@code setTranslationY}，不碰布局也不碰顺序；位移量按当前
     * 实际位置算，收敛到屏幕内之后自然就不再动作。
     */
    private static void installPopupClamp(final View popupView) {
        if (popupView == null || sClampInstalled.containsKey(popupView)) {
            return;
        }
        sClampInstalled.put(popupView, Boolean.TRUE);
        popupView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                placePopupOnScreen(v, v);
            }
        });
        popupView.post(new Runnable() {
            @Override
            public void run() {
                placePopupOnScreen(popupView, popupView);
            }
        });
    }

    /**
     * 把菜单摆到屏幕内。
     *
     * <p><b>为什么不用 getLocationInWindow 判断。</b>实测这个值在
     * {@code ArrowPopup} 上完全不可信——原生把菜单顶出屏幕时它照样报 209，
     * 而实际渲染在 -64。所以这里不读菜单自己的位置，改成从<b>图标</b>
     * （普通 View，坐标可靠）出发重新算一个目标位置，再用 {@code setY()}
     * 直接写绝对坐标。{@code setY} 只改 translationY，不动布局也不动顺序。
     *
     * <p>规则和 AOSP 一致：上方放得下就放上方，放不下就翻到图标下面——
     * 也就是用户说的「上面显示不全就朝下面显示」。
     */
    private static void placePopupOnScreen(Object popup, View v) {
        try {
            ViewParent par = v.getParent();
            if (!(par instanceof View)) {
                return;
            }
            int layerH = ((View) par).getHeight();
            int h = v.getHeight();
            if (layerH <= 0 || h <= 0) {
                return;
            }
            Object iconObj;
            try {
                iconObj = XposedHelpers.getObjectField(popup, "mOriginalIcon");
            } catch (Throwable t) {
                return;
            }
            if (!(iconObj instanceof View)) {
                return;
            }
            View icon = (View) iconObj;
            int[] il = new int[2];
            icon.getLocationInWindow(il);
            int iconTop = il[1];
            int iconBottom = iconTop + icon.getHeight();
            if (iconTop <= 0 && iconBottom <= 0) {
                return;   // 图标还没布局好
            }
            float d = v.getResources().getDisplayMetrics().density;
            int margin = (int) (10 * d);

            int targetTop;
            if (iconTop - h >= margin) {
                targetTop = iconTop - h;                       // 上方放得下
            } else if (iconBottom + h <= layerH - margin) {
                targetTop = iconBottom;                        // 翻到图标下面
            } else {
                targetTop = Math.max(margin, layerH - margin - h);
            }
            v.setY(targetTop);
            SafeHook.log("菜单定位 -> " + targetTop + " (iconTop=" + iconTop
                    + " iconBottom=" + iconBottom + " h=" + h + " layerH=" + layerH + ")");
        } catch (Throwable t) {
            SafeHook.log("菜单定位失败 " + t);
        }
    }

    /** 上次排版时的行数，用来判断要不要重排位置。 */
    private static final java.util.WeakHashMap<View, Integer> sRowCount =
            new java.util.WeakHashMap<>();

    private static int rowCountOf(View popupView) {
        Integer n = sRowCount.get(popupView);
        return n == null ? -1 : n;
    }

    /** 是否夜间模式。 */
    private static boolean isNightMode(Context ctx) {
        try {
            // 必须读<b>系统级</b>配置。作业帮桌面的 Activity 自己带了一份
            // Configuration，浅色系统下它也常年报 NIGHT_YES，照它判断会把
            // 浅色桌面上的菜单刷成深灰，跟周围完全脱节。
            int mode = android.content.res.Resources.getSystem().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 夜间模式：底色换成深色面板，文字和图标换成浅色。 */
    private static void applyNightRow(View row) {
        try {
            Drawable bg = row.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                bg.mutate();
                ((android.graphics.drawable.GradientDrawable) bg).setColor(NIGHT_ROW_COLOR);
            }
            // 文字和图标都在行的子树里（行本身是 DeepShortcutView，文字是里面的
            // BubbleTextView），所以必须递归下去改，只看 row 自己是改不到的。
            nightTint(row, true);
        } catch (Throwable ignored) {
            // 单行失败不影响其它行
        }
    }

    /**
     * 把一行的文字刷成夜间色。
     *
     * <p>{@code rowRoot} 为 true 时跳过行自身的背景 —— 那是刚刷好的深色面板，
     * 不能当图标再染一遍。
     *
     * <p>图标分两种，要区别对待：
     * <ul>
     *   <li>{@code ImageView} 的 image ——「应用信息」那个 ⓘ 就是它，原生是纯黑描边，
     *       深色底上完全看不见，必须染白；</li>
     *   <li>图标 {@code View} 的 background —— 深链那几个（WLAN / 流量 / 电池 …）
     *       自带彩色底和淡色图案，染色会糊成一个白圆，不能碰。</li>
     * </ul>
     */
    private static void nightTint(View v, boolean rowRoot) {
        if (v == null) {
            return;
        }
        if (v instanceof android.widget.TextView) {
            ((android.widget.TextView) v).setTextColor(NIGHT_TEXT_COLOR);
        }
        if (v instanceof android.widget.ImageView) {
            Drawable img = ((android.widget.ImageView) v).getDrawable();
            if (img != null) {
                img.mutate();
                img.setTint(NIGHT_TEXT_COLOR);
            }
        }
        if (!rowRoot) {
            Drawable bg = v.getBackground();
            // 只染单色矢量图。「微件」那个四宫格走的是这条路（它不是 deep
            // shortcut，没有 mDetail，applyShortcutIcon 够不着）；深链那几个
            // 彩色图标不是 VectorDrawable，不会被误伤。
            if (bg instanceof android.graphics.drawable.VectorDrawable) {
                bg.mutate();
                bg.setTint(NIGHT_TEXT_COLOR);
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                nightTint(g.getChildAt(i), false);
            }
        }
    }

    /** 从任意一行往上找到所属弹窗，整块重排一次。 */
    private static void restyleOwningPopup(View v) {
        View p = v;
        while (p != null) {
            if ("com.android.launcher3.popup.PopupContainerWithArrow"
                    .equals(p.getClass().getName())) {
                stylePopupRows(p, p);
                return;
            }
            ViewParent parent = p.getParent();
            p = parent instanceof View ? (View) parent : null;
        }
    }

    /** 按视图树顺序收集所有「行」（背景是 GradientDrawable 的视图就是一行）。 */
    private static void collectRows(View v, java.util.List<View> out) {
        if (v == null) {
            return;
        }
        if (v.getVisibility() == View.VISIBLE
                && v.getBackground() instanceof android.graphics.drawable.GradientDrawable) {
            out.add(v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectRows(g.getChildAt(i), out);
            }
        }
    }

    private static void zeroVerticalMargin(View v) {
        if (v == null) {
            return;
        }
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) {
                return;
            }
            ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
            if (m.topMargin == 0 && m.bottomMargin == 0) {
                return;
            }
            m.topMargin = 0;
            m.bottomMargin = 0;
            v.setLayoutParams(m);
        } catch (Throwable ignored) {
            // 布局参数类型不对就跳过这一行
        }
    }

    /**
     * 延后一拍再处理弹窗。
     *
     * <p><b>为什么不能同步做。</b>真机 dump 出来的树是这样的：
     * <pre>
     * LinearLayout id=deep_shortcuts_container
     *   DeepShortcutView                 （没有 tag）
     *     DeepShortcutTextView id=bubble_text text=     ← 空的
     *     android.view.View id=icon
     * </pre>
     * {@code showForIcon()} 返回时行已经 inflate 出来了，但
     * {@code applyShortcutInfo()} 还没把 {@code mDetail} 和文字填进去，
     * 所以此刻读 {@code mDetail} 必然是 null —— 这也是之前图标修正一条日志都没打的原因。
     * post 到下一帧，等填充完成再处理。
     */
    private static void schedulePopupPolish(final View root) {
        if (root == null) {
            return;
        }
        try {
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        localizePopup(root);
                        // 药丸改小圆角、行间不留缝。原生是在 show() 里才设背景，这里晚一拍再改。
                        // 深链行是异步补进来的，applyShortcutInfo 那边会再触发一次。
                        stylePopupRows(root, root);
                    } catch (Throwable t) {
                        SafeHook.log("弹窗后处理失败: " + t);
                    }
                }
            }, 80);
        } catch (Throwable t) {
            SafeHook.log("弹窗后处理排队失败: " + t);
        }
    }

    /** 递归把菜单里的英文标签换成中文（文字 + 无障碍描述都换）。 */
    private static void localizePopup(View root) {
        if (root == null) {
            return;
        }
        if (DEEP_SHORTCUT_VIEW.equals(root.getClass().getName())) {
            applyShortcutIcon(root);
        }
        if (root instanceof android.widget.TextView) {
            CharSequence t = ((android.widget.TextView) root).getText();
            String cn = t == null ? null : POPUP_LABELS.get(t.toString());
            if (cn != null) {
                ((android.widget.TextView) root).setText(cn);
            }
        }
        CharSequence cd = root.getContentDescription();
        if (cd != null) {
            String cn = POPUP_LABELS.get(cd.toString());
            if (cn != null) {
                root.setContentDescription(cn);
            }
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                localizePopup(g.getChildAt(i));
            }
        }
    }

    /**
     * 恢复桌面空白处长按菜单（壁纸 / 小部件 / 主屏幕设置）。
     *
     * <p>AOSP 的入口是 {@code WorkspaceTouchListener.onLongPress(MotionEvent)}，
     * 它用 {@code GestureDetector} 收长按，命中后：
     * <pre>
     * if (mLongPressState == STATE_REQUESTED) {
     *     if (canHandleLongPress()) {
     *         mLongPressState = STATE_PENDING_PARENT_INFORM;
     *         requestDisallowInterceptTouchEvent(true);
     *         performHapticFeedback(...);
     *     }
     *     StatsLogManager.log(LAUNCHER_WORKSPACE_LONGPRESS);
     *     OptionsPopupView.showDefaultOptions(mLauncher,
     *             mTouchDownPoint.x, mTouchDownPoint.y);   // ← 就这一句被删了
     * }
     * </pre>
     *
     * <p>对照 AOSP 原生 {@code Quickstep_12.apk}（versionCode 31）逐条指令比对确认：
     * 这版 ROM 把最后那句整段删掉，只留下震动和埋点 —— 所以长按空白处有震动、
     * 但菜单永远不弹。{@code canHandleLongPress()}（要求没有打开的浮层、
     * 且处于 {@code LauncherState.NORMAL}）和 {@code OptionsPopupView} 本身都完好，
     * {@code R.string.wallpaper_button_text} / {@code widget_button_text} /
     * {@code settings_button_text} 以及对应 drawable 也都在资源表里，
     * 所以只要把这一句补回去即可。
     *
     * <p>坐标用 {@code mTouchDownPoint}（相对 Workspace），和原生完全一致；
     * 传负数时 {@code showDefaultOptions} 会自己退回用 DragLayer 中心。
     */
    private static void hookWorkspaceBlankLongPress(ClassLoader cl) {
        final String clsTouch = "com.android.launcher3.touch.WorkspaceTouchListener";
        final Class<?> optionsCls;
        try {
            XposedHelpers.findClass(clsTouch, cl);
            optionsCls = XposedHelpers.findClass(
                    "com.android.launcher3.views.OptionsPopupView", cl);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: 无 WorkspaceTouchListener/OptionsPopupView，"
                    + "跳过空白长按菜单");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(clsTouch, cl, "onLongPress",
                    android.view.MotionEvent.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                // STATE_PENDING_PARENT_INFORM：canHandleLongPress 已通过
                                if (XposedHelpers.getIntField(
                                        param.thisObject, "mLongPressState") != 2) {
                                    return;
                                }
                                Object launcher = XposedHelpers.getObjectField(
                                        param.thisObject, "mLauncher");
                                if (launcher == null) {
                                    return;
                                }
                                // 宿主自己已经弹过就不再补第二次。AOSP 原生桌面走的是
                                // 正常路径，onLongPress 末尾本来就有 showDefaultOptions，
                                // 这里再补一次会叠出两个菜单。
                                if (XposedHelpers.callStaticMethod(
                                        optionsCls, "getOptionsPopup", launcher) != null) {
                                    return;
                                }
                                Object pt = XposedHelpers.getObjectField(
                                        param.thisObject, "mTouchDownPoint");
                                float x = -1f;
                                float y = -1f;
                                if (pt != null) {
                                    x = XposedHelpers.getFloatField(pt, "x");
                                    y = XposedHelpers.getFloatField(pt, "y");
                                }
                                // 按在微件 / 图标上时不能弹「主屏幕设置」这一套：
                                // 作业帮这版的 WorkspaceTouchListener 没有排除
                                // 「按在子 View 上」，长按微件会一路冒泡到这里，
                                // 被我们补出来的菜单顶掉——微件既拖不起来，也就
                                // 拖不到顶部「移除」，表现就是「微件无法移除」。
                                // 这种情况直接放行，让事件回到原生的拖拽流程。
                                XposedHelpers.callStaticMethod(optionsCls,
                                        "showDefaultOptions", launcher, x, y);
                                Object popup = XposedHelpers.callStaticMethod(
                                        optionsCls, "getOptionsPopup", launcher);
                                if (popup instanceof View) {
                                    localizePopup((View) popup);
                                    schedulePopupPolish((View) popup);
                                }
                                XposedBridge.log("SettingsEnhance: 空白长按菜单已弹出");
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: 空白长按弹菜单失败: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: workspace blank long press hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: workspace blank long press hook failed: " + t);
        }
    }

    /**
     * 按下点下面是不是一个桌面图标 / 微件 / 文件夹。
     *
     * <p>只认这三种类；CellLayout 的空白格子会继续往下递归，最后返回 false。
     * 长按时只调一次，{@code getLocationOnScreen} 的开销可以忽略。
     */
    private static boolean isItemUnderPoint(ViewGroup workspace, float x, float y) {
        if (workspace == null || x < 0 || y < 0) {
            return false;
        }
        try {
            int[] base = new int[2];
            workspace.getLocationOnScreen(base);
            return hitItem(workspace, x + base[0], y + base[1], 0);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hitItem(ViewGroup parent, float sx, float sy, int depth) {
        if (depth > 14) {
            return false;
        }
        int[] loc = new int[2];
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View c = parent.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) {
                continue;
            }
            c.getLocationOnScreen(loc);
            if (sx < loc[0] || sx >= loc[0] + c.getWidth()
                    || sy < loc[1] || sy >= loc[1] + c.getHeight()) {
                continue;
            }
            String cn = c.getClass().getName();
            // 只认微件。普通图标 / 文件夹的长按由 ItemLongClickListener 消费，
            // 根本走不到 WorkspaceTouchListener，把它们也算进来只会误判
            // 成「按在图标上」而让空白长按菜单弹不出来。
            if (cn.contains("AppWidgetHostView")) {
                return true;
            }
            if (c instanceof ViewGroup && hitItem((ViewGroup) c, sx, sy, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 AOSP 原版逻辑恢复「图标长按弹菜单」。
     *
     * <p>先说清楚 AOSP 是怎么做的——菜单<b>不在</b>
     * {@code ItemLongClickListener.onWorkspaceItemLongClick} 里弹。那个方法
     * 只有一句实质代码：{@code beginDrag(v, launcher, info, options)}。
     * 真正的菜单位于 {@code Workspace.beginDragShared(...)} 里，而且是在
     * {@code mDragController.startDrag()} <b>之前</b>：
     *
     * <pre>
     * if (child instanceof BubbleTextView &amp;&amp; !options.isAccessibleDrag) {
     *     PopupContainerWithArrow popup =
     *             PopupContainerWithArrow.showForIcon((BubbleTextView) child);
     *     if (popup != null) {
     *         options.preDragCondition = popup.createPreDragCondition();
     *     }
     * }
     * </pre>
     *
     * <p>{@code preDragCondition} 是整套交互的关键：手指按住不动时拖拽被挂起、
     * 菜单留在原地；位移一旦超过阈值，{@code PreDragCondition} 才放行，
     * 拖拽正式开始、菜单同时关掉。也就是说「长按出菜单」和「按住拖动图标」
     * 本来就是同一套流程的两端，不是两个互斥的功能——这也解释了之前
     * 「吞掉原生就不会拖、保留原生就不弹菜单」的死结。
     *
     * <p>作业帮把这十几行删了（反编译 classes4.dex 可见
     * {@code Workspace.beginDragShared} 里已无 {@code showForIcon} 调用，
     * 全 dex 只剩无障碍路径的两处），于是长按既不出菜单、又直接进入拖拽。
     *
     * <p>所以这里只在 {@code beginDragShared} 之前把这段原样补回去，
     * 一行都不碰 {@code ItemLongClickListener}——原生拖拽、拖动把手、
     * 抬手落位全部保持原样。
     */
    private static void hookBeginDragShared(ClassLoader cl) {
        try {
            Class<?> ws = XposedHelpers.findClass("com.android.launcher3.Workspace", cl);
            XposedHelpers.findAndHookMethod(ws, "beginDragShared",
                    View.class,
                    XposedHelpers.findClass(
                            "com.android.launcher3.dragndrop.DraggableView", cl),
                    XposedHelpers.findClass("com.android.launcher3.DragSource", cl),
                    XposedHelpers.findClass(
                            "com.android.launcher3.model.data.ItemInfo", cl),
                    XposedHelpers.findClass(
                            "com.android.launcher3.graphics.DragPreviewProvider", cl),
                    XposedHelpers.findClass(
                            "com.android.launcher3.dragndrop.DragOptions", cl),
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            // args: 0=child 1=draggable 2=source 3=info
                            //       4=previewProvider 5=options
                            attachPopupBeforeDrag(param.args[0], param.args[5]);
                        }
                    });
            SafeHook.log("图标长按菜单已按 AOSP 逻辑恢复");
        } catch (Throwable t) {
            SafeHook.log("恢复图标长按菜单失败: " + t);
        }
    }

    /** 见 {@link #hookBeginDragShared}：把 AOSP 被删掉的那十几行补回来。 */
    private static void attachPopupBeforeDrag(Object child, Object options) {
        if (!(child instanceof View) || options == null) {
            return;
        }
        try {
            ClassLoader cl = child.getClass().getClassLoader();
            Class<?> btv = XposedHelpers.findClass(
                    "com.android.launcher3.BubbleTextView", cl);
            // 文件夹、小部件、深链气泡都不是 BubbleTextView，AOSP 也不给它们弹
            if (!btv.isInstance(child)) {
                return;
            }
            if (XposedHelpers.getBooleanField(options, "isAccessibleDrag")) {
                return;
            }
            if (XposedHelpers.getObjectField(options, "preDragCondition") != null) {
                return;   // 已经装过了，别叠第二个菜单
            }
            Class<?> pca = XposedHelpers.findClass(
                    "com.android.launcher3.popup.PopupContainerWithArrow", cl);
            // showForIcon 的形参是 BubbleTextView，不是 View。
            // 用 callStaticMethod 传实参会让框架按运行时类型
            // （DoubleShadowBubbleTextView）去找方法，必然抛 NoSuchMethodError，
            // 所以这里必须按声明类型精确取。
            java.lang.reflect.Method show = pca.getDeclaredMethod("showForIcon", btv);
            show.setAccessible(true);
            Object popup = show.invoke(null, child);
            if (popup == null) {
                return;
            }
            Object cond = XposedHelpers.callMethod(popup, "createPreDragCondition");
            if (cond != null) {
                XposedHelpers.setObjectField(options, "preDragCondition", cond);
            }
            if (popup instanceof View) {
                localizePopup((View) popup);
                schedulePopupPolish((View) popup);
            }
            SafeHook.log("图标长按菜单已弹出 preDrag=" + (cond != null));
        } catch (Throwable t) {
            SafeHook.log("图标长按弹菜单失败: " + t);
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
                    + taskViewCount(rv));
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
            int count = taskViewCount(recents);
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
                Object tv = taskViewAt(recents, i);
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
            int count = taskViewCount(recents);
            for (int i = count - 1; i >= 0; i--) {
                Object tv = taskViewAt(recents, i);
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
            int id = actions.getResources().getIdentifier(idName, "id", sResPkg);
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
        int id = root.getResources().getIdentifier(idName, "id", sResPkg);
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
            int id = actions.getResources().getIdentifier("action_buttons", "id", sResPkg);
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
        int icon = ctx.getResources().getIdentifier(iconName, "drawable", sResPkg);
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
            int id = activity.getResources().getIdentifier(name, "id", sResPkg);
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

    // ==================== 原生桌面（AOSP Android 12 Launcher3）AllApps 增强 ====================

    private static final String CLS_AOSP_GRID_ADAPTER =
            "com.android.launcher3.allapps.AllAppsGridAdapter";
    private static final String CLS_AOSP_ALL_APPS_RV =
            "com.android.launcher3.allapps.AllAppsRecyclerView";
    private static final String CLS_AOSP_BASE_RV =
            "com.android.launcher3.BaseRecyclerView";
    private static final String CLS_AOSP_SEARCH_BAR =
            "com.android.launcher3.allapps.search.AllAppsSearchBarController";
    private static final String CLS_AOSP_SEARCH_ALGO =
            "com.android.launcher3.allapps.search.DefaultAppSearchAlgorithm";
    private static final String CLS_AOSP_SEARCH_VIEW =
            "com.android.launcher3.allapps.search.AppsSearchContainerLayout";
    private static final String CLS_AOSP_ALPHA_LIST =
            "com.android.launcher3.allapps.AlphabeticalAppsList";
    private static final String SETTING_ALLAPPS_COLUMNS = "se_allapps_columns";
    /** 抽屉默认列数（固定 5 列）；系统设置 se_allapps_columns 显式设 3~8 时才覆盖。 */
    private static final int ALLAPPS_COLUMNS = 5;
    private static int sFscDrawLogCount = 0;
    private static int sFscUpdateLogCount = 0;
    /** 透明模式下的搜索框胶囊背景（同一个实例复用，避免每帧重新分配）。 */
    private static android.graphics.drawable.Drawable sAospSearchPill;
    private static volatile boolean sScrimCached = true;
    private static volatile long sScrimStamp = 0L;

    /**
     * 原生桌面（AOSP Android 12 Launcher3）的应用抽屉增强。
     *
     * <p>设备用 Magical Overlayfs 把桌面换成了 AOSP 原生 {@code com.android.launcher3}，
     * 所以 {@link #isZybLauncher} 的「补作业帮拆掉的代码」分支不会走。这里只针对原生
     * Launcher3 把抽屉整理成需要的样子：
     * <ol>
     *   <li><b>列数 5 列</b>：{@code AllAppsGridAdapter.setAppsPerRow} 改成 5，
     *       {@code AllAppsRecyclerView} / {@code AlphabeticalAppsList} 的
     *       {@code mNumAppsPerRow}（final）也同步成 5，保证网格、行高、滚动条
     *       三处计算口径一致（系统设置 {@code se_allapps_columns} 设 3~8 可覆盖）；</li>
     *   <li><b>右侧滑块</b>：原生 {@code RecyclerViewFastScroller} 的
     *       {@code mThumbOffsetY} 要等真正滚动过才有值，刚打开抽屉时右侧空无一物。
     *       这里在 attach / 进入 ALL_APPS 后主动 {@code onUpdateScrollbar(0)}
     *       （必要时直接置 0）让 thumb 立刻可见并可直接拖；</li>
     *   <li><b>顶部搜索</b>：原生搜索框（{@code search_container_all_apps}）本来就在，
     *       但透明模式下 {@code updateHeaderScroll} 会把搜索框背景
     *       {@code setBackgroundColor(0)} 抹掉，看起来像没搜索框。透明开启时跳过
     *       {@code updateHeaderScroll}，并给搜索框套上半透明胶囊底 + 浅色文字；
     *       搜索功能本身保留原生实现（并补全结果超过 5 条的上限，见
     *       {@link #fullAppTitleMatches}）；</li>
     *   <li><b>背景透明</b>：ScrimView 的透明由 {@link QuickstepScrimHook} 负责；
     *       这里补掉 AllApps 容器自己画的两块实色：{@code drawOnScrim} 的顶部
     *       header 黑带、{@code dispatchDraw} 的底部导航栏遮罩。</li>
     * </ol>
     * 以上透明相关处理都由「抽屉 / 多任务背景透明」开关（{@code se_scrim_transparent}）
     * 控制，关掉就完全回到原生样式。
     */
    private static void hookAospAllAppsEnhance(final ClassLoader cl) {
        // ---- 1) 列数固定 5 列 ----
        final Class<?> gridCls = XposedHelpers.findClassIfExists(CLS_AOSP_GRID_ADAPTER, cl);
        if (gridCls != null) {
            try {
                XposedHelpers.findAndHookMethod(gridCls, "setAppsPerRow", int.class,
                        new SafeHook() {
                            @Override
                            protected void safeBefore(MethodHookParam param) {
                                int want = aospAllAppsColumns(param.thisObject);
                                if (want > 0 && ((Integer) param.args[0]).intValue() != want) {
                                    SafeHook.log("原生抽屉增强: 列数 "
                                            + param.args[0] + " -> " + want);
                                    param.args[0] = want;
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook setAppsPerRow 失败: " + t);
            }
        } else {
            SafeHook.log("原生抽屉增强: 找不到 AllAppsGridAdapter");
        }
        // AlphabeticalAppsList.mNumAppsPerRow 是 final，构造时取 IDP.numColumns
        // （桌面列数），不一定等于抽屉列数；不改会让行高 / 滚动条计算跟 5 列网格对不上。
        final Class<?> alphaCls = XposedHelpers.findClassIfExists(CLS_AOSP_ALPHA_LIST, cl);
        if (alphaCls != null) {
            try {
                XposedBridge.hookAllConstructors(alphaCls, new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        int want = aospAllAppsColumns(param.thisObject);
                        if (want > 0) {
                            XposedHelpers.setIntField(param.thisObject, "mNumAppsPerRow", want);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook AlphabeticalAppsList 构造失败: " + t);
            }
        }
        final Class<?> rvCls = XposedHelpers.findClassIfExists(CLS_AOSP_ALL_APPS_RV, cl);
        if (rvCls != null) {
            try {
                XposedBridge.hookAllConstructors(rvCls, new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        int want = aospAllAppsColumns(param.thisObject);
                        if (want > 0) {
                            XposedHelpers.setIntField(param.thisObject, "mNumAppsPerRow", want);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook AllAppsRecyclerView 构造失败: " + t);
            }
            // ---- 2) 滑块：记录 onUpdateScrollbar 结果 ----
            try {
                XposedHelpers.findAndHookMethod(rvCls, "onUpdateScrollbar", int.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                if (sFscUpdateLogCount >= 6) {
                                    return;
                                }
                                sFscUpdateLogCount++;
                                try {
                                    Object sb = XposedHelpers.getObjectField(
                                            param.thisObject, "mScrollbar");
                                    int off = sb == null ? -99
                                            : (Integer) XposedHelpers.callMethod(sb, "getThumbOffsetY");
                                    View v = (View) param.thisObject;
                                    SafeHook.log("原生抽屉滑块: onUpdateScrollbar dy=" + param.args[0]
                                            + " off=" + off + " rvH=" + v.getHeight()
                                            + " sbH=" + (sb instanceof View ? ((View) sb).getHeight() : -1));
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook onUpdateScrollbar 失败: " + t);
            }
        }

        // attach 之后（布局/数据可能还没好，延迟一点再刷一次）。
        // 注意兼容层 findAndHookMethod 只认「声明类」：BaseRecyclerView 没声明
        // onAttachedToWindow，挂到它上面会抛 NoSuchMethodError，所以挂到 View 上，
        // 回调里再用 isInstance 过滤出 AllAppsRecyclerView。
        final Class<?> baseRv = XposedHelpers.findClassIfExists(CLS_AOSP_BASE_RV, cl);
        if (baseRv != null) {
            try {
                XposedBridge.hookAllMethods(View.class, "onAttachedToWindow", new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        if (!baseRv.isInstance(param.thisObject)) {
                            return;
                        }
                        View rv = (View) param.thisObject;
                        scheduleAospScrollbarRefresh(rv, 600L, "attach");
                        scheduleAospScrollbarRefresh(rv, 1500L, "attach2");
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook onAttachedToWindow 失败: " + t);
            }
        }

        // 进入 ALL_APPS 状态时刷滑块、刷搜索框样式
        Class<?> launcherCls = XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
        final Class<?> stateCls = XposedHelpers.findClassIfExists(CLS_LAUNCHER_STATE, cl);
        if (launcherCls != null && stateCls != null) {
            try {
                final Object allAppsState = XposedHelpers.getStaticObjectField(stateCls, "ALL_APPS");
                XposedHelpers.findAndHookMethod(launcherCls, "onStateSetStart", stateCls,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                if (param.args[0] != allAppsState) {
                                    return;
                                }
                                SafeHook.log("原生抽屉增强: 进入 ALL_APPS(原生)");
                                try {
                                    Object apps = XposedHelpers.callMethod(param.thisObject, "getAppsView");
                                    Object rv = apps == null ? null
                                            : XposedHelpers.callMethod(apps, "getActiveRecyclerView");
                                    if (rv instanceof View) {
                                        scheduleAospScrollbarRefresh((View) rv, 350L, "allapps");
                                        scheduleAospScrollbarRefresh((View) rv, 900L, "allapps2");
                                        scheduleAospScrollbarRefresh((View) rv, 2000L, "allapps3");
                                    }
                                    if (apps != null) {
                                        try {
                                            Object sv = XposedHelpers.callMethod(apps, "getSearchView");
                                            if (sv instanceof View) {
                                                styleAospSearchBox((View) sv);
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    SafeHook.log("原生抽屉增强: getAppsView=" + apps + " activeRv=" + rv);
                                } catch (Throwable t) {
                                    SafeHook.log("原生抽屉增强: 取 activeRecyclerView 失败: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉增强: hook onStateSetStart 失败: " + t);
            }
        }

        // ---- 3) 搜索 ----
        Class<?> svCls = XposedHelpers.findClassIfExists(CLS_AOSP_SEARCH_VIEW, cl);
        if (svCls != null) {
            try {
                XposedBridge.hookAllMethods(svCls, "initializeSearch", new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        Object mv = null;
                        try {
                            mv = XposedHelpers.getObjectField(param.thisObject, "mAppsView");
                        } catch (Throwable ignored) {
                        }
                        SafeHook.log("搜索诊断: initializeSearch mAppsView=" + mv);
                        if (param.thisObject instanceof View) {
                            styleAospSearchBox((View) param.thisObject);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook initializeSearch 失败: " + t);
            }
            try {
                XposedBridge.hookAllMethods(svCls, "onSearchResult", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        Object items = param.args.length > 1 ? param.args[1] : null;
                        int n = items instanceof java.util.Collection
                                ? ((java.util.Collection<?>) items).size() : -1;
                        SafeHook.log("搜索诊断: onSearchResult q=" + param.args[0] + " n=" + n);
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook onSearchResult 失败: " + t);
            }
        }

        Class<?> barCls = XposedHelpers.findClassIfExists(CLS_AOSP_SEARCH_BAR, cl);
        if (barCls != null) {
            try {
                XposedBridge.hookAllMethods(barCls, "afterTextChanged", new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        Object q = null;
                        Object algo = null;
                        try {
                            q = XposedHelpers.getObjectField(param.thisObject, "mQuery");
                            algo = XposedHelpers.getObjectField(param.thisObject, "mSearchAlgorithm");
                        } catch (Throwable ignored) {
                        }
                        SafeHook.log("搜索诊断: afterTextChanged q=" + q + " algo=" + algo);
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook afterTextChanged 失败: " + t);
            }
        }

        Class<?> algoCls = XposedHelpers.findClassIfExists(CLS_AOSP_SEARCH_ALGO, cl);
        if (algoCls != null) {
            try {
                XposedBridge.hookAllMethods(algoCls, "doSearch", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        SafeHook.log("搜索诊断: doSearch q=" + param.args[0]);
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook doSearch 失败: " + t);
            }
            try {
                XposedBridge.hookAllMethods(algoCls, "getTitleMatchResult", new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        Object r = param.getResult();
                        int n = r instanceof java.util.Collection
                                ? ((java.util.Collection<?>) r).size() : -1;
                        SafeHook.log("搜索诊断: getTitleMatchResult q="
                                + (param.args.length > 1 ? param.args[1] : "?") + " n=" + n);
                        // 原生最多只返回 5 个（MAX_RESULTS_COUNT），抽屉里搜「ai」「deep」
                        // 之类常见词会只出一半结果。命中上限时按同一套匹配规则重算全部。
                        try {
                            if (n == 5 && param.args.length > 1 && param.args[0] instanceof java.util.List) {
                                java.util.ArrayList<Object> full =
                                        fullAppTitleMatches(cl, (java.util.List<?>) param.args[0],
                                                String.valueOf(param.args[1]));
                                if (full != null) {
                                    param.setResult(full);
                                    SafeHook.log("搜索补全: 结果 " + n + " -> " + full.size()
                                            + " (q=" + param.args[1] + ")");
                                }
                            }
                        } catch (Throwable t) {
                            SafeHook.log("搜索补全: 重算失败: " + t);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook getTitleMatchResult 失败: " + t);
            }
        }

        if (alphaCls != null) {
            try {
                XposedBridge.hookAllMethods(alphaCls, "setSearchResults", new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        int items = -1;
                        try {
                            java.util.List<?> l = (java.util.List<?>) XposedHelpers.getObjectField(
                                    param.thisObject, "mAdapterItems");
                            items = l == null ? -1 : l.size();
                        } catch (Throwable ignored) {
                        }
                        SafeHook.log("搜索诊断: setSearchResults -> " + param.getResult()
                                + " adapterItems=" + items);
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook setSearchResults 失败: " + t);
            }
        }

        Class<?> aacCls = XposedHelpers.findClassIfExists(CLS_ALL_APPS_CONTAINER, cl);
        if (aacCls != null) {
            try {
                XposedBridge.hookAllMethods(aacCls, "onSearchResultsChanged", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        SafeHook.log("搜索诊断: onSearchResultsChanged");
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索诊断: hook onSearchResultsChanged 失败: " + t);
            }
            // 原生在「设备搜索」模式下会把搜索框背景抹掉（drawOnScrim 里
            // setBackground(null)），键盘弹出后顶部只剩一行裸文字看不出是输入框。
            // 透明开启时 drawOnScrim 整个跳过（不画 header 黑带，也不动搜索框背景），
            // 搜索框胶囊由 styleAospSearchBox 负责；透明关闭时保持原生，画完补回背景兜底。
            try {
                XposedBridge.hookAllMethods(aacCls, "drawOnScrim", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        if (aospScrimTransparent(param.thisObject)) {
                            SafeHook.setResult(param, null);
                        }
                    }

                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        if (!aospScrimTransparent(param.thisObject)) {
                            ensureAospSearchPill((View) param.thisObject);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("搜索补全: hook drawOnScrim 失败: " + t);
            }
            // 透明开启时 updateHeaderScroll 会把搜索框背景 setBackgroundColor(0)
            // （因为 mScrimColor 被 QuickstepScrimHook 清成了 0），直接跳过它，
            // 搜索框背景由 styleAospSearchBox 设置的胶囊底保持住。
            try {
                XposedBridge.hookAllMethods(aacCls, "updateHeaderScroll", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        if (aospScrimTransparent(param.thisObject)) {
                            SafeHook.setResult(param, null);
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉透明: hook updateHeaderScroll 失败: " + t);
            }
            // 透明开启时去掉底部导航栏的实色遮罩（dispatchDraw 里按这个高度画黑条）。
            try {
                XposedHelpers.findAndHookMethod(aacCls, "dispatchApplyWindowInsets",
                        android.view.WindowInsets.class, new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                if (aospScrimTransparent(param.thisObject)) {
                                    try {
                                        XposedHelpers.setIntField(
                                                param.thisObject, "mNavBarScrimHeight", 0);
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        });
            } catch (Throwable t) {
                SafeHook.log("原生抽屉透明: hook dispatchApplyWindowInsets 失败: " + t);
            }
        }

        // ---- 滑块诊断：onDraw 是否被调用、画在哪 ----
        Class<?> fscCls = XposedHelpers.findClassIfExists(
                "com.android.launcher3.views.RecyclerViewFastScroller", cl);
        if (fscCls != null) {
            try {
                XposedBridge.hookAllMethods(fscCls, "onDraw", new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        if (sFscDrawLogCount >= 4) {
                            return;
                        }
                        sFscDrawLogCount++;
                        try {
                            View v = (View) param.thisObject;
                            int[] loc = new int[2];
                            v.getLocationOnScreen(loc);
                            SafeHook.log("滑块诊断: onDraw off="
                                    + XposedHelpers.getObjectField(v, "mThumbOffsetY")
                                    + " w=" + XposedHelpers.getObjectField(v, "mWidth")
                                    + " vis=" + v.getVisibility()
                                    + " shown=" + v.isShown()
                                    + " alpha=" + v.getAlpha()
                                    + " loc=" + loc[0] + "," + loc[1]
                                    + " size=" + v.getWidth() + "x" + v.getHeight());
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable t) {
                SafeHook.log("滑块诊断: hook onDraw 失败: " + t);
            }
        }
        SafeHook.log("原生抽屉增强: hook 已挂上");
    }

    /**
     * 按原生 {@code StringMatcherUtility} 的规则重算全部标题匹配（突破原生 5 条上限）。
     * 返回 null 表示环境不支持/失败，让调用方保留原结果。
     */
    private static java.util.ArrayList<Object> fullAppTitleMatches(
            ClassLoader cl, java.util.List<?> apps, String query) {
        try {
            Class<?> smuCls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.search.StringMatcherUtility", cl);
            Class<?> matcherCls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.search.StringMatcherUtility$StringMatcher", cl);
            Class<?> itemCls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.allapps.AllAppsGridAdapter$AdapterItem", cl);
            if (smuCls == null || matcherCls == null || itemCls == null || query == null) {
                return null;
            }
            Object matcher = XposedHelpers.callStaticMethod(matcherCls, "getInstance");
            String q = query.toLowerCase();
            java.util.ArrayList<Object> out = new java.util.ArrayList<>();
            for (int i = 0; i < apps.size(); i++) {
                Object info = apps.get(i);
                Object title = null;
                try {
                    title = XposedHelpers.getObjectField(info, "title");
                } catch (Throwable ignored) {
                    try {
                        title = XposedHelpers.callMethod(info, "getTitle");
                    } catch (Throwable ignored2) {
                    }
                }
                if (title == null) {
                    continue;
                }
                boolean hit = Boolean.TRUE.equals(XposedHelpers.callStaticMethod(
                        smuCls, "matches", q, String.valueOf(title), matcher));
                if (hit) {
                    int idx = out.size();
                    Object item = XposedHelpers.callStaticMethod(
                            itemCls, "asApp", idx, "", info, idx);
                    out.add(item);
                }
            }
            return out;
        } catch (Throwable t) {
            SafeHook.log("搜索补全: fullAppTitleMatches 失败: " + t);
            return null;
        }
    }

    /** 搜索框胶囊背景被原生抹掉时补回来，保证输入状态下仍看得出是搜索框（透明关闭时兜底）。 */
    private static void ensureAospSearchPill(View appsView) {
        try {
            Object sc = XposedHelpers.getObjectField(appsView, "mSearchContainer");
            if (!(sc instanceof View)) {
                return;
            }
            View v = (View) sc;
            if (v.getBackground() == null) {
                int id = resId(v.getContext(), "bg_all_apps_searchbox", "drawable");
                if (id != 0) {
                    v.setBackgroundResource(id);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 「抽屉 / 多任务背景透明」开关是否开启（判定口径与 {@link QuickstepScrimHook} 一致：
     * 读系统设置镜像键 {@code se_scrim_transparent}，默认开）。
     *
     * <p>{@code updateHeaderScroll} 在滚动时每帧都会调进来，加 2 秒 TTL 缓存避免频繁读设置。
     */
    private static boolean aospScrimTransparent(Object any) {
        long now = android.os.SystemClock.uptimeMillis();
        if (sScrimStamp != 0L && now - sScrimStamp < 2000L) {
            return sScrimCached;
        }
        boolean value = true;
        try {
            Context ctx = null;
            if (any instanceof Context) {
                ctx = (Context) any;
            } else if (any instanceof View) {
                ctx = ((View) any).getContext();
            } else if (any != null) {
                Object l = XposedHelpers.getObjectField(any, "mLauncher");
                if (l instanceof Context) {
                    ctx = (Context) l;
                }
            }
            if (ctx != null) {
                value = Config.sysBool(ctx, "se_scrim_transparent", true);
            }
        } catch (Throwable ignored) {
        }
        sScrimCached = value;
        sScrimStamp = now;
        return value;
    }

    /**
     * 透明模式下给顶部搜索框套上半透明胶囊底 + 白色文字。
     *
     * <p>原生 {@code search_container_all_apps} 的 preset 背景会在
     * {@code updateHeaderScroll} 里被 {@code setBackgroundColor(0)} 抹成透明
     * （QuickstepScrimHook 把 mScrimColor 清 0 之后），看起来顶部就没有搜索框了。
     * 这里用同一个 GradientDrawable 实例反复复用，避免每帧分配。
     */
    private static void styleAospSearchBox(View sv) {
        if (!(sv instanceof android.widget.TextView)) {
            return;
        }
        try {
            Context ctx = sv.getContext();
            if (ctx == null || !aospScrimTransparent(ctx)) {
                return;
            }
            if (sAospSearchPill == null) {
                float d = ctx.getResources().getDisplayMetrics().density;
                android.graphics.drawable.GradientDrawable g =
                        new android.graphics.drawable.GradientDrawable();
                g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
                g.setCornerRadius(24f * d);
                g.setColor(0x99000000);
                g.setStroke(Math.max(1, (int) d), 0x33FFFFFF);
                sAospSearchPill = g;
            }
            if (sv.getBackground() != sAospSearchPill) {
                sv.setBackground(sAospSearchPill);
            }
            android.widget.TextView tv = (android.widget.TextView) sv;
            tv.setTextColor(0xFFFFFFFF);
            tv.setHintTextColor(0xCCFFFFFF);
        } catch (Throwable t) {
            SafeHook.log("原生抽屉搜索: 设置搜索框样式失败: " + t);
        }
    }

    /**
     * 读系统设置里的抽屉列数；默认 5 列（{@link #ALLAPPS_COLUMNS}），
     * 只有显式把 {@code se_allapps_columns} 设成 3~8 时才覆盖。
     */
    private static int aospAllAppsColumns(Object any) {
        try {
            Context ctx = null;
            if (any instanceof Context) {
                ctx = (Context) any;
            } else if (any instanceof View) {
                ctx = ((View) any).getContext();
            } else if (any != null) {
                Object l = XposedHelpers.getObjectField(any, "mLauncher");
                if (l instanceof Context) {
                    ctx = (Context) l;
                }
            }
            if (ctx != null) {
                int v = android.provider.Settings.System.getInt(
                        ctx.getContentResolver(), SETTING_ALLAPPS_COLUMNS, ALLAPPS_COLUMNS);
                if (v >= 3 && v <= 8) {
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        return ALLAPPS_COLUMNS;
    }

    /** 延迟调一次 {@code onUpdateScrollbar(0)}，让原生 fast scroller 的 thumb 立刻可见。 */
    private static void scheduleAospScrollbarRefresh(final View rv, long delay, final String why) {
        try {
            if (rv == null) {
                return;
            }
            rv.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!rv.isAttachedToWindow()) {
                            return;
                        }
                        Object sb = XposedHelpers.callMethod(rv, "getScrollbar");
                        try {
                            XposedHelpers.callMethod(rv, "onUpdateScrollbar", 0);
                        } catch (Throwable ignored) {
                        }
                        int off = sb == null ? -99
                                : (Integer) XposedHelpers.callMethod(sb, "getThumbOffsetY");
                        // 原生 onUpdateScrollbar 在刚打开、还没真正滚过时可能算出 -1
                        // （mThumbOffsetY 的隐藏态）。只要内容确实超出一屏，
                        // 直接把 thumb 放到轨道顶端并让滑块重绘，保证右侧有滑块可拖。
                        if (off < 0 && sb != null) {
                            try {
                                int avail = (Integer) XposedHelpers.callMethod(
                                        rv, "getAvailableScrollHeight");
                                if (avail > 0) {
                                    XposedHelpers.callMethod(sb, "setThumbOffsetY", 0);
                                    if (sb instanceof View) {
                                        View sbv = (View) sb;
                                        if (sbv.getVisibility() != View.VISIBLE) {
                                            sbv.setVisibility(View.VISIBLE);
                                        }
                                        sbv.invalidate();
                                    }
                                    off = 0;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        SafeHook.log("原生抽屉滑块: 刷新(" + why + ") rvH=" + rv.getHeight()
                                + " sb=" + (sb instanceof View
                                        ? ((View) sb).getHeight() + "x" + ((View) sb).getWidth()
                                        : "null")
                                + " off=" + off
                                + (sb instanceof View ? (" geom=" + ((View) sb).getLeft() + ","
                                        + ((View) sb).getTop() + "-" + ((View) sb).getRight() + ","
                                        + ((View) sb).getBottom() + " vis=" + ((View) sb).getVisibility()
                                        + " shown=" + ((View) sb).isShown()) : ""));
                    } catch (Throwable t) {
                        SafeHook.log("原生抽屉滑块: 刷新(" + why + ") 失败: " + t);
                    }
                }
            }, delay);
        } catch (Throwable ignored) {
        }
    }
}
