# Choosing a voice

## Use the box voice

Use Android’s installed text-to-speech engine without setting up a voice in Home Assistant. On Android TV or Fire TV, open **Sound & voice → More options**. (Samsung Tizen and LG webOS also support on-TV speech where the TV allows it; chimes and audio clips play even on Samsung TVs whose built-in speech stays silent. See [Samsung Tizen](SETUP.md#samsung-tizen) and [LG webOS](SETUP.md#lg-webos).)

- **Voice test (TV)** checks HDMI.
- **Voice test (box speaker)** checks the built-in speaker.

A missing output returns `output not available`. Regular announcements use `auto` by default. They play on the TV when available, then fall back to the box speaker. Night hours can limit that speaker. Choosing an output requires Android 9 or later. Android 8 uses the system default.

To speak a card, send `announce: true` with a title or message. You can also turn on announcements for a category. To share a voice across TVs and Cast speakers, choose a text-to-speech (TTS) entity in Home Assistant.

## Set up local speech with Piper

**Home Assistant OS.** Install and start the Piper app (add-on) in **Settings → Apps**. Choose a voice for your language in the app configuration. In **Settings → Devices & services**, configure the discovered Piper service with **Wyoming Protocol**. Note the new TTS entity. [Local voice setup](https://www.home-assistant.io/voice_control/voice_remote_local_assistant/)

**Docker.** Run the Piper Wyoming server on a host Home Assistant can reach. This example selects a US English voice and saves downloads in a Docker volume.

```sh
docker run -d --name wyoming-piper --restart unless-stopped \
  -p 10200:10200 -v piper-data:/data \
  rhasspy/wyoming-piper --voice en_US-lessac-medium
```

Open **Settings → Devices & services → Add integration → Wyoming Protocol**. Enter the Docker host’s LAN address and port `10200`. Try a short phrase with the new entity, such as `tts.piper`, before saving it as the default. Change voices in the Piper app or with the container’s `--voice` option.

[Piper container and voices](https://github.com/OHF-Voice/wyoming-piper#docker-image) · [Wyoming integration](https://www.home-assistant.io/integrations/wyoming/)

## Set Herald's default voice

In **Devices & services**, add **Herald → Herald settings (speakers, voice and Pro)** once. Choose **Configure → Default voice** on that shared entry. Select the TTS entity, then add a language and engine options if needed. Save with the entity blank to clear all three voice fields. Speaker settings have their own menu.

| Call | How Herald selects speech |
|---|---|
| Explicit `tts` | Use that entity with the call's own language and options. |
| No `tts`, saved default voice | Use the saved entity. The call can replace the saved language and override individual option keys. |
| Neither engine specified | Boxes speak locally. Targeted Cast speakers use Home Assistant's default TTS provider. |

The default voice applies to `herald.announce` with a message and `herald.show_card` with explicit `announce: true`. Media, inline audio and `play_sound` use the supplied audio. Try a specific voice on one TV with this action.

```yaml
action: herald.announce
data:
  device_id: ["<box-device-id>"]
  message: Your update is ready.
  tts: tts.piper
```

For other Home Assistant engines, select the `tts.*` entity and use its supported languages, voices and options. Cloud engines send speech input to the provider.

## Caching and fallback

Repeated phrases can reuse saved audio on the TV. If Home Assistant cannot generate speech, a TV can use a cached clip or its Android voice. Cast speakers need generated audio and a reachable internal Home Assistant URL. [Audio action options](HA_ACTIONS.md)
