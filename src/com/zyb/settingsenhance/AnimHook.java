package com.zyb.settingsenhance;

import android.animation.ValueAnimator;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 动画加速：三个动画各一个开关，共用一个倍率。
 *
 * <p>定位到的时长来源（全部反汇编 A12 桌面确认）：
 * <table border="1">
 *   <tr><th>动画</th><th>时长从哪来</th><th>原值</th></tr>
 *   <tr><td>打开多任务</td>
 *       <td>{@code AnimatorPlaybackController.start()} →
 *           {@code mAnimation.setDuration(clampDuration(1f))} →
 *           {@code mDuration}</td>
 *       <td>380ms（手势）/ 250ms（三键）</td></tr>
 *   <tr><td>打开应用</td>
 *       <td>{@code QuickstepTransitionManager.getOpeningWindowAnimators()}
 *           里写死的 {@code const-wide/16 450}</td>
 *       <td>450ms</td></tr>
 *   <tr><td>分屏</td>
 *       <td>SystemUI 侧 {@code StageCoordinator} 的
 *           {@code startPendingEnterAnimation} / {@code startPendingDismissAnimation}</td>
 *       <td>由 Transition 决定</td></tr>
 * </table>
 *
 * <p><b>为什么不用 {@code ValueAnimator.setDuration} 全局挂钩。</b>
 * 那是全局的，会把磁贴翻页、图标抖动、按钮涟漪、壁纸视差全部一起加速，
 * 而且分不清「这是打开应用的动画还是某个小控件的动画」。
 * 这里只在确切的入口上动手：一个类一个方法，语义清楚，出问题也好回退。
 *
 * <p><b>倍率怎么算。</b>按比例缩放，不是砍固定值：
 * {@code 70} → 时长 × 0.7。缩放后保底 {@link #MIN_DURATION_MS}，
 * 太短的动画会一闪而过，反而看不清。倍率 {@code 100} 时直接放行，一个字节都不碰。
 *
 * <p><b>为什么用「乘」而不是「设」。</b>有的动画时长是弹簧算出来的
 * （{@code startWithVelocity} 里 {@code SpringAnimationBuilder.getDuration()}），
 * 设成固定值会丢掉手感。乘一个系数，曲线形状不变，只是整体快一点。
 */
public final class AnimHook {

    /** 缩放后的时长下限，再快也不能低于这个值，否则动画等于没有。 */
    private static final long MIN_DURATION_MS = 80L;

    /** 缩放后的时长上限。倍率调到很大时别让用户以为系统卡死了。 */
    private static final long MAX_DURATION_MS = 1200L;

    private AnimHook() {
    }

    /**
     * 装到桌面上（{@code com.android.launcher3}）。
     *
     * <p>只挂两个入口：状态切换动画（进/出多任务）和应用启动动画。
     */
    public static void installLauncher(ClassLoader cl) {
        hookStateTransition(cl);
        hookAppLaunch(cl);
    }

    /**
     * 装到 SystemUI 上（分屏动画在这里，桌面进程里没有）。
     *
     * <p>分屏的两半窗口移动由 {@code StageCoordinator} 驱动，不走桌面那套。
     */
    public static void installSystemUi(ClassLoader cl) {
        hookSplit(cl);
    }

    // ================= 打开多任务 / 状态切换 =================

    /**
     * 桌面状态切换动画（桌面→多任务、多任务→桌面、桌面→分屏选择）。
     *
     * <p>钩 {@code AnimatorPlaybackController.getDuration()}。它在 {@code start()} 里
     * 被 {@code clampDuration()} 调一次，在 {@code startWithVelocity()} 里作比较基准。
     * 改它的返回值等于改整条动画的时长，而且只影响这一条——状态切换之外的动画
     * （磁贴、涟漪、壁纸）都不经过这个类。
     *
     * <p>用 {@code afterHookedMethod} 而不是 before：原方法可能返回 0（已播完），
     * 那种情况不该缩放成 0。
     */
    private static void hookStateTransition(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.anim.AnimatorPlaybackController", cl);
            if (cls == null) {
                XposedBridge.log("SettingsEnhance: AnimPlaybackController not found");
                return;
            }
            XposedHelpers.findAndHookMethod(cls, "getDuration", new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    if (!Config.animRecents) {
                        return;
                    }
                    Object r = param.getResult();
                    if (!(r instanceof Number)) {
                        return;
                    }
                    long raw = ((Number) r).longValue();
                    long scaled = scale(raw);
                    if (scaled != raw) {
                        SafeHook.setResult(param, scaled);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: recents anim hooked");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: recents anim hook failed: " + t);
        }
    }

    // ================= 打开应用 =================

    /**
     * 应用启动动画。
     *
     * <p>钩 {@code QuickstepTransitionManager.getOpeningWindowAnimators(View, int, int,
     * Rect, Rect, Bundle)} 的返回值——它返回 {@code RectFSpringAnim}，
     * 时长在构造时写死成 450ms，构造完再改就晚了。
     *
     * <p>所以换个位置：钩 {@code AnimatorPlaybackController} 是不够的（启动动画不经过它），
     * 这里直接钩这个方法，after 里把它返回的那个动画对象按倍率重建。
     * 实际做法是让它的 {@code onUpdate} 拿到的进度按倍率压缩——但那会改变曲线语义。
     *
     * <p>更稳的入口是它内部的 {@code ValueAnimator.setDuration(450)}。
     * 那行在方法体里，不是独立方法，钩不到。所以这里退一步：
     * <b>钩 {@code RectFSpringAnim} 的构造后时长不可改，改成钩
     * {@code QuickstepTransitionManager} 里 {@code mLauncherOpenTransition}
     * 的 {@code start()}。</b>但那个字段类型随版本变。
     *
     * <p>最终采用：钩 {@code getOpeningWindowAnimators} 的返回对象，
     * 通过反射读它内部的 {@code mAnim}（ValueAnimator）再设时长。
     * 读不到就跳过——宁可这条动画不加速，也不动别的。
     */
    private static void hookAppLaunch(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(
                    "com.android.launcher3.QuickstepTransitionManager", cl);
            if (cls == null) {
                XposedBridge.log("SettingsEnhance: QuickstepTransitionManager not found");
                return;
            }
            // getOpeningWindowAnimators 的参数随版本变过，按方法名 + 参数个数挂
            int hooked = 0;
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if (!"getOpeningWindowAnimators".equals(m.getName())) {
                    continue;
                }
                if (m.getReturnType() == void.class) {
                    continue;
                }
                try {
                    XposedHelpers.findAndHookMethod(cls, m.getName(),
                            m.getParameterTypes(), new SafeHook() {
                                @Override
                                protected void safeAfter(MethodHookParam param) {
                                    if (!Config.animLaunch) {
                                        return;
                                    }
                                    scaleAnimatorIn(param.getResult());
                                }
                            });
                    hooked++;
                } catch (Throwable ignored) {
                }
            }
            XposedBridge.log("SettingsEnhance: app launch anim hooked=" + hooked);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: app launch anim hook failed: " + t);
        }
    }

    /**
     * 把一个动画对象（{@code RectFSpringAnim} / {@code AnimatorPlaybackController} /
     * {@code ValueAnimator}）里能找到的 {@link ValueAnimator} 时长按倍率缩放。
     *
     * <p>桌面里「一个动画」有三种包装：直接就是 {@code ValueAnimator}、
     * 持有 {@code mAnim} 字段、或者是 {@code AnimatorSet}。
     * 这里按这三种顺序试，哪种都不是就什么都不做。
     */
    private static void scaleAnimatorIn(Object anim) {
        if (anim == null) {
            return;
        }
        try {
            if (anim instanceof ValueAnimator) {
                scaleValueAnimator((ValueAnimator) anim);
                return;
            }
            if (anim instanceof android.animation.AnimatorSet) {
                for (android.animation.Animator child :
                        ((android.animation.AnimatorSet) anim).getChildAnimations()) {
                    scaleAnimatorIn(child);
                }
                return;
            }
            // RectFSpringAnim / AnimatorPlaybackController 这一类：内部持有 mAnim
            for (String field : new String[]{"mAnim", "mAnimation", "anim", "mAnimator"}) {
                Object inner = SafeHook.field(anim, field);
                if (inner instanceof ValueAnimator) {
                    scaleValueAnimator((ValueAnimator) inner);
                    return;
                }
                if (inner instanceof android.animation.AnimatorSet) {
                    scaleAnimatorIn(inner);
                    return;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: scale animator: " + t);
        }
    }

    private static void scaleValueAnimator(ValueAnimator va) {
        try {
            long raw = va.getDuration();
            if (raw <= 0 || raw == ValueAnimator.DURATION_INFINITE) {
                return;   // 无限时长的是手势跟随动画，动了会坏
            }
            long scaled = scale(raw);
            if (scaled != raw) {
                va.setDuration(scaled);
            }
        } catch (Throwable ignored) {
        }
    }

    // ================= 分屏 =================

    /**
     * 分屏动画。
     *
     * <p>SystemUI 的 {@code com.android.wm.shell.splitscreen.StageCoordinator} 负责
     * 两半窗口的移动。钩它的 {@code startPendingEnterAnimation} 和
     * {@code startPendingDismissAnimation}，after 里把刚起的动画按倍率缩放。
     *
     * <p>这两个方法内部起的是 {@code ValueAnimator}，参数随版本变过，
     * 所以按方法名挂，不按签名。
     */
    private static void hookSplit(ClassLoader cl) {
        String[] candidates = {
                "com.android.wm.shell.splitscreen.StageCoordinator",
        };
        for (String name : candidates) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
                if (cls == null) {
                    continue;
                }
                int hooked = 0;
                for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                    String mn = m.getName();
                    if (!"startPendingEnterAnimation".equals(mn)
                            && !"startPendingDismissAnimation".equals(mn)) {
                        continue;
                    }
                    try {
                        XposedHelpers.findAndHookMethod(cls, mn, m.getParameterTypes(),
                                new SafeHook() {
                                    @Override
                                    protected void safeAfter(MethodHookParam param) {
                                        if (!Config.animSplit) {
                                            return;
                                        }
                                        scaleSplitAnim(param.thisObject);
                                    }
                                });
                        hooked++;
                    } catch (Throwable ignored) {
                    }
                }
                XposedBridge.log("SettingsEnhance: split anim hooked=" + hooked);
                if (hooked > 0) {
                    return;
                }
            } catch (Throwable t) {
                XposedBridge.log("SettingsEnhance: split anim hook failed: " + t);
            }
        }
    }

    /**
     * 缩放 {@code StageCoordinator} 身上正在跑的动画。
     *
     * <p>它的动画挂在 {@code mSplitTransitions} / {@code mDividerAnimator} 这类字段上，
     * 名字随版本变。这里按「扫所有 ValueAnimator / AnimatorSet 类型的字段」来找，
     * 比写死字段名更能扛版本变化。
     */
    private static void scaleSplitAnim(Object coordinator) {
        if (coordinator == null) {
            return;
        }
        try {
            for (java.lang.reflect.Field f : coordinator.getClass().getDeclaredFields()) {
                Class<?> t = f.getType();
                if (!android.animation.Animator.class.isAssignableFrom(t)) {
                    continue;
                }
                f.setAccessible(true);
                Object v = f.get(coordinator);
                if (v != null) {
                    scaleAnimatorIn(v);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: scale split anim: " + t);
        }
    }

    // ================= 倍率 =================

    /**
     * 按倍率缩放一个时长。
     *
     * <p>倍率 100（默认）时原样返回；小于 100 加快，大于 100 放慢。
     * 结果夹在 {@link #MIN_DURATION_MS} 和 {@link #MAX_DURATION_MS} 之间。
     */
    static long scale(long raw) {
        if (raw <= 0) {
            return raw;
        }
        int pct = Config.animScale;
        if (pct <= 0 || pct == 100) {
            return raw;
        }
        if (pct < 20) {
            pct = 20;
        } else if (pct > 300) {
            pct = 300;
        }
        long scaled = raw * pct / 100L;
        if (scaled < MIN_DURATION_MS) {
            scaled = Math.min(raw, MIN_DURATION_MS);
        } else if (scaled > MAX_DURATION_MS) {
            scaled = Math.max(raw, MAX_DURATION_MS);
        }
        return scaled;
    }
}
