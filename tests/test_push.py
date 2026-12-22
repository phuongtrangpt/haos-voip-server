"""push.py: biến AGI theo token, và xử lý UNREGISTERED của FCM. Cần Linux (fcntl)."""

import io
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import push
import targets

CALL = "a" * 32
TOKEN = "test_directory_token_102_abcdefgh"


class AgiTest(unittest.TestCase):
    def run_agi(self, token, key_exists=True, send=None):
        output = io.StringIO()
        with patch.object(sys, "argv", ["/push.py", "102", CALL, "101"]), \
                patch.object(sys, "stdin", io.StringIO("agi_request: x\n\n" + "200 result=1\n" * 4)), \
                patch.object(sys, "stdout", output), patch.object(sys, "stderr", io.StringIO()), \
                patch.object(targets, "load_options", return_value={}), \
                patch.object(targets, "resolve", return_value=token), \
                patch.object(push, "KEY_FILE", Path(__file__) if key_exists else Path("/missing")), \
                patch.object(push, "send", side_effect=send) as sender:
            push.main()
        return output.getvalue().splitlines(), sender

    def test_no_token_means_direct_dial(self):
        lines, sender = self.run_agi(None)
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 0"])
        sender.assert_not_called()

    def test_token_marks_target_before_sending(self):
        lines, sender = self.run_agi(TOKEN)
        self.assertEqual(lines[:2], ["SET VARIABLE VOIP_PUSH_TARGET 1", "SET VARIABLE VOIP_PUSH_SENT 1"])
        self.assertIn('VOIP_PUSH_RESULT "FCM_ACCEPTED', lines[2])
        self.assertEqual(sender.call_args.kwargs["token"], TOKEN)
        self.assertNotIn(TOKEN, "".join(lines))

    def test_failed_send_keeps_push_route(self):
        lines, _ = self.run_agi(TOKEN, send=RuntimeError("x"))
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 1",
                                 'SET VARIABLE VOIP_PUSH_RESULT "RuntimeError"'])

    def test_without_firebase_key_calls_stay_direct(self):
        lines, sender = self.run_agi(TOKEN, key_exists=False)
        self.assertEqual(lines, ["SET VARIABLE VOIP_PUSH_TARGET 0"])
        sender.assert_not_called()


class MessageTest(unittest.TestCase):
    def test_incoming_call_stays_deliverable_until_ring_deadline(self):
        android = push.message(TOKEN, "102", CALL, "101")["message"]["android"]
        self.assertEqual(android, {"priority": "high", "ttl": "60s"})


class UnregisteredTest(unittest.TestCase):
    def send(self, status, error_code):
        body = json.dumps({"error": {"details": [{"errorCode": error_code}]}}).encode()
        error = HTTPError("https://fcm.invalid", status, "x", {}, io.BytesIO(body))
        with patch.object(push, "firebase_access", return_value=("project", "access")), \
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
