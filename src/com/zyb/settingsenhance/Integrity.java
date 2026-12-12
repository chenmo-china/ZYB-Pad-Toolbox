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
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import java.security.MessageDigest;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 签名自检：模块被重新签名 / 改包重打之后，拒绝注入。
 *
 * <p>Xposed 模块是「代码跑在别人进程里」的东西，谁都能拿 apk 出来改两行再签名装回去，
 * 装完照样生效。这里在 {@code handleLoadPackage} 最前面比一次签名指纹，
 * 对不上就直接不装任何钩子——改过的包等于没装。
 *
 * <p>几个刻意的设计：
 * <ul>
 *   <li>指纹不存明文，XOR 一下再存，{@code strings} 一把梭搜不到；</li>
 *   <li>查不到包（包可见性被挡、系统还没准备好）时<b>放行</b>，只打日志。
 *       宁可漏判也不能把正常设备搞成模块失效；</li>
 *   <li>结果只算一次，缓存在 {@link #sState}，每个进程各自一份。</li>
 * </ul>
 */
public final class Integrity {

    /** 期望的签名证书 SHA-256，按 0x5A 异或后的样子。 */
    private static final byte[] SEAL = {
            (byte) 0x3F, (byte) 0x68, (byte) 0x69, (byte) 0x39, (byte) 0x6B, (byte) 0x68, (byte) 0x3C,
            (byte) 0x3C, (byte) 0x6D, (byte) 0x6E, (byte) 0x6D, (byte) 0x3E, (byte) 0x38, (byte) 0x3F,
            (byte) 0x6B, (byte) 0x38, (byte) 0x6C, (byte) 0x6B, (byte) 0x3B, (byte) 0x6C, (byte) 0x39,
            (byte) 0x6D, (byte) 0x6A, (byte) 0x39, (byte) 0x6F, (byte) 0x6C, (byte) 0x6C, (byte) 0x38,
            (byte) 0x6D, (byte) 0x6A, (byte) 0x69, (byte) 0x3E, (byte) 0x6B, (byte) 0x68, (byte) 0x6A,
            (byte) 0x62, (byte) 0x3C, (byte) 0x3E, (byte) 0x69, (byte) 0x6C, (byte) 0x3C, (byte) 0x3E,
            (byte) 0x38, (byte) 0x6D, (byte) 0x3B, (byte) 0x6B, (byte) 0x38, (byte) 0x6F, (byte) 0x39,
            (byte) 0x6B, (byte) 0x6F, (byte) 0x6D, (byte) 0x63, (byte) 0x6D, (byte) 0x63, (byte) 0x38,
            (byte) 0x6D, (byte) 0x6B, (byte) 0x3F, (byte) 0x3E, (byte) 0x62, (byte) 0x62, (byte) 0x6E,
            (byte) 0x6C,
    };

    /** 解开 SEAL 用的异或值。 */
    private static final int SALT = 0x5A;

    private static final int UNKNOWN = 0;

    private static final int PASS = 1;

    private static final int FAIL = 2;

    private static volatile int sState = UNKNOWN;

    private Integrity() {
    }

    /**
     * 模块有没有被改过签名。查不出来的时候按「没问题」处理。
     *
     * @return {@code false} 表示签名对不上，应当拒绝注入
     */
    public static boolean isIntact() {
        int state = sState;
        if (state == UNKNOWN) {
            state = doCheck() ? PASS : FAIL;
            sState = state;
        }
        return state == PASS;
    }

    private static boolean doCheck() {
        Context ctx = resolveContext();
        if (ctx == null) {
            // 拿不到 Context（进程太早期）→ 放行，别把功能误伤掉
            XposedBridge.log("SettingsEnhance: signature check skipped (no context)");
            return true;
        }
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo info = pm.getPackageInfo(Config.MODULE_PKG,
                    PackageManager.GET_SIGNING_CERTIFICATES);
            Signature[] signs = info.signingInfo != null
                    ? info.signingInfo.getApkContentsSigners()
                    : info.signatures;
            if (signs == null || signs.length == 0) {
                XposedBridge.log("SettingsEnhance: signature check skipped (no signature)");
                return true;
            }
            String actual = hex(MessageDigest.getInstance("SHA-256").digest(signs[0].toByteArray()));
            boolean ok = expected().equalsIgnoreCase(actual);
            if (!ok) {
                XposedBridge.log("SettingsEnhance: signature mismatch, got " + actual);
            }
            return ok;
        } catch (PackageManager.NameNotFoundException e) {
            // 包可见性挡掉了（Android 11+ 的 queries 限制），不是被改过
            XposedBridge.log("SettingsEnhance: signature check skipped (package not visible)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("SettingsEnhance: signature check error: " + t);
            return true;
        }
    }

    /**
     * 找一个能查包信息的 Context。
     *
     * <p>{@code handleLoadPackage} 跑在 {@code handleBindApplication} 里面，此时
     * Application 往往还没建好，{@code AndroidAppHelper.currentApplication()} 是 null；
     * 退一步用 {@code ActivityThread.getSystemContext()}，那个在进程刚起就有了。
     */
    private static Context resolveContext() {
        try {
            Object app = AndroidAppHelper.currentApplication();
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = XposedHelpers.callStaticMethod(at, "currentActivityThread");
            if (thread != null) {
                Object sys = XposedHelpers.callMethod(thread, "getSystemContext");
                if (sys instanceof Context) {
                    return (Context) sys;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 解出期望的指纹。 */
    private static String expected() {
        byte[] out = new byte[SEAL.length];
        for (int i = 0; i < SEAL.length; i++) {
            out[i] = (byte) (SEAL[i] ^ SALT);
        }
        return new String(out, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
