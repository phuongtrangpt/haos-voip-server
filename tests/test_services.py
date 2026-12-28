"""API nội bộ 8200 (provisioning, tạo máy lẻ) và ghép đôi với danh bạ. Cần Linux (fcntl qua targets gián tiếp)."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import admin
import services
import targets

SECRET = "test_internal_secret_0123456789abcdef"
PASSWORD = "mat-khau-api-101-abcdefgh1234"
OPTIONS = {
    "internet_host": "", "lan_ip": "192.168.230.10", "lan_subnet": "192.168.230.0/24",
    "internal_secret": SECRET,
    "extensions": [{"number": "101", "password": PASSWORD},
                   {"number": "102", "password": "mat-khau-api-102-abcdefgh1234"}],
}


def call(port, method, path, body=None, secret=SECRET):
    headers = {"Content-Type": "application/json"}
    if secret is not None:
        headers["Authorization"] = f"Bearer {secret}"
    data = None if body is None else json.dumps(body).encode()
    request = Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers, method=method)
    try:
        with urlopen(request, timeout=5) as response:
            return response.status, json.loads(response.read() or b"null")
    except HTTPError as error:
        return error.code, json.loads(error.read() or b"null")


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.server = services.api_server("127.0.0.1", SECRET, port=0)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.port = self.server.server_address[1]
        patcher = patch.object(targets, "load_options", return_value=OPTIONS)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_provisioning_returns_what_the_directory_needs(self):
        status, value = call(self.port, "GET", "/internal/v1/provisioning/101")
        self.assertEqual(status, 200)
        self.assertEqual(value, {"version": 1, "number": "101", "password": PASSWORD,
                                 "host": "192.168.230.10", "tls": False, "lan_ip": "192.168.230.10"})

    def test_provisioning_uses_internet_host_and_tls_flag(self):
        with patch.object(targets, "load_options", return_value=dict(OPTIONS, internet_host="voip.example.test")):
            _, value = call(self.port, "GET", "/internal/v1/provisioning/101")
        self.assertEqual((value["host"], value["tls"]), ("voip.example.test", True))

    def test_unknown_extension_is_404_and_bad_number_is_not_routed(self):
        self.assertEqual(call(self.port, "GET", "/internal/v1/provisioning/999")[0], 404)
        self.assertEqual(call(self.port, "GET", "/internal/v1/provisioning/10x")[0], 404)

    def test_wrong_or_missing_bearer_is_refused(self):
        self.assertEqual(call(self.port, "GET", "/internal/v1/provisioning/101", secret=None)[0], 401)
        self.assertEqual(call(self.port, "GET", "/internal/v1/provisioning/101", secret="sai")[0], 401)

    def test_create_extension_returns_201_then_200_without_password(self):
        with patch.object(admin, "create_extension", side_effect=[True, False]) as create:
            status, value = call(self.port, "POST", "/internal/v1/extensions", {"number": "103"})
            again = call(self.port, "POST", "/internal/v1/extensions", {"number": "103"})
        self.assertEqual((status, value), (201, {"version": 1, "number": "103", "created": True}))
        self.assertEqual(again[0], 200)
        self.assertEqual(create.call_count, 2)
        self.assertNotIn("password", json.dumps(value))

    def test_create_rejects_bad_input_without_touching_config(self):
        with patch.object(admin, "create_extension") as create:
            self.assertEqual(call(self.port, "POST", "/internal/v1/extensions", {"number": "1"})[0], 400)
            self.assertEqual(call(self.port, "POST", "/internal/v1/extensions", {"number": 103})[0], 400)
        create.assert_not_called()

    def test_save_failure_is_reported_as_503(self):
        with patch.object(admin, "create_extension", side_effect=OSError("x")):
            self.assertEqual(call(self.port, "POST", "/internal/v1/extensions", {"number": "103"})[0], 503)


class PairTest(unittest.TestCase):
    def serve(self, status, record):
        class Directory(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                record.append((self.path, self.headers.get("Authorization"),
                               json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                self.send_response(status)
                self.send_header("Content-Length", "0")
                self.end_headers()

        server = ThreadingHTTPServer(("127.0.0.1", 0), Directory)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return f"http://127.0.0.1:{server.server_address[1]}"

    def test_pair_posts_secret_without_bearer(self):
        seen = []
        base = self.serve(204, seen)
        self.assertEqual(services.pair_once(base, SECRET), 204)
        self.assertEqual(seen, [("/internal/v1/pair", None, {"secret": SECRET})])

    def test_conflict_and_bad_request_are_returned_as_codes(self):
        self.assertEqual(services.pair_once(self.serve(409, []), SECRET), 409)
        self.assertEqual(services.pair_once(self.serve(400, []), SECRET), 400)

    def test_redirect_from_directory_is_not_followed(self):
        seen = []
        target = self.serve(204, seen)

        class Redirect(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                self.send_response(307)
                self.send_header("Location", target + "/internal/v1/pair")
                self.send_header("Content-Length", "0")
                self.end_headers()

        server = ThreadingHTTPServer(("127.0.0.1", 0), Redirect)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.assertEqual(services.pair_once(f"http://127.0.0.1:{server.server_address[1]}", SECRET), 307)
        self.assertEqual(seen, [])

    def test_unreachable_directory_returns_none(self):
        self.assertIsNone(services.pair_once("http://127.0.0.1:1", SECRET, timeout=1))


class DnsmgrNudgeTest(unittest.TestCase):
    """Nhịp "dnsmgr refresh" của add-on: chỉ chạy ở chế độ Internet, lỗi không làm chết vòng lặp."""

    def test_lan_never_nudges_even_when_env_asks(self):
        self.assertEqual(services.dnsmgr_nudge_seconds(OPTIONS, {"VOIP_DNSMGR_NUDGE_SECONDS": "5"}), 0)

    def test_internet_nudges_every_60_seconds_by_default(self):
        options = dict(OPTIONS, internet_host="sip.example.net")
        self.assertEqual(services.dnsmgr_nudge_seconds(options, {}), 60)
        self.assertEqual(services.dnsmgr_nudge_seconds(options, {"VOIP_DNSMGR_NUDGE_SECONDS": "xyz"}), 60)

    def test_test_override_can_shorten_or_disable_internet_nudge(self):
        options = dict(OPTIONS, internet_host="sip.example.net")
        self.assertEqual(services.dnsmgr_nudge_seconds(options, {"VOIP_DNSMGR_NUDGE_SECONDS": "5"}), 5)
        self.assertEqual(services.dnsmgr_nudge_seconds(options, {"VOIP_DNSMGR_NUDGE_SECONDS": "0"}), 0)

    def test_loop_waits_for_asterisk_then_one_full_interval_before_first_refresh(self):
        calls, sleeps = [], []
        services.dnsmgr_loop(60, cli=lambda command: calls.append(command) or "",
                             sleep=sleeps.append, rounds=2)
        self.assertEqual(calls, ["core show uptime", "dnsmgr refresh", "dnsmgr refresh"])
        self.assertEqual(sleeps, [60, 60, 60])   # một chu kỳ đầu, rồi sau mỗi lần gọi

    def test_loop_retries_readiness_before_starting(self):
        attempts = iter([OSError("chưa chạy"), OSError("chưa chạy"), ""])
        calls, sleeps = [], []

        def cli(command):
            calls.append(command)
            if command == "core show uptime":
                outcome = next(attempts)
                if isinstance(outcome, Exception):
                    raise outcome
            return ""

        services.dnsmgr_loop(60, cli=cli, sleep=sleeps.append, rounds=1)
        self.assertEqual(sleeps, [5, 5, 60, 60])
        self.assertEqual(calls.count("core show uptime"), 3)
        self.assertEqual(calls.count("dnsmgr refresh"), 1)

    def test_loop_survives_failures_and_logs_only_transitions(self):
        outcomes = iter(["", OSError("tổng đài chưa sẵn sàng"), OSError("vẫn chưa"), "ok", "ok", OSError("lại")])
        sleeps = []

        def cli(command):
            outcome = next(outcomes)
            if isinstance(outcome, Exception):
                raise outcome
            return outcome

        with patch.object(services, "log") as log:
            services.dnsmgr_loop(60, cli=cli, sleep=sleeps.append, rounds=5)
        self.assertEqual(sleeps, [60] * 6)
        messages = [call.args[0] for call in log.call_args_list]
        self.assertEqual(len(messages), 3)   # bắt đầu lỗi, hồi phục, lỗi lại
        self.assertIn("sẽ thử lại (OSError)", messages[0])
        self.assertIn("hoạt động lại", messages[1])

    def test_loop_message_never_contains_error_text(self):
        def cli(command):
            if command == "core show uptime":
                return ""
            raise OSError("Asterisk không trả lời: /run/voip-server/secret")
        with patch.object(services, "log") as log:
            services.dnsmgr_loop(60, cli=cli, sleep=lambda seconds: None, rounds=2)
        text = "\n".join(call.args[0] for call in log.call_args_list)
        self.assertNotIn("secret", text)


class LoopTest(unittest.TestCase):
    class Stop(Exception):
        pass

    def one_round(self, loop, *args):
        with patch.object(services.time, "sleep", side_effect=self.Stop), \
                patch.object(services, "log") as log:
            with self.assertRaises(self.Stop):
                loop(*args)
        return log

    def test_pairing_logs_once_when_paired(self):
        options = dict(OPTIONS, directory_url="http://127.0.0.1:8101")
        with patch.object(targets, "load_options", return_value=options), \
                patch.object(services, "pair_once", return_value=204):
            log = self.one_round(services.pairing_loop)
        log.assert_called_once()
        self.assertIn("đã ghép", log.call_args[0][0])

    def test_pairing_without_directory_does_nothing(self):
        with patch.object(targets, "load_options", return_value=OPTIONS), \
                patch.object(services, "pair_once") as pair:
            self.one_round(services.pairing_loop)
        pair.assert_not_called()

    def test_tls_loop_applies_and_warns_without_secrets(self):
        options = dict(OPTIONS, internet_host="voip.example.test")
        with patch.object(targets, "load_options", return_value=options), \
                patch.object(admin, "apply_certificate", return_value="applied"), \
                patch.object(services.tls, "warning", return_value="Chứng chỉ TLS còn 5 ngày"):
            log = self.one_round(services.tls_loop)
        messages = " ".join(call[0][0] for call in log.call_args_list)
        self.assertIn("đã nạp chứng chỉ TLS mới", messages)
        self.assertIn("còn 5 ngày", messages)
        self.assertNotIn(PASSWORD, messages)
        self.assertNotIn(SECRET, messages)


if __name__ == "__main__":
    unittest.main()
