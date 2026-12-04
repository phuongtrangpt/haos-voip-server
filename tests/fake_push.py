#!/usr/bin/env python3
"""Signal wake delivery in tests without using a live FCM service."""
import base64
import json
import re
from pathlib import Path
import sys

for line in sys.stdin:
    if not line.strip():
        break
if sys.argv[1] == "chat":
    print("GET VARIABLE VOIP_CHAT_BODY", flush=True)
    body = re.fullmatch(r"200 result=1 \(([^)]+)\)\s*", sys.stdin.readline())
    print("GET VARIABLE VOIP_CHAT_ID", flush=True)
    trace = re.fullmatch(r"200 result=1 \(([a-f0-9]{32})\)\s*", sys.stdin.readline())
    target = Path("/data/chat.tmp")
    target.write_text(json.dumps([*sys.argv[2:], base64.b64decode(body[1]).decode(), trace[1]]))
    target.rename("/data/chat")
    sys.exit(0)
if sys.argv[1] == "missed":
    target = Path("/data/missed.tmp")
    target.write_text(json.dumps(sys.argv[2:]))
    target.rename("/data/missed")
    sys.exit(0)
if sys.argv[1] == "cancel":
    target = Path("/data/cancel.tmp")
    target.write_text(sys.argv[3])
    target.rename("/data/cancel")
    sys.exit(0)
target = Path("/data/wake.tmp")
target.write_text(sys.argv[2])
target.rename("/data/wake")
print("SET VARIABLE VOIP_PUSH_SENT 1", flush=True)
sys.stdin.readline()
