# Changelog

## 0.1.7

- Prefer Samsung's `binary/cert-add-on_*.zip` CA bundle fallback before other archive paths.
- Consolidate certificate signature verification, XML canonicalization and URL allowlist checks across the installer and add-on.
- Desktop release binaries (`0.1.7`) now include `cert capture` and the browser developer tools paste formats added in `0.1.6`.

## 0.1.6

- Accept Samsung sign-in responses pasted from browser developer tools (`Copy as cURL`, `Copy as fetch`, PowerShell, raw POST body, or Form Data lines) and show a clear error if only the bare `http://localhost:4794/signin/callback` URL is pasted.
- Add `herald-tizen-installer cert capture` for capturing the Samsung sign-in response in any browser and copying it into Gladys or Home Assistant.
- Allow best-effort loopback capture on `127.0.0.1:4794` in Home Assistant Ingress mode and update the remote sign-in steps.

## 0.1.5

- Ask before replacing an expired author certificate. A new one can require a reinstall, which removes Herald’s pairings and settings from the TV.
- Keep automatic updates working when a TV gets a new address, or an address that another TV had before.
- Start with the default options if the saved options are damaged.
