#!/usr/bin/env bash
# The step of .github/workflows/installers.yml that finds the published installer images, run
# offline with a curl double. A published version must never be built again, and an unclear
# answer of the registry must stop the run.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
python3 - "$root/.github/workflows/installers.yml" "$tmp/step.sh" <<'PY'
import re, sys, textwrap

steps = re.split(r"^      - ", open(sys.argv[1], encoding="utf-8").read(), flags=re.M)[1:]
find = next(i for i, s in enumerate(steps) if "\n        id: published\n" in s)
script = steps[find].split("        run: |\n", 1)[1]
open(sys.argv[2], "w", encoding="utf-8").write(textwrap.dedent(script))
# Every step that pushes an image waits for the answer about that image.
pushes = [(i, s) for i, s in enumerate(steps) if "push: true" in s]
targets = {"amd64": "-amd64:latest", "aarch64": "-aarch64:latest", "standalone": ".image }}:latest"}
assert len(pushes) == len(targets), "unexpected number of image builds"
for (i, step), (target, tag) in zip(pushes, targets.items()):
    assert i > find, f"{target} is built before the check"
    assert f"\n        if: steps.published.outputs.{target} == 'false'\n" in step, f"{target} is not conditional"
    assert tag in step.replace("outputs.image }}-", "-"), f"{target} pushes another image"
PY
mkdir "$tmp/bin"
cat > "$tmp/bin/curl" <<'STUB'
#!/usr/bin/env bash
url=${*: -1}
case $url in
    "https://ghcr.io/token?service=ghcr.io&scope=repository:iwinties/herald-tizen-installer"*":pull")
        echo '{"token":"fixture-token"}' ;;
    https://ghcr.io/v2/iwinties/herald-tizen-installer*/manifests/0.1.4)
        [[ " $* " == *" Authorization: Bearer fixture-token "* && " $* " == *" --head "* ]] || exit 2
        name=${url#*herald-tizen-installer}
        name=${name%/manifests/*}
        jq -jr --arg name "${name#-}" '.[$name] // .default' <<< "$FIXTURE_REGISTRY" ;;
    *) echo "unexpected request: $url" >&2; exit 2 ;;
esac
STUB
chmod +x "$tmp/bin/curl"
export PATH="$tmp/bin:$PATH" IMAGE=ghcr.io/iwinties/herald-tizen-installer VERSION=0.1.4 GITHUB_OUTPUT="$tmp/output"
# GitHub runs a step without a shell setting as bash -e.
check() { : > "$GITHUB_OUTPUT"; FIXTURE_REGISTRY=$1 bash -e "$tmp/step.sh" > "$tmp/log" 2>&1; }
expect() { [[ $(paste -sd ' ' "$GITHUB_OUTPUT") == "$1" ]] || { cat "$GITHUB_OUTPUT" "$tmp/log" >&2; exit 1; }; }
check '{"default":200}'
expect 'amd64=true aarch64=true standalone=true'
check '{"default":404}'
expect 'amd64=false aarch64=false standalone=false'
# After an interrupted run, only the missing images are built.
check '{"default":200,"aarch64":404,"":404}'
expect 'amd64=true aarch64=false standalone=false'
for status in 401 403 429 500 000; do
    if check "{\"default\":404,\"aarch64\":\"$status\"}"; then echo "HTTP $status was accepted" >&2; exit 1; fi
    grep -q "::error::Cannot tell whether iwinties/herald-tizen-installer-aarch64:0.1.4 is published (HTTP $status)" "$tmp/log"
done
if grep -q fixture-token "$tmp/log" "$GITHUB_OUTPUT"; then echo "the registry token was printed" >&2; exit 1; fi
echo "PASS published installer images are skipped, missing ones are built and unclear answers stop the run"
