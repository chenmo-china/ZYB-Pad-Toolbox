package com.zyb.settingsenhance.qs;


import com.zyb.settingsenhance.SafeHook;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/* loaded from: classes.dex */
public class QsHook implements IXposedHookLoadPackage {
    public static final String ACTION_DUMP = "com.zyb.settingsenhance.qs.action.DUMP";
    private static QsConfig sCfg = QsConfig.defaults();
    private static ClassLoader sCl;
    private static Context sCtx;
    private static boolean sDumped;
    private static Object sHost;
    private static TextView sPageLabel;
    private static View sPagerBar;
    private static View sQsRoot;
    /** 顶部铅笔按钮（编辑磁贴入口），用于按锁屏状态置灰。 */
    private static View sPencil;

    /* JADX INFO: Access modifiers changed from: private */
    interface Safe {
        void run() throws Throwable;
    }

    public static ClassLoader getClassLoader() {
        return sCl;
    }

    public static Object getHost() {
        return sHost;
    }

    public static Context getAppContext() {
        return sCtx;
    }

    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam loadPackageParam) {
        if ("com.android.systemui".equals(loadPackageParam.packageName)) {
            sCl = loadPackageParam.classLoader;
            XLog.i("已注入 SystemUI 进程");
            try {
                XposedHelpers.findAndHookMethod(Application.class, "attach", new Object[]{Context.class, new AnonymousClass1(loadPackageParam)});
            } catch (Throwable th) {
                XLog.e("hook Application.attach 失败", th);
            }
        }
    }

    /* renamed from: com.zyb.settingsenhance.qs.QsHook$1, reason: invalid class name */
    class AnonymousClass1 extends SafeHook {
        final /* synthetic */ XC_LoadPackage.LoadPackageParam val$lpparam;

        AnonymousClass1(XC_LoadPackage.LoadPackageParam loadPackageParam) {
            this.val$lpparam = loadPackageParam;
        }

        protected void safeAfter(XC_MethodHook.MethodHookParam methodHookParam) {
            Context context = (Context) methodHookParam.args[0];
            if (context == null || !"com.android.systemui".equals(context.getPackageName())) {
                return;
            }
            QsHook.sCtx = context;
            // 关键：配置加载绝不能把后面的 hookQsContainer 一起带崩。
            // 之前这行是裸的，一旦 loadFromSystemUi 抛异常（provider 被拒、Settings 读取失败等），
            // 后面的 QSContainerImpl 构造器 hook 根本装不上，表现就是「铅笔、圆点、时间竖排全没了」。
            try {
                QsHook.sCfg = QsConfig.loadFromSystemUi(context);
            } catch (Throwable th) {
                QsHook.sCfg = QsConfig.defaults();
                XLog.e("配置加载失败，退回默认值: " + th.getClass().getSimpleName());
            }
            XLog.i("配置: editButton=" + QsHook.sCfg.editButton + " fullscreenEdit=" + QsHook.sCfg.fullscreenEdit
                    + " hideDots=" + QsHook.sCfg.hideDots + " dotsOnClock=" + QsHook.sCfg.dotsOnClock);
            final XC_LoadPackage.LoadPackageParam loadPackageParam = this.val$lpparam;
            QsHook.safe("UserManager 加固", new Safe() { // from class: com.zyb.settingsenhance.qs.QsHook$1$$ExternalSyntheticLambda0
                @Override // com.zyb.settingsenhance.qs.QsHook.Safe
                public final void run() {
                    QsHook.guardUserManager(loadPackageParam.classLoader);
                }
            });
            QsHook.registerDumpReceiver(context);
            QsHook.observeConfig(context);
            QsHook.hookQsContainer(this.val$lpparam.classLoader);
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void guardUserManager(ClassLoader classLoader) {
        Class findClassIfExists = XposedHelpers.findClassIfExists("android.os.UserManager", classLoader);
        if (findClassIfExists == null) {
            XLog.e("找不到 android.os.UserManager");
        } else {
            XposedBridge.hookAllMethods(findClassIfExists, "getUserSwitchability", new SafeHook() { // from class: com.zyb.settingsenhance.qs.QsHook.2
                protected void safeBefore(XC_MethodHook.MethodHookParam methodHookParam) {
                    try {
                        if (XposedHelpers.getObjectField(methodHookParam.thisObject, "mContext") == null) {
                            XLog.i("拦截 UserManager.getUserSwitchability：mContext 为 null，返回 UNKNOWN");
                            SafeHook.setResult(methodHookParam, 0);
                        }
                    } catch (Throwable unused) {
                    }
                }
            });
            XLog.i("UserManager.getUserSwitchability 已加固");
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void hookQsContainer(ClassLoader classLoader) {
        // 捕获 QSTileHost：翻页/编辑都要靠它调 onTuningChanged 让 SystemUI 重建磁贴。
        // 移植时这段被漏掉了，导致 sHost 一直是 null，翻页写入列表后无法刷新。
        try {
            Class<?> hostCls = XposedHelpers.findClassIfExists(
                    "com.android.systemui.qs.QSTileHost", classLoader);
            if (hostCls != null) {
                XposedBridge.hookAllConstructors(hostCls, new SafeHook() {
                    @Override
                    protected void safeAfter(MethodHookParam param) {
                        QsHook.sHost = param.thisObject;
                        XLog.i("已捕获 QSTileHost");
                    }
                });
            } else {
                XLog.e("找不到 QSTileHost");
            }
        } catch (Throwable th) {
            XLog.e("hook QSTileHost 失败", th);
        }
        Class<?> containerCls = XposedHelpers.findClassIfExists(
                "com.android.systemui.qs.QSContainerImpl", classLoader);
        if (containerCls == null) {
            XLog.e("找不到 QSContainerImpl");
            return;
        }
        // 走构造器：onAttachedToWindow / onLayout 在 MTK 这版都没覆写，hook 不上。
        // 构造器一定存在，用原始类型绕开泛型捕获。
        try {
            XC_MethodHook ctorHook = new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    final View view = (View) param.thisObject;
                    view.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                            onQsReady(view);
                            } catch (Throwable t) {
                                SafeHook.log("runnable failed: " + t);
                            }
                        }
                    });
                }
            };
            @SuppressWarnings({"rawtypes", "unchecked"})
            Class raw = containerCls;
            XposedHelpers.findAndHookConstructor(raw, Context.class, AttributeSet.class, ctorHook);
            XLog.i("QSContainerImpl 构造器 hook 已安装");
        } catch (Throwable th) {
            XLog.e("hook QSContainerImpl 构造器失败: " + th);
        }
    }

    /** 由外部布局回调驱动初始化（QSContainerImpl 没覆写 onAttachedToWindow，hook 不上）。 */
    public static void maybeInit(View root) {
        if (sQsRoot != null) {
            return;
        }
        View qs = find(root, "qs_root");
        if (qs == null) {
            return;
        }
        XLog.i("通过布局回调找到 QS 容器");
        onQsReady(qs);
    }

    public static void onQsReady(final View view) {
        sQsRoot = view;
        XLog.i("QS 容器就绪，开始注入 UI");
        view.post(new Runnable() {
            @Override
            public void run() {
                try {
                QsHook.lambda$onQsReady$4(view);
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        });
    }

    static /* synthetic */ void lambda$onQsReady$4(final View view) {
        safe("时间/日期竖排", new Safe() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda1
            @Override // com.zyb.settingsenhance.qs.QsHook.Safe
            public final void run() {
                QsHook.restackTimeDate(view);
            }
        });
        safe("编辑铅笔", new Safe() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda2
            @Override // com.zyb.settingsenhance.qs.QsHook.Safe
            public final void run() {
                QsHook.injectPencil(view);
            }
        });
        // 翻页键（‹ 1/1 ›）已按用户要求取消，只保留手势翻页 + 页码点。
        safe("分页", new Safe() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda4
            @Override // com.zyb.settingsenhance.qs.QsHook.Safe
            public final void run() {
                PageController.install(view);
            }
        });
        XLog.i("UI 注入完成");
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void restackTimeDate(View view) {
        View find = find(view, "quick_status_bar_date_privacy");
        if (!(find instanceof ViewGroup)) {
            XLog.e("找不到顶部日期行");
            return;
        }
        ViewGroup viewGroup = (ViewGroup) find;
        if (viewGroup.findViewWithTag("corvex_timecol") != null) {
            return;
        }
        View find2 = find(viewGroup, "clock");
        View find3 = find(viewGroup, "date_container");
        if (find2 == null || find3 == null) {
            XLog.e("时钟或日期容器缺失");
            return;
        }
        Context context = view.getContext();
        int indexOfChild = viewGroup.indexOfChild(find2);
        LinearLayout linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(1);
        linearLayout.setGravity(16);
        linearLayout.setTag("corvex_timecol");
        if (find2.getParent() instanceof ViewGroup) {
            ((ViewGroup) find2.getParent()).removeView(find2);
        }
        if (find3.getParent() instanceof ViewGroup) {
            ((ViewGroup) find3.getParent()).removeView(find3);
        }
        linearLayout.addView(find2, new LinearLayout.LayoutParams(-2, -2));
        find3.setPadding(0, dp(context, 2), 0, 0);
        linearLayout.addView(find3, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-2, -1);
        layoutParams.gravity = 16;
        viewGroup.addView(linearLayout, Math.max(0, indexOfChild), layoutParams);
        if (find2 instanceof TextView) {
            TextView textView = (TextView) find2;
            textView.setTextSize(2, 16.0f);
            textView.setIncludeFontPadding(false);
        }
        View find4 = find(find3, "date");
        if (find4 instanceof TextView) {
            TextView textView2 = (TextView) find4;
            textView2.setTextSize(2, 11.0f);
            textView2.setSingleLine(true);
            textView2.setEllipsize(null);
            textView2.setIncludeFontPadding(false);
        }
        XLog.i("时间/日期已改为上下排布");
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void injectPencil(android.view.View r6) {
        if (!sCfg.editButton) {
            return;
        }
        View datePrivacy = find(r6, "quick_status_bar_date_privacy");
        if (!(datePrivacy instanceof ViewGroup)) {
            XLog.e("找不到顶部日期行，无法插入铅笔");
            return;
        }
        ViewGroup container = (ViewGroup) datePrivacy;
        if (container.findViewWithTag("corvex_pencil") != null) {
            return;
        }
        // 插入位置：头像（zyb_status_head）左边。
        // 以前 anchor 找的是 zyb_status_head，但它不是 date_privacy 的直接子级
        // （被包在一个横向 LinearLayout 里），于是退到 settings_button，
        // 结果铅笔跑到了头像右边。现在直接插进头像所在的那一行，位置取头像的下标。
        View avatar = find(container, "zyb_status_head");
        View anchor = null;
        if (avatar != null && avatar.getParent() instanceof ViewGroup) {
            anchor = avatar;
        } else {
            anchor = find(container, "settings_button");
        }
        if (anchor == null) {
            XLog.e("找不到铅笔插入位置");
            return;
        }
        Context context = r6.getContext();
        int size = dp(context, 40);
        ImageButton pencil = new ImageButton(context);
        pencil.setTag("corvex_pencil");
        pencil.setBackgroundColor(0);
        pencil.setImageDrawable(loadPencilIcon(context));
        pencil.setColorFilter(-1);
        int pad = dp(context, 8);
        pencil.setPadding(pad, pad, pad, pad);
        pencil.setContentDescription("编辑快捷设置");
        pencil.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                lambda$injectPencil$5(view);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.gravity = 16; // Gravity.CENTER_VERTICAL
        lp.setMarginEnd(dp(context, 4));
        ViewGroup parent = (ViewGroup) anchor.getParent();
        int index = Math.max(0, parent.indexOfChild(anchor));
        parent.addView(pencil, index, lp);
        sPencil = pencil;
        // 插入时先按当前锁屏状态定好明暗：锁屏 + 未放行 → 置灰。
        // （模块晚加载时面板可能已经在锁屏上，这时不校准就会一直是亮的。）
        applyPencilGate(context);
        XLog.i("铅笔已插入 index=" + index + " 父=" + parent.getClass().getSimpleName()
                + (avatar != null ? "（头像左侧）" : "（settings_button 左侧）"));
    }

    /** 供 PageController 读取 QS 配置（隐藏圆点 / 圆点移到时钟右侧）。 */
    static QsConfig config() {
        return sCfg;
    }

    /**
     * 监听两个 QS 开关，做到「改完立刻生效」，不用再重启系统界面。
     *
     * <p>配置原本只在 {@code Application.attach} 读一次，所以用户在模块 App 里切换后
     * 下拉面板「毫无变化」——那只是旧值还在内存里。这里挂 ContentObserver，
     * 值一变就重载配置并重排圆点。
     */
    public static void observeConfig(final Context context) {
        try {
            XLog.i("配置监听: 开始挂载");
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    reloadConfigAndReapply(context);
                }
            };
            context.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(QsConfig.SYS_HIDE_DOTS), false, observer);
            context.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(QsConfig.SYS_DOTS_CLOCK), false, observer);
            // 锁屏可编辑开关：勾选/取消都要立刻反映到铅笔的明暗上
            context.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(QsConfig.SYS_EDIT_KEYGUARD), false, observer);
            XLog.i("配置变化监听已挂载（隐藏圆点 / 圆点移到时钟右侧 / 锁屏可编辑）");
        } catch (Throwable th) {
            XLog.e("挂载配置变化监听失败: " + th.getClass().getSimpleName());
        }
    }

    /** 上一次生效的配置快照（-1 = 还没读过），用来过滤 ContentObserver 的重复回调。 */
    private static int sLastHideDots = -1;
    private static int sLastDotsClock = -1;
    private static int sLastEditKeyguard = -1;
    /** 待执行的重排任务，用来做防抖（连续写两个 key 时只重排一次）。 */
    private static Runnable sPendingReapply;

    /**
     * 重新读配置并让圆点按新设置重排，同时刷新铅笔的锁屏门禁状态。
     *
     * <p>注意「锁屏可编辑」也要参与「值有没有变」的比较：它不影响圆点，
     * 但如果只比 hide/clock 就在函数开头 return，取消勾选后铅笔不会立刻恢复，
     * 用户会以为开关没生效。
     */
    public static void reloadConfigAndReapply(final Context context) {
        try {
            final QsConfig fresh = QsConfig.loadFromSystemUi(context);
            final int hide = fresh.hideDots ? 1 : 0;
            final int clock = fresh.dotsOnClock ? 1 : 0;
            final int editKg = fresh.allowKeyguardEdit ? 1 : 0;
            // 值没变就直接返回：ContentObserver 在同一个 key 上会重复回调，
            // 每回调一次就做一遍 add/removeView 会让面板闪一下。
            if (hide == sLastHideDots && clock == sLastDotsClock
                    && editKg == sLastEditKeyguard) {
                return;
            }
            final boolean dotsChanged = hide != sLastHideDots || clock != sLastDotsClock;
            sLastHideDots = hide;
            sLastDotsClock = clock;
            sLastEditKeyguard = editKg;
            sCfg = fresh;
            XLog.i("配置热更新: hideDots=" + fresh.hideDots + " dotsOnClock=" + fresh.dotsOnClock
                    + " allowKeyguardEdit=" + fresh.allowKeyguardEdit);
            // 铅笔明暗跟圆点无关，先单独刷新（不依赖面板根视图是否已就绪）
            applyPencilGate(context);
            // 取消勾选要做到「即时失效」：如果此刻编辑面板正开着、又在锁屏上，
            // 直接把面板收掉 —— 否则用户能继续在已失效的权限下改磁贴。
            if (blockedByKeyguard(context) && QsEditorOverlay.isShowing()) {
                XLog.i("锁屏可编辑已关闭，强制收起编辑面板");
                try {
                    QsEditorOverlay.hide();
                } catch (Throwable ignored) {
                }
            }
            if (!dotsChanged) {
                return;
            }
            final View root = sQsRoot;
            if (root == null) {
                return;
            }
            // 防抖：切开关时 prefs 和 Settings.System 会各触发一次，合并成一次重排。
            if (sPendingReapply != null) {
                root.removeCallbacks(sPendingReapply);
            }
            sPendingReapply = new Runnable() {
                @Override
                public void run() {
                    try {
                    sPendingReapply = null;
                    PageController.reapplyDots(sCtx);
                    } catch (Throwable t) {
                        SafeHook.log("runnable failed: " + t);
                    }
                }
            };
            // 延迟一点：写 Settings 的调用可能正处在 SystemUI 的布局流程里，
            // 立刻做视图增删容易撞上「布局期间 requestLayout」。
            root.postDelayed(sPendingReapply, 250L);
        } catch (Throwable th) {
            XLog.e("配置热更新失败: " + th.getClass().getSimpleName());
        }
    }

    /**
     * 铅笔点击。
     *
     * <p>锁屏门禁：默认**不允许**在锁屏状态点铅笔进编辑面板（磁贴编辑会改系统设置，
     * 锁屏是半开放界面，误触/借用设备时都能被改）。只有在模块 App 的
     * 「快捷设置面板」里勾上「允许锁屏点铅笔」才放行。
     *
     * <p>判据每次点击都重新读：菜单那边写 `Settings.System` 的
     * {@link QsConfig#SYS_EDIT_KEYGUARD}，这里现读，所以取消勾选是**立刻**失效，
     * 不需要重启 SystemUI，也不依赖 ContentObserver 有没有收到回调。
     */
    static /* synthetic */ void lambda$injectPencil$5(View view) {
        try {
            if (blockedByKeyguard(view.getContext())) {
                XLog.i("锁屏状态下铅笔点击被拦截（未开启「允许锁屏点铅笔」）");
                Toast.makeText(view.getContext(), "锁屏状态下已禁用磁贴编辑",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            XLog.i("点击铅笔");
            View view2 = sQsRoot;
            if (view2 != null) {
                QsEditorOverlay.toggle(view2);
            }
        } catch (Throwable th) {
            // 主线程里绝不能漏异常，否则 SystemUI 直接崩
            XLog.e("铅笔点击处理失败", th);
        }
    }

    /** 当前是否处于「锁屏 + 不允许编辑」的状态。任何异常都按「不拦」处理。 */
    private static boolean blockedByKeyguard(Context context) {
        try {
            if (!keyguardLocked(context)) {
                return false;
            }
            boolean allow = sCfg != null && sCfg.allowKeyguardEdit;
            // 现读一遍系统设置：菜单勾选会写这里，比内存里的 sCfg 更新。
            int fallback = allow ? 1 : 0;
            try {
                allow = Settings.System.getInt(context.getContentResolver(),
                        QsConfig.SYS_EDIT_KEYGUARD, fallback) != 0;
            } catch (Throwable ignored) {
            }
            return !allow;
        } catch (Throwable th) {
            XLog.e("锁屏判断失败，按放行处理", th);
            return false;
        }
    }

    /** 用 KeyguardManager 判断锁屏，不依赖 LockScreenHook 的内部状态。 */
    private static boolean keyguardLocked(Context context) {
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable th) {
            return false;
        }
    }

    /**
     * 把「锁屏禁用」状态画到铅笔上：锁屏且未放行时变暗，解锁或放行后恢复。
     *
     * <p>只改透明度、不设 enabled=false —— 保持可点才能弹提示告诉用户为什么没反应，
     * 设成 disabled 会变成「点了完全没反馈」，反而更像坏了。
     */
    public static void applyPencilGate(final Context context) {
        final View pencil = sPencil;
        if (pencil == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    float want = blockedByKeyguard(context) ? 0.35f : 1f;
                    // 值没变就不写：这个方法会被布局回调顺带调用，
                    // 无条件 setAlpha 会让 View 一直 invalidate，变成刷帧死循环。
                    if (Math.abs(pencil.getAlpha() - want) > 0.01f) {
                        pencil.setAlpha(want);
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            pencil.post(task);
        }
    }

    /** 锁屏状态翻转时由 {@code LockScreenHook} 回调，用来更新铅笔明暗。 */
    public static void onKeyguardShowingChanged(Context context) {
        reloadCfgQuietly(context);
        applyPencilGate(context);
    }

    /**
     * 同上，无参版本：{@code LockScreenHook} 里没有现成的 Context，
     * 用 QS 侧自己缓存的 {@link #sCtx}。没初始化就静默跳过。
     */
    public static void onKeyguardShowingChanged() {
        Context c = sCtx;
        if (c != null) {
            reloadCfgQuietly(c);
            applyPencilGate(c);
        }
    }

    /**
     * 重读一次配置，失败就保持旧值。
     *
     * <p>不指望 ContentObserver 一定收到回调（真机上实测它有时不触发），
     * 所以在「锁屏状态翻转」和「QS 每次展开」这两个必发生的时机主动对齐一次，
     * 保证菜单里的勾选状态和实际点击权限不会长期不一致。
     */
    private static void reloadCfgQuietly(Context context) {
        try {
            sCfg = QsConfig.loadFromSystemUi(context);
        } catch (Throwable th) {
            XLog.e("刷新 QS 配置失败，沿用旧值: " + th.getClass().getSimpleName());
        }
    }

    private static Drawable loadPencilIcon(Context context) {
        try {
            Context createPackageContext = context.createPackageContext("com.zyb.settingsenhance", 0);
            int identifier = createPackageContext.getResources().getIdentifier("ic_edit", "drawable", "com.zyb.settingsenhance");
            if (identifier != 0) {
                return createPackageContext.getDrawable(identifier);
            }
        } catch (Throwable th) {
            XLog.e("加载铅笔图标失败", th);
        }
        return context.getDrawable(android.R.drawable.ic_menu_edit);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void injectPager(View view) {
        View find = find(view, "quick_status_bar_date_privacy");
        if (!(find instanceof ViewGroup)) {
            XLog.e("找不到顶部行，无法插入翻页控件");
            return;
        }
        ViewGroup viewGroup = (ViewGroup) find;
        if (viewGroup.findViewWithTag("corvex_pager") != null) {
            return;
        }
        Context context = view.getContext();
        LinearLayout linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(0);
        linearLayout.setGravity(16);
        linearLayout.setTag("corvex_pager");
        TextView makePagerButton = makePagerButton(context, "<");
        sPageLabel = makePagerButton(context, "1/1");
        TextView makePagerButton2 = makePagerButton(context, ">");
        makePagerButton.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda5
            @Override // android.view.View.OnClickListener
            public final void onClick(View view2) {
                QsHook.lambda$injectPager$6(view2);
            }
        });
        makePagerButton2.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda6
            @Override // android.view.View.OnClickListener
            public final void onClick(View view2) {
                QsHook.lambda$injectPager$7(view2);
            }
        });
        sPageLabel.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsHook$$ExternalSyntheticLambda7
            @Override // android.view.View.OnClickListener
            public final void onClick(View view2) {
                QsHook.lambda$injectPager$8(view2);
            }
        });
        linearLayout.addView(makePagerButton);
        linearLayout.addView(sPageLabel);
        linearLayout.addView(makePagerButton2);
        View findViewWithTag = viewGroup.findViewWithTag("corvex_pencil");
        int indexOfChild = findViewWithTag != null ? viewGroup.indexOfChild(findViewWithTag) + 1 : viewGroup.getChildCount();
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-2, dp(context, 40));
        layoutParams.gravity = 16;
        layoutParams.setMarginEnd(dp(context, 4));
        viewGroup.addView(linearLayout, Math.min(indexOfChild, viewGroup.getChildCount()), layoutParams);
        sPageLabel.setText(PageController.pageLabel());
        XLog.i("翻页控件已插入铅笔旁 index=" + indexOfChild);
    }

    static /* synthetic */ void lambda$injectPager$6(View view) {
        XLog.i("翻页: 上一页");
        PageController.swapBy(-1);
        sPageLabel.setText(PageController.pageLabel());
    }

    static /* synthetic */ void lambda$injectPager$7(View view) {
        XLog.i("翻页: 下一页");
        PageController.swapBy(1);
        sPageLabel.setText(PageController.pageLabel());
    }

    static /* synthetic */ void lambda$injectPager$8(View view) {
        XLog.i("翻页: 点页码");
        PageController.swapBy(1);
        sPageLabel.setText(PageController.pageLabel());
    }

    private static TextView makePagerButton(Context context, String str) {
        TextView textView = new TextView(context);
        textView.setText(str);
        textView.setTextSize(2, 14.0f);
        textView.setTextColor(-1);
        textView.setGravity(17);
        int dp = dp(context, 4);
        textView.setPadding(dp, dp, dp, dp);
        textView.setMinWidth(dp(context, 24));
        textView.setIncludeFontPadding(false);
        textView.setLayoutParams(new LinearLayout.LayoutParams(-2, -1));
        return textView;
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void registerDumpReceiver(Context context) {
        try {
            context.registerReceiver(new BroadcastReceiver() { // from class: com.zyb.settingsenhance.qs.QsHook.5
                @Override // android.content.BroadcastReceiver
                public void onReceive(Context context2, Intent intent) {
                    if (QsHook.sQsRoot == null) {
                        XLog.e("QS 还没创建");
                    } else {
                        QsHook.dump(QsHook.sQsRoot, "手动导出");
                    }
                }
            }, new IntentFilter(ACTION_DUMP));
        } catch (Throwable th) {
            XLog.e("注册诊断通道失败", th);
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void dump(View view, String str) {
        try {
            StringBuilder sb = new StringBuilder();
            walk(view, 0, sb);
            XLog.i("=== QS 结构(" + str + ") 开始 ===");
            for (String str2 : sb.toString().split("\n")) {
                XLog.i(str2);
            }
            XLog.i("=== QS 结构结束 ===");
        } catch (Throwable th) {
            XLog.e("导出失败", th);
        }
    }

    private static void walk(View view, int i, StringBuilder sb) {
        if (i > 10 || view == null) {
            return;
        }
        for (int i2 = 0; i2 < i; i2++) {
            sb.append("  ");
        }
        sb.append(view.getClass().getName());
        try {
            int id = view.getId();
            if (id != 0) {
                sb.append(" #").append(view.getResources().getResourceEntryName(id));
            }
        } catch (Throwable unused) {
        }
        if (view instanceof TextView) {
            sb.append(" \"").append(((TextView) view).getText()).append("\"");
        }
        sb.append(" ").append(view.getWidth()).append("x").append(view.getHeight());
        sb.append("\n");
        if (view instanceof ViewGroup) {
            ViewGroup viewGroup = (ViewGroup) view;
            for (int i3 = 0; i3 < viewGroup.getChildCount(); i3++) {
                walk(viewGroup.getChildAt(i3), i + 1, sb);
            }
        }
    }

    static View find(View view, String str) {
        try {
            int identifier = view.getResources().getIdentifier(str, "id", "com.android.systemui");
            if (identifier == 0) {
                return null;
            }
            return view.findViewById(identifier);
        } catch (Throwable unused) {
            return null;
        }
    }

    static int dp(Context context, int i) {
        return Math.round(TypedValue.applyDimension(1, i, context.getResources().getDisplayMetrics()));
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void safe(String str, Safe safe) {
        try {
            safe.run();
        } catch (Throwable th) {
            XLog.e(str + " 失败", th);
        }
    }
}
