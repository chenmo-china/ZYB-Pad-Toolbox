/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.libxposed.api;

/**
 * libxposed 的模块接口。
 *
 * <p><b>这是编译期 stub，不会打进 APK。</b> build.sh 把它单独编到 {@code build/stub}，
 * 只作为 R8 的 {@code --lib} 参考；运行时由 LSPosed 提供真实实现。
 * 所以这里只保留本模块用得到的签名，方法体全部为空。
 *
 * <p>和老 {@code de.robv.android.xposed.XposedBridge} 的区别：
 * <ul>
 *   <li>钩子是<b>单入口</b> {@code intercept(Chain)}，没有 before/after 两段</li>
 *   <li>参数列表 {@code getArgs()} 返回<b>不可变</b> List，改参数要
 *       {@code proceed(newArgs[])} 重新进入</li>
 *   <li>想跳过原方法直接 {@code return}，没有 {@code setResult}</li>
 * </ul>
 */
@SuppressWarnings("unused")
public interface XposedInterface {

    int API_101 = 101;

    int API_102 = 102;

    int LIB_API = API_102;

    int PRIORITY_DEFAULT = 50;

    int PRIORITY_LOWEST = Integer.MIN_VALUE;

    int PRIORITY_HIGHEST = Integer.MAX_VALUE;

    HookBuilder hook(java.lang.reflect.Executable origin);

    HookBuilder hookClassInitializer(Class<?> origin);

    boolean deoptimize(java.lang.reflect.Executable executable);

    void log(int priority, String tag, String msg);

    void log(int priority, String tag, String msg, Throwable tr);

    /** 钩子链上下文。一次调用链共享一个 Chain。 */
    interface Chain {

        java.lang.reflect.Executable getExecutable();

        Object getThisObject();

        java.util.List<Object> getArgs();

        Object getArg(int index);

        Object proceed() throws Throwable;

        Object proceed(Object[] args) throws Throwable;

        Object proceedWith(Object thisObject) throws Throwable;

        Object proceedWith(Object thisObject, Object[] args) throws Throwable;
    }

    /** 钩子实现。整个模块只有这一个回调入口。 */
    interface Hooker {

        Object intercept(Chain chain) throws Throwable;
    }

    interface HookBuilder {

        HookBuilder setPriority(int priority);

        HookBuilder setExceptionMode(ExceptionMode mode);

        HookHandle intercept(Hooker hooker);
    }

    interface HookHandle {

        java.lang.reflect.Executable getExecutable();

        void unhook();

        String getId();
    }

    enum ExceptionMode {
        DEFAULT,
        PROTECTIVE,
        PASSTHROUGH,
    }
}
