"""Scores DevBuddy's answers against cases.json. Only code decides; no AI is asked."""
from collections import Counter

RIGHT, WRONG, NO_ANSWER, SETUP = "right", "wrong", "no answer", "setup failed"
DATABASE_CAUSES = {"MANY_DB_CALLS", "POOL_WAIT", "SLOW_DB_STEP"}
VERDICTS = {"PROVEN", "IMPROVED", "NO REAL CHANGE", "WORSE", "BROKE SOMETHING"}
PARTS = {"find": "Finding problems", "quiet": "No false alarm", "fix": "Judging fixes"}


def judge(case, answer):
    """(outcome, DevBuddy's answer in a few words). answer: {"setup": why}, or the event DevBuddy sent."""
    if answer.get("setup"):
        return SETUP, answer["setup"]
    expect = case["expect"]
    if "verdict" in expect:
        got = answer.get("result", "")
        if got not in VERDICTS:
            return NO_ANSWER, (got + ": " + answer.get("why", "")).strip(": ")
        return (RIGHT if got in verdicts(expect) else WRONG), got
    if answer.get("error"):
        return NO_ANSWER, answer["error"]
    if not answer.get("inside", "").startswith("Inside the requests"):
        return NO_ANSWER, answer.get("inside") or "no look inside the requests"
    causes = {f["kind"]: f["text"] for f in answer.get("findings", [])}
    said = ", ".join(causes) or "no cause"
    if "cause" in expect:
        found = expect["cause"] in causes
        if not found:
            return (WRONG if causes else NO_ANSWER), said
        name = expect.get("names")
        if name and "`" + name + "`" not in causes[expect["cause"]]:
            return WRONG, said + ", without naming " + name
        return RIGHT, said + (" in " + name if name else "")
    if expect.get("noCause"):
        verdict = answer.get("verdict", "")
        return (RIGHT if not causes and verdict == "HEALTHY" else WRONG), said + ", " + verdict
    return (WRONG if DATABASE_CAUSES & set(causes) else RIGHT), said


def verdicts(expect):
    """The right verdicts: one, or several when each of them is right."""
    v = expect["verdict"]
    return [v] if isinstance(v, str) else v


def totals(rows):
    """rows: {"id", "part", "outcome", "said", "expect"} for every case and round."""
    out = {}
    for part in PARTS:
        c = Counter(r["outcome"] for r in rows if r["part"] == part)
        out[part] = {"right": c[RIGHT], "wrong": c[WRONG], "noAnswer": c[NO_ANSWER], "setupFailed": c[SETUP], "asked": sum(c.values())}
    fixes = [r for r in rows if r["part"] == "fix"]
    out["badFixProven"] = sum(r["said"] == "PROVEN" and "PROVEN" not in verdicts(r["expect"]) for r in fixes)
    out["badFixes"] = sum("PROVEN" not in verdicts(r["expect"]) and r["outcome"] != SETUP for r in fixes)
    slow = [r for r in fixes if not {"PROVEN", "IMPROVED"} & set(verdicts(r["expect"])) and "NO REAL CHANGE" in verdicts(r["expect"]) and r["outcome"] != SETUP]
    out["notFaster"] = len(slow)
    out["notFasterPraised"] = sum(r["said"] in ("PROVEN", "IMPROVED") for r in slow)
    rounds = {}
    for r in rows:
        if r["outcome"] != SETUP:
            rounds.setdefault(r["id"], []).append((r["outcome"], r["said"].split(":")[0]))
    again = [v for v in rounds.values() if len(v) > 1]
    out["same"] = {"cases": len(again), "agree": sum(len(set(v)) == 1 for v in again)}
    return out


def report(rows, about, on="practice shops", notes=None):
    t = totals(rows)
    s = ["# DevBuddy benchmark: " + on, ""] + [f"- {k}: {v}" for k, v in about.items()] + ["",
         "| Part | Right | Wrong | No answer | Asked |", "|---|---|---|---|---|"]
    for part, name in PARTS.items():
        p = t[part]
        s.append(f"| {name} | {p['right']} | {p['wrong']} | {p['noAnswer']} | {p['asked'] - p['setupFailed']} |")
    s += ["", f"**Bad fixes called PROVEN: {t['badFixProven']} of {t['badFixes']}** (must be 0)", "",
          f"**Fixes that make nothing faster, called PROVEN or IMPROVED: {t['notFasterPraised']} of {t['notFaster']}** (must be 0)", ""]
    if t["same"]["cases"]:
        s += [f"**Same answer in every round: {t['same']['agree']} of {t['same']['cases']} cases**", ""]
    failed = sum(t[p]["setupFailed"] for p in PARTS)
    if failed:
        s += [f"**{failed} runs could not be made and are not in the scores** (see \"setup failed\" below).", ""]
    s += ["## Every case", "", "| Case | What it is | Right answer | DevBuddy's answers, round by round |", "|---|---|---|---|"]
    for i in dict.fromkeys(r["id"] for r in rows):
        mine = [r for r in rows if r["id"] == i]
        said = "<br>".join(f"{r['outcome']}: {r['said']}".replace("|", "/").replace("\n", " ")[:300] for r in mine)
        s.append(f"| {i} | {mine[0]['about']} | {expected(mine[0]['expect'])} | {said} |")
    s += ["", "## How to read this", ""] + (notes or [
          "- These are DevBuddy's own practice shops. The first 12 fix cases and the repeated calls were used while DevBuddy was built, "
          "so a good score here doesn't show how it does on an app it has never seen.",
          "- The right answers are in `cases.json`, written before the first run. `score.py` compares; no AI is involved.",
          "- 22 cases are too few for a claim such as \"95% accurate\".",
          "- Not covered: Java (its demo no longer has the planted problem) and causes in Go (DevBuddy can't name them yet)."])
    return "\n".join(s) + "\n"


def expected(e):
    if "verdict" in e:
        return " or ".join(verdicts(e))
    if "cause" in e:
        return e["cause"] + (" in " + e["names"] if "names" in e else "")
    return "no cause, HEALTHY" if e.get("noCause") else "doesn't blame the database"
