# Show ntfy messages on your TV

Subscribe to up to 4 topics on one ntfy server. Turn on receiving in **Setup**, then open **Integrations → ntfy** on the TV. Samsung and LG have no **Integrations** menu. There, use a [Manager phone](COMPANION.md) or [`PUT /v1/settings`](API.md#put-v1settings).

1. Enter the base URL in **Server** (default `https://ntfy.sh`). You can include a path prefix. Leave off the trailing slash.
2. For protected topics, enter a bearer token in **Token**. The TV shows whether you’ve set one. Choose **Clear token** to remove it.
3. Choose **Add topic** and enter the exact topic name. Add a label for messages without a title. Pick a category and an optional Look. Turn on **Speak priority 5** for each topic you want to hear.
4. Turn on **Enabled**. Check **Status** for the combined connection state.

To test, open the same topic in the ntfy app on your phone. Publish “Dinner is ready” and look for the card on your TV. On public ntfy.sh, keep the topic name private or use a reserved topic with access control.

Set **More options → Catch-up (seconds)** to choose how far back Herald checks after reconnecting. Use **Remove topic** to unsubscribe or turn off **Enabled** to stop all streams.

## Set up through the API

Send a partial update to the paired, pinned HTTPS endpoint with `PUT /v1/settings`. Replace the example server and topic below. Supplying `topics` replaces the whole list. Omit it to keep existing topics.

```json
{
  "ntfy": {
    "enabled": true,
    "server": "https://notify.example",
    "catch_up": 120,
    "topics": [
      {"topic": "deliveries", "label": "Delivery", "category": "general", "look": null, "speak": false}
    ]
  }
}
```

Give each topic a unique, case-sensitive name of 1–64 ASCII letters, digits, underscores or hyphens. Labels allow 40 UTF-16 code units. The category defaults to `general`. A null `look` uses the category Look. An explicit Look must exist in the resulting settings. Deleting a custom Look clears it from any topics that used it.

With HTTPS, the server must present a certificate the TV trusts. Plain HTTP is available only for a numeric address in 10/8, 172.16/12, 192.168/16 or IPv6 fc00::/7. Server URLs exclude user information, query strings and fragments. A redirect ends the connection.

Set `ntfy.token` to 1–256 characters without whitespace. An empty string keeps the token. JSON null clears it. GET returns only `token_set`. PUT ignores that field. Changing the canonical server clears the old token unless the same patch supplies a new nonempty one. Scheme and host ignore case. The path prefix is part of the binding.

## Message mapping

| ntfy field | Herald card |
|---|---|
| `event`, `topic`, `id`, `time` | Accept a message for the exact subscribed topic with an alphanumeric ID of 1–64 characters and an integer timestamp. |
| `title` | Message title, then topic label, then “Notification”. |
| `message` | Plain text, including literal Markdown. |
| `priority` | 1–2 low, 3 or absent normal, 4–5 high. Priority 5 uses the reminder category when the topic category is general. |
| `tags` | First recognized tag in publisher order supplies the icon, otherwise no icon. |
| Category and look | Use the topic selection. Duration follows the effective category duration up to 30 seconds. A sticky category shows for 30 seconds. |
| Speech | Silent unless the topic opts in and priority is 5. Show the card immediately and request nonurgent speech without a chime. |

| Tag | Icon | Tag | Icon |
|---|---|---|---|
| warning | ⚠️ | rotating_light | 🚨 |
| white_check_mark | ✅ | heavy_check_mark | ✔️ |
| x | ❌ | bell | 🔔 |
| door | 🚪 | house | 🏠 |
| package | 📦 | camera | 📷 |
| tv | 📺 | fire | 🔥 |
| droplet | 💧 | zap | ⚡ |
| information_source | ℹ️ | tada | 🎉 |
| +1 | 👍 | -1 | 👎 |
| loudspeaker | 📢 | calendar | 📅 |

## Catch-up and privacy

Catch-up accepts 0–600 seconds and defaults to 120. Choose 0 for live events only, with no age filter. Otherwise, Herald resumes from the last handled message ID if it falls within the window. If it’s older, Herald requests the full window.

Herald skips expired messages, duplicates among the last 256 handled IDs and messages older than the window. These skips advance the cursor. Keepalives and other topics leave it alone. Each server and topic has its own cursor history.

Anyone who knows an unreserved ntfy.sh topic name can read or publish messages. Treat the name as a secret. For private alerts, reserve a topic with token access or host your own server. Plain HTTP sends tokens unencrypted. Herald’s ntfy logs use subscription numbers and omit topic names, message text and tokens.

## Connection status

| Status | What to check |
|---|---|
| `off` | Enable ntfy and add at least one topic. |
| `connecting` | A stream is opening. Check connectivity and the server address if this persists. |
| `connected` | All configured streams are connected. If no card appears, check the exact topic and the message age. |
| `error` | Check connectivity, certificate trust, the path prefix and server availability. Enter a redirect’s final server URL directly. Transient failures retry with backoff. |
| `unauthorized` | A server returned 401 or 403. Correct the token or topic permissions and change the settings to reconnect. |

With multiple topics, authorization errors take precedence over other errors, then connecting, then connected. The same combined state is available in `GET /v1/status` under `ntfy`.
