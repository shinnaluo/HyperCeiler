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

package com.sevtinge.hyperceiler.libhook.rules.fileexplorer;

import android.content.Context;
import android.content.SharedPreferences;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

/**
 * 文件管理「起始页：恢复上次位置」。
 * <p>
 * 文件管理器 9.3.2.3 的真机行为（jadx 反编译 FileExplorerTabActivity 确认）：
 * <ul>
 *   <li>当前导航项存在 {@code com.android.fileexplorer.util.FragmentNavInfo} 的静态字段 {@code fragmentNavId} 里；</li>
 *   <li>旋转/重建时 {@code onSaveInstanceState} 把它塞进 Bundle 的 {@code saved_navigation_id}；</li>
 *   <li>{@code onCreate} 里读回私有字段 {@code mSavedNavigationId}（默认 -1），</li>
 *   <li>再由 {@code restoreNavigationSelectionAfterRecreate(Navigator)} 调
 *       {@code navigator.selectNavigationItem(id, false)} 真正选中。</li>
 * </ul>
 * 也就是说「恢复上次位置」只在同一次实例重建里生效，冷启动时 Bundle 为空、{@code mSavedNavigationId} 恒为 -1，
 * 于是固定回到首页。这里做两件事：
 * <ol>
 *   <li>{@code onStop} / {@code onSaveInstanceState} 之后，把 {@code FragmentNavInfo.fragmentNavId}
 *       落到文件管理器进程自己的 SharedPreferences；</li>
 *   <li>{@code restoreNavigationSelectionAfterRecreate} 之前，如果 {@code mSavedNavigationId <= 0}，
 *       就用落盘的值补上，让系统自己的选中逻辑跑完。</li>
 * </ol>
 * 只改「选哪个导航项」，不碰任何视图与适配器；全程 try/catch，取不到就静默跳过。
 */
public class RestoreLastPage extends BaseHook {

    private static final String ACTIVITY = "com.android.fileexplorer.FileExplorerTabActivity";
    private static final String NAV_INFO = "com.android.fileexplorer.util.FragmentNavInfo";

    private static final String PREFS_NAME = "hyperceiler_fileexplorer";
    private static final String KEY_NAV_ID = "last_nav_id";

    private static final String FIELD_SAVED_NAV_ID = "mSavedNavigationId";
    private static final String FIELD_STATIC_NAV_ID = "fragmentNavId";

    @Override
    public void init() {
        if (findClassIfExists(ACTIVITY) == null) {
            XposedLog.w(TAG, getPackageName(),
                    "RestoreLastPage: " + ACTIVITY + " not found, skipped");
            return;
        }

        IMethodHook saver = new IMethodHook() {
            @Override
            public void after(HookParam param) {
                remember(param.getThisObject());
            }
        };

        try {
            hookAllMethods(ACTIVITY, "onStop", saver);
            hookAllMethods(ACTIVITY, "onSaveInstanceState", saver);
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(), "RestoreLastPage: hook save path failed: " + t);
        }

        try {
            hookAllMethods(ACTIVITY, "restoreNavigationSelectionAfterRecreate", new IMethodHook() {
                @Override
                public void before(HookParam param) {
                    restore(param.getThisObject());
                }
            });
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(),
                    "RestoreLastPage: hook restore path failed: " + t);
        }
    }

    private void remember(Object activity) {
        try {
            Class<?> navInfo = findClassIfExists(NAV_INFO);
            if (navInfo == null) return;
            int navId = getStaticIntField(navInfo, FIELD_STATIC_NAV_ID);
            if (navId <= 0) return;
            prefs(activity).edit().putInt(KEY_NAV_ID, navId).apply();
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(), "RestoreLastPage: remember failed: " + t);
        }
    }

    private void restore(Object activity) {
        try {
            int current = getIntField(activity, FIELD_SAVED_NAV_ID);
            if (current > 0) {
                // 系统自己已经有值（重建场景），不覆盖。
                return;
            }
            int saved = prefs(activity).getInt(KEY_NAV_ID, -1);
            if (saved <= 0) return;
            setIntField(activity, FIELD_SAVED_NAV_ID, saved);
            XposedLog.d(TAG, getPackageName(),
                    "RestoreLastPage: restoring nav id " + saved);
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(), "RestoreLastPage: restore failed: " + t);
        }
    }

    private SharedPreferences prefs(Object activity) {
        return ((Context) activity).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
