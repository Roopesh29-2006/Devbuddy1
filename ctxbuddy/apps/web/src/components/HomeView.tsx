import { useRef } from "react";
import type { Product } from "./ProductBar";
import { StudioSections } from "./StudioSections";
import { StudioShowcase, usePrefersReducedMotion } from "./StudioShowcase";

/** First page: the 3D studio walk-through, then the product in the same studio look. */
export function HomeView({ onOpen }: { onOpen: (p: Product) => void }) {
  const scroller = useRef<HTMLDivElement>(null);
  const reduced = usePrefersReducedMotion();
  return (
    <div ref={scroller} className="relative flex-1 min-h-0 overflow-y-auto bg-[#0a0806]">
      <StudioShowcase scroller={scroller} onOpen={onOpen} />
      <StudioSections scroller={scroller} onOpen={onOpen} reduced={reduced} />
    </div>
  );
}
