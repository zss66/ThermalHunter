package com.thermalhunter.root;

import android.system.Os;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * root 端常驻进程入口，由 App 通过以下方式启动：
 *   su -c 'CLASSPATH=<apk> exec app_process /system/bin com.thermalhunter.root.RootMain'
 * 也可通过 Shizuku 以 shell 身份（uid 2000）启动，此时模块相关操作不可用。
 * 协议：stdin 每行一条命令，stdout 每行一个以 "@@" 开头的 JSON 响应。
 * stdin 关闭（App 退出）时进程自动结束，不会残留后台耗电。
 */
public final class RootMain {

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), false);
        // 防止框架代码向 stdout 打印杂讯污染协议
        System.setOut(new PrintStream(new java.io.OutputStream() {
            @Override
            public void write(int b) {
            }
        }));
        Scanner scanner = new Scanner();
        Actions actions = new Actions(scanner);
        // 自动归因只在 root 下可用（shell 无权采样其他进程）
        autoProfiler = Os.getuid() == 0 ? new AutoProfiler(scanner) : null;
        if (autoProfiler != null) autoProfiler.start();
        out.println("@@READY");
        out.flush();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                JSONObject resp;
                try {
                    resp = handle(line.split(" "), scanner, actions);
                } catch (Throwable e) {
                    resp = new JSONObject();
                    try {
                        resp.put("ok", false);
                        resp.put("error", String.valueOf(e));
                    } catch (Exception ignored) {
                    }
                }
                if (resp == null) break;
                out.println("@@" + resp);
                out.flush();
            }
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    private static int intArg(String[] a, int i, int def) {
        try {
            return a.length > i ? Integer.parseInt(a[i]) : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String strArg(String[] a, int i) {
        return a.length > i ? a[i] : "";
    }

    private static AutoProfiler autoProfiler;

    /** 读取 dumpsys batterystats -c 并流式解析（输出含历史记录，可能有数 MB，不能整段读入）。 */
    private static JSONObject drain() throws Exception {
        Process p = new ProcessBuilder("dumpsys", "batterystats", "-c").redirectErrorStream(true).start();
        p.getOutputStream().close();
        JSONObject r;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 1 << 16)) {
            r = com.thermalhunter.core.DrainStats.parse(in);
        } finally {
            p.destroy();
        }
        // 部分厂商 ROM 的某个硬件功耗计数（如 Wi-Fi）单位异常，会污染 -c 里所有 uid 的总 mAh；
        // 回退读取 batterystats 的 Estimated power use 区块，按组件剔除异常项后恢复单应用耗电。
        if (r.optBoolean("ok") && !r.optBoolean("appPowerAvailable")) {
            Process fp = new ProcessBuilder("dumpsys", "batterystats").redirectErrorStream(true).start();
            fp.getOutputStream().close();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8), 1 << 16)) {
                com.thermalhunter.core.DrainStats.mergeEstimatedPower(r, in);
            } catch (Throwable ignored) {
            } finally {
                fp.destroy();
            }
        }
        return r;
    }

    /** 以 shell 身份运行时（Shizuku 模式）没有权限执行的命令前缀。 */
    private static boolean needsRoot(String cmd) {
        return cmd.startsWith("KSU_") || cmd.startsWith("LSP_") || cmd.equals("AUTOPROF")
                || cmd.startsWith("HIDE_") || cmd.equals("SOFT_REBOOT");
    }

    private static JSONObject handle(String[] a, Scanner s, Actions act) throws Exception {
        if (Os.getuid() != 0 && needsRoot(a[0])) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", T.k("r_shizuku_unavailable"));
            return o;
        }
        if (a[0].startsWith("HIDE_")) {
            return RootHide.handle(a, act);
        }
        switch (a[0]) {
            case "SNAPSHOT": {
                Display.hold();
                JSONObject snap = s.snapshot();
                // "SNAPSHOT 0"：只有悬浮窗在看，不需要自动归因（不续期，采样会在 20 秒后暂停）
                boolean wantProf = !(a.length > 1 && "0".equals(a[1]));
                JSONObject prof = autoProfiler == null || !wantProf ? null : autoProfiler.poll();
                if (prof != null) snap.put("prof", prof);
                return snap;
            }
            case "KILL":
                return act.kill(intArg(a, 1, -1), strArg(a, 2));
            case "FORCESTOP":
                return act.forceStop(strArg(a, 1), intArg(a, 2, 0));
            case "APP_DISABLE":
                return act.setAppEnabled(strArg(a, 1), intArg(a, 2, 0), false);
            case "APP_ENABLE":
                return act.setAppEnabled(strArg(a, 1), intArg(a, 2, 0), true);
            case "APP_LIMITS":
                return AppLimits.handle(strArg(a, 1), intArg(a, 2, -1), strArg(a, 3));
            case "APP_LIMITS_LIST":
                return AppLimits.listActive();
            case "KSU_KILL":
                return act.killKsuProcs(strArg(a, 1));
            case "KSU_DISABLE":
                return act.setKsuEnabled(strArg(a, 1), false);
            case "KSU_ENABLE":
                return act.setKsuEnabled(strArg(a, 1), true);
            case "LSP_DISABLE":
                return act.setLspEnabled(strArg(a, 1), false);
            case "LSP_ENABLE":
                return act.setLspEnabled(strArg(a, 1), true);
            case "AUTOPROF": { // AUTOPROF <1|0>：开关模块自动归因
                autoProfiler.setEnabled(intArg(a, 1, 1) == 1);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                return o;
            }
            case "DRAIN": // 自上次充满以来的长时耗电统计（shell 身份也有 DUMP 权限）
                return drain();
            case "REBOOT":
                return act.reboot();
            case "SOFT_REBOOT":
                return act.softReboot();
            case "REFRESH_INFO":
                return Display.info();
            case "REFRESH_SET": // REFRESH_SET <fps>，0=交还系统
                return Display.set(intArg(a, 1, 0));
            case "PING": {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                return o;
            }
            case "EXIT":
                return null;
            default: {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "unknown command " + a[0]);
                return o;
            }
        }
    }
}
