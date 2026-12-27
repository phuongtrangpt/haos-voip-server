"""Exercise two simulated LAN handsets against the real Asterisk process."""

import hashlib
import itertools
import json
import os
from pathlib import Path
import queue
import re
import secrets
import socket
import struct
import sys
import threading
import time

import hassio_check
from fake_services import TOKENS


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


def receive(phone, predicate, timeout=8):
    """Lấy gói SIP từ hộp thư của máy giả; OPTIONS đã do luồng nền của máy trả lời."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            data, peer = phone.inbox.get(timeout=max(deadline - time.monotonic(), 0.01))
        except queue.Empty:
            break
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
        self.inbox = queue.Queue()
        self.media = None
        self.video = None
        self.contact = f"sip:{number}@{CLIENT_IP}:{self.signaling.getsockname()[1]}"
        self.identity = f"<sip:{number}@{SERVER_IP}>;tag={token()}"
        self.password = f"test_only_password_{number}"
        # Luồng nền: điện thoại thật luôn trả lời OPTIONS. Nếu luồng chính ngủ hoặc đang
        # truyền RTP quá 3 giây, tổng đài đánh dấu contact Unavail và chỉ qualify lại sau
        # 60 giây (qualify_frequency), vượt quá thời gian chờ của kiểm thử.
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self):
        """Trả lời OPTIONS ngay; các gói SIP khác đưa vào hộp thư cho receive()."""
        while True:
            try:
                data, peer = self.signaling.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                return  # socket đã đóng
            if data.startswith(b"OPTIONS "):
                try:
                    hassio_check.reply_options(self.signaling, peer, data)
                except OSError:
                    return
            else:
                self.inbox.put((data, peer))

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
        return receive(self, lambda first, h: (
            first.startswith("SIP/2.0 ")
            and int(first.split()[1]) >= 200
            and header(h, "call-id") == call_id
            and header(h, "cseq") == cseq
        ))

    def register(self, expiry=600, password=None, expected=200):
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


def assert_media(caller, callee, caller_peer, callee_peer, pt=0):
    payloads = {caller.media: b"\x7f" * 160, callee.media: b"\xf0" * 160}
    for seq in range(1, 16):
        for ssrc, (phone, peer) in enumerate(((caller, caller_peer), (callee, callee_peer)), 1):
            packet = struct.pack("!BBHII", 0x80, pt, seq, seq * 160, ssrc)
            phone.media.sendto(packet + payloads[phone.media], peer)
        time.sleep(0.02)
    for phone, other in ((caller, callee), (callee, caller)):
        # Bỏ gói comfort noise (PT 13) do rtp_keepalive gửi khi máy im: không phải thoại.
        seen_types, deadline = [], time.monotonic() + 4
        while True:
            if time.monotonic() > deadline:
                raise AssertionError(f"Không nhận được thoại sau video, chỉ thấy PT {seen_types}; "
                                     f"gửi tới {caller_peer} / {callee_peer}")
            packet, source = phone.media.recvfrom(2048)
            if packet[1] & 0x7f != 13:
                break
            seen_types.append(packet[1] & 0x7f)
        assert packet[12:] == payloads[other.media], (
            f"Unexpected RTP payload: từ {source}, {len(packet)} byte, đầu gói {packet[:16].hex()}, "
            f"gửi tới {caller_peer} / {callee_peer}")


# Codec dùng trong kiểm thử: tên rtpmap, payload type mà máy giả đề nghị, rtpmap đầy đủ.
CODECS = {
    "opus": (111, "opus/48000/2", 960),
    "G722": (9, "G722/8000", 160),
    "PCMA": (8, "PCMA/8000", 160),
}
OPUS_FMTP = ("useinbandfec=1", "usedtx=1", "maxaveragebitrate=24000")


def codec_sdp(phone, names, payload_types=None):
    payload_types = payload_types or {name: CODECS[name][0] for name in names}
    lines = [
        "v=0", f"o=- 1 1 IN IP4 {CLIENT_IP}", "s=LAN test", f"c=IN IP4 {CLIENT_IP}", "t=0 0",
        f"m=audio {phone.media.getsockname()[1]} RTP/AVP "
        + " ".join(str(payload_types[name]) for name in names),
    ]
    for name in names:
        lines.append(f"a=rtpmap:{payload_types[name]} {CODECS[name][1]}")
        if name == "opus":
            lines.append(f"a=fmtp:{payload_types[name]} {';'.join(OPUS_FMTP)}")
    return "\r\n".join([*lines, "a=ptime:20", "a=sendrecv", ""])


def parse_codecs(sdp):
    """Trả ([tên codec theo thứ tự ưu tiên], {tên: payload type})."""
    order = [int(value) for value in re.search(r"m=audio \d+ RTP/AVP([ \d]+)", sdp)[1].split()]
    names = {int(pt): name for pt, name in re.findall(r"a=rtpmap:(\d+) ([A-Za-z0-9-]+)/", sdp)}
    listed = [names[pt] for pt in order if names.get(pt) in CODECS]
    return listed, {names[pt]: pt for pt in order if pt in names}


def assert_opus_fmtp(sdp, payload_type):
    fmtp = re.search(rf"a=fmtp:{payload_type} ([^\r\n]*)", sdp)
    assert fmtp, f"SDP thiếu fmtp Opus:\n{sdp}"
    values = fmtp[1].split(";")
    for expected in OPUS_FMTP:
        assert expected in values, f"fmtp Opus thiếu {expected}: {fmtp[1]}"
    assert "stereo=1" not in values
    assert "a=ptime:20" in sdp, sdp


def rtp_payload(codec, side, seq):
    if codec == "opus":
        # TOC 0xf8: CELT 20 ms mono, phần sau tùy ý vẫn giải mã được.
        return bytes((0xf8, side, seq)) + bytes((0x55,)) * 20
    return bytes((0x20 + side,)) * 160


def assert_transmit(sender, receiver, send_peer, send_codec, send_pt, recv_codec, recv_pt, side):
    """Gửi thoại, máy kia phải nhận đúng codec của chân mình.

    Máy gửi Opus có thêm một quãng DTX (5 gói cách nhau 400 ms) rồi nói tiếp: bộ đệm jitter
    không được nuốt phần thoại sau quãng im lặng.
    """
    receiver.media.settimeout(0.002)
    sent, received = set(), []

    def drain():
        try:
            while True:
                received.append(receiver.media.recvfrom(2048)[0])
        except (BlockingIOError, socket.timeout):
            pass

    timestamp, resumed, first_delay, started = 0, 0, None, time.monotonic()
    for seq in range(1, 61):
        silent = send_codec == "opus" and 21 <= seq <= 25
        timestamp += CODECS[send_codec][2] * (20 if silent else 1)
        if seq == 31:
            resumed = len(received)
        payload = rtp_payload(send_codec, side, seq)
        sent.add(payload)
        header_bytes = struct.pack("!BBHII", 0x80, send_pt, seq, timestamp, side)
        sender.media.sendto(header_bytes + payload, send_peer)
        time.sleep(0.398 if silent else 0.018)
        drain()
        if received and first_delay is None:
            first_delay = time.monotonic() - started
    time.sleep(0.4)
    drain()
    good = [packet for packet in received if packet[1] & 0x7f == recv_pt and len(packet) > 12]
    assert len(good) >= 35, (f"{send_codec}->{recv_codec}: chỉ nhận {len(good)}/60 gói PT {recv_pt}, "
                             f"PT thấy được: {sorted({p[1] & 0x7f for p in received})}")
    assert len(received) - resumed >= 20, (f"{send_codec}->{recv_codec}: mất thoại sau quãng im lặng, "
                                           f"chỉ thêm {len(received) - resumed} gói")
    # Chân gửi Opus không qua bộ đệm jitter: tổng đài không được tự chèn thêm khung nội suy.
    if send_codec == "opus":
        assert len(good) <= 70, f"{send_codec}->{recv_codec}: {len(good)}/60 gói, Opus lọt vào jitter buffer"
    print(f"  {send_codec}->{recv_codec}: nhận {len(good)}/60, gói đầu sau {first_delay * 1000:.0f} ms")
    if send_codec == recv_codec == "opus":
        # Cùng Opus thì chuyển thẳng, không giải mã lại (giữ nguyên FEC/DTX của máy gửi).
        assert all(packet[12:] in sent for packet in good), "Opus bị chuyển mã dù hai máy cùng codec"
    receiver.media.settimeout(8)
    sender.media.settimeout(8)


# Thời gian giữ máy trong kiểm thử; đặt VOIP_HOLD_SECONDS=65 để đo dài.
HOLD_SECONDS = float(os.environ.get("VOIP_HOLD_SECONDS") or 14)
# Ứng dụng coi 6 giây không có RTP là mất luồng.
MAX_RTP_GAP = 6


def reinvite(phone, target, call_id, cseq, contact, sdp):
    """Đổi hướng media trong hội thoại (giữ máy / tiếp tục), kèm xác thực nếu bị hỏi."""
    extra = ["Content-Type: application/sdp"]
    branch = phone.request("INVITE", contact, target, call_id, cseq, extra, sdp)
    status, headers, answer, _ = phone.response(call_id, f"{cseq} INVITE")
    if status.startswith("SIP/2.0 401"):
        phone.request("ACK", contact, header(headers, "to"), call_id, cseq, branch=branch)
        auth = digest(header(headers, "www-authenticate"), "INVITE", contact,
                      phone.number, phone.password)
        cseq += 1
        phone.request("INVITE", contact, target, call_id, cseq, [*extra, auth], sdp)
        status, headers, answer, _ = phone.response(call_id, f"{cseq} INVITE")
    assert status.startswith("SIP/2.0 200"), status
    phone.request("ACK", contact, target, call_id, cseq)
    return answer


def assert_hold(holder, held, held_peer, held_codec, held_pt, target, call_id, contact,
                sdp, label):
    """Máy gọi giữ máy (sendonly, không gửi RTP): máy bị giữ vẫn phải nhận RTP đều đặn."""
    answer = reinvite(holder, target, call_id, 3, contact, sdp.replace("a=sendrecv", "a=sendonly"))
    assert "a=recvonly" in answer, answer
    for sock in (holder.media, held.media):
        sock.settimeout(0)
        try:
            while True:
                sock.recvfrom(2048)
        except BlockingIOError:
            pass
    started = time.monotonic()
    arrivals, types, seq = [started], {}, 100
    while time.monotonic() - started < HOLD_SECONDS:
        # Máy bị giữ vẫn nói như thường.
        seq += 1
        held.media.sendto(struct.pack("!BBHII", 0x80, held_pt, seq, seq * CODECS[held_codec][2], 2)
                          + rtp_payload(held_codec, 2, seq % 256), held_peer)
        time.sleep(0.02)
        try:
            while True:
                packet = held.media.recvfrom(2048)[0]
                arrivals.append(time.monotonic())
                types[packet[1] & 0x7f] = types.get(packet[1] & 0x7f, 0) + 1
        except BlockingIOError:
            pass
    arrivals.append(time.monotonic())
    gap = max(later - earlier for earlier, later in zip(arrivals, arrivals[1:]))
    print(f"  giữ máy {label} {HOLD_SECONDS:.0f}s: máy bị giữ nhận {len(arrivals) - 2} gói "
          f"(PT: {types}), khoảng trống lớn nhất {gap:.1f}s", flush=True)
    for sock in (holder.media, held.media):
        sock.settimeout(8)
    assert gap < MAX_RTP_GAP, f"giữ máy {label}: máy bị giữ không nhận RTP trong {gap:.1f}s"
    answer = reinvite(holder, target, call_id, 5, contact, sdp)
    assert "a=sendrecv" in answer, answer


def codec_call(caller, callee, caller_codecs, callee_codecs, hold=False):
    for phone in (caller, callee):
        if phone.media is not None:
            phone.media.close()
        phone.media = udp_socket()
    label = f"{'+'.join(caller_codecs)} -> {'+'.join(callee_codecs)}"
    call_id = token()
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    extra = ["Content-Type: application/sdp"]
    offer_body = codec_sdp(caller, caller_codecs)
    branch = caller.request("INVITE", uri, target, call_id, 1, extra, offer_body)
    status, headers, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, header(headers, "to"), call_id, 1, branch=branch)
    auth = digest(header(headers, "www-authenticate"), "INVITE", uri,
                  caller.number, caller.password)
    branch = caller.request("INVITE", uri, target, call_id, 2, [*extra, auth], offer_body)

    _, incoming, offer, peer = receive(callee, lambda first, _: first.startswith("INVITE "))
    offered, offered_pt = parse_codecs(offer)
    # Tổng đài phải luôn đề nghị được codec máy nhận hiểu, và Opus kèm đủ tham số.
    assert set(offered) >= set(CODECS), f"{label}: tổng đài chỉ đề nghị {offered}"
    assert_opus_fmtp(offer, offered_pt["opus"])
    if "opus" in caller_codecs:
        assert offered[0] == "opus", f"{label}: {offered}"
    # Như điện thoại thật: trả lời theo thứ tự của bên đề nghị, chỉ giữ codec mình có.
    accepted = [name for name in offered if name in callee_codecs]
    answer_body = codec_sdp(callee, accepted[:1], offered_pt)
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')};tag={token()}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    send(callee.signaling, peer, "SIP/2.0 200 OK", answer_headers, answer_body)
    status, headers, answer, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), f"{label}: {status}"
    answered, answered_pt = parse_codecs(answer)
    assert answered and answered[0] in caller_codecs, f"{label}: {answered}"
    assert set(answered) <= set(caller_codecs), f"{label}: {answered}"
    if "opus" in caller_codecs:
        assert answered[0] == "opus", f"{label}: {answered}"
        assert_opus_fmtp(answer, answered_pt["opus"])
    contact = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    caller.request("ACK", contact, header(headers, "to"), call_id, 2)
    receive(callee, lambda first, _: first.startswith("ACK "))

    caller_codec, callee_codec = answered[0], accepted[0]
    assert_transmit(caller, callee, media_peer(answer), caller_codec, answered_pt[caller_codec],
                    callee_codec, offered_pt[callee_codec], 1)
    assert_transmit(callee, caller, media_peer(offer), callee_codec, offered_pt[callee_codec],
                    caller_codec, answered_pt[caller_codec], 2)

    if hold:
        assert_hold(caller, callee, media_peer(offer), callee_codec, offered_pt[callee_codec],
                    header(headers, "to"), call_id, contact, offer_body, label)
        # Tiếp tục cuộc gọi: thoại hai chiều phải trở lại.
        assert_transmit(callee, caller, media_peer(offer), callee_codec, offered_pt[callee_codec],
                        caller_codec, answered_pt[caller_codec], 3)

    caller.request("BYE", contact, header(headers, "to"), call_id, 7)
    status, _, _, _ = caller.response(call_id, "7 BYE")
    assert status.startswith("SIP/2.0 200"), status
    _, bye, _, endpoint = receive(callee, lambda first, _: first.startswith("BYE "))
    reply = [f"Via: {value}" for value in bye["via"]]
    reply += [f"{title}: {header(bye, name)}" for name, title in
              (("from", "From"), ("to", "To"), ("call-id", "Call-ID"), ("cseq", "CSeq"))]
    send(callee.signaling, endpoint, "SIP/2.0 200 OK", reply)
    hassio_check.wait_states(n101="idle", n102="idle")
    print(f"PASS: codec {label}: thoại {caller_codec}<->{callee_codec} hai chiều")


def verify_codecs(first, second):
    modern = ("opus", "G722", "PCMA")
    codec_call(first, second, modern, modern, hold=True)
    codec_call(first, second, modern, ("G722",), hold=True)
    for legacy in (("G722",), ("PCMA",)):
        codec_call(first, second, modern, legacy)
        codec_call(second, first, legacy, modern)
    # Máy gọi không có Opus, máy nhận chỉ chạy Opus: tổng đài buộc phải chuyển mã.
    codec_call(second, first, ("G722",), ("opus",))
    codec_call(second, first, ("PCMA",), ("opus",))
    codec_call(first, second, ("G722",), ("G722",))
    codec_call(second, first, ("PCMA",), ("PCMA",))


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


def call(caller, callee, push_file=None, decline=False, cancel_before_answer=False, never_register=False):
    previous_wake = push_file.read_text() if push_file is not None and push_file.exists() else None
    for phone in (caller, callee):
        if phone.media is not None:
            phone.media.close()
        phone.media = udp_socket()
    call_id = token()
    uri = f"sip:{callee.number}@{SERVER_IP}"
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
        # Trong lúc chờ đánh thức máy gọi chỉ được nhận 100 Trying, không được nghe chuông giả.
        trying = wait_for(caller, lambda first, h: first.startswith("SIP/2.0 100")
                          and header(h, "call-id") == call_id, timeout=8)
        assert trying is not None, "thiếu 100 Trying ngay sau INVITE"
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline and (not push_file.exists() or push_file.read_text() == previous_wake):
            time.sleep(0.05)
        expected_wake_id = push_file.read_text().strip()
        assert push_file.with_name("wake-token").read_text() == TOKENS[callee.number]
        # Đang chờ đánh thức: cả hai máy phải bận (ringing) dù máy nhận chưa đăng ký mới.
        hassio_check.wait_states(n101="ringing", n102="ringing")
        # Máy nhận chưa đăng ký: tuyệt đối không có 180 trong khoảng này.
        early = wait_for(caller, lambda first, h: first.startswith("SIP/2.0 180")
                         and header(h, "call-id") == call_id, timeout=1.5)
        assert early is None, "có 180 trước khi máy nhận đăng ký (chuông giả)"
        if never_register:
            await_timeout_without_ringback(caller, call_id, uri, branch)
            wait_cancel(push_file, expected_wake_id, 8)
            hassio_check.wait_states(n101="idle", n102="unavailable")
            return
        if cancel_before_answer:
            caller.request("CANCEL", uri, target, call_id, 2, branch=branch)
            status, headers, _, _ = caller.response(call_id, "2 INVITE")
            assert status.startswith("SIP/2.0 487"), status
            caller.request("ACK", uri, header(headers, "to"), call_id, 2, branch=branch)
            wait_cancel(push_file, expected_wake_id, 8)
            hassio_check.wait_states(n101="idle", n102="unavailable")
            return
        callee.register()

    _, incoming, offer, peer = receive(callee, lambda first, _: first.startswith("INVITE "))
    if push_file is not None:
        assert re.fullmatch(r"[a-f0-9]{32}", expected_wake_id)
        assert header(incoming, "x-voip-call") == expected_wake_id
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')};tag={token()}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    if push_file is not None:
        # Chỉ sau khi máy nhận đã đăng ký và nhận INVITE thì mới có 180 (chuyển tiếp qua Dial).
        send(callee.signaling, peer, "SIP/2.0 180 Ringing", answer_headers[:-1])
        receive(caller, lambda first, h: first.startswith("SIP/2.0 180")
                and header(h, "call-id") == call_id)
    if push_file is None:
        # Đang đổ chuông: cả hai máy bận cho đến khi nghe máy hoặc kết thúc.
        hassio_check.wait_states(**{f"n{caller.number}": "ringing", f"n{callee.number}": "ringing"})
    if decline:
        send(callee.signaling, peer, "SIP/2.0 603 Decline", answer_headers[:-1])
        status, headers, _, _ = caller.response(call_id, "2 INVITE")
        assert 400 <= int(status.split()[1]) < 700, status
        caller.request("ACK", uri, header(headers, "to"), call_id, 2, branch=branch)
        receive(callee, lambda first, _: first.startswith("ACK "))
        return
    send(callee.signaling, peer, "SIP/2.0 200 OK", answer_headers, callee.sdp())
    status, headers, answer, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), status
    contact = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    caller.request("ACK", contact, header(headers, "to"), call_id, 2)
    receive(callee, lambda first, _: first.startswith("ACK "))
    if push_file is not None:
        assert_busy(callee, push_file.with_name("missed"))
    hassio_check.wait_states(**{f"n{caller.number}": "inuse", f"n{callee.number}": "inuse"})
    if push_file is not None:
        hassio_check.edit_extensions_during_call()
    assert_media(caller, callee, media_peer(answer), media_peer(offer))
    caller.request("BYE", contact, header(headers, "to"), call_id, 3)
    status, _, _, _ = caller.response(call_id, "3 BYE")
    assert status.startswith("SIP/2.0 200"), status
    _, bye, _, endpoint = receive(callee, lambda first, _: first.startswith("BYE "))
    headers = [f"Via: {value}" for value in bye["via"]]
    names = {"from": "From", "to": "To", "call-id": "Call-ID", "cseq": "CSeq"}
    headers.extend(f"{title}: {header(bye, name)}" for name, title in names.items())
    send(callee.signaling, endpoint, "SIP/2.0 200 OK", headers)
    if push_file is not None:
        # Chờ trình xử lý kết thúc của cuộc gọi này, không tái dùng đường dây khi đang dọn dẹp.
        wait_cancel(push_file, expected_wake_id, 8)


def wait_cancel(push_file, expected_wake_id, seconds):
    """Chờ tệp cancel chứa đúng mã của cuộc gọi này trong seconds giây.

    Tệp có thể chưa tồn tại (chưa có lần hủy nào) hoặc còn nội dung của lần gọi trước; cả hai đều được chờ tiếp.
    Hết giờ thì khẳng định với thông báo rõ.
    """
    cancelled = push_file.with_name("cancel")
    deadline = time.monotonic() + seconds
    current = None
    while time.monotonic() < deadline:
        if cancelled.exists():
            current = cancelled.read_text().strip()
            if current == expected_wake_id:
                return
        time.sleep(0.05)
    raise AssertionError(f"tệp cancel không có mã {expected_wake_id} sau {seconds} giây (đọc được: {current!r})")


def await_timeout_without_ringback(caller, call_id, uri, branch):
    """Máy nhận không bao giờ đăng ký: máy gọi không được có 180; hết giờ thì nhận 480 (Hangup(19))."""
    deadline = time.monotonic() + 75
    while True:
        remaining = deadline - time.monotonic()
        assert remaining > 0, "không có kết quả cuối sau 75 giây"
        got = wait_for(caller, lambda first, h: header(h, "call-id") == call_id
                       and first.startswith("SIP/2.0 ") and int(first.split()[1]) >= 180, timeout=remaining)
        assert got is not None, "không có kết quả cuối sau 75 giây"
        first, headers, _, _ = got
        assert not first.startswith("SIP/2.0 180"), "có 180 khi máy nhận chưa đăng ký"
        if int(first.split()[1]) >= 200:
            break
    assert first.startswith("SIP/2.0 480"), first
    caller.request("ACK", uri, header(headers, "to"), call_id, 2, branch=branch)


# Video (v0.2.3): cuộc gọi luôn bắt đầu bằng thoại; nâng/hạ video bằng re-INVITE trong cùng hội thoại.
VIDEO_FRAME = 600
MIN_VIDEO_PACKETS = 30
VIDEO_CODECS = ("VP8", "H264")


def parse_sip(data):
    head, _, body = data.decode().partition("\r\n\r\n")
    first, *lines = head.split("\r\n")
    headers = {}
    for line in lines:
        name, _, value = line.partition(":")
        headers.setdefault(name.lower(), []).append(value.strip())
    return first, headers, body


def wait_for(phone, predicate, timeout):
    """Như receive(), nhưng gói không khớp được trả lại hộp thư; trả None nếu hết giờ."""
    deadline = time.monotonic() + timeout
    kept, found = [], None
    while time.monotonic() < deadline:
        try:
            data, peer = phone.inbox.get(timeout=max(deadline - time.monotonic(), 0.01))
        except queue.Empty:
            break
        first, headers, body = parse_sip(data)
        if predicate(first, headers):
            found = (first, headers, body, peer)
            break
        kept.append((data, peer))
    for item in kept:
        phone.inbox.put(item)
    return found


def video_pt(sdp, name):
    for pt, rtpmap in re.findall(r"a=rtpmap:(\d+) ([A-Za-z0-9-]+)/", sdp):
        if rtpmap == name:
            return int(pt)
    return None


def video_peer(sdp):
    """((địa chỉ, port), payload type) của luồng video; None nếu port 0 hoặc không có mục video."""
    match = re.search(r"m=video (\d+) RTP/AVP (\d+)", sdp)
    if not match or match[1] == "0":
        return None
    address = re.search(r"c=IN IP4 ([^\s]+)", sdp)[1]
    return (address, int(match[1])), int(match[2])


def video_direction(sdp):
    """Hướng a=... của mục m=video; None nếu SDP không có mục video."""
    if "m=video" not in sdp:
        return None
    found = re.search(r"a=(sendrecv|sendonly|recvonly|inactive)", sdp.split("m=video", 1)[1])
    return found[1] if found else "(thiếu)"


def offered_codecs(offer):
    """Codec video của bên đề nghị, giữ đúng payload type để trả lời."""
    codecs = []
    for name in VIDEO_CODECS:
        pt = video_pt(offer, name)
        if pt is not None:
            codecs.append((pt, f"{name}/90000"))
    return tuple(codecs)


def av_sdp(phone, video_port, direction="sendrecv", codecs=None):
    """SDP gồm âm thanh PCMA và một mục video; video_port=0 là từ chối luồng video (RFC 3264)."""
    codecs = codecs or ((96, "VP8/90000"), (97, "H264/90000"))
    audio = phone.media.getsockname()[1]
    pts = " ".join(str(pt) for pt, _ in codecs)
    lines = [
        "v=0", f"o=- 2 2 IN IP4 {CLIENT_IP}", "s=LAN video test", f"c=IN IP4 {CLIENT_IP}", "t=0 0",
        f"m=audio {audio} RTP/AVP 8", "a=rtpmap:8 PCMA/8000", "a=ptime:20", "a=sendrecv",
        f"m=video {video_port} RTP/AVP {pts}",
        *(f"a=rtpmap:{pt} {rtpmap}" for pt, rtpmap in codecs),
        f"a={direction}",
    ]
    return "\r\n".join([*lines, ""])


def reply_with(phone, direction, use_video=True):
    """Máy nhận trả lời re-INVITE: giữ đúng codec và payload type bên đề nghị."""
    def build(offer):
        codecs = offered_codecs(offer)
        port = phone.video.getsockname()[1] if use_video and codecs else 0
        return av_sdp(phone, port, direction, codecs)
    return build


def send_in_dialog(sender, method, uri, frm, to, call_id, cseq, extra, body, branch=None):
    branch = branch or token()
    headers = [
        f"Via: SIP/2.0/UDP {CLIENT_IP}:{sender.signaling.getsockname()[1]};branch=z9hG4bK{branch};rport",
        f"From: {frm}", f"To: {to}", f"Call-ID: {call_id}", f"CSeq: {cseq} {method}",
        "Max-Forwards: 70", f"Contact: <{sender.contact}>", *extra,
    ]
    send(sender.signaling, SERVER, f"{method} {uri} SIP/2.0", headers, body)
    return branch


def invite_in_dialog(sender, uri, frm, to, call_id, cseq, sdp):
    """INVITE trong hội thoại; nếu bị hỏi xác thực thì gửi lại kèm Digest. Trả về CSeq đã dùng."""
    extra = ["Content-Type: application/sdp"]
    branch = send_in_dialog(sender, "INVITE", uri, frm, to, call_id, cseq, extra, sdp)
    found = wait_for(sender, lambda first, h: first.startswith("SIP/2.0 401")
                     and header(h, "call-id") == call_id and header(h, "cseq") == f"{cseq} INVITE", 2)
    if found is None:
        return cseq
    _, headers, _, _ = found
    send_in_dialog(sender, "ACK", uri, frm, header(headers, "to"), call_id, cseq, [], "", branch=branch)
    auth = digest(header(headers, "www-authenticate"), "INVITE", uri, sender.number, sender.password)
    cseq += 1
    send_in_dialog(sender, "INVITE", uri, frm, to, call_id, cseq, [*extra, auth], sdp)
    return cseq


class Call:
    """Một cuộc thoại đang chạy, nhìn từ hai máy: A là máy gọi, B là máy nhận."""

    def __init__(self, caller, callee, call_id, a_contact, a_to, b_tag, b_remote, a_from):
        self.caller, self.callee = caller, callee
        self.call_id, self.a_contact, self.a_to = call_id, a_contact, a_to
        self.b_tag, self.b_remote, self.a_from = b_tag, b_remote, a_from
        self.cseq = {"A": 2, "B": 0}
        # Địa chỉ RTP tổng đài dành cho chân B (từ SDP INVITE gửi B); establish() gán sau khi tạo.
        self.b_rtp = None


def establish(caller, callee):
    """Thiết lập cuộc thoại PCMA không video (như máy cũ), trả về Call."""
    for phone in (caller, callee):
        for sock in (phone.media, phone.video):
            if sock is not None:
                sock.close()
        phone.media = udp_socket()
        phone.video = udp_socket()
    call_id = token()
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    extra = ["Content-Type: application/sdp"]
    offer_body = codec_sdp(caller, ["PCMA"])
    branch = caller.request("INVITE", uri, target, call_id, 1, extra, offer_body)
    status, headers, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, header(headers, "to"), call_id, 1, branch=branch)
    auth = digest(header(headers, "www-authenticate"), "INVITE", uri, caller.number, caller.password)
    branch = caller.request("INVITE", uri, target, call_id, 2, [*extra, auth], offer_body)
    _, incoming, offer, peer = receive(callee, lambda first, _: first.startswith("INVITE "))
    assert "m=video" not in offer, f"cuộc gọi mới không được có video: {offer}"
    b_tag = token()
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')};tag={b_tag}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    send(callee.signaling, peer, "SIP/2.0 200 OK", answer_headers, codec_sdp(callee, ["PCMA"]))
    status, headers, _, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), status
    a_contact = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    a_to = header(headers, "to")
    caller.request("ACK", a_contact, a_to, call_id, 2)
    receive(callee, lambda first, _: first.startswith("ACK "))
    b_remote = re.search(r"<([^>]+)>", header(incoming, "contact"))[1]
    call = Call(caller, callee, call_id, a_contact, a_to, b_tag, b_remote, header(incoming, "from"))
    call.b_rtp = media_peer(offer)
    return call


def dialog_reinvite(call, side, offer_sdp, reply):
    """Một re-INVITE trong hội thoại do side ('A' hoặc 'B') khởi tạo.

    reply(SDP bên nhận thấy) dựng SDP trả lời của bên còn lại. Trả về (SDP bên nhận thấy,
    SDP bên khởi tạo nhận được). Mọi bước đều kiểm tra 200 OK và ACK đi tới đầu bên kia.
    """
    if side == "A":
        sender, receiver = call.caller, call.callee
        uri, frm, to = call.a_contact, call.caller.identity, call.a_to
    else:
        sender, receiver = call.callee, call.caller
        uri = call.b_remote
        frm = f"<sip:{call.callee.number}@{SERVER_IP}>;tag={call.b_tag}"
        to = call.a_from
    cseq = invite_in_dialog(sender, uri, frm, to, call.call_id, call.cseq[side] + 1, offer_sdp)
    call.cseq[side] = cseq
    try:
        _, incoming, seen, peer = receive(receiver, lambda first, _: first.startswith("INVITE "))
    except AssertionError:
        # Chẩn đoán: tổng đài không chuyển re-INVITE; in mọi gói đang chờ ở hai phía.
        for phone, name in ((sender, "bên khởi tạo"), (receiver, "bên nhận")):
            pending = []
            while not phone.inbox.empty():
                pending.append(phone.inbox.get()[0].decode(errors="replace").split("\r\n")[0])
            print(f"  [chẩn đoán re-INVITE {side}] {name} còn: {pending}", flush=True)
        raise
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{receiver.contact}>", "Content-Type: application/sdp",
    ]
    send(receiver.signaling, peer, "SIP/2.0 200 OK", answer_headers, reply(seen))
    status, headers, answer, _ = sender.response(call.call_id, f"{cseq} INVITE")
    assert status.startswith("SIP/2.0 200"), f"re-INVITE {side}: {status}"
    remote = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    send_in_dialog(sender, "ACK", remote, frm, header(headers, "to"), call.call_id, cseq, [], "")
    receive(receiver, lambda first, _: first.startswith("ACK "))
    return seen, answer


def measure_video(sender, receiver, send_peer, send_pt, recv_pt, side):
    """Gửi RTP video giả qua tổng đài, đếm gói nguyên vẹn đúng PT bên nhận. Trả về số gói."""
    receiver.video.settimeout(0.002)
    marker = bytes((0x40 + side,)) * VIDEO_FRAME
    received = []

    def drain():
        try:
            while True:
                received.append(receiver.video.recvfrom(2048)[0])
        except (BlockingIOError, socket.timeout):
            pass

    for seq in range(1, 41):
        packet = struct.pack("!BBHII", 0x80, send_pt, seq, seq * 3000, 0x100 + side) + marker
        sender.video.sendto(packet, send_peer)
        time.sleep(0.02)
        drain()
    time.sleep(0.3)
    drain()
    receiver.video.settimeout(8)
    good = sum(1 for packet in received if packet[1] & 0x7f == recv_pt and packet[12:] == marker)
    return good


def allows(direction, action):
    """Hướng SDP có cho phép gửi (send) hoặc nhận (recv) không."""
    return direction in (("sendrecv", "sendonly") if action == "send" else ("sendrecv", "recvonly"))


def run_policy(caller, callee, policy):
    """Kiểm tra hướng SDP và RTP video qua tổng đài ở từng bước.

    Tổng đài chuyển tiếp hướng: bên nhận thấy đúng hướng bên khởi tạo đề nghị, bên khởi tạo nhận đúng
    hướng bên trả lời. RTP chỉ được gửi theo hướng cho phép và phải đến đủ MIN_VIDEO_PACKETS gói.
    'asym': camera bật/tắt bằng sendonly/recvonly/sendrecv. 'sendrecv': luôn sendrecv rồi tắt video.
    """
    call = establish(caller, callee)
    A, B = caller, callee
    port_a = A.video.getsockname()[1]
    port_b = B.video.getsockname()[1]
    if policy == "asym":
        plan = [
            ("1 A bật gửi (sendonly), B trả recvonly", "A", "sendonly", "recvonly",
             av_sdp(A, port_a, "sendonly"), reply_with(B, "recvonly")),
            ("2 B bật camera (sendrecv), A trả sendrecv", "B", "sendrecv", "sendrecv",
             av_sdp(B, port_b, "sendrecv"), reply_with(A, "sendrecv")),
            ("3 A tắt gửi (recvonly), B trả sendonly", "A", "recvonly", "sendonly",
             av_sdp(A, port_a, "recvonly"), reply_with(B, "sendonly")),
            ("4 B tắt video (port 0), A trả port 0", "B", None, None,
             av_sdp(B, 0), reply_with(A, "sendrecv", False)),
        ]
    else:
        plan = [
            ("1 A offer sendrecv, B trả sendrecv", "A", "sendrecv", "sendrecv",
             av_sdp(A, port_a, "sendrecv"), reply_with(B, "sendrecv")),
            ("2 A tắt video (port 0), B trả port 0", "A", None, None,
             av_sdp(A, 0), reply_with(B, "sendrecv", False)),
        ]
    for title, side, offer_dir, reply_dir, offer_sdp, reply in plan:
        seen, answer = dialog_reinvite(call, side, offer_sdp, reply)
        sdp_a, sdp_b = (answer, seen) if side == "A" else (seen, answer)
        a_dir, b_dir = (offer_dir, reply_dir) if side == "A" else (reply_dir, offer_dir)
        if offer_dir is None:
            assert video_peer(seen) is None and video_peer(answer) is None, f"{title}: video còn mở"
            counts = "không có video"
        else:
            assert video_direction(seen) == offer_dir, f"{title}: bên nhận thấy {video_direction(seen)}"
            assert video_direction(answer) == reply_dir, f"{title}: bên khởi tạo nhận {video_direction(answer)}"
            counts = []
            for name, sender, receiver, sdp_s, sdp_r, s_dir, r_dir, index in (
                ("A->B", A, B, sdp_a, sdp_b, a_dir, b_dir, 1),
                ("B->A", B, A, sdp_b, sdp_a, b_dir, a_dir, 2),
            ):
                if not (allows(s_dir, "send") and allows(r_dir, "recv")):
                    counts.append(f"{name} không gửi (đúng hướng)")
                    continue
                sending, expecting = video_peer(sdp_s), video_peer(sdp_r)
                assert sending is not None and expecting is not None, f"{title}: {name} thiếu luồng video"
                good = measure_video(sender, receiver, sending[0], sending[1], expecting[1], index)
                assert good >= MIN_VIDEO_PACKETS, f"{title}: {name} chỉ {good}/40 gói video"
                counts.append(f"{name} {good}/40")
            counts = ", ".join(counts)
        print(f"  [{policy}] {title}: hướng nhận thấy={video_direction(seen)}, "
              f"hướng khởi tạo nhận={video_direction(answer)}, RTP {counts}", flush=True)
        assert_media(A, B, media_peer(sdp_a), media_peer(sdp_b), pt=8)
    end_call(call)
    print(f"PASS: [{policy}] hướng SDP đúng, RTP video đúng hướng ở mọi bước, thoại hai chiều sau cùng",
          flush=True)


def run_reject(caller, callee):
    """Máy nhận không hỗ trợ video và trả port 0 cho m=video.

    Hành vi đo được: tổng đài vẫn trả máy gọi một luồng video khác 0 và không gửi lại re-INVITE trong
    4 giây; thoại vẫn hai chiều. Máy gọi tự tắt video bằng re-INVITE port 0 rồi kết thúc bình thường.
    """
    call = establish(caller, callee)
    seen, answer = dialog_reinvite(call, "A", av_sdp(caller, caller.video.getsockname()[1], "sendrecv"),
                                   reply_with(callee, "sendrecv", False))
    print(f"  [reject] bên nhận thấy hướng={video_direction(seen)}, "
          f"bên khởi tạo nhận hướng={video_direction(answer)}", flush=True)
    assert_media(caller, callee, media_peer(answer), media_peer(seen), pt=8)
    print("PASS: máy nhận từ chối m=video, thoại hai chiều vẫn chạy", flush=True)
    seen, answer = dialog_reinvite(call, "A", av_sdp(caller, 0), reply_with(callee, "sendrecv", False))
    assert video_peer(answer) is None, f"máy gọi tắt video mà tổng đài vẫn mở: {answer}"
    assert_media(caller, callee, media_peer(answer), media_peer(seen), pt=8)
    print("PASS: máy gọi tắt video bằng re-INVITE port 0, cuộc gọi vẫn sống", flush=True)
    end_call(call)


def end_call(call):
    caller, callee = call.caller, call.callee
    cseq = call.cseq["A"] + 1
    caller.request("BYE", call.a_contact, call.a_to, call.call_id, cseq)
    status, _, _, _ = caller.response(call.call_id, f"{cseq} BYE")
    assert status.startswith("SIP/2.0 200"), status
    _, bye, _, endpoint = receive(callee, lambda first, _: first.startswith("BYE "))
    headers = [f"Via: {value}" for value in bye["via"]]
    names = {"from": "From", "to": "To", "call-id": "Call-ID", "cseq": "CSeq"}
    headers.extend(f"{title}: {header(bye, name)}" for name, title in names.items())
    send(callee.signaling, endpoint, "SIP/2.0 200 OK", headers)
    hassio_check.wait_states(n101="idle", n102="idle")


# Tin nhắn trong hội thoại (v0.2.3): kênh hợp đồng cho cấu hình video, không đi qua chat ngoài hội thoại.
MESSAGE_TYPE = "application/vnd.callgiadinh.video+json"
MESSAGE_BODY = '{"v":1,"max_kbps":400,"max_height":480}'


def message_in_dialog(call, side, reply_code):
    """MESSAGE trong hội thoại do side ('A' hoặc 'B') gửi; bên kia trả reply_code (200 hoặc 415...).

    Trả về mã mà người gửi nhận được. Kiểm tra Content-Type và thân nguyên vẹn khi tới đầu bên kia.
    """
    if side == "A":
        sender, receiver = call.caller, call.callee
        uri, frm, to = call.a_contact, call.caller.identity, call.a_to
    else:
        sender, receiver = call.callee, call.caller
        uri = call.b_remote
        frm = f"<sip:{call.callee.number}@{SERVER_IP}>;tag={call.b_tag}"
        to = call.a_from
    cseq = call.cseq[side] + 1
    call.cseq[side] = cseq
    send_in_dialog(sender, "MESSAGE", uri, frm, to, call.call_id, cseq,
                   [f"Content-Type: {MESSAGE_TYPE}"], MESSAGE_BODY)
    _, incoming, body, peer = receive(receiver, lambda first, _: first.startswith("MESSAGE "))
    assert header(incoming, "content-type") == MESSAGE_TYPE, header(incoming, "content-type")
    assert body == MESSAGE_BODY, body
    reply = [f"Via: {value}" for value in incoming["via"]]
    reply += [f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')}",
              f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}"]
    send(receiver.signaling, peer, f"SIP/2.0 {reply_code}", reply)
    status, _, _, _ = sender.response(call.call_id, f"{cseq} MESSAGE")
    return status


def message_outside_dialog(caller, callee):
    """Cùng Content-Type nhưng ngoài hội thoại: không được chuyển tới máy nhận, không thành tin chat."""
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    call_id = token()
    extra = [f"Content-Type: {MESSAGE_TYPE}"]
    caller.request("MESSAGE", uri, target, call_id, 1, extra, MESSAGE_BODY)
    status, headers, _, _ = caller.response(call_id, "1 MESSAGE")
    assert status.startswith("SIP/2.0 401"), status
    auth = digest(header(headers, "www-authenticate"), "MESSAGE", uri, caller.number, caller.password)
    caller.request("MESSAGE", uri, target, call_id, 2, [*extra, auth], MESSAGE_BODY)
    status, _, _, _ = caller.response(call_id, "2 MESSAGE")
    assert status.startswith("SIP/2.0 415"), f"tin ngoài hội thoại phải bị từ chối 415: {status}"
    try:
        receive(callee, lambda first, _: first.startswith("MESSAGE "), timeout=3)
    except AssertionError:
        pass
    else:
        raise AssertionError("tin ngoài hội thoại vẫn tới máy nhận")
    print("PASS: tin ngoài hội thoại bị từ chối 415, không tới máy nhận", flush=True)


# Kịch bản codec video (v0.2.3): máy mới chỉ đề nghị/trả lời H.264 với PT động như Linphone.
H264_FMTP = "packetization-mode=1;profile-level-id=42801F"


def video_codecs_detail(sdp):
    """[(tên, PT, fmtp)] của mục m=video theo thứ tự đề nghị; [] nếu không có mục video."""
    match = re.search(r"m=video \d+ RTP/AVP ([\d ]+)", sdp)
    if not match:
        return []
    names = {int(pt): name for pt, name in re.findall(r"a=rtpmap:(\d+) ([A-Za-z0-9-]+)/", sdp)}
    fmtps = {int(pt): value for pt, value in re.findall(r"a=fmtp:(\d+) ([^\r\n]*)", sdp)}
    return [(names[int(pt)], int(pt), fmtps.get(int(pt))) for pt in match[1].split() if int(pt) in names]


def video_codecs(sdp):
    return [name for name, _, _ in video_codecs_detail(sdp)]


# RFC 3264: số phiên tăng mỗi lần SDP đổi; re-INVITE giữ nguyên số sẽ bị tổng đài coi là không đổi.
SDP_VERSION = itertools.count(100)


def codec_video_sdp(phone, video_port, direction, codecs):
    """SDP PCMA + một mục video với đúng các codec đã cho: [(PT, tên/clock, fmtp hoặc None)]."""
    audio = phone.media.getsockname()[1]
    pts = " ".join(str(pt) for pt, _, _ in codecs) or "96"
    lines = [
        "v=0", f"o=- 4 {next(SDP_VERSION)} IN IP4 {CLIENT_IP}", "s=H264 test", f"c=IN IP4 {CLIENT_IP}", "t=0 0",
        f"m=audio {audio} RTP/AVP 8", "a=rtpmap:8 PCMA/8000", "a=ptime:20", "a=sendrecv",
        f"m=video {video_port} RTP/AVP {pts}",
    ]
    for pt, rtpmap, fmtp in codecs:
        lines.append(f"a=rtpmap:{pt} {rtpmap}")
        if fmtp:
            lines.append(f"a=fmtp:{pt} {fmtp}")
    lines.append(f"a={direction}")
    return "\r\n".join([*lines, ""])


def h264_answer(phone, direction):
    """Máy mới: chỉ trả lời H.264 (giữ PT và fmtp bên đề nghị); không có H.264 thì từ chối luồng video."""
    def build(offer):
        picked = [entry for entry in video_codecs_detail(offer) if entry[0] == "H264"][:1]
        if not picked:
            return codec_video_sdp(phone, 0, direction, [(96, "VP8/90000", None)])
        _, pt, fmtp = picked[0]
        port = phone.video.getsockname()[1]
        return codec_video_sdp(phone, port, direction, [(pt, "H264/90000", fmtp)])
    return build


def describe(label, sdp):
    details = [f"{name} PT{pt}" + (f" ({fmtp})" if fmtp else "") for name, pt, fmtp in video_codecs_detail(sdp)]
    return f"{label}: {', '.join(details) or 'không có video'}"


def verify_h264(caller, callee):
    """Máy đề nghị CHỈ H.264 (PT động 101), sendonly rồi sendrecv. Bắt buộc: gói H.264 tới đầu kia."""
    for initiator in ("A", "B"):
        sender, receiver = (caller, callee) if initiator == "A" else (callee, caller)
        call = establish(caller, callee)
        for direction, reply_direction in (("sendonly", "recvonly"), ("sendrecv", "sendrecv")):
            offer = codec_video_sdp(sender, sender.video.getsockname()[1], direction,
                                    [(101, "H264/90000", H264_FMTP)])
            receiver_reply = h264_answer(receiver, reply_direction)
            seen, answer = dialog_reinvite(call, initiator, offer, receiver_reply)
            sdp_a, sdp_b = (answer, seen) if initiator == "A" else (seen, answer)
            print(f"  [H264 khởi tạo {initiator}, {direction}] {describe('chân nhận thấy (tổng đài gửi)', seen)}; "
                  f"{describe('chân khởi tạo nhận (tổng đài trả)', answer)}", flush=True)
            assert video_codecs(seen)[:1] == ["H264"], f"chân nhận không thấy H.264: {seen}"
            assert video_codecs(answer)[:1] == ["H264"], f"chân khởi tạo không nhận H.264: {answer}"
            directions = [(sender, receiver, sdp_a if initiator == "A" else sdp_b,
                           sdp_b if initiator == "A" else sdp_a, 1, "khởi tạo->nhận")]
            if direction == "sendrecv":
                directions.append((receiver, sender, sdp_b if initiator == "A" else sdp_a,
                                   sdp_a if initiator == "A" else sdp_b, 2, "nhận->khởi tạo"))
            for src, dst, sdp_src, sdp_dst, index, name in directions:
                sending, expecting = video_peer(sdp_src), video_peer(sdp_dst)
                assert sending is not None and expecting is not None, f"{name} thiếu luồng H.264"
                good = measure_video(src, dst, sending[0], sending[1], expecting[1], index)
                print(f"    RTP H.264 {name}: {good}/40 gói tới nơi (PT gửi {sending[1]}, PT nhận {expecting[1]})",
                      flush=True)
                assert good >= MIN_VIDEO_PACKETS, f"{name}: H.264 chỉ {good}/40 gói"
        end_call(call)
    print("PASS: máy đề nghị chỉ H.264 PT động, sendonly rồi sendrecv, gói H.264 tới cả hai chiều", flush=True)


def legacy_offer_probe(caller, callee):
    """Chỉ đo, không assert: máy cũ đề nghị VP8+H.264 hoặc H.264+VP8, máy mới chỉ trả lời H.264."""
    orders = {
        "VP8 trước": [(96, "VP8/90000", None), (97, "H264/90000", H264_FMTP)],
        "H264 trước": [(97, "H264/90000", H264_FMTP), (96, "VP8/90000", None)],
    }
    for label, codecs in orders.items():
        for initiator in ("A", "B"):
            sender, receiver = (caller, callee) if initiator == "A" else (callee, caller)
            call = establish(caller, callee)
            offer = codec_video_sdp(sender, sender.video.getsockname()[1], "sendrecv", codecs)
            seen, answer = dialog_reinvite(call, initiator, offer, h264_answer(receiver, "sendrecv"))
            sdp_a, sdp_b = (answer, seen) if initiator == "A" else (seen, answer)
            print(f"  [đo: đề nghị {label}, khởi tạo {initiator}] {describe('chân nhận thấy', seen)}; "
                  f"{describe('chân khởi tạo nhận', answer)}", flush=True)
            # Codec được thương lượng với máy khởi tạo (chân trả lời đầu tiên); mọi chân dùng PT của codec đó.
            negotiated = video_codecs(answer)[:1]
            print(f"    codec thương lượng: {negotiated}", flush=True)
            results = []
            for src, dst, sdp_src, sdp_dst, name in (
                (sender, receiver, sdp_b if initiator == "B" else sdp_a, sdp_a if initiator == "B" else sdp_b, "khởi tạo->nhận"),
                (receiver, sender, sdp_a if initiator == "B" else sdp_b, sdp_b if initiator == "B" else sdp_a, "nhận->khởi tạo"),
            ):
                if not negotiated or video_pt(sdp_src, negotiated[0]) is None or video_pt(sdp_dst, negotiated[0]) is None:
                    results.append(f"{name} không có luồng {negotiated}")
                    continue
                address = video_peer(sdp_src)[0] if video_peer(sdp_src) else None
                sending_port = (video_peer(sdp_src) or (None, None))[0]
                if sending_port is None or video_peer(sdp_dst) is None:
                    results.append(f"{name} không có luồng video")
                    continue
                send_pt = video_pt(sdp_src, negotiated[0])
                recv_pt = video_pt(sdp_dst, negotiated[0])
                good = measure_video(src, dst, sending_port, send_pt, recv_pt, 1)
                results.append(f"{name} {good}/40 gói (PT gửi {send_pt}, PT nhận {recv_pt})")
            print(f"    RTP: {'; '.join(results)}", flush=True)
            end_call(call)


# NAT (v0.2.4): máy nhận sau NAT ghi IP riêng không tới được trong SDP video, chỉ gửi STUN
# Binding Request từ cổng video thật (như Linphone). Tổng đài phải học địa chỉ thật từ STUN.
UNREACHABLE_IP = "192.0.2.99"  # TEST-NET-1: không có máy nào ở đó, mô phỏng IP riêng không tới được


def stun_request():
    """Binding Request STUN không thuộc tính, đúng dạng Linphone gửi."""
    return struct.pack("!HHI", 0x0001, 0, 0x2112A442) + os.urandom(12)


def media_address_sdp(phone, video_port, direction, codecs, address):
    """Như codec_video_sdp nhưng c= riêng cho mục video (IP quảng bá trong SDP)."""
    lines = codec_video_sdp(phone, video_port, direction, codecs).split("\r\n")
    index = next(i for i, line in enumerate(lines) if line.startswith("m=video"))
    lines.insert(index + 1, f"c=IN IP4 {address}")
    return "\r\n".join(lines)


def stun_keepalives(sock, target, stop):
    """Gửi STUN mỗi 500 ms từ socket video tới cổng video của tổng đài đến khi stop được đặt."""
    while not stop.is_set():
        sock.sendto(stun_request(), target)
        stop.wait(0.5)


def run_with_stun(sock, target, action):
    stop = threading.Event()
    worker = threading.Thread(target=stun_keepalives, args=(sock, target, stop), daemon=True)
    worker.start()
    try:
        time.sleep(0.6)
        return action()
    finally:
        stop.set()
        worker.join()


def rtp_keepalives(sock, target, pt, stop):
    """Gửi RTP video giả đều đặn từ socket của máy nhận: luồng của nó được coi là đang hoạt động."""
    seq = 0
    while not stop.is_set():
        seq += 1
        sock.sendto(struct.pack("!BBHII", 0x80, pt, seq, seq * 3000, 0x200) + b"\x40" * VIDEO_FRAME, target)
        stop.wait(0.02)


def verify_nat_stun(caller, callee):
    """Kiểm thử NAT: B (máy nhận sau NAT) quảng bá IP không tới được; tổng đài phải học địa chỉ thật từ STUN.

    Hướng luồng đổi bằng re-INVITE do B khởi tạo (cùng kiểu với verify_h264, đã chạy ổn định).
    """
    call = establish(caller, callee)
    # B mời lại: video recvonly, IP quảng bá không tới được. A trả lời sendrecv.
    offer = media_address_sdp(callee, callee.video.getsockname()[1], "recvonly", [(96, "VP8/90000", None)],
                              UNREACHABLE_IP)
    seen, answer = dialog_reinvite(call, "B", offer, lambda o: codec_video_sdp(
        caller, caller.video.getsockname()[1], "sendrecv", [(video_pt(o, "VP8"), "VP8/90000", None)]))
    to_a = video_peer(seen)[0]      # cổng tổng đài dành cho A
    to_b = video_peer(answer)[0]    # cổng tổng đài dành cho B (STUN của B phải gửi tới đây)
    pt_a, pt_b = video_pt(seen, "VP8"), video_pt(answer, "VP8")
    print(f"  [NAT] B quảng bá {UNREACHABLE_IP}; cổng tổng đài cho B {to_b}; STUN của B từ {callee.video.getsockname()}",
          flush=True)

    # 1. Chỉ có STUN từ cổng thật: A phải tới được B.
    good = run_with_stun(callee.video, to_b, lambda: measure_video(caller, callee, to_a, pt_a, pt_b, 1))
    print(f"    A->B khi B chỉ gửi STUN: {good}/40 gói tới nơi", flush=True)
    assert good >= MIN_VIDEO_PACKETS, f"NAT: chỉ {good}/40 gói tới B (địa chỉ quảng bá không tới được)"

    # 2. B bật camera (sendrecv, địa chỉ thật): B gửi được, A nhận được; rồi B tắt (recvonly, quảng bá lại
    #    IP không tới được, re-INVITE đặt lại địa chỉ): A phải khôi phục đường tới B nhờ STUN.
    send_on = codec_video_sdp(callee, callee.video.getsockname()[1], "sendrecv", [(pt_b, "VP8/90000", None)])
    seen, answer = dialog_reinvite(call, "B", send_on, lambda o: codec_video_sdp(
        caller, caller.video.getsockname()[1], "sendrecv", [(pt_a, "VP8/90000", None)]))
    to_b = video_peer(answer)[0]
    good = measure_video(callee, caller, to_b, pt_b, pt_a, 2)
    print(f"    B->A khi B bật camera: {good}/40 gói", flush=True)
    assert good >= MIN_VIDEO_PACKETS, f"NAT: B bật camera nhưng chỉ {good}/40 gói tới A"
    off = media_address_sdp(callee, callee.video.getsockname()[1], "recvonly", [(pt_b, "VP8/90000", None)],
                            UNREACHABLE_IP)
    dialog_reinvite(call, "B", off, lambda o: codec_video_sdp(
        caller, caller.video.getsockname()[1], "sendrecv", [(pt_a, "VP8/90000", None)]))
    good = run_with_stun(callee.video, to_b, lambda: measure_video(caller, callee, to_a, pt_a, pt_b, 1))
    print(f"    A->B sau khi B tắt camera (re-INVITE đặt lại địa chỉ): {good}/40 gói", flush=True)
    assert good >= MIN_VIDEO_PACKETS, f"NAT: sau khi tắt camera chỉ {good}/40 gói tới B"

    # 3. Đang có RTP từ B thì STUN giả từ cổng khác không được đổi hướng luồng.
    dialog_reinvite(call, "B", send_on, lambda o: codec_video_sdp(
        caller, caller.video.getsockname()[1], "sendrecv", [(pt_a, "VP8/90000", None)]))
    decoy = udp_socket()
    decoy.settimeout(0.2)
    decoy_rtp = []
    stop_listen, stop_b = threading.Event(), threading.Event()

    def decoy_listen():
        while not stop_listen.is_set():
            try:
                packet = decoy.recvfrom(2048)[0]
            except (socket.timeout, OSError):
                continue
            if packet[0] & 0xC0 == 0x80:
                decoy_rtp.append(packet)

    listener = threading.Thread(target=decoy_listen, daemon=True)
    listener.start()
    b_rtp = threading.Thread(target=rtp_keepalives, args=(callee.video, to_b, pt_b, stop_b), daemon=True)
    b_rtp.start()
    try:
        good = run_with_stun(decoy, to_b, lambda: measure_video(caller, callee, to_a, pt_a, pt_b, 1))
    finally:
        stop_b.set()
        b_rtp.join()
        stop_listen.set()
        listener.join()
    print(f"    khi B đang gửi RTP, STUN giả từ cổng khác: B nhận {good}/40; cổng giả nhận {len(decoy_rtp)} gói RTP",
          flush=True)
    assert good >= MIN_VIDEO_PACKETS, f"STUN giả đã cướp luồng: B chỉ nhận {good}/40 gói"
    assert not decoy_rtp, "cổng STUN giả nhận được RTP"
    end_call(call)
    print("PASS: NAT: học địa chỉ từ STUN, khôi phục sau re-INVITE, STUN giả không cướp luồng đang chạy", flush=True)


# Đổi nguồn RTP (v0.2.5, Wi-Fi <-> 4G): SDP giữ nguyên địa chỉ, nguồn RTP thật đổi cổng.
# Asterisk phải học lại nguồn mới khi luồng cũ đã im quá 2 giây, và không được để gói giả cướp luồng đang chạy.
RECOVER_LIMIT_S = 5


def audio_sdp_on(phone, port, direction="sendrecv"):
    """SDP audio PCMA với cổng tùy chọn (dùng khi cần giữ nguyên cổng nhưng đổi nguồn gửi)."""
    lines = [
        "v=0", f"o=- 1 {next(SDP_VERSION)} IN IP4 {CLIENT_IP}", "s=LAN test", f"c=IN IP4 {CLIENT_IP}", "t=0 0",
        f"m=audio {port} RTP/AVP 8", "a=rtpmap:8 PCMA/8000", "a=ptime:20", f"a={direction}",
    ]
    return "\r\n".join([*lines, ""])


def media_sock(phone, kind):
    return phone.media if kind == "audio" else phone.video


def media_offer(phone, sock, kind, pt):
    if kind == "audio":
        return audio_sdp_on(phone, sock.getsockname()[1])
    return codec_video_sdp(phone, sock.getsockname()[1], "sendrecv", [(pt, "VP8/90000", None)])


def media_endpoint(sdp, kind):
    """Cổng tổng đài dành cho chân có SDP này (address, port)."""
    return media_peer(sdp) if kind == "audio" else video_peer(sdp)[0]


def media_pt(sdp, kind):
    return 8 if kind == "audio" else video_pt(sdp, "VP8")


def pump(sock, target, pt, mark, stop, size, step):
    """Gửi RTP giả đều đặn tới target cho tới khi stop được đặt; marker byte nhận dạng nguồn gửi."""
    seq = 0
    while not stop.is_set():
        seq += 1
        sock.sendto(struct.pack("!BBHII", 0x80, pt, seq & 0xFFFF, (seq * step) & 0xFFFFFFFF, 0x500 + mark)
                    + bytes([0x40 + mark]) * size, target)
        stop.wait(0.02)


def collect(sock, seconds, start):
    """Đếm gói RTP theo marker: {marker: [thời điểm tương đối]}; mọi PT đều được ghi, lọc ở chỗ gọi."""
    got = {}
    sock.settimeout(0.05)
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            data = sock.recvfrom(2048)[0]
        except socket.timeout:
            continue
        if len(data) > 12 and data[0] & 0xC0 == 0x80:
            got.setdefault(data[12] - 0x40, []).append((data[1] & 0x7F, time.monotonic() - start))
    sock.settimeout(8)
    return got


def run_flow(sender_sock, target, pt, mark, receiver_sock, pt_recv, seconds, kind, extra=None):
    """Bơm RTP từ sender_sock và đếm gói đúng PT/marker ở receiver_sock. Trả về danh sách thời điểm nhận."""
    stop = threading.Event()
    step = 160 if kind == "audio" else 3000
    size = 160 if kind == "audio" else 600
    start = time.monotonic()
    worker = threading.Thread(target=pump, args=(sender_sock, target, pt, mark, stop, size, step), daemon=True)
    worker.start()
    try:
        got = collect(receiver_sock, seconds, start)
    finally:
        stop.set()
        worker.join()
    if extra:
        extra(got)
    return [t for pt_seen, t in got.get(mark, []) if pt_seen == pt_recv]


def reinvite_media(call, kind, offer, forward=False):
    """Re-INVITE của A. forward=True (lần thương lượng đầu của video): chuyển tiếp cho B.
    Còn lại, khi SDP không đổi, tổng đài tự trả lời 200 (đã biết) và không chuyển cho B;
    lấy SDP từ 200 OK đó. Trả về (SDP bên nhận thấy hoặc None, SDP A nhận)."""
    if kind == "video" and forward:
        return dialog_reinvite(call, "A", offer, lambda o: media_offer(call.callee, call.callee.video, kind,
                                                                       media_pt(o, kind)))
    cseq = invite_in_dialog(call.caller, call.a_contact, call.caller.identity, call.a_to, call.call_id,
                            call.cseq["A"] + 1, offer)
    call.cseq["A"] = cseq
    status, headers, answer, _ = call.caller.response(call.call_id, f"{cseq} INVITE")
    assert status.startswith("SIP/2.0 200"), status
    remote = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    send_in_dialog(call.caller, "ACK", remote, call.caller.identity, header(headers, "to"), call.call_id, cseq, [], "")
    return None, answer


def verify_source_change(caller, callee, kind):
    """Wi-Fi -> 4G: A đổi cổng nguồn RTP, re-INVITE giữ nguyên SDP. Kiểm: phục hồi, đổi qua lại, chống gói giả."""
    call = establish(caller, callee)
    # B vẫn gửi tiếng đều như điện thoại thật (im lặng cũng là gói RTP). Không có luồng này, tổng đài
    # cắt chân tiếng của B sau rtp_timeout 20 giây (cả khi kịch bản là video), và kịch bản đổi nguồn bị hỏng.
    b_talks = threading.Event()
    threading.Thread(target=pump, args=(callee.media, call.b_rtp, 8, 6, b_talks, 160, 160), daemon=True).start()
    first = media_sock(caller, kind)
    second = udp_socket()  # nguồn mới của A (cổng khác, IP cùng máy kiểm thử)
    if kind == "video":
        for phone in (caller, callee):
            phone.video.close()
            phone.video = udp_socket()
        first = caller.video
    pt_a = 8 if kind == "audio" else 96
    seen, answer = reinvite_media(call, kind, media_offer(caller, first, kind, pt_a), forward=True)
    target = media_endpoint(answer, kind)
    pt_recv = media_pt(seen, kind) if seen else 8
    got = run_flow(first, target, pt_a, 1, media_sock(callee, kind), pt_recv, 1.5, kind)
    print(f"  [{kind}] nguồn cũ đang chạy: {len(got)}/{int(1.5 * 50)} gói tới B", flush=True)
    assert len(got) >= 30, f"{kind}: luồng nền không chạy ({len(got)} gói)"

    # 1. Đổi nguồn sang socket mới, SDP vẫn cổng cũ: phải phục hồi trong RECOVER_LIMIT_S giây.
    time.sleep(2.5)  # luồng cũ im hơn 2 giây (đúng tình huống Wi-Fi tắt)
    reinvite_media(call, kind, media_offer(caller, first, kind, pt_a))
    got = run_flow(second, target, pt_a, 2, media_sock(callee, kind), pt_recv, 12, kind)
    recovered = got[0] if got else None
    print(f"  [{kind}] đổi nguồn (SDP giữ nguyên): phục hồi sau {recovered:.2f} giây, {len(got)} gói" if got
          else f"  [{kind}] đổi nguồn (SDP giữ nguyên): KHÔNG phục hồi trong 12 giây (0 gói)", flush=True)
    assert got and recovered < RECOVER_LIMIT_S, f"{kind}: sau đổi nguồn không có hai chiều (0 gói trong 12 giây)"

    # 2. Đổi ngược về nguồn cũ (Wi-Fi trở lại).
    time.sleep(2.5)
    reinvite_media(call, kind, media_offer(caller, first, kind, pt_a))
    got = run_flow(first, target, pt_a, 3, media_sock(callee, kind), pt_recv, 12, kind)
    assert got and got[0] < RECOVER_LIMIT_S, f"{kind}: đổi ngược về nguồn cũ không phục hồi"
    print(f"  [{kind}] đổi ngược: phục hồi sau {got[0]:.2f} giây", flush=True)

    # 3. Đang chạy từ nguồn thật, gói giả từ socket khác không được cướp luồng.
    attacker = udp_socket()
    real_stop = threading.Event()
    real = threading.Thread(target=pump, args=(first, target, pt_a, 4, real_stop, 160 if kind == "audio" else 600,
                                               160 if kind == "audio" else 3000), daemon=True)
    real.start()
    time.sleep(0.3)
    attack_stop = threading.Event()
    attack = threading.Thread(target=pump, args=(attacker, target, pt_a, 5, attack_stop,
                                                 160 if kind == "audio" else 600, 160 if kind == "audio" else 3000),
                              daemon=True)
    attack.start()
    seen_marks = collect(media_sock(callee, kind), 3, time.monotonic())
    attack_stop.set(); real_stop.set(); attack.join(); real.join()
    real_n = len([1 for pt_seen, _ in seen_marks.get(4, []) if pt_seen == pt_recv])
    fake_n = len([1 for pt_seen, _ in seen_marks.get(5, []) if pt_seen == pt_recv])
    print(f"  [{kind}] gói giả chen vào khi luồng đang chạy: B nhận thật {real_n}, giả {fake_n}", flush=True)
    assert fake_n == 0, f"{kind}: gói giả cướp luồng đang chạy ({fake_n} gói)"
    assert real_n >= 60, f"{kind}: luồng thật bị gián đoạn ({real_n} gói)"
    b_talks.set()
    end_call(call)
    attacker.close()
    print(f"PASS: {kind}: đổi nguồn giữ SDP phục hồi, đổi ngược phục hồi, gói giả không cướp luồng đang chạy",
          flush=True)


def paired_udp():
    """Socket RTP (cổng p) và RTCP (cổng p+1) theo quy ước RFC 3550; tổng đài dùng p+1 khi không có rtcp-mux."""
    while True:
        rtp = udp_socket()
        rtcp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            rtcp.bind((CLIENT_IP, rtp.getsockname()[1] + 1))
        except OSError:
            rtp.close()
            rtcp.close()
            continue
        rtcp.settimeout(8)
        return rtp, rtcp


def rtcp_rr(sender_ssrc):
    """RR rỗng (PT 201) đứng đầu gói ghép. Asterisk chỉ nhận RTCP ghép bắt đầu bằng SR hoặc RR (RFC 3550)."""
    return struct.pack("!BBHI", 0x80, 201, 1, sender_ssrc)


def rtcp_pli(sender_ssrc, media_ssrc):
    """RTCP PSFB PLI (PT 206, FMT 1) trong gói ghép: yêu cầu khung khóa."""
    return rtcp_rr(sender_ssrc) + struct.pack("!BBHII", 0x81, 206, 2, sender_ssrc, media_ssrc)


def rtcp_fir(sender_ssrc, target_ssrc, seq):
    """RTCP FIR (PT 206, FMT 4, RFC 5104) trong gói ghép, một mục FCI mang SSRC đích."""
    return rtcp_rr(sender_ssrc) + struct.pack("!BBHIIII", 0x84, 206, 4, sender_ssrc, 0, target_ssrc, seq << 24)


def collect_rtcp(sock, seconds):
    """Đếm mọi bản ghi RTCP trong seconds giây, kể cả trong gói ghép.

    Trả về danh sách (PT, FMT, SSRC trong FCI của FIR hoặc None) theo thứ tự nhận.
    """
    got = []
    sock.settimeout(0.05)
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            data = sock.recvfrom(2048)[0]
        except socket.timeout:
            continue
        pos = 0
        while pos + 4 <= len(data) and data[pos] >> 6 == 2:
            length = (struct.unpack("!H", data[pos + 2:pos + 4])[0] + 1) * 4
            pt, fmt = data[pos + 1], data[pos] & 0x1F
            fci = None
            if pt == 206 and fmt == 4 and pos + 16 <= len(data):
                fci = struct.unpack("!I", data[pos + 12:pos + 16])[0]
            got.append((pt, fmt, fci))
            pos += length
    sock.settimeout(8)
    return got


KEYFRAME_SECONDS = 1.5   # > 1 giây: giới hạn FIR của tổng đài là một lần mỗi giây cho mỗi luồng
SSRC_A, SSRC_B = 0x101, 0x102


def fir_for(got, ssrc):
    """Số FIR có SSRC đích đúng ssrc."""
    return sum(1 for pt, fmt, fci in got if (pt, fmt) == (206, 4) and fci == ssrc)


def verify_keyframe_request(caller, callee):
    """Yêu cầu khung khóa qua tổng đài (H.264, RTP/AVP không SRTP).

    Khẳng định: SIP INFO picture_fast_update từ A làm B nhận FIR có SSRC của B; PLI và FIR từ B
    làm A nhận FIR có SSRC của A; một loạt PLI dồn dập chỉ sinh một FIR mỗi giây.
    """
    call = establish(caller, callee)
    caller.video, caller_rtcp = paired_udp()
    callee.video, callee_rtcp = paired_udp()
    offer = codec_video_sdp(caller, caller.video.getsockname()[1], "sendrecv", [(101, "H264/90000", H264_FMTP)])
    seen, answer = dialog_reinvite(call, "A", offer, h264_answer(callee, "sendrecv"))
    to_a, to_b = video_peer(answer)[0], video_peer(seen)[0]   # cổng RTP tổng đài dành cho A và B
    pt_a, pt_b = video_pt(answer, "H264"), video_pt(seen, "H264")
    # Hai chiều có hình trước; RTP của mỗi máy là nguồn để tổng đài học SSRC (themssrc) của máy đó.
    good_a = measure_video(caller, callee, to_a, pt_a, pt_b, 1)
    good_b = measure_video(callee, caller, to_b, pt_b, pt_a, 2)
    print(f"  [khung khóa] H.264 có hình trước khi yêu cầu: A->B {good_a}/40, B->A {good_b}/40", flush=True)
    assert good_a >= MIN_VIDEO_PACKETS and good_b >= MIN_VIDEO_PACKETS, "chưa có hình hai chiều trước khi đo"

    # 1. SIP INFO picture_fast_update từ A: tổng đài trả 200, không chuyển INFO, gửi FIR cho B.
    body = ('<?xml version="1.0" encoding="utf-8" ?><media_control><vc_primitive><to_encoder>'
            '<picture_fast_update/></to_encoder></vc_primitive></media_control>')
    cseq = call.cseq["A"] + 1
    call.cseq["A"] = cseq
    send_in_dialog(caller, "INFO", call.a_contact, caller.identity, call.a_to, call.call_id, cseq,
                   ["Content-Type: application/media_control+xml"], body)
    status, _, _, _ = caller.response(call.call_id, f"{cseq} INFO")
    assert status.startswith("SIP/2.0 200"), f"INFO: tổng đài trả {status}"
    assert wait_for(callee, lambda first, _: first.startswith("INFO "), 1) is None, "tổng đài chuyển INFO cho B"
    got = collect_rtcp(callee_rtcp, KEYFRAME_SECONDS)
    assert fir_for(got, SSRC_B) >= 1, f"INFO A: B không nhận FIR với SSRC {SSRC_B:#x}: {got}"
    print(f"  [INFO A] tổng đài 200 OK; B nhận FIR đúng SSRC: {fir_for(got, SSRC_B)} lần", flush=True)

    # 2. PLI từ B (gửi tới cổng RTCP của tổng đài dành cho B) -> A nhận FIR có SSRC của A.
    callee_rtcp.sendto(rtcp_pli(SSRC_B, SSRC_A), (to_b[0], to_b[1] + 1))
    got = collect_rtcp(caller_rtcp, KEYFRAME_SECONDS)
    assert fir_for(got, SSRC_A) >= 1, f"PLI B: A không nhận FIR với SSRC {SSRC_A:#x}: {got}"
    print(f"  [PLI B] A nhận FIR đúng SSRC: {fir_for(got, SSRC_A)} lần", flush=True)

    # 3. FIR từ B -> A.
    callee_rtcp.sendto(rtcp_fir(SSRC_B, SSRC_A, 1), (to_b[0], to_b[1] + 1))
    got = collect_rtcp(caller_rtcp, KEYFRAME_SECONDS)
    assert fir_for(got, SSRC_A) >= 1, f"FIR B: A không nhận FIR với SSRC {SSRC_A:#x}: {got}"
    print(f"  [FIR B] A nhận FIR đúng SSRC: {fir_for(got, SSRC_A)} lần", flush=True)

    # 4. Loạt PLI dồn dập (5 gói trong 0,25 giây) chỉ được sinh ra một FIR.
    for _ in range(5):
        callee_rtcp.sendto(rtcp_pli(SSRC_B, SSRC_A), (to_b[0], to_b[1] + 1))
        time.sleep(0.05)
    got = collect_rtcp(caller_rtcp, KEYFRAME_SECONDS)
    burst = fir_for(got, SSRC_A)
    print(f"  [PLI dồn dập] 5 PLI -> {burst} FIR tới A (tối đa 1 mỗi giây)", flush=True)
    assert burst == 1, f"PLI dồn dập sinh {burst} FIR, phải là 1"
    end_call(call)
    print("PASS: khung khóa: INFO, PLI, FIR đi được qua tổng đài đúng SSRC; PLI dồn dập bị giới hạn 1 FIR/giây",
          flush=True)


def verify_message(caller, callee):
    """Tin trong hội thoại sau khi đã nâng video; bên nhận từ chối 415 thì cuộc gọi vẫn sống."""
    call = establish(caller, callee)
    seen, answer = dialog_reinvite(call, "A", av_sdp(caller, caller.video.getsockname()[1], "sendrecv"),
                                   reply_with(callee, "sendrecv"))
    assert video_peer(answer) is not None, "không nâng được video để kiểm tra tin nhắn"
    assert message_in_dialog(call, "A", 200) == "SIP/2.0 202 Accepted"
    assert message_in_dialog(call, "B", 200) == "SIP/2.0 202 Accepted"
    print("PASS: tin trong hội thoại sau re-INVITE video đi hai chiều, nguyên Content-Type và thân", flush=True)
    status = message_in_dialog(call, "B", 415)
    print(f"  bên nhận từ chối 415: người gửi nhận {status}", flush=True)
    end_call(call)
    print("PASS: bên nhận từ chối tin, cuộc gọi vẫn kết thúc bình thường bằng BYE", flush=True)
    message_outside_dialog(caller, callee)


def verify_video(caller, callee):
    run_policy(caller, callee, "asym")
    run_reject(caller, callee)
    run_policy(caller, callee, "sendrecv")



def verify_direct_call_sends_no_cancel(caller, callee, push_file):
    """Máy không có token gọi SIP thẳng: không đánh thức, không hủy Push."""
    before = [push_file.read_text(), push_file.with_name("cancel").read_text()]
    call(caller, callee)
    time.sleep(1)
    assert [push_file.read_text(), push_file.with_name("cancel").read_text()] == before


def send_chat(caller, callee, body, extra=()):
    """Gửi một SIP MESSAGE ngoài hội thoại (có Digest), extra là các header thêm."""
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    call_id = token()
    headers = ["Content-Type: text/plain", *extra]
    caller.request("MESSAGE", uri, target, call_id, 1, headers, body)
    status, response, _, _ = caller.response(call_id, "1 MESSAGE")
    assert status.startswith("SIP/2.0 401"), status
    auth = digest(header(response, "www-authenticate"), "MESSAGE", uri, caller.number, caller.password)
    caller.request("MESSAGE", uri, target, call_id, 2, [*headers, auth], body)
    status, _, _, _ = caller.response(call_id, "2 MESSAGE")
    assert status.startswith(("SIP/2.0 202", "SIP/2.0 200")), status


def verify_chat(caller, callee, receipt):
    """Tin và mã tin tới AGI; mã thiếu hoặc sai dạng thì rỗng, nội dung header không chạy trong dialplan."""
    good = "0123456789abcdef" * 2
    name = "X-VoIP-Chat-ID"
    cases = [
        ("có mã", [f"{name}: {good}"], good),
        ("thiếu mã", [], ""),    # ngay sau tin có mã: không được dùng lại mã cũ
        ("tên chữ thường", [f"{name.lower()}: {good}"], good),
        ("mã rỗng", [f"{name}:"], ""),
        ("chữ hoa", [f"{name}: {good.upper()}"], ""),
        ("thiếu một ký tự", [f"{name}: {good[1:]}"], ""),
        ("thừa một ký tự", [f"{name}: {good}0"], ""),
        ("ký tự lạ xen giữa", [f"{name}: {good[:16]}-{good[16:]}"], ""),
        ("dấu nháy", [f'{name}: "{good}"'], ""),
        ("chèn ứng dụng", [f"{name}: {good}):Set(VOIP_CHAT_BODY=eA=="], ""),
        ("cắt chuỗi", [f"{name}: {good}):0:32"], ""),
        ("chèn biến", [f"{name}: ${{EXTEN}}$[1+1],{good}"], ""),
    ]
    def check(label, body, extra, expected, received=None):
        send_chat(caller, callee, body, extra)
        wanted = [caller.number, callee.number, received or body, expected]
        deadline = time.monotonic() + 8
        got = None
        while got != wanted and time.monotonic() < deadline:
            time.sleep(0.05)
            got = json.loads(receipt.read_text()) if receipt.exists() else None
        assert got == wanted, (label, got)

    for label, extra, expected in cases:
        # Nội dung khác nhau để không nhận nhầm bản ghi cũ.
        check(label, f"Chào cả nhà! ({label})", extra, expected)

    # Thân tin phải tới AGI đúng từng byte và không được dialplan thực thi.
    executed = receipt.with_name("chat-executed")
    bodies = [
        "vui :) hẹn 8:30 nhé", "a)b:c", "):0:3", ")", "(((", ")))):::", "a:b:c",
        "📎 anh).jpg (2,3 MB). Cập nhật ứng dụng để nhận tệp.\n#cgd-file:1:eyJpZCI6IjAxIn0",
        """( ) : , ; " ' \\ $ { } [ ] % # & = | ? ! ~ ^ * < > @ `""",
        "  đầu dòng\n\tthụt lề\r\n\r\ncuối 👨‍👩‍👧 ❤️ ",
        "~0 ~1 ~~1 ~) )~ ~", "có sẵn \x01\x02\x1a\x1b\x7f ký tự điều khiển)\x01:",
        "\\n \\x29 \\, \\) \\", '"có nháy"', "=x", "${EXTEN}", "$[1+1]", "}${EXTEN}", "${", "$[",
        "${SHELL(touch /data/chat-executed)}", "):${SHELL(touch /data/chat-executed)}",
        "x)},1):System(touch /data/chat-executed)", "$[${SHELL(touch /data/chat-executed)}]",
        "a" * 1000, ")" * 1000, "~" * 1000, "):" * 500, "ế" * 333 + "x", "👍" * 250,
    ]
    for body in bodies:
        assert len(body.encode()) <= 1000
        check(ascii(body[:60]), body, [f"{name}: {good}"], good)
    # Asterisk (res_pjsip_messaging) tự bỏ dấu xuống dòng ở cuối thân, trước khi vào dialplan.
    check("xuống dòng cuối", "hai dòng):\n cuối \r\n\n", [], "", "hai dòng):\n cuối ")
    assert not executed.exists(), "Nội dung tin bị dialplan thực thi"
    print("PASS: SIP MESSAGE authenticates and routes Unicode text to the correct extensions")
    print(f"PASS: {len(bodies)} thân tin đặc biệt tới 1000 byte đi đúng từng byte, không bị thực thi")
    print("PASS: mã tin X-VoIP-Chat-ID hợp lệ tới AGI; thiếu, sai dạng hoặc chèn lệnh thì mã rỗng")


def main():
    caller = Phone(CALLER)
    callee = Phone(CALLEE)
    hassio_check.check_isolation(SERVER_IP)
    assert hassio_check.states()["101"] == (False, "unavailable")
    caller.register(password="incorrect_test_password", expected=401)
    caller.register()
    push_file = os.environ.get("VOIP_TEST_PUSH_FILE")
    if push_file:
        verify_chat(caller, callee, Path(push_file).with_name("chat"))
        call(caller, callee, Path(push_file), never_register=True)
        print("PASS: máy nhận không đăng ký thì máy gọi không có 180, hết 60 giây nhận 480 và hủy Push")
        call(caller, callee, Path(push_file), cancel_before_answer=True)
        print("PASS: bỏ cuộc gọi khi chưa nghe gửi hủy Push đúng mã")
        call(caller, callee, Path(push_file))
        print("PASS: đợi thiết bị đăng ký sau Push, đối chiếu mã cuộc gọi, RTP hai chiều")
        print("PASS: thêm/xóa máy lẻ qua web khi đang gọi không làm rớt cuộc gọi")
        verify_direct_call_sends_no_cancel(callee, caller, Path(push_file))
    else:
        callee.register()
        call(caller, callee)
        print("PASS: danh bạ hỏng, máy lẻ SIP thường vẫn gọi được" if hassio_check.LINKED
              else "PASS: không liên thông, gọi SIP thẳng không qua AGI")
        hassio_check.wait_states(n101="idle", n102="idle")
        call(callee, caller)
        hassio_check.wait_states(n101="idle", n102="idle")
        verify_codecs(caller, callee)
        verify_video(caller, callee)
        verify_message(caller, callee)
        verify_h264(caller, callee)
        verify_nat_stun(caller, callee)
        verify_source_change(caller, callee, "audio")
        verify_source_change(caller, callee, "video")
        verify_keyframe_request(caller, callee)
        legacy_offer_probe(caller, callee)
    hassio_check.wait_states(n101="idle", n102="idle")
    call(callee, caller, decline=True)
    print("PASS: SIP 603 kết thúc cuộc gọi phía máy gọi")
    hassio_check.wait_states(n101="idle", n102="idle", n103="unavailable")
    print("PASS: trạng thái busy/idle/unavailable đúng ở mọi đường kết thúc; 8098/8200 kín với LAN")
    if push_file:
        time.sleep(1)
        hassio_check.check_history()
        print("PASS: lịch sử cuộc gọi trên web quản trị")
    caller.register(expiry=0)
    callee.register(expiry=0)
    print("PASS: Digest, hai chiều gọi, RTP PCMU hai chiều, hủy đăng ký")


if __name__ == "__main__":
    main()
