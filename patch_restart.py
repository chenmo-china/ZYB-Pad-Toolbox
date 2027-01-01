from pathlib import Path
p = Path('C:/Users/35612/WorkBuddy AI/2026-11-28-16-31-56/SettingsEnhance/src/com/zyb/padtoolbox/MainActivity.java')
s = p.read_text(encoding='utf-8')
old = '''                // 同时支持原版 com.android.launcher3 与改包名共存版 com.zyb.pad.launcher3：
                // 优先重启当前默认 HOME；两个都不是默认时按共存版处理（实验主要跑它）。
                String home = defaultHomePackage();
                String target = ("com.android.launcher3".equals(home)
                        || "com.zyb.pad.launcher3".equals(home))
                        ? home : "com.zyb.pad.launcher3";
                restartProcess(target, "桌面", null);'''
new = '''                // 同时支持原版 com.android.launcher3 与改包名共存版 com.zyb.pad.launcher3：
                // 装了共存版就重启共存版（实验主用），杀完再把它拉回前台
                // （共存版不是默认 HOME，不会像原版桌面那样被系统自动拉起）；
                // 没装共存版才按原版/默认 HOME 重启。
                if (isPackageInstalled("com.zyb.pad.launcher3")) {
                    restartProcess("com.zyb.pad.launcher3", "桌面",
                            "am start -n com.zyb.pad.launcher3/"
                                    + "com.zuoyebang.iot.pad.launcher.LauncherActivity");
                } else {
                    String home = defaultHomePackage();
                    String target = "com.android.launcher3".equals(home)
                            ? home : "com.android.launcher3";
                    restartProcess(target, "桌面", null);
                }'''
assert old in s
s = s.replace(old, new, 1)

old = '''    /** 当前默认桌面（HOME）的包名，拿不到返回 null。 */'''
new = '''    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前默认桌面（HOME）的包名，拿不到返回 null。 */'''
assert old in s
s = s.replace(old, new, 1)
p.write_text(s, encoding='utf-8')
print('restart pill patched')
