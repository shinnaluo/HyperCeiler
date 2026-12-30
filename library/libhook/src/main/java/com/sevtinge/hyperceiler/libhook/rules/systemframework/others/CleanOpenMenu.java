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
import android.net.Uri;
import android.os.BadParcelableException;
import android.os.Handler;
import android.util.Pair;
import android.view.View;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefType;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefsChangeObserver;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;
import com.sevtinge.hyperceiler.libhook.utils.hookapi.tool.AppsTool;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

public class CleanOpenMenu extends BaseHook {

    Class<?> mPackageManagerService;
    private static final Pair<Boolean, Boolean> NOT_SELECTED = new Pair<>(false, false);

    @Override
    public void init() {

        mPackageManagerService = findClassIfExists("com.android.server.pm.PackageManagerService");

        findAndHookMethod(mPackageManagerService, "systemReady", new IMethodHook() {
            @Override
            public void after(HookParam param) {
                Context mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                Handler mHandler = (Handler) getObjectField(param.getThisObject(), "mHandler");
                new PrefsChangeObserver(mContext, mHandler, PrefType.Any, null, null) {
                    @Override
                    public void onChange(PrefType type, Uri uri, String name, Object def) {
                        try {
                            if (!name.contains("pref_key_system_framework_clean_open_apps")) return;

                            PrefsBridge.removeHookCache(name);
                            switch (type) {
                                case PrefType.StringSet ->
                                    PrefsBridge.putHookCache(name, PrefsBridge.getStringSet(name));

                                case PrefType.Integer ->
                                    PrefsBridge.putHookCache(name, PrefsBridge.getInt(name, 0));
                            }
                        } catch (Throwable t) {
                            XposedLog.e(TAG, getPackageName(), t);
                        }
                    }
                };
            }
        });

        IMethodHook hook = new IMethodHook() {
            @Override
            @SuppressWarnings("unchecked")
            public void after(HookParam param) {
                try {
                    Object[] args = param.getArgs();
                    if (args.length < 6) return;
                    if (args[0] == null) return;
                    // 这里只读取 Intent 的字段，不需要 clone：queryIntentActivitiesInternal
                    // 每次解析都会走到，clone 会按 extras 体积分配一个完整副本。
                    Intent intent = (Intent) args[0];
                    String action = intent.getAction();
                    if (!Intent.ACTION_VIEW.equals(action)) return;
                    // An explicit intent already names its target; removing it
                    // makes the system report the activity as non-existent.
                    if (intent.getComponent() != null || intent.getPackage() != null) return;
                    if (intent.hasExtra("HyperCeiler") && intent.getBooleanExtra("HyperCeiler", false))
                        return;
                    String scheme = intent.getScheme();
                    boolean validSchemes = "http".equals(scheme) || "https".equals(scheme) || "vnd.youtube".equals(scheme);
                    if (intent.getType() == null && !validSchemes) return;

                    Context mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                    String mimeType = getContentType(mContext, intent);

                    String key = "system_framework_clean_open_apps";
                    Set<String> selectedApps = PrefsBridge.getStringSet(key);
                    List<ResolveInfo> resolved = (List<ResolveInfo>) param.getResult();
                    if (resolved == null || resolved.isEmpty()) return;
                    List<ResolveInfo> original = new ArrayList<>(resolved);
                    ResolveInfo resolveInfo;
                    PackageManager pm = mContext.getPackageManager();
                    Iterator<ResolveInfo> itr = resolved.iterator();
                    while (itr.hasNext()) {
                        resolveInfo = itr.next();
                        String pkgName = resolveInfo.activityInfo.packageName;
                        Pair<Boolean, Boolean> isRemove = isRemoveApp(pkgName, selectedApps, mimeType);
                        // 未被勾选的候选不需要探测双开，省掉每次解析里 N 次 PMS 查询。
                        if (!isRemove.first) continue;
                        boolean hasDual = false;
                        try {
                            hasDual = callMethod(pm, "getPackageInfoAsUser", pkgName, 0, 999) != null;
                        } catch (Throwable ignore) {
                        }
                        if (!hasDual || isRemove.second) itr.remove();
                    }

                    // Never leave the caller with nowhere to go: if every
                    // handler was selected for cleaning, keep the full list.
                    if (resolved.isEmpty()) resolved.addAll(original);
                    param.setResult(resolved);
                } catch (Throwable t) {
                    if (!(t instanceof BadParcelableException)) XposedLog.e(TAG, getPackageName(), t);
                }
            }
        };

        hookAllMethods("com.android.server.pm.ComputerEngine", "queryIntentActivitiesInternal", hook);

        com.sevtinge.hyperceiler.libhook.base.BaseHook.hookAllMethods("miui.securityspace.XSpaceResolverActivityHelper$ResolverActivityRunner", null, "run", new IMethodHook() {
            @Override
            public void after(HookParam param) {
                Intent mOriginalIntent = (Intent) getObjectField(param.getThisObject(), "mOriginalIntent");
                if (mOriginalIntent == null) return;
                String action = mOriginalIntent.getAction();
                if (!Intent.ACTION_VIEW.equals(action)) return;
                // if (mOriginalIntent.getDataString() != null && mOriginalIntent.getDataString().contains(":")) return;

                Context mContext = (Context) getObjectField(param.getThisObject(), "mContext");
                String mAimPackageName = (String) getObjectField(param.getThisObject(), "mAimPackageName");
                if (mContext == null || mAimPackageName == null) return;
                Set<String> selectedApps = PrefsBridge.getStringSet("system_framework_clean_open_apps");
                String mimeType = getContentType(mContext, mOriginalIntent);
                Pair<Boolean, Boolean> isRemove = isRemoveApp(mAimPackageName, selectedApps, mimeType);

                View mRootView = (View) getObjectField(param.getThisObject(), "mRootView");
                int appResId1 = mContext.getResources().getIdentifier("app1", "id", "android.miui");
                int appResId2 = mContext.getResources().getIdentifier("app2", "id", "android.miui");
                View originalApp = mRootView.findViewById(appResId1);
                View dualApp = mRootView.findViewById(appResId2);
                if (isRemove.first) dualApp.performClick();
                else if (isRemove.second) originalApp.performClick();
            }
        });
        // if (!findAndHookMethodSilently(mPackageManagerService, "queryIntentActivitiesInternal", Intent.class, String.class, int.class, int.class, int.class, boolean.class, boolean.class, hook))
    }
    // if (!findAndHookMethodSilently(mPackageManagerService, "queryIntentActivitiesInternal", Intent.class, String.class, long.class, long.class, int.class, boolean.class, boolean.class, hook))
    //}


    /**
     * 判定某个候选是否被勾选清理。
     * 先看「打开方式」勾选集合：三种键（包名 / 包名|0 / 包名|999）都不在集合里就无需读取
     * mime 掩码，避免在每次 intent 解析里对每个候选各做两次偏好读取与字符串拼接。
     */
    private static Pair<Boolean, Boolean> isRemoveApp(String pkgName, Set<String> selectedApps, String mimeType) {
        boolean selectedOriginal = selectedApps.contains(pkgName) || selectedApps.contains(pkgName + "|0");
        boolean selectedDual = selectedApps.contains(pkgName + "|999");
        if (!selectedOriginal && !selectedDual) return NOT_SELECTED;
        String key = "system_framework_clean_open_apps";
        boolean removeOriginal = selectedOriginal
            && hideMimeType(PrefsBridge.getInt(key + "_" + pkgName + "|0", AppsTool.MimeType.ALL), mimeType);
        boolean removeDual = selectedDual
            && hideMimeType(PrefsBridge.getInt(key + "_" + pkgName + "|999", AppsTool.MimeType.ALL), mimeType);
        return new Pair<>(removeOriginal, removeDual);
    }

    private static String getContentType(Context context, Intent intent) {
        String scheme = intent.getScheme();
        boolean linkSchemes = "http".equals(scheme) || "https".equals(scheme) || "vnd.youtube".equals(scheme);
        String mimeType = intent.getType();
        if (mimeType == null && linkSchemes) mimeType = "link/*";
        if (mimeType == null && intent.getData() != null) try {
            mimeType = context.getContentResolver().getType(intent.getData());
        } catch (Throwable ignore) {
        }
        return mimeType;
    }

    private static boolean hideMimeType(int mimeFlags, String mimeType) {
        int dataType = AppsTool.MimeType.OTHERS;
        if (mimeType != null)
            if (mimeType.startsWith("image/")) dataType = AppsTool.MimeType.IMAGE;
            else if (mimeType.startsWith("audio/")) dataType = AppsTool.MimeType.AUDIO;
            else if (mimeType.startsWith("video/")) dataType = AppsTool.MimeType.VIDEO;
            else if (mimeType.startsWith("text/") ||
                    mimeType.startsWith("application/pdf") ||
                    mimeType.startsWith("application/msword") ||
                    mimeType.startsWith("application/vnd.ms-") ||
                    mimeType.startsWith("application/vnd.openxmlformats-"))
                dataType = AppsTool.MimeType.DOCUMENT;
            else if (mimeType.startsWith("application/vnd.android.package-archive") ||
                    mimeType.startsWith("application/zip") ||
                    mimeType.startsWith("application/x-zip") ||
                    mimeType.startsWith("application/octet-stream") ||
                    mimeType.startsWith("application/rar") ||
                    mimeType.startsWith("application/x-rar") ||
                    mimeType.startsWith("application/x-tar") ||
                    mimeType.startsWith("application/x-bzip") ||
                    mimeType.startsWith("application/gzip") ||
                    mimeType.startsWith("application/x-lz") ||
                    mimeType.startsWith("application/x-compress") ||
                    mimeType.startsWith("application/x-7z") ||
                    mimeType.startsWith("application/java-archive"))
                dataType = AppsTool.MimeType.ARCHIVE;
            else if (mimeType.startsWith("link/")) dataType = AppsTool.MimeType.LINK;
        return (mimeFlags & dataType) == dataType;
    }


}
