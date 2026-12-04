import importlib.util
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("voip", ROOT / "voip_server/run.py")
voip = importlib.util.module_from_spec(spec)
spec.loader.exec_module(voip)


class ConfigurationTest(unittest.TestCase):
    def setUp(self):
        self.options = {
            "lan_ip": "192.168.88.10",
            "lan_subnet": "192.168.88.0/24",
            "extensions": [
                {"number": "101", "password": "test_only_password_101"},
                {"number": "102", "password": "test_only_password_102"},
            ],
        }

    def test_exact_internal_extensions_and_lan_acl(self):
        configs = voip.render(self.options)
        self.assertIn("bind=192.168.88.10:5060", configs["pjsip.conf"])
        self.assertIn("deny=0.0.0.0/0\npermit=192.168.88.0/24", configs["pjsip.conf"])
        self.assertEqual(configs["extensions.conf"].split("[voip-claim]", 1)[0].count("exten => "), 2)
        self.assertNotIn("exten => _", configs["extensions.conf"].split("[voip-claim]", 1)[0])
        self.assertIn("message_context=family-chat-101", configs["pjsip.conf"])

    def test_only_selected_extension_uses_push(self):
        self.options.update(push_extension="102", push_device_token="test_token_102_abcdEF012345")
        dialplan = voip.render(self.options)["extensions.conf"]
        self.assertIn("exten => 101,1,Gosub(voip-claim,s,1(101,0))", dialplan)
        self.assertIn("AGI(/push.py,102,${VOIP_CALL},${VOIP_CALLER})", dialplan)
        self.assertIn("X-VoIP-Call", dialplan)
        self.assertNotIn(self.options["push_device_token"], dialplan)

    def test_push_for_multiple_extensions_with_one_header_context(self):
        self.options.update(push_extension="101", push_device_token="test_token_101_abcdEF012345")
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        dialplan = voip.render(self.options)["extensions.conf"]
        self.assertIn("AGI(/push.py,101,${VOIP_CALL},${VOIP_CALLER})", dialplan)
        self.assertIn("AGI(/push.py,102,${VOIP_CALL},${VOIP_CALLER})", dialplan)
        self.assertEqual(dialplan.count("[voip-push-header]"), 1)

    def test_internet_uses_tls_and_requires_encrypted_media(self):
        self.options["internet_host"] = "sip.example.net"
        self.options["extensions"][0]["password"] += "_safe"
        self.options["extensions"][1]["password"] += "_safe"
        config = voip.render(self.options)["pjsip.conf"]
        self.assertIn("protocol=tls\nbind=192.168.88.10:5061", config)
        self.assertIn("external_media_address=sip.example.net", config)
        self.assertIn("media_encryption=sdes", config)
        self.assertNotIn("protocol=udp", config)

    def test_internet_rejects_shared_passwords(self):
        self.options["internet_host"] = "sip.example.net"
        for account in self.options["extensions"]:
            account["password"] = "same_password_1234567890_abcdef"
        with self.assertRaises(ValueError):
            voip.render(self.options)

      def test_push_route_polls_fast_and_logs_timing(self):
        self.options.update(push_extension="102", push_device_token="test_token_102_abcdEF012345")
        configs = voip.render(self.options)
        dialplan = configs["extensions.conf"]
        self.assertIn("Wait(0.05)", dialplan)
        self.assertNotIn("Wait(0.25)", dialplan)
        self.assertIn("< 1200", dialplan)
        self.assertNotIn("< 240", dialplan)
        for marker in ("ROUTE_ENTERED", "REGISTRATION_SEEN", "DIAL_START"):
            self.assertIn(f"VoIP Timing 102: {marker} call=${{VOIP_CALL}}", dialplan)
        self.assertIn("dateformat=%Y-%m-%d %H:%M:%S.%3q %z", configs["logger.conf"])

        def test_rejects_invalid_push_configuration(self):
        self.options.update(push_extension="999", push_device_token="test_token_102_abcdEF012345")
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_rejects_config_injection(self):
        self.options["extensions"][0]["password"] += "\n[anonymous]"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_rejects_duplicate_extension(self):
        self.options["extensions"][1]["number"] = "101"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_rejects_non_lan_or_mismatched_server(self):
        for subnet in ("0.0.0.0/0", "192.168.1.0/24", "192.168.88.8/31"):
            with self.subTest(subnet=subnet), self.assertRaises(ValueError):
                self.options["lan_subnet"] = subnet
                voip.render(self.options)


if __name__ == "__main__":
    unittest.main()
