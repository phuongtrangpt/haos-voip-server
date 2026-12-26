#!/usr/bin/env python3
"""Tạo cặp chứng chỉ tự ký để kiểm thử TLS. Chạy trong image tổng đài (có cryptography).

Dùng: make_cert.py <thư mục> <số ngày hiệu lực> [tên miền]. Số ngày âm: chứng chỉ đã hết hạn.
In ra dấu SHA-256 của chứng chỉ (DER) để so với chứng chỉ mà cổng 5061 trình bày.
"""

import datetime
import hashlib
import os
from pathlib import Path
import ssl
import sys

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


def main():
    out = Path(sys.argv[1])
    days = int(sys.argv[2])
    name_text = sys.argv[3] if len(sys.argv) > 3 else "voip.example.test"
    now = datetime.datetime.now(datetime.timezone.utc)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name_text)])
    start = now - datetime.timedelta(days=400 if days < 0 else 1)
    certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                   .public_key(key.public_key()).serial_number(x509.random_serial_number())
                   .not_valid_before(start).not_valid_after(now + datetime.timedelta(days=days))
                   .sign(key, hashes.SHA256()))
    cert_pem = certificate.public_bytes(serialization.Encoding.PEM).decode()
    key_pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
    out.mkdir(parents=True, exist_ok=True)
    for filename, content in (("voip-fullchain.pem", cert_pem.encode()), ("voip-privkey.pem", key_pem)):
        fd = os.open(out / filename, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)
        with os.fdopen(fd, "wb") as output:
            output.write(content)
    print(hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert_pem)).hexdigest())


if __name__ == "__main__":
    main()
