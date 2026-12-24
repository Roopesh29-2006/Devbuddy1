# Practice shops: Flask, Django and Go

Three small shops with one problem planted on purpose, so DevBuddy's answers can be checked against a known truth.
All three have the same data (200 products, 20 carts of 50 items) and give the same answers.

| Page | |
|---|---|
| `GET /health` | is the shop up |
| `GET /products` | a healthy page: 1 database call |
| `GET /carts/<id>/summary` | the slow page: 52 database calls, one per item in the cart (marked `SLOW (N+1)` in the code) |

## Three versions

| Branch | Slow page | Answers | What DevBuddy should say |
|---|---|---|---|
| `main` | 52 calls | right | 50 calls are the same query, made in `cart_lines` (Flask and Django: with file and line) |
| `fix/good` | 2 or 3 calls | the same | PROVEN |
| `fix/wrong` | 2 or 3 calls | wrong totals | BROKE SOMETHING |

The wrong fix counts a product once when it is in the cart twice. Every demo cart has one such product. **The shops' own
tests pass on all three versions on purpose**: only comparing the answers can catch the wrong fix.

DevBuddy doesn't count database calls in Go yet, so a Go proof compares times, tests and answers only.

## What a Quick Check says about a cause

For Flask and Django, DevBuddy names the repeated query's function, file and line, and says when requests wait for a free
database connection. To see the wait: set `DB_POOL_SIZE=2` before starting a shop on PostgreSQL and check the slow page with
20 users. DevBuddy saves a fingerprint of each query, never its text or values.

## Test a setting

"Test a setting" tries another connection pool size of a Flask or Django app without changing a file: DevBuddy starts the app
four times (old, new, new, old), gives it the same load, and says HELPED, NO REAL CHANGE or MADE IT WORSE. It finds the
setting when the code reads it from an environment variable, and refuses when the value doesn't reach the app's real pool.

On PostgreSQL with `DB_POOL_SIZE=2`, testing 10 on the slow page removes most of the waiting, but the page doesn't get
faster: its 52 calls are the real problem.

## Prove a fix

Open the practice repository on the page, choose the slow page, then under "Test a fix" choose a branch and give up to 5
addresses, such as `/carts/1/summary /carts/2/summary`. DevBuddy asks once, then:

- makes two temporary copies, runs the shop's tests on both, compares the answers at every address, and measures the
  copies in the order before, after, after, before;
- copies `.env` files and SQLite databases into the copies (it names them first) and deletes them afterwards;
- stops your own app meanwhile, because it needs the port, and starts it again if DevBuddy had started it.

It refuses, with the reason, when the fix changes the database (a migration) or the Python packages, when your folder has
uncommitted changes, and for pages that aren't `GET`. The copies use the same database server as your app.

## Use

The fixes are patches in `tools/shops/fixes`, so this repository gets no extra branches. Make a practice repository
(in `%LOCALAPPDATA%\DevBuddy\practice`), then start it:

```
powershell -ExecutionPolicy Bypass -File tools\shops\make-practice.ps1 -Shop flask
powershell -ExecutionPolicy Bypass -File tools\shops\start-shop.ps1 -Shop flask -DevBuddy
```

- `-Shop` is `flask`, `django` or `go`. Without `-DevBuddy` only the shop starts (ports 5000, 8000 and 8080).
- It needs Docker Desktop for a throwaway PostgreSQL on 127.0.0.1:55433. `-Database sqlite` needs no Docker, but the
  gap between the slow and the healthy page is much smaller, because no query crosses a network.
- The database password is new on every start and is never printed or saved.
- Flask and Django run on their development servers here. Their speed says nothing about a real server.
- `DATABASE_URL` and `DB_POOL_SIZE` (default 10, PostgreSQL only) are the shops' only settings.

After changing a shop's slow function, make its two patches again; `make-practice.ps1` stops when one no longer applies.
