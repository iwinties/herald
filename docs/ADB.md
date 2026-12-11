# Advanced ADB installation

For a typical install, follow the [TV setup guide](SETUP.md#sideload-the-tv-app). These options are for installing from a computer or provisioning a box without its remote.

Enable developer options and debugging on the box. If using **Wireless debugging → Pair device with pairing code**, run `adb pair <box>:<pairing-port>` and enter the code at the prompt. Then use the **connection** port shown on the Wireless debugging screen. For a USB connection, approve the computer on the TV and use the serial listed by `adb devices`.

From a computer with Android platform-tools (`adb` on PATH) and either `aapt2` or `sha256sum`:

```sh
tools/install-adb.sh 192.0.2.10
# Use this edition for physical remote shortcuts, learned keys, and TV foreground-app / now-playing state.
tools/install-adb.sh '<box>:<connection-port>' --apk 'herald-0.7.6-remote-shortcut.apk'
```

The helper defaults to TCP 5555 for a bare host and to `out/herald.apk`. It installs or updates the package and checks the package path and installed version against the APK. When `aapt2` is unavailable, it checks that the installed APK matches the source checksum before reporting its version. For an update, select the same edition you want to keep. Both editions use the same app ID.

For full ADB setup, add `--start-receiving`. This also requires curl, OpenSSL, Python 3, sha256sum, base64 and timeout. It grants overlay access and the battery exemption, opens Setup, requests receiving and checks the running version over pinned HTTPS. For a USB serial it uses a temporary port forward. If you changed Herald's native API port, pass that port separately from the ADB connection port.

```sh
tools/install-adb.sh '<serial>' --start-receiving
tools/install-adb.sh '<box>:<connection-port>' --start-receiving --port 8080
```

**Without platform-tools on the host.** Place the release APK and its checksum file in the checkout’s `out/` directory. With the Docker image from `tools/build.sh` available, run these Bash commands, substituting your connection address and release version. For wireless debugging, use `tools/adb.sh pair '<box>:<pairing-port>'` after starting the container if the TV asks for pairing.

```bash
set -eo pipefail
serial=192.0.2.10:5555
version=0.7.6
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

> **Prefer one-click updates from Home Assistant?** Once Herald is installed and Network Debugging is enabled, you can turn on **Configure → TV app updates (ADB)** on each paired TV in Home Assistant to download, verify (SHA-256 + pinned release certificate), and install new GitHub releases directly from `update.<tv>_herald_app` (supports reusing `/config/.storage/androidtv_adbkey`). See [Home Assistant integration](HOME_ASSISTANT.md#what-the-integration-provides).

**Manual installation and start.** With platform-tools on the host, connect to the box, install the verified APK and enable receiving as follows. With container ADB, keep the container running for these steps, substitute `tools/adb.sh` for `adb` and use the APK path under `/apk/`. Run `tools/adb.sh stop` when finished.

```bash
set -eo pipefail
serial=192.0.2.10:5555
version=0.7.6  # Set this to the release you downloaded.
apk="herald-$version.apk"  # Or herald-$version-remote-shortcut.apk
sha256sum -c "$apk.sha256"
adb connect "$serial"
adb -s "$serial" install -r "$apk"
adb -s "$serial" shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow
adb -s "$serial" shell dumpsys deviceidle whitelist +co.tbrkr.herald
adb -s "$serial" shell am start -W -n co.tbrkr.herald/.SettingsActivity
result=$(adb -s "$serial" shell am broadcast -a co.tbrkr.herald.action.ENABLE_RECEIVING \
  -n co.tbrkr.herald/.ShellReceiver)
printf '%s\n' "$result"
[[ $result =~ result=-1([^0-9]|$) ]] || { echo "Start refused" >&2; exit 1; }
```

After `result=-1`, verify that the listener actually started. In the [API guide](API.md), run the first Bash block with the native address and port, and compare its fingerprint with **Pairing & clients** on the TV. In the same shell, check the running version with the verified pin:

```bash
curl -q --noproxy '*' --insecure --pinnedpubkey "sha256//${pin:?verified pin required}" -fsS "$box/v1/info" |
  jq -e --arg version "$version" '.app == "herald" and .api == 2 and .version == $version'
```

For USB, use your connected serial and omit `adb connect`. Before the API guide’s bootstrap, run `adb -s "$serial" forward tcp:0 tcp:7979` and use `127.0.0.1:<returned-port>` as the address. After the pinned check, remove the forward with `adb -s "$serial" forward --remove tcp:<returned-port>`, substituting the actual port.
