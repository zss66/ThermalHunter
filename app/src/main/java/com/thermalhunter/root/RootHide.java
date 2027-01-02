package com.thermalhunter.root;

import android.os.Build;
import android.os.SystemClock;
import android.system.Os;

import com.thermalhunter.core.RootHidePolicy;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Root-side diagnostics, config persistence, 1-tap remediation, and companion KSU module
 * management for ThermalHunter's non-injecting Root Hiding suite.
 */
final class RootHide {
    private static final int SYSTEM_UID = 1000;
    private static final int ROOT_UID = 0;

    static final String SYS_DIR = "/data/system/thermalhunter";
    static final String ROOTHIDE_JSON = SYS_DIR + "/roothide.json";
    static final String VPNHIDE_JSON = SYS_DIR + "/vpnhide.json";
    static final String STATS_JSON = SYS_DIR + "/stats.json";

    static final String MOD_DATA_DIR = "/data/adb/thermalhunter_hide";
    static final String CONFIG_CONF = MOD_DATA_DIR + "/config.conf";
    static final String TARGETS_LIST = MOD_DATA_DIR + "/targets.list";
    static final String STATUS_JSON = MOD_DATA_DIR + "/status.json";
    static final String BOOT_MARKER = MOD_DATA_DIR + "/.booting";
    static final String KEYSTORE_OK_STAMP = MOD_DATA_DIR + "/keystore_ok.stamp";

    static final String MOD_ID = "thermalhunter_hide";
    static final String MOD_DIR = KsuModules.MODULES_DIR + "/" + MOD_ID;
    static final String COMPAT_SRC = "/data/local/tmp/thermalhunter_compat_enforce";
    static final String COMPAT_TARGET = "/sys/fs/selinux/enforce";

    static final String TRICKY_MOD_DIR = KsuModules.MODULES_DIR + "/tricky_store";
    static final String TRICKY_DATA_DIR = "/data/adb/tricky_store";
    static final String TRICKY_TARGET = TRICKY_DATA_DIR + "/target.txt";
    static final String TRICKY_KEYBOX = TRICKY_DATA_DIR + "/keybox.xml";
    static final String TRICKY_PATCH = TRICKY_DATA_DIR + "/security_patch.txt";

    private static final String KSUD = "/data/adb/ksud";
    private static final String APD = "/data/adb/apd";
    private static final String PACKAGES_LIST = "/data/system/packages.list";
    private static final String DATA_APP_DIR = "/data/app";
    private static final String[] RASP_APK_NAMES = {
            "split_config.arm64_v8a.apk",
            "split_config.armeabi_v7a.apk",
            "base.apk"
    };
    private static final String[] RASP_ABI_PREFIXES = {
            "lib/arm64-v8a/",
            "lib/armeabi-v7a/"
    };
    private static final ConcurrentHashMap<String, Boolean> sRaspScanCache = new ConcurrentHashMap<>();
    private static final String[] BOOT_PROP_KEYS = {
            "ro.boot.verifiedbootstate",
            "ro.boot.flash.locked",
            "ro.boot.vbmeta.device_state",
            "ro.boot.veritymode",
            "ro.build.tags",
            "ro.build.type",
            "ro.debuggable",
            "ro.secure",
            "ro.boot.warranty_bit",
            "ro.warranty_bit"
    };
    private static final String[] ZYGISK_MOD_IDS = {
            "zygisksu", "rezygisk", "zygisk_lsposed", "shamiko", "nohello"
    };
    private static final Pattern KSU_FEATURE_LINE = Pattern.compile(
            "^\\[(ENABLED|DISABLED)(?:\\s*\\((\\d+)\\))?\\]\\s+([A-Za-z0-9_.-]+)(?:\\s*\\([^)]*\\))?\\s*$"
    );
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9_.-]+$");

    private RootHide() {
    }

    // ---------------------------------------------------------------- pure JVM helpers

    /** Parses `ksud feature list` output (e.g. `[ENABLED (1)] kernel_umount`, `[DISABLED] selinux_hide`). */
    static Map<String, Integer> parseKsuFeatures(String out) {
        Map<String, Integer> map = new LinkedHashMap<>();
        if (out == null || out.isEmpty()) return map;
        for (String raw : out.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            Matcher m = KSU_FEATURE_LINE.matcher(line);
            if (!m.matches()) continue;
            String state = m.group(1);
            String num = m.group(2);
            String name = m.group(3);
            if ("ENABLED".equals(state)) {
                int val = 1;
                if (num != null) {
                    try {
                        val = Integer.parseInt(num);
                    } catch (NumberFormatException ignored) {
                    }
                }
                map.put(name, val);
            } else if ("DISABLED".equals(state)) {
                map.put(name, 0);
            }
        }
        return map;
    }

    /** Parses `znctl status` key:value output. */
    static Map<String, String> parseZnctlStatus(String out) {
        Map<String, String> map = new LinkedHashMap<>();
        if (out == null || out.isEmpty()) return map;
        for (String raw : out.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim();
            if (!SAFE_KEY.matcher(key).matches()) continue;
            String val = line.substring(colon + 1).trim();
            map.put(key, val);
        }
        return map;
    }

    /** Builds the default roothide.json payload when no config file exists yet. */
    static JSONObject buildDefaultConfig(boolean hmaActive, Set<String> detectedSensitive) {
        Set<String> hidden = new TreeSet<>();
        hidden.add("com.thermalhunter");
        if (detectedSensitive != null) {
            for (String pkg : detectedSensitive) {
                if (isHideablePackage(pkg)) hidden.add(pkg);
            }
        }
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("version", 1);
            cfg.put("appListHide", !hmaActive);
            cfg.put("debugHide", true);
            cfg.put("targets", new JSONArray());
            JSONArray hiddenArr = new JSONArray();
            for (String p : hidden) hiddenArr.put(p);
            cfg.put("hiddenPkgs", hiddenArr);
            return cfg;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isHideablePackage(String pkg) {
        return pkg != null
                && !"android".equals(pkg)
                && !"system".equals(pkg)
                && RootHidePolicy.isSafePackageName(pkg);
    }

    // ---------------------------------------------------------------- command dispatch

    static JSONObject handle(String[] a, Actions act) throws Exception {
        String cmd = a[0];
        String arg1 = a.length > 1 ? a[1] : "";
        String arg2 = a.length > 2 ? a[2] : "";
        switch (cmd) {
            case "HIDE_DIAG":
                return diag();
            case "HIDE_GET_CONFIG":
                return getConfig();
            case "HIDE_SAVE_CONFIG":
                return saveConfig(arg1);
            case "HIDE_FIX_COMPAT_CLEAN":
                return fixCompatClean();
            case "HIDE_FIX_LSP_SCOPES":
                return fixLspScopes(arg1);
            case "HIDE_FIX_PROPS_NOW":
                return fixPropsNow();
            case "HIDE_FIX_TRICKY_SYNC":
                return fixTrickySync();
            case "HIDE_FIX_TRICKY_ENABLE":
                return act.setKsuEnabled("tricky_store", true);
            case "HIDE_FIX_TRICKY_CLEAN":
                return fixTrickyClean();
            case "HIDE_FIX_KEYSTORE_RECOVER":
                return fixKeystoreRecover();
            case "HIDE_FIX_KSU_FEATURE":
                return fixKsuFeature(arg1, arg2);
            case "HIDE_ADD_RECOMMENDED_TARGETS":
                return addRecommendedTargets(arg1);
            case "HIDE_MODULE_INSTALL":
                return installModule(arg1);
            default:
                return fail(T.k("r_hide_unknown_cmd", cmd));
        }
    }

    // ---------------------------------------------------------------- HIDE_DIAG

    private static JSONObject diag() throws Exception {
        Set<String> installedPkgs = readInstalledPackages();
        LspModules.Result lsp = LspModules.get();
        List<KsuModules.Module> ksuMods = KsuModules.get();
        boolean hmaActive = isHmaActive(installedPkgs, ksuMods, lsp);
        Set<String> detectedSensitive = detectSensitivePkgs(installedPkgs, lsp);

        JSONObject rawCfg = loadOrCreateConfig(hmaActive, detectedSensitive);
        boolean appListHide = rawCfg.optBoolean("appListHide", !hmaActive);
        boolean debugHide = rawCfg.optBoolean("debugHide", true);
        Set<String> targets = jsonArrayToSafeSet(rawCfg.optJSONArray("targets"));
        Set<String> hiddenPkgs = jsonArrayToSafeSet(rawCfg.optJSONArray("hiddenPkgs"));
        Map<String, Boolean> moduleConf = RootHidePolicy.parseConfigConf(Sys.readAll(CONFIG_CONF, 64 * 1024));
        Set<String> recommendedTargets = detectRecommendedTargets(installedPkgs, hiddenPkgs, targets);

        boolean hookActive = isHookActive();
        int sdkInt = Build.VERSION.SDK_INT;
        String initMountinfo = Sys.readAll("/proc/1/mountinfo", 2 << 20);
        String selfMountinfo = Sys.readAll("/proc/self/mountinfo", 2 << 20);
        Map<String, Integer> ksuFeatures = readKsuFeatures();
        String ksudVer = readKsudVersion();
        Map<String, String> znctl = readZnctlStatus();
        String susfsBin = resolveSusfs();
        boolean susfsDetected = susfsBin != null;
        boolean susfs4ksuActive = isKsuModActive(ksuMods, "susfs4ksu");
        JSONObject modInfo = readCompanionModuleInfo();
        boolean modInstalled = modInfo.optBoolean("installed", false);
        boolean modEnabled = modInfo.optBoolean("enabled", false);
        boolean modSafeMode = modInfo.optBoolean("safeMode", false);
        JSONObject modStatus = modInfo.optJSONObject("status");
        if (modStatus == null) modStatus = new JSONObject();

        List<String> leakedLspScopes = lsp.available
                ? LspModules.findLeakedScopes(lsp.modules, targets)
                : Collections.emptyList();

        boolean trickyInstalled = new File(TRICKY_MOD_DIR).isDirectory();
        boolean trickyEnabled = trickyInstalled
                && !Sys.exists(TRICKY_MOD_DIR + "/disable")
                && !Sys.exists(TRICKY_MOD_DIR + "/remove");
        ProcSnapshot procSnap = scanProcSnapshot();

        JSONArray checks = new JSONArray();
        checks.put(checkSelinuxCompat(initMountinfo, selfMountinfo, ksuFeatures));
        checks.put(checkMountAnomalies(initMountinfo));
        checks.put(checkLspScopes(lsp, leakedLspScopes));
        checks.put(checkKsuZygiskStack(ksuMods, ksudVer, ksuFeatures, znctl,
                susfsDetected, susfs4ksuActive, modInstalled, modEnabled,
                modInfo.optString("version", ""), modSafeMode, modStatus));
        checks.put(checkBootProps(Boolean.TRUE.equals(moduleConf.get("SPOOF_DEBUG_PROPS"))));
        checks.put(checkDebugSettings(debugHide, hookActive, targets));
        checks.put(checkAppListExposure(sdkInt, hmaActive, appListHide, hookActive,
                targets, hiddenPkgs, detectedSensitive, recommendedTargets));
        checks.put(checkTrickyStore(trickyInstalled, trickyEnabled, targets, installedPkgs, procSnap.trickyEval));
        checks.put(checkKeystoreHealth(sdkInt, procSnap));
        checks.put(checkVpnStatus(targets));

        int okCount = 0, warnCount = 0, badCount = 0;
        for (int i = 0; i < checks.length(); i++) {
            String lvl = checks.getJSONObject(i).optString("level");
            if ("ok".equals(lvl)) okCount++;
            else if ("warn".equals(lvl)) warnCount++;
            else if ("bad".equals(lvl)) badCount++;
        }

        JSONObject summary = new JSONObject()
                .put("ok", okCount)
                .put("warn", warnCount)
                .put("bad", badCount)
                .put("targetCount", targets.size())
                .put("hiddenCount", hiddenPkgs.size())
                .put("sdkInt", sdkInt)
                .put("hookActive", hookActive);

        JSONObject configOut = buildConfigResponse(appListHide, debugHide, targets, hiddenPkgs, moduleConf);

        return new JSONObject()
                .put("ok", true)
                .put("summary", summary)
                .put("checks", checks)
                .put("config", configOut)
                .put("module", modInfo)
                .put("detectedSensitivePkgs", toSortedJsonArray(detectedSensitive))
                .put("recommendedTargets", toSortedJsonArray(recommendedTargets))
                .put("leakedLspScopes", toJsonArray(leakedLspScopes))
                .put("hmaActive", hmaActive)
                .put("susfsDetected", susfsDetected)
                .put("trickyInstalled", trickyInstalled)
                .put("trickyEnabled", trickyEnabled);
    }

    private static JSONObject checkSelinuxCompat(
            String initMountinfo, String selfMountinfo, Map<String, Integer> ksuFeatures) throws JSONException {
        String enforce = Sys.readTrim(COMPAT_TARGET);
        boolean mounted = isCompatMounted(initMountinfo) || isCompatMounted(selfMountinfo);
        boolean residue = Sys.exists(COMPAT_SRC);
        Integer selinuxHide = ksuFeatures.get("selinux_hide");

        if (mounted) {
            String val = enforce == null || enforce.isEmpty() ? "?" : enforce;
            return makeCheck("selinux_compat", "bad",
                    T.k("r_diag_selinux_title"),
                    T.k("r_diag_selinux_mounted", val),
                    "HIDE_FIX_COMPAT_CLEAN", T.k("r_fix_compat_clean"), false);
        }
        if (enforce != null && !enforce.isEmpty() && !"1".equals(enforce)) {
            String detail = residue
                    ? T.k("r_diag_selinux_permissive", enforce) + "\n" + T.k("r_diag_selinux_residue")
                    : T.k("r_diag_selinux_permissive", enforce);
            return makeCheck("selinux_compat", "bad",
                    T.k("r_diag_selinux_title"),
                    detail,
                    residue ? "HIDE_FIX_COMPAT_CLEAN" : "",
                    residue ? T.k("r_fix_compat_clean") : "",
                    false);
        }
        if (residue) {
            return makeCheck("selinux_compat", "warn",
                    T.k("r_diag_selinux_title"),
                    T.k("r_diag_selinux_residue"),
                    "HIDE_FIX_COMPAT_CLEAN", T.k("r_fix_compat_clean"), false);
        }
        if (selinuxHide != null && selinuxHide == 0) {
            return makeCheck("selinux_compat", "warn",
                    T.k("r_diag_selinux_title"),
                    T.k("r_diag_selinux_hide_off"),
                    "HIDE_FIX_KSU_FEATURE selinux_hide 1", T.k("r_fix_selinux_hide"), false);
        }
        String detail = (selinuxHide != null && selinuxHide == 1)
                ? T.k("r_diag_selinux_ok_hide")
                : T.k("r_diag_selinux_ok");
        return makeCheck("selinux_compat", "ok",
                T.k("r_diag_selinux_title"), detail, "", "", false);
    }

    private static JSONObject checkMountAnomalies(String initMountinfo) throws JSONException {
        List<String> anomalies = RootHidePolicy.findMountAnomalies(initMountinfo);
        if (anomalies.isEmpty()) {
            return makeCheck("mount_anomalies", "ok",
                    T.k("r_diag_mount_title"), T.k("r_diag_mount_ok"), "", "", false);
        }
        boolean hasCompat = false;
        for (String line : anomalies) {
            if (line.contains("thermalhunter_compat_enforce") || line.contains(COMPAT_TARGET)) {
                hasCompat = true;
                break;
            }
        }
        String sample = joinSample(anomalies, 3, 96);
        return makeCheck("mount_anomalies",
                hasCompat ? "bad" : "warn",
                T.k("r_diag_mount_title"),
                T.k("r_diag_mount_found", anomalies.size(), sample),
                hasCompat ? "HIDE_FIX_COMPAT_CLEAN" : "",
                hasCompat ? T.k("r_fix_compat_clean") : "",
                false);
    }

    private static JSONObject checkLspScopes(LspModules.Result lsp, List<String> leaked) throws JSONException {
        if (!lsp.available) {
            return makeCheck("lsp_scope_leak", "ok",
                    T.k("r_diag_lsp_title"), T.k("r_diag_lsp_unavail"), "", "", false);
        }
        if (leaked.isEmpty()) {
            return makeCheck("lsp_scope_leak", "ok",
                    T.k("r_diag_lsp_title"), T.k("r_diag_lsp_ok"), "", "", false);
        }
        String sample = joinSample(leaked, 4, 80);
        return makeCheck("lsp_scope_leak", "bad",
                T.k("r_diag_lsp_title"),
                T.k("r_diag_lsp_leaked", leaked.size(), sample),
                "HIDE_FIX_LSP_SCOPES", T.k("r_fix_lsp_scopes"), true);
    }

    private static JSONObject checkKsuZygiskStack(
            List<KsuModules.Module> ksuMods,
            String ksudVer,
            Map<String, Integer> ksuFeatures,
            Map<String, String> znctl,
            boolean susfsDetected,
            boolean susfs4ksuActive,
            boolean modInstalled,
            boolean modEnabled,
            String modVer,
            boolean modSafeMode,
            JSONObject modStatus) throws JSONException {
        String rootImpl = KsuModules.rootImpl();
        String rootPart = rootImpl + (ksudVer.isEmpty() ? "" : " " + ksudVer);

        List<String> zygiskFound = new ArrayList<>();
        for (String id : ZYGISK_MOD_IDS) {
            if (isKsuModActive(ksuMods, id)) zygiskFound.add(id);
        }
        String zygiskPart = zygiskFound.isEmpty() ? "no-zygisk" : joinStrings(zygiskFound, ",");
        String modPart;
        if (!modInstalled) {
            modPart = MOD_ID + ":absent";
        } else if (!modEnabled) {
            modPart = MOD_ID + ":" + (modVer.isEmpty() ? "?" : modVer) + "(disabled)";
        } else {
            modPart = MOD_ID + ":" + (modVer.isEmpty() ? "?" : modVer);
        }
        String susfsPart = susfsDetected
                ? (susfs4ksuActive ? "susfs+susfs4ksu" : "susfs")
                : "no-susfs";

        StringBuilder detail = new StringBuilder();
        detail.append(T.k("r_diag_stack_summary", rootPart, zygiskPart, modPart, susfsPart));

        String level = "ok";
        String fixAction = "";
        String fixLabel = "";

        Integer kernelUmount = ksuFeatures.get("kernel_umount");
        if (modSafeMode) {
            level = "bad";
            detail.append('\n').append(T.k("r_diag_stack_safemode"));
            fixAction = "HIDE_MODULE_INSTALL";
            fixLabel = T.k("r_fix_install_module");
        } else if (kernelUmount != null && kernelUmount == 0) {
            level = "bad";
            detail.append('\n').append(T.k("r_diag_stack_umount_off"));
            fixAction = "HIDE_FIX_KSU_FEATURE kernel_umount 1";
            fixLabel = T.k("r_fix_kernel_umount");
        } else if (!modInstalled || !modEnabled) {
            level = "bad";
            detail.append('\n').append(T.k("r_diag_stack_mod_missing"));
            fixAction = "HIDE_MODULE_INSTALL";
            fixLabel = T.k("r_fix_install_module");
        } else {
            String enforceDenylist = znctl.get("enforce_denylist");
            String memoryType = znctl.get("memory_type");
            List<String> znNotes = new ArrayList<>();
            if (shouldWarnZnEnforceDenylist(ksuFeatures, enforceDenylist)) znNotes.add("enforce_denylist=0");
            if ("0".equals(memoryType)) znNotes.add("memory_type=0");
            if (!znNotes.isEmpty()) {
                level = "warn";
                detail.append('\n').append(T.k("r_diag_stack_zn_warn", joinStrings(znNotes, ", ")));
            } else if (!modStatus.optBoolean("serviceRan", false)) {
                level = "warn";
                detail.append('\n').append(T.k("r_diag_stack_mod_pending"));
            }
        }
        if ("KernelSU".equals(rootImpl)) {
            detail.append('\n').append(T.k("r_diag_stack_ksu_hint"));
        }

        return makeCheck("ksu_zygisk_stack", level,
                T.k("r_diag_stack_title"), detail.toString(), fixAction, fixLabel, false);
    }

    static boolean shouldWarnZnEnforceDenylist(Map<String, Integer> ksuFeatures, String enforceDenylist) {
        if (!"0".equals(enforceDenylist)) return false;
        Integer umount = ksuFeatures != null ? ksuFeatures.get("kernel_umount") : null;
        return umount == null || umount != 1;
    }

    static boolean shouldResetBuildTags(String cur) {
        return cur != null && !cur.isEmpty() && !"release-keys".equals(cur);
    }

    static boolean shouldOfferBootPropFix(RootHidePolicy.PropEval eval, boolean spoofDebugProps) {
        if (eval == null || "ok".equals(eval.level)) return false;
        if (!eval.badProps.isEmpty() || spoofDebugProps) return true;
        for (String prop : eval.warnProps) {
            if (!"ro.debuggable".equals(prop) && !"ro.secure".equals(prop)) {
                return true;
            }
        }
        return false;
    }

    static JSONObject buildBootPropsCheck(RootHidePolicy.PropEval eval, boolean spoofDebugProps)
            throws JSONException {
        if ("ok".equals(eval.level)) {
            return makeCheck("boot_props", "ok",
                    T.k("r_diag_props_title"), T.k("r_diag_props_ok"), "", "", false);
        }
        String detail = "bad".equals(eval.level)
                ? T.k("r_diag_props_bad", joinStrings(eval.badProps, ", "))
                : T.k("r_diag_props_warn", joinStrings(eval.warnProps, ", "));
        boolean canFix = shouldOfferBootPropFix(eval, spoofDebugProps);
        return makeCheck("boot_props", eval.level,
                T.k("r_diag_props_title"), detail,
                canFix ? "HIDE_FIX_PROPS_NOW" : "",
                canFix ? T.k("r_fix_props_now") : "",
                false);
    }

    private static JSONObject checkBootProps(boolean spoofDebugProps) throws JSONException {
        Map<String, String> props = new LinkedHashMap<>();
        for (String key : BOOT_PROP_KEYS) {
            props.put(key, Sys.prop(key));
        }
        return buildBootPropsCheck(RootHidePolicy.evaluateBootProps(props), spoofDebugProps);
    }

    private static JSONObject checkDebugSettings(
            boolean debugHide, boolean hookActive, Set<String> targets) throws JSONException {
        List<String> active = new ArrayList<>();
        for (String key : new String[]{"adb_enabled", "adb_wifi_enabled", "development_settings_enabled"}) {
            if ("1".equals(readGlobalSetting(key))) active.add(key);
        }
        if (active.isEmpty()) {
            return makeCheck("debug_settings", "ok",
                    T.k("r_diag_debug_title"), T.k("r_diag_debug_off"), "", "", false);
        }
        if (debugHide && hookActive && !targets.isEmpty()) {
            return makeCheck("debug_settings", "ok",
                    T.k("r_diag_debug_title"), T.k("r_diag_debug_hidden", targets.size()), "", "", false);
        }
        if (debugHide && !hookActive) {
            return makeCheck("debug_settings", "bad",
                    T.k("r_diag_debug_title"), T.k("r_diag_debug_hook_inactive"), "", "", false);
        }
        if (debugHide && targets.isEmpty()) {
            return makeCheck("debug_settings", "warn",
                    T.k("r_diag_debug_title"), T.k("r_diag_debug_no_targets"), "", "", false);
        }
        return makeCheck("debug_settings", "warn",
                T.k("r_diag_debug_title"), T.k("r_diag_debug_exposed", joinStrings(active, ", ")), "", "", false);
    }

    static JSONObject checkAppListExposure(
            int sdkInt,
            boolean hmaActive,
            boolean appListHide,
            boolean hookActive,
            Set<String> targets,
            Set<String> hiddenPkgs,
            Set<String> detectedSensitive,
            Set<String> recommendedTargets) throws JSONException {
        if (sdkInt < 30) {
            if (hmaActive) {
                return makeCheck("applist_exposure", "ok",
                        T.k("r_diag_applist_title"), T.k("r_diag_applist_api29_ok"), "", "", false);
            }
            return makeCheck("applist_exposure", "warn",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_api29_warn"), "", "", false);
        }
        if (hmaActive && appListHide) {
            return makeCheck("applist_exposure", "warn",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_conflict"), "", "", false);
        }
        if (!hmaActive && !appListHide) {
            return makeCheck("applist_exposure", "bad",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_exposed", detectedSensitive.size()), "", "", false);
        }
        if (hmaActive) {
            return makeCheck("applist_exposure", "ok",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_ok_hma", detectedSensitive.size()), "", "", false);
        }
        if (!hookActive) {
            return makeCheck("applist_exposure", "warn",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_hook_inactive"), "", "", false);
        }
        if (recommendedTargets != null && !recommendedTargets.isEmpty()) {
            String sample = joinSample(new ArrayList<>(recommendedTargets), 3, 48);
            return makeCheck("applist_exposure", "warn",
                    T.k("r_diag_applist_title"),
                    T.k("r_diag_applist_unprotected", recommendedTargets.size(), sample),
                    "HIDE_ADD_RECOMMENDED_TARGETS", T.k("r_fix_protect_recommended"), false);
        }
        if (targets.isEmpty()) {
            return makeCheck("applist_exposure", "warn",
                    T.k("r_diag_applist_title"), T.k("r_diag_applist_no_targets"), "", "", false);
        }
        return makeCheck("applist_exposure", "ok",
                T.k("r_diag_applist_title"),
                T.k("r_diag_applist_ok_builtin", hiddenPkgs.size(), targets.size()), "", "", false);
    }

    static JSONObject buildTrickyRunawayCheck(RootHidePolicy.TrickyProcEval eval) throws JSONException {
        int subProcs = eval.supervisorCount + eval.daemonCount + eval.teesimCount
                + eval.injectCount + eval.logcatCleanupCount;
        return makeCheck("trickystore", "bad",
                T.k("r_diag_tricky_title"),
                T.k("r_diag_tricky_runaway",
                        String.valueOf(eval.total),
                        String.valueOf(eval.serviceCount),
                        String.valueOf(subProcs)),
                "HIDE_FIX_TRICKY_CLEAN", T.k("r_fix_tricky_clean"), false);
    }

    static JSONObject buildKeystoreHealthCheck(RootHidePolicy.KeystoreHealthEval eval) throws JSONException {
        if ("na".equals(eval.state)) {
            return makeCheck("keystore_health", "ok",
                    T.k("r_diag_keystore_title"), T.k("r_diag_keystore_na"), "", "", false);
        }
        if ("locked".equals(eval.state)) {
            return makeCheck("keystore_health", "bad",
                    T.k("r_diag_keystore_title"),
                    T.k("r_diag_keystore_locked", String.valueOf(eval.crashCount)),
                    "HIDE_FIX_KEYSTORE_RECOVER", T.k("r_fix_keystore_recover"), false);
        }
        if ("restarted".equals(eval.state)) {
            return makeCheck("keystore_health", "warn",
                    T.k("r_diag_keystore_title"),
                    T.k("r_diag_keystore_restarted", String.valueOf(eval.crashCount)),
                    "HIDE_FIX_KEYSTORE_RECOVER", T.k("r_fix_keystore_recover"), false);
        }
        String detail = eval.crashCount > 0
                ? T.k("r_diag_keystore_ok_recovered", String.valueOf(eval.crashCount))
                : T.k("r_diag_keystore_ok");
        return makeCheck("keystore_health", "ok",
                T.k("r_diag_keystore_title"), detail, "", "", false);
    }

    private static JSONObject checkTrickyStore(
            boolean trickyInstalled,
            boolean trickyEnabled,
            Set<String> targets,
            Set<String> installedPkgs,
            RootHidePolicy.TrickyProcEval trickyProcs) throws JSONException {
        if (trickyProcs != null && trickyProcs.runaway) {
            return buildTrickyRunawayCheck(trickyProcs);
        }
        if (trickyInstalled && !trickyEnabled) {
            return makeCheck("trickystore", "bad",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_disabled"),
                    "HIDE_FIX_TRICKY_ENABLE", T.k("r_fix_tricky_enable"), false);
        }
        if (!trickyInstalled) {
            return makeCheck("trickystore", "warn",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_not_installed"), "", "", false);
        }
        if (!Sys.exists(TRICKY_KEYBOX)) {
            return makeCheck("trickystore", "bad",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_no_keybox"), "", "", false);
        }
        String expiredDate = RootHidePolicy.findExpiredKeyboxCertDate(
                Sys.readAll(TRICKY_KEYBOX, 256 * 1024), System.currentTimeMillis());
        if (expiredDate != null) {
            return makeCheck("trickystore", "bad",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_keybox_expired", expiredDate),
                    "", "", false);
        }
        String existingTargets = Sys.readAll(TRICKY_TARGET, 256 * 1024);
        List<String> desired = buildTrickyDesiredEntries(targets, installedPkgs);
        RootHidePolicy.MergeResult merge = RootHidePolicy.mergeTrickyTargets(existingTargets, desired);
        if (merge.added > 0) {
            return makeCheck("trickystore", "warn",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_missing_targets", merge.added),
                    "HIDE_FIX_TRICKY_SYNC", T.k("r_fix_tricky_sync"), false);
        }
        String sysPatch = Sys.prop("ro.build.version.security_patch");
        String trickyPatch = Sys.readAll(TRICKY_PATCH, 16 * 1024);
        if (RootHidePolicy.isSecurityPatchStale(trickyPatch, sysPatch)) {
            return makeCheck("trickystore", "warn",
                    T.k("r_diag_tricky_title"), T.k("r_diag_tricky_patch_stale", sysPatch), "", "", false);
        }
        return makeCheck("trickystore", "ok",
                T.k("r_diag_tricky_title"), T.k("r_diag_tricky_ok"), "", "", false);
    }

    private static JSONObject checkKeystoreHealth(int sdkInt, ProcSnapshot snap) throws JSONException {
        int crashCount = 0;
        String cc = Sys.prop("keystore.crash_count");
        if (cc != null && !cc.trim().isEmpty()) {
            try {
                crashCount = Integer.parseInt(cc.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        String stamp = Sys.readTrim(KEYSTORE_OK_STAMP);
        String logcat = (sdkInt >= 31 && snap.keystorePid > 0)
                ? readKeystoreLogcat(snap.keystorePid)
                : "";
        RootHidePolicy.KeystoreHealthEval eval = RootHidePolicy.evaluateKeystoreHealth(
                sdkInt,
                snap.keystorePid,
                snap.keystoreStartTicks,
                snap.sysServerStartTicks,
                crashCount,
                logcat,
                stamp);
        if (eval.shouldPersistUnlockedStamp && snap.keystorePid > 0 && snap.keystoreStartTicks >= 0L) {
            try {
                String payload = snap.keystorePid + ":" + snap.keystoreStartTicks + "\n";
                writeAtomic(new File(KEYSTORE_OK_STAMP),
                        payload.getBytes(StandardCharsets.UTF_8),
                        ROOT_UID, ROOT_UID, 0600, 0700);
            } catch (Throwable ignored) {
            }
        }
        return buildKeystoreHealthCheck(eval);
    }

    private static JSONObject checkVpnStatus(Set<String> targets) throws JSONException {
        List<String> vpnIfaces = activeVpnInterfaces();
        if (vpnIfaces.isEmpty() || targets.isEmpty()) {
            return makeCheck("vpn_status", "ok",
                    T.k("r_diag_vpn_title"), T.k("r_diag_vpn_ok"), "", "", false);
        }
        Set<String> vpnHidden = readJsonArrayFile(VPNHIDE_JSON);
        int missing = 0;
        for (String t : targets) {
            if (!vpnHidden.contains(t)) missing++;
        }
        if (missing > 0) {
            return makeCheck("vpn_status", "warn",
                    T.k("r_diag_vpn_title"),
                    T.k("r_diag_vpn_missing", joinStrings(vpnIfaces, ", "), missing),
                    "OPEN_VPN_HIDE", T.k("r_fix_vpn_hide"), false);
        }
        return makeCheck("vpn_status", "ok",
                T.k("r_diag_vpn_title"), T.k("r_diag_vpn_ok"), "", "", false);
    }

    // ---------------------------------------------------------------- config get/save

    private static JSONObject getConfig() throws Exception {
        Set<String> installedPkgs = readInstalledPackages();
        LspModules.Result lsp = LspModules.get();
        List<KsuModules.Module> ksuMods = KsuModules.get();
        boolean hmaActive = isHmaActive(installedPkgs, ksuMods, lsp);
        Set<String> detectedSensitive = detectSensitivePkgs(installedPkgs, lsp);

        JSONObject rawCfg = loadOrCreateConfig(hmaActive, detectedSensitive);
        boolean appListHide = rawCfg.optBoolean("appListHide", !hmaActive);
        boolean debugHide = rawCfg.optBoolean("debugHide", true);
        Set<String> targets = jsonArrayToSafeSet(rawCfg.optJSONArray("targets"));
        Set<String> hiddenPkgs = jsonArrayToSafeSet(rawCfg.optJSONArray("hiddenPkgs"));
        Map<String, Boolean> moduleConf = RootHidePolicy.parseConfigConf(Sys.readAll(CONFIG_CONF, 64 * 1024));

        return new JSONObject()
                .put("ok", true)
                .put("config", buildConfigResponse(appListHide, debugHide, targets, hiddenPkgs, moduleConf))
                .put("detectedSensitivePkgs", toSortedJsonArray(detectedSensitive))
                .put("hmaActive", hmaActive);
    }

    private static JSONObject saveConfig(String b64) throws Exception {
        if (b64 == null || b64.isEmpty()) return fail(T.k("r_hide_bad_payload"));
        JSONObject in;
        try {
            String json = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
            in = new JSONObject(json);
        } catch (Throwable e) {
            return fail(T.k("r_hide_bad_payload"));
        }

        boolean appListHide = in.optBoolean("appListHide", true);
        boolean debugHide = in.optBoolean("debugHide", true);
        List<String> targets = parseAndValidatePkgArray(in.optJSONArray("targets"), false);
        if (targets == null) return fail(T.k("r_bad_pkg"));
        List<String> hiddenPkgs = parseAndValidatePkgArray(in.optJSONArray("hiddenPkgs"), true);
        if (hiddenPkgs == null) return fail(T.k("r_bad_pkg"));

        JSONObject rootCfg = new JSONObject()
                .put("version", 1)
                .put("appListHide", appListHide)
                .put("debugHide", debugHide)
                .put("targets", toJsonArray(targets))
                .put("hiddenPkgs", toJsonArray(hiddenPkgs));

        Map<String, Boolean> moduleConf = RootHidePolicy.parseConfigConf(Sys.readAll(CONFIG_CONF, 64 * 1024));
        JSONObject mcIn = in.optJSONObject("moduleConf");
        if (mcIn != null) {
            for (String key : RootHidePolicy.CONFIG_KEYS) {
                if (mcIn.has(key)) {
                    moduleConf.put(key, mcIn.optBoolean(key, Boolean.TRUE.equals(moduleConf.get(key))));
                }
            }
        }

        writeAtomic(new File(ROOTHIDE_JSON),
                rootCfg.toString().getBytes(StandardCharsets.UTF_8),
                SYSTEM_UID, SYSTEM_UID, 0600, 0700);
        writeAtomic(new File(CONFIG_CONF),
                RootHidePolicy.formatConfigConf(moduleConf).getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);
        StringBuilder targetsTxt = new StringBuilder();
        for (String pkg : targets) targetsTxt.append(pkg).append('\n');
        writeAtomic(new File(TARGETS_LIST),
                targetsTxt.toString().getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);

        return ok(T.k("r_hide_config_saved"))
                .put("config", buildConfigResponse(
                        appListHide, debugHide,
                        new LinkedHashSet<>(targets),
                        new LinkedHashSet<>(hiddenPkgs),
                        moduleConf));
    }

    private static List<String> parseAndValidatePkgArray(JSONArray arr, boolean stripCore) {
        if (arr == null) return new ArrayList<>();
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            String raw = arr.optString(i, "").trim();
            if (raw.isEmpty()) continue;
            if (stripCore && ("android".equals(raw) || "system".equals(raw))) continue;
            if (!RootHidePolicy.isSafePackageName(raw)) return null;
            out.add(raw);
        }
        return new ArrayList<>(out);
    }

    // ---------------------------------------------------------------- fixes & module install

    private static JSONObject fixCompatClean() throws Exception {
        String err = cleanCompatImpl();
        if (err != null) return fail(err);
        return ok(T.k("r_hide_compat_cleaned"));
    }

    private static String cleanCompatImpl() {
        String mountinfo = Sys.readAll("/proc/1/mountinfo", 2 << 20);
        for (int i = 0; i < 8 && mountinfo != null && isCompatMounted(mountinfo); i++) {
            Object[] r = Sys.exec("nsenter", "-t", "1", "-m", "--", "umount", COMPAT_TARGET);
            if ((int) r[0] != 0) {
                r = Sys.exec("su", "-M", "-c", "umount " + COMPAT_TARGET);
            }
            mountinfo = Sys.readAll("/proc/1/mountinfo", 2 << 20);
            if ((int) r[0] != 0 && mountinfo != null && isCompatMounted(mountinfo)) {
                break;
            }
        }
        // Only delete the residue file after confirming /proc/1/mountinfo is clean.
        if (mountinfo == null || isCompatMounted(mountinfo)) {
            return T.k("r_hide_compat_umount_failed");
        }
        File src = new File(COMPAT_SRC);
        if (src.exists() && !src.delete()) {
            return T.k("r_hide_compat_rm_failed");
        }
        return null;
    }

    private static JSONObject fixLspScopes(String b64) throws Exception {
        Set<String> targets = new LinkedHashSet<>();
        if (b64 != null && !b64.isEmpty()) {
            try {
                String json = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
                JSONArray arr = new JSONArray(json);
                List<String> valid = parseAndValidatePkgArray(arr, true);
                if (valid == null) return fail(T.k("r_bad_pkg"));
                targets.addAll(valid);
            } catch (Throwable e) {
                return fail(T.k("r_hide_bad_payload"));
            }
        } else {
            JSONObject cfg = readJsonObjectFile(ROOTHIDE_JSON);
            if (cfg != null) targets.addAll(jsonArrayToSafeSet(cfg.optJSONArray("targets")));
        }

        LspModules.RemoveResult rr = LspModules.removeScopes(targets, true);
        if (rr.error != null) return fail(rr.error);
        return ok(T.k("r_hide_lsp_scopes_removed", rr.removed))
                .put("removed", rr.removed)
                .put("details", toJsonArray(rr.details))
                .put("needsSoftReboot", true);
    }

    private static JSONObject fixPropsNow() throws Exception {
        Map<String, Boolean> conf = RootHidePolicy.parseConfigConf(Sys.readAll(CONFIG_CONF, 64 * 1024));
        String resetprop = resolveResetprop();
        if (resetprop == null) return fail(T.k("r_hide_resetprop_missing"));

        List<String> modified = applyPropsNow(resetprop, Boolean.TRUE.equals(conf.get("SPOOF_DEBUG_PROPS")));
        conf.put("PROP_SPOOF", Boolean.TRUE);
        writeAtomic(new File(CONFIG_CONF),
                RootHidePolicy.formatConfigConf(conf).getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);

        return ok(T.k("r_hide_props_applied", modified.size()))
                .put("modified", toJsonArray(modified));
    }

    private static List<String> applyPropsNow(String resetprop, boolean spoofDebugProps) {
        List<String> modified = new ArrayList<>();
        if (resetprop == null) return modified;
        String[][] exactChecks = {
                {"ro.boot.verifiedbootstate", "green"},
                {"ro.boot.flash.locked", "1"},
                {"ro.boot.vbmeta.device_state", "locked"},
                {"ro.boot.veritymode", "enforcing"},
                {"ro.boot.warranty_bit", "0"},
                {"ro.warranty_bit", "0"}
        };
        for (String[] pair : exactChecks) {
            String cur = Sys.prop(pair[0]);
            if (cur != null && !cur.isEmpty() && !pair[1].equals(cur)) {
                if ((int) Sys.exec(resetprop, "-n", pair[0], pair[1])[0] == 0) {
                    modified.add(pair[0]);
                }
            }
        }
        if (shouldResetBuildTags(Sys.prop("ro.build.tags"))) {
            if ((int) Sys.exec(resetprop, "-n", "ro.build.tags", "release-keys")[0] == 0) {
                modified.add("ro.build.tags");
            }
        }
        String btype = Sys.prop("ro.build.type");
        if ("userdebug".equals(btype) || "eng".equals(btype)) {
            if ((int) Sys.exec(resetprop, "-n", "ro.build.type", "user")[0] == 0) {
                modified.add("ro.build.type");
            }
        }
        if (spoofDebugProps) {
            for (String[] pair : new String[][]{{"ro.debuggable", "0"}, {"ro.secure", "1"}}) {
                String cur = Sys.prop(pair[0]);
                if (cur != null && !cur.isEmpty() && !pair[1].equals(cur)) {
                    if ((int) Sys.exec(resetprop, "-n", pair[0], pair[1])[0] == 0) {
                        modified.add(pair[0]);
                    }
                }
            }
        }
        return modified;
    }

    private static JSONObject fixTrickySync() throws Exception {
        if (!new File(TRICKY_DATA_DIR).isDirectory()) {
            return fail(T.k("r_hide_tricky_missing"));
        }
        Set<String> targets = new LinkedHashSet<>();
        JSONObject cfg = readJsonObjectFile(ROOTHIDE_JSON);
        if (cfg != null) targets.addAll(jsonArrayToSafeSet(cfg.optJSONArray("targets")));
        int added = syncTrickyImpl(targets, readInstalledPackages());
        return ok(T.k("r_hide_tricky_synced", added)).put("added", added);
    }

    private static JSONObject fixTrickyClean() throws Exception {
        int killed = cleanupTrickyDaemons();
        String msg = killed > 0
                ? T.k("r_hide_tricky_cleaned", String.valueOf(killed))
                : T.k("r_hide_tricky_clean_none");
        return ok(msg).put("cleaned", killed).put("needsSoftReboot", false);
    }

    private static JSONObject fixKeystoreRecover() throws Exception {
        ProcSnapshot snap = scanProcSnapshot();
        int killed = snap.trickyEval.runaway ? cleanupTrickyDaemons() : 0;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(450L);
            } catch (InterruptedException ignored) {
            }
            // Best-effort strong-auth lockdown so the next unlock requires PIN/password/pattern
            // (biometrics/face do not re-deliver LSKF to keystore2).
            Sys.exec("cmd", "lock_settings", "require-strong-auth",
                    "--user", "0", "STRONG_AUTH_REQUIRED_AFTER_USER_LOCKDOWN");
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ignored) {
            }
            Object[] r = Sys.exec("input", "keyevent", "223");
            if ((int) r[0] != 0) {
                Sys.exec("input", "keyevent", "26");
            }
        }, "th-ks-recover");
        t.start();

        String msg = killed > 0
                ? T.k("r_hide_keystore_recover_msg", String.valueOf(killed))
                : T.k("r_hide_keystore_recover_lock_only");
        return ok(msg).put("cleaned", killed).put("needsSoftReboot", false);
    }

    /**
     * Safely terminates stacked/runaway TrickyStore / AlwaysStrong / TEESimulator daemons in two passes
     * (watchdogs first, then supervisors/daemons/injectors, plus a short straggler sweep) without touching
     * Zygisk companion, keystore2, zygote, system_server, or KernelSU.
     */
    static int cleanupTrickyDaemons() {
        int selfPid = Os.getpid();
        Set<Integer> killed = new LinkedHashSet<>();
        killTrickyByOrder(selfPid, killed);
        if (!killed.isEmpty()) {
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ignored) {
            }
            killTrickyByOrder(selfPid, killed);
        }
        return killed.size();
    }

    /** Signals watchdogs first, then supervisors, then leaf daemons/injectors to prevent respawns. */
    private static void killTrickyByOrder(int selfPid, Set<Integer> killed) {
        ProcSnapshot snap = scanProcSnapshot();
        killMatchingKinds(snap, selfPid, killed, "service");
        killMatchingKinds(snap, selfPid, killed, "supervisor");
        killMatchingKinds(snap, selfPid, killed, null);
    }

    private static void killMatchingKinds(
            ProcSnapshot snap, int selfPid, Set<Integer> killed, String onlyKind) {
        for (Map.Entry<Integer, String> e : snap.trickyPidKinds.entrySet()) {
            int pid = e.getKey();
            if (pid <= 2 || pid == selfPid) continue;
            String kind = e.getValue();
            if (onlyKind != null) {
                if (!onlyKind.equals(kind)) continue;
            } else if ("service".equals(kind) || "supervisor".equals(kind)) {
                continue;
            }
            try {
                Os.kill(pid, 9);
                killed.add(pid);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class ProcSnapshot {
        final Map<Integer, String> trickyPidKinds;
        final RootHidePolicy.TrickyProcEval trickyEval;
        final int keystorePid;
        final long keystoreStartTicks;
        final long sysServerStartTicks;

        ProcSnapshot(
                Map<Integer, String> trickyPidKinds,
                RootHidePolicy.TrickyProcEval trickyEval,
                int keystorePid,
                long keystoreStartTicks,
                long sysServerStartTicks) {
            this.trickyPidKinds = trickyPidKinds;
            this.trickyEval = trickyEval;
            this.keystorePid = keystorePid;
            this.keystoreStartTicks = keystoreStartTicks;
            this.sysServerStartTicks = sysServerStartTicks;
        }
    }

    private static ProcSnapshot scanProcSnapshot() {
        Map<Integer, String> trickyPids = new LinkedHashMap<>();
        List<String> trickyCmds = new ArrayList<>();
        int keystorePid = -1;
        long keystoreStartTicks = -1L;
        long sysServerStartTicks = -1L;
        int selfPid = Os.getpid();

        File proc = new File("/proc");
        String[] names = proc.list();
        if (names != null) {
            for (String name : names) {
                int pid = parsePositivePid(name);
                if (pid <= 1 || pid == selfPid) continue;
                String cmd = readProcCmdline(pid);
                if (cmd == null || cmd.isEmpty()) continue;

                String kind = RootHidePolicy.classifyTrickyProc(cmd);
                if (kind != null) {
                    trickyPids.put(pid, kind);
                    trickyCmds.add(cmd);
                    continue;
                }
                String firstTok = firstToken(cmd);
                if ("/system/bin/keystore2".equals(firstTok) || "keystore2".equals(firstTok)) {
                    keystorePid = pid;
                    keystoreStartTicks = RootHidePolicy.parseProcStatStartTicks(
                            Sys.readTrim("/proc/" + pid + "/stat"));
                } else if ("system_server".equals(firstTok)) {
                    sysServerStartTicks = RootHidePolicy.parseProcStatStartTicks(
                            Sys.readTrim("/proc/" + pid + "/stat"));
                }
            }
        }
        return new ProcSnapshot(
                trickyPids,
                RootHidePolicy.evaluateTrickyProcs(trickyCmds),
                keystorePid,
                keystoreStartTicks,
                sysServerStartTicks);
    }

    private static int parsePositivePid(String s) {
        if (s == null || s.isEmpty()) return -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readProcCmdline(int pid) {
        String raw = Sys.read("/proc/" + pid + "/cmdline");
        if (raw == null || raw.isEmpty()) return null;
        return raw.replace('\0', ' ').trim();
    }

    private static String firstToken(String s) {
        int sp = s.indexOf(' ');
        return sp > 0 ? s.substring(0, sp) : s;
    }

    private static String readKeystoreLogcat(int keystorePid) {
        Process p = null;
        Thread killer = null;
        AtomicBoolean done = new AtomicBoolean(false);
        try {
            p = new ProcessBuilder(
                    "logcat", "-d", "-v", "brief",
                    "--pid=" + keystorePid,
                    "-s", "keystore2:I")
                    .redirectErrorStream(true)
                    .start();
            p.getOutputStream().close();
            final Process proc = p;
            killer = new Thread(() -> {
                try {
                    Thread.sleep(4_000L);
                    if (!done.get() && proc.isAlive()) {
                        proc.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                }
            }, "th-ks-logcat-timeout");
            killer.setDaemon(true);
            killer.start();

            Deque<String> kept = new ArrayDeque<>(256);
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 8192)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (RootHidePolicy.isRelevantKeystoreLogLine(line)) {
                        if (kept.size() >= 256) kept.removeFirst();
                        kept.addLast(line);
                    }
                }
            }
            p.waitFor(1, TimeUnit.SECONDS);
            StringBuilder sb = new StringBuilder();
            for (String line : kept) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            done.set(true);
            if (killer != null) killer.interrupt();
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }

    private static int syncTrickyImpl(Set<String> targets, Set<String> installedPkgs) throws IOException {
        if (!new File(TRICKY_DATA_DIR).isDirectory()) return 0;
        File targetFile = new File(TRICKY_TARGET);
        String existing = targetFile.exists() ? Sys.readAll(TRICKY_TARGET, 256 * 1024) : "";
        int mode = 0600;
        int uid = ROOT_UID;
        int gid = ROOT_UID;
        if (targetFile.exists()) {
            try {
                android.system.StructStat st = Os.stat(TRICKY_TARGET);
                mode = st.st_mode & 0777;
                uid = st.st_uid;
                gid = st.st_gid;
            } catch (Throwable ignored) {
            }
        }
        List<String> desired = buildTrickyDesiredEntries(targets, installedPkgs);
        RootHidePolicy.MergeResult merged = RootHidePolicy.mergeTrickyTargets(existing, desired);
        if (merged.added > 0) {
            writeAtomicNoDirChmod(targetFile,
                    merged.content.getBytes(StandardCharsets.UTF_8),
                    uid, gid, mode);
        }
        return merged.added;
    }

    private static JSONObject addRecommendedTargets(String b64) throws Exception {
        Set<String> installedPkgs = readInstalledPackages();
        LspModules.Result lsp = LspModules.get();
        List<KsuModules.Module> ksuMods = KsuModules.get();
        boolean hmaActive = isHmaActive(installedPkgs, ksuMods, lsp);
        Set<String> detectedSensitive = detectSensitivePkgs(installedPkgs, lsp);

        JSONObject rawCfg = loadOrCreateConfig(hmaActive, detectedSensitive);
        boolean appListHide = rawCfg.optBoolean("appListHide", !hmaActive);
        boolean debugHide = rawCfg.optBoolean("debugHide", true);
        Set<String> targets = jsonArrayToSafeSet(rawCfg.optJSONArray("targets"));
        Set<String> hiddenPkgs = jsonArrayToSafeSet(rawCfg.optJSONArray("hiddenPkgs"));
        hiddenPkgs.add("com.thermalhunter");

        Set<String> toAdd = new TreeSet<>();
        if (b64 != null && !b64.isEmpty()) {
            try {
                String json = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
                List<String> valid = parseAndValidatePkgArray(new JSONArray(json), true);
                if (valid == null) return fail(T.k("r_bad_pkg"));
                for (String pkg : valid) {
                    if (!targets.contains(pkg) && !hiddenPkgs.contains(pkg)
                            && !"com.thermalhunter".equals(pkg)) {
                        toAdd.add(pkg);
                    }
                }
            } catch (Throwable e) {
                return fail(T.k("r_hide_bad_payload"));
            }
        } else {
            toAdd.addAll(detectRecommendedTargets(installedPkgs, hiddenPkgs, targets));
        }

        if (!toAdd.isEmpty()) {
            targets.addAll(toAdd);
            List<String> sortedTargets = new ArrayList<>(targets);
            Collections.sort(sortedTargets);
            List<String> sortedHidden = new ArrayList<>(hiddenPkgs);
            Collections.sort(sortedHidden);

            JSONObject rootCfg = new JSONObject()
                    .put("version", 1)
                    .put("appListHide", appListHide)
                    .put("debugHide", debugHide)
                    .put("targets", toJsonArray(sortedTargets))
                    .put("hiddenPkgs", toJsonArray(sortedHidden));

            writeAtomic(new File(ROOTHIDE_JSON),
                    rootCfg.toString().getBytes(StandardCharsets.UTF_8),
                    SYSTEM_UID, SYSTEM_UID, 0600, 0700);
            StringBuilder targetsTxt = new StringBuilder();
            for (String pkg : sortedTargets) targetsTxt.append(pkg).append('\n');
            writeAtomic(new File(TARGETS_LIST),
                    targetsTxt.toString().getBytes(StandardCharsets.UTF_8),
                    ROOT_UID, ROOT_UID, 0600, 0700);

            Map<String, Boolean> moduleConf = RootHidePolicy.parseConfigConf(Sys.readAll(CONFIG_CONF, 64 * 1024));
            if (Boolean.TRUE.equals(moduleConf.get("TRICKY_SYNC")) && new File(TRICKY_DATA_DIR).isDirectory()) {
                syncTrickyImpl(targets, installedPkgs);
            }
        }

        return ok(T.k("r_hide_recommended_added", toAdd.size()))
                .put("added", toAdd.size())
                .put("addedPkgs", toSortedJsonArray(toAdd));
    }

    private static JSONObject fixKsuFeature(String name, String val) throws Exception {
        if (!"selinux_hide".equals(name) && !"kernel_umount".equals(name)) {
            return fail(T.k("r_hide_ksu_feature_denied", name));
        }
        if (!"0".equals(val) && !"1".equals(val)) {
            return fail(T.k("r_hide_ksu_feature_bad_val", val));
        }
        if (!Sys.exists(KSUD)) return fail(T.k("r_hide_ksud_missing"));

        Object[] setRes = Sys.exec(KSUD, "feature", "set", name, val);
        if ((int) setRes[0] != 0) {
            return fail(T.k("r_hide_ksu_feature_failed", name, String.valueOf(setRes[1])));
        }
        Object[] saveRes = Sys.exec(KSUD, "feature", "save");
        if ((int) saveRes[0] != 0) {
            return fail(T.k("r_hide_ksu_feature_save_failed", String.valueOf(saveRes[1])));
        }
        return ok(T.k("r_hide_ksu_feature_ok", name, val));
    }

    private static JSONObject installModule(String zipPath) throws Exception {
        if (!isValidModuleZipPath(zipPath)) {
            return fail(T.k("r_hide_bad_zip"));
        }
        File zipFile = new File(zipPath);
        String canon;
        try {
            canon = zipFile.getCanonicalPath();
        } catch (IOException e) {
            return fail(T.k("r_hide_bad_zip"));
        }
        if (!zipFile.isFile() || (!canon.startsWith("/data/") && !canon.startsWith("/cache/"))) {
            return fail(T.k("r_hide_bad_zip"));
        }

        String[] cmd;
        if (Sys.exists(KSUD)) {
            cmd = new String[]{KSUD, "module", "install", canon};
        } else if (Sys.exists(APD)) {
            cmd = new String[]{APD, "module", "install", canon};
        } else if (resolveInPath("magisk") != null) {
            cmd = new String[]{resolveInPath("magisk"), "--install-module", canon};
        } else {
            return fail(T.k("r_hide_no_installer"));
        }

        // Preserve existing module config and targets across reinstall/update.
        String prevConf = Sys.readAll(CONFIG_CONF, 64 * 1024);
        String prevTargets = Sys.readAll(TARGETS_LIST, 256 * 1024);

        Object[] inst = Sys.exec(cmd);
        if ((int) inst[0] != 0) {
            return fail(T.k("r_hide_module_install_failed", String.valueOf(inst[1])));
        }
        KsuModules.invalidate();

        // Clear any stale bootloop marker and safeMode latch left by a prior boot/install.
        new File(BOOT_MARKER).delete();
        JSONObject postInstStatus = readJsonObjectFile(STATUS_JSON);
        boolean freshFromInstaller = postInstStatus != null && !postInstStatus.optBoolean("safeMode", true);
        int modVc = freshFromInstaller ? postInstStatus.optInt("moduleVersionCode", 0) : 0;
        if (modVc <= 0) {
            modVc = readModuleVersionCode(MOD_DIR + "/module.prop");
        }
        if (modVc <= 0 && postInstStatus != null) {
            modVc = postInstStatus.optInt("moduleVersionCode", 0);
        }

        Map<String, Boolean> conf = RootHidePolicy.parseConfigConf(prevConf);
        String confContent = prevConf != null ? prevConf : RootHidePolicy.formatConfigConf(conf);
        writeAtomic(new File(CONFIG_CONF),
                confContent.getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);

        String targetsContent = prevTargets;
        JSONObject rootCfg = readJsonObjectFile(ROOTHIDE_JSON);
        Set<String> targets = rootCfg != null
                ? jsonArrayToSafeSet(rootCfg.optJSONArray("targets"))
                : Collections.emptySet();
        if (targetsContent == null) {
            StringBuilder sb = new StringBuilder();
            for (String t : targets) sb.append(t).append('\n');
            targetsContent = sb.toString();
        }
        writeAtomic(new File(TARGETS_LIST),
                targetsContent.getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);

        // Apply live-safe actions immediately so benefits take effect without cold reboot.
        boolean compatCleaned = false;
        if (Boolean.TRUE.equals(conf.get("CLEAN_COMPAT_RESIDUE"))) {
            compatCleaned = cleanCompatImpl() == null;
        }
        List<String> propsModified = Collections.emptyList();
        if (Boolean.TRUE.equals(conf.get("PROP_SPOOF"))) {
            propsModified = applyPropsNow(resolveResetprop(),
                    Boolean.TRUE.equals(conf.get("SPOOF_DEBUG_PROPS")));
        }
        int susfsApplied = 0;
        if (Boolean.TRUE.equals(conf.get("SUSFS_AUTO"))) {
            susfsApplied = applySusfsLive();
        }
        int trickySynced = 0;
        if (Boolean.TRUE.equals(conf.get("TRICKY_SYNC")) && new File(TRICKY_DATA_DIR).isDirectory()) {
            trickySynced = syncTrickyImpl(targets, readInstalledPackages());
        }

        JSONObject freshStatus = new JSONObject()
                .put("moduleVersionCode", modVc)
                .put("safeMode", false)
                .put("bootTime", 0)
                .put("postFsRan", false)
                .put("serviceRan", false)
                .put("propsModified", toJsonArray(propsModified))
                .put("compatCleaned", compatCleaned)
                .put("susfsDetected", resolveSusfs() != null)
                .put("susfs4ksuActive", isKsuModActive(KsuModules.get(), "susfs4ksu"))
                .put("susfsApplied", susfsApplied)
                .put("trickySynced", trickySynced);
        writeAtomic(new File(STATUS_JSON),
                (freshStatus.toString() + "\n").getBytes(StandardCharsets.UTF_8),
                ROOT_UID, ROOT_UID, 0600, 0700);

        JSONObject live = new JSONObject()
                .put("compatCleaned", compatCleaned)
                .put("propsModified", toJsonArray(propsModified))
                .put("susfsApplied", susfsApplied)
                .put("trickySynced", trickySynced);

        return ok(T.k("r_hide_module_installed", propsModified.size(), susfsApplied, trickySynced))
                .put("liveActions", live)
                .put("needsSoftReboot", false);
    }

    private static int readModuleVersionCode(String propPath) {
        String prop = Sys.readAll(propPath, 16 * 1024);
        if (prop == null) return 0;
        for (String line : prop.split("\\r?\\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            if ("versionCode".equals(line.substring(0, eq).trim())) {
                try {
                    return Integer.parseInt(line.substring(eq + 1).trim());
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static int applySusfsLive() {
        String susfs = resolveSusfs();
        if (susfs == null) return 0;
        int applied = 0;
        if (Sys.exists(SYS_DIR) && addSusPath(susfs, SYS_DIR)) applied++;
        if (Sys.exists(COMPAT_SRC) && addSusPath(susfs, COMPAT_SRC)) applied++;
        return applied;
    }

    private static boolean addSusPath(String susfs, String path) {
        if ((int) Sys.exec(susfs, "add_sus_path_loop", path)[0] == 0) return true;
        return (int) Sys.exec(susfs, "add_sus_path", path)[0] == 0;
    }

    // ---------------------------------------------------------------- system readers & helpers

    private static boolean isValidModuleZipPath(String path) {
        if (path == null || path.isEmpty() || path.indexOf('\0') >= 0) return false;
        if (path.contains("..")) return false;
        return path.startsWith("/data/") || path.startsWith("/cache/");
    }

    private static boolean isCompatMounted(String mountinfo) {
        if (mountinfo == null) return false;
        return mountinfo.contains(COMPAT_TARGET) || mountinfo.contains("thermalhunter_compat_enforce");
    }

    private static boolean isHookActive() {
        JSONObject j = readJsonObjectFile(STATS_JSON);
        if (j == null) return false;
        long elapsed = j.optLong("elapsed", -1);
        if (elapsed < 0) return false;
        long delta = SystemClock.elapsedRealtime() - elapsed;
        return delta >= -5_000L && delta < 90_000L;
    }

    private static Map<String, Integer> readKsuFeatures() {
        if (!Sys.exists(KSUD)) return Collections.emptyMap();
        Object[] r = Sys.exec(KSUD, "feature", "list");
        if ((int) r[0] != 0) return Collections.emptyMap();
        return parseKsuFeatures(String.valueOf(r[1]));
    }

    private static String readKsudVersion() {
        if (!Sys.exists(KSUD)) return "";
        Object[] r = Sys.exec(KSUD, "--version");
        if ((int) r[0] != 0) return "";
        String out = String.valueOf(r[1]).trim();
        int nl = out.indexOf('\n');
        return nl >= 0 ? out.substring(0, nl).trim() : out;
    }

    private static Map<String, String> readZnctlStatus() {
        String bin = resolveZnctl();
        if (bin == null) return Collections.emptyMap();
        Object[] r = Sys.exec(bin, "status");
        if ((int) r[0] != 0) return Collections.emptyMap();
        return parseZnctlStatus(String.valueOf(r[1]));
    }

    private static String resolveZnctl() {
        for (String cand : new String[]{
                "/data/adb/modules/zygisksu/bin/znctl",
                "/data/adb/ksu/bin/znctl"
        }) {
            if (new File(cand).canExecute()) return cand;
        }
        return resolveInPath("znctl");
    }

    private static String resolveResetprop() {
        for (String cand : new String[]{
                "/data/adb/ksu/bin/resetprop",
                "/data/adb/magisk/resetprop",
                "/data/adb/ap/bin/resetprop"
        }) {
            if (new File(cand).canExecute()) return cand;
        }
        return resolveInPath("resetprop");
    }

    private static String resolveSusfs() {
        String cand = "/data/adb/ksu/bin/ksu_susfs";
        if (new File(cand).canExecute()) return cand;
        return resolveInPath("ksu_susfs");
    }

    private static String resolveInPath(String name) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isEmpty()) return null;
        for (String dir : pathEnv.split(":")) {
            if (dir.isEmpty()) continue;
            File f = new File(dir, name);
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        return null;
    }

    private static String readGlobalSetting(String key) {
        Object[] r = Sys.exec("settings", "get", "global", key);
        if ((int) r[0] != 0) return "";
        return String.valueOf(r[1]).trim();
    }

    private static Set<String> readInstalledPackages() {
        Set<String> pkgs = new LinkedHashSet<>();
        String content = Sys.readAll(PACKAGES_LIST, 4 << 20);
        if (content == null || content.isEmpty()) return pkgs;
        for (String raw : content.split("\\r?\\n")) {
            int sp = raw.indexOf(' ');
            if (sp <= 0) continue;
            String pkg = raw.substring(0, sp).trim();
            if (!pkg.isEmpty()) pkgs.add(pkg);
        }
        return pkgs;
    }

    static boolean isHmaActive(
            Set<String> installedPkgs,
            List<KsuModules.Module> ksuMods,
            LspModules.Result lsp) {
        if (ksuMods != null) {
            for (KsuModules.Module m : ksuMods) {
                if (m != null && m.id != null && !m.disabled && !m.remove) {
                    String lower = m.id.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("hma") || lower.contains("_hma") || lower.contains("hidemyapplist")) {
                        return true;
                    }
                }
            }
        }
        if (lsp != null && lsp.available) {
            for (LspModules.Module m : lsp.modules) {
                if (m != null && m.enabled && m.pkg != null && RootHidePolicy.HMA_PKGS.contains(m.pkg)) {
                    return true;
                }
            }
            return false;
        }
        if (installedPkgs != null) {
            for (String pkg : RootHidePolicy.HMA_PKGS) {
                if (installedPkgs.contains(pkg)) return true;
            }
        }
        return false;
    }

    static Set<String> collectRecommendedTargets(
            Set<String> installedPkgs,
            Set<String> raspDetectedPkgs,
            Set<String> hiddenPkgs,
            Set<String> currentTargets) {
        Set<String> out = new TreeSet<>();
        if (installedPkgs != null) {
            for (String pkg : RootHidePolicy.KNOWN_PROTECTED_PKGS) {
                if (installedPkgs.contains(pkg)) out.add(pkg);
            }
        }
        if (raspDetectedPkgs != null) {
            for (String pkg : raspDetectedPkgs) {
                if (isHideablePackage(pkg)) out.add(pkg);
            }
        }
        out.remove("com.thermalhunter");
        out.remove("android");
        out.remove("system");
        if (hiddenPkgs != null) out.removeAll(hiddenPkgs);
        if (currentTargets != null) out.removeAll(currentTargets);
        return out;
    }

    private static Set<String> detectRecommendedTargets(
            Set<String> installedPkgs,
            Set<String> hiddenPkgs,
            Set<String> currentTargets) {
        Set<String> skip = new LinkedHashSet<>();
        skip.add("com.thermalhunter");
        skip.addAll(RootHidePolicy.KNOWN_PROTECTED_PKGS);
        if (hiddenPkgs != null) skip.addAll(hiddenPkgs);
        if (currentTargets != null) skip.addAll(currentTargets);
        Set<String> rasp = scanRaspPackagesInDir(new File(DATA_APP_DIR), skip);
        return collectRecommendedTargets(installedPkgs, rasp, hiddenPkgs, currentTargets);
    }

    static Set<String> scanRaspPackagesInDir(File appRoot, Set<String> skipPkgs) {
        Set<String> found = new TreeSet<>();
        if (appRoot == null || !appRoot.isDirectory()) return found;
        File[] topEntries = appRoot.listFiles();
        if (topEntries == null) return found;
        for (File entry : topEntries) {
            if (entry == null || !entry.isDirectory()) continue;
            String name = entry.getName();
            if (name.startsWith("~~")) {
                File[] subEntries = entry.listFiles();
                if (subEntries == null) continue;
                for (File pkgDir : subEntries) {
                    inspectPkgDirForRasp(pkgDir, skipPkgs, found);
                }
            } else {
                inspectPkgDirForRasp(entry, skipPkgs, found);
            }
        }
        return found;
    }

    private static void inspectPkgDirForRasp(File pkgDir, Set<String> skipPkgs, Set<String> found) {
        if (pkgDir == null || !pkgDir.isDirectory()) return;
        String pkg = RootHidePolicy.parseAppDirPackageName(pkgDir.getName());
        if (pkg == null || (skipPkgs != null && skipPkgs.contains(pkg))) return;
        String cacheKey = pkgDir.getAbsolutePath() + "@" + pkgDir.lastModified();
        Boolean cached = sRaspScanCache.get(cacheKey);
        if (cached != null) {
            if (cached) found.add(pkg);
            return;
        }
        boolean hit = hasRaspNativeLib(pkgDir);
        if (sRaspScanCache.size() > 1024) sRaspScanCache.clear();
        sRaspScanCache.put(cacheKey, hit);
        if (hit) found.add(pkg);
    }

    private static boolean hasRaspNativeLib(File pkgDir) {
        // 1. Extracted native libs (extractNativeLibs=true)
        for (String abiDir : new String[]{"lib/arm64", "lib/arm"}) {
            File dir = new File(pkgDir, abiDir);
            if (!dir.isDirectory()) continue;
            String[] libs = dir.list();
            if (libs == null) continue;
            for (String lib : libs) {
                if (RootHidePolicy.isRaspLibName(lib)) return true;
            }
        }
        // 2. Uncompressed / in-APK native libs (fast ZipFile central-directory O(1) lookup)
        for (String apkName : RASP_APK_NAMES) {
            File apk = new File(pkgDir, apkName);
            if (!apk.isFile()) continue;
            try (ZipFile zf = new ZipFile(apk)) {
                for (String prefix : RASP_ABI_PREFIXES) {
                    for (String lib : RootHidePolicy.RASP_LIB_NAMES) {
                        if (zf.getEntry(prefix + lib) != null) return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean isKsuModActive(List<KsuModules.Module> ksuMods, String id) {
        for (KsuModules.Module m : ksuMods) {
            if (m != null && id.equals(m.id)) {
                return !m.disabled && !m.remove;
            }
        }
        return false;
    }

    private static Set<String> detectSensitivePkgs(Set<String> installedPkgs, LspModules.Result lsp) {
        Set<String> found = new TreeSet<>();
        found.add("com.thermalhunter");
        for (String pkg : RootHidePolicy.KNOWN_SENSITIVE_PKGS) {
            if (installedPkgs.contains(pkg)) found.add(pkg);
        }
        if (lsp != null && lsp.available) {
            for (LspModules.Module m : lsp.modules) {
                if (m != null && isHideablePackage(m.pkg)) found.add(m.pkg);
            }
        }
        return found;
    }

    static List<String> buildTrickyDesiredEntries(Set<String> targets, Set<String> installedPkgs) {
        List<String> desired = new ArrayList<>();
        if (installedPkgs != null) {
            for (String entry : RootHidePolicy.GOOGLE_PAY_TRICKY_ENTRIES) {
                String base = entry.endsWith("!") || entry.endsWith("?")
                        ? entry.substring(0, entry.length() - 1)
                        : entry;
                if (installedPkgs.contains(base)) desired.add(entry);
            }
        }
        if (targets != null) desired.addAll(targets);
        return desired;
    }

    private static List<String> activeVpnInterfaces() {
        List<String> found = new ArrayList<>();
        for (String iface : Sys.list("/sys/class/net")) {
            if (!RootHidePolicy.isVpnInterfaceName(iface)) continue;
            String flagsStr = Sys.readTrim("/sys/class/net/" + iface + "/flags");
            boolean isUp = true;
            if (flagsStr != null && flagsStr.startsWith("0x")) {
                try {
                    long flags = Long.parseLong(flagsStr.substring(2), 16);
                    isUp = (flags & 0x1L) != 0L;
                } catch (NumberFormatException ignored) {
                }
            }
            if (isUp) found.add(iface);
        }
        Collections.sort(found);
        return found;
    }

    private static JSONObject readCompanionModuleInfo() throws JSONException {
        File dir = new File(MOD_DIR);
        boolean installed = dir.isDirectory();
        boolean enabled = installed
                && !Sys.exists(MOD_DIR + "/disable")
                && !Sys.exists(MOD_DIR + "/remove");
        int versionCode = 0;
        String version = "";
        if (installed) {
            String prop = Sys.readAll(MOD_DIR + "/module.prop", 16 * 1024);
            if (prop != null) {
                for (String line : prop.split("\\r?\\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if ("version".equals(k)) version = v;
                    else if ("versionCode".equals(k)) {
                        try {
                            versionCode = Integer.parseInt(v);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        }
        JSONObject status = readJsonObjectFile(STATUS_JSON);
        if (status == null) status = new JSONObject();
        boolean safeMode = status.optBoolean("safeMode", false);
        return new JSONObject()
                .put("installed", installed)
                .put("enabled", enabled)
                .put("versionCode", versionCode)
                .put("version", version)
                .put("safeMode", safeMode)
                .put("status", status);
    }

    private static JSONObject loadOrCreateConfig(boolean hmaActive, Set<String> detectedSensitive) {
        JSONObject existing = readJsonObjectFile(ROOTHIDE_JSON);
        if (existing != null) return existing;
        return buildDefaultConfig(hmaActive, detectedSensitive);
    }

    private static JSONObject buildConfigResponse(
            boolean appListHide,
            boolean debugHide,
            Set<String> targets,
            Set<String> hiddenPkgs,
            Map<String, Boolean> moduleConf) throws JSONException {
        JSONObject mc = new JSONObject();
        for (String key : RootHidePolicy.CONFIG_KEYS) {
            mc.put(key, Boolean.TRUE.equals(moduleConf.get(key)));
        }
        return new JSONObject()
                .put("appListHide", appListHide)
                .put("debugHide", debugHide)
                .put("targets", toSortedJsonArray(targets))
                .put("hiddenPkgs", toSortedJsonArray(hiddenPkgs))
                .put("moduleConf", mc);
    }

    private static JSONObject readJsonObjectFile(String path) {
        String s = Sys.readAll(path, 512 * 1024);
        if (s == null || s.trim().isEmpty()) return null;
        try {
            return new JSONObject(s);
        } catch (JSONException e) {
            return null;
        }
    }

    private static Set<String> readJsonArrayFile(String path) {
        String s = Sys.readAll(path, 512 * 1024);
        if (s == null || s.trim().isEmpty()) return Collections.emptySet();
        try {
            return jsonArrayToSafeSet(new JSONArray(s));
        } catch (JSONException e) {
            return Collections.emptySet();
        }
    }

    private static Set<String> jsonArrayToSafeSet(JSONArray arr) {
        Set<String> out = new LinkedHashSet<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            String p = arr.optString(i, "").trim();
            if (isHideablePackage(p)) out.add(p);
        }
        return out;
    }

    private static JSONArray toJsonArray(List<String> items) {
        JSONArray arr = new JSONArray();
        if (items != null) for (String s : items) arr.put(s);
        return arr;
    }

    private static JSONArray toSortedJsonArray(Set<String> items) {
        List<String> sorted = new ArrayList<>(items == null ? Collections.emptySet() : items);
        Collections.sort(sorted);
        return toJsonArray(sorted);
    }

    private static String joinStrings(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static String joinSample(List<String> items, int limit, int maxItemLen) {
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(limit, items.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            String s = items.get(i);
            if (s.length() > maxItemLen) s = s.substring(0, maxItemLen) + "…";
            sb.append(s);
        }
        if (items.size() > shown) sb.append(" (+").append(items.size() - shown).append(')');
        return sb.toString();
    }

    private static void writeAtomic(File target, byte[] bytes, int uid, int gid, int mode, int dirMode)
            throws IOException {
        File dir = target.getParentFile();
        if (dir != null) {
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("mkdir failed: " + dir);
            }
            chownQuiet(dir.getAbsolutePath(), uid, gid);
            chmodQuiet(dir.getAbsolutePath(), dirMode);
        }
        writeAtomicNoDirChmod(target, bytes, uid, gid, mode);
    }

    private static void writeAtomicNoDirChmod(File target, byte[] bytes, int uid, int gid, int mode)
            throws IOException {
        File dir = target.getParentFile();
        if (dir == null) throw new IOException("missing parent dir: " + target);
        File tmp = new File(dir, "." + target.getName() + ".tmp." + Os.getpid() + "." + System.nanoTime());
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        chownQuiet(tmp.getAbsolutePath(), uid, gid);
        chmodQuiet(tmp.getAbsolutePath(), mode);
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("rename failed: " + target);
        }
    }

    private static void chownQuiet(String path, int uid, int gid) {
        try {
            Os.chown(path, uid, gid);
        } catch (Throwable ignored) {
        }
    }

    private static void chmodQuiet(String path, int mode) {
        try {
            Os.chmod(path, mode);
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject makeCheck(
            String id, String level, String title, String detail,
            String fixAction, String fixLabel, boolean needsSoftReboot) throws JSONException {
        return new JSONObject()
                .put("id", id)
                .put("level", level)
                .put("title", title)
                .put("detail", detail)
                .put("fixAction", fixAction == null ? "" : fixAction)
                .put("fixLabel", fixLabel == null ? "" : fixLabel)
                .put("needsSoftReboot", needsSoftReboot);
    }

    private static JSONObject ok(String msg) throws JSONException {
        return new JSONObject().put("ok", true).put("msg", msg);
    }

    private static JSONObject fail(String error) throws JSONException {
        return new JSONObject().put("ok", false).put("error", error);
    }
}
