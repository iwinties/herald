#!/usr/bin/env bash
# Build once, then export, publish and verify those exact bytes.
set -euo pipefail
die() { echo "$*" >&2; exit 1; }
case ${1:-} in build|check-candidate|publish|verify) ;; *) die "usage: $0 build|check-candidate|publish|verify" ;; esac
[[ $# == 1 ]] || die "expected one release operation"
cd "$(dirname "$0")/.."
image=$(sed -n 's/^image=//p' tools/build.sh)
[[ -n $image ]] || die "no build image in tools/build.sh"
version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' app/AndroidManifest.xml)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid versionName"
tag=v$version
apk=herald-$version.apk
shortcut=herald-$version-remote-shortcut.apk
remote_keys=herald-$version-remote-keys.apk
aab=herald-$version.aab
remote_keys_aab=herald-$version-remote-keys.aab
manifest=out/herald-$version.release.json
herald_package=co.tbrkr.herald
remote_keys_package=co.tbrkr.herald.remote
# Numeric (major, minor, patch): 0.10.0 is newer than 0.9.0.
IFS=. read -r major minor patch <<< "$version"
at_most() {
    (( 10#$major < $1 || (10#$major == $1 && (10#$minor < $2 || (10#$minor == $2 && 10#$patch <= $3))) ))
}
# Public signing certificate, verified against the published 0.5.8 APK.
release_cert=3e59763a834ee2ede1b97c8b641ddc10c35cee1fe6bcfcedd0234aa4f126e5ed
mkdir -p out
exec 9>out/.release.lock
if [[ $1 == check-candidate ]]; then
    flock -sn 9 || die "another release operation is active"
else
    flock -n 9 || die "another release operation is active"
fi
stage=$(mktemp -d out/.release.XXXXXX)
trap 'rm -rf -- "$stage"' EXIT
trap 'exit 1' HUP INT TERM

certificate() {
    ${DOCKER:-sudo docker} run --rm --network none -v "$PWD/$1:/candidate.apk:ro" \
        "$image" apksigner verify --print-certs /candidate.apk |
        sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p'
}
# Prints the versionCode after checking the package name and versionName.
version_code() {
    local file=$1 expected_package=$2 out code name package
    if [[ $file == *.aab ]]; then
        out=$(${DOCKER:-sudo docker} run --rm --network none -v "$PWD/$file:/candidate.aab:ro" \
            "$image" sh -c 'for field in @android:versionCode @android:versionName @package; do java -jar /opt/deps/bundletool-all-1.18.3.jar dump manifest --bundle /candidate.aab --xpath /manifest/$field; done')
        code=$(printf '%s\n' "$out" | sed -n '1p' | tr -d '\r')
        name=$(printf '%s\n' "$out" | sed -n '2p' | tr -d '\r')
        package=$(printf '%s\n' "$out" | sed -n '3p' | tr -d '\r')
    else
        out=$(${DOCKER:-sudo docker} run --rm --network none -v "$PWD/$file:/candidate.apk:ro" \
            "$image" aapt2 dump badging /candidate.apk | grep '^package: ' | head -n 1)
        code=$(printf '%s\n' "$out" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")
        name=$(printf '%s\n' "$out" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")
        package=$(printf '%s\n' "$out" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
    fi
    [[ $package == "$expected_package" ]] || die "unexpected package: $(basename "$file")"
    [[ $name == "$version" && $code =~ ^[1-9][0-9]*$ ]] || die "version mismatch: $(basename "$file")"
    printf '%s\n' "$code"
}
digest() { sha256sum "$1" | cut -d ' ' -f 1; }
write_sidecar() { printf '%s  %s\n' "$1" "$2"; }

if [[ $1 == build ]]; then
    [[ -z $(git status --porcelain) ]] || die "build requires a clean commit"
    files=("$apk" "$shortcut" "$remote_keys" "$apk.sha256" "$shortcut.sha256" "$remote_keys.sha256"
        "$aab" "$remote_keys_aab")
    for file in "${files[@]}" "${manifest#out/}"; do
        [[ ! -e out/$file ]] || die "candidate already exists: $file"
    done
    tools/build.sh
    cp out/herald.aab "$stage/$aab"
    cp out/herald.apk "$stage/$apk"
    cp out/herald-remote-shortcut.apk "$stage/$shortcut"
    cp out/herald-remote-keys.apk "$stage/$remote_keys"
    cp out/herald-remote-keys.aab "$stage/$remote_keys_aab"
    for file in "$apk" "$shortcut" "$remote_keys"; do
        [[ $(certificate "$stage/$file") == "$release_cert" ]] || die "unexpected signer: $file"
        write_sidecar "$(digest "$stage/$file")" "$file" > "$stage/$file.sha256"
    done
    code=$(version_code "$stage/$apk" "$herald_package")
    for file in "$shortcut" "$aab"; do
        [[ $(version_code "$stage/$file" "$herald_package") == "$code" ]] || die "version mismatch: $file"
    done
    for file in "$remote_keys" "$remote_keys_aab"; do
        [[ $(version_code "$stage/$file" "$remote_keys_package") == "$code" ]] || die "version mismatch: $file"
    done
    apk_hash=$(digest "$stage/$apk")
    shortcut_hash=$(digest "$stage/$shortcut")
    keys_hash=$(digest "$stage/$remote_keys")
    [[ $apk_hash != "$shortcut_hash" && $apk_hash != "$keys_hash" && $shortcut_hash != "$keys_hash" ]] \
        || die "identical APK editions"
    jq -n --arg commit "$(git rev-parse HEAD)" --arg version "$version" \
        --argjson version_code "$code" \
        --arg apk_sha256 "$apk_hash" --arg remote_shortcut_apk_sha256 "$shortcut_hash" \
        --arg remote_keys_apk_sha256 "$keys_hash" \
        --arg cert_sha256 "$release_cert" --arg aab_sha256 "$(digest "$stage/$aab")" \
        --arg remote_keys_aab_sha256 "$(digest "$stage/$remote_keys_aab")" \
        '$ARGS.named' > "$stage/release.json"
    for file in "${files[@]}"; do mv "$stage/$file" out/; done
    mv "$stage/release.json" "$manifest"
    exit 0
fi

# Only historical single-edition verification (0.5.8 and older) accepts a missing shortcut digest.
legacy=false
if [[ $1 == verify ]] && at_most 0 5 8 && \
   jq -e 'has("remote_shortcut_apk_sha256") | not' "$manifest" >/dev/null; then
    legacy=true
fi
# Only verifying a release from before the add-on (0.9.0 and older) accepts a record without the
# Herald Remote Keys digests. A record carrying either digest needs both, whatever its version.
keys_optional=false
if [[ $1 == verify ]] && at_most 0 9 0; then keys_optional=true; fi
jq -e --arg version "$version" --arg signer "$release_cert" --argjson legacy "$legacy" \
    --argjson keys_optional "$keys_optional" '
    def hex($n): type == "string" and test("^[0-9a-f]{"+($n|tostring)+"}$");
    .version == $version and (.commit|hex(40)) and .cert_sha256 == $signer
    and ((has("version_code") | not) or ((.version_code|type) == "number" and .version_code > 0 and (.version_code|floor) == .version_code))
    and (.apk_sha256|hex(64)) and ($legacy or
      ((.aab_sha256|hex(64)) and (.remote_shortcut_apk_sha256|hex(64))
       and .apk_sha256 != .remote_shortcut_apk_sha256))
    and (if $keys_optional and (has("remote_keys_apk_sha256") or has("remote_keys_aab_sha256") | not) then true
      else (.remote_keys_apk_sha256|hex(64)) and (.remote_keys_aab_sha256|hex(64))
        and .remote_keys_apk_sha256 != .apk_sha256 and .remote_keys_apk_sha256 != .remote_shortcut_apk_sha256
        and .remote_keys_aab_sha256 != .aab_sha256 end)' "$manifest" >/dev/null || die "invalid release record"
commit=$(jq -r .commit "$manifest")
editions=("$apk")
if [[ $legacy == false ]]; then editions+=("$shortcut"); fi
if jq -e 'has("remote_keys_apk_sha256")' "$manifest" >/dev/null; then editions+=("$remote_keys"); fi
assets=("${editions[@]}")
for file in "${editions[@]}"; do assets+=("$file.sha256"); done

check_file() {
    local dir=$1 file=$2 field=apk_sha256 expected
    if [[ $file == "$shortcut" ]]; then field=remote_shortcut_apk_sha256; fi
    if [[ $file == "$remote_keys" ]]; then field=remote_keys_apk_sha256; fi
    expected=$(jq -r --arg key "$field" '.[$key]' "$manifest")
    [[ $(digest "$dir/$file") == "$expected" ]] || die "APK digest mismatch: $file"
    [[ $(certificate "$dir/$file") == "$release_cert" ]] || die "unexpected signer: $file"
    write_sidecar "$expected" "$file" | cmp - "$dir/$file.sha256"
}
remote_commit() {
    git ls-remote origin "refs/tags/$tag" "refs/tags/$tag^{}" | awk 'END {print $1}'
}
if [[ $1 != verify ]]; then
    [[ $(git rev-parse HEAD) == "$commit" ]] || die "candidate was built from a different commit"
    for file in "${assets[@]}"; do cp "out/$file" "$stage/"; done
    for file in "${editions[@]}"; do check_file "$stage" "$file"; done
    if [[ $1 == check-candidate ]]; then exit 0; fi
    remote=$(remote_commit)
    if [[ -z $remote ]]; then git push origin "$commit:refs/tags/$tag"; fi
fi
[[ $(remote_commit) == "$commit" ]] || die "release tag differs from the recorded commit"
if [[ $1 == publish ]]; then
    if ! gh release view "$tag" --json isDraft,assets > "$stage/github.json"; then
        downloads="https://github.com/iwinties/herald/releases/download/$tag"
        # A version can opt into a short excerpt. Keep older or unmarked notes out.
        if [[ -f CHANGELOG.md ]]; then
            awk -v start="<!-- release:$tag -->" '
                $0 == start { if (seen++) exit 1; body=1; next }
                body && $0 == "<!-- /release -->" { body=0; print ""; next }
                body && /^## / { exit 1 }
                body { print; if (NF) lines++ }
                END { if (body || (seen && !lines)) exit 1 }
            ' CHANGELOG.md > "$stage/notes.md" || die "invalid release excerpt for $tag"
        fi
        cat >> "$stage/notes.md" <<EOF
[Herald (recommended)]($downloads/$apk) · [Herald with remote shortcut]($downloads/$shortcut) · [Herald Remote Keys add-on (Play / Standard)]($downloads/$remote_keys)

**Standard** includes alerts, cameras and controls. Choose **Remote shortcut** for learned keys, the current app or now-playing details. Only that edition of Herald offers optional Accessibility, Usage Access and Notification Access. Both editions use the same Home Assistant integration. **Herald Remote Keys** is a separate add-on that gives Standard or Google Play Herald the remote shortcut and learned keys through its own optional Accessibility permission, with no internet access; the Remote shortcut edition does not need it.

[Install and permissions](https://github.com/iwinties/herald/blob/$tag/docs/SETUP.md#sideload-the-tv-app) · [Changes in $version](https://github.com/iwinties/herald/blob/$tag/CHANGELOG.md)
EOF
        gh release create "$tag" --draft --verify-tag --title "Herald $version" \
            --notes-file "$stage/notes.md"
        gh release view "$tag" --json isDraft,assets > "$stage/github.json"
    fi
    draft=$(jq -er '.isDraft | tostring' "$stage/github.json")
    missing=()
    mkdir "$stage/existing"
    for file in "${assets[@]}"; do
        if jq -e --arg name "$file" 'any(.assets[]; .name == $name)' "$stage/github.json" >/dev/null; then
            gh release download "$tag" --pattern "$file" --dir "$stage/existing"
            cmp "$stage/$file" "$stage/existing/$file" || die "release already contains conflicting bytes: $file"
        else
            [[ $draft == true ]] || die "published release is missing $file"
            missing+=("$file")
        fi
    done
    for file in "${missing[@]}"; do
        gh release upload "$tag" "$stage/$file"
    done
fi
mkdir "$stage/download"
for file in "${assets[@]}"; do
    gh release download "$tag" --pattern "$file" --dir "$stage/download"
done
for file in "${editions[@]}"; do check_file "$stage/download" "$file"; done
[[ $(remote_commit) == "$commit" ]] || die "release tag changed"
if [[ $1 == publish && $draft == true ]]; then gh release edit "$tag" --draft=false; fi
echo "Verified ${assets[*]} at $commit"
