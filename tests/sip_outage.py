"""Kiểm thử đứt mạng giữa cuộc gọi: tin trong hội thoại khi địa chỉ cũ của máy A không còn trả lời.

Kịch bản thật (đo trên máy thật, tổng đài 0.2.7): máy A đổi mạng giữa cuộc gọi. Địa chỉ cũ của A
im lặng (không có lỗi, không có ICMP), A đăng ký lại và re-INVITE từ địa chỉ mới trong vài giây.
Trong lúc đứt, máy B gửi tin trong hội thoại (MESSAGE trần hình) mà tổng đài phải chuyển tới A.
Giao dịch đó treo tới Timer F (32 giây) rồi nhận 408 nội bộ; pjsip coi hộp thoại đã chết và gửi
BYE Reason 408. Cuộc gọi phải còn sau khi A đã đổi địa chỉ.

Các ca (chạy lần lượt trên cùng tổng đài, số máy 101 và 102):
  msg)      B gửi MESSAGE trong hội thoại lúc A đứt; A đổi địa chỉ, RTP chạy tiếp; không BYE tới ai.
  info)     như trên nhưng B gửi INFO (đối chứng: tổng đài không chuyển INFO của B cho A).
  481)      A còn sống và trả 481 cho MESSAGE được chuyển tới: cuộc gọi PHẢI kết thúc (đối chứng).
  reinvite) SIP của A im lặng nhưng RTP của A vẫn chạy; B gửi re-INVITE thêm video, tổng đài chuyển cho
            A; 408 của re-INVITE phải vẫn kết thúc cuộc gọi (đối chứng, cùng thời điểm trên bản gốc và bản vá).

Chạy: python3 /tests/sip_outage.py <IP tổng đài> <IP máy giả> [ca...]
Không in mật khẩu; chỉ in thời điểm và kết quả.
"""

import queue
import re
import socket
import struct
import sys
import threading
import time

# sip_lan chỉ nhận đúng hai đối số (IP tổng đài, IP máy giả). Tên các ca đứng sau được tách ra trước khi nạp.
CASES_REQUESTED = sys.argv[3:]
del sys.argv[3:]

import sip_lan as lan
from sip_lan import CALLEE, CALLER, Phone, SERVER_IP, av_sdp, codec_sdp, header, send
import sip_rtp_timeout as rt

# Mốc thời gian (giây) tính từ lúc A đứt.
MESSAGE_AT = 1
REREGISTER_AT = 5
OBSERVE_UNTIL = 45
# Cửa sổ kiểm tra RTP: sau khi A đã đổi địa chỉ và re-INVITE xong.
RTP_WINDOW = (7, OBSERVE_UNTIL)
# Ca đối chứng 408 của re-INVITE: tổng đài gửi BYE Reason 408 tới A sau Timer B (≈ 32 giây). Máy B chỉ nhận
# BYE sau khi giao dịch BYE tới A (không ai trả lời) hết Timer F (≈ 32 giây nữa): khoảng 65 giây.
REINVITE_BYE_WINDOW = (30.0, 75.0)
MIN_PACKETS = 1000        # 50 gói/giây trong ~38 giây, cho phép mất gói
MAX_GAP = 3.0             # khoảng im RTP tối đa cho phép trong cửa sổ kiểm tra
PICTURE_FAST_UPDATE = (
    '<?xml version="1.0" encoding="utf-8" ?>\r\n <media_control>\r\n  <vc_primitive>\r\n'
    "   <to_encoder>\r\n    <picture_fast_update/>\r\n   </to_encoder>\r\n  </vc_primitive>\r\n"
    " </media_control>\r\n"
)


class Leg:
    """Một chân RTP: bơm tiếng PCMA tới `target` qua `sock` và ghi thời điểm mọi gói tiếng nhận được.

    `sock` có thể được thay (máy A đổi địa chỉ). Khi `talking` tắt thì không gửi gói nào."""

    def __init__(self, mark):
        self.mark = mark
        self.sock = None
        self.target = None
        self.talking = threading.Event()
        self.stop = threading.Event()
        self.heard = []
        self.thread = threading.Thread(target=self._run, daemon=True)

    def _run(self):
        seq = 0
        next_send = time.monotonic()
        current = None
        while not self.stop.is_set():
            sock = self.sock
            if sock is None:
                current = None
                time.sleep(0.005)
                continue
            if sock is not current:
                # udp_socket() đặt timeout 8 giây; luồng này phải đọc không chặn.
                sock.setblocking(False)
                current = sock
            try:
                now = time.monotonic()
                if self.talking.is_set() and self.target and now >= next_send:
                    seq += 1
                    packet = struct.pack("!BBHII", 0x80, 8, seq & 0xFFFF, (seq * 160) & 0xFFFFFFFF,
                                         0x500 + self.mark) + b"\xd5" * 160
                    sock.sendto(packet, self.target)
                    next_send = max(next_send + 0.02, now - 0.1)
                while True:
                    try:
                        data = sock.recv(2048)
                    except (BlockingIOError, socket.timeout):
                        break
                    if len(data) > 12 and data[1] & 0x7F == 8:
                        self.heard.append(time.monotonic())
            except OSError:
                # Socket vừa bị đóng khi đổi địa chỉ; lần lặp sau dùng socket mới.
                pass
            time.sleep(0.002)

    def window_gap(self, start, end):
        """Trả về (số gói, khoảng im lớn nhất) trong cửa sổ [start, end] (đều là thời điểm monotonic)."""
        times = [t for t in self.heard if start <= t <= end]
        marks = [start] + times + [end]
        gap = max(b - a for a, b in zip(marks, marks[1:]))
        return len(times), gap


def wait_bye(phone, t0, seconds):
    """Chờ BYE trong hộp thư máy `phone`, trả 200 OK. Trả về (giây kể từ t0, các header) hoặc (None, None)."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            data, peer = phone.inbox.get(timeout=0.05)
        except queue.Empty:
            continue
        if not data.startswith(b"BYE "):
            continue
        _, headers, _ = lan.parse_sip(data)
        reply = [f"Via: {value}" for value in headers["via"]]
        reply += [f"{title}: {header(headers, name)}" for name, title in
                  (("from", "From"), ("to", "To"), ("call-id", "Call-ID"), ("cseq", "CSeq"))]
        send(phone.signaling, peer, "SIP/2.0 200 OK", reply)
        return time.monotonic() - t0, headers
    return None, None


def send_from_b(call, kind):
    """Máy B gửi MESSAGE (trần hình) hoặc INFO (khung khóa) trong hội thoại. Trả về mã tổng đài trả B."""
    b = call.callee
    cseq = call.cseq["B"] + 1
    call.cseq["B"] = cseq
    frm = f"<sip:{CALLEE}@{SERVER_IP}>;tag={call.b_tag}"
    if kind == "MESSAGE":
        extra, body = [f"Content-Type: {lan.MESSAGE_TYPE}"], lan.MESSAGE_BODY
    else:
        extra, body = ["Content-Type: application/media_control+xml"], PICTURE_FAST_UPDATE
    lan.send_in_dialog(b, kind, call.b_remote, frm, call.a_from, call.call_id, cseq, extra, body)
    status, _, _, _ = b.response(call.call_id, f"{cseq} {kind}")
    return status


def reregister_and_reinvite(call, old_a):
    """Máy A đăng ký lại từ socket mới (cổng mới), re-INVITE từ địa chỉ mới. Trả về (Phone mới, địa chỉ RTP A)."""
    a2 = Phone(CALLER)
    # Cùng danh tính hộp thoại (tag From) để tổng đài coi là cùng cuộc gọi.
    a2.identity = old_a.identity
    a2.password = old_a.password
    a2.register()
    a2.media = lan.udp_socket()
    offer = codec_sdp(a2, ["PCMA"])
    cseq = lan.invite_in_dialog(a2, call.a_contact, a2.identity, call.a_to, call.call_id,
                                call.cseq["A"] + 1, offer)
    call.cseq["A"] = cseq
    status, headers, answer, _ = a2.response(call.call_id, f"{cseq} INVITE")
    assert status.startswith("SIP/2.0 200"), f"re-INVITE từ địa chỉ mới: {status}"
    remote = re.search(r"<([^>]+)>", header(headers, "contact"))[1]
    lan.send_in_dialog(a2, "ACK", remote, a2.identity, header(headers, "to"), call.call_id, cseq, [], "")
    return a2, lan.media_peer(answer)


def poll_both(phones, seconds, t0):
    """Đọc hộp thư các máy trong `seconds` giây, trả 200 OK cho mọi BYE.

    Trả về {tên: (giây kể từ t0, Reason) hoặc None}. Reason để phân biệt BYE do 408 hộp thoại với BYE do RTP hết hạn."""
    seen = {name: None for name in phones}
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline and any(value is None for value in seen.values()):
        for name, phone in phones.items():
            if seen[name] is None:
                elapsed, headers = wait_bye(phone, t0, 0.02)
                if elapsed is not None:
                    seen[name] = (elapsed, " ".join(headers.get("reason", [])) or "không có")
        time.sleep(0.02)
    return seen


def start_legs(call, a_rtp, b_rtp):
    leg_a, leg_b = Leg(1), Leg(2)
    leg_a.sock, leg_b.sock = call.caller.media, call.callee.media
    leg_a.target, leg_b.target = a_rtp, b_rtp
    for leg in (leg_a, leg_b):
        leg.talking.set()
        leg.thread.start()
    return leg_a, leg_b


def stop_legs(*legs):
    for leg in legs:
        leg.stop.set()
    for leg in legs:
        leg.thread.join(timeout=2)


def outage_case(kind):
    """A đứt; B gửi `kind` (MESSAGE hoặc INFO); A đổi địa chỉ; cuộc gọi phải còn tới hết cửa sổ."""
    a, b = Phone(CALLER), Phone(CALLEE)
    a.register()
    b.register()
    call, a_rtp, b_rtp = rt.establish(a, b, video=False)
    leg_a, leg_b = start_legs(call, a_rtp, b_rtp)
    time.sleep(3)

    # A đứt: ngừng gửi RTP, đóng socket SIP và RTP cũ. Không ai trả lời ở địa chỉ cũ.
    t0 = time.monotonic()
    leg_a.talking.clear()
    leg_a.sock = None
    a.media.close()
    a.signaling.close()
    print(f"  [{kind}] A đứt tại mốc 0 (địa chỉ cũ im lặng)", flush=True)

    time.sleep(max(0, t0 + MESSAGE_AT - time.monotonic()))
    status = send_from_b(call, kind)
    print(f"  [{kind}] B gửi {kind} lúc mốc {MESSAGE_AT}: tổng đài trả B {status}", flush=True)

    time.sleep(max(0, t0 + REREGISTER_AT - time.monotonic()))
    a2, a_rtp_new = reregister_and_reinvite(call, a)
    print(f"  [{kind}] A đăng ký lại và re-INVITE từ địa chỉ mới lúc mốc {REREGISTER_AT}", flush=True)
    leg_a.sock = a2.media
    leg_a.target = a_rtp_new
    leg_a.talking.set()

    seen = poll_both({"A": a2, "B": b}, max(0, t0 + OBSERVE_UNTIL - time.monotonic()), t0)
    stop_legs(leg_a, leg_b)
    start, end = RTP_WINDOW
    got_a, gap_a = leg_a.window_gap(t0 + start, t0 + end)
    got_b, gap_b = leg_b.window_gap(t0 + start, t0 + end)
    assert all(value is None for value in seen.values()), f"{kind}: cuộc gọi bị cắt sau khi A đổi địa chỉ: {seen}"
    assert got_a >= MIN_PACKETS and got_b >= MIN_PACKETS, f"{kind}: RTP thưa: A nhận {got_a}, B nhận {got_b}"
    assert gap_a <= MAX_GAP and gap_b <= MAX_GAP, f"{kind}: RTP im quá lâu: A {gap_a:.1f} s, B {gap_b:.1f} s"
    print(f"PASS {kind}) A đứt, B gửi {kind} trong lúc đứt, A đổi địa chỉ: cuộc gọi còn, RTP hai chiều "
          f"(A nhận {got_a} gói, B nhận {got_b} gói, khoảng im lớn nhất {max(gap_a, gap_b):.1f} s)", flush=True)
    call.caller = a2
    lan.end_call(call)


def msg_481_case():
    """A còn sống, trả 481 cho MESSAGE được chuyển tới: cuộc gọi phải kết thúc đúng cách."""
    a, b = Phone(CALLER), Phone(CALLEE)
    a.register()
    b.register()
    call, a_rtp, b_rtp = rt.establish(a, b, video=False)
    leg_a, leg_b = start_legs(call, a_rtp, b_rtp)
    time.sleep(2)
    status = send_from_b(call, "MESSAGE")
    _, incoming, body, peer = lan.receive(a, lambda first, _: first.startswith("MESSAGE "), timeout=10)
    reply = [f"Via: {value}" for value in incoming["via"]]
    reply += [f"From: {header(incoming, 'from')}", f"To: {header(incoming, 'to')}",
              f"Call-ID: {header(incoming, 'call-id')}", f"CSeq: {header(incoming, 'cseq')}"]
    send(a.signaling, peer, "SIP/2.0 481 Call/Transaction Does Not Exist", reply)
    seen = poll_both({"A": a, "B": b}, 10, time.monotonic())
    stop_legs(leg_a, leg_b)
    assert status.startswith("SIP/2.0 202"), status
    assert seen["A"] is not None and seen["B"] is not None, f"481: cuộc gọi không kết thúc: {seen}"
    print(f"PASS 481) A trả 481 cho MESSAGE: cuộc gọi kết thúc (BYE A={seen['A'][0]:.1f} s, "
          f"B={seen['B'][0]:.1f} s, Reason ở A: {seen['A'][1]})", flush=True)
    lan.hassio_check.wait_states(n101="idle", n102="idle")


def reinvite_408_case():
    """Đối chứng: SIP của A im lặng nhưng RTP của A vẫn chạy; B gửi re-INVITE thêm video, tổng đài
    chuyển cho A. 408 của re-INVITE phải vẫn kết thúc cuộc gọi (khoảng 32 giây sau lúc gửi, Timer B).

    RTP của A vẫn chạy để rtp_timeout (20 giây) không kết thúc cuộc gọi trước; khi đó BYE duy nhất
    đến từ 408 của hộp thoại."""
    a, b = Phone(CALLER), Phone(CALLEE)
    a.register()
    b.register()
    call, a_rtp, b_rtp = rt.establish(a, b, video=False)
    leg_a, leg_b = start_legs(call, a_rtp, b_rtp)
    time.sleep(3)
    t0 = time.monotonic()
    a.signaling.close()          # SIP của A không còn ai trả lời; RTP của A vẫn chạy
    time.sleep(1)
    frm = f"<sip:{CALLEE}@{SERVER_IP}>;tag={call.b_tag}"
    cseq = call.cseq["B"] + 1
    call.cseq["B"] = cseq
    offer = av_sdp(b, b.video.getsockname()[1])
    lan.send_in_dialog(b, "INVITE", call.b_remote, frm, call.a_from, call.call_id, cseq,
                       ["Content-Type: application/sdp"], offer)
    print("  [reinvite] B gửi re-INVITE thêm video; A im lặng ở SIP", flush=True)
    elapsed, headers = wait_bye(b, t0, REINVITE_BYE_WINDOW[1] + 5)
    stop_legs(leg_a, leg_b)
    assert elapsed is not None, "re-INVITE 408 không kết thúc cuộc gọi trong 80 giây"
    low, high = REINVITE_BYE_WINDOW
    assert low <= elapsed <= high, f"BYE sau {elapsed:.1f} giây, ngoài khoảng {REINVITE_BYE_WINDOW}"
    reason = " ".join(headers.get("reason", [])) or "không có"
    print(f"PASS reinvite) re-INVITE của B không có phản hồi từ A: cuộc gọi kết thúc sau {elapsed:.1f} giây "
          f"(Reason: {reason})", flush=True)
    # Không kiểm trạng thái máy A: SIP của A đã đóng, nên contact của A là unavailable là đúng.


CASES = {
    "msg": lambda: outage_case("MESSAGE"),
    "info": lambda: outage_case("INFO"),
    "481": msg_481_case,
    "reinvite": reinvite_408_case,
}


def main():
    names = CASES_REQUESTED or list(CASES)
    for name in names:
        CASES[name]()


if __name__ == "__main__":
    main()
