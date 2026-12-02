#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")"
DEVICE="10.0.0.92:5555"

echo "=== 1. Syncing source to 10.0.0.60 ==="
rsync -avz --exclude='.gradle' --exclude='build' --exclude='app/build' --exclude='outputs' --exclude='.DS_Store' \
  ./ root@10.0.0.60:/root/x08a-display-app/

echo "=== 2. Building APK on 10.0.0.60 ==="
ssh root@10.0.0.60 "cd /root/x08a-display-app && export ANDROID_HOME=/usr/lib/android-sdk && /opt/gradle-8.2/bin/gradle assembleDebug"

echo "=== 3. Pulling APK ==="
mkdir -p outputs
scp root@10.0.0.60:/root/x08a-display-app/app/build/outputs/apk/debug/app-debug.apk outputs/x08a-display-debug.apk
ls -lh outputs/x08a-display-debug.apk

echo "=== 4. Installing & Launching on X08A ($DEVICE) ==="
adb connect "$DEVICE" || true
adb -s "$DEVICE" install -r outputs/x08a-display-debug.apk
adb -s "$DEVICE" shell "pm grant com.auragrid.x08a android.permission.RECORD_AUDIO || true"
adb -s "$DEVICE" shell "su -c 'stop mivpm || true'"
adb -s "$DEVICE" shell "input keyevent KEYCODE_WAKEUP; am start -n com.auragrid.x08a/.MainActivity"
