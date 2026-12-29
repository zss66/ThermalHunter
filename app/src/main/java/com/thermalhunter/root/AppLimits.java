package com.thermalhunter.root;

import android.system.Os;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Per-app Android background policy and temporary root firewall rules. */
final class AppLimits {
    private static final String BACKGROUND_OP = "RUN_ANY_IN_BACKGROUND";
    private static final Pattern PACKAGE_UID = Pattern.compile("package:(\\S+)\\s+uid:(\\d+)");
    private static final Pattern BACKGROUND_MODE = Pattern.compile("(?m)^" + BACKGROUND_OP + ": (\\w+)");
    private static final Pattern IPTABLES_RULE = Pattern.compile(
            "--uid-owner\\s+(\\d+).*--comment\\s+\"?ThermalHunter:([A-Za-z0-9._]+)\"?");
    private static final String IPV4 = "iptables", IPV6 = "ip6tables";

    private AppLimits() {}

    static JSONObject handle(String pkg, int user, String action) throws JSONException {
        if (user < 0 || !Sys.isSafeToken(pkg) || Actions.PROTECTED_PKGS.contains(pkg)
                || "com.thermalhunter".equals(pkg)) {
            return fail(T.k("r_limits_unsafe_app"));
        }
        try {
            int uid = verifiedUid(pkg, user);
            boolean root = Os.getuid() == 0;
            switch (action) {
                case "query":
                    JSONObject result = ok();
                    result.put("background", backgroundMode(pkg, user));
                    int ipv4 = root ? queryRule(IPV4, pkg, uid) : -1;
                    int ipv6 = root ? queryRule(IPV6, pkg, uid) : -1;
                    result.put("network", ipv4 < 0 || ipv6 < 0 ? "unknown"
                            : ipv4 != ipv6 ? "partial" : ipv4 == 1 ? "blocked" : "allowed");
                    result.put("root", root);
                    return result;
                case "background_block":
                case "background_default":
                    String mode = action.equals("background_block") ? "ignore" : "default";
                    checked("cmd", "appops", "set", "--user", String.valueOf(user), pkg, BACKGROUND_OP, mode);
                    String actual = backgroundMode(pkg, user);
                    if (!mode.equals(actual)) throw new IllegalStateException("AppOps: " + actual);
                    return ok();
                case "network_block":
                case "network_allow":
                    if (!root) return fail(T.k("r_limits_need_root"));
                    setNetwork(pkg, uid, action.equals("network_block"));
                    return ok();
                default:
                    return fail(T.k("r_limits_unknown_action"));
            }
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
    }

    /** Lists third-party apps that currently have background or ThermalHunter firewall limits applied. */
    static JSONObject listActive() throws JSONException {
        Map<String, Boolean> bgBlocked = new HashMap<>();
        Set<String> thirdParty = thirdPartyPackagesUser0();
        for (String mode : new String[]{"ignore", "deny"}) {
            Object[] r = Sys.exec("cmd", "appops", "query-op", "--user", "0", BACKGROUND_OP, mode);
            if ((int) r[0] != 0) continue;
            for (String line : String.valueOf(r[1]).split("\\R")) {
                String pkg = line.trim();
                if (!pkg.isEmpty() && thirdParty.contains(pkg)
                        && !Actions.PROTECTED_PKGS.contains(pkg) && !"com.thermalhunter".equals(pkg)) {
                    bgBlocked.put(pkg, Boolean.TRUE);
                }
            }
        }

        Map<String, Integer> v4 = Os.getuid() == 0 ? queryActiveFirewall(IPV4) : Collections.emptyMap();
        Map<String, Integer> v6 = Os.getuid() == 0 ? queryActiveFirewall(IPV6) : Collections.emptyMap();

        // key: pkg + ":" + user
        Map<String, JSONObject> entries = new TreeMap<>();
        for (String pkg : bgBlocked.keySet()) {
            String key = pkg + ":0";
            JSONObject o = new JSONObject();
            o.put("pkg", pkg);
            o.put("user", 0);
            o.put("bgBlocked", true);
            o.put("network", "allowed");
            entries.put(key, o);
        }
        Set<String> netKeys = new HashSet<>();
        netKeys.addAll(v4.keySet());
        netKeys.addAll(v6.keySet());
        for (String key : netKeys) {
            boolean has4 = v4.containsKey(key);
            boolean has6 = v6.containsKey(key);
            String net = (has4 && has6) ? "blocked" : "partial";
            JSONObject o = entries.get(key);
            if (o == null) {
                int colon = key.lastIndexOf(':');
                String pkg = key.substring(0, colon);
                int user = Integer.parseInt(key.substring(colon + 1));
                o = new JSONObject();
                o.put("pkg", pkg);
                o.put("user", user);
                o.put("bgBlocked", false);
                entries.put(key, o);
            }
            o.put("network", net);
        }

        JSONArray arr = new JSONArray();
        for (JSONObject o : entries.values()) arr.put(o);
        JSONObject res = ok();
        res.put("items", arr);
        return res;
    }

    private static Set<String> thirdPartyPackagesUser0() {
        Set<String> out = new HashSet<>();
        Object[] r = Sys.exec("cmd", "package", "list", "packages", "-3", "--user", "0");
        if ((int) r[0] != 0) return out;
        for (String line : String.valueOf(r[1]).split("\\R")) {
            String t = line.trim();
            if (t.startsWith("package:")) out.add(t.substring(8).trim());
        }
        return out;
    }

    private static Map<String, Integer> queryActiveFirewall(String binary) {
        Object[] r = Sys.exec(binary, "-w", "3", "-S", "OUTPUT");
        if ((int) r[0] != 0) return Collections.emptyMap();
        return parseFirewallRules(String.valueOf(r[1]));
    }

    static Map<String, Integer> parseFirewallRules(String rulesOutput) {
        Map<String, Integer> out = new HashMap<>();
        if (rulesOutput == null || rulesOutput.isEmpty()) return out;
        for (String line : rulesOutput.split("\\R")) {
            Matcher m = IPTABLES_RULE.matcher(line);
            if (!m.find()) continue;
            try {
                int uid = Integer.parseInt(m.group(1));
                String pkg = m.group(2);
                int user = uid / 100_000;
                out.put(pkg + ":" + user, uid);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static int verifiedUid(String pkg, int user) {
        String u = String.valueOf(user);
        String apps = checked("cmd", "package", "list", "packages", "-3", "-U", "--user", u, pkg);
        int uid = -1;
        for (String line : apps.split("\\R")) {
            Matcher matcher = PACKAGE_UID.matcher(line.trim());
            if (matcher.matches() && pkg.equals(matcher.group(1))) {
                uid = Integer.parseInt(matcher.group(2));
                break;
            }
        }
        int appId = uid % 100_000;
        if (uid < 0 || uid / 100_000 != user || appId < 10_000 || appId > 19_999) {
            throw new IllegalStateException(T.k("r_limits_unsafe_app"));
        }
        String packages = checked("cmd", "package", "list", "packages", "-U", "--user", u,
                "--uid", String.valueOf(uid));
        if (!packages.equals("package:" + pkg + " uid:" + uid)) {
            throw new IllegalStateException(T.k("r_limits_shared_uid"));
        }
        return uid;
    }

    private static String backgroundMode(String pkg, int user) {
        String result = checked("cmd", "appops", "get", "--user", String.valueOf(user), pkg, BACKGROUND_OP);
        Matcher matcher = BACKGROUND_MODE.matcher(result);
        if (matcher.find()) return matcher.group(1);
        if (result.startsWith("No operations")) return "default";
        throw new IllegalStateException("AppOps: " + result);
    }

    private static void setNetwork(String pkg, int uid, boolean block) {
        int ipv4 = queryRule(IPV4, pkg, uid), ipv6 = queryRule(IPV6, pkg, uid);
        if (ipv4 < 0 || ipv6 < 0) throw new IllegalStateException(T.k("r_limits_firewall_unavailable"));
        int desired = block ? 1 : 0;
        if (ipv4 != desired) updateRule(IPV4, pkg, uid, block);
        try {
            if (ipv6 != desired) updateRule(IPV6, pkg, uid, block);
        } catch (IllegalStateException failure) {
            if (ipv4 != desired) {
                try {
                    updateRule(IPV4, pkg, uid, !block);
                } catch (IllegalStateException rollback) {
                    throw new IllegalStateException(T.k("r_limits_firewall_partial"));
                }
            }
            throw failure;
        }
    }

    private static int queryRule(String binary, String pkg, int uid) {
        Object[] result = Sys.exec(rule(binary, "-C", pkg, uid));
        if ((int) result[0] == 0) return 1;
        String output = String.valueOf(result[1]);
        if ((int) result[0] == 1 && (output.isEmpty() || output.contains("Bad rule"))) return 0;
        return -1;
    }

    private static void updateRule(String binary, String pkg, int uid, boolean block) {
        checked(rule(binary, block ? "-I" : "-D", pkg, uid));
    }

    private static String[] rule(String binary, String operation, String pkg, int uid) {
        List<String> args = new ArrayList<>();
        Collections.addAll(args, binary, "-w", "3", operation, "OUTPUT");
        if ("-I".equals(operation)) args.add("1");
        Collections.addAll(args, "-m", "owner", "--uid-owner", String.valueOf(uid),
                "-m", "comment", "--comment", "ThermalHunter:" + pkg, "-j", "REJECT");
        return args.toArray(new String[0]);
    }

    private static String checked(String... args) {
        Object[] result = Sys.exec(args);
        String output = String.valueOf(result[1]);
        if ((int) result[0] != 0) throw new IllegalStateException(args[0] + ": " + output);
        return output;
    }

    private static JSONObject ok() throws JSONException {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject fail(String error) throws JSONException {
        return new JSONObject().put("ok", false).put("error", error);
    }
}
