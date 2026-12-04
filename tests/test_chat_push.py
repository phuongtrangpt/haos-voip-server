import base64
from contextlib import redirect_stderr, redirect_stdout
import io
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import push


class ChatPushTest(unittest.TestCase):
    def exercise_chat(self, encoded, header, side_effect=None):
        source = io.StringIO(f"agi_request: push.py\n\n200 result=1 ({encoded})\n{header}\n")
        output, log = io.StringIO(), io.StringIO()
        with patch.object(sys, "argv", ["push.py", "chat", "101", "102"]), \
                patch.object(sys, "stdin", source), \
                patch.object(push, "send", side_effect=side_effect) as send, \
                redirect_stdout(output), redirect_stderr(log):
            push.main()
        return send, output.getvalue(), log.getvalue()

    def test_preserves_unicode_and_correlates_trace_without_changing_receipt_identity(self):
        body = "Tiếng Việt 📞"
        trace_id = "a" * 32
        encoded = base64.b64encode(body.encode()).decode()
        send, output, log = self.exercise_chat(encoded, f"200 result=1 ({trace_id})")
        destination, receipt_id = send.call_args.args
        self.assertEqual(destination, "102")
        self.assertRegex(receipt_id, r"^[a-f0-9]{32}$")
        self.assertNotEqual(receipt_id, trace_id)
        self.assertEqual(send.call_args.kwargs["chat"], ("101", body, trace_id))
        self.assertEqual(output, "GET VARIABLE VOIP_CHAT_BODY\nGET VARIABLE VOIP_CHAT_ID\n")
        self.assertIn(f"id={trace_id} result=fcm_accepted", log)
        self.assertNotIn(body, log)

    def test_legacy_client_without_trace_header_still_delivers(self):
        send, _, log = self.exercise_chat("SGk=", "200 result=0")
        _, receipt_id = send.call_args.args
        self.assertEqual(send.call_args.kwargs["chat"], ("101", "Hi", receipt_id))
        self.assertIn(f"id={receipt_id} result=fcm_accepted", log)

    def test_push_error_only_logs_the_error_type(self):
        send, _, log = self.exercise_chat("SGk=", "200 result=0",
                                         side_effect=TimeoutError("secret transport detail"))
        send.assert_called_once()
        self.assertIn("result=TimeoutError", log)
        self.assertNotIn("secret transport detail", log)
