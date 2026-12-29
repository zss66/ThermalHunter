package com.thermalhunter.xposed;

import java.io.File;
import java.util.function.Supplier;

/**
 * Thread-safe mtime-based config reload cache.
 * Throttles filesystem stat calls to {@code checkIntervalMs} while loading immediately
 * on first access regardless of whether the monotonic clock is near zero (early boot)
 * or very large (after hot reboot).
 */
public final class ConfigMtimeCache<T> {

    @FunctionalInterface
    public interface Loader<T> {
        T load(File configFile, File packagesListFile) throws Exception;
    }

    private final long checkIntervalMs;
    private final Supplier<Long> clockMs;
    private final Loader<T> loader;

    private volatile T value;
    private volatile long lastCheckMs = Long.MIN_VALUE / 4;
    private long lastCfgMtime = Long.MIN_VALUE;
    private long lastPkgMtime = Long.MIN_VALUE;

    public ConfigMtimeCache(long checkIntervalMs, Supplier<Long> clockMs, Loader<T> loader, T initial) {
        this.checkIntervalMs = checkIntervalMs;
        this.clockMs = clockMs;
        this.loader = loader;
        this.value = initial;
    }

    public T get(File configFile, File packagesListFile) {
        long now = clockMs.get();
        if (now - lastCheckMs < checkIntervalMs) {
            return value;
        }
        synchronized (this) {
            now = clockMs.get();
            if (now - lastCheckMs < checkIntervalMs) {
                return value;
            }
            lastCheckMs = now;
            long cfgMtime = mtimeOf(configFile);
            long pkgMtime = mtimeOf(packagesListFile);
            if (cfgMtime == lastCfgMtime && pkgMtime == lastPkgMtime) {
                return value;
            }
            try {
                T next = loader.load(configFile, packagesListFile);
                if (next != null) {
                    value = next;
                }
                lastCfgMtime = cfgMtime;
                lastPkgMtime = pkgMtime;
            } catch (Throwable ignored) {
                // Keep the previous valid snapshot and retry on the next check interval.
            }
            return value;
        }
    }

    private static long mtimeOf(File f) {
        return (f != null && f.exists()) ? f.lastModified() : -1L;
    }
}
