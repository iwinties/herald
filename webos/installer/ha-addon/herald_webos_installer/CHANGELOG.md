# Changelog

## 0.1.6

- Handle LG TVs that reset Homebrew Channel permissions at startup. Leave Homebrew files unchanged.
- Refresh a recognized Herald boot script on the next eligible automatic check, even when the TV package is current. The new script takes effect after a full power cycle.
- Create a dedicated SSH key in the installer and test access before installing. Only the public key needs to be copied to the TV.
- Keep custom receiver ports and managed startup settings across updates. Report Homebrew startup, low storage and SSH problems more clearly.

After upgrading the installer, check that it is running. To refresh a rooted TV manually, choose **Run Elevate & init.d Now**. After a full power cycle, wait a minute and use **Check TV** before opening Herald. A Luna ping can start the receiver and hide a boot failure.
