#!/system/bin/sh
# ThermalHunter Hide uninstall cleanup hook.

DATA_DIR="${DATA_DIR:-/data/adb/thermalhunter_hide}"

rm -f "$DATA_DIR/.booting" "$DATA_DIR/status.json"
if [ -n "$DATA_DIR" ] && [ "$DATA_DIR" != "/" ]; then
    rm -rf "$DATA_DIR"
fi
exit 0
