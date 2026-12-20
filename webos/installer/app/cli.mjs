#!/usr/bin/env node
/**
 * Cross-platform CLI for the Herald LG webOS Sideload, DevMode & Homebrew Installer.
 *
 * Subcommands:
 *   scan, status, pair-key, enroll-root, renew-devmode, install, update, elevate, launch, uninstall, serve
 *
 * Pure Node.js (>= 20) ESM using only built-in modules; zero third-party deps.
 */

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { TvProfileStore } from "../devmode/key_store.mjs";
import {
  DevModeRenewalScheduler,
  DevModeSessionClient,
} from "../devmode/session_renewer.mjs";
import {
  HERALD_APP_ID,
  HERALD_SERVICE_ID,
} from "../transport/homebrew_scripts.mjs";
import {
  DEFAULT_RELEASE_REPO,
  HeraldWebosReleaseClient,
} from "../transport/release_client.mjs";
import {
  DEFAULT_INGRESS_PORT,
  DEFAULT_STANDALONE_PORT,
  WebWizardServer,
} from "./wizard_server.mjs";
import { InstallerWorkflow } from "./workflow.mjs";

const SUBCOMMANDS = new Set([
  "scan",
  "status",
  "pair-key",
  "enroll-root",
  "test-root",
  "renew-devmode",
  "install",
  "update",
  "elevate",
  "launch",
  "uninstall",
  "serve",
]);

const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/i;

const BOOLEAN_FLAGS = new Set([
  "json",
  "ingress",
  "no-launch",
  "elevate",
  "install-initd",
  "no-initd",
  "sync-token",
  "all",
  "bootstrap",
  "generate-key",
  "help",
]);

const VALUE_FLAGS = new Set([
  "data-dir",
  "timeout",
  "tv",
  "host",
  "passphrase",
  "tv-id",
  "name",
  "key-port",
  "key",
  "ssh-port",
  "herald-port",
  "mode",
  "ipk",
  "sha256",
  "repo",
  "tag",
  "profile",
  "service-id",
  "app-id",
  "bind",
  "port",
  "renew-interval-hours",
  "bootstrap-client",
]);

function createCliError(code, message, exitCode = 2) {
  const err = new Error(message);
  err.code = code;
  err.exitCode = exitCode;
  return err;
}

export function resolveDefaultDataDir(env = process.env, existsSyncFn = fs.existsSync) {
  if (typeof env?.HERALD_WEBOS_DATA_DIR === "string" && env.HERALD_WEBOS_DATA_DIR.trim().length > 0) {
    return env.HERALD_WEBOS_DATA_DIR.trim();
  }
  if (existsSyncFn("/data/options.json")) {
    return "/data";
  }
  return path.join(os.homedir(), ".config", "herald-webos-installer");
}

function parseIntStrict(raw, flagName, min, max) {
  const text = String(raw ?? "").trim();
  if (!/^\d+$/.test(text)) {
    throw createCliError("INVALID_ARGUMENT", `--${flagName} must be an integer (${min}..${max})`, 2);
  }
  const value = Number.parseInt(text, 10);
  if (value < min || value > max) {
    throw createCliError("INVALID_ARGUMENT", `--${flagName} must be between ${min} and ${max}`, 2);
  }
  return value;
}

/**
 * Parse CLI arguments strictly, failing closed (exitCode = 2) on bare/empty/duplicate
 * `--sha256` flags, missing option values, or unknown flags.
 *
 * @param {string[]} argv
 * @param {{ env?: NodeJS.ProcessEnv, existsSyncFn?: typeof fs.existsSync }} [options]
 */
export function parseCliArgs(argv = [], { env = process.env, existsSyncFn = fs.existsSync } = {}) {
  const args = Array.isArray(argv) ? [...argv] : [];
  if (args.length === 0 || args[0] === "-h" || args[0] === "--help" || args[0] === "help") {
    return { command: "help", flags: {}, positionals: [] };
  }

  const command = args[0];
  if (!SUBCOMMANDS.has(command)) {
    throw createCliError("UNKNOWN_COMMAND", `Unknown subcommand "${command}". Run with --help for usage.`, 2);
  }

  const flags = Object.create(null);
  const positionals = [];
  let sawSha256 = false;

  for (let i = 1; i < args.length; i += 1) {
    const token = args[i];
    if (token === "-h") {
      return { command: "help", flags: {}, positionals: [] };
    }
    if (!token.startsWith("--")) {
      positionals.push(token);
      continue;
    }

    const body = token.slice(2);
    const eqIdx = body.indexOf("=");
    const name = eqIdx >= 0 ? body.slice(0, eqIdx) : body;
    const inlineValue = eqIdx >= 0 ? body.slice(eqIdx + 1) : null;

    if (name === "help") {
      return { command: "help", flags: {}, positionals: [] };
    }

    if ((name === "generate-key" && command !== "enroll-root") ||
        (name === "herald-port" && !["pair-key", "enroll-root", "status"].includes(command))) {
      throw createCliError("INVALID_ARGUMENT", "Unsupported option for this command", 2);
    }
    if (BOOLEAN_FLAGS.has(name)) {
      if (inlineValue !== null) {
        throw createCliError("INVALID_ARGUMENT", `Flag --${name} does not accept a value`, 2);
      }
      flags[name] = true;
      continue;
    }

    if (!VALUE_FLAGS.has(name) || (name === "key" && command !== "enroll-root")) {
      throw createCliError("UNKNOWN_FLAG", `Unknown option --${name}`, 2);
    }

    if (name === "key" && Object.hasOwn(flags, name)) {
      throw createCliError("INVALID_ARGUMENT", "Specify --key only once");
    }
    let val;
    if (inlineValue !== null) {
      val = inlineValue;
    } else {
      const next = args[i + 1];
      if (next === undefined || next.startsWith("--")) {
        if (name === "sha256") {
          throw createCliError(
            "INVALID_SHA256",
            "--sha256 requires a 64-character hex SHA-256 digest value",
            2,
          );
        }
        throw createCliError("MISSING_FLAG_VALUE", `Option --${name} requires a value`, 2);
      }
      val = next;
      i += 1;
    }

    if (name === "sha256") {
      if (sawSha256) {
        throw createCliError("INVALID_SHA256", "Duplicate --sha256 flag is not allowed", 2);
      }
      sawSha256 = true;
      const trimmed = val.trim();
      if (trimmed.length === 0 || !SHA256_HEX_REGEX.test(trimmed)) {
        throw createCliError(
          "INVALID_SHA256",
          "--sha256 must be a valid 64-character hex digest",
          2,
        );
      }
      flags.sha256 = trimmed.toLowerCase();
      continue;
    }

    if (name !== "passphrase" && val.trim().length === 0) {
      throw createCliError("MISSING_FLAG_VALUE", `Option --${name} must not be empty`, 2);
    }
    flags[name] = val;
  }

  flags["data-dir"] = flags["data-dir"] || resolveDefaultDataDir(env, existsSyncFn);

  return { command, flags, positionals };
}

function getUsageText() {
  return [
    "Herald LG webOS Installer (pure Node.js, zero npm dependencies)",
    "",
    "Usage: herald-webos-installer <command> [options]",
    "",
    "Commands:",
    "  scan           Scan LAN (SSDP + mDNS) and inspect discovered/saved LG TVs",
    "  status         Probe a TV's readiness state (--tv <id|host>)",
    "  pair-key       Fetch & decrypt :9991/webos_rsa (--host <ip> --passphrase <pass>)",
    "  enroll-root    Save a rooted TV (--host <ip> [--key <file> | --generate-key] [--ssh-port 22] [--tv-id <id>] [--name <name>])",
    "                 Use a dedicated unencrypted OpenSSH or PEM key (0600). Omit to keep existing access.",
    "  test-root      Check root SSH access for a saved TV (--tv <id>)",
    "  --herald-port  Receiver HTTPS port for pair-key, enroll-root and status (default 7979)",
    "  renew-devmode  Renew LG Developer Mode 999h session timer (--tv <id|host> | --all)",
    "  install        Install Herald .ipk from GitHub Release or --ipk <path>",
    "  update         Update Herald .ipk in place on an existing TV",
    "  elevate        Run webosbrew elevate-service + init.d setup on rooted TV",
    "  launch         Launch Herald on TV (--tv <id|host>)",
    "  uninstall      Remove Herald from TV (--tv <id|host>)",
    "                 Removing Herald can erase this TV's original Free limits, settings and pairings.",
    "                 Update in place to keep them.",
    "  serve          Start embedded zero-CDN Web Wizard (--ingress | standalone)",
    "",
    "Install/update options:",
    "  --profile overlay|store     Select Store explicitly for a local card preview. It replaces the receiver.",
    "  --no-launch                 Skip foreground launch. The update command retains verified existing boot setup.",
    "  --elevate --install-initd    Opt in to rooted service elevation and startup at boot.",
    "  --tag <tag>                 Fetch one exact release by tag.",
    "  --bootstrap                  Provision one-time hash-only bootstrap.json for headless first pairing",
    "  --bootstrap-client <name>    Bind the one-time bootstrap secret to a specific client name (1..64 chars)",
    "",
    "Serve options:",
    `  --port <port>      Listen port (default ${DEFAULT_STANDALONE_PORT} standalone, ${DEFAULT_INGRESS_PORT} with --ingress)`,
    "  --bind <host>      Bind host (standalone permits loopback only)",
    "  --renew-interval-hours <1..168>  DevMode renewal interval while serving (default 24)",
    "",
    "install, update and status print three separate lines: Installed, Automatic DevMode",
    "renewal (active only while `serve` or the Home Assistant add-on keeps running for a TV",
    "with an enrolled Developer Mode session) and Boot persistence (rooted webOS opt-in, off",
    "by default).",
    "",
    "Global options:",
    "  --data-dir <dir>   Persistent store directory",
    "  --json             Emit machine-readable JSON output",
    "  -h, --help         Show this help",
    "",
  ].join("\n");
}

function formatGroupedFingerprint(certSha256) {
  if (typeof certSha256 !== "string" || certSha256.length < 16) {
    return null;
  }
  const upper = certSha256.slice(0, 16).toUpperCase();
  return `${upper.slice(0, 4)} ${upper.slice(4, 8)} ${upper.slice(8, 12)} ${upper.slice(12, 16)}`;
}

function formatStatusLines(result) {
  const lines = Array.isArray(result?.statusLines) ? result.statusLines : [];
  return lines.filter((line) => typeof line === "string" && line.length > 0);
}

function formatHumanSummary(command, result) {
  switch (command) {
    case "scan": {
      const lines = [`Scanned ${result.candidateCount ?? 0} candidate host(s):`];
      for (const tv of result.tvs || []) {
        lines.push(`  - ${tv.host}: ${tv.readinessState} (transport: ${tv.transportState})`);
      }
      return `${lines.join("\n")}\n`;
    }
    case "status":
      return `${[
        `${result.host}: ${result.readinessState} (transport: ${result.transportState})`,
        ...(result.dualSsh ? ["Both SSH ports are open. Check Developer Mode if this TV uses Homebrew."] : []),
        ...formatStatusLines(result),
      ].join("\n")}\n`;
    case "pair-key":
      return `Paired DevMode key for ${result.tvId} (${result.profile?.host}) fingerprint=${result.keyFingerprintSha256}\n`;
    case "test-root":
      return "Root SSH verified for " + result.tvId + "\n";
    case "enroll-root":
      if (result.publicKey) return "Saved " + result.tvId +
        ". Append this public line to /home/root/.ssh/authorized_keys on your TV, then run test-root --tv " +
        result.tvId + ".\n" + result.publicKey + "\n";
      return `Saved rooted TV ${result.tvId} (${result.profile.host}:${result.profile.sshPort}, ${result.profile.authMode}). SSH access is checked on first use.\n`;
    case "renew-devmode":
      if (result.sweep) {
        return `Renew sweep complete: renewed=${result.sweep.renewed.length} skipped=${result.sweep.skipped.length} failed=${result.sweep.failed.length}\n`;
      }
      return `DevMode renewal for ${result.tvId}: status=${result.status?.lastStatus || "unknown"} remain=${result.status?.remainTimeText || "n/a"}\n`;
    case "install":
    case "update": {
      const lines = [
        `Installed ${result.package?.id} v${result.package?.version} on ${result.host} (herald=${result.receiverStatus})`,
        ...formatStatusLines(result),
      ];
      if (result.attention) lines.push(result.attention);
      if (result.bootstrapSecret) {
        lines.push(`One-time pairing secret: ${result.bootstrapSecret}`);
        if (result.bootstrapClient) {
          lines.push(`Bound client: ${result.bootstrapClient}`);
        }
        const fp = formatGroupedFingerprint(result.herald?.certSha256);
        if (fp) {
          lines.push(`TV TLS fingerprint: ${fp} (${result.herald.certSha256})`);
        }
        const expiresIn = result.bootstrapExpiresInSeconds || 600;
        const ttlMin = Math.max(1, Math.round(expiresIn / 60));
        lines.push(
          `Expires in ${expiresIn}s (~${ttlMin} min); works once before first pairing.`,
        );
      }
      return `${lines.join("\n")}\n`;
    }
    case "elevate":
      if (result.attention || result.initd?.message) return (result.attention || result.initd.message) + "\n";
      return `Elevated Herald service on ${result.host}${result.initd ? " + init.d running" : ""}\n`;
    case "launch":
      return `Launched ${result.appId} on ${result.host}\n`;
    case "uninstall":
      if (result.attention) return result.attention + "\n";
      return `Uninstalled ${result.appId} from ${result.host}\n`;
    default:
      return `${JSON.stringify(result, null, 2)}\n`;
  }
}

function redactCliError(message, flags) {
  let out = String(message || "Command failed");
  if (typeof flags?.passphrase === "string" && flags.passphrase.length > 0) {
    out = out.split(flags.passphrase).join("[REDACTED]");
  }
  out = out.replace(/\bh[bi]_[A-Za-z0-9_-]{43}\b/g, "[REDACTED]");
  out = out.replace(/sessionToken=[^&\s'"]+/gi, "sessionToken=[REDACTED]");
  out = out.replace(/-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----/g, "[REDACTED PEM]");
  return out;
}

/**
 * Execute a CLI command and return numeric exit code (0 on success, 2 on usage/arg error, 1 on runtime error).
 *
 * @param {string[]} argv
 * @param {{
 *   stdout?: { write: (s: string) => void },
 *   stderr?: { write: (s: string) => void },
 *   env?: NodeJS.ProcessEnv,
 *   existsSyncFn?: typeof fs.existsSync,
 *   workflow?: InstallerWorkflow,
 *   createWorkflow?: (opts: { dataDir: string, defaultRepo: string, renewIntervalMs: number }) => InstallerWorkflow,
 *   createServer?: (opts: { workflow: InstallerWorkflow, ingress: boolean, bindHost: string|null, port: number|null }) => WebWizardServer,
 *   registerSignals?: boolean,
 * }} [deps]
 * @returns {Promise<number>}
 */
export async function runCli(argv = [], deps = {}) {
  const stdout = deps.stdout || process.stdout;
  const stderr = deps.stderr || process.stderr;
  const env = deps.env || process.env;
  const existsSyncFn = deps.existsSyncFn || fs.existsSync;

  let parsed;
  try {
    parsed = parseCliArgs(argv, { env, existsSyncFn });
  } catch (err) {
    stderr.write(`Error (${err.code || "INVALID_ARGUMENT"}): ${err.message}\n`);
    return Number.isInteger(err.exitCode) ? err.exitCode : 2;
  }

  const { command, flags } = parsed;
  if (command === "help") {
    stdout.write(getUsageText());
    return 0;
  }

  const defaultRepo = flags.repo || DEFAULT_RELEASE_REPO;

  try {
    const renewHours = flags["renew-interval-hours"]
      ? parseIntStrict(flags["renew-interval-hours"], "renew-interval-hours", 1, 168)
      : 24;
    const renewIntervalMs = renewHours * 3_600_000;

    const getWorkflow = () => {
      if (deps.workflow) {
        return deps.workflow;
      }
      if (typeof deps.createWorkflow === "function") {
        return deps.createWorkflow({
          dataDir: flags["data-dir"],
          defaultRepo,
          renewIntervalMs,
        });
      }
      const store = new TvProfileStore(flags["data-dir"]);
      const sessionClient = new DevModeSessionClient();
      const scheduler = new DevModeRenewalScheduler({
        store,
        client: sessionClient,
        intervalMs: renewIntervalMs,
      });
      const releaseClient = new HeraldWebosReleaseClient();
      return new InstallerWorkflow({
        dataDir: flags["data-dir"],
        store,
        sessionClient,
        scheduler,
        releaseClient,
        defaultRepo,
      });
    };

    const workflow = getWorkflow();
    const heraldPort = flags["herald-port"] === undefined ? undefined :
      parseIntStrict(flags["herald-port"], "herald-port", 1024, 65_535);
    const jsonOut = Boolean(flags.json);
    const emitResult = (result) => {
      if (jsonOut) {
        stdout.write(`${JSON.stringify(result, null, 2)}\n`);
      } else {
        stdout.write(formatHumanSummary(command, result));
      }
    };

    switch (command) {
      case "scan": {
        const timeoutMs = flags.timeout
          ? parseIntStrict(flags.timeout, "timeout", 100, 30_000)
          : 4000;
        const result = await workflow.scan({ timeoutMs });
        emitResult(result);
        return 0;
      }

      case "status": {
        const tv = flags.tv || flags.host || parsed.positionals[0];
        if (!tv) {
          throw createCliError("MISSING_ARGUMENT", "status requires --tv <id|host>", 2);
        }
        const result = await workflow.status({ tv, ...(heraldPort && { heraldPort }) });
        emitResult(result);
        return 0;
      }

      case "pair-key": {
        const host = flags.host || flags.tv;
        const passphrase = flags.passphrase;
        if (!host) {
          throw createCliError("MISSING_ARGUMENT", "pair-key requires --host <ip>", 2);
        }
        if (!passphrase) {
          throw createCliError("MISSING_ARGUMENT", "pair-key requires --passphrase <passphrase>", 2);
        }
        const keyServerPort = flags["key-port"]
          ? parseIntStrict(flags["key-port"], "key-port", 1, 65_535)
          : 9991;
        const sshPort = flags["ssh-port"]
          ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535)
          : 9922;
        const result = await workflow.pairKey({
          heraldPort,
          host,
          passphrase,
          tvId: flags["tv-id"] || null,
          name: flags.name || null,
          keyServerPort,
          sshPort,
        });
        emitResult(result);
        return 0;
      }

      case "test-root": {
        if (!flags.tv) throw createCliError("MISSING_ARGUMENT", "test-root requires --tv <id>", 2);
        emitResult(await workflow.testRootSsh({ tv: flags.tv }));
        return 0;
      }
      case "enroll-root": {
        const host = flags.host || flags.tv;
        if (!host || flags.passphrase !== undefined || parsed.positionals.length || (flags.key && flags["generate-key"])) {
          throw createCliError("INVALID_ARGUMENT", "Use enroll-root --host <ip> [--key <file>] without a password");
        }
        emitResult(await workflow.enrollRootedTv({
          host,
          tvId: flags["tv-id"] || null,
          name: flags.name || null,
          sshPort: flags["ssh-port"] ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535) : undefined,
          heraldPort,
          authMode: flags["generate-key"] ? "generate" : flags.key ? "key" : "root_none",
          keyPath: flags.key,
        }));
        return 0;
      }

      case "renew-devmode": {
        const tv = flags.tv || flags.host || parsed.positionals[0] || null;
        if (tv && !flags.all) {
          const result = await workflow.renewDevMode({
            tv,
            syncTokenFromTv: Boolean(flags["sync-token"]),
          });
          emitResult(result);
          return result.ok ? 0 : 1;
        }
        const sweep = await workflow.scheduler.runSweep();
        emitResult({ ok: sweep.failed.length === 0, sweep });
        return sweep.failed.length === 0 ? 0 : 1;
      }

      case "install":
      case "update": {
        const tv = flags.tv || flags.host || parsed.positionals[0];
        if (!tv) {
          throw createCliError("MISSING_ARGUMENT", `${command} requires --tv <id|host>`, 2);
        }
        if (flags["bootstrap-client"] && !flags.bootstrap) {
          throw createCliError("INVALID_ARGUMENT", "--bootstrap-client requires --bootstrap", 2);
        }
        const sshPort = flags["ssh-port"]
          ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535)
          : null;
        const opts = {
          tv,
          mode: flags.mode || null,
          sshPort,
          ipkPath: flags.ipk || null,
          expectedSha256: flags.sha256 || null,
          repo: flags.repo || null,
          tag: flags.tag || null,
          profile: flags.profile || "overlay",
          launch: !flags["no-launch"],
          elevate: Boolean(flags.elevate),
          installInitd: Boolean(flags["install-initd"]),
          bootstrap: Boolean(flags.bootstrap),
          bootstrapClient: flags["bootstrap-client"] || null,
        };
        const result = command === "update"
          ? await workflow.update(opts)
          : await workflow.install(opts);
        emitResult(result);
        return result.attention ? 1 : 0;
      }

      case "elevate": {
        const tv = flags.tv || flags.host || parsed.positionals[0];
        if (!tv) {
          throw createCliError("MISSING_ARGUMENT", "elevate requires --tv <id|host>", 2);
        }
        const sshPort = flags["ssh-port"]
          ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535)
          : null;
        const result = await workflow.elevate({
          tv,
          serviceId: flags["service-id"] || HERALD_SERVICE_ID,
          installInitd: !flags["no-initd"],
          sshPort,
        });
        emitResult(result);
        return result.ok === false || result.initd?.deferred ? 1 : 0;
      }

      case "launch": {
        const tv = flags.tv || flags.host || parsed.positionals[0];
        if (!tv) {
          throw createCliError("MISSING_ARGUMENT", "launch requires --tv <id|host>", 2);
        }
        const sshPort = flags["ssh-port"]
          ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535)
          : null;
        const result = await workflow.launch({
          tv,
          appId: flags["app-id"] || HERALD_APP_ID,
          sshPort,
        });
        emitResult(result);
        return 0;
      }

      case "uninstall": {
        const tv = flags.tv || flags.host || parsed.positionals[0];
        if (!tv) {
          throw createCliError("MISSING_ARGUMENT", "uninstall requires --tv <id|host>", 2);
        }
        const sshPort = flags["ssh-port"]
          ? parseIntStrict(flags["ssh-port"], "ssh-port", 1, 65_535)
          : null;
        const result = await workflow.uninstall({
          tv,
          appId: flags["app-id"] || HERALD_APP_ID,
          sshPort,
        });
        emitResult(result);
        return result.attention ? 1 : 0;
      }

      case "serve": {
        const ingress = Boolean(flags.ingress);
        const bindHost = flags.bind || null;
        const port = flags.port !== undefined
          ? parseIntStrict(flags.port, "port", 0, 65_535)
          : null;
        const server = typeof deps.createServer === "function"
          ? deps.createServer({ workflow, ingress, bindHost, port })
          : new WebWizardServer({ workflow, ingress, bindHost, port });

        const info = await server.start();
        stdout.write(
          `Herald webOS Installer Web Wizard listening on ${info.url} (${ingress ? "ingress" : "standalone"} mode, data-dir=${workflow.dataDir})\n`,
        );

        if (deps.registerSignals === false) {
          return 0;
        }

        await new Promise((resolve) => {
          let closing = false;
          const shutdown = async () => {
            if (closing) {
              return;
            }
            closing = true;
            process.off("SIGINT", shutdown);
            process.off("SIGTERM", shutdown);
            try {
              await server.close();
            } finally {
              resolve();
            }
          };
          process.on("SIGINT", shutdown);
          process.on("SIGTERM", shutdown);
        });
        return 0;
      }

      default:
        throw createCliError("UNKNOWN_COMMAND", `Unknown command "${command}"`, 2);
    }
  } catch (err) {
    const safeMsg = redactCliError(err?.message || "Command failed", flags);
    stderr.write(`Error (${err?.code || "CLI_ERROR"}): ${safeMsg}\n`);
    return Number.isInteger(err?.exitCode) ? err.exitCode : 1;
  }
}

const isDirectRun =
  typeof process.argv[1] === "string" &&
  path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));

if (isDirectRun) {
  runCli(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
  });
}
