# Herald for LG webOS — Homebrew Channel Repository & Community Catalog

> **Want to install Herald on your LG TV?** Use [Herald’s LG installer](../../../docs/SETUP.md#lg-webos), also on [rooted TVs](../../../docs/SETUP.md#rooted-lg-tvs). Herald doesn’t publish a Homebrew Channel repository of its own, and its entry for the community catalog is still in review in [webosbrew/apps-repo#446](https://github.com/webosbrew/apps-repo/pull/446). This page is for maintainers and for people who host their own repository.

This directory contains clean-room, zero-dependency Node.js (`>= 20`) tooling for distributing Herald's LG webOS `.ipk` package (`co.tbrkr.herald`) through both:

1. A **self-hosted custom webosbrew Homebrew Channel repository** (`repo.json`, `co.tbrkr.herald.json`, `SHA256SUMS`, plus optional detached Ed25519 `.sig` files and `repo.pub.pem`), and
2. The community **`webosbrew/apps-repo`** catalog (`co.tbrkr.herald.yml`) for one-click installation from Homebrew Channel (`org.webosbrew.hbchannel`).

All tooling uses built-in Node.js modules only (`node:crypto`, `node:fs`, `node:net`, `node:zlib`, etc.) — **zero third-party `npm` packages** and **zero external `openssl`, `ar`, or `tar` CLIs**.

## Files

- `generate_repo.mjs` — Pure-Node ESM CLI (`keygen`, `build`, `verify`) that inspects `.ipk` archives safely, builds `org.webosbrew.hbchannel`-compatible `repo.json` and `co.tbrkr.herald.json` manifests, computes `SHA256SUMS`, optionally signs with Ed25519, publishes atomically with rollback, and verifies output directories offline.
- `co.tbrkr.herald.yml` — Ready-to-submit `webosbrew/apps-repo` `packages/co.tbrkr.herald.yml` package descriptor.
- `validate_homebrew_repo.mjs` — Self-contained offline validation suite covering YAML schema checks, Ed25519 `keygen`/`build`/`verify` round-trips, tamper rejections, public HTTPS URL enforcement, `.ipk` safety checks, and failed-rename atomic rollback.

## Prerequisites

- Node.js `>= 20` (no `npm install` needed).

---

## 1. Self-Hosting a Custom Homebrew Channel Repository

**Optional. Herald does not publish one.** Replace `<your-host>` below with your own domain. Hosting your own HTTPS repository lets LG webOS TVs running **Homebrew Channel** (`org.webosbrew.hbchannel`) install and update Herald immediately without waiting for upstream catalog merges.

### Step 1: Build the Herald webOS `.ipk`

Build the deterministic overlay `.ipk` package (`out/webos/co.tbrkr.herald_<version>_all.ipk`):

```bash
bash webos/receiver/build.sh
```

### Step 2: Generate an Ed25519 signing keypair (optional, recommended)

Generating an Ed25519 keypair lets release pipelines and users cryptographically verify `repo.json` and `co.tbrkr.herald.json` independently of TLS transport:

```bash
node webos/installer/homebrew-repo/generate_repo.mjs keygen \
  --out-key /secure/path/herald-webos-repo.key.pem \
  --out-pub /secure/path/repo.pub.pem
```

- The private key is created atomically with mode `0600`; the SPKI public key is created with mode `0644`.
- Store the private key **outside Git** (for example in an encrypted vault or CI secret). Never commit private keys.
- Record the 64-character lowercase hex SPKI SHA-256 fingerprint printed to stdout.
- Pass `--force` only when intentionally rotating an existing keypair.

### Step 3: Generate the repository files

Upload `co.tbrkr.herald_<version>_all.ipk` to a public HTTPS host (such as a public `iwinties/herald` GitHub Release), then run `build` (omit `--sign-key` if you do not want detached Ed25519 signatures):

```bash
VERSION=0.5.1  # The receiver version you publish
RELEASE_TAG="v<Herald release version>"
REPO_URL="https://<your-host>/webos"  # Where you will publish the files
node webos/installer/homebrew-repo/generate_repo.mjs build \
  --ipk "out/webos/co.tbrkr.herald_${VERSION}_all.ipk" \
  --ipk-url "https://github.com/iwinties/herald/releases/download/${RELEASE_TAG}/co.tbrkr.herald_${VERSION}_all.ipk" \
  --icon-url "https://raw.githubusercontent.com/iwinties/herald/main/custom_components/herald/brand/icon.png" \
  --manifest-url "${REPO_URL}/co.tbrkr.herald.json" \
  --out-dir /tmp/herald-webos-repo \
  --root-required false \
  --source-url "https://github.com/iwinties/herald" \
  --category utility \
  --pool non-free \
  --sign-key /secure/path/herald-webos-repo.key.pem
```

`build` enforces strict archive safety (`<= 64 MiB` `.ipk`, `<= 128 MiB` uncompressed, `<= 4096` tar entries, exact `debian-binary` / `control.tar.gz` / `data.tar.gz` order, zero symlinks or path traversal), enforces public HTTPS FQDN URLs (rejecting `http://`, IP literals, `localhost`, embedded credentials, and reserved non-public TLDs such as `.local`, `.lan`, `.internal`, `.home`, `.arpa`, `.localdomain`, `.invalid`, `.test`, and `.example`), stages files in a sibling directory, self-verifies before publishing, atomically renames into `--out-dir` with backup rollback on failure, and writes:

- `repo.json` — `org.webosbrew.hbchannel` / `apps.json`-compatible repository index (`paging` + `packages`).
- `co.tbrkr.herald.json` — Standalone package manifest (`id`, `title`, `version`, `type`, `iconUri`, `ipkUrl`, `ipkHash.sha256`, `ipkSize`, `rootRequired`, `sourceUrl`, `appDescription`, `shortDescription`, `fullDescription`).
- `co.tbrkr.herald.html` — Escaped Homebrew description. Host it next to the package manifest at the URL in `fullDescriptionUrl`.
- `SHA256SUMS` — Lowercase SHA-256 digests covering `repo.json`, `co.tbrkr.herald.json`, `co.tbrkr.herald.html`, and `co.tbrkr.herald_<version>_all.ipk`.
- `repo.json.sig`, `co.tbrkr.herald.json.sig`, and `repo.pub.pem` — Detached base64 Ed25519 signatures and SPKI public key (emitted when `--sign-key` is supplied).

### Step 4: Verify independently before publishing

Run `verify` as a pre-deploy gate before uploading:

```bash
node webos/installer/homebrew-repo/generate_repo.mjs verify \
  --dir /tmp/herald-webos-repo \
  --ipk "out/webos/co.tbrkr.herald_${VERSION}_all.ipk" \
  --pub /tmp/herald-webos-repo/repo.pub.pem
```

`verify` checks JSON schemas and types, asserts exact field equality between `repo.json`'s `packages[0].manifest` and `co.tbrkr.herald.json`, re-validates all public HTTPS URLs, verifies `SHA256SUMS`, recomputes the `.ipk` SHA-256 and byte size, and cryptographically verifies both Ed25519 `.sig` files (failing closed on any tamper or missing signature).

### Step 5: Publish over HTTPS and add in Homebrew Channel on your TV

1. Publish the generated files side by side on your own public HTTPS host with a valid TLS certificate:
   - `https://<your-host>/webos/repo.json`
   - `https://<your-host>/webos/co.tbrkr.herald.json`
   - `https://<your-host>/webos/co.tbrkr.herald.html`
   - `https://<your-host>/webos/SHA256SUMS`
   - `https://<your-host>/webos/repo.json.sig` (when signed)
   - `https://<your-host>/webos/co.tbrkr.herald.json.sig` (when signed)
   - `https://<your-host>/webos/repo.pub.pem` (when signed)
2. On your LG webOS TV, open **Homebrew Channel** (`org.webosbrew.hbchannel`).
3. Open **Settings** → **Repositories** → **Add Repository**.
4. Enter your repository index URL (`https://<your-host>/webos/repo.json`) and save.
5. Return to the app list, select **Herald**, and choose **Install** (or **Update**).
6. *(Optional, rooted TVs only)* If you want Herald's background service (`co.tbrkr.herald.service`) to auto-start on boot and retain elevated overlay privileges across reboots, run the installer's `elevate` flow (or invoke `elevate-service co.tbrkr.herald.service` and install `/var/lib/webosbrew/init.d/herald-receiver`).

---

## 2. Submitting to the Official `webosbrew/apps-repo` Catalog

`webosbrew/apps-repo` builds the default Homebrew Channel catalog by fetching each package's `manifestUrl` defined in `packages/<id>.yml`.

### Step 1: Generate `co.tbrkr.herald.json` for the GitHub Release

```bash
VERSION=0.5.1  # The receiver version you publish
RELEASE_TAG="v<Herald release version>"
node webos/installer/homebrew-repo/generate_repo.mjs build \
  --ipk "out/webos/co.tbrkr.herald_${VERSION}_all.ipk" \
  --ipk-url "https://github.com/iwinties/herald/releases/download/${RELEASE_TAG}/co.tbrkr.herald_${VERSION}_all.ipk" \
  --icon-url "https://raw.githubusercontent.com/iwinties/herald/main/custom_components/herald/brand/icon.png" \
  --manifest-url "https://github.com/iwinties/herald/releases/latest/download/co.tbrkr.herald.json" \
  --out-dir /tmp/herald-webos-release \
  --root-required false
```

Use the `non-free` catalog pool because the overlay receiver source is private. Installing the package alone does not configure elevation or automatic startup. The catalog manifest is a separate publication step. Before submitting a catalog entry, verify the manifest URL resolves to the correct receiver version and that its IPK URL and SHA-256 match the public overlay asset. The Herald release tag and receiver version may differ. Use the actual release tag in the download URL.

### Step 2: Attach assets to a public `iwinties/herald` GitHub Release

Upload and publish **both** required assets on the non-draft GitHub Release (`v<version>`):

- `co.tbrkr.herald_<version>_all.ipk` (plus optional `co.tbrkr.herald_<version>_all.ipk.sha256` sidecar)
- `co.tbrkr.herald.json` (from `/tmp/herald-webos-release/co.tbrkr.herald.json`)

The catalog reads the `.ipk` with Python's `tarfile` and looks for a member named exactly `control`. Tar names must not start with `./`, or its check stops with `filename 'control' not found`. Herald's builder has written plain names since the release after 0.11.8.

For Herald releases after 0.11.8, `tools/release.sh publish` creates and uploads `co.tbrkr.herald.json` with the other downloads, and `verify` checks it against the published `.ipk`. Run Step 1 by hand only for a release made without that tool.

Because `co.tbrkr.herald.yml` points `manifestUrl` to `https://github.com/iwinties/herald/releases/latest/download/co.tbrkr.herald.json`, publishing a new release with an updated `co.tbrkr.herald.json` automatically surfaces the update to `webosbrew/apps-repo` on its next catalog refresh. Every later release must carry the manifest too. Without it the `latest` link returns 404.

### Step 3: Validate locally and open the Pull Request

1. Run the offline validation suite:
   ```bash
   node --check webos/installer/homebrew-repo/generate_repo.mjs webos/installer/homebrew-repo/validate_homebrew_repo.mjs
   node webos/installer/homebrew-repo/validate_homebrew_repo.mjs
   ```
2. Fork [`webosbrew/apps-repo`](https://github.com/webosbrew/apps-repo).
3. Copy `webos/installer/homebrew-repo/co.tbrkr.herald.yml` to `packages/co.tbrkr.herald.yml` in your fork.
   - `requirements.webosRelease` limits the listing to webOS TV 22 and later. Without it the catalog tests older releases and the check fails.
   - `screenshots` link to a commit on the `herald-media` branch of `iwinties/apps-repo`. Keep that branch and fork after the pull request is merged. For new images, add a commit there and update the links.
4. Open a Pull Request referencing the published `iwinties/herald` release URL.

---

## Offline Verification

Run the syntax and full offline validation suite anytime after edits:

```bash
node --check webos/installer/homebrew-repo/generate_repo.mjs webos/installer/homebrew-repo/validate_homebrew_repo.mjs
node webos/installer/homebrew-repo/validate_homebrew_repo.mjs
```
