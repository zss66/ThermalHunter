#!/system/bin/sh
# ThermalHunter Hide post-boot hook.
# Clears the bootloop marker, applies scoped ksu_susfs paths, and syncs TrickyStore target.txt.
# Pure POSIX sh; never sources config.conf and never mutates susfs4ksu settings.

MODDIR="${MODDIR:-$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)}"
DATA_DIR="${DATA_DIR:-/data/adb/thermalhunter_hide}"
COMPAT_FILE="${COMPAT_FILE:-/data/local/tmp/thermalhunter_compat_enforce}"
TRICKY_DIR="${TRICKY_DIR:-/data/adb/tricky_store}"
MODULES_ROOT="${MODULES_ROOT:-/data/adb/modules}"
SYS_TH_DIR="${SYS_TH_DIR:-/data/system/thermalhunter}"
BOOT_WAIT_MAX="${BOOT_WAIT_MAX:-120}"

CFG="$DATA_DIR/config.conf"
TARGETS_FILE="$DATA_DIR/targets.list"
STATUS_FILE="$DATA_DIR/status.json"
BOOT_MARKER="$DATA_DIR/.booting"

mkdir -p "$DATA_DIR"
chmod 700 "$DATA_DIR"
chown 0:0 "$DATA_DIR" 2>/dev/null || true

for _f in "$CFG" "$TARGETS_FILE" "$STATUS_FILE"; do
    if [ -f "$_f" ]; then
        chmod 600 "$_f"
        chown 0:0 "$_f" 2>/dev/null || true
    fi
done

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

resolve_susfs() {
    if [ -n "${SUSFS_BIN:-}" ]; then
        [ -x "$SUSFS_BIN" ] && printf '%s' "$SUSFS_BIN"
        return 0
    fi
    if [ -x /data/adb/ksu/bin/ksu_susfs ]; then
        printf '%s' /data/adb/ksu/bin/ksu_susfs
        return 0
    fi
    command -v ksu_susfs 2>/dev/null || true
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

json_int() {
    _key="$1"
    _default="$2"
    if [ ! -f "$STATUS_FILE" ]; then
        printf '%s' "$_default"
        return 0
    fi
    _v="$(sed -n 's/.*"'"$_key"'"[ 	]*:[ 	]*\([0-9][0-9]*\).*/\1/p' "$STATUS_FILE" 2>/dev/null | head -n 1 | tr -d '\r')"
    case "$_v" in
        ''|*[!0-9]*) printf '%s' "$_default" ;;
        *) printf '%s' "$_v" ;;
    esac
}

json_bool() {
    _key="$1"
    _default="$2"
    if [ ! -f "$STATUS_FILE" ]; then
        printf '%s' "$_default"
        return 0
    fi
    _v="$(sed -n 's/.*"'"$_key"'"[ 	]*:[ 	]*\([a-z]*\).*/\1/p' "$STATUS_FILE" 2>/dev/null | head -n 1 | tr -d '\r')"
    case "$_v" in
        true|false) printf '%s' "$_v" ;;
        *) printf '%s' "$_default" ;;
    esac
}

json_props_array() {
    if [ ! -f "$STATUS_FILE" ]; then
        printf '[]'
        return 0
    fi
    _arr="$(sed -n 's/.*"propsModified"[ 	]*:[ 	]*\(\[[^]]*\]\).*/\1/p' "$STATUS_FILE" 2>/dev/null | head -n 1 | tr -d ' 	\r\n')"
    case "$_arr" in
        \[*\])
            case "$_arr" in
                *[!A-Za-z0-9._\",\[\]-]*) printf '[]' ;;
                *) printf '%s' "$_arr" ;;
            esac
            ;;
        *) printf '[]' ;;
    esac
}

trim_ws() {
    _s="$(printf '%s' "$1" | tr -d '\r')"
    _s="$(printf '%s' "$_s" | sed 's/^[ 	]*//;s/[ 	]*$//')"
    printf '%s' "$_s"
}

strip_tricky_suffix() {
    case "$1" in
        *!|*\?) printf '%s' "${1%?}" ;;
        *) printf '%s' "$1" ;;
    esac
}

is_safe_pkg() {
    case "$1" in
        ""|.*|*.|*..*|*[!A-Za-z0-9._-]*) return 1 ;;
        *.*) return 0 ;;
        *) return 1 ;;
    esac
}

case "$BOOT_WAIT_MAX" in
    ''|*[!0-9]*) BOOT_WAIT_MAX=120 ;;
esac

# Skip immediately if disabled (e.g., circuit breaker tripped in post-fs-data.sh).
if [ -f "$MODDIR/disable" ]; then
    exit 0
fi

GETPROP="$(resolve_getprop)"
boot_completed=0
if [ -n "$GETPROP" ]; then
    waited=0
    while :; do
        bc="$("$GETPROP" sys.boot_completed 2>/dev/null | tr -d '\r')"
        if [ "$bc" = "1" ]; then
            boot_completed=1
            break
        fi
        [ "$waited" -ge "$BOOT_WAIT_MAX" ] && break
        sleep 1
        waited=$((waited + 1))
    done
fi

# Never disarm the circuit breaker or run post-boot actions if boot did not complete.
if [ "$boot_completed" != "1" ]; then
    exit 0
fi

# Preserve fields recorded by post-fs-data.sh.
MOD_VC="$(json_int moduleVersionCode "$(read_version_code)")"
SAFE_MODE="$(json_bool safeMode false)"
if [ "$SAFE_MODE" = "true" ]; then
    exit 0
fi

# Boot completed and not in safe mode: disarm bootloop circuit breaker.
rm -f "$BOOT_MARKER"
BOOT_TIME="$(json_int bootTime "$(date +%s 2>/dev/null | tr -d '\r')")"
case "$BOOT_TIME" in
    ''|*[!0-9]*) BOOT_TIME=0 ;;
esac
POST_FS_RAN="$(json_bool postFsRan false)"
PROPS_MODIFIED="$(json_props_array)"
COMPAT_CLEANED="$(json_bool compatCleaned false)"

SUSFS_AUTO="$(read_flag SUSFS_AUTO 1)"
TRICKY_SYNC="$(read_flag TRICKY_SYNC 0)"

susfs4ksu_active="false"
if [ -d "$MODULES_ROOT/susfs4ksu" ] \
    && [ ! -f "$MODULES_ROOT/susfs4ksu/disable" ] \
    && [ ! -f "$MODULES_ROOT/susfs4ksu/remove" ]; then
    susfs4ksu_active="true"
fi

SUSFS="$(resolve_susfs)"
susfs_detected="false"
susfs_applied=0
if [ -n "$SUSFS" ]; then
    susfs_detected="true"
    if [ "$SUSFS_AUTO" = "1" ]; then
        if [ -e "$SYS_TH_DIR" ]; then
            if "$SUSFS" add_sus_path_loop "$SYS_TH_DIR" >/dev/null 2>&1 \
                || "$SUSFS" add_sus_path "$SYS_TH_DIR" >/dev/null 2>&1; then
                susfs_applied=$((susfs_applied + 1))
            fi
        fi
        if [ -e "$COMPAT_FILE" ] || [ -L "$COMPAT_FILE" ]; then
            if "$SUSFS" add_sus_path_loop "$COMPAT_FILE" >/dev/null 2>&1 \
                || "$SUSFS" add_sus_path "$COMPAT_FILE" >/dev/null 2>&1; then
                susfs_applied=$((susfs_applied + 1))
            fi
        fi
    fi
fi

tricky_synced=0
if [ "$TRICKY_SYNC" = "1" ] && [ -d "$TRICKY_DIR" ] && [ -f "$TARGETS_FILE" ]; then
    TARGET_TXT="$TRICKY_DIR/target.txt"
    NL='
'
    seen_bases="$NL"
    target_existed=0
    if [ -f "$TARGET_TXT" ]; then
        target_existed=1
        while IFS= read -r _raw || [ -n "$_raw" ]; do
            _line="$(trim_ws "$_raw")"
            case "$_line" in
                ""|\#*) continue ;;
            esac
            _base="$(strip_tricky_suffix "$_line")"
            if is_safe_pkg "$_base"; then
                seen_bases="${seen_bases}${_base}${NL}"
            fi
        done < "$TARGET_TXT"
    fi

    needs_leading_nl=0
    if [ "$target_existed" -eq 1 ] && [ -s "$TARGET_TXT" ]; then
        if [ -n "$(tail -c 1 "$TARGET_TXT" 2>/dev/null)" ]; then
            needs_leading_nl=1
        fi
    fi

    while IFS= read -r _raw || [ -n "$_raw" ]; do
        _entry="$(trim_ws "$_raw")"
        case "$_entry" in
            ""|\#*) continue ;;
        esac
        _base="$(strip_tricky_suffix "$_entry")"
        if ! is_safe_pkg "$_base"; then
            continue
        fi
        case "$seen_bases" in
            *"${NL}${_base}${NL}"*) continue ;;
        esac
        if [ "$needs_leading_nl" -eq 1 ]; then
            printf '\n' >> "$TARGET_TXT"
            needs_leading_nl=0
        fi
        printf '%s\n' "$_entry" >> "$TARGET_TXT"
        seen_bases="${seen_bases}${_base}${NL}"
        tricky_synced=$((tricky_synced + 1))
    done < "$TARGETS_FILE"

    if [ "$target_existed" -eq 0 ] && [ -f "$TARGET_TXT" ]; then
        chmod 600 "$TARGET_TXT"
        chown 0:0 "$TARGET_TXT" 2>/dev/null || true
    fi
fi

TMP_STATUS="$DATA_DIR/.status.json.tmp.$$"
printf '{"moduleVersionCode":%s,"safeMode":%s,"bootTime":%s,"postFsRan":%s,"serviceRan":true,"propsModified":%s,"compatCleaned":%s,"susfsDetected":%s,"susfs4ksuActive":%s,"susfsApplied":%s,"trickySynced":%s}\n' \
    "$MOD_VC" "$SAFE_MODE" "$BOOT_TIME" "$POST_FS_RAN" "$PROPS_MODIFIED" "$COMPAT_CLEANED" \
    "$susfs_detected" "$susfs4ksu_active" "$susfs_applied" "$tricky_synced" > "$TMP_STATUS"
chmod 600 "$TMP_STATUS"
chown 0:0 "$TMP_STATUS" 2>/dev/null || true
mv -f "$TMP_STATUS" "$STATUS_FILE"
exit 0
