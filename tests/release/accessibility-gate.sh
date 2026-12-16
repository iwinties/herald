#!/usr/bin/env bash
# The accessibility service configuration gate of tools/build.sh (check_service_config) on disposable
# fixture APKs, in the build image. The gate follows the manifest's android.accessibilityservice
# meta-data to the XML Android loads, so it must fail a manifest that points at a decoy XML while a
# valid res/xml/remote_keys_service.xml sits unused next to it, which a check by path alone passes.
# tests/release/editions.sh runs it. PLAN-20261215-remote-keys-addon review finding 9.
# usage: tests/release/accessibility-gate.sh
# env:   DOCKER (default: docker when it answers, otherwise sudo -n docker)
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
image=$(sed -n 's/^image=//p' "$root/tools/build.sh")
[ -n "$image" ] || { echo "no image in tools/build.sh" >&2; exit 1; }
if [ -n "${DOCKER:-}" ]; then
  docker_cmd=$DOCKER
elif docker info >/dev/null 2>&1; then
  docker_cmd=docker
else
  docker_cmd="sudo -n docker"
fi
container_user=$(id -u):$(id -g)
case $($docker_cmd info --format '{{.SecurityOptions}}') in *name=rootless*) container_user=0:0 ;; esac
if ! $docker_cmd image inspect "$image" >/dev/null 2>&1; then
  $docker_cmd build -t "$image" "$root/tools" >&2
fi
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
# The gate and the helpers it calls, exactly as tools/build.sh defines them.
awk '
  /^(manifest_elements|element_count|expect_elements|check_service_config|check_addon_manifest|bridge_declared)\(\) \{$/ { on = 1 }
  on { print }
  on && /^}$/ { on = 0 }
' "$root/tools/build.sh" > "$tmp/gate.sh"
for name in manifest_elements element_count expect_elements check_service_config check_addon_manifest bridge_declared; do
  grep -q "^$name() {\$" "$tmp/gate.sh" || { echo "tools/build.sh defines no $name" >&2; exit 1; }
done
chmod 755 "$tmp"
chmod 644 "$tmp/gate.sh"

$docker_cmd run -i --rm --network none --cap-drop ALL -v "$root:/src:ro" -v "$tmp:/gate:ro" \
  --user "$container_user" -e HOME=/tmp "$image" bash -s <<'GATE'
set -euo pipefail
AJ=/opt/android-sdk/platforms/android-36/android.jar
w=/tmp/gate
mkdir -p "$w"
. /gate/gate.sh

# One fixture: the add-on's own manifest and resources, changed by the given steps, linked as a
# binary APK and in proto format (the AAB's view).
fixture() {
  name=$1
  shift
  d=$w/$name
  mkdir -p "$d"
  cp -r /src/addon/remote-keys/res "$d/res"
  cp /src/addon/remote-keys/AndroidManifest.xml "$d/manifest.xml"
  "$@"
  aapt2 compile --dir "$d/res" -o "$d/res.zip"
  aapt2 link --manifest "$d/manifest.xml" -I "$AJ" "$d/res.zip" --min-sdk-version 26 --target-sdk-version 36 \
    -o "$d/binary.apk"
  aapt2 link --manifest "$d/manifest.xml" -I "$AJ" "$d/res.zip" --min-sdk-version 26 --target-sdk-version 36 \
    --proto-format -o "$d/proto.apk"
}
unchanged() { :; }
# The manifest points at a decoy that asks for window content and every event; the valid
# remote_keys_service.xml is still compiled in, unused.
decoy() {
  sed -i 's|@xml/remote_keys_service|@xml/decoy|' "$d/manifest.xml"
  cat > "$d/res/xml/decoy.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityEventTypes="typeAllMask"
    android:canRequestFilterKeyEvents="true"
    android:canRetrieveWindowContent="true" />
XML
}
# Same resource name, but an Android 11+ variant that retrieves window content.
variant() {
  mkdir -p "$d/res/xml-v30"
  sed 's|android:canRetrieveWindowContent="false"|android:canRetrieveWindowContent="true"|' \
    "$d/res/xml/remote_keys_service.xml" > "$d/res/xml-v30/remote_keys_service.xml"
}
# Same resource name, with a v30 values alias pointing at an unsafe XML (no extra (file) entry).
alias_v30() {
  mkdir -p "$d/res/values-v30"
  sed 's|android:canRetrieveWindowContent="false"|android:canRetrieveWindowContent="true"|' \
    "$d/res/xml/remote_keys_service.xml" > "$d/res/xml/alt.xml"
  cat > "$d/res/values-v30/alias.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<resources><item type="xml" name="remote_keys_service">@xml/alt</item></resources>
XML
}
# Static accessibilityFlags (e.g. flagRequestFilterKeyEvents before consent, or flagRetrieveInteractiveWindows).
flags_xml() {
  sed -i 's|android:canRequestFilterKeyEvents=|android:accessibilityFlags="flagRequestFilterKeyEvents" android:canRequestFilterKeyEvents=|' \
    "$d/res/xml/remote_keys_service.xml"
}
# Extra unapproved capabilities (canPerformGestures, canControlMagnification).
gestures_xml() {
  sed -i 's|android:canRequestFilterKeyEvents=|android:canPerformGestures="true" android:canRequestFilterKeyEvents=|' \
    "$d/res/xml/remote_keys_service.xml"
}
magnification_xml() {
  sed -i 's|android:canRequestFilterKeyEvents=|android:canControlMagnification="true" android:canRequestFilterKeyEvents=|' \
    "$d/res/xml/remote_keys_service.xml"
}
# Namespace conflict: real android:canRetrieveWindowContent="true" paired with an unqualified false attribute.
ns_conflict_xml() {
  sed -i 's|android:canRetrieveWindowContent="false"|android:canRetrieveWindowContent="true" canRetrieveWindowContent="false"|' \
    "$d/res/xml/remote_keys_service.xml"
}
# Unqualified canRequestFilterKeyEvents="true" (missing android: namespace).
unqualified_filter_xml() {
  sed -i 's|android:canRequestFilterKeyEvents="true"|canRequestFilterKeyEvents="true"|' \
    "$d/res/xml/remote_keys_service.xml"
}
# Wrong feedback type (feedbackSpoken instead of feedbackGeneric).
feedback_spoken_xml() {
  sed -i 's|feedbackGeneric|feedbackSpoken|' "$d/res/xml/remote_keys_service.xml"
}
# Missing settingsActivity on xml/remote_keys_service.
no_settings_xml() {
  sed -i '/android:settingsActivity=/d' "$d/res/xml/remote_keys_service.xml"
}
# The right resource, but it retrieves window content.
unsafe() {
  sed -i 's|android:canRetrieveWindowContent="false"|android:canRetrieveWindowContent="true"|' \
    "$d/res/xml/remote_keys_service.xml"
}
# The service declares its own xmlns:android, as tools/shortcut-service.xml does for Herald's built-in one.
namespaced() {
  sed -i 's|<service android:name=".RemoteKeysService"|<service xmlns:android="http://schemas.android.com/apk/res/android" android:name=".RemoteKeysService"|' \
    "$d/manifest.xml"
  grep -q 'service xmlns:android' "$d/manifest.xml"
}
# Two accessibility-service meta-data entries.
twice() {
  sed -i 's|\(<meta-data android:name="android.accessibilityservice"[^>]*/>\)|\1\1|' "$d/manifest.xml"
}
# Manifest mutation: android:required="true" on touchscreen alongside unqualified required="false".
touchscreen_conflict() {
  sed -i 's|android:name="android.hardware.touchscreen" android:required="false"|android:name="android.hardware.touchscreen" android:required="true" required="false"|' "$d/manifest.xml"
}
# Manifest mutation: replace launcher MAIN actions with VIEW while keeping LEANBACK_LAUNCHER/LAUNCHER categories.
launcher_view() {
  sed -i 's|android.intent.action.MAIN|android.intent.action.VIEW|g' "$d/manifest.xml"
}
# Manifest mutation: split MAIN and LEANBACK_LAUNCHER into separate <intent-filter> blocks.
launcher_split() {
  sed -i 's|<category android:name="android.intent.category.LEANBACK_LAUNCHER"/>|</intent-filter><intent-filter><category android:name="android.intent.category.LEANBACK_LAUNCHER"/>|' "$d/manifest.xml"
}
# Manifest mutation: restrict mandatory REMOTE_BRIDGE uses-permission with maxSdkVersion below minSdkVersion.
addon_bridge_max_sdk() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE" android:maxSdkVersion="25"/>|' "$d/manifest.xml"
}
# Manifest mutations: nested required-feature / required-not-feature under mandatory REMOTE_BRIDGE uses-permission.
addon_bridge_req_feature() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"><required-feature android:name="android.hardware.nfc"/></uses-permission>|' "$d/manifest.xml"
}
addon_bridge_req_not_feature() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"><required-not-feature android:name="android.software.leanback"/></uses-permission>|' "$d/manifest.xml"
}
# Minimal main-app bridge fixture (binary APK + proto AAB view) to test bridge_declared() directly,
# including an unrelated conditional permission to confirm unrelated declarations are preserved.
main_bridge_fixture() {
  name=$1
  shift
  d=$w/$name
  mkdir -p "$d"
  cat > "$d/manifest.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="co.tbrkr.herald"
    android:versionCode="30" android:versionName="0.9.0">
  <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
  <uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30">
    <required-feature android:name="android.hardware.bluetooth"/>
  </uses-permission>
  <permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE" android:protectionLevel="signature"/>
  <uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>
  <queries><package android:name="co.tbrkr.herald.remote"/></queries>
  <application>
    <activity android:name=".ShortcutActivity" android:exported="true"/>
    <service android:name=".RemoteBridgeService" android:exported="true"
        android:permission="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>
  </application>
</manifest>
XML
  "$@"
  aapt2 link --manifest "$d/manifest.xml" -I "$AJ" --min-sdk-version 26 --target-sdk-version 36 \
    -o "$d/binary.apk"
  aapt2 link --manifest "$d/manifest.xml" -I "$AJ" --min-sdk-version 26 --target-sdk-version 36 \
    --proto-format -o "$d/proto.apk"
}
main_bridge_max_sdk() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE" android:maxSdkVersion="25"/>|' "$d/manifest.xml"
}
main_bridge_perm_extra() {
  sed -i 's|android:protectionLevel="signature"/>|android:protectionLevel="signature" android:label="extra"/>|' "$d/manifest.xml"
}
main_bridge_req_feature() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"><required-feature android:name="android.hardware.nfc"/></uses-permission>|' "$d/manifest.xml"
}
main_bridge_req_not_feature() {
  sed -i 's|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"/>|<uses-permission android:name="co.tbrkr.herald.permission.REMOTE_BRIDGE"><required-not-feature android:name="android.software.leanback"/></uses-permission>|' "$d/manifest.xml"
}

fixture good unchanged
fixture namespaced namespaced
fixture decoy decoy
fixture variant variant
fixture alias alias_v30
fixture flags flags_xml
fixture gestures gestures_xml
fixture magnification magnification_xml
fixture ns_conflict ns_conflict_xml
fixture unqualified_filter unqualified_filter_xml
fixture feedback_spoken feedback_spoken_xml
fixture no_settings no_settings_xml
fixture unsafe unsafe
fixture twice twice
fixture touchscreen_conflict touchscreen_conflict
fixture launcher_view launcher_view
fixture launcher_split launcher_split
fixture addon_bridge_max_sdk addon_bridge_max_sdk
fixture addon_bridge_req_feature addon_bridge_req_feature
fixture addon_bridge_req_not_feature addon_bridge_req_not_feature
main_bridge_fixture main_bridge_good unchanged
main_bridge_fixture main_bridge_max_sdk main_bridge_max_sdk
main_bridge_fixture main_bridge_perm_extra main_bridge_perm_extra
main_bridge_fixture main_bridge_req_feature main_bridge_req_feature
main_bridge_fixture main_bridge_req_not_feature main_bridge_req_not_feature

for format in binary proto; do
  ( check_service_config "$w/good/$format.apk" xml/remote_keys_service ) \
    || { echo "FAIL the gate refused the add-on's own manifest ($format)" >&2; exit 1; }
  ( check_addon_manifest "$w/good/$format.apk" ) \
    || { echo "FAIL check_addon_manifest refused the add-on's own manifest ($format)" >&2; exit 1; }
  ( check_service_config "$w/namespaced/$format.apk" xml/remote_keys_service ) \
    || { echo "FAIL the gate refused a service with its own namespace declaration ($format)" >&2; exit 1; }
  # The old check, by path: fooled by the decoy, which is why the gate resolves the manifest.
  aapt2 dump xmltree --file res/xml/remote_keys_service.xml "$w/decoy/$format.apk" | grep -Fq 'canRetrieveWindowContent' \
    || { echo "FAIL the decoy fixture lacks the unused valid XML ($format)" >&2; exit 1; }
  for bad in decoy variant alias flags gestures magnification ns_conflict unqualified_filter feedback_spoken no_settings unsafe twice; do
    if ( check_service_config "$w/$bad/$format.apk" xml/remote_keys_service ) 2>"$w/$bad-$format.err"; then
      echo "FAIL the gate passed the $bad fixture ($format)" >&2
      exit 1
    fi
  done
  ( bridge_declared "$w/main_bridge_good/$format.apk" ) \
    || { echo "FAIL bridge_declared refused valid main-app bridge manifest ($format)" >&2; exit 1; }
  for bad in touchscreen_conflict launcher_view launcher_split addon_bridge_max_sdk addon_bridge_req_feature addon_bridge_req_not_feature; do
    if ( check_addon_manifest "$w/$bad/$format.apk" ) 2>"$w/$bad-$format.err"; then
      echo "FAIL check_addon_manifest passed the $bad fixture ($format)" >&2
      exit 1
    fi
  done
  for bad in main_bridge_max_sdk main_bridge_perm_extra main_bridge_req_feature main_bridge_req_not_feature; do
    if ( bridge_declared "$w/$bad/$format.apk" ) 2>"$w/$bad-$format.err"; then
      echo "FAIL bridge_declared passed the $bad fixture ($format)" >&2
      exit 1
    fi
  done
  ( check_service_config "$w/good/$format.apk" xml/monitor_shortcut ) 2>/dev/null \
    && { echo "FAIL the gate accepted another resource name ($format)" >&2; exit 1; }
done
for err in "$w"/*.err; do printf '  refused %s: %s\n' "$(basename "$err" .err)" "$(head -n 1 "$err")"; done
echo "PASS accessibility gate: follows the manifest's android.accessibilityservice resource (also under a service's"
echo "     own xmlns:android), enforces exact Android-namespaced XML & manifest invariants, and fails decoy, v30"
echo "     variant, v30 alias, static flags, gestures, magnification, namespace conflict, unqualified filter,"
echo "     feedbackSpoken, missing settingsActivity, unsafe XML, duplicate entries, touchscreen conflict, VIEW"
echo "     launcher, split intent-filter, and restricted bridge-permission mutations (APK and proto)"
GATE
