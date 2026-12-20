/**
 * Clean-room GitHub Releases client and SHA-256-verified `.ipk` downloader
 * for Herald LG webOS packages.
 *
 * Enforces allowlisted HTTPS hosts across every manual redirect hop, strict
 * body size caps, `crypto.timingSafeEqual` SHA-256 verification, and atomic
 * temp-file promotion (failing closed with zero partial artifacts on error).
 *
 * Zero third-party dependencies — Node.js built-ins only (`>= 20`).
 */

import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import path from "node:path";

export const DEFAULT_RELEASE_REPO = "iwinties/herald";

export const ALLOWED_RELEASE_HOSTS = new Set([
  "api.github.com",
  "github.com",
  "objects.githubusercontent.com",
  "release-assets.githubusercontent.com",
]);

export const IPK_ASSET_PATTERNS = Object.freeze({
  overlay: /^co\.tbrkr\.herald_(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})_all\.ipk$/,
  store: /^co\.tbrkr\.herald-store_(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})_all\.ipk$/,
});

const MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024; // 2 MiB
const MAX_IPK_DOWNLOAD_BYTES = 67_108_864; // 64 MiB
const MAX_SIDECAR_BYTES = 4096; // 4 KiB
const MAX_REDIRECT_HOPS = 5;
const REDIRECT_STATUS_CODES = new Set([301, 302, 303, 307, 308]);

const REPO_REGEX = /^[A-Za-z0-9._-]+\/[A-Za-z0-9._-]+$/;
const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/i;
const USER_AGENT = "Herald-webOS-Installer";

function createReleaseError(code, message, extra = {}) {
  const err = new Error(message);
  err.code = code;
  Object.assign(err, extra);
  return err;
}

function normalizeHostname(rawHostname) {
  const lower = String(rawHostname || "").toLowerCase();
  if (lower.startsWith("[") && lower.endsWith("]")) {
    return lower.slice(1, -1);
  }
  return lower;
}

function isLoopbackAddress(hostname) {
  return hostname === "127.0.0.1" || hostname === "::1";
}

function validateReleaseUrl(rawUrl, allowLoopbackHttp) {
  if (typeof rawUrl !== "string" || rawUrl.length === 0) {
    throw createReleaseError("INVALID_RELEASE_URL", "Release URL must be a non-empty string");
  }

  let parsed;
  try {
    parsed = new URL(rawUrl);
  } catch {
    throw createReleaseError("INVALID_RELEASE_URL", `Malformed release URL: "${rawUrl}"`);
  }

  if (parsed.username !== "" || parsed.password !== "") {
    throw createReleaseError(
      "DISALLOWED_RELEASE_URL",
      "Release URL must not contain embedded credentials",
    );
  }

  const host = normalizeHostname(parsed.hostname);
  const loopback = isLoopbackAddress(host);

  if (parsed.protocol === "https:") {
    if (ALLOWED_RELEASE_HOSTS.has(host) || (allowLoopbackHttp && loopback)) {
      return parsed;
    }
    throw createReleaseError(
      "DISALLOWED_RELEASE_HOST",
      `Release URL host "${host}" is not in ALLOWED_RELEASE_HOSTS`,
    );
  }

  if (parsed.protocol === "http:") {
    if (allowLoopbackHttp && loopback) {
      return parsed;
    }
    throw createReleaseError(
      "INSECURE_RELEASE_URL",
      `Release URL must use HTTPS (rejected "${parsed.protocol}" for "${host}")`,
    );
  }

  throw createReleaseError(
    "INSECURE_RELEASE_URL",
    `Unsupported release URL protocol "${parsed.protocol}"`,
  );
}

function parseSha256Sidecar(rawText, expectedAssetName = null) {
  if (typeof rawText !== "string") {
    throw createReleaseError("MISSING_CHECKSUM", "SHA-256 sidecar content is not text");
  }
  const lines = rawText
    .replace(/\r\n/g, "\n")
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => line.length > 0 && !line.startsWith("#"));

  if (lines.length === 0) {
    throw createReleaseError("MISSING_CHECKSUM", "SHA-256 sidecar file is empty");
  }

  const parsedEntries = [];
  for (const line of lines) {
    // Accept "<64hex>" or "<64hex> [* ]<filename>"
    const match = /^([0-9a-fA-F]{64})(?:[ \t]+\*?(.+))?$/.exec(line);
    if (!match) {
      if (lines.length === 1) {
        throw createReleaseError("MISSING_CHECKSUM", "Malformed SHA-256 sidecar content");
      }
      continue;
    }
    parsedEntries.push({
      hash: match[1].toLowerCase(),
      filename: match[2] ? match[2].trim() : null,
    });
  }

  if (parsedEntries.length === 0) {
    throw createReleaseError("MISSING_CHECKSUM", "No valid 64-hex SHA-256 found in sidecar");
  }

  if (parsedEntries.length === 1) {
    return parsedEntries[0].hash;
  }

  if (expectedAssetName) {
    const matched = parsedEntries.filter(
      (entry) =>
        entry.filename === expectedAssetName ||
        (entry.filename !== null && path.posix.basename(entry.filename) === expectedAssetName),
    );
    if (matched.length === 1) {
      return matched[0].hash;
    }
  }

  throw createReleaseError(
    "MISSING_CHECKSUM",
    "Ambiguous multi-entry SHA-256 sidecar without unique asset match",
  );
}

function safeUnlink(filePath) {
  try {
    fs.unlinkSync(filePath);
  } catch {
    // Ignore ENOENT during cleanup.
  }
}

export class HeraldWebosReleaseClient {
  /**
   * @param {{ apiBaseUrl?: string, allowLoopbackHttp?: boolean, timeoutMs?: number }} [options]
   */
  constructor({
    apiBaseUrl = "https://api.github.com",
    allowLoopbackHttp = false,
    timeoutMs = 15_000,
  } = {}) {
    if (typeof allowLoopbackHttp !== "boolean") {
      throw createReleaseError("INVALID_ARGUMENT", "allowLoopbackHttp must be a boolean");
    }
    if (typeof timeoutMs !== "number" || !Number.isFinite(timeoutMs) || timeoutMs <= 0) {
      throw createReleaseError("INVALID_ARGUMENT", "timeoutMs must be a positive number");
    }

    const validatedBase = validateReleaseUrl(apiBaseUrl, allowLoopbackHttp);
    this.apiBaseUrl = validatedBase.toString().replace(/\/+$/, "");
    this.allowLoopbackHttp = allowLoopbackHttp;
    this.timeoutMs = timeoutMs;
    // Retain at most one page. Never reuse metadata without revalidation.
    this.releaseCache = null;
  }

  /**
   * Perform an HTTP/HTTPS GET following manual allowlist-validated redirects
   * (max 5 hops) and streaming into either a bounded Buffer or a file + SHA-256 hasher.
   */
  async _requestWithRedirects(
    initialUrl,
    { headers = {}, maxBytes, writeToFilePath = null, deadlineMs = Date.now() + this.timeoutMs } = {},
  ) {
    let currentUrl = initialUrl;

    for (let hop = 0; hop <= MAX_REDIRECT_HOPS; hop += 1) {
      const parsedUrl = validateReleaseUrl(currentUrl, this.allowLoopbackHttp);
      const remainingMs = deadlineMs - Date.now();
      if (remainingMs <= 0) {
        throw createReleaseError("RELEASE_TIMEOUT", "Release request timed out");
      }

      const response = await this._singleGet(parsedUrl, {
        headers: {
          "User-Agent": USER_AGENT,
          ...headers,
        },
        timeoutMs: remainingMs,
        maxBytes,
        writeToFilePath,
      });

      if (response.redirectLocation !== null) {
        if (hop >= MAX_REDIRECT_HOPS) {
          throw createReleaseError(
            "TOO_MANY_REDIRECTS",
            `Release download exceeded ${MAX_REDIRECT_HOPS} redirect hops`,
          );
        }
        try {
          currentUrl = new URL(response.redirectLocation, parsedUrl).toString();
        } catch {
          throw createReleaseError(
            "INVALID_REDIRECT",
            `Malformed redirect Location header: "${response.redirectLocation}"`,
          );
        }
        continue;
      }

      return {
        finalUrl: parsedUrl.toString(),
        etag: response.etag,
        notModified: response.notModified,
        buffer: response.buffer,
        sizeBytes: response.sizeBytes,
        sha256: response.sha256,
      };
    }

    throw createReleaseError(
      "TOO_MANY_REDIRECTS",
      `Release download exceeded ${MAX_REDIRECT_HOPS} redirect hops`,
    );
  }

  _singleGet(parsedUrl, { headers, timeoutMs, maxBytes, writeToFilePath }) {
    return new Promise((resolve, reject) => {
      const transport = parsedUrl.protocol === "https:" ? https : http;
      let settled = false;
      let fileStream = null;
      let activeRes = null;

      const cleanupAndReject = (err) => {
        if (settled) {
          return;
        }
        settled = true;
        clearTimeout(timer);
        if (activeRes && !activeRes.destroyed) {
          activeRes.destroy();
        }
        if (!req.destroyed) {
          req.destroy();
        }
        if (fileStream) {
          const streamToClose = fileStream;
          fileStream = null;
          streamToClose.destroy();
          if (streamToClose.closed) {
            safeUnlink(writeToFilePath);
            reject(err);
          } else {
            streamToClose.once("close", () => {
              safeUnlink(writeToFilePath);
              reject(err);
            });
          }
          return;
        }
        reject(err);
      };

      const finishResolve = (value) => {
        if (settled) {
          return;
        }
        settled = true;
        clearTimeout(timer);
        resolve(value);
      };

      const req = transport.request(
        parsedUrl,
        {
          method: "GET",
          headers,
        },
        (res) => {
          activeRes = res;
          const status = res.statusCode ?? 0;

          if (REDIRECT_STATUS_CODES.has(status)) {
            const location = res.headers.location;
            res.resume();
            if (typeof location !== "string" || location.trim().length === 0) {
              cleanupAndReject(
                createReleaseError(
                  "INVALID_REDIRECT",
                  `HTTP ${status} redirect missing Location header`,
                ),
              );
              return;
            }
            finishResolve({
              redirectLocation: location.trim(),
              buffer: null,
              sizeBytes: 0,
              sha256: null,
            });
            return;
          }

          if (status === 304 && headers["If-None-Match"] && writeToFilePath === null) {
            res.resume();
            finishResolve({ redirectLocation: null, notModified: true });
            return;
          }
          if (status !== 200) {
            res.resume();
            cleanupAndReject(
              createReleaseError(
                "RELEASE_HTTP_ERROR",
                `Unexpected HTTP ${status} fetching ${parsedUrl.origin}${parsedUrl.pathname}`,
                { statusCode: status },
              ),
            );
            return;
          }

          const contentLengthHeader = res.headers["content-length"];
          if (typeof contentLengthHeader === "string" && /^\d+$/.test(contentLengthHeader.trim())) {
            const declaredLen = Number.parseInt(contentLengthHeader.trim(), 10);
            if (declaredLen > maxBytes) {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_RESPONSE_TOO_LARGE",
                  `Declared Content-Length (${declaredLen} bytes) exceeds ${maxBytes} byte cap`,
                ),
              );
              return;
            }
          }

          let totalBytes = 0;

          if (writeToFilePath !== null) {
            const hash = crypto.createHash("sha256");
            try {
              fileStream = fs.createWriteStream(writeToFilePath, {
                flags: "wx",
                mode: 0o600,
              });
            } catch (err) {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_IO_ERROR",
                  `Unable to create temp download file: ${err.message}`,
                ),
              );
              return;
            }

            fileStream.on("error", (err) => {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_IO_ERROR",
                  `Failed writing downloaded .ipk: ${err.message}`,
                ),
              );
            });

            res.on("data", (chunk) => {
              if (settled) {
                return;
              }
              totalBytes += chunk.length;
              if (totalBytes > maxBytes) {
                cleanupAndReject(
                  createReleaseError(
                    "RELEASE_RESPONSE_TOO_LARGE",
                    `Downloaded .ipk exceeds ${maxBytes} byte cap`,
                  ),
                );
                return;
              }
              hash.update(chunk);
              if (fileStream && !fileStream.write(chunk)) {
                res.pause();
                fileStream.once("drain", () => {
                  if (!settled && !res.destroyed) {
                    res.resume();
                  }
                });
              }
            });

            res.on("end", () => {
              if (settled || !fileStream) {
                return;
              }
              if (!res.complete) {
                cleanupAndReject(
                  createReleaseError(
                    "RELEASE_NETWORK_ERROR",
                    "Truncated HTTP response stream while downloading .ipk",
                  ),
                );
                return;
              }
              const closingStream = fileStream;
              closingStream.once("close", () => {
                fileStream = null;
                finishResolve({
                  redirectLocation: null,
                  buffer: null,
                  sizeBytes: totalBytes,
                  sha256: hash.digest("hex"),
                });
              });
              closingStream.end();
            });

            res.on("error", (err) => {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_NETWORK_ERROR",
                  `Error reading release stream: ${err.message}`,
                ),
              );
            });
            return;
          }

          const chunks = [];
          res.on("data", (chunk) => {
            if (settled) {
              return;
            }
            totalBytes += chunk.length;
            if (totalBytes > maxBytes) {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_RESPONSE_TOO_LARGE",
                  `Release response exceeds ${maxBytes} byte cap`,
                ),
              );
              return;
            }
            chunks.push(chunk);
          });

          res.on("end", () => {
            if (settled) {
              return;
            }
            if (!res.complete) {
              cleanupAndReject(
                createReleaseError(
                  "RELEASE_NETWORK_ERROR",
                  "Truncated HTTP response stream",
                ),
              );
              return;
            }
            finishResolve({
              redirectLocation: null,
              buffer: Buffer.concat(chunks, totalBytes),
              etag: res.headers.etag,
              sizeBytes: totalBytes,
              sha256: null,
            });
          });

          res.on("error", (err) => {
            cleanupAndReject(
              createReleaseError(
                "RELEASE_NETWORK_ERROR",
                `Error reading release response: ${err.message}`,
              ),
            );
          });
        },
      );

      const timer = setTimeout(() => {
        cleanupAndReject(
          createReleaseError("RELEASE_TIMEOUT", `Release request timed out after ${timeoutMs} ms`),
        );
      }, timeoutMs);
      timer.unref?.();

      req.on("error", (err) => {
        cleanupAndReject(
          createReleaseError(
            "RELEASE_NETWORK_ERROR",
            `Release network error: ${err.message}`,
          ),
        );
      });

      req.end();
    });
  }

  /**
   * Query GitHub Releases for a repository and select the matching release asset
   * for the requested profile (`"overlay"` or `"store"`).
   *
   * @param {{ repo?: string, tag?: string|null, profile?: "overlay"|"store" }} [options]
   */
  async fetchLatestRelease({
    repo = DEFAULT_RELEASE_REPO,
    tag = null,
    profile = "overlay",
  } = {}) {
    if (
      typeof repo !== "string" ||
      !REPO_REGEX.test(repo) ||
      repo.split("/").some((seg) => seg === "." || seg === "..")
    ) {
      throw createReleaseError("INVALID_REPO", `Invalid GitHub repository slug: "${String(repo)}"`);
    }

    const assetPattern = IPK_ASSET_PATTERNS[profile];
    if (!assetPattern) {
      throw createReleaseError(
        "INVALID_PROFILE",
        `Unknown webOS .ipk profile "${String(profile)}" (expected "overlay" or "store")`,
      );
    }

    if (tag !== null) {
      if (
        typeof tag !== "string" ||
        tag.trim().length === 0 || tag === "." || tag === ".." ||
        tag.length > 128 ||
        /[\r\n\0]/.test(tag)
      ) {
        throw createReleaseError("INVALID_TAG", "Invalid release tag");
      }
    }

    // webOS packages always have numeric versions, even on GitHub prereleases.
    // Multi-platform releases can be large. Keep the response cap per page.
    const base = `${this.apiBaseUrl}/repos/${repo}/releases`;
    const deadlineMs = Date.now() + this.timeoutMs;
    const releases = [];
    for (let page = 1; page <= 10; page++) {
      const url = tag === null ? `${base}?per_page=10&page=${page}` : `${base}/tags/${encodeURIComponent(tag)}`;
      const cache = this.releaseCache?.url === url ? this.releaseCache : null;
      const headers = { Accept: "application/vnd.github+json" };
      if (cache) headers["If-None-Match"] = cache.etag;
      let response;
      try {
        response = await this._requestWithRedirects(url, { headers, maxBytes: MAX_RELEASE_JSON_BYTES, deadlineMs });
      } catch (err) {
        if (tag !== null && err.code === "RELEASE_HTTP_ERROR" && err.statusCode === 404) {
          throw createReleaseError("RELEASE_NOT_FOUND", `No release matching tag "${tag}" found in ${repo}`);
        }
        throw err;
      }
      const buffer = response.notModified ? cache.buffer : response.buffer;
      let payload;
      try {
        payload = JSON.parse(buffer.toString("utf8"));
      } catch {
        throw createReleaseError("RELEASE_JSON_INVALID", "Failed parsing GitHub releases JSON");
      }
      if (tag !== null) payload = [payload];
      if (!Array.isArray(payload)) {
        throw createReleaseError("RELEASE_JSON_INVALID", "Expected JSON array from releases endpoint");
      }
      if (page === 1 && response.etag && response.finalUrl === url) {
        this.releaseCache = { url, etag: response.etag, buffer };
      }
      // Do not retain pages full of releases for other platforms.
      releases.push(...payload.filter(r => !r?.draft && Array.isArray(r?.assets) &&
        r.assets.some(a => typeof a?.name === "string" && assetPattern.test(a.name) && a.browser_download_url)));
      if (tag !== null || releases.length || payload.length < 10) break;
    }

    const candidates = releases
      .map((release, index) => ({ release, index }))
      .filter(({ release }) => {
        if (!release || typeof release !== "object" || release.draft === true) {
          return false;
        }
        if (tag !== null) {
          return release.tag_name === tag;
        }
        return true;
      });

    if (tag === null) {
      candidates.sort((a, b) => {
        const tsA = Date.parse(a.release.published_at || a.release.created_at || "");
        const tsB = Date.parse(b.release.published_at || b.release.created_at || "");
        if (Number.isFinite(tsA) && Number.isFinite(tsB) && tsA !== tsB) {
          return tsB - tsA;
        }
        return a.index - b.index;
      });
    }

    for (const { release } of candidates) {
      const assets = Array.isArray(release.assets) ? release.assets : [];
      const ipkAsset = assets.find(
        (asset) =>
          asset &&
          typeof asset.name === "string" &&
          assetPattern.test(asset.name) &&
          typeof asset.browser_download_url === "string" &&
          asset.browser_download_url.length > 0,
      );
      if (!ipkAsset) {
        continue;
      }

      const sidecarName = `${ipkAsset.name}.sha256`;
      const sha256Asset = assets.find(
        (asset) =>
          asset &&
          asset.name === sidecarName &&
          typeof asset.browser_download_url === "string" &&
          asset.browser_download_url.length > 0,
      );

      return {
        repo,
        tag: typeof release.tag_name === "string" ? release.tag_name : "",
        name:
          typeof release.name === "string" && release.name.length > 0
            ? release.name
            : typeof release.tag_name === "string"
              ? release.tag_name
              : "",
        publishedAt: typeof release.published_at === "string" ? release.published_at : null,
        prerelease: Boolean(release.prerelease),
        profile,
        assetName: ipkAsset.name,
        ipkUrl: ipkAsset.browser_download_url,
        sizeBytes: typeof ipkAsset.size === "number" ? ipkAsset.size : null,
        sha256AssetName: sha256Asset ? sha256Asset.name : null,
        sha256Url: sha256Asset ? sha256Asset.browser_download_url : null,
      };
    }

    throw createReleaseError(
      "RELEASE_NOT_FOUND",
      tag !== null
        ? `No non-draft release matching tag "${tag}" with a ${profile} .ipk asset found in ${repo}`
        : `No non-draft release with a ${profile} .ipk asset found in ${repo}`,
    );
  }

  /**
   * Download an `.ipk` from an allowlisted release URL, verify its SHA-256 via
   * `crypto.timingSafeEqual`, and atomically rename into `destPath`.
   *
   * Fails closed (`code = "MISSING_CHECKSUM"`) if neither a valid 64-hex
   * `expectedSha256` nor a valid `sha256Url` sidecar is provided.
   *
   * @param {{ ipkUrl: string, sha256Url?: string|null, expectedSha256?: string|null, destPath: string }} options
   */
  async downloadVerifiedIpk({
    ipkUrl,
    sha256Url = null,
    expectedSha256 = null,
    destPath,
  } = {}) {
    if (typeof destPath !== "string" || destPath.length === 0 || destPath.includes("\0")) {
      throw createReleaseError("INVALID_DESTINATION", "destPath must be a non-empty string");
    }

    // Validate ipkUrl upfront before fetching sidecar or touching disk.
    const parsedIpkUrl = validateReleaseUrl(ipkUrl, this.allowLoopbackHttp);
    const expectedAssetName = path.posix.basename(parsedIpkUrl.pathname || "");

    const resolvedDest = path.resolve(destPath);
    try {
      const existingStat = fs.lstatSync(resolvedDest);
      if (existingStat.isSymbolicLink()) {
        throw createReleaseError(
          "INVALID_DESTINATION",
          `Refusing to overwrite symlink destination "${resolvedDest}"`,
        );
      }
      if (existingStat.isDirectory()) {
        throw createReleaseError(
          "INVALID_DESTINATION",
          `Destination path is a directory: "${resolvedDest}"`,
        );
      }
    } catch (err) {
      if (err?.code !== "ENOENT") {
        throw err;
      }
    }

    let targetSha256;
    if (expectedSha256 !== null && expectedSha256 !== undefined) {
      if (typeof expectedSha256 !== "string" || !SHA256_HEX_REGEX.test(expectedSha256.trim())) {
        throw createReleaseError(
          "MISSING_CHECKSUM",
          "Provided expectedSha256 is not a valid 64-character hex SHA-256 digest",
        );
      }
      targetSha256 = expectedSha256.trim().toLowerCase();
    } else if (typeof sha256Url === "string" && sha256Url.length > 0) {
      const sidecarResp = await this._requestWithRedirects(sha256Url, {
        maxBytes: MAX_SIDECAR_BYTES,
      });
      targetSha256 = parseSha256Sidecar(
        sidecarResp.buffer.toString("utf8"),
        expectedAssetName || null,
      );
    } else {
      throw createReleaseError(
        "MISSING_CHECKSUM",
        "Refusing to download .ipk without expectedSha256 or sha256Url",
      );
    }

    const parentDir = path.dirname(resolvedDest);
    fs.mkdirSync(parentDir, { recursive: true });

    const tmpPath = path.join(
      parentDir,
      `.${path.basename(resolvedDest)}.${process.pid}.${crypto.randomBytes(8).toString("hex")}.tmp`,
    );

    try {
      const download = await this._requestWithRedirects(ipkUrl, {
        maxBytes: MAX_IPK_DOWNLOAD_BYTES,
        writeToFilePath: tmpPath,
      });

      const actualBuf = Buffer.from(download.sha256, "hex");
      const expectedBuf = Buffer.from(targetSha256, "hex");
      if (
        actualBuf.length !== 32 ||
        expectedBuf.length !== 32 ||
        !crypto.timingSafeEqual(actualBuf, expectedBuf)
      ) {
        safeUnlink(tmpPath);
        throw createReleaseError(
          "CHECKSUM_MISMATCH",
          `Downloaded .ipk SHA-256 mismatch (expected ${targetSha256}, got ${download.sha256})`,
          { expectedSha256: targetSha256, actualSha256: download.sha256 },
        );
      }

      fs.renameSync(tmpPath, resolvedDest);
      return {
        path: resolvedDest,
        sizeBytes: download.sizeBytes,
        sha256: download.sha256,
        finalUrl: download.finalUrl,
      };
    } catch (err) {
      safeUnlink(tmpPath);
      throw err;
    }
  }
}
