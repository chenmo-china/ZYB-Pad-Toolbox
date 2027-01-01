# SettingsEnhance 混淆规则
#
# 目标：类名 / 方法名 / 字段名全部打乱，jadx 打开基本看不懂；
# 同时保证 Xposed 和系统还能按名字找到该找的东西。

# ---------- 名字必须保留的入口 ----------

# assets/xposed_init 里写死的就是这个类名，改了模块直接不加载
-keep class com.zyb.padtoolbox.HookEntry { *; }

# 清单里声明的组件：系统按类名反射实例化，名字不能动。
# 只保类名 + 无参构造，成员照常改名——不然设置页那几千行全都能直接读。
-keep class com.zyb.padtoolbox.MainActivity { <init>(); }
-keep class com.zyb.padtoolbox.PortraitActivity { <init>(); }
-keep class com.zyb.padtoolbox.DockEditActivity { <init>(); }
-keep class com.zyb.padtoolbox.ConfigProvider { <init>(); }

# HookEntry 里按字符串找这个方法（模块自检），方法名不能动
-keepclassmembers class com.zyb.padtoolbox.MainActivity {
    public boolean isModuleActive(...);
}

# ---------- 反射要用的元信息 ----------

# Xposed 找方法靠签名，泛型 / 内部类 / 注解信息丢了会找不到
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# ---------- 保守项 ----------

# 只做「裁掉没用的 + 改名」，不做可能改变语义的优化：
# 这模块全是钩子，方法体被内联 / 合并之后行为很难对。
-dontoptimize
-allowaccessmodification

# 引用的都是系统隐藏 API 和 Xposed 框架，找不到类属于正常
-dontwarn **
