#!/usr/bin/env bash
# tools/emulator.sh checks: all scenes by default; named scenes run with the scenes they need, and the
# evidence says so. sudo and free are doubles, so no container or emulator starts.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
src=$tmp/src
mkdir -p "$tmp/bin" "$src/tools" "$src/out" "$src/app/src/co/tbrkr/herald" "$src/tests"
cp "$root/tools/emulator.sh" "$src/tools/"
mkdir -p "$src/addon" "$src/docs" "$src/tools/node_modules" "$src/tools/.venv" "$src/unrelated"
touch "$src/docs/WITHOUT_HOME_ASSISTANT.md" "$src/tools/Dockerfile" "$src/tools/deps.lock"
touch "$src/addon/marker" "$src/tools/node_modules/large" "$src/tools/.venv/large" "$src/unrelated/large"
cp -r "$root/tests/away" "$root/tests/fixtures" "$src/tests/"
echo 'PUBLIC_KEY_B64 = "AAAA"' > "$src/app/src/co/tbrkr/herald/LicenseToken.java"
cat > "$src/tools/build.sh" <<'STUB'
#!/bin/sh
set -eu
base=$(dirname "$0")/..
for input in app/src/co/tbrkr/herald/LicenseToken.java addon/marker tools/Dockerfile tools/deps.lock \
    tests/fixtures/look_states.csv docs/WITHOUT_HOME_ASSISTANT.md; do
    test -f "$base/$input"
done
for extra in tools/node_modules tools/.venv unrelated out; do
    test ! -e "$base/$extra"
done
echo build >> "$FIXTURE/events"
echo built >> "$FIXTURE/builds"
out=$(dirname "$0")/../out
mkdir -p "$out"
touch "$out/herald-universal.apk" "$out/herald-remote-shortcut.apk"
STUB
chmod +x "$src/tools/build.sh"
touch "$src/out/herald.apk" "$src/out/herald-remote-keys.apk" "$src/out/herald-play-remote-universal.apk"
cat > "$tmp/bin/sudo" <<'STUB'
#!/usr/bin/env bash
shift 2                              # -n docker
line="$*"
case $line in
    run*)
        [[ $line == *'--memory 1g --cpus 1 '* && $line == *'--network none '* ]] || exit 1
        echo ocr >> "$FIXTURE/events" ;;
    create*)
        [[ $line == *'--cpus 4 --memory 6g '* ]] || exit 1
        echo create >> "$FIXTURE/events"; echo fixture ;;
    'network create'*) echo fixture ;;
    cp*) echo "$line" >> "$FIXTURE/copies" ;;
    *' python3 - '*) cat > "$FIXTURE/program"; echo "${line##* - }" > "$FIXTURE/arguments" ;;
    *accel-check) echo 'KVM is usable' ;;
    *' awk '*) echo 1 ;;
    *' test -s '*) exit 1 ;;
esac
STUB
cat > "$tmp/bin/free" <<'STUB'
#!/bin/sh
available=30
case "${PRESSURE:-}" in
    low) available=7 ;;
    recover) [ -e "$FIXTURE/slept" ] || available=7 ;;
    after) [ ! -s "$FIXTURE/builds" ] || available=7 ;;
esac
echo "memory $available" >> "$FIXTURE/events"
echo "Mem: 30 1 1 1 1 $available"
STUB
cat > "$tmp/bin/sleep" <<'STUB'
#!/bin/sh
if [ "$1" = 30 ]; then
    echo wait >> "$FIXTURE/slept"
else
    exec /bin/sleep "$@"
fi
STUB
chmod +x "$tmp/bin/sudo" "$tmp/bin/free" "$tmp/bin/sleep"
export FIXTURE=$tmp PATH="$tmp/bin:$PATH" TMPDIR=$tmp
checks() {
    rm -f "$tmp/events" "$tmp/slept" "$tmp/builds" "$tmp/copies" "$tmp/arguments"
    touch "$tmp/builds"
    "$src/tools/emulator.sh" checks "$src/out/herald.apk" "$tmp/evidence.md" "$@" > "$tmp/log" 2>&1
}
fail() { echo "FAIL $*" >&2; exit 1; }

checks || fail "full run: $(cat "$tmp/log")"
[[ $(cat "$tmp/arguments") == /apk/herald.apk ]] || fail 'a full run named scenes'
[[ -s $tmp/builds ]] || fail 'a full run built no Pro fixture'
grep -q herald-pro-token "$tmp/copies" || fail 'a full run did not hand over the Pro fixture'
! grep -q 'Partial run' "$tmp/evidence.md" || fail 'a full run is marked partial'

checks E28 E04 || fail "partial run: $(cat "$tmp/log")"
[[ $(cat "$tmp/arguments") == '/apk/herald.apk E28 E04' ]] || fail 'the scenes did not reach the runner'
[[ ! -s $tmp/builds ]] || fail 'a run without E32 built the Pro fixture'
! grep -q herald-pro "$tmp/copies" || fail 'a run without E32 asked for the Pro fixture'
grep -q 'Partial run: only E28 E04 and the scenes they need' "$tmp/evidence.md" || fail 'a partial run is not marked'

checks E32 || fail "E32: $(cat "$tmp/log")"
[[ -s $tmp/builds ]] || fail 'E32 alone built no Pro fixture'

checks E35 || fail "E35: $(cat "$tmp/log")"
[[ -s $tmp/builds ]] || fail 'E35 alone built no Pro fixture'

for scene in E32 E35; do
    if PRESSURE=low checks "$scene"; then fail "$scene built on a busy host"; fi
    [[ ! -s $tmp/builds && ! -e $tmp/arguments && $(wc -l < "$tmp/slept") == 20 ]] || fail 'busy launch'
    PRESSURE=recover checks "$scene" || fail "recovery: $(cat "$tmp/log")"
    [[ $(head -n 5 "$tmp/events") == $'memory 7\nmemory 30\nbuild\nmemory 30\ncreate' ]] || fail 'admission order'
done
if PRESSURE=after checks E32; then fail 'started an emulator after a build used available memory'; fi
[[ -s $tmp/builds && ! -e $tmp/arguments && $(wc -l < "$tmp/slept") == 20 ]] || fail 'post-build pressure'
! grep -q create "$tmp/events" || fail 'created a container before the second memory check'
touch "$tmp/a.png" "$tmp/b.png"
"$src/tools/emulator.sh" ocr-pair --layout 1920 1080
"$src/tools/emulator.sh" ocr-pair "$tmp/a.png" "$tmp/b.png"
[[ $(grep -c '^ocr$' "$tmp/events") == 2 ]] || fail 'missing OCR runs'

for wrong in E99 E.. e28 '' 'E28 E04'; do
    rc=0; checks "$wrong" || rc=$?
    [[ $rc == 2 && ! -e $tmp/arguments ]] || fail "scene '$wrong' was accepted"
done

# The scene table and its loop, with every check replaced by a recorder.
python3 - "$tmp/program" <<'PY'
import ast
import sys
import types
text = open(sys.argv[1]).read()
tail = text[text.index("failures = []\ndef check("):]
table = next(node for node in ast.parse(tail).body if isinstance(node, ast.Assign) and node.targets[0].id == "SCENES")
names = {node.id for node in ast.walk(table) if isinstance(node, ast.Name)}

def run(scenes=(), broken=None):
    ran = []
    space = {"ReadingError": RuntimeError, "print": lambda *a, **k: None, "private": types.SimpleNamespace(cleanup=lambda: None),
             "sys": types.SimpleNamespace(argv=["-", "apk", *scenes], exit=lambda code: ran.append(code))}
    space.update({name: lambda *a: "ok" for name in names})
    code = tail.replace("        reading = fn()\n", "        ran.append(k); reading = fn() if k != broken else 1 / 0\n")
    exec(code, dict(space, ran=ran, broken=broken))
    return ran

everything = [f"E{n:02}" for n in range(1, 36)]
assert sorted(run()[:-1]) == everything and run()[-1] == 0, run()
assert run(["E28"]) == ["E01", "E07", "E08", "E28", 0]
assert run(["E05"]) == ["E01", "E05", 0]
assert run(["E12", "E04"]) == ["E01", "E07", "E08", "E04", "E09", "E10", "E12", 0]
assert run(["E30"]) == ["E01", "E07", "E08", "E09", "E10", "E12", "E30", 0]
assert run(["E32"]) == ["E01", "E07", "E08", "E31", "E32", 0]
assert run(["E33"]) == ["E01", "E07", "E08", "E33", 0]
assert run(["E34"]) == ["E01", "E07", "E08", "E34", 0]
assert run(["E35"]) == ["E01", "E07", "E08", "E35", 0]
assert run(["E28"], broken="E07") == ["E01", "E07", 1]
assert run(broken="E08") == ["E01", "E07", "E08", "E04", "E05", 1]
PY
echo 'PASS emulator.sh runs the scenes it is asked for'
