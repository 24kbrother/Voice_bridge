#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEVICE="${1:-10.0.0.92:5555}"
BOOT_SCRIPT_LOCAL="${SCRIPT_DIR}/99_aura_x08a_boot.sh"
BOOT_SCRIPT_TMP="/data/local/tmp/99_aura_x08a_boot.sh"
BOOT_SCRIPT_DEST="/data/adb/service.d/99_aura_x08a_boot.sh"

echo "=== 1. Connecting to X08A ($DEVICE) ==="
adb connect "$DEVICE" || true
adb -s "$DEVICE" wait-for-device

echo "=== 2. Verifying Magisk root ==="
adb -s "$DEVICE" shell "su -c id"

echo "=== 3. Disabling Xiaomi OTA (romupdate & update_engine) ==="
adb -s "$DEVICE" shell "su -c 'if pm path com.xiaomi.mico.romupdate >/dev/null 2>&1; then pm disable-user --user 0 com.xiaomi.mico.romupdate || true; am force-stop com.xiaomi.mico.romupdate || true; else echo \"com.xiaomi.mico.romupdate already removed by Magisk module\"; fi; stop update_engine'"

echo "=== 4. Deploying Magisk service.d boot script ==="
adb -s "$DEVICE" push "$BOOT_SCRIPT_LOCAL" "$BOOT_SCRIPT_TMP"
adb -s "$DEVICE" shell "su -c 'mkdir -p /data/adb/service.d && cp \"$BOOT_SCRIPT_TMP\" \"$BOOT_SCRIPT_DEST\" && chown root:root \"$BOOT_SCRIPT_DEST\" && chmod 0755 \"$BOOT_SCRIPT_DEST\" && rm -f \"$BOOT_SCRIPT_TMP\"'"

echo "=== 5. Verification summary ==="
adb -s "$DEVICE" shell "su -c '
ls -la \"$BOOT_SCRIPT_DEST\"
echo \"Disabled packages:\"
pm list packages -d
echo \"init.svc.update_engine: \$(getprop init.svc.update_engine)\"
echo \"init.svc.mivpm: \$(getprop init.svc.mivpm)\"
tinymix 31
media volume --stream 3 --get
'"
