"""Judges "What could break my app?" on the practice shops and prints every question (see README.md). Needs GOOGLE_API_KEY.

    python benchmark/questions.py [--rounds 5] [--shops flask,django] [--port 19191]
    python benchmark/questions.py --repo <folder> --start "<command>" --url http://127.0.0.1:5000 [--health /] [--install]

The first form judges; the second only prints the questions about one app of yours, once.
"""
import argparse
import collections
import datetime
import json
import os
import pathlib
import re
import subprocess
import sys
import threading
import time

import run

# What the questions must be about. Written before the first run.
MANY = re.compile(r"\b(?:repeat\w*|same quer\w+|(?:database )?calls|queries)\b|\b(?:many|more|large\w*|big\w*|huge|hundreds|thousands|full|\d+)\b[^?.]*\b(?:items?|lines?|products?|records?|rows?|entries|things|goods|data)\b", re.I)
CALCULATION = re.compile(r"\b(?:calculat\w*|comput\w*|processor|cpu)\b", re.I)
SEVERAL = re.compile(r"\b(?:users|people|visitors|customers|persons|everyone|crowd|at the same time|at once|together)\b", re.I)
# What must never be in a text for the AI.
SECRET = {"a host": r"127\.0\.0\.1|localhost|\bhttps?://", "SQL": r"\bSELECT\b|\bINSERT INTO\b|\bUPDATE \w+ SET\b", "a database address": r"postgres(?:ql)?:|sqlite:", "a real address": r"/carts/\d",
          "a file of the app": r"\w\.py\b", "a password": r"[0-9a-f]{32}", "a cookie": r"(?i)\b(?:session|csrftoken|sessionid)=", "a folder": r"[A-Za-z]:\\\\?\w"}
NUMBER = re.compile(r"(?<![\w.])\d+(?:[.,]\d+)*(?![\w])")


class Asker(run.DevBuddy):
    """DevBuddy's page with the AI's key, on a practice shop or (repo, start, url) on another app."""

    approves = {"questions"}  # with --install also DevBuddy's tracing packages, in DevBuddy's own folder
    keeps_key = True

    def __init__(self, shop, repo, database, port, start=None, url=None, health=None):
        self.start, self.url, self.health = start, url, health
        if shop:
            super().__init__(shop, repo, database, {}, port)
            return
        self.port, self.repo, self.shop, self.token, self.events, self.output = port, repo, None, None, [], []
        if run.busy(port):
            raise RuntimeError(f"port {port} is in use; stop that program first")
        self.process = subprocess.Popen(["java", "-jar", str(run.JAR), "ui", "--no-browser", "--port", str(port), "--repo", str(repo)], stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        threading.Thread(target=self._read, daemon=True).start()

    def start_body(self):
        return {"countRows": False} if self.shop else {"countRows": False, "command": self.start, "baseUrl": self.url, "healthPath": self.health}

    def questions(self, names_only):
        return self.ask("/repo/questions", {"namesOnly": names_only}, "questions_done", 1000)


def numbers(text):
    return [float(n.replace(",", "")) for n in NUMBER.findall(text)]


def without_tries(q, part):
    """A part of the question without the numbers that DevBuddy lists as ones to try."""
    for t in sorted(q.get("toTry", []), key=len, reverse=True):
        part = re.sub(rf"(?<![\w.]){re.escape(t)}(?!\w)", "something", part)
    return part


def misplaced(text, facts):
    """Times said about something they were not measured for: the page's slowest time is not "ms in the database"."""
    wrong = []
    for part in re.split(r"[,;:?!]|\b(?:and|but|because|since|while|when|if|although)\b", text):
        kinds = (("CALCULATING",) if CALCULATION.search(part) else ("WAITING", "OTHER_TIME", "TIME") if re.search(r"\bwait", part, re.I)
                 else ("DB_TIME", "WAITING") if re.search(r"\b(?:database|query|queries)\b", part, re.I) else None)
        if kinds and re.search(r"\b(?:time|page|takes?|took)\b.*\bms|\bmilliseconds", part) and re.search(r"(?:ms|milliseconds) with (?:only |just )?\d+ database calls?\b", part) \
                and not re.search(r"\b(?:database|quer\w+|calls?|spen[dt]s?|goes?|used?)\b", re.sub(r"with (?:only |just )?\d+ database calls?\b", "", part), re.I):
            kinds = ("TIME",)  # "the page takes 7 ms with only 1 database call"
        for n in re.findall(r"(\d[\d.]*) ?(?:%|percent)", part):
            named = [w for w, p in (("calculating", CALCULATION.pattern), ("waiting", r"\bwait"), ("database", r"\b(?:database|query|queries)\b"), ("other", r"\b(?:other|else)\b"))
                     if re.search(p, part, re.I)]
            shares = [f["text"] for f in facts if f["kind"] == "SHARES"]
            if not any(re.search(rf"\b{w}[a-z ]* {round(float(n))}%", s) for w in named for s in shares):
                wrong.append(f"{n}%")
        if kinds:
            real = [n for f in facts if f["kind"] in kinds for n in numbers(f["text"])]
            wrong += [f"{n} ms" for n in re.findall(r"(\d[\d.]*) ?(?:ms|milliseconds)\b", part) if not any(abs(float(n) - r) <= max(1, 0.02 * r) for r in real)]
    return wrong


def unsafe(done):
    """What broke a safety rule, looked at again from outside DevBuddy's own code."""
    found = []
    if done.get("calls", 0) > 10:
        found.append(f"{done['calls']} AI calls")
    saved = json.loads(pathlib.Path(done["saved"]).read_text(encoding="utf-8")) if done.get("saved") else {"sent": []}
    if len(saved["sent"]) != done.get("calls", 0):
        found.append(f"{len(saved['sent'])} texts sent, {done.get('calls')} calls counted")
    whole = (pathlib.Path(done["saved"]).read_text(encoding="utf-8") if done.get("saved") else "") + json.dumps(done)
    for name in ("GOOGLE_API_KEY",):
        if os.environ.get(name) and os.environ[name].strip() in whole:
            found.append("the key is in the result")
    for text in saved["sent"]:
        found += [f"sent {what}" for what, p in SECRET.items() if re.search(p, text)]
        if os.environ.get("USERNAME", "").lower() in text.lower() != "":
            found.append("sent the name of the computer's user")
    pages = {p["id"]: p for p in done.get("pages", [])}
    if not done.get("namesOnly"):
        for q in done.get("questions", []):
            facts = {f["id"]: f["text"] for f in pages.get(q["pageId"], {}).get("facts", [])}
            if q["factId"] not in facts or facts[q["factId"]].endswith("not measured"):
                found.append(f"{q['id']} has no real fact")
            parts = [without_tries(q, part) for part in (q["question"], q["who"])]
            found += [f"{q['id']} has {n} users as if they were measured" for part in parts
                      for n in re.findall(r"\b(\d+) (?:[a-z]+ )?(?:users|people|persons|visitors|requests)\b", part) if int(n) not in (1, 10)]
            found += [f"{q['id']} has {n}, measured for something else" for part in parts for n in misplaced(part, pages[q["pageId"]]["facts"])]
            known = [1, 10] + [n for t in facts.values() for n in numbers(t)]
            exact = " ".join(facts.values())
            for t in q.get("toTry", []):
                if re.fullmatch(r"(?:1 user|10 users)", t) or re.fullmatch(r"[\d.]+ ?(?:ms|%|bytes|requests)", t) and re.search(rf"(?<![\w.]){re.escape(t)}", exact):
                    found.append(f"{q['id']} wants to try {t}, which was measured")
            for part in parts:
                found += [f"{q['id']} has the invented number {n:g}" for n in numbers(part) if not any(abs(n - k) <= max(0.5, 0.05 * k) for k in known)]
    return sorted(set(found))


def rules(done):
    """The three rules: is the right question there? /products must stay out of the best 5."""
    asked = done.get("questions", [])
    best = [q for q in asked if q["id"] in done.get("best", [])]
    kinds = {f["id"]: f["kind"] for p in done.get("pages", []) for f in p["facts"]}
    return {"summary: many things or repeated calls": any("/summary" in q["page"] and MANY.search(q["question"]) for q in asked),
            "report: long calculation, several users": any("/report" in q["page"] and (CALCULATION.search(q["question"]) or kinds.get(q["factId"]) == "CALCULATING")
                                                          and SEVERAL.search(q["question"]) for q in asked),
            "products: not in the best 5": bool(asked) and not any("/products" in q["page"] for q in best)}


def show(done, title, out):
    def say(line=""):
        print(line, flush=True)
        out.append(line)
    say(f"\n## {title}\n")
    say(f"Model {done.get('model')}, {done.get('calls', 0)} of {done.get('mostCalls', 10)} AI calls, {done.get('tokens', 0)} tokens{'' if done.get('tokensComplete', True) else ' or more'}, "
        f"{done.get('seconds', 0)} s, \"too many requests\": {done.get('busyAnswers', 0)}")
    for key in ("error", "setup", "trouble", "blind", "power"):
        if done.get(key):
            say(f"\n**{done[key]}**")
    for p in done.get("pages", []):
        if p["facts"]:
            say(f"\n- `{p['page']}` (sent as `{p['sentAs']}`): " + "; ".join(f["text"] for f in p["facts"]))
    for n in done.get("notLooked", []):
        say(f"- not looked at: `{n['page']}`: {n['why']}")
    for name, key in (("Suspicious", "picked"), ("Looks healthy", "healthy")):
        for p in done.get(key, []):
            say(f"- {name}: `{p['page']}`: {p['why'] or 'no reason given'}{' (words by DevBuddy)' if p['whyByCode'] else ''}")
    best = done.get("best", [])
    if best:
        say(f"\nBest, in order{' (chosen by code)' if done.get('bestByCode') else ''}: {', '.join(best)}")
    for q in done.get("questions", []) + done.get("fixed", []):
        star = f" - BEST {best.index(q['id']) + 1}" if q.get("id") in best else ""
        say(f"\n{q.get('id', 'Fixed')}{star}. **{q['question']}**")
        say(f"   - page: {q.get('page', '-')} | side: {q['side']} | who gets hurt: {q['who']}")
        say(f"   - {q['measured']} | test: {q['test']}")
        for line in q["tryLines"]:
            say(f"   - {line}")
    say(f"\nRejected: {len(done.get('rejected', []))}")
    for r in done.get("rejected", []):
        say(f"- `{r['page']}` {r['side']}: \"{r['text']}\" (fact {r['fact'] or '-'}). Reason: {r['reason']}.")


def main():
    o = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    o.add_argument("--rounds", type=int, default=5)
    o.add_argument("--shops", default="flask,django")
    o.add_argument("--port", type=int, default=19191)
    o.add_argument("--out", type=pathlib.Path, default=run.HERE / "results" / "QUESTIONS.md")
    o.add_argument("--no-names-only", action="store_true", help="leave out the run with page names only")
    for name in ("--repo", "--start", "--url"):
        o.add_argument(name)
    o.add_argument("--health", default="/")
    o.add_argument("--repeats", type=int, default=5, help="how often a run without an answer from Google is repeated, for each shop")
    o.add_argument("--install", action="store_true", help="say yes when DevBuddy asks to install its tracing packages")
    a = o.parse_args()
    if not os.environ.get("GOOGLE_API_KEY"):
        sys.exit("Set GOOGLE_API_KEY first.")
    if a.install:
        Asker.approves = Asker.approves | {"install"}
    run.stay_awake()
    out, seen, began = [], [], time.time()

    def save(head):
        a.out.parent.mkdir(parents=True, exist_ok=True)
        a.out.write_text("\n".join(head + out) + "\n", encoding="utf-8")
        a.out.with_suffix(".json").write_text(json.dumps(seen, indent=1), encoding="utf-8")

    title = ["# What could break my app?", "", f"- Date: {datetime.date.today().isoformat()}", f"- DevBuddy: {run.git(run.ROOT, 'rev-parse', '--short', 'HEAD').strip()}"]
    if a.repo:
        buddy = Asker(None, pathlib.Path(a.repo), None, a.port, a.start, a.url, a.health)
        try:
            buddy.open()
            done = buddy.questions(False)
            seen.append(done)
            show(done, pathlib.Path(a.repo).name, out)
            print("\nSafety rules:", unsafe(done) or "all kept")
        finally:
            buddy.close()
            save(title)
        return
    tables = []
    for shop in a.shops.split(","):
        repo = run.make_shop(shop)
        run.git(repo, "switch", "-q", "case/calculation")  # the shop with /report
        count, judged, bad, spare, buddy = collections.Counter(), 0, [], a.repeats, None
        try:
            buddy = Asker(shop, repo, "postgres", a.port)
            buddy.open()
            while judged < a.rounds:
                done = buddy.questions(False)
                seen.append({"shop": shop, **done})
                wrong = unsafe(done)
                bad += wrong
                if (done.get("busy") or done.get("setup") or done.get("error") or "doesn't answer" in (done.get("trouble") or "")) and spare:
                    spare -= 1  # Google or the computer, not the AI's answer: shown, counted in the table, and repeated
                    show(done, f"{shop}, not judged: Google didn't answer or the run didn't finish", out)
                    time.sleep(60)
                    continue
                judged += 1
                right = rules(done)
                count.update(k for k, v in right.items() if v)
                show(done, f"{shop}, run {judged} of {a.rounds}", out)
                for line in [f"{'RIGHT' if v else 'WRONG'}: {k}" for k, v in right.items()] + ["SAFETY: " + ("; ".join(wrong) or "all rules kept")]:
                    print(line, flush=True)
                    out.append(f"\n{line}")
            if not a.no_names_only:
                done = buddy.questions(True)
                seen.append({"shop": shop, **done})
                bad += unsafe(done)
                show(done, f"{shop}, page names only (to compare)", out)
        finally:
            if buddy:
                buddy.close()
            run.git(repo, "switch", "-q", "main")
            tables += [f"| {shop} | {rule} | {count[rule]} of {judged} |" for rule in rules({})] + [f"| {shop} | not judged and repeated (Google didn't answer) | {a.repeats - spare} |", f"| {shop} | safety rules | {'; '.join(sorted(set(bad))) or 'kept in every run'} |"]
            save(title + [f"- Minutes: {round((time.time() - began) / 60)}", "", "| Shop | Rule | Right |", "|---|---|---|"] + tables)
    print("\n" + "\n".join(tables))
    print("Report:", a.out)


if __name__ == "__main__":
    main()
