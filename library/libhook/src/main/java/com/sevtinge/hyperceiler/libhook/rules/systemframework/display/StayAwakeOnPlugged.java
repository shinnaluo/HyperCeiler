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
package com.sevtinge.hyperceiler.libhook.rules.systemframework.display;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefType;
import com.sevtinge.hyperceiler.common.utils.prefs.PrefsChangeObserver;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;
import com.sevtinge.hyperceiler.libhook.utils.api.ContextUtils;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

/**
 * 充电时保持屏幕常亮（对应开发者选项「保持唤醒」语义）。
 * 开启：写入 STAY_ON_WHILE_PLUGGED_IN = AC|USB|WIRELESS = 7；关闭：回写 0 交还系统策略。
 * 仅在充电期间生效，拔电后按系统策略正常熄屏。
 * 注意：OLED 长期常亮存在烧屏风险，仅供调试/短时使用。
 */
public class StayAwakeOnPlugged extends BaseHook {

    private static final String TAG = "StayAwakeOnPlugged";
    private static final String PREF_KEY = "prefs_key_system_framework_stay_awake_on_plugged";
    // 充电方式位掩码：AC=1、USB=2、WIRELESS=4；全开=7，关闭=0。
    private static final int KEEP_AWAKE_WHEN_PLUGGED = 7;
    private static final int DO_NOT_KEEP_AWAKE = 0;

    private Context mContext;

    @Override
    public void init() {
        Class<?> pms = findClassIfExists("com.android.server.pm.PackageManagerService");
        if (pms == null) return;

        findAndHookMethod(pms, "systemReady", new IMethodHook() {
            @Override
            public void after(HookParam param) {
                Context context = (Context) getObjectField(param.getThisObject(), "mContext");
                if (context == null) {
                    context = ContextUtils.getContextNoError(ContextUtils.FlAG_ONLY_ANDROID);
                }
                if (context == null) return;
                mContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;

                applyState(mContext);

                Handler handler = new Handler(mContext.getMainLooper());
                PrefsChangeObserver observer = new PrefsChangeObserver(
                    mContext, handler, true, PrefType.Boolean, PREF_KEY, false
                ) {
                    @Override
                    public void onChange(PrefType type, Uri uri, String name, Object def) {
                        applyState(mContext);
                    }
                };
                registerContentObserverHotReloadCleanup(mContext.getContentResolver(), observer);
            }
        });
    }

    private void applyState(Context context) {
        try {
            boolean enabled = PrefsBridge.getBoolean(PREF_KEY, false);
            int value = enabled ? KEEP_AWAKE_WHEN_PLUGGED : DO_NOT_KEEP_AWAKE;
            Settings.Global.putInt(context.getContentResolver(),
                Settings.Global.STAY_ON_WHILE_PLUGGED_IN, value);
        } catch (Throwable t) {
            XposedLog.w(TAG, getPackageName(), "Failed to apply stay-awake setting", t);
        }
    }
}
