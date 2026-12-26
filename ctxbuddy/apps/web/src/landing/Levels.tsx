import { useEffect, useMemo, useState } from "react";
import { Roll, useOnScreen, usePrefersReducedMotion } from "./motion";
import run from "./run.json";

type Level = "full" | "skeleton" | "signature" | "stub";
const { levels } = run;
const LEVELS: { id: Level; name: string; use: string }[] = [
  { id: "full", name: "Full code", use: "For the function you are changing, and what it calls." },
  { id: "skeleton", name: "Main lines", use: "For a long function: its conditions, loops and results stay." },
  { id: "signature", name: "Comment and first line", use: "For a neighbour: what it does, what goes in, what comes out." },
  { id: "stub", name: "First line", use: "For something your AI only needs to know exists." },
];

interface Row {
  text: string;
  on: Set<Level>;
}

/** The full function with, for every level, which lines stay and which lines are added. */
function buildRows(): Row[] {
  const rows: Row[] = levels.full[0].toString().split("\n").map((text) => ({ text, on: new Set<Level>(["full"]) }));
  for (const level of ["skeleton", "signature", "stub"] as const) {
    let at = 0;
    for (const text of levels[level][0].toString().split("\n")) {
      const same = rows.findIndex((r, i) => i >= at && r.text === text);
      if (same >= 0) {
        rows[same].on.add(level);
        at = same + 1;
        continue;
      }
      // A line that only this level has: the closed form of the first line, or "...".
      const opening = text.replace(/ \/\* \.\.\. \*\/ \}$/, "");
      const like = rows.findIndex((r, i) => i >= at && r.on.has("full") && r.text === opening);
      if (like >= 0) at = like;
      const shared = rows.findIndex((r) => r.text === text && !r.on.has("full") && level === "stub");
      if (shared >= 0) rows[shared].on.add(level);
      else rows.splice(at, 0, { text: text.replace(/^\s+\/\/ \.\.\.$/, "    // ..."), on: new Set([level]) });
      at++;
    }
  }
  return rows;
}

export function Levels() {
  const [level, setLevel] = useState<Level>("full");
  const rows = useMemo(buildRows, []);
  const reduced = usePrefersReducedMotion();
  const [figure, seen] = useOnScreen<HTMLElement>(false, 0.5);
  const [touring, setTouring] = useState(true);
  // Shows every size once, then stays on the full code. Any click or key stops it.
  useEffect(() => {
    if (!seen || !touring || reduced) return;
    const id = window.setTimeout(() => {
      const next = (LEVELS.findIndex((l) => l.id === level) + 1) % LEVELS.length;
      setLevel(LEVELS[next].id);
      if (next === 0) setTouring(false);
    }, 2400);
    return () => window.clearTimeout(id);
  }, [seen, touring, reduced, level]);
  return (
    <section className="band levels" aria-labelledby="levels-title" onPointerDown={() => setTouring(false)} onKeyDown={() => setTouring(false)}>
      <div className="levels-text">
        <h2 id="levels-title">A function can be sent at four sizes</h2>
        <p>
          The function you change arrives in full. The code around it arrives shorter, so there is room for all of it. Pick
          a size to see what your AI gets.
        </p>
        <div role="radiogroup" aria-label="Size" className="levels-pick">
          {LEVELS.map((l) => (
            <label key={l.id} data-on={level === l.id}>
              <input type="radio" name="level" value={l.id} checked={level === l.id} onChange={() => setLevel(l.id)} />
              <span className="levels-name">{l.name}</span>
              <span className="levels-tokens">{levels[l.id][1]} tokens</span>
              <span className="levels-use">{l.use}</span>
            </label>
          ))}
        </div>
      </div>
      <figure ref={figure} className="levels-code">
        <figcaption>
          <span>
            <code>{levels.name}</code> in {levels.file}
          </span>
          <strong aria-hidden>
            <Roll value={Number(levels[level][1])} ms={450} /> tokens
          </strong>
        </figcaption>
        <pre tabIndex={0} aria-label={`${levels.name}, ${LEVELS.find((l) => l.id === level)?.name}`}>
          {rows.map((r, i) => (
            <div key={i} className="levels-row" data-on={r.on.has(level)} aria-hidden={!r.on.has(level)}>
              <div>
                {/^\s*/.exec(r.text)?.[0]}
                <span className={level === "full" || level === "skeleton" ? "mark" : "mark-pale"}>{r.text.trimStart() || " "}</span>
              </div>
            </div>
          ))}
        </pre>
      </figure>
    </section>
  );
}
