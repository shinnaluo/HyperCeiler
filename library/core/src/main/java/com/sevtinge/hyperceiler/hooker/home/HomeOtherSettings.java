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
package com.sevtinge.hyperceiler.hooker.home;

import static com.sevtinge.hyperceiler.libhook.utils.api.DeviceHelper.Miui.isPad;
import static com.sevtinge.hyperceiler.libhook.utils.api.DeviceHelper.System.isHyperOSVersion;
import static com.sevtinge.hyperceiler.libhook.utils.api.DeviceHelper.System.isMoreHyperOSVersion;

import android.content.Context;
import android.net.Uri;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.preference.Preference;
import androidx.preference.SwitchPreference;

import com.sevtinge.hyperceiler.core.R;
import com.sevtinge.hyperceiler.dashboard.DashboardFragment;
import com.sevtinge.hyperceiler.utils.IconPackInspector;
import com.sevtinge.hyperceiler.utils.IconPackMtzExporter;
import com.sevtinge.hyperceiler.utils.IconPackStore;

import java.io.File;
import java.io.InputStream;

public class HomeOtherSettings extends DashboardFragment {

    SwitchPreference mMoveToMinusOneScreen;
    SwitchPreference mWindowedMode;
    SwitchPreference mShareAPK;
    SwitchPreference mEnableMoreSettings;
    SwitchPreference mHideReportText;
    SwitchPreference mDisablePreLoad;
    Preference mIconPackProbe;

    /** Icon pack import step one: read an OPPO/ColorOS pack without changing anything yet. */
    private final ActivityResultLauncher<String[]> mIconPackLauncher =
        registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::inspectIconPack);


    @Override
    public int getPreferenceScreenResId() {
        if (isMoreHyperOSVersion(3f)) {
            return R.xml.home_other_new;
        }
        return R.xml.home_other;
    }

    @Override
    public void initPrefs() {
        if (isMoreHyperOSVersion(3f)) {
            mMoveToMinusOneScreen = findPreference("prefs_key_home_widget_allow_moved_to_minus_one_screen");
            if (isPad() && !isHyperOSVersion(4f)) setFuncHint(mMoveToMinusOneScreen, 1);
        }

        mWindowedMode = findPreference("prefs_key_home_other_freeform_shortcut_menu");
        mShareAPK = findPreference("prefs_key_home_other_allow_share_apk");
        SwitchPreference nativeShare = findPreference("prefs_key_home_other_share_apk_native");
        if (nativeShare != null) nativeShare.setVisible(isHyperOSVersion(4f));
        mHideReportText = findPreference("prefs_key_home_title_hide_report_text");
        mDisablePreLoad = findPreference("prefs_key_home_other_disable_prestart");

        if (isPad() && !isHyperOSVersion(4f)) {
            setFuncHint(mWindowedMode, 2);
            setFuncHint(mShareAPK, 1);
            setFuncHint(mHideReportText, 1);
            setFuncHint(mDisablePreLoad, 1);
        }

        mEnableMoreSettings = findPreference("prefs_key_home_other_mi_pad_enable_more_setting");
        mEnableMoreSettings.setVisible(isPad() && !isMoreHyperOSVersion(3f));

        mIconPackProbe = findPreference("prefs_key_home_other_icon_pack_probe");
        if (mIconPackProbe != null) {
            mIconPackProbe.setOnPreferenceClickListener(preference -> {
                mIconPackLauncher.launch(new String[] {"*/*"});
                return true;
            });
            refreshIconPackSummary(getContext());
        }
        Preference clear = findPreference("prefs_key_home_other_icon_pack_clear");
        if (clear != null) {
            clear.setOnPreferenceClickListener(preference -> {
                IconPackStore.Pack newest = IconPackStore.newest(getContext());
                boolean removed = newest != null && IconPackStore.delete(getContext(), newest.id);
                if (removed && getContext() != null) {
                    Toast.makeText(getContext(), R.string.home_other_icon_pack_cleared,
                        Toast.LENGTH_SHORT).show();
                }
                refreshIconPackSummary(getContext());
                return true;
            });
        }
        Preference export = findPreference("prefs_key_home_other_icon_pack_export");
        if (export != null) {
            export.setOnPreferenceClickListener(preference -> {
                exportIconPack();
                return true;
            });
        }
        HomeOS4AdaptationGate.apply(getPreferenceScreen(), getPreferenceScreenResId());
    }

    private void exportIconPack() {
        Context context = getContext();
        if (context == null) return;
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            CharSequence message;
            try {
                IconPackMtzExporter.Result result = IconPackMtzExporter.exportNewest(appContext);
                message = result == null
                    ? appContext.getString(R.string.home_other_icon_pack_export_none)
                    : appContext.getString(R.string.home_other_icon_pack_export_done,
                        result.displayName, result.icons);
            } catch (Throwable error) {
                message = appContext.getString(R.string.home_other_icon_pack_export_failed,
                    String.valueOf(error));
            }
            final CharSequence text = message;
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                Context current = getContext();
                if (current != null) Toast.makeText(current, text, Toast.LENGTH_LONG).show();
            });
        }, "iconpack-export").start();
    }

    private void refreshIconPackSummary(Context context) {
        if (mIconPackProbe == null || context == null) return;
        IconPackStore.Pack newest = IconPackStore.newest(context);
        if (newest == null) {
            mIconPackProbe.setSummary(R.string.home_other_icon_pack_none);
            return;
        }
        mIconPackProbe.setSummary(getString(R.string.home_other_icon_pack_imported,
            newest.apps, newest.icons, newest.missing));
    }

    private void inspectIconPack(Uri uri) {
        if (uri == null) return;
        Context context = getContext();
        if (context == null) return;
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            IconPackInspector.Report report;
            IconPackStore.Pack pack = null;
            File staged = new File(appContext.getCacheDir(), "iconpack_import.apk");
            try (InputStream in = appContext.getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    report = IconPackInspector.failure("无法读取所选文件");
                } else {
                    copyTo(in, staged);
                    report = IconPackInspector.inspect(staged);
                    if (report.succeeded()) {
                        pack = IconPackStore.importPack(appContext, staged, String.valueOf(uri));
                    }
                }
            } catch (Throwable error) {
                report = IconPackInspector.failure(String.valueOf(error));
            } finally {
                if (staged.exists() && !staged.delete()) staged.deleteOnExit();
            }
            File target = new File(appContext.getExternalFilesDir(null), "iconpack_report.txt");
            String path = target.getAbsolutePath();
            try {
                IconPackInspector.writeReport(target, report, String.valueOf(uri));
            } catch (Throwable error) {
                path = String.valueOf(error);
            }
            final IconPackInspector.Report result = report;
            final IconPackStore.Pack imported = pack;
            final String reportPath = path;
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> publishIconPackResult(result, imported, reportPath));
        }, "iconpack-import").start();
    }

    private static void copyTo(InputStream in, File target) throws java.io.IOException {
        try (java.io.OutputStream out = new java.io.FileOutputStream(target)) {
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
    }

    private void publishIconPackResult(IconPackInspector.Report report, IconPackStore.Pack pack,
                                       String reportPath) {
        Context context = getContext();
        if (context == null) return;
        CharSequence summary;
        if (!report.succeeded()) {
            summary = context.getString(R.string.home_other_icon_pack_probe_fail, report.error);
        } else if (pack == null) {
            summary = context.getString(R.string.home_other_icon_pack_probe_ok,
                report.mapping.size(), report.matchedCount, report.missingCount);
        } else {
            summary = context.getString(R.string.home_other_icon_pack_imported,
                pack.apps, pack.icons, pack.missing) + "\n" + reportPath;
        }
        if (mIconPackProbe != null) mIconPackProbe.setSummary(summary);
        Toast.makeText(context, report.describe() + "\n\n" + reportPath,
            Toast.LENGTH_LONG).show();
    }

}
