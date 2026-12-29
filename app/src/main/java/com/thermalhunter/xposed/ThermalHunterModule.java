package com.thermalhunter.xposed;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 原生 libxposed API 102 入口（minApiVersion=101，targetApiVersion=102）。
 *
 * LSPosed 2.x 在模块声明 targetApiVersion=102 时会彻底移除 legacy de.robv.android.xposed.*
 * 类加载可见性，因此本类与 {@link HookCore} 完全使用原生 {@code io.github.libxposed.api}
 * 拦截器链（{@code hook(method).intercept(chain -> ...)}），不引用任何 legacy Xposed 类。
 */
public final class ThermalHunterModule extends XposedModule implements XposedBackend {

    private static final String TAG = "ThermalHunter";
    private static final Object[] EMPTY_ARGS = new Object[0];

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        try {
            HookCore.install(this, "android", param.getClassLoader());
        } catch (Throwable t) {
            log("ThermalHunter: system-server install failed: " + t);
        }
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        try {
            String pkg = param.getPackageName();
            if ("system".equals(pkg)) pkg = "android";
            HookCore.install(this, pkg, param.getDefaultClassLoader());
        } catch (Throwable t) {
            log("ThermalHunter: package install failed: " + t);
        }
    }

    @Override
    public void hook(Method method, Callback callback) {
        final boolean noArgs = method.getParameterCount() == 0;
        super.hook(method).intercept(chain -> {
            Object[] args = noArgs ? EMPTY_ARGS : chain.getArgs().toArray();
            Call call = new Call(chain.getThisObject(), args);
            try {
                callback.before(call);
            } catch (Throwable ignored) {
            }
            if (call.resultOverridden) {
                return call.result;
            }
            try {
                call.result = chain.proceed();
            } catch (Throwable t) {
                call.throwable = t;
            }
            try {
                callback.after(call);
            } catch (Throwable ignored) {
            }
            if (call.resultOverridden) {
                return call.result;
            }
            if (call.throwable != null) {
                throw call.throwable;
            }
            return call.result;
        });
    }

    @Override
    public void log(String message) {
        try {
            super.log(Log.INFO, TAG, message);
        } catch (Throwable t) {
            Log.i(TAG, message);
        }
    }
}
