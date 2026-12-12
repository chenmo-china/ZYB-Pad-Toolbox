package com.zyb.settingsenhance.qs;


import com.zyb.settingsenhance.SafeHook;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/* loaded from: classes.dex */
public final class PageController {
    private static final int DEFAULT_PAGE = 12;
    private static final String KEY = "sysui_qs_tiles";
    static final String KEY_BLACKLIST = "lucent_blacklist";
    static final String KEY_MASTER = "lucent_master_tiles";
    private static View sContainer;
    private static LinearLayout sDots;
    private static int sPage;
    private static View sPager;
    /**
     * 原生分页器（PagedTileLayout，继承 androidx ViewPager）。
     *
     * <p>MTK 这版 QS 自带水平翻页：手势、跟手、边界回弹全都有。
     * 之前模块为了「严格分页」把 sysui_qs_tiles 改写成只含当前页的 12 个磁贴，
     * 原生 ViewPager 因此永远只有 1 页，滑动自然无效。现在改成把完整列表喂给
     * 系统，让原生 ViewPager 自己分页，我们只负责同步页码点。
     */
    private static View sNativePager;
    private static boolean sSwapping;

    /** 真正接收 QS 触摸的容器（本机是 QuickQSPanel，12 格纯网格、无 ViewPager）。 */
    private static View sSwipeHost;
    private static boolean sSwipeHooked;
    /** 单次手势状态：必须每实例独立，绝不能让多个 ViewGroup 共用一个数组。 */
    private static boolean sTracking;
    private static boolean sSwiped;
    private static float sDownX;
    private static float sDownY;
    /** 行数调试日志节流计数。 */
    private static int sRowsLog;
    /** 触摸探针计数（临时调试）。 */
    private static int sTouchLog;
    /** 正在强制重分页，避免 onMeasure 重入。 */
    private static volatile boolean sForcingPages;
    private static int sTileCount;
    private static List<String> sAll = new ArrayList();
    private static final List<String> sInvalid = new ArrayList();
    private static final List<String> sForced = new ArrayList();
    private static List<String> sMaster = new ArrayList();
    /** PageIndicator.setNumPages 是否已压制（防止重复挂钩子）。 */
    private static boolean sIndicatorHooked;

    private static int pageSize() {
        return DEFAULT_PAGE;
    }

    private PageController() {
    }

    public static void install(View view) {
        sContainer = view;
        // qs_pager 这个 id 在 SystemUI 里根本不存在（findViewById 会返回 null），
        // 之前一直卡在这里直接 return，导致后面的手势 hook 全部没执行。
        // 现在手势直接挂在 QS 容器本身（传入的 view），不再依赖 qs_pager。
        sPager = view;
        Context context = view.getContext();
        // 详细日志默认关，排查时 settings put system se_qs_debug 1
        try {
            XLog.setDebug(com.zyb.settingsenhance.Config.sysInt(context, "se_qs_debug", 0) == 1);
        } catch (Throwable ignored) {
        }
        sMaster = loadMaster(context);
        loadInvalid(context);
        loadForced(context);
        ArrayList arrayList = new ArrayList(sMaster);
        List<String> list = sInvalid;
        arrayList.removeAll(list);
        sAll = arrayList;
        XLog.i("主列表=" + sMaster.size() + "，黑名单=" + list.size() + "，生效=" + sAll.size());
        validateFullList();
        restoreFullList(context);
        XLog.i("分页初始化: 磁贴=" + sAll.size() + " 每页=" + pageSize()
                + " 页数=" + pageCount()
                + " hideDots=" + QsHook.config().hideDots
                + " dotsOnClock=" + QsHook.config().dotsOnClock);
        hookTileCounter();
        hookHostChanges();
        // 翻页交还给系统原生的 PagedTileLayout（ViewPager）：不再自己算手势。
        // 之前 hookSwipe 挂在 ViewGroup.onInterceptTouchEvent 上（QSContainerImpl
        // 没覆写该方法，继承链找到的就是 ViewGroup 基类），等于把 SystemUI 里所有
        // ViewGroup 的触摸都喂进同一个共享状态数组；而 MotionEvent.getX() 是各视图
        // 自己的局部坐标，跨视图相减得到的 dx 全是垃圾值 —— 这就是「滑了没反应」的根因。
        // 关键（真机触摸链实测）：这台平板上**可见**的 QS 容器是
        // quick_status_bar_expanded_header 里的 QuickQSPanel（QQSSideLabelTileLayout，
        // 纯网格、12 格上限、没有 ViewPager）；QSPanel 里的 PagedTileLayout 虽然存在
        // （能算出 2 页），但根本不在触摸链上、也不可见。所以「原生翻页」在这台设备
        // 上救不回来，翻页只能靠改写 sysui_qs_tiles 换一页磁贴。
        // 手势必须挂在真正接收触摸的 QuickQSPanel 上，且做实例级门禁：
        // 之前挂在 ViewGroup 基类上、所有 ViewGroup 共用一个状态数组，
        // 而 MotionEvent.getX() 是各视图自己的局部坐标，跨视图相减全是垃圾值。
        bindSwipeHost(view);
        hookSwipeHost(context);
        // 圆点的放置依赖 sSwipeHost（QuickQSPanel），必须放在 bindSwipeHost 之后。
        addDots(context);
        hookPageIndicator(view);
        hideNativePager(view);
    }

    private static void validateFullList() {
        Object host = QsHook.getHost();
        if (host == null || sAll.isEmpty()) {
            return;
        }
        ArrayList arrayList = new ArrayList();
        ArrayList<String> arrayList2 = new ArrayList();
        for (String str : sAll) {
            boolean z = false;
            try {
                Object callMethod = XposedHelpers.callMethod(host, "createTile", new Object[]{str});
                if (callMethod != null) {
                    try {
                        Object callMethod2 = XposedHelpers.callMethod(callMethod, "isAvailable", new Object[0]);
                        if (callMethod2 instanceof Boolean) {
                            z = ((Boolean) callMethod2).booleanValue();
                        }
                    } catch (Throwable unused) {
                    }
                    z = true;
                }
            } catch (Throwable unused2) {
            }
            if (z || sForced.contains(str)) {
                arrayList.add(str);
            } else {
                arrayList2.add(str);
            }
        }
        if (!arrayList2.isEmpty()) {
            XLog.i("分页前校验: 有效 " + arrayList.size() + " 个，剔除 " + arrayList2.size() + " 个 → " + arrayList2);
            for (String str2 : arrayList2) {
                List<String> list = sInvalid;
                if (!list.contains(str2)) {
                    list.add(str2);
                }
            }
            sAll = arrayList;
            View view = sPager;
            if (view != null) {
                saveInvalid(view.getContext());
                return;
            }
            return;
        }
        XLog.i("分页前校验: 全部 " + sAll.size() + " 个均有效");
    }

    public static void forceSpec(String str) {
        if (str == null || str.isEmpty()) {
            return;
        }
        List<String> list = sForced;
        if (!list.contains(str)) {
            list.add(str);
        }
        sInvalid.remove(str);
        View view = sPager;
        if (view != null) {
            saveInvalid(view.getContext());
            saveForced(sPager.getContext());
        }
    }

    public static List<String> getInvalid() {
        return new ArrayList(sInvalid);
    }

    public static void removeInvalid(String str) {
        sInvalid.remove(str);
        View view = sPager;
        if (view != null) {
            saveInvalid(view.getContext());
        }
    }

    public static void markInvalid(String str) {
        if (str == null || str.isEmpty()) {
            return;
        }
        List<String> list = sInvalid;
        if (list.contains(str)) {
            return;
        }
        list.add(str);
        View view = sPager;
        if (view != null) {
            saveInvalid(view.getContext());
        }
    }

    private static List<String> splitCsv(String str) {
        ArrayList arrayList = new ArrayList();
        if (str == null) {
            return arrayList;
        }
        for (String str2 : str.split(",")) {
            String trim = str2.trim();
            if (!trim.isEmpty()) {
                arrayList.add(trim);
            }
        }
        return arrayList;
    }

    private static List<String> loadMaster(Context context) {
        String str;
        List<String> list;
        List<String> arrayList = new ArrayList<>();
        try {
            arrayList = splitCsv(Settings.Secure.getString(context.getContentResolver(), KEY_MASTER));
        } catch (Throwable th) {
            XLog.e("读取主列表失败", th);
        }
        List<String> readProviderTiles = readProviderTiles(context);
        if (readProviderTiles == null) {
            readProviderTiles = new ArrayList<>();
        }
        List<String> readSettings = readSettings(context);
        if (readProviderTiles.size() <= arrayList.size()) {
            str = "Secure主列表";
            list = arrayList;
        } else {
            str = "App备份";
            list = readProviderTiles;
        }
        if (readSettings.size() > list.size()) {
            str = "系统当前列表";
            list = readSettings;
        }
        XLog.i("主列表候选: Secure=" + arrayList.size() + " 备份=" + readProviderTiles.size() + " 系统=" + readSettings.size() + " → 采用" + str + "(" + list.size() + "个)");
        ArrayList arrayList2 = new ArrayList(list);
        if (!arrayList2.isEmpty()) {
            saveMaster(context, arrayList2);
        }
        return arrayList2;
    }

    private static void saveMaster(Context context, List<String> list) {
        try {
            Settings.Secure.putString(context.getContentResolver(), KEY_MASTER, String.join(",", list));
        } catch (Throwable th) {
            XLog.e("保存主列表失败", th);
        }
    }

    private static void loadInvalid(Context context) {
        List<String> list = sInvalid;
        list.clear();
        try {
            list.addAll(splitCsv(Settings.Secure.getString(context.getContentResolver(), KEY_BLACKLIST)));
            XLog.i("黑名单载入: " + list.size() + " 个 → " + list);
        } catch (Throwable th) {
            XLog.e("载入黑名单失败", th);
        }
    }

    private static void saveInvalid(Context context) {
        try {
            ContentResolver contentResolver = context.getContentResolver();
            List<String> list = sInvalid;
            Settings.Secure.putString(contentResolver, KEY_BLACKLIST, String.join(",", list));
            XLog.i("黑名单已保存: " + list.size() + " 个");
        } catch (Throwable th) {
            XLog.e("保存黑名单失败", th);
        }
    }

    private static void loadForced(Context context) {
        sForced.clear();
        try {
            String str = null;
            Bundle call = context.getContentResolver().call(QsConfig.URI, "getForced", (String) null, (Bundle) null);
            if (call != null) {
                str = call.getString("forced");
            }
            if (str != null) {
                for (String str2 : str.split(",")) {
                    String trim = str2.trim();
                    if (!trim.isEmpty()) {
                        sForced.add(trim);
                    }
                }
            }
            XLog.i("强制保留名单载入: " + sForced.size() + " 个");
        } catch (Throwable th) {
            XLog.e("载入强制名单失败", th);
        }
    }

    private static void saveForced(Context context) {
        try {
            Bundle bundle = new Bundle();
            bundle.putString("forced", String.join(",", sForced));
            context.getContentResolver().call(QsConfig.URI, "setForced", (String) null, bundle);
        } catch (Throwable th) {
            XLog.e("保存强制名单失败", th);
        }
    }

    private static int pageCount() {
        return Math.max(1, ((sAll.size() + pageSize()) - 1) / pageSize());
    }

    private static void hookTileCounter() {
        // 磁贴计数是纯调试用途，且 XposedBridge.hookAllMethods 在 LSPosed 混淆环境下
        // 会抛 NoSuchMethodError（返回类型混淆不匹配），对翻页无任何作用，直接跳过。
        // 磁贴数量以 sAll.size() 为准（见 install 里的日志）。
    }

    private static void hookHostChanges() {
        Object host = QsHook.getHost();
        if (host == null) {
            XLog.e("没有 QSTileHost，跳过列表变化监听");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(host.getClass(), "onTuningChanged", new Object[]{String.class, String.class, new SafeHook() { // from class: com.zyb.settingsenhance.qs.PageController.2
                protected void safeAfter(XC_MethodHook.MethodHookParam methodHookParam) {
                    if (PageController.sPager == null) {
                        return;
                    }
                    PageController.sPager.postDelayed(new Runnable() { // from class: com.zyb.settingsenhance.qs.PageController$2$$ExternalSyntheticLambda0
                        @Override // java.lang.Runnable
                        public final void run() {
                            PageController.refresh();
                        }
                    }, 600L);
                }
            }});
            XLog.i("列表变化监听已挂载");
        } catch (Throwable th) {
            XLog.e("挂载列表变化监听失败", th);
        }
    }

    private static void restoreFullList(Context context) {
        try {
            if (sAll.isEmpty()) {
                return;
            }
            List<String> readSettings = readSettings(context);
            if (readSettings.size() == sAll.size()) {
                return;
            }
            Settings.Secure.putString(context.getContentResolver(), KEY, String.join(",", sAll));
            XLog.i("已恢复完整列表: " + readSettings.size() + " → " + sAll.size());
        } catch (Throwable th) {
            XLog.e("恢复完整列表失败", th);
        }
    }

    public static void refresh() {
        View view = sPager;
        if (view == null) {
            return;
        }
        Context context = view.getContext();
        List<String> readSettings = readSettings(context);
        if (!readSettings.isEmpty() && readSettings.size() >= sAll.size()) {
            if (readSettings.size() == sAll.size() && new LinkedHashSet(readSettings).equals(new LinkedHashSet(sAll))) {
                return;
            }
            sAll = readSettings;
            sPage = 0;
            saveProviderTiles(context, readSettings);
            XLog.i("磁贴集合变化: " + sAll.size() + " 个，页数=" + pageCount());
            refreshDots(context);
        }
    }

    private static void addDots(final Context context) {
        QsConfig cfg = QsHook.config();
        // 选项 1：隐藏分页圆点 —— 直接把已有的行摘掉，不再创建。
        if (cfg.hideDots) {
            detachDots();
            sDots = null;
            XLog.i("页码点已按设置隐藏");
            return;
        }
        // 选项 2：圆点放到时钟右侧（和顶部「时间」同一行），不再吊在磁贴下方。
        if (cfg.dotsOnClock) {
            attachRightOfClock(context);
            return;
        }
        // 默认位置：磁贴下方。
        // sPager 往往就是 QSContainerImpl（FrameLayout），往里加子 View 会被 header 盖住，
        // 所以优先插进 QuickQSPanel 这个竖向 LinearLayout 里、排在磁贴网格后面，
        // 这样圆点是「磁贴正下方」，不会被上层挡住。
        View view = sSwipeHost != null ? sSwipeHost : sPager;
        if (view instanceof LinearLayout) {
            ViewGroup host = (ViewGroup) view;
            LinearLayout linearLayout2 = ensureDots(context);
            // 从「时钟右侧」切回默认位置时，重力会被上一次设成 CENTER_VERTICAL，
            // 这里显式复位成居中，否则圆点会贴到整行的左边缘。
            linearLayout2.setGravity(android.view.Gravity.CENTER);
            if (linearLayout2.getParent() instanceof ViewGroup) {
                ((ViewGroup) linearLayout2.getParent()).removeView(linearLayout2);
            }
            int round = Math.round(TypedValue.applyDimension(1, 30.0f,
                    context.getResources().getDisplayMetrics()));
            int index = host.getChildCount();
            try {
                host.addView(sDots, index, new LinearLayout.LayoutParams(-1, round));
                XLog.i("页码行插入: 父=" + host.getClass().getSimpleName() + " index=" + index
                        + " 高=" + round);
                refreshDots(context);
                sDots.postDelayed(new Runnable() { // from class: com.zyb.settingsenhance.qs.PageController$$ExternalSyntheticLambda1
                    @Override // java.lang.Runnable
                    public final void run() {
                        PageController.lambda$addDots$0(context);
                    }
                }, 1200L);
                return;
            } catch (Throwable th) {
                XLog.e("页码行插入失败，回退到分页器父容器", th);
            }
        }
        if (view == null || !(view.getParent() instanceof ViewGroup)) {
            XLog.e("分页器没有父容器");
            return;
        }
        ViewGroup viewGroup = (ViewGroup) view.getParent();
        LinearLayout linearLayout = ensureDots(context);
        linearLayout.setGravity(android.view.Gravity.CENTER);
        if (linearLayout.getParent() instanceof ViewGroup) {
            ((ViewGroup) linearLayout.getParent()).removeView(linearLayout);
        }
        int round = Math.round(TypedValue.applyDimension(1, 30.0f, context.getResources().getDisplayMetrics()));
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, round);
        int min = Math.min(viewGroup.indexOfChild(view) + 1, viewGroup.getChildCount());
        try {
            viewGroup.addView(sDots, min, layoutParams);
            XLog.i("页码行插入: 父=" + viewGroup.getClass().getSimpleName() + " index=" + min + " 高=" + round);
            refreshDots(context);
            sDots.postDelayed(new Runnable() { // from class: com.zyb.settingsenhance.qs.PageController$$ExternalSyntheticLambda1
                @Override // java.lang.Runnable
                public final void run() {
                    PageController.lambda$addDots$0(context);
                }
            }, 1200L);
        } catch (Throwable th) {
            XLog.e("页码行插入失败", th);
        }
    }

    /** 创建/复用页码行容器（横向排布的小圆点）。 */
    private static LinearLayout ensureDots(Context context) {
        LinearLayout linearLayout = sDots;
        if (linearLayout == null) {
            linearLayout = new LinearLayout(context);
            sDots = linearLayout;
            linearLayout.setOrientation(0);
            linearLayout.setGravity(17);
            linearLayout.setVisibility(0);
        }
        return linearLayout;
    }

    /** 把页码行从当前父容器上摘下来（父容器为空就跳过）。 */
    private static void detachDots() {
        LinearLayout linearLayout = sDots;
        if (linearLayout != null && linearLayout.getParent() instanceof ViewGroup) {
            ((ViewGroup) linearLayout.getParent()).removeView(linearLayout);
        }
    }

    /**
     * 配置热更新后重排圆点：隐藏就摘掉，否则按当前设置重新放置一次。
     *
     * <p>由 QsHook 的 ContentObserver 驱动，切换开关后不需要重启系统界面。
     */
    public static void reapplyDots(Context context) {
        if (context == null) {
            return;
        }
        if (QsHook.config().hideDots) {
            detachDots();
            sDots = null;
            XLog.i("页码点已按设置隐藏（热更新）");
            return;
        }
        addDots(context);
    }

    /**
     * 页码圆点挂到「时钟右侧」。
     *
     * <p>时钟在顶部这一行（quick_status_bar_date_privacy）里，但开启「时间/日期竖排」后
     * 它会被包进一个竖向 LinearLayout（corvex_timecol），所以不能简单用
     * indexOfChild(clock)+1 —— 那样会把圆点塞进竖排列里面、跑到时间下方。
     * 这里先沿父链上溯到「date_privacy 的直接子级」，再把圆点插在它后面，
     * 视觉上就正好在时间右边。
     */
    private static void attachRightOfClock(final Context context) {
        View header = sContainer != null ? QsHook.find(sContainer, "quick_status_bar_date_privacy") : null;
        if (header == null && sPager != null) {
            header = QsHook.find(sPager.getRootView(), "quick_status_bar_date_privacy");
        }
        if (!(header instanceof ViewGroup)) {
            XLog.e("页码点移到时钟右侧失败：找不到顶部日期行");
            return;
        }
        ViewGroup row = (ViewGroup) header;
        View clock = QsHook.find(row, "clock");
        if (clock == null) {
            XLog.e("页码点移到时钟右侧失败：找不到时钟");
            return;
        }
        View anchor = clock;
        while (anchor.getParent() instanceof ViewGroup && anchor.getParent() != row) {
            anchor = (View) anchor.getParent();
        }
        if (anchor.getParent() != row) {
            XLog.e("页码点移到时钟右侧失败：时钟不在顶部行里");
            return;
        }
        LinearLayout linearLayout = ensureDots(context);
        detachDots();
        linearLayout.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = android.view.Gravity.CENTER_VERTICAL;
        lp.setMarginStart(QsHook.dp(context, 8));
        int index = Math.min(row.indexOfChild(anchor) + 1, row.getChildCount());
        row.addView(linearLayout, index, lp);
        refreshDots(context);
        XLog.i("页码点已移到时钟右侧 index=" + index + " 页数=" + pageCount());
    }

    static /* synthetic */ void lambda$addDots$0(Context context) {
        LinearLayout linearLayout = sDots;
        if (linearLayout == null) {
            return;
        }
        boolean z = linearLayout.getParent() instanceof ViewGroup;
        int width = sDots.getWidth();
        int height = sDots.getHeight();
        XLog.i("页码行状态: attached=" + z + " 尺寸=" + width + "x" + height
                + " 子数=" + sDots.getChildCount() + " 页数=" + pageCount());
        // 磁贴此时才装载完，原生分页器的页数才是最终值，刷新一次点位
        refreshDots(context);
        if (!z || width == 0 || height == 0) {
            // 圆点已经在时钟右侧时不要再走「挂到顶部行 index=0」的兜底，
            // 否则会被挪到时钟左边。
            if (!QsHook.config().dotsOnClock) {
                attachToHeader(context);
            }
        }
    }

    private static void attachToHeader(Context context) {
        View view = sContainer;
        if (view == null || sDots == null) {
            return;
        }
        View find = QsHook.find(view, "quick_status_bar_date_privacy");
        if (!(find instanceof ViewGroup)) {
            XLog.e("兜底失败：没有顶部日期行");
            return;
        }
        ViewGroup viewGroup = (ViewGroup) find;
        if (sDots.getParent() instanceof ViewGroup) {
            ((ViewGroup) sDots.getParent()).removeView(sDots);
        }
        viewGroup.addView(sDots, 0, new LinearLayout.LayoutParams(-2, -2));
        XLog.i("页码行已改挂到顶部行");
    }

    private static void refreshDots(final Context context) {
        LinearLayout linearLayout = sDots;
        if (linearLayout == null) {
            return;
        }
        // 隐藏圆点后，翻页/磁贴变化仍会回调到这里，直接跳过不要再造点。
        if (QsHook.config().hideDots) {
            linearLayout.removeAllViews();
            return;
        }
        linearLayout.removeAllViews();
        int pageCount = pageCount();
        float f = context.getResources().getDisplayMetrics().density;
        if (pageCount <= 1) {
            View view = new View(context);
            GradientDrawable gradientDrawable = new GradientDrawable();
            gradientDrawable.setShape(1);
            gradientDrawable.setColor(872415231);
            view.setBackground(gradientDrawable);
            float f2 = 6.0f * f;
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(Math.round(f2), Math.round(f2));
            float f3 = f * 4.0f;
            layoutParams.setMargins(Math.round(f3), 0, Math.round(f3), 0);
            sDots.addView(view, layoutParams);
            return;
        }
        // 左箭头已去掉，只留页码点（手势翻页代替）
        int i = 0;
        while (i < pageCount) {
            final int idx = i;
            View view2 = new View(context);
            GradientDrawable gradientDrawable2 = new GradientDrawable();
            gradientDrawable2.setShape(1);
            gradientDrawable2.setColor(i == sPage ? -1 : 1442840575);
            view2.setBackground(gradientDrawable2);
            int round = Math.round((i == sPage ? 9 : 7) * f);
            LinearLayout.LayoutParams layoutParams2 = new LinearLayout.LayoutParams(round, round);
            int round2 = Math.round(7.0f * f);
            layoutParams2.setMargins(round2, 0, round2, 0);
            view2.setLayoutParams(layoutParams2);
            view2.setClickable(true);
            view2.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.PageController$$ExternalSyntheticLambda3
                @Override // android.view.View.OnClickListener
                public final void onClick(View view3) {
                    PageController.lambda$refreshDots$2(idx, context, view3);
                }
            });
            sDots.addView(view2);
            i++;
        }
        // 右箭头已去掉，只留页码点（手势翻页代替）
    }

    static /* synthetic */ void lambda$refreshDots$2(int i, Context context, View view) {
        XLog.i("点击页码 " + (i + 1));
        swapTo(context, i);
    }

    private static View arrow(Context context, String str, final Runnable runnable) {
        float f = context.getResources().getDisplayMetrics().density;
        TextView textView = new TextView(context);
        textView.setText(str);
        textView.setTextColor(-1512723);
        textView.setTextSize(2, 18.0f);
        textView.setGravity(17);
        textView.setClickable(true);
        float f2 = 10.0f * f;
        textView.setPadding(Math.round(f2), 0, Math.round(f2), 0);
        textView.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.PageController$$ExternalSyntheticLambda0
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                runnable.run();
            }
        });
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(Math.round(34.0f * f), Math.round(28.0f * f));
        float f3 = f * 6.0f;
        layoutParams.setMargins(Math.round(f3), 0, Math.round(f3), 0);
        textView.setLayoutParams(layoutParams);
        return textView;
    }

    public static void swapBy(int i) {
        View view = sPager;
        if (view == null) {
            return;
        }
        swap(view.getContext(), i);
    }

    public static List<String> getFullTiles() {
        return new ArrayList(sMaster);
    }

    public static void setFullTiles(List<String> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        sMaster = new ArrayList(list);
        sPage = 0;
        View view = sPager;
        if (view != null) {
            Context context = view.getContext();
            saveMaster(context, sMaster);
            ArrayList arrayList = new ArrayList(sMaster);
            arrayList.removeAll(sInvalid);
            sAll = arrayList;
            validateFullList();
            restoreFullList(context);
        }
        XLog.i("主列表已更新: " + sMaster.size() + " 个，生效=" + sAll.size() + "，页数=" + pageCount());
    }

    public static String pageLabel() {
        return (sPage + 1) + "/" + pageCount();
    }

    public static boolean hasPages() {
        return pageCount() > 1;
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void swapTo(Context context, int i) {
        int pageCount = pageCount();
        if (pageCount <= 1) {
            XLog.i("只有 1 页，切换无效");
            return;
        }
        int i2 = ((i % pageCount) + pageCount) % pageCount;
        if (i2 == sPage) {
            return;
        }
        // 切页方式：只把当前页的 12 个磁贴写进 sysui_qs_tiles。
        // 这台平板上可见的 QS 是 QuickQSPanel（12 格纯网格、没有 ViewPager），
        // 没有「翻页」能力，只能靠换一页磁贴来实现。
        try {
            int pageSize = pageSize();
            ArrayList arrayList = new ArrayList();
            int i3 = i2 * pageSize;
            while (true) {
                int i4 = i2 + 1;
                if (i3 < Math.min(sAll.size(), i4 * pageSize)) {
                    arrayList.add(sAll.get(i3));
                    i3++;
                } else {
                    String join = String.join(",", arrayList);
                    Settings.Secure.putString(context.getContentResolver(), KEY, join);
                    sPage = i2;
                    XLog.i("严格分页 → 第 " + i4 + "/" + pageCount + " 页，写入 " + arrayList.size() + " 个: " + join);
                    QsEditorOverlay.forceReloadHostPublic(join);
                    refreshDots(context);
                    return;
                }
            }
        } catch (Throwable th) {
            XLog.e("切页失败", th);
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void swap(Context context, int i) {
        if (sSwapping) {
            return;
        }
        sSwapping = true;
        try {
            swapTo(context, sPage + i);
        } finally {
            sSwapping = false;
        }
    }

    /**
     * 找到系统原生的 QS 分页器 `PagedTileLayout`（继承 androidx ViewPager）。
     *
     * <p>它在 QSPanel 的 `mTileLayout` 字段里。拿到后：
     * <ul>
     *   <li>翻页交给 ViewPager 自己的手势，不再自研；</li>
     *   <li>程序化切页直接调它的 `setCurrentItem(page, true)`；</li>
     *   <li>页码点靠监听 ViewPager 的选中回调同步。</li>
     * </ul>
     */
    private static void bindNativePager(final View qsRoot) {
        try {
            View panel = QsHook.find(qsRoot, "quick_settings_panel");
            if (panel == null) {
                XLog.e("绑定原生分页器失败：找不到 QSPanel");
                return;
            }
            Object tileLayout = XposedHelpers.getObjectField(panel, "mTileLayout");
            if (!(tileLayout instanceof View)) {
                XLog.e("QSPanel.mTileLayout 不是 View: " + tileLayout);
                return;
            }
            sNativePager = (View) tileLayout;
            int pages = -1;
            try {
                Object n = XposedHelpers.callMethod(sNativePager, "getNumPages");
                if (n instanceof Integer) {
                    pages = (Integer) n;
                }
            } catch (Throwable ignored) {
            }
            XLog.i("原生分页器已绑定: " + sNativePager.getClass().getName()
                    + " 页数=" + pages + " 磁贴=" + sAll.size());
            // 同步当前页：系统可能在恢复实例状态后停在第 2 页
            try {
                Object cur = XposedHelpers.callMethod(sNativePager, "getCurrentPageNumber");
                if (cur instanceof Integer) {
                    sPage = (Integer) cur;
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            XLog.e("绑定原生分页器异常", t);
        }
    }

    /**
     * 监听原生 ViewPager 的页面切换，同步自己的页码点和 sPage。
     *
     * <p>优先 hook `ViewPager.dispatchOnPageSelected(int)`（滑动和 setCurrentItem
     * 都会走到它）；拿不到再退回 hook `PagedTileLayout$1.onPageSelected`。
     */
    private static void hookNativePageChange(final Context context) {
        if (sNativePager == null) {
            return;
        }
        try {
            Class<?> vp = XposedHelpers.findClassIfExists(
                    "androidx.viewpager.widget.ViewPager",
                    sNativePager.getClass().getClassLoader());
            if (vp != null) {
                XposedHelpers.findAndHookMethod(vp, "dispatchOnPageSelected", int.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                if (param.thisObject != sNativePager) {
                                    return;
                                }
                                int pos = (Integer) param.args[0];
                                onNativePageChanged(context, pos);
                            }
                        });
                XLog.i("原生翻页监听已挂载: ViewPager.dispatchOnPageSelected");
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> inner = XposedHelpers.findClassIfExists(
                    "com.android.systemui.qs.PagedTileLayout$1",
                    sNativePager.getClass().getClassLoader());
            if (inner != null) {
                XposedHelpers.findAndHookMethod(inner, "onPageSelected", int.class,
                        new SafeHook() {
                            @Override
                            protected void safeAfter(MethodHookParam param) {
                                onNativePageChanged(context, (Integer) param.args[0]);
                            }
                        });
                XLog.i("原生翻页监听已挂载: PagedTileLayout$1.onPageSelected");
            }
        } catch (Throwable t) {
            XLog.e("原生翻页监听挂载失败", t);
        }
    }

    private static void onNativePageChanged(Context context, int pos) {
        if (pos < 0) {
            return;
        }
        if (pos == sPage) {
            // ViewPager 会重复回调同一个位置，值没变就不用重建页码点
            refreshDots(context);
            return;
        }
        sPage = pos;
        XLog.i("原生翻页 → 第 " + (pos + 1) + "/" + pageCount() + " 页");
        refreshDots(context);
    }

    /**
     * 在 PagedTileLayout.onMeasure 之后强制把分页收敛到「每页 12 个」。
     *
     * <p>为什么不能只 hook updateMaxRows：它只在 `mDistributeTiles` 为真、或可用高度
     * 变化时才被调用；我们的 hook 是在 QS 第一次布局之后才装上的，之后这个条件
     * 再也不满足，回调永远不触发（实测日志里一条 updateMaxRows 都没有）。
     *
     * <p>所以改成在每次 onMeasure 之后检查：行数超过上限就把所有页的 mRows 改成上限，
     * 再 post 一次 distributeTiles() 让 PagedTileLayout 重新分页（避免在 layout 过程中
     * 直接 setAdapter 引发布局重入）。
     */
    private static void hookNativeLayout() {
        if (sNativePager == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(sNativePager.getClass(), "onMeasure",
                    int.class, int.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            if (param.thisObject != sNativePager || sForcingPages) {
                                return;
                            }
                            try {
                                Object pagesObj = XposedHelpers.getObjectField(
                                        param.thisObject, "mPages");
                                if (!(pagesObj instanceof java.util.List)) {
                                    return;
                                }
                                java.util.List pages = (java.util.List) pagesObj;
                                if (pages.isEmpty()) {
                                    return;
                                }
                                View p0 = (View) pages.get(0);
                                int cols = XposedHelpers.getIntField(p0, "mColumns");
                                int rows = XposedHelpers.getIntField(p0, "mRows");
                                if (cols <= 0) {
                                    return;
                                }
                                final int cap = Math.max(1, (pageSize() + cols - 1) / cols);
                                if (rows <= cap) {
                                    return;
                                }
                                for (Object p : pages) {
                                    XposedHelpers.setIntField(p, "mRows", cap);
                                }
                                final int oldRows = rows;
                                sForcingPages = true;
                                ((View) param.thisObject).post(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            XposedHelpers.callMethod(sNativePager, "distributeTiles");
                                            Object n = XposedHelpers.callMethod(
                                                    sNativePager, "getNumPages");
                                            XLog.i("强制原生分页: 行数 " + oldRows + " -> " + cap
                                                    + "，原生页数=" + n);
                                        } catch (Throwable t) {
                                            XLog.e("强制原生分页失败", t);
                                        } finally {
                                            sForcingPages = false;
                                        }
                                    }
                                });
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XLog.i("PagedTileLayout.onMeasure 已 hook（分页收敛）");
        } catch (Throwable t) {
            XLog.e("hook PagedTileLayout.onMeasure 失败", t);
        }
    }

    /** 临时探针：确认触摸事件是否真的到达 ViewPager（排查滑动无效用）。 */
    private static void hookTouchProbe() {
        if (sNativePager == null) {
            return;
        }
        try {
            Class<?> vp = XposedHelpers.findClassIfExists(
                    "androidx.viewpager.widget.ViewPager",
                    sNativePager.getClass().getClassLoader());
            if (vp == null) {
                return;
            }
            XC_MethodHook probe = new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    if (param.thisObject != sNativePager) {
                        return;
                    }
                    if (sTouchLog > 40) {
                        return;
                    }
                    android.view.MotionEvent e = (android.view.MotionEvent) param.args[0];
                    sTouchLog++;
                    XLog.i("触摸探针 " + param.method.getName() + " action="
                            + e.getActionMasked() + " x=" + (int) e.getX()
                            + " y=" + (int) e.getY()
                            + " result=" + param.getResult()
                            + " scrollX=" + ((View) param.thisObject).getScrollX());
                }
            };
            XposedHelpers.findAndHookMethod(vp, "onInterceptTouchEvent",
                    android.view.MotionEvent.class, probe);
            XposedHelpers.findAndHookMethod(vp, "onTouchEvent",
                    android.view.MotionEvent.class, probe);
            XLog.i("触摸探针已挂载");
        } catch (Throwable t) {
            XLog.e("挂载触摸探针失败", t);
        }
        // 上溯探针：确认事件在链路的哪一层被吃掉。
        // 注意 QSPanel 等类并没有覆写 dispatchTouchEvent，findAndHookMethod 会失败，
        // 只能在 ViewGroup 基类上挂一个，再按实例类型过滤。
        try {
            XposedHelpers.findAndHookMethod(android.view.ViewGroup.class, "dispatchTouchEvent",
                    android.view.MotionEvent.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (sTouchLog > 40) {
                                return;
                            }
                            String cn = param.thisObject.getClass().getName();
                            if (!(cn.contains("QSPanel") || cn.contains("QSContainerImpl")
                                    || cn.contains("NotificationStackScrollLayout")
                                    || cn.contains("PagedTileLayout")
                                    || cn.contains("NonInterceptingScrollView")
                                    || cn.contains("NotificationShadeWindowView"))) {
                                return;
                            }
                            android.view.MotionEvent e = (android.view.MotionEvent) param.args[0];
                            sTouchLog++;
                            int idx = cn.lastIndexOf('.');
                            XLog.i("触摸链 " + cn.substring(idx + 1)
                                    + " action=" + e.getActionMasked()
                                    + " x=" + (int) e.getX() + " y=" + (int) e.getY());
                        }
                    });
            XLog.i("触摸链探针已挂载（ViewGroup 基类 + 类型过滤）");
        } catch (Throwable t) {
            XLog.e("触摸链探针挂载失败", t);
        }
    }

    /**
     * 判断某个 TileLayout 是不是 QS 分页器里的页（用它内部的 mPages 列表，而不是 getParent）。
     */
    private static boolean isPagerPage(Object tileLayout) {
        try {
            Object pages = XposedHelpers.getObjectField(sNativePager, "mPages");
            if (pages instanceof java.util.List) {
                return ((java.util.List) pages).contains(tileLayout);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 把原生每页的行数收窄，让 18 个磁贴真正分成 2 页、ViewPager 才可滑动。
     *
     * <p>实测（真机日志 `原生分页器已绑定 … 页数=1`）：MTK 这版按可用高度算出
     * 一页能放 3 行 × 6 列 = 18 个，18 个磁贴正好塞满一页，ViewPager 只有 1 页，
     * 所以滑动永远没反应——模块之前的「第 2 页」是靠改写 sysui_qs_tiles 伪造的。
     *
     * <p>这里 hook `TileLayout.updateMaxRows`（每页行数的唯一计算点），把行数压到
     * `ceil(12 / 列数)` = 2 行 → 每页 12 个 → 原生分页得到 2 页，滑动、跟手动画、
     * 边界回弹全部由 ViewPager 提供。
     */
    private static void hookNativeRows() {
        if (sNativePager == null) {
            return;
        }
        ClassLoader cl = sNativePager.getClass().getClassLoader();
        XC_MethodHook clamp = new SafeHook() {
            @Override
            protected void safeAfter(MethodHookParam param) {
                try {
                    View self = (View) param.thisObject;
                    // 归属判定不能用 getParent：PagedTileLayout.onMeasure 直接对
                    // mPages.get(0) 调用 updateMaxRows，此时该页可能还没被 adapter
                    // 挂到 ViewPager 上，getParent() 是 null。改查 mPages 列表。
                    if (!isPagerPage(param.thisObject)) {
                        return;
                    }
                    int cols = XposedHelpers.getIntField(self, "mColumns");
                    int rows = XposedHelpers.getIntField(self, "mRows");
                    if (cols <= 0 || rows <= 0) {
                        return;
                    }
                    int cap = Math.max(1, (pageSize() + cols - 1) / cols);
                    if (sRowsLog < 6) {
                        sRowsLog++;
                        XLog.i("updateMaxRows: 列=" + cols + " 行=" + rows
                                + " 目标上限=" + cap);
                    }
                    if (rows > cap) {
                        XposedHelpers.setIntField(self, "mRows", cap);
                        // 返回 true 让 PagedTileLayout 立刻重新分页
                        SafeHook.setResult(param, Boolean.TRUE);
                        XLog.i("每页行数收敛: " + rows + " -> " + cap + "（列=" + cols + "）");
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        // 关键：分页页是 SideLabelTileLayout（qs_paged_page.xml 的根节点），
        // 它 **覆写** 了 updateMaxRows，只 hook 基类 TileLayout 永远收不到回调
        // （Java 虚分派走子类方法）。两个都 hook：基类兜住 QuickQSPanel 的页。
        String[] classes = {
                "com.android.systemui.qs.SideLabelTileLayout",
                "com.android.systemui.qs.TileLayout",
        };
        int hooked = 0;
        for (String name : classes) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(name, cl);
                if (c == null) {
                    continue;
                }
                XposedHelpers.findAndHookMethod(c, "updateMaxRows",
                        int.class, int.class, clamp);
                hooked++;
                XLog.i("updateMaxRows 已 hook: " + c.getSimpleName());
            } catch (Throwable t) {
                XLog.e("hook updateMaxRows 失败: " + name, t);
            }
        }
        if (hooked == 0) {
            XLog.e("限制原生每页行数失败：没找到 updateMaxRows");
        } else {
            XLog.i("原生每页上限已设为 " + pageSize() + " 个");
        }
    }


    /**
     * 绑定真正接收 QS 触摸的容器。
     *
     * <p>实测触摸链（真机 logcat）：NotificationShadeWindowView → QSContainerImpl →
     * QuickQSPanel → QuickQSPanel$QQSSideLabelTileLayout。也就是说这台平板上
     * **可见且可交互**的 QS 网格是 QuickQSPanel，它只有 12 格、没有 ViewPager；
     * QSPanel 里的 PagedTileLayout 虽然存在（能算出 2 页），却不在触摸链上。
     */
    private static void bindSwipeHost(final View qsRoot) {
        try {
            View host = QsHook.find(qsRoot, "quick_qs_panel");
            if (host == null) {
                host = findQuickPanel(qsRoot, 0);
            }
            if (host == null) {
                XLog.e("找不到 QuickQSPanel，滑动翻页不可用");
                return;
            }
            sSwipeHost = host;
            XLog.i("手势目标已绑定: " + host.getClass().getName() + " w=" + host.getWidth());
        } catch (Throwable t) {
            XLog.e("绑定手势目标失败", t);
        }
    }

    private static View findQuickPanel(View v, int depth) {
        if (v == null || depth > 12) {
            return null;
        }
        if (v.getClass().getName().endsWith("QuickQSPanel")) {
            return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findQuickPanel(g.getChildAt(i), depth + 1);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    /**
     * 滑动翻页：在 ViewGroup.onInterceptTouchEvent 上挂一次，用**实例门禁**只让
     * QuickQSPanel 参与，状态也按「单次手势」维护。
     *
     * <p>旧实现的两个致命问题（导致「滑了没反应」）：
     * <ol>
     *   <li>钩子挂在 ViewGroup 基类上却没有任何实例过滤，SystemUI 里每个 ViewGroup
     *       的触摸都会跑进来；</li>
     *   <li>所有视图共用一个 float[4] 状态，而 MotionEvent.getX() 是相对各自视图的
     *       局部坐标，跨视图相减得到的 dx/dy 全是垃圾值。</li>
     * </ol>
     *
     * <p>现在：DOWN 记起点，MOVE 里一旦横向位移超过面板宽度 20%（且明显大于纵向）
     * 就立刻切页并标记本次手势已消费，UP/CANCEL 复位。磁贴点击不受影响——我们只观察，
     * 从不返回 true 去拦截事件。
     */
    private static void hookSwipeHost(final Context context) {
        if (sSwipeHost == null || sSwipeHooked) {
            return;
        }
        sSwipeHooked = true;
        try {
            XposedHelpers.findAndHookMethod(android.view.ViewGroup.class,
                    "onInterceptTouchEvent", MotionEvent.class, new SafeHook() {
                        @Override
                        protected void safeBefore(MethodHookParam param) {
                            if (param.thisObject != sSwipeHost) {
                                return; // 实例门禁：其他 ViewGroup 直接放行
                            }
                            MotionEvent e = (MotionEvent) param.args[0];
                            switch (e.getActionMasked()) {
                                case MotionEvent.ACTION_DOWN:
                                    sDownX = e.getX();
                                    sDownY = e.getY();
                                    sTracking = true;
                                    sSwiped = false;
                                    break;
                                case MotionEvent.ACTION_MOVE:
                                    if (!sTracking || sSwiped) {
                                        break;
                                    }
                                    float dx = e.getX() - sDownX;
                                    float dy = e.getY() - sDownY;
                                    int w = sSwipeHost.getWidth();
                                    float threshold = Math.max(90f, w * 0.20f);
                                    if (Math.abs(dx) >= threshold
                                            && Math.abs(dx) >= Math.abs(dy) * 1.5f) {
                                        sSwiped = true;
                                        XLog.d("滑动翻页 dx=" + ((int) dx) + " dy=" + ((int) dy)
                                                + " 阈值=" + ((int) threshold));
                                        PageController.swap(context, dx < 0 ? 1 : -1);
                                    }
                                    break;
                                case MotionEvent.ACTION_UP:
                                case MotionEvent.ACTION_CANCEL:
                                    sTracking = false;
                                    sSwiped = false;
                                    break;
                                default:
                                    break;
                            }
                        }
                    });
            XLog.i("滑动翻页已挂载（实例门禁: QuickQSPanel）");
        } catch (Throwable t) {
            XLog.e("挂载滑动翻页失败", t);
        }
    }

    /**
     * 压住 A14 的原生页码点（{@code com.android.systemui.qs.PageIndicator}）。
     *
     * <p>为什么要单独挂钩子、而不是像 A12 那样只 GONE 一次：
     * A14 把 PageIndicator 从 PagedTileLayout 内部挪到了 QSPanel 外面，
     * 由 {@code PagedTileLayout.setPageIndicator()} 注入，而那个方法每次都调
     * {@code PageIndicator.setNumPages(mPages.size())}，setNumPages 里有一句
     * {@code setVisibility(numPages > 1 ? VISIBLE : GONE)}。
     * 结果是：我们 GONE 掉的指示器，只要磁贴重建一次（翻页、编辑、旋屏、插拔卡）
     * 就会被系统自己拉回 VISIBLE —— 这就是 A14 上「两排圆点」的来源。
     *
     * <p>A12 的 PagedTileLayout 没有 setPageIndicator（已反汇编确认），
     * 指示器是它自己 inflate 并持有的，没有复活路径，所以旧机不出这个问题。
     *
     * <p>钩在 setNumPages 的 after 里：系统爱设几页设几页，可见性永远是 GONE。
     */
    private static void hookPageIndicator(final View root) {
        if (sIndicatorHooked) {
            return;
        }
        ClassLoader cl;
        try {
            cl = root.getContext().getClassLoader();
        } catch (Throwable t) {
            XLog.e("取 ClassLoader 失败，跳过 PageIndicator 压制", t);
            return;
        }
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.systemui.qs.PageIndicator", cl);
        if (cls == null) {
            XLog.i("没有 PageIndicator 类，跳过压制");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "setNumPages", int.class, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof View)) {
                            return;
                        }
                        View v = (View) param.thisObject;
                        if (v.getVisibility() != View.GONE) {
                            v.setVisibility(View.GONE);
                            XLog.d("原生页码点复活，已再次压制");
                        }
                    } catch (Throwable t) {
                        XLog.e("压制 PageIndicator 失败", t);
                    }
                }
            });
            sIndicatorHooked = true;
            XLog.i("PageIndicator.setNumPages 已压制");
        } catch (Throwable t) {
            XLog.e("hook PageIndicator.setNumPages 失败", t);
        }
    }

    /**
     * 隐藏作业帮自带的翻页指示器（头像右侧那个「‹ 1/2 ›」）。
     *
     * <p>它是 zyb_status_head 里的原生控件，文字是 ‹ / › 加页码。
     * Lucent 自己插的页码点在 QSPanel 里，两者是两套东西，所以只删 Lucent 的箭头不够。
     * 这里按「文本是 ‹ 或 ›、或者 id 名含 page」来找，找到就 GONE。
     */
    private static void hideNativePager(final View root) {
        // QS 面板每次刷新都会重建/重置可见性，一次 GONE 会被覆盖回去。
        // 这里连续压几次，覆盖住它的重建节奏。A14 的 QSPanel 层级比 A12 深一层，
        // 且下拉动画结束后还会再刷一次，所以窗口拉到 4 秒。
        for (int delay : new int[]{0, 60, 200, 500, 1200, 2500, 4000}) {
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        java.util.ArrayList<View> found = new java.util.ArrayList<View>();
                        collectPagerViews(root, found, 0);
                        for (View v : found) {
                            if (v.getVisibility() != View.GONE) {
                                v.setVisibility(View.GONE);
                                XLog.d("压制原生翻页控件: " + v.getClass().getSimpleName());
                            }
                        }
                    } catch (Throwable t) {
                        XLog.e("隐藏原生翻页控件失败: " + t);
                    }
                }
            }, delay);
        }
    }

    private static void collectPagerViews(View v, java.util.List<View> out, int depth) {
        if (v == null || depth > 24) {
            return;
        }
        // 按类名认人最可靠：A14 的指示器就叫 com.android.systemui.qs.PageIndicator，
        // 它是 LinearLayout 子类，本身没有文字，只靠 id 匹配容易漏（层级深、id 被复用）。
        if (v.getClass().getName().endsWith(".qs.PageIndicator")) {
            out.add(v);
            return;
        }
        if (v instanceof TextView) {
            CharSequence text = ((TextView) v).getText();
            if (text != null) {
                String t = text.toString().trim();
                if ("\u2039".equals(t) || "\u203a".equals(t)) {
                    out.add(v);
                }
            }
        }
        // 有些翻页控件是图片按钮或容器，没有文字，按 id 名兜底
        try {
            int id = v.getId();
            if (id != -1) {
                String name = v.getResources().getResourceEntryName(id);
                if (name != null && (name.contains("page_indicator")
                        || name.contains("zyb_page") || name.contains("page_switch"))) {
                    out.add(v);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectPagerViews(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static List<String> loadFullTiles(Context context) {
        List<String> readSettings = readSettings(context);
        if (!readSettings.isEmpty()) {
            saveProviderTiles(context, readSettings);
            return readSettings;
        }
        List<String> readProviderTiles = readProviderTiles(context);
        return readProviderTiles != null ? readProviderTiles : new ArrayList();
    }

    private static List<String> readSettings(Context context) {
        ArrayList arrayList = new ArrayList();
        try {
            String string = Settings.Secure.getString(context.getContentResolver(), KEY);
            if (string != null) {
                for (String str : string.split(",")) {
                    String trim = str.trim();
                    if (!trim.isEmpty()) {
                        arrayList.add(trim);
                    }
                }
            }
        } catch (Throwable th) {
            XLog.e("读取设置失败", th);
        }
        return arrayList;
    }

    private static List<String> readProviderTiles(Context context) {
        String string;
        try {
            Bundle call = context.getContentResolver().call(QsConfig.URI, "getTiles", (String) null, (Bundle) null);
            if (call != null && (string = call.getString("tiles")) != null && !string.isEmpty()) {
                ArrayList arrayList = new ArrayList();
                for (String str : string.split(",")) {
                    String trim = str.trim();
                    if (!trim.isEmpty()) {
                        arrayList.add(trim);
                    }
                }
                return arrayList;
            }
        } catch (Throwable th) {
            XLog.e("读取备份磁贴失败", th);
        }
        return null;
    }

    private static void saveProviderTiles(Context context, List<String> list) {
        try {
            Bundle bundle = new Bundle();
            bundle.putString("tiles", String.join(",", list));
            context.getContentResolver().call(QsConfig.URI, "setTiles", (String) null, bundle);
        } catch (Throwable th) {
            XLog.e("备份磁贴失败", th);
        }
    }
}
