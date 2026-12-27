"""Kiểm thử cuộc gọi treo: máy gọi biến mất không gửi BYE.

Tổng đài phải cúp cuộc gọi khi RTP của máy đó ngừng (rtp_timeout), nhả khóa voip-line, để máy
khác gọi được. Trước đó kiểm tra đối chứng: giữ máy lâu hơn thời gian chờ RTP không được làm rớt cuộc gọi.
"""

import re
import struct
import sys
import time

import sip_lan as lan
from sip_lan import (CALLEE, CALLER, CLIENT_IP, SERVER, SERVER_IP, Phone, codec_sdp, digest, header,
                     media_peer, receive, send, token, udp_socket, wait_for)


# Thời gian tối đa chờ tổng đài cúp cuộc gọi sau khi máy gọi biến mất. Sản phẩm dùng rtp_timeout 20 giây.
STALE_LIMIT = 100
# Tổng đài cắt sau 20 giây không tiếng; cắt sớm hơn 15 giây là lỗi.
MIN_HANGUP_SECONDS = 15


def establish(caller, callee):
    """Cuộc gọi PCMA không video, trả về (call_id, contact của máy gọi, To, SDP tổng đài gửi máy nhận)."""
    caller.media = udp_socket()
    callee.media = udp_socket()
    call_id = token()
    uri = f"sip:{callee.number}@{SERVER_IP}"
    target = f"<{uri}>"
    extra = ["Content-Type: application/sdp"]
    body = codec_sdp(caller, ["PCMA"])
    branch = caller.request("INVITE", uri, target, call_id, 1, extra, body)
    status, headers, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, header(headers, "to"), call_id, 1, branch=branch)
    auth = digest(header(headers, "www-authenticate"), "INVITE", uri, caller.number, caller.password)
    caller.request("INVITE", uri, target, call_id, 2, [*extra, auth], body)
    _, incoming, offer, peer = receive(callee, lambda first, _: first.startswith("INVITE "))
    answer_headers = [f"Via: {value}" for value in incoming["via"]]
    answer_headers += [
        f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')};tag={token()}",
        f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    send(callee.signaling, peer, "SIP/2.0 200 OK", answer_headers, codec_sdp(callee, ["PCMA"]))
    status, headers, _, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), status
    contact = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    caller.request("ACK", contact, header(headers, "to"), call_id, 2)
    receive(callee, lambda first, _: first.startswith("ACK "))
    return call_id, contact, header(headers, "to"), offer


def keep_talking_until_bye(callee, rtp_peer):
    """Máy nhận vẫn nói (gửi RTP mỗi 20 ms) và chờ BYE của tổng đài. Trả về số giây đến BYE, None nếu không có."""
    started = time.monotonic()
    seq = 0
    while time.monotonic() - started < STALE_LIMIT:
        seq += 1
        callee.media.sendto(struct.pack("!BBHII", 0x80, 8, seq, seq * 160, 2) + b"\xf0" * 160, rtp_peer)
        found = wait_for(callee, lambda first, _: first.startswith("BYE "), 0.02)
        if found is not None:
            _, bye, _, endpoint = found
            reply = [f"Via: {value}" for value in bye["via"]]
            reply += [f"{title}: {header(bye, name)}" for name, title in
                      (("from", "From"), ("to", "To"), ("call-id", "Call-ID"), ("cseq", "CSeq"))]
            send(callee.signaling, endpoint, "SIP/2.0 200 OK", reply)
            return time.monotonic() - started
    return None


def stale_scenario(caller_number_phone, callee, target_phone):
    """A gọi B, đàm thoại, A biến mất không BYE; tổng đài phải cúp, rồi A (máy mới) gọi C được."""
    call_id, contact, to, offer = establish(caller_number_phone, callee)
    print(f"  A ({CALLER}) đang đàm thoại với B, A biến mất không gửi BYE", flush=True)
    caller_number_phone.signaling.close()
    caller_number_phone.media.close()
    elapsed = keep_talking_until_bye(callee, media_peer(offer))
    if elapsed is None:
        raise AssertionError(f"tổng đài không cúp cuộc gọi sau {STALE_LIMIT} giây khi A biến mất")
    print(f"  tổng đài cúp cuộc gọi sau {elapsed:.1f} giây (B nhận BYE)", flush=True)
    assert elapsed > MIN_HANGUP_SECONDS, f"cúp quá sớm: {elapsed:.1f} giây"
    fresh = Phone(CALLER)
    fresh.register()
    call(fresh, target_phone)
    print("PASS: máy gọi biến mất không BYE: tổng đài cúp cuộc gọi, khóa được nhả, máy khác gọi được", flush=True)


def call(caller, callee):
    lan.call(caller, callee)


def hold_control(caller, callee):
    """Đối chứng: giữ máy lâu hơn thời gian chờ RTP không được làm rớt cuộc gọi."""
    lan.HOLD_SECONDS = 75
    lan.codec_call(caller, callee, ("PCMA",), ("PCMA",), hold=True)
    print("PASS: giữ máy 75 giây (máy giữ im lặng, máy kia vẫn nói) không bị cắt", flush=True)


def main():
    first = Phone(CALLER)
    callee = Phone(CALLEE)
    target = Phone("103")
    for phone in (first, callee, target):
        phone.register()
    hold_control(first, callee)
    second = Phone(CALLER)
    second.register()
    stale_scenario(second, callee, target)


if __name__ == "__main__":
    main()
