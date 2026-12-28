#!/usr/bin/env bash
# Kiểm thử đầu-cuối SIP/RTP với Asterisk thật. Đặt VOIP_TEST_PUSH=1 để thử luồng đánh thức.
set -euo pipefail
# Git Bash trên Windows: không tự đổi đường dẫn trong container, chỉ đổi đường dẫn máy chủ.
export MSYS_NO_PATHCONV=1
# VOIP_TEST_DNS=1: chế độ Internet (TLS, SRTP) và làm mới DNS: IP của tên miền đổi thì SDP của cuộc gọi mới
# phải đổi theo (tests/sip_dns.py). Một lượt, không push, không liên thông. Tổng đài chạy đúng image sản phẩm,
# refreshinterval=0 như run.py; chỉ nhịp "dnsmgr refresh" của add-on (services.py) làm mới được.
# VOIP_TEST_DNS_NO_NUDGE=1 (chỉ đọc khi VOIP_TEST_DNS=1): tắt nhịp của add-on và đặt sẵn IP A lúc khởi động.
# Pha 1 đạt ngay, pha đổi sang IP B phải thất bại, tức là ca kẹt IP cũ được chứng minh bằng thực nghiệm.
# VOIP_TEST_DNS_DEAD=1 (chỉ đọc khi VOIP_TEST_DNS=1): máy chủ DNS không trả lời (--dns 192.168.230.53), nhịp
# add-on giữ 60 giây như sản phẩm. Kiểm log không còn "already in progress"/"Negative time interval" và CPU.
dns=${VOIP_TEST_DNS:-0}
# Không Push thì chạy hai lượt: bật liên thông nhưng danh bạ hỏng, rồi không liên thông.
if [[ ${VOIP_TEST_PUSH:-0} != 1 && -z ${VOIP_TEST_LINK:-} && ${VOIP_TEST_RTP:-0} != 1 && ${VOIP_TEST_OUTAGE:-0} != 1 && $dns != 1 ]]; then
    VOIP_TEST_LINK=1 bash "$0"
    VOIP_TEST_LINK=0 bash "$0"
    exit 0
fi
link=${VOIP_TEST_LINK:-1}
if [[ $dns == 1 ]]; then link=0; fi   # chế độ Internet không cần liên thông danh bạ
# VOIP_TEST_STALE=1: kiểm thử cuộc gọi treo (tests/sip_stale.py), dùng tiền tố tên stale-.
stale=${VOIP_TEST_STALE:-0}
# VOIP_TEST_RTP=1: thời gian chờ RTP 20 giây, chỉ tính luồng tiếng (tests/sip_rtp_timeout.py). Chạy một lượt, không push.
rtp=${VOIP_TEST_RTP:-0}
# VOIP_TEST_OUTAGE=1: A đứt giữa cuộc gọi, B gửi tin trong hội thoại, A đổi địa chỉ (tests/sip_outage.py). Một lượt.
outage=${VOIP_TEST_OUTAGE:-0}
# Chọn ca chạy (msg info 481 reinvite), để trống thì chạy hết. Chỉ đọc khi VOIP_TEST_OUTAGE=1.
outage_cases=
if [[ $outage == 1 ]]; then outage_cases=${VOIP_TEST_OUTAGE_CASES:-}; fi
if [[ $((stale + rtp + outage + dns)) -gt 1 ]]; then
    echo "VOIP_TEST_STALE, VOIP_TEST_RTP, VOIP_TEST_OUTAGE và VOIP_TEST_DNS không dùng cùng lúc" >&2
    exit 2
fi
if [[ $dns == 1 && ${VOIP_TEST_PUSH:-0} == 1 ]]; then
    echo "VOIP_TEST_DNS không dùng cùng VOIP_TEST_PUSH" >&2
    exit 2
fi
client_script=sip_lan.py
prefix=voip-test
if [[ $stale == 1 ]]; then
    client_script=sip_stale.py
    prefix=stale
elif [[ $rtp == 1 ]]; then
    client_script=sip_rtp_timeout.py
    prefix=rtpt
elif [[ $outage == 1 ]]; then
    client_script=sip_outage.py
    prefix=outage
elif [[ $dns == 1 ]]; then
    prefix=dns
fi
host_path() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
image=${VOIP_IMAGE:-voip-server-test}
secret=test_internal_secret_0123456789abcdef
test_dir=$(mktemp -d)
container=
services=
client=
dnsdrop=
network=
hassio=
cleanup() {
    for item in $client $services $container $dnsdrop; do
        docker rm -f "$item" >/dev/null || true
    done
    for item in $network $hassio; do
        docker network rm "$item" >/dev/null || true
    done
    rm -rf "$test_dir"
}
trap cleanup EXIT

directory=http://172.30.33.10:8101
if [[ ${VOIP_TEST_PUSH:-0} != 1 ]]; then
    directory=http://172.30.33.99:8101   # không có ai nghe: mô phỏng danh bạ hỏng
fi
configured_secret=$secret
if [[ $link == 0 ]]; then
    # Mã ngắn hơn 32 ký tự được giữ nguyên nhưng tắt liên thông. Để trống thì tổng đài tự sinh mã (xem autoconf.py).
    configured_secret=tat
fi
# Chế độ Internet đòi mật khẩu SIP riêng từng máy lẻ, dài ít nhất 24 ký tự có chữ và số.
internet_json=
password_suffix=
lan_subnet=192.168.230.0/24
dns_client_ip=192.168.230.11
if [[ $dns == 1 ]]; then
    internet_json='"internet_host":"voip.test.example",'
    password_suffix=_safe
    # Máy 102 giả nằm NGOÀI mạng cục bộ (local_net) như máy ngoài nhà, nếu không SDP dùng IP LAN.
    lan_subnet=192.168.230.0/25
    dns_client_ip=192.168.230.200
fi
cat > "$test_dir/options.json" <<JSON
{${internet_json}"lan_ip":"192.168.230.10","lan_subnet":"$lan_subnet","internal_secret":"$configured_secret","directory_url":"$directory","extensions":[{"number":"101","password":"test_only_password_101$password_suffix"},{"number":"102","password":"test_only_password_102$password_suffix"},{"number":"103","password":"test_only_password_103$password_suffix"}]}
JSON
tests_dir=$(host_path "$PWD/tests")
server_mounts=(-v "$(host_path "$test_dir"):/data")
client_environment=(-e "VOIP_TEST_LINK=$link" -e "VOIP_HOLD_SECONDS=${VOIP_HOLD_SECONDS:-}")
# Chế độ DNS: chứng chỉ tự ký cho cổng 5061. VOIP_DNSMGR_NUDGE_SECONDS rút chu kỳ nhịp của add-on còn 5 giây.
server_dns=()
if [[ $dns == 1 ]]; then
    mkdir -p "$test_dir/ssl"
    docker run --rm --entrypoint python3 -v "$(host_path "$test_dir/ssl"):/out" -v "$tests_dir:/tests:ro" \
        "$image" /tests/make_cert.py /out 30 voip.test.example >/dev/null
    dns_name=voip.test.example
    dns_ip_a=203.0.113.10
    dns_ip_b=203.0.113.20
    # /etc/hosts của tổng đài là tệp gắn từ thư mục tạm, để IP có sẵn lúc khởi động khi cần.
    printf '127.0.0.1 localhost\n' > "$test_dir/hosts.base"
    cp "$test_dir/hosts.base" "$test_dir/hosts.live"
    dns_nudge=5
    if [[ ${VOIP_TEST_DNS_NO_NUDGE:-0} == 1 ]]; then
        dns_nudge=0
        echo "$dns_ip_a $dns_name" >> "$test_dir/hosts.live"
    fi
    if [[ ${VOIP_TEST_DNS_DEAD:-0} == 1 ]]; then
        dns_nudge=60   # nhịp đúng bằng sản phẩm; DNS chết thì tra tên mất 5 giây mỗi lần
    fi
    server_mounts+=(-v "$(host_path "$test_dir/ssl"):/ssl:ro")
    server_mounts+=(-v "$(host_path "$test_dir/hosts.live"):/etc/hosts")
    server_mounts+=(-e "VOIP_DNSMGR_NUDGE_SECONDS=$dns_nudge")
fi
if [[ ${VOIP_TEST_PUSH:-0} == 1 ]]; then
    # Bỏ CRLF của bản checkout trên Windows: shebang có CR thì AGI không chạy được.
    sed 's/\r$//' "$PWD/tests/fake_push.py" > "$test_dir/push.py"
    chmod 755 "$test_dir/push.py"
    server_mounts+=(-v "$(host_path "$test_dir/push.py"):/push.py:ro")
    client_environment+=(-e VOIP_TEST_PUSH_FILE=/call-data/wake -v "$(host_path "$test_dir"):/call-data:ro")
fi
# Hai mạng: LAN cho SIP và mạng giả Supervisor (gateway của HAOS thật là 172.30.32.1,
# ở đây địa chỉ đó được gán cho container tổng đài).
network="$prefix-lan-$$"
docker network create --subnet 192.168.230.0/24 "$network" >/dev/null
hassio="$prefix-hassio-$$"
docker network create --subnet 172.30.32.0/23 --gateway 172.30.33.254 "$hassio" >/dev/null

services=$(docker create --name "$prefix-services-$$" --network "$hassio" --ip 172.30.33.10 --entrypoint python3 \
    -v "$tests_dir:/tests:ro" -v "$(host_path "$test_dir"):/data:ro" "$image" /tests/fake_services.py)
docker start "$services" >/dev/null
if [[ $dns == 1 && ${VOIP_TEST_DNS_DEAD:-0} == 1 ]]; then
    # DNS không trả lời: máy 192.168.230.53 nhận truy vấn rồi im lặng, mỗi lần tra tên chờ hết 5 giây.
    dnsdrop="$prefix-dnsdrop-$$"
    docker create --name "$dnsdrop" --network "$network" --ip 192.168.230.53 --entrypoint python3 "$image" -c '
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.bind(("0.0.0.0", 53))
while True:
    s.recv(4096)
' >/dev/null
    docker start "$dnsdrop" >/dev/null
    server_dns=(--dns 192.168.230.53)
fi
container=$(docker create --name "$prefix-server-$$" --network "$network" --ip 192.168.230.10 \
    -e SUPERVISOR_URL=http://172.30.33.10:8102 -e SUPERVISOR_TOKEN=test_supervisor_token \
    "${server_dns[@]}" "${server_mounts[@]}" "$image")
docker network connect --ip 172.30.32.1 "$hassio" "$container"
docker start "$container" >/dev/null

asterisk_rx() { docker exec "$container" asterisk -C /run/voip-server/asterisk.conf -rx "$1"; }

# Chế độ DNS: đặt IP cho tên miền trong /etc/hosts của tổng đài (rỗng = không phân giải được).
dns_set_hosts() {
    if [[ -n $1 ]]; then
        { cat "$test_dir/hosts.base"; echo "$1 $dns_name"; } > "$test_dir/hosts.new"
    else
        cp "$test_dir/hosts.base" "$test_dir/hosts.new"
    fi
    docker exec -i "$container" sh -c 'cat > /etc/hosts' < "$test_dir/hosts.new"
}
# IP trong SDP của INVITE gần nhất mà máy 102 giả nhận được.
dns_last_ip() {
    docker logs "$client" 2>&1 | grep '^DNS_INVITE' | tail -1 | sed -n 's/^DNS_INVITE c=\([^ ]*\).*/\1/p' || true
}
# Gọi thử tới 102 từ tổng đài (INVITE mới, SDP mới); máy 102 giả trả 486.
dns_probe() {
    asterisk_rx "channel originate PJSIP/102 application Wait 1" >/dev/null 2>&1 || true
    sleep 3
}
dns_wait_sdp() {
    local limit=$1 ip=$2 start=$SECONDS
    while (( SECONDS - start < limit )); do
        dns_probe
        if [[ $(dns_last_ip) == "$ip" ]]; then return 0; fi
        sleep 2
    done
    return 1
}
dns_fail() {
    echo "FAIL: $*" >&2
    docker logs "$client" 2>&1 | tail -n 20 >&2
    docker logs "$container" 2>&1 | tail -n 60 >&2
    exit 1
}
# CPU của tổng đài: luồng dnsmgr quay liên tục làm CPU tăng từ ~0,5% lên ~9% (đo thật, bản 0.3.3).
# Lấy mẫu ba lần, lấy giá trị lớn nhất, ngưỡng 5%.
dns_cpu_check() {
    local worst=0 value
    for attempt in 1 2 3; do
        value=$(docker stats --no-stream --format '{{.CPUPerc}}' "$container" | tr -d '%')
        worst=$(awk -v a="$worst" -v b="$value" 'BEGIN { print (b + 0 > a + 0) ? b : a }')
        sleep 3
    done
    echo "Thông tin: CPU tổng đài tối đa $worst%"
    if awk -v w="$worst" 'BEGIN { exit !(w + 0 >= 5) }'; then
        dns_fail "CPU tổng đài $worst% (luồng dnsmgr có thể quay liên tục)"
    fi
}
dns_check() {
    local ip_a=$dns_ip_a ip_b=$dns_ip_b
    client=$(docker create --name "$prefix-client-$$" --network "$network" --ip "$dns_client_ip" --entrypoint python3 \
        -v "$tests_dir:/tests:ro" -e VOIP_TEST_DNS_SECONDS=180 "$image" /tests/sip_dns.py 192.168.230.10 "$dns_client_ip")
    docker start "$client" >/dev/null
    for attempt in {1..30}; do
        if docker logs "$client" 2>&1 | grep -F 'DNS_REGISTERED' >/dev/null; then break; fi
        sleep 1
    done
    docker logs "$client" 2>&1 | grep -F 'DNS_REGISTERED' >/dev/null || dns_fail "Máy 102 không đăng ký được qua TLS 5061"
    echo "PASS: đăng ký TLS 5061 thành công (SRTP bắt buộc)"

    # Pha 1: tên miền chưa phân giải lúc khởi động (HAOS khởi động trước khi có Internet).
    # Thời gian chờ đủ cho một nhịp (60 giây khi DNS chết) cộng dư.
    local wait=$((dns_nudge * 2 + 30))
    dns_probe
    echo "Thông tin: SDP lúc khởi động = $(dns_last_ip)"
    dns_set_hosts "$ip_a"
    dns_wait_sdp "$wait" "$ip_a" || dns_fail "Sau khi tên miền có IP, SDP không quảng bá $ip_a (nhịp làm mới không chạy)"
    echo "PASS: tên miền có IP sau khởi động, SDP của cuộc gọi mới quảng bá $ip_a"

    # Pha 2: IP WAN đổi khi tổng đài đang chạy, không khởi động lại. Đăng ký không được đăng ký lại.
    dns_set_hosts "$ip_b"
    dns_wait_sdp "$wait" "$ip_b" || dns_fail "Đổi IP mà SDP của cuộc gọi mới vẫn không phải $ip_b"
    registrations=$(docker logs "$client" 2>&1 | grep -c '^DNS_REGISTERED' || true)
    if [[ $registrations != 1 ]]; then dns_fail "Đổi IP làm máy 102 đăng ký lại ($registrations lần)"; fi
    echo "PASS: đổi IP khi đang chạy, SDP đổi sang $ip_b, đăng ký giữ nguyên"

    # Pha 3: DNS lỗi tạm thời (tên miền không còn phân giải), phải giữ địa chỉ tốt gần nhất.
    dns_set_hosts ""
    sleep $((dns_nudge * 2 + 20))
    dns_probe
    if [[ $(dns_last_ip) != "$ip_b" ]]; then dns_fail "DNS lỗi làm mất địa chỉ $ip_b, SDP là $(dns_last_ip)"; fi
    echo "PASS: DNS lỗi tạm thời, SDP vẫn giữ $ip_b"

    if docker logs "$container" 2>&1 | grep -E 'Could not create dnsmgr|Traceback' >/dev/null; then
        dns_fail "Log có lỗi dnsmgr hoặc Python"
    fi
    # Luồng dnsmgr không được va nhịp add-on: "already in progress" hoặc bất kỳ "Negative time interval" đều là lỗi.
    if docker logs "$container" 2>&1 | grep -F 'already in progress' >/dev/null; then
        dns_fail "Nhịp làm mới va với lần nạp nền (already in progress)"
    fi
    negatives=$(docker logs "$container" 2>&1 | grep -c 'Negative time interval' || true)
    echo "Thông tin: số cảnh báo 'Negative time interval' = $negatives"
    echo "Thông tin: số lần tra tên lỗi (getaddrinfo) = $(docker logs "$container" 2>&1 | grep -c 'getaddrinfo' || true)"
    if (( negatives > 0 )); then dns_fail "Có cảnh báo 'Negative time interval' ($negatives lần): luồng dnsmgr có thể quay liên tục"; fi
    dns_cpu_check
    for source in "$container" "$client"; do
        if docker logs "$source" 2>&1 | grep -E "$secret|test_only_password|test_supervisor_token|Traceback" >/dev/null; then
            echo "Log chứa mã bí mật hoặc lỗi Python" >&2
            exit 1
        fi
    done
}
for attempt in {1..30}; do
    if asterisk_rx "pjsip show endpoints" 2>/dev/null | grep -F 'Objects found: 3' >/dev/null \
        && docker logs "$container" 2>&1 | grep -F 'web quản trị đang nghe' >/dev/null; then
        asterisk_rx "module show like res_srtp.so" | grep -E 'res_srtp\.so[[:space:]].*Running' >/dev/null
        for module in res_format_attr_opus codec_opus_open_source func_jitterbuffer; do
            asterisk_rx "module show like $module.so" | grep -E "$module\.so[[:space:]].*Running" >/dev/null
        done
        if docker logs "$container" 2>&1 | grep -E 'load_modules:.*(res_ari|res_aeap|chan_websocket|res_hep|app_confbridge|app_queue|res_parking)' >/dev/null; then
            docker logs "$container"
            exit 1
        fi
        test "$(docker exec "$container" date +%z)" = "+0700"
        docker logs "$container" 2>&1 | grep -E '\[[0-9-]+ [0-9:.]+ \+0700\]' >/dev/null
        dialplan=$(asterisk_rx "dialplan show 101@internal")
        if [[ $link == 0 ]]; then
            ! grep -F 'AGI(' <<<"$dialplan" >/dev/null || { echo "Không liên thông vẫn gọi AGI" >&2; exit 1; }
        else
            grep -F 'AGI(/push.py' <<<"$dialplan" >/dev/null
        fi

        if [[ $link == 1 ]]; then
            for attempt in {1..20}; do
                docker logs "$container" 2>&1 | grep -F "API nội bộ đang nghe" >/dev/null && break
                sleep 1
            done
            # Provisioning, tạo máy lẻ qua API 8200 (đi qua đường lưu của web quản trị).
            docker exec -e VOIP_TEST_SECRET="$secret" "$services" python3 /tests/api_check.py
            if [[ ${VOIP_TEST_PUSH:-0} == 1 ]]; then
                for attempt in {1..20}; do
                    docker logs "$container" 2>&1 | grep -F "đã ghép với danh bạ gia đình" >/dev/null && break
                    sleep 1
                done
                docker logs "$container" 2>&1 | grep -F "đã ghép với danh bạ gia đình" >/dev/null
            fi
        fi

        # Nguồn khác Ingress trong mạng Supervisor bị web quản trị từ chối.
        docker exec "$services" python3 -c '
import urllib.request, urllib.error
try:
    urllib.request.urlopen("http://172.30.32.1:8098/", timeout=5)
except urllib.error.HTTPError as error:
    assert error.code == 403, error.code
else:
    raise SystemExit("Web quản trị chấp nhận nguồn lạ")
'
        if [[ $dns == 1 ]]; then
            dns_check
            echo "PASS: chế độ DNS (TLS 5061, SRTP, làm mới tên miền)"
            exit 0
        fi
        if [[ $outage == 1 ]]; then
            # Ghi vết SIP của pjsip vào log container để đối chiếu thời điểm BYE (408 hay hết RTP).
            asterisk_rx "pjsip set logger on" >/dev/null
        fi
        client=$(docker create --name "$prefix-client-$$" --network "$network" --ip 192.168.230.11 --entrypoint python3 \
            -v "$tests_dir:/tests:ro" "${client_environment[@]}" "$image" "/tests/$client_script" 192.168.230.10 192.168.230.11 ${outage_cases})
        docker network connect --ip 172.30.32.2 "$hassio" "$client"
        if ! docker start -a "$client"; then
            docker logs "$container"
            exit 1
        fi
        if [[ ${VOIP_TEST_PUSH:-0} == 1 ]]; then
            for marker in ROUTE_ENTERED REGISTRATION_SEEN DIAL_START; do
                docker logs "$container" 2>&1 | grep -F "VoIP Timing 102: $marker" >/dev/null
            done
        fi
        if docker logs "$container" 2>&1 | grep -E 'No path to translate|No joint capabilities|Unable to (build|create) .*translat' >/dev/null; then
            docker logs "$container"
            echo "Thương lượng codec hỏng" >&2
            exit 1
        fi
        if docker logs "$container" 2>&1 | grep -E "$secret|test_directory_token|test_only_password|Traceback" >/dev/null; then
            echo "Log chứa mã bí mật hoặc lỗi Python" >&2
            exit 1
        fi
        exit 0
    fi
    sleep 1
done
docker logs "$container"
exit 1
