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
printf '#!/bin/sh\nexit 0\n' > "$tmp/bin/sleep"
cat > "$tmp/bin/docker" <<'STUB'
#!/usr/bin/env bash
set -eu
echo "$*" >> "$CALLS"
case "$1" in
    container)
        [[ $2 == inspect && $* == *'co.tbrkr.herald.adb.start'* && $* == *' herald-adb' ]] || exit 1
        if [[ $MODE == conflict ]]; then
            echo "$ID herald-adb.unrelated"
        else
            echo "$ID $(cat "$CALLS.label")"
        fi
        exit 0 ;;
    rm) [[ "$*" == "rm -f $ID" ]]; exit ;;
    exec)
        [[ $2 == "$ID" && "$*" == *'adb -P 5038 devices' ]] || exit 1
        case "${MODE:-ok}" in
            timeout) exit 1 ;;
            interrupt-ready) kill -TERM "$PPID"; exit 1 ;;
        esac
        exit 0 ;;
    run) [[ "$*" == *'--memory 512m --cpus 1 '* ]] || exit 1 ;;
    *) exit 1 ;;
esac
while (($#)); do
    if [[ $1 == --label ]]; then
        [[ $2 == co.tbrkr.herald.adb.start=herald-adb.* ]] || exit 1
        echo "${2#*=}" > "$CALLS.label"
        shift
    fi
    if [[ $1 == -v ]]; then
        source=${2%%:*}
        [[ -d $source ]] || { echo "bind source missing before docker run: ${source##*/}" >&2; exit 1; }
        echo "${source##*/}" >> "$FIXTURE_MOUNTS"
        shift
    fi
    shift
done
case "${MODE:-ok}" in
    conflict) exit 125 ;;
    invalid) echo herald-adb; exit 1 ;;
    no-stdout) exit 0 ;;
esac
if [[ ${MODE:-ok} == interrupt-create ]]; then kill -TERM "$PPID"; exit 1; fi
echo "$ID"
STUB
chmod +x "$tmp/bin/"*
export FIXTURE_MOUNTS="$tmp/mounts" CALLS="$tmp/calls" TMPDIR="$tmp"
export ID
ID=$(printf '%064d' 1)

# A fresh checkout has no out/; a second start keeps what a build left there.
HOME="$tmp/home" PATH="$tmp/bin:$PATH" sh "$tmp/src/tools/adb.sh" start
[[ -d $tmp/src/out && -O $tmp/src/out ]]
echo apk > "$tmp/src/out/herald.apk"
HOME="$tmp/home" PATH="$tmp/bin:$PATH" sh "$tmp/src/tools/adb.sh" start
[[ $(cat "$tmp/src/out/herald.apk") == apk ]]
[[ $(grep -c '^out$' "$tmp/mounts") -eq 2 ]]
! grep -q '^rm ' "$CALLS" || exit 1
for mode in timeout interrupt-create interrupt-ready conflict invalid no-stdout; do
    : > "$CALLS"
    status=0
    MODE=$mode HOME="$tmp/home" PATH="$tmp/bin:$PATH" sh "$tmp/src/tools/adb.sh" start > "$tmp/log" 2>&1 || status=$?
    case $mode in
        timeout)
            [[ $status == 1 && $(grep -c '^exec ' "$CALLS") == 20 ]] ;;
        interrupt-*)
            [[ $status == 143 ]] ;;
        conflict|invalid)
            [[ $status != 0 ]] && ! grep -qE '^(rm|exec) ' "$CALLS" || exit 1 ;;
        no-stdout)
            grep -q "^container inspect " "$CALLS" || exit 1
            [[ $status == 0 && $(cat "$tmp/log") == "$ID" ]] && ! grep -q '^rm ' "$CALLS" || exit 1 ;;
    esac
    case $mode in
        timeout|interrupt-*)
            [[ $(grep '^rm ' "$CALLS") == "rm -f $ID" ]] ;;
    esac
    ! compgen -G "$tmp/herald-adb.*" > /dev/null || exit 1
done
echo 'PASS adb.sh starts within limits, owns out/ and cleans up failed starts by ID'
