/**
 * Shared offline fixtures: ar / USTAR tar archive builders and a self-signed certificate.
 * Node.js built-ins only.
 */

import crypto from "node:crypto";

// ---------------------------------------------------------------------------
// Synthetic deterministic ar / USTAR tar builders
// ---------------------------------------------------------------------------

function makeTarHeader({
  name,
  size = 0,
  typeflag = "0",
  mode = 0o644,
  prefix = "",
  linkname = "",
}) {
  const header = Buffer.alloc(512, 0);
  Buffer.from(name, "utf8").copy(header, 0, 0, 100);
  Buffer.from(`${mode.toString(8).padStart(7, "0")}\0`, "ascii").copy(header, 100);
  Buffer.from("0000000\0", "ascii").copy(header, 108);
  Buffer.from("0000000\0", "ascii").copy(header, 116);
  Buffer.from(`${size.toString(8).padStart(11, "0")}\0`, "ascii").copy(header, 124);
  Buffer.from("00000000000\0", "ascii").copy(header, 136);
  header.fill(0x20, 148, 156);
  header[156] = typeflag.charCodeAt(0);
  if (linkname) {
    Buffer.from(linkname, "utf8").copy(header, 157, 0, 100);
  }
  Buffer.from("ustar\0", "ascii").copy(header, 257);
  Buffer.from("00", "ascii").copy(header, 263);
  if (prefix) {
    Buffer.from(prefix, "utf8").copy(header, 345, 0, 155);
  }

  let chksum = 0;
  for (let i = 0; i < 512; i += 1) {
    chksum += header[i];
  }
  Buffer.from(`${chksum.toString(8).padStart(6, "0")}\0 `, "ascii").copy(header, 148);
  return header;
}

export function buildTarBuffer(entries) {
  const blocks = [];
  for (const entry of entries) {
    const typeflag = entry.typeflag ?? "0";
    const data = entry.data ? Buffer.from(entry.data) : Buffer.alloc(0);

    if (entry.useLongLink) {
      const longNameBuf = Buffer.from(`${entry.name}\0`, "utf8");
      blocks.push(
        makeTarHeader({
          name: "././@LongLink",
          size: longNameBuf.length,
          typeflag: "L",
          mode: 0o644,
        }),
      );
      blocks.push(longNameBuf);
      const longPad = (512 - (longNameBuf.length % 512)) % 512;
      if (longPad > 0) {
        blocks.push(Buffer.alloc(longPad, 0));
      }
      blocks.push(
        makeTarHeader({
          name: entry.name.slice(0, 99),
          size: data.length,
          typeflag,
          mode: entry.mode ?? (typeflag === "5" ? 0o755 : 0o644),
          linkname: entry.linkname ?? "",
        }),
      );
    } else {
      blocks.push(
        makeTarHeader({
          name: entry.name,
          prefix: entry.prefix ?? "",
          size: data.length,
          typeflag,
          mode: entry.mode ?? (typeflag === "5" ? 0o755 : 0o644),
          linkname: entry.linkname ?? "",
        }),
      );
    }

    if (data.length > 0) {
      blocks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad > 0) {
        blocks.push(Buffer.alloc(pad, 0));
      }
    }
  }
  // Two 512-byte EOF zero blocks.
  blocks.push(Buffer.alloc(1024, 0));
  return Buffer.concat(blocks);
}

export function buildArBuffer(members) {
  const parts = [Buffer.from("!<arch>\n", "ascii")];
  for (const member of members) {
    const data = Buffer.from(member.data);
    const header = Buffer.alloc(60, 0x20);
    Buffer.from(member.name, "ascii").copy(header, 0, 0, 16);
    Buffer.from("0", "ascii").copy(header, 16);
    Buffer.from("0", "ascii").copy(header, 28);
    Buffer.from("0", "ascii").copy(header, 34);
    Buffer.from("100644", "ascii").copy(header, 40);
    Buffer.from(String(data.length), "ascii").copy(header, 48);
    header[58] = 0x60;
    header[59] = 0x0a;
    parts.push(header);
    parts.push(data);
    if (data.length % 2 === 1) {
      parts.push(Buffer.from("\n", "ascii"));
    }
  }
  return Buffer.concat(parts);
}

// ---------------------------------------------------------------------------
// Pure-Node self-signed X.509 certificate generator for offline HTTPS mocks
// ---------------------------------------------------------------------------

function derLength(len) {
  if (len < 0x80) {
    return Buffer.from([len]);
  }
  const bytes = [];
  let n = len;
  while (n > 0) {
    bytes.unshift(n & 0xff);
    n = Math.floor(n / 256);
  }
  bytes.unshift(0x80 | bytes.length);
  return Buffer.from(bytes);
}

function derTag(tag, content) {
  const body = Buffer.isBuffer(content) ? content : Buffer.from(content);
  return Buffer.concat([Buffer.from([tag]), derLength(body.length), body]);
}

function derSequence(items) {
  return derTag(0x30, Buffer.concat(items));
}

function derSet(items) {
  return derTag(0x31, Buffer.concat(items));
}

function derInteger(bufOrNum) {
  let buf;
  if (Buffer.isBuffer(bufOrNum)) {
    buf = bufOrNum;
  } else if (bufOrNum === 0) {
    buf = Buffer.from([0]);
  } else {
    const arr = [];
    let n = bufOrNum;
    while (n > 0) {
      arr.unshift(n & 0xff);
      n = Math.floor(n / 256);
    }
    buf = Buffer.from(arr);
  }
  let start = 0;
  while (start < buf.length - 1 && buf[start] === 0) {
    start += 1;
  }
  let trimmed = buf.subarray(start);
  if ((trimmed[0] & 0x80) !== 0) {
    trimmed = Buffer.concat([Buffer.from([0x00]), trimmed]);
  }
  return derTag(0x02, trimmed);
}

function derBitString(buf) {
  return derTag(0x03, Buffer.concat([Buffer.from([0x00]), buf]));
}

function derOid(oidStr) {
  const parts = oidStr.split(".").map((p) => Number.parseInt(p, 10));
  const out = [parts[0] * 40 + parts[1]];
  for (let i = 2; i < parts.length; i += 1) {
    let arc = parts[i];
    if (arc < 0x80) {
      out.push(arc);
    } else {
      const stack = [arc & 0x7f];
      arc = Math.floor(arc / 128);
      while (arc > 0) {
        stack.unshift((arc & 0x7f) | 0x80);
        arc = Math.floor(arc / 128);
      }
      out.push(...stack);
    }
  }
  return derTag(0x06, Buffer.from(out));
}

function derUtcTime(date) {
  const pad = (n) => String(n).padStart(2, "0");
  const yy = pad(date.getUTCFullYear() % 100);
  const mm = pad(date.getUTCMonth() + 1);
  const dd = pad(date.getUTCDate());
  const hh = pad(date.getUTCHours());
  const mi = pad(date.getUTCMinutes());
  const ss = pad(date.getUTCSeconds());
  return derTag(0x17, Buffer.from(`${yy}${mm}${dd}${hh}${mi}${ss}Z`, "ascii"));
}

export function generateSelfSignedCert(commonName = "Herald Test TV") {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
  });
  const spkiDer = publicKey.export({ type: "spki", format: "der" });
  const keyPem = privateKey.export({ type: "pkcs8", format: "pem" });

  // ecdsa-with-SHA256: 1.2.840.10045.4.3.2
  const sigAlg = derSequence([derOid("1.2.840.10045.4.3.2")]);
  const serial = derInteger(crypto.randomBytes(8));
  const cnAttr = derSequence([
    derOid("2.5.4.3"),
    derTag(0x0c, Buffer.from(commonName, "utf8")),
  ]);
  const name = derSequence([derSet([cnAttr])]);

  const notBefore = new Date(Date.now() - 60_000);
  const notAfter = new Date(Date.now() + 365 * 86_400_000);
  const validity = derSequence([derUtcTime(notBefore), derUtcTime(notAfter)]);

  const tbs = derSequence([
    derTag(0xa0, derInteger(2)), // v3
    serial,
    sigAlg,
    name,
    validity,
    name,
    spkiDer,
  ]);

  const signature = crypto.sign("sha256", tbs, privateKey);
  const certDer = derSequence([tbs, sigAlg, derBitString(signature)]);
  const b64 = certDer.toString("base64").match(/.{1,64}/g).join("\n");
  const certPem = `-----BEGIN CERTIFICATE-----\n${b64}\n-----END CERTIFICATE-----\n`;
  const certSha256 = crypto.createHash("sha256").update(certDer).digest("hex").toLowerCase();
  const pinSha256 = crypto.createHash("sha256").update(spkiDer).digest("base64");

  return { certPem, keyPem, certDer, certSha256, pinSha256 };
}
