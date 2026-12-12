package com.zyb.settingsenhance;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 所有钩子的唯一基类。
 *
 * <p>存在的理由只有一条：<b>钩子回调里抛出的异常会被 Xposed 抛回宿主方法的调用栈，
 * 直接炸掉宿主进程。</b> 这与 {@code findAndHookMethod} 抛异常（可以被 catch）是两回事。
 * 所以在 {@code beforeHookedMethod} / {@code afterHookedMethod} 里裸奔，
 * 等于给宿主装了个随机崩溃器。
 *
 * <p>这里把两个入口声明成 {@code final} 并强制 try/catch，子类只能覆写
 * {@link #safeBefore} / {@link #safeAfter}。<b>编译器替我们兜底</b>：
 * 以后新增钩子想漏掉 try 都漏不掉。
 *
 * <p>注意：捕获后 <b>绝不</b> 调 {@code param.setResult(...)} 去「补偿」。
 * 宿主方法返回值可能是 int/boolean，塞 null 进去会在宿主侧拆箱 NPE，
 * 那个异常发生在宿主代码里，我们根本 catch 不到。
 * 捕获后什么都不做，宿主方法就按原样执行 —— 这才是真正的「跳过」。
 */
public abstract class SafeHook extends XC_MethodHook {

    /** 同一个失败点只记一次日志，避免循环里刷爆 logcat。 */
    private static final Set<String> LOGGED = Collections.synchronizedSet(new LinkedHashSet<String>());
    private static final int LOG_CAP = 300;

    @Override
    protected final void beforeHookedMethod(MethodHookParam param) {
        try {
            safeBefore(param);
        } catch (Throwable t) {
            logOnce("before", param, t);
        }
    }

    @Override
    protected final void afterHookedMethod(MethodHookParam param) {
        try {
            safeAfter(param);
        } catch (Throwable t) {
            logOnce("after", param, t);
        }
    }

    /** 子类在这里写前置逻辑，随便抛，外面兜着。 */
    protected void safeBefore(MethodHookParam param) throws Throwable {
    }

    /** 子类在这里写后置逻辑，随便抛，外面兜着。 */
    protected void safeAfter(MethodHookParam param) throws Throwable {
    }

    // ---------------------------------------------------------------- 日志

    private static void logOnce(String phase, MethodHookParam param, Throwable t) {
        String key;
        try {
            String m = param == null || param.method == null ? "?" : param.method.toString();
            StackTraceElement[] st = t == null ? null : t.getStackTrace();
            String where = st != null && st.length > 0 ? st[0].toString() : "?";
            key = phase + "|" + m + "|" + (t == null ? "?" : t.getClass().getName()) + "|" + where;
        } catch (Throwable ignored) {
            key = phase + "|?";
        }
        once("hook " + phase + " failed: " + key + " -> " + describe(t));
    }

    /** 同样的消息只打一次，避免在每帧都会走到的路径上刷爆 logcat。 */
    private static void once(String msg) {
        boolean fresh;
        try {
            synchronized (LOGGED) {
                if (LOGGED.size() >= LOG_CAP) {
                    LOGGED.clear();
                }
                fresh = LOGGED.add(msg);
            }
        } catch (Throwable ignored) {
            fresh = true;
        }
        if (fresh) {
            log(msg);
        }
    }

    /** 永远不抛的日志出口。 */
    public static void log(String msg) {
        try {
            XposedBridge.log("SettingsEnhance: " + msg);
        } catch (Throwable ignored) {
            // XposedBridge 都不可用的话，没有任何补救手段了
        }
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "null";
        }
        try {
            String m = t.getMessage();
            return t.getClass().getSimpleName() + (m == null ? "" : (": " + m));
        } catch (Throwable ignored) {
            return t.getClass().getName();
        }
    }

    // --------------------------------------------------------- 结果安全设置

    /**
     * 唯一允许的 {@code param.setResult} 入口。
     *
     * <p>裸调 {@code setResult(null)} 去「跳过」一个返回 {@code int} 的方法，
     * 会让宿主在拆箱时 NPE —— 那个异常发生在宿主代码里，模块的 try/catch 完全看不到。
     * 这里先看真实返回类型：类型不匹配就 <b>放弃设置</b>，让宿主方法按原样跑完。
     * 宁可少改一个行为，也不要给宿主塞一颗雷。
     */
    public static void setResult(MethodHookParam p, Object value) {
        if (p == null) {
            return;
        }
        try {
            Class<?> rt = returnType(p);
            if (rt == void.class) {
                // 构造器 / void 方法：设 result 的语义就是「跳过方法体」
                p.setResult(null);
                return;
            }
            if (value == null) {
                if (rt.isPrimitive()) {
                    once("refuse null result for " + rt.getName() + " " + methodName(p));
                    return;
                }
                p.setResult(null);
                return;
            }
            if (rt.isPrimitive()) {
                if (!primitiveFits(rt, value)) {
                    once("refuse " + value.getClass().getName() + " result for " + rt.getName()
                            + " " + methodName(p));
                    return;
                }
                p.setResult(value);
                return;
            }
            if (!rt.isInstance(value)) {
                once("refuse " + value.getClass().getName() + " result for " + rt.getName()
                        + " " + methodName(p));
                return;
            }
            p.setResult(value);
        } catch (Throwable t) {
            log("setResult guard failed: " + describe(t));
        }
    }

    private static Class<?> returnType(MethodHookParam p) {
        java.lang.reflect.Member m = p.method;
        if (m instanceof java.lang.reflect.Method) {
            Class<?> rt = ((java.lang.reflect.Method) m).getReturnType();
            return rt == null ? Object.class : rt;
        }
        // 构造器没有返回值，按 void 处理
        return void.class;
    }

    private static String methodName(MethodHookParam p) {
        try {
            return p.method == null ? "?" : p.method.toString();
        } catch (Throwable ignored) {
            return "?";
        }
    }

    private static boolean primitiveFits(Class<?> rt, Object v) {
        if (rt == int.class) {
            return v instanceof Integer;
        }
        if (rt == boolean.class) {
            return v instanceof Boolean;
        }
        if (rt == long.class) {
            return v instanceof Long;
        }
        if (rt == float.class) {
            return v instanceof Float;
        }
        if (rt == double.class) {
            return v instanceof Double;
        }
        if (rt == short.class) {
            return v instanceof Short;
        }
        if (rt == byte.class) {
            return v instanceof Byte;
        }
        if (rt == char.class) {
            return v instanceof Character;
        }
        return false;
    }

    // ------------------------------------------------------- 反射安全读取

    /**
     * 按候选字段名依次读取，全读不到返回 null。
     * 用于 A12/A14 字段改名（例如 {@code mFocusedTaskId} → {@code mFocusedTask}）。
     */
    static Object field(Object target, String... names) {
        if (target == null || names == null) {
            return null;
        }
        for (String name : names) {
            if (name == null) {
                continue;
            }
            try {
                java.lang.reflect.Field f = findField(target.getClass(), name);
                if (f != null) {
                    f.setAccessible(true);
                    return f.get(target);
                }
            } catch (Throwable ignored) {
                // 换下一个名字
            }
        }
        return null;
    }

    static int intField(Object target, int def, String... names) {
        Object v = field(target, names);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    static float floatField(Object target, float def, String... names) {
        Object v = field(target, names);
        return v instanceof Number ? ((Number) v).floatValue() : def;
    }

    static boolean boolField(Object target, boolean def, String... names) {
        Object v = field(target, names);
        return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
    }

    /**
     * 字段查找缓存。key = {@code 类名#字段名}，value = {@code Field} 或 {@link #MISS}。
     *
     * <p><b>为什么必须有。</b>多任务界面每帧都会走 {@code onLayout}，
     * 里面 {@code inOverview()} / {@code gridProgressOf()} / {@code taskIdOf()}
     * 各读好几个字段。原来每次都从 {@code getDeclaredField} 开始沿继承链找，
     * 未命中就 <b>抛 {@code NoSuchFieldException} 再 catch</b> ——
     * 构造异常要填整个栈，比查找本身贵一个数量级。
     * 实测进多任务 19 帧全部 janky、UI 线程 19 次超时、90 分位 350ms。
     *
     * <p>{@code ConcurrentHashMap} 而不是 {@code HashMap}：钩子可能被
     * 不同线程（UI、RenderThread、binder 回调）同时进入。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> FIELD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Object>();

    /** 「找过了，确实没有」的哨兵。不能用 null，null 在 ConcurrentHashMap 里表示「没查过」。 */
    private static final Object MISS = new Object();

    private static java.lang.reflect.Field findField(Class<?> cl, String name) {
        if (cl == null || name == null) {
            return null;
        }
        String key = cl.getName() + '#' + name;
        Object hit = FIELD_CACHE.get(key);
        if (hit == null) {
            java.lang.reflect.Field found = null;
            for (Class<?> c = cl; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    found = c.getDeclaredField(name);
                    break;
                } catch (NoSuchFieldException ignored) {
                    // 往父类找
                } catch (Throwable ignored) {
                    break;   // 权限之类的硬错误，别再往下试
                }
            }
            hit = found == null ? MISS : found;
            if (FIELD_CACHE.size() > 512) {
                // 防止热更新 / 类加载器更替后无限增长
                FIELD_CACHE.clear();
            }
            FIELD_CACHE.put(key, hit);
        }
        return hit == MISS ? null : (java.lang.reflect.Field) hit;
    }

    /** 安全类型判断，避免裸强转在宿主侧抛 ClassCastException。 */
    static boolean is(Object o, String className) {
        return o != null && className != null && o.getClass().getName().equals(className);
    }

    /** 安全强转，类型不符返回 null。 */
    @SuppressWarnings("unchecked")
    static <T> T as(Object o, Class<T> type) {
        return type != null && type.isInstance(o) ? (T) o : null;
    }
}
