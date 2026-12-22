"""API 8200 và web quản trị 8098: phân tích đầu ra Asterisk, CSRF, lọc nguồn, không lộ bí mật.

Cần Linux (targets.py dùng fcntl).
"""

import ipaddress
import json
from pathlib import Path
import re
import sqlite3
import sys
from tempfile import TemporaryDirectory
import threading
import time
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import admin
import run
import services
import targets

SECRET = "test_internal_secret_0123456789abcdef"
PASSWORD = "test_only_password_101"
TOKEN = "test_manual_token_101_abcdefghij"
CONTACTS = """
  Contact:  <Aor/ContactUri..............................> <Hash....> <Status> <RTT(ms)..>
  Contact:  101/sip:101@192.168.1.5:5060               2230633707 NonQual         nan
  Contact:  103/sip:103@192.168.1.7:5060               2230633708 Unavail         nan
"""
HINTS = """
101@internal                  : PJSIP/101&Custom:voip-101     State:InUse&Ringing    Presence:not_set  Watchers  0
102@internal                  : PJSIP/102&Custom:voip-102     State:Ringing          Presence:not_set  Watchers  0
103@internal                  : PJSIP/103&Custom:voip-103     State:Idle             Presence:not_set  Watchers  0
"""


def options():
    return {"lan_ip": "192.168.88.10", "lan_subnet": "192.168.88.0/24", "internal_secret": SECRET,
            "extensions": [{"number": "101", "password": PASSWORD, "push_token": TOKEN},
                           {"number": "102", "password": "test_only_password_102"}]}


def cli(command):
    return CONTACTS if command == "pjsip show contacts" else HINTS


def fetch(url, data=None, headers=None):
    try:
        with urlopen(Request(url, data=data, headers=headers or {}), timeout=5) as response:
            return response.status, response.read().decode()
    except HTTPError as error:
        return error.code, error.read().decode()


def start(test, server):
    threading.Thread(target=server.serve_forever, daemon=True).start()
    test.addCleanup(server.server_close)
    test.addCleanup(server.shutdown)
    return f"http://127.0.0.1:{server.server_address[1]}"


class RegistrationTest(unittest.TestCase):
    def test_states(self):
        result = {item["number"]: (item["registered"], item["device_state"])
                  for item in services.registrations(["101", "102", "103", "104"], cli)}
        self.assertEqual(result, {"101": (True, "ringing"), "102": (False, "ringing"),
                                  "103": (False, "unavailable"), "104": (False, "unavailable")})
        self.assertEqual(services.device_state("InUse", False), "inuse")
        self.assertEqual(services.device_state("Idle", True), "idle")

    def test_api_requires_secret_and_returns_contract(self):
        server = services.api_server("127.0.0.1", SECRET, port=0)
        base = start(self, server) + "/internal/v1"
        authorized = {"Authorization": f"Bearer {SECRET}"}
        with patch.object(services, "asterisk_cli", cli), \
                patch.object(targets, "load_options", options):
            self.assertEqual(fetch(f"{base}/registrations")[0], 401)
            self.assertEqual(fetch(f"{base}/registrations", headers={"Authorization": "Bearer x"})[0], 401)
            status, body = fetch(f"{base}/registrations", headers=authorized)
            self.assertEqual(status, 200)
            self.assertEqual(json.loads(body)["registrations"][0],
                             {"number": "101", "registered": True, "device_state": "ringing"})
            self.assertEqual(json.loads(fetch(f"{base}/health", headers=authorized)[1]),
                             {"version": 1, "asterisk": "up"})
            server.allowed = (services.SUPERVISOR_NETWORK,)
            self.assertEqual(fetch(f"{base}/health", headers=authorized)[0], 403)

    def test_api_never_binds_outside_supervisor_network(self):
        self.assertEqual(services.api_address({}), "172.30.32.1")
        self.assertEqual(services.api_address({"api_bind": "127.0.0.1"}), "127.0.0.1")
        with patch.object(services, "log"):
            for unsafe in ("0.0.0.0", "192.168.88.10", "nonsense"):
                self.assertEqual(services.api_address({"api_bind": unsafe}), "172.30.32.1")


class WebTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name)
        self.running = options()
        self.stored = options()
        self.stored["push_extension"] = "101"
        self.commands = []
        self.server = admin.web_server("127.0.0.1", 0, (ipaddress.ip_network("127.0.0.1/32"),))
        self.base = start(self, self.server)
        real_write = run.write_configuration

        def supervisor(path, body=None):
            if body is None:
                return {"options": json.loads(json.dumps(self.stored))}
            self.stored = body["options"]
            return {}

        def write(effective, configuration, confdir=None):
            self.running = effective
            real_write(effective, configuration, self.folder)

        for target, name, value in (
                (run, "supervisor_request", supervisor), (run, "write_configuration", write),
                (targets, "load_options", lambda: self.running), (targets, "forget", lambda number: None),
                (services, "asterisk_cli", lambda command: self.commands.append(command) or cli(command)),
                (admin, "HISTORY", self.folder / "master.db")):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def post(self, action, **fields):
        fields.setdefault("csrf", admin.CSRF)
        return fetch(f"{self.base}/{action}", urlencode(fields).encode())

    def test_default_binds_and_accepts_only_ingress(self):
        self.assertEqual((admin.WEB_BIND, str(admin.INGRESS)), ("172.30.32.1", "172.30.32.2/32"))
        self.server.allowed = (admin.INGRESS,)
        self.assertEqual(fetch(self.base + "/")[0], 403)
        self.assertEqual(self.post("save", new="1", number="104", password=PASSWORD)[0], 403)

    def test_pages_never_show_secrets(self):
        for path in ("/", "/edit", "/edit?number=101", "/history"):
            status, body = fetch(self.base + path)
            self.assertEqual(status, 200, path)
            for secret in (PASSWORD, TOKEN, SECRET):
                self.assertNotIn(secret, body, path)
        self.assertIn("Đang bận", fetch(self.base + "/")[1])

    def test_csrf_is_required(self):
        self.assertEqual(self.post("delete", csrf="wrong", number="102")[0], 403)
        self.assertEqual(len(self.stored["extensions"]), 2)

    def test_add_edit_delete_saves_and_reloads(self):
        status, body = self.post("save", new="1", number="104", password="test_only_password_104")
        self.assertEqual(status, 200)
        self.assertIn("Đã lưu", body)
        self.assertNotIn("push_extension", self.stored)
        self.assertIn("[104](phone)", (self.folder / "pjsip.conf").read_text())
        self.assertEqual(self.commands[:2], ["module reload res_pjsip.so", "dialplan reload"])
        # Để trống mật khẩu và token là giữ nguyên.
        self.post("save", number="101", password="", push_token="")
        self.assertEqual(self.stored["extensions"][0]["password"], PASSWORD)
        self.assertEqual(self.stored["extensions"][0]["push_token"], TOKEN)
        self.post("save", number="101", remove_token="1")
        self.assertNotIn("push_token", self.stored["extensions"][0])
        self.assertIn("Đã xóa", self.post("delete", number="104")[1])
        self.assertEqual([a["number"] for a in self.stored["extensions"]], ["101", "102"])

    def test_invalid_changes_are_rejected_before_saving(self):
        for fields in ({"new": "1", "number": "101", "password": PASSWORD},
                       {"new": "1", "number": "1\n[x]", "password": PASSWORD},
                       {"number": "102", "password": "short"}):
            status, body = self.post("save", **fields)
            self.assertEqual(status, 400, fields)
            self.assertNotIn(PASSWORD, body)
        self.assertEqual(self.post("delete", number="102")[0], 400)   # phải còn ít nhất 2 máy
        self.assertEqual(self.stored["extensions"], options()["extensions"])
        self.assertEqual(self.commands, [])

    def test_secret_references_are_preserved(self):
        self.stored["extensions"][0]["password"] = "!secret sip_101"
        self.assertEqual(self.post("save", new="1", number="104", password="test_only_password_104")[0], 200)
        self.assertEqual(self.stored["extensions"][0]["password"], "!secret sip_101")
        self.assertIn(f"password={PASSWORD}", (self.folder / "pjsip.conf").read_text())

    def test_history_groups_records_and_prunes(self):
        path = self.folder / "master.db"
        connection = sqlite3.connect(path)
        with connection:
            connection.execute("CREATE TABLE cdr (calldate, answerdate, src, dst, duration, billsec, "
                               "disposition, uniqueid)")
            now = time.strftime("%Y-%m-%d %H:%M:%S")
            for row in (("2000-01-01 00:00:00", "101", "102", 0, "BUSY", "1"),
                        (now, "102", "101", 0, "NO ANSWER", "2"),
                        (now, "102", "101", 0, "NO ANSWER", "2"),
                        (now, "<b>", "102", 65, "ANSWERED", "3")):
                connection.execute("INSERT INTO cdr VALUES (?, '', ?, ?, ?, ?, ?, ?)",
                                   (row[0], row[1], row[2], row[3], row[3], row[4], row[5]))
        connection.close()
        rows, more = admin.history(0, path)
        self.assertEqual((len(rows), more), (3, False))
        body = fetch(self.base + "/history")[1]
        self.assertIn("1:05", body)
        self.assertNotIn("<b>", re.sub(r"<b>\d+</b>", "", body))
        admin.prune_history(90, path)
        self.assertEqual(len(admin.history(0, path)[0]), 2)


if __name__ == "__main__":
    unittest.main()
