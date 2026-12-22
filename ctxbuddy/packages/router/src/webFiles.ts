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
    body = body.toString("utf-8").replace("<head>", "<head><script>window.__CTX_API__=location.origin</script>");
  }
  res.writeHead(200, { "Content-Type": type, "Cache-Control": "no-cache" });
  res.end(body);
  return true;
}
