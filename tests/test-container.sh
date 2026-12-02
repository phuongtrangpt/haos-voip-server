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
{"lan_ip":"192.168.230.10","lan_subnet":"192.168.230.0/24","extensions":[{"number":"101","password":"test_only_password_101"},{"number":"102","password":"test_only_password_102"}]}
JSON
network=$(docker network create --subnet 192.168.230.0/24 "voip-test-$$")
trap 'cleanup; docker network rm "$network" >/dev/null' EXIT
container=$(docker run -d --network "$network" --ip 192.168.230.10 -v "$test_dir:/data" voip-server-test)
for attempt in {1..30}; do
    if docker exec "$container" asterisk -C /run/voip-server/asterisk.conf -rx "pjsip show endpoints" | grep -q 'Objects found: 2'; then
        docker run --rm --entrypoint python3 --network "$network" --ip 192.168.230.11 \
            -v "$PWD/tests:/tests:ro" voip-server-test /tests/sip_lan.py 192.168.230.10 192.168.230.11
        exit
    fi
    sleep 1
done
docker logs "$container"
exit 1
