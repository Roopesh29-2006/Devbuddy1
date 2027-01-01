import assert from "node:assert/strict";
import http from "node:http";
import { after, test } from "node:test";
import { PersonPage, plain, type Shown } from "./personPage.js";

// The page alone keeps no program running; Claude Code keeps the real one.
const alive = setInterval(() => undefined, 1000);
after(() => clearInterval(alive));

const SHOWN: Shown = { title: "May I?", lines: ["<img src=x onerror=alert(1)>"], choices: [{ title: "one", detail: "d1" }, { title: "two", detail: "d2" }], yes: "Yes", no: "No" };

type Got = { status: number; text: string; headers: http.IncomingHttpHeaders };
const send = (url: string, o: { method?: string; headers?: Record<string, string>; body?: string } = {}): Promise<Got> =>
  new Promise((resolve, reject) => {
    const q = http.request(url, { method: o.method ?? "GET", headers: o.headers, agent: false }, (r) => {
      let text = "";
      r.on("data", (c) => (text += c)).on("end", () => resolve({ status: r.statusCode!, text, headers: r.headers }));
    });
    q.on("error", reject).end(o.body);
  });

/** What a browser does with the link. */
async function opened(shown = SHOWN, times = {}) {
  let link = "";
  const page = await PersonPage.ask(shown, async (l) => ((link = l), null), times);
  const origin = new URL(link).origin;
  const first = await send(link);
  const cookie = String(first.headers["set-cookie"]![0]).split(";")[0];
  const at = origin + first.headers.location;
  const html = await send(at, { headers: { cookie } });
  const token = /name="token" value="([0-9a-f]+)"/.exec(html.text)![1];
  const post = (body: string, headers: Record<string, string> = {}, what = "answer") =>
    send(at + what, { method: "POST", headers: { cookie, origin, "content-type": "application/x-www-form-urlencoded", ...headers }, body });
  return { page, link, origin, first, cookie, at, html, token, post };
}

test("the page is on this computer only, the link works once, and everything is plain text", async () => {
  const p = await opened();
  assert.match(p.link, /^http:\/\/127\.0\.0\.1:\d+\/[0-9a-f]{64}$/);
  assert.equal(p.first.status, 303);
  assert.match(String(p.first.headers["set-cookie"]), /Path=\/[0-9a-f]+\/; HttpOnly; SameSite=Strict/);
  assert.equal((await send(p.link)).status, 410);
  assert.ok(!p.html.text.includes("<img") && p.html.text.includes("&lt;img src=x onerror=alert(1)&gt;"));
  assert.ok(!p.html.text.includes(p.link.split("/").pop()!), "the secret is not on the page");
  assert.match(String(p.html.headers["content-security-policy"]), /default-src 'none'.*frame-ancestors 'none'/);
  assert.equal(p.html.headers["cache-control"], "no-store");
  assert.equal((p.html.text.match(/type="checkbox"[^>]* checked/g) ?? []).length, 2);
  assert.match(p.html.text, /<form[^>]*><button name="answer" value="" hidden>/, "Enter on a box is no answer");
  p.page.close();
});

test("text that is not seen or turns the reading direction around is taken out", () => {
  assert.equal(plain("a\u202Eb\u200B\n<b>'\""), "a b &lt;b&gt;&#39;&quot;");
});

test("a wrong host, origin, secret, cookie or token is refused, and answers nothing", async () => {
  const p = await opened();
  const body = `token=${p.token}&answer=yes&choice=0`;
  const port = new URL(p.origin).port;
  const refused = async (r: Promise<Got>, why: string) => {
    const got = await r;
    assert.equal(got.status, 403, why);
    assert.ok(!got.text.includes("May I"), why);
  };
  for (const host of [`localhost:${port}`, `evil.example:${port}`, "127.0.0.1"]) await refused(send(p.at, { headers: { cookie: p.cookie, host } }), host);
  await refused(p.post(body, { host: `evil.example:${port}` }), "host of an answer");
  for (const origin of ["http://evil.example", "null", `http://localhost:${port}`]) await refused(p.post(body, { origin }), origin);
  await refused(send(`${p.at}answer`, { method: "POST", headers: { cookie: p.cookie }, body }), "no origin");
  await refused(send(`${p.origin}/${"0".repeat(64)}`), "wrong secret");
  await refused(send(p.at), "no cookie");
  await refused(p.post(body, { cookie: `devbuddy=${"0".repeat(64)}` }), "wrong cookie");
  await refused(p.post("token=0&answer=yes&choice=0"), "wrong token");
  await refused(p.post("answer=yes&choice=0"), "no token");
  for (const unclear of ["", "maybe"]) assert.equal((await p.post(`token=${p.token}&answer=${unclear}&choice=0`)).status, 303);
  // All of that was no answer: the real one still counts.
  await p.post(`token=${p.token}&answer=yes&choice=1`);
  assert.deepEqual(await p.page.answer(), { yes: true, chosen: [1] });
  p.page.close();
});

test("long lists are closed, and what the page offers last is pressed once and needs the page's own token", async () => {
  const p = await opened({ ...SHOWN, groups: [{ title: "Notes <2>", lines: ["<b>x</b>"] }], covers: { title: "all", lines: ["one"], closed: true } });
  assert.ok(p.html.text.includes("<details><summary>Notes &lt;2&gt;</summary><ul><li>&lt;b&gt;x&lt;/b&gt;</li></ul></details>"), p.html.text);
  assert.ok(p.html.text.includes("<details><summary>all</summary><ul><li>one</li></ul></details>") && !/<details[^>]* open/.test(p.html.text));
  let pressed = 0;
  p.page.onMore = () => (pressed++, { text: "it opens", again: false });
  const press = (token = p.token) => p.post(`token=${token}`, {}, "more");
  await press();
  await p.post(`token=${p.token}&answer=yes&choice=0`);
  p.page.show({ title: "The results", lines: [], more: { text: "2 are left", button: "Test the next 2" } });
  const now = async () => (await send(p.at, { headers: { cookie: p.cookie } })).text;
  assert.match(await now(), /2 are left[\s\S]*Test the next 2/);
  await press("0");
  assert.equal(pressed, 0);
  await press();
  await press();
  assert.equal(pressed, 1);
  assert.match(await now(), /it opens/);
  assert.doesNotMatch(await now(), /Test the next 2/);
  p.page.close();
});

test("one answer for each page: the first one stays", async () => {
  const p = await opened();
  await p.post(`token=${p.token}&answer=no`);
  assert.equal((await p.post(`token=${p.token}&answer=yes&choice=0`)).status, 303);
  assert.deepEqual(await p.page.answer(), { yes: false, end: "no" });
  const now = (await send(p.at, { headers: { cookie: p.cookie } })).text;
  assert.match(now, /Not run: you said no/);
  assert.doesNotMatch(now, /name="answer"/);
  p.page.close();
});

test("no ticked test, no answer in time, a closed page and a browser that doesn't open are each a no with its own reason", async () => {
  const none = await opened();
  await none.post(`token=${none.token}&answer=yes`);
  assert.deepEqual(await none.page.answer(), { yes: false, end: "nothing chosen" });
  none.page.close();

  const late = await opened(SHOWN, { answer: 300 });
  await new Promise((r) => setTimeout(r, 400));
  await late.post(`token=${late.token}&answer=yes&choice=0`);
  assert.deepEqual(await late.page.answer(), { yes: false, end: "no answer" }, "a late yes is no yes");
  late.page.close();

  const gone = await opened(SHOWN, { closed: 100 });
  const tab = () => {
    const q = http.get(`${gone.at}events`, { headers: { cookie: gone.cookie }, agent: false });
    q.on("error", () => undefined);
    return new Promise<http.ClientRequest>((r) => q.on("response", () => r(q)));
  };
  (await tab()).destroy();
  const again = await tab(); // a reload
  await new Promise((r) => setTimeout(r, 300));
  const early = await Promise.race([gone.page.answer(), Promise.resolve("still open")]);
  assert.equal(early, "still open");
  again.destroy();
  assert.deepEqual(await gone.page.answer(), { yes: false, end: "closed" });
  gone.page.close();

  const broken = await PersonPage.ask(SHOWN, async () => "no browser");
  assert.deepEqual(await broken.answer(), { yes: false, end: "not opened", why: "no browser" });
  const thrown = await PersonPage.ask(SHOWN, async (l) => Promise.reject(new Error(l)));
  assert.deepEqual(await thrown.answer(), { yes: false, end: "not opened", why: "the browser could not be started" }, "the link is in no message");
  const silent = await PersonPage.ask(SHOWN, async () => null, { opens: 100 });
  assert.deepEqual(await silent.answer(), { yes: false, end: "not opened", why: "the browser did not open it" });
});

test("\"this is normal\" is only next to a problem, and only after the test", async () => {
  const p = await opened();
  const asked: number[] = [];
  p.page.onNormal = async (row) => (asked.push(row), "kept");
  assert.doesNotMatch(p.html.text, /This is normal/);
  await p.post(`token=${p.token}&row=0`, {}, "normal");
  await p.post(`token=${p.token}&answer=yes&choice=0`);
  p.page.show({ title: "The results", lines: [], rows: [{ title: "one", text: "Problem: x", problem: true }, { title: "two", text: "No problem found", problem: false }] });
  const now = async () => (await send(p.at, { headers: { cookie: p.cookie } })).text;
  assert.equal(((await now()).match(/This is normal in my app/g) ?? []).length, 1);
  await p.post(`token=${p.token}&row=1`, {}, "normal");
  await p.post(`token=${p.token}&row=7`, {}, "normal");
  await p.post(`token=0&row=0`, {}, "normal");
  assert.deepEqual(asked, []);
  await p.post(`token=${p.token}&row=0`, {}, "normal");
  await p.post(`token=${p.token}&row=0`, {}, "normal");
  assert.deepEqual(asked, [0]);
  assert.doesNotMatch(await now(), /This is normal in my app/);
  p.page.close();
});
