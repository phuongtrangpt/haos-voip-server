#!/usr/bin/env bash
set -euo pipefail
package=vn.vietphuong.voip
adb install -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
adb shell am start -W -n "$package/.MainActivity"
for attempt in {1..8}; do
    adb shell uiautomator dump /sdcard/voip-start.xml >/dev/null
    if adb shell cat /sdcard/voip-start.xml | grep -F 'text="Nhập số máy lẻ"' >/dev/null; then
        exit 0
    fi
done
adb logcat -d AndroidRuntime:E '*:S'
exit 1
