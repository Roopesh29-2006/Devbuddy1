// DevBuddy page: the response-time chart. One point per finished level of the latest step-up of the page
// (slowest 5% solid, average dotted), the target as a dashed line, users on the x axis, and the running
// level as an open point. Drawn as SVG by this file; every number comes from DevBuddy's level events.
"use strict";

const DBChart = (() => {
  const NS = "http://www.w3.org/2000/svg";
  const H = 220;
  const PAD = { l: 56, r: 124, t: 26, b: 38 };
  let target = null;
  let session = null; // the step-up shown: its run session id
  let levels = [];    // finished levels of that session, in order
  let running = null; // { users, ... } of the level running now, or null
  let page = null;

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function node(tag, attrs, text) {
    const n = document.createElementNS(NS, tag);
    for (const k in attrs) n.setAttribute(k, attrs[k]);
    if (text !== undefined) n.textContent = text;
    return n;
  }

  function niceMax(v) {
    if (v <= 0) return 100;
    const p = Math.pow(10, Math.floor(Math.log10(v)));
    for (const m of [1, 2, 2.5, 5, 10]) if (m * p >= v) return m * p;
    return 10 * p;
  }

  function ms(v) {
    return Math.round(v) + " ms";
  }

  function draw() {
    const body = document.getElementById("chart-body");
    if (!levels.length && !running) return;
    body.textContent = "";
    const W = Math.max(360, body.clientWidth - 24);
    const xs = levels.map(l => l.users);
    if (running && !xs.includes(running.users)) xs.push(running.users);
    const yTop = niceMax(Math.max(target || 0, running && running.p95Ms || 0, ...levels.map(l => l.p95Ms || 0),
      ...levels.map(l => l.avgMs || 0)) * 1.1);
    const IN = 28; // the first and last points sit inside the plot, clear of the axis numbers and the target's label
    const x = i => PAD.l + IN + (xs.length === 1 ? (W - PAD.l - PAD.r - 2 * IN) / 2 : i * (W - PAD.l - PAD.r - 2 * IN) / (xs.length - 1));
    const y = v => PAD.t + (H - PAD.t - PAD.b) * (1 - Math.min(v, yTop) / yTop);
    const svg = node("svg", { width: W, height: H, viewBox: "0 0 " + W + " " + H, role: "img",
      "aria-label": "Response time per level" });
    const text = css("--text"), text2 = css("--text-2"), border = css("--border");
    for (let k = 0; k <= 4; k++) { // y grid and labels
      const v = yTop * k / 4;
      svg.appendChild(node("line", { x1: PAD.l, x2: W - PAD.r, y1: y(v), y2: y(v), stroke: border, "stroke-width": 1 }));
      svg.appendChild(node("text", { x: PAD.l - 6, y: y(v) + 4, "text-anchor": "end", class: "chart-num", fill: text2 }, Math.round(v)));
    }
    xs.forEach((u, i) => svg.appendChild(node("text", { x: x(i), y: H - PAD.b + 19, "text-anchor": "middle", class: "chart-num",
      fill: text2 }, u)));
    svg.appendChild(node("text", { x: W - PAD.r + 28, y: H - PAD.b + 19, class: "chart-label", fill: text2 }, "users"));
    svg.appendChild(node("text", { x: PAD.l - 6, y: PAD.t - 10, "text-anchor": "end", class: "chart-label", fill: text2 }, "ms"));
    if (target) {
      svg.appendChild(node("line", { x1: PAD.l, x2: W - PAD.r, y1: y(target), y2: y(target), stroke: css("--target"),
        "stroke-width": 1.5, "stroke-dasharray": "6 4" }));
      svg.appendChild(node("text", { x: W - PAD.r + 8, y: y(target) + 4, class: "chart-label", fill: text }, "target " + target + " ms"));
    }
    const line = (key, dash) => {
      if (levels.length < 2) return;
      const d = levels.map((l, i) => (i ? "L" : "M") + x(xs.indexOf(l.users)) + " " + y(l[key])).join(" ");
      svg.appendChild(node("path", { d: d, fill: "none", stroke: key === "p95Ms" ? text : text2, "stroke-width": key === "p95Ms" ? 2 : 1.5,
        "stroke-dasharray": dash }));
    };
    line("avgMs", "2 3");
    line("p95Ms", "");
    for (const l of levels) {
      const i = xs.indexOf(l.users);
      const fill = l.meetsTarget === true ? css("--good") : l.meetsTarget === false ? css("--bad") : css("--muted");
      svg.appendChild(node("circle", { cx: x(i), cy: y(l.avgMs), r: 2.5, fill: text2 }));
      const p = node("circle", { cx: x(i), cy: y(l.p95Ms), r: 4, fill: fill });
      p.appendChild(node("title", {}, l.users + " users: slowest 5% " + ms(l.p95Ms) + ", average " + ms(l.avgMs) +
        (l.errors ? ", " + l.errors + " errors" : "")));
      svg.appendChild(p);
      svg.appendChild(node("text", { x: x(i), y: y(l.p95Ms) - 8, "text-anchor": "middle", class: "chart-num", fill: text },
        Math.round(l.p95Ms)));
    }
    if (running) {
      const i = xs.indexOf(running.users);
      const hasLive = typeof running.p95Ms === "number";
      const cy = hasLive ? y(running.p95Ms) : y(0) - 10;
      svg.appendChild(node("circle", { cx: x(i), cy: cy, r: 5, fill: css("--panel"), stroke: text, "stroke-width": 1.5 }));
      svg.appendChild(node("text", { x: x(i), y: cy - 9, "text-anchor": "middle", class: "chart-num", fill: text2 },
        hasLive ? "about " + Math.round(running.p95Ms) + " so far" : "running"));
    }
    body.appendChild(svg);
    if (running) { // the running level's numbers so far (the level's final numbers replace them when it ends)
      const live = typeof running.requests === "number"
        ? "Running " + running.users + " users: " + running.elapsedSeconds + " of " + running.seconds + " s, " + running.requests
          + " requests, " + running.errors + (running.errors === 1 ? " error" : " errors") + ", average " + ms(running.avgMs)
          + ", slowest 5% about " + ms(running.p95Ms) + " so far."
        : "Running " + running.users + " users (" + running.seconds + " s)...";
      body.appendChild(DB.el("div", "chart-live small mono", live));
    }
    const legend = DB.el("div", "chart-legend small secondary",
      "Solid: slowest 5%. Dotted: average. Dashed: your target. Green or red point: met or missed the target.");
    body.appendChild(legend);
    document.getElementById("chart-note").textContent = page ? page : "";
  }

  DB.on("config", e => { if (typeof e.targetP95Ms === "number") target = e.targetP95Ms; });
  DB.on("target", e => { if (typeof e.targetP95Ms === "number") { target = e.targetP95Ms; draw(); } });

  DB.on("progress", e => {
    if (e.tag !== "stepup") return;
    if (e.state === "warmup") { // a new step-up starts
      session = null;
      levels = [];
      page = e.page;
      running = null;
      const body = document.getElementById("chart-body");
      body.textContent = "";
      body.appendChild(DB.el("p", "empty", "Warming up " + e.page + " with " + e.users + " users (not counted)..."));
      return;
    }
    if (e.state === "running") {
      page = e.page;
      running = { users: e.users, seconds: e.seconds };
      draw();
    }
    if (e.state === "live" && running && running.users === e.users) {
      running = Object.assign(running, e);
      draw();
    }
  });

  DB.on("level", e => {
    if (e.tag !== "stepup") return;
    if (session !== e.session) { session = e.session; levels = []; }
    page = e.page;
    levels.push(e);
    if (running && running.users === e.users) running = null;
    draw();
  });

  window.addEventListener("resize", () => draw());
  return { redraw: draw };
})();
