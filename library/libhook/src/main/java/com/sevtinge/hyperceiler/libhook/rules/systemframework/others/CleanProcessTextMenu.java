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
package com.sevtinge.hyperceiler.libhook.rules.systemframework.others;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BadParcelableException;
import android.os.Handler;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefsChangeObserver;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;

import java.util.Iterator;
import java.util.List;
import java.util.Set;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

public class CleanProcessTextMenu extends BaseHook {

    Class<?> mPackageManagerService;

    @Override
    public void init() {

        mPackageManagerService = findClassIfExists("com.android.server.pm.PackageManagerService");

        findAndHookMethod(mPackageManagerService, "systemReady", new IMethodHook() {
            @Override
            public void after(HookParam param) {
                Context mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                Handler mHandler = (Handler) getObjectField(param.getThisObject(), "mHandler");
                new PrefsChangeObserver(mContext, mHandler, true,
                        "prefs_key_system_framework_clean_process_text_apps");
            }
        });

        IMethodHook hook = new IMethodHook() {
            @Override
            @SuppressWarnings("unchecked")
            public void after(HookParam param) {
                try {
                    Object[] args = param.getArgs();
                    if (args[0] == null) return;
                    // 仅读取 Intent 字段，无需 clone 出一份完整副本。
                    Intent intent = (Intent) args[0];
                    String action = intent.getAction();
                    if (action == null) return;
                    if (!action.equals(Intent.ACTION_PROCESS_TEXT))
                        return;
                    if (intent.hasExtra("HyperCeiler") &&
                            intent.getBooleanExtra("HyperCeiler", false))
                        return;
                    Set<String> selectedApps = PrefsBridge.getStringSet("system_framework_clean_process_text_apps");
                    List<ResolveInfo> resolved = (List<ResolveInfo>) param.getResult();
                    ResolveInfo resolveInfo;
                    Context mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                    PackageManager pm = mContext.getPackageManager();
                    Iterator<ResolveInfo> itr = resolved.iterator();
                    while (itr.hasNext()) {
                        resolveInfo = itr.next();
                        String pkgName = resolveInfo.activityInfo.packageName;
                        boolean removeOriginal =
                                selectedApps.contains(pkgName) ||
                                selectedApps.contains(pkgName + "|0");
                        // 未勾选原版的候选不会移除，跳过双开探测以省掉每次选词解析的 PMS 查询。
                        if (!removeOriginal) continue;
                        boolean removeDual = selectedApps.contains(pkgName + "|999");
                        boolean hasDual = false;
                        try {
                            hasDual = callMethod(pm, "getPackageInfoAsUser", pkgName, 0, 999) != null;
                        } catch (Throwable ignore) {
                        }
                        if (!hasDual || removeDual) itr.remove();
                    }
                    param.setResult(resolved);
                } catch (Throwable t) {
                    if (!(t instanceof BadParcelableException))
                        XposedLog.e(TAG, getPackageName(), t);
                }
            }
        };

        hookAllMethods("com.android.server.pm.ComputerEngine", "queryIntentActivitiesInternal", hook);
    }
}
