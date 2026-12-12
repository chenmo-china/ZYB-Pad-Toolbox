package com.zyb.settingsenhance.qs;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/* loaded from: classes.dex */
public final class QsEditorOverlay {
    private static final String KEY = "sysui_qs_tiles";
    private static LinearLayout sAddedBox;
    private static LinearLayout sAvailableBox;
    private static TextView sHint;
    private static View sOverlay;
    private static List<String> sCurrent = new ArrayList();
    private static int sSelectIndex = -1;

    private QsEditorOverlay() {
    }

    /**
     * 铅笔点击入口。
     *
     * <p>这里必须吞掉所有异常：这个方法跑在 SystemUI 的主线程上，
     * 任何 throw 都会变成整个系统界面的 FATAL EXCEPTION 并重启
     * （之前 {@code labelOf} 是反编译空壳，点一次铅笔就崩一次）。
     */
    public static void toggle(View view) {
        if (sOverlay != null) {
            try {
                hide();
            } catch (Throwable th) {
                XLog.e("关闭编辑面板失败", th);
                sOverlay = null;
            }
            return;
        }
        try {
            show(view);
        } catch (Throwable th) {
            XLog.e("打开编辑面板失败", th);
            try {
                hide();
            } catch (Throwable ignored) {
            }
            Toast.makeText(view.getContext(), "编辑面板打开失败：" + th.getClass().getSimpleName(), 0).show();
        }
    }

    public static void hide() {
        View view = sOverlay;
        sOverlay = null;
        sSelectIndex = -1;
        if (view == null || !(view.getParent() instanceof ViewGroup)) {
            return;
        }
        ((ViewGroup) view.getParent()).removeView(view);
    }

    /** 编辑面板是否正开着（锁屏门禁变化时需要判断要不要强制收起）。 */
    public static boolean isShowing() {
        return sOverlay != null;
    }

    private static void show(View view) {
        int i;
        final Context context = view.getContext();
        // 先把面板上真实的磁贴名抓下来：静态表不可能覆盖厂商定制磁贴
        // （这台机器就有 notification_sound / reading_mode / aiscreen 等），
        // 用 QSTile.getTileLabel() 读到的名字和面板上显示的一字不差。
        refreshLiveLabels();
        View rootView = view.getRootView();
        if (!(rootView instanceof ViewGroup)) {
            XLog.e("根视图不是 ViewGroup");
            return;
        }
        ViewGroup viewGroup = (ViewGroup) rootView;
        ArrayList arrayList = new ArrayList(PageController.getFullTiles());
        sCurrent = arrayList;
        if (arrayList.isEmpty()) {
            sCurrent = readTiles(context);
        }
        sSelectIndex = -1;
        LinearLayout linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(1);
        linearLayout.setBackgroundColor(-15592942);
        linearLayout.setClickable(true);
        LinearLayout linearLayout2 = new LinearLayout(context);
        linearLayout2.setOrientation(0);
        linearLayout2.setGravity(16);
        linearLayout2.setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 8));
        TextView textView = new TextView(context);
        textView.setText("<");
        textView.setTextSize(2, 20.0f);
        textView.setTextColor(-1);
        textView.setPadding(dp(context, 8), dp(context, 4), dp(context, 12), dp(context, 4));
        textView.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda5
            @Override // android.view.View.OnClickListener
            public final void onClick(View view2) {
                QsEditorOverlay.hide();
            }
        });
        linearLayout2.addView(textView);
        TextView textView2 = new TextView(context);
        textView2.setText("编辑快捷设置");
        textView2.setTextSize(2, 18.0f);
        textView2.setTextColor(-1);
        linearLayout2.addView(textView2, new LinearLayout.LayoutParams(0, -2, 1.0f));
        TextView textView3 = new TextView(context);
        textView3.setText("完成");
        textView3.setTextSize(2, 15.0f);
        textView3.setTextColor(-6370305);
        textView3.setPadding(dp(context, 10), dp(context, 4), dp(context, 8), dp(context, 4));
        textView3.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda6
            @Override // android.view.View.OnClickListener
            public final void onClick(View view2) {
                QsEditorOverlay.save(context);
            }
        });
        linearLayout2.addView(textView3);
        linearLayout.addView(linearLayout2, new LinearLayout.LayoutParams(-1, -2));
        TextView textView4 = new TextView(context);
        sHint = textView4;
        textView4.setTextSize(2, 12.0f);
        sHint.setTextColor(-7686920);
        sHint.setPadding(dp(context, 18), 0, dp(context, 18), dp(context, 6));
        linearLayout.addView(sHint);
        ScrollView scrollView = new ScrollView(context);
        LinearLayout linearLayout3 = new LinearLayout(context);
        linearLayout3.setOrientation(1);
        linearLayout3.setPadding(dp(context, 16), 0, dp(context, 16), dp(context, 24));
        linearLayout3.addView(sectionTitle(context, "已添加（长按排序，X 移除）"));
        LinearLayout linearLayout4 = new LinearLayout(context);
        sAddedBox = linearLayout4;
        linearLayout4.setOrientation(1);
        linearLayout3.addView(sAddedBox);
        linearLayout3.addView(sectionTitle(context, "可添加（点 + 加入）"));
        LinearLayout linearLayout5 = new LinearLayout(context);
        sAvailableBox = linearLayout5;
        linearLayout5.setOrientation(1);
        linearLayout3.addView(sAvailableBox);
        scrollView.addView(linearLayout3);
        linearLayout.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        if (viewGroup.getWidth() > 0) {
            i = viewGroup.getWidth() / 2;
        } else {
            i = context.getResources().getDisplayMetrics().widthPixels / 2;
        }
        FrameLayout.LayoutParams layoutParams = new FrameLayout.LayoutParams(i, -1);
        layoutParams.gravity = 8388659;
        viewGroup.addView(linearLayout, layoutParams);
        sOverlay = linearLayout;
        render(context);
        XLog.i("编辑面板已显示，宽=" + i + "，磁贴=" + sCurrent.size());
    }

    private static void render(final Context context) {
        LinearLayout linearLayout = sAddedBox;
        if (linearLayout == null || sAvailableBox == null) {
            return;
        }
        linearLayout.removeAllViews();
        sAvailableBox.removeAllViews();
        int i = 0;
        while (i < sCurrent.size()) {
            final int idx = i;
            View row = row(context, sCurrent.get(i), "✕", i == sSelectIndex, new Runnable() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda0
                @Override // java.lang.Runnable
                public final void run() {
                    QsEditorOverlay.lambda$render$2(idx, context);
                }
            });
            row.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda1
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    QsEditorOverlay.lambda$render$3(idx, context, view);
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda2
                @Override // android.view.View.OnLongClickListener
                public final boolean onLongClick(View view) {
                    return QsEditorOverlay.lambda$render$4(idx, context, view);
                }
            });
            sAddedBox.addView(row);
            i++;
        }
        List<String> availableSpecs = availableSpecs(context, sCurrent);
        for (String str : availableSpecs) {
            sAvailableBox.addView(row(context, str, "＋", false, new Runnable() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda3
                @Override // java.lang.Runnable
                public final void run() {
                    QsEditorOverlay.lambda$render$5(str, context);
                }
            }));
        }
        if (availableSpecs.isEmpty()) {
            TextView textView = new TextView(context);
            textView.setText("没有更多可添加的图标");
            textView.setTextColor(-6381922);
            textView.setTextSize(2, 13.0f);
            sAvailableBox.addView(textView);
        }
        updateHint();
    }

    static /* synthetic */ void lambda$render$2(int i, Context context) {
        sCurrent.remove(i);
        sSelectIndex = -1;
        render(context);
    }

    static /* synthetic */ void lambda$render$3(int i, Context context, View view) {
        int i2 = sSelectIndex;
        if (i2 < 0) {
            return;
        }
        if (i2 == i) {
            sSelectIndex = -1;
        } else {
            sCurrent.add(i, sCurrent.remove(i2));
            XLog.i("排序: " + sSelectIndex + " → " + i);
            sSelectIndex = -1;
        }
        updateHint();
        render(context);
    }

    static /* synthetic */ boolean lambda$render$4(int i, Context context, View view) {
        sSelectIndex = i;
        XLog.i("长按选中第 " + i + " 项");
        updateHint();
        render(context);
        return true;
    }

    static /* synthetic */ void lambda$render$5(String str, Context context) {
        sCurrent.add(str);
        sSelectIndex = -1;
        render(context);
    }

    private static void updateHint() {
        TextView textView = sHint;
        if (textView == null) {
            return;
        }
        if (sSelectIndex >= 0) {
            textView.setText("已选中第 " + (sSelectIndex + 1) + " 项，点击另一项即可交换位置");
        } else {
            textView.setText("长按「已添加」中的任意一项可调整顺序");
        }
    }

    private static View row(Context context, String str, String str2, boolean z, final Runnable runnable) {
        LinearLayout linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(0);
        linearLayout.setGravity(16);
        linearLayout.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        GradientDrawable gradientDrawable = new GradientDrawable();
        gradientDrawable.setColor(z ? -13874581 : -14803422);
        gradientDrawable.setCornerRadius(dp(context, 14));
        linearLayout.setBackground(gradientDrawable);
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
        layoutParams.bottomMargin = dp(context, 8);
        linearLayout.setLayoutParams(layoutParams);
        linearLayout.setClickable(true);
        linearLayout.setMinimumHeight(dp(context, 52));
        LinearLayout linearLayout2 = new LinearLayout(context);
        linearLayout2.setOrientation(1);
        linearLayout2.setGravity(16);
        TextView textView = new TextView(context);
        textView.setText(labelOf(context, str));
        textView.setTextSize(2, 15.0f);
        textView.setTextColor(-1);
        textView.setSingleLine(true);
        textView.setEllipsize(TextUtils.TruncateAt.END);
        linearLayout2.addView(textView);
        String purposeOf = purposeOf(context, str);
        if (purposeOf != null && !purposeOf.isEmpty() && !purposeOf.equals(labelOf(context, str))) {
            TextView textView2 = new TextView(context);
            textView2.setText(purposeOf);
            textView2.setTextSize(2, 11.0f);
            textView2.setTextColor(-6643546);
            textView2.setSingleLine(true);
            textView2.setEllipsize(TextUtils.TruncateAt.END);
            textView2.setPadding(0, dp(context, 2), 0, 0);
            linearLayout2.addView(textView2);
        }
        linearLayout.addView(linearLayout2, new LinearLayout.LayoutParams(0, -2, 1.0f));
        TextView textView3 = new TextView(context);
        textView3.setText(str2);
        textView3.setTextSize(2, 18.0f);
        textView3.setTextColor(str2.equals("✕") ? -30080 : -6370305);
        textView3.setPadding(dp(context, 16), dp(context, 4), dp(context, 8), dp(context, 4));
        textView3.setOnClickListener(new View.OnClickListener() { // from class: com.zyb.settingsenhance.qs.QsEditorOverlay$$ExternalSyntheticLambda4
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                runnable.run();
            }
        });
        linearLayout.addView(textView3);
        return linearLayout;
    }

    private static TextView sectionTitle(Context context, String str) {
        TextView textView = new TextView(context);
        textView.setText(str);
        textView.setTextSize(2, 13.0f);
        textView.setTextColor(-6381922);
        textView.setPadding(dp(context, 4), dp(context, 16), 0, dp(context, 8));
        return textView;
    }

    private static List<String> readTiles(Context context) {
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
            XLog.e("读取磁贴失败", th);
        }
        return arrayList;
    }

    /**
     * 本机 SystemUI 里真实存在的内置磁贴 spec 全量。
     *
     * <p>来源：反编译 {@code com.android.systemui.qs.tileimpl.SubtitleArrayMapping}
     * 的静态表（spec → 副标题数组资源），它比资源里的
     * {@code quick_settings_tiles_default} 完整得多 —— 后者在这台机器上只有 11 项
     * （wifi/bt/night/flashlight/screenshot/screenrecord/battery/notification_sound/
     * reading_mode/rotation/aiscreen），而实际实现的 Tile 类有 31 个。
     *
     * <p>结果就是：「可添加」区一个内置磁贴都没有（日志 `内置候选=0`），用户一旦
     * 移除了勿扰、投屏、热点、定位这些，就再也加不回来。这里把全量表并进去，
     * 仍然交给 {@link #filterValid} 用 {@code createTile} + {@code isAvailable}
     * 逐个校验，本机不支持的会被自动剔除，不会出现点不动的死项。
     */
    private static final String[] BUILTIN_SPECS = {
            "wifi", "cell", "internet", "bt", "flashlight", "rotation", "dnd", "dark",
            "airplane", "location", "hotspot", "cast", "alarm", "battery",
            "night", "inversion", "reduce_brightness", "reverse", "work", "controls",
            "wallet", "mictoggle", "cameratoggle", "screenshot", "screenrecord",
            "notification_sound", "reading_mode", "aiscreen",
    };

    private static List<String> availableSpecs(Context context, List<String> list) {
        String string;
        LinkedHashSet linkedHashSet = new LinkedHashSet();
        String[] strArr = {"quick_settings_tiles_default", "quick_settings_tiles_stock", "quick_settings_tiles"};
        for (int i = 0; i < 3; i++) {
            try {
                int identifier = context.getResources().getIdentifier(strArr[i], "string", "com.android.systemui");
                if (identifier != 0 && (string = context.getResources().getString(identifier)) != null && !"default".equals(string)) {
                    for (String str : string.split(",")) {
                        String trim = str.trim();
                        if (!trim.isEmpty()) {
                            linkedHashSet.add(trim);
                        }
                    }
                }
            } catch (Throwable unused) {
            }
        }
        int fromRes = linkedHashSet.size();
        for (String spec : BUILTIN_SPECS) {
            linkedHashSet.add(spec);
        }
        linkedHashSet.removeAll(list);
        Collection filterValid = filterValid(new ArrayList(linkedHashSet));
        if (filterValid == null) {
            filterValid = linkedHashSet;
        }
        ArrayList arrayList = new ArrayList(filterValid);
        arrayList.addAll(loadTileServices(context));
        arrayList.removeAll(list);
        XLog.i("可添加: 资源候选=" + fromRes + " 并全量后=" + linkedHashSet.size()
                + " 校验通过=" + arrayList.size() + "（含第三方）");
        return arrayList;
    }

    private static List<String> filterValid(List<String> list) {
        Object host = QsHook.getHost();
        if (host == null) {
            return null;
        }
        try {
            ArrayList arrayList = new ArrayList();
            for (String str : list) {
                try {
                    Object callMethod = XposedHelpers.callMethod(host, "createTile", new Object[]{str});
                    if (callMethod != null) {
                        boolean z = true;
                        try {
                            Object callMethod2 = XposedHelpers.callMethod(callMethod, "isAvailable", new Object[0]);
                            if (callMethod2 instanceof Boolean) {
                                z = ((Boolean) callMethod2).booleanValue();
                            }
                        } catch (Throwable unused) {
                        }
                        if (z) {
                            arrayList.add(str);
                        }
                    }
                } catch (Throwable unused2) {
                }
            }
            return arrayList;
        } catch (Throwable th) {
            XLog.e("校验磁贴失败", th);
            return null;
        }
    }

    private static List<String> loadTileServices(Context context) {
        ArrayList arrayList = new ArrayList();
        try {
            Iterator<ResolveInfo> it = context.getPackageManager().queryIntentServices(new Intent("android.service.quicksettings.action.QS_TILE"), 0).iterator();
            while (it.hasNext()) {
                ServiceInfo serviceInfo = it.next().serviceInfo;
                if (serviceInfo != null && serviceInfo.packageName != null && serviceInfo.name != null && !"com.android.systemui".equals(serviceInfo.packageName)) {
                    arrayList.add("custom(" + serviceInfo.packageName + "/" + serviceInfo.name + ")");
                }
            }
        } catch (Throwable th) {
            XLog.e("枚举 TileService 失败", th);
        }
        return arrayList;
    }

    private static String purposeOf(Context context, String str) {
        if (str == null || !str.startsWith("custom(")) {
            return "";
        }
        try {
            String substring = str.substring(7, str.length() - 1);
            int indexOf = substring.indexOf(47);
            if (indexOf <= 0) {
                return "";
            }
            CharSequence loadLabel = context.getPackageManager().getServiceInfo(new ComponentName(substring.substring(0, indexOf), substring.substring(indexOf + 1)), 0).loadLabel(context.getPackageManager());
            if (loadLabel == null) {
                return "";
            }
            return loadLabel.toString();
        } catch (Throwable unused) {
            return "";
        }
    }

    /**
     * 常见磁贴 spec → 中文名。
     *
     * <p>这张表是补上反编译时丢掉的原实现：`labelOf` 之前是个
     * `throw new UnsupportedOperationException("Method not decompiled")` 的空壳，
     * 点铅笔进入编辑面板时直接抛异常，把整个 SystemUI 崩掉（真机日志已确认）。
     */
    private static final java.util.HashMap<String, String> LABELS = new java.util.HashMap<>();

    /**
     * 面板上真实的 spec → 名称（每次打开编辑面板时从 QSTileHost 现抓）。
     *
     * <p>静态 {@link #LABELS} 只能覆盖通用磁贴：这台 MTK 的
     * `notification_sound` / `reading_mode` / `aiscreen` / `screenshot` 等
     * 是自己实现的 Tile，名字取自 MtkSystemUI 的资源，静态表里猜的名字
     * （例如「通知栏关闭」「AI 识别」）跟面板上显示的不一致，用户看到的就是
     * 「部分快捷设置名字错误」。直接读 {@code QSTile.getTileLabel()} 最准确。
     */
    private static final java.util.HashMap<String, String> sLiveLabels = new java.util.HashMap<>();

    /** 从 QSTileHost 读当前所有磁贴的真实 label。任何异常都只记日志。 */
    private static void refreshLiveLabels() {
        try {
            Object host = QsHook.getHost();
            if (host == null) {
                XLog.e("没有 QSTileHost，无法读取磁贴名");
                return;
            }
            // 注意：这台机器的 QSTileHost.getTiles() 返回的是 mTiles.values()，
            // 也就是 HashMap 的 Values 视图，**不是 List**。之前写成
            // `instanceof java.util.List` 会永远不成立，整段实时名字读取直接空转，
            // 编辑面板退化成静态表 → 厂商定制磁贴名字全错。这里必须用 Collection。
            Object tiles = host.getClass().getMethod("getTiles").invoke(host);
            if (!(tiles instanceof java.util.Collection)) {
                XLog.e("getTiles 返回类型异常: "
                        + (tiles == null ? "null" : tiles.getClass().getName()));
                return;
            }
            sLiveLabels.clear();
            for (Object tile : (java.util.Collection<?>) tiles) {
                try {
                    Object specObj = tile.getClass().getMethod("getTileSpec").invoke(tile);
                    Object labelObj = tile.getClass().getMethod("getTileLabel").invoke(tile);
                    if (specObj instanceof String && labelObj != null) {
                        String spec = ((String) specObj).trim();
                        String label = labelObj.toString().trim();
                        if (spec.length() > 0 && label.length() > 0) {
                            sLiveLabels.put(spec, label);
                        }
                    }
                } catch (Throwable ignored) {
                    // 个别磁贴不实现 getTileLabel（外部自定义磁贴），跳过即可
                }
            }
            XLog.i("实时磁贴名 " + sLiveLabels.size() + " 个");
        } catch (Throwable th) {
            XLog.e("读取实时磁贴名失败", th);
        }
    }

    static {
        // AOSP / MTK 内置磁贴
        LABELS.put("wifi", "WLAN");
        LABELS.put("cell", "移动数据");
        LABELS.put("bt", "蓝牙");
        LABELS.put("flashlight", "手电筒");
        LABELS.put("rotation", "方向锁定");
        LABELS.put("dnd", "勿扰");
        LABELS.put("airplane", "飞行模式");
        LABELS.put("battery", "电量");
        LABELS.put("cast", "投屏");
        LABELS.put("hotspot", "热点");
        LABELS.put("location", "定位");
        LABELS.put("night", "夜间模式");
        LABELS.put("dark", "深色模式");
        LABELS.put("screenshot", "截屏");
        LABELS.put("screenrecord", "录屏");
        LABELS.put("screenrecord_hide", "录屏");
        LABELS.put("notification_sound", "通知声音");
        LABELS.put("reading_mode", "阅读模式");
        LABELS.put("eye_care", "护眼");
        LABELS.put("dolby", "音效");
        LABELS.put("aiscreen", "AI识屏");
        LABELS.put("nfc", "NFC");
        LABELS.put("headset", "耳机");
        LABELS.put("reverse_charge", "反向充电");
        LABELS.put("powersave", "省电模式");
        LABELS.put("alarm", "闹钟");
        LABELS.put("work", "工作模式");
        LABELS.put("locale", "语言切换");
        LABELS.put("keyboard", "输入法");
        LABELS.put("reduce_brightness", "降低亮度");
        LABELS.put("managed_devices", "设备管理");
        LABELS.put("uwb", "UWB");
        LABELS.put("iris", "虹膜识别");
        LABELS.put("face", "人脸解锁");
        LABELS.put("hotword", "语音唤醒");
        LABELS.put("internet", "互联网");
        // SubtitleArrayMapping 里还有这些 spec，缺名字会退化成英文 prettify
        LABELS.put("saver", "省电模式");
        LABELS.put("inversion", "颜色反转");
        LABELS.put("reverse", "反向充电");
        LABELS.put("controls", "设备控制");
        LABELS.put("wallet", "卡包");
        LABELS.put("mictoggle", "麦克风权限");
        LABELS.put("cameratoggle", "相机权限");
    }

    /**
     * 把磁贴 spec 转成给人看的名字。
     *
     * <p>三级回退：内置表 → `custom(pkg/cls)` 这类外部磁贴取其 TileService 的名称
     * → 最后把 spec 本身美化成可读文字。**任何情况都不抛异常**：
     * 这个方法是画编辑面板时逐行调用的，一抛就会崩掉 SystemUI。
     */
    private static String labelOf(Context context, String spec) {
        if (spec == null) {
            return "";
        }
        String key = spec.trim();
        if (key.isEmpty()) {
            return "";
        }
        // 0) 面板上真实的名字优先（最准确，厂商定制磁贴也覆盖得到）
        String live = sLiveLabels.get(key);
        if (live != null && !live.isEmpty()) {
            return live;
        }
        // 外部磁贴：custom(packageName/ServiceClass)
        if (key.startsWith("custom(") && key.endsWith(")")) {
            String serviceLabel = purposeOf(context, key);
            if (serviceLabel != null && !serviceLabel.isEmpty()) {
                return serviceLabel;
            }
            String body = key.substring(7, key.length() - 1);
            int slash = body.indexOf('/');
            if (slash > 0 && slash + 1 < body.length()) {
                String cls = body.substring(slash + 1);
                int dot = cls.lastIndexOf('.');
                String simple = dot >= 0 && dot + 1 < cls.length() ? cls.substring(dot + 1) : cls;
                return simple.replace("TileService", "").replace("QuickTileService", "");
            }
            return "自定义磁贴";
        }
        String direct = LABELS.get(key);
        if (direct != null) {
            return direct;
        }
        // spec 可能带子参数，如 "wifi:xxx" / "cell:1"
        int colon = key.indexOf(':');
        if (colon > 0) {
            String base = key.substring(0, colon);
            String hit = LABELS.get(base);
            if (hit != null) {
                return hit;
            }
        }
        // 末级回退：下划线/连字符换空格，首字母大写，至少能看懂
        String pretty = key.replace('_', ' ').replace('-', ' ').trim();
        if (pretty.isEmpty()) {
            return key;
        }
        return Character.toUpperCase(pretty.charAt(0)) + pretty.substring(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public static void save(Context context) {
        try {
            ContentResolver contentResolver = context.getContentResolver();
            String join = String.join(",", sCurrent);
            boolean putString = Settings.Secure.putString(contentResolver, KEY, join);
            XLog.i("保存磁贴: " + sCurrent.size() + " 个 → " + putString);
            PageController.setFullTiles(sCurrent);
            if (putString) {
                Toast.makeText(context, "已保存", 0).show();
            } else {
                Toast.makeText(context, "保存失败（缺 WRITE_SECURE_SETTINGS）", 1).show();
            }
            forceReloadHost(join);
        } catch (Throwable th) {
            XLog.e("保存失败", th);
            Toast.makeText(context, "保存失败: " + th.getMessage(), 1).show();
        }
        hide();
    }

    public static void forceReloadHostPublic(String str) {
        forceReloadHost(str);
    }

    private static void forceReloadHost(String str) {
        Method method;
        Object host = QsHook.getHost();
        if (host == null) {
            return;
        }
        try {
            Method[] methods = host.getClass().getMethods();
            int length = methods.length;
            int i = 0;
            while (true) {
                if (i >= length) {
                    method = null;
                    break;
                }
                method = methods[i];
                if ("onTuningChanged".equals(method.getName()) && method.getParameterTypes().length == 2 && method.getParameterTypes()[0] == String.class) {
                    break;
                } else {
                    i++;
                }
            }
            if (method == null) {
                return;
            }
            method.invoke(host, KEY, str);
            XLog.i("已通知 QSTileHost 重载磁贴");
        } catch (Throwable th) {
            XLog.e("通知重载失败", th);
        }
    }

    static void dumpHostTiles(String str) {
        Object host = QsHook.getHost();
        if (host == null) {
            return;
        }
        try {
            Object invoke = host.getClass().getMethod("getTiles", new Class[0]).invoke(host, new Object[0]);
            if (invoke instanceof List) {
                StringBuilder sb = new StringBuilder();
                for (Object obj : (List) invoke) {
                    try {
                        sb.append(obj.getClass().getMethod("getTileSpec", new Class[0]).invoke(obj, new Object[0])).append(" ");
                    } catch (Throwable unused) {
                    }
                }
                XLog.i("QSTileHost 实际磁贴(" + str + "): " + ((Object) sb));
            }
        } catch (Throwable th) {
            XLog.e("读取实际磁贴失败", th);
        }
    }

    private static int dp(Context context, int i) {
        return Math.round(TypedValue.applyDimension(1, i, context.getResources().getDisplayMetrics()));
    }
}
