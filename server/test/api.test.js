// End-to-end API tests against a real local Worker (wrangler dev + local D1).
// Run: npm test   (starts its own server on a free port with a throwaway database)
// Or point at a running dev server: BASE_URL=http://127.0.0.1:8787 npm test

import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const serverDir = join(dirname(fileURLToPath(import.meta.url)), "..");
let base = process.env.BASE_URL ?? "";
let child = null;
let stateDir = null;

before(async () => {
  if (base) return;
  stateDir = mkdtempSync(join(tmpdir(), "notedaway-test-"));
  const wrangler = join(serverDir, "node_modules", ".bin", "wrangler");
  execFileSync(wrangler, ["d1", "migrations", "apply", "notedaway", "--local", "--persist-to", stateDir], {
    cwd: serverDir,
    stdio: "ignore",
  });
  const port = 18000 + Math.floor(Math.random() * 1000);
  base = `http://127.0.0.1:${port}`;
  child = spawn(
    wrangler,
    ["dev", "--port", String(port), "--ip", "127.0.0.1", "--persist-to", stateDir, "--var", "DEV_LOGIN:true"],
    { cwd: serverDir, stdio: "ignore", detached: true },
  );
  for (let i = 0; i < 120; i++) {
    try {
      const res = await fetch(`${base}/api/config`);
      if (res.ok) return;
    } catch {
      /* not up yet */
    }
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error("wrangler dev did not start");
});

after(() => {
  if (child) process.kill(-child.pid, "SIGTERM");
  if (stateDir) rmSync(stateDir, { recursive: true, force: true });
});

async function call(method, path, { token, body } = {}) {
  const headers = {};
  if (token) headers.authorization = `Bearer ${token}`;
  if (body !== undefined) headers["content-type"] = "application/json";
  const res = await fetch(base + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  return { status: res.status, data: text ? JSON.parse(text) : null, headers: res.headers };
}

async function devLogin(email) {
  const { status, data } = await call("POST", "/api/auth/dev", { body: { email } });
  assert.equal(status, 200);
  assert.ok(data.token);
  return data.token;
}

const uid = () => crypto.randomUUID();

test("config is public and serves the web app", async () => {
  const { status, data } = await call("GET", "/api/config");
  assert.equal(status, 200);
  assert.equal(data.syncIntervalSeconds, 300);
  const page = await fetch(`${base}/`);
  assert.equal(page.status, 200);
  assert.match(await page.text(), /NotedAway/);
  assert.match(page.headers.get("content-type"), /^text\/html/);
  assert.match(page.headers.get("content-security-policy") ?? "", /default-src 'self'/, "headers from web/_headers");
  const linkPage = await fetch(`${base}/link?code=ABCD2345`);
  assert.equal(linkPage.status, 200, "the /link page falls back to the app");
  assert.match(await linkPage.text(), /NotedAway/);
});

test("web files have types, caching and no leaks", async () => {
  const js = await fetch(`${base}/app.js`);
  assert.equal(js.status, 200);
  assert.match(js.headers.get("content-type"), /^text\/javascript/);
  const etag = js.headers.get("etag");
  assert.ok(etag);
  await js.arrayBuffer();
  const again = await fetch(`${base}/app.js`, { headers: { "if-none-match": etag } });
  assert.equal(again.status, 304, "unchanged files are not sent again");
  const icon = await fetch(`${base}/icons/icon-192.png`);
  assert.equal(icon.headers.get("content-type"), "image/png");
  assert.deepEqual([...new Uint8Array(await icon.arrayBuffer()).slice(0, 4)], [0x89, 0x50, 0x4e, 0x47]);
  const sw = await fetch(`${base}/sw.js`);
  assert.equal(sw.headers.get("cache-control"), "no-cache");
  await sw.arrayBuffer();
  const headersFile = await fetch(`${base}/_headers`);
  assert.doesNotMatch(await headersFile.text(), /X-Content-Type-Options:/, "_headers itself is never served");
  const missing = await fetch(`${base}/missing.js`);
  assert.equal(missing.status, 404, "missing files are 404, not the app page");
  await missing.arrayBuffer();
  const post = await fetch(`${base}/`, { method: "POST" });
  assert.equal(post.status, 405);
  await post.arrayBuffer();
});

test("API needs a token", async () => {
  assert.equal((await call("GET", "/api/sync")).status, 401);
  assert.equal((await call("GET", "/api/sync", { token: "nope" })).status, 401);
  assert.equal((await call("GET", "/api/nothing-here")).status, 404);
});

test("plans and items: create, sync, edit, delete", async () => {
  const token = await devLogin(`a-${uid()}@example.com`);

  const first = await call("GET", "/api/sync", { token });
  assert.equal(first.status, 200);
  assert.deepEqual(first.data.plans, []);
  const rev0 = first.data.rev;

  // Nothing changed: an empty 204.
  const same = await call("GET", `/api/sync?rev=${rev0}`, { token });
  assert.equal(same.status, 204);
  assert.equal(same.headers.get("x-rev"), String(rev0));

  const planId = uid();
  const created = await call("POST", "/api/plans", { token, body: { id: planId, title: "  Iron farm  " } });
  assert.equal(created.status, 201);
  assert.equal(created.data.plan.title, "Iron farm");
  assert.equal(created.data.prevRev, rev0);
  assert.equal(created.data.rev, rev0 + 1);

  // Retrying the same create is harmless.
  const retried = await call("POST", "/api/plans", { token, body: { id: planId, title: "Iron farm" } });
  assert.equal(retried.status, 200);
  assert.equal(retried.data.rev, rev0 + 1);

  const itemA = uid();
  const itemB = uid();
  assert.equal((await call("POST", `/api/plans/${planId}/items`, { token, body: { id: itemA, text: "Collect 64 iron" } })).status, 201);
  assert.equal((await call("POST", `/api/plans/${planId}/items`, { token, body: { id: itemB, text: "Find a village" } })).status, 201);

  const toggled = await call("PATCH", `/api/items/${itemA}`, { token, body: { done: true } });
  assert.equal(toggled.status, 200);
  assert.equal(toggled.data.item.done, true);

  const renamed = await call("PATCH", `/api/plans/${planId}`, { token, body: { title: "Iron farm v2", note: "x: 120 z: -40" } });
  assert.equal(renamed.status, 200);

  const snap = await call("GET", `/api/sync?rev=${rev0}`, { token });
  assert.equal(snap.status, 200);
  assert.equal(snap.data.plans.length, 1);
  const plan = snap.data.plans[0];
  assert.equal(plan.title, "Iron farm v2");
  assert.equal(plan.note, "x: 120 z: -40");
  assert.deepEqual(
    plan.items.map((i) => [i.text, i.done]),
    [
      ["Collect 64 iron", true],
      ["Find a village", false],
    ],
  );

  const cleared = await call("POST", `/api/plans/${planId}/clear-done`, { token, body: {} });
  assert.equal(cleared.data.removed, 1);

  assert.equal((await call("DELETE", `/api/items/${itemB}`, { token })).status, 200);
  assert.equal((await call("DELETE", `/api/items/${itemB}`, { token })).status, 404);
  assert.equal((await call("DELETE", `/api/plans/${planId}`, { token })).status, 200);

  const end = await call("GET", "/api/sync", { token });
  assert.deepEqual(end.data.plans, []);
});

test("validation", async () => {
  const token = await devLogin(`v-${uid()}@example.com`);
  assert.equal((await call("POST", "/api/plans", { token, body: { title: "" } })).status, 400);
  assert.equal((await call("POST", "/api/plans", { token, body: { title: "x".repeat(101) } })).status, 400);
  assert.equal((await call("POST", "/api/plans", { token, body: { title: 5 } })).status, 400);
  assert.equal((await call("POST", "/api/plans", { token, body: { id: "bad id!", title: "ok" } })).status, 400);
  const plan = await call("POST", "/api/plans", { token, body: { title: "ok" } });
  assert.equal(plan.status, 201, "the server picks an id when none is given");
  const res = await fetch(`${base}/api/plans`, {
    method: "POST",
    headers: { authorization: `Bearer ${token}`, "content-type": "application/json" },
    body: "{not json",
  });
  assert.equal(res.status, 400);
});

test("people cannot see or touch each other's plans", async () => {
  const alice = await devLogin(`alice-${uid()}@example.com`);
  const bob = await devLogin(`bob-${uid()}@example.com`);
  const planId = uid();
  const itemId = uid();
  await call("POST", "/api/plans", { token: alice, body: { id: planId, title: "Secret base" } });
  await call("POST", `/api/plans/${planId}/items`, { token: alice, body: { id: itemId, text: "Hide it" } });

  assert.deepEqual((await call("GET", "/api/sync", { token: bob })).data.plans, []);
  assert.equal((await call("PATCH", `/api/plans/${planId}`, { token: bob, body: { title: "mine" } })).status, 404);
  assert.equal((await call("DELETE", `/api/plans/${planId}`, { token: bob })).status, 404);
  assert.equal((await call("POST", `/api/plans/${planId}/items`, { token: bob, body: { text: "x" } })).status, 404);
  assert.equal((await call("PATCH", `/api/items/${itemId}`, { token: bob, body: { done: true } })).status, 404);
  assert.equal((await call("DELETE", `/api/items/${itemId}`, { token: bob })).status, 404);
  // Reusing someone else's id is refused instead of overwriting.
  assert.equal((await call("POST", "/api/plans", { token: bob, body: { id: planId, title: "x" } })).status, 409);
  assert.equal((await call("GET", "/api/sync", { token: alice })).data.plans[0].items.length, 1);
});

test("linking Minecraft with a code", async () => {
  const web = await devLogin(`steve-${uid()}@example.com`);

  const start = await call("POST", "/api/link/start", { body: { label: "Steve's Minecraft" } });
  assert.equal(start.status, 200);
  assert.match(start.data.code, /^[A-Z2-9]{4}-[A-Z2-9]{4}$/);
  assert.ok(start.data.url.endsWith(`/link?code=${start.data.code.replace("-", "")}`));

  const pending = await call("POST", "/api/link/poll", { body: { code: start.data.code, secret: start.data.secret } });
  assert.equal(pending.data.status, "pending");

  // Someone who only knows the code cannot collect the token.
  const thief = await call("POST", "/api/link/poll", { body: { code: start.data.code, secret: "guess" } });
  assert.equal(thief.status, 410);

  const info = await call("GET", `/api/link/info?code=${start.data.code.toLowerCase()}`, { token: web });
  assert.equal(info.data.label, "Steve's Minecraft");

  const confirmed = await call("POST", "/api/link/confirm", { token: web, body: { code: start.data.code } });
  assert.equal(confirmed.status, 200);
  assert.equal((await call("POST", "/api/link/confirm", { token: web, body: { code: start.data.code } })).status, 404);

  const linked = await call("POST", "/api/link/poll", { body: { code: start.data.code, secret: start.data.secret } });
  assert.equal(linked.data.status, "linked");
  const mc = linked.data.token;
  assert.ok(mc);

  // The token can be collected only once.
  const again = await call("POST", "/api/link/poll", { body: { code: start.data.code, secret: start.data.secret } });
  assert.equal(again.status, 410);

  // Minecraft sees and edits the same plans.
  const planId = uid();
  await call("POST", "/api/plans", { token: web, body: { id: planId, title: "Mob farm" } });
  const fromMc = await call("GET", "/api/sync", { token: mc });
  assert.equal(fromMc.data.plans[0].title, "Mob farm");
  assert.equal((await call("POST", `/api/plans/${planId}/items`, { token: mc, body: { text: "Build spawn platform" } })).status, 201);

  // Minecraft cannot link other games or remove devices.
  assert.equal((await call("POST", "/api/link/confirm", { token: mc, body: { code: "ABCD-EFGH" } })).status, 403);

  // The web app lists the Minecraft device and can remove it.
  const me = await call("GET", "/api/me", { token: web });
  const mcSession = me.data.sessions.find((s) => s.kind === "minecraft");
  assert.equal(mcSession.label, "Steve's Minecraft");
  assert.equal(me.data.sessions.find((s) => s.current).kind, "web");
  assert.equal((await call("DELETE", `/api/sessions/${mcSession.id}`, { token: web })).status, 204);
  assert.equal((await call("GET", "/api/sync", { token: mc })).status, 401);
});

test("logout ends the session", async () => {
  const token = await devLogin(`l-${uid()}@example.com`);
  assert.equal((await call("POST", "/api/auth/logout", { token })).status, 204);
  assert.equal((await call("GET", "/api/me", { token })).status, 401);
});
