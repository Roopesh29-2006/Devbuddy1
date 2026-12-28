// DevBuddy page: the header bar and the chat pane (messages, progress lines, approval cards, the input).
// Everything shown is text from DevBuddy's events; nothing is computed here.
"use strict";

(() => {
  const $ = id => document.getElementById(id);
  const el = (tag, cls, text) => DB.el(tag, cls, text);
  let log;
  let open = new Map(); // approval id -> card, while it waits
  let busy = false; // DevBuddy is working (its busy events): nothing new can be sent
  let fixAllowed = false;
  let fixRepo = false; // a repo opened on this page can be proved here
  let fixWhy = "";
  let sending = false;

  function scrollDown() {
    log.scrollTop = log.scrollHeight;
  }

  function add(node) {
    const empty = $("chat-empty");
    if (empty) empty.remove();
    log.appendChild(node);
    scrollDown();
    return node;
  }

  function message(who, cls, text, earlier) {
    const m = el("div", "msg " + cls + (earlier ? " earlier" : ""));
    m.appendChild(el("span", "msg-who", who));
    m.appendChild(el("span", "msg-text", text));
    return add(m);
  }

  function setBudget(left, total) {
    if (typeof left === "number" && typeof total === "number") {
      $("bar-budget").textContent = left + " of " + total + " tests left";
    }
  }

  DB.on("config", e => {
    $("bar-url").textContent = e.baseUrl || "";
    $("bar-map").textContent = e.map ? "map " + e.map : "";
    $("bar-target").textContent = e.target || "";
    $("bar-model").textContent = e.ai || (e.model ? "model " + e.model : "");
    setBudget(e.testsLeft, e.tests);
    const example = e.pages && e.pages.length ? e.pages[0] : "a page";
    const empty = $("chat-empty");
    if (e.standalone) {
      if (empty) empty.textContent = "No API key is needed. Clone and start an app above, choose a page, then ask: can this app sustain 10000 users?";
      $("ask-text").placeholder = "Ask: can this app sustain 10000 users?";
    } else {
      if (empty) empty.textContent = "Ask about a page, for example: Can " + example + " handle 100 users?";
      $("ask-text").placeholder = "Ask about a page, for example: Can " + example + " handle 100 users?";
    }
    if (e.appStarted) {
      fixEnabled(true, "");
      loadBranches();
    } else {
      fixEnabled(false, "Proving a fix needs --app-start: DevBuddy starts each copy of your app itself.");
    }
  });

  // a repo opened above that isn't Java is proved from here, in the chat and without one
  document.addEventListener("devbuddy-repo", e => {
    fixRepo = e.detail.primaryLanguage !== "java";
    $("fix-addresses").hidden = !fixRepo;
    controls();
    loadBranches();
    loadSettings(e.detail);
  });

  DB.on("budget", e => setBudget(e.testsLeft, e.tests));

  async function loadBranches() {
    const select = $("fix-branch");
    try {
      const r = await DB.get("/branches");
      while (select.options.length > 1) select.remove(1);
      for (const b of r.branches || []) {
        const o = document.createElement("option");
        o.value = b;
        o.textContent = b;
        select.appendChild(o);
      }
    } catch (err) {
      // no list: the text field still works
    }
  }

  function fixEnabled(on, why) {
    fixAllowed = on;
    fixWhy = on ? "" : why;
    controls();
  }

  /** The input and "Test a fix" follow the chat: off while DevBuddy is busy or sending, and once it has ended. End chat stays. */
  function controls() {
    const ended = DB.isEnded();
    const askOff = ended || busy || sending;
    $("ask-text").disabled = askOff;
    $("ask-send").disabled = askOff;
    const fixOff = askOff || !(fixAllowed || fixRepo);
    for (const id of ["fix-branch", "fix-ref", "fix-addresses", "fix-send"]) $(id).disabled = fixOff;
    for (const id of ["setting-name", "setting-value", "setting-send"]) $(id).disabled = busy || sending;
    $("fix-form").title = !(fixAllowed || fixRepo) ? fixWhy : "";
  }

  DB.on("busy", e => {
    busy = e.busy === true;
    const status = $("busy-status");
    status.textContent = busy ? (e.text || "") : "";
    status.classList.toggle("on", busy);
    controls();
  });

  /** "Test a setting" is shown for Flask and Django: the pool sizes the app reads, or why there is none to test. */
  async function loadSettings(analysis) {
    const form = $("setting-form");
    form.hidden = !["flask", "django"].includes(analysis.primaryFramework);
    if (form.hidden) return;
    let r = { settings: [], why: "The app's settings couldn't be read." };
    try {
      r = await DB.get("/repo/settings");
    } catch (err) {
      // the text above is shown
    }
    const select = $("setting-name");
    select.textContent = "";
    for (const s of r.settings) {
      const o = document.createElement("option");
      o.value = s.variable;
      o.textContent = s.variable + " (now " + (s.current === null ? "unknown" : s.current) + ")";
      select.appendChild(o);
    }
    $("setting-why").textContent = r.why || "";
    $("setting-why").hidden = !r.why;
    for (const id of ["setting-name", "setting-value", "setting-send"]) $(id).hidden = !!r.why;
  }

  async function testSetting() {
    const value = parseInt($("setting-value").value, 10);
    const repo = DBRepo.getProof();
    if (!value || !repo || busy || sending) return;
    sending = true;
    controls();
    const r = await DB.post("/repo/setting", Object.assign(repo, { variable: $("setting-name").value, value: value }));
    sending = false;
    controls();
    if (r.status !== 202) add(el("div", "error", (r.json && r.json.why) || "The test was not started."));
  }

  async function prove() {
    const ref = $("fix-ref").value.trim() || $("fix-branch").value;
    if (!ref || DB.isEnded() || busy || sending) return;
    sending = true;
    controls();
    const repo = typeof DBRepo !== "undefined" && DBRepo.getProof ? DBRepo.getProof() : null;
    const addresses = $("fix-addresses").value.split(/[\s,]+/).filter(a => a.length > 0);
    const r = await DB.post("/prove", Object.assign({ ref: ref }, repo ? Object.assign(repo, { addresses: addresses }) : {}));
    sending = false;
    controls();
    if (r.status === 202) $("fix-ref").value = "";
    else add(el("div", "error", (r.json && r.json.why) || "The proof was not started."));
  }

  DB.on("connection", e => {
    const dot = $("conn-dot");
    dot.className = "dot " + (e.state === "live" ? "live" : e.state === "reconnecting" ? "reconnecting" : "ended");
    $("conn-text").textContent = e.state === "live" ? "live" : e.state === "reconnecting" ? "reconnecting"
      : e.state === "forbidden" ? "no access: open the link from the terminal" : e.state === "ended" ? "chat ended" : e.state;
  });

  DB.on("user", e => message("You", "you", e.text, e.earlier));

  DB.on("agent", e => {
    const m = message("DevBuddy", "agent" + (e.notChecked ? " not-checked" : "") + (e.warned ? " warned" : ""), "", e.earlier);
    const text = m.querySelector(".msg-text");
    if (e.notChecked) m.insertBefore(el("span", "label", "Not checked as a report"), text);
    text.textContent = e.text;
    if (e.details) { // the numbers, for whoever wants them
      const more = el("details", "steps-done");
      more.appendChild(el("summary", "steps-summary", "Details"));
      more.appendChild(el("div", "msg-text", e.details));
      m.appendChild(more);
    }
  });

  // A run's progress (DevBuddy's line and steps events): its finished lines collapse under one summary line, which
  // opens to show them; the running level is one line below it, updated in place. The run moves to the bottom
  // of the chat when it gets a new line.
  const groups = new Map(); // group id -> its box
  const loose = new Map(); // a keyed line outside a run -> its node

  function group(id) {
    if (groups.has(id)) return groups.get(id);
    const box = el("div", "steps");
    const details = el("details", "steps-done");
    const summary = el("summary", "steps-summary", "");
    const body = el("div", "steps-body");
    details.appendChild(summary);
    details.appendChild(body);
    details.hidden = true; // until its first finished line
    const live = el("div", "steps-live");
    box.appendChild(details);
    box.appendChild(live);
    const g = { box: box, details: details, summary: summary, body: body, live: live, keys: new Map() };
    groups.set(id, g);
    return g;
  }

  DB.on("line", e => {
    if (!e.group) {
      if (!e.key) { add(el("div", "line", e.text)); return; }
      let n = loose.get(e.key);
      if (!n) { n = add(el("div", "line")); loose.set(e.key, n); }
      n.textContent = e.text;
      n.classList.toggle("live", e.live === true);
      if (!e.live) loose.delete(e.key);
      return;
    }
    const g = group(e.group);
    if (e.key && e.live) {
      let n = g.keys.get(e.key);
      if (!n) { n = el("div", "line live"); g.keys.set(e.key, n); g.live.appendChild(n); }
      n.textContent = e.text;
    } else {
      if (e.key && g.keys.has(e.key)) { g.keys.get(e.key).remove(); g.keys.delete(e.key); }
      g.body.appendChild(el("div", "line", e.text));
      g.details.hidden = false;
    }
    if (log.lastChild !== g.box) add(g.box);
  });

  DB.on("steps", e => {
    const g = group(e.group);
    g.summary.textContent = e.summary;
    if (e.done) { // the run is over: a line still running (the run stopped early) is kept as it was, collapsed
      for (const n of g.keys.values()) { n.classList.remove("live"); g.body.appendChild(n); }
      g.keys.clear();
      if (g.body.childNodes.length) g.details.hidden = false;
    }
  });
  DB.on("notice", e => add(el("div", "notice" + (e.earlier ? " earlier" : ""), e.text)));
  DB.on("error", e => add(el("div", "error", e.text)));

  DB.on("approval", e => {
    const card = el("div", "approval");
    card.dataset.id = e.id;
    const kind = e.kind === "proof" ? "Prove a fix" : e.kind === "experiment" ? "Experiment" : e.kind === "install" ? "Install" : e.kind === "questions" ? "What could break my app?" : "Load test";
    card.appendChild(el("span", "approval-kind", kind));
    card.appendChild(el("span", "approval-q", String(e.question).replace(/\s*\[y\/n\]\s*$/, "")));
    const actions = el("div", "approval-actions");
    const yes = el("button", "btn btn-primary", "Yes");
    const no = el("button", "btn", "No");
    yes.type = "button";
    no.type = "button";
    yes.addEventListener("click", () => answer(e.id, true));
    no.addEventListener("click", () => answer(e.id, false));
    actions.appendChild(yes);
    actions.appendChild(no);
    actions.appendChild(el("span", "approval-keys", "or press Y / N"));
    card.appendChild(actions);
    open.set(e.id, card);
    add(card);
  });

  DB.on("answered", e => {
    const card = open.get(e.id) || log.querySelector('.approval[data-id="' + CSS.escape(e.id) + '"]');
    open.delete(e.id);
    if (!card) return;
    const actions = card.querySelector(".approval-actions");
    if (actions) actions.remove();
    card.appendChild(el("span", "approval-answer", (e.yes ? "You said yes" : "You said no") + (e.at ? ", " + e.at : "")));
  });

  DB.on("ended", e => {
    for (const card of open.values()) {
      const a = card.querySelector(".approval-actions");
      if (a) a.remove();
    }
    open.clear();
    add(el("div", "notice", e.text || "The chat has ended."));
    busy = false;
    $("busy-status").textContent = "";
    $("busy-status").classList.remove("on");
    fixEnabled(false, "The chat has ended.");
    $("end-chat").disabled = true;
  });

  async function answer(id, yes) {
    const card = open.get(id);
    if (card) for (const b of card.querySelectorAll("button")) b.disabled = true; // one answer only
    const r = await DB.post("/approve", { id: id, yes: yes });
    if (card && (r.status !== 200 || !r.json || !r.json.accepted) && open.has(id)) {
      for (const b of card.querySelectorAll("button")) b.disabled = false;
    }
  }

  async function send() {
    const box = $("ask-text");
    const text = box.value.trim();
    if (!text || DB.isEnded() || busy || sending) return;
    sending = true;
    controls();
    const payload = Object.assign({ text: text }, typeof DBRepo !== "undefined" && DBRepo.getContext ? DBRepo.getContext() : {});
    const r = await DB.post("/ask", payload);
    sending = false;
    controls();
    if (r.status === 202) box.value = "";
    else add(el("div", "error", (r.json && r.json.why) || "The question was not sent."));
  }

  document.addEventListener("DOMContentLoaded", () => {
    log = $("chat-log");
    $("ask-form").addEventListener("submit", ev => { ev.preventDefault(); send(); });
    $("setting-form").addEventListener("submit", ev => { ev.preventDefault(); testSetting(); });
    $("fix-form").addEventListener("submit", ev => { ev.preventDefault(); prove(); });
    fixEnabled(false, "");
    $("ask-text").addEventListener("keydown", ev => {
      if (ev.key === "Enter" && !ev.shiftKey) { ev.preventDefault(); send(); }
    });
    $("end-chat").addEventListener("click", () => DB.post("/exit", {}));
    document.addEventListener("keydown", ev => { // Y / N answer the visible approval card (not while typing)
      const t = ev.target;
      if (t && (t.tagName === "TEXTAREA" || t.tagName === "INPUT" || t.tagName === "SELECT")) return;
      if (ev.key !== "y" && ev.key !== "Y" && ev.key !== "n" && ev.key !== "N") return;
      const ids = Array.from(open.keys());
      if (!ids.length) return;
      ev.preventDefault();
      answer(ids[ids.length - 1], ev.key === "y" || ev.key === "Y");
    });
  });
})();
