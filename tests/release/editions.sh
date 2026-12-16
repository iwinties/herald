#!/usr/bin/env bash
# Local release fixtures. Git uses a temporary bare repository; gh and apksigner are doubles.
# Covers the three APKs (Standard, Remote shortcut, Herald Remote Keys add-on) and both AABs.
# A fixture APK holds lines signer, versionCode, versionName, edition, package; an AAB holds
# versionCode, versionName, label, package. First runs tests/release/accessibility-gate.sh, which
# needs Docker and the build image (built when missing).
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
# The accessibility service gate on its fixture APKs, with real Docker before the doubles below replace it.
bash "$root/tests/release/accessibility-gate.sh"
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
        { read -r _; read -r code; read -r name; read -r _; read -r package; } < "$file"
        echo "package: name='$package' versionCode='$code' versionName='$name'"
        ;;
    sh)
        file=${mount%:/candidate.aab:ro}
        { read -r code; read -r name; read -r _; read -r package; } < "$file"
        printf '%s\n%s\n%s\n' "$code" "$name" "$package"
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
herald=co.tbrkr.herald
keys=co.tbrkr.herald.remote
printf '%s\n%s\n%s\nstandard\n%s\n' "$signer" "$apk_code" "$version" "${FIXTURE_APK_PACKAGE:-$herald}" > out/herald.apk
printf '%s\n%s\n%s\nshortcut\n%s\n' "${FIXTURE_SHORTCUT_SIGNER:-$signer}" "${FIXTURE_SHORTCUT_CODE:-$apk_code}" "$version" \
    "$herald" > out/herald-remote-shortcut.apk
printf '%s\n%s\n%s\nremote-keys\n%s\n' "${FIXTURE_KEYS_SIGNER:-$signer}" "${FIXTURE_KEYS_CODE:-$apk_code}" "$version" \
    "${FIXTURE_KEYS_PACKAGE:-$keys}" > out/herald-remote-keys.apk
printf '%s\n%s\nbundle\n%s\n' "$aab_code" "${FIXTURE_AAB_NAME:-$version}" "$herald" > out/herald.aab
printf '%s\n%s\nremote-keys-bundle\n%s\n' "${FIXTURE_KEYS_AAB_CODE:-$aab_code}" "$version" \
    "${FIXTURE_KEYS_AAB_PACKAGE:-$keys}" > out/herald-remote-keys.aab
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
    remote_keys=herald-$version-remote-keys.apk
    remote_keys_aab=herald-$version-remote-keys.aab
    aab=herald-$version.aab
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
    mkdir -p custom_components/herald tests addon/remote-keys
    echo '{"version":"0.5.9"}' > custom_components/herald/manifest.json
    touch tests/fixture addon/remote-keys/fixture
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

no_candidate() {
    [[ ! -e $manifest && ! -e out/$apk && ! -e out/$remote_keys && ! -e out/$remote_keys_aab ]]
}
set_version 0.5.9
reject env FIXTURE_SHORTCUT_SIGNER=wrong "$run" build
no_candidate
reject env FIXTURE_AAB_CODE=24 "$run" build
grep -q 'version mismatch' "$tmp/refusal"
no_candidate
# The add-on: wrong signer, wrong package (either way round) and a version that is not Herald's.
reject env FIXTURE_KEYS_SIGNER=wrong "$run" build
grep -q "unexpected signer: $remote_keys" "$tmp/refusal"
reject env FIXTURE_KEYS_PACKAGE=co.tbrkr.herald "$run" build
grep -q "unexpected package: $remote_keys" "$tmp/refusal"
reject env FIXTURE_APK_PACKAGE=co.tbrkr.herald.remote "$run" build
grep -q "unexpected package: $apk" "$tmp/refusal"
reject env FIXTURE_KEYS_AAB_PACKAGE=co.tbrkr.herald "$run" build
grep -q "unexpected package: $remote_keys_aab" "$tmp/refusal"
reject env FIXTURE_KEYS_CODE=24 "$run" build
grep -q "version mismatch: $remote_keys" "$tmp/refusal"
reject env FIXTURE_KEYS_AAB_CODE=24 "$run" build
grep -q "version mismatch: $remote_keys_aab" "$tmp/refusal"
no_candidate
"$run" build
jq -e '.version_code == 23 and (.version_code | type == "number")' "$manifest" >/dev/null
jq -e --arg keys "$(sha256sum "out/$remote_keys" | cut -d ' ' -f 1)" \
    --arg keys_aab "$(sha256sum "out/$remote_keys_aab" | cut -d ' ' -f 1)" '
    .remote_keys_apk_sha256 == $keys and .remote_keys_aab_sha256 == $keys_aab
    and ([.apk_sha256, .remote_shortcut_apk_sha256, .remote_keys_apk_sha256] | unique | length) == 3
    and .remote_keys_aab_sha256 != .aab_sha256' "$manifest" >/dev/null
[[ $(cat "out/$remote_keys.sha256") == "$(sha256sum "out/$remote_keys" | cut -d ' ' -f 1)  $remote_keys" ]]
[[ ! -e out/$remote_keys_aab.sha256 ]]
"$run" check-candidate
cp "$manifest" "$tmp/record"
cp "out/$shortcut" "$tmp/original"
cp "out/$apk" "out/$shortcut"
reject "$run" check-candidate
cp "$tmp/original" "out/$shortcut"
cp "out/$remote_keys" "$tmp/original"
cp "out/$apk" "out/$remote_keys"
reject "$run" check-candidate
grep -q "APK digest mismatch: $remote_keys" "$tmp/refusal"
cp "$tmp/original" "out/$remote_keys"
mv "out/$shortcut.sha256" "$tmp/sidecar"
reject "$run" publish
[[ ! -e $FIXTURE_GH/$tag ]]
mv "$tmp/sidecar" "out/$shortcut.sha256"
mv "out/$remote_keys.sha256" "$tmp/sidecar"
reject "$run" publish
[[ ! -e $FIXTURE_GH/$tag ]]
mv "$tmp/sidecar" "out/$remote_keys.sha256"
jq '.remote_shortcut_apk_sha256 = ("a"*64)' "$tmp/record" > "$manifest"
reject "$run" check-candidate
jq 'del(.remote_shortcut_apk_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
# A candidate always records both add-on digests; a record with one of them is never accepted.
for filter in 'del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)' 'del(.remote_keys_aab_sha256)' \
        'del(.remote_keys_apk_sha256)' '.remote_keys_apk_sha256 = "zz"' '.remote_keys_apk_sha256 = .apk_sha256' \
        '.remote_keys_aab_sha256 = .aab_sha256' '.remote_keys_aab_sha256 = ("A"*64)'; do
    jq "$filter" "$tmp/record" > "$manifest"
    reject "$run" check-candidate
    grep -q 'invalid release record' "$tmp/refusal"
done
for filter in 'del(.remote_keys_aab_sha256)' 'del(.remote_keys_apk_sha256)' '.remote_keys_apk_sha256 = "zz"'; do
    jq "$filter" "$tmp/record" > "$manifest"
    reject "$run" verify
    grep -q 'invalid release record' "$tmp/refusal"
done
cp "$tmp/record" "$manifest"

if [[ -x tools/export-public.sh ]]; then
    mkdir -p "$tmp/iwinties"
    git init -q --bare -b main "$tmp/iwinties/herald.git"
    git push -q "$tmp/iwinties/herald.git" HEAD:main
    git clone -q "$tmp/iwinties/herald.git" "$tmp/public"
    tools/export-public.sh "$tmp/public" --release
    for file in "$apk" "$shortcut" "$remote_keys" "$apk.sha256" "$shortcut.sha256" "$remote_keys.sha256"; do
        cmp "out/$file" "$tmp/public/out/$file"
    done
    # Both AABs stay private; the public record keeps their digests.
    if compgen -G "$tmp/public/out/*.aab" > /dev/null; then echo "an AAB was exported" >&2; exit 1; fi
    [[ $(git -C "$tmp/public" ls-files addon) == addon/remote-keys/fixture ]]
    public_commit=$(git -C "$tmp/public" rev-parse HEAD)
    jq -e --arg commit "$public_commit" --slurpfile private "$manifest" \
        '.commit == $commit and del(.commit) == ($private[0]|del(.commit))
         and (.aab_sha256|length) == 64 and (.remote_keys_aab_sha256|length) == 64' \
        "$tmp/public/$manifest" >/dev/null
    rm "out/$apk.sha256"
    reject tools/export-public.sh "$tmp/public" --release
    cp "$tmp/public/out/$apk.sha256" out/
    mv "out/$remote_keys.sha256" "$tmp/sidecar"
    reject tools/export-public.sh "$tmp/public" --release
    mv "$tmp/sidecar" "out/$remote_keys.sha256"
    # The add-on tree must reach the public repository exactly as built.
    git -C "$tmp/public" push -q origin HEAD:main
    echo addon/remote-keys/fixture >> .public-exclude
    git commit -qam "Fixture private add-on file"
    reject tools/export-public.sh "$tmp/public"
    grep -q 'addon differs between the export and HEAD' "$tmp/refusal"
    git reset -q --hard HEAD~1
fi

reject env INTERRUPT_UPLOAD="$shortcut" "$run" publish
remote=$FIXTURE_GH/$tag
[[ $(head -1 "$remote/notes.md") == "Try Design Studio first" ]]
grep -Fq "/$tag/$apk)" "$remote/notes.md"
grep -Fq "/$tag/$shortcut)" "$remote/notes.md"
grep -Fq "/$tag/$remote_keys)" "$remote/notes.md"
if grep -Eq 'Older release text|Private fixture remainder|<!--' "$remote/notes.md"; then exit 1; fi
echo 'Retain this draft edit' >> "$remote/notes.md"
[[ $(cat "$remote/state") == draft && -f $remote/assets/$apk && ! -e $remote/assets/$shortcut ]]
echo conflict > "$remote/assets/$apk"
reject "$run" publish
[[ $(cat "$remote/state") == draft && $(cat "$remote/assets/$apk") == conflict ]]
cp "out/$apk" "$remote/assets/$apk"
# An upload interrupted at the add-on keeps the draft; the next publish finishes it.
reject env INTERRUPT_UPLOAD="$remote_keys" "$run" publish
[[ $(cat "$remote/state") == draft && -f $remote/assets/$shortcut && ! -e $remote/assets/$remote_keys ]]
"$run" publish
[[ $(cat "$remote/state") == public ]]
for file in "$remote_keys" "$remote_keys.sha256"; do cmp "out/$file" "$remote/assets/$file"; done
[[ ! -e $remote/assets/$remote_keys_aab && ! -e $remote/assets/$aab ]]
grep -q 'Retain this draft edit' "$remote/notes.md"
"$run" publish
"$run" verify > "$tmp/verified"
grep -Fq "$remote_keys.sha256" "$tmp/verified"
# Verifying 0.5.9 (before the add-on) also accepts a record without both add-on digests.
jq 'del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)' "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$remote_keys" "$tmp/verified"; then exit 1; fi
cp "$tmp/record" "$manifest"
# A changed or missing add-on asset on the published release is refused.
cp "$remote/assets/$remote_keys" "$tmp/original"
echo changed > "$remote/assets/$remote_keys"
reject "$run" verify
reject "$run" publish
cp "$tmp/original" "$remote/assets/$remote_keys"
mv "$remote/assets/$remote_keys" "$tmp/original"
reject "$run" verify
reject "$run" publish
grep -q "published release is missing $remote_keys" "$tmp/refusal"
mv "$tmp/original" "$remote/assets/$remote_keys"
echo bad > "$remote/assets/$remote_keys.sha256"
reject "$run" verify
cp "out/$remote_keys.sha256" "$remote/assets/"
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
grep -Fq "/$tag/$remote_keys)" "$FIXTURE_GH/$tag/notes.md"
if grep -Eq 'Try Design Studio first|Older release text' "$FIXTURE_GH/$tag/notes.md"; then exit 1; fi

set_version 0.5.8
"$run" build
jq 'del(.remote_shortcut_apk_sha256, .version_code, .remote_keys_apk_sha256, .remote_keys_aab_sha256)' \
    "$manifest" > "$tmp/legacy"
cp "$tmp/legacy" "$manifest"
git push -q origin "HEAD:refs/tags/$tag"
mkdir -p "$FIXTURE_GH/$tag/assets"
cp "out/$apk" "out/$apk.sha256" "$FIXTURE_GH/$tag/assets/"
"$run" verify

# Version tuples are numeric: 0.9.0 and older may lack the add-on digests when verified, 0.9.1 and
# 0.10.0 may not (a string comparison would put 0.10.0 before 0.9.0).
published() {
    set_version "$1"
    "$run" build
    cp "$manifest" "$tmp/record"
    git push -q origin "HEAD:refs/tags/$tag"
    mkdir -p "$FIXTURE_GH/$tag/assets"
    echo public > "$FIXTURE_GH/$tag/state"
    for file in "$apk" "$shortcut" "$remote_keys"; do cp "out/$file" "out/$file.sha256" "$FIXTURE_GH/$tag/assets/"; done
}
without_keys='del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)'
published 0.9.0
"$run" verify > "$tmp/verified"
grep -Fq "$remote_keys.sha256" "$tmp/verified"
jq "$without_keys" "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$remote_keys" "$tmp/verified"; then exit 1; fi
jq 'del(.remote_keys_aab_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
grep -q 'invalid release record' "$tmp/refusal"
jq "$without_keys" "$tmp/record" > "$manifest"
reject "$run" check-candidate
grep -q 'invalid release record' "$tmp/refusal"
for newer in 0.9.1 0.10.0; do
    published "$newer"
    "$run" verify > "$tmp/verified"
    grep -Fq "$remote_keys.sha256" "$tmp/verified"
    for filter in "$without_keys" 'del(.remote_keys_aab_sha256)' 'del(.remote_shortcut_apk_sha256)'; do
        jq "$filter" "$tmp/record" > "$manifest"
        reject "$run" verify
        grep -q 'invalid release record' "$tmp/refusal"
    done
    cp "$tmp/record" "$manifest"
    "$run" verify
done

# Validate Obtainium preset export format ({"apps": [...]}) and edition APK regex isolation
python3 - "$root" <<'PY'
import json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
cases = [
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "herald-0.7.0-remote-shortcut.apk"),
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "herald-0.7.0-remote-keys.apk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "herald-0.7.0.apk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "herald-0.7.0-remote-keys.apk"),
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
echo "PASS three-APK release with the Herald Remote Keys add-on and both AABs, draft recovery, published conflicts, numeric version tuples and legacy verification"
