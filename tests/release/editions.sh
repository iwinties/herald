#!/usr/bin/env bash
# Local release fixtures. Git uses a temporary bare repository; gh and apksigner are doubles.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ALLOW_PROTOCOL=file
export FIXTURE_GH="$tmp/releases" DOCKER="$tmp/bin/docker"
mkdir -p "$tmp/bin" "$FIXTURE_GH" "$tmp/src/app" "$tmp/src/tools"
export PATH="$tmp/bin:$PATH"
cd "$tmp/src"
cp "$root/tools/release.sh" tools/
cat > "$DOCKER" <<'STUB'
#!/usr/bin/env bash
set -eu
while [[ $1 != -v ]]; do shift; done
mount=$2
shift 3
cmd=$1
case "$cmd" in
    apksigner)
        file=${mount%:/candidate.apk:ro}
        read -r signer < "$file"
        echo "Signer #1 certificate SHA-256 digest: $signer"
        ;;
    aapt2)
        file=${mount%:/candidate.apk:ro}
        { read -r _; read -r code; read -r name; } < "$file"
        echo "package: name='co.tbrkr.herald' versionCode='$code' versionName='$name'"
        ;;
    sh)
        file=${mount%:/candidate.aab:ro}
        { read -r code; read -r name; } < "$file"
        printf '%s\n%s\n' "$code" "$name"
        ;;
    *)
        echo "unexpected docker command: $cmd" >&2
        exit 2
        ;;
esac
STUB
cat > tools/build.sh <<'STUB'
#!/usr/bin/env bash
set -eu
image=herald-build:fixture
signer=3e59763a834ee2ede1b97c8b641ddc10c35cee1fe6bcfcedd0234aa4f126e5ed
version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' app/AndroidManifest.xml)
apk_code=${FIXTURE_APK_CODE:-23}
aab_code=${FIXTURE_AAB_CODE:-$apk_code}
printf '%s\n%s\n%s\nstandard\n' "$signer" "$apk_code" "$version" > out/herald.apk
printf '%s\n%s\n%s\nshortcut\n' "${FIXTURE_SHORTCUT_SIGNER:-$signer}" "${FIXTURE_SHORTCUT_CODE:-$apk_code}" "$version" > out/herald-remote-shortcut.apk
printf '%s\n%s\nbundle\n' "$aab_code" "${FIXTURE_AAB_NAME:-$version}" > out/herald.aab
STUB
cat > "$tmp/bin/gh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
[[ $1 == release ]]
action=$2
dir=$FIXTURE_GH/$3
shift 3
case "$action" in
    view)
        [[ -f $dir/state ]]
        shopt -s nullglob
        files=("$dir"/assets/*)
        jq -n --arg state "$(cat "$dir/state")" --args \
            '{isDraft: ($state == "draft"), assets: [$ARGS.positional[]|{name:.}]}' \
            "${files[@]##*/}"
        ;;
    create)
        [[ " $* " == *" --draft "* && " $* " == *" --verify-tag "* ]]
        mkdir "$dir"
        mkdir "$dir/assets"
        while [[ $# -gt 0 && $1 != --notes-file ]]; do shift; done
        [[ $1 == --notes-file && -s $2 ]]
        cp "$2" "$dir/notes.md"
        echo draft > "$dir/state"
        ;;
    upload)
        name=$(basename "$1")
        [[ $(cat "$dir/state") == draft && ! -e $dir/assets/$name ]]
        [[ $name != "${INTERRUPT_UPLOAD:-}" ]]
        cp "$1" "$dir/assets/$name"
        ;;
    download)
        [[ $1 == --pattern && $3 == --dir ]]
        cp "$dir/assets/$2" "$4/$2"
        ;;
    edit)
        [[ $1 == --draft=false ]]
        echo public > "$dir/state"
        ;;
    *) exit 2 ;;
esac
STUB
chmod +x tools/build.sh "$tmp/bin/"*
git init -q -b main
git config user.name tester
git config user.email tester@example.invalid
git init --bare -q "$tmp/origin.git"
git remote add origin "$tmp/origin.git"
printf 'out/\n' > .gitignore
set_version() {
    version=$1
    tag=v$version
    apk=herald-$version.apk
    shortcut=herald-$version-remote-shortcut.apk
    manifest=out/herald-$version.release.json
    echo "<manifest android:versionName=\"$version\" />" > app/AndroidManifest.xml
    git add . && git commit -qm "Fixture $version"
}
reject() {
    if "$@" > "$tmp/refusal" 2>&1; then
        echo "Expected failure: $*" >&2
        exit 1
    fi
}
run=tools/release.sh
# Exercise private export when running in the development repository.
if [[ -x $root/tools/export-public.sh ]]; then
    cp "$root/tools/export-public.sh" tools/
    mkdir -p custom_components/herald tests
    echo '{"version":"0.5.9"}' > custom_components/herald/manifest.json
    touch tests/fixture
    printf 'tools/export-public.sh\ntools/public-denylist.txt\n.public-exclude\n' > .public-exclude
    echo '^SENSITIVE_FIXTURE_TEXT$' > tools/public-denylist.txt
fi
cat > CHANGELOG.md <<'NOTES'
## 0.5.9

<!-- release:v0.5.9 -->
Try Design Studio first
<!-- /release -->
Private fixture remainder

## 0.5.8
<!-- release:v0.5.8 -->
Older release text
<!-- /release -->
NOTES

set_version 0.5.9
reject env FIXTURE_SHORTCUT_SIGNER=wrong "$run" build
[[ ! -e $manifest ]]
reject env FIXTURE_AAB_CODE=24 "$run" build
grep -q 'version mismatch' "$tmp/refusal"
[[ ! -e $manifest ]]
"$run" build
jq -e '.version_code == 23 and (.version_code | type == "number")' "$manifest" >/dev/null
"$run" check-candidate
cp "$manifest" "$tmp/record"
cp "out/$shortcut" "$tmp/original"
cp "out/$apk" "out/$shortcut"
reject "$run" check-candidate
cp "$tmp/original" "out/$shortcut"
mv "out/$shortcut.sha256" "$tmp/sidecar"
reject "$run" publish
[[ ! -e $FIXTURE_GH/$tag ]]
mv "$tmp/sidecar" "out/$shortcut.sha256"
jq '.remote_shortcut_apk_sha256 = ("a"*64)' "$tmp/record" > "$manifest"
reject "$run" check-candidate
jq 'del(.remote_shortcut_apk_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
cp "$tmp/record" "$manifest"

if [[ -x tools/export-public.sh ]]; then
    mkdir -p "$tmp/iwinties"
    git init -q --bare -b main "$tmp/iwinties/herald.git"
    git push -q "$tmp/iwinties/herald.git" HEAD:main
    git clone -q "$tmp/iwinties/herald.git" "$tmp/public"
    tools/export-public.sh "$tmp/public" --release
    for file in "$apk" "$shortcut" "$apk.sha256" "$shortcut.sha256"; do
        cmp "out/$file" "$tmp/public/out/$file"
    done
    public_commit=$(git -C "$tmp/public" rev-parse HEAD)
    jq -e --arg commit "$public_commit" --slurpfile private "$manifest" \
        '.commit == $commit and del(.commit) == ($private[0]|del(.commit))' \
        "$tmp/public/$manifest" >/dev/null
    rm "out/$apk.sha256"
    reject tools/export-public.sh "$tmp/public" --release
    cp "$tmp/public/out/$apk.sha256" out/
fi

reject env INTERRUPT_UPLOAD="$shortcut" "$run" publish
remote=$FIXTURE_GH/$tag
[[ $(head -1 "$remote/notes.md") == "Try Design Studio first" ]]
grep -Fq "/$tag/$apk)" "$remote/notes.md"
grep -Fq "/$tag/$shortcut)" "$remote/notes.md"
if grep -Eq 'Older release text|Private fixture remainder|<!--' "$remote/notes.md"; then exit 1; fi
echo 'Retain this draft edit' >> "$remote/notes.md"
[[ $(cat "$remote/state") == draft && -f $remote/assets/$apk && ! -e $remote/assets/$shortcut ]]
echo conflict > "$remote/assets/$apk"
reject "$run" publish
[[ $(cat "$remote/state") == draft && $(cat "$remote/assets/$apk") == conflict ]]
cp "out/$apk" "$remote/assets/$apk"
"$run" publish
[[ $(cat "$remote/state") == public ]]
grep -q 'Retain this draft edit' "$remote/notes.md"
"$run" publish
"$run" verify
echo bad > "$remote/assets/$apk.sha256"
reject "$run" verify
reject "$run" publish
[[ $(cat "$remote/assets/$apk.sha256") == bad ]]
rm "$remote/assets/$shortcut.sha256"
reject "$run" publish
[[ ! -e $remote/assets/$shortcut.sha256 ]]

# New version without its own notes gets the edition links only.
set_version 0.5.10
"$run" build
"$run" publish
grep -Fq "/$tag/$apk)" "$FIXTURE_GH/$tag/notes.md"
if grep -Eq 'Try Design Studio first|Older release text' "$FIXTURE_GH/$tag/notes.md"; then exit 1; fi

set_version 0.5.8
"$run" build
jq 'del(.remote_shortcut_apk_sha256, .version_code)' "$manifest" > "$tmp/legacy"
cp "$tmp/legacy" "$manifest"
git push -q origin "HEAD:refs/tags/$tag"
mkdir -p "$FIXTURE_GH/$tag/assets"
cp "out/$apk" "out/$apk.sha256" "$FIXTURE_GH/$tag/assets/"
"$run" verify

# Validate Obtainium preset export format ({"apps": [...]}) and edition APK regex isolation
python3 - "$root" <<'PY'
import json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
cases = [
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "herald-0.7.0-remote-shortcut.apk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "herald-0.7.0.apk"),
]
for rel, must_match, must_not in cases:
    doc = json.loads((root / rel).read_text())
    assert isinstance(doc.get("apps"), list) and len(doc["apps"]) == 1, f"{rel}: expected apps list"
    app = doc["apps"][0]
    assert app.get("id") == "co.tbrkr.herald", rel
    assert app.get("url") == "https://github.com/iwinties/herald", rel
    settings = json.loads(app["additionalSettings"])
    pat = re.compile(settings["apkFilterRegEx"])
    assert pat.search(must_match), f"{rel}: regex did not match {must_match}"
    assert not pat.search(must_not), f"{rel}: regex falsely matched {must_not}"
PY
echo "PASS two-edition release, draft recovery, published conflicts and legacy verification"
