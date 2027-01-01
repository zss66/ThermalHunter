package com.thermalhunter.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RootHidePolicyTest {

    @Test
    public void constantsArePopulatedAndImmutable() {
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.thermalhunter"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("me.weishu.kernelsu"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.rifsxd.ksunext"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.sukisu.ultra"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.topjohnwu.magisk"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("me.bmax.apatch"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("org.lsposed.manager"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("io.github.lsposed.manager"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("moe.shizuku.privileged.api"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.termux"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("bin.mt.plus"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.reqable.android"));
        assertFalse(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.Reqable.android"));
        assertFalse(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("android"));
        assertFalse(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("system"));

        assertEquals(3, RootHidePolicy.HMA_PKGS.size());
        assertTrue(RootHidePolicy.HMA_PKGS.contains("com.tsng.hidemyapplist"));
        assertTrue(RootHidePolicy.HMA_PKGS.contains("org.frknkrc44.hma_oss"));
        assertTrue(RootHidePolicy.HMA_PKGS.contains("com.google.android.hmal"));
        assertFalse(RootHidePolicy.HMA_PKGS.contains("com.byyoung.setting"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.containsAll(RootHidePolicy.HMA_PKGS));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.byyoung.setting"));

        assertEquals(
                Arrays.asList(
                        "com.google.android.gms!",
                        "com.google.android.gsf!",
                        "com.android.vending!",
                        "com.google.android.apps.walletnfcrel"
                ),
                RootHidePolicy.GOOGLE_PAY_TRICKY_ENTRIES
        );

        assertEquals(
                Arrays.asList(
                        "PROP_SPOOF",
                        "SPOOF_DEBUG_PROPS",
                        "CLEAN_COMPAT_RESIDUE",
                        "SUSFS_AUTO",
                        "TRICKY_SYNC"
                ),
                RootHidePolicy.CONFIG_KEYS
        );
    }

    @Test(expected = UnsupportedOperationException.class)
    public void knownSensitivePkgsIsImmutable() {
        RootHidePolicy.KNOWN_SENSITIVE_PKGS.add("com.example.foo");
    }

    @Test(expected = UnsupportedOperationException.class)
    public void hmaPkgsIsImmutable() {
        RootHidePolicy.HMA_PKGS.add("com.example.foo");
    }

    @Test
    public void shouldFilterPackageRespectsGuardsAndTargets() {
        Set<Integer> targets = Collections.singleton(10465);
        Set<String> hidden = new HashSet<>(Arrays.asList("com.thermalhunter", "android", "system"));

        // Target querying hidden package -> filtered
        assertTrue(RootHidePolicy.shouldFilterPackage(true, 10465, targets, hidden, "com.thermalhunter", 10200));
        // Multi-user target querying hidden package -> filtered
        assertTrue(RootHidePolicy.shouldFilterPackage(true, 110465, targets, hidden, "com.thermalhunter", 10200));

        // Disabled -> never filter
        assertFalse(RootHidePolicy.shouldFilterPackage(false, 10465, targets, hidden, "com.thermalhunter", 10200));

        // System/root/shell callers (< 10000) -> never filter
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 0, targets, hidden, "com.thermalhunter", 10200));
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 1000, targets, hidden, "com.thermalhunter", 10200));
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 2000, targets, hidden, "com.thermalhunter", 10200));

        // Self-query (including multi-user 110465 querying appId 10465) -> never filter
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 10465, targets, hidden, "com.thermalhunter", 10465));
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 110465, targets, hidden, "com.thermalhunter", 10465));

        // Core packages "android" / "system" -> never filter even if placed in hiddenPkgs
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 10465, targets, hidden, "android", 1000));
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 10465, targets, hidden, "system", 1000));

        // Non-target caller -> never filter
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 10999, targets, hidden, "com.thermalhunter", 10200));

        // Non-hidden package -> never filter
        assertFalse(RootHidePolicy.shouldFilterPackage(true, 10465, targets, hidden, "com.example.bank", 10300));
    }

    @Test
    public void filterPackagesForUidStripsHiddenAndHandlesGuards() {
        Set<Integer> targets = Collections.singleton(10465);
        Set<String> hidden = new HashSet<>(Arrays.asList("com.thermalhunter", "org.lsposed.manager", "android"));

        String[] mixed = new String[]{"com.thermalhunter", "com.example.safe", "android"};
        assertArrayEquals(
                new String[]{"com.example.safe", "android"},
                RootHidePolicy.filterPackagesForUid(true, 10465, 10200, targets, hidden, mixed)
        );

        String[] allHidden = new String[]{"com.thermalhunter", "org.lsposed.manager"};
        assertNull(RootHidePolicy.filterPackagesForUid(true, 10465, 10200, targets, hidden, allHidden));

        // Self-UID bypass (multi-user)
        assertArrayEquals(
                allHidden,
                RootHidePolicy.filterPackagesForUid(true, 110465, 10465, targets, hidden, allHidden)
        );

        // System UID bypass
        assertArrayEquals(
                allHidden,
                RootHidePolicy.filterPackagesForUid(true, 1000, 10200, targets, hidden, allHidden)
        );

        // Disabled bypass
        assertArrayEquals(
                allHidden,
                RootHidePolicy.filterPackagesForUid(false, 10465, 10200, targets, hidden, allHidden)
        );
    }

    @Test
    public void filterNameForUidStripsExactAndColonSuffixForm() {
        Set<Integer> targets = Collections.singleton(10465);
        Set<String> hidden = new HashSet<>(Arrays.asList("com.thermalhunter", "android"));

        assertNull(RootHidePolicy.filterNameForUid(true, 10465, 10500, targets, hidden, "com.thermalhunter"));
        assertNull(RootHidePolicy.filterNameForUid(true, 10465, 10500, targets, hidden, "com.thermalhunter:10500"));
        assertEquals(
                "com.thermalhunter.other",
                RootHidePolicy.filterNameForUid(true, 10465, 10500, targets, hidden, "com.thermalhunter.other")
        );
        assertEquals("android", RootHidePolicy.filterNameForUid(true, 10465, 1000, targets, hidden, "android"));
        assertEquals(
                "com.thermalhunter:10465",
                RootHidePolicy.filterNameForUid(true, 110465, 10465, targets, hidden, "com.thermalhunter:10465")
        );
        assertEquals(
                "com.thermalhunter",
                RootHidePolicy.filterNameForUid(true, 1000, 10500, targets, hidden, "com.thermalhunter")
        );
        assertEquals(
                "com.thermalhunter",
                RootHidePolicy.filterNameForUid(false, 10465, 10500, targets, hidden, "com.thermalhunter")
        );
    }

    @Test
    public void spoofSettingValueCoversGlobalAndSecureKeys() {
        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "global", "adb_enabled"));
        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "global", "adb_wifi_enabled"));
        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "global", "development_settings_enabled"));
        assertEquals("-1", RootHidePolicy.spoofSettingValue(true, "global", "adb_port"));

        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "secure", "development_settings_enabled"));
        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "secure", "adb_enabled"));
        assertEquals("0", RootHidePolicy.spoofSettingValue(true, "secure", "mock_location"));

        assertNull(RootHidePolicy.spoofSettingValue(true, "global", "airplane_mode_on"));
        assertNull(RootHidePolicy.spoofSettingValue(true, "system", "adb_enabled"));
        assertNull(RootHidePolicy.spoofSettingValue(false, "global", "adb_enabled"));
        assertNull(RootHidePolicy.spoofSettingValue(true, null, "adb_enabled"));
        assertNull(RootHidePolicy.spoofSettingValue(true, "global", null));
    }

    @Test
    public void isVpnInterfaceNameMatchesVpnPrefixesOnly() {
        assertTrue(RootHidePolicy.isVpnInterfaceName("tun0"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("utun1"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("wg0"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("ppp0"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("tailscale0"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("ClashMeta"));
        assertTrue(RootHidePolicy.isVpnInterfaceName("sing-tun"));

        assertFalse(RootHidePolicy.isVpnInterfaceName("wlan0"));
        assertFalse(RootHidePolicy.isVpnInterfaceName("rmnet_data0"));
        assertFalse(RootHidePolicy.isVpnInterfaceName("lo"));
        assertFalse(RootHidePolicy.isVpnInterfaceName(null));
        assertFalse(RootHidePolicy.isVpnInterfaceName(""));
    }

    @Test
    public void isSafePackageNameValidatesStrictCharacters() {
        assertTrue(RootHidePolicy.isSafePackageName("com.thermalhunter"));
        assertTrue(RootHidePolicy.isSafePackageName("cn.gov.pbc.dcep"));
        assertTrue(RootHidePolicy.isSafePackageName("com.example_1.app-2"));

        assertFalse(RootHidePolicy.isSafePackageName(null));
        assertFalse(RootHidePolicy.isSafePackageName(""));
        assertFalse(RootHidePolicy.isSafePackageName("nodot"));
        assertFalse(RootHidePolicy.isSafePackageName(".leading.dot"));
        assertFalse(RootHidePolicy.isSafePackageName("trailing.dot."));
        assertFalse(RootHidePolicy.isSafePackageName("com..double"));
        assertFalse(RootHidePolicy.isSafePackageName("bad;rm -rf /"));
        assertFalse(RootHidePolicy.isSafePackageName("$(id).pkg"));
        assertFalse(RootHidePolicy.isSafePackageName("com.android.vending!"));
    }

    @Test
    public void parseAndFormatConfigConfRejectMetacharactersAndRoundTrip() {
        String raw = "# comment\n"
                + "PROP_SPOOF=$(id)\n"
                + "SPOOF_DEBUG_PROPS=1\n"
                + "CLEAN_COMPAT_RESIDUE=0\n"
                + "UNKNOWN_KEY=1\n"
                + "SUSFS_AUTO=1; rm -rf /\n"
                + "TRICKY_SYNC=1\n";

        Map<String, Boolean> parsed = RootHidePolicy.parseConfigConf(raw);
        assertEquals(Boolean.TRUE, parsed.get("PROP_SPOOF")); // default preserved on invalid value
        assertEquals(Boolean.TRUE, parsed.get("SPOOF_DEBUG_PROPS"));
        assertEquals(Boolean.FALSE, parsed.get("CLEAN_COMPAT_RESIDUE"));
        assertEquals(Boolean.TRUE, parsed.get("SUSFS_AUTO")); // default preserved on metacharacter
        assertEquals(Boolean.TRUE, parsed.get("TRICKY_SYNC"));
        assertFalse(parsed.containsKey("UNKNOWN_KEY"));

        String formatted = RootHidePolicy.formatConfigConf(parsed);
        assertEquals(
                "PROP_SPOOF=1\n"
                        + "SPOOF_DEBUG_PROPS=1\n"
                        + "CLEAN_COMPAT_RESIDUE=0\n"
                        + "SUSFS_AUTO=1\n"
                        + "TRICKY_SYNC=1\n",
                formatted
        );
        assertEquals(parsed, RootHidePolicy.parseConfigConf(formatted));
    }

    @Test
    public void mergeTrickyTargetsPreservesSuffixesAndRejectsUnsafeTokens() {
        String existing = "com.android.vending!\ncom.google.android.gms!\n";
        List<String> desired = Arrays.asList(
                "com.android.vending",
                "com.android.vending!",
                "com.google.android.gms",
                "bad;rm -rf /",
                "$(id)",
                "# comment",
                "   ",
                "com.icbc",
                "com.icbc",
                "com.google.android.gsf!"
        );

        RootHidePolicy.MergeResult res = RootHidePolicy.mergeTrickyTargets(existing, desired);
        assertEquals(2, res.added);
        assertEquals(
                "com.android.vending!\n"
                        + "com.google.android.gms!\n"
                        + "com.icbc\n"
                        + "com.google.android.gsf!\n",
                res.content
        );
    }

    @Test
    public void findMountAnomaliesFlagsSuspiciousAndIgnoresNormalMounts() {
        String mountinfo = "12 1 0:5 / /dev rw,nosuid - tmpfs tmpfs rw\n"
                + "13 1 0:12 / /mnt rw,nosuid - tmpfs tmpfs rw\n"
                + "14 1 253:0 / /apex/com.android.adbd ro - ext4 /dev/block/dm-0 ro\n"
                + "15 1 0:18 / /sys/fs/selinux rw,relatime - selinuxfs selinuxfs rw\n"
                + "99 15 253:10 /local/tmp/thermalhunter_compat_enforce /sys/fs/selinux/enforce rw - f2fs /dev/block/dm-1 rw\n"
                + "100 1 253:10 /adb/modules/foo /data/adb/modules/foo rw - f2fs /dev/block/dm-1 rw\n";

        List<String> anomalies = RootHidePolicy.findMountAnomalies(mountinfo);
        assertEquals(2, anomalies.size());
        assertTrue(anomalies.get(0).contains("/sys/fs/selinux/enforce"));
        assertTrue(anomalies.get(1).contains("/data/adb/"));
    }

    @Test
    public void evaluateBootPropsClassifiesOkWarnAndBad() {
        Map<String, String> okProps = new HashMap<>();
        okProps.put("ro.boot.verifiedbootstate", "green");
        okProps.put("ro.boot.flash.locked", "1");
        okProps.put("ro.boot.vbmeta.device_state", "locked");
        okProps.put("ro.boot.veritymode", "enforcing");
        okProps.put("ro.build.tags", "release-keys");
        okProps.put("ro.debuggable", "0");
        okProps.put("ro.secure", "1");

        RootHidePolicy.PropEval ok = RootHidePolicy.evaluateBootProps(okProps);
        assertEquals("ok", ok.level);
        assertTrue(ok.badProps.isEmpty());
        assertTrue(ok.warnProps.isEmpty());

        Map<String, String> warnProps = new HashMap<>(okProps);
        warnProps.put("ro.debuggable", "1");
        RootHidePolicy.PropEval warn = RootHidePolicy.evaluateBootProps(warnProps);
        assertEquals("warn", warn.level);
        assertTrue(warn.badProps.isEmpty());
        assertTrue(warn.warnProps.contains("ro.debuggable"));

        Map<String, String> badProps = new HashMap<>(okProps);
        badProps.put("ro.boot.verifiedbootstate", "orange");
        badProps.put("ro.boot.flash.locked", "0");
        badProps.put("ro.boot.vbmeta.device_state", "unlocked");
        badProps.put("ro.build.tags", "test-keys");
        RootHidePolicy.PropEval bad = RootHidePolicy.evaluateBootProps(badProps);
        assertEquals("bad", bad.level);
        assertTrue(bad.badProps.contains("ro.boot.verifiedbootstate"));
        assertTrue(bad.badProps.contains("ro.boot.flash.locked"));
        assertTrue(bad.badProps.contains("ro.boot.vbmeta.device_state"));
        assertTrue(bad.badProps.contains("ro.build.tags"));
    }

    @Test
    public void isSecurityPatchStaleComparesDatesSafely() {
        assertTrue(RootHidePolicy.isSecurityPatchStale("all=2026-06-05", "2026-10-01"));
        assertTrue(RootHidePolicy.isSecurityPatchStale("2026-06-05", "2026-10-01"));
        assertTrue(RootHidePolicy.isSecurityPatchStale("system=2026-06-05\nboot=2026-06-05", "2026-10-01"));

        assertFalse(RootHidePolicy.isSecurityPatchStale("all=2026-10-01", "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale("all=2026-11-01", "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale("", "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale(null, "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale("all=not-a-date", "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale("all=2026-02-30", "2026-10-01"));
        assertFalse(RootHidePolicy.isSecurityPatchStale("all=2026-06-05", ""));
    }

    @Test
    public void knownSensitivePkgsIncludesObservedRootAndProxyTools() {
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.github.metacubex.clash.meta"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.rootmyvivo"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("io.github.vvb2060.ims.mod"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.chunqiunativecheck"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.envdetector"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.nb4a.throne"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.fyl.tiquan.custom"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.github.nrfr"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.lerist.fakelocation"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.rosan.installer.x"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("app.morphe.manager"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("dev.idroid.panel"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("li.songe.gkd"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("roro.stellar.manager"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.naiwa.elevate"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.android.adbkeyboard"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.devi766.diodos.meta"));
        assertTrue(RootHidePolicy.KNOWN_SENSITIVE_PKGS.contains("com.rezvorck.tiktokplugin"));
    }

    @Test
    public void knownProtectedPkgsIncludesMoretaPayAndFinancialApps() {
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.moreta.moretamobile"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("vnpay.smartacccount"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.dogpay.app"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("money.infini.infiniapp"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.eg.android.AlipayGphone"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.unionpay"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("cn.gov.pbc.dcep"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.google.android.apps.walletnfcrel"));
        assertTrue(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.paypal.android.p2pmobile"));
        assertFalse(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("android"));
        assertFalse(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("system"));
        assertFalse(RootHidePolicy.KNOWN_PROTECTED_PKGS.contains("com.thermalhunter"));
    }

    @Test(expected = UnsupportedOperationException.class)
    public void knownProtectedPkgsIsImmutable() {
        RootHidePolicy.KNOWN_PROTECTED_PKGS.add("com.example.bank");
    }

    @Test
    public void isRaspLibNameMatchesDedicatedRaspSdksOnly() {
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libts.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/armeabi-v7a/libts.so"));
        assertTrue(RootHidePolicy.isRaspLibName("libts.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libfreerasp.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libbangcle_risk.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libbangcle_risk00.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libpromonshield.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libvkey.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libdexprotector.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libvns.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libsecx.so"));
        assertTrue(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libsandboxMonitor.so"));

        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libts_multiplatform.so"));
        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libtsmsc.so"));
        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libDexHelper.so"));
        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libjiagu.so"));
        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libtersafe.so"));
        assertFalse(RootHidePolicy.isRaspLibName("lib/arm64-v8a/libreactnative.so"));
        assertFalse(RootHidePolicy.isRaspLibName(""));
        assertFalse(RootHidePolicy.isRaspLibName(null));
    }

    @Test
    public void parseAppDirPackageNameExtractsPackageFromAndroidAppDirs() {
        assertEquals("com.moreta.moretamobile",
                RootHidePolicy.parseAppDirPackageName("com.moreta.moretamobile-kNXP2d7wb5PKgNycKnrLHA=="));
        assertEquals("com.byyoung.setting",
                RootHidePolicy.parseAppDirPackageName("com.byyoung.setting-i2a9IHl-d9ZJWKHm37gjpA=="));
        assertEquals("com.dogpay.app",
                RootHidePolicy.parseAppDirPackageName("com.dogpay.app-vNQlX3eEI5GmaYbA9bu8-w=="));
        assertEquals("com.example.app",
                RootHidePolicy.parseAppDirPackageName("com.example.app-1"));
        assertEquals("com.example.my-app",
                RootHidePolicy.parseAppDirPackageName("com.example.my-app-kNXP2d7wb5PKgNycKnrLHA=="));
        assertNull(RootHidePolicy.parseAppDirPackageName("~~ALViQvpkTD0o-EOX5ZFXeg=="));
        assertNull(RootHidePolicy.parseAppDirPackageName("nodot-kNXP2d=="));
        assertNull(RootHidePolicy.parseAppDirPackageName(""));
        assertNull(RootHidePolicy.parseAppDirPackageName(null));
    }

    @Test
    public void resolveExclusiveHiddenAppIdsExcludesSharedNonHiddenAndSystemUids() {
        String packagesList = ""
                + "android 1000 0 /data/system platform\n"
                + "com.thermalhunter 10510 0 /data/user/0/com.thermalhunter default\n"
                + "me.weishu.kernelsu 110538 0 /data/user/1/me.weishu.kernelsu default\n"
                + "com.shared.hidden 10600 0 /data/user/0/com.shared.hidden default\n"
                + "com.shared.normal 10600 0 /data/user/0/com.shared.normal default\n"
                + "com.pair.a 10601 0 /data/user/0/com.pair.a default\n"
                + "com.pair.b 10601 0 /data/user/0/com.pair.b default\n"
                + "com.zhongan.ibank 10465 0 /data/user/0/com.zhongan.ibank default\n";

        Set<String> hidden = new HashSet<>(Arrays.asList(
                "android",
                "com.thermalhunter",
                "me.weishu.kernelsu",
                "com.shared.hidden",
                "com.pair.a",
                "com.pair.b"
        ));

        Set<Integer> appIds = RootHidePolicy.resolveExclusiveHiddenAppIds(hidden, packagesList);
        assertTrue(appIds.contains(10510));
        assertTrue(appIds.contains(10538));
        assertTrue(appIds.contains(10601));
        assertFalse(appIds.contains(1000));
        assertFalse(appIds.contains(10600));
        assertFalse(appIds.contains(10465));
    }

    @Test
    public void shouldFilterAppIdRespectsGuardsAndMultiUser() {
        Set<Integer> targets = Collections.singleton(10465);
        Set<Integer> hiddenAppIds = new HashSet<>(Arrays.asList(10538, 1000));

        assertTrue(RootHidePolicy.shouldFilterAppId(true, 10465, targets, hiddenAppIds, 10538));
        assertTrue(RootHidePolicy.shouldFilterAppId(true, 110465, targets, hiddenAppIds, 10538));
        assertTrue(RootHidePolicy.shouldFilterAppId(true, 10465, targets, hiddenAppIds, 110538));

        // Disabled -> never filter
        assertFalse(RootHidePolicy.shouldFilterAppId(false, 10465, targets, hiddenAppIds, 10538));
        // System caller or system target -> never filter
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 1000, targets, hiddenAppIds, 10538));
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 10465, targets, hiddenAppIds, 1000));
        // Self-query -> never filter even if caller's appId were in hiddenAppIds
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 10465, targets, Collections.singleton(10465), 10465));
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 110465, targets, Collections.singleton(10465), 10465));
        // Non-target caller / non-hidden target -> never filter
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 10999, targets, hiddenAppIds, 10538));
        assertFalse(RootHidePolicy.shouldFilterAppId(true, 10465, targets, hiddenAppIds, 10777));
    }

    @Test
    public void findExpiredKeyboxCertDateDetectsExpiredAndValidCerts() {
        // Test self-signed public cert with notAfter = 2027-01-28T07:02:16Z
        String keyboxXml = "<AndroidAttestation><Keybox><Key algorithm=\"ecdsa\"><CertificateChain>"
                + "<Certificate format=\"pem\">\n"
                + "-----BEGIN CERTIFICATE-----\n"
                + "MIIBhzCCAS2gAwIBAgIUC9f6VwZ2R2934PbFFN/pGYDpvpswCgYIKoZIzj0EAwIw\n"
                + "GTEXMBUGA1UEAwwOVGVzdEtleWJveENlcnQwHhcNMjYxMjI5MDcwMjE2WhcNMjcw\n"
                + "MTI4MDcwMjE2WjAZMRcwFQYDVQQDDA5UZXN0S2V5Ym94Q2VydDBZMBMGByqGSM49\n"
                + "AgEGCCqGSM49AwEHA0IABJrQZ7pLabhS6Avyb53Cr8AfAx7AJvsyKAetZg965psg\n"
                + "XDUJtbDCGNgNAlFVSIqKzTFBQrK99floohAZzZ9KbcmjUzBRMB0GA1UdDgQWBBTI\n"
                + "QpvBOYRVjJTDUh0M9Y3ourv1cTAfBgNVHSMEGDAWgBTIQpvBOYRVjJTDUh0M9Y3o\n"
                + "urv1cTAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIQC8Xxf2NAXh\n"
                + "DJT8w5J6VPTzzzgWa/r0VmUJ0VJ5GfOavgIgIyLVLPZyOmOa9pI2UH7IouMtgd4t\n"
                + "BEyr3ofk8OnWgaE=\n"
                + "-----END CERTIFICATE-----\n"
                + "</Certificate></CertificateChain></Key></Keybox></AndroidAttestation>";

        // 2027-01-01T00:00:00Z -> still valid
        long beforeExpiry = java.time.Instant.parse("2027-01-01T00:00:00Z").toEpochMilli();
        assertNull(RootHidePolicy.findExpiredKeyboxCertDate(keyboxXml, beforeExpiry));

        // 2027-02-01T00:00:00Z -> expired on 2027-01-28
        long afterExpiry = java.time.Instant.parse("2027-02-01T00:00:00Z").toEpochMilli();
        assertEquals("2027-01-28", RootHidePolicy.findExpiredKeyboxCertDate(keyboxXml, afterExpiry));

        // Null / empty / invalid XML -> null (fail-open)
        assertNull(RootHidePolicy.findExpiredKeyboxCertDate(null, afterExpiry));
        assertNull(RootHidePolicy.findExpiredKeyboxCertDate("", afterExpiry));
        assertNull(RootHidePolicy.findExpiredKeyboxCertDate("<Keybox>bad</Keybox>", afterExpiry));
    }

    @Test
    public void extractComponentPackageNameParsesAccessibilityIds() {
        assertEquals(
                "li.songe.gkd",
                RootHidePolicy.extractComponentPackageName(
                        "li.songe.gkd/com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged")
        );
        assertEquals("com.example.tool", RootHidePolicy.extractComponentPackageName("com.example.tool/.MyService"));
        assertNull(RootHidePolicy.extractComponentPackageName("no_slash_here"));
        assertNull(RootHidePolicy.extractComponentPackageName("/.LeadingSlash"));
        assertNull(RootHidePolicy.extractComponentPackageName(""));
        assertNull(RootHidePolicy.extractComponentPackageName(null));
    }

    @Test
    public void filterEnabledAccessibilityServicesStripsHiddenPackagesOnlyForTargets() {
        Set<Integer> targets = Collections.singleton(10577);
        Set<String> hidden = new HashSet<>(Arrays.asList("li.songe.gkd", "com.thermalhunter", "android"));
        String gkdOnly = "li.songe.gkd/com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged";
        String mixed = "com.google.android.marvin.talkback/.TalkBackService:" + gkdOnly + ":android/.SysSvc";

        // Target caller (including multi-user) -> strips GKD
        assertEquals("", RootHidePolicy.filterEnabledAccessibilityServices(true, 10577, targets, hidden, gkdOnly));
        assertEquals("", RootHidePolicy.filterEnabledAccessibilityServices(true, 110577, targets, hidden, gkdOnly));
        assertEquals(
                "com.google.android.marvin.talkback/.TalkBackService:android/.SysSvc",
                RootHidePolicy.filterEnabledAccessibilityServices(true, 10577, targets, hidden, mixed)
        );

        // Non-target, system caller, or disabled -> untouched
        assertEquals(gkdOnly, RootHidePolicy.filterEnabledAccessibilityServices(true, 10999, targets, hidden, gkdOnly));
        assertEquals(gkdOnly, RootHidePolicy.filterEnabledAccessibilityServices(true, 1000, targets, hidden, gkdOnly));
        assertEquals(gkdOnly, RootHidePolicy.filterEnabledAccessibilityServices(false, 10577, targets, hidden, gkdOnly));

        // Clean list with no hidden packages -> untouched
        String talkbackOnly = "com.google.android.marvin.talkback/.TalkBackService";
        assertEquals(talkbackOnly, RootHidePolicy.filterEnabledAccessibilityServices(true, 10577, targets, hidden, talkbackOnly));
    }

    @Test
    public void shouldSpoofAccessibilityDisabledOnlyWhenAllEnabledServicesAreHidden() {
        Set<Integer> targets = Collections.singleton(10577);
        Set<String> hidden = Collections.singleton("li.songe.gkd");
        String gkdOnly = "li.songe.gkd/com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged";
        String mixed = "com.google.android.marvin.talkback/.TalkBackService:" + gkdOnly;

        assertTrue(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 10577, targets, hidden, gkdOnly));
        assertTrue(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 110577, targets, hidden, gkdOnly));

        // TalkBack still enabled -> do NOT spoof disabled
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 10577, targets, hidden, mixed));
        // Empty / null / guards -> false
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 10577, targets, hidden, ""));
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 10577, targets, hidden, null));
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(false, 10577, targets, hidden, gkdOnly));
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 1000, targets, hidden, gkdOnly));
        assertFalse(RootHidePolicy.shouldSpoofAccessibilityDisabled(true, 10999, targets, hidden, gkdOnly));
    }

    @Test
    public void shouldHideAccessibilityServiceMatchesByPackageOrId() {
        Set<Integer> targets = Collections.singleton(10577);
        Set<String> hidden = new HashSet<>(Arrays.asList("li.songe.gkd", "android"));

        assertTrue(RootHidePolicy.shouldHideAccessibilityService(
                true, 10577, targets, hidden, "li.songe.gkd", null));
        assertTrue(RootHidePolicy.shouldHideAccessibilityService(
                true, 10577, targets, hidden, null, "li.songe.gkd/.SelectToSpeakServicePrivileged"));
        assertFalse(RootHidePolicy.shouldHideAccessibilityService(
                true, 10577, targets, hidden, "com.google.android.marvin.talkback", "com.google.android.marvin.talkback/.TalkBack"));
        assertFalse(RootHidePolicy.shouldHideAccessibilityService(
                true, 10577, targets, hidden, "android", "android/.Sys"));
        assertFalse(RootHidePolicy.shouldHideAccessibilityService(
                true, 1000, targets, hidden, "li.songe.gkd", "li.songe.gkd/.Svc"));
        assertFalse(RootHidePolicy.shouldHideAccessibilityService(
                true, 10999, targets, hidden, "li.songe.gkd", "li.songe.gkd/.Svc"));
        assertFalse(RootHidePolicy.shouldHideAccessibilityService(
                false, 10577, targets, hidden, "li.songe.gkd", "li.songe.gkd/.Svc"));
    }
}
