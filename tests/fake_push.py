#!/usr/bin/env python3
"""Signal wake delivery in tests without using a live FCM service."""
from pathlib import Path
import sys

for line in sys.stdin:
    if not line.strip():
        break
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
