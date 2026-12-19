# Herald Tizen Installer

Home Assistant App/Add-on for discovering Samsung Tizen TVs on your LAN, minting Samsung Author & Distributor certificates (covering up to 50 TVs), signing Herald `.tpk` packages with pure-.NET XMLDSIG, and sideloading or updating Herald over SDB (`TCP :26101`) right from the Home Assistant sidebar via Ingress.

- **Zero external dependencies:** Self-contained .NET 8 SDB client, XMLDSIG signer/verifier, and zero-CDN Ingress Web Wizard.
- **Preserves upgrades:** Reuses your `author.p12` untouched when expanding to additional Samsung TVs, and supports `.zip` certificate backup/restore.
- **Automatic TV updates** are on by default for eligible new and existing TVs. Keep the installer running for daily updates, including published prereleases. Choose **Turn off** for any TV you want to update manually.

See [DOCS.md](DOCS.md) for full setup and troubleshooting instructions.
