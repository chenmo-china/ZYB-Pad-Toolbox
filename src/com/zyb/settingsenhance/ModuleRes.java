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
import android.graphics.drawable.Drawable;

/**
 * 读取模块自身的 drawable（设置包里缺图标时补位用）。
 */
public final class ModuleRes {

    /** createPackageContext 不便宜，侧边栏每次 bind 都会要图标，这里缓存一份。 */
    private static Context sModule;

    private ModuleRes() {
    }

    public static Drawable drawable(Context ctx, String name) {
        if (ctx == null) {
            return null;
        }
        try {
            Context module = moduleContext(ctx);
            if (module == null) {
                return null;
            }
            int id = module.getResources().getIdentifier(name, "drawable", Config.MODULE_PKG);
            if (id == 0) {
                return null;
            }
            return module.getResources().getDrawable(id, module.getTheme());
        } catch (Throwable t) {
            return null;
        }
    }

    private static synchronized Context moduleContext(Context ctx) {
        if (sModule == null) {
            try {
                sModule = ctx.createPackageContext(Config.MODULE_PKG,
                        Context.CONTEXT_IGNORE_SECURITY);
            } catch (Throwable t) {
                return null;
            }
        }
        return sModule;
    }
}
