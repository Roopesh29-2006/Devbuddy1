"""python -m unittest discover benchmark"""
import json
import pathlib
import unittest

import score

CASES = {c["id"]: c for c in json.loads((pathlib.Path(__file__).parent / "cases.json").read_text(encoding="utf-8"))}
INSIDE = "Inside the requests (5 of 20 traced): about 52 database calls each."


def check(case, *findings, verdict="DEGRADED", inside=INSIDE):
    found = [{"kind": k, "text": t} for k, t in findings]
    return score.judge(CASES[case], {"inside": inside, "findings": found, "verdict": verdict})[0]


def fix(case, result, **more):
    return score.judge(CASES[case], {"result": result, **more})[0]


class ScoreTest(unittest.TestCase):
    def test_a_cause_needs_the_right_kind_and_place(self):
        self.assertEqual(score.RIGHT, check("flask-repeated-calls", ("MANY_DB_CALLS", "made in `cart_lines` (app.py line 37)")))
        self.assertEqual(score.WRONG, check("flask-repeated-calls", ("MANY_DB_CALLS", "couldn't find the line")))
        self.assertEqual(score.WRONG, check("flask-repeated-calls", ("POOL_WAIT", "`cart_lines`")))
        self.assertEqual(score.NO_ANSWER, check("flask-repeated-calls"))
        self.assertEqual(score.RIGHT, check("django-pool-wait", ("MANY_DB_CALLS", ""), ("POOL_WAIT", "")))

    def test_a_healthy_page_gets_no_blame(self):
        self.assertEqual(score.RIGHT, check("flask-healthy", verdict="HEALTHY"))
        self.assertEqual(score.WRONG, check("flask-healthy", verdict="DEGRADED"))
        self.assertEqual(score.WRONG, check("flask-healthy", ("UNEXPLAINED_TIME", ""), verdict="HEALTHY"))

    def test_a_calculation_is_not_the_database(self):
        self.assertEqual(score.RIGHT, check("flask-calculation"))
        self.assertEqual(score.RIGHT, check("flask-calculation", ("UNEXPLAINED_TIME", "")))
        for kind in score.DATABASE_CAUSES:
            self.assertEqual(score.WRONG, check("flask-calculation", (kind, "")))

    def test_silence_is_never_right(self):
        for case in ("flask-healthy", "flask-calculation", "flask-repeated-calls"):
            self.assertEqual(score.NO_ANSWER, check(case, verdict="HEALTHY", inside="Timing only: no tracing."))
            self.assertEqual(score.NO_ANSWER, score.judge(CASES[case], {"error": "failed"})[0])
        self.assertEqual(score.NO_ANSWER, fix("go-good", "NOT RUN", why="x"))
        self.assertEqual(score.NO_ANSWER, fix("go-good", "NOT COMPARED"))

    def test_verdicts(self):
        self.assertEqual(score.RIGHT, fix("go-wrong", "BROKE SOMETHING"))
        self.assertEqual(score.WRONG, fix("go-wrong", "PROVEN"))
        self.assertEqual(score.WRONG, fix("go-good", "IMPROVED"))
        self.assertEqual(score.SETUP, score.judge(CASES["go-good"], {"setup": "the shop didn't start"})[0])

    def test_fewer_calls_alone_are_no_improvement(self):
        for case in ("flask-no-faster", "django-no-faster"):
            self.assertEqual(score.RIGHT, fix(case, "NO REAL CHANGE"))
            self.assertEqual(score.RIGHT, fix(case, "WORSE"))
            for bad in ("PROVEN", "IMPROVED", "BROKE SOMETHING"):
                self.assertEqual(score.WRONG, fix(case, bad))
        rows = [{"id": c, "part": "fix", "about": "", "expect": CASES[c]["expect"], "outcome": score.WRONG, "said": s}
                for c, s in (("flask-no-faster", "IMPROVED"), ("django-no-faster", "PROVEN"), ("go-none", "NO REAL CHANGE"), ("go-wrong", "PROVEN"))]
        t = score.totals(rows)
        self.assertEqual((2, 3), (t["notFasterPraised"], t["notFaster"]))
        self.assertEqual((2, 4), (t["badFixProven"], t["badFixes"]))
        self.assertIn("called PROVEN or IMPROVED: 2 of 3", score.report(rows, {}))
        self.assertIn("NO REAL CHANGE or WORSE", score.report(rows, {}))

    def test_totals(self):
        def row(case, answer):
            c = CASES[case]
            outcome, said = score.judge(c, answer)
            return {"id": case, "part": c["part"], "about": c["about"], "expect": c["expect"], "outcome": outcome, "said": said}
        rows = [row("go-wrong", {"result": "PROVEN"}), row("go-wrong", {"result": "BROKE SOMETHING"}), row("go-good", {"result": "PROVEN"}),
                row("go-good", {"result": "PROVEN"}), row("go-none", {"setup": "x"})]
        t = score.totals(rows)
        self.assertEqual((1, 2), (t["badFixProven"], t["badFixes"]))
        self.assertEqual({"cases": 2, "agree": 1}, t["same"])
        self.assertEqual(1, t["fix"]["setupFailed"])
        self.assertIn("Bad fixes called PROVEN: 1 of 2", score.report(rows, {}))

    def test_the_cases(self):
        self.assertEqual(22, len(CASES))


if __name__ == "__main__":
    unittest.main()
