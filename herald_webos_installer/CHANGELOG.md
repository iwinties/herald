# Changelog

## 0.1.11

- Refuse `.ipk` packages whose control file defines the same field more than once.
- Share archive inspection, token redaction and install/remove output classification across the installer and Homebrew catalog tools.

## 0.1.10

- Renew Developer Mode soon after the installer starts, not only once a day.
- Start with the default options if the saved options are damaged, and ignore spaces around the ingress address.

## 0.1.9

- Wait with an automatic update while Herald shows a card, camera, HUD or pairing code or plays a sound. Look again every 10 minutes and install after 24 hours at the latest. Needs Herald 0.3.0 or later on the TV. Older versions update right away, as before.

## 0.1.8

- If the background start fails on a Developer Mode TV, open Herald quietly to start the receiver. Needs Herald 0.2.5 or later on the TV.
- Give every TV start a fresh set of startup checks: five over about eight minutes, then a 30-minute pause.
- Check that the TV is reachable before counting a try, so a TV that is off doesn’t use them up.

## 0.1.7

- Check enrolled Developer Mode receivers every minute while the installer runs. Verify the TV and installed version before trying to start the background service.
- Keep automatic updates and recovery paused for opted-out TVs and custom packages even if the TV fails to launch.
- Retry after a slow boot and reconcile verified manual upgrades. Only the expected receiver resets the recovery limit.

## 0.1.6

- Handle LG TVs that reset Homebrew Channel permissions at startup. Leave Homebrew files unchanged.
- Refresh a recognized Herald boot script on the next eligible automatic check, even when the TV package is current. The new script takes effect after a full power cycle.
- Create a dedicated SSH key in the installer and test access before installing. Only the public key needs to be copied to the TV.
- Keep custom receiver ports and managed startup settings across updates. Report Homebrew startup, low storage and SSH problems more clearly.

After upgrading the installer, check that it is running. To refresh a rooted TV manually, choose **Run Elevate & init.d Now**. After a full power cycle, wait a minute and use **Check TV** before opening Herald. A Luna ping can start the receiver and hide a boot failure.
