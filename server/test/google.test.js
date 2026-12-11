// Unit tests for the Google ID token check, with our own RSA key standing in for Google's.

import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { verifyGoogleIdToken, resetGoogleKeyCache } from "../src/google.ts";

const CLIENT_ID = "123-test.apps.googleusercontent.com";
const realFetch = globalThis.fetch;
let keyPair;
let publicJwk;

function b64url(input) {
  const bytes = typeof input === "string" ? new TextEncoder().encode(input) : new Uint8Array(input);
  return Buffer.from(bytes).toString("base64url");
}

async function makeToken(claims, { kid = "test-key", alg = "RS256", key } = {}) {
  const header = b64url(JSON.stringify({ alg, kid, typ: "JWT" }));
  const payload = b64url(JSON.stringify(claims));
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key ?? keyPair.privateKey, new TextEncoder().encode(`${header}.${payload}`));
  return `${header}.${payload}.${b64url(sig)}`;
}

function goodClaims(overrides = {}) {
  const now = Math.floor(Date.now() / 1000);
  return {
    iss: "https://accounts.google.com",
    aud: CLIENT_ID,
    sub: "1234567890",
    email: "steve@example.com",
    email_verified: true,
    name: "Steve",
    picture: "https://lh3.googleusercontent.com/a/x",
    iat: now,
    exp: now + 3600,
    ...overrides,
  };
}

async function newKey() {
  return crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"],
  );
}

beforeEach(async () => {
  keyPair = await newKey();
  publicJwk = { ...(await crypto.subtle.exportKey("jwk", keyPair.publicKey)), kid: "test-key", use: "sig", alg: "RS256" };
  resetGoogleKeyCache();
  globalThis.fetch = async (url) => {
    assert.equal(String(url), "https://www.googleapis.com/oauth2/v3/certs");
    return new Response(JSON.stringify({ keys: [publicJwk] }), {
      headers: { "content-type": "application/json", "cache-control": "public, max-age=1000" },
    });
  };
});

afterEach(() => {
  globalThis.fetch = realFetch;
});

test("accepts a valid token", async () => {
  const profile = await verifyGoogleIdToken(await makeToken(goodClaims()), CLIENT_ID);
  assert.deepEqual(profile, {
    sub: "1234567890",
    email: "steve@example.com",
    name: "Steve",
    picture: "https://lh3.googleusercontent.com/a/x",
  });
});

test("rejects tokens for another app, issuer, or that expired", async () => {
  await assert.rejects(verifyGoogleIdToken(await makeToken(goodClaims({ aud: "other" })), CLIENT_ID), /different app/);
  await assert.rejects(verifyGoogleIdToken(await makeToken(goodClaims({ iss: "evil.com" })), CLIENT_ID), /issuer/);
  const past = Math.floor(Date.now() / 1000) - 7200;
  await assert.rejects(verifyGoogleIdToken(await makeToken(goodClaims({ exp: past })), CLIENT_ID), /expired/);
  await assert.rejects(
    verifyGoogleIdToken(await makeToken(goodClaims({ email_verified: false })), CLIENT_ID),
    /not verified/,
  );
});

test("rejects a forged signature or tampered payload", async () => {
  const otherKey = await newKey();
  await assert.rejects(
    verifyGoogleIdToken(await makeToken(goodClaims(), { key: otherKey.privateKey }), CLIENT_ID),
    /bad signature/,
  );
  const token = await makeToken(goodClaims());
  const [h, , s] = token.split(".");
  const forgedPayload = b64url(JSON.stringify(goodClaims({ sub: "someone-else" })));
  await assert.rejects(verifyGoogleIdToken(`${h}.${forgedPayload}.${s}`, CLIENT_ID), /bad signature/);
});

test("rejects unknown keys, other algorithms and junk", async () => {
  await assert.rejects(verifyGoogleIdToken(await makeToken(goodClaims(), { kid: "nope" }), CLIENT_ID), /unknown key/);
  const none = `${b64url(JSON.stringify({ alg: "none", kid: "test-key" }))}.${b64url(JSON.stringify(goodClaims()))}.`;
  await assert.rejects(verifyGoogleIdToken(none, CLIENT_ID), /algorithm/);
  await assert.rejects(verifyGoogleIdToken("not-a-token", CLIENT_ID), /malformed/);
});
