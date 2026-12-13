#!/bin/sh
set -eu
repo=$(CDPATH= cd -- "$(dirname "$0")/../.." && pwd)
cd "$repo"
python3 tools/make_chime.py --check
for name in config_flow actions camera_actions events speakers update_adb recipes; do
    echo "MODULE $name"
    sudo docker run --rm --network none --entrypoint python -v "$repo:/fixture:ro" ghcr.io/home-assistant/home-assistant:2026.10.1 "/fixture/tests/ha/$name.py"
done
# The public app export omits the private website. Test actual Studio output in the full checkout.
if [ -d pro-worker ]; then
    echo "MODULE studio_yaml"
    node pro-worker/test/yaml-examples.mjs | sudo docker run --rm -i --network none --entrypoint python -v "$repo:/fixture:ro" ghcr.io/home-assistant/home-assistant:2026.10.1 /fixture/tests/ha/studio_yaml.py
fi
