#!/usr/bin/env bash
set -euo pipefail
apk=${1:?Candidate APK required}
package=vn.vietphuong.voip
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

snapshot() {
    adb exec-out run-as "$package" cat shared_prefs/voip.xml > "$work/$1.xml"
    adb shell dumpsys package "$package" > "$work/$1.package"
    adb shell dumpsys notification > "$work/$1.notifications"
}

# Giữ dữ liệu trò chuyện, danh bạ và lịch sử mà test-startup.sh đã nạp vào bản alpha.34.
adb shell am force-stop "$package"
if adb shell -T "run-as $package test -s shared_prefs/voip.xml"; then
    adb exec-out run-as "$package" cat shared_prefs/voip.xml > "$work/fixture.xml"
else
    printf '<map />\n' > "$work/fixture.xml"
fi
python3 - "$work/fixture.xml" <<'PY'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

path = Path(sys.argv[1])
tree = ET.parse(path)
root = tree.getroot()
settings = {
    "host": "sip.example.invalid",
    "extension": "101",
    "password": "fixture-sip-password",
    "project": "fixture-project",
    "app_id": "1:23456789:android:abcdef",
    "api_key": "fixture-key",
    "directory_url": "https://directory.example.invalid",
    "directory_token": "a" * 43,
    "directory_etag": "fixture-etag",
}
for key, value in settings.items():
    node = root.find(f"./*[@name='{key}']")
    if node is not None:
        root.remove(node)
    ET.SubElement(root, "string", name=key).text = value
for key, value in (("sip_tls", "true"), ("sip_registration_diagnostics", "true")):
    node = root.find(f"./*[@name='{key}']")
    if node is not None:
        root.remove(node)
    ET.SubElement(root, "boolean", name=key, value=value)
node = root.find("./*[@name='family_grid_capacity']")
if node is not None:
    root.remove(node)
ET.SubElement(root, "int", name="family_grid_capacity", value="12")
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
adb shell "run-as $package mkdir -p shared_prefs"
adb shell -T "run-as $package sh -c 'cat > shared_prefs/voip.xml'" < "$work/fixture.xml"
adb shell pm grant "$package" android.permission.RECORD_AUDIO
sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
if (( sdk >= 33 )); then adb shell pm grant "$package" android.permission.POST_NOTIFICATIONS; fi
snapshot before

# A real package replacement with no permission-grant flags and no data reset.
adb install -r "$apk"
adb shell am start -W -n "$package/.MainActivity" >/dev/null
# Đọc lại cơ sở dữ liệu sau khi bản mới đã mở.
sleep 3
adb shell am force-stop "$package"
snapshot after
adb exec-out run-as "$package" cat databases/phonebook.db > "$work/phonebook.db"
if adb shell -T "run-as $package test -s databases/phonebook.db-wal"; then
    adb exec-out run-as "$package" cat databases/phonebook.db-wal > "$work/phonebook.db-wal"
fi

python3 - "$work" "$sdk" <<'PY'
from contextlib import closing
from pathlib import Path
import sqlite3
import re
import sys
import xml.etree.ElementTree as ET

work = Path(sys.argv[1])

def preferences(path):
    return {node.attrib["name"]: (node.tag, node.attrib.get("value", node.text))
            for node in ET.parse(path).getroot()}

before = preferences(work / "before.xml")
after = preferences(work / "after.xml")
for key, value in before.items():
    assert after.get(key) == value, f"Setting changed during upgrade: {key}"

with closing(sqlite3.connect(work / "phonebook.db")) as db:
    assert db.execute("SELECT name FROM contacts WHERE number='102'").fetchone() == ("Máy bàn",)
    assert db.execute("SELECT body FROM messages WHERE id='smoke-test'").fetchone() == ("Chào cả nhà!",)
    assert db.execute("SELECT COUNT(*) FROM calls").fetchone()[0] == 2

required = ["RECORD_AUDIO"] + (["POST_NOTIFICATIONS"] if int(sys.argv[2]) >= 33 else [])
for stage in ("before", "after"):
    dump = (work / f"{stage}.package").read_text()
    for permission in required:
        assert f"android.permission.{permission}: granted=true" in dump, (
            f"{permission} state changed or missing: {stage}"
        )

def ringtone_channel(stage):
    dump = (work / f"{stage}.notifications").read_text()
    channel = re.search(r"NotificationChannel\{mId='incoming_calls_ringtone'[^\n]*", dump)
    assert channel, f"Incoming-call channel missing: {stage}"
    return channel[0]

assert ringtone_channel("before") == ringtone_channel("after"), "Incoming-call channel changed during upgrade"
PY
echo "PASS: installed over alpha.34 and retained settings, database, permission states and incoming-call channel"
