# Install and pair Herald

Herald runs on Android TV and Google TV with Android 8 or later. [Watch the 2-minute setup video](https://youtu.be/w-hY7ra9Dtk).

### Sideload the TV app

Choose an APK from the [official release page](https://github.com/iwinties/herald/releases/latest). Both editions support Free and Pro. If you use remote keys, keep choosing **Remote shortcut** when you update.

| Edition | What it includes |
|---|---|
| **Standard** · `herald-<version>.apk` | Alerts, announcements, cameras, clock, status chips, the HUD, Home Assistant controls and the app list. Pro adds app launch and `AudioManager` controls. Standard omits Accessibility, Usage Access and Notification Access. |
| **Remote shortcut** · `herald-<version>-remote-shortcut.apk` | Everything in Standard, plus remote keys (Accessibility), the current app (Usage Access) and media details and artwork (Notification Access). You choose which permissions to allow. |

1. Enter **`7352769`** (**Standard**) or **`9414112`** (**Remote shortcut**) in Downloader, download the APK in your TV browser, or transfer it to the TV and open it in a file manager.
2. Open the APK. If prompted, allow the browser or file manager under **Install unknown apps** or **Unknown sources**. Open the APK again.
3. Choose **Install** or **Update**, then **Open**. You can turn off the installer permission afterward.

To switch editions, open the other APK and choose **Update**. Switching at the same version on Android TV 16 kept settings and pairing. If you switch back to Remote shortcut, open **Display → More options → Remote shortcut** and turn on Accessibility again if prompted.

Keep **Google Play Protect** on. It checks APKs separately from **Install unknown apps**. Enhanced Fraud Protection may warn you or block installation, especially for apps that declare Accessibility or Notification Listener permissions. Standard omits those permissions, but results vary by device. No Herald APK or bundle declares `REQUEST_INSTALL_PACKAGES`.

### Updating Herald

On Home Assistant 2026.11 or later, update the Herald integration under **Settings → Updates**. On 2026.10, update it in HACS. Restart Home Assistant after updating, then install the matching APK over the existing app on each TV. A normal upgrade from 0.8.0 to 0.9.0 keeps your pairing. [See what changed](../CHANGELOG.md#090). Reimport any updated [blueprints](HOME_ASSISTANT.md#blueprints) you use and check their saved settings. Try [the camera test](HOME_ASSISTANT.md#test-a-camera-on-one-tv) or [build a card in Studio](CAMERAS.md#generate-the-yaml).

Choose an update method. Herald itself never needs **Install unknown apps**.

- **Home Assistant over local ADB.** On the paired TV entry, open **Configure → TV settings → TV app updates (ADB)**. Use `update.<tv>_herald_app` for one-click updates. Home Assistant checks the SHA-256 hash and release signature and keeps Accessibility enabled. For 0.6.3 or earlier, choose **Standard** or **Remote shortcut** manually. From 0.7.0 on, choose **Match the TV** for automatic detection. [Home Assistant integration](HOME_ASSISTANT.md#what-the-integration-provides)
- **Obtainium.** Track GitHub releases on your TV with the preset for [Standard](obtainium/herald-standard.json) or [Remote shortcut](obtainium/herald-remote-shortcut.json).
- **Downloader or TV browser.** Enter **`7352769`** (**Standard**) or **`9414112`** (**Remote shortcut**) in Downloader, or open **About → Update Herald** for a QR code and the link for your edition (`herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut`). Select **Check for update** to check GitHub on demand.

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
| Announcement volume, voice or chime | **Sound & voice**. Voice tests are under **More options**. |
| MQTT, ntfy or TvOverlay | **Integrations**, then select the sender. |
| Current app and Now playing | Start receiving on **Remote shortcut** and open **Setup → Current app** or **Setup → Now playing**. Each explains its optional access before opening TV settings. [Check the readings in Home Assistant](HOME_ASSISTANT.md#check-app-and-playback-access). |
| Connection or permission problems | **Status**. **Setup** shows overlay permission and receiving status. |

## Connect a phone

On Herald 0.9.0 or later, open **Pairing & clients → Connect a phone** to pair [Herald Companion](COMPANION.md). Choose this TV in Herald Companion and compare its fingerprint and requested permissions before entering the code. A phone app that can scan may read the QR code beside it instead. Choose **Shared cameras** to add a source for household phones. A **Pair an app or script** code grants full access to an administrator.

## Remote keys

Use the **Remote shortcut** edition and [turn on the shortcut](#focus-a-camera-monitor-with-the-remote). Open **Display → More options → Remote keys → Add key**. Press the button within 20 seconds.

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

1. Open **Display → More options → Remote shortcut**.
2. Read the AccessibilityService API disclosure. To continue, choose **Agree & open settings** and enable **Herald remote shortcut** in Android Accessibility.
3. With **Hold Back** selected (the default on Android 8 and later), hold Back for the TV’s normal long press. Herald returns to the same camera on the last parked monitor. A short press still goes back when you release the button.

You can also choose **Off**, **Hold OK** (Android 13 and later) or **Mute**. Press Mute once to focus the monitor and again to control sound. Some remotes send Mute straight to the TV or soundbar. Android reserves Home. The [Home Assistant Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv) works with either APK.

If the shortcut stops working after an update or crash, check Android Accessibility. Android may have turned it off. Follow the Home Assistant repair prompt or turn it back on in settings.

### Open the clock and status chips on demand

Under **Display**, turn on the clock. Set **Clock visibility** or **Show status chips** to **On demand**. Select **Try HUD** to preview the overlay. Press **Back** to return to your program.

In the Remote shortcut edition, choose **More options → Shortcut opens → HUD** and enable **Remote shortcut**. This gesture also shows cameras sent with **With HUD**. Press **Back** to shrink a full-screen camera, then again to hide it. **Dismiss monitor** removes it until a sender opens it again. Home Assistant can [open the HUD](../examples/home-assistant.md#open-the-tv-status-overlay) on either edition.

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
