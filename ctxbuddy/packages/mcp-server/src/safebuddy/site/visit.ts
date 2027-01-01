/** Opens a page of a website the way a browser does. Only GET, a few pages, and never a private network. */
import dns from "node:dns";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import type { Shown } from "./rules.js";

const TIMEOUT_MS = 15_000;
const MAX_BYTES = 3_000_000;

export const isThisComputer = (host: string): boolean => /^(?:localhost|127\.\d+\.\d+\.\d+|\[?::1\]?)$/i.test(host);

const PRIVATE = new net.BlockList();
for (const [address, bits] of [["0.0.0.0", 8], ["10.0.0.0", 8], ["100.64.0.0", 10], ["127.0.0.0", 8], ["169.254.0.0", 16], ["172.16.0.0", 12], ["192.0.0.0", 24], ["192.168.0.0", 16], ["198.18.0.0", 15], ["224.0.0.0", 3]] as const) PRIVATE.addSubnet(address, bits, "ipv4");
for (const [address, bits] of [["::", 127], ["fc00::", 7], ["fe80::", 10], ["ff00::", 8]] as const) PRIVATE.addSubnet(address, bits, "ipv6");

export function isPrivateAddress(address: string): boolean {
  const mapped = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/i.exec(address)?.[1];
  if (mapped) return PRIVATE.check(mapped, "ipv4");
  return net.isIPv6(address) ? PRIVATE.check(address, "ipv6") : PRIVATE.check(address, "ipv4");
}

const refused = (host: string) => new Error(`${host} is inside a private network. SafeBuddy only looks at public websites and at this computer.`);

/** The address is checked where the connection is made, so a name cannot point somewhere else a moment later. */
const publicOnly: net.LookupFunction = (host, options, done) => {
  dns.lookup(host, { ...options, all: true }, (error, found) => {
    if (error) return done(error, "", 4);
    if (found.some((a) => isPrivateAddress(a.address))) return done(refused(host), "", 4);
    if (options.all) return done(null, found);
    done(null, found[0].address, found[0].family);
  });
};

/** One request. Redirects are not followed; the caller decides. */
export function visit(address: string, headers: Record<string, string> = {}): Promise<Shown> {
  const url = new URL(address);
  if (!/^https?:$/.test(url.protocol)) return Promise.reject(new Error(`${url.protocol} is not a website`));
  const host = url.hostname.replace(/^\[|\]$/g, "");
  const here = isThisComputer(url.hostname);
  if (!here && net.isIP(host) && isPrivateAddress(host)) return Promise.reject(refused(host));
  return new Promise((resolve, reject) => {
    const req = (url.protocol === "https:" ? https : http).get(
      url,
      { agent: false, timeout: TIMEOUT_MS, headers: { "User-Agent": "SafeBuddy light check", Accept: "text/html,*/*;q=0.8", "Accept-Encoding": "identity", ...headers }, ...(here ? {} : { lookup: publicOnly }) },
      (res) => {
        const chunks: Buffer[] = [];
        let size = 0;
        const done = () => resolve({ address, status: res.statusCode ?? 0, type: String(res.headers["content-type"] ?? ""), text: Buffer.concat(chunks).toString("utf-8"), headers: res.headers });
        res.on("data", (c: Buffer) => {
          chunks.push(c);
          size += c.length;
          if (size > MAX_BYTES) (done(), req.destroy());
        });
        res.on("end", done);
        res.on("error", reject);
      }
    );
    req.on("timeout", () => req.destroy(new Error(`no answer in ${TIMEOUT_MS / 1000} seconds`)));
    req.on("error", reject);
  });
}
