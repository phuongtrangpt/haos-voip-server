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
              "Chưa đăng ký": (False, "unavailable"),
              # Trang quản trị chưa có dòng cho máy này (ảnh chụp tạm thời): chờ, đừng báo lỗi KeyError.
              "Không rõ": (None, "unknown")}


def fetch(url, data=None, headers=None):
    request = Request(url, data=data, headers=headers or {})
    try:
        with urlopen(request, timeout=8) as response:
            return response.status, response.read().decode()
    except HTTPError as error:
        return error.code, error.read().decode()


def reply_options(sock, peer, data):
    """Trả lời OPTIONS (qualify) của tổng đài như điện thoại thật; luồng nền của máy giả gọi hàm này."""
    lines = data.decode().split("\r\n")
    kept = [line for line in lines
            if line.partition(":")[0].lower() in ("via", "from", "to", "call-id", "cseq")]
    sock.sendto("\r\n".join(["SIP/2.0 200 OK", *kept, "Content-Length: 0", "", ""]).encode(), peer)


class TransientStateError(Exception):
    """API trạng thái trả 503 (lệnh CLI tới tổng đài chậm): chỉ lỗi này mới được thử lại."""


def states():
    if not LINKED:
        status, page = fetch(f"{WEB}/")
        assert status == 200, status
        return {number: WEB_STATES[label] for number, label in re.findall(
            r'<tr><td><b>([0-9]+)</b></td><td><span class="dot[^"]*"></span>([^<]+)</td>', page)}
    status, body = fetch(f"{API}/registrations", headers={"Authorization": f"Bearer {SECRET}"})
    if status == 503:
        raise TransientStateError(body)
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
        try:
            current = states()
        except TransientStateError:
            # 503 tạm thời: thử lại trong hạn 8 giây; hết hạn thì vẫn báo lỗi, không che.
            assert time.monotonic() < deadline, "API trạng thái vẫn 503 sau 8 giây"
            time.sleep(0.1)
            continue
        actual = {name: current.get(name[1:], (None, "unknown"))[1] for name in expected}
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


# Nhãn kết quả cuộc gọi trên web quản trị (khớp RESULTS trong voip_server/admin.py).
RESULT_LABELS = {"Đã nghe", "Không trả lời", "Máy bận", "Chưa kết nối", "Nghẽn"}


def check_history():
    status, page = fetch(f"{WEB}/history")
    assert status == 200
    rows = re.findall(r"<tr><td>[^<]*</td><td>([^<]*)</td><td>([^<]*)</td><td>([^<]*)</td>", page)
    # Danh sách mới nhất trước. Dòng 5 là cuộc bị máy gọi hủy lúc chờ đánh thức: Asterisk có thể ghi
    # "Không trả lời" hoặc "Chưa kết nối" tùy đường hủy, nên chỉ dòng này được chấp nhận cả hai.
    assert len(rows) == 6, rows
    assert rows[0][:2] == ("102", "101") and rows[0][2] in RESULT_LABELS, rows
    assert rows[1] == ("102", "101", "Đã nghe"), rows
    assert rows[2] == ("101", "102", "Đã nghe"), rows
    assert rows[3] == ("103", "102", "Máy bận"), rows
    assert rows[4][:2] == ("101", "102") and rows[4][2] in ("Không trả lời", "Chưa kết nối"), rows
    # Máy 102 chưa đăng ký: cuộc gọi này phải là "Chưa kết nối", không được ghi "Không trả lời".
    assert rows[5] == ("101", "102", "Chưa kết nối"), rows
    assert all(re.fullmatch(r"10[123]", dst) for _, dst, _ in rows), rows
    assert re.search(r"<tr><td>20[0-9]{2}-[0-9]{2}-[0-9]{2} [0-9:]{8}</td>", page), "Thiếu thời gian"
