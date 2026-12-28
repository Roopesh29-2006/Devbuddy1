// DevBuddy Any-Repo & Any-Language Workbench Bar:
// Real-time Git URL cloner or local path scanner, language/framework/endpoint detector,
// 1-click Start App / Attach URL / Stop App / Run Quick Check.
"use strict";

const DBRepo = (() => {
  const $ = id => document.getElementById(id);
  let busy = false;
  let currentAnalysis = null;
  let currentApp = null;
  let sweepRows = new Map();
  let loggedIn = false;
  let asking = false; // "What could break my app?" runs: Stop ends it too

  function setStatus(text, tone) {
    const s = $("repo-status");
    if (!s) return;
    s.textContent = text;
    s.classList.remove("good", "bad");
    if (tone === "good" || tone === "bad") s.classList.add(tone);
  }

  function setControls() {
    const ended = DB.isEnded();
    const dis = ended || busy;
    for (const id of ["repo-source", "repo-clone-btn", "repo-levels", "repo-start-btn", "repo-attach-btn", "repo-check-btn", "repo-check-all-btn", "repo-questions-btn"]) {
      const n = $(id);
      if (n) n.disabled = dis;
    }
    const stopBtn = $("repo-stop-btn");
    if (stopBtn) stopBtn.disabled = ended || (busy && !loggedIn && !asking) || !currentApp || (!currentApp.managed && !loggedIn);
    setLogin();
  }

  function applyAnalysis(analysis) {
    if (!analysis) return;
    currentAnalysis = analysis;
    document.dispatchEvent(new CustomEvent("devbuddy-repo", { detail: analysis })); // "Test a fix" in chat.js
    const lang = $("repo-lang");
    const fw = $("repo-framework");
    if (lang) {
      lang.textContent = analysis.primaryLanguage || "Unknown";
      lang.className = "stack-pill good";
    }
    if (fw) {
      fw.textContent = analysis.primaryFramework || analysis.runtime || "Generic HTTP";
      fw.className = "stack-pill";
    }
    if (analysis.suggestedBaseUrl && $("repo-base-url")) {
      $("repo-base-url").value = analysis.suggestedBaseUrl;
    }
    if (analysis.startCommandDisplay && $("repo-cmd")) {
      $("repo-cmd").value = analysis.startCommandDisplay;
    }
    if ($("repo-test-cmd")) $("repo-test-cmd").value = analysis.testCommand || "";
    if ($("repo-count-rows")) $("repo-count-rows").checked = false;
    if ($("repo-questions-btn")) $("repo-questions-btn").hidden = !["flask", "django"].includes(analysis.primaryFramework);
    fillPages(analysis);
  }

  /** The page list alone: what the person typed in the other fields stays. */
  function fillPages(analysis) {
    currentAnalysis = analysis;
    const sel = $("repo-endpoint");
    const eps = analysis.endpoints || [];
    if (sel) {
      sel.textContent = "";
      if (eps.length === 0) {
        const opt = document.createElement("option");
        const hp = analysis.healthPath || "/";
        opt.value = "GET " + hp;
        opt.textContent = "GET " + hp;
        sel.appendChild(opt);
      } else {
        for (const ep of eps) {
          const opt = document.createElement("option");
          const label = (ep.method || "GET") + " " + (ep.path || "/");
          opt.value = label;
          opt.textContent = label + (ep.framework ? " (" + ep.framework + ")" : "");
          sel.appendChild(opt);
        }
      }
    }
    syncHeaderAndPrompt();
  }

  /** One path is one page, however many methods it takes (as RepoAnalysis.pages counts). */
  function pagesText(eps) {
    const n = new Set(eps.map(ep => ep.path)).size;
    return n === 0 ? "pages not known yet" : n + (n === 1 ? " page" : " pages");
  }

  function syncHeaderAndPrompt() {
    if (!currentAnalysis) return;
    const baseUrl = ($("repo-base-url") && $("repo-base-url").value.trim()) || currentAnalysis.suggestedBaseUrl || "";
    const eps = currentAnalysis.endpoints || [];
    const barUrl = $("bar-url");
    if (barUrl && baseUrl) barUrl.textContent = baseUrl;
    const barMap = $("bar-map");
    if (barMap) {
      barMap.textContent = (currentAnalysis.repoName || "repo") + " ("
        + (currentAnalysis.primaryLanguage || "unknown") + "/" + (currentAnalysis.primaryFramework || "generic")
        + ", " + pagesText(eps) + ")";
    }
    const selected = ($("repo-endpoint") && $("repo-endpoint").value) || "GET /";
    const ask = $("ask-text");
    if (ask) ask.placeholder = "Ask about " + selected + ", e.g. Test with 100 users";
  }

  /** Pages that change data are tested only when named here and the test database is confirmed. */
  function writeConsent() {
    const names = ($("repo-allow-write") && $("repo-allow-write").value) || "";
    return {
      allowWrite: names.split(",").map(s => s.trim()).filter(s => s.length > 0),
      testDatabase: !!($("repo-test-db") && $("repo-test-db").checked),
    };
  }

  function getContext() {
    const baseUrl = ($("repo-base-url") && $("repo-base-url").value.trim()) || "";
    const epVal = ($("repo-endpoint") && $("repo-endpoint").value) || "GET /";
    const parts = epVal.split(" ");
    const method = parts.length > 1 ? parts[0] : "GET";
    const path = parts.length > 1 ? parts.slice(1).join(" ") : epVal;
    const targetP95Ms = parseInt($("repo-target") && $("repo-target").value, 10) || 1000;
    return {
      baseUrl: baseUrl,
      method: method,
      path: path,
      levels: parseLevelsInput(),
      targetP95Ms: targetP95Ms,
      ...writeConsent(),
    };
  }

  function applyApp(app) {
    currentApp = app || null;
    const pill = $("repo-app-state");
    if (!pill) return;
    if (!app) {
      pill.textContent = "App: idle";
      pill.className = "stack-pill mono";
    } else if (app.ready) {
      pill.textContent = (app.managed ? "App: running " : "App: attached ") + (app.baseUrl || "");
      pill.className = "stack-pill mono good";
      if (app.baseUrl && $("repo-base-url")) $("repo-base-url").value = app.baseUrl;
    } else {
      pill.textContent = "App: " + (app.message || "not ready");
      pill.className = "stack-pill mono warn";
    }
    setControls();
  }

  async function cloneOrScan() {
    const source = $("repo-source").value.trim();
    if (!source || busy || DB.isEnded()) return;
    busy = true;
    setControls();
    setStatus("Cloning / scanning " + source + "...", "");
    try {
      const r = await DB.post("/repo/clone", { source: source });
      if (r.status >= 200 && r.status < 300 && r.json && r.json.ok) {
        applyAnalysis(r.json.analysis);
        const h = r.json.handle || {};
        const a = r.json.analysis || {};
        setStatus((h.cloned ? "Cloned " : "Opened ") + (a.repoName || h.name || "repo")
          + " (" + (a.primaryLanguage || "unknown") + " / " + (a.primaryFramework || "generic")
          + ")" + (a.summary ? ". " + a.summary : ""), "good");
      } else {
        setStatus((r.json && r.json.why) || "Failed to clone or scan repository.", "bad");
      }
    } catch (err) {
      setStatus("Request failed while cloning repository.", "bad");
    } finally {
      busy = false;
      setControls();
    }
  }

  async function startOrAttach(attachOnly) {
    if (busy || DB.isEnded()) return;
    busy = true;
    setControls();
    const baseUrl = $("repo-base-url").value.trim();
    const command = $("repo-cmd").value.trim();
    const healthPath = (currentAnalysis && currentAnalysis.healthPath) || "/";
    setStatus(attachOnly ? "Attaching to " + baseUrl + "..." : "Starting app...", "");
    try {
      const r = await DB.post("/repo/start", {
        attachOnly: attachOnly,
        baseUrl: baseUrl,
        command: command,
        healthPath: healthPath,
        testCommand: ($("repo-test-cmd") && $("repo-test-cmd").value.trim()) || "",
        countRows: !!($("repo-count-rows") && $("repo-count-rows").checked),
      });
      if (r.status >= 200 && r.status < 300 && r.json && r.json.app) {
        applyApp(r.json.app);
        setStatus((r.json.why || "").split("\n")[0] || r.json.app.message || (attachOnly ? "Attached." : "App started."), r.json.app.ready ? "good" : "bad");
      } else {
        setStatus((r.json && r.json.why) || "Could not start/attach app.", "bad");
      }
    } catch (err) {
      setStatus("Start/attach request failed.", "bad");
    } finally {
      busy = false;
      setControls();
    }
  }

  /** The login button works only with the box ticked. */
  function setLogin() {
    const send = $("login-send");
    if (send) send.disabled = DB.isEnded() || busy || !$("login-test-account").checked;
  }

  function closeLogin() {
    const form = $("login-form");
    if (!form) return;
    form.hidden = true;
    form.reset();
    setLogin();
  }

  function sayLogin(text) {
    const said = $("login-said");
    if (!said) return;
    said.textContent = text || "";
    said.hidden = !text;
  }

  async function logIn() {
    const box = $("login-password");
    const body = { user: $("login-user").value, password: box.value, testAccount: $("login-test-account").checked };
    box.value = "";
    if (busy || DB.isEnded() || !body.testAccount) return;
    busy = true;
    setControls();
    sayLogin("Logging in...");
    try {
      const sent = DB.post("/repo/login", body);
      body.password = "";
      const r = await sent;
      if (r.status === 202) return; // login_done says how it went
      sayLogin((r.json && r.json.why) || "Could not log in.");
    } catch (err) {
      sayLogin("The login request failed.");
    }
    busy = false;
    setControls();
  }

  async function stopApp() {
    if ((busy && !loggedIn && !asking) || DB.isEnded()) return;
    busy = true;
    setControls();
    try {
      const r = await DB.post("/repo/stop", {});
      if (r.json && r.json.why) {
        setStatus(r.json.why, "bad");
        return;
      }
      if (r.json && r.json.forgot) {
        setStatus("DevBuddy forgot the test account. Your app still runs.", "");
        return;
      }
      applyApp(null);
      setStatus((r.json && r.json.stopped) ? "App stopped." : "No managed app was running.", "");
    } finally {
      busy = false;
      setControls();
    }
  }

  function parseLevelsInput() {
    const raw = ($("repo-levels") && $("repo-levels").value) ? $("repo-levels").value : "";
    const out = [];
    for (const part of raw.split(/[\s,]+/)) {
      if (!part) continue;
      const n = parseInt(part, 10);
      if (Number.isInteger(n) && n > 0 && n <= 500 && !out.includes(n)) out.push(n);
    }
    return out.length ? out : [10, 25, 50, 100];
  }

  async function runQuickCheck() {
    if (busy || DB.isEnded()) return;
    const baseUrl = $("repo-base-url").value.trim();
    const epVal = $("repo-endpoint").value || "GET /";
    const parts = epVal.split(" ");
    const method = parts.length > 1 ? parts[0] : "GET";
    const path = parts.length > 1 ? parts.slice(1).join(" ") : epVal;
    const targetP95Ms = parseInt($("repo-target").value, 10) || 1000;
    const levels = parseLevelsInput();
    if (!baseUrl) {
      setStatus("Enter a Base URL (e.g. http://127.0.0.1:8080) or Start App first.", "bad");
      return;
    }
    busy = true;
    setControls();
    setStatus("Running live Quick Check on " + method + " " + path + " (users: " + levels.join(", ") + ")...", "");
    try {
      const r = await DB.post("/repo/check", {
        baseUrl: baseUrl,
        method: method,
        path: path,
        targetP95Ms: targetP95Ms,
        levels: levels,
        ...writeConsent(),
      });
      if (r.status === 202 || (r.status === 200 && r.json && r.json.accepted)) {
        setStatus("Quick Check running on " + method + " " + path + " (watch live telemetry)...", "good");
      } else {
        setStatus((r.json && r.json.why) || "Could not start Quick Check.", "bad");
        busy = false;
        setControls();
      }
    } catch (err) {
      setStatus("Quick Check request failed.", "bad");
      busy = false;
      setControls();
    }
  }

  function badgeClass(status) {
    if (status === "PASS") return "pass";
    if (status === "DEGRADED") return "degraded";
    if (status === "SCHEMA" || status === "AUTH" || status === "NOT_FOUND" || status === "SKIPPED" || status === "NO_ADDRESS") return "auth";
    return "err";
  }

  function renderSweepTable(rows) {
    const panel = $("sweep-panel");
    const body = $("sweep-body");
    if (!panel || !body) return;
    panel.hidden = false;
    body.textContent = "";
    const wrap = document.createElement("div");
    wrap.className = "sweep-table-wrap";
    const table = document.createElement("table");
    table.className = "sweep-table";
    const thead = document.createElement("thead");
    const hr = document.createElement("tr");
    for (const h of ["Endpoint", "Status", "HTTP", "p95 / Probe", "RPS", "Errors"]) {
      const th = document.createElement("th");
      th.textContent = h;
      hr.appendChild(th);
    }
    thead.appendChild(hr);
    table.appendChild(thead);

    const tbody = document.createElement("tbody");
    const many = {};
    for (const r of rows) if (r.group) many[r.group] = (many[r.group] || 0) + 1;
    let group = "";
    for (const r of rows) {
      if (r.group && r.group !== group) {
        group = r.group;
        const line = document.createElement("tr");
        const th = document.createElement("th");
        th.colSpan = 6;
        th.className = "sweep-group";
        th.textContent = group + " (" + many[group] + ")";
        line.appendChild(th);
        tbody.appendChild(line);
      }
      const tr = document.createElement("tr");
      const tdEp = document.createElement("td");
      tdEp.className = "mono";
      tdEp.textContent = r.endpoint || "";
      tr.appendChild(tdEp);

      const tdSt = document.createElement("td");
      const badge = document.createElement("span");
      badge.className = "sweep-badge " + badgeClass(r.status);
      badge.textContent = r.status || "ERROR";
      if (r.note) badge.title = r.note;
      tdSt.appendChild(badge);
      if (r.mayChange) tdSt.appendChild(document.createTextNode(" " + r.note));
      else if (r.status === "SKIPPED") tdSt.appendChild(document.createTextNode(" would change data"));
      tr.appendChild(tdSt);

      const tdHttp = document.createElement("td");
      tdHttp.className = "mono";
      tdHttp.textContent = r.httpCode ? String(r.httpCode) : "-";
      tr.appendChild(tdHttp);

      const tdMs = document.createElement("td");
      tdMs.className = "mono";
      const msVal = typeof r.p95Ms === "number" ? r.p95Ms : r.probeMs;
      tdMs.textContent = (typeof msVal === "number" && r.status !== "SKIPPED" && !r.login ? msVal.toFixed(1) + " ms" : "-") + (r.loadTested ? " (load)" : "");
      tr.appendChild(tdMs);

      const tdRps = document.createElement("td");
      tdRps.className = "mono";
      tdRps.textContent = r.loadTested && typeof r.rps === "number" ? r.rps.toFixed(1) + " req/s" : "-";
      tr.appendChild(tdRps);

      const tdErr = document.createElement("td");
      tdErr.className = "mono";
      tdErr.textContent = typeof r.errorRatePct === "number" && r.status !== "SKIPPED" && !r.login ? r.errorRatePct.toFixed(1) + "%" : "-";
      tr.appendChild(tdErr);

      tbody.appendChild(tr);
    }
    table.appendChild(tbody);
    wrap.appendChild(table);
    body.appendChild(wrap);
  }

  async function runCheckAll() {
    if (busy || DB.isEnded()) return;
    const baseUrl = $("repo-base-url").value.trim();
    const targetP95Ms = parseInt($("repo-target").value, 10) || 1000;
    const levels = parseLevelsInput();
    if (!baseUrl) {
      setStatus("Enter a Base URL (e.g. http://127.0.0.1:8000) or Start App first.", "bad");
      return;
    }
    busy = true;
    setControls();
    setStatus("Starting All Endpoints Sweep on " + baseUrl + "...", "");
    try {
      const r = await DB.post("/repo/check-all", {
        baseUrl: baseUrl,
        targetP95Ms: targetP95Ms,
        levels: levels,
        ...writeConsent(),
      });
      if (r.status === 202 || (r.status === 200 && r.json && r.json.accepted)) {
        setStatus("Checking " + (r.json.total || 0) + " page and method pairs (GET and POST of one page are two)...", "good");
      } else {
        setStatus((r.json && r.json.why) || "Could not start endpoint sweep.", "bad");
        busy = false;
        setControls();
      }
    } catch (err) {
      setStatus("Endpoint sweep request failed.", "bad");
      busy = false;
      setControls();
    }
  }

  /** The questions themselves are shown by questions.js. */
  async function askQuestions() {
    if (busy || DB.isEnded()) return;
    busy = true;
    asking = true;
    setControls();
    setStatus("DevBuddy asks you first: answer in the chat.", "");
    let why = "The questions could not be started.";
    try {
      const r = await DB.post("/repo/questions", {});
      if (r.status === 202) return;
      why = (r.json && r.json.why) || why;
    } catch (err) {
      // the text above is shown
    }
    setStatus(why, "bad");
    busy = false;
    asking = false;
    setControls();
  }

  DB.on("questions_done", e => {
    busy = false;
    asking = false;
    const n = (e.questions || []).length;
    setStatus(n ? n + (n === 1 ? " question" : " questions") + " about your app." : e.trouble || "No questions.", n ? "good" : "");
    setControls();
  });

  DB.on("repo_progress", e => {
    if (e.text) setStatus(e.text, "");
  });

  DB.on("repo_analysis", e => {
    if (e.analysis) applyAnalysis(e.analysis);
  });

  DB.on("repo_pages", e => {
    if (e.analysis) fillPages(e.analysis);
    const cmd = (e.analysis && e.analysis.startCommandDisplay) || "";
    if (/^[A-Za-z_]\w*=/.test(cmd) && $("repo-cmd")) $("repo-cmd").value = cmd; // DevBuddy had to add a setting
  });

  DB.on("repo_app", e => {
    applyApp(e.app || null);
    if (!e.app) closeLogin();
  });

  DB.on("quick_check_done", e => {
    busy = false;
    setControls();
    if (e.error) {
      setStatus("lost" in e ? e.error : "Quick Check failed: " + e.error, "bad");
    } else {
      const verdict = e.verdict || "complete";
      if (e.sustain) {
        setStatus(verdict, verdict.startsWith("CAN SUSTAIN") ? "good" : verdict.startsWith("CAN'T") ? "bad" : "");
        return;
      }
      const tone = verdict === "HEALTHY" ? "good" : verdict.startsWith("FAST ENOUGH") ? "" : "bad";
      setStatus("Quick Check done: " + verdict + " (peak " + Math.round(e.peakRps || 0) + " req/s)", tone);
    }
  });

  DB.on("sweep_start", e => {
    sweepRows = new Map();
    const panel = $("sweep-panel");
    if (panel) panel.hidden = false;
    const note = $("sweep-note");
    closeLogin();
    sayLogin("");
    if (note) note.textContent = "Probing 0 / " + (e.total || 0) + " endpoints...";
    renderSweepTable([]);
  });

  DB.on("sweep_progress", e => {
    if (e.row && e.row.endpoint) sweepRows.set(e.row.endpoint, e.row);
    const note = $("sweep-note");
    if (note) {
      const verb = e.phase === "login" ? "Looking again with the test account" : e.phase === "loading" ? "Load-testing top GETs" : "Probing";
      note.textContent = verb + ": " + (e.done || 0) + " / " + (e.total || 0);
    }
    renderSweepTable(Array.from(sweepRows.values()));
  });

  DB.on("sweep_done", e => {
    busy = false;
    setControls();
    const rows = Array.isArray(e.rows) ? e.rows : Array.from(sweepRows.values());
    renderSweepTable(rows);
    const note = $("sweep-note");
    const schemaPart = (e.schemaRequired || 0) > 0 ? ", " + e.schemaRequired + " SCHEMA" : "";
    const summary = "Done: " + (e.passed || 0) + " PASS, " + (e.degraded || 0) + " DEGRADED"
      + schemaPart + ", " + (e.authRequired || 0) + " AUTH, " + (e.skipped || 0) + " SKIPPED (would change data), "
      + ((e.mayChange || 0) > 0 ? e.mayChange + " skipped (opening it may change something), " : "")
      + ((e.noAddress || 0) > 0 ? e.noAddress + " not tested (no real address found), " : "") + (e.errors || 0) + " ERROR";
    if (note) note.textContent = summary;
    setStatus("All Endpoints Sweep -> " + summary + (e.loginNote ? ". " + e.loginNote : ""), (e.errors || 0) > 0 || (e.degraded || 0) > 0 ? "bad" : "good");
    if (e.canLogIn && $("login-form")) {
      $("login-ask").textContent = e.loginNote;
      $("login-form").hidden = false;
      setLogin();
    } else {
      sayLogin(loggedIn ? "" : e.loginNote);
    }
  });

  DB.on("login_state", e => {
    if (loggedIn && !e.loggedIn) {
      closeLogin();
      sayLogin("DevBuddy forgot the test account.");
    } else if (!loggedIn && e.loggedIn) {
      sayLogin("Logged in with the test account.");
    }
    loggedIn = !!e.loggedIn; // after a wrong password the box stays, for another try by the person
    setControls();
  });

  DB.on("login_done", e => {
    busy = false;
    sayLogin(e.text);
    if (e.ok) {
      closeLogin();
      renderSweepTable(e.rows || []);
      const note = $("sweep-note");
      if (note) note.textContent = e.opened + (e.opened === 1 ? " page works" : " pages work") + " with this account, " + e.more + " more than before";
    }
    setStatus(e.text, e.ok ? "good" : "bad");
    setControls();
  });

  DB.on("config", e => {
    if (e.baseUrl && $("repo-base-url") && !$("repo-base-url").value) {
      $("repo-base-url").value = e.baseUrl;
    }
    if (typeof e.targetP95Ms === "number" && $("repo-target")) {
      $("repo-target").value = String(e.targetP95Ms);
    }
    if (e.standalone && $("bar-mode")) {
      $("bar-mode").textContent = "Standalone Expo UI";
    } else if ($("bar-mode")) {
      $("bar-mode").textContent = "AI Chat + Live Telemetry";
    }
  });

  async function loadInitialState() {
    if (!DB.hasToken()) return;
    try {
      const st = await DB.get("/repo/state");
      if (st.analysis) applyAnalysis(st.analysis);
      if (st.runningApp) applyApp(st.runningApp);
    } catch (err) {
      // endpoint not active in minimal test harness
    }
  }

  document.addEventListener("DOMContentLoaded", () => {
    const form = $("repo-clone-form");
    if (form) form.addEventListener("submit", ev => { ev.preventDefault(); cloneOrScan(); });
    const startBtn = $("repo-start-btn");
    if (startBtn) startBtn.addEventListener("click", () => startOrAttach(false));
    const attachBtn = $("repo-attach-btn");
    if (attachBtn) attachBtn.addEventListener("click", () => startOrAttach(true));
    const stopBtn = $("repo-stop-btn");
    if (stopBtn) stopBtn.addEventListener("click", () => stopApp());
    const checkBtn = $("repo-check-btn");
    if (checkBtn) checkBtn.addEventListener("click", () => runQuickCheck());
    const checkAllBtn = $("repo-check-all-btn");
    if (checkAllBtn) checkAllBtn.addEventListener("click", () => runCheckAll());
    const questionsBtn = $("repo-questions-btn");
    if (questionsBtn) questionsBtn.addEventListener("click", () => askQuestions());
    const loginForm = $("login-form");
    if (loginForm) {
      loginForm.addEventListener("submit", ev => { ev.preventDefault(); logIn(); });
      $("login-test-account").addEventListener("change", () => setLogin());
      $("login-skip").addEventListener("click", () => closeLogin());
    }
    const epSel = $("repo-endpoint");
    if (epSel) epSel.addEventListener("change", () => syncHeaderAndPrompt());
    const urlIn = $("repo-base-url");
    if (urlIn) urlIn.addEventListener("change", () => syncHeaderAndPrompt());
    loadInitialState();
  });

  /** The opened repo's proof request, or null when "Test a fix" is about the chat's own app. */
  function getProof() {
    if (!currentAnalysis || currentAnalysis.primaryLanguage === "java") return null;
    const c = getContext();
    return {
      baseUrl: c.baseUrl, method: c.method, path: c.path, levels: c.levels, targetP95Ms: c.targetP95Ms,
      command: ($("repo-cmd") && $("repo-cmd").value.trim()) || "",
      testCommand: ($("repo-test-cmd") && $("repo-test-cmd").value.trim()) || "",
    };
  }

  return { getAnalysis: () => currentAnalysis, getContext: getContext, getProof: getProof };
})();
