#!/usr/bin/env python3
"""Asterisk AGI sends an expiring wake message to the configured Android handset."""

import json
from run import configured_push_tokens
from pathlib import Path
import re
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
            "android": {"priority": "high", "ttl": "60s",
                        "notification": {"channel_id": "incoming_calls_ringtone", "tag": call_id}},
        }
    }


def send(extension, call_id):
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
    request = Request(
        f"https://fcm.googleapis.com/v1/projects/{project}/messages:send",
        data=json.dumps(message(token, extension, call_id)).encode(),
        headers={"Authorization": f"Bearer {credentials.token}", "Content-Type": "application/json"},
        method="POST",
    )
    with urlopen(request, timeout=4) as response:
        if response.status != 200:
            raise RuntimeError("FCM delivery request failed")


def main():
    for line in sys.stdin:
        if not line.strip():
            break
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
        result = "FCM_ACCEPTED"
        print("SET VARIABLE VOIP_PUSH_SENT 1", flush=True)
        sys.stdin.readline()
    print(f"SET VARIABLE VOIP_PUSH_RESULT {result}", flush=True)
    sys.stdin.readline()


if __name__ == "__main__":
    main()
