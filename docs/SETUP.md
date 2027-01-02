# Install and pair Herald

Start with the device that plays your show. Connect it to the same network as your phone or Home Assistant.

| TV | Requirements | Install |
|---|---|---|
| Android TV or Google TV | Android 8 or later | [Google Play](#android-tv-and-fire-tv) · [APK](#sideload-the-tv-app) |
| Amazon Fire TV | Fire OS 7 or 8 | [Install and allow overlays](#amazon-fire-tv) |
| Samsung Tizen (Preview) | Tizen 4.0 or later, free Samsung account | [Samsung installer](#samsung-tizen) |
| LG webOS (Preview) | webOS TV 22 or later, Developer Mode or Homebrew | [LG installer](#lg-webos) |

Already installed? [Pair your phone](#connect-a-phone) · [Add Home Assistant](HOME_ASSISTANT.md#install) · [Connect a script](API.md#pairing-and-device-identity) · [Update Herald](#updating-herald)

[Watch the two-minute setup video](https://youtu.be/w-hY7ra9Dtk)

## Android TV and Fire TV

On Android TV or Google TV, install [Herald from Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald). Open Herald and [show a test card](#set-up-with-the-remote). Google Play handles updates. For remote buttons, also install [Herald Remote Keys](#herald-remote-keys-add-on).

Using Fire TV? [Follow the Fire TV steps](#amazon-fire-tv).

### Sideload the TV app

Use this option if Google Play is unavailable, you want the Remote shortcut edition or you already use an APK. Keep your existing edition when updating.

1. On your TV, open **Downloader by AFTVnews**. Enter **7352769** for Standard, or choose another edition below. You can also transfer an APK from the [release page](https://github.com/iwinties/herald/releases/latest).
2. Open the APK. If asked, allow **Install unknown apps** for Downloader or your file manager, then reopen the APK.
3. Choose **Install** or **Update**, then **Open**. You can turn the installer permission off again.
4. [Show a test card and start receiving](#set-up-with-the-remote).

<details>
<summary>Other editions and remote shortcuts</summary>

Use **9414112** for Remote shortcut or **9247254** for the Remote Keys add-on. Keep the same edition for updates.

| Edition | What it includes |
|---|---|
| **Standard** · `herald-<version>.apk` | Alerts, announcements, cameras, clock, status chips, the HUD, Home Assistant controls and the app list. Pro adds app launch and `AudioManager` controls. Standard omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Everything in Standard, plus remote keys (Accessibility), the current app (Usage Access) and media details and artwork (Notification Access). You choose which permissions to allow. |
| **Herald Remote Keys add-on** · [Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote) or `herald-<version>-remote-keys.apk` | A separate app for Standard or Herald from Google Play. It adds the remote shortcut, remote keys and Home and Back commands (Accessibility). It has no internet access. [Set it up](#herald-remote-keys-add-on) |

To switch between Standard and Remote shortcut, open the other APK and choose **Update**. If Android asks you to uninstall Herald, cancel to keep your data. If you switch back to Remote shortcut, open **Remote → Remote shortcut** and turn on Accessibility again if prompted.

</details>

Keep **Google Play Protect** on. It checks APKs separately from **Install unknown apps**. Enhanced Fraud Protection may warn you or block installation, especially for apps that declare Accessibility or Notification Listener permissions. Standard omits those permissions, but results vary by device. No Herald APK or bundle declares `REQUEST_INSTALL_PACKAGES`.

### Set up with the remote

Open **Herald → Setup**. Turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**. The TV shows its address. Receiving stays on after restarts and updates. If cards don’t appear, check the overlay permission here first.

On Fire TV, if there’s no overlay setting, choose **Start receiving**, then **Pairing & clients → Pair an app or script**. Pair in Home Assistant and use its [ADB repair](HOME_ASSISTANT.md#what-the-integration-provides) to allow overlays. You can also run `adb shell appops set --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW allow` from a connected computer.

When the test card appears over your show, [pair your phone](#connect-a-phone) or [add the TV to Home Assistant](HOME_ASSISTANT.md#install).

### Install with ADB

On a computer with Android platform-tools, connect over USB or wireless debugging. Use your TV’s serial and the APK filename.

```sh
adb devices
adb -s SERIAL install -r herald-VERSION.apk
```

Open Herald and follow [Set up with the remote](#set-up-with-the-remote). For wireless pairing, checksum verification or installation without a remote, see [Advanced ADB installation](ADB.md).

## Amazon Fire TV

Check **Settings → My Fire TV → About**. Use Fire OS 7 or 8. Fire OS 6 and earlier and Vega OS can’t run Herald.

[Install with Downloader](#sideload-on-fire-tv) · [Allow overlays](#first-run-setup-and-overlay-permission) · [Setup video](https://youtu.be/048NN7V6bC0) · [42-second demo](https://youtube.com/shorts/iliAflU0zXE)

<details>
<summary>Check your Fire TV model</summary>

| Fire TV | Works? |
|---|---|
| **Fire OS 7**, such as Fire TV Stick 3rd gen, Lite, Stick HD 2024, 4K Max 1st gen, and Cube 2nd/3rd gen | Yes |
| **Fire OS 8**, such as Fire TV Stick 4K 2nd gen 2023, 4K Max 2nd gen 2023, 4K Plus 2025, 2/4-Series and Omni QLED 2025, and Ember Artline 2026 | Yes |
| **Fire OS 6 and older** (Android 7.1, API 25), such as Fire TV Stick 4K 1st gen 2018 and Cube 1st gen | No. Herald requires Android 8 (API 26) or later. |
| **Vega OS**, including Fire TV Stick 4K Select 2025, Fire TV Stick HD 2026, and Fire TV Stick 4K 3rd gen 2026 | No. Vega OS runs no Android apps. |

</details>

### Choose a Fire TV edition

- **Standard (`herald-<version>.apk`, recommended default):** Use Downloader code **`7352769`** or `herald.tbrkr.co/dl/standard`. Includes cards, live cameras, Quick Controls, status chips, announcements, and Home Assistant controls without requiring Accessibility setup. Every edition can open the HUD (`herald.set_hud`) and focus parked camera monitors (`herald.focus_monitor`) from Home Assistant. Do not install the Google Play edition on Fire TV.
- **Remote shortcut (`herald-<version>-remote-shortcut.apk`, optional advanced):** Use Downloader code **`9414112`** or `herald.tbrkr.co/dl/remote-shortcut` if you want **Hold Back** or learned Alexa Voice Remote buttons (plus optional Usage Access and Notification Access). Fire OS 8's Accessibility settings screen hides third-party services and lists only Amazon's built-in options, so turn on `MonitorShortcut` over ADB (preserving any existing entries if `settings get secure enabled_accessibility_services` is non-empty):

```sh
adb shell settings put secure enabled_accessibility_services co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut
adb shell settings put secure accessibility_enabled 1
```

Once enabled, `MonitorShortcut` stays bound across cold reboots and standby. If Fire OS turns it off (for example after a force stop), Home Assistant's **Remote shortcut is off** (`shortcut_off`) repair can turn it back on over local ADB.

<details>
<summary>Alexa Voice Remote buttons verified on Fire OS 8 with <code>MonitorShortcut</code></summary>

| Alexa Voice Remote button | Reaches Herald | Notes |
|---|---|---|
| **Back** | Yes | Supports **Hold Back** (`filtering: true`) and learned actions |
| **D-pad** (Up, Down, Left, Right) | Yes | Can be learned, though usually best left for normal navigation |
| **Menu** (three lines) | Yes | Reaches Herald (`KEYCODE_MENU`, 82) |
| **Rewind**, **Play / Pause**, **Fast Forward** | Yes | Reach Herald (`89`, `85`, `90`) |
| **Volume Mute** | Yes | Reaches Herald (`164`) |
| **Home** | No | Intercepted by Fire OS before Accessibility |
| **Voice** (Alexa) | No | Intercepted by the Alexa voice stack |
| **Volume Up / Volume Down** | No | Handled by Fire OS Device Control over IR or HDMI-CEC |
| **4 branded App buttons** | No | Intercepted by Fire OS before Accessibility |

Use **Remote → Remote keys → Test a button** to check any button on your remote.

</details>

### Sideload on Fire TV

- **Downloader (no computer required):** Install **Downloader** by AFTVnews from the Amazon Appstore. On the Fire TV, open **Settings → My Fire TV → About**, select the device name 7 times to unlock **Developer Options**, then open **Developer Options → Install unknown apps** and turn it on for **Downloader**. Open Downloader, enter **`7352769`** (`herald.tbrkr.co/dl/standard`) for **Standard** or **`9414112`** (`herald.tbrkr.co/dl/remote-shortcut`) for **Remote shortcut**, install the APK, and open Herald.
- **ADB from a computer:** Turn on **Developer Options → ADB Debugging**, connect to `<fire-tv-ip>:5555`, and install the APK with `adb install -r herald-<version>.apk` (or use `tools/install-adb.sh <fire-tv-ip> --start-receiving`; see [Advanced ADB installation](ADB.md)).

### First-run setup and overlay permission

Fire TV has no Settings toggle for **Display over other apps** (`SYSTEM_ALERT_WINDOW`), and its App Info screen has no overlay switch. You can still finish setup with Home Assistant without a computer:

1. Open **Herald → Setup** on the Fire TV and choose **Start receiving** (confirm starting without cards for now).
2. Open **Pairing & clients → Pair an app or script** on the Fire TV so the 6-digit code appears inside Herald.
3. In Home Assistant (**Settings → Devices & services**), add the Fire TV (discovered over mDNS as `_herald._tcp.local`, or enter its IP and port manually), verify the fingerprint, and enter the code.
4. On the Fire TV, enable ADB Debugging if it is not already on: **Settings → My Fire TV → About**, select the device name 7 times, then open **Developer Options → ADB Debugging**.
5. On the paired TV entry in Home Assistant, open **Configure → TV settings → TV app updates (ADB)** and turn on ADB updates. If you only need overlay permission, clear **Keep Herald updated daily, including prereleases** before saving. Check the MD5 fingerprint and accept **Allow USB debugging?** on the Fire TV.
6. Open the **Overlay permission is missing** repair in Home Assistant and submit the fix to grant overlay access over local ADB.

If you prefer to grant overlay permission from a computer over ADB instead:

```sh
adb shell appops set --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW allow
adb shell cmd appops write-settings
```

The second command saves the permission across restarts.

Open **Herald → Setup → Test card**. When you see the card over your show, [pair your phone](#connect-a-phone) or [send a message from Home Assistant](HOME_ASSISTANT.md#send-your-first-message).

### Staying alive on TCL TVs

Some TCL TVs close apps in the background and stop them from starting with the TV. If alerts stop after a while or after a restart, allow Herald to start by itself in the TV’s own settings (the name differs by model, for example **Auto start** or **Safety Guard → App permissions**). From a computer you can use:

```sh
adb shell cmd appops set --user 0 co.tbrkr.herald android:auto_start allow
adb shell dumpsys deviceidle whitelist +co.tbrkr.herald
```

Home Assistant sends both commands by itself with every update or restart over ADB. Other brands answer the first command with an error, which is harmless.

### Staying alive on Fire OS

- **Doze exemption:** Fire TV has no battery optimization screen for Herald. From a computer, exempt Herald from Doze with:

```sh
adb shell dumpsys deviceidle whitelist +co.tbrkr.herald
```

- **Home Assistant restart recovery:** Keep **Restart Herald over ADB if it stops answering** turned on under **Configure → TV settings → TV app updates (ADB)** so Home Assistant can restart Herald over local ADB if it stops answering for 2 minutes while the TV is awake.
- **Cold reboot and standby behavior:** Both `SYSTEM_ALERT_WINDOW` and `MonitorShortcut` survive reboots, and Herald starts automatically after a reboot. On Fire OS 8 the system starts its own services first, so expect Herald to answer about 2 to 3 minutes after a cold reboot. Standby keeps Herald running and responsive without a restart.

### Herald Pro on Fire TV

Sideloaded Fire TV APKs activate Herald Pro through web checkout at `herald.tbrkr.co` ($7.99 one-time for your whole household, verified offline on the TV), with no Google Play Billing or Amazon In-App Purchasing required. Open **Herald → Herald Pro**, choose **Buy Herald Pro**, **Buy Supporter Edition** or **Activate by phone** on the Fire TV and scan the QR code (or enter the code at `herald.tbrkr.co/activate`). If you already activated Herald Pro on another TV or in Home Assistant, Home Assistant automatically syncs your household license to the Fire TV after pairing.

## Samsung Tizen

**Preview** · Tizen 4.0 or later (2018+) · Herald `0.6.8` · Installer `0.1.8`

You’ll need a free Samsung account and a TV on the same network as the installer.

### Open the Samsung installer

- For **Home Assistant OS or Supervised**, [add the repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald), install **Herald Tizen Installer**, start it and choose **Open Web UI**.
- On a **computer**, download the [desktop installer](https://github.com/iwinties/herald/releases/latest) for Linux, macOS or Windows and its `.sha256` file. On macOS, run `codesign --force --sign - <file>` first. Run the installer with `serve` and open `http://127.0.0.1:8799`.

[Docker and command line](../tizen/installer/README.md) · [Apps2Samsung](../tizen/installer/apps2samsung/README.md#install-herald-with-apps2samsung) · [Portainer template](docker/portainer-templates.json)

Pre-built multi-arch (`linux/amd64`, `linux/arm64`) standalone images are published at `ghcr.io/iwinties/herald-tizen-installer:latest` (bound to `127.0.0.1:8799` for local security; on a remote Docker, Unraid or Portainer host, forward ports `8799` and `4794` over SSH while running the wizard).

### Install on Samsung

1. On the TV, open **Home → Apps** and enter **1 2 3 4 5**. On a Smart Remote, press **123** first.
2. Turn on **Developer Mode**. Set **Host PC IP** to the address shown in the installer.
3. Hold **Power** for five seconds until you see the Samsung logo, or unplug the TV for ten seconds. Standby won’t work.
4. In the installer, scan for the TV or enter its IP address. The installer picks the right package for Tizen 4.0–8.x (`tizen40`) or 9.0 and later.
5. Sign in with Samsung. On your computer (or in Home Assistant on the same machine, or with `ssh -L 4794:127.0.0.1:4794`), the installer catches the sign-in automatically. From another computer in Home Assistant, Samsung sends the sign-in response in a background POST to `http://localhost:4794/signin/callback` rather than the address bar: in Chrome, Edge, or Brave, open a new tab, press **F12** -> **Network** -> check **Preserve log**, open the Samsung sign-in link in that tab, sign in, right-click the red `callback` row -> **Copy -> Copy as cURL** (or **Payload -> View source**), paste it into the wizard and choose **Provision Certificate**. On Firefox or Safari, run `herald-tizen-installer cert capture` (installer `0.1.6`+) on your computer. Save the backup ZIP for future updates.
6. Choose **Install / Update Latest Release**. Once Herald opens, check **Home & Status** (**Home** on Tizen 4.0–8.x) for the TV address and select **Test Card**.

[Pair your phone](COMPANION.md#pair-a-phone) or [send a message from Home Assistant](HOME_ASSISTANT.md#install). To pair a new TV with Home Assistant without reading a code from the screen, [install from the command line with `--bootstrap`](../tizen/installer/README.md#option-c-standalone-cli-scriptable--headless). It prints a one-time secret that works for 10 minutes.

### Use the Samsung remote

Herald can open the HUD or return to a camera with one button of your Samsung remote, on TVs that support it.

1. In Home Assistant, open the TV’s **Configure → TV settings → Remote keys → Add key** and choose **Start listening**.
2. Press the button within 20 seconds. Pick one you don’t need in your apps: Herald takes it over, so it no longer does its normal job.
3. Set **Press** or **Hold** to **Open HUD** or **Focus monitor**. **Focus monitor** goes to the camera on screen, or opens the HUD if there is none.

In the HUD, arrows move between controls and cameras, **OK** acts and **Back** closes it. A camera stays on screen when the HUD closes. To enlarge or dismiss it later, [go back to it](#focus-a-camera-monitor-with-the-remote).

### Update Samsung

Select the TV in **Herald Tizen Installer** and choose **Install / Update Latest Release**. Reuse the original signing profile to keep your settings, pairings and [Free limits](#keeping-your-free-limits). Leave the installer running for [daily updates](#automatic-tv-updates).

<details>
<summary>Change the Look on Samsung</summary>

Open **Apps → Herald → Look Gallery** (**Looks** on Tizen 4.0–8.x). Press **Right** to choose General, Doorbell, Camera, Alert or HUD Chips, then **OK** to apply. Choose **Edit** to copy a Free Look or change a saved one. This uses a custom slot without spending an import. Scan the **Design Studio** QR code to [import a design](QUICK_CONTROLS.md#free-import-and-custom-look-policy).

</details>

<details>
<summary><b>Recover:</b> Tizen install or receiving problems</summary>

| Problem | Fix |
|---|---|
| The installer can’t reach the TV | Check **Host PC IP** in Developer Mode, then cold-reboot the TV. SDB uses TCP port 26101. |
| “Author certificate mismatch” | Restore the certificate backup you used before. The installer reuses your existing author certificate when you add another TV. |
| Herald is gone after standby or unplugging the TV | Samsung does not auto-start sideloaded apps after a full reboot. Newer TVs usually keep Herald running through standby. On Tizen 4.0-8.x sets that restart during standby, Herald attempts to restart silently in the background when the TV wakes without opening the Herald screen. If Herald is still not running (for example after unplugging the TV, a wake that occurs before the standby timer fires, or a Tizen 9.0+ cold reboot), open Herald once from **Apps**, or run the installer’s **Launch**. |
| A web card says **This TV can’t show web pages** | Some older Samsung TVs have no browser for apps. Show a picture or a Metrics card instead. |
| Spoken announcements are silent | Some Samsung TVs report text-to-speech without playing it. Chimes and audio clips still play. |
| A camera won’t play on Tizen 4.0-8.x | Older TVs lack a built-in browser engine, so Herald bridges WebRTC itself and falls back to `push`. See [camera monitors](HOME_ASSISTANT.md#camera-monitors). |
| A picture or camera from an `https://` address stays empty on a 2018 TV (Tizen 4.0) | The TV may accept only certificates from Let’s Encrypt or Google. In Home Assistant, use `image.path` or `image.camera` for a still picture, or `video.camera` with `transport: push` for a live camera. Home Assistant then sends the pictures itself. |
| Certificate expired | Sign in again in the installer’s **Provision Certificate** step. Samsung certificates last one year. |

</details>

**Not available on Samsung Tizen:** Android ADB updates and repairs, Apple Bluetooth (ANCS) alerts, Now Playing artwork, and cross-window backdrop blur (Herald draws frosted glass instead). Tizen 4.0-8.x reports `camera_crop_v1: false`, so camera framing shows the full picture there.

Some sets can decode only one video stream at a time. If an image freezes when you add another camera, try [a rotating tour or a wall of JPEG feeds](CAMERAS.md#saved-camera-tours).

## LG webOS

<a id="lg-webos-preview"></a>

**Preview** · webOS TV 22 or later · Herald `0.5.6` · Installer `0.1.11`

Use the **Overlay** package for alerts, cameras and pairing. It’s the default. **Store Preview** is a separate gallery that replaces the receiver and can’t receive alerts.

### Open the LG installer

- For **Home Assistant OS or Supervised**, [add the repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald), install **Herald webOS Installer**, start it and choose **Open Web UI**.
- On a **computer**, run `node webos/installer/app/cli.mjs serve` from the Herald repository with Node.js 20 or later, or [use Docker](../webos/installer/README.md) (`ghcr.io/iwinties/herald-webos-installer:latest`, [Portainer template](docker/portainer-templates.json)). Open `http://127.0.0.1:8798` (on a remote Docker, Unraid or Portainer host, forward port `8798` over SSH while running the wizard).

The installer checks that the TV has Node.js 12.21 or later. Keep the TV and installer on the same network.

### Install on LG

Already using Homebrew Channel? [Follow the rooted setup](#rooted-lg-tvs).

1. On a computer or phone, sign in once on [LG’s developer site](https://webostv.developer.lge.com/login) with your LG account. It’s the same account that installs apps on the TV. If you don’t have one, choose **Sign up**. Use an email address and password, because the TV asks for them.
2. On your TV, install **Developer Mode** from the LG Content Store. Sign in with the same email address and password and turn on **Dev Mode Status**. The TV will restart.
3. Reopen **Developer Mode**, turn on **Key Server** and note the six-character passphrase.
4. In the installer, scan for the TV and enter the passphrase. Once the installer saves the key, you can turn off **Key Server**.
5. Choose **Install / Update Latest Release**. Wait for Herald to open and the installer to confirm the receiver is reachable.

If Developer Mode refuses your account, sign in on LG’s developer site again and accept the developer terms if LG shows them.

[Pair your phone](COMPANION.md#pair-a-phone) or [send a message from Home Assistant](HOME_ASSISTANT.md#install). Start in the app you want to pair and the code appears on the TV. You can also start on the TV with **Settings → Pair Home Assistant**, which shows the code and the steps.

**Keep the installer running.** Look for **Automatic DevMode renewal** to show **active**. It renews the 999-hour session every 24 hours by default. If the session expires, LG can remove Herald and its data.

### Update LG

Select your TV in **Herald webOS Installer** and choose **Install / Update Latest Release**. Update in place to keep your settings, pairings and [Free limits](#keeping-your-free-limits). The running installer also handles [daily updates](#automatic-tv-updates).

If alerts stop after a restart, choose **Automatic TV updates → Refresh status**. With updates enabled, the installer checks for the receiver every minute and starts it, opening Herald quietly if the TV needs that (Herald `0.2.5` or later). If the TV is also set up in Home Assistant’s LG webOS TV integration, the Herald integration [opens Herald quietly by itself](HOME_ASSISTANT.md#start-herald-on-lg-after-a-restart) when the TV is on and Herald isn’t answering. The [Start Herald when an LG TV turns on](HOME_ASSISTANT.md#blueprints) blueprint does the same at power-on. Otherwise open Herald on the TV. Turning on **Quick Start+** on the TV (usually under **General → Devices → TV Management**) may also help: the TV then goes to standby when you turn it off, so Herald can keep running. [Recovery and retry limits](../webos/installer/README.md#automatic-tv-updates)

### Rooted LG TVs

<details>
<summary>Install with Homebrew Channel and set up optional startup at boot</summary>

1. Open Homebrew Channel and enable SSH on port 22. Select root mode in the wizard. Rooted TVs don’t need a Developer Mode timer.
2. Choose **Create TV key & enroll**. Verify the public key before adding it to the TV’s authorized keys over your trusted connection. Choose **Test Root SSH**. [SSH key instructions](../webos/installer/README.md#rooted-ssh-keys)
3. Choose **Install / Update Latest Release**. To start Herald at boot, select both elevation and boot persistence. From the CLI, use `install --mode homebrew_root --elevate` and add `--install-initd` for boot persistence.
4. If Herald stops after a reboot, choose **Run Elevate & init.d Now**. Restart fully and choose **Check TV** before opening Herald. Leave Homebrew Channel permissions unchanged. [Boot checks](../webos/installer/README.md#checking-the-result)

</details>

### Use the LG remote

- In **Gallery**, press **OK** to apply a Look, **Green** to preview or **Red** to edit. Copying a Free Look uses a saved slot without spending an import. Scan the **Design Studio** QR code to [import a design](QUICK_CONTROLS.md#free-import-and-custom-look-policy).
- A card without buttons leaves the remote with your app or input. A card with buttons takes it until you answer or dismiss the card.
- Open Herald from Home to show Quick Controls, and open it again for **Settings**. If you haven’t added any controls, Settings opens straight away.
- Assign Herald to a **Quick Access** number (1–8) and hold that number to do the same from any app. Press **Back** to close Quick Controls.
- On **rooted TVs**, global button remapping (`/v1/remote_keys`, `remote_keys_v1`) unlocks automatically when `/dev/input` is readable. You can also bind streaming buttons with `org.webosbrew.inputhook` to `luna://co.tbrkr.herald.service/triggerShortcut`.

<details>
<summary><b>Recover:</b> webOS install or receiving problems</summary>

| Problem | Fix |
|---|---|
| Herald disappeared after a few weeks | Renew Developer Mode and reinstall only if Herald is gone. Keep the add-on or container running, or schedule `renew-devmode --all`. |
| `Automatic DevMode renewal: inactive` | A one-shot CLI command doesn’t renew. Keep `serve`, the container or the add-on running. |
| The installer can’t fetch the key | Turn **Key Server** back on in the Developer Mode app and enter the current passphrase. |
| Herald doesn’t start after a reboot on a rooted TV | Run the installer with `--install-initd` to add the optional boot script. |
| Camera is black or interrupts a show | Try [Protect current playback](HOME_ASSISTANT.md#camera-playback-on-lg-webos). If that option is missing, try `transport: mjpeg` under `video` in a timed `herald.show_card` action. |
| Camera appears outside the card or motion slows down | [Compare playback modes](HOME_ASSISTANT.md#test-a-camera-on-one-tv) for 30 or 60 seconds while watching a programme. Save the result that works for that camera and TV. |
| A web page asks for a sign-in after Herald restarts | LG keeps website cookies only while Herald runs. Show a page that needs no sign-in, or use a trusted-network login for Home Assistant. |

</details>

<details>
<summary>Which features work on LG?</summary>

Herald can read messages aloud, change the volume, mute and switch inputs. In Home Assistant the inputs appear as sources of the TV’s media player. Control from Home Assistant needs Pro.

Listing installed apps and showing the current app need a [rooted TV](#rooted-lg-tvs). LG’s webOS 24 and 26 firmware has no service for reading or controlling playback, or for lowering other sound during an announcement.

Android ADB updates and restarts, Now Playing artwork, Apple Bluetooth alerts and live backdrop blur are unavailable on webOS.

To use **Herald Pro**, open **Herald Pro**, choose **Buy Herald Pro**, **Buy Supporter Edition** or **Activate by phone** and scan the QR code, or let Home Assistant sync your household license.

</details>

## Connect a phone

Get Herald TV Companion for [iPhone or iPad](https://apps.apple.com/app/id6847168187) or [Android phones](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion).

On your phone, choose **TVs → Add TV**. This starts pairing and shows the code on the TV. [Compare the fingerprints and choose what your phone can do](COMPANION.md#pair-a-phone).

## Pair an application

For Home Assistant, [add the TV in Devices & services](HOME_ASSISTANT.md#add-a-box). For a script, start a code on the TV and follow the [HTTPS example](API.md#pairing-and-device-identity). On Android TV and Fire TV, open **Pairing & clients → Pair an app or script**. On Samsung and LG, choose **Pair Home Assistant**.

Check that the fingerprint matches the one on the TV before you enter the six-digit code. Codes expire after two minutes. Five wrong codes start a 60-second lockout on every platform. To revoke access, remove the client under **Pairing & clients**.

## Updating Herald

Update in place to keep your pairings, settings and [original Free limits](MIGRATION.md#keep-your-original-free-limits).

- Use the installer for [Samsung](#update-samsung) or [LG](#update-lg). [Check daily updates](#samsung-tizen-and-lg-webos-installers).
- Update the **Home Assistant** integration to `0.15.6` in **Settings → Updates** (2026.11+) or HACS (2026.10), then restart Home Assistant. Updating the integration alone leaves your TV app unchanged.

[What changed in 0.15.6](../CHANGELOG.md#0156)

### Android and Fire TV updates

Keep your installed edition. Herald itself never needs **Install unknown apps**.

| Method | How |
|---|---|
| **Google Play** | Open [Herald on Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald) and choose **Update** if available. Do the same for the [Remote Keys add-on](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote) if you installed it there. Play updates can arrive later than GitHub releases. Keep Herald installed while you wait. |
| **Home Assistant over local ADB** | On each paired TV, open **Configure → TV settings → TV app updates (ADB)**. [Daily updates](#automatic-tv-updates) include prereleases and keep the installed edition. For one-click installs use `update.<tv>_herald_app`. For 0.6.3 or earlier, choose **Standard** or **Remote shortcut** manually once. [Setup and verification](HOME_ASSISTANT.md#updates-and-recovery) |
| **Obtainium** | Track GitHub releases on your TV with the preset for [Standard](obtainium/herald-standard.json) or [Remote shortcut](obtainium/herald-remote-shortcut.json). The [Remote Keys add-on](obtainium/herald-remote-keys.json) has its own. |
| **Downloader or TV browser** | Enter **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), or **`9247254`** (**Remote Keys add-on**) in Downloader, or open **About → Update Herald** for a QR code and the link for your edition (`herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut`). Select **Check for update** to check GitHub on demand. |

### Keeping your Free limits

**Keep Herald installed while you update.** A TV that ran Herald before the new limits keeps [Original Free](MIGRATION.md#keep-your-original-free-limits) across updates as long as it retains its app data. Clearing storage, removing the app or resetting the TV can erase its original limits, settings and pairings. Restoring a purchase restores paid access. It can’t restore lost local data.

- **Android TV, Google TV and Fire TV** need an update with a compatible app ID and signing identity. Update a Play installation in Google Play. For APKs, use your installed edition’s update path (`adb install -r`, Downloader or Home Assistant ADB updates). The Remote Keys add-on updates separately, from Google Play or GitHub.
- **Samsung** needs the same author signing profile. The installer warns before any removal or reinstall. If the installer reports an author mismatch, choose **Cancel** and locate the original profile. Selecting reinstall can remove the existing app.
- **LG** needs a working Developer Mode session or your existing Homebrew setup. Renew Developer Mode before expiry. LG can remove sideloaded apps when it expires, even when daily installer updates are enabled. The installer warns before any uninstall with **Cancel** as the safe choice.

After updating, check one existing automation on each TV. New Free TVs start with two buttons per card or monitor, three status chips, two active Quick Controls and three saved custom Looks. If a previously used TV reports a storage problem, retry with its data intact.

## Automatic TV updates

### Android TV and Fire TV over ADB

On each paired TV’s Home Assistant entry, open **Configure → TV settings → TV app updates (ADB)**. Turn on **Allow Home Assistant to update this TV over ADB**, choose **Classic network debugging** (usually port `5555`) or Android 11+ **Wireless debugging** (integration `0.15.0+`, Wi-Fi required, 6-digit pairing code, automatic mDNS discovery or manual port fallback, TLS 1.3), and [authorize the connection](HOME_ASSISTANT.md#updates-and-recovery). Keep debugging on your trusted network; Android turns Wireless debugging off on Ethernet, may turn it off after a TV restart or Wi-Fi change (choosing a new port when it turns back on), and revokes unused ADB keys after 7 days unless **Disable adb authorization timeout** is on in Developer options.

**Keep Herald updated daily, including prereleases** is on by default for new and existing authorized TVs. Home Assistant checks GitHub about a minute after setup or restart and then daily. It retries offline TVs and temporary download failures after an hour. An update waits while Herald shows a card, camera, HUD or pairing code or plays a sound. It looks again every 10 minutes and installs after 24 hours at the latest. TVs are updated one after another. It installs only a newer official APK for the installed Standard or Remote shortcut edition. A published prerelease can put the TV ahead of the integration. Home Assistant Marketplace or HACS updates the integration separately.

Clear the daily option for manual updates only, even when the TV is offline. One-click installs and restart recovery stay available. An update can interrupt Herald. An installation already sent to Android may finish. ADB debugging alone, remote buttons and shortcut recovery do not authorize installs. Google Play manages its edition. Update the [Remote Keys add-on](#herald-remote-keys-add-on) separately.

### Samsung Tizen and LG webOS installers

The installers check eligible TVs daily by default, including published prereleases. Leave the installer running. In Home Assistant, check **Start on boot**. You can close the browser tab. An update waits while Herald shows a card, camera, HUD or pairing code or plays a sound. It looks again every 10 minutes and installs after 24 hours at the latest. Older TV apps can’t report this and update right away.

- **Samsung** needs Developer Mode, a running copy of Herald and one matching signing profile. If the installer finds several, choose the TV and profile yourself. Renew expired certificates manually.
- **LG** needs a saved, verified connection through Developer Mode or Homebrew. Keep Developer Mode renewed even if daily updates are on. If LG removes Herald when the session expires, you’ll need to reinstall it.

To switch to manual updates, choose **Automatic TV updates → Turn off** beside your TV. A local package, custom repository or pinned version also pauses updates. Choose **Enable for selected TV** to resume. An update already sent to the TV can still finish.

Choose **Refresh status** to see the last result and next check. Checks start about a minute after launch. The installer retries unavailable TVs after an hour. If asked to remove Herald, choose **Cancel** and [check how to keep your settings](#keeping-your-free-limits).

## TV controls

| To change | Open |
|---|---|
| A card’s appearance or local custom Looks | **Looks**. Press OK on a thumbnail for a full-size preview, or **More options → New Look** to create and edit a local custom Look without spending an import. |
| How doorbells, reminders or alarms behave | **Categories**. Choose a Look, speech or timing for each. |
| Viewing modes, safe screen areas and context publisher | **Display → Viewing mode**. Switch Normal, Auto, Cinema, Gaming, Night or Guest, edit auto rules and safe zones, or link a context publisher. |
| Saved TV camera tours | **Display → Camera tours** (or **Pairing & clients → Camera tours**), using cameras saved under **Pairing & clients → Shared cameras**. |
| The clock, status chips or visible card count | **Display**. Put the clock and chips in the same position to group them. |
| Remote shortcuts, learned keys or playback focus | **Remote**. Choose what the shortcut opens, assign buttons or allow button focus during playback. |
| Announcement volume, voice or chime | **Sound & voice**. Voice tests are under **More options**. |
| MQTT, ntfy or TvOverlay | **Integrations**, then select the sender. |
| Current app and Now playing | Start receiving on **Remote shortcut** and open **Setup → Current app** or **Setup → Now playing**. Each explains its optional access before opening TV settings. [Check the readings in Home Assistant](HOME_ASSISTANT.md#check-app-and-playback-access). |
| Pro previews, activation or monthly reminder opt-out | **Herald Pro**. Try **Preview Pro Looks** or **Try a sample room**, activate or restore Pro, or turn off optional monthly Pro reminders. |
| Connection or permission problems | **Status**. **Setup** shows overlay permission and receiving status. |

### Ports and removal

Herald uses HTTPS on port 7979 by default. PiPup uses the same port. If it’s busy, select **Use port** in Setup to take the next available port. When Home Assistant finds the TV again, it offers to update the address. The optional TvOverlay listener uses a separate port, usually 5001.

To stop incoming notifications, choose **Setup → Stop receiving**. Uninstalling Herald can erase original Free limits, settings and pairings. [Update in place](#keeping-your-free-limits) to keep them.

<details>
<summary><b>Recover:</b> Herald stopped receiving</summary>

Open Herald again. Check **Status → Last stop** for the reason. After a force stop, you must open Herald yourself.

Otherwise, Herald can restart at the next Android background check. These run at most once every 15 minutes and can take much longer. On Android 12 and later, open **Setup → More options → Battery (optional)** and check for **Exempt**. [Home Assistant](HOME_ASSISTANT.md#what-the-integration-provides) can also restart Herald if you enable ADB updates and restart.

</details>

## Herald Remote Keys add-on

Herald Remote Keys (`herald-<version>-remote-keys.apk`, Android package `co.tbrkr.herald.remote`) brings the [remote shortcut](#focus-a-camera-monitor-with-the-remote), [remote keys](#remote-keys) and Home Assistant’s Home and Back commands to **Standard** and to Herald from **Google Play**. Herald itself stays without the Accessibility permission. The add-on has no internet permission. It talks only to Herald on the same TV, over a local Android connection that both apps check is signed by the same developer. [Privacy details](PRIVACY.md#herald-remote-keys-add-on)

Using Herald from Google Play or the Standard APK? Remote buttons need the free **Herald Remote Keys** app. The Remote shortcut edition has them built in and doesn’t need it.

1. On Android TV or Google TV, install [Herald Remote Keys from Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.remote). On Fire TV, or without Google Play, enter **`9247254`** (`herald.tbrkr.co/dl/remote-keys`) in Downloader, or download `herald-<version>-remote-keys.apk` from the [release page](https://github.com/iwinties/herald/releases/latest). Either app can go first. If you install the add-on before Herald, Android connects them once Herald is installed.
2. Open **Herald Remote Keys** from the TV’s apps. Choose **Enable Remote Keys**, read the AccessibilityService API disclosure and choose **Agree & open settings**. Turn on **Herald Remote Keys** in Android Accessibility.
3. Back in Herald Remote Keys, wait for **Remote Keys is on**. Then choose the shortcut and keys in Herald under **Remote**, as on Remote shortcut.

<details>
<summary><b>Recover:</b> Android says the setting is restricted, or the TV has no Accessibility switch</summary>

Open **Settings → Apps → Herald Remote Keys**, choose **Allow restricted settings**, then choose **Enable Remote Keys** again. Android applies this to Accessibility apps installed from a browser or file manager. Herald Remote Keys from Google Play or over ADB (`adb install herald-<version>-remote-keys.apk`) isn’t restricted. On Fire TV, or a TV without that switch, turn it on from a computer with ADB and keep the Accessibility services that are already on:

1. Run `adb shell settings get secure enabled_accessibility_services`.
2. If it prints `null` or nothing, run `adb shell settings put secure enabled_accessibility_services co.tbrkr.herald.remote/.RemoteKeysService`. Otherwise, put back what it printed, without `null` or an earlier `co.tbrkr.herald.remote/.RemoteKeysService` entry, and add `:co.tbrkr.herald.remote/.RemoteKeysService` at the end, for example `adb shell settings put secure enabled_accessibility_services 'com.example/.Service:co.tbrkr.herald.remote/.RemoteKeysService'`.
3. Run `adb shell settings put secure accessibility_enabled 1`.

Then open Herald Remote Keys. It shows the disclosure and stays idle, letting every button through, until you choose **Agree**. Home Assistant’s [Remote shortcut is off repair](HOME_ASSISTANT.md#what-the-integration-provides) does the same over ADB.

</details>

Herald Remote Keys shows what it needs next:

| Screen | What to do |
|---|---|
| **Remote Keys is on** | Nothing. Herald runs your shortcut and keys through the add-on. |
| **Agree before Remote Keys starts** | Accessibility is on, but you haven’t agreed to the disclosure, so the add-on stays idle and lets every button through. Read it and choose **Agree**. |
| **Herald is not running** | Open Herald and choose **Start receiving**. |
| **Connecting to Herald** | Open Herald once if this doesn’t change in a few seconds. |
| **Update Herald and Herald Remote Keys** | Update both apps where you installed them. If Herald was installed after an older add-on, reinstall the add-on. |
| **Herald comes from a different source** | Install Herald and the add-on from Google Play or from Herald’s GitHub releases. You can mix the two. Builds from anywhere else can’t connect. |
| **Herald’s own shortcut is in charge** | The Remote shortcut edition is installed, so its built-in shortcut runs your keys and the add-on stays idle. No button acts twice. |

Google Play updates Herald and the add-on separately. Update an add-on from GitHub from the release page or with Obtainium. Home Assistant never installs or updates the add-on. To stop using it, turn it off in Android Accessibility or uninstall Herald Remote Keys. Herald reports the shortcut as off right away.

## Pause remote shortcuts

In Herald, open **Remote → Pause remote shortcuts**. Turn it on to give buttons back to Android while keeping your assignments. Turn it off to resume. The setting survives a restart and starts off on a new install. You can also use the **Pause remote shortcuts** switch in Home Assistant.

Pausing stops Hold Back, Hold OK, Mute and learned actions. Resume before adding or testing a button. Android Accessibility stays enabled, so a connected Herald can still send Home and Back. ADB button monitoring and other remote apps keep their own settings.

If the remote feels slow, try the same D-pad presses with pause on and off. The Remote page shows the provider, Accessibility connection, filtering state and how many learned keys are active. Wait for **Filtering off** before comparing. If you use the add-on, update both apps for the latest gesture handling and status details.

## Remote keys

Use the **Remote shortcut** edition or the [Herald Remote Keys add-on](#herald-remote-keys-add-on), and [turn on the shortcut](#focus-a-camera-monitor-with-the-remote).

1. Open **Remote → Remote keys → Add key**. Press the button within 20 seconds.
2. Choose an action for **Press**, **Hold** or **Double press**:
   - **Open HUD** opens the status overlay.
   - **Focus monitor** goes to the camera on screen, or opens the HUD if there is none.
   - **Home Assistant** sends a [button event](HOME_ASSISTANT.md#events) to Home Assistant (Pro).

In Home Assistant, **Configure → TV settings → Remote keys** can also set a gesture to press a **Quick Controls tile**, run a **Home Assistant action**, such as a script, or run a **Herald action**, such as opening a TV app (Pro). The TV’s Remote keys list then shows what runs, such as **Porch light** or **Tile: Porch light**. With an older TV app or integration it shows **Home Assistant**. [Remote keys in Home Assistant](HOME_ASSISTANT.md#events)

To check a button first, choose **Remote keys → Test a button** and press it within 20 seconds. You’ll see its name, number and any assignment. The test is free and won’t run or save a Herald action. Choose **Test again** to check another button. Press **OK** or **Back** to cancel while you wait. If time runs out, try another button. Android reserves some keys. Others go straight to the TV or soundbar.

**Free** includes one shortcut. Use one learned key for the HUD or a monitor, or choose **Hold Back**, **Hold OK** or **Mute**. **Herald Pro** supports up to 16 learned keys alongside the classic shortcut. You can assign several actions per key and trigger Home Assistant.

<details>
<summary>How learned keys behave</summary>

- A learned button replaces its normal action unless you turn on **Also do the normal action**. If **Press** is **None**, a short press does nothing except on Back and, from Android 13, OK. Those keep their usual short press. Choose **Only this remote** to limit the assignment to the remote you used.
- When you assign **Double press**, Herald waits about 300 ms for a second press before acting on a single press. The double action runs when you release the second press. A canceled tap does nothing. If the remote never sends a release, Herald clears the held button after ten seconds without a repeat.
- Herald listens continuously while a key is assigned. The classic shortcut listens while it has something to open. During that time Android TV won’t repeat a held volume key. Press Volume Up or Down once per step. This doesn’t affect infrared volume buttons that go straight to a TV or soundbar.

</details>

We tested these buttons with a virtual Bluetooth remote on the Android TV emulator. Real remotes vary. Herald also can’t learn the voice or Assistant button, or keys sent directly to the TV or soundbar over infrared or HDMI-CEC.

| Button | Can Herald learn it? |
|---|---|
| Color buttons (red, green), Number buttons, Menu, Play/Pause, Back | Yes |
| Volume Up and Down, Home, Power | No |

## Focus a camera monitor with the remote

Press **Back** to shrink a full-screen monitor. On an independent corner monitor, **Back** leaves the camera visible and returns control to your program.

To get back to a camera that stayed on screen, on any TV:

- Open the HUD and press the arrow toward the camera, or press **OK** on its Quick Controls tile.
- Press a [remote key](#remote-keys) set to **Focus monitor**. If no camera is on screen, it opens the HUD.
- In Home Assistant, use `herald.focus_monitor`.

The **Remote shortcut** edition starts with the shortcut off.

1. Open **Remote → Remote shortcut**.
2. Read the AccessibilityService API disclosure. To continue, choose **Agree & open settings** and enable **Herald remote shortcut** in Android Accessibility. With the [add-on](#herald-remote-keys-add-on), Herald opens Herald Remote Keys instead, and you turn on **Herald Remote Keys**.
3. With **Hold Back** selected (the default on Android 8 and later), hold Back for the TV’s normal long press. Herald returns to the same camera on the last parked monitor. A short press still goes back when you release the button.

You can also choose **Off**, **Hold OK** (Android 13 and later) or **Mute**. Press Mute once to focus the monitor and again to control sound. Some remotes send Mute straight to the TV or soundbar. Android reserves Home. The [Home Assistant Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv) and a [remote mapper](#open-the-hud-from-a-remote-mapper) work on every edition.

If the shortcut stops working after an update or crash, check Android Accessibility. Android may have turned it off. Follow the Home Assistant repair prompt or turn it back on in settings.

### Open the clock and status chips on demand

Under **Display**, turn on the clock. Set **Clock visibility** or **Show status chips** to **On demand**. Select **Try HUD** to preview the overlay. Press **Back** to return to your program.

With Remote shortcut or the add-on, open **Remote → Shortcut opens → HUD** and enable **Remote shortcut**. This gesture also shows cameras sent with **With HUD**. Press **Back** to shrink a full-screen camera, then again to hide it. **Dismiss monitor** removes it until a sender opens it again. Home Assistant can [open the HUD](../examples/home-assistant.md#open-the-tv-status-overlay) on every edition.

### Open the HUD from a remote mapper

Every edition, Google Play included, can open Quick Controls (the HUD) or focus the parked camera monitor from a remote button mapper, without Accessibility. Herald acts only while it’s receiving. With receiving off, these do nothing and don’t start Herald.

| Action | Intent action | Herald shortcut |
|---|---|---|
| Open the HUD when it has something to show. It stays open if it already is. | `co.tbrkr.herald.action.OPEN_HUD` | **Open HUD** |
| Open the HUD, or close it if it’s open | `co.tbrkr.herald.action.TOGGLE_HUD` | **Toggle HUD** |
| Focus the camera on screen, or open the HUD if there is none | `co.tbrkr.herald.action.FOCUS_MONITOR` | **Camera** |

- **tvQuickActions** starts custom Activity intents. Add one with package `co.tbrkr.herald`, class `co.tbrkr.herald.ShortcutActivity` and an action from the table.
- **Button Mapper** and **Projectivy Launcher** can use app shortcuts where their picker lists them. Choose Herald’s **Open HUD**, **Toggle HUD** or **Camera**. Whether a picker lists them depends on the app, its version and the TV. Projectivy needs to be the default launcher.
- **ADB:** `adb shell am start -a co.tbrkr.herald.action.TOGGLE_HUD`

We tested the intents with ADB on the Android TV emulator, not with each mapper. The intents carry no extras, and Herald needs no permission to receive them.
