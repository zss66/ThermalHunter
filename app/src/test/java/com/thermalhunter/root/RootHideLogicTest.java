package com.thermalhunter.root;

import com.thermalhunter.core.RootHidePolicy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RootHideLogicTest {

    private static LspModules.Module module(String pkg, boolean enabled, String... scopePkgs) {
        LspModules.Module m = new LspModules.Module();
        m.pkg = pkg;
        m.enabled = enabled;
        for (String sp : scopePkgs) {
            LspModules.Scope s = new LspModules.Scope();
            s.pkg = sp;
            s.user = 0;
            m.scopes.add(s);
        }
        return m;
    }

    @Test
    public void findLeakedScopesFlagsTargetsInEnabledModulesAndIgnoresDisabled() {
        LspModules.Module enabledMod = module("com.example.hook", true, "com.android.bankabc", "com.example.ok");
        LspModules.Module disabledMod = module("com.example.disabled", false, "com.android.bankabc");
        Set<String> targets = new HashSet<>(Collections.singletonList("com.android.bankabc"));

        List<String> leaked = LspModules.findLeakedScopes(Arrays.asList(enabledMod, disabledMod), targets);
        assertEquals(Collections.singletonList("com.example.hook:com.android.bankabc"), leaked);
    }

    @Test
    public void findLeakedScopesAlwaysFlagsThirdPartyAppsInThermalHunterOwnScope() {
        LspModules.Module selfEnabled = module("com.thermalhunter", true,
                "system", "android", "com.thermalhunter",
                "com.citiccard.mobilebank", "com.sgcc.wsgw.cn");
        LspModules.Module selfDisabled = module("com.thermalhunter", false,
                "com.icbc");
        Set<String> targets = Collections.emptySet();

        List<String> leaked = LspModules.findLeakedScopes(Arrays.asList(selfEnabled, selfDisabled), targets);
        assertEquals(
                Arrays.asList(
                        "com.thermalhunter:com.citiccard.mobilebank",
                        "com.thermalhunter:com.sgcc.wsgw.cn",
                        "com.thermalhunter:com.icbc"
                ),
                leaked
        );
    }

    @Test
    public void findLeakedScopesNeverFlagsCoreOrSelfEvenIfInTargets() {
        LspModules.Module mod = module("com.example.hook", true,
                "system", "android", "com.thermalhunter", "com.android.bankabc");
        Set<String> targets = new HashSet<>(Arrays.asList(
                "system", "android", "com.thermalhunter", "com.android.bankabc"
        ));

        List<String> leaked = LspModules.findLeakedScopes(Collections.singletonList(mod), targets);
        assertEquals(Collections.singletonList("com.example.hook:com.android.bankabc"), leaked);
    }

    @Test
    public void findLeakedScopesDeduplicatesMultiUserEntries() {
        LspModules.Module mod = module("com.example.hook", true, "com.android.bankabc");
        LspModules.Scope user10 = new LspModules.Scope();
        user10.pkg = "com.android.bankabc";
        user10.user = 10;
        mod.scopes.add(user10);

        List<String> leaked = LspModules.findLeakedScopes(
                Collections.singletonList(mod),
                Collections.singleton("com.android.bankabc")
        );
        assertEquals(Collections.singletonList("com.example.hook:com.android.bankabc"), leaked);
    }

    @Test
    public void parseKsuFeaturesParsesKsud332Output() {
        String out = "Available Features:\n"
                + "[ENABLED (1)] kernel_umount (ID=1)\n"
                + "  Unmount modules for non-root apps\n"
                + "[DISABLED] selinux_hide (ID=4)\n"
                + "[UNSUPPORTED] future_feat (ID=99)\n"
                + "[ENABLED] su_compat\n";

        Map<String, Integer> features = RootHide.parseKsuFeatures(out);
        assertEquals(Integer.valueOf(1), features.get("kernel_umount"));
        assertEquals(Integer.valueOf(0), features.get("selinux_hide"));
        assertEquals(Integer.valueOf(1), features.get("su_compat"));
        assertFalse(features.containsKey("future_feat"));
        assertNull(features.get("nonexistent"));
    }

    @Test
    public void parseKsuFeaturesHandlesNullAndEmpty() {
        assertTrue(RootHide.parseKsuFeatures(null).isEmpty());
        assertTrue(RootHide.parseKsuFeatures("").isEmpty());
        assertTrue(RootHide.parseKsuFeatures("no features here\n").isEmpty());
    }

    @Test
    public void parseZnctlStatusParsesRealStatusOutput() {
        String out = "# Zygisk Next status\n"
                + "version:1.5.2-598-g1a2b3c4\n"
                + "enforce_denylist:0\n"
                + "memory_type:0\n"
                + "zygote_blacklist:com.example.a:com.example.b\n"
                + "malformed line\n";

        Map<String, String> status = RootHide.parseZnctlStatus(out);
        assertEquals("1.5.2-598-g1a2b3c4", status.get("version"));
        assertEquals("0", status.get("enforce_denylist"));
        assertEquals("0", status.get("memory_type"));
        assertEquals("com.example.a:com.example.b", status.get("zygote_blacklist"));
        assertEquals(4, status.size());
    }

    @Test
    public void parseZnctlStatusHandlesNullAndEmpty() {
        assertTrue(RootHide.parseZnctlStatus(null).isEmpty());
        assertTrue(RootHide.parseZnctlStatus("").isEmpty());
    }

    @Test
    public void buildDefaultConfigEnablesAppListHideWhenHmaInactive() {
        Set<String> sensitive = new LinkedHashSet<>(Arrays.asList(
                "me.weishu.kernelsu", "org.lsposed.manager", "android", "system", "bad;pkg"
        ));
        JSONObject cfg = RootHide.buildDefaultConfig(false, sensitive);

        assertEquals(1, cfg.optInt("version"));
        assertTrue(cfg.optBoolean("appListHide"));
        assertTrue(cfg.optBoolean("debugHide"));
        assertEquals(0, cfg.optJSONArray("targets").length());

        Set<String> hidden = jsonArrayToSet(cfg.optJSONArray("hiddenPkgs"));
        assertTrue(hidden.contains("com.thermalhunter"));
        assertTrue(hidden.contains("me.weishu.kernelsu"));
        assertTrue(hidden.contains("org.lsposed.manager"));
        assertFalse(hidden.contains("android"));
        assertFalse(hidden.contains("system"));
        assertFalse(hidden.contains("bad;pkg"));
    }

    @Test
    public void buildDefaultConfigDisablesAppListHideWhenHmaActive() {
        JSONObject cfg = RootHide.buildDefaultConfig(true, Collections.emptySet());

        assertFalse(cfg.optBoolean("appListHide"));
        assertTrue(cfg.optBoolean("debugHide"));
        Set<String> hidden = jsonArrayToSet(cfg.optJSONArray("hiddenPkgs"));
        assertEquals(Collections.singleton("com.thermalhunter"), hidden);
    }

    @Test
    public void buildTrickyDesiredEntriesPrioritizesGooglePayBangSuffixes() {
        Set<String> targets = new LinkedHashSet<>(Arrays.asList(
                "com.google.android.gms",
                "com.google.android.gsf",
                "com.android.vending",
                "com.icbc"
        ));
        Set<String> installed = new HashSet<>(Arrays.asList(
                "com.google.android.gms",
                "com.google.android.gsf",
                "com.android.vending",
                "com.icbc"
        ));

        List<String> desired = RootHide.buildTrickyDesiredEntries(targets, installed);
        RootHidePolicy.MergeResult merged = RootHidePolicy.mergeTrickyTargets("", desired);

        assertEquals(4, merged.added);
        assertEquals(
                "com.google.android.gms!\n"
                        + "com.google.android.gsf!\n"
                        + "com.android.vending!\n"
                        + "com.icbc\n",
                merged.content
        );
    }

    @Test
    public void shouldResetBuildTagsMatchesAnyNonEmptyNonReleaseValue() {
        assertTrue(RootHide.shouldResetBuildTags("dev-keys"));
        assertTrue(RootHide.shouldResetBuildTags("test-keys"));
        assertTrue(RootHide.shouldResetBuildTags("release-keys,test-keys"));
        assertFalse(RootHide.shouldResetBuildTags("release-keys"));
        assertFalse(RootHide.shouldResetBuildTags(""));
        assertFalse(RootHide.shouldResetBuildTags(null));
    }

    @Test
    public void buildBootPropsCheckOmitsNoOpFixWhenOnlyDebugPropsWarnAndDisabled() throws Exception {
        Map<String, String> debugWarnOnly = new LinkedHashMap<>();
        debugWarnOnly.put("ro.boot.verifiedbootstate", "green");
        debugWarnOnly.put("ro.boot.flash.locked", "1");
        debugWarnOnly.put("ro.boot.vbmeta.device_state", "locked");
        debugWarnOnly.put("ro.boot.veritymode", "enforcing");
        debugWarnOnly.put("ro.build.tags", "release-keys");
        debugWarnOnly.put("ro.build.type", "user");
        debugWarnOnly.put("ro.debuggable", "1");
        debugWarnOnly.put("ro.secure", "0");
        RootHidePolicy.PropEval eval = RootHidePolicy.evaluateBootProps(debugWarnOnly);

        JSONObject checkOff = RootHide.buildBootPropsCheck(eval, false);
        assertEquals("warn", checkOff.getString("level"));
        assertEquals("", checkOff.getString("fixAction"));
        assertEquals("", checkOff.getString("fixLabel"));

        JSONObject checkOn = RootHide.buildBootPropsCheck(eval, true);
        assertEquals("warn", checkOn.getString("level"));
        assertEquals("HIDE_FIX_PROPS_NOW", checkOn.getString("fixAction"));
        assertFalse(checkOn.getString("fixLabel").isEmpty());
    }

    @Test
    public void buildBootPropsCheckOffersFixForDevKeysAndNonDebugWarnProps() throws Exception {
        Map<String, String> devKeys = new LinkedHashMap<>();
        devKeys.put("ro.build.tags", "dev-keys");
        JSONObject devKeysCheck = RootHide.buildBootPropsCheck(
                RootHidePolicy.evaluateBootProps(devKeys), false);
        assertEquals("bad", devKeysCheck.getString("level"));
        assertEquals("HIDE_FIX_PROPS_NOW", devKeysCheck.getString("fixAction"));
        assertFalse(devKeysCheck.getString("fixLabel").isEmpty());

        Map<String, String> userdebugWarn = new LinkedHashMap<>();
        userdebugWarn.put("ro.build.type", "userdebug");
        userdebugWarn.put("ro.debuggable", "1");
        JSONObject userdebugCheck = RootHide.buildBootPropsCheck(
                RootHidePolicy.evaluateBootProps(userdebugWarn), false);
        assertEquals("warn", userdebugCheck.getString("level"));
        assertEquals("HIDE_FIX_PROPS_NOW", userdebugCheck.getString("fixAction"));
        assertFalse(userdebugCheck.getString("fixLabel").isEmpty());
    }

    @Test
    public void shouldWarnZnEnforceDenylistSkipsWarningWhenKsuKernelUmountActive() {
        Map<String, Integer> umountOn = Collections.singletonMap("kernel_umount", 1);
        Map<String, Integer> umountOff = Collections.singletonMap("kernel_umount", 0);
        Map<String, Integer> noKsu = Collections.emptyMap();

        assertFalse(RootHide.shouldWarnZnEnforceDenylist(umountOn, "0"));
        assertTrue(RootHide.shouldWarnZnEnforceDenylist(umountOff, "0"));
        assertTrue(RootHide.shouldWarnZnEnforceDenylist(noKsu, "0"));
        assertFalse(RootHide.shouldWarnZnEnforceDenylist(noKsu, "1"));
        assertFalse(RootHide.shouldWarnZnEnforceDenylist(noKsu, null));
    }

    private static KsuModules.Module ksuMod(String id, boolean disabled) {
        KsuModules.Module m = new KsuModules.Module();
        m.id = id;
        m.disabled = disabled;
        return m;
    }

    @Test
    public void isHmaActiveRequiresEnabledLspOrActiveKsuModuleAndIgnoresWorkSettingPro() {
        LspModules.Result lspAvailEmpty = new LspModules.Result();
        lspAvailEmpty.available = true;

        // WorkSettingPro (com.byyoung.setting) is not HMA
        assertFalse(RootHide.isHmaActive(
                Collections.singleton("com.byyoung.setting"),
                Collections.singletonList(ksuMod("WorkSettingPro", false)),
                lspAvailEmpty));

        // HMA installed but disabled in LSPosed -> NOT active
        LspModules.Result lspDisabledHma = new LspModules.Result();
        lspDisabledHma.available = true;
        lspDisabledHma.modules.add(module("org.frknkrc44.hma_oss", false, "system"));
        assertFalse(RootHide.isHmaActive(
                Collections.singleton("org.frknkrc44.hma_oss"),
                Collections.emptyList(),
                lspDisabledHma));

        // HMA installed AND enabled in LSPosed -> active
        LspModules.Result lspEnabledHma = new LspModules.Result();
        lspEnabledHma.available = true;
        lspEnabledHma.modules.add(module("org.frknkrc44.hma_oss", true, "system"));
        assertTrue(RootHide.isHmaActive(
                Collections.singleton("org.frknkrc44.hma_oss"),
                Collections.emptyList(),
                lspEnabledHma));

        // When LSPosed DB unavailable, installed HMA package falls back to active
        LspModules.Result lspUnavailable = new LspModules.Result();
        lspUnavailable.available = false;
        assertTrue(RootHide.isHmaActive(
                Collections.singleton("org.frknkrc44.hma_oss"),
                Collections.emptyList(),
                lspUnavailable));

        // Active KSU HMA module -> active; disabled -> inactive
        assertTrue(RootHide.isHmaActive(
                Collections.emptySet(),
                Collections.singletonList(ksuMod("hma_oss", false)),
                lspAvailEmpty));
        assertFalse(RootHide.isHmaActive(
                Collections.emptySet(),
                Collections.singletonList(ksuMod("hma_oss", true)),
                lspAvailEmpty));
    }

    @Test
    public void collectRecommendedTargetsFindsUnprotectedRaspAndFinancialApps() {
        Set<String> installed = new LinkedHashSet<>(Arrays.asList(
                "com.moreta.moretamobile",
                "com.dogpay.app",
                "com.icbc",
                "com.example.newrasp",
                "com.thermalhunter",
                "me.weishu.kernelsu",
                "com.example.game"
        ));
        Set<String> raspDetected = new LinkedHashSet<>(Arrays.asList(
                "com.moreta.moretamobile",
                "com.example.newrasp",
                "me.weishu.kernelsu"
        ));
        Set<String> hidden = new LinkedHashSet<>(Arrays.asList(
                "com.thermalhunter",
                "me.weishu.kernelsu"
        ));
        Set<String> currentTargets = Collections.singleton("com.icbc");

        Set<String> rec = RootHide.collectRecommendedTargets(installed, raspDetected, hidden, currentTargets);
        assertEquals(
                new LinkedHashSet<>(Arrays.asList(
                        "com.dogpay.app",
                        "com.example.newrasp",
                        "com.moreta.moretamobile"
                )),
                rec
        );
    }

    @Test
    public void scanRaspPackagesInDirDetectsTalsecSplitApkAndSkipsProtected() throws Exception {
        File tmpRoot = Files.createTempDirectory("th-rasp-scan-").toFile();
        try {
            File moretaDir = new File(tmpRoot, "~~rand1==/com.moreta.moretamobile-abc123==");
            assertTrue(moretaDir.mkdirs());
            createZip(new File(moretaDir, "split_config.arm64_v8a.apk"),
                    "lib/arm64-v8a/libreactnative.so", "lib/arm64-v8a/libts.so");

            File vnpayDir = new File(tmpRoot, "~~rand4==/vnpay.smartacccount-hBXbZPjJC73E9H0fIFU9vg==");
            assertTrue(vnpayDir.mkdirs());
            createZip(new File(vnpayDir, "split_config.arm64_v8a.apk"),
                    "lib/arm64-v8a/libdexprotector.so", "lib/arm64-v8a/libvns.so");

            File alreadyDir = new File(tmpRoot, "~~rand2==/com.already.bank-def456==");
            assertTrue(alreadyDir.mkdirs());
            createZip(new File(alreadyDir, "base.apk"), "lib/arm64-v8a/libbangcle_risk.so");

            File normalDir = new File(tmpRoot, "~~rand3==/com.normal.app-ghi789==");
            assertTrue(normalDir.mkdirs());
            createZip(new File(normalDir, "base.apk"), "lib/arm64-v8a/libfoo.so");

            File legacyDir = new File(tmpRoot, "com.legacy.wallet-1");
            assertTrue(legacyDir.mkdirs());
            File extractedLib = new File(legacyDir, "lib/arm64/libts.so");
            assertTrue(extractedLib.getParentFile().mkdirs());
            assertTrue(extractedLib.createNewFile());

            Set<String> found = RootHide.scanRaspPackagesInDir(
                    tmpRoot, Collections.singleton("com.already.bank"));
            assertTrue(found.contains("com.moreta.moretamobile"));
            assertTrue(found.contains("vnpay.smartacccount"));
            assertTrue(found.contains("com.legacy.wallet"));
            assertFalse(found.contains("com.already.bank"));
            assertFalse(found.contains("com.normal.app"));
        } finally {
            deleteRec(tmpRoot);
        }
    }

    @Test
    public void checkAppListExposureWarnsWithOneTapFixWhenRecommendedTargetsUnprotected() throws Exception {
        Set<String> targets = Collections.singleton("com.icbc");
        Set<String> hidden = Collections.singleton("com.thermalhunter");
        Set<String> sensitive = Collections.singleton("com.thermalhunter");
        Set<String> rec = Collections.singleton("com.moreta.moretamobile");

        JSONObject warn = RootHide.checkAppListExposure(
                36, false, true, true, targets, hidden, sensitive, rec);
        assertEquals("warn", warn.getString("level"));
        assertEquals("HIDE_ADD_RECOMMENDED_TARGETS", warn.getString("fixAction"));
        assertFalse(warn.getString("fixLabel").isEmpty());
        assertTrue(warn.getString("detail").contains("com.moreta.moretamobile"));

        JSONObject ok = RootHide.checkAppListExposure(
                36, false, true, true, targets, hidden, sensitive, Collections.emptySet());
        assertEquals("ok", ok.getString("level"));
        assertEquals("", ok.getString("fixAction"));
    }

    @Test
    public void buildTrickyRunawayCheckReturnsBadWithCleanActionAndNoReboot() throws Exception {
        RootHidePolicy.TrickyProcEval eval = new RootHidePolicy.TrickyProcEval(14, 54, 0, 9, 0, 2);
        JSONObject check = RootHide.buildTrickyRunawayCheck(eval);
        assertEquals("trickystore", check.getString("id"));
        assertEquals("bad", check.getString("level"));
        assertEquals("HIDE_FIX_TRICKY_CLEAN", check.getString("fixAction"));
        assertFalse(check.getString("fixLabel").isEmpty());
        assertFalse(check.getBoolean("needsSoftReboot"));
        assertTrue(check.getString("detail").contains("79"));
    }

    @Test
    public void buildKeystoreHealthCheckMapsLockedRestartedAndOkStates() throws Exception {
        JSONObject locked = RootHide.buildKeystoreHealthCheck(
                new RootHidePolicy.KeystoreHealthEval("bad", "locked", 3, false));
        assertEquals("keystore_health", locked.getString("id"));
        assertEquals("bad", locked.getString("level"));
        assertEquals("HIDE_FIX_KEYSTORE_RECOVER", locked.getString("fixAction"));
        assertFalse(locked.getString("fixLabel").isEmpty());
        assertFalse(locked.getBoolean("needsSoftReboot"));

        JSONObject restarted = RootHide.buildKeystoreHealthCheck(
                new RootHidePolicy.KeystoreHealthEval("warn", "restarted", 2, false));
        assertEquals("keystore_health", restarted.getString("id"));
        assertEquals("warn", restarted.getString("level"));
        assertEquals("HIDE_FIX_KEYSTORE_RECOVER", restarted.getString("fixAction"));
        assertFalse(restarted.getString("fixLabel").isEmpty());
        assertFalse(restarted.getBoolean("needsSoftReboot"));

        JSONObject okClean = RootHide.buildKeystoreHealthCheck(
                new RootHidePolicy.KeystoreHealthEval("ok", "ok", 0, false));
        assertEquals("ok", okClean.getString("level"));
        assertEquals("", okClean.getString("fixAction"));
        assertEquals("", okClean.getString("fixLabel"));

        JSONObject okRecovered = RootHide.buildKeystoreHealthCheck(
                new RootHidePolicy.KeystoreHealthEval("ok", "ok", 3, false));
        assertEquals("ok", okRecovered.getString("level"));
        assertEquals("", okRecovered.getString("fixAction"));

        JSONObject na = RootHide.buildKeystoreHealthCheck(
                new RootHidePolicy.KeystoreHealthEval("ok", "na", 0, false));
        assertEquals("ok", na.getString("level"));
        assertEquals("", na.getString("fixAction"));
    }

    private static void createZip(File out, String... entries) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            for (String e : entries) {
                zos.putNextEntry(new ZipEntry(e));
                zos.write(1);
                zos.closeEntry();
            }
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private static Set<String> jsonArrayToSet(JSONArray arr) {
        Set<String> out = new HashSet<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            out.add(arr.optString(i));
        }
        return out;
    }
}
