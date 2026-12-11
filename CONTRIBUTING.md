# Build from source

From a checkout with Docker installed, run the following commands.

```sh
tools/build.sh       # Android tests and APK build
tests/ha/run.sh      # Offline Home Assistant tests
```

The build writes the standard app to `out/herald.apk` and the edition with the optional Accessibility, Usage Access, and Notification Access declarations to `out/herald-remote-shortcut.apk`. The Android App Bundle uses the standard edition. For installation on a TV you use every day, download the [official APK](https://github.com/iwinties/herald/releases/latest). [Install with ADB](docs/SETUP.md#install-with-adb)

The offline icon catalog is pinned to `@mdi/font` 7.4.47. To regenerate it, run `npm pack @mdi/font@7.4.47` outside the checkout and pass the resulting archive to `python3 tools/import_mdi.py /path/to/mdi-font-7.4.47.tgz`. The importer verifies the archive checksum. The build checks the font and license in both Android package formats.

Bug reports and feature requests are welcome through the [issue templates](https://github.com/iwinties/herald/issues/new/choose).
