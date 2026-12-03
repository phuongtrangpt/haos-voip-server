#!/usr/bin/env bash
set -euo pipefail

input=${1:?Input APK required}
output=${2:?Output APK required}
: "${VOIP_ANDROID_SIGNING_JSON:?Android signing secret required}"
signer=${APKSIGNER:-"${ANDROID_HOME:?Android SDK required}/build-tools/35.0.0/apksigner"}
expected_cert=1b075e8389da7d4f6b3d58da229cbd02a13fa9c842501e7595a24b4a0a5b2ec5

umask 077
signing_dir=$(mktemp -d)
trap 'rm -rf "$signing_dir"' EXIT
python3 - "$signing_dir" <<'PY'
import base64
import json
import os
from pathlib import Path
import sys

directory = Path(sys.argv[1])
try:
    value = json.loads(os.environ["VOIP_ANDROID_SIGNING_JSON"])
    password = value["password"]
    if not isinstance(password, str) or not password or "\n" in password or "\r" in password:
        raise ValueError("Invalid password")
    (directory / "keystore.p12").write_bytes(base64.b64decode(value["keystore_base64"], validate=True))
    (directory / "password").write_text(password + "\n", encoding="utf-8")
except (TypeError, KeyError, ValueError):
    raise SystemExit("Invalid Android signing secret.")
PY
unset VOIP_ANDROID_SIGNING_JSON

"$signer" sign --ks "$signing_dir/keystore.p12" --ks-type PKCS12 \
    --ks-key-alias call-gia-dinh --ks-pass "file:$signing_dir/password" \
    --out "$signing_dir/signed.apk" "$input"

verification=$("$signer" verify --print-certs "$signing_dir/signed.apk")
actual_cert=$(awk -F ': ' '/^Signer #[0-9]+ certificate SHA-256 digest:/ {print $2}' <<< "$verification")
if [[ "$actual_cert" != "$expected_cert" ]]; then
    echo "The APK was signed with an unexpected certificate." >&2
    exit 1
fi

chmod 644 "$signing_dir/signed.apk"
mv "$signing_dir/signed.apk" "$output"
