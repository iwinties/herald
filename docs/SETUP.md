# Install and pair Herald

Herald runs on Android TV and Google TV with Android 8 or later.

### Sideload the TV app

**Already use the remote shortcut?** Choose the remote-shortcut APK each time you update. Install it over Herald to keep your settings and pairing.

| Download on the [official release page](https://github.com/iwinties/herald/releases/latest) | Choose it for |
|---|---|
| **Herald** · `herald-<version>.apk` | Most TVs. Includes alerts, announcements, cameras, clock, status chips, HUD, Home Assistant controls, app listing, and Pro app launch / `AudioManager` media controls. Declares no Accessibility, Usage Access, or Notification Access permissions (cleanest for sideloading and Play Protect). |
| **Herald with remote shortcut** · `herald-<version>-remote-shortcut.apk` | All of the above, plus physical remote shortcuts and learned remote keys (optional Android Accessibility service) and local TV foreground-app / now-playing and artwork tracking (optional Usage Access and Notification Access). |

1. Download your chosen APK in a TV browser, or transfer it to the TV and open it from a file manager.
2. Open the APK. If prompted, allow the browser or file manager under **Install unknown apps** or **Unknown sources**, then open the APK again.
3. Select **Install** or **Update**, then **Open**. You can turn the installer permission off afterward.

To switch editions, open the other APK and choose **Update**. On Android TV 16, switching at the same version kept the pairing and settings. If you switch back to the remote-shortcut edition, open **Display → More options → Remote shortcut** and enable its Accessibility service again if prompted.

Google Play Protect checks the APK separately from the **Install unknown apps** permission. Some devices may warn or block an installation, especially when an APK declares Accessibility or Notification Listener permissions (Play Protect Enhanced Fraud Protection). `herald-<version>.apk` omits Accessibility, Usage Access, and Notification Access to keep sideloading as clean as possible, though no APK can guarantee a Play Protect verdict on every device. Keep Play Protect enabled. Herald never declares `REQUEST_INSTALL_PACKAGES` in any APK or bundle.

### Updating Herald

For 0.7.7, update the integration in HACS and restart Home Assistant. Install the matching APK over the existing app on each TV. Keep the remote-shortcut edition if you use remote keys, foreground app detection or now-playing sensors. No fresh pairing is required for a normal 0.7.6 upgrade. After updating both sides, try [Design Studio and the gallery](QUICK_CONTROLS.md#design-a-layout-in-your-browser). The QR opens the draft on a phone. Applying it requires confirmation in Home Assistant.

Choose whichever update flow fits your TV — none require giving Herald the **Install unknown apps** permission:

1. **Home Assistant one-click LAN ADB (recommended for ADB-enabled TVs):** Open **Configure → TV app updates (ADB)** on your paired TV in Home Assistant to enable verified one-click updates right from `update.<tv>_herald_app` (verifies SHA-256 and release signature, and keeps Accessibility enabled). When upgrading from `0.6.3` or earlier, select your installed edition (**Standard** or **Remote shortcut**) once because older TV builds do not report their edition yet; after upgrading to `0.7.0+`, switch to **Auto**. See [Home Assistant integration](HOME_ASSISTANT.md#what-the-integration-provides).
2. **Obtainium (automatic GitHub Releases tracking on TV):** Import the ready-made preset matching your edition into Obtainium:
   - Standard edition: [`docs/obtainium/herald-standard.json`](obtainium/herald-standard.json)
   - Remote-shortcut edition: [`docs/obtainium/herald-remote-shortcut.json`](obtainium/herald-remote-shortcut.json)
3. **Downloader / TV browser short links & QR:** Open **About → Update Herald** on your TV for a scannable QR code, edition-matched short URL (`herald.tbrkr.co/dl/standard` or `herald.tbrkr.co/dl/remote-shortcut`), and an explicit on-demand **Check for update** button.

### Set up with the remote

In **Herald → Setup**, allow **Show cards over other apps**, select **Test card**, then **Start receiving**. The receiving address appears on screen. Receiving stays enabled across reboots and updates. If an alert never appears, check overlay permission here first.

### Pair an application

For Home Assistant, [add the TV in Devices & services](HOME_ASSISTANT.md#add-a-box). For a script, open **Pairing & clients → Pair an app or script** and follow the [HTTPS pairing example](API.md#pairing-and-device-identity). Compare the fingerprint on the TV before entering the six-digit code. Codes expire after two minutes. Remove a client under **Pairing & clients** to revoke access.

### TV controls

| To change | Open |
|---|---|
| A card’s appearance | **Looks**. Press OK on a thumbnail for a full-size preview. |
| How doorbells, reminders or alarms behave | **Categories**. Choose a Look, speech or timing for each. |
| The clock, status chips or visible card count | **Display**. Put the clock and chips in the same position to group them. |
| Announcement volume, voice or chime | **Sound & voice**. Voice tests are under **More options**. |
| MQTT, ntfy or TvOverlay | **Integrations**, then select the sender. |
| Connection or permission problems | **Status**. **Setup** shows overlay permission and receiving status. |

## Remote keys

In **Herald with remote shortcut**, Herald can learn buttons on your remote and give each one an action. Turn the remote shortcut on first (see the next section), then open **Display → More options → Remote keys → Add key** and press the button within 20 seconds.

A key can do something on a **Press**, a **Hold** and a **Double press**:

- **Open HUD** opens the status overlay.
- **Focus monitor** returns to the last parked camera monitor.
- **Home Assistant** sends the press to Home Assistant as a button event (Herald Pro). See [Remote keys in Home Assistant](HOME_ASSISTANT.md#events).

Herald Free has one remote shortcut: either one learned key that opens the HUD or a monitor, or the classic **Hold Back**, **Hold OK** or **Mute**. Herald Pro allows up to 16 keys, more than one action per key, Home Assistant actions, and the classic shortcut next to them.

A learned button stops doing its normal job unless you turn on **Also do the normal action**. With **Press** set to None, a short Back (and OK on Android 13 and newer) still does its normal job, and a short press of any other learned button does nothing. **Only this remote** limits a key to the remote you learned it from.

A **Double press** makes that button wait about 300 ms after a single press to see whether a second press follows, so its single press reacts a little later.

While any key is learned, Herald listens to the remote all the time. The classic shortcut does the same while it has something to open. During that time Android TV doesn't repeat a held volume button, so holding Volume Up or Down changes the volume by one step. Press it again for each step. A remote that sends volume straight to the TV or soundbar over infrared isn't affected.

Some buttons never reach Herald: Home, Power, the voice or Assistant button, Volume Up and Down, and buttons a remote sends straight to the TV or soundbar over infrared or HDMI-CEC. These were checked with a virtual Bluetooth remote on the Android TV emulator. Real remotes can differ.

| Button | Herald can learn it |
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

Press **Back** to minimize a fullscreen monitor. From an independent corner monitor, press **Back** to leave the feed on screen and return the remote to the program.

In **Herald with remote shortcut**, the shortcut starts **off**. To enable it, open **Display → More options → Remote shortcut** in Herald, review the AccessibilityService API disclosure, and enable **Herald remote shortcut** in Android Accessibility. The default is **Hold Back**, which works on Android 8 and newer. Hold Back for the TV’s normal long-press interval to return to the last parked monitor at the same camera. While the shortcut is listening, a short Back runs Android’s standard Back action when you release the button.

Other choices are **Off**, **Hold OK** on Android 13 and newer, and **Mute**. With Mute selected, one press focuses the monitor and the next controls sound. A remote that sends Mute straight to a TV or soundbar bypasses Herald. Android reserves Home. The [Home Assistant Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv) works with either APK.

If the shortcut stops working, Android may have turned it off, for example after an update or a crash. Home Assistant shows a repair when that happens, and you can turn it on again under Android's Accessibility settings.

### Open the clock and status chips on demand

In **Display**, enable the clock and choose **On demand** for Clock visibility or Show status chips. **Try HUD** opens the view. Press Back to return to your program.

To open the HUD from the remote-shortcut edition, choose **More options → Shortcut opens → HUD** and enable **Remote shortcut**. The same gesture can open a camera sent with **With HUD**. Back minimizes fullscreen first, then hides the monitor. **Dismiss monitor** removes it until a sender supplies it again. Home Assistant can open the HUD on either edition. [Dashboard example](../examples/home-assistant.md#open-the-tv-status-overlay)

### Install with ADB

On a computer with Android platform-tools, connect with wireless debugging or USB. Replace the serial and filename with yours.

```sh
adb devices
adb -s SERIAL install -r herald-VERSION.apk
```

Open Herald and follow [Set up with the remote](#set-up-with-the-remote). For wireless pairing, checksum verification or installation without a remote, see [Advanced ADB installation](ADB.md).

### Ports and removal

The native API uses HTTPS on port 7979 by default. If another app already uses the port, Setup says so and offers **Use port** with the next free port. PiPup uses 7979 by default. After the port changes, Home Assistant finds the TV again and offers to update its address. The optional TvOverlay listener uses a separate port, normally 5001. To stop incoming notifications, select **Setup → Stop receiving**. Uninstalling Herald removes its settings and pairings.

**Keep receiving.** If Android stops Herald, opening Herald starts it again, and a background check restarts it the next time Android runs it: at most every 15 minutes, sometimes much later. On Android 12 and later that check needs **Battery (optional) → Exempt** in Setup's More options. A force stop keeps Herald off until you open it. **Status → Last stop** shows why it last stopped. With TV app updates over ADB on, Home Assistant can also restart Herald when it stops answering ([Home Assistant integration](HOME_ASSISTANT.md#what-the-integration-provides)).
