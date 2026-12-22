"""Kiểm tra API nội bộ 8200 và web quản trị 8098 từ phía mạng Supervisor (đóng vai Ingress)."""

import json
import os
import re
import socket
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from fake_services import SECRET

GATEWAY = "172.30.32.1"
WEB = f"http://{GATEWAY}:8098"
API = f"http://{GATEWAY}:8200/internal/v1"
# Không liên thông thì API 8200 tắt: đọc trạng thái trên web quản trị (chỉ phân biệt bận/rảnh).
LINKED = os.environ.get("VOIP_TEST_LINK", "1") != "0"
WEB_STATES = {"Đang bận": (None, "busy"), "Đã đăng ký": (True, "idle"),
              "Chưa đăng ký": (False, "unavailable")}


def fetch(url, data=None, headers=None):
    request = Request(url, data=data, headers=headers or {})
    try:
        with urlopen(request, timeout=8) as response:
            return response.status, response.read().decode()
    except HTTPError as error:
        return error.code, error.read().decode()


PHONE_SOCKETS = []


def answer_qualify():
    """Máy giả phải trả lời OPTIONS như điện thoại thật, nếu không contact thành Unavail."""
    for sock in PHONE_SOCKETS:
        if sock.fileno() < 0:
            continue
        previous = sock.gettimeout()
        sock.settimeout(0)
        try:
            while True:
                data, peer = sock.recvfrom(65535, socket.MSG_PEEK)
                if not data.startswith(b"OPTIONS "):
                    break
                sock.recvfrom(65535)
                reply_options(sock, peer, data)
        except BlockingIOError:
            pass
        finally:
            sock.settimeout(previous)


def reply_options(sock, peer, data):
    lines = data.decode().split("\r\n")
    kept = [line for line in lines
            if line.partition(":")[0].lower() in ("via", "from", "to", "call-id", "cseq")]
    sock.sendto("\r\n".join(["SIP/2.0 200 OK", *kept, "Content-Length: 0", "", ""]).encode(), peer)


def states():
    answer_qualify()
    if not LINKED:
        status, page = fetch(f"{WEB}/")
        assert status == 200, status
        return {number: WEB_STATES[label] for number, label in re.findall(
            r'<tr><td><b>([0-9]+)</b></td><td><span class="dot[^"]*"></span>([^<]+)</td>', page)}
    status, body = fetch(f"{API}/registrations", headers={"Authorization": f"Bearer {SECRET}"})
    assert status == 200, status
    value = json.loads(body)
    assert value["version"] == 1 and value["generated_at"] > 0
    return {item["number"]: (item["registered"], item["device_state"])
            for item in value["registrations"]}


def wait_states(**expected):
    """expected: n101="ringing"... ; chờ tối đa 8 giây cho trạng thái thiết bị khớp."""
    if not LINKED:
        expected = {name: "busy" if state in ("inuse", "ringing") else state
                    for name, state in expected.items()}
    deadline = time.monotonic() + 8
    while True:
        current = states()
        actual = {name: current[name[1:]][1] for name in expected}
        if actual == expected:
            return current
        assert time.monotonic() < deadline, (expected, actual)
        time.sleep(0.1)


def check_isolation(lan_server):
    """Từ mạng LAN không mở được web quản trị hay API nội bộ; API đòi mã nội bộ."""
    for port in (8098, 8200):
        with socket.socket() as sock:
            sock.settimeout(3)
            assert sock.connect_ex((lan_server, port)) != 0, f"Cổng {port} mở ra LAN"
    if not LINKED:
        with socket.socket() as sock:
            sock.settimeout(3)
            assert sock.connect_ex((GATEWAY, 8200)) != 0, "API nội bộ chạy dù không liên thông"
        return
    assert fetch(f"{API}/registrations")[0] == 401
    status, body = fetch(f"{API}/health", headers={"Authorization": f"Bearer {SECRET}"})
    assert (status, json.loads(body)) == (200, {"version": 1, "asterisk": "up"})


def edit_extensions_during_call():
    """Thêm rồi xóa máy lẻ qua web trong lúc đang gọi; cuộc gọi phải còn nguyên."""
    status, form = fetch(f"{WEB}/edit")
    assert status == 200
    csrf = re.search(r'name="csrf" value="([^"]+)"', form)[1]
    password = "test_only_password_104"

    def post(action, **fields):
        return fetch(f"{WEB}/{action}", urlencode(fields).encode())

    assert post("save", new="1", number="104", password=password)[0] == 403, "Thiếu CSRF"
    status, body = post("save", csrf=csrf, new="1", number="104", password=password)
    assert status == 200 and "Đã lưu" in body, (status, body[-500:])
    assert "104" in states()
    assert states()["101"][1] == "inuse"
    for path in ("/", "/edit?number=104", "/edit?number=101"):
        status, page = fetch(WEB + path)
        assert status == 200 and "test_only_password" not in page, path
    status, body = post("delete", csrf=csrf, number="104")
    assert status == 200 and "Đã xóa" in body, (status, body[-500:])
    assert "104" not in states()


def check_history():
    status, page = fetch(f"{WEB}/history")
    assert status == 200
    rows = re.findall(r"<tr><td>[^<]*</td><td>([^<]*)</td><td>([^<]*)</td><td>([^<]*)</td>", page)
    assert ("101", "102", "Đã nghe") in rows, rows
    assert ("101", "102", "Chưa kết nối") in rows, rows
    assert ("102", "101", "Đã nghe") in rows, rows
    assert ("103", "102", "Máy bận") in rows, rows
    assert all(re.fullmatch(r"10[123]", dst) for _, dst, _ in rows), rows
    assert len(rows) == 5, rows   # hủy, máy bận, hai cuộc đã nghe, một cuộc bị từ chối
    assert re.search(r"<tr><td>20[0-9]{2}-[0-9]{2}-[0-9]{2} [0-9:]{8}</td>", page), "Thiếu thời gian"
