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
package com.sevtinge.hyperceiler.libhook.app;

import com.hchen.database.HookBase;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.libhook.base.BaseLoad;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableHdrEnhance;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableIdPhoto;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableMagicMatting;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableOcr;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableOcrForm;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnablePdf;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnablePhotoMovie;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableVideoEditor;
import com.sevtinge.hyperceiler.libhook.rules.gallery.EnableVideoPost;
import com.sevtinge.hyperceiler.libhook.rules.gallery.LongerTrashbinTime;
import com.sevtinge.hyperceiler.libhook.rules.screenshot.ScreenshotSaveMode;

@HookBase(targetPackage = "com.miui.gallery")
public class Gallery extends BaseLoad {

    @Override
    public void onPackageLoaded() {
        initHook(ScreenshotSaveMode.INSTANCE, PrefsBridge.getBoolean("screenshot_save_mode_keep_both"));
    }
}
