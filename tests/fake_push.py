#!/usr/bin/env python3
"""Thay /push.py khi kiểm thử: chọn token bằng logic thật, không gọi FCM."""
import base64
import json
import re
from pathlib import Path
import sys

import targets


def set_variable(name, value):
    print(f"SET VARIABLE {name} {value}", flush=True)
    sys.stdin.readline()


def record(name, text):
    temporary = Path(f"/data/{name}.tmp")
    temporary.write_text(text)
    temporary.rename(f"/data/{name}")


for line in sys.stdin:
    if not line.strip():
        break
if sys.argv[1] == "chat":
    print("GET FULL VARIABLE ${VOIP_CHAT_BODY}", flush=True)
    body = re.fullmatch(r"200 result=1 \(([^)]+)\)\s*", sys.stdin.readline())
    # Đổi ngược như decode_chat_body trong push.py: "~0" là "~", "~1" là ")".
    text = re.sub("~([01])", lambda found: "~)"[int(found[1])], base64.b64decode(body[1]).decode())
    # Ghi nguyên giá trị (không kiểm dạng) để kiểm thử thấy được nội dung lạ lọt qua dialplan.
    print("GET VARIABLE VOIP_CHAT_ID", flush=True)
    chat_id = re.fullmatch(r"200 result=1 \((.*)\)\s*", sys.stdin.readline())
    record("chat", json.dumps([*sys.argv[2:], text,
                               chat_id[1] if chat_id else ""]))
    sys.exit(0)
if sys.argv[1] == "missed":
    record("missed", json.dumps(sys.argv[2:]))
    sys.exit(0)
if sys.argv[1] == "cancel":
    record("cancel", sys.argv[3])
    sys.exit(0)
token = targets.resolve(sys.argv[1], targets.load_options())
set_variable("VOIP_PUSH_TARGET", "1" if token else "0")
if token:
    record("wake-token", token)
    record("wake", sys.argv[2])
    set_variable("VOIP_PUSH_SENT", "1")
