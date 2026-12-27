/**
 * Loaded into the app under attack (Node). The app answers on this computer only, whatever it asks
 * for, and cannot reach any other: no real email, payment, webhook or database can be touched.
 */
import dns from "node:dns";
import fs from "node:fs";
import net from "node:net";

// SafeBuddy sends nothing until it has seen that this file was loaded.
if (process.env.SAFEBUDDY_GUARD_FILE) fs.appendFileSync(process.env.SAFEBUDDY_GUARD_FILE, `${process.argv[1] ?? "node"}\n`);

const HERE = "127.0.0.1";
const isHere = (host: unknown) => /^(?:localhost|127(?:\.\d+){3}|::1|::ffff:127(?:\.\d+){3})$/i.test(String(host));

/** Ports the app may reach here. Others can be a real database; the high ones are the system's own temporary ports. */
const allowed = new Set((process.env.SAFEBUDDY_PORTS ?? "").split(",").map(Number));
const portAllowed = (port: unknown) => Number(port) >= 32_768 || allowed.has(Number(port));

function refused(host: unknown): Error {
  return Object.assign(new Error(`SafeBuddy blocked a connection to ${String(host)}`), { code: "ECONNREFUSED" });
}

type AnyFunction = (this: unknown, ...args: unknown[]) => unknown;

const connect = net.Socket.prototype.connect as unknown as AnyFunction;
net.Socket.prototype.connect = function (this: net.Socket, ...args: unknown[]) {
  // net.connect passes its already normalised arguments as one array.
  const first = Array.isArray(args[0]) ? (args[0] as unknown[])[0] : args[0];
  const options = typeof first === "object" && first !== null ? (first as { host?: string; path?: string; port?: unknown }) : null;
  const host = options ? options.host : typeof args[1] === "string" ? args[1] : undefined;
  const port = options ? options.port : first;
  if (!options?.path && ((host && !isHere(host)) || !portAllowed(port))) {
    process.nextTick(() => this.destroy(refused(`${host ?? "localhost"}:${String(port)}`)));
    return this;
  }
  return connect.apply(this, args);
} as typeof net.Socket.prototype.connect;

const listen = net.Server.prototype.listen as unknown as AnyFunction;
net.Server.prototype.listen = function (this: net.Server, ...args: unknown[]) {
  const [first, ...rest] = args;
  if (typeof first === "object" && first !== null) {
    const options = first as { port?: unknown; path?: unknown };
    return listen.apply(this, options.port === undefined ? args : [{ ...options, host: HERE }, ...rest]);
  }
  if (typeof first === "number" || (typeof first === "string" && /^\d+$/.test(first))) {
    const callback = args.find((a) => typeof a === "function");
    return listen.apply(this, [{ port: Number(first), host: HERE }, ...(callback ? [callback] : [])]);
  }
  return listen.apply(this, args);
} as typeof net.Server.prototype.listen;

// Looking a name up already tells its owner something, so names do not leave the computer either.
const lookup = dns.lookup as unknown as AnyFunction;
(dns as { lookup: unknown }).lookup = function (host: unknown, ...rest: unknown[]) {
  if (!host || net.isIP(String(host)) || isHere(host)) return lookup.call(dns, host, ...rest);
  const callback = rest.at(-1);
  if (typeof callback === "function") process.nextTick(() => callback(refused(host)));
  return {};
};
