package com.thermalhunter.core;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 17 policy, config, and diagnostics evaluator shared across
 * system_server hooks, the root daemon, and JVM unit tests.
 */
public final class RootHidePolicy {
    private static final int PER_USER_RANGE = 100_000;
    private static final int FIRST_APPLICATION_UID = 10_000;
    private static final Pattern SAFE_PKG_PATTERN =
            Pattern.compile("^[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)+$");
    private static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern PEM_CERT_PATTERN =
            Pattern.compile("-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----");
    private static final List<String> VPN_IFACE_PREFIXES = Arrays.asList(
            "tun", "utun", "ppp", "pptp", "wg", "tailscale", "clash", "sing", "meta", "mihomo"
    );

    public static final Set<String> HMA_PKGS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            "com.tsng.hidemyapplist",
            "org.frknkrc44.hma_oss",
            "com.google.android.hmal"
    )));

    public static final Set<String> KNOWN_SENSITIVE_PKGS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            "com.thermalhunter",
            // KernelSU / KSU-Next / SukiSU / WebUI
            "me.weishu.kernelsu",
            "com.rifsxd.ksunext",
            "com.sukisu.ultra",
            "com.resukisu.ultra",
            "io.github.a13e300.ksuwebui",
            // Magisk / APatch
            "com.topjohnwu.magisk",
            "io.github.huskydg.magisk",
            "io.github.vvb2060.magisk",
            "me.bmax.apatch",
            // LSPosed / Xposed / EdXposed
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "de.robv.android.xposed.installer",
            "org.meowcat.edxposed.manager",
            "com.solohsu.android.edxp.manager",
            // HMA / HMAL
            "com.tsng.hidemyapplist",
            "org.frknkrc44.hma_oss",
            "com.google.android.hmal",
            // Root toolboxes / privilege helpers
            "com.byyoung.setting",
            "com.naiwa.elevate",
            // Shizuku / Terminal / File & APK tools
            "moe.shizuku.privileged.api",
            "com.termux",
            "com.termux.api",
            "com.android.adbkeyboard",
            "bin.mt.plus",
            "bin.mt.plus.canary",
            "com.gmail.heagoo.apkeditor",
            "com.gmail.heagoo.apkeditor.pro",
            // Root / environment detectors & module managers
            "io.github.vvb2060.keyattestation",
            "io.github.huskydg.memorydetector",
            "com.byxiaorun.detector",
            "icu.nullptr.nativetest",
            "com.zhenxi.jnitrace",
            "com.reveny.nativecheck",
            "io.github.mhmrdd.libxposed.checker",
            "com.dergoogler.mmrl",
            "rikka.appops",
            "com.chunqiunativecheck",
            "com.envdetector",
            "com.rootmyvivo",
            "io.github.vvb2060.ims.mod",
            "com.fyl.tiquan.custom",
            "com.github.nrfr",
            "com.lerist.fakelocation",
            "com.rosan.installer.x",
            "com.rezvorck.tiktokplugin",
            "app.morphe.manager",
            "dev.idroid.panel",
            "li.songe.gkd",
            "roro.stellar.manager",
            // Proxy / VPN / packet capture tools
            "com.github.kr328.clash",
            "com.github.kr328.clash.foss",
            "com.follow.clash",
            "io.nekohasekai.sagernet",
            "io.nekohasekai.sfa",
            "com.v2ray.ang",
            "moe.nb4a",
            "com.nb4a.throne",
            "com.metacubex.clash.meta",
            "com.github.metacubex.clash.meta",
            "com.devi766.diodos.meta",
            "com.reqable.android",
            "com.guoshi.httpcanary",
            "app.greyshirts.sslcapture"
    )));

    /** High-signal financial, payment, banking, and crypto wallet apps that commonly run anti-root/RASP checks. */
    public static final Set<String> KNOWN_PROTECTED_PKGS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            // Global & cross-border payment / fintech / crypto cards
            "com.moreta.moretamobile",
            "vnpay.smartacccount",
            "com.dogpay.app",
            "money.infini.infiniapp",
            "com.paypal.android.p2pmobile",
            "com.revolut.revolut",
            "com.transferwise.android",
            "com.google.android.apps.walletnfcrel",
            // Mainland China & HK banks / payment / e-CNY
            "cn.gov.pbc.dcep",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.unionpay.tsmservice",
            "com.android.bankabc",
            "com.icbc",
            "com.icbc.elife",
            "cmb.pb",
            "com.cmbchina.ccd.pluto.cmbActivity",
            "com.ccb.longjiLife",
            "com.chinamworld.bocmbci",
            "com.chinamworld.main",
            "com.citiccard.mobilebank",
            "com.yitong.mbank.psbc",
            "cn.com.shbank.mper",
            "com.bochk.app.aos",
            "com.airstarbank.mobilebanking",
            "com.zhongan.ibank",
            "com.octopuscards.nfc_reader",
            "com.chinatelecom.bestpayclient",
            "com.jd.jrapp",
            "com.szt.pay",
            "com.pingan.smt",
            // Crypto exchanges & wallets
            "com.binance.dev",
            "com.bybit.app",
            "com.okinc.okex.gp",
            "io.metamask",
            "com.wallet.crypto.trustapp",
            "com.coinbase.android"
    )));

    /** High-precision dedicated RASP / anti-tamper native library basenames (Talsec freeRASP, DexProtector, VNPay RASP, Bangcle Risk, Promon, V-Key). */
    public static final Set<String> RASP_LIB_NAMES = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            "libts.so",
            "libfreerasp.so",
            "libbangcle_risk.so",
            "libbangcle_risk00.so",
            "libpromonshield.so",
            "libvkey.so",
            "libdexprotector.so",
            "libvns.so",
            "libsecx.so",
            "libsandboxMonitor.so"
    )));

    public static final List<String> GOOGLE_PAY_TRICKY_ENTRIES = Collections.unmodifiableList(Arrays.asList(
            "com.google.android.gms!",
            "com.google.android.gsf!",
            "com.android.vending!",
            "com.google.android.apps.walletnfcrel"
    ));

    public static final List<String> CONFIG_KEYS = Collections.unmodifiableList(Arrays.asList(
            "PROP_SPOOF",
            "SPOOF_DEBUG_PROPS",
            "CLEAN_COMPAT_RESIDUE",
            "SUSFS_AUTO",
            "TRICKY_SYNC"
    ));

    private static final Map<String, Boolean> CONFIG_DEFAULTS;

    static {
        Map<String, Boolean> defaults = new LinkedHashMap<>();
        defaults.put("PROP_SPOOF", Boolean.TRUE);
        defaults.put("SPOOF_DEBUG_PROPS", Boolean.FALSE);
        defaults.put("CLEAN_COMPAT_RESIDUE", Boolean.TRUE);
        defaults.put("SUSFS_AUTO", Boolean.TRUE);
        defaults.put("TRICKY_SYNC", Boolean.FALSE);
        CONFIG_DEFAULTS = Collections.unmodifiableMap(defaults);
    }

    /** Result of idempotently merging entries into TrickyStore target.txt. */
    public static final class MergeResult {
        public final String content;
        public final int added;

        public MergeResult(String content, int added) {
            this.content = content;
            this.added = added;
        }
    }

    /** Result of evaluating bootloader / build / debug properties. */
    public static final class PropEval {
        public final String level;
        public final List<String> badProps;
        public final List<String> warnProps;

        public PropEval(String level, List<String> badProps, List<String> warnProps) {
            this.level = level;
            this.badProps = Collections.unmodifiableList(new ArrayList<>(badProps));
            this.warnProps = Collections.unmodifiableList(new ArrayList<>(warnProps));
        }
    }

    private RootHidePolicy() {
    }

    private static boolean isCoreSystemPkg(String pkg) {
        return "android".equals(pkg) || "system".equals(pkg);
    }

    private static boolean isTargetCaller(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs) {
        if (!enabled || callingUid < FIRST_APPLICATION_UID) {
            return false;
        }
        if (targetAppIds == null || targetAppIds.isEmpty() || hiddenPkgs == null || hiddenPkgs.isEmpty()) {
            return false;
        }
        return targetAppIds.contains(callingUid % PER_USER_RANGE);
    }

    /** Returns true when AppsFilter should hide {@code targetPkg} from {@code callingUid}. */
    public static boolean shouldFilterPackage(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String targetPkg,
            int targetAppId) {
        if (targetPkg == null || targetPkg.isEmpty() || isCoreSystemPkg(targetPkg)) {
            return false;
        }
        if (!isTargetCaller(enabled, callingUid, targetAppIds, hiddenPkgs)) {
            return false;
        }
        int callerAppId = callingUid % PER_USER_RANGE;
        if (targetAppId >= 0 && (targetAppId % PER_USER_RANGE) == callerAppId) {
            return false;
        }
        return hiddenPkgs.contains(targetPkg);
    }

    /**
     * Resolves {@code appId >= 10000} from {@code packages.list} content where EVERY package
     * sharing that {@code appId} is in {@code hiddenPkgs} (never including core system packages).
     * Safe for {@code AppsFilterBase.shouldFilterApplicationUsingCache(callingUid, targetAppId, userId)}.
     */
    public static Set<Integer> resolveExclusiveHiddenAppIds(
            Set<String> hiddenPkgs, String packagesListContent) {
        if (hiddenPkgs == null || hiddenPkgs.isEmpty()
                || packagesListContent == null || packagesListContent.isEmpty()) {
            return Collections.emptySet();
        }
        Map<Integer, Boolean> appIdAllHidden = new HashMap<>();
        for (String raw : packagesListContent.split("\\r?\\n")) {
            int sp = raw.indexOf(' ');
            if (sp <= 0) continue;
            String pkg = raw.substring(0, sp);
            int sp2 = raw.indexOf(' ', sp + 1);
            String uidToken = sp2 > sp ? raw.substring(sp + 1, sp2) : raw.substring(sp + 1).trim();
            int appId;
            try {
                appId = Integer.parseInt(uidToken) % PER_USER_RANGE;
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (appId < FIRST_APPLICATION_UID) continue;
            boolean isHidden = !isCoreSystemPkg(pkg) && hiddenPkgs.contains(pkg);
            Boolean prev = appIdAllHidden.get(appId);
            appIdAllHidden.put(appId, prev == null ? isHidden : (prev && isHidden));
        }
        Set<Integer> out = new HashSet<>();
        for (Map.Entry<Integer, Boolean> e : appIdAllHidden.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) out.add(e.getKey());
        }
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    /** Returns true when AppsFilter cache lookup should hide {@code targetAppId} from {@code callingUid}. */
    public static boolean shouldFilterAppId(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<Integer> hiddenAppIds,
            int targetAppId) {
        if (!enabled || callingUid < FIRST_APPLICATION_UID || targetAppId < FIRST_APPLICATION_UID) {
            return false;
        }
        if (targetAppIds == null || targetAppIds.isEmpty()
                || hiddenAppIds == null || hiddenAppIds.isEmpty()) {
            return false;
        }
        int callerAppId = callingUid % PER_USER_RANGE;
        int normalizedTarget = targetAppId % PER_USER_RANGE;
        if (normalizedTarget < FIRST_APPLICATION_UID || normalizedTarget == callerAppId) {
            return false;
        }
        return targetAppIds.contains(callerAppId) && hiddenAppIds.contains(normalizedTarget);
    }

    /** Filters hidden packages from {@code getPackagesForUid} results, returning null if all are stripped. */
    public static String[] filterPackagesForUid(
            boolean enabled,
            int callingUid,
            int queriedUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String[] pkgs) {
        if (pkgs == null || pkgs.length == 0 || !isTargetCaller(enabled, callingUid, targetAppIds, hiddenPkgs)) {
            return pkgs;
        }
        int callerAppId = callingUid % PER_USER_RANGE;
        if (queriedUid >= 0 && (queriedUid % PER_USER_RANGE) == callerAppId) {
            return pkgs;
        }
        List<String> kept = null;
        for (int i = 0; i < pkgs.length; i++) {
            String pkg = pkgs[i];
            boolean hide = pkg != null && !isCoreSystemPkg(pkg) && hiddenPkgs.contains(pkg);
            if (hide) {
                if (kept == null) {
                    kept = new ArrayList<>(pkgs.length);
                    for (int j = 0; j < i; j++) {
                        kept.add(pkgs[j]);
                    }
                }
            } else if (kept != null) {
                kept.add(pkg);
            }
        }
        if (kept == null) {
            return pkgs;
        }
        return kept.isEmpty() ? null : kept.toArray(new String[0]);
    }

    /** Filters hidden package names (exact or {@code pkg:suffix}) from {@code getNameForUid}. */
    public static String filterNameForUid(
            boolean enabled,
            int callingUid,
            int queriedUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String name) {
        if (name == null || name.isEmpty() || !isTargetCaller(enabled, callingUid, targetAppIds, hiddenPkgs)) {
            return name;
        }
        int callerAppId = callingUid % PER_USER_RANGE;
        if (queriedUid >= 0 && (queriedUid % PER_USER_RANGE) == callerAppId) {
            return name;
        }
        int colon = name.indexOf(':');
        String base = colon > 0 ? name.substring(0, colon) : name;
        if (isCoreSystemPkg(name) || isCoreSystemPkg(base)) {
            return name;
        }
        if (hiddenPkgs.contains(name) || (colon > 0 && hiddenPkgs.contains(base))) {
            return null;
        }
        return name;
    }

    /** Returns the spoofed Settings value for debug/developer keys, or null if not spoofed. */
    public static String spoofSettingValue(boolean debugHide, String table, String key) {
        if (!debugHide || table == null || key == null) {
            return null;
        }
        if ("global".equals(table)) {
            switch (key) {
                case "adb_enabled":
                case "adb_wifi_enabled":
                case "development_settings_enabled":
                    return "0";
                case "adb_port":
                    return "-1";
                default:
                    return null;
            }
        }
        if ("secure".equals(table)) {
            switch (key) {
                case "development_settings_enabled":
                case "adb_enabled":
                case "mock_location":
                    return "0";
                default:
                    return null;
            }
        }
        return null;
    }

    /** Extracts the package name from a flattened component ID such as {@code pkg/cls}. */
    public static String extractComponentPackageName(String componentId) {
        if (componentId == null || componentId.isEmpty()) {
            return null;
        }
        int slash = componentId.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        String pkg = componentId.substring(0, slash).trim();
        return pkg.isEmpty() ? null : pkg;
    }

    /**
     * Filters hidden packages out of colon-separated {@code Settings.Secure.enabled_accessibility_services}
     * for protected target callers, leaving non-hidden and core system services intact.
     */
    public static String filterEnabledAccessibilityServices(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String rawSetting) {
        if (rawSetting == null || rawSetting.isEmpty()
                || !isTargetCaller(enabled, callingUid, targetAppIds, hiddenPkgs)) {
            return rawSetting;
        }
        String[] parts = rawSetting.split(":");
        StringBuilder kept = null;
        boolean strippedAny = false;
        for (int i = 0; i < parts.length; i++) {
            String entry = parts[i];
            if (entry.isEmpty()) continue;
            String pkg = extractComponentPackageName(entry);
            boolean hide = pkg != null && !isCoreSystemPkg(pkg) && hiddenPkgs.contains(pkg);
            if (hide) {
                if (!strippedAny) {
                    strippedAny = true;
                    kept = new StringBuilder();
                    for (int j = 0; j < i; j++) {
                        if (parts[j].isEmpty()) continue;
                        if (kept.length() > 0) kept.append(':');
                        kept.append(parts[j]);
                    }
                }
            } else if (strippedAny) {
                if (kept.length() > 0) kept.append(':');
                kept.append(entry);
            }
        }
        return strippedAny ? kept.toString() : rawSetting;
    }

    /**
     * Returns true when {@code accessibility_enabled} should be spoofed to {@code "0"} for
     * {@code callingUid}: i.e., there are enabled services, and EVERY one of them is hidden.
     */
    public static boolean shouldSpoofAccessibilityDisabled(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String rawEnabledServices) {
        if (rawEnabledServices == null || rawEnabledServices.trim().isEmpty()
                || !isTargetCaller(enabled, callingUid, targetAppIds, hiddenPkgs)) {
            return false;
        }
        boolean hasAnyEntry = false;
        for (String part : rawEnabledServices.split(":")) {
            if (!part.trim().isEmpty()) {
                hasAnyEntry = true;
                break;
            }
        }
        if (!hasAnyEntry) {
            return false;
        }
        String filtered = filterEnabledAccessibilityServices(
                enabled, callingUid, targetAppIds, hiddenPkgs, rawEnabledServices);
        return filtered.isEmpty();
    }

    /** Returns true when an AccessibilityServiceInfo should be hidden from {@code callingUid}. */
    public static boolean shouldHideAccessibilityService(
            boolean enabled,
            int callingUid,
            Set<Integer> targetAppIds,
            Set<String> hiddenPkgs,
            String servicePkg,
            String serviceId) {
        String pkg = (servicePkg != null && !servicePkg.isEmpty())
                ? servicePkg
                : extractComponentPackageName(serviceId);
        return shouldFilterPackage(enabled, callingUid, targetAppIds, hiddenPkgs, pkg, -1);
    }

    /** Returns true if {@code iface} matches a known VPN/tunnel interface prefix. */
    public static boolean isVpnInterfaceName(String iface) {
        if (iface == null || iface.isEmpty()) {
            return false;
        }
        String lower = iface.toLowerCase(Locale.ROOT);
        for (String prefix : VPN_IFACE_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** Validates package names strictly to prevent shell/config/path injection. */
    public static boolean isSafePackageName(String pkg) {
        return pkg != null && SAFE_PKG_PATTERN.matcher(pkg).matches();
    }

    /** Returns true if {@code entryPath} has a basename matching a dedicated RASP native library. */
    public static boolean isRaspLibName(String entryPath) {
        if (entryPath == null || entryPath.isEmpty()) {
            return false;
        }
        int slash = entryPath.lastIndexOf('/');
        String base = slash >= 0 ? entryPath.substring(slash + 1) : entryPath;
        return RASP_LIB_NAMES.contains(base);
    }

    /**
     * Extracts the package name from an Android {@code /data/app} directory name
     * (e.g. {@code com.moreta.moretamobile-kNXP2d7wb5PKgNycKnrLHA==} or {@code com.example.app-1}),
     * correctly handling {@code -} characters inside Android's 24-character base64url suffix.
     */
    public static String parseAppDirPackageName(String dirName) {
        if (dirName == null || dirName.isEmpty() || dirName.startsWith("~~")) {
            return null;
        }
        String cand = null;
        if (dirName.endsWith("==")) {
            int modernDash = dirName.length() - 25;
            if (modernDash > 0 && dirName.charAt(modernDash) == '-') {
                cand = dirName.substring(0, modernDash);
            }
        }
        if (cand == null) {
            int dash = dirName.lastIndexOf('-');
            if (dash <= 0) {
                return null;
            }
            cand = dirName.substring(0, dash);
        }
        if (cand.startsWith("-") || cand.endsWith("-")) {
            return null;
        }
        return isSafePackageName(cand) ? cand : null;
    }

    /** Parses {@code config.conf} safely, falling back to defaults for missing or invalid entries. */
    public static Map<String, Boolean> parseConfigConf(String content) {
        Map<String, Boolean> result = new LinkedHashMap<>(CONFIG_DEFAULTS);
        if (content == null || content.isEmpty()) {
            return result;
        }
        String[] lines = content.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).trim();
            if (!CONFIG_DEFAULTS.containsKey(key)) {
                continue;
            }
            String val = line.substring(eq + 1).trim();
            if ("1".equals(val)) {
                result.put(key, Boolean.TRUE);
            } else if ("0".equals(val)) {
                result.put(key, Boolean.FALSE);
            }
        }
        return result;
    }

    /** Formats config flags deterministically as {@code KEY=0|1\n}. */
    public static String formatConfigConf(Map<String, Boolean> flags) {
        StringBuilder sb = new StringBuilder();
        for (String key : CONFIG_KEYS) {
            Boolean val = flags != null ? flags.get(key) : null;
            if (val == null) {
                val = CONFIG_DEFAULTS.get(key);
            }
            sb.append(key).append('=').append(Boolean.TRUE.equals(val) ? '1' : '0').append('\n');
        }
        return sb.toString();
    }

    private static String stripTrickySuffix(String entry) {
        if (entry.endsWith("!") || entry.endsWith("?")) {
            return entry.substring(0, entry.length() - 1);
        }
        return entry;
    }

    /**
     * Appends missing valid package entries to TrickyStore {@code target.txt} content
     * while preserving existing lines and {@code !}/{@code ?} suffixes.
     */
    public static MergeResult mergeTrickyTargets(String existingContent, Collection<String> desiredEntries) {
        String baseContent = existingContent == null ? "" : existingContent;
        Set<String> existingBases = new HashSet<>();
        if (!baseContent.isEmpty()) {
            for (String raw : baseContent.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                String base = stripTrickySuffix(line);
                if (isSafePackageName(base)) {
                    existingBases.add(base);
                }
            }
        }

        List<String> toAppend = new ArrayList<>();
        if (desiredEntries != null) {
            for (String raw : desiredEntries) {
                if (raw == null) {
                    continue;
                }
                String trimmed = raw.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String base = stripTrickySuffix(trimmed);
                if (!isSafePackageName(base) || existingBases.contains(base)) {
                    continue;
                }
                existingBases.add(base);
                toAppend.add(trimmed);
            }
        }

        if (toAppend.isEmpty()) {
            return new MergeResult(baseContent, 0);
        }
        StringBuilder sb = new StringBuilder(baseContent);
        if (!baseContent.isEmpty() && !baseContent.endsWith("\n")) {
            sb.append('\n');
        }
        for (String entry : toAppend) {
            sb.append(entry).append('\n');
        }
        return new MergeResult(sb.toString(), toAppend.size());
    }

    /** Scans {@code mountinfo} lines for global bind-mount / root-artifact anomalies. */
    public static List<String> findMountAnomalies(String mountinfo) {
        if (mountinfo == null || mountinfo.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> anomalies = new ArrayList<>();
        for (String raw : mountinfo.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (isAnomalousMountLine(line)) {
                anomalies.add(line);
            }
        }
        return Collections.unmodifiableList(anomalies);
    }

    private static boolean isAnomalousMountLine(String line) {
        if (line.contains("thermalhunter_compat_enforce")
                || line.contains("/sys/fs/selinux/enforce")
                || line.contains("/data/local/tmp")
                || line.contains("/local/tmp/")
                || line.contains("/data/adb")
                || line.contains("/adb/modules")
                || line.contains("/debug_ramdisk")) {
            return true;
        }
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.contains("magisk") || lower.contains("kernelsu") || lower.contains("apatch")) {
            return true;
        }
        int sep = lower.indexOf(" - ");
        if (sep >= 0) {
            for (String tok : lower.substring(sep + 3).trim().split("\\s+")) {
                if ("ksu".equals(tok) || "ksud".equals(tok)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Evaluates boot, verified-boot, build, and debug properties. */
    public static PropEval evaluateBootProps(Map<String, String> props) {
        List<String> bad = new ArrayList<>();
        List<String> warn = new ArrayList<>();
        if (props != null) {
            checkProp(props, "ro.boot.verifiedbootstate", "green", bad);
            checkProp(props, "ro.boot.flash.locked", "1", bad);
            checkProp(props, "ro.boot.vbmeta.device_state", "locked", bad);
            checkProp(props, "ro.boot.veritymode", "enforcing", bad);
            checkProp(props, "ro.build.tags", "release-keys", bad);

            checkProp(props, "ro.build.type", "user", warn);
            checkProp(props, "ro.debuggable", "0", warn);
            checkProp(props, "ro.secure", "1", warn);
            checkProp(props, "ro.boot.warranty_bit", "0", warn);
            checkProp(props, "ro.warranty_bit", "0", warn);
        }
        String level = !bad.isEmpty() ? "bad" : (!warn.isEmpty() ? "warn" : "ok");
        return new PropEval(level, bad, warn);
    }

    private static void checkProp(Map<String, String> props, String key, String expected, List<String> out) {
        String val = props.get(key);
        if (val != null && !val.isEmpty() && !expected.equals(val)) {
            out.add(key);
        }
    }

    /**
     * Returns true strictly when both {@code trickyPatch} (supporting {@code all=YYYY-MM-DD}
     * or {@code YYYY-MM-DD} lines) and {@code systemPatch} parse as valid {@code YYYY-MM-DD} dates
     * and {@code trickyDate < systemDate}.
     */
    public static boolean isSecurityPatchStale(String trickyPatch, String systemPatch) {
        LocalDate systemDate = parseIsoDate(systemPatch == null ? null : systemPatch.trim());
        if (systemDate == null) {
            return false;
        }
        LocalDate trickyDate = parseTrickySecurityPatch(trickyPatch);
        return trickyDate != null && trickyDate.compareTo(systemDate) < 0;
    }

    private static LocalDate parseTrickySecurityPatch(String trickyPatch) {
        if (trickyPatch == null || trickyPatch.isEmpty()) {
            return null;
        }
        LocalDate earliest = null;
        for (String raw : trickyPatch.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("all=")) {
                return parseIsoDate(line.substring(4).trim());
            }
            int eq = line.indexOf('=');
            String candidate = eq >= 0 ? line.substring(eq + 1).trim() : line;
            LocalDate parsed = parseIsoDate(candidate);
            if (parsed != null && (earliest == null || parsed.isBefore(earliest))) {
                earliest = parsed;
            }
        }
        return earliest;
    }

    /**
     * Parses X.509 {@code <Certificate>} PEM blocks inside TrickyStore {@code keybox.xml}
     * (never inspecting private key blocks) and returns the earliest expired UTC date
     * ({@code YYYY-MM-DD}) strictly before {@code nowEpochMillis}, or {@code null} if all valid.
     */
    public static String findExpiredKeyboxCertDate(String keyboxXml, long nowEpochMillis) {
        if (keyboxXml == null || keyboxXml.isEmpty()) {
            return null;
        }
        CertificateFactory cf;
        try {
            cf = CertificateFactory.getInstance("X.509");
        } catch (Throwable ignored) {
            return null;
        }
        Matcher m = PEM_CERT_PATTERN.matcher(keyboxXml);
        Date earliestExpired = null;
        while (m.find()) {
            String pem = m.group().replaceAll("(?m)^[ \\t]+", "");
            try {
                Certificate cert = cf.generateCertificate(
                        new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
                if (cert instanceof X509Certificate) {
                    Date notAfter = ((X509Certificate) cert).getNotAfter();
                    if (notAfter != null && notAfter.getTime() < nowEpochMillis) {
                        if (earliestExpired == null || notAfter.before(earliestExpired)) {
                            earliestExpired = notAfter;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (earliestExpired == null) {
            return null;
        }
        return earliestExpired.toInstant().atZone(ZoneOffset.UTC).toLocalDate().toString();
    }

    private static LocalDate parseIsoDate(String s) {
        if (s == null || !ISO_DATE_PATTERN.matcher(s).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Result of scanning /proc cmdlines for stacked/runaway TrickyStore / TEESimulator daemons. */
    public static final class TrickyProcEval {
        public final int serviceCount;
        public final int supervisorCount;
        public final int daemonCount;
        public final int teesimCount;
        public final int injectCount;
        public final int logcatCleanupCount;
        public final int total;
        public final boolean runaway;

        public TrickyProcEval(
                int serviceCount,
                int supervisorCount,
                int daemonCount,
                int teesimCount,
                int injectCount,
                int logcatCleanupCount) {
            this.serviceCount = serviceCount;
            this.supervisorCount = supervisorCount;
            this.daemonCount = daemonCount;
            this.teesimCount = teesimCount;
            this.injectCount = injectCount;
            this.logcatCleanupCount = logcatCleanupCount;
            this.total = serviceCount + supervisorCount + daemonCount + teesimCount + injectCount + logcatCleanupCount;
            // Normal single-boot AlwaysStrong keeps 2 background subshells of service.sh (watchdog + hourly).
            this.runaway = serviceCount > 2
                    || supervisorCount > 1
                    || daemonCount > 1
                    || teesimCount > 1
                    || injectCount > 1
                    || logcatCleanupCount > 1;
        }
    }

    /** Result of evaluating keystore2 mid-session crash and SuperKey LOCKED state. */
    public static final class KeystoreHealthEval {
        public final String level;
        public final String state;
        public final int crashCount;
        public final boolean shouldPersistUnlockedStamp;

        public KeystoreHealthEval(String level, String state, int crashCount, boolean shouldPersistUnlockedStamp) {
            this.level = level;
            this.state = state;
            this.crashCount = crashCount;
            this.shouldPersistUnlockedStamp = shouldPersistUnlockedStamp;
        }
    }

    private static final int KEYSTORE2_MIN_SDK = 31;
    private static final long KEYSTORE_RESTART_GRACE_TICKS = 3000L;

    /**
     * Classifies a /proc cmdline belonging to TrickyStore / AlwaysStrong / TEESimulator background daemons.
     * Returns one of {@code "service"}, {@code "supervisor"}, {@code "daemon"}, {@code "teesim"},
     * {@code "inject"}, {@code "logcat_cleanup"}, or {@code null} for unrelated/protected processes
     * (such as {@code zn-zygisk-companion64}, {@code aswatcher}, shell search commands, or ThermalHunter).
     */
    public static String classifyTrickyProc(String cmdline) {
        if (cmdline == null) {
            return null;
        }
        String trimmed = cmdline.trim();
        if (trimmed.isEmpty() || trimmed.contains("com.thermalhunter")) {
            return null;
        }
        String[] tokens = trimmed.split("\\s+");
        if (tokens.length == 0) {
            return null;
        }
        int idx = 0;
        String exe = basename(tokens[0]);
        if (("busybox".equals(exe) || "toybox".equals(exe)) && tokens.length > 1) {
            idx = 1;
            exe = basename(tokens[1]);
        }
        String target = tokens[idx];
        if (target.endsWith("/tricky_store/supervisor")
                || ("supervisor".equals(exe) && trimmed.contains("/tricky_store/"))) {
            return "supervisor";
        }
        if (target.endsWith("/tricky_store/inject")) {
            return "inject";
        }
        if ("TEESimulator".equals(exe)
                || (exe.startsWith("app_process")
                && (trimmed.contains("org.matrix.TEESimulator.App")
                || trimmed.contains("--nice-name=TEESimulator")))) {
            return "teesim";
        }
        String script = target;
        if (isShellExe(exe)) {
            script = nextShellScriptArg(tokens, idx);
            if (script == null) {
                return null;
            }
        }
        if (script.endsWith("/tricky_store/service.sh")) {
            return "service";
        }
        if (script.endsWith("/tricky_store/logcat_cleanup.sh")) {
            return "logcat_cleanup";
        }
        if (script.endsWith("/tricky_store/daemon")) {
            return "daemon";
        }
        return null;
    }

    private static boolean isShellExe(String exe) {
        return "sh".equals(exe) || "ash".equals(exe) || "dash".equals(exe)
                || "bash".equals(exe) || "mksh".equals(exe);
    }

    /** Returns the script path executed by a shell, or null for `-c` inline commands or missing arg. */
    private static String nextShellScriptArg(String[] tokens, int shellIdx) {
        for (int i = shellIdx + 1; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok.isEmpty()) continue;
            if ("--".equals(tok)) {
                return i + 1 < tokens.length ? tokens[i + 1] : null;
            }
            if (tok.startsWith("-")) {
                if (tok.indexOf('c') >= 0 || tok.indexOf('o') >= 0) {
                    return null;
                }
                continue;
            }
            return tok;
        }
        return null;
    }

    private static String basename(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** Counts TrickyStore / TEESimulator daemon processes and flags abnormal stacking. */
    public static TrickyProcEval evaluateTrickyProcs(Collection<String> cmdlines) {
        int service = 0, supervisor = 0, daemon = 0, teesim = 0, inject = 0, logcatCleanup = 0;
        if (cmdlines != null) {
            for (String cmd : cmdlines) {
                String kind = classifyTrickyProc(cmd);
                if (kind == null) continue;
                switch (kind) {
                    case "service":
                        service++;
                        break;
                    case "supervisor":
                        supervisor++;
                        break;
                    case "daemon":
                        daemon++;
                        break;
                    case "teesim":
                        teesim++;
                        break;
                    case "inject":
                        inject++;
                        break;
                    case "logcat_cleanup":
                        logcatCleanup++;
                        break;
                    default:
                        break;
                }
            }
        }
        return new TrickyProcEval(service, supervisor, daemon, teesim, inject, logcatCleanup);
    }

    /**
     * Extracts field 22 ({@code starttime} in clock ticks) from a Linux {@code /proc/<pid>/stat} line,
     * handling process comm names containing spaces or nested parentheses via {@code lastIndexOf(')')}.
     */
    public static long parseProcStatStartTicks(String statLine) {
        if (statLine == null || statLine.isEmpty()) {
            return -1L;
        }
        int rp = statLine.lastIndexOf(')');
        if (rp < 0 || rp + 2 >= statLine.length() || statLine.charAt(rp + 1) != ' ') {
            return -1L;
        }
        String[] fields = statLine.substring(rp + 2).trim().split("\\s+");
        if (fields.length <= 19) {
            return -1L;
        }
        try {
            long ticks = Long.parseLong(fields[19]);
            return ticks >= 0L ? ticks : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /**
     * Evaluates keystore2 mid-session crash and SuperKey LOCKED state for user 0 without side effects.
     * Supports both {@code brief} and {@code threadtime} logcat formats and uses a persisted
     * {@code <pid>:<startTicks>} stamp to prevent false alarms after logcat rotation.
     */
    public static KeystoreHealthEval evaluateKeystoreHealth(
            int sdkInt,
            int keystorePid,
            long keystoreStartTicks,
            long sysServerStartTicks,
            int crashCount,
            String keystoreLogcat,
            String unlockedStamp) {
        int safeCrashes = Math.max(0, crashCount);
        if (sdkInt < KEYSTORE2_MIN_SDK || keystorePid <= 0) {
            return new KeystoreHealthEval("ok", "na", safeCrashes, false);
        }
        String expectedStamp = keystoreStartTicks >= 0L ? (keystorePid + ":" + keystoreStartTicks) : null;
        boolean stampMatched = expectedStamp != null
                && unlockedStamp != null
                && expectedStamp.equals(unlockedStamp.trim());

        int lastLockedIdx = -1;
        int lastUnlockedIdx = -1;
        if (keystoreLogcat != null && !keystoreLogcat.isEmpty()) {
            String[] lines = keystoreLogcat.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (!lineMatchesLogcatPid(line, keystorePid)) {
                    continue;
                }
                if (isKeystoreLockedLine(line)) {
                    lastLockedIdx = i;
                } else if (isKeystoreUser0UnlockedLine(line)) {
                    lastUnlockedIdx = i;
                }
            }
        }

        if (lastLockedIdx >= 0 && lastLockedIdx > lastUnlockedIdx) {
            return new KeystoreHealthEval("bad", "locked", safeCrashes, false);
        }
        if (lastUnlockedIdx >= 0 && lastUnlockedIdx > lastLockedIdx) {
            return new KeystoreHealthEval("ok", "ok", safeCrashes, expectedStamp != null && !stampMatched);
        }
        boolean restartedAfterSystem = sysServerStartTicks > 0L
                && keystoreStartTicks > sysServerStartTicks + KEYSTORE_RESTART_GRACE_TICKS;
        if (restartedAfterSystem && !stampMatched) {
            return new KeystoreHealthEval("warn", "restarted", safeCrashes, false);
        }
        return new KeystoreHealthEval("ok", "ok", safeCrashes, false);
    }

    private static boolean lineMatchesLogcatPid(String line, int pid) {
        if (line == null || line.length() < 8) {
            return false;
        }
        String pidStr = Integer.toString(pid);
        // Threadtime format first: "01-02 13:55:25.364 29806 29806 I keystore2: ..."
        // Returning early prevents a different PID's message body containing "(<pid>):" from matching.
        if (line.length() > 24 && line.charAt(2) == '-' && line.charAt(5) == ' '
                && Character.isDigit(line.charAt(0)) && Character.isDigit(line.charAt(1))) {
            String[] parts = line.trim().split("\\s+", 6);
            return parts.length >= 5 && pidStr.equals(parts[2]);
        }
        // Brief / time format: "I/keystore2(29806): ..." or "01-02 13:55:25.364 I/keystore2(29806): ..."
        int colon = line.indexOf("):");
        if (colon > 2 && colon < 64) {
            int lp = line.lastIndexOf('(', colon);
            if (lp >= 0 && pidStr.equals(line.substring(lp + 1, colon).trim())) {
                return true;
            }
        }
        return false;
    }

    /** Returns true if a keystore2 log line carries a LOCKED error or user-0 LSKF unlock signal. */
    public static boolean isRelevantKeystoreLogLine(String line) {
        return line != null && (isKeystoreLockedLine(line) || isKeystoreUser0UnlockedLine(line));
    }

    private static boolean isKeystoreLockedLine(String line) {
        return line.contains("Error::Rc(r#LOCKED)")
                || line.contains("Required super decryption key is not in memory")
                || (line.contains("super_key.rs") && line.contains("Device is locked"));
    }

    private static boolean isKeystoreUser0UnlockedLine(String line) {
        return line.contains("unlock_user(user=0)")
                || (line.contains("on_device_unlocked")
                && line.contains("user_id=0")
                && line.contains("password.is_some()=true"))
                || (line.contains("on_lock_screen_event")
                && line.contains("UNLOCK")
                && line.contains("user_id=0")
                && line.contains("password.is_some()=true"));
    }
}
