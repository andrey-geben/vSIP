// vSIP protocol, JavaScript port for the Windows WebRTC client.
// Wire-compatible with android/.../core/SignalingCodec.kt and Identity.kt.

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

export function concatBytes(...parts) {
  const total = parts.reduce((sum, part) => sum + part.length, 0);
  const result = new Uint8Array(total);
  let offset = 0;
  for (const part of parts) {
    result.set(part, offset);
    offset += part.length;
  }
  return result;
}

export function base64UrlEncode(bytes) {
  let binary = "";
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return btoa(binary)
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/g, "");
}

export function base64UrlDecode(value) {
  if (typeof value !== "string") {
    throw new Error("Некорректное значение base64url");
  }
  const base64 = value.replace(/-/g, "+").replace(/_/g, "/");
  const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
  const binary = atob(padded);
  const result = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    result[i] = binary.charCodeAt(i);
  }
  return result;
}

function normalizeText(text) {
  return text.replace(/\r\n/g, "\n").replace(/\r/g, "\n").trim();
}

/**
 * Extract the canonical signed vSIP code from a full message.
 * Mirrors SignalingCodec.extractCode(): text before/after the code is ignored.
 */
export function extractCode(text) {
  if (typeof text !== "string") return null;
  const lines = normalizeText(text).split("\n");
  const start = lines.findIndex(
    (line) => line === "VSIP1-OFFER" || line === "VSIP1-ANSWER",
  );
  if (start < 0) return null;
  let signatureLine = -1;
  for (let i = start + 1; i < lines.length; i++) {
    if (lines[i].startsWith("sig=")) {
      signatureLine = i;
      break;
    }
  }
  if (signatureLine < 0) return null;
  return lines.slice(start, signatureLine + 1).join("\n");
}

function trimInteger(bytes) {
  let start = 0;
  while (start < bytes.length - 1 && bytes[start] === 0) start++;
  let value = bytes.slice(start);
  if (value[0] & 0x80) value = concatBytes(Uint8Array.of(0), value);
  return value;
}

/** WebCrypto returns r||s (64 bytes); Java/Android expects ASN.1 DER. */
export function rawSignatureToDer(raw) {
  if (raw.length !== 64) {
    throw new Error("Ожидалась подпись ECDSA P-256 из 64 байт");
  }
  const r = trimInteger(raw.slice(0, 32));
  const s = trimInteger(raw.slice(32));
  const length = 2 + r.length + 2 + s.length;
  if (length > 0x7f) throw new Error("Слишком длинная подпись ECDSA");
  return concatBytes(
    Uint8Array.of(0x30, length, 0x02, r.length),
    r,
    Uint8Array.of(0x02, s.length),
    s,
  );
}

/** Convert a DER ECDSA signature (from Android) to WebCrypto's r||s. */
export function derSignatureToRaw(der) {
  if (der[0] !== 0x30) throw new Error("Подпись не в формате DER");
  let offset = 1;
  let sequenceLength = der[offset++];
  if (sequenceLength & 0x80) {
    const count = sequenceLength & 0x7f;
    if (count < 1 || count > 2) throw new Error("Некорректная длина DER");
    sequenceLength = 0;
    for (let i = 0; i < count; i++) {
      sequenceLength = (sequenceLength << 8) | der[offset++];
    }
  }
  const sequenceEnd = offset + sequenceLength;
  const parts = [];
  for (let index = 0; index < 2; index++) {
    if (der[offset++] !== 0x02) throw new Error("Некорректное целое DER");
    let valueLength = der[offset++];
    if (valueLength & 0x80) {
      const count = valueLength & 0x7f;
      if (count < 1 || count > 2) throw new Error("Некорректная длина DER");
      valueLength = 0;
      for (let i = 0; i < count; i++) {
        valueLength = (valueLength << 8) | der[offset++];
      }
    }
    let value = der.slice(offset, offset + valueLength);
    offset += valueLength;
    while (value.length > 1 && value[0] === 0) value = value.slice(1);
    if (value.length > 32) throw new Error("Некорректная подпись ECDSA");
    const padded = new Uint8Array(32);
    padded.set(value, 32 - value.length);
    parts.push(padded);
  }
  if (offset !== sequenceEnd || sequenceEnd !== der.length) {
    throw new Error("Некорректная структура DER");
  }
  return concatBytes(parts[0], parts[1]);
}

async function deflateRaw(value) {
  // pipeThrough keeps the readable side consumed; awaiting writer.close()
  // before reading the readable side can deadlock on backpressure in Chrome.
  const stream = new Blob([textEncoder.encode(value)])
    .stream()
    .pipeThrough(new CompressionStream("deflate-raw"));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}

async function inflateRaw(bytes) {
  const stream = new Blob([bytes])
    .stream()
    .pipeThrough(new DecompressionStream("deflate-raw"));
  return textDecoder.decode(
    new Uint8Array(await new Response(stream).arrayBuffer()),
  );
}

async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
}

export async function offerHash(offerCode) {
  const canonical = extractCode(offerCode) ?? offerCode.trim();
  return sha256(textEncoder.encode(canonical));
}

export async function computeDeviceId(publicKeyBytes) {
  // CryptoUtil.deviceId(): first 8 bytes of SHA-256(SPKI), uppercase hex.
  const digest = await sha256(publicKeyBytes);
  return Array.from(digest.slice(0, 8))
    .map((byte) => byte.toString(16).padStart(2, "0").toUpperCase())
    .join("");
}

async function signBody(identity, header, fields) {
  let body = `${header}\n`;
  for (const [name, value] of fields) body += `${name}=${value}\n`;
  const raw = new Uint8Array(
    await crypto.subtle.sign(
      { name: "ECDSA", hash: "SHA-256" },
      identity.privateKey,
      textEncoder.encode(body),
    ),
  );
  return `${body}sig=${base64UrlEncode(rawSignatureToDer(raw))}`;
}

export async function createOfferCode(identity, sdp, options = {}) {
  const nonce = options.nonce ?? crypto.getRandomValues(new Uint8Array(16));
  const issuedAt = options.issuedAt ?? Date.now();
  const publicKey = new Uint8Array(identity.publicKeyBytes);
  const name = base64UrlEncode(textEncoder.encode(identity.displayName));
  return signBody(identity, "VSIP1-OFFER", [
    ["key", base64UrlEncode(publicKey)],
    ["name", name],
    ["nonce", base64UrlEncode(nonce)],
    ["time", String(issuedAt)],
    ["sdp", base64UrlEncode(await deflateRaw(sdp))],
  ]);
}

export async function createAnswerCode(
  identity,
  offerCode,
  sdp,
  options = {},
) {
  const nonce = options.nonce ?? crypto.getRandomValues(new Uint8Array(16));
  const issuedAt = options.issuedAt ?? Date.now();
  const publicKey = new Uint8Array(identity.publicKeyBytes);
  const name = base64UrlEncode(textEncoder.encode(identity.displayName));
  return signBody(identity, "VSIP1-ANSWER", [
    ["key", base64UrlEncode(publicKey)],
    ["name", name],
    ["nonce", base64UrlEncode(nonce)],
    ["time", String(issuedAt)],
    ["offer", base64UrlEncode(await offerHash(offerCode))],
    ["sdp", base64UrlEncode(await deflateRaw(sdp))],
  ]);
}

async function verifySignature(publicKeyBytes, data, signatureBytes) {
  try {
    const key = await crypto.subtle.importKey(
      "spki",
      publicKeyBytes,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
    const raw =
      signatureBytes.length === 64
        ? signatureBytes
        : derSignatureToRaw(signatureBytes);
    return await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      key,
      raw,
      data,
    );
  } catch {
    return false;
  }
}

/**
 * Parse and verify an offer or answer, also accepting the full messenger text.
 * expectedOfferHash is used by an offerer to verify answer binding.
 */
export async function parseInvite(text, expectedOfferHash = null) {
  const canonical = extractCode(text);
  if (!canonical) throw new Error("В тексте не найден код vSIP");

  const signatureMarker = "\nsig=";
  const signatureIndex = canonical.lastIndexOf(signatureMarker);
  if (signatureIndex <= 0) throw new Error("Некорректный формат кода");
  const body = canonical.slice(0, signatureIndex + 1);
  const signatureText = canonical.slice(
    signatureIndex + signatureMarker.length,
  );
  let signature;
  try {
    signature = base64UrlDecode(signatureText);
  } catch {
    throw new Error("Некорректная подпись");
  }

  const lines = body.slice(0, -1).split("\n");
  const header = lines[0];
  const kind = header === "VSIP1-OFFER"
    ? "offer"
    : header === "VSIP1-ANSWER"
      ? "answer"
      : null;
  if (!kind) throw new Error("Это не offer/answer-код vSIP");

  const fields = {};
  for (const line of lines.slice(1)) {
    const equal = line.indexOf("=");
    if (equal <= 0) throw new Error("Некорректное поле кода");
    fields[line.slice(0, equal)] = line.slice(equal + 1);
  }

  const required = (name) => {
    if (!(name in fields)) throw new Error(`В коде отсутствует поле ${name}`);
    return fields[name];
  };
  const publicKeyBytes = base64UrlDecode(required("key"));
  if (
    !(await verifySignature(
      publicKeyBytes,
      textEncoder.encode(body),
      signature,
    ))
  ) {
    throw new Error("Подпись кода неверна");
  }

  const issuedAt = Number(required("time"));
  if (!Number.isFinite(issuedAt)) throw new Error("Некорректное время");
  let offerHashBytes = null;
  if (kind === "answer") {
    offerHashBytes = base64UrlDecode(required("offer"));
    if (expectedOfferHash && !equalBytes(offerHashBytes, expectedOfferHash)) {
      throw new Error("Answer относится к другому offer");
    }
  }

  let sdp;
  try {
    sdp = await inflateRaw(base64UrlDecode(required("sdp")));
  } catch {
    throw new Error("Не удалось распаковать SDP");
  }

  return {
    kind,
    code: canonical,
    fields,
    publicKeyBytes,
    displayName: textDecoder
      .decode(base64UrlDecode(required("name")))
      .slice(0, 128),
    deviceId: await computeDeviceId(publicKeyBytes),
    nonce: base64UrlDecode(required("nonce")),
    issuedAt,
    offerHash: offerHashBytes,
    sdp,
  };
}

export function equalBytes(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  let result = 0;
  for (let i = 0; i < a.length; i++) result |= a[i] ^ b[i];
  return result === 0;
}

export async function safetyCode(publicKeyA, publicKeyB) {
  const parts = [base64UrlEncode(publicKeyA), base64UrlEncode(publicKeyB)]
    .sort();
  const digest = await sha256(textEncoder.encode(`${parts[0]}|${parts[1]}`));
  const value =
    ((digest[0] << 24) |
      (digest[1] << 16) |
      (digest[2] << 8) |
      digest[3]) >>>
    0;
  return String(value % 1_000_000).padStart(6, "0");
}
