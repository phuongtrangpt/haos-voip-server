"""Kiểm thử thời gian chờ RTP của tổng đài: rtp_timeout=20, chỉ luồng TIẾNG được tính.

Bốn ca, chạy lần lượt trên cùng tổng đài (dải IP cố định, chỉ có 101 và 102 trong ca này):
  a) hình im 30 giây khi tiếng vẫn chạy hai chiều: không cắt cuộc gọi;
  b) mất tiếng cả hai phía: cả hai nhận BYE trong khoảng 19–23 giây, khóa voip-line được nhả
     (gọi lại được ngay);
  c) mất tiếng 14 giây rồi có lại: không cắt, tiếng nối lại;
  d) giữ máy 25 giây (máy giữ im lặng): không cắt, vì thời gian chờ khi giữ máy là 600 giây.

Chạy: python3 /tests/sip_rtp_timeout.py <IP tổng đài> <IP máy giả>
Không in mật khẩu; chỉ in số đo và kết quả.
"""

import queue
import re
import struct
import time

import sip_lan as lan
from sip_lan import CALLEE, CALLER, Call, Phone, av_sdp, codec_sdp

# Khoảng cho phép của ca b: tổng đài cắt 20 giây sau gói tiếng cuối, cộng sai số lịch hẹn giờ.
BYE_WINDOW = (19.0, 23.0)
PCMA = 8
FRAME = 0.02


def set_nonblocking(*socks):
    for sock in socks:
        sock.setblocking(False)


def drain(sock):
    """Đọc hết gói RTP đang chờ, trả về số gói."""
    count = 0
    while True:
        try:
            sock.recvfrom(2048)
        except BlockingIOError:
            return count
        count += 1


def poll_bye(phone):
    """Trả 200 OK cho mọi BYE đang chờ trong hộp thư (không chặn). Trả về thời điểm nhận BYE hoặc None."""
    found = None
    while True:
        try:
            data, peer = phone.inbox.get_nowait()
        except queue.Empty:
            return found
        if not data.startswith(b"BYE "):
            continue
        head = data.decode(errors="replace").partition("\r\n\r\n")[0].split("\r\n")
        headers = {}
        for line in head[1:]:
            name, _, value = line.partition(":")
            headers.setdefault(name.strip().lower(), []).append(value.strip())
        reply = [f"Via: {value}" for value in headers["via"]]
        reply += [f"{title}: {headers[name][0]}" for name, title in
                  (("from", "From"), ("to", "To"), ("call-id", "Call-ID"), ("cseq", "CSeq"))]
        lan.send(phone.signaling, peer, "SIP/2.0 200 OK", reply)
        found = found or time.monotonic()


def establish(caller, callee, video):
    """Cuộc gọi 101 → 102: PCMA, và thêm một luồng video (không gửi gói) khi video=True.

    Trả về (Call, địa chỉ RTP tổng đài cho máy gọi, địa chỉ RTP tổng đài cho máy nhận)."""
    for phone in (caller, callee):
        for sock in (phone.media, phone.video):
            if sock is not None:
                sock.close()
        phone.media = lan.udp_socket()
        phone.video = lan.udp_socket()
    call_id = lan.token()
    uri = f"sip:{callee.number}@{lan.SERVER_IP}"
    target = f"<{uri}>"
    extra = ["Content-Type: application/sdp"]
    offer = av_sdp(caller, caller.video.getsockname()[1]) if video else codec_sdp(caller, ["PCMA"])
    branch = caller.request("INVITE", uri, target, call_id, 1, extra, offer)
    status, headers, _, _ = caller.response(call_id, "1 INVITE")
    assert status.startswith("SIP/2.0 401"), status
    caller.request("ACK", uri, lan.header(headers, "to"), call_id, 1, branch=branch)
    auth = lan.digest(lan.header(headers, "www-authenticate"), "INVITE", uri, caller.number, caller.password)
    caller.request("INVITE", uri, target, call_id, 2, [*extra, auth], offer)
    _, incoming, invite_sdp, peer = lan.receive(callee, lambda first, _: first.startswith("INVITE "))
    assert ("m=video" in invite_sdp) == video, invite_sdp
    b_tag = lan.token()
    answer = av_sdp(callee, callee.video.getsockname()[1]) if video else codec_sdp(callee, ["PCMA"])
    reply = [f"Via: {value}" for value in incoming["via"]]
    reply += [
        f"From: {lan.header(incoming, 'from')}", f"To: {lan.header(incoming, 'to')};tag={b_tag}",
        f"Call-ID: {lan.header(incoming, 'call-id')}", f"CSeq: {lan.header(incoming, 'cseq')}",
        f"Contact: <{callee.contact}>", *extra,
    ]
    lan.send(callee.signaling, peer, "SIP/2.0 200 OK", reply, answer)
    status, headers, server_sdp, _ = caller.response(call_id, "2 INVITE")
    assert status.startswith("SIP/2.0 200"), status
    a_contact = re.search(r"<([^>]+)>", lan.header(headers, "contact"))[1]
    a_to = lan.header(headers, "to")
    caller.request("ACK", a_contact, a_to, call_id, 2)
    lan.receive(callee, lambda first, _: first.startswith("ACK "))
    b_remote = re.search(r"<([^>]+)>", lan.header(incoming, "contact"))[1]
    call = Call(caller, callee, call_id, a_contact, a_to, b_tag, b_remote, lan.header(incoming, "from"))
    return call, lan.media_peer(server_sdp), lan.media_peer(invite_sdp)


def talk(call, server_rtp, seconds, a_talks, b_talks, stop_when_both_bye=False):
    """Trong `seconds` giây: máy nào có cờ talks thì gửi RTP tiếng mỗi 20 ms; đếm gói tiếng tới
    và ghi lại lúc nhận BYE (tính bằng giây kể từ lúc bắt đầu). Trả về {"bye": {...}, "got": {...}}."""
    a, b = call.caller, call.callee
    set_nonblocking(a.media, b.media)
    start = time.monotonic()
    bye = {"A": None, "B": None}
    got = {"A": 0, "B": 0}
    seq = {"A": 0, "B": 0}
    tick = start
    while time.monotonic() - start < seconds:
        if stop_when_both_bye and all(value is not None for value in bye.values()):
            break
        for key, phone, talks in (("A", a, a_talks), ("B", b, b_talks)):
            if talks:
                seq[key] += 1
                ssrc = 1 if key == "A" else 2
                packet = struct.pack("!BBHII", 0x80, PCMA, seq[key], seq[key] * 160, ssrc)
                phone.media.sendto(packet + b"\xd5" * 160, server_rtp[key])
        got["A"] += drain(a.media)
        got["B"] += drain(b.media)
        for key, phone in (("A", a), ("B", b)):
            heard = poll_bye(phone)
            if heard is not None and bye[key] is None:
                bye[key] = heard - start
        tick += FRAME
        time.sleep(max(0.0, tick - time.monotonic()))
    return {"bye": bye, "got": got}


def hangup_check(result, label):
    """Ca đứng yên: không BYE nào, cả hai bên vẫn nhận tiếng."""
    assert all(value is None for value in result["bye"].values()), f"{label}: tổng đài cắt sớm {result['bye']}"


def case_a(caller, callee):
    """Hình im 30 giây, tiếng chạy: không cắt."""
    call, a_rtp, b_rtp = establish(caller, callee, video=True)
    result = talk(call, {"A": a_rtp, "B": b_rtp}, 30, True, True)
    hangup_check(result, "a")
    # 30 giây ở 50 gói/giây; yêu cầu mỗi bên nhận ít nhất 1000 gói tiếng (cho phép mất gói).
    assert result["got"]["A"] >= 1000 and result["got"]["B"] >= 1000, result["got"]
    lan.end_call(call)
    print(f"PASS a) hình im 30 giây, tiếng chạy: không cắt; gói tiếng nhận A={result['got']['A']} "
          f"B={result['got']['B']}", flush=True)


def case_b(caller, callee):
    """Mất tiếng cả hai phía: cả hai nhận BYE trong 19–23 giây; khóa được nhả."""
    call, a_rtp, b_rtp = establish(caller, callee, video=False)
    server_rtp = {"A": a_rtp, "B": b_rtp}
    talk(call, server_rtp, 3, True, True)
    result = talk(call, server_rtp, 30, False, False, stop_when_both_bye=True)
    bye_a, bye_b = result["bye"]["A"], result["bye"]["B"]
    assert bye_a is not None and bye_b is not None, f"b) thiếu BYE: {result['bye']}"
    for label, value in (("A", bye_a), ("B", bye_b)):
        assert BYE_WINDOW[0] <= value <= BYE_WINDOW[1], f"b) BYE {label} sau {value:.1f} giây, ngoài khoảng {BYE_WINDOW}"
    # Khóa voip-line phải được nhả: cuộc gọi mới đến cùng máy gọi phải vào được ngay.
    retry_started = time.monotonic()
    again, a2, b2 = establish(caller, callee, video=False)
    retry = time.monotonic() - retry_started
    talk(again, {"A": a2, "B": b2}, 2, True, True)
    lan.end_call(again)
    print(f"PASS b) mất tiếng: BYE A={bye_a:.1f} s, B={bye_b:.1f} s kể từ lúc cả hai im; "
          f"thiết lập cuộc gọi mới xong sau {retry:.1f} giây (khóa đã nhả)", flush=True)


def case_c(caller, callee):
    """Mất tiếng 14 giây rồi có lại: không cắt, tiếng nối lại."""
    call, a_rtp, b_rtp = establish(caller, callee, video=False)
    server_rtp = {"A": a_rtp, "B": b_rtp}
    talk(call, server_rtp, 3, True, True)
    quiet = talk(call, server_rtp, 14, False, False)
    hangup_check(quiet, "c im")
    resumed = talk(call, server_rtp, 10, True, True)
    hangup_check(resumed, "c nối lại")
    # 10 giây ở 50 gói/giây; yêu cầu mỗi bên nhận ít nhất 300 gói sau khi nối lại.
    assert resumed["got"]["A"] >= 300 and resumed["got"]["B"] >= 300, resumed["got"]
    lan.end_call(call)
    print(f"PASS c) im 14 giây rồi có lại: không cắt; gói sau khi nối lại A={resumed['got']['A']} "
          f"B={resumed['got']['B']}", flush=True)


def case_d(caller, callee):
    """Giữ máy 25 giây (máy giữ im lặng): không cắt."""
    lan.HOLD_SECONDS = 25
    lan.codec_call(caller, callee, ("PCMA",), ("PCMA",), hold=True)
    print("PASS d) giữ máy 25 giây: không cắt", flush=True)


def main():
    caller, callee = Phone(CALLER), Phone(CALLEE)
    for phone in (caller, callee):
        phone.register()
    case_a(caller, callee)
    case_b(caller, callee)
    case_c(caller, callee)
    case_d(caller, callee)
    print("PASS: rtp_timeout 20 giây chỉ tính luồng tiếng; hình im không cắt, mất tiếng cắt đúng hạn", flush=True)


if __name__ == "__main__":
    main()
