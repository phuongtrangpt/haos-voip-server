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
        dialplan = configs["extensions.conf"].split("[voip-push-header]", 1)[0]
        self.assertEqual(dialplan.count("exten => "), 4)   # mỗi máy lẻ: một hint và một tuyến
        self.assertNotIn("exten => _", dialplan)
        self.assertIn("message_context=family-chat-101", configs["pjsip.conf"])

    def test_unlinked_extension_without_token_dials_without_agi(self):
        for secret in ("", "too-short"):
            self.options["internal_secret"] = secret
            route = voip.render(self.options)["extensions.conf"].split("[voip-push-header]", 1)[0]
            self.assertNotIn("AGI(", route)
            for number in ("101", "102"):
                self.assertIn(f"exten => {number},1,Gosub(voip-claim,s,1({number},0))", route)
                self.assertIn(f"Dial(PJSIP/{number},60,U(voip-answered^{number}^${{VOIP_CALLER}}))", route)

    def test_only_extension_with_fallback_token_uses_agi_when_unlinked(self):
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        route = voip.render(self.options)["extensions.conf"].split("[voip-push-header]", 1)[0]
        self.assertNotIn("AGI(/push.py,101,", route)
        self.assertIn("AGI(/push.py,102,", route)

    def test_every_extension_asks_for_push_target(self):
        self.options["internal_secret"] = "test_internal_secret_0123456789abcdef"
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        dialplan = voip.render(self.options)["extensions.conf"]
        for number in ("101", "102"):
            self.assertIn(f"AGI(/push.py,{number},${{VOIP_CALL}},${{VOIP_CALLER}})", dialplan)
            self.assertIn(f"exten => {number},hint,PJSIP/{number}&Custom:voip-{number}", dialplan)
            self.assertIn(f"Dial(PJSIP/{number},60,U(voip-answered^{number}^${{VOIP_CALLER}}))", dialplan)
        self.assertIn('GotoIf($["${VOIP_PUSH_TARGET}" != "1"]?direct)', dialplan)
        self.assertEqual(dialplan.count("[voip-push-header]"), 1)
        self.assertIn("X-VoIP-Call", dialplan)
        self.assertNotIn(self.options["extensions"][1]["push_token"], dialplan)

    def test_header_context_exists_without_any_token(self):
        self.assertIn("[voip-push-header]", voip.render(self.options)["extensions.conf"])

    def test_busy_state_is_cleared_on_release_and_startup(self):
        configs = voip.render(self.options)
        release = configs["extensions.conf"].split("[voip-release]", 1)[1]
        self.assertLess(release.index("DEVICE_STATE(Custom:voip-${ARG2})=NOT_INUSE"),
                        release.index("UNLOCK(voip-line-${ARG2})"))
        self.assertIn('"${VOIP_PUSH_TARGET}" != "0"]?AGI(/push.py,cancel', release)
        for number in ("101", "102"):
            self.assertIn(f"devstate change Custom:voip-{number} NOT_INUSE = yes", configs["cli.conf"])

    def test_cdr_is_enabled_including_unanswered(self):
        configs = voip.render(self.options)
        self.assertIn("enable=yes\nunanswered=yes", configs["cdr.conf"])
        self.assertIn("table => cdr", configs["cdr_sqlite3_custom.conf"])
        self.assertNotIn("noload=cdr_sqlite3_custom.so", configs["modules.conf"])
        self.assertIn("queue_log=no", configs["logger.conf"])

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
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        configs = voip.render(self.options)
        dialplan = configs["extensions.conf"]
        self.assertIn("Wait(0.05)", dialplan)
        self.assertNotIn("Wait(0.25)", dialplan)
        self.assertIn("< 1200", dialplan)
        self.assertNotIn("< 240", dialplan)
        for marker in ("ROUTE_ENTERED", "REGISTRATION_SEEN", "DIAL_START"):
            self.assertIn(f"VoIP Timing 102: {marker} call=${{VOIP_CALL}}", dialplan)
        self.assertIn("dateformat=%Y-%m-%d %H:%M:%S.%3q %z", configs["logger.conf"])

    def test_routes_never_ring_caller_before_callee_answers_dial(self):
        # Máy gọi không được nghe chuông giả: chỉ 100 Trying cho tới khi máy nhận trả 180 qua Dial.
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        dialplan = voip.render(self.options)["extensions.conf"]
        self.assertNotIn("Ringing()", dialplan)
        push = voip.push_route("102")
        self.assertNotIn("Ringing", push)
        self.assertNotIn("Ringing", voip.direct_route("102"))
        # Vẫn có Dial thật (nơi 180 của máy nhận được chuyển tiếp) và Hangup(19) khi không đánh thức được.
        self.assertIn("Dial(PJSIP/102,${VOIP_RING_LEFT}", push)
        self.assertIn("same => n(wait),Set(VOIP_TRIES=0)", push)
        self.assertIn("same => n,Hangup(19)", push)

    def test_no_generated_config_line_starts_with_hash(self):
        # Asterisk coi "#" đầu dòng là chỉ thị (#include...): chú thích phải dùng ";" hoặc nằm ngoài chuỗi.
        self.options["extensions"][1]["push_token"] = "test_token_102_abcdEF012345"
        for name, content in voip.render(self.options).items():
            for number, line in enumerate(content.splitlines(), 1):
                self.assertFalse(line.lstrip().startswith("#"), f"{name}:{number}: {line}")
        for name, content in voip.render(self.options).items():
            self.assertNotIn("\n#", "\n" + content, name)

    def test_downloads_retry_verify_and_fall_back_in_both_stages(self):
        # Ba tầng tải (opus, rtp, sdp) đều qua fetch-verified.sh: thử lại, kiểm SHA-256 ghim, có nguồn dự phòng.
        dockerfile = (ROOT / "voip_server/Dockerfile").read_text(encoding="utf-8")
        script = (ROOT / "voip_server/fetch-verified.sh").read_text(encoding="utf-8")
        self.assertNotIn("wget -q \"$ast", dockerfile)
        self.assertEqual(dockerfile.count("fetch-verified res_"), 3)
        self.assertEqual(dockerfile.count("fetch-verified ex_opus.h") + dockerfile.count("fetch-verified codec_opus"), 2)
        for pin in ("1a9b13f3c181e9409faa21592cf9be5858a9aee1cd3369c448ae9aff8cce24f3",
                    "b35e8917fb42cb371e8ef37a45a46aca3988130ebc38b7b8c0ff533d65756bba",
                    "4cfd088a445233ae0c9b7d823d7918dd2561cbaf7e2f458d5f4c552fe8f504f3",
                    "c6326f68f80d3f66f22635ceb85da4b6ba4f13f41f4eff4647b541e7f3b7b461",
                    "8d29b696ef5897db56b4a043aed54e9eca7e932cde1c24404442cee931c2d805"):
            self.assertIn(pin, dockerfile)
        self.assertIn("codeload.github.com/asterisk/asterisk/tar.gz/refs/tags/22.9.0#", dockerfile)
        self.assertIn("codeload.github.com/traud/asterisk-opus/tar.gz/a959f072d3f364be983dd27e6e250b038aaef747", dockerfile)
        self.assertIn("COPY --from=opus /src/codec_opus_open_source.so", dockerfile)  # rtp đợi opus, không dồn yêu cầu
        self.assertIn("attempts=6", script)
        self.assertIn("wget -q -T 10", script)
        self.assertIn('printf \'%s  %s\\n\' "$sha" "$part" | sha256sum -c -', script)
        self.assertIn('rm -f "$part" "$archive"', script)
        self.assertIn("exit 1", script)
        self.assertNotIn("|| true", script)

    def test_nat_stun_module_is_pinned_patched_and_version_guarded(self):
        # Bản vá NAT STUN: mã nguồn 22.9.0 ghim SHA-256, bản vá fuzz 0, gói phải đúng 22.9.0, chép vào image cuối.
        dockerfile = (ROOT / "voip_server/Dockerfile").read_text(encoding="utf-8")
        patch = (ROOT / "voip_server/patches/res_rtp_stun_nat.patch").read_text(encoding="utf-8")
        self.assertIn("FROM ${BUILD_FROM} AS rtp", dockerfile)
        self.assertIn("c6326f68f80d3f66f22635ceb85da4b6ba4f13f41f4eff4647b541e7f3b7b461", dockerfile)
        self.assertIn("patch -p1 --forward --fuzz=0 res_rtp_asterisk.c", dockerfile)
        self.assertIn("asterisk~22.9.0", dockerfile)
        self.assertIn("COPY --from=rtp /src/res_rtp_asterisk.so /usr/lib/asterisk/modules/res_rtp_asterisk.so", dockerfile)
        self.assertIn("RTP NAT STUN", patch)
        self.assertIn("stun_may_learn_remote", patch)
        self.assertIn("+#ifdef HAVE_PJPROJECT", patch)

    def test_codec_order_prefers_opus_with_fallbacks(self):
        self.assertIn("disallow=all\nallow=opus,g722,alaw,ulaw,vp8,h264\n", voip.render(self.options)["pjsip.conf"])

    def test_audio_codec_order_is_unchanged_by_video(self):
        # Thứ tự âm thanh phải giữ nguyên: video nằm sau, không xen vào danh sách audio.
        allow = self.endpoint_allow()
        audio = [codec for codec in allow if codec in ("opus", "g722", "alaw", "ulaw")]
        self.assertEqual(audio, ["opus", "g722", "alaw", "ulaw"])

    def endpoint_allow(self):
        config = voip.render(self.options)["pjsip.conf"]
        line = next(line for line in config.splitlines() if line.startswith("allow="))
        return line[len("allow="):].split(",")

    def test_video_codecs_vp8_before_h264_and_one_stream(self):
        config = voip.render(self.options)["pjsip.conf"]
        allow = self.endpoint_allow()
        self.assertIn("vp8", allow)
        self.assertIn("h264", allow)
        self.assertLess(allow.index("vp8"), allow.index("h264"))
        self.assertIn("\nmax_video_streams=1\n", config)
        # Video không được mở thêm cổng hay chế độ mã hóa khác: vẫn chung RTP 10000-10100.
        self.assertIn("rtpstart=10000\nrtpend=10100\n", voip.render(self.options)["rtp.conf"])

    def test_video_does_not_change_audio_jitterbuffer_or_dialplan_checks(self):
        dialplan = voip.render(self.options)["extensions.conf"]
        self.assertEqual(dialplan.count('REGEX("opus" ${CHANNEL(audionativeformat)})'), 2)
        self.assertNotIn("videonativeformat", dialplan)

    def test_stale_calls_are_hung_up_by_rtp_timeout(self):
        # Máy mất mạng không gửi BYE: tổng đài phải cúp sau 20 giây không tiếng, giữ máy được 600 giây.
        config = voip.render(self.options)["pjsip.conf"]
        self.assertIn("\nrtp_timeout=20\nrtp_timeout_hold=600\n", config)

    def test_audio_only_rtp_timeout_patch_is_pinned_and_applied(self):
        # Bản vá chỉ hẹn giờ cho luồng tiếng; Dockerfile phải ghim đúng mã nguồn và áp bản vá với fuzz 0.
        root = Path(__file__).resolve().parents[1]
        patch = (root / "voip_server" / "patches" / "res_pjsip_rtp_timeout_audio.patch").read_text(encoding="utf-8")
        self.assertIn("if (rtp_timeout && session_media->type == AST_MEDIA_TYPE_AUDIO) {", patch)
        dockerfile = (root / "voip_server" / "Dockerfile").read_text(encoding="utf-8")
        self.assertIn("8d29b696ef5897db56b4a043aed54e9eca7e932cde1c24404442cee931c2d805", dockerfile)
        self.assertIn("patch -p1 --forward --fuzz=0 res_pjsip_sdp_rtp.c < res_pjsip_rtp_timeout_audio.patch", dockerfile)
        self.assertIn("-lpjsip -lpjmedia -lpj;", dockerfile)

    def test_busy_lock_logs_which_key_is_held(self):
        # Mỗi đường báo bận ghi NOTICE: khóa máy nhận, khóa máy gọi, hoặc chính mình.
        claim = voip.render(self.options)["extensions.conf"].split("[voip-claim]", 1)[1].split("\n[", 1)[0]
        self.assertIn("VoIP Busy ${ARG1}: khóa máy nhận đang giữ máy gọi", claim)
        self.assertIn("VoIP Busy ${ARG1}: khóa máy gọi ${VOIP_CALLER} vẫn giữ", claim)
        self.assertIn("(busy-caller),Log(NOTICE", claim)
        self.assertIn("busy-self),Hangup(17)", claim)
        # Không ghi gọi nhỡ khi máy gọi đang bận, như trước.
        self.assertNotIn("missed,${VOIP_CALLER},${ARG1}))\n same => n(busy-caller", claim)

    def test_video_codecs_are_offered_in_internet_mode_with_sdes(self):
        self.options["internet_host"] = "sip.example.net"
        self.options["extensions"][0]["password"] += "_safe"
        self.options["extensions"][1]["password"] += "_safe"
        config = voip.render(self.options)["pjsip.conf"]
        self.assertIn("vp8", self.endpoint_allow())
        self.assertIn("media_encryption=sdes", config)
        self.assertNotIn("protocol=udp", config)

    def test_rtp_keepalive_keeps_held_phone_receiving(self):
        self.assertIn("\nrtp_keepalive=2\n", voip.render(self.options)["pjsip.conf"])

    def test_jitterbuffer_on_both_legs_but_never_on_opus(self):
        dialplan = voip.render(self.options)["extensions.conf"]
        line = ('ExecIf($[${REGEX("opus" ${CHANNEL(audionativeformat)})} = 0]?'
                'Set(JITTERBUFFER(adaptive)=default))')
        for context in ("[voip-claim]", "[voip-answered]"):
            self.assertIn(line, dialplan.split(context, 1)[1].split("\n[", 1)[0])

    def test_rejects_invalid_push_configuration(self):
        self.options["extensions"][0]["push_token"] = "quá ngắn"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_rejects_shared_push_token(self):
        for account in self.options["extensions"]:
            account["push_token"] = "test_token_102_abcdEF012345"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_removed_push_options_are_ignored(self):
        self.options.update(push_extension="999", push_device_token="test_token_102_abcdEF012345")
        self.assertEqual(voip.configured_push_tokens(self.options), {})
        voip.render(self.options)

    def test_detects_directory_from_own_hostname(self):
        self.assertEqual(voip.detect_directory_url("a0d7b954-voip-server"),
                         "http://a0d7b954-family-directory:8101")
        self.assertEqual(voip.detect_directory_url("local-voip-server"),
                         "http://local-family-directory:8101")
        for unknown in ("", None, "homeassistant", "evil.example-voip-server"):
            self.assertEqual(voip.detect_directory_url(unknown), "")

    def test_rejects_config_injection(self):
        self.options["extensions"][0]["password"] += "\n[anonymous]"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def test_rejects_duplicate_extension(self):
        self.options["extensions"][1]["number"] = "101"
        with self.assertRaises(ValueError):
            voip.render(self.options)

    def fake_resolver(self, address):
        """Thay DNS thật: trả về địa chỉ cố định, hoặc ném lỗi nếu address là None."""
        def resolve(host, port, family, socktype):
            if address is None:
                raise OSError("không phân giải được (giả lập)")
            return [(2, 1, 6, "", (address, port))]
        return resolve

    def test_lan_summary_names_listen_address_and_limits(self):
        lines = voip.network_summary(self.options, resolve=self.fake_resolver(None))
        self.assertEqual(lines, [
            "Chế độ mạng nội bộ: SIP UDP 192.168.88.10:5060, chỉ nhận từ 192.168.88.0/24. "
            "Điện thoại ở mạng khác (4G/5G, Wi-Fi của router phía trước) sẽ không gọi được.",
        ])

    def test_internet_summary_lists_ports_and_router_forwarding(self):
        self.options["internet_host"] = "Sip.Example.Net"
        lines = voip.network_summary(self.options, resolve=self.fake_resolver("8.8.4.4"))
        self.assertEqual(lines[0], "Chế độ Internet: SIP TLS 192.168.88.10:5061, bắt buộc SRTP.")
        self.assertIn("TCP 5061 và UDP 10000–10100", lines[1])
        self.assertIn("Không mở cổng 5060", lines[1])
        self.assertEqual(len(lines), 2)   # IP công cộng: không có cảnh báo

    def test_internet_summary_warns_on_private_or_cgnat_address(self):
        self.options["internet_host"] = "sip.example.net"
        for address in ("192.168.1.20", "100.64.5.9", "10.1.2.3"):
            with self.subTest(address=address):
                lines = voip.network_summary(self.options, resolve=self.fake_resolver(address))
                warnings = [line for line in lines if line.startswith("Cảnh báo")]
                self.assertEqual(len(warnings), 1)
                self.assertIn(address, warnings[0])
                self.assertIn("không truy cập được từ Internet", warnings[0])

    def test_internet_summary_survives_dns_failure(self):
        self.options["internet_host"] = "sip.example.net"
        lines = voip.network_summary(self.options, resolve=self.fake_resolver(None))
        self.assertEqual(lines[-1], "Cảnh báo: không phân giải được internet_host.")
        self.assertEqual(len(lines), 3)

    def test_summary_never_leaks_secrets(self):
        self.options["internet_host"] = "sip.example.net"
        self.options["internal_secret"] = "test_internal_secret_0123456789abcdef"
        self.options["extensions"][0]["push_token"] = "test_token_101_abcdEF012345"
        text = "\n".join(voip.network_summary(self.options, resolve=self.fake_resolver("8.8.4.4")))
        for secret in ("test_only_password_101", "test_internal_secret", "test_token_101"):
            self.assertNotIn(secret, text)

    def test_internet_enables_dnsmgr_refresh_of_host_name(self):
        # Không có dnsmgr thì Asterisk chỉ phân giải internet_host một lần lúc nạp transport:
        # đổi IP WAN sau khi khởi động thì SDP quảng bá IP cũ. Chế độ Internet phải bật làm mới.
        self.options["internet_host"] = "sip.example.net"
        self.options["extensions"][0]["password"] += "_safe"
        self.options["extensions"][1]["password"] += "_safe"
        configs = voip.render(self.options)
        self.assertEqual(configs["dnsmgr.conf"], "[general]\nenable=yes\nrefreshinterval=60\n")
        pjsip = configs["pjsip.conf"]
        self.assertIn("external_media_address=sip.example.net", pjsip)
        self.assertIn("external_signaling_address=sip.example.net", pjsip)

    def test_lan_keeps_dnsmgr_disabled(self):
        configs = voip.render(self.options)
        self.assertEqual(configs["dnsmgr.conf"], "[general]\nenable=no\n")
        self.assertNotIn("external_media_address", configs["pjsip.conf"])

    def test_rejects_non_lan_or_mismatched_server(self):
        for subnet in ("0.0.0.0/0", "192.168.1.0/24", "192.168.88.8/31"):
            with self.subTest(subnet=subnet), self.assertRaises(ValueError):
                self.options["lan_subnet"] = subnet
                voip.render(self.options)


if __name__ == "__main__":
    unittest.main()
