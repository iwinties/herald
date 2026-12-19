# Herald Tizen Installer

Home Assistant App/Add-on for discovering Samsung Tizen TVs on your LAN, minting Samsung Author & Distributor certificates (covering up to 50 TVs), signing Herald `.tpk` packages with pure-.NET XMLDSIG, and sideloading or updating Herald over SDB (`TCP :26101`) right from the Home Assistant sidebar via Ingress.

- **Zero external dependencies:** Self-contained .NET 8 SDB client, XMLDSIG signer/verifier, and zero-CDN Ingress Web Wizard.
- **Preserves upgrades:** Reuses your `author.p12` untouched when expanding to additional Samsung TVs, and supports `.zip` certificate backup/restore.
- **Stop when idle:** Configured with `boot: manual` — start it whenever you install or update Herald on a TV, then stop it if you like.

See [DOCS.md](DOCS.md) for full setup and troubleshooting instructions.
