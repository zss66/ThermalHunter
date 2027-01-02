# Keystore SuperKey Recovery & TrickyStore Runaway-Daemon Guard Design

**Date:** 2027-01-02
**Target Version:** v1.5.6 (`versionCode=28`)

## Intent & Why

On temporary-root / locked-bootloader devices (where a cold reboot loses root and users rely on soft reboots), repeated soft reboots stack multiple copies of `/data/adb/modules/tricky_store/service.sh` watchdogs (`AlwaysStrong` / `TEESimulator-RS`). When `TEESimulator` encounters a backdoor/binder error and exits, every stacked watchdog spawns another `supervisor`, snowballing to 70–80+ concurrent processes that peg 3+ CPU cores and repeatedly inject `libTEESimulator.so` into `keystore2`, eventually crashing `keystore2` (`SIGABRT` / `SIGSEGV`).

When `keystore2` restarts mid-session, its in-memory `UserSuperKeys` are wiped. Subsequent biometric-bound Keystore operations (e.g., China Merchants Bank `cmb.pb` fingerprint login/enrollment) fail with `Error::Rc(r#LOCKED)` (`Required super decryption key is not in memory` / `Device is locked`) until the user unlocks with their lockscreen PIN/password/pattern (LSKF), because face/fingerprint unlocks do not re-send LSKF to `keystore2`.

## Goals

1. Detect runaway/stacked `tricky_store` (`AlwaysStrong` / `TEESimulator`) background processes in Root Hide diagnostics and provide a safe, live, no-reboot one-tap cleanup (`HIDE_FIX_TRICKY_CLEAN`).
2. Detect `keystore2` mid-session crash / SuperKey `LOCKED` state in Root Hide diagnostics without false positives after recovery (`keystore_health`) and provide a safe, live, no-reboot recovery flow (`HIDE_FIX_KEYSTORE_RECOVER`: clean runaway daemons + request strong-auth lockdown + sleep screen so the next unlock uses PIN/password).
3. Clean stale `tricky_store` watchdog/supervisor processes inside `Actions.softReboot()` right before soft rebooting to prevent future watchdog stacking across soft reboots.
4. Preserve zero app injection, zero cold-reboot requirement, full 8-locale string parity, and unit-test coverage for all policy and diagnostic rules.

## Non-Goals & Anti-Goals

- **Never** cold reboot the device or touch KernelSU / `zygote` / `system_server` / `zn-zygisk-companion64` during cleanup or recovery.
- **Never** automatically restart a crashing `TEESimulator` loop during cleanup (Option A approved by user: clean to safe stopped state; user can re-enable/restart later when needed).
- **Never** pollute `keystore2`'s SQLite database with synthetic probe keys on diagnostic refreshes.

## Approaches Considered

1. **Option A — Clean-to-safe-state + live Lockdown-unlock recovery + pre-soft-reboot sweep (Selected)**:
   - Detects stacked `tricky_store` processes (`service.sh > 2` or `supervisor/daemon/teesim/inject/logcat_cleanup > 1`), cleans them without respawning the crashing loop, detects `keystore2` `LOCKED` / unrecovered restart via `/proc/<pid>/stat` + streaming `logcat -d -v brief --pid=<pid> -s keystore2:I` + persisted `<pid>:<startTicks>` unlock stamp, guides and triggers Lockdown + screen sleep so one PIN/password unlock reloads `UserSuperKeys`, and sweeps stale `tricky_store` daemons before `SOFT_REBOOT`.
   - Trade-off: After cleanup, Play Integrity Strong via `TEESimulator` stays paused until the user restarts the module or performs a clean soft reboot; in exchange, CPU burn and `keystore2` crashes stop immediately.
2. **Option B — Clean duplicates and immediately respawn 1 `TEESimulator` instance (Rejected)**:
   - If the running `keystore2` already holds a corrupted `libTEESimulator.so` mapping, respawning even 1 `TEESimulator` immediately resumes the backdoor failure loop.

## Key Design Decisions

- **Normal single-boot `AlwaysStrong` baseline**: `service.sh` keeps 2 persistent background subshells (watchdog + hourly autopif), so `serviceCount <= 2`, `supervisorCount <= 1`, `daemonCount <= 1`, `teesimCount <= 1`, `injectCount <= 1`, `logcatCleanupCount <= 1` is treated as normal; exceeding any threshold flags runaway (`bad`).
- **False-positive prevention for `keystore_health`**:
  - On API < 31 (`keystore2` introduced in API 31) or unreadable `/proc`, report `ok`.
  - Track the last `LOCKED` vs last `unlock_user(user=0)` / `on_device_unlocked(user_id=0, password.is_some()=true)` line for the current `keystore2` PID.
  - When unlock is newer than `LOCKED`, report `ok` and persist `<pid>:<startTicks>` to `/data/adb/thermalhunter_hide/keystore_ok.stamp` so logcat rotation never re-triggers a warning for the same already-unlocked `keystore2` process.
  - When `keystore2` started >30s (`3000` ticks) after `system_server` with neither unlock log nor matching stamp, report `warn` (`restarted`) with the same recovery button.
  - When `LOCKED` is newer than any unlock log (or unlock log is absent), report `bad` (`locked`) with the recovery button.
- **UX**: `HIDE_FIX_KEYSTORE_RECOVER` asks for explicit confirmation in `RootHideUi` before locking the screen (explaining no reboot / root stays intact / enter PIN or password once), returns JSON before triggering `cmd lock_settings require-strong-auth --user 0 STRONG_AUTH_REQUIRED_AFTER_USER_LOCKDOWN` + `input keyevent 223` after a 450ms delay, and `MainActivity.onResume()` auto-refreshes `RootHideUi` when open so the card flips green right after unlock.
