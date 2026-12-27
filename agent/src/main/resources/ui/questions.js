// DevBuddy page: "What could break my app?". One card per question, the best 5 first. Every line comes from DevBuddy's
// events and is written by code or checked by code there; names of the app and words of the AI are only ever shown as text.
"use strict";

(() => {
  const $ = id => document.getElementById(id);
  const el = (tag, cls, text) => DB.el(tag, cls, text);
  let coming = []; // questions of the run that is going on

  function line(label, text) {
    const n = el("div", "question-line");
    n.appendChild(el("span", "question-label", label));
    n.appendChild(el("span", "", text));
    return n;
  }

  function card(q) {
    const c = el("article", "question-card" + (q.fixed ? " fixed" : ""));
    c.appendChild(el("div", "question-page mono", q.fixed ? "Fixed question, not from your app" : q.page));
    c.appendChild(el("h3", "question-text", q.question));
    c.appendChild(line("Who gets hurt:", q.who));
    if (!q.fixed) c.appendChild(el("div", "question-line question-measured", q.measured));
    for (const t of q.tryLines || []) c.appendChild(el("div", "question-line question-try", t));
    const none = q.test === "no test yet";
    c.appendChild(line("Test:", q.test)).classList.toggle("secondary", none);
    return c;
  }

  function cards(list) {
    const box = el("div", "question-cards");
    for (const q of list) box.appendChild(card(q));
    return box;
  }

  /** A closed list that says how much is in it. */
  function more(title, list, node) {
    if (!list.length) return null;
    const d = el("details", "question-more");
    d.appendChild(el("summary", "", title + " (" + list.length + ")"));
    d.appendChild(node(list));
    return d;
  }

  function pages(list) {
    const box = el("div", "question-pages");
    for (const p of list) {
      const n = el("div", "question-line");
      n.appendChild(el("span", "mono", p.page));
      n.appendChild(el("span", "secondary", ": " + (p.why || p.reason || "no reason given")));
      box.appendChild(n);
    }
    return box;
  }

  function show(parts) {
    const body = $("questions-body");
    body.textContent = "";
    for (const p of parts) if (p) body.appendChild(p);
  }

  function status(text) {
    $("questions-panel").hidden = false;
    $("questions-status").textContent = text;
  }

  DB.on("approval", e => {
    if (e.kind !== "questions") return;
    coming = [];
    show([]);
    $("questions-note").textContent = "";
    status("DevBuddy asks you first: answer in the chat.");
    $("questions-panel").scrollIntoView({ block: "nearest" });
  });

  DB.on("questions_progress", e => status(e.text));

  DB.on("question", e => {
    coming.push(e);
    show([el("div", "question-title", "Questions so far"), cards(coming)]);
  });

  DB.on("questions_done", e => {
    const asked = e.questions || [];
    const ids = e.best || [];
    const best = ids.map(id => asked.find(q => q.id === id)).filter(Boolean);
    const rest = asked.filter(q => !ids.includes(q.id));
    const not = e.notLooked || [];
    const unreliable = not.filter(p => p.why.startsWith("not reliable"));
    status(asked.length ? "These are questions, not results: nothing was tested yet." : "");
    $("questions-note").textContent = e.calls ? e.model + ", " + e.calls + " of " + e.mostCalls + " AI calls, "
      + e.tokens.toLocaleString("en-US") + (e.tokensComplete ? "" : " or more") + " tokens, " + e.seconds + " s" : "";
    show([
      ...[e.trouble, e.blind, e.power].filter(Boolean).map(t => el("div", "question-warning", t)),
      best.length ? el("div", "question-title", best.length === 1 ? "The most important question" : "The " + best.length + " most important questions") : null,
      best.length ? cards(best) : null,
      e.fixed ? cards(e.fixed) : null,
      unreliable.length ? el("div", "question-title", "Not reliable") : null,
      unreliable.length ? pages(unreliable) : null,
      best.length ? more("More questions", rest, cards) : rest.length ? cards(rest) : null,
      more("Looks healthy to the AI, not tested", e.healthy || [], pages),
      more("Pages not looked at", not.filter(p => !unreliable.includes(p)), pages),
      more("Questions that DevBuddy rejected", e.rejected || [], list => pages(list.map(r => ({ page: r.page, why: "\"" + r.text + "\" Rejected: " + r.reason })))),
    ]);
  });
})();
