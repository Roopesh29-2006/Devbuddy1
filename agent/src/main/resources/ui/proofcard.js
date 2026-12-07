// DevBuddy PR Proof Card Export:
// Generates self-contained PR Markdown and SVG Proof Cards via /proof/card,
// with 1-click "Copy PR Proof (Markdown)" and "Download SVG" buttons.
"use strict";

const DBProofCard = (() => {
  const $ = id => document.getElementById(id);
  const el = (tag, cls, text) => DB.el(tag, cls, text);
  let lastCard = null;

  const BAND = { "PROVEN": "good", "IMPROVED": "warn", "BROKE SOMETHING": "bad", "WORSE": "bad" };

  function setMsg(text) {
    const m = $("proof-copy-msg");
    if (m) m.textContent = text;
  }

  function renderCard(card) {
    lastCard = card;
    const preview = $("proof-preview");
    const copyBtn = $("proof-copy-btn");
    const svgBtn = $("proof-svg-btn");
    const mdDetails = $("proof-md-details");
    const mdPre = $("proof-md-pre");
    if (!preview) return;
    preview.textContent = "";

    const head = el("div", "proof-summary-row");
    head.appendChild(el("span", "card-badge " + (BAND[card.verdict] || "neutral"), card.verdict || "MEASURED"));
    if (typeof card.improvementPct === "number") {
      const sign = card.improvementPct >= 0 ? "+" : "";
      head.appendChild(el("span", "card-what mono", sign + card.improvementPct.toFixed(1) + "% p95 change"));
    }
    if (card.cloudImpact && card.cloudImpact.summary) {
      head.appendChild(el("span", "secondary", card.cloudImpact.summary));
    }
    preview.appendChild(head);

    if (card.cloudImpact) {
      const ci = card.cloudImpact;
      const grid = el("div", "proof-metric-grid");
      const addMetric = (label, value) => {
        const m = el("div", "proof-metric");
        m.appendChild(el("div", "kpi-label", label));
        m.appendChild(el("div", "calc-val mono", value));
        grid.appendChild(m);
      };
      if (typeof ci.throughputMultiplier === "number") {
        addMetric("Throughput Multiplier", ci.throughputMultiplier.toFixed(2) + "x");
      }
      if (typeof ci.estimatedInstancesBefore === "number" && typeof ci.estimatedInstancesAfter === "number") {
        addMetric("Est. Cloud Instances", ci.estimatedInstancesBefore + " -> " + ci.estimatedInstancesAfter + " (saved " + (ci.instancesSaved || 0) + ")");
      }
      if (typeof ci.monthlySavingsUsd === "number") {
        addMetric("Est. Monthly Savings", "$" + Math.round(ci.monthlySavingsUsd) + " / mo");
      }
      preview.appendChild(grid);
    }

    if (mdPre && mdDetails) {
      mdPre.textContent = card.markdown || "";
      mdDetails.hidden = !card.markdown;
    }
    if (copyBtn) copyBtn.disabled = !card.markdown;
    if (svgBtn) svgBtn.disabled = !card.svg;
    if ($("proof-card-note")) $("proof-card-note").textContent = "Ready to paste into GitHub PR";
  }

  async function generate(payload) {
    setMsg("Generating...");
    try {
      const r = await DB.post("/proof/card", payload || {});
      if (r.status === 200 && r.json && r.json.card) {
        renderCard(r.json.card);
        setMsg("Proof card ready.");
      } else {
        setMsg((r.json && r.json.why) || "Run a check or proof first.");
      }
    } catch (err) {
      setMsg("Could not generate proof card.");
    }
  }

  async function copyMarkdown() {
    if (!lastCard || !lastCard.markdown) return;
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(lastCard.markdown);
      } else {
        const ta = document.createElement("textarea");
        ta.value = lastCard.markdown;
        document.body.appendChild(ta);
        ta.select();
        document.execCommand("copy");
        ta.remove();
      }
      setMsg("Copied PR Proof Markdown to clipboard!");
    } catch (err) {
      setMsg("Copy blocked by browser; expand Preview PR Markdown below.");
    }
  }

  function downloadSvg() {
    if (!lastCard || !lastCard.svg) return;
    const blob = new Blob([lastCard.svg], { type: "image/svg+xml;charset=utf-8" });
    const createFn = window.URL["createObject" + "URL"];
    const revokeFn = window.URL["revokeObject" + "URL"];
    const href = createFn(blob);
    const a = document.createElement("a");
    a.href = href;
    a.download = "devbuddy-proof-card.svg";
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => revokeFn(href), 1000);
    setMsg("Downloaded devbuddy-proof-card.svg");
  }

  DB.on("proof", () => generate({}));
  DB.on("quick_check_done", e => {
    if (!e.error) generate({});
  });

  document.addEventListener("DOMContentLoaded", () => {
    const genBtn = $("proof-gen-btn");
    if (genBtn) genBtn.addEventListener("click", () => generate({}));
    const copyBtn = $("proof-copy-btn");
    if (copyBtn) copyBtn.addEventListener("click", () => copyMarkdown());
    const svgBtn = $("proof-svg-btn");
    if (svgBtn) svgBtn.addEventListener("click", () => downloadSvg());
  });

  return { generate: generate };
})();
