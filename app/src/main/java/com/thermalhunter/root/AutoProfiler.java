package com.thermalhunter.root;

import android.os.Process;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自动归因：在 root 进程里常驻一个最低优先级线程，周期性地对「注入了模块且正在占用 CPU」的宿主进程
 * 低频采样，持续给出每个 LSPosed / Zygisk 模块实际消耗的 CPU。
 *
 * 开销控制：
 * - 只有用户停留在「LSP模块 / KSU模块」标签时才续期运行，20 秒无需求即暂停；
 * - 每次采样 6~8 秒、40Hz，采样完成后强制冷却 25 秒再开始下一轮；宿主空闲时跳过；
 * - 最多同时采样 4 个进程。
 */
final class AutoProfiler implements Runnable {

    static final int COOLDOWN_MS = 25_000, IDLE_RECHECK_MS = 10_000, WARMUP_SEC = 6, WINDOW_SEC = 8, FREQ = 40;
    private static final double MIN_HOST_CPU = 2.0;   // 宿主进程（单核%）低于此值不采样
    private static final double EMA = 0.6;             // 新窗口的权重
    private static final long DEMAND_TIMEOUT_MS = 20_000;

    private final Scanner scanner;
    private volatile boolean enabled = true;
    private volatile boolean broken;                   // simpleperf 不可用，停止尝试
    private volatile boolean warmedUp;
    private volatile long lastDemand;
    private volatile JSONObject latest;
    private boolean lastCycleSampled;
    private final Map<String, Double> emaCpu = new HashMap<>();

    static boolean shouldRunCycle(boolean enabled, boolean broken, long nowMs, long lastDemandMs) {
        return enabled && !broken && lastDemandMs > 0 && nowMs - lastDemandMs <= DEMAND_TIMEOUT_MS;
    }

    static long nextSleepMs(int nextIntervalMs, long spentMs, boolean sampled) {
        if (sampled) return Math.max(COOLDOWN_MS, nextIntervalMs);
        return Math.max(2000L, nextIntervalMs - spentMs);
    }

    AutoProfiler(Scanner scanner) {
        this.scanner = scanner;
    }

    void setEnabled(boolean on) {
        enabled = on;
        if (!on) latest = null;
    }

    /** 每次 SNAPSHOT 调用：表示有人在看数据，并返回最新归因结果（可能为 null）。 */
    JSONObject poll() {
        lastDemand = SystemClock.elapsedRealtime();
        return enabled ? latest : null;
    }

    void start() {
        Thread t = new Thread(this, "auto-profiler");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST);
        } catch (Throwable ignored) {
        }
        Profiler.cleanupTempFiles(new java.io.File(Profiler.DIR));
        while (true) {
            long start = SystemClock.elapsedRealtime();
            lastCycleSampled = false;
            int next;
            try {
                next = cycle();
            } catch (Throwable e) {
                latest = error(T.k("r_prof_error", e));
                next = COOLDOWN_MS;
            }
            long spent = SystemClock.elapsedRealtime() - start;
            sleep(nextSleepMs(next, spent, lastCycleSampled));
        }
    }

    /**
     * @return 距下一周期的间隔（毫秒）：采样后强制冷却 COOLDOWN_MS；宿主空闲时较快复查；
     * 未在工作（无人取数据 / 已关闭 / 扫描数据未就绪）时 2 秒后再看，以便切到模块页后尽快开始。
     */
    private int cycle() throws Exception {
        if (!shouldRunCycle(enabled, broken, SystemClock.elapsedRealtime(), lastDemand)) return 2000;
        // 至少两轮扫描后进程 CPU 才有意义（第一轮没有差值，全为 0）
        if (scanner.scans < 2) return 2000;
        if (!Profiler.available()) {
            broken = true;
            latest = error(T.k("r_no_simpleperf"));
            return COOLDOWN_MS;
        }
        Map<Integer, String> targets = pickTargets();
        if (targets.isEmpty()) {
            // 宿主都很空闲：模块占用视为 0，并逐步衰减旧数据
            decayAll();
            latest = result(null, Collections.emptyList(), T.k("r_hosts_idle"));
            return IDLE_RECHECK_MS;
        }
        Profiler.Window w;
        lastCycleSampled = true;
        try {
            w = Profiler.sample(targets, warmedUp ? WINDOW_SEC : WARMUP_SEC, FREQ);
            warmedUp = true;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("r_no_simpleperf")) broken = true;
            latest = error(msg);
            return COOLDOWN_MS;
        }
        double wallNs = Math.max(1, w.wallNs);
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, Long> e : w.moduleNs.entrySet()) {
            double cpu = e.getValue() * 100.0 / wallNs; // 单核百分比
            Double old = emaCpu.get(e.getKey());
            emaCpu.put(e.getKey(), old == null ? cpu : old * (1 - EMA) + cpu * EMA);
            seen.add(e.getKey());
        }
        for (Map.Entry<String, Double> e : emaCpu.entrySet()) {
            if (!seen.contains(e.getKey())) e.setValue(e.getValue() * (1 - EMA));
        }
        latest = result(w, new ArrayList<>(targets.values()), null);
        return COOLDOWN_MS;
    }

    /**
     * system_server + 被 LSPosed 模块作用且在占用 CPU 的应用进程，最多 4 个。
     * system_server 总是候选：Zygisk 模块（如 HMA-OSS）也会注入它，而这类注入在 LSPosed 作用域里看不到。
     */
    private Map<Integer, String> pickTargets() {
        boolean wantSystem = true;
        Set<String> scoped = new HashSet<>();
        for (LspModules.Module m : LspModules.get().modules) {
            if (!m.enabled) continue;
            for (LspModules.Scope s : m.scopes) {
                if (!"system".equals(s.pkg) && !"android".equals(s.pkg)) scoped.add(s.pkg);
            }
        }
        List<Scanner.Proc> cands = new ArrayList<>();
        synchronized (scanner.lastProcs) {
            for (Scanner.Proc p : scanner.lastProcs) {
                if (p.cpu < MIN_HOST_CPU) continue;
                if (wantSystem && "system_server".equals(p.comm)) cands.add(p);
                else if (p.pkg != null && scoped.contains(p.pkg) && "app".equals(p.kind)) cands.add(p);
            }
        }
        Collections.sort(cands, (a, b) -> Double.compare(b.cpu, a.cpu));
        Map<Integer, String> out = new LinkedHashMap<>();
        for (Scanner.Proc p : cands) {
            if (out.size() >= 4) break;
            out.put(p.pid, "system_server".equals(p.comm) ? "system_server" : shortProc(p));
        }
        return out;
    }

    private static String shortProc(Scanner.Proc p) {
        String n = p.cmdline == null || p.cmdline.isEmpty() ? p.comm : p.cmdline.split(" ")[0];
        return n;
    }

    private void decayAll() {
        for (Map.Entry<String, Double> e : emaCpu.entrySet()) e.setValue(e.getValue() * (1 - EMA));
    }

    private JSONObject result(Profiler.Window w, List<String> targets, String idle) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("time", SystemClock.elapsedRealtime());
        o.put("period", WINDOW_SEC + COOLDOWN_MS / 1000);
        if (idle != null) o.put("idle", idle);
        o.put("targets", new JSONArray(targets));
        JSONObject mods = new JSONObject();
        for (Map.Entry<String, Double> e : emaCpu.entrySet()) {
            if (e.getValue() < 0.05 && (w == null || !w.moduleNs.containsKey(e.getKey()))) continue;
            JSONObject m = new JSONObject();
            m.put("cpu", round(e.getValue()));
            if (w != null) {
                double wallNs = Math.max(1, w.wallNs);
                JSONObject procs = new JSONObject();
                Map<String, Long> pm = w.moduleProcNs.get(e.getKey());
                if (pm != null) for (Map.Entry<String, Long> pe : pm.entrySet()) {
                    procs.put(pe.getKey(), round(pe.getValue() * 100.0 / wallNs));
                }
                m.put("procs", procs);
                JSONArray methods = new JSONArray();
                Map<String, Long> mm = w.moduleMethodNs.get(e.getKey());
                if (mm != null) {
                    List<Map.Entry<String, Long>> l = new ArrayList<>(mm.entrySet());
                    Collections.sort(l, (a, b) -> Long.compare(b.getValue(), a.getValue()));
                    for (int i = 0; i < Math.min(5, l.size()); i++) {
                        methods.put(new JSONObject().put("name", l.get(i).getKey())
                                .put("cpu", round(l.get(i).getValue() * 100.0 / wallNs)));
                    }
                }
                m.put("methods", methods);
            }
            mods.put(e.getKey(), m);
        }
        o.put("modules", mods);
        if (w != null) {
            double wallNs = Math.max(1, w.wallNs);
            o.put("samples", w.samples);
            o.put("bridge", round(w.bridgeNs * 100.0 / wallNs));
            o.put("ambiguous", round(w.ambiguousNs * 100.0 / wallNs));
            o.put("javaFrac", w.samples == 0 ? 0 : round(w.javaSamples * 100.0 / w.samples));
        }
        return o;
    }

    private static JSONObject error(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
            o.put("time", SystemClock.elapsedRealtime());
        } catch (Exception ignored) {
        }
        return o;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
