"""Cầu nối push (docs/cau-noi-push.md): niêm phong theo vector hợp đồng, chọn đường, 410, chuyển hướng.

Cần Linux (push.py dùng fcntl) và thư viện cryptography (có trong image add-on, Alpine py3-cryptography).
"""

import base64
import importlib.util
import io
import json
from pathlib import Path
import socket
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import push
import targets

HAS_CRYPTO = importlib.util.find_spec("cryptography") is not None
SKIP_REASON = "cần thư viện cryptography (py3-cryptography trong image add-on)"

# Vector trong docs/cau-noi-push.md mục 3. Java phải cho cùng kết quả.
VECTOR_PASSWORD = "mat-khau-kiem-thu-0123456789"
VECTOR_NONCE = bytes.fromhex("000102030405060708090a0b")
VECTOR_DATA = {"event": "chat_message", "extension": "102", "body": "Chào"}
VECTOR_BOX = ("AAECAwQFBgcICQoLdSitfMvcsjcwvizA607BET-W8PZ2fM7nPe2v8ohU1u8xrbiJJA1llC5ZvKjlJzU3ceCi0WmMGylo2Q_99ticqf-S3iHN4sKxYg")

CALL = "b" * 32
TOKEN = "test_directory_token_102_abcdefgh"
PASSWORD = "test_only_password_102_abcdefgh"
RELAY = "https://push.example.test"
HERE = Path(__file__)


def unseal(box, password, number):
    """Giải mã theo hợp đồng (chỉ dùng trong kiểm thử để đối chiếu bản rõ)."""
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.kdf.hkdf import HKDF

    raw = base64.urlsafe_b64decode(box + "=" * (-len(box) % 4))
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=push.RELAY_SALT,
               info=number.encode()).derive(password.encode())
    return json.loads(AESGCM(key).decrypt(raw[:12], raw[12:], push.RELAY_AAD))


@unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
class SealTest(unittest.TestCase):
    def test_matches_contract_vector(self):
        box = push.seal(VECTOR_DATA, VECTOR_PASSWORD, "102", nonce=VECTOR_NONCE)
        self.assertEqual(box, VECTOR_BOX)

    def test_round_trip_restores_fcm_data_dict(self):
        data, _ = push.event_data("102", CALL, caller="101")
        self.assertEqual(unseal(push.seal(data, PASSWORD, "102"), PASSWORD, "102"), data)

    def test_wrong_number_or_password_cannot_open(self):
        from cryptography.exceptions import InvalidTag

        box = push.seal(VECTOR_DATA, VECTOR_PASSWORD, "102")
        with self.assertRaises(InvalidTag):
            unseal(box, VECTOR_PASSWORD, "103")
        with self.assertRaises(InvalidTag):
            unseal(box, "sai-mat-khau-0123456789", "102")

    def test_rejects_non_string_values(self):
        with self.assertRaises(ValueError):
            push.seal({"event": "x", "deadline": 5}, PASSWORD, "102")

    def test_box_fits_the_relay_limits(self):
        body = "x" * 1000
        box = push.seal({"event": "chat_message", "extension": "102", "id": CALL,
                         "sender": "101", "body": body}, PASSWORD, "102")
        self.assertRegex(box, r"[A-Za-z0-9_-]{40,3400}")


class RouteTest(unittest.TestCase):
    def test_default_relay_when_key_is_missing_from_old_installs(self):
        self.assertEqual(push.relay_url({}), push.DEFAULT_RELAY)

    def test_empty_value_turns_relay_off(self):
        self.assertEqual(push.relay_url({"push_relay": ""}), "")
        self.assertEqual(push.relay_url({"push_relay": None}), "")

    def test_only_https_without_path_is_accepted(self):
        for bad in ("http://push.example.test", "https://push.example.test/path/../x",
                    "https://user:pw@push.example.test", "https://push.example.test\nX: y",
                    "ftp://push.example.test", 5):
            with patch("builtins.print"):   # cảnh báo đi ra stderr, không cần xem ở đây
                self.assertEqual(push.relay_url({"push_relay": bad}), "", bad)
        self.assertEqual(push.relay_url({"push_relay": "https://push.example.test/"}),
                         "https://push.example.test")

    def test_firebase_key_wins_and_relay_is_never_used(self):
        with patch.object(push, "KEY_FILE", HERE):
            self.assertEqual(push.choose_route({"push_relay": RELAY}), "fcm")

    def test_relay_when_no_key(self):
        with patch.object(push, "KEY_FILE", Path("/missing/voip-firebase.json")):
            self.assertEqual(push.choose_route({"push_relay": RELAY}), "relay")
            self.assertIsNone(push.choose_route({"push_relay": ""}))

    def test_key_present_never_calls_relay_even_when_fcm_fails(self):
        with patch.object(push, "KEY_FILE", HERE), \
                patch.object(push, "firebase_access", side_effect=OSError("mạng")), \
                patch.object(push, "post_relay") as relay, \
                patch.object(targets, "invalidate"):
            with self.assertRaises(OSError):
                push.send("102", CALL, token=TOKEN, options={"push_relay": RELAY, "extensions": []})
        relay.assert_not_called()

    def test_event_ttls_match_the_contract(self):
        self.assertEqual(push.event_data("102", CALL)[1], 60)
        self.assertEqual(push.event_data("102", CALL, cancel=True)[1], 60)
        self.assertEqual(push.event_data("102", CALL, missed="101")[1], 3600)
        self.assertEqual(push.event_data("102", CALL, chat=("101", "x"))[1], 86400)
        self.assertEqual(push.event_data("102", CALL, cancel=True)[0]["event"], "cancel_call")


class RelayHttpTest(unittest.TestCase):
    """Chạy cầu nối giả trên cổng cục bộ để kiểm tra hình thức gói tin và mã trả lời."""

    def setUp(self):
        self.requests = []
        self.agents = []
        self.status = 200
        self.location = None
        outer = self

        class Fake(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                outer.agents.append(self.headers.get("User-Agent"))
                outer.requests.append((self.path, self.headers.get("Content-Type"), json.loads(body)))
                if outer.location:
                    self.send_response(302)
                    self.send_header("Location", outer.location)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                payload = b'{"version":1}' if outer.status == 200 else b'{"error":{"code":"x"}}'
                self.send_response(outer.status)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Fake)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"

    def post(self, data=None, ttl=60):
        data = data or {"event": "incoming_call", "extension": "102", "call": CALL,
                        "deadline": "1"}
        timings = {}
        push.post_relay(self.base, TOKEN, "102", PASSWORD, data, ttl, timings)
        return timings

    @unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
    def test_body_has_only_token_box_and_ttl(self):
        self.post(ttl=3600)
        path, content_type, body = self.requests[0]
        self.assertEqual(path, "/v1/push")
        self.assertEqual(content_type, "application/json")
        self.assertEqual(set(body), {"token", "box", "ttl"})
        self.assertEqual(body["ttl"], 3600)
        self.assertEqual(body["token"], TOKEN)
        self.assertNotIn(PASSWORD, json.dumps(body))
        self.assertEqual(unseal(body["box"], PASSWORD, "102")["call"], CALL)

    @unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
    def test_gone_token_raises_410(self):
        self.status = 410
        with self.assertRaises(push.RelayRejected) as caught:
            self.post()
        self.assertEqual(caught.exception.code, 410)

    @unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
    def test_redirect_is_not_followed(self):
        target_hits = []
        outer = self

        class Target(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                target_hits.append(self.path)
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.end_headers()

        target = ThreadingHTTPServer(("127.0.0.1", 0), Target)
        threading.Thread(target=target.serve_forever, daemon=True).start()
        self.addCleanup(target.server_close)
        self.addCleanup(target.shutdown)
        self.location = f"http://127.0.0.1:{target.server_address[1]}/steal"
        with self.assertRaises(push.RelayRejected) as caught:
            self.post()
        self.assertEqual(caught.exception.code, 302)
        self.assertEqual(target_hits, [])

    @unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
    def test_sends_named_user_agent_not_the_python_default(self):
        # Cloudflare chặn User-Agent mặc định Python-urllib (1010). Phải gửi đúng tên cố định.
        self.post()
        self.assertEqual(self.agents, [push.RELAY_USER_AGENT])
        self.assertTrue(push.RELAY_USER_AGENT.startswith("CallGiaDinh-VoIP"))
        self.assertNotIn("Python-urllib", push.RELAY_USER_AGENT)

    def test_relay_error_labels_carry_http_code_without_url(self):
        self.assertEqual(push._label(push.RelayRejected(403)), "RELAY_HTTP_403")
        self.assertEqual(push._label(push.RelayRejected(410)), "RELAY_HTTP_410")
        self.assertEqual(push._label(ValueError("https://secret.example/?token=abc")), "ValueError")

    def test_cancel_and_missed_paths_log_relay_http_code(self):
        # Đường --missed và --cancel phải ghi RELAY_HTTP_<mã>, như đường cuộc gọi đến.
        for argv in (["push.py", "--missed", "101", "102"], ["push.py", "--cancel", "102", "a" * 32]):
            err = io.StringIO()
            with patch.object(push, "send", side_effect=push.RelayRejected(403)), \
                    patch.object(sys, "argv", argv), patch("sys.stderr", err):
                push.main()
            self.assertIn("RELAY_HTTP_403", err.getvalue(), argv)
            self.assertNotIn("://", err.getvalue(), argv)

    def test_timeout_is_bounded(self):
        self.assertLessEqual(push.RELAY_TIMEOUT, 4)


class RelayFlowTest(unittest.TestCase):
    """Luồng đầy đủ của AGI với cầu nối: không lộ token, mật khẩu hay gói tin ra log."""

    @unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
    def test_send_seals_for_the_callee_and_logs_nothing_secret(self):
        options = {"push_relay": RELAY, "extensions": [{"number": "102", "password": PASSWORD}]}
        captured = {}

        def fake_post(relay, token, number, password, data, ttl, timings):
            captured.update(relay=relay, token=token, number=number, password=password,
                            data=data, ttl=ttl)
            captured["box"] = push.seal(data, password, number)
            timings["http_ms"] = 1

        out, err = io.StringIO(), io.StringIO()
        with patch.object(push, "KEY_FILE", Path("/missing/voip-firebase.json")), \
                patch.object(push, "post_relay", side_effect=fake_post), \
                patch.object(targets, "invalidate"), \
                patch("sys.stdout", out), patch("sys.stderr", err):
            route = push.send("102", CALL, caller="101", token=TOKEN, options=options, timings={})
        self.assertEqual(route, "relay")
        self.assertEqual(captured["relay"], RELAY)
        self.assertEqual(captured["ttl"], 60)
        self.assertEqual(captured["data"]["caller"], "101")
        self.assertEqual(unseal(captured["box"], PASSWORD, "102"), captured["data"])
        logged = out.getvalue() + err.getvalue()
        for secret in (TOKEN, PASSWORD, captured["box"]):
            self.assertNotIn(secret, logged)

    def test_missing_callee_password_is_an_error_not_a_guess(self):
        with patch.object(push, "KEY_FILE", Path("/missing/voip-firebase.json")), \
                patch.object(push, "post_relay") as relay:
            with self.assertRaises(ValueError):
                push.send("102", CALL, token=TOKEN, options={"push_relay": RELAY, "extensions": []})
        relay.assert_not_called()

    def test_relay_410_invalidates_the_used_token(self):
        options = {"push_relay": RELAY, "extensions": [{"number": "102", "password": PASSWORD}]}
        with patch.object(push, "KEY_FILE", Path("/missing/voip-firebase.json")), \
                patch.object(push, "post_relay", side_effect=push.RelayRejected(410)), \
                patch.object(targets, "invalidate") as invalidate:
            with self.assertRaises(push.RelayRejected):
                push.send("102", CALL, token=TOKEN, options=options)
        invalidate.assert_called_once_with("102", TOKEN, options)

    def test_relay_other_errors_keep_the_token(self):
        options = {"push_relay": RELAY, "extensions": [{"number": "102", "password": PASSWORD}]}
        with patch.object(push, "KEY_FILE", Path("/missing/voip-firebase.json")), \
                patch.object(push, "post_relay", side_effect=push.RelayRejected(503)), \
                patch.object(targets, "invalidate") as invalidate:
            with self.assertRaises(push.RelayRejected):
                push.send("102", CALL, token=TOKEN, options=options)
        invalidate.assert_not_called()


class LazyImportTest(unittest.TestCase):
    def test_cryptography_is_not_imported_by_the_direct_path(self):
        code = ("import sys; sys.path.insert(0, %r); import push; "
                "print('cryptography' in sys.modules, 'google.auth' in sys.modules)"
                % str(Path(__file__).resolve().parents[1] / "voip_server"))
        result = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, timeout=30)
        self.assertEqual(result.stdout.strip(), "False False", result.stderr)


if __name__ == "__main__":
    unittest.main()
