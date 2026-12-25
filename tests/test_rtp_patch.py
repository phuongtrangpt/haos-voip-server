"""Kiểm tra tĩnh bản vá res_rtp_asterisk (không cần Asterisk, chạy được trên Windows).

Bản vá phải có đúng cấu trúc hunk (đếm dòng khớp với tiêu đề @@) và có đủ đoạn đặt bộ đệm
nhận UDP. Dockerfile phải kiểm tra dòng log NOTICE, để build lỗi nếu bản vá không được nạp.
Việc áp bản vá với fuzz 0 và biên dịch thật được kiểm trong quá trình docker build.
"""
import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
PATCH = ROOT / "voip_server/patches/res_rtp_stun_nat.patch"
DOCKERFILE = ROOT / "voip_server/Dockerfile"
HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def hunks_are_consistent(text):
    """Đếm số dòng cũ/mới trong mỗi hunk và so với tiêu đề @@. Trả về danh sách lỗi."""
    errors = []
    lines = text.split("\n")
    i = 0
    while i < len(lines):
        m = HUNK.match(lines[i])
        if not m:
            i += 1
            continue
        old = int(m[2]) if m[2] is not None else 1
        new = int(m[4]) if m[4] is not None else 1
        i += 1
        seen_old = seen_new = 0
        while i < len(lines) and (seen_old < old or seen_new < new):
            ln = lines[i]
            if ln.startswith("\\"):
                i += 1
                continue
            if ln.startswith("+"):
                seen_new += 1
            elif ln.startswith("-"):
                seen_old += 1
            elif ln.startswith(" "):
                seen_old += 1
                seen_new += 1
            else:
                errors.append(f"dòng lạ trong hunk: {ln[:40]!r}")
                break
            i += 1
        if (seen_old, seen_new) != (old, new):
            errors.append(f"hunk {m[0]!r} đếm {seen_old}/{seen_new}, cần {old}/{new}")
    return errors


class RtpPatchTest(unittest.TestCase):
    def setUp(self):
        self.patch = PATCH.read_text(encoding="utf-8")

    def test_hunk_line_counts_match_headers(self):
        self.assertEqual([], hunks_are_consistent(self.patch))

    def test_rcvbuf_request_is_added_only_with_so_rcvbuf(self):
        self.assertIn("+#define RTP_RCVBUF_REQUEST (2 * 1024 * 1024)", self.patch)
        self.assertIn("SO_RCVBUF, &req", self.patch)
        self.assertIn("rtp_set_rcvbuf(sock, type);", self.patch)
        # Không dùng SO_RCVBUFFORCE và không thêm quyền cho add-on.
        self.assertNotIn("SO_RCVBUFFORCE,", self.patch)

    def test_rcvbuf_log_is_notice_once_per_process(self):
        self.assertIn("static int rcvbuf_logged;", self.patch)
        self.assertIn("ast_log(LOG_NOTICE, \"RTP: bộ đệm nhận UDP %s yêu cầu %d byte, thực nhận %d byte", self.patch)

    def test_dockerfile_checks_rcvbuf_log_string(self):
        self.assertIn("grep -q 'bộ đệm nhận UDP'", DOCKERFILE.read_text(encoding="utf-8"))

    def test_hunk_checker_detects_bad_count(self):
        bad = "@@ -1,2 +1,2 @@\n-a\n+b\n"
        self.assertTrue(hunks_are_consistent(bad))
        good = "@@ -1,2 +1,2 @@\n-a\n+b\n c\n"
        self.assertEqual([], hunks_are_consistent(good))


if __name__ == "__main__":
    unittest.main()
