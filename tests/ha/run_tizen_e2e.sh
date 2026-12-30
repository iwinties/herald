#!/usr/bin/env bash
# End-to-end Home Assistant integration test against the live C# Herald Tizen HTTPS receiver.
set -euo pipefail

repo=$(CDPATH= cd -- "$(dirname "$0")/../.." && pwd)
cd "$repo"

DOCKER=${DOCKER:-sudo docker}
image="ghcr.io/home-assistant/home-assistant:${1:-${HERALD_HA_VERSION:-2026.10.1}}"
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1

tmp=$(mktemp -d "${TMPDIR:-/tmp}/herald-tizen-e2e.XXXXXXXX")
host_pid=""
cleanup() {
    if [[ -n "$host_pid" ]] && kill -0 "$host_pid" 2>/dev/null; then
        if [[ -f "$tmp/ready.json" ]]; then
            python3 - "$tmp/ready.json" <<'PY' 2>/dev/null || true
import json, socket, sys
info = json.loads(open(sys.argv[1]).read())
with socket.create_connection(("127.0.0.1", int(info["control_port"])), timeout=2) as s:
    s.sendall(b"QUIT\n")
PY
        fi
        kill "$host_pid" 2>/dev/null || true
        wait "$host_pid" 2>/dev/null || true
    fi
    rm -rf -- "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

dotnet build -c Release tizen/receiver/host/Herald.Receiver.Host.csproj

host_dll="$repo/tizen/receiver/host/bin/Release/net8.0/Herald.Receiver.Host.dll"
dotnet "$host_dll" --ready "$tmp/ready.json" --data "$tmp/data" >"$tmp/host.log" 2>&1 &
host_pid=$!

for _ in $(seq 1 150); do
    if [[ -s "$tmp/ready.json" ]]; then
        break
    fi
    if ! kill -0 "$host_pid" 2>/dev/null; then
        cat "$tmp/host.log" >&2
        echo "Herald.Receiver.Host exited before becoming ready" >&2
        exit 1
    fi
    sleep 0.1
done

if [[ ! -s "$tmp/ready.json" ]]; then
    cat "$tmp/host.log" >&2
    echo "Timed out waiting for Herald.Receiver.Host ready.json" >&2
    exit 1
fi

chmod 644 "$tmp/ready.json"
echo "E2E IMAGE $image"
$DOCKER run --rm --network host --memory 2g --cpus 2 --entrypoint python \
    -v "$repo:/fixture:ro" \
    -v "$tmp/ready.json:/run/herald-tizen-ready.json:ro" \
    "$image" /fixture/tests/ha/tizen_receiver_e2e.py /run/herald-tizen-ready.json
