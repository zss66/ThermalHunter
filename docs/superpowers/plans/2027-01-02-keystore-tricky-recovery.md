# Keystore Recovery & TrickyStore Runaway-Daemon Guard Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Integrate runaway `tricky_store` daemon detection/cleanup, `keystore2` SuperKey lock detection + live Lockdown-unlock recovery, and pre-soft-reboot daemon cleanup into ThermalHunter (`v1.5.6`).

**Architecture:** Pure JDK 17 parsers and evaluators live in `RootHidePolicy.java` (100% JVM unit-tested). Runtime `/proc` scanning, targeted `SIGKILL`, streaming `logcat` parsing, stamp persistence, Lockdown/sleep trigger, and `HIDE_FIX_TRICKY_CLEAN` / `HIDE_FIX_KEYSTORE_RECOVER` live in `RootHide.java`, with pre-soft-reboot cleanup hooked into `Actions.softReboot()`. `RootHideUi.java` and `MainActivity.java` add the confirmation prompt and `onResume` auto-refresh, plus full 8-locale string parity and updated `README.md`.

**Tech Stack:** Java 17 (Android SDK 35), JUnit 4, Gradle (`:app:testDebugUnitTest`, `:app:assembleRelease`), POSIX sh (`ksu-module/test_module.sh`).

**Spec:** `docs/superpowers/specs/2027-01-02-keystore-tricky-recovery-design.md`

## Global Constraints

- Zero cold reboot; never signal `pid <= 1`, own PID, `zygote*`, `system_server`, `keystore2`, or `zn-zygisk-companion64`.
- Zero app injection into third-party / banking apps.
- Every `T.k("r_...")` token in `com.thermalhunter.root.*` must exist in all 8 `values*/strings.xml` files and use `%N$s` placeholders only (`StringsParityTest`).
- Never pollute `keystore2` database with synthetic probe keys.

## Review Focus

1. `zn-zygisk-companion64 tricky_store` must never be classified as a runaway `tricky_store` daemon or killed by cleanup.
2. Normal single-boot `AlwaysStrong` has 2 `service.sh` subshells (`watchdog` + `hourly`), so `serviceCount == 2` with 1 `supervisor` and 1 `TEESimulator` must NOT false-alarm as runaway.
3. `/proc/<pid>/stat` process comm containing spaces or parentheses (e.g. `(binder:29806_2)` or `(a (b))`) must parse field 22 (`starttime`) using `lastIndexOf(')')`.
4. After `keystore2` crashes and the user unlocks with PIN/password, `keystore_health` must immediately return `ok` AND stay `ok` after logcat rotates (via `<pid>:<startTicks>` stamp), while catching a subsequent crash (new PID/startTicks).
5. `HIDE_FIX_KEYSTORE_RECOVER` must flush its JSON response before sleeping the screen and gracefully ignore `require-strong-auth` failure on older Android releases.

---

### Task 1: Pure Policy Evaluators & Unit Tests (`RootHidePolicy`)

**Files:**
- Modify: `app/src/main/java/com/thermalhunter/core/RootHidePolicy.java`
- Modify: `app/src/test/java/com/thermalhunter/core/RootHidePolicyTest.java`

**Interfaces:**
- Produces in `RootHidePolicy`:
  - `public static String classifyTrickyProc(String cmdline)` -> `"service"`, `"supervisor"`, `"daemon"`, `"teesim"`, `"inject"`, `"logcat_cleanup"`, or `null`
  - `public static final class TrickyProcEval` (`serviceCount`, `supervisorCount`, `daemonCount`, `teesimCount`, `injectCount`, `logcatCleanupCount`, `total`, `runaway`)
  - `public static TrickyProcEval evaluateTrickyProcs(Collection<String> cmdlines)`
  - `public static long parseProcStatStartTicks(String statLine)` -> `>= 0` or `-1L`
  - `public static final class KeystoreHealthEval` (`level`, `state`, `crashCount`, `shouldPersistUnlockedStamp`)
  - `public static KeystoreHealthEval evaluateKeystoreHealth(int sdkInt, int keystorePid, long keystoreStartTicks, long sysServerStartTicks, int crashCount, String keystoreLogcat, String unlockedStamp)`

- [ ] **Step 1: Write failing unit tests in `RootHidePolicyTest.java`**
  Cover `classifyTrickyProc` (all 6 kinds + supervisor-before-daemon precedence + `zn-zygisk-companion64 tricky_store` exclusion + `aswatcher` / `ThermalHunter` exclusion), `evaluateTrickyProcs` (healthy 2-`service.sh` baseline vs runaway `serviceCount=3`, `supervisorCount=2`, `teesimCount=2`), `parseProcStatStartTicks` (real `binder:29806_2` stat, comm with spaces/parens, malformed), and `evaluateKeystoreHealth` (API < 31, healthy boot, unresolved `LOCKED` brief & threadtime formats, unlock-after-`LOCKED` sets `shouldPersistUnlockedStamp=true`, stamp suppresses post-rotation warn, new PID invalidates old stamp, restarted-without-unlock warns).
- [ ] **Step 2: Run `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.core.RootHidePolicyTest`**
  Expected: FAIL (compile error — methods not yet defined).
- [ ] **Step 3: Implement the pure methods and data classes in `RootHidePolicy.java`**
- [ ] **Step 4: Run `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.core.RootHidePolicyTest`**
  Expected: PASS.

---

### Task 2: Root Diagnostics, Recovery Commands & Soft-Reboot Guard (`RootHide` + `Actions`)

**Files:**
- Modify: `app/src/main/java/com/thermalhunter/root/RootHide.java`
- Modify: `app/src/main/java/com/thermalhunter/root/Actions.java`
- Modify: `app/src/test/java/com/thermalhunter/root/RootHideLogicTest.java`

**Interfaces:**
- Consumes: `RootHidePolicy.classifyTrickyProc`, `evaluateTrickyProcs`, `parseProcStatStartTicks`, `evaluateKeystoreHealth`.
- Produces:
  - `RootHide.handle` commands `HIDE_FIX_TRICKY_CLEAN` and `HIDE_FIX_KEYSTORE_RECOVER`.
  - Package-private testable builders `RootHide.buildKeystoreHealthCheck(RootHidePolicy.KeystoreHealthEval)` and `RootHide.buildTrickyRunawayCheck(RootHidePolicy.TrickyProcEval)`.
  - Package-private `RootHide.cleanupTrickyDaemons()` (called by `HIDE_FIX_TRICKY_CLEAN`, `HIDE_FIX_KEYSTORE_RECOVER`, and `Actions.softReboot()`).
  - `diag()` appends `keystore_health` check and prioritizes runaway daemon alert inside `trickystore` check.

- [ ] **Step 1: Write failing unit tests in `RootHideLogicTest.java`**
  Cover `buildTrickyRunawayCheck` (`bad` + `HIDE_FIX_TRICKY_CLEAN`), `buildKeystoreHealthCheck` (`locked` -> `bad` + `HIDE_FIX_KEYSTORE_RECOVER`, `restarted` -> `warn` + `HIDE_FIX_KEYSTORE_RECOVER`, `ok` -> `ok` + empty fixAction, `needsSoftReboot == false` in all cases).
- [ ] **Step 2: Run `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.root.RootHideLogicTest`**
  Expected: FAIL.
- [ ] **Step 3: Implement `/proc` scan & two-pass `cleanupTrickyDaemons()`, streaming `readKeystoreLogcat(int pid)`, stamp persistence (`/data/adb/thermalhunter_hide/keystore_ok.stamp`), `checkKeystoreHealth()`, `fixTrickyClean()`, `fixKeystoreRecover()` (450ms delayed lockdown + `KEYCODE_SLEEP`), `checkTrickyStore` runaway priority, and `Actions.softReboot()` pre-cleanup.**
- [ ] **Step 4: Run `./gradlew :app:testDebugUnitTest --tests com.thermalhunter.root.RootHideLogicTest`**
  Expected: PASS.

---

### Task 3: UI Confirmation Flow, Resume Auto-Refresh, 8-Locale Strings & README

**Files:**
- Modify: `app/src/main/java/com/thermalhunter/ui/RootHideUi.java`
- Modify: `app/src/main/java/com/thermalhunter/ui/MainActivity.java`
- Modify: `app/src/main/res/values/strings.xml` and all 7 localized `values-*/strings.xml`
- Modify: `README.md`

**Interfaces:**
- `RootHideUi.dispatchFix` intercepts `"HIDE_FIX_KEYSTORE_RECOVER"` and shows confirmation dialog (`hide_ks_recover_title` / `hide_ks_recover_msg` / `hide_ks_recover_confirm`) before calling `HIDE_FIX_KEYSTORE_RECOVER`.
- `RootHideUi.refreshIfOpen()` called by `MainActivity.onResume()` when returning from lockscreen unlock while dashboard is open.

- [ ] **Step 1: Add confirmation dialog + `refreshIfOpen()` in `RootHideUi.java` and wire `MainActivity.onResume()`.**
- [ ] **Step 2: Add all new string keys cleanly across all 8 `values*/strings.xml` files (using `%1$s` etc. for all `r_*` tokens).**
- [ ] **Step 3: Update `README.md` to mention Keystore SuperKey 锁定免重启恢复、TrickyStore/AlwaysStrong 失控守护进程清理与热重启前自动防堆叠.**
- [ ] **Step 4: Run `./gradlew :app:testDebugUnitTest --rerun-tasks`**
  Expected: PASS (including `StringsParityTest`).

---

### Task 4: Whole-Branch Code Review, Version Bump (`v1.5.6`), Release & On-Device Verification

- [ ] **Step 1: Dispatch fresh code-reviewer subagent on full diff `main..HEAD` against spec & Review Focus.**
- [ ] **Step 2: Fix any Critical/Important findings via TDD.**
- [ ] **Step 3: Bump `app/build.gradle` (`versionCode 28`, `versionName '1.5.6'`) and `ksu-module/module.prop` (`version=v1.5.6`, `versionCode=28`).**
- [ ] **Step 4: Run full verification: `sh ksu-module/test_module.sh` and `./gradlew :app:testDebugUnitTest --rerun-tasks :app:assembleRelease`.**
- [ ] **Step 5: Merge `feat/keystore-tricky-recovery` into `main`, tag `v1.5.6`, sync & sign on `osaka`, push to GitHub, install on phone (NO cold reboot!), and verify `HIDE_DIAG` live output on the device.**
