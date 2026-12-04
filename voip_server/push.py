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
from run import configured_push_tokens
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def message(token, extension, call_id, caller=None):
    payload = {
        "message": {
            "token": token,
            "data": {
                "event": "incoming_call", "extension": extension, "call": call_id,
                "deadline": str(int(time.time() * 1000) + 60_000),
            },
            "android": {"priority": "high", "ttl": "30s"},
        }
    }

    if caller and re.fullmatch(r"[1-9][0-9]{2,5}", caller):
        payload["message"]["data"]["caller"] = caller
    return payload


def firebase_access(key_file=Path("/ssl/voip-firebase.json"),
                    cache_file=Path("/run/voip-server/firebase-token.json"), timings=None):
    started = time.monotonic()

    key = key_file.read_bytes()
    identity = hashlib.sha256(key).hexdigest()
    # The Asterisk runtime directory is private. AGI processes share this lock and token.
    lock_fd = os.open(cache_file.with_suffix(".lock"), os.O_CREAT | os.O_RDWR, 0o600)
    with os.fdopen(lock_fd, "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            cached = json.loads(cache_file.read_text())
            if (cached["key"] == identity and cached["expires"] > time.time() + 90
                    and re.fullmatch("[a-z][a-z0-9-]{4,29}", cached["project"])
                    and cached["token"]):
                if timings is not None:
                    timings.update(cache="hit", auth_ms=elapsed_ms(started))
                return cached["project"], cached["token"]
        except (OSError, ValueError, TypeError, KeyError):
            pass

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


def send(extension, call_id, cancel=False, chat=None, missed=None, caller=None, timings=None):
    options = json.loads(Path("/data/options.json").read_text())
    token = configured_push_tokens(options).get(extension)
    if not token or not re.fullmatch("[a-f0-9]{32}", call_id):
        raise ValueError("Invalid push target")
    project, access_token = firebase_access(timings=timings)
    payload = message(token, extension, call_id, caller)
    if chat is not None:
        sender, body, trace_id = chat
        payload = {"message": {"token": token, "data": {
            "event": "chat_message", "extension": extension, "id": call_id,
            "sender": sender, "body": body,
        }, "android": {"priority": "high", "ttl": "86400s"}}}
        payload["message"]["data"]["trace_id"] = trace_id
    elif missed is not None:
        payload = {"message": {"token": token, "data": {
            "event": "busy_missed", "extension": extension, "id": call_id, "sender": missed,
        }, "android": {"priority": "high", "ttl": "3600s"}}}
    elif cancel:
        payload["message"]["data"]["event"] = "cancel_call"
        payload["message"]["android"]["ttl"] = "30s"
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


def main():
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
        received = time.monotonic()
        sender, destination = sys.argv[2:]
        if not all(re.fullmatch(r"[1-9][0-9]{2,5}", value) for value in (sender, destination)):
            return
        print("GET VARIABLE VOIP_CHAT_BODY", flush=True)
        answer = sys.stdin.readline()
        match = re.fullmatch(r"200 result=1 \(([A-Za-z0-9+/=]{1,2000})\)\s*", answer)
        if not match:
            return
        timing = {}
        trace_id = receipt_id = secrets.token_hex(16)
        result = "invalid_body"
        try:
            body = base64.b64decode(match[1], validate=True).decode("utf-8").strip()
            if body and len(body.encode()) <= 1000:
                print("GET VARIABLE VOIP_CHAT_ID", flush=True)
                answer = sys.stdin.readline()
                header = re.fullmatch(r"200 result=1 \(([a-f0-9]{32})\)\s*", answer)
                if header:
                    trace_id = header[1]
                timing["agi_ms"] = elapsed_ms(received)
                send(destination, receipt_id, chat=(sender, body, trace_id), timings=timing)
                result = "fcm_accepted"
        except Exception as error:
            result = type(error).__name__
        finally:
            print(f"VoIP chat id={trace_id} result={result} elapsed_ms={elapsed_ms(received)} "
                  + " ".join(f"{name}={value}" for name, value in timing.items()), file=sys.stderr)
        return
    started = time.monotonic()
    timings = {}
    try:
        extension, call_id, *caller = sys.argv[1:]
        send(extension, call_id, caller=caller[0] if caller else None, timings=timings)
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
        print("SET VARIABLE VOIP_PUSH_SENT 1", flush=True)
        sys.stdin.readline()
    details = "".join(f" {name}={value}" for name, value in timings.items())
    print(f'SET VARIABLE VOIP_PUSH_RESULT "{result}{details}"', flush=True)
    sys.stdin.readline()


if __name__ == "__main__":
    main()
