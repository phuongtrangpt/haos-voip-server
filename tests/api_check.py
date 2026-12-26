"""Kiểm thử API nội bộ 8200 của tổng đài từ container dịch vụ (mạng Supervisor giả).

Chạy: docker exec -e VOIP_TEST_SECRET=... <container dịch vụ> python3 /tests/api_check.py
Không in mật khẩu hay mã bí mật; chỉ in tiến trình và kết quả.
"""

import json
import os
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = "http://172.30.32.1:8200"
SECRET = os.environ["VOIP_TEST_SECRET"]


def call(method, path, body=None, secret=SECRET):
    headers = {"Content-Type": "application/json"}
    if secret is not None:
        headers["Authorization"] = f"Bearer {secret}"
    data = None if body is None else json.dumps(body).encode()
    request = Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urlopen(request, timeout=5) as response:
            return response.status, json.loads(response.read() or b"null")
    except HTTPError as error:
        return error.code, json.loads(error.read() or b"null")


def check(condition, text):
    if not condition:
        raise SystemExit(f"Thất bại: {text}")
    print(f"ok: {text}")


status, value = call("GET", "/internal/v1/provisioning/101")
check(status == 200 and value["number"] == "101" and len(value["password"]) >= 20,
      "provisioning 101 trả mật khẩu")
check(value["host"] == "192.168.230.10" and value["tls"] is False, "provisioning trả máy chủ LAN")
check(call("GET", "/internal/v1/provisioning/999")[0] == 404, "số lạ trả 404")
check(call("GET", "/internal/v1/provisioning/101", secret=None)[0] == 401, "thiếu Bearer trả 401")
check(call("POST", "/internal/v1/extensions", {"number": "1"})[0] == 400, "số sai trả 400")
# Dùng số 109: hassio_check.py thêm rồi xóa máy 104 qua web, nên hai kiểm thử không được trùng số.
status, value = call("POST", "/internal/v1/extensions", {"number": "109"})
check(status == 201 and value["created"] is True, "tạo máy 109 trả 201")
check("password" not in value, "phản hồi tạo máy không chứa mật khẩu")
status, value = call("POST", "/internal/v1/extensions", {"number": "109"})
check(status == 200 and value["created"] is False, "tạo lại máy 109 trả 200")
status, value = call("GET", "/internal/v1/provisioning/109")
check(status == 200 and len(value["password"]) >= 20, "máy 109 có mật khẩu để cấp cho máy lẻ")
