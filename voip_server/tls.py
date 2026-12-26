"""Chứng chỉ TLS cho SIP 5061 (chế độ Internet): kiểm tra hạn và đổi chứng chỉ khi không có cuộc gọi.

Nguồn là /ssl (do add-on khác hoặc người dùng thay). Khi cặp chứng chỉ và khóa đổi, tổng đài
chép bản mới vào thư mục riêng dưới CONFDIR rồi đổi đường dẫn trong cấu hình transport: PJSIP chỉ
dựng lại transport khi cấu hình đổi, nên đổi đường dẫn là cách chắc chắn để nạp chứng chỉ mới.
Mô-đun này không import run.py để tránh vòng import; thư viện mã hóa nạp muộn.
"""

import hashlib
import json
import os
from pathlib import Path
import shutil
import time

SOURCE = Path("/ssl")
CERT_NAME = "voip-fullchain.pem"
KEY_NAME = "voip-privkey.pem"
MARKER = "tls-active.json"
WARN_DAYS = 21
DAY = 86400


def read_pair(source=SOURCE):
    """(chứng chỉ, khóa) dạng bytes; OSError nếu thiếu tệp."""
    return (source / CERT_NAME).read_bytes(), (source / KEY_NAME).read_bytes()


def digest(cert, key):
    return hashlib.sha256(cert + b"\0" + key).hexdigest()[:16]


def inspect(cert, key, now=None):
    """Kiểm tra cặp chứng chỉ: {"valid", "days_left", "reason"}. Không ghi nội dung khóa ra đâu."""
    now = time.time() if now is None else now
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization

        leaf = x509.load_pem_x509_certificate(cert)
        private = serialization.load_pem_private_key(key, password=None)
    except Exception:
        return {"valid": False, "days_left": None, "reason": "unreadable"}
    public = (serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    if leaf.public_key().public_bytes(*public) != private.public_key().public_bytes(*public):
        return {"valid": False, "days_left": None, "reason": "mismatch"}
    expires = getattr(leaf, "not_valid_after_utc", None)
    expires = expires.timestamp() if expires is not None else leaf.not_valid_after.timestamp()
    days_left = int((expires - now) // DAY)
    if days_left < 0:
        return {"valid": False, "days_left": days_left, "reason": "expired"}
    return {"valid": True, "days_left": days_left, "reason": ""}


REASONS = {
    "unreadable": "không đọc được chứng chỉ hoặc khóa",
    "mismatch": "khóa không khớp chứng chỉ",
    "expired": "đã hết hạn",
}


def warning(source=SOURCE, now=None):
    """Dòng cảnh báo cho log và web quản trị, hoặc chuỗi rỗng khi chứng chỉ ổn."""
    try:
        cert, key = read_pair(source)
    except OSError:
        return "Chế độ Internet cần /ssl/voip-fullchain.pem và /ssl/voip-privkey.pem."
    result = inspect(cert, key, now)
    if not result["valid"]:
        return f"Chứng chỉ TLS {REASONS.get(result['reason'], 'không dùng được')}; thay bằng chứng chỉ mới trong /ssl."
    if result["days_left"] < WARN_DAYS:
        return f"Chứng chỉ TLS còn {result['days_left']} ngày, hãy gia hạn trước khi hết hạn."
    return ""


def active(confdir):
    """Thông tin chứng chỉ đang nạp: {"dir", "digest"} hoặc None."""
    try:
        value = json.loads((Path(confdir) / MARKER).read_text())
    except (OSError, ValueError):
        return None
    return value if isinstance(value, dict) and isinstance(value.get("dir"), str) else None


def write_private(path, content):
    temporary = path.with_name(path.name + ".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as output:
        output.write(content)
    temporary.replace(path)


def record_startup(confdir, source=SOURCE):
    """Ghi chứng chỉ đang dùng lúc khởi động (đường /ssl) để lần kiểm tra sau biết có đổi không."""
    try:
        cert, key = read_pair(source)
    except OSError:
        return
    write_private(Path(confdir) / MARKER, json.dumps({"dir": str(source), "digest": digest(cert, key)}))


def stage(confdir, cert, key, value):
    """Chép cặp chứng chỉ vào thư mục riêng; trả đường dẫn thư mục."""
    target = Path(confdir) / f"tls-{value}"
    target.mkdir(mode=0o700, exist_ok=True)
    write_private(target / CERT_NAME, cert.decode("ascii"))
    write_private(target / KEY_NAME, key.decode("ascii"))
    return str(target)


def commit(confdir, directory, value):
    write_private(Path(confdir) / MARKER, json.dumps({"dir": directory, "digest": value}))


def remove_stale(confdir, keep):
    for path in Path(confdir).glob("tls-*"):
        if path.is_dir() and str(path) != keep:
            shutil.rmtree(path, ignore_errors=True)
