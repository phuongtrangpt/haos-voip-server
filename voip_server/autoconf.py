"""Tự cấu hình khi khởi động (docs/cau-noi-push.md mục 4). Chạy trong run.py trước khi render().

- lan_ip/lan_subnet trống: dò từ giao diện có đường mặc định. Không lưu vào Supervisor, vì địa chỉ
  DHCP có thể đổi; mỗi lần khởi động dò lại.
- extensions trống: tạo 101 và 102 với mật khẩu ngẫu nhiên, lưu vào /data/voip-state.json trước rồi
  mới ghi vào options của Supervisor. Lưu Supervisor thất bại thì lần sau vẫn dùng đúng mật khẩu này.
- internal_secret trống: sinh và giữ trong /data (0600), không ghi ra options của Supervisor.
  Giá trị người dùng nhập luôn được ưu tiên.
"""

import ipaddress
import json
from pathlib import Path
import re
import secrets
import socket
import struct
import sys

import run

STATE = Path("/data/voip-state.json")
ROUTE = Path("/proc/net/route")
SIOCGIFADDR = 0x8915
SIOCGIFNETMASK = 0x891B
PRIVATE = tuple(ipaddress.ip_network(net) for net in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))
NUMBER = re.compile(r"[1-9][0-9]{2,5}")
PASSWORD = re.compile(r"[A-Za-z0-9_-]{20,96}")
# Khóa cũ không còn trong schema: không chuyển ngược lên Supervisor.
RETIRED = ("push_extension", "push_device_token")


def log(text):
    print(f"VoIP autoconf: {text}", file=sys.stderr, flush=True)


def default_interface(route_text):
    """Tên giao diện của đường mặc định trong /proc/net/route, hoặc None."""
    for line in route_text.splitlines()[1:]:
        fields = line.split()
        if len(fields) >= 2 and fields[1] == "00000000":
            return fields[0]
    return None


def interface_network(name, ioctl=None):
    """(địa chỉ IPv4, mạng) của giao diện. ioctl được truyền vào để kiểm thử."""
    if ioctl is None:
        import fcntl
        ioctl = fcntl.ioctl
    request = struct.pack("256s", name.encode()[:15])
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        # sockaddr_in nằm ở offset 16 của ifreq; địa chỉ IPv4 ở offset 4 bên trong nó.
        address = socket.inet_ntoa(ioctl(sock.fileno(), SIOCGIFADDR, request)[20:24])
        mask = socket.inet_ntoa(ioctl(sock.fileno(), SIOCGIFNETMASK, request)[20:24])
    return address, str(ipaddress.IPv4Network(f"{address}/{mask}", strict=False))


def detect_lan(route_path=ROUTE, ioctl=None):
    """(lan_ip, lan_subnet) riêng tư của đường mặc định, hoặc None nếu không dò được."""
    try:
        name = default_interface(route_path.read_text())
        if not name:
            return None
        address, subnet = interface_network(name, ioctl)
    except (OSError, ValueError):
        return None
    network = ipaddress.IPv4Network(subnet)
    if not any(network.subnet_of(private) for private in PRIVATE):
        return None
    return address, subnet


def read_state(path):
    try:
        value = json.loads(path.read_text())
    except (OSError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def valid_accounts(accounts):
    return (isinstance(accounts, list) and len(accounts) >= 2 and all(
        isinstance(item, dict) and NUMBER.fullmatch(str(item.get("number", "")))
        and PASSWORD.fullmatch(str(item.get("password", ""))) for item in accounts))


def new_accounts():
    return [{"number": number, "password": run.new_password()} for number in ("101", "102")]


def save_supervisor(changes):
    """Ghi các khóa còn trống trong options của Supervisor, theo đúng đường của web quản trị."""
    raw = run.supervisor_request("/addons/self/info")["options"]
    raw = {key: value for key, value in raw.items() if key not in RETIRED}
    updates = {key: value for key, value in changes.items() if not raw.get(key)}
    if updates:
        run.supervisor_request("/addons/self/options", {"options": {**raw, **updates}})


def bootstrap(options, state_path=STATE, detect=detect_lan, save=save_supervisor):
    """Trả bản options đã điền phần trống. Không bao giờ ghi đè giá trị người dùng đã nhập."""
    options = dict(options)
    if not options.get("lan_ip") or not options.get("lan_subnet"):
        found = detect()
        if found is None:
            log("không dò được mạng LAN; hãy điền lan_ip và lan_subnet")
        else:
            if not options.get("lan_ip"):
                options["lan_ip"] = found[0]
            if not options.get("lan_subnet"):
                options["lan_subnet"] = found[1]
            log(f"dò mạng LAN: {options['lan_ip']} trong {options['lan_subnet']}")

    state = read_state(state_path)
    changes = {}
    generated_accounts = generated_secret = False

    if not options.get("extensions"):
        stored = state.get("extensions")
        if valid_accounts(stored):
            accounts = stored
        else:
            accounts = new_accounts()
            state["extensions"] = accounts
            generated_accounts = True
        options["extensions"] = accounts
        changes["extensions"] = accounts

    if not options.get("internal_secret"):
        stored = state.get("internal_secret")
        if isinstance(stored, str) and run.internal_secret({"internal_secret": stored}):
            options["internal_secret"] = stored
        else:
            state["internal_secret"] = secrets.token_urlsafe(32)
            options["internal_secret"] = state["internal_secret"]
            generated_secret = True

    if generated_accounts or generated_secret:
        try:
            run.write_private(state_path, json.dumps(state))
        except OSError:
            if generated_accounts:
                # Không lưu được thì lần sau sẽ sinh mật khẩu khác: dừng hẳn, không để máy lẻ đổi mật khẩu.
                sys.exit("Không lưu được /data/voip-state.json nên không tạo máy lẻ được.")
            # Mã nội bộ chưa lưu được: tắt liên thông đến khi lưu được, không để đổi mã mỗi lần khởi động.
            options["internal_secret"] = ""
            log("không lưu được mã nội bộ, tạm tắt liên thông với danh bạ")

    if changes:
        try:
            save(changes)
        except (OSError, KeyError, TypeError, ValueError):
            log("chưa ghi được máy lẻ vào cấu hình Supervisor; lần khởi động sau sẽ dùng cùng mật khẩu")
    return options
