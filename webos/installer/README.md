# Herald LG webOS Sideload, DevMode, and Homebrew Installer

Clean-room, Apache-2.0, zero-npm-dependency pure Node.js (`>= 20`) + standard OpenSSH (`ssh`, `sftp`, `ssh-keygen`) installer for sideloading, updating, and keeping **Herald** running on LG webOS TVs: **inside Home Assistant** (as an App/Add-on with Ingress Web UI and automated 24-hour Developer Mode timer renewal), **outside Home Assistant** (standalone cross-platform CLI, local zero-CDN Web Wizard, or Docker container pairing with Herald TV Companion), and through **rooted `webosbrew` Homebrew Channel** (1-click `elevate-service` + `init.d` boot persistence and custom/community repository publishing).

No `@webos-tools/cli` (`ares-install` / `ares-novacom`), LG webOS Studio/SDK, Electron GUI, or third-party `npm` packages are required.

---

## One-Time LG TV Prerequisite

The overlay receiver requires **webOS TV 22 or later** with Node.js 12.21 or newer. See [LG’s runtime table](https://webostv.developer.lge.com/develop/guides/js-service-basics). The installer checks the TV runtime before transferring a receiver. Both access modes stage a uniquely named IPK in `/media/developer/temp` for the package installer and clean up after the attempt.

Official releases provide the overlay only. To test a local card-only preview, select **Store preview** or specify `--profile store --ipk <file>`. This replaces the overlay under the same app ID and turns off automatic receiver updates for the selected saved TV. Uninstall a rooted receiver with boot persistence first. The preview has no receiver, elevation, background service or pairing step.

Enable **one** of the following access modes on your LG webOS TV:

### Standard Non-Rooted TVs: LG Developer Mode

1. Open the **LG Content Store** (or **Apps**) on your TV, search for **Developer Mode**, and install it.
2. Open **Developer Mode** and sign in with a free LG Developer account.
3. Toggle **Dev Mode Status** to **ON** (your TV will reboot automatically).
4. Reopen **Developer Mode**, toggle **Key Server** to **ON** (`http://<tv>:9991/webos_rsa`), and note the **6-character Passphrase** shown on screen.
5. Run Step 2 in the Web Wizard (or `herald-webos-installer pair-key`) once. After the SSH key is synced and decrypted locally, you may turn **Key Server** back off; the installer keeps your decrypted SSH key (`0600`) and DevMode session token (`0600`) to automate future installs, updates, and timer renewals.

> **Why automated DevMode renewal matters:** LG's Developer Mode enforces a **999-hour countdown timer** and automatically removes sideloaded apps if the timer reaches `00:00:00`. When this installer runs as a Home Assistant Add-on (`boot: auto`) or standalone background container/service, it automatically calls LG's session reset endpoint every **24 hours** (configurable `1`–`168` h) to keep the session active. Check the timer if the installer or network has been offline. Renewing the session and updating Herald are separate settings. If the session expires and LG removes Herald, local data including original Free limits, settings and pairings can be erased with no guaranteed local recovery.

### Optional Rooted TVs: `webosbrew` Homebrew Channel

1. Open **Homebrew Channel** (`org.webosbrew.hbchannel`) on your rooted LG TV.
2. Open **Settings** and confirm **SSH Server** (port `22`, user `root`) is enabled.
3. Use `homebrew_root` mode in the Web Wizard or CLI for SSH `:22` installation, 1-click `elevate-service co.tbrkr.herald.service`, and `/var/lib/webosbrew/init.d/herald-receiver` boot persistence.

---

## 1. With Home Assistant (App / Add-on with Ingress)

The Home Assistant App/Add-on under [`ha-addon/`](ha-addon/) runs directly on your Home Assistant host with `host_network: true` (required for LAN SSDP/mDNS discovery, SSH/SFTP, and `:7979` verification), `boot: auto` (keeps automated 24-hour DevMode renewal active across Home Assistant restarts), persistent `/data` storage, and Home Assistant **Ingress** (`ingress_port: 8098`). The Samsung Tizen installer add-on keeps `8099`, so both add-ons run side by side on one Home Assistant host. Use `--port` to pick another listen port when running `serve` yourself.

### Setup & Workflow

1. **Add the Herald Add-ons repository and install the add-on:** in Home Assistant open **Settings → Add-ons → Add-on Store → ⋮ → Repositories**, add `https://github.com/iwinties/herald`, then install **Herald webOS Installer** (slug `herald_webos_installer`, architectures `amd64` and `aarch64`, prebuilt `ghcr.io/iwinties/herald-webos-installer-{arch}` image declared in [`config.yaml`](ha-addon/herald_webos_installer/config.yaml)). The repository root holds `repository.yaml` and `herald_webos_installer/`, a byte-identical copy of [`ha-addon/herald_webos_installer/`](ha-addon/herald_webos_installer/).
   - To build the Home Assistant add-on image locally from source:
     ```bash
     docker build --target ha-addon -t herald-webos-installer-addon webos/installer
     ```
2. **Configure options** (optional; defaults work out of the box):
   - `log_level`: `debug | info | warning | error` (default `info`)
   - `release_repo`: GitHub `<owner>/<repo>` for SHA-256 verified `.ipk` releases (default `iwinties/herald`)
   - `devmode_renew_interval_hours`: `1`–`168` hours (default `24`)
3. **Start the add-on** and click **Open Web UI** (or **Herald webOS** in the Home Assistant sidebar).
4. **Step 1: Discover TV.** Click **Scan LAN for LG TVs** (SSDP `urn:lge-com:service:webos-second-screen:1` & `dial` + mDNS `_herald._tcp.local`) or enter your TV's IP manually and click **Check TV**. The wizard classifies readiness into `herald_installed`, `homebrew_root_ready`, `devmode_ready`, `devmode_key_needed`, `devmode_off`, or `unreachable` and displays exact remote-control steps if anything is disabled.
5. **Step 2: Pair TV Access & Automated 24 h DevMode Renewal.**
   - **Developer Mode (`prisoner@:9922`):** Enter your TV's 6-character DevMode Passphrase. The add-on fetches `http://<tv>:9991/webos_rsa`, decrypts LG's legacy AES-128-CBC RSA PEM in memory, saves `webos_rsa.key` (`0600`), syncs `/var/luna/preferences/devmode_enabled` over SSH, checks remaining session time, and activates automated 24-hour renewal. View the live countdown or click **Renew Timer Now** anytime.
   - **Rooted Homebrew Channel (`root@:22`):** Enroll your TV on SSH port `22`. Choose **Create TV key & enroll**, or import a dedicated key over HTTPS or localhost. Use **Test Root SSH** before installing. [Rooted SSH setup](#rooted-ssh-keys) explains what gets saved.
6. **Step 3: 1-Click Install / Update Herald.** Click **Install / Update Latest Release** (or upload a local `.ipk` file). The add-on verifies the SHA-256 checksum, inspects the `.ipk` archive locally, uploads over SFTP, streams `luna://com.webos.appInstallService/dev/install` to completion, cleans up the remote temp `.ipk`, optionally runs rooted `elevate-service` + `init.d` setup, and launches Herald.
7. **Step 4: Pair with Home Assistant or Phone.** Confirm Herald's verified `:7979/v1/info` TLS SHA-256 fingerprint in Step 4, then accept the auto-discovered `_herald._tcp.local` TV in **Settings → Devices & Services → Herald** (or add the integration manually with the TV's LAN IP and port `7979`). To pair **Herald Companion** (iOS/Android), open the phone app on the same network, choose **Add TV**, and enter the TV's LAN IP and port `7979` so the phone initiates pairing and displays the QR code and 6-digit code on the TV. Advanced CLI users on an unpaired TV can also pass `--bootstrap` to generate a one-time `hb_…` Home Assistant pairing secret.

---

## Checking the result

An installed package and a running service are separate checks. The installer verifies the expected webOS edition and package version over HTTPS. A denied private Luna ping can still be followed by successful verification. The CLI returns a nonzero exit for a result that needs attention. With `--json`, inspect `receiverStatus` and `attention`. An explicit no-launch install skips the foreground app and can leave startup unchecked.

If a listener matches the recorded Luna receiver, the boot script verifies it and leaves it running. An unknown listener defers startup until reboot. The default HTTPS port is 7979. For a custom port, save **Herald HTTPS port** in the wizard or pass `--herald-port` with `enroll-root` or `pair-key`. The installer uses that port for verification, including daily updates. You can also override it for a single `status` check. Check the receiver again after a cold restart. A different version or an unreachable receiver needs a manual check.

If automatic updates pause for repair, check elevation and boot settings first, then turn updates off and on. Reinstalling the receiver alone leaves the pause in place. If installer access fails during verification, restore access so the next check can finish verifying the receiver. Uninstall only manages recognized, root-owned Herald hooks. A modified hook remains in place.

If the installer reports conflicting identities or data inside the service directory, back up the TV state before continuing. Keep the original TLS identity, authentication and settings together in one persistent directory. Do not overwrite an existing identity. Bootstrap pairing requires a matching receipt from the running receiver. Use on-screen pairing when the receipt is missing.

## Automatic TV updates

**Update the installer separately.** In Home Assistant, update the Herald webOS Installer app or enable its automatic updates. Home Assistant Supervisor normally waits at least a day before applying an automatic update. Use **Update** to install it sooner. In Docker, pull the updated image and recreate the container with its existing data volume. For the CLI or local wizard, update the installer files and restart any running wizard. HACS updates the integration separately.

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

The installer checks saved TVs using their verified SSH host keys and looks for the installed Herald app. Keep Developer Mode or your existing Homebrew connection available. Developer Mode renewal is separate. Keep your Developer Mode session active because an expired session can cause LG to remove Herald, and a removed installation has no guaranteed local recovery. If LG removes Herald after a session expires, restore access and reinstall Herald manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks begin about a minute after startup. The installer retries unavailable TVs after an hour. Choose **Refresh status** for the last result and next check. The installer verifies TV identity, version, compatibility and the package checksum. Updates may interrupt Herald without bringing it to the foreground. You may need to reopen it. An installation already sent to the TV may finish.

**Developer Mode startup recovery.** With automatic updates enabled, the running installer also checks the saved receiver port about once a minute. If Herald is offline it waits for Developer Mode SSH, verifies the saved TV and installed version, and asks Luna to start only the background service. It confirms the receiver over HTTPS. This works only where LG permits service startup. Recovery never installs a missing app or launches Settings.

A local or pinned wizard install pauses automatic updates and recovery even if launch fails. A slow boot may delay the first check. The installer waits for a matching installed version and leaves other listeners alone. If the TV refuses background startup, open Herald manually. If Herald appears in the LG TV source list, you can optionally [switch sources with a Home Assistant automation](https://www.home-assistant.io/integrations/webostv/#switching-source-with-automation) after power-on. Select the TV and its exact Herald source name. This can switch away from HDMI or another app.

Choose **Refresh status** under **Automatic TV updates** to see the receiver result. After three unsuccessful startup checks with SSH available, the installer waits 30 minutes before trying again. Turning off automatic updates also stops recovery. Developer Mode timer renewal runs separately.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled.

### In-place updates and keeping TV data

Regular updates install the new Herald overlay package in place on both Developer Mode and rooted Homebrew TVs. Automatic updates, **Install / Update Latest Release** in the Web Wizard, and `herald-webos-installer update` all update in place to keep this TV's original Free limits, settings and pairings.

Removing Herald is a separate action. Removing Herald can erase this TV's original Free limits, settings and pairings. In the Web Wizard, **Uninstall Herald** asks for confirmation first and keeps **Cancel** as the safe choice.

On Developer Mode TVs, maintain the 999-hour session by keeping the Home Assistant add-on, Docker container or `serve` running, or by scheduling `renew-devmode --all`. If the Developer Mode session expires, LG can remove the app. A removed installation has no guaranteed local recovery.

## 2. Without Home Assistant (Standalone CLI, Local Web Wizard, or Docker)

Prerequisites: **Node.js `>= 20`** and standard **OpenSSH (`ssh`, `sftp`, and `ssh-keygen` for rooted key import)** (preinstalled on Linux, macOS, and Windows 10/11). No `npm install` step is needed.

### Option A: Standalone Local Web Wizard (Desktop)

Start the embedded zero-CDN Web Wizard bound strictly to loopback (`127.0.0.1:8798`):

```bash
node webos/installer/app/cli.mjs serve
```

Then open **`http://127.0.0.1:8798`**.

- Runs the same 4-step wizard plus the background 24-hour DevMode renewal scheduler while running.
- After Step 3 installs and launches Herald, Step 4 displays Herald's verified `:7979` TLS SHA-256 fingerprint and guides you to start pairing from **Herald Companion** (iOS/Android) using the TV's LAN IP and port `7979`, which displays the QR code and 6-digit code on your TV.

### Option B: Standalone Cross-Platform CLI (`herald-webos-installer`)

Invoke directly via `node webos/installer/app/cli.mjs` (or symlink `herald-webos-installer` from `webos/installer/package.json`):

```bash
# 1. Discover LG webOS TVs on LAN and inspect readiness
node webos/installer/app/cli.mjs scan
node webos/installer/app/cli.mjs status --tv 192.0.2.50

# 2. Fetch & decrypt :9991/webos_rsa (0600) and sync the DevMode session token
node webos/installer/app/cli.mjs pair-key --host 192.0.2.50 --passphrase AB12CD

# 3. Install latest SHA-256 verified release (or a local .ipk with optional --sha256)
node webos/installer/app/cli.mjs install --tv 192.0.2.50
node webos/installer/app/cli.mjs install --tv 192.0.2.50 \
  --ipk ./co.tbrkr.herald_0.2.1_all.ipk \
  --sha256 <64-hex-sha256>
# Optional: provision a one-time headless bootstrap secret (for unpaired TVs, expires in 10 min)
node webos/installer/app/cli.mjs install --tv 192.0.2.50 --bootstrap --bootstrap-client "Home Assistant"

# 4. Manually renew LG's 999h Developer Mode timer (ideal for cron/systemd timers)
node webos/installer/app/cli.mjs renew-devmode --tv 192.0.2.50
node webos/installer/app/cli.mjs renew-devmode --all

# 5. Update in place, launch, or uninstall Herald
node webos/installer/app/cli.mjs update --tv 192.0.2.50
node webos/installer/app/cli.mjs launch --tv 192.0.2.50
node webos/installer/app/cli.mjs uninstall --tv 192.0.2.50

# 6. Machine-readable JSON output for scripts
node webos/installer/app/cli.mjs status --tv 192.0.2.50 --json
```

`install`, `update` and `status` end with three separate lines (JSON: `installed`, `autoRenewalActive`, `bootPersistenceEnabled`, `statusLines`):

| Line | Meaning |
|------|---------|
| `Installed` | Herald is on the TV: the install finished, or the receiver answered on `:7979` during `status`. |
| `Automatic DevMode renewal` | `active` only while `serve` or the Home Assistant add-on keeps running for a TV with an enrolled Developer Mode session. A one-shot CLI command exits without renewing, so it reports `inactive`; keep the wizard or add-on running, or schedule `renew-devmode --all` (cron or a systemd timer). Rooted TVs report `not needed`. |
| `Boot persistence` | The rooted `webosbrew` init.d script that starts Herald at boot. Off by default and available only on rooted TVs (`--install-initd` or `elevate`). `status` reports `not checked` for rooted TVs because it does not open a root SSH session. |

Persistent storage defaults to `$HERALD_WEBOS_DATA_DIR` when set, else `/data` when `/data/options.json` exists, else `~/.config/herald-webos-installer` (override anytime with `--data-dir <dir>`).

### Option C: Standalone Docker (`network_mode: host`)

On Linux use host networking for LAN discovery. [Docker Desktop 4.34 and newer](https://docs.docker.com/engine/network/drivers/host/) requires enabling host networking in Settings. Enter the TV address manually if multicast discovery is unavailable. For an SSH negotiation failure, update the SSH server or Homebrew Channel. Keep the SSH and host-key checks enabled. Running the container with `restart: unless-stopped` also keeps automated 24-hour DevMode renewal running continuously outside Home Assistant. Use the published multi-arch image (`amd64` and `arm64`) or build it yourself:

```bash
docker run --rm --net=host \
  -v herald_webos_data:/data \
  ghcr.io/iwinties/herald-webos-installer:latest
# or build from source:
docker build -t herald-webos-installer webos/installer
```

Or with Docker Compose:

```bash
docker compose -f webos/installer/docker-compose.yml up --build -d
```

Then open **`http://127.0.0.1:8798`**. Standalone mode strictly enforces loopback binding (`127.0.0.1`, `localhost`, or `::1`) and loopback peer IPs so stored TV SSH keys and DevMode session tokens are never exposed unauthenticated on your LAN. To access the standalone Web Wizard from another machine, tunnel port `8798` over SSH (`ssh -L 8798:127.0.0.1:8798 <host>`) or use the Home Assistant Ingress Add-on.

---

## 3. Rooted `webosbrew` Homebrew Channel Workflow

### 1-Click Rooted Sideload, Elevation & Boot Persistence (`root@:22`)

On rooted LG TVs with Homebrew Channel SSH enabled on port `22`, install Herald and configure both Luna ACG elevation (`elevate-service co.tbrkr.herald.service`) and automatic boot startup (`/var/lib/webosbrew/init.d/herald-receiver`) in one command (or via Step 2 & Step 3 of the Web Wizard):

```bash
# Install overlay .ipk + elevate co.tbrkr.herald.service + install/start init.d boot script
node webos/installer/app/cli.mjs install \
  --tv 192.0.2.50 \
  --mode homebrew_root \
  --ipk ./co.tbrkr.herald_0.2.1_all.ipk \
  --elevate \
  --install-initd

# Or run elevation + init.d setup on an already-installed rooted TV
node webos/installer/app/cli.mjs elevate --tv 192.0.2.50
```

- `elevate-service` invokes `/media/developer/apps/usr/palm/services/org.webosbrew.hbchannel.service/elevate-service co.tbrkr.herald.service`.
- Homebrew runs `/var/lib/webosbrew/init.d/herald-receiver` at startup. New hooks use mode `0755`. The hook uses the Homebrew launcher with `-n` when the launcher and its parent directories are trusted. The system launcher with `-k` is reserved for installations without the Homebrew wrapper.
- Some LG TVs reset launcher permissions at boot. **Leave the Homebrew files and permissions alone.** When ownership or write permissions prevent direct startup, Herald can run a private temporary copy of the launcher. It checks the bytes against the SHA-256 digests of Homebrew Channel [0.7.3](https://github.com/webosbrew/webos-homebrew-channel/releases/tag/v0.7.3) and [0.8.0](https://github.com/webosbrew/webos-homebrew-channel/releases/tag/v0.8.0) and checks the system launcher, service script and runtime paths. It removes the copy after startup.
- If the writable wrapper is unfamiliar or the copy cannot be used, Herald asks Luna to start the registered service. It checks the receiver ID, certificate and installed version over local HTTPS. The runtime log identifies which path was used.
- With installer `0.1.6`, eligible automatic updates replace a recognized older boot script even when the TV package is current. The new script takes effect on the next cold boot. To update it manually, run `elevate --tv <saved-id>` once from the updated CLI. Custom scripts stay untouched. Check paused updates separately.
- Elevation and `init.d` operations fail closed with `ROOT_REQUIRED` whenever the target TV is in `devmode` mode.

Open Homebrew Channel on the TV to initialize startup. If the installer reports a missing startup script or failsafe mode, check Homebrew Channel and cold restart the TV. The installer leaves the failsafe flag alone. Enabling elevation changes the registered launcher. A running process may retain its previous privileges until reboot.

At boot the hook queues startup in the background so Homebrew Channel can finish. Allow up to a minute before checking. Manual starts wait for verification. Control operations are serialized. A later command can recover the lock when the previous process has exited. An unidentifiable lock needs a reboot. Confirm that the expected receiver version answers over HTTPS before relying on it.

After a full power cycle, **before opening Herald or sending a Luna ping**, run `/var/lib/webosbrew/init.d/herald-receiver status` on the TV and choose **Check TV**. A Luna ping can wake a stopped receiver and mask a boot failure.

- `running (pid …)` identifies a child launched by the hook. Only a matching PID, start time and service identity allow the hook to signal it.
- `running (Luna)` means the receiver answered a passive, certificate-checked HTTPS request. Luna owns the process. The hook's `stop` leaves the service and its identity record alone. A restart checks the live identity again. If a package upgrade left an older instance running, cold restart the TV before resuming updates.
- For `stopped`, inspect `/var/run/herald-receiver/herald-receiver.log` before rebooting again. Look for the launcher owner, mode, Luna availability and HTTPS verification result. The runtime log resets on reboot.

#### Rooted SSH keys

**Create a dedicated key in the installer.** Choose **Create TV key & enroll**. The wizard stores the private key on the installer host and displays the public line. This also works on Home Assistant Ingress without a private key upload. Use a trusted connection, preferably HTTPS. Using existing administrative access, append the public line to `/home/root/.ssh/authorized_keys` on the TV, keeping existing entries. Choose **Test Root SSH** before installing. Generation cannot replace a saved key.

```bash
node webos/installer/app/cli.mjs enroll-root --host 192.0.2.50 --tv-id living-room --generate-key
# After adding the displayed public line on the TV
node webos/installer/app/cli.mjs test-root --tv living-room
```

**Import an existing key.** If root SSH asks for a password, first authorize a dedicated public key on the TV using your existing administrative access. The installer cannot set up SSH access on the TV or answer password prompts. Choose the corresponding **unencrypted** private key (OpenSSH or PEM, up to 32 KiB). Avoid using a personal identity shared with other machines.

In the wizard, open **Rooted Homebrew Channel** over HTTPS or localhost, select the key and click **Enroll Rooted TV**. For the CLI, use a regular file with owner-only permissions (`0600`).

```bash
node webos/installer/app/cli.mjs enroll-root --host 192.0.2.50 --tv-id living-room --key ./herald-tv
node webos/installer/app/cli.mjs install --tv living-room --elevate --install-initd
```

Enrollment saves a private copy in the installer's per-TV data directory. Protect that directory and its backups. SSH authentication and host-key verification happen on first use. Re-enrolling the same TV without a file retains its saved key. Select a new file to replace it. Use separate TV IDs for different hosts, ports or Developer Mode. Deleting a profile removes its installer copy. It does not revoke the key on the TV.

The wizard lists Developer Mode and rooted profiles separately, even at the same address. Select the profile you want to update. When more than one profile shares a host, use its saved ID with `--tv`. Leave the SSH port blank to keep a saved port. A new rooted TV defaults to port 22.

For API clients, send JSON to `POST ./api/tvs/enroll-root` with `X-Herald-Wizard: 1`, `host`, `authMode` set to `key` and the file contents in `privateKey`. For generation, set `authMode` to `generate` and omit `privateKey`. The response includes `publicKey`. Check a saved TV with `POST ./api/tvs/test-root` and a JSON `tv` field. The endpoints reject server paths and passwords. Only use `root_none` when the installer already has noninteractive SSH access. A fresh container has no personal SSH keys and cannot answer password prompts.

### Release and update checks

A published prerelease can carry a webOS package. The package filename still uses the numeric `X.Y.Z` version required by the TV. Release discovery checks up to 100 recent releases in bounded pages and revalidates cached metadata. The wizard preserves managed elevation and boot options when updating a saved rooted profile. It leaves custom boot scripts alone. Use both setup checkboxes on a new TV to opt in to automatic startup.

### Self-Hosted Homebrew Channel Repository & `webosbrew/apps-repo` Catalog

[`homebrew-repo/`](homebrew-repo/) provides pure-Node (`>= 20`) tooling for distributing Herald directly through the TV's **Homebrew Channel** app (`org.webosbrew.hbchannel`):

- **`homebrew-repo/generate_repo.mjs` (`keygen`, `build`, `verify`):** Safely inspects `.ipk` archives, generates `org.webosbrew.hbchannel`-compatible `repo.json`, standalone `co.tbrkr.herald.json` manifest, `SHA256SUMS`, and optional detached Ed25519 signatures (`repo.json.sig`, `co.tbrkr.herald.json.sig`, `repo.pub.pem`) using atomic staged publication with backup rollback and strict public HTTPS FQDN URL validation.
- **`homebrew-repo/co.tbrkr.herald.yml`:** Ready-to-submit `webosbrew/apps-repo` community catalog descriptor.
- **`homebrew-repo/validate_homebrew_repo.mjs`:** Offline schema, SHA-256, Ed25519 signature, URL allowlist, tamper rejection, and rollback test suite.

See [`homebrew-repo/README.md`](homebrew-repo/README.md) for step-by-step custom repository hosting and `webosbrew/apps-repo` PR instructions.

---

## 4. Security & Privacy Guarantees

- **Zero third-party dependencies & zero CDN:** Every `.mjs` module uses Node.js built-ins only (`node_modules/` is prohibited and audited by `build.sh`); `app/wwwroot/*` serves strictly local relative assets (`./style.css`, `./app.js`, `./api/...`) with `Content-Security-Policy: default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and `Cache-Control: no-store` on `/api/*`.
- **No passphrase persistence or secret echoing:** DevMode passphrases are used strictly in memory to decrypt `:9991/webos_rsa` via `crypto.createPrivateKey()` (supporting both LG's legacy `Proc-Type: 4,ENCRYPTED` `AES-128-CBC` PEM and PKCS#8 encrypted PEM) and are never written to disk, logged, or returned by any CLI or HTTP response.
- **Hardened local key & token storage:** Per-TV state under `<dataDir>/tvs/<tvId>/` enforces `0700` directories, atomic `0600` files (`webos_rsa.key`, `known_hosts`, `devmode_session.json`), symlink rejection on every read/write, cross-process locking (Linux abstract Unix socket + `.lock`), and strict redaction of `sessionToken` in `profile.json`, public status APIs, error strings, and logs.
- **No-redirect session renewal:** Calls to `https://developer.lge.com/secure/{Check,Reset}DevModeSession.dev` enforce HTTPS (outside loopback tests), disable redirect following (any `3xx` fails closed with `UNEXPECTED_REDIRECT` so `sessionToken` is never forwarded), and cap responses at `16 KiB`.
- **Argv-only OpenSSH transport & TOFU pinning:** `ssh` and `sftp` run strictly via `child_process.spawn(..., { shell: false })` with `"--"` option termination, allowlisted host/user/port/packageId/filename validation, POSIX single-quoting of remote arguments, `0600` regular-file key verification, `BatchMode=yes`, legacy LG compatibility (`HostKeyAlgorithms=+ssh-rsa`, `PubkeyAcceptedAlgorithms=+ssh-rsa`), per-TV TOFU `UserKnownHostsFile` (`StrictHostKeyChecking=accept-new` on first contact, `StrictHostKeyChecking=yes` once pinned, failing closed on `HOST_KEY_MISMATCH`), streaming `luna-send-pub -i -f` early termination on terminal install events, and `finally`-guaranteed remote temp `.ipk` deletion.
- **Strict `.ipk` & GitHub Release verification:** Release downloads enforce HTTPS host membership in `ALLOWED_RELEASE_HOSTS` across every manual redirect hop (max 5), fail closed on missing or mismatched `crypto.timingSafeEqual` SHA-256 checksums, and pass pure-Node `.ipk` inspection (`<= 64 MiB` archive, `<= 128 MiB` uncompressed, `<= 4096` tar entries, exact `debian-binary` / `control.tar.gz` / `data.tar.gz` order, zero symlinks/hardlinks/devices/path traversal, and exact `control` <-> `appinfo.json` ID/version agreement).
- **Web Wizard trust boundaries:** Standalone mode rejects non-loopback bind hosts at startup and non-loopback peers with HTTP `403`; `--ingress` mode accepts only Home Assistant Supervisor proxy IPs (`172.30.32.2` / loopback) and returns `403` to all other peers; every `POST` and `DELETE` route requires `X-Herald-Wizard: 1` (`403` when absent); disallowed methods return `405`; bare/empty/null/duplicate `sha256` inputs fail closed with `400`; overlapping jobs targeting equivalent TV addresses (`127.0.0.1`, `localhost`, `::1`, `::ffff:127.0.0.1`) return `409 Conflict`; and uploads are bounded (`256 KiB` JSON, `64 MiB` `.ipk` returning `413`).
- **Hash-only headless bootstrap (`--bootstrap`):** When headless first-run pairing is enabled, the installer generates a 256-bit `hb_…` secret locally and uploads **only** a `0600` hash-only `bootstrap.json` (`SHA-256("bootstrap\0" + secret)`, 32-hex nonce, ≤ 600 s expiry, ≤ 1024 bytes) via authenticated SFTP into `$HOME/.herald-webos/bootstrap.json` before launching Herald. The receiver loads and immediately unlinks `bootstrap.json` on startup, rejects bootstrap redemption (`409 already paired`) whenever any client is already paired, and tracks consumed nonces to prevent replay; the plaintext `hb_…` secret never touches the TV or installer logs, and in the Web Wizard is held in a memory-only one-time slot wiped immediately on first read or after 10 minutes.
- **App Store separation:** Sideloading and SSH transport remain strictly inside this desktop/Docker/Home Assistant installer and never enter the iOS App Store `Herald TV Companion` app.

---

## 5. Architecture & Offline Verification

```text
webos/installer/
├── package.json                    # Pure ESM metadata (node >= 20, zero dependencies)
├── build.sh                        # Full offline syntax, test, HA add-on, Dockerfile, shellcheck & repo gate
├── Dockerfile & docker-compose.yml # Multi-target container (`standalone` default + `--target ha-addon`)
├── discovery/tv_discovery.mjs      # SSDP + mDNS LAN scan, SSAP/:9991/:9922/:22/:7979 probes & readiness
├── devmode/
│   ├── key_store.mjs               # :9991/webos_rsa AES-128-CBC decrypt, 0600 store & cross-process lock
│   └── session_renewer.mjs         # Check/ResetDevModeSession.dev client & 24 h DevModeRenewalScheduler
├── transport/
│   ├── ipk_inspector.mjs           # Pure-Node ar + USTAR tar.gz bounds & manifest consistency inspector
│   ├── release_client.mjs          # Allowlisted HTTPS GitHub Releases client & SHA-256 verifier
│   ├── homebrew_scripts.mjs        # Herald identifiers and boot script loader
│   ├── init.d-herald-receiver     # POSIX boot hook, also used for manual installs
│   ├── root_key.mjs               # Dedicated OpenSSH key generation and bounded import
│   └── ssh_transport.mjs           # Hardened OpenSSH/SFTP + streaming Luna dev/install & rooted helpers
├── app/
│   ├── workflow.mjs                # High-level orchestration, canonical TV lock keys & retryable :7979 probe
│   ├── wizard_server.mjs           # Dual-mode standalone (127.0.0.1:8798) / Ingress (0.0.0.0:8098) HTTP API
│   ├── cli.mjs                     # 11-command cross-platform CLI (`herald-webos-installer`)
│   └── wwwroot/                    # Zero-CDN 4-step Web Wizard (`index.html`, `app.js`, `style.css`)
├── ha-addon/                       # Home Assistant App/Add-on source (Ingress 8098); ../../herald_webos_installer/ is its byte-identical public copy
├── homebrew-repo/                  # `org.webosbrew.hbchannel` repo generator, Ed25519 signer & `apps-repo` YAML
└── tests/                          # Offline `node:test` suites (`discovery_devmode`, `transport`, `app_wizard`)
```

Run the complete offline installer verification suite:

```bash
bash webos/installer/build.sh
```

---

## 6. Hardware-Gated LG webOS TV Verification Matrix

All installer verification to date is **strictly offline / headless** (Node.js unit/integration tests, real host `/usr/bin/ssh -G` option syntax checks, real `.ipk` inspection and mock DevMode/Homebrew SSH/SFTP E2E, mock `developer.lge.com` renewal, and `webosbrew` repository validation). **No physical LG webOS TV has been tested yet**, so every hardware-dependent item below remains explicitly **hardware-gated** until tested against real LG webOS hardware (full receiver target matrix covers webOS TV 22 and later):

| # | Hardware Gate | Offline Status | Physical LG TV Verification Criteria |
|---|---------------|----------------|--------------------------------------|
| H1 | **LAN SSDP Discovery & SSAP Probe** | Verified against loopback mock SSDP/WS servers | Real LG TV responds to `M-SEARCH` (`urn:lge-com:service:webos-second-screen:1` / `dial`) and classifies `devmode_off`, `devmode_key_needed`, `devmode_ready`, `homebrew_root_ready`, and `herald_installed` accurately across webOS 4.x–25. |
| H2 | **Live `:9991/webos_rsa` Fetch & Decrypt** | Verified with OpenSSL `AES-128-CBC` legacy PEM + PKCS#8 | Real TV Key Server serves `/webos_rsa` cleanly to `fetchWebosRsaPem` and `decryptWebosRsaPem` decrypts it with the on-TV 6-character Passphrase across webOS firmware generations. |
| H3 | **Real OpenSSH Negotiation (`:9922` & `:22`)** | Verified via host `OpenSSH_10.2p1` `ssh -G` + mock `ssh`/`sftp` | OpenSSH `8.8+`/`10.x` connects cleanly to real TV Dropbear/OpenSSH on `prisoner@<tv>:9922` and rooted `root@<tv>:22` using `+ssh-rsa` flags, TOFU `known_hosts` pinning, and `sftp -b -` uploads. |
| H4 | **Live Streaming `dev/install`, `dev/remove` & `launch`** | Verified on real `co.tbrkr.herald_0.1.0_all.ipk` against mock Luna streams | `luna-send-pub -i -f` (and `luna-send -i -f` fallback) installs `co.tbrkr.herald_0.1.0_all.ipk`, emits terminal `installed` / `statusValue: 30`, terminates promptly without hanging, removes remote temp `.ipk`, and launches Herald cleanly. |
| H5 | **Live `developer.lge.com` 999 h Session Renewal** | Verified against loopback mock `Check/ResetDevModeSession.dev` | Reading `/var/luna/preferences/devmode_enabled` over SSH and calling live `https://developer.lge.com/secure/{Check,Reset}DevModeSession.dev` resets the TV's real Developer Mode countdown back to ~999 hours without manual TV interaction. |
| H6 | **Rooted `webosbrew` Elevation & Reboot Survival** | Verified with `sh -n`, `shellcheck -s sh`, and mock rooted SSH | `elevate-service co.tbrkr.herald.service` succeeds on a rooted TV, `/var/lib/webosbrew/init.d/herald-receiver` starts `co.tbrkr.herald.service` automatically via `run-parts` across cold TV reboots, and `status` reports running. |
| H7 | **Post-Install `:7979/v1/info` Reachability & Pairing** | Verified against loopback HTTPS `:7979/v1/info` | Newly sideloaded Herald receiver is reachable from LAN over pinned HTTPS `:7979/v1/info`, reports `edition: "webos"` and matching leaf DER `cert_sha256`, and completes Home Assistant / Herald TV Companion pairing. |
| H8 | **On-TV Homebrew Channel Custom Repo Install** | Verified against upstream `webosbrew/apps-repo` JSON schemas & offline `verify` | Adding a hosted `repo.json` URL in the TV's **Homebrew Channel** app lists **Herald** with icon/metadata and installs `co.tbrkr.herald_0.1.0_all.ipk` cleanly. |
