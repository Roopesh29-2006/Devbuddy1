// DevBuddy page: the live flow graph. Draws what DevBuddy's flow events say (nodes, edges, shares, calls
// per request, rates); computes no number of its own beyond turning rates into moving dots. Nodes keep
// the place they first got, so nothing jumps between updates. With prefers-reduced-motion there are no
// moving dots: edge thickness shows the rate instead.
"use strict";

const DBFlow = (() => {
  const NS = "http://www.w3.org/2000/svg";
  const BOX_W = 168, BOX_H = 58, ROW_H = 78, PAD = 16;
  const PAIR_MIN_BOX = 120; // the narrowest readable box when a proof's flows sit side by side
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  const views = new Map(); // "main", "before", "after" -> view
  let mode = "main";
  let names = { before: "before", after: "after" };

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function svgNode(tag, attrs, text) {
    const n = document.createElementNS(NS, tag);
    for (const k in attrs) n.setAttribute(k, attrs[k]);
    if (text !== undefined) n.textContent = text;
    return n;
  }

  function pct(share) {
    if (typeof share !== "number") return "";
    const p = share * 100;
    return (p > 0 && p < 1 ? "<1" : p >= 10 ? Math.round(p) : (Math.round(p * 10) / 10)) + "% of time";
  }

  function times(calls) {
    return typeof calls === "number" && calls > 1 ? "x" + (Math.round(calls * 10) / 10) : "";
  }

  function viewKey(tag) {
    return tag === "before" || tag === "after" ? tag : "main";
  }

  function view(key) {
    if (views.has(key)) return views.get(key);
    const box = DB.el("div", "flow-view");
    const head = DB.el("div", "flow-view-head");
    const title = DB.el("span", "flow-view-title", key === "main" ? "" : names[key]);
    const label = DB.el("span", "flow-view-label small secondary", "");
    head.appendChild(title);
    head.appendChild(label);
    const stage = DB.el("div", "flow-stage");
    const canvas = document.createElement("canvas");
    canvas.className = "flow-dots";
    canvas.setAttribute("aria-hidden", "true");
    const note = DB.el("div", "flow-note small secondary", "");
    box.appendChild(head);
    box.appendChild(stage);
    box.appendChild(note);
    const v = { key, box, title, label, stage, canvas, note, slots: new Map(), rows: new Map(), flow: null, geom: [], dots: [], spawn: new Map(), last: 0 };
    views.set(key, v);
    return v;
  }

  function place(v, n) { // the node's slot: given once, kept after
    if (!v.slots.has(n.id)) {
      const col = typeof n.col === "number" ? n.col : 1;
      const used = v.rows.get(col) || 0;
      v.slots.set(n.id, { col: col, row: used });
      v.rows.set(col, used + 1);
    }
    return v.slots.get(n.id);
  }

  function layoutRoot() {
    const body = document.getElementById("flow-body");
    const empty = body.querySelector(".empty");
    if (empty) empty.remove();
    let root = body.querySelector(".flow-root");
    if (!root) {
      root = DB.el("div", "flow-root");
      body.appendChild(root);
    }
    root.className = "flow-root" + (mode === "proof" && pairFits(root) ? " flow-pair" : "");
    for (const [k, v] of views) {
      const show = mode === "proof" ? (k === "before" || k === "after") : k === "main";
      if (show && v.box.parentNode !== root) root.appendChild(v.box);
      if (!show && v.box.parentNode) v.box.remove();
    }
    if (mode === "proof") { // before left, after right
      const b = views.get("before"), a = views.get("after");
      if (b && a && b.box.nextSibling !== a.box && a.box.parentNode === root) root.appendChild(a.box);
    }
    return root;
  }

  /**
   * A proof's two flows go side by side only when each half has room for its columns at a readable box
   * width; otherwise "before" sits above "after", both full width.
   */
  function pairFits(root) {
    let cols = 1;
    for (const k of ["before", "after"]) {
      const v = views.get(k);
      if (v && v.flow) cols = Math.max(cols, ...v.flow.nodes.map(n => (typeof n.col === "number" ? n.col : 1) + 1));
    }
    const half = (root.clientWidth - 12) / 2;
    return half >= 2 * PAD + cols * (PAIR_MIN_BOX + 30) - 30;
  }

  function drawShown() {
    layoutRoot();
    for (const v of views.values()) if (v.box.isConnected) draw(v);
  }

  function draw(v) {
    const f = v.flow;
    if (!f) return;
    v.title.textContent = v.key === "main" ? "" : names[v.key];
    v.label.textContent = f.label || "";
    const stage = v.stage;
    stage.textContent = "";
    const width = Math.max(360, stage.clientWidth || (v.box.clientWidth - 2) || 640);
    const cols = Math.max(1, ...f.nodes.map(n => place(v, n).col + 1));
    const GAP = 30; // room between columns for the edges and their labels
    const colW = (width - 2 * PAD + GAP) / cols;
    const boxW = Math.max(84, Math.min(BOX_W, colW - GAP));
    const chars = Math.max(6, Math.floor((boxW - 14) / 6.6)); // what fits of a name at 12px
    const rowsUsed = Math.max(1, ...Array.from(v.rows.values()));
    const height = PAD * 2 + rowsUsed * ROW_H - (ROW_H - BOX_H);
    const svg = svgNode("svg", { width: width, height: height, viewBox: "0 0 " + width + " " + height, role: "img",
      "aria-label": "Request flow of " + f.page });
    const pos = new Map();
    for (const n of f.nodes) {
      const s = place(v, n);
      pos.set(n.id, { x: PAD + s.col * colW, y: PAD + s.row * ROW_H, w: boxW, h: BOX_H });
    }
    const text = css("--text"), text2 = css("--text-2"), border = css("--border");
    const maxRate = Math.max(1, ...f.edges.map(e => e.rate || 0));
    v.geom = [];
    for (const e of f.edges) { // edges under the nodes
      const a = pos.get(e.from), b = pos.get(e.to);
      if (!a || !b) continue;
      const x1 = a.x + a.w, y1 = a.y + a.h / 2, x2 = b.x, y2 = b.y + b.h / 2;
      const dx = Math.max(24, (x2 - x1) / 2);
      const d = "M" + x1 + " " + y1 + " C" + (x1 + dx) + " " + y1 + " " + (x2 - dx) + " " + y2 + " " + x2 + " " + y2;
      const thick = f.measured && reduced ? 1 + 6 * (e.rate || 0) / maxRate : 1.25;
      svg.appendChild(svgNode("path", { d: d, fill: "none", stroke: f.measured ? text2 : border, "stroke-width": thick,
        "stroke-dasharray": f.measured ? "" : "4 3" }));
      const label = times(e.callsPerRequest);
      if (label) {
        svg.appendChild(svgNode("text", { x: x2 - 4, y: y2 - 6, "text-anchor": "end", class: "flow-num", fill: text }, label));
      }
      v.geom.push({ edge: e, p: [x1, y1, x1 + dx, y1, x2 - dx, y2, x2, y2] });
    }
    for (const n of f.nodes) {
      const p = pos.get(n.id);
      const band = f.measured ? n.band || "neutral" : "waiting";
      const g = svgNode("g", { class: "flow-node flow-" + band + " flow-kind-" + n.kind });
      g.appendChild(svgNode("title", {}, n.full || n.name));
      g.appendChild(svgNode("rect", { x: p.x, y: p.y, width: p.w, height: p.h, rx: 2,
        fill: band === "bad" ? css("--bad-bg") : band === "warn" ? css("--warn-bg") : css("--panel"),
        stroke: band === "bad" ? css("--bad") : band === "warn" ? css("--warn") : border,
        "stroke-width": band === "bad" || band === "warn" ? 1.5 : 1, "stroke-dasharray": band === "waiting" ? "4 3" : "" }));
      const fit = (s, max) => s.length > max ? s.substring(0, max - 1) + "..." : s;
      // methods: the method on the first line, its class on the second; others: the name, then a plain kind line
      const dot = n.kind === "method" ? n.name.lastIndexOf(".") : -1;
      const first = dot > 0 ? n.name.substring(dot + 1) : n.kind === "pool" ? "pool" : n.name;
      const second = dot > 0 ? n.name.substring(0, dot) : n.kind === "pool" && n.size ? n.size + " connections"
        : n.kind === "page" ? "the page" : "";
      g.appendChild(svgNode("text", { x: p.x + 8, y: p.y + 17, class: "flow-name", fill: f.measured ? text : text2 }, fit(first, chars)));
      if (second) g.appendChild(svgNode("text", { x: p.x + 8, y: p.y + 32, class: "flow-sub", fill: text2 }, fit(second, chars + 2)));
      if (f.measured) {
        let line = n.kind === "pool" ? "wait " + pct(n.waitShare) : pct(n.share);
        if (n.kind === "database" && typeof n.callsPerRequest === "number") line = Math.round(n.callsPerRequest) + " calls, " + line;
        if (line.length > chars) line = line.replace(" of time", "");
        g.appendChild(svgNode("text", { x: p.x + 8, y: p.y + 49, class: "flow-num", fill: band === "bad" ? css("--bad") : text2 }, line));
        if (n.kind === "pool") { // a queue that fills by the wait share, under the box's text
          const slots = 10, filled = Math.round(Math.min(1, n.waitShare || 0) * slots);
          for (let i = 0; i < slots; i++) {
            g.appendChild(svgNode("rect", { x: p.x + 8 + i * 7, y: p.y + p.h + 4, width: 5, height: 5,
              fill: i < filled ? css("--bad") : border }));
          }
        }
      }
      svg.appendChild(g);
    }
    stage.appendChild(svg);
    v.canvas.width = width;
    v.canvas.height = height;
    stage.appendChild(v.canvas);
    if (f.measured) {
      const sample = typeof f.sampleRatio === "number" ? Math.round(f.sampleRatio * 100) + "%" : "a share";
      v.note.textContent = "Drawn from measured traces (about " + sample + " of requests sampled). Dots show rates, not individual users."
        + (reduced ? " Motion is off: thicker lines carry more calls." : " 1 dot = " + f.dotScale + (f.dotScale === 1 ? " call." : " calls."));
    } else {
      v.note.textContent = "The page's path from the code map. Numbers and dots appear when the first level is measured.";
    }
  }

  function bezier(p, t) {
    const u = 1 - t;
    const x = u * u * u * p[0] + 3 * u * u * t * p[2] + 3 * u * t * t * p[4] + t * t * t * p[6];
    const y = u * u * u * p[1] + 3 * u * u * t * p[3] + 3 * u * t * t * p[5] + t * t * t * p[7];
    return [x, y];
  }

  function tick(now) {
    for (const v of views.values()) {
      if (!v.flow || !v.flow.measured || reduced || !v.box.isConnected) continue;
      const dt = v.last ? Math.min(0.1, (now - v.last) / 1000) : 0;
      v.last = now;
      const cap = v.flow.maxDots || 400;
      const scale = v.flow.dotScale || 1;
      for (const g of v.geom) { // new dots at each edge's measured rate
        const per = (g.edge.rate || 0) / scale;
        const acc = (v.spawn.get(g) || 0) + per * dt;
        let whole = Math.floor(acc);
        v.spawn.set(g, acc - whole);
        while (whole-- > 0 && v.dots.length < cap) v.dots.push({ g: g, t: 0 });
      }
      for (const d of v.dots) d.t += dt / Math.max(0.1, d.g.edge.travelSeconds || 1);
      v.dots = v.dots.filter(d => d.t < 1 && v.geom.includes(d.g));
      const ctx = v.canvas.getContext("2d");
      ctx.clearRect(0, 0, v.canvas.width, v.canvas.height);
      ctx.fillStyle = css("--text-2");
      for (const d of v.dots) {
        const [x, y] = bezier(d.g.p, d.t);
        ctx.beginPath();
        ctx.arc(x, y, 2, 0, Math.PI * 2);
        ctx.fill();
      }
    }
    requestAnimationFrame(tick);
  }

  DB.on("flow", e => {
    const key = viewKey(e.tag);
    mode = key === "main" ? "main" : "proof";
    const v = view(key);
    v.flow = e;
    v.dots = [];
    v.spawn = new Map();
    drawShown(); // the layout may change (a proof's pair): every shown flow is drawn at its new width
    document.getElementById("flow-label").textContent = e.page || "";
  });

  DB.on("proofStart", e => { // the names of the two copies
    names = { before: "before (" + e.before + ")", after: "after (" + e.what + ")" };
    for (const k of ["before", "after"]) if (views.has(k)) views.get(k).title.textContent = names[k];
  });

  window.addEventListener("resize", () => drawShown());
  if (!reduced) requestAnimationFrame(tick);
  return {};
})();
