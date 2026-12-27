import { useEffect, useRef, useState } from "react";
import type { Product } from "../components/ProductBar";
import { CodeWall } from "./CodeWall";
import { Hero } from "./Hero";
import { Levels } from "./Levels";
import { n, Roll, useOnScreen, usePrefersReducedMotion } from "./motion";
import { ProofScene } from "./ProofScene";
import { Safety } from "./Safety";
import "./landing.css";

/** benchmarks/REPORT.md, per task at a budget of 2,500 tokens: whole files, packet. */
const TASKS: [string, number, number][] = [
  ["Change how the code packet is filled", 47103, 2476],
  ["Repair the token counter's fallback", 38921, 424],
  ["Rework partial refunds", 5553, 2367],
  ["Rework repeated webhook events", 5553, 2281],
  ["Check currencies at checkout", 3919, 2370],
  ["Add a random delay to expiring locks", 3099, 1013],
  ["Allow wildcard permissions", 3074, 2129],
  ["Correct the fraud limit", 1509, 979],
  ["Correct VAT rounding on invoices", 1509, 1136],
  ["Correct the rate limiter's waiting time", 1469, 965],
];

/** benchmarks/COMPARISON.md: plain output, what CTXbuddy leaves. */
const OUTPUTS: [string, string, number, number][] = [
  ["cat server.log", "a log file", 9593, 119],
  ["npm test", "2 of 60 tests fail", 2982, 343],
  ["npm test", "all tests pass", 2465, 50],
  ["git log -15", "15 commits", 1940, 418],
  ["npx tsc --noEmit", "40 errors", 1280, 1059],
];

const LOOP = [
  { step: "Diagnose", who: "DevBuddy and SafeBuddy", text: "Test a copy of your app on your own computer, and find the slow call or the open page." },
  { step: "Compile", who: "CTXbuddy", text: "Collects the code around it into a small packet." },
  { step: "Fix", who: "Your AI agent", text: "Reads the packet and writes the change on a branch." },
  { step: "Prove", who: "DevBuddy and SafeBuddy", text: "Repeat the same load or the same attack on the old and the new code, with your tests." },
  { step: "Guard", who: "All three", text: "Put the result on the pull request, before anyone merges it." },
];

const SETUP = [
  { what: "Get CTXbuddy and build it", command: "git clone -b perf/one-product https://github.com/mukeshs464/CTXbuddy.git; cd CTXbuddy; npm install; npm run build" },
  { what: "Connect it to your project", command: 'node packages/mcp-server/dist/cli.js setup "C:\\path\\to\\your-project"' },
  { what: "Check that everything works", command: 'node packages/mcp-server/dist/cli.js doctor "C:\\path\\to\\your-project"' },
];

/** Whole amount and what is left of it. The bar shrinks and the number runs down when the table comes into view. */
function Shrink({ from, to, on, order }: { from: number; to: number; on: boolean; order: number }) {
  const delay = order * 110;
  return (
    <>
      <td>{n(from)}</td>
      <td>
        <Roll value={on ? to : from} delay={delay} />
      </td>
      <td className="results-share">
        <span className="results-bar" aria-hidden>
          <span style={{ transform: `scaleX(${on ? to / from : 1})`, transitionDelay: `${delay}ms` }} />
        </span>
        <span>{Math.round((to / from) * 100)}%</span>
      </td>
    </>
  );
}

/** The five steps, with a packet that travels from one to the next and starts again. */
function Loop() {
  const reduced = usePrefersReducedMotion();
  const [ref, seen] = useOnScreen<HTMLOListElement>();
  const [at, setAt] = useState(0);
  useEffect(() => {
    if (!seen || reduced) return;
    const id = window.setInterval(() => setAt((v) => (v + 1) % LOOP.length), 2200);
    return () => window.clearInterval(id);
  }, [seen, reduced]);
  return (
    <ol ref={ref} className="loop">
      {LOOP.map((s, i) => (
        <li key={s.step} data-on={!reduced && i === at} data-done={reduced || i < at}>
          <h3>{s.step}</h3>
          <p className="loop-who">{s.who}</p>
          <p>{s.text}</p>
        </li>
      ))}
    </ol>
  );
}

function Command({ what, command }: { what: string; command: string }) {
  const [state, setState] = useState<"idle" | "copied" | "failed">("idle");
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(command);
      setState("copied");
    } catch {
      setState("failed");
    }
    window.setTimeout(() => setState("idle"), 2500);
  };
  return (
    <li>
      <h3>{what}</h3>
      <div className="setup-command">
        <code>{command}</code>
        <button type="button" onClick={() => void copy()} aria-label={`Copy the command: ${what}`}>
          <span aria-live="polite">{state === "copied" ? "Copied" : state === "failed" ? "Select it to copy" : "Copy"}</span>
        </button>
      </div>
    </li>
  );
}

export function Landing({ onOpen }: { onOpen: (p: Product) => void }) {
  const reduced = usePrefersReducedMotion();
  const setup = useRef<HTMLElement>(null);
  const [results, resultsSeen] = useOnScreen<HTMLTableElement>(true);
  const [outputs, outputsSeen] = useOnScreen<HTMLTableElement>(true);
  const goToSetup = () => setup.current?.scrollIntoView({ behavior: reduced ? "auto" : "smooth" });

  return (
    <main className="landing">
      <Hero reduced={reduced} onOpen={onOpen} />

      <CodeWall reduced={reduced} onOpen={onOpen} onSetup={goToSetup} />

      <ProofScene reduced={reduced} onOpen={onOpen} />

      <Safety onOpen={onOpen} />

      <section className="devbuddy-band" aria-labelledby="loop-title">
        <div className="band">
          <h2 id="loop-title">How the three work together</h2>
          <Loop />
          <p className="proof">
            <span>Another test: the checkout of a Spring Boot shop with 100 users, slowest 5% of answers</span>
            <strong>
              1,082 ms before, <em>142 ms</em> after
            </strong>
            <span>All 4 tests passed, and the verdict was Proven. This is a gain in speed; it does not add to the token numbers above.</span>
          </p>
        </div>
      </section>

      <Levels />

      <section className="band results" aria-labelledby="results-title">
        <h2 id="results-title">On ten test tasks, the packet was a seventh of the code</h2>
        <div className="results-body">
          <table ref={results}>
            <caption className="sr-only">Tokens for each task: the matching files read whole, and the CTXbuddy packet</caption>
            <thead>
              <tr>
                <th scope="col">Task</th>
                <th scope="col">Whole files</th>
                <th scope="col">Packet</th>
                <th scope="col" className="results-share">
                  Share that is sent
                </th>
              </tr>
            </thead>
            <tbody>
              {TASKS.map(([task, whole, packet], i) => (
                <tr key={task}>
                  <th scope="row">{task}</th>
                  <Shrink from={whole} to={packet} on={resultsSeen} order={i} />
                </tr>
              ))}
            </tbody>
          </table>
          <div className="results-notes">
            <p>
              The packets held all 35 functions that these tasks need. The average was 1,614 tokens, against 11,171 for the
              whole files.
            </p>
            <p>
              The first two tasks are in CTXbuddy's own code. The other eight are in a sample of 12 files, and a small
              project like that saves less.
            </p>
            <p>
              Finding code is one part of a chat. In three complete tasks the agent used 8% fewer tokens in total, so expect
              less than this table for a whole chat.
            </p>
            <p className="note">
              You can repeat both tests. They are in the <code>benchmarks</code> folder of the project.
            </p>
          </div>
        </div>
      </section>

      <section className="band output" aria-labelledby="output-title">
        <div>
          <h2 id="output-title">Long command output gets shorter too</h2>
          <p>
            Tests, logs and git commands print far more than your AI needs. CTXbuddy keeps the errors and the failing tests,
            and saves the full text on your computer.
          </p>
        </div>
        <table ref={outputs}>
          <caption className="sr-only">Tokens of command output before and after CTXbuddy</caption>
          <thead>
            <tr>
              <th scope="col">Command</th>
              <th scope="col">Printed</th>
              <th scope="col">Sent</th>
              <th scope="col" className="results-share">
                Share that is sent
              </th>
            </tr>
          </thead>
          <tbody>
            {OUTPUTS.map(([command, what, before, after], i) => (
              <tr key={command + what}>
                <th scope="row">
                  <code>{command}</code>
                  <span>{what}</span>
                </th>
                <Shrink from={before} to={after} on={outputsSeen} order={i} />
              </tr>
            ))}
          </tbody>
        </table>
        <dl>
          <div>
            <dt>A smaller model for searching</dt>
            <dd>Reading and searching can go to a small model. Code is written by the model you chose for the chat.</dd>
          </div>
          <div>
            <dt>Edits that cannot break a file</dt>
            <dd>An edit is refused if the file could no longer be read as code afterwards.</dd>
          </div>
          <div>
            <dt>Renames in every file at once</dt>
            <dd>The definition, imports and uses change together, or nothing changes if a name is unclear.</dd>
          </div>
        </dl>
      </section>

      <section ref={setup} className="band setup" aria-labelledby="setup-title">
        <div>
          <h2 id="setup-title">Set it up in your project</h2>
          <p>You need Node 22. Setup changes files only inside the project you name, and you can preview it with <code>--dry-run</code>.</p>
          <button type="button" className="btn-quiet" onClick={() => onOpen("ctx")}>
            Try it here first
          </button>
        </div>
        <ol>
          {SETUP.map((s) => (
            <Command key={s.what} {...s} />
          ))}
        </ol>
      </section>
    </main>
  );
}
