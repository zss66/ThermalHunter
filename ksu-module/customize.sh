#!/system/bin/sh
# ThermalHunter Hide companion module installer hook.
# Initializes /data/adb/thermalhunter_hide with strict permissions while preserving user config.

MODDIR="${MODPATH:-$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)}"
DATA_DIR="${DATA_DIR:-/data/adb/thermalhunter_hide}"

print_msg() {
    if command -v ui_print >/dev/null 2>&1; then
        ui_print "$1"
    else
        printf '%s\n' "$1"
    fi
}

apply_perm() {
    _path="$1"
    _mode="$2"
    if command -v set_perm >/dev/null 2>&1; then
        set_perm "$_path" 0 0 "$_mode"
    else
        chmod "$_mode" "$_path"
    fi
}

mkdir -p "$DATA_DIR"
chmod 700 "$DATA_DIR"
chown 0:0 "$DATA_DIR" 2>/dev/null || true

CFG="$DATA_DIR/config.conf"
if [ ! -f "$CFG" ]; then
    TMP_CFG="$DATA_DIR/.config.conf.tmp.$$"
    cat > "$TMP_CFG" <<'EOF'
PROP_SPOOF=1
SPOOF_DEBUG_PROPS=0
CLEAN_COMPAT_RESIDUE=1
SUSFS_AUTO=1
TRICKY_SYNC=0
EOF
    chmod 600 "$TMP_CFG"
    chown 0:0 "$TMP_CFG" 2>/dev/null || true
    mv -f "$TMP_CFG" "$CFG"
    print_msg "- Created default config: $CFG"
else
    chmod 600 "$CFG"
    chown 0:0 "$CFG" 2>/dev/null || true
    print_msg "- Preserved existing config: $CFG"
fi

if [ -f "$DATA_DIR/targets.list" ]; then
    chmod 600 "$DATA_DIR/targets.list"
    chown 0:0 "$DATA_DIR/targets.list" 2>/dev/null || true
fi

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

# Reinstall/update clears any stale bootloop marker or safeMode latch.
rm -f "$DATA_DIR/.booting"
MOD_VC="$(read_version_code)"
TMP_STATUS="$DATA_DIR/.status.json.tmp.$$"
printf '{"moduleVersionCode":%s,"safeMode":false,"bootTime":0,"postFsRan":false,"serviceRan":false,"propsModified":[],"compatCleaned":false,"susfsDetected":false,"susfs4ksuActive":false,"susfsApplied":0,"trickySynced":0}\n' \
    "$MOD_VC" > "$TMP_STATUS"
chmod 600 "$TMP_STATUS"
chown 0:0 "$TMP_STATUS" 2>/dev/null || true
mv -f "$TMP_STATUS" "$DATA_DIR/status.json"

for _script in post-fs-data.sh service.sh uninstall.sh; do
    if [ -f "$MODDIR/$_script" ]; then
        apply_perm "$MODDIR/$_script" 0755
    fi
done

if [ -f "$MODDIR/module.prop" ]; then
    apply_perm "$MODDIR/module.prop" 0644
fi

print_msg "- ThermalHunter Hide installed"
