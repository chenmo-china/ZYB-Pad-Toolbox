/* SPDX-License-Identifier: GPL-3.0-or-later */
package de.robv.android.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * 老 Xposed 的反射工具 —— <b>本工程自实现，底层转给 libxposed</b>。
 *
 * <p>保留它的理由和 {@link XC_MethodHook} 一样：模块里有 300 多处调用
 * （{@code callMethod} 151、{@code findAndHookMethod} 113、{@code getObjectField} 58…），
 * 全部改成 libxposed 风格等于把整个模块重写一遍。这里保持签名不变，
 * 内部换成纯反射 + {@code XposedInterface.hook()}。
 *
 * <p><b>纯反射</b>的意思是：除了 {@code hook()}，其他一切都走
 * {@code java.lang.reflect}，不依赖框架的任何实现。这样即使 LSPosed 换了内部结构，
 * 读字段 / 调方法这些也永远不会失效。
 *
 * <p>三个容易踩的坑，这里都处理了：
 * <ol>
 *   <li><b>基本类型匹配</b>：{@code callMethod(obj, "setGridProgress", 1f)} 传的是
 *       装箱的 {@code Float}，而形参是 {@code float}。按 {@code Float.class}
 *       精确找会 {@code NoSuchMethodError}，必须做基本类型兼容判断。</li>
 *   <li><b>字段在父类</b>：{@code mFocusedTaskId} 这类字段经常定义在基类上，
 *       只查 {@code getDeclaredField} 找不到，要沿继承链往上走。</li>
 *   <li><b>私有成员</b>：系统里的方法/字段绝大多数是 private，必须先
 *       {@code setAccessible(true)}。</li>
 * </ol>
 */
public final class XposedHelpers {

    private XposedHelpers() {
    }

    // ================================================================ 找类

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        Class<?> c = findClassIfExists(className, classLoader);
        if (c == null) {
            throw new ClassNotFoundError(className);
        }
        return c;
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        if (className == null) {
            return null;
        }
        // 已经是数组/基本类型的描述符就直接认
        try {
            return Class.forName(className, false, classLoader);
        } catch (Throwable ignored) {
        }
        try {
            return Class.forName(className);
        } catch (Throwable ignored) {
        }
        try {
            return Class.forName(className, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 老 API 在找不到类时抛的异常类型（继承 Error，不是 Exception）。 */
    public static final class ClassNotFoundError extends Error {

        private static final long serialVersionUID = 1L;

        ClassNotFoundError(String className) {
            super("Class not found: " + className);
        }
    }

    // ============================================================== 找方法

    /**
     * 按「名字 + 形参类型」精确找一个方法。
     *
     * <p>{@code parameterTypes} 里允许混 {@code Class} 和 {@code String}
     * （后者是类名），老 API 就是这么设计的，调用点也在用。
     */
    public static Method findMethodExact(Class<?> clazz, String methodName,
            Object... parameterTypes) {
        Class<?>[] types = resolveTypes(clazz, parameterTypes);
        Method m = findMethodExactOrNull(clazz, methodName, types);
        if (m == null) {
            throw new NoSuchMethodError(clazz.getName() + "#" + methodName
                    + Arrays.toString(types));
        }
        m.setAccessible(true);
        return m;
    }

    public static Method findMethodExact(String className, ClassLoader classLoader,
            String methodName, Object... parameterTypes) {
        return findMethodExact(findClass(className, classLoader), methodName, parameterTypes);
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName,
            Object... parameterTypes) {
        Class<?>[] types = resolveTypes(clazz, parameterTypes);
        Method m = findMethodExactOrNull(clazz, methodName, types);
        if (m != null) {
            m.setAccessible(true);
        }
        return m;
    }

    /**
     * 只在**声明类**上找方法，不往父类走。
     *
     * <p>这一点必须和老板 {@code XposedBridge.findMethodExact} 保持一致：
     * 老 API 用的是 {@code clazz.getDeclaredMethod(...)}。
     *
     * <p>之前这里写成「沿继承链往上找」，结果
     * {@code findAndHookMethod(DevelopmentSettingsDashboardFragment, "onCreateView")}
     * 在子类没覆写 {@code onCreateView} 时会挂到公共基类
     * （{@code PreferenceFragmentCompat}）上——于是**所有** Fragment 的
     * onCreateView 都被 hook，主页也被当成开发者选项去 show SwitchBar，
     * 主页顶上就永久挂着那条「使用"无线调试"」。
     *
     * <p>hook 一个方法必须精确落在它自己的声明类上。往父类找等于把作用域
     * 放大到全部子类，是语义错误，不是便利。
     *
     * <p>{@code callMethod} 那边走的是 {@link #findMethodBestMatch}，仍然
     * 沿继承链找——那是调用语义，和 hook 语义不同，两者不能混。
     */
    private static Method findMethodExactOrNull(Class<?> clazz, String name, Class<?>[] types) {
        try {
            return clazz.getDeclaredMethod(name, types);
        } catch (NoSuchMethodException ignored) {
        }
        return null;
    }

    private static Class<?>[] resolveTypes(Class<?> owner, Object[] raw) {
        if (raw == null) {
            return new Class<?>[0];
        }
        Class<?>[] out = new Class<?>[raw.length];
        for (int i = 0; i < raw.length; i++) {
            Object o = raw[i];
            if (o instanceof Class) {
                out[i] = (Class<?>) o;
            } else if (o instanceof String) {
                out[i] = findClass((String) o, owner == null ? null : owner.getClassLoader());
            } else {
                throw new IllegalArgumentException("parameter type must be Class or String, got "
                        + (o == null ? "null" : o.getClass().getName()));
            }
        }
        return out;
    }

    private static Set<Class<?>> allInterfaces(Class<?> clazz) {
        Set<Class<?>> out = new LinkedHashSet<>();
        collectInterfaces(clazz, out);
        return out;
    }

    private static void collectInterfaces(Class<?> clazz, Set<Class<?>> out) {
        if (clazz == null) {
            return;
        }
        for (Class<?> i : clazz.getInterfaces()) {
            if (out.add(i)) {
                collectInterfaces(i, out);
            }
        }
        collectInterfaces(clazz.getSuperclass(), out);
    }

    // ============================================================== 找字段

    public static Field findField(Class<?> clazz, String fieldName) {
        Field f = findFieldOrNull(clazz, fieldName);
        if (f == null) {
            throw new NoSuchFieldError(clazz.getName() + "#" + fieldName);
        }
        f.setAccessible(true);
        return f;
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        Field f = findFieldOrNull(clazz, fieldName);
        if (f != null) {
            f.setAccessible(true);
        }
        return f;
    }

    private static Field findFieldOrNull(Class<?> clazz, String name) {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Class<?> i : allInterfaces(clazz)) {
            try {
                return i.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    // ========================================================== 字段读写

    public static Object getObjectField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).get(obj);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
        try {
            findField(obj.getClass(), fieldName).set(obj, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int getIntField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getInt(obj);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setIntField(Object obj, String fieldName, int value) {
        try {
            findField(obj.getClass(), fieldName).setInt(obj, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long getLongField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getLong(obj);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setLongField(Object obj, String fieldName, long value) {
        try {
            findField(obj.getClass(), fieldName).setLong(obj, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static float getFloatField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getFloat(obj);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setFloatField(Object obj, String fieldName, float value) {
        try {
            findField(obj.getClass(), fieldName).setFloat(obj, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean getBooleanField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getBoolean(obj);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setBooleanField(Object obj, String fieldName, boolean value) {
        try {
            findField(obj.getClass(), fieldName).setBoolean(obj, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static Object getStaticObjectField(Class<?> clazz, String fieldName) {
        try {
            return findField(clazz, fieldName).get(null);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setStaticObjectField(Class<?> clazz, String fieldName, Object value) {
        try {
            findField(clazz, fieldName).set(null, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int getStaticIntField(Class<?> clazz, String fieldName) {
        try {
            return findField(clazz, fieldName).getInt(null);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setStaticIntField(Class<?> clazz, String fieldName, int value) {
        try {
            findField(clazz, fieldName).setInt(null, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean getStaticBooleanField(Class<?> clazz, String fieldName) {
        try {
            return findField(clazz, fieldName).getBoolean(null);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ========================================================== 调方法

    public static Object callMethod(Object obj, String methodName, Object... args) {
        return callMethod(obj, methodName, null, args);
    }

    /**
     * 调实例方法。
     *
     * <p>{@code parameterTypes} 为 null 时走 best-match：按参数个数 + 兼容性挑一个。
     * 兼容性判断包含<b>基本类型/包装类型</b>互认 —— 这是老 API 的行为，
     * 也是模块里 {@code callMethod(obj, "setGridProgress", 1f)} 能工作的前提。
     */
    public static Object callMethod(Object obj, String methodName, Class<?>[] parameterTypes,
            Object... args) {
        if (obj == null) {
            throw new NullPointerException("callMethod target is null: " + methodName);
        }
        Method m = parameterTypes != null
                ? findMethodExact(obj.getClass(), methodName, (Object[]) parameterTypes)
                : findMethodBestMatch(obj.getClass(), methodName, args);
        return invokeMember(m, obj, args);
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        return callStaticMethod(clazz, methodName, null, args);
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName,
            Class<?>[] parameterTypes, Object... args) {
        Method m = parameterTypes != null
                ? findMethodExact(clazz, methodName, (Object[]) parameterTypes)
                : findMethodBestMatch(clazz, methodName, args);
        return invokeMember(m, null, args);
    }

    /** 构造器：{@code newInstance(Class, args...)}，best-match 挑构造器。 */
    public static Object newInstance(Class<?> clazz, Object... args) {
        Constructor<?> ctor = findConstructorBestMatch(clazz, args);
        try {
            return ctor.newInstance(args);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** 内部用：真正执行一次反射调用，并把 InvocationTargetException 拆开。 */
    static Object invokeMember(Member member, Object thisObject, Object[] args) {
        try {
            if (member instanceof Method) {
                return ((Method) member).invoke(thisObject, args);
            }
            if (member instanceof Constructor) {
                return ((Constructor<?>) member).newInstance(args);
            }
            throw new IllegalArgumentException("not invocable: " + member);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ------------------------------------------------------- best-match 逻辑

    private static Method findMethodBestMatch(Class<?> clazz, String name, Object[] args) {
        Object[] safe = args == null ? new Object[0] : args;
        // 第一轮：参数个数和类型都严格兼容
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                if (parametersMatch(m.getParameterTypes(), safe)) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        // 第二轮：忽略参数个数（可变参数方法）
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length > 0 && p[p.length - 1].isArray()) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        // 第三轮：接口
        for (Class<?> i : allInterfaces(clazz)) {
            for (Method m : i.getDeclaredMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                if (parametersMatch(m.getParameterTypes(), safe)) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        throw new NoSuchMethodError(clazz.getName() + "#" + name
                + "(" + describeArgs(safe) + ")");
    }

    private static Constructor<?> findConstructorBestMatch(Class<?> clazz, Object[] args) {
        Object[] safe = args == null ? new Object[0] : args;
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            if (parametersMatch(c.getParameterTypes(), safe)) {
                c.setAccessible(true);
                return c;
            }
        }
        throw new NoSuchMethodError(clazz.getName() + ".<init>(" + describeArgs(safe) + ")");
    }

    /** 实参能不能喂给这组形参。 */
    private static boolean parametersMatch(Class<?>[] params, Object[] args) {
        if (params.length != args.length) {
            return false;
        }
        for (int i = 0; i < params.length; i++) {
            if (!singleMatches(params[i], args[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * 单个参数的类型兼容判断。
     *
     * <p>关键在基本类型：{@code Float} 能喂 {@code float}，反之亦然。
     * 少了这一段，模块里所有「传装箱值调原始类型方法」的地方都会 NoSuchMethodError。
     */
    private static boolean singleMatches(Class<?> param, Object arg) {
        if (arg == null) {
            return !param.isPrimitive();
        }
        Class<?> a = arg.getClass();
        if (param.isPrimitive()) {
            return boxOf(param) == a;
        }
        if (param.isAssignableFrom(a)) {
            return true;
        }
        // 形参是包装类型、实参是基本类型的情况（反射里少见，但兜一下）
        return param == boxOf(a);
    }

    private static Class<?> boxOf(Class<?> c) {
        if (c == int.class) {
            return Integer.class;
        }
        if (c == long.class) {
            return Long.class;
        }
        if (c == boolean.class) {
            return Boolean.class;
        }
        if (c == float.class) {
            return Float.class;
        }
        if (c == double.class) {
            return Double.class;
        }
        if (c == short.class) {
            return Short.class;
        }
        if (c == byte.class) {
            return Byte.class;
        }
        if (c == char.class) {
            return Character.class;
        }
        if (c == void.class) {
            return Void.class;
        }
        return c;
    }

    private static String describeArgs(Object[] args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(args[i] == null ? "null" : args[i].getClass().getSimpleName());
        }
        return sb.toString();
    }

    // ============================================================== 挂钩

    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName,
            Object... parameterTypesAndCallback) {
        Method m = findMethodExact(clazz, methodName, stripCallback(parameterTypesAndCallback));
        return hookMethodInternal(m, callbackOf(parameterTypesAndCallback));
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className,
            ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        return findAndHookMethod(findClass(className, classLoader), methodName,
                parameterTypesAndCallback);
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(Class<?> clazz,
            Object... parameterTypesAndCallback) {
        Class<?>[] types = resolveTypes(clazz, stripCallback(parameterTypesAndCallback));
        Constructor<?> ctor = findConstructorExact(clazz, types);
        return hookMethodInternal(ctor, callbackOf(parameterTypesAndCallback));
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(String className,
            ClassLoader classLoader, Object... parameterTypesAndCallback) {
        return findAndHookConstructor(findClass(className, classLoader),
                parameterTypesAndCallback);
    }

    private static Constructor<?> findConstructorExact(Class<?> clazz, Class<?>[] types) {
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            if (Arrays.equals(c.getParameterTypes(), types)) {
                c.setAccessible(true);
                return c;
            }
        }
        throw new NoSuchMethodError(clazz.getName() + ".<init>" + Arrays.toString(types));
    }

    private static Object[] stripCallback(Object[] all) {
        if (all == null || all.length == 0) {
            return new Object[0];
        }
        return Arrays.copyOf(all, all.length - 1);
    }

    private static XC_MethodHook callbackOf(Object[] all) {
        if (all == null || all.length == 0) {
            throw new IllegalArgumentException("missing XC_MethodHook callback");
        }
        Object last = all[all.length - 1];
        if (!(last instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("last argument must be XC_MethodHook, got "
                    + (last == null ? "null" : last.getClass().getName()));
        }
        return (XC_MethodHook) last;
    }

    static XC_MethodHook.Unhook hookMethodInternal(Member member, XC_MethodHook callback) {
        if (member == null) {
            throw new NullPointerException("hook target is null");
        }
        XposedInterface module = XposedBridge.module();
        if (module == null) {
            throw new IllegalStateException(
                    "libxposed module not attached yet (XposedBridge.setModule not called)");
        }
        if (!(member instanceof Executable)) {
            throw new IllegalArgumentException("not executable: " + member);
        }
        Executable executable = (Executable) member;
        try {
            executable.setAccessible(true);
        } catch (Throwable ignored) {
        }
        XposedInterface.HookHandle handle = module.hook(executable)
                .intercept(new HookerAdapter(callback));
        return new XC_MethodHook.Unhook(handle);
    }

    static XC_MethodHook.Unhook hookAllMethodsInternal(Class<?> clazz, String methodName,
            XC_MethodHook callback) {
        XC_MethodHook.Unhook last = null;
        int hooked = 0;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(methodName) || Modifier.isAbstract(m.getModifiers())) {
                    continue;
                }
                last = hookMethodInternal(m, callback);
                hooked++;
            }
        }
        if (hooked == 0) {
            throw new NoSuchMethodError(clazz.getName() + "#" + methodName);
        }
        return last;
    }

    static Set<XC_MethodHook.Unhook> hookAllConstructorsInternal(Class<?> clazz,
            XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> out = new LinkedHashSet<>();
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            out.add(hookMethodInternal(c, callback));
        }
        return out;
    }

    /**
     * 把 {@link XC_MethodHook} 的两段式回调翻译成 libxposed 的单入口。
     *
     * <p>核心是三个语义转换：
     * <table border="1">
     *   <tr><th>老 API</th><th>libxposed</th></tr>
     *   <tr><td>before 里改 {@code param.args[i]}</td>
     *       <td>{@code chain.proceed(newArgs)} 重新进入</td></tr>
     *   <tr><td>before 里 {@code setResult(x)}</td>
     *       <td>直接 {@code return x}，不 proceed</td></tr>
     *   <tr><td>after 里 {@code setResult(x)}</td>
     *       <td>proceed 之后改写返回值</td></tr>
     * </table>
     *
     * <p>参数有没有被改，靠「before 之前的快照」和「before 之后的数组」比对 ——
     * 因为现有代码是直接写 {@code param.args[0] = ...}，没有 setter 可以拦截。
     */
    private static final class HookerAdapter implements XposedInterface.Hooker {

        private final XC_MethodHook callback;

        HookerAdapter(XC_MethodHook callback) {
            this.callback = callback;
        }

        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
            param.thisObject = chain.getThisObject();
            param.method = chain.getExecutable();
            param.args = chain.getArgs().toArray();
            Object[] snapshot = param.args.clone();

            callback.beforeHookedMethod(param);
            if (param.isReturnEarly()) {
                if (param.hasThrowable()) {
                    throw param.getThrowable();
                }
                return param.getResult();
            }

            Object result;
            if (Arrays.equals(snapshot, param.args)) {
                result = chain.proceed();
            } else {
                // 参数被改了，带着新参数重新进入调用链
                result = chain.proceed(param.args);
            }

            // 进入 after 阶段：先把 before 留下的定案标记清掉，
            // 再把真实返回值放进去让 after 能读到。
            param.resetResult();
            param.putResult(result);
            callback.afterHookedMethod(param);
            if (param.isReturnEarly()) {
                if (param.hasThrowable()) {
                    throw param.getThrowable();
                }
                return param.getResult();
            }
            return result;
        }
    }

    // ------------------------------------------------------------ 异常处理

    /** 把反射包出来的 InvocationTargetException 剥掉，让上层看到真实异常。 */
    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof InvocationTargetException) {
            Throwable cause = ((InvocationTargetException) t).getCause();
            if (cause != null) {
                t = cause;
            }
        }
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        return new RuntimeException(t);
    }
}
