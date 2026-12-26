import { useEffect, useRef, useState } from "react";
import type { Product } from "../components/ProductBar";
import { clamp, n } from "./motion";
import run from "./run.json";
import { createWallPainter, PIECES, STILL } from "./wallPainter";

/** Where each caption begins, in the progress of wallPainter.ts. */
const STEP_STARTS = [0, 0.24, 0.5, 0.74];

/** `matches count, tokens` reads better as `matches "count", "tokens"`. */
const reason = (r: string) => r.replace(/^matches (.+)$/, (_, words: string) => `matches ${words.split(", ").map((w) => `"${w}"`).join(", ")}`);

function CodePacket() {
  return (
    <>
      {PIECES.map((p) => (
        <section key={p.name} className="packet-piece">
          <h3>
            <code>{p.name}</code> <span>{reason(p.reason)}</span>
          </h3>
          <pre>
            {p.lines.map((l, i) => (
              <div key={i} data-line>
                {/^\s*/.exec(l)?.[0]}
                <span className={p.full ? "mark" : "mark-pale"}>{l.trimStart() || " "}</span>
              </div>
            ))}
          </pre>
        </section>
      ))}
    </>
  );
}

interface Props {
  reduced: boolean;
  onOpen: (p: Product) => void;
  onSetup: () => void;
}

export function CodeWall({ reduced, onOpen, onSetup }: Props) {
  const stage = useRef<HTMLElement>(null);
  const pin = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const view = useRef<HTMLDivElement>(null);
  const packet = useRef<HTMLDivElement>(null);
  const [step, setStep] = useState(0);

  useEffect(() => {
    const el = { stage: stage.current!, pin: pin.current! };
    const wall = createWallPainter({ pin: el.pin, canvas: canvas.current!, view: view.current!, packet: packet.current! }, reduced);
    let raf = 0;
    let shown = -1;
    let onScreen = true;
    const pinTop = parseFloat(getComputedStyle(el.pin).top) || 0;
    const target = () => {
      if (reduced) return STILL;
      const r = el.stage.getBoundingClientRect();
      return clamp((pinTop - r.top) / Math.max(1, r.height - el.pin.offsetHeight));
    };
    const frame = (now: number) => {
      raf = 0;
      const t = target();
      shown = shown < 0 || Math.abs(t - shown) < 0.0004 ? t : shown + (t - shown) * 0.16;
      wall.draw(shown, now);
      setStep(STEP_STARTS.filter((s) => shown >= s).length - 1);
      if (shown !== t || (onScreen && wall.reads(shown))) raf = requestAnimationFrame(frame);
    };
    const wake = () => {
      if (!raf) raf = requestAnimationFrame(frame);
    };
    const resize = () => {
      wall.measure();
      shown = -1;
      wake();
    };
    const ro = new ResizeObserver(resize);
    ro.observe(el.pin);
    ro.observe(view.current!);
    void document.fonts?.ready.then(resize);
    window.addEventListener("scroll", wake, { passive: true });
    const io = new IntersectionObserver(([e]) => {
      onScreen = e.isIntersecting;
      if (onScreen) wake();
    });
    io.observe(el.pin);
    return () => {
      ro.disconnect();
      io.disconnect();
      wall.stop();
      window.removeEventListener("scroll", wake);
      cancelAnimationFrame(raf);
    };
  }, [reduced]);

  const captions = [
    <>
      <h2>You ask for one change</h2>
      <blockquote>{run.task}</blockquote>
      <p>Reading the whole project for this would take {n(run.repoTokens)} tokens, the units that AI usage is counted in.</p>
    </>,
    <>
      <h2>It marks the lines that matter</h2>
      <p>
        {PIECES.length} pieces out of {n(run.symbols)} functions, classes and types. Each has a reason: the request names
        it, a marked piece calls it, or it matches the request's words.
      </p>
    </>,
    <>
      <h2>Everything else stays closed</h2>
      <p>The marked lines leave their files and become one packet. Your AI can still open any file it wants to see.</p>
    </>,
    <>
      <h2>
        {n(run.usedTokens)} tokens instead of {n(run.wholeFilesTokens)}
      </h2>
      <p>
        The larger number is what the same files cost when they are read whole. This is the real packet from that run, in
        the order your AI gets it.
      </p>
      <div className="actions">
        <button type="button" className="btn" onClick={() => onOpen("ctx")}>
          Try it on your code
        </button>
        <button type="button" className="btn-quiet" onClick={onSetup}>
          Set it up
        </button>
      </div>
    </>,
  ];

  return (
    <section ref={stage} id="ctxbuddy-story" className={reduced ? "wall wall-still" : "wall"} aria-label="How CTXbuddy chooses code">
      <div ref={pin} className="wall-pin">
        <div className="wall-captions">
          {captions.map((c, i) => (
            <div key={i} className="wall-caption" data-on={reduced || i === step} inert={!reduced && i !== step}>
              {c}
            </div>
          ))}
        </div>
        <div ref={view} className="wall-view">
          <div ref={packet} className="packet">
            <CodePacket />
          </div>
        </div>
        <canvas ref={canvas} className="wall-canvas" aria-hidden />
      </div>
    </section>
  );
}
