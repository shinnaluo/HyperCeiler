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
package com.sevtinge.hyperceiler.libhook.rules.systemui.other

import android.app.UiModeManager
import android.app.WallpaperManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 壁纸调暗跟随深色模式。
 *
 * Android 17 去掉了「深色模式调暗壁纸」的系统入口，模块侧原本只能在设置里点一下写一次调暗量。
 * 这里在 SystemUI（system uid，所有权限检查直接放行）里常驻一个配置回调：
 * 深色模式生效时写入「调暗强度」，切回浅色时写 0，切完立刻生效，不必再去设置页点按钮。
 *
 * 写入优先走 WallpaperManager.setWallpaperDimAmount，失败再退回 `cmd wallpaper set-dim-amount`。
 * 两条路都失败时只打日志，不改变现状，也不抛到宿主进程。
 */
object WallpaperDimFollowDark : BaseHook() {

    private const val KEY_AMOUNT = "system_framework_wallpaper_dim_amount"
    private const val DEFAULT_PERCENT = 25

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperCeilerWallpaperDim").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val applying = AtomicBoolean(false)
    private val installedNight = AtomicBoolean(false)

    override fun init() {
        BaseHook.runOnApplicationAttach { context -> install(context) }
    }

    private fun install(context: Context) {
        val callbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                sync(context)
            }

            override fun onLowMemory() {}
        }
        try {
            context.registerComponentCallbacks(callbacks)
            BaseHook.registerHotReloadCleanup {
                try {
                    context.unregisterComponentCallbacks(callbacks)
                } catch (ignored: Throwable) {
                }
            }
        } catch (t: Throwable) {
            XposedLog.w(TAG, packageName, "wallpaper dim follow: register callbacks failed", t)
            return
        }
        XposedLog.i(TAG, packageName, "wallpaper dim follows dark mode")
        sync(context)
    }

    private fun sync(context: Context) {
        val night = isNight(context)
        if (installedNight.getAndSet(night) == night) return
        if (!applying.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    val percent = readPercent()
                    val amount = if (night) percent / 100f else 0f
                    val ok = applyByManager(context, amount) || applyByCmd(amount)
                    if (ok) {
                        XposedLog.i(TAG, packageName, "wallpaper dim -> $percent% (night=$night)")
                    } else {
                        XposedLog.w(TAG, packageName, "wallpaper dim follow: apply failed (night=$night)")
                    }
                } catch (t: Throwable) {
                    XposedLog.w(TAG, packageName, "wallpaper dim follow: apply threw", t)
                } finally {
                    applying.set(false)
                }
            }
        } catch (t: Throwable) {
            applying.set(false)
            XposedLog.w(TAG, packageName, "wallpaper dim follow: submit failed", t)
        }
    }

    private fun readPercent(): Int {
        val raw = try {
            PrefsBridge.getInt(KEY_AMOUNT, DEFAULT_PERCENT)
        } catch (t: Throwable) {
            DEFAULT_PERCENT
        }
        return raw.coerceIn(0, 100)
    }

    private fun applyByManager(context: Context, amount: Float): Boolean {
        return try {
            val manager = WallpaperManager.getInstance(context)
            val method = WallpaperManager::class.java
                .getMethod("setWallpaperDimAmount", Float::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(manager, amount)
            true
        } catch (t: Throwable) {
            XposedLog.w(TAG, packageName, "wallpaper dim follow: manager path failed", t)
            false
        }
    }

    private fun applyByCmd(amount: Float): Boolean {
        return try {
            val value = String.format(java.util.Locale.US, "%.2f", amount)
            val process = ProcessBuilder("cmd", "wallpaper", "set-dim-amount", value)
                .redirectErrorStream(true)
                .start()
            process.waitFor()
            process.destroy()
            true
        } catch (t: Throwable) {
            XposedLog.w(TAG, packageName, "wallpaper dim follow: cmd path failed", t)
            false
        }
    }

    private fun isNight(context: Context): Boolean {
        val manager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        when (manager?.nightMode) {
            UiModeManager.MODE_NIGHT_YES -> return true
            UiModeManager.MODE_NIGHT_NO -> return false
        }
        val uiMode = context.resources.configuration.uiMode
        return uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}
