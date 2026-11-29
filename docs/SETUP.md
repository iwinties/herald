# Install and pair Herald

Herald runs on Android TV and Google TV with Android 8 or later.

### Sideload the TV app

1. Download the APK under **Assets** on the [official release page](https://github.com/iwinties/herald/releases/latest). Use a TV browser, or copy the APK from a computer to a USB drive and open it with a file manager on the TV.
2. Open the APK. If prompted, allow the browser or file manager under **Install unknown apps** or **Unknown sources**, then open the APK again.
3. Select **Install** or **Update**, then **Open**. You can turn the installer permission off afterward.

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

## Focus a camera monitor with the remote

Press **Back** to minimize a fullscreen monitor. From an independent corner monitor, press **Back** to leave the feed on screen and return the remote to the program.

The physical shortcut starts **off on every TV**. To enable it, open **Display → More options → Remote shortcut** in Herald and enable **Herald monitor shortcut** in Android Accessibility. On a supported TV, the default is **Hold Back**. Hold Back for the TV’s normal long-press interval to return to the last parked monitor at the same camera. While the shortcut is listening, a short Back runs Android’s standard Back action when you release the button.

Other choices are **Off**, **Hold OK** on supported TVs, and **Mute**. With Mute selected, one press focuses the monitor and the next controls sound. A remote that sends Mute straight to a TV or soundbar bypasses Herald. Android reserves Home. The [Home Assistant Focus button](../examples/home-assistant.md#browse-cameras-on-the-tv) works with the physical shortcut off.

### Open the clock and status chips on demand

In **Display**, enable the clock and choose **On demand** for Clock visibility or Show status chips. **Try HUD** opens the view. Press Back to return to your program.

To open it with the remote, choose **More options → Shortcut opens → HUD** and enable **Remote shortcut**. The same gesture can open a camera sent with **With HUD**. Back minimizes fullscreen first, then hides the monitor. **Dismiss monitor** removes it until a sender supplies it again. A TV without a supported shortcut can open the HUD from Home Assistant. [Dashboard example](../examples/home-assistant.md#open-the-tv-status-overlay)

### Install with ADB

On a computer with Android platform-tools, connect with wireless debugging or USB. Replace the serial and filename with yours.

```sh
adb devices
adb -s SERIAL install -r herald-VERSION.apk
```

Open Herald and follow [Set up with the remote](#set-up-with-the-remote). For wireless pairing, checksum verification or installation without a remote, see [Advanced ADB installation](ADB.md).

### Ports and removal

The native API uses HTTPS on port 7979 by default. The optional TvOverlay listener uses a separate port, normally 5001. To stop incoming notifications, select **Setup → Stop receiving**. Uninstalling Herald removes its settings and pairings.
