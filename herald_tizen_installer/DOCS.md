# Herald Tizen Installer: Home Assistant Add-on

Install and update the **Herald** receiver app on Samsung Tizen 4.0+ TVs directly from Home Assistant. No Tizen Studio, Java, or external PC required.

## Prerequisites

1. A Samsung Smart TV running **Tizen 4.0 or newer** (2018 and later models) on the same local network as Home Assistant. The add-on reads each TV's Tizen version and automatically installs the `tizen40` package on Tizen 4.0-8.x or the main package on Tizen 9.0+.
2. A free **Samsung Account** (used once per year to mint your local Author + Distributor developer certificate covering up to 50 TVs).
3. One-time TV Developer Mode setup on your Samsung remote:
   - Press **Home** → open **Apps**.
   - Press **1, 2, 3, 4, 5** on the remote number pad (on Smart Remotes without number keys, press the **123** button first).
   - Toggle **Developer Mode** to **ON**.
   - Enter **Host PC IP** = your Home Assistant host's LAN IP (shown at the top of the **Herald Tizen** Ingress panel).
   - **Cold-reboot the TV**: hold the remote **Power** button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds).

## Configuration

| Option | Default | Description |
|--------|---------|-------------|
| `log_level` | `info` | Log verbosity (`debug`, `info`, `warning`, `error`). |
| `release_repo` | `iwinties/herald` | GitHub repository (`<owner>/<repo>`) queried for signed-checksum unsigned `.tpk` releases. |

## Usage

1. Start the add-on and open **Open Web UI** (or **Herald Tizen** in the sidebar). The Ingress panel runs on port `8099`.
2. **Step 1, Discover TV:** Click **Scan LAN for Samsung TVs** (or enter your TV IP manually and click **Check TV**). The wizard checks `:8001/api/v2/`, SDB `:26101`, and Herald `:7979/v1/info` and shows exact remote steps if anything is missing.
3. **Step 2, Samsung Developer Certificate:** Click **Sign in with Samsung Account**, finish sign-in in the new tab, then copy the redirected `http://localhost:4794/signin/callback?...` URL from your browser's address bar (even if the tab says "unable to connect") and paste it into the wizard. Download a `.zip` backup so you can restore your Author certificate if you ever migrate Home Assistant.
4. **Step 3, Install / Update Herald:** Click **Install / Update Latest Release** (or upload a local unsigned `.tpk`). The add-on verifies the SHA-256 digest, picks the package for the TV's Tizen version, signs it locally, independently verifies the XMLDSIG signatures and TV DUID coverage, pushes over SDB, installs, and launches Herald.
5. **Step 4, Pair TV:** Confirm Herald's verified TLS SHA-256 fingerprint in Step 4, then add or accept the discovered `_herald._tcp.local` TV in **Settings → Devices & Services → Herald**.

## Automatic TV updates

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

Keep Developer Mode enabled and Herald running on the TV. The installer uses local discovery to match running Herald receivers with saved Samsung signing profiles. It needs one valid profile for the TV identifier. If the TV cannot be discovered or several profiles match, select the TV and the right profile in the wizard, then choose **Enable for selected TV**. Renew expired certificates manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks begin about a minute after startup. The installer retries unavailable TVs after an hour. Choose **Refresh status** for the last result and next check. The installer verifies TV identity, version, compatibility and the package checksum. Updates may interrupt Herald without bringing it to the foreground. You may need to reopen it. An installation already sent to the TV may finish.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. HACS updates the Home Assistant integration separately.

## Security & Privacy

- All connections stay strictly local to your LAN (except Samsung OAuth/VD CA certificate minting and GitHub Release downloads).
- Samsung OAuth `access_token` values are held in memory only for the duration of certificate minting and are **never** written to disk or logs.
- In Home Assistant Ingress mode, direct HTTP requests outside the Home Assistant Supervisor proxy (`172.30.32.2` / loopback) are rejected with HTTP `403`, and all `POST` API routes (including `POST /api/certs/export`) enforce `X-Herald-Wizard: 1`.
- Prebuilt architecture-specific images (`ghcr.io/iwinties/herald-tizen-installer-{arch}`) are configured via `config.yaml` and built from `tizen/installer/Dockerfile` (`--target ha-addon`).
- Certificate files (`author.p12`, `distributor.p12`, `keystore.key`) are stored in `/data/profiles/<name>/` with `0600` permissions.
