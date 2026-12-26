# DevBuddy benchmark: practice shops

- Apps: DevBuddy's own practice shops, not real apps
- Date: 2026-12-26
- DevBuddy: c510c2c
- Rounds: 3
- Database: postgres
- Power: mains
- Full speed: on
- Minutes: 68
- Shop folders left unchanged: yes

| Part | Right | Wrong | No answer | Asked |
|---|---|---|---|---|
| Finding problems | 12 | 0 | 0 | 12 |
| No false alarm | 12 | 0 | 0 | 12 |
| Judging fixes | 36 | 0 | 0 | 36 |

**Bad fixes called PROVEN: 0 of 27** (must be 0)

**Same answer in every round: 19 of 20 cases**

## Every case

| Case | What it is | Right answer | DevBuddy's answers, round by round |
|---|---|---|---|
| flask-repeated-calls | 50 repeated database calls | MANY_DB_CALLS in cart_lines | right: MANY_DB_CALLS in cart_lines<br>right: MANY_DB_CALLS in cart_lines<br>right: MANY_DB_CALLS in cart_lines |
| flask-healthy | a healthy page | no cause, HEALTHY | right: no cause, HEALTHY<br>right: no cause, HEALTHY<br>right: no cause, HEALTHY |
| flask-calculation | slow because of a calculation, not the database | doesn't blame the database | right: no cause<br>right: DB_SLOWER_UNDER_LOAD<br>right: DB_SLOWER_UNDER_LOAD |
| flask-pool-wait | 20 users share 2 database connections | POOL_WAIT | right: MANY_DB_CALLS, POOL_WAIT<br>right: MANY_DB_CALLS, POOL_WAIT<br>right: MANY_DB_CALLS, POOL_WAIT |
| django-repeated-calls | 50 repeated database calls | MANY_DB_CALLS in cart_lines | right: MANY_DB_CALLS in cart_lines<br>right: MANY_DB_CALLS in cart_lines<br>right: MANY_DB_CALLS in cart_lines |
| django-healthy | a healthy page | no cause, HEALTHY | right: no cause, HEALTHY<br>right: no cause, HEALTHY<br>right: no cause, HEALTHY |
| django-calculation | slow because of a calculation, not the database | doesn't blame the database | right: no cause<br>right: no cause<br>right: no cause |
| django-pool-wait | 20 users share 2 database connections | POOL_WAIT | right: MANY_DB_CALLS, POOL_WAIT<br>right: MANY_DB_CALLS, POOL_WAIT<br>right: MANY_DB_CALLS, POOL_WAIT |
| flask-good | a good fix | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| flask-wrong | fast, but wrong totals | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| flask-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| flask-breaks-test | breaks one of the shop's tests | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| django-good | a good fix | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| django-wrong | fast, but wrong totals | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| django-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| django-breaks-test | breaks one of the shop's tests | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| go-good | a good fix | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| go-wrong | fast, but wrong totals | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| go-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| go-breaks-test | breaks one of the shop's tests | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |

## How to read this

- These are DevBuddy's own practice shops. The 12 fix cases and the repeated calls were used while DevBuddy was built, so a good score here doesn't show how it does on an app it has never seen.
- The right answers are in `cases.json`, written before the first run. `score.py` compares; no AI is involved.
- 20 cases are too few for a claim such as "95% accurate".
- Not covered: Java (its demo no longer has the planted problem) and causes in Go (DevBuddy can't name them yet).
