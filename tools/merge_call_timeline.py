#!/usr/bin/env python3
"""Ghép log add-on VoIP Server (Asterisk) với logcat của máy gọi và máy nhận.

Mỗi cuộc gọi được chia thành các đoạn thời gian (A, B, CDEF, ... G). Đoạn nào nằm trong
cùng một thiết bị thì chính xác. Đoạn có dấu * nối hai thiết bị nên phụ thuộc vào việc
hai đồng hồ có khớp nhau không (dùng --caller-offset-ms và --callee-offset-ms để chỉnh).

Ví dụ:
    python3 tools/merge_call_timeline.py --server asterisk.log \\
        --caller caller.log --callee callee.log --csv ketqua.csv
"""
import argparse
import csv
import math
import re
import statistics
import sys
from collections import namedtuple
from datetime import datetime, timedelta, timezone

Event = namedtuple("Event", "ts name fields")

ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
SERVER_TIME = re.compile(r"\[(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d+)?) ([+-]\d{4})\]")
SERVER_TIMING = re.compile(r"VoIP Timing (\d+): ([A-Z_]+)((?: \w+=\S*)*)")
SERVER_PUSH = re.compile(r"VoIP Push (\d+): (\S+)(.*?) call=([a-f0-9]{32})")
ANDROID = re.compile(
    r"^(?:(\d{4})-)?(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3})\s+\d+\s+\d+\s+[VDIWEF]\s+"
    r"CallGiaDinh\s*:\s+([A-Z][A-Z0-9_]+)(.*)$")
FIELDS = re.compile(r"(\w+)=(\S*)")
CALL_ID = re.compile(r"[a-f0-9]{32}")

# (mã đoạn, mô tả, (nguồn, sự kiện đầu), (nguồn, sự kiện cuối)); nguồn: caller, server, callee
SEGMENTS = [
    ("A0", "Máy gọi: mở màn hình → khung hình đầu được vẽ",
     ("caller", "ONCREATE_ENTERED"), ("caller", "OUTGOING_SCREEN_OPENED")),
    ("A1", "Máy gọi: mở màn hình → Core SIP khởi động xong",
     ("caller", "ONCREATE_ENTERED"), ("caller", "SIP_CORE_STARTED")),
    ("A2", "Máy gọi: Core khởi động → đăng ký SIP xong",
     ("caller", "SIP_CORE_STARTED"), ("caller", "SIP_REGISTERED")),
    ("A3", "Máy gọi: đăng ký xong → gửi INVITE",
     ("caller", "SIP_REGISTERED"), ("caller", "SIP_INVITE_REQUESTED")),
    ("A4", "Máy gọi: gửi INVITE → nghe tín hiệu đổ chuông (180)",
     ("caller", "SIP_INVITE_REQUESTED"), ("caller", "SIP_OUTGOING_RINGING")),
    ("A", "Máy gọi: mở màn hình → nghe tín hiệu đổ chuông",
     ("caller", "ONCREATE_ENTERED"), ("caller", "SIP_OUTGOING_RINGING")),
    ("B", "Server: nhận INVITE đã xác thực → FCM chấp nhận push",
     ("server", "ROUTE_ENTERED"), ("server", "PUSH_RESULT")),
    ("CDEF", "Server: FCM chấp nhận → thấy máy nhận đăng ký (gồm C, D, E, F)",
     ("server", "PUSH_RESULT"), ("server", "REGISTRATION_SEEN")),
    ("S", "Server: nhận INVITE đã xác thực → bắt đầu Dial",
     ("server", "ROUTE_ENTERED"), ("server", "DIAL_START")),
    ("D", "Máy nhận: nhận push → đăng thông báo",
     ("callee", "PUSH_RECEIVED"), ("callee", "NOTIFICATION_POSTED")),
    ("D2", "Máy nhận: nhận push → màn hình cuộc gọi hiện ra",
     ("callee", "PUSH_RECEIVED"), ("callee", "CALL_SCREEN_OPENED")),
    ("E0", "Máy nhận: nhận push → đăng ký SIP xong (kết nối sẵn khi đổ chuông)",
     ("callee", "PUSH_RECEIVED"), ("callee", "SIP_REGISTERED")),
    ("E1", "Máy nhận: mở màn hình → Core SIP khởi động xong",
     ("callee", "ONCREATE_ENTERED"), ("callee", "SIP_CORE_STARTED")),
    ("E2", "Máy nhận: Core khởi động → đăng ký SIP xong",
     ("callee", "SIP_CORE_STARTED"), ("callee", "SIP_REGISTERED")),
    ("E", "Máy nhận: mở màn hình → đăng ký SIP xong",
     ("callee", "ONCREATE_ENTERED"), ("callee", "SIP_REGISTERED")),
    ("G1", "Máy nhận: đăng ký xong → nhận INVITE từ tổng đài",
     ("callee", "SIP_REGISTERED"), ("callee", "SIP_INVITE_RECEIVED")),
    ("G0", "Máy nhận: bấm Nghe → gọi accept",
     ("callee", "ANSWER_TAPPED"), ("callee", "SIP_ACCEPT_CALLED")),
    ("G", "Máy nhận: bấm Nghe → SIP đã kết nối",
     ("callee", "ANSWER_TAPPED"), ("callee", "SIP_CONNECTED")),
    ("A*", "(chéo) Máy gọi mở màn hình → server nhận INVITE đã xác thực (đoạn A)",
     ("caller", "ONCREATE_ENTERED"), ("server", "ROUTE_ENTERED")),
    ("C*", "(chéo) FCM chấp nhận → máy nhận nhận được push (đoạn C)",
     ("server", "PUSH_RESULT"), ("callee", "PUSH_RECEIVED")),
    ("G2*", "(chéo) Server bắt đầu Dial → máy nhận thấy INVITE",
     ("server", "DIAL_START"), ("callee", "SIP_INVITE_RECEIVED")),
    ("T*", "(chéo) Máy gọi mở màn hình → máy nhận đăng thông báo (tổng 'Gọi → reo thật')",
     ("caller", "ONCREATE_ENTERED"), ("callee", "NOTIFICATION_POSTED")),
]


def server_epoch(stamp, zone):
    pattern = "%Y-%m-%d %H:%M:%S.%f %z" if "." in stamp else "%Y-%m-%d %H:%M:%S %z"
    return datetime.strptime(f"{stamp} {zone}", pattern).timestamp()


def parse_server(path):
    calls = {}
    with open(path, encoding="utf-8", errors="replace") as handle:
        for raw in handle:
            line = ANSI.sub("", raw)
            when = SERVER_TIME.search(line)
            if not when:
                continue
            ts = server_epoch(when[1], when[2])
            timing = SERVER_TIMING.search(line)
            if timing:
                extension, name, rest = timing.groups()
                fields = dict(FIELDS.findall(rest))
                call = fields.get("call", "")
                if CALL_ID.fullmatch(call):
                    calls.setdefault(call, {"ext": extension, "events": []})["events"].append(
                        Event(ts, name, fields))
                continue
            push = SERVER_PUSH.search(line)
            if push:
                extension, result, detail, call = push.groups()
                calls.setdefault(call, {"ext": extension, "events": []})["events"].append(
                    Event(ts, "PUSH_RESULT", {"result": result, "detail": detail.strip()}))
    return calls


def parse_android(path, year, tz, offset_ms):
    events = []
    with open(path, encoding="utf-8", errors="replace") as handle:
        for raw in handle:
            match = ANDROID.match(ANSI.sub("", raw).rstrip("\r\n"))
            if not match:
                continue
            stamp_year = int(match[1]) if match[1] else year
            moment = datetime(stamp_year, int(match[2]), int(match[3]), int(match[4]),
                              int(match[5]), int(match[6]), int(match[7]) * 1000, tzinfo=tz)
            events.append(Event(moment.timestamp() + offset_ms / 1000.0, match[8],
                                dict(FIELDS.findall(match[9]))))
    return events


def split_caller(events):
    """Mỗi lần ONCREATE_ENTERED của cuộc gọi đi (call=-) mở một phiên mới."""
    sessions, current = [], None
    for event in sorted(events, key=lambda item: item.ts):
        if event.fields.get("call", "-") != "-":
            continue
        if event.name == "ONCREATE_ENTERED":
            current = []
            sessions.append(current)
        if current is not None:
            current.append(event)
    return sessions


def group_callee(events):
    grouped = {}
    for event in sorted(events, key=lambda item: item.ts):
        call = event.fields.get("call", "")
        if CALL_ID.fullmatch(call):
            grouped.setdefault(call, []).append(event)
    return grouped


def first(events, name, after=None):
    for event in events:
        if event.name == name and (after is None or event.ts >= after):
            return event
    return None


def between(groups, start, end):
    begin = first(groups[start[0]], start[1])
    if begin is None:
        return None
    same = start[0] == end[0]
    finish = first(groups[end[0]], end[1], begin.ts if same else None)
    return None if finish is None else (finish.ts - begin.ts) * 1000.0


def analyze(server_path, caller_path=None, callee_path=None, year=None, utc_offset=7.0,
            caller_offset_ms=0.0, callee_offset_ms=0.0):
    year = year or datetime.now().year
    tz = timezone(timedelta(hours=utc_offset))
    server = parse_server(server_path)
    pending = split_caller(parse_android(caller_path, year, tz, caller_offset_ms)) if caller_path else []
    callee_by_call = group_callee(parse_android(callee_path, year, tz, callee_offset_ms)) if callee_path else {}

    report = []
    ordered = sorted(server.items(), key=lambda item: min(event.ts for event in item[1]["events"]))
    for call, info in ordered:
        events = sorted(info["events"], key=lambda event: event.ts)
        route = first(events, "ROUTE_ENTERED")
        if route is None:
            continue
        # Cuộc gọi thẳng (máy không dùng Push) chỉ có ROUTE_ENTERED, không cần đo độ trễ đánh thức.
        if not any(event.name in ("PUSH_RESULT", "REGISTRATION_SEEN") for event in events):
            continue
        notes, detail = [], ""
        push = first(events, "PUSH_RESULT")
        if push is None:
            notes.append("Không thấy dòng kết quả push của cuộc gọi này.")
        else:
            detail = (push.fields["result"] + " " + push.fields["detail"]).strip()
            if not push.fields["result"].startswith("FCM_ACCEPTED"):
                notes.append("Push không được FCM chấp nhận: " + push.fields["result"])
                events = [event for event in events if event.name != "PUSH_RESULT"]
        caller = None
        for session in pending:
            invite = first(session, "SIP_INVITE_REQUESTED")
            if invite and -2.0 <= route.ts - invite.ts <= 15.0:
                caller = session
                pending.remove(session)
                break
        groups = {"server": events, "caller": caller or [],
                  "callee": sorted(callee_by_call.get(call, []), key=lambda event: event.ts)}
        ms = {}
        for code, _label, start, end in SEGMENTS:
            value = between(groups, start, end)
            if value is not None:
                ms[code] = value
        report.append({"call": call, "ext": info["ext"], "start": route.ts,
                       "push": detail, "notes": notes, "ms": ms})
    return report


def render(report):
    for number, item in enumerate(report, 1):
        when = datetime.fromtimestamp(item["start"]).strftime("%H:%M:%S.%f")[:-3]
        print(f"\nCuộc {number} · máy {item['ext']} · {when} · call={item['call'][:8]}…")
        if item["push"]:
            print(f"  push.py: {item['push']}")
        for note in item["notes"]:
            print(f"  ! {note}")
        for code, label, _start, _end in SEGMENTS:
            if code in item["ms"]:
                print(f"  {code:<5}{item['ms'][code]:8.0f} ms  {label}")
    print("\nTổng hợp (trung vị / p90, đơn vị ms)")
    for code, label, _start, _end in SEGMENTS:
        values = sorted(item["ms"][code] for item in report if code in item["ms"])
        if values:
            p90 = values[max(0, math.ceil(0.9 * len(values)) - 1)]
            print(f"  {code:<5}{statistics.median(values):8.0f} /{p90:8.0f}  n={len(values):<3} {label}")
    print("\n(*) Đoạn chéo đồng hồ: chỉ đáng tin khi đã chỉnh lệch giờ bằng "
          "--caller-offset-ms và --callee-offset-ms. Số âm nghĩa là đồng hồ đang lệch.")


def write_csv(report, path):
    with open(path, "w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["call", "segment", "ms"])
        for item in report:
            for code, value in item["ms"].items():
                writer.writerow([item["call"], code, round(value, 1)])


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--server", required=True, help="file log add-on (có dòng VoIP Timing và VoIP Push)")
    parser.add_argument("--caller", help="logcat máy gọi (adb logcat -d -v threadtime -s CallGiaDinh)")
    parser.add_argument("--callee", help="logcat máy nhận")
    parser.add_argument("--caller-offset-ms", type=float, default=0.0,
                        help="mili-giây CỘNG vào giờ máy gọi để khớp giờ server")
    parser.add_argument("--callee-offset-ms", type=float, default=0.0,
                        help="mili-giây CỘNG vào giờ máy nhận để khớp giờ server")
    parser.add_argument("--device-utc-offset", type=float, default=7.0,
                        help="múi giờ của điện thoại so với UTC, mặc định 7")
    parser.add_argument("--year", type=int, default=datetime.now().year,
                        help="năm của logcat (threadtime không ghi năm)")
    parser.add_argument("--csv", help="ghi kết quả từng cuộc ra file CSV")
    args = parser.parse_args()
    report = analyze(args.server, args.caller, args.callee, args.year, args.device_utc_offset,
                     args.caller_offset_ms, args.callee_offset_ms)
    if not report:
        sys.exit("Không thấy dòng 'VoIP Timing ... ROUTE_ENTERED' nào trong log server. "
                 "Kiểm tra đã cập nhật add-on, đã gọi tới máy có Push, và log có mili-giây.")
    render(report)
    if args.csv:
        write_csv(report, args.csv)


if __name__ == "__main__":
    main()
