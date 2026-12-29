#!/bin/sh
# Standalone sandboxed verification suite for ksu-module/ scripts.
# Usage: sh ksu-module/test_module.sh
set -eu

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
PASS_COUNT=0
FAIL_COUNT=0

TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/th_ksu_test.XXXXXX")"
trap 'rm -rf "$TMP_ROOT"' EXIT INT TERM

pass() {
    PASS_COUNT=$((PASS_COUNT + 1))
    printf 'PASS: %s\n' "$1"
}

fail() {
    FAIL_COUNT=$((FAIL_COUNT + 1))
    printf 'FAIL: %s\n' "$1" >&2
}

assert_file_exists() {
    if [ -e "$1" ]; then
        pass "$2"
    else
        fail "$2 (missing: $1)"
    fi
}

assert_file_missing() {
    if [ ! -e "$1" ] && [ ! -L "$1" ]; then
        pass "$2"
    else
        fail "$2 (unexpectedly exists: $1)"
    fi
}

assert_mode() {
    _path="$1"
    _want="$2"
    _label="$3"
    _got="$(python3 -c 'import os,sys; print(oct(os.stat(sys.argv[1]).st_mode & 0o777)[2:])' "$_path")"
    if [ "$_got" = "$_want" ]; then
        pass "$_label"
    else
        fail "$_label (got mode $_got, want $_want)"
    fi
}

# Verify JSON via python3 (validates syntax and evaluates assertion expression).
assert_json() {
    _file="$1"
    _expr="$2"
    _label="$3"
    if python3 - "$_file" "$_expr" <<'PY'
import json, sys
with open(sys.argv[1], "r", encoding="utf-8") as fh:
    data = json.load(fh)
ok = eval(sys.argv[2], {"__builtins__": {"len": len, "set": set, "bool": bool, "int": int}}, {"d": data})
if not ok:
    sys.stderr.write("JSON assertion failed: %s\nData: %r\n" % (sys.argv[2], data))
    sys.exit(1)
PY
    then
        pass "$_label"
    else
        fail "$_label"
    fi
}

make_module_copy() {
    _dest="$1"
    mkdir -p "$_dest"
    for _f in module.prop customize.sh post-fs-data.sh service.sh uninstall.sh; do
        if [ -f "$SCRIPT_DIR/$_f" ]; then
            cp "$SCRIPT_DIR/$_f" "$_dest/$_f"
        fi
    done
    if [ -d "$SCRIPT_DIR/META-INF" ]; then
        cp -R "$SCRIPT_DIR/META-INF" "$_dest/META-INF"
    fi
}

make_mock_getprop() {
    _bin="$1"
    cat > "$_bin" <<'EOF'
#!/bin/sh
case "$1" in
    ro.boot.verifiedbootstate) printf '%s\n' "orange" ;;
    ro.boot.flash.locked) printf '%s\n' "0" ;;
    ro.boot.vbmeta.device_state) printf '%s\n' "unlocked" ;;
    ro.boot.veritymode) printf '%s\n' "enforcing" ;;
    ro.build.tags) printf '%s\n' "test-keys" ;;
    ro.build.type) printf '%s\n' "userdebug" ;;
    ro.debuggable) printf '%s\n' "1" ;;
    ro.secure) printf '%s\n' "0" ;;
    sys.boot_completed) printf '%s\n' "1" ;;
    *) printf '\n' ;;
esac
EOF
    chmod 755 "$_bin"
}

make_mock_resetprop() {
    _bin="$1"
    _log="$2"
    cat > "$_bin" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$_log"
exit 0
EOF
    chmod 755 "$_bin"
}

printf '=== 1. Syntax checks ===\n'
for _script in \
    "$SCRIPT_DIR/META-INF/com/google/android/update-binary" \
    "$SCRIPT_DIR/customize.sh" \
    "$SCRIPT_DIR/post-fs-data.sh" \
    "$SCRIPT_DIR/service.sh" \
    "$SCRIPT_DIR/uninstall.sh"; do
    if [ ! -f "$_script" ]; then
        fail "exists: $_script"
    elif sh -n "$_script"; then
        pass "sh -n: $(basename "$_script")"
    else
        fail "sh -n: $(basename "$_script")"
    fi
done

if [ ! -f "$SCRIPT_DIR/module.prop" ] || [ ! -f "$SCRIPT_DIR/post-fs-data.sh" ] || [ ! -f "$SCRIPT_DIR/service.sh" ]; then
    printf '\nSummary: %d passed, %d failed (core module files missing)\n' "$PASS_COUNT" "$FAIL_COUNT"
    exit 1
fi

printf '\n=== 2. Normal boot (post-fs-data.sh + service.sh) ===\n'
S2="$TMP_ROOT/case2"
mkdir -p "$S2/data" "$S2/tricky" "$S2/modules/susfs4ksu" "$S2/sys_th" "$S2/bin"
make_module_copy "$S2/mod"
printf '0\n' > "$S2/compat_enforce"
# Intentionally omit trailing newline on target.txt to verify safe newline insertion.
printf '# existing header\ncom.existing.app?\ncom.android.vending!' > "$S2/tricky/target.txt"
cat > "$S2/data/config.conf" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=0
CLEAN_COMPAT_RESIDUE=1
SUSFS_AUTO=1
TRICKY_SYNC=1
EOF
cat > "$S2/data/targets.list" <<EOF
# banking apps
com.icbc
com.android.vending
com.existing.app
com.google.android.gms!
com.icbc
\$(touch $S2/targets_pwned)
bad;rm -rf /
nodot
com.bad..pkg
com.other.bank
EOF
chmod 700 "$S2/data"
chmod 600 "$S2/data/config.conf" "$S2/data/targets.list"
make_mock_getprop "$S2/bin/getprop"
make_mock_resetprop "$S2/bin/resetprop" "$S2/resetprop.log"
: > "$S2/resetprop.log"
cat > "$S2/bin/ksu_susfs" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$S2/susfs.log"
case "\$1" in
    add_sus_path_loop) exit 0 ;;
    *) exit 1 ;;
esac
EOF
chmod 755 "$S2/bin/ksu_susfs"
: > "$S2/susfs.log"

DATA_DIR="$S2/data" MODDIR="$S2/mod" COMPAT_FILE="$S2/compat_enforce" \
TRICKY_DIR="$S2/tricky" MODULES_ROOT="$S2/modules" SYS_TH_DIR="$S2/sys_th" \
RESETPROP_BIN="$S2/bin/resetprop" GETPROP_BIN="$S2/bin/getprop" \
sh "$S2/mod/post-fs-data.sh"

assert_file_missing "$S2/compat_enforce" "compat residue removed"
assert_file_exists "$S2/data/.booting" ".booting marker created by post-fs-data"
assert_mode "$S2/data" "700" "DATA_DIR mode 700 after post-fs-data"
assert_mode "$S2/data/status.json" "600" "status.json mode 600 after post-fs-data"
assert_json "$S2/data/status.json" \
    "d['safeMode'] is False and d['postFsRan'] is True and d['serviceRan'] is False and d['compatCleaned'] is True and d['bootTime'] > 0 and set(d['propsModified']) == {'ro.boot.verifiedbootstate','ro.boot.flash.locked','ro.boot.vbmeta.device_state','ro.build.tags','ro.build.type'}" \
    "post-fs-data status.json valid with expected fields"

if grep -Fxq -- '-n ro.boot.verifiedbootstate green' "$S2/resetprop.log" \
    && grep -Fxq -- '-n ro.boot.flash.locked 1' "$S2/resetprop.log" \
    && grep -Fxq -- '-n ro.boot.vbmeta.device_state locked' "$S2/resetprop.log" \
    && grep -Fxq -- '-n ro.build.tags release-keys' "$S2/resetprop.log" \
    && grep -Fxq -- '-n ro.build.type user' "$S2/resetprop.log" \
    && ! grep -q 'veritymode' "$S2/resetprop.log" \
    && ! grep -q 'ro.debuggable' "$S2/resetprop.log" \
    && ! grep -q 'ro.secure' "$S2/resetprop.log"; then
    pass "resetprop -n called only on exposed non-debug props"
else
    fail "resetprop.log mismatch: $(cat "$S2/resetprop.log")"
fi

DATA_DIR="$S2/data" MODDIR="$S2/mod" COMPAT_FILE="$S2/compat_enforce" \
TRICKY_DIR="$S2/tricky" MODULES_ROOT="$S2/modules" SYS_TH_DIR="$S2/sys_th" \
BOOT_WAIT_MAX=2 GETPROP_BIN="$S2/bin/getprop" SUSFS_BIN="$S2/bin/ksu_susfs" \
sh "$S2/mod/service.sh"

assert_file_missing "$S2/data/.booting" ".booting marker cleared by service.sh"
assert_file_missing "$S2/targets_pwned" "targets.list shell injection blocked"
assert_mode "$S2/data" "700" "DATA_DIR mode 700 after service.sh"
assert_mode "$S2/data/status.json" "600" "status.json mode 600 after service.sh"
assert_mode "$S2/data/config.conf" "600" "config.conf mode 600 after service.sh"
assert_mode "$S2/data/targets.list" "600" "targets.list mode 600 after service.sh"

if grep -Fxq -- "add_sus_path_loop $S2/sys_th" "$S2/susfs.log" \
    && [ "$(wc -l < "$S2/susfs.log" | tr -d ' ')" = "1" ]; then
    pass "service.sh called ksu_susfs add_sus_path_loop strictly for ThermalHunter path"
else
    fail "susfs.log mismatch: $(cat "$S2/susfs.log")"
fi

if python3 - "$S2/tricky/target.txt" <<'PY'
import sys
with open(sys.argv[1], "r", encoding="utf-8") as fh:
    lines = [l.rstrip("\n") for l in fh]
expected = [
    "# existing header",
    "com.existing.app?",
    "com.android.vending!",
    "com.icbc",
    "com.google.android.gms!",
    "com.other.bank",
]
if lines != expected:
    sys.stderr.write("got %r, expected %r\n" % (lines, expected))
    sys.exit(1)
PY
then
    pass "TrickyStore target.txt sync preserves suffixes, skips dupes & invalid lines"
else
    fail "TrickyStore target.txt mismatch"
fi

assert_json "$S2/data/status.json" \
    "d['safeMode'] is False and d['postFsRan'] is True and d['serviceRan'] is True and d['compatCleaned'] is True and d['bootTime'] > 0 and len(d['propsModified']) == 5 and d['susfsDetected'] is True and d['susfs4ksuActive'] is True and d['susfsApplied'] == 1 and d['trickySynced'] == 3" \
    "service.sh preserves post-fs-data fields and updates service metrics"

printf '\n=== 3. ksu_susfs add_sus_path fallback & SPOOF_DEBUG_PROPS=1 ===\n'
S3="$TMP_ROOT/case3"
mkdir -p "$S3/data" "$S3/tricky" "$S3/modules/susfs4ksu" "$S3/sys_th" "$S3/bin"
make_module_copy "$S3/mod"
: > "$S3/modules/susfs4ksu/disable"
printf '0\n' > "$S3/compat_enforce"
cat > "$S3/data/config.conf" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=1
CLEAN_COMPAT_RESIDUE=0
SUSFS_AUTO=1
TRICKY_SYNC=0
EOF
make_mock_getprop "$S3/bin/getprop"
make_mock_resetprop "$S3/bin/resetprop" "$S3/resetprop.log"
: > "$S3/resetprop.log"
cat > "$S3/bin/ksu_susfs" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$S3/susfs.log"
case "\$1" in
    add_sus_path_loop) exit 1 ;;
    add_sus_path) exit 0 ;;
    *) exit 1 ;;
esac
EOF
chmod 755 "$S3/bin/ksu_susfs"
: > "$S3/susfs.log"

DATA_DIR="$S3/data" MODDIR="$S3/mod" COMPAT_FILE="$S3/compat_enforce" \
RESETPROP_BIN="$S3/bin/resetprop" GETPROP_BIN="$S3/bin/getprop" \
sh "$S3/mod/post-fs-data.sh"

assert_file_exists "$S3/compat_enforce" "compat residue kept when CLEAN_COMPAT_RESIDUE=0"
if grep -Fxq -- '-n ro.debuggable 0' "$S3/resetprop.log" \
    && grep -Fxq -- '-n ro.secure 1' "$S3/resetprop.log"; then
    pass "SPOOF_DEBUG_PROPS=1 resets ro.debuggable and ro.secure"
else
    fail "debug props not reset: $(cat "$S3/resetprop.log")"
fi

DATA_DIR="$S3/data" MODDIR="$S3/mod" COMPAT_FILE="$S3/compat_enforce" \
TRICKY_DIR="$S3/tricky" MODULES_ROOT="$S3/modules" SYS_TH_DIR="$S3/sys_th" \
BOOT_WAIT_MAX=2 GETPROP_BIN="$S3/bin/getprop" SUSFS_BIN="$S3/bin/ksu_susfs" \
sh "$S3/mod/service.sh"

if grep -Fxq -- "add_sus_path $S3/sys_th" "$S3/susfs.log" \
    && grep -Fxq -- "add_sus_path $S3/compat_enforce" "$S3/susfs.log"; then
    pass "ksu_susfs falls back to add_sus_path for ThermalHunter paths"
else
    fail "susfs fallback mismatch: $(cat "$S3/susfs.log")"
fi

assert_json "$S3/data/status.json" \
    "d['susfsDetected'] is True and d['susfs4ksuActive'] is False and d['susfsApplied'] == 2 and d['compatCleaned'] is False and d['serviceRan'] is True" \
    "status.json reflects fallback susfs count and disabled susfs4ksu"

printf '\n=== 4. Shell injection defense in config.conf ===\n'
S4="$TMP_ROOT/case4"
mkdir -p "$S4/data" "$S4/tricky" "$S4/modules" "$S4/sys_th" "$S4/bin"
make_module_copy "$S4/mod"
printf '0\n' > "$S4/compat_enforce"
cat > "$S4/data/config.conf" <<EOF
PROP_SPOOF=\$(touch $S4/pwned1)
CLEAN_COMPAT_RESIDUE=1; touch $S4/pwned2
SPOOF_DEBUG_PROPS=\`touch $S4/pwned3\`
SUSFS_AUTO=0
TRICKY_SYNC=0
EOF
make_mock_getprop "$S4/bin/getprop"
make_mock_resetprop "$S4/bin/resetprop" "$S4/resetprop.log"
: > "$S4/resetprop.log"

DATA_DIR="$S4/data" MODDIR="$S4/mod" COMPAT_FILE="$S4/compat_enforce" \
RESETPROP_BIN="$S4/bin/resetprop" GETPROP_BIN="$S4/bin/getprop" \
sh "$S4/mod/post-fs-data.sh"
DATA_DIR="$S4/data" MODDIR="$S4/mod" COMPAT_FILE="$S4/compat_enforce" \
TRICKY_DIR="$S4/tricky" MODULES_ROOT="$S4/modules" SYS_TH_DIR="$S4/sys_th" \
BOOT_WAIT_MAX=2 GETPROP_BIN="$S4/bin/getprop" SUSFS_BIN="$S4/nonexistent_susfs" \
sh "$S4/mod/service.sh"

assert_file_missing "$S4/pwned1" "config.conf \$(...) injection blocked"
assert_file_missing "$S4/pwned2" "config.conf semicolon injection blocked"
assert_file_missing "$S4/pwned3" "config.conf backtick injection blocked"
assert_file_exists "$S4/compat_enforce" "malformed CLEAN_COMPAT_RESIDUE does not delete compat file"
if [ ! -s "$S4/resetprop.log" ]; then
    pass "malformed PROP_SPOOF does not invoke resetprop"
else
    fail "resetprop invoked on malformed PROP_SPOOF: $(cat "$S4/resetprop.log")"
fi
assert_json "$S4/data/status.json" "d['safeMode'] is False and d['serviceRan'] is True and d['propsModified'] == []" "status.json valid after malformed config"

printf '\n=== 5. Bootloop circuit breaker ===\n'
S5="$TMP_ROOT/case5"
mkdir -p "$S5/data" "$S5/bin"
make_module_copy "$S5/mod"
: > "$S5/data/.booting"
printf '0\n' > "$S5/compat_enforce"
make_mock_getprop "$S5/bin/getprop"
make_mock_resetprop "$S5/bin/resetprop" "$S5/resetprop.log"
: > "$S5/resetprop.log"

DATA_DIR="$S5/data" MODDIR="$S5/mod" COMPAT_FILE="$S5/compat_enforce" \
RESETPROP_BIN="$S5/bin/resetprop" GETPROP_BIN="$S5/bin/getprop" \
sh "$S5/mod/post-fs-data.sh"

assert_file_exists "$S5/mod/disable" "circuit breaker creates \$MODDIR/disable"
assert_file_missing "$S5/data/.booting" "circuit breaker removes .booting"
assert_file_exists "$S5/compat_enforce" "circuit breaker leaves compat file untouched"
if [ ! -s "$S5/resetprop.log" ]; then
    pass "circuit breaker does not call resetprop"
else
    fail "circuit breaker called resetprop: $(cat "$S5/resetprop.log")"
fi
assert_json "$S5/data/status.json" "d['safeMode'] is True and d['postFsRan'] is False and d['serviceRan'] is False and d['propsModified'] == []" "circuit breaker records safeMode:true"

printf '\n=== 6. customize.sh & uninstall.sh ===\n'
S6="$TMP_ROOT/case6"
mkdir -p "$S6/data_new"
make_module_copy "$S6/mod"
DATA_DIR="$S6/data_new" MODPATH="$S6/mod" sh "$S6/mod/customize.sh" >/dev/null
assert_file_exists "$S6/data_new/config.conf" "customize.sh creates default config.conf"
assert_mode "$S6/data_new" "700" "customize.sh sets DATA_DIR mode 700"
assert_mode "$S6/data_new/config.conf" "600" "customize.sh sets config.conf mode 600"
assert_mode "$S6/mod/post-fs-data.sh" "755" "customize.sh sets post-fs-data.sh mode 755"
assert_mode "$S6/mod/service.sh" "755" "customize.sh sets service.sh mode 755"
assert_mode "$S6/mod/uninstall.sh" "755" "customize.sh sets uninstall.sh mode 755"

sed 's/^TRICKY_SYNC=0$/TRICKY_SYNC=1/' "$S6/data_new/config.conf" > "$S6/data_new/config.conf.tmp"
mv "$S6/data_new/config.conf.tmp" "$S6/data_new/config.conf"
DATA_DIR="$S6/data_new" MODPATH="$S6/mod" sh "$S6/mod/customize.sh" >/dev/null
if grep -Fxq 'TRICKY_SYNC=1' "$S6/data_new/config.conf"; then
    pass "customize.sh preserves existing config.conf on upgrade"
else
    fail "customize.sh overwrote existing config.conf"
fi

: > "$S6/data_new/.booting"
printf '{}\n' > "$S6/data_new/status.json"
DATA_DIR="$S6/data_new" sh "$S6/mod/uninstall.sh"
assert_file_missing "$S6/data_new" "uninstall.sh removes DATA_DIR cleanly"

printf '\n=== 7. BOOT_WAIT_MAX timeout preserves .booting and skips post-boot actions ===\n'
S7="$TMP_ROOT/case7"
mkdir -p "$S7/data" "$S7/tricky" "$S7/modules" "$S7/sys_th" "$S7/bin"
make_module_copy "$S7/mod"
: > "$S7/data/.booting"
cat > "$S7/data/config.conf" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=0
CLEAN_COMPAT_RESIDUE=1
SUSFS_AUTO=1
TRICKY_SYNC=1
EOF
printf 'com.icbc\n' > "$S7/data/targets.list"
printf '{"moduleVersionCode":22,"safeMode":false,"bootTime":100,"postFsRan":true,"serviceRan":false,"propsModified":[],"compatCleaned":false,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' > "$S7/data/status.json"
chmod 700 "$S7/data"
chmod 600 "$S7/data/config.conf" "$S7/data/targets.list" "$S7/data/status.json"
cat > "$S7/bin/getprop" <<'EOF'
#!/bin/sh
case "$1" in
    sys.boot_completed) printf '0\n' ;;
    *) printf '\n' ;;
esac
EOF
chmod 755 "$S7/bin/getprop"
cat > "$S7/bin/ksu_susfs" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$S7/susfs.log"
exit 0
EOF
chmod 755 "$S7/bin/ksu_susfs"
: > "$S7/susfs.log"

DATA_DIR="$S7/data" MODDIR="$S7/mod" COMPAT_FILE="$S7/compat_enforce" \
TRICKY_DIR="$S7/tricky" MODULES_ROOT="$S7/modules" SYS_TH_DIR="$S7/sys_th" \
BOOT_WAIT_MAX=1 GETPROP_BIN="$S7/bin/getprop" SUSFS_BIN="$S7/bin/ksu_susfs" \
sh "$S7/mod/service.sh"

assert_file_exists "$S7/data/.booting" "timeout leaves .booting intact"
assert_file_missing "$S7/tricky/target.txt" "timeout skips TrickyStore target.txt sync"
if [ ! -s "$S7/susfs.log" ]; then
    pass "timeout skips ksu_susfs"
else
    fail "timeout unexpectedly called ksu_susfs: $(cat "$S7/susfs.log")"
fi
assert_json "$S7/data/status.json" "d['serviceRan'] is False and d['safeMode'] is False" "timeout leaves status.json untouched"

printf '\n=== 8. service.sh skips when \$MODDIR/disable or safeMode=true ===\n'
S8A="$TMP_ROOT/case8a"
mkdir -p "$S8A/data" "$S8A/tricky" "$S8A/modules" "$S8A/sys_th" "$S8A/bin"
make_module_copy "$S8A/mod"
: > "$S8A/mod/disable"
: > "$S8A/data/.booting"
cat > "$S8A/data/config.conf" <<'EOF'
SUSFS_AUTO=1
TRICKY_SYNC=1
EOF
printf 'com.icbc\n' > "$S8A/data/targets.list"
printf '{"moduleVersionCode":22,"safeMode":false,"bootTime":100,"postFsRan":true,"serviceRan":false,"propsModified":[],"compatCleaned":false,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' > "$S8A/data/status.json"
chmod 700 "$S8A/data"
chmod 600 "$S8A/data/config.conf" "$S8A/data/targets.list" "$S8A/data/status.json"
make_mock_getprop "$S8A/bin/getprop"
cat > "$S8A/bin/ksu_susfs" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$S8A/susfs.log"
exit 0
EOF
chmod 755 "$S8A/bin/ksu_susfs"
: > "$S8A/susfs.log"

DATA_DIR="$S8A/data" MODDIR="$S8A/mod" COMPAT_FILE="$S8A/compat_enforce" \
TRICKY_DIR="$S8A/tricky" MODULES_ROOT="$S8A/modules" SYS_TH_DIR="$S8A/sys_th" \
BOOT_WAIT_MAX=2 GETPROP_BIN="$S8A/bin/getprop" SUSFS_BIN="$S8A/bin/ksu_susfs" \
sh "$S8A/mod/service.sh"

assert_file_exists "$S8A/data/.booting" "disable flag leaves .booting intact"
assert_file_missing "$S8A/tricky/target.txt" "disable flag skips TrickyStore sync"
if [ ! -s "$S8A/susfs.log" ]; then
    pass "disable flag skips ksu_susfs"
else
    fail "disable flag unexpectedly called ksu_susfs: $(cat "$S8A/susfs.log")"
fi
assert_json "$S8A/data/status.json" "d['serviceRan'] is False" "disable flag leaves status.json untouched"

S8B="$TMP_ROOT/case8b"
mkdir -p "$S8B/data" "$S8B/tricky" "$S8B/modules" "$S8B/sys_th" "$S8B/bin"
make_module_copy "$S8B/mod"
: > "$S8B/data/.booting"
cat > "$S8B/data/config.conf" <<'EOF'
SUSFS_AUTO=1
TRICKY_SYNC=1
EOF
printf 'com.icbc\n' > "$S8B/data/targets.list"
printf '{"moduleVersionCode":22,"safeMode":true,"bootTime":100,"postFsRan":false,"serviceRan":false,"propsModified":[],"compatCleaned":false,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' > "$S8B/data/status.json"
chmod 700 "$S8B/data"
chmod 600 "$S8B/data/config.conf" "$S8B/data/targets.list" "$S8B/data/status.json"
make_mock_getprop "$S8B/bin/getprop"
cat > "$S8B/bin/ksu_susfs" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$S8B/susfs.log"
exit 0
EOF
chmod 755 "$S8B/bin/ksu_susfs"
: > "$S8B/susfs.log"

DATA_DIR="$S8B/data" MODDIR="$S8B/mod" COMPAT_FILE="$S8B/compat_enforce" \
TRICKY_DIR="$S8B/tricky" MODULES_ROOT="$S8B/modules" SYS_TH_DIR="$S8B/sys_th" \
BOOT_WAIT_MAX=2 GETPROP_BIN="$S8B/bin/getprop" SUSFS_BIN="$S8B/bin/ksu_susfs" \
sh "$S8B/mod/service.sh"

assert_file_exists "$S8B/data/.booting" "safeMode=true leaves .booting intact"
assert_file_missing "$S8B/tricky/target.txt" "safeMode=true skips TrickyStore sync"
if [ ! -s "$S8B/susfs.log" ]; then
    pass "safeMode=true skips ksu_susfs"
else
    fail "safeMode=true unexpectedly called ksu_susfs: $(cat "$S8B/susfs.log")"
fi
assert_json "$S8B/data/status.json" "d['safeMode'] is True and d['serviceRan'] is False" "safeMode=true leaves status.json untouched"

printf '\n=== 9. customize.sh clears .booting and safeMode:true while preserving config.conf and targets.list ===\n'
S9="$TMP_ROOT/case9"
mkdir -p "$S9/data" "$S9/bin"
make_module_copy "$S9/mod"
cat > "$S9/data/config.conf" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=1
CLEAN_COMPAT_RESIDUE=1
SUSFS_AUTO=1
TRICKY_SYNC=1
EOF
printf 'com.icbc\n' > "$S9/data/targets.list"
: > "$S9/data/.booting"
printf '{"moduleVersionCode":21,"safeMode":true,"bootTime":123,"postFsRan":false,"serviceRan":false,"propsModified":[],"compatCleaned":false,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' > "$S9/data/status.json"
chmod 700 "$S9/data"
chmod 600 "$S9/data/config.conf" "$S9/data/targets.list" "$S9/data/status.json"

DATA_DIR="$S9/data" MODPATH="$S9/mod" sh "$S9/mod/customize.sh" >/dev/null
assert_file_missing "$S9/data/.booting" "customize.sh removes stale .booting after circuit breaker"
assert_mode "$S9/data/status.json" "600" "customize.sh sets status.json mode 600"
assert_mode "$S9/data/config.conf" "600" "customize.sh keeps config.conf mode 600"
assert_mode "$S9/data/targets.list" "600" "customize.sh keeps targets.list mode 600"
CUR_VC=$(sed -n 's/^versionCode=//p' "$S9/mod/module.prop" | head -n 1)
assert_json "$S9/data/status.json" \
    "d['safeMode'] is False and d['postFsRan'] is False and d['serviceRan'] is False and d['propsModified'] == [] and d['moduleVersionCode'] == ${CUR_VC}" \
    "customize.sh resets status.json safeMode to false with current versionCode"
if grep -Fxq 'TRICKY_SYNC=1' "$S9/data/config.conf" \
    && grep -Fxq 'SPOOF_DEBUG_PROPS=1' "$S9/data/config.conf"; then
    pass "customize.sh preserves existing config.conf after circuit-breaker trip"
else
    fail "customize.sh altered config.conf after circuit-breaker trip"
fi
if grep -Fxq 'com.icbc' "$S9/data/targets.list"; then
    pass "customize.sh preserves existing targets.list after circuit-breaker trip"
else
    fail "customize.sh altered targets.list after circuit-breaker trip"
fi

printf '\n=== 10. post-fs-data.sh resets ro.build.tags=dev-keys to release-keys ===\n'
S10="$TMP_ROOT/case10"
mkdir -p "$S10/data" "$S10/bin"
make_module_copy "$S10/mod"
cat > "$S10/data/config.conf" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=0
CLEAN_COMPAT_RESIDUE=0
SUSFS_AUTO=0
TRICKY_SYNC=0
EOF
chmod 700 "$S10/data"
chmod 600 "$S10/data/config.conf"
cat > "$S10/bin/getprop" <<'EOF'
#!/bin/sh
case "$1" in
    ro.build.tags) printf '%s\n' "dev-keys" ;;
    *) printf '\n' ;;
esac
EOF
chmod 755 "$S10/bin/getprop"
make_mock_resetprop "$S10/bin/resetprop" "$S10/resetprop.log"
: > "$S10/resetprop.log"

DATA_DIR="$S10/data" MODDIR="$S10/mod" COMPAT_FILE="$S10/compat_enforce" \
RESETPROP_BIN="$S10/bin/resetprop" GETPROP_BIN="$S10/bin/getprop" \
sh "$S10/mod/post-fs-data.sh"

if grep -Fxq -- '-n ro.build.tags release-keys' "$S10/resetprop.log"; then
    pass "post-fs-data.sh resets ro.build.tags=dev-keys to release-keys"
else
    fail "post-fs-data.sh did not reset dev-keys: $(cat "$S10/resetprop.log")"
fi
assert_json "$S10/data/status.json" \
    "d['propsModified'] == ['ro.build.tags'] and d['safeMode'] is False and d['postFsRan'] is True" \
    "post-fs-data.sh records ro.build.tags reset in status.json"

printf '\nSummary: %d passed, %d failed\n' "$PASS_COUNT" "$FAIL_COUNT"
[ "$FAIL_COUNT" -eq 0 ]
