"""Tự cấu hình khi khởi động (docs/cau-noi-push.md mục 4): dò LAN, máy lẻ, mã nội bộ và lưu trạng thái."""

import json
import os
from pathlib import Path
import re
import struct
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import autoconf
import run

ROUTE = """Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT
eth9\t00000000\t0101A8C0\t0003\t0\t0\t100\t00000000\t0\t0\t0
eth0\t0000A8C0\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0
"""


def fake_ioctl(address, mask):
    """ioctl giả: trả ifreq có sockaddr_in với địa chỉ hoặc mặt nạ (offset 20 đến 24)."""
    def ioctl(fd, request, buffer):
        raw = bytearray(256)
        value = address if request == autoconf.SIOCGIFADDR else mask
        raw[20:24] = bytes(int(part) for part in value.split("."))
        return bytes(raw)
    return ioctl


class DetectTest(unittest.TestCase):
    def test_default_interface_is_the_zero_destination_line(self):
        self.assertEqual(autoconf.default_interface(ROUTE), "eth9")
        self.assertIsNone(autoconf.default_interface("Iface\tDestination\n"))

    def test_private_default_network_is_detected(self):
        with TemporaryDirectory() as temporary:
            route = Path(temporary) / "route"
            route.write_text(ROUTE)
            found = autoconf.detect_lan(route, fake_ioctl("192.168.1.10", "255.255.255.0"))
        self.assertEqual(found, ("192.168.1.10", "192.168.1.0/24"))

    def test_public_or_cgnat_address_is_not_used(self):
        with TemporaryDirectory() as temporary:
            route = Path(temporary) / "route"
            route.write_text(ROUTE)
            for address in ("8.8.8.8", "100.64.1.5"):
                self.assertIsNone(autoconf.detect_lan(route, fake_ioctl(address, "255.255.255.0")))

    def test_missing_route_table_is_not_an_error(self):
        self.assertIsNone(autoconf.detect_lan(Path("/missing/route")))


class BootstrapTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.dir = Path(temporary.name)
        self.logs = []
        patcher = patch.object(autoconf, "log", side_effect=self.logs.append)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.state = self.dir / "voip-state.json"
        self.saved = []

    def detect(self):
        return ("192.168.1.10", "192.168.1.0/24")

    def boot(self, options, detect=None, save=None):
        return autoconf.bootstrap(
            options, state_path=self.state,
            detect=detect or self.detect,
            save=save or (lambda changes: self.saved.append(changes)))

    def test_empty_install_gets_lan_two_extensions_and_secret(self):
        result = self.boot({"lan_ip": "", "lan_subnet": "", "extensions": [], "internal_secret": ""})
        self.assertEqual(result["lan_ip"], "192.168.1.10")
        self.assertEqual(result["lan_subnet"], "192.168.1.0/24")
        self.assertEqual([item["number"] for item in result["extensions"]], ["101", "102"])
        for item in result["extensions"]:
            self.assertRegex(item["password"], r"[A-Za-z0-9_-]{20,96}")
        self.assertTrue(run.internal_secret(result))
        # Chỉ máy lẻ đi lên Supervisor; LAN và mã nội bộ không ghi vào options.
        self.assertEqual(list(self.saved[0]), ["extensions"])

    @unittest.skipIf(os.name == "nt", "quyền tệp POSIX")
    def test_state_is_private_and_reused_on_next_boot(self):
        first = self.boot({"extensions": [], "internal_secret": ""})
        if os.name != "nt":
            self.assertEqual(self.state.stat().st_mode & 0o777, 0o600)
        second = self.boot({"extensions": [], "internal_secret": ""})
        self.assertEqual(first["extensions"], second["extensions"])
        self.assertEqual(first["internal_secret"], second["internal_secret"])

    def test_user_values_are_always_kept(self):
        accounts = [{"number": "201", "password": "mot-mat-khau-rieng-0123"},
                    {"number": "202", "password": "hai-mat-khau-rieng-0123"}]
        options = {"lan_ip": "10.1.1.5", "lan_subnet": "10.1.1.0/24", "extensions": accounts,
                   "internal_secret": "nguoi-dung-nhap-tay-0123456789abcdef"}
        result = self.boot(options)
        self.assertEqual(result["extensions"], accounts)
        self.assertEqual(result["lan_ip"], "10.1.1.5")
        self.assertEqual(result["internal_secret"], "nguoi-dung-nhap-tay-0123456789abcdef")
        self.assertEqual(self.saved, [])
        self.assertFalse(self.state.exists())

    def test_only_empty_lan_fields_are_filled(self):
        result = self.boot({"lan_ip": "10.1.1.5", "lan_subnet": "", "extensions": [
            {"number": "201", "password": "mot-mat-khau-rieng-0123"},
            {"number": "202", "password": "hai-mat-khau-rieng-0123"}], "internal_secret": "x" * 40})
        self.assertEqual(result["lan_ip"], "10.1.1.5")
        self.assertEqual(result["lan_subnet"], "192.168.1.0/24")

    def test_failed_detection_leaves_lan_empty_for_a_clear_error(self):
        result = self.boot({"lan_ip": "", "lan_subnet": "", "extensions": [
            {"number": "201", "password": "mot-mat-khau-rieng-0123"},
            {"number": "202", "password": "hai-mat-khau-rieng-0123"}], "internal_secret": "x" * 40},
            detect=lambda: None)
        self.assertEqual(result["lan_ip"], "")

    def test_failed_state_write_for_extensions_stops_startup(self):
        broken = self.dir / "missing" / "state.json"
        with self.assertRaises(SystemExit):
            autoconf.bootstrap({"extensions": [], "internal_secret": "x" * 40}, state_path=broken,
                               detect=self.detect, save=lambda changes: None)

    def test_failed_state_write_for_secret_disables_linking_instead_of_rotating(self):
        broken = self.dir / "missing" / "state.json"
        result = autoconf.bootstrap({"extensions": [
            {"number": "201", "password": "mot-mat-khau-rieng-0123"},
            {"number": "202", "password": "hai-mat-khau-rieng-0123"}], "internal_secret": ""},
            state_path=broken, detect=self.detect, save=lambda changes: None)
        self.assertEqual(result["internal_secret"], "")

    def test_supervisor_failure_does_not_stop_startup_and_state_keeps_passwords(self):
        def refuse(changes):
            raise OSError("Supervisor không trả lời")

        first = self.boot({"extensions": [], "internal_secret": ""}, save=refuse)
        second = self.boot({"extensions": [], "internal_secret": ""})
        self.assertEqual(first["extensions"], second["extensions"])

    def test_short_explicit_secret_is_kept_and_disables_linking(self):
        result = self.boot({"extensions": [
            {"number": "201", "password": "mot-mat-khau-rieng-0123"},
            {"number": "202", "password": "hai-mat-khau-rieng-0123"}], "internal_secret": "tat"})
        self.assertEqual(result["internal_secret"], "tat")
        self.assertEqual(run.internal_secret(result), "")
        self.assertFalse(self.state.exists())

    def test_secret_is_never_written_to_supervisor_changes(self):
        self.boot({"extensions": [], "internal_secret": ""})
        for changes in self.saved:
            self.assertNotIn("internal_secret", changes)

    def test_generated_values_are_url_and_log_safe(self):
        result = self.boot({"extensions": [], "internal_secret": ""})
        self.assertRegex(result["internal_secret"], r"[A-Za-z0-9_-]{40,}")
        self.assertIsNone(re.search(r"\s", result["internal_secret"]))


class NewPasswordTest(unittest.TestCase):
    def test_first_draw_without_digit_is_rejected_and_redrawn(self):
        # Lần sinh đầu không có chữ số (xác suất khoảng 0,5%): phải sinh lại, không trả về.
        draws = iter(["abcdefghijklmnopqrstuvwxyzABCDEF", "abcdefghijklmnop0qrstuvwxyzABCDE"])
        self.assertEqual(run.new_password(lambda: next(draws)), "abcdefghijklmnop0qrstuvwxyzABCDE")
        self.assertEqual(list(draws), [])

    def test_draw_without_letter_or_too_short_is_rejected(self):
        draws = iter(["0123456789012345678901234", "abcdefghij0123456", "abcdefghijklmnopqrstuvwx0"])
        self.assertEqual(run.new_password(lambda: next(draws)), "abcdefghijklmnopqrstuvwx0")

    def test_generated_password_satisfies_render_in_internet_mode(self):
        draws = iter(["abcdefghijklmnopqrstuvwxyzABCDEF", "abcdefghijklmnop0qrstuvwxyzABCDE",
                      "abcdefghijklmnopqrstuvwxyzABCDE1"])
        accounts = [{"number": "101", "password": run.new_password(lambda: next(draws))},
                    {"number": "102", "password": run.new_password(lambda: next(draws))}]
        options = {"lan_ip": "192.168.1.10", "lan_subnet": "192.168.1.0/24", "extensions": accounts,
                   "internet_host": "voip.example.com", "internal_secret": ""}
        # render() trả dict tệp cấu hình; không ném ValueError nghĩa là mật khẩu đạt điều kiện Internet.
        rendered = run.render(options, tls_dir="/ssl")
        self.assertIn("[internet-tls]", rendered["pjsip.conf"])
        for item in accounts:
            self.assertIn(f"password={item['password']}", rendered["pjsip.conf"])

    def test_autoconf_accounts_always_meet_internet_rules(self):
        # Lặp nhiều lần để bắt cả trường hợp lần sinh đầu thiếu chữ số trong thực tế.
        for _ in range(300):
            for item in autoconf.new_accounts():
                password = item["password"]
                self.assertGreaterEqual(len(password), 24)
                self.assertRegex(password, r"^[A-Za-z0-9_-]+$")
                self.assertRegex(password, r"[A-Za-z]")
                self.assertRegex(password, r"[0-9]")


if __name__ == "__main__":
    unittest.main()
