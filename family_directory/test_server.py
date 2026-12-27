import base64
import hashlib
import io
import json
import logging
import os
import re
import sqlite3
import sys
import tempfile
import time
import unittest
from contextlib import contextmanager, redirect_stderr, redirect_stdout
from dataclasses import replace
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from unittest import mock

import server
import zxingcpp  # bộ giải mã QR thật, dùng để giải mã ngược nội dung mã QR
from live import Busy, Full, Limits, Live
from PIL import Image
from server import create_apps, create_internal_app, pair_secret
from waitress.server import create_server

SECRET = "noi-bo-" + "x" * 40
INTERNAL = {"Authorization": "Bearer " + SECRET}
PAIR_SECRET_VALUE = "A" * 43  # mã ghép hợp lệ về định dạng
PAIR_PATH = "/internal/v1/pair"
LAN_SOURCE = {"REMOTE_ADDR": "172.30.32.1"}  # địa chỉ tổng đài trong mạng host


class FakeVoip:
    """Tổng đài giả: GET /internal/v1/registrations, GET .../provisioning/<số>, POST /internal/v1/extensions."""

    def __init__(self):
        self.rows, self.body, self.status, self.delay, self.calls = [], None, 200, 0, []
        self.provisioned = {}  # số máy -> JSON provisioning; không có thì 404
        self.created, self.create_status = [], 201  # create_status 500 để giả lập tổng đài lỗi
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def reply(self, status, body):
                try:
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                except OSError:
                    pass

            def do_GET(self):
                fake.calls.append((self.path, self.headers.get("Authorization")))
                time.sleep(fake.delay)
                if self.path.startswith("/internal/v1/provisioning/"):
                    number = self.path.rsplit("/", 1)[1]
                    if number in fake.provisioned:
                        return self.reply(200, json.dumps(fake.provisioned[number]).encode())
                    return self.reply(404, b'{"error":{"code":"not_found"}}')
                body = fake.body if fake.body is not None else json.dumps(
                    {"version": 1, "generated_at": 1, "registrations": fake.rows}).encode()
                self.reply(fake.status, body)

            def do_POST(self):
                fake.calls.append((self.path, self.headers.get("Authorization")))
                length = int(self.headers.get("Content-Length") or 0)
                number = json.loads(self.rfile.read(length) or b"{}").get("number")
                if fake.create_status != 201:
                    return self.reply(fake.create_status, b"{}")
                if number in fake.created:
                    return self.reply(200, b"{}")
                fake.created.append(number)
                self.reply(201, b"{}")

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % self.server.server_port
        Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class DeviceTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name)
        self.voip = FakeVoip()
        self.addCleanup(self.voip.close)
        self.start()
        # 101 và 102 chung nhóm, 103 ở nhóm riêng.
        self.write(action="group_add", group_name="Nhà ngoại")
        self.write(action="group_add", group_name="Nhà nội")
        for number, group in [("101", "2"), ("102", "2"), ("103", "3")]:
            self.assertEqual(self.write(action="save", number=number, groups=[group],
                                        name="Máy " + number).status_code, 303)

    def start(self, secret=SECRET, url=None):
        admin, api = create_apps(self.folder, ingress_ip="127.0.0.1", internal_secret=secret,
                                 voip_url=url or self.voip.url)
        self.admin, self.api = admin.test_client(), api.test_client()
        app = create_internal_app(self.folder, secret)
        self.internal = app.test_client() if app else None

    def write(self, **fields):
        csrf = re.search(r'name="csrf" value="([^"]+)"', self.admin.get("/").get_data(as_text=True))[1]
        return self.admin.post("/", data=dict(csrf=csrf, **fields))

    def sql(self, statement, *values):
        connection = sqlite3.connect(self.folder / "directory.db")
        try:
            with connection:
                return connection.execute(statement, values).fetchall()
        finally:
            connection.close()

    def headers(self, number):
        token = self.sql("SELECT token FROM contacts WHERE number=?", number)[0][0]
        return {"Authorization": "Bearer " + token, "X-Family-Extension": number}

    def register(self, number, token=None, **extra):
        body = {"push_token": token or "fcm:" + number * 10, "platform": "android",
                "app_version": "0.2.0", "version_code": 28, **extra}
        return self.api.put("/v1/device/push-token", headers=self.headers(number), json=body)

    def beat(self, number, state="foreground"):
        return self.api.post("/v1/device/heartbeat", headers=self.headers(number), json={"app_state": state})

    def target(self, number):
        return self.internal.get("/internal/v1/push-targets/" + number, headers=INTERNAL)

    def presence(self, viewer="101"):
        with mock.patch.object(server, "REGISTRATION_CACHE", 0):
            response = self.api.get("/v1/presence", headers=self.headers(viewer))
        self.assertEqual(response.status_code, 200)
        return response.json

    def status(self):
        return self.presence()["statuses"]["102"]

    def test_register_move_delete_and_invalidate(self):
        self.assertEqual(self.target("102").json, {"version": 1, "number": "102", "push_token": None,
                                                   "managed": False, "updated_at": None})
        self.beat("102")  # nhịp tim không làm máy thành "managed"
        self.assertFalse(self.target("102").json["managed"])
        token = "Ab1_-:" * 700  # 4200 ký tự, quá giới hạn
        self.assertEqual(self.register("102", token).status_code, 400)
        token = token[:4096]
        response = self.register("102", token)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(set(response.json), {"version", "number", "updated_at"})
        self.assertEqual(self.target("102").json, {"version": 1, "number": "102", "push_token": token,
                                                   "managed": True, "updated_at": response.json["updated_at"]})
        self.assertEqual(self.register("101", token).status_code, 200)
        self.assertEqual(self.target("102").json, {"version": 1, "number": "102", "push_token": None,
                                                   "managed": True, "updated_at": None})
        self.assertEqual(self.target("101").json["push_token"], token)

        invalidate = "/internal/v1/push-targets/101/invalidate"
        self.assertEqual(self.internal.post(invalidate, headers=INTERNAL,
                                            json={"token_sha256": "0" * 64}).status_code, 204)
        self.assertEqual(self.target("101").json["push_token"], token)
        self.assertEqual(self.internal.post(invalidate, headers=INTERNAL,
                                            json={"token_sha256": "xyz"}).status_code, 400)
        digest = hashlib.sha256(token.encode()).hexdigest()
        self.assertEqual(self.internal.post(invalidate, headers=INTERNAL,
                                            json={"token_sha256": digest}).status_code, 204)
        self.assertEqual((self.target("101").json["push_token"], self.target("101").json["managed"]), (None, True))

        self.register("101")
        response = self.api.delete("/v1/device/push-token", headers=self.headers("101"))
        self.assertEqual((response.status_code, response.data), (204, b""))
        self.assertEqual((self.target("101").json["push_token"], self.target("101").json["managed"]), (None, True))

    def test_validation_auth_size_and_rate_limit(self):
        url, account = "/v1/device/push-token", self.headers("101")
        for method, path in [("put", url), ("delete", url), ("post", "/v1/device/heartbeat"),
                             ("get", "/v1/presence")]:
            send = getattr(self.api, method)
            response = send(path)
            self.assertEqual((response.status_code, response.json["error"]["code"]), (401, "invalid_token"))
            self.assertEqual(send(path, headers={"Authorization": account["Authorization"]}).status_code, 403)
            self.assertEqual(send(path, headers=dict(account, **{"X-Family-Extension": "102"})).status_code, 403)
        for body in [b"", b"[]", b"khong phai json", b"[" * 8000, b'{"push_token":"ngan"}',
                     b'{"push_token":"' + b"a" * 30 + b'","platform":"ios"}',
                     b'{"push_token":"' + b"a" * 30 + b'","version_code":true}']:
            self.assertEqual(self.api.put(url, headers=account, data=body).status_code, 400, body[:40])
        response = self.api.put(url, headers=account, data=b"a" * 8193)
        self.assertEqual((response.status_code, response.json["error"]["code"]), (413, "too_large"))
        self.assertEqual(self.api.post("/v1/device/heartbeat", headers=account,
                                       json={"app_state": "sleeping"}).status_code, 400)

        for _ in range(10):
            self.assertEqual(self.register("102").status_code, 200)
        response = self.register("102")
        self.assertEqual((response.status_code, response.json["error"]["code"]), (429, "rate_limited"))
        self.assertEqual(self.register("103").status_code, 200)
        with mock.patch.object(server, "RATE_WINDOW", 0):
            self.assertEqual(self.register("102").status_code, 200)

    def test_internal_routes_and_secret(self):
        self.register("101")
        for path in ["/internal/v1/push-targets/101", "/internal/v1/registrations", "/internal", "/internal/"]:
            for headers in [{}, self.headers("101"), INTERNAL]:
                self.assertEqual(self.api.get(path, headers=headers).status_code, 404, path)
        self.assertEqual(self.api.post("/internal/v1/push-targets/101/invalidate", headers=INTERNAL).status_code, 404)
        path = "/internal/v1/push-targets/101"
        for headers in [{}, self.headers("101"), {"Authorization": "Bearer " + SECRET + "x"}]:
            response = self.internal.get(path, headers=headers)
            self.assertEqual((response.status_code, response.json["error"]["code"]), (401, "invalid_token"))
        self.assertEqual(self.target("999").status_code, 404)
        self.assertEqual(self.target("999").json["error"]["code"], "not_found")
        self.assertEqual(self.internal.get("/v1/directory", headers=INTERNAL).status_code, 404)
        # 8101 luôn mở; mã nhập tay quá ngắn thì không có mã hiệu lực nên mọi đường đều 401.
        for secret in ["", "x" * 31, " " * 40, None]:
            app = create_internal_app(self.folder, secret).test_client()
            self.assertEqual(app.get("/internal/v1/push-targets/101", headers=INTERNAL).status_code, 401)

    def test_presence_order_windows_and_visibility(self):
        result = self.presence()
        self.assertEqual(result, {"version": 1, "account": "101", "max_age_seconds": 15,
                                  "statuses": {"102": "offline"}})
        self.assertEqual(self.voip.calls[-1], ("/internal/v1/registrations", "Bearer " + SECRET))

        def seen(seconds):
            self.sql("UPDATE devices SET last_seen=? WHERE number='102'", server.now_ms() - seconds * 1000)

        self.assertEqual(self.beat("102").status_code, 204)
        self.assertEqual(self.status(), "online")
        seen(70)
        self.assertEqual(self.status(), "online")
        seen(80)
        self.assertEqual(self.status(), "offline")  # chưa có push token
        self.register("102")
        self.assertEqual(self.status(), "push_ready")
        self.beat("102", "background")
        self.assertEqual(self.status(), "push_ready")
        seen(44 * 60)
        self.assertEqual(self.status(), "push_ready")
        seen(46 * 60)
        self.assertEqual(self.status(), "offline")
        for registered, state, expected in [(True, "idle", "online"), (False, "idle", "offline"),
                                            (True, "inuse", "busy"), (False, "ringing", "busy"),
                                            (False, "unavailable", "offline")]:
            self.voip.rows = [{"number": "102", "registered": registered, "device_state": state, "moi": 1}]
            self.assertEqual(self.status(), expected, (registered, state))

    def test_presence_cache_failures_and_disabled(self):
        self.voip.rows = [{"number": "102", "registered": True, "device_state": "idle"}]
        self.voip.calls.clear()  # chỉ đếm lệnh gọi trạng thái đăng ký, không tính lệnh tạo máy lẻ lúc chuẩn bị
        for _ in range(3):
            self.assertNotIn("stale", self.api.get("/v1/presence", headers=self.headers("101")).json)
        self.assertEqual(len(self.voip.calls), 1)

        def assert_stale():
            result = self.presence()
            self.assertEqual((result["stale"], result["statuses"]["102"]), (True, "offline"))

        for body in [b"khong phai json", b"[]", b"{}", b'{"version":2,"registrations":[]}',
                     b'{"version":1,"registrations":[1]}', b"a" * 300000]:
            self.voip.body = body
            assert_stale()
        self.voip.body, self.voip.status = None, 500
        assert_stale()
        self.voip.status, self.voip.delay = 200, 1.6
        started = time.monotonic()
        assert_stale()
        self.assertLess(time.monotonic() - started, 1.5)
        self.voip.delay = 0
        for url in ["http://127.0.0.1:1", "khong-phai-url", "http://[", "http://127.0.0.1:abc"]:
            self.start(url=url)
            assert_stale()
        calls = len(self.voip.calls)
        self.start(secret="")
        assert_stale()
        self.assertEqual(len(self.voip.calls), calls)
        self.assertEqual(self.target("101").status_code, 401)  # chưa ghép và không có mã nhập tay
        self.assertEqual(self.register("102").status_code, 200)

    def test_rotate_delete_and_admin_page(self):
        def page():
            return self.admin.get("/").get_data(as_text=True)

        self.assertNotIn("Đã đăng ký push", page())
        self.register("101")
        self.beat("101")
        self.assertEqual(page().count("Đã đăng ký push"), 1)
        self.assertNotIn("fcm:", page())
        old = self.headers("101")
        self.write(action="rotate", number="101")
        self.assertEqual(self.target("101").json, {"version": 1, "number": "101", "push_token": None,
                                                   "managed": True, "updated_at": None})
        self.assertEqual(self.sql("SELECT app_state,last_seen FROM devices WHERE number='101'"), [(None, None)])
        self.assertEqual(self.api.put("/v1/device/push-token", headers=old,
                                      json={"push_token": "a" * 40}).status_code, 401)
        self.write(action="save", number="101", name="Tên mới", groups=["2"])
        self.register("101")
        self.write(action="save", number="101", name="Tên khác", groups=["2"])
        self.assertIsNotNone(self.target("101").json["push_token"])  # sửa hồ sơ không mất token
        self.write(action="delete", number="101")
        self.assertEqual(self.sql("SELECT COUNT(*) FROM devices WHERE number='101'"), [(0,)])
        self.assertEqual(self.target("101").status_code, 404)

    def test_payloads_stay_small(self):
        def fill(numbers):
            for table in ["devices", "membership", "contacts"]:
                self.sql("DELETE FROM %s WHERE number != '101'" % table)
            for number in numbers:
                self.sql("INSERT INTO contacts VALUES (?,'x','',NULL,?)", number, "t" + number)
                self.sql("INSERT INTO membership VALUES (?,2)", number)
                # push_ready là giá trị dài nhất nên là trường hợp xấu nhất.
                self.sql("INSERT INTO devices (number,push_token,app_state,last_seen) VALUES (?,?,?,?)",
                         number, "fcm:" + number * 10, "background", server.now_ms())

        def size():
            response = self.api.get("/v1/presence", headers=self.headers("101"))
            self.assertNotIn(b" ", response.data)
            self.assertNotIn(b"\n", response.data)
            self.assertEqual(set(response.json["statuses"].values()), {"push_ready"})
            return len(response.data)

        for secret in [SECRET, ""]:  # "" làm câu trả lời có thêm "stale":true
            self.start(secret=secret)
            for first, limit in [(200, 22), (100000, 19)]:
                fill(str(first + i) for i in range(limit))
                if not secret:
                    self.assertLess(size(), 500)
                    fill(str(first + i) for i in range(limit + 1))
                    self.assertGreaterEqual(size(), 500)
                else:
                    self.assertLess(size(), 500)
        fill(str(200 + i) for i in range(20))
        self.assertLess(size(), 500)

        response = self.api.post("/v1/device/heartbeat", headers=self.headers("101"),
                                 data=b'{"app_state":"background"}')
        self.assertEqual((response.status_code, response.data), (204, b""))
        self.assertLess(len(b'{"app_state":"background"}'), 500)

    def test_tokens_never_logged(self):
        output = io.StringIO()
        handler = logging.StreamHandler(output)
        logging.getLogger().addHandler(handler)
        self.addCleanup(logging.getLogger().removeHandler, handler)
        with redirect_stdout(output), redirect_stderr(output):
            self.register("101", "bi-mat-" + "t" * 40)
            self.register("101", "bi-mat token sai")
            self.target("101")
            self.voip.status = 401
            self.presence()
            self.start(secret=SECRET + "\n")  # ký tự xuống dòng làm http.client báo lỗi kèm giá trị
            self.presence()
        for secret in ["bi-mat", SECRET, self.headers("101")["Authorization"][7:]]:
            self.assertNotIn(secret, output.getvalue())
        self.assertIn("Không lấy được trạng thái", output.getvalue())

    def test_upgrade_from_0_2_keeps_data(self):
        folder = self.folder / "cu"
        folder.mkdir()
        connection = sqlite3.connect(folder / "directory.db")
        with connection:
            connection.executescript("""
                CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT NOT NULL,
                    avatar BLOB, token TEXT NOT NULL UNIQUE);
                CREATE TABLE groups (id INTEGER PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE UNIQUE);
                CREATE TABLE membership (number TEXT REFERENCES contacts(number) ON DELETE CASCADE,
                    group_id INTEGER REFERENCES groups(id) ON DELETE CASCADE, PRIMARY KEY (number, group_id));
                INSERT INTO groups VALUES (1,'Admin');
            """)
            connection.execute("INSERT INTO contacts VALUES ('101','Cũ','d',X'0102',?)", ("a" * 43,))
            connection.execute("INSERT INTO membership VALUES ('101',1)")
        before = list(connection.iterdump())
        connection.close()
        for _ in range(2):
            create_apps(folder, ingress_ip="127.0.0.1")
        connection = sqlite3.connect(folder / "directory.db")
        after = list(connection.iterdump())
        connection.close()
        self.assertTrue(set(before) <= set(after))
        self.assertTrue(any("CREATE TABLE devices" in line for line in after))
        self.assertTrue(any("CREATE TABLE pairing" in line for line in after))
        # Cơ sở dữ liệu cũ không phải mới tinh nên không được tự thêm nhóm "Gia đình".
        connection = sqlite3.connect(folder / "directory.db")
        self.assertEqual(connection.execute("SELECT name FROM groups").fetchall(), [("Admin",)])
        connection.close()


class DirectoryTest(unittest.TestCase):
    def test_group_permissions_and_avatar_access(self):
        with tempfile.TemporaryDirectory() as folder:
            admin_app, api_app = create_apps(Path(folder), ingress_ip="127.0.0.1")
            admin, api = admin_app.test_client(), api_app.test_client()
            self.assertEqual(admin.get("/", environ_overrides={"REMOTE_ADDR": "192.168.0.4"}).status_code, 403)
            self.assertEqual(admin.post("/", data={"action": "save"}).status_code, 403)
            csrf = re.search(r'name="csrf" value="([^"]+)"', admin.get("/").get_data(as_text=True))[1]

            def write(**fields):
                return admin.post("/", data=dict(csrf=csrf, **fields))

            self.assertEqual(write(action="group_add", group_name="Nhà ngoại").status_code, 303)
            self.assertEqual(write(action="group_add", group_name="Nhà nội").status_code, 303)
            self.assertEqual(write(action="group_add", group_name="admin").status_code, 409)
            for number, groups in [("101", ["1", "2"]), ("102", ["2"]),
                                   ("103", ["3"]), ("104", ["2", "3"])]:
                image = io.BytesIO()
                Image.new("RGB", (160, 80), (int(number), 20, 40)).save(image, "PNG")
                image.seek(0)
                self.assertEqual(write(action="save", number=number, groups=groups, name="Máy " + number,
                                       avatar=(image, "photo.png")).status_code, 303)
            self.assertEqual(admin.get("/").status_code, 200)

            def headers(number):
                page = admin.get("/").get_data(as_text=True)
                token = re.search(r'Mã của máy ' + number + r' <input type="password" value="([^"]+)"', page)[1]
                return {"Authorization": "Bearer " + token, "X-Family-Extension": number}

            account = headers("101")
            self.assertEqual(api.get("/v1/directory").status_code, 401)
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"X-Family-Extension": "102"})).status_code, 403)

            def entries(number):
                return api.get("/v1/directory", headers=headers(number)).json["contacts"]

            self.assertEqual([row["number"] for row in entries("101")], ["102", "103", "104"])
            self.assertEqual([row["number"] for row in entries("102")], ["101", "104"])
            self.assertEqual([row["number"] for row in entries("103")], ["104"])
            self.assertEqual([row["number"] for row in entries("104")], ["101", "102", "103"])

            response = api.get("/v1/directory", headers=account)
            digest = response.json["contacts"][0]["avatar"]
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"If-None-Match": response.headers["ETag"]})).status_code, 304)
            avatar = "/v1/avatar/" + digest
            photo = api.get(avatar, headers=account)
            picture = Image.open(io.BytesIO(photo.data))
            self.assertEqual((picture.format, picture.size), ("JPEG", (80, 80)))  # không phóng to
            self.assertEqual(api.get(avatar, headers=headers("103")).status_code, 404)
            self.assertEqual(photo.headers["ETag"], '"%s"' % digest)
            self.assertEqual(photo.headers["Cache-Control"], "private, max-age=31536000, immutable")
            for tag in ['"%s"' % digest, 'W/"%s"' % digest]:
                cached = api.get(avatar, headers=dict(account, **{"If-None-Match": tag}))
                self.assertEqual((cached.status_code, cached.data), (304, b""))
                self.assertEqual(cached.headers["Cache-Control"], "private, max-age=31536000, immutable")
            # Có ETag đúng vẫn phải qua kiểm tra mã và quyền nhìn thấy.
            match = {"If-None-Match": '"%s"' % digest}
            self.assertEqual(api.get(avatar, headers=match).status_code, 401)
            hidden = api.get(avatar, headers=dict(headers("103"), **match))
            self.assertEqual((hidden.status_code, hidden.headers["Cache-Control"]), (404, "private, no-store"))
            self.assertEqual(response.headers["Cache-Control"], "private, no-store")
            self.assertEqual(api.get("/", headers=account).status_code, 404)

            self.assertEqual(write(action="save", number="101", name="Máy 101", groups=["1", "2", "3"]).status_code, 303)
            self.assertEqual(headers("101"), account)
            self.assertEqual([row["number"] for row in entries("103")], ["101", "104"])
            self.assertEqual([row["number"] for row in entries("104")], ["101", "102", "103"])
            self.assertEqual(write(action="rotate", number="101").status_code, 303)
            self.assertEqual(api.get("/v1/directory", headers=account).status_code, 401)

    def test_upload_is_cropped_and_shrunk(self):
        source = io.BytesIO()
        Image.effect_noise((1200, 800), 64).convert("RGB").save(source, "PNG")
        source.seek(0)
        picture = Image.open(io.BytesIO(server.prepare_photo(source)))
        self.assertEqual((picture.format, picture.size), ("JPEG", (160, 160)))

    def test_upgrade_shrinks_old_photos_once(self):
        def jpeg(size):
            output = io.BytesIO()
            Image.effect_noise((size, size), 64).convert("RGB").save(output, "JPEG", quality=88)
            return output.getvalue()

        photos = {"101": jpeg(512), "102": jpeg(512)[:200], "103": b"khong phai anh", "104": jpeg(160),
                  "105": None}
        with tempfile.TemporaryDirectory() as folder:
            create_apps(Path(folder))
            connection = sqlite3.connect(Path(folder) / "directory.db")
            with connection:
                for number, photo in photos.items():
                    connection.execute("INSERT INTO contacts VALUES (?,?,?,?,?)",
                                       (number, "Máy " + number, "cu" + number, photo, "t" + number))

            def rows():
                return {row[0]: row[1:] for row in connection.execute(
                    "SELECT number,name,digest,avatar,token FROM contacts")}

            with self.assertLogs(level="WARNING") as logs:
                create_apps(Path(folder))
            after = rows()
            name, digest, photo, token = after["101"]
            self.assertEqual((name, token), ("Máy 101", "t101"))
            self.assertEqual(digest, hashlib.sha256(photo).hexdigest())
            self.assertEqual(Image.open(io.BytesIO(photo)).size, (160, 160))
            self.assertLess(len(photo), len(photos["101"]))
            for number in ["102", "103", "104", "105"]:
                self.assertEqual(after[number], ("Máy " + number, "cu" + number, photos[number], "t" + number))
            self.assertEqual(len(logs.output), 2)
            with self.assertLogs(level="WARNING"):
                create_apps(Path(folder))
            self.assertEqual(rows(), after)
            connection.close()

    def test_conditional_requests_over_waitress(self):
        with tempfile.TemporaryDirectory() as folder:
            admin_app, api_app = create_apps(Path(folder), ingress_ip="127.0.0.1")
            admin = admin_app.test_client()
            csrf = re.search(r'name="csrf" value="([^"]+)"', admin.get("/").get_data(as_text=True))[1]
            image = io.BytesIO()
            Image.new("RGB", (300, 300), (1, 2, 3)).save(image, "PNG")
            for number in ["101", "102"]:
                image.seek(0)
                admin.post("/", data={"csrf": csrf, "action": "save", "number": number, "name": "Máy",
                                      "groups": ["1"], "avatar": (io.BytesIO(image.getvalue()), "a.png")})
            connection = sqlite3.connect(Path(folder) / "directory.db")
            token = connection.execute("SELECT token FROM contacts WHERE number='101'").fetchone()[0]
            connection.close()

            http = create_server(api_app, host="127.0.0.1", port=0)
            Thread(target=http.run, daemon=True).start()

            def get(path, **extra):
                client = HTTPConnection("127.0.0.1", http.effective_port, timeout=5)
                client.request("GET", path, headers={"Authorization": "Bearer " + token,
                                                     "X-Family-Extension": "101", **extra})
                response = client.getresponse()
                result = response.status, response.getheader("ETag"), response.read()
                client.close()
                return result

            status, tag, body = get("/v1/directory")
            self.assertEqual(status, 200)
            self.assertEqual(get("/v1/directory", **{"If-None-Match": tag}), (304, tag, b""))
            avatar = "/v1/avatar/" + json.loads(body)["contacts"][0]["avatar"]
            status, tag, _ = get(avatar)
            self.assertEqual(status, 200)
            self.assertEqual(get(avatar, **{"If-None-Match": tag}), (304, tag, b""))
            http.close()

    def test_upgrade_retains_codes_and_membership_without_promoting_legacy_admin(self):
        with tempfile.TemporaryDirectory() as folder:
            db = sqlite3.connect(Path(folder) / "directory.db")
            with db:
                db.execute("""CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL,
                    digest TEXT NOT NULL, avatar BLOB, team TEXT NOT NULL, token TEXT NOT NULL UNIQUE,
                    restricted INTEGER NOT NULL DEFAULT 0)""")
                for number, group, char in [("101", "Nhà nội", "a"), ("102", "Nhà nội", "b"), ("103", "admin", "c")]:
                    db.execute("INSERT INTO contacts VALUES (?,?, '', NULL, ?, ?, 1)",
                               (number, number, group, char * 43))
            db.close()
            for _ in range(2):
                admin, api = create_apps(Path(folder), ingress_ip="127.0.0.1")
                self.assertIn("Admin (cũ)", admin.test_client().get("/").get_data(as_text=True))
                for number, char, expected in [("101", "a", ["102"]), ("103", "c", [])]:
                    response = api.test_client().get("/v1/directory", headers={
                        "Authorization": "Bearer " + char * 43, "X-Family-Extension": number,
                    })
                    self.assertEqual([row["number"] for row in response.json["contacts"]], expected)


class PanelTest(unittest.TestCase):
    """Nền chung: cơ sở dữ liệu mới, tổng đài giả, giao diện quản trị, API nội bộ 8101."""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name)
        self.voip = FakeVoip()
        self.addCleanup(self.voip.close)

    def start(self, manual="", public_url=""):
        admin, api = create_apps(self.folder, ingress_ip="127.0.0.1", internal_secret=manual,
                                 voip_url=self.voip.url, public_url=public_url)
        self.admin, self.api = admin.test_client(), api.test_client()
        self.internal = create_internal_app(self.folder, manual).test_client()

    def page(self):
        return self.admin.get("/").get_data(as_text=True)

    def csrf(self):
        return re.search(r'name="csrf" value="([^"]+)"', self.page())[1]

    def write(self, **fields):
        return self.admin.post("/", data=dict(csrf=self.csrf(), **fields))

    def sql(self, statement, *values):
        connection = sqlite3.connect(self.folder / "directory.db")
        try:
            with connection:
                return connection.execute(statement, values).fetchall()
        finally:
            connection.close()

    def pair(self, secret=PAIR_SECRET_VALUE, environ=LAN_SOURCE):
        return self.internal.post(PAIR_PATH, json={"secret": secret}, environ_overrides=environ)

    def get_target(self, secret, number="101"):
        return self.internal.get("/internal/v1/push-targets/" + number,
                                 headers={"Authorization": "Bearer " + secret}).status_code


class PairingTest(PanelTest):
    def setUp(self):
        super().setUp()
        self.start()
        self.write(action="save", number="101", name="Máy 101", groups=["2"])

    def test_unpaired_only_pair_route_is_open(self):
        bad = {"Authorization": "Bearer " + SECRET}
        for method, path in [("get", "/internal/v1/push-targets/101"), ("get", PAIR_PATH),
                             ("post", "/internal/v1/push-targets/101/invalidate"),
                             ("get", "/internal/v1/nothing"), ("post", "/internal/v1/nothing")]:
            send = getattr(self.internal, method)
            for headers in [{}, bad]:
                self.assertEqual(send(path, headers=headers).status_code, 401, (method, path))
        # /pair không dùng Bearer: sai địa chỉ nguồn thì 403, kể cả khi mạng nội bộ khác.
        self.assertEqual(self.pair(environ={"REMOTE_ADDR": "192.168.1.4"}).status_code, 403)
        self.assertEqual(self.pair(environ={"REMOTE_ADDR": "172.30.32.2"}).status_code, 403)

    def test_pair_rules(self):
        self.assertEqual(self.pair().status_code, 204)
        self.assertEqual(self.pair().status_code, 204)  # trùng mã đã ghép
        self.assertEqual(self.pair("B" * 43).status_code, 409)  # khác mã đã ghép
        for body in [{"secret": "ngan"}, {"secret": "A" * 42 + "+"}, {"secret": "A" * 42 + "="},
                     {"secret": 1}, {}]:
            self.assertEqual(self.internal.post(PAIR_PATH, json=body, environ_overrides=LAN_SOURCE).status_code,
                             400, body)
        self.assertEqual(self.internal.post(PAIR_PATH, data=b"[", environ_overrides=LAN_SOURCE).status_code, 400)

    def test_pairing_takes_effect_and_survives_restart(self):
        self.pair()
        self.assertEqual(self.get_target(PAIR_SECRET_VALUE), 200)
        self.assertEqual(self.get_target(SECRET), 401)
        restarted = create_internal_app(self.folder).test_client()  # khởi động lại add-on
        self.assertEqual(restarted.get("/internal/v1/push-targets/101",
                                       headers={"Authorization": "Bearer " + PAIR_SECRET_VALUE}).status_code, 200)
        self.assertNotIn(PAIR_SECRET_VALUE, self.page())  # trang quản trị không hiện mã ghép

    def test_unpair_from_admin_panel_needs_csrf(self):
        self.pair()
        self.assertIn("Đã ghép với tổng đài", self.page())
        self.assertEqual(self.admin.post("/", data={"action": "unpair"}).status_code, 403)
        response = self.write(action="unpair")
        self.assertEqual(response.status_code, 303)
        self.assertIn("notice=unpaired", response.headers["Location"])
        self.assertEqual(self.get_target(PAIR_SECRET_VALUE), 401)
        self.assertEqual(self.pair().status_code, 204)  # tổng đài thử lại thì ghép lại được

    def test_manual_secret_has_priority(self):
        self.start(manual=SECRET)
        self.assertEqual(self.pair("B" * 43).status_code, 409)  # khác mã nhập tay
        self.assertEqual(self.pair(SECRET).status_code, 204)  # đúng mã nhập tay
        page = self.page()
        self.assertIn("mã nhập tay", page)
        self.assertNotIn('value="unpair"', page)
        self.assertEqual(self.get_target(SECRET), 200)
        # Bỏ tùy chọn nhập tay: mã đã ghép (cùng giá trị) vẫn dùng được.
        self.start()
        self.assertEqual(self.get_target(SECRET), 200)

    def test_pair_is_atomic(self):
        results = []
        threads = [Thread(target=lambda s=s: results.append(pair_secret(self.folder, "", s)))
                   for s in ["C" * 43, "D" * 43]]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        self.assertEqual(sorted(results), [204, 409])
        self.assertEqual(self.sql("SELECT COUNT(*) FROM pairing"), [(1,)])

    def test_only_socket_address_counts_over_waitress(self):
        http = create_server(create_internal_app(self.folder), host="127.0.0.1", port=0)
        Thread(target=http.run, daemon=True).start()
        self.addCleanup(http.close)

        def post(forwarded):
            client = HTTPConnection("127.0.0.1", http.effective_port, timeout=5)
            body = json.dumps({"secret": PAIR_SECRET_VALUE})
            headers = {"Content-Type": "application/json", "X-Forwarded-For": forwarded} if forwarded else {
                "Content-Type": "application/json"}
            client.request("POST", PAIR_PATH, body=body, headers=headers)
            status = client.getresponse().status
            client.close()
            return status

        # Socket đến từ 127.0.0.1, không phải 172.30.32.1: X-Forwarded-For không được tin.
        self.assertEqual(post("172.30.32.1"), 403)
        with mock.patch.object(server, "PAIR_SOURCE", "127.0.0.1"):
            self.assertEqual(post(None), 204)
            self.assertEqual(post("10.0.0.9"), 204)


class AdminTest(PanelTest):
    def setUp(self):
        super().setUp()
        self.start(manual=SECRET)

    def test_fresh_database_defaults(self):
        self.assertEqual(self.sql("SELECT id FROM groups WHERE name = 'Gia đình'"), [(2,)])
        page = self.page()
        self.assertIn("Gợi ý: thêm máy <strong>101</strong> và <strong>102</strong>", page)
        self.assertIn('value="101"', page)
        self.assertIn('name="groups" value="2" checked', page)  # nhóm mặc định khi thêm thành viên

    def test_new_member_creates_extension_in_directory(self):
        response = self.write(action="save", number="103", name="Máy 103", groups=["2"])
        self.assertEqual(response.status_code, 303)
        self.assertIn("notice=ext_created", response.headers["Location"])
        self.assertEqual(self.voip.created, ["103"])
        self.assertIn("Đã lưu và tạo máy lẻ", self.admin.get("/?notice=ext_created").get_data(as_text=True))

        calls = len(self.voip.calls)
        response = self.write(action="save", number="103", name="Máy 103 sửa", groups=["2"])
        self.assertIn("notice=saved", response.headers["Location"])
        self.assertEqual(len(self.voip.calls), calls)  # sửa hồ sơ cũ không gọi tổng đài

    def test_unreachable_or_refusing_voip_still_saves_with_warning(self):
        self.voip.create_status = 500
        response = self.write(action="save", number="104", name="Máy 104", groups=["2"])
        self.assertIn("notice=ext_failed", response.headers["Location"])
        self.assertEqual(self.sql("SELECT name FROM contacts WHERE number='104'"), [("Máy 104",)])
        self.assertIn("chưa tạo được máy lẻ", self.admin.get("/?notice=ext_failed").get_data(as_text=True))

    def test_unpaired_member_is_saved_without_calling_voip(self):
        self.start()  # không có mã nhập tay, chưa ghép
        calls = len(self.voip.calls)
        response = self.write(action="save", number="105", name="Máy 105", groups=["2"])
        self.assertIn("notice=ext_unpaired", response.headers["Location"])
        self.assertEqual(len(self.voip.calls), calls)
        self.assertEqual(self.sql("SELECT COUNT(*) FROM contacts WHERE number='105'"), [(1,)])

    def test_unknown_notice_is_ignored(self):
        self.assertNotIn("<script>", self.admin.get("/?notice=<script>").get_data(as_text=True))


PROVISION = {"version": 1, "number": "101", "password": "mat-khau-sip-kiem-thu-101", "host": "192.168.1.10",
             "tls": False, "lan_ip": "192.168.1.10"}


def decode_qr(svg):
    """Giải mã ngược: đọc lại các ô đen từ SVG rồi nhờ bộ giải mã QR thật đọc."""
    size = int(re.search(r'viewBox="0 0 (\d+) ', svg)[1])
    image = Image.new("L", (size, size), 255)
    for x, y, width in re.findall(r"M(\d+) (\d+)h(\d+)v1h-\d+z", svg):
        for dx in range(int(width)):
            image.putpixel((int(x) + dx, int(y)), 0)
    image = image.resize((size * 10, size * 10), Image.NEAREST)
    return [item.text for item in zxingcpp.read_barcodes(image)]


def qr_payload_from(text):
    assert text.startswith("callgiadinh:"), text[:20]
    encoded = text[len("callgiadinh:"):]
    return json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))


class QrTest(PanelTest):
    def setUp(self):
        super().setUp()
        self.voip.provisioned["101"] = dict(PROVISION)
        self.start(manual=SECRET)
        self.write(action="save", number="101", name="Máy 101", groups=["2"])
        self.token = self.sql("SELECT token FROM contacts WHERE number='101'")[0][0]

    def qr(self, number="101"):
        return self.admin.post("/", data={"csrf": self.csrf(), "action": "qr", "number": number})

    def test_qr_round_trip_decodes_to_the_same_content(self):
        output = io.StringIO()
        handler = logging.StreamHandler(output)
        logging.getLogger().addHandler(handler)
        self.addCleanup(logging.getLogger().removeHandler, handler)
        with redirect_stderr(output), redirect_stdout(output):
            response = self.qr()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "private, no-store")
        html = response.get_data(as_text=True)
        svg = re.search(r"<svg.*?</svg>", html, re.S)[0]
        self.assertIn('fill="#fff"', svg)  # nền trắng
        texts = decode_qr(svg)
        self.assertEqual(len(texts), 1)
        self.assertEqual(qr_payload_from(texts[0]), {
            "v": 1, "host": "192.168.1.10", "tls": False, "ext": "101",
            "pw": PROVISION["password"], "dir": "http://192.168.1.10:8100", "code": self.token})
        # Mã QR chứa mật khẩu SIP và mã đồng bộ: không được xuất hiện trong log.
        for secret in [PROVISION["password"], self.token]:
            self.assertNotIn(secret, output.getvalue())

    def test_qr_is_post_only_and_not_on_api_port(self):
        page = self.admin.get("/?action=qr&number=101").get_data(as_text=True)
        self.assertNotIn("<svg", page)
        self.assertEqual(self.admin.post("/", data={"action": "qr", "number": "101"}).status_code, 403)
        account = {"Authorization": "Bearer " + self.token, "X-Family-Extension": "101"}
        self.assertEqual(self.api.post("/internal/v1/qr", headers=account).status_code, 404)
        self.assertEqual(self.api.get(PAIR_PATH, headers=account).status_code, 404)

    def test_tls_without_public_url_warns_instead_of_broken_qr(self):
        self.voip.provisioned["101"]["tls"] = True
        html = self.qr().get_data(as_text=True)
        self.assertNotIn("<svg", html)
        self.assertIn("public_url", html)
        self.start(manual=SECRET, public_url="https://danhba.example.com")
        texts = decode_qr(re.search(r"<svg.*?</svg>", self.qr().get_data(as_text=True), re.S)[0])
        payload = qr_payload_from(texts[0])
        self.assertEqual((payload["tls"], payload["dir"]), (True, "https://danhba.example.com"))

    def test_invalid_public_url_is_warned_and_ignored(self):
        self.start(manual=SECRET, public_url="http://danhba.example.com/")
        self.assertIn("không hợp lệ", self.page())
        texts = decode_qr(re.search(r"<svg.*?</svg>", self.qr().get_data(as_text=True), re.S)[0])
        self.assertEqual(qr_payload_from(texts[0])["dir"], "http://192.168.1.10:8100")

    def test_public_url_accepts_only_bare_origin_like_android(self):
        # Ứng dụng Android (DirectorySync.validEndpoint) chỉ nhận gốc không có đường dẫn.
        for value, expected in [
            ("https://danhba.example.com", "https://danhba.example.com"),
            ("https://danhba.example.com/", "https://danhba.example.com"),
            ("https://danhba.example.com:8443/", "https://danhba.example.com:8443"),
            ("https://danhba.example.com:1", "https://danhba.example.com:1"),
            ("https://danhba.example.com:65535", "https://danhba.example.com:65535"),
            ("https://danhba.example.com/danhba", ""),
            ("https://danhba.example.com/danhba/", ""),
            ("https://danhba.example.com:0", ""),
            ("https://danhba.example.com:65536", ""),
            ("https://danhba.example.com:", ""),
            ("https://danhba.example.com?x=1", ""),
            ("http://danhba.example.com", ""),
            ("", ""),
            (None, ""),
        ]:
            with self.subTest(value=value):
                self.assertEqual(server.usable_public_url(value), expected)

    def test_public_url_with_path_is_warned_and_qr_uses_lan(self):
        self.start(manual=SECRET, public_url="https://danhba.example.com/danhba")
        self.assertIn("không hợp lệ", self.page())
        texts = decode_qr(re.search(r"<svg.*?</svg>", self.qr().get_data(as_text=True), re.S)[0])
        self.assertEqual(qr_payload_from(texts[0])["dir"], "http://192.168.1.10:8100")

    def test_tls_missing_public_url_message_names_tls_mode(self):
        self.voip.provisioned["101"]["tls"] = True
        html = self.qr().get_data(as_text=True)
        self.assertIn("Tổng đài đang bật chế độ Internet (TLS) nhưng", html)

    def test_qr_errors_for_unknown_unpaired_and_missing_extension(self):
        self.assertEqual(self.qr("999").status_code, 404)
        self.voip.provisioned.pop("101")
        self.assertIn("chưa có trong tổng đài", self.qr().get_data(as_text=True))
        self.start()  # chưa ghép, không có mã nhập tay
        self.assertIn("Chưa ghép với tổng đài", self.qr().get_data(as_text=True))


#: Thời hạn rút ngắn; tỉ lệ giữa chúng giữ như bản thật.
FAST = Limits(poll=0.4, deliver=0.3, room=0.3, reader_grace=0.6, receiver_grace=1)
ID = "a" * 32
PART = 524304  # mảnh đầy đủ sau mã hóa


class Background:
    """Chạy một lời gọi trong luồng khác và lấy kết quả (hoặc ngoại lệ) khi cần."""

    def __init__(self, call, *args, **kwargs):
        def run():
            started = time.monotonic()
            try:
                self.value = call(*args, **kwargs)
            except Exception as error:
                self.value = error
            self.elapsed = time.monotonic() - started

        self.thread = Thread(target=run, daemon=True)
        self.thread.start()

    def result(self):
        self.thread.join(5)
        assert not self.thread.is_alive(), "lời gọi không kết thúc"
        return self.value


def eventually(condition):
    deadline = time.monotonic() + 5
    while not condition():
        assert time.monotonic() < deadline, "chờ quá lâu"
        time.sleep(0.002)


class LiveCoreTest(unittest.TestCase):
    """Logic RAM, không qua HTTP."""

    def setUp(self):
        self.now = 1000.0

    def live(self, fake_clock=False, **changes):
        live = Live(replace(FAST, **changes), clock=(lambda: self.now) if fake_clock else time.monotonic)
        self.addCleanup(lambda: live.timer and live.timer.cancel())
        return live

    def put(self, live, index, data=b"x" * 10, ident=ID, sender="101"):
        return live.file_put(sender, "102", ident, index, len(data), lambda: data)

    def waiting(self, live, number="102", count=1):
        eventually(lambda: live.polls.get(number, 0) == count)

    def open_reader(self, live):
        """Máy nhận vừa có một lời gọi chờ kết thúc."""
        live.read_at["102"] = live.clock()

    def test_default_limits_follow_contract(self):
        limits = Limits()
        self.assertEqual((limits.poll, limits.polls_each, limits.polls_total, limits.deliver, limits.reader_grace,
                          limits.rate, limits.queue), (25, 6, 18, 1.5, 3, 120, 50))
        self.assertEqual((limits.window, limits.memory, limits.room, limits.receiver_grace, limits.parts_idle,
                          limits.state_idle), (4, 16 * 1024 * 1024, 20, 10, 60, 600))
        # Mọi lời gọi chờ và gửi tin cùng lúc vẫn chừa ít nhất hai luồng cho danh bạ.
        self.assertGreaterEqual(server.API_SERVER["threads"] - limits.polls_total - limits.deliver_total, 2)

    def test_delivery_needs_ack_and_returns_message_until_acked(self):
        live = self.live(deliver=3)
        poll = Background(live.receive, "102")
        self.waiting(live)
        send = Background(live.send, "101", "102", ID, "chào")
        message = poll.result()[0]
        self.assertEqual((message["id"], message["from"], message["body"]), (ID, "101", "chào"))
        self.assertLess(abs(message["time"] - time.time() * 1000), 5000)
        self.assertEqual(live.receive("102"), [message])  # chưa xác nhận nên được trả lại
        self.assertTrue(send.thread.is_alive())
        self.assertEqual(live.receive("102", [ID], wait=False), [])
        self.assertIs(send.result(), True)
        self.assertLess(send.elapsed, 2)
        self.assertEqual((live.queues, live.polls), ({}, {}))

    def test_absent_receiver_and_timeout(self):
        live = self.live()
        started = time.monotonic()
        self.assertIs(live.send("101", "102", ID, "a"), False)
        live.receive("102", wait=False)  # wait=0 không phải lời gọi chờ
        self.assertIs(live.send("101", "102", ID, "a"), False)
        self.assertLess(time.monotonic() - started, 0.2)
        self.open_reader(live)
        send = Background(live.send, "101", "102", ID, "a")
        self.assertIs(send.result(), False)
        self.assertGreaterEqual(send.elapsed, 0.3)
        self.assertEqual(live.queues, {})
        live.receive("102", [ID], wait=False)  # xác nhận muộn không gây lỗi
        live.read_at["102"] = live.clock() - 0.7
        send = Background(live.send, "101", "102", ID, "a")
        self.assertIs(send.result(), False)
        self.assertLess(send.elapsed, 0.2)

    def test_unserved_message_cannot_be_acked(self):
        live = self.live()
        self.open_reader(live)
        send = Background(live.send, "101", "102", ID, "a")
        eventually(lambda: live.queues)
        with live.changed:  # xác nhận còn sót của lần gửi trước, tin mới chưa được trả cho máy nhận
            message = live.queues["102"]["101", ID]
            self.assertFalse(message.served)
        self.assertEqual(len(live.receive("102", [ID], wait=False)), 1)
        self.assertIs(send.result(), False)

    def test_ack_racing_with_timeout_is_consistent(self):
        # Xác nhận đến sát lúc hết hạn: máy gửi nhận True đúng khi xác nhận đã được tính.
        live = self.live(deliver=0.01, rate=10 ** 6)
        for i in range(60):
            ident = "%032x" % i
            self.open_reader(live)
            send = Background(live.send, "101", "102", ident, "a")
            eventually(lambda: live.queues or not send.thread.is_alive())
            with live.changed:
                message = live.queues.get("102", {}).get(("101", ident))
            live.receive("102", wait=False)
            time.sleep(0.0004 * (i % 25))
            live.receive("102", [ident], wait=False)
            self.assertIs(send.result(), bool(message and message.acked))
            self.assertEqual(live.queues, {})

    def test_same_id_is_queued_once(self):
        live = self.live(deliver=3)
        self.open_reader(live)
        sends = [Background(live.send, "101", "102", ID, "a") for _ in range(2)]
        eventually(lambda: live.delivering == 2)
        with self.assertRaises(ValueError):
            live.send("101", "102", ID, "khác")
        self.assertEqual(len(live.receive("102")), 1)
        live.receive("102", [ID], wait=False)
        self.assertEqual([send.result() for send in sends], [True, True])

    def test_message_rate_queue_and_thread_limits(self):
        live = self.live(fake_clock=True, rate=3)
        for _ in range(3):
            live.send("101", "102", ID, "a")
        with self.assertRaises(Busy):
            live.send("101", "102", ID, "a")
        live.send("103", "102", ID, "a")
        self.now += 60
        live.send("101", "102", ID, "a")

        for changes in [{"queue": 2, "deliver_total": 9}, {"deliver_total": 2}]:
            live = self.live(deliver=3, **changes)
            self.open_reader(live)
            sends = [Background(live.send, "101", "102", char * 32, "a") for char in "ab"]
            eventually(lambda: live.delivering == 2)
            self.assertIs(live.send("101", "102", "c" * 32, "a"), False)
            self.assertEqual({row["id"] for row in live.receive("102")}, {"a" * 32, "b" * 32})
            live.receive("102", ["a" * 32, "b" * 32], wait=False)
            self.assertEqual([send.result() for send in sends], [True, True])

    def test_poll_limits(self):
        live = self.live(poll=3, polls_each=2, polls_total=3, receiver_grace=60, memory=10)
        polls = [Background(live.receive, "102"), Background(live.file_next, "102", "101", ID)]
        self.waiting(live, count=2)
        with self.assertRaises(Busy):
            live.receive("102")
        self.assertEqual(live.receive("102", wait=False), [])
        polls.append(Background(live.receive, "103"))
        self.waiting(live, "103")
        for call in [lambda: live.receive("104"), lambda: live.file_get("101", "104", ID, 0),
                     lambda: live.file_next("104", "101", ID)]:
            with self.assertRaises(Busy):
                call()
        # PUT phải chờ chỗ cũng tính; PUT có chỗ thì không cần.
        live.file_done("102", "103", ID)
        state = live.transfers["102", "103", ID]
        state.done, state.next, state.seen = False, 0, live.clock()
        self.assertEqual(live.file_put("102", "103", ID, 0, 10, lambda: b"x" * 10), (True, {"next": 0}))
        with self.assertRaises(Busy):
            live.file_put("102", "103", ID, 1, 10, lambda: b"x" * 10)
        live.file_done("102", "101", ID)
        self.assertEqual(polls[1].result(), {"done": True})
        for number in ["102", "103"]:
            live.read_at[number] = live.clock()
            send = Background(live.send, "101", number, ID, "a")
            eventually(lambda: number in live.queues)
            live.receive(number, wait=False)
            live.receive(number, [ID], wait=False)
            self.assertIs(send.result(), True)
        for poll in (polls[0], polls[2]):
            poll.result()
        self.assertEqual(live.polls, {})

    def test_window_resume_rewind_and_done(self):
        live = self.live()
        self.assertEqual(self.put(live, 0), (False, {"next": None}))
        self.assertIsNone(live.file_next("101", "102", ID))  # hết hạn chờ, chưa có máy nhận
        get = Background(live.file_get, "101", "102", ID, 5)  # tải tiếp từ giữa
        self.waiting(live)
        self.assertEqual(live.file_next("101", "102", ID), {"next": 5})
        for index in (4, 9):
            self.assertEqual(self.put(live, index), (False, {"next": 5}))
        self.assertEqual(self.put(live, 5, b"nam"), (True, {"next": 5}))
        self.assertEqual(get.result(), b"nam")
        for index in (6, 7, 8, 8):
            self.assertEqual(self.put(live, index), (True, {"next": 5}))
        self.assertEqual(live.used, 33)
        self.assertEqual(live.file_get("101", "102", ID, 5), b"nam")  # tải lại mảnh chưa xác nhận
        self.assertEqual(live.file_get("101", "102", ID, 7), b"x" * 10)
        self.assertEqual(live.used, 20)
        self.assertEqual(self.put(live, 6), (False, {"next": 7}))

        get = Background(live.file_get, "101", "102", ID, 4)  # lùi: mảnh ngoài [4, 8) bị bỏ
        self.waiting(live)
        self.assertEqual(live.file_next("101", "102", ID), {"next": 4})
        self.assertEqual(set(live.transfers["101", "102", ID].parts), {7})
        live.file_done("101", "102", ID)
        self.assertIsNone(get.result())
        self.assertEqual(live.used, 0)
        self.assertEqual(self.put(live, 4), (True, {"done": True}))
        self.assertEqual(live.file_next("101", "102", ID), {"done": True})
        # Tải lại sau khi xong thì mở lại lượt chuyển.
        self.assertIsNone(live.file_get("101", "102", ID, 0))
        self.assertEqual(live.file_next("101", "102", ID), {"next": 0})

    def test_next_waits_instead_of_repeating_known_position(self):
        live = self.live(poll=3)
        get = Background(live.file_get, "101", "102", ID, 0)
        self.waiting(live)
        for index in range(4):
            self.put(live, index)
        get.result()
        ask = Background(live.file_next, "101", "102", ID)
        self.waiting(live, "101")
        live.file_get("101", "102", ID, 1)
        self.assertEqual(ask.result(), {"next": 1})  # cửa sổ vừa trượt, gửi được mảnh 4
        ask = Background(live.file_next, "101", "102", ID)
        self.waiting(live, "101")
        live.file_done("101", "102", ID)
        self.assertEqual(ask.result(), {"done": True})

    def test_memory_limit_is_strict_with_many_threads(self):
        live = self.live(memory=35, room=0.4, polls_total=99, polls_each=99, receiver_grace=60)
        idents = ["%032x" % i for i in range(12)]
        for ident in idents:
            live.file_done("101", "102", ident)
            state = live.transfers["101", "102", ident]
            state.done, state.next, state.seen = False, 0, live.clock()
        reading, peak = [], []

        def read():
            reading.append(1)
            peak.append((live.used, len(reading)))
            time.sleep(0.05)
            reading.pop()
            return b"x" * 10

        puts = [Background(live.file_put, "101", "102", ident, 0, 10, read) for ident in idents]
        results = [put.result() for put in puts]
        self.assertEqual(sum(result == (True, {"next": 0}) for result in results), 3)
        self.assertEqual(sum(isinstance(result, Full) for result in results), 9)
        self.assertLessEqual(max(used for used, _ in peak), 35)
        self.assertLessEqual(max(count for _, count in peak), 3)  # không đọc thân khi chưa có chỗ
        self.assertEqual(live.used, 30)

        put = Background(live.file_put, "101", "102", next(
            ident for ident, result in zip(idents, results) if isinstance(result, Full)), 0, 10, read)
        self.waiting(live, "101")
        live.file_done("101", "102", next(
            ident for ident, result in zip(idents, results) if not isinstance(result, Full)))
        self.assertEqual(put.result(), (True, {"next": 0}))  # có chỗ là được nhận ngay
        self.assertLess(put.elapsed, 0.35)

        def broken():
            raise OSError

        for ident in idents:
            live.file_done("101", "102", ident)
        self.assertEqual(live.used, 0)
        live.transfers["101", "102", idents[0]].done = False
        for reader in (broken, lambda: b"ngan"):  # đọc lỗi hoặc thiếu thì trả lại chỗ
            with self.assertRaises((OSError, ValueError)):
                live.file_put("101", "102", idents[0], 0, 10, reader)
            self.assertEqual((live.used, live.transfers["101", "102", idents[0]].reserved), (0, set()))

    def test_put_stops_waiting_when_receiver_leaves(self):
        live = self.live(memory=10, room=3, receiver_grace=0.2)
        get = Background(live.file_get, "101", "102", ID, 0)
        self.waiting(live)
        self.put(live, 0)
        get.result()
        put = Background(self.put, live, 1)
        self.assertEqual(put.result(), (False, {"next": None}))
        self.assertLess(put.elapsed, 1)

    def test_abandoned_parts_and_state_are_dropped(self):
        live = self.live(fake_clock=True, sweep=0.02)
        live.file_done("101", "102", ID)
        state = live.transfers["101", "102", ID]
        state.done, state.next, state.seen = False, 0, self.now
        self.put(live, 0)
        self.assertEqual(live.used, 10)
        self.now += 59
        time.sleep(0.05)
        self.assertEqual(live.used, 10)
        self.now += 2
        eventually(lambda: live.used == 0)  # hẹn giờ tự dọn, không cần lời gọi nào
        self.assertIn(("101", "102", ID), live.transfers)
        self.now += 600
        eventually(lambda: not live.transfers)
        eventually(lambda: live.timer is None)

    def test_transfer_count_is_bounded(self):
        live = self.live(fake_clock=True, transfers=3)
        for i in range(6):
            self.now += 1
            live.file_done("101", "102", "%032x" % i)
        self.assertEqual([key[2] for key in live.transfers], ["%032x" % i for i in (3, 4, 5)])


class LiveApiTest(unittest.TestCase):
    """Hợp đồng HTTP của /v1/live/, có cả waitress thật với cấu hình đang dùng."""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name)
        self.live = Live(FAST)
        self.addCleanup(lambda: self.live.timer and self.live.timer.cancel())
        _, self.app = create_apps(self.folder, live=self.live)
        self.api = self.app.test_client()
        connection = sqlite3.connect(self.folder / "directory.db")
        with connection:
            connection.execute("INSERT INTO groups VALUES (3,'Nhà nội')")
            for number, group in [("101", 2), ("102", 2), ("103", 3), ("104", 1)]:
                connection.execute("INSERT INTO contacts VALUES (?,?,'',NULL,?)", (number, number, number * 14 + "x"))
                connection.execute("INSERT INTO membership VALUES (?,?)", (number, group))
        connection.close()

    def headers(self, number):
        return {"Authorization": "Bearer " + number * 14 + "x", "X-Family-Extension": number}

    def call(self, method, path, number="101", **extra):
        return self.api.open("/v1/live/" + path, method=method, headers=self.headers(number), **extra)

    def serve(self):
        http = create_server(self.app, host="127.0.0.1", port=0, **server.API_SERVER)
        Thread(target=http.run, daemon=True).start()
        self.addCleanup(http.close)

        def request(method, path, number="101", body=None):
            client = HTTPConnection("127.0.0.1", http.effective_port, timeout=10)
            try:
                client.request(method, path, body=body, headers=self.headers(number))
                response = client.getresponse()
                return response.status, response.read()
            finally:
                client.close()

        return request

    def test_auth_groups_and_validation(self):
        file = "files/" + ID
        calls = [("POST", "messages", {"json": {"to": "%s", "id": ID, "body": "a"}}),
                 ("GET", file + "/next?to=%s", {}), ("PUT", file + "/0?to=%s", {"data": b"x"}),
                 ("GET", file + "/0?from=%s", {}), ("POST", file + "/done?from=%s", {})]
        for method, path, extra in calls:
            response = self.api.open("/v1/live/" + path, method=method, **extra)
            self.assertEqual((response.status_code, response.json["error"]["code"]), (401, "invalid_token"))
            wrong = dict(self.headers("101"), **{"X-Family-Extension": "102"})
            self.assertEqual(self.api.open("/v1/live/" + path, method=method, headers=wrong,
                                           **extra).status_code, 403)

            def send(peer, number="101"):
                body = {"json": dict(extra["json"], to=peer)} if "json" in extra else extra
                return self.call(method, path.replace("%s", peer), number, **body)

            for peer in ("103", "101", "999"):  # khác nhóm, chính mình, không tồn tại
                response = send(peer)
                self.assertEqual((response.status_code, response.json["error"]["code"]), (403, "forbidden"))
            self.assertEqual(send("abc").status_code, 400)
            # 104 thuộc nhóm Admin nên thấy 103; 103 không thấy 104 nhưng vẫn trao đổi được.
            for peer, number in (("103", "104"), ("104", "103")):
                self.assertIn(send(peer, number).status_code, (200, 204, 409))
        for body in [{}, {"to": "102", "id": "A" * 32, "body": "a"}, {"to": "102", "id": ID, "body": ""},
                     {"to": "102", "id": ID, "body": "é" * 501}, {"to": "102", "id": ID, "body": 1},
                     {"to": "102", "id": ID, "body": "\ud800"}, {"to": 102, "id": ID, "body": "a"}]:
            self.assertEqual(self.call("POST", "messages", json=body).status_code, 400, body)
        self.assertEqual(self.call("POST", "messages", json={"to": "102", "id": ID, "body": "é" * 500}).json,
                         {"delivered": False})
        for path in ["messages?ack=xyz", "messages?ack=" + ",".join([ID] * 51), "files/xyz/next?to=102",
                     file + "/next", file + "/-1?from=102", file + "/1234567?from=102"]:
            self.assertEqual(self.call("GET", path).status_code, 400, path)
        self.assertEqual(self.call("GET", "messages?wait=0&ack=" + ",".join([ID] * 50)).json, {"messages": []})
        self.assertEqual(self.call("DELETE", "messages").json["error"]["code"], "method_not_allowed")

    def test_only_part_upload_accepts_large_body(self):
        path = "files/%s/0?to=102" % ID
        self.assertEqual(self.call("PUT", path, data=b"x" * PART).json, {"next": None})
        self.assertEqual(self.call("PUT", path, data=b"").status_code, 400)
        response = self.call("PUT", path, data=b"x" * (PART + 1))
        self.assertEqual((response.status_code, response.json["error"]["code"]), (413, "too_large"))
        self.assertEqual(self.api.put("/v1/live/" + path, data=b"x" * (PART + 1)).status_code, 401)
        for method, url in [("POST", "/v1/live/messages"), ("POST", "/v1/live/files/%s/done?from=102" % ID),
                            ("PUT", "/v1/device/push-token"), ("POST", "/v1/device/heartbeat")]:
            response = self.api.open(url, method=method, headers=self.headers("101"), data=b"x" * 8193)
            self.assertEqual(response.status_code, 413, url)

    def test_statuses_and_no_intruder(self):
        path = "files/%s/" % ID
        self.live.limits = replace(FAST, receiver_grace=60)
        self.assertEqual(self.call("GET", path + "next?to=102").status_code, 204)
        self.assertEqual(self.call("GET", path + "0?from=101", "102").status_code, 204)
        self.assertEqual(self.call("PUT", path + "0?to=102", data=b"that").json, {"next": 0})
        # 104 (Admin) biết mã tệp cũng chỉ tới được lượt chuyển của riêng nó.
        response = self.call("PUT", path + "0?to=102", "104", data=b"gia")
        self.assertEqual((response.status_code, response.json), (409, {"next": None}))
        self.assertEqual(self.call("GET", path + "0?from=101", "104").status_code, 204)
        self.assertEqual(self.call("POST", path + "done?from=101", "104").status_code, 204)
        response = self.call("GET", path + "0?from=101", "102")
        self.assertEqual((response.status_code, response.data, response.mimetype),
                         (200, b"that", "application/octet-stream"))
        self.assertEqual(response.headers["Cache-Control"], "private, no-store")
        response = self.call("PUT", path + "4?to=102", data=b"x")
        self.assertEqual((response.status_code, response.json), (409, {"next": 0}))
        self.live.limits = replace(FAST, memory=5, receiver_grace=60)
        response = self.call("PUT", path + "1?to=102", data=b"xx")
        self.assertEqual((response.status_code, response.json["error"]["code"]), (503, "busy"))
        self.live.limits = replace(FAST, memory=5, polls_total=0, receiver_grace=60)
        for response in [self.call("PUT", path + "1?to=102", data=b"xx"), self.call("GET", "messages")]:
            self.assertEqual((response.status_code, response.json["error"]["code"]), (429, "rate_limited"))
        self.assertEqual(self.call("POST", path + "done?from=101", "102").status_code, 204)
        self.assertEqual(self.call("GET", path + "next?to=102").json, {"done": True})

    def test_messages_over_waitress_with_all_polls_open(self):
        self.live.limits = replace(FAST, poll=3, deliver=3)
        request = self.serve()
        polls = [Background(request, "GET", "/v1/live/messages", number)
                 for number in ("101", "102", "103") for _ in range(6)]
        eventually(lambda: sum(self.live.polls.values()) == 18)
        started = time.monotonic()
        self.assertEqual(request("GET", "/v1/live/messages", "104")[0], 429)
        self.assertEqual(request("GET", "/v1/directory")[0], 200)
        self.assertEqual(request("GET", "/v1/presence")[0], 200)
        self.assertEqual(request("POST", "/v1/device/heartbeat", body=b'{"app_state":"foreground"}')[0], 204)
        self.assertLess(time.monotonic() - started, 1)
        # Admin gửi cho từng máy; mỗi máy nhận xác nhận thì máy gửi biết ngay.
        for number in ("101", "102", "103"):
            send = Background(request, "POST", "/v1/live/messages", "104",
                              json.dumps({"to": number, "id": ID, "body": "chào"}).encode())
            eventually(lambda: self.live.polls.get(number, 0) == 0)
            self.assertEqual(request("GET", "/v1/live/messages?wait=0&ack=" + ID, number), (200, b'{"messages":[]}\n'))
            status, body = send.result()
            self.assertEqual((status, json.loads(body)), (200, {"delivered": True}))
        for poll in polls:
            status, body = poll.result()
            self.assertEqual((status, [row["body"] for row in json.loads(body)["messages"]]), (200, ["chào"]))

    def test_file_over_waitress_never_touches_disk_or_log(self):
        self.live.limits = replace(FAST, poll=3, room=3)
        request, output = self.serve(), io.StringIO()
        handler = logging.StreamHandler(output)
        logging.getLogger().addHandler(handler)
        self.addCleanup(logging.getLogger().removeHandler, handler)
        parts = [os.urandom(PART) for _ in range(9)] + [os.urandom(1234)]
        path, received = "/v1/live/files/%s/" % ID, []

        def receiver():
            for index in range(len(parts)):
                status, body = request("GET", path + "%d?from=101" % index, "102")
                assert status == 200, status
                received.append(body)
            return request("POST", path + "done?from=101", "102")[0]

        def sender():
            index = json.loads(request("GET", path + "next?to=102")[1])["next"]
            asked = 0
            while True:
                if index < len(parts):
                    status, body = request("PUT", path + "%d?to=102" % index, body=parts[index])
                    assert status in (200, 409), status
                    if status == 200:
                        index += 1
                        continue
                asked += 1
                if json.loads(request("GET", path + "next?to=102")[1]).get("done"):
                    return asked

        def snapshot():
            return {entry.name: (entry.stat().st_mtime_ns, entry.stat().st_size) for entry in self.folder.iterdir()}

        before = snapshot()
        with redirect_stdout(output), redirect_stderr(output), watch_files() as opened:
            jobs = [Background(receiver), Background(sender)]
            self.assertEqual(jobs[0].result(), 204)
            self.assertLess(jobs[1].result(), 40)  # máy gửi không phải hỏi dồn dập
            send = Background(request, "POST", "/v1/live/messages", "101",
                              json.dumps({"to": "102", "id": ID, "body": "noi-dung-kin"}).encode())
            send.result()
        self.assertTrue(received == parts)
        self.assertEqual((opened, snapshot(), self.live.used), ([], before, 0))
        for secret in ("noi-dung-kin", ID, self.headers("101")["Authorization"][7:]):
            self.assertNotIn(secret, output.getvalue())
        # Đối chứng: bộ theo dõi thật sự bắt được tệp tạm mà waitress tạo khi ngưỡng quá thấp.
        with mock.patch.dict(server.API_SERVER, inbuf_overflow=65536), watch_files() as opened:
            self.serve()("PUT", path + "0?to=102", body=parts[0])
        self.assertTrue(opened)


FILE_EVENTS = []  # danh sách đang theo dõi; hook kiểm toán của Python không gỡ được nên chỉ cài một lần


def _audit(event, args):
    if FILE_EVENTS and event == "open" and isinstance(args[2], int) and args[2] & (os.O_WRONLY | os.O_RDWR):
        FILE_EVENTS[-1].append(str(args[0]))


sys.addaudithook(_audit)


@contextmanager
def watch_files():
    """Ghi lại mọi tệp được mở để ghi trong tiến trình, kể cả tệp tạm không tên."""
    opened = []
    FILE_EVENTS.append(opened)
    try:
        yield opened
    finally:
        FILE_EVENTS.remove(opened)


if __name__ == "__main__":
    unittest.main()
