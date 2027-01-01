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

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;

/**
 * 读取模块配置。优先通过模块自带的 ContentProvider 读取（跨进程可靠），
 * 失败时回退到 XSharedPreferences。
 */
public final class Config {

    public static final String MODULE_PKG = "com.zyb.padtoolbox";
    public static final String AUTHORITY = "com.zyb.padtoolbox.config";
    public static final String PREFS = "settings_enhance";

    public static final String KEY_TRANSPARENT = "transparent_bg";
    public static final String KEY_LIGHT = "light_mode";
    public static final String KEY_ACRYLIC = "acrylic";
    /**
     * 强制重染深色背景（默认开）。
     *
     * <p>开：不再只认厂商写死的 {@code #1F2127} / {@code #181A1F} / {@code #2F333C}，
     * 任何「完全不透明且很暗」的背景都按当前主题映射。A14 的设置页换成 Material You
     * 动态取色，卡片颜色跟厂商色对不上，只有开了这个才能跟着透明/浅色走。
     *
     * <p>关：退回只处理厂商页面。第三方页面（WLAN、蓝牙那种 AOSP 页面）会一半透明
     * 一半还是深灰 —— 但如果开了之后某个页面出现不该变透明的元素，就关掉它。
     */
    public static final String KEY_DEEP_RECOLOR = "deep_recolor";
    public static final String KEY_HIDE_MANUAL = "hide_manual";
    public static final String KEY_HIDE_FEEDBACK = "hide_feedback";
    public static final String KEY_EXTRA_PAGE = "extra_page";
    /**
     * 用 root 拉起系统 Settings Suggestions（全屏）。
     * key 从 search_suggestions 改成 search_fullscreen，避免旧版本写进去的值继续生效。
     */
    public static final String KEY_SEARCH_SUGG = "search_fullscreen";

    // ---- 锁屏（SystemUI 进程）----
    /** 隐藏锁屏「上滑打开」等提示文字 */
    public static final String KEY_LOCK_HINT = "lock_hide_hint";
    /** 隐藏锁屏底部快捷图标（相机 / 左按钮 / 钱包 / 家居控制） */
    public static final String KEY_LOCK_SHORTCUT = "lock_hide_shortcut";
    /** 隐藏锁屏状态栏（时间、电池、信号那一行） */
    public static final String KEY_LOCK_STATUSBAR = "lock_hide_statusbar";
    /** 隐藏锁屏通知列表 */
    public static final String KEY_LOCK_NOTIFY = "lock_hide_notify";
    /** 隐藏锁屏运营商文字 */
    public static final String KEY_LOCK_CARRIER = "lock_hide_carrier";
    /** 锁屏布局重排：时钟移到左上角、通知放到时钟右侧、相机移到右下角 */
    public static final String KEY_LOCK_LAYOUT = "lock_relayout";
    /** 通知卡片美化（圆角 + 半透明背景 + 间距） */
    public static final String KEY_LOCK_NOTIFY_STYLE = "lock_notify_style";
    /** 锁屏时钟强制双行堆叠（07 / 31）；默认关 = 系统原本的单行 09:32 */
    public static final String KEY_LOCK_CLOCK_DOUBLE = "lock_clock_double";

    // ---- 下拉快捷设置面板（SystemUI 进程）----
    /** 隐藏分页圆点 */
    public static final String KEY_QS_HIDE_DOTS = "qs_hide_dots";
    /** 分页圆点移到时钟右侧（默认关 = 磁贴下方） */
    public static final String KEY_QS_DOTS_CLOCK = "qs_dots_clock_side";
    /** 允许锁屏状态下点铅笔编辑磁贴（默认关 = 锁屏禁用） */
    public static final String KEY_QS_EDIT_KEYGUARD = "qs_edit_on_keyguard";

    // ---- 竖屏（com.android.settings 进程）----
    /**
     * 设置应用的屏幕方向。这台 ROM 的 AndroidManifest 里 146 个 Activity 全写了
     * {@code android:screenOrientation="landscape"}，等于把设置焊死在横屏，
     * 所以要在运行时用 setRequestedOrientation 覆盖掉。
     *
     * <p>0 = 关闭（不干预，保持 ROM 的横屏）；1 = 智能跟随（跟随自动旋转/用户锁定方向）；
     * 2 = 强制竖屏。
     */
    public static final String KEY_SETTINGS_PORTRAIT = "settings_portrait";

    public static final int PORTRAIT_OFF = 0;
    public static final int PORTRAIT_AUTO = 1;
    public static final int PORTRAIT_FORCE = 2;

    /**
     * 设置主页改成原生单栏列表（取消厂商的「侧边栏 + 右栏」双栏）。
     *
     * <p>厂商的 {@code ZybSettings} 是左侧一列分类导航（{@code layout_head_list}）+
     * 右侧内容区（{@code main_content}），而且启动默认落在 WLAN 页。打开这个开关后：
     * 侧边栏隐藏、右栏占满整宽、主页换成 AOSP 的 {@code TopLevelSettings}，
     * 厂商专有入口收进「其他」。
     */
    public static final String KEY_NATIVE_HOME = "native_home";

    /**
     * 横屏也用单栏（默认开）。
     *
     * <p>「单栏」= 把厂商的左栏 {@code layout_head_list} 藏起来，内容占满整宽。
     * 竖屏时永远单栏（横屏双栏在竖屏下没法看）；横屏时是否单栏由这个开关决定：
     * <ul>
     *   <li>开：横屏也藏左栏，内容铺满；</li>
     *   <li>关：横屏恢复厂商原来的「左栏 + 右栏」双栏。</li>
     * </ul>
     * 主页已经换成原生 {@code TopLevelSettings} 时，那里本来就没有左栏，
     * 这个开关不参与（始终单栏）。
     */
    public static final String KEY_LANDSCAPE_SINGLE = "landscape_single";

    /**
     * 原生多任务（默认开）。
     *
     * <p>作业帮在 {@code TaskView.onClick} 里加了一道应用启动拦截，而且逻辑是反的：
     * {@code startAppIntercept.hasIntercept()} 为真才打开，为假只打一行日志什么都不做，
     * 拦截器为 null 时同样不打开。替换 /system 里的 launcher 后拦截器初始化失败，
     * 结果就是「多任务点应用毫无反应，但分屏能进」。
     * 打开这个开关后直接走原生的 {@code onClickInner()}，不再问拦截器。
     */
    public static final String KEY_NATIVE_RECENTS = "native_recents";

    /**
     * 原生桌面界面（默认开）。
     *
     * <p>作业帮的 home 是 {@code com.zuoyebang.iot.pad.launcher.LauncherActivity}，
     * 它直接继承 AOSP 的 {@code QuickstepLauncher}，桌面主体（Workspace / Hotseat /
     * 抽屉）本来就是原生的，定制只是往 {@code custom_container} 里叠了一层
     * {@code activity_launcher}：顶部标题栏、进度条、负一屏、调试日志。
     * 打开这个开关就把这层叠上去的东西藏掉，只留原生桌面。
     */
    public static final String KEY_NATIVE_LAUNCHER = "native_launcher";

    /**
     * 原生桌面抽屉（默认开）。
     *
     * <p>按住桌面图标拖动时顶部出现的原生「× 移除」/「🗑 卸载」按钮保持原生不变；拖到
     * 「移除」松手时，只把图标从桌面拿掉，应用留在抽屉里、不卸载，删除前的数据库整行会存到
     * 桌面自己的文件目录里。关掉这个开关后，桌面进程回到前台时会把之前移除的图标全部插回
     * 原位置。小组件、文件夹不受这个开关影响。对应 {@link QuickstepDrawerHook}。
     */
    public static final String KEY_NATIVE_DRAWER = "native_drawer";

    /** 桌面允许竖屏（竖屏多任务的前提），默认关。 */
    public static final String KEY_LAUNCHER_PORTRAIT = "launcher_portrait";

    /**
     * 原生桌面抽屉 / 多任务背景透明（默认开）。
     *
     * <p>AOSP Quickstep 12 的抽屉和多任务共用 DragLayer 底下那层 ScrimView，
     * 颜色来自 LauncherState.getWorkspaceScrimColor()（allAppsScrimColor /
     * overviewScrimColor）。打开后把返回值 alpha 清 0，并把 AllAppsContainerView
     * 的 header 保护色一起抹掉，露出壁纸。
     */
    public static final String KEY_SCRIM_TRANSPARENT = "scrim_transparent";

    /**
     * 抽屉 / 多任务背景不透明度（0~100，默认 0 = 完全透明）。
     *
     * <p>0 就是全透明直接露壁纸；100 等于原生实色。中间值是半透明，
     * 由 {@link QuickstepScrimHook} 按 {@code 原alpha * 不透明度 / 100} 重算。
     * 设备没有背景模糊能力，做不了模糊。
     */
    public static final String KEY_SCRIM_OPACITY = "scrim_opacity";

    /**
     * 桌面图标大小百分比（默认 85%）。100 = 原生大小；格子/单元格尺寸跟着原生不变，
     * 所以图标调小后周围间距自然变大。对应 {@link LauncherHook} 的 updateIconSize 调整。
     */
    public static final String KEY_ICON_SCALE = "icon_scale";

    /** 抽屉图标大小百分比（默认 85%），语义同 {@link #KEY_ICON_SCALE}。 */
    public static final String KEY_DRAWER_ICON_SCALE = "drawer_icon_scale";

    /**
     * 抽屉背景显示系统壁纸（默认开）。
     *
     * <p>作业帮把抽屉底色相关逻辑改得只剩窗口底色，透明后看不到系统壁纸；打开后由
     * {@link LauncherHook} 在抽屉下面临时铺一层当前系统壁纸（WallpaperManager），
     * 上面保留可调不透明度的遮罩 / 抽屉列表。
     */
    public static final String KEY_DRAWER_WALLPAPER = "drawer_wallpaper";

    /** 桌面 / 抽屉图标大小可调范围（百分比）。 */
    public static final int ICON_SCALE_MIN = 60;
    public static final int ICON_SCALE_MAX = 120;
    public static final int ICON_SCALE_DEFAULT = 85;

    // ---- 快捷栏（作业帮学习桌面底部那排 Dock：名师课 / 练习 / 金牌备考 …）----
    /** 快捷栏自定义（默认关）：打开后按 {@link #KEY_DOCK_HIDDEN}/{@link #KEY_DOCK_ORDER} 裁剪、排序。 */
    public static final String KEY_DOCK_CUSTOM = "dock_custom";
    /** 隐藏的快捷栏项（逗号分隔的包名）。 */
    public static final String KEY_DOCK_HIDDEN = "dock_hidden";
    /** 快捷栏顺序（完整包名列表，逗号分隔）；空 = 保持原生顺序。 */
    public static final String KEY_DOCK_ORDER = "dock_order";
    /** 快捷栏在「更多应用 / 我的应用」页也始终显示（默认开）。 */
    public static final String KEY_DOCK_ALLAPPS = "dock_allapps";
    /**
     * 额外添加到快捷栏的第三方应用（base64，格式 {@code pkg|label;pkg|label}）。
     * 模块在填充快捷栏时用它们构造 DockElement 追加到原生项目后面。
     */
    public static final String KEY_DOCK_EXTRA = "dock_extra";
    /**
     * 模块导出的当前快捷栏项（base64，格式 {@code pkg|label;pkg|label}），由
     * {@code ConfigProvider} 的 {@code putDockItems} 用 root 写进 Settings.System，
     * 工具箱的「快捷栏自定义」页读它来列项目。不是开关，不参与 prefs。
     */
    public static final String SYS_DOCK_ITEMS = "se_dock_items";
    /** 额外添加的第三方应用项（base64，同 {@link #KEY_DOCK_EXTRA} 的格式）。 */
    public static final String SYS_DOCK_EXTRA = "se_dock_extra";

    /**
     * 大卡高度拉到「两行小卡」那么高，默认关。
     *
     * <p>原生大卡的高度按 {@code mFocusedTaskRatio} 算（横屏约 1079×794），
     * 只和一行小卡差不多高，右边就空出下半屏。开了之后把比例换成
     * {@code 大卡宽 / (小卡高 × 2 + 行间距)}，大卡正好和左边那两行小卡
     * 上下齐平，右边一整列都填满。
     */
    public static final String KEY_BIG_CARD_TALL = "big_card_tall";

    /**
     * 只把大卡宽度改成 3 倍，高度保持原生（不动「齐平」）。
     *
     * <p>和 {@link #KEY_BIG_CARD_TALL} 互不依赖：
     * <ul>
     *   <li>只开这个 → 大卡变宽 3 倍，高度还是原生那一条；</li>
     *   <li>只开「对齐双小卡」→ 宽 3 倍 + 高两行（它自己就包含宽度）；</li>
     *   <li>两个都开 → 结果同「对齐双小卡」。</li>
     * </ul>
     */
    public static final String KEY_BIG_CARD_WIDE = "big_card_wide";

    /**
     * 多任务分屏落位：0 = 左侧/上，1 = 右侧/下（默认右）。
     *
     * <p>对应 {@code SplitConfigurationOptions.SplitPositionOption.mStagePosition}。
     * 看 {@code SplitSelectStateController.setSecondTaskId} 那段三元：
     * {@code mStagePosition == 0} 时初始任务排第一位（左/上），否则排第二位（右/下）。
     */
    public static final String KEY_SPLIT_SIDE = "split_side";

    /** 分屏（实验性）。这套 ROM 的 split-select 状态机是残的，默认关。 */
    public static final String KEY_SPLIT_EXPERIMENT = "split_experiment";

    // ================= 动画加速 =================
    //
    // 三个动画各自独立开关，共用一个倍率。倍率不是「砍时长」，而是按比例缩放：
    // 0.7 = 时长 × 0.7（快 30%），1.0 = 原生，>1 = 放慢（给眼睛看清楚）。
    // 关掉全部三个开关 = 完全不碰原生动画。

    /** 打开应用动画（图标放大、窗口从图标位置展开）。 */
    public static final String KEY_ANIM_LAUNCH = "anim_launch";

    /** 打开多任务动画（桌面 → 概览的缩放 + 卡片归位）。 */
    public static final String KEY_ANIM_RECENTS = "anim_recents";

    /** 分屏动画（进入/退出分屏时两个窗口的移动）。 */
    public static final String KEY_ANIM_SPLIT = "anim_split";

    /** 动画倍率（百分数，100 = 原速）。 */
    public static final String KEY_ANIM_SCALE = "anim_scale";

    /**
     * 多任务空状态（没有任务时）显示原生图标，默认开。
     *
     * <p>开：自绘「原生图标 + 当前没有任务」，图标在上、文字在下、整体居中。
     * 关：完全不接管，交给原生画。
     *
     * <p>注意关掉之后会看到图标和文字一起偏右约 467px —— 那是这套 ROM 自己的 bug：
     * 它给 {@code RecentsView} 塞了 {@code padLeft=1016}，而原生
     * {@code maybeDrawEmptyMessage()} 里拿 {@code (padLeft - padRight) / 2}
     * 当水平偏移直接加进 canvas，{@code (1016 - 81) / 2 = +467}。
     */
    public static final String KEY_EMPTY_ICON = "empty_icon";

    /**
     * 自由窗口模式（默认关）。
     *
     * <p>打开后往 {@code Settings.Global} 写：
     * <pre>
     * enable_freeform_support = 1
     * force_resizable_activities = 1
     * </pre>
     * 系统那边就允许应用以可拖拽、可缩放的浮动窗口启动（多任务里长按图标 →
     * 「自由窗口」，或者从通知长按选「自由窗口」）。
     *
     * <p>写入动作跑在 SystemUI 进程里：模块自己是个普通应用，没有
     * {@code WRITE_SECURE_SETTINGS}，但 SystemUI 有。所以 {@code FreeformHook}
     * 挂在 SystemUI 上，监听这个镜像键的变化再落盘。
     *
     * <p>改完要重启一次 SystemUI 才完全生效 —— {@code ActivityTaskManagerService}
     * 在启动时读一次 {@code force_resizable_activities}。
     */
    public static final String KEY_FREEFORM = "freeform";

    /**
     * LineageOS 对齐窗口（默认开）。
     *
     * <p>打开后多任务走 Launcher3 的网格排版：当前应用一张大卡居中，
     * 后台卡片缩到一半、贴着左边缘竖排一列——就是 LineageOS 19.1 在平板上那个样子。
     * 关掉退回作业帮原本的横向翻页。
     *
     * <p>实现上不动 {@code showAsGrid()}，而是 hook
     * {@code LauncherState.displayOverviewTasksAsGrid(DeviceProfile)}。
     * 那个才是原生总闸：{@code RecentsView} 用它的返回值去
     * {@code setOverviewGridEnabled(...)}，滚动边界、翻页数、卡片缩放的代码
     * 全部读同一个 {@code mOverviewGridEnabled}，所以不会出现
     * 「排版是网格、滚动范围还是轮播」这种前后不一致。
     */
    public static final String KEY_LOS_ALIGN = "los_align_windows";

    /**
     * 要隐藏的桌面功能卡（tab）下标，逗号分隔，例如 {@code "3,4,5"}。
     *
     * <p>作业帮桌面（{@code LauncherActivity}）的主体是一个 ViewPager，adapter 是
     * {@code BaseScrollTabFragment$TabsAdapter}，实测 9 页：
     * <pre>
     * 0  AITeacherSubjectFragment                  AI超级老师
     * 1  HomeworkTutorFragment                     作业辅导
     * 2  ExactLearningFragment                     AI超级精准学
     * 3  SubjectFragment                           数学
     * 4  SchoolSyncAndSpecialPromotionFragment     语文
     * 5  SchoolSyncAndSpecialPromotionFragment     英语
     * 6  ReadFragment                              阅读
     * 7  PrimaryQualityNewFragment                 素养
     * 8  MyAppFragment                             更多 / 全部应用
     * </pre>
     * 顶部 {@code ControlCommonTabLayout} 里有 9 个 {@code TabView} 与之一一对应。
     *
     * <p>隐藏方式：hook adapter 的 {@code getCount()} 减掉隐藏数、
     * {@code getItem(int)} 做下标映射，再把 tab 栏里对应的 TabView 设 GONE。
     * 这样 ViewPager 根本不知道那几页存在，滑动、页码点、tab 高亮都不会错位。
     */
    public static final String KEY_HIDE_TABS = "hide_tabs";

    /**
     * 要隐藏的学科功能卡，逗号分隔，取值见 {@link LauncherHook#CARD_KEYS}：
     * {@code math / english / physics / chemistry / chinese}。
     *
     * <p>这些是「AI超级精准学」页里的卡片，实测 id：
     * <pre>
     * math      bg_math / iv_math_atlas / iv_title / iv_badges / iv_teacher /
     *           tv_math_title / tv_math_desc / btn_math …（一整张大卡，多个 View 拼的）
     * english   container_english
     * physics   container_physics
     * chemistry container_chemistry
     * chinese   container_chinese
     * </pre>
     * 和 tab 那个 {@link #KEY_HIDE_TABS} 是两件事：tab 管顶部那排标题，
     * 这里管页面里的卡片。用户要「去掉功能卡」，指的就是后者。
     */
    public static final String KEY_HIDE_CARDS = "hide_cards";

    /** 自由窗口用自定义尺寸（默认关，用系统默认大小）。 */
    public static final String KEY_FREEFORM_CUSTOM = "freeform_custom";
    /** 自由窗口自定义宽度（屏宽百分比，10~100）。 */
    public static final String KEY_FREEFORM_W = "freeform_w";

    /** 自由窗口自定义高度（屏高百分比，10~100）。 */
    public static final String KEY_FREEFORM_H = "freeform_h";

    /**
     * 小窗置顶：回到桌面时，把刚用过的那个自由窗口重新提到最前。
     *
     * <p>默认关（系统原生表现：按主页键小窗会被桌面盖住）。打开后小窗会自动浮回最上层。
     */
    public static final String KEY_FREEFORM_ONTOP = "freeform_ontop";

    /**
     * 三键导航栏背景始终透明（默认开）。
     *
     * <p>不开的话，有小窗/分屏浮在桌面上时底部会变成纯黑。
     */
    public static final String KEY_NAVBAR_TRANSPARENT = "navbar_transparent";

    /** 「关于」页连点 5 次解锁的软件开发者选项。只存 prefs，不镜像。 */
    public static final String KEY_DEV_UNLOCKED = "dev_unlocked";

    /** 免责声明已签署。只存 prefs，不镜像。 */
    public static final String KEY_DISCLAIMER_OK = "disclaimer_ok";

    public static final int SPLIT_LEFT = 0;

    public static final int SPLIT_RIGHT = 1;

    public static volatile boolean transparent;
    public static volatile boolean light;
    public static volatile boolean acrylic;
    /** 强制重染深色背景，默认开；关掉后只认厂商写死的三个色值。 */
    public static volatile boolean deepRecolor = true;
    /** 隐藏「用户手册」侧边栏 */
    public static volatile boolean hideManual;
    /** 隐藏「问题反馈」侧边栏 */
    public static volatile boolean hideFeedback;
    /** 侧边栏按 AOSP 整理（重排 + 补齐原生入口） */
    public static volatile boolean extraPage = true;
    /** 搜索用系统 Settings Suggestions（root 拉起全屏）；默认关，走内置右侧面板 */
    public static volatile boolean searchSuggestions = false;

    public static volatile boolean lockHideHint;
    public static volatile boolean lockHideShortcut;
    public static volatile boolean lockHideStatusbar;
    public static volatile boolean lockHideNotify;
    public static volatile boolean lockHideCarrier;
    public static volatile boolean lockRelayout;
    public static volatile boolean lockNotifyStyle;
    public static volatile boolean lockClockDouble;

    /** 设置应用屏幕方向，取值见 {@link #PORTRAIT_OFF} 等常量。 */
    public static volatile int settingsPortrait;

    /** 设置主页用原生单栏列表，默认开。 */
    public static volatile boolean nativeHome = true;

    /** 横屏也用单栏（藏掉厂商左栏），默认开。 */
    public static volatile boolean landscapeSingle = true;

    /** 多任务点击走原生逻辑，默认开（等于修掉作业帮那个反了的拦截）。 */
    public static volatile boolean nativeRecents = true;

    /** 桌面藏掉作业帮叠加的标题栏 / 负一屏 / 进度条，默认开。 */
    public static volatile boolean nativeLauncher = true;

    /**
     * 桌面允许竖屏，默认关。
     *
     * <p>作业帮把 {@code LauncherActivity} 焊死在横屏，多任务（Quickstep）就跑在这个
     * Activity 里，所以「竖屏多任务」的前提是桌面本身能竖。开了之后由
     * {@code LauncherHook.hookLauncherOrientation} 把方向请求改成
     * {@code SCREEN_ORIENTATION_USER}，跟着重力走。
     */
    public static volatile boolean launcherPortrait = false;

    /** 大卡高度对齐「两行小卡」，默认关（关掉就是原生的单行高度）。 */
    public static volatile boolean bigCardTall = false;

    /** 只把大卡宽度拉到 3 倍，高度不动。默认关。 */
    public static volatile boolean bigCardWide = false;

    /** 分屏落在右半边（默认），改左就是 SPLIT_LEFT。 */
    public static volatile int splitSide = SPLIT_RIGHT;

    /** 多任务用 LineageOS 的网格对齐排版，默认开。 */
    public static volatile boolean losAlign = true;

    /** 分屏入口（底部「拆分」+ 长按菜单的左右分屏），默认关（ROM 的 split-select 是残的）。 */
    public static volatile boolean splitExperiment = false;

    /** 打开应用动画加速，默认关（保持原生）。 */
    public static volatile boolean animLaunch;

    /** 打开多任务动画加速，默认关。 */
    public static volatile boolean animRecents;

    /** 分屏动画加速，默认关。 */
    public static volatile boolean animSplit;

    /** 动画倍率，百分数。100 = 原速，70 = 快 30%，130 = 慢 30%。 */
    public static volatile int animScale = 100;

    /** 空状态显示原生图标，默认开。 */
    public static volatile boolean emptyIcon = true;

    /** 自由窗口模式，默认关。 */
    public static volatile boolean freeform;

    /** 隐藏的桌面功能卡下标，逗号分隔（见 {@link #KEY_HIDE_TABS}）。 */
    public static volatile String hideTabs = "";

    /** 隐藏的学科功能卡，逗号分隔（见 {@link #KEY_HIDE_CARDS}）。 */
    public static volatile String hideCards = "";

    /** 自由窗口自定义尺寸开关 + 宽高百分比。 */
    public static volatile boolean freeformCustom;

    public static volatile int freeformW = 70;

    public static volatile int freeformH = 70;

    /** 小窗置顶：回桌面后把刚用过的自由窗口重新提到最前。 */
    public static volatile boolean freeformOnTop = false;

    /** 三键导航栏背景始终透明。 */
    public static volatile boolean navbarTransparent = true;

    /** 「关于」页连点 5 次解锁的软件开发者选项。 */
    public static volatile boolean devUnlocked;

    /** 免责声明是否已签署。 */
    public static volatile boolean disclaimerOk;

    private static volatile long lastLoad;

    /**
     * 主题状态由启动 Intent 强制指定时置 true，之后不再去读 provider。
     * 用于搜索页那种跨进程读不到配置的场景——那边每次 refresh 都会把值刷回 false，
     * 光在 onCreate 里覆盖一次不够，下一次布局回调就又被刷掉了。
     */
    public static volatile boolean forced;

    private Config() {
    }

    public static void refresh(Context context) {
        if (forced) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastLoad < 1500L) {
            return;
        }
        lastLoad = now;
        if (readFromProvider(context)) {
            readSystemOverrides(context);
            return;
        }
        readFromXSharedPreferences();
        readSystemOverrides(context);
    }

    /** 忽略节流，强制重新读取（Activity 创建等关键时机用）。 */
    public static void forceRefresh(Context context) {
        lastLoad = 0L;
        refresh(context);
    }


    /**
     * prefs 键 → `Settings.System` 镜像键。
     *
     * <p>这台机器上模块自己的 prefs 落在 `/data/misc/apexdata/.../prefs/com.zyb.padtoolbox/`，
     * 目录不可写（实测 `SharedPreferencesImpl: Couldn't create directory ...`），
     * 开关写进去只在当前进程内存里活着，进程一死就回退成旧文件里的值。
     * 所以每个开关都额外用 root 往系统设置里镜像一份，被 hook 的进程、以及模块 App
     * 自己重启之后都以这一份为准。
     *
     * @return 没有镜像的键返回 null
     */
    public static String sysKeyOf(String prefsKey) {
        if (KEY_TRANSPARENT.equals(prefsKey)) {
            return "se_transparent_bg";
        }
        if (KEY_LIGHT.equals(prefsKey)) {
            return "se_light_mode";
        }
        if (KEY_DEEP_RECOLOR.equals(prefsKey)) {
            return "se_deep_recolor";
        }
        if (KEY_EXTRA_PAGE.equals(prefsKey)) {
            return "se_extra_page";
        }
        if (KEY_HIDE_MANUAL.equals(prefsKey)) {
            return "se_hide_manual";
        }
        if (KEY_HIDE_FEEDBACK.equals(prefsKey)) {
            return "se_hide_feedback";
        }
        if (KEY_LOCK_STATUSBAR.equals(prefsKey)) {
            return "se_lock_statusbar";
        }
        if (KEY_LOCK_NOTIFY.equals(prefsKey)) {
            return "se_lock_notify";
        }
        if (KEY_LOCK_LAYOUT.equals(prefsKey)) {
            return "se_lock_relayout";
        }
        if (KEY_LOCK_NOTIFY_STYLE.equals(prefsKey)) {
            return "se_lock_notify_style";
        }
        if (KEY_LOCK_CLOCK_DOUBLE.equals(prefsKey)) {
            return "se_lock_clock_double";
        }
        if (KEY_QS_HIDE_DOTS.equals(prefsKey)) {
            return "se_qs_hide_dots";
        }
        if (KEY_QS_DOTS_CLOCK.equals(prefsKey)) {
            return "se_qs_dots_clock";
        }
        if (KEY_QS_EDIT_KEYGUARD.equals(prefsKey)) {
            return "se_qs_edit_keyguard";
        }
        if (KEY_SETTINGS_PORTRAIT.equals(prefsKey)) {
            return "se_settings_portrait";
        }
        if (KEY_NATIVE_HOME.equals(prefsKey)) {
            return "se_native_home";
        }
        if (KEY_LANDSCAPE_SINGLE.equals(prefsKey)) {
            return "se_landscape_single";
        }
        if (KEY_NATIVE_RECENTS.equals(prefsKey)) {
            return "se_native_recents";
        }
        if (KEY_NATIVE_LAUNCHER.equals(prefsKey)) {
            return "se_native_launcher";
        }
        if (KEY_NATIVE_DRAWER.equals(prefsKey)) {
            return "se_native_drawer";
        }
        if (KEY_LAUNCHER_PORTRAIT.equals(prefsKey)) {
            return "se_launcher_portrait";
        }
        if (KEY_SCRIM_TRANSPARENT.equals(prefsKey)) {
            return "se_scrim_transparent";
        }
        if (KEY_SCRIM_OPACITY.equals(prefsKey)) {
            return "se_scrim_opacity";
        }
        if (KEY_ICON_SCALE.equals(prefsKey)) {
            return "se_icon_scale";
        }
        if (KEY_DRAWER_ICON_SCALE.equals(prefsKey)) {
            return "se_drawer_icon_scale";
        }
        if (KEY_DRAWER_WALLPAPER.equals(prefsKey)) {
            return "se_drawer_wallpaper";
        }
        if (KEY_DOCK_CUSTOM.equals(prefsKey)) {
            return "se_dock_custom";
        }
        if (KEY_DOCK_HIDDEN.equals(prefsKey)) {
            return "se_dock_hidden";
        }
        if (KEY_DOCK_ORDER.equals(prefsKey)) {
            return "se_dock_order";
        }
        if (KEY_DOCK_ALLAPPS.equals(prefsKey)) {
            return "se_dock_allapps";
        }
        if (KEY_DOCK_EXTRA.equals(prefsKey)) {
            return "se_dock_extra";
        }
        if (KEY_BIG_CARD_TALL.equals(prefsKey)) {
            return "se_big_card_tall";
        }
        if (KEY_BIG_CARD_WIDE.equals(prefsKey)) {
            return "se_big_card_wide";
        }
        if (KEY_SPLIT_SIDE.equals(prefsKey)) {
            return "se_split_side";
        }
        if (KEY_LOS_ALIGN.equals(prefsKey)) {
            return "se_los_align";
        }
        if (KEY_SPLIT_EXPERIMENT.equals(prefsKey)) {
            return "se_split_exp";
        }
        if (KEY_ANIM_LAUNCH.equals(prefsKey)) {
            return "se_anim_launch";
        }
        if (KEY_ANIM_RECENTS.equals(prefsKey)) {
            return "se_anim_recents";
        }
        if (KEY_ANIM_SPLIT.equals(prefsKey)) {
            return "se_anim_split";
        }
        if (KEY_ANIM_SCALE.equals(prefsKey)) {
            return "se_anim_scale";
        }
        if (KEY_EMPTY_ICON.equals(prefsKey)) {
            return "se_empty_icon";
        }
        if (KEY_FREEFORM.equals(prefsKey)) {
            return "se_freeform";
        }
        if (KEY_HIDE_TABS.equals(prefsKey)) {
            return "se_hide_tabs";
        }
        if (KEY_HIDE_CARDS.equals(prefsKey)) {
            return "se_hide_cards";
        }
        if (KEY_FREEFORM_CUSTOM.equals(prefsKey)) {
            return "se_freeform_custom";
        }
        if (KEY_FREEFORM_W.equals(prefsKey)) {
            return "se_freeform_w";
        }
        if (KEY_FREEFORM_H.equals(prefsKey)) {
            return "se_freeform_h";
        }
        if (KEY_FREEFORM_ONTOP.equals(prefsKey)) {
            return "se_freeform_ontop";
        }
        if (KEY_NAVBAR_TRANSPARENT.equals(prefsKey)) {
            return "se_navbar_transparent";
        }
        return null;
    }

    /** 读一个镜像键；没有值时返回 fallback。 */
    public static boolean sysBool(Context context, String sysKey, boolean fallback) {
        try {
            int v = android.provider.Settings.System.getInt(
                    context.getContentResolver(), sysKey, -1);
            if (v >= 0) {
                return v == 1;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /** 读一个整型镜像键；没有值时返回 fallback。 */
    public static int sysInt(Context context, String sysKey, int fallback) {
        try {
            int v = android.provider.Settings.System.getInt(
                    context.getContentResolver(), sysKey, -1);
            if (v >= 0) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /** 读一个字符串镜像键；没有值时返回 fallback。 */
    public static String sysString(Context context, String sysKey, String fallback) {
        try {
            String v = android.provider.Settings.System.getString(
                    context.getContentResolver(), sysKey);
            if (v != null) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /**
     * 用 `Settings.System` 覆盖开关状态。
     *
     * <p>只覆盖「镜像键存在」的项，没写过就退回 prefs 读到的值。
     * 调试时也可以直接用 adb 切：
     *
     * <pre>
     *   adb shell settings put system se_lock_clock_double 1
     * </pre>
     */
    private static void readSystemOverrides(Context context) {
        transparent = sysBool(context, "se_transparent_bg", transparent);
        light = sysBool(context, "se_light_mode", light);
        deepRecolor = sysBool(context, "se_deep_recolor", deepRecolor);
        extraPage = sysBool(context, "se_extra_page", extraPage);
        hideManual = sysBool(context, "se_hide_manual", hideManual);
        hideFeedback = sysBool(context, "se_hide_feedback", hideFeedback);
        lockHideStatusbar = sysBool(context, "se_lock_statusbar", lockHideStatusbar);
        lockHideNotify = sysBool(context, "se_lock_notify", lockHideNotify);
        lockRelayout = sysBool(context, "se_lock_relayout", lockRelayout);
        lockNotifyStyle = sysBool(context, "se_lock_notify_style", lockNotifyStyle);
        lockClockDouble = sysBool(context, "se_lock_clock_double", lockClockDouble);
        settingsPortrait = sysInt(context, "se_settings_portrait", settingsPortrait);
        nativeHome = sysBool(context, "se_native_home", nativeHome);
        landscapeSingle = sysBool(context, "se_landscape_single", landscapeSingle);
        nativeRecents = sysBool(context, "se_native_recents", nativeRecents);
        nativeLauncher = sysBool(context, "se_native_launcher", nativeLauncher);
        launcherPortrait = sysBool(context, "se_launcher_portrait", launcherPortrait);
        bigCardTall = sysBool(context, "se_big_card_tall", bigCardTall);
        bigCardWide = sysBool(context, "se_big_card_wide", bigCardWide);
        splitSide = sysInt(context, "se_split_side", splitSide);
        losAlign = sysBool(context, "se_los_align", losAlign);
        splitExperiment = sysBool(context, "se_split_exp", splitExperiment);
        animLaunch = sysBool(context, "se_anim_launch", animLaunch);
        animRecents = sysBool(context, "se_anim_recents", animRecents);
        animSplit = sysBool(context, "se_anim_split", animSplit);
        animScale = sysInt(context, "se_anim_scale", animScale);
        emptyIcon = sysBool(context, "se_empty_icon", emptyIcon);
        freeform = sysBool(context, "se_freeform", freeform);
        hideTabs = sysString(context, "se_hide_tabs", hideTabs);
        hideCards = sysString(context, "se_hide_cards", hideCards);
        freeformCustom = sysBool(context, "se_freeform_custom", freeformCustom);
        freeformW = sysInt(context, "se_freeform_w", freeformW);
        freeformH = sysInt(context, "se_freeform_h", freeformH);
        freeformOnTop = sysBool(context, "se_freeform_ontop", freeformOnTop);
        navbarTransparent = sysBool(context, "se_navbar_transparent", navbarTransparent);
    }

    private static boolean readFromProvider(Context context) {
        try {
            Bundle b = context.getContentResolver()
                    .call(Uri.parse("content://" + AUTHORITY), "get", null, null);
            if (b == null) {
                XposedBridge.log("SettingsEnhance: config provider returned null");
                return false;
            }
            transparent = b.getBoolean(KEY_TRANSPARENT, false);
            light = b.getBoolean(KEY_LIGHT, false);
            deepRecolor = b.getBoolean(KEY_DEEP_RECOLOR, true);
            hideManual = b.getBoolean(KEY_HIDE_MANUAL, false);
            hideFeedback = b.getBoolean(KEY_HIDE_FEEDBACK, false);
            extraPage = b.getBoolean(KEY_EXTRA_PAGE, true);
            searchSuggestions = b.getBoolean(KEY_SEARCH_SUGG, false);
            lockHideStatusbar = b.getBoolean(KEY_LOCK_STATUSBAR, false);
            lockHideNotify = b.getBoolean(KEY_LOCK_NOTIFY, false);
            lockRelayout = b.getBoolean(KEY_LOCK_LAYOUT, false);
            lockNotifyStyle = b.getBoolean(KEY_LOCK_NOTIFY_STYLE, false);
            lockClockDouble = b.getBoolean(KEY_LOCK_CLOCK_DOUBLE, false);
            settingsPortrait = b.getInt(KEY_SETTINGS_PORTRAIT, PORTRAIT_OFF);
            nativeHome = b.getBoolean(KEY_NATIVE_HOME, true);
            landscapeSingle = b.getBoolean(KEY_LANDSCAPE_SINGLE, true);
            nativeRecents = b.getBoolean(KEY_NATIVE_RECENTS, true);
            nativeLauncher = b.getBoolean(KEY_NATIVE_LAUNCHER, true);
            launcherPortrait = b.getBoolean(KEY_LAUNCHER_PORTRAIT, false);
            bigCardTall = b.getBoolean(KEY_BIG_CARD_TALL, false);
            bigCardWide = b.getBoolean(KEY_BIG_CARD_WIDE, false);
            splitSide = b.getInt(KEY_SPLIT_SIDE, SPLIT_RIGHT);
            losAlign = b.getBoolean(KEY_LOS_ALIGN, true);
            splitExperiment = b.getBoolean(KEY_SPLIT_EXPERIMENT, false);
            animLaunch = b.getBoolean(KEY_ANIM_LAUNCH, false);
            animRecents = b.getBoolean(KEY_ANIM_RECENTS, false);
            animSplit = b.getBoolean(KEY_ANIM_SPLIT, false);
            animScale = b.getInt(KEY_ANIM_SCALE, 100);
            emptyIcon = b.getBoolean(KEY_EMPTY_ICON, true);
            freeform = b.getBoolean(KEY_FREEFORM, false);
            hideTabs = b.getString(KEY_HIDE_TABS, "");
            hideCards = b.getString(KEY_HIDE_CARDS, "");
            freeformCustom = b.getBoolean(KEY_FREEFORM_CUSTOM, false);
            freeformW = b.getInt(KEY_FREEFORM_W, 70);
            freeformH = b.getInt(KEY_FREEFORM_H, 70);
            freeformOnTop = b.getBoolean(KEY_FREEFORM_ONTOP, false);
            navbarTransparent = b.getBoolean(KEY_NAVBAR_TRANSPARENT, true);
            devUnlocked = b.getBoolean(KEY_DEV_UNLOCKED, false);
            disclaimerOk = b.getBoolean(KEY_DISCLAIMER_OK, false);
            clearRetired();
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: config provider failed in "
                    + context.getPackageName() + ": " + t);
            return false;
        }
    }

    private static void readFromXSharedPreferences() {
        try {
            XSharedPreferences p = new XSharedPreferences(MODULE_PKG, PREFS);
            p.reload();
            transparent = p.getBoolean(KEY_TRANSPARENT, false);
            light = p.getBoolean(KEY_LIGHT, false);
            deepRecolor = p.getBoolean(KEY_DEEP_RECOLOR, true);
            hideManual = p.getBoolean(KEY_HIDE_MANUAL, false);
            hideFeedback = p.getBoolean(KEY_HIDE_FEEDBACK, false);
            extraPage = p.getBoolean(KEY_EXTRA_PAGE, true);
            searchSuggestions = p.getBoolean(KEY_SEARCH_SUGG, false);
            lockHideStatusbar = p.getBoolean(KEY_LOCK_STATUSBAR, false);
            lockHideNotify = p.getBoolean(KEY_LOCK_NOTIFY, false);
            lockRelayout = p.getBoolean(KEY_LOCK_LAYOUT, false);
            lockNotifyStyle = p.getBoolean(KEY_LOCK_NOTIFY_STYLE, false);
            lockClockDouble = p.getBoolean(KEY_LOCK_CLOCK_DOUBLE, false);
            settingsPortrait = p.getInt(KEY_SETTINGS_PORTRAIT, PORTRAIT_OFF);
            nativeHome = p.getBoolean(KEY_NATIVE_HOME, true);
            landscapeSingle = p.getBoolean(KEY_LANDSCAPE_SINGLE, true);
            nativeRecents = p.getBoolean(KEY_NATIVE_RECENTS, true);
            nativeLauncher = p.getBoolean(KEY_NATIVE_LAUNCHER, true);
            launcherPortrait = p.getBoolean(KEY_LAUNCHER_PORTRAIT, false);
            bigCardTall = p.getBoolean(KEY_BIG_CARD_TALL, false);
            bigCardWide = p.getBoolean(KEY_BIG_CARD_WIDE, false);
            splitSide = p.getInt(KEY_SPLIT_SIDE, SPLIT_RIGHT);
            losAlign = p.getBoolean(KEY_LOS_ALIGN, true);
            splitExperiment = p.getBoolean(KEY_SPLIT_EXPERIMENT, false);
            animLaunch = p.getBoolean(KEY_ANIM_LAUNCH, false);
            animRecents = p.getBoolean(KEY_ANIM_RECENTS, false);
            animSplit = p.getBoolean(KEY_ANIM_SPLIT, false);
            animScale = p.getInt(KEY_ANIM_SCALE, 100);
            emptyIcon = p.getBoolean(KEY_EMPTY_ICON, true);
            freeform = p.getBoolean(KEY_FREEFORM, false);
            hideTabs = p.getString(KEY_HIDE_TABS, "");
            hideCards = p.getString(KEY_HIDE_CARDS, "");
            freeformCustom = p.getBoolean(KEY_FREEFORM_CUSTOM, false);
            freeformW = p.getInt(KEY_FREEFORM_W, 70);
            freeformH = p.getInt(KEY_FREEFORM_H, 70);
            freeformOnTop = p.getBoolean(KEY_FREEFORM_ONTOP, false);
            navbarTransparent = p.getBoolean(KEY_NAVBAR_TRANSPARENT, true);
            devUnlocked = p.getBoolean(KEY_DEV_UNLOCKED, false);
            disclaimerOk = p.getBoolean(KEY_DISCLAIMER_OK, false);
            clearRetired();
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: read config failed: " + t);
        }
    }

    /**
     * 已下线的开关强制置 false。
     *
     * <p>「亚克力模糊」「隐藏上滑提示」「隐藏底部快捷图标」「隐藏运营商文字」四项
     * 已经从界面删除，但钩子代码仍然引用这四个字段。这里不再从配置里读它们的值，
     * 一律写死 false —— 免得旧版本点开过的用户在界面上找不到开关，效果却一直挂着。
     */
    private static void clearRetired() {
        acrylic = false;
        lockHideHint = false;
        lockHideShortcut = false;
        lockHideCarrier = false;
    }
}
