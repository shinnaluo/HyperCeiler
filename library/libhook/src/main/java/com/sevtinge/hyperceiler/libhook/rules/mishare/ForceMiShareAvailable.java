/*
  * This file is part of HyperCeiler.

  * HyperCeiler is free software: you can redistribute it and/or modify
  * it under the terms of the GNU Affero General Public License as
  * published by the Free Software Foundation, either version 3 of the
  * License.

  * This program is distributed in the hope that it will be useful,
  * but WITHOUT ANY WARRANTY; without even the implied warranty of
  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
  * GNU Affero General Public License for more details.

  * You should have received a copy of the GNU Affero General Public License
  * along with this program.  If not, see <https://www.gnu.org/licenses/>.

  * Copyright (C) 2023-2026 HyperCeiler Contributions
*/

package com.sevtinge.hyperceiler.libhook.rules.mishare;

import android.content.Context;
import android.content.Intent;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;

import java.lang.reflect.Method;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

/**
 * 分享面板里的「小米互传」入口。
 * <p>
 * 真机取证（com.android.intentresolver 2021-11，jadx 反编译）：
 * <pre>
 * public final class MiShareManager {
 *     public static List getFilesToShare(Context context, Intent intent) {
 *         if (MiShareConnectivity.isAvailable(context)) {
 *             return FileParser.getFiles(context, intent);
 *         }
 *         return null;
 *     }
 * }
 * </pre>
 * 它是分享面板里互传区块的数据源（{@code MiShareViewAdapter} 与
 * {@code MiShareTransmissionView} 都吃这两个返回值），返回 null 时整块互传入口不出现。
 * 也就是说「能不能在分享面板直接看到附近设备、把文件投过去」完全由
 * {@code com.miui.mishare.app.connect.MiShareConnectivity#isAvailable} 决定，
 * 而它来自互传 SDK（共享库，不在 intentresolver 的 dex 里）。
 * <p>
 * 这里两层处理：
 * <ol>
 *   <li>能拿到 {@code MiShareConnectivity} 就把 {@code isAvailable} 强制为 true；</li>
 *   <li>拿不到就退一步，在 {@code getFilesToShare} 返回 null 时直接调
 *       {@code FileParser.getFiles(context, intent)} 自己补上文件列表。</li>
 * </ol>
 * 全程 try/catch；两层都挂不上只记日志，不影响分享面板本身。
 */
public class ForceMiShareAvailable extends BaseHook {

    private static final String CONNECTIVITY = "com.miui.mishare.app.connect.MiShareConnectivity";
    private static final String MANAGER = "com.android.intentresolver.core.MiShareManager";
    private static final String FILE_PARSER = "com.android.intentresolver.core.FileParser";

    @Override
    public void init() {
        boolean hooked = false;

        try {
            if (findClassIfExists(CONNECTIVITY) != null) {
                hookAllMethods(CONNECTIVITY, "isAvailable", new IMethodHook() {
                    @Override
                    public void before(HookParam param) {
                        param.setResult(Boolean.TRUE);
                    }
                });
                XposedLog.d(TAG, getPackageName(),
                        "ForceMiShareAvailable: forced " + CONNECTIVITY + "#isAvailable to true");
                hooked = true;
            }
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(),
                    "ForceMiShareAvailable: hook isAvailable failed: " + t);
        }

        try {
            if (findClassIfExists(MANAGER) != null) {
                hookAllMethods(MANAGER, "getFilesToShare", new IMethodHook() {
                    @Override
                    public void after(HookParam param) {
                        if (param.getResult() != null) return;
                        Object[] args = param.getArgs();
                        if (args == null || args.length < 2) return;
                        try {
                            Class<?> parser = findClassIfExists(FILE_PARSER);
                            if (parser == null) return;
                            Method getFiles = parser.getDeclaredMethod("getFiles",
                                    Context.class, Intent.class);
                            getFiles.setAccessible(true);
                            Object files = getFiles.invoke(null, args[0], args[1]);
                            if (files != null) {
                                param.setResult(files);
                                XposedLog.d(TAG, getPackageName(),
                                        "ForceMiShareAvailable: filled files via FileParser");
                            }
                        } catch (Throwable t) {
                            XposedLog.w(TAG, getPackageName(),
                                    "ForceMiShareAvailable: FileParser fallback failed: " + t);
                        }
                    }
                });
                hooked = true;
            }
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(),
                    "ForceMiShareAvailable: hook getFilesToShare failed: " + t);
        }

        if (!hooked) {
            XposedLog.w(TAG, getPackageName(),
                    "ForceMiShareAvailable: no intentresolver target found, skipped");
        }
    }
}
