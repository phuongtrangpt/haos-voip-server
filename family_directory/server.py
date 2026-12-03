import hashlib
import hmac
import io
import re
import secrets
import sqlite3
from contextlib import contextmanager
from pathlib import Path
from threading import Thread

from flask import Flask, Response, abort, g, jsonify, redirect, render_template, request
from PIL import Image, ImageOps

NUMBER = re.compile(r"[1-9][0-9]{2,5}")
DIGEST = re.compile(r"[0-9a-f]{64}")
Image.MAX_IMAGE_PIXELS = 20_000_000


def create_apps(data, ingress_ip="172.30.32.2"):
    admin = Flask("directory_admin", template_folder=str(Path(__file__).parent / "templates"))
    api = Flask("directory_api")
    admin.config["MAX_CONTENT_LENGTH"] = 5 * 1024 * 1024
    csrf = secrets.token_urlsafe(32)

    @contextmanager
    def db():
        connection = sqlite3.connect(data / "directory.db")
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA foreign_keys = ON")
        try:
            with connection:
                yield connection
        finally:
            connection.close()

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
        received = request.headers.get("Authorization", "")
        if not re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}", received):
            abort(401)
        with db() as connection:
            account = connection.execute("SELECT number FROM contacts WHERE token = ?",
                                         (received[7:],)).fetchone()
        if not account:
            abort(401)
        if request.path == "/v1/directory" and request.headers.get("X-Family-Extension") != account[0]:
            abort(403)
        g.viewer = account[0]

    @api.after_request
    @admin.after_request
    def no_public_cache(response):
        response.headers["Cache-Control"] = "private, no-store"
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
            rows = connection.execute(
                "SELECT number,name,digest,token FROM contacts ORDER BY name COLLATE NOCASE,number").fetchall()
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
        return Response(row[0], mimetype="image/jpeg")

    @api.get("/v1/directory")
    def directory():
        with db() as connection:
            rows = visible_contacts(connection)
        response = jsonify(account=g.viewer, contacts=[dict(row) for row in rows])
        response.add_etag()
        return response.make_conditional(request)

    return admin, api


def prepare_photo(stream):
    with Image.open(stream) as image:
        if image.width * image.height > Image.MAX_IMAGE_PIXELS:
            raise ValueError("Image too large")
        image = ImageOps.exif_transpose(image).convert("RGB")
        image = ImageOps.fit(image, (512, 512), method=Image.Resampling.LANCZOS)
        output = io.BytesIO()
        image.save(output, format="JPEG", quality=88)
        return output.getvalue()


if __name__ == "__main__":
    from waitress import serve

    admin, api = create_apps(Path("/data"))
    Thread(target=serve, args=(admin,), kwargs={"port": 8099, "threads": 2,
           "max_request_body_size": 5 * 1024 * 1024}, daemon=True).start()
    serve(api, port=8100, threads=2, max_request_body_size=1024)
