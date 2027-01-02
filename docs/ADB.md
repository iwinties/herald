# Advanced ADB installation

Use this guide to install from a computer or set up a TV without its remote. For a regular install, follow the [TV setup guide](SETUP.md#sideload-the-tv-app).

Turn on developer options and debugging on the TV. On Fire TV, open **Settings → My Fire TV → About**, select the device name 7 times, and turn on **Developer Options → ADB Debugging**.

- **Wireless.** Choose **Wireless debugging → Pair device with pairing code**. Run `adb pair <tv>:<pairing-port>` and enter the code at the prompt. For the next step, use the **connection** port on the Wireless debugging screen.
- **USB.** Approve your computer on the TV and use the serial from `adb devices`.

On your computer, install Android platform-tools (`adb` on PATH) and either `aapt2` or `sha256sum`. Choose the command for your edition.

```sh
tools/install-adb.sh 192.0.2.10
# Use this edition for physical remote shortcuts, learned keys, and TV foreground-app / now-playing state.
tools/install-adb.sh '<tv>:<connection-port>' --apk 'herald-<version>-remote-shortcut.apk'
```

The helper defaults to TCP port 5555 for a bare host and to `out/herald.apk` (Standard). It installs or updates Herald in place (`adb install -r`) so an existing TV keeps its settings, pairings and [original Free limits](MIGRATION.md#keep-your-original-free-limits) when the package and signing identity match, then checks the package path and installed version against the APK. Without `aapt2`, it compares the installed and source checksums before reporting the version. Both editions use the same app ID. Choose the edition you want to keep and avoid uninstalling before updating.

Add `--start-receiving` to grant overlay access and battery exemption, open Setup, request receiving and check the running version over pinned HTTPS. You’ll also need curl, OpenSSL, Python 3, sha256sum, base64 and timeout. USB uses a temporary port forward. If you changed Herald’s API port, pass it separately from the ADB port.

```sh
tools/install-adb.sh '<serial>' --start-receiving
tools/install-adb.sh '<tv>:<connection-port>' --start-receiving --port 8080
```

To pair without reading a code from the screen, add `--bootstrap` on a TV that has no paired clients. It prints a one-time `hb_…` secret that works for 10 minutes. `--bootstrap-client <name>` limits it to one client. [Redeem it through the API](API.md#post-v1pairredeem)

**Without local platform-tools**, place the release APK and checksum file under `out/`. Use the Docker image from `tools/build.sh`. Run these Bash commands with your address and release version. If wireless debugging asks for pairing, run `tools/adb.sh pair '<tv>:<pairing-port>'` after starting the container.

```bash
set -eo pipefail
serial=192.0.2.10:5555
version=0.15.6  # Set this to the release you downloaded.
apk="herald-$version.apk"  # Or herald-$version-remote-shortcut.apk
(cd out && sha256sum -c "$apk.sha256")
tools/adb.sh start
trap 'tools/adb.sh stop' EXIT
tools/adb.sh connect "$serial"
tools/adb.sh -s "$serial" install -r "/apk/$apk"
installed=$(tools/adb.sh -s "$serial" shell pm path co.tbrkr.herald | tr -d '\r')
[[ $installed == package:/* ]]
device_hash=$(tools/adb.sh -s "$serial" shell sha256sum "${installed#package:}")
release_hash=$(sha256sum <"out/$apk")
[[ ${device_hash%% *} == "${release_hash%% *}" ]] || { echo "Installed APK differs" >&2; exit 1; }
tools/adb.sh stop
trap - EXIT
```

The container sees the host’s `out/herald-<version>.apk` as `/apk/herald-<version>.apk`. After the checksum matches, open Herald and follow Setup on the TV.

> **Home Assistant updates.** Enable classic network debugging (usually port `5555`) or Android 11+ **Wireless debugging** (integration `0.15.0+`; requires Wi-Fi, Android disables it on Ethernet) on a trusted network and open **Configure → TV settings → TV app updates (ADB)** on each paired TV. In Wireless debugging mode, Home Assistant pairs with the TV’s 6-digit code, finds the current port over mDNS (`_adb-tls-connect._tcp`, with a manual port fallback when mDNS cannot reach the TV), and connects over TLS 1.3. Turn on **Disable adb authorization timeout** in Developer options so Android does not revoke the paired key after 7 unused days. Enabling ADB updates also enables [daily updates including published prereleases](SETUP.md#automatic-tv-updates) by default, including on existing connections. Clear the daily option for manual updates from `update.<tv>_herald_app`. Home Assistant verifies the SHA-256 hash and pinned signing certificate. You can reuse `/config/.storage/androidtv_adbkey`. [Setup and verification](HOME_ASSISTANT.md#updates-and-recovery)

**Series and episode (optional).** The Remote shortcut edition can fill in what an app leaves out of its playback details, from Android TV’s Watch Next list. It needs app access and one extra grant: `adb shell pm grant co.tbrkr.herald android.permission.READ_TV_LISTINGS`. Fire TV has no such list. [What Herald reads](PRIVACY.md#tv-apps-and-media)

**Manual setup.** Connect to the TV, install the verified APK and enable receiving. For container ADB, keep the container running, replace `adb` with `tools/adb.sh` and use the path under `/apk/`. Finish with `tools/adb.sh stop`.

```bash
set -eo pipefail
serial=192.0.2.10:5555
version=0.15.6  # Set this to the release you downloaded.
apk="herald-$version.apk"  # Or herald-$version-remote-shortcut.apk
sha256sum -c "$apk.sha256"
adb connect "$serial"
adb -s "$serial" install -r "$apk"
adb -s "$serial" shell appops set --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW allow
adb -s "$serial" shell cmd appops write-settings
adb -s "$serial" shell dumpsys deviceidle whitelist +co.tbrkr.herald
adb -s "$serial" shell cmd appops set --user 0 co.tbrkr.herald android:auto_start allow || true  # TCL only
adb -s "$serial" shell am start -W -n co.tbrkr.herald/.SettingsActivity
result=$(adb -s "$serial" shell am broadcast -a co.tbrkr.herald.action.ENABLE_RECEIVING \
  -n co.tbrkr.herald/.ShellReceiver)
printf '%s\n' "$result"
[[ $result =~ result=-1([^0-9]|$) ]] || { echo "Start refused" >&2; exit 1; }
```

After `result=-1`, check that the receiver started. Use the TV’s native address and port in the first Bash block of the [API guide](API.md). Compare the fingerprint with **Pairing & clients** on the TV. In the same shell, verify the running version with the pin.

```bash
curl -q --noproxy '*' --insecure --pinnedpubkey "sha256//${pin:?verified pin required}" -fsS "$box/v1/info" |
  jq -e --arg version "$version" '.app == "herald" and .api == 2 and .version == $version'
```

For USB, use your connected serial and omit `adb connect`. Before the API guide’s bootstrap, run `adb -s "$serial" forward tcp:0 tcp:7979` and use `127.0.0.1:<returned-port>` as the address. After the pinned check, remove the forward with `adb -s "$serial" forward --remove tcp:<returned-port>`, substituting the actual port.
