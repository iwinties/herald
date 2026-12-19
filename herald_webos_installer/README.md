# Herald webOS Installer

Home Assistant App/Add-on for discovering LG webOS TVs on your LAN, syncing and decrypting Developer Mode SSH keys, automatically renewing LG's 999-hour Developer Mode session timer every 24 hours, supporting rooted `webosbrew` Homebrew Channel elevation and `init.d` boot persistence, and sideloading or updating Herald `.ipk` packages right from the Home Assistant sidebar via Ingress.

- **Zero external npm dependencies:** Clean-room pure Node.js (`>= 20`) + standard OpenSSH (`ssh`/`sftp`) and zero-CDN Ingress Web Wizard.
- **Never lose sideloaded apps:** Configured with `boot: auto` so the background DevMode session renewal scheduler keeps your TV's Developer Mode timer refreshed across Home Assistant restarts.
- **Rooted Homebrew Channel ready:** One-click `elevate-service` and `/var/lib/webosbrew/init.d/herald-receiver` setup over SSH port `22`.

See [DOCS.md](DOCS.md) for full setup and troubleshooting instructions.
