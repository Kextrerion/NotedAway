// NotedAway web app. No framework, no build step.
//
// How syncing works:
//  * Every edit is shown at once and sent to the server right away (an "outbox" keeps it
//    if you are offline and retries later).
//  * Changes made elsewhere (Minecraft, another phone) are fetched every 5 minutes, when the
//    app comes back to the foreground, or when you tap the sync pill. If nothing changed the
//    server answers with an empty response, so polling costs almost nothing.

const STORE_KEY = "notedaway:v1";
const FOREGROUND_REFRESH_MS = 30_000;

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

const state = loadState();
let config = { googleClientId: "", devLogin: false, syncIntervalSeconds: 300 };
let syncTimer = null;
let retryTimer = null;
let retryDelay = 5_000;
let flushing = false;
let syncing = false;
let resyncWanted = false;
let mutationSeq = 0;
let lastSyncAt = 0;
let syncError = "";
let editingItemId = null;
let installPrompt = null;
let pendingLinkCode = location.pathname === "/link" ? new URLSearchParams(location.search).get("code") : null;

function loadState() {
  const empty = { token: "", user: null, rev: -1, plans: [], outbox: [], selectedPlanId: null };
  try {
    const saved = JSON.parse(localStorage.getItem(STORE_KEY) ?? "null");
    if (saved && typeof saved === "object") return { ...empty, ...saved };
  } catch {
    /* corrupted storage: start fresh */
  }
  return empty;
}

function saveState() {
  localStorage.setItem(STORE_KEY, JSON.stringify(state));
}

function findPlan(id) {
  return state.plans.find((p) => p.id === id) ?? null;
}

function findItem(id) {
  for (const plan of state.plans) {
    const item = plan.items.find((i) => i.id === id);
    if (item) return { plan, item };
  }
  return null;
}

function byPosition(a, b) {
  return a.position - b.position || a.createdAt - b.createdAt;
}

function newId() {
  return crypto.randomUUID();
}

// ---------------------------------------------------------------------------
// Server access
// ---------------------------------------------------------------------------

class NetworkError extends Error {}

async function request(method, path, body) {
  const headers = {};
  if (state.token) headers.authorization = `Bearer ${state.token}`;
  if (body !== undefined) headers["content-type"] = "application/json";
  try {
    return await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  } catch {
    throw new NetworkError("offline");
  }
}

async function api(method, path, body) {
  const res = await request(method, path, body);
  if (res.status === 401 && state.token) {
    signedOutLocally("You were signed out. Please sign in again.");
    throw new Error("signed out");
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw new Error(data?.error ?? `Request failed (${res.status})`);
  return data;
}

/** A change was saved: keep our revision only if nothing else changed in between. */
function adoptRev(data) {
  if (data && typeof data.rev === "number" && data.prevRev === state.rev) state.rev = data.rev;
}

// ---------------------------------------------------------------------------
// Outbox: every edit is applied locally first, then sent in order.
// ---------------------------------------------------------------------------

function queue(method, path, body) {
  mutationSeq++;
  const last = state.outbox[state.outbox.length - 1];
  if (last && !last.sending && method === "PATCH" && last.method === "PATCH" && last.path === path) {
    Object.assign(last.body, body); // two quick edits to the same thing become one request
  } else {
    state.outbox.push({ method, path, body });
  }
  saveState();
  render();
  flush();
}

async function flush() {
  if (flushing || !state.token) return;
  flushing = true;
  renderSyncStatus();
  try {
    while (state.outbox.length > 0) {
      const op = state.outbox[0];
      op.sending = true;
      let res;
      try {
        res = await request(op.method, op.path, op.body);
      } catch {
        op.sending = false;
        scheduleRetry();
        return;
      }
      if (res.status === 401) {
        signedOutLocally("You were signed out. Please sign in again.");
        return;
      }
      if (res.status >= 500 || res.status === 429) {
        op.sending = false;
        scheduleRetry();
        return;
      }
      state.outbox.shift();
      const data = res.status === 204 ? null : await res.json().catch(() => null);
      if (res.ok) {
        adoptRev(data);
      } else {
        // Rejected (for example the plan was deleted on another device): drop it and refetch.
        if (res.status !== 404) toast(data?.error ?? "A change could not be saved");
        resyncWanted = true;
      }
      retryDelay = 5_000;
      saveState();
    }
  } finally {
    flushing = false;
    renderSyncStatus();
  }
  if (resyncWanted) {
    resyncWanted = false;
    sync();
  }
}

function scheduleRetry() {
  saveState();
  renderSyncStatus();
  clearTimeout(retryTimer);
  retryTimer = setTimeout(() => {
    flush().then(() => sync());
  }, retryDelay);
  retryDelay = Math.min(retryDelay * 2, config.syncIntervalSeconds * 1000);
}

async function sync({ full = false } = {}) {
  if (!state.token || syncing) return;
  if (state.outbox.length > 0) {
    await flush();
    if (state.outbox.length > 0) return; // still offline
  }
  syncing = true;
  renderSyncStatus();
  const seq = mutationSeq;
  try {
    const res = await request("GET", full || state.rev < 0 ? "/api/sync" : `/api/sync?rev=${state.rev}`);
    if (res.status === 401) {
      signedOutLocally("You were signed out. Please sign in again.");
      return;
    }
    if (res.status === 204) {
      syncError = "";
      lastSyncAt = Date.now();
      return;
    }
    const data = await res.json().catch(() => null);
    if (!res.ok || !data) {
      syncError = data?.error ?? "Could not sync";
      return;
    }
    syncError = "";
    lastSyncAt = Date.now();
    if (seq !== mutationSeq || state.outbox.length > 0) {
      // You edited something while this was loading; fetch again once that is saved.
      resyncWanted = true;
      return;
    }
    state.rev = data.rev;
    state.plans = data.plans;
    if (state.selectedPlanId && !findPlan(state.selectedPlanId)) state.selectedPlanId = null;
    saveState();
    render();
  } catch (err) {
    if (!(err instanceof NetworkError)) syncError = "Could not sync";
  } finally {
    syncing = false;
    renderSyncStatus();
    if (resyncWanted && state.outbox.length === 0) {
      resyncWanted = false;
      setTimeout(() => sync(), 0);
    }
  }
}

function startSyncLoop() {
  clearInterval(syncTimer);
  syncTimer = setInterval(() => {
    if (document.visibilityState === "visible") sync();
  }, config.syncIntervalSeconds * 1000);
}

document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible" && state.token && Date.now() - lastSyncAt > FOREGROUND_REFRESH_MS) sync();
});
window.addEventListener("online", () => {
  retryDelay = 5_000;
  flush().then(() => sync());
});
window.addEventListener("offline", renderSyncStatus);

// ---------------------------------------------------------------------------
// Edits
// ---------------------------------------------------------------------------

function createPlan(title) {
  const now = Date.now();
  const maxPos = state.plans.reduce((m, p) => Math.max(m, p.position), 0);
  const plan = { id: newId(), title, note: "", position: maxPos + 1, createdAt: now, updatedAt: now, items: [] };
  state.plans.push(plan);
  openPlan(plan.id);
  queue("POST", "/api/plans", { id: plan.id, title });
}

function updatePlan(plan, changes) {
  Object.assign(plan, changes, { updatedAt: Date.now() });
  queue("PATCH", `/api/plans/${plan.id}`, { ...changes });
}

function deletePlan(plan) {
  state.plans = state.plans.filter((p) => p.id !== plan.id);
  closePlan();
  queue("DELETE", `/api/plans/${plan.id}`);
}

function addItem(plan, text) {
  const now = Date.now();
  const maxPos = plan.items.reduce((m, i) => Math.max(m, i.position), 0);
  const item = { id: newId(), planId: plan.id, text, done: false, position: maxPos + 1, createdAt: now, updatedAt: now };
  plan.items.push(item);
  queue("POST", `/api/plans/${plan.id}/items`, { id: item.id, text });
}

function updateItem(item, changes) {
  Object.assign(item, changes, { updatedAt: Date.now() });
  queue("PATCH", `/api/items/${item.id}`, { ...changes });
}

function deleteItem(plan, item) {
  plan.items = plan.items.filter((i) => i.id !== item.id);
  queue("DELETE", `/api/items/${item.id}`);
}

function clearDone(plan) {
  plan.items = plan.items.filter((i) => !i.done);
  queue("POST", `/api/plans/${plan.id}/clear-done`, {});
}

// ---------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------

const $ = (id) => document.getElementById(id);

function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === undefined || value === null || value === false) continue;
    if (key === "class") node.className = value;
    else if (key.startsWith("on")) node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, value === true ? "" : String(value));
  }
  for (const child of children.flat()) {
    if (child !== null && child !== undefined && child !== false) node.append(child);
  }
  return node;
}

function render() {
  const signedIn = Boolean(state.token);
  $("login-view").hidden = signedIn;
  $("main-view").hidden = !signedIn;
  if (!signedIn) return;
  renderUser();
  renderPlanList();
  renderPlan();
  renderSyncStatus();
}

function renderUser() {
  const user = state.user ?? {};
  const avatar = $("account-button");
  const letter = $("avatar-letter");
  if (user.picture && /^https:\/\/[a-z0-9.-]+\.googleusercontent\.com\//.test(user.picture)) {
    avatar.style.backgroundImage = `url("${user.picture}")`;
    letter.textContent = "";
  } else {
    avatar.style.backgroundImage = "";
    letter.textContent = (user.name || user.email || "?").slice(0, 1).toUpperCase();
  }
}

function counts(plan) {
  const done = plan.items.filter((i) => i.done).length;
  return { done, total: plan.items.length };
}

/**
 * Puts cached nodes into `list` in the order of `keys`, building missing ones.
 * Nodes that are already in place are left alone: moving a node would cancel a tap that is
 * in progress on it and drop keyboard focus.
 */
function reconcile(list, keys, cache, build, update) {
  let cursor = list.firstChild;
  for (const key of keys) {
    let node = cache.get(key);
    if (!node) {
      node = build(key);
      cache.set(key, node);
    }
    update(node, key);
    if (node === cursor) cursor = cursor.nextSibling;
    else list.insertBefore(node, cursor);
  }
}

function dropUnused(cache, keep) {
  for (const [key, node] of cache) {
    if (!keep.has(key)) {
      node.remove();
      cache.delete(key);
    }
  }
}

const planNodes = new Map();

function renderPlanList() {
  const plans = [...state.plans].sort(byPosition);
  reconcile(
    $("plan-list"),
    plans.map((p) => p.id),
    planNodes,
    (id) => {
      const button = el(
        "button",
        { class: "plan-link", type: "button", onclick: () => openPlan(id) },
        el("div", { class: "plan-link-top" }, el("span", { class: "plan-link-title" }), el("span", { class: "plan-link-count" })),
        el("div", { class: "progress", "aria-hidden": "true" }, el("span")),
      );
      return el("li", {}, button);
    },
    (node, id) => {
      const plan = findPlan(id);
      const { done, total } = counts(plan);
      node.querySelector(".plan-link").setAttribute("aria-current", String(id === state.selectedPlanId));
      node.querySelector(".plan-link-title").textContent = plan.title;
      node.querySelector(".plan-link-count").textContent = total ? `${done}/${total}` : "";
      const bar = node.querySelector(".progress");
      bar.hidden = total === 0;
      bar.firstChild.style.width = `${total ? Math.round((done / total) * 100) : 0}%`;
    },
  );
  dropUnused(planNodes, new Set(plans.map((p) => p.id)));
  $("plans-empty").hidden = plans.length > 0;
}

const itemNodes = new Map();

function renderPlan() {
  const plan = findPlan(state.selectedPlanId);
  document.body.classList.toggle("plan-open", Boolean(plan));
  $("plan-none").hidden = Boolean(plan);
  $("plan-detail").hidden = !plan;
  if (!plan) {
    dropUnused(itemNodes, new Set());
    return;
  }

  const title = $("plan-title");
  if (document.activeElement !== title) title.value = plan.title;
  const note = $("plan-note");
  if (document.activeElement !== note && note.value !== plan.note) {
    note.value = plan.note;
    autoGrow(note);
  }

  const { done, total } = counts(plan);
  $("plan-progress").textContent = total === 0 ? "No steps yet" : `${done} of ${total} done`;

  const items = [...plan.items].sort(byPosition);
  const open = items.filter((i) => !i.done);
  const finished = items.filter((i) => i.done);
  const update = (node, id) => updateItemNode(node, findItem(id).item);
  reconcile($("open-items"), open.map((i) => i.id), itemNodes, buildItemNode, update);
  reconcile($("done-items"), finished.map((i) => i.id), itemNodes, buildItemNode, update);
  dropUnused(itemNodes, new Set(items.map((i) => i.id)));

  $("items-empty").hidden = items.length > 0;
  $("done-section").hidden = finished.length === 0;
  $("done-count").textContent = `Done (${finished.length})`;
}

function buildItemNode(id) {
  const checkbox = el("input", { type: "checkbox", "aria-label": "Done" });
  checkbox.addEventListener("change", () => {
    const found = findItem(id);
    if (found) updateItem(found.item, { done: checkbox.checked });
  });
  const text = el("span", { class: "item-text", tabindex: "0", role: "button", "aria-label": "Edit step" });
  text.addEventListener("click", () => startEditing(id));
  text.addEventListener("keydown", (e) => {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      startEditing(id);
    }
  });
  const del = el(
    "button",
    { class: "icon-btn danger", type: "button", "aria-label": "Delete step", title: "Delete step" },
  );
  del.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>';
  del.addEventListener("click", () => {
    const found = findItem(id);
    if (found) deleteItem(found.plan, found.item);
  });
  return el("li", { class: "item" }, el("label", { class: "check" }, checkbox, el("span", { class: "box" })), text, del);
}

function updateItemNode(node, item) {
  node.classList.toggle("done", item.done);
  const checkbox = node.querySelector("input[type=checkbox]");
  checkbox.checked = item.done;
  if (editingItemId !== item.id) {
    const text = node.querySelector(".item-text");
    if (text && text.textContent !== item.text) text.textContent = item.text;
  }
}

function startEditing(id) {
  const found = findItem(id);
  const node = itemNodes.get(id);
  if (!found || !node || editingItemId === id) return;
  editingItemId = id;
  const span = node.querySelector(".item-text");
  const input = el("input", { type: "text", class: "item-edit", maxlength: "300", "aria-label": "Edit step" });
  input.value = found.item.text;
  let finished = false;
  const finish = (save) => {
    if (finished) return;
    finished = true;
    editingItemId = null;
    const value = input.value.trim();
    input.replaceWith(span);
    const current = findItem(id);
    if (save && current && value && value !== current.item.text) updateItem(current.item, { text: value });
    else render();
  };
  input.addEventListener("keydown", (e) => {
    if (e.key === "Enter") finish(true);
    if (e.key === "Escape") finish(false);
  });
  input.addEventListener("blur", () => finish(true));
  span.replaceWith(input);
  input.focus();
  input.setSelectionRange(input.value.length, input.value.length);
}

function timeAgo(ms) {
  const s = Math.round((Date.now() - ms) / 1000);
  if (s < 45) return "just now";
  const m = Math.round(s / 60);
  if (m < 60) return `${m} min ago`;
  const h = Math.round(m / 60);
  if (h < 36) return `${h} h ago`;
  return new Date(ms).toLocaleDateString();
}

function renderSyncStatus() {
  const pill = $("sync-status");
  const text = $("sync-text");
  const pending = state.outbox.length;
  let label;
  let mode = "ok";
  if (!navigator.onLine && pending) {
    mode = "offline";
    label = `Offline · ${pending} waiting`;
  } else if (!navigator.onLine) {
    mode = "offline";
    label = "Offline";
  } else if (flushing || syncing) {
    mode = "busy";
    label = pending ? "Saving…" : "Syncing…";
  } else if (pending) {
    mode = "offline";
    label = `${pending} not saved yet`;
  } else if (syncError) {
    mode = "error";
    label = "Sync problem";
  } else {
    label = lastSyncAt ? `Synced ${timeAgo(lastSyncAt)}` : "Synced";
  }
  pill.dataset.state = mode;
  text.textContent = label;
  pill.title = syncError || "Check for changes now";
}
setInterval(() => state.token && renderSyncStatus(), 30_000);

let toastTimer = null;
function toast(message) {
  const node = $("toast");
  node.textContent = message;
  node.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (node.hidden = true), 4000);
}

function autoGrow(textarea) {
  textarea.style.height = "auto";
  textarea.style.height = `${Math.min(textarea.scrollHeight + 2, 360)}px`;
}

// ---------------------------------------------------------------------------
// Navigation (phones show one pane at a time; the back gesture closes the plan)
// ---------------------------------------------------------------------------

function openPlan(id) {
  const wasOpen = Boolean(state.selectedPlanId);
  state.selectedPlanId = id;
  saveState();
  if (!wasOpen) history.pushState({ plan: id }, "");
  else history.replaceState({ plan: id }, "");
  editingItemId = null;
  render();
  $("plan-pane").scrollTop = 0;
}

function closePlan() {
  state.selectedPlanId = null;
  saveState();
  render();
}

window.addEventListener("popstate", () => {
  if (state.selectedPlanId) closePlan();
});

// ---------------------------------------------------------------------------
// Wiring
// ---------------------------------------------------------------------------

function wireUp() {
  $("new-plan-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const input = $("new-plan-input");
    const title = input.value.trim();
    if (!title) return;
    input.value = "";
    createPlan(title);
    $("add-item-input").focus();
  });

  $("plan-title").addEventListener("change", (e) => {
    const plan = findPlan(state.selectedPlanId);
    const title = e.target.value.trim();
    if (!plan) return;
    if (!title) {
      e.target.value = plan.title;
      return;
    }
    if (title !== plan.title) updatePlan(plan, { title });
  });
  $("plan-title").addEventListener("keydown", (e) => {
    if (e.key === "Enter") e.target.blur();
  });

  let noteTimer = null;
  const saveNote = () => {
    clearTimeout(noteTimer);
    const plan = findPlan(state.selectedPlanId);
    const note = $("plan-note").value;
    if (plan && note !== plan.note) updatePlan(plan, { note });
  };
  $("plan-note").addEventListener("input", (e) => {
    autoGrow(e.target);
    clearTimeout(noteTimer);
    noteTimer = setTimeout(saveNote, 1200); // save after a short pause in typing
  });
  $("plan-note").addEventListener("blur", saveNote);

  $("add-item-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const input = $("add-item-input");
    const plan = findPlan(state.selectedPlanId);
    const text = input.value.trim();
    if (!plan || !text) return;
    input.value = "";
    addItem(plan, text);
  });

  $("delete-plan").addEventListener("click", () => {
    const plan = findPlan(state.selectedPlanId);
    if (plan && confirm(`Delete "${plan.title}" and all its steps?`)) deletePlan(plan);
  });

  $("clear-done").addEventListener("click", () => {
    const plan = findPlan(state.selectedPlanId);
    if (plan) clearDone(plan);
  });

  $("back-button").addEventListener("click", () => {
    if (history.state?.plan) history.back();
    else closePlan();
  });

  $("sync-status").addEventListener("click", () => {
    retryDelay = 5_000;
    sync();
  });

  $("account-button").addEventListener("click", openAccount);
  $("sign-out").addEventListener("click", signOut);

  $("link-code-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const code = $("link-code-input").value.trim();
    if (!code) return;
    $("account-dialog").close();
    showLinkDialog(code);
  });
  $("link-cancel").addEventListener("click", () => {
    $("link-dialog").close();
    clearLinkUrl();
  });
  $("link-confirm").addEventListener("click", confirmLink);

  $("dev-login").addEventListener("submit", async (e) => {
    e.preventDefault();
    const email = new FormData(e.target).get("email");
    try {
      const data = await api("POST", "/api/auth/dev", { email });
      signedIn(data);
    } catch (err) {
      showLoginError(err.message);
    }
  });

  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault();
    installPrompt = e;
    $("install-button").hidden = false;
  });
  $("install-button").addEventListener("click", async () => {
    if (!installPrompt) return;
    installPrompt.prompt();
    await installPrompt.userChoice.catch(() => null);
    installPrompt = null;
    $("install-button").hidden = true;
  });
}

// ---------------------------------------------------------------------------
// Signing in and out
// ---------------------------------------------------------------------------

function showLoginError(message) {
  const node = $("login-error");
  node.textContent = message;
  node.hidden = !message;
}

let googleScriptLoaded = false;
function setUpLogin() {
  $("dev-login").hidden = !config.devLogin;
  $("login-config-missing").hidden = Boolean(config.googleClientId) || config.devLogin;
  if (!config.googleClientId) return;
  const init = () => {
    google.accounts.id.initialize({
      client_id: config.googleClientId,
      callback: onGoogleCredential,
      auto_select: true,
      cancel_on_tap_outside: true,
      use_fedcm_for_prompt: true,
    });
    google.accounts.id.renderButton($("google-button"), {
      theme: matchMedia("(prefers-color-scheme: light)").matches ? "outline" : "filled_black",
      size: "large",
      shape: "pill",
      text: "continue_with",
      width: 280,
    });
    google.accounts.id.prompt();
  };
  if (googleScriptLoaded) return init();
  const script = document.createElement("script");
  script.src = "https://accounts.google.com/gsi/client";
  script.async = true;
  script.onload = () => {
    googleScriptLoaded = true;
    init();
  };
  script.onerror = () => showLoginError("Could not load Google sign-in. Check your connection and reload.");
  document.head.append(script);
}

async function onGoogleCredential(response) {
  showLoginError("");
  try {
    const data = await api("POST", "/api/auth/google", { credential: response.credential });
    signedIn(data);
  } catch (err) {
    showLoginError(err.message);
  }
}

function signedIn(data) {
  const sameUser = state.user && state.user.email === data.user.email;
  state.token = data.token;
  state.user = data.user;
  if (!sameUser) Object.assign(state, { rev: -1, plans: [], outbox: [], selectedPlanId: null });
  saveState();
  render();
  startSyncLoop();
  sync();
  if (pendingLinkCode) showLinkDialog(pendingLinkCode);
}

function signedOutLocally(message) {
  Object.assign(state, { token: "", rev: -1, plans: [], outbox: [], selectedPlanId: null });
  saveState();
  clearInterval(syncTimer);
  itemNodes.clear();
  render();
  setUpLogin();
  if (message) showLoginError(message);
}

async function signOut() {
  $("account-dialog").close();
  try {
    await api("POST", "/api/auth/logout");
  } catch {
    /* signing out locally is what matters */
  }
  if (window.google?.accounts?.id) google.accounts.id.disableAutoSelect();
  state.user = null;
  signedOutLocally("");
}

// ---------------------------------------------------------------------------
// Account dialog and linking Minecraft
// ---------------------------------------------------------------------------

async function openAccount() {
  const dialog = $("account-dialog");
  $("account-who").textContent = state.user ? `${state.user.name || ""} ${state.user.email ? `(${state.user.email})` : ""}`.trim() : "";
  $("link-code-input").value = "";
  $("device-list").replaceChildren(el("li", { class: "muted small" }, "Loading…"));
  dialog.showModal();
  try {
    const me = await api("GET", "/api/me");
    renderDevices(me.sessions);
  } catch (err) {
    $("device-list").replaceChildren(el("li", { class: "muted small" }, err.message));
  }
}

function renderDevices(sessions) {
  $("device-list").replaceChildren(
    ...sessions.map((s) => {
      const isMinecraft = s.kind === "minecraft";
      const remove = s.current
        ? el("span", { class: "muted small" }, "This device")
        : el(
            "button",
            {
              class: "btn btn-small",
              type: "button",
              onclick: async (e) => {
                e.target.disabled = true;
                try {
                  await api("DELETE", `/api/sessions/${encodeURIComponent(s.id)}`);
                  e.target.closest("li").remove();
                } catch (err) {
                  toast(err.message);
                  e.target.disabled = false;
                }
              },
            },
            "Remove",
          );
      return el(
        "li",
        { class: "device" },
        el("span", { class: "device-icon", "aria-hidden": "true" }, isMinecraft ? "⛏" : "📱"),
        el(
          "div",
          { class: "device-info" },
          el("div", { class: "device-name" }, s.label || (isMinecraft ? "Minecraft" : "Browser")),
          el("div", { class: "device-meta" }, `${isMinecraft ? "Minecraft" : "App"} · last used ${timeAgo(s.lastUsedAt)}`),
        ),
        remove,
      );
    }),
  );
}

async function showLinkDialog(code) {
  const dialog = $("link-dialog");
  $("link-error").hidden = true;
  $("link-confirm").disabled = true;
  $("link-confirm").hidden = false;
  $("link-cancel").textContent = "Cancel";
  $("link-text").textContent = "Checking the code…";
  dialog.dataset.code = code;
  if (!dialog.open) dialog.showModal();
  try {
    const info = await api("GET", `/api/link/info?code=${encodeURIComponent(code)}`);
    $("link-text").textContent = `"${info.label}" wants to use your NotedAway plans. Linking lets that Minecraft show and check off your plans.`;
    $("link-confirm").disabled = false;
  } catch (err) {
    $("link-text").textContent = "";
    $("link-error").textContent = err.message;
    $("link-error").hidden = false;
    $("link-confirm").hidden = true;
    $("link-cancel").textContent = "Close";
  }
}

async function confirmLink() {
  const dialog = $("link-dialog");
  $("link-confirm").disabled = true;
  try {
    const result = await api("POST", "/api/link/confirm", { code: dialog.dataset.code });
    dialog.close();
    clearLinkUrl();
    toast(`Linked "${result.label}". Go back to Minecraft, it connects in a few seconds.`);
  } catch (err) {
    $("link-error").textContent = err.message;
    $("link-error").hidden = false;
    $("link-confirm").disabled = false;
  }
}

function clearLinkUrl() {
  pendingLinkCode = null;
  if (location.pathname === "/link") history.replaceState(history.state, "", "/");
}

// ---------------------------------------------------------------------------
// Start
// ---------------------------------------------------------------------------

async function start() {
  wireUp();
  render();
  try {
    config = { ...config, ...(await api("GET", "/api/config")) };
  } catch {
    /* offline: keep defaults, the cached plans still show */
  }
  if (state.token) {
    startSyncLoop();
    sync();
    if (pendingLinkCode) showLinkDialog(pendingLinkCode);
  } else {
    setUpLogin();
    if (pendingLinkCode) showLoginError("Sign in to link your Minecraft.");
  }
  if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
}

start();
