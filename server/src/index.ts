// NotedAway API. Everything under /api/* lands here; other paths are the web app (see web.ts).
//
// Sync model, kept deliberately light:
//  * every change bumps users.rev and is written immediately;
//  * clients poll GET /api/sync?rev=N about every 5 minutes and get an empty 204 when nothing changed.

import { verifyGoogleIdToken } from "./google.ts";
import {
  HttpError,
  clientIdOrNew,
  isValidId,
  json,
  noContent,
  normalizeLinkCode,
  optBool,
  optNumber,
  optString,
  randomLinkCode,
  randomToken,
  readJson,
  reqString,
  sha256Hex,
} from "./http.ts";
import { serveWeb } from "./web.ts";

export interface Env {
  DB: D1Database;
  GOOGLE_CLIENT_ID?: string;
  /** "true" enables /api/auth/dev on localhost, for development without Google. */
  DEV_LOGIN?: string;
}

const MINUTE = 60_000;
const DAY = 24 * 60 * MINUTE;
const SESSION_TTL = { web: 90 * DAY, minecraft: 365 * DAY } as const;
const TOUCH_EVERY = 6 * 60 * MINUTE; // write last_used_at at most this often
const LINK_TTL = 10 * MINUTE;
const SYNC_INTERVAL_SECONDS = 300;

const LIMITS = { plans: 200, itemsPerPlan: 500, title: 100, note: 4000, itemText: 300, label: 60 };

type SessionKind = keyof typeof SESSION_TTL;

interface Auth {
  userId: string;
  sessionId: string;
  kind: SessionKind;
}

interface UserRow {
  id: string;
  email: string;
  name: string;
  picture: string;
  rev: number;
}

interface PlanRow {
  id: string;
  user_id: string;
  title: string;
  note: string;
  position: number;
  created_at: number;
  updated_at: number;
}

interface ItemRow {
  id: string;
  plan_id: string;
  user_id: string;
  text: string;
  done: number;
  position: number;
  created_at: number;
  updated_at: number;
}

// ---- entry point --------------------------------------------------------------

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    const url = new URL(req.url);
    if (!url.pathname.startsWith("/api/")) return serveWeb(req, url);
    try {
      return await route(req, env, url);
    } catch (err) {
      if (err instanceof HttpError) return json({ error: err.message }, err.status);
      console.error(err);
      return json({ error: "Something went wrong on the server" }, 500);
    }
  },
} satisfies ExportedHandler<Env>;

type Handler = (ctx: Ctx) => Promise<Response>;

interface Ctx {
  req: Request;
  env: Env;
  url: URL;
  params: string[];
  auth: Auth; // only meaningful on routes that require it
}

// [method, path pattern, handler, who may call it]
const ROUTES: [string, RegExp, Handler, "public" | "user" | "web"][] = [
  ["GET", /^\/api\/config$/, getConfig, "public"],
  ["POST", /^\/api\/auth\/google$/, loginWithGoogle, "public"],
  ["POST", /^\/api\/auth\/dev$/, loginDev, "public"],
  ["POST", /^\/api\/auth\/logout$/, logout, "user"],
  ["GET", /^\/api\/me$/, getMe, "user"],
  ["DELETE", /^\/api\/sessions\/([^/]+)$/, revokeSession, "web"],

  ["POST", /^\/api\/link\/start$/, linkStart, "public"],
  ["POST", /^\/api\/link\/poll$/, linkPoll, "public"],
  ["GET", /^\/api\/link\/info$/, linkInfo, "web"],
  ["POST", /^\/api\/link\/confirm$/, linkConfirm, "web"],

  ["GET", /^\/api\/sync$/, sync, "user"],
  ["POST", /^\/api\/plans$/, createPlan, "user"],
  ["PATCH", /^\/api\/plans\/([^/]+)$/, updatePlan, "user"],
  ["DELETE", /^\/api\/plans\/([^/]+)$/, deletePlan, "user"],
  ["POST", /^\/api\/plans\/([^/]+)\/items$/, createItem, "user"],
  ["POST", /^\/api\/plans\/([^/]+)\/clear-done$/, clearDone, "user"],
  ["PATCH", /^\/api\/items\/([^/]+)$/, updateItem, "user"],
  ["DELETE", /^\/api\/items\/([^/]+)$/, deleteItem, "user"],
];

async function route(req: Request, env: Env, url: URL): Promise<Response> {
  let pathMatched = false;
  for (const [method, pattern, handler, access] of ROUTES) {
    const m = pattern.exec(url.pathname);
    if (!m) continue;
    pathMatched = true;
    if (method !== req.method) continue;
    const params = m.slice(1).map(decodeURIComponent);
    let auth = { userId: "", sessionId: "", kind: "web" } as Auth;
    if (access !== "public") {
      auth = await authenticate(req, env);
      if (access === "web" && auth.kind !== "web") {
        throw new HttpError(403, "Do this from the NotedAway app, not from Minecraft");
      }
    }
    return handler({ req, env, url, params, auth });
  }
  throw new HttpError(pathMatched ? 405 : 404, pathMatched ? "Method not allowed" : "Not found");
}

// ---- sessions -----------------------------------------------------------------

async function authenticate(req: Request, env: Env): Promise<Auth> {
  const header = req.headers.get("authorization") ?? "";
  const token = /^Bearer\s+(\S+)$/i.exec(header)?.[1];
  if (!token) throw new HttpError(401, "Please sign in");
  const row = await env.DB.prepare(
    "SELECT id, user_id, kind, last_used_at, expires_at FROM sessions WHERE token_hash = ?",
  )
    .bind(await sha256Hex(token))
    .first<{ id: string; user_id: string; kind: SessionKind; last_used_at: number; expires_at: number }>();
  const now = Date.now();
  if (!row || row.expires_at < now) throw new HttpError(401, "Your sign-in expired, please sign in again");
  if (now - row.last_used_at > TOUCH_EVERY) {
    // Sliding expiry, written rarely so polling stays cheap.
    await env.DB.prepare("UPDATE sessions SET last_used_at = ?, expires_at = ? WHERE id = ?")
      .bind(now, now + SESSION_TTL[row.kind], row.id)
      .run();
  }
  return { userId: row.user_id, sessionId: row.id, kind: row.kind };
}

async function createSession(env: Env, userId: string, kind: SessionKind, label: string): Promise<string> {
  const token = randomToken();
  const now = Date.now();
  await env.DB.batch([
    env.DB.prepare("DELETE FROM sessions WHERE user_id = ? AND expires_at < ?").bind(userId, now),
    env.DB.prepare(
      "INSERT INTO sessions (id, token_hash, user_id, kind, label, created_at, last_used_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
    ).bind(randomToken(9), await sha256Hex(token), userId, kind, label, now, now, now + SESSION_TTL[kind]),
  ]);
  return token;
}

function describeBrowser(ua: string): string {
  const os = /Android/.test(ua)
    ? "Android"
    : /iPhone|iPad|iPod/.test(ua)
      ? "iPhone/iPad"
      : /Windows/.test(ua)
        ? "Windows"
        : /Mac OS X/.test(ua)
          ? "Mac"
          : /Linux|CrOS/.test(ua)
            ? "Linux"
            : "";
  const browser = /Edg\//.test(ua)
    ? "Edge"
    : /Firefox\//.test(ua)
      ? "Firefox"
      : /Chrome\//.test(ua)
        ? "Chrome"
        : /Safari\//.test(ua)
          ? "Safari"
          : "Browser";
  return os ? `${browser} on ${os}` : browser;
}

function publicUser(u: Pick<UserRow, "email" | "name" | "picture">) {
  return { email: u.email, name: u.name, picture: u.picture };
}

// ---- auth routes ------------------------------------------------------------------

async function getConfig({ env }: Ctx): Promise<Response> {
  return json({
    googleClientId: env.GOOGLE_CLIENT_ID ?? "",
    devLogin: devLoginAllowed(env, null),
    syncIntervalSeconds: SYNC_INTERVAL_SECONDS,
  });
}

async function upsertUser(env: Env, id: string, email: string, name: string, picture: string): Promise<void> {
  await env.DB.prepare(
    `INSERT INTO users (id, email, name, picture, created_at) VALUES (?, ?, ?, ?, ?)
     ON CONFLICT(id) DO UPDATE SET email = excluded.email, name = excluded.name, picture = excluded.picture`,
  )
    .bind(id, email, name, picture, Date.now())
    .run();
}

async function loginWithGoogle({ req, env }: Ctx): Promise<Response> {
  if (!env.GOOGLE_CLIENT_ID) throw new HttpError(500, "The server has no GOOGLE_CLIENT_ID configured");
  const body = await readJson(req);
  const credential = reqString(body, "credential", 8192);
  const profile = await verifyGoogleIdToken(credential, env.GOOGLE_CLIENT_ID);
  const userId = `g_${profile.sub}`;
  await upsertUser(env, userId, profile.email, profile.name, profile.picture);
  const token = await createSession(env, userId, "web", describeBrowser(req.headers.get("user-agent") ?? ""));
  return json({ token, user: publicUser(profile) });
}

function devLoginAllowed(env: Env, url: URL | null): boolean {
  if (env.DEV_LOGIN !== "true") return false;
  return url === null || ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
}

async function loginDev({ req, env, url }: Ctx): Promise<Response> {
  if (!devLoginAllowed(env, url)) throw new HttpError(404, "Not found");
  const body = await readJson(req);
  const email = reqString(body, "email", 120).toLowerCase();
  const userId = `dev_${(await sha256Hex(email)).slice(0, 24)}`;
  const name = email.split("@")[0];
  await upsertUser(env, userId, email, name, "");
  const token = await createSession(env, userId, "web", `Dev login (${describeBrowser(req.headers.get("user-agent") ?? "")})`);
  return json({ token, user: { email, name, picture: "" } });
}

async function logout({ env, auth }: Ctx): Promise<Response> {
  await env.DB.prepare("DELETE FROM sessions WHERE id = ?").bind(auth.sessionId).run();
  return noContent();
}

async function getMe({ env, auth }: Ctx): Promise<Response> {
  const [userRes, sessionsRes] = await env.DB.batch([
    env.DB.prepare("SELECT email, name, picture FROM users WHERE id = ?").bind(auth.userId),
    env.DB.prepare(
      "SELECT id, kind, label, created_at, last_used_at FROM sessions WHERE user_id = ? AND expires_at > ? ORDER BY created_at DESC",
    ).bind(auth.userId, Date.now()),
  ]);
  const user = userRes.results[0] as Pick<UserRow, "email" | "name" | "picture"> | undefined;
  if (!user) throw new HttpError(401, "Please sign in");
  const sessions = (sessionsRes.results as { id: string; kind: string; label: string; created_at: number; last_used_at: number }[]).map(
    (s) => ({
      id: s.id,
      kind: s.kind,
      label: s.label,
      createdAt: s.created_at,
      lastUsedAt: s.last_used_at,
      current: s.id === auth.sessionId,
    }),
  );
  return json({ user: publicUser(user), sessions });
}

async function revokeSession({ env, auth, params }: Ctx): Promise<Response> {
  await env.DB.prepare("DELETE FROM sessions WHERE id = ? AND user_id = ?").bind(params[0], auth.userId).run();
  return noContent();
}

// ---- linking Minecraft ---------------------------------------------------------------
// 1. The mod calls /link/start and shows the code (and can open the link in a browser).
// 2. The player confirms the code in the web app while signed in with Google.
// 3. The mod polls /link/poll with its secret and receives its own long-lived token.

async function linkStart({ req, env, url }: Ctx): Promise<Response> {
  const body = await readJson(req);
  const label = optString(body, "label", LIMITS.label) || "Minecraft";
  const now = Date.now();
  const code = randomLinkCode();
  const secret = randomToken();
  await env.DB.batch([
    env.DB.prepare("DELETE FROM link_codes WHERE expires_at < ?").bind(now),
    env.DB.prepare(
      "INSERT INTO link_codes (code, secret_hash, label, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
    ).bind(code, await sha256Hex(secret), label, now, now + LINK_TTL),
  ]);
  return json({
    code: `${code.slice(0, 4)}-${code.slice(4)}`,
    secret,
    url: `${url.origin}/link?code=${code}`,
    expiresInSeconds: LINK_TTL / 1000,
    pollIntervalSeconds: 3,
  });
}

async function linkPoll({ req, env }: Ctx): Promise<Response> {
  const body = await readJson(req);
  const code = normalizeLinkCode(reqString(body, "code", 20));
  const secret = reqString(body, "secret", 100);
  const row = await env.DB.prepare("SELECT * FROM link_codes WHERE code = ?").bind(code).first<{
    secret_hash: string;
    label: string;
    user_id: string | null;
    expires_at: number;
  }>();
  if (!row || row.expires_at < Date.now() || row.secret_hash !== (await sha256Hex(secret))) {
    return json({ status: "expired" }, 410);
  }
  if (!row.user_id) return json({ status: "pending" });

  // Delete first so the token can only ever be collected once.
  const deleted = await env.DB.prepare("DELETE FROM link_codes WHERE code = ? AND user_id IS NOT NULL").bind(code).run();
  if (deleted.meta.changes !== 1) return json({ status: "expired" }, 410);
  const token = await createSession(env, row.user_id, "minecraft", row.label);
  const user = await env.DB.prepare("SELECT email, name, picture FROM users WHERE id = ?").bind(row.user_id).first<UserRow>();
  return json({ status: "linked", token, user: user ? publicUser(user) : null });
}

async function findOpenLinkCode(env: Env, rawCode: string) {
  const code = normalizeLinkCode(rawCode);
  const row = await env.DB.prepare("SELECT code, label, user_id, expires_at FROM link_codes WHERE code = ?")
    .bind(code)
    .first<{ code: string; label: string; user_id: string | null; expires_at: number }>();
  if (!row || row.expires_at < Date.now() || row.user_id) {
    throw new HttpError(404, "That code is wrong or expired. Get a new one in Minecraft.");
  }
  return row;
}

async function linkInfo({ env, url }: Ctx): Promise<Response> {
  const row = await findOpenLinkCode(env, url.searchParams.get("code") ?? "");
  return json({ label: row.label, expiresInSeconds: Math.round((row.expires_at - Date.now()) / 1000) });
}

async function linkConfirm({ req, env, auth }: Ctx): Promise<Response> {
  const body = await readJson(req);
  const row = await findOpenLinkCode(env, reqString(body, "code", 20));
  const res = await env.DB.prepare("UPDATE link_codes SET user_id = ? WHERE code = ? AND user_id IS NULL")
    .bind(auth.userId, row.code)
    .run();
  if (res.meta.changes !== 1) throw new HttpError(404, "That code is wrong or expired. Get a new one in Minecraft.");
  return json({ label: row.label });
}

// ---- plans and items -----------------------------------------------------------------

function planJson(p: PlanRow, items: ItemRow[] = []) {
  return {
    id: p.id,
    title: p.title,
    note: p.note,
    position: p.position,
    createdAt: p.created_at,
    updatedAt: p.updated_at,
    items: items.map(itemJson),
  };
}

function itemJson(i: ItemRow) {
  return {
    id: i.id,
    planId: i.plan_id,
    text: i.text,
    done: i.done === 1,
    position: i.position,
    createdAt: i.created_at,
    updatedAt: i.updated_at,
  };
}

async function currentRev(env: Env, userId: string): Promise<number> {
  const row = await env.DB.prepare("SELECT rev FROM users WHERE id = ?").bind(userId).first<{ rev: number }>();
  if (!row) throw new HttpError(401, "Please sign in");
  return row.rev;
}

/**
 * Runs the statements and bumps the user's revision in one transaction.
 * prevRev lets a client tell whether anything else changed in between: if its own rev equals
 * prevRev it can adopt rev, otherwise it fetches a fresh snapshot on its next sync.
 */
async function commit(env: Env, userId: string, statements: D1PreparedStatement[]) {
  const results = await env.DB.batch([
    ...statements,
    env.DB.prepare("UPDATE users SET rev = rev + 1 WHERE id = ? RETURNING rev").bind(userId),
  ]);
  const rev = (results[results.length - 1].results[0] as { rev: number }).rev;
  return { results, rev, prevRev: rev - 1 };
}

async function sync({ env, auth, url }: Ctx): Promise<Response> {
  const known = url.searchParams.get("rev");
  if (known !== null) {
    const rev = await currentRev(env, auth.userId);
    if (String(rev) === known) return noContent({ "x-rev": String(rev) });
  }
  const [revRes, plansRes, itemsRes] = await env.DB.batch([
    env.DB.prepare("SELECT rev FROM users WHERE id = ?").bind(auth.userId),
    env.DB.prepare("SELECT * FROM plans WHERE user_id = ? ORDER BY position, created_at").bind(auth.userId),
    env.DB.prepare("SELECT * FROM items WHERE user_id = ? ORDER BY position, created_at").bind(auth.userId),
  ]);
  const rev = (revRes.results[0] as { rev: number } | undefined)?.rev;
  if (rev === undefined) throw new HttpError(401, "Please sign in");
  const byPlan = new Map<string, ItemRow[]>();
  for (const item of itemsRes.results as unknown as ItemRow[]) {
    const list = byPlan.get(item.plan_id) ?? [];
    list.push(item);
    byPlan.set(item.plan_id, list);
  }
  const plans = (plansRes.results as unknown as PlanRow[]).map((p) => planJson(p, byPlan.get(p.id)));
  return json({ rev, plans }, 200, { "x-rev": String(rev) });
}

async function ownPlan(env: Env, userId: string, planId: string): Promise<PlanRow> {
  if (!isValidId(planId)) throw new HttpError(404, "Plan not found");
  const plan = await env.DB.prepare("SELECT * FROM plans WHERE id = ?").bind(planId).first<PlanRow>();
  if (!plan || plan.user_id !== userId) throw new HttpError(404, "Plan not found");
  return plan;
}

async function ownItem(env: Env, userId: string, itemId: string): Promise<ItemRow> {
  if (!isValidId(itemId)) throw new HttpError(404, "Item not found");
  const item = await env.DB.prepare("SELECT * FROM items WHERE id = ?").bind(itemId).first<ItemRow>();
  if (!item || item.user_id !== userId) throw new HttpError(404, "Item not found");
  return item;
}

async function createPlan({ req, env, auth }: Ctx): Promise<Response> {
  const body = await readJson(req);
  const id = clientIdOrNew(body);
  const title = reqString(body, "title", LIMITS.title);
  const note = optString(body, "note", LIMITS.note, { trim: false }) ?? "";

  const existing = await env.DB.prepare("SELECT * FROM plans WHERE id = ?").bind(id).first<PlanRow>();
  if (existing) {
    // A retried request: answer as if it had just succeeded.
    if (existing.user_id !== auth.userId) throw new HttpError(409, "That id is taken");
    const rev = await currentRev(env, auth.userId);
    return json({ plan: planJson(existing), rev, prevRev: rev });
  }

  const stats = await env.DB.prepare("SELECT COUNT(*) AS n, COALESCE(MAX(position), 0) AS maxPos FROM plans WHERE user_id = ?")
    .bind(auth.userId)
    .first<{ n: number; maxPos: number }>();
  if ((stats?.n ?? 0) >= LIMITS.plans) throw new HttpError(400, `You can have at most ${LIMITS.plans} plans`);

  const now = Date.now();
  const plan: PlanRow = {
    id,
    user_id: auth.userId,
    title,
    note,
    position: (stats?.maxPos ?? 0) + 1,
    created_at: now,
    updated_at: now,
  };
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare(
      "INSERT INTO plans (id, user_id, title, note, position, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
    ).bind(plan.id, plan.user_id, plan.title, plan.note, plan.position, now, now),
  ]);
  return json({ plan: planJson(plan), rev, prevRev }, 201);
}

async function updatePlan({ req, env, auth, params }: Ctx): Promise<Response> {
  const plan = await ownPlan(env, auth.userId, params[0]);
  const body = await readJson(req);
  const title = optString(body, "title", LIMITS.title, { allowEmpty: false });
  const note = optString(body, "note", LIMITS.note, { trim: false });
  const position = optNumber(body, "position");
  if (title !== undefined) plan.title = title;
  if (note !== undefined) plan.note = note;
  if (position !== undefined) plan.position = position;
  plan.updated_at = Date.now();
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare("UPDATE plans SET title = ?, note = ?, position = ?, updated_at = ? WHERE id = ?").bind(
      plan.title,
      plan.note,
      plan.position,
      plan.updated_at,
      plan.id,
    ),
  ]);
  return json({ plan: planJson(plan), rev, prevRev });
}

async function deletePlan({ env, auth, params }: Ctx): Promise<Response> {
  const plan = await ownPlan(env, auth.userId, params[0]);
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare("DELETE FROM items WHERE plan_id = ?").bind(plan.id),
    env.DB.prepare("DELETE FROM plans WHERE id = ?").bind(plan.id),
  ]);
  return json({ rev, prevRev });
}

async function createItem({ req, env, auth, params }: Ctx): Promise<Response> {
  const plan = await ownPlan(env, auth.userId, params[0]);
  const body = await readJson(req);
  const id = clientIdOrNew(body);
  const text = reqString(body, "text", LIMITS.itemText);
  const done = optBool(body, "done") ?? false;

  const existing = await env.DB.prepare("SELECT * FROM items WHERE id = ?").bind(id).first<ItemRow>();
  if (existing) {
    if (existing.user_id !== auth.userId) throw new HttpError(409, "That id is taken");
    const rev = await currentRev(env, auth.userId);
    return json({ item: itemJson(existing), rev, prevRev: rev });
  }

  const stats = await env.DB.prepare("SELECT COUNT(*) AS n, COALESCE(MAX(position), 0) AS maxPos FROM items WHERE plan_id = ?")
    .bind(plan.id)
    .first<{ n: number; maxPos: number }>();
  if ((stats?.n ?? 0) >= LIMITS.itemsPerPlan) {
    throw new HttpError(400, `A plan can have at most ${LIMITS.itemsPerPlan} items`);
  }

  const now = Date.now();
  const item: ItemRow = {
    id,
    plan_id: plan.id,
    user_id: auth.userId,
    text,
    done: done ? 1 : 0,
    position: (stats?.maxPos ?? 0) + 1,
    created_at: now,
    updated_at: now,
  };
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare(
      "INSERT INTO items (id, plan_id, user_id, text, done, position, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
    ).bind(item.id, item.plan_id, item.user_id, item.text, item.done, item.position, now, now),
    env.DB.prepare("UPDATE plans SET updated_at = ? WHERE id = ?").bind(now, plan.id),
  ]);
  return json({ item: itemJson(item), rev, prevRev }, 201);
}

async function updateItem({ req, env, auth, params }: Ctx): Promise<Response> {
  const item = await ownItem(env, auth.userId, params[0]);
  const body = await readJson(req);
  const text = optString(body, "text", LIMITS.itemText, { allowEmpty: false });
  const done = optBool(body, "done");
  const position = optNumber(body, "position");
  if (text !== undefined) item.text = text;
  if (done !== undefined) item.done = done ? 1 : 0;
  if (position !== undefined) item.position = position;
  item.updated_at = Date.now();
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare("UPDATE items SET text = ?, done = ?, position = ?, updated_at = ? WHERE id = ?").bind(
      item.text,
      item.done,
      item.position,
      item.updated_at,
      item.id,
    ),
    env.DB.prepare("UPDATE plans SET updated_at = ? WHERE id = ?").bind(item.updated_at, item.plan_id),
  ]);
  return json({ item: itemJson(item), rev, prevRev });
}

async function deleteItem({ env, auth, params }: Ctx): Promise<Response> {
  const item = await ownItem(env, auth.userId, params[0]);
  const { rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare("DELETE FROM items WHERE id = ?").bind(item.id),
  ]);
  return json({ rev, prevRev });
}

async function clearDone({ env, auth, params }: Ctx): Promise<Response> {
  const plan = await ownPlan(env, auth.userId, params[0]);
  const { results, rev, prevRev } = await commit(env, auth.userId, [
    env.DB.prepare("DELETE FROM items WHERE plan_id = ? AND done = 1").bind(plan.id),
  ]);
  return json({ removed: results[0].meta.changes, rev, prevRev });
}
