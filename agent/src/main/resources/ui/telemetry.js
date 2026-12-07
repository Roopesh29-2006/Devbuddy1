// DevBuddy Live Telemetry & "What DevBuddy Calculates" Dashboard.
// Streams 1-second OS/Process CPU, RAM, JVM Heap, Threads, Live RPS, p50/p95/p99, Error Rate,
// and transparent calculation breakdowns via SSE (/telemetry), rendered as pure offline SVG charts.
"use strict";

const DBTelemetry = (() => {
  const NS = "http://www.w3.org/2000/svg";
  const $ = id => document.getElementById(id);
  const el = (tag, cls, text) => DB.el(tag, cls, text);
  const MAX_POINTS = 60;
  let points = [];

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function svgNode(tag, attrs, text) {
    const n = document.createElementNS(NS, tag);
    for (const k in attrs) n.setAttribute(k, attrs[k]);
    if (text !== undefined) n.textContent = String(text);
    return n;
  }

  function setTileTone(id, tone) {
    const val = $(id);
    if (!val || !val.parentElement) return;
    val.parentElement.classList.remove("good", "warn", "bad");
    if (tone === "good" || tone === "warn" || tone === "bad") val.parentElement.classList.add(tone);
  }

  function updateKpis(snap) {
    const sys = snap.system || {};
    const load = snap.load || {};
    const calc = snap.calculations || {};
    const verdict = calc.verdictComputation || {};

    const osCpu = typeof sys.systemCpuPct === "number" ? sys.systemCpuPct : 0;
    const procCpu = typeof sys.processCpuPct === "number" ? sys.processCpuPct : 0;
    const sysRam = typeof sys.sysMemPct === "number" ? sys.sysMemPct : 0;
    const jvmUsed = typeof sys.jvmUsedMb === "number" ? sys.jvmUsedMb : 0;
    const jvmMax = typeof sys.jvmMaxMb === "number" ? sys.jvmMaxMb : 0;
    const jvmPct = typeof sys.jvmMemPct === "number" ? sys.jvmMemPct : 0;
    const rps = typeof load.rps === "number" ? load.rps : 0;
    const p50 = typeof load.p50Ms === "number" ? load.p50Ms : 0;
    const p95 = typeof load.p95Ms === "number" ? load.p95Ms : 0;
    const p99 = typeof load.p99Ms === "number" ? load.p99Ms : 0;
    const errPct = typeof load.errorRatePct === "number" ? load.errorRatePct : 0;
    const target = typeof load.targetP95Ms === "number" ? load.targetP95Ms : 1000;

    $("kpi-os-cpu").textContent = osCpu.toFixed(1) + "%";
    $("kpi-cores").textContent = (sys.cpuCores || 0) + " cores";
    setTileTone("kpi-os-cpu", osCpu > 85 ? "bad" : osCpu > 70 ? "warn" : "good");

    $("kpi-proc-cpu").textContent = procCpu.toFixed(1) + "%";
    $("kpi-threads").textContent = (sys.threads || 0) + " threads";

    $("kpi-sys-ram").textContent = sysRam.toFixed(1) + "%";
    $("kpi-sys-ram-mb").textContent = (sys.sysUsedMb || 0) + " / " + (sys.sysTotalMb || 0) + " MB";
    setTileTone("kpi-sys-ram", sysRam > 85 ? "bad" : sysRam > 75 ? "warn" : "good");

    $("kpi-jvm-ram").textContent = jvmUsed + " MB";
    $("kpi-jvm-pct").textContent = jvmPct.toFixed(1) + "% of " + jvmMax + " MB";

    $("kpi-rps").textContent = rps.toFixed(1);
    $("kpi-users").textContent = (load.users || 0) + " users";

    $("kpi-p95").textContent = Math.round(p95) + " ms";
    $("kpi-p50-p99").textContent = "p50 " + Math.round(p50) + " | p99 " + Math.round(p99);
    setTileTone("kpi-p95", p95 <= 0 ? "" : p95 <= target ? "good" : "bad");

    $("kpi-err").textContent = errPct.toFixed(2) + "%";
    $("kpi-reqs").textContent = (load.requests || 0) + " reqs";
    setTileTone("kpi-err", (load.requests || 0) === 0 ? "" : errPct < 1 ? "good" : "bad");

    $("kpi-verdict").textContent = verdict.code || "IDLE";
    $("kpi-phase").textContent = load.endpoint ? load.endpoint : (load.phase || "live");
    setTileTone("kpi-verdict", verdict.status || "");

    const t = new Date(snap.ts || Date.now());
    $("telemetry-status").textContent = "Live " + t.toLocaleTimeString() + (load.running ? " | Load test active" : " | 1s stream");
  }

  function drawCpuChart() {
    const box = $("cpu-chart-box");
    if (!box) return;
    box.textContent = "";
    const W = Math.max(300, box.clientWidth - 8);
    const H = 160;
    const PAD = { l: 42, r: 16, t: 16, b: 26 };
    const plotW = W - PAD.l - PAD.r;
    const plotH = H - PAD.t - PAD.b;

    const svg = svgNode("svg", { width: W, height: H, viewBox: "0 0 " + W + " " + H, role: "img", "aria-label": "Live CPU and RAM utilization" });
    const border = css("--border"), text2 = css("--text-2"), accent = css("--accent"), good = css("--good"), bad = css("--bad"), text = css("--text");

    const y = pct => PAD.t + plotH * (1 - Math.max(0, Math.min(100, pct)) / 100);
    const x = i => PAD.l + (points.length <= 1 ? plotW : (i / (MAX_POINTS - 1)) * plotW);

    for (const v of [0, 25, 50, 75, 100]) {
      svg.appendChild(svgNode("line", { x1: PAD.l, x2: W - PAD.r, y1: y(v), y2: y(v), stroke: border, "stroke-width": 1 }));
      svg.appendChild(svgNode("text", { x: PAD.l - 6, y: y(v) + 4, "text-anchor": "end", class: "chart-num", fill: text2 }, v + "%"));
    }
    // 85% saturation rule line
    svg.appendChild(svgNode("line", { x1: PAD.l, x2: W - PAD.r, y1: y(85), y2: y(85), stroke: bad, "stroke-width": 1, "stroke-dasharray": "4 4" }));

    const offset = Math.max(0, MAX_POINTS - points.length);
    const pathFor = getter => points.map((p, i) => (i === 0 ? "M" : "L") + x(offset + i).toFixed(1) + " " + y(getter(p)).toFixed(1)).join(" ");

    if (points.length >= 2) {
      svg.appendChild(svgNode("path", { d: pathFor(p => (p.system && p.system.sysMemPct) || 0), fill: "none", stroke: good, "stroke-width": 1.5, "stroke-dasharray": "3 3" }));
      svg.appendChild(svgNode("path", { d: pathFor(p => (p.system && p.system.processCpuPct) || 0), fill: "none", stroke: text, "stroke-width": 1.5, "stroke-dasharray": "5 3" }));
      svg.appendChild(svgNode("path", { d: pathFor(p => (p.system && p.system.systemCpuPct) || 0), fill: "none", stroke: accent, "stroke-width": 2.2 }));
    }
    if (points.length >= 1) {
      const last = points[points.length - 1];
      const lx = x(offset + points.length - 1);
      svg.appendChild(svgNode("circle", { cx: lx, cy: y((last.system && last.system.systemCpuPct) || 0), r: 3.5, fill: accent }));
    }
    svg.appendChild(svgNode("text", { x: PAD.l, y: H - 6, class: "chart-label", fill: text2 }, "Blue: OS CPU | Dashed: Process CPU | Green: RAM | Red: 85% limit"));
    box.appendChild(svg);
  }

  function drawLoadChart() {
    const box = $("load-chart-box");
    if (!box) return;
    box.textContent = "";
    const W = Math.max(300, box.clientWidth - 8);
    const H = 160;
    const PAD = { l: 48, r: 44, t: 16, b: 26 };
    const plotW = W - PAD.l - PAD.r;
    const plotH = H - PAD.t - PAD.b;

    const svg = svgNode("svg", { width: W, height: H, viewBox: "0 0 " + W + " " + H, role: "img", "aria-label": "Live latency p95 and RPS" });
    const border = css("--border"), text2 = css("--text-2"), accent = css("--accent"), good = css("--good"), targetCol = css("--target");

    const latest = points.length ? points[points.length - 1] : null;
    const targetMs = (latest && latest.load && latest.load.targetP95Ms) || 1000;
    const maxP95 = Math.max(targetMs * 1.15, 100, ...points.map(p => (p.load && p.load.p95Ms) || 0) );
    const maxRps = Math.max(10, ...points.map(p => (p.load && p.load.rps) || 0)) * 1.2;

    const yMs = v => PAD.t + plotH * (1 - Math.max(0, Math.min(maxP95, v)) / maxP95);
    const yRps = v => PAD.t + plotH * (1 - Math.max(0, Math.min(maxRps, v)) / maxRps);
    const x = i => PAD.l + (points.length <= 1 ? plotW : (i / (MAX_POINTS - 1)) * plotW);

    for (let k = 0; k <= 4; k++) {
      const v = (maxP95 * k) / 4;
      svg.appendChild(svgNode("line", { x1: PAD.l, x2: W - PAD.r, y1: yMs(v), y2: yMs(v), stroke: border, "stroke-width": 1 }));
      svg.appendChild(svgNode("text", { x: PAD.l - 6, y: yMs(v) + 4, "text-anchor": "end", class: "chart-num", fill: text2 }, Math.round(v)));
    }
    svg.appendChild(svgNode("line", { x1: PAD.l, x2: W - PAD.r, y1: yMs(targetMs), y2: yMs(targetMs), stroke: targetCol, "stroke-width": 1.5, "stroke-dasharray": "6 4" }));
    svg.appendChild(svgNode("text", { x: W - PAD.r + 4, y: yMs(targetMs) + 4, class: "chart-num", fill: text2 }, Math.round(targetMs)));

    const offset = Math.max(0, MAX_POINTS - points.length);
    if (points.length >= 2) {
      const dRps = points.map((p, i) => (i === 0 ? "M" : "L") + x(offset + i).toFixed(1) + " " + yRps((p.load && p.load.rps) || 0).toFixed(1)).join(" ");
      const dP95 = points.map((p, i) => (i === 0 ? "M" : "L") + x(offset + i).toFixed(1) + " " + yMs((p.load && p.load.p95Ms) || 0).toFixed(1)).join(" ");
      svg.appendChild(svgNode("path", { d: dRps, fill: "none", stroke: good, "stroke-width": 1.8 }));
      svg.appendChild(svgNode("path", { d: dP95, fill: "none", stroke: accent, "stroke-width": 2.2 }));
    }
    svg.appendChild(svgNode("text", { x: PAD.l, y: H - 6, class: "chart-label", fill: text2 }, "Blue: p95 (ms) | Green: RPS | Dashed: target p95"));
    box.appendChild(svg);
  }

  function renderCalculations(calc) {
    const grid = $("calc-grid");
    const trigBox = $("calc-triggers");
    if (!grid || !trigBox || !calc) return;
    grid.textContent = "";
    const keys = ["latencyPercentiles", "throughputRps", "errorRate", "resourceHeadroom", "uslPrediction", "verdictComputation"];
    for (const k of keys) {
      const entry = calc[k];
      if (!entry) continue;
      const st = entry.status || "idle";
      const card = el("div", "calc-card " + st);
      const head = el("div", "calc-head");
      head.appendChild(el("span", "calc-title", entry.label || k));
      head.appendChild(el("span", "calc-badge " + st, st.toUpperCase()));
      card.appendChild(head);
      card.appendChild(el("div", "calc-val mono", entry.value || ""));
      card.appendChild(el("div", "calc-formula mono", entry.formula || ""));
      grid.appendChild(card);
    }

    trigBox.textContent = "";
    for (const t of calc.bottleneckTriggers || []) {
      const st = t.status || "idle";
      const pill = el("span", "trigger-pill " + st, (t.triggered ? "[TRIGGERED] " : "") + t.name + ": " + t.detail);
      trigBox.appendChild(pill);
    }
  }

  function applySample(snap) {
    if (!snap || typeof snap !== "object") return;
    points.push(snap);
    if (points.length > MAX_POINTS) points.shift();
    updateKpis(snap);
    drawCpuChart();
    drawLoadChart();
    renderCalculations(snap.calculations);
  }

  function handleEvent(e) {
    if (e.history && Array.isArray(e.history)) {
      points = e.history.slice(-MAX_POINTS);
      if (points.length) {
        const last = points[points.length - 1];
        updateKpis(last);
        drawCpuChart();
        drawLoadChart();
        renderCalculations(last.calculations);
      }
      return;
    }
    applySample(e);
  }

  function start() {
    if (!DB.hasToken()) return;
    DB.streamPath("/telemetry", handleEvent);
    window.addEventListener("resize", () => {
      drawCpuChart();
      drawLoadChart();
    });
  }

  document.addEventListener("DOMContentLoaded", start);
  return { redraw: () => { drawCpuChart(); drawLoadChart(); } };
})();
