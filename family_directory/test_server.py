import hashlib
import io
import json
import logging
import re
import sqlite3
import tempfile
import time
import unittest
from contextlib import redirect_stderr, redirect_stdout
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from unittest import mock

import server
from PIL import Image
from server import create_apps, create_internal_app
from waitress.server import create_server

SECRET = "noi-bo-" + "x" * 40
INTERNAL = {"Authorization": "Bearer " + SECRET}


class FakeVoip:
    """Tổng đài giả cho GET /internal/v1/registrations."""

    def __init__(self):
        self.rows, self.body, self.status, self.delay, self.calls = [], None, 200, 0, []
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                fake.calls.append((self.path, self.headers.get("Authorization")))
                time.sleep(fake.delay)
                body = fake.body if fake.body is not None else json.dumps(
                    {"version": 1, "generated_at": 1, "registrations": fake.rows}).encode()
                try:
                    self.send_response(fake.status)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                except OSError:
                    pass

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
        for secret in ["", "x" * 31, " " * 40, None]:
            self.assertIsNone(create_internal_app(self.folder, secret))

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
        self.assertIsNone(self.internal)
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


if __name__ == "__main__":
    unittest.main()
