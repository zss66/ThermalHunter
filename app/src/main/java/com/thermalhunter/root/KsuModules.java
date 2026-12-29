package com.thermalhunter.root;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 扫描 /data/adb/modules（KernelSU / Magisk / APatch 通用目录结构）。
 * 结果缓存 30 秒；进程归属由 Scanner 根据 exe / cmdline / 覆盖文件 / 父进程链判断。
 */
final class KsuModules {
    static final String MODULES_DIR = "/data/adb/modules";

    static final class Module {
        String id, name = "", version = "", author = "", description = "";
        boolean disabled, remove, update, skipMount;
        boolean hasService, hasPostFs, hasBootCompleted, hasZygisk, hasSystemProp, hasWebroot, hasSepolicy;
        final Set<String> tags = new LinkedHashSet<>();
    }

    private static List<Module> cache = new ArrayList<>();
    /** 模块覆盖进系统分区的文件 (/system/bin/xxx) -> 模块 id */
    private static Map<String, String> overlay = new HashMap<>();
    private static long cacheTime;

    static synchronized List<Module> get() {
        long now = System.currentTimeMillis();
        if (now - cacheTime > 30_000 || cache.isEmpty()) {
            rescan();
            cacheTime = now;
        }
        return cache;
    }

    static synchronized Map<String, String> overlay() {
        get();
        return overlay;
    }

    static synchronized void invalidate() {
        cacheTime = 0;
    }

    private static volatile String cachedRootImpl;

    static String rootImpl() {
        String r = cachedRootImpl;
        if (r != null) return r;
        if (Sys.exists("/data/adb/ksud") || Sys.exists("/data/adb/ksu")) r = "KernelSU";
        else if (Sys.exists("/data/adb/ap") || Sys.exists("/data/adb/apd")) r = "APatch";
        else if (Sys.exists("/data/adb/magisk")) r = "Magisk";
        else r = "unknown";
        cachedRootImpl = r;
        return r;
    }

    private static void rescan() {
        List<Module> list = new ArrayList<>();
        Map<String, String> ov = new HashMap<>();
        for (String id : Sys.list(MODULES_DIR)) {
            String base = MODULES_DIR + "/" + id;
            if (!new File(base).isDirectory()) continue;
            Module m = new Module();
            m.id = id;
            String prop = Sys.read(base + "/module.prop");
            if (prop != null) {
                for (String line : prop.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).trim(), v = line.substring(eq + 1).trim();
                    switch (k) {
                        case "name": m.name = v; break;
                        case "version": m.version = v; break;
                        case "author": m.author = v; break;
                        case "description": m.description = v; break;
                    }
                }
            }
            m.disabled = Sys.exists(base + "/disable");
            m.remove = Sys.exists(base + "/remove");
            m.update = Sys.exists(base + "/update");
            m.skipMount = Sys.exists(base + "/skip_mount");
            m.hasService = Sys.exists(base + "/service.sh");
            m.hasPostFs = Sys.exists(base + "/post-fs-data.sh");
            m.hasBootCompleted = Sys.exists(base + "/boot-completed.sh");
            m.hasZygisk = new File(base + "/zygisk").isDirectory();
            m.hasSystemProp = Sys.exists(base + "/system.prop");
            m.hasWebroot = new File(base + "/webroot").isDirectory();
            m.hasSepolicy = Sys.exists(base + "/sepolicy.rule");

            // 覆盖文件表 + 温控配置替换检测
            for (String part : new String[]{"system", "vendor", "product", "system_ext", "odm"}) {
                File dir = new File(base, part);
                if (!dir.isDirectory()) continue;
                String mountPrefix = part.equals("system") ? "/system" : "/" + part;
                for (String rel : Sys.walk(dir, 3000, 8)) {
                    String target = mountPrefix + rel;
                    // 模块 system/vendor/xx 实际挂载到 /vendor/xx
                    if (target.startsWith("/system/vendor/")) target = target.substring(7);
                    if (target.startsWith("/system/product/")) target = target.substring(7);
                    if (target.startsWith("/system/system_ext/")) target = target.substring(7);
                    if (!m.disabled && !m.skipMount) ov.put(target, id);
                    String low = rel.toLowerCase();
                    if (low.contains("thermal") || low.contains("thermal-engine") || low.contains("mtk_thermal")
                            || low.endsWith(".mtc") || low.contains("/thermal/")) {
                        m.tags.add(T.k("ksu_tag_thermal_replace"));
                    }
                    if (low.contains("powerhal") || low.contains("perfmgr") || low.contains("powerscntbl")
                            || low.contains("perf_config") || low.contains("fpsgo")) {
                        m.tags.add(T.k("ksu_tag_perf_config"));
                    }
                }
            }
            // 脚本关键字启发式
            StringBuilder scripts = new StringBuilder();
            for (String s : new String[]{"service.sh", "post-fs-data.sh", "boot-completed.sh", "post-mount.sh", "system.prop"}) {
                String c = Sys.readAll(base + "/" + s, 256 * 1024);
                if (c != null) scripts.append(c).append('\n');
            }
            analyzeScriptTags(id, scripts.toString(), m.tags);
            if (m.hasZygisk) m.tags.add(T.k("ksu_tag_zygisk"));
            list.add(m);
        }
        cache = list;
        overlay = ov;
    }

    /** Pure helper for unit tests: detect thermal/scheduler/daemon-loop/wakelock script heuristics without false positives on comments, thermalhunter paths, or bounded boot-wait loops. */
    static void analyzeScriptTags(String moduleId, String rawScripts, Set<String> tags) {
        if (rawScripts == null || rawScripts.isEmpty()) return;
        StringBuilder code = new StringBuilder();
        String[] lines = rawScripts.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            code.append(trimmed).append('\n');
        }
        String sc = code.toString();
        String scNoSelf = sc.replace("thermalhunter", "");
        if (!"thermalhunter_hide".equals(moduleId) && hasThermalControl(scNoSelf)) {
            tags.add(T.k("ksu_tag_script_thermal"));
        }
        if (sc.contains("scaling_min_freq") || sc.contains("scaling_governor") || sc.contains("cpu_boost")
                || sc.contains("ged_kpi") || sc.contains("/proc/ppm") || sc.contains("cpuset") || sc.contains("uclamp")) {
            tags.add(T.k("ksu_tag_script_sched"));
        }
        if (hasPersistentLoop(lines)) {
            tags.add(T.k("ksu_tag_loop_script"));
        }
        if (sc.contains("/sys/power/wake_lock")) tags.add(T.k("ksu_tag_wakelock"));
    }

    private static boolean hasThermalControl(String sc) {
        return sc.contains("/sys/class/thermal") || sc.contains("thermal_core") || sc.contains("thermal-engine")
                || sc.contains("thermald") || sc.contains("thermal_zone") || sc.contains("mtk_thermal")
                || sc.contains("mi_thermal") || sc.contains("thermal-hal") || sc.contains("thermal_config")
                || sc.contains("stop thermal");
    }

    private static boolean hasPersistentLoop(String[] lines) {
        boolean inLoop = false;
        boolean loopHasSleep = false;
        boolean loopIsBootWait = false;
        for (String raw : lines) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.contains("while true") || t.contains("while :") || t.contains("while [ 1 ]") || t.contains("until false")) {
                inLoop = true;
                loopHasSleep = t.contains("sleep");
                loopIsBootWait = t.contains("boot_completed");
                if (t.contains("done")) {
                    if (loopHasSleep && !loopIsBootWait) return true;
                    inLoop = false;
                }
                continue;
            }
            if (!inLoop) continue;
            if (t.contains("sleep")) loopHasSleep = true;
            if (t.contains("boot_completed") || t.contains("BOOT_WAIT")) loopIsBootWait = true;
            if (t.equals("done") || t.endsWith("; done") || t.startsWith("done ")) {
                if (loopHasSleep && !loopIsBootWait) return true;
                inLoop = false;
                loopHasSleep = false;
                loopIsBootWait = false;
            }
        }
        return inLoop && loopHasSleep && !loopIsBootWait;
    }

    static Module find(String id) {
        for (Module m : get()) if (m.id.equals(id)) return m;
        return null;
    }
}
