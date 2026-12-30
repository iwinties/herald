# Install Herald on your Samsung TV

Start **Herald Tizen Installer** in Home Assistant and choose **Open Web UI**. Keep your TV and Home Assistant on the same network.

## Prerequisites

You need **Tizen 4.0 or later** and a free Samsung account.

1. On your TV, open **Home → Apps** and enter **1 2 3 4 5**. On a Smart Remote, press **123** first.
2. Enable **Developer Mode**. Set **Host PC IP** to the Home Assistant address shown by the installer.
3. Hold **Power** for five seconds until the Samsung logo appears, or unplug the TV for ten seconds.

## Usage

1. Choose **Scan LAN for Samsung TVs**. If your TV doesn’t appear, enter its IP address and choose **Check TV**.
2. Choose **Sign in with Samsung Account**. Samsung sends the sign-in response in a background POST to `http://localhost:4794/signin/callback`, not in the address bar. On the Home Assistant machine itself (or with `ssh -L 4794:127.0.0.1:4794`), the wizard catches it automatically. From another computer using Chrome, Edge, or Brave: open a new tab, press **F12** -> **Network** -> check **Preserve log**, open the Samsung sign-in link in that tab, sign in, right-click the red `callback` row -> **Copy -> Copy as cURL** (or **Payload -> View source**), paste it into the wizard, and choose **Provision Certificate**. On Firefox or Safari, run `herald-tizen-installer cert capture` on your computer. Save the backup ZIP.
3. Choose **Install / Update Latest Release** or upload a local unsigned `.tpk`. The installer selects the right package, signs it for this TV and opens Herald.
4. In Home Assistant, open **Settings → Devices & services** and add the discovered Herald TV. Check that the fingerprints match before entering the code.

For a phone, choose **TVs → Add TV** in Herald Companion. That starts a separate pairing on the TV.

**Keep the certificate backup.** If you move Home Assistant, restore your signing profile before updating. If the installer reports an author mismatch, cancel the reinstall. Removing Herald can erase settings, pairings and the TV’s original Free limits.

## Automatic TV updates

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

Keep Developer Mode enabled and Herald running on the TV. The installer uses local discovery to match running Herald receivers with saved Samsung signing profiles. It needs one valid profile for the TV identifier. If the TV cannot be discovered or several profiles match, select the TV and the right profile in the wizard, then choose **Enable for selected TV**. Renew expired certificates manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks start about a minute after startup and then run daily. A TV that can’t be reached is tried again after an hour. The installer checks the TV and the package before it installs anything. While Herald shows a card, camera, HUD or pairing code or plays a sound, an update waits up to 24 hours. An update restarts Herald, and you may need to open it again. Choose **Refresh status** for the last result and the next check.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. Home Assistant Marketplace or HACS updates the integration separately.

## Configuration

| Option | Default | Description |
|--------|---------|-------------|
| `log_level` | `info` | Log verbosity (`debug`, `info`, `warning`, `error`). |
| `release_repo` | `iwinties/herald` | GitHub repository (`<owner>/<repo>`) queried for unsigned `.tpk` packages and their checksums. |
| `supervisor_ip` | not set | The one address of the Supervisor proxy on a custom network. Leave it unset otherwise. |

## Security & Privacy

- All connections stay strictly local to your LAN (except Samsung OAuth/VD CA certificate minting and GitHub Release downloads).
- Samsung OAuth `access_token` values are held in memory only for the duration of certificate minting and are **never** written to disk or logs.
- In Home Assistant Ingress mode, direct HTTP requests outside the Home Assistant Supervisor proxy (`172.30.32.2` / loopback) are rejected with HTTP `403`, and all `POST` API routes (including `POST /api/certs/export`) enforce `X-Herald-Wizard: 1`.
- Prebuilt architecture-specific images (`ghcr.io/iwinties/herald-tizen-installer-{arch}`) are configured via `config.yaml` and built from `tizen/installer/Dockerfile` (`--target ha-addon`).
- Certificate files (`author.p12`, `distributor.p12`, `keystore.key`) are stored in `/data/profiles/<name>/` with `0600` permissions.
- If a TV asks for SDB authentication, a host key is saved at `/data/sdb.key` with `0600` permissions and reused.
