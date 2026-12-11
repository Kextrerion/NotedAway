// Verifies the ID token that "Sign in with Google" gives the web app.
// No library needed: fetch Google's public keys and check the RS256 signature with WebCrypto.

import { HttpError, base64UrlDecode } from "./http.ts";

const GOOGLE_CERTS_URL = "https://www.googleapis.com/oauth2/v3/certs";
const GOOGLE_ISSUERS = new Set(["accounts.google.com", "https://accounts.google.com"]);
const CLOCK_SKEW_SECONDS = 60;

export interface GoogleProfile {
  sub: string;
  email: string;
  name: string;
  picture: string;
}

interface GoogleJwk extends JsonWebKey {
  kid: string;
}

let keyCache: { keys: Map<string, CryptoKey>; expiresAt: number } | null = null;

async function loadKeys(force = false): Promise<Map<string, CryptoKey>> {
  if (!force && keyCache && keyCache.expiresAt > Date.now()) return keyCache.keys;
  let res: Response;
  try {
    res = await fetch(GOOGLE_CERTS_URL);
  } catch {
    throw new HttpError(502, "Could not reach Google to check the sign-in");
  }
  if (!res.ok) throw new HttpError(502, "Could not reach Google to check the sign-in");
  const data = (await res.json()) as { keys?: GoogleJwk[] };
  const keys = new Map<string, CryptoKey>();
  for (const jwk of data.keys ?? []) {
    if (jwk.kty !== "RSA" || !jwk.kid || !jwk.n || !jwk.e) continue;
    const key = await crypto.subtle.importKey(
      "jwk",
      { kty: "RSA", n: jwk.n, e: jwk.e, alg: "RS256", ext: true },
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["verify"],
    );
    keys.set(jwk.kid, key);
  }
  const maxAge = Number(/max-age=(\d+)/.exec(res.headers.get("cache-control") ?? "")?.[1] ?? 3600);
  keyCache = { keys, expiresAt: Date.now() + Math.min(maxAge, 86400) * 1000 };
  return keys;
}

function decodeJsonPart(part: string): Record<string, unknown> {
  try {
    return JSON.parse(new TextDecoder().decode(base64UrlDecode(part)));
  } catch {
    throw new HttpError(401, "Google sign-in token is malformed");
  }
}

export async function verifyGoogleIdToken(token: string, clientId: string): Promise<GoogleProfile> {
  const parts = token.split(".");
  if (parts.length !== 3) throw new HttpError(401, "Google sign-in token is malformed");
  const header = decodeJsonPart(parts[0]);
  if (header.alg !== "RS256" || typeof header.kid !== "string") {
    throw new HttpError(401, "Google sign-in token uses an unexpected algorithm");
  }

  let key = (await loadKeys()).get(header.kid);
  if (!key) key = (await loadKeys(true)).get(header.kid); // Google rotated its keys
  if (!key) throw new HttpError(401, "Google sign-in token was signed by an unknown key");

  let signature: Uint8Array;
  try {
    signature = base64UrlDecode(parts[2]);
  } catch {
    throw new HttpError(401, "Google sign-in token is malformed");
  }
  const valid = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    key,
    signature,
    new TextEncoder().encode(`${parts[0]}.${parts[1]}`),
  );
  if (!valid) throw new HttpError(401, "Google sign-in token has a bad signature");

  const p = decodeJsonPart(parts[1]);
  const now = Date.now() / 1000;
  if (typeof p.iss !== "string" || !GOOGLE_ISSUERS.has(p.iss)) {
    throw new HttpError(401, "Google sign-in token has the wrong issuer");
  }
  if (p.aud !== clientId) throw new HttpError(401, "Google sign-in token is for a different app");
  if (typeof p.exp !== "number" || p.exp < now - CLOCK_SKEW_SECONDS) {
    throw new HttpError(401, "Google sign-in expired, please sign in again");
  }
  if (typeof p.iat === "number" && p.iat > now + CLOCK_SKEW_SECONDS) {
    throw new HttpError(401, "Google sign-in token is not valid yet");
  }
  if (typeof p.sub !== "string" || p.sub === "") throw new HttpError(401, "Google sign-in token has no user");
  if (typeof p.email !== "string" || p.email_verified === false) {
    throw new HttpError(401, "Your Google account email is not verified");
  }

  return {
    sub: p.sub,
    email: p.email,
    name: typeof p.name === "string" ? p.name : "",
    picture: typeof p.picture === "string" ? p.picture : "",
  };
}

/** For tests only. */
export function resetGoogleKeyCache(): void {
  keyCache = null;
}
