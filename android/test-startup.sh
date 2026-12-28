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

# Kiểm tra phần tử không còn trên màn hình (sau khi đã chụp lại cây giao diện).
assert_node_absent() {
    wait_node "Gọi Máy bàn, máy lẻ 102" >/dev/null
    snapshot
    if find_node "$1"; then
        echo "Unexpected UI element: $1" >&2
        return 1
    fi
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

# Ô nhập đầu tiên của màn hình (ô địa chỉ danh bạ không còn giá trị mặc định nên không tìm theo chữ).
first_edit_center() {
    python3 - "$work/screen.xml" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET

for node in ET.parse(sys.argv[1]).iter("node"):
    if node.get("class") == "android.widget.EditText":
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "")))
        print((x1+x2)//2, (y1+y2)//2)
        break
else:
    raise SystemExit(1)
PY
}

tap_first_edit() {
    local point
    for attempt in {1..6}; do
        if snapshot && point=$(first_edit_center); then
            read -r x y <<< "$point"
            adb shell input tap "$x" "$y"
            return 0
        fi
    done
    echo "Missing text field" >&2
    return 1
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
wait_node "Quét mã QR thiết lập" >/dev/null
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
tap_first_edit
adb shell input text "https://danhba.test"
adb shell input keyevent KEYCODE_BACK
wait_node "https://danhba.test" >/dev/null
adb shell cmd uimode night yes >/dev/null
wait_node "Lưu và đồng bộ" >/dev/null
wait_node "https://danhba.test" >/dev/null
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
# Đã có liên hệ thì khung thiết lập QR phải ẩn, lưới không bị chen chỗ.
assert_node_absent "Quét mã QR thiết lập"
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
wait_node "Đính kèm" >/dev/null
# Tin mới chọn người từ danh bạ (không gõ số): dòng có tên và số, chạm vào mở đúng đoạn chat.
tap_node "Danh sách đoạn chat"
tap_node "+ Tin mới"
wait_node "Máy bàn, máy lẻ 102" >/dev/null
tap_node "Máy bàn, máy lẻ 102"
wait_node "Đính kèm" >/dev/null
wait_node "Máy bàn" >/dev/null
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

# Mở cuộc gọi như người dùng: bàn phím số, bấm 1 0 2 rồi bấm Gọi (máy 102 không tồn tại cũng được). Bản lỗi văng ngay
# khi vẽ khung xem trước của màn hình cuộc gọi. Bước này xác nhận AnswerActivity đang resumed, xoay màn hình, rồi
# ra nền và quay lại bằng biểu tượng ứng dụng. Mọi lỗi đều kiểm tra PID và logcat để phân biệt VĂNG với không mở được.
#
# Kỳ vọng khi quay lại: MainActivity và AnswerActivity đều singleTask, cùng affinity mặc định của gói. Bấm biểu tượng
# đưa MainActivity lên và (theo singleTask) gỡ AnswerActivity khỏi đỉnh ngăn xếp. Vì vậy sau khi quay lại chỉ kiểm tra
# tiến trình còn sống, không văng và MainActivity resumed; không kỳ vọng AnswerActivity. Việc mở lại cuộc gọi bằng thông
# báo không tự động hóa được ở đây.
call_screen_resumed() {
    adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | grep -q "AnswerActivity"
}

app_pid() {
    adb shell pidof "$package" | tr -d '\r'
}

# In trạng thái khi thất bại để lần sau không phải đoán: VĂNG hay không mở được, activity, chữ trên màn hình, logcat.
report_call_failure() {
    local why=$1 pid
    pid=$(app_pid)
    if [[ -z "$pid" ]]; then
        echo "FAIL ($why): ứng dụng VĂNG, tiến trình không còn" >&2
    else
        echo "FAIL ($why): ứng dụng còn sống (PID $pid) nhưng không hiện màn hình cuộc gọi" >&2
    fi
    echo "--- activity đang resumed:" >&2
    adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" >&2 || true
    echo "--- chữ và mô tả trên màn hình:" >&2
    snapshot >/dev/null 2>&1 || true
    python3 -c 'import sys, xml.etree.ElementTree as ET
for node in ET.parse(sys.argv[1]).iter("node"):
    label = node.get("text", "") or node.get("content-desc", "")
    if label:
        print("  " + label)' "$work/screen.xml" >&2 || true
    echo "--- logcat (AndroidRuntime, UnsatisfiedLinkError, am_crash):" >&2
    adb logcat -d | grep -E "AndroidRuntime|UnsatisfiedLinkError|FATAL EXCEPTION" | tail -40 >&2 || true
    adb logcat -d -b events | grep "am_crash" | tail -5 >&2 || true
    return 1
}

# Kiểm tra sau mỗi bước: màn hình cuộc gọi còn resumed, PID không đổi, không có lỗi native hay crash.
call_check() {
    local label=$1 expected=$2 pid
    pid=$(app_pid)
    if [[ -z "$pid" ]]; then report_call_failure "VĂNG $label"; return 1; fi
    if [[ "$pid" != "$expected" ]]; then
        echo "FAIL ($label): ứng dụng đã VĂNG và được khởi động lại (PID $expected -> $pid)" >&2
        return 1
    fi
    if ! call_screen_resumed; then report_call_failure "không còn màn hình cuộc gọi $label"; return 1; fi
    if adb logcat -d | grep -E "UnsatisfiedLinkError|FATAL EXCEPTION" >&2 \
        || adb logcat -d -b events | grep -q "am_crash.*$package"; then
        echo "FAIL ($label): có lỗi native hoặc crash trong logcat" >&2
        return 1
    fi
}

verify_call_screen() (
    set -e
    echo "Verify call screen opens from keypad, survives rotation and background"
    # Dừng tiến trình trước khi ghi tệp cấu hình, để tiến trình không giữ bản cũ trong bộ nhớ.
    adb shell am force-stop "$package"
    had_prefs=$(adb shell "run-as $package test -f shared_prefs/voip.xml && echo yes" | tr -d '\r' || true)
    if [[ "$had_prefs" == "yes" ]]; then
        adb exec-out "run-as $package cat shared_prefs/voip.xml" > "$work/voip.bak"
    fi
    restore_call_test() {
        # Dừng tiến trình trước, rồi mới khôi phục tệp cấu hình cũ (nếu có) hoặc xóa tệp tạm.
        adb shell am force-stop "$package" >/dev/null || true
        adb shell settings put system user_rotation 0 >/dev/null || true
        adb shell settings put system accelerometer_rotation 1 >/dev/null || true
        if [[ "$had_prefs" == "yes" ]]; then
            adb shell -T "run-as $package sh -c 'cat > shared_prefs/voip.xml'" < "$work/voip.bak" || true
        else
            adb shell "run-as $package rm -f shared_prefs/voip.xml" >/dev/null || true
        fi
    }
    trap restore_call_test EXIT
    printf '%s\n' '<?xml version="1.0" encoding="utf-8"?><map><string name="host">192.0.2.10</string><string name="extension">101</string><string name="password">kiemthu</string><string name="project"></string><string name="app_id"></string><string name="api_key"></string></map>' \
        | adb shell -T "run-as $package sh -c 'mkdir -p shared_prefs && cat > shared_prefs/voip.xml'"
    start_app
    wait_node "Call Gia đình" >/dev/null
    tap_node "Bàn phím số"
    wait_node "Xóa số" >/dev/null
    for digit in 1 0 2; do tap_scrolled_node "$digit"; done
    adb logcat -c
    tap_node "Gọi"
    for attempt in {1..8}; do
        if call_screen_resumed; then break; fi
        if [[ -z "$(app_pid)" ]]; then report_call_failure "mở cuộc gọi"; return 1; fi
        sleep 1
    done
    call_screen_resumed || report_call_failure "mở cuộc gọi"
    pid_call=$(app_pid)
    sleep 6
    call_check "sau khi mở cuộc gọi" "$pid_call"

    adb shell settings put system accelerometer_rotation 0
    adb shell settings put system user_rotation 1
    sleep 3
    call_check "sau khi xoay" "$pid_call"
    adb shell settings put system user_rotation 0

    adb shell input keyevent KEYCODE_HOME
    sleep 3
    # Quay lại bằng biểu tượng: MainActivity được đưa lên (singleTask gỡ màn hình cuộc gọi), tiến trình phải còn sống.
    adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1 >/dev/null
    sleep 3
    pid_back=$(app_pid)
    if [[ -z "$pid_back" ]]; then report_call_failure "sau khi ra nền và quay lại"; return 1; fi
    if [[ "$pid_back" != "$pid_call" ]]; then
        echo "FAIL (sau khi ra nền): ứng dụng đã VĂNG và được khởi động lại (PID $pid_call -> $pid_back)" >&2
        return 1
    fi
    if adb logcat -d | grep -E "UnsatisfiedLinkError|FATAL EXCEPTION" >&2 \
        || adb logcat -d -b events | grep -q "am_crash.*$package"; then
        echo "FAIL (sau khi ra nền): có lỗi native hoặc crash" >&2
        return 1
    fi
    echo "PASS: call dialed from keypad, rotation and background without crash"
)

verify_call_screen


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
