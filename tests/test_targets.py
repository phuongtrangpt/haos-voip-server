"""Bảng chọn Push token (PLAN-V0.2 mục 3.4) với danh bạ giả thật qua HTTP. Cần Linux (fcntl)."""

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import socket
import stat
import sys
from tempfile import TemporaryDirectory
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import targets

SECRET = "test_internal_secret_0123456789abcdef"
DYNAMIC = "test_directory_token_102_abcdefgh"
MANUAL = "test_manual_token_102_abcdefghij"


class FakeDirectory(BaseHTTPRequestHandler):
    status = 200
    value = {}
    delay = 0
    requests = []

    def log_message(self, *args):
        pass

    def handle_one(self, body=None):
        FakeDirectory.requests.append((self.command, self.path, self.headers.get("Authorization"), body))
        time.sleep(FakeDirectory.delay)
        data = json.dumps(FakeDirectory.value).encode()
        try:
            self.send_response(204 if body is not None else FakeDirectory.status)
            self.send_header("Content-Length", "0" if body is not None else str(len(data)))
            self.end_headers()
            if body is None:
                self.wfile.write(data)
        except OSError:
            pass

    def do_GET(self):
        self.handle_one()

    def do_POST(self):
        self.handle_one(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))


class TargetTest(unittest.TestCase):
    def setUp(self):
        FakeDirectory.status, FakeDirectory.delay, FakeDirectory.requests = 200, 0, []
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), FakeDirectory)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.cache = Path(temporary.name) / "push-cache.json"
        self.options = {
            "internal_secret": SECRET,
            "directory_url": f"http://127.0.0.1:{self.server.server_address[1]}",
            "extensions": [{"number": "102", "push_token": MANUAL}, {"number": "103"}],
        }

    def answer(self, token, managed, status=200):
        FakeDirectory.status = status
        FakeDirectory.value = {"version": 1, "number": "102", "push_token": token, "managed": managed}

    def resolve(self, number="102"):
        return targets.resolve(number, self.options, self.cache)

    def down(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.options["directory_url"] = f"http://127.0.0.1:{sock.getsockname()[1]}"

    def test_directory_token_is_used_and_cached_privately(self):
        self.answer(DYNAMIC, True)
        self.assertEqual(self.resolve(), DYNAMIC)
        self.assertEqual(FakeDirectory.requests[0][:3],
                         ("GET", "/internal/v1/push-targets/102", f"Bearer {SECRET}"))
        self.assertEqual(stat.S_IMODE(self.cache.stat().st_mode), 0o600)
        self.down()
        self.assertEqual(self.resolve(), DYNAMIC)

    def test_revoked_managed_token_never_falls_back(self):
        self.answer(DYNAMIC, True)
        self.resolve()
        self.answer(None, True)
        self.assertIsNone(self.resolve())
        self.assertNotIn(DYNAMIC, self.cache.read_text())
        self.down()
        self.assertIsNone(self.resolve())

    def test_unmanaged_or_unknown_uses_manual_fallback(self):
        self.answer(None, False)
        self.assertEqual(self.resolve(), MANUAL)
        self.assertIsNone(self.resolve("103"))
        self.answer(None, False, status=404)
        self.assertEqual(self.resolve(), MANUAL)

    def test_no_answer_without_cache_uses_fallback(self):
        self.down()
        self.assertEqual(self.resolve(), MANUAL)
        self.assertIsNone(self.resolve("103"))

    def test_server_error_counts_as_no_answer(self):
        self.answer(DYNAMIC, True)
        self.resolve()
        self.answer(None, False, status=500)
        self.assertEqual(self.resolve(), DYNAMIC)

    def test_slow_directory_is_abandoned_after_800ms(self):
        FakeDirectory.delay = 3
        started = time.monotonic()
        self.assertEqual(self.resolve(), MANUAL)
        self.assertLess(time.monotonic() - started, 1.2)

    def test_missing_or_short_secret_disables_link(self):
        for secret in ("", "short"):
            self.options["internal_secret"] = secret
            self.assertEqual(self.resolve(), MANUAL)
        self.assertEqual(FakeDirectory.requests, [])

    def test_invalidate_sends_hash_and_drops_only_matching_cache(self):
        self.answer(DYNAMIC, True)
        self.resolve()
        targets.invalidate("102", MANUAL, self.options, self.cache)
        self.assertIn(DYNAMIC, self.cache.read_text())
        targets.invalidate("102", DYNAMIC, self.options, self.cache)
        self.assertNotIn(DYNAMIC, self.cache.read_text())
        method, path, _, body = FakeDirectory.requests[-1]
        self.assertEqual((method, path), ("POST", "/internal/v1/push-targets/102/invalidate"))
        self.assertEqual(body, {"token_sha256": hashlib.sha256(DYNAMIC.encode()).hexdigest()})


if __name__ == "__main__":
    unittest.main()
