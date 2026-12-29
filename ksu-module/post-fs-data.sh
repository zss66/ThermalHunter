#!/system/bin/sh
# ThermalHunter Hide early-boot hook (pre-Zygote).
# Pure POSIX sh; never sources config.conf.

MODDIR="${MODDIR:-$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)}"
DATA_DIR="${DATA_DIR:-/data/adb/thermalhunter_hide}"
COMPAT_FILE="${COMPAT_FILE:-/data/local/tmp/thermalhunter_compat_enforce}"
CFG="$DATA_DIR/config.conf"
STATUS_FILE="$DATA_DIR/status.json"
BOOT_MARKER="$DATA_DIR/.booting"

mkdir -p "$DATA_DIR"
chmod 700 "$DATA_DIR"
chown 0:0 "$DATA_DIR" 2>/dev/null || true

for _f in "$CFG" "$DATA_DIR/targets.list" "$STATUS_FILE"; do
    if [ -f "$_f" ]; then
        chmod 600 "$_f"
        chown 0:0 "$_f" 2>/dev/null || true
    fi
done

read_version_code() {
    _vc=""
    if [ -f "$MODDIR/module.prop" ]; then
        _vc="$(grep '^versionCode=' "$MODDIR/module.prop" 2>/dev/null | head -n 1 | cut -d= -f2- | tr -d '\r')"
    fi
    case "$_vc" in
        ''|*[!0-9]*) printf '0' ;;
        *) printf '%s' "$_vc" ;;
    esac
}

read_boot_time() {
    _bt="$(date +%s 2>/dev/null | tr -d '\r')"
    case "$_bt" in
        ''|*[!0-9]*) printf '0' ;;
        *) printf '%s' "$_bt" ;;
    esac
}

write_status() {
    _tmp="$DATA_DIR/.status.json.tmp.$$"
    printf '{"moduleVersionCode":%s,"safeMode":%s,"bootTime":%s,"postFsRan":%s,"serviceRan":false,"propsModified":[%s],"compatCleaned":%s,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' \
        "$1" "$2" "$3" "$4" "$5" "$6" > "$_tmp"
    chmod 600 "$_tmp"
    chown 0:0 "$_tmp" 2>/dev/null || true
    mv -f "$_tmp" "$STATUS_FILE"
}

read_flag() {
    _key="$1"
    _default="$2"
    if [ ! -f "$CFG" ]; then
        printf '%s' "$_default"
        return 0
    fi
    _line="$(grep "^${_key}=" "$CFG" 2>/dev/null | head -n 1 | tr -d '\r')"
    if [ -z "$_line" ]; then
        printf '%s' "$_default"
        return 0
    fi
    _val="${_line#*=}"
    case "$_val" in
        1) printf '1' ;;
        0) printf '0' ;;
        *) printf '0' ;;
    esac
}

resolve_resetprop() {
    if [ -n "${RESETPROP_BIN:-}" ]; then
        [ -x "$RESETPROP_BIN" ] && printf '%s' "$RESETPROP_BIN"
        return 0
    fi
    for _cand in /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop /data/adb/ap/bin/resetprop; do
        if [ -x "$_cand" ]; then
            printf '%s' "$_cand"
            return 0
        fi
    done
    command -v resetprop 2>/dev/null || true
}

resolve_getprop() {
    if [ -n "${GETPROP_BIN:-}" ]; then
        [ -x "$GETPROP_BIN" ] && printf '%s' "$GETPROP_BIN"
        return 0
    fi
    _gp="$(command -v getprop 2>/dev/null || true)"
    if [ -n "$_gp" ]; then
        printf '%s' "$_gp"
        return 0
    fi
    [ -x /system/bin/getprop ] && printf '%s' /system/bin/getprop
    return 0
}

MOD_VC="$(read_version_code)"
BOOT_TIME="$(read_boot_time)"

# Bootloop circuit breaker: previous boot never reached sys.boot_completed=1.
if [ -f "$BOOT_MARKER" ]; then
    : > "$MODDIR/disable"
    rm -f "$BOOT_MARKER"
    write_status "$MOD_VC" "true" "$BOOT_TIME" "false" "" "false"
    exit 0
fi

: > "$BOOT_MARKER"
chmod 600 "$BOOT_MARKER"
chown 0:0 "$BOOT_MARKER" 2>/dev/null || true

CLEAN_COMPAT_RESIDUE="$(read_flag CLEAN_COMPAT_RESIDUE 1)"
PROP_SPOOF="$(read_flag PROP_SPOOF 1)"
SPOOF_DEBUG_PROPS="$(read_flag SPOOF_DEBUG_PROPS 0)"

compat_cleaned="false"
if [ "$CLEAN_COMPAT_RESIDUE" = "1" ]; then
    if [ -e "$COMPAT_FILE" ] || [ -L "$COMPAT_FILE" ]; then
        rm -f "$COMPAT_FILE"
        if [ ! -e "$COMPAT_FILE" ] && [ ! -L "$COMPAT_FILE" ]; then
            compat_cleaned="true"
        fi
    fi
fi

props_json=""
append_prop_json() {
    if [ -z "$props_json" ]; then
        props_json="\"$1\""
    else
        props_json="${props_json},\"$1\""
    fi
}

reset_if_ne() {
    _prop="$1"
    _want="$2"
    _cur="$("$GETPROP" "$_prop" 2>/dev/null | tr -d '\r')"
    if [ -n "$_cur" ] && [ "$_cur" != "$_want" ]; then
        if "$RESETPROP" -n "$_prop" "$_want" >/dev/null 2>&1; then
            append_prop_json "$_prop"
        fi
    fi
}

reset_if_match() {
    _prop="$1"
    _match="$2"
    _want="$3"
    _cur="$("$GETPROP" "$_prop" 2>/dev/null | tr -d '\r')"
    if [ "$_cur" = "$_match" ]; then
        if "$RESETPROP" -n "$_prop" "$_want" >/dev/null 2>&1; then
            append_prop_json "$_prop"
        fi
    fi
}

if [ "$PROP_SPOOF" = "1" ]; then
    RESETPROP="$(resolve_resetprop)"
    GETPROP="$(resolve_getprop)"
    if [ -n "$RESETPROP" ] && [ -n "$GETPROP" ]; then
        reset_if_ne "ro.boot.verifiedbootstate" "green"
        reset_if_ne "ro.boot.flash.locked" "1"
        reset_if_ne "ro.boot.vbmeta.device_state" "locked"
        reset_if_ne "ro.boot.veritymode" "enforcing"
        reset_if_ne "ro.boot.warranty_bit" "0"
        reset_if_ne "ro.warranty_bit" "0"
        reset_if_match "ro.build.tags" "test-keys" "release-keys"
        _btype="$("$GETPROP" "ro.build.type" 2>/dev/null | tr -d '\r')"
        case "$_btype" in
            userdebug|eng)
                if "$RESETPROP" -n "ro.build.type" "user" >/dev/null 2>&1; then
                    append_prop_json "ro.build.type"
                fi
                ;;
        esac
        if [ "$SPOOF_DEBUG_PROPS" = "1" ]; then
            reset_if_ne "ro.debuggable" "0"
            reset_if_ne "ro.secure" "1"
        fi
    fi
fi

write_status "$MOD_VC" "false" "$BOOT_TIME" "true" "$props_json" "$compat_cleaned"
exit 0
