# Herald Samsung Tizen Sideload Installer

Clean-room, Apache-2.0, zero-third-party-NuGet `.NET 8` installer for sideloading and updating **Herald** on Samsung Tizen 4.0+ TVs (Tizen 4.0–8.x ElmSharp and Tizen 9.0+ NUI): **inside Home Assistant** (as an App/Add-on with Ingress Web UI), **outside Home Assistant** (single-file desktop app, standalone CLI, local Web Wizard, or Docker), and through **Apps2Samsung & TV-Store**.

No Tizen Studio, Java, external `sdb` binary, or third-party NuGet packages are required.

---

## One-Time Samsung TV Prerequisite (Developer Mode)

Samsung requires Developer Mode to be turned on once per TV via the remote:

1. Press **Home** on your Samsung remote and open **Apps**.
2. Enter **`1`, `2`, `3`, `4`, `5`** on the remote number pad (on Smart Remotes without number keys, press the **123** button first).
3. Toggle **Developer Mode** to **ON**.
4. Enter **Host PC IP** = the LAN IP of the machine running this installer (your Home Assistant host IP when using the HA Add-on, or your desktop/Docker host IP when running standalone). The installer automatically detects and displays the exact IP to enter.
5. **Cold-reboot the TV:** hold the remote **Power** button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds). A quick standby toggle does not start SDB (`TCP :26101`).

> **Original signing identity and in-place upgrades.** Each free Samsung Account can mint a Distributor certificate covering up to **50 TVs** (1-year validity). When you add another TV later, this installer reuses your existing `author.p12` untouched so in-place upgrades keep the same Author certificate and avoid `[118, -22]` Author certificate mismatches. Update in place with your original Author certificate profile to keep the TV's original Free limits, settings and pairings. Export a `.zip` backup of your certificate profile in Step 2 (or with `cert export`) so you can reuse the same Author certificate on another machine. Removing Herald with **Uninstall Herald**, `uninstall`, or the opt-in author-mismatch reinstall option (`--reinstall-on-mismatch`) can erase the TV's original Free limits, settings and pairings. Both the reinstall checkbox and CLI mismatch flag stay off by default, and canceling removal leaves the existing installation intact.

---

## 1. With Home Assistant (App / Add-on with Ingress)

The Home Assistant Add-on under [`ha-addon/`](ha-addon/) runs directly on your Home Assistant host with `host_network: true` (required for SSDP/mDNS discovery and SDB) and opens inside the Home Assistant sidebar via **Ingress** (`ingress_port: 8099`). The LG webOS installer add-on listens on `8098`, so both add-ons can run on the same Home Assistant host.

### Setup & Workflow

1. **Add the Herald Add-ons repository:** in Home Assistant open **Settings → Add-ons → Add-on Store → ⋮ → Repositories** and add `https://github.com/iwinties/herald`. The repository root holds `repository.yaml` and the `herald_tizen_installer/` add-on (a byte-identical copy of [`ha-addon/herald_tizen_installer/`](ha-addon/herald_tizen_installer/)).
2. **Install the add-on** (slug `herald_tizen_installer`, `amd64` + `aarch64`, prebuilt `ghcr.io/iwinties/herald-tizen-installer-{arch}` image configured in `config.yaml`) and start it (`boot: auto` by default). After upgrading, check **Start on boot** and leave it running. To build the HA add-on image locally from source, run `docker build --target ha-addon -t herald-tizen-installer-addon tizen/installer`.
3. Click **Open Web UI** (or **Herald Tizen** in the Home Assistant sidebar). The top bar shows your Home Assistant host's LAN IP; enter that IP as **Host PC IP** in TV Developer Mode.
4. **Step 1: Discover TV.** Click **Scan LAN for Samsung TVs** (or type the TV IP and click **Check TV**). The wizard probes `:8001/api/v2/`, SDB `:26101`, and Herald `:7979/v1/info` and shows exact remote-control steps if Developer Mode is off, Host IP mismatches, or a cold reboot is needed.
5. **Step 2: Samsung Developer Certificate (Remote-Browser OAuth).**
   - Because Samsung's OAuth `redirect_uri` is pinned to `http://localhost:4794/signin/callback`, remote browsers accessing Home Assistant cannot reach `127.0.0.1:4794` on the HA host.
   - Click **Sign in with Samsung Account** to open Samsung's sign-in page in a new tab. After signing in, your browser redirects to `http://localhost:4794/signin/callback?...` (it may display "unable to connect"; that is expected).
   - Copy the full URL from your browser's address bar and paste it into Step 2, then click **Provision Certificate**.
   - Click **Download Backup (`.zip`)** to save a portable copy of your Author + Distributor certificate profile.
6. **Step 3: 1-Click Install / Update.** Click **Install / Update Latest Release** (or choose a local unsigned `.tpk`). The add-on probes the TV's Tizen version over SDB and automatically selects the right package (`HeraldReceiver-*-tizen40-unsigned.tpk` for Tizen 4.0–8.x, or the primary API 9.0 `.tpk` for Tizen 9.0+), verifies the release SHA-256 checksum, signs the `.tpk` locally, independently verifies the XMLDSIG signatures and TV DUID coverage, uploads `device-profile.xml` automatically on Tizen `< 5.0` TVs, pushes over SDB, installs, cleans up the remote temp file, and launches Herald.
7. **Step 4: Pair with Home Assistant.** Confirm Herald's verified TLS SHA-256 fingerprint in Step 4, then accept the auto-discovered `_herald._tcp.local` TV under **Settings → Devices & Services → Herald** (or add the Herald integration manually using the TV IP). On an unpaired TV, you can optionally enable **Headless bootstrap pairing** in Step 3 so the wizard displays a one-time `hb_…` secret once after install that you can paste into Home Assistant's **Pairing secret** field without standing in front of the TV.

---

## Automatic TV updates

**Automatic TV updates are on by default in installer 0.1.1 and later.** Leave the installer running to check for newer compatible TV packages daily, including **published prereleases**. You can close the browser tab. The installer can pick up existing installations automatically. It never installs Herald on a TV for the first time.

Keep Developer Mode enabled and Herald running on the TV. The installer uses local discovery to match running Herald receivers with saved Samsung signing profiles. It needs one valid profile for the TV identifier. If the TV cannot be discovered or several profiles match, select the TV and the right profile in the wizard, then choose **Enable for selected TV**. Renew expired certificates manually.

For manual updates, clear **Keep Herald updated daily** in step 3 or choose **Turn off** beside the TV under **Automatic TV updates**. The installer remembers this choice even if the TV is offline or the installer restarts. A local package, a custom repository or a pinned release in the wizard also pauses automatic updates. To resume, select the TV and choose **Enable for selected TV**.

Checks begin about a minute after startup. The installer retries unavailable TVs after an hour. Choose **Refresh status** for the last result and next check. The installer verifies TV identity, version, compatibility and the package checksum. Updates may interrupt Herald without bringing it to the foreground. You may need to reopen it. An installation already sent to the TV may finish. Automatic updates always use the in-place update path with your saved Author certificate profile and leave the existing TV app intact if an Author certificate mismatch occurs.

Both Home Assistant installer apps default to **Start on boot**. If you upgraded an existing app, check that it is running and that **Start on boot** is enabled. HACS updates the Home Assistant integration separately.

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

- In standalone desktop mode, Step 2 automatically listens on **`http://127.0.0.1:4794/signin/callback`** and captures the Samsung OAuth callback with zero URL copy-pasting (manual paste remains available as a fallback).
- After Step 3 installs and launches Herald, Step 4 displays Herald's verified TLS SHA-256 fingerprint and guides you to pair with **Herald TV Companion** (iOS/Android) by scanning the QR code shown on your TV.

### Option C: Standalone CLI (Scriptable / Headless)

```bash
# 1. Discover Samsung TVs on LAN and check Developer Mode readiness
herald-tizen-installer scan
herald-tizen-installer status --tv 192.0.2.50

# 2. Mint (or expand up to 50 TVs) your local Samsung certificate profile
herald-tizen-installer cert login --tv 192.0.2.50 --profile default --author-name Herald
# Or headless/remote with a pasted callback URL:
herald-tizen-installer cert login --tv 192.0.2.50 --manual-callback "http://localhost:4794/signin/callback?..."

# 3. Backup or restore certificate profiles
herald-tizen-installer cert export --profile default --out ./herald-tizen-cert-default.zip
herald-tizen-installer cert import --file ./herald-tizen-cert-default.zip

# 4. Install latest SHA-256 verified release (or a local unsigned .tpk)
herald-tizen-installer install --tv 192.0.2.50
herald-tizen-installer install --tv 192.0.2.50 --tpk ./HeraldReceiver-0.4.0-unsigned.tpk
# Optional: provision a one-time headless bootstrap secret (for unpaired TVs, expires in 10 min)
herald-tizen-installer install --tv 192.0.2.50 --bootstrap --bootstrap-client "Home Assistant"

# 5. Update, sign offline, launch, or uninstall
herald-tizen-installer update --tv 192.0.2.50
herald-tizen-installer sign ./HeraldReceiver-0.4.0-unsigned.tpk -o ./HeraldReceiver-signed.tpk --duid <DUID>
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

Users who already manage Samsung sideloaded apps with **Apps2Samsung** (and on-TV **TV-Store**) can install and update Herald without running Herald's installer:

- **Official Community Catalog PR (`apps2samsung/iwinties__herald.json`):** Ready-to-submit `Apps2Samsung/tizen-community-packages` package manifest (`category: "home"`, `source: "release"`, `cert_level: "public"`, `flags: ["closed-source"]`, matching `^HeraldReceiver-.*-unsigned[.]tpk$`).
- **Self-Hosted Signed Repository (`apps2samsung/generate_repo.py`):** Zero-pip Python 3 + `openssl` CLI implementing Apps2Samsung Independent Repository Format v1 (`keygen` with RSA `>= 3072`-bit enforcement, `build`, `verify`) for hosting `https://herald.tbrkr.co/tizen/repository.json.signed` + `repository.pem` + `repository.json`.
- **7-Day Freshness Cadence:** Apps2Samsung/TV-Store reject manifests whose `generatedAt` is older than 7 days (`expired`), more than 1 hour ahead (`future`), or older than the previously accepted timestamp (`rollback`). Re-sign on a daily schedule even between releases.

See [`apps2samsung/README.md`](apps2samsung/README.md) for full maintainer publishing instructions.

---

## 4. Security & Privacy Guarantees

- **Zero third-party dependencies:** All `.NET 8` assemblies (`sdb`, `cert`, `signing`, `app`) use only the `.NET 8` BCL (`0` NuGet `<PackageReference>` items); the embedded Web Wizard serves zero external CDNs or fonts; Apps2Samsung repo tooling uses only Python 3 stdlib + `openssl`.
- **No OAuth token persistence:** Samsung OAuth `access_token` values are kept strictly in memory with flow-scoped, single-use, expiring (`expires_in`) state during certificate minting, cleared immediately after provisioning, redacted from `ToString()` and error messages, and never written to disk or API responses.
- **Restricted local storage & identity preservation:** Certificate profiles (`author.p12`, `distributor.p12`, `keystore.key`, `profile.json`) are stored under `<dataDir>/profiles/<name>/` with `0700` directory / `0600` file permissions on Unix, serialized with per-profile cross-process locks, and validated for certificate roles, issuer chains, and SAN coverage on save/import/export. `author.p12` is preserved independently even if `distributor.p12` is missing; replacing an existing author identity requires explicit `--rotate-author`.
- **Strict verification before install:** GitHub Releases are restricted to HTTPS allowlisted GitHub hosts across redirects and fail closed on SHA-256 mismatch (local `--tpk --sha256` installs also verify an immutable snapshot before signing). Every signed `.tpk`/`.wgt` is staged to a sibling temporary file and independently verified by `TizenSignatureVerifier` (all entry digests, prefix-preserving W3C C14N 1.0/1.1 & Exc-C14N digests, RSA-SHA256 / RSA-SHA512 signatures, embedded certificate chain consistency with `DigitalSignature` / `KeyCertSign` KeyUsage checks, rejection of extra signature files, and target TV DUID SAN presence) before replacing the target file or pushing over SDB. Note that offline verification checks embedded-chain consistency (`samsungRootTrustVerified: false`), not Samsung TV firmware root-trust anchoring.
- **Web Wizard hardening:** Standalone mode enforces loopback-only binding and loopback-only peer IPs; Home Assistant `--ingress` mode rejects any client IP outside the Supervisor proxy allowlist (`172.30.32.2` / loopback) with HTTP `403`; all `POST` endpoints (including certificate backup export, `POST /api/certs/export`) enforce `X-Herald-Wizard: 1` against cross-site form CSRF; upload sizes are strictly bounded (`2 MiB` cert backups, `128 MiB` packages), and overlapping installs against the same TV return HTTP `409`.
- **Hash-only headless bootstrap (`--bootstrap`):** When headless first-run pairing is enabled, the installer generates a 256-bit `hb_…` secret locally and embeds **only** its one-way `SHA-256("bootstrap\0" + secret)` digest, a 32-hex nonce, and a bounded 10-minute expiry inside `res/bootstrap.json` before computing `author-signature.xml` and `signature1.xml` (so Samsung XMLDSIG binds the manifest to your certificate and TV DUID). The plaintext secret never enters the signed `.tpk`, SDB stream, TV storage, or install progress events; in the Web Wizard it is held in a memory-only one-time slot wiped immediately upon first read (or after 10 minutes), and the receiver rejects bootstrap redemption (`409 already paired`) whenever any client is already paired.
- **No sideloading in iOS App Store apps:** SDB/TPK sideloading stays exclusively in this desktop/Docker/HA installer and never enters the App Store `Herald TV Companion` app.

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
