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
for name in message_my_tv config_flow actions camera_actions shared_replies events license_sync quick_control_tiles quick_controls_action viewing panels panel_flow tours tour_flow speakers update_adb adb_remote tizen_edition webos_edition lg_power_on lg_wake first_set_looks recipes guide_actions porch usage; do
    echo "MODULE $name"
    $DOCKER run --rm --network none --entrypoint python -v "$repo:/fixture:ro" "$image" "/fixture/tests/ha/$name.py"
done
# The public app export omits the private website. Test actual Studio output in the full checkout.
if [ -d pro-worker ]; then
    echo "MODULE studio_yaml"
    node pro-worker/test/yaml-examples.mjs | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_yaml.py
    echo "MODULE studio_templates"
    node pro-worker/test/recipes.mjs --templates | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/recipes.py
    echo "MODULE studio_recipes"
    node pro-worker/test/recipes.mjs --samples | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_recipes.py
fi
