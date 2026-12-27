#!/usr/bin/env python3
"""Thử đầu-cuối chat trực tiếp và chuyển tệp (docs/chat-truc-tiep.md).

Ứng dụng thật trên emulator là máy 101; tệp này đóng vai máy 102 và nói chuyện qua add-on danh bạ thật chạy trong
Docker. Cần: image voip-directory-test, một emulator đã bật, APK debug, gói Python cryptography.

    python3 tools/chat_e2e.py android/app/build/outputs/apk/debug/app-debug.apk
"""

import base64
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PACKAGE = "vn.vietphuong.voip"
BASE = "http://127.0.0.1:8100"
TOKENS = {"101": "A" * 43, "102": "B" * 43}
CHUNK = 524288
CONTAINER = "chat-e2e-directory"
SEED = """
import sqlite3
db = sqlite3.connect('/data/directory.db')
group = db.execute("SELECT id FROM groups WHERE id != 1").fetchone()[0]
for number, name, mark in (('101', 'May thu', 'A'), ('102', 'May ban', 'B')):
    db.execute("INSERT INTO contacts (number,name,digest,token) VALUES (?,?,'',?)", (number, name, mark * 43))
    db.execute("INSERT INTO membership VALUES (?,?)", (number, group))
db.commit()
"""


def run(*command, data=None, check=True):
    result = subprocess.run(command, input=data, capture_output=True)
    if check and result.returncode:
        raise SystemExit(f"Lệnh hỏng: {command[:4]} {result.stderr.decode(errors='replace')[-500:]}")
    return result.stdout


def shell(command, data=None, check=True):
    return run("adb", "shell", "-T", command, data=data, check=check).decode(errors="replace")


def private(path):
    return run("adb", "exec-out", f"run-as {PACKAGE} cat '{path}'")


# ----- Giao diện -----

def screen():
    shell("uiautomator dump /sdcard/e2e.xml >/dev/null 2>&1", check=False)
    try:
        return list(ET.fromstring(run("adb", "exec-out", "cat /sdcard/e2e.xml")).iter("node"))
    except ET.ParseError:
        return []


def labels(nodes):
    return [text for node in nodes for text in (node.get("text"), node.get("content-desc")) if text]


def find(match, seconds=20):
    end = time.monotonic() + seconds
    nodes = []
    while time.monotonic() < end:
        nodes = screen()
        for node in nodes:
            if any(match(text) for text in (node.get("text") or "", node.get("content-desc") or "") if text):
                return node
        time.sleep(0.3)
    raise AssertionError(f"Không thấy phần tử cần tìm; màn hình có: {labels(nodes)}")


def tap(match, seconds=20):
    bounds = list(map(int, re.findall(r"\d+", find(match, seconds).get("bounds"))))
    shell(f"input tap {(bounds[0] + bounds[2]) // 2} {(bounds[1] + bounds[3]) // 2}")


def exactly(text):
    return lambda value: value == text


def open_chat():
    shell(f"am start -W -n {PACKAGE}/.MainActivity --es chat_peer 102")
    find(exactly("Đính kèm"))


# ----- Máy 102 giả -----

def call(method, path, body=None, timeout=35):
    request = Request(BASE + path, data=body, method=method, headers={
        "Authorization": "Bearer " + TOKENS["102"], "X-Family-Extension": "102",
        "Content-Type": "application/octet-stream"})
    try:
        with urlopen(request, timeout=timeout) as response:
            return response.status, response.read()
    except HTTPError as error:
        return error.code, error.read()


class Inbox:
    """Nhận tin liên tục như ứng dụng đang mở."""

    def __init__(self):
        self.messages, self.changed, self.acks = [], threading.Condition(), []
        self.stopping = False
        self.thread = threading.Thread(target=self.listen, daemon=True)
        self.thread.start()

    def listen(self):
        while not self.stopping:
            try:
                status, body = call("GET", "/v1/live/messages"
                                    + ("?ack=" + ",".join(self.acks) if self.acks else ""))
            except OSError:   # danh bạ đang tắt khi kết thúc bài thử
                time.sleep(1)
                continue
            if status != 200:
                time.sleep(1)
                continue
            rows = json.loads(body)["messages"]
            self.acks = [row["id"] for row in rows]
            with self.changed:
                self.messages += [(time.time(), row) for row in rows]
                self.changed.notify_all()

    def wait(self, match, seconds=30):
        end = time.monotonic() + seconds
        with self.changed:
            while True:
                for when, row in self.messages:
                    if match(row["body"]):
                        assert row["from"] == "101"
                        return when, row
                left = end - time.monotonic()
                assert left > 0, "Máy 102 không nhận được tin"
                self.changed.wait(left)


def say(text, ident=None):
    ident = ident or os.urandom(16).hex()
    body = json.dumps({"to": "101", "id": ident, "body": text}).encode()
    end = time.monotonic() + 40
    while time.monotonic() < end:
        started = time.monotonic()
        status, answer = call("POST", "/v1/live/messages", body)
        assert status == 200, (status, answer)
        if json.loads(answer)["delivered"]:
            return ident, time.monotonic() - started
        time.sleep(0.5)
    raise AssertionError("Ứng dụng không xác nhận tin")


def aad(ident, size):
    return f"call-gia-dinh/file/v1|{ident}|{size}|{(size + CHUNK - 1) // CHUNK}".encode()


def nonce(index):
    return bytes(8) + index.to_bytes(4, "big")


def offer(data, name, mime):
    ident, key = os.urandom(16).hex(), os.urandom(32)
    def encode(raw):
        return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()
    value = {"id": ident, "k": encode(key), "n": name, "s": str(len(data)), "m": mime}
    say(f"📎 {name}.\n#cgd-file:1:" + encode(json.dumps(value, ensure_ascii=False).encode()), ident)
    return ident, key


def upload(ident, key, data, stop_at=None):
    """Gửi mảnh theo nhu cầu của ứng dụng; stop_at để bỏ dở. Trả danh sách mảnh ứng dụng đã xin."""
    count, wanted = (len(data) + CHUNK - 1) // CHUNK, []
    end = time.monotonic() + 90
    while time.monotonic() < end:
        status, answer = call("GET", f"/v1/live/files/{ident}/next?to=101")
        if status == 204:
            continue
        assert status == 200, (status, answer)
        answer = json.loads(answer)
        if answer.get("done"):
            return wanted
        index = answer["next"]
        wanted.append(index)
        if stop_at is not None and index >= stop_at:
            return wanted
        assert index < count
        sealed = AESGCM(key).encrypt(nonce(index), data[index * CHUNK:(index + 1) * CHUNK], aad(ident, len(data)))
        status, answer = call("PUT", f"/v1/live/files/{ident}/{index}?to=101", sealed)
        assert status in (200, 409), (status, answer)
    raise AssertionError("Ứng dụng không nhận xong tệp")


def download(row):
    encoded = row["body"].split("#cgd-file:1:")[1]
    info = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
    assert info["id"] == row["id"]
    key, size, data = base64.urlsafe_b64decode(info["k"] + "="), int(info["s"]), b""
    for index in range((size + CHUNK - 1) // CHUNK):
        for _ in range(4):
            status, part = call("GET", f"/v1/live/files/{info['id']}/{index}?from=101")
            if status == 200:
                break
        assert status == 200, status
        data += AESGCM(key).decrypt(nonce(index), part, aad(info["id"], size))
    assert len(data) == size
    assert call("POST", f"/v1/live/files/{info['id']}/done?from=101", b"")[0] == 204
    return info, data


def stored(ident, name):
    """Nội dung tệp đã nhận trong kho riêng của ứng dụng; chờ tới khi đổi tên xong."""
    end = time.monotonic() + 15
    while time.monotonic() < end:
        listing = shell(f"run-as {PACKAGE} ls files/chat-files/{ident}", check=False).split("\n")
        if name in listing:
            return private(f"files/chat-files/{ident}/{name}")
        time.sleep(0.3)
    raise AssertionError("Không có tệp trong kho của ứng dụng")


# ----- Các bước -----

def prepare(apk):
    run("docker", "rm", "-f", CONTAINER, check=False)
    run("docker", "run", "-d", "--name", CONTAINER, "--tmpfs", "/data", "-p", "8100:8100", "voip-directory-test")
    for _ in range(40):
        if port_open():
            break
        time.sleep(0.5)
    run("docker", "exec", "-i", CONTAINER, "python3", "-", data=SEED.encode())
    run("adb", "install", "-r", "-g", apk)
    shell(f"am force-stop {PACKAGE}; pm clear {PACKAGE}")
    shell(f"pm grant {PACKAGE} android.permission.POST_NOTIFICATIONS", check=False)
    settings = f"""<?xml version="1.0" encoding="utf-8"?><map><string name="host">10.0.2.2</string>
<string name="extension">101</string><string name="password">kiemthu-khong-dung</string>
<boolean name="sip_tls" value="false" /><string name="directory_url">http://10.0.2.2:8100</string>
<string name="directory_token">{TOKENS['101']}</string></map>"""
    shell(f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/voip.xml'", settings.encode())
    shell(f"run-as {PACKAGE} sh -c 'cat > shared_prefs/update.xml'",
          b'<?xml version="1.0" encoding="utf-8"?><map><boolean name="auto_check" value="false" /></map>')
    shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    run("adb", "logcat", "-c")


def port_open():
    try:
        call("GET", "/", timeout=2)
        return True
    except OSError:
        return False


def text_both_ways(inbox):
    delays = []
    tap(lambda value: value == "Nhập tin nhắn")
    for index in range(5):
        shell(f"input text tin{index}")
        tap(exactly("Gửi"))
        when, row = inbox.wait(exactly(f"tin{index}"))
        log = run("adb", "logcat", "-d", "-s", "CallGiaDinh").decode(errors="replace")
        took = re.search(rf"CHAT id={row['id']} phase=live_sent elapsed_ms=(\d+)", log)
        time.sleep(0.5)
        if not took:
            log = run("adb", "logcat", "-d", "-s", "CallGiaDinh").decode(errors="replace")
            took = re.search(rf"CHAT id={row['id']} phase=live_sent elapsed_ms=(\d+)", log)
        assert took, "Tin không đi bằng kênh trực tiếp"
        delays.append(int(took[1]))
    print(f"PASS: ứng dụng gửi tin trực tiếp, tới lúc máy kia xác nhận: {delays} ms")
    back = [round(say(f"Chào lần {index} 👋")[1] * 1000) for index in range(5)]
    find(exactly("Chào lần 4 👋"))
    print(f"PASS: ứng dụng nhận tin trực tiếp, lưu và xác nhận: {back} ms")
    ident, _ = say("Không trùng")
    say("Không trùng", ident)
    time.sleep(1)
    assert labels(screen()).count("Không trùng") == 1
    print("PASS: cùng mã tin chỉ hiện một lần")


def receive_files(picture):
    ident, key = offer(picture, "Ảnh bé.jpg", "image/jpeg")
    upload(ident, key, picture)
    assert stored(ident, "Ảnh bé.jpg") == picture
    print(f"PASS: nhận ảnh {len(picture)} byte nguyên vẹn")

    data = os.urandom(CHUNK * 6 + 77)
    ident, key = offer(data, "../../xấu.pdf", "application/pdf")
    asked = upload(ident, key, data, stop_at=3)
    assert asked == [0, 1, 2, 3], asked
    shell(f"am force-stop {PACKAGE}")
    open_chat()
    asked = upload(ident, key, data)
    assert min(asked) == 3, asked
    folder = shell(f"run-as {PACKAGE} ls files/chat-files/{ident}").split("\n")[0]
    assert "/" not in folder and ".." not in folder, folder
    assert stored(ident, folder) == data
    print("PASS: tải tiếp từ mảnh đã có sau khi ứng dụng bị tắt; tên tệp độc hại được làm sạch")


def send_files(inbox, picture):
    data = os.urandom(CHUNK * 3 + 5)
    with tempfile.TemporaryDirectory() as folder:
        for name, content in (("cgdthu.bin", data), ("cgdanh.jpg", picture)):
            path = os.path.join(folder, name)
            with open(path, "wb") as output:
                output.write(content)
            place = "/sdcard/Download/" if name.endswith("bin") else "/sdcard/Pictures/"
            shell(f"mkdir -p {place}")
            run("adb", "push", path, place + name)
            shell(f"content call --method scan_file --uri content://media --arg {place}{name}", check=False)
    time.sleep(2)
    open_chat()
    tap(exactly("Đính kèm"))
    tap(exactly("Tệp"))
    tap(lambda value: value.startswith("cgdthu.bin"))
    _, row = inbox.wait(lambda body: "#cgd-file:1:" in body and "cgdthu.bin" in body)
    started = time.monotonic()
    info, got = download(row)
    assert hashlib.sha256(got).digest() == hashlib.sha256(data).digest() and info["n"] == "cgdthu.bin"
    find(lambda value: value.startswith("Đã nhận"))
    print(f"PASS: gửi tệp {len(data)} byte nguyên vẹn trong {time.monotonic() - started:.1f} giây, báo Đã nhận")

    tap(exactly("Đính kèm"))
    tap(exactly("Ảnh"))
    tap(lambda value: value.startswith(("Photo taken", "Ảnh chụp")) or value.startswith("Media item"), 30)
    tap(lambda value: re.match(r"(Add|Done|Thêm|Xong)\b", value) is not None)
    _, row = inbox.wait(lambda body: "#cgd-file:1:" in body and "cgdthu.bin" not in body)
    info, got = download(row)
    assert info["m"] == "image/jpeg" and got[:2] == b"\xff\xd8" and b"Exif" not in got[:4096], info["m"]
    print(f"PASS: gửi ảnh qua trình chọn ảnh, {len(picture)} byte thành {len(got)} byte JPEG không còn EXIF")


def main():
    picture = run("docker", "run", "--rm", "--entrypoint", "python3", "voip-directory-test", "-c", (
        "import sys;from PIL import Image;i=Image.effect_noise((3000,2000),30).convert('RGB');e=i.getexif();"
        "e[0x112]=6;i.save(sys.stdout.buffer,'JPEG',quality=85,exif=e)"))
    try:
        prepare(sys.argv[1])
        inbox = Inbox()
        open_chat()
        time.sleep(2)
        text_both_ways(inbox)
        receive_files(picture)
        send_files(inbox, picture)
        log = run("adb", "logcat", "-d", "-b", "crash").decode(errors="replace")
        assert PACKAGE not in log, log[-3000:]
        print("PASS: không có lần sập nào")
    except BaseException:
        log = run("adb", "logcat", "-d", "-v", "time", "-s", "CallGiaDinh", "AndroidRuntime:E", "WM-WorkerWrapper",
                  check=False)
        print(log.decode(errors="replace")[-6000:], file=sys.stderr)
        print(run("docker", "logs", CONTAINER, check=False).decode(errors="replace")[-1500:], file=sys.stderr)
        raise
    finally:
        run("docker", "rm", "-f", CONTAINER, check=False)


if __name__ == "__main__":
    main()
