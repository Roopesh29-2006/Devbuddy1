import { createHash, timingSafeEqual } from "node:crypto";
import type { IncomingMessage } from "node:http";
import os from "node:os";
import path from "node:path";

/**
 * The API returns source code from any folder on this machine, so who asks matters.
 *  - local:   a program or a dashboard on this computer. May use everything.
 *  - admin:   another computer that sends the server's admin token. May use everything except what is
 *             only for this computer (starting DevBuddy, the savings from the user's own chats).
 *  - network: another computer without that token. Only /health, and chat completions with a workspace key.
 *  - blocked: a page of another website, open in some browser. May use nothing.
 */
export type Caller = "local" | "admin" | "network" | "blocked";

export interface AccessRules {
  /** Secret that other computers send as X-Ctx-Admin-Token. Without one, they cannot use /api at all. */
  adminToken?: string;
  /** Websites that may call this server from a browser, such as "https://dashboard.example.com". */
  allowedOrigins: string[];
}

export const ADMIN_TOKEN_HEADER = "x-ctx-admin-token";
const MIN_TOKEN_LENGTH = 16;
const LOCAL_ORIGIN = /^https?:\/\/(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/i;
const LOCAL_HOST = /^(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/i;

export function readAccessRules(adminToken: string | undefined, allowedOrigins: string[] | string | undefined): AccessRules {
  const token = adminToken?.trim() || undefined;
  if (token && token.length < MIN_TOKEN_LENGTH) {
    throw new Error(`CTX_ADMIN_TOKEN is too short: use at least ${MIN_TOKEN_LENGTH} random characters.`);
  }
  const list = typeof allowedOrigins === "string" ? allowedOrigins.split(",") : allowedOrigins ?? [];
  const origins = list.map((o) => o.trim().replace(/\/+$/, "").toLowerCase()).filter(Boolean);
  if (origins.includes("*")) {
    throw new Error("CTX_ALLOWED_ORIGINS cannot be *: any website could then read your code. List the addresses.");
  }
  return { adminToken: token, allowedOrigins: origins };
}

/** Sent by a program on this computer, to this computer's own name. The name check stops a website whose name points here. */
function fromThisComputer(req: IncomingMessage): boolean {
  const ip = req.socket.remoteAddress ?? "";
  const loopback = ip === "127.0.0.1" || ip === "::1" || ip === "::ffff:127.0.0.1";
  return loopback && LOCAL_HOST.test(req.headers.host ?? "localhost");
}

/** Browsers name the calling page in Origin; other programs send none. */
export function originAllowed(req: IncomingMessage, rules: AccessRules): boolean {
  const origin = req.headers.origin?.toLowerCase();
  if (!origin || LOCAL_ORIGIN.test(origin) || rules.allowedOrigins.includes(origin)) return true;
  // The dashboard that this server itself serves under a public name. It still needs the admin token.
  return origin.replace(/^https?:\/\//, "") === req.headers.host?.toLowerCase();
}

function sameSecret(a: string, b: string): boolean {
  const hash = (s: string) => createHash("sha256").update(s).digest();
  return timingSafeEqual(hash(a), hash(b));
}

export function callerOf(req: IncomingMessage, rules: AccessRules): Caller {
  if (!originAllowed(req, rules)) return "blocked";
  if (fromThisComputer(req)) return "local";
  const sent = req.headers[ADMIN_TOKEN_HEADER];
  if (rules.adminToken && typeof sent === "string" && sameSecret(sent.trim(), rules.adminToken)) return "admin";
  return "network";
}

/** For what only this computer's own user may do or see, whatever websites are allowed otherwise. */
export function localControlAllowed(req: IncomingMessage): boolean {
  return fromThisComputer(req) && (!req.headers.origin || LOCAL_ORIGIN.test(req.headers.origin));
}

/** Folders a workspace key may ask about from another computer: the served project and the GitHub copies. */
export function sharedRepo(repoPath: string, defaultRepoPath: string): boolean {
  const wanted = path.resolve(repoPath);
  if (wanted === path.resolve(defaultRepoPath)) return true;
  return path.dirname(wanted) === path.resolve(os.tmpdir(), "ctx-compile-repos");
}
