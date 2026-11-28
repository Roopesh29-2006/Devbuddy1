// DevBuddy page: the verdict strip and the report sections (the same sections and lines the console
// prints, from DevBuddy's structured report; evidence references in a muted monospace line under each claim).
"use strict";

const DBCards = (() => {
  const $ = id => document.getElementById(id);
  const el = (tag, cls, text) => DB.el(tag, cls, text);

  DB.on("verdict", e => {
    const strip = $("verdict");
    strip.classList.remove("good", "bad");
    strip.classList.add(e.missed ? "bad" : "good");
    $("verdict-page").textContent = e.page || "";
    $("verdict-text").textContent = e.line || "";
  });

  function section(s) {
    const box = el("div", "report-section report-" + (s.kind || "section"));
    if (s.title) box.appendChild(el("div", "report-title", s.title));
    for (const r of s.rows || []) {
      const row = el("div", "report-row" + (r.heading ? " report-heading" : "") + (r.role === "removed" ? " report-removed" : "")
        + (r.role === "note" ? " report-note-row" : ""));
      row.appendChild(el("div", "report-text", r.text));
      if (r.evidence) row.appendChild(el("div", "report-evidence mono", r.evidence));
      box.appendChild(row);
    }
    return box;
  }

  DB.on("report", e => {
    const body = $("report-body");
    body.textContent = "";
    if (!e.sections) { // an earlier report of a resumed chat: exactly as it was shown then
      body.appendChild(el("pre", "report-rendered", e.rendered || ""));
      $("report-note").textContent = "from earlier in this chat";
      return;
    }
    body.appendChild(el("div", "report-headline", e.heading + (e.page ? " - " + e.page : "")));
    if (e.verdictLine) {
      const v = el("div", "report-section");
      v.appendChild(el("div", "report-title", "Measured against the target (DevBuddy)"));
      v.appendChild(el("div", "report-text", e.verdictLine));
      body.appendChild(v);
    }
    if (e.unverified && e.unverified.length) {
      const u = el("div", "report-section report-unverified");
      u.appendChild(el("div", "report-title", "Unverified: some evidence references could not be found"));
      for (const line of e.unverified) u.appendChild(el("div", "report-text", line));
      body.appendChild(u);
    }
    for (const s of e.sections) body.appendChild(section(s));
    $("report-note").textContent = e.fallback ? "DevBuddy's own results (no checked report)" : e.verified === false ? "unverified" : "checked by DevBuddy";
  });

  return { handlesReports: true, el: el };
})();
