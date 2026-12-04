#!/usr/bin/env bash
set -euo pipefail
package=vn.vietphuong.voip
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
candidate=android/app/build/outputs/apk/debug/app-debug.apk
previous=${1:-}
adb install -g "${previous:-$candidate}"
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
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
    if [[ -s "$work/screen.xml" ]]; then
        python3 - "$work/screen.xml" <<'PYTHON'
import sys
import xml.etree.ElementTree as ET

for node in ET.parse(sys.argv[1]).iter("node"):
    label = node.get("text") or node.get("content-desc")
    if label:
        print(label)
PYTHON
    fi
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

start_app() {
    adb shell am start -W -n "$package/.MainActivity" >/dev/null
}

echo "Verify the navigation position across tabs"
start_app
wait_node "Call Gia đình" >/dev/null
nav_before=$(wait_node "Lịch sử")
tap_node "Chat"
wait_node "Chưa có đoạn chat" >/dev/null
test "$(wait_node "Lịch sử")" = "$nav_before"
tap_node "Danh bạ"
wait_node "Chưa có liên hệ" >/dev/null
test "$(wait_node "Lịch sử")" = "$nav_before"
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
wait_node "Lưu và sao chép mã thiết bị" >/dev/null
adb shell cmd uimode night yes >/dev/null
wait_node "Lưu và sao chép mã thiết bị" >/dev/null
adb shell cmd uimode night no >/dev/null
tap_node "Gia đình"

# Seed the database created by the app, then restart to verify persisted conversations.
adb shell am force-stop "$package"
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
    db.execute("INSERT INTO calls (number, incoming, time, seconds, status) VALUES (?, ?, ?, ?, ?)",
               ("102", 0, 1700000000000, 23, "Đã kết nối"))
    db.execute("INSERT INTO messages (id, peer, incoming, time, body, status) VALUES (?, ?, ?, ?, ?, ?)",
               ("smoke-test", "102", 1, 1700000000000, "Chào cả nhà!", "sent"))
PY
adb shell -T "run-as $package rm -f databases/phonebook.db-wal databases/phonebook.db-shm"
adb shell -T "run-as $package sh -c 'cat > databases/phonebook.db'" < "$work/phonebook.db"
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
tap_node "Chat"
tap_node "Máy bàn · 102"
wait_node "Chào cả nhà!" >/dev/null
tap_node "Gia đình"
tap_node "Chat"
wait_node "Chào cả nhà!" >/dev/null
echo "PASS: contact grid, saved layout, fixed tabs and persisted chat"

if [[ -n "$previous" ]]; then
    bash android/test-upgrade.sh "$candidate"
    wait_node "Call Gia đình" >/dev/null
    tap_node "Chat"
    tap_node "Máy bàn · 102"
    wait_node "Chào cả nhà!" >/dev/null
fi

echo "Verify the permission settings page"
adb shell am force-stop "$package"
start_app
tap_node "Gia đình"
tap_node "Cài đặt"
tap_node "Quyền ứng dụng"
wait_node "Thiết lập tất cả quyền cần thiết" >/dev/null
adb shell cmd uimode night yes >/dev/null
wait_node "Thiết lập tất cả quyền cần thiết" >/dev/null
adb shell cmd uimode night no >/dev/null
echo "Verify microphone denial after permission revocation"
adb shell pm revoke "$package" android.permission.RECORD_AUDIO
adb shell am force-stop "$package"
start_app
tap_node "Gia đình"
tap_node "Cài đặt"
tap_node "Quyền ứng dụng"
wait_node "Cấp quyền Micro" >/dev/null
tap_node "Cấp quyền Micro"
adb shell uiautomator dump /sdcard/voip-prompt.xml >/dev/null
adb exec-out cat /sdcard/voip-prompt.xml > "$work/prompt.xml"
read -r deny_x deny_y < <(python3 - "$work/prompt.xml" <<'PYTHON'
import re
import sys
import xml.etree.ElementTree as ET

button = next(node for node in ET.parse(sys.argv[1]).iter("node")
              if node.get("resource-id", "").endswith(":id/permission_deny_button"))
x1, y1, x2, y2 = map(int, re.findall(r"\d+", button.get("bounds")))
print((x1 + x2) // 2, (y1 + y2) // 2)
PYTHON
)
adb shell input tap "$deny_x" "$deny_y"
wait_node "Cấp quyền Micro" >/dev/null
adb shell pm grant "$package" android.permission.RECORD_AUDIO
echo "PASS: permission page navigation, recreation and microphone denial"
