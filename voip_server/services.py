#!/usr/bin/env python3
"""Tiến trình phụ do run.py khởi động: API nội bộ 8200, web quản trị 8098, dọn lịch sử cuộc gọi.

Add-on chạy host_network nên cả hai cổng chỉ bind vào địa chỉ mạng Supervisor và còn lọc
địa chỉ nguồn. Không bind được thì ghi log và thử lại; tổng đài không bị ảnh hưởng.
"""

import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
from pathlib import Path
import re
import subprocess
import sys
import threading
import time

import targets

SUPERVISOR_NETWORK = ipaddress.ip_network("172.30.32.0/23")
LOOPBACK = ipaddress.ip_network("127.0.0.0/8")
API_BIND = "172.30.32.1"
API_PORT = 8200
ASTERISK = ["asterisk", "-C", "/run/voip-server/asterisk.conf", "-rx"]


def log(text):
    print(f"VoIP services: {text}", file=sys.stderr, flush=True)


def asterisk_cli(command):
    """Chạy lệnh CLI Asterisk; OSError nếu tổng đài không trả lời."""
    try:
        result = subprocess.run([*ASTERISK, command], capture_output=True, text=True, timeout=3)
    except subprocess.TimeoutExpired:
        raise OSError("Asterisk không trả lời") from None
    if result.returncode != 0 or "Unable to connect" in result.stdout + result.stderr:
        raise OSError("Asterisk không trả lời")
    return result.stdout


def parse_contacts(output):
    """Số máy lẻ có contact đang dùng được (bỏ contact qualify thất bại)."""
    registered = set()
    for line in output.splitlines():
        match = re.match(r"\s*Contact:\s+([1-9][0-9]{2,5})/sips?:\S+\s+\S+\s+(\S+)", line)
        if match and match[2] not in ("Unavail", "Removed"):
            registered.add(match[1])
    return registered


def parse_hints(output):
    """Trạng thái gộp của hint, ví dụ State:InUse hoặc State:InUse&Ringing."""
    states = {}
    for line in output.splitlines():
        match = re.match(r"\s*([1-9][0-9]{2,5})@internal\s*:.*?State:(\S+)", line)
        if match:
            states[match[1]] = match[2]
    return states


def device_state(hint, registered):
    """Một trong idle, inuse, ringing, unavailable.

    Hint gộp PJSIP với Custom nên máy chưa đăng ký vẫn hiện Idle; vì vậy "rảnh hay không
    khả dụng" lấy theo contact. "Ringing" đứng trước: cuộc gọi đang chờ đánh thức vừa có
    kênh máy gọi (InUse) vừa có Custom.
    """
    if "Ringing" in hint:
        return "ringing"
    if "InUse" in hint or "Busy" in hint or "Hold" in hint:
        return "inuse"
    return "idle" if registered else "unavailable"


def registrations(numbers, cli=None):
    cli = cli or asterisk_cli
    registered = parse_contacts(cli("pjsip show contacts"))
    hints = parse_hints(cli("core show hints"))
    return [{"number": number, "registered": number in registered,
             "device_state": device_state(hints.get(number, ""), number in registered)}
            for number in numbers]


def configured_numbers():
    return [account["number"] for account in targets.load_options()["extensions"]]


class Handler(BaseHTTPRequestHandler):
    """Phần chung: lọc địa chỉ nguồn, không ghi nhật ký yêu cầu, hạn thời gian đọc."""

    timeout = 10
    server_version = "voip"
    sys_version = ""

    def log_message(self, *args):
        pass

    def allowed(self):
        address = ipaddress.ip_address(self.client_address[0])
        return any(address in network for network in self.server.allowed)

    def reply(self, status, body=b"", content_type="application/json", headers=()):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        for name, value in headers:
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)


class ApiHandler(Handler):
    def json(self, status, value):
        self.reply(status, json.dumps(value, ensure_ascii=False).encode())

    def error(self, status, code, message):
        self.json(status, {"error": {"code": code, "message": message}})

    def do_GET(self):
        if not self.allowed():
            return self.error(403, "forbidden", "Nguồn truy cập không được phép.")
        supplied = self.headers.get("Authorization", "").encode("latin-1", "replace")
        if not hmac.compare_digest(supplied, f"Bearer {self.server.secret}".encode()):
            return self.error(401, "invalid_token", "Mã không hợp lệ.")
        try:
            if self.path == "/internal/v1/health":
                asterisk_cli("core show uptime")
                return self.json(200, {"version": 1, "asterisk": "up"})
            if self.path == "/internal/v1/registrations":
                return self.json(200, {
                    "version": 1, "generated_at": int(time.time() * 1000),
                    "registrations": registrations(configured_numbers()),
                })
        except (OSError, ValueError, KeyError):
            return self.error(503, "asterisk_unavailable", "Tổng đài chưa sẵn sàng.")
        return self.error(404, "not_found", "Không có đường dẫn này.")


def api_server(address, secret, port=API_PORT):
    server = ThreadingHTTPServer((address, port), ApiHandler)
    server.secret = secret
    server.allowed = (SUPERVISOR_NETWORK, LOOPBACK)
    return server


def api_address(options):
    """Chỉ cho bind vào mạng Supervisor hoặc loopback, không bao giờ vào LAN/WAN."""
    value = options.get("api_bind") or API_BIND
    try:
        address = ipaddress.ip_address(value)
    except ValueError:
        address = None
    if address is None or not (address in SUPERVISOR_NETWORK or address in LOOPBACK):
        log(f"api_bind không hợp lệ, dùng {API_BIND}")
        return API_BIND
    return value


def serve(name, factory):
    """Bind và phục vụ; thất bại thì ghi log một lần rồi thử lại mỗi 30 giây."""
    warned = False
    while True:
        try:
            server = factory()
            break
        except OSError as error:
            if not warned:
                log(f"không mở được {name} ({error.strerror}); tổng đài vẫn chạy, sẽ thử lại")
                warned = True
            time.sleep(30)
    log(f"{name} đang nghe {server.server_address[0]}:{server.server_address[1]}")
    server.serve_forever()


def keep_token_warm(key_file=Path("/ssl/voip-firebase.json"), interval=300):
    """Giữ sẵn access token FCM (push.py --warm); chạy tiến trình riêng để không giữ RAM."""
    while True:
        if key_file.exists():
            try:
                subprocess.run([sys.executable, str(Path(__file__).with_name("push.py")), "--warm"],
                               stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, timeout=30)
            except (OSError, subprocess.TimeoutExpired):
                log("không làm mới được token FCM, sẽ thử lại")
        time.sleep(interval)


def main():
    import admin   # admin dùng lại phần HTTP của mô-đun này, nên nạp muộn để tránh import vòng

    options = targets.load_options()
    secret = targets.internal_secret(options)
    if secret:
        address = api_address(options)
        threading.Thread(target=serve, args=("API nội bộ", lambda: api_server(address, secret)),
                         daemon=True).start()
    threading.Thread(target=serve, args=("web quản trị", admin.web_server), daemon=True).start()
    threading.Thread(target=keep_token_warm, daemon=True).start()
    while True:
        admin.prune_history(targets.load_options().get("cdr_days") or 90)
        time.sleep(3600)


if __name__ == "__main__":
    main()
