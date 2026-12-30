# Herald Tizen Installer

Install or update Herald on a Samsung TV running **Tizen 4.0 or later**. The TV app is in Preview.

Enable **Developer Mode** on your TV and sign in with a free Samsung account. Save your certificate backup so future updates keep your settings and pairings.

[Setup guide](../../docs/SETUP.md#samsung-tizen) · [Home Assistant](ha-addon/herald_tizen_installer/DOCS.md) · [Desktop, Docker or CLI](#2-without-home-assistant-desktop-app-cli-web-wizard-or-docker) · [Apps2Samsung](apps2samsung/README.md) · [Updates](#automatic-tv-updates)

## One-Time Samsung TV Prerequisite (Developer Mode)

Samsung requires Developer Mode to be turned on once per TV via the remote:

1. Press **Home** on your Samsung remote and open **Apps**.
2. Enter **`1`, `2`, `3`, `4`, `5`** on the remote number pad (on Smart Remotes without number keys, press the **123** button first).
3. Toggle **Developer Mode** to **ON**.
4. Enter **Host PC IP** = the LAN IP of the machine running this installer (your Home Assistant host IP when using the HA Add-on, or your desktop/Docker host IP when running standalone). The installer automatically detects and displays the exact IP to enter.
5. **Cold-reboot the TV:** hold the remote **Power** button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds). A quick standby toggle does not start SDB (`TCP :26101`).

**Back up your signing profile** in Step 2 or with `cert export`. Your Samsung certificate covers up to 50 TVs for one year. Reuse the same author profile when adding TVs or moving the installer.

If the author doesn’t match, cancel and restore your backup. Uninstalling or choosing `--reinstall-on-mismatch` can erase settings, pairings and original Free limits. Reinstall is off by default.

## 1. With Home Assistant (App / Add-on with Ingress)

### Setup & Workflow

1. [Add the Herald repository](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fiwinties%2Fherald) in Home Assistant and install **Herald Tizen Installer**.
2. Start the add-on and choose **Open Web UI**.
3. [Follow the four setup steps](ha-addon/herald_tizen_installer/DOCS.md#usage) to find, install and pair your TV.

[Add-on settings](ha-addon/herald_tizen_installer/DOCS.md#configuration) · [Pair a phone](../../docs/COMPANION.md#pair-a-phone) · [Send a test message](../../docs/HOME_ASSISTANT.md#send-your-first-message)

<details>
<summary>Build the add-on locally</summary>

```bash
docker build --target ha-addon -t herald-tizen-installer-addon tizen/installer
```

</details>

## Automatic TV updates

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

Keep Developer Mode enabled and Herald running on the TV. The installer uses local discovery to match running Herald receivers with saved Samsung signing profiles. It needs one valid profile for the TV identifier. If the TV cannot be discovered or several profiles match, select the TV and the right profile in the wizard, then choose **Enable for selected TV**. Renew expired certificates manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks start about a minute after startup and then run daily. A TV that can’t be reached is tried again after an hour. The installer checks the TV and the package before it installs anything. While Herald shows a card, camera, HUD or pairing code or plays a sound, an update waits up to 24 hours. An update restarts Herald, and you may need to open it again. Choose **Refresh status** for the last result and the next check. Automatic updates always use the in-place update path with your saved Author certificate profile and leave the existing TV app intact if an Author certificate mismatch occurs.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. Home Assistant Marketplace or HACS updates the integration separately.

## 2. Without Home Assistant (Desktop App, CLI, Web Wizard, or Docker)

### Option A: Single-File Desktop App (no .NET install)

Each Herald GitHub release attaches a self-contained single-file installer with a `.sha256` checksum:

| Platform | Release file |
|----------|--------------|
| Linux x64 | `herald-tizen-installer-<version>-linux-x64` |
| macOS Apple silicon | `herald-tizen-installer-<version>-osx-arm64` |
| Windows x64 | `herald-tizen-installer-<version>-win-x64.exe` |

```bash
sha256sum -c herald-tizen-installer-<version>-linux-x64.sha256
chmod +x herald-tizen-installer-<version>-linux-x64
./herald-tizen-installer-<version>-linux-x64 serve
```

Then open **`http://127.0.0.1:8799`**. On Windows, run `herald-tizen-installer-<version>-win-x64.exe serve` from a terminal. The macOS file is not notarized: run `codesign --force --sign - herald-tizen-installer-<version>-osx-arm64` once (and `xattr -d com.apple.quarantine` on it if your browser added a quarantine flag) before starting it. Every CLI command in Option C works with these files too.

Maintainers build the three files with `bash tizen/installer/build.sh --release-binaries`, which writes them and their `.sha256` files to `out/tizen-installer/`.

### Option B: Standalone Local Web Wizard (from source)

Run on Linux, macOS, or Windows with the `.NET 8` SDK:

```bash
dotnet run -c Release --project tizen/installer/app/Herald.TizenInstaller.csproj -- serve
```

Then open **`http://127.0.0.1:8799`**.

- In standalone desktop mode, Step 2 automatically listens on **`http://127.0.0.1:4794/signin/callback`** and captures Samsung's POST sign-in callback with zero copy-pasting (manual paste of `Copy as cURL`, `Copy as fetch`, PowerShell, POST form body, or JSON remains available as a fallback).
- On a remote browser (Home Assistant Ingress or Gladys), Samsung sends the sign-in response in a background `POST` to `http://localhost:4794/signin/callback`, not in the browser address bar. Copy the failed `callback` request from Chrome/Edge/Brave DevTools (**F12** -> **Network** -> **Preserve log** -> right-click `callback` -> **Copy -> Copy as cURL**, or **Payload -> View source**), or run `herald-tizen-installer cert capture` on your computer (available in installer `0.1.6`+; desktop release binaries pick it up on the next full Herald release) to capture it in any browser with a one-click Copy button.
- After Step 3 installs and launches Herald, Step 4 displays Herald's verified TLS SHA-256 fingerprint and guides you to pair with **Herald TV Companion** (iOS/Android) by scanning the QR code shown on your TV.

### Option C: Standalone CLI (Scriptable / Headless)

```bash
# 1. Discover Samsung TVs on LAN and check Developer Mode readiness
herald-tizen-installer scan
herald-tizen-installer status --tv 192.0.2.50

# 2. Mint (or expand up to 50 TVs) your local Samsung certificate profile
herald-tizen-installer cert login --tv 192.0.2.50 --profile default --author-name Herald
# Or capture a Samsung sign-in response on your desktop to paste into Gladys or Home Assistant:
herald-tizen-installer cert capture
# Or headless/remote with a pasted Copy as cURL, POST form body, or JSON response:
herald-tizen-installer cert login --tv 192.0.2.50 --manual-callback "state=...&code=%7B...%7D"

# 3. Backup or restore certificate profiles
herald-tizen-installer cert export --profile default --out ./herald-tizen-cert-default.zip
herald-tizen-installer cert import --file ./herald-tizen-cert-default.zip

# 4. Install latest SHA-256 verified release (or a local unsigned .tpk)
herald-tizen-installer install --tv 192.0.2.50
herald-tizen-installer install --tv 192.0.2.50 --tpk ./HeraldReceiver-0.6.4-unsigned.tpk
# Optional: provision a one-time headless bootstrap secret (for unpaired TVs, expires in 10 min)
herald-tizen-installer install --tv 192.0.2.50 --bootstrap --bootstrap-client "Home Assistant"

# 5. Update, sign offline, launch, or uninstall
herald-tizen-installer update --tv 192.0.2.50
herald-tizen-installer sign ./HeraldReceiver-0.6.4-unsigned.tpk -o ./HeraldReceiver-signed.tpk --duid <DUID>
herald-tizen-installer launch --tv 192.0.2.50
herald-tizen-installer uninstall --tv 192.0.2.50
```

Data defaults to `/data` when `/data/options.json` exists, `$HERALD_TIZEN_DATA_DIR` if set, or `~/.config/herald-tizen-installer`.

Updating with `update` or `install` using the original Author certificate profile keeps the TV's original Free limits, settings and pairings. Passing `--reinstall-on-mismatch` or running `uninstall` removes the existing TV app and can erase those local limits, settings and pairings.

### Option D: Standalone Docker (`network_mode: host`)

Host networking is required for SSDP/mDNS discovery and SDB (`TCP :26101`). Use the published multi-arch image (`amd64` and `arm64`) or build it yourself:

```bash
docker run --rm --net=host \
  -v herald_tizen_data:/data \
  ghcr.io/iwinties/herald-tizen-installer:latest
# or build from source:
docker build -t herald-tizen-installer tizen/installer
```

Or with Docker Compose:

```bash
docker compose -f tizen/installer/docker-compose.yml up --build
```

Then open **`http://127.0.0.1:8799`**. Standalone mode strictly requires IPv4 loopback or localhost binding (`127.0.0.1` or `localhost`) so local Samsung signing certificates are never exposed unauthenticated on your LAN. To use the standalone Web UI from another machine, tunnel port `8799` over SSH (`ssh -L 8799:127.0.0.1:8799 <host>`) or use the Home Assistant Ingress Add-on.

---

## 3. Apps2Samsung & TV-Store Support

Already using **Apps2Samsung** or its on-TV **TV-Store**? Herald is in their community catalog, in one version for Tizen 9+ and one for Tizen 4-8. Pick **Herald** there and install it without this installer. [Steps and updates](apps2samsung/README.md#install-herald-with-apps2samsung)

Stay with the tool you installed Herald with. A Samsung TV accepts an update only from the same author certificate, and this installer’s automatic updates need its own saved profile.

Herald doesn’t publish a repository of its own to add as a source. The `apps2samsung/` folder holds the catalog entry and tools for [hosting your own signed repository](apps2samsung/README.md#2-hosting-your-own-signed-repository-optional).

---

## 4. Security & privacy

- **No saved Samsung sign-in.** The access token stays in memory while the certificate is created and is never saved, logged or returned.
- **Keys stay on your machine.** Certificate profiles and the SDB key are stored in the data folder with owner-only permissions. The author certificate is replaced only with `--rotate-author`, because Samsung TVs accept updates only from the same author.
- **Verified packages.** Releases come from GitHub over HTTPS and must match their SHA-256 checksum. Each signed package is checked again before it is sent to the TV. This proves the package is intact, not that Samsung’s firmware trusts the certificate.
- **Local wizard.** Standalone mode accepts only this computer. In Home Assistant it accepts only Ingress.
- **`--bootstrap`** puts a hash of a one-time secret into the signed package. It expires after ten minutes. The secret itself is shown once and never saved. The wizard has no option for it.

[Privacy policy](../../docs/PRIVACY.md#samsung-tizen-and-lg-webos-installers-preview)

---

## Architecture & Offline Verification

```text
tizen/installer/
├── Herald.TizenInstaller.sln       # Unified .NET 8 solution (8 projects, 0 NuGets)
├── build.sh                        # Full offline build + .NET tests + HA add-on + Apps2Samsung checks
│                                   #   (--release-binaries: single-file linux-x64/osx-arm64/win-x64 apps)
├── Dockerfile & docker-compose.yml # Multi-stage container (`standalone` default + `--target ha-addon`)
├── sdb/ & sdb.tests/               # Pure-C# SDB TCP :26101 client, SSDP/mDNS discovery & readiness
├── cert/ & cert.tests/             # Samsung OAuth2, VD CA fetcher, ASN.1 CSR/PKCS#12 profile store
├── signing/ & signing.tests/       # TPK/WGT inspector, W3C/Tizen XMLDSIG signer/verifier, Release client
├── app/ & app.tests/               # CLI router, InstallerWorkflow, dual-mode WebWizardServer & wwwroot
├── ha-addon/                       # Home Assistant App/Add-on source (Ingress 8099, amd64 + aarch64);
│                                   #   ../../herald_tizen_installer/ is its byte-identical public copy
└── apps2samsung/                   # Community catalog manifest + Format v1 signed repo generator/validator
```

Run the full offline verification suite:

```bash
bash tizen/installer/build.sh
```
