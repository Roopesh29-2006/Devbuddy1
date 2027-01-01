# DevBuddy benchmark: real apps

- Date: 2027-01-01
- DevBuddy: 675020f
- Apps: ctfd 5f345fb, dribdat b663b19, oscar b2231ba, bakery 8736e86, wger d4ce46b, goreal de2be2a
- Rounds: 3
- Database: SQLite, each app's own test data
- Run on their own afterwards: goreal-good, goreal-wrong, goreal-none (their first 9 runs did not start, because the 64-bit C compiler that this app needs was not on the path; nothing was judged in them)
- Power: mains
- Minutes: 169
- App folders left unchanged: yes

| Part | Right | Wrong | No answer | Asked |
|---|---|---|---|---|
| Finding problems | 15 | 0 | 0 | 15 |
| No false alarm | 9 | 0 | 0 | 9 |
| Judging fixes | 39 | 0 | 0 | 39 |

**Bad fixes called PROVEN: 0 of 27** (must be 0)

**Fixes that make nothing faster, called PROVEN or IMPROVED: 0 of 15** (must be 0)

**Same answer in every round: 21 of 21 cases**

## Every case

| Case | What it is | Right answer | DevBuddy's answers, round by round |
|---|---|---|---|
| ctfd-repeated-calls | the custom fields are loaded once per user | MANY_DB_CALLS | right: MANY_DB_CALLS<br>right: MANY_DB_CALLS<br>right: MANY_DB_CALLS |
| ctfd-healthy | few calls; slower only because the test server is busy | no cause, HEALTHY | right: no cause, HEALTHY<br>right: no cause, HEALTHY<br>right: no cause, HEALTHY |
| ctfd-good | loads the custom fields once | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| ctfd-wrong | faster, but answers with fewer users | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| ctfd-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| ctfd-no-faster | far fewer database calls, but not faster | NO REAL CHANGE or WORSE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| dribdat-repeated-calls | calls for every participant | MANY_DB_CALLS | right: MANY_DB_CALLS<br>right: MANY_DB_CALLS<br>right: MANY_DB_CALLS |
| dribdat-healthy | a fast page with 2 calls | no cause, HEALTHY | right: no cause, HEALTHY<br>right: no cause, HEALTHY<br>right: no cause, HEALTHY |
| dribdat-good | sends the file in one piece, not in tiny ones | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| dribdat-wrong | faster, but leaves out projects | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| oscar-repeated-calls | calls for every product of an offer | MANY_DB_CALLS | right: MANY_DB_CALLS<br>right: MANY_DB_CALLS<br>right: MANY_DB_CALLS |
| oscar-good | loads the products with what belongs to them | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| oscar-wrong | faster, but shows fewer products | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| oscar-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| oscar-no-faster | far fewer database calls, but not faster | NO REAL CHANGE or WORSE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |
| bakery-repeated-calls | calls for every bread | MANY_DB_CALLS | right: MANY_DB_CALLS<br>right: MANY_DB_CALLS<br>right: MANY_DB_CALLS |
| wger-repeated-calls | calls for every exercise | MANY_DB_CALLS | right: MANY_DB_CALLS<br>right: MANY_DB_CALLS<br>right: MANY_DB_CALLS |
| wger-healthy | a page with 1 call | no cause, HEALTHY | right: no cause, HEALTHY<br>right: no cause, HEALTHY<br>right: no cause, HEALTHY |
| goreal-good | asks nothing about visitors who are not logged in | PROVEN | right: PROVEN<br>right: PROVEN<br>right: PROVEN |
| goreal-wrong | as fast, but a wrong answer | BROKE SOMETHING | right: BROKE SOMETHING<br>right: BROKE SOMETHING<br>right: BROKE SOMETHING |
| goreal-none | only a comment changed | NO REAL CHANGE | right: NO REAL CHANGE<br>right: NO REAL CHANGE<br>right: NO REAL CHANGE |

## How to read this

- These are real open source apps with their own code and tests, on this computer, with SQLite and their development server.
- "No faster" changes: a few percent slower or faster is no real change; clearly slower would be WORSE, also a right answer.
- The good fixes are real changes of these apps' code; the wrong, empty and "not faster" ones were made for this test. The right answers were written before the first run.
- DevBuddy was improved on these apps before, so an app it has never seen can still surprise it.
- Not covered: Java, Node, PostgreSQL, pages behind a login, and causes in Go (DevBuddy can't name them yet).
