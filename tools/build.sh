#!/bin/sh
# Build the Herald app (co.tbrkr.herald) in a container: run the JVM tests of the pure
# parts, then build both signed APK editions, upload-signed AAB and release-signed universal APK.
# usage: tools/build.sh      (from any directory)
# env:   DOCKER (default "sudo docker"), HERALD_KEYS (default $HOME/.config/herald)
# Keep the release and upload keystores and their password files created on the first run.
# Prints the PASS lines of the tests, then `built <path> version <name>`.
# PLAN-20261125-herald-v1.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
DOCKER=${DOCKER:-sudo docker}
image=herald-build:36-m3-1.11.1-bt1.18.3-pbl9.1.0
keys=${HERALD_KEYS:-$HOME/.config/herald}
out=$repo/out
version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$repo/app/AndroidManifest.xml")
[ -n "$version" ] || { echo "no versionName in $repo/app/AndroidManifest.xml" >&2; exit 1; }
container_user=$(id -u):$(id -g)
# Rootless Docker maps container root to the calling user. Other ids cannot write to the mounts.
# The container runs without capabilities, so file permissions also bind that root (PureTest needs this).
case $($DOCKER info --format '{{.SecurityOptions}}') in *name=rootless*) container_user=0:0 ;; esac

if ! $DOCKER image inspect "$image" >/dev/null 2>&1; then
  $DOCKER build -t "$image" "$here" >&2
fi

mkdir -p "$keys" "$out"
chmod 700 "$keys"
rm -f "$out/herald.apk" "$out/herald-remote-shortcut.apk" "$out/herald.aab" "$out/herald-universal.apk"

# Signing commands read passwords from files. The build runs offline.
$DOCKER run -i --rm --network none --cap-drop ALL \
  -v "$repo:/src:ro" -v "$out:/out" -v "$keys:/keys" \
  --user "$container_user" -e HOME=/tmp \
  "$image" sh -s <<'BUILD'
set -eu
SDK=/opt/android-sdk
BT=$SDK/build-tools/36.1.0
AJ=$SDK/platforms/android-36/android.jar
w=/tmp/build
p=/src/app/src/co/tbrkr/herald
rm -rf "$w"
mkdir -p "$w/test" "$w/classes" "$w/dex"

javac -d "$w/test" "$p/TlsIdentity.java" "$p/Http.java" "$p/Json.java" "$p/Api.java" "$p/Auth.java" "$p/Companion.java" "$p/PhoneLooks.java" "$p/LookGallery.java" "$p/PhoneImages.java" "$p/PairingUri.java" "$p/CameraProfiles.java" "$p/LanNet.java" "$p/CameraDiscovery.java" "$p/AncsProtocol.java" "$p/EventLog.java" "$p/Backend.java" \
  "$p/LicenseToken.java" "$p/Entitlements.java" "$p/QrCode.java" "$p/PlayVerify.java" "$p/ProClient.java" \
  "$p/Compat.java" "$p/MqttTopics.java" "$p/Ntfy.java" "$p/SoundDecision.java" "$p/Settings.java" "$p/MdiIndex.java" "$p/Mdi.java" "$p/Style.java" "$p/Typography.java" "$p/SurfaceDetails.java" "$p/SurfaceStyle.java" "$p/FontNames.java" "$p/MotionPresets.java" "$p/CardMotion.java" "$p/Setup.java" "$p/WebRtcSessions.java" "$p/SettingsModel.java" "$p/PairingText.java" "$p/SpokenCards.java" "$p/ChipLayout.java" "$p/ChipPulse.java" "$p/KeyPolicy.java" "$p/RemoteKeys.java" "$p/CardFrame.java" "$p/PassiveOverlay.java" "$p/Look.java" "$p/Category.java" "$p/Cidr.java" \
  "$p/AnnounceSpec.java" "$p/RequestIds.java" "$p/ButtonGrid.java" "$p/CameraCrop.java" "$p/CardSpec.java" "$p/MonitorSpec.java" "$p/SharedReply.java" "$p/CardBoard.java" "$p/MediaState.java" "$p/PlaybackFailure.java" "$p/CameraTls.java" "$p/RtspSetup.java" "$p/CameraPerf.java" "$p/StallWatch.java" "$p/ChipSpec.java" "$p/ChipBoard.java" "$p/ImageStore.java" \
  "$p/ClipStore.java" "$p/Chime.java" "$p/AudioTiming.java" "$p/MjpegParser.java" "$p/TvControl.java" "$p/RequestHeaders.java" "$p/GifInspector.java" /src/app/test/co/tbrkr/herald/PureTest.java /src/app/test/co/tbrkr/herald/CompanionTest.java \
  /src/app/test/co/tbrkr/herald/CameraDiscoveryTest.java /src/app/test/co/tbrkr/herald/AncsProtocolTest.java >&2
keytool -genkeypair -keystore "$w/tls-test.p12" -storetype PKCS12 -storepass herald-test \
  -keypass herald-test -alias test -keyalg EC -groupname secp256r1 -dname CN=herald-test -validity 2
# A camera certificate for 127.0.0.1 (CameraTls host checks).
keytool -genkeypair -keystore "$w/camera-test.p12" -storetype PKCS12 -storepass herald-test \
  -keypass herald-test -alias test -keyalg EC -groupname secp256r1 -dname CN=camera -ext SAN=ip:127.0.0.1 -validity 2
java -ea -Dherald.tls.fixture="$w/tls-test.p12" -Dherald.camera.fixture="$w/camera-test.p12" -Dherald.docs=/src/docs -cp "$w/test" co.tbrkr.herald.PureTest

ensure_key() (
  name=$1
  alias=$2
  subject=$3
  key=/keys/$name.jks
  pass=/keys/$name.pass
  if [ -f "$key" ]; then
    [ -s "$pass" ] || { echo "$name.jks has no $name.pass next to it" >&2; exit 1; }
    exit 0
  fi
  umask 077
  rm -f "$pass"
  tr -dc "A-Za-z0-9" </dev/urandom | head -c 32 >"$pass"
  [ "$(wc -c <"$pass")" -eq 32 ] || { echo "could not make the key password" >&2; exit 1; }
  keytool -genkeypair -keystore "$key" -storetype PKCS12 -alias "$alias" \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "$subject" \
    -storepass:file "$pass" -keypass:file "$pass" >&2
  echo "created a new $name key in the key directory" >&2
)
ensure_key release herald CN=herald
ensure_key upload upload CN=herald-upload

module=$w/module
mkdir -p "$w/libs" "$w/gen" "$w/paho" "$module/root" "$module/manifest" \
  "$w/play-libs" "$w/play-res" "$w/play-gen" "$w/play-classes" "$w/play-dex"
classpath=$AJ
set --
while read -r file digest role url; do
  [ "$role" != tool ] && [ "$role" != play ] || continue
  case "$file" in
    *.aar)
      jar="$w/libs/${file%.aar}.jar"
      unzip -p "/opt/deps/$file" classes.jar > "$jar"
      ;;
    *.jar) jar="/opt/deps/$file" ;;
    *) echo "unsupported library $file" >&2; exit 1 ;;
  esac
  classpath="$classpath:$jar"
  case "$role" in
    runtime)
      set -- "$@" "$jar"
      unzip -Z1 "$jar" > "$w/jar-entries"
      awk '!/\/$|\.class$/ && !/^META-INF\/(MANIFEST\.MF|[^/]*\.(SF|RSA|EC|DSA))$/' \
        "$w/jar-entries" > "$w/resources"
      while IFS= read -r resource; do
        unzip -qo "$jar" "$resource" -d "$module/root"
      done < "$w/resources"
      ;;
    compile) set -- "$@" --classpath "$jar" ;;
    *) echo "unknown library role $role" >&2; exit 1 ;;
  esac
done < /opt/deps/deps.lock

play_classpath=""
play_packages=""
: > "$w/play-jars"
: > "$w/play-aars"
: > "$w/play-res-zips"
while read -r file digest role url; do
  [ "$role" = play ] || continue
  case "$file" in
    *.aar)
      name=${file%.aar}
      aar="/opt/deps/$file"
      printf '%s\n' "$aar" >> "$w/play-aars"
      unzip -Z1 "$aar" > "$w/aar-entries"
      if grep -Eq '^(libs|jni)/' "$w/aar-entries"; then
        echo "play AAR $file contains unexpected libs/ or jni/ entries" >&2
        exit 1
      fi
      jar="$w/play-libs/$name.jar"
      unzip -p "$aar" classes.jar > "$jar"
      if grep -Eq '^res/.*[^/]$' "$w/aar-entries"; then
        mkdir -p "$w/play-res/$name"
        unzip -q "$aar" 'res/*' -d "$w/play-res/$name"
        if [ -d "$w/play-res/$name/res" ]; then
          aapt2 compile --dir "$w/play-res/$name/res" -o "$w/play-res-$name.zip"
          printf '%s\n' "$w/play-res-$name.zip" >> "$w/play-res-zips"
        fi
      fi
      pkg=$(unzip -p "$aar" AndroidManifest.xml | sed -n 's/.*package="\([^"]*\)".*/\1/p' | head -n 1)
      if [ -n "$pkg" ]; then
        case ":$play_packages:" in
          *":$pkg:"*) ;;
          *) play_packages="${play_packages:+$play_packages:}$pkg" ;;
        esac
      fi
      ;;
    *.jar)
      jar="/opt/deps/$file"
      ;;
    *) echo "unsupported play library $file" >&2; exit 1 ;;
  esac
  play_classpath="${play_classpath:+$play_classpath:}$jar"
  printf '%s\n' "$jar" >> "$w/play-jars"
  unzip -Z1 "$jar" > "$w/jar-entries"
  awk '!/\/$|\.class$/ && !/^META-INF\/(MANIFEST\.MF|[^/]*\.(SF|RSA|EC|DSA))$/' \
    "$w/jar-entries" > "$w/resources"
  while IFS= read -r resource; do
    unzip -qo "$jar" "$resource" -d "$module/root"
  done < "$w/resources"
done < /opt/deps/deps.lock

unzip -q /opt/deps/media3-exoplayer-1.11.1.aar 'res/*' -d "$w"
mv "$w/res" "$w/exo-res"
aapt2 compile --dir "$w/exo-res" -o "$w/exo-res.zip"
aapt2 compile --dir /src/app/res -o "$w/app-res.zip"
base_manifest=/src/app/AndroidManifest.xml
standard_manifest=$w/standard-manifest.xml
shortcut_manifest=$w/shortcut-manifest.xml
play_manifest=$w/play-manifest.xml
cp "$base_manifest" "$standard_manifest"
awk '
  /^[[:space:]]*<application([[:space:]]|>|$)/ {
    perm_insertions++
    print "  <uses-permission android:name=\"android.permission.PACKAGE_USAGE_STATS\"/>"
  }
  /^[[:space:]]*<\/application>[[:space:]]*$/ {
    tv_service_insertions++
    while ((getline line < "/src/tools/tv-state-service.xml") > 0) print line
    close("/src/tools/tv-state-service.xml")
    shortcut_service_insertions++
    while ((getline line < "/src/tools/shortcut-service.xml") > 0) print line
    close("/src/tools/shortcut-service.xml")
  }
  { print }
  END { if (perm_insertions != 1 || tv_service_insertions != 1 || shortcut_service_insertions != 1) exit 1 }
' "$base_manifest" > "$shortcut_manifest"
play_manifest_raw=$w/play-manifest-raw.xml
awk '
  /^[[:space:]]*<\/application>[[:space:]]*$/ {
    insertions++
    print "        <meta-data android:name=\"co.tbrkr.herald.PLAY_BUILD\" android:value=\"true\"/>"
  }
  { print }
  END { if (insertions != 1) exit 1 }
' "$base_manifest" > "$play_manifest_raw"
awk '
  /^[[:space:]]*<application([[:space:]]|>|$)/ {
    perm_insertions++
    while ((getline line < "/src/tools/play-billing-permissions.xml") > 0) print line
    close("/src/tools/play-billing-permissions.xml")
    if (sub(/<application/, "<application android:appComponentFactory=\"androidx.core.app.CoreComponentFactory\"")) {
      factory_insertions++
    }
  }
  /^[[:space:]]*<\/application>[[:space:]]*$/ {
    app_insertions++
    while ((getline line < "/src/tools/play-billing-application.xml") > 0) print line
    close("/src/tools/play-billing-application.xml")
  }
  { print }
  END { if (perm_insertions != 1 || factory_insertions != 1 || app_insertions != 1) exit 1 }
' "$play_manifest_raw" > "$play_manifest"
# shellcheck disable=SC2046
java /src/tools/PlayManifestCheck.java "$play_manifest" $(cat "$w/play-aars")
link_resources() {
  manifest=$1
  shift
  aapt2 link --manifest "$manifest" -I "$AJ" \
    -R "$w/exo-res.zip" -R "$w/app-res.zip" --auto-add-overlay \
    --extra-packages androidx.media3.exoplayer --min-sdk-version 26 --target-sdk-version 36 "$@"
}
link_play_resources() {
  manifest=$1
  shift
  extra_pkgs="androidx.media3.exoplayer"
  [ -z "$play_packages" ] || extra_pkgs="$extra_pkgs:$play_packages"
  set -- --manifest "$manifest" -I "$AJ" -R "$w/exo-res.zip" -R "$w/app-res.zip" "$@"
  while IFS= read -r res_zip; do
    [ -n "$res_zip" ] || continue
    set -- "$@" -R "$res_zip"
  done < "$w/play-res-zips"
  aapt2 link "$@" --auto-add-overlay \
    --extra-packages "$extra_pkgs" --stable-ids "$w/ids.txt" \
    --min-sdk-version 26 --target-sdk-version 36
}
link_resources "$standard_manifest" -o "$w/base.apk" --java "$w/gen" --emit-ids "$w/ids.txt"
link_resources "$shortcut_manifest" -o "$w/shortcut.apk"
link_play_resources "$play_manifest" -o "$w/base-proto.apk" --proto-format --java "$w/play-gen" --emit-ids "$w/play-ids.txt"
if grep -Fxv -f "$w/play-ids.txt" "$w/ids.txt" >&2; then
  echo "Play resource IDs diverged from standard resource IDs" >&2
  exit 1
fi
if grep 'public static final int ' "$w/gen/co/tbrkr/herald/R.java" | grep -Fxv -f "$w/play-gen/co/tbrkr/herald/R.java" >&2; then
  echo "Play R.java constants diverged from standard R.java" >&2
  exit 1
fi
echo "CHECK play R ids match standard R"
find /src/app/src "$w/gen" -name '*.java' > "$w/sources"
javac -source 11 -target 11 -Xlint:-options -cp "$classpath" -d "$w/classes" @"$w/sources"
jar cf "$w/app.jar" -C "$w/classes" .
find /src/app/play/src -name '*.java' > "$w/play-sources"
find "$w/play-gen" -name 'R.java' \
  ! -path "$w/play-gen/co/tbrkr/herald/R.java" \
  ! -path "$w/play-gen/androidx/media3/exoplayer/R.java" >> "$w/play-sources"
javac -source 11 -target 11 -Xlint:-options -cp "$classpath:$w/app.jar:$play_classpath" -d "$w/play-classes" @"$w/play-sources"
jar cf "$w/play.jar" -C "$w/play-classes" .
d8 --lib "$AJ" --min-api 26 --output "$w/dex" "$w/app.jar" "$@"
# shellcheck disable=SC2046
d8 --lib "$AJ" --min-api 26 --output "$w/play-dex" "$w/app.jar" "$w/play.jar" "$@" $(cat "$w/play-jars")

descriptor=META-INF/services/org.eclipse.paho.client.mqttv3.spi.NetworkModuleFactory
unzip -q /opt/deps/org.eclipse.paho.client.mqttv3-1.2.5.jar "$descriptor" '*.properties' -d "$w/paho"
for apk in "$w/base.apk" "$w/shortcut.apk"; do
  (cd "$w/dex" && zip -q "$apk" classes*.dex)
  (cd "$w/paho" && zip -qr "$apk" .)
done
dexdump "$w"/dex/classes*.dex > "$w/dexdump"
grep -Fq "Class descriptor  : 'Landroidx/media3/exoplayer/R\$string;'" "$w/dexdump"
echo "CHECK exoplayer R resolves"
unzip -Z1 "$w/base.apk" > "$w/entries"
grep -Fxq "$descriptor" "$w/entries"
echo "CHECK paho service descriptor"
for factory in hls/HlsMediaSource dash/DashMediaSource; do
  grep -Fq "Class descriptor  : 'Landroidx/media3/exoplayer/${factory}\$Factory;'" "$w/dexdump"
done
echo "CHECK hls and dash modules"
aapt2 dump badging "$w/base.apk" > "$w/badging"
grep -Fxq "minSdkVersion:'26'" "$w/badging"
grep -Fxq "targetSdkVersion:'36'" "$w/badging"
echo "CHECK min 26 target 36"
sign_apk() {
  "$BT/zipalign" -f 4 "$1" "$w/aligned.apk"
  "$BT/apksigner" sign --ks /keys/release.jks --ks-key-alias herald \
    --ks-pass file:/keys/release.pass --out "$2" "$w/aligned.apk"
}
sign_apk "$w/base.apk" "$w/herald.apk"
sign_apk "$w/shortcut.apk" "$w/herald-remote-shortcut.apk"
unzip -q "$w/base-proto.apk" -d "$module"
mv "$module/AndroidManifest.xml" "$module/manifest/"
mkdir -p "$module/dex"
cp "$w"/play-dex/classes*.dex "$module/dex/"
(cd "$module" && zip -qr "$w/base.zip" .)
bundletool() {
  java -jar /opt/deps/bundletool-all-1.18.3.jar "$@"
}
bundletool build-bundle --modules="$w/base.zip" --output="$w/unsigned.aab"
jarsigner -keystore /keys/upload.jks -storepass:file /keys/upload.pass -keypass:file /keys/upload.pass \
  -signedjar "$w/herald.aab" "$w/unsigned.aab" upload

# A self-signed certificate is expected. Verify the JAR signature and bind it to the upload alias.
jarsigner -verify "$w/herald.aab" > "$w/verification"
grep -Fxq 'jar verified.' "$w/verification"
keytool -printcert -jarfile "$w/herald.aab" > "$w/signer"
signer=$(sed -n 's/^[[:space:]]*SHA256: //p' "$w/signer" | tr -d ':' | tr 'A-F' 'a-f')
key_digest() {
  keytool -exportcert -keystore "/keys/$1.jks" -storepass:file "/keys/$1.pass" -alias "$2" \
    > "$w/cert.der" || return 1
  sha256sum "$w/cert.der" | cut -d' ' -f1
}
upload_digest=$(key_digest upload upload)
release_digest=$(key_digest release herald)
[ "$signer" = "$upload_digest" ] && [ "$signer" != "$release_digest" ] || exit 1

bundletool build-apks --bundle="$w/herald.aab" --output="$w/herald.apks" --mode=universal \
  --ks=/keys/release.jks --ks-key-alias=herald --ks-pass=file:/keys/release.pass \
  --key-pass=file:/keys/release.pass
unzip -q "$w/herald.apks" universal.apk -d "$w"
universal=$w/universal.apk
"$BT/apksigner" verify --print-certs "$universal" > "$w/universal-signer"
grep -Fxq "Signer #1 certificate SHA-256 digest: $release_digest" "$w/universal-signer"
unzip -q "$universal" 'classes*.dex' -d "$w/universal-dex"
diff -qr "$w/play-dex" "$w/universal-dex"
unzip -Z1 "$universal" > "$w/universal-entries"
grep -Fxq "$descriptor" "$w/universal-entries"
grep -Fxq 'org/eclipse/paho/client/mqttv3/internal/nls/messages.properties' "$w/universal-entries"
aapt2 dump badging "$universal" > "$w/universal-badging"
grep -Fxq "minSdkVersion:'26'" "$w/universal-badging"
grep -Fxq "targetSdkVersion:'36'" "$w/universal-badging"
grep -Eq "^[[:space:]]*uses-feature: name='android[.]software[.]leanback'$" "$w/universal-badging"
check_shortcut_declaration() {
  manifest_dump=$1
  expected=$2
  for value in '.MonitorShortcut' 'android.permission.BIND_ACCESSIBILITY_SERVICE' \
      'android.accessibilityservice.AccessibilityService' 'android.accessibilityservice'; do
    count=$(awk -v token="$value" 'index($0, "\"" token "\"") { n++ } END { print n+0 }' "$manifest_dump")
    if [ "$count" != "$expected" ]; then
      echo "Expected $expected occurrences of $value in $manifest_dump, got $count" >&2
      exit 1
    fi
  done
}
check_tv_state_declaration() {
  manifest_dump=$1
  expected=$2
  for value in 'android.permission.PACKAGE_USAGE_STATS' '.TvStateNotificationListener' \
      'android.permission.BIND_NOTIFICATION_LISTENER_SERVICE' \
      'android.service.notification.NotificationListenerService'; do
    count=$(awk -v token="$value" 'index($0, "\"" token "\"") { n++ } END { print n+0 }' "$manifest_dump")
    if [ "$count" != "$expected" ]; then
      echo "Expected $expected occurrences of $value in $manifest_dump, got $count" >&2
      exit 1
    fi
  done
}
query_all_perm_count() {
  awk 'index($0, "\"android.permission.QUERY_ALL_PACKAGES\"") { n++ } END { print n+0 }' "$1"
}
bundletool dump manifest --bundle="$w/herald.aab" > "$w/bundle-manifest"
check_shortcut_declaration "$w/bundle-manifest" 0
check_tv_state_declaration "$w/bundle-manifest" 0
[ "$(query_all_perm_count "$w/bundle-manifest")" = "0" ] || { echo "Unexpected QUERY_ALL_PACKAGES in bundle manifest" >&2; exit 1; }
play_meta_count() {
  awk 'index($0, "\"co.tbrkr.herald.PLAY_BUILD\"") { n++ } END { print n+0 }' "$1"
}
install_perm_count() {
  awk 'index($0, "\"android.permission.REQUEST_INSTALL_PACKAGES\"") { n++ } END { print n+0 }' "$1"
}
[ "$(play_meta_count "$w/bundle-manifest")" = "1" ] || { echo "Expected PLAY_BUILD meta-data in bundle manifest" >&2; exit 1; }
[ "$(install_perm_count "$w/bundle-manifest")" = "0" ] || { echo "Unexpected REQUEST_INSTALL_PACKAGES in bundle manifest" >&2; exit 1; }
for apk in "$w/herald.apk" "$w/herald-remote-shortcut.apk" "$universal"; do
  expected=0
  [ "$apk" != "$w/herald-remote-shortcut.apk" ] || expected=1
  expected_tv_state=0
  [ "$apk" != "$w/herald-remote-shortcut.apk" ] || expected_tv_state=1
  expected_play=0
  [ "$apk" != "$universal" ] || expected_play=1
  aapt2 dump xmltree --file AndroidManifest.xml "$apk" > "$w/manifest"
  check_shortcut_declaration "$w/manifest" "$expected"
  check_tv_state_declaration "$w/manifest" "$expected_tv_state"
  [ "$(query_all_perm_count "$w/manifest")" = "0" ] || { echo "Unexpected QUERY_ALL_PACKAGES in $apk" >&2; exit 1; }
  [ "$(play_meta_count "$w/manifest")" = "$expected_play" ] || { echo "Expected PLAY_BUILD=$expected_play in $apk" >&2; exit 1; }
  [ "$(install_perm_count "$w/manifest")" = "0" ] || { echo "Unexpected REQUEST_INSTALL_PACKAGES in $apk" >&2; exit 1; }
  "$BT/apksigner" verify --print-certs "$apk" > "$w/apk-signer"
  grep -Fxq "Signer #1 certificate SHA-256 digest: $release_digest" "$w/apk-signer"
  aapt2 dump badging "$apk" > "$w/apk-badging"
  grep '^package: ' "$w/apk-badging" > "$w/apk-identity"
  grep '^package: ' "$w/badging" > "$w/base-identity"
  cmp "$w/base-identity" "$w/apk-identity"
done
echo "CHECK standard and remote-shortcut APK manifests, version identity and signing certificate"
echo "CHECK standard AAB and universal APK omit the shortcut declaration"
echo "CHECK standard APK, play AAB and universal APK omit tv-state permissions and QUERY_ALL_PACKAGES"
token_count() {
  awk -v token="$2" 'index($0, "\"" token "\"") { n++ } END { print n+0 }' "$1"
}
[ "$(token_count "$w/bundle-manifest" "com.android.vending.BILLING")" = "1" ] || { echo "Expected 1 BILLING permission in bundle manifest" >&2; exit 1; }
[ "$(token_count "$w/bundle-manifest" "com.android.billingclient.api.ProxyBillingActivity")" -ge 1 ] || { echo "Expected ProxyBillingActivity in bundle manifest" >&2; exit 1; }
aapt2 dump xmltree --file AndroidManifest.xml "$universal" > "$w/universal-manifest"
[ "$(token_count "$w/universal-manifest" "com.android.vending.BILLING")" = "1" ] || { echo "Expected 1 BILLING permission in universal APK manifest" >&2; exit 1; }
[ "$(token_count "$w/universal-manifest" "com.android.billingclient.api.ProxyBillingActivity")" -ge 1 ] || { echo "Expected ProxyBillingActivity in universal APK manifest" >&2; exit 1; }
for apk in "$w/herald.apk" "$w/herald-remote-shortcut.apk"; do
  aapt2 dump xmltree --file AndroidManifest.xml "$apk" > "$w/gh-manifest"
  [ "$(token_count "$w/gh-manifest" "com.android.vending.BILLING")" = "0" ] || { echo "Unexpected BILLING permission in $apk" >&2; exit 1; }
done
if grep -Fq "Lcom/android/billingclient/" "$w/dexdump"; then
  echo "Unexpected billingclient class in GitHub APK dex" >&2
  exit 1
fi
dexdump "$w"/play-dex/classes*.dex > "$w/play-dexdump"
grep -Fq "Class descriptor  : 'Lco/tbrkr/herald/play/PlayBilling;'" "$w/play-dexdump"
echo "CHECK billing only in play artifacts"
for resource in res/font/mdi.ttf res/raw/mdi_license.txt; do
  for artifact in "$universal" "$w/herald.apk" "$w/herald-remote-shortcut.apk" "$w/herald.aab"; do
    entry="$resource"
    [ "$artifact" != "$w/herald.aab" ] || entry="base/$resource"
    unzip -p "$artifact" "$entry" > "$w/resource"
    cmp "/src/app/${resource}" "$w/resource"
  done
done
echo "CHECK MDI font and license in APK, AAB and universal APK"
echo "CHECK aab upload signature and universal apk"
cp "$w/herald.apk" "$w/herald-remote-shortcut.apk" /out/
cp "$universal" /out/herald-universal.apk
cp "$w/herald.aab" /out/herald.aab
BUILD

[ -s "$out/herald.apk" ] || { echo "no APK was built" >&2; exit 1; }
echo "apk size $(wc -c < "$out/herald.apk")"
echo "built $out/herald.apk version $version"
echo "built /out/herald.aab"
