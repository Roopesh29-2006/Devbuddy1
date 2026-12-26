import { useEffect, useRef, useState, type RefObject } from "react";

export const clamp = (v: number) => Math.min(1, Math.max(0, v));
export const range = (v: number, [a, b]: readonly [number, number]) => clamp((v - a) / (b - a));
export const inOut = (t: number) => t * t * (3 - 2 * t);
export const lerp = (a: number, b: number, t: number) => a + (b - a) * t;
export const n = (v: number) => v.toLocaleString("en-US");

export function usePrefersReducedMotion() {
  const query = "(prefers-reduced-motion: reduce)";
  const [reduced, setReduced] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const m = window.matchMedia(query);
    const on = () => setReduced(m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  }, []);
  return reduced;
}

/** True while the element is on screen, or from the first time it is when `once` is set. */
export function useOnScreen<T extends Element>(once = false, threshold = 0.25): [RefObject<T | null>, boolean] {
  const ref = useRef<T>(null);
  const [on, setOn] = useState(false);
  useEffect(() => {
    const io = new IntersectionObserver(
      ([e]) => {
        setOn(e.isIntersecting);
        if (once && e.isIntersecting) io.disconnect();
      },
      { threshold }
    );
    io.observe(ref.current!);
    return () => io.disconnect();
  }, [once, threshold]);
  return [ref, on];
}

/** A number that runs to its new value whenever `value` changes. */
export function Roll({ value, delay = 0, ms = 900 }: { value: number; delay?: number; ms?: number }) {
  const reduced = usePrefersReducedMotion();
  const [shown, setShown] = useState(value);
  const at = useRef(value);
  useEffect(() => {
    const from = at.current;
    if (from === value) return;
    let raf = 0;
    const start = performance.now() + (reduced ? 0 : delay);
    const tick = (now: number) => {
      const t = reduced ? 1 : clamp((now - start) / ms);
      at.current = Math.round(lerp(from, value, 1 - (1 - t) ** 3));
      setShown(at.current);
      if (t < 1) raf = requestAnimationFrame(tick);
    };
    raf = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(raf);
  }, [value, delay, ms, reduced]);
  return <>{n(shown)}</>;
}
