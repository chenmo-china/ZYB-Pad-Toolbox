# 设置增强（SettingsEnhance）

LSPosed / Xposed 模块，作用于作业帮学习机上的 `com.android.settings` 4.0（Android 12，包名仍是 `com.android.settings`）。

## 功能

| 功能 | 实现方式 |
| --- | --- |
| Wi-Fi 上方新增「搜索」侧边栏 | Hook `ZybHeadList.getZybSettingsHeaders()`，在最前面插入一项；点击依次尝试：`SearchFeatureProvider.buildSearchIntent()` → 直接 `startActivity` → **root 下 `am start`** → 仍失败才用模块内置右侧面板 |
| 「锁屏密码」→「安全」并换成原生 | 把该项 `fragmentName` 改为 `com.android.settings.security.SecuritySettings`，标题改用 `security_settings_title`（安全） |
| 新增「无障碍」 | 插入 `com.android.settings.accessibility.AccessibilitySettings` |
| 新增「系统」 | 插入 `com.android.settings.system.SystemDashboardFragment` |
| 新增「开发者选项」 | 插入 `development.DevelopmentSettingsDashboardFragment`，并照抄 ASI 的放行逻辑（见下） |
| 「关于设备」换成原生 | 把 `ZybMyDeviceInfoFragment` 改为 `deviceinfo.aboutphone.MyDeviceInfoFragment`，图标换成 `ic_phone_info` |
| 透明背景 / 浅色模式 / 亚克力 | 全部在模块 App 里开关，Hook 端读取后实时套用到设置界面 |

### 换不了原生页面的条目

本 APK 里没有等价原生 Fragment（或换了会变成空页面），因此只把侧边栏图标换成原生图标：

| 条目 | 原因 | 图标 |
| --- | --- | --- |
| 壁纸 | 原生只有 `WallpaperTypeSettings`（"选择壁纸来源"），本机没有 `SET_WALLPAPER` 解析者，会变空列表 | `ic_settings_wallpaper_white` |
| 功能设置 | 厂商自定义显示功能页 | `ic_settings_display_white` |
| 省电设置 | 本 APK 无 `BatterySaverSettings` | `ic_settings_battery_white` |
| 系统升级 | 厂商 OTA 页，无原生 Fragment | `ic_system_update` |
| 用户手册 | 厂商 WebView | `ic_help` |
| 问题反馈 | 厂商反馈页 | `ic_help` |

### 开发者选项放行（照抄 ASI `DevOptionsHooks`）

- `SystemProperties.getBoolean("sys.allow.development")` 恒为 `true`
  —— `DevelopmentSettingsDashboardFragment.onCreate` 里该值为 false 会直接 `finish()`
- 拦掉把 `sys.allow.development` 写成 `false` 的调用
- `DevelopmentSettingsEnabler.isDevelopmentSettingsEnabled()` 恒为 `true`

## 关键 Hook 点（逆向结果）

- `com.android.settings.zyb.ui.HeadListConstant`
  - `ENTRY_HEADS_RES_ID: int[][]`（16 项，每项 `[标题, 分类, 图标]`）
  - `ENTRY_FRAGMENTS: String[]`（16 个 Fragment 类名）
  - 索引 0 = WLAN，6 = 锁屏密码，12 = 关于设备
- `com.android.settings.zyb.ui.ZybHeadList#getZybSettingsHeaders(Context)`：侧边栏数据的唯一来源
- `com.android.settings.zyb.ui.ZybRecyclerViewAdapter#onBindViewHolder`：原代码把 position 0/1 当成 WLAN/蓝牙显示状态，插入搜索后需要按 Fragment 名重新判断
- `com.android.settings.ZybSettings$4#onItemClick(View,int)`：侧边栏点击
- `com.android.settings.ZybSettings#switchToFragment(String,Bundle,boolean,int,CharSequence)`：右侧内容切换（私有方法，反射调用）
- `com.android.settings.zyb.ui.ZybHeadList#getIndexOfFragment(String,Context)`：高亮索引，插入一项后需要 +1 修正

## 构建

不依赖 Gradle，直接使用 Android Studio 自带的 JDK 与 SDK：

```bash
bash build.sh
```

脚本流程：`aapt2 compile/link → javac(桩 + 模块) → d8 → zipalign → apksigner`，产物 `SettingsEnhance-1.0.apk`。

`xposed-stub/` 里是编译期用的 Xposed API 桩，不会打进 dex（运行时由 LSPosed 提供真实实现）。

## 安装

1. 安装 `SettingsEnhance-1.0.apk`；
2. LSPosed 里启用模块，作用域勾选「设置」（`com.android.settings`）；
3. 强制停止「设置」或重启设备，重新打开设置。

## 已知限制

- 透明/亚克力在 Activity 创建时设置窗口格式，开关后需要退出设置重进一次。
- 「亚克力」依赖系统窗口模糊（`setBackgroundBlurRadius`）。设备不支持时退化为半透明磨砂色，不会崩。
- 浅色模式是运行时给现有视图重新着色（侧边栏、列表、文字、图标），不是切换 App 自带主题——这个 APK 本身只有深色配色。
- 搜索走系统 Settings Suggestions（`com.android.settings.intelligence`）。它的 `SearchActivity` 是 `exported=false`，普通 `startActivity` 会被 AMS 拒掉，所以模块会再用 `su -c am start` 拉一次；Magisk 需要给「设置」授予一次 root 权限。
- 如果 Settings Suggestions 是当普通 App 装的，它拿不到 `READ_SEARCH_INDEXABLES`（signature 权限），搜索界面能打开但可能没有结果；要真正可用需要放到 `/system/priv-app`。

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
