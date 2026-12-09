// DevBuddy page: the connection. Reads the chat's token from the link once, keeps it for this tab only
// (sessionStorage, never a cookie), streams /events with the token in a header (EventSource cannot send
// one), reconnects from the last event seen, and hands each event to the panels.
"use strict";

const DB = (() => {
  const TOKEN_KEY = "devbuddy-token";
  const HEADER = "X-DevBuddy-Token";
  const RETRY_MS = 1000;
  const listeners = new Map();
  let token = null;
  let lastSeq = 0;
  let ended = false;
  let connState = "connecting";

  function readToken() {
    const fromLink = window.location.hash.length > 1 ? window.location.hash.substring(1) : null;
    if (fromLink) {
      sessionStorage.setItem(TOKEN_KEY, fromLink);
      history.replaceState(null, "", window.location.pathname); // the token leaves the address bar
    }
    return sessionStorage.getItem(TOKEN_KEY);
  }

  function on(type, fn) {
    if (!listeners.has(type)) listeners.set(type, []);
    listeners.get(type).push(fn);
  }

  function dispatch(e) {
    for (const fn of listeners.get(e.type) || []) {
      try { fn(e); } catch (err) { console.error(err); }
    }
    for (const fn of listeners.get("*") || []) {
      try { fn(e); } catch (err) { console.error(err); }
    }
  }

  function setConn(state) {
    connState = state;
    dispatch({ type: "connection", state: state });
  }

  function parseBlock(block) {
    let data = "";
    for (const line of block.split("\n")) {
      if (line.startsWith("data: ")) data += line.substring(6);
    }
    if (!data) return null;
    try { return JSON.parse(data); } catch (err) { return null; }
  }

  async function stream() {
    while (!ended) {
      try {
        const res = await fetch("/events?after=" + lastSeq, { headers: { [HEADER]: token }, cache: "no-store" });
        if (res.status === 403) { setConn("forbidden"); return; }
        if (!res.ok || !res.body) throw new Error("status " + res.status);
        setConn("live");
        const reader = res.body.getReader();
        const decoder = new TextDecoder();
        let buffer = "";
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          let cut;
          while ((cut = buffer.indexOf("\n\n")) >= 0) {
            const e = parseBlock(buffer.substring(0, cut));
            buffer = buffer.substring(cut + 2);
            if (!e || typeof e.seq !== "number" || e.seq <= lastSeq) continue;
            lastSeq = e.seq;
            if (e.type === "ended") ended = true;
            dispatch(e);
          }
        }
      } catch (err) {
        // the server went away for a moment, or the chat ended
      }
      if (ended) { setConn("ended"); return; }
      setConn("reconnecting");
      await new Promise(r => setTimeout(r, RETRY_MS));
    }
  }

  async function post(path, body) {
    const res = await fetch(path, {
      method: "POST",
      headers: { [HEADER]: token, "Content-Type": "application/json" },
      body: JSON.stringify(body || {}),
      cache: "no-store",
    });
    let json = null;
    try { json = await res.json(); } catch (err) { json = null; }
    return { status: res.status, json: json };
  }

  async function get(path) {
    const res = await fetch(path, { headers: { [HEADER]: token }, cache: "no-store" });
    if (!res.ok) throw new Error("status " + res.status);
    return res.json();
  }

  async function getText(path) {
    const res = await fetch(path, { headers: { [HEADER]: token }, cache: "no-store" });
    if (!res.ok) throw new Error("status " + res.status);
    return res.text();
  }

  async function streamPath(path, onEvent) {
    while (!ended) {
      if (!token) return;
      try {
        const res = await fetch(path, { headers: { [HEADER]: token }, cache: "no-store" });
        if (res.status === 403 || res.status === 404) return;
        if (!res.ok || !res.body) throw new Error("status " + res.status);
        const reader = res.body.getReader();
        const decoder = new TextDecoder();
        let buffer = "";
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          let cut;
          while ((cut = buffer.indexOf("\n\n")) >= 0) {
            const e = parseBlock(buffer.substring(0, cut));
            buffer = buffer.substring(cut + 2);
            if (e) onEvent(e);
          }
        }
      } catch (err) {
        // reconnect shortly
      }
      if (ended) return;
      await new Promise(r => setTimeout(r, RETRY_MS));
    }
  }

  function el(tag, cls, text) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text !== undefined && text !== null) n.textContent = String(text);
    return n;
  }

  function start() {
    token = readToken();
    if (!token) {
      setConn("forbidden");
      return;
    }
    stream();
  }

  document.addEventListener("DOMContentLoaded", start);

  return {
    on: on,
    post: post,
    get: get,
    getText: getText,
    streamPath: streamPath,
    el: el,
    isEnded: () => ended,
    connection: () => connState,
    hasToken: () => Boolean(token),
  };
})();
