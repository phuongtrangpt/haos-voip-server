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
        try:
            with connection:
                yield connection
        finally:
            connection.close()

    with db() as connection:
        connection.execute("""CREATE TABLE IF NOT EXISTS contacts (
            number TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT NOT NULL, avatar BLOB,
            team TEXT NOT NULL, token TEXT NOT NULL UNIQUE, restricted INTEGER NOT NULL DEFAULT 0
        )""")
        connection.execute("""CREATE TABLE IF NOT EXISTS permissions (
            viewer TEXT NOT NULL, visible TEXT NOT NULL, PRIMARY KEY (viewer, visible)
        )""")

    def visible_contacts(connection):
        return connection.execute("""
            SELECT member.number, member.name, member.digest AS avatar
            FROM contacts AS viewer JOIN contacts AS member ON member.team = viewer.team
            WHERE viewer.number = ? AND member.number != viewer.number
              AND (viewer.restricted = 0 OR EXISTS (
                SELECT 1 FROM permissions AS p
                WHERE p.viewer = viewer.number AND p.visible = member.number))
            ORDER BY member.number
        """, (g.viewer,)).fetchall()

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
                action = request.form.get("action")
                number = request.form.get("number", "").strip()
                if not NUMBER.fullmatch(number):
                    abort(400, "Số máy lẻ phải có từ 3 đến 6 chữ số.")
                existing = connection.execute("SELECT * FROM contacts WHERE number=?", (number,)).fetchone()
                if action == "rotate":
                    connection.execute("UPDATE contacts SET token=? WHERE number=?",
                                       (secrets.token_urlsafe(32), number))
                    return redirect("./", code=303)
                if action == "delete":
                    connection.execute("DELETE FROM permissions WHERE viewer=? OR visible=?", (number, number))
                    connection.execute("DELETE FROM contacts WHERE number=?", (number,))
                    return redirect("./", code=303)
                if action == "permissions" and existing:
                    allowed = set(request.form.getlist("visible"))
                    candidates = {row["number"] for row in connection.execute(
                        "SELECT number FROM contacts WHERE team=? AND number!=?", (existing["team"], number))}
                    if not allowed <= candidates:
                        abort(400, "Danh bạ phải thuộc cùng nhóm.")
                    connection.execute("DELETE FROM permissions WHERE viewer=?", (number,))
                    connection.executemany("INSERT INTO permissions VALUES (?,?)",
                                           [(number, member) for member in allowed])
                    connection.execute("UPDATE contacts SET restricted=? WHERE number=?",
                                       (int(request.form.get("restricted") == "yes"), number))
                    return redirect("./", code=303)

                name = request.form.get("name", "").strip()
                team = request.form.get("team", "").strip()
                if action != "save" or not 1 <= len(name) <= 100 or not 1 <= len(team) <= 60:
                    abort(400, "Kiểm tra lại tên hiển thị và tên nhóm.")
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
                if existing and existing["team"] != team:
                    connection.execute("DELETE FROM permissions WHERE viewer=? OR visible=?", (number, number))
                    connection.execute("UPDATE contacts SET restricted=1 WHERE number=?", (number,))
                connection.execute("""
                    INSERT INTO contacts (number,name,digest,avatar,team,token,restricted)
                    VALUES (?,?,?,?,?,?,1) ON CONFLICT(number) DO UPDATE SET
                    name=excluded.name,digest=excluded.digest,avatar=excluded.avatar,team=excluded.team
                """, (number, name, digest, photo, team, secrets.token_urlsafe(32)))
                return redirect("./", code=303)
            rows = connection.execute(
                "SELECT number,name,digest,team,token,restricted FROM contacts ORDER BY team,number").fetchall()
            grants = {}
            for permission in connection.execute("SELECT viewer,visible FROM permissions"):
                grants.setdefault(permission["viewer"], set()).add(permission["visible"])
        return render_template("index.html", contacts=rows, grants=grants, csrf=csrf)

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
