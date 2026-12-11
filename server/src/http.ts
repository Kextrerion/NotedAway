// Small HTTP and crypto helpers shared by the API.

export class HttpError extends Error {
  status: number;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

const API_HEADERS = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
  "x-content-type-options": "nosniff",
};

export function json(data: unknown, status = 200, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...API_HEADERS, ...extra } });
}

export function noContent(extra: Record<string, string> = {}): Response {
  return new Response(null, { status: 204, headers: { "cache-control": "no-store", ...extra } });
}

const MAX_BODY_BYTES = 32 * 1024;

export async function readJson(req: Request): Promise<Record<string, unknown>> {
  const length = Number(req.headers.get("content-length") ?? "0");
  if (length > MAX_BODY_BYTES) throw new HttpError(413, "Request body too large");
  const text = await req.text();
  if (text.length > MAX_BODY_BYTES) throw new HttpError(413, "Request body too large");
  if (text.trim() === "") return {};
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    throw new HttpError(400, "Body must be JSON");
  }
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new HttpError(400, "Body must be a JSON object");
  }
  return value as Record<string, unknown>;
}

// ---- field validation -------------------------------------------------------

export function optString(
  body: Record<string, unknown>,
  key: string,
  max: number,
  { allowEmpty = true, trim = true } = {},
): string | undefined {
  const v = body[key];
  if (v === undefined || v === null) return undefined;
  if (typeof v !== "string") throw new HttpError(400, `${key} must be text`);
  // Strip control characters except newline and tab, which notes may use.
  let s = v.replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "");
  if (trim) s = s.trim();
  if (!allowEmpty && s === "") throw new HttpError(400, `${key} cannot be empty`);
  if (s.length > max) throw new HttpError(400, `${key} is too long (max ${max} characters)`);
  return s;
}

export function reqString(body: Record<string, unknown>, key: string, max: number): string {
  const s = optString(body, key, max, { allowEmpty: false });
  if (s === undefined) throw new HttpError(400, `${key} is required`);
  return s;
}

export function optBool(body: Record<string, unknown>, key: string): boolean | undefined {
  const v = body[key];
  if (v === undefined || v === null) return undefined;
  if (typeof v !== "boolean") throw new HttpError(400, `${key} must be true or false`);
  return v;
}

export function optNumber(body: Record<string, unknown>, key: string): number | undefined {
  const v = body[key];
  if (v === undefined || v === null) return undefined;
  if (typeof v !== "number" || !Number.isFinite(v) || Math.abs(v) > 1e12) {
    throw new HttpError(400, `${key} must be a number`);
  }
  return v;
}

const ID_PATTERN = /^[A-Za-z0-9_-]{8,64}$/;

/** Clients may pick their own ids so they can show new things before the server answers. */
export function clientIdOrNew(body: Record<string, unknown>): string {
  const v = body.id;
  if (v === undefined || v === null) return crypto.randomUUID();
  if (typeof v !== "string" || !ID_PATTERN.test(v)) throw new HttpError(400, "id is not valid");
  return v;
}

export function isValidId(id: string): boolean {
  return ID_PATTERN.test(id);
}

// ---- crypto -----------------------------------------------------------------

export function base64UrlEncode(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function base64UrlDecode(s: string): Uint8Array {
  const b64 = s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function randomToken(bytes = 32): string {
  const a = new Uint8Array(bytes);
  crypto.getRandomValues(a);
  return base64UrlEncode(a);
}

export async function sha256Hex(s: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

// No 0/O or 1/I, so codes are easy to read off a Minecraft screen.
const CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

export function randomLinkCode(): string {
  const a = new Uint8Array(8);
  crypto.getRandomValues(a);
  // 256 is a multiple of 32, so this has no modulo bias.
  return [...a].map((b) => CODE_ALPHABET[b % CODE_ALPHABET.length]).join("");
}

/** "abcd-efgh", "ABCD EFGH" and "abcdefgh" all mean the same code. */
export function normalizeLinkCode(input: string): string {
  return input.toUpperCase().replace(/[^A-Z0-9]/g, "");
}
