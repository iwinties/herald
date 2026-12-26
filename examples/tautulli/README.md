# Tautulli (Plex) alerts on TV with Herald

`herald_notify.py` sends Plex notifications with poster art from [Tautulli](https://tautulli.com/) to a Herald TV receiver using only Python's standard library (Python 3.9+, no `pip install` needed).

> This guide follows Tautulli's custom script notification documentation. `herald_notify.py` is tested against Herald's API in automated checks, not on a live Plex or Tautulli server.

## 1. Pair your TV (recommended)

Follow [Herald HTTPS API](../../docs/API.md) to pair a script client on your TV and record three values:

- `HERALD_HOST`: the TV's local IP address (for example `192.0.2.10`)
- `HERALD_TOKEN`: the paired Bearer token
- `HERALD_CERT_SHA256`: the 64-character lowercase hex `cert_sha256` from `GET /v1/info`

`herald_notify.py` verifies `HERALD_CERT_SHA256` on the TLS handshake before sending the token or card payload.

Prefer to keep credentials out of Tautulli's UI logs by setting `HERALD_HOST`, `HERALD_TOKEN` and `HERALD_CERT_SHA256` as environment variables on the Tautulli container or service.

## 2. Add the script in Tautulli

1. Copy `herald_notify.py` into your Tautulli scripts folder (for example `/scripts/herald_notify.py`) and mark it executable (`chmod +x herald_notify.py`).
2. Open **Settings → Notification Agents → Add a new notification agent → Script**.
3. Set **Script Folder** to that folder and choose `herald_notify.py` as the **Script File**.
4. Under **Triggers**, enable the Plex events you want (such as **Recently Added**, **Playback Start**, **Buffer Warning**, or **Plex Server Down / Up**).
5. Under **Arguments**, paste the matching arguments for each trigger:

### Recently Added (with poster art)

```text
--id tautulli_added --title "Added to Plex" --message "{title} ({year})" --poster "{poster_url}" --thumb "{poster_thumb}" --duration 12
```

### Playback Start

```text
--id tautulli_play --title "{user} started watching" --message "{title} on {player}" --poster "{poster_url}" --thumb "{poster_thumb}" --duration 8
```

### Buffer Warning

```text
--id tautulli_buffer --title "Plex buffering" --message "{user} on {player}: {title}" --priority high --icon warning --duration 12
```

### Plex Server Down / Up

```text
--id tautulli_server --title "Plex server" --message "{server_name}: {action}" --priority high --icon bell --duration 15
```

## How posters work

- If Tautulli populates `{poster_url}` (an `http://` or `https://` URL), Herald fetches it directly via `image.url`.
- If `{poster_url}` is blank (common when third-party image hosting is off), passing `--thumb "{poster_thumb}"` lets the script fetch a 300 px poster locally through Tautulli's `pms_image_proxy` using the `TAUTULLI_URL` and `TAUTULLI_APIKEY` environment variables Tautulli provides automatically. The script sends only the image bytes to the TV (`image.data`), never your Tautulli API key.
- If a poster cannot be fetched, the script logs a warning and still shows the text card.

## Optional: TvOverlay listener (no pairing)

If you already enabled **Integrations → TvOverlay** on the TV and added your Tautulli host's IP to its allowed senders, pass `--compat` (uses plain HTTP `POST /notify` on port `5001` without a token or certificate pin):

```text
--compat --host 192.0.2.10 --title "Added to Plex" --message "{title} ({year})" --poster "{poster_url}" --thumb "{poster_thumb}"
```

## Test locally before enabling triggers

Preview the JSON payload without contacting a TV:

```bash
python3 herald_notify.py --dry-run \
  --title "Added to Plex" \
  --message "Sample Episode (2026)" \
  --poster "https://example.invalid/poster.jpg"
```
