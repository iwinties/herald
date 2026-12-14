#!/usr/bin/env bash
# tools/adb.sh start must create out/ itself: Docker creates a missing bind source as root.
# sudo, docker and ss are doubles; nothing is started.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/home" "$tmp/src/tools"
cp "$root/tools/adb.sh" "$tmp/src/tools/"
echo 'image=herald-build:fixture' > "$tmp/src/tools/build.sh"
printf '#!/bin/sh\nexec "$@"\n' > "$tmp/bin/sudo"
printf '#!/bin/sh\nexit 0\n' > "$tmp/bin/ss"
cat > "$tmp/bin/docker" <<'STUB'
#!/usr/bin/env bash
set -eu
[[ $1 == run ]] || exit 0
while (($#)); do
    if [[ $1 == -v ]]; then
        source=${2%%:*}
        [[ -d $source ]] || { echo "bind source missing before docker run: ${source##*/}" >&2; exit 1; }
        echo "${source##*/}" >> "$FIXTURE_MOUNTS"
        shift
    fi
    shift
done
STUB
chmod +x "$tmp/bin/"*
export FIXTURE_MOUNTS="$tmp/mounts"

# A fresh checkout has no out/; a second start keeps what a build left there.
HOME="$tmp/home" PATH="$tmp/bin:$PATH" sh "$tmp/src/tools/adb.sh" start
[[ -d $tmp/src/out && -O $tmp/src/out ]]
echo apk > "$tmp/src/out/herald.apk"
HOME="$tmp/home" PATH="$tmp/bin:$PATH" sh "$tmp/src/tools/adb.sh" start
[[ $(cat "$tmp/src/out/herald.apk") == apk ]]
[[ $(grep -c '^out$' "$tmp/mounts") -eq 2 ]]
echo 'PASS adb.sh start owns out/'
