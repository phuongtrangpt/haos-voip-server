#!/usr/bin/env bash
set -euo pipefail
test_dir=$(mktemp -d)
container=
cleanup() {
    if [[ -n "$container" ]]; then
        docker rm -f "$container" >/dev/null
    fi
    rm -rf "$test_dir"
}
trap cleanup EXIT
cat > "$test_dir/options.json" <<'JSON'
{"lan_ip":"192.168.230.10","lan_subnet":"192.168.230.0/24","extensions":[{"number":"101","password":"test_only_password_101"},{"number":"102","password":"test_only_password_102"},{"number":"103","password":"test_only_password_103"}]}
JSON
server_mounts=(-v "$test_dir:/data")
client_environment=()
if [[ ${VOIP_TEST_DESKTOP:-0} == 1 ]]; then
    python3 - "$test_dir/options.json" <<'PYTHON'
import json
from pathlib import Path
import sys

path = Path(sys.argv[1])
options = json.loads(path.read_text())
options["extensions"][1]["windows"] = True
path.write_text(json.dumps(options))
PYTHON
    client_environment+=(-e VOIP_TEST_DESKTOP=1)
fi
if [[ ${VOIP_TEST_PUSH:-0} == 1 ]]; then
    python3 - "$test_dir/options.json" <<'PYTHON'
import json
from pathlib import Path
import sys

path = Path(sys.argv[1])
options = json.loads(path.read_text())
options.update(push_extension="102", push_device_token="test_lookup_token_102_abcdefgh")
path.write_text(json.dumps(options))
PYTHON
    cp "$PWD/tests/fake_push.py" "$test_dir/push.py"
    chmod 755 "$test_dir/push.py"
    server_mounts+=(-v "$test_dir/push.py:/push.py:ro")
    client_environment+=(-e VOIP_TEST_PUSH_FILE=/call-data/wake -v "$test_dir:/call-data:ro")
fi
network=$(docker network create --subnet 192.168.230.0/24 "voip-test-$$")
trap 'cleanup; docker network rm "$network" >/dev/null' EXIT
container=$(docker run -d --network "$network" --ip 192.168.230.10 "${server_mounts[@]}" voip-server-test)
for attempt in {1..30}; do
    if docker exec "$container" asterisk -C /run/voip-server/asterisk.conf -rx "pjsip show endpoints" | grep -F "Objects found: $((3 + ${VOIP_TEST_DESKTOP:-0}))" >/dev/null; then
        docker exec "$container" asterisk -C /run/voip-server/asterisk.conf -rx "module show like res_srtp.so" \
            | grep -E 'res_srtp\.so[[:space:]].*Running' >/dev/null
        if docker logs "$container" 2>&1 | grep -E 'load_modules:.*(res_ari|res_aeap|chan_websocket|res_hep|app_confbridge|app_queue|res_parking)' >/dev/null; then
            docker logs "$container"
            exit 1
        fi
        test "$(docker exec "$container" date +%z)" = "+0700"
        docker logs "$container" 2>&1 | grep -E '\[[0-9-]+ [0-9:.]+ \+0700\]' >/dev/null
        docker run --rm --entrypoint python3 --network "$network" --ip 192.168.230.11 \
        -v "$PWD/tests:/tests:ro" "${client_environment[@]}" voip-server-test /tests/sip_lan.py 192.168.230.10 192.168.230.11
        if [[ ${VOIP_TEST_PUSH:-0} == 1 ]]; then
            for marker in ROUTE_ENTERED REGISTRATION_SEEN DIAL_START; do
                docker logs "$container" 2>&1 | grep -F "VoIP Timing 102: $marker" >/dev/null
            done
        fi
        exit 0
    fi
    sleep 1
done
docker logs "$container"
exit 1
