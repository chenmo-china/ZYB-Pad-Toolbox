from pathlib import Path
p = Path('C:/Users/35612/WorkBuddy AI/2026-11-28-16-31-56/SettingsEnhance/src/com/zyb/padtoolbox/MainActivity.java')
s = p.read_text(encoding='utf-8')

old = '''        pills.addView(quickPill("重启桌面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                restartProcess("com.android.launcher3", "桌面", null);
            }
        }), pillLp(0));'''
new = '''        pills.addView(quickPill("重启桌面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 同时支持原版 com.android.launcher3 与改包名共存版 com.zyb.pad.launcher3：
                // 优先重启当前默认 HOME；两个都不是默认时按共存版处理（实验主要跑它）。
                String home = defaultHomePackage();
                String target = ("com.android.launcher3".equals(home)
                        || "com.zyb.pad.launcher3".equals(home))
                        ? home : "com.zyb.pad.launcher3";
                restartProcess(target, "桌面", null);
            }
        }), pillLp(0));'''
assert old in s
s = s.replace(old, new, 1)

# add helper before restartProcess
old = '''    private void restartProcess(final String pkg, final String label, final String extra) {'''
new = '''    /** 当前默认桌面（HOME）的包名，拿不到返回 null。 */
    private String defaultHomePackage() {
        try {
            android.content.Intent home = new android.content.Intent(
                    android.content.Intent.ACTION_MAIN);
            home.addCategory(android.content.Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(
                    home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void restartProcess(final String pkg, final String label, final String extra) {'''
assert old in s
s = s.replace(old, new, 1)

old = '''        container.addView(newHint("这两项跑在桌面进程（com.android.launcher3）里，"
                + "需要在 LSPosed 作用域里勾选「桌面」，然后重启一次桌面进程才生效。"
                + "用 root 重启桌面的命令：am force-stop com.android.launcher3"));'''
new = '''        container.addView(newHint("这两项跑在桌面进程里（原版 com.android.launcher3 / "
                + "改包名共存版 com.zyb.pad.launcher3），需要在 LSPosed 作用域里勾选对应桌面，"
                + "然后重启一次桌面进程才生效。"
                + "也可用 root 重启：am force-stop <桌面包名>"));'''
assert old in s
s = s.replace(old, new, 1)

old = '''        container.addView(newHint("动画倍率和三个开关都是独立读的："
                + "打开应用 / 打开多任务跑在桌面进程（com.android.launcher3），"
                + "分屏跑在 SystemUI 进程。改完要重启对应进程才生效。"));'''
new = '''        container.addView(newHint("动画倍率和三个开关都是独立读的："
                + "打开应用 / 打开多任务跑在桌面进程（原版 com.android.launcher3 / "
                + "共存版 com.zyb.pad.launcher3），分屏跑在 SystemUI 进程。"
                + "改完要重启对应进程才生效。"));'''
assert old in s
s = s.replace(old, new, 1)

p.write_text(s, encoding='utf-8')
print('MainActivity patched')
