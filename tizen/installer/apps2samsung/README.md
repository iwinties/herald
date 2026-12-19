# Herald for Samsung Tizen — Apps2Samsung & TV-Store Publishing

This directory contains clean-room, stdlib-only tooling for distributing Herald's unsigned Samsung Tizen `.tpk` through both:

1. The official **`Apps2Samsung/tizen-community-packages`** catalog (`iwinties__herald.json`), and
2. A self-hosted **Apps2Samsung Independent Repository (Format v1)** at `https://herald.tbrkr.co/tizen/repository.json.signed` for immediate installs in Apps2Samsung and on-TV TV-Store.

Apps2Samsung and TV-Store re-sign the unsigned `.tpk` locally with each user's own Samsung certificate before installing it onto their TV, so Herald always publishes unsigned `.tpk` artifacts with SHA-256 digests.

## Files

- `iwinties__herald.json` — Package manifest conforming to `Apps2Samsung/tizen-community-packages`'s `packages.schema.json`.
- `generate_repo.py` — Format v1 repository key generator (`keygen`), manifest builder/signer (`build`), and independent verifier (`verify`) using Python 3 stdlib + `openssl` CLI only.
- `validate_apps2samsung.py` — Offline validator checking `iwinties__herald.json` and end-to-end Format v1 signing/verification (including tamper, weak-key, expiry, and URL negative tests).

## Prerequisites

- Python 3.9+ (stdlib only, no `pip` packages)
- `openssl` CLI on `PATH`

---

## 1. Publishing to the Official `Apps2Samsung/tizen-community-packages` Catalog

### Step 1: Build and version the unsigned `.tpk`

Build the verified unsigned Tizen package (`co.tbrkr.herald`, `api-version="9.0"`):

```bash
bash tizen/receiver/build.sh
```

Copy `out/tizen/HeraldReceiver-unsigned.tpk` to a versioned release filename and generate its SHA-256 sidecar (replace `<version>` with the release version, e.g. `0.3.0`):

```bash
VERSION=0.3.0
cp out/tizen/HeraldReceiver-unsigned.tpk "HeraldReceiver-${VERSION}-unsigned.tpk"
sha256sum "HeraldReceiver-${VERSION}-unsigned.tpk" > "HeraldReceiver-${VERSION}-unsigned.tpk.sha256"
```

### Step 2: Attach assets to a public `iwinties/herald` GitHub Release

Attach **both** files to the published (non-draft) GitHub Release on `iwinties/herald`:

- `HeraldReceiver-<version>-unsigned.tpk`
- `HeraldReceiver-<version>-unsigned.tpk.sha256`

### Step 3: Validate the catalog manifest locally

```bash
python3 -m json.tool tizen/installer/apps2samsung/iwinties__herald.json >/dev/null
python3 tizen/installer/apps2samsung/validate_apps2samsung.py
```

### Step 4: Open the PR to `Apps2Samsung/tizen-community-packages`

Fork `Apps2Samsung/tizen-community-packages`, copy `tizen/installer/apps2samsung/iwinties__herald.json` to `packages/iwinties__herald.json`, and open a Pull Request.

Key manifest settings in `iwinties__herald.json`:

| Field | Value | Reason |
|-------|-------|--------|
| `category` | `"home"` | Official catalog category for smart-home dashboards/ambient overlays |
| `source` | `"release"` | Pulls prebuilt unsigned `.tpk` from `iwinties/herald` GitHub Releases |
| `branch` | `"main"` | Required by `packages.schema.json` when `source` is `"release"` |
| `cert_level` | `"public"` | Herald uses only Samsung Public privileges |
| `flags` | `["closed-source"]` | Source for the Tizen binary is not in the public `iwinties/herald` mirror |
| `assets[0]` | `match: "^HeraldReceiver-v?[0-9]+\\.[0-9]+\\.[0-9]+-unsigned[.]tpk$"`, `output_name: "Herald.tpk"` | Selects the versioned API 9.0 unsigned `.tpk` while ignoring `-tizen40-` and `.sha256` assets |

---

## 2. Publishing a Self-Hosted Signed Repository (`https://herald.tbrkr.co/tizen/`)

An independent repository lets users install and update Herald immediately in Apps2Samsung and TV-Store without waiting for upstream catalog sync.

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
python3 tizen/installer/apps2samsung/generate_repo.py build \
  --tpk "HeraldReceiver-${VERSION}-unsigned.tpk" \
  --tag "v${VERSION}" \
  --download-url "https://github.com/iwinties/herald/releases/download/v${VERSION}/HeraldReceiver-${VERSION}-unsigned.tpk" \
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

- `https://herald.tbrkr.co/tizen/repository.json.signed`
- `https://herald.tbrkr.co/tizen/repository.pem`
- `https://herald.tbrkr.co/tizen/repository.json`

Users add `https://herald.tbrkr.co/tizen/repository.json.signed` in **Apps2Samsung**, confirm the repository name, domain (`herald.tbrkr.co`), maintainer, and **64-hex SPKI fingerprint**, and can then sync the source to **TV-Store** on the TV.

---

## 3. 7-Day `generatedAt` Freshness & Re-Signing Cadence

Apps2Samsung and TV-Store enforce strict replay and staleness checks on `generatedAt`:

- **`expired` (> 7 days old):** Any signed manifest older than 7 days is rejected.
- **`future` (> 1 hour ahead):** Timestamps more than 1 hour ahead of client UTC time are rejected.
- **`rollback`:** Clients reject any manifest whose `generatedAt` is older than the last manifest they accepted from `co.tbrkr.herald.tizen`.

Because of the 7-day ceiling, **re-sign and republish at least once every 7 days even when no new Herald release has shipped**.

Recommended automation:

1. Run a **daily scheduled CI job** (cron `0 6 * * *`) using the pinned signing private key from CI secrets.
2. Re-run `generate_repo.py build` against the latest verified `HeraldReceiver-<version>-unsigned.tpk` (with `--published-at` preserved from the release date so only `generatedAt` advances).
3. Run `generate_repo.py verify --expected-fingerprint <pinned-64hex>` as a deploy gate.
4. Upload the refreshed `repository.json.signed`, `repository.json`, and unchanged `repository.pem` to `https://herald.tbrkr.co/tizen/`.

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
