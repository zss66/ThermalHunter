package com.thermalhunter.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Legacy Xposed API 入口（仅由 assets/xposed_init 在旧版 Xposed / LSPosed 1.x 中加载）。
 * 现代 LSPosed 2.x（API 101/102）走 {@link ThermalHunterModule}，不会加载本类，
 * 从而在 API 102 下完全不依赖已移除的 {@code de.robv.android.xposed.*} 类。
 */
public class HookEntry implements IXposedHookLoadPackage, XposedBackend {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        HookCore.install(this, lpparam.packageName, lpparam.classLoader);
    }

    @Override
    public void hook(Method method, Callback callback) {
        XposedBridge.hookMethod(method, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Call c = new Call(param.thisObject, param.args);
                callback.before(c);
                if (c.resultOverridden) {
                    param.setResult(c.result);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Call c = new Call(param.thisObject, param.args);
                c.result = param.getResult();
                c.throwable = param.getThrowable();
                callback.after(c);
                if (c.resultOverridden) {
                    param.setResult(c.result);
                }
            }
        });
    }

    @Override
    public void log(String message) {
        XposedBridge.log(message);
    }
}
