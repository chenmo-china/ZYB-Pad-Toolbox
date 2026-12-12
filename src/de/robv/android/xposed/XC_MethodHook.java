/* SPDX-License-Identifier: GPL-3.0-or-later */
package de.robv.android.xposed;

import java.lang.reflect.Member;

import io.github.libxposed.api.XposedInterface;

/**
 * 老 Xposed 的钩子基类 —— <b>本工程自实现，不是框架提供的</b>。
 *
 * <p>为什么留着它：模块里有 104 个 {@code SafeHook} 子类，每个都按
 * {@code beforeHookedMethod} / {@code afterHookedMethod} 两段写逻辑。
 * libxposed 只有单入口 {@code intercept(Chain)}，直接迁移等于把 104 处回调全部重写，
 * 而且「before 改参数 / after 改返回值」这种最自然的表达会变得很别扭。
 *
 * <p>所以这里做一层<b>语义适配</b>：
 * <pre>
 * libxposed: Hooker.intercept(Chain)
 *              ↓ 包装
 * 老 API:     beforeHookedMethod(param) → chain.proceed() → afterHookedMethod(param)
 * </pre>
 * 子类代码一行都不用改，{@link MethodHookParam} 的字段名和方法名也和老 API 完全一致。
 *
 * <p>唯一的实现差异在 {@code setResult}：老 API 是「写进 param 的槽位」，
 * 这里要翻译成 libxposed 的「直接 return，不调 proceed」。
 * 翻译发生在 {@code XposedHelpers.HookerAdapter} 里。
 */
public abstract class XC_MethodHook {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    /**
     * 钩子上下文。字段名刻意和老 Xposed 保持一致 —— 现有代码里到处是
     * {@code param.thisObject} / {@code param.args[i]} / {@code param.method}。
     */
    public static final class MethodHookParam {

        /** 被钩方法的 this；静态方法是 null。 */
        public Object thisObject;

        /** 参数数组。before 里可以就地改，改完会带着新参数重新进入调用链。 */
        public Object[] args;

        /** 被钩的方法或构造器。 */
        public Member method;

        private Object result;

        /** 是否已经「定案」—— 一旦置位就不再 proceed，直接返回 {@link #result}。 */
        private boolean returnEarly;

        private Throwable throwable;

        public Object getResult() {
            return result;
        }

        /**
         * 设定返回值。
         *
         * <p>在 before 里调 = 跳过原方法直接返回；在 after 里调 = 改掉原返回值。
         * 两种语义都由 {@link #returnEarly} 统一表达，适配器据此决定要不要 proceed。
         */
        public void setResult(Object result) {
            this.result = result;
            this.returnEarly = true;
            this.throwable = null;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        /** 让原方法抛出指定异常。 */
        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            this.result = null;
            this.returnEarly = true;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) {
                throw throwable;
            }
            return result;
        }

        /** 适配器内部用：判断要不要跳过原方法。 */
        boolean isReturnEarly() {
            return returnEarly;
        }

        /** 适配器内部用：把 proceed 的真实返回值塞进来，供 after 阶段读取。 */
        void putResult(Object value) {
            this.result = value;
        }

        void resetResult() {
            this.result = null;
            this.returnEarly = false;
            this.throwable = null;
        }
    }

    /** 卸载句柄，语义对齐老 API 的 {@code XC_MethodHook.Unhook}。 */
    public static final class Unhook {

        private final XposedInterface.HookHandle handle;

        Unhook(XposedInterface.HookHandle handle) {
            this.handle = handle;
        }

        public Member getHookedMethod() {
            return handle.getExecutable();
        }

        public void unhook() {
            handle.unhook();
        }
    }
}
