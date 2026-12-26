"""Chọn Push token của máy lẻ đích (PLAN-V0.2 mục 3.4) và gọi API nội bộ của danh bạ.

Nguồn chính là add-on danh bạ (cổng 8101); có cache trên đĩa để danh bạ hỏng không làm hỏng
cuộc gọi; `extensions[].push_token` chỉ là phương án dự phòng tối thiểu (bỏ ở v0.3).
Không bao giờ ghi token hay mã bí mật ra log.
"""

import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import threading
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

from run import internal_secret

RUNTIME_OPTIONS = Path("/run/voip-server/options.json")
STORED_OPTIONS = Path("/data/options.json")
CACHE = Path("/data/push-cache.json")
TIMEOUT = 0.8
TOKEN = re.compile(r"[A-Za-z0-9_:-]{20,4096}")
DIRECTORY_URL = re.compile(r"http://[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?/?")


def load_options():
    """Cấu hình đang chạy (web quản trị cập nhật) nếu có, nếu không thì tùy chọn gốc."""
    try:
        return json.loads(RUNTIME_OPTIONS.read_text())
    except (OSError, ValueError):
        return json.loads(STORED_OPTIONS.read_text())


def fallback_token(number, options):
    for account in options.get("extensions", []):
        if account.get("number") == number:
            token = account.get("push_token") or ""
            return token if TOKEN.fullmatch(token) else None
    return None


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def plain_opener():
    """Trình mở URL không dùng proxy và không theo chuyển hướng (token không bị gửi tới nơi khác)."""
    return build_opener(ProxyHandler({}), _NoRedirect())


def internal_request(url, secret, body=None, timeout=TIMEOUT):
    """Trả (mã HTTP, JSON hoặc None). (None, None) khi không có phản hồi trong thời hạn.

    urlopen chỉ giới hạn từng thao tác socket, không giới hạn phân giải DNS, nên chạy trong
    luồng riêng để tổng thời gian chờ không vượt quá `timeout`.
    """
    result = [(None, None)]

    def work():
        headers = {"Authorization": f"Bearer {secret}"}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        try:
            with plain_opener().open(Request(url, data=data, headers=headers), timeout=timeout) as response:
                raw = response.read(16384)
                result[0] = (response.status, json.loads(raw) if raw else None)
        except HTTPError as error:
            result[0] = (error.code, None)
        except Exception:
            pass

    thread = threading.Thread(target=work, daemon=True)
    thread.start()
    thread.join(timeout)
    return result[0]


def update_cache(change, path=None):
    """Đọc và ghi cache dưới khóa; `change` sửa trực tiếp dict. Trả dict sau khi sửa."""
    path = path or CACHE
    try:
        lock_fd = os.open(path.with_suffix(".lock"), os.O_CREAT | os.O_RDWR, 0o600)
        with os.fdopen(lock_fd, "r+") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            try:
                entries = json.loads(path.read_text())
                assert isinstance(entries, dict)
            except (OSError, ValueError, AssertionError):
                entries = {}
            before = dict(entries)
            change(entries)
            if entries != before:
                temporary = path.with_suffix(".tmp")
                fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "w") as output:
                    json.dump(entries, output)
                temporary.replace(path)
            return entries
    except OSError:
        return {}


def forget(number, path=None):
    update_cache(lambda entries: entries.pop(number, None), path)


def directory_endpoint(options):
    url = options.get("directory_url") or ""
    if internal_secret(options) and DIRECTORY_URL.fullmatch(url):
        return url.rstrip("/")
    return ""


def resolve(number, options, cache=None):
    """Token dùng để đánh thức máy `number`, hoặc None nếu gọi SIP trực tiếp."""
    base = directory_endpoint(options)
    if not base:
        return fallback_token(number, options)
    status, data = internal_request(f"{base}/internal/v1/push-targets/{number}",
                                    internal_secret(options))
    if status == 200 and isinstance(data, dict):
        token = data.get("push_token")
        if isinstance(token, str) and TOKEN.fullmatch(token):
            update_cache(lambda entries: entries.update({number: token}), cache)
            return token
        if token is None and data.get("managed") is True:
            # Ghi "không có token" để khi danh bạ hỏng cũng không quay lại token dự phòng cũ.
            update_cache(lambda entries: entries.update({number: None}), cache)
            return None
        if token is None and data.get("managed") is False:
            forget(number, cache)
            return fallback_token(number, options)
    elif status == 404:
        forget(number, cache)
        return fallback_token(number, options)
    entries = update_cache(lambda entries: None, cache)
    if number in entries:
        return entries[number]
    return fallback_token(number, options)


def invalidate(number, token, options, cache=None):
    """FCM báo UNREGISTERED: xóa token khỏi cache và báo danh bạ (chỉ xóa nếu đúng mã băm)."""
    def drop(entries):
        if entries.get(number) == token:
            del entries[number]

    update_cache(drop, cache)
    base = directory_endpoint(options)
    if base:
        internal_request(f"{base}/internal/v1/push-targets/{number}/invalidate",
                         internal_secret(options),
                         {"token_sha256": hashlib.sha256(token.encode()).hexdigest()})
