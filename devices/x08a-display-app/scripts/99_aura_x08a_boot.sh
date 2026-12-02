#!/system/bin/sh
# Magisk service.d script for Aura Grid X08A (deployed to /data/adb/service.d/99_aura_x08a_boot.sh)
# Ensures OTA lock, mivpm release, TAS5805M speaker amp enablement, default volume, and app launch.

DEFAULT_VOLUME=14
APP_PKG="com.auragrid.x08a"
APP_ACTIVITY="com.auragrid.x08a/.MainActivity"
OTA_PKG="com.xiaomi.mico.romupdate"
LOG_FILE="/data/local/tmp/aura_x08a_boot.log"

export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/data/adb/magisk:$PATH

(
    : > "$LOG_FILE" 2>/dev/null || true
    chmod 0644 "$LOG_FILE" 2>/dev/null || true

    log() {
        printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 'boot')" "$1" >> "$LOG_FILE"
    }

    log "=== Aura X08A boot persistence start ==="

    waited=0
    while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; do
        if [ "$waited" -ge 90 ]; then
            break
        fi
        sleep 1
        waited=$((waited + 1))
    done
    log "sys.boot_completed=$(getprop sys.boot_completed 2>/dev/null) after ${waited}s"

    # Wait for init.project.rc (mivpm), audioserver, and micolauncher cold start
    sleep 5

    enforce_ota_guard() {
        stop update_engine >/dev/null 2>&1 || true
        if pm path "$OTA_PKG" >/dev/null 2>&1; then
            if ! pm list packages -d 2>/dev/null | grep -q "^package:${OTA_PKG}$"; then
                log "Disabling ${OTA_PKG}..."
                pm disable-user --user 0 "$OTA_PKG" >> "$LOG_FILE" 2>&1 || true
            fi
            am force-stop "$OTA_PKG" >/dev/null 2>&1 || true
        fi
    }

    enforce_audio_and_mic() {
        stop mivpm >/dev/null 2>&1 || true
        if [ "$(getprop init.svc.mivpm 2>/dev/null)" = "running" ]; then
            sleep 1
            stop mivpm >/dev/null 2>&1 || true
        fi

        if ! tinymix "Ext Spk Amp Switch" 1 >> "$LOG_FILE" 2>&1; then
            tinymix 31 1 >> "$LOG_FILE" 2>&1 || true
        fi

        audio_wait=0
        while ! service check audio 2>/dev/null | grep -q "found"; do
            if [ "$audio_wait" -ge 15 ]; then
                log "WARN: audio service not found after 15s"
                break
            fi
            sleep 1
            audio_wait=$((audio_wait + 1))
        done

        cur_vol="$(media volume --stream 3 --get 2>&1 || true)"
        if ! printf '%s' "$cur_vol" | grep -q "volume is ${DEFAULT_VOLUME} "; then
            media volume --show --stream 3 --set "$DEFAULT_VOLUME" >> "$LOG_FILE" 2>&1 || true
        fi
    }

    ensure_app_foreground() {
        if ! pm path "$APP_PKG" >/dev/null 2>&1; then
            log "WARN: ${APP_PKG} not installed, skipping launch"
            return 0
        fi
        pm grant "$APP_PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
        pm grant "$APP_PKG" android.permission.ACCESS_COARSE_LOCATION >/dev/null 2>&1 || true
        if ! dumpsys activity activities 2>/dev/null | grep -E "mResumedActivity|mFocusedActivity" | grep -q "$APP_PKG"; then
            input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
            am start -n "$APP_ACTIVITY" >> "$LOG_FILE" 2>&1 || true
        fi
    }

    log "Initial pass..."
    enforce_ota_guard
    enforce_audio_and_mic
    ensure_app_foreground

    sleep 8
    log "Guard pass 1 (+8s)..."
    enforce_ota_guard
    enforce_audio_and_mic
    ensure_app_foreground

    sleep 10
    log "Guard pass 2 (+18s)..."
    enforce_ota_guard
    enforce_audio_and_mic
    ensure_app_foreground

    log "Snapshot: init.svc.update_engine=$(getprop init.svc.update_engine 2>/dev/null)"
    log "Snapshot: init.svc.mivpm=$(getprop init.svc.mivpm 2>/dev/null)"
    log "Snapshot: tinymix31=$(tinymix 31 2>&1 | tr '\n' ' ')"
    log "Snapshot: volume=$(media volume --stream 3 --get 2>&1 | tr '\n' ' ')"
    log "Snapshot: disabled=$(pm list packages -d 2>&1 | tr '\n' ' ')"
    log "Snapshot: focus=$(dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|mFocusedActivity' | head -n 3 | tr '\n' ' ')"
    log "=== Aura X08A boot persistence done ==="
) >/dev/null 2>&1 &
