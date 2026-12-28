import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
from urllib.request import Request, urlopen

import tls


CONFDIR = Path("/run/voip-server")
TLS_PATH = re.compile(r"/[A-Za-z0-9_./-]{1,200}")


def configured_push_tokens(options):
    """Token dự phòng nhập tay; nguồn chính là add-on danh bạ (xem targets.py)."""
    accounts = options["extensions"]
    tokens = {}
    for account in accounts:
        if account.get("push_token"):
            tokens[account["number"]] = account["push_token"]
    for token in tokens.values():
        if not re.fullmatch(r"[A-Za-z0-9_:-]{20,4096}", token):
            raise ValueError("Cấu hình Push cần mã FCM hợp lệ.")
    if len(set(tokens.values())) != len(tokens):
        raise ValueError("Mỗi máy lẻ cần mã FCM riêng.")
    return tokens


def internal_secret(options):
    """Mã nội bộ hợp lệ, hoặc chuỗi rỗng nếu tính năng liên thông bị tắt."""
    secret = options.get("internal_secret") or ""
    return secret if re.fullmatch(r"[\x21-\x7e]{32,256}", secret) else ""


def new_password(generate=None):
    """Mật khẩu SIP sinh ngẫu nhiên, luôn đạt mọi điều kiện của render() (kể cả chế độ Internet).

    token_urlsafe(24) cho 32 ký tự [A-Za-z0-9_-], nhưng khoảng 0,5% lần sinh không có chữ số,
    khi đó render() từ chối. Nên sinh lại đến khi có cả chữ lẫn số. generate được truyền vào để kiểm thử.
    """
    generate = generate or (lambda: secrets.token_urlsafe(24))
    while True:
        password = generate()
        if (
            re.fullmatch(r"[A-Za-z0-9_-]{24,96}", password)
            and re.search(r"[A-Za-z]", password)
            and re.search(r"[0-9]", password)
        ):
            return password


def active_tls_dir(confdir=None):
    """Thư mục chứng chỉ đang nạp: đường /ssl lúc khởi động, hoặc bản đã xoay khi không có cuộc gọi."""
    marker = tls.active(confdir or CONFDIR)
    return marker["dir"] if marker and TLS_PATH.fullmatch(marker["dir"]) else "/ssl"


def render(options, tls_dir=None):
    tls_dir = tls_dir or active_tls_dir()
    if not TLS_PATH.fullmatch(tls_dir):
        raise ValueError("Thư mục chứng chỉ TLS không hợp lệ.")
    address = ipaddress.IPv4Address(options["lan_ip"])
    network = ipaddress.IPv4Network(options["lan_subnet"])
    private_networks = ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    if (
        not any(network.subnet_of(ipaddress.IPv4Network(net)) for net in private_networks)
        or address not in network
        or address in (network.network_address, network.broadcast_address)
    ):
        raise ValueError("Cần IP máy chủ và mạng LAN IPv4 riêng hợp lệ.")
    accounts = options["extensions"]
    if not isinstance(accounts, list) or len(accounts) < 2:
        raise ValueError("Cấu hình ít nhất 2 máy lẻ.")
    public_host = options.get("internet_host", "").lower()
    if public_host and not re.fullmatch(
        r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,62}",
        public_host,
    ):
        raise ValueError("internet_host phải là tên miền đầy đủ.")
    transport = "internet-tls" if public_host else "lan-udp"
    protocol = "tls" if public_host else "udp"
    port = 5061 if public_host else 5060
    transport_options = (
        "method=tlsv1_2\n"
        f"cert_file={tls_dir}/voip-fullchain.pem\n"
        f"priv_key_file={tls_dir}/voip-privkey.pem\n"
        f"external_signaling_address={public_host}\n"
        f"external_media_address={public_host}\n"
        if public_host else ""
    )
    endpoint_options = (
        "media_encryption=sdes\nmedia_encryption_optimistic=no"
        if public_host else f"deny=0.0.0.0/0\npermit={network}"
    )
    push_tokens = configured_push_tokens(options)
    linked = bool(internal_secret(options))
    # rtp_keepalive: khi máy kia "Giữ máy" (image không có nhạc chờ) tổng đài không còn gì để
    # gửi; gói comfort noise mỗi 2 giây giúp máy bị giữ không tưởng là mất luồng.
    pjsip = [f"""[{transport}]
type=transport
protocol={protocol}
bind={address}:{port}
local_net={network}
{transport_options}

[phone](!)
type=endpoint
transport={transport}
context=internal
disallow=all
allow=opus,g722,alaw,ulaw,vp8,h264
max_video_streams=1
direct_media=no
media_address={address}
bind_rtp_to_media_address=yes
ice_support=no
rtp_symmetric=yes
force_rport=yes
rewrite_contact=yes
rtp_keepalive=2
; Máy rớt mạng không gửi BYE: không có TIẾNG (RTP luồng âm thanh) quá 20 giây thì tổng đài cúp cuộc
; gọi và nhả khóa voip-line; tổng đài cắt trước thời gian 45 giây nortp của ứng dụng.
; Chỉ luồng tiếng được tính (bản vá res_pjsip_rtp_timeout_audio.patch): hình im không cúp cuộc gọi.
; Giữ máy (sendonly/inactive) được 600 giây.
rtp_timeout=20
rtp_timeout_hold=600
{endpoint_options}
"""]
    dialplan = ["[internal]"]
    chat_routes = []
    numbers = set()
    passwords = set()
    for account in accounts:
        number = account["number"]
        password = account["password"]
        if not re.fullmatch(r"[1-9][0-9]{2,5}", number) or number in numbers:
            raise ValueError("Số máy lẻ phải có 3–6 chữ số và không trùng.")
        if not re.fullmatch(r"[A-Za-z0-9_-]{20,96}", password):
            raise ValueError("Mật khẩu cần 20–96 ký tự chữ, số, dấu gạch hoặc gạch dưới.")
        if public_host and (
            len(password) < 24 or not re.search(r"[A-Za-z]", password)
            or not re.search(r"[0-9]", password) or password in passwords
        ):
            raise ValueError("Internet yêu cầu mật khẩu SIP riêng cho từng máy lẻ, dài ít nhất 24 ký tự có chữ và số.")
        passwords.add(password)
        numbers.add(number)
        pjsip.append(f"""[{number}](phone)
auth=auth-{number}
aors={number}
callerid=<{number}>
message_context=family-chat-{number}

[auth-{number}]
type=auth
auth_type=userpass
username={number}
password={password}

[{number}]
type=aor
max_contacts=1
remove_existing=yes
qualify_frequency=60
""")
        # Thân tin: Asterisk đếm ngoặc trên nội dung đã thay vào ${HÀM(...)}, nên ")" rồi ":" làm tin
        # bị cắt. STRREPLACE nhận tên biến nên an toàn với mọi nội dung: đổi "~" thành "~0" rồi ")"
        # thành "~1" trước khi mã hóa base64; push.py đổi ngược lại (decode_chat_body).
        # Mã tin do ứng dụng gửi (docs/chat-truc-tiep.md mục 4), chỉ nhận đúng 32 ký tự [a-f0-9].
        # Header là dữ liệu lạ: "):" trong giá trị bị hiểu là hết hàm rồi cắt chuỗi, nên khử
        # bằng REPLACE (nhận tên biến, không nhận nội dung) trước khi đưa vào REGEX.
        chat_routes.append(f"""[family-chat-{number}]
exten => _X.,1,Set(VOIP_CHAT_BODY=${{MESSAGE(body)}})
 same => n,Set(VOIP_CHAT_BODY=${{STRREPLACE(VOIP_CHAT_BODY,~,~0)}})
 same => n,Set(VOIP_CHAT_BODY=${{STRREPLACE(VOIP_CHAT_BODY,),~1)}})
 same => n,Set(VOIP_CHAT_BODY=${{BASE64_ENCODE(${{VOIP_CHAT_BODY}})}})
 same => n,Set(VOIP_CHAT_ID=${{MESSAGE_DATA(X-VoIP-Chat-ID)}})
 same => n,Set(VOIP_CHAT_ID=${{REPLACE(VOIP_CHAT_ID,():,-)}})
 same => n,ExecIf($[${{REGEX("^[a-f0-9]{{32}}$" ${{VOIP_CHAT_ID}})}} = 0]?Set(VOIP_CHAT_ID=))
 same => n,AGI(/push.py,chat,{number},${{EXTEN}})
 same => n,Hangup()
""")
        # Hint gộp trạng thái PJSIP và trạng thái Custom (đang chờ đánh thức) cho API 8200.
        dialplan.append(f"exten => {number},hint,PJSIP/{number}&Custom:voip-{number}")
        dialplan.append(push_route(number) if linked or number in push_tokens else direct_route(number))
    # Bộ đệm jitter thích ứng chỉ cho chân KHÔNG dùng Opus (voip-claim: máy gọi, voip-answered:
    # máy nhận). Với Opus, bộ đệm của Asterisk bỏ mất thoại sau quãng DTX (đã kiểm thử), còn
    # ứng dụng đã có bộ đệm jitter, FEC và PLC riêng ở đầu nhận.
    # Video (v0.2.3) thêm qua re-INVITE sau khi cuộc thoại đã thiết lập: CHANNEL(audionativeformat)
    # chỉ mô tả luồng âm thanh nên không đổi; JITTERBUFFER chỉ xử lý khung thoại, không chạm video.
    dialplan.append("""[voip-push-header]
exten => s,1,Set(PJSIP_HEADER(add,X-VoIP-Call)=${ARG1})
 same => n,Return()

[voip-answered]
exten => s,1,ExecIf($[${REGEX("opus" ${CHANNEL(audionativeformat)})} = 0]?Set(JITTERBUFFER(adaptive)=default))
 same => n,Set(DEVICE_STATE(Custom:voip-${ARG1})=NOT_INUSE)
 same => n,Set(DEVICE_STATE(Custom:voip-${ARG2})=NOT_INUSE)
 same => n,Return()
""")
    dialplan.append("""[voip-claim]
exten => s,1,Set(VOIP_CALLER=${CHANNEL(endpoint)})
 same => n,GotoIf($["${VOIP_CALLER}" = "${ARG1}"]?busy-self)
 same => n,GotoIf($[${TRYLOCK(voip-line-${VOIP_CALLER})} = 0]?busy-caller)
 same => n,GotoIf($[${TRYLOCK(voip-line-${ARG1})} = 1]?available)
 same => n,Log(NOTICE,VoIP Busy ${ARG1}: khóa máy nhận đang giữ máy gọi ${VOIP_CALLER})
 same => n,ExecIf($["${ARG2}" = "1"]?AGI(/push.py,missed,${VOIP_CALLER},${ARG1}))
 same => n,Hangup(17)
 same => n(busy-self),Hangup(17)
 same => n(busy-caller),Log(NOTICE,VoIP Busy ${ARG1}: khóa máy gọi ${VOIP_CALLER} vẫn giữ, không ghi gọi nhỡ)
 same => n,Hangup(17)
 same => n(available),Set(CHANNEL(hangup_handler_push)=voip-release,s,1(${VOIP_CALLER},${ARG1},${ARG3}))
 same => n,Set(DEVICE_STATE(Custom:voip-${VOIP_CALLER})=RINGING)
 same => n,Set(DEVICE_STATE(Custom:voip-${ARG1})=RINGING)
 same => n,ExecIf($[${REGEX("opus" ${CHANNEL(audionativeformat)})} = 0]?Set(JITTERBUFFER(adaptive)=default))
 same => n,Return()

[voip-release]
exten => s,1,Set(DEVICE_STATE(Custom:voip-${ARG1})=NOT_INUSE)
 same => n,Set(DEVICE_STATE(Custom:voip-${ARG2})=NOT_INUSE)
 same => n,Set(VOIP_UNLOCK=${UNLOCK(voip-line-${ARG2})})
 same => n,Set(VOIP_UNLOCK=${UNLOCK(voip-line-${ARG1})})
 same => n,ExecIf($["${ARG3}" != "" & "${VOIP_PUSH_TARGET}" != "0"]?AGI(/push.py,cancel,${ARG2},${ARG3}))
 same => n,Return()
""")
    dialplan.extend(chat_routes)
    return {
        "pjsip.conf": "\n".join(pjsip),
        "extensions.conf": "\n".join(dialplan) + "\n",
        "rtp.conf": "[general]\nrtpstart=10000\nrtpend=10100\nstrictrtp=yes\nicesupport=no\n",
        # Chế độ Internet: Asterisk phân giải internet_host một lần lúc nạp transport. Nếu IP WAN đổi
        # (hoặc DNS chưa có lúc HAOS khởi động), SDP vẫn quảng bá IP cũ và RTP không tới được. dnsmgr
        # chỉ ghi đè khi có địa chỉ mới; lỗi DNS tạm thời giữ địa chỉ cũ.
        # refreshinterval=0: luồng nền của Asterisk chạy một lần lúc khởi động rồi không hẹn lại.
        # (Bản 0.3.3 có chu kỳ 60 nên luồng quay liên tục khi
        # hai nhịp va nhau, xem dnsmgr_loop trong services.py). Làm mới định kỳ do services.py gọi
        # "dnsmgr refresh" mỗi 60 giây. Chế độ LAN không có tên miền nào để theo dõi nên tắt.
        "dnsmgr.conf": "[general]\nenable=yes\nrefreshinterval=0\n" if public_host else "[general]\nenable=no\n",
        "manager.conf": "[general]\nenabled=no\n",
        "http.conf": "[general]\nenabled=no\n",
        "ari.conf": "[general]\nenabled=no\n",
        # Lịch sử cuộc gọi, kể cả cuộc không trả lời; web quản trị đọc /data/master.db.
        "cdr.conf": "[general]\nenable=yes\nunanswered=yes\ncongestion=no\nbatch=no\n",
        "cdr_sqlite3_custom.conf": "[master]\ntable => cdr\n"
            "columns => calldate, answerdate, src, dst, duration, billsec, disposition, uniqueid\n"
            "values => '${CDR(start)}','${CDR(answer)}','${CDR(src)}','${CDR(dst)}',"
            "'${CDR(duration)}','${CDR(billsec)}','${CDR(disposition)}','${CDR(uniqueid)}'\n",
        # Trạng thái Custom lưu trong astdb: xóa khi khởi động để không kẹt "bận" sau sự cố.
        "cli.conf": "[startup_commands]\n" + "".join(
            f"devstate change Custom:voip-{number} NOT_INUSE = yes\n" for number in sorted(numbers)),
        "cel.conf": "[general]\nenable=no\n",
        "logger.conf": "[general]\ndateformat=%Y-%m-%d %H:%M:%S.%3q %z\nqueue_log=no\n\n[logfiles]\nconsole => warning,error,notice\n",
        "modules.conf": """[modules]
autoload=yes
noload=res_pjsip_endpoint_identifier_anonymous.so
noload=res_pjsip_transport_websocket.so
noload=res_http_websocket.so
noload=chan_sip.so
noload=chan_iax2.so
noload=chan_mgcp.so
noload=chan_skinny.so
noload=chan_unistim.so
noload=chan_ooh323.so
noload=chan_motif.so
noload=chan_dongle.so
noload=res_snmp.so
noload=res_phoneprov.so
noload=res_pjsip_phoneprov_provider.so
noload=res_aeap.so
noload=res_speech_aeap.so
noload=res_stun_monitor.so
noload=chan_console.so
noload=chan_websocket.so
noload=res_hep.so
noload=res_hep_rtcp.so
noload=res_hep_pjsip.so
noload=res_ari.so
noload=res_pjsip_notify.so
noload=res_calendar.so
noload=res_parking.so
noload=app_agent_pool.so
noload=app_confbridge.so
noload=app_page.so
noload=cdr_manager.so
noload=cel_custom.so
noload=cdr_custom.so
noload=cdr_csv.so
noload=cel_sqlite3_custom.so
noload=app_followme.so
noload=app_festival.so
noload=res_http_media_cache.so
noload=app_voicemail.so
noload=app_amd.so
noload=app_alarmreceiver.so
noload=pbx_lua.so
noload=pbx_dundi.so
noload=res_ari_endpoints.so
noload=app_stasis.so
noload=res_ari_events.so
noload=pbx_ael.so
noload=res_ari_sounds.so
noload=res_ari_device_states.so
noload=res_ari_asterisk.so
noload=res_ari_applications.so
noload=res_ari_bridges.so
noload=res_ari_playbacks.so
noload=res_ari_recordings.so
noload=res_ari_channels.so
noload=app_queue.so
""",
    }


def direct_route(extension):
    """Không liên thông danh bạ và không có token: chắc chắn không đánh thức được, gọi thẳng.

    Bỏ qua AGI để không thêm độ trễ; vẫn giữ đường, trạng thái bận và CDR.
    """
    # Hết giờ không ai nghe: DIALSTATUS=NOANSWER trả 480 (Hangup(19)) thay vì 603 mặc định.
    return f"""exten => {extension},1,Gosub(voip-claim,s,1({extension},0))
 same => n,Dial(PJSIP/{extension},60,U(voip-answered^{extension}^${{VOIP_CALLER}}))
 same => n,Log(NOTICE,VoIP Dial {extension}: DIALSTATUS=${{DIALSTATUS}})
 same => n,GotoIf($["${{DIALSTATUS}}" = "NOANSWER"]?noanswer)
 same => n,Hangup()
 same => n(noanswer),Hangup(19)
"""


def push_route(extension):
    # Không báo chuông sớm ở đây: máy gọi chỉ nhận 100 Trying cho tới khi máy nhận trả 180 qua Dial.
    # Nếu máy nhận không bao giờ đăng ký, máy gọi không nghe chuông giả và kết thúc bằng Hangup(19).
    return f"""exten => {extension},1,Set(VOIP_CALL=${{MD5(${{UNIQUEID}}-${{RAND(100000,999999)}})}})
 same => n,Gosub(voip-claim,s,1({extension},1,${{VOIP_CALL}}))
 same => n,Log(NOTICE,VoIP Timing {extension}: ROUTE_ENTERED call=${{VOIP_CALL}})
 same => n,Set(VOIP_DEADLINE=$[${{EPOCH}} + 60])
 same => n,Set(VOIP_BASE=${{SHA1(contact:${{PJSIP_DIAL_CONTACTS({extension})}})}})
 same => n,Set(VOIP_PUSH_SENT=0)
 same => n,Set(VOIP_PUSH_RESULT=AGI_NO_RESULT)
 same => n,Set(VOIP_PUSH_TARGET=)
 same => n,AGI(/push.py,{extension},${{VOIP_CALL}},${{VOIP_CALLER}})
 same => n,GotoIf($["${{VOIP_PUSH_TARGET}}" != "1"]?direct)
 same => n,Log(NOTICE,VoIP Push {extension}: ${{VOIP_PUSH_RESULT}} call=${{VOIP_CALL}})
 same => n,GotoIf($[${{VOIP_PUSH_SENT}} = 1]?wait)
 same => n,Hangup(20)
 same => n(wait),Set(VOIP_TRIES=0)
 same => n,While($[${{VOIP_TRIES}} < 1200])
 same => n,Set(VOIP_CONTACT=${{PJSIP_DIAL_CONTACTS({extension})}})
 same => n,GotoIf($[${{LEN(${{VOIP_CONTACT}})}} > 0 & "${{SHA1(contact:${{VOIP_CONTACT}})}}" != "${{VOIP_BASE}}"]?dial)
 same => n,Wait(0.05)
 same => n,Set(VOIP_TRIES=$[${{VOIP_TRIES}} + 1])
 same => n,EndWhile()
 same => n,Hangup(19)
 same => n(dial),Log(NOTICE,VoIP Timing {extension}: REGISTRATION_SEEN call=${{VOIP_CALL}} tries=${{VOIP_TRIES}})
 same => n,Set(VOIP_RING_LEFT=$[${{VOIP_DEADLINE}} - ${{EPOCH}}])
 same => n,GotoIf($[${{VOIP_RING_LEFT}} <= 0]?expired)
 same => n,Log(NOTICE,VoIP Timing {extension}: DIAL_START call=${{VOIP_CALL}} ring_left=${{VOIP_RING_LEFT}})
 same => n,Dial(PJSIP/{extension},${{VOIP_RING_LEFT}},b(voip-push-header^s^1(${{VOIP_CALL}}))U(voip-answered^{extension}^${{VOIP_CALLER}}))
 same => n,Log(NOTICE,VoIP Dial {extension}: DIALSTATUS=${{DIALSTATUS}} call=${{VOIP_CALL}})
 same => n,GotoIf($["${{DIALSTATUS}}" = "NOANSWER"]?expired)
 same => n,Hangup()
 same => n(expired),Hangup(19)
 same => n(direct),Set(VOIP_PUSH_TARGET=0)
 same => n,Dial(PJSIP/{extension},60,U(voip-answered^{extension}^${{VOIP_CALLER}}))
 same => n,Log(NOTICE,VoIP Dial {extension}: DIALSTATUS=${{DIALSTATUS}})
 same => n,GotoIf($["${{DIALSTATUS}}" = "NOANSWER"]?expired)
 same => n,Hangup()
"""


def write_private(path, content):
    """Ghi tệp 0600 theo kiểu thay thế nguyên tử."""
    temporary = path.with_name(path.name + ".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as output:
        output.write(content)
    temporary.replace(path)


def write_configuration(options, configuration, confdir=CONFDIR):
    for filename, content in configuration.items():
        write_private(confdir / filename, content)
    write_private(confdir / "options.json", json.dumps(options))


def supervisor_request(path, body=None, timeout=10):
    """Gọi API Supervisor của chính add-on này (/addons/self/...)."""
    token = os.environ.get("SUPERVISOR_TOKEN")
    if not token:
        raise OSError("Không có SUPERVISOR_TOKEN")
    request = Request(
        os.environ.get("SUPERVISOR_URL", "http://supervisor") + path,
        data=None if body is None else json.dumps(body).encode(),
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
        method="GET" if body is None else "POST",
    )
    with urlopen(request, timeout=timeout) as response:
        return json.loads(response.read()).get("data") or {}


def detect_directory_url(hostname):
    """Hai add-on cùng kho chỉ khác phần slug trong hostname: <kho>-voip-server."""
    match = re.fullmatch(r"([a-z0-9]+)-voip-server", hostname or "")
    return f"http://{match[1]}-family-directory:8101" if match else ""


def complete_options(options):
    """Bổ sung giá trị suy ra được; cảnh báo cấu hình liên thông sai mà không chặn tổng đài."""
    secret = options.get("internal_secret") or ""
    if options.get("push_extension") or options.get("push_device_token"):
        print("Cảnh báo: push_extension/push_device_token đã bị bỏ, không còn tác dụng.", file=sys.stderr)
    if secret and len(secret) < 32:
        print("Cảnh báo: internal_secret ngắn hơn 32 ký tự, tắt liên thông với danh bạ.", file=sys.stderr)
    elif secret and not options.get("directory_url"):
        try:
            url = detect_directory_url(supervisor_request("/addons/self/info").get("hostname"))
        except (OSError, ValueError):
            url = ""
        if url:
            options["directory_url"] = url
            print(f"Danh bạ (tự dò): {url}", file=sys.stderr)
        else:
            print("Cảnh báo: không tự dò được danh bạ, hãy đặt directory_url.", file=sys.stderr)
    return options


CGNAT_NETWORK = ipaddress.IPv4Network("100.64.0.0/10")


def network_summary(options, resolve=socket.getaddrinfo):
    """Các dòng mô tả nơi tổng đài đang nghe, để đọc log biết điện thoại ngoài mạng có gọi được không.

    Không chứa mật khẩu, mã bí mật hay token. Lỗi phân giải DNS chỉ thành cảnh báo, không chặn tổng đài.
    """
    address = options["lan_ip"]
    public_host = (options.get("internet_host") or "").lower()
    if not public_host:
        return [
            f"Chế độ mạng nội bộ: SIP UDP {address}:5060, chỉ nhận từ {options['lan_subnet']}. "
            "Điện thoại ở mạng khác (4G/5G, Wi-Fi của router phía trước) sẽ không gọi được."
        ]
    lines = [
        f"Chế độ Internet: SIP TLS {address}:5061, bắt buộc SRTP.",
        "Trên MỌI router giữa Internet và máy này cần chuyển tiếp TCP 5061 và UDP 10000–10100. Không mở cổng 5060.",
    ]
    try:
        infos = resolve(public_host, 5061, socket.AF_INET, socket.SOCK_STREAM)
        targets = sorted({info[4][0] for info in infos})
    except (OSError, UnicodeError, ValueError, IndexError):
        targets = []
    if not targets:
        lines.append("Cảnh báo: không phân giải được internet_host.")
        return lines
    for target in targets:
        ip = ipaddress.IPv4Address(target)
        if ip.is_private or ip in CGNAT_NETWORK:
            lines.append(
                f"Cảnh báo: {public_host} trỏ tới {target}, là IP riêng hoặc CGNAT "
                "nên không truy cập được từ Internet. Kiểm tra lại bản ghi DNS và IP công cộng."
            )
    return lines


def main():
    os.umask(0o077)
    import autoconf   # nạp muộn: autoconf import run, tránh vòng import lúc nạp mô-đun

    confdir = CONFDIR
    confdir.mkdir(mode=0o700, exist_ok=True)
    try:
        options = autoconf.bootstrap(json.loads(Path("/data/options.json").read_text()))
        configuration = render(options)
        if options.get("internet_host"):
            for certificate in (tls.CERT_NAME, tls.KEY_NAME):
                if not (tls.SOURCE / certificate).is_file():
                    sys.exit(f"Thiếu file /ssl/{certificate} để bật SIP TLS.")
    except ValueError as error:
        sys.exit(f"Cấu hình VoIP không hợp lệ: {error}" if str(error).startswith(("Internet yêu cầu", "internet_host"))
                 else "Cấu hình VoIP không hợp lệ. Kiểm tra IP LAN, subnet và các máy lẻ.")
    except (OSError, KeyError, TypeError):
        sys.exit("Cấu hình VoIP không hợp lệ. Kiểm tra IP LAN, subnet và các máy lẻ.")
    if options.get("internet_host"):
        tls.record_startup(confdir)
    write_configuration(complete_options(options), configuration, confdir)
    for line in network_summary(options):
        print(line, file=sys.stderr)
    (confdir / "asterisk.conf").write_text(f"""[directories]
astetcdir => {confdir}
astmoddir => /usr/lib/asterisk/modules
astvarlibdir => /usr/share/asterisk
astdatadir => /usr/share/asterisk
astdbdir => /data
astkeydir => {confdir}
astspooldir => /var/spool/asterisk
astrundir => {confdir}
astlogdir => /data
""")
    os.environ["TZ"] = "Asia/Ho_Chi_Minh"
    # Web quản trị (Ingress) và API nội bộ chạy tiến trình riêng, không nằm trên đường gọi.
    services = Path(__file__).with_name("services.py")
    subprocess.Popen([sys.executable, str(services)], stdin=subprocess.DEVNULL)
    os.execvp("asterisk", ["asterisk", "-f", "-C", str(confdir / "asterisk.conf")])


if __name__ == "__main__":
    main()
