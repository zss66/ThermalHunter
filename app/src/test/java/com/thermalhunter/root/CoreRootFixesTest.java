package com.thermalhunter.root;

import org.junit.Test;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CoreRootFixesTest {

    @Test
    public void ksuScriptHeuristicsDoNotFalsePositiveOnSelfOrBootWaitLoops() {
        String hideServiceScript = ""
                + "# ThermalHunter Hide companion module\n"
                + "DATA_DIR=/data/adb/thermalhunter_hide\n"
                + "SYS_TH_DIR=/data/system/thermalhunter\n"
                + "while :; do\n"
                + "  bc=$(getprop sys.boot_completed)\n"
                + "  [ \"$bc\" = \"1\" ] && break\n"
                + "  sleep 1\n"
                + "done\n";
        Set<String> tags = new LinkedHashSet<>();
        KsuModules.analyzeScriptTags("thermalhunter_hide", hideServiceScript, tags);
        assertTrue("thermalhunter_hide should have no suspicious tags, got: " + tags, tags.isEmpty());

        // Another third-party module with a bounded boot_completed loop and thermal comment
        Set<String> otherTags = new LinkedHashSet<>();
        KsuModules.analyzeScriptTags("tricky_store", ""
                + "# unrelated comment about thermal\n"
                + "while true; do\n"
                + "  [ \"$(getprop sys.boot_completed)\" = \"1\" ] && break\n"
                + "  sleep 2\n"
                + "done\n", otherTags);
        assertTrue("Bounded boot-wait loop & comments should not trigger tags, got: " + otherTags, otherTags.isEmpty());
    }

    @Test
    public void ksuScriptHeuristicsStillCatchRealThermalAndDaemonLoops() {
        Set<String> tags = new LinkedHashSet<>();
        KsuModules.analyzeScriptTags("bad_mod", ""
                + "stop thermal-engine\n"
                + "echo 0 > /sys/class/thermal/thermal_zone0/mode\n"
                + "while true; do\n"
                + "  echo 1 > /sys/power/wake_lock\n"
                + "  sleep 10\n"
                + "done\n", tags);
        assertTrue(tags.contains(T.k("ksu_tag_script_thermal")));
        assertTrue(tags.contains(T.k("ksu_tag_loop_script")));
        assertTrue(tags.contains(T.k("ksu_tag_wakelock")));
    }

    @Test
    public void profilerAttributesZygiskAndLsposedNativeLibraries() {
        assertEquals("ksu:hma_oss_zygisk",
                Profiler.nativeModuleOf("/data/adb/modules/hma_oss_zygisk/zygisk/arm64-v8a.so"));
        assertEquals(Profiler.FRAMEWORK,
                Profiler.nativeModuleOf("/data/adb/modules/zygisk_lsposed/zygisk/arm64-v8a.so"));
        assertNull(Profiler.nativeModuleOf("/data/adb/modules/foo/system/lib64/libbar.so"));
        assertNull(Profiler.nativeModuleOf("/system/lib64/libc.so"));
        assertNull(Profiler.nativeModuleOf("[kernel.kallsyms]"));
    }

    @Test
    public void appLimitsParsesQuotedAndUnquotedFirewallRules() {
        String output = ""
                + "-P OUTPUT ACCEPT\n"
                + "-A OUTPUT -m owner --uid-owner 10345 -m comment --comment \"ThermalHunter:com.foo.bar\" -j REJECT\n"
                + "-A OUTPUT -m owner --uid-owner 99910322 -m comment --comment ThermalHunter:com.tencent.mm -j REJECT\n"
                + "-A OUTPUT -j fw_OUTPUT\n";
        Map<String, Integer> parsed = AppLimits.parseFirewallRules(output);
        assertEquals(2, parsed.size());
        assertEquals(Integer.valueOf(10345), parsed.get("com.foo.bar:0"));
        assertEquals(Integer.valueOf(99910322), parsed.get("com.tencent.mm:999"));
        assertFalse(parsed.containsKey("fw_OUTPUT:0"));
    }
}
