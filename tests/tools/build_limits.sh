#!/usr/bin/env bash
# tools/build.sh must not ask for more CPUs than Docker's machine has: Docker refuses to start then.
# docker is a double that stops the build at its run command.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/src/tools" "$tmp/src/app"
cp "$root/tools/build.sh" "$tmp/src/tools/"
cp "$root/app/AndroidManifest.xml" "$tmp/src/app/"
cat > "$tmp/docker" <<'STUB'
#!/usr/bin/env bash
case "$1 $*" in
    info*NCPU*) echo "$FIXTURE_CPUS" ;;
    info*) echo "$FIXTURE_SECURITY" ;;
    run*) echo "$*" > "$FIXTURE_RUN"; exit 9 ;;
esac
STUB
chmod +x "$tmp/docker"
export FIXTURE_RUN="$tmp/run"
limits() {
    rm -f "$FIXTURE_RUN"
    FIXTURE_CPUS=$1 FIXTURE_SECURITY=$2 HERALD_KEYS="$tmp/keys" DOCKER="$tmp/docker" sh "$tmp/src/tools/build.sh" > /dev/null 2>&1 || true
    sed -n 's/^run -i --rm \(.*\)--network none.*/\1/p' "$FIXTURE_RUN"
}
expect() { [[ $1 == "$2" ]] || { echo "expected '$2', got '$1'" >&2; exit 1; }; }
unset HERALD_BUILD_LIMITS
expect "$(limits 2 '[]')" '--memory 6g --cpus 2 '
expect "$(limits 4 '[]')" '--memory 6g --cpus 4 '
expect "$(limits 6 '[]')" '--memory 6g --cpus 6 '
expect "$(limits 32 '[]')" '--memory 6g --cpus 6 '
expect "$(limits '' '[]')" '--memory 6g --cpus 6 '
expect "$(limits 4 '[name=rootless]')" ''
expect "$(HERALD_BUILD_LIMITS='--cpus 1' limits 4 '[]')" '--cpus 1 '
expect "$(HERALD_BUILD_LIMITS='' limits 4 '[]')" ''
echo 'PASS build.sh limits fit the machine'
