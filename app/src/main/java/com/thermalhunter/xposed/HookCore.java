package com.thermalhunter.xposed;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.SystemClock;

import com.thermalhunter.core.RootHidePolicy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * LSPosed 入口。
 * 作用域：
 *   - android (system_server)：统计每个应用的 PARTIAL 唤醒锁持有时长与唤醒型闹钟次数，
 *     周期性写入 /data/system/thermalhunter/stats.json，由 root 端读取。
 *   - com.thermalhunter：让 App 知道模块已被 LSPosed 激活。
 *
 * VPN / 代理隐身只在 system_server 层实现：按 /data/system/thermalhunter/vpnhide.json 名单，
 * 把交给目标应用的 NetworkCapabilities 抹掉 VPN 标志，并隐藏默认代理 / LinkProperties 里的 HttpProxy。
 * 用户只需在 App 里勾选一次，无需再到 LSPosed 里给每个应用加作用域。
 *
 * 原则：任何异常都吞掉，绝不能让 system_server 崩溃。
 */
final class HookCore {
    private HookCore() {}

    private static final String TAG = "ThermalHunter: ";
    static final String STATS_DIR = "/data/system/thermalhunter";
    static final String STATS_FILE = STATS_DIR + "/stats.json";
    private static final int PARTIAL_WAKE_LOCK = 0x00000001;
    private static final int WAKE_LOCK_LEVEL_MASK = 0x0000ffff;

    /**
     * 统一安装入口：由原生 libxposed API 102 入口（ThermalHunterModule）与
     * legacy 入口（HookEntry）通过 XposedBackend 共用，本类不引用任何框架特定类。
     */
    private static volatile XposedBackend sBackend;

    private static final java.util.concurrent.atomic.AtomicBoolean sSelfInstalled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean sSystemInstalled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static void install(XposedBackend backend, String packageName, ClassLoader cl) {
        sBackend = backend;
        if ("com.thermalhunter".equals(packageName)) {
            if (!sSelfInstalled.compareAndSet(false, true)) return;
            try {
                XposedBackend.findAndHookMethod(backend, "com.thermalhunter.core.ModuleStatus", cl,
                        "isActive", new Class<?>[0], XposedBackend.returnConstant(true));
            } catch (Throwable t) {
                sSelfInstalled.set(false);
                sBackend.log(TAG + "self hook failed: " + t);
            }
            return;
        }
        // LSPosed 只会在 system_server 中以 "android" 回调
        if ("android".equals(packageName)) {
            if (!sSystemInstalled.compareAndSet(false, true)) return;
            Stats.start();
            hookWakeLocks(cl);
            hookAlarms(cl);
            hookConnectivityHide(cl);
            hookScreenshotUnlock(cl);
            hookAppListHide(cl);
            hookAccessibilityHide(cl);
            hookSettingsDebugHide(cl);
            return;
        }
        // 其余包（含 system_server 托管的 providers.settings / telecom 等）一律不装 hook：
        // VPN / 代理隐身统一由上面 system_server 层按名单完成，应用进程内不再注入。
        // 这样用户只需在 App 里勾选一次，无需逐个配置 LSPosed 作用域。
    }

    // ---------------------------------------------------------------- VPN 隐身

    private static final int TRANSPORT_VPN = 4;
    private static final int NET_CAPABILITY_NOT_VPN = 15;

    // ---------------------------------------------------------------- system_server 级 config 缓存

    private static final long CONFIG_CHECK_INTERVAL_MS = 1_500L;
    private static final File PACKAGES_LIST_FILE = new File("/data/system/packages.list");
    private static final File VPN_HIDE_FILE = new File(STATS_DIR, "vpnhide.json");
    private static final File SHOT_FILE = new File(STATS_DIR, "screenshot.json");
    private static final File ROOT_HIDE_FILE = new File(STATS_DIR, "roothide.json");

    static final class RootHideState {
        static final RootHideState EMPTY = new RootHideState(
                false, false, Collections.emptySet(), Collections.emptySet(), Collections.emptySet());

        final boolean appListHide;
        final boolean debugHide;
        final Set<Integer> targetAppIds;
        final Set<String> hiddenPkgs;
        final Set<Integer> hiddenAppIds;

        RootHideState(boolean appListHide, boolean debugHide,
                      Set<Integer> targetAppIds, Set<String> hiddenPkgs,
                      Set<Integer> hiddenAppIds) {
            this.appListHide = appListHide;
            this.debugHide = debugHide;
            this.targetAppIds = targetAppIds;
            this.hiddenPkgs = hiddenPkgs;
            this.hiddenAppIds = hiddenAppIds;
        }
    }

    /** 目标应用的 appId 集合（名单里包名解析出的 uid），按 mtime 节流刷新。 */
    private static final ConfigMtimeCache<Set<Integer>> sVpnHideCache =
            new ConfigMtimeCache<>(CONFIG_CHECK_INTERVAL_MS, SystemClock::elapsedRealtime,
                    HookCore::loadAppIdsFromJsonArrayFile, Collections.emptySet());

    /** 截图解锁名单的 appId 集合（/data/system/thermalhunter/screenshot.json），按 mtime 节流刷新。 */
    private static final ConfigMtimeCache<Set<Integer>> sShotCache =
            new ConfigMtimeCache<>(CONFIG_CHECK_INTERVAL_MS, SystemClock::elapsedRealtime,
                    HookCore::loadAppIdsFromJsonArrayFile, Collections.emptySet());

    /** Root 隐身策略快照（/data/system/thermalhunter/roothide.json），按 mtime 节流刷新。 */
    private static final ConfigMtimeCache<RootHideState> sRootHideCache =
            new ConfigMtimeCache<>(CONFIG_CHECK_INTERVAL_MS, SystemClock::elapsedRealtime,
                    HookCore::loadRootHideState, RootHideState.EMPTY);

    /**
     * VPN 隐身总入口。Android 16 的 ConnectivityService 由 tethering mainline 模块的独立
     * ClassLoader 加载（service-connectivity.jar 不在 SYSTEMSERVERCLASSPATH），lpparam.classLoader
     * 找不到它；且开机早期 "connectivity" 服务可能尚未注册。故先尝试安装，失败则后台重试。
     */
    private static void hookConnectivityHide(ClassLoader cl) {
        if (installConnectivityHooks(cl)) return;
        Thread t = new Thread(() -> {
            for (int i = 0; i < 24; i++) { // 每 5s 一次，最多 2 分钟
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                if (installConnectivityHooks(cl)) return;
            }
            sBackend.log(TAG + "ConnectivityService never appeared; VPN hide disabled");
        }, "th-vpnhide-retry");
        t.setDaemon(true);
        t.start();
    }

    /** 解析并安装 NC + 代理两组 hook；ConnectivityService 尚不可用时返回 false。 */
    private static boolean installConnectivityHooks(ClassLoader cl) {
        Class<?> cs = findConnectivityService(cl);
        if (cs == null) return false;
        hookConnectivityVpn(cs);
        hookProxyHide(cs);
        return true;
    }

    /**
     * 找 ConnectivityService 类：先用 system_server 的 ClassLoader；找不到再从
     * ServiceManager 里 "connectivity" binder 实例拿它真正的（mainline 模块）ClassLoader。
     */
    private static Class<?> findConnectivityService(ClassLoader cl) {
        Class<?> cs = XposedBackend.findClassIfExists(
                "android.net.connectivity.com.android.server.ConnectivityService", cl);
        if (cs == null) cs = XposedBackend.findClassIfExists("com.android.server.ConnectivityService", cl);
        if (cs != null) return cs;
        try {
            // ServiceManager 是 @hide，反射调用
            Object b = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "connectivity");
            if (b == null) return null;
            ClassLoader bcl = b.getClass().getClassLoader();
            cs = XposedBackend.findClassIfExists(
                    "android.net.connectivity.com.android.server.ConnectivityService", bcl);
            if (cs == null) cs = XposedBackend.findClassIfExists("com.android.server.ConnectivityService", bcl);
            if (cs == null) cs = b.getClass();
            return cs;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 在 system_server 里 hook 「按调用方脱敏 NetworkCapabilities」的总闸：
     * 对隐身名单里的应用，把交给它的 NetworkCapabilities 克隆一份、抹掉 VPN 标志。
     * 拉取和回调两条路都经过此方法，native 调用方拿到的也是改过的 parcel。
     * 任何异常都吞掉，绝不能让 system_server 崩。
     */
    private static void hookConnectivityVpn(Class<?> cs) {
        try {
            XposedBackend.hookAllMethods(sBackend, cs, "createWithLocationInfoSanitizedIfNecessaryWhenParceled",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                Object nc = param.getResult();
                                if (nc == null || param.args.length < 4) return;
                                // 签名: (NetworkCapabilities, boolean includeLocationSensitiveInfo,
                                //        int callingPid, int callingUid, String pkg, String attributionTag)
                                // callingUid 是 args[3]（args[2] 是 pid）。回调路径也走这里，
                                // 此时 Binder.getCallingUid() 是 system_server 自己，必须用参数里的 uid。
                                Object uidArg = param.args[3];
                                if (!(uidArg instanceof Integer)) return;
                                int uid = (Integer) uidArg;
                                if (uid < 10000) return;
                                int appId = uid % 100000; // UserHandle.getAppId
                                if (!vpnHideAppIds().contains(appId)) return;
                                if (!Boolean.TRUE.equals(XposedBackend.callMethod(nc, "hasTransport", TRANSPORT_VPN))) {
                                    return;
                                }
                                // 克隆后改造，绝不动原对象
                                Object copy = nc.getClass().getConstructor(nc.getClass()).newInstance(nc);
                                XposedBackend.callMethod(copy, "removeTransportType", TRANSPORT_VPN);
                                try {
                                    XposedBackend.callMethod(copy, "addCapability", NET_CAPABILITY_NOT_VPN);
                                } catch (Throwable ignored) {
                                }
                                param.setResult(copy);
                            } catch (Throwable t) {
                                // 吞掉：绝不影响 system_server
                            }
                        }
                    });
            sBackend.log(TAG + "ConnectivityService VPN source-hide installed");
        } catch (Throwable t) {
            sBackend.log(TAG + "CS hook failed: " + t);
        }
    }

    /**
     * VPN 的 LinkProperties 可能带 HttpProxy（VPN 应用设置的分流代理）。应用经
     * ConnectivityManager.getDefaultProxy() 拿到它——该 API 在本版本实际走 binder
     * getProxyForNetwork(Network)（getDefaultProxy 已不在 ConnectivityService 上）。
     * NetworkCapabilities 总闸拦不到这条路，故按调用方 uid 补一层：
     *   - getProxyForNetwork -> null
     *   - getLinkProperties / linkPropertiesRestrictedForCallerPermissions -> 克隆后抹掉 HttpProxy
     *     （后者是拉取 + NetworkCallback 回调两条路的共同出口，用参数里的 uid 区分）
     *   - 旧 API getNetworkInfo / getActiveNetworkInfo / getAllNetworkInfo 里的 VPN(17) -> WIFI(0)
     * binder 入口用 Binder.getCallingUid() 区分调用方；system_server 内部调用（uid 1000）
     * 不在名单里，不受影响。任何异常都吞掉。
     */
    private static void hookProxyHide(Class<?> cs) {
        try {
            int uh = XposedBackend.hookAllMethods(sBackend, cs, "getProxyForNetwork",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                int uid = Binder.getCallingUid();
                                if (uid < 10000) return;
                                int appId = uid % 100000;
                                if (vpnHideAppIds().contains(appId)) param.setResult(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sBackend.log(TAG + "proxy-hide getProxyForNetwork hooks=" + uh);
        } catch (Throwable t) {
            sBackend.log(TAG + "proxy-hide getProxyForNetwork failed: " + t);
        }
        // LinkProperties 拉取路径（binder getLinkProperties）
        try {
            int uh = XposedBackend.hookAllMethods(sBackend, cs, "getLinkProperties",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                Object lp = param.getResult();
                                if (lp == null) return;
                                int uid = Binder.getCallingUid();
                                if (uid < 10000) return;
                                int appId = uid % 100000;
                                if (!vpnHideAppIds().contains(appId)) return;
                                Object sanitized = sanitizeLinkProperties(lp);
                                if (sanitized != lp) param.setResult(sanitized);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sBackend.log(TAG + "proxy-hide getLinkProperties hooks=" + uh);
        } catch (Throwable t) {
            sBackend.log(TAG + "proxy-hide getLinkProperties failed: " + t);
        }
        // LinkProperties 回调路径：callCallbackForRequest 经此方法把 LP 交给 NetworkCallback，
        // 此时 Binder.getCallingUid() 是 system_server 自己，必须用参数里的 uid（args[2]）。
        // 签名: (LinkProperties, int callerPid, int callerUid)。拉取路径也会经过这里（幂等）。
        try {
            int uh = XposedBackend.hookAllMethods(sBackend, cs,
                    "linkPropertiesRestrictedForCallerPermissions",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                Object lp = param.getResult();
                                if (lp == null || param.args.length < 3) return;
                                Object uidArg = param.args[2];
                                if (!(uidArg instanceof Integer)) return;
                                int uid = (Integer) uidArg;
                                if (uid < 10000) return;
                                int appId = uid % 100000;
                                if (!vpnHideAppIds().contains(appId)) return;
                                Object sanitized = sanitizeLinkProperties(lp);
                                if (sanitized != lp) param.setResult(sanitized);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sBackend.log(TAG + "proxy-hide linkPropertiesRestricted hooks=" + uh);
        } catch (Throwable t) {
            sBackend.log(TAG + "proxy-hide linkPropertiesRestricted failed: " + t);
        }
        // 旧 API：NetworkInfo.getType() == TYPE_VPN(17) 也算 VPN，统一改成 WIFI(0)
        XposedBackend.Callback niHook = new XposedBackend.Callback() {
            @Override
            public void after(XposedBackend.Call param) {
                try {
                    int uid = Binder.getCallingUid();
                    if (uid < 10000) return;
                    int appId = uid % 100000;
                    if (!vpnHideAppIds().contains(appId)) return;
                    Object res = param.getResult();
                    if (res instanceof android.net.NetworkInfo[]) {
                        android.net.NetworkInfo[] arr = (android.net.NetworkInfo[]) res;
                        android.net.NetworkInfo[] copy = null;
                        for (int i = 0; i < arr.length; i++) {
                            android.net.NetworkInfo s = sanitizeNetworkInfo(arr[i]);
                            if (s != arr[i]) {
                                if (copy == null) copy = arr.clone();
                                copy[i] = s;
                            }
                        }
                        if (copy != null) param.setResult(copy);
                    } else if (res instanceof android.net.NetworkInfo) {
                        android.net.NetworkInfo ni = (android.net.NetworkInfo) res;
                        android.net.NetworkInfo s = sanitizeNetworkInfo(ni);
                        if (s != ni) param.setResult(s);
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        for (String name : new String[]{"getNetworkInfo", "getActiveNetworkInfo", "getAllNetworkInfo"}) {
            try {
                int uh = XposedBackend.hookAllMethods(sBackend, cs, name, niHook);
                sBackend.log(TAG + "proxy-hide " + name + " hooks=" + uh);
            } catch (Throwable t) {
                sBackend.log(TAG + "proxy-hide " + name + " failed: " + t);
            }
        }
    }

    /** VPN 类型的 NetworkInfo 换成 WIFI，其余原样返回。 */
    private static android.net.NetworkInfo sanitizeNetworkInfo(android.net.NetworkInfo ni) {
        if (ni == null || ni.getType() != android.net.ConnectivityManager.TYPE_VPN) return ni;
        android.net.NetworkInfo fake = new android.net.NetworkInfo(
                android.net.ConnectivityManager.TYPE_WIFI, 0, "WIFI", "");
        // getDetailedState/setDetailedState 是 @hide，走反射避免 hidden API 限制
        XposedBackend.callMethod(fake, "setDetailedState",
                XposedBackend.callMethod(ni, "getDetailedState"), null, ni.getExtraInfo());
        return fake;
    }

    /** 克隆并净化 LinkProperties：清除 HttpProxy、替换 VPN 接口名、移除 VPN stacked links 与路由接口泄露。 */
    private static Object sanitizeLinkProperties(Object lp) {
        try {
            boolean hasProxy = false;
            try {
                hasProxy = XposedBackend.callMethod(lp, "getHttpProxy") != null;
            } catch (Throwable ignored) {
            }
            boolean vpnIface = false;
            try {
                Object ifaceObj = XposedBackend.callMethod(lp, "getInterfaceName");
                vpnIface = ifaceObj instanceof String
                        && RootHidePolicy.isVpnInterfaceName((String) ifaceObj);
            } catch (Throwable ignored) {
            }
            List<String> vpnStackedIfaces = findVpnStackedInterfaces(lp);
            boolean vpnRoute = hasVpnRoute(lp);
            if (!hasProxy && !vpnIface && vpnStackedIfaces.isEmpty() && !vpnRoute) {
                return lp;
            }
            // 克隆后改造，绝不动原对象
            Object copy = lp.getClass().getConstructor(lp.getClass()).newInstance(lp);
            if (hasProxy) {
                try {
                    XposedBackend.callMethod(copy, "setHttpProxy", new Object[]{null});
                } catch (Throwable ignored) {
                }
            }
            if (vpnIface) {
                try {
                    XposedBackend.callMethod(copy, "setInterfaceName", "wlan0");
                } catch (Throwable ignored) {
                }
            }
            if (!vpnStackedIfaces.isEmpty()) {
                for (String sIface : vpnStackedIfaces) {
                    try {
                        XposedBackend.callMethod(copy, "removeStackedLink", sIface);
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (vpnRoute) {
                sanitizeLinkRoutes(copy);
            }
            return copy;
        } catch (Throwable ignored) {
            return lp;
        }
    }

    private static List<String> findVpnStackedInterfaces(Object lp) {
        List<String> matches = Collections.emptyList();
        try {
            Object stacked = XposedBackend.callMethod(lp, "getStackedLinks");
            if (!(stacked instanceof List)) return matches;
            for (Object sub : (List<?>) stacked) {
                if (sub == null) continue;
                Object ifaceObj = XposedBackend.callMethod(sub, "getInterfaceName");
                if (ifaceObj instanceof String
                        && RootHidePolicy.isVpnInterfaceName((String) ifaceObj)) {
                    if (matches.isEmpty()) matches = new ArrayList<>();
                    matches.add((String) ifaceObj);
                }
            }
        } catch (Throwable ignored) {
        }
        return matches;
    }

    private static boolean hasVpnRoute(Object lp) {
        try {
            Object routes = XposedBackend.callMethod(lp, "getRoutes");
            if (!(routes instanceof List)) return false;
            for (Object route : (List<?>) routes) {
                if (route == null) continue;
                Object rIface = XposedBackend.callMethod(route, "getInterface");
                if (rIface instanceof String
                        && RootHidePolicy.isVpnInterfaceName((String) rIface)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void sanitizeLinkRoutes(Object lpCopy) {
        try {
            Object routesObj = XposedBackend.callMethod(lpCopy, "getRoutes");
            if (!(routesObj instanceof List)) return;
            List<?> routes = (List<?>) routesObj;
            ArrayList<Object> rebuilt = new ArrayList<>(routes.size());
            boolean changed = false;
            for (Object route : routes) {
                if (route == null) continue;
                Object rIface = null;
                try {
                    rIface = XposedBackend.callMethod(route, "getInterface");
                } catch (Throwable ignored) {
                }
                if (rIface instanceof String && RootHidePolicy.isVpnInterfaceName((String) rIface)) {
                    changed = true;
                    Object cloned = cloneRouteWithInterface(route, "wlan0");
                    if (cloned != null) rebuilt.add(cloned);
                } else {
                    rebuilt.add(route);
                }
            }
            if (!changed) return;
            Field routesField = findField(lpCopy.getClass(), "mRoutes");
            if (routesField == null) return;
            routesField.setAccessible(true);
            routesField.set(lpCopy, rebuilt);
        } catch (Throwable ignored) {
        }
    }

    private static Object cloneRouteWithInterface(Object route, String iface) {
        try {
            Object dest = XposedBackend.callMethod(route, "getDestination");
            Object gw = XposedBackend.callMethod(route, "getGateway");
            Class<?> cls = route.getClass();
            try {
                int type = (Integer) XposedBackend.callMethod(route, "getType");
                for (Constructor<?> ctor : cls.getConstructors()) {
                    Class<?>[] pt = ctor.getParameterTypes();
                    if (pt.length == 4 && pt[2] == String.class && pt[3] == int.class
                            && (dest == null || pt[0].isInstance(dest))
                            && (gw == null || InetAddress.class.isAssignableFrom(pt[1]))) {
                        return ctor.newInstance(dest, gw, iface, type);
                    }
                }
            } catch (Throwable ignored) {
            }
            for (Constructor<?> ctor : cls.getConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 3 && pt[2] == String.class
                        && (dest == null || pt[0].isInstance(dest))
                        && (gw == null || InetAddress.class.isAssignableFrom(pt[1]))) {
                    return ctor.newInstance(dest, gw, iface);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    /** VPN 隐身名单包名 → appId 集合；按 mtime 节流刷新（最多 1.5 秒生效）。 */
    private static Set<Integer> vpnHideAppIds() {
        return sVpnHideCache.get(VPN_HIDE_FILE, PACKAGES_LIST_FILE);
    }

    /** 截图解锁名单包名 → appId 集合；按 mtime 节流刷新（最多 1.5 秒生效）。 */
    private static Set<Integer> shotAppIds() {
        return sShotCache.get(SHOT_FILE, PACKAGES_LIST_FILE);
    }

    /** Root 隐身策略快照；按 mtime 节流刷新（最多 1.5 秒生效）。 */
    private static RootHideState rootHideState() {
        return sRootHideCache.get(ROOT_HIDE_FILE, PACKAGES_LIST_FILE);
    }

    private static String readTextFile(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private static Set<String> parseStringArray(JSONArray arr) {
        if (arr == null || arr.length() == 0) return Collections.emptySet();
        Set<String> out = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            String p = arr.optString(i, "");
            if (!p.isEmpty()) out.add(p);
        }
        return Collections.unmodifiableSet(out);
    }

    private static Set<Integer> resolveAppIds(Set<String> pkgs, File pkgList) throws Exception {
        if (pkgs.isEmpty() || pkgList == null || !pkgList.exists()) {
            return Collections.emptySet();
        }
        Set<Integer> ids = new HashSet<>();
        try (BufferedReader br = new BufferedReader(new FileReader(pkgList))) {
            String line;
            while ((line = br.readLine()) != null) {
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                String pkg = line.substring(0, sp);
                if (!pkgs.contains(pkg)) continue;
                int sp2 = line.indexOf(' ', sp + 1);
                if (sp2 <= sp) continue;
                try {
                    ids.add(Integer.parseInt(line.substring(sp + 1, sp2)) % 100000);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Collections.unmodifiableSet(ids);
    }

    private static Set<Integer> loadAppIdsFromJsonArrayFile(File cfg, File pkgList) throws Exception {
        if (cfg == null || !cfg.exists()) return Collections.emptySet();
        JSONArray arr = new JSONArray(readTextFile(cfg));
        return resolveAppIds(parseStringArray(arr), pkgList);
    }

    private static String readLinesFile(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static RootHideState loadRootHideState(File cfg, File pkgList) throws Exception {
        if (cfg == null || !cfg.exists()) return RootHideState.EMPTY;
        JSONObject o = new JSONObject(readTextFile(cfg));
        boolean appListHide = o.optBoolean("appListHide", false);
        boolean debugHide = o.optBoolean("debugHide", false);
        Set<String> targets = parseStringArray(o.optJSONArray("targets"));
        Set<String> hiddenPkgs = parseStringArray(o.optJSONArray("hiddenPkgs"));
        Set<Integer> targetAppIds = resolveAppIds(targets, pkgList);
        String pkgListText = (pkgList != null && pkgList.exists()) ? readLinesFile(pkgList) : "";
        Set<Integer> hiddenAppIds = RootHidePolicy.resolveExclusiveHiddenAppIds(hiddenPkgs, pkgListText);
        return new RootHideState(appListHide, debugHide, targetAppIds, hiddenPkgs, hiddenAppIds);
    }

    // ---------------------------------------------------------------- 应用列表隐身 (API 30+)

    static void applyComputerEngineFilter(XposedBackend.Call param, RootHideState st) {
        if (param.args.length < 2 || param.args[0] == null
                || !(param.args[1] instanceof Integer)) {
            return;
        }
        int callingUid = (Integer) param.args[1];
        if (callingUid < 10000) return;
        if (st == null || !st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()) {
            return;
        }
        if (!st.targetAppIds.contains(callingUid % 100000)) {
            return;
        }
        Object targetSetting = param.args[0];
        String targetPkg = extractPkgName(targetSetting);
        if (targetPkg == null || targetPkg.isEmpty()) return;
        int targetAppId = extractAppId(targetSetting);
        if (RootHidePolicy.shouldFilterPackage(
                st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs,
                targetPkg, targetAppId)) {
            param.setResult(Boolean.TRUE);
        }
    }

    private static void hookAppListHide(ClassLoader cl) {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            XposedBackend.Callback filterHook = new XposedBackend.Callback() {
                @Override
                public void before(XposedBackend.Call param) {
                    try {
                        Integer callingUid = null;
                        Object targetSetting = null;
                        int uidIdx = -1;
                        // Android 13-16: (Computer, int callingUid, Object callingSetting, PackageStateInternal target, int userId)
                        if (param.args.length >= 4 && param.args[1] instanceof Integer) {
                            callingUid = (Integer) param.args[1];
                            targetSetting = param.args[3];
                        // Android 11-12: (int callingUid, SettingBase callingSetting, PackageSetting target, int userId)
                        } else if (param.args.length >= 3 && param.args[0] instanceof Integer) {
                            callingUid = (Integer) param.args[0];
                            targetSetting = param.args[2];
                        } else {
                            for (int i = 0; i < param.args.length; i++) {
                                if (param.args[i] instanceof Integer) {
                                    callingUid = (Integer) param.args[i];
                                    uidIdx = i;
                                    break;
                                }
                            }
                        }
                        if (callingUid == null || callingUid < 10000) return;
                        RootHideState st = rootHideState();
                        if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()) {
                            return;
                        }
                        if (!st.targetAppIds.contains(callingUid % 100000)) {
                            return;
                        }
                        if (targetSetting == null && uidIdx >= 0) {
                            for (int i = param.args.length - 1; i > uidIdx; i--) {
                                Object cand = param.args[i];
                                if (cand == null || cand instanceof Integer
                                        || cand instanceof Boolean || cand instanceof String) {
                                    continue;
                                }
                                if (extractPkgName(cand) != null) {
                                    targetSetting = cand;
                                    break;
                                }
                            }
                        }
                        if (targetSetting == null) return;
                        String targetPkg = extractPkgName(targetSetting);
                        if (targetPkg == null || targetPkg.isEmpty()) return;
                        int targetAppId = extractAppId(targetSetting);
                        if (RootHidePolicy.shouldFilterPackage(
                                st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs,
                                targetPkg, targetAppId)) {
                            param.setResult(Boolean.TRUE);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };

            // Android 13-16 优先 hook ComputerEngine.shouldFilterApplication(PackageStateInternal, int, ...)
            // 以及 AppsFilterBase.shouldFilterApplicationUsingCache / shouldFilterApplicationInternal：
            // 1) 覆盖 getInstalledPackages / getInstalledApplications / getPackageInfo / queryIntentActivities(含 applyPostResolutionFilter)
            // 2) 不与 HMA-OSS (独立 Zygisk LSPlant hook AppsFilterBase.shouldFilterApplication) 发生方法级覆盖冲突
            int ceCount = 0;
            Class<?> ceCls = XposedBackend.findClassIfExists("com.android.server.pm.ComputerEngine", cl);
            if (ceCls != null) {
                Method bestCe = findDeepestComputerEngineFilterMethod(ceCls);
                if (bestCe != null) {
                    bestCe.setAccessible(true);
                    sBackend.hook(bestCe, new XposedBackend.Callback() {
                        @Override
                        public void before(XposedBackend.Call param) {
                            try {
                                if (param.args.length < 2 || !(param.args[1] instanceof Integer)
                                        || ((Integer) param.args[1]) < 10000) {
                                    return;
                                }
                                applyComputerEngineFilter(param, rootHideState());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    ceCount = 1;
                }
            }

            int cacheCount = 0;
            int internalCount = 0;
            Class<?> base = XposedBackend.findClassIfExists("com.android.server.pm.AppsFilterBase", cl);
            if (base != null) {
                if (hasDeclaredNonAbstractMethod(base, "shouldFilterApplicationUsingCache")) {
                    cacheCount = XposedBackend.hookAllMethods(sBackend, base, "shouldFilterApplicationUsingCache",
                            new XposedBackend.Callback() {
                                @Override
                                public void before(XposedBackend.Call param) {
                                    try {
                                        if (param.args.length < 2
                                                || !(param.args[0] instanceof Integer)
                                                || !(param.args[1] instanceof Integer)) {
                                            return;
                                        }
                                        int callingUid = (Integer) param.args[0];
                                        if (callingUid < 10000) return;
                                        RootHideState st = rootHideState();
                                        if (!st.appListHide || st.targetAppIds.isEmpty()
                                                || st.hiddenAppIds.isEmpty()) {
                                            return;
                                        }
                                        int targetAppId = (Integer) param.args[1];
                                        if (RootHidePolicy.shouldFilterAppId(
                                                st.appListHide, callingUid, st.targetAppIds,
                                                st.hiddenAppIds, targetAppId)) {
                                            param.setResult(Boolean.TRUE);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            });
                }
                if (hasDeclaredNonAbstractMethod(base, "shouldFilterApplicationInternal")) {
                    internalCount = XposedBackend.hookAllMethods(sBackend, base, "shouldFilterApplicationInternal",
                            filterHook);
                }
            }

            int legacyCount = 0;
            if (ceCount == 0 && cacheCount == 0 && internalCount == 0) {
                Class<?> af = base != null ? base
                        : XposedBackend.findClassIfExists("com.android.server.pm.AppsFilter", cl);
                if (af != null && hasDeclaredNonAbstractMethod(af, "shouldFilterApplication")) {
                    legacyCount += XposedBackend.hookAllMethods(sBackend, af, "shouldFilterApplication", filterHook);
                }
                Class<?> impl = XposedBackend.findClassIfExists("com.android.server.pm.AppsFilterImpl", cl);
                if (impl != null && impl != af && hasDeclaredNonAbstractMethod(impl, "shouldFilterApplication")) {
                    legacyCount += XposedBackend.hookAllMethods(sBackend, impl, "shouldFilterApplication", filterHook);
                }
            }
            sBackend.log(TAG + "applist-hide hooks ce=" + ceCount
                    + " cache=" + cacheCount + " internal=" + internalCount + " legacy=" + legacyCount);
        } catch (Throwable t) {
            sBackend.log(TAG + "applist-hide AppsFilter hook failed: " + t);
        }

        try {
            Class<?> ce = XposedBackend.findClassIfExists("com.android.server.pm.ComputerEngine", cl);
            if (ce == null) {
                ce = XposedBackend.findClassIfExists("com.android.server.pm.PackageManagerService", cl);
            }
            if (ce == null) {
                sBackend.log(TAG + "applist-hide: ComputerEngine/PMS not found");
                return;
            }
            int u1 = XposedBackend.hookAllMethods(sBackend, ce, "getPackagesForUid",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                int callingUid = Binder.getCallingUid();
                                if (callingUid < 10000) return;
                                RootHideState st = rootHideState();
                                if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()) {
                                    return;
                                }
                                if (!st.targetAppIds.contains(callingUid % 100000)) return;
                                Object res = param.getResult();
                                if (!(res instanceof String[]) || param.args.length < 1
                                        || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                String[] orig = (String[]) res;
                                String[] filtered = RootHidePolicy.filterPackagesForUid(
                                        st.appListHide, callingUid, (Integer) param.args[0],
                                        st.targetAppIds, st.hiddenPkgs, orig);
                                if (filtered != orig) param.setResult(filtered);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            int u2 = XposedBackend.hookAllMethods(sBackend, ce, "getNameForUid",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                int callingUid = Binder.getCallingUid();
                                if (callingUid < 10000) return;
                                RootHideState st = rootHideState();
                                if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()) {
                                    return;
                                }
                                if (!st.targetAppIds.contains(callingUid % 100000)) return;
                                Object res = param.getResult();
                                if (!(res instanceof String) || param.args.length < 1
                                        || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                String orig = (String) res;
                                String filtered = RootHidePolicy.filterNameForUid(
                                        st.appListHide, callingUid, (Integer) param.args[0],
                                        st.targetAppIds, st.hiddenPkgs, orig);
                                if (filtered != orig) param.setResult(filtered);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            int u3 = XposedBackend.hookAllMethods(sBackend, ce, "getNamesForUids",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                int callingUid = Binder.getCallingUid();
                                if (callingUid < 10000) return;
                                RootHideState st = rootHideState();
                                if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()) {
                                    return;
                                }
                                if (!st.targetAppIds.contains(callingUid % 100000)) return;
                                Object res = param.getResult();
                                if (!(res instanceof String[]) || param.args.length < 1
                                        || !(param.args[0] instanceof int[])) {
                                    return;
                                }
                                int[] uids = (int[]) param.args[0];
                                String[] orig = (String[]) res;
                                String[] copy = null;
                                int len = Math.min(uids.length, orig.length);
                                for (int i = 0; i < len; i++) {
                                    String filtered = RootHidePolicy.filterNameForUid(
                                            st.appListHide, callingUid, uids[i],
                                            st.targetAppIds, st.hiddenPkgs, orig[i]);
                                    if (filtered != orig[i]) {
                                        if (copy == null) copy = orig.clone();
                                        copy[i] = filtered;
                                    }
                                }
                                if (copy != null) param.setResult(copy);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sBackend.log(TAG + "applist-hide uid hooks=" + (u1 + u2 + u3));
        } catch (Throwable t) {
            sBackend.log(TAG + "applist-hide UID hook failed: " + t);
        }
    }

    private static Method findDeepestComputerEngineFilterMethod(Class<?> ceCls) {
        Method best = null;
        for (Method m : ceCls.getDeclaredMethods()) {
            if (!"shouldFilterApplication".equals(m.getName())
                    || Modifier.isAbstract(m.getModifiers())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 2 || pt[1] != int.class) continue;
            if (pt[0].getSimpleName().contains("SharedUser")) continue;
            if (best == null || pt.length > best.getParameterTypes().length) {
                best = m;
            }
        }
        return best;
    }

    private static boolean hasDeclaredNonAbstractMethod(Class<?> cls, String name) {
        for (Method m : cls.getDeclaredMethods()) {
            if (name.equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())) {
                return true;
            }
        }
        return false;
    }

    private static String extractPkgName(Object setting) {
        if (setting == null) return null;
        try {
            Object v = XposedBackend.callMethod(setting, "getPackageName");
            if (v instanceof String) return (String) v;
        } catch (Throwable ignored) {
        }
        for (String field : new String[]{"name", "mName"}) {
            try {
                Object v = XposedBackend.getObjectField(setting, field);
                if (v instanceof String) return (String) v;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static int extractAppId(Object setting) {
        if (setting == null) return -1;
        try {
            Object v = XposedBackend.callMethod(setting, "getAppId");
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) {
        }
        for (String field : new String[]{"appId", "mAppId"}) {
            try {
                Object v = XposedBackend.getObjectField(setting, field);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 无障碍服务隐身 (system_server)

    private static final long STATE_FLAG_ACCESSIBILITY_ENABLED = 1L;

    /**
     * 在 system_server 层向受保护目标隐藏 hiddenPkgs 对应的无障碍服务（例如 GKD）：
     *   - getEnabledAccessibilityServiceList -> 返回过滤后的新 List（不修改原集合）
     *   - getInstalledAccessibilityServiceList -> 返回过滤后的新 ParceledListSlice / List
     *   - addClient -> 若所有已启用无障碍服务均在 hiddenPkgs 中，清除 STATE_FLAG_ACCESSIBILITY_ENABLED 位
     * 任何异常均吞掉，绝不影响 system_server。
     */
    private static void hookAccessibilityHide(ClassLoader cl) {
        try {
            Class<?> ams = XposedBackend.findClassIfExists(
                    "com.android.server.accessibility.AccessibilityManagerService", cl);
            if (ams == null) {
                sBackend.log(TAG + "a11y-hide: AccessibilityManagerService not found");
                return;
            }
            XposedBackend.Callback listFilter = new XposedBackend.Callback() {
                @Override
                public void after(XposedBackend.Call param) {
                    try {
                        if (param.getThrowable() != null) return;
                        int callingUid = Binder.getCallingUid();
                        if (callingUid < 10000) return;
                        Object res = param.getResult();
                        if (res == null) return;
                        Object filtered = filterAccessibilityServiceResult(res, callingUid, rootHideState());
                        if (filtered != res) param.setResult(filtered);
                    } catch (Throwable ignored) {
                    }
                }
            };
            int u1 = XposedBackend.hookAllMethods(sBackend, ams, "getEnabledAccessibilityServiceList", listFilter);
            int u2 = XposedBackend.hookAllMethods(sBackend, ams, "getInstalledAccessibilityServiceList", listFilter);
            int u3 = XposedBackend.hookAllMethods(sBackend, ams, "addClient", new XposedBackend.Callback() {
                @Override
                public void after(XposedBackend.Call param) {
                    try {
                        if (param.getThrowable() != null) return;
                        int callingUid = Binder.getCallingUid();
                        if (callingUid < 10000) return;
                        Object res = param.getResult();
                        if (!(res instanceof Long)) return;
                        long rawState = (Long) res;
                        if ((rawState & STATE_FLAG_ACCESSIBILITY_ENABLED) == 0L) return;
                        RootHideState st = rootHideState();
                        if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()
                                || !st.targetAppIds.contains(callingUid % 100000)) {
                            return;
                        }
                        int userId = (param.args.length >= 2 && param.args[1] instanceof Integer)
                                ? (Integer) param.args[1]
                                : (callingUid / 100000);
                        List<?> enabledServices = queryLiveEnabledAccessibilityServices(param.thisObject, userId);
                        long masked = maskAccessibilityClientState(rawState, enabledServices, callingUid, st);
                        if (masked != rawState) param.setResult(masked);
                    } catch (Throwable ignored) {
                    }
                }
            });
            sBackend.log(TAG + "a11y-hide hooks enabled=" + u1 + " installed=" + u2 + " client=" + u3);
        } catch (Throwable t) {
            sBackend.log(TAG + "a11y-hide hook failed: " + t);
        }
    }

    private static List<?> queryLiveEnabledAccessibilityServices(Object amsInstance, int userId) {
        if (amsInstance == null) return null;
        long token = Binder.clearCallingIdentity();
        try {
            Object res = XposedBackend.callMethod(amsInstance, "getEnabledAccessibilityServiceList", -1, userId);
            return res instanceof List ? (List<?>) res : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    static Object filterAccessibilityServiceResult(Object result, int callingUid, RootHideState st) {
        if (result == null || callingUid < 10000 || st == null
                || !st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()
                || !st.targetAppIds.contains(callingUid % 100000)) {
            return result;
        }
        if (result instanceof List) {
            List<?> orig = (List<?>) result;
            List<Object> filtered = filterAccessibilityList(orig, callingUid, st);
            return filtered != null ? filtered : result;
        }
        if (result.getClass().getSimpleName().contains("ParceledListSlice")) {
            try {
                Object listObj = XposedBackend.callMethod(result, "getList");
                if (!(listObj instanceof List)) return result;
                List<?> orig = (List<?>) listObj;
                List<Object> filtered = filterAccessibilityList(orig, callingUid, st);
                if (filtered == null) return result;
                return result.getClass().getConstructor(List.class).newInstance(filtered);
            } catch (Throwable ignored) {
                return result;
            }
        }
        return result;
    }

    private static List<Object> filterAccessibilityList(List<?> orig, int callingUid, RootHideState st) {
        if (orig == null || orig.isEmpty()) return null;
        List<Object> kept = null;
        int n = orig.size();
        for (int i = 0; i < n; i++) {
            Object item = orig.get(i);
            String pkg = extractAccessibilityServicePackage(item);
            String id = extractAccessibilityServiceId(item);
            boolean hide = RootHidePolicy.shouldHideAccessibilityService(
                    st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs, pkg, id);
            if (hide) {
                if (kept == null) {
                    kept = new ArrayList<>(n);
                    for (int j = 0; j < i; j++) kept.add(orig.get(j));
                }
            } else if (kept != null) {
                kept.add(item);
            }
        }
        return kept;
    }

    static long maskAccessibilityClientState(
            long clientState, List<?> enabledServices, int callingUid, RootHideState st) {
        if ((clientState & STATE_FLAG_ACCESSIBILITY_ENABLED) == 0L
                || enabledServices == null || enabledServices.isEmpty()
                || callingUid < 10000 || st == null
                || !st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()
                || !st.targetAppIds.contains(callingUid % 100000)) {
            return clientState;
        }
        for (Object item : enabledServices) {
            String pkg = extractAccessibilityServicePackage(item);
            String id = extractAccessibilityServiceId(item);
            if (!RootHidePolicy.shouldHideAccessibilityService(
                    st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs, pkg, id)) {
                return clientState;
            }
        }
        return clientState & ~STATE_FLAG_ACCESSIBILITY_ENABLED;
    }

    private static String extractAccessibilityServicePackage(Object info) {
        if (info == null) return null;
        try {
            Object ri = XposedBackend.callMethod(info, "getResolveInfo");
            if (ri != null) {
                Object si = XposedBackend.getObjectField(ri, "serviceInfo");
                if (si != null) {
                    Object pkg = XposedBackend.getObjectField(si, "packageName");
                    if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object cn = XposedBackend.callMethod(info, "getComponentName");
            if (cn != null) {
                Object pkg = XposedBackend.callMethod(cn, "getPackageName");
                if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String extractAccessibilityServiceId(Object info) {
        if (info == null) return null;
        try {
            Object id = XposedBackend.callMethod(info, "getId");
            if (id instanceof String && !((String) id).isEmpty()) return (String) id;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------------------------------------------------------- ADB / 开发者选项隐身

    private static void hookSettingsDebugHide(ClassLoader cl) {
        // API 29+ 优先 hook ContentProvider.call(String,String,String,Bundle) 与
        // ContentProvider.query(Uri,String[],Bundle,CancellationSignal)：
        // SettingsProvider 直接继承这两个 4 参方法，而 HMA-OSS 只 hook ContentProvider$Transport，
        // 在 ContentProvider 层拦截可彻底避免被 HMA-OSS 的独立 LSPlant 实例覆盖。
        int cpCall = 0;
        int cpQuery = 0;
        try {
            Class<?> cp = XposedBackend.findClassIfExists("android.content.ContentProvider", cl);
            if (cp != null && Build.VERSION.SDK_INT >= 29) {
                try {
                    XposedBackend.findAndHookMethod(sBackend, "android.content.ContentProvider", cl, "call",
                            new Class<?>[]{String.class, String.class, String.class, Bundle.class},
                            new XposedBackend.Callback() {
                                @Override
                                public void before(XposedBackend.Call param) {
                                    try {
                                        int callingUid = Binder.getCallingUid();
                                        if (callingUid < 10000 || !isSettingsProvider(param.thisObject)) return;
                                        RootHideState st = rootHideState();
                                        if (!st.debugHide || st.targetAppIds.isEmpty()
                                                || !st.targetAppIds.contains(callingUid % 100000)) {
                                            return;
                                        }
                                        Object methodObj = param.args[1];
                                        Object argObj = param.args[2];
                                        if (!(methodObj instanceof String) || !(argObj instanceof String)) {
                                            return;
                                        }
                                        String table = settingsTableFromCallMethod((String) methodObj);
                                        if (table == null) return;
                                        String spoofed = RootHidePolicy.spoofSettingValue(
                                                true, table, (String) argObj);
                                        if (spoofed == null) return;
                                        Bundle b = new Bundle();
                                        b.putString("value", spoofed);
                                        param.setResult(b);
                                    } catch (Throwable ignored) {
                                    }
                                }

                                @Override
                                public void after(XposedBackend.Call param) {
                                    try {
                                        if (param.getThrowable() != null) return;
                                        int callingUid = Binder.getCallingUid();
                                        if (callingUid < 10000) return;
                                        Object methodObj = param.args[1];
                                        Object argObj = param.args[2];
                                        if (!"GET_secure".equals(methodObj)
                                                || !isAccessibilitySettingKey(argObj)
                                                || !isSettingsProvider(param.thisObject)) {
                                            return;
                                        }
                                        RootHideState st = rootHideState();
                                        if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()
                                                || !st.targetAppIds.contains(callingUid % 100000)) {
                                            return;
                                        }
                                        Object res = param.getResult();
                                        if (!(res instanceof Bundle)) return;
                                        String orig = ((Bundle) res).getString("value");
                                        String filtered = filterSettingsAccessibilityValue(
                                                param.thisObject, callingUid, st, (String) argObj, orig);
                                        if (filtered != null && !filtered.equals(orig)) {
                                            Bundle b = new Bundle();
                                            b.putString("value", filtered);
                                            param.setResult(b);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            });
                    cpCall = 1;
                } catch (Throwable t) {
                    sBackend.log(TAG + "debug-hide ContentProvider.call failed: " + t);
                }
                try {
                    XposedBackend.findAndHookMethod(sBackend, "android.content.ContentProvider", cl, "query",
                            new Class<?>[]{Uri.class, String[].class, Bundle.class, CancellationSignal.class},
                            new XposedBackend.Callback() {
                                @Override
                                public void before(XposedBackend.Call param) {
                                    try {
                                        int callingUid = Binder.getCallingUid();
                                        if (callingUid < 10000 || !isSettingsProvider(param.thisObject)) return;
                                        RootHideState st = rootHideState();
                                        if (!st.debugHide || st.targetAppIds.isEmpty()
                                                || !st.targetAppIds.contains(callingUid % 100000)) {
                                            return;
                                        }
                                        Object uriObj = param.args[0];
                                        if (!(uriObj instanceof Uri)) return;
                                        Uri uri = (Uri) uriObj;
                                        if (!"settings".equals(uri.getAuthority())) return;
                                        List<String> segs = uri.getPathSegments();
                                        if (segs == null || segs.size() != 2) return;
                                        String key = segs.get(1);
                                        String spoofed = RootHidePolicy.spoofSettingValue(
                                                true, segs.get(0), key);
                                        if (spoofed == null) return;
                                        String[] proj = param.args[1] instanceof String[]
                                                ? (String[]) param.args[1] : null;
                                        param.setResult(buildSettingsCursor(proj, key, spoofed));
                                    } catch (Throwable ignored) {
                                    }
                                }

                                @Override
                                public void after(XposedBackend.Call param) {
                                    try {
                                        if (param.getThrowable() != null) return;
                                        int callingUid = Binder.getCallingUid();
                                        if (callingUid < 10000) return;
                                        Object uriObj = param.args[0];
                                        if (!(uriObj instanceof Uri)) return;
                                        Uri uri = (Uri) uriObj;
                                        if (!"settings".equals(uri.getAuthority())) return;
                                        List<String> segs = uri.getPathSegments();
                                        if (segs == null || segs.size() != 2
                                                || !"secure".equals(segs.get(0))
                                                || !isAccessibilitySettingKey(segs.get(1))
                                                || !isSettingsProvider(param.thisObject)) {
                                            return;
                                        }
                                        RootHideState st = rootHideState();
                                        if (!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()
                                                || !st.targetAppIds.contains(callingUid % 100000)) {
                                            return;
                                        }
                                        Object res = param.getResult();
                                        if (!(res instanceof Cursor)) return;
                                        String key = segs.get(1);
                                        String orig = readCursorValue((Cursor) res);
                                        String filtered = filterSettingsAccessibilityValue(
                                                param.thisObject, callingUid, st, key, orig);
                                        if (filtered != null && !filtered.equals(orig)) {
                                            try {
                                                Cursor c = (Cursor) res;
                                                if (!c.isClosed()) c.close();
                                            } catch (Throwable ignored) {
                                            }
                                            String[] proj = param.args[1] instanceof String[]
                                                    ? (String[]) param.args[1] : null;
                                            param.setResult(buildSettingsCursor(proj, key, filtered));
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            });
                    cpQuery = 1;
                } catch (Throwable t) {
                    sBackend.log(TAG + "debug-hide ContentProvider.query failed: " + t);
                }
            }
        } catch (Throwable t) {
            sBackend.log(TAG + "debug-hide ContentProvider hook failed: " + t);
        }

        if (cpCall > 0 || cpQuery > 0) {
            sBackend.log(TAG + "debug-hide ContentProvider hooks call=" + cpCall + " query=" + cpQuery);
            return;
        }

        // Legacy fallback when ContentProvider 4-arg methods are unavailable
        try {
            Class<?> transport = XposedBackend.findClassIfExists(
                    "android.content.ContentProvider$Transport", cl);
            if (transport == null) {
                sBackend.log(TAG + "debug-hide: ContentProvider$Transport not found");
                return;
            }
            int u1 = XposedBackend.hookAllMethods(sBackend, transport, "call",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                RootHideState st = rootHideState();
                                if (!st.debugHide || st.targetAppIds.isEmpty()) return;
                                int callingUid = Binder.getCallingUid();
                                if (callingUid < 10000
                                        || !st.targetAppIds.contains(callingUid % 100000)) {
                                    return;
                                }
                                if (param.getThrowable() != null) return;
                                for (int i = 1; i + 1 < param.args.length; i++) {
                                    Object methodObj = param.args[i];
                                    if (!(methodObj instanceof String)) continue;
                                    String table = settingsTableFromCallMethod((String) methodObj);
                                    if (table == null) continue;
                                    if (i >= 2) {
                                        if (!"settings".equals(param.args[i - 1])) return;
                                    } else if (!isSettingsProviderTransport(param.thisObject)) {
                                        return;
                                    }
                                    Object argObj = param.args[i + 1];
                                    if (!(argObj instanceof String)) return;
                                    String spoofed = RootHidePolicy.spoofSettingValue(
                                            true, table, (String) argObj);
                                    if (spoofed == null) return;
                                    Bundle b = new Bundle();
                                    b.putString("value", spoofed);
                                    param.setResult(b);
                                    return;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            int u2 = XposedBackend.hookAllMethods(sBackend, transport, "query",
                    new XposedBackend.Callback() {
                        @Override
                        public void after(XposedBackend.Call param) {
                            try {
                                RootHideState st = rootHideState();
                                if (!st.debugHide || st.targetAppIds.isEmpty()) return;
                                int callingUid = Binder.getCallingUid();
                                if (callingUid < 10000
                                        || !st.targetAppIds.contains(callingUid % 100000)) {
                                    return;
                                }
                                if (param.getThrowable() != null) return;
                                Uri uri = null;
                                for (Object a : param.args) {
                                    if (a instanceof Uri) {
                                        uri = (Uri) a;
                                        break;
                                    }
                                }
                                if (uri == null || !"settings".equals(uri.getAuthority())) return;
                                List<String> segs = uri.getPathSegments();
                                if (segs == null || segs.size() != 2) return;
                                String key = segs.get(1);
                                String spoofed = RootHidePolicy.spoofSettingValue(
                                        true, segs.get(0), key);
                                if (spoofed == null) return;
                                Object old = param.getResult();
                                if (old instanceof Cursor) {
                                    try {
                                        Cursor c = (Cursor) old;
                                        if (!c.isClosed()) c.close();
                                    } catch (Throwable ignored) {
                                    }
                                }
                                param.setResult(buildSettingsCursor(null, key, spoofed));
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sBackend.log(TAG + "debug-hide hooks call=" + u1 + " query=" + u2);
        } catch (Throwable t) {
            sBackend.log(TAG + "debug-hide hook failed: " + t);
        }
    }

    private static String settingsTableFromCallMethod(String method) {
        if ("GET_global".equals(method)) return "global";
        if ("GET_secure".equals(method)) return "secure";
        return null;
    }

    private static boolean isAccessibilitySettingKey(Object key) {
        return "enabled_accessibility_services".equals(key) || "accessibility_enabled".equals(key);
    }

    private static String readCursorValue(Cursor c) {
        if (c == null || c.isClosed()) return null;
        int origPos = c.getPosition();
        try {
            if (!c.moveToFirst()) return null;
            int idx = c.getColumnIndex("value");
            if (idx < 0) idx = c.getColumnCount() == 1 ? 0 : -1;
            return idx >= 0 ? c.getString(idx) : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                c.moveToPosition(origPos);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String filterSettingsAccessibilityValue(
            Object provider, int callingUid, RootHideState st, String key, String orig) {
        if ("enabled_accessibility_services".equals(key)) {
            return RootHidePolicy.filterEnabledAccessibilityServices(
                    st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs, orig);
        }
        if ("accessibility_enabled".equals(key) && "1".equals(orig)) {
            String raw = readRawEnabledAccessibilityServices(provider);
            if (RootHidePolicy.shouldSpoofAccessibilityDisabled(
                    st.appListHide, callingUid, st.targetAppIds, st.hiddenPkgs, raw)) {
                return "0";
            }
        }
        return orig;
    }

    private static String readRawEnabledAccessibilityServices(Object provider) {
        if (provider == null) return null;
        long token = Binder.clearCallingIdentity();
        try {
            Object ctx = XposedBackend.callMethod(provider, "getContext");
            if (ctx instanceof android.content.Context) {
                return android.provider.Settings.Secure.getString(
                        ((android.content.Context) ctx).getContentResolver(),
                        "enabled_accessibility_services");
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        return null;
    }

    private static MatrixCursor buildSettingsCursor(String[] projection, String key, String value) {
        String[] cols = (projection != null && projection.length > 0)
                ? projection : new String[]{"name", "value"};
        MatrixCursor mc = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String col = cols[i];
            if ("name".equals(col)) row[i] = key;
            else if ("value".equals(col)) row[i] = value;
            else if ("_id".equals(col)) row[i] = 1;
        }
        mc.addRow(row);
        return mc;
    }

    private static volatile Class<?> sSettingsProviderClass;

    private static boolean isSettingsProvider(Object provider) {
        if (provider == null) return false;
        Class<?> cls = provider.getClass();
        Class<?> cached = sSettingsProviderClass;
        if (cached != null) return cls == cached;
        if (cls.getName().contains("SettingsProvider")) {
            sSettingsProviderClass = cls;
            return true;
        }
        return false;
    }

    private static boolean isSettingsProviderTransport(Object transport) {
        if (transport == null) return false;
        try {
            Object outer = XposedBackend.getObjectField(transport, "this$0");
            return isSettingsProvider(outer);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 截图限制解除

    /**
     * system_server 层解除 FLAG_SECURE：WindowState.isSecureLocked() 是 surface 创建时
     * 打 SECURE 层标志与截屏/录屏安全校验的共同入口。对名单内应用的窗口，把「安全」
     * 判定改为 false（其余应用不受任何影响）。任何异常都吞掉。
     */
    private static void hookScreenshotUnlock(ClassLoader cl) {
        Class<?> ws = XposedBackend.findClassIfExists("com.android.server.wm.WindowState", cl);
        if (ws == null) {
            sBackend.log(TAG + "screenshot-unlock: WindowState not found");
            return;
        }
        XposedBackend.Callback unlock = new XposedBackend.Callback() {
            @Override
            public void after(XposedBackend.Call param) {
                try {
                    if (!Boolean.TRUE.equals(param.getResult())) return;
                    Set<Integer> ids = shotAppIds();
                    if (ids.isEmpty()) return;
                    Object win = param.thisObject;
                    Integer uid = null;
                    try {
                        uid = XposedBackend.getIntField(win, "mUid");
                    } catch (Throwable ignored) {
                    }
                    if (uid == null) {
                        try {
                            uid = (Integer) XposedBackend.callMethod(win, "getUid");
                        } catch (Throwable ignored) {
                        }
                    }
                    if (uid == null || uid < 10000) return;
                    if (ids.contains(uid % 100000)) param.setResult(false);
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            int uh = XposedBackend.hookAllMethods(sBackend, ws, "isSecureLocked", unlock);
            sBackend.log(TAG + "screenshot-unlock isSecureLocked hooks=" + uh);
        } catch (Throwable t) {
            sBackend.log(TAG + "screenshot-unlock isSecureLocked failed: " + t);
        }
        try {
            int uh = XposedBackend.hookAllMethods(sBackend, ws, "isSecure", unlock);
            sBackend.log(TAG + "screenshot-unlock isSecure hooks=" + uh);
        } catch (Throwable t) {
            // 个别版本没有 isSecure，忽略
        }
    }

    // ---------------------------------------------------------------- wakelock

    private static void hookWakeLocks(ClassLoader cl) {
        try {
            Class<?> pms = XposedBackend.findClass("com.android.server.power.PowerManagerService", cl);
            // Android 15: acquireWakeLockInternal(IBinder lock, int displayId, int flags, String tag,
            //     String packageName, WorkSource ws, String historyTag, int uid, int pid, IWakeLockCallback cb)
            // 按类型解析参数，兼容厂商/版本改动。
            XposedBackend.hookAllMethods(sBackend, pms, "acquireWakeLockInternal", new XposedBackend.Callback() {
                @Override
                public void after(XposedBackend.Call param) {
                    try {
                        if (param.getThrowable() != null) return;
                        IBinder lock = null;
                        String tag = null, pkg = null;
                        int flags = -1;
                        for (Object a : param.args) {
                            if (a instanceof IBinder && lock == null) lock = (IBinder) a;
                            else if (a instanceof String) {
                                if (tag == null) tag = (String) a;
                                else if (pkg == null) pkg = (String) a;
                            } else if (a instanceof Integer && lock != null && tag == null) {
                                // displayId、flags 都在 tag 之前，flags 是 tag 前的最后一个 int
                                flags = (Integer) a;
                            }
                        }
                        if (lock == null || pkg == null) return;
                        if (flags != -1 && (flags & WAKE_LOCK_LEVEL_MASK) != PARTIAL_WAKE_LOCK) return;
                        Stats.onAcquire(lock, pkg, tag);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBackend.hookAllMethods(sBackend, pms, "releaseWakeLockInternal", new XposedBackend.Callback() {
                @Override
                public void after(XposedBackend.Call param) {
                    try {
                        for (Object a : param.args) {
                            if (a instanceof IBinder) {
                                Stats.onRelease((IBinder) a);
                                return;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            // 进程死亡导致的释放
            XposedBackend.hookAllMethods(sBackend, pms, "handleWakeLockDeath", new XposedBackend.Callback() {
                @Override
                public void after(XposedBackend.Call param) {
                    try {
                        Object wl = param.args[0];
                        Object lock = XposedBackend.getObjectField(wl, "mLock");
                        if (lock instanceof IBinder) Stats.onRelease((IBinder) lock);
                    } catch (Throwable ignored) {
                    }
                }
            });
            sBackend.log(TAG + "wakelock hooks installed");
        } catch (Throwable t) {
            sBackend.log(TAG + "wakelock hook failed: " + t);
        }
    }

    // ---------------------------------------------------------------- alarm

    private static void hookAlarms(ClassLoader cl) {
        try {
            Class<?> ams = XposedBackend.findClassIfExists("com.android.server.alarm.AlarmManagerService", cl);
            if (ams == null) ams = XposedBackend.findClass("com.android.server.AlarmManagerService", cl);
            XposedBackend.hookAllMethods(sBackend, ams, "deliverAlarmsLocked", new XposedBackend.Callback() {
                @Override
                public void before(XposedBackend.Call param) {
                    try {
                        Object list = param.args[0];
                        if (!(list instanceof java.util.List)) return;
                        for (Object alarm : (java.util.List<?>) list) {
                            boolean wakeup;
                            try {
                                wakeup = XposedBackend.getBooleanField(alarm, "wakeup");
                            } catch (Throwable e) {
                                wakeup = true;
                            }
                            if (!wakeup) continue;
                            String pkg = null;
                            try {
                                pkg = (String) XposedBackend.getObjectField(alarm, "sourcePackage");
                            } catch (Throwable ignored) {
                            }
                            if (pkg == null) {
                                try {
                                    pkg = (String) XposedBackend.getObjectField(alarm, "packageName");
                                } catch (Throwable ignored) {
                                }
                            }
                            if (pkg != null) Stats.onAlarm(pkg);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            sBackend.log(TAG + "alarm hooks installed");
        } catch (Throwable t) {
            sBackend.log(TAG + "alarm hook failed: " + t);
        }
    }

    // ---------------------------------------------------------------- stats store

    static final class Stats {
        static final class Held {
            final String pkg;
            final String tag;
            final long since;
            Held(String pkg, String tag, long since) { this.pkg = pkg; this.tag = tag; this.since = since; }
        }

        static final class PkgStat {
            long wlCount;
            long wlHeldMs;   // 已释放部分的累计时长
            long alarmWakeups;
            String lastTag;
        }

        private static final Object LOCK = new Object();
        private static final Map<IBinder, Held> HELD = new HashMap<>();
        private static final Map<String, PkgStat> PKGS = new HashMap<>();
        private static long startElapsed;
        private static long lastFlushElapsed;
        private static boolean started;
        private static boolean dirty = true;

        static void start() {
            // 同一进程可能被回调多次，只启动一次
            synchronized (LOCK) {
                if (started) return;
                started = true;
                startElapsed = SystemClock.elapsedRealtime();
            }
            Thread t = new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(20_000);
                        flush();
                    } catch (Throwable ignored) {
                    }
                }
            }, "ThermalHunterStats");
            t.setDaemon(true);
            t.start();
        }

        private static PkgStat get(String pkg) {
            PkgStat s = PKGS.get(pkg);
            if (s == null) {
                s = new PkgStat();
                PKGS.put(pkg, s);
            }
            return s;
        }

        static void onAcquire(IBinder lock, String pkg, String tag) {
            synchronized (LOCK) {
                if (HELD.containsKey(lock)) return; // 更新已有锁，不重复计数
                HELD.put(lock, new Held(pkg, tag, SystemClock.elapsedRealtime()));
                PkgStat s = get(pkg);
                s.wlCount++;
                s.lastTag = tag;
                dirty = true;
            }
        }

        static void onRelease(IBinder lock) {
            synchronized (LOCK) {
                Held h = HELD.remove(lock);
                if (h == null) return;
                get(h.pkg).wlHeldMs += SystemClock.elapsedRealtime() - h.since;
                dirty = true;
            }
        }

        static void onAlarm(String pkg) {
            synchronized (LOCK) {
                get(pkg).alarmWakeups++;
                dirty = true;
            }
        }

        static void flush() throws Exception {
            JSONObject root = new JSONObject();
            long now = SystemClock.elapsedRealtime();
            JSONObject pkgs = new JSONObject();
            synchronized (LOCK) {
                if (!dirty && HELD.isEmpty() && lastFlushElapsed > 0 && now - lastFlushElapsed < 45_000L) {
                    return;
                }
                dirty = false;
                lastFlushElapsed = now;
                // 清理死掉的 binder（防止漏掉释放导致时长无限增长）
                Iterator<Map.Entry<IBinder, Held>> it = HELD.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<IBinder, Held> e = it.next();
                    if (!e.getKey().isBinderAlive()) {
                        get(e.getValue().pkg).wlHeldMs += now - e.getValue().since;
                        it.remove();
                    }
                }
                Map<String, long[]> active = new HashMap<>(); // pkg -> {activeCount, activeMs}
                Map<String, String> activeTag = new HashMap<>();
                for (Held h : HELD.values()) {
                    long[] a = active.get(h.pkg);
                    if (a == null) active.put(h.pkg, a = new long[2]);
                    a[0]++;
                    long dur = now - h.since;
                    if (dur > a[1]) activeTag.put(h.pkg, h.tag);
                    a[1] += dur;
                }
                for (Map.Entry<String, PkgStat> e : PKGS.entrySet()) {
                    PkgStat s = e.getValue();
                    long[] a = active.get(e.getKey());
                    JSONObject o = new JSONObject();
                    o.put("wlCount", s.wlCount);
                    o.put("wlHeldMs", s.wlHeldMs + (a == null ? 0 : a[1]));
                    o.put("wlActive", a == null ? 0 : a[0]);
                    o.put("alarms", s.alarmWakeups);
                    String tag = activeTag.get(e.getKey());
                    o.put("tag", tag != null ? tag : s.lastTag);
                    pkgs.put(e.getKey(), o);
                }
            }
            root.put("elapsed", now);
            root.put("since", startElapsed);
            root.put("pkgs", pkgs);

            File dir = new File(STATS_DIR);
            if (!dir.exists()) dir.mkdirs();
            File tmp = new File(STATS_DIR, "stats.json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
            tmp.renameTo(new File(STATS_FILE));
        }
    }
}
