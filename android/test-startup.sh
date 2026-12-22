#!/usr/bin/env bash
set -euo pipefail
package=vn.vietphuong.voip
work=$(mktemp -d)
trap 'adb shell cmd uimode night no >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
candidate=android/app/build/outputs/apk/debug/app-debug.apk
# Tùy chọn: APK bản trước (alpha.34) để kiểm thử cài đè giữ dữ liệu.
previous=${1:-}
adb install -g "$candidate"
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell cmd uimode night no >/dev/null
adb logcat -c

snapshot() {
    adb shell uiautomator dump /sdcard/voip-start.xml >/dev/null
    adb exec-out cat /sdcard/voip-start.xml > "$work/screen.xml"
}

find_node() {
    python3 - "$work/screen.xml" "$1" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET

for node in ET.parse(sys.argv[1]).iter("node"):
    if sys.argv[2].casefold() in (node.get("text", "").casefold(), node.get("content-desc", "").casefold()):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "")))
        print((x1+x2)//2, (y1+y2)//2)
        break
else:
    raise SystemExit(1)
PY
}

wait_node() {
    for attempt in {1..6}; do
        if snapshot && find_node "$1"; then return 0; fi
    done
    echo "Missing UI element: $1" >&2
    adb logcat -d AndroidRuntime:E '*:S' >&2
    return 1
}

# Màn hình nhỏ có thể phải cuộn mới thấy phần tử.
scroll_to_node() {
    local width height
    read -r width height <<< "$(adb shell wm size | tail -1 | grep -o '[0-9]*x[0-9]*' | tr 'x' ' ')"
    for attempt in {1..6}; do
        if snapshot && find_node "$1"; then return 0; fi
        adb shell input swipe $((width/2)) $((height*6/10)) $((width/2)) $((height*3/10)) 300
    done
    echo "Missing UI element after scrolling: $1" >&2
    adb logcat -d AndroidRuntime:E '*:S' >&2
    return 1
}

assert_contact_card_shape() {
    wait_node "Gọi Máy bàn, máy lẻ 102" >/dev/null
    python3 - "$work/screen.xml" <<'PYTHON'
import re
import sys
import xml.etree.ElementTree as ET

card = next(node for node in ET.parse(sys.argv[1]).iter("node")
            if node.get("content-desc") == "Gọi Máy bàn, máy lẻ 102")
left, top, right, bottom = map(int, re.findall(r"\d+", card.get("bounds", "")))
assert bottom - top >= right - left, f"Family card must be square or taller: {card.get('bounds')}"
PYTHON
}

tap_node() {
    local point
    point=$(wait_node "$1")
    read -r x y <<< "$point"
    adb shell input tap "$x" "$y"
}

tap_scrolled_node() {
    local point
    point=$(scroll_to_node "$1")
    read -r x y <<< "$point"
    adb shell input tap "$x" "$y"
}

seed_database() {
    adb shell am force-stop "$package"
    rm -f "$work/phonebook.db" "$work/phonebook.db-wal"
adb exec-out run-as "$package" cat databases/phonebook.db > "$work/phonebook.db"
if adb shell -T "run-as $package test -s databases/phonebook.db-wal"; then
    adb exec-out run-as "$package" cat databases/phonebook.db-wal > "$work/phonebook.db-wal"
fi
python3 - "$work/phonebook.db" <<'PY'
from contextlib import closing
import sqlite3
import sys

with closing(sqlite3.connect(sys.argv[1])) as db, db:
    db.execute("INSERT INTO contacts VALUES (?, ?, ?)", ("102", "Máy bàn", ""))
    db.execute("INSERT INTO messages (id, peer, incoming, time, body, status) VALUES (?, ?, ?, ?, ?, ?)",
               ("smoke-test", "102", 1, 1700000000000, "Chào cả nhà!", "sent"))
    db.execute("INSERT INTO calls (number, incoming, time, seconds, status) VALUES (?, ?, ?, ?, ?)",
               ("102", 1, 1700000000000, 0, "Không kết nối"))
    db.execute("INSERT INTO calls (number, incoming, time, seconds, status) VALUES (?, ?, ?, ?, ?)",
               ("102", 0, 1699999000000, 12, "Đã kết nối"))
PY
adb shell -T "run-as $package rm -f databases/phonebook.db-wal databases/phonebook.db-shm"
adb shell -T "run-as $package sh -c 'cat > databases/phonebook.db'" < "$work/phonebook.db"
}

# Hộp thoại cập nhật tự động (gọi GitHub thật) không được chen vào kiểm thử giao diện.
disable_auto_update() {
    adb shell "run-as $package mkdir -p shared_prefs"
    printf '%s\n' '<?xml version="1.0" encoding="utf-8"?><map><boolean name="auto_check" value="false" /></map>' \
        | adb shell -T "run-as $package sh -c 'cat > shared_prefs/update.xml'"
}

start_app() {
    adb shell am start -W -n "$package/.MainActivity" >/dev/null
}

echo "Verify the three tabs and the top bar"
disable_auto_update
start_app
wait_node "Call Gia đình" >/dev/null
wait_node "Chưa có liên hệ" >/dev/null
wait_node "Gia đình" >/dev/null
wait_node "Bàn phím số" >/dev/null
nav_before=$(wait_node "Lịch sử")
tap_node "Chat"
wait_node "Chưa có đoạn chat" >/dev/null
test "$(wait_node "Lịch sử")" = "$nav_before"
tap_node "Bàn phím số"
wait_node "Xóa số" >/dev/null
test "$(wait_node "Lịch sử")" = "$nav_before"
tap_node "Lịch sử"
wait_node "Chưa có cuộc gọi" >/dev/null
tap_node "Gia đình"
wait_node "Call Gia đình" >/dev/null

echo "Verify the directory form survives Activity recreation"
tap_node "Cài đặt"
tap_node "Đồng bộ danh bạ"
tap_node "https://danhba.vietphuong.io.vn"
adb shell input keyevent KEYCODE_MOVE_END
adb shell input text .test
adb shell input keyevent KEYCODE_BACK
wait_node "https://danhba.vietphuong.io.vn.test" >/dev/null
adb shell cmd uimode night yes >/dev/null
wait_node "Lưu và đồng bộ" >/dev/null
wait_node "https://danhba.vietphuong.io.vn.test" >/dev/null
adb shell cmd uimode night no >/dev/null
tap_node "‹ Cài đặt"
tap_node "Tài khoản"
scroll_to_node "Lưu tài khoản" >/dev/null
adb shell cmd uimode night yes >/dev/null
scroll_to_node "Lưu tài khoản" >/dev/null
adb shell cmd uimode night no >/dev/null
tap_node "Gia đình"

# Seed the database created by the app, then restart to verify persisted conversations.
seed_database
start_app
assert_contact_card_shape
tap_node "Chọn bố cục lưới"
tap_node "12 ô · 3 × 4"
assert_contact_card_shape
adb shell am force-stop "$package"
start_app
tap_node "Chọn bố cục lưới"
wait_node "12 ô · 3 × 4" >/dev/null
adb exec-out run-as "$package" cat shared_prefs/voip.xml > "$work/prefs.xml"
python3 - "$work/prefs.xml" <<'PYTHON'
import sys
import xml.etree.ElementTree as ET

settings = ET.parse(sys.argv[1])
assert settings.find("./int[@name='family_grid_capacity']").get("value") == "12"
PYTHON
adb shell input keyevent KEYCODE_BACK

for night in no yes; do
    echo "Verify family, keypad and history (night=$night)"
    adb shell cmd uimode night "$night" >/dev/null
    tap_node "Gia đình"
    assert_contact_card_shape
    tap_node "Bàn phím số"
    wait_node "Xóa số" >/dev/null
    for digit in 1 0 2; do tap_scrolled_node "$digit"; done
    wait_node "Máy bàn" >/dev/null
    # Xóa hết để vòng sau bắt đầu từ số trống.
    for digit in 1 2 3; do tap_scrolled_node "Xóa số"; done
    tap_node "Lịch sử"
    wait_node "Gọi nhỡ" >/dev/null
    wait_node "Gọi đi" >/dev/null
done
adb shell cmd uimode night no >/dev/null

tap_node "Gia đình"
tap_node "Chat"
tap_node "Máy bàn · 102"
wait_node "Chào cả nhà!" >/dev/null
tap_node "Gia đình"
tap_node "Chat"
wait_node "Chào cả nhà!" >/dev/null

echo "Verify update button and permission center"
tap_node "Cài đặt"
scroll_to_node "Kiểm tra cập nhật" >/dev/null
tap_node "Gia đình"
tap_node "Cài đặt"
tap_scrolled_node "Quyền ứng dụng"
wait_node "Thiết lập tất cả quyền cần thiết" >/dev/null
scroll_to_node "Microphone. Đã cấp" >/dev/null
if (( $(adb shell getprop ro.build.version.sdk | tr -d '\r') >= 31 )); then
    adb shell pm revoke "$package" android.permission.BLUETOOTH_CONNECT
    adb shell am force-stop "$package"
    start_app
    tap_node "Cài đặt"
    tap_scrolled_node "Quyền ứng dụng"
    scroll_to_node "Bluetooth / Thiết bị lân cận. Chưa cấp hoặc bị giới hạn · Thiết lập" >/dev/null
fi

if [[ -n "$previous" ]]; then
    echo "Verify upgrade from alpha.34 keeps data"
    adb uninstall "$package" >/dev/null
    adb install -g "$previous"
    disable_auto_update
    start_app
    # Chờ bản cũ tạo xong cơ sở dữ liệu.
    wait_node "Call Gia đình" >/dev/null
    seed_database
    bash android/test-upgrade.sh "$candidate"
    start_app
    assert_contact_card_shape
    tap_node "Lịch sử"
    wait_node "Gọi nhỡ" >/dev/null
    wait_node "Gọi đi" >/dev/null
    tap_node "Chat"
    tap_node "Máy bàn · 102"
    wait_node "Chào cả nhà!" >/dev/null
fi
echo "PASS: three tabs, contact grid, keypad, history, saved layout, persisted chat and permissions"
