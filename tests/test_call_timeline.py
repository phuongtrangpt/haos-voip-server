import importlib.util
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("timeline", ROOT / "tools/merge_call_timeline.py")
timeline = importlib.util.module_from_spec(spec)
spec.loader.exec_module(timeline)

CALL = "a" * 32


def server_log(push="FCM_ACCEPTED 150ms cache=hit auth_ms=3 http_ms=120"):
    prefix = "NOTICE[1][C-00000001]: pbx.c: "
    return "\n".join([
        f"[2026-12-04 10:00:00.000 +0700] {prefix}VoIP Timing 102: ROUTE_ENTERED call={CALL}",
        f"[2026-12-04 10:00:00.200 +0700] {prefix}VoIP Push 102: {push} call={CALL}",
        f"[2026-12-04 10:00:01.500 +0700] {prefix}VoIP Timing 102: REGISTRATION_SEEN call={CALL} tries=20",
        f"[2026-12-04 10:00:01.510 +0700] {prefix}VoIP Timing 102: DIAL_START call={CALL} ring_left=58",
        "",
    ])


def android(*rows):
    return "\n".join(f"12-04 {when}  1000  1000 I CallGiaDinh: {text}" for when, text in rows) + "\n"


CALLER = android(
    ("09:59:59.200", "ONCREATE_ENTERED call=- elapsedMs=0"),
    ("09:59:59.350", "OUTGOING_SCREEN_OPENED call=- elapsedMs=150"),
    ("09:59:59.500", "SIP_CORE_STARTED call=- elapsedMs=300"),
    ("09:59:59.700", "SIP_REGISTERED call=- elapsedMs=500"),
    ("09:59:59.710", "SIP_INVITE_REQUESTED call=- elapsedMs=510"),
    ("10:00:00.300", "SIP_OUTGOING_RINGING call=- elapsedMs=1100"),
)

CALLEE = android(
    ("10:00:00.500", f"PUSH_RECEIVED call={CALL} sentMs=1 receivedMs=2"),
    ("10:00:00.560", f"NOTIFICATION_POSTED call={CALL} fullscreenAllowed=true"),
    ("10:00:00.600", f"ONCREATE_ENTERED call={CALL} elapsedMs=0"),
    ("10:00:00.650", f"CALL_SCREEN_OPENED call={CALL} preview=true"),
    ("10:00:00.900", f"SIP_CORE_STARTED call={CALL} elapsedMs=300"),
    ("10:00:01.400", f"SIP_REGISTERED call={CALL} elapsedMs=800"),
    ("10:00:01.700", f"SIP_INVITE_RECEIVED call={CALL} elapsedMs=1100"),
    ("10:00:02.000", f"ANSWER_TAPPED call={CALL}"),
    ("10:00:02.010", f"SIP_ACCEPT_CALLED call={CALL} elapsedMs=1410"),
    ("10:00:02.600", f"SIP_CONNECTED call={CALL} elapsedMs=2000"),
)


class TimelineTest(unittest.TestCase):
    def write(self, folder, name, text):
        path = Path(folder) / name
        path.write_text(text, encoding="utf-8")
        return path

    def test_merges_server_caller_and_callee(self):
        with tempfile.TemporaryDirectory() as folder:
            report = timeline.analyze(
                self.write(folder, "server.log", server_log()),
                self.write(folder, "caller.log", CALLER),
                self.write(folder, "callee.log", CALLEE),
                year=2026)
        self.assertEqual(len(report), 1)
        ms = report[0]["ms"]
        expected = {
            "A0": 150, "A1": 300, "A2": 200, "A3": 10, "A4": 590, "A": 1100,
            "B": 200, "CDEF": 1300, "S": 1510,
            "D": 60, "D2": 150, "E1": 300, "E2": 500, "E": 800, "G1": 300, "G0": 10, "G": 600,
            "A*": 800, "C*": 300, "G2*": 190, "T*": 1360,
        }
        for code, value in expected.items():
            self.assertAlmostEqual(ms[code], value, delta=1, msg=code)

    def test_skips_direct_calls(self):
        direct = server_log().splitlines()[0] + "\n"
        with tempfile.TemporaryDirectory() as folder:
            self.assertEqual(timeline.analyze(self.write(folder, "direct.log", direct), year=2026), [])

    def test_server_only_and_failed_push(self):
        with tempfile.TemporaryDirectory() as folder:
            ok = timeline.analyze(self.write(folder, "ok.log", server_log()), year=2026)
            bad = timeline.analyze(
                self.write(folder, "bad.log", server_log("FCM_HTTP_400")), year=2026)
        self.assertEqual(sorted(ok[0]["ms"]), ["B", "CDEF", "S"])
        self.assertEqual(sorted(bad[0]["ms"]), ["S"])
        self.assertTrue(bad[0]["notes"])


if __name__ == "__main__":
    unittest.main()
