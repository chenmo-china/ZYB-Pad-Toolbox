package com.zyb.settingsenhance.qs;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONObject;

/* loaded from: classes.dex */
public final class QsConfig {
    public static final String AUTHORITY = "com.zyb.settingsenhance.config";
    public static final String PREFS = "config";
    public static final Uri URI = Uri.parse("content://com.zyb.settingsenhance.config");

    /** Settings.System 里镜像的键：模块 App 写开关时用 root 同步一份，SystemUI 侧优先读它。 */
    public static final String SYS_HIDE_DOTS = "se_qs_hide_dots";
    public static final String SYS_DOTS_CLOCK = "se_qs_dots_clock";
    /** 锁屏时是否允许点铅笔进编辑面板。默认 0 = 锁屏禁止。 */
    public static final String SYS_EDIT_KEYGUARD = "se_qs_edit_keyguard";
    public boolean editButton = true;
    public boolean fullscreenEdit = true;
    /** 隐藏分页圆点（页码点） */
    public boolean hideDots = false;
    /** 把分页圆点从磁贴下方挪到时钟右侧 */
    public boolean dotsOnClock = false;
    /** 允许在锁屏状态下点铅笔编辑磁贴（默认 false：锁屏禁止，防误触/防绕过） */
    public boolean allowKeyguardEdit = false;

    public static QsConfig defaults() {
        return new QsConfig();
    }

    public static QsConfig fromPrefs(SharedPreferences sharedPreferences) {
        QsConfig config = new QsConfig();
        config.editButton = sharedPreferences.getBoolean("edit_button", true);
        config.fullscreenEdit = sharedPreferences.getBoolean("fullscreen_edit", true);
        config.hideDots = sharedPreferences.getBoolean("qs_hide_dots", false);
        config.dotsOnClock = sharedPreferences.getBoolean("qs_dots_clock_side", false);
        config.allowKeyguardEdit = sharedPreferences.getBoolean("qs_edit_on_keyguard", false);
        return config;
    }

    public JSONObject toJson() {
        JSONObject jSONObject = new JSONObject();
        try {
            jSONObject.put("editButton", this.editButton);
            jSONObject.put("fullscreenEdit", this.fullscreenEdit);
            jSONObject.put("hideDots", this.hideDots);
            jSONObject.put("dotsOnClock", this.dotsOnClock);
            jSONObject.put("allowKeyguardEdit", this.allowKeyguardEdit);
        } catch (Throwable unused) {
        }
        return jSONObject;
    }

    public static QsConfig fromJson(String str) {
        QsConfig config = new QsConfig();
        if (str == null) {
            return config;
        }
        try {
            JSONObject jSONObject = new JSONObject(str);
            config.editButton = jSONObject.optBoolean("editButton", true);
            config.fullscreenEdit = jSONObject.optBoolean("fullscreenEdit", true);
            config.hideDots = jSONObject.optBoolean("hideDots", false);
            config.dotsOnClock = jSONObject.optBoolean("dotsOnClock", false);
            config.allowKeyguardEdit = jSONObject.optBoolean("allowKeyguardEdit", false);
        } catch (Throwable unused) {
        }
        return config;
    }

    public static QsConfig loadFromSystemUi(Context context) {
        String string;
        QsConfig config = null;
        try {
            Bundle call = context.getContentResolver().call(URI, "get", (String) null, (Bundle) null);
            if (call != null && (string = call.getString("json")) != null && !string.isEmpty()) {
                XLog.i("配置来源: ContentProvider");
                config = fromJson(string);
            }
        } catch (Throwable th) {
            XLog.e("ContentProvider 读取失败: " + th.getMessage());
        }
        if (config == null) {
            QsConfig fromXSharedPreferences = fromXSharedPreferences();
            if (fromXSharedPreferences != null) {
                XLog.i("配置来源: XSharedPreferences");
                config = fromXSharedPreferences;
            }
        }
        if (config == null) {
            XLog.i("配置来源: 内置默认值");
            config = defaults();
        }
        // Settings.System 里的值优先级最高：模块的 prefs 在这台机器上落在
        // apexdata 目录，ContentProvider / XSharedPreferences 都可能读到旧缓存，
        // 所以主界面写开关时会额外用 root 往系统设置里镜像一份（同锁屏时钟双行的做法）。
        applySystemOverrides(context, config);
        return config;
    }

    private static void applySystemOverrides(Context context, QsConfig config) {
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            int hide = android.provider.Settings.System.getInt(
                    cr, SYS_HIDE_DOTS, config.hideDots ? 1 : 0);
            int clock = android.provider.Settings.System.getInt(
                    cr, SYS_DOTS_CLOCK, config.dotsOnClock ? 1 : 0);
            int editKg = android.provider.Settings.System.getInt(
                    cr, SYS_EDIT_KEYGUARD, config.allowKeyguardEdit ? 1 : 0);
            config.hideDots = hide != 0;
            config.dotsOnClock = clock != 0;
            config.allowKeyguardEdit = editKg != 0;
            // 这条日志是排查「开了没反应」的关键：如果这里打不出来或者值是 0/0，
            // 说明 Settings.System 里没有值（模块 App 那边没写成功）。
            XLog.i("配置覆盖: " + SYS_HIDE_DOTS + "=" + hide
                    + " " + SYS_DOTS_CLOCK + "=" + clock
                    + " " + SYS_EDIT_KEYGUARD + "=" + editKg);
        } catch (Throwable th) {
            XLog.e("读取 Settings.System 失败: " + th.getClass().getSimpleName());
        }
    }

    private static QsConfig fromXSharedPreferences() {
        try {
            Class<?> cls = Class.forName("de.robv.android.xposed.XSharedPreferences");
            Object newInstance = cls.getConstructor(String.class, String.class).newInstance("com.zyb.settingsenhance", PREFS);
            cls.getMethod("reload", new Class[0]).invoke(newInstance, new Object[0]);
            QsConfig config = new QsConfig();
            config.editButton = ((Boolean) cls.getMethod("getBoolean", String.class, Boolean.TYPE).invoke(newInstance, "edit_button", true)).booleanValue();
            config.fullscreenEdit = ((Boolean) cls.getMethod("getBoolean", String.class, Boolean.TYPE).invoke(newInstance, "fullscreen_edit", true)).booleanValue();
            config.hideDots = ((Boolean) cls.getMethod("getBoolean", String.class, Boolean.TYPE).invoke(newInstance, "qs_hide_dots", false)).booleanValue();
            config.dotsOnClock = ((Boolean) cls.getMethod("getBoolean", String.class, Boolean.TYPE).invoke(newInstance, "qs_dots_clock_side", false)).booleanValue();
            config.allowKeyguardEdit = ((Boolean) cls.getMethod("getBoolean", String.class, Boolean.TYPE).invoke(newInstance, "qs_edit_on_keyguard", false)).booleanValue();
            return config;
        } catch (Throwable th) {
            XLog.e("XSharedPreferences 读取失败: " + th.getClass().getSimpleName());
            return null;
        }
    }
}
