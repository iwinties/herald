# Google Home, Apple Home, and local cameras

You do not need Home Assistant to put doorbell alerts, package notifications, or live cameras on your TV. With Herald TV 0.9+ and Herald Companion (iOS or Android), you can route Google Home and Apple Home notifications directly to Herald TV Categories and play local WebRTC (WHEP), RTSP/RTSPS, MJPEG, and snapshot cameras over your home network.

Web edition: [herald.tbrkr.co/smart-home](https://herald.tbrkr.co/smart-home) · [Get Companion for iPhone, iPad and Android](https://herald.tbrkr.co/companion?ref=github)

## What works today

| Ecosystem | Doorbell & alert popups on TV | Live cameras on TV | Notes |
|---|---|---|---|
| **Google Home** | Works today | Via local bridge | Mirror Google Home app alerts with Android Companion rules (channel + keyword filters -> TV Categories). Direct Nest camera APIs are restricted; bridge Nest SDM via Home Assistant / `go2rtc` into Herald's WHEP player. |
| **Apple Home** | Works today | Via Scrypted / `go2rtc` | Forward Home app notifications with iOS Shortcuts (*Forward a Phone Notification* or *Show a Camera*). HomeKit Secure Video never exposes raw stream URLs to third-party apps; use Scrypted, Homebridge, or `go2rtc` for local RTSP/WHEP feeds. |
| **Scrypted / `go2rtc` / MediaMTX / NVRs** | Works today | Native on TV | Herald TV natively plays **WebRTC (WHEP)**, **RTSP / RTSPS** (with TLS pinning), **MJPEG**, and **HTTP snapshots**. Save profiles on the TV or manage them from a **Manager** phone. |
| **Home Assistant / MQTT / ntfy** | Full control | Native + replies | Adds TV Quick Controls, remote-key triggers, multi-camera walls, Follow motion, and two-way doorbell replies. |

## Google Home alerts on your TV (Android Companion)

Herald Companion for Android mirrors chosen Google Home notifications onto your TV over local Wi-Fi with no cloud account or relay. Filtering runs strictly on your phone, and sign-in codes or passwords are always skipped automatically.

1. Pair your Android phone with Herald TV 0.9+ (any role works for alerts; choose **Manager** if you also want to edit TV settings, categories, Looks, and camera URLs from your phone).
2. Open **TVs -> Phone alert forwarding**, review consent, grant Android **Notification Access**, and enable forwarding.
3. Tap **Add** and choose **Google Home** (`com.google.android.apps.chromecast.app`).
4. Pick your **Target TV** and **Privacy mode**:
   - **Preset only** for shared family screens (shows your fixed title and message).
   - **Title only** or **Title & message** when you want the camera or room name on screen. **Title & message** shows the whole message with Herald Complete, or the title and the first 10 characters without it.
5. Narrow alerts using **Android notification channels** (observed automatically once notifications arrive) or **Include keywords** such as `doorbell, person, package`.
6. Choose a **TV Category** (such as `doorbell`, `camera`, or `alarm`) and an optional **TV Look** so doorbell rings look and sound distinct from deliveries or motion alerts.
7. With Herald Complete and **Title & message**, turn on **Include the alert's picture** to show the snapshot that comes with a camera alert.

## Apple Home alerts on your TV (iOS Companion + Shortcuts)

iOS does not allow third-party apps to read your notification center globally in the background. Herald Companion for iOS integrates with Apple's **Shortcuts Notification automations** (iOS 27+), so Herald only sees the alert text your shortcut explicitly passes to it.

### Mirror Apple Home notifications to a TV Category

1. In Herald Companion (iOS), open **TVs -> Widgets & Shortcuts -> Phone alert forwarding**.
2. Tap **Start from a template -> Doorbell** (or **Home camera**), then choose your target TV, privacy mode, TV Category (for example `doorbell`), optional Look, and keyword filters.
3. Open **Apple Shortcuts -> Automation -> + -> Notification**, select the **Home** app, and enable **Run Immediately**.
4. Add Herald's **Forward a Phone Notification** action, select your Herald rule, and pass the *Notification* variable into *Notification Text*.

A **Title & message** rule shows the whole notification with Herald Complete, or the title and the first 10 characters without it.

### Pop up a saved camera when your doorbell rings

1. Save your porch camera on the TV (via TV settings or **Manager** mode in Herald Companion) using its local RTSP or `go2rtc` WHEP address.
2. Pair your iPhone with **Household** or **Manager** access so it can open saved cameras by name.
3. In your Shortcuts Notification automation for the **Home** app (matching your doorbell notification), add Herald's **Show a Camera** action and select that camera.

### Apple Home Hub ("Convert to Shortcut") TLS note

Home automations that run directly on an Apple TV or HomePod Home Hub enforce Apple's App Transport Security inside *Get Contents of URL* and reject self-signed LAN HTTPS certificates (such as Herald's pinned certificate). To trigger Herald from a Home Hub without an iPhone, route through:

- Home Assistant or Homebridge,
- a local `ntfy` server ([docs/NTFY.md](NTFY.md)), or
- Herald's LAN HTTP TvOverlay compatibility listener ([docs/COMPAT.md](COMPAT.md)).

## Local cameras: WebRTC (WHEP), RTSP, Scrypted, and `go2rtc`

Herald TV's built-in camera card player already supports **WebRTC over WHEP** (`whep`), **RTSP / RTSPS** (`url`), **MJPEG** (`mjpeg`), and **HTTP snapshots** (`snapshot`). If you already run **Scrypted** for HomeKit Secure Video, or **`go2rtc`** / **MediaMTX** / **Frigate** on your home network, you can point Herald TV straight at those local streams.

| Camera bridge / source | Stream type | Synthetic LAN example |
|---|---|---|
| `go2rtc` (low-latency WebRTC) | `whep` | `http://192.0.2.10:1984/api/webrtc?src=front_door` |
| MediaMTX (WebRTC / Matter 1.5 bridge) | `whep` | `http://192.0.2.10:8889/front_door/whep` |
| Scrypted / Frigate / NVR / IP camera | `url` | `rtsp://viewer:password@192.0.2.10:8554/front_door` |
| MJPEG endpoint | `mjpeg` | `http://192.0.2.10:8080/video/front_door.mjpeg` |
| Snapshot image | `snapshot` | `http://192.0.2.10:8080/snap/front_door.jpg` |

To avoid typing camera URLs with a TV remote, pair the owner's phone as **Manager** and open **TVs -> Manage TV settings -> Shared cameras**. Use a read-only camera credential whenever possible. Family phones paired as **Household** see only the camera name and never receive the source URL or password. With TV Pro on `0.11.0` (Samsung `0.4.0`, LG `0.2.0`), you can also combine saved cameras into [saved TV camera tours](CAMERAS.md#saved-camera-tours) and switch [Viewing modes](COMPANION.md#switch-modes-panels-and-camera-tours) directly from the Manager phone without Home Assistant.

## Platform restrictions to know upfront

- **Apple HomeKit Secure Video:** iOS `HomeKit` (`HMCameraProfile` / `HMCameraStreamControl`) keeps video inside Apple's encrypted HAP/SRTP pipeline and never exposes raw RTSP, HLS, or WebRTC URLs to third-party apps. Herald Companion cannot extract and re-stream a HomeKit-only camera to Android TV. Use a local bridge (Scrypted, Homebridge, `go2rtc`, or Home Assistant) for cameras that support local streaming, or mirror Home notifications onto TV Categories.
- **Google Home & Nest cameras:** Google's Home APIs restrict camera stream types (`GoogleCameraDevice` / `WebRtcLiveView`) to approved commercial hardware partners, and legacy Nest RTSP sunsets in January 2027. Nest owners can mirror Google Home doorbell/person/package notifications today via Android Companion, or bridge Nest SDM WebRTC streams through Home Assistant / `go2rtc` into Herald TV's WHEP player.
- **Matter 1.5 cameras:** Local WebRTC bridges that expose standard WHEP endpoints work directly with Herald TV's `whep` camera profile type.
