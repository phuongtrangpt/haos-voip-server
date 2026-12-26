"""Web quản trị tổng đài qua Home Assistant Ingress (cổng 8098).

Chỉ nhận kết nối từ địa chỉ Ingress, mọi thao tác ghi đều có CSRF. Mật khẩu SIP và Push
token chỉ ghi vào, không bao giờ hiển thị lại.
"""

from html import escape
from http.server import ThreadingHTTPServer
import ipaddress
import re
import json
from pathlib import Path
import secrets
import sqlite3
import threading
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit

import run
import services
import targets
import tls

WEB_BIND = "172.30.32.1"
WEB_PORT = 8098
INGRESS = ipaddress.ip_network("172.30.32.2/32")
HISTORY = Path("/data/master.db")
PAGE_SIZE = 50
CSRF = secrets.token_urlsafe(32)
SAVE_LOCK = threading.Lock()
MESSAGES = {"saved": "Đã lưu và nạp lại tổng đài.", "deleted": "Đã xóa máy lẻ."}
RESULTS = {"ANSWERED": "Đã nghe", "NO ANSWER": "Không trả lời", "BUSY": "Máy bận",
           "FAILED": "Chưa kết nối", "CONGESTION": "Nghẽn"}


def resolve_secrets(raw, running):
    """Thay tham chiếu "!secret x" bằng giá trị đã giải trong cấu hình đang chạy."""
    by_number = {account["number"]: account for account in running.get("extensions", [])}

    def value(item, current):
        return current if isinstance(item, str) and item.startswith("!secret ") else item

    resolved = {key: value(item, running.get(key)) for key, item in raw.items()}
    resolved["extensions"] = [
        {key: value(item, by_number.get(account.get("number"), {}).get(key))
         for key, item in account.items()}
        for account in raw.get("extensions", [])
    ]
    return resolved


def change_extensions(accounts, action, form):
    """Trả danh sách máy lẻ mới. Ô mật khẩu hay token để trống nghĩa là giữ nguyên."""
    accounts = [dict(account) for account in accounts]
    number = form.get("number", "").strip()
    current = next((account for account in accounts if account.get("number") == number), None)
    if action == "delete":
        if current is None:
            raise ValueError("Không tìm thấy máy lẻ.")
        accounts.remove(current)
        return accounts
    if form.get("new") == "1":
        if current is not None:
            raise ValueError("Số máy lẻ đã tồn tại.")
        current = {"number": number, "password": ""}
        accounts.append(current)
    elif current is None:
        raise ValueError("Không tìm thấy máy lẻ.")
    if form.get("password"):
        current["password"] = form["password"]
    if form.get("remove_token") == "1":
        current.pop("push_token", None)
    elif form.get("push_token", "").strip():
        current["push_token"] = form["push_token"].strip()
    return accounts


def save(action, form, confdir=run.CONFDIR):
    """Kiểm tra bằng render(), lưu qua Supervisor, rồi nạp lại mà không ngắt cuộc gọi.

    action "create" chỉ thêm máy mới; trả False (không ghi gì) nếu số đã có.
    """
    with SAVE_LOCK:
        running = targets.load_options()
        raw = run.supervisor_request("/addons/self/info")["options"]
        raw = {key: value for key, value in raw.items()
               if key not in ("push_extension", "push_device_token")}
        if action == "create":
            if any(account.get("number") == form.get("number") for account in raw["extensions"]):
                return False
            action = "save"
        raw["extensions"] = change_extensions(raw["extensions"], action, form)
        # Chỉ áp máy lẻ ngay; mạng, TLS và liên thông cần khởi động lại add-on.
        effective = dict(running, extensions=resolve_secrets(raw, running)["extensions"])
        configuration = run.render(effective)
        run.supervisor_request("/addons/self/options", {"options": raw})
        run.write_configuration(effective, configuration, confdir)
        if action == "delete" or form.get("remove_token") == "1":
            targets.forget(form.get("number", "").strip())
        # Nạp lại PJSIP và dialplan giữ nguyên các kênh đang gọi (transport không đổi).
        services.asterisk_cli("module reload res_pjsip.so")
        services.asterisk_cli("dialplan reload")
        return True


def create_extension(number):
    """Thêm máy lẻ với mật khẩu ngẫu nhiên (API 8200). True nếu vừa tạo, False nếu đã có."""
    return save("create", {"number": number, "new": "1", "password": run.new_password()})


def active_channels():
    """Số kênh đang hoạt động; coi như bận nếu không đọc được (không đổi chứng chỉ khi nghi ngờ)."""
    match = re.search(r"(\d+) active channel", services.asterisk_cli("core show channels count"))
    if match is None:
        raise OSError("không đọc được số kênh")
    return int(match[1])


def apply_certificate(source=tls.SOURCE, confdir=run.CONFDIR):
    """Nạp cặp chứng chỉ mới trên /ssl nếu hợp lệ và không có cuộc gọi.

    Trả "off" (không có chế độ Internet), "missing", "current", "invalid", "busy" hoặc "applied".
    """
    with SAVE_LOCK:
        options = targets.load_options()
        if not options.get("internet_host"):
            return "off"
        try:
            cert, key = tls.read_pair(source)
        except OSError:
            return "missing"
        value = tls.digest(cert, key)
        current = tls.active(confdir)
        if current and current.get("digest") == value:
            return "current"
        if not tls.inspect(cert, key)["valid"]:
            return "invalid"
        if active_channels() > 0:
            return "busy"
        directory = tls.stage(confdir, cert, key, value)
        configuration = run.render(options, tls_dir=directory)
        run.write_configuration(options, configuration, confdir)
        tls.commit(confdir, directory, value)
        # Đổi đường dẫn chứng chỉ làm cấu hình transport đổi, nên PJSIP dựng lại transport TLS.
        services.asterisk_cli("module reload res_pjsip.so")
        tls.remove_stale(confdir, keep=directory)
        return "applied"


def history(page, path=None):
    """Các cuộc gọi mới nhất trước; trả (hàng, còn trang sau)."""
    path = path or HISTORY
    if not path.exists():
        return [], False
    connection = sqlite3.connect(path, timeout=2)
    try:
        rows = connection.execute(
            # Asterisk có thể ghi hai bản ghi cho một cuộc (ví dụ bị từ chối): gộp theo uniqueid.
            "SELECT MIN(calldate), src, dst, MAX(CAST(billsec AS INTEGER)), "
            "CASE WHEN SUM(disposition = 'ANSWERED') > 0 THEN 'ANSWERED' ELSE MIN(disposition) END "
            "FROM cdr GROUP BY uniqueid, dst ORDER BY MIN(rowid) DESC LIMIT ? OFFSET ?",
            (PAGE_SIZE + 1, page * PAGE_SIZE)).fetchall()
    except sqlite3.OperationalError:
        return [], False
    finally:
        connection.close()
    return rows[:PAGE_SIZE], len(rows) > PAGE_SIZE


def prune_history(days, path=None):
    path = path or HISTORY
    if not path.exists():
        return
    try:
        connection = sqlite3.connect(path, timeout=5)
        try:
            with connection:
                # calldate là giờ địa phương "YYYY-MM-DD HH:MM:SS" nên so sánh chuỗi được.
                cutoff = time.localtime(time.time() - int(days) * 86400)
                connection.execute("DELETE FROM cdr WHERE calldate < ?",
                                   (time.strftime("%Y-%m-%d %H:%M:%S", cutoff),))
        finally:
            connection.close()
    except (sqlite3.Error, ValueError):
        services.log("chưa dọn được lịch sử cuộc gọi")


STYLE = """
:root{color-scheme:light dark;--bg:#f4f5fa;--card:#fff;--text:#1b1c22;--muted:#5b5e6b;--line:#e1e3ec;--accent:#3b57c4}
@media(prefers-color-scheme:dark){:root{--bg:#121318;--card:#1d1f27;--text:#e8e9f0;--muted:#a9adbd;--line:#333642;--accent:#a9b8ff}}
body{margin:0;background:var(--bg);color:var(--text);font:16px/1.5 system-ui,sans-serif}
main{max-width:760px;margin:auto;padding:16px}
nav a{display:inline-block;padding:8px 16px;margin-right:8px;border-radius:20px;border:1px solid var(--line)}
a{color:var(--accent);text-decoration:none}
.card{background:var(--card);border:1px solid var(--line);border-radius:20px;padding:16px;margin:12px 0;overflow-x:auto}
table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:10px 8px;border-bottom:1px solid var(--line)}
th{color:var(--muted);font-weight:500}
input[type=text],input[type=password]{display:block;width:100%;box-sizing:border-box;padding:12px;margin:4px 0 14px;border:1px solid var(--line);border-radius:12px;background:var(--bg);color:var(--text);font:inherit}
button{padding:12px 20px;border:0;border-radius:20px;background:var(--accent);color:var(--card);font:inherit;cursor:pointer}
button.danger{background:#b3261e;color:#fff}
.dot{display:inline-block;width:10px;height:10px;border-radius:5px;margin-right:6px;background:#8a8d99}
.online{background:#1e8e3e}.busy{background:#d93025}.note{color:var(--muted);font-size:14px}
"""


def page(title, body, refresh=False):
    meta = '<meta http-equiv="refresh" content="10">' if refresh else ""
    return (f'<!doctype html><html lang="vi"><meta charset="utf-8">{meta}'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<title>{escape(title)}</title><style>{STYLE}</style><main>'
            '<nav><a href="./">Máy lẻ</a><a href="history">Lịch sử cuộc gọi</a></nav>'
            f'<h1>{escape(title)}</h1>{body}</main>')


def status_cell(entry):
    if entry is None:
        return '<span class="dot"></span>Không rõ'
    if entry["device_state"] in ("inuse", "ringing"):
        return '<span class="dot busy"></span>Đang bận'
    if entry["registered"]:
        return '<span class="dot online"></span>Đã đăng ký'
    return '<span class="dot"></span>Chưa đăng ký'


def extensions_page(accounts, states, message="", tls_notice=""):
    rows = "".join(
        f'<tr><td><b>{escape(a["number"])}</b></td><td>{status_cell(states.get(a["number"]))}</td>'
        f'<td>{"Có" if a.get("push_token") else "—"}</td>'
        f'<td><a href="edit?number={escape(a["number"])}">Sửa</a></td></tr>'
        for a in accounts)
    notice = f'<div class="card">{escape(message)}</div>' if message else ""
    notice += f'<div class="card" role="alert">{escape(tls_notice)}</div>' if tls_notice else ""
    return page("Máy lẻ", f'{notice}<div class="card"><table><tr><th>Số</th><th>Trạng thái</th>'
                f'<th>Token dự phòng</th><th></th></tr>{rows}</table></div>'
                '<p><a href="edit">+ Thêm máy lẻ</a></p>'
                '<p class="note">Điện thoại dùng ứng dụng thường chỉ đăng ký khi có cuộc gọi.</p>',
                refresh=True)


def edit_page(account, error=""):
    new = account is None
    number = "" if new else escape(account["number"])
    field = (f'<label>Số máy lẻ (3–6 chữ số)<input type="text" name="number" inputmode="numeric" '
             f'pattern="[1-9][0-9]{{2,5}}" required></label><input type="hidden" name="new" value="1">'
             if new else f'<input type="hidden" name="number" value="{number}">')
    csrf = f'<input type="hidden" name="csrf" value="{CSRF}">'
    remove = ('<label><input type="checkbox" name="remove_token" value="1"> Xóa token dự phòng đang lưu</label><br><br>'
              if not new and account.get("push_token") else "")
    notice = f'<div class="card" role="alert">{escape(error)}</div>' if error else ""
    body = (f'{notice}<form class="card" method="post" action="save">{csrf}{field}'
            f'<label>Mật khẩu SIP{"" if new else " (để trống để giữ nguyên)"}<input type="password" name="password" '
            f'autocomplete="new-password" {"required" if new else ""}></label>'
            '<p class="note">20–96 ký tự chữ, số, - hoặc _. Qua Internet: ít nhất 24 ký tự, có chữ và số.</p>'
            '<label>Token FCM dự phòng (không bắt buộc, để trống để giữ nguyên)'
            f'<input type="password" name="push_token" autocomplete="off"></label>{remove}'
            '<button>Lưu</button></form>')
    if not new:
        body += (f'<form class="card" method="post" action="delete">{csrf}'
                 f'<input type="hidden" name="number" value="{number}">'
                 '<label><input type="checkbox" required> Tôi muốn xóa máy lẻ này</label><br><br>'
                 '<button class="danger">Xóa máy lẻ</button></form>')
    return page("Thêm máy lẻ" if new else f"Máy lẻ {account['number']}", body)


def history_page(number, rows, more):
    lines = "".join(
        f'<tr><td>{escape(str(start))}</td>'
        f'<td>{escape(str(src))}</td><td>{escape(str(dst))}</td>'
        f'<td>{escape(RESULTS.get(result, str(result)))}</td>'
        f'<td>{int(seconds or 0) // 60}:{int(seconds or 0) % 60:02d}</td></tr>'
        for start, src, dst, seconds, result in rows)
    body = ('<div class="card"><table><tr><th>Thời gian</th><th>Từ</th><th>Đến</th><th>Kết quả</th>'
            f'<th>Đàm thoại</th></tr>{lines}</table></div>' if rows else "<p>Chưa có cuộc gọi nào.</p>")
    if number:
        body += f'<a href="history?page={number - 1}">← Mới hơn</a> '
    if more:
        body += f'<a href="history?page={number + 1}">Cũ hơn →</a>'
    return page("Lịch sử cuộc gọi", body)


class AdminHandler(services.Handler):
    def html(self, content, status=200):
        self.reply(status, content.encode(), "text/html; charset=utf-8", (
            ("Content-Security-Policy",
             "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'self'"),
            ("Referrer-Policy", "same-origin"),
        ))

    def do_GET(self):
        if not self.allowed():
            return self.reply(403)
        url = urlsplit(self.path)
        query = {key: values[0] for key, values in parse_qs(url.query).items()}
        accounts = targets.load_options()["extensions"]
        if url.path == "/":
            try:
                states = {item["number"]: item for item in
                          services.registrations([a["number"] for a in accounts])}
            except OSError:
                states = {}
            return self.html(extensions_page(accounts, states, MESSAGES.get(query.get("msg"), ""),
                                             tls.warning() if targets.load_options().get("internet_host") else ""))
        if url.path == "/edit":
            number = query.get("number")
            account = next((a for a in accounts if a["number"] == number), None)
            if number and account is None:
                return self.reply(404)
            return self.html(edit_page(account))
        if url.path == "/history":
            number = query.get("page", "0")
            number = int(number) if number.isdigit() and len(number) < 6 else 0
            return self.html(history_page(number, *history(number)))
        return self.reply(404)

    def do_POST(self):
        if not self.allowed():
            return self.reply(403)
        action = urlsplit(self.path).path.lstrip("/")
        length = self.headers.get("Content-Length", "")
        if action not in ("save", "delete") or not length.isdigit():
            return self.reply(404)
        if int(length) > 16384:
            return self.reply(413)
        body = self.rfile.read(int(length)).decode("utf-8", "replace")
        form = {key: values[0] for key, values in parse_qs(body).items()}
        if not secrets.compare_digest(form.get("csrf", "").encode(), CSRF.encode()):
            return self.reply(403)
        try:
            save(action, form)
        except ValueError as error:
            # Thông báo của render()/change_extensions() không chứa giá trị người dùng nhập.
            return self.failure(form, str(error), 400)
        except HTTPError as error:
            return self.failure(form, f"Supervisor từ chối cấu hình (mã {error.code}).", 502)
        except (OSError, KeyError, TypeError):
            return self.failure(form, "Không lưu hoặc nạp lại được. Xem nhật ký add-on.", 502)
        self.reply(303, headers=(("Location", f"./?msg={'deleted' if action == 'delete' else 'saved'}"),))

    def failure(self, form, message, status):
        accounts = targets.load_options()["extensions"]
        account = None if form.get("new") == "1" else next(
            (a for a in accounts if a["number"] == form.get("number")), None)
        self.html(edit_page(account, message), status)


def web_server(address=WEB_BIND, port=WEB_PORT, allowed=(INGRESS,)):
    server = ThreadingHTTPServer((address, port), AdminHandler)
    server.allowed = allowed
    return server
