package com.thermalhunter.xposed;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Framework-agnostic hooking & reflection bridge shared by the modern libxposed API 102
 * entrypoint ({@link ThermalHunterModule}) and the legacy Xposed entrypoint ({@link HookEntry}).
 *
 * Must NOT reference either {@code de.robv.android.xposed.*} or {@code io.github.libxposed.api.*},
 * because LSPosed API 102 removes legacy Xposed classes from the module classloader.
 */
interface XposedBackend {

    final class Call {
        final Object thisObject;
        final Object[] args;
        Object result;
        Throwable throwable;
        boolean resultOverridden;

        Call(Object thisObject, Object[] args) {
            this.thisObject = thisObject;
            this.args = args != null ? args : new Object[0];
        }

        Object getResult() {
            return result;
        }

        Throwable getThrowable() {
            return throwable;
        }

        void setResult(Object value) {
            this.result = value;
            this.throwable = null;
            this.resultOverridden = true;
        }
    }

    interface Callback {
        default void before(Call param) {}
        default void after(Call param) {}
    }

    void hook(Method method, Callback callback);

    void log(String message);

    // ------------------------------------------------------------------ hooking helpers

    static Callback returnConstant(Object value) {
        return new Callback() {
            @Override
            public void before(Call param) {
                param.setResult(value);
            }
        };
    }

    static int hookAllMethods(XposedBackend backend, Class<?> cls, String methodName, Callback cb) {
        if (cls == null || methodName == null) return 0;
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (!methodName.equals(m.getName())) continue;
            if (Modifier.isAbstract(m.getModifiers())) continue;
            m.setAccessible(true);
            backend.hook(m, cb);
            count++;
        }
        return count;
    }

    static void findAndHookMethod(XposedBackend backend, String className, ClassLoader cl,
                                  String methodName, Class<?>[] paramTypes, Callback cb)
            throws ClassNotFoundException, NoSuchMethodException {
        Class<?> cls = findClass(className, cl);
        Method m = findDeclaredMethodHierarchy(cls, methodName, paramTypes);
        if (m == null) {
            throw new NoSuchMethodException(className + "." + methodName);
        }
        m.setAccessible(true);
        backend.hook(m, cb);
    }

    // ------------------------------------------------------------------ reflection helpers

    static Class<?> findClass(String className, ClassLoader cl) throws ClassNotFoundException {
        return Class.forName(className, false, cl);
    }

    static Class<?> findClassIfExists(String className, ClassLoader cl) {
        try {
            return Class.forName(className, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Object callMethod(Object target, String methodName, Object... args) {
        if (target == null) throw new NullPointerException("target is null for " + methodName);
        Object[] actual = args != null ? args : new Object[0];
        Method m = resolveMethod(target.getClass(), methodName, actual);
        if (m == null) {
            throw new RuntimeException(new NoSuchMethodException(
                    target.getClass().getName() + "." + methodName + "(" + actual.length + " args)"));
        }
        try {
            m.setAccessible(true);
            return m.invoke(target, actual);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static Object getObjectField(Object target, String fieldName) {
        Field f = findField(target.getClass(), fieldName);
        if (f == null) {
            throw new RuntimeException(new NoSuchFieldException(
                    target.getClass().getName() + "." + fieldName));
        }
        try {
            return f.get(target);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static int getIntField(Object target, String fieldName) {
        Field f = findField(target.getClass(), fieldName);
        if (f == null) {
            throw new RuntimeException(new NoSuchFieldException(
                    target.getClass().getName() + "." + fieldName));
        }
        try {
            return f.getInt(target);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static boolean getBooleanField(Object target, String fieldName) {
        Field f = findField(target.getClass(), fieldName);
        if (f == null) {
            throw new RuntimeException(new NoSuchFieldException(
                    target.getClass().getName() + "." + fieldName));
        }
        try {
            return f.getBoolean(target);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static Method findDeclaredMethodHierarchy(Class<?> cls, String name, Class<?>[] paramTypes) {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                if (!Modifier.isAbstract(m.getModifiers())) return m;
            } catch (NoSuchMethodException ignored) {
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String fieldName) {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Method resolveMethod(Class<?> cls, String name, Object[] args) {
        Class<?> cur = cls;
        while (cur != null) {
            Method best = matchInArray(cur.getDeclaredMethods(), name, args);
            if (best != null) return best;
            cur = cur.getSuperclass();
        }
        return matchInArray(cls.getMethods(), name, args);
    }

    private static Method matchInArray(Method[] methods, String name, Object[] args) {
        Method fallback = null;
        for (Method m : methods) {
            if (!name.equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != args.length) continue;
            if (!paramsMatch(pt, args)) continue;
            if (exactMatch(pt, args)) return m;
            if (fallback == null) fallback = m;
        }
        return fallback;
    }

    private static boolean exactMatch(Class<?>[] pt, Object[] args) {
        for (int i = 0; i < pt.length; i++) {
            Object a = args[i];
            if (a == null) continue;
            Class<?> ac = a.getClass();
            if (pt[i] != ac && wrapperOf(pt[i]) != ac) return false;
        }
        return true;
    }

    private static boolean paramsMatch(Class<?>[] pt, Object[] args) {
        for (int i = 0; i < pt.length; i++) {
            Object a = args[i];
            if (a == null) {
                if (pt[i].isPrimitive()) return false;
            } else {
                Class<?> ac = a.getClass();
                if (!pt[i].isAssignableFrom(ac) && wrapperOf(pt[i]) != ac) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Class<?> wrapperOf(Class<?> primitive) {
        if (!primitive.isPrimitive()) return null;
        if (primitive == int.class) return Integer.class;
        if (primitive == boolean.class) return Boolean.class;
        if (primitive == long.class) return Long.class;
        if (primitive == double.class) return Double.class;
        if (primitive == float.class) return Float.class;
        if (primitive == byte.class) return Byte.class;
        if (primitive == short.class) return Short.class;
        if (primitive == char.class) return Character.class;
        return null;
    }
}
