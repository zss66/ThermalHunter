# ThermalHunter Root Hiding & Diagnostics Design

Date: 2026-12-29
Repo: `osaka:/root/android-root` (`ThermalHunter`, baseline `v1.4.2` / `5ddcc04`)
Target Environment: Android 10–16 (primary: iQOO Z10 Turbo+, Dimensity / GKI 6.6, OriginOS Android 15–16; App List Hiding requires Android 11+ / API 30+), KernelSU / KSU-Next / SukiSU + Zygisk + LSPosed 2.x

---

## 1. Intent & Why

Financial apps (banking, digital RMB / DCEP, payment, securities) crash immediately on launch on the user's rooted phone (KernelSU + Zygisk + LSPosed). Code review of ThermalHunter `v1.4.2` revealed three root causes on the ThermalHunter side:

1. **No real root hiding exists in ThermalHunter today.** The "App Compatibility" section only has `system_server` VPN hiding, screenshot `FLAG_SECURE` unlock, and `CompatFix`.
2. **`CompatFix` actively breaks root hiding when enabled.** It runs `su -M` to globally bind-mount `/data/local/tmp/thermalhunter_compat_enforce` (containing `"0\n"`, `chmod 644`) over `/sys/fs/selinux/enforce`. This exposes `SELinux = Permissive` globally to every app, inserts an obvious `f2fs/ext4 -> selinuxfs` bind-mount entry into `/proc/self/mountinfo`, breaks `statfs` magic checks, and leaves the world-readable file behind even after disabling.
3. **Key `system_server` & boot-level leaks remain unaddressed and undiagnosed.**
   - Installed root/Xposed/Shizuku/ThermalHunter packages are visible to financial apps unless hidden via HMA/HMAL.
   - USB/wireless debugging (`adb_enabled`, `adb_wifi_enabled`) and developer options (`development_settings_enabled`) are exposed to financial apps.
   - `HookEntry` VPN hiding strips `TRANSPORT_VPN` and `HttpProxy`, but leaves `LinkProperties.getInterfaceName()` (e.g. `tun0`) and routes exposed, and caches config changes for 30 seconds.
   - `Profiler.java` writes temporary sampling files into world-accessible `/data/local/tmp/thermalhunter_perf.{data,txt}`.
   - Unlocked bootloader read-only props (`ro.boot.verifiedbootstate`, `ro.boot.flash.locked`, `ro.boot.vbmeta.device_state`, etc.), accidental LSPosed scopes on financial apps, KSU `umount` misconfiguration, and missing SUSFS / TrickyStore coverage are invisible to the user.

This project turns ThermalHunter into a cohesive **non-invasive Root Hiding & Diagnostics suite** combining:
- **`system_server`-layer hiding + self-cleanup + live diagnostics** inside the ThermalHunter APK, and
- A **companion non-injecting KernelSU module (`thermalhunter_hide`)** bundled inside the APK (for 1-tap install/update) and published as a standalone flashable zip.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
1. **Eliminate self-inflicted leaks in ThermalHunter:**
   - Contain `CompatFix` with clear danger warnings and confirmation; delete `/data/local/tmp/thermalhunter_compat_enforce` on disable and optionally on boot.
   - Relocate `Profiler.java`'s temporary sampling files from `/data/local/tmp/` into `/data/system/thermalhunter/` (`0700`, owned by `system:system`).
   - Tighten permissions on ThermalHunter's config files (`/data/system/thermalhunter/*.json` owned by `system:system`, mode `0600` inside `0700` dir; KSU module state under `/data/adb/thermalhunter_hide`, mode `0700` owned by `root:root`).
2. **Add `system_server`-only hiding (zero injection into financial apps):**
   - Built-in **App List Hiding** (lightweight HMA, Android 11+ / API 30+) hiding root/Xposed/ThermalHunter/Shizuku/proxy packages from selected protected apps via `AppsFilterBase`/`AppsFilterImpl`/`AppsFilter` + UID lookup filtering.
   - **Debug / Developer Options Hiding** (`adb_enabled`, `adb_wifi_enabled`, `development_settings_enabled`, `adb_port`, `mock_location`) via `ContentProvider$Transport` interception of `SettingsProvider` inside `system_server`.
   - **Complete `system_server` VPN Hiding** by also sanitizing VPN interface names (`tun*`, `wg*`, `ppp*`, `utun*`, `tailscale*`, etc.) and stacked/route interfaces inside `LinkProperties`, and switching config reload from 30s blind TTL to `lastModified()` instant reload.
3. **Add a Root Hiding Diagnostics & 1-Tap Remediation Center in the App:**
   - Inspect live device state (SELinux & `mountinfo`, `CompatFix` residue, LSPosed scope leaks on protected apps, KSU/Zygisk/SUSFS/HMA/TrickyStore status, `ro.boot.*` / `ro.build.*` props, ADB/developer flags, exposed sensitive packages, companion KSU module status).
   - Provide actionable 1-tap fixes (clean `CompatFix`, remove financial apps from LSPosed scope DB, apply/enable prop spoofing, install/update companion KSU module, sync protected apps to TrickyStore `target.txt` if present, jump to pickers).
4. **Ship a Companion KernelSU Module (`thermalhunter_hide`):**
   - Pure POSIX shell (`post-fs-data.sh`, `service.sh`, `customize.sh`, `uninstall.sh`, `module.prop`) with bootloop protection.
   - Performs safe boot-time `resetprop -n` hardening, `CompatFix` residue cleanup, optional non-conflicting `ksu_susfs` ThermalHunter-path hiding, and optional TrickyStore `target.txt` sync.
   - Packaged automatically by Gradle into APK assets (`thermalhunter_hide.zip`) for 1-tap install from ThermalHunter UI, and uploaded as a standalone artifact in GitHub Actions.

### Non-Goals
- **No custom Zygisk C++/NDK native injection `.so` into financial apps.**
- **No direct binary mutation of KernelSU / KSU-Next / SukiSU `.allowlist` or profile files.**
- **No App List Hiding implementation for Android 10 (API 29).**
- **No TEE keybox provisioning or Play Integrity keybox cracking.** (We detect TrickyStore + keybox presence and optionally sync `target.txt`, nothing more.)
- **No kernel compilation or patching.** (We detect and leverage `ksu_susfs` if the user's kernel already includes SUSFS.)
- **No breaking of existing ThermalHunter features** (thermal monitor, KSU/LSP attribution, battery drain stats, Shizuku fallback mode, refresh-rate lock, screenshot unlock, floating overlay).

### Anti-Goals (Failure Conditions)
- **Never inject LSPosed or custom Zygisk code into financial apps.** Any approach that requires adding financial apps to LSPosed scope or mapping an extra `.so` into them makes packed financial apps crash faster.
- **Never crash `system_server` or cause a bootloop.** Every `system_server` hook must fail-open and swallow all `Throwable`s; `post-fs-data.sh` must have an automatic failed-boot circuit breaker.
- **Never filter system/root/shell callers (`uid < 10000`) or self-queries.**
- **Never break USB/wireless ADB for the user.** Hiding `adb_enabled`/`adb_wifi_enabled` must only spoof values returned to selected protected apps, never actually disable ADB.
- **Never actively double-filter alongside HMA/HMAL or overwrite existing HMA/HMAL/`susfs4ksu` configurations without clear user visibility.**

---

## 3. Constraints

- **Repo & Toolchain:** `osaka:/root/android-root`, Android Gradle Plugin `8.7.3`, Java 17 (`compileSdk 35`, `minSdk 29`, `targetSdk 35`), no Kotlin, no AndroidX/Jetpack dependencies (pure Android framework + custom programmatic UI in `Ui.java` / `Sheet.java`), `minifyEnabled false`.
- **Xposed API:** Dual entry (`ThermalHunterModule` libxposed API 101 + legacy `HookEntry`). `scope.list` MUST remain strictly `android` and `com.thermalhunter` — no new LSPosed scopes required.
- **Multi-language i18n:** All user-facing strings must be added to all 8 resource directories (`values`, `values-zh`, `values-b+zh+Hant`, `values-ja`, `values-ko`, `values-ru`, `values-de`, `values-fr`); root-process messages use `T.k(...)` tokens translated by `L.tr(...)`.
- **Shizuku Mode Graceful Degradation:** Non-root Shizuku mode (`Os.getuid() != 0`) must return clean unavailable errors for root-only hide commands (`HIDE_*`) without crashing.
- **Hot-Reboot First (Soft Reboot Compatibility):** The user requires **hot reboot (soft reboot: `setprop ctl.restart zygote` / restarting `system_server` + `zygote`)** rather than cold reboot during workflows. Therefore:
  - Every live fix (`HIDE_FIX_COMPAT_CLEAN`, `HIDE_FIX_KSU_FEATURE`, `HIDE_FIX_PROPS_NOW`, `HIDE_FIX_TRICKY_SYNC`, `HIDE_SAVE_CONFIG`) must take effect immediately without requiring a cold reboot.
  - `HIDE_MODULE_INSTALL` installs the KSU module via `ksud module install` AND immediately runs live-safe initialization (config dir, compat cleanup, `resetprop -n` if enabled, `ksu_susfs` if available, `target.txt` sync) so the user doesn't have to cold-reboot to benefit.
  - `RootHideUi` / `Actions` provides a **Hot Reboot (`SOFT_REBOOT`)** action (`setprop ctl.restart zygote`) wherever a framework reload is needed (e.g., after installing/updating ThermalHunter's `system_server` hook or cleaning LSPosed scopes).
- **Build & Release:** CI runs on GitHub Actions `ubuntu-latest` (`.github/workflows/build-apk.yml`), which builds the release APK and (after this change) also builds and publishes `ThermalHunter-Hide-<version>.zip`. Local verification can run pure-JVM tests or Android SDK builds where available.

---

## 4. Approaches Considered

### Approach A (Chosen): `system_server` Non-Injecting Hiding + Non-Injecting Companion KSU Module + Diagnostics Center
- **What it is:** Keep zero injection inside financial app processes. Do App List Hiding, Debug/Dev Options Hiding, and complete VPN Hiding entirely inside `system_server` (already in ThermalHunter's LSPosed scope). Pair it with a pure-shell KernelSU companion module (`thermalhunter_hide`) handling early-boot `resetprop -n`, residue cleanup, and optional SUSFS/TrickyStore integration. Tie everything together in a live Diagnostics & 1-Tap Fix screen in ThermalHunter.
- **Trade-offs:** Zero extra `/proc/self/maps` or native hook traces inside financial apps; zero conflict with Zygisk Next / ReZygisk / TrickyStore / SUSFS; works across Android 11–16 (and Android 10 for debug/VPN/KSU module) with defensive reflection. Cannot spoof raw kernel syscalls (`svc`) inside an app without a SUSFS-enabled kernel, and cannot supply a TEE keybox (relies on TrickyStore for Strong Integrity).

### Approach B (Rejected): Custom Zygisk C++/NDK Native Hook Module Injected into Financial Apps
- **What it is:** Everything in Approach A, plus a custom Zygisk `.so` injected into financial apps to hook libc (`openat`, `stat`, `read`, `getifaddrs`, `__system_property_get`) for per-app file/mount/`enforce`/`tun0` spoofing.
- **Why rejected:** Domestic financial packers (SecNeo/梆梆, iJiami/爱加密, Legu, Ali) use direct inline `svc` syscalls that bypass libc hooks and actively scan `/proc/self/maps` for anonymous executable regions and PLT/GOT/inline hooks. Adding a custom Zygisk `.so` frequently worsens crashes and increases cross-OEM/Android-version fragility.

The user explicitly selected **Approach A**.

---

## 5. Architecture & Detailed Design

### 5.1 Engineering Calls Made During Design Review

The following four architectural calls are settled explicitly in this design (marked as our calls for user review):

1. **KernelSU `umount` & Native Features (`ksud feature` CLI-only, no binary mutation):** Because KernelSU, KSU-Next, and SukiSU store per-app root allowlists in fork-specific binary files, ThermalHunter will **never** parse or mutate KSU binary allowlist files directly. However, KernelSU 3.x exposes an official `ksud feature` CLI (`get`/`set`/`list`/`save`) for kernel features including `kernel_umount` (ID=1) and `selinux_hide` (ID=4 — kernel-native `/sys/fs/selinux` sanitization without dirty bind-mounts!). `HIDE_DIAG` inspects `ksud feature list` read-only and offers safe 1-tap `ksud feature set` fixes when supported, plus manual KSU Manager guidance for per-app profiles and root grants.
2. **Relocating `Profiler.java` Temp Files & `SUSFS_AUTO` Coexistence:** Rather than trying to hide `/data/local/tmp/thermalhunter_perf.{data,txt}` with `ksu_susfs add_sus_path` (which breaks on delete+recreate), `Profiler.java` moves its temporary files into `/data/system/thermalhunter/` (`0700`, `system:system`). `SUSFS_AUTO` runs in `service.sh` (post-boot), stays strictly scoped to ThermalHunter's own paths (using `add_sus_path_loop` when supported, fallback `add_sus_path`), and coexists cleanly when `susfs4ksu` is active without touching `susfs4ksu`'s own configuration or global toggles.
3. **App List Hiding Scoped to Android 11+ (API 30+):** `AppsFilter` was introduced in Android 11. On Android 10 (API 29), `hookAppListHide` is skipped cleanly, the UI marks the toggle as requiring Android 11+, and `HIDE_DIAG` reports `warn` rather than false `ok` (unless external HMA/HMAL is active).
4. **Always-Registered Early-Return No-Op Hook for HMA/HMAL Coexistence:** `hookAppListHide` registers unconditionally at `system_server` startup (on API 30+) with an O(1) early-return when `appListHide == false`, preserving uniform ~1.5s live toggling without requiring a reboot. When HMA/HMAL is detected on first config creation, `appListHide` defaults to `false`; if both HMA/HMAL and ThermalHunter `appListHide` are enabled simultaneously, `HIDE_DIAG` flags a conflict warning (`warn`).
5. **ThermalHunter Self-Scope Leak & Zygisk Next (`znctl`) Diagnostics (from live device verification on V2507A / Android 16):** Live tombstone forensics confirmed that stale third-party apps left in `com.thermalhunter`'s own LSPosed scope (from pre-1.2.9 VPN hide) cause LSPosed to inject `arm64-v8a.so` + `libzygisk.so` directly into banking apps (`com.android.bankabc` crashing at `0x79c`). Therefore, `lsp_scope_leak` always flags ANY third-party app in `com.thermalhunter`'s own LSPosed scope in addition to protected apps in any enabled LSPosed module's scope, and `ksu_zygisk_stack` also inspects `znctl status` (`enforce_denylist`, `memory_type`, `zygote_blacklist`) when Zygisk Next is installed.

### 5.2 Unified Configuration & Storage Layout

Two strictly separated config stores, matching Linux/SELinux privilege boundaries:

1. **`/data/system/thermalhunter/`** (owned by `system:system`, dir `0700`, config files `0600` owned by `system:system`):
   - `stats.json` (existing, written by `system_server`)
   - `perf.data`, `perf.txt` (relocated from `/data/local/tmp/thermalhunter_perf.{data,txt}` by `Profiler.java`, cleaned up in `finally`)
   - `vpnhide.json` (existing): JSON array of package names (upgraded to `chown system:system` + `chmod 600`).
   - `screenshot.json` (existing): JSON array of package names (upgraded to `chown system:system` + `chmod 600`).
   - `roothide.json` (NEW):
     ```json
     {
       "version": 1,
       "appListHide": true,
       "debugHide": true,
       "targets": ["com.icbc", "cn.gov.pbc.dcep"],
       "hiddenPkgs": ["com.thermalhunter", "me.weishu.kernelsu", "org.lsposed.manager"]
     }
     ```
   - Writing path: Root backend (`RootHide.java` via `RootMain`) writes atomically (`tmp` -> `chown system:system` -> `chmod 600` -> `renameTo`).

2. **`/data/adb/thermalhunter_hide/`** (owned by `root:root`, dir `0700`, files `0600`):
   - `config.conf` (POSIX `KEY=VALUE`, parsed strictly line-by-line via `grep`/`cut` — never `source`d):
     ```sh
     PROP_SPOOF=1
     SPOOF_DEBUG_PROPS=0
     CLEAN_COMPAT_RESIDUE=1
     SUSFS_AUTO=1
     TRICKY_SYNC=0
     ```
   - `targets.list`: one package name per line (synced from protected app list).
   - `status.json`: written by `post-fs-data.sh` and updated by `service.sh` at boot:
     ```json
     {
       "moduleVersionCode": 1,
       "safeMode": false,
       "bootTime": 1735430400,
       "postFsRan": true,
       "serviceRan": true,
       "propsModified": ["ro.boot.verifiedbootstate", "ro.boot.flash.locked"],
       "compatCleaned": true,
       "susfsDetected": false,
       "susfs4ksuActive": false,
       "susfsApplied": 0,
       "trickySynced": 0
     }
     ```

### 5.3 `system_server` Hooks (`app/src/main/java/com/thermalhunter/xposed/HookEntry.java`)

All hooks remain strictly under `"android"` (`system_server`) scope in `HookEntry.install(pkg, cl)`. Every hook catches and swallows `Throwable`. Pure matching/filtering decisions are factored into a testable helper class `com.thermalhunter.xposed.RootHidePolicy` (no Android/Xposed runtime required in unit tests).

#### 5.3.1 Fast Config Reloading (mtime Cache)
Replace the fixed 30-second blind TTL for `vpnhide.json`, `screenshot.json`, and new `roothide.json`:
- Track `(lastCheckElapsed, lastFileMtime, lastPkgListMtime)`.
- Check `File.lastModified()` at most once every `1_500ms` (initialized to `-30_000L` so early boot loads immediately).
- Only re-parse JSON and `/data/system/packages.list` when the config file mtime or `/data/system/packages.list` mtime actually changed.
- Result: Changes made in ThermalHunter UI take effect within ~1.5s without waiting 30s and with near-zero steady-state overhead.

#### 5.3.2 App List Hiding (`hookAppListHide(ClassLoader cl)`, Android 11+ / API 30+)
- Gate on `android.os.Build.VERSION.SDK_INT >= 30`; skip cleanly on Android 10.
- **Primary hook — `AppsFilter`:**
  - Resolve class in order:
    1. `com.android.server.pm.AppsFilterBase` (Android 13–16)
    2. `com.android.server.pm.AppsFilterImpl` (only if it declares its own `shouldFilterApplication` override not inherited from `AppsFilterBase`)
    3. `com.android.server.pm.AppsFilter` (Android 11–12)
  - Hook `shouldFilterApplication` (`beforeHookedMethod`):
    1. Load volatile snapshot `RootHideState st = rootHideState();` if `!st.appListHide || st.targetAppIds.isEmpty() || st.hiddenPkgs.isEmpty()` -> return (O(1) no-op when disabled or HMA is used instead).
    2. Locate `callingUid` (`int`): scan `param.args` for the first `Integer` (index 1 on Android 13–16 where arg 0 is `Computer`, index 0 on Android 11–12).
    3. Guard: `if (callingUid < 10000) return;` (never filter `root`, `system`, `phone`, `shell`, etc.).
    4. `int callerAppId = callingUid % 100000;`
    5. `if (!st.targetAppIds.contains(callerAppId)) return;`
    6. Locate `targetPkgSetting`: the argument object exposing `getPackageName()` (index 3 on Android 13–16, index 2 on Android 11–12, with defensive scan fallback and field `name`/`mName` fallback).
    7. Extract `String targetPkg`. If null or empty -> return.
    8. Self-query guard: extract `targetAppId` via `getAppId()` (or `appId` field); if `targetAppId == callerAppId` -> return.
    9. Core-system guard: never filter `"android"` or `"system"`.
    10. If `st.hiddenPkgs.contains(targetPkg)` -> `param.setResult(Boolean.TRUE);` (returns before AOSP's `QUERY_ALL_PACKAGES` / `mForceQueryable` exemptions).
- **Secondary hook — UID lookup leaks (`ComputerEngine` / `PackageManagerService`):**
  - Resolve `com.android.server.pm.ComputerEngine` (Android 13–16), fallback `com.android.server.pm.PackageManagerService` (Android 11–12).
  - Hook `getPackagesForUid(int uid)` (`afterHookedMethod`):
    - Check `Binder.getCallingUid()`: if `>= 10000` and `callerAppId` in `st.targetAppIds` and `(uid % 100000) != callerAppId`:
    - Filter out any element in `st.hiddenPkgs` from returned `String[]` (allocating a new array; returning `null` if empty).
  - Hook `getNameForUid(int uid)` (`afterHookedMethod`):
    - Same caller/self guard; if returned `String` matches any package in `st.hiddenPkgs` (exact match or starts with `pkg + ":"`), `param.setResult(null)`.
  - Hook `getNamesForUids(int[] uids)` (`afterHookedMethod`):
    - Same caller guard; clone returned `String[]` and null out entries whose uid is non-self and matches `st.hiddenPkgs`.

#### 5.3.3 Debug & Developer Options Hiding (`hookSettingsDebugHide(ClassLoader cl)`)
- **Hook target:** `android.content.ContentProvider$Transport` (always in bootclasspath inside `system_server`, requires no extra LSPosed scope).
- **Hidden keys & spoofed values (`RootHidePolicy.spoofSetting(table, key)`):**
  - `GET_global`:
    - `"adb_enabled"` -> `"0"`
    - `"adb_wifi_enabled"` -> `"0"`
    - `"development_settings_enabled"` -> `"0"`
    - `"adb_port"` -> `"-1"`
  - `GET_secure`:
    - `"development_settings_enabled"` -> `"0"`
    - `"adb_enabled"` -> `"0"`
    - `"mock_location"` -> `"0"`
- **Interception in `Transport.call(...)` (`afterHookedMethod`):**
  1. Fast check: `RootHideState st = rootHideState(); if (!st.debugHide || st.targetAppIds.isEmpty()) return;`
  2. Extract `authority`, `method`, `arg` from `param.args` (supporting both Android 10–11 `(String callingPkg, String authority, String method, String arg, Bundle extras)` and Android 12–16 `(AttributionSource, String authority, String method, String arg, Bundle extras)`).
  3. If `!"settings".equals(authority)` or key is not in the spoof map -> return immediately.
  4. `int callingUid = Binder.getCallingUid(); if (callingUid < 10000) return;`
  5. `if (!st.targetAppIds.contains(callingUid % 100000)) return;`
  6. Replace result with a fresh `Bundle` containing `putString("value", spoofedVal)` (deliberately omitting `_generation` / `_generation_index` / `_generation_key` so `Settings.NameValueCache` uses `"0"` without binding to the real `MemoryIntArray` slot).
- **Fallback `Transport.query(...)` (`afterHookedMethod`):**
  - Only when `Uri` has authority `"settings"` and path matches `/(global|secure)/(adb_enabled|adb_wifi_enabled|development_settings_enabled|mock_location|adb_port)` for a `targetAppId` caller: replace cursor with a 1-row `MatrixCursor` returning `spoofedVal`.

#### 5.3.4 VPN Hiding Completion (`hookProxyHide` enhancement in `HookEntry.java`)
- In both `getLinkProperties` and `linkPropertiesRestrictedForCallerPermissions`:
  - Existing logic clears `HttpProxy`.
  - Enhance to ALSO inspect `String iface = (String) callMethod(lp, "getInterfaceName")`:
    - If `RootHidePolicy.isVpnInterface(iface)` (matches prefixes `"tun"`, `"utun"`, `"ppp"`, `"pptp"`, `"wg"`, `"tailscale"`, `"clash"`, `"sing"`, `"meta"`, `"mihomo"` case-insensitively):
      - Clone `LinkProperties`.
      - Clear `HttpProxy` (`setHttpProxy(null)`).
      - Replace `interfaceName` via `setInterfaceName("wlan0")`.
      - Sanitize stacked links (`getStackedLinks()`) if any expose VPN interface names, and sanitize cloned routes' interface names where supported via reflection (fail-safe: swallow exceptions on OEM/API variations).
- Keep all existing `NetworkCapabilities` and `NetworkInfo` hooks intact.

### 5.4 `CompatFix` Containment (`app/src/main/java/com/thermalhunter/ui/CompatFix.java`)

- Keep the manual toggle for rare legacy SecNeo/梆梆 testing, **default OFF**, with three mandatory safety fixes:
  1. **Clean up residue on disable:** `set(false)` runs `umount /sys/fs/selinux/enforce 2>/dev/null; umount /sys/fs/selinux/enforce 2>/dev/null; rm -f /data/local/tmp/thermalhunter_compat_enforce`.
  2. **Status detects residue too:** `Status` tracks `active` (mounted & reads `0`) AND `residueExists` (`SRC` file exists on disk even when unmounted), so Diagnostics flags both.
  3. **Explicit danger warning + confirmation dialog before enabling:** Clearly warns that enabling makes SELinux look Permissive globally and pollutes `/proc/self/mountinfo`, which breaks most banking/payment apps.

### 5.5 Root Backend Diagnostics & Orchestration (`app/src/main/java/com/thermalhunter/root/RootHide.java`)

New `RootHide` class wired into `RootMain.java` (gated under `needsRoot(cmd)` for `HIDE_*` commands):

#### Commands in `RootMain.java`
| Command | Purpose |
|---|---|
| `HIDE_DIAG` | Run full read-only diagnostics and return structured JSON (`summary`, `checks[]`, `config`, `module`, `detectedSensitivePkgs[]`, `leakedLspScopes[]`). |
| `HIDE_GET_CONFIG` | Read `/data/system/thermalhunter/roothide.json` and `/data/adb/thermalhunter_hide/{config.conf,targets.list}` (creating HMA-aware defaults in memory if absent). |
| `HIDE_SAVE_CONFIG <base64-json>` | Atomically save `roothide.json` (mode `0600`, `system:system`) + sync `config.conf` & `targets.list` under `/data/adb/thermalhunter_hide/` (mode `0600`, `root:root`). |
| `HIDE_FIX_COMPAT_CLEAN` | Immediately `umount` `/sys/fs/selinux/enforce` via global mount namespace (`nsenter -t 1 -m` / `su -M`) and `rm -f /data/local/tmp/thermalhunter_compat_enforce`. |
| `HIDE_FIX_LSP_SCOPES <base64-json-pkgs>` | Remove specified protected package names from all enabled LSPosed modules' scope in `/data/adb/lspd/config/modules_config.db` (skipping `system`/`android`/`com.thermalhunter`), invalidate `LspModules` cache, and report reboot required. |
| `HIDE_FIX_PROPS_NOW` | Immediately apply safe `resetprop -n` fixes for mismatched boot/build props AND enable `PROP_SPOOF=1` in `config.conf` for persistence. |
| `HIDE_FIX_TRICKY_SYNC` | Append protected package names (and core Google Pay / GMS packages `com.google.android.gms!`, `com.google.android.gsf!`, `com.android.vending!`, `com.google.android.apps.walletnfcrel` when installed) into `/data/adb/tricky_store/target.txt` (idempotent, preserving existing entries and `!`/`?` suffixes). |
| `HIDE_FIX_TRICKY_ENABLE` | Re-enable an installed-but-disabled `tricky_store` module via `ksud module enable tricky_store` (fallback removing `/data/adb/modules/tricky_store/disable`). |
| `HIDE_FIX_KSU_FEATURE <name> <0\|1>` | Safely toggle a supported official KernelSU 3.x kernel feature (`selinux_hide`, `kernel_umount`) via `/data/adb/ksud feature set <name> <val> && /data/adb/ksud feature save`. |
| `HIDE_MODULE_INSTALL <zip-path>` | Install/update the bundled `thermalhunter_hide.zip` using `/data/adb/ksud module install <zip>` (fallback: `magisk --install-module <zip>` or `/data/adb/apd module install <zip>`), preserving existing `/data/adb/thermalhunter_hide/config.conf` & `targets.list`, and immediately applying live-safe actions without requiring a cold reboot. |
| `SOFT_REBOOT` | Perform a hot/soft reboot (`setprop ctl.restart zygote`) to reload `system_server` hooks without cold-booting the kernel. |

#### Diagnostic Checks Performed by `HIDE_DIAG`
Each check returns `{ id, level: "ok"|"warn"|"bad", title, detail, fixAction, fixLabel }`:
1. **`selinux_compat`**:
   - Reads `/sys/fs/selinux/enforce`, checks `/proc/1/mountinfo` & `/proc/self/mountinfo` for `/sys/fs/selinux/enforce` or `thermalhunter_compat_enforce`, checks existence of `/data/local/tmp/thermalhunter_compat_enforce`, and checks `ksud feature get selinux_hide` (when available).
   - `bad` if `enforce != "1"` or bind-mounted; `warn` if residue file exists or KSU `selinux_hide` is available but disabled; `ok` otherwise. Fix: `HIDE_FIX_COMPAT_CLEAN` (or `HIDE_FIX_KSU_FEATURE selinux_hide 1` when CompatFix is clean and KSU `selinux_hide` is supported & disabled).
2. **`mount_anomalies`**:
   - Scans `/proc/1/mountinfo` for suspicious mounts visible globally (e.g., `/data/local/tmp` bind mounts, unexpected `magisk`/`debug_ramdisk`/`ksu` mounts). Reports count & examples.
3. **`lsp_scope_leak`**:
   - Queries `LspModules.get()`. Flags:
     - ANY package in `targets` appearing in ANY enabled LSPosed module's `scopes`, **AND**
     - ANY third-party package (other than `system`/`android`/`com.thermalhunter`) left in `com.thermalhunter`'s own LSPosed scope (legacy pre-1.2.9 residue that causes LSPosed to inject `.so` directly into banking apps).
   - `bad` if > 0 matches (lists which module injects which app). Fix: `HIDE_FIX_LSP_SCOPES`.
4. **`ksu_zygisk_stack`**:
   - Detects Root impl (`KernelSU`/`KSU-Next`/`SukiSU`/`APatch`/`Magisk`), KSU version (`ksud --version`), `ksud feature list` (`kernel_umount`, `selinux_hide`), Zygisk module (`zygisksu` / `rezygisk` / `zygisk_lsposed` / `shamiko` / `nohello`), Zygisk Next runtime settings via `znctl status` (`enforce_denylist`, `memory_type`, `zygote_blacklist`), SUSFS (`ksu_susfs` binary + `susfs4ksu` module), and companion module `thermalhunter_hide` (installed, enabled, versionCode vs bundled, `status.json` boot result).
   - Flags `bad` if companion module is missing or in `safeMode`, or if `kernel_umount` is disabled; `warn` if companion module is outdated or Zygisk Next `memory_type` is default / `enforce_denylist` is disabled, and includes explicit manual KSU Manager guidance for per-app umount & root grants. Fix: `HIDE_MODULE_INSTALL` (or `HIDE_FIX_KSU_FEATURE kernel_umount 1`).
5. **`boot_props`**:
   - Reads `getprop` for `ro.boot.verifiedbootstate`, `ro.boot.flash.locked`, `ro.boot.vbmeta.device_state`, `ro.boot.veritymode`, `ro.build.tags`, `ro.debuggable`, `ro.secure`.
   - `bad` if any of `verifiedbootstate != green`, `flash.locked == 0`, `vbmeta.device_state == unlocked`, `build.tags == test-keys`; `warn` if `ro.debuggable == 1`. Fix: `HIDE_FIX_PROPS_NOW`.
6. **`debug_settings`**:
   - Reads `settings get global adb_enabled`, `adb_wifi_enabled`, `development_settings_enabled`.
   - If any is `1`: `ok` if ThermalHunter `debugHide` is ON, `HookEntry` is active, and `targets` is non-empty; else `warn`/`bad` explaining ADB/wireless debugging is visible to financial apps.
7. **`applist_exposure`**:
   - Scans installed packages for known root/Xposed/Shizuku/proxy packages + any APK with `xposedmodule` metadata (always includes `com.thermalhunter`).
   - Checks Android SDK level (`>= 30`), whether `HMA`/`HMAL` (`com.tsng.hidemyapplist`, `org.frknkrc44.hma_oss`, KSU module `hma*`) is active, and whether ThermalHunter `appListHide` is ON.
   - On Android 10 (API 29) without HMA: `warn` ("Android 11+ required"). On Android 11+: `bad` if neither hides them; `warn` if BOTH HMA and ThermalHunter `appListHide` are ON simultaneously or if `targets` is empty; `ok` if cleanly covered.
8. **`trickystore`**:
   - Checks `/data/adb/modules/tricky_store` (installed vs disabled), `/data/adb/tricky_store/keybox.xml`, `/data/adb/tricky_store/security_patch.txt` vs `ro.build.version.security_patch`, and `/data/adb/tricky_store/target.txt` (covering both `targets` and installed Google Pay / GMS packages `com.google.android.gms`, `com.google.android.gsf`, `com.android.vending`, `com.google.android.apps.walletnfcrel`).
   - `bad` if `tricky_store` is installed but **disabled** (Fix: `HIDE_FIX_TRICKY_ENABLE`) or `keybox.xml` is missing; `warn` if protected/Google Pay packages are missing from `target.txt` (Fix: `HIDE_FIX_TRICKY_SYNC`), if `security_patch.txt` lags behind system security patch, or if TrickyStore is not installed; `ok` if enabled + keybox present + targets covered.
9. **`vpn_status`**:
   - Checks if a `tun*`/`wg*` interface is currently up (`/sys/class/net`) while protected financial apps are not in `vpnhide.json` -> `warn` with link to VPN Hide picker.

### 5.6 Companion KernelSU Module (`ksu-module/`)

Directory layout in repo (`osaka:/root/android-root/ksu-module/`):
```
ksu-module/
├── META-INF/com/google/android/
│   ├── update-binary
│   └── updater-script
├── module.prop
├── customize.sh
├── post-fs-data.sh
├── service.sh
└── uninstall.sh
```

#### Bootloop Protection (Circuit Breaker)
- In `post-fs-data.sh`:
  - Checks `/data/adb/thermalhunter_hide/.booting`.
  - If present (previous boot never reached `sys.boot_completed=1`), writes `safeMode: true` to `status.json`, touches `$MODDIR/disable`, removes `.booting`, and exits `0` immediately.
  - Otherwise touches `.booting` before making any changes.
- In `service.sh`:
  - Waits for `sys.boot_completed=1` (bounded loop up to 120s), then removes `.booting`.

#### `post-fs-data.sh` (Early Boot, Pre-Zygote)
1. Reads `/data/adb/thermalhunter_hide/config.conf` via safe line-by-line `grep`/`cut` (never `source`d).
2. If `CLEAN_COMPAT_RESIDUE=1`: `rm -f /data/local/tmp/thermalhunter_compat_enforce`.
3. If `PROP_SPOOF=1`: locates `resetprop` (`/data/adb/ksu/bin/resetprop`, `/data/adb/magisk/resetprop`, or PATH) and applies `resetprop -n` ONLY when current value is exposed:
   - `ro.boot.verifiedbootstate` -> `green`
   - `ro.boot.flash.locked` -> `1`
   - `ro.boot.vbmeta.device_state` -> `locked`
   - `ro.boot.veritymode` -> `enforcing`
   - `ro.boot.warranty_bit` -> `0` (only if property exists and != `0`)
   - `ro.warranty_bit` -> `0` (only if property exists and != `0`)
   - `ro.build.tags` -> `release-keys` (only if `test-keys`)
   - `ro.build.type` -> `user` (only if `userdebug`/`eng`)
   - Only if `SPOOF_DEBUG_PROPS=1`: `ro.debuggable` -> `0`, `ro.secure` -> `1`.
4. Records initial `status.json`.

#### `service.sh` (Post-Boot)
1. Waits until `getprop sys.boot_completed` == `1`, clears `.booting`.
2. If `SUSFS_AUTO=1` and `ksu_susfs` binary exists (`/data/adb/ksu/bin/ksu_susfs` or PATH):
   - Detects whether `susfs4ksu` module is installed & active (for status reporting only — never touches `susfs4ksu`'s own config or global toggles).
   - Strictly registers ThermalHunter's own paths (`/data/system/thermalhunter`, plus `/data/local/tmp/thermalhunter_compat_enforce` only if present), preferring `add_sus_path_loop` when supported by the installed `ksu_susfs` version and falling back to `add_sus_path`.
3. If `TRICKY_SYNC=1` and `/data/adb/tricky_store` directory exists: appends missing package names from `targets.list` to `/data/adb/tricky_store/target.txt` (preserving existing lines and `!`/`?` suffixes).
4. Updates `status.json` with `serviceRan: true` and final metrics (`susfsDetected`, `susfs4ksuActive`, `susfsApplied`, `trickySynced`).

#### `customize.sh` & `uninstall.sh`
- `customize.sh`: initializes `/data/adb/thermalhunter_hide/` (`chmod 700`), creates default `config.conf` only if absent (preserving user settings on upgrade), sets `0755` on scripts.
- `uninstall.sh`: cleans up `/data/adb/thermalhunter_hide/.booting` and `status.json` (and removes `/data/adb/thermalhunter_hide` on full uninstall).

### 5.7 App UI Integration (`MainActivity.java` & new `RootHideUi.java`)

In **Tools Tab (`MainActivity.java` → `buildToolsPage()`)**, under 「应用兼容」 (`sec_app_compat`):
1. **New top card:「Root 隐身与体检」** (`ic_shield`, dynamic status summary: e.g. `发现 3 项泄露 · 点击修复` or `已保护 6 个应用 · 状态良好`):
   Opens `RootHideUi` sheet containing 3 clean sections:
   - **体检结果（Diagnostics）**：Status banner + refresh button + list of check cards with color dot (green/amber/red), explanation, and inline 1-tap fix button where applicable.
   - **隐身保护设置（System-Server Hiding）**：
     - 「选择受保护的应用」（financial/banking apps picker, reusing `AppPicker.java`)
     - Switch: 「隐藏敏感应用列表（内置轻量 HMA）」（Android 11+；disabled with note on Android 10）+ sub-link「管理要隐藏的敏感应用（已自动识别 N 个）」
     - Switch: 「对受保护应用隐藏 ADB / 开发者选项」
     - Action: 「同步受保护应用到 VPN 隐身名单」
   - **配套 KSU 模块（`thermalhunter_hide`）**：
     - Shows installed status & version vs bundled version + boot `status.json` summary.
     - Button: 「一键安装 / 更新配套 KSU 模块」（extracts bundled `assets/thermalhunter_hide.zip` to app cache, invokes `HIDE_MODULE_INSTALL`, prompts reboot).
     - Switches for `config.conf`:
       - 开机自动修正 Bootloader 属性 (`PROP_SPOOF`)
       - 同步修正 `ro.debuggable` (`SPOOF_DEBUG_PROPS`, default OFF with warning note)
       - 开机清理 CompatFix 残留 (`CLEAN_COMPAT_RESIDUE`)
       - SUSFS 自动隐藏热源猎手路径 (`SUSFS_AUTO`)
       - 同步受保护名单到 TrickyStore (`TRICKY_SYNC`)
2. **Existing cards kept underneath:**
   - **VPN 隐身** (now also hides `LinkProperties` VPN interface names & reloads immediately)
   - **加固应用兼容修复** (now warns clearly about global SELinux Permissive + `mountinfo` risk, requires confirmation to enable, and deletes residue file on disable)
   - **截图限制解除** (reloads immediately via mtime)

### 5.8 Gradle & CI Packaging

- `app/build.gradle`:
  - Add a `packageKsuModule` Gradle `Zip` task that zips `../ksu-module/` (injecting `version` & `versionCode` matching `android.defaultConfig`) into `build/generated/ksu-assets/thermalhunter_hide.zip` and registers `build/generated/ksu-assets` as an asset source directory (no binary `.zip` checked into git).
  - Also copy `thermalhunter_hide.zip` to `app/build/outputs/ksu/ThermalHunter-Hide-<version>.zip` for release publishing.
- `.github/workflows/build-apk.yml`:
  - Upload and publish both `ThermalHunter-<version>-<sha>.apk` AND `ThermalHunter-Hide-<version>-<sha>.zip` in GitHub Actions artifacts and GitHub Releases.

---

## 6. Verification Plan

1. **JVM Unit Tests (`app/src/test/java/com/thermalhunter/...`):**
   - `RootHidePolicy` filtering rules: `uid < 10000` bypass, self-query bypass, core system pkg bypass, target matching, hidden pkg matching, `getNameForUid` `pkg:uid` matching, VPN interface name detection, debug setting key spoofing.
   - Config JSON / `config.conf` serialization & safe parsing (rejecting shell metacharacters, idempotent TrickyStore `target.txt` merging preserving `!`/`?`).
   - `HIDE_DIAG` parsing logic (`mountinfo` anomaly detection, prop evaluator, LSPosed scope leak detection).
2. **Shell Script Static & Behavioral Verification:**
   - `sh -n` syntax check on all scripts in `ksu-module/` (`customize.sh`, `post-fs-data.sh`, `service.sh`, `uninstall.sh`, `update-binary`).
   - Automated shell test running `post-fs-data.sh` & `service.sh` in a temp sandbox verifying bootloop circuit breaker, `config.conf` safe parsing, `resetprop -n` arguments, `ksu_susfs` fallback, and `target.txt` sync.
3. **Android Build & Resource Check:**
   - Automated check that all 8 `strings.xml` files have 100% matching string keys and valid format specifiers.
   - Full `./gradlew :app:testDebugUnitTest :app:assembleRelease` (or CI build verification).
4. **Live Device Verification (once user's Osaka SSH/ADB tunnel is authorized):**
   - Run pre-fix live diagnostics & crash `logcat` on the user's phone, then install updated APK + `thermalhunter_hide.zip`, reboot, re-run `HIDE_DIAG`, and verify financial apps launch cleanly with zero `system_server` errors in LSPosed log.

---

## 7. What Is Left to the Builder

- Exact visual layout details (spacing, icons, card styling) following existing `Ui.java` and `Sheet.java` conventions.
- Exact wording of new UI strings across all 8 `res/values*/strings.xml` locales (matching existing concise tone).
- Internal decomposition of helper classes (`RootHidePolicy.java`, `RootHide.java`, `RootHideUi.java`) and exact unit test cases beyond the core invariants listed above.
- Handling minor OEM reflection variants on `AppsFilterBase` / `ComputerEngine` / `LinkProperties` / `SettingsProvider` (always failing open with `try/catch (Throwable)`).
