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
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 锁屏增强（跑在 `com.android.systemui` 进程里）。
 *
 * <p>这台机器的锁屏是 MTK 定制 SystemUI 画的（`/system/system_ext/priv-app/MtkSystemUI`，
 * `versionName=12`），代码是 odex + vdex 预编译，改 dex 要先 deodex，不现实；
 * 改资源又会破坏系统签名、OTA 一升级就还原。所以全部走运行时 hook。
 *
 * <p>视图层级（已从 APK 的 `super_notification_shade.xml` / `status_bar_expanded.xml` 核对）：
 *
 * <pre>
 * NotificationShadeWindowView
 *  └ NotificationPanelView              id/notification_panel
 *     ├ include keyguard_bottom_area    id/keyguard_bottom_area
 *     │   ├ keyguard_indication_area    「上滑打开」提示
 *     │   ├ camera_button               相机
 *     │   ├ left_button                 左快捷
 *     │   ├ wallet_button / controls_button
 *     └ NotificationsQuickSettingsContainer   id/notification_container_parent
 *         ├ include keyguard_status_view  id/keyguard_status_view   ← 时钟
 *         └ NotificationStackScrollLayout id/notification_stack_scroller  ← 通知
 * </pre>
 *
 * <p>密码界面是独立的一条链：`KeyguardHostView → KeyguardSecurityContainer`，
 * 全屏 MATCH_PARENT。只要不动它的层级和可见性，输入就不会受影响；
 * 这里额外加了一层保险——密码界面出现时把时钟和通知藏起来，退出再恢复。
 */
public final class LockScreenHook {

    private static final String CLS_SHADE_VIEW =
            "com.android.systemui.statusbar.phone.NotificationShadeWindowView";
    private static final String CLS_STATUS_BAR =
            "com.android.systemui.statusbar.phone.KeyguardStatusBarView";
    private static final String CLS_MEDIATOR =
            "com.android.systemui.keyguard.KeyguardViewMediator";
    private static final String CLS_STACK =
            "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout";
    private static final String CLS_SECURITY =
            "com.android.keyguard.KeyguardSecurityContainer";

    /** 时钟/日期列的左边距，按屏幕宽度比例（0.25 = 左半屏的水平中点）。 */
    private static final float CLOCK_LEFT_FRACTION = 0.05f;

    /** 当前是不是锁屏状态，由 KeyguardViewMediator 更新，避免每次去 binder 查。 */
    private static volatile boolean sKeyguardShowing = true;
    private static volatile boolean sGlobalLayoutHooked;
    private static volatile ViewGroup sClockSwitch;
    private static volatile View sSmallClockFrame;
    private static volatile View sLargeClockFrame;
    private static volatile boolean sForceLogged;
    private static int sDateTfLog;
    private static android.graphics.Typeface sDateThinTf;
    /** 屏幕 density，relayout/applyPositions 时缓存，供 getClockY 等无 context 的 hook 使用。 */
    private static volatile float sDensity = 1.0f;

    /** 状态栏面板根视图，解锁还原时用来 post 任务 / 查视图。 */
    private static volatile View sShadeRoot;

    /**
     * 通知容器的实例引用（notification_stack_scroller）。
     *
     * <p>用途是给「hook 在基类上的方法」做实例门禁：`setVisibility` 在
     * NotificationStackScrollLayout 里没有覆写，只能 hook `View.setVisibility`，
     * 而这个方法是全进程最热的方法之一，必须靠实例比对把它过滤掉。
     */
    private static volatile View sNotifyStack;

    /**
     * 绕过 {@code View.setVisibility} 门禁的开关。
     *
     * <p>「隐藏锁屏通知」把 VISIBLE 的调用吞掉了，但我们自己也需要把通知列表
     * 放出来（退出密码界面、解锁还原）。这类内部调用必须临时绕过门禁，
     * 否则会出现「自己能吞、自己却放不出来」的死结。
     */
    private static volatile boolean sBypassVisibilityGate;

    /** 上一次由 stack.onLayout 驱动的 applyPositions 时间（节流用）。 */
    private static volatile long sLastLayoutApply;

    /**
     * 通知面板的展开进度（0=收起，1=完全展开）。
     *
     * <p>锁屏和下拉面板共用同一套 View：锁屏静止时我们把通知容器压成右半屏
     * 钉在右上角，一旦用户下拉面板，这套布局就会把 QS 磁贴盖住、
     * 时钟也不再跟随系统的上移动画（表现就是「下滑时时钟位置错乱 / 快捷设置不见了」）。
     * 所以必须知道面板有没有展开：展开期间一律还原成系统布局、让系统自己动画。
     */
    private static volatile float sPanelFraction;

    /**
     * 快捷设置（QS）是否被真正拉下来了。
     *
     * <p>**不能用 {@link #sPanelFraction} 代替**：这台机器锁屏本身就是
     * 「面板展开到底」，{@code mExpandedFraction} 恒为 1.0；只有 QS 高度
     * 相对 {@code mQsMinExpansionHeight} 明显增加，才代表用户下拉了快捷设置。
     */
    private static volatile boolean sQsExpanded;

    /** 面板视为「已展开」的阈值（1% 以内算收起，避免动画收尾抖动）。 */
    private static final float PANEL_OPEN_EPS = 0.01f;

    /**
     * 用户手指正在拖动通知面板。
     *
     * <p>这是唯一可靠的「面板正在动」判据：系统内部的展开进度在这台机器上不可信
     * （锁屏态恒为 1.0），QS 展开回调也可能被 ROM 分支绕开。而手势是物理事实。
     * 拖动期间一帧布局都不能写——只要往 LayoutParams/translation/padding 里写，
     * 就会 requestLayout 打断系统的展开动画，QS 永远展不开（磁贴看不到的根因）。
     */
    private static volatile boolean sPanelDragging;

    /** 本次手势的按下点，用来区分「点击通知」和「拖动面板」。 */
    private static float sTouchDownX;
    private static float sTouchDownY;

    /** 是否已经给根视图挂过触摸监听。 */
    private static volatile boolean sTouchHooked;

    /** 是否给时钟容器挂过「布局内对齐」回调（消掉唤醒时的闪烁）。 */
    private static volatile boolean sClockLayoutHooked;

    /** 挂了布局回调的时钟容器实例（视图重建后要重新挂）。 */
    private static volatile View sClockLayoutView;

    /**
     * 锁屏重排前的原始布局快照。
     *
     * <p>关键：锁屏和下拉状态栏用的是**同一套 View 实例**。锁屏时把
     * notification_stack_scroller 压成 50% 宽钉右上角，解锁后这些 LayoutParams
     * 会原封不动留着，直接把 QS 磁贴盖住。所以「解锁后不再施加」不够，
     * 必须把改动前的状态拍下来、解锁时原样写回去。
     */
    private static volatile Snapshot sSnap;

    /** 布局是否被我们改过（有改动才需要还原）。 */
    private static volatile boolean sLayoutDirty;

    private LockScreenHook() {
    }

    public static void install(ClassLoader cl) {
        hookKeyguardState(cl);
        hookShadeView(cl);
        hookStatusBar(cl);
        hookNotificationStack(cl);
        hookSecurityContainer(cl);
        hookPanelLayout(cl);
        hookPanelExpansion(cl);
        hookClockStyle(cl);
        hookClockPosition(cl);
        hookStackLayout(cl);
    }

    // ------------------------------------------------------------------ 锁屏状态

    private static void hookKeyguardState(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_MEDIATOR, cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: KeyguardViewMediator not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "setShowingLocked",
                    boolean.class, boolean.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            boolean now = (Boolean) param.args[0];
                            if (now != sKeyguardShowing) {
                                sKeyguardShowing = now;
                                XposedBridge.log("SettingsEnhance: keyguard showing=" + now);
                                // 铅笔（编辑磁贴）的锁屏门禁要跟着状态走：锁屏时置灰，
                                // 解锁后恢复。放在这里是因为这是唯一可靠的状态翻转点。
                                com.zyb.settingsenhance.qs.QsHook.onKeyguardShowingChanged();
                                // 锁屏出现时面板一定是收起的：把展开进度强制清零。
                                // 这个值只在 setExpandedHeightInternal 里更新，一旦因为
                                // SystemUI 中途重启/动画被打断而残留 >0，所有布局钩子都会
                                // 静默跳过 —— 表现就是「锁屏变回原版布局、一点改动都没有」。
                                if (now) {
                                    sPanelFraction = 0f;
                                }
                                // 解锁的一瞬间把锁屏布局还原，否则下拉状态栏时
                                // 同一套 notification_stack_scroller 还是「右半屏 50% 宽」
                                // 的锁屏状态，会把 QS 磁贴整块盖住。
                                if (!now) {
                                    restoreLockLayout();
                                }
                            }
                        }
                    });
            // 钩子装上时系统可能已经处于锁屏态（SystemUI 重启 / 模块晚加载），
            // 此时不会再有一次 setShowingLocked 回调，状态会一直停在默认的 false，
            // 导致锁屏布局永远不施加。这里按系统真实值校准一次。
            sKeyguardShowing = keyguardShowingNow();
            XposedBridge.log("SettingsEnhance: keyguard state hooked, initial showing="
                    + sKeyguardShowing);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook keyguard state failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 根视图

    private static void hookShadeView(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_SHADE_VIEW, cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: NotificationShadeWindowView not found");
            return;
        }
        XC_MethodHook apply = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                apply((View) param.thisObject);
            }
        };
        try {
            // 这版 MTK 的 NotificationShadeWindowView 只覆写了 onAttachedToWindow，
            // 没有 onFinishInflate。先探测再挂，避免每次开机都刷一条 NoSuchMethodError。
            boolean declared = false;
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if ("onFinishInflate".equals(m.getName())) {
                    declared = true;
                    break;
                }
            }
            if (declared) {
                XposedHelpers.findAndHookMethod(cls, "onFinishInflate", apply);
            } else {
                XposedBridge.log("SettingsEnhance: shade view 无 onFinishInflate，跳过");
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook onFinishInflate failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "onAttachedToWindow", apply);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook onAttachedToWindow failed: " + t);
        }
    }

    private static void apply(final View root) {
        try {
            final Context ctx = root.getContext();
            Config.refresh(ctx);
            // 缓存通知容器实例：View.setVisibility 的 hook 靠它做实例门禁。
            try {
                View stack = find(root, "notification_stack_scroller");
                if (stack != null) {
                    sNotifyStack = stack;
                }
            } catch (Throwable ignored) {
            }
            if (Config.lockHideHint) {
                hide(root, "keyguard_indication_area");
            }
            if (Config.lockHideShortcut) {
                hide(root, "camera_button");
                hide(root, "left_button");
                hide(root, "wallet_button");
                hide(root, "controls_button");
            }
            if (Config.lockHideCarrier) {
                hide(root, "keyguard_carrier_text");
            }
            // onLayout 在 MTK 这版没有覆写（hook 不上），改用全局布局回调：
            // 每次布局完成后把时钟/通知的位移重新压回去。
            if (!sGlobalLayoutHooked) {
                sGlobalLayoutHooked = true;
                root.getViewTreeObserver().addOnGlobalLayoutListener(
                        new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override
                            public void onGlobalLayout() {
                                applyPositions(root);
                            }
                        });
            }
            // 唤醒时闪一帧的根因：水平贴左/日期上移这些是「布局之后」才写的
            // translation，亮屏的第一帧画的是系统默认位置。布局回调在 draw 之前、
            // 子 View 布局之后触发，在这里对齐就不会闪。
            installClockLayoutListener(root);
            // SystemUI 是开机早期起来的，这时候去调模块的 ContentProvider
            // 可能拿到 IllegalArgumentException: Unknown authority
            // （provider 还没被 AMS 挂上）。所以这里不能只读一次，
            // 要带重试，读到非全 false 为止。
            scheduleRelayout(root, 0);
            XposedBridge.log("SettingsEnhance: lockscreen applied hint=" + Config.lockHideHint
                    + " shortcut=" + Config.lockHideShortcut
                    + " statusbar=" + Config.lockHideStatusbar
                    + " notify=" + Config.lockHideNotify
                    + " carrier=" + Config.lockHideCarrier
                    + " relayout=" + Config.lockRelayout
                    + " style=" + Config.lockNotifyStyle);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: lockscreen apply failed: " + t);
        }
    }

    /**
     * 面板排版结束后重新压回时钟/通知位移。
     *
     * <p>原实现挂 `NotificationPanelView.onLayout`，但这版 MTK 的
     * NotificationPanelView **没有覆写 onLayout**（真机日志：
     * `NoSuchMethodError: NotificationPanelView#onLayout[...]#exact`），
     * 所以这个 hook 从来没装上过；实际生效的一直是
     * `ViewTreeObserver.OnGlobalLayoutListener`（见 {@link #apply}）。
     *
     * <p>现在改挂 `NotificationStackScrollLayout.onLayout`（该类确实覆写了 onLayout），
     * 它和面板同属一次 layout 遍历，收尾时把位移压回去，比全局回调更贴近原意。
     * 这里保留方法只做存在性检查与日志，避免再出现静默失败。
     */
    /**
     * 给时钟容器挂「布局内对齐」回调（消除亮屏瞬间的闪动）。
     *
     * <p>`alignClockStart` / `alignDateStart` 是靠 translationX/Y 把时钟和日期
     * 挪到位的，而它们一直被 `OnGlobalLayoutListener` 驱动——那是布局收尾、
     * draw 之前的最后一个回调。亮屏时系统会先摆一遍默认位置，某些帧里
     * 我们的位移来不及写入，肉眼就看到「时钟先出现在中间，1 帧后跳回左边」。
     *
     * <p>`OnLayoutChangeListener` 在 `View.layout()` 内部、子 View 布局完成之后
     * 立刻触发，赶在第一帧绘制之前，所以在这里对齐就不会闪。
     * 只在容器实例变化时重挂（旋转/视图重建）。
     */
    private static void installClockLayoutListener(final View root) {
        try {
            final View statusView = findClock(root);
            if (statusView == null || statusView == sClockLayoutView) {
                return;
            }
            sClockLayoutView = statusView;
            sClockLayoutHooked = true;
            statusView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                           int oldLeft, int oldTop, int oldRight, int oldBottom) {
                    // 与 applyPositions 同样的门禁：非锁屏、非重排、面板已展开都不动。
                    if (!Config.lockRelayout || !sKeyguardShowing
                            || sQsExpanded) {
                        return;
                    }
                    try {
                        alignClockStart(root);
                    } catch (Throwable ignored) {
                    }
                    try {
                        alignDateStart(root);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: clock layout listener attached");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: clock layout listener failed: " + t);
        }
    }

    /** 是否已注册锁屏配置观察者（只需一次）。 */
    private static volatile boolean sLockCfgObserved;

    /**
     * 锁屏配置热更新：主界面开关写的是 `Settings.System`（se_lock_*），
     * 而 SystemUI 进程里的 Config 只在加载时读一次，所以以前「打开双行显示」
     * 必须重启系统界面才生效，用户看到的就是「开关无效」。
     * 这里挂 ContentObserver，值一变就重载配置并立刻重排。
     */
    private static void observeLockConfig(View root) {
        if (sLockCfgObserved) {
            return;
        }
        sLockCfgObserved = true;
        try {
            final android.content.Context ctx =
                    root.getContext().getApplicationContext();
            android.database.ContentObserver ob = new android.database.ContentObserver(
                    new android.os.Handler(android.os.Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    try {
                        Config.refresh(ctx);
                        XposedBridge.log("SettingsEnhance: lock config reloaded, double="
                                + Config.lockClockDouble + " relayout=" + Config.lockRelayout);
                        final View r = sShadeRoot;
                        if (!Config.lockRelayout && !Config.lockClockDouble) {
                            restoreLockLayout();
                        }
                        if (r != null) {
                            r.post(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                    applyPositions(r);
                                    } catch (Throwable t) {
                                        SafeHook.log("runnable failed: " + t);
                                    }
                                }
                            });
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            android.content.ContentResolver cr = ctx.getContentResolver();
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_lock_clock_double"), false, ob);
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_lock_relayout"), false, ob);
            cr.registerContentObserver(android.provider.Settings.System
                    .getUriFor("se_lock_notify_style"), false, ob);
            XposedBridge.log("SettingsEnhance: lock config observer attached");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: lock config observer failed: " + t);
        }
    }

    /**
     * 给通知面板根视图挂触摸监听。
     *
     * <p>只在 before 里读事件、纯记录，不消费不修改，对正常交互零影响。
     */
    private static void hookShadeTouch(final View root) {
        if (sTouchHooked) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(root.getClass(), "dispatchTouchEvent",
                    android.view.MotionEvent.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                trackTouch((android.view.MotionEvent) param.args[0]);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sTouchHooked = true;
            XposedBridge.log("SettingsEnhance: shade touch hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook shade touch failed: " + t);
        }
    }

    /** 记录拖动状态：纵向位移超过阈值才算拖动，普通点击通知不受影响。 */
    private static void trackTouch(android.view.MotionEvent ev) {
        if (ev == null) {
            return;
        }
        switch (ev.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                sTouchDownX = ev.getX();
                sTouchDownY = ev.getY();
                sPanelDragging = false;
                break;
            case android.view.MotionEvent.ACTION_MOVE:
                if (!sPanelDragging) {
                    float dy = Math.abs(ev.getY() - sTouchDownY);
                    float dx = Math.abs(ev.getX() - sTouchDownX);
                    if (dy > dp(sDensity <= 0 ? 1.5f : sDensity, 20) && dy > dx) {
                        sPanelDragging = true;
                        XposedBridge.log("SettingsEnhance: 面板拖动开始");
                    }
                }
                break;
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL:
                if (sPanelDragging) {
                    sPanelDragging = false;
                    XposedBridge.log("SettingsEnhance: 面板拖动结束");
                    final View root = sShadeRoot;
                    if (root != null) {
                        // 等系统的收放动画跑完再决定施加哪种布局。
                        root.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                applyPositions(root);
                                } catch (Throwable t) {
                                    SafeHook.log("runnable failed: " + t);
                                }
                            }
                        }, 420L);
                    }
                }
                break;
            default:
                break;
        }
    }

    private static void hookPanelLayout(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.phone.NotificationPanelView", cl);
        if (cls == null) {
            return;
        }
        boolean hasOnLayout = false;
        for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
            if ("onLayout".equals(m.getName()) && m.getParameterTypes().length == 5) {
                hasOnLayout = true;
                break;
            }
        }
        XposedBridge.log("SettingsEnhance: NotificationPanelView.onLayout "
                + (hasOnLayout ? "存在，另行挂钩" : "未覆写，改用 stack onLayout + 全局布局回调"));
    }

    /**
     * 跟踪通知面板的展开进度。
     *
     * <p>这台 MTK 的 `PanelView` 只是个空壳 FrameLayout，真正的展开逻辑在
     * `PanelViewController.setExpandedHeightInternal(float)` 里：它算完
     * `mExpandedFraction` 后回调 `onHeightUpdated()` 驱动时钟上移动画。
     * 所以挂这里既能拿到精确进度，又能赶在时钟布局之前把状态更新掉。
     *
     * <p>两个用途：
     * <ul>
     *   <li>展开中：还原锁屏重排。否则「通知容器 50% 宽钉右上角」会把 QS 磁贴整个盖住
     *       （锁屏下拉看不到快捷设置），时钟也不跟随系统上移（位置错乱）。</li>
     *   <li>收起后：重新施加锁屏布局（先 post 一帧，等系统把面板收完）。</li>
     * </ul>
     */
    private static void hookPanelExpansion(ClassLoader cl) {
        // 1) 面板展开进度：只做记录（日志/调试用），**不能再当门禁用**。
        //    这台机器锁屏本身就是「面板展开到底」的状态（mExpandedFraction = 1.0），
        //    拿它判断「用户下拉了面板」，会把锁屏本身也判成展开 →
        //    一进锁屏就 restoreLockLayout，表现就是「锁屏布局完全变回原版」。
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.phone.PanelViewController", cl);
        if (cls != null) {
            try {
                XposedHelpers.findAndHookMethod(cls, "setExpandedHeightInternal", float.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                try {
                                    // 基本类型 float，getObjectField 会装箱返回
                                    Object frac = XposedHelpers.getObjectField(
                                            param.thisObject, "mExpandedFraction");
                                    if (frac instanceof Number) {
                                        sPanelFraction = ((Number) frac).floatValue();
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: hook panel expansion failed: " + t);
            }
        }
        // 2) QS 展开状态：这是「用户真的把快捷设置拉下来了」的判据。
        //
        //    主钩子挂在 NotificationsQuickSettingsContainer.setQsExpanded(boolean)：
        //    它只由 NotificationPanelViewController.setQsExpanded 在状态真正翻转时
        //    调用一次，最干净、也最可靠（是 public 方法，签名稳定）。
        //    以前挂在 setQsExpansion(float) 上读 mQsExpansionHeight 对比最小值，
        //    实测一次都没翻成 true（QS 高度始终等于最小值），等于整段空转。
        Class<?> nqsc = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.phone.NotificationsQuickSettingsContainer", cl);
        if (nqsc != null) {
            try {
                XposedHelpers.findAndHookMethod(nqsc, "setQsExpanded", boolean.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                onQsExpandedChanged((Boolean) param.args[0], "container");
                            }
                        });
                XposedBridge.log("SettingsEnhance: qs expanded hooked");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: hook qs expanded failed: " + t);
            }
        } else {
            XposedBridge.log("SettingsEnhance: NotificationsQuickSettingsContainer not found");
        }
        // 兜底：面板控制器自己的 setQsExpanded（包级方法，Xposed 可挂）。
        // 它内部会调 container 那版，正常情况下会先被上面那条捕获到。
        Class<?> npv = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.phone.NotificationPanelViewController", cl);
        if (npv == null) {
            XposedBridge.log("SettingsEnhance: NotificationPanelViewController not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(npv, "setQsExpanded", boolean.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            onQsExpandedChanged((Boolean) param.args[0], "panel");
                        }
                    });
            XposedBridge.log("SettingsEnhance: qs expansion hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook qs expansion failed: " + t);
        }
        // 3) 「锁屏通知顶格」的正确做法：接管系统自己的静态顶部内边距计算。
        //
        //    系统的通知顶部内边距 = lerp(getKeyguardNotificationStaticPadding(),
        //                              mQsMaxExpansionHeight, QS 展开比例)
        //    也就是：静止状态用「静态值」，QS 展开时把它插值到 QS 高度，
        //    通知就被系统自己往下推，磁贴自然露出来。
        //
        //    以前我们每帧把 mTopPadding 强写成 64dp，等于和系统抢这个字段：
        //    系统算 609 → 我们写 96 → 触发 layout → 系统又算 609 —— 日志里
        //    「applyTopPadding: 609 -> 96」刷了几十次就是这个死循环，QS 也
        //    永远推不下去。改成只改「静态值」这一端，插值仍然由系统做：
        //    静止时 = 96（顶格），展开时 = lerp(96, QS高度, 比例)（照常露出）。
        try {
            XposedHelpers.findAndHookMethod(npv, "getKeyguardNotificationStaticPadding",
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (!Config.lockRelayout || !sKeyguardShowing) {
                                return;
                            }
                            if (!(param.getResult() instanceof Integer)) {
                                return;
                            }
                            int cur = (Integer) param.getResult();
                            int target = dp(sDensity <= 0 ? 1.5f : sDensity, 64);
                            // 只往下压，不往上抬：系统若已经算出更小的值（例如
                            // 旁路锁屏 headsUp 内边距），保持系统值更安全。
                            if (cur > target) {
                                SafeHook.setResult(param, target);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: keyguard static padding hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook keyguard static padding failed: " + t);
        }
    }

    /** QS 展开状态翻转时的处理：展开就还原锁屏布局，收起则重新施加。 */
    private static void onQsExpandedChanged(boolean now, String from) {
        if (now == sQsExpanded) {
            return;
        }
        sQsExpanded = now;
        XposedBridge.log("SettingsEnhance: qs expanded=" + now + " (" + from + ")");
        // 每次展开 QS 都刷新一次铅笔的锁屏门禁：用户只可能在面板收起时去模块 App
        // 改「允许锁屏点铅笔」，所以「展开时对齐」等于改完立刻可见，且不依赖
        // ContentObserver 有没有收到回调。
        if (now) {
            com.zyb.settingsenhance.qs.QsHook.onKeyguardShowingChanged();
        }
        final View root = sShadeRoot;
        if (now) {
            // QS 拉下来了：把锁屏那套「右半屏通知」还原，磁贴才有位置。
            if (sKeyguardShowing) {
                restoreLockLayout();
            }
        } else if (root != null) {
            // 收起：下一帧重新施加锁屏布局（此刻面板动画刚结束）。
            root.post(new Runnable() {
                @Override
                public void run() {
                    try {
                    applyPositions(root);
                    } catch (Throwable t) {
                        SafeHook.log("runnable failed: " + t);
                    }
                }
            });
        }
    }

    /** 上一次布局门禁日志的原因：只在原因变化时打一条，避免每帧刷屏。 */
    private static volatile String sLastGate = "";

    private static void logGate(String reason) {
        if (reason.equals(sLastGate)) {
            return;
        }
        sLastGate = reason;
        XposedBridge.log("SettingsEnhance: 布局门禁 -> " + reason);
    }

    /**
     * 只把时钟的水平位置钉回左侧，不碰垂直位置和透明度。
     *
     * <p>用在「锁屏还看得见、但已经是非锁屏状态」的解锁过渡期：这时系统会重排
     * 时钟（把 translationX 清零、视觉上回到屏幕中央），而日期仍被我们钉在左边，
     * 结果就是解锁瞬间时钟从左边「跳」回中间。这里把水平位移补回去，
     * 让它跟着淡出动画一起消失在左边。
     */
    private static void realignClockHorizontal(View root) {
        try {
            View statusView = findClock(root);
            if (statusView == null) {
                return;
            }
            Object clockObj = XposedHelpers.getObjectField(statusView, "mClockView");
            if (!(clockObj instanceof ViewGroup)) {
                return;
            }
            ViewGroup switchView = (ViewGroup) clockObj;
            int screenW = root.getWidth() > 0
                    ? root.getWidth() : root.getResources().getDisplayMetrics().widthPixels;
            float targetLeft = screenW * CLOCK_LEFT_FRACTION;
            String[] frames = {"mClockFrame", "mLargeClockFrame"};
            String[] clocks = {"mClockView", "mLargeClockView"};
            for (int i = 0; i < frames.length; i++) {
                Object o;
                try {
                    o = XposedHelpers.getObjectField(switchView, frames[i]);
                } catch (Throwable t) {
                    continue;
                }
                if (!(o instanceof View)) {
                    continue;
                }
                View frame = (View) o;
                if (frame.getWidth() <= 0) {
                    continue;
                }
                if (frame.getWidth() >= screenW * 0.9f) {
                    // 全屏宽的帧（解锁/密码界面用的大钟）：文字在帧内是居中的，
                    // 改 translation 会把整帧推走但文字还是居中，只能改内部
                    // 时钟 view 的 gravity + 左边距。
                    Object cvObj = null;
                    try {
                        cvObj = XposedHelpers.getObjectField(switchView, clocks[i]);
                    } catch (Throwable t) {
                        // 字段不存在就走下面的遍历兜底
                    }
                    if (cvObj instanceof View) {
                        applyStartLayout((View) cvObj, (int) targetLeft);
                    } else if (frame instanceof ViewGroup) {
                        ViewGroup fg = (ViewGroup) frame;
                        for (int j = 0; j < fg.getChildCount(); j++) {
                            applyStartLayout(fg.getChildAt(j), (int) targetLeft);
                        }
                    }
                    continue;
                }
                float tx = targetLeft - frame.getLeft();
                if (pinFrameLeft(frame, (int) targetLeft)) {
                    if (Math.abs(frame.getTranslationX()) > 0.5f) {
                        frame.setTranslationX(0f);
                    }
                    continue;
                }
                if (Math.abs(frame.getTranslationX() - tx) > 0.5f) {
                    frame.setTranslationX(tx);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 用父容器（RelativeLayout）的布局规则把时钟帧原生贴到左侧。
     *
     * <p>为什么不用 translationX：系统在每次重排、以及解锁/密码界面的过渡动画里
     * 都会把 translationX 重置回 0，视觉上就是时钟「闪回屏幕中央」。
     * 改布局规则是持久位置，系统重置 translation 也不会动它。
     *
     * @return true 表示已经按原生方式定位好了（调用方不需要再写 translation）
     */
    private static boolean pinFrameLeft(View frame, int leftMargin) {
        try {
            ViewParent p = frame.getParent();
            if (!(p instanceof RelativeLayout)) {
                return false;
            }
            ViewGroup.LayoutParams lp = frame.getLayoutParams();
            if (!(lp instanceof RelativeLayout.LayoutParams)) {
                return false;
            }
            RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
            int[] rules = rlp.getRules();
            boolean already = rules[RelativeLayout.ALIGN_PARENT_LEFT] == RelativeLayout.TRUE
                    && rules[RelativeLayout.CENTER_HORIZONTAL] == 0
                    && rules[RelativeLayout.CENTER_IN_PARENT] == 0
                    && rlp.leftMargin == leftMargin;
            if (already) {
                return true;
            }
            rlp.removeRule(RelativeLayout.CENTER_HORIZONTAL);
            rlp.removeRule(RelativeLayout.CENTER_IN_PARENT);
            rlp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
            rlp.leftMargin = leftMargin;
            frame.setLayoutParams(rlp);
            android.util.Log.i("SettingsEnhance", "pinFrameLeft: margin=" + leftMargin);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把 view 在父容器里改成「贴左 + 指定左边距」，值没变就不写（防抖）。 */
    private static void applyStartLayout(View v, int leftMargin) {
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (!(lp instanceof FrameLayout.LayoutParams)) {
                return;
            }
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            int wantGravity = Gravity.START | Gravity.CENTER_VERTICAL;
            if (flp.gravity == wantGravity && flp.leftMargin == leftMargin) {
                return;
            }
            flp.gravity = wantGravity;
            flp.leftMargin = leftMargin;
            v.setLayoutParams(flp);
            android.util.Log.i("SettingsEnhance", "realignClock: " + v.getClass().getSimpleName()
                    + " -> START margin=" + leftMargin);
        } catch (Throwable ignored) {
        }
    }

    /** 把时钟和通知的位移重新压回去（onLayout 之后调用）。 */
    private static void applyPositions(View root) {
        try {
            sShadeRoot = root;
            // 时钟样式和布局重排是两件独立的事：不能放在 lockRelayout 的 return 后面，
            // 否则只开「时钟双行」、不开「布局重排」时永远执行不到。
            // QS 容器没有覆写 onAttachedToWindow，hook 不上，改在这里驱动初始化。
            // 必须放在 lockRelayout 判断之前：QS 翻页和锁屏布局是两个独立功能。
            try {
                com.zyb.settingsenhance.qs.QsHook.maybeInit(root);
            } catch (Throwable ignored) {
            }
            if (!Config.lockRelayout) {
                restoreLockLayout();
                return;
            }
            // 视图可能晚于 onAttachedToWindow 才 inflate 完（时钟树尤其晚），
            // 每次布局都尝试补挂一次，挂过就直接返回。
            installClockLayoutListener(root);
            hookShadeTouch(root);
            observeLockConfig(root);
            // 手指正在拖面板：一帧都不许写。写 LayoutParams / translation / padding
            // 都会 requestLayout，把系统的下拉动画打断 —— QS 展不开就是这么来的。
            if (sPanelDragging) {
                logGate("拖动中");
                return;
            }
            // 「双行时钟」是**样式**，「布局重排」是**位置**，两件事必须解耦：
            // 以前 forceLargeClock 埋在下面「真锁屏」分支里，于是
            //   · 解锁过渡（sKeyguardShowing=false）时根本轮不到它 → 双行失效；
            //   · 面板展开/拖动提前 return 时也轮不到 → 下拉后样式又跳回单行。
            // 放到这里（所有位置计算之前、所有 return 之后），任何状态下样式都先定好，
            // 位置再按各自分支处理，两者互不吞并。
            forceLargeClock();
            // 关键：这些重排只在「锁屏」状态下生效。解锁后下拉状态栏时，同一套
            // notification_stack_scroller / 时钟容器承载的是 Quick Settings 面板，
            // 若继续把通知容器压成 50% 宽钉右上角，会把 QS 磁贴遮挡、布局错乱。
            //
            // 注意：光「不施加」不够——锁屏时已经写进 LayoutParams 的值会一直留着，
            // 所以这里除了判断状态，还要在解锁时主动还原（restoreLockLayout）。
            // 状态用系统真实值校准一次，避免 setShowingLocked 没回调时判断失效。
            boolean showing = keyguardShowingNow();
            if (showing != sKeyguardShowing) {
                sKeyguardShowing = showing;
                XposedBridge.log("SettingsEnhance: keyguard showing=" + showing + "（校准）");
                com.zyb.settingsenhance.qs.QsHook.onKeyguardShowingChanged();
            }
            if (!showing) {
                logGate("非锁屏");
                // 通知容器必须先还原，否则解锁后下拉会把 QS 磁贴整块盖住。
                restoreLockLayout();
                // 但「下拉/上滑解锁」的过程中锁屏仍然可见：系统会重新布局，
                // 把时钟的水平位移清零、动画回屏幕中央，而日期还留在左边——
                // 用户看到的就是「解锁时时钟位置异常」。这里只把水平位置按回去，
                // 垂直位置和淡出动画交给系统，避免和动画抢帧。
                View clockNow = findClock(root);
                if (clockNow != null && clockNow.isShown() && clockNow.getAlpha() > 0.01f) {
                    realignClockHorizontal(root);
                }
                return;
            }
            // 锁屏态但面板已经展开：系统正在用同一套 View 承载 QS 面板，继续压
            // 「右半屏通知 + 固定时钟」会把磁贴埋掉。判据：
            //   1) sQsExpanded：QS 展开回调
            //   2) 通知列表的 mTopPadding 被推大 —— QS 让位时系统会把通知往下推
            //      （lerp 到 QS 高度），这是最可靠的信号。
            //      注意必须读 mTopPadding 字段：NotificationStackScrollLayout 把
            //      内边距记在 mTopPadding 里，View.getPaddingTop() 恒为 0，
            //      以前读 getPaddingTop() 导致这条判据一次都没生效过。
            View stackNow = find(root, "notification_stack_scroller");
            int topPad = 0;
            if (stackNow != null) {
                try {
                    topPad = XposedHelpers.getIntField(stackNow, "mTopPadding");
                } catch (Throwable ignored) {
                }
            }
            int padTop = topPad > 0 ? topPad : (stackNow == null ? 0 : stackNow.getPaddingTop());
            int basePad = dp(sDensity <= 0 ? 1.5f : sDensity, 64);
            boolean panelOpen = sQsExpanded || padTop > basePad + 8;
            if (panelOpen) {
                logGate("面板展开中 pad=" + padTop + " qs=" + sQsExpanded);
                restoreLockLayout();
                return;
            }
            logGate("施加");
            // 视图被系统重建过（旋转/重配）时旧快照失效：快照里的 View 已经脱离窗口，
            // 还原写回去也没用，还会导致新树永远拍不到快照。
            if (sSnap != null && (sSnap.stack == null || !sSnap.stack.isAttachedToWindow())) {
                sSnap = null;
                sLayoutDirty = false;
            }
            // 第一次重排前拍快照（之后所有改动都靠它还原）
            if (sSnap == null) {
                sSnap = new Snapshot();
                takeSnapshot(root);
            }
            sLayoutDirty = true;
            forceLargeClock();
            // 时钟水平贴左：改 KeyguardStatusView 内部 mClockView 里 TextView 的 gravity。
            // 垂直居中交给 hookClockPosition（getClockY），那里是位置的源头，
            // 在这里再 setX/setY 会和它打架，所以这里只做水平对齐。
            alignClockStart(root);
            alignDateStart(root);

            // 通知：右侧顶部。只改 LayoutParams（gravity + width + topMargin），
            // 不做 translationX/Y——那些会被 NotificationPanelView 动画反复覆盖，
            // 是之前通知「拉不动/被弹回」的根源。
            positionStackTopEnd(root);
        } catch (Throwable t) {
            android.util.Log.e("SettingsEnhance", "applyPositions failed: " + t);
        }
    }

    /** 通知列表：钉到屏幕右上角（时钟右侧），从顶部往下排。 */
    private static void positionStackTopEnd(View root) {
        View stack = find(root, "notification_stack_scroller");
        if (stack == null) {
            android.util.Log.w("SettingsEnhance", "posStack: scroller null");
            return;
        }
        int screenW = root.getWidth();
        int screenH = root.getHeight();
        if (screenW <= 0) {
            screenW = root.getResources().getDisplayMetrics().widthPixels;
        }
        if (screenH <= 0) {
            screenH = root.getResources().getDisplayMetrics().heightPixels;
        }
        float density = root.getResources().getDisplayMetrics().density;
        // 左右从屏幕正中平均切开：通知占右半屏，宽度正好 50%，左缘贴正中分界线，
        // 右缘贴屏幕边缘（rightMargin=0）。
        int width = screenW / 2;
        ViewGroup.LayoutParams lp = stack.getLayoutParams();
        String parentName = (stack.getParent() instanceof View)
                ? ((View) stack.getParent()).getClass().getName() : "?";
        android.util.Log.i("SettingsEnhance", "posStack: lp="
                + (lp == null ? "null" : lp.getClass().getName())
                + " parent=" + parentName
                + " stack.left=" + stack.getLeft() + " top=" + stack.getTop()
                + " w=" + stack.getWidth() + " paddingL=" + stack.getPaddingLeft()
                + " paddingR=" + stack.getPaddingRight());
        dumpStackChildren(stack);
        // 父容器是 ConstraintLayout（NotificationsQuickSettingsContainer）。
        // 只改「水平」：宽度 50%、靠右。**绝不动 top / height**——
        // 一旦把顶边钉死、高度固定，QS 展开时通知列表就没有「下移让位」的余地
        // （系统靠 top padding + 容器高度变化露出磁贴），磁贴会被整块埋掉。
        pinEndOnly(stack, 0, width);
        // 关键：约束改了 left/top，但 NotificationStackScrollLayout 身上还有
        // translationY/translationX 把它往下/右推（NotificationPanelView 动画设的）。
        // 必须清零，否则视觉上通知还是在底部。
        if (Math.abs(stack.getTranslationY()) > 1f) {
            stack.setTranslationY(0f);
        }
        if (Math.abs(stack.getTranslationX()) > 1f) {
            stack.setTranslationX(0f);
        }
        // mSidePaddings 是锁屏通知条目左右缩进（实测=275px），把通知卡片压成中间
        // 一条窄条。压成 0 让通知条目填满整个 50% 容器，左缘贴正中分界线、右缘贴屏幕边。
        clearSidePaddings(stack);
        // 锁屏静止态要「顶格」：这件事已经改由「接管系统静态内边距计算」来实现
        // （见 hookPanelExpansion 第 3 段），这里不再每帧强写 mTopPadding —— 强写会和
        // 系统的计算互相覆盖，形成 layout 死循环，同时把「QS 展开时通知下移让位」
        // 这条通道彻底堵死。

        android.util.Log.i("SettingsEnhance", "posStack 之后: left=" + stack.getLeft()
                + " top=" + stack.getTop() + " w=" + stack.getWidth()
                + " ty=" + stack.getTranslationY() + " tx=" + stack.getTranslationX()
                + " paddingTop=" + stack.getPaddingTop()
                + " h=" + stack.getHeight());
        logQsState(stack);
    }

    /** 把通知列表的顶部内边距设成指定值（值不变不写，避免触发多余的 layout）。 */
    private static void applyStackTopPadding(View stack, int pad) {
        try {
            int cur = XposedHelpers.getIntField(stack, "mTopPadding");
            if (cur == pad) {
                return;
            }
            XposedHelpers.callMethod(stack, "setTopPadding", pad, false);
            android.util.Log.i("SettingsEnhance",
                    "applyTopPadding: " + cur + " -> " + pad);
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "applyTopPadding failed: " + t);
        }
    }

    /** 诊断用：QS 到底「没展开」还是「展开了被埋住」，靠这两组数字区分。 */
    private static long sLastQsLog;

    private static void logQsState(View stack) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastQsLog < 1500L) {
            return;
        }
        sLastQsLog = now;
        try {
            int mpad = -1;
            try {
                mpad = XposedHelpers.getIntField(stack, "mTopPadding");
            } catch (Throwable ignored) {
            }
            StringBuilder sb = new StringBuilder("QS 状态: stack.mTopPadding=")
                    .append(mpad)
                    .append(" stack.h=").append(stack.getHeight())
                    .append(" stack.vis=").append(stack.getVisibility());
            View root = sShadeRoot;
            View quick = root == null ? null : find(root, "quick_qs_panel");
            if (quick == null) {
                sb.append(" quick_qs_panel=null");
            } else {
                sb.append(" quick.h=").append(quick.getHeight())
                        .append(" quick.vis=").append(quick.getVisibility())
                        .append(" quick.y=").append(quick.getY());
                View parent = (View) quick.getParent();
                if (parent != null) {
                    sb.append(" qsParent.h=").append(parent.getHeight())
                            .append(" qsParent.vis=").append(parent.getVisibility());
                }
            }
            android.util.Log.i("SettingsEnhance", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 把 NotificationStackScrollLayout 的 mSidePaddings 压成 0，通知条目填满容器。 */
    private static void clearSidePaddings(View stack) {
        try {
            Object cur = XposedHelpers.getObjectField(stack, "mSidePaddings");
            if (cur instanceof Integer && (Integer) cur != 0) {
                XposedHelpers.setIntField(stack, "mSidePaddings", 0);
                // 不 requestLayout，避免与 onLayout 兜底 hook 互相触发死循环；
                // 真正的贴满是靠 onLayout after 里强制子条目 left=0。
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "clearSidePaddings failed: " + t);
        }
    }


    /** 一次性 dump 通知 stack 的子条目宽度，定位「卡片比容器窄」的原因。 */
    private static boolean sDumpedStack;

    private static void dumpStackChildren(View stack) {
        if (sDumpedStack) {
            return;
        }
        sDumpedStack = true;
        // 布局稳定后再 dump，通知条目是动态 add 的，第一次布局时还没就位。
        stack.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                dumpStackNow(stack);
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        }, 400);
    }

    private static void dumpStackNow(View stack) {
        try {
            if (!(stack instanceof ViewGroup)) {
                return;
            }
            ViewGroup vg = (ViewGroup) stack;
            StringBuilder sb = new StringBuilder("dumpStackNow stackW=" + stack.getWidth()
                    + " left=" + stack.getLeft()
                    + " padL=" + stack.getPaddingLeft() + " padR=" + stack.getPaddingRight()
                    + " children=" + vg.getChildCount());
            // 反射读控制水平缩进的字段
            String[] fields = {"mPaddingStart", "mPaddingEnd", "mUnlockScrimState",
                    "mKeyguardStateController", "mFractionToShade", "mSidePaddings",
                    "mBarState", "mState"};
            for (String fn : fields) {
                try {
                    Object v = XposedHelpers.getObjectField(stack, fn);
                    if (v != null) {
                        sb.append(" ").append(fn).append("=").append(v);
                    }
                } catch (Throwable ignored) {
                }
            }
            // 探测含 Side/Padding/Width 的方法签名，定位真正的缩进计算源
            StringBuilder methods = new StringBuilder();
            try {
                for (java.lang.reflect.Method m : stack.getClass().getDeclaredMethods()) {
                    String mn = m.getName();
                    if (mn.equals("updateSidePadding") || mn.equals("setIsFullWidth")
                            || mn.equals("setSidePaddings") || mn.equals("getSidePaddings")) {
                        methods.append(" ").append(mn).append("(");
                        Class<?>[] ps = m.getParameterTypes();
                        for (int k = 0; k < ps.length; k++) {
                            if (k > 0) methods.append(",");
                            methods.append(ps[k].getSimpleName());
                        }
                        methods.append(")");
                    }
                }
            } catch (Throwable ignored) {
            }
            sb.append("\n  SIG:").append(methods);
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                sb.append("\n  [").append(i).append("] ").append(c.getClass().getSimpleName())
                        .append(" left=").append(c.getLeft())
                        .append(" w=").append(c.getWidth())
                        .append(" transX=").append(c.getTranslationX());
                ViewGroup.LayoutParams lp = c.getLayoutParams();
                if (lp != null) {
                    sb.append(" lpW=").append(lp.width);
                    if (lp instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                        sb.append(" ml=").append(mlp.leftMargin)
                                .append(" mr=").append(mlp.rightMargin);
                    }
                }
            }
            android.util.Log.i("SettingsEnhance", sb.toString());
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "dumpStackNow failed: " + t);
        }
    }

    /**
     * 通知内容默认从底部往上堆（锁屏/收起状态），即使 notification_stack_scroller
     * 容器被钉到右上角，通知条目仍然显示在容器底部。
     *
     * <p>NotificationStackScrollLayout 用 mTopPadding 控制通知从顶部往下排的起点，
     * 锁屏时它把 mTopPadding 设得很大（约等于整屏高），把通知压到底部。
     * hook updateTopPadding / setTopPadding，把 padding 压成 0，通知就从顶部开始排。
     */
    private static void hookStackLayout(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(
                    "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout", cl);
            if (cls == null) {
                XposedBridge.log("SettingsEnhance: NotificationStackScrollLayout not found");
                return;
            }
            // 绝对不能再压 top padding：QS 的磁贴在视图层级上位于通知容器的下层
            // （status_bar_expanded.xml 里 qs_frame 排在 notification_stack_scroller 前面），
            // 系统露出 QS 的唯一手段就是把通知列表的 top padding 往下推到
            // 「QS 展开高度」，磁贴才透得出来。以前把 padding 压成 0，等于把 QS
            // 整块埋进通知列表底下 —— 就是「锁屏下拉看不到快捷设置」的直接原因。
            // setIsFullWidth(false) 是锁屏把通知缩窄（非全宽）的开关，强制传 true。
            XC_MethodHook fullWidth = new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (!Config.lockRelayout || !sKeyguardShowing
                            || sQsExpanded) {
                        return;
                    }
                    if (param.args.length > 0 && param.args[0] instanceof Boolean) {
                        param.args[0] = Boolean.TRUE;
                    }
                }
            };
            XposedHelpers.findAndHookMethod(cls, "setIsFullWidth", boolean.class, fullWidth);
            // updateSidePadding(int,int) 是 mSidePaddings 的计算源头，两个参数都压 0。
            XC_MethodHook zeroSide = new SafeHook() {
                @Override
                protected void safeBefore(MethodHookParam param) {
                    if (!Config.lockRelayout || !sKeyguardShowing
                            || sQsExpanded) {
                        return;
                    }
                    for (int i = 0; i < param.args.length; i++) {
                        if (param.args[i] instanceof Integer) {
                            param.args[i] = 0;
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(cls, "updateSidePadding", int.class, int.class, zeroSide);
            XposedBridge.log("SettingsEnhance: stack top padding hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook stack top padding failed: " + t);
        }
    }

    /**
     * 延迟 + 重试地应用锁屏布局。
     *
     * <p>第一次在锁屏 inflate 后 800ms 尝试；如果配置全是 false（多半是
     * provider 还没就绪），每 1.5 秒再试一次，最多 5 次。
     * 一旦读到任意一个开关打开，就立刻应用。
     */
    private static void scheduleRelayout(final View root, final int attempt) {
        long delay = attempt == 0 ? 800L : 1500L;
        root.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Config.forceRefresh(root.getContext());
                    boolean doRelayout = Config.lockRelayout;
                    boolean doStyle = Config.lockNotifyStyle;
                    android.util.Log.i("SettingsEnhance", "lock config attempt=" + attempt
                            + " relayout=" + doRelayout + " style=" + doStyle);
                    if (doRelayout || doStyle || attempt >= 4) {
                        relayout(root, doRelayout, doStyle);
                    } else {
                        scheduleRelayout(root, attempt + 1);
                    }
                } catch (Throwable t) {
                    android.util.Log.i("SettingsEnhance", "scheduleRelayout failed: " + t);
                }
            }
        }, delay);
    }

    /**
     * 布局重排：时钟挪到左上角、通知放到时钟右侧、相机放到右下角。
     *
     * <p>全部用 LayoutParams + 缩放实现，不改布局文件，也不动
     * `KeyguardSecurityContainer`（密码界面）——它在另一条视图链上，
     * 位置和层级都不受影响，所以密码照常能输。
     */
    private static void relayout(View root, boolean doRelayout, boolean doStyle) {
        try {
            Context ctx = root.getContext();
            int screenW = root.getWidth();
            int screenH = root.getHeight();
            if (screenW <= 0 || screenH <= 0) {
                screenW = ctx.getResources().getDisplayMetrics().widthPixels;
                screenH = ctx.getResources().getDisplayMetrics().heightPixels;
            }
            float density = ctx.getResources().getDisplayMetrics().density;
            sDensity = density;

            if (doRelayout) {
                // 时钟和通知的定位已统一收敛到 applyPositions（onLayout 后持续生效），
                // 这里不再重复设置，避免两套逻辑互相覆盖。这里只做：
                // 1) 相机归位。
                // 注意：不再对时钟做 0.62 缩放——缩放会让时钟变小、且与 getClockY
                // 的垂直居中计算错位（statusH 是未缩放高度），导致时钟看起来不居中。
                View clock = findClock(root);
                if (clock != null) {
                    clock.setPivotX(0f);
                    clock.setPivotY(0f);
                    clock.setScaleX(1.0f);
                    clock.setScaleY(1.0f);
                }

                // 相机：右下角
                View camera = find(root, "camera_button");
                if (camera != null) {
                    FrameLayout.LayoutParams lp = frameLp(camera);
                    if (lp != null) {
                        lp.gravity = Gravity.BOTTOM | Gravity.END;
                        lp.rightMargin = dp(density, 56);
                        lp.bottomMargin = dp(density, 56);
                        camera.setLayoutParams(lp);
                    }
                    camera.setVisibility(View.VISIBLE);
                }
            }

            if (doStyle) {
                styleNotifications(root, density);
            }
            android.util.Log.i("SettingsEnhance", "relayout done " + screenW + "x" + screenH
                    + " relayout=" + doRelayout + " style=" + doStyle);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: lockscreen relayout failed: " + t);
        }
    }

    /** 通知列表美化：圆角半透明底板 + 内边距，让通知看起来是一张浮起来的卡片。 */
    private static void styleNotifications(View root, float density) {
        try {
            View stack = find(root, "notification_stack_scroller");
            if (stack == null) {
                return;
            }
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x40FFFFFF);
            bg.setCornerRadius(dp(density, 26));
            stack.setBackground(bg);
            int pad = dp(density, 14);
            stack.setPadding(pad, pad, pad, pad);
            if (stack instanceof ViewGroup) {
                ((ViewGroup) stack).setClipToPadding(false);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: notification style failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 密码界面保护

    /**
     * 密码 / 图案 / PIN 界面出现时，把时钟和通知藏起来：
     * 一来不会被重排后的布局挡住，二来避免误触。
     * 界面退出后再放出来。
     *
     * <p>挂点修正：这版 MTK 的 KeyguardSecurityContainer 没覆写
     * `onVisibilityChanged`（原 hook 一直 NoSuchMethodError，功能其实从未生效）。
     * 真正能反映「密码界面显示/隐藏」的是它自己的生命周期回调：
     * `onResume(mode, faceAuth)` 在密码界面展示时调用，`onPause()` 在退出时调用
     * （见 KeyguardSecurityContainerController）。
     */
    private static void hookSecurityContainer(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_SECURITY, cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: KeyguardSecurityContainer not found");
            return;
        }
        XC_MethodHook onShown = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                setSecurityCover((View) param.thisObject, true);
            }
        };
        XC_MethodHook onHidden = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                setSecurityCover((View) param.thisObject, false);
            }
        };
        try {
            XposedBridge.hookAllMethods(cls, "onResume", onShown);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook security onResume failed: " + t);
        }
        try {
            XposedBridge.hookAllMethods(cls, "onPause", onHidden);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook security onPause failed: " + t);
        }
        XposedBridge.log("SettingsEnhance: security container hooked (onResume/onPause)");
    }

    /** 密码界面显示时藏起时钟/通知，退出时恢复。 */
    private static void setSecurityCover(View self, boolean showSecurity) {
        try {
            View root = self.getRootView();
            if (root == null) {
                return;
            }
            sBypassVisibilityGate = true;
            try {
                setVisible(root, "keyguard_status_view", !showSecurity);
                setVisible(root, "notification_stack_scroller", !showSecurity);
            } finally {
                sBypassVisibilityGate = false;
            }
            XposedBridge.log("SettingsEnhance: security container "
                    + (showSecurity ? "shown, clock/notify hidden" : "hidden, clock/notify restored"));
        } catch (Throwable t) {
            sBypassVisibilityGate = false;
            XposedBridge.log("SettingsEnhance: security guard failed: " + t);
        }
    }

    /**
     * 锁屏时钟：单行 `09:32` 还是双行 `07 / 31`。
     *
     * <p>坑点：AOSP 12 的 `AnimatableClockView` **没有** `setTextStyle(int)`
     * 这种样式开关。单行/双行是两个独立的 View：
     *
     * <pre>
     *   id/lockscreen_clock_view        → animatable_clock_view         小钟（单行）
     *   id/lockscreen_clock_view_large  → animatable_clock_view_large   大钟（双行）
     * </pre>
     *
     * <p>`KeyguardClockSwitch.willSwitchToLargeClock(hasVisibleNotifications)` 负责切换：
     * `useLargeClock = !hasVisibleNotifications`，也就是「有通知用小钟、没通知用大钟」。
     *
     * <p>但实测这个方法的调用时机不可靠——只在通知可见性变化时才触发，
     * 锁屏刚起来时根本不调，所以光改它的参数不生效。
     * 真正的做法是：在 `onFinishInflate` 时把两个 Frame 的引用缓存下来，
     * 之后每次布局后主动把大钟加回视图树并显示。
     */
    private static void hookClockStyle(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.keyguard.KeyguardClockSwitch", cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: KeyguardClockSwitch not found");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "onFinishInflate", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        sClockSwitch = (ViewGroup) param.thisObject;
                        sSmallClockFrame = (View) XposedHelpers.getObjectField(
                                param.thisObject, "mClockFrame");
                        sLargeClockFrame = (View) XposedHelpers.getObjectField(
                                param.thisObject, "mLargeClockFrame");
                        XposedBridge.log("SettingsEnhance: clock frames cached small="
                                + (sSmallClockFrame != null)
                                + " large=" + (sLargeClockFrame != null));
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: cache clock frames failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook clock inflate failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "willSwitchToLargeClock",
                    boolean.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (Config.lockClockDouble) {
                                    param.args[0] = false;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: clock style hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook clock style failed: " + t);
        }

        // 时钟细体样式：AnimatableClockView 的字重最终经 setTextStyle(weight, ...) 传给
        // TextAnimator（设到它内部 paint 的 'wght'）。mLockScreenWeight 是 final 字段，
        // 反射改字段可能被 JIT 内联优化掉，不可靠。直接 hook setTextStyle 把 weight
        // 参数改成 100（thin）最稳。
        try {
            Class<?> acv = XposedHelpers.findClassIfExists(
                    "com.android.keyguard.AnimatableClockView", cl);
            if (acv != null) {
                XposedHelpers.findAndHookMethod(acv, "setTextStyle",
                        int.class, float.class, Integer.class, boolean.class,
                        long.class, long.class, Runnable.class,
                        new SafeHook() {
                            @Override
                            protected void safeBefore(MethodHookParam param) {
                                try {
                                    param.args[0] = 100; // weight -> thin
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                XposedBridge.log("SettingsEnhance: AnimatableClockView setTextStyle hooked");
            } else {
                XposedBridge.log("SettingsEnhance: AnimatableClockView not found");
            }

            // 时间补零：MTK 的 clock_24hr_format="Hm"（H=单数小时不补零），
            // 导致 7:48 而不是 07:48。hook refreshFormat 后把 mFormat 改成补零格式。
            // 同时在这里把字体设为细体（sans-serif-thin）——必须在 refreshTime()->setText()
            // 之前设置 typeface，这样 Layout 才会用细体排版（TextAnimator 读 layout.getPaint()）。
            if (acv != null) {
                XposedHelpers.findAndHookMethod(acv, "refreshFormat",
                        new SafeHook() {
                            @Override
                            protected void safeBefore(MethodHookParam param) {
                                try {
                                    ((android.widget.TextView) param.thisObject)
                                            .setTypeface(android.graphics.Typeface.create(
                                                    "sans-serif-thin",
                                                    android.graphics.Typeface.NORMAL));
                                } catch (Throwable ignored) {
                                }
                            }
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                try {
                                    boolean is24 = android.text.format.DateFormat
                                            .is24HourFormat((Context) ((View) param.thisObject)
                                                    .getContext());
                                    // 时间补零（MTK 默认 "H:m" → 7:48）不能顺手把双行格式写死：
                                    // 双行靠的就是格式里的换行（系统常量 "HH\nmm"），
                                    // 以前这里无条件写 "HH:mm"，等于把「双行显示」整段覆盖掉，
                                    // 于是开了双行也只是变成大号单行 —— 这就是「只能实现一个」。
                                    // 现在按开关 + 是否大钟视图给对应格式。
                                    boolean isLarge = false;
                                    try {
                                        Object large = sClockSwitch == null ? null
                                                : XposedHelpers.getObjectField(
                                                        sClockSwitch, "mLargeClockView");
                                        isLarge = large != null && large == param.thisObject;
                                    } catch (Throwable ignored) {
                                    }
                                    boolean dbl = Config.lockClockDouble && isLarge;
                                    CharSequence fmt;
                                    if (is24) {
                                        fmt = dbl ? "HH\nmm" : "HH:mm";
                                    } else {
                                        fmt = dbl ? "hh\nmm" : "hh:mm";
                                    }
                                    XposedHelpers.setObjectField(
                                            param.thisObject, "mFormat", fmt);
                                    // 原方法已经用旧格式刷过一次文字了，这里按新格式补刷一次，
                                    // 否则要等到下一分钟才变成双行（看起来就像「开关没反应」）。
                                    try {
                                        XposedHelpers.callMethod(param.thisObject, "refreshTime");
                                    } catch (Throwable ignored) {
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log("SettingsEnhance: set mFormat failed: " + t);
                                }
                            }
                        });
                XposedBridge.log("SettingsEnhance: AnimatableClockView refreshFormat hooked");
            }

            // 日期细体：KeyguardSliceTextView 构造函数硬编码 setTypeface(MONOSPACE)，
            // 且 setText() 会触发 updatePadding。在 alignDateView 里调 setTypeface 会被
            // 后续逻辑覆盖。这里 hook setText，在 super 之前强制设 sans-serif-thin。
            try {
                Class<?> kstv = XposedHelpers.findClassIfExists(
                        "com.android.keyguard.KeyguardSliceView$KeyguardSliceTextView", cl);
                if (kstv != null) {
                    XposedHelpers.findAndHookMethod(kstv, "setText",
                            CharSequence.class, android.widget.TextView.BufferType.class,
                            new SafeHook() {
                                @Override
                                protected void safeBefore(MethodHookParam param) {
                                    try {
                                        // 文字自带 StyleSpan(BOLD)（KeyguardSliceProvider 里
                                        // 的 BOLD_STYLE），会把细体合成加粗，必须剥掉。
                                        CharSequence cs = (CharSequence) param.args[0];
                                        if (cs instanceof android.text.Spanned) {
                                            android.text.SpannableString ss =
                                                    new android.text.SpannableString(cs);
                                            android.text.style.StyleSpan[] spans =
                                                    ss.getSpans(0, ss.length(),
                                                            android.text.style.StyleSpan.class);
                                            for (android.text.style.StyleSpan sp : spans) {
                                                ss.removeSpan(sp);
                                            }
                                            param.args[0] = ss;
                                        }
                                        applyDateThinTypeface(
                                                (android.widget.TextView) param.thisObject);
                                    } catch (Throwable ignored) {
                                    }
                                }
                            });
                    XposedBridge.log("SettingsEnhance: KeyguardSliceTextView setText hooked (thin)");
                }
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: hook date thin font failed: " + t);
            }

            // 兜底拦截：KeyguardSliceTextView 构造里写死 setTypeface(MONOSPACE)，
            // 且上层布局会反复重置字体。直接在 TextView.setTypeface 上过滤，
            // 只要目标是日期控件就把字体换成缓存的 thin 实例。
            try {
                XC_MethodHook forceThin = new SafeHook() {
                    @Override
                    protected void safeBefore(MethodHookParam param) {
                        try {
                            String cn = param.thisObject.getClass().getName();
                            if (cn.endsWith("KeyguardSliceTextView")) {
                                param.args[0] = dateThinTypeface();
                                // 关键：TextAppearance 带加粗样式，会把 thin 合成加粗，
                                // 看起来还是常规粗细。style 参数必须一并清零。
                                if (param.args.length > 1) {
                                    param.args[1] = 0;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                };
                XposedHelpers.findAndHookMethod(android.widget.TextView.class, "setTypeface",
                        android.graphics.Typeface.class, int.class, forceThin);
                XposedHelpers.findAndHookMethod(android.widget.TextView.class, "setTypeface",
                        android.graphics.Typeface.class, forceThin);
                XposedBridge.log("SettingsEnhance: TextView.setTypeface forced thin for date");
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: hook TextView.setTypeface failed: " + t);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook clock font weight failed: " + t);
        }
    }

    /**
     * 强制显示大钟（双行）。
     *
     * <p>`animateClockChange` 切到小钟时会 `removeView(mLargeClockFrame)`，
     * 所以大钟可能根本不在视图树里——先判断 parent，不在就 addView 回去。
     */
    private static void forceLargeClock() {
        if (!Config.lockClockDouble) {
            return;
        }
        try {
            View large = sLargeClockFrame;
            View small = sSmallClockFrame;
            if (large == null) {
                return;
            }
            if (!sForceLogged) {
                sForceLogged = true;
                android.util.Log.i("SettingsEnhance", "forceLarge cfg=" + Config.lockClockDouble
                        + " large vis=" + large.getVisibility()
                        + " size=" + large.getWidth() + "x" + large.getHeight()
                        + " parent=" + (large.getParent() != null)
                        + " small vis=" + (small == null ? -1 : small.getVisibility()));
            }
            if (!sForceLogged) {
                sForceLogged = true;
                android.util.Log.i("SettingsEnhance", "forceLarge cfg=" + Config.lockClockDouble
                        + " large vis=" + large.getVisibility()
                        + " size=" + large.getWidth() + "x" + large.getHeight()
                        + " parent=" + (large.getParent() != null)
                        + " small vis=" + (small == null ? -1 : small.getVisibility()));
            }
            if (large.getParent() == null && sClockSwitch != null) {
                sClockSwitch.addView(large);
                XposedBridge.log("SettingsEnhance: large clock re-attached");
            }
            if (large.getVisibility() != View.VISIBLE) {
                large.setVisibility(View.VISIBLE);
            }
            large.setAlpha(1f);
            large.setTranslationY(0f);
            if (small != null && small.getVisibility() != View.GONE) {
                small.setVisibility(View.GONE);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: force large clock failed: " + t);
        }
    }







    // ------------------------------------------------------------------ 锁屏状态栏

    private static void hookStatusBar(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_STATUS_BAR, cl);
        if (cls == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "onAttachedToWindow", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        if (!Config.lockHideStatusbar) {
                            return;
                        }
                        ((View) param.thisObject).setVisibility(View.GONE);
                        XposedBridge.log("SettingsEnhance: keyguard status bar hidden");
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: hide status bar failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook KeyguardStatusBarView failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 锁屏通知

    private static void hookNotificationStack(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLS_STACK, cl);
        if (cls == null) {
            XposedBridge.log("SettingsEnhance: NotificationStackScrollLayout not found");
            return;
        }
        // ① 隐藏锁屏通知：NSSL 没覆写 setVisibility，原 hook 必然 NoSuchMethodError，
        //    改挂基类 View.setVisibility + 实例门禁（只有我们这个 stack 的调用会被处理）。
        try {
            XposedHelpers.findAndHookMethod(View.class, "setVisibility", int.class,
                    new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            try {
                                if (param.thisObject != sNotifyStack) {
                                    return;
                                }
                                if (sBypassVisibilityGate) {
                                    return;
                                }
                                if (!Config.lockHideNotify || !sKeyguardShowing) {
                                    return;
                                }
                                if ((Integer) param.args[0] == View.VISIBLE) {
                                    SafeHook.setResult(param, null);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook setVisibility failed: " + t);
        }
        // ② 布局收尾：NSSL 覆写了 onLayout，是「面板每次排版结束」最可靠的挂点，
        //    用来代替装不上的 NotificationPanelView.onLayout。
        try {
            XposedHelpers.findAndHookMethod(cls, "onLayout", boolean.class,
                    int.class, int.class, int.class, int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (sNotifyStack == null) {
                                sNotifyStack = (View) param.thisObject;
                            }
                            // 节流：applyPositions 里会改 LayoutParams，而改参数又会触发
                            // 一次 layout，直接同步调用会变成「布局→改参→再布局」的自激循环
                            // （实测 10 秒 600+ 次）。限制到 ~8 次/秒即可，视觉上无差别。
                            long now = android.os.SystemClock.uptimeMillis();
                            if (now - sLastLayoutApply < 120L) {
                                return;
                            }
                            sLastLayoutApply = now;
                            applyPositions((View) param.thisObject);
                        }
                    });
            XposedBridge.log("SettingsEnhance: stack layout hooked (positions reapplied)");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook stack onLayout failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static View find(View root, String idName) {
        try {
            int id = Res.id(root.getContext(), "id", idName);
            return id == 0 ? null : root.findViewById(id);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 时钟 View 的 id 有个坑：`status_bar_expanded.xml` 里 include
     * `keyguard_status_view` 时又指定了一次 id（`ambient_indication_container`），
     * 把根节点自己的 `keyguard_status_view` id 覆盖掉了。
     * 所以两个都要试。
     */
    private static View findClock(View root) {
        View clock = find(root, "keyguard_status_view");
        if (clock == null) {
            clock = find(root, "ambient_indication_container");
        }
        return clock;
    }


    /**
     * 把时钟水平贴到左侧。
     *
     * <p>时钟结构：KeyguardStatusView(GridLayout) → mClockView(KeyguardClockSwitch，
     * RelativeLayout 全屏宽) → mClockFrame(FrameLayout，小钟，约455宽居中) /
     * mLargeClockFrame(FrameLayout，大钟，全屏宽2176) → mClockView/mLargeClockView
     * (AnimatableClockView=TextView)。
     *
     * <p>实测发现：
     * - mClockFrame 是小钟帧（left≈860 w≈455），对它 setTranslationX 贴左有效。
     * - mLargeClockFrame 是大钟帧，全屏宽 2176（left=0），时钟文字在它内部居中，
     *   对它 setTranslationX 无效。必须改它内部 mLargeClockView 的 gravity=START。
     *
     * <p>所以两条路都要走：frame 非全屏宽时平移 frame；frame 全屏宽时改内部
     * 时钟 view 的 FrameLayout gravity。
     */
    private static boolean sDumpedStatus;

    /** 一次性 dump KeyguardStatusView 及其 mClockView(KeyguardClockSwitch) 内部结构，定位日期 View。 */
    private static void dumpStatusChildren(View statusView, View root) {
        if (sDumpedStatus) {
            return;
        }
        sDumpedStatus = true;
        statusView.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                dumpStatusNow(statusView);
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        }, 400);
    }

    private static void dumpStatusNow(View statusView) {
        try {
            StringBuilder sb = new StringBuilder("dumpStatusNow class="
                    + statusView.getClass().getName()
                    + " selfW=" + statusView.getWidth() + " selfH=" + statusView.getHeight());
            if (statusView instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) statusView;
                sb.append(" children=").append(vg.getChildCount());
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View c = vg.getChildAt(i);
                    sb.append("\n  [").append(i).append("] ").append(c.getClass().getName())
                            .append(" left=").append(c.getLeft())
                            .append(" top=").append(c.getTop())
                            .append(" w=").append(c.getWidth())
                            .append(" h=").append(c.getHeight());
                    // 递归一层（进入 mClockView=KeyguardClockSwitch 找日期）
                    if (c instanceof ViewGroup) {
                        dumpTree((ViewGroup) c, sb, "    ");
                    }
                }
            }
            android.util.Log.i("SettingsEnhance", sb.toString());
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "dumpStatusNow failed: " + t);
        }
    }

    private static void dumpTree(ViewGroup vg, StringBuilder sb, String indent) {
        if (indent.length() > 12) {
            return; // 只递归到 3 层，避免 logcat 截断
        }
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            sb.append("\n").append(indent).append("[").append(i).append("] ")
                    .append(c.getClass().getSimpleName())
                    .append(" L=").append(c.getLeft())
                    .append(" T=").append(c.getTop())
                    .append(" w=").append(c.getWidth())
                    .append(" h=").append(c.getHeight());
            if (c instanceof android.widget.TextView) {
                sb.append(" text='").append(((android.widget.TextView) c).getText()).append("'");
            }
            if (c instanceof ViewGroup) {
                dumpTree((ViewGroup) c, sb, indent + "  ");
            }
        }
    }

    private static void alignClockStart(View root) {
        try {
            View statusView = findClock(root);
            if (statusView == null) {
                return;
            }
            dumpStatusChildren(statusView, root);
            Object clockObj = XposedHelpers.getObjectField(statusView, "mClockView");
            if (!(clockObj instanceof ViewGroup)) {
                return;
            }
            ViewGroup switchView = (ViewGroup) clockObj;
            float density = root.getResources().getDisplayMetrics().density;
            // 时钟/日期列定位在左半屏的水平中点：x = 屏幕宽 × 25%。
            int screenW = root.getWidth();
            if (screenW <= 0) {
                screenW = root.getResources().getDisplayMetrics().widthPixels;
            }
            float targetLeft = screenW * CLOCK_LEFT_FRACTION;

            // 时钟顶部对齐通知顶部：关闭双行时 getClockY 不再接管垂直位置，
            // 这里把时钟帧（含上方的日期）顶部对齐到右侧通知容器的顶部。
            if (!Config.lockClockDouble) {
                alignClockTopToStack(root, switchView, density);
            }

            // 小钟帧 + 大钟帧
            String[] frames = {"mClockFrame", "mLargeClockFrame"};
            // 每个帧内部包裹时钟文字的字段名
            String[] clocks = {"mClockView", "mLargeClockView"};
            for (int i = 0; i < frames.length; i++) {
                Object frameObj;
                try {
                    frameObj = XposedHelpers.getObjectField(switchView, frames[i]);
                } catch (Throwable t) {
                    continue;
                }
                if (!(frameObj instanceof View)) {
                    continue;
                }
                View frame = (View) frameObj;
                if (frame.getWidth() <= 0) {
                    continue;
                }
                if (frame.getWidth() >= screenW * 0.9f) {
                    // 全屏宽的帧（大钟）：改内部时钟 view 的 gravity 为 START
                    Object clockViewObj = null;
                    try {
                        clockViewObj = XposedHelpers.getObjectField(switchView, clocks[i]);
                    } catch (Throwable t) {
                        // mLargeClockView 字段可能不存在，改用遍历子 view
                    }
                    if (clockViewObj instanceof View) {
                        View cv = (View) clockViewObj;
                        ViewGroup.LayoutParams clp = cv.getLayoutParams();
                        if (clp instanceof FrameLayout.LayoutParams) {
                            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) clp;
                            int wantGravity = Gravity.START | Gravity.CENTER_VERTICAL;
                            if (flp.gravity == wantGravity
                                    && flp.leftMargin == (int) targetLeft) {
                                // 已经是目标值：再 setLayoutParams 会触发一次重排，
                                // 而本方法每帧都跑，会形成布局死循环。
                                continue;
                            }
                            flp.gravity = wantGravity;
                            // 留左边距，不要贴死屏幕边缘
                            flp.leftMargin = (int) targetLeft;
                            cv.setLayoutParams(flp);
                            android.util.Log.i("SettingsEnhance", "alignClock: " + clocks[i]
                                    + " gravity->START margin=" + (int) targetLeft);
                        }
                    } else if (frame instanceof ViewGroup) {
                        // 兜底：遍历帧的子 view 改 gravity
                        ViewGroup fg = (ViewGroup) frame;
                        for (int j = 0; j < fg.getChildCount(); j++) {
                            View child = fg.getChildAt(j);
                            ViewGroup.LayoutParams clp = child.getLayoutParams();
                            if (clp instanceof FrameLayout.LayoutParams) {
                                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) clp;
                                int wantGravity = Gravity.START | Gravity.CENTER_VERTICAL;
                                if (flp.gravity == wantGravity
                                        && flp.leftMargin == (int) targetLeft) {
                                    // 同上：值没变就别 setLayoutParams，
                                    // 否则每帧 requestLayout 会自激成死循环。
                                    continue;
                                }
                                flp.gravity = wantGravity;
                                flp.leftMargin = (int) targetLeft;
                                child.setLayoutParams(flp);
                            }
                        }
                    }
                } else {
                    // 非全屏宽的帧（小钟）：优先用父容器的布局规则原生贴左。
                    // 只用 translationX 是不牢的——系统每次重排/播动画都会把它清零，
                    // 解锁过渡期时钟「跳回屏幕中央」就是这个原因。
                    if (pinFrameLeft(frame, (int) targetLeft)) {
                        if (Math.abs(frame.getTranslationX()) > 0.5f) {
                            frame.setTranslationX(0f);
                        }
                        continue;
                    }
                    float tx = targetLeft - frame.getLeft();
                    if (Math.abs(frame.getTranslationX() - tx) < 0.5f) {
                        // 位置已经对了：不再 setTranslationX。
                        // 这个方法每次 layout 都会跑，重复写会一直 invalidate + 刷日志，
                        // 亮屏瞬间的表现就是「闪一下」。
                        continue;
                    }
                    frame.setTranslationX(tx);
                    android.util.Log.i("SettingsEnhance", "alignClock: " + frames[i]
                            + " left=" + frame.getLeft() + " w=" + frame.getWidth()
                            + " tx=" + tx);
                }
            }
        } catch (Throwable t) {
            android.util.Log.e("SettingsEnhance", "alignClockStart failed: " + t);
        }
    }

    /**
     * 把日期（KeyguardClockSwitch 内部 KeyguardSliceView 里的 KeyguardSliceTextView）
     * 也贴到左侧，跟随时钟。
     *
     * <p>日期在 KeyguardClockSwitch 的 KeyguardSliceView 里，全屏宽、文字居中。
     * 这里找到日期 TextView，直接改它的父容器对齐 / 自身 gravity 为 START。
     */
    private static void alignDateStart(View root) {
        try {
            View statusView = findClock(root);
            if (statusView == null) {
                return;
            }
            Object clockObj = XposedHelpers.getObjectField(statusView, "mClockView");
            if (!(clockObj instanceof ViewGroup)) {
                return;
            }
            ViewGroup switchView = (ViewGroup) clockObj;
            float density = root.getResources().getDisplayMetrics().density;
            // 日期与时钟同一列，左边缘也定位在左半屏中点（屏幕宽 25%）。
            int screenW = root.getWidth();
            if (screenW <= 0) {
                screenW = root.getResources().getDisplayMetrics().widthPixels;
            }
            float targetLeft = screenW * CLOCK_LEFT_FRACTION;
            // 关闭双行（单行小钟）时，系统把日期排到了时钟数字下方；用户要求日期在时钟上，
            // 这里额外把整个日期容器（KeyguardSliceView）上移到时钟上方。
            if (!Config.lockClockDouble) {
                moveDateAboveClock((ViewGroup) switchView, density);
            }
            // 递归遍历 KeyguardClockSwitch 找日期 TextView（类名含 KeyguardSliceTextView）
            alignDateIn((ViewGroup) switchView, density, targetLeft);
        } catch (Throwable t) {
            android.util.Log.e("SettingsEnhance", "alignDateStart failed: " + t);
        }
    }

    /**
     * 让时钟帧（含上方日期）顶部对齐到右侧通知容器顶部。
     *
     * <p>通知容器（notification_stack_scroller）顶部固定在 64dp（positionStackTopEnd
     * 里 top=dp(64)）。这里拿到它的屏幕绝对 top，再拿时钟帧的屏幕绝对 top，
     * 对 KeyguardClockSwitch（switchView）设 translationY，让时钟帧顶部与之齐平。
     */
    private static void alignClockTopToStack(View root, ViewGroup switchView, float density) {
        try {
            View stack = find(root, "notification_stack_scroller");
            if (stack == null) {
                return;
            }
            // 通知容器屏幕绝对 top（对齐目标）
            int[] stackLoc = new int[2];
            stack.getLocationOnScreen(stackLoc);
            int targetTop = stackLoc[1];
            if (targetTop <= 0) {
                targetTop = dp(density, 64);
            }
            // 时钟帧（单行小钟）屏幕绝对 top
            View clockFrame = sSmallClockFrame;
            if (clockFrame == null) {
                Object o = XposedHelpers.getObjectField(switchView, "mClockFrame");
                if (o instanceof View) {
                    clockFrame = (View) o;
                }
            }
            if (clockFrame == null) {
                return;
            }
            int[] frameLoc = new int[2];
            clockFrame.getLocationOnScreen(frameLoc);
            int frameTop = frameLoc[1];
            // 当前 switchView 已有 translationY（可能是上一帧设的），需要抵消：
            // 帧的屏幕 top 已包含 switchView 的 translationY，直接用差值设新的 translationY。
            float delta = targetTop - frameTop + (6 * density); // 往下移一丢丢（6dp）
            // delta 已经是 0 就不要重复写 translationY：虽然 translation 不触发 layout，
            // 但每帧 setTranslationY 会触发 invalidate，白白耗电。
            if (Math.abs(delta) < 0.5f) {
                return;
            }
            float curTy = switchView.getTranslationY();
            switchView.setTranslationY(curTy + delta);
            android.util.Log.i("SettingsEnhance", "alignClockTop: stackTop=" + targetTop
                    + " frameTop=" + frameTop + " delta=" + delta
                    + " ty=" + switchView.getTranslationY());
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "alignClockTopToStack failed: " + t);
        }
    }

    /**
     * 关闭双行时，把日期容器（KeyguardSliceView）整体上移到时钟数字上方。
     *
     * <p>单行小钟模式下，KeyguardClockSwitch 内部顺序是：小钟帧(top=0) →
     * KeyguardSliceView(top=时钟高度) → 通知图标容器。日期排在时钟下方。
     * 这里把 KeyguardSliceView 的 translationY 设成负值，抬到时钟上方。
     */
    private static void moveDateAboveClock(ViewGroup switchView, float density) {
        try {
            // 关键：KeyguardStatusView 容器高度只有约 167px（单行时钟高度），
            // 日期上移到容器外会被 clipChildren 裁剪掉。先关掉整条链路的裁剪。
            View p = switchView;
            while (p instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) p;
                if (vg.getClipChildren()) {
                    vg.setClipChildren(false);
                }
                if (vg.getClipToPadding()) {
                    vg.setClipToPadding(false);
                }
                android.view.ViewParent parent = vg.getParent();
                if (!(parent instanceof ViewGroup)) {
                    break;
                }
                p = (ViewGroup) parent;
            }
            for (int i = 0; i < switchView.getChildCount(); i++) {
                View c = switchView.getChildAt(i);
                if (c.getClass().getName().contains("KeyguardSliceView")) {
                    // 不再搬动整个容器（它的 translationY 会被上层布局重置）。
                    // 日期自身的纵向位置由 stickDateToClock 精确计算。
                    if (c.getTranslationY() != 0f) {
                        c.setTranslationY(0f);
                    }
                    return;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "moveDateAboveClock failed: " + t);
        }
    }

    private static boolean alignDateIn(ViewGroup parent, float density, float targetLeft) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View c = parent.getChildAt(i);
            String cn = c.getClass().getName();
            if (cn.contains("KeyguardSliceTextView") && c instanceof android.widget.TextView) {
                android.widget.TextView tv = (android.widget.TextView) c;
                // 日期文字非空才处理（空串是 slot 占位）
                CharSequence text = tv.getText();
                if (text != null && text.length() > 0 && !cn.contains("Empty")) {
                    alignDateView(tv, targetLeft);
                    return true;
                }
            }
            if (c instanceof ViewGroup) {
                if (alignDateIn((ViewGroup) c, density, targetLeft)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 单个日期 TextView 左对齐：改 gravity 优先，父容器不支持再平移。 */
    private static void alignDateView(android.widget.TextView tv, float targetLeft) {
        try {
            // 日期字体调细：用权重 API（weight=100）而不是字体族名字符串，
            // 族名 "sans-serif-thin" 在部分 ROM 的 fonts.xml 里没有别名，会静默回退成常规体。
            applyDateThinTypeface(tv);
            // 方案1：改自身 gravity（如果父容器是全宽、TextView 也是全宽）
            // 值没变就不要 set：setGravity 会 requestLayout，而这里每帧都会被调用，
            // 无条件写会形成「布局 -> applyPositions -> requestLayout -> 布局」的死循环。
            int wantGravity = android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL;
            if (tv.getGravity() != wantGravity) {
                tv.setGravity(wantGravity);
            }
            // 方案2：直接平移贴左（不管父容器怎么排，视觉上一定贴左）
            float curLeft = tv.getLeft();
            boolean moved = false;
            if (curLeft >= 0) {
                float tx = targetLeft - curLeft;
                if (Math.abs(tv.getTranslationX() - tx) > 0.5f) {
                    tv.setTranslationX(tx);
                    moved = true;
                }
            }
            // 垂直：实测日期底部与时钟顶部的屏幕坐标，直接贴近（不靠高度算术，
            // 因为 KeyguardSliceView 自身带 padding，用高度推算会偏差上百像素）。
            stickDateToClock(tv);
            // 只在真的动了的时候打日志：这个方法每次 layout 都跑，
            // 无条件打日志等于每秒刷几十行，既耗性能又把有用的日志冲掉。
            if (moved) {
                android.util.Log.i("SettingsEnhance", "alignDate: text='" + tv.getText()
                        + "' left=" + tv.getLeft() + " tx=" + tv.getTranslationX());
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "alignDateView failed: " + t);
        }
    }

    /**
     * 把日期文字设成 thin（100）字重。
     *
     * <p>优先用权重 API {@code Typeface.create(Typeface.SANS_SERIF, 100, false)}：
     * 它会按权重重数字体族，可变字体能真正取到 Thin 档。族名字符串
     * "sans-serif-thin" 在个别 ROM 上没有被 fonts.xml 定义，会静默回退成常规体
     * （表现就是「调了没变化」）。
     *
     * <p>只在字体确实不同时才 set，避免每帧 setTypeface 触发无限 requestLayout。
     */
    private static void applyDateThinTypeface(android.widget.TextView tv) {
        try {
            android.graphics.Typeface want = dateThinTypeface();
            android.graphics.Typeface cur = tv.getTypeface();
            if (sDateTfLog < 3) {
                sDateTfLog++;
                android.util.Log.i("SettingsEnhance", "dateTf cls=" + tv.getClass().getName()
                        + " cur=" + (cur == null ? "null" : Integer.toHexString(cur.hashCode()))
                        + " want=" + Integer.toHexString(want.hashCode())
                        + " same=" + (cur == want)
                        + " layoutW=" + (tv.getLayout() == null ? -1 : tv.getLayout().getWidth()));
            }
            if (cur != want) {
                tv.setTypeface(want);
            }
            // 去掉文字阴影：KeyguardSliceTextView 构造里设了 0x66000000 阴影层，
            // 浅色壁纸下会给笔画加一圈暗边，视觉上显粗显脏。清掉更接近细体观感。
            if (tv.getPaint().getShadowLayerRadius() > 0f) {
                tv.getPaint().clearShadowLayer();
                tv.invalidate();
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "applyDateThinTypeface failed: " + t);
        }
    }

    /** 缓存的 thin 字体实例（同一实例才能让 TextView 的 != 判断稳定，避免每帧 requestLayout）。 */
    private static android.graphics.Typeface dateThinTypeface() {
        android.graphics.Typeface tf = sDateThinTf;
        if (tf != null) {
            return tf;
        }
        // 优先族名字符串：本机 fonts.xml 里有 sans-serif-thin 别名（时钟细体就是这么生效的）；
        // 权重 API Typeface.create(SANS_SERIF, 100, false) 在这套 ROM 上会静默回退成常规体。
        try {
            tf = android.graphics.Typeface.create(
                    "sans-serif-thin", android.graphics.Typeface.NORMAL);
        } catch (Throwable ignored) {
        }
        if (tf == null) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    tf = android.graphics.Typeface.create(
                            android.graphics.Typeface.SANS_SERIF, 100, false);
                }
            } catch (Throwable ignored) {
            }
        }
        if (tf == null) {
            tf = android.graphics.Typeface.DEFAULT;
        }
        sDateThinTf = tf;
        return tf;
    }

    /**
     * 让日期底部紧贴时钟顶部。
     *
     * <p>用布局坐标（getTop 链）做确定性计算，不用 translation 累加：
     * KeyguardSliceView 自带 padding（上 50 / 下 20），且它的 translationY 会被
     * 上层布局重置，累加式修正在这里不稳定。这里只看「未平移时的布局位置」，
     * 一次性算出需要给日期 TextView 加多少 translationY。
     */
    private static void stickDateToClock(android.widget.TextView tv) {
        try {
            View clockFrame = sSmallClockFrame;
            if (clockFrame == null || clockFrame.getHeight() <= 0) {
                return;
            }
            // 共同根：KeyguardClockSwitch
            View root = null;
            android.view.ViewParent p = tv.getParent();
            while (p instanceof ViewGroup) {
                View v = (View) p;
                if (v.getClass().getName().endsWith("KeyguardClockSwitch")) {
                    root = v;
                    break;
                }
                p = v.getParent();
            }
            if (root == null) {
                return;
            }
            int tvTop = naturalTopIn(tv, root);
            int clockTop = naturalTopIn(clockFrame, root);
            if (tvTop < 0 || clockTop < 0) {
                return;
            }
            // 只平移日期控件时，它的父级（KeyguardSliceView$Row / KeyguardSliceView）
            // 仍在按自身边界裁剪，会把抬到外面上方的日期剪掉。逐级关掉裁剪。
            View cur = tv;
            int guard = 0;
            while (cur != null && guard++ < 20) {
                if (cur instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) cur;
                    if (vg.getClipChildren()) {
                        vg.setClipChildren(false);
                    }
                    if (vg.getClipToPadding()) {
                        vg.setClipToPadding(false);
                    }
                }
                if (cur == root) {
                    break;
                }
                android.view.ViewParent pv = cur.getParent();
                if (!(pv instanceof View)) {
                    break;
                }
                cur = (View) pv;
            }
            float density = tv.getResources().getDisplayMetrics().density;
            // 视觉间距校准：小钟帧顶部到数字实际顶部有约 73px 内部留白（帧高 166，
            // 数字从 73 开始），所以按「帧顶」对齐会留出一大段空白。这里用负 gap 抵消。
            float gap = -49 * density;
            // 实测对齐：日期的 translationY 现在只由本方法设置（原容器已归零），
            // 所以用「屏幕实测差值」做增量修正是收敛的，不受 padding/字高推算误差影响。
            int[] dLoc = new int[2];
            int[] cLoc = new int[2];
            tv.getLocationOnScreen(dLoc);
            clockFrame.getLocationOnScreen(cLoc);
            int layoutH = tv.getLayout() == null ? 0 : tv.getLayout().getHeight();
            float glyphBottom = dLoc[1] + tv.getTotalPaddingTop() + layoutH;
            float diff = (cLoc[1] - gap) - glyphBottom;
            if (Math.abs(diff) > 1f) {
                tv.setTranslationY(tv.getTranslationY() + diff);
                android.util.Log.i("SettingsEnhance", "stickDate: boxTop=" + dLoc[1]
                        + " clockTop=" + cLoc[1] + " padT=" + tv.getTotalPaddingTop()
                        + " padB=" + tv.getTotalPaddingBottom() + " boxH=" + tv.getHeight()
                        + " layH=" + layoutH + " base=" + tv.getBaseline()
                        + " diff=" + diff + " ty=" + tv.getTranslationY());
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "stickDateToClock failed: " + t);
        }
    }

    /** 视图相对 root 的「未平移」布局 top（逐级累加 getTop，忽略 translation）。 */
    private static int naturalTopIn(View v, View root) {
        int sum = 0;
        View cur = v;
        int guard = 0;
        while (cur != null && cur != root && guard++ < 20) {
            sum += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            if (!(p instanceof View)) {
                return -1;
            }
            cur = (View) p;
        }
        return (cur == root) ? sum : -1;
    }

    /**
     * 接管时钟的纵向位置。
     *
     * <p>`KeyguardStatusView` 在 `onLayout` 里调
     * `KeyguardClockPositionAlgorithm.getClockY()` 算出一个 Y 再设给时钟，
     * 所以我们在布局之后设的任何 translation 都会被下一帧覆盖。
     * 直接让 `getClockY` 返回「垂直居中」的值，从源头上接管。
     */
    private static void hookClockPosition(ClassLoader cl) {
        try {
            Class<?> algo = XposedHelpers.findClassIfExists(
                    "com.android.systemui.statusbar.phone.KeyguardClockPositionAlgorithm", cl);
            if (algo == null) {
                XposedBridge.log("SettingsEnhance: KeyguardClockPositionAlgorithm not found");
                return;
            }
            // 一次性探测方法名，定位水平位置（translationX）的控制点
            try {
                StringBuilder mb = new StringBuilder("KCPA methods:");
                for (java.lang.reflect.Method m : algo.getDeclaredMethods()) {
                    mb.append(" ").append(m.getName()).append("(").append(m.getParameterCount())
                            .append(")");
                }
                android.util.Log.i("SettingsEnhance", mb.toString());
            } catch (Throwable ignored) {
            }
            XposedHelpers.findAndHookMethod(algo, "getClockY", float.class, float.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            // 锁屏 + 布局重排开启时才接管；面板展开期间交给系统动画。
                            if (!Config.lockRelayout || !sKeyguardShowing
                                    || sQsExpanded) {
                                return;
                            }
                            // 只有开启「时钟双行显示」时才接管垂直位置（居中）；
                            // 关闭双行时保持系统默认（靠上），配合「左上角略往右」的效果。
                            if (!Config.lockClockDouble) {
                                return;
                            }
                            try {
                                float f = (Float) param.args[0];      // 面板展开进度
                                float dark = (Float) param.args[1];   // 息屏/AOD 暗化程度
                                // ① AOD/息屏：时钟有防烧屏位置，不接管。
                                if (dark > 0.5f) {
                                    return;
                                }
                                // ② 系统还用它算「完全展开的时钟位置」和
                                //    stackScrollerPaddingExpanded（都传 f=1.0）。
                                //    之前不看参数一律返回居中值，导致面板展开时
                                //    通知列表的顶部 padding 算错、QS 区域被压扁。
                                if (f >= 0.999f) {
                                    return;
                                }
                                // ③ 面板正在下拉：接管位置会让时钟不跟手上移，
                                //    这段交给系统动画，收起后自然回到我们的位置。
                                if (sQsExpanded) {
                                    return;
                                }
                                int height = XposedHelpers.getIntField(param.thisObject, "mHeight");
                                int statusH = XposedHelpers.getIntField(
                                        param.thisObject, "mKeyguardStatusHeight");
                                if (height <= 0) {
                                    return;
                                }
                                // 垂直居中时钟「数字」本体：
                                // statusH 是整块（日期 + 时钟）的高度，用它整体居中会让
                                // 时钟数字（在日期下方）偏下约 3%。这里再上移补偿，
                                // 让两行时钟数字的中心正好落在屏幕垂直中线上。
                                // offset 越大越靠上；由 32dp 提到 44dp，让时钟整体再上移。
                                float density = sDensity <= 0 ? 1.5f : sDensity;
                                int offset = (int) (44 * density);
                                int y = (height - statusH) / 2 - offset;
                                if (y < 0) {
                                    y = 0;
                                }
                                // 展开刚开始（0 < f < 0.3）时在「我们的位置」和
                                // 「系统算的位置」之间线性过渡，避免一拉就跳一大截。
                                Object nativeY = param.getResult();
                                if (f > 0.001f && nativeY instanceof Integer) {
                                    float t = Math.min(1f, f / 0.30f);
                                    y = (int) (y * (1f - t) + ((Integer) nativeY) * t);
                                }
                                SafeHook.setResult(param, y);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: clock Y hooked (centered)");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hook clock position failed: " + t);
        }
    }




    /**
     * 把 View 钉到父容器的左上角。
     *
     * 父容器是 `NotificationsQuickSettingsContainer`，它继承
     * `androidx.constraintlayout.widget.ConstraintLayout`，所以子 View 的
     * LayoutParams 是 ConstraintLayout.LayoutParams——不是 FrameLayout 那套，
     * 直接改 gravity 没用，必须改约束和 bias。这里用反射改，
     * 免得为了一个 LayoutParams 引入 constraintlayout 依赖。
     */
    private static void pinTopStart(View view, int left, int top, int width) {
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) {
            return;
        }
        if (isConstraintLp(lp)) {
            unsetConstraints(lp);
            setField(lp, "topToTop", 0);
            setField(lp, "startToStart", 0);
            setField(lp, "horizontalBias", 0f);
            setField(lp, "verticalBias", 0f);
            setField(lp, "leftMargin", left);
            setField(lp, "topMargin", top);
            lp.width = width;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            view.setLayoutParams(lp);
        } else if (lp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            flp.gravity = Gravity.TOP | Gravity.START;
            flp.leftMargin = left;
            flp.topMargin = top;
            flp.width = width;
            flp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            view.setLayoutParams(flp);
        }
    }

    /** 把 View 钉到父容器的右上角，高度用传入的固定值限制。 */
    private static void pinTopEnd(View view, int right, int top, int width, int height) {
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) {
            return;
        }
        if (isConstraintLp(lp)) {
            // 已经是目标状态就直接返回。这个方法每帧都被 applyPositions 调用，
            // 无条件 setLayoutParams 会触发 requestLayout -> onLayout -> applyPositions
            // 的无限循环（日志里 posStack 每秒刷几十条就是这个原因）。
            if (lp.width == width && lp.height == height
                    && intField(lp, "rightMargin", Integer.MIN_VALUE) == right
                    && intField(lp, "topMargin", Integer.MIN_VALUE) == top
                    && intField(lp, "topToTop", Integer.MIN_VALUE) == 0
                    && intField(lp, "endToEnd", Integer.MIN_VALUE) == 0) {
                return;
            }
            // ConstraintLayout 的父容器 ID 是 0（ConstraintSet.PARENT_ID），
            // 不是 -1（-1 是 UNSET，等于没设约束）。这是之前通知拉不动的根因。
            unsetConstraints(lp);
            setField(lp, "topToTop", 0);
            setField(lp, "endToEnd", 0);
            setField(lp, "horizontalBias", 1f);
            setField(lp, "verticalBias", 0f);
            setField(lp, "rightMargin", right);
            setField(lp, "topMargin", top);
            lp.width = width;
            lp.height = height;
            view.setLayoutParams(lp);
        } else if (lp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            int wantGravity = Gravity.TOP | Gravity.END;
            if (flp.gravity == wantGravity && flp.rightMargin == right
                    && flp.topMargin == top && flp.width == width && flp.height == height) {
                return;
            }
            flp.gravity = wantGravity;
            flp.rightMargin = right;
            flp.topMargin = top;
            flp.width = width;
            flp.height = height;
            view.setLayoutParams(flp);
        }
    }

    private static boolean isConstraintLp(ViewGroup.LayoutParams lp) {
        return lp.getClass().getName().startsWith("androidx.constraintlayout");
    }

    /**
     * 只把 View 约束到父容器右侧：宽度固定、右缘贴边。
     *
     * <p>上下约束、高度、marginTop 全部保持系统原样——这是 QS 能被露出来的前提：
     * 系统在 QS 展开时会把通知列表的 top padding 往下推、并在收起时收回，
     * 我们一旦把顶边钉死或把高度写死，这套让位机制就失效，磁贴会被通知埋住。
     */
    private static void pinEndOnly(View view, int right, int width) {
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) {
            return;
        }
        if (isConstraintLp(lp)) {
            if (lp.width == width
                    && intField(lp, "rightMargin", Integer.MIN_VALUE) == right
                    && intField(lp, "endToEnd", Integer.MIN_VALUE) == 0
                    && intField(lp, "startToStart", Integer.MIN_VALUE) == -1) {
                return;
            }
            // 必须清掉左侧约束：startToStart=parent 与 endToEnd=parent 同时存在时
            // ConstraintLayout 会按居中去解，宽度写了也不贴右。
            setField(lp, "startToStart", -1);
            setField(lp, "startToEnd", -1);
            setField(lp, "endToStart", -1);
            setField(lp, "endToEnd", 0);
            setField(lp, "horizontalBias", 1f);
            setField(lp, "rightMargin", right);
            lp.width = width;
            view.setLayoutParams(lp);
            return;
        }
        if (lp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            int want = (flp.gravity & ~(Gravity.LEFT | Gravity.RIGHT
                    | Gravity.START | Gravity.END)) | Gravity.END;
            if (flp.gravity == want && flp.rightMargin == right && flp.width == width) {
                return;
            }
            flp.gravity = want;
            flp.rightMargin = right;
            flp.width = width;
            view.setLayoutParams(flp);
        }
    }

    /** 清掉原来的约束，避免旧的 bottom/center 约束继续把它拉回去。 */
    private static void unsetConstraints(ViewGroup.LayoutParams lp) {
        String[] names = {"topToBottom", "bottomToBottom", "startToEnd", "endToEnd",
                "topToTop", "startToStart", "bottomToTop", "endToStart"};
        for (String name : names) {
            setField(lp, name, -1);
        }
    }

    /** 读 int 字段，读不到返回默认值（用于「值没变就跳过」的比较）。 */
    private static int intField(Object target, String name, int dflt) {
        try {
            return XposedHelpers.getIntField(target, name);
        } catch (Throwable t) {
            return dflt;
        }
    }

    private static void setField(Object target, String name, Object value) {
        try {
            java.lang.reflect.Field field = null;
            Class<?> c = target.getClass();
            while (c != null && field == null) {
                try {
                    field = c.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
            if (field != null) {
                field.setAccessible(true);
                field.set(target, value);
            } else {
                android.util.Log.w("SettingsEnhance", "setField: 字段不存在 " + name
                        + " @ " + target.getClass().getName());
            }
        } catch (Throwable t) {
            android.util.Log.w("SettingsEnhance", "setField: " + name + " 失败: " + t);
        }
    }

    private static void hide(View root, String idName) {
        try {
            View view = find(root, idName);
            if (view != null && view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: hide " + idName + " failed: " + t);
        }
    }

    private static void setVisible(View root, String idName, boolean visible) {
        try {
            View view = find(root, idName);
            if (view == null) {
                return;
            }
            int target = visible ? View.VISIBLE : View.INVISIBLE;
            if (view.getVisibility() != target) {
                view.setVisibility(target);
            }
        } catch (Throwable ignored) {
        }
    }

    private static FrameLayout.LayoutParams frameLp(View view) {
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        return lp instanceof FrameLayout.LayoutParams ? (FrameLayout.LayoutParams) lp : null;
    }

    private static int dp(float density, int value) {
        return (int) (value * density + 0.5f);
    }

    // ------------------------------------------------------- 解锁还原（QS 遮挡根治）

    /**
     * 锁屏重排前的原始状态快照。
     *
     * <p>为什么需要它：锁屏和下拉状态栏共用同一棵视图树（都在
     * NotificationShadeWindowView 里）。锁屏时我们改的 LayoutParams、translation、
     * clipChildren 都是**持久的 View 状态**，解锁后不会自动恢复。只做「解锁后不再施加」
     * 等于不再添新伤，旧伤还在——所以必须把改动前的值拍下来，解锁时写回去。
     */
    private static final class Snapshot {
        /** {View, LayoutParams, Field[], Object[]} */
        final ArrayList<Object[]> lps = new ArrayList<>();
        /** {View, tx, ty, sx, sy} */
        final ArrayList<Object[]> transforms = new ArrayList<>();
        /** {ViewGroup, clipChildren, clipToPadding} */
        final ArrayList<Object[]> clips = new ArrayList<>();
        /** {TextView, gravity} */
        final ArrayList<Object[]> gravities = new ArrayList<>();
        View stack;
        Drawable stackBg;
        boolean hasStackBg;
        int padL, padT, padR, padB;
        boolean hasPad;
        int sidePaddings;
        boolean hasSide;
        boolean isFullWidth;
        boolean hasFull;
    }

    /**
     * 读系统真实锁屏状态。
     *
     * <p>setShowingLocked 的 hook 万一没回调（MTK 改过方法或调用时机异常），
     * 这里直接用 KeyguardStateController 兜底，保证判断不会永久卡在 true。
     */
    private static boolean keyguardShowingNow() {
        try {
            View stack = sShadeRoot == null ? null : find(sShadeRoot, "notification_stack_scroller");
            if (stack != null) {
                Object ksc = XposedHelpers.getObjectField(stack, "mKeyguardStateController");
                if (ksc != null) {
                    Object r = XposedHelpers.callMethod(ksc, "isShowing");
                    if (r instanceof Boolean) {
                        return (Boolean) r;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sKeyguardShowing;
    }

    /** 第一次重排前拍快照：通知容器 + 整个时钟/日期子树。 */
    private static void takeSnapshot(View root) {
        Snapshot s = sSnap;
        if (s == null) {
            return;
        }
        try {
            View stack = find(root, "notification_stack_scroller");
            if (stack != null) {
                s.stack = stack;
                snapLp(s, stack);
                snapTransform(s, stack);
                s.stackBg = stack.getBackground();
                s.hasStackBg = true;
                s.padL = stack.getPaddingLeft();
                s.padT = stack.getPaddingTop();
                s.padR = stack.getPaddingRight();
                s.padB = stack.getPaddingBottom();
                s.hasPad = true;
                try {
                    s.sidePaddings = XposedHelpers.getIntField(stack, "mSidePaddings");
                    s.hasSide = true;
                } catch (Throwable ignored) {
                }
                try {
                    s.isFullWidth = XposedHelpers.getBooleanField(stack, "mIsFullWidth");
                    s.hasFull = true;
                } catch (Throwable ignored) {
                }
            }
            // 时钟/日期子树整棵拍：帧的 translationX、时钟 gravity/leftMargin、
            // 日期的 gravity/translationY、以及被关掉的 clipChildren 都在里面。
            ViewGroup switchView = clockSwitchOf(root);
            if (switchView != null) {
                snapTree(s, switchView, 0);
                ViewParent p = switchView.getParent();
                while (p instanceof ViewGroup) {
                    snapClip(s, (ViewGroup) p);
                    View pv = (View) p;
                    p = pv.getParent();
                }
            }
            XposedBridge.log("SettingsEnhance: 锁屏布局快照 " + s.lps.size() + " 个 LP / "
                    + s.transforms.size() + " 个位移 / " + s.clips.size() + " 个裁剪开关");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: takeSnapshot failed: " + t);
        }
    }

    /** 锁屏内的时钟容器（KeyguardClockSwitch）。 */
    private static ViewGroup clockSwitchOf(View root) {
        try {
            View statusView = findClock(root);
            if (statusView == null) {
                return null;
            }
            Object o = XposedHelpers.getObjectField(statusView, "mClockView");
            return o instanceof ViewGroup ? (ViewGroup) o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 递归拍子树（深度限制防意外环）。 */
    private static void snapTree(Snapshot s, View v, int depth) {
        if (v == null || depth > 8) {
            return;
        }
        snapLp(s, v);
        snapTransform(s, v);
        if (v instanceof TextView) {
            final ArrayList<Object[]> g = s.gravities;
            boolean exist = false;
            for (Object[] e : g) {
                if (e[0] == v) {
                    exist = true;
                    break;
                }
            }
            if (!exist) {
                g.add(new Object[]{v, ((TextView) v).getGravity()});
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            snapClip(s, vg);
            for (int i = 0; i < vg.getChildCount(); i++) {
                snapTree(s, vg.getChildAt(i), depth + 1);
            }
        }
    }

    /** 备份 LayoutParams 里所有基本类型 / String 字段（约束、边距、宽高、gravity）。 */
    private static void snapLp(Snapshot s, View v) {
        if (v == null) {
            return;
        }
        for (Object[] e : s.lps) {
            if (e[0] == v) {
                return;
            }
        }
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) {
            return;
        }
        ArrayList<Field> fs = new ArrayList<>();
        ArrayList<Object> vs = new ArrayList<>();
        for (Class<?> c = lp.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] declared = c.getDeclaredFields();
            for (Field f : declared) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Class<?> ft = f.getType();
                // 只备份基本类型和 String：枚举/内部对象引用写回去没有意义，还可能出副作用。
                if (!ft.isPrimitive() && ft != String.class) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    fs.add(f);
                    vs.add(f.get(lp));
                } catch (Throwable ignored) {
                }
            }
        }
        s.lps.add(new Object[]{v, lp, fs.toArray(new Field[0]), vs.toArray()});
    }

    private static void snapTransform(Snapshot s, View v) {
        if (v == null) {
            return;
        }
        for (Object[] e : s.transforms) {
            if (e[0] == v) {
                return;
            }
        }
        s.transforms.add(new Object[]{v, v.getTranslationX(), v.getTranslationY(),
                v.getScaleX(), v.getScaleY()});
    }

    private static void snapClip(Snapshot s, ViewGroup vg) {
        if (vg == null) {
            return;
        }
        for (Object[] e : s.clips) {
            if (e[0] == vg) {
                return;
            }
        }
        s.clips.add(new Object[]{vg, vg.getClipChildren(), vg.getClipToPadding()});
    }

    /**
     * 解锁时把锁屏重排改过的一切写回原样。
     *
     * <p>只在「改过」且「有快照」时执行；执行后清空快照，下次锁屏重新拍。
     */
    private static void restoreLockLayout() {
        final Snapshot s = sSnap;
        if (s == null || !sLayoutDirty) {
            return;
        }
        sSnap = null;
        sLayoutDirty = false;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                int lpCount = 0;
                try {
                    // 1) LayoutParams：约束/宽高/边距/gradient 全部写回，再触发一次布局
                    for (Object[] e : s.lps) {
                        View v = (View) e[0];
                        ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) e[1];
                        Field[] fs = (Field[]) e[2];
                        Object[] vs = (Object[]) e[3];
                        // 系统换过 LP 实例就别写回去了（写回旧的反而错）
                        if (v.getLayoutParams() != lp) {
                            continue;
                        }
                        for (int i = 0; i < fs.length; i++) {
                            try {
                                fs[i].set(lp, vs[i]);
                            } catch (Throwable ignored) {
                            }
                        }
                        v.setLayoutParams(lp);
                        lpCount++;
                    }
                    // 2) 位移/缩放
                    for (Object[] e : s.transforms) {
                        View v = (View) e[0];
                        v.setTranslationX((Float) e[1]);
                        v.setTranslationY((Float) e[2]);
                        v.setScaleX((Float) e[3]);
                        v.setScaleY((Float) e[4]);
                    }
                    // 3) 裁剪开关
                    for (Object[] e : s.clips) {
                        ViewGroup vg = (ViewGroup) e[0];
                        vg.setClipChildren((Boolean) e[1]);
                        vg.setClipToPadding((Boolean) e[2]);
                    }
                    // 4) 文字对齐
                    for (Object[] e : s.gravities) {
                        ((TextView) e[0]).setGravity((Integer) e[1]);
                    }
                    // 5) 通知容器的背景/内边距/侧缩进/全宽开关
                    if (s.stack != null) {
                        if (s.hasStackBg) {
                            s.stack.setBackground(s.stackBg);
                        }
                        if (s.hasPad) {
                            s.stack.setPadding(s.padL, s.padT, s.padR, s.padB);
                        }
                        if (s.hasSide) {
                            try {
                                XposedHelpers.setIntField(s.stack, "mSidePaddings", s.sidePaddings);
                            } catch (Throwable ignored) {
                            }
                        }
                        if (s.hasFull) {
                            try {
                                XposedHelpers.setBooleanField(s.stack, "mIsFullWidth", s.isFullWidth);
                            } catch (Throwable ignored) {
                            }
                        }
                        s.stack.requestLayout();
                    }
                    if (sShadeRoot != null) {
                        sShadeRoot.requestLayout();
                    }
                    XposedBridge.log("SettingsEnhance: 解锁还原完成，写回 " + lpCount + " 个 LP");
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: restoreLockLayout failed: " + t);
                }
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        };
        View root = sShadeRoot;
        if (root != null) {
            root.post(task);
        } else {
            task.run();
        }
    }
}
