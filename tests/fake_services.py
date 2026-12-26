"""Danh bạ giả (cổng 8101) và Supervisor giả (cổng 8102) cho bài kiểm thử trong container."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import threading

SECRET = "test_internal_secret_0123456789abcdef"
SUPERVISOR_TOKEN = "test_supervisor_token"
TOKENS = {"102": "test_directory_token_102_abcdefgh"}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, value=None):
        body = b"" if value is None else json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authorized(self, secret):
        return self.headers.get("Authorization") == f"Bearer {secret}"


class Directory(Handler):
    def do_GET(self):
        match = re.fullmatch(r"/internal/v1/push-targets/([0-9]+)", self.path)
        if not self.authorized(SECRET) or not match:
            return self.reply(401)
        token = TOKENS.get(match[1])
        self.reply(200, {"version": 1, "number": match[1], "push_token": token,
                         "managed": token is not None, "updated_at": 1 if token else None})

    def do_POST(self):
        if self.path == "/internal/v1/pair":
            # Ghép đôi không có Bearer: danh bạ chỉ nhận đúng mã đã cấu hình.
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            return self.reply(204 if body.get("secret") == SECRET else 409)
        self.reply(204 if self.authorized(SECRET) else 401)


class Supervisor(Handler):
    options = None

    def do_GET(self):
        if not self.authorized(SUPERVISOR_TOKEN) or self.path != "/addons/self/info":
            return self.reply(403)
        self.reply(200, {"result": "ok", "data": {"options": Supervisor.options,
                                                  "hostname": "local-voip-server"}})

    def do_POST(self):
        if not self.authorized(SUPERVISOR_TOKEN) or self.path != "/addons/self/options":
            return self.reply(403)
        body = self.rfile.read(int(self.headers["Content-Length"]))
        Supervisor.options = json.loads(body)["options"]
        self.reply(200, {"result": "ok", "data": {}})


if __name__ == "__main__":
    Supervisor.options = json.loads(Path("/data/options.json").read_text())
    directory = ThreadingHTTPServer(("0.0.0.0", 8101), Directory)
    threading.Thread(target=directory.serve_forever, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", 8102), Supervisor).serve_forever()
