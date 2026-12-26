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
play_remote_aab=herald-$version-play-remote.aab
remote_keys_aab=herald-$version-remote-keys.aab
manifest=out/herald-$version.release.json
tv_dir=out/herald-$version-tv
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
    [[ -f webos/receiver/build.sh ]] || die "missing webos/receiver/build.sh"
    [[ -f tizen/receiver/build.sh ]] || die "missing tizen/receiver/build.sh"
    [[ -f tizen/installer/build.sh ]] || die "missing tizen/installer/build.sh"
    webos_version=$(jq -er '.version' webos/receiver/packaging/appinfo.overlay.json)
    webos_store_version=$(jq -er '.version' webos/receiver/packaging/appinfo.store.json)
    [[ $webos_version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid webOS overlay version"
    [[ $webos_store_version == "$webos_version" ]] || die "webOS overlay and store versions differ"
    tizen_version=$(sed -n 's/.*<manifest[^>]* version="\([^"]*\)".*/\1/p' tizen/receiver/tizen/tizen-manifest.xml | head -n 1)
    tizen40_version=$(sed -n 's/.*<manifest[^>]* version="\([^"]*\)".*/\1/p' tizen/receiver/tizen40/tizen-manifest.xml | head -n 1)
    [[ $tizen_version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid Tizen 9.0 version"
    [[ $tizen40_version == "$tizen_version" ]] || die "Tizen 9.0 and 4.0 versions differ"
    # The Samsung Tizen desktop installer keeps its own semver (tizen/installer/app/*.csproj).
    installer_version=$(sed -n 's:.*<Version>\([^<]*\)</Version>.*:\1:p' \
        tizen/installer/app/Herald.TizenInstaller.csproj | head -n 1)
    [[ $installer_version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid Tizen installer version"
    webos_ipk=${herald_package}_${webos_version}_all.ipk
    webos_store_ipk=${herald_package}-store_${webos_version}_all.ipk
    tizen_tpk=HeraldReceiver-${tizen_version}-unsigned.tpk
    tizen40_tpk=HeraldReceiver-${tizen_version}-tizen40-unsigned.tpk
    installer_linux=herald-tizen-installer-${installer_version}-linux-x64
    installer_macos=herald-tizen-installer-${installer_version}-osx-arm64
    installer_windows=herald-tizen-installer-${installer_version}-win-x64.exe
    files=("$apk" "$shortcut" "$remote_keys" "$apk.sha256" "$shortcut.sha256" "$remote_keys.sha256"
        "$aab" "$play_remote_aab" "$remote_keys_aab")
    for file in "${files[@]}" "${manifest#out/}" "${tv_dir#out/}"; do
        [[ ! -e out/$file ]] || die "candidate already exists: $file"
    done
    tools/build.sh
    bash webos/receiver/build.sh
    bash tizen/receiver/build.sh
    bash webos/installer/build.sh
    bash tizen/installer/build.sh --release-binaries
    mkdir "$stage/tv"
    cp out/herald.aab "$stage/$aab"
    cp out/herald-play-remote.aab "$stage/$play_remote_aab"
    cp out/herald.apk "$stage/$apk"
    cp out/herald-remote-shortcut.apk "$stage/$shortcut"
    cp out/herald-remote-keys.apk "$stage/$remote_keys"
    cp out/herald-remote-keys.aab "$stage/$remote_keys_aab"
    cp "out/webos/$webos_ipk" "$stage/tv/$webos_ipk"
    cp "out/webos/$webos_store_ipk" "$stage/tv/$webos_store_ipk"
    cp out/tizen/HeraldReceiver-unsigned.tpk "$stage/tv/$tizen_tpk"
    cp out/tizen/HeraldReceiver-tizen40-unsigned.tpk "$stage/tv/$tizen40_tpk"
    for file in "$installer_linux" "$installer_macos" "$installer_windows"; do
        cp "out/tizen-installer/$file" "$stage/tv/$file"
    done
    for file in "$apk" "$shortcut" "$remote_keys"; do
        [[ $(certificate "$stage/$file") == "$release_cert" ]] || die "unexpected signer: $file"
        write_sidecar "$(digest "$stage/$file")" "$file" > "$stage/$file.sha256"
    done
    for file in "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_macos" "$installer_windows"; do
        write_sidecar "$(digest "$stage/tv/$file")" "$file" > "$stage/tv/$file.sha256"
    done
    code=$(version_code "$stage/$apk" "$herald_package")
    for file in "$shortcut" "$aab" "$play_remote_aab"; do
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
    aab_hash=$(digest "$stage/$aab")
    play_remote_hash=$(digest "$stage/$play_remote_aab")
    [[ $aab_hash != "$play_remote_hash" ]] || die "identical Google Play bundles"
    webos_ipk_hash=$(digest "$stage/tv/$webos_ipk")
    webos_store_ipk_hash=$(digest "$stage/tv/$webos_store_ipk")
    [[ $webos_ipk_hash != "$webos_store_ipk_hash" ]] || die "identical webOS IPK profiles"
    tizen_tpk_hash=$(digest "$stage/tv/$tizen_tpk")
    tizen40_tpk_hash=$(digest "$stage/tv/$tizen40_tpk")
    [[ $tizen_tpk_hash != "$tizen40_tpk_hash" ]] || die "identical Tizen TPK editions"
    installer_linux_hash=$(digest "$stage/tv/$installer_linux")
    installer_macos_hash=$(digest "$stage/tv/$installer_macos")
    installer_windows_hash=$(digest "$stage/tv/$installer_windows")
    [[ $installer_linux_hash != "$installer_macos_hash" && $installer_linux_hash != "$installer_windows_hash" \
        && $installer_macos_hash != "$installer_windows_hash" ]] || die "identical Tizen installer binaries"
    jq -n --arg commit "$(git rev-parse HEAD)" --arg version "$version" \
        --argjson version_code "$code" \
        --arg apk_sha256 "$apk_hash" --arg remote_shortcut_apk_sha256 "$shortcut_hash" \
        --arg remote_keys_apk_sha256 "$keys_hash" \
        --arg cert_sha256 "$release_cert" --arg aab_sha256 "$aab_hash" \
        --arg play_remote_aab_sha256 "$play_remote_hash" \
        --arg remote_keys_aab_sha256 "$(digest "$stage/$remote_keys_aab")" \
        --arg webos_version "$webos_version" --arg webos_ipk "$webos_ipk" \
        --arg webos_ipk_sha256 "$webos_ipk_hash" --arg webos_store_ipk_sha256 "$webos_store_ipk_hash" \
        --arg tizen_version "$tizen_version" --arg tizen_tpk "$tizen_tpk" \
        --arg tizen_tpk_sha256 "$tizen_tpk_hash" --arg tizen40_tpk "$tizen40_tpk" \
        --arg tizen40_tpk_sha256 "$tizen40_tpk_hash" \
        --arg tizen_installer_version "$installer_version" \
        --arg tizen_installer_linux_x64 "$installer_linux" --arg tizen_installer_linux_x64_sha256 "$installer_linux_hash" \
        --arg tizen_installer_osx_arm64 "$installer_macos" --arg tizen_installer_osx_arm64_sha256 "$installer_macos_hash" \
        --arg tizen_installer_win_x64 "$installer_windows" --arg tizen_installer_win_x64_sha256 "$installer_windows_hash" \
        '$ARGS.named' > "$stage/release.json"
    for file in "${files[@]}"; do mv "$stage/$file" out/; done
    mv "$stage/tv" "$tv_dir"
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
# Releases from before the second Google Play bundle (0.13.x and older) have no digest for it.
play_remote_optional=false
if at_most 0 13 999; then play_remote_optional=true; fi
# Only verifying a release from before smart-TV packaging (0.9.4 and older) accepts a record
# without webOS and Tizen receiver digests. Any partial set is rejected regardless of version.
tv_optional=false
if [[ $1 == verify ]] && at_most 0 9 4; then tv_optional=true; fi
# Likewise the Samsung Tizen desktop installer binaries: optional only when verifying 0.9.4 or older.
installers_optional=false
if [[ $1 == verify ]] && at_most 0 9 4; then installers_optional=true; fi
jq -e --arg version "$version" --arg signer "$release_cert" --arg herald_pkg "$herald_package" \
    --argjson legacy "$legacy" --argjson keys_optional "$keys_optional" --argjson tv_optional "$tv_optional" \
    --argjson play_remote_optional "$play_remote_optional" \
    --argjson installers_optional "$installers_optional" '
    def hex($n): type == "string" and test("^[0-9a-f]{"+($n|tostring)+"}$");
    def semver: type == "string" and test("^[0-9]+\\.[0-9]+\\.[0-9]+$");
    def has_any_tv:
      has("webos_version") or has("webos_ipk") or has("webos_ipk_sha256") or has("webos_store_ipk_sha256")
      or has("tizen_version") or has("tizen_tpk") or has("tizen_tpk_sha256") or has("tizen40_tpk") or has("tizen40_tpk_sha256");
    def has_any_installer:
      has("tizen_installer_version") or has("tizen_installer_linux_x64") or has("tizen_installer_linux_x64_sha256")
      or has("tizen_installer_osx_arm64") or has("tizen_installer_osx_arm64_sha256")
      or has("tizen_installer_win_x64") or has("tizen_installer_win_x64_sha256");
    .version == $version and (.commit|hex(40)) and .cert_sha256 == $signer
    and ((has("version_code") | not) or ((.version_code|type) == "number" and .version_code > 0 and (.version_code|floor) == .version_code))
    and (.apk_sha256|hex(64)) and ($legacy or
      ((.aab_sha256|hex(64)) and (.remote_shortcut_apk_sha256|hex(64))
       and .apk_sha256 != .remote_shortcut_apk_sha256))
    and (if $keys_optional and (has("remote_keys_apk_sha256") or has("remote_keys_aab_sha256") | not) then true
      else (.remote_keys_apk_sha256|hex(64)) and (.remote_keys_aab_sha256|hex(64))
        and .remote_keys_apk_sha256 != .apk_sha256 and .remote_keys_apk_sha256 != .remote_shortcut_apk_sha256
        and .remote_keys_aab_sha256 != .aab_sha256 end)
    and (if $play_remote_optional and (has("play_remote_aab_sha256") | not) then true
      else (.play_remote_aab_sha256|hex(64)) and .play_remote_aab_sha256 != .aab_sha256
        and .play_remote_aab_sha256 != .remote_keys_aab_sha256 end)
    and (if $tv_optional and (has_any_tv | not) then true
      else (.webos_version|semver)
        and .webos_ipk == ($herald_pkg + "_" + .webos_version + "_all.ipk")
        and (.webos_ipk_sha256|hex(64)) and (.webos_store_ipk_sha256|hex(64))
        and .webos_ipk_sha256 != .webos_store_ipk_sha256
        and (.tizen_version|semver)
        and .tizen_tpk == ("HeraldReceiver-" + .tizen_version + "-unsigned.tpk")
        and (.tizen_tpk_sha256|hex(64))
        and .tizen40_tpk == ("HeraldReceiver-" + .tizen_version + "-tizen40-unsigned.tpk")
        and (.tizen40_tpk_sha256|hex(64))
        and .tizen_tpk_sha256 != .tizen40_tpk_sha256 end)
    and (if $installers_optional and (has_any_installer | not) then true
      else (.tizen_installer_version|semver)
        and .tizen_installer_linux_x64 == ("herald-tizen-installer-" + .tizen_installer_version + "-linux-x64")
        and .tizen_installer_osx_arm64 == ("herald-tizen-installer-" + .tizen_installer_version + "-osx-arm64")
        and .tizen_installer_win_x64 == ("herald-tizen-installer-" + .tizen_installer_version + "-win-x64.exe")
        and (.tizen_installer_linux_x64_sha256|hex(64)) and (.tizen_installer_osx_arm64_sha256|hex(64))
        and (.tizen_installer_win_x64_sha256|hex(64))
        and ([.tizen_installer_linux_x64_sha256, .tizen_installer_osx_arm64_sha256, .tizen_installer_win_x64_sha256]
          | unique | length) == 3 end)' "$manifest" >/dev/null || die "invalid release record"
commit=$(jq -r .commit "$manifest")
editions=("$apk")
if [[ $legacy == false ]]; then editions+=("$shortcut"); fi
if jq -e 'has("remote_keys_apk_sha256")' "$manifest" >/dev/null; then editions+=("$remote_keys"); fi
tv_packages=()
webos_version='' webos_ipk='' tizen_version='' tizen_tpk='' tizen40_tpk=''
if jq -e 'has("webos_ipk")' "$manifest" >/dev/null; then
    webos_version=$(jq -r .webos_version "$manifest")
    webos_ipk=$(jq -r .webos_ipk "$manifest")
    tizen_version=$(jq -r .tizen_version "$manifest")
    tizen_tpk=$(jq -r .tizen_tpk "$manifest")
    tizen40_tpk=$(jq -r .tizen40_tpk "$manifest")
    tv_packages+=("$webos_ipk" "$tizen_tpk" "$tizen40_tpk")
fi
installer_version='' installer_linux='' installer_macos='' installer_windows=''
installer_packages=()
if jq -e 'has("tizen_installer_version")' "$manifest" >/dev/null; then
    installer_version=$(jq -r .tizen_installer_version "$manifest")
    installer_linux=$(jq -r .tizen_installer_linux_x64 "$manifest")
    installer_macos=$(jq -r .tizen_installer_osx_arm64 "$manifest")
    installer_windows=$(jq -r .tizen_installer_win_x64 "$manifest")
    installer_packages=("$installer_linux" "$installer_macos" "$installer_windows")
    # The desktop installers live beside the TV packages and are checked the same way.
    tv_packages+=("${installer_packages[@]}")
fi
apk_assets=("${editions[@]}")
for file in "${editions[@]}"; do apk_assets+=("$file.sha256"); done
tv_assets=("${tv_packages[@]}")
for file in "${tv_packages[@]}"; do tv_assets+=("$file.sha256"); done
assets=("${apk_assets[@]}" "${tv_assets[@]}")
# Homebrew Channel on LG TVs reads this manifest from releases/latest/download, so every release
# needs one. It is derived from the checked .ipk and has no digest in the release record.
# 0.11.8 and older were published without this step.
homebrew=''
if [[ -n $webos_ipk ]] && ! at_most 0 11 8; then
    homebrew=$herald_package.json
    assets+=("$homebrew")
fi
homebrew_manifest() {
    local out=$stage/homebrew releases=https://github.com/iwinties/herald/releases
    local short='Home Assistant alerts and cameras on LG webOS TV 22 and later. Preview.'
    rm -rf -- "$out"
    node webos/installer/homebrew-repo/generate_repo.mjs build --ipk "$1/$webos_ipk" \
        --ipk-url "$releases/download/$tag/$webos_ipk" \
        --icon-url https://raw.githubusercontent.com/iwinties/herald/main/custom_components/herald/brand/icon.png \
        --manifest-url "$releases/latest/download/$homebrew" --source-url https://github.com/iwinties/herald \
        --out-dir "$out" --root-required false --category utility --pool non-free --short-description "$short" \
        --full-description 'Herald shows notifications and live camera views from Home Assistant on compatible LG TVs. The webOS receiver is a preview. Installation alone does not enable startup at boot. The receiver is proprietary and offers optional paid features.' \
        > /dev/null || die "cannot create the Homebrew manifest"
}

check_file() {
    local dir=$1 file=$2 field=apk_sha256 expected
    if [[ $file == "$shortcut" ]]; then field=remote_shortcut_apk_sha256; fi
    if [[ $file == "$remote_keys" ]]; then field=remote_keys_apk_sha256; fi
    expected=$(jq -r --arg key "$field" '.[$key]' "$manifest")
    [[ $(digest "$dir/$file") == "$expected" ]] || die "APK digest mismatch: $file"
    [[ $(certificate "$dir/$file") == "$release_cert" ]] || die "unexpected signer: $file"
    write_sidecar "$expected" "$file" | cmp - "$dir/$file.sha256"
}
check_tv_package() {
    local dir=$1 file=$2 field='' expected
    if [[ $file == "$webos_ipk" ]]; then field=webos_ipk_sha256; fi
    if [[ $file == "$tizen_tpk" ]]; then field=tizen_tpk_sha256; fi
    if [[ $file == "$tizen40_tpk" ]]; then field=tizen40_tpk_sha256; fi
    if [[ $file == "$installer_linux" ]]; then field=tizen_installer_linux_x64_sha256; fi
    if [[ $file == "$installer_macos" ]]; then field=tizen_installer_osx_arm64_sha256; fi
    if [[ $file == "$installer_windows" ]]; then field=tizen_installer_win_x64_sha256; fi
    [[ -n $field ]] || die "unexpected TV package: $file"
    expected=$(jq -r --arg key "$field" '.[$key]' "$manifest")
    [[ $(digest "$dir/$file") == "$expected" ]] || die "package digest mismatch: $file"
    write_sidecar "$expected" "$file" | cmp - "$dir/$file.sha256"
}
remote_commit() {
    git ls-remote origin "refs/tags/$tag" "refs/tags/$tag^{}" | awk 'END {print $1}'
}
if [[ $1 != verify ]]; then
    [[ $(git rev-parse HEAD) == "$commit" ]] || die "candidate was built from a different commit"
    for file in "${apk_assets[@]}"; do cp "out/$file" "$stage/"; done
    for file in "${tv_assets[@]}"; do cp "$tv_dir/$file" "$stage/"; done
    for file in "${editions[@]}"; do check_file "$stage" "$file"; done
    for file in "${tv_packages[@]}"; do check_tv_package "$stage" "$file"; done
    if [[ -n $homebrew ]]; then
        homebrew_manifest "$stage"
        cp "$stage/homebrew/$homebrew" "$stage/$homebrew"
    fi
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
EOF
        setup="https://github.com/iwinties/herald/blob/$tag/docs/SETUP.md"
        if [[ -n $webos_ipk ]]; then
            cat >> "$stage/notes.md" <<EOF

**Smart TV receivers (Preview):** [LG webOS ($webos_version)]($downloads/$webos_ipk) · [Samsung Tizen 9.0+ ($tizen_version, unsigned)]($downloads/$tizen_tpk) · [Samsung Tizen 4.0–8.x ($tizen_version, unsigned)]($downloads/$tizen40_tpk)
EOF
        fi
        if [[ ${#installer_packages[@]} -gt 0 ]]; then
            cat >> "$stage/notes.md" <<EOF

**Samsung Tizen desktop installer ($installer_version):** [Linux x64]($downloads/$installer_linux) · [macOS Apple silicon]($downloads/$installer_macos) · [Windows x64]($downloads/$installer_windows). Each is one self-contained file with no .NET install needed: run it with \`serve\` and open http://127.0.0.1:8799 for the install wizard. The macOS file is not notarized, so run \`codesign --force --sign - <file>\` once first.
EOF
        fi
        # Route each platform to its own setup guide.
        guides="[Android TV and Fire TV]($setup#android-tv-and-fire-tv)"
        if [[ -n $webos_ipk || ${#installer_packages[@]} -gt 0 ]]; then
            guides+=" · [Samsung Tizen]($setup#samsung-tizen) · [LG webOS]($setup#lg-webos)"
        fi
        cat >> "$stage/notes.md" <<EOF

**Install and permissions:** $guides · [Changes in $version](https://github.com/iwinties/herald/blob/$tag/CHANGELOG.md)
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
for file in "${tv_packages[@]}"; do check_tv_package "$stage/download" "$file"; done
if [[ -n $homebrew ]]; then
    homebrew_manifest "$stage/download"
    cmp "$stage/homebrew/$homebrew" "$stage/download/$homebrew" || die "Homebrew manifest does not match $webos_ipk"
fi
[[ $(remote_commit) == "$commit" ]] || die "release tag changed"
if [[ $1 == publish && $draft == true ]]; then gh release edit "$tag" --draft=false; fi
echo "Verified ${assets[*]} at $commit"
