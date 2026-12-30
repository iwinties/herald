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
modules="message_my_tv config_flow actions free_limits camera_actions shared_replies doorbell_phones move_camera events license_sync quick_control_tiles quick_control_kinds tile_kinds_fixture herald_tile_actions tile_editor_flow tile_media tile_graphs quick_controls_action remote_key_actions remote_key_labels remote_key_flow viewing panels panel_flow tours tour_flow speakers update_adb adb_closed adb_wireless adb_remote adb_remote_actions tizen_edition webos_edition lg_power_on lg_wake tv_power device_link first_set_looks pages recipes guide_actions porch usage"
logs=$(mktemp -d)
# The image compiles only Home Assistant's own code, so every fresh container compiled the libraries
# again. The modules of one run share that bytecode; /fixture stays private to each container.
pyc=$($DOCKER volume create)
trap 'rm -rf -- "$logs"; $DOCKER volume rm -f "$pyc" >/dev/null 2>&1 || :' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
# The public app export omits the private website. Test actual Studio output in the full checkout.
if [ -d pro-worker ]; then
    # Into files: a pipe would hide a generator that fails.
    node pro-worker/test/yaml-examples.mjs >"$logs/studio_yaml.in"
    node pro-worker/test/recipes.mjs --templates >"$logs/studio_templates.in"
    node pro-worker/test/recipes.mjs --samples >"$logs/studio_recipes.in"
    modules="studio_templates studio_recipes studio_yaml $modules"
fi
export DOCKER repo image logs pyc
# studio_templates is recipes.py with the templates the Studio really writes on its standard input.
# shellcheck disable=SC2016,SC2089  # the inner script expands its own variables, and sh -c reads the quotes
module='
    script=$1; [ "$1" != studio_templates ] || script=recipes
    input=/dev/null; [ ! -e "$logs/$1.in" ] || input=$logs/$1.in
    $DOCKER run --rm -i --network none --entrypoint python \
        -e PYTHONPYCACHEPREFIX=/pyc -v "$pyc:/pyc" --tmpfs /pyc/fixture \
        -v "$repo:/fixture:ro" "$image" "/fixture/tests/ha/$script.py" <"$input"'
# HERALD_HA_JOBS modules run at a time (default 1). CI sets 4; keep 1 on a machine you share.
jobs=${HERALD_HA_JOBS:-1}
case $jobs in ''|*[!0-9]*|0) echo "HERALD_HA_JOBS must be a positive whole number" >&2; exit 2 ;; esac
if [ "$jobs" -eq 1 ]; then
    for name in $modules; do
        echo "MODULE $name"
        sh -c "$module" _ "$name"
    done
else
    # Each module still gets its own container. Output is kept per module and printed in the
    # usual order afterwards, and every module runs even when one fails.
    # shellcheck disable=SC2090
    export module
    # shellcheck disable=SC2016,SC2086  # the inner script expands its own variables; $modules must split
    printf '%s\n' $modules | xargs -P "$jobs" -I '{}' sh -c '
        sh -c "$module" _ "$1" >"$logs/$1.log" 2>&1 || echo "$?" >"$logs/$1.failed"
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
