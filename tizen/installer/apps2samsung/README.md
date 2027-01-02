# Herald in Apps2Samsung

Herald is in the [Apps2Samsung community catalog](https://github.com/Apps2Samsung/tizen-community-packages), so you can install and update it without Herald’s own installer. The TV app is in Preview.

## Install Herald with Apps2Samsung

You’ll need a Samsung TV with Tizen 4.0 or later (2018+), a free Samsung account and [Apps2Samsung](https://github.com/Apps2Samsung/Apps2Samsung#get-it) on a computer or phone in the same network.

1. [Turn on Developer Mode](../README.md#one-time-samsung-tv-prerequisite-developer-mode) on the TV. Set **Host PC IP** to the address of the computer or phone that runs Apps2Samsung, then restart the TV as described there.
2. Open Apps2Samsung, choose your TV and find **Herald** in the catalog.
3. Pick the file for your TV: **Tizen 9+**, or **Tizen 4-8** for older versions.
4. Choose **Install**. The first time, sign in to Samsung to create your certificate. Export a backup of it from Apps2Samsung.
5. Open Herald on the TV, then [pair your phone](../../../docs/COMPANION.md#pair-a-phone) or [set up Home Assistant](../../../docs/HOME_ASSISTANT.md#install).

**Updates.** The catalog picks up new Herald releases by itself, usually within a few hours. Update Herald in Apps2Samsung, or in [TV-Store](https://github.com/Apps2Samsung/TV-Store) on the TV if you use it.

**Already using Herald’s Samsung installer?** Keep using it. A Samsung TV accepts an update only from the same author certificate. Uninstalling Herald to switch tools can erase its settings, pairings and [original Free limits](../../../docs/SETUP.md#keeping-your-free-limits).

Herald doesn’t run a repository of its own, so there is no Herald address to add under your sources in Apps2Samsung or TV-Store.

---

## For maintainers

The rest of this page covers the catalog entry and the tools in this folder. They use the Python 3 standard library and `openssl` only.

Apps2Samsung and TV-Store sign the package with each user’s own Samsung certificate before they install it, so Herald always publishes unsigned `.tpk` files with SHA-256 checksums.

## Files

- `iwinties__herald.json` — Package manifest conforming to `Apps2Samsung/tizen-community-packages`'s `packages.schema.json`.
- `generate_repo.py` — Format v1 repository key generator (`keygen`), manifest builder/signer (`build`), and independent verifier (`verify`) using Python 3 stdlib + `openssl` CLI only.
- `validate_apps2samsung.py` — Offline validator checking `iwinties__herald.json` and end-to-end Format v1 signing/verification (including tamper, weak-key, expiry, and URL negative tests).

## Prerequisites

- Python 3.9+ (stdlib only, no `pip` packages)
- `openssl` CLI on `PATH`

---

## 1. The Catalog Entry in `Apps2Samsung/tizen-community-packages`

Herald was added in [pull request 473](https://github.com/Apps2Samsung/tizen-community-packages/pull/473). The catalog reads the packages from each new `iwinties/herald` release, so a release needs no pull request. Open one only to change the entry itself.

### Step 1: Prepare both Samsung packages

Use the normal release build. It produces separate unsigned packages for Tizen 9+ and Tizen 4 through 8. The catalog only needs the public release assets. Keep the receiver source and signing material private.

### Step 2: Check the release assets

Check the following names in the same published GitHub release. Replace `VERSION` with the Samsung receiver version. Each pattern must select a single package and skip all checksum files.

- HeraldReceiver-VERSION-unsigned.tpk for Tizen 9+
- HeraldReceiver-VERSION-tizen40-unsigned.tpk for Tizen 4 through 8

### Step 3: Validate the catalog manifest locally

```bash
python3 -m json.tool tizen/installer/apps2samsung/iwinties__herald.json >/dev/null
python3 tizen/installer/apps2samsung/validate_apps2samsung.py
```

### Step 4: Change the catalog entry

Fork `Apps2Samsung/tizen-community-packages`, copy `tizen/installer/apps2samsung/iwinties__herald.json` over `packages/iwinties__herald.json`, and open a Pull Request.

Key manifest settings in `iwinties__herald.json`:

| Field | Value | Reason |
|-------|-------|--------|
| `category` | `"home"` | Official catalog category for smart-home dashboards/ambient overlays |
| `source` | `"release"` | Pulls prebuilt unsigned `.tpk` from `iwinties/herald` GitHub Releases |
| `branch` | `"main"` | Required by `packages.schema.json` when `source` is `"release"` |
| `cert_level` | `"public"` | Herald uses only Samsung Public privileges |
| flags | closed-source, freemium | Receiver source is private. Core alerts and live cameras are free. TV Pro is optional. |
| assets | Tizen 9+ and Tizen 4-8 | Two separate choices in one catalog entry. Only install the variant for your TV. |

The independent repository below is a separate, unused distribution path. The catalog does not depend on it.

---

## 2. Hosting Your Own Signed Repository (Optional)

**Herald does not publish one.** Use these steps only to host a repository yourself, for example for your own build. An Apps2Samsung Independent Repository (Format v1) installs and updates apps in Apps2Samsung and TV-Store without waiting for the catalog. Replace `<your-host>` in every address below.

### Step 1: Generate the repository signing keypair (one-time)

Format v1 requires **RSA >= 3072 bits** (4096-bit default) because TV-Store's on-TV Node 4.4.3 runtime verifies `RSASSA-PKCS1-v1_5` with SHA-256 and cannot verify Ed25519 or ECDSA keys.

```bash
python3 tizen/installer/apps2samsung/generate_repo.py keygen \
  --out-key /secure/path/herald-a2s-private.pem \
  --out-pub /secure/path/repository.pem \
  --bits 4096
```

- `generate_repo.py keygen` creates the private key with mode `0600` and prints the **64-character lowercase hex DER SPKI SHA-256 fingerprint** to stdout.
- Store the private key **outside Git** (e.g. encrypted vault or CI secret). Never commit private keys to any repository.
- Record the printed SPKI fingerprint — publish it alongside the repository URL so users can verify it when adding the source.

### Step 2: Build and sign the Format v1 repository files

```bash
VERSION=0.6.8  # The Samsung receiver version you publish
RELEASE_TAG="v<Herald release version>"
python3 tizen/installer/apps2samsung/generate_repo.py build \
  --tpk "HeraldReceiver-${VERSION}-unsigned.tpk" \
  --tag "${RELEASE_TAG}" \
  --download-url "https://github.com/iwinties/herald/releases/download/${RELEASE_TAG}/HeraldReceiver-${VERSION}-unsigned.tpk" \
  --out-dir /tmp/herald-tizen-repo \
  --key /secure/path/herald-a2s-private.pem \
  --repo-id co.tbrkr.herald.tizen
```

`build` inspects `tizen-manifest.xml` inside the `.tpk` (`package`, `version`, `api-version`, `appid`), computes the exact byte size and `sha256:<64hex>` digest, signs the exact UTF-8 JSON payload bytes with `openssl dgst -sha256 -sign`, writes all three files into `--out-dir`, and self-verifies before exiting `0`:

- `repository.json.signed` — `<base64 RSA-SHA256 signature>\n<exact repository.json UTF-8 bytes>` (the URL clients fetch)
- `repository.pem` — SPKI public key (must be served from the same directory)
- `repository.json` — human-readable unsigned manifest

### Step 3: Verify independently before deploying

```bash
python3 tizen/installer/apps2samsung/generate_repo.py verify \
  --signed /tmp/herald-tizen-repo/repository.json.signed \
  --pub /tmp/herald-tizen-repo/repository.pem \
  --max-age-days 7
```

`verify` checks file size (`<= 8 MiB`), signature line (`<= 4096` bytes), RSA key strength (`>= 3072` bits), cryptographic RSASSA-PKCS1-v1_5 SHA-256 signature, Format v1 schema & HTTPS URL rules, and `generatedAt` freshness, then prints the 64-hex SPKI fingerprint on success.

### Step 4: Publish over HTTPS

Deploy the three files side by side over HTTPS with a valid TLS certificate:

- `https://<your-host>/tizen/repository.json.signed`
- `https://<your-host>/tizen/repository.pem`
- `https://<your-host>/tizen/repository.json`

Users then add your `repository.json.signed` address in **Apps2Samsung**, confirm the repository name, domain, maintainer, and **64-hex SPKI fingerprint**, and can sync the source to **TV-Store** on the TV.

---

## 3. 7-Day `generatedAt` Freshness & Re-Signing Cadence

Apps2Samsung and TV-Store enforce strict replay and staleness checks on `generatedAt`:

- **`expired` (> 7 days old):** Any signed manifest older than 7 days is rejected.
- **`future` (> 1 hour ahead):** Timestamps more than 1 hour ahead of client UTC time are rejected.
- **`rollback`:** Clients reject any manifest whose `generatedAt` is older than the last manifest they accepted from `co.tbrkr.herald.tizen`.

Because of the 7-day ceiling, whoever hosts a repository must **re-sign and republish at least once every 7 days even when no new Herald release has shipped**.

Recommended automation:

1. Run a **daily scheduled CI job** (cron `0 6 * * *`) using the pinned signing private key from CI secrets.
2. Re-run `generate_repo.py build` against the latest verified `HeraldReceiver-VERSION-unsigned.tpk` (with `--published-at` preserved from the release date so only `generatedAt` advances).
3. Run `generate_repo.py verify --expected-fingerprint <pinned-64hex>` as a deploy gate.
4. Upload the refreshed `repository.json.signed`, `repository.json`, and unchanged `repository.pem` to `https://<your-host>/tizen/`.

### Stability & Key Rotation Rules

- **Never change `repository.id` (`co.tbrkr.herald.tizen`)** — clients pin installations to it.
- **Keep `repository.pem` stable** — rotating the RSA key pauses updates on every existing Apps2Samsung and TV-Store client until the user manually approves the new fingerprint.

---

## Verification

Run the offline validation suite anytime after edits:

```bash
python3 tizen/installer/apps2samsung/validate_apps2samsung.py
python3 -m json.tool tizen/installer/apps2samsung/iwinties__herald.json >/dev/null
```
