# Benchmark

How often is DevBuddy right? This runs it on the practice shops (`demo/SHOPS.md`), where the right answers are known, and
scores its answers with code.

| Part | Cases | Question |
|---|---|---|
| Finding problems | 4 | Does it name the real cause? |
| No false alarm | 4 | Does it stay quiet about a healthy page, and not blame the database for a slow calculation? |
| Judging fixes | 14 | Good, wrong, useless and test-breaking fixes, and fewer database calls without any speed: is the verdict right? A bad fix called PROVEN is the worst mistake. |

Every case runs three times, which also shows how often DevBuddy says the same thing.

## Run it

Build DevBuddy first. Needs Windows, Docker Desktop, Java 21, Python 3.11+ and Go; plug the laptop in and leave it alone
meanwhile (three rounds take more than an hour).

```
python benchmark/run.py
python benchmark/run.py --rounds 1 --only flask
python benchmark/run.py --rounds 1 --database sqlite
```

- `--wait-for-power` starts when the laptop is plugged in. The laptop stays awake during a run; don't close the lid.
- SQLite needs no Docker but skips the two cases about waiting for a connection.
- The first run makes the shops in `%LOCALAPPDATA%\DevBuddy\benchmark` and installs their packages from pypi.org. After a
  change of a shop or a patch, delete that folder yourself; the benchmark never deletes it.
- It uses ports 5000, 8000, 8080, 55433 and 19190, and refuses when a program already uses the shop's or DevBuddy's port.
- No AI and no Gemini key are used.

The result is in `benchmark/results/REPORT.md`, with every answer in `results.json` (not in git: it has
folder paths of your computer).

## Real apps

```
python benchmark/real.py --apps <folder> --rounds 3
```

The same three parts on open source apps with their own code and tests: CTFd, dribdat, django-oscar, the Go RealWorld app,
bakerydemo, wger and pretalx (22 cases in `real_cases.json`, changes in `real/`). The folder needs a clone of each app under
the name in `real_cases.json`, set up by hand with its own data so that it starts. For every change the clone gets a local
branch `bench/...`; the branch it is on stays the same. An existing `bench/...` branch is used as it is: after changing a
patch, delete that branch. The result is in `results/REAL_APPS.md`.
pretalx needs Redis on port 6379 and the Go app a 64-bit gcc (`CC`). For an app that needs another setup, run the others first
(`--only`), then that app with `--add`.

## The questions of "What could break my app?"

```
python benchmark/questions.py
```

Asks 5 times on the Flask and the Django shop, and once with page names only, to compare. Needs `GOOGLE_API_KEY` and Docker.
It prints every question, also the rejected ones. Safety rules (nothing secret sent, no invented fact, at most 10 AI calls)
must be right in every run; the three question rules in at least 4 of 5: `/carts/1/summary` gets a question about many things
or repeated calls, `/report` one about its long calculation with several users, `/products` is not in the best 5. The rules
look for words, so read the questions too. A run that Google turned away is shown, not judged, and repeated.

## Rules

- The right answers are in `cases.json`. Don't change one because DevBuddy got it wrong; fix DevBuddy, or explain in the
  commit why the answer itself was wrong.
- "No answer" is counted apart and never as right. A run that could not be made (setup failed) is shown, not scored.
- `python -m unittest discover benchmark` tests the scoring.
