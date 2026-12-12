# 玩机工具箱 Pro（ZYB-Pad-Toolbox）

作业帮学习机（ZPD1201 / Android 12）的 LSPosed / Xposed 增强模块。

> 包名 `com.zyb.padtoolbox`，桌面图标名「玩机工具箱 Pro」，仓库名 `ZYB-Pad-Toolbox`
> —— 三者指的是同一个东西。
>
> 早期版本的包名是 `com.zyb.settingsenhance`，两者是**互相独立的 App**，
> 升级到新包名需要：卸载旧版 → 安装新版 → 在 LSPosed 里重新启用模块并重新勾选作用域
> → 重新配置开关（旧版的设置不会迁移）。

模块最初只改 `com.android.settings`（设置 4.0），后来扩展到桌面多任务、快捷设置面板，
所以名字里的「设置」已经不够用了。

**只改 UI**：所有改动都是重排/替换侧边栏条目、换原生页面与图标、改配色、调多任务布局，
不新增也不删除系统能力。

逐版本的改动记录见 [CHANGELOG.md](CHANGELOG.md)。

## 功能

| 功能 | 实现方式 |
| --- | --- |
| 主页换成原生单栏列表 | 左栏 `layout_head_list` 设 `GONE`，右栏 `main_content` 换成 AOSP `TopLevelSettings`（见下「原生主页」） |
| 顶部「搜索设置」栏 | 往 `preference_list_fragment.xml` 的 96dp 标题带里 inflate 系统自己的 `layout/search_bar`；点击用 root 拉起系统搜索（见下「搜索」） |
| 竖屏三档 | `PortraitHook` 覆盖 `Activity.onCreate` 里的 `setRequestedOrientation`，关闭 / 智能跟随 / 强制竖屏 |
| 横屏也用单栏 | 开关 `landscape_single`：横屏时是否也藏掉厂商左栏，关掉恢复「左栏 + 右栏」双栏 |
| 「其他」入口收进「系统」页 | 一级菜单不再出现作业帮入口；`SystemDashboardFragment.onCreate` 末尾追加一行「其他」，点击走 `SubSettingLauncher` |
| 侧边栏按 AOSP 整理 | 一级菜单只留 AOSP 顶层项并按其顺序排列；厂商专有页面与「系统」二级项收进「其他」二级菜单 |
| 补齐 AOSP 有、作业帮没有的入口 | 通知 / 电池 / 存储 / 隐私 / 位置信息 / 账号 / 无障碍 / 系统（一级），语言和输入法 / 时间 / 系统导航 / 用户 / 特殊应用权限 / 开发者选项（其他） |
| 「锁屏密码」→「安全」并换成原生 | `fragmentName` 改为 `security.SecuritySettings`，标题用 `security_settings_title` |
| 「关于设备」换成原生 | 改为 `deviceinfo.aboutphone.MyDeviceInfoFragment`，并修复头像（见下） |
| 「应用与存储」换成原生 | 原来是 `ManageApplications`（需要 args，从侧边栏进是空页），改为 `applications.AppDashboardFragment`，标题改为「应用」 |
| 全部图标换原生 | 按 Fragment 名映射到原生 `ic_settings_*`；蓝牙因为包里没有 `ic_settings_bluetooth`，用模块自带的原生 Material 蓝牙矢量图 |
| 可隐藏「用户手册」「问题反馈」 | 模块开关，开启后「其他」里不再出现这两项 |
| 取消「开发者选项」侧边栏 | 不再出现在侧边栏（`DevOptionsHook` 的放行逻辑保留，页面可从搜索进入） |
| 透明背景 / 浅色模式 | 全部在模块 App 里开关，Hook 端读取后实时套用到设置界面 |

### 原生主页（单栏）

`ZybSettings` 的布局是横向 `LinearLayout`：左 `layout_head_list`（固定宽度，内含 RecyclerView `lv_head`）
+ 右 `main_content`（FrameLayout）。启动时 manifest 里 alias `com.android.settings.Settings` 的
`FRAGMENT_CLASS` meta-data 被翻译成 `:settings:show_fragment`，所以默认落在 `NetworkProviderSettings`（WLAN 页）。

`HomeHook` 做三件事：

1. `layout_head_list` 设 `GONE`，右栏自动铺满；
2. 用厂商的 `switchToFragment(String, Bundle, boolean, int, CharSequence)` 把 `main_content` 换成
   `com.android.settings.homepage.TopLevelSettings`；
3. 在 `onResume` 里补搜索栏（此时 Fragment 视图已经挂上去了）。

> **判据别用 `:settings:show_fragment`**：从桌面进来反而一定带着它（alias 的 meta-data 翻译来的），
> 恒真的判据会导致「每次都当成二级页」。正确判据是组件名 `com.android.settings.Settings`。
> 同理，`adb shell am start -a android.settings.SETTINGS` 会直接落到 `.ZybSettings`，
> 自己验证时要用 `am start -n com.android.settings/.Settings`。

### 搜索：调用系统搜索（root）

设置自己没有搜索 Activity，搜索 UI 在同 ROM 的 `com.android.settings.intelligence`
（Settings Suggestions）的 `.search.SearchActivity`，监听 `android.settings.APP_SEARCH_SETTINGS`
（见 `SearchFeatureProviderImpl.buildSearchIntent`）。

这个 Activity 在清单里 `exported="false"`：

| 调用方 | 结果 |
| --- | --- |
| shell / 普通 App | `SecurityException: not exported from uid 10107` |
| 设置进程（system uid） | 放行，但页面起来约 3 秒后自己 `finish`，焦点回设置 |
| root（`su -c am start`） | 正常，独立 task，页面稳定驻留 |

所以走 root。`su` 要等守护进程回话，放在子线程里，主线程只负责挂点击。

另外 `SearchActivity` 清单里也是 `landscape`，`HookEntry` 的 `com.android.settings.intelligence`
分支里补了 `PortraitHook`，搜索页跟着设置的竖屏档位一起转。

### 「其他」为什么加不上

`XposedHelpers.findAndHookMethod` 内部走 `getDeclaredMethod`，**不往父类找**。
`SystemDashboardFragment` 没有声明 `onCreatePreferences`（声明在 `DashboardFragment` 上），
按子类去钩直接 `NoSuchMethodError`。改钩子类自己声明的 `onCreate(Bundle)` 就好——
`super.onCreate` 已经把 `PreferenceScreen` 建好了。

### 侧边栏结构（一级菜单 / 二级菜单）

**一级菜单**只放 AOSP 顶层菜单（`res/xml/top_level_settings.xml`）里有的项，顺序照抄 `android:order`：

```
搜索
WLAN            网络和互联网
蓝牙            已连接的设备
应用            应用
通知            通知
电池            电池
存储            存储
声音            声音
显示与亮度      显示
壁纸            壁纸
安全            安全
隐私            隐私
位置信息        位置信息
账号            密码和账号
其他            二级菜单（见下）
无障碍          无障碍
系统            系统
关于本机        关于手机
```

**「其他」二级菜单**（复用厂商的「功能设置」页，标题改成「其他」，原有卡片保留）：

```
时间与日期      系统 > 日期和时间
系统导航        系统 > 手势
特殊应用权限    应用 > 特殊应用权限
省电设置        电池 > 省电模式（厂商页）
系统升级        系统 > 系统更新（厂商页）
用户手册        厂商页（Activity，走厂商自己的启动逻辑）
问题反馈        厂商页
```

「用户手册」「问题反馈」可以在模块里隐藏。

### 关于电池 / 存储 / 位置信息闪退

`DashboardFragment.onAttach()` 里会把 `createPreferenceControllers()` 的返回值和 xml 里
`settings:controller` 声明的 controller 都塞进 `mControllers`，但**只把前者注册进
`mPreferenceControllers`（Map）**——遍历 `mControllers` 逐个注册的那段，厂商裁剪时删掉了。

于是 `PowerUsageSummary.onAttach()` 里的 `use(BatteryHeaderPreferenceController.class)`、
`StorageDashboardFragment.onAttach()` 里的 3 个 `use(...)`、`LocationSettings.onAttach()`
里的 5 个 `use(...)` 全部返回 `null`，紧接着 `.setActivity(...)` 就是 NPE。

`CompatHook` 在父类 `onAttach()` 的 after 里把 `mControllers` 补齐进 Map（此时子类的
`use(...)` 还没执行，正好赶在前面）。

另外 `LocationSettings.onActivityCreated()` 里还有一句 `mExt.customizeAGPRS(...)`，
`mExt` 这个 static 字段的初始化同样被裁掉了，`CompatHook` 用一个返回默认值的动态代理顶上。

### 位置信息闪退的真正原因：ClassCastException（不是 NPE）

补齐 controller 表之后位置信息仍然崩，翻字节码才看清 `LocationSettings.onActivityCreated()`：

```
0003: invoke-virtual {v3}, Fragment.getActivity()          // 拿到宿主 Activity
0007: check-cast v4, Lcom/android/settings/SettingsActivity;   // ← 这里必炸
0009: invoke-virtual {v4}, SettingsActivity.getSwitchBar()
0017: MainSwitchBar.setTitle(...)
001a: MainSwitchBar.show()
```

`ZybSettings` 继承的是 `SettingsBaseActivity`，**不是** `SettingsActivity`，所以
`(SettingsActivity) getActivity()` 直接 `ClassCastException`。这种页面补字段、补代理都没用，
只能让它跑在真正的 `SettingsActivity` 里——也就是从桌面小组件点进去的那条路径
（用户反馈「小组件打开就不会闪退」，正好印证）。

处理方式分两种，取决于那处强转「拿来干什么」：

**（一）只是顺手拿个东西 → 就地吞掉异常，页面继续内嵌**

无障碍服务详情页属于这种。AOSP 12 的 `ToggleFeaturePreferenceFragment.onViewCreated`
全文只有四句：

```java
super.onViewCreated(view, savedInstanceState);                        // 必须有：RecyclerView / Preference 在这里初始化
final SettingsActivity activity = (SettingsActivity) getActivity();   // ← 崩在这
final SettingsMainSwitchBar switchBar = activity.getSwitchBar();
switchBar.hide();
updatePreferenceOrder();
```

它强转成 `SettingsActivity` 的唯一目的，就是拿 Activity 级开关栏再 `hide()` 掉
（Fragment 自己已经有一个开关，不想重复显示）。而 `ZybSettings` 右栏压根没有那条开关栏，
这一步对它完全多余。

所以 `SidebarHook.hookToggleFeature` 的做法是：宿主不是 `SettingsActivity` 时，

1. `param.setResult(null)` 拦掉框架对原方法的调用；
2. 自己用 `XposedBridge.invokeOriginalMethod` 跑一遍原方法（绕过本钩子，不会递归），
   让 `super.onViewCreated` 正常执行；
3. 它撞到那次强转抛 `ClassCastException` 时把异常吞掉；
4. 补上后面唯一有意义的 `updatePreferenceOrder()`。

**踩过的坑**：一开始是直接 `setResult(null)` 整段跳过，结果右栏一片空白——
因为 `super.onViewCreated` 也一起没了，RecyclerView 根本没初始化。所以必须「跑一遍再吞异常」。

**（二）后面还要用一大堆东西 → 只能独立启动**

`LocationSettings` 属于这种，它在强转之后接着调了一串 `SettingsActivity` 的方法，
没法只吞一个异常了事。这类页面列在 `SidebarHook.STANDALONE` 里，点它们时不再
`switchToFragment` 塞进右栏，改用三级兜底独立启动：

1. `startActivity(SettingsActivity + :settings:show_fragment)` —— **必须排第一**；
2. `com.android.settings.core.SubSettingLauncher` —— 只能当备胎（见下）；
3. `su -c am start -n com.android.settings/.SettingsActivity --es ':settings:show_fragment' <frag>`。

> **为什么 SubSettingLauncher 不能当首选**：用 `ZybSettings` 当 context 调它的 `launch()`
> 时，它**不会**另起一个 `SettingsActivity`，而是把 Fragment 就地塞进 `ZybSettings` 的右栏。
> 这正是无障碍详情页最初崩溃时的宿主（`Unable to pause activity {com.android.settings/com.android.settings.Settings}`
> + `ZybSettings cannot be cast to SettingsActivity`）。拿它当首选等于什么都没做。

### 位置信息：已移除

厂商原始侧边栏只有 16 项，**没有位置信息**：

```
NetworkProviderSettings / ConnectedDeviceDashboard / DisplaySettings / WallpaperHomeFragment
SoundSettings / DateTimeSettings / MainNumericFragment / SystemNavigationGestureSettings
ZybDisplayFunctionFragment / ZybPowerSaveModeFragment / GestureSettings / ManageApplications
ZybMyDeviceInfoFragment / MainOTAFragment / ZybWebViewActivity / FeedbackHomeFragment
```

「位置信息」原本是按 AOSP `top_level_settings.xml` 补进去的，但 `LocationSettings` 硬性要求
宿主是 `SettingsActivity`（`(SettingsActivity) getActivity()`），厂商的单 Activity 架构本来就
装不下它；学习机这类设备通常也没有 GPS/网络定位模块。**所以直接从 `ORDER` 里删掉了**，
不再出现在侧边栏。（`STANDALONE` 里那条 `LocationSettings` 保留着，将来想加回来改一行即可。）

### 关于「一处白一处黑」

作业帮的页面背景不是一个 `windowBackground` 就能解决的：每个 Fragment 的布局自己写死了
`@color/zyb_settings_content_color_bg`(#1F2127) / `zyb_settings_header_color_bg`(#181A1F) /
`ic_zyb_header_selected_item`(#2F333C)，窗口主题的 `windowBackground` 还是 `@drawable/launcher_screen`。

所以 `ThemeApplier` 做的是「整棵 View 树按颜色映射」：

1. `Activity.onCreate` **之前**把窗口格式设成 `TRANSLUCENT`、`windowBackground` 设成透明；
2. `onCreate` / `onResume` / `onWindowFocusChanged` / 全局布局回调里各跑一遍
   `recolorTree()`，把上面三个写死的深色（`ColorDrawable` 和 `GradientDrawable` 都认）
   映射到目标色——透明模式→透明，浅色模式→浅色，亚克力→半透明；
3. 浅色模式同时把白色文字翻成深色（半透明的副标题翻成灰色），矢量图标和箭头做反色；
4. 每次改动前都比较当前值，值没变就不动，避免布局回调里反复 invalidate 造成死循环。

### 透明背景：为什么一开始是纯黑

透明模式曾经的表现是「设置里一片纯黑，只有多任务里的缩略图是透明的」。根因是**只做了一半**：

| 要做的事 | 用的东西 | 少了会怎样 |
| --- | --- | --- |
| 让窗口 surface 带 alpha 通道 | `window.setFormat(PixelFormat.TRANSLUCENT)` | 窗口不透明，多任务里也是黑的 |
| 让系统在窗口**后面铺壁纸** | `FLAG_SHOW_WALLPAPER` | surface 是半透明的，但后面什么都没有 → 透出纯黑 |

`dumpsys window` 里能直接看出来：`fmt=TRANSLUCENT` 有，`fl=` 里却没有 `SHOW_WALLPAPER`。
补上这个 flag 之后壁纸才真正透出来。

### 透明模式下「有时候会闪」

WiFi 页每次扫描结果更新都会重新 inflate / 重绑列表项，新视图带着布局里写死的 `#1F2127`
回来，要等下一次 `onGlobalLayout`（还被限流 200ms）才被改回透明——中间那一帧就是闪烁。

修法不是在布局回调里调参数，而是把映射挪到**背景被设置的那一刻**：
hook `View.setBackground(Drawable)`，只要新设置的背景正好是厂商那三个写死的深色，
立刻对这一个视图跑一遍映射。判色严格（只认三个色值），开销只有一次 `instanceof`。

实测验证：WiFi 页连续抓 16 帧，统计右栏深色像素占比，全部 `0.0%`（修之前会出现突增）。

### 搜索页（Settings Suggestions）

搜索不是设置 App 自己的页面——`com.android.settings` 里只有一个 trampoline 和一个
indexables provider，真正的 UI 在独立 App `com.android.settings.intelligence`
（`/search.SearchActivity`）。这带来两个后果：

1. **不能内嵌。** 之前用 `VirtualDisplay` 把它塞进右栏，那个 surface 里画的是别人的窗口，
   背景由对方 App 自己决定，模块改不动，永远是深色一块。
2. **要单独加作用域。** LSPosed 按包名分配作用域，模块默认只勾了「设置」，
   进不了 intelligence 的进程。

所以现在的做法是：点「搜索」**全屏**拉起 `SearchActivity`（`launchFullscreen`），
并在 `HookEntry` 里给 `com.android.settings.intelligence` 单独装 `ThemeApplier`
（侧边栏 / 无障碍那些钩子跟它无关，不装）。

**需要在 LSPosed 里手动勾选**：模块 → 作用域 → 勾上「Settings Suggestions」，
然后强行停止该应用（或重启）。`res/values/strings.xml` 的 `xposed_scope` 已经把它
列进推荐作用域，所以列表里能直接看到。

**踩过的坑：勾了作用域还是不透明。** 日志显示钩子确实进去了：

```
theme loaded in com.android.settings.intelligence
prep com.android.settings.intelligence.search.SearchActivity transparent=false acrylic=false light=false
```

`isSettingsActivity` 匹配上了，但 **`Config.transparent` 在那个进程里读成了 false**——
跨进程读模块配置（ContentProvider / XSharedPreferences）在 intelligence 里不可靠。

修法：不跨进程读了。拉起搜索页的是设置进程，那边配置是准的，**由它把主题状态
写进 Intent 带过去**（`--ez SettingsEnhance.transparent true`），搜索页进程直接
从 `getIntent()` 里取。

这里有个细节：只在 `onCreate` 覆盖一次不够——`apply()` 在 `onResume` 和每次布局回调里
都会调 `Config.refresh()`，1.5 秒节流一过就把值刷回 false，页面又变回深色。
所以加了 `Config.forced`：一旦主题状态来自 Intent，后续 `refresh()` 直接跳过。

另外 `mapColor` 补了一条通用规则：透明模式下，任何**完全不透明且很暗**
（alpha==255 且亮度 < 0.25）的背景一律抹成透明。前面三条精确匹配只认厂商那三个色值，
接不住 intelligence 自己那套深色主题。

### 侧边栏图标尺寸

侧边栏图标槽位是 36dp 的 `FIT_CENTER` ImageView（`dimen/zyb_header_item_icon_size`），
所以最终视觉大小只取决于**路径在 24 viewport 里占多少**，跟 `android:width/height` 无关。

实测设备（2176×1600 / density 240，槽位 54px）上厂商那批图标渲染出来是：

```
ic_apps 20×22   通知 19×22   电池 16×23   安全 20×23   壁纸 22×22   隐私 22×22   帐号 22×23
```

即**最大边只有 22px 左右，折合 24 viewport 里约 10 个单位**——比想象的小得多。
（一开始按「占满 16/24」推算，结果五个图标全是 36px，比旁边的整整大一圈。）

五个自带图标用 `<group android:scaleX/scaleY>` 等比缩到同一水平：

| 图标 | 原内容跨度 | 缩放 | 渲染结果 |
| --- | --- | --- | --- |
| `ic_wifi` | 1~23（22） | ×0.44 | 22×16 |
| `ic_bt` | 2~22（20） | ×0.49 | 14×22 |
| `ic_storage` | 2~22（20） | ×0.49 | 22×18 |
| `ic_sound` | 3~21（18） | ×0.54 | 22×20 |
| `ic_other` | 3~21（18） | ×0.54 | 22×22 |

要再微调就只改这五个 `<group>` 里的系数。

### 关于本机头像

`MyDeviceInfoFragment.initHeader()` 里只要 `getArguments()` 为 `null` 就直接 `return`，
而侧边栏跳转传的 bundle 恰好是 `null`，于是整个头部（头像 + 用户名）都是空的。
`AboutHook` 在 `initHeader` 之后补上：头像为空就塞 `ic_account_circle_24dp`，标题为空就填当前用户名。

### 无障碍里点应用闪退

崩溃点在 `ToggleAccessibilityServicePreferenceFragment.onProcessArguments()`：

```
004d: mComponentName = args.getParcelable("component_name")
007a: getAccessibilityServiceInfo()          // 查不到就返回 null
007e: AccessibilityServiceInfo.getResolveInfo()   // ← NPE
0086: ResolveInfo.loadLabel(pm) -> mPackageName
```

`getAccessibilityServiceInfo()` 是在 `AccessibilityManager.getInstalledAccessibilityServiceList()`
里按包名+类名找的，找不到（服务被卸载、自身崩溃、被停用）就返回 null；AOSP 原版这里有空值保护
（Log + finish），厂商裁剪时删掉了。

**踩过的坑**：一开始用 `setResult(null)` 跳过整个 `onProcessArguments`，结果 `mPackageName` /
`mSettingsTitle` / `mImageUri` 全是 null，页面看着开了，`onResume()` 里
`updateSwitchBarToggleSwitch()` 再查一次又 NPE——只是把崩溃点挪了个位置。

**现在的做法**：hook `getAccessibilityServiceInfo()`，查不到时用 PackageManager 现造一个
带 `ResolveInfo` 的 `AccessibilityServiceInfo` 顶上：

```java
ServiceInfo si = pm.getServiceInfo(component, 0);
ResolveInfo ri = new ResolveInfo();
ri.serviceInfo = si;                       // loadLabel 需要 applicationInfo，getServiceInfo 带
AccessibilityServiceInfo info = new AccessibilityServiceInfo();
info.setResolveInfo(ri);                   // @TestApi，反射调用
```

这样原方法能完整跑完，页面正常显示，开关也能用。实在造不出来（服务真被卸载了）才交给
进程级兜底。

**但修完 `onProcessArguments` 还没结束。** 从侧边栏（右栏内嵌）点进任意服务，
还会在下一层再崩一次：

```
RuntimeException: Unable to pause activity {com.android.settings/com.android.settings.Settings}
  Caused by: ClassCastException:
    com.android.settings.ZybSettings cannot be cast to com.android.settings.SettingsActivity
    at ToggleFeaturePreferenceFragment.onViewCreated(ToggleFeaturePreferenceFragment.java:187)
    at VolumeShortcutToggleAccessibilityServicePreferenceFragment.onViewCreated(:40)
```

这是宿主类型问题，跟 `onProcessArguments` 无关，解决办法见上面
「位置信息闪退的真正原因：ClassCastException」的（一）——吞掉那次强转，页面继续内嵌，
**侧边栏全程都在**。

### 指纹 / 面容入口：这台机器根本没有硬件

从「爱玩机」用快捷方式强开 `Settings$FingerprintSettingsActivity` / `Settings$FaceSettingsActivity`
会「闪退」，实测与模块无关，原因是设备侧没有对应硬件：

```
$ adb shell pm list features | grep -iE 'fingerprint|face|biometric'
（空）
```

所以 `Utils.getFingerprintManagerOrNull()` / `getFaceManagerOrNull()` 都返回 `null`，
而 AOSP 这两个页面**完全没判空**，实测两处空指针：

| 位置 | 代码 | 后果 |
| --- | --- | --- |
| `FingerprintSettings.java:298` `onCreate` | `mSensorProperties = mFingerprintManager.getSensorPropertiesInternal()` | Activity 启动阶段 NPE，页面起不来 |
| `FingerprintSettings.java:636` `onDestroy` | `mFingerprintManager.revokeChallenge(...)` | 退出时再崩一次 |

面容那边更安静：`FaceSettings.createPreferenceControllers()` 在
`isFaceHardwareDetected()` 为 false 时直接返回 `null`，页面随即 `finish()`，
表现就是「一闪就没了」。

**比闪退更糟的是它会变成卡死。** 第一次 NPE 发生在
`SettingsActivity.onCreate() → switchToFragment() → executePendingTransactions()` 里，
属于 Activity 启动阶段异常；本模块的进程级兜底把它吞掉后，Activity 停在半初始化状态，
于是从「闪退」升级成「卡死 + ANR」（日志里能同时看到
`ANR in com.android.settings ... Waited 5002ms for FocusEvent`）。

`BiometricHook` 的处理：`onCreate` / `onDestroy` 都挂守卫，检测到没有硬件就
「跑一遍原方法 → 在空指针处吞掉异常 → 弹一句 Toast → 正常 finish」。

两个实现细节：

1. **不能直接 `setResult(null)` 跳过 `onCreate`**。androidx 的 `Fragment.performCreate()`
   会检查 `mCalled`，发现没调 `super.onCreate()` 就抛 `SuperNotCalledException`
   ——只是换个地方崩。必须跑一遍原方法，`super.onCreate()` 在 NPE 之前就执行完了。
2. `onDestroy` 要一起处理，否则页面退出时还会再空指针一次。

有硬件的机器上 `hasManager()` 返回 true，一个字节都不改。

### 崩溃原因可视化

`Thread.dispatchUncaughtException` 的兜底除了写日志，还会**弹一个 Toast**，
内容是异常类 + 前 3 个栈帧。没有日志工具也能一眼看到是哪一行崩的，直接截图反馈即可。

### 开发者选项放行（照抄 ASI `DevOptionsHooks`）

- `SystemProperties.getBoolean("sys.allow.development")` 恒为 `true`
  —— `DevelopmentSettingsDashboardFragment.onCreate` 里该值为 false 会直接 `finish()`
- 拦掉把 `sys.allow.development` 写成 `false` 的调用
- `DevelopmentSettingsEnabler.isDevelopmentSettingsEnabled()` 恒为 `true`

## 模块里的开关

| 开关 | 说明 |
| --- | --- |
| 设置主页用原生列表 | 开：主页换成 AOSP `TopLevelSettings`，厂商入口收进「系统 → 其他」；关：保留厂商页面，只按单栏规则去掉左栏 |
| 横屏也用单栏 | 单栏 = 藏掉厂商左栏。竖屏永远单栏；关掉此开关，横屏恢复「左栏 + 右栏」双栏 |
| 透明背景 | 窗口 + 所有页面背景透明，露出后面的桌面 |
| 浅色模式 | 深色配色整体翻成浅色（背景、文字、图标一起变） |
| 侧边栏按 AOSP 整理 | 开关上面的两级菜单结构；关掉则恢复厂商原始 16 项顺序（仍做原生页面/图标替换） |
| 隐藏「用户手册」 | 从侧边栏去掉用户手册 |
| 隐藏「问题反馈」 | 从侧边栏去掉问题反馈 |
| 竖屏设置（独立页） | 关闭 / 智能跟随 / 强制竖屏三档 |

## 关键 Hook 点（逆向结果）

- `com.android.settings.zyb.ui.HeadListConstant`
  - `ENTRY_HEADS_RES_ID: int[][]`（16 项，每项 `[标题, 分类, 图标]`）
  - `ENTRY_FRAGMENTS: String[]`（16 个 Fragment 类名）
  - 索引 0 = WLAN，6 = 锁屏密码，8 = 功能设置，11 = 应用与存储，12 = 关于设备，14 = 用户手册，15 = 问题反馈
- `com.android.settings.zyb.ui.ZybHeadList#getZybSettingsHeaders(Context)`：侧边栏数据的唯一来源
- `com.android.settings.zyb.ui.ZybRecyclerViewAdapter#onBindViewHolder`：原代码把 position 0/1 当成 WLAN/蓝牙显示状态，插入搜索后需要按 Fragment 名重新判断
- `com.android.settings.ZybSettings$4#onItemClick(View,int)`：侧边栏点击（传给 `switchToFragment` 的 bundle 是 `null`）
- `com.android.settings.ZybSettings#switchToFragment(String,Bundle,boolean,int,CharSequence)`：右侧内容切换（私有方法，反射调用）
- `com.android.settings.zyb.ui.ZybHeadList#getIndexOfFragment(String,Context)`：内部就是遍历 `getZybSettingsHeaders()`，重排后自动正确；只有「找不到返回 0」和硬编码 11 需要修
- `com.android.settings.deviceinfo.aboutphone.MyDeviceInfoFragment#initHeader`：头像修复点
- `com.android.settings.accessibility.ToggleAccessibilityServicePreferenceFragment#onProcessArguments`：无障碍闪退修复点

## 构建

不依赖 Gradle，直接使用 Android Studio 自带的 JDK 与 SDK：

```bash
bash build.sh
```

脚本流程：`aapt2 compile/link → javac(桩 + 模块) → d8 → zipalign → apksigner`，产物 `SettingsEnhance.apk`。

每次构建会自动写入新的 `versionCode`（`yyMMdd*1000 + 当天分钟数`）和 `versionName`（`1.1.MMDD-HHmm`），
并生成 `BuildInfo.java`。模块首页副标题、以及设置里「其他」页底部都会显示这个版本号；
另外每次进程启动会弹一次 `SettingsEnhance v1.1.xxxx-xxxx 已加载` 的 Toast。
**看不到 Toast / 版本号就说明模块没加载**，别去猜功能有没有生效。

### 签名密钥（踩过的坑）

`build.sh` 开头是 `rm -rf build`，而签名文件**必须放在 `build/` 外面**（现在固定在
`keystore/enh.jks`，只生成一次，之后一直复用）。以前 `build/debug.keystore` 放在 `build/` 里，
等于**每次构建都换一把新钥匙** → 覆盖安装必然 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 失败。
表现就是：装完打开一看「怎么感觉没变化」「为什么版本毫无变化」——其实新包根本没装上，
一直在跑第一次装的那个版本。

所以旧版（用随机密钥签的那个）**必须先卸载一次**，之后升级就能直接覆盖了。

`xposed-stub/` 里是编译期用的 Xposed API 桩，不会打进 dex（运行时由 LSPosed 提供真实实现）。

## 安装

1. **先卸载旧版**（旧版每次构建用的都是随机密钥，签名对不上，覆盖安装一定失败）；
2. 安装 `SettingsEnhance.apk`；
3. LSPosed 里启用模块，作用域勾选「设置」（`com.android.settings`）。重装后 LSPosed 有时会
   把作用域清掉，进模块列表确认一下还是勾选状态；
4. 强制停止「设置」（或用 LSPosed 的「重启应用」），重新打开设置；
5. 打开设置后 1 秒内会弹 `SettingsEnhance v1.1.xxxx-xxxx 已加载`。
   没弹 = 没加载；弹了但界面没变 = 功能逻辑问题，抓 LSPosed 日志给我。

## 已知限制

- 透明/亚克力在 Activity 创建时设置窗口格式，开关后需要退出设置重进一次。
- 「亚克力」依赖系统窗口模糊（`setBackgroundBlurRadius`）。设备不支持时退化为半透明磨砂色，不会崩。
- 浅色模式是运行时给现有视图重新着色，不是切换 App 自带主题——这个 APK 本身只有深色配色；
  个别厂商页面里写死的彩色文字/图片不会被反色。
- 搜索优先把系统自带的 **Settings Suggestions**（`com.android.settings.intelligence`）嵌进右栏：
  设置应用是 `android.uid.system` + `coreApp="true"`，持有系统签名，因此具备
  `ACTIVITY_EMBEDDING` 这类 signature 权限，可以用 `android.app.ActivityView`（@SystemApi，反射创建）
  在 `VirtualDisplay` 上启动 `SearchActivity`，再把画面贴到 `main_content` 上。
  降级链：ActivityView 内嵌 → VirtualDisplay 内嵌 → `startActivity` 全屏 → root `am start` → 模块自带面板。
  **关键点 1**：`ActivityView` 的 `mActivityStack` 是在 `onAttachedToWindow()` 里才创建的，
  所以必须 `addView` 之后 `post()` 一帧再 `startActivity`。同步启动会抛
  `IllegalStateException: ActivityView is not attached`，然后一路降级成全屏——
  之前反复出现「点搜索还是跳全屏」就是这个原因。
  **关键点 2**：`ActivityView` 是 @SystemApi，不少 ROM 直接把它从 hiddenapi 白名单里摘了，
  或者没给 `ACTIVITY_EMBEDDING`。所以加了第二条纯公开 API 的路：
  自己 `DisplayManager.createVirtualDisplay()` 挂到 `SurfaceView` 的 Surface 上，
  再用 `ActivityOptions.setLaunchDisplayId()` 把 `SearchActivity` 扔到那个虚拟屏。
  两条都失败时会弹 Toast 说明原因（`搜索内嵌失败：xxx`），日志里还会打印
  `search perms ACTIVITY_EMBEDDING=yes/no ...`，一眼能看出是权限没给还是 API 被拦。
- 为什么原生设置的搜索看起来是"在设置里面"：AOSP / LineageOS 的搜索 UI 其实也是**独立 Activity**
  （`com.android.settings.intelligence.search.SearchActivity`），只是它沿用了设置的列表样式和主题，
  单栏手机上看着像内嵌。这个包的设置是**平板双栏**（左侧边栏 + 右内容区），
  单栏的搜索 Activity 铺满全屏会显得很跳，所以这里改成在右栏画一个面板。
  设置 APK 里并没有打包 intelligence 的搜索界面代码（只有几个 protobuf 类），
  所以没法用 `switchToFragment` 把它塞进右栏。
- 如果 Settings Suggestions 是当普通 App 装的，它拿不到 `READ_SEARCH_INDEXABLES`（signature 权限），
  搜索界面能打开但可能没有结果；要真正可用需要放到 `/system/priv-app`。
- 侧边栏补齐的原生页面直接以厂商的 `switchToFragment` 打开；个别页面在缺少硬件/账号时会显示空列表，这是原生页面自身行为。

## 关于作者

- 作者 QQ：937856137
- 由 WorkBuddy 协助完成
- 开发者选项放行逻辑来自 QQ 84156360 的 Arashi

## 许可证

本项目以 **GNU General Public License v3.0 or later（GPL-3.0-or-later）** 发布，全文见仓库根目录的 [`LICENSE`](LICENSE)。

选择 GPL-3.0 的原因：本模块「开发者选项放行」部分（`DevOptionsHook.java`）改写自 Arashi
（作者 QQ 84156360，`com.lijinmu.arashi` 的 `xposed/hooks/DevOptionsHooks`），原项目以 GPL-3.0 发布，
按其许可要求，衍生作品必须以相同许可开源。

因此分发本模块的 APK 时，请一并提供本目录下的完整源码（`src/`、`res/`、`AndroidManifest.xml`、
`build.sh`），并保留各源文件头部的版权与许可声明。

SPDX-License-Identifier: GPL-3.0-or-later
