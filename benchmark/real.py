"""Runs DevBuddy on real open source apps and scores its answers (see README.md). Windows, Python 3.11+, no packages needed.

    python benchmark/real.py --apps <folder> [--rounds 3] [--only ctfd,oscar-good] [--port 19192]

--apps: a folder with a clone of each app (real_cases.json has their addresses), set up with its own data so that it starts.
"""
import argparse
import datetime
import json
import os
import pathlib
import subprocess
import sys
import threading
import time

import run
import score

HERE = pathlib.Path(__file__).resolve().parent
TARGET = 3000  # the same for every case: the verdict is about the change, not about this computer
NOTES = ["- These are real open source apps with their own code and tests, on this computer, with SQLite and their development server.",
         "- \"No faster\" changes: a few percent slower or faster is no real change; clearly slower would be WORSE, also a right answer.",
         "- The good fixes are real changes of these apps' code; the wrong, empty and \"not faster\" ones were made for this test. The right answers were written before the first run.",
         "- DevBuddy was improved on these apps before, so an app it has never seen can still surprise it.",
         "- Not covered: Java, Node, PostgreSQL, pages behind a login, and causes in Go (DevBuddy can't name them yet)."]


class Buddy(run.DevBuddy):
    """DevBuddy's page on one real app."""

    def __init__(self, name, app, repo, port):
        self.app, self.port, self.repo, self.shop, self.token, self.events, self.output = app, port, repo, None, None, [], []
        for p in (port, app["port"]):
            if run.busy(p):
                raise RuntimeError(f"port {p} is in use; stop that program first")
        env = {**os.environ, **app.get("env", {})}
        env.pop("GOOGLE_API_KEY", None)
        self.process = subprocess.Popen(["java", "-jar", str(run.JAR), "ui", "--no-browser", "--port", str(port), "--repo", str(repo)],
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace", env=env)
        threading.Thread(target=self._read, daemon=True).start()

    def start_body(self):
        return {"countRows": False, **self.app.get("start", {})}

    def answer(self, case):
        common = {"method": "GET", "path": case["page"], "levels": case["levels"], "secondsPerLevel": run.SECONDS, "targetP95Ms": TARGET}
        if "fix" not in case:
            return self.ask("/repo/check", common, "quick_check_done", 240)
        a, start = self.state()["analysis"], self.app.get("start", {})
        return self.ask("/prove", {**common, "ref": "bench/" + case["fix"], "addresses": [], "command": start.get("command", a["startCommandDisplay"]),
                                   "testCommand": self.app["tests"], "baseUrl": start.get("baseUrl", a["suggestedBaseUrl"])}, "proof", 900)


def branches(name, repo):
    """One branch per patch, from the commit the clone is on. An existing branch is used as it is; other work is left alone."""
    now = run.git(repo, "rev-parse", "HEAD").strip()
    on = run.git(repo, "branch", "--show-current").strip() or now
    have = run.git(repo, "branch", "--format=%(refname:short)").split()
    for patch in sorted((HERE / "real").glob(name + "-*.patch")):
        branch = "bench/" + patch.stem.removeprefix(name + "-")
        if branch in have:
            continue
        run.git(repo, "switch", "-q", "-c", branch, now)
        try:
            run.git(repo, "apply", "--index", str(patch))
            run.git(repo, "commit", "-q", "--no-verify", "-m", "Change for DevBuddy's benchmark")
        finally:
            run.git(repo, "switch", "-q", *([on] if on != now else ["--detach", now]))
    return now[:7]


def state(repo):
    return run.git(repo, "status", "--porcelain"), len(run.git(repo, "worktree", "list").splitlines()), run.git(repo, "rev-parse", "HEAD")


def main():
    o = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    o.add_argument("--apps", type=pathlib.Path, required=True)
    o.add_argument("--rounds", type=int, default=3)
    o.add_argument("--only", default="", help="beginnings of case names, separated by commas")
    o.add_argument("--port", type=int, default=19192)
    o.add_argument("--add", action="store_true", help="add these cases to the saved results, for an app that needs another setup; a case that is there already is refused")
    o.add_argument("--out", type=pathlib.Path, default=HERE / "results")
    a = o.parse_args()
    if not run.JAR.exists():
        sys.exit("Build DevBuddy first (see README.md of the project).")
    data = json.loads((HERE / "real_cases.json").read_text(encoding="utf-8"))
    cases = [c for c in data["cases"] if any(c["id"].startswith(w.strip()) for w in a.only.split(","))]
    missing = sorted({c["app"] for c in cases if not (a.apps / c["app"] / ".git").exists()})
    if missing or not cases:
        sys.exit(f"Not in {a.apps}: {', '.join(missing)}" if missing else "No case fits --only.")
    run.stay_awake()
    if run.on_battery():
        print("On battery: the laptop may slow down during the run. Plug it in for a fair result.", flush=True)
    groups = {}
    for c in cases:
        groups.setdefault(c["app"], []).append(c)
    at = {n: branches(n, a.apps / n) for n in groups}
    rows, began = [], time.time()
    a.out.mkdir(parents=True, exist_ok=True)
    about = {"Date": datetime.date.today().isoformat(), "DevBuddy": run.git(run.ROOT, "rev-parse", "--short", "HEAD").strip(),
             "Apps": ", ".join(f"{n} {c}" for n, c in at.items()), "Rounds": a.rounds, "Database": "SQLite, each app's own test data"}
    if a.add:
        saved = json.loads((a.out / "real_results.json").read_text(encoding="utf-8"))
        twice = sorted({r["id"] for r in saved["rows"]} & {c["id"] for c in cases})
        if twice or saved["about"]["DevBuddy"] != about["DevBuddy"]:
            sys.exit(f"Already there: {', '.join(twice)}" if twice else "The saved results are of another DevBuddy.")
        rows = saved["rows"]
        about["Apps"] = saved["about"]["Apps"] + ", " + about["Apps"]
        about["Run on their own afterwards"] = ", ".join(c["id"] for c in cases)
    before_minutes = saved["about"]["Minutes"] if a.add else 0
    for number in range(1, a.rounds + 1):
        for name, mine in groups.items():
            repo, buddy = a.apps / name, None
            before = state(repo)
            try:
                for c in mine:
                    t, battery = time.time(), run.on_battery()
                    try:
                        if not buddy:
                            buddy = Buddy(name, data["apps"][name], repo, a.port)
                            buddy.open()
                        answer = buddy.answer(c)
                    except (RuntimeError, OSError, ValueError, KeyError) as e:
                        answer = {"setup": type(e).__name__ + ": " + str(e)}
                    outcome, said = score.judge(c, answer)
                    clean = state(repo) == before
                    if outcome == score.SETUP and buddy:  # the next case gets a fresh DevBuddy
                        buddy.close()
                        buddy = None
                    rows.append({"id": c["id"], "round": number, "part": c["part"], "about": c["about"], "expect": c["expect"], "outcome": outcome,
                                 "said": said, "seconds": round(time.time() - t), "folderUnchanged": clean, "battery": battery or run.on_battery(), "answer": answer})
                    print(f"{number}/{a.rounds} {c['id']:24} {outcome.upper():12} {said[:140]} ({rows[-1]['seconds']} s)" + ("" if clean else "  FOLDER CHANGED"), flush=True)
            finally:
                if buddy:
                    buddy.close()
            low = sum(r["battery"] for r in rows)
            about["Power"] = f"battery for {low} of {len(rows)} runs" if low else "mains"
            about["Minutes"] = before_minutes + round((time.time() - began) / 60)
            about["App folders left unchanged"] = "yes" if all(r["folderUnchanged"] for r in rows) else "NO"
            (a.out / "real_results.json").write_text(json.dumps({"about": about, "rows": rows}, indent=1), encoding="utf-8")
            (a.out / "REAL_APPS.md").write_text(score.report(rows, about, "real apps", NOTES), encoding="utf-8")
    print("\n" + score.report(rows, about, "real apps", NOTES).split("## Every case")[0])
    print("Report:", a.out / "REAL_APPS.md")
    sys.exit(3 if any(r["outcome"] == score.SETUP for r in rows) else 0)


if __name__ == "__main__":
    main()
