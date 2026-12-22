import hashlib
import hmac
import io
import json
import logging
import re
import secrets
import sqlite3
import time
from collections import deque
from contextlib import contextmanager
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from pathlib import Path
from threading import Lock, Thread
from urllib.parse import urlsplit

from flask import Flask, Response, abort, g, jsonify, redirect, render_template, request
from PIL import Image, ImageOps

NUMBER = re.compile(r"[1-9][0-9]{2,5}")
DIGEST = re.compile(r"[0-9a-f]{64}")
Image.MAX_IMAGE_PIXELS = 20_000_000

PUSH_TOKEN = re.compile(r"[A-Za-z0-9_:-]{20,4096}")
TOKEN_HASH = re.compile(r"[0-9a-fA-F]{64}")
DEFAULT_VOIP_URL = "http://172.30.32.1:8200"
MIN_SECRET_LENGTH = 32
MAX_API_BODY = 8 * 1024
RATE_LIMIT, RATE_WINDOW = 10, 60  # số lần / giây cho mỗi máy lẻ
REGISTRATION_CACHE = 5  # giây
REGISTRATION_TIMEOUT = 1  # giây
REGISTRATION_MAX_BYTES = 256 * 1024
FOREGROUND_WINDOW = 75 * 1000  # mili giây
PUSH_WINDOW = 45 * 60 * 1000  # mili giây
PRESENCE_MAX_AGE = 15  # giây; bộ nhớ đệm trạng thái tổng đài vẫn là REGISTRATION_CACHE
AVATAR_SIZE = 160  # cạnh tối đa (điểm ảnh)
AVATAR_QUALITY = 75
AVATAR_CACHE = "private, max-age=31536000, immutable"
ERRORS = {
    400: ("invalid_request", "Yêu cầu không hợp lệ."),
    401: ("invalid_token", "Mã không hợp lệ."),
    403: ("wrong_extension", "Mã không thuộc máy lẻ này."),
    404: ("not_found", "Không tìm thấy."),
    413: ("too_large", "Yêu cầu quá lớn."),
    429: ("rate_limited", "Thử lại sau ít phút."),
}


def now_ms():
    return int(time.time() * 1000)


def error_response(status):
    code, message = ERRORS[status]
    response = jsonify(error={"code": code, "message": message})
    response.status_code = status
    return response


def fail(status):
    abort(error_response(status))


def usable_secret(value):
    """Trả về mã nội bộ nếu đủ dài, ngược lại là chuỗi rỗng (tắt liên thông)."""
    return value if isinstance(value, str) and len(value) >= MIN_SECRET_LENGTH and value.strip() else ""


def json_body():
    try:
        body = json.loads(request.get_data())
    except (ValueError, RecursionError):
        fail(400)
    if not isinstance(body, dict):
        fail(400)
    return body


@contextmanager
def database(data):
    connection = sqlite3.connect(data / "directory.db")
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA foreign_keys = ON")
    try:
        with connection:
            yield connection
    finally:
        connection.close()


class Registrations:
    """Trạng thái đăng ký lấy từ tổng đài, nhớ tạm cả khi thành công lẫn thất bại."""

    def __init__(self, url, secret):
        self.url, self.secret = url, secret
        self.lock = Lock()
        self.fetched = None
        self.value = None
        self.failing = False

    def get(self):
        """Trả về {số: (đang đăng ký, device_state)} hoặc None nếu không lấy được."""
        if not self.secret:
            return None
        with self.lock:
            if self.fetched is None or time.monotonic() - self.fetched >= REGISTRATION_CACHE:
                try:
                    self.value = self.fetch()
                    self.failing = False
                except (OSError, HTTPException, ValueError, TypeError, KeyError, AttributeError, RecursionError) as error:
                    self.value = None
                    if not self.failing:
                        # Chỉ ghi loại lỗi: thông điệp ngoại lệ có thể chứa mã bí mật.
                        logging.warning("Không lấy được trạng thái từ tổng đài (%s).", type(error).__name__)
                    self.failing = True
                self.fetched = time.monotonic()
            return self.value

    def fetch(self):
        parts = urlsplit(self.url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise ValueError("voip_url")
        connector = HTTPSConnection if parts.scheme == "https" else HTTPConnection
        deadline = time.monotonic() + REGISTRATION_TIMEOUT
        # http.client không theo chuyển hướng và không dùng proxy, nên mã không bị gửi đi nơi khác.
        connection = connector(parts.hostname, parts.port, timeout=REGISTRATION_TIMEOUT)
        try:
            connection.request("GET", parts.path.rstrip("/") + "/internal/v1/registrations",
                               headers={"Authorization": b"Bearer " + self.secret.encode()})
            response = connection.getresponse()
            if response.status != 200:
                raise ValueError("status")
            body = bytearray()
            while chunk := response.read1(4096):
                body += chunk
                if len(body) > REGISTRATION_MAX_BYTES or time.monotonic() > deadline:
                    raise ValueError("response")
        finally:
            connection.close()
        payload = json.loads(body)
        if not isinstance(payload, dict) or payload.get("version") != 1:
            raise ValueError("version")
        result = {}
        for row in payload["registrations"]:
            result[str(row["number"])] = (row.get("registered") is True, str(row.get("device_state")))
        return result


def presence_status(registration, device, now):
    """Xếp một máy lẻ vào busy / online / push_ready / offline, xét theo đúng thứ tự."""
    registered, state = registration or (False, "unavailable")
    if state in ("inuse", "ringing"):
        return "busy"
    seen = device["last_seen"] if device else None
    age = None if seen is None else abs(now - seen)
    if registered or (age is not None and device["app_state"] == "foreground" and age <= FOREGROUND_WINDOW):
        return "online"
    if age is not None and device["push_token"] and age <= PUSH_WINDOW:
        return "push_ready"
    return "offline"


def create_apps(data, ingress_ip="172.30.32.2", internal_secret="", voip_url=DEFAULT_VOIP_URL):
    admin = Flask("directory_admin", template_folder=str(Path(__file__).parent / "templates"))
    api = Flask("directory_api")
    admin.config["MAX_CONTENT_LENGTH"] = 5 * 1024 * 1024
    api.config["MAX_CONTENT_LENGTH"] = MAX_API_BODY
    csrf = secrets.token_urlsafe(32)
    registrations = Registrations(voip_url or DEFAULT_VOIP_URL, usable_secret(internal_secret))
    attempts = {}
    attempts_lock = Lock()

    def db():
        return database(data)

    with db() as connection:
        connection.execute("BEGIN IMMEDIATE")
        legacy = any(column["name"] == "team" for column in connection.execute("PRAGMA table_info(contacts)"))
        if legacy:
            connection.execute("ALTER TABLE contacts RENAME TO legacy_contacts")
        connection.execute("""CREATE TABLE IF NOT EXISTS contacts (
            number TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT NOT NULL, avatar BLOB,
            token TEXT NOT NULL UNIQUE
        )""")
        connection.execute("""CREATE TABLE IF NOT EXISTS groups (
            id INTEGER PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE UNIQUE
        )""")
        connection.execute("INSERT OR IGNORE INTO groups (id,name) VALUES (1,'Admin')")
        connection.execute("""CREATE TABLE IF NOT EXISTS membership (
            number TEXT REFERENCES contacts(number) ON DELETE CASCADE,
            group_id INTEGER REFERENCES groups(id) ON DELETE CASCADE,
            PRIMARY KEY (number, group_id)
        )""")
        if legacy:
            connection.execute("INSERT INTO contacts SELECT number,name,digest,avatar,token FROM legacy_contacts")
            for row in connection.execute("SELECT number,team FROM legacy_contacts").fetchall():
                name = row["team"].strip() or "Chưa phân nhóm"
                if name.casefold() == "admin":
                    name = "Admin (cũ)"
                connection.execute("INSERT OR IGNORE INTO groups (name) VALUES (?)", (name,))
                connection.execute("""INSERT INTO membership SELECT ?,id FROM groups WHERE name=?""",
                                   (row["number"], name))
            connection.execute("DROP TABLE IF EXISTS permissions")
            connection.execute("DROP TABLE legacy_contacts")
        # updated_at chỉ có giá trị khi máy đã từng đăng ký push (trường "managed").
        connection.execute("""CREATE TABLE IF NOT EXISTS devices (
            number TEXT PRIMARY KEY REFERENCES contacts(number) ON DELETE CASCADE,
            push_token TEXT UNIQUE, app_version TEXT, version_code INTEGER, updated_at INTEGER,
            app_state TEXT, last_seen INTEGER
        )""")
        shrink_photos(connection)

    def visible_contacts(connection):
        return connection.execute("""
            SELECT member.number, member.name, member.digest AS avatar
            FROM contacts AS member
            WHERE member.number != ?
              AND EXISTS (
                SELECT 1 FROM membership AS mine WHERE mine.number = ? AND (
                  mine.group_id = 1 OR EXISTS (
                    SELECT 1 FROM membership AS theirs
                    WHERE theirs.number = member.number AND theirs.group_id = mine.group_id
                  )
                )
              )
            ORDER BY member.number
        """, (g.viewer, g.viewer)).fetchall()

    @admin.before_request
    def protect_admin():
        if request.remote_addr != ingress_ip:
            abort(403)
        if request.method == "POST" and not hmac.compare_digest(
                request.form.get("csrf", "").encode(), csrf.encode()):
            abort(403)

    @api.before_request
    def authenticate():
        # Cổng này đi ra Internet: đường dẫn nội bộ không tồn tại ở đây.
        if request.path.lstrip("/").split("/")[0] == "internal":
            return error_response(404)
        device_path = request.path.startswith("/v1/device/") or request.path == "/v1/presence"
        reject = fail if device_path else abort
        received = request.headers.get("Authorization", "")
        if not re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}", received):
            reject(401)
        with db() as connection:
            account = connection.execute("SELECT number FROM contacts WHERE token = ?",
                                         (received[7:],)).fetchone()
        if not account:
            reject(401)
        if ((device_path or request.path == "/v1/directory")
                and request.headers.get("X-Family-Extension") != account[0]):
            reject(403)
        if (request.content_length or 0) > MAX_API_BODY:
            reject(413)
        g.viewer = account[0]
        g.token = received[7:]

    def limit_rate():
        now = time.monotonic()
        with attempts_lock:
            recent = attempts.setdefault((g.viewer, request.method), deque())
            while recent and now - recent[0] >= RATE_WINDOW:
                recent.popleft()
            if len(recent) >= RATE_LIMIT:
                fail(429)
            recent.append(now)

    def lock_account(connection):
        # Kiểm lại trong giao dịch: quản trị viên có thể vừa đổi mã hoặc xóa thành viên.
        connection.execute("BEGIN IMMEDIATE")
        if not connection.execute("SELECT 1 FROM contacts WHERE number=? AND token=?",
                                  (g.viewer, g.token)).fetchone():
            fail(401)

    @api.put("/v1/device/push-token")
    def put_push_token():
        limit_rate()
        body = json_body()
        token = body.get("push_token")
        app_version = body.get("app_version")
        version_code = body.get("version_code")
        if (not isinstance(token, str) or not PUSH_TOKEN.fullmatch(token)
                or body.get("platform", "android") != "android"
                or not (app_version is None or isinstance(app_version, str)
                        and re.fullmatch(r"[A-Za-z0-9._+-]{1,64}", app_version))
                or not (version_code is None or type(version_code) is int and 0 < version_code < 2 ** 31)):
            fail(400)
        updated_at = now_ms()
        with db() as connection:
            lock_account(connection)
            connection.execute("UPDATE devices SET push_token=NULL WHERE push_token=? AND number!=?",
                               (token, g.viewer))
            connection.execute("""
                INSERT INTO devices (number,push_token,app_version,version_code,updated_at)
                VALUES (?,?,?,?,?) ON CONFLICT(number) DO UPDATE SET
                push_token=excluded.push_token,app_version=excluded.app_version,
                version_code=excluded.version_code,updated_at=excluded.updated_at
            """, (g.viewer, token, app_version, version_code, updated_at))
        return jsonify(version=1, number=g.viewer, updated_at=updated_at)

    @api.delete("/v1/device/push-token")
    def delete_push_token():
        limit_rate()
        with db() as connection:
            lock_account(connection)
            connection.execute("UPDATE devices SET push_token=NULL WHERE number=?", (g.viewer,))
        return Response(status=204)

    @api.post("/v1/device/heartbeat")
    def heartbeat():
        app_state = json_body().get("app_state")
        if app_state not in ("foreground", "background"):
            fail(400)
        with db() as connection:
            lock_account(connection)
            connection.execute("""
                INSERT INTO devices (number,app_state,last_seen) VALUES (?,?,?)
                ON CONFLICT(number) DO UPDATE SET
                app_state=excluded.app_state,last_seen=excluded.last_seen
            """, (g.viewer, app_state, now_ms()))
        return Response(status=204)

    @api.get("/v1/presence")
    def presence():
        states = registrations.get()
        now = now_ms()
        with db() as connection:
            rows = visible_contacts(connection)
            devices = {row["number"]: row for row in connection.execute(
                "SELECT number,push_token,app_state,last_seen FROM devices")}
        body = {"version": 1, "account": g.viewer, "max_age_seconds": PRESENCE_MAX_AGE,
                "statuses": {row["number"]: presence_status((states or {}).get(row["number"]),
                                                            devices.get(row["number"]), now)
                             for row in rows}}
        if states is None:
            body["stale"] = True
        # Không khoảng trắng, không xuống dòng: điện thoại hỏi liên tục trên mạng di động.
        return Response(json.dumps(body, separators=(",", ":")), mimetype="application/json")

    @api.after_request
    @admin.after_request
    def no_public_cache(response):
        # Chỉ ảnh đại diện của API thiết bị tự đặt Cache-Control; còn lại không được lưu.
        response.headers.setdefault("Cache-Control", "private, no-store")
        response.headers["X-Content-Type-Options"] = "nosniff"
        return response

    @admin.route("/", methods=["GET", "POST"])
    def manage():
        with db() as connection:
            if request.method == "POST":
                connection.execute("BEGIN IMMEDIATE")
                action = request.form.get("action")
                if action == "group_add":
                    name = request.form.get("group_name", "").strip()
                    if not 1 <= len(name) <= 60:
                        abort(400, "Tên nhóm phải có từ 1 đến 60 ký tự.")
                    if connection.execute("SELECT COUNT(*) FROM groups").fetchone()[0] >= 100:
                        abort(400, "Đã đủ 100 nhóm.")
                    try:
                        connection.execute("INSERT INTO groups (name) VALUES (?)", (name,))
                    except sqlite3.IntegrityError:
                        abort(409, "Tên nhóm đã tồn tại.")
                    return redirect("./", code=303)
                number = request.form.get("number", "").strip()
                if not NUMBER.fullmatch(number):
                    abort(400, "Số máy lẻ phải có từ 3 đến 6 chữ số.")
                existing = connection.execute("SELECT * FROM contacts WHERE number=?", (number,)).fetchone()
                if action == "rotate":
                    connection.execute("UPDATE contacts SET token=? WHERE number=?",
                                       (secrets.token_urlsafe(32), number))
                    # Máy cũ mất quyền thì cũng không được nhận cuộc gọi đánh thức nữa.
                    connection.execute("""UPDATE devices SET push_token=NULL,app_state=NULL,last_seen=NULL
                                          WHERE number=?""", (number,))
                    return redirect("./", code=303)
                if action == "delete":
                    connection.execute("DELETE FROM contacts WHERE number=?", (number,))
                    return redirect("./", code=303)
                name = request.form.get("name", "").strip()
                group_ids = set(request.form.getlist("groups"))
                known = {str(row["id"]) for row in connection.execute("SELECT id FROM groups")}
                if action != "save" or not 1 <= len(name) <= 100 or not group_ids or not group_ids <= known:
                    abort(400, "Kiểm tra tên hiển thị và chọn ít nhất một nhóm.")
                if not existing and connection.execute("SELECT COUNT(*) FROM contacts").fetchone()[0] >= 200:
                    abort(400, "Danh bạ đã đủ 200 thành viên.")
                upload = request.files.get("avatar")
                photo = existing["avatar"] if existing else None
                if upload and upload.filename:
                    try:
                        photo = prepare_photo(upload.stream)
                    except (OSError, ValueError, Image.DecompressionBombError):
                        abort(400, "Không đọc được ảnh hoặc ảnh quá lớn.")
                elif request.form.get("clear") == "yes":
                    photo = None
                digest = hashlib.sha256(photo).hexdigest() if photo else ""
                connection.execute("""
                    INSERT INTO contacts (number,name,digest,avatar,token)
                    VALUES (?,?,?,?,?) ON CONFLICT(number) DO UPDATE SET
                    name=excluded.name,digest=excluded.digest,avatar=excluded.avatar
                """, (number, name, digest, photo, secrets.token_urlsafe(32)))
                connection.execute("DELETE FROM membership WHERE number=?", (number,))
                connection.executemany("INSERT INTO membership VALUES (?,?)",
                                       [(number, group_id) for group_id in group_ids])
                return redirect("./", code=303)
            rows = connection.execute("""
                SELECT contacts.number,name,digest,token,push_token IS NOT NULL AS push
                FROM contacts LEFT JOIN devices ON devices.number = contacts.number
                ORDER BY name COLLATE NOCASE,contacts.number""").fetchall()
            groups = connection.execute("SELECT id,name FROM groups ORDER BY name COLLATE NOCASE").fetchall()
            memberships = {}
            for row in connection.execute("SELECT number,group_id FROM membership"):
                memberships.setdefault(row["number"], set()).add(row["group_id"])
        return render_template("index.html", contacts=rows, groups=groups, memberships=memberships, csrf=csrf)

    def photo_response(digest):
        if not DIGEST.fullmatch(digest):
            abort(404)
        with db() as connection:
            row = connection.execute("SELECT avatar FROM contacts WHERE digest = ? LIMIT 1",
                                     (digest,)).fetchone()
        if not row:
            abort(404)
        return Response(row[0], mimetype="image/jpeg")

    admin.add_url_rule("/avatar/<digest>", "avatar", photo_response)

    @api.get("/v1/avatar/<digest>")
    def api_avatar(digest):
        with db() as connection:
            if not any(row["avatar"] == digest for row in visible_contacts(connection)):
                abort(404)
            row = connection.execute("SELECT avatar FROM contacts WHERE digest=? LIMIT 1", (digest,)).fetchone()
        if not row:
            abort(404)
        # Đến đây mã và quyền nhìn thấy đã được kiểm tra, mới được trả 200 hoặc 304.
        response = Response(row[0], mimetype="image/jpeg")
        response.set_etag(digest)
        response.headers["Cache-Control"] = AVATAR_CACHE
        return response.make_conditional(request)

    @api.get("/v1/directory")
    def directory():
        with db() as connection:
            rows = visible_contacts(connection)
        response = jsonify(account=g.viewer, contacts=[dict(row) for row in rows])
        response.add_etag()
        return response.make_conditional(request)

    return admin, api


def create_internal_app(data, internal_secret):
    """API nội bộ (8101) cho tổng đài. Trả về None khi chưa cấu hình mã nội bộ.

    Gọi sau create_apps() vì create_apps() tạo và nâng cấp cơ sở dữ liệu.
    """
    secret = usable_secret(internal_secret)
    if not secret:
        return None
    internal = Flask("directory_internal")
    internal.config["MAX_CONTENT_LENGTH"] = MAX_API_BODY
    expected = b"Bearer " + secret.encode()

    @internal.before_request
    def authenticate():
        received = request.headers.get("Authorization", "").encode("latin-1", "replace")
        if not hmac.compare_digest(received, expected):
            return error_response(401)

    @internal.after_request
    def no_cache(response):
        response.headers["Cache-Control"] = "private, no-store"
        response.headers["X-Content-Type-Options"] = "nosniff"
        return response

    @internal.errorhandler(404)
    def missing(_):
        return error_response(404)

    @internal.get("/internal/v1/push-targets/<number>")
    def push_target(number):
        with database(data) as connection:
            row = connection.execute("""
                SELECT push_token,updated_at FROM contacts
                LEFT JOIN devices ON devices.number = contacts.number
                WHERE contacts.number = ?""", (number,)).fetchone()
        if not row:
            fail(404)
        token = row["push_token"]
        return jsonify(version=1, number=number, push_token=token,
                       managed=row["updated_at"] is not None,
                       updated_at=row["updated_at"] if token else None)

    @internal.post("/internal/v1/push-targets/<number>/invalidate")
    def invalidate(number):
        digest = json_body().get("token_sha256")
        if not isinstance(digest, str) or not TOKEN_HASH.fullmatch(digest):
            fail(400)
        with database(data) as connection:
            connection.execute("BEGIN IMMEDIATE")
            row = connection.execute("SELECT push_token FROM devices WHERE number=?", (number,)).fetchone()
            if row and row["push_token"] and hmac.compare_digest(
                    hashlib.sha256(row["push_token"].encode()).hexdigest(), digest.lower()):
                connection.execute("UPDATE devices SET push_token=NULL WHERE number=?", (number,))
        return Response(status=204)

    return internal


def load_options(data):
    try:
        options = json.loads((data / "options.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return options if isinstance(options, dict) else {}


def prepare_photo(stream):
    """Cắt vuông từ giữa, thu về tối đa AVATAR_SIZE (không phóng to) và nén JPEG."""
    with Image.open(stream) as image:
        if image.width * image.height > Image.MAX_IMAGE_PIXELS:
            raise ValueError("Image too large")
        image = ImageOps.exif_transpose(image).convert("RGB")
        side = min(AVATAR_SIZE, *image.size)
        image = ImageOps.fit(image, (side, side), method=Image.Resampling.LANCZOS)
        output = io.BytesIO()
        image.save(output, format="JPEG", quality=AVATAR_QUALITY, optimize=True)
        return output.getvalue()


def shrink_photos(connection):
    """Chuyển đổi ảnh cỡ lớn đã lưu từ bản cũ. Ảnh đã đạt chuẩn được giữ nguyên từng byte."""
    numbers = [row[0] for row in connection.execute("SELECT number FROM contacts WHERE avatar IS NOT NULL")]
    for number in numbers:  # đọc từng ảnh một để tốn ít RAM
        photo = connection.execute("SELECT avatar FROM contacts WHERE number=?", (number,)).fetchone()[0]
        try:
            with Image.open(io.BytesIO(photo)) as image:
                if image.format == "JPEG" and max(image.size) <= AVATAR_SIZE:
                    continue
            smaller = prepare_photo(io.BytesIO(photo))
        except Exception as error:  # ảnh hỏng không được làm add-on ngừng khởi động
            logging.warning("Giữ nguyên ảnh không đọc được của máy lẻ %s (%s).", number, type(error).__name__)
            continue
        connection.execute("UPDATE contacts SET avatar=?,digest=? WHERE number=?",
                           (smaller, hashlib.sha256(smaller).hexdigest(), number))


if __name__ == "__main__":
    from waitress import serve

    data = Path("/data")
    options = load_options(data)
    secret = options.get("internal_secret") or ""
    admin, api = create_apps(data, internal_secret=secret, voip_url=options.get("voip_url") or DEFAULT_VOIP_URL)
    internal = create_internal_app(data, secret)
    if internal:
        # 8101 không khai báo trong "ports" nên chỉ mạng nội bộ của Supervisor gọi được.
        Thread(target=serve, args=(internal,), kwargs={"port": 8101, "threads": 1,
               "max_request_body_size": 2 * MAX_API_BODY}, daemon=True).start()
    elif secret:
        logging.warning("internal_secret ngắn hơn %s ký tự nên liên thông bị tắt.", MIN_SECRET_LENGTH)
    Thread(target=serve, args=(admin,), kwargs={"port": 8099, "threads": 2,
           "max_request_body_size": 5 * 1024 * 1024}, daemon=True).start()
    serve(api, port=8100, threads=2, max_request_body_size=2 * MAX_API_BODY)
