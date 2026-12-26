# Install Herald on your LG TV

Start **Herald webOS Installer** in Home Assistant and choose **Open Web UI**. Keep your TV and Home Assistant on the same network.

## Prerequisites

You need **webOS TV 22 or later**. The installer checks the TV’s runtime before uploading Herald.

1. On a computer or phone, sign in once on [LG’s developer site](https://webostv.developer.lge.com/login) with your LG account. It’s the same account that installs apps on the TV. If you don’t have one, choose **Sign up** and use an email address and password.
2. On the TV, install **Developer Mode** from the LG Content Store and sign in with the same email address and password.
3. Enable **Dev Mode Status**. After the TV restarts, reopen the app and turn on **Key Server**.
4. Note the six-character passphrase.

Already have a rooted TV? Skip Developer Mode. Open **Homebrew Channel**, turn on **SSH Server** (port `22`) and [set up SSH access](#rooted-tv-access).

## Usage

1. Select **Scan LAN for LG TVs**. If your TV is missing, enter its IP address and select **Check TV**.
2. Enter the passphrase from the TV or select the saved Homebrew connection. After pairing, you can turn off **Key Server**.
3. Choose **Install / Update Latest Release** or upload a local `.ipk`. Use **Overlay** to receive alerts. Check that **Installed** says yes and the receiver responds.
4. In Home Assistant, open **Settings → Devices & services** and add the discovered Herald TV. You can also enter its IP address and port `7979`. Compare the fingerprints before entering the six-digit code.

For a phone, choose **TVs → Add TV** in Herald Companion. The TV shows a separate phone code when you start pairing.

Leave the installer running with **Start on boot** enabled. Check **Automatic DevMode renewal** is active. You can also choose **Renew Timer Now**. If the 999-hour session expires, LG can remove Herald and its data.

### Rooted TV access

Choose **Create TV key & enroll** to keep the private key inside the add-on. With existing administrative access, append the displayed public line to `/home/root/.ssh/authorized_keys` on the TV. Use a trusted connection and **Test Root SSH** to confirm access. To import an existing key, use Home Assistant over HTTPS and select a dedicated unencrypted OpenSSH or PEM private key (up to 32 KiB) whose public key is already authorized on the TV. The add-on saves a private copy under `/data`. Protect your backups. Leaving the key blank keeps existing access. Saving a profile alone does not check SSH access. Save any custom Herald HTTPS port with the profile. Password prompts are unsupported. After updating an older boot hook, select **Run Elevate & init.d Now** to replace it and check the receiver after reboot.

## If installation or pairing fails

The overlay requires webOS TV 22 or later and Node.js 12.21 or newer. The installer verifies the actual receiver version over HTTPS after installation. A pending result means the package was installed but startup still needs confirmation. If the boot hook found an existing listener, restart the TV and use **Check TV**. Verify Homebrew Channel settings before resuming paused updates. For Ingress access problems, check that Supervisor is proxying the app from its expected address. Keep direct access restricted.

### Checking a rooted TV after a cold boot

Some LG TVs reset Homebrew Channel file permissions at startup. Leave those files unchanged. The installer can use a temporary copy verified against a known Homebrew Channel release or ask the TV's Luna service manager to start Herald. If automatic updates are enabled, the next eligible check stages a recognized older Herald boot script for replacement even when the TV app is current. For a manual update, select the saved rooted TV and use **Run Elevate & init.d Now**.

Open Homebrew Channel once to initialize startup and check any failsafe warning there. The wizard preserves existing managed settings on updates. On a new rooted TV select both elevation and boot persistence for startup at boot. After a full power cycle, allow up to a minute for startup and use **Check TV** before opening Herald or sending any Luna commands. On the TV, `/var/lib/webosbrew/init.d/herald-receiver status` can report `running (Luna)` or a managed PID. Check `/var/run/herald-receiver/herald-receiver.log` if startup fails.

## Automatic TV updates

**Automatic TV updates are on by default.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

The installer checks saved TVs using their verified SSH host keys and looks for the installed Herald app. Keep Developer Mode or your existing Homebrew connection available. Developer Mode renewal is separate. If LG removes Herald after a session expires, restore access and reinstall Herald manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks start about a minute after startup and then run daily. A TV that can’t be reached is tried again after an hour. The installer checks the TV and the package before it installs anything. While Herald shows a card, camera, HUD or pairing code or plays a sound, an update waits up to 24 hours. An update restarts Herald, and you may need to open it again. Choose **Refresh status** for the last result and the next check.

**Developer Mode startup recovery.** With automatic updates enabled, the running installer also checks the saved receiver port about once a minute. If Herald is offline it waits for Developer Mode SSH, verifies the saved TV and installed version, and asks Luna to start only the background service. It confirms the receiver over HTTPS. If the service still does not answer and the TV runs Herald `0.2.5` or later, the installer opens Herald quietly instead. That starts the receiver the same way opening Herald does, shows nothing and closes after a few seconds. Recovery never installs a missing app or launches Settings.

A local or pinned wizard install pauses automatic updates and recovery even if launch fails. A slow boot may delay the first check. The installer waits for a matching installed version and leaves other listeners alone. If the TV refuses background startup, open Herald manually. If you use Home Assistant’s LG webOS TV integration, the [Start Herald when an LG TV turns on](https://github.com/iwinties/herald/blob/main/docs/HOME_ASSISTANT.md#blueprints) blueprint opens Herald quietly at power-on without the installer. It needs Herald `0.2.5` or later on the TV. On an older version it opens Herald’s Settings.

Choose **Refresh status** under **Automatic TV updates** to see the receiver result. The installer makes five startup checks over about eight minutes while SSH is available, then waits 30 minutes before trying again. Turning the TV off and on starts a new round at once. Turning off automatic updates also stops recovery. Developer Mode timer renewal runs separately.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. Home Assistant Marketplace or HACS updates the integration separately.

Set `log_level` to `debug` to see installation stages without command output or credentials. The default Supervisor peer address suits standard Home Assistant installations. Set `supervisor_ip` only for a custom Supervisor network. Use the single IP of the trusted proxy.

## Configuration

| Option | Default | Description |
|--------|---------|-------------|
| `log_level` | `info` | Log verbosity (`debug`, `info`, `warning`, `error`). |
| `release_repo` | `iwinties/herald` | GitHub repository (`<owner>/<repo>`) queried for SHA-256 verified `.ipk` releases. |
| `devmode_renew_interval_hours` | `24` | Interval in hours (`1`–`168`) for automated LG Developer Mode session timer renewal. |
| `supervisor_ip` | not set | The one address of the Supervisor proxy on a custom network. Leave it unset otherwise. |

## Security & Privacy

- Pure Node.js (`>= 20`) with zero third-party `npm` dependencies and zero CDN links in the Ingress UI.
- DevMode passphrases are used in memory only to decrypt `webos_rsa` and are **never** written to disk, returned by the API, or logged.
- Per-TV decrypted SSH keys (`webos_rsa.key`), TOFU `known_hosts`, and DevMode session tokens (`devmode_session.json`) are stored in `/data/tvs/<tvId>/` (`0700` directories, `0600` files) and never echoed in API responses or logs.
- In Home Assistant Ingress mode, direct HTTP connections outside the Home Assistant Supervisor proxy (`172.30.32.2` / loopback) are rejected with HTTP `403`, and every `POST` and `DELETE` API route enforces `X-Herald-Wizard: 1`.
- Prebuilt architecture-specific images (`ghcr.io/iwinties/herald-webos-installer-{arch}`) are configured via `config.yaml` and built from `webos/installer/Dockerfile` (`--target ha-addon`).
