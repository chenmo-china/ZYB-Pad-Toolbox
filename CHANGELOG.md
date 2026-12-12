# 更新日志

版本号由 `build.sh` 自动生成，格式 `1.1.MMDD-HHMM`（例如 `1.1.1205-2031` = 12 月 5 日 20:31 构建）。
同一天多次构建版本号单调递增，装上后可以在「关于」页看到实际版本。

---

## 1.1.1210（2026-12-10）

### 修复：主页顶上一直挂着「使用"无线调试"」开关条

**现象**：设置主页、关于手机等所有页面顶部都有一条橙色
「使用"无线调试"」SwitchBar，开关还是个死的（点不动）。

**根因：兼容层的方法查找语义写错了。**

`XposedHelpers.findMethodExactOrNull` 原本沿继承链往上找：

```java
for (Class<?> c = clazz; c != null; c = c.getSuperclass()) { ... }
```

于是 `findAndHookMethod(DevelopmentSettingsDashboardFragment, "onCreateView")`
在子类**没有覆写** `onCreateView` 时，一路找到公共基类
`PreferenceFragmentCompat.onCreateView` 并 hook 了**它** ——
等于把钩子挂到了所有 Fragment 身上。

结果：主页 `TopLevelSettings` 的 onCreateView 也触发，
`setPanelSwitchVisible(frag, "wireless_debugging_main_switch_title", false)`
把宿主共享的 `@id/switch_bar` show 出来，标题写成「使用"无线调试"」。
而返回路径不一定走到 `onPause` 的 `hide()`，条子就永久留在主页顶上。

老 `XposedBridge.findMethodExact` 用的是 `clazz.getDeclaredMethod(...)`，
**只认声明类**，不会往父类走。这是我迁移时自己加的"便利"，属于语义错误。

**修法**：

```java
private static Method findMethodExactOrNull(Class<?> clazz, String name, Class<?>[] types) {
    try {
        return clazz.getDeclaredMethod(name, types);   // 只在声明类找
    } catch (NoSuchMethodException ignored) {
    }
    return null;
}
```

`callMethod` 那边仍走 `findMethodBestMatch`（沿继承链），因为调用语义
和 hook 语义不同，两者不能混。

**配套：两个原本靠"父类查找"才挂上的钩子**

收紧后立刻暴露（日志 `NoSuchMethodError`）：

| 位置 | 方法 | 处理 |
|---|---|---|
| `BiometricHook` | `FaceSettings.onDestroy` | 该类不覆写，NPE 本来就不会发生 → `findMethodExactIfExists` 探测后跳过 |
| `DevOptionsHook` | `WirelessDebuggingFragment.onCreateView` | 该类不覆写，且 `fitSwitchBarToRightPanel` 已隐藏过 title → 探测后跳过 |

**兜底：残留清理器**

即使 show 的时机再出问题，也不该让条子留在别的页面上。加两条互补的清理：

1. `DevOptionsHook.hookStraySwitchBar` —— 任何**非 `.development.` 包**的
   Fragment 走到 `onResume` 时，把宿主 SwitchBar `hide()`。
   管 Fragment 切换（不触发 Activity.onResume）。
2. `DevOptionsHook.hideStrayBar` —— 主页 `onResume` 里直接清一次。
   管 Activity 回到前台。

**验证（真机 ZPD1201 / Android 12）**：

```
主页                    顶部为搜索框，无「使用"无线调试"」条
开发者选项页            顶部「使用"开发者选项"」正常，列表完整，无闪退
多任务                  大卡贴右边缘 + 屏幕截图/全部清除/拆分 三按钮 + 4 张小卡
钩子失败日志            0 条
```

### 顺带确认：libxposed 框架迁移运行时正常

```
LSPosed v2.2.1 (7912)，API 102
SettingsEnhance: module loaded in com.android.settings / com.android.launcher3 / com.android.systemui
prep com.android.settings.ZybSettings transparent=true acrylic=false light=false
home hooked via onResume / search bar added / switch bar moved into right panel
qs expanded hooked / qs expansion hooked
```

---

## 1.1.1209（2026-12-09）

### 框架迁移：老 XposedBridge → libxposed

模块入口从 `IXposedHookLoadPackage` 换成 `io.github.libxposed.api.XposedModule`。

**1. 入口与配置**

| | 老 | 新 |
|---|---|---|
| 入口 | `assets/xposed_init` | `META-INF/xposed/java_init.list` |
| 版本/模式 | Manifest meta-data | `META-INF/xposed/module.prop` |
| 作用域 | `@array/xposed_scope` | `META-INF/xposed/scope.list` |
| 回调 | `handleLoadPackage(lpparam)` | `onModuleLoaded` / `onPackageReady` |

Manifest 里 `xposedmodule` / `xposedminversion` / `xposedscope` / `xposedsharedprefs`
四个 meta-data 全部删除。留着的话 LSPosed 会优先按老方式加载，
而 `HookEntry` 已经不再实现 `IXposedHookLoadPackage`，结果是「装了但完全不生效」。

**2. 兼容层（关键）**

104 个 `SafeHook` 子类、113 处 `findAndHookMethod`、151 处 `callMethod`
全部保持原样，靠一层适配器翻译：

```
libxposed:  Hooker.intercept(Chain)
              ↓
老 API:     beforeHookedMethod(param) → chain.proceed() → afterHookedMethod(param)
```

三个语义转换：

| 老 API | libxposed |
|---|---|
| before 里改 `param.args[i]` | `chain.proceed(newArgs)` 重新进入 |
| before 里 `setResult(x)` | 直接 `return x`，不 proceed |
| after 里 `setResult(x)` | proceed 之后改写返回值 |

参数有没有被改，靠「before 之前的快照」和「before 之后的数组」比对 ——
现有代码是直接写 `param.args[0] = ...`，没有 setter 可以拦截。

**3. 踩过的坑：stub 不能当实现**

`de.robv.android.xposed.*` 原本放在 `xposed-stub/`，而 build.sh 把整个
`xposed-stub/` 编成 jar 后只作为 R8 的 `--lib`（库），**不进 dex**。
所以自实现的 `XposedHelpers` 等于没写，运行时解析到的还是 LSPosed 那份老的。

验证方法：dex 里搜不到 `Lio/github/libxposed/api/XposedInterface$Hooker;`
和 `intercept` 方法，就说明 hook 链路被裁掉了。

修：把兼容层移到 `src/de/robv/android/xposed/`，`xposed-stub/` 只留
`io/github/libxposed/api/*` 的编译期声明。

**4. `XSharedPreferences` / `AndroidAppHelper` 改成真实现**

迁到 libxposed 后框架不再提供这两个：

- `XSharedPreferences`：直接解析 `/data/data/<pkg>/shared_prefs/*.xml`，
  读不到就返回默认值，绝不抛异常（主路径本来就是 `ConfigProvider`）
- `AndroidAppHelper.currentApplication()`：反射 `ActivityThread.currentApplication()`

**5. 验证（静态）**

```
dex 类总数           224
XposedInterface$Hooker 引用   1
XposedInterface$Chain 引用    1
intercept 方法                1
HookEntry 父类               Lio/github/libxposed/api/XposedModule;
HookEntry 方法名             onModuleLoaded / onPackageReady（未混淆）
META-INF/xposed/             java_init.list / module.prop / scope.list 三件齐全
```

运行时验证待平板充电后进行。

### 新增：自由窗口模式

「窗口」页新增开关，写入 `enable_freeform_support` + `force_resizable_activities`。

原实现走 `App → Settings.System.se_freeform → SystemUI 里的 FreeformHook → Settings.Global`，
绕了一圈。实测同类工具（arashi）直接 `settings put global` 一个键就生效，
说明这套 ROM 的 framework 原生支持 freeform，不需要重启 ATMS。
后续可简化成直写 Global，`FreeformHook` 那一层可以去掉。

---

## 1.1.1208（2026-12-08）

### 修复（真机实测，ZPD1201 / Android 12）

**1. 从通知栏齿轮进设置只显示 WLAN 页**

日志实测：

```
not launcher entry, component=com.android.settings.ZybSettings action=android.settings.SETTINGS
```

A14 的 manifest 里 `com.android.settings.Settings` 是 activity-alias，`targetActivity`
直接指向 `ZybSettings`，alias 上还挂着 `FRAGMENT_CLASS=NetworkProviderSettings`。
Launcher 解析 alias 后上报 `ZybSettings`，而通知栏走的是 `android.settings.SETTINGS`
不是 `ACTION_MAIN`，判定失败 → 不替换 → 停在 WLAN 页。

修：`ZybSettings` + (`ACTION_MAIN` 或 `android.settings.SETTINGS`) 都算主页入口。

**2. 进多任务要等 1-2 秒，卡片全在屏幕外**

实测日志：

```
prog=0.0  tx=-3219  #4{w=1079} draw=-1031   ← 大卡整张在屏幕外
prog=1.0  tx=3244   #4{w=1079} draw=1089    ← 正常居中
```

`mGridProgress=0` 时 `updatePageOffsets` 用还没算好的网格尺寸算出一个巨大的
`translationX`，卡片被整体推出屏幕。本该兜底的 `repairGridProgress` 一次都没执行，
原因有两个：

- `gridProgressLooksStuck` 里有一句 `scrollX <= 0 → 返回 false`。网格模式下
  `contentScrollRange` 常是负值（实测 `min=-3920`），正常状态 `scrollX` 就是负数，
  这句话把「故障」判成了「正常」。
- `gridProgressOf` 用 `XposedHelpers.getObjectField` 读 `float` 字段会抛异常，
  被 catch 后返回兜底值 1，门禁永远放行。

修：删掉 `scrollX <= 0`；改用 `SafeHook.field` 反射读取；`STUCK_TIMEOUT_MS` 700 → 350；
`postDelayed` 改用 `getHandler()`（View detach 时 `view.postDelayed` 的 Runnable 会被丢弃）。

**3. 划掉大卡后小卡不顶替 / 左滑滑不动**

`allCardSizesNormal` 和 `contentScrollRange` 都用 `getFocusedTaskView()` 取「大卡宽度」，
但实测 `prog=0` 的中间态里它返回的是 485 的小卡，真正 1079 的大卡是另一张。
于是大卡被判成「异常尺寸」，体检直接 false，`clampScroll` 永远不敢夹。

修：改按「所有卡里最宽的那张」认大卡（新增 `biggestTaskView`）。

另外 `contentScrollRange` 在内容不足一屏时会返回 `min == max`（实测 `3171/3171`），
`clampScroll` 把 `scrollX` 钉死在这个点，用户滑一下就被拽回来 —— 这就是「滑不动」。
修：退化区间直接跳过，交给 PagedView 自己的边界处理；`alignToFocused` 遇到退化
保持标记不清，等边界正常了再对齐。

### 产物

`SettingsEnhance-1.1.1208-1211.apk`（真机验证：主页替换、多任务进场、滑动恢复）

---

## 1.1.1207（2026-12-07）

### 修复

**0.0.0.2 发布版日志静默**

正式发布之后，logcat 里不该再有流水账：

| 原来每次操作都打 | 现在 |
|---|---|
| `clamp scroll X -> Y` | 仅 `se_grid_debug=1` |
| `align to focused -> N` | 仅 `se_grid_debug=1` |
| `grid progress repaired` | 仅 `se_grid_debug=1` |
| `滑动翻页 dx=...` | 仅 `se_qs_debug=1` |
| `压制原生翻页控件: X` | 仅 `se_qs_debug=1` |
| `原生页码点复活，已再次压制` | 仅 `se_qs_debug=1` |

下拉一次面板原本会打五六条「压制原生翻页控件」，翻一页打一条「滑动翻页 dx=」，
缓冲区很快被填满，真出问题时的异常反而被挤掉。

保留的常驻日志只剩：钩子安装成功（一次性）、异常（`SafeHook` 捕获）、
`clamp scroll oscillating`（振荡保护触发，重要）。

两个调试开关：

```bash
adb shell settings put system se_grid_debug 1   # 多任务网格
adb shell settings put system se_qs_debug 1     # 下拉面板
```

**0.0.0.1 手势导航 / 三键导航偶尔失灵**

用户反馈「有时候手势和 3 键导航会失效」。全模块搜过，没有任何一处主动关导航
或改 `navigation_mode`，所以不是模块把导航关了。

真正的原因是主线程被吃满：

`clampScroll()` 在 `RecentsView.onLayout()` 返回之后调 `scrollTo`，
而 `scrollTo` 会触发 `onScrollChanged` → `requestLayout` → `onLayout` → 又进 `clampScroll`。
几何正常时第二次算出来 `clamped == scrollX`，自然停下；
但边界不可信时（网格里混了尺寸异常的卡）两边会互相拽：A 夹到 B、重排后 B 又该夹到 A。
日志里那串 `1117 → 1188 → 1382 → 1486` 就是这个循环。

手势上滑和三键导航都要等主线程，所以一起失效。

修法：给 `clampScroll` 加窗口限流——1 秒内最多夹 6 次，超了就停手，
交给 `repairGridProgress()` 那条更重的修复路径，而不是在原地死磕。
停手时会打一条 `clamp scroll oscillating at N, stop to avoid main-thread spin`。

**0.0.0 设置主页没换成 AOSP 列表，看到的还是 WLAN 页**

用户反馈「主页只有一个 WiFi」，实际看到的是 `NetworkProviderSettings`（WLAN 页），
不是 `TopLevelSettings` —— 主页替换压根没执行。

根因在入口判定：

```java
return "com.android.settings.Settings".equals(cls);
```

A14 的 manifest 里 `com.android.settings.Settings` 是个 **activity-alias**，
`targetActivity` 直接指向 `ZybSettings`，而这个 alias 还挂着
`FRAGMENT_CLASS=NetworkProviderSettings` 的 meta-data。部分 Launcher 会先把 alias
解析掉，上报的 component 就是 `ZybSettings` 本身 —— 于是判定失败，
`switchHomeToNative()` 直接 return，页面停在 alias 默认的 WLAN 页。

修法：同时接受 `ZybSettings`，但要求 action 是 `ACTION_MAIN`，
避免把从搜索/快捷方式进来的二级页也当成主页。
另外把判定失败时的 component / action 打进日志，下次能直接定位。

**0.0 透明模式下卡片被整块抹掉**

A14 用户反馈：WLAN 页里只有「CNG-5G」「CNG」两项还有深灰卡片，
「CNG-55G / ChinaNet-5G / ChinaNet-Enhg-5G / wangzi」四项完全没有底，
白字直接压在壁纸上，看起来像列表只剩一个 WiFi。

根因是 `mapColor` 里这条规则走过头了：

```java
if (translucent && isVeryDarkOpaque(color)) return Color.TRANSPARENT;
```

它把「完全不透明且很暗」的背景整块抹成透明 —— 圆角、卡片边界一起没了。
而 `MaterialShapeDrawable`（A14 卡片实际用的类型）读不出颜色，走不到这条规则，
保持原样深灰。两种处理并存，就变成「有的有卡片、有的没卡片」。

改法：

- 不再返回 `Color.TRANSPARENT`，改成 `(color & 0x00FFFFFF) | 0x99000000` ——
  保留原色，只降到 60% 不透明。圆角还在、边界还在、壁纸也能透出来。
- `drawableColor()` 增加反射读 `MaterialShapeDrawable.getFillColor()`，
  让 A14 的卡片也能被认出来（之前读不出就跳过）。
- 复合 drawable 不能 `setBackground`（会丢圆角和描边），改成两条路：
  变淡用 `Drawable.setAlpha()`，变色（浅色模式）用 `setTintList()`。
  关掉透明/浅色时把 tint 摘掉，避免残留。

**0.1 A14 设置页「一半卡片透明、一半还是深灰」**

A14 用户截图：WLAN 页面开了「透明背景 + 浅色模式」，结果卡片有的变透明、
有的仍是深灰不透明，白字直接压在亮壁纸上。

三个原因叠在一起：

1. `hookBackgroundSet` 只认厂商写死的三个色值（`#1F2127` / `#181A1F` / `#2F333C`）。
   A14 换成 Material You 动态取色，卡片的深灰是 `?attr/colorSurface`，跟厂商色对不上，
   钩子直接放行 —— RecyclerView 复用 item 重新 `setBackground` 时，颜色又被还原成深灰。
   **改成问 `mapColor` 本人**：它认为该改才动手，不再枚举色值。

   这条规则本质是「猜」：任何不透明深色背景都会被抹掉，万一某个页面靠深色背景
   衬托白色内容就会误伤。所以新增开关 **「强制重染深色背景」**（默认开）：
   关掉后退回只认厂商写死的三个色值，第三方页面保持原样。开关走 `deep_recolor`
   → `se_deep_recolor` 镜像，跟其它开关同一套读取链路。
2. `recolorInternal` 只处理 `ColorDrawable` / `GradientDrawable`。A14 大量用复合 drawable
   （RippleDrawable / MaterialShapeDrawable），读不出填充色 = 完全没处理。
   抽出 `drawableColor()` / `cornerRadius()`，读不出就返回哨兵值跳过，并打印前 6 个
   漏网类型（`unhandled bg[N]`），用来确认 A14 到底用的是什么 drawable。
3. 递归遍历没有任何异常隔离。A14 的 View 树比 A12 深得多，中间某一个节点抛异常，
   整棵树后半段全部漏染 —— 这就是「这一半变了、那一半没变」的直接来源。
   现在每个子 View 单独 `try`。

另外 `onResume` 从 `Config.refresh`（1.5 秒节流）改成 `forceRefresh`：
从模块设置页切回来时，节流窗口常常还没过，读到的是切开关之前的旧值，
表现就是「开关明明开了，页面还是旧主题」。

**0.2 A14 下拉面板出现两排页码点**

A14 用户反馈的截图里，磁贴下方是 **2 排 × 4 个** 圆点：上面那排亮第 2 个（模块自建、跟随翻页），
下面那排亮第 1 个（原生、永远不动）。同一个面板上跑着两套指示器。

根因在 A14 的架构改动，不是模块漏了判断：

| | A12 | A14 |
|---|---|---|
| 谁持有 PageIndicator | `PagedTileLayout` 自己 inflate | `QSPanel` 持有，通过 `setPageIndicator()` 注入 |
| 有没有复活路径 | 没有 | `setPageIndicator()` → `setNumPages()` → `setVisibility(VISIBLE)` |

反汇编 A14 的 `PageIndicator.setNumPages` 确认了那句
`invoke-virtual setVisibility`——所以模块把它 GONE 掉之后，只要磁贴重建一次
（翻页、编辑、旋屏），系统自己就把它拉回 VISIBLE。

修法：钩 `com.android.systemui.qs.PageIndicator.setNumPages(int)`，在 after 里强制 GONE。
系统爱设几页设几页，可见性永远压住。A12 的 `PagedTileLayout` 没有 `setPageIndicator`
（已反汇编确认），钩子在旧机上等于空转，不影响原有行为。

同时加固兜底扫描：`collectPagerViews` 增加按类名认人（`.qs.PageIndicator` 结尾），
递归深度 12 → 24，压制时间窗 1.2 秒 → 4 秒。

**1. 「跳过」不再是崩溃（根因级）**

之前每处钩子回调都写着「出错就跳过」，实际表现却是宿主直接闪退。原因是把两件事混为一谈了：

- `findAndHookMethod` 找不到方法 → 抛在模块自己的栈上，`try/catch` 接得住；
- `beforeHookedMethod` / `afterHookedMethod` **回调里**抛异常 → Xposed 会把它原样抛回
  宿主方法的调用栈，那是宿主的 `onCreate` / `onLayout`，没有任何东西接得住，进程当场死。

全模块 92 个回调里，进门第一行就是 `try {` 的只有 46 个，剩下 46 个都是裸的。

不一个个补 `try`——下次加钩子还会漏。改成基类强制：

- 新增 `SafeHook`，把 `beforeHookedMethod` / `afterHookedMethod` 声明成 `final` 并强制
  `try/catch`，子类只能覆写 `safeBefore` / `safeAfter`。**编译器兜底，想漏都漏不掉。**
- 92 处 `new XC_MethodHook()` 全部换成 `new SafeHook()`，`beforeHookedMethod` 改名 `safeBefore`、
  `afterHookedMethod` 改名 `safeAfter`。
- 校验方式不是数文件，是看 dex：整个 APK 里 `beforeHookedMethod` / `afterHookedMethod`
  各只剩 **1 处定义**，都在 `SafeHook` 里，`access = PUBLIC FINAL`，`catches: <any>` 覆盖方法体全部字节码。

**2. `setResult` 全部过闸（第二颗雷）**

catch 住异常之后拿 `param.setResult(null)` 去「补偿」，等于给宿主塞雷：方法是返回 `int` 的，
宿主拆箱 NPE，异常发生在宿主代码里，模块根本 catch 不到。

- 新增 `SafeHook.setResult(param, value)`，按方法**真实返回类型**校验：
  void / 构造器 → 跳过方法体；基本类型 → 必须是对应的包装类型；引用类型 → 必须能赋上去。
  对不上就**不设**，让宿主方法照常跑完。
- 44 处裸 `param.setResult(...)` 全部改成走这个入口。

**3. 延迟任务全部包 `try`**

`post` / `postDelayed` 的 `Runnable` 不在钩子栈上，抛异常就是未捕获异常，一样闪退。
20 处裸 `run()` 全部包上。

### 新增

**4. 无障碍悬浮菜单：先探测，不改样式**

A14 的无障碍菜单是 `AccessibilityMenuService` 用 `WindowManager.addView(type = 2032)` 挂的窗口，
不是 Activity，`ThemeApplier` 的 `onCreate/onResume` 钩子进不去。反汇编看到它是
`LayoutInflater.from(service).inflate(...)` —— 用的是 service 的 Context，主题取清单里的
application theme，换 Context 也改不动，只能拿到视图树自己刷。

手上没有 A14 真机，也没有那个布局的样子，所以本轮**只加探测钩子**：在
`A11yMenuOverlayLayout.configureLayout` 返回后把视图树的类名 / id / 背景 / 文字颜色打进日志。
等真实用户的 logcat 回来再照着实测结果写刷色，不拍脑袋改。

### 适配（A14 三件套）

**5. 搜索结果重新塞回右栏**

以前 A14 上 `switchToFragment` 没了，只能退化成「全屏另开一个 SettingsActivity」。
反汇编 A14 的 `ZybSettings` 发现它自己留了 `launchSettingFragment(String, Intent)`，内部就是
`new MyFragmentCreator(this, name, args)` → `showFragment(creator, R.id.main_content)`，
**按类名进右栏，和 A12 的 `switchToFragment` 完全等价**。

新增 `SidebarHook.openInContainer()`：有 `switchToFragment` 走老的，没有就走 `launchSettingFragment`，
两条都不通才退化成独立 Activity。比原计划的「自己造 `FragmentCreator` 动态代理」稳得多——
那是拿宿主私有接口当契约，签名一变就崩；现在调的是宿主自己的入口。

**6. `mFocusedTaskId` → `mFocusedTask`**

A14 的 `RecentsView` 把聚焦任务从 `int mFocusedTaskId` 改成了对象类型的 `mFocusedTask`。
新增 `focusedTaskIdOf()` 双名读取：先试 int，再试对象（TaskView 读 `mTask.key.id`，
Task 直接读 `key.id`），都读不到返回 -1，绝不因为字段改名把整条链路带崩。

---

## 1.1.1207b（2026-12-07，按设备实际三件套校准）

拿设备上的三个包（设置 4.0 / 系统界面 12 / 桌面 7.13.2）逐个反汇编核对了一遍。

### 结论先说

| 包 | 版本 | 结论 |
|---|---|---|
| 设置 | `com.android.settings` 4.0（minSdk 31） | **不用改**，模块要的类和两个跳转入口全在 |
| 系统界面 | `com.android.systemui` 12（minSdk 31） | **不用改**，类清单只增不减（11727 → 11744，零删除） |
| 桌面 | `com.android.launcher3` 7.13.2 | **开了 R8**，非 View 类全改名，改了 4 处 |

### 设置 4.0：向后兼容，反而是好消息

- `com.android.settings.ZybSettings` 还在（没像 A14 那样挪到 `.zyb.` 包），
  而且 **`switchToFragment` 和 `launchSettingFragment` 两个都在** ——
  说明 4.0 是「A14 结构 + 保留旧入口」的过渡版，模块两条路都能走。
- `ZybRecyclerViewAdapter`（`setSelectedPosition` / `getItemCount` / `headerList`）、
  `ZybHeadList.getIndexOfFragment`、`ZybSettingsApplication`、
  `zyb.header.ZybDisplayFunctionFragment`、`fuelgauge.PowerUsageSummary` 全部在位。
- 唯一消失的是 `com.android.settings.zyb.ZybWebViewActivity`：用户手册改走
  `ZybSettingWebActivityUtils.start(ctx, 3)`。那个类名在 dex 里一次都没出现，
  也就是说搜索结果里不可能再带这个名字 —— 模块里那段特判成了死分支，无害，留着。

### 系统界面 12：一模一样

新包只比旧包多了十几个编译器生成的 `$$ExternalSyntheticLambda` / `findBehavior$N`，
**没有任何类被删**。QS 翻页、页码点、编辑铅笔、锁屏那套钩子全部照旧。

### 桌面 7.13.2：R8 混淆，四处改动

这个包从 51302 个类缩到 19710 个，`Launcher` / `LauncherState` / `FeatureFlags` /
`SystemShortcut` 这些「不是自定义 View」的类全被改名了（XML 里声明过的 View
必须保名，所以 `RecentsView` / `TaskView` / `Task` / `PagedView` 反而都在）。
所以核心的多任务排版、卡片比例、聚焦、滚动全都还能用，坏的是周边：

1. **特性开关**：`FeatureFlags` → `z7.c`，`BooleanFlag` → `z7.b`（`d`=key、`g`=值、
   `get()` → `k()`），`DebugFlag` → `com.android.launcher3.uioverrides.b`。
   改成按候选名逐个试，方法也按 `get` / `k` 两个名字找。
2. **分屏状态判断**：原来是 `Launcher.isInState(OVERVIEW_SPLIT_SELECT)`，两条路都断了。
   换成 `RecentsView.isSplitSelectionActive()` —— 它是 XML 里的自定义 View，名字必须保留，
   新旧两版都反汇编确认存在，语义完全一致。
3. **长按菜单两个钩子**：`initiateSplitSelect(SplitPositionOption)` 和
   `addMenuOption(SystemShortcut)` 都是**按签名**挂的，签名类被改名就挂不上。
   改成按方法名挂（`hookMethod`），反正回调里用不到那个参数类型。
   分屏落位从 `mStagePosition` 改成读候选字段（新版是 `b`，反汇编确认）。
4. **回 NORMAL 状态**：`LauncherState.NORMAL` → 新版是 `com.android.launcher3.g3.o`
   （dex 里 "state != LauncherState.NORMAL" 那句日志比的就是它）。按候选名取，取不到就跳过。

**还剩一个没解决**：`startTasksSplit()` 靠 `SystemUiProxy.INSTANCE.get(ctx).mSplitScreen`
调 Shell 的 `ISplitScreen.startTasks()` 原子分屏。`SystemUiProxy` 也被改名了，
拿不到入口。不过这条本来就有兜底 —— 退化成「先 primary 再 secondary」两次启动，
分屏照样能成，只是不是原子操作。日志里会看到 `startTasks failed`，那是预期行为。

顺带删了 `enterSplitSelectState()`：全文件没人调它，是上一版留下的死代码。


---

## 1.1.1206（2026-12-06）

### 新增

**1. 混淆（防反编译）**

- 构建从 `D8` 换成 `R8`：以前只是把 class 转成 dex，类名方法名一个没动，jadx 打开就是源码级可读；
  现在按 `proguard-rules.pro` 做裁剪 + 改名，除下面这几个之外全部变成 `La/a;` 这种。
- 必须留名的只有四处，都是「别人按名字找过来」的：
  - `HookEntry` —— `assets/xposed_init` 里写死的入口；
  - `MainActivity` / `PortraitActivity` / `ConfigProvider` —— 清单里声明的组件，系统反射实例化；
  - `MainActivity.isModuleActive()` —— `HookEntry` 里按字符串找的自检方法。
  其余成员照常改名，设置页那几千行也不例外。
- 只做混淆不做优化（`-dontoptimize`）：这模块全是钩子，方法体被内联 / 合并之后行为很难对。
- 混淆映射表落在 `build/mapping.txt`，线上报错靠它还原堆栈。
- 包体积 166 KB → 133 KB。

**2. 签名自检（防改包）**

- 新增 `Integrity`，在 `HookEntry.handleLoadPackage` 最前面比一次签名指纹，对不上就直接 return，
  一个钩子都不装——重新签名 / 改包重打的模块等于没装。
- 指纹不存明文，按 `0x5A` 异或后存成 byte 数组，`strings` 搜不到。
- 拿 Context 的顺序：`AndroidAppHelper.currentApplication()` → `ActivityThread.getSystemContext()`。
  `handleLoadPackage` 跑在 `handleBindApplication` 里面，前者此时通常是 null。
- **查不出来就放行**（包可见性被挡 / 进程太早期），只打日志。宁可漏判，不能把正常设备搞成模块失效。

### 修复

**3. 竖屏应用的卡片把多任务网格撑歪（就是「时钟」那张）**

- 现象：多任务里「时钟」是竖的（327×490），其它卡是横的（485×357），布局被挤成错位的一列。
- 根因在 `TaskView.updateTaskSize()`：卡片尺寸是按**任务自己的快照宽高比**算的。
  ```java
  float ratio = task.getVisibleThumbnailRatio(false);
  if (ratio > 1) { h = (int)(w / ratio) + margin; }      // 横屏 485 → 485×357
  else           { h = w + margin; w = (int)(w * ratio); } // 竖屏 485×0.665 → 322×490
  ```
- 修法：把 `Task.getVisibleThumbnailRatio` 钉死成标准小卡的宽高比（`mLastComputedGridTaskSize` 的 `w/h`，
  横竖屏都对得上）。全 apk 只有这一个调用方，改它不影响别处。

**4. 从分屏回来后多任务只剩一张卡卡在右边缘**

- 三个 bug 叠在一起：
  1. 竖卡让 `contentScrollRange()` 把它们跳过，只剩两张卡参与计算，算出 `min = max = 457` 的退化区间；
  2. `clampScroll` 照着这个错区间硬夹，`scrollX` 从 2325 被拽到 457，整排卡片飞出屏幕；
  3. 从分屏回来 `mGridProgress` 停在 **0.0**，而每张卡的平移是 `getGridTrans(mGridTranslationX)`
     ——内部乘这个进度，进度 0 就等于所有网格平移都是 0。
- 修法：
  - `clampScroll` 加两道体检：有任何卡宽度不标准就不夹；大卡本来就完整可见也不夹；
  - 新增 `repairGridProgress()`：进多任务 300 ms 后进度还 < 0.95 就补到 1（正常进场动画早到 1 了，不会被打断）。

---

## 1.1.1205（2026-12-05）

这一天的主题是「把设置改成原生单栏 + 能竖着用」，最后按反馈把工具箱 App 自己的界面退回卡片风。

### 新增

**1. 竖屏三档（设置界面方向）**

- 新配置 `settings_portrait`，取值 `0` 关闭 / `1` 智能跟随 / `2` 强制竖屏，镜像键 `se_settings_portrait`。
- 根因：这台 ROM 的 `AndroidManifest.xml` 里 **146 个 Activity 都写了 `android:screenOrientation="landscape"`**
  （连 `SettingsActivity` 自己都是），所以设置永远横屏。
- 实现：`PortraitHook` 在 `Activity.onCreate` 的 after 里按档位调
  `setRequestedOrientation(USER / PORTRAIT)`，用 `getRequestedOrientation()` 比对避免重复请求触发重建。
  选 onCreate 是因为此时窗口还没测量，观感是「直接以竖屏起来」，不会先横后竖闪一下。
- 设置页：`PortraitActivity`（原生样式），一行「竖屏模式」+ 原生单选对话框。

**2. 设置主页换成原生单栏列表**

- 厂商 `ZybSettings` 是「左栏 `layout_head_list` + 右栏 `main_content`」的双栏，且启动默认落 WLAN 页。
- 现在：左栏 `GONE`、右栏铺满，主页 Fragment 换成 AOSP 的 `TopLevelSettings`
  （`top_level_settings.xml`，网络和互联网 / 已连接的设备 / 应用 / 通知 / 电池 / 存储 / 声音 / 显示 /
  壁纸 / 无障碍 / 安全 / 隐私 / 位置信息 / 安全和紧急情况 / 密码和帐号 / 定时开关机 / Google / 快霸 / 系统 / 关于平板电脑）。
- 点击走 `android:fragment` → `SubSettingLauncher`，是整页跳转，不再是右栏替换。

**3. 顶部搜索栏（点击调用系统搜索）**

- 侧边栏隐藏后，原本在侧边栏第一项的「搜索」跟着没了，所以在 `preference_list_fragment.xml` 的
  96dp 标题带（`list_container` 的 `marginTop=96dp`，同级 `tv_title` 默认 GONE）里补回系统自己的
  `layout/search_bar`，`CENTER_IN_PARENT`。
- 点击不再走模块自带的面板，改成调用**系统搜索**：
  `su -c am start -a android.settings.APP_SEARCH_SETTINGS -n com.android.settings.intelligence/.search.SearchActivity`。
- 拉起时顺带把「透明背景 / 浅色模式」用 extra（`SettingsEnhance.transparent` / `.light`）带过去。
  intelligence 进程读不到模块的 ConfigProvider（`Unknown authority`），不捎带的话搜索页会按默认值画，
  出现「设置是透明的、搜索页是实心深色」这种割裂。

**4. 「其他」入口搬进「系统」页**

- 一级菜单里不再出现作业帮那些入口；点「系统」→ 列表末尾「其他」才看得到
  （语言和输入法 / 手势 / 日期和时间 / 备份 / 系统更新 / 开发者选项 / 重置选项 / 其他）。
- 打开方式从厂商的 `switchToFragment` 换成 `SubSettingLauncher`（进「系统」后页面已经不在
  `ZybSettings` 里，那个方法是私有的）。

**5. 「横屏也用单栏」开关**

- 新配置 `landscape_single`，镜像键 `se_landscape_single`，默认开。
- 单栏 = 藏掉厂商左栏。竖屏永远单栏；横屏是否单栏由这个开关决定，关掉就恢复厂商原来的「左栏 + 右栏」双栏。
- 主页已经换成原生 `TopLevelSettings` 时本来就没有左栏，此开关不参与。

### 变更

- **「设置主页用原生列表」语义变了**：关掉不再等于「什么都不做」，而是「保留厂商页面，但按单栏规则去掉左栏」。
  原来 `enabled()` 用它当总开关，现在拆成 `nativeHomeEnabled()`（选 Fragment）和 `landscapeSingleEnabled()`（选单栏）。
- 单栏/双栏判定在 `onResume` 和 `Activity.onConfigurationChanged` 各重跑一次，旋转后即时生效
  （有的 ROM 声明 `configChanges` 自己处理旋转，不重建 Activity，只有 `onConfigurationChanged` 会来）。

### 修复

| 问题 | 原因 | 修法 |
| --- | --- | --- |
| 主页没换成原生列表，停在 WLAN 页 | 判据用了 `intent.hasExtra(":settings:show_fragment")`，而 alias 的 `FRAGMENT_CLASS` meta-data 启动时会被翻译成这个 extra，恒真 | 改用组件名判据 `"com.android.settings.Settings".equals(component.getClassName())` |
| 搜索栏插不进去（`search host not found, listId=0`） | `list_container` 是 framework id，`getIdentifier(..., "com.android.settings")` 返回 0 | 改用 `android.R.id.list_container` |
| 搜索栏盖住列表 / 位置不对 | 一开始叠在 `main_content` 顶部再用 padding 下推 | 改放进 96dp 标题带，`CENTER_IN_PARENT` |
| 「其他」入口加不上（`NoSuchMethodError: onCreatePreferences[Bundle,String]`） | `XposedHelpers.findAndHookMethod` 内部只走 `getDeclaredMethod`，**不往父类找**，而 `onCreatePreferences` 声明在 `DashboardFragment` 上 | 改钩 `SystemDashboardFragment.onCreate(Bundle)`（本类声明） |
| 进程内启动搜索页，3 秒后自己 finish | 该 Activity `exported="false"`；设置是 system uid，进程内 start 放行但页面起来后自己退出 | 改走 root `am start`，独立 task，页面稳定驻留 |
| 搜索页是横屏 | `com.android.settings.intelligence` 的 `SearchActivity` 清单里也是 `landscape` | 在 `HookEntry` 的 intelligence 分支补 `PortraitHook` |
| `onResume` 钩子被复制粘贴了两份 | 手工补丁时重复插入 | 删掉重复块 |
| 引用 `R.layout.*` 编译失败 | aapt2 link 没生成 `R.java` | `build.sh` 的 link 加 `--java build/gen` |

### 回退

- **工具箱 App 界面退回卡片风**。中途把 `MainActivity` 整个重写成原生 preference 列表
  （`act_native_page` + `native_pref_row` + `Theme.NativeSettings`），按反馈改回原来的卡片 UI：
  浅色底 `#F4F6FB` + 白卡、渐变头图（图标 + 名称 + 版本胶囊）、激活状态卡、分类卡、底部两个按钮。
  功能全部保留（竖屏设置入口、两个新开关、心跳判定、`se_*` 镜像）。
  - 旧代码来源：项目没有 git，从改版前最后一个包 `1.1.1204-2334` 用 jadx 反编译取回。
  - 主题：application 改回 `Theme.DeviceDefault.Light.NoActionBar`；`PortraitActivity` 仍单独用
    `Theme.NativeSettings`（那页要的就是原生观感）。

### 关键构建对照

| 版本 | 内容 |
| --- | --- |
| `1.1.1205-1838` | 竖屏三档 + 工具箱 UI 首次改成原生样式 |
| `1.1.1205-1956` | 原生主页（`TopLevelSettings`）+ 隐藏侧边栏 |
| `1.1.1205-2001` | 补回搜索栏 |
| `1.1.1205-2009` | 搜索改系统搜索（root）+ 「其他」搬进系统页 + 修 `onCreatePreferences` 钩子 |
| `1.1.1205-2021` | 新增「横屏也用单栏」 |
| `1.1.1205-2031` | 工具箱 App 界面退回卡片风 |
| `1.1.1205-2103` | 系统搜索页带上透明 / 浅色 extra（当前） |

### 踩坑记录（给下次省时间）

- **`XposedHelpers.findAndHookMethod` 只认本类声明的方法**，父类上的方法要按父类去钩，
  或者在子类里找它自己声明的方法（如 `onCreate`）。
- **`am start -a android.settings.SETTINGS` 会直接落到 `.ZybSettings`**，组件名判据不成立；
  验证主页改造必须用 `am start -n com.android.settings/.Settings`（alias）。
- **搜索 Activity 不可导出**：shell / 普通 App 直接 `am start` 报
  `SecurityException: not exported from uid 10107`；root 可以，且是独立 task。
- **模块 prefs 写不进磁盘**（`/data/misc/apexdata/.../prefs/` 目录不可写，SELinux 拒绝），
  所以开关状态以 `Settings.System` 的 `se_*` 镜像为准，写入靠 `su -c settings put system`。
- **`com.android.settings.intelligence` 读不到模块的 ConfigProvider**
  （`Unknown authority com.zyb.settingsenhance.config`），那边读配置只能靠 `se_*` 镜像键，
  读不到就走默认值。
- adb 在 `D:/AndroidSDK/platform-tools/adb.exe`，不在 PATH 里。

---

## 1.1.1204 及更早

- 侧边栏重排 / 补齐 AOSP 入口 / 图标换原生 / 透明背景 / 浅色模式 / 亚克力 / 锁屏定制 /
  快捷设置面板翻页与圆点 / 电池·存储·位置信息闪退修复 / 关于本机头像修复 等，
  细节见 `README.md`。
