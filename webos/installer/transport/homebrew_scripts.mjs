/**
 * Canonical Herald LG webOS identifiers and rooted `webosbrew` Homebrew Channel
 * helper constants / POSIX `/bin/sh` init.d boot persistence script.
 *
 * Self-contained inside `webos/installer/` so Docker and Home Assistant Add-on
 * builds need no external files from `webos/receiver/`.
 *
 * Zero third-party dependencies — Node.js built-ins only (`>= 20`).
 */

import { readFileSync } from "node:fs";

export const HERALD_APP_ID = "co.tbrkr.herald";
export const HERALD_SERVICE_ID = "co.tbrkr.herald.service";
export const WEBOSBREW_ELEVATE_BIN =
  "/media/developer/apps/usr/palm/services/org.webosbrew.hbchannel.service/elevate-service";
export const WEBOSBREW_INITD_PATH = "/var/lib/webosbrew/init.d/herald-receiver";

// This file is also the manual install artifact. Keep it in the standalone Docker context.
export const INITD_HERALD_RECEIVER_SCRIPT = readFileSync(
  new URL("./init.d-herald-receiver", import.meta.url), "utf8",
).replaceAll("\r\n", "\n");
