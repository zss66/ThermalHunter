package com.thermalhunter.xposed;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class XposedBackendTest {

    abstract static class BaseSample {
        private int secretInt = 42;
        private boolean secretBool = true;
        private String secretStr = "hello";
        String lastProxy = "init";

        void setHttpProxy(String proxy) {
            lastProxy = proxy;
        }

        int add(int a, int b) {
            return a + b;
        }

        String describe(String a, String b, String c) {
            return a + ":" + b + ":" + c;
        }

        abstract void abstractOnly();
    }

    static class SubSample extends BaseSample {
        @Override
        void abstractOnly() {}

        void overloaded(int x) {}

        void overloaded(String s) {}
    }

    @Test
    public void reflectionHelpersHandleNullBoxedAndSuperclassMembers() {
        SubSample sample = new SubSample();
        assertEquals(42, XposedBackend.getIntField(sample, "secretInt"));
        assertTrue(XposedBackend.getBooleanField(sample, "secretBool"));
        assertEquals("hello", XposedBackend.getObjectField(sample, "secretStr"));

        assertEquals(7, XposedBackend.callMethod(sample, "add", 3, 4));
        XposedBackend.callMethod(sample, "setHttpProxy", new Object[]{null});
        assertNull(sample.lastProxy);

        assertEquals("a:null:c", XposedBackend.callMethod(sample, "describe", "a", null, "c"));
    }

    @Test
    public void reflectionLookupCachesFieldsAndMethodsAcrossCalls() {
        Field f1 = XposedBackend.findField(SubSample.class, "secretInt");
        Field f2 = XposedBackend.findField(SubSample.class, "secretInt");
        assertSame("Field lookup must be cached to avoid repeated reflection in system_server", f1, f2);

        Method m1 = XposedBackend.resolveMethod(SubSample.class, "add", new Object[]{1, 2});
        Method m2 = XposedBackend.resolveMethod(SubSample.class, "add", new Object[]{3, 4});
        assertSame("Method lookup must be cached to avoid repeated getDeclaredMethods() scans", m1, m2);

        Method z1 = XposedBackend.resolveMethod(SubSample.class, "abstractOnly", new Object[0]);
        Method z2 = XposedBackend.resolveMethod(SubSample.class, "abstractOnly", new Object[0]);
        assertSame("Zero-arg method lookup must be cached", z1, z2);
    }

    static final class CountingPackageSetting {
        int pkgLookups;
        int appIdLookups;
        final String pkg;
        final int appId;

        CountingPackageSetting(String pkg, int appId) {
            this.pkg = pkg;
            this.appId = appId;
        }

        public String getPackageName() {
            pkgLookups++;
            return pkg;
        }

        public int getAppId() {
            appIdLookups++;
            return appId;
        }
    }

    @Test
    public void appListFilterShortCircuitsNonTargetCallersWithoutReflection() {
        Set<Integer> targets = new HashSet<>(Collections.singletonList(10323));
        Set<String> hidden = new HashSet<>(Collections.singletonList("me.weishu.kernelsu"));
        HookCore.RootHideState state = new HookCore.RootHideState(
                true, false, targets, hidden, Collections.singleton(10400));

        // System caller (uid 1000) and non-target app (uid 10999) must NEVER trigger reflection on targetSetting
        CountingPackageSetting sysTarget = new CountingPackageSetting("me.weishu.kernelsu", 10400);
        XposedBackend.Call sysCall = new XposedBackend.Call(null, new Object[]{sysTarget, 1000});
        HookCore.applyComputerEngineFilter(sysCall, state);
        assertFalse(sysCall.resultOverridden);
        assertEquals("System uid must short-circuit before reflecting targetSetting", 0, sysTarget.pkgLookups);
        assertEquals(0, sysTarget.appIdLookups);

        CountingPackageSetting otherTarget = new CountingPackageSetting("me.weishu.kernelsu", 10400);
        XposedBackend.Call otherCall = new XposedBackend.Call(null, new Object[]{otherTarget, 10999});
        HookCore.applyComputerEngineFilter(otherCall, state);
        assertFalse(otherCall.resultOverridden);
        assertEquals("Non-target app must short-circuit before reflecting targetSetting", 0, otherTarget.pkgLookups);
        assertEquals(0, otherTarget.appIdLookups);

        // Actual target app (uid 10323) MUST still be filtered to Boolean.TRUE
        CountingPackageSetting hitTarget = new CountingPackageSetting("me.weishu.kernelsu", 10400);
        XposedBackend.Call hitCall = new XposedBackend.Call(null, new Object[]{hitTarget, 10323});
        HookCore.applyComputerEngineFilter(hitCall, state);
        assertTrue(hitCall.resultOverridden);
        assertEquals(Boolean.TRUE, hitCall.getResult());
        assertEquals(1, hitTarget.pkgLookups);
    }

    static final class FakeA11yInfo {
        final String id;

        FakeA11yInfo(String id) {
            this.id = id;
        }

        public String getId() {
            return id;
        }
    }

    static final class FakeParceledListSlice {
        private final List<?> list;

        public FakeParceledListSlice(List<?> list) {
            this.list = list;
        }

        public List<?> getList() {
            return list;
        }
    }

    @Test
    public void accessibilityFilterStripsHiddenServicesFromListsAndSlicesWithoutMutation() {
        Set<Integer> targets = Collections.singleton(10577);
        Set<String> hidden = Collections.singleton("li.songe.gkd");
        HookCore.RootHideState state = new HookCore.RootHideState(
                true, true, targets, hidden, Collections.singleton(10411));

        FakeA11yInfo gkd = new FakeA11yInfo("li.songe.gkd/com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged");
        FakeA11yInfo talkback = new FakeA11yInfo("com.google.android.marvin.talkback/.TalkBackService");
        List<Object> orig = new ArrayList<>();
        orig.add(gkd);
        orig.add(talkback);

        // Target caller -> GKD stripped into a fresh list; original list untouched
        Object filteredObj = HookCore.filterAccessibilityServiceResult(orig, 10577, state);
        assertTrue(filteredObj instanceof List);
        List<?> filtered = (List<?>) filteredObj;
        assertEquals(1, filtered.size());
        assertSame(talkback, filtered.get(0));
        assertEquals(2, orig.size());

        // Non-target and system caller -> same reference returned untouched
        assertSame(orig, HookCore.filterAccessibilityServiceResult(orig, 10999, state));
        assertSame(orig, HookCore.filterAccessibilityServiceResult(orig, 1000, state));

        // ParceledListSlice-style wrapper -> rebuilds slice with hidden service removed
        FakeParceledListSlice slice = new FakeParceledListSlice(orig);
        Object filteredSliceObj = HookCore.filterAccessibilityServiceResult(slice, 10577, state);
        assertTrue(filteredSliceObj instanceof FakeParceledListSlice);
        FakeParceledListSlice filteredSlice = (FakeParceledListSlice) filteredSliceObj;
        assertEquals(1, filteredSlice.getList().size());
        assertSame(talkback, filteredSlice.getList().get(0));
        assertEquals(2, slice.getList().size());

        // addClient state masking: clears bit 0 only when all enabled services are hidden
        long stateWithA11y = (0x1234L << 32) | 0x3L;
        List<Object> gkdOnlyList = Collections.singletonList(gkd);
        assertEquals((0x1234L << 32) | 0x2L,
                HookCore.maskAccessibilityClientState(stateWithA11y, gkdOnlyList, 10577, state));
        assertEquals(stateWithA11y,
                HookCore.maskAccessibilityClientState(stateWithA11y, orig, 10577, state));
        assertEquals(stateWithA11y,
                HookCore.maskAccessibilityClientState(stateWithA11y, gkdOnlyList, 10999, state));
        assertEquals(stateWithA11y,
                HookCore.maskAccessibilityClientState(stateWithA11y, Collections.emptyList(), 10577, state));
    }

    @Test
    public void hookAllMethodsSkipsAbstractAndHooksAllOverloads() throws Exception {
        List<Method> hooked = new ArrayList<>();
        XposedBackend backend = new XposedBackend() {
            @Override
            public void hook(Method method, Callback callback) {
                hooked.add(method);
            }

            @Override
            public void log(String message) {}
        };

        assertEquals(0, XposedBackend.hookAllMethods(backend, BaseSample.class, "abstractOnly", new XposedBackend.Callback() {}));
        assertEquals(2, XposedBackend.hookAllMethods(backend, SubSample.class, "overloaded", new XposedBackend.Callback() {}));
        assertEquals(2, hooked.size());

        XposedBackend.findAndHookMethod(backend, SubSample.class.getName(),
                SubSample.class.getClassLoader(), "add", new Class<?>[]{int.class, int.class},
                XposedBackend.returnConstant(99));
        assertEquals(3, hooked.size());
    }

    @Test
    public void modernApi102ClassesHaveZeroLegacyXposedReferences() throws Exception {
        File cwd = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        File root = new File(cwd, "src/main/java/com/thermalhunter/xposed").isDirectory()
                ? cwd : new File(cwd, "app");
        File dir = new File(root, "src/main/java/com/thermalhunter/xposed");

        for (String name : new String[]{"ThermalHunterModule.java", "XposedBackend.java", "HookCore.java"}) {
            File f = new File(dir, name);
            assertTrue("Missing " + f, f.isFile());
            String content = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            assertFalse(name + " must not import de.robv.android.xposed",
                    content.contains("import de.robv.android.xposed"));
            assertFalse(name + " must not reference legacy HookEntry class",
                    content.contains("HookEntry.install") || content.contains("new HookEntry"));
        }

        // Verify compiled bytecode of HookCore / XposedBackend / ThermalHunterModule has zero legacy references
        File classesDir = new File(root, "build/intermediates/javac/debug/compileDebugJavaWithJavac/classes/com/thermalhunter/xposed");
        if (classesDir.isDirectory()) {
            File[] classFiles = classesDir.listFiles((d, n) -> n.endsWith(".class")
                    && (n.startsWith("ThermalHunterModule") || n.startsWith("XposedBackend") || n.startsWith("HookCore")));
            assertTrue("Expected compiled API 102 class files", classFiles != null && classFiles.length >= 3);
            for (File cf : classFiles) {
                String bytes = new String(Files.readAllBytes(cf.toPath()), StandardCharsets.ISO_8859_1);
                assertFalse(cf.getName() + " bytecode must not reference de/robv/android/xposed",
                        bytes.contains("de/robv/android/xposed"));
                assertFalse(cf.getName() + " bytecode must not reference HookEntry",
                        bytes.contains("com/thermalhunter/xposed/HookEntry"));
            }
        }
    }
}
