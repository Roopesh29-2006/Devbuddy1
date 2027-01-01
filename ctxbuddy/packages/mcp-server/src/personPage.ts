import { spawn } from "node:child_process";
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import http from "node:http";
import type { AddressInfo } from "node:net";

/**
 * The pages on which the person answers, in their own browser. A page is served on this computer only, on a random port, and
 * opens with a link that works once. Everything on it is plain text. One page takes one answer; a closed page, or no answer
 * in time, is a no. The link stays inside this process and the browser: it is in no message, report or error.
 */

export const ANSWER_MS = 10 * 60_000;
/** A reload drops the connection for a moment; a closed page doesn't come back. */
const CLOSED_MS = 6_000;
/** The browser was told to open the link and did not come. */
const OPENS_MS = 2 * 60_000;
/** How long the results stay there. */
const KEPT_MS = 2 * 3_600_000;
const MAX_BODY = 64 * 1024;

export type Ended = "no" | "closed" | "no answer" | "nothing chosen" | "not opened";

export type Said = { yes: true; chosen: number[] } | { yes: false; end: Ended; why?: string };

/** What a page shows. All of it is text, never HTML. */
export interface Shown {
  title: string;
  lines?: string[];
  /** Each with a box that is ticked. */
  choices?: { title: string; detail: string }[];
  /** The same, without a box: the yes is for all of them. */
  items?: { title: string; lines: string[] }[];
  /** Long lists, closed: a click on the title opens one. */
  groups?: { title: string; lines: string[] }[];
  /** Whole files, shown as they are. */
  files?: { name: string; text: string }[];
  /** Between the boxes and the buttons. */
  after?: string[];
  /** Small, below: what a yes covers, all of it. */
  covers?: { title: string; lines: string[]; closed?: boolean };
  yes: string;
  no: string;
  /** What a closed page is called; else "Not run". */
  not?: string;
}

export interface Row {
  title: string;
  text: string;
  /** Only a problem can be called normal. */
  problem: boolean;
  normal?: boolean;
  /** Only the person knows, and it is no problem: two buttons instead. */
  question?: string;
  /** Before and after a change, side by side, under DevBuddy's word for it. */
  compare?: { word: string; bad: boolean; before: string; now: string };
}

export type After = { title: string; lines: string[]; rows?: Row[]; foot?: string[]; more?: { text: string; button: string } };

/** A list that is closed; the browser opens it with a click, without a script. */
const fold = (title: string, lines: string[]): string => `<details><summary>${plain(title)}</summary><ul>${lines.map((l) => `<li>${plain(l)}</li>`).join("")}</ul></details>`;

/** Tells the browser to open the link; the answer is why it couldn't, or null. Never the link itself. */
export type OpenLink = (link: string) => Promise<string | null>;

export const openLink: OpenLink = (link) =>
  new Promise((resolve) => {
    const [cmd, args]: [string, string[]] =
      process.platform === "win32" ? ["rundll32", ["url.dll,FileProtocolHandler", link]] : [process.platform === "darwin" ? "open" : "xdg-open", [link]];
    const late = setTimeout(() => resolve(null), 5_000); // some go on running with the browser
    const end = (why: string | null) => (clearTimeout(late), resolve(why));
    try {
      const child = spawn(cmd, args, { stdio: "ignore", detached: true, windowsHide: true });
      child.on("error", () => end("this computer has no program that opens a browser"));
      child.on("exit", (code) => end(code ? "the browser could not be started" : null));
      child.unref();
    } catch {
      end("this computer has no program that opens a browser");
    }
  });

/** Text only. Signs that are not seen, such as those that turn the reading direction around, could show another text than the one that runs. */
export const plain = (s: string): string =>
  s
    .replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]+/gu, " ")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");

const same = (a: string, b: string): boolean => timingSafeEqual(createHash("sha256").update(a).digest(), createHash("sha256").update(b).digest());
const secret = (): string => randomBytes(32).toString("hex");

const STYLE = `:root{color-scheme:light dark}body{font:17px/1.5 system-ui,sans-serif;max-width:46rem;margin:2.5rem auto;padding:0 1.25rem}
h1{font-size:1.6rem;line-height:1.25}label,.row{display:block;border:1px solid #8886;border-radius:.6rem;padding:.9rem 1rem;margin:.7rem 0}
label{cursor:pointer}.ba{display:grid;grid-template-columns:1fr 1fr;gap:.8rem;margin:.6rem 0}.ba span{border-left:3px solid #8886;padding-left:.7rem}.ba i{display:block;font-size:.85rem;font-style:normal;opacity:.75}label input{width:1.2rem;height:1.2rem;margin-right:.6rem;vertical-align:-.15rem}b{font-weight:600}.d{display:block;margin:.3rem 0 0 1.95rem}
.row .d{margin-left:0}button{font:inherit;font-weight:600;padding:.6rem 1.3rem;border-radius:.6rem;border:1px solid #8888;margin:.4rem .6rem .4rem 0;cursor:pointer}
button.yes{background:#1a6b3c;border-color:#1a6b3c;color:#fff}pre{white-space:pre-wrap;overflow-wrap:anywhere;font-size:.85rem;border:1px solid #8886;border-radius:.6rem;padding:.9rem 1rem}.small{font-size:.88rem;opacity:.85;margin-top:2rem}.small li,li{overflow-wrap:anywhere}.p{color:#b3261e}details{border:1px solid #8886;border-radius:.6rem;padding:.6rem 1rem;margin:.5rem 0}summary{cursor:pointer;font-weight:600}
@media(prefers-color-scheme:dark){.p{color:#ffb4ab}}`;

/** Reloads when there is something new, and tells the server that the page is still open. */
const SCRIPT = `document.addEventListener("keydown",function(k){if(k.key==="Enter"&&k.target.tagName==="INPUT")k.preventDefault()});var n=0,e=new EventSource("events");e.onopen=function(){n=0};e.addEventListener("new",function(){e.close();location.reload()});
e.onerror=function(){if(++n>8){e.close();document.getElementById("gone").textContent="DevBuddy is not running any more. Nothing can be answered here."}};`;

export class PersonPage {
  private readonly link = secret();
  private readonly cookie = secret();
  private readonly token = secret();
  private readonly base = `/${randomBytes(12).toString("hex")}/`;
  private readonly server: http.Server;
  private origin = "";
  private linkUsed = false;
  private seen = false;
  private said?: Said;
  private give!: (s: Said) => void;
  private readonly answered = new Promise<Said>((r) => (this.give = r));
  private after?: After;
  private readonly open = new Set<http.ServerResponse>();
  private readonly timers = new Set<NodeJS.Timeout>();
  /** The person called the row with this number normal; the answer is what the page says then, or null when it was not kept. */
  onNormal?: (row: number) => Promise<string | null>;
  /** The same for the answer to the question of a row. */
  onQuestion?: (row: number, yes: boolean) => Promise<string | null>;

  /** The person wants what the page offers last; the answer is what the page says then, and `again`: the button stays. */
  onMore?: () => { text: string; again: boolean };

  private constructor(private readonly shown: Shown, private readonly closedMs: number) {
    this.server = http.createServer((q, r) => {
      this.handle(q, r).catch(() => (r.headersSent ? r.destroy() : this.send(r, 500, "Something went wrong here.")));
    });
  }

  /** Opens the page in the browser. The answer comes from {@link answer}. */
  static async ask(shown: Shown, open: OpenLink = openLink, times: { answer?: number; opens?: number; closed?: number } = {}): Promise<PersonPage> {
    const page = new PersonPage(shown, times.closed ?? CLOSED_MS);
    try {
      await new Promise<void>((ok, bad) => page.server.once("error", bad).listen(0, "127.0.0.1", ok));
    } catch {
      page.end({ yes: false, end: "not opened", why: "no free port was found on this computer" });
      return page;
    }
    page.server.unref();
    page.origin = `http://127.0.0.1:${(page.server.address() as AddressInfo).port}`;
    page.later(times.answer ?? ANSWER_MS, () => page.end({ yes: false, end: "no answer" }));
    page.later(KEPT_MS, () => page.close());
    const why = await open(`${page.origin}/${page.link}`).catch(() => "the browser could not be started");
    if (why) page.end({ yes: false, end: "not opened", why });
    else page.later(times.opens ?? OPENS_MS, () => page.seen || page.end({ yes: false, end: "not opened", why: "the browser did not open it" }));
    return page;
  }

  answer(): Promise<Said> {
    return this.answered;
  }

  /** What the page shows from now on, after the answer. */
  show(after: After): void {
    this.after = after;
    for (const r of this.open) r.write("event: new\ndata: 1\n\n");
  }

  /** Changes only what the page offers last; the rest stays as the person left it. */
  offer(more: After["more"]): void {
    if (this.after) this.show({ ...this.after, more });
  }

  close(): void {
    for (const t of this.timers) clearTimeout(t);
    for (const r of this.open) r.end();
    this.server.close();
    this.server.closeAllConnections();
  }

  private later(ms: number, then: () => void): void {
    const t = setTimeout(then, ms);
    t.unref?.();
    this.timers.add(t);
  }

  private end(s: Said): void {
    if (this.said) return;
    this.said = s;
    this.give(s);
    if (!s.yes && s.end !== "no" && s.end !== "nothing chosen") this.show({ title: this.shown.not ?? "Not run", lines: [s.end === "no answer" ? "There was no answer in 10 minutes, which counts as a no." : "This page was closed, which counts as a no."] });
    if (!s.yes && s.end === "not opened") this.close();
  }

  private send(r: http.ServerResponse, status: number, body: string, more: http.OutgoingHttpHeaders = {}): void {
    r.writeHead(status, { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "Referrer-Policy": "same-origin", "Cross-Origin-Resource-Policy": "same-origin", ...more });
    r.end(body);
  }

  private async handle(q: http.IncomingMessage, r: http.ServerResponse): Promise<void> {
    const no = () => this.send(r, 403, "Not allowed.");
    // Another name for this computer, or another website that leads here, is refused.
    if (q.headers.host !== this.origin.slice("http://".length)) return no();
    if (q.headers.origin !== undefined && q.headers.origin !== this.origin) return no();
    const url = q.url ?? "/";
    if (q.method === "GET" && same(url, `/${this.link}`)) {
      if (this.linkUsed) return this.send(r, 410, "This link was used already. It works only once.");
      this.linkUsed = true;
      return this.send(r, 303, "", { Location: this.base, "Set-Cookie": `devbuddy=${this.cookie}; Path=${this.base}; HttpOnly; SameSite=Strict` });
    }
    const cookie = /(?:^|;\s*)devbuddy=([0-9a-f]+)/.exec(q.headers.cookie ?? "")?.[1] ?? "";
    if (!same(cookie, this.cookie) || !url.startsWith(this.base)) return no();
    const what = url.slice(this.base.length);
    if (q.method === "GET" && what === "") {
      this.seen = true;
      const nonce = randomBytes(16).toString("base64");
      const csp = `default-src 'none'; style-src 'nonce-${nonce}'; script-src 'nonce-${nonce}'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'`;
      return this.send(r, 200, this.html(nonce), { "Content-Type": "text/html; charset=utf-8", "Content-Security-Policy": csp, "X-Frame-Options": "DENY" });
    }
    if (q.method === "GET" && what === "events") return this.listen(r);
    if (q.method !== "POST" || !["answer", "normal", "question", "more"].includes(what)) return this.send(r, 404, "There is nothing here.");
    if (q.headers.origin !== this.origin) return no(); // a browser always names it here
    const form = await this.body(q);
    if (!form || !same(form.get("token") ?? "", this.token)) return no();
    if (what === "normal") await this.normal(Number(form.get("row") ?? "x"));
    else if (what === "more") this.more();
    else if (what === "question") await this.question(Number(form.get("row") ?? "x"), form.get("answer"));
    else {
      // The first answer stays; a second click only sees the page again.
      if (this.said) return this.send(r, 303, "", { Location: this.base });
      const answer = form.get("answer");
      if (answer !== "yes" && answer !== "no") return this.send(r, 303, "", { Location: this.base });
      const all = (this.shown.choices ?? []).map((_, i) => i);
      const chosen = all.filter((i) => form.getAll("choice").includes(String(i)));
      if (answer === "no") {
        this.show({ title: `${this.shown.not ?? "Not run"}: you said no`, lines: ["You can close this page."] });
        this.end({ yes: false, end: "no" });
      } else if (all.length && !chosen.length) {
        this.show({ title: "Not run: no test was chosen", lines: ["You can close this page."] });
        this.end({ yes: false, end: "nothing chosen" });
      } else {
        this.after ??= { title: "Thank you", lines: ["DevBuddy is starting."] };
        this.end({ yes: true, chosen });
      }
    }
    this.send(r, 303, "", { Location: this.base });
  }

  private async normal(row: number): Promise<void> {
    const it = this.after?.rows?.[row];
    if (!it?.problem || it.normal || !this.onNormal) return;
    it.normal = true; // one answer for each
    const text = await this.onNormal(row).catch(() => null);
    if (text === null) it.normal = false;
    it.text = text ?? `${it.text} (DevBuddy could not keep that this is normal.)`;
  }

  private more(): void {
    const it = this.after?.more;
    if (!it?.button || !this.onMore) return;
    const { text, again } = this.onMore();
    this.after!.more = { text, button: again ? it.button : "" };
  }

  private async question(row: number, answer: string | null): Promise<void> {
    const it = this.after?.rows?.[row];
    if (!it?.question || !this.onQuestion || (answer !== "yes" && answer !== "no")) return;
    const asked = it.question;
    it.question = undefined; // one answer for each
    const text = await this.onQuestion(row, answer === "yes").catch(() => null);
    it.text = text ?? `${asked} DevBuddy could not keep your answer.`;
  }

  private body(q: http.IncomingMessage): Promise<URLSearchParams | null> {
    return new Promise((resolve) => {
      let text = "";
      q.setEncoding("utf-8");
      q.on("data", (c: string) => {
        text += c;
        if (text.length > MAX_BODY) {
          resolve(null);
          q.destroy();
        }
      });
      q.on("end", () => resolve(new URLSearchParams(text)));
      q.on("error", () => resolve(null));
    });
  }

  private listen(r: http.ServerResponse): void {
    r.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-store" });
    r.write("retry: 1000\n\n");
    this.open.add(r);
    const alive = setInterval(() => r.write(": here\n\n"), 15_000);
    alive.unref?.();
    r.on("close", () => {
      clearInterval(alive);
      this.open.delete(r);
      if (!this.said) this.later(this.closedMs, () => this.open.size || this.end({ yes: false, end: "closed" }));
    });
  }

  /** The Enter key on a box presses the first button of a form, so that one is hidden and answers nothing. */
  private html(nonce: string): string {
    const p = (lines: string[] = []) => lines.map((l) => `<p>${plain(l)}</p>`).join("");
    const hidden = `<input type="hidden" name="token" value="${this.token}">`;
    const s = this.shown;
    const a = this.after;
    const body = a
      ? `<h1>${plain(a.title)}</h1>${p(a.lines)}${(a.rows ?? [])
          .map(
            (row, i) =>
              `<div class="row"><b>${plain(row.title)}</b>${
                row.compare
                  ? `<span class="d${row.compare.bad ? " p" : ""}"><b>${plain(row.compare.word)}</b></span><div class="ba"><span><i>Before</i>${plain(row.compare.before)}</span><span><i>Now</i>${plain(row.compare.now)}</span></div>`
                  : ""
              }<span class="d${row.problem && !row.normal ? " p" : ""}">${plain(row.text)}</span>${
                row.problem && !row.normal ? `<form method="post" action="normal">${hidden}<input type="hidden" name="row" value="${i}"><button>This is normal in my app</button></form>` : ""
              }${
                row.question
                  ? `<span class="d">${plain(row.question)}</span><form method="post" action="question">${hidden}<input type="hidden" name="row" value="${i}"><button name="answer" value="yes">Yes, this is right</button><button name="answer" value="no">No</button></form>`
                  : ""
              }</div>`
          )
          .join("")}${
          a.more ? `<div class="row"><span class="d">${plain(a.more.text)}</span>${a.more.button ? `<form method="post" action="more">${hidden}<button>${plain(a.more.button)}</button></form>` : ""}</div>` : ""
        }<div class="small">${p(a.foot)}</div>`
      : `<h1>${plain(s.title)}</h1><form method="post" action="answer" autocomplete="off"><button name="answer" value="" hidden></button>${hidden}${p(s.lines)}${(s.groups ?? []).map((g) => fold(g.title, g.lines)).join("")}${(s.choices ?? [])
          .map((c, i) => `<label><input type="checkbox" name="choice" value="${i}" checked><b>${plain(c.title)}</b><span class="d">${plain(c.detail)}</span></label>`)
          .join("")}${(s.items ?? []).map((c) => `<div class="row"><b>${plain(c.title)}</b>${c.lines.map((l) => `<span class="d">${plain(l)}</span>`).join("")}</div>`).join("")}${(s.files ?? []).map((f) => `<p><b>${plain(f.name)}</b></p><pre>${f.text.split("\n").map((l) => l.split("\t").map(plain).join("\t")).join("\n")}</pre>`).join("")}${p(s.after)}<p><button class="yes" name="answer" value="yes">${plain(s.yes)}</button><button name="answer" value="no">${plain(s.no)}</button></p>${
          s.covers?.closed ? `<div class="small">${fold(s.covers.title, s.covers.lines)}</div>` : s.covers ? `<div class="small"><p>${plain(s.covers.title)}</p><ul>${s.covers.lines.map((l) => `<li>${plain(l)}</li>`).join("")}</ul></div>` : ""
        }</form>`;
    return `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>DevBuddy</title><style nonce="${nonce}">${STYLE}</style></head><body>${body}<p id="gone" class="p"></p><script nonce="${nonce}">${SCRIPT}</script></body></html>`;
  }
}
