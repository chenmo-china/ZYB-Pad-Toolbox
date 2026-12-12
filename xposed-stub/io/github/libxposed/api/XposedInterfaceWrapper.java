/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.libxposed.api;

/**
 * {@link XposedInterface} 的默认实现载体。
 *
 * <p><b>编译期 stub。</b>运行时 LSPosed 会把 {@code hook()} / {@code log()} 的真实实现
 * 注入进来；这里给出一组空实现只是为了让 {@code XposedModule} 的具体子类能通过编译。
 *
 * <p>注意：这些空实现<b>绝不会</b>跑在设备上 —— stub 只作为 R8 的 {@code --lib}
 * 参与编译，不进 dex。真机上解析到的始终是 LSPosed 自己那份。
 */
public abstract class XposedInterfaceWrapper implements XposedInterface {

    @Override
    public HookBuilder hook(java.lang.reflect.Executable origin) {
        return null;
    }

    @Override
    public HookBuilder hookClassInitializer(Class<?> origin) {
        return null;
    }

    @Override
    public boolean deoptimize(java.lang.reflect.Executable executable) {
        return false;
    }

    @Override
    public void log(int priority, String tag, String msg) {
    }

    @Override
    public void log(int priority, String tag, String msg, Throwable tr) {
    }
}
