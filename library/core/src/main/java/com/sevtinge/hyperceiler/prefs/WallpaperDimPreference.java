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
package com.sevtinge.hyperceiler.prefs;

import static com.sevtinge.hyperceiler.common.utils.ShellUtils.checkRootPermission;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AttributeSet;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.preference.Preference;
import androidx.preference.PreferenceViewHolder;

import com.sevtinge.hyperceiler.common.log.AndroidLog;
import com.sevtinge.hyperceiler.core.R;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Android 17（HyperOS 4）移除了「深色模式调暗壁纸」的设置入口，旧键
 * {@code Settings.System.darken_wallpaper_under_dark_mode} 对普通壁纸已失效。
 * 这里直接调用系统壁纸服务的调暗量接口：写入一次并回读校验，失败不改变现状。
 */
public class WallpaperDimPreference extends Preference {

    /** 与 miwallpaper.xml 中强度滑杆的 key 保持一致，只读不写。 */
    public static final String KEY_DIM_AMOUNT = "prefs_key_system_framework_wallpaper_dim_amount";

    private static final int DEFAULT_PERCENT = 25;
    private static final String TAG = "WallpaperDimPreference";
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])(\\d{1,3}(?:\\.\\d+)?)");

    public WallpaperDimPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        holder.itemView.setOnClickListener(v -> applyDimAmount());
    }

    private int targetPercent() {
        int percent = DEFAULT_PERCENT;
        android.content.SharedPreferences prefs = null;
        try {
            if (getPreferenceManager() != null) prefs = getPreferenceManager().getSharedPreferences();
        } catch (Throwable ignored) {
        }
        if (prefs != null) {
            try {
                percent = prefs.getInt(KEY_DIM_AMOUNT, DEFAULT_PERCENT);
            } catch (ClassCastException notInt) {
                try {
                    percent = Math.round(prefs.getFloat(KEY_DIM_AMOUNT, DEFAULT_PERCENT));
                } catch (ClassCastException notFloat) {
                    try {
                        percent = Math.round(Float.parseFloat(prefs.getString(KEY_DIM_AMOUNT, String.valueOf(DEFAULT_PERCENT))));
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (percent < 0) percent = 0;
        if (percent > 100) percent = 100;
        return percent;
    }

    private void applyDimAmount() {
        Context context = getContext();
        if (checkRootPermission() != 0) {
            toast(context, context.getString(R.string.start_failed));
            return;
        }
        final int percent = targetPercent();
        final String target = String.format(java.util.Locale.US, "%.2f", percent / 100f);

        String output = execRoot("cmd wallpaper set-dim-amount " + target + " --user 0");
        List<Float> applied = readDimAmounts();
        if (!contains(applied, percent / 100f)) {
            // 部分版本不接受 --user，退回到不带参数的形式再试一次。
            output = output + execRoot("cmd wallpaper set-dim-amount " + target);
            applied = readDimAmounts();
        }

        if (contains(applied, percent / 100f)) {
            toast(context, context.getString(R.string.system_framework_wallpaper_dim_ok, describe(applied)));
            return;
        }
        if (applied.isEmpty()) {
            toast(context, context.getString(R.string.system_framework_wallpaper_dim_unsupported));
            return;
        }
        AndroidLog.w(TAG, "com.sevtinge.hyperceiler",
                "set wallpaper dim amount to " + target + " failed: " + output.trim()
                        + " readback=" + describe(applied));
        toast(context, context.getString(R.string.system_framework_wallpaper_dim_fail, describe(applied)));
    }

    private static List<Float> readDimAmounts() {
        List<Float> values = new ArrayList<>();
        String output = execRoot("cmd wallpaper get-dim-amount");
        Matcher matcher = NUMBER.matcher(output);
        while (matcher.find()) {
            try {
                float value = Float.parseFloat(matcher.group(1));
                if (value >= 0f && value <= 1f) values.add(value);
            } catch (NumberFormatException ignored) {
            }
        }
        return values;
    }

    private static boolean contains(List<Float> values, float expected) {
        for (float value : values) {
            if (Math.abs(value - expected) < 0.011f) return true;
        }
        return expected <= 0.001f && values.isEmpty();
    }

    private static String describe(List<Float> values) {
        if (values.isEmpty()) return "-";
        float max = 0f;
        for (float value : values) if (value > max) max = value;
        return String.format(java.util.Locale.US, "%d%%", Math.round(max * 100));
    }

    private static String execRoot(String command) {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec("su");
            DataOutputStream os = new DataOutputStream(process.getOutputStream());
            os.writeBytes(command + "\n");
            os.flush();
            os.writeBytes("exit\n");
            os.flush();
            StringBuilder builder = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) builder.append(line).append('\n');
            }
            process.waitFor();
            return builder.toString();
        } catch (Exception e) {
            AndroidLog.e(TAG, "com.sevtinge.hyperceiler", "exec failed: " + command, e);
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static void toast(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}
