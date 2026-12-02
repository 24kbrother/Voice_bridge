#!/bin/bash
set -euo pipefail

DEVICE="${1:-10.0.0.92:5555}"
MOD_DIR="/data/adb/modules/aura_x08a_os"

echo "=== 1. Connecting to X08A ($DEVICE) ==="
adb connect "$DEVICE" || true
adb -s "$DEVICE" wait-for-device

echo "=== 2. Verifying Magisk root ==="
adb -s "$DEVICE" shell "su -c id"

echo "=== 3. Checking Aura-X08A-Display HOME capability before debloat ==="
HOME_MATCHES="$(adb -s "$DEVICE" shell "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME" | tr -d '\r')"
echo "$HOME_MATCHES"
if ! printf '%s\n' "$HOME_MATCHES" | grep -q "com.auragrid.x08a/.MainActivity"; then
    echo "ERROR: com.auragrid.x08a/.MainActivity is not registered as HOME! Aborting module install."
    exit 1
fi

echo "=== 4. Deploying Magisk Systemless Clean OS module ($MOD_DIR) ==="
adb -s "$DEVICE" shell "su -c '
set -e
rm -rf \"$MOD_DIR\"
mkdir -p \"$MOD_DIR\"
cat > \"$MOD_DIR/module.prop\" <<\"EOF\"
id=aura_x08a_os
name=Aura Grid X08A Clean OS
version=v1.0
versionCode=1
author=AuraGrid
description=Systemless debloat for X08A dedicated Aura Grid AI terminal (100% reversible)
EOF

DEBLOAT_DIRS=\"
system/priv-app/MicoRomUpdate
system/app/MicoLauncher
system/app/MiSmartHome
system/app/QuickApp
system/app/MicoFeedback
system/app/MicoVoipListener
system/app/MicoVoip
system/app/MicoScreenSaver
system/app/MicoAppStore
system/app/MiConnectService
system/app/MeshGateway
system/app/MiGallery
system/app/MiVisualAlgo
system/app/mqtt.service.application
system/app/TxAiAgent
system/app/TxVideo
system/app/Youku
system/app/iQIYISDK
system/app/xiaoxun
\"

for d in \$DEBLOAT_DIRS; do
    mkdir -p \"$MOD_DIR/\$d\"
    touch \"$MOD_DIR/\$d/.replace\"
done

chown -R root:root \"$MOD_DIR\"
find \"$MOD_DIR\" -type d -exec chmod 0755 {} +
find \"$MOD_DIR\" -type f -exec chmod 0644 {} +

echo \"Module files created:\"
find \"$MOD_DIR\" -maxdepth 3 -name \".replace\" | sort
echo \"module.prop:\"
cat \"$MOD_DIR/module.prop\"
'"
