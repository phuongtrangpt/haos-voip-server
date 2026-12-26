"""Chứng chỉ TLS (chế độ Internet): kiểm tra hạn, cảnh báo và nạp bản mới khi không có cuộc gọi.

Cần thư viện cryptography để tạo chứng chỉ thử (có trong image add-on).
"""

import datetime
import importlib.util
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
import admin
import run
import services
import targets
import tls

HAS_CRYPTO = importlib.util.find_spec("cryptography") is not None
SKIP_REASON = "cần thư viện cryptography (py3-cryptography trong image add-on)"
NOW = datetime.datetime(2026, 12, 26, tzinfo=datetime.timezone.utc)


def make_pair(days):
    """(chứng chỉ, khóa) PEM tự ký, hết hạn sau `days` ngày kể từ NOW."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "voip.example.test")])
    certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                   .public_key(key.public_key()).serial_number(x509.random_serial_number())
                   .not_valid_before(NOW - datetime.timedelta(days=400 if days < 0 else 1))
                   .not_valid_after(NOW + datetime.timedelta(days=days))
                   .sign(key, hashes.SHA256()))
    cert = certificate.public_bytes(serialization.Encoding.PEM)
    pem_key = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
    return cert, pem_key


def options(**extra):
    value = {
        "internet_host": "voip.example.test", "lan_ip": "192.168.230.10",
        "lan_subnet": "192.168.230.0/24", "internal_secret": "", "directory_url": "",
        "extensions": [
            {"number": "101", "password": "mat-khau-tls-101-abcdef12345"},
            {"number": "102", "password": "mat-khau-tls-102-abcdef12345"},
        ],
    }
    value.update(extra)
    return value


@unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
class InspectTest(unittest.TestCase):
    def test_valid_pair_reports_days_left(self):
        cert, key = make_pair(300)
        result = tls.inspect(cert, key, NOW.timestamp())
        self.assertTrue(result["valid"])
        self.assertEqual(result["days_left"], 300)

    def test_expired_pair_is_invalid(self):
        cert, key = make_pair(-1)
        self.assertEqual(tls.inspect(cert, key, NOW.timestamp())["reason"], "expired")

    def test_key_must_match_certificate(self):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        cert, _ = make_pair(300)
        other = ec.generate_private_key(ec.SECP256R1()).private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
        self.assertEqual(tls.inspect(cert, other, NOW.timestamp())["reason"], "mismatch")

    def test_garbage_is_unreadable_not_a_crash(self):
        self.assertEqual(tls.inspect(b"khong phai pem", b"x")["reason"], "unreadable")

    def test_warning_below_21_days_and_when_invalid(self):
        with TemporaryDirectory() as temporary:
            source = Path(temporary)
            self.assertIn("/ssl", tls.warning(source, NOW.timestamp()))   # thiếu tệp
            cert, key = make_pair(10)
            (source / tls.CERT_NAME).write_bytes(cert)
            (source / tls.KEY_NAME).write_bytes(key)
            self.assertIn("còn 10 ngày", tls.warning(source, NOW.timestamp()))
            cert, key = make_pair(400)
            (source / tls.CERT_NAME).write_bytes(cert)
            (source / tls.KEY_NAME).write_bytes(key)
            self.assertEqual(tls.warning(source, NOW.timestamp()), "")


@unittest.skipUnless(HAS_CRYPTO, SKIP_REASON)
class RotationTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.source = Path(temporary.name) / "ssl"
        self.confdir = Path(temporary.name) / "run"
        self.source.mkdir()
        self.confdir.mkdir()
        self.calls = []
        self.channels = "0 active channels\n0 active call(s)\n"
        patcher = patch.object(services, "asterisk_cli", side_effect=self.cli)
        patcher.start()
        self.addCleanup(patcher.stop)

    def cli(self, command):
        self.calls.append(command)
        if command == "core show channels count":
            return self.channels
        return ""

    def publish(self, days):
        cert, key = make_pair(days)
        (self.source / tls.CERT_NAME).write_bytes(cert)
        (self.source / tls.KEY_NAME).write_bytes(key)

    def apply(self, value=None):
        value = options() if value is None else value
        with patch.object(targets, "load_options", return_value=value):
            return admin.apply_certificate(self.source, self.confdir)

    def pjsip(self):
        return (self.confdir / "pjsip.conf").read_text()

    def test_no_internet_mode_does_nothing(self):
        self.publish(300)
        self.assertEqual(self.apply(options(internet_host="")), "off")

    def test_new_valid_pair_is_applied_without_restart_and_old_copy_removed(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        self.assertEqual(self.apply(), "current")
        self.publish(365)
        self.assertEqual(self.apply(), "applied")
        marker = tls.active(self.confdir)
        self.assertTrue(marker["dir"].startswith(str(self.confdir)))
        self.assertIn(f"cert_file={marker['dir']}/voip-fullchain.pem", self.pjsip())
        self.assertIn("module reload res_pjsip.so", self.calls)
        self.assertEqual(self.apply(), "current")
        # Chỉ còn thư mục đang dùng.
        self.assertEqual([p.name for p in self.confdir.glob("tls-*") if p.is_dir()],
                         [Path(marker["dir"]).name])

    def test_expired_or_mismatched_pair_is_never_applied(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        before = tls.active(self.confdir)
        self.publish(-2)
        self.assertEqual(self.apply(), "invalid")
        cert, _ = make_pair(300)
        _, other_key = make_pair(300)   # khóa của cặp khác: chứng chỉ không khớp
        (self.source / tls.CERT_NAME).write_bytes(cert)
        (self.source / tls.KEY_NAME).write_bytes(other_key)
        self.assertEqual(self.apply(), "invalid")
        self.assertEqual(tls.active(self.confdir), before)

    def test_busy_calls_postpone_the_change(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        self.publish(365)
        self.channels = "2 active channels\n"
        self.assertEqual(self.apply(), "busy")
        self.assertNotIn("module reload res_pjsip.so", self.calls)
        self.channels = "0 active channels\n"
        self.assertEqual(self.apply(), "applied")

    def test_unreadable_channel_count_counts_as_busy(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        self.publish(365)
        self.channels = "lỗi không rõ\n"
        with self.assertRaises(OSError):
            self.apply()
        self.assertNotIn("module reload res_pjsip.so", self.calls)

    def test_startup_marker_points_at_the_source_directory(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        self.assertEqual(run.active_tls_dir(self.confdir), str(self.source))

    def test_render_uses_the_marker_directory_by_default(self):
        self.publish(300)
        tls.record_startup(self.confdir, self.source)
        with patch.object(run, "CONFDIR", self.confdir):
            self.assertIn(f"cert_file={self.source}/voip-fullchain.pem",
                          run.render(options())["pjsip.conf"])

    def test_directory_name_cannot_inject_config(self):
        with self.assertRaises(ValueError):
            run.render(options(), tls_dir="/ssl\nexten => x")


if __name__ == "__main__":
    unittest.main()
