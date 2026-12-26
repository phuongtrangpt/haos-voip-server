#!/usr/bin/env python3
"""In dấu SHA-256 của chứng chỉ mà một cổng TLS trình bày: tls_probe.py <máy> <cổng>."""

import hashlib
import ssl
import sys

pem = ssl.get_server_certificate((sys.argv[1], int(sys.argv[2])))
print(hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest())
