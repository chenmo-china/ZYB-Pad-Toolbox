/* SPDX-License-Identifier: GPL-3.0-or-later */
package de.robv.android.xposed;

/**
 * 取当前进程的 {@code Application} —— <b>本工程自实现</b>。
 *
 * <p>老 Xposed 里这是框架注入的；迁到 libxposed 之后框架不再提供，
 * 所以这里直接用 {@code ActivityThread} 的公开静态方法拿。
 *
 * <p>返回类型故意保持 {@code Object}：调用点（{@code Integrity}、{@code FreeformHook}）
 * 都是先判空再强转成 {@code Context}，这里改成 {@code Application} 反而要改调用点。
 */
public final class AndroidAppHelper {

    private AndroidAppHelper() {
    }

    public static Object currentApplication() {
        // 优先 currentApplication()：ActivityThread 已经 attach 过才会返回非 null
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app != null) {
                return app;
            }
            // 退路：currentActivityThread().getApplication()
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                return at.getMethod("getApplication").invoke(thread);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
