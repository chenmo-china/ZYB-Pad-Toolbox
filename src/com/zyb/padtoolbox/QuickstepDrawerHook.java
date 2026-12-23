/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.zyb.padtoolbox;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 原生桌面抽屉：拖动图标到顶部「移除」按钮松手时记下被删的桌面图标，关掉开关后一键复原。
 *
 * <p><b>做什么。</b>
 * <ol>
 *   <li>原生桌面里按住图标拖动，屏幕顶部会出现原生的「× 移除」和「🗑 卸载」按钮
 *       （{@code DeleteDropTarget} / {@code UninstallDropTarget}），这两个按钮的样式和行为
 *       全部保持原生，不做任何改动。</li>
 *   <li>拖到「× 移除」松手时，原生 {@code DeleteDropTarget.completeDrop} 会调
 *       {@code Launcher.removeItem(null, item, true)} 把图标从数据库删掉（应用本体留在抽屉、
 *       不卸载）。我们在这个方法执行前，趁数据库行还在，把 {@code favorites} 表的整行读出来
 *       存进桌面自己的文件目录；小组件（{@code LauncherAppWidgetInfo}）、文件夹、卸载
 *       （{@code UninstallDropTarget}）都不记录，保持原样。</li>
 *   <li>模块里关掉「原生桌面抽屉」开关后，桌面进程在 {@code Launcher.onResume} 时检测到
 *       {@code se_native_drawer=0} 且存在被移除记录，就把这些行原样插回数据库并
 *       {@code forceReload()}，图标回到原来的位置（桌面 / 热座）。</li>
 * </ol>
 *
 * <p><b>为什么在 completeDrop 之前记。</b>{@code DeleteDropTarget.onDrop} 会先把
 * {@code item.container} 改成 -1，然后 {@code completeDrop} 里才真正删库；此时从数据库按
 * {@code _id} 查到的整行还是原始的（container 仍是 -100 桌面 / -101 热座），所以能同时
 * 拿到原始位置和完整字段。
 *
 * <p><b>撤销。</b>拖到移除后底部 Snackbar 点「撤销」会把行恢复回数据库；之后关开关复原时
 * 会按 intent 判重跳过，不会出现两个图标。
 *
 * <p><b>持久化。</b>桌面进程跑在普通应用 uid 下，写不了 {@code Settings.System}；被移除
 * 记录写在桌面自己的 {@code getFilesDir()/se_removed_desktop_icons.json} 里。开关状态本身
 * 由模块 App 通过 root 写到 {@code Settings.System} 的 {@code se_native_drawer}，桌面进程
 * 只读它（读系统设置不需要权限）。
 */
final class QuickstepDrawerHook {

    /** 镜像键，跟 {@link Config#KEY_NATIVE_DRAWER} 对应；默认开。 */
    private static final String SYS_KEY = "se_native_drawer";

    private static final String CLS_LAUNCHER = "com.android.launcher3.Launcher";
    private static final String CLS_DELETE_DROP_TARGET =
            "com.android.launcher3.DeleteDropTarget";
    private static final String CLS_WORKSPACE_ITEM =
            "com.android.launcher3.model.data.WorkspaceItemInfo";
    private static final String CLS_FAVORITES =
            "com.android.launcher3.LauncherSettings$Favorites";
    private static final String CLS_SETTINGS =
            "com.android.launcher3.LauncherSettings$Settings";

    /** 桌面 / 热座的容器 id（跟 LauncherSettings.Favorites.CONTAINER_* 一致）。 */
    private static final int CONTAINER_DESKTOP = -100;
    private static final int CONTAINER_HOTSEAT = -101;

    /** 被移除图标的数据库整行记录（JSON 数组）。 */
    private static final String REMOVED_FILE = "se_removed_desktop_icons.json";

    /** 文件读写锁。 */
    private static final Object FILE_LOCK = new Object();

    private QuickstepDrawerHook() {
    }

    static void install(ClassLoader cl) {
        Class<?> launcherCls = XposedHelpers.findClassIfExists(CLS_LAUNCHER, cl);
        Class<?> deleteTargetCls = XposedHelpers.findClassIfExists(CLS_DELETE_DROP_TARGET, cl);
        if (launcherCls != null) {
            hookLauncherResume(launcherCls);
        }
        if (deleteTargetCls != null) {
            hookDeleteDropTarget(deleteTargetCls);
        }
        XposedBridge.log("SettingsEnhance: drawer: hooks installed (launcher="
                + (launcherCls != null) + " deleteDropTarget=" + (deleteTargetCls != null) + ")");
    }

    // ============================ 安装各个钩子 ============================

    /**
     * 桌面回到前台时检查开关：如果「原生桌面抽屉」被关掉、且存在被移除的图标记录，
     * 就把它们全部插回数据库并刷新桌面。
     */
    private static void hookLauncherResume(Class<?> launcherCls) {
        try {
            XposedHelpers.findAndHookMethod(launcherCls, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        maybeRestore(param.thisObject);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: drawer: restore on resume: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: drawer: hook onResume failed: " + t);
        }
    }

    /**
     * 拖到顶部「移除」按钮松手：{@code DeleteDropTarget.completeDrop(DragObject)} 执行前
     * 先把要删的数据库行记下来。只装这一个钩子，原生按钮、动画、Snackbar 撤销全部不动。
     */
    private static void hookDeleteDropTarget(Class<?> deleteTargetCls) {
        try {
            XposedBridge.hookAllMethods(deleteTargetCls, "completeDrop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        snapshotRemovedOnDrop(param);
                    } catch (Throwable t) {
                        XposedBridge.log("SettingsEnhance: drawer: snapshot on drop: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: drawer: hook completeDrop failed: " + t);
        }
    }

    // ============================ 记录被移除的图标 ============================

    private static void snapshotRemovedOnDrop(XC_MethodHook.MethodHookParam param) throws Exception {
        if (param.args == null || param.args.length == 0 || param.args[0] == null) {
            return;
        }
        if (!(param.thisObject instanceof View)) {
            return;
        }
        Context ctx = ((View) param.thisObject).getContext();
        if (ctx == null) {
            return;
        }
        Object item;
        try {
            item = XposedHelpers.getObjectField(param.args[0], "dragInfo");
        } catch (Throwable t) {
            return;
        }
        if (item == null) {
            return;
        }
        // 开关关着：不记录，纯原生
        if (!Config.sysBool(ctx, SYS_KEY, true)) {
            return;
        }
        // 只记录桌面 / 热座上的应用图标；小组件（LauncherAppWidgetInfo）、文件夹等一律不碰
        Class<?> wsItemCls = XposedHelpers.findClassIfExists(
                CLS_WORKSPACE_ITEM, ctx.getClassLoader());
        if (wsItemCls == null || !wsItemCls.isInstance(item)) {
            return;
        }
        int id = XposedHelpers.getIntField(item, "id");
        if (id == -1) {
            return;   // canRemove=false，原生不会删
        }
        JSONObject row = queryFavoritesRow(ctx, item);
        if (row == null) {
            XposedBridge.log("SettingsEnhance: drawer: drop row not found, id=" + id);
            return;
        }
        int container = row.optInt("container", 0);
        if (container != CONTAINER_DESKTOP && container != CONTAINER_HOTSEAT) {
            return;   // 不是桌面 / 热座的顶层图标（例如文件夹里的），不记录
        }
        appendRemoved(ctx, row);
        XposedBridge.log("SettingsEnhance: drawer: drop-removed saved, title="
                + row.optString("title") + " container=" + container);
    }

    /** 从数据库把这条 item 的整行读出来，转成 JSON。 */
    private static JSONObject queryFavoritesRow(Context ctx, Object item) throws Exception {
        int id = XposedHelpers.getIntField(item, "id");
        Class<?> favCls = XposedHelpers.findClassIfExists(
                CLS_FAVORITES, ctx.getClassLoader());
        if (favCls == null) {
            return null;
        }
        Uri uri = (Uri) XposedHelpers.getStaticObjectField(favCls, "CONTENT_URI");
        ContentResolver cr = ctx.getContentResolver();
        Cursor c = null;
        try {
            c = cr.query(uri, null, "_id=?", new String[]{String.valueOf(id)}, null);
            if (c == null || !c.moveToFirst()) {
                return null;
            }
            ContentValues cv = new ContentValues();
            int count = c.getColumnCount();
            for (int i = 0; i < count; i++) {
                String key = c.getColumnName(i);
                switch (c.getType(i)) {
                    case Cursor.FIELD_TYPE_NULL:
                        break;
                    case Cursor.FIELD_TYPE_INTEGER:
                        cv.put(key, c.getLong(i));
                        break;
                    case Cursor.FIELD_TYPE_FLOAT:
                        cv.put(key, c.getDouble(i));
                        break;
                    case Cursor.FIELD_TYPE_BLOB:
                        cv.put(key, c.getBlob(i));
                        break;
                    default:
                        cv.put(key, c.getString(i));
                        break;
                }
            }
            return cvToJson(cv);
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    // ============================ 关闭开关后复原 ============================

    private static void maybeRestore(Object launcher) {
        if (!(launcher instanceof Context)) {
            return;
        }
        Context ctx = (Context) launcher;
        // 开关还开着：不动
        if (Config.sysBool(ctx, SYS_KEY, true)) {
            return;
        }
        File f = removedFile(ctx);
        if (!f.exists() || f.length() == 0) {
            return;
        }
        XposedBridge.log("SettingsEnhance: drawer: switch off, restoring removed icons...");
        restoreRemoved(ctx, launcher);
    }

    private static void restoreRemoved(Context ctx, Object launcher) {
        synchronized (FILE_LOCK) {
            File f = removedFile(ctx);
            JSONArray arr = readArray(f);
            if (arr.length() == 0) {
                return;
            }
            Class<?> favCls = XposedHelpers.findClassIfExists(
                    CLS_FAVORITES, ctx.getClassLoader());
            Class<?> settingsCls = XposedHelpers.findClassIfExists(
                    CLS_SETTINGS, ctx.getClassLoader());
            if (favCls == null || settingsCls == null) {
                XposedBridge.log("SettingsEnhance: drawer: restore classes missing");
                return;
            }
            Uri uri = (Uri) XposedHelpers.getStaticObjectField(favCls, "CONTENT_URI");
            ContentResolver cr = ctx.getContentResolver();
            JSONArray remain = new JSONArray();
            int restored = 0;
            int skipped = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject row = arr.optJSONObject(i);
                if (row == null) {
                    continue;
                }
                try {
                    ContentValues cv = jsonToCv(row);
                    String intent = cv.getAsString("intent");
                    if (intent != null && rowExists(cr, uri, intent)) {
                        // 用户已经自己把这个应用重新拖回桌面了（或点了撤销），不重复添加
                        skipped++;
                        continue;
                    }
                    Bundle b = (Bundle) XposedHelpers.callStaticMethod(
                            settingsCls, "call", cr, "generate_new_item_id");
                    int newId = b == null ? -1 : b.getInt("value", -1);
                    if (newId < 0) {
                        throw new IllegalStateException("generate_new_item_id failed");
                    }
                    cv.remove("_id");
                    cv.put("_id", newId);
                    Uri inserted = cr.insert(uri, cv);
                    if (inserted != null) {
                        restored++;
                    } else {
                        remain.put(row);
                    }
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: drawer: restore row " + i + ": " + t);
                    remain.put(row);
                }
            }
            if (remain.length() == 0) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } else {
                writeString(f, remain.toString());
            }
            XposedBridge.log("SettingsEnhance: drawer: restored=" + restored
                    + " skipped=" + skipped + " remain=" + remain.length());
            if (restored > 0) {
                try {
                    Object model = XposedHelpers.callMethod(launcher, "getModel");
                    XposedHelpers.callMethod(model, "forceReload");
                    XposedBridge.log("SettingsEnhance: drawer: model reload requested");
                } catch (Throwable t) {
                    XposedBridge.log("SettingsEnhance: drawer: forceReload failed: " + t);
                }
            }
        }
    }

    private static boolean rowExists(ContentResolver cr, Uri uri, String intent) {
        Cursor c = null;
        try {
            c = cr.query(uri, new String[]{"_id"}, "intent=?", new String[]{intent}, null);
            return c != null && c.getCount() > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    // ============================ 文件读写 ============================

    private static File removedFile(Context ctx) {
        return new File(ctx.getFilesDir(), REMOVED_FILE);
    }

    private static void appendRemoved(Context ctx, JSONObject row) {
        synchronized (FILE_LOCK) {
            File f = removedFile(ctx);
            JSONArray arr = readArray(f);
            arr.put(row);
            writeString(f, arr.toString());
            XposedBridge.log("SettingsEnhance: drawer: saved removed row, total="
                    + arr.length());
        }
    }

    private static JSONArray readArray(File f) {
        JSONArray arr = new JSONArray();
        if (!f.exists() || f.length() == 0) {
            return arr;
        }
        try {
            byte[] data = readBytes(f);
            String s = new String(data, "UTF-8").trim();
            if (!s.isEmpty()) {
                arr = new JSONArray(s);
            }
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: drawer: read removed file: " + t);
        }
        return arr;
    }

    private static byte[] readBytes(File f) throws Exception {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void writeString(File f, String s) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(s.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: drawer: write removed file: " + t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ============================ ContentValues <-> JSON ============================

    private static JSONObject cvToJson(ContentValues cv) throws Exception {
        JSONObject obj = new JSONObject();
        for (String key : cv.keySet()) {
            Object v = cv.get(key);
            if (v == null) {
                continue;
            }
            if (v instanceof byte[]) {
                JSONObject wrap = new JSONObject();
                wrap.put("b64", Base64.encodeToString((byte[]) v, Base64.NO_WRAP));
                obj.put(key, wrap);
            } else if (v instanceof Boolean || v instanceof Number || v instanceof String) {
                obj.put(key, v);
            } else {
                obj.put(key, String.valueOf(v));
            }
        }
        return obj;
    }

    private static ContentValues jsonToCv(JSONObject obj) throws Exception {
        ContentValues cv = new ContentValues();
        java.util.Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String key = it.next();
            Object v = obj.opt(key);
            if (v == null || v == JSONObject.NULL) {
                continue;
            }
            if (v instanceof JSONObject && ((JSONObject) v).has("b64")) {
                cv.put(key, Base64.decode(((JSONObject) v).getString("b64"), Base64.NO_WRAP));
            } else if (v instanceof Boolean) {
                cv.put(key, (Boolean) v);
            } else if (v instanceof Integer) {
                cv.put(key, (Integer) v);
            } else if (v instanceof Long) {
                cv.put(key, (Long) v);
            } else if (v instanceof Double) {
                cv.put(key, (Double) v);
            } else if (v instanceof String) {
                cv.put(key, (String) v);
            } else {
                cv.put(key, String.valueOf(v));
            }
        }
        coerceNumericColumns(cv);
        return cv;
    }

    /** 老版本记录里数字列被存成了字符串，插回数据库前转回整型，避免列类型变 TEXT。 */
    private static void coerceNumericColumns(ContentValues cv) {
        String[] intCols = {"_id", "container", "screen", "cellX", "cellY", "spanX",
                "spanY", "itemType", "appWidgetId", "restored", "profileId", "rank",
                "options", "appWidgetSource", "modified"};
        for (String col : intCols) {
            String s = cv.getAsString(col);
            if (s == null) {
                continue;
            }
            try {
                long n = Long.parseLong(s.trim());
                if ("modified".equals(col)) {
                    cv.put(col, n);
                } else {
                    cv.put(col, (int) n);
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
