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
import static org.junit.Assert.assertTrue;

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
