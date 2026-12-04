"""Exercise two simulated LAN handsets against the real Asterisk process."""

import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import struct
import sys
import time


SERVER_IP, CLIENT_IP = sys.argv[1:]
SERVER = (SERVER_IP, 5060)
CALLER = "101"
CALLEE = "102"


def token():
    return secrets.token_hex(8)


def udp_socket():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind((CLIENT_IP, 0))
    sock.settimeout(8)
    return sock


def send(sock, peer, first, headers, body=""):
    lines = [first, *headers, f"Content-Length: {len(body.encode())}", "", body]
    sock.sendto("\r\n".join(lines).encode(), peer)


def receive(sock, predicate):
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        data, peer = sock.recvfrom(65535)
        head, _, body = data.decode().partition("\r\n\r\n")
        first, *lines = head.split("\r\n")
        headers = {}
        for line in lines:
            name, _, value = line.partition(":")
            headers.setdefault(name.lower(), []).append(value.strip())
        if predicate(first, headers):
            return first, headers, body, peer
    raise AssertionError("SIP response timeout")


def header(headers, name):
    return headers[name][0]


def digest(challenge, method, uri, user, password):
    realm = re.search(r'realm="([^"]+)"', challenge)[1]
    nonce = re.search(r'nonce="([^"]+)"', challenge)[1]

    def md5(value):
        return hashlib.md5(value.encode(), usedforsecurity=False).hexdigest()

    ha1 = md5(f"{user}:{realm}:{password}")
    ha2 = md5(f"{method}:{uri}")
    fields = [
        f'username="{user}"', f'realm="{realm}"', f'nonce="{nonce}"',
        f'uri="{uri}"', "algorithm=MD5",
    ]
    if 'qop="auth"' in challenge:
        cnonce = token()
        response = md5(f"{ha1}:{nonce}:00000001:{cnonce}:auth:{ha2}")
        fields.extend(["qop=auth", "nc=00000001", f'cnonce="{cnonce}"'])
    else:
        response = md5(f"{ha1}:{nonce}:{ha2}")
    fields.append(f'response="{response}"')
    return "Authorization: Digest " + ", ".join(fields)


class Phone:
    def __init__(self, number):
        self.number = number
        self.signaling = udp_socket()
        self.media = None
        self.contact = f"sip:{number}@{CLIENT_IP}:{self.signaling.getsockname()[1]}"
        self.identity = f"<sip:{number}@{SERVER_IP}>;tag={token()}"
        self.password = f"test_only_password_{number.removesuffix('-windows')}"

    def request(self, method, uri, target, call_id, cseq, extra=(), body="", branch=None):
        port = self.signaling.getsockname()[1]
        branch = branch or token()
        headers = [
            f"Via: SIP/2.0/UDP {CLIENT_IP}:{port};branch=z9hG4bK{branch};rport",
            f"From: {self.identity}", f"To: {target}", f"Call-ID: {call_id}",
            f"CSeq: {cseq} {method}", "Max-Forwards: 70", f"Contact: <{self.contact}>",
            *extra,
        ]
        send(self.signaling, SERVER, f"{method} {uri} SIP/2.0", headers, body)
        return branch

    def response(self, call_id, cseq):
        return receive(self.signaling, lambda first, h: (
            first.startswith("SIP/2.0 ")
            and int(first.split()[1]) >= 200
            and header(h, "call-id") == call_id
            and header(h, "cseq") == cseq
        ))

    def register(self, expiry=120, password=None, expected=200):
        uri = f"sip:{SERVER_IP}"
        target = f"<sip:{self.number}@{SERVER_IP}>"
        call_id = token()
        extra = [f"Expires: {expiry}"]
        self.request("REGISTER", uri, target, call_id, 1, extra)
        status, headers, _, _ = self.response(call_id, "1 REGISTER")
        assert status.startswith("SIP/2.0 401"), status
        auth = digest(header(headers, "www-authenticate"), "REGISTER", uri,
                      self.number, password or self.password)
        self.request("REGISTER", uri, target, call_id, 2, [*extra, auth])
        status, _, _, _ = self.response(call_id, "2 REGISTER")
        assert int(status.split()[1]) == expected, status

    def sdp(self):
        port = self.media.getsockname()[1]
        return "\r\n".join([
            "v=0", f"o=- 1 1 IN IP4 {CLIENT_IP}", "s=LAN test",
            f"c=IN IP4 {CLIENT_IP}", "t=0 0", f"m=audio {port} RTP/AVP 0",
            "a=rtpmap:0 PCMU/8000", "a=sendrecv", "",
        ])


def media_peer(sdp):
    address = re.search(r"c=IN IP4 ([^\s]+)", sdp)[1]
    port = int(re.search(r"m=audio (\d+) RTP/AVP", sdp)[1])
    return address, port


def assert_media(caller, callee, caller_peer, callee_peer):
    payloads = {caller.media: b"\x7f" * 160, callee.media: b"\xf0" * 160}
    for seq in range(1, 16):
        for ssrc, (phone, peer) in enumerate(((caller, caller_peer), (callee, callee_peer)), 1):
            packet = struct.pack("!BBHII", 0x80, 0, seq, seq * 160, ssrc)
            phone.media.sendto(packet + payloads[phone.media], peer)
        time.sleep(0.02)
    for phone, other in ((caller, callee), (callee, caller)):
        packet, _ = phone.media.recvfrom(2048)
        assert packet[12:] == payloads[other.media], "Unexpected RTP payload"


def assert_busy(callee, receipt):
    caller = Phone("103")
    caller.media = udp_socket()
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    call_id = token()
    headers = ["Content-Type: application/sdp"]
    branch = caller.request("INVITE", uri, target, call_id, 1, headers, caller.sdp())
    status, response, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, header(response, "to"), call_id, 1, branch=branch)
    auth = digest(header(response, "www-authenticate"), "INVITE", uri, caller.number, caller.password)
    branch = caller.request("INVITE", uri, target, call_id, 2, [*headers, auth], caller.sdp())
    status, response, _, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 486"), status
    caller.request("ACK", uri, header(response, "to"), call_id, 2, branch=branch)
    deadline = time.monotonic() + 8
    while not receipt.exists() and time.monotonic() < deadline:
        time.sleep(0.05)
    assert json.loads(receipt.read_text()) == [caller.number, callee.number]
    caller.signaling.close()
    caller.media.close()
    print("PASS: ongoing call receives no interruption, third caller gets SIP 486 and missed-call event")


def call(caller, callee, push_file=None, decline=False, cancel_before_answer=False,
         other_device=None, push_winner=True):
    previous_wake = push_file.read_text() if push_file is not None and push_file.exists() else None
    for phone in (caller, callee):
        if phone.media is not None:
            phone.media.close()
        phone.media = udp_socket()
    call_id = token()
    uri = f"sip:{callee.number.removesuffix('-windows')}@{SERVER_IP}"
    target = f"<{uri}>"
    extra = ["Content-Type: application/sdp"]
    branch = caller.request("INVITE", uri, target, call_id, 1, extra, caller.sdp())
    status, headers, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, header(headers, "to"), call_id, 1, branch=branch)
    auth = digest(header(headers, "www-authenticate"), "INVITE", uri,
                  caller.number, caller.password)
    branch = caller.request("INVITE", uri, target, call_id, 2, [*extra, auth], caller.sdp())

    if push_file is not None:
        receive(caller.signaling, lambda first, h: first.startswith("SIP/2.0 180")
                and header(h, "call-id") == call_id)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline and (not push_file.exists() or push_file.read_text() == previous_wake):
            time.sleep(0.05)
        expected_wake_id = push_file.read_text().strip()
        if cancel_before_answer:
            caller.request("CANCEL", uri, target, call_id, 2, branch=branch)
            status, headers, _, _ = caller.response(call_id, "2 INVITE")
            assert status.startswith("SIP/2.0 487"), status
            caller.request("ACK", uri, header(headers, "to"), call_id, 2, branch=branch)
            cancelled = push_file.with_name("cancel")
            deadline = time.monotonic() + 8
            while not cancelled.exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            assert cancelled.read_text().strip() == expected_wake_id
            return
        (callee if push_winner else other_device).register()

    _, incoming, offer, peer = receive(callee.signaling, lambda first, _: first.startswith("INVITE "))
    if push_file is not None and push_winner:
        assert re.fullmatch(r"[a-f0-9]{32}", expected_wake_id)
        assert header(incoming, "x-voip-call") == expected_wake_id
    if other_device is not None:
        _, losing_invite, _, losing_peer = receive(
            other_device.signaling, lambda first, _: first.startswith("INVITE "))
        if push_file is not None and not push_winner:
            assert header(losing_invite, "x-voip-call") == expected_wake_id
        losing_headers = [f"Via: {value}" for value in losing_invite["via"]]
        losing_headers.extend(f"{name}: {header(losing_invite, name)}"
                              for name in ("from", "to", "call-id", "cseq"))
        send(other_device.signaling, losing_peer, "SIP/2.0 180 Ringing", losing_headers)
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')};tag={token()}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    if decline:
        send(callee.signaling, peer, "SIP/2.0 603 Decline", answer_headers[:-1])
        status, headers, _, _ = caller.response(call_id, "2 INVITE")
        assert 400 <= int(status.split()[1]) < 700, status
        caller.request("ACK", uri, header(headers, "to"), call_id, 2, branch=branch)
        receive(callee.signaling, lambda first, _: first.startswith("ACK "))
        return
    send(callee.signaling, peer, "SIP/2.0 200 OK", answer_headers, callee.sdp())
    status, headers, answer, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), status
    contact = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    caller.request("ACK", contact, header(headers, "to"), call_id, 2)
    receive(callee.signaling, lambda first, _: first.startswith("ACK "))
    if other_device is not None:
        _, cancelled_invite, _, _ = receive(other_device.signaling,
                                             lambda first, _: first.startswith("CANCEL "))
        assert header(cancelled_invite, "call-id") == header(losing_invite, "call-id")
        cancelled_headers = [f"Via: {value}" for value in cancelled_invite["via"]]
        cancelled_headers.extend(f"{name}: {header(cancelled_invite, name)}"
                                 for name in ("from", "to", "call-id", "cseq"))
        send(other_device.signaling, losing_peer, "SIP/2.0 200 OK", cancelled_headers)
        send(other_device.signaling, losing_peer, "SIP/2.0 487 Request Terminated", losing_headers)
    if push_file is not None and push_winner:
        assert_busy(callee, push_file.with_name("missed"))
    assert_media(caller, callee, media_peer(answer), media_peer(offer))
    caller.request("BYE", contact, header(headers, "to"), call_id, 3)
    status, _, _, _ = caller.response(call_id, "3 BYE")
    assert status.startswith("SIP/2.0 200"), status
    _, bye, _, endpoint = receive(callee.signaling, lambda first, _: first.startswith("BYE "))
    headers = [f"Via: {value}" for value in bye["via"]]
    names = {"from": "From", "to": "To", "call-id": "Call-ID", "cseq": "CSeq"}
    headers.extend(f"{title}: {header(bye, name)}" for name, title in names.items())
    send(callee.signaling, endpoint, "SIP/2.0 200 OK", headers)
    if push_file is not None:
        # Wait for the current call's hangup handler rather than reuse the line during teardown.
        cancelled = push_file.with_name("cancel")
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline and cancelled.read_text().strip() != expected_wake_id:
            time.sleep(0.05)
        assert cancelled.read_text().strip() == expected_wake_id


def verify_chat(caller, callee, receipt):
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    call_id = token()
    body = "Chào cả nhà! (kiểm thử)"
    headers = ["Content-Type: text/plain"]
    caller.request("MESSAGE", uri, target, call_id, 1, headers, body)
    status, response, _, _ = caller.response(call_id, "1 MESSAGE")
    assert status.startswith("SIP/2.0 401"), status
    auth = digest(header(response, "www-authenticate"), "MESSAGE", uri, caller.number, caller.password)
    caller.request("MESSAGE", uri, target, call_id, 2, [*headers, auth], body)
    status, _, _, _ = caller.response(call_id, "2 MESSAGE")
    assert status.startswith(("SIP/2.0 202", "SIP/2.0 200")), status
    deadline = time.monotonic() + 8
    while not receipt.exists() and time.monotonic() < deadline:
        time.sleep(0.05)
    assert json.loads(receipt.read_text()) == [caller.number, callee.number, body]
    print("PASS: SIP MESSAGE authenticates and routes Unicode text to the correct extensions")


def main():
    caller = Phone(CALLER)
    callee = Phone(CALLEE)
    caller.register(password="incorrect_test_password", expected=401)
    caller.register()
    push_file = os.environ.get("VOIP_TEST_PUSH_FILE")
    if push_file:
        verify_chat(caller, callee, Path(push_file).with_name("chat"))
        call(caller, callee, Path(push_file), cancel_before_answer=True)
        print("PASS: bỏ cuộc gọi khi chưa nghe gửi hủy Push đúng mã")
        call(caller, callee, Path(push_file))
        print("PASS: đợi thiết bị đăng ký sau Push, đối chiếu mã cuộc gọi, RTP hai chiều")
    else:
        callee.register()
        call(caller, callee)
    if os.environ.get("VOIP_TEST_DESKTOP"):
        desktop = Phone(f"{CALLEE}-windows")
        desktop.register()
        wake = Path(push_file) if push_file else None
        if wake:
            callee.register(expiry=0)
        call(caller, desktop, wake, other_device=callee, push_winner=False)
        if wake:
            assert wake.with_name("cancel").read_text().strip() == wake.read_text().strip()
            callee.register(expiry=0)
        call(caller, callee, wake, other_device=desktop)
        call(desktop, caller)
        desktop.register(expiry=0)
        print("PASS: one account on Android and Windows, either can answer, other leg is cancelled")
    call(callee, caller)
    call(callee, caller, decline=True)
    print("PASS: SIP 603 kết thúc cuộc gọi phía máy gọi")
    caller.register(expiry=0)
    callee.register(expiry=0)
    print("PASS: Digest, hai chiều gọi, RTP PCMU hai chiều, hủy đăng ký")


if __name__ == "__main__":
    main()
