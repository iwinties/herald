# Herald webOS Installer: Home Assistant Add-on

Install, update, and keep **Herald** running on LG webOS TVs directly from Home Assistant. No webOS Studio, `@webos-tools/cli`, or external PC required.

## Prerequisites

1. An LG Smart TV running **webOS** on the same local network as Home Assistant.
2. **One of the following TV access modes:**
   - **LG Developer Mode (standard, non-rooted TVs):**
     - Install and open the **Developer Mode** app from the LG Content Store using a free LG Developer account.
     - Toggle **Dev Mode Status** to **ON** (the TV will reboot).
     - Reopen **Developer Mode**, toggle **Key Server** to **ON**, and note the 6-character **Passphrase** shown on screen.
   - **Rooted `webosbrew` Homebrew Channel (optional rooted TVs):**
     - Open **Homebrew Channel** on the TV and ensure **SSH Server** (port `22`) is enabled.

## Configuration

| Option | Default | Description |
|--------|---------|-------------|
| `log_level` | `info` | Log verbosity (`debug`, `info`, `warning`, `error`). |
| `release_repo` | `iwinties/herald` | GitHub repository (`<owner>/<repo>`) queried for SHA-256 verified `.ipk` releases. |
| `devmode_renew_interval_hours` | `24` | Interval in hours (`1`–`168`) for automated LG Developer Mode session timer renewal. |

## Usage

1. Start the add-on (`boot: auto` keeps automated 24-hour DevMode renewal running across Home Assistant restarts) and click **Open Web UI** (or **Herald webOS** in the sidebar). The Ingress panel runs on port `8098`, so it can run next to the Samsung Tizen installer add-on on `8099`.
2. **Step 1, Discover TV:** Click **Scan LAN for LG TVs** (or enter your TV IP manually and click **Check TV**). The wizard inspects SSAP (`:3000/:3001`), DevMode Key Server (`:9991`), DevMode SSH (`:9922`), Homebrew SSH (`:22`), and Herald (`:7979/v1/info`) and shows exact remote-control steps if anything is disabled.
3. **Step 2, Pair TV Access:**
   - **Developer Mode:** Enter the 6-character Passphrase from the TV to fetch and decrypt `/webos_rsa` locally (`0600`), sync the DevMode session token, and enable daily renewal of LG's 999-hour timer while the installer is running. You can also monitor the live countdown and click **Renew Timer Now** anytime.
   - **Rooted Homebrew Channel:** Enroll the TV on SSH port `22`. Choose **Create TV key & enroll** to keep the private key inside the add-on. With existing administrative access, append the displayed public line to `/home/root/.ssh/authorized_keys` on the TV. Use a trusted connection and **Test Root SSH** to confirm access. To import an existing key, use Home Assistant over HTTPS and select a dedicated unencrypted OpenSSH or PEM private key (up to 32 KiB) whose public key is already authorized on the TV. The add-on saves a private copy under `/data`. Protect your backups. Leaving the key blank keeps existing access. Saving a profile alone does not check SSH access. Save any custom Herald HTTPS port with the profile. Password prompts are unsupported. After updating an older boot hook, select **Run Elevate & init.d Now** to replace it and check the receiver after reboot.
4. **Step 3, Install / Update Herald:** Click **Install / Update Latest Release** (or upload a local `.ipk`). The add-on verifies the SHA-256 digest, inspects the `.ipk` archive locally, installs over SSH/SFTP, optionally elevates/installs `init.d` on rooted TVs, and launches Herald. The wizard then shows the same three status lines as the CLI: `Installed`, `Automatic DevMode renewal`, and `Boot persistence`. **Check TV** in Step 1 shows them too.
5. **Step 4, Pair TV:** Confirm Herald's verified TLS SHA-256 fingerprint on port `7979`, then accept the discovered `_herald._tcp.local` TV in **Settings → Devices & Services → Herald** (or add it manually by IP on port `7979`). For **Herald Companion** on Android or iOS, open the phone app on the same network, choose **Add TV**, and enter the TV's IP and port `7979` so the phone starts pairing and shows the QR code and 6-digit code on the TV.

## If installation or pairing fails

The overlay requires webOS TV 22 or later and Node.js 12.21 or newer. Installer 0.1.6 verifies the actual receiver version over HTTPS after installation. A pending result means the package was installed but startup still needs confirmation. If the boot hook found an existing listener, restart the TV and use **Check TV**. Verify Homebrew Channel settings before resuming paused updates. For Ingress access problems, check that Supervisor is proxying the app from its expected address. Keep direct access restricted.

### Checking a rooted TV after a cold boot

Some LG TVs reset Homebrew Channel file permissions at startup. Leave those files unchanged. Installer 0.1.6 can use a temporary copy verified against a known Homebrew Channel release or ask the TV's Luna service manager to start Herald. If automatic updates are enabled, the next eligible check stages a recognized older Herald boot script for replacement even when the TV app is current. For a manual update, select the saved rooted TV and use **Run Elevate & init.d Now**.

Open Homebrew Channel once to initialize startup and check any failsafe warning there. The wizard preserves existing managed settings on updates. On a new rooted TV select both elevation and boot persistence for startup at boot. After a full power cycle, allow up to a minute for startup and use **Check TV** before opening Herald or sending any Luna commands. On the TV, `/var/lib/webosbrew/init.d/herald-receiver status` can report `running (Luna)` or a managed PID. Check `/var/run/herald-receiver/herald-receiver.log` if startup fails.

## Automatic TV updates

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

The installer checks saved TVs using their verified SSH host keys and looks for the installed Herald app. Keep Developer Mode or your existing Homebrew connection available. Developer Mode renewal is separate. If LG removes Herald after a session expires, restore access and reinstall Herald manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks begin about a minute after startup. The installer retries unavailable TVs after an hour. Choose **Refresh status** for the last result and next check. The installer verifies TV identity, version, compatibility and the package checksum. Updates may interrupt Herald without bringing it to the foreground. You may need to reopen it. An installation already sent to the TV may finish.

**Developer Mode startup recovery.** With automatic updates enabled, the running installer also checks the saved receiver port about once a minute. If Herald is offline it waits for Developer Mode SSH, verifies the saved TV and installed version, and asks Luna to start only the background service. It confirms the receiver over HTTPS. This works only where LG permits service startup. Recovery never installs a missing app or launches Settings.

A local or pinned wizard install pauses automatic updates and recovery even if launch fails. A slow boot may delay the first check. The installer waits for a matching installed version and leaves other listeners alone. If the TV refuses background startup, open Herald manually. If Herald appears in the LG TV source list, you can optionally [switch sources with a Home Assistant automation](https://www.home-assistant.io/integrations/webostv/#switching-source-with-automation) after power-on. Select the TV and its exact Herald source name. This can switch away from HDMI or another app.

Choose **Refresh status** under **Automatic TV updates** to see the receiver result. After three unsuccessful startup checks with SSH available, the installer waits 30 minutes before trying again. Turning off automatic updates also stops recovery. Developer Mode timer renewal runs separately.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. HACS updates the Home Assistant integration separately.

Set `log_level` to `debug` to see installation stages without command output or credentials. The default Supervisor peer address suits standard Home Assistant installations. Set `supervisor_ip` only for a custom Supervisor network. Use the single IP of the trusted proxy.

## Security & Privacy

- Pure Node.js (`>= 20`) with zero third-party `npm` dependencies and zero CDN links in the Ingress UI.
- DevMode passphrases are used in memory only to decrypt `webos_rsa` and are **never** written to disk, returned by the API, or logged.
- Per-TV decrypted SSH keys (`webos_rsa.key`), TOFU `known_hosts`, and DevMode session tokens (`devmode_session.json`) are stored in `/data/tvs/<tvId>/` (`0700` directories, `0600` files) and never echoed in API responses or logs.
- In Home Assistant Ingress mode, direct HTTP connections outside the Home Assistant Supervisor proxy (`172.30.32.2` / loopback) are rejected with HTTP `403`, and every `POST` and `DELETE` API route enforces `X-Herald-Wizard: 1`.
- Prebuilt architecture-specific images (`ghcr.io/iwinties/herald-webos-installer-{arch}`) are configured via `config.yaml` and built from `webos/installer/Dockerfile` (`--target ha-addon`).
