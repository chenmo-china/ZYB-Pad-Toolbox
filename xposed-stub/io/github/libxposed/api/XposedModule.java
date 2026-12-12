/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.libxposed.api;

/**
 * 模块入口基类。
 *
 * <p>编译期 stub。真实实现在 LSPosed 里，负责把 {@code java_init.list} 里登记的类
 * 实例化，并按生命周期回调 {@code onModuleLoaded} / {@code onPackageReady} /
 * {@code onSystemServerStarting}。
 *
 * <p>继承它之后，模块里就能直接用 {@code hook(...)} 和 {@code log(...)}，
 * 不再需要静态的 {@code XposedBridge}。
 */
@SuppressWarnings("unused")
public abstract class XposedModule extends XposedInterfaceWrapper
        implements XposedModuleInterface {
}
