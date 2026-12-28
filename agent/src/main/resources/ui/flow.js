// DevBuddy page: the live API & request flow view.
// Renders a clean, non-boxy pipeline rail paired with a hairline-separated stream of ALL endpoints
// (no truncation, no card boxes) and a sleek staged trace view for general method/database flows.
// Supports proof before/after side-by-side comparison and respects prefers-reduced-motion.
"use strict";

const DBFlow = (() => {
  const NS = "http://www.w3.org/2000/svg";
  const METHODS = new Set(["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "ANY"]);
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  const views = new Map(); // "main", "before", "after" -> view
  let mode = "main";
  let measuring = false;
  let names = { before: "before", after: "after" };

  function svgNode(tag, attrs, text) {
    const n = document.createElementNS(NS, tag);
    for (const k in attrs) n.setAttribute(k, attrs[k]);
    if (text !== undefined) n.textContent = text;
    return n;
  }

  function pctText(share, withSuffix) {
    if (typeof share !== "number" || !isFinite(share)) return "";
    const p = share * 100;
    const num = p > 0 && p < 1 ? "<1" : p >= 10 ? String(Math.round(p)) : String(Math.round(p * 10) / 10);
    return num + (withSuffix ? "% of time" : "%");
  }

  function fmtMs(v) {
    if (typeof v !== "number" || !isFinite(v) || v <= 0) return "";
    return (v >= 100 ? Math.round(v) : Math.round(v * 10) / 10) + " ms";
  }

  function fmtRps(v) {
    if (typeof v !== "number" || !isFinite(v) || v <= 0) return "";
    return (v >= 100 ? Math.round(v) : Math.round(v * 10) / 10) + " rps";
  }

  function timesText(calls) {
    return typeof calls === "number" && calls > 1
      ? String.fromCharCode(0xd7) + (Math.round(calls * 10) / 10)
      : "";
  }

  function viewKey(tag) {
    return tag === "before" || tag === "after" ? tag : "main";
  }

  function parseEndpoint(n) {
    let method = typeof n.method === "string" && n.method.trim() ? n.method.trim().toUpperCase() : "";
    let path = typeof n.path === "string" && n.path.trim() ? n.path.trim() : "";
    if (!method || !path) {
      const raw = (n.name || n.id || "").trim();
      const sp = raw.indexOf(" ");
      if (sp > 0) {
        const first = raw.substring(0, sp).toUpperCase();
        if (METHODS.has(first)) {
          if (!method) method = first;
          if (!path) path = raw.substring(sp + 1).trim();
        }
      }
      if (!path) path = raw || "/";
    }
    return { method: method, path: path };
  }

  function methodClass(method) {
    switch (method) {
      case "GET": return "flow-m-get";
      case "POST": return "flow-m-post";
      case "PUT":
      case "PATCH": return "flow-m-put";
      case "DELETE": return "flow-m-del";
      default: return "flow-m-other";
    }
  }

  function endpointTone(n, measured) {
    const st = typeof n.status === "string" ? n.status.toUpperCase() : "";
    if (st === "PASS") return "good";
    if (st === "DEGRADED") return "warn";
    if (st === "ERROR" || st === "NOT_FOUND") return "bad";
    if (st === "AUTH" || st === "SCHEMA") return "auth";
    if (st === "SKIPPED") return "waiting";
    if (measured) {
      if (n.band === "bad") return "bad";
      if (n.band === "warn") return "warn";
      return "good";
    }
    return "waiting";
  }

  function nodeTone(n, measured) {
    if (!measured) return "waiting";
    if (n.band === "bad") return "bad";
    if (n.band === "warn") return "warn";
    return "neutral";
  }

  function miniBar(share, tone) {
    const clamped = Math.max(2, Math.min(100, Math.round((share || 0) * 100)));
    const svg = svgNode("svg", {
      class: "flow-bar-svg",
      viewBox: "0 0 100 4",
      width: "52",
      height: "4",
      "aria-hidden": "true",
    });
    svg.appendChild(svgNode("rect", { class: "flow-bar-track", x: "0", y: "0", width: "100", height: "4", rx: "2" }));
    svg.appendChild(svgNode("rect", {
      class: "flow-bar-fill flow-fill-" + (tone || "neutral"),
      x: "0",
      y: "0",
      width: String(clamped),
      height: "4",
      rx: "2",
    }));
    return svg;
  }

  function poolMeter(waitShare) {
    const slots = 10;
    const filled = Math.round(Math.min(1, Math.max(0, waitShare || 0)) * slots);
    const svg = svgNode("svg", {
      class: "flow-pool-svg",
      viewBox: "0 0 70 6",
      width: "70",
      height: "6",
      "aria-hidden": "true",
    });
    for (let i = 0; i < slots; i++) {
      svg.appendChild(svgNode("rect", {
        class: i < filled ? "flow-pool-used" : "flow-pool-free",
        x: String(i * 7),
        y: "0",
        width: "5",
        height: "6",
        rx: "1",
      }));
    }
    return svg;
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
    const note = DB.el("div", "flow-note small secondary", "");
    box.appendChild(head);
    box.appendChild(stage);
    box.appendChild(note);
    const v = {
      key: key,
      box: box,
      title: title,
      label: label,
      stage: stage,
      note: note,
      flow: null,
      filter: "",
      expanded: new Set(),
      streamEl: null,
      countEl: null,
    };
    views.set(key, v);
    return v;
  }

  function pairFits(root) {
    return (root.clientWidth || 0) >= 820;
  }

  function layoutRoot() {
    const body = document.getElementById("flow-body");
    if (!body) return null;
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
    if (mode === "proof") {
      const b = views.get("before");
      const a = views.get("after");
      if (b && a && b.box.nextSibling !== a.box && a.box.parentNode === root) root.appendChild(a.box);
    }
    return root;
  }

  function drawShown() {
    layoutRoot();
    for (const v of views.values()) {
      if (v.box.isConnected) draw(v);
    }
  }

  function railStep(labelText, subText, tone, active) {
    const step = DB.el("div", "flow-rail-step" + (active ? " active" : ""));
    const dot = DB.el("span", "flow-dot flow-dot-" + tone);
    dot.setAttribute("aria-hidden", "true");
    step.appendChild(dot);
    const body = DB.el("div", "flow-rail-text");
    body.appendChild(DB.el("span", "flow-rail-name", labelText));
    if (subText) body.appendChild(DB.el("span", "flow-rail-sub", subText));
    step.appendChild(body);
    return step;
  }

  function railConnector(live) {
    const wrap = DB.el("div", "flow-rail-link" + (live ? " live" : ""));
    wrap.setAttribute("aria-hidden", "true");
    wrap.appendChild(DB.el("span", "flow-rail-line"));
    if (live && !reduced) {
      wrap.appendChild(DB.el("span", "flow-rail-pulse"));
    }
    return wrap;
  }

  function indexEdges(edges) {
    const byTarget = new Map();
    const bySource = new Map();
    for (const e of edges || []) {
      if (!byTarget.has(e.to)) byTarget.set(e.to, []);
      byTarget.get(e.to).push(e);
      if (!bySource.has(e.from)) bySource.set(e.from, []);
      bySource.get(e.from).push(e);
    }
    return { byTarget: byTarget, bySource: bySource };
  }

  function renderEndpointRows(v, endpoints, f, nodeById, edgeIdx) {
    const stream = v.streamEl;
    if (!stream) return;
    stream.textContent = "";
    const q = v.filter.trim().toLowerCase();
    const visible = q
      ? endpoints.filter(n => {
          const ep = parseEndpoint(n);
          const hay = (ep.method + " " + ep.path + " " + (n.full || "") + " " + (n.status || "") + " " + (n.handler || "")).toLowerCase();
          return hay.includes(q);
        })
      : endpoints;

    if (v.countEl) {
      const total = endpoints.length;
      const word = total === 1 ? "endpoint" : "endpoints";
      v.countEl.textContent = q && visible.length !== total
        ? visible.length + " of " + total + " " + word
        : total + " " + word;
    }

    if (visible.length === 0) {
      stream.appendChild(DB.el("div", "flow-ep-empty secondary", "No endpoints match \"" + v.filter.trim() + "\"."));
      return;
    }

    for (const n of visible) {
      const ep = parseEndpoint(n);
      const tone = endpointTone(n, f.measured);
      const isOpen = v.expanded.has(n.id);
      const incoming = (edgeIdx.byTarget.get(n.id) || [])[0] || null;
      const outgoing = edgeIdx.bySource.get(n.id) || [];

      const entry = DB.el("div", "flow-ep-entry flow-tone-" + tone + (isOpen ? " open" : ""));

      const row = document.createElement("button");
      row.type = "button";
      row.className = "flow-ep-row";
      row.setAttribute("aria-expanded", isOpen ? "true" : "false");
      if (n.full || n.name) row.title = n.full || n.name;

      const dot = DB.el("span", "flow-dot flow-dot-" + tone);
      dot.setAttribute("aria-hidden", "true");
      row.appendChild(dot);

      if (ep.method) {
        row.appendChild(DB.el("span", "flow-method mono " + methodClass(ep.method), ep.method));
      }

      row.appendChild(DB.el("span", "flow-ep-path mono", ep.path));

      const metrics = DB.el("span", "flow-ep-metrics mono");

      // Status / HTTP code readout
      const st = typeof n.status === "string" && n.status ? n.status.toUpperCase() : "";
      const code = typeof n.httpCode === "number" && n.httpCode > 0 ? String(n.httpCode) : "";
      if (code || st) {
        const badgeText = code && st && st !== "PASS"
          ? code + " " + st
          : (code || st);
        metrics.appendChild(DB.el("span", "flow-metric-status flow-st-" + tone, badgeText));
      }

      // Latency readout (prefer p95Ms, fall back to probeMs)
      const lat = typeof n.p95Ms === "number" && n.p95Ms > 0
        ? n.p95Ms
        : (typeof n.probeMs === "number" && n.probeMs > 0 ? n.probeMs : 0);
      if (lat > 0) {
        metrics.appendChild(DB.el("span", "flow-metric-val flow-val-" + tone, fmtMs(lat)));
      }

      // RPS readout
      const rps = typeof n.rps === "number" && n.rps > 0
        ? n.rps
        : (f.measured && incoming && typeof incoming.rate === "number" && incoming.rate > 0 && n.loadTested !== false ? incoming.rate : 0);
      if (rps > 0) {
        metrics.appendChild(DB.el("span", "flow-metric-muted", fmtRps(rps)));
      }

      // Share bar or share % when measured
      if (f.measured && typeof n.share === "number" && n.share > 0) {
        const shareWrap = DB.el("span", "flow-share-wrap");
        shareWrap.appendChild(miniBar(n.share, tone));
        if (!lat && !rps) {
          shareWrap.appendChild(DB.el("span", "flow-metric-muted", pctText(n.share, false)));
        }
        metrics.appendChild(shareWrap);
      }

      row.appendChild(metrics);
      entry.appendChild(row);

      // Detail drawer (shown on click)
      const detail = DB.el("div", "flow-ep-detail");
      detail.hidden = !isOpen;
      const parts = [];
      if (n.full && n.full !== n.name) parts.push(n.full);
      if (n.file && (!n.full || !n.full.includes(n.file))) {
        parts.push(n.file + (n.line ? ":" + n.line : ""));
      }
      if (n.handler) parts.push("handler: " + n.handler);
      if (n.framework) parts.push(n.framework);
      if (typeof n.probeMs === "number" && n.probeMs > 0 && typeof n.p95Ms === "number" && n.p95Ms > 0) {
        parts.push("probe " + fmtMs(n.probeMs) + " · p95 " + fmtMs(n.p95Ms));
      }
      if (typeof n.errorRatePct === "number" && n.errorRatePct > 0) {
        parts.push("errors " + (Math.round(n.errorRatePct * 10) / 10) + "%");
      }
      if (n.loadTested === true) parts.push("load-tested");
      if (f.measured && typeof n.share === "number" && n.share > 0) {
        parts.push(pctText(n.share, true));
      }
      if (outgoing.length > 0) {
        const targets = outgoing
          .map(e => nodeById.get(e.to))
          .filter(Boolean)
          .map(t => t.name);
        if (targets.length > 0) parts.push("-> " + targets.join(", "));
      }
      detail.textContent = parts.length > 0 ? parts.join("  ·  ") : (ep.method ? ep.method + " " : "") + ep.path;
      entry.appendChild(detail);

      row.addEventListener("click", () => {
        const nowOpen = !v.expanded.has(n.id);
        if (nowOpen) v.expanded.add(n.id);
        else v.expanded.delete(n.id);
        row.setAttribute("aria-expanded", nowOpen ? "true" : "false");
        entry.classList.toggle("open", nowOpen);
        detail.hidden = !nowOpen;
      });

      stream.appendChild(entry);
    }
  }

  function renderEndpointFlow(v, f, endpoints, nodeById, edgeIdx) {
    const stage = v.stage;
    const live = Boolean(f.measured);
    const activePulse = live && !measuring;

    const clients = f.nodes.filter(n => n.kind === "page" || (n.col === 0 && n.kind !== "endpoint"));
    const apps = f.nodes.filter(n => n.kind !== "endpoint" && n.kind !== "page" && n.col === 1);
    const downstream = f.nodes.filter(n => n.kind !== "endpoint" && (typeof n.col === "number" ? n.col >= 3 : (n.kind === "host" || n.kind === "outside" || n.kind === "database" || n.kind === "pool")));

    // 1. Sleek Horizontal Pipeline Rail
    const rail = DB.el("div", "flow-rail");
    rail.setAttribute("role", "region");
    rail.setAttribute("aria-label", "Live API flow pipeline for " + (f.page || "endpoints"));

    const railFlow = DB.el("div", "flow-rail-chain");

    if (clients.length > 0) {
      const c = clients[0];
      railFlow.appendChild(railStep(c.name, "", nodeTone(c, live), false));
      railFlow.appendChild(railConnector(activePulse));
    }

    if (apps.length > 0) {
      const a = apps[0];
      const dot = a.name.lastIndexOf(".");
      const appTitle = dot > 0 ? a.name.substring(dot + 1) : a.name;
      const appSub = dot > 0 ? a.name.substring(0, dot) : "";
      railFlow.appendChild(railStep(appTitle, appSub, nodeTone(a, live), false));
      railFlow.appendChild(railConnector(activePulse));
    }

    const epTone = endpoints.some(n => endpointTone(n, live) === "bad")
      ? "bad"
      : (endpoints.some(n => endpointTone(n, live) === "warn") ? "warn" : (live ? "good" : "waiting"));
    const epStageLabel = endpoints.length + (endpoints.length === 1 ? " endpoint" : " endpoints");
    railFlow.appendChild(railStep(epStageLabel, live ? "all routes" : "discovered", epTone, true));

    if (downstream.length > 0) {
      railFlow.appendChild(railConnector(activePulse));
      const downWrap = DB.el("div", "flow-rail-down");
      for (const d of downstream) {
        const chip = DB.el("span", "flow-down-node");
        if (d.full) chip.title = d.full;
        const dot = DB.el("span", "flow-dot flow-dot-" + nodeTone(d, live));
        dot.setAttribute("aria-hidden", "true");
        chip.appendChild(dot);
        chip.appendChild(DB.el("span", "flow-down-name", d.name));
        downWrap.appendChild(chip);
      }
      railFlow.appendChild(downWrap);
    }

    rail.appendChild(railFlow);

    // Right-side live state indicator
    const state = DB.el("div", "flow-rail-state");
    if (live) {
      const liveDot = DB.el("span", "flow-live-dot" + (activePulse ? " pulsing" : ""));
      liveDot.setAttribute("aria-hidden", "true");
      state.appendChild(liveDot);
      state.appendChild(DB.el("span", "flow-live-text", measuring ? "measuring..." : "live"));
    } else {
      state.appendChild(DB.el("span", "flow-live-text secondary", "code map"));
    }
    rail.appendChild(state);
    stage.appendChild(rail);

    // 2. Summary & optional filter bar
    const bar = DB.el("div", "flow-ep-bar");
    const left = DB.el("div", "flow-ep-summary");
    const countEl = DB.el("span", "flow-ep-count mono", endpoints.length + (endpoints.length === 1 ? " endpoint" : " endpoints"));
    v.countEl = countEl;
    left.appendChild(countEl);

    if (live) {
      let ok = 0, warn = 0, bad = 0, auth = 0;
      for (const n of endpoints) {
        const t = endpointTone(n, true);
        if (t === "good") ok++;
        else if (t === "warn") warn++;
        else if (t === "bad") bad++;
        else if (t === "auth") auth++;
      }
      const addStat = (num, text, tone) => {
        if (num <= 0) return;
        const s = DB.el("span", "flow-stat-chip");
        const d = DB.el("span", "flow-dot flow-dot-" + tone);
        d.setAttribute("aria-hidden", "true");
        s.appendChild(d);
        s.appendChild(document.createTextNode(num + " " + text));
        left.appendChild(s);
      };
      addStat(ok, "ok", "good");
      addStat(warn, "warn", "warn");
      addStat(bad, "error", "bad");
      addStat(auth, "auth/schema", "auth");
    }
    bar.appendChild(left);

    if (endpoints.length >= 8) {
      const input = document.createElement("input");
      input.type = "search";
      input.className = "flow-filter-input mono";
      input.placeholder = "Filter endpoints...";
      input.setAttribute("aria-label", "Filter endpoints");
      input.value = v.filter;
      input.addEventListener("input", () => {
        v.filter = input.value;
        renderEndpointRows(v, endpoints, f, nodeById, edgeIdx);
      });
      bar.appendChild(input);
      if (v.restoreFocus) {
        input.focus();
        if (typeof v.selStart === "number" && typeof v.selEnd === "number") {
          try { input.setSelectionRange(v.selStart, v.selEnd); } catch (err) { /* ignore */ }
        }
      }
    }
    stage.appendChild(bar);

    // 3. Airy, hairline-separated endpoint stream (all endpoints visible & scrollable)
    const stream = DB.el("div", "flow-ep-stream");
    stream.setAttribute("role", "list");
    stream.setAttribute("aria-label", "All API endpoints");
    v.streamEl = stream;
    stage.appendChild(stream);

    renderEndpointRows(v, endpoints, f, nodeById, edgeIdx);

    // 4. Footer note
    if (live) {
      v.note.textContent = "Showing all " + endpoints.length + (endpoints.length === 1 ? " endpoint" : " endpoints")
        + ". Click any endpoint for route details."
        + (measuring ? " Measuring live load..." : "");
    } else {
      v.note.textContent = "All " + endpoints.length + " discovered "
        + (endpoints.length === 1 ? "endpoint" : "endpoints")
        + " from the repo scan. Live status, latency, and throughput appear when a check or sweep runs.";
    }
  }

  function renderTraceFlow(v, f, edgeIdx) {
    const stage = v.stage;
    const live = Boolean(f.measured);
    const activePulse = live && !measuring;

    const colMap = new Map();
    for (const n of f.nodes) {
      const c = typeof n.col === "number" ? n.col : 1;
      if (!colMap.has(c)) colMap.set(c, []);
      colMap.get(c).push(n);
    }
    const cols = Array.from(colMap.keys()).sort((a, b) => a - b);

    const wrap = DB.el("div", "flow-trace");
    wrap.setAttribute("role", "region");
    wrap.setAttribute("aria-label", "Request flow of " + (f.page || "endpoint"));

    if (live && measuring) {
      wrap.appendChild(DB.el("span", "flow-measuring", "measuring..."));
    }

    const colsEl = DB.el("div", "flow-trace-cols");
    cols.forEach((colNum, idx) => {
      if (idx > 0) {
        colsEl.appendChild(railConnector(activePulse));
      }
      const colEl = DB.el("div", "flow-trace-col");
      const nodes = colMap.get(colNum);
      for (const n of nodes) {
        const tone = nodeTone(n, live);
        const incoming = edgeIdx.byTarget.get(n.id) || [];
        let maxCalls = 0;
        let heavy = false;
        for (const e of incoming) {
          if (typeof e.callsPerRequest === "number" && e.callsPerRequest > maxCalls) maxCalls = e.callsPerRequest;
          if (live && e.heaviest === true) heavy = true;
        }

        const row = DB.el("div", "flow-trace-node flow-tone-" + tone);
        if (n.full || n.name) row.title = n.full || n.name;

        const top = DB.el("div", "flow-trace-top");
        const dot = DB.el("span", "flow-dot flow-dot-" + tone);
        dot.setAttribute("aria-hidden", "true");
        top.appendChild(dot);

        const dotIdx = n.kind === "method" ? n.name.lastIndexOf(".") : -1;
        const first = dotIdx > 0 ? n.name.substring(dotIdx + 1) : n.kind === "pool" ? "pool" : n.name;
        const second = dotIdx > 0 ? n.name.substring(0, dotIdx)
          : n.kind === "pool" && n.size ? n.size + " connections"
          : n.kind === "page" ? "the page" : "";

        top.appendChild(DB.el("span", "flow-trace-name", first));

        const callLabel = timesText(maxCalls);
        if (callLabel) {
          top.appendChild(DB.el("span", "flow-trace-calls mono" + (heavy ? " heavy" : ""), callLabel));
        }
        row.appendChild(top);

        if (second) {
          row.appendChild(DB.el("div", "flow-trace-sub secondary", second));
        }

        if (live) {
          const shareVal = n.kind === "pool" ? n.waitShare : n.share;
          let line = n.kind === "pool" ? "wait " + pctText(n.waitShare, true) : pctText(n.share, true);
          if (n.kind === "database" && typeof n.callsPerRequest === "number") {
            line = Math.round(n.callsPerRequest) + " calls, " + line;
          }
          if (line) {
            const foot = DB.el("div", "flow-trace-foot");
            foot.appendChild(DB.el("span", "flow-trace-metric mono flow-val-" + tone, line));
            if (n.kind === "pool") {
              foot.appendChild(poolMeter(n.waitShare));
            } else if (typeof shareVal === "number" && shareVal > 0) {
              foot.appendChild(miniBar(shareVal, tone));
            }
            row.appendChild(foot);
          }
        }

        colEl.appendChild(row);
      }
      colsEl.appendChild(colEl);
    });

    wrap.appendChild(colsEl);
    stage.appendChild(wrap);

    if (live) {
      const sample = typeof f.sampleRatio === "number" ? Math.round(f.sampleRatio * 100) + "%" : "a share";
      v.note.textContent = "Drawn from measured traces (about " + sample + " of requests sampled)."
        + (reduced ? " Motion is off." : "");
    } else {
      v.note.textContent = "The page's path from the code map. Measured timings appear when the first level completes.";
    }
  }

  function draw(v) {
    const f = v.flow;
    if (!f || !Array.isArray(f.nodes)) return;
    const prevInput = v.stage.querySelector(".flow-filter-input");
    v.restoreFocus = Boolean(prevInput && document.activeElement === prevInput);
    v.selStart = v.restoreFocus ? prevInput.selectionStart : null;
    v.selEnd = v.restoreFocus ? prevInput.selectionEnd : null;

    v.title.textContent = v.key === "main" ? "" : names[v.key];
    v.label.textContent = f.label || "";
    v.stage.textContent = "";
    v.streamEl = null;
    v.countEl = null;

    const nodeById = new Map();
    for (const n of f.nodes) nodeById.set(n.id, n);
    const edgeIdx = indexEdges(f.edges);
    const endpoints = f.nodes.filter(n => n.kind === "endpoint");

    if (endpoints.length > 0) {
      renderEndpointFlow(v, f, endpoints, nodeById, edgeIdx);
    } else {
      renderTraceFlow(v, f, edgeIdx);
    }
  }

  function setMeasuring(on) {
    if (on === measuring) return;
    measuring = on;
    for (const v of views.values()) {
      if (v.box.isConnected && v.flow && v.flow.measured) draw(v);
    }
  }

  DB.on("progress", e => { if (e.state === "running" || e.state === "live") setMeasuring(true); });
  DB.on("level", () => setMeasuring(false));
  DB.on("steps", e => { if (e.done) setMeasuring(false); });
  DB.on("busy", e => { if (!e.busy) setMeasuring(false); });

  DB.on("flow", e => {
    const key = viewKey(e.tag);
    mode = key === "main" ? "main" : "proof";
    const v = view(key);
    v.flow = e;
    drawShown();
    const lbl = document.getElementById("flow-label");
    if (lbl) lbl.textContent = e.page || "";
  });

  DB.on("proofStart", e => {
    names = { before: "before (" + e.before + ")", after: "after (" + e.what + ")" };
    for (const k of ["before", "after"]) {
      if (views.has(k)) views.get(k).title.textContent = names[k];
    }
  });

  window.addEventListener("resize", () => {
    const root = document.querySelector("#flow-body .flow-root");
    if (root && mode === "proof") {
      root.className = "flow-root" + (pairFits(root) ? " flow-pair" : "");
    }
  });

  return {};
})();
