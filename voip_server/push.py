#!/usr/bin/env python3
"""Asterisk AGI gửi tin đánh thức máy lẻ (cuộc gọi, hủy, gọi nhỡ, chat).

Chọn đường gửi theo hợp đồng docs/cau-noi-push.md mục 1:
1. Có /ssl/voip-firebase.json: gửi thẳng FCM (payload không đổi, không bao giờ gọi cầu nối).
2. Không có khóa và push_relay khác rỗng: gửi gói niêm phong qua cầu nối.
3. Còn lại: không gửi gì, tổng đài gọi SIP thẳng.

Cầu nối chỉ thấy token, kích thước và TTL; nội dung được niêm phong bằng mật khẩu SIP của máy nhận.
Không ghi mật khẩu, token hay gói tin ra log.
"""

import base64
from datetime import timezone
import fcntl
import hashlib
import math
import os
import secrets
import json
import targets
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen


KEY_FILE = Path("/ssl/voip-firebase.json")
DEFAULT_RELAY = "https://push.vietphuong.io.vn"
RELAY_URL = re.compile(r"https://[a-z0-9.-]{1,253}(:[0-9]{1,5})?")
RELAY_TIMEOUT = 4
# Hằng số hợp đồng niêm phong (mục 3): đổi là đổi phía Android và cầu nối.
RELAY_SALT = b"call-gia-dinh/push/v1"
RELAY_AAD = b"call-gia-dinh/push/v1"
TTLS = {"incoming_call": 60, "cancel_call": 60, "busy_missed": 3600, "chat_message": 86400}


class RelayRejected(Exception):
    """Cầu nối trả mã lỗi HTTP; chỉ giữ mã số để ghi log."""

    def __init__(self, code):
        super().__init__(code)
        self.code = code


def relay_url(options):
    """Địa chỉ cầu nối đã kiểm tra, hoặc chuỗi rỗng nếu tắt.

    Thiếu khóa push_relay (bản cài cũ) thì dùng mặc định, giống cách Supervisor điền.
    """
    value = options.get("push_relay", DEFAULT_RELAY)
    if value is None or value == "":
        return ""
    value = value.strip().rstrip("/") if isinstance(value, str) else ""
    if RELAY_URL.fullmatch(value):
        return value
    print("VoIP relay disabled: PUSH_RELAY_INVALID", file=sys.stderr)
    return ""


def choose_route(options):
    """"fcm", "relay" hoặc None (gọi SIP thẳng). Không đọc mạng, nên rất nhanh."""
    if KEY_FILE.exists():
        return "fcm"
    return "relay" if relay_url(options) else None


def event_data(extension, call_id, cancel=False, chat=None, missed=None, caller=None):
    """Dict `data` của tin FCM (cũng là bản rõ khi niêm phong) và TTL (giây)."""
    if chat is not None:
        sender, body = chat
        return {"event": "chat_message", "extension": extension, "id": call_id,
                "sender": sender, "body": body}, TTLS["chat_message"]
    if missed is not None:
        return {"event": "busy_missed", "extension": extension, "id": call_id,
                "sender": missed}, TTLS["busy_missed"]
    data = {
        "event": "cancel_call" if cancel else "incoming_call",
        "extension": extension, "call": call_id,
        # Mạng yếu: tin đến hết hạn đổ chuông (60 giây) thay vì bị bỏ sau 30 giây.
        "deadline": str(int(time.time() * 1000) + 60_000),
    }
    if caller and re.fullmatch(r"[1-9][0-9]{2,5}", caller):
        data["caller"] = caller
    return data, 60


def message(token, extension, call_id, caller=None):
    """Payload FCM cho cuộc gọi đến (giữ tên cũ cho kiểm thử)."""
    data, ttl = event_data(extension, call_id, caller=caller)
    return fcm_payload(token, data, ttl)


def fcm_payload(token, data, ttl):
    return {"message": {"token": token, "data": data,
                        "android": {"priority": "high", "ttl": f"{ttl}s"}}}


def base64url(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def seal(data, password, number, nonce=None):
    """Niêm phong `data` cho máy `number` (docs/cau-noi-push.md mục 3).

    Thư viện mã hóa được nạp muộn, chỉ ở đường cầu nối: đường FCM trực tiếp không phải chờ.
    """
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.kdf.hkdf import HKDF

    if not all(isinstance(value, str) for value in data.values()):
        raise ValueError("Gói tin niêm phong chỉ chứa chuỗi")
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=RELAY_SALT,
               info=number.encode()).derive(password.encode())
    nonce = nonce or secrets.token_bytes(12)
    plaintext = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()
    return base64url(nonce + AESGCM(key).encrypt(nonce, plaintext, RELAY_AAD))


def account_password(options, number):
    for account in options.get("extensions", []):
        if account.get("number") == number and isinstance(account.get("password"), str):
            return account["password"]
    return None


def cached_access(cache_file, identity, margin):
    """(project, token) trong cache nếu còn hạn hơn `margin` giây, ngược lại None."""
    try:
        cached = json.loads(cache_file.read_text())
        if (cached["key"] == identity and cached["expires"] > time.time() + margin
                and re.fullmatch("[a-z][a-z0-9-]{4,29}", cached["project"])
                and cached["token"]):
            return cached["project"], cached["token"]
    except (OSError, ValueError, TypeError, KeyError):
        pass
    return None


def firebase_access(key_file=KEY_FILE,
                    cache_file=Path("/run/voip-server/firebase-token.json"), timings=None,
                    margin=90):
    started = time.monotonic()

    key = key_file.read_bytes()
    identity = hashlib.sha256(key).hexdigest()
    def hit(found):
        if timings is not None:
            timings.update(cache="hit", auth_ms=elapsed_ms(started))
        return found

    # Đọc không khóa (tệp được thay nguyên tử): cuộc gọi không phải chờ tiến trình làm nóng.
    found = cached_access(cache_file, identity, margin)
    if found:
        return hit(found)
    # The Asterisk runtime directory is private. AGI processes share this lock and token.
    lock_fd = os.open(cache_file.with_suffix(".lock"), os.O_CREAT | os.O_RDWR, 0o600)
    with os.fdopen(lock_fd, "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        found = cached_access(cache_file, identity, margin)
        if found:
            return hit(found)

        imports_started = time.monotonic()
        from google.auth.transport.requests import Request as AuthRequest
        from google.oauth2 import service_account

        if timings is not None:
            timings.update(cache="miss", auth_import_ms=elapsed_ms(imports_started))
        credentials = service_account.Credentials.from_service_account_info(
            json.loads(key), scopes=["https://www.googleapis.com/auth/firebase.messaging"]
        )
        project = credentials.project_id
        if not re.fullmatch("[a-z][a-z0-9-]{4,29}", project or ""):
            raise ValueError("Invalid Firebase project")
        auth_request = AuthRequest()
        refresh_started = time.monotonic()
        credentials.refresh(lambda **kwargs: auth_request(**{**kwargs, "timeout": 4}))
        if timings is not None:
            timings["refresh_ms"] = elapsed_ms(refresh_started)
        if credentials.expiry is not None:
            expiry = credentials.expiry
            if expiry.tzinfo is None:
                expiry = expiry.replace(tzinfo=timezone.utc)
            temporary = cache_file.with_suffix(".tmp")
            fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w") as output:
                json.dump({"key": identity, "expires": math.floor(expiry.timestamp()),
                           "project": project, "token": credentials.token}, output)
            temporary.replace(cache_file)
        if timings is not None:
            timings["auth_ms"] = elapsed_ms(started)
        return project, credentials.token


def elapsed_ms(started):
    return int((time.monotonic() - started) * 1000)


def unregistered(error):
    """FCM trả UNREGISTERED: token không còn dùng được."""
    try:
        details = json.loads(error.read(16384))["error"]["details"]
        return any(item.get("errorCode") == "UNREGISTERED" for item in details)
    except Exception:
        return False


def post_fcm(project, access_token, payload, timings):
    request = Request(
        f"https://fcm.googleapis.com/v1/projects/{project}/messages:send",
        data=json.dumps(payload).encode(),
        headers={"Authorization": f"Bearer {access_token}", "Content-Type": "application/json"},
        method="POST",
    )
    http_started = time.monotonic()
    try:
        with urlopen(request, timeout=4) as response:
            if response.status != 200:
                raise RuntimeError("FCM delivery request failed")
    finally:
        if timings is not None:
            timings["http_ms"] = elapsed_ms(http_started)


# Cloudflare trước cầu nối chặn User-Agent mặc định của Python-urllib (lỗi 1010, HTTP 403).
# Đặt một tên cố định để cầu nối nhận ra đây là tổng đài; không chứa thông tin riêng của nhà.
RELAY_USER_AGENT = "CallGiaDinh-VoIP/1"


def post_relay(relay, token, number, password, data, ttl, timings):
    """Gửi gói niêm phong tới cầu nối. Không theo chuyển hướng; 410 là token đã chết."""
    seal_started = time.monotonic()
    box = seal(data, password, number)
    if timings is not None:
        timings["seal_ms"] = elapsed_ms(seal_started)
    request = Request(
        f"{relay}/v1/push",
        data=json.dumps({"token": token, "box": box, "ttl": ttl}).encode(),
        headers={"Content-Type": "application/json", "User-Agent": RELAY_USER_AGENT},
        method="POST",
    )
    opener = targets.plain_opener()
    http_started = time.monotonic()
    try:
        with opener.open(request, timeout=RELAY_TIMEOUT) as response:
            if response.status != 200:
                raise RelayRejected(response.status)
    except HTTPError as error:
        raise RelayRejected(error.code) from None
    finally:
        if timings is not None:
            timings["http_ms"] = elapsed_ms(http_started)


def send(extension, call_id, cancel=False, chat=None, missed=None, caller=None, timings=None,
         token=None, options=None):
    """Gửi một tin đánh thức. Trả đường đã dùng ("fcm"/"relay") hoặc None nếu không có kênh."""
    options = options or targets.load_options()
    route = choose_route(options)
    if route is None:
        return None
    token = token or targets.resolve(extension, options)
    if not token and (cancel or missed is not None):
        return None   # máy không dùng Push thì không có gì để báo
    if not token or not re.fullmatch("[a-f0-9]{32}", call_id):
        raise ValueError("Invalid push target")
    data, ttl = event_data(extension, call_id, cancel=cancel, chat=chat, missed=missed,
                           caller=caller)
    try:
        if route == "fcm":
            project, access_token = firebase_access(timings=timings)
            post_fcm(project, access_token, fcm_payload(token, data, ttl), timings)
        else:
            password = account_password(options, extension)
            if password is None:
                raise ValueError("Invalid push target")
            post_relay(relay_url(options), token, extension, password, data, ttl, timings)
    except (HTTPError, RelayRejected) as error:
        # Cầu nối trả 410 hoặc FCM trả UNREGISTERED: token không còn dùng, báo danh bạ bỏ đi.
        if route == "relay" and isinstance(error, RelayRejected) and error.code == 410:
            targets.invalidate(extension, token, options)
        elif route == "fcm" and unregistered(error):
            targets.invalidate(extension, token, options)
        raise
    return route


def decode_chat_body(answer):
    """Thân tin từ trả lời AGI, hoặc None nếu không đọc được, rỗng hay dài quá 1000 byte.

    Dialplan đổi "~" thành "~0" và ")" thành "~1" trước khi mã hóa base64 (xem chat_routes trong
    run.py), nên 1000 byte dài nhất thành 2000 byte, tức 2668 ký tự base64.
    """
    match = re.fullmatch(r"200 result=1 \(([A-Za-z0-9+/=]{1,2668})\)\s*", answer)
    if not match:
        return None
    escaped = base64.b64decode(match[1], validate=True).decode("utf-8")
    body = re.sub("~([01])", lambda found: "~)"[int(found[1])], escaped)
    return body if body.strip() and len(body.encode()) <= 1000 else None


def set_variable(name, value):
    print(f"SET VARIABLE {name} {value}", flush=True)
    sys.stdin.readline()


def main():
    if sys.argv[1:] == ["--warm"]:
        # services.py gọi định kỳ: làm mới access token trước khi hết hạn để cuộc gọi
        # không phải chờ nạp google-auth và OAuth.
        try:
            firebase_access(margin=900)
        except Exception as error:
            print(f"VoIP token warm-up failed: {type(error).__name__}", file=sys.stderr)
        return
    if len(sys.argv) == 4 and sys.argv[1] == "--missed":
        try:
            send(sys.argv[3], secrets.token_hex(16), missed=sys.argv[2])
        except Exception as error:
            print(f"VoIP missed push failed: {_label(error)}", file=sys.stderr)
        return
    if len(sys.argv) == 4 and sys.argv[1] == "--cancel":
        try:
            send(sys.argv[2], sys.argv[3], cancel=True)
        except Exception as error:
            print(f"VoIP cancel push failed: {_label(error)}", file=sys.stderr)
        return
    for line in sys.stdin:
        if not line.strip():
            break
    if len(sys.argv) == 4 and sys.argv[1] == "missed":
        if all(re.fullmatch(r"[1-9][0-9]{2,5}", number) for number in sys.argv[2:]):
            subprocess.Popen(
                [sys.executable, "/push.py", "--missed", *sys.argv[2:]],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=sys.stderr,
                start_new_session=True,
            )
        return
    if len(sys.argv) == 4 and sys.argv[1] == "cancel":
        subprocess.Popen(
            [sys.executable, "/push.py", "--cancel", *sys.argv[2:]],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=sys.stderr,
            start_new_session=True,
        )
        return
    if len(sys.argv) == 4 and sys.argv[1] == "chat":
        sender, destination = sys.argv[2:]
        if not all(re.fullmatch(r"[1-9][0-9]{2,5}", value) for value in (sender, destination)):
            return
        # GET VARIABLE cắt giá trị ở 1023 ký tự; GET FULL VARIABLE không giới hạn, cùng dạng trả lời.
        print("GET FULL VARIABLE ${VOIP_CHAT_BODY}", flush=True)
        answer = sys.stdin.readline()
        # Mã tin của ứng dụng để lọc trùng; thiếu hoặc sai dạng ("200 result=0") thì tự sinh.
        print("GET VARIABLE VOIP_CHAT_ID", flush=True)
        chat_id = re.fullmatch(r"200 result=1 \(([a-f0-9]{32})\)\s*", sys.stdin.readline())
        try:
            body = decode_chat_body(answer)
            if body is None:
                # Tổng đài đã nhận tin của máy gửi: không để mất âm thầm, nhưng không ghi nội dung.
                print("VoIP chat push failed: BODY_UNREADABLE", file=sys.stderr)
                return
            send(destination, chat_id[1] if chat_id else secrets.token_hex(16),
                 chat=(sender, body))
        except Exception as error:
            print(f"VoIP chat push failed: {_label(error)}", file=sys.stderr)
        return
    started = time.monotonic()
    timings = {}
    try:
        extension, call_id, *caller = sys.argv[1:]
        options = targets.load_options()
        # Chọn kênh trước khi tra token: khi không có kênh nào thì không gọi danh bạ, gọi SIP ngay.
        route = choose_route(options)
        token = targets.resolve(extension, options) if route else None
        # Dialplan chọn luồng theo biến này, đặt trước khi gửi để bỏ máy giữa chừng vẫn có hủy Push.
        set_variable("VOIP_PUSH_TARGET", "1" if token else "0")
        if not token:
            return
        route = send(extension, call_id, caller=caller[0] if caller else None, timings=timings,
                     token=token, options=options)
    except FileNotFoundError:
        result = "KEY_FILE_MISSING"
    except PermissionError:
        result = "KEY_FILE_UNREADABLE"
    except RelayRejected as error:
        result = f"RELAY_HTTP_{error.code}"
    except HTTPError as error:
        result = f"FCM_HTTP_{error.code}"
    except Exception as error:
        result = _label(error)
    else:
        via = " via=relay" if route == "relay" else ""
        result = f"FCM_ACCEPTED {elapsed_ms(started)}ms{via}"
        set_variable("VOIP_PUSH_SENT", "1")
    details = "".join(f" {name}={value}" for name, value in timings.items())
    set_variable("VOIP_PUSH_RESULT", f'"{result}{details}"')


def _label(error):
    """Tên lỗi để ghi log: chỉ tên lớp hoặc mã HTTP của cầu nối, không kèm thông điệp (có thể chứa URL hoặc mã)."""
    if isinstance(error, RelayRejected):
        return f"RELAY_HTTP_{error.code}"
    return type(error).__name__


if __name__ == "__main__":
    main()
