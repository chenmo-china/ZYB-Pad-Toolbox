/* SPDX-License-Identifier: GPL-3.0-or-later */
package de.robv.android.xposed;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 跨进程读模块自己的 SharedPreferences —— <b>本工程自实现</b>。
 *
 * <p>老 LSPosed 靠清单里的 {@code xposedsharedprefs=true} 把模块的
 * {@code shared_prefs} 目录 chmod 成 0711，然后这个类直接读文件。
 * 迁到 libxposed 之后那条 meta-data 没了，框架不会再动权限，
 * 所以这里改成<b>尽力而为</b>：
 * <ul>
 *   <li>能读到就正常解析</li>
 *   <li>读不到（目录还是 0700）就返回调用方给的默认值，绝不抛异常</li>
 * </ul>
 *
 * <p>之所以不换成 libxposed 的 {@code getRemotePreferences()}：
 * 那个 API 要求走模块实例，而 {@code Config} 是纯静态工具类，
 * 十几个进程里都在用，改造成本远大于收益。何况主路径本来就是
 * {@code ConfigProvider}（content provider 跨进程 call），这个文件读取只是兜底。
 *
 * <p>XML 格式是 Android 标准的 {@code <map><boolean name="x" value="true"/></map>}，
 * 用 {@link XmlPullParser} 解，不引第三方库。
 */
public class XSharedPreferences {

    private final File mFile;

    private final Map<String, Object> mValues = new HashMap<>();

    /** 文件读不到时置 true，避免每次 get 都重试一遍 IO。 */
    private volatile boolean mUnreadable;

    public XSharedPreferences(String packageName, String prefFileName) {
        mFile = new File("/data/data/" + packageName
                + "/shared_prefs/" + prefFileName + ".xml");
        reload();
    }

    public XSharedPreferences(String packageName) {
        this(packageName, packageName + "_preferences");
    }

    public void reload() {
        synchronized (mValues) {
            mValues.clear();
            mUnreadable = false;
            if (!mFile.exists() || !mFile.canRead()) {
                mUnreadable = true;
                return;
            }
            FileInputStream in = null;
            try {
                in = new FileInputStream(mFile);
                XmlPullParser p = Xml.newPullParser();
                p.setInput(in, "utf-8");
                int type;
                while ((type = p.next()) != XmlPullParser.END_DOCUMENT) {
                    if (type != XmlPullParser.START_TAG) {
                        continue;
                    }
                    String tag = p.getName();
                    String name = p.getAttributeValue(null, "name");
                    if (name == null) {
                        continue;
                    }
                    String value = p.getAttributeValue(null, "value");
                    if ("boolean".equals(tag)) {
                        mValues.put(name, "true".equalsIgnoreCase(value));
                    } else if ("int".equals(tag)) {
                        try {
                            mValues.put(name, Integer.parseInt(value));
                        } catch (Throwable ignored) {
                        }
                    } else if ("long".equals(tag)) {
                        try {
                            mValues.put(name, Long.parseLong(value));
                        } catch (Throwable ignored) {
                        }
                    } else if ("float".equals(tag)) {
                        try {
                            mValues.put(name, Float.parseFloat(value));
                        } catch (Throwable ignored) {
                        }
                    } else if ("string".equals(tag)) {
                        mValues.put(name, value == null ? "" : value);
                    }
                }
            } catch (Throwable t) {
                mUnreadable = true;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    public boolean getBoolean(String key, boolean defValue) {
        Object v = get(key);
        return v instanceof Boolean ? (Boolean) v : defValue;
    }

    public String getString(String key, String defValue) {
        Object v = get(key);
        return v instanceof String ? (String) v : defValue;
    }

    public int getInt(String key, int defValue) {
        Object v = get(key);
        return v instanceof Number ? ((Number) v).intValue() : defValue;
    }

    public long getLong(String key, long defValue) {
        Object v = get(key);
        return v instanceof Number ? ((Number) v).longValue() : defValue;
    }

    public float getFloat(String key, float defValue) {
        Object v = get(key);
        return v instanceof Number ? ((Number) v).floatValue() : defValue;
    }

    public java.util.Set<String> getAll() {
        synchronized (mValues) {
            return new java.util.HashSet<>(mValues.keySet());
        }
    }

    public boolean contains(String key) {
        synchronized (mValues) {
            return mValues.containsKey(key);
        }
    }

    private Object get(String key) {
        if (key == null) {
            return null;
        }
        synchronized (mValues) {
            return mValues.get(key);
        }
    }

    /**
     * 把模块的 {@code shared_prefs} 目录改成 0711，让别的进程能读。
     *
     * <p>只有模块自己的进程（uid 匹配）能成功；hook 进程里调用必然失败，
     * 所以返回值只作参考，调用方不该依赖它。
     */
    public boolean makeWorldReadable() {
        try {
            File dir = mFile.getParentFile();
            if (dir == null || !dir.exists()) {
                return false;
            }
            // 目录 0711：别的进程能进来读，但列不出内容
            Runtime.getRuntime().exec(new String[]{
                    "chmod", "0711", dir.getAbsolutePath()}).waitFor();
            Runtime.getRuntime().exec(new String[]{
                    "chmod", "0644", mFile.getAbsolutePath()}).waitFor();
            return mFile.canRead();
        } catch (Throwable t) {
            return false;
        }
    }
}
