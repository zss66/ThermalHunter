package com.thermalhunter.xposed;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ConfigMtimeCacheTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static String readFile(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private void writeAndTouch(File f, String content, long mtimeMs) throws IOException {
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        if (!f.setLastModified(mtimeMs)) {
            throw new IOException("Failed to set mtime on " + f);
        }
    }

    @Test
    public void loadsImmediatelyOnEarlyBootAtZeroAnd500Ms() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "v1", 10_000L);
        writeAndTouch(pkgs, "p1", 10_000L);

        AtomicLong clock0 = new AtomicLong(0L);
        AtomicInteger loads0 = new AtomicInteger();
        ConfigMtimeCache<String> cache0 = new ConfigMtimeCache<>(
                1_500L,
                clock0::get,
                (c, p) -> {
                    loads0.incrementAndGet();
                    return readFile(c);
                },
                "init");
        assertEquals("v1", cache0.get(cfg, pkgs));
        assertEquals(1, loads0.get());

        AtomicLong clock500 = new AtomicLong(500L);
        AtomicInteger loads500 = new AtomicInteger();
        ConfigMtimeCache<String> cache500 = new ConfigMtimeCache<>(
                1_500L,
                clock500::get,
                (c, p) -> {
                    loads500.incrementAndGet();
                    return readFile(c);
                },
                "init");
        assertEquals("v1", cache500.get(cfg, pkgs));
        assertEquals(1, loads500.get());
    }

    @Test
    public void loadsImmediatelyAfterHotRebootLargeClock() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "hot", 20_000L);
        writeAndTouch(pkgs, "pkgs", 20_000L);

        AtomicLong clock = new AtomicLong(9_999_999L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    loads.incrementAndGet();
                    return readFile(c);
                },
                "init");

        assertEquals("hot", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());
    }

    @Test
    public void throttlesStatAndReloadWithinCheckInterval() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "v1", 10_000L);
        writeAndTouch(pkgs, "p1", 10_000L);

        AtomicLong clock = new AtomicLong(5_000L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    loads.incrementAndGet();
                    return readFile(c);
                },
                "init");

        assertEquals("v1", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        // Modify file during throttle window: must NOT reload yet.
        writeAndTouch(cfg, "v2", 12_000L);
        clock.set(6_499L);
        assertEquals("v1", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        // At exactly 1,500ms elapsed, mtime change triggers reload.
        clock.set(6_500L);
        assertEquals("v2", cache.get(cfg, pkgs));
        assertEquals(2, loads.get());
    }

    @Test
    public void doesNotReloadAfterIntervalWhenMtimesUnchanged() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "stable", 10_000L);
        writeAndTouch(pkgs, "pkgs", 10_000L);

        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    loads.incrementAndGet();
                    return readFile(c);
                },
                "init");

        assertEquals("stable", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        clock.set(2_500L);
        assertEquals("stable", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        clock.set(10_000L);
        assertEquals("stable", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());
    }

    @Test
    public void reloadsWhenPackagesListMtimeChanges() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "cfg", 10_000L);
        writeAndTouch(pkgs, "p1", 10_000L);

        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    loads.incrementAndGet();
                    return readFile(c)
                            + ":" + readFile(p);
                },
                "init");

        assertEquals("cfg:p1", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        writeAndTouch(pkgs, "p2", 15_000L);
        clock.set(2_500L);
        assertEquals("cfg:p2", cache.get(cfg, pkgs));
        assertEquals(2, loads.get());
    }

    @Test
    public void reloadsWhenConfigFileIsCreatedAndDeleted() throws IOException {
        File cfg = new File(tmp.getRoot(), "dynamic.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(pkgs, "p1", 10_000L);

        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    loads.incrementAndGet();
                    return c.exists()
                            ? readFile(c)
                            : "absent";
                },
                "init");

        // Initially absent -> still loads once.
        assertEquals("absent", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        // Created -> reloads after interval.
        writeAndTouch(cfg, "created", 11_000L);
        clock.set(2_500L);
        assertEquals("created", cache.get(cfg, pkgs));
        assertEquals(2, loads.get());

        // Deleted -> reloads after interval.
        if (!cfg.delete()) {
            throw new IOException("Failed to delete " + cfg);
        }
        clock.set(4_000L);
        assertEquals("absent", cache.get(cfg, pkgs));
        assertEquals(3, loads.get());
    }

    @Test
    public void keepsPreviousValueWhenLoaderThrows() throws IOException {
        File cfg = tmp.newFile("cfg.json");
        File pkgs = tmp.newFile("packages.list");
        writeAndTouch(cfg, "good", 10_000L);
        writeAndTouch(pkgs, "p1", 10_000L);

        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger loads = new AtomicInteger();
        ConfigMtimeCache<String> cache = new ConfigMtimeCache<>(
                1_500L,
                clock::get,
                (c, p) -> {
                    int n = loads.incrementAndGet();
                    if (n == 2) {
                        throw new IOException("transient failure");
                    }
                    return readFile(c);
                },
                "init");

        assertEquals("good", cache.get(cfg, pkgs));
        assertEquals(1, loads.get());

        // First changed reload throws -> retains "good" without crashing.
        writeAndTouch(cfg, "recovered", 12_000L);
        clock.set(2_500L);
        assertEquals("good", cache.get(cfg, pkgs));
        assertEquals(2, loads.get());

        // Next check interval retries because mtimes were not committed on failure.
        clock.set(4_000L);
        assertEquals("recovered", cache.get(cfg, pkgs));
        assertEquals(3, loads.get());
    }
}
