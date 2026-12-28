"""Máy 102 giả qua SIP TLS 5061 cho kiểm thử làm mới DNS (test-container.sh, VOIP_TEST_DNS=1).

Đăng ký 102 bằng mật khẩu SIP thật rồi giữ kết nối TLS. Mọi INVITE tới 102 được ghi lại dòng
"DNS_INVITE c=<IP> rtp=<giao thức media> crypto=<0|1>" và trả 486. Bash đọc các dòng này để biết
tổng đài đang quảng bá IP nào trong SDP. OPTIONS được trả 200 để kết nối không bị coi là chết.

Không dùng sip_lan.py: nó đọc tham số khi nạp mô-đun và chỉ có UDP. Chỉ dùng thư viện chuẩn.
Không in mật khẩu, chỉ in địa chỉ và cờ SRTP.
"""

import hashlib
import os
import re
import secrets
import socket
import ssl
import sys
import time


SERVER_IP, CLIENT_IP = sys.argv[1:3]
NUMBER = "102"
PASSWORD = "test_only_password_102_safe"
SECONDS = float(os.environ.get("VOIP_TEST_DNS_SECONDS") or 300)


def md5(text):
    return hashlib.md5(text.encode(), usedforsecurity=False).hexdigest()


def parse(message):
    """Trả về (dòng đầu, danh sách (tên, giá trị) giữ nguyên chữ hoa, phần thân)."""
    head, _, body = message.partition("\r\n\r\n")
    first, *lines = head.split("\r\n")
    pairs = []
    for line in lines:
        name, _, value = line.partition(":")
        pairs.append((name.strip(), value.strip()))
    return first, pairs, body


def field(pairs, name):
    return next((value for key, value in pairs if key.lower() == name), "")


class Link:
    """Đọc từng gói SIP trên luồng TLS (SIP over TLS không có ranh giới gói)."""

    def __init__(self, tls):
        self.tls = tls
        self.buffer = b""

    def take(self):
        end_of_head = self.buffer.find(b"\r\n\r\n")
        if end_of_head < 0:
            return None
        head = self.buffer[:end_of_head].decode("utf-8", "replace")
        match = re.search(r"(?im)^content-length:\s*(\d+)", head)
        end = end_of_head + 4 + (int(match[1]) if match else 0)
        if len(self.buffer) < end:
            return None
        message = self.buffer[:end].decode("utf-8", "replace")
        self.buffer = self.buffer[end:]
        return message

    def read(self, seconds):
        """Gói SIP kế tiếp, hoặc None nếu hết thời gian chờ."""
        deadline = time.monotonic() + seconds
        while True:
            message = self.take()
            if message is not None:
                return message
            if time.monotonic() > deadline:
                return None
            try:
                chunk = self.tls.recv(8192)
            except socket.timeout:
                continue
            if not chunk:
                raise ConnectionError("Tổng đài đóng kết nối TLS")
            self.buffer += chunk

    def send(self, text):
        self.tls.sendall(text.encode())


def reply(first, pairs, extra=(), to_tag=False):
    lines = [first]
    for name, value in pairs:
        key = name.lower()
        if key in ("via", "from", "call-id", "cseq"):
            lines.append(f"{name}: {value}")
        elif key == "to":
            if to_tag and ";tag=" not in value:
                value += f";tag={secrets.token_hex(4)}"
            lines.append(f"To: {value}")
    lines.extend(extra)
    return "\r\n".join(lines + ["Content-Length: 0", "", ""])


def authorization(challenge, method, uri):
    realm = re.search(r'realm="([^"]+)"', challenge)[1]
    nonce = re.search(r'nonce="([^"]+)"', challenge)[1]
    ha1 = md5(f"{NUMBER}:{realm}:{PASSWORD}")
    ha2 = md5(f"{method}:{uri}")
    head = (f'Digest username="{NUMBER}", realm="{realm}", nonce="{nonce}", uri="{uri}", '
            'algorithm=MD5')
    if re.search(r'qop="?auth', challenge):
        cnonce, nc = secrets.token_hex(8), "00000001"
        response = md5(f"{ha1}:{nonce}:{nc}:{cnonce}:auth:{ha2}")
        return f'{head}, response="{response}", qop=auth, nc={nc}, cnonce="{cnonce}"'
    response = md5(f"{ha1}:{nonce}:{ha2}")
    return f'{head}, response="{response}"'


class Phone:
    def __init__(self, link, port):
        self.link = link
        self.port = port
        self.call_id = secrets.token_hex(8)
        self.tag = secrets.token_hex(4)
        self.registered = False
        self.challenge = ""

    def request(self, method, cseq, uri, extra=()):
        lines = [
            f"{method} {uri} SIP/2.0",
            f"Via: SIP/2.0/TLS {CLIENT_IP}:{self.port};branch=z9hG4bK{secrets.token_hex(6)};rport",
            "Max-Forwards: 70",
            f"From: <sip:{NUMBER}@{SERVER_IP}>;tag={self.tag}",
            f"To: <sip:{NUMBER}@{SERVER_IP}>",
            f"Call-ID: {self.call_id}",
            f"CSeq: {cseq} {method}",
            f"Contact: <sip:{NUMBER}@{CLIENT_IP}:{self.port};transport=tls>",
            "Expires: 3600",
            *extra,
        ]
        self.link.send("\r\n".join(lines + ["Content-Length: 0", "", ""]))

    def handle(self, message):
        """Xử lý một gói tới. Trả về (mã, tiêu đề) nếu là phản hồi, còn lại trả None."""
        first, pairs, body = parse(message)
        if first.startswith("OPTIONS "):
            self.link.send(reply("SIP/2.0 200 OK", pairs))
        elif first.startswith("INVITE "):
            match = re.search(r"(?m)^c=IN IP4 (\S+)", body)
            media = re.search(r"(?m)^m=audio \d+ (\S+)", body)
            print(f"DNS_INVITE c={match[1] if match else '?'} "
                  f"rtp={media[1] if media else '?'} "
                  f"crypto={1 if 'a=crypto:' in body else 0}", flush=True)
            # Chỉ các dòng địa chỉ của SDP (o=, c=, m=); dòng a=crypto chứa khóa SRTP nên không in.
            addresses = [line for line in body.split("\r\n") if line[:2] in ("o=", "c=", "m=")]
            print("DNS_SDP " + " | ".join(addresses), flush=True)
            self.link.send(reply("SIP/2.0 486 Busy Here", pairs, to_tag=True))
        elif first.startswith("SIP/2.0 "):
            if first.startswith("SIP/2.0 401"):
                self.challenge = field(pairs, "www-authenticate")
            return int(first.split()[1]), field(pairs, "cseq")
        return None

    def wait_response(self, cseq_number, seconds=10):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            message = self.link.read(1)
            if message is None:
                continue
            result = self.handle(message)
            if result and result[1].split()[0] == str(cseq_number):
                return result[0]
        raise AssertionError(f"Không có phản hồi cho CSeq {cseq_number}")

    def register(self):
        uri = f"sip:{SERVER_IP}"
        self.request("REGISTER", 1, uri)
        code = self.wait_response(1)
        if code == 401:
            auth = authorization(self.challenge, "REGISTER", uri)
            self.request("REGISTER", 2, uri, [f"Authorization: {auth}"])
            code = self.wait_response(2)
        if code != 200:
            raise AssertionError(f"Đăng ký 102 thất bại, mã {code}")
        self.registered = True
        print(f"DNS_REGISTERED code={code}", flush=True)


def main():
    raw = socket.create_connection((SERVER_IP, 5061), timeout=5)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    tls = context.wrap_socket(raw)
    tls.settimeout(1)
    phone = Phone(Link(tls), tls.getsockname()[1])
    phone.register()
    deadline = time.monotonic() + SECONDS
    while time.monotonic() < deadline:
        message = phone.link.read(1)
        if message is not None:
            phone.handle(message)
    print("DNS_DONE", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (AssertionError, OSError, ConnectionError) as error:
        print(f"DNS_FAILED {type(error).__name__}: {error}", flush=True)
        sys.exit(1)
