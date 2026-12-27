import { useEffect, useRef, useState, type ReactNode } from "react";
import type { Product } from "../components/ProductBar";
import { lerp, n, range } from "./motion";
import proof from "./proof.json";
import { createProofPainter } from "./proofPainter";
import run from "./run.json";
import { createSafetyPainter } from "./safetyPainter";
import { createWallPainter, LINES, PIECES, STILL } from "./wallPainter";

/** One thing the product can do: its words, how long it shows, and which part of the drawing plays meanwhile. */
interface Ability {
  text: string;
  ms: number;
  progress: (t: number) => number;
}
interface Painter {
  resize: (w: number, h: number) => void;
  draw: (p: number, now: number) => void;
  begin?: (step: number, now: number) => void;
  stop?: () => void;
}
interface HalfProps {
  className: string;
  name: string;
  title: string;
  children: ReactNode;
  abilities: Ability[];
  /** The one moment that is drawn when somebody asked for less motion. */
  still: number;
  reduced: boolean;
  paint: (pin: HTMLElement, canvas: HTMLCanvasElement, reduced: boolean) => Painter;
  actions: ReactNode;
}

function Half({ className, name, title, children, abilities, still, reduced, paint, actions }: HalfProps) {
  const pin = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const jump = useRef<(step: number) => void>(() => {});
  const [step, setStep] = useState(0);
  const [visible, setVisible] = useState(false);

  useEffect(() => {
    const box = pin.current!;
    const el = canvas.current!;
    const painter = paint(box, el, reduced);
    let raf = 0;
    let at = 0;
    let since = performance.now();
    const go = (next: number, now: number) => {
      at = next;
      since = now;
      painter.begin?.(at, now);
      setStep(at);
    };
    jump.current = (next) => go(next, performance.now());
    const frame = (now: number) => {
      if (reduced) return painter.draw(still, now);
      if (now - since > abilities[at].ms) go((at + 1) % abilities.length, now);
      painter.draw(abilities[at].progress(Math.max(0, now - since)), now);
      raf = requestAnimationFrame(frame);
    };
    const resize = () => {
      painter.resize(box.clientWidth, box.clientHeight);
      if (reduced) frame(0);
    };
    const ro = new ResizeObserver(resize);
    ro.observe(box);
    void document.fonts?.ready.then(resize);
    const io = new IntersectionObserver(([e]) => {
      cancelAnimationFrame(raf);
      setVisible(e.isIntersecting);
      if (e.isIntersecting && !reduced) {
        go(at, performance.now());
        raf = requestAnimationFrame(frame);
      }
    });
    io.observe(box);
    return () => {
      ro.disconnect();
      io.disconnect();
      painter.stop?.();
      cancelAnimationFrame(raf);
    };
  }, [abilities, paint, reduced, still]);

  return (
    <section className={`half ${className}`} aria-label={name}>
      <div className="half-text">
        <p className="half-name">{name}</p>
        <h2>{title}</h2>
        <p className="half-about">{children}</p>
        <div className="actions">{actions}</div>
      </div>
      <ul className="half-steps">
        {abilities.map((a, i) => (
          <li key={a.text}>
            <button type="button" data-on={!reduced && visible && i === step} aria-label={`Show: ${a.text}`} onClick={() => jump.current(i)} style={{ "--ms": `${a.ms}ms` } as React.CSSProperties}>
              {a.text}
            </button>
          </li>
        ))}
      </ul>
      <div ref={pin} className="half-view">
        <canvas ref={canvas} aria-hidden />
      </div>
    </section>
  );
}

const CTX: Ability[] = [
  { text: `Searches all ${n(LINES)} lines of a project`, ms: 4200, progress: () => 0.12 },
  { text: `Marks the ${PIECES.length} pieces a request needs`, ms: 4600, progress: (t) => lerp(0.2, STILL, range(t, [0, 3200])) },
  { text: `Sends ${n(run.usedTokens)} tokens instead of ${n(run.wholeFilesTokens)}`, ms: 4800, progress: (t) => lerp(0.5, 0.7, range(t, [0, 1900])) },
];
const paintWall: HalfProps["paint"] = (pin, canvas, reduced) => {
  const wall = createWallPainter({ pin, canvas, view: pin, packet: null }, reduced);
  return { resize: wall.measure, draw: wall.draw, stop: wall.stop };
};

/** The shop page loads in 4 seconds here, so that a visitor sees all of it. */
const SLOWER = 5;
const DEV: Ability[] = [
  { text: "Finds the call that makes a page slow", ms: 6200, progress: (t) => lerp(0.1, 0.3, range(t, [4000, 4600])) },
  { text: `Tests every fix with ${proof.users} users`, ms: 4200, progress: (t) => lerp(0.4, 0.6, range(t, [0, 1300])) },
  { text: "Catches the fix that loses data", ms: 6000, progress: (t) => lerp(0.62, 0.9, range(t, [0, 3400])) },
];
/** A painter that is told the size with every frame. */
function sized(canvas: HTMLCanvasElement, c: CanvasRenderingContext2D, draw: (p: number, now: number, w: number, h: number) => void): Painter {
  let size = [0, 0];
  return {
    resize: (w, h) => {
      const dpr = Math.min(2, window.devicePixelRatio || 1);
      size = [w, h];
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
      c.setTransform(dpr, 0, 0, dpr, 0, 0);
    },
    draw: (p, now) => draw(p, now, size[0], size[1]),
  };
}
const paintProof: HalfProps["paint"] = (_, canvas, reduced) => {
  const c = canvas.getContext("2d")!;
  const scene = createProofPainter(c, reduced, SLOWER, 0);
  return {
    ...sized(canvas, c, scene.draw),
    begin: (step, now) => {
      if (step === 0) scene.restart(now);
    },
  };
};

const SAFE: Ability[] = [
  { text: "Tries every private page as the wrong person", ms: 7000, progress: (t) => lerp(0, 0.34, range(t, [200, 5600])) },
  { text: "Shows the request that got in, and the answer", ms: 5200, progress: (t) => lerp(0.36, 0.6, range(t, [0, 4600])) },
  { text: "Repeats the attack on every fix", ms: 9600, progress: (t) => lerp(0.6, 0.999, range(t, [0, 8000])) },
];
const paintSafety: HalfProps["paint"] = (_, canvas) => {
  const c = canvas.getContext("2d")!;
  const scene = createSafetyPainter(c);
  return sized(canvas, c, (p, _now, w, h) => scene.draw(p, w, h));
};

export function Hero({ reduced, onOpen }: { reduced: boolean; onOpen: (p: Product) => void }) {
  return (
    <div className="hero">
      <h1 className="sr-only">CTXbuddy, DevBuddy and SafeBuddy</h1>
      <Half
        className="half-ctx"
        name="CTXbuddy"
        title="Your AI reads only the code it needs"
        abilities={CTX}
        still={STILL}
        reduced={reduced}
        paint={paintWall}
        actions={
          <>
            <button type="button" className="btn" onClick={() => onOpen("ctx")}>
              Try CTXbuddy
            </button>
            <a className="btn-quiet" href="#ctxbuddy-story">
              See how it works
            </a>
          </>
        }
      >
        It picks the right code for each request, so Claude Code, Cursor and other AI tools use fewer tokens.
      </Half>
      <Half
        className="half-dev"
        name="DevBuddy"
        title="Find what slows your app, and prove the fix"
        abilities={DEV}
        still={1}
        reduced={reduced}
        paint={paintProof}
        actions={
          <>
            <button type="button" className="btn-devbuddy" onClick={() => onOpen("devbuddy")}>
              Open DevBuddy
            </button>
            <a className="btn-quiet" href="#devbuddy-story">
              See how it works
            </a>
          </>
        }
      >
        It tests your app on your own computer, shows your AI the slow line, and checks the fix before you merge it.
      </Half>
      <Half
        className="half-safe"
        name="SafeBuddy"
        title="Find who can get in, and prove the fix"
        abilities={SAFE}
        still={0.5}
        reduced={reduced}
        paint={paintSafety}
        actions={
          <>
            <button type="button" className="btn" onClick={() => onOpen("safebuddy")}>
              Open SafeBuddy
            </button>
            <a className="btn-quiet" href="#safebuddy-story">
              See how it works
            </a>
          </>
        }
      >
        It attacks a copy of your app on your own computer, shows your AI the request that got in, and attacks the fix too.
      </Half>
    </div>
  );
}
