import { useEffect, useRef, useState, type RefObject } from "react";
import { ArrowRight } from "lucide-react";
import type { Product } from "./ProductBar";
import { StudioScene } from "./studio/scene";

/**
 * Scroll-driven "studio" hero. A real-time 3D scene (three.js): a warm spotlight on a concrete floor, and for
 * each chapter a printed sheet that falls, flutters, lands with a puff of dust and settles while the last one
 * is swept away. Over it, a big title bottom-left that changes per chapter. One chapter per step of the loop.
 * Numbers on the sheets are the measured ones; anything illustrative is labelled "example".
 */

const CHAPTERS = [
  { title: "Find the slow path", step: "Diagnose", meta: "DevBuddy load-tests every endpoint on your machine" },
  { title: "Only the code that matters", step: "Compile", meta: "CTXbuddy packs the hot path in four detail levels" },
  { title: "The right model, per request", step: "Fix", meta: "your agent writes it; the router picks fast or frontier" },
  { title: "Faster is not enough", step: "Prove", meta: "same load, tests and an answer check, before and after" },
  { title: "Fast but wrong gets caught", step: "Guard", meta: "the proof goes on the pull request" },
];

const GRAIN =
  "url(\"data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='180' height='180'><filter id='n'><feTurbulence type='fractalNoise' baseFrequency='0.85' numOctaves='2' stitchTiles='stitch'/></filter><rect width='100%' height='100%' filter='url(%23n)' opacity='0.6'/></svg>\")";

export function usePrefersReducedMotion() {
  const [r, setR] = useState(false);
  useEffect(() => {
    const m = window.matchMedia("(prefers-reduced-motion: reduce)");
    setR(m.matches);
    const on = () => setR(m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  }, []);
  return r;
}

export function StudioShowcase({ scroller, onOpen }: { scroller: RefObject<HTMLDivElement | null>; onOpen: (p: Product) => void }) {
  const section = useRef<HTMLElement>(null);
  const stage = useRef<HTMLDivElement>(null);
  const dot = useRef<HTMLDivElement>(null);
  const sceneRef = useRef<StudioScene | null>(null);
  const reduced = usePrefersReducedMotion();
  const [chapter, setChapter] = useState(0);
  const [viewH, setViewH] = useState(720);
  const [webgl, setWebgl] = useState(true);
  const n = CHAPTERS.length;

  // the scroller's visible height: one chapter per screen
  useEffect(() => {
    const sc = scroller.current;
    if (!sc) return;
    const ro = new ResizeObserver(() => setViewH(sc.clientHeight));
    ro.observe(sc);
    setViewH(sc.clientHeight);
    return () => ro.disconnect();
  }, [scroller]);

  // the 3D scene reads the scroll position itself every frame, so scrolling never re-renders React
  useEffect(() => {
    if (!stage.current) return;
    const target = () => {
      const sc = scroller.current;
      const el = section.current;
      if (!sc || !el) return 0;
      const total = el.offsetHeight - sc.clientHeight;
      const raw = total > 0 ? (sc.scrollTop - el.offsetTop) / total : 0;
      return Math.min(1, Math.max(0, raw)) * (n - 1);
    };
    try {
      const s = new StudioScene(stage.current, { reduced, target, onChapter: setChapter });
      sceneRef.current = s;
      return () => {
        s.dispose();
        sceneRef.current = null;
      };
    } catch {
      setWebgl(false); // no WebGL: titles and rail still work
      return undefined;
    }
  }, [reduced, scroller, n]);

  // without WebGL, chapters still follow scroll
  useEffect(() => {
    if (webgl) return;
    const sc = scroller.current;
    const el = section.current;
    if (!sc || !el) return;
    const read = () => {
      const total = el.offsetHeight - sc.clientHeight;
      const raw = total > 0 ? (sc.scrollTop - el.offsetTop) / total : 0;
      setChapter(Math.round(Math.min(1, Math.max(0, raw)) * (n - 1)));
    };
    sc.addEventListener("scroll", read, { passive: true });
    return () => sc.removeEventListener("scroll", read);
  }, [webgl, scroller, n]);

  const goTo = (i: number) => {
    const sc = scroller.current;
    const el = section.current;
    if (!sc || !el) return;
    const total = el.offsetHeight - sc.clientHeight;
    sc.scrollTo({ top: el.offsetTop + (total * i) / (n - 1), behavior: reduced ? "auto" : "smooth" });
  };

  const ch = CHAPTERS[chapter];

  return (
    <section ref={section} style={{ height: n * viewH }} className="relative" aria-label="How CTX × DevBuddy works">
      <div
        className="sticky top-0 overflow-hidden select-none bg-[#0a0806]"
        style={{ height: viewH, cursor: reduced ? undefined : "none" }}
        onMouseMove={(e) => {
          const r = e.currentTarget.getBoundingClientRect();
          const x = e.clientX - r.left;
          const y = e.clientY - r.top;
          sceneRef.current?.setPointer(x / r.width, y / r.height);
          if (dot.current) {
            dot.current.style.opacity = "1";
            dot.current.style.transform = `translate3d(${x - 4}px, ${y - 4}px, 0)`;
          }
        }}
        onMouseLeave={() => {
          sceneRef.current?.setPointer(0.5, 0.5);
          if (dot.current) dot.current.style.opacity = "0";
        }}
      >
        <div ref={stage} className="absolute inset-0" aria-hidden />
        {!webgl && (
          <div className="absolute inset-0" style={{ background: "radial-gradient(ellipse 40% 45% at 55% 42%, rgba(255,215,165,0.25), transparent 70%)" }} />
        )}

        {/* lens: vignette and film grain */}
        <div className="pointer-events-none absolute inset-0" style={{ background: "radial-gradient(ellipse 80% 72% at 50% 45%, transparent 45%, rgba(0,0,0,0.72) 100%)" }} />
        <div className="pointer-events-none absolute inset-0 opacity-[0.09] mix-blend-overlay" style={{ backgroundImage: GRAIN }} />

        {/* top bar */}
        <div className="absolute left-0 right-0 top-0 flex items-start justify-between p-5 sm:p-7 text-[#ece4d5]">
          <div>
            <div className="text-[13px] font-semibold tracking-tight">ctx × devbuddy</div>
            <div className="text-[11px] text-[#ece4d5]/50">performance engineering, proven</div>
          </div>
          <div className="flex gap-2">
            <button
              type="button"
              onClick={() => onOpen("devbuddy")}
              className="rounded-full border border-white/15 bg-white/5 px-3.5 py-1.5 text-[12px] text-[#ece4d5] backdrop-blur hover:bg-white/10 cursor-pointer"
            >
              DevBuddy
            </button>
            <button
              type="button"
              onClick={() => onOpen("ctx")}
              className="rounded-full bg-[#efe9dc] px-3.5 py-1.5 text-[12px] font-medium text-[#14110d] hover:bg-white cursor-pointer"
            >
              CTXbuddy
            </button>
          </div>
        </div>

        {/* chapter rail */}
        <nav className="absolute right-5 sm:right-7 top-1/2 -translate-y-1/2 flex flex-col items-end gap-3" aria-label="Steps">
          {CHAPTERS.map((c, i) => {
            const on = i === chapter;
            return (
              <button
                key={c.title}
                type="button"
                onClick={() => goTo(i)}
                className="group flex items-center gap-2 text-[10px] uppercase tracking-[0.18em] text-[#ece4d5] cursor-pointer"
                aria-current={on ? "step" : undefined}
              >
                <span className={`transition-opacity duration-500 ${on ? "opacity-100" : "opacity-0 group-hover:opacity-50"}`}>{c.step}</span>
                <span className={`block h-px transition-all duration-500 ${on ? "w-8 bg-[#ece4d5]" : "w-4 bg-[#ece4d5]/35"}`} />
              </button>
            );
          })}
        </nav>

        {/* titles: the old one blurs out upward, the new one blurs in from below */}
        <div className="pointer-events-none absolute bottom-0 left-0 right-0 p-5 sm:p-7">
          <div className="relative h-[clamp(52px,8vw,118px)]">
            {CHAPTERS.map((c, i) => {
              const d = i - chapter;
              return (
                <h2
                  key={c.title}
                  className="absolute bottom-0 left-0 font-semibold leading-[0.95] tracking-[-0.035em] text-[#f3ede1] whitespace-nowrap transition-[opacity,filter,transform] duration-[900ms] ease-[cubic-bezier(.2,.7,.2,1)]"
                  style={{
                    fontSize: "clamp(38px, 7vw, 108px)",
                    opacity: d === 0 ? 1 : 0,
                    filter: reduced ? "none" : `blur(${d === 0 ? 0 : 14}px)`,
                    transform: `translateY(${d === 0 ? 0 : d < 0 ? -22 : 22}px)`,
                    transitionDelay: d === 0 ? "350ms" : "0ms",
                  }}
                  aria-hidden={d !== 0}
                >
                  {c.title}
                </h2>
              );
            })}
          </div>
          <div className="mt-3 flex flex-wrap items-center justify-between gap-3 text-[11px] text-[#ece4d5]/60">
            <span>
              {String(chapter + 1).padStart(2, "0")} — {ch.step} · {ch.meta}
            </span>
            <span className="font-mono">
              {String(chapter + 1).padStart(2, "0")} / {String(n).padStart(2, "0")} · scroll
              <ArrowRight className="ml-1 inline h-3 w-3 rotate-90" />
            </span>
          </div>
        </div>

        {!reduced && (
          <div
            ref={dot}
            className="pointer-events-none absolute left-0 top-0 h-2 w-2 rounded-full bg-[#f6f0e4] opacity-0 mix-blend-difference transition-opacity duration-300 will-change-transform"
          />
        )}
      </div>
    </section>
  );
}
