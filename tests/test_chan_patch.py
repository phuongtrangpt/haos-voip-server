"""Kiểm tra tĩnh bản vá chan_pjsip (không cần Asterisk, chạy được trên Windows).

Bản vá đưa tin nhắn trong hội thoại sang giao dịch riêng để 408 của máy đã đứt mạng không kết thúc
cuộc gọi, và giữ 481 thật là kết thúc cuộc gọi. Ở đây chỉ kiểm cấu trúc bản vá và dây nối Dockerfile.
Việc áp bản vá với fuzz 0, biên dịch thật, kiểm ký hiệu và NEEDED được kiểm trong docker build;
đường SIP thật được kiểm trong tests/sip_outage.py (VOIP_TEST_OUTAGE=1).
"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_rtp_patch import hunks_are_consistent  # noqa: E402


ROOT = Path(__file__).resolve().parents[1]
PATCH = ROOT / "voip_server/patches/chan_pjsip_message_outside_dialog.patch"
DOCKERFILE = ROOT / "voip_server/Dockerfile"


class ChanPatchTest(unittest.TestCase):
    def setUp(self):
        self.patch = PATCH.read_text(encoding="utf-8")
        self.dockerfile = DOCKERFILE.read_text(encoding="utf-8")

    def test_hunk_line_counts_match_headers(self):
        self.assertEqual([], hunks_are_consistent(self.patch))

    def test_patch_targets_chan_pjsip_source(self):
        self.assertTrue(self.patch.startswith("--- a/chan_pjsip.c\n+++ b/chan_pjsip.c\n"))

    def test_message_is_sent_outside_dialog_transaction(self):
        self.assertIn("+static void send_message_outside_dialog(", self.patch)
        self.assertIn("pjsip_endpt_send_request(ast_sip_get_pjsip_endpoint(), tdata, -1, session,", self.patch)
        # Giao dịch không gắn với hộp thoại: không dùng đường gửi trong hộp thoại nữa.
        self.assertIn("-\t\tast_sip_send_request(tdata, data->session->inv_session->dlg, data->session->endpoint, NULL, NULL);",
                      self.patch)
        self.assertNotIn("+\t\tast_sip_send_request(", self.patch)

    def test_cseq_and_transport_follow_dialog_like_pjsip(self):
        # CSeq cấp từ bộ đếm hộp thoại tại lúc gửi, như pjsip_dlg_send_request.
        self.assertIn("cseq->cseq = dlg->local.cseq++;", self.patch)
        self.assertIn("pjsip_tx_data_set_transport(tdata, &dlg->tp_sel);", self.patch)

    def test_481_still_ends_call_and_timeouts_do_not(self):
        self.assertIn("if (status == PJSIP_SC_CALL_TSX_DOES_NOT_EXIST) {", self.patch)
        self.assertIn("ast_queue_hangup(session->channel);", self.patch)
        # Hết giờ (408) và lỗi mạng chỉ ghi log gỡ lỗi, không kết thúc cuộc gọi.
        self.assertIn("} else if (status >= 300) {", self.patch)
        self.assertNotIn("pjsip_inv_end_session", self.patch)

    def test_session_reference_is_balanced_on_callback(self):
        # Mỗi lần thêm tham chiếu đều có một lần giải phóng; 481 thêm một tham chiếu cho tác vụ serializer.
        self.assertIn("ao2_ref(session, +1);", self.patch)
        self.assertIn("ao2_cleanup(session);", self.patch)

    def test_dockerfile_builds_and_copies_chan_pjsip_stage(self):
        self.assertIn("FROM ${BUILD_FROM} AS chan", self.dockerfile)
        self.assertIn("COPY patches/chan_pjsip_message_outside_dialog.patch /src/", self.dockerfile)
        self.assertIn("patch -p1 --forward --fuzz=0 chan_pjsip.c < chan_pjsip_message_outside_dialog.patch",
                      self.dockerfile)
        self.assertIn("COPY --from=chan /src/chan_pjsip.so /usr/lib/asterisk/modules/chan_pjsip.so",
                      self.dockerfile)

    def test_dockerfile_pins_every_fetched_source(self):
        for name in ("chan_pjsip.c", "pjsip/include/chan_pjsip.h", "pjsip/include/dialplan_functions.h",
                     "pjsip/include/cli_functions.h", "pjsip/dialplan_functions.c", "pjsip/cli_commands.c"):
            line = next(ln for ln in self.dockerfile.splitlines() if f"fetch-verified {name} " in ln)
            digest = line.split(f"fetch-verified {name} ", 1)[1].split()[0]
            self.assertRegex(digest, r"^[0-9a-f]{64}$", name)

    def test_dockerfile_checks_module_symbols_against_libpjsip_only(self):
        self.assertIn("nm -D --defined-only /usr/lib/libpjsip.so.2", self.dockerfile)
        self.assertIn("comm -23 - libpjsip.syms", self.dockerfile)

    def test_dockerfile_checks_patch_marker_in_module(self):
        self.assertIn("grep -q 'Tin trong hội thoại không được máy nhận xác nhận' "
                      "/usr/lib/asterisk/modules/chan_pjsip.so", self.dockerfile)
        self.assertIn("Tin trong hội thoại không được máy nhận xác nhận", self.patch)


if __name__ == "__main__":
    unittest.main()
