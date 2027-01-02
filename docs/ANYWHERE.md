# Herald Anywhere

Send a text message to your TV from your phone when you are away from home, without a VPN or a Herald account. Replies from the TV remote arrive as notifications on your phone, even with the app closed.

Nothing leaves your home network unless you turn Herald Anywhere on, and then messages and replies travel sealed so our server cannot read them. At home, your phone still connects straight to your TV.

Want to send from away without using our server? The [private VPN route](COMPANION.md#send-from-away-and-check-replies) stays Free and keeps everything on your own network.

## Which TVs work

Herald Anywhere needs Herald Companion 1.2.0 or later on your phone and one of these on the TV:

- **Android TV, Google TV and Fire TV** (Fire OS 7 or 8): Herald 0.15.1 or later
- **Samsung Tizen (Preview):** 0.6.4 or later
- **LG webOS (Preview):** 0.5.2 or later

A streaming stick can stay awake while the TV screen itself is turned off, and Herald cannot tell whether the TV panel is dark. A card sent from away never turns the TV on and always closes on its own (after at most 120 seconds).

## What you need

Herald Anywhere is optional and off by default. It is **included with the monthly and yearly plan while the plan is active**.

One active monthly or yearly plan covers up to **5 TVs**, with up to **8 paired phones per TV**, so everyone paired to that TV at home is covered.

Turn it on once at home, with your existing pairing (no new pairing needed):

1. **Cover the TV:** any paired phone with an active monthly or yearly plan hands over a signed pass to the TV.
2. **Allow it on the TV:** a **Manager** phone turns Herald Anywhere on for that TV.
3. **Join on each phone:** each paired phone turns Herald Anywhere on for itself.

Already own Herald Complete without a subscription (Lifetime, or included with an earlier TV purchase)?

> Herald Anywhere comes with the monthly and yearly plan. Your purchase keeps everything it has. A way to add Herald Anywhere to it is planned.

If you own Lifetime and also hold an active monthly or yearly subscription, Herald Anywhere works through that subscription.

### Renewals and ending

- **Renewal:** automatic while your subscription stays active, without opening the phone app.
- **Cancelled (or cancelled trial):** works until the end of the paid period and ends within about an hour after it. Only if the store or our shop cannot be reached then, it runs until the current pass ends (up to 7 days more).
- **Billing problem:** keeps working for up to 7 days while the store retries the charge.
- **Refund:** ends at the next check (at most 35 days).
- **When it ends:** the TV closes its connection and waiting messages expire. Sending at home works as before.

## What notifications and statuses show

When someone replies with the TV remote, your phone shows the TV’s name and the chosen reply (or the card’s final status, such as timed out, expired, refused or taken back). A notification never includes the text of your message.

If a notification cannot be opened, or comes as a server notice, the phone shows a plain fixed line such as “There is news about a message to your TV. Open Herald.” or “Your TV did not confirm a message. Open Herald.” It never claims someone answered unless the TV confirmed it.

On Android phones without Google Play services, push notifications are not available. Answers appear when you open Herald.

- **Waiting:** the TV has your message, and it is not on the screen yet (for example, the screen is off or a viewing mode is holding cards back).
- **Shown:** the TV put the card on the screen. It does not mean someone saw it.
- **Expired:** the waiting time ran out before the TV put the card on the screen.
- **Not confirmed:** the TV did not confirm the message before its waiting time ran out or the connection dropped. That does not guarantee the card was never shown, so check before sending again.

You can take back a waiting or shown card from away. Only the TV’s sealed answer confirms that it worked.

## Limits

| What | Limit |
|---|---|
| Message | Text cards only (title, message, replies, look and category). Up to 2 KB before sealing (4 KB sealed). Photos, cameras, voice notes, announcements and TV controls stay at home or over your private VPN. |
| Waiting on the server | Up to 20 messages per TV, 10 per phone |
| Waiting time | 4 hours by default, up to 24 hours (choose 15 minutes, 1 hour, 4 hours or 24 hours) |
| Waiting on the TV for its screen | Up to 20 cards across all phones |
| Answers kept for a phone | The newest answer per message, until 1 day after the message ends or last changes |
| Sending rate | Up to 30 an hour and 200 a day per phone, 500 a day per TV |
| TVs and phones | Up to 5 TVs per plan, 8 phones per TV |

## What the server sees and keeps

When you turn Herald Anywhere on at home, your phone and TV create a shared encryption key over their existing pinned connection. That key stays on that phone and that TV. It is never sent to our server and never backed up.

- **Kept on the server:** a random ID for the TV and each joined phone, and each phone’s push target. Sealed waiting messages stay for at most 24 hours, and one row per message or cancel holds the newest sealed answer until 1 day after the message ends or last changes. The server also keeps a one-way hash of the plan, its paid date, a sealed renewal ticket only Herald’s shop server can open, and daily aggregate counts.
- **Passes through:** network addresses while connected, times and padded sizes (in 256-byte steps).
- **Never on the server:** your message text, button labels, replies, card states, TV or phone names, pairing roles or encryption keys.
- **Who processes it:** Cloudflare runs the server; Apple or Google delivers notifications and confirms whether a subscription is still active.

See the [Herald Anywhere section of the privacy policy](PRIVACY.md#herald-anywhere) for the full details.

## How to turn it off

- **Leave on one phone:** turn off Herald Anywhere for that TV in the phone app (works at home or away). Turning it off for your last TV also removes the phone’s push registration.
- **Turn off for everyone on a TV:** open Herald’s settings on the TV and turn Herald Anywhere off with the remote, or turn it off from a Manager phone at home. The TV remote can always turn Herald Anywhere off, never on.
- **Remove a phone:** removing a paired phone on the TV deletes its key and drops its waiting cards.

Turning Herald Anywhere off deletes the keys on the TV and deletes the TV’s box from the service as soon as the TV can reach it. If a TV never comes back online, its box is deleted from the service 30 days after the plan ended or after 90 days without the TV. Deleted records leave Cloudflare’s recovery copies within 30 days more.
