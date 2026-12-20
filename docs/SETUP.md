# Install and pair Herald

Herald shows Home Assistant alerts, cameras and controls on your TV. Pick your TV below, install Herald, then pair it with Home Assistant, a phone or a script. [Watch the 2-minute setup video](https://youtu.be/w-hY7ra9Dtk).

| Platform | Status | Version | You need | Guide |
|---|---|---|---|---|
| **Android TV / Google TV** | Stable. Standard, Remote shortcut and Google Play editions (Play updates follow Google Play review timing) | `0.11.1` | Android 8 or later | [Android TV and Fire TV](#android-tv-and-fire-tv) |
| **Amazon Fire TV** | Stable. Standard (recommended) or Remote shortcut APK | `0.11.1` | Fire OS 7 or 8 (not Vega OS) | [Amazon Fire TV](#amazon-fire-tv) |
| **Samsung Tizen 9.0+** | Preview. Tested on Tizen 9.0 TVs | `0.4.0` (installer `0.1.2`) | Developer Mode, a free Samsung account | [Samsung Tizen](#samsung-tizen) |
| **Samsung Tizen 4.0-8.x** (2018 and newer) | Preview. `tizen40` package, tested on Tizen 4.0 TVs | `0.4.0` (installer `0.1.2`) | Developer Mode, a free Samsung account | [Samsung Tizen](#samsung-tizen) |
| **LG webOS (Overlay & Store Preview)** | Preview. Not yet tested on LG TVs | `0.2.1` (installer `0.1.7`) | LG Developer Mode, or a rooted TV with Homebrew Channel | [LG webOS](#lg-webos) |

Each platform has its own version number and release cadence. Every TV uses the same Home Assistant integration (`0.11.1`), [pairing](#pair-an-application) and household [Herald Pro](../README.md#free-and-herald-pro) license.

Home Assistant users can add both TV installers with one click: [Add the Herald add-on repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald). It offers **Herald Tizen Installer** (`0.1.2`) and **Herald webOS Installer** (`0.1.7`).

To send messages from a phone, get [Herald TV Companion for iPhone and iPad](https://apps.apple.com/app/id6847168187) or [Android on Google Play](https://play.google.com/store/apps/details?id=co.tbrkr.herald.companion), then [pair your phone](COMPANION.md#pair-a-phone). Basic phone pairing works from Android TV / Fire TV `0.9.0+`; update to `0.11.1` (Samsung `0.4.0`, LG `0.2.1`) for reply-limit preflight and Manager shortcuts. Companion updates roll out through the App Store and Google Play on each store’s review schedule.

## Android TV and Fire TV

**You need:** Android TV or Google TV with Android 8 or later, or a [supported Fire TV](#amazon-fire-tv). Fire TV has extra steps for overlays and remote keys.

### Sideload the TV app

Choose an APK from the [official release page](https://github.com/iwinties/herald/releases/latest). GitHub releases carry Standard, Remote shortcut and the Herald Remote Keys add-on (`0.11.1`); Google Play distributes its own Standard TV build separately on Google Play’s review schedule. Both editions support Free and Pro. If you use remote keys on **Remote shortcut**, keep choosing it when you update. On **Standard** or Herald from Google Play, add the [Herald Remote Keys add-on](#herald-remote-keys-add-on) instead.

| Edition | What it includes |
|---|---|
| **Standard** · `herald-<version>.apk` | Alerts, announcements, cameras, clock, status chips, the HUD, Home Assistant controls and the app list. Pro adds app launch and `AudioManager` controls. Standard omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Everything in Standard, plus remote keys (Accessibility), the current app (Usage Access) and media details and artwork (Notification Access). You choose which permissions to allow. |
| **Herald Remote Keys add-on** · `herald-<version>-remote-keys.apk` | A separate app for Standard or Herald from Google Play. It adds the remote shortcut, remote keys and Home and Back commands (Accessibility). It has no internet access. [Set it up](#herald-remote-keys-add-on) |

1. Enter **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), or **`9247254`** (**Remote Keys add-on**) in Downloader, download the APK in your TV browser, or transfer it to the TV and open it in a file manager.
2. Open the APK. If prompted, allow the browser or file manager under **Install unknown apps** or **Unknown sources**. Open the APK again.
3. Choose **Install** or **Update**, then **Open**. You can turn off the installer permission afterward.

To switch editions, open the other APK and choose **Update**. Switching at the same version on Android TV 16 kept settings and pairing. If you switch back to Remote shortcut, open **Remote → Remote shortcut** and turn on Accessibility again if prompted.

Keep **Google Play Protect** on. It checks APKs separately from **Install unknown apps**. Enhanced Fraud Protection may warn you or block installation, especially for apps that declare Accessibility or Notification Listener permissions. Standard omits those permissions, but results vary by device. No Herald APK or bundle declares `REQUEST_INSTALL_PACKAGES`.

### Install with ADB

On a computer with Android platform-tools, connect over USB or wireless debugging. Use your TV’s serial and the APK filename.

```sh
adb devices
adb -s SERIAL install -r herald-VERSION.apk
```

Open Herald and follow [Set up with the remote](#set-up-with-the-remote). For wireless pairing, checksum verification or installation without a remote, see [Advanced ADB installation](ADB.md).

### Keeping your Free limits

**Keep Herald installed while you update.** A TV that ran Herald before the new limits keeps [Original Free](MIGRATION.md#keep-your-original-free-limits) across updates as long as it retains its app data. Clearing storage, removing the app or resetting the TV can erase its original limits, settings and pairings. Restoring a purchase restores paid access. It can’t restore lost local data.

- **Android TV, Google TV and Fire TV** need an update with a compatible app ID and signing identity. Update a Play installation in Google Play. For APKs, use your installed edition’s update path (`adb install -r`, Downloader or Home Assistant ADB updates). The Remote Keys add-on updates separately.
- **Samsung** needs the same author signing profile. Installer `0.1.2` warns before any removal or reinstall. If the installer reports an author mismatch, choose **Cancel** and locate the original profile. Selecting reinstall can remove the existing app.
- **LG** needs a working Developer Mode session or your existing Homebrew setup. Renew Developer Mode before expiry. LG can remove sideloaded apps when it expires, even when daily installer updates are enabled. Installer `0.1.7` warns before any uninstall with **Cancel** as the safe choice.

After updating, check one existing automation on each TV. New Free TVs start with two buttons per card or monitor, three status chips, two active Quick Controls and three saved custom Looks. If a previously used TV reports a storage problem, retry with its data intact.

### Updating Herald

On Home Assistant 2026.11 or later, update the Herald integration under **Settings → Updates**. On 2026.10, update it in HACS. Restart Home Assistant after updating. For [automatic TV updates](#automatic-tv-updates), keep Home Assistant running with ADB updates enabled for Android TV or Fire TV, or keep the Samsung (`0.1.2`) or LG (`0.1.7`) installer running. You can also update manually. Updating in place to `0.11.1` keeps your existing pairing, settings and [original Free limits](MIGRATION.md#keep-your-original-free-limits). [See what changed](../CHANGELOG.md#0110). Reimport any updated [blueprints](HOME_ASSISTANT.md#blueprints) you use and check their saved settings. Try [Viewing modes](HOME_ASSISTANT.md#viewing-modes), [the camera test](HOME_ASSISTANT.md#test-a-camera-on-one-tv) or [build a card in Studio](CAMERAS.md#generate-the-yaml).

Choose an Android or Fire TV update method. Herald itself never needs **Install unknown apps**.

| Method | How |
|---|---|
| **Home Assistant over local ADB** | On each paired TV, open **Configure → TV settings → TV app updates (ADB)**. [Daily updates](#automatic-tv-updates) include prereleases and keep the installed edition. For one-click installs use `update.<tv>_herald_app`. For 0.6.3 or earlier, choose **Standard** or **Remote shortcut** manually once. [Setup and verification](HOME_ASSISTANT.md#updates-and-recovery) |
| **Obtainium** | Track GitHub releases on your TV with the preset for [Standard](obtainium/herald-standard.json) or [Remote shortcut](obtainium/herald-remote-shortcut.json). |
| **Downloader or TV browser** | Enter **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), or **`9247254`** (**Remote Keys add-on**) in Downloader, or open **About → Update Herald** for a QR code and the link for your edition (`herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut`). Select **Check for update** to check GitHub on demand. |

### Set up with the remote

Open **Herald → Setup**. Turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**. The TV shows its address. Receiving stays on after restarts and updates. If cards don’t appear, check the overlay permission here first.

On Fire TV, if there’s no overlay setting, choose **Start receiving**, then **Pairing & clients → Pair an app or script**. Pair in Home Assistant and use its [ADB repair](HOME_ASSISTANT.md#what-the-integration-provides) to allow overlays. You can also run `adb shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow` from a connected computer.

**Verify:** the test card appears over your program, and `curl -k https://<tv-ip>:7979/v1/info` answers from a computer on the same network.

### Pair an application

For Home Assistant, [add the TV in Devices & services](HOME_ASSISTANT.md#add-a-box). For a script, open **Pairing & clients → Pair an app or script** and follow the [HTTPS example](API.md#pairing-and-device-identity).

Check that the fingerprint matches the one on the TV before you enter the six-digit code. Codes expire after two minutes. Five wrong codes start a 60-second lockout on every platform. To revoke access, remove the client under **Pairing & clients**.

### TV controls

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

## Connect a phone

On Android TV and Fire TV running `0.9.0` or later, open **Pairing & clients → Connect a phone** to pair [Herald Companion](COMPANION.md). Update to `0.11.1` to check reply limits before sending and use Manager shortcuts. On Samsung Tizen (`0.4.0`) and LG webOS (`0.2.1`), open Herald on the TV to see its IP address, port and TLS fingerprint. In Herald Companion on the same network, choose the TV (or tap **Add TV** and enter its IP and port `7979`). The phone starts pairing and displays the 6-digit code and QR code on the TV. Compare the fingerprint and requested permissions before entering the code or scanning the QR code. On Android TV and Fire TV, choose **Shared cameras** to add a source for household phones. A **Pair an app or script** code grants full access to an administrator.

## Herald Remote Keys add-on

Herald Remote Keys (`herald-<version>-remote-keys.apk`, Android package `co.tbrkr.herald.remote`) brings the [remote shortcut](#focus-a-camera-monitor-with-the-remote), [remote keys](#remote-keys) and Home Assistant’s Home and Back commands to **Standard** and to Herald from **Google Play**. Herald itself stays without the Accessibility permission. The add-on has no internet permission. It talks only to Herald on the same TV, over a local Android connection that both apps check is signed by the same developer. [Privacy details](PRIVACY.md#herald-remote-keys-add-on)

1. Enter **`9247254`** (`herald.tbrkr.co/dl/remote-keys`) in Downloader, or download `herald-<version>-remote-keys.apk` from the [release page](https://github.com/iwinties/herald/releases/latest) and install it like Herald. Either app can go first. If you install the add-on before Herald, Android connects them once Herald is installed.
2. Open **Herald Remote Keys** from the TV’s apps. Choose **Enable Remote Keys**, read the AccessibilityService API disclosure and choose **Agree & open settings**. Turn on **Herald Remote Keys** in Android Accessibility.
3. Back in Herald Remote Keys, wait for **Remote Keys is on**. Then choose the shortcut and keys in Herald under **Remote**, as on Remote shortcut.

<details>
<summary><b>Recover:</b> Android says the setting is restricted, or the TV has no Accessibility switch</summary>

Open **Settings → Apps → Herald Remote Keys**, choose **Allow restricted settings**, then choose **Enable Remote Keys** again. Android applies this to Accessibility apps installed from a browser or file manager. An APK installed over ADB (`adb install herald-<version>-remote-keys.apk`) isn’t restricted. On Fire TV, or a TV without that switch, turn it on from a computer with ADB and keep the Accessibility services that are already on:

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
| **Update Herald and Herald Remote Keys** | Install the add-on from the latest release. If Herald was installed after an older add-on, reinstall the add-on. |
| **Herald comes from a different source** | Install Herald from Google Play or Herald’s GitHub releases, and the add-on from Herald’s GitHub releases. Builds from anywhere else can’t connect. |
| **Herald’s own shortcut is in charge** | The Remote shortcut edition is installed, so its built-in shortcut runs your keys and the add-on stays idle. No button acts twice. |

Google Play updates Herald without touching the add-on, and Herald’s updates keep it connected. Update the add-on from the release page when a new one is out. Home Assistant never installs or updates it. To stop using it, turn it off in Android Accessibility or uninstall Herald Remote Keys. Herald reports the shortcut as off right away.

## Pause remote shortcuts

In Herald, open **Remote → Pause remote shortcuts**. Turn it on to give buttons back to Android while keeping your assignments. Turn it off to resume. The setting survives a restart and starts off on a new install. You can also use the **Pause remote shortcuts** switch in Home Assistant.

Pausing stops Hold Back, Hold OK, Mute and learned actions. Resume before adding or testing a button. Android Accessibility stays enabled, so a connected Herald can still send Home and Back. ADB button monitoring and other remote apps keep their own settings.

If the remote feels slow, try the same D-pad presses with pause on and off. The Remote page shows the provider, Accessibility connection, filtering state and how many learned keys are active. Wait for **Filtering off** before comparing. If you use the add-on, update both apps for the latest gesture handling and status details.

## Remote keys

Use the **Remote shortcut** edition or the [Herald Remote Keys add-on](#herald-remote-keys-add-on), and [turn on the shortcut](#focus-a-camera-monitor-with-the-remote).

1. Open **Remote → Remote keys → Add key**. Press the button within 20 seconds.
2. Choose an action for **Press**, **Hold** or **Double press**:
   - **Open HUD** opens the status overlay.
   - **Focus monitor** returns to the last parked camera monitor.
   - **Home Assistant** sends a [button event](HOME_ASSISTANT.md#events) to Home Assistant (Pro).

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
| Focus the parked camera monitor | `co.tbrkr.herald.action.FOCUS_MONITOR` | **Camera** |

- **tvQuickActions** starts custom Activity intents. Add one with package `co.tbrkr.herald`, class `co.tbrkr.herald.ShortcutActivity` and an action from the table.
- **Button Mapper** and **Projectivy Launcher** can use app shortcuts where their picker lists them. Choose Herald’s **Open HUD**, **Toggle HUD** or **Camera**. Whether a picker lists them depends on the app, its version and the TV. Projectivy needs to be the default launcher.
- **ADB:** `adb shell am start -a co.tbrkr.herald.action.TOGGLE_HUD`

We tested the intents with ADB on the Android TV emulator, not with each mapper. The intents carry no extras, and Herald needs no permission to receive them.

## Amazon Fire TV

Herald runs on Amazon Fire TV devices with **Fire OS 7** (Android 9, API 28), **Fire OS 8** (Android 10-11, API 29-30), and later Android-based Fire OS TVs. Verified on real Fire OS 8 hardware (Fire TV Stick 4K 2nd Gen, Fire OS 8.1.8.6 / Android 11). [Watch the Fire TV setup video](https://youtu.be/048NN7V6bC0) or the [42-second Fire TV Short](https://youtube.com/shorts/iliAflU0zXE).

| Fire TV | Works? |
|---|---|
| **Fire OS 7**, such as Fire TV Stick 3rd gen, Lite, Stick HD 2024, 4K Max 1st gen, and Cube 2nd/3rd gen | Yes |
| **Fire OS 8**, such as Fire TV Stick 4K 2nd gen 2023, 4K Max 2nd gen 2023, 4K Plus 2025, 2/4-Series and Omni QLED 2025, and Ember Artline 2026 | Yes |
| **Fire OS 6 and older** (Android 7.1, API 25), such as Fire TV Stick 4K 1st gen 2018 and Cube 1st gen | No. Herald requires Android 8 (API 26) or later. |
| **Vega OS**, including Fire TV Stick 4K Select 2025, Fire TV Stick HD 2026, and Fire TV Stick 4K 3rd gen 2026 | No. Vega OS runs no Android apps. |

Check **Settings → My Fire TV → About** on the device: supported Fire TVs list a Fire OS 7 or Fire OS 8 version.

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
adb shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow
adb shell cmd appops write-settings
```

Running `cmd appops write-settings` flushes the grant to disk so an immediate reboot does not drop it.

### Staying alive on Fire OS

- **Doze exemption:** Fire TV has no battery optimization screen for Herald. From a computer, exempt Herald from Doze with:

```sh
adb shell dumpsys deviceidle whitelist +co.tbrkr.herald
```

- **Home Assistant restart recovery:** Keep **Restart Herald over ADB if it stops answering** turned on under **Configure → TV settings → TV app updates (ADB)** so Home Assistant can restart Herald over local ADB if it stops answering for 2 minutes while the TV is awake.
- **Cold reboot and standby behavior:** Both `SYSTEM_ALERT_WINDOW` and `MonitorShortcut` survive reboots, and Herald starts automatically after a reboot. On Fire OS 8, Amazon runs more than 90 serialized system and app boot receivers before user apps, so expect Herald to start answering roughly 2 to 3 minutes after a cold reboot. Standby keeps Herald running and responsive without a restart.

### Herald Pro on Fire TV

Sideloaded Fire TV APKs activate Herald Pro through web checkout at `herald.tbrkr.co` ($5.99 one-time for your whole household, verified offline on the TV), with no Google Play Billing or Amazon In-App Purchasing required. Open **Herald → Herald Pro → Activate by phone** on the Fire TV and scan the QR code (or enter the code at `herald.tbrkr.co/activate`). If you already activated Herald Pro on another TV or in Home Assistant, Home Assistant automatically syncs your household license to the Fire TV after pairing.

## Automatic TV updates

### Android TV and Fire TV over ADB

On each paired TV’s Home Assistant entry, open **Configure → TV settings → TV app updates (ADB)**. Turn on **Allow Home Assistant to update this TV over ADB** and [authorize the connection](HOME_ASSISTANT.md#updates-and-recovery). Leave network debugging available on your trusted network.

**Keep Herald updated daily, including prereleases** is on by default for new and existing authorized TVs. Home Assistant checks GitHub about a minute after setup or restart and then daily. It retries offline TVs and temporary download failures after an hour. It installs only a newer official APK for the installed Standard or Remote shortcut edition. A published prerelease can put the TV ahead of the integration. HACS updates the integration separately.

Clear the daily option for manual updates only, even when the TV is offline. One-click installs and restart recovery stay available. An update can interrupt Herald. An installation already sent to Android may finish. ADB debugging alone, remote buttons and shortcut recovery do not authorize installs. Google Play manages its edition. Update the [Remote Keys add-on](#herald-remote-keys-add-on) separately.

### Samsung Tizen and LG webOS installers

**Automatic TV updates are on by default** (since Samsung installer `0.1.1` and LG installer `0.1.2`; current releases are **Samsung `0.1.2`** and **LG `0.1.7`**). Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time. Routine updates keep the existing installation in place. Both current installers warn before any removal or reinstall; if you see a removal warning, choose **Cancel** to keep the app and check the [update requirements](#keeping-your-free-limits).

- **Samsung Tizen** — Keep Developer Mode enabled and Herald running on the TV. The installer uses local discovery to match running Herald receivers with saved Samsung signing profiles. It needs one valid profile for the TV identifier. If the TV cannot be discovered or several profiles match, select the TV and the right profile in the wizard, then choose **Enable for selected TV**. Renew expired certificates manually.
- **LG webOS** — The installer checks saved TVs using their verified SSH host keys and looks for the installed Herald app. Keep Developer Mode or your existing Homebrew connection available. Renew Developer Mode separately before expiry. If LG removes Herald after a session expires, restore access and reinstall Herald manually. The original Free limits, settings and pairings can be lost.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks begin about a minute after startup. The installer retries unavailable TVs after an hour. Choose **Refresh status** for the last result and next check. The installer verifies TV identity, version, compatibility and the package checksum. Updates may interrupt Herald without bringing it to the foreground. You may need to reopen it. An installation already sent to the TV may finish.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. HACS updates the Home Assistant integration separately. A new integration release with the same TV package won't reinstall Herald.

## Samsung Tizen

> **Preview.** Herald for Samsung Tizen (`0.4.0`, installer `0.1.2`) passes automated receiver, packaging and Home Assistant tests, and was checked on Tizen 9.0 and Tizen 4.0 TVs. No Samsung TV store listing is available; install via Developer Mode and the free installer below.

**You need:**

- A Samsung TV on Tizen 4.0 or later (2018 and newer) on the same network as the installer.
- A free Samsung account. It signs one certificate for up to 50 TVs, valid for one year.
- Developer Mode, turned on once per TV:
  1. Press **Home**, open **Apps**, then enter **1 2 3 4 5** on the number pad. On a Smart Remote without number keys, press **123** first.
  2. Turn **Developer Mode** on and set **Host PC IP** to the computer that runs the installer, for example `192.0.2.10`. The installer shows the address to enter.
  3. Cold-reboot the TV: hold **Power** for 5 seconds until the Samsung logo appears, or unplug it for 10 seconds. Standby is not enough.

The installer reads the TV’s Tizen version and picks the right package: the main `.tpk` for Tizen 9.0+, or the `tizen40` `.tpk` for Tizen 4.0-8.x. It signs Herald locally with your Samsung certificate and the TV’s DUID, so the package installs only on your TVs.

**Choose an installer:**

| Installer | Best for | Start |
|---|---|---|
| **Home Assistant add-on** | Home Assistant OS or Supervised | [Add the repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald), install **Herald Tizen Installer** (port 8099, prebuilt `amd64` and `aarch64` images on GHCR), start it and choose **Open Web UI**. |
| **Desktop app** | Any Linux, macOS or Windows computer | Download `herald-tizen-installer-<version>-linux-x64`, `-osx-arm64` or `-win-x64.exe` and its `.sha256` from the [release page](https://github.com/iwinties/herald/releases/latest). Run it with `serve` and open `http://127.0.0.1:8799`. No .NET install needed. On macOS, run `codesign --force --sign - <file>` once first. |
| **Docker** | A server without Home Assistant | Run `ghcr.io/iwinties/herald-tizen-installer` with host networking, then open `http://127.0.0.1:8799` on that machine. |
| **Apps2Samsung** | You already use Apps2Samsung or TV-Store | Install Herald’s unsigned `.tpk` from its manifest. [Details](../tizen/installer/apps2samsung/README.md) |

[Installer guide and CLI](../tizen/installer/README.md)

**Steps** (the same four in every installer):

1. **Discover.** Scan for Samsung TVs or type the TV’s IP address. The wizard tells you if Developer Mode is off, the Host PC IP is wrong or the TV needs a cold reboot.
2. **Certificate.** Sign in with your Samsung account. In the Home Assistant add-on, the browser lands on a `http://localhost:4794/signin/callback` page that can’t load. That is expected: copy the full address, paste it into the wizard and choose **Provision Certificate**. Download the backup `.zip` and keep it safe.
3. **Install.** Choose **Install / Update Latest Release**. The installer checks the release SHA-256, signs, installs and opens Herald. To pair Home Assistant without standing at the TV, turn on **Headless bootstrap pairing** first.
4. **Pair.** Compare the TLS fingerprint the wizard shows, then add the discovered TV in **Home Assistant → Settings → Devices & services → Herald**. To pair a phone, open **Herald TV Companion** on the same network and add the TV; the phone starts pairing and brings up the QR code and six-digit code on the TV.

**Verify:** Herald’s **Home & Status** tab shows the TV address and TLS SHA-256 fingerprint, and the wizard shows the receiver answering on port 7979. Send a [test card](HOME_ASSISTANT.md#test-the-tv-connection).

**Update a Samsung TV.** Open **Herald Tizen Installer** (`0.1.2`) in Home Assistant or reopen the desktop installer. Select the TV and choose **Install / Update Latest Release**. Reuse its signing certificate to keep your settings, pairing and [original Free limits](#keeping-your-free-limits). Repeat for each TV.

The running installer [updates eligible TVs automatically](#automatic-tv-updates). The Home Assistant update entity shows the installed Tizen version.

**On the TV:** open Herald from **Apps**. Its four tabs are **Home & Status** (address, fingerprint, Start Pairing for Home Assistant, Test Card), **Settings** (including **Display · Viewing mode** and **Camera Tours**), **Look Gallery** (all 74 built-in Looks and your custom Looks), and **Herald Pro**. In **Look Gallery**, press **Right** to choose an apply target (**General**, **Doorbell**, **Camera**, **Alert**, **HUD Chips**) or **Edit**, then **OK**. Choosing **Edit** lets you copy an included Free Look or edit and delete eligible local Looks (Free colors, placement and shared typography) within your TV’s custom slots without spending an import. To design a Look on your phone or computer, scan the **Design Studio** QR card under the list and import it. See the [Free import policy](QUICK_CONTROLS.md#free-import-and-custom-look-policy).

<details>
<summary><b>Recover:</b> Tizen install or receiving problems</summary>

| Problem | Fix |
|---|---|
| The installer can’t reach the TV | Check **Host PC IP** in Developer Mode, then cold-reboot the TV. SDB uses TCP port 26101. |
| “Author certificate mismatch” | Restore the certificate backup you used before. The installer reuses your existing author certificate when you add another TV. |
| Herald is gone after unplugging the TV | Samsung doesn’t start sideloaded apps after a full power cycle. Open Herald once from **Apps**, or run the installer’s **Launch**. Standby keeps Herald running. |
| Spoken announcements are silent | Some Samsung TVs report text-to-speech without playing it. Chimes and audio clips still play. |
| A camera won’t play on Tizen 4.0-8.x | Older TVs lack a built-in browser engine, so Herald bridges WebRTC itself and falls back to `push`. See [camera monitors](HOME_ASSISTANT.md#camera-monitors). |
| Certificate expired | Sign in again in step 2. Samsung certificates last one year. |

</details>

**Not available on Samsung Tizen:** Android ADB updates and repairs, Apple Bluetooth (ANCS) alerts, Now Playing artwork, and cross-window backdrop blur (Herald draws frosted glass instead). Tizen 4.0-8.x reports `camera_crop_v1: false`, so camera framing shows the full picture there.

Some sets can decode only one video stream at a time. If an image freezes when you add another camera, try [a rotating tour or a wall of JPEG feeds](CAMERAS.md#saved-camera-tours).

## LG webOS

<a id="lg-webos-preview"></a>

> **Preview.** Herald for LG webOS (`0.2.1`, installer `0.1.7`) passes automated receiver, packaging, Home Assistant and browser tests, but **has not yet been tested on an LG TV**.

| Package | What it does |
|---|---|
| **Overlay `.ipk`** (sideloaded, full receiver) | Adds Herald’s local background receiver to the webOS overlay app. Needed for the HTTPS API, cards over other apps, Home Assistant pairing, live cameras, MQTT, ntfy, TvOverlay compatibility and Herald Pro. |
| **Store Preview** (card-only, not yet listed in the LG Content Store) | The LG Content Store allows no bundled background receiver or transparent overlay, so this build runs as a foreground Look Gallery and preview only. It can’t receive alerts, pair or apply Looks. |

The full receiver requires **webOS TV 22 or later** with Node.js 12.21 or newer. Use an LG TV on the same network as the installer and either LG’s **Developer Mode** app or a rooted TV with Homebrew Channel and SSH.

**Choose an installer:**

| Installer | Best for | DevMode timer | Start |
|---|---|---|---|
| **Home Assistant add-on** | Home Assistant OS or Supervised | Renewed every 24 hours while the add-on runs (it starts with Home Assistant) | [Add the repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald), install **Herald webOS Installer** (port 8098, prebuilt `amd64` and `aarch64` images on GHCR), start it and choose **Open Web UI**. |
| **Docker or Node CLI** | A server or computer without Home Assistant | Renewed while `serve` or the container runs. Otherwise schedule `renew-devmode --all`. | Run `ghcr.io/iwinties/herald-webos-installer` with host networking, or `node webos/installer/app/cli.mjs serve`, then open `http://127.0.0.1:8798`. |
| **Rooted (`webosbrew`)** | TVs with Homebrew Channel and SSH on port 22 | None. Rooted TVs have no timer. | Choose root mode in the wizard or use `install --mode homebrew_root --elevate`. For [SSH key access](../webos/installer/README.md#rooted-ssh-keys), enroll the TV first. For startup at boot, open Homebrew Channel first and select both elevation and boot persistence in the wizard, or add `--install-initd` with `--elevate` on the CLI. |

[Installer guide and CLI](../webos/installer/README.md)

**Steps** (Developer Mode):

1. On the TV, install **Developer Mode** from the LG Content Store, sign in with your LG developer account, turn on **Dev Mode Status**, then turn on **Key Server**. Note the 6-character passphrase.
2. In the installer, discover the TV and enter the passphrase. It fetches the TV’s SSH key over your network and stores it locally. You can turn **Key Server** off afterward.
3. Choose **Install / Update Latest Release**. The installer checks the `.ipk` SHA-256, installs it and opens Herald.
4. Pair from **Home Assistant → Settings → Devices & services → Herald** (discovered as `_herald._tcp.local`, or add manually by TV IP and port `7979` using the 6-digit code from the TV's **Settings → Pair Home Assistant (Admin)**). To pair a phone, open **Herald Companion** on Android or iOS, choose **Add TV**, and enter the TV's IP and port `7979`; the phone initiates pairing and displays the QR code and 6-digit code on the TV.

**Verify:** the installer shows three status lines. `Installed` should be `yes`. `Automatic DevMode renewal` is `active` while the add-on, container or `serve` keeps running, or `not needed` on rooted TVs. `Boot persistence` applies only to rooted TVs.

**Developer Mode after a restart.** Keep the installer running with automatic TV updates enabled. It checks once a minute whether the background receiver is available and tries to start it once Developer Mode is ready. Use **Automatic TV updates → Refresh status** to check the result. LG may deny background startup. See [recovery and retry limits](../webos/installer/README.md#automatic-tv-updates). The rooted boot script is separate.

**Rooted TV needs SSH access?** Choose **Create TV key & enroll**. Add the displayed public line to the TV’s authorized keys using your existing administrative access. Choose **Test Root SSH**. Use a trusted connection and verify the key before authorizing it. If the receiver uses a custom HTTPS port, enter it when saving the TV.

**Rooted TV stops receiving after a reboot?** Update the LG installer to `0.1.7`. It can ask Luna to start Herald when the TV resets Homebrew Channel permissions. Leave those permissions unchanged. Automatic updates can refresh an existing Herald boot script on the next eligible check. To refresh it manually, select the saved rooted TV and choose **Run Elevate & init.d Now**. Cold restart the TV, then choose **Check TV** before opening Herald. [Boot checks and troubleshooting](../webos/installer/README.md#checking-the-result)

**Update an LG TV.** Open **Herald webOS Installer** (`0.1.7`), select the TV and choose **Install / Update Latest Release**. Repeat for each TV. The installer fetches the current overlay package, checks its SHA-256 checksum and updates in place so you keep your settings, pairing and [original Free limits](#keeping-your-free-limits).

Check that the installer verifies the expected receiver over HTTPS. If a running instance delays boot setup, restart the TV and check again. Store preview replaces the receiver and has no pairing step.

The running installer [updates eligible TVs automatically](#automatic-tv-updates). The Home Assistant update entity shows the installed webOS version.

**On the TV:** open Herald from the launcher. **Settings** includes **Display · Viewing mode**, **Camera tours**, **Chip position**, **Card position**, **Pair Home Assistant (Admin)** and phone-first Companion pairing instructions. **Gallery** lists the 74 built-in Looks and your custom Looks. With the overlay receiver, press **OK** to apply the selected Look to general cards, **Green** to preview, or **Red** (**Edit**) to copy an included Free Look or edit and delete eligible local Looks (Free colors, placement and shared typography) within your TV’s custom slots without spending an import. To design a Look in your browser, scan the **Design Studio** QR card and import it. See the [Free import policy](QUICK_CONTROLS.md#free-import-and-custom-look-policy).

**Opening Herald with the LG remote:**

- **Unrooted TVs (Quick Access):** Open Herald once and assign it to a Quick Access number (`1`-`8`). Long-pressing that number from any app or HDMI input toggles Quick Controls (or opens Settings if no controls are configured).
- **Rooted TVs (`webosbrew`):** Global button remapping (`/v1/remote_keys`, `remote_keys_v1`) unlocks automatically when `/dev/input` is readable. You can also bind streaming buttons with `org.webosbrew.inputhook` to `luna://co.tbrkr.herald.service/triggerShortcut`.

<details>
<summary><b>Recover:</b> webOS install or receiving problems</summary>

| Problem | Fix |
|---|---|
| Herald disappeared after a few weeks | LG removes Developer Mode apps when the 999-hour timer runs out. Keep the add-on or container running, or run `renew-devmode --all` on a schedule, then reinstall. |
| `Automatic DevMode renewal: inactive` | A one-shot CLI command doesn’t renew. Keep `serve`, the container or the add-on running. |
| The installer can’t fetch the key | Turn **Key Server** back on in the Developer Mode app and enter the current passphrase. |
| Herald doesn’t start after a reboot on a rooted TV | Run the installer with `--install-initd` to add the optional boot script. |

</details>

**Platform notes:**

- **Voice, audio focus and TV control:** On-TV speech (webOS speech with a browser fallback) and Doorbell Answer Mode audio focus (`focus_hold_v1`). Where the TV allows it, Herald also reports the foreground app, launches apps and HDMI inputs, steps or mutes volume, and controls media playback per app (`media_target_v1`).
- **Not available on LG webOS:** Android ADB updates and restarts (hidden automatically in Home Assistant), Now Playing artwork, Apple Bluetooth (ANCS) alerts, and live cross-window backdrop blur.
- **Herald Pro:** Activate with **Herald Pro → Activate by phone** (QR code at `herald.tbrkr.co/activate`), or let Home Assistant sync your household license.
