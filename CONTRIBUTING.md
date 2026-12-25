# Build from source

Install Docker, then run both checks from the repository root.

```sh
tools/build.sh       # Android tests and APK build
tests/ha/run.sh      # Offline Home Assistant tests
```

The build writes these to `out/`:

- **Standard:** `herald.apk`, and `herald.aab` for Google Play
- **Remote shortcut:** `herald-remote-shortcut.apk`, with optional Accessibility, Usage Access and Notification Access
- **Herald Remote Keys add-on:** `herald-remote-keys.apk` and `herald-remote-keys.aab`

For everyday use, download the [official APK](https://github.com/iwinties/herald/releases/latest). [Install with ADB](docs/SETUP.md#install-with-adb)

The offline icon catalog uses `@mdi/font` 7.4.47. To rebuild it, run `npm pack @mdi/font@7.4.47` outside the checkout and pass the resulting archive to `python3 tools/import_mdi.py /path/to/mdi-font-7.4.47.tgz`. The importer verifies the archive checksum. The build checks the font and license in both Android package formats.

[Report a bug or request a feature](https://github.com/iwinties/herald/issues/new/choose).
