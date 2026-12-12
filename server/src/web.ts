// Serves the web app (../web), which scripts/embed-web.mjs builds into the Worker.
// Unknown paths without a file extension get index.html, so app links like /link?code=... work.

import { WEB_FILES, type WebFile } from "./web-files.generated.ts";

const decoded = new Map<string, Uint8Array>();

function bytesOf(path: string, file: WebFile): Uint8Array {
  let bytes = decoded.get(path);
  if (!bytes) {
    bytes = Uint8Array.from(atob(file.body), (c) => c.charCodeAt(0));
    decoded.set(path, bytes);
  }
  return bytes;
}

export function serveWeb(req: Request, url: URL): Response {
  if (req.method !== "GET" && req.method !== "HEAD") {
    return new Response("Method not allowed", { status: 405, headers: { allow: "GET, HEAD" } });
  }
  let path = url.pathname === "/" ? "/index.html" : url.pathname;
  if (!WEB_FILES[path]) {
    if (/\.[A-Za-z0-9]+$/.test(path)) return new Response("Not found", { status: 404 });
    path = "/index.html";
  }
  const file = WEB_FILES[path];
  const headers = new Headers(file.headers);
  headers.set("content-type", file.type);
  headers.set("etag", file.etag);

  const ifNoneMatch = req.headers.get("if-none-match");
  if (ifNoneMatch && ifNoneMatch.split(",").some((tag) => tag.trim().replace(/^W\//, "") === file.etag)) {
    return new Response(null, { status: 304, headers });
  }
  return new Response(req.method === "HEAD" ? null : bytesOf(path, file), { headers });
}
