# Announcements and voices

## Send your first spoken message

1. [Add your TV](HOME_ASSISTANT.md#add-a-tv) to Home Assistant.
2. Open **Developer tools → Actions**, switch to YAML mode and paste this. Replace the entity with your TV’s notification entity.

   ```yaml
   action: herald.announce
   data:
     entity_id: notify.living_room_tv
     message: Dinner is ready
   ```

3. Select **Perform action**. The TV says the message with its own voice, or with the [voice you chose for Herald](#set-heralds-default-voice).

**You hear nothing?** Turn up the TV and check that Do Not Disturb is off. Cinema, Gaming and Night let only urgent messages through, and Guest none. Some Samsung TVs have no voice of their own. Use [Piper](#set-up-local-speech-with-piper) or another Home Assistant voice there.

**Speak a card.** Add `announce: true` to `herald.show_card`, or turn on announcements for its category on the TV. **Speak in other rooms.** [Set up Cast speakers](HOME_ASSISTANT.md#configure-cast-speakers) and list them under `speakers`.

<a id="use-the-box-voice"></a>

## Use the TV’s own voice

Android TV and Fire TV speak with the text-to-speech engine installed on them, without a voice in Home Assistant. Open **Sound & voice → More options** to test it:

- **Voice test (TV)** plays over HDMI.
- **Voice test (box speaker)** plays on the speaker of a streaming box that has one.

Announcements play on the TV when it’s available and otherwise on the box speaker. Night hours can limit that speaker. An output that isn’t there returns `output not available`. Choosing an output needs Android 9 or later. Android 8 uses the system default.

Samsung and LG TVs speak where the TV allows it. Chimes and audio clips also play on Samsung TVs without a voice. [Samsung Tizen](SETUP.md#samsung-tizen) · [LG webOS](SETUP.md#lg-webos)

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
| Neither engine specified | TVs use their own voice. Targeted Cast speakers use Home Assistant's default TTS provider. |

The default voice applies to `herald.announce` with a message, `herald.show_card` with `announce: true`, and `herald.show_card` without `announce` when that category speaks on the TV. Media, inline audio and `play_sound` use the supplied audio. Try a specific voice on one TV with this action.

```yaml
action: herald.announce
data:
  device_id: ["<tv-device-id>"]
  message: Your update is ready.
  tts: tts.piper
```

For other Home Assistant engines, select the `tts.*` entity and use its supported languages, voices and options. Cloud engines send speech input to the provider.

## Caching and fallback

Repeated phrases can reuse saved audio on the TV. If Home Assistant cannot generate speech, a TV can use a cached clip or its Android voice. Cast speakers need generated audio and a reachable internal Home Assistant URL. [Audio action options](HA_ACTIONS.md)
