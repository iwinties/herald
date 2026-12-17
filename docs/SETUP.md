# Install and pair Herald

Herald runs on Android TV, Google TV, and [Amazon Fire TV](#amazon-fire-tv) (Fire OS 7 and 8) with Android 8 or later. [Watch the 2-minute setup video](https://youtu.be/w-hY7ra9Dtk).

To send messages from a phone, install Herald TV 0.9.0 or later using the steps below. Then get [Herald TV Companion for iPhone and iPad](https://apps.apple.com/app/id6847168187) or [join the Android beta](https://herald.tbrkr.co/companion?ref=github#android) and [pair your phone](COMPANION.md#pair-a-phone).

### Sideload the TV app

Choose an APK from the [official release page](https://github.com/iwinties/herald/releases/latest). Both editions support Free and Pro. If you use remote keys on **Remote shortcut**, keep choosing it when you update. On **Standard** or Herald from Google Play, add the [Herald Remote Keys add-on](#herald-remote-keys-add-on) instead.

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

### Updating Herald

On Home Assistant 2026.11 or later, update the Herald integration under **Settings → Updates**. On 2026.10, update it in HACS. Restart Home Assistant after updating, then install the matching APK over the existing app on each TV. A normal upgrade from 0.8.0, 0.9.0, 0.9.1, 0.9.2 or 0.9.3 to 0.9.4 keeps your pairing. [See what changed](../CHANGELOG.md#094). Reimport any updated [blueprints](HOME_ASSISTANT.md#blueprints) you use and check their saved settings. Try [the camera test](HOME_ASSISTANT.md#test-a-camera-on-one-tv) or [build a card in Studio](CAMERAS.md#generate-the-yaml).

Choose an update method. Herald itself never needs **Install unknown apps**.

- **Home Assistant over local ADB.** On the paired TV entry, open **Configure → TV settings → TV app updates (ADB)**. Use `update.<tv>_herald_app` for one-click updates. Home Assistant checks the SHA-256 hash and release signature and keeps Accessibility enabled. For 0.6.3 or earlier, choose **Standard** or **Remote shortcut** manually. From 0.7.0 on, choose **Match the TV** for automatic detection. [Home Assistant integration](HOME_ASSISTANT.md#what-the-integration-provides)
- **Obtainium.** Track GitHub releases on your TV with the preset for [Standard](obtainium/herald-standard.json) or [Remote shortcut](obtainium/herald-remote-shortcut.json).
- **Downloader or TV browser.** Enter **`7352769`** (**Standard**), **`9414112`** (**Remote shortcut**), or **`9247254`** (**Remote Keys add-on**) in Downloader, or open **About → Update Herald** for a QR code and the link for your edition (`herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut`). Select **Check for update** to check GitHub on demand.

### Set up with the remote

Open **Herald → Setup**. Turn on **Show cards over other apps**, choose **Test card**, then **Start receiving**. The TV shows its address. Receiving stays on after restarts and updates. If cards don’t appear, check the overlay permission here first.

On Fire TV, if there’s no overlay setting, choose **Start receiving**, then **Pairing & clients → Pair an app or script**. Pair in Home Assistant and use its [ADB repair](HOME_ASSISTANT.md#what-the-integration-provides) to allow overlays. You can also run `adb shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow` from a connected computer.

### Pair an application

For Home Assistant, [add the TV in Devices & services](HOME_ASSISTANT.md#add-a-box). For a script, open **Pairing & clients → Pair an app or script** and follow the [HTTPS example](API.md#pairing-and-device-identity).

Check that the fingerprint matches the one on the TV before you enter the six-digit code. Codes expire after two minutes. To revoke access, remove the client under **Pairing & clients**.

### TV controls

| To change | Open |
|---|---|
| A card’s appearance | **Looks**. Press OK on a thumbnail for a full-size preview. |
| How doorbells, reminders or alarms behave | **Categories**. Choose a Look, speech or timing for each. |
| The clock, status chips or visible card count | **Display**. Put the clock and chips in the same position to group them. |
| Remote shortcuts, learned keys or playback focus | **Remote**. Choose what the shortcut opens, assign buttons or allow button focus during playback. |
| Announcement volume, voice or chime | **Sound & voice**. Voice tests are under **More options**. |
| MQTT, ntfy or TvOverlay | **Integrations**, then select the sender. |
| Current app and Now playing | Start receiving on **Remote shortcut** and open **Setup → Current app** or **Setup → Now playing**. Each explains its optional access before opening TV settings. [Check the readings in Home Assistant](HOME_ASSISTANT.md#check-app-and-playback-access). |
| Connection or permission problems | **Status**. **Setup** shows overlay permission and receiving status. |

## Connect a phone

On Herald 0.9.0 or later, open **Pairing & clients → Connect a phone** to pair [Herald Companion](COMPANION.md). Choose this TV in Herald Companion and compare its fingerprint and requested permissions before entering the code. A phone app that can scan may read the QR code beside it instead. Choose **Shared cameras** to add a source for household phones. A **Pair an app or script** code grants full access to an administrator.

## Herald Remote Keys add-on

Herald Remote Keys (`herald-<version>-remote-keys.apk`, Android package `co.tbrkr.herald.remote`) brings the [remote shortcut](#focus-a-camera-monitor-with-the-remote), [remote keys](#remote-keys) and Home Assistant’s Home and Back commands to **Standard** and to Herald from **Google Play**. Herald itself stays without the Accessibility permission. The add-on has no internet permission. It talks only to Herald on the same TV, over a local Android connection that both apps check is signed by the same developer. [Privacy details](PRIVACY.md#herald-remote-keys-add-on)

1. Enter **`9247254`** (`herald.tbrkr.co/dl/remote-keys`) in Downloader, or download `herald-<version>-remote-keys.apk` from the [release page](https://github.com/iwinties/herald/releases/latest) and install it like Herald. Either app can go first. If you install the add-on before Herald, Android connects them once Herald is installed.
2. Open **Herald Remote Keys** from the TV’s apps. Choose **Enable Remote Keys**, read the AccessibilityService API disclosure and choose **Agree & open settings**. Turn on **Herald Remote Keys** in Android Accessibility.
3. Back in Herald Remote Keys, wait for **Remote Keys is on**. Then choose the shortcut and keys in Herald under **Remote**, as on Remote shortcut.

If Android says the setting is restricted, open **Settings → Apps → Herald Remote Keys**, choose **Allow restricted settings**, then choose **Enable Remote Keys** again. Android applies this to Accessibility apps installed from a browser or file manager. An APK installed over ADB (`adb install herald-<version>-remote-keys.apk`) isn’t restricted. On Fire TV, or a TV without that switch, turn it on from a computer with ADB and keep the Accessibility services that are already on:

1. Run `adb shell settings get secure enabled_accessibility_services`.
2. If it prints `null` or nothing, run `adb shell settings put secure enabled_accessibility_services co.tbrkr.herald.remote/.RemoteKeysService`. Otherwise, put back what it printed, without `null` or an earlier `co.tbrkr.herald.remote/.RemoteKeysService` entry, and add `:co.tbrkr.herald.remote/.RemoteKeysService` at the end, for example `adb shell settings put secure enabled_accessibility_services 'com.example/.Service:co.tbrkr.herald.remote/.RemoteKeysService'`.
3. Run `adb shell settings put secure accessibility_enabled 1`.

Then open Herald Remote Keys. It shows the disclosure and stays idle, letting every button through, until you choose **Agree**. Home Assistant’s [Remote shortcut is off repair](HOME_ASSISTANT.md#what-the-integration-provides) does the same over ADB.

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

## Remote keys

Use the **Remote shortcut** edition or the [Herald Remote Keys add-on](#herald-remote-keys-add-on), and [turn on the shortcut](#focus-a-camera-monitor-with-the-remote). Open **Remote → Remote keys → Add key**. Press the button within 20 seconds.

To check a button first, choose **Remote keys → Test a button** and press it within 20 seconds. You’ll see its name, number and any assignment. The test is free. It won’t run or save a Herald action.

Choose **Test again** to check another button. Press **OK** or **Back** to cancel while you wait.

If time runs out, try another button. Android reserves some keys. Others go straight to the TV or soundbar.

Choose an action for **Press**, **Hold** or **Double press**.

- **Open HUD** opens the status overlay.
- **Focus monitor** returns to the last parked camera monitor.
- **Home Assistant** sends a [button event](HOME_ASSISTANT.md#events) to Home Assistant (Pro).

**Free** includes one shortcut. Use one learned key for the HUD or a monitor, or choose **Hold Back**, **Hold OK** or **Mute**. **Herald Pro** supports up to 16 learned keys alongside the classic shortcut. You can assign several actions per key and trigger Home Assistant.

A learned button replaces its normal action unless you turn on **Also do the normal action**. If **Press** is **None**, a short press does nothing except on Back and, from Android 13, OK. Those keep their usual short press. Choose **Only this remote** to limit the assignment to the remote you used.

When you assign **Double press**, Herald waits about 300 ms for a second press before acting on a single press.

Herald listens continuously while a key is assigned. The classic shortcut listens while it has something to open. During that time Android TV won’t repeat a held volume key. Press Volume Up or Down once per step. This doesn’t affect infrared volume buttons that go straight to a TV or soundbar.

We tested these buttons with a virtual Bluetooth remote on the Android TV emulator. Real remotes vary. Herald also can’t learn the voice or Assistant button, or keys sent directly to the TV or soundbar over infrared or HDMI-CEC.

| Button | Can Herald learn it? |
|---|---|
| Color buttons (red, green) | Yes |
| Number buttons | Yes |
| Menu | Yes |
| Play/Pause | Yes |
| Back | Yes |
| Volume Up and Down | No |
| Home | No |
| Power | No |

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

**Supported vs. unsupported Fire TV devices:**

- **Supported:** Fire OS 7 devices (such as Fire TV Stick 3rd gen, Lite, Stick HD 2024, 4K Max 1st gen, and Cube 2nd/3rd gen), Fire OS 8 devices (such as Fire TV Stick 4K 2nd gen 2023, 4K Max 2nd gen 2023, 4K Plus 2025, 2/4-Series and Omni QLED 2025, and Ember Artline 2026), and later Android-based Fire OS TVs.
- **Not supported (Fire OS 6 and older):** Herald requires Android 8 (API 26) or later. Fire OS 6 (Android 7.1, API 25) and older devices (such as Fire TV Stick 4K 1st gen 2018 and Cube 1st gen) cannot install the APK.
- **Not supported (Vega OS):** Amazon's Linux-based Vega OS devices (including Fire TV Stick 4K Select 2025, Fire TV Stick HD 2026, and Fire TV Stick 4K 3rd gen 2026) do not run Android apps and accept no Android APKs. Check **Settings → My Fire TV → About** on the device: supported Fire TVs list a Fire OS 7 or Fire OS 8 version.

### Choose a Fire TV edition

- **Standard (`herald-<version>.apk`, recommended default):** Use Downloader code **`7352769`** or `herald.tbrkr.co/dl/standard`. Includes cards, live cameras, Quick Controls, status chips, announcements, and Home Assistant controls without requiring Accessibility setup. Every edition can open the HUD (`herald.set_hud`) and focus parked camera monitors (`herald.focus_monitor`) from Home Assistant. Do not install the Google Play edition on Fire TV.
- **Remote shortcut (`herald-<version>-remote-shortcut.apk`, optional advanced):** Use Downloader code **`9414112`** or `herald.tbrkr.co/dl/remote-shortcut` if you want **Hold Back** or learned Alexa Voice Remote buttons (plus optional Usage Access and Notification Access). Fire OS 8's Accessibility settings screen hides third-party services and lists only Amazon's built-in options, so turn on `MonitorShortcut` over ADB (preserving any existing entries if `settings get secure enabled_accessibility_services` is non-empty):

```sh
adb shell settings put secure enabled_accessibility_services co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut
adb shell settings put secure accessibility_enabled 1
```

Once enabled, `MonitorShortcut` stays bound across cold reboots and standby. If Fire OS turns it off (for example after a force stop), Home Assistant's **Remote shortcut is off** (`shortcut_off`) repair can turn it back on over local ADB.

Alexa Voice Remote button support verified on Fire OS 8 with `MonitorShortcut`:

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

### Sideload on Fire TV

- **Downloader (no computer required):** Install **Downloader** by AFTVnews from the Amazon Appstore. On the Fire TV, open **Settings → My Fire TV → About**, select the device name 7 times to unlock **Developer Options**, then open **Developer Options → Install unknown apps** and turn it on for **Downloader**. Open Downloader, enter **`7352769`** (`herald.tbrkr.co/dl/standard`) for **Standard** or **`9414112`** (`herald.tbrkr.co/dl/remote-shortcut`) for **Remote shortcut**, install the APK, and open Herald.
- **ADB from a computer:** Turn on **Developer Options → ADB Debugging**, connect to `<fire-tv-ip>:5555`, and install the APK with `adb install -r herald-<version>.apk` (or use `tools/install-adb.sh <fire-tv-ip> --start-receiving`; see [Advanced ADB installation](ADB.md)).

### First-run setup and overlay permission

Fire TV has no Settings toggle for **Display over other apps** (`SYSTEM_ALERT_WINDOW`), and its App Info screen has no overlay switch. You can still finish setup with Home Assistant without a computer:

1. Open **Herald → Setup** on the Fire TV and choose **Start receiving** (confirm starting without cards for now).
2. Open **Pairing & clients → Pair an app or script** on the Fire TV so the 6-digit code appears inside Herald.
3. In Home Assistant (**Settings → Devices & services**), add the Fire TV (discovered over mDNS as `_herald._tcp.local`, or enter its IP and port manually), verify the fingerprint, and enter the code.
4. On the Fire TV, enable ADB Debugging if it is not already on: **Settings → My Fire TV → About**, select the device name 7 times, then open **Developer Options → ADB Debugging**.
5. On the paired TV entry in Home Assistant, open **Configure → TV settings → TV app updates (ADB)** and turn on ADB updates. Check the MD5 fingerprint and accept **Allow USB debugging?** on the Fire TV.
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

### Install with ADB

On a computer with Android platform-tools, connect over USB or wireless debugging. Use your TV’s serial and the APK filename.

```sh
adb devices
adb -s SERIAL install -r herald-VERSION.apk
```

Open Herald and follow [Set up with the remote](#set-up-with-the-remote). For wireless pairing, checksum verification or installation without a remote, see [Advanced ADB installation](ADB.md).

### Ports and removal

Herald uses HTTPS on port 7979 by default. PiPup uses the same port. If it’s busy, select **Use port** in Setup to take the next available port. When Home Assistant finds the TV again, it offers to update the address. The optional TvOverlay listener uses a separate port, usually 5001.

To stop incoming notifications, choose **Setup → Stop receiving**. Uninstalling Herald removes settings and pairings.

**If Herald stops receiving**, open it again. Check **Status → Last stop** for the reason. After a force stop, you must open Herald yourself.

Otherwise, Herald can restart at the next Android background check. These run at most once every 15 minutes and can take much longer. On Android 12 and later, open **Setup → More options → Battery (optional)** and check for **Exempt**. [Home Assistant](HOME_ASSISTANT.md#what-the-integration-provides) can also restart Herald if you enable ADB updates and restart.
