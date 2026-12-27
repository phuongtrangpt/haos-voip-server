"""push.py: chọn đường gửi, AGI theo token và xử lý UNREGISTERED của FCM. Cần Linux (fcntl)."""

import base64
import io
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import push
import targets

CALL = "a" * 32
TOKEN = "test_directory_token_102_abcdefgh"
HERE = Path(__file__)   # tệp tồn tại: đóng vai voip-firebase.json


class AgiTest(unittest.TestCase):
    def run_agi(self, token, key_exists=True, send=None, options=None, route="relay"):
        output = io.StringIO()
        sender = MagicMock(side_effect=send, return_value=route)
        with patch.object(sys, "argv", ["/push.py", "102", CALL, "101"]), \
                patch.object(sys, "stdin", io.StringIO("agi_request: x\n\n" + "200 result=1\n" * 4)), \
                patch.object(sys, "stdout", output), patch.object(sys, "stderr", io.StringIO()), \
                patch.object(targets, "load_options", return_value=options or {}), \
                patch.object(targets, "resolve", return_value=token) as resolve, \
                patch.object(push, "KEY_FILE", HERE if key_exists else Path("/missing")), \
                patch.object(push, "send", sender):
            push.main()
        return output.getvalue().splitlines(), sender, resolve

    def test_no_token_means_direct_dial(self):
        lines, sender, _ = self.run_agi(None)
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 0"])
        sender.assert_not_called()

    def test_token_marks_target_before_sending(self):
        lines, sender, _ = self.run_agi(TOKEN, route="fcm")
        self.assertEqual(lines[:2], ["SET VARIABLE VOIP_PUSH_TARGET 1", "SET VARIABLE VOIP_PUSH_SENT 1"])
        self.assertIn('VOIP_PUSH_RESULT "FCM_ACCEPTED', lines[2])
        self.assertNotIn("via=relay", lines[2])
        self.assertEqual(sender.call_args.kwargs["token"], TOKEN)
        self.assertNotIn(TOKEN, "".join(lines))

    def test_failed_send_keeps_push_route(self):
        lines, _, _ = self.run_agi(TOKEN, send=RuntimeError("x"))
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 1",
                                 'SET VARIABLE VOIP_PUSH_RESULT "RuntimeError"'])

    def test_relay_success_is_logged_with_via_field(self):
        lines, _, _ = self.run_agi(TOKEN, key_exists=False, route="relay")
        self.assertEqual(lines[:2], ["SET VARIABLE VOIP_PUSH_TARGET 1", "SET VARIABLE VOIP_PUSH_SENT 1"])
        self.assertIn('VOIP_PUSH_RESULT "FCM_ACCEPTED', lines[2])
        self.assertIn("via=relay", lines[2])

    def test_relay_rejection_has_its_own_label(self):
        lines, _, _ = self.run_agi(TOKEN, key_exists=False,
                                   send=push.RelayRejected(503), route="relay")
        self.assertEqual(lines[-1], 'SET VARIABLE VOIP_PUSH_RESULT "RELAY_HTTP_503"')

    def test_disabled_relay_and_no_key_keeps_calls_direct_without_lookup(self):
        lines, sender, resolve = self.run_agi(TOKEN, key_exists=False, options={"push_relay": ""})
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 0"])
        sender.assert_not_called()
        resolve.assert_not_called()   # không có kênh nào thì không hỏi danh bạ, gọi SIP ngay

    def test_missing_key_uses_relay_by_default(self):
        lines, sender, _ = self.run_agi(TOKEN, key_exists=False, options={}, route="relay")
        self.assertEqual(sender.call_args.kwargs["token"], TOKEN)
        self.assertEqual(lines[0], "SET VARIABLE VOIP_PUSH_TARGET 1")


class ChatAgiTest(unittest.TestCase):
    def run_chat(self, id_answer):
        output = io.StringIO()
        body = base64.b64encode("Chào".encode()).decode()
        with patch.object(sys, "argv", ["/push.py", "chat", "101", "102"]), \
                patch.object(sys, "stdin",
                             io.StringIO(f"agi_request: x\n\n200 result=1 ({body})\n{id_answer}")), \
                patch.object(sys, "stdout", output), patch.object(push, "send") as sender:
            push.main()
        self.assertEqual(output.getvalue().splitlines(),
                         ["GET FULL VARIABLE ${VOIP_CHAT_BODY}", "GET VARIABLE VOIP_CHAT_ID"])
        sender.assert_called_once()
        self.assertEqual(sender.call_args.args[0], "102")
        self.assertEqual(sender.call_args.kwargs, {"chat": ("101", "Chào")})
        return sender.call_args.args[1]

    def answer(self, body):
        escaped = body.replace("~", "~0").replace(")", "~1")
        return f"200 result=1 ({base64.b64encode(escaped.encode()).decode()})\n"

    def test_body_is_restored_exactly(self):
        for body in ("vui :) hẹn 8:30 nhé", "~0 ~1 ~) )~", " a\n\tb) ", ")" * 1000, "~" * 1000):
            with self.subTest(body=body[:20]):
                self.assertEqual(push.decode_chat_body(self.answer(body)), body)

    def test_unreadable_body_is_logged_without_content(self):
        for answer in ("200 result=0\n", "200 result=1 ()\n", "", self.answer(" \n"),
                       self.answer("bimat" * 201), "200 result=1 (YmltYXQ)\n", "200 result=1 (/w==)\n"):
            errors = io.StringIO()
            with self.subTest(answer=answer[:30]), \
                    patch.object(sys, "argv", ["/push.py", "chat", "101", "102"]), \
                    patch.object(sys, "stdin", io.StringIO(f"agi_request: x\n\n{answer}200 result=0\n")), \
                    patch.object(sys, "stdout", io.StringIO()), patch.object(sys, "stderr", errors), \
                    patch.object(push, "send") as sender:
                push.main()
                sender.assert_not_called()
                self.assertRegex(errors.getvalue(), r"\AVoIP chat push failed: [A-Za-z_]+\n\Z")
                self.assertNotIn("bimat", errors.getvalue())

    def test_app_message_id_is_used(self):
        self.assertEqual(self.run_chat(f"200 result=1 ({CALL})\n"), CALL)

    def test_missing_or_malformed_id_is_replaced(self):
        for answer in ("200 result=0\n", "200 result=1 ()\n", "", f"200 result=1 ({CALL}a)\n",
                       f"200 result=1 ({CALL.upper()})\n", f"200 result=1 ({CALL[1:]})\n",
                       f"200 result=1 ({CALL}) x)\n"):
            with self.subTest(answer=answer):
                chat_id = self.run_chat(answer)
                self.assertRegex(chat_id, r"\A[a-f0-9]{32}\Z")
                self.assertNotEqual(chat_id, CALL)


class MessageTest(unittest.TestCase):
    def test_incoming_call_stays_deliverable_until_ring_deadline(self):
        android = push.message(TOKEN, "102", CALL, "101")["message"]["android"]
        self.assertEqual(android, {"priority": "high", "ttl": "60s"})

    def test_fcm_payload_keys_are_unchanged(self):
        data = push.message(TOKEN, "102", CALL, "101")["message"]["data"]
        self.assertEqual(list(data), ["event", "extension", "call", "deadline", "caller"])
        self.assertEqual(data["event"], "incoming_call")


class UnregisteredTest(unittest.TestCase):
    def send(self, status, error_code):
        body = json.dumps({"error": {"details": [{"errorCode": error_code}]}}).encode()
        error = HTTPError("https://fcm.invalid", status, "x", {}, io.BytesIO(body))
        with patch.object(push, "KEY_FILE", HERE), \
                patch.object(push, "firebase_access", return_value=("project", "access")), \
                patch.object(push, "urlopen", side_effect=error), \
                patch.object(targets, "invalidate") as invalidate:
            with self.assertRaises(HTTPError):
                push.send("102", CALL, token=TOKEN, options={"extensions": []})
        return invalidate

    def test_unregistered_invalidates_the_used_token(self):
        self.send(404, "UNREGISTERED").assert_called_once_with("102", TOKEN, {"extensions": []})

    def test_other_errors_keep_the_token(self):
        self.send(400, "INVALID_ARGUMENT").assert_not_called()


if __name__ == "__main__":
    unittest.main()
