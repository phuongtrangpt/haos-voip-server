#!/usr/bin/env bash
# Kiểm thử đầu-cuối SIP/RTP với Asterisk thật. Đặt VOIP_TEST_PUSH=1 để thử luồng đánh thức.
set -euo pipefail
# Git Bash trên Windows: không tự đổi đường dẫn trong container, chỉ đổi đường dẫn máy chủ.
export MSYS_NO_PATHCONV=1
# Không Push thì chạy hai lượt: bật liên thông nhưng danh bạ hỏng, rồi không liên thông.
if [[ ${VOIP_TEST_PUSH:-0} != 1 && -z ${VOIP_TEST_LINK:-} && ${VOIP_TEST_RTP:-0} != 1 && ${VOIP_TEST_OUTAGE:-0} != 1 ]]; then
    VOIP_TEST_LINK=1 bash "$0"
    VOIP_TEST_LINK=0 bash "$0"
    exit 0
fi
link=${VOIP_TEST_LINK:-1}
# VOIP_TEST_STALE=1: kiểm thử cuộc gọi treo (tests/sip_stale.py), dùng tiền tố tên stale-.
stale=${VOIP_TEST_STALE:-0}
# VOIP_TEST_RTP=1: thời gian chờ RTP 20 giây, chỉ tính luồng tiếng (tests/sip_rtp_timeout.py). Chạy một lượt, không push.
rtp=${VOIP_TEST_RTP:-0}
# VOIP_TEST_OUTAGE=1: A đứt giữa cuộc gọi, B gửi tin trong hội thoại, A đổi địa chỉ (tests/sip_outage.py). Một lượt.
outage=${VOIP_TEST_OUTAGE:-0}
# Chọn ca chạy (msg info 481 reinvite), để trống thì chạy hết. Chỉ đọc khi VOIP_TEST_OUTAGE=1.
outage_cases=
if [[ $outage == 1 ]]; then outage_cases=${VOIP_TEST_OUTAGE_CASES:-}; fi
if [[ $((stale + rtp + outage)) -gt 1 ]]; then
    echo "VOIP_TEST_STALE, VOIP_TEST_RTP và VOIP_TEST_OUTAGE không dùng cùng lúc" >&2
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
fi
host_path() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
image=${VOIP_IMAGE:-voip-server-test}
secret=test_internal_secret_0123456789abcdef
test_dir=$(mktemp -d)
container=
services=
client=
network=
hassio=
cleanup() {
    for item in $client $services $container; do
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
cat > "$test_dir/options.json" <<JSON
{"lan_ip":"192.168.230.10","lan_subnet":"192.168.230.0/24","internal_secret":"$configured_secret","directory_url":"$directory","extensions":[{"number":"101","password":"test_only_password_101"},{"number":"102","password":"test_only_password_102"},{"number":"103","password":"test_only_password_103"}]}
JSON
tests_dir=$(host_path "$PWD/tests")
server_mounts=(-v "$(host_path "$test_dir"):/data")
client_environment=(-e "VOIP_TEST_LINK=$link" -e "VOIP_HOLD_SECONDS=${VOIP_HOLD_SECONDS:-}")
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
container=$(docker create --name "$prefix-server-$$" --network "$network" --ip 192.168.230.10 \
    -e SUPERVISOR_URL=http://172.30.33.10:8102 -e SUPERVISOR_TOKEN=test_supervisor_token \
    "${server_mounts[@]}" "$image")
docker network connect --ip 172.30.32.1 "$hassio" "$container"
docker start "$container" >/dev/null

asterisk_rx() { docker exec "$container" asterisk -C /run/voip-server/asterisk.conf -rx "$1"; }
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
