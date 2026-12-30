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
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import io.github.lingqiqi5211.ezhooktool.core.findAllMethods
import io.github.lingqiqi5211.ezhooktool.core.loadClassOrNull
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createAfterHooks
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 启动遮罩夜间调暗。
 *
 * 系统在启动应用时用「纯色窗口背景」铺满遮罩，浅色模式下那层接近纯白，夜里闪一下很刺眼。
 * 这里只处理**不透明的中性色**（max-min ≤ 16），把它按 CIE L* 反射到夜间地板值：
 * 纯白落到 #181818 附近，本身带灰阶差异的背景保留相对层次。
 * 品牌色、有图案的启动图（非中性色 / 半透明）原样返回，不动。
 */
object SplashBackgroundDimming : BaseHook() {

    private const val DRAWER = "com.android.wm.shell.startingsurface.SplashscreenContentDrawer"

    /** 夜间地板亮度：L* = 8 约为 #181818，与 ColorOS「适中」一致。 */
    private const val FLOOR_L = 8.0
    private const val NEUTRAL_SPREAD = 16

    override fun init() {
        val drawer = loadClassOrNull(DRAWER, classLoader)
        if (drawer == null) {
            XposedLog.w(TAG, packageName, "splash drawer absent: $DRAWER")
            return
        }
        var installed = 0
        drawer.findAllMethods { name("estimateTaskBackgroundColor") }.createAfterHooks {
            val original = it.result as? Int ?: return@createAfterHooks
            it.result = adapt(original, it.args.firstOrNull() as? Context)
        }
        installed++
        drawer.findAllMethods { name("getBGColorFromCache") }.createAfterHooks {
            val original = it.result as? Int ?: return@createAfterHooks
            it.result = adapt(original, null)
        }
        installed++
        XposedLog.i(TAG, packageName, "splash background dimming ready on $installed method(s)")
    }

    private fun adapt(color: Int, context: Context?): Int {
        // 只处理完全不透明、且三通道差很小的中性底色。
        if (color ushr 24 != 255) return color
        if (!isNeutral(color)) return color
        if (!isNight(context)) return color
        val lab = toLab(color)
        if (lab[0] <= 50.0) return color
        val lightness = FLOOR_L + ((100.0 - lab[0]) / 50.0) * (50.0 - FLOOR_L)
        return fromLab(lightness, lab[1], lab[2])
    }

    private fun isNeutral(color: Int): Boolean {
        val red = color ushr 16 and 0xFF
        val green = color ushr 8 and 0xFF
        val blue = color and 0xFF
        val max = maxOf(red, green, blue)
        val min = minOf(red, green, blue)
        return max - min <= NEUTRAL_SPREAD
    }

    private fun isNight(context: Context?): Boolean {
        val manager = context?.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        when (manager?.nightMode) {
            UiModeManager.MODE_NIGHT_YES -> return true
            UiModeManager.MODE_NIGHT_NO -> return false
        }
        val uiMode = context?.resources?.configuration?.uiMode
            ?: Resources.getSystem().configuration.uiMode
        return uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    // ---- sRGB <-> CIE L*a*b*（D65）----

    private fun toLab(color: Int): DoubleArray {
        val r = linear((color ushr 16 and 0xFF) / 255.0)
        val g = linear((color ushr 8 and 0xFF) / 255.0)
        val b = linear((color and 0xFF) / 255.0)
        val x = (0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / 0.95047
        val y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
        val z = (0.0193339 * r + 0.1191920 * g + 0.9503041 * b) / 1.08883
        val fx = pivot(x)
        val fy = pivot(y)
        val fz = pivot(z)
        return doubleArrayOf(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }

    private fun fromLab(l: Double, a: Double, b: Double): Int {
        val fy = (l + 16.0) / 116.0
        val fx = fy + a / 500.0
        val fz = fy - b / 200.0
        val x = 0.95047 * unpivot(fx)
        val y = unpivot(fy)
        val z = 1.08883 * unpivot(fz)
        val r = 3.2404542 * x - 1.5371385 * y - 0.4985314 * z
        val g = -0.9692660 * x + 1.8760108 * y + 0.0415560 * z
        val bl = 0.0556434 * x - 0.2040259 * y + 1.0572252 * z
        val alpha = 0xFF shl 24
        return alpha or (gamma(r) shl 16) or (gamma(g) shl 8) or gamma(bl)
    }

    private fun linear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun gamma(c: Double): Int {
        val clamped = c.coerceIn(0.0, 1.0)
        val encoded = if (clamped <= 0.0031308) clamped * 12.92
        else 1.055 * clamped.pow(1.0 / 2.4) - 0.055
        return (encoded * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun pivot(t: Double): Double =
        if (t > 0.008856) t.pow(1.0 / 3.0) else 7.787 * t + 16.0 / 116.0

    private fun unpivot(t: Double): Double {
        val cube = t * t * t
        return if (cube > 0.008856) cube else (t - 16.0 / 116.0) / 7.787
    }
}
