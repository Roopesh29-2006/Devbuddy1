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

  const NS = "http://www.w3.org/2000/svg";

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function svgNode(tag, attrs, text) {
    const n = document.createElementNS(NS, tag);
    for (const k in attrs) n.setAttribute(k, attrs[k]);
    if (text !== undefined) n.textContent = text;
    return n;
  }

  /** Two horizontal bars (slowest 5%) against the target as a dashed line; the numbers written beside them. */
  function bars(rows, target) {
    const W = 520, rowH = 26, labelW = 150, top = 18, H = top + rows.length * rowH + 6;
    const max = Math.max(target || 0, ...rows.map(r => r.value)) * 1.15 || 1;
    const x = v => labelW + (W - labelW - 70) * v / max;
    const svg = svgNode("svg", { width: W, height: H, viewBox: "0 0 " + W + " " + H, role: "img", "aria-label": "Slowest 5% compared" });
    rows.forEach((r, i) => {
      const y = top + i * rowH;
      svg.appendChild(svgNode("text", { x: 0, y: y + 13, class: "card-bar-label", fill: css("--text-2") }, r.label));
      const met = typeof target === "number" ? r.value < target : null;
      svg.appendChild(svgNode("rect", { x: labelW, y: y + 2, width: Math.max(1, x(r.value) - labelW), height: 14,
        fill: met === true ? css("--good") : met === false ? css("--bad") : css("--text-2") }));
      svg.appendChild(svgNode("text", { x: x(r.value) + 6, y: y + 13, class: "card-bar-num", fill: css("--text") }, Math.round(r.value) + " ms"));
    });
    if (typeof target === "number") {
      svg.appendChild(svgNode("line", { x1: x(target), x2: x(target), y1: 4, y2: H - 2, stroke: css("--target"), "stroke-width": 1.5,
        "stroke-dasharray": "6 4" }));
      svg.appendChild(svgNode("text", { x: x(target), y: 11, "text-anchor": "middle", class: "card-bar-label", fill: css("--text") },
        "target " + target + " ms"));
    }
    return svg;
  }

  function card(cls, title, note) {
    const c = el("div", "panel card " + cls);
    const head = el("div", "panel-head");
    head.appendChild(el("span", "panel-title", title));
    if (note) head.appendChild(el("span", "panel-note", note));
    c.appendChild(head);
    const body = el("div", "panel-body");
    c.appendChild(body);
    $("cards").prepend(c); // the newest first
    return body;
  }

  const KIND_WORDS = {
    CAPACITY: "a bigger value helped (too few connections)",
    QUEUE_MOVED: "the wait moved into the database (the work per request is the cause)",
    NO_EFFECT: "no effect (not the bottleneck)",
    INCONCLUSIVE: "inconclusive",
  };

  DB.on("experiment", e => {
    const body = card("experiment-card", "Experiment (DevBuddy)", e.page);
    body.appendChild(el("div", "card-line", e.setting + " = " + e.value + " (was " + e.current + ")"));
    body.appendChild(el("div", "card-result", "Result: " + (KIND_WORDS[e.classification] || e.classification)));
    body.appendChild(el("div", "card-line", e.summary));
    if (typeof e.beforeP95Ms === "number" && typeof e.withP95Ms === "number") {
      body.appendChild(el("div", "card-sub small secondary", "Slowest 5% at " + e.comparedAtUsers + " users"));
      body.appendChild(bars([{ label: "now (" + e.current + ")", value: e.beforeP95Ms },
        { label: "with " + e.value, value: e.withP95Ms }], e.targetP95Ms));
    }
  });

  const RESULT_BAND = { "PROVEN": "good", "BROKE SOMETHING": "bad", "WORSE": "bad", "IMPROVED": "warn" };

  DB.on("proof", e => {
    const body = card("proof-card", "Proof (DevBuddy)", e.page);
    const head = el("div", "card-result-row");
    head.appendChild(el("span", "card-what mono", e.what || ""));
    head.appendChild(el("span", "card-badge " + (RESULT_BAND[e.result] || "neutral"), e.result || ""));
    body.appendChild(head);
    if (e.why) body.appendChild(el("div", "card-line", e.why));
    if (typeof e.beforeP95Ms === "number" && typeof e.afterP95Ms === "number") {
      body.appendChild(el("div", "card-sub small secondary", "Slowest 5% at " + e.comparedAtUsers + " users"));
      body.appendChild(bars([{ label: "before (" + (e.before || "current") + ")", value: e.beforeP95Ms },
        { label: "after (" + (e.after || "branch") + ")", value: e.afterP95Ms }], e.targetP95Ms));
    }
    for (const line of e.lines || []) {
      const warn = line.startsWith("What broke") || line.startsWith("Speed not compared");
      body.appendChild(el("div", "card-line" + (line.startsWith("Runs:") ? " mono small secondary" : "") + (warn ? " card-warning" : ""), line));
    }
  });

  const SETTING_BAND = { "HELPED": "good", "MADE IT WORSE": "bad" };

  DB.on("setting_test", e => {
    const body = card("setting-card", "Setting test (DevBuddy)", e.page);
    const head = el("div", "card-result-row");
    head.appendChild(el("span", "card-what mono", e.setting + ": " + (e.current === undefined ? "" : e.current + " -> ") + e.value));
    head.appendChild(el("span", "card-badge " + (SETTING_BAND[e.result] || "neutral"), e.result || ""));
    body.appendChild(head);
    if (e.why) body.appendChild(el("div", "card-line", e.why));
    if (typeof e.beforeP95Ms === "number" && typeof e.afterP95Ms === "number") {
      body.appendChild(el("div", "card-sub small secondary", "Slowest 5% at " + e.comparedAtUsers + " users"));
      body.appendChild(bars([{ label: "now (" + e.current + ")", value: e.beforeP95Ms },
        { label: "with " + e.value, value: e.afterP95Ms }], e.targetP95Ms));
    }
    for (const line of e.lines || []) body.appendChild(el("div", "card-line", line));
  });

  return { handlesReports: true, el: el };
})();
