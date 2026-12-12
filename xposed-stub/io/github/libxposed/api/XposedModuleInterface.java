/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.libxposed.api;

/**
 * 模块生命周期回调。
 *
 * <p>编译期 stub，运行时由 LSPosed 提供实现。
 *
 * <p>和老的 {@code IXposedHookLoadPackage} 对应关系：
 * <pre>
 * handleLoadPackage(lpparam)   →  onPackageReady(param)
 *                                 （lpparam.packageName  → param.getPackageName()
 *                                  lpparam.classLoader  → param.getClassLoader()）
 * </pre>
 * 区别是 {@code processName} 不在 {@code onPackageReady} 里，
 * 它属于 {@link ModuleLoadedParam}，一个进程只回调一次。
 */
@SuppressWarnings("unused")
public interface XposedModuleInterface {

    /** 模块被加载进某个进程时回调一次。 */
    interface ModuleLoadedParam {

        boolean isSystemServer();

        String getProcessName();
    }

    interface PackageLoadedParam {

        String getPackageName();

        android.content.pm.ApplicationInfo getApplicationInfo();

        boolean isFirstPackage();

        ClassLoader getDefaultClassLoader();
    }

    interface PackageReadyParam extends PackageLoadedParam {

        ClassLoader getClassLoader();

        android.app.AppComponentFactory getAppComponentFactory();
    }

    interface SystemServerStartingParam {

        ClassLoader getClassLoader();
    }

    default void onModuleLoaded(ModuleLoadedParam param) {
    }

    default void onPackageLoaded(PackageLoadedParam param) {
    }

    default void onPackageReady(PackageReadyParam param) {
    }

    default void onSystemServerStarting(SystemServerStartingParam param) {
    }
}
