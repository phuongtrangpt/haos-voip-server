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
    adb exec-out run-as "$package" cat databases/phonebook.db > "$work/$1.db"
    if adb shell -T "run-as $package test -s databases/phonebook.db-wal"; then
        adb exec-out run-as "$package" cat databases/phonebook.db-wal > "$work/$1.db-wal"
    fi
}

# Keep the conversation, contact and grid fixtures created by the startup test.
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat shared_prefs/voip.xml > "$work/fixture.xml"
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
ET.SubElement(root, "boolean", name="sip_tls", value="true")
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
adb shell -T "run-as $package sh -c 'cat > shared_prefs/voip.xml'" < "$work/fixture.xml"
adb shell pm grant "$package" android.permission.RECORD_AUDIO
adb shell pm grant "$package" android.permission.POST_NOTIFICATIONS
snapshot before

# A real package replacement with no permission-grant flags and no data reset.
adb install -r "$apk"
adb shell am start -W -n "$package/.MainActivity" >/dev/null
snapshot after

python3 - "$work" <<'PY'
from pathlib import Path
from contextlib import closing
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

for stage in ("before", "after"):
    dump = (work / f"{stage}.package").read_text()
    for permission, granted in (("RECORD_AUDIO", "true"), ("POST_NOTIFICATIONS", "true")):
        assert f"android.permission.{permission}: granted={granted}" in dump, (
            f"{permission} state changed or missing: {stage}"
        )

def ringtone_channel(stage):
    dump = (work / f"{stage}.notifications").read_text()
    channel = re.search(r"NotificationChannel\{mId='incoming_calls_ringtone'[^\n]*", dump)
    assert channel, f"Incoming-call channel missing: {stage}"
    return channel[0]

assert ringtone_channel("before") == ringtone_channel("after"), "Incoming-call channel changed during upgrade"

with closing(sqlite3.connect(work / "before.db")) as before_db, closing(sqlite3.connect(work / "after.db")) as after_db:
    for table in ("contacts", "messages", "calls"):
        query = f"SELECT * FROM {table} ORDER BY rowid"
        previous = before_db.execute(query).fetchall()
        assert previous and after_db.execute(query).fetchall() == previous, f"Data changed during upgrade: {table}"
PY
echo "PASS: installed over alpha.29 and retained settings, permission states and incoming-call channel"
