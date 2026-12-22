#!/usr/bin/env python3
"""Asterisk AGI sends an expiring wake message to the configured Android handset."""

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


def message(token, extension, call_id, caller=None):
    payload = {
        "message": {
            "token": token,
            "data": {
                "event": "incoming_call", "extension": extension, "call": call_id,
                "deadline": str(int(time.time() * 1000) + 60_000),
            },
            # Mạng yếu: FCM giữ tin đến hết hạn đổ chuông (60 giây) thay vì bỏ sau 30 giây.
            "android": {"priority": "high", "ttl": "60s"},
        }
    }

    if caller and re.fullmatch(r"[1-9][0-9]{2,5}", caller):
        payload["message"]["data"]["caller"] = caller
    return payload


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


def send(extension, call_id, cancel=False, chat=None, missed=None, caller=None, timings=None,
         token=None, options=None):
    options = options or targets.load_options()
    token = token or targets.resolve(extension, options)
    if not token and (cancel or missed is not None):
        return   # máy không dùng Push thì không có gì để báo
    if not token or not re.fullmatch("[a-f0-9]{32}", call_id):
        raise ValueError("Invalid push target")
    project, access_token = firebase_access(timings=timings)
    payload = message(token, extension, call_id, caller)
    if chat is not None:
        sender, body = chat
        payload = {"message": {"token": token, "data": {
            "event": "chat_message", "extension": extension, "id": call_id,
            "sender": sender, "body": body,
        }, "android": {"priority": "high", "ttl": "86400s"}}}
    elif missed is not None:
        payload = {"message": {"token": token, "data": {
            "event": "busy_missed", "extension": extension, "id": call_id, "sender": missed,
        }, "android": {"priority": "high", "ttl": "3600s"}}}
    elif cancel:
        payload["message"]["data"]["event"] = "cancel_call"
        # Không ngắn hơn TTL cuộc gọi đến, nếu không máy nhận được cuộc gọi mà mất lệnh hủy.
        payload["message"]["android"]["ttl"] = "60s"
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
    except HTTPError as error:
        if unregistered(error):
            targets.invalidate(extension, token, options)
        raise
    finally:
        if timings is not None:
            timings["http_ms"] = elapsed_ms(http_started)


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
            print(f"VoIP missed push failed: {type(error).__name__}", file=sys.stderr)
        return
    if len(sys.argv) == 4 and sys.argv[1] == "--cancel":
        try:
            send(sys.argv[2], sys.argv[3], cancel=True)
        except Exception as error:
            print(f"VoIP cancel push failed: {type(error).__name__}", file=sys.stderr)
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
        print("GET VARIABLE VOIP_CHAT_BODY", flush=True)
        answer = sys.stdin.readline()
        match = re.fullmatch(r"200 result=1 \(([A-Za-z0-9+/=]{1,2000})\)\s*", answer)
        if match:
            try:
                body = base64.b64decode(match[1], validate=True).decode("utf-8").strip()
                if body and len(body.encode()) <= 1000:
                    send(destination, secrets.token_hex(16), chat=(sender, body))
            except Exception as error:
                print(f"VoIP chat push failed: {type(error).__name__}", file=sys.stderr)
        return
    started = time.monotonic()
    timings = {}
    try:
        extension, call_id, *caller = sys.argv[1:]
        options = targets.load_options()
        token = targets.resolve(extension, options)
        if token and not KEY_FILE.exists():
            # Chưa cấu hình FCM: không thể đánh thức, gọi SIP trực tiếp như máy không có token.
            print("VoIP push disabled: KEY_FILE_MISSING", file=sys.stderr)
            token = None
        # Dialplan chọn luồng theo biến này, đặt trước khi gửi để bỏ máy giữa chừng vẫn có hủy Push.
        set_variable("VOIP_PUSH_TARGET", "1" if token else "0")
        if not token:
            return
        send(extension, call_id, caller=caller[0] if caller else None, timings=timings,
             token=token, options=options)
    except FileNotFoundError:
        result = "KEY_FILE_MISSING"
    except PermissionError:
        result = "KEY_FILE_UNREADABLE"
    except HTTPError as error:
        result = f"FCM_HTTP_{error.code}"
    except Exception as error:
        result = type(error).__name__
    else:
        result = f"FCM_ACCEPTED {elapsed_ms(started)}ms"
        set_variable("VOIP_PUSH_SENT", "1")
    details = "".join(f" {name}={value}" for name, value in timings.items())
    set_variable("VOIP_PUSH_RESULT", f'"{result}{details}"')


if __name__ == "__main__":
    main()
