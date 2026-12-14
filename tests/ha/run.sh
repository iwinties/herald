#!/bin/sh
set -eu
repo=$(CDPATH= cd -- "$(dirname "$0")/../.." && pwd)
cd "$repo"
DOCKER=${DOCKER:-sudo docker}
image="ghcr.io/home-assistant/home-assistant:${HERALD_HA_VERSION:-2026.10.1}"
python3 tools/make_chime.py --check
for name in config_flow actions camera_actions shared_replies events speakers update_adb recipes; do
    echo "MODULE $name"
    $DOCKER run --rm --network none --entrypoint python -v "$repo:/fixture:ro" "$image" "/fixture/tests/ha/$name.py"
done
# The public app export omits the private website. Test actual Studio output in the full checkout.
if [ -d pro-worker ]; then
    echo "MODULE studio_yaml"
    node pro-worker/test/yaml-examples.mjs | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_yaml.py
    echo "MODULE studio_recipes"
    node pro-worker/test/recipes.mjs --samples | $DOCKER run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" "$image" /fixture/tests/ha/studio_recipes.py
fi
