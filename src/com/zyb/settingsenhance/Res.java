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
import android.content.res.Resources;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 通过资源名取 com.android.settings 的资源 id，避免编译期依赖它的 R。 */
final class Res {

    private static final Map<Integer, String> NAME_CACHE = new ConcurrentHashMap<>();

    private Res() {
    }

    static int id(Context ctx, String type, String name) {
        try {
            Resources res = ctx.getResources();
            int id = res.getIdentifier(name, type, "com.android.settings");
            if (id != 0) {
                return id;
            }
            return res.getIdentifier(name, type, ctx.getPackageName());
        } catch (Throwable t) {
            return 0;
        }
    }

    static String name(Context ctx, int id) {
        if (id == 0) {
            return "";
        }
        String cached = NAME_CACHE.get(id);
        if (cached != null) {
            return cached;
        }
        String name;
        try {
            name = ctx.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            name = "";
        }
        NAME_CACHE.put(id, name);
        return name;
    }

    static int dp(Context ctx, float value) {
        return (int) (value * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
