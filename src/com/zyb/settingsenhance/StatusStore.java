/*
 * SettingsEnhance — 作业帮设置增强（LSPosed 模块）
 * Copyright (C) 2026 SettingsEnhance authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.zyb.settingsenhance;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 作用域进程心跳存储（进程内静态 + 落盘文件双份）。
 *
 * <p>为什么两套：
 * <ul>
 *   <li>进程内静态变量：Provider 与 MainActivity 同进程，读起来零成本；</li>
 *   <li>落盘文件：模块进程被杀（安装新包 / 系统回收）后静态变量清零，
 *       旧实现会误报「未注入」，而实际设置/系统界面进程还带着旧钩子在跑。
 *       文件写在模块自己的 files 目录，Provider 有写权限，重启应用也能读回来。</li>
 * </ul>
 *
 * <p>不走 SharedPreferences：这台 ROM 上模块 prefs 的真实落盘位置在
 * LSPosed 管的 apexdata 目录，普通进程写入不可靠（实测 mtime 不动）。
 */
public final class StatusStore {

    private static final String FILE_NAME = "heartbeat.txt";

    /** 设置进程最后一次打点的时间戳（毫秒）。 */
    public static volatile long sSettingsTs;
    /** 系统界面进程最后一次打点的时间戳（毫秒）。 */
    public static volatile long sSystemuiTs;

    private StatusStore() {
    }

    /** 兼容旧调用：只更新内存。 */
    public static void record(String pkg, long now) {
        if ("com.android.settings".equals(pkg)) {
            sSettingsTs = now;
        } else if ("com.android.systemui".equals(pkg)) {
            sSystemuiTs = now;
        }
    }

    /** 打点：更新内存 + 立即落盘（Provider 里调用，ctx 是模块自己的 Context）。 */
    public static void record(Context ctx, String pkg, long now) {
        record(pkg, now);
        if (ctx == null) {
            return;
        }
        try {
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            long settings = sSettingsTs;
            long systemui = sSystemuiTs;
            FileOutputStream out = new FileOutputStream(f, false);
            out.write(("settings=" + settings + "\nsystemui=" + systemui + "\n").getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /** 启动时把上次的时间戳读回内存（文件不存在就保持 0）。 */
    public static void load(Context ctx) {
        if (ctx == null) {
            return;
        }
        FileInputStream in = null;
        try {
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            if (!f.exists()) {
                return;
            }
            byte[] buf = new byte[(int) Math.min(f.length() + 8, 256)];
            in = new FileInputStream(f);
            int n = in.read(buf);
            if (n <= 0) {
                return;
            }
            String text = new String(buf, 0, n, "UTF-8");
            for (String line : text.split("\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                long val;
                try {
                    val = Long.parseLong(line.substring(eq + 1).trim());
                } catch (Throwable t) {
                    continue;
                }
                if (val <= 0) {
                    continue;
                }
                if ("settings".equals(key) && val > sSettingsTs) {
                    sSettingsTs = val;
                } else if ("systemui".equals(key) && val > sSystemuiTs) {
                    sSystemuiTs = val;
                }
            }
        } catch (Throwable ignored) {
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
