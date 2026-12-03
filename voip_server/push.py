#!/usr/bin/env python3
"""Asterisk AGI sends an expiring wake message to the configured Android handset."""

import base64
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


def message(token, extension, call_id):
    return {
        "message": {
            "token": token,
            "notification": {"title": "Cuộc gọi VoIP đến", "body": "Chạm để nghe cuộc gọi."},
            "data": {
                "event": "incoming_call", "extension": extension, "call": call_id,
                "deadline": str(int(time.time() * 1000) + 60_000),
            },
            "android": {"priority": "high", "ttl": "12s",
                        "notification": {"channel_id": "incoming_calls_ringtone", "tag": call_id}},
        }
    }


def send(extension, call_id, cancel=False, chat=None, missed=None):
    from google.auth.transport.requests import Request as AuthRequest
    from google.oauth2 import service_account

    options = json.loads(Path("/data/options.json").read_text())
    token = configured_push_tokens(options).get(extension)
    if not token or not re.fullmatch("[a-f0-9]{32}", call_id):
        raise ValueError("Invalid push target")
    credentials = service_account.Credentials.from_service_account_file(
        "/ssl/voip-firebase.json", scopes=["https://www.googleapis.com/auth/firebase.messaging"]
    )
    project = credentials.project_id
    if not re.fullmatch("[a-z][a-z0-9-]{4,29}", project or ""):
        raise ValueError("Invalid Firebase project")
    auth_request = AuthRequest()
    credentials.refresh(lambda **kwargs: auth_request(**{**kwargs, "timeout": 4}))
    payload = message(token, extension, call_id)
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
        payload["message"].pop("notification")
        payload["message"]["data"]["event"] = "cancel_call"
        payload["message"]["android"].pop("notification")
        payload["message"]["android"]["ttl"] = "30s"
    request = Request(
        f"https://fcm.googleapis.com/v1/projects/{project}/messages:send",
        data=json.dumps(payload).encode(),
        headers={"Authorization": f"Bearer {credentials.token}", "Content-Type": "application/json"},
        method="POST",
    )
    with urlopen(request, timeout=4) as response:
        if response.status != 200:
            raise RuntimeError("FCM delivery request failed")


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
    try:
        extension, call_id = sys.argv[1:]
        send(extension, call_id)
    except FileNotFoundError:
        result = "KEY_FILE_MISSING"
    except PermissionError:
        result = "KEY_FILE_UNREADABLE"
    except HTTPError as error:
        result = f"FCM_HTTP_{error.code}"
    except Exception as error:
        result = type(error).__name__
    else:
        result = f"FCM_ACCEPTED {int((time.monotonic() - started) * 1000)}ms"
        print("SET VARIABLE VOIP_PUSH_SENT 1", flush=True)
        sys.stdin.readline()
    print(f'SET VARIABLE VOIP_PUSH_RESULT "{result}"', flush=True)
    sys.stdin.readline()


if __name__ == "__main__":
    main()
