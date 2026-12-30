#!/bin/sh
set -eu
repo=$(cd "$(dirname "$0")/.." && pwd)
image=$(sed -n 's/^image=//p' "$repo/tools/build.sh")
[ -n "$image" ] || { echo "no build image in $repo/tools/build.sh" >&2; exit 1; }
case ${1:-} in
  start)
    if ss -ltn | grep -q '127\.0\.0\.1:5038 '; then
      echo "port 5038 in use" >&2
      exit 1
    fi
    (umask 077; mkdir -p "$HOME/.config/herald-adb")
    # Docker would create a missing bind source as root.
    mkdir -p "$repo/out"
    # The daemon can create the container before the client prints its ID.
    # A unique label permits recovery without reading a root-owned cidfile.
    tmp=$(mktemp -d "${TMPDIR:-/tmp}/herald-adb.XXXXXXXXXXXX")
    attempt=${tmp##*/}
    created_id() {
      id=$(cat "$tmp/started" 2>/dev/null || true)
      if [ -z "$id" ]; then
        tagged=$(sudo docker container inspect --format \
          '{{.Id}} {{index .Config.Labels "co.tbrkr.herald.adb.start"}}' herald-adb 2>/dev/null) || return 1
        [ "${tagged#* }" = "$attempt" ] || return 1
        id=${tagged%% *}
      fi
      case "$id" in *[!0-9a-f]*) return 1 ;; esac
      [ "${#id}" -eq 64 ] || return 1
      printf '%s\n' "$id"
    }
    ready=false
    # shellcheck disable=SC2329  # invoked by the EXIT trap
    cleanup() {
      rc=$?
      trap - EXIT HUP INT TERM
      if [ "$ready" = false ] && cid=$(created_id); then
        sudo docker rm -f "$cid" >/dev/null || echo "failed to remove new ADB container $cid" >&2
      fi
      rm -rf -- "$tmp"
      exit "$rc"
    }
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    # Redirection deliberately captures Docker stdout as the caller.
    # shellcheck disable=SC2024
    sudo docker run -d --rm --memory 512m --cpus 1 --label "co.tbrkr.herald.adb.start=$attempt" \
      --name herald-adb --network host --user "$(id -u):$(id -g)" \
      -e HOME=/adbhome -e ADB_MDNS_AUTO_CONNECT=0 -v "$HOME/.config/herald-adb:/adbhome/.android" \
      -v "$repo/out:/apk:ro" "$image" adb -P 5038 nodaemon server > "$tmp/started"
    cid=$(created_id) || { echo "no ADB container ID" >&2; exit 1; }
    for _ in $(seq 1 20); do
      if sudo docker exec "$cid" adb -P 5038 devices >/dev/null 2>&1; then
        printf '%s\n' "$cid"
        ready=true
        exit 0
      fi
      sleep 1
    done
    echo "adb server did not start" >&2
    exit 1
    ;;
  stop) exec sudo docker rm -f herald-adb ;;
  *) exec sudo docker exec -i herald-adb adb -P 5038 "$@" ;;
esac
