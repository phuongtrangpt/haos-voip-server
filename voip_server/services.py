#!/usr/bin/env python3
"""Tiến trình phụ do run.py khởi động: API nội bộ 8200, web quản trị 8098, dọn lịch sử cuộc gọi.

Add-on chạy host_network nên cả hai cổng chỉ bind vào địa chỉ mạng Supervisor và còn lọc
địa chỉ nguồn. Không bind được thì ghi log và thử lại; tổng đài không bị ảnh hưởng.
"""

import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request

import targets
import tls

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

    def authorized(self):
        supplied = self.headers.get("Authorization", "").encode("latin-1", "replace")
        return hmac.compare_digest(supplied, f"Bearer {self.server.secret}".encode())

    def do_GET(self):
        if not self.allowed():
            return self.error(403, "forbidden", "Nguồn truy cập không được phép.")
        if not self.authorized():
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
            match = re.fullmatch(r"/internal/v1/provisioning/([1-9][0-9]{2,5})", self.path)
            if match:
                return self.provisioning(match[1])
        except (OSError, ValueError, KeyError):
            return self.error(503, "asterisk_unavailable", "Tổng đài chưa sẵn sàng.")
        return self.error(404, "not_found", "Không có đường dẫn này.")

    def provisioning(self, number):
        """Thông tin để máy lẻ tự thiết lập (mật khẩu chỉ trả qua kênh nội bộ đã xác thực)."""
        options = targets.load_options()
        account = next((item for item in options.get("extensions", [])
                        if item.get("number") == number), None)
        if account is None or not isinstance(account.get("password"), str):
            return self.error(404, "not_found", "Không có máy lẻ này.")
        public = options.get("internet_host") or ""
        return self.json(200, {
            "version": 1, "number": number, "password": account["password"],
            "host": public or options.get("lan_ip", ""), "tls": bool(public),
            "lan_ip": options.get("lan_ip", ""),
        })

    def do_POST(self):
        if not self.allowed():
            return self.error(403, "forbidden", "Nguồn truy cập không được phép.")
        if not self.authorized():
            return self.error(401, "invalid_token", "Mã không hợp lệ.")
        if self.path != "/internal/v1/extensions":
            return self.error(404, "not_found", "Không có đường dẫn này.")
        length = self.headers.get("Content-Length", "")
        if not length.isdigit() or int(length) > 256:
            return self.error(400, "invalid_request", "Yêu cầu không hợp lệ.")
        try:
            value = json.loads(self.rfile.read(int(length)))
        except ValueError:
            value = None
        number = value.get("number") if isinstance(value, dict) else None
        if not isinstance(number, str) or not re.fullmatch(r"[1-9][0-9]{2,5}", number):
            return self.error(400, "invalid_number", "Số máy lẻ không hợp lệ.")
        import admin   # nạp muộn: admin import services
        try:
            created = admin.create_extension(number)
        except ValueError as error:
            return self.error(400, "invalid_extension", str(error))
        except (OSError, KeyError, TypeError, HTTPError):
            return self.error(503, "save_failed", "Không lưu được máy lẻ. Xem nhật ký add-on.")
        self.json(201 if created else 200, {"version": 1, "number": number, "created": created})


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


def pair_once(base, secret, timeout=5):
    """POST /internal/v1/pair tới danh bạ. Trả mã HTTP, hoặc None khi không kết nối được."""
    request = Request(f"{base}/internal/v1/pair", data=json.dumps({"secret": secret}).encode(),
                      headers={"Content-Type": "application/json"}, method="POST")
    try:
        with targets.plain_opener().open(request, timeout=timeout) as response:
            return response.status
    except HTTPError as error:
        return error.code
    except (OSError, ValueError):
        return None


def pairing_loop():
    """Ghép đôi với danh bạ: thử lại mỗi 30 giây đến khi được; sau đó kiểm lại mỗi giờ (idempotent)."""
    last = None
    while True:
        delay = 30
        try:
            options = targets.load_options()
            base = targets.directory_endpoint(options)
            secret = targets.internal_secret(options)
            if base and secret:
                status = pair_once(base, secret)
                if status == 204:
                    delay = 3600
                    if last != "paired":
                        log("đã ghép với danh bạ gia đình")
                        last = "paired"
                elif status == 409:
                    delay = 3600
                    if last != "conflict":
                        log("danh bạ đã ghép với mã khác; bỏ ghép trên trang danh bạ rồi khởi động lại")
                        last = "conflict"
                elif last != "failed":
                    log("chưa ghép được với danh bạ, sẽ thử lại")
                    last = "failed"
        except Exception as error:
            log(f"lỗi khi ghép đôi với danh bạ ({type(error).__name__})")
        time.sleep(delay)


def tls_loop(interval=3600):
    """Kiểm tra chứng chỉ TLS định kỳ: đổi khi có bản mới hợp lệ, cảnh báo khi sắp hết hạn."""
    import admin   # nạp muộn: admin import services

    warned_on = None
    while True:
        delay = interval
        try:
            result = admin.apply_certificate()
            if result == "busy":
                delay = 60   # đang có cuộc gọi: thử lại sau, không cắt cuộc gọi
            elif result == "applied":
                log("đã nạp chứng chỉ TLS mới, không cần khởi động lại")
            notice = tls.warning() if targets.load_options().get("internet_host") else ""
            today = time.strftime("%Y-%m-%d")
            if notice and warned_on != today:
                log(notice)
                warned_on = today
        except Exception as error:
            log(f"không kiểm tra được chứng chỉ TLS ({type(error).__name__})")
        time.sleep(delay)


DNSMGR_NUDGE_SECONDS = 60


def dnsmgr_nudge_seconds(options, environ=None):
    """Chu kỳ gọi "dnsmgr refresh": 0 ở chế độ LAN (không có tên miền), 60 giây ở chế độ Internet.

    VOIP_DNSMGR_NUDGE_SECONDS chỉ dùng trong kiểm thử để rút ngắn hoặc tắt nhịp này; không phải tùy chọn add-on.
    """
    environ = os.environ if environ is None else environ
    if not options.get("internet_host"):
        return 0
    value = environ.get("VOIP_DNSMGR_NUDGE_SECONDS", "")
    return int(value) if value.isdigit() else DNSMGR_NUDGE_SECONDS


def dnsmgr_loop(interval, cli=None, sleep=time.sleep, rounds=None):
    """Gọi "dnsmgr refresh" đều đặn để tên miền được phân giải lại.

    Asterisk được đặt refreshinterval=0 (run.py), nên luồng nền của dnsmgr chỉ chạy một lần lúc khởi động;
    nhịp này là nguồn làm mới duy nhất. Lệnh CLI giữ refresh_lock: nếu gọi khi lần nền còn chạy (DNS chết
    làm nó lâu) thì Asterisk in cảnh báo "already in progress" và luồng nền có thể quay liên tục. Vì vậy
    vòng lặp đợi tổng đài trả lời, rồi đợi thêm một chu kỳ trước lần gọi đầu.
    Lỗi (tổng đài chưa sẵn sàng, lệnh quá hạn) chỉ được ghi một lần khi bắt đầu và một lần khi hồi phục,
    để không làm đầy log. Vòng lặp không bao giờ dừng vì lỗi.
    """
    cli = cli or asterisk_cli
    while True:
        try:
            cli("core show uptime")
            break
        except Exception:
            sleep(5)
    sleep(interval)
    failing = False
    done = 0
    while rounds is None or done < rounds:
        done += 1
        try:
            cli("dnsmgr refresh")
            if failing:
                log("làm mới tên miền đã hoạt động lại")
                failing = False
        except Exception as error:
            if not failing:
                log(f"không làm mới được tên miền, sẽ thử lại ({type(error).__name__})")
                failing = True
        sleep(interval)


def main():
    import admin   # admin dùng lại phần HTTP của mô-đun này, nên nạp muộn để tránh import vòng

    options = targets.load_options()
    nudge = dnsmgr_nudge_seconds(options)
    if nudge:
        threading.Thread(target=dnsmgr_loop, args=(nudge,), daemon=True).start()
    secret = targets.internal_secret(options)
    if secret:
        address = api_address(options)
        threading.Thread(target=serve, args=("API nội bộ", lambda: api_server(address, secret)),
                         daemon=True).start()
    threading.Thread(target=serve, args=("web quản trị", admin.web_server), daemon=True).start()
    threading.Thread(target=keep_token_warm, daemon=True).start()
    threading.Thread(target=pairing_loop, daemon=True).start()
    threading.Thread(target=tls_loop, daemon=True).start()
    while True:
        admin.prune_history(targets.load_options().get("cdr_days") or 90)
        time.sleep(3600)


if __name__ == "__main__":
    main()
