import { useEffect, useRef, useState, type ReactNode } from "react";
import type { Product } from "../components/ProductBar";
import { clamp } from "./motion";
import proof from "./proof.json";
import { createProofPainter, FIXES, ORDERS, REPEATS, SLOW } from "./proofPainter";

/** Where each caption begins, in the progress of proofPainter.ts. */
const STEP_STARTS = [0, 0.2, 0.4, 0.62, 0.84];

export function ProofScene({ reduced, onOpen }: { reduced: boolean; onOpen: (p: Product) => void }) {
  const stage = useRef<HTMLElement>(null);
  const pin = useRef<HTMLDivElement>(null);
  const view = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const [step, setStep] = useState(0);

  useEffect(() => {
    const el = { stage: stage.current!, pin: pin.current!, view: view.current!, canvas: canvas.current! };
    const c = el.canvas.getContext("2d");
    if (!c) return;
    let w = 0;
    let h = 0;
    let raf = 0;
    let shown = -1;
    const scene = createProofPainter(c, reduced);
    const pinTop = parseFloat(getComputedStyle(el.pin).top) || 0;

    const target = () => {
      if (reduced) return 1;
      const r = el.stage.getBoundingClientRect();
      return clamp((pinTop - r.top) / Math.max(1, r.height - el.pin.offsetHeight));
    };
    const frame = (now: number) => {
      raf = reduced ? 0 : requestAnimationFrame(frame);
      const goal = target();
      shown = shown < 0 || Math.abs(goal - shown) < 0.0004 ? goal : shown + (goal - shown) * 0.16;
      scene.draw(shown, now, w, h);
      setStep(STEP_STARTS.filter((s) => shown >= s).length - 1);
    };
    const resize = () => {
      const dpr = Math.min(2, window.devicePixelRatio || 1);
      w = el.view.clientWidth;
      h = el.view.clientHeight;
      el.canvas.width = Math.round(w * dpr);
      el.canvas.height = Math.round(h * dpr);
      c.setTransform(dpr, 0, 0, dpr, 0, 0);
      if (reduced) frame(0);
    };
    const ro = new ResizeObserver(resize);
    ro.observe(el.view);
    void document.fonts?.ready.then(resize);
    // It only runs while it can be seen.
    const io = new IntersectionObserver(([e]) => {
      cancelAnimationFrame(raf);
      raf = 0;
      if (e.isIntersecting && !reduced) {
        scene.restart(performance.now());
        shown = -1;
        raf = requestAnimationFrame(frame);
      }
    });
    io.observe(el.pin);
    return () => {
      ro.disconnect();
      io.disconnect();
      cancelAnimationFrame(raf);
    };
  }, [reduced]);

  const lost = FIXES[0].items.filter((v, i) => v !== SLOW.items[i]).length;
  const captions: ReactNode[] = [
    <>
      <h2 id="devbuddy-title">DevBuddy shows why your app is slow</h2>
      <p>
        This page lists {ORDERS} orders. Watch it load: it goes back to the database for every single order. DevBuddy
        records each of these trips.
      </p>
      <p className="note">Recorded on a small demo shop. Each blue square is one item in an order.</p>
    </>,
    <>
      <h2>It names the line to change</h2>
      <p>One call runs {REPEATS.length} times, one after another. That is almost all of the waiting time.</p>
      <pre className="proof-code">
        <span>{"for (const order of orders) {"}</span>
        <span className="proof-line">{"  await db.findItemsByOrder(order.id)"}</span>
        <span>{"}"}</span>
      </pre>
      <p className="note">
        <code>server.js</code>, line 22. CTXbuddy then gives your AI the code around this line.
      </p>
    </>,
    <>
      <h2>Two fixes, and both are fast</h2>
      <p>
        DevBuddy runs the old and the new code with {proof.users} users. The slowest 5% of answers took{" "}
        {Math.round(proof.beforeP95)} ms. Now they take {Math.round(FIXES[0].p95)} and {Math.round(FIXES[1].p95)} ms, and
        the goal was {proof.goalMs} ms.
      </p>
      <p>By speed alone, you would accept either one.</p>
    </>,
    <>
      <h2>One of them lost data</h2>
      <p>
        DevBuddy also compares the answers with the original. Fix A returns the last {lost} orders without their items.
        A speed test alone would have let that through.
      </p>
    </>,
    <>
      <h2>You merge the one that is proven</h2>
      <p>
        A fix must be faster, pass your tests and give the same answers. Code decides this, not the AI that wrote the fix.
      </p>
      <div className="actions">
        <button type="button" className="btn-devbuddy" onClick={() => onOpen("devbuddy")}>
          Open DevBuddy
        </button>
      </div>
    </>,
  ];

  return (
    <section ref={stage} id="devbuddy-story" className={`wall proof-wall${reduced ? " wall-still" : ""}`} aria-labelledby="devbuddy-title">
      <div ref={pin} className="wall-pin">
        <div className="wall-captions">
          {captions.map((caption, i) => (
            <div key={i} className="wall-caption" data-on={reduced || i === step} inert={!reduced && i !== step}>
              {caption}
            </div>
          ))}
        </div>
        <div ref={view} className="wall-view">
          <canvas ref={canvas} className="proof-canvas" aria-hidden />
        </div>
      </div>
    </section>
  );
}
