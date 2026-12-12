package com.zyb.settingsenhance;

import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import de.robv.android.xposed.XposedHelpers;

/**
 * 无障碍悬浮菜单（Android 14 从 SystemUI 拆出来的独立 APK）的<b>探测</b>。
 *
 * <p>这个菜单不是 Activity，是 {@code AccessibilityMenuService} 通过
 * {@code WindowManager.addView(..., type = 2032 /* TYPE_ACCESSIBILITY_OVERLAY *\/)} 挂的窗口，
 * 所以 {@link ThemeApplier} 那套 {@code Activity.onCreate/onResume} 钩子根本进不去。
 *
 * <p>它的视图是这样造出来的（{@code A11yMenuOverlayLayout.configureLayout}）：
 * <pre>
 * Context ctx = service.createDisplayContext(display).createWindowContext(2032, null);
 * mLayout = new FrameLayout(ctx);                       // 只用来当窗口容器
 * LayoutInflater.from(service).inflate(R.layout.a11y_menu_overlay, mLayout);
 * </pre>
 * 注意最后一句：<b>inflate 用的是 service 的 Context，不是那个 window Context</b>。
 * 也就是说主题取的是清单里 application 的 theme，我们没法靠换 Context 改色。
 * 要改只能拿到视图树之后自己刷。
 *
 * <p>问题是我没有 A14 真机，也看不到那个布局长什么样。所以这里<b>只探测、不改样式</b>：
 * 把视图树的类名 / id / 背景 / 文字颜色打进日志，等真实用户的 logcat 回来，
 * 再照着日志写刷色逻辑。先落一个钩子不改行为，比拍脑袋改一通安全得多。
 */
final class A11yMenuProbe {

    private static final String CLS_OVERLAY =
            "com.android.systemui.accessibility.accessibilitymenu.view.A11yMenuOverlayLayout";

    private A11yMenuProbe() {
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> overlay = XposedHelpers.findClass(CLS_OVERLAY, cl);
            XposedHelpers.findAndHookMethod(overlay, "configureLayout", int.class, new SafeHook() {
                @Override
                protected void safeAfter(MethodHookParam param) {
                    Object root = param.getResult();
                    if (!(root instanceof ViewGroup)) {
                        return;
                    }
                    SafeHook.log("a11y overlay tree begin");
                    dump((ViewGroup) root, 0);
                    SafeHook.log("a11y overlay tree end");
                }
            });
            SafeHook.log("a11y overlay probe installed");
        } catch (Throwable t) {
            // 没有这个方法（A12 上是 SystemUI 里的老实现）就静默跳过
            SafeHook.log("a11y overlay probe skipped: " + t.getClass().getSimpleName());
        }
    }

    private static void dump(ViewGroup group, int depth) {
        if (depth > 3) {
            return;
        }
        int count;
        try {
            count = group.getChildCount();
        } catch (Throwable t) {
            return;
        }
        for (int i = 0; i < count; i++) {
            View child;
            try {
                child = group.getChildAt(i);
            } catch (Throwable t) {
                return;
            }
            if (child == null) {
                continue;
            }
            SafeHook.log("  " + pad(depth) + describe(child));
            if (child instanceof ViewGroup) {
                dump((ViewGroup) child, depth + 1);
            }
        }
    }

    private static String pad(int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        return sb.toString();
    }

    private static String describe(View v) {
        StringBuilder sb = new StringBuilder();
        sb.append(v.getClass().getSimpleName());
        try {
            int id = v.getId();
            if (id != 0) {
                String name = v.getResources().getResourceEntryName(id);
                sb.append("#").append(name);
            }
        } catch (Throwable ignored) {
        }
        sb.append(" bg=").append(bg(v.getBackground()));
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            sb.append(" text=").append(Integer.toHexString(tv.getCurrentTextColor()));
        }
        sb.append(" vis=").append(v.getVisibility());
        try {
            sb.append(" ctx=").append(v.getContext().getPackageName());
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String bg(Drawable d) {
        if (d == null) {
            return "null";
        }
        try {
            return d.getClass().getSimpleName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
