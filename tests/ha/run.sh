#!/bin/sh
set -eu
repo=$(CDPATH= cd -- "$(dirname "$0")/../.." && pwd)
cd "$repo"
DOCKER=${DOCKER:-sudo docker}
# usage: tests/ha/run.sh [home-assistant-version]  (default $HERALD_HA_VERSION, then 2026.10.1)
image="ghcr.io/home-assistant/home-assistant:${1:-${HERALD_HA_VERSION:-2026.10.1}}"
echo "IMAGE $image"
python3 tools/make_chime.py --check
python3 tests/locales.py
modules="message_my_tv config_flow actions camera_actions shared_replies events license_sync quick_control_tiles quick_controls_action viewing panels panel_flow tours tour_flow speakers update_adb adb_remote tizen_edition webos_edition lg_power_on lg_wake tv_power device_link first_set_looks pages recipes guide_actions porch usage"
# HERALD_HA_JOBS modules run at a time (default 1). CI sets 4; keep 1 on a machine you share.
jobs=${HERALD_HA_JOBS:-1}
case $jobs in ''|*[!0-9]*|0) echo "HERALD_HA_JOBS must be a positive whole number" >&2; exit 2 ;; esac
if [ "$jobs" -eq 1 ]; then
    for name in $modules; do
        echo "MODULE $name"
        $DOCKER run --rm --network none --entrypoint python -v "$repo:/fixture:ro" "$image" "/fixture/tests/ha/$name.py"
    done
else
    # Each module still gets its own container. Output is kept per module and printed in the
    # usual order afterwards, and every module runs even when one fails.
    logs=$(mktemp -d)
    trap 'rm -rf -- "$logs"' EXIT
    export DOCKER repo image logs
    # shellcheck disable=SC2016,SC2086  # the inner script expands its own variables; $modules must split
    printf '%s\n' $modules | xargs -P "$jobs" -I '{}' sh -c '
        $DOCKER run --rm --network none --entrypoint python -v "$repo:/fixture:ro" "$image" \
            "/fixture/tests/ha/$1.py" >"$logs/$1.log" 2>&1 || echo "$?" >"$logs/$1.failed"
    ' _ '{}'
    failed=""
    for name in $modules; do
        echo "MODULE $name"
        cat "$logs/$name.log"
        if [ -e "$logs/$name.failed" ]; then
            echo "FAILED $name (exit $(cat "$logs/$name.failed"))"
            failed="$failed $name"
        fi
    done
    if [ -n "$failed" ]; then
        echo "Failed modules:$failed" >&2
        exit 1
    fi
fi
# The public app export omits the private website. Test actual Studio output in the full checkout.
if [ -d pro-worker ]; then
    echo "MODULE studio_yaml"
    node pro-worker/test/yaml-examples.mjs | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_yaml.py
    echo "MODULE studio_templates"
    node pro-worker/test/recipes.mjs --templates | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/recipes.py
    echo "MODULE studio_recipes"
    node pro-worker/test/recipes.mjs --samples | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_recipes.py
fi
