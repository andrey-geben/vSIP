import test from "node:test";
import assert from "node:assert/strict";
import nodeCrypto from "node:crypto";
import { readFileSync } from "node:fs";
import {
  base64UrlDecode,
  base64UrlEncode,
  createAnswerCode,
  createOfferCode,
  derSignatureToRaw,
  extractCode,
  offerHash,
  parseInvite,
  rawSignatureToDer,
  safetyCode,
} from "../protocol.js";

const SAMPLE_SDP = [
  "v=0",
  "o=- 123456789 2 IN IP4 127.0.0.1",
  "s=vSIP desktop test",
  "t=0 0",
  "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
  "c=IN IP4 0.0.0.0",
  "a=ice-ufrag=test",
  "a=ice-pwd=testpassword",
  "a=fingerprint:sha-256 00:11:22",
  "a=sendrecv",
  "",
].join("\r\n");

async function identity(name) {
  const pair = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const publicKeyBytes = new Uint8Array(
    await crypto.subtle.exportKey("spki", pair.publicKey),
  );
  return {
    privateKey: pair.privateKey,
    publicKey: pair.publicKey,
    publicKeyBytes,
    displayName: name,
  };
}

function rawSignatureFromCode(code) {
  const marker = "\nsig=";
  const index = code.lastIndexOf(marker);
  const der = base64UrlDecode(code.slice(index + marker.length));
  return { body: code.slice(0, index + 1), der };
}

test("offer round-trip keeps SDP and verifies with Node's DER verifier", async () => {
  const alice = await identity("Алиса");
  const code = await createOfferCode(alice, SAMPLE_SDP, {
    issuedAt: 1_797_000_000_000,
    nonce: new Uint8Array(16).fill(7),
  });
  assert.ok(code.startsWith("VSIP1-OFFER\n"));
  assert.ok(code.includes("\nname="));

  const parsed = await parseInvite(code);
  assert.equal(parsed.kind, "offer");
  assert.equal(parsed.code, code);
  assert.equal(parsed.displayName, "Алиса");
  assert.equal(parsed.sdp, SAMPLE_SDP);
  assert.equal(parsed.issuedAt, 1_797_000_000_000);
  assert.equal(parsed.deviceId.length, 16);
  assert.match(parsed.deviceId, /^[0-9A-F]+$/);
  assert.equal(parsed.publicKeyBytes.length, 91);

  const { body, der } = rawSignatureFromCode(code);
  const publicKey = nodeCrypto.createPublicKey({
    key: Buffer.from(alice.publicKeyBytes),
    format: "der",
    type: "spki",
  });
  assert.equal(
    nodeCrypto.verify(
      "sha256",
      Buffer.from(body, "utf8"),
      publicKey,
      Buffer.from(der),
    ),
    true,
  );
});

test("answer binds to canonical offer and verifies with full invitation text", async () => {
  const alice = await identity("Алиса");
  const bob = await identity("Bob");
  const offerCode = await createOfferCode(alice, SAMPLE_SDP);
  const offerWithFooter = [
    "Приглашение в vSIP",
    "",
    offerCode,
    "",
    "Скачать vSIP: https://example.invalid/vsip.apk",
  ].join("\r\n");

  const answerCode = await createAnswerCode(
    bob,
    offerWithFooter,
    SAMPLE_SDP,
  );
  const parsed = await parseInvite(
    `Ответ:\n${answerCode}\n`,
    await offerHash(offerCode),
  );
  assert.equal(parsed.kind, "answer");
  assert.equal(parsed.code, answerCode);
  assert.equal(parsed.displayName, "Bob");
  assert.equal(parsed.sdp, SAMPLE_SDP);
  assert.deepEqual(parsed.offerHash, await offerHash(offerCode));
});

test("answer for another offer is rejected", async () => {
  const alice = await identity("Алиса");
  const bob = await identity("Bob");
  const first = await createOfferCode(alice, SAMPLE_SDP);
  const second = await createOfferCode(alice, SAMPLE_SDP);
  const answer = await createAnswerCode(bob, first, SAMPLE_SDP);
  await assert.rejects(
    parseInvite(answer, await offerHash(second)),
    /другому offer/,
  );
});

test("tampered offer signature is rejected", async () => {
  const alice = await identity("Алиса");
  const code = await createOfferCode(alice, SAMPLE_SDP);
  const tampered = code.slice(0, -4) + "AAAA";
  await assert.rejects(parseInvite(tampered), /Подпись/);
});

test("extractCode accepts CRLF text, prefix and download footer", async () => {
  const alice = await identity("Алиса");
  const code = await createOfferCode(alice, SAMPLE_SDP);
  const message = `Привет!\r\n\r\n${code.replaceAll("\n", "\r\n")}\r\n\r\nСсылка ниже.`;
  assert.equal(extractCode(message), code);
});

test("DER and WebCrypto raw ECDSA signatures round-trip", async () => {
  const pair = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const data = new TextEncoder().encode("vsip signature test");
  const raw = new Uint8Array(
    await crypto.subtle.sign(
      { name: "ECDSA", hash: "SHA-256" },
      pair.privateKey,
      data,
    ),
  );
  assert.equal(raw.length, 64);
  const der = rawSignatureToDer(raw);
  assert.equal(der[0], 0x30);
  assert.deepEqual(derSignatureToRaw(der), raw);
  assert.equal(
    await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      pair.publicKey,
      derSignatureToRaw(der),
      data,
    ),
    true,
  );
});

test("safety code is six digits and symmetric", async () => {
  const alice = await identity("Алиса");
  const bob = await identity("Bob");
  const first = await safetyCode(alice.publicKeyBytes, bob.publicKeyBytes);
  const second = await safetyCode(bob.publicKeyBytes, alice.publicKeyBytes);
  assert.match(first, /^\d{6}$/);
  assert.equal(first, second);
});

test("base64url is unpadded and reversible", () => {
  const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255]);
  const encoded = base64UrlEncode(bytes);
  assert.ok(!encoded.includes("="));
  assert.deepEqual(base64UrlDecode(encoded), bytes);
});

test("an offer actually generated by the Android app is accepted", async () => {
  // Captured from the release Android app: VSIP1-OFFER, ECDSA signature in
  // Java/Android DER format, deflate-raw SDP and UTF-8 device name.
  const androidOffer = readFileSync(
    new URL("./fixtures/android-offer.txt", import.meta.url),
    "utf8",
  ).trim();
  const parsed = await parseInvite(androidOffer);
  assert.equal(parsed.kind, "offer");
  assert.equal(parsed.code, androidOffer);
  assert.match(parsed.displayName, /Android/);
  assert.equal(parsed.publicKeyBytes.length, 91);
  assert.match(parsed.sdp, /m=application .* webrtc-datachannel/);
});
