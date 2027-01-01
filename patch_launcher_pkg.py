from pathlib import Path
p = Path('C:/Users/35612/WorkBuddy AI/2026-11-28-16-31-56/SettingsEnhance/src/com/zyb/padtoolbox/LauncherHook.java')
s = p.read_text(encoding='utf-8')

old = '    private static final String PKG = "com.android.launcher3";\n'
new = '''    private static final String PKG = "com.android.launcher3";

    /**
     * 宿主桌面的 applicationId（资源包名）。
     *
     * <p>原版是 {@code com.android.launcher3}，改包名共存版是
     * {@code com.zyb.pad.launcher3}。Resources.getIdentifier 的第三个参数必须传
     * 宿主自己的包名，否则在共存版里所有 R.id / R.layout / R.drawable 都查不到
     * （返回 0，多任务动作栏和浮层隐藏会静默失效）。
     */
    private static volatile String sResPkg = PKG;
'''
assert old in s
s = s.replace(old, new, 1)

old = '''    public static void install(ClassLoader cl) {
        hookLauncherOrientation(cl);'''
new = '''    public static void install(ClassLoader cl) {
        install(cl, PKG);
    }

    /** hostPkg 传 LoadPackageParam.packageName，兼容原版与改包名共存版。 */
    public static void install(ClassLoader cl, String hostPkg) {
        if (hostPkg != null && !hostPkg.isEmpty()) {
            sResPkg = hostPkg;
        }
        hookLauncherOrientation(cl);'''
assert old in s
s = s.replace(old, new, 1)

for lit in ['"system_shortcut", "layout", PKG',
            '"deep_shortcuts_container", "id", PKG',
            'idName, "id", PKG',
            '"action_buttons", "id", PKG',
            'iconName, "drawable", PKG',
            'name, "id", PKG']:
    assert lit in s, lit
    s = s.replace(lit, lit.replace('PKG', 'sResPkg'))

old = '"id", "com.android.launcher3");'
print('literal res lookups:', s.count(old))
s = s.replace(old, '"id", sResPkg);')

p.write_text(s, encoding='utf-8')
print('done; remaining literal res package:', s.count('"com.android.launcher3"'))
