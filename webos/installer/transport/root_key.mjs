// Root identities are supplied locally. Only the CLI can specify a filesystem path.
import { execFile } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { promisify } from "node:util";

const run = promisify(execFile);
const MAX_KEY_BYTES = 32_768;

function invalid(message, code = "INVALID_KEY_FILE") {
  return Object.assign(new Error(message), { code });
}

function checkSize(size) {
  if (size > MAX_KEY_BYTES) throw invalid("SSH private key exceeds 32 KiB.", "PAYLOAD_TOO_LARGE");
}

function readLocalKey(filename) {
  let fd;
  try {
    const before = fs.lstatSync(filename);
    if (!before.isFile()) throw invalid("Choose a regular, non-symlink SSH key file.");
    fd = fs.openSync(filename, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    const stat = fs.fstatSync(fd);
    if (!stat.isFile() || stat.dev !== before.dev || stat.ino !== before.ino) {
      throw invalid("SSH key file changed while opening it.");
    }
    if (stat.mode & 0o077) {
      throw invalid("SSH private key must have owner-only permissions (0600).", "INSECURE_KEY_PERMISSIONS");
    }
    checkSize(stat.size);
    const bytes = Buffer.alloc(stat.size);
    if (fs.readSync(fd, bytes) !== bytes.length || fs.fstatSync(fd).size !== stat.size) {
      throw invalid("SSH key file changed while reading it.");
    }
    return bytes.toString("utf8");
  } catch (err) {
    if (["INVALID_KEY_FILE", "INSECURE_KEY_PERMISSIONS", "PAYLOAD_TOO_LARGE"].includes(err.code)) throw err;
    throw invalid("Unable to read the local SSH private key.");
  } finally {
    if (fd !== undefined) fs.closeSync(fd);
  }
}

export async function importRootKey({ keyPath, privateKey }) {
  if ((keyPath == null) === (privateKey == null)) {
    throw invalid("Supply one SSH private key.");
  }
  const raw = keyPath == null ? privateKey : readLocalKey(keyPath);
  if (typeof raw !== "string") throw invalid("Expected a text SSH private key.");
  checkSize(Buffer.byteLength(raw));
  const text = raw.trim().replaceAll("\r\n", "\n") + "\n";
  const badKey = "Use one unencrypted OpenSSH or PEM private key.";
  if (!/^-----BEGIN ((?:OPENSSH |RSA |EC )?PRIVATE KEY)-----\n[A-Za-z0-9+/=\n]+\n-----END \1-----\n$/.test(text)) {
    throw invalid(badKey);
  }

  // Ask the same OpenSSH stack that will use this key. Node's PEM parser does
  // not understand openssh-key-v1. Never include command output in diagnostics.
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-identity-"));
  try {
    const file = path.join(dir, "identity");
    fs.writeFileSync(file, text, { flag: "wx", mode: 0o600 });
    const { stdout } = await run("ssh-keygen", ["-y", "-P", "", "-f", file], {
      timeout: 5000, killSignal: "SIGKILL", maxBuffer: MAX_KEY_BYTES, windowsHide: true,
    });
    const publicBlob = stdout.trim().split(/\s+/)[1];
    if (!publicBlob) throw invalid(badKey);
    const fingerprint = crypto.createHash("sha256").update(Buffer.from(publicBlob, "base64")).digest("hex");
    return { text, fingerprint };
  } catch (err) {
    if (err.code === "ENOENT") throw invalid("Install OpenSSH ssh-keygen to import a rooted TV key.");
    throw invalid(badKey);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

// Generate in a private scratch directory. Save through the same locked, atomic
// profile writer as imports. Only the public line is ever returned to the UI.
export async function generateRootKey() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-root-"));
  const file = path.join(dir, "identity");
  try {
    await run("ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-C", "Herald", "-f", file],
      { timeout: 10_000, killSignal: "SIGKILL", windowsHide: true });
    const publicKey = fs.readFileSync(file + ".pub", "utf8").trim();
    const key = await importRootKey({ keyPath: file });
    return { ...key, publicKey };
  } catch {
    throw invalid("Cannot create a key. Verify that OpenSSH ssh-keygen with Ed25519 support is installed.");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}
