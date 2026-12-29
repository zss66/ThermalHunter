package com.thermalhunter.root;

import com.thermalhunter.core.RootHidePolicy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    private static Set<String> jsonArrayToSet(JSONArray arr) {
        Set<String> out = new HashSet<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            out.add(arr.optString(i));
        }
        return out;
    }
}
