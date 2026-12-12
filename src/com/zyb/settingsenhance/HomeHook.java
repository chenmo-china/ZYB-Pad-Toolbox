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

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.View;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 把设置主页改成原生单栏列表。
 *
 * <p>厂商的 {@code ZybSettings} 用的是 {@code zyb_settings_main_prefs.xml}：
 * 左边一列固定宽度的分类导航（{@code layout_head_list}，里面是 RecyclerView
 * {@code lv_head}），右边是内容区（{@code main_content}），点导航项只是替换右栏内容。
 * 启动时默认落到的还是 WLAN 页（manifest 里 {@code Settings} 这个 alias 的
 * {@code FRAGMENT_CLASS} 写的是 {@code NetworkProviderSettings}）。
 *
 * <p>这里做三件事：
 * <ol>
 *   <li>把 {@code layout_head_list} 设成 GONE —— 左栏消失，右栏自动占满整宽；</li>
 *   <li>主页内容换成 AOSP 的 {@code TopLevelSettings}（{@code top_level_settings.xml}，
 *       就是原生那一串 WLAN / 已连接的设备 / 应用 / 通知 / 电池…），
 *       点击走 {@code android:fragment} → SubSettingLauncher，是整页跳转，不是右栏替换；</li>
 *   <li>把厂商的搜索栏补回列表顶部（点击走系统搜索），并在「系统」页末尾补一个
 *       「其他」入口，把厂商专有页面（功能设置 / 省电 / 升级 / 壁纸 / 用户手册 / 反馈）
 *       收进去 —— 一级菜单里看不到，得点开「系统」才有。</li>
 * </ol>
 *
 * <p>全部反射调用厂商和 androidx 的类，模块本身不依赖 androidx；
 * 任何一步失败都只打日志，不抛出到设置进程。
 */
public final class HomeHook {

    private static final String PKG = "com.android.settings";
    /** 系统搜索由 Settings Intelligence 提供，动作名照抄 SearchFeatureProviderImpl。 */
    private static final String PKG_SEARCH = "com.android.settings.intelligence";
    private static final String ACTION_SEARCH = "android.settings.APP_SEARCH_SETTINGS";
    private static final String CLS_ZYB = "com.android.settings.ZybSettings";

    /** 当前设备上 ZybSettings 的真实类名（4.0 / 4.0.1 不一样），install 时填。 */
    private static volatile String sZybClass = CLS_ZYB;
    private static final String CLS_TOP = "com.android.settings.homepage.TopLevelSettings";
    private static final String CLS_SYSTEM = "com.android.settings.system.SystemDashboardFragment";
    private static final String FRAG_FUNCTION =
            "com.android.settings.zyb.header.ZybDisplayFunctionFragment";
    private static final String KEY_OTHER = "zyb_other";
    private static final String TITLE_OTHER = "其他";
    /** 给搜索栏打个 tag，避免重复添加（onCreate 可能被多次走到）。 */
    private static final String TAG_SEARCH_BAR = "SettingsEnhance.search_bar";

    private HomeHook() {
    }

    /** 这个类自己有没有声明这个方法（不查父类，Xposed 的 findAndHookMethod 同样只看本类）。 */
    private static boolean hasMethod(Class<?> cls, String name) {
        try {
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if (name.equals(m.getName())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void install(ClassLoader cl) {
        try {
            // 4.0 在 com.android.settings 根包，4.0.1 搬进了 com.android.settings.zyb
            String zybName = SettingsRef.real(cl, CLS_ZYB);
            sZybClass = zybName;
            Class<?> zyb = XposedHelpers.findClass(zybName, cl);
            XposedHelpers.findAndHookMethod(zyb, "onCreate", Bundle.class, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        apply((Activity) param.thisObject);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: native home failed: " + t);
                    }
                }
            });
            // onResume 时 Fragment 的视图已经挂到 main_content 上，这时候插搜索栏最稳。
            // 4.0.1 把 ZybSettings 按 AOSP 14 重写了，没有 onResume（只有 onStart），
            // 所以这里按「哪个在就挂哪个」来，两版都能在页面就绪之后跑。
            String resumeHook = SettingsRef.exists(cl, zybName) && hasMethod(zyb, "onResume")
                    ? "onResume" : "onStart";
            XposedHelpers.findAndHookMethod(zyb, resumeHook, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        // 旋转 / 从二级页返回都会再走一次，单栏双栏在这里重新判一次
                        applySidebarMode(activity);
                        if (!isLauncherEntry(activity)) {
                            return;
                        }
                        // 主页不需要 SwitchBar。开发者选项 / 无线调试把它 show 出来之后，
                        // 返回路径不一定走到 onPause 的 hide，会一直挂在主页顶上
                        // （就是那条「使用"无线调试"」）。这里每帧兜一次底。
                        DevOptionsHook.hideStrayBar(activity);
                        int cid = activity.getResources()
                                .getIdentifier("main_content", "id", PKG);
                        if (cid != 0) {
                            addSearchBar(activity, cid);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: search bar onResume failed: " + t);
                    }
                }
            });
            XposedBridge.log("SettingsEnhance: home hooked via " + resumeHook);
            // 有些 ROM 把旋转声明成 configChanges 自己处理，不重建 Activity，
            // 这时只有 onConfigurationChanged 会来，得在这里补一次判定。
            XposedHelpers.findAndHookMethod(Activity.class, "onConfigurationChanged",
                    android.content.res.Configuration.class, new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            Object activity = param.thisObject;
                            if (!sZybClass.equals(activity.getClass().getName())) {
                                return;
                            }
                            try {
                                applySidebarMode((Activity) activity);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: rotate failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: ZybSettings hook failed: " + t);
        }

        try {
            // 「其他」放在「系统」页里面：点 系统 → 其他 → 作业帮那些入口。
            // 这里钩的是 SystemDashboardFragment 自己声明的 onCreate：
            // XposedHelpers.findAndHookMethod 只认本类声明的方法（走 getDeclaredMethod，
            // 不往父类找），而 onCreatePreferences 声明在 DashboardFragment 上，
            // 直接按 SystemDashboardFragment 找会 NoSuchMethodError（实测）。
            // onCreate 里 super.onCreate 已经把 PreferenceScreen 建好了，此时追加最稳。
            Class<?> system = XposedHelpers.findClass(CLS_SYSTEM, cl);
            XposedHelpers.findAndHookMethod(system, "onCreate", Bundle.class,
                    new SafeHook() {
                        @Override
                        protected void safeAfter(MethodHookParam param) {
                            try {
                                addOtherEntry(param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: add 其他 failed: " + t);
                            }
                        }
                    });
            XposedBridge.log("SettingsEnhance: 系统页 hook 已装");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: SystemDashboardFragment hook failed: " + t);
        }
    }

    // ============================ 主页改造 ============================

    private static void apply(Activity activity) {
        applySidebarMode(activity);
        if (!isLauncherEntry(activity)) {
            // 从快捷方式 / 搜索 / 其他应用直接进某个二级页，不去动它的内容
            android.content.Intent it = activity.getIntent();
            XposedBridge.log("SettingsEnhance: not launcher entry, component="
                    + (it == null || it.getComponent() == null
                            ? "null" : it.getComponent().getClassName())
                    + " action=" + (it == null ? "null" : it.getAction()));
            return;
        }
        if (!nativeHomeEnabled(activity)) {
            // 用户关了「原生主页」：保留厂商的页面，只按单栏/双栏规则处理左栏
            XposedBridge.log("SettingsEnhance: native home off, keep vendor page");
            return;
        }
        switchHomeToNative(activity);
    }

    /**
     * 是不是「点设置图标进来的」那一次启动。
     *
     * <p>注意不能只看 {@code :settings:show_fragment} 有没有值：manifest 里
     * {@code com.android.settings.Settings} 这个 alias 带了
     * {@code FRAGMENT_CLASS=NetworkProviderSettings} 的 meta-data，启动时会被翻译成
     * 这个 extra —— 所以从桌面进来反而一定带着它，默认落在 WLAN 页。
     * 真正的判据是组件名：从桌面进来是 alias {@code com.android.settings.Settings}，
     * 二级页则是 {@code Settings$XxxActivity} 或 {@code SubSettings}。
     */
    private static boolean isLauncherEntry(Activity activity) {
        android.content.Intent intent = activity.getIntent();
        if (intent == null || intent.getComponent() == null) {
            return true;
        }
        String cls = intent.getComponent().getClassName();
        if ("com.android.settings.Settings".equals(cls)) {
            return true;
        }
        // A14 的 manifest 里 com.android.settings.Settings 是个 activity-alias，
        // targetActivity 直接指向 ZybSettings。部分 Launcher 会把 alias 解析掉，
        // 上报的 component 就是 ZybSettings 本身 —— 只认 alias 名的话这里会漏，
        // 主页替换整个不生效，用户看到的还是 alias 上挂的 NetworkProviderSettings
        // （也就是 WLAN 页），表现就是「设置主页只有一个 WiFi」。
        if (cls.endsWith(".ZybSettings")) {
            // 从通知栏齿轮进来是 android.settings.SETTINGS，从桌面图标进来是 MAIN，
            // 两者都是「打开设置主页」的意思，都得认。
            String action = intent.getAction();
            return android.content.Intent.ACTION_MAIN.equals(action)
                    || "android.settings.SETTINGS".equals(action);
        }
        return false;
    }

    /**
     * 单栏 / 双栏。
     *
     * <p>单栏 = 把左栏 {@code layout_head_list} 藏起来（父容器是横向 LinearLayout，
     * 藏掉后右栏自动铺满）。
     *
     * <p>规则：
     * <ul>
     *   <li>主页已经换成原生 {@code TopLevelSettings} → 本来就没有左栏，始终单栏；</li>
     *   <li>竖屏 → 永远单栏（双栏在竖屏下右栏只剩几百 px，没法用）；</li>
     *   <li>横屏 → 看「横屏也用单栏」开关，关掉就恢复厂商原来的双栏。</li>
     * </ul>
     */
    private static void applySidebarMode(Activity activity) {
        int id = activity.getResources().getIdentifier("layout_head_list", "id", PKG);
        if (id == 0) {
            return;
        }
        View sidebar = activity.findViewById(id);
        if (sidebar == null) {
            return;
        }
        int want = singleColumn(activity) ? View.GONE : View.VISIBLE;
        if (sidebar.getVisibility() != want) {
            sidebar.setVisibility(want);
            XposedBridge.log("SettingsEnhance: sidebar -> "
                    + (want == View.GONE ? "GONE" : "VISIBLE"));
        }
    }

    private static boolean singleColumn(Activity activity) {
        if (nativeHomeEnabled(activity)) {
            // 原生主页没有左栏，竖屏横屏都是单栏
            return true;
        }
        boolean landscape = activity.getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        return !landscape || landscapeSingleEnabled(activity);
    }

    private static void switchHomeToNative(Activity activity) {
        int contentId = activity.getResources().getIdentifier("main_content", "id", PKG);
        if (contentId == 0) {
            return;
        }
        try {
            Object fm = XposedHelpers.callMethod(activity, "getSupportFragmentManager");
            Object current = XposedHelpers.callMethod(fm, "findFragmentById", contentId);
            if (current != null && CLS_TOP.equals(current.getClass().getName())) {
                return;
            }
            int titleRes = activity.getResources()
                    .getIdentifier("dashboard_title", "string", PKG);
            switchFragment(activity, CLS_TOP, titleRes, "设置");
            // Fragment 的视图是异步创建的，onCreate 这一刻 list_container 还不存在，
            // 所以要 post 到消息队列里、等布局跑完再插搜索栏（找不到就再等一轮）
            XposedBridge.log("SettingsEnhance: home -> TopLevelSettings");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: switch home failed: " + t);
        }
    }

    /**
     * 把原生的搜索栏（{@code com.android.settings:layout/search_bar}）放回列表顶部。
     *
     * <p>厂商的搜索原本是侧边栏里的第一项，侧边栏一隐藏就跟着没了；这个 ROM 里
     * {@code com.android.settings} 自己没有搜索 Activity，搜索是交给同 ROM 的
     * {@code com.android.settings.intelligence}（Settings Suggestions）做的 ——
     * 它的 {@code .search.SearchActivity} 监听 {@code android.settings.APP_SEARCH_SETTINGS}。
     * 所以这里 inflate 设置自己的搜索栏布局，点击走系统搜索（见 {@link #openSystemSearch}）。
     *
     * <p>做法是把 search_bar 叠在 {@code main_content} 顶部（FrameLayout 后加的在上面），
     * 再给 main_content 加等高的 padding，把列表整体压下去 —— 不去搬动 Fragment 的视图，
     * 避免打乱 FragmentManager 对 view 生命周期的管理。
     */
    private static void scheduleSearchBar(final Activity activity, final int contentId,
            final int attempt) {
        View content = activity.findViewById(contentId);
        if (content == null) {
            XposedBridge.log("SettingsEnhance: search schedule skipped, content=null");
            return;
        }
        XposedBridge.log("SettingsEnhance: search scheduled attempt=" + attempt);
        activity.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                if (activity.isFinishing()) {
                    return;
                }
                boolean added = addSearchBar(activity, contentId);
                if (!added && attempt < 6) {
                    scheduleSearchBar(activity, contentId, attempt + 1);
                }
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        }, 120L);
    }

    private static boolean addSearchBar(Activity activity, int contentId) {
        View content = activity.findViewById(contentId);
        if (!(content instanceof android.view.ViewGroup)) {
            return true;
        }
        final android.view.ViewGroup main = (android.view.ViewGroup) content;
        if (main.findViewWithTag(TAG_SEARCH_BAR) != null) {
            return true;
        }
        // 这个 ROM 的 preference_list_fragment.xml 给列表上方留了 96dp 的标题带
        // （list_container 的 marginTop=96dp，同级的 RelativeLayout 高 96dp，
        // 里面 tv_title 默认 GONE）。主页没有标题，正好把搜索栏放进去，
        // 不用去改 padding、也不用搬 Fragment 的视图。
        int listId = android.R.id.list_container;
        View list = activity.findViewById(listId);
        android.view.ViewGroup host = null;
        if (list != null && list.getParent() instanceof android.view.ViewGroup) {
            android.view.ViewGroup rel = (android.view.ViewGroup) list.getParent();
            for (int i = 0; i < rel.getChildCount(); i++) {
                View child = rel.getChildAt(i);
                if (child == list || !(child instanceof android.view.ViewGroup)) {
                    continue;
                }
                if (child.getLayoutParams() != null && child.getLayoutParams().height > 0) {
                    host = (android.view.ViewGroup) child;
                    break;
                }
            }
        }
        if (host == null) {
            XposedBridge.log("SettingsEnhance: search host not found, listId=" + listId
                    + " listFound=" + (list != null) + " mainChildren=" + main.getChildCount());
            return false;
        }

        int layoutId = activity.getResources().getIdentifier("search_bar", "layout", PKG);
        if (layoutId == 0) {
            return true;
        }
        View bar;
        try {
            bar = android.view.LayoutInflater.from(activity).inflate(layoutId, host, false);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: inflate search bar failed: " + t);
            return true;
        }
        bar.setTag(TAG_SEARCH_BAR);
        int toolbarId = activity.getResources().getIdentifier("search_action_bar", "id", PKG);
        View clickable = toolbarId == 0 ? null : bar.findViewById(toolbarId);
        (clickable != null ? clickable : bar).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSystemSearch((Activity) v.getContext());
            }
        });

        android.widget.RelativeLayout.LayoutParams lp =
                new android.widget.RelativeLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.addRule(android.widget.RelativeLayout.CENTER_IN_PARENT);
        host.addView(bar, lp);
        XposedBridge.log("SettingsEnhance: search bar added");
        return true;
    }

    /**
     * 打开系统搜索（Settings Intelligence 的搜索页）。
     *
     * <p>原生的入口在 {@code SearchMenuController}：构造
     * {@code Intent("android.settings.APP_SEARCH_SETTINGS")} 再
     * {@code startActivityForResult(..., 501)}。但那个 Activity 在清单里是
     * {@code exported="false"}：
     * <ul>
     *   <li>普通 App / shell 直接 start 会被 AMS 拦下来
     *       （{@code not exported from uid 10107}）；</li>
     *   <li>设置自己是 {@code android.uid.system}，进程内 start 确实放行，但搜索页
     *       起在设置的 task 里后会立刻自己 finish（实测：Displayed 后 3 秒消失，
     *       焦点回到设置）—— 这条路不可用。</li>
     * </ul>
     *
     * <p>所以统一走 {@code su -c am start}：root 起 Activity 用的是 shell 身份，
     * 不受 exported 限制，而且是独立 task，跟直接点系统搜索的行为一致。
     * {@code su} 要等守护进程回话，放在子线程，别卡主线程。
     *
     * <p>顺带把透明 / 浅色两个开关用 extra 带过去（{@code ThemeApplier} 认这几个键）：
     * intelligence 进程读不到模块的 ConfigProvider，不捎带的话搜索页会按默认值画，
     * 出现「设置是透明的、搜索页是实心深色」这种割裂。
     */
    private static void openSystemSearch(final Activity activity) {
        final boolean transparent = Config.sysBool(activity, "se_transparent_bg",
                Config.transparent);
        final boolean light = Config.sysBool(activity, "se_light_mode", Config.light);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                String cmd = "am start -a " + ACTION_SEARCH + " -n "
                        + PKG_SEARCH + "/.search.SearchActivity"
                        + " --ez " + ThemeApplier.EXTRA_TRANSPARENT + " " + transparent
                        + " --ez " + ThemeApplier.EXTRA_LIGHT + " " + light;
                boolean ok = false;
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                    int code = p.waitFor();
                    ok = code == 0;
                    XposedBridge.log("SettingsEnhance: root am start search exit=" + code);
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: root search failed: " + t);
                }
                if (!ok) {
                    // root 没授权时的兜底：进程内 start（能不能用看 ROM 给不给 system
                    // uid START_ANY_ACTIVITY），失败也不影响别的功能
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                android.content.Intent intent =
                                        new android.content.Intent(ACTION_SEARCH);
                                intent.setPackage(PKG_SEARCH);
                                intent.addCategory(android.content.Intent.CATEGORY_DEFAULT);
                                activity.startActivity(intent);
                                XposedBridge.log("SettingsEnhance: search via in-process");
                            } catch (Throwable t) {
                                XposedBridge.log("SettingsEnhance: in-process search failed: " + t);
                            }
                        }
                    });
                }
                } catch (Throwable t) {
                    SafeHook.log("runnable failed: " + t);
                }
            }
        }, "SettingsEnhance-search").start();
    }

    /**
     * 调厂商的 {@code switchToFragment(String, Bundle, boolean, int, CharSequence)}。
     *
     * <p>用 {@code XposedHelpers.callMethod} 而不是 {@code Class.getMethod}：厂商这个方法
     * 可能挂在父类上、也可能有重载，直接按签名取会 NoSuchMethodException（实测过）。
     * 失败时把真实签名打进日志，方便下次定位。
     */
    private static void switchFragment(Activity activity, String fragment, int titleRes,
            CharSequence title) {
        try {
            XposedHelpers.callMethod(activity, "switchToFragment", fragment, null, false,
                    titleRes, title);
        } catch (Throwable t) {
            for (Class<?> c = activity.getClass(); c != null && c != Object.class;
                    c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if ("switchToFragment".equals(m.getName())) {
                        XposedBridge.log("SettingsEnhance: real signature " + m);
                    }
                }
            }
            throw new IllegalStateException(t);
        }
    }

    // ============================ 「其他」入口 ============================

    /**
     * 在「系统」页（{@code SystemDashboardFragment}）的 PreferenceScreen 末尾加一行「其他」。
     *
     * <p>用户要求：一级菜单里不要出现作业帮那些入口，必须点开「系统」→「其他」才看得到。
     *
     * <p>这里必须用反射造 androidx 的 Preference：模块编译时没有 androidx 依赖，
     * 运行时设置进程里倒是有（它就是 androidx.preference 的用户），
     * 所以按设置进程的 ClassLoader 去加载类、造实例。
     */
    private static void addOtherEntry(Object fragment) throws Throwable {
        Object screen = XposedHelpers.callMethod(fragment, "getPreferenceScreen");
        if (screen == null) {
            return;
        }
        if (XposedHelpers.callMethod(fragment, "findPreference", KEY_OTHER) != null) {
            return;
        }
        ClassLoader cl = fragment.getClass().getClassLoader();
        Context ctx = (Context) XposedHelpers.callMethod(fragment, "getContext");
        if (ctx == null) {
            return;
        }
        Class<?> prefCls = Class.forName("androidx.preference.Preference", false, cl);
        Object pref = XposedHelpers.newInstance(prefCls, ctx);
        XposedHelpers.callMethod(pref, "setKey", KEY_OTHER);
        XposedHelpers.callMethod(pref, "setTitle", TITLE_OTHER);
        Drawable icon = loadIcon(ctx);
        if (icon != null) {
            XposedHelpers.callMethod(pref, "setIcon", icon);
        }
        Object listener = buildClickListener(cl, ctx);
        if (listener != null) {
            XposedHelpers.callMethod(pref, "setOnPreferenceClickListener", listener);
        }
        XposedHelpers.callMethod(screen, "addPreference", pref);
        XposedBridge.log("SettingsEnhance: 其他 entry added");
    }

    /** 「其他」的图标：优先用厂商功能设置那一套，取不到就退回一个原生图标。 */
    private static Drawable loadIcon(Context ctx) {
        String[] names = {"ic_homepage_function", "ic_homepage_display", "ic_settings_applications"};
        for (String name : names) {
            int id = ctx.getResources().getIdentifier(name, "drawable", PKG);
            if (id != 0) {
                try {
                    return ctx.getDrawable(id);
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * androidx 的 OnPreferenceClickListener 是接口，模块里没有它的 class，
     * 用动态代理实现：点一下就让当前 Activity 把内容切成厂商的「功能设置」页
     * （ExtraPage 已经在那页里追加了省电 / 升级 / 用户手册 / 反馈等入口）。
     */
    private static Object buildClickListener(final ClassLoader cl, final Context ctx) {
        try {
            Class<?> iface = Class.forName(
                    "androidx.preference.Preference$OnPreferenceClickListener", false, cl);
            InvocationHandler handler = new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("onPreferenceClick".equals(name)) {
                        openOther(ctx);
                        return Boolean.TRUE;
                    }
                    if ("equals".equals(name)) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(name)) {
                        return "SettingsEnhance.OnPreferenceClickListener";
                    }
                    return null;
                }
            };
            return Proxy.newProxyInstance(cl, new Class<?>[]{iface}, handler);
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: listener build failed: " + t);
            return null;
        }
    }

    /**
     * 打开「其他」：走 Settings 自己的 {@code SubSettingLauncher}，整页跳转。
     *
     * <p>不能再用厂商的 {@code switchToFragment}：点进「系统」之后页面已经跑在
     * {@code SubSettings} 里，那个方法在那边是私有的，直接调会失败。
     */
    private static void openOther(Context ctx) {
        try {
            ClassLoader cl = ctx.getClassLoader();
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.settings.core.SubSettingLauncher", cl);
            Object launcher = XposedHelpers.newInstance(cls, ctx);
            XposedHelpers.callMethod(launcher, "setDestination", FRAG_FUNCTION);
            XposedHelpers.callMethod(launcher, "setTitleText", TITLE_OTHER);
            XposedHelpers.callMethod(launcher, "setSourceMetricsCategory", 0);
            XposedHelpers.callMethod(launcher, "launch");
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: open 其他 failed: " + t);
        }
    }

    /**
     * 主页要不要换成原生 {@code TopLevelSettings}。
     *
     * <p>关掉不等于「什么都不做」：那只是不换 Fragment，厂商页面还在，
     * 但左栏照样按单栏/双栏规则处理（见 {@link #applySidebarMode}）——
     * 这就是「取消原生设置界面，采用单栏界面」那一档。
     */
    private static boolean nativeHomeEnabled(Context ctx) {
        int v = Config.sysInt(ctx, "se_native_home", -1);
        if (v >= 0) {
            return v == 1;
        }
        Config.refresh(ctx);
        return Config.nativeHome;
    }

    /** 横屏是否也单栏（藏掉厂商左栏）。 */
    private static boolean landscapeSingleEnabled(Context ctx) {
        int v = Config.sysInt(ctx, "se_landscape_single", -1);
        if (v >= 0) {
            return v == 1;
        }
        Config.refresh(ctx);
        return Config.landscapeSingle;
    }
}
