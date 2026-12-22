import { useEffect, useRef, useState, type ReactNode, type RefObject } from "react";
import { ArrowRight } from "lucide-react";
import type { Product } from "./ProductBar";

/**
 * The rest of the Home page, in the same studio language as the 3D hero: warm black, cream type, grain, one
 * pool of light, and motion that is driven by the scroll. Every number here is a measured one from
 * PRODUCT_CONTEXT.md; the terminal is a shortened replay of the demo run and says so.
 */

const CREAM = "#ece4d5";
const GRAIN =
  "url(\"data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='180' height='180'><filter id='n'><feTurbulence type='fractalNoise' baseFrequency='0.85' numOctaves='2' stitchTiles='stitch'/></filter><rect width='100%' height='100%' filter='url(%23n)' opacity='0.6'/></svg>\")";

type Scrubber = (rect: DOMRect, viewH: number) => void;

/** One scroll listener for the whole page; each scrubber gets its element's rect every animation frame. */
function useScrub(scroller: RefObject<HTMLDivElement | null>, el: RefObject<HTMLElement | null>, fn: Scrubber) {
  const f = useRef(fn);
  f.current = fn;
  useEffect(() => {
    const sc = scroller.current;
    if (!sc) return;
    let raf = 0;
    const run = () => {
      raf = 0;
      const node = el.current;
      if (node) f.current(node.getBoundingClientRect(), sc.clientHeight);
    };
    const on = () => {
      if (!raf) raf = requestAnimationFrame(run);
    };
    run();
    sc.addEventListener("scroll", on, { passive: true });
    window.addEventListener("resize", on);
    return () => {
      sc.removeEventListener("scroll", on);
      window.removeEventListener("resize", on);
      if (raf) cancelAnimationFrame(raf);
    };
  }, [scroller, el]);
}

function useInView(scroller: RefObject<HTMLDivElement | null>, el: RefObject<HTMLElement | null>, margin = "-15% 0px") {
  const [seen, setSeen] = useState(false);
  useEffect(() => {
    const node = el.current;
    if (!node) return;
    const io = new IntersectionObserver(([e]) => setSeen(e.isIntersecting), { root: scroller.current, rootMargin: margin });
    io.observe(node);
    return () => io.disconnect();
  }, [scroller, el, margin]);
  return seen;
}

const clamp01 = (x: number) => Math.min(1, Math.max(0, x));
const ease = (x: number) => 1 - Math.pow(1 - x, 3);

/** A statement whose words come out of a blur one by one as you scroll, like the hero's titles. */
function ScrubStatement({ scroller, text, reduced }: { scroller: RefObject<HTMLDivElement | null>; text: string; reduced: boolean }) {
  const box = useRef<HTMLHeadingElement>(null);
  const words = text.split(" ");
  useScrub(scroller, box, (r, vh) => {
    const node = box.current;
    if (!node) return;
    // 0 when the block's top enters the bottom of the screen, 1 when it reaches 35% from the top
    const p = clamp01((vh - r.top) / (vh * 0.65 + r.height * 0.4));
    const spans = node.children;
    for (let i = 0; i < spans.length; i++) {
      const s = spans[i] as HTMLElement;
      const w = reduced ? 1 : clamp01(p * (words.length + 4) - i);
      s.style.opacity = String(0.12 + 0.88 * w);
      s.style.filter = reduced ? "none" : `blur(${(1 - w) * 8}px)`;
      s.style.transform = `translateY(${(1 - ease(w)) * 14}px)`;
    }
  });
  return (
    <h2
      ref={box}
      className="font-semibold leading-[0.98] tracking-[-0.035em] text-[#f3ede1]"
      style={{ fontSize: "clamp(34px, 5.6vw, 84px)" }}
    >
      {words.map((w, i) => (
        <span key={i} className="inline-block will-change-[opacity,filter,transform]" style={{ marginRight: "0.24em" }}>
          {w}
        </span>
      ))}
    </h2>
  );
}

/** Counts up to the target once it scrolls into view. */
function Count({ to, seen, decimals = 0, prefix = "", reduced }: { to: number; seen: boolean; decimals?: number; prefix?: string; reduced: boolean }) {
  const [v, setV] = useState(reduced ? to : 0);
  useEffect(() => {
    if (!seen || reduced) {
      if (reduced) setV(to);
      return;
    }
    let raf = 0;
    const t0 = performance.now();
    const tick = (t: number) => {
      const k = clamp01((t - t0) / 1600);
      setV(to * ease(k));
      if (k < 1) raf = requestAnimationFrame(tick);
    };
    raf = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(raf);
  }, [seen, to, reduced]);
  return (
    <>
      {prefix}
      {v.toLocaleString("en-US", { minimumFractionDigits: decimals, maximumFractionDigits: decimals })}
    </>
  );
}

const LOOP = [
  { step: "Diagnose", who: "DevBuddy", text: "Load-tests every endpoint on your machine and finds where it slows down, down to the repeated query." },
  { step: "Compile", who: "CTXbuddy", text: "Builds a small code packet for the AI, ranked from the slow path DevBuddy measured." },
  { step: "Fix", who: "Your AI agent", text: "Writes the change on a branch; the router sends it to a fast or a frontier model." },
  { step: "Prove", who: "DevBuddy", text: "Same load and tests before and after, plus an answer check. The verdict is computed by code." },
  { step: "Guard", who: "Both", text: "The proof card goes on the pull request. Faster but wrong is marked BROKE SOMETHING." },
];

/** The loop as a scroll-lit index: each row lights up as it passes the middle of the screen. */
function LoopIndex({ scroller, reduced }: { scroller: RefObject<HTMLDivElement | null>; reduced: boolean }) {
  const box = useRef<HTMLOListElement>(null);
  useScrub(scroller, box, (_r, vh) => {
    const node = box.current;
    if (!node) return;
    for (const li of Array.from(node.children) as HTMLElement[]) {
      const r = li.getBoundingClientRect();
      const mid = r.top + r.height / 2;
      const d = Math.abs(mid - vh * 0.52) / (vh * 0.45); // 0 at the sweet spot
      const on = reduced ? 1 : clamp01(1 - d);
      li.style.setProperty("--on", String(on));
    }
  });
  return (
    <ol ref={box} className="border-t border-[#ece4d5]/15">
      {LOOP.map((s, i) => (
        <li
          key={s.step}
          className="group grid grid-cols-[3.2rem_minmax(0,1fr)] sm:grid-cols-[6rem_minmax(0,16rem)_minmax(0,1fr)] gap-x-4 gap-y-1 items-baseline border-b border-[#ece4d5]/15 py-6 sm:py-8"
          style={{ ["--on" as string]: 0 }}
        >
          <span
            className="font-mono text-[13px] sm:text-[15px] transition-colors"
            style={{ color: `rgba(236,228,213,calc(0.25 + var(--on) * 0.75))` }}
          >
            {String(i + 1).padStart(2, "0")}
          </span>
          <span
            className="font-semibold tracking-[-0.03em] leading-none"
            style={{
              fontSize: "clamp(28px, 3.6vw, 52px)",
              color: CREAM,
              opacity: `calc(0.22 + var(--on) * 0.78)`,
              transform: `translateX(calc((1 - var(--on)) * -10px))`,
            }}
          >
            {s.step}
          </span>
          <span className="col-start-2 sm:col-start-3 text-[14px] sm:text-[15px] leading-relaxed" style={{ color: `rgba(236,228,213,calc(0.3 + var(--on) * 0.5))` }}>
            <span className="mr-2 text-[10px] uppercase tracking-[0.2em]" style={{ color: `rgba(236,228,213,calc(0.35 + var(--on) * 0.45))` }}>
              {s.who}
            </span>
            {s.text}
          </span>
        </li>
      ))}
    </ol>
  );
}

/** A printed sheet lying on the dark floor: rotates a little with scroll, tilts toward the pointer. */
function Sheet({
  scroller,
  children,
  paper,
  ink,
  angle,
  reduced,
}: {
  scroller: RefObject<HTMLDivElement | null>;
  children: ReactNode;
  paper: string;
  ink: string;
  angle: number;
  reduced: boolean;
}) {
  const wrap = useRef<HTMLDivElement>(null);
  const card = useRef<HTMLDivElement>(null);
  const tilt = useRef({ x: 0, y: 0 });
  const scroll = useRef(0);
  const apply = () => {
    const c = card.current;
    if (!c) return;
    const s = scroll.current;
    c.style.transform = `perspective(1100px) translateY(${s * 40}px) rotateZ(${angle + s * angle * -0.8}deg) rotateX(${tilt.current.y * -6 + s * 8}deg) rotateY(${tilt.current.x * 7}deg)`;
  };
  useScrub(scroller, wrap, (r, vh) => {
    // -1 below the screen, 0 centred, 1 above
    scroll.current = reduced ? 0 : Math.max(-1, Math.min(1, (vh / 2 - (r.top + r.height / 2)) / vh));
    apply();
  });
  return (
    <div
      ref={wrap}
      onMouseMove={(e) => {
        if (reduced) return;
        const r = e.currentTarget.getBoundingClientRect();
        tilt.current = { x: (e.clientX - r.left) / r.width - 0.5, y: (e.clientY - r.top) / r.height - 0.5 };
        apply();
      }}
      onMouseLeave={() => {
        tilt.current = { x: 0, y: 0 };
        apply();
      }}
    >
      <div
        ref={card}
        className="relative overflow-hidden rounded-[3px] p-7 sm:p-9 transition-[box-shadow] duration-500 will-change-transform"
        style={{
          background: paper,
          color: ink,
          boxShadow: "0 1px 0 rgba(255,255,255,0.08) inset, 18px 34px 60px rgba(0,0,0,0.55), 4px 8px 14px rgba(0,0,0,0.4)",
        }}
      >
        <div className="pointer-events-none absolute inset-0 opacity-[0.18] mix-blend-multiply" style={{ backgroundImage: GRAIN }} />
        {/* the lamp's highlight sliding over the paper */}
        <div className="pointer-events-none absolute inset-0" style={{ background: "radial-gradient(ellipse 70% 55% at 30% 15%, rgba(255,236,200,0.22), transparent 70%)" }} />
        <div className="relative">{children}</div>
      </div>
    </div>
  );
}

type Line = { kind: "cmd" | "out" | "ok"; text: string };
const RUN: Line[] = [
  { kind: "cmd", text: "diagnose  POST /checkout  · 10 → 100 users" },
  { kind: "out", text: "p95 1,082 ms at 100 users · same query once per cart line" },
  { kind: "cmd", text: "compile_context  seeds from the slow path" },
  { kind: "out", text: "packet in 4 detail levels · new input tokens 86,784 → 40,016 (live A/B)" },
  { kind: "cmd", text: "prove_fix  fix/batch-query" },
  { kind: "out", text: "tests 4/4 · answers: same status, fields and values" },
  { kind: "ok", text: "p95 1,082 → 142 ms · PROVEN" },
];

/** The MCP loop, typed out line by line while it is on screen, then held and replayed. */
function Replay({ scroller, reduced }: { scroller: RefObject<HTMLDivElement | null>; reduced: boolean }) {
  const box = useRef<HTMLDivElement>(null);
  const seen = useInView(scroller, box, "0px");
  const total = RUN.reduce((n, l) => n + l.text.length, 0);
  const [chars, setChars] = useState(reduced ? total : 0);
  useEffect(() => {
    if (reduced) {
      setChars(total);
      return;
    }
    if (!seen) return;
    let c = 0;
    let hold = 0;
    const id = window.setInterval(() => {
      if (c >= total) {
        hold++;
        if (hold > 90) {
          c = 0;
          hold = 0;
        }
      } else c += 2;
      setChars(Math.min(c, total));
    }, 28);
    return () => window.clearInterval(id);
  }, [seen, reduced, total]);

  let left = chars;
  return (
    <div ref={box} className="relative rounded-[4px] border border-[#ece4d5]/12 bg-[#0d0b08]/90 font-mono text-[12.5px] sm:text-[13.5px] leading-[1.9] shadow-[0_30px_80px_rgba(0,0,0,0.6)]">
      <div className="flex items-center justify-between border-b border-[#ece4d5]/10 px-4 py-2.5 text-[10px] uppercase tracking-[0.2em] text-[#ece4d5]/40">
        <span>one MCP server</span>
        <span>replay of the demo run, shortened</span>
      </div>
      <div className="min-h-[15.5rem] px-4 py-4">
        {RUN.map((l, i) => {
          const shown = l.text.slice(0, Math.max(0, left));
          const typing = left > 0 && left < l.text.length;
          left -= l.text.length;
          if (!shown) return null;
          return (
            <div key={i} className={l.kind === "cmd" ? "text-[#f3ede1]" : l.kind === "ok" ? "text-[#7dd3a8]" : "pl-4 text-[#ece4d5]/55"}>
              {l.kind === "cmd" && <span className="mr-2 text-[#e8a55a]">›</span>}
              {l.kind === "ok" && <span className="mr-2 pl-0">✓</span>}
              {shown}
              {typing && <span className="ml-0.5 inline-block h-[1.05em] w-[0.55em] translate-y-[3px] bg-[#ece4d5]/70 animate-pulse" />}
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function StudioSections({ scroller, onOpen, reduced }: { scroller: RefObject<HTMLDivElement | null>; onOpen: (p: Product) => void; reduced: boolean }) {
  const sheets = useRef<HTMLDivElement>(null);
  const seen = useInView(scroller, sheets);

  return (
    <div className="relative overflow-hidden bg-[#0a0806] text-[#ece4d5]">
      {/* the same lamp and lens as the hero */}
      <div className="pointer-events-none absolute inset-0" style={{ background: "radial-gradient(ellipse 55% 30% at 62% 8%, rgba(255,214,160,0.10), transparent 70%), radial-gradient(ellipse 50% 25% at 25% 62%, rgba(255,214,160,0.07), transparent 70%)" }} />
      <div className="pointer-events-none absolute inset-0 opacity-[0.08] mix-blend-overlay" style={{ backgroundImage: GRAIN }} />

      {/* 1. the claim */}
      <section className="relative mx-auto max-w-6xl px-5 sm:px-8 pt-28 sm:pt-40 pb-20">
        <div className="mb-8 text-[11px] uppercase tracking-[0.22em] text-[#ece4d5]/45">ctx × devbuddy — the product</div>
        <ScrubStatement scroller={scroller} reduced={reduced} text="Find what makes your app slow, fix it with AI, and prove the fix didn't break anything." />
        <div className="mt-10 grid gap-8 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end">
          <p className="max-w-xl text-[15px] leading-relaxed text-[#ece4d5]/65">
            One performance-engineering product made of two tools joined by a shared evidence packet. Every number comes
            from a measurement; every verdict is computed by code, not by the AI.
          </p>
          <div className="flex flex-wrap gap-2">
            <button
              type="button"
              onClick={() => onOpen("devbuddy")}
              className="group inline-flex items-center gap-2 rounded-full border border-[#ece4d5]/20 bg-white/5 px-5 py-2.5 text-[13px] text-[#ece4d5] backdrop-blur hover:bg-white/10 cursor-pointer"
            >
              Open DevBuddy <ArrowRight className="h-3.5 w-3.5 transition-transform group-hover:translate-x-0.5" />
            </button>
            <button
              type="button"
              onClick={() => onOpen("ctx")}
              className="group inline-flex items-center gap-2 rounded-full bg-[#efe9dc] px-5 py-2.5 text-[13px] font-medium text-[#14110d] hover:bg-white cursor-pointer"
            >
              Open CTXbuddy <ArrowRight className="h-3.5 w-3.5 transition-transform group-hover:translate-x-0.5" />
            </button>
          </div>
        </div>
      </section>

      {/* 2. the loop */}
      <section className="relative mx-auto max-w-6xl px-5 sm:px-8 py-16 sm:py-24">
        <div className="mb-6 flex items-baseline justify-between text-[11px] uppercase tracking-[0.22em] text-[#ece4d5]/45">
          <span>The loop</span>
          <span>measure · test a guess · prove</span>
        </div>
        <LoopIndex scroller={scroller} reduced={reduced} />
      </section>

      {/* 3. the two halves, as printed sheets on the floor */}
      <section className="relative mx-auto max-w-6xl px-5 sm:px-8 py-16 sm:py-28">
        <div className="mb-12 text-[11px] uppercase tracking-[0.22em] text-[#ece4d5]/45">Two tools, one evidence packet</div>
        <div ref={sheets} className="grid gap-14 md:grid-cols-2 md:gap-12">
          <Sheet scroller={scroller} paper="#ebe4d6" ink="#1b1712" angle={-2.2} reduced={reduced}>
            <div className="flex items-baseline justify-between text-[10px] uppercase tracking-[0.24em] opacity-70">
              <span>DevBuddy</span>
              <span>load · trace · prove</span>
            </div>
            <div className="my-4 h-px bg-current opacity-40" />
            <p className="font-serif text-[26px] sm:text-[30px] leading-tight">Live load testing on your own machine.</p>
            <p className="mt-3 text-[14px] leading-relaxed opacity-75">
              CPU and memory, latency and throughput every second, the request flow through your code, five bottleneck
              rules, and fix proofs with a before/after answer check.
            </p>
            <div className="mt-7 text-[10px] uppercase tracking-[0.22em] opacity-60">POST /checkout at 100 users · p95</div>
            <div className="mt-1 flex items-baseline gap-3 font-mono">
              <span className="text-[22px] opacity-60 line-through decoration-1">1,082</span>
              <span className="text-[56px] sm:text-[64px] font-bold leading-none text-[#15803d]">
                <Count to={142} seen={seen} reduced={reduced} />
              </span>
              <span className="text-[22px] font-bold text-[#15803d]">ms</span>
            </div>
            <div className="mt-2 text-[12.5px] opacity-70">Batch-query fix · tests 4/4 · PROVEN</div>
            <button type="button" onClick={() => onOpen("devbuddy")} className="mt-7 inline-flex items-center gap-1.5 border-b border-current pb-0.5 text-[13px] font-medium cursor-pointer hover:opacity-70">
              Open the live dashboard <ArrowRight className="h-3.5 w-3.5" />
            </button>
          </Sheet>

          <div className="md:mt-24">
            <Sheet scroller={scroller} paper="#141311" ink="#efe8da" angle={1.8} reduced={reduced}>
              <div className="flex items-baseline justify-between text-[10px] uppercase tracking-[0.24em] opacity-70">
                <span>CTXbuddy</span>
                <span>graph · rank · route</span>
              </div>
              <div className="my-4 h-px bg-current opacity-30" />
              <p className="text-[26px] sm:text-[30px] font-semibold leading-tight tracking-[-0.02em]">Only the code your AI needs.</p>
              <p className="mt-3 text-[14px] leading-relaxed opacity-70">
                An AST graph of your repo, ranked by personalized PageRank, packed into four detail levels and routed to a
                cheap or a strong model, with a syntax check before anything comes back.
              </p>
              <div className="mt-7 text-[10px] uppercase tracking-[0.22em] opacity-60">Cost per turn · live A/B, 120-file app</div>
              <div className="mt-1 flex items-baseline gap-3 font-mono">
                <span className="text-[22px] opacity-55 line-through decoration-1">$0.403</span>
                <span className="text-[56px] sm:text-[64px] font-bold leading-none text-[#7dd3a8]">
                  <Count to={0.259} decimals={3} prefix="$" seen={seen} reduced={reduced} />
                </span>
              </div>
              <div className="mt-2 text-[12.5px] opacity-70">36% less per turn · 54% fewer new input tokens</div>
              <button type="button" onClick={() => onOpen("ctx")} className="mt-7 inline-flex items-center gap-1.5 border-b border-current pb-0.5 text-[13px] font-medium cursor-pointer hover:opacity-70">
                Open the context compiler <ArrowRight className="h-3.5 w-3.5" />
              </button>
            </Sheet>
          </div>
        </div>
        <p className="mt-14 max-w-2xl text-[12px] leading-relaxed text-[#ece4d5]/40">
          The two results come from separate demos and do not add up.
        </p>
      </section>

      {/* 4. agents use it through one MCP server */}
      <section className="relative mx-auto max-w-6xl px-5 sm:px-8 pt-10 pb-28 sm:pb-36 grid gap-10 lg:grid-cols-[minmax(0,0.9fr)_minmax(0,1.1fr)] lg:items-center">
        <div>
          <div className="mb-5 text-[11px] uppercase tracking-[0.22em] text-[#ece4d5]/45">For agents</div>
          <h3 className="font-semibold leading-[1] tracking-[-0.03em] text-[#f3ede1]" style={{ fontSize: "clamp(30px, 4vw, 56px)" }}>
            One MCP server runs the whole loop.
          </h3>
          <p className="mt-5 max-w-md text-[15px] leading-relaxed text-[#ece4d5]/60">
            Your coding agent calls <code className="text-[#f3ede1]">diagnose</code>, <code className="text-[#f3ede1]">compile_context</code>,{" "}
            <code className="text-[#f3ede1]">prove_fix</code>, <code className="text-[#f3ede1]">job_status</code> and{" "}
            <code className="text-[#f3ede1]">read_evidence</code>. Long runs go to the background; approval is per session.
          </p>
        </div>
        <Replay scroller={scroller} reduced={reduced} />
      </section>
    </div>
  );
}
