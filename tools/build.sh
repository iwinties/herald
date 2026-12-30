#!/bin/sh
# Build the Herald app (co.tbrkr.herald) in a container: run the JVM tests of the pure
# parts, then build both signed APK editions, upload-signed AAB and release-signed universal APK,
# the same pair with Herald's own remote buttons (herald-play-remote, tools/shortcut-service.xml),
# and the Herald Remote Keys add-on (co.tbrkr.herald.remote, addon/remote-keys) as a release-signed
# APK and an upload-signed AAB, compiled apart from the app's libraries.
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
# A system Docker daemon is outside every per-user memory limit on a shared machine, so the build
# container carries its own; rootless Docker already runs inside its user's limits.
# HERALD_BUILD_LIMITS replaces the default (set it empty for none).
# Docker refuses more CPUs than its machine has.
cpus=$($DOCKER info --format '{{.NCPU}}') || cpus=
case $cpus in [1-5]) ;; *) cpus=6 ;; esac
limits=${HERALD_BUILD_LIMITS---memory 6g --cpus $cpus}
case $($DOCKER info --format '{{.SecurityOptions}}') in *name=rootless*) container_user=0:0; limits=${HERALD_BUILD_LIMITS-} ;; esac

if ! $DOCKER image inspect "$image" >/dev/null 2>&1; then
  $DOCKER build -t "$image" "$here" >&2
fi

mkdir -p "$keys" "$out"
chmod 700 "$keys"
rm -f "$out/herald.apk" "$out/herald-remote-shortcut.apk" "$out/herald.aab" "$out/herald-universal.apk" \
  "$out/herald-play-remote.aab" "$out/herald-play-remote-universal.apk" \
  "$out/herald-remote-keys.apk" "$out/herald-remote-keys.aab"

# Signing commands read passwords from files. The build runs offline.
# shellcheck disable=SC2086  # $limits holds several options
$DOCKER run -i --rm $limits --network none --cap-drop ALL \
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
  "$p/LicenseToken.java" "$p/FreePolicy.java" "$p/ShowcasePolicy.java" "$p/UsageReporter.java" "$p/ViewingPolicy.java" "$p/ViewingEditor.java" "$p/PanelState.java" "$p/CameraTours.java" "$p/TourEditor.java" "$p/WarmPool.java" "$p/SafePlacement.java" "$p/Entitlements.java" "$p/QrCode.java" "$p/PlayVerify.java" "$p/ProClient.java" \
  "$p/Compat.java" "$p/MqttTopics.java" "$p/Ntfy.java" "$p/SoundDecision.java" "$p/Settings.java" "$p/MdiIndex.java" "$p/TileMedia.java" "$p/Mdi.java" "$p/Style.java" "$p/LookFields.java" "$p/LiveText.java" "$p/Typography.java" "$p/SurfaceDetails.java" "$p/SurfaceStyle.java" "$p/LookMotif.java" "$p/SecondSetMotifs.java" "$p/FontNames.java" "$p/MotionPresets.java" "$p/CardMotion.java" "$p/Setup.java" "$p/WebRtcSessions.java" "$p/SettingsModel.java" "$p/PairingText.java" "$p/SpokenCards.java" "$p/ChipLayout.java" "$p/HudNav.java" "$p/WebRules.java" "$p/ChipPulse.java" "$p/KeyPolicy.java" "$p/RemoteKeys.java" "$p/RemoteKeyLabels.java" "$p/ShortcutSwap.java" "$p/ShortcutIntents.java" "$p/RemoteBridgeContract.java" "$p/CardFrame.java" "$p/PassiveOverlay.java" "$p/Look.java" "$p/Category.java" "$p/Cidr.java" \
  "$p/AnnounceSpec.java" "$p/RequestIds.java" "$p/ButtonGrid.java" "$p/CameraCrop.java" "$p/CardSpec.java" "$p/MonitorSpec.java" "$p/SharedReply.java" "$p/CardBoard.java" "$p/MediaState.java" "$p/PlaybackFailure.java" "$p/CameraTls.java" "$p/RtspSetup.java" "$p/CameraPerf.java" "$p/MediaDiagnostics.java" "$p/StallWatch.java" "$p/ChipSpec.java" "$p/ChipBoard.java" "$p/ChipRedraw.java" "$p/ImageStore.java" \
  "$p/ClipStore.java" "$p/Chime.java" "$p/AudioTiming.java" "$p/MjpegParser.java" "$p/NewestFrame.java" "$p/TvControl.java" "$p/WatchNext.java" "$p/RequestHeaders.java" "$p/GifInspector.java" "$p/AwaySeal.java" "$p/AwayKeys.java" "$p/AwaySocket.java" "$p/AwayInbox.java" "$p/AwayLink.java" /src/app/test/co/tbrkr/herald/PureTest.java /src/app/test/co/tbrkr/herald/CompanionTest.java /src/app/test/co/tbrkr/herald/AwayTest.java \
  /src/app/test/co/tbrkr/herald/CameraDiscoveryTest.java /src/app/test/co/tbrkr/herald/AncsProtocolTest.java \
  /src/app/test/co/tbrkr/herald/TourTest.java \
  /src/app/test/co/tbrkr/herald/remote/BridgeContractImportTest.java >&2
keytool -genkeypair -keystore "$w/tls-test.p12" -storetype PKCS12 -storepass herald-test \
  -keypass herald-test -alias test -keyalg EC -groupname secp256r1 -dname CN=herald-test -validity 2
# A camera certificate for 127.0.0.1 (CameraTls host checks).
keytool -genkeypair -keystore "$w/camera-test.p12" -storetype PKCS12 -storepass herald-test \
  -keypass herald-test -alias test -keyalg EC -groupname secp256r1 -dname CN=camera -ext SAN=ip:127.0.0.1 -validity 2
java -ea -Dherald.tls.fixture="$w/tls-test.p12" -Dherald.camera.fixture="$w/camera-test.p12" -Dherald.docs=/src/docs -Dherald.fixtures=/src/tests/fixtures -cp "$w/test" co.tbrkr.herald.PureTest
# The Remote Keys bridge as a whole: the real RemoteBridgeHost and RemoteKeysService on Android test
# doubles (app/test/android-stubs, app/test/bridge), on a virtual clock and main thread. Test sources only;
# no APK compiles app/test or addon/remote-keys/test. PLAN-20261215-remote-keys-addon review fixes.
mkdir -p "$w/bridge-test"
find /src/app/test/android-stubs /src/app/test/bridge /src/addon/remote-keys/test -name '*.java' > "$w/bridge-sources"
echo "$p/RemoteBridgeHost.java" >> "$w/bridge-sources"
echo /src/addon/remote-keys/src/co/tbrkr/herald/remote/RemoteKeysService.java >> "$w/bridge-sources"
# The same doubles run the real MqttLink and Paho against a broker on the container's loopback.
echo "$p/MqttLink.java" >> "$w/bridge-sources"
paho=$(ls /opt/deps/org.eclipse.paho.client.mqttv3-*.jar)
javac -Xlint:-options -d "$w/bridge-test" -cp "$w/test:$paho" @"$w/bridge-sources" >&2
java -ea -Dherald.root=/src -cp "$w/bridge-test:$w/test" co.tbrkr.herald.remote.RemoteKeysServiceTest
java -ea -cp "$w/bridge-test:$w/test:$paho" co.tbrkr.herald.MqttLinkTest
# The real MjpegPlayer against a scripted camera on loopback, on the same doubles.
mkdir -p "$w/mjpeg-test"
find /src/app/test/android-stubs -name '*.java' > "$w/mjpeg-sources"
echo "$p/MjpegPlayer.java" >> "$w/mjpeg-sources"
echo /src/app/test/co/tbrkr/herald/MjpegPlayerTest.java >> "$w/mjpeg-sources"
javac -Xlint:-options -d "$w/mjpeg-test" -cp "$w/test" @"$w/mjpeg-sources" >&2
java -ea -cp "$w/mjpeg-test:$w/test" co.tbrkr.herald.MjpegPlayerTest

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
    print "  <uses-permission android:name=\"android.permission.READ_TV_LISTINGS\"/>"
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
# The same Play manifest plus Herald's own remote buttons, nothing else
# (PLAN-20261226-play-remote-keys-rollout T11).
play_remote_manifest=$w/play-remote-manifest.xml
awk '
  /^[[:space:]]*<\/application>[[:space:]]*$/ {
    insertions++
    while ((getline line < "/src/tools/shortcut-service.xml") > 0) print line
    close("/src/tools/shortcut-service.xml")
  }
  { print }
  END { if (insertions != 1) exit 1 }
' "$play_manifest" > "$play_remote_manifest"
for manifest in "$play_manifest" "$play_remote_manifest"; do
  # shellcheck disable=SC2046
  java /src/tools/PlayManifestCheck.java "$manifest" $(cat "$w/play-aars")
done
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
link_play_resources "$play_remote_manifest" -o "$w/play-remote-proto.apk" --proto-format --emit-ids "$w/play-remote-ids.txt"
sort "$w/play-ids.txt" > "$w/play-ids.sorted"
sort "$w/play-remote-ids.txt" | diff "$w/play-ids.sorted" - >&2 \
  || { echo "The two Play bundles have different resource ids" >&2; exit 1; }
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
# The two editions are dexed side by side: they share only their input.
d8 --lib "$AJ" --min-api 26 --output "$w/dex" "$w/app.jar" "$@" &
standard_dex=$!
# shellcheck disable=SC2046
d8 --lib "$AJ" --min-api 26 --output "$w/play-dex" "$w/app.jar" "$w/play.jar" "$@" $(cat "$w/play-jars")
wait "$standard_dex"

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
bundletool() {
  java -jar /opt/deps/bundletool-all-1.18.3.jar "$@"
}
key_digest() {
  keytool -exportcert -keystore "/keys/$1.jks" -storepass:file "/keys/$1.pass" -alias "$2" \
    > "$w/cert.der" || return 1
  sha256sum "$w/cert.der" | cut -d' ' -f1
}
upload_digest=$(key_digest upload upload)
release_digest=$(key_digest release herald)
# play_bundle PROTO_APK MODULE_DIR NAME: the upload-signed bundle $w/NAME.aab and, built from it, the
# release-signed $w/NAME-universal.apk. Both Play bundles carry the same code ($w/play-dex).
play_bundle() {
  mkdir -p "$2/manifest" "$2/dex" "$w/$3-dex"
  unzip -q "$1" -d "$2"
  mv "$2/AndroidManifest.xml" "$2/manifest/"
  cp "$w"/play-dex/classes*.dex "$2/dex/"
  (cd "$2" && zip -qr "$w/$3-base.zip" .)
  # The module a bundle is built from must be called base.zip.
  mkdir -p "$w/$3-module"
  mv "$w/$3-base.zip" "$w/$3-module/base.zip"
  bundletool build-bundle --modules="$w/$3-module/base.zip" --output="$w/$3-unsigned.aab"
  jarsigner -keystore /keys/upload.jks -storepass:file /keys/upload.pass -keypass:file /keys/upload.pass \
    -signedjar "$w/$3.aab" "$w/$3-unsigned.aab" upload

  # A self-signed certificate is expected. Verify the JAR signature and bind it to the upload alias.
  jarsigner -verify "$w/$3.aab" > "$w/verification"
  grep -Fxq 'jar verified.' "$w/verification"
  keytool -printcert -jarfile "$w/$3.aab" > "$w/signer"
  signer=$(sed -n 's/^[[:space:]]*SHA256: //p' "$w/signer" | tr -d ':' | tr 'A-F' 'a-f')
  [ "$signer" = "$upload_digest" ] && [ "$signer" != "$release_digest" ] || exit 1

  bundletool build-apks --bundle="$w/$3.aab" --output="$w/$3.apks" --mode=universal \
    --ks=/keys/release.jks --ks-key-alias=herald --ks-pass=file:/keys/release.pass \
    --key-pass=file:/keys/release.pass
  unzip -p "$w/$3.apks" universal.apk > "$w/$3-universal.apk"
  "$BT/apksigner" verify --print-certs "$w/$3-universal.apk" > "$w/universal-signer"
  grep -Fxq "Signer #1 certificate SHA-256 digest: $release_digest" "$w/universal-signer"
  unzip -q "$w/$3-universal.apk" 'classes*.dex' -d "$w/$3-dex"
  diff -qr "$w/play-dex" "$w/$3-dex"
}
cp -r "$module" "$w/play-remote-module"
play_bundle "$w/base-proto.apk" "$module" herald
play_bundle "$w/play-remote-proto.apk" "$w/play-remote-module" herald-play-remote
universal=$w/herald-universal.apk
play_remote_universal=$w/herald-play-remote-universal.apk
for apk in "$universal" "$play_remote_universal"; do
  unzip -Z1 "$apk" > "$w/universal-entries"
  grep -Fxq "$descriptor" "$w/universal-entries"
  grep -Fxq 'org/eclipse/paho/client/mqttv3/internal/nls/messages.properties' "$w/universal-entries"
  aapt2 dump badging "$apk" > "$w/universal-badging"
  grep -Fxq "minSdkVersion:'26'" "$w/universal-badging"
  grep -Fxq "targetSdkVersion:'36'" "$w/universal-badging"
  grep -Eq "^[[:space:]]*uses-feature: name='android[.]software[.]leanback'$" "$w/universal-badging"
done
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
  for value in 'android.permission.PACKAGE_USAGE_STATS' 'android.permission.READ_TV_LISTINGS' '.TvStateNotificationListener' \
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
bundletool dump manifest --bundle="$w/herald-play-remote.aab" > "$w/play-remote-bundle-manifest"
check_shortcut_declaration "$w/bundle-manifest" 0
check_shortcut_declaration "$w/play-remote-bundle-manifest" 1
for dump in "$w/bundle-manifest" "$w/play-remote-bundle-manifest"; do
  check_tv_state_declaration "$dump" 0
  [ "$(query_all_perm_count "$dump")" = "0" ] || { echo "Unexpected QUERY_ALL_PACKAGES in $dump" >&2; exit 1; }
done
play_meta_count() {
  awk 'index($0, "\"co.tbrkr.herald.PLAY_BUILD\"") { n++ } END { print n+0 }' "$1"
}
install_perm_count() {
  awk 'index($0, "\"android.permission.REQUEST_INSTALL_PACKAGES\"") { n++ } END { print n+0 }' "$1"
}
for dump in "$w/bundle-manifest" "$w/play-remote-bundle-manifest"; do
  [ "$(play_meta_count "$dump")" = "1" ] || { echo "Expected PLAY_BUILD meta-data in $dump" >&2; exit 1; }
  [ "$(install_perm_count "$dump")" = "0" ] || { echo "Unexpected REQUEST_INSTALL_PACKAGES in $dump" >&2; exit 1; }
done
for apk in "$w/herald.apk" "$w/herald-remote-shortcut.apk" "$universal" "$play_remote_universal"; do
  expected=0
  case "$apk" in "$w/herald-remote-shortcut.apk"|"$play_remote_universal") expected=1 ;; esac
  expected_tv_state=0
  [ "$apk" != "$w/herald-remote-shortcut.apk" ] || expected_tv_state=1
  expected_play=0
  case "$apk" in "$universal"|"$play_remote_universal") expected_play=1 ;; esac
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
echo "CHECK standard APK, both play AABs and universal APKs omit tv-state permissions and QUERY_ALL_PACKAGES"
token_count() {
  awk -v token="$2" 'index($0, "\"" token "\"") { n++ } END { print n+0 }' "$1"
}
aapt2 dump xmltree --file AndroidManifest.xml "$universal" > "$w/universal-manifest"
aapt2 dump xmltree --file AndroidManifest.xml "$play_remote_universal" > "$w/play-remote-universal-manifest"
for dump in "$w/bundle-manifest" "$w/play-remote-bundle-manifest" "$w/universal-manifest" "$w/play-remote-universal-manifest"; do
  [ "$(token_count "$dump" "com.android.vending.BILLING")" = "1" ] || { echo "Expected 1 BILLING permission in $dump" >&2; exit 1; }
  [ "$(token_count "$dump" "com.android.billingclient.api.ProxyBillingActivity")" -ge 1 ] || { echo "Expected ProxyBillingActivity in $dump" >&2; exit 1; }
done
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

# Structural manifest checks (PLAN-20261215-remote-keys-addon T05). manifest_elements flattens an
# `aapt2 dump xmltree` into one line per element, "/manifest/application/service|name=.X|...|",
# so a check names an element by its path and attributes in any order. An AAB's base module is
# dumped through aab_view, which repackages its proto manifest and resources as an APK aapt2 reads.
manifest_elements() {
  awk '
    function flush() { if (have) print path attrs "|"; have = 0 }
    /^[[:space:]]*N: / {
      flush()
      ndepth = index($0, "N:")
      while (sp > 0 && level[sp] >= ndepth) sp--
      next
    }
    /^[[:space:]]*E: / {
      flush()
      depth = index($0, "E:")
      while (sp > 0 && level[sp] >= depth) sp--
      sp++; level[sp] = depth; tag[sp] = $2
      path = ""; for (i = 1; i <= sp; i++) path = path "/" tag[i]
      delete seen
      attrs = ""; have = 1; next
    }
    /^[[:space:]]*A: / && have {
      line = $0; sub(/^[[:space:]]*A: /, "", line)
      sub(/ [(]Raw: .*[)]$/, "", line)
      eq = index(line, "=")
      lhs = substr(line, 1, eq - 1)
      value = substr(line, eq + 1)
      if (value ~ /^".*"$/) value = substr(value, 2, length(value) - 2)
      if (lhs ~ /^http:\/\/schemas\.android\.com\/apk\/res\/android:[A-Za-z0-9_]+\(0x0101[0-9a-f]+\)$/) {
        key = lhs
        sub(/^http:\/\/schemas\.android\.com\/apk\/res\/android:/, "", key)
        sub(/\(0x0101[0-9a-f]+\)$/, "", key)
        if (++seen[key] > 1) key = "dup:" key
      } else if (path == "/manifest" && (lhs == "package" || lhs == "platformBuildVersionCode" || lhs == "platformBuildVersionName")) {
        key = lhs
        if (++seen[key] > 1) key = "dup:" key
      } else {
        key = "nonandroid:" lhs
      }
      attrs = attrs "|" key "=" value; next
    }
    END { flush() }
  ' "$1"
}
element_count() {
  el_file=$1
  el_path=$2
  shift 2
  awk -v path="$el_path" -v want="$*" '
    BEGIN { n = split(want, w, " ") }
    index($0, path "|") == 1 { for (i = 1; i <= n; i++) if (index($0, "|" w[i] "|") == 0) next; c++ }
    END { print c + 0 }' "$el_file"
}
expect_elements() {
  el_expected=$1
  shift
  el_got=$(element_count "$@")
  [ "$el_got" = "$el_expected" ] || { echo "Expected $el_expected of [$*], got $el_got" >&2; exit 1; }
}
aab_view() {
  rm -rf "$w/aab-view" "$2"
  mkdir -p "$w/aab-view"
  unzip -q "$1" 'base/manifest/*' 'base/resources.pb' 'base/res/*' -d "$w/aab-view"
  mv "$w/aab-view/base/manifest/AndroidManifest.xml" "$w/aab-view/base/AndroidManifest.xml"
  (cd "$w/aab-view/base" && zip -qr "$2" AndroidManifest.xml resources.pb res)
}
# The accessibility service configuration Android loads for an APK's one AccessibilityService: the
# android:resource of its android.accessibilityservice meta-data, resolved through the APK's own
# resource table (an @0x id in a binary APK, a name in proto format), must be the resource $2
# (xml/<name>) with exactly one file, in the default configuration. That file must filter keys, never
# retrieve window content and ask for nothing else. Checking res/xml/<name>.xml by path alone would pass
# a manifest that points at another XML. tests/release/accessibility-gate.sh runs this function on
# disposable fixtures. PLAN-20261215-remote-keys-addon review finding 9.
check_service_config() {
  sc_apk=$1
  sc_name=$2
  aapt2 dump xmltree --file AndroidManifest.xml "$sc_apk" > "$w/sc-manifest"
  manifest_elements "$w/sc-manifest" > "$w/sc-elements"
  # manifest_elements unwinds N: namespace scopes, so even a service declaring its own xmlns:android
  # (tools/shortcut-service.xml) resolves directly to /manifest/application/service/meta-data.
  sc_ref=$(awk -F'|' '$1 ~ /[/]meta-data$/ && index($0, "|name=android.accessibilityservice|") {
      m++
      if ($1 != "/manifest/application/service/meta-data") bad = 1
      for (i = 2; i <= NF; i++) if (index($i, "resource=") == 1) { print substr($i, 10); n++ } }
    END { if (m != 1 || n != 1 || bad) exit 1 }' "$w/sc-elements") \
    || { echo "Expected one android.accessibilityservice meta-data resource in $sc_apk" >&2; exit 1; }
  aapt2 dump resources "$sc_apk" > "$w/sc-resources"
  sc_file=$(awk -v ref="$sc_ref" -v want="$sc_name" '
      $1 == "Package" || $1 == "type" { in_target = 0; next }
      $1 == "resource" {
        id = $2; name = $3
        in_target = (ref == "@" id || ref == "@" name)
        if (in_target) {
          found++
          if (name != want) bad = 1
        }
        next
      }
      in_target && NF > 0 {
        entries++
        if ($1 == "()" && $2 == "(file)") { print $3; files++ }
        else bad = 1
      }
      END { if (found != 1 || entries != 1 || files != 1 || bad) exit 1 }' "$w/sc-resources") \
    || { echo "android.accessibilityservice in $sc_apk resolves $sc_ref, not one default $sc_name file" >&2; exit 1; }
  aapt2 dump xmltree --file "$sc_file" "$sc_apk" > "$w/sc-service"
  # Validate the raw xmltree directly so XML namespaces and Android framework resource IDs are never
  # stripped: require exactly one <accessibility-service> element, zero child elements, no duplicate
  # attributes, no unqualified/foreign-namespace attributes, and exact allowed android:* attributes/values.
  awk -v want_name="$sc_name" '
    function fail(msg) { print msg > "/dev/stderr"; bad = 1 }
    /^[[:space:]]*$/ { next }
    /^[[:space:]]*T: '\''([[:space:]]|\\n|\\r|\\t)*'\''$/ { next }
    /^[[:space:]]*N: / { next }
    /^[[:space:]]*E: / {
      elems++
      if (elems > 1 || $2 != "accessibility-service") fail("Unexpected element in accessibility service XML: " $0)
      next
    }
    /^[[:space:]]*A: / {
      if (elems != 1) { fail("Attribute outside root element: " $0); next }
      line = $0
      sub(/^[[:space:]]*A: /, "", line)
      sub(/ [(]Raw: .*[)]$/, "", line)
      if (line !~ /^http:\/\/schemas\.android\.com\/apk\/res\/android:[A-Za-z0-9_]+\(0x0101[0-9a-f]+\)=/) {
        fail("Unqualified or non-Android attribute in accessibility service XML: " line)
        next
      }
      sub(/^http:\/\/schemas\.android\.com\/apk\/res\/android:/, "", line)
      eq = index(line, "=")
      lhs = substr(line, 1, eq - 1)
      val = substr(line, eq + 1)
      if (val ~ /^".*"$/) val = substr(val, 2, length(val) - 2)
      lp = index(lhs, "(")
      name = substr(lhs, 1, lp - 1)
      rid = substr(lhs, lp + 1, length(lhs) - lp - 1)
      if (++seen[name] > 1) fail("Duplicate attribute in accessibility service XML: " name)
      if (name == "description" && rid == "0x01010020") next
      if (name == "summary" && rid == "0x010101e9") next
      if (name == "settingsActivity" && rid == "0x01010225") { settings_val = val; next }
      if (name == "accessibilityFeedbackType" && rid == "0x01010382") {
        if (val != "0x00000002") fail("Unexpected accessibilityFeedbackType: " val)
        next
      }
      if (name == "canRetrieveWindowContent" && rid == "0x01010385") {
        if (val != "false") fail("canRetrieveWindowContent must be false, got: " val)
        next
      }
      if (name == "canRequestFilterKeyEvents" && rid == "0x010103d9") {
        if (val != "true") fail("canRequestFilterKeyEvents must be true, got: " val)
        next
      }
      fail("Disallowed accessibility-service attribute " name "(" rid ")=" val)
      next
    }
    { fail("Unexpected xmltree line in accessibility service XML: " $0) }
    END {
      if (elems != 1) fail("Expected exactly one accessibility-service element")
      if (seen["description"] != 1) fail("Missing android:description")
      if (seen["accessibilityFeedbackType"] != 1) fail("Missing android:accessibilityFeedbackType")
      if (seen["canRetrieveWindowContent"] != 1) fail("Missing android:canRetrieveWindowContent")
      if (seen["canRequestFilterKeyEvents"] != 1) fail("Missing android:canRequestFilterKeyEvents")
      if (want_name == "xml/remote_keys_service") {
        if (seen["settingsActivity"] != 1 || settings_val != "co.tbrkr.herald.remote.SetupActivity") {
          fail("Expected android:settingsActivity=co.tbrkr.herald.remote.SetupActivity, got: " settings_val)
        }
      }
      if (bad) exit 1
    }' "$w/sc-service" \
    || { echo "Disallowed accessibility-service XML content in $sc_apk $sc_file" >&2; exit 1; }
}
# Validate the add-on's raw AndroidManifest.xml xmltree without stripping namespaces or resource IDs:
# reject unqualified/foreign-namespace or duplicate attributes anywhere in the manifest, enforce exact
# android:* feature declarations, and require each launcher/receiver/service intent-filter to carry its
# expected action and category inside the same <intent-filter> under the owning component.
check_addon_manifest() {
  am_apk=$1
  aapt2 dump xmltree --file AndroidManifest.xml "$am_apk" > "$w/am-manifest"
  awk '
    function fail(msg) { print msg > "/dev/stderr"; bad = 1 }
    function flush_elem() {
      if (!have) return
      if (path == "/manifest" || path == "/manifest/uses-sdk" || path == "/manifest/queries" \
          || path == "/manifest/queries/package" || path == "/manifest/application" \
          || path == "/manifest/application/service/meta-data") {
        # Allowed structural container / leaf path checked by element/service gates.
      } else if (path == "/manifest/application/meta-data") {
        # bundletool build-apks --mode=universal injects only these two fused-module/splits metadata entries.
        if (attr["name"] != "com.android.dynamic.apk.fused.modules" \
            && attr["name"] != "com.android.vending.splits") {
          fail("Unexpected application meta-data in add-on manifest: name=" attr["name"])
        }
      } else if (path == "/manifest/uses-permission") {
        n_perm++
        if (n_attr != 1 || attr["name"] != "co.tbrkr.herald.permission.REMOTE_BRIDGE") {
          fail("Unexpected or restricted uses-permission in add-on manifest: name=" attr["name"] " attrs=" n_attr)
        }
      } else if (path == "/manifest/uses-feature") {
        n_feat++
        if (n_attr == 2 && attr["name"] == "android.software.leanback" && attr["required"] == "true") feat_leanback++
        else if (n_attr == 2 && attr["name"] == "android.hardware.touchscreen" && attr["required"] == "false") feat_touchscreen++
        else fail("Unexpected uses-feature in add-on manifest: name=" attr["name"] " required=" attr["required"] " attrs=" n_attr)
      } else if (path == "/manifest/application/activity") {
        n_act++
        cur_comp = "activity:" attr["name"]
        if (attr["name"] != ".SetupActivity" || attr["exported"] != "true") {
          fail("Unexpected add-on activity: name=" attr["name"] " exported=" attr["exported"])
        }
      } else if (path == "/manifest/application/service") {
        n_svc++
        cur_comp = "service:" attr["name"]
        if (attr["name"] != ".RemoteKeysService" || attr["exported"] != "true" \
            || attr["permission"] != "android.permission.BIND_ACCESSIBILITY_SERVICE") {
          fail("Unexpected add-on service: name=" attr["name"] " exported=" attr["exported"] " permission=" attr["permission"])
        }
      } else if (path == "/manifest/application/receiver") {
        n_rcv++
        cur_comp = "receiver:" attr["name"]
        if (attr["name"] != ".WakeReceiver" || attr["exported"] != "true" \
            || attr["permission"] != "co.tbrkr.herald.permission.REMOTE_BRIDGE") {
          fail("Unexpected add-on receiver: name=" attr["name"] " exported=" attr["exported"] " permission=" attr["permission"])
        }
      } else if (path ~ /^\/manifest\/application\/(activity|service|receiver)\/intent-filter$/) {
        fi++
        fi_owner[fi] = cur_comp
        fi_nact[fi] = 0; fi_ncat[fi] = 0; fi_nother[fi] = 0
        fi_act[fi] = ""; fi_cat[fi] = ""
      } else if (path ~ /^\/manifest\/application\/(activity|service|receiver)\/intent-filter\/action$/) {
        fi_nact[fi]++
        fi_act[fi] = (fi_act[fi] == "" ? attr["name"] : fi_act[fi] "," attr["name"])
      } else if (path ~ /^\/manifest\/application\/(activity|service|receiver)\/intent-filter\/category$/) {
        fi_ncat[fi]++
        fi_cat[fi] = (fi_cat[fi] == "" ? attr["name"] : fi_cat[fi] "," attr["name"])
      } else {
        fail("Unexpected element in add-on manifest: " path)
      }
      have = 0
    }
    /^[[:space:]]*$/ { next }
    /^[[:space:]]*T: '\''([[:space:]]|\\n|\\r|\\t)*'\''$/ { next }
    /^[[:space:]]*N: / {
      flush_elem()
      ndepth = index($0, "N:")
      while (sp > 0 && level[sp] >= ndepth) sp--
      next
    }
    /^[[:space:]]*E: / {
      flush_elem()
      depth = index($0, "E:")
      while (sp > 0 && level[sp] >= depth) sp--
      sp++; level[sp] = depth; tag[sp] = $2
      path = ""; for (i = 1; i <= sp; i++) path = path "/" tag[i]
      delete seen; delete attr
      n_attr = 0
      have = 1
      next
    }
    /^[[:space:]]*A: / {
      if (!have) { fail("Attribute outside element in add-on manifest: " $0); next }
      n_attr++
      line = $0
      sub(/^[[:space:]]*A: /, "", line)
      sub(/ [(]Raw: .*[)]$/, "", line)
      eq = index(line, "=")
      if (eq == 0) { fail("Malformed attribute in add-on manifest: " line); next }
      lhs = substr(line, 1, eq - 1)
      val = substr(line, eq + 1)
      if (val ~ /^".*"$/) val = substr(val, 2, length(val) - 2)
      if (lhs ~ /^http:\/\/schemas\.android\.com\/apk\/res\/android:[A-Za-z0-9_]+\(0x0101[0-9a-f]+\)$/) {
        name = lhs
        sub(/^http:\/\/schemas\.android\.com\/apk\/res\/android:/, "", name)
        lp = index(name, "(")
        rid = substr(name, lp + 1, length(name) - lp - 1)
        name = substr(name, 1, lp - 1)
        if (++seen[name] > 1) fail("Duplicate android:" name " on " path)
        if ((name == "name" && rid != "0x01010003") \
            || (name == "required" && rid != "0x0101028e") \
            || (name == "exported" && rid != "0x01010010") \
            || (name == "permission" && rid != "0x01010006")) {
          fail("Unexpected framework resource ID for android:" name " (" rid ") on " path)
        }
        attr[name] = val
      } else if (path == "/manifest" && (lhs == "package" || lhs == "platformBuildVersionCode" || lhs == "platformBuildVersionName")) {
        if (++seen[lhs] > 1) fail("Duplicate attribute " lhs " on /manifest")
        attr[lhs] = val
      } else {
        fail("Unqualified or non-Android attribute on " path ": " line)
      }
      next
    }
    { fail("Unexpected xmltree line in add-on manifest: " $0) }
    END {
      flush_elem()
      if (n_perm != 1) {
        fail("Expected exactly 1 unrestricted REMOTE_BRIDGE uses-permission in add-on manifest")
      }
      if (n_feat != 2 || feat_leanback != 1 || feat_touchscreen != 1) {
        fail("Expected exact leanback(required=true) and touchscreen(required=false) uses-feature entries")
      }
      if (n_act != 1 || n_svc != 1 || n_rcv != 1) {
        fail("Expected exactly 1 activity, 1 service and 1 receiver in add-on manifest")
      }
      setup_leanback = 0; setup_launcher = 0; setup_total = 0
      svc_a11y = 0; svc_total = 0
      rcv_wake = 0; rcv_replaced = 0; rcv_total = 0
      for (i = 1; i <= fi; i++) {
        if (fi_nother[i] != 0) fail("Unexpected child element inside intent-filter for " fi_owner[i])
        if (fi_owner[i] == "activity:.SetupActivity") {
          setup_total++
          if (fi_nact[i] == 1 && fi_act[i] == "android.intent.action.MAIN" \
              && fi_ncat[i] == 1 && fi_cat[i] == "android.intent.category.LEANBACK_LAUNCHER") {
            setup_leanback++
          } else if (fi_nact[i] == 1 && fi_act[i] == "android.intent.action.MAIN" \
              && fi_ncat[i] == 1 && fi_cat[i] == "android.intent.category.LAUNCHER") {
            setup_launcher++
          } else {
            fail("Unexpected .SetupActivity intent-filter: actions=" fi_act[i] " categories=" fi_cat[i])
          }
        } else if (fi_owner[i] == "service:.RemoteKeysService") {
          svc_total++
          if (fi_nact[i] == 1 && fi_act[i] == "android.accessibilityservice.AccessibilityService" && fi_ncat[i] == 0) {
            svc_a11y++
          } else {
            fail("Unexpected .RemoteKeysService intent-filter: actions=" fi_act[i] " categories=" fi_cat[i])
          }
        } else if (fi_owner[i] == "receiver:.WakeReceiver") {
          rcv_total++
          if (fi_nact[i] == 1 && fi_act[i] == "co.tbrkr.herald.action.BRIDGE_WAKE" && fi_ncat[i] == 0) {
            rcv_wake++
          } else if (fi_nact[i] == 1 && fi_act[i] == "android.intent.action.MY_PACKAGE_REPLACED" && fi_ncat[i] == 0) {
            rcv_replaced++
          } else {
            fail("Unexpected .WakeReceiver intent-filter: actions=" fi_act[i] " categories=" fi_cat[i])
          }
        } else {
          fail("Unexpected intent-filter owner: " fi_owner[i])
        }
      }
      if (setup_total != 2 || setup_leanback != 1 || setup_launcher != 1) {
        fail("Expected .SetupActivity to have exact MAIN+LEANBACK_LAUNCHER and MAIN+LAUNCHER intent-filters")
      }
      if (svc_total != 1 || svc_a11y != 1) {
        fail("Expected .RemoteKeysService to have exact AccessibilityService intent-filter")
      }
      if (rcv_total != 2 || rcv_wake != 1 || rcv_replaced != 1) {
        fail("Expected .WakeReceiver to have exact BRIDGE_WAKE and MY_PACKAGE_REPLACED intent-filters")
      }
      if (bad) exit 1
    }' "$w/am-manifest" \
    || { echo "Disallowed add-on manifest content in $am_apk" >&2; exit 1; }
}
# Every Herald build declares the add-on bridge and the shortcut activity; only the add-on may bind.
bridge_declared() {
  aapt2 dump xmltree --file AndroidManifest.xml "$1" > "$w/bridge-dump"
  manifest_elements "$w/bridge-dump" > "$w/bridge-elements"
  expect_elements 1 "$w/bridge-elements" /manifest/permission name=co.tbrkr.herald.permission.REMOTE_BRIDGE
  expect_elements 1 "$w/bridge-elements" /manifest/permission name=co.tbrkr.herald.permission.REMOTE_BRIDGE \
    protectionLevel=0x00000002
  awk -F'|' '
    {
      if (in_perm) {
        if ($1 ~ /^\/manifest\/permission\//) { bad = 1; next }
        in_perm = 0
      }
      if ($1 == "/manifest/permission" && index($0, "|name=co.tbrkr.herald.permission.REMOTE_BRIDGE|")) {
        m++
        in_perm = 1
        if (NF != 4 || !index($0, "|protectionLevel=0x00000002|")) bad = 1
      }
    }
    END { if (m != 1 || bad) exit 1 }' "$w/bridge-elements" \
    || { echo "Restricted or malformed REMOTE_BRIDGE permission definition in $1" >&2; exit 1; }
  expect_elements 1 "$w/bridge-elements" /manifest/uses-permission name=co.tbrkr.herald.permission.REMOTE_BRIDGE
  expect_elements 0 "$w/bridge-elements" /manifest/uses-permission-sdk-23 name=co.tbrkr.herald.permission.REMOTE_BRIDGE
  awk -F'|' '
    {
      if (in_uses) {
        if ($1 ~ /^\/manifest\/uses-permission\//) { bad = 1; next }
        in_uses = 0
      }
      if ($1 == "/manifest/uses-permission" && index($0, "|name=co.tbrkr.herald.permission.REMOTE_BRIDGE|")) {
        in_uses = 1
        if ($0 == "/manifest/uses-permission|name=co.tbrkr.herald.permission.REMOTE_BRIDGE|") m++
        else bad = 1
      }
    }
    END { if (m != 1 || bad) exit 1 }' "$w/bridge-elements" \
    || { echo "Expected unrestricted REMOTE_BRIDGE uses-permission (no maxSdkVersion, extra attrs or child elements) in $1" >&2; exit 1; }
  expect_elements 1 "$w/bridge-elements" /manifest/application/service name=.RemoteBridgeService
  expect_elements 1 "$w/bridge-elements" /manifest/application/service name=.RemoteBridgeService \
    permission=co.tbrkr.herald.permission.REMOTE_BRIDGE exported=true
  expect_elements 1 "$w/bridge-elements" /manifest/application/activity name=.ShortcutActivity exported=true
  expect_elements 1 "$w/bridge-elements" /manifest/queries/package name=co.tbrkr.herald.remote
}
aab_view "$w/herald.aab" "$w/herald-aab-view.apk"
aab_view "$w/herald-play-remote.aab" "$w/play-remote-aab-view.apk"
for artifact in "$w/herald.apk" "$w/herald-remote-shortcut.apk" "$universal" "$w/herald-aab-view.apk" \
    "$play_remote_universal" "$w/play-remote-aab-view.apk"; do
  bridge_declared "$artifact"
  # Android 9 turns the screen on only when the manifest or a window flag asks for it.
  expect_elements 1 "$w/bridge-elements" /manifest/application/activity name=.WakeActivity exported=false \
    turnScreenOn=true showWhenLocked=true
done
echo "CHECK standard, remote-shortcut and universal APKs and both play AABs declare the signature bridge and ShortcutActivity"
check_service_config "$w/herald-remote-shortcut.apk" xml/monitor_shortcut
echo "CHECK remote-shortcut APK's MonitorShortcut loads xml/monitor_shortcut: key filtering, no window content"
for artifact in "$play_remote_universal" "$w/play-remote-aab-view.apk"; do
  check_service_config "$artifact" xml/monitor_shortcut
done
# The remote-buttons bundle is the play AAB plus one service element: with that element cut out, Google's own
# dump of its manifest is the other bundle's line for line. The dump leaves a blank line where the element was.
awk -v cut="$w/play-remote-service" '
  /^[[:space:]]*<service[[:space:]]/ && index($0, "android:name=\".MonitorShortcut\"") { inside = 1; n++ }
  inside { print > cut }
  !inside && NF { print }
  inside && /<\/service>/ { inside = 0 }
  END { if (n != 1 || inside) exit 1 }
' "$w/play-remote-bundle-manifest" > "$w/play-remote-without-service" \
  || { echo "Expected one MonitorShortcut service in the play-remote AAB" >&2; exit 1; }
awk 'NF' "$w/bundle-manifest" | diff - "$w/play-remote-without-service" >&2 \
  || { echo "The play-remote AAB manifest differs from the play AAB beyond the shortcut service" >&2; exit 1; }
[ "$(grep -c '<[a-z]' "$w/play-remote-service")" = 4 ] \
  || { echo "Unexpected elements in the play-remote shortcut service" >&2; cat "$w/play-remote-service" >&2; exit 1; }
echo "CHECK play-remote AAB declares only the shortcut service on top of the play AAB"
for resource in res/font/mdi.ttf res/raw/mdi_license.txt; do
  for artifact in "$universal" "$play_remote_universal" "$w/herald.apk" "$w/herald-remote-shortcut.apk" \
      "$w/herald.aab" "$w/herald-play-remote.aab"; do
    entry="$resource"
    case "$artifact" in *.aab) entry="base/$resource" ;; esac
    unzip -p "$artifact" "$entry" > "$w/resource"
    cmp "/src/app/${resource}" "$w/resource"
  done
done
echo "CHECK MDI font and license in APK, AAB and universal APK"
echo "CHECK aab upload signature and universal apk"

# ---- Herald Remote Keys add-on (co.tbrkr.herald.remote), PLAN-20261215-remote-keys-addon T04 ----
# Built in its own $w/rk-* directories from addon/remote-keys plus the four shared pure-Java files,
# against android.jar only: no Paho, Media3 or Play Billing, and no other Herald class.
rk=/src/addon/remote-keys
rk_manifest=$w/rk-manifest.xml
rk_module=$w/rk-module
mkdir -p "$w/rk-gen" "$w/rk-proto-gen" "$w/rk-classes" "$w/rk-dex" "$rk_module/manifest" "$rk_module/dex"
# One version for both apps: app/AndroidManifest.xml's versionCode and versionName.
app_code=$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$base_manifest")
app_name=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$base_manifest")
case "$app_code" in ''|*[!0-9]*) echo "no versionCode in $base_manifest" >&2; exit 1 ;; esac
case "$app_name" in ''|*[!0-9A-Za-z.-]*) echo "no versionName in $base_manifest" >&2; exit 1 ;; esac
awk -v code="$app_code" -v name="$app_name" '
  { codes += gsub(/android:versionCode="[^"]*"/, "android:versionCode=\"" code "\"")
    names += gsub(/android:versionName="[^"]*"/, "android:versionName=\"" name "\"")
    print }
  END { if (codes != 1 || names != 1) exit 1 }
' "$rk/AndroidManifest.xml" > "$rk_manifest"
aapt2 compile --dir "$rk/res" -o "$w/rk-res.zip"
aapt2 link --manifest "$rk_manifest" -I "$AJ" "$w/rk-res.zip" --min-sdk-version 26 --target-sdk-version 36 \
  -o "$w/rk-base.apk" --java "$w/rk-gen" --emit-ids "$w/rk-ids.txt"
aapt2 link --manifest "$rk_manifest" -I "$AJ" "$w/rk-res.zip" --min-sdk-version 26 --target-sdk-version 36 \
  --proto-format -o "$w/rk-proto.apk" --java "$w/rk-proto-gen" --stable-ids "$w/rk-ids.txt" --emit-ids "$w/rk-proto-ids.txt"
sort "$w/rk-ids.txt" > "$w/rk-ids.sorted"
sort "$w/rk-proto-ids.txt" | cmp "$w/rk-ids.sorted" -
diff -r "$w/rk-gen" "$w/rk-proto-gen" >&2
{
  find "$rk/src" "$w/rk-gen" -name '*.java'
  for shared in KeyPolicy RemoteKeys Json RemoteBridgeContract; do echo "$p/$shared.java"; done
} > "$w/rk-sources"
javac -source 11 -target 11 -Xlint:-options -cp "$AJ" -d "$w/rk-classes" @"$w/rk-sources"
jar cf "$w/rk.jar" -C "$w/rk-classes" .
d8 --lib "$AJ" --min-api 26 --output "$w/rk-dex" "$w/rk.jar"
(cd "$w/rk-dex" && zip -q "$w/rk-base.apk" classes*.dex)
sign_apk "$w/rk-base.apk" "$w/herald-remote-keys.apk"
unzip -q "$w/rk-proto.apk" -d "$rk_module"
mv "$rk_module/AndroidManifest.xml" "$rk_module/manifest/"
cp "$w"/rk-dex/classes*.dex "$rk_module/dex/"
(cd "$rk_module" && zip -qr "$w/rk-base.zip" .)
bundletool build-bundle --modules="$w/rk-base.zip" --output="$w/rk-unsigned.aab"
jarsigner -keystore /keys/upload.jks -storepass:file /keys/upload.pass -keypass:file /keys/upload.pass \
  -signedjar "$w/herald-remote-keys.aab" "$w/rk-unsigned.aab" upload
echo "CHECK remote keys add-on compiled apart from the app's libraries"

# The add-on's universal APK, built from its AAB in its own directory.
mkdir -p "$w/rk-universal/dex" "$w/rk-apk-dex"
bundletool build-apks --bundle="$w/herald-remote-keys.aab" --output="$w/rk-universal/rk.apks" --mode=universal \
  --ks=/keys/release.jks --ks-key-alias=herald --ks-pass=file:/keys/release.pass \
  --key-pass=file:/keys/release.pass
unzip -q "$w/rk-universal/rk.apks" universal.apk -d "$w/rk-universal"
rk_universal=$w/rk-universal/universal.apk
aab_view "$w/herald-remote-keys.aab" "$w/rk-aab-view.apk"
# Same version as Herald: the APK Herald users install next to it.
herald_code=$(sed -n "s/^package: .* versionCode='\([^']*\)'.*/\1/p" "$w/badging")
herald_name=$(sed -n "s/^package: .* versionName='\([^']*\)'.*/\1/p" "$w/badging")
[ "$herald_code" = "$app_code" ] && [ "$herald_name" = "$app_name" ] || { echo "herald.apk version differs from its manifest" >&2; exit 1; }
for artifact in "$w/herald-remote-keys.apk" "$rk_universal" "$w/rk-aab-view.apk"; do
  aapt2 dump xmltree --file AndroidManifest.xml "$artifact" > "$w/rk-dump"
  manifest_elements "$w/rk-dump" > "$w/rk-elements"
  expect_elements 1 "$w/rk-elements" /manifest package=co.tbrkr.herald.remote versionCode="$app_code" versionName="$app_name"
  expect_elements 1 "$w/rk-elements" /manifest/uses-sdk minSdkVersion=26 targetSdkVersion=36
  # Its one permission is Herald's bridge permission, which it uses and never defines.
  expect_elements 1 "$w/rk-elements" /manifest/uses-permission
  expect_elements 1 "$w/rk-elements" /manifest/uses-permission name=co.tbrkr.herald.permission.REMOTE_BRIDGE
  expect_elements 0 "$w/rk-elements" /manifest/uses-permission-sdk-23
  expect_elements 0 "$w/rk-elements" /manifest/permission
  expect_elements 1 "$w/rk-elements" /manifest/uses-feature name=android.software.leanback required=true
  expect_elements 1 "$w/rk-elements" /manifest/uses-feature name=android.hardware.touchscreen required=false
  expect_elements 1 "$w/rk-elements" /manifest/queries/package
  expect_elements 1 "$w/rk-elements" /manifest/queries/package name=co.tbrkr.herald
  expect_elements 0 "$w/rk-elements" /manifest/queries/intent
  expect_elements 1 "$w/rk-elements" /manifest/application/service
  expect_elements 1 "$w/rk-elements" /manifest/application/service name=.RemoteKeysService exported=true \
    permission=android.permission.BIND_ACCESSIBILITY_SERVICE
  expect_elements 1 "$w/rk-elements" /manifest/application/service/intent-filter/action \
    name=android.accessibilityservice.AccessibilityService
  expect_elements 1 "$w/rk-elements" /manifest/application/service/meta-data name=android.accessibilityservice
  expect_elements 1 "$w/rk-elements" /manifest/application/receiver name=.WakeReceiver exported=true \
    permission=co.tbrkr.herald.permission.REMOTE_BRIDGE
  expect_elements 1 "$w/rk-elements" /manifest/application/receiver/intent-filter/action \
    name=co.tbrkr.herald.action.BRIDGE_WAKE
  expect_elements 1 "$w/rk-elements" /manifest/application/receiver/intent-filter/action \
    name=android.intent.action.MY_PACKAGE_REPLACED
  expect_elements 1 "$w/rk-elements" /manifest/application/activity name=.SetupActivity exported=true
  expect_elements 1 "$w/rk-elements" /manifest/application/activity/intent-filter/category \
    name=android.intent.category.LEANBACK_LAUNCHER
  expect_elements 1 "$w/rk-elements" /manifest/application/activity/intent-filter/category \
    name=android.intent.category.LAUNCHER
  for value in android.permission.INTERNET android.permission.PACKAGE_USAGE_STATS android.permission.READ_TV_LISTINGS \
      android.permission.BIND_NOTIFICATION_LISTENER_SERVICE android.permission.QUERY_ALL_PACKAGES \
      android.permission.SYSTEM_ALERT_WINDOW android.permission.REQUEST_INSTALL_PACKAGES com.android.vending.BILLING \
      android.service.notification.NotificationListenerService; do
    [ "$(token_count "$w/rk-dump" "$value")" = "0" ] || { echo "Unexpected $value in $artifact" >&2; exit 1; }
  done
  [ "$(token_count "$w/rk-dump" android.permission.BIND_ACCESSIBILITY_SERVICE)" = "1" ] \
    || { echo "Expected one BIND_ACCESSIBILITY_SERVICE guard in $artifact" >&2; exit 1; }
  if grep -Fq isAccessibilityTool "$w/rk-dump"; then echo "Unexpected isAccessibilityTool in $artifact" >&2; exit 1; fi
  # Raw AndroidManifest.xml namespace/duplicate/intent-filter invariants and resolved service XML.
  check_addon_manifest "$artifact"
  check_service_config "$artifact" xml/remote_keys_service
done
for apk in "$w/herald-remote-keys.apk" "$rk_universal"; do
  aapt2 dump badging "$apk" > "$w/rk-badging"
  grep -Fxq "minSdkVersion:'26'" "$w/rk-badging"
  grep -Fxq "targetSdkVersion:'36'" "$w/rk-badging"
  grep -Eq "^[[:space:]]*uses-feature: name='android[.]software[.]leanback'$" "$w/rk-badging"
  grep -Fxq "provides-component:'accessibility'" "$w/rk-badging"
  # Release-signed like herald.apk, so Android grants it Herald's signature permission.
  "$BT/apksigner" verify --print-certs "$apk" > "$w/rk-apk-signer"
  grep -Fxq "Signer #1 certificate SHA-256 digest: $release_digest" "$w/rk-apk-signer"
  [ "$(grep -c '^Signer #[0-9]* certificate SHA-256 digest: ' "$w/rk-apk-signer")" = "1" ] || { echo "Expected one signer for $apk" >&2; exit 1; }
done
jarsigner -verify "$w/herald-remote-keys.aab" > "$w/rk-verification"
grep -Fxq 'jar verified.' "$w/rk-verification"
keytool -printcert -jarfile "$w/herald-remote-keys.aab" > "$w/rk-signer"
rk_signer=$(sed -n 's/^[[:space:]]*SHA256: //p' "$w/rk-signer" | tr -d ':' | tr 'A-F' 'a-f')
[ "$rk_signer" = "$upload_digest" ] && [ "$rk_signer" != "$release_digest" ] \
  || { echo "herald-remote-keys.aab is not signed with the upload key" >&2; exit 1; }
# The APK, the AAB's universal APK and the build carry the same code, and only the add-on's own.
unzip -q "$w/herald-remote-keys.apk" 'classes*.dex' -d "$w/rk-apk-dex"
unzip -q "$rk_universal" 'classes*.dex' -d "$w/rk-universal/dex"
diff -qr "$w/rk-dex" "$w/rk-apk-dex"
diff -qr "$w/rk-dex" "$w/rk-universal/dex"
dexdump "$w"/rk-dex/classes*.dex | sed -n "s/^  Class descriptor  : '\(.*\)'$/\1/p" > "$w/rk-classes.txt"
grep -Fxq 'Lco/tbrkr/herald/remote/RemoteKeysService;' "$w/rk-classes.txt"
if grep -Ev '^Lco/tbrkr/herald/remote/[A-Za-z0-9_$-]+;$|^Lco/tbrkr/herald/(Json|KeyPolicy|RemoteBridgeContract|RemoteKeys)([$][A-Za-z0-9_$]+)?;$' \
    "$w/rk-classes.txt" >&2; then
  echo "Unexpected classes in the Herald Remote Keys dex" >&2
  exit 1
fi
# The bridge tests' Android doubles and harness stay out of every dex.
for listing in "$w/dexdump" "$w/play-dexdump"; do
  if grep -E "Class descriptor  : 'L(android/(os|content|view|graphics|widget|accessibilityservice)/|co/tbrkr/herald/(BridgeWire|BridgeHostTest|MjpegPlayerTest|MqttLinkTest)[;$]|co/tbrkr/herald/remote/RemoteKeysServiceTest[;$])" \
      "$listing" >&2; then
    echo "A test double is in $listing" >&2
    exit 1
  fi
done
if grep -E '^L(android/|co/tbrkr/herald/remote/RemoteKeysServiceTest;)' "$w/rk-classes.txt" >&2; then
  echo "A test double is in the Herald Remote Keys dex" >&2
  exit 1
fi
echo "CHECK remote keys APK, AAB and universal APK manifests, resolved service XML, version, signing keys and dex"

cp "$w/herald.apk" "$w/herald-remote-shortcut.apk" /out/
cp "$universal" "$play_remote_universal" "$w/herald.aab" "$w/herald-play-remote.aab" /out/
cp "$w/herald-remote-keys.apk" "$w/herald-remote-keys.aab" /out/
BUILD

[ -s "$out/herald.apk" ] || { echo "no APK was built" >&2; exit 1; }
[ -s "$out/herald.aab" ] && [ -s "$out/herald-play-remote.aab" ] || { echo "no Google Play AABs were built" >&2; exit 1; }
[ -s "$out/herald-remote-keys.apk" ] && [ -s "$out/herald-remote-keys.aab" ] \
  || { echo "no Herald Remote Keys APK and AAB were built" >&2; exit 1; }
echo "apk size $(wc -c < "$out/herald.apk")"
echo "built $out/herald.apk version $version"
echo "built $out/herald.aab and $out/herald-play-remote.aab"
echo "built $out/herald-remote-keys.apk and $out/herald-remote-keys.aab version $version"
