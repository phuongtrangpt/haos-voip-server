import base64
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

import qrcode
from flask import Flask, Response, abort, g, jsonify, redirect, render_template, request
from PIL import Image, ImageOps
from qrcode.constants import ERROR_CORRECT_M
from werkzeug.exceptions import HTTPException as HttpError

from live import Busy, Full, Live

NUMBER = re.compile(r"[1-9][0-9]{2,5}")
DIGEST = re.compile(r"[0-9a-f]{64}")
Image.MAX_IMAGE_PIXELS = 20_000_000

PUSH_TOKEN = re.compile(r"[A-Za-z0-9_:-]{20,4096}")
TOKEN_HASH = re.compile(r"[0-9a-fA-F]{64}")
PAIR_SECRET = re.compile(r"[A-Za-z0-9_-]{43}")  # 32 byte base64url không đệm
#: Chỉ gốc https://tên-miền[:cổng], không có đường dẫn: ứng dụng Android chỉ nhận gốc như vậy.
PUBLIC_URL = re.compile(r"https://[A-Za-z0-9.-]{1,253}(?::([0-9]{1,5}))?")
DEFAULT_VOIP_URL = "http://172.30.32.1:8200"
PAIR_SOURCE = "172.30.32.1"  # tổng đài chạy mạng host; chỉ nhận /pair từ địa chỉ này
PAIR_PATH = "/internal/v1/pair"
DEFAULT_GROUP = "Gia đình"  # tạo sẵn khi cơ sở dữ liệu mới tinh
MIN_SECRET_LENGTH = 32
MAX_API_BODY = 8 * 1024
MAX_PART_BODY = 512 * 1024 + 16  # một mảnh tệp đã mã hóa: 512 KiB và thẻ GCM
MAX_MESSAGE = 1000  # byte UTF-8
MAX_ACKS = 50
LIVE_ID = re.compile(r"[a-f0-9]{32}")
PART_INDEX = re.compile(r"[0-9]{1,6}")
#: Waitress cho cổng 8100. 24 luồng = 18 lời gọi chờ + 4 lời gọi gửi tin + 2 cho danh bạ, nhịp tim, presence.
#: Waitress chuyển thân yêu cầu hoặc câu trả lời sang tệp tạm khi đạt ngưỡng *_overflow (so sánh >=),
#: nên hai ngưỡng phải lớn hơn hẳn một mảnh kèm phần đầu HTTP.
API_SERVER = {"threads": 24, "max_request_body_size": MAX_PART_BODY + 2 * MAX_API_BODY,
              "inbuf_overflow": 1024 * 1024, "outbuf_overflow": 1024 * 1024}
RATE_LIMIT, RATE_WINDOW = 10, 60  # số lần / giây cho mỗi máy lẻ
REGISTRATION_CACHE = 5  # giây
REGISTRATION_TIMEOUT = 1  # giây
REGISTRATION_MAX_BYTES = 256 * 1024
VOIP_TIMEOUT = 3  # giây; gọi tổng đài khi quản trị viên thao tác, không phải đường nóng
VOIP_MAX_BYTES = 64 * 1024
FOREGROUND_WINDOW = 75 * 1000  # mili giây
PUSH_WINDOW = 45 * 60 * 1000  # mili giây
PRESENCE_MAX_AGE = 15  # giây; bộ nhớ đệm trạng thái tổng đài vẫn là REGISTRATION_CACHE
AVATAR_SIZE = 160  # cạnh tối đa (điểm ảnh)
AVATAR_QUALITY = 75
AVATAR_CACHE = "private, max-age=31536000, immutable"
QR_QUIET_ZONE = 4  # số ô trắng bao quanh theo tiêu chuẩn
NOTICES = {
    "saved": "Đã lưu.",
    "ext_created": "Đã lưu và tạo máy lẻ trong tổng đài.",
    "ext_failed": "Đã lưu hồ sơ nhưng chưa tạo được máy lẻ trong tổng đài (tổng đài không trả lời hoặc từ chối). Thử lại sau hoặc tạo máy trong add-on VoIP Server.",
    "ext_unpaired": "Đã lưu hồ sơ. Chưa ghép với tổng đài nên chưa tạo máy lẻ; tổng đài sẽ tự ghép khi chạy.",
    "unpaired": "Đã bỏ ghép với tổng đài. Tổng đài sẽ thử ghép lại theo chu kỳ của nó.",
}
ERRORS = {
    400: ("invalid_request", "Yêu cầu không hợp lệ."),
    401: ("invalid_token", "Mã không hợp lệ."),
    403: ("forbidden", "Không được phép."),
    404: ("not_found", "Không tìm thấy."),
    409: ("conflict", "Đã ghép với mã khác."),
    413: ("too_large", "Yêu cầu quá lớn."),
    405: ("method_not_allowed", "Phương thức không được hỗ trợ."),
    429: ("rate_limited", "Thử lại sau ít phút."),
    503: ("busy", "Máy chủ đang hết chỗ, thử lại sau."),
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


def usable_public_url(value):
    """Chỉ nhận gốc https://tên-miền[:cổng] (dấu / cuối được cắt); đường dẫn hoặc cổng ngoài 1-65535 thì trả về chuỗi rỗng, không ném lỗi."""
    value = value.strip().rstrip("/") if isinstance(value, str) else ""
    match = PUBLIC_URL.fullmatch(value)
    if not match:
        return ""
    port = match.group(1)
    if port is not None and not 1 <= int(port) <= 65535:
        return ""
    return value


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


def effective_secret(data, manual):
    """Mã nội bộ đang có hiệu lực: mã nhập tay được ưu tiên; không có thì dùng mã đã ghép trong /data.

    Đọc lại từ cơ sở dữ liệu mỗi lần nên ghép hoặc bỏ ghép có hiệu lực ngay, không cần khởi động lại.
    """
    if manual.strip():
        return usable_secret(manual)
    with database(data) as connection:
        row = connection.execute("SELECT secret FROM pairing WHERE id = 1").fetchone()
    return row["secret"] if row else ""


def pairing_state(data, manual):
    """'manual' khi nhập tay, 'paired' khi đã ghép, 'unpaired' khi chưa."""
    if manual.strip():
        return "manual"
    with database(data) as connection:
        row = connection.execute("SELECT 1 FROM pairing WHERE id = 1").fetchone()
    return "paired" if row else "unpaired"


def pair_secret(data, manual, secret):
    """Ghép một lần, nguyên tử trong một giao dịch. Trả 204 khi chưa ghép hoặc trùng mã; 409 khi khác mã."""
    with database(data) as connection:
        connection.execute("BEGIN IMMEDIATE")
        row = connection.execute("SELECT secret FROM pairing WHERE id = 1").fetchone()
        if manual.strip():
            expected = usable_secret(manual)
            if not expected or not hmac.compare_digest(expected.encode(), secret.encode()):
                return 409
            connection.execute("""INSERT INTO pairing (id, secret) VALUES (1, ?)
                                  ON CONFLICT(id) DO UPDATE SET secret = excluded.secret""", (secret,))
            return 204
        if row is None:
            connection.execute("INSERT INTO pairing (id, secret) VALUES (1, ?)", (secret,))
            return 204
        return 204 if hmac.compare_digest(row["secret"].encode(), secret.encode()) else 409


def voip_request(url, secret, method, path, payload=None):
    """Gọi API nội bộ của tổng đài. Không theo chuyển hướng, không dùng proxy nên mã không đi nơi khác.

    Trả (mã HTTP, thân tối đa VOIP_MAX_BYTES). Lỗi kết nối ném OSError/HTTPException/ValueError.
    """
    parts = urlsplit(url)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise ValueError("voip_url")
    connector = HTTPSConnection if parts.scheme == "https" else HTTPConnection
    connection = connector(parts.hostname, parts.port, timeout=VOIP_TIMEOUT)
    headers = {"Authorization": b"Bearer " + secret.encode()}
    body = None
    if payload is not None:
        body = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    try:
        connection.request(method, parts.path.rstrip("/") + path, body=body, headers=headers)
        response = connection.getresponse()
        return response.status, response.read(VOIP_MAX_BYTES)
    finally:
        connection.close()


class Registrations:
    """Trạng thái đăng ký lấy từ tổng đài, nhớ tạm cả khi thành công lẫn thất bại."""

    def __init__(self, url, data, manual):
        self.url, self.data, self.manual = url, data, manual
        self.lock = Lock()
        self.fetched = None
        self.value = None
        self.failing = False

    def get(self):
        """Trả về {số: (đang đăng ký, device_state)} hoặc None nếu không lấy được hoặc chưa ghép."""
        with self.lock:
            secret = effective_secret(self.data, self.manual)
            if not secret:
                return None
            if self.fetched is None or time.monotonic() - self.fetched >= REGISTRATION_CACHE:
                try:
                    self.value = self.fetch(secret)
                    self.failing = False
                except (OSError, HTTPException, ValueError, TypeError, KeyError, AttributeError, RecursionError) as error:
                    self.value = None
                    if not self.failing:
                        # Chỉ ghi loại lỗi: thông điệp ngoại lệ có thể chứa mã bí mật.
                        logging.warning("Không lấy được trạng thái từ tổng đài (%s).", type(error).__name__)
                    self.failing = True
                self.fetched = time.monotonic()
            return self.value

    def fetch(self, secret):
        parts = urlsplit(self.url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise ValueError("voip_url")
        connector = HTTPSConnection if parts.scheme == "https" else HTTPConnection
        deadline = time.monotonic() + REGISTRATION_TIMEOUT
        connection = connector(parts.hostname, parts.port, timeout=REGISTRATION_TIMEOUT)
        try:
            connection.request("GET", parts.path.rstrip("/") + "/internal/v1/registrations",
                               headers={"Authorization": b"Bearer " + secret.encode()})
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


def ensure_extension_result(status):
    return {201: "ext_created", 200: "saved"}.get(status, "ext_failed")


def read_provisioning(body):
    """Kiểm tra JSON provisioning của tổng đài (mục 4 hợp đồng). Ném ValueError nếu sai."""
    info = json.loads(body)
    if not isinstance(info, dict) or info.get("version") != 1:
        raise ValueError("provisioning")
    host, tls, password, lan_ip = info.get("host"), info.get("tls"), info.get("password"), info.get("lan_ip")
    if not (isinstance(host, str) and host and isinstance(tls, bool)
            and isinstance(password, str) and password and (lan_ip is None or isinstance(lan_ip, str))):
        raise ValueError("provisioning")
    return {"host": host, "tls": tls, "password": password, "lan_ip": lan_ip}


def qr_payload(number, token, info, public):
    """Nội dung QR (mục 5): callgiadinh: + base64url không đệm của JSON."""
    directory = public or "http://%s:8100" % info["lan_ip"]
    body = {"v": 1, "host": info["host"], "tls": info["tls"], "ext": number,
            "pw": info["password"], "dir": directory, "code": token}
    raw = json.dumps(body, separators=(",", ":")).encode()
    return "callgiadinh:" + base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def qr_svg(text):
    """SVG nội tuyến: nền trắng, vùng lặng đủ rộng, mỗi ô đen là một hình vuông 1x1."""
    code = qrcode.QRCode(error_correction=ERROR_CORRECT_M, border=0)
    code.add_data(text)
    code.make(fit=True)
    matrix = code.get_matrix()
    size = len(matrix) + 2 * QR_QUIET_ZONE
    commands = []
    for y, row in enumerate(matrix):
        x = 0
        while x < len(row):
            if not row[x]:
                x += 1
                continue
            start = x
            while x < len(row) and row[x]:
                x += 1
            commands.append("M%d %dh%dv1h-%dz" % (start + QR_QUIET_ZONE, y + QR_QUIET_ZONE, x - start, x - start))
    path = "".join(commands)
    return ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %d %d" role="img" '
            'aria-label="Mã QR thiết lập"><rect width="%d" height="%d" fill="#fff"/>'
            '<path fill="#000" d="%s"/></svg>') % (size, size, size, size, path)


def create_apps(data, ingress_ip="172.30.32.2", internal_secret="", voip_url=DEFAULT_VOIP_URL, public_url="",
                live=None):
    admin = Flask("directory_admin", template_folder=str(Path(__file__).parent / "templates"))
    api = Flask("directory_api")
    admin.config["MAX_CONTENT_LENGTH"] = 5 * 1024 * 1024
    api.config["MAX_CONTENT_LENGTH"] = MAX_API_BODY
    csrf = secrets.token_urlsafe(32)
    manual = internal_secret or ""
    voip_url = voip_url or DEFAULT_VOIP_URL
    public = usable_public_url(public_url)
    public_invalid = isinstance(public_url, str) and bool(public_url.strip()) and not public
    registrations = Registrations(voip_url, data, manual)
    live = live or Live()
    attempts = {}
    attempts_lock = Lock()

    def db():
        return database(data)

    with db() as connection:
        connection.execute("BEGIN IMMEDIATE")
        # Đọc trước khi tạo bảng: cơ sở dữ liệu mới tinh thì chưa có bảng contacts.
        fresh = connection.execute(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'contacts'").fetchone() is None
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
        if fresh:
            connection.execute("INSERT OR IGNORE INTO groups (name) VALUES (?)", (DEFAULT_GROUP,))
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
        # Mã ghép với tổng đài: một dòng duy nhất, nằm trong /data.
        connection.execute("""CREATE TABLE IF NOT EXISTS pairing (
            id INTEGER PRIMARY KEY CHECK (id = 1), secret TEXT NOT NULL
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
        device_path = request.path.startswith(("/v1/device/", "/v1/live/")) or request.path == "/v1/presence"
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
        # Chỉ đường PUT mảnh tệp được gửi thân lớn; thân chưa được đọc ở bước này.
        limit = MAX_PART_BODY if request.endpoint == "put_part" else MAX_API_BODY
        request.max_content_length = limit
        if (request.content_length or 0) > limit:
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

    @api.errorhandler(HttpError)
    def live_error(error):
        # Mọi lỗi dưới /v1/live/ là JSON; các đường cũ giữ nguyên câu trả lời như trước.
        if error.response is None and request.path.startswith("/v1/live/") and error.code in ERRORS:
            return error_response(error.code)
        return error

    @api.errorhandler(Busy)
    def live_busy(_):
        return error_response(429)

    @api.errorhandler(Full)
    def live_full(_):
        return error_response(503)

    def require_peer(number):
        """Hai máy được trao đổi khi ít nhất một bên thấy bên kia. Số không tồn tại cũng là 403."""
        if not isinstance(number, str) or not NUMBER.fullmatch(number):
            fail(400)
        with db() as connection:
            allowed = connection.execute("""
                SELECT 1 FROM membership AS mine JOIN membership AS theirs
                WHERE mine.number = ? AND theirs.number = ? AND mine.number != theirs.number
                  AND (mine.group_id = 1 OR theirs.group_id = 1 OR mine.group_id = theirs.group_id)
                LIMIT 1""", (g.viewer, number)).fetchone()
        if not allowed:
            fail(403)
        return number

    def part_index(text):
        if not PART_INDEX.fullmatch(text):
            fail(400)
        return int(text)

    def live_id(value):
        if not isinstance(value, str) or not LIVE_ID.fullmatch(value):
            fail(400)
        return value

    @api.post("/v1/live/messages")
    def send_message():
        body = json_body()
        ident, text = live_id(body.get("id")), body.get("body")
        try:
            size = len(text.encode()) if isinstance(text, str) else 0
        except UnicodeEncodeError:
            fail(400)
        if not 1 <= size <= MAX_MESSAGE:
            fail(400)
        receiver = require_peer(body.get("to"))
        try:
            return jsonify(delivered=live.send(g.viewer, receiver, ident, text))
        except ValueError:  # cùng mã nhưng khác nội dung
            fail(400)

    @api.get("/v1/live/messages")
    def receive_messages():
        acks = [live_id(value) for value in request.args.get("ack", "").split(",") if value]
        if len(acks) > MAX_ACKS:
            fail(400)
        return jsonify(messages=live.receive(g.viewer, acks, request.args.get("wait") != "0"))

    @api.get("/v1/live/files/<ident>/next")
    def next_part(ident):
        answer = live.file_next(g.viewer, require_peer(request.args.get("to")), live_id(ident))
        return Response(status=204) if answer is None else jsonify(answer)

    @api.put("/v1/live/files/<ident>/<index>")
    def put_part(ident, index):
        ident, index, size = live_id(ident), part_index(index), request.content_length or 0
        receiver = require_peer(request.args.get("to"))
        if not size:
            fail(400)
        try:
            accepted, answer = live.file_put(g.viewer, receiver, ident, index, size,
                                             lambda: request.get_data(cache=False))
        except ValueError:  # thân ngắn hơn đã khai báo
            fail(400)
        return jsonify(answer), 200 if accepted else 409

    @api.get("/v1/live/files/<ident>/<index>")
    def get_part(ident, index):
        ident, index = live_id(ident), part_index(index)
        part = live.file_get(require_peer(request.args.get("from")), g.viewer, ident, index)
        return Response(status=204) if part is None else Response(part, mimetype="application/octet-stream")

    @api.post("/v1/live/files/<ident>/done")
    def finish_file(ident):
        live.file_done(require_peer(request.args.get("from")), g.viewer, live_id(ident))
        return Response(status=204)

    @api.after_request
    @admin.after_request
    def no_public_cache(response):
        # Chỉ ảnh đại diện của API thiết bị tự đặt Cache-Control; còn lại không được lưu.
        response.headers.setdefault("Cache-Control", "private, no-store")
        response.headers["X-Content-Type-Options"] = "nosniff"
        return response

    def ensure_extension(number):
        """Tạo máy lẻ trong tổng đài cho hồ sơ mới. Trả về mã thông báo (xem NOTICES)."""
        secret = effective_secret(data, manual)
        if not secret:
            return "ext_unpaired"
        try:
            status, _ = voip_request(voip_url, secret, "POST", "/internal/v1/extensions", {"number": number})
        except (OSError, HTTPException, ValueError) as error:
            logging.warning("Không tạo được máy lẻ trong tổng đài (%s).", type(error).__name__)
            return "ext_failed"
        if status not in (200, 201):
            logging.warning("Tổng đài trả mã %d khi tạo máy lẻ.", status)
        return ensure_extension_result(status)

    def qr_page(number):
        """Tạo QR thiết lập cho một máy lẻ. Chỉ gọi khi quản trị viên bấm; không ghi log nội dung."""
        if not NUMBER.fullmatch(number):
            abort(400, "Số máy lẻ không hợp lệ.")
        with db() as connection:
            row = connection.execute("SELECT name, token FROM contacts WHERE number=?", (number,)).fetchone()
        if not row:
            abort(404)

        def failed(message):
            return render_template("qr.html", name=row["name"], number=number, svg="", error=message)

        secret = effective_secret(data, manual)
        if not secret:
            return failed("Chưa ghép với tổng đài nên chưa có mã thiết lập. Kiểm tra add-on VoIP Server đang chạy.")
        try:
            status, body = voip_request(voip_url, secret, "GET", "/internal/v1/provisioning/" + number)
        except (OSError, HTTPException, ValueError) as error:
            logging.warning("Không lấy được thông tin máy lẻ từ tổng đài (%s).", type(error).__name__)
            return failed("Không kết nối được tổng đài. Thử lại sau.")
        if status == 404:
            return failed("Máy %s chưa có trong tổng đài." % number)
        if status != 200:
            logging.warning("Tổng đài trả mã %d khi lấy thông tin máy lẻ.", status)
            return failed("Tổng đài từ chối yêu cầu lấy thông tin máy lẻ.")
        try:
            info = read_provisioning(body)
        except ValueError:
            return failed("Phản hồi của tổng đài không đúng định dạng.")
        if info["tls"] and not public:
            return failed("Tổng đài đang bật chế độ Internet (TLS) nhưng chưa đặt public_url (https://...). "
                          "Đặt tùy chọn public_url rồi khởi động lại add-on.")
        if not public and not info["lan_ip"]:
            return failed("Tổng đài chưa xác định được địa chỉ LAN.")
        svg = qr_svg(qr_payload(number, row["token"], info, public))
        return render_template("qr.html", name=row["name"], number=number, svg=svg, error="")

    def manage_post():
        action = request.form.get("action")
        if action == "unpair":
            with db() as connection:
                connection.execute("BEGIN IMMEDIATE")
                connection.execute("DELETE FROM pairing WHERE id = 1")
            return redirect("./?notice=unpaired", code=303)
        if action == "qr":
            return qr_page(request.form.get("number", "").strip())
        with db() as connection:
            connection.execute("BEGIN IMMEDIATE")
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
        # Gọi tổng đài sau khi đã lưu, không giữ khóa ghi trong lúc chờ mạng.
        notice = ensure_extension(number) if existing is None else "saved"
        return redirect("./?notice=" + notice, code=303)

    @admin.route("/", methods=["GET", "POST"])
    def manage():
        if request.method == "POST":
            return manage_post()
        with db() as connection:
            rows = connection.execute("""
                SELECT contacts.number,name,digest,token,push_token IS NOT NULL AS push
                FROM contacts LEFT JOIN devices ON devices.number = contacts.number
                ORDER BY name COLLATE NOCASE,contacts.number""").fetchall()
            groups = connection.execute("SELECT id,name FROM groups ORDER BY name COLLATE NOCASE").fetchall()
            memberships = {}
            for row in connection.execute("SELECT number,group_id FROM membership"):
                memberships.setdefault(row["number"], set()).add(row["group_id"])
            defaults = [row["id"] for row in connection.execute(
                "SELECT id FROM groups WHERE name = ?", (DEFAULT_GROUP,))]
        return render_template("index.html", contacts=rows, groups=groups, memberships=memberships,
                               csrf=csrf, default_ids=defaults, pairing=pairing_state(data, manual),
                               notice=NOTICES.get(request.args.get("notice"), ""),
                               public_invalid=public_invalid, suggest="" if rows else "101")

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


def create_internal_app(data, internal_secret=""):
    """API nội bộ (8101) cho tổng đài. Luôn được tạo; khi chưa có mã thì mọi đường trừ /pair trả 401.

    Gọi sau create_apps() vì create_apps() tạo và nâng cấp cơ sở dữ liệu.
    """
    manual = internal_secret or ""
    internal = Flask("directory_internal")
    internal.config["MAX_CONTENT_LENGTH"] = MAX_API_BODY

    @internal.before_request
    def authenticate():
        if request.method == "POST" and request.path == PAIR_PATH:
            return None  # /pair không dùng Bearer; kiểm tra địa chỉ nguồn trong handler
        expected = effective_secret(data, manual)
        received = request.headers.get("Authorization", "").encode("latin-1", "replace")
        if not expected or not hmac.compare_digest(received, b"Bearer " + expected.encode()):
            return error_response(401)

    @internal.after_request
    def no_cache(response):
        response.headers["Cache-Control"] = "private, no-store"
        response.headers["X-Content-Type-Options"] = "nosniff"
        return response

    @internal.errorhandler(404)
    def missing(_):
        return error_response(404)

    @internal.post(PAIR_PATH)
    def pair():
        # remote_addr là địa chỉ socket thật; waitress không tin X-Forwarded-For khi không có proxy tin cậy.
        if request.remote_addr != PAIR_SOURCE:
            return error_response(403)
        secret = json_body().get("secret")
        if not isinstance(secret, str) or not 1 <= len(secret) <= 256:
            fail(400)
        # Khi nhập tay, mã phải trùng đúng chuỗi nhập tay (có thể dài hơn 43 ký tự) nên không kiểm định dạng.
        if not manual.strip() and not PAIR_SECRET.fullmatch(secret):
            fail(400)
        return Response(status=pair_secret(data, manual, secret))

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
    if not isinstance(secret, str):
        secret = ""
    if secret.strip() and not usable_secret(secret):
        logging.warning("internal_secret ngắn hơn %s ký tự nên dùng mã nhập tay bị tắt.", MIN_SECRET_LENGTH)
    admin, api = create_apps(data, internal_secret=secret,
                             voip_url=options.get("voip_url") or DEFAULT_VOIP_URL,
                             public_url=options.get("public_url") or "")
    internal = create_internal_app(data, secret)
    # 8101 không khai báo trong "ports" nên chỉ mạng nội bộ của Supervisor gọi được.
    Thread(target=serve, args=(internal,), kwargs={"port": 8101, "threads": 1,
           "max_request_body_size": 2 * MAX_API_BODY}, daemon=True).start()
    Thread(target=serve, args=(admin,), kwargs={"port": 8099, "threads": 2,
           "max_request_body_size": 5 * 1024 * 1024}, daemon=True).start()
    serve(api, port=8100, **API_SERVER)
