#!/system/bin/sh
# Run locally as Android's adb shell user, detached before updating the relay APK.
# This keeps executing when the old relay app (and its transport) is replaced.
set -eu
pm install -r /data/local/tmp/adb-relay-update.apk
pm grant dev.adbrelay android.permission.WRITE_SECURE_SETTINGS
existing="$(settings get secure enabled_accessibility_services)"
component='dev.adbrelay/dev.adbrelay.PairingAccessibilityService'
case "$existing" in ''|null) existing="$component";; *) case ":$existing:" in *":$component:"*) ;; *) existing="$existing:$component";; esac;; esac
settings put secure enabled_accessibility_services "$existing"
settings put secure accessibility_enabled 1
am start -n dev.adbrelay/.MainActivity
printf 'Update and accessibility bootstrap completed.\n'
# Press the app's own primary action once after this authorized upgrade. Resolve
# its bounds from the real UI instead of assuming a screen size or coordinates.
for attempt in 1 2 3 4 5; do
    sleep 2
    uiautomator dump /data/local/tmp/adb-relay-bootstrap-ui.xml >/dev/null 2>&1 || continue
    bounds="$(sed -n 's/.*text="Connect phone"[^>]*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p' /data/local/tmp/adb-relay-bootstrap-ui.xml)"
    if [ -n "$bounds" ]; then
        set -- $bounds
        input tap "$((($1 + $3) / 2))" "$((($2 + $4) / 2))"
        printf 'Started the one-click connection.\n'
        break
    fi
done
