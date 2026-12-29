# ThermalHunter Root Hiding & Diagnostics Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn ThermalHunter into a non-injecting Root Hiding & Diagnostics suite (`system_server` hiding + live diagnostics/remediation + bundled companion KSU module `thermalhunter_hide.zip`) while eliminating ThermalHunter's own leaks (`CompatFix` residue, `/data/local/tmp` perf files, stale LSPosed scopes).

**Architecture:** All app-facing hiding (`AppsFilter`/UID app-list hiding, `SettingsProvider` ADB/dev-options hiding, complete `LinkProperties` VPN hiding) runs solely inside `system_server` with zero injection into protected financial apps. Early-boot `resetprop -n`, residue cleanup, non-conflicting `ksu_susfs` path hiding, and TrickyStore sync live in a pure-POSIX companion KernelSU module bundled into APK assets for 1-tap install and published standalone by CI. A root-side diagnostic engine (`RootHide`) inspects the live stack (including KSU 3.x `ksud feature`, Zygisk Next `znctl`, LSPosed DB, HMA-OSS, TrickyStore/Google Pay) and exposes 1-tap fixes plus hot-reboot (`setprop ctl.restart zygote`) from a new Root Hiding UI sheet.

**Tech Stack:** Java 17, Android Gradle Plugin 8.7.3 (`compileSdk 35`, `minSdk 29`, `targetSdk 35`), libxposed API 101 + legacy XposedBridge, SQLite (`android.database.sqlite`), POSIX shell (KernelSU module), JUnit 4 + `org.json:json` (JVM unit tests), GitHub Actions CI.

**Spec:** `docs/superpowers/specs/2026-12-29-root-hiding-design.md`

## Global Constraints

- Java 17 only, no Kotlin, no AndroidX/Jetpack dependencies; `compileSdk 35`, `minSdk 29`, `targetSdk 35`, `minifyEnabled false`.
- `META-INF/xposed/scope.list` MUST remain strictly `android` and `com.thermalhunter` — never inject LSPosed or custom Zygisk `.so` into financial apps.
- Every `system_server` hook MUST fail-open and swallow all `Throwable`s; never filter `callingUid < 10000`, self-queries (`callerAppId == targetAppId`), or `"android"`/`"system"`.
- App List Hiding is scoped to Android 11+ (`Build.VERSION.SDK_INT >= 30`), degrading gracefully on Android 10 (API 29).
- Hot-reboot first: live fixes (`HIDE_FIX_*`, `HIDE_SAVE_CONFIG`, `HIDE_MODULE_INSTALL` live actions) take effect without cold reboot; framework reload uses hot reboot (`setprop ctl.restart zygote`).
- Never parse or mutate KernelSU/KSU-Next/SukiSU binary `.allowlist` files; only use official `ksud` CLI (`feature`, `module`, `--version`).
- All config files under `/data/system/thermalhunter/` owned by `system:system` mode `0600` (dir `0700`); `/data/adb/thermalhunter_hide/` owned by `root:root` mode `0700` (files `0600`); zero temp files left in `/data/local/tmp/`.
- Shizuku mode (`Os.getuid() != 0`) must reject `HIDE_*` commands cleanly via `T.k("r_shizuku_unavailable")`.
- Every user-facing string (UI and `T.k(...)` root tokens) MUST be added to all 8 `app/src/main/res/values*/strings.xml` files (`values`, `values-zh`, `values-b+zh+Hant`, `values-ja`, `values-ko`, `values-ru`, `values-de`, `values-fr`).

## Review Focus

1. **Shell metacharacters & TrickyStore suffix preservation:** Untrusted/corrupt values in `config.conf` or `targets.list` (e.g. `$(id)`, `; rm`, whitespace, comments) must never execute in shell or corrupt `target.txt`, and `mergeTrickyTargets` must preserve existing `!`/`?` suffixes (e.g., `com.android.vending!` must not be duplicated or stripped). *(Pinned in Task 1 & Task 3 tests.)*
2. **Self-query, system-UID, and core-package over-filtering:** A protected app querying itself (`callerAppId == targetAppId`), a system/root/shell caller (`callingUid < 10000`), or a protected app querying `"android"`/`"system"` must never be filtered even if package sets overlap. *(Pinned in Task 1 tests.)*
3. **Hot-reboot / early-boot config load & mtime reload:** After hot reboot (when `elapsedRealtime` is large but static fields reset to `lastCheck = -30_000L`, `lastMtime = -1L`) and during early boot (`elapsedRealtime < 1_500`), configs must load on the very first call and reload within `1_500ms` of any file mtime change. *(Pinned in Task 2 tests.)*
4. **LSPosed SQLite schema variance & protected scope preservation:** Removing leaked scopes from `modules_config.db` must work for both `mid`-keyed and `module_pkg_name`-keyed schemas, must never delete `system`/`android`/`com.thermalhunter` scopes, and must preserve the DB's SELinux context. *(Pinned in Task 4 tests.)*
5. **KSU module bootloop circuit breaker:** If `/data/adb/thermalhunter_hide/.booting` already exists when `post-fs-data.sh` starts, it must immediately touch `$MODDIR/disable`, remove `.booting`, record `"safeMode":true` in `status.json`, and exit `0` without touching props or files. *(Pinned in Task 3 tests.)*

---

## File Structure

- **Create:** `app/src/main/java/com/thermalhunter/core/RootHidePolicy.java` — pure Java (zero Android runtime dependency) policy rules, config parsing/formatting, TrickyStore target merging, prop/mountinfo/security-patch evaluators, curated sensitive & Google Pay package lists.
- **Create:** `app/src/main/java/com/thermalhunter/xposed/ConfigMtimeCache.java` — pure testable mtime-based reload state machine (`1_500ms` stat throttle, instant first load, reloads only on config or `packages.list` mtime change).
- **Modify:** `app/src/main/java/com/thermalhunter/xposed/HookEntry.java` — integrate `ConfigMtimeCache`, add `hookAppListHide` (API 30+), add `hookSettingsDebugHide`, enhance `hookProxyHide` `LinkProperties` VPN interface/route sanitization.
- **Modify:** `app/src/main/java/com/thermalhunter/root/Profiler.java` — move `DATA`/`TEXT` from `/data/local/tmp/` to `/data/system/thermalhunter/perf.{data,txt}` (`0700`).
- **Modify:** `app/src/main/java/com/thermalhunter/ui/CompatFix.java` — delete `/data/local/tmp/thermalhunter_compat_enforce` on disable, expose `Status.residueExists`.
- **Create:** `ksu-module/{module.prop,customize.sh,post-fs-data.sh,service.sh,uninstall.sh}` + `ksu-module/META-INF/com/google/android/{update-binary,updater-script}` — companion non-injecting KernelSU module.
- **Modify:** `app/build.gradle` — add JUnit 4 + `org.json:json` test deps, `packageKsuModule` Gradle `Zip` task generating `build/generated/ksu-assets/thermalhunter_hide.zip` + `build/outputs/ksu/ThermalHunter-Hide-<version>.zip`, bump version to `1.5.0` (`versionCode 22`).
- **Modify:** `.github/workflows/build-apk.yml` — upload & publish `ThermalHunter-Hide-<version>-<sha>.zip` alongside APK.
- **Modify:** `app/src/main/java/com/thermalhunter/root/LspModules.java` — add `removeScopes(...)` supporting both DB schemas and preserving SELinux context.
- **Modify:** `app/src/main/java/com/thermalhunter/root/Actions.java` — add `softReboot()`.
- **Create:** `app/src/main/java/com/thermalhunter/root/RootHide.java` — `HIDE_DIAG` (9 live checks), `HIDE_GET_CONFIG`, `HIDE_SAVE_CONFIG`, `HIDE_FIX_*`, `HIDE_MODULE_INSTALL` (with live-safe apply).
- **Modify:** `app/src/main/java/com/thermalhunter/root/RootMain.java` — wire `HIDE_*` (in `needsRoot`) and `SOFT_REBOOT`.
- **Create:** `app/src/main/res/drawable/ic_shield.xml` — vector shield icon for Root Hiding card.
- **Create:** `app/src/main/java/com/thermalhunter/ui/RootHideUi.java` — Root Hiding & Diagnostics bottom-sheet UI (diagnostics list + 1-tap fixes, protected/sensitive pickers, switches, KSU module install/config, hot reboot).
- **Modify:** `app/src/main/java/com/thermalhunter/ui/MainActivity.java` — add Root Hiding & Diagnostics card in Tools tab, add high-risk confirmation to `openCompatSheet()`, tighten `vpnhide.json`/`screenshot.json` to `0600` `system:system`, add Hot Reboot option in Settings.
- **Modify:** `app/src/main/res/values*/strings.xml` (all 8 locales) & `README.md`.
- **Create Tests:**
  - `app/src/test/java/com/thermalhunter/core/RootHidePolicyTest.java`
  - `app/src/test/java/com/thermalhunter/xposed/ConfigMtimeCacheTest.java`
  - `app/src/test/java/com/thermalhunter/root/RootHideLogicTest.java`
  - `ksu-module/test_module.sh` (exercised via JVM/shell test)

---

### Task 1: Pure Policy, Config & Evaluator Engine (`RootHidePolicy`) + Unit Test Harness

**Files:**
- Modify: `app/build.gradle` (add `testImplementation 'junit:junit:4.13.2'` and `testImplementation 'org.json:json:20231013'`)
- Create: `app/src/main/java/com/thermalhunter/core/RootHidePolicy.java`
- Test: `app/src/test/java/com/thermalhunter/core/RootHidePolicyTest.java`

**Interfaces:**
- Consumes: none (pure JDK 17 + `org.json`).
- Produces (`com.thermalhunter.core.RootHidePolicy`):
  - `public static final Set<String> KNOWN_SENSITIVE_PKGS`
  - `public static final Set<String> HMA_PKGS`
  - `public static final List<String> GOOGLE_PAY_TRICKY_ENTRIES` (`com.google.android.gms!`, `com.google.android.gsf!`, `com.android.vending!`, `com.google.android.apps.walletnfcrel`)
  - `public static final List<String> CONFIG_KEYS` (`PROP_SPOOF`, `SPOOF_DEBUG_PROPS`, `CLEAN_COMPAT_RESIDUE`, `SUSFS_AUTO`, `TRICKY_SYNC`)
  - `public static boolean shouldFilterPackage(boolean enabled, int callingUid, Set<Integer> targetAppIds, Set<String> hiddenPkgs, String targetPkg, int targetAppId)`
  - `public static String[] filterPackagesForUid(boolean enabled, int callingUid, int queriedUid, Set<Integer> targetAppIds, Set<String> hiddenPkgs, String[] pkgs)`
  - `public static String filterNameForUid(boolean enabled, int callingUid, int queriedUid, Set<Integer> targetAppIds, Set<String> hiddenPkgs, String name)`
  - `public static String spoofSettingValue(boolean debugHide, String table, String key)` (table `"global"` or `"secure"`, returns `null` if not spoofed)
  - `public static boolean isVpnInterfaceName(String iface)`
  - `public static boolean isSafePackageName(String pkg)` (strict `[A-Za-z0-9._-]+`, contains `.`)
  - `public static Map<String, Boolean> parseConfigConf(String content)` (defaults: `PROP_SPOOF=true`, `SPOOF_DEBUG_PROPS=false`, `CLEAN_COMPAT_RESIDUE=true`, `SUSFS_AUTO=true`, `TRICKY_SYNC=false`)
  - `public static String formatConfigConf(Map<String, Boolean> flags)`
  - `public static MergeResult mergeTrickyTargets(String existingContent, Collection<String> desiredEntries)` (`MergeResult { String content; int added; }`)
  - `public static List<String> findMountAnomalies(String mountinfo)`
  - `public static PropEval evaluateBootProps(Map<String, String> props)` (`PropEval { String level; List<String> badProps; List<String> warnProps; }`)
  - `public static boolean isSecurityPatchStale(String trickyPatch, String systemPatch)` (compares `YYYY-MM-DD` / `all=YYYY-MM-DD`, returns true if trickyPatch < systemPatch by > 0 days)

- [ ] **Step 1: Add JUnit 4 + `org.json:json` test dependencies to `app/build.gradle`**

Add under `dependencies { ... }` in `app/build.gradle`:
```groovy
testImplementation 'junit:junit:4.13.2'
testImplementation 'org.json:json:20231013'
```

- [ ] **Step 2: Write failing unit tests in `app/src/test/java/com/thermalhunter/core/RootHidePolicyTest.java`**

Cover:
- `shouldFilterPackage`: hides `com.thermalhunter` from target appId `10465`; returns `false` when disabled; returns `false` for `callingUid < 10000` (0, 1000, 2000); returns `false` for self-query (`callerAppId == targetAppId`, including multi-user `110465` querying `10465`); returns `false` for `"android"` and `"system"` even if placed in `hiddenPkgs`; returns `false` for non-target callers.
- `filterPackagesForUid` & `filterNameForUid`: strips hidden package from returned array (returns `null` when all stripped), preserves non-hidden packages, strips `"com.thermalhunter:10500"` prefix form, bypasses self-UID and `callingUid < 10000`.
- `spoofSettingValue`: returns `"0"` for `("global", "adb_enabled")`, `("global", "adb_wifi_enabled")`, `("global", "development_settings_enabled")`, `("secure", "development_settings_enabled")`, `("secure", "adb_enabled")`, `("secure", "mock_location")`; returns `"-1"` for `("global", "adb_port")`; returns `null` for unrelated keys or when `debugHide=false`.
- `isVpnInterfaceName`: true for `tun0`, `utun1`, `wg0`, `ppp0`, `tailscale0`, `ClashMeta`, `sing-tun`; false for `wlan0`, `rmnet_data0`, `lo`, `null`, `""`.
- `parseConfigConf` & `formatConfigConf`: rejects/ignores shell metacharacters (`PROP_SPOOF=$(id)` keeps default), ignores unknown keys and comments, round-trips cleanly to `KEY=0|1\n`.
- `mergeTrickyTargets`: preserves `com.android.vending!` and `com.google.android.gms!` without duplicating when `com.android.vending` or `com.android.vending!` is requested; rejects invalid package tokens like `bad;rm -rf /`; appends only missing valid packages and reports exact `added` count.
- `findMountAnomalies`: flags `/local/tmp/thermalhunter_compat_enforce /sys/fs/selinux/enforce` and `/data/adb/...` mounts; ignores normal `/dev`, `/mnt`, `/apex/com.android.adbd`.
- `evaluateBootProps`: `ok` when `green`/`1`/`locked`/`enforcing`/`release-keys`/`0`/`1`; `bad` when `orange` or `flash.locked=0` or `vbmeta.device_state=unlocked` or `test-keys`; `warn` when only `ro.debuggable=1`.
- `isSecurityPatchStale`: `"all=2026-06-05"` vs `"2026-10-01"` -> `true`; `"all=2026-10-01"` vs `"2026-10-01"` -> `false`; malformed/empty -> `false`.

- [ ] **Step 3: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.core.RootHidePolicyTest`
Expected: FAIL (compile error: `RootHidePolicy` does not exist).

- [ ] **Step 4: Implement `app/src/main/java/com/thermalhunter/core/RootHidePolicy.java`**

Implement all methods and constants per the Interfaces block above. Keep zero Android framework imports so it runs both inside `system_server`/root `app_process` and in pure JVM tests.

- [ ] **Step 5: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.core.RootHidePolicyTest`
Expected: PASS (all tests green).

- [ ] **Step 6: Commit**

```bash
git add app/build.gradle app/src/main/java/com/thermalhunter/core/RootHidePolicy.java app/src/test/java/com/thermalhunter/core/RootHidePolicyTest.java
git commit -m "Add RootHidePolicy pure decision engine and unit tests"
```

---

### Task 2: `system_server` Hiding Hooks (`HookEntry`, `ConfigMtimeCache`), `Profiler` Relocation & `CompatFix` Containment

**Files:**
- Create: `app/src/main/java/com/thermalhunter/xposed/ConfigMtimeCache.java`
- Modify: `app/src/main/java/com/thermalhunter/xposed/HookEntry.java`
- Modify: `app/src/main/java/com/thermalhunter/root/Profiler.java`
- Modify: `app/src/main/java/com/thermalhunter/ui/CompatFix.java`
- Test: `app/src/test/java/com/thermalhunter/xposed/ConfigMtimeCacheTest.java`

**Interfaces:**
- Consumes: `RootHidePolicy` methods from Task 1.
- Produces:
  - `ConfigMtimeCache<T>`:
    - `ConfigMtimeCache(long checkIntervalMs, Supplier<Long> clockMs, Loader<T> loader, T initial)`
    - `public T get(File configFile, File packagesListFile)`
  - `HookEntry.install("android", cl)` additionally installs `hookAppListHide(cl)` (API 30+) and `hookSettingsDebugHide(cl)`, upgrades `vpnhide.json`/`screenshot.json` to `ConfigMtimeCache`, and sanitizes VPN interface names & stacked links in `LinkProperties`.
  - `Profiler`: temp files at `/data/system/thermalhunter/perf.data` and `/data/system/thermalhunter/perf.txt` (creating parent dir `0700` `system:system` if absent).
  - `CompatFix.Status`: adds `final boolean residueExists;` alongside `final boolean active;` and `final String value;`. `CompatFix.set(false, cb)` removes `SRC` after `umount`.

- [ ] **Step 1: Write failing unit tests in `app/src/test/java/com/thermalhunter/xposed/ConfigMtimeCacheTest.java`**

Cover Review Focus #3:
- Loads immediately on first call even when `clockMs` returns `0` or `500` (early boot) OR `9_999_999` (post hot-reboot).
- Returns cached value without calling `loader` when `elapsed - lastCheck < 1_500ms`.
- After `1_500ms`, if file mtimes did not change, does NOT call `loader`.
- After `1_500ms`, if config file mtime OR `packages.list` mtime changed (or config file was created/deleted), calls `loader` and returns updated value.
- If `loader` throws, keeps previous valid value without crashing.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.xposed.ConfigMtimeCacheTest`
Expected: FAIL (`ConfigMtimeCache` does not exist).

- [ ] **Step 3: Implement `ConfigMtimeCache.java`**

Thread-safe (`volatile` snapshot + synchronized reload path) mtime cache initialized with `lastCheckMs = Long.MIN_VALUE / 4`, `lastCfgMtime = Long.MIN_VALUE`, `lastPkgMtime = Long.MIN_VALUE` so first call always loads regardless of clock value.

- [ ] **Step 4: Run `ConfigMtimeCacheTest` to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.xposed.ConfigMtimeCacheTest`
Expected: PASS.

- [ ] **Step 5: Update `HookEntry.java`, `Profiler.java`, and `CompatFix.java`**

1. **`HookEntry.java`:**
   - Replace 30s TTL caches for `vpnhide.json` and `screenshot.json` with `ConfigMtimeCache` (`1_500ms`), and add `sRootHideCache` reading `/data/system/thermalhunter/roothide.json` into immutable `RootHideState(boolean appListHide, boolean debugHide, Set<Integer> targetAppIds, Set<String> hiddenPkgs)`.
   - In `install("android", cl)`: call `hookAppListHide(cl)` and `hookSettingsDebugHide(cl)` in addition to existing hooks.
   - Implement `hookAppListHide(ClassLoader cl)`:
     - Guard `if (android.os.Build.VERSION.SDK_INT < 30) return;`.
     - Resolve `com.android.server.pm.AppsFilterBase`, fallback `com.android.server.pm.AppsFilter`; also check `com.android.server.pm.AppsFilterImpl` only if it directly declares `shouldFilterApplication` (`getDeclaredMethods()`).
     - Hook `shouldFilterApplication` (`beforeHookedMethod`): fast-return if `!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()`; extract `callingUid` (first `Integer` arg) and `targetPkgSetting` (object exposing `getPackageName()` / field `name`/`mName`, plus `getAppId()` / field `appId` or `-1`); delegate to `RootHidePolicy.shouldFilterPackage(...)`; if `true`, `param.setResult(Boolean.TRUE)`.
     - Hook `com.android.server.pm.ComputerEngine` (fallback `com.android.server.pm.PackageManagerService`) methods `getPackagesForUid`, `getNameForUid`, `getNamesForUids` (`afterHookedMethod`), using `Binder.getCallingUid()` and `RootHidePolicy.filterPackagesForUid` / `filterNameForUid`.
   - Implement `hookSettingsDebugHide(ClassLoader cl)`:
     - Resolve `android.content.ContentProvider$Transport`.
     - Hook `call` (`afterHookedMethod`): fast-return if `!st.debugHide || st.targetAppIds.isEmpty()`; extract `authority`, `method`, `arg` from `param.args` (supporting both Android 10–11 `(String, String, String, String, Bundle)` and Android 12–16 `(AttributionSource, String, String, String, Bundle)` by scanning args); check `"settings".equals(authority)`, map `GET_global` -> `"global"`, `GET_secure` -> `"secure"`, call `RootHidePolicy.spoofSettingValue(true, table, arg)`; if non-null and `Binder.getCallingUid() >= 10000` and `st.targetAppIds.contains(uid % 100000)`, replace result with a fresh `android.os.Bundle` containing only `putString("value", spoofed)`.
     - Hook `query` (`afterHookedMethod`): same caller guard; when `Uri` has authority `"settings"` and path segments `[table, key]` matching `spoofSettingValue`, replace cursor with 1-row `android.database.MatrixCursor(new String[]{"name", "value"})` containing `{key, spoofed}`.
   - Enhance `hookProxyHide(Class<?> cs)`:
     - Extract helper `sanitizeLinkProperties(Object lp)` used by both `getLinkProperties` and `linkPropertiesRestrictedForCallerPermissions`: checks `lp.getHttpProxy() != null` OR `RootHidePolicy.isVpnInterfaceName(iface)` OR any stacked link has VPN iface; clones `LinkProperties`, clears `HttpProxy`, calls `setInterfaceName("wlan0")` when `isVpnInterfaceName(iface)`, removes/sanitizes VPN stacked links via reflection (all wrapped in `try/catch (Throwable)`).
2. **`Profiler.java`:**
   - Change `DATA` to `"/data/system/thermalhunter/perf.data"` and `TEXT` to `"/data/system/thermalhunter/perf.txt"`. Ensure `/data/system/thermalhunter` exists (`mkdirs` + `chown system:system` + `chmod 700` if freshly created) before recording.
3. **`CompatFix.java`:**
   - Add `final boolean residueExists;` to `Status`. `readStatus()` sets `residueExists = src`.
   - In `set(false, cb)`: run `umount /sys/fs/selinux/enforce 2>/dev/null; umount /sys/fs/selinux/enforce 2>/dev/null; rm -f /data/local/tmp/thermalhunter_compat_enforce`. Succeed only when `!st.active && !st.residueExists`.

- [ ] **Step 6: Verify compilation & unit tests pass**

Run: `./gradlew :app:testDebugUnitTest :app:compileDebugJavaWithJavac`
Expected: PASS with 0 errors.

- [ ] **Step 7: Commit**

```bash
git add app/src/main/java/com/thermalhunter/xposed/ConfigMtimeCache.java app/src/main/java/com/thermalhunter/xposed/HookEntry.java app/src/main/java/com/thermalhunter/root/Profiler.java app/src/main/java/com/thermalhunter/ui/CompatFix.java app/src/test/java/com/thermalhunter/xposed/ConfigMtimeCacheTest.java
git commit -m "Add system_server root hiding hooks, mtime cache, Profiler relocation, and CompatFix cleanup"
```

---

### Task 3: Companion KernelSU Module (`ksu-module/`) + Gradle Asset Packaging + CI Workflow

**Files:**
- Create: `ksu-module/module.prop`
- Create: `ksu-module/META-INF/com/google/android/update-binary`
- Create: `ksu-module/META-INF/com/google/android/updater-script`
- Create: `ksu-module/customize.sh`
- Create: `ksu-module/post-fs-data.sh`
- Create: `ksu-module/service.sh`
- Create: `ksu-module/uninstall.sh`
- Create: `ksu-module/test_module.sh`
- Modify: `app/build.gradle`
- Modify: `.github/workflows/build-apk.yml`

**Interfaces:**
- Consumes: `/data/adb/thermalhunter_hide/config.conf` and `/data/adb/thermalhunter_hide/targets.list` written by Task 4.
- Produces:
  - `/data/adb/thermalhunter_hide/status.json` with keys: `moduleVersionCode`, `safeMode`, `bootTime`, `postFsRan`, `serviceRan`, `propsModified`, `compatCleaned`, `susfsDetected`, `susfs4ksuActive`, `susfsApplied`, `trickySynced`.
  - Bundled APK asset `assets/thermalhunter_hide.zip` generated into `app/build/generated/ksu-assets/thermalhunter_hide.zip` and release zip `app/build/outputs/ksu/ThermalHunter-Hide-<version>.zip`.

- [ ] **Step 1: Write failing shell verification test `ksu-module/test_module.sh`**

Test harness runs in a temporary sandbox directory (`TMPDIR`) with `DATA_DIR`, `MODDIR`, `COMPAT_FILE`, `TRICKY_DIR`, `MODULES_ROOT`, and mock `resetprop`/`getprop`/`ksu_susfs` binaries injected via env overrides (defaulting to real Android paths when env vars are unset):
1. Syntax check (`sh -n`) on all 5 scripts.
2. **Normal boot (`post-fs-data.sh` + `service.sh`):**
   - Deletes fake `COMPAT_FILE` when `CLEAN_COMPAT_RESIDUE=1`.
   - Calls mock `resetprop -n` ONLY for exposed props (`ro.boot.verifiedbootstate=orange` -> `green`, `ro.boot.flash.locked=0` -> `1`, `ro.boot.vbmeta.device_state=unlocked` -> `locked`, `ro.build.tags=test-keys` -> `release-keys`), skips already-clean props, skips `ro.debuggable` when `SPOOF_DEBUG_PROPS=0`.
   - Rejects shell injection in `config.conf` (e.g. `PROP_SPOOF=$(touch /tmp/pwned)` does NOT create `/tmp/pwned`).
   - `service.sh` clears `.booting`, invokes mock `ksu_susfs add_sus_path_loop` (and tests fallback to `add_sus_path`) strictly for ThermalHunter paths while reporting `susfs4ksuActive: true` when mock `susfs4ksu` dir exists, and merges `targets.list` into `target.txt` preserving `com.android.vending!` without duplicates.
   - Verifies `status.json` is valid JSON (`python3 -m json.tool` or `java`) with `safeMode: false`, `postFsRan: true`, `serviceRan: true`.
3. **Bootloop circuit breaker (Review Focus #5):**
   - Pre-create `$DATA_DIR/.booting`, run `post-fs-data.sh`, assert `$MODDIR/disable` is created, `.booting` is removed, `status.json` has `"safeMode":true`, and mock `resetprop` was NOT called.

- [ ] **Step 2: Run test to verify it fails**

Run: `sh ksu-module/test_module.sh`
Expected: FAIL (scripts do not exist).

- [ ] **Step 3: Implement `ksu-module/` scripts and `module.prop`**

- `module.prop`: `id=thermalhunter_hide`, `name=ThermalHunter Hide`, `version=v1.5.0`, `versionCode=22`, `author=ThermalHunter`, `description=Companion non-injecting root hiding module for ThermalHunter (safe resetprop, residue cleanup, SUSFS/TrickyStore sync).`
- `META-INF/com/google/android/update-binary` & `updater-script`: standard Magisk/KSU zip installer stub (`#MAGISK`).
- `customize.sh`: initializes `$DATA_DIR` (`/data/adb/thermalhunter_hide`, `chmod 700`), creates default `config.conf` only if absent, sets `0755` on scripts.
- `post-fs-data.sh`: implements `.booting` circuit breaker, strict `read_flag()` (`grep -m1 "^${1}=" "$CFG" | cut -d= -f2-` checking exact `"1"`/`"0"`), `CompatFix` cleanup, safe `resetprop -n` only on mismatched props, writes initial `status.json` (`chmod 600`).
- `service.sh`: waits for `getprop sys.boot_completed` == `1` (configurable `BOOT_WAIT_MAX` for testability, default 120s), clears `.booting`, runs ThermalHunter-scoped `ksu_susfs` (`add_sus_path_loop` fallback `add_sus_path`) without touching `susfs4ksu` config, runs idempotent TrickyStore `target.txt` sync when `TRICKY_SYNC=1`, updates `status.json` (`chmod 600`).
- `uninstall.sh`: cleans up `.booting` and `status.json` (and removes `$DATA_DIR` on full uninstall).

- [ ] **Step 4: Run `ksu-module/test_module.sh` to verify it passes**

Run: `sh ksu-module/test_module.sh`
Expected: PASS (all assertions green).

- [ ] **Step 5: Wire Gradle zip packaging in `app/build.gradle` and release artifact in `.github/workflows/build-apk.yml`**

- In `app/build.gradle`:
  - Add `packageKsuModule` `Zip` task zipping `../ksu-module` (excluding `test_module.sh`), templating `version`/`versionCode` in `module.prop` from `android.defaultConfig`, outputting to `layout.buildDirectory.dir("generated/ksu-assets")` as `thermalhunter_hide.zip`.
  - Add `copyKsuModuleRelease` `Copy` task copying `thermalhunter_hide.zip` to `build/outputs/ksu/ThermalHunter-Hide-${versionName}.zip`.
  - Wire `sourceSets.main.assets.srcDirs += layout.buildDirectory.dir("generated/ksu-assets")` and make `preBuild` / `merge*Assets` depend on `packageKsuModule` and `assembleRelease` finalizedBy `copyKsuModuleRelease`.
- In `.github/workflows/build-apk.yml`: copy `app/build/outputs/ksu/ThermalHunter-Hide-*.zip` into `out/ThermalHunter-Hide-${VERSION}-${SHA}.zip` so both APK and KSU module zip are uploaded & released together.

- [ ] **Step 6: Verify Gradle generates `thermalhunter_hide.zip` cleanly**

Run: `./gradlew :app:packageKsuModule && unzip -l app/build/generated/ksu-assets/thermalhunter_hide.zip`
Expected: PASS; zip contains `module.prop`, `customize.sh`, `post-fs-data.sh`, `service.sh`, `uninstall.sh`, `META-INF/com/google/android/{update-binary,updater-script}` and does NOT contain `test_module.sh`.

- [ ] **Step 7: Commit**

```bash
git add ksu-module app/build.gradle .github/workflows/build-apk.yml
git commit -m "Add thermalhunter_hide companion KSU module, Gradle asset packaging, and CI release zip"
```

---

### Task 4: Root Backend Diagnostics, LSPosed Scope Cleanup & Hot Reboot (`RootHide`, `LspModules`, `Actions`, `RootMain`)

**Files:**
- Modify: `app/src/main/java/com/thermalhunter/root/LspModules.java`
- Modify: `app/src/main/java/com/thermalhunter/root/Actions.java`
- Create: `app/src/main/java/com/thermalhunter/root/RootHide.java`
- Modify: `app/src/main/java/com/thermalhunter/root/RootMain.java`
- Test: `app/src/test/java/com/thermalhunter/root/RootHideLogicTest.java`

**Interfaces:**
- Consumes: `RootHidePolicy` (Task 1), `LspModules.get()` / `LspModules.invalidate()`, `KsuModules.get()` / `KsuModules.rootImpl()`, `Sys`, `T`, `Actions.setKsuEnabled`.
- Produces:
  - `LspModules.removeScopes(Set<String> targetPkgs, boolean cleanSelfThirdParty)` -> `RemoveResult { String error; int removed; List<String> details; }`
  - `LspModules.findLeakedScopes(List<LspModules.Module> modules, Set<String> targetPkgs)` -> `List<String>` (pure static helper, testable on JVM!)
  - `Actions.softReboot()` -> `JSONObject` (`setprop ctl.restart zygote`)
  - `RootHide.handle(String[] args, Actions act)` supporting:
    - `HIDE_DIAG`
    - `HIDE_GET_CONFIG`
    - `HIDE_SAVE_CONFIG <base64-json>`
    - `HIDE_FIX_COMPAT_CLEAN`
    - `HIDE_FIX_LSP_SCOPES <base64-json-pkgs>`
    - `HIDE_FIX_PROPS_NOW`
    - `HIDE_FIX_TRICKY_SYNC`
    - `HIDE_FIX_TRICKY_ENABLE`
    - `HIDE_FIX_KSU_FEATURE <name> <0|1>`
    - `HIDE_MODULE_INSTALL <zip-path>`
  - `RootMain.needsRoot(cmd)` includes `cmd.startsWith("HIDE_")` and `cmd.equals("SOFT_REBOOT")`.

- [ ] **Step 1: Write failing unit tests in `app/src/test/java/com/thermalhunter/root/RootHideLogicTest.java`**

Cover:
- `LspModules.findLeakedScopes`: detects protected app (`com.android.bankabc`) in any enabled module's scope; ignores disabled modules; ALWAYS detects any third-party app (e.g. `com.citiccard.mobilebank`, `com.sgcc.wsgw.cn`) in `com.thermalhunter`'s own scope even if not in `targets`; NEVER flags `system`, `android`, or `com.thermalhunter` itself (Review Focus #4).
- `RootHide.parseKsuFeatures(String out)`: parses real `ksud 3.3.2 feature list` output (`[ENABLED (1)] kernel_umount`, `[DISABLED] selinux_hide`) accurately.
- `RootHide.parseZnctlStatus(String out)`: parses real `znctl status` output (`enforce_denylist:0`, `memory_type:0`, `version:1.5.2-...`).
- `RootHide.buildDefaultConfig(boolean hmaActive, Set<String> detectedSensitive)`: sets `appListHide = !hmaActive`, `debugHide = true`, includes `com.thermalhunter` in `hiddenPkgs`.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.root.RootHideLogicTest`
Expected: FAIL.

- [ ] **Step 3: Implement `LspModules.findLeakedScopes` & `LspModules.removeScopes`, `Actions.softReboot`, `RootHide`, and wire `RootMain`**

- **`LspModules.java`:**
  - Add pure `findLeakedScopes(List<Module> modules, Set<String> targets)`.
  - Add `removeScopes(Set<String> targets, boolean cleanSelfThirdParty)`: opens `modules_config.db` read-write, detects schema (`s.scope`, `s.sApp`, `s.sKey`, `s.mKey`), deletes rows where `(sApp IN targets AND sApp NOT IN ('system','android','com.thermalhunter'))` OR `(cleanSelfThirdParty AND module == 'com.thermalhunter' AND sApp NOT IN ('system','android','com.thermalhunter'))`, restores SELinux context via `chcon` if recorded, invalidates cache.
- **`Actions.java`:**
  - Add `softReboot()`: executes `setprop ctl.restart zygote` and returns `ok(T.k("r_soft_rebooting"))`.
- **`RootHide.java`:**
  - Implements all 9 checks in `HIDE_DIAG` (`selinux_compat`, `mount_anomalies`, `lsp_scope_leak`, `ksu_zygisk_stack`, `boot_props`, `debug_settings`, `applist_exposure`, `trickystore`, `vpn_status`) using `T.k(...)` tokens for all human-readable messages!
  - `HIDE_SAVE_CONFIG`: validates JSON, writes `/data/system/thermalhunter/roothide.json` atomically (`chown system:system`, `chmod 600`, dir `0700`), writes `/data/adb/thermalhunter_hide/config.conf` & `targets.list` (`chown root:root`, `chmod 600`, dir `0700`).
  - `HIDE_FIX_COMPAT_CLEAN`: unmounts `/sys/fs/selinux/enforce` in global mount ns (`nsenter -t 1 -m -- umount /sys/fs/selinux/enforce` / fallback `su -M`) AND `rm -f /data/local/tmp/thermalhunter_compat_enforce`.
  - `HIDE_FIX_KSU_FEATURE`: allowlist strictly `selinux_hide` and `kernel_umount`, value `"0"` or `"1"`; runs `/data/adb/ksud feature set <name> <val>` + `/data/adb/ksud feature save`.
  - `HIDE_FIX_PROPS_NOW`: applies `resetprop -n` immediately for mismatched safe boot/build props and sets `PROP_SPOOF=1` in `config.conf`.
  - `HIDE_FIX_TRICKY_SYNC`: uses `RootHidePolicy.mergeTrickyTargets(...)` to append protected apps + installed Google Pay/GMS core entries into `/data/adb/tricky_store/target.txt`.
  - `HIDE_FIX_TRICKY_ENABLE`: calls `act.setKsuEnabled("tricky_store", true)`.
  - `HIDE_MODULE_INSTALL <zipPath>`: validates `zipPath` exists and is under `/data/` or `/cache/`, invokes `/data/adb/ksud module install <zipPath>` (fallback `magisk --install-module` / `/data/adb/apd module install`), preserves existing `config.conf`/`targets.list`, and runs live-safe actions (compat clean if enabled, `resetprop -n` if enabled, `ksu_susfs` if present, TrickyStore sync if enabled) so benefits take effect without cold reboot!
- **`RootMain.java`:**
  - Gate `cmd.startsWith("HIDE_")` and `cmd.equals("SOFT_REBOOT")` in `needsRoot(cmd)`.
  - Dispatch `HIDE_*` to `RootHide.handle(a, act)` and `SOFT_REBOOT` to `act.softReboot()`.

- [ ] **Step 4: Run unit tests & Java compile to verify they pass**

Run: `./gradlew :app:testDebugUnitTest :app:compileDebugJavaWithJavac`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/thermalhunter/root/LspModules.java app/src/main/java/com/thermalhunter/root/Actions.java app/src/main/java/com/thermalhunter/root/RootHide.java app/src/main/java/com/thermalhunter/root/RootMain.java app/src/test/java/com/thermalhunter/root/RootHideLogicTest.java
git commit -m "Add RootHide backend diagnostics, 1-tap remediations, LSPosed scope cleanup, and hot reboot"
```

---

### Task 5: App UI — Root Hiding & Diagnostics Center (`RootHideUi`, `MainActivity`, `ic_shield`)

**Files:**
- Create: `app/src/main/res/drawable/ic_shield.xml`
- Create: `app/src/main/java/com/thermalhunter/ui/RootHideUi.java`
- Modify: `app/src/main/java/com/thermalhunter/ui/MainActivity.java`

**Interfaces:**
- Consumes: `Monitor.call(...)` sending `HIDE_*` and `SOFT_REBOOT`, `AppPicker`, `Sheet`, `Ui`, `CompatFix`, `L.s(...)`, `L.tr(...)`.
- Produces:
  - `RootHideUi(MainActivity activity, Ui ui, Monitor mon, AppPicker picker, Runnable onSummaryChanged)`:
    - `void open()` — opens the Root Hiding & Diagnostics sheet and runs `HIDE_DIAG`.
    - `void querySummary(Consumer<String> cb)` — lightweight summary refresh for Tools tab card.

- [ ] **Step 1: Add vector shield icon `app/src/main/res/drawable/ic_shield.xml`**

24dp Material-style shield vector matching existing `ic_vpn.xml` / `ic_compat.xml` conventions (`tint` applied via `ImageView.setColorFilter`).

- [ ] **Step 2: Implement `app/src/main/java/com/thermalhunter/ui/RootHideUi.java`**

Following `Ui.java` + `Sheet.java` programmatic UI style:
- **Header & Diagnostics section:** Status pill (red/amber/green counts), Refresh button, scrollable check cards showing level dot, translated title & detail, and inline 1-tap fix button wired to `HIDE_FIX_*` (refreshing `HIDE_DIAG` on completion and offering a Hot Reboot prompt when `needsSoftReboot == true`).
- **System-Server Hiding section:**
  - Row: "受保护的应用（金融/银行等）" -> opens `AppPicker`, saves via `HIDE_SAVE_CONFIG`.
  - Switch: "隐藏敏感应用列表（内置轻量 HMA）" (disabled on `Build.VERSION.SDK_INT < 30` with Android 11+ subtitle; warns when HMA-OSS is also active).
  - Row: "要隐藏的敏感包" -> opens `AppPicker` pre-populated with auto-detected Xposed/Root/Shizuku/Proxy packages.
  - Switch: "隐藏 ADB / 开发者选项".
  - Action button: "同步受保护应用到 VPN 隐身名单" (merges protected apps into `MainActivity`'s VPN hide prefs & syncs `vpnhide.json`).
- **Companion KSU Module (`thermalhunter_hide`) section:**
  - Status line (installed versionCode vs app `PackageInfo.getLongVersionCode()`, boot `status.json` summary, safeMode warning if tripped).
  - 1-tap "安装 / 更新配套 KSU 模块" button: extracts `assets/thermalhunter_hide.zip` to `activity.getCacheDir()/thermalhunter_hide.zip` (deleted immediately in `finally`), calls `HIDE_MODULE_INSTALL <path>`.
  - Switches for `PROP_SPOOF`, `SPOOF_DEBUG_PROPS` (with warning note), `CLEAN_COMPAT_RESIDUE`, `SUSFS_AUTO`, `TRICKY_SYNC`.
- **Footer action:** "热重启（重载系统框架）" (`SOFT_REBOOT` with confirmation dialog).

- [ ] **Step 3: Integrate into `app/src/main/java/com/thermalhunter/ui/MainActivity.java`**

1. Under `sec_app_compat` in `buildToolsPage()`: place the new **「Root 隐身与体检」** card (`ic_shield`) FIRST, wired to `rootHideUi.open()`, with dynamic summary `toolHideDesc` refreshed in `refreshToolDescs()`.
2. Update `openCompatSheet()`:
   - Show residue status if `st.residueExists && !st.active` with a "清理残留文件" button.
   - When `CompatFix` is OFF, tapping Enable shows a confirmation dialog clearly warning that enabling sets SELinux to Permissive globally and adds a visible bind-mount to `/proc/self/mountinfo` (breaking banking/payment apps and Google Pay), recommending KernelSU `selinux_hide` instead.
3. Tighten `syncVpnHideConfig()` and `syncScreenshotConfig()` shell commands to `chown system:system` + `chmod 600` (matching `roothide.json`).
4. Add a helper `mergeVpnHidePkgs(Set<String> pkgs)` for `RootHideUi`'s 1-tap sync to VPN Hide.
5. In Settings → System (`sec_system`), add a **「热重启（软重启）」** button (`SOFT_REBOOT`) right above 「重启手机」 so hot reboot is always 1 tap away.

- [ ] **Step 4: Add all new UI and `r_*` root-token strings to all 8 `res/values*/strings.xml` files and write `StringsParityTest.java`**

- Add matching keys across `values`, `values-zh`, `values-b+zh+Hant`, `values-ja`, `values-ko`, `values-ru`, `values-de`, `values-fr`.
- Create `app/src/test/java/com/thermalhunter/core/StringsParityTest.java` asserting identical key sets and matching format specifiers (`%1$s`, `%1$d`, etc.) across all 8 `strings.xml` files.

- [ ] **Step 5: Run unit tests and compile to verify Task 5 passes independently**

Run: `./gradlew :app:testDebugUnitTest :app:compileDebugJavaWithJavac`
Expected: PASS (including `StringsParityTest`).

- [ ] **Step 6: Commit**

```bash
git add app/src/main/res app/src/main/java/com/thermalhunter/ui app/src/test/java/com/thermalhunter/core/StringsParityTest.java
git commit -m "Add RootHideUi, CompatFix warning, hot reboot button, and 8-locale strings"
```

---

### Task 6: Release `1.5.0` Version Bump, Documentation & Full End-to-End Artifact Verification

**Files:**
- Modify: `app/build.gradle` (`versionCode 22`, `versionName '1.5.0'`)
- Modify: `README.md`

**Interfaces:**
- Produces: signed/unsigned release APK `app/build/outputs/apk/release/app-release.apk` (embedding `assets/thermalhunter_hide.zip`) and standalone `app/build/outputs/ksu/ThermalHunter-Hide-1.5.0.zip`.

- [ ] **Step 1: Bump `versionCode` to `22` and `versionName` to `'1.5.0'` in `app/build.gradle`, and document Root Hiding & Diagnostics + Companion KSU Module + Hot Reboot in `README.md`**

- [ ] **Step 2: Run full end-to-end verification suite**

Run:
1. `sh ksu-module/test_module.sh`
2. `./gradlew :app:testDebugUnitTest :app:assembleRelease`
3. `unzip -l app/build/outputs/apk/release/app-release.apk | grep thermalhunter_hide.zip`
4. `unzip -l app/build/outputs/ksu/ThermalHunter-Hide-1.5.0.zip`
Expected: ALL shell tests, JVM unit tests, release APK build, embedded asset check, and standalone KSU module zip check PASS with 0 errors.

- [ ] **Step 3: Commit**

```bash
git add app/build.gradle README.md
git commit -m "Release 1.5.0: Root Hiding & Diagnostics Center + Companion KSU Module"
```
