package io.github.spingday97.xingzhizc;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "XingzhiZC";
    public static final String TARGET_PACKAGE = "air.tv.douyu.android";
    private static volatile boolean sInitialized = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) return;
        if (!TARGET_PACKAGE.equals(lpparam.processName)) return;

        Log.i(TAG, "Loading XingzhiZeroCopy standalone module");
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (sInitialized) return;
                sInitialized = true;
                Context ctx = (Context) param.args[0];
                XingzhiConfig.init(ctx);
                XingzhiZeroCopyBridge.install();
                XingzhiHook.hook(lpparam);
            }
        });
    }
}
