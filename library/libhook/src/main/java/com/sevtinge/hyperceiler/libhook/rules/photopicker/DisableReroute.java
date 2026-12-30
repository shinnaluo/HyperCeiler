package com.sevtinge.hyperceiler.libhook.rules.photopicker;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;

import com.sevtinge.hyperceiler.libhook.base.BaseHook;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;

public class DisableReroute extends BaseHook {
    @Override
    public void init() {
        // 旧路径：把重路由结果指向系统文件选择器。类不存在时跳过，不能让它抛断后面的挂点。
        Class<?> hyperMainActivity = findClassIfExists("com.android.photopicker.hyper.HyperMainActivity");
        if (hyperMainActivity != null) {
            findAndHookMethod(hyperMainActivity, "getHyperFilePickerName", new IMethodHook() {
                @Override
                public void before(HookParam param) {
                    Intent intent = new Intent("android.intent.action.OPEN_DOCUMENT");
                    intent.addCategory("android.intent.category.OPENABLE");
                    intent.setType("*/*");
                    PackageManager packageManager = (PackageManager) callMethod(param.getThisObject(), "getPackageManager");
                    ComponentName componentName = intent.resolveActivity(packageManager);
                    param.setResult(componentName);
                }
            });
        }

        // OS4：重路由改由 DeviceConfig 开关驱动，直接读成 false 就等于不重路由
        findAndHookMethod("android.provider.DeviceConfig", "getBoolean", String.class, String.class, boolean.class, new IMethodHook() {
            @Override
            public void after(HookParam param) {
                Object[] args = param.getArgs();
                if ("securitycenter".equals(args[0]) && "hyper_refer_file_picker".equals(args[1])) {
                    param.setResult(false);
                }
            }
        });
    }
}
