import { createHash } from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import type { ServerResponse } from "node:http";

const TYPES: Record<string, string> = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".webp": "image/webp",
  ".ico": "image/x-icon",
  ".woff2": "font/woff2",
  ".mp4": "video/mp4",
};

const API_SCRIPT = "window.__CTX_API__=location.origin";

/**
 * What a page of the dashboard may load. It shows source code and can change settings, so no other
 * website may show it inside its own page, and only the dashboard's own scripts run.
 */
const pagePolicy = (): string => [
  "default-src 'self'",
  `script-src 'self' 'sha256-${createHash("sha256").update(API_SCRIPT).digest("base64")}'`,
  "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
  "font-src 'self' https://fonts.gstatic.com",
  "img-src 'self' data:",
  `connect-src 'self' ${cloudResults()}`,
  "frame-src http://127.0.0.1:*", // DevBuddy's own page, which runs on this computer
  "object-src 'none'",
  "base-uri 'none'",
  "form-action 'self'",
  "frame-ancestors 'none'",
].join("; ");

/** Where the results of the cloud runs are; a dashboard built for another address needs the same variable here. */
function cloudResults(): string {
  const other = process.env.VITE_PERF_RESULTS_URL;
  return other && URL.canParse(other) ? new URL(other).origin : "https://raw.githubusercontent.com";
}

/** Sends a file of the built dashboard. The page is told to use this server for its data. */
export async function serveWeb(res: ServerResponse, webDir: string, pathname: string): Promise<boolean> {
  const root = path.resolve(webDir);
  let name: string;
  try {
    name = decodeURIComponent(pathname);
  } catch {
    return false;
  }
  const file = path.resolve(root, `.${name === "/" ? "/index.html" : name}`);
  const type = TYPES[path.extname(file).toLowerCase()];
  if (!type || !file.startsWith(root + path.sep)) return false;
  let body: Buffer | string;
  try {
    body = await fs.readFile(file);
  } catch {
    return false;
  }
  if (file === path.join(root, "index.html")) {
    body = body.toString("utf-8").replace("<head>", `<head><script>${API_SCRIPT}</script>`);
  }
  if (type.startsWith("text/html")) res.setHeader("Content-Security-Policy", pagePolicy());
  res.writeHead(200, { "Content-Type": type, "Cache-Control": "no-cache" });
  res.end(body);
  return true;
}
