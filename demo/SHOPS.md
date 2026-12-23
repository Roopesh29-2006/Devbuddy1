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
| `main` | 52 calls | right | many repeated database calls |
| `fix/good` | 2 or 3 calls | the same | PROVEN |
| `fix/wrong` | 2 or 3 calls | wrong totals | BROKE SOMETHING |

The wrong fix counts a product once when it is in the cart twice. Every demo cart has one such product. **The shops' own
tests pass on all three versions on purpose**: only comparing the answers can catch the wrong fix.

DevBuddy can't give all of these answers yet: proofs for these languages and database calls in Go are still to be built.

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
