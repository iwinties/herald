#!/usr/bin/env bash
# Local release fixtures. Git uses a temporary bare repository; gh and apksigner are doubles.
# Covers the three APKs (Standard, Remote shortcut, Herald Remote Keys add-on), the three AABs, the
# LG webOS dual-profile IPKs (overlay public, store private), both unsigned Samsung Tizen
# TPKs (API 9.0 and API 4.0), and the three self-contained Samsung Tizen desktop installers
# (linux-x64, osx-arm64, win-x64.exe). A fixture APK holds lines signer, versionCode, versionName, edition,
# package; an AAB holds versionCode, versionName, label, package. First runs
# tests/release/installer-images.sh, then tests/release/accessibility-gate.sh, which needs Docker
# and the build image (built when missing).
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
bash "$root/tests/release/installer-images.sh"
# The accessibility service gate on its fixture APKs, with real Docker before the doubles below replace it.
bash "$root/tests/release/accessibility-gate.sh"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ALLOW_PROTOCOL=file
export FIXTURE_GH="$tmp/releases" DOCKER="$tmp/bin/docker"
mkdir -p "$tmp/bin" "$FIXTURE_GH" "$tmp/src/app" "$tmp/src/tools" \
    "$tmp/src/webos/receiver/packaging" "$tmp/src/tizen/receiver/tizen" "$tmp/src/tizen/receiver/tizen40" \
    "$tmp/src/tizen/installer/app"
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
printf '%s\n%s\n%s\n%s\n' "${FIXTURE_PLAY_REMOTE_CODE:-$aab_code}" "$version" "${FIXTURE_PLAY_REMOTE_LABEL:-play-remote-bundle}" \
    "${FIXTURE_PLAY_REMOTE_PACKAGE:-$herald}" > out/herald-play-remote.aab
printf '%s\n%s\nremote-keys-bundle\n%s\n' "${FIXTURE_KEYS_AAB_CODE:-$aab_code}" "$version" \
    "${FIXTURE_KEYS_AAB_PACKAGE:-$keys}" > out/herald-remote-keys.aab
STUB
cat > webos/receiver/packaging/appinfo.overlay.json <<'JSON'
{"id":"co.tbrkr.herald","version":"0.1.0"}
JSON
cat > webos/receiver/packaging/appinfo.store.json <<'JSON'
{"id":"co.tbrkr.herald","version":"0.1.0"}
JSON
cat > webos/receiver/build.sh <<'STUB'
#!/usr/bin/env bash
set -eu
mkdir -p out/webos
ver=$(jq -er '.version' webos/receiver/packaging/appinfo.overlay.json)
printf 'webos-overlay-%s\n' "$ver" > "out/webos/co.tbrkr.herald_${ver}_all.ipk"
if [[ -n ${FIXTURE_IDENTICAL_WEBOS:-} ]]; then
    cp "out/webos/co.tbrkr.herald_${ver}_all.ipk" "out/webos/co.tbrkr.herald-store_${ver}_all.ipk"
else
    printf 'webos-store-%s\n' "$ver" > "out/webos/co.tbrkr.herald-store_${ver}_all.ipk"
fi
STUB
mkdir -p webos/installer
printf '#!/usr/bin/env bash\n' > webos/installer/build.sh
cat > tizen/receiver/tizen/tizen-manifest.xml <<'XML'
<manifest package="co.tbrkr.herald" version="0.3.0" api-version="9.0"/>
XML
cat > tizen/receiver/tizen40/tizen-manifest.xml <<'XML'
<manifest package="co.tbrkr.herald" version="0.3.0" api-version="4.0"/>
XML
cat > tizen/receiver/build.sh <<'STUB'
#!/usr/bin/env bash
set -eu
mkdir -p out/tizen
ver=$(sed -n 's/.*<manifest[^>]* version="\([^"]*\)".*/\1/p' tizen/receiver/tizen/tizen-manifest.xml | head -n 1)
printf 'tizen-api9-%s\n' "$ver" > out/tizen/HeraldReceiver-unsigned.tpk
if [[ -n ${FIXTURE_IDENTICAL_TIZEN:-} ]]; then
    cp out/tizen/HeraldReceiver-unsigned.tpk out/tizen/HeraldReceiver-tizen40-unsigned.tpk
else
    printf 'tizen-api4-%s\n' "$ver" > out/tizen/HeraldReceiver-tizen40-unsigned.tpk
fi
STUB
cat > tizen/installer/app/Herald.TizenInstaller.csproj <<'XML'
<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><Version>0.1.0</Version></PropertyGroup></Project>
XML
cat > tizen/installer/build.sh <<'STUB'
#!/usr/bin/env bash
set -eu
[[ $# == 1 && $1 == --release-binaries ]]
mkdir -p out/tizen-installer
ver=$(sed -n 's:.*<Version>\([^<]*\)</Version>.*:\1:p' tizen/installer/app/Herald.TizenInstaller.csproj)
for rid in linux-x64 osx-arm64 win-x64.exe; do
    if [[ -n ${FIXTURE_IDENTICAL_INSTALLER:-} ]]; then
        printf 'tizen-installer-%s\n' "$ver" > "out/tizen-installer/herald-tizen-installer-$ver-$rid"
    else
        printf 'tizen-installer-%s-%s\n' "$ver" "$rid" > "out/tizen-installer/herald-tizen-installer-$ver-$rid"
    fi
done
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
chmod +x tools/build.sh webos/receiver/build.sh tizen/receiver/build.sh tizen/installer/build.sh "$tmp/bin/"*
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
    play_remote_aab=herald-$version-play-remote.aab
    aab=herald-$version.aab
    manifest=out/herald-$version.release.json
    tv_dir=out/herald-$version-tv
    webos_ipk=co.tbrkr.herald_0.1.0_all.ipk
    webos_store_ipk=co.tbrkr.herald-store_0.1.0_all.ipk
    tizen_tpk=HeraldReceiver-0.3.0-unsigned.tpk
    tizen40_tpk=HeraldReceiver-0.3.0-tizen40-unsigned.tpk
    installer_linux=herald-tizen-installer-0.1.0-linux-x64
    installer_macos=herald-tizen-installer-0.1.0-osx-arm64
    installer_windows=herald-tizen-installer-0.1.0-win-x64.exe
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
    mkdir -p custom_components/herald tests addon/remote-keys webos/installer herald_tizen_installer herald_webos_installer
    echo '{"version":"0.5.9"}' > custom_components/herald/manifest.json
    touch tests/fixture addon/remote-keys/fixture
    # Each installer: what its image copies, its version, and the add-on with its byte-identical copy.
    mkdir -p webos/installer/app
    echo '{"version":"0.1.0"}' > webos/installer/package.json
    echo 'const string AppVersion = "0.1.0";' > tizen/installer/app/CliCommandRouter.cs
    printf 'FROM base\nCOPY package.json ./\nCOPY app/ ./app/\n' > webos/installer/Dockerfile
    printf 'FROM base AS build\nCOPY app/ app/\nFROM base\nCOPY --from=build /out/ /app/\n' > tizen/installer/Dockerfile
    for platform in tizen webos; do
        echo fixture > $platform/installer/app/fixture
        echo fixture > $platform/installer/README.md
        echo 'version: "0.1.0"' > herald_${platform}_installer/config.yaml
        echo "ARG APP_IMAGE=ghcr.io/iwinties/herald-$platform-installer:0.1.0" > herald_${platform}_installer/Dockerfile
        mkdir -p $platform/installer/ha-addon
        cp -r herald_${platform}_installer $platform/installer/ha-addon/
    done
    printf 'name: "Herald Add-ons"\n' > repository.yaml
    # The webOS installer names Luna bus services; that is not receiver code and must export.
    # Symbol literals here are split with '' so this public script does not trip the guard itself.
    echo 'const LIST_APPS = "luna://com.webos''.service.applicationmanager/dev/listApps";' > webos/installer/luna.mjs
    printf 'tools/export-public.sh\ntools/public-denylist.txt\n.public-exclude\ntizen/receiver/\nwebos/receiver/\n' > .public-exclude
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
    [[ ! -e $manifest && ! -e out/$apk && ! -e out/$remote_keys && ! -e out/$remote_keys_aab && ! -e out/$play_remote_aab
        && ! -e $tv_dir ]]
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
# The second Google Play bundle: another version code, another app, or the first bundle again.
reject env FIXTURE_PLAY_REMOTE_CODE=24 "$run" build
grep -q "version mismatch: $play_remote_aab" "$tmp/refusal"
reject env FIXTURE_PLAY_REMOTE_PACKAGE=co.tbrkr.herald.remote "$run" build
grep -q "unexpected package: $play_remote_aab" "$tmp/refusal"
reject env FIXTURE_PLAY_REMOTE_LABEL=bundle "$run" build
grep -q 'identical Google Play bundles' "$tmp/refusal"
no_candidate
# Smart-TV receiver build guards: identical profiles/editions and version drift fail closed.
reject env FIXTURE_IDENTICAL_WEBOS=1 "$run" build
grep -q 'identical webOS IPK profiles' "$tmp/refusal"
no_candidate
reject env FIXTURE_IDENTICAL_TIZEN=1 "$run" build
grep -q 'identical Tizen TPK editions' "$tmp/refusal"
no_candidate
reject env FIXTURE_IDENTICAL_INSTALLER=1 "$run" build
grep -q 'identical Tizen installer binaries' "$tmp/refusal"
no_candidate
sed -i 's:<Version>0.1.0</Version>:<Version>next</Version>:' tizen/installer/app/Herald.TizenInstaller.csproj
git commit -qam "Fixture invalid Tizen installer version"
reject "$run" build
grep -q 'invalid Tizen installer version' "$tmp/refusal"
no_candidate
git reset -q --hard HEAD~1
cp webos/receiver/packaging/appinfo.store.json "$tmp/appinfo.store.json"
echo '{"id":"co.tbrkr.herald","version":"0.1.1"}' > webos/receiver/packaging/appinfo.store.json
git commit -qam "Fixture mismatched webOS store version"
reject "$run" build
grep -q 'webOS overlay and store versions differ' "$tmp/refusal"
no_candidate
git reset -q --hard HEAD~1
cp tizen/receiver/tizen40/tizen-manifest.xml "$tmp/tizen40-manifest.xml"
echo '<manifest package="co.tbrkr.herald" version="0.3.1" api-version="4.0"/>' > tizen/receiver/tizen40/tizen-manifest.xml
git commit -qam "Fixture mismatched Tizen 4.0 version"
reject "$run" build
grep -q 'Tizen 9.0 and 4.0 versions differ' "$tmp/refusal"
no_candidate
git reset -q --hard HEAD~1
"$run" build
jq -e '.version_code == 23 and (.version_code | type == "number")' "$manifest" >/dev/null
jq -e --arg keys "$(sha256sum "out/$remote_keys" | cut -d ' ' -f 1)" \
    --arg keys_aab "$(sha256sum "out/$remote_keys_aab" | cut -d ' ' -f 1)" \
    --arg play_remote "$(sha256sum "out/$play_remote_aab" | cut -d ' ' -f 1)" \
    --arg webos_sha "$(sha256sum "$tv_dir/$webos_ipk" | cut -d ' ' -f 1)" \
    --arg webos_store_sha "$(sha256sum "$tv_dir/$webos_store_ipk" | cut -d ' ' -f 1)" \
    --arg tizen_sha "$(sha256sum "$tv_dir/$tizen_tpk" | cut -d ' ' -f 1)" \
    --arg tizen40_sha "$(sha256sum "$tv_dir/$tizen40_tpk" | cut -d ' ' -f 1)" '
    .remote_keys_apk_sha256 == $keys and .remote_keys_aab_sha256 == $keys_aab
    and ([.apk_sha256, .remote_shortcut_apk_sha256, .remote_keys_apk_sha256] | unique | length) == 3
    and .play_remote_aab_sha256 == $play_remote
    and ([.aab_sha256, .play_remote_aab_sha256, .remote_keys_aab_sha256] | unique | length) == 3
    and .webos_version == "0.1.0" and .webos_ipk == "co.tbrkr.herald_0.1.0_all.ipk"
    and .webos_ipk_sha256 == $webos_sha and .webos_store_ipk_sha256 == $webos_store_sha
    and .webos_ipk_sha256 != .webos_store_ipk_sha256
    and .tizen_version == "0.3.0"
    and .tizen_tpk == "HeraldReceiver-0.3.0-unsigned.tpk" and .tizen_tpk_sha256 == $tizen_sha
    and .tizen40_tpk == "HeraldReceiver-0.3.0-tizen40-unsigned.tpk" and .tizen40_tpk_sha256 == $tizen40_sha
    and .tizen_tpk_sha256 != .tizen40_tpk_sha256' "$manifest" >/dev/null
jq -e --arg linux_sha "$(sha256sum "$tv_dir/$installer_linux" | cut -d ' ' -f 1)" \
    --arg macos_sha "$(sha256sum "$tv_dir/$installer_macos" | cut -d ' ' -f 1)" \
    --arg windows_sha "$(sha256sum "$tv_dir/$installer_windows" | cut -d ' ' -f 1)" '
    .tizen_installer_version == "0.1.0"
    and .tizen_installer_linux_x64 == "herald-tizen-installer-0.1.0-linux-x64" and .tizen_installer_linux_x64_sha256 == $linux_sha
    and .tizen_installer_osx_arm64 == "herald-tizen-installer-0.1.0-osx-arm64" and .tizen_installer_osx_arm64_sha256 == $macos_sha
    and .tizen_installer_win_x64 == "herald-tizen-installer-0.1.0-win-x64.exe" and .tizen_installer_win_x64_sha256 == $windows_sha
    and ([$linux_sha, $macos_sha, $windows_sha] | unique | length) == 3' "$manifest" >/dev/null
[[ $(cat "out/$remote_keys.sha256") == "$(sha256sum "out/$remote_keys" | cut -d ' ' -f 1)  $remote_keys" ]]
[[ ! -e out/$remote_keys_aab.sha256 && ! -e out/$play_remote_aab.sha256 ]]
for tv_file in "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_macos" "$installer_windows"; do
    [[ $(cat "$tv_dir/$tv_file.sha256") == "$(sha256sum "$tv_dir/$tv_file" | cut -d ' ' -f 1)  $tv_file" ]]
done
[[ ! -e $tv_dir/$webos_store_ipk.sha256 ]]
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
for tv_file in "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_macos" "$installer_windows"; do
    cp "$tv_dir/$tv_file" "$tmp/original"
    echo tampered > "$tv_dir/$tv_file"
    reject "$run" check-candidate
    grep -q "package digest mismatch: $tv_file" "$tmp/refusal"
    cp "$tmp/original" "$tv_dir/$tv_file"
done
mv "out/$shortcut.sha256" "$tmp/sidecar"
reject "$run" publish
[[ ! -e $FIXTURE_GH/$tag ]]
mv "$tmp/sidecar" "out/$shortcut.sha256"
mv "out/$remote_keys.sha256" "$tmp/sidecar"
reject "$run" publish
[[ ! -e $FIXTURE_GH/$tag ]]
mv "$tmp/sidecar" "out/$remote_keys.sha256"
for tv_file in "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_windows"; do
    mv "$tv_dir/$tv_file.sha256" "$tmp/sidecar"
    reject "$run" publish
    [[ ! -e $FIXTURE_GH/$tag ]]
    mv "$tmp/sidecar" "$tv_dir/$tv_file.sha256"
done
jq '.remote_shortcut_apk_sha256 = ("a"*64)' "$tmp/record" > "$manifest"
reject "$run" check-candidate
jq 'del(.remote_shortcut_apk_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
# A candidate always records both add-on digests and all smart-TV receiver fields; partial records fail.
for filter in 'del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)' 'del(.remote_keys_aab_sha256)' \
        'del(.remote_keys_apk_sha256)' '.remote_keys_apk_sha256 = "zz"' '.remote_keys_apk_sha256 = .apk_sha256' \
        '.remote_keys_aab_sha256 = .aab_sha256' '.remote_keys_aab_sha256 = ("A"*64)' \
        'del(.webos_version, .webos_ipk, .webos_ipk_sha256, .webos_store_ipk_sha256, .tizen_version, .tizen_tpk, .tizen_tpk_sha256, .tizen40_tpk, .tizen40_tpk_sha256)' \
        'del(.webos_store_ipk_sha256)' 'del(.tizen40_tpk_sha256)' \
        '.webos_ipk = "wrong.ipk"' '.webos_ipk_sha256 = .webos_store_ipk_sha256' \
        '.tizen_tpk = "HeraldReceiver-unsigned.tpk"' '.tizen_tpk_sha256 = .tizen40_tpk_sha256' \
        'del(.tizen_installer_version, .tizen_installer_linux_x64, .tizen_installer_linux_x64_sha256, .tizen_installer_osx_arm64, .tizen_installer_osx_arm64_sha256, .tizen_installer_win_x64, .tizen_installer_win_x64_sha256)' \
        'del(.tizen_installer_win_x64_sha256)' '.tizen_installer_linux_x64 = "herald-tizen-installer-linux-x64"' \
        '.tizen_installer_win_x64 = "herald-tizen-installer-0.1.0-win-x64"' \
        '.tizen_installer_osx_arm64_sha256 = .tizen_installer_linux_x64_sha256'; do
    jq "$filter" "$tmp/record" > "$manifest"
    reject "$run" check-candidate
    grep -q 'invalid release record' "$tmp/refusal"
done
for filter in 'del(.remote_keys_aab_sha256)' 'del(.remote_keys_apk_sha256)' '.remote_keys_apk_sha256 = "zz"' \
        'del(.webos_store_ipk_sha256)' 'del(.tizen40_tpk_sha256)' 'del(.tizen_installer_osx_arm64_sha256)'; do
    jq "$filter" "$tmp/record" > "$manifest"
    reject "$run" verify
    grep -q 'invalid release record' "$tmp/refusal"
done
cp "$tmp/record" "$manifest"

if [[ -x tools/export-public.sh ]]; then
    mkdir -p "$tmp/iwinties"
    git init -q --bare -b main "$tmp/iwinties/herald.git"
    # The public history starts with an earlier export, made under the export's own identity.
    public_email=$(sed -n 's/^public_email=//p' tools/export-public.sh)
    git push -q "$tmp/iwinties/herald.git" \
        "$(GIT_COMMITTER_EMAIL=$public_email git commit-tree 'HEAD^{tree}' -m "Herald 0.5.8"):refs/heads/main"
    git clone -q "$tmp/iwinties/herald.git" "$tmp/public"
    tools/export-public.sh "$tmp/public" --release
    for file in "$apk" "$shortcut" "$remote_keys" "$apk.sha256" "$shortcut.sha256" "$remote_keys.sha256"; do
        cmp "out/$file" "$tmp/public/out/$file"
    done
    for file in "$webos_ipk" "$webos_ipk.sha256" "$tizen_tpk" "$tizen_tpk.sha256" "$tizen40_tpk" "$tizen40_tpk.sha256" \
            "$installer_linux" "$installer_linux.sha256" "$installer_macos" "$installer_macos.sha256" \
            "$installer_windows" "$installer_windows.sha256"; do
        cmp "$tv_dir/$file" "$tmp/public/$tv_dir/$file"
    done
    # The AABs, the webOS store IPK, and the webos/receiver and tizen/receiver trees stay private;
    # digests remain in the record. The sideload installers and the add-on repository are public.
    if compgen -G "$tmp/public/out/*.aab" > /dev/null; then echo "an AAB was exported" >&2; exit 1; fi
    if [[ -e $tmp/public/$tv_dir/$webos_store_ipk ]]; then echo "webOS store IPK was exported" >&2; exit 1; fi
    [[ -z $(git -C "$tmp/public" ls-files tizen/receiver webos/receiver) ]]
    [[ ! -e $tmp/public/tizen/receiver && ! -e $tmp/public/webos/receiver ]]
    [[ $(git -C "$tmp/public" ls-files tizen webos herald_tizen_installer herald_webos_installer repository.yaml) == \
        $(git ls-files tizen/installer webos/installer herald_tizen_installer herald_webos_installer repository.yaml) ]]
    (cd "$tmp/public" && tools/release.sh check-candidate)
    [[ $(git -C "$tmp/public" ls-files addon) == addon/remote-keys/fixture ]]
    public_commit=$(git -C "$tmp/public" rev-parse HEAD)
    jq -e --arg commit "$public_commit" --slurpfile private "$manifest" \
        '.commit == $commit and del(.commit) == ($private[0]|del(.commit))
         and (.aab_sha256|length) == 64 and (.remote_keys_aab_sha256|length) == 64
         and (.play_remote_aab_sha256|length) == 64
         and (.webos_store_ipk_sha256|length) == 64 and (.tizen_installer_win_x64_sha256|length) == 64' \
        "$tmp/public/$manifest" >/dev/null
    rm "out/$apk.sha256"
    reject tools/export-public.sh "$tmp/public" --release
    cp "$tmp/public/out/$apk.sha256" out/
    mv "out/$remote_keys.sha256" "$tmp/sidecar"
    reject tools/export-public.sh "$tmp/public" --release
    mv "$tmp/sidecar" "out/$remote_keys.sha256"
    mv "$tv_dir/$webos_ipk.sha256" "$tmp/sidecar"
    reject tools/export-public.sh "$tmp/public" --release
    mv "$tmp/sidecar" "$tv_dir/$webos_ipk.sha256"
    mv "$tv_dir/$tizen40_tpk.sha256" "$tmp/sidecar"
    reject tools/export-public.sh "$tmp/public" --release
    mv "$tmp/sidecar" "$tv_dir/$tizen40_tpk.sha256"
    mv "$tv_dir/$installer_macos.sha256" "$tmp/sidecar"
    reject tools/export-public.sh "$tmp/public" --release
    mv "$tmp/sidecar" "$tv_dir/$installer_macos.sha256"
    # The add-on tree must reach the public repository exactly as built.
    git -C "$tmp/public" push -q origin HEAD:main
    echo addon/remote-keys/fixture >> .public-exclude
    git commit -qam "Fixture private add-on file"
    reject tools/export-public.sh "$tmp/public"
    grep -q 'addon differs between the export and HEAD' "$tmp/refusal"
    git reset -q --hard HEAD~1
    # So must the sideload installers and the Home Assistant add-on repository.
    for dir in tizen/installer webos/installer herald_tizen_installer herald_webos_installer; do
        git ls-files "$dir" | head -n 1 >> .public-exclude
        git commit -qam "Fixture private $dir file"
        reject tools/export-public.sh "$tmp/public"
        grep -qF "$dir differs between the export and HEAD" "$tmp/refusal"
        git reset -q --hard HEAD~1
    done
    # Receiver trees and packages stay private even when an exclusion goes missing.
    sed -i '/^webos\/receiver\/$/d' .public-exclude
    git commit -qam "Fixture missing receiver exclusion"
    reject tools/export-public.sh "$tmp/public"
    grep -q 'Private receiver source or package in export.' "$tmp/refusal"
    git reset -q --hard HEAD~1
    for leak in tizen/installer/Leak.tpk webos/installer/appinfo.overlay.json; do
        echo fixture > "$leak"
        git add "$leak" && git commit -qm "Fixture receiver package $leak"
        reject tools/export-public.sh "$tmp/public"
        grep -q 'Private receiver source or package in export.' "$tmp/refusal"
        git reset -q --hard HEAD~1
    done
    # Receiver symbols are refused in the public installers; only Luna service names are exempt there.
    for leak in 'tizen/installer/Leak.cs:using Tizen''.Applications;' \
            'webos/installer/leak.mjs:webOS''.service.request("luna://com.webos''.service.tv.systemproperty", {});' \
            'tizen/installer/leak.mjs:const id = "luna://com.webos''.service.applicationmanager";'; do
        file=${leak%%:*}
        printf '%s\n' "${leak#*:}" > "$file"
        git add "$file" && git commit -qm "Fixture receiver symbol $file"
        reject tools/export-public.sh "$tmp/public"
        grep -q 'Private receiver implementation in export.' "$tmp/refusal"
        git reset -q --hard HEAD~1
    done
    [[ $(git -C "$tmp/public" status --porcelain --untracked-files=no) == '' ]]

    # A pull request merged on the public repository blocks every export until it is ported with -x.
    # Then it stays, with its author, and the export adds only what is new here.
    published=$(git -C "$tmp/public" rev-parse origin/main)
    base=$(git rev-parse HEAD)
    git -C "$tmp/public" reset -q --hard origin/main
    echo contribution > "$tmp/public/tests/contribution"
    git -C "$tmp/public" add tests/contribution
    git -C "$tmp/public" -c user.name=contributor -c user.email=contributor@example.invalid commit -qm "Contribution (#1)"
    git -C "$tmp/public" push -q origin HEAD:main
    contribution=$(git -C "$tmp/public" rev-parse HEAD)
    for mode in '' --release --webos-installer --tizen-installer; do
        reject tools/export-public.sh "$tmp/public" ${mode:+"$mode"}
        grep -qF "$contribution Contribution (#1)" "$tmp/refusal" || { cat "$tmp/refusal" >&2; exit 1; }
        [[ $(git -C "$tmp/public" rev-parse HEAD) == "$contribution" ]]
    done
    git fetch -q "$tmp/public" main
    git cherry-pick FETCH_HEAD > /dev/null
    reject tools/export-public.sh "$tmp/public"
    git reset -q --hard "$base"
    git cherry-pick -x FETCH_HEAD > /dev/null
    [[ $(git log -1 --format=%ae) == contributor@example.invalid ]]
    echo later > tests/later && git add tests/later && git commit -qm "Fixture later change"
    tools/export-public.sh "$tmp/public" > /dev/null
    [[ $(git -C "$tmp/public" diff --name-only origin/main HEAD) == tests/later ]]
    git reset -q --hard "$base"
    git -C "$tmp/public" reset -q --hard "$published"
    git -C "$tmp/public" push -qf origin HEAD:main

    # Installer-only exports: one installer with a new version, its add-on and the guides.
    change() { echo "$1" >> "$2"; }
    bump() {
        sed -i 's/0\.1\.0/0.1.1/' {,"$1"/installer/ha-addon/}herald_"$1"_installer/{config.yaml,Dockerfile}
        case $1 in
            webos) sed -i 's/0\.1\.0/0.1.1/' webos/installer/package.json ;;
            tizen) sed -i 's/0\.1\.0/0.1.1/' tizen/installer/app/Herald.TizenInstaller.csproj tizen/installer/app/CliCommandRouter.cs ;;
        esac
    }
    commit() { git add -A && git commit -qm "Fixture installer change"; }
    restart() { git reset -q --hard "$base"; git -C "$tmp/public" reset -q --hard origin/main; }
    refused() { # <message> <export mode, if any>
        commit
        reject tools/export-public.sh "$tmp/public" ${2:+"$2"}
        grep -qF "$1" "$tmp/refusal" || { cat "$tmp/refusal" >&2; exit 1; }
        restart
    }
    reject tools/export-public.sh "$tmp/public" --other-installer
    for platform in webos tizen; do
        mode=--$platform-installer
        other=--$([[ $platform == webos ]] && echo tizen || echo webos)-installer
        reject tools/export-public.sh "$tmp/public" "$mode"
        grep -q 'installer version must increase' "$tmp/refusal"
        # A changed image that keeps its published version is refused in every mode. A README is not in the image.
        change new $platform/installer/app/fixture
        refused "the $platform installer image changed since 0.1.0; raise the installer version"
        change new $platform/installer/app/fixture
        refused 'installer version must increase' "$mode"
        change new $platform/installer/README.md
        commit
        tools/export-public.sh "$tmp/public" > /dev/null
        [[ $(git -C "$tmp/public" log -1 --format=%s) == 'Herald 0.5.9' ]]
        restart
        # The new version must be higher and the same everywhere.
        bump $platform
        sed -i 's/0\.1\.1/0.0.9/' $(git diff --name-only)
        refused 'installer version must increase' "$mode"
        bump $platform
        git checkout -q herald_${platform}_installer $platform/installer/ha-addon
        refused 'installer version mismatch' "$mode"
        # A full export refuses the same: its images are built only after the push.
        change new $platform/installer/ha-addon/herald_${platform}_installer/config.yaml
        refused 'add-on copies differ'
        bump $platform
        sed -i 's/0\.1\.1/0.1.0/' {,$platform/installer/ha-addon/}herald_${platform}_installer/Dockerfile
        refused 'installer version mismatch'
        bump $platform
        change new herald_${platform}_installer/config.yaml
        refused 'add-on copies differ' "$mode"
        # Nothing else may travel with it, and the other installer keeps its own mode.
        for path in tests/fixture custom_components/herald/manifest.json CHANGELOG.md repository.yaml; do
            bump $platform
            change ' ' "$path"
            refused 'unrelated public changes' "$mode"
        done
        bump $platform
        refused 'installer version must increase' "$other"
        bump webos
        bump tizen
        refused 'unrelated public changes' "$mode"
        bump $platform
        change new $platform/installer/app/fixture
        mkdir -p docs
        change new docs/SETUP.md
        commit
        tools/export-public.sh "$tmp/public" "$mode" > /dev/null
        [[ $(git -C "$tmp/public" log -1 --format=%s) == "Herald "*" installer 0.1.1" ]]
        [[ $(git -C "$tmp/public" rev-list --count origin/main..HEAD) == 1 ]]
        [[ -z $(git -C "$tmp/public" diff --name-only origin/main HEAD -- . ":!$platform/installer" \
            ":!herald_${platform}_installer" ':!docs/SETUP.md') ]]
        cmp $platform/installer/app/fixture "$tmp/public/$platform/installer/app/fixture"
        restart
    done
    bump tizen
    sed -i 's/0\.1\.1/0.1.0/' tizen/installer/app/CliCommandRouter.cs
    refused 'installer version mismatch' --tizen-installer
fi

reject env INTERRUPT_UPLOAD="$shortcut" "$run" publish
remote=$FIXTURE_GH/$tag
[[ $(head -1 "$remote/notes.md") == "Try Design Studio first" ]]
grep -Fq "/$tag/$apk)" "$remote/notes.md"
grep -Fq "/$tag/$shortcut)" "$remote/notes.md"
grep -Fq "/$tag/$remote_keys)" "$remote/notes.md"
grep -Fq "/$tag/$webos_ipk)" "$remote/notes.md"
grep -Fq "/$tag/$tizen_tpk)" "$remote/notes.md"
grep -Fq "/$tag/$tizen40_tpk)" "$remote/notes.md"
grep -Fq "/$tag/$installer_linux)" "$remote/notes.md"
grep -Fq "/$tag/$installer_macos)" "$remote/notes.md"
grep -Fq "/$tag/$installer_windows)" "$remote/notes.md"
# Each platform links to its own setup guide.
for anchor in android-tv-and-fire-tv samsung-tizen lg-webos; do
    grep -Fq "/blob/$tag/docs/SETUP.md#$anchor)" "$remote/notes.md"
done
if grep -Eq 'Older release text|Private fixture remainder|<!--|sideload-the-tv-app' "$remote/notes.md"; then exit 1; fi
echo 'Retain this draft edit' >> "$remote/notes.md"
[[ $(cat "$remote/state") == draft && -f $remote/assets/$apk && ! -e $remote/assets/$shortcut ]]
echo conflict > "$remote/assets/$apk"
reject "$run" publish
[[ $(cat "$remote/state") == draft && $(cat "$remote/assets/$apk") == conflict ]]
cp "out/$apk" "$remote/assets/$apk"
# An upload interrupted at the add-on or a TV receiver package keeps the draft; the next publish finishes it.
reject env INTERRUPT_UPLOAD="$remote_keys" "$run" publish
[[ $(cat "$remote/state") == draft && -f $remote/assets/$shortcut && ! -e $remote/assets/$remote_keys ]]
reject env INTERRUPT_UPLOAD="$tizen40_tpk" "$run" publish
[[ $(cat "$remote/state") == draft && -f $remote/assets/$webos_ipk && -f $remote/assets/$tizen_tpk && ! -e $remote/assets/$tizen40_tpk ]]
reject env INTERRUPT_UPLOAD="$installer_macos" "$run" publish
[[ $(cat "$remote/state") == draft && -f $remote/assets/$installer_linux && ! -e $remote/assets/$installer_macos ]]
"$run" publish
[[ $(cat "$remote/state") == public ]]
for file in "$remote_keys" "$remote_keys.sha256"; do cmp "out/$file" "$remote/assets/$file"; done
for file in "$webos_ipk" "$webos_ipk.sha256" "$tizen_tpk" "$tizen_tpk.sha256" "$tizen40_tpk" "$tizen40_tpk.sha256" \
        "$installer_linux" "$installer_linux.sha256" "$installer_macos" "$installer_macos.sha256" \
        "$installer_windows" "$installer_windows.sha256"; do
    cmp "$tv_dir/$file" "$remote/assets/$file"
done
[[ ! -e $remote/assets/$remote_keys_aab && ! -e $remote/assets/$aab && ! -e $remote/assets/$play_remote_aab ]]
[[ ! -e $remote/assets/$webos_store_ipk ]]
grep -q 'Retain this draft edit' "$remote/notes.md"
"$run" publish
"$run" verify > "$tmp/verified"
grep -Fq "$remote_keys.sha256" "$tmp/verified"
grep -Fq "$webos_ipk.sha256" "$tmp/verified"
grep -Fq "$tizen_tpk.sha256" "$tmp/verified"
grep -Fq "$tizen40_tpk.sha256" "$tmp/verified"
grep -Fq "$installer_linux.sha256" "$tmp/verified"
grep -Fq "$installer_windows.sha256" "$tmp/verified"
# Verifying 0.5.9 (before the add-on) also accepts a record without both add-on digests.
jq 'del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)' "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$remote_keys" "$tmp/verified"; then exit 1; fi
cp "$tmp/record" "$manifest"
# A changed or missing add-on or smart-TV asset on the published release is refused.
for pub_file in "$remote_keys" "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_windows"; do
    cp "$remote/assets/$pub_file" "$tmp/original"
    echo changed > "$remote/assets/$pub_file"
    reject "$run" verify
    reject "$run" publish
    cp "$tmp/original" "$remote/assets/$pub_file"
    mv "$remote/assets/$pub_file" "$tmp/original"
    reject "$run" verify
    reject "$run" publish
    grep -q "published release is missing $pub_file" "$tmp/refusal"
    mv "$tmp/original" "$remote/assets/$pub_file"
    cp "$remote/assets/$pub_file.sha256" "$tmp/original_sha"
    echo bad > "$remote/assets/$pub_file.sha256"
    reject "$run" verify
    cp "$tmp/original_sha" "$remote/assets/$pub_file.sha256"
done
"$run" verify
echo bad > "$remote/assets/$apk.sha256"
reject "$run" verify
reject "$run" publish
[[ $(cat "$remote/assets/$apk.sha256") == bad ]]
rm "$remote/assets/$shortcut.sha256"
reject "$run" publish
[[ ! -e $remote/assets/$shortcut.sha256 ]]

# New version without its own notes gets the edition and smart-TV receiver links only.
set_version 0.5.10
"$run" build
"$run" publish
grep -Fq "/$tag/$apk)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/$tag/$remote_keys)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/$tag/$webos_ipk)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/$tag/$tizen_tpk)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/$tag/$tizen40_tpk)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/$tag/$installer_macos)" "$FIXTURE_GH/$tag/notes.md"
grep -Fq "/blob/$tag/docs/SETUP.md#samsung-tizen)" "$FIXTURE_GH/$tag/notes.md"
if grep -Eq 'Try Design Studio first|Older release text' "$FIXTURE_GH/$tag/notes.md"; then exit 1; fi

without_tv='del(.webos_version, .webos_ipk, .webos_ipk_sha256, .webos_store_ipk_sha256, .tizen_version, .tizen_tpk, .tizen_tpk_sha256, .tizen40_tpk, .tizen40_tpk_sha256)'
without_installers='del(.tizen_installer_version, .tizen_installer_linux_x64, .tizen_installer_linux_x64_sha256, .tizen_installer_osx_arm64, .tizen_installer_osx_arm64_sha256, .tizen_installer_win_x64, .tizen_installer_win_x64_sha256)'
set_version 0.5.8
"$run" build
jq "del(.remote_shortcut_apk_sha256, .version_code, .remote_keys_apk_sha256, .remote_keys_aab_sha256) | $without_tv | $without_installers" \
    "$manifest" > "$tmp/legacy"
cp "$tmp/legacy" "$manifest"
git push -q origin "HEAD:refs/tags/$tag"
mkdir -p "$FIXTURE_GH/$tag/assets"
cp "out/$apk" "out/$apk.sha256" "$FIXTURE_GH/$tag/assets/"
"$run" verify

# Version tuples are numeric: 0.9.0 and older may lack add-on digests when verified; 0.9.4 and
# older may lack smart-TV receiver digests when verified; 0.9.5 and 0.10.0 require both.
published() {
    set_version "$1"
    "$run" build
    cp "$manifest" "$tmp/record"
    git push -q origin "HEAD:refs/tags/$tag"
    mkdir -p "$FIXTURE_GH/$tag/assets"
    echo public > "$FIXTURE_GH/$tag/state"
    for file in "$apk" "$shortcut" "$remote_keys"; do cp "out/$file" "out/$file.sha256" "$FIXTURE_GH/$tag/assets/"; done
    for file in "$webos_ipk" "$tizen_tpk" "$tizen40_tpk" "$installer_linux" "$installer_macos" "$installer_windows"; do
        cp "$tv_dir/$file" "$tv_dir/$file.sha256" "$FIXTURE_GH/$tag/assets/"
    done
}
without_keys='del(.remote_keys_apk_sha256, .remote_keys_aab_sha256)'
published 0.9.0
"$run" verify > "$tmp/verified"
grep -Fq "$remote_keys.sha256" "$tmp/verified"
jq "$without_keys | $without_tv" "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$remote_keys" "$tmp/verified"; then exit 1; fi
if grep -Fq "$webos_ipk" "$tmp/verified"; then exit 1; fi
jq 'del(.remote_keys_aab_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
grep -q 'invalid release record' "$tmp/refusal"
jq "$without_keys" "$tmp/record" > "$manifest"
reject "$run" check-candidate
grep -q 'invalid release record' "$tmp/refusal"
published 0.9.4
"$run" verify > "$tmp/verified"
grep -Fq "$webos_ipk.sha256" "$tmp/verified"
grep -Fq "$tizen40_tpk.sha256" "$tmp/verified"
jq "$without_tv" "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$webos_ipk" "$tmp/verified" || grep -Fq "$tizen_tpk" "$tmp/verified"; then exit 1; fi
jq 'del(.tizen40_tpk_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
grep -q 'invalid release record' "$tmp/refusal"
jq "$without_tv" "$tmp/record" > "$manifest"
reject "$run" check-candidate
grep -q 'invalid release record' "$tmp/refusal"
# The desktop installers follow the same rule: 0.9.4 may lack all of them when verified, never some.
grep -Fq "$installer_macos.sha256" "$tmp/verified"
jq "$without_installers" "$tmp/record" > "$manifest"
"$run" verify > "$tmp/verified"
if grep -Fq "$installer_linux" "$tmp/verified"; then exit 1; fi
grep -Fq "$tizen_tpk.sha256" "$tmp/verified"
jq "$without_tv | $without_installers" "$tmp/record" > "$manifest"
"$run" verify
jq 'del(.tizen_installer_win_x64_sha256)' "$tmp/record" > "$manifest"
reject "$run" verify
grep -q 'invalid release record' "$tmp/refusal"
jq "$without_installers" "$tmp/record" > "$manifest"
reject "$run" check-candidate
grep -q 'invalid release record' "$tmp/refusal"
for newer in 0.9.5 0.10.0; do
    published "$newer"
    "$run" verify > "$tmp/verified"
    grep -Fq "$remote_keys.sha256" "$tmp/verified"
    grep -Fq "$webos_ipk.sha256" "$tmp/verified"
    grep -Fq "$tizen_tpk.sha256" "$tmp/verified"
    grep -Fq "$tizen40_tpk.sha256" "$tmp/verified"
    grep -Fq "$installer_windows.sha256" "$tmp/verified"
    for filter in "$without_keys" 'del(.remote_keys_aab_sha256)' 'del(.remote_shortcut_apk_sha256)' \
            "$without_tv" 'del(.webos_store_ipk_sha256)' 'del(.tizen40_tpk_sha256)' \
            "$without_installers" 'del(.tizen_installer_linux_x64_sha256)'; do
        jq "$filter" "$tmp/record" > "$manifest"
        reject "$run" verify
        grep -q 'invalid release record' "$tmp/refusal"
    done
    cp "$tmp/record" "$manifest"
    "$run" verify
done

# After 0.11.8 every release carries the Homebrew Channel manifest, derived from its own LG package.
if grep -Fq 'co.tbrkr.herald.json' "$tmp/verified"; then exit 1; fi
mkdir -p webos/installer/homebrew-repo
cat > webos/installer/homebrew-repo/generate_repo.mjs <<'STUB'
import crypto from "node:crypto"; import fs from "node:fs";
const [command, ...rest] = process.argv.slice(2), flags = {};
for (let i = 0; i < rest.length; i += 2) flags[rest[i]] = rest[i + 1];
if (command !== "build" || process.env.FIXTURE_HOMEBREW_FAILS) process.exit(1);
fs.mkdirSync(flags["--out-dir"]);
fs.writeFileSync(`${flags["--out-dir"]}/co.tbrkr.herald.json`, JSON.stringify({ ipkUrl: flags["--ipk-url"],
  sha256: crypto.createHash("sha256").update(fs.readFileSync(flags["--ipk"])).digest("hex") }));
STUB
set_version 0.11.9
"$run" build
"$run" check-candidate
reject env FIXTURE_HOMEBREW_FAILS=1 "$run" publish
grep -q 'cannot create the Homebrew manifest' "$tmp/refusal"
[[ -z $(git ls-remote origin "refs/tags/$tag") ]]
"$run" publish
homebrew=$FIXTURE_GH/$tag/assets/co.tbrkr.herald.json
jq -e --arg url "https://github.com/iwinties/herald/releases/download/$tag/$webos_ipk" \
    --arg sha "$(sha256sum "$tv_dir/$webos_ipk" | cut -d ' ' -f 1)" '.ipkUrl == $url and .sha256 == $sha' "$homebrew" >/dev/null
"$run" publish
"$run" verify > "$tmp/verified"
grep -Fq 'co.tbrkr.herald.json' "$tmp/verified"
cp "$homebrew" "$tmp/original"
echo '{}' > "$homebrew"
reject "$run" verify
grep -q 'Homebrew manifest does not match' "$tmp/refusal"
rm "$homebrew"
reject "$run" publish
grep -q 'published release is missing co.tbrkr.herald.json' "$tmp/refusal"
cp "$tmp/original" "$homebrew"
"$run" verify

# The second Google Play bundle: a record of 0.13.x may lack its digest, one of 0.14.0 may not. A digest that is
# there must be a real one and differ from the other bundles.
set_version 0.13.7
"$run" build
"$run" publish
cp "$manifest" "$tmp/record"
jq 'del(.play_remote_aab_sha256)' "$tmp/record" > "$manifest"
"$run" check-candidate
"$run" verify
set_version 0.14.0
"$run" build
"$run" publish
cp "$manifest" "$tmp/record"
[[ ! -e $FIXTURE_GH/$tag/assets/$play_remote_aab ]]
for filter in 'del(.play_remote_aab_sha256)' '.play_remote_aab_sha256 = "zz"' \
        '.play_remote_aab_sha256 = .aab_sha256' '.play_remote_aab_sha256 = .remote_keys_aab_sha256'; do
    jq "$filter" "$tmp/record" > "$manifest"
    reject "$run" check-candidate
    grep -q 'invalid release record' "$tmp/refusal"
    reject "$run" verify
    grep -q 'invalid release record' "$tmp/refusal"
done
cp "$tmp/record" "$manifest"

# Validate Obtainium preset export format ({"apps": [...]}) and edition APK regex isolation
python3 - "$root" <<'PY'
import json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
cases = [
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "herald-0.7.0-remote-shortcut.apk"),
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "herald-0.7.0-remote-keys.apk"),
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "co.tbrkr.herald_0.1.0_all.ipk"),
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "HeraldReceiver-0.3.0-unsigned.tpk"),
    ("docs/obtainium/herald-standard.json", "herald-0.7.0.apk", "HeraldReceiver-0.3.0-tizen40-unsigned.tpk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "herald-0.7.0.apk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "herald-0.7.0-remote-keys.apk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "co.tbrkr.herald_0.1.0_all.ipk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "HeraldReceiver-0.3.0-unsigned.tpk"),
    ("docs/obtainium/herald-remote-shortcut.json", "herald-0.7.0-remote-shortcut.apk", "HeraldReceiver-0.3.0-tizen40-unsigned.tpk"),
    ("docs/obtainium/herald-remote-keys.json", "herald-0.7.0-remote-keys.apk", "herald-0.7.0.apk"),
    ("docs/obtainium/herald-remote-keys.json", "herald-0.7.0-remote-keys.apk", "herald-0.7.0-remote-shortcut.apk"),
]
for rel, must_match, must_not in cases:
    doc = json.loads((root / rel).read_text())
    assert isinstance(doc.get("apps"), list) and len(doc["apps"]) == 1, f"{rel}: expected apps list"
    app = doc["apps"][0]
    assert app.get("id") == ("co.tbrkr.herald.remote" if "remote-keys" in rel else "co.tbrkr.herald"), rel
    assert app.get("url") == "https://github.com/iwinties/herald", rel
    settings = json.loads(app["additionalSettings"])
    pat = re.compile(settings["apkFilterRegEx"])
    assert pat.search(must_match), f"{rel}: regex did not match {must_match}"
    assert not pat.search(must_not), f"{rel}: regex falsely matched {must_not}"
PY
echo "PASS three-APK + webOS IPK + dual Tizen TPK + three Tizen desktop installer release with three private AABs and store IPK, public installer export, installer-only exports, draft recovery, published conflicts, numeric version tuples, legacy verification and the Homebrew Channel manifest"
