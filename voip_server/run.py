import ipaddress
import json
import os
from pathlib import Path
import re
import sys


def configured_push_tokens(options):
    accounts = options["extensions"]
    numbers = {account["number"] for account in accounts}
    tokens = {}
    legacy_number = options.get("push_extension", "")
    legacy_token = options.get("push_device_token", "")
    if legacy_number or legacy_token:
        tokens[legacy_number] = legacy_token
    for account in accounts:
        if account.get("push_token"):
            tokens[account["number"]] = account["push_token"]
    for number, token in tokens.items():
        if number not in numbers or not re.fullmatch(r"[A-Za-z0-9_:-]{20,4096}", token or ""):
            raise ValueError("Cấu hình Push cần số máy lẻ và mã FCM hợp lệ.")
    if len(set(tokens.values())) != len(tokens):
        raise ValueError("Mỗi máy lẻ cần mã FCM riêng.")
    return tokens


def render(options):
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
        "cert_file=/ssl/voip-fullchain.pem\n"
        "priv_key_file=/ssl/voip-privkey.pem\n"
        f"external_signaling_address={public_host}\n"
        f"external_media_address={public_host}\n"
        if public_host else ""
    )
    endpoint_options = (
        "media_encryption=sdes\nmedia_encryption_optimistic=no"
        if public_host else f"deny=0.0.0.0/0\npermit={network}"
    )
    push_tokens = configured_push_tokens(options)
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
allow=g722,alaw,ulaw
direct_media=no
media_address={address}
bind_rtp_to_media_address=yes
ice_support=no
rtp_symmetric=yes
force_rport=yes
rewrite_contact=yes
{endpoint_options}
"""]
    dialplan = ["[internal]"]
    chat_routes = []
    desktop_push_routes = []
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
        chat_routes.append(f"""[family-chat-{number}]
exten => _X.,1,Set(VOIP_CHAT_BODY=${{BASE64_ENCODE(${{MESSAGE(body)}})}})
 same => n,AGI(/push.py,chat,{number},${{EXTEN}})
 same => n,Hangup()
""")
        if account.get("windows"):
            desktop = f"{number}-windows"
            pjsip.append(f"""[{desktop}](phone)
auth=auth-{desktop}
aors={desktop}
callerid=<{number}>
message_context=family-chat-{number}

[auth-{desktop}]
type=auth
auth_type=userpass
username={desktop}
password={password}

[{desktop}]
type=aor
max_contacts=1
remove_existing=yes
qualify_frequency=60
""")
            route = f"exten => {number},1,Gosub(voip-claim,s,1({number},{int(number in push_tokens)}))"
            if number in push_tokens:
                targets = f"Local/{number}@voip-desktop-push/n"
                desktop_push_routes.append(push_route(number, local_branch=True))
            else:
                targets = f"${{PJSIP_DIAL_CONTACTS({number})}}"
            dialplan.append(f"""{route}
 same => n,Set(VOIP_DESKTOP=${{PJSIP_DIAL_CONTACTS({desktop})}})
 same => n,Set(__VOIP_ORIGIN=${{VOIP_CALLER}})
 same => n,Set(VOIP_PHONE={targets})
 same => n,GotoIf($[${{LEN(${{VOIP_DESKTOP}})}} = 0]?phone)
 same => n,GotoIf($[${{LEN(${{VOIP_PHONE}})}} = 0]?desktop)
 same => n,Dial(${{VOIP_DESKTOP}}&${{VOIP_PHONE}},60)
 same => n,Hangup()
 same => n(phone),GotoIf($[${{LEN(${{VOIP_PHONE}})}} = 0]?offline)
 same => n,Dial(${{VOIP_PHONE}},60)
 same => n,Hangup()
 same => n(desktop),Dial(${{VOIP_DESKTOP}},60)
 same => n,Hangup()
 same => n(offline),Hangup(20)
""")
        elif number in push_tokens:
            dialplan.append(push_route(number))
        else:
            dialplan.append(f"exten => {number},1,Gosub(voip-claim,s,1({number},0))\n same => n,Dial(PJSIP/{number},60)\n same => n,Hangup()")
    if desktop_push_routes:
        dialplan.extend(["[voip-desktop-push]", *desktop_push_routes, """[voip-desktop-cancel]
exten => s,1,AGI(/push.py,cancel,${ARG1},${ARG2})
 same => n,Return()
"""])
    if push_tokens:
        dialplan.append("""[voip-push-header]
exten => s,1,Set(PJSIP_HEADER(add,X-VoIP-Call)=${ARG1})
 same => n,Return()
""")
    dialplan.append("""[voip-claim]
exten => s,1,Set(VOIP_ENDPOINT=${CHANNEL(endpoint)})
 same => n,Set(VOIP_CALLER=${CUT(VOIP_ENDPOINT,-,1)})
 same => n,GotoIf($["${VOIP_CALLER}" = "${ARG1}"]?busy)
 same => n,GotoIf($[${TRYLOCK(voip-line-${VOIP_CALLER})} = 0]?busy)
 same => n,GotoIf($[${TRYLOCK(voip-line-${ARG1})} = 1]?available)
 same => n,ExecIf($["${ARG2}" = "1"]?AGI(/push.py,missed,${VOIP_CALLER},${ARG1}))
 same => n(busy),Hangup(17)
 same => n(available),Set(CHANNEL(hangup_handler_push)=voip-release,s,1(${VOIP_CALLER},${ARG1},${ARG3}))
 same => n,Return()

[voip-release]
exten => s,1,Set(VOIP_UNLOCK=${UNLOCK(voip-line-${ARG2})})
 same => n,Set(VOIP_UNLOCK=${UNLOCK(voip-line-${ARG1})})
 same => n,ExecIf($["${ARG3}" != ""]?AGI(/push.py,cancel,${ARG2},${ARG3}))
 same => n,Return()
""")
    dialplan.extend(chat_routes)
    return {
        "pjsip.conf": "\n".join(pjsip),
        "extensions.conf": "\n".join(dialplan) + "\n",
        "rtp.conf": "[general]\nrtpstart=10000\nrtpend=10100\nstrictrtp=yes\nicesupport=no\n",
        "manager.conf": "[general]\nenabled=no\n",
        "http.conf": "[general]\nenabled=no\n",
        "ari.conf": "[general]\nenabled=no\n",
        "cdr.conf": "[general]\nenable=no\n",
        "cel.conf": "[general]\nenable=no\n",
        "logger.conf": "[general]\ndateformat=%Y-%m-%d %H:%M:%S.%3q %z\n\n[logfiles]\nconsole => warning,error,notice\n",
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
noload=cdr_sqlite3_custom.so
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


def push_route(extension, local_branch=False):
    if local_branch:
        claim = f"Set(CHANNEL(hangup_handler_push)=voip-desktop-cancel,s,1({extension},${{VOIP_CALL}}))"
    else:
        claim = f"Gosub(voip-claim,s,1({extension},1,${{VOIP_CALL}}))"
    caller = "${VOIP_ORIGIN}" if local_branch else "${VOIP_CALLER}"
    return f"""exten => {extension},1,Set(VOIP_CALL=${{MD5(${{UNIQUEID}}-${{RAND(100000,999999)}})}})
 same => n,{claim}
 same => n,Log(NOTICE,VoIP Timing {extension}: ROUTE_ENTERED call=${{VOIP_CALL}})
 same => n,Ringing()
 same => n,Set(VOIP_DEADLINE=$[${{EPOCH}} + 60])
 same => n,Set(VOIP_BASE=${{SHA1(contact:${{PJSIP_DIAL_CONTACTS({extension})}})}})
 same => n,Set(VOIP_PUSH_SENT=0)
 same => n,Set(VOIP_PUSH_RESULT=AGI_NO_RESULT)
 same => n,AGI(/push.py,{extension},${{VOIP_CALL}},{caller})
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
 same => n,Dial(PJSIP/{extension},${{VOIP_RING_LEFT}},b(voip-push-header^s^1(${{VOIP_CALL}})))
 same => n,Hangup()
 same => n(expired),Hangup(19)
"""


def main():
    os.umask(0o077)
    try:
        options = json.loads(Path("/data/options.json").read_text())
        configuration = render(options)
        if options.get("internet_host"):
            for certificate in ("voip-fullchain.pem", "voip-privkey.pem"):
                if not (Path("/ssl") / certificate).is_file():
                    sys.exit(f"Thiếu file /ssl/{certificate} để bật SIP TLS.")
    except ValueError as error:
        sys.exit(f"Cấu hình VoIP không hợp lệ: {error}" if str(error).startswith(("Internet yêu cầu", "internet_host"))
                 else "Cấu hình VoIP không hợp lệ. Kiểm tra IP LAN, subnet và các máy lẻ.")
    except (OSError, KeyError, TypeError):
        sys.exit("Cấu hình VoIP không hợp lệ. Kiểm tra IP LAN, subnet và các máy lẻ.")
    confdir = Path("/run/voip-server")
    confdir.mkdir(mode=0o700, exist_ok=True)
    for filename, content in configuration.items():
        (confdir / filename).write_text(content)
    (confdir / "asterisk.conf").write_text(f"""[directories]
astetcdir => {confdir}
astmoddir => /usr/lib/asterisk/modules
astvarlibdir => /usr/share/asterisk
astdatadir => /usr/share/asterisk
astdbdir => /data
astkeydir => {confdir}
astspooldir => /var/spool/asterisk
astrundir => {confdir}
astlogdir => /var/log/asterisk
""")
    os.environ["TZ"] = "Asia/Ho_Chi_Minh"
    os.execvp("asterisk", ["asterisk", "-f", "-C", str(confdir / "asterisk.conf")])


if __name__ == "__main__":
    main()
