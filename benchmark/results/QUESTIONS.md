# What could break my app?

- Date: 2026-12-27
- DevBuddy: 9fbeee2
- Minutes: 13

| Shop | Rule | Right |
|---|---|---|
| flask | summary: many things or repeated calls | 5 of 5 |
| flask | report: long calculation, several users | 0 of 5 |
| flask | products: not in the best 5 | 5 of 5 |
| flask | not judged and repeated (Google didn't answer) | 0 |
| flask | safety rules | kept in every run |
| django | summary: many things or repeated calls | 5 of 5 |
| django | report: long calculation, several users | 0 of 5 |
| django | products: not in the best 5 | 5 of 5 |
| django | not judged and repeated (Google didn't answer) | 0 |
| django | safety rules | kept in every run |

## flask, run 1 of 5

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 4690 tokens or more, 74 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 122 ms, the slowest 5% 225 ms (from 38 requests); time with 10 users: usually 460 ms, the slowest 5% 694 ms (from 107 requests); database calls per request: 50; calls of the same query again and again in one request: 48 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 46 ms (from 20 requests); calculating, per request with 10 users: 75 ms (from 9 requests); in the database, per request with 10 users: 448 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 81 ms, the slowest 5% 106 ms (from 60 requests); time with 10 users: usually 725 ms, the slowest 5% 957 ms (from 74 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 77 ms (from 24 requests); calculating, per request with 10 users: 72 ms (from 11 requests); in the database, per request with 10 users: 119 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 525 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.9 ms, the slowest 5% 11 ms (from 607 requests); time with 10 users: usually 44 ms, the slowest 5% 57 ms (from 1123 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 4.6 ms (from 82 requests); calculating, per request with 10 users: 4.4 ms (from 113 requests); in the database, per request with 10 users: 9.3 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 31 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.8 ms, the slowest 5% 4.1 ms (from 1697 requests); time with 10 users: usually 20 ms, the slowest 5% 28 ms (from 2342 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 1.6 ms (from 186 requests); calculating, per request with 10 users: 2.4 ms (from 218 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 19 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats 48 calls of the same query again and again in one request.
- Suspicious: `GET /report`: It waits 525 ms for anything else, such as its turn or another service, with 10 users.
- Looks healthy: `GET /products`: It has only 1 database call per request and very short times.
- Looks healthy: `GET /health`: database calls per request: 0 (words by DevBuddy)

Best, in order: Q2, Q1

Q1 - BEST 2. **What happens when carts have more cart lines than now?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 48 in cart_lines (app.py line 37) | test: no test yet

Q2 - BEST 1. **What happens when 20 (to try) users open the report at the same time?**
   - page: GET /report | side: other users | who gets hurt: everyone
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 525 ms | test: Quick Check with more users

Rejected: 1
- `GET /health` healthy page: "It makes 0 database calls per request and is very fast." (fact P4.F3). Reason: it says slow or fast, and its fact is not a time.

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 2 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4779 tokens, 72 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 78 ms, the slowest 5% 137 ms (from 60 requests); time with 10 users: usually 407 ms, the slowest 5% 489 ms (from 126 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 51 ms (from 24 requests); calculating, per request with 10 users: 59 ms (from 13 requests); in the database, per request with 10 users: 349 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 3.2 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 78 ms, the slowest 5% 92 ms (from 64 requests); time with 10 users: usually 702 ms, the slowest 5% 863 ms (from 78 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 73 ms (from 23 requests); calculating, per request with 10 users: 73 ms (from 10 requests); in the database, per request with 10 users: 88 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 533 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.5 ms, the slowest 5% 12 ms (from 612 requests); time with 10 users: usually 43 ms, the slowest 5% 57 ms (from 1154 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 4.7 ms (from 90 requests); calculating, per request with 10 users: 5.3 ms (from 116 requests); in the database, per request with 10 users: 8.8 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 29 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.5 ms, the slowest 5% 3.4 ms (from 1934 requests); time with 10 users: usually 19 ms, the slowest 5% 25 ms (from 2515 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 1.4 ms (from 215 requests); calculating, per request with 10 users: 1.8 ms (from 248 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 18 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It waits 533 ms with 10 users.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the query 50 times in one request.
- Looks healthy: `GET /products`: It has only 1 database call per request.
- Looks healthy: `GET /health`: It has 0 database calls per request.

Best, in order: Q1, Q2

Q1 - BEST 1. **What happens when 20 (to try) users open GET /report at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 533 ms | test: Quick Check with more users

Q2 - BEST 2. **What happens when carts have more cart lines than 50?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening carts
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q3. **What happens when carts have more database calls than 52?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening carts
   - fact: database calls per request: 52 | test: no test yet

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 3 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5124 tokens, 65 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 87 ms, the slowest 5% 131 ms (from 53 requests); time with 10 users: usually 453 ms, the slowest 5% 552 ms (from 112 requests); database calls per request: 51; calls of the same query again and again in one request: 49 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 48 ms (from 24 requests); calculating, per request with 10 users: 56 ms (from 5 requests); in the database, per request with 10 users: 413 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 79 ms, the slowest 5% 112 ms (from 61 requests); time with 10 users: usually 717 ms, the slowest 5% 1010 ms (from 73 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 76 ms (from 24 requests); calculating, per request with 10 users: 74 ms (from 7 requests); in the database, per request with 10 users: 219 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 432 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.3 ms, the slowest 5% 10 ms (from 660 requests); time with 10 users: usually 43 ms, the slowest 5% 58 ms (from 1147 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 4.0 ms (from 110 requests); calculating, per request with 10 users: 4.5 ms (from 117 requests); in the database, per request with 10 users: 9.5 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 30 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.6 ms, the slowest 5% 3.7 ms (from 1783 requests); time with 10 users: usually 20 ms, the slowest 5% 24 ms (from 2508 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 1.4 ms (from 183 requests); calculating, per request with 10 users: 1.7 ms (from 265 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 18 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats 49 calls of the same query in one request.
- Suspicious: `GET /report`: It waits 432 ms with 10 users.
- Looks healthy: `GET /products`: It has only 1 database call.
- Looks healthy: `GET /health`: It has 0 database calls.

Best, in order: Q3, Q2, Q1

Q1 - BEST 3. **What happens when you have 51 database calls and cart_lines is called 49 times?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 51 | test: no test yet

Q2 - BEST 2. **What happens when the database takes 413 ms with 10 users?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: in the database, per request with 10 users: 413 ms | test: Test a setting with fewer database connections

Q3 - BEST 1. **What happens when 50 (to try) users open the page at the same time and the requests wait for another service?**
   - page: GET /report | side: other users | who gets hurt: every person using the page
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 432 ms | test: Quick Check with more users

Q4. **What happens when 50 (to try) users open the page at the same time and the database takes more time?**
   - page: GET /report | side: database | who gets hurt: every person using the page
   - fact: in the database, per request with 10 users: 219 ms | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 4 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4896 tokens, 75 s, "too many requests": 0

- `GET /report` (sent as `GET /report`): time with 1 user: usually 77 ms, the slowest 5% 94 ms (from 63 requests); time with 10 users: usually 717 ms, the slowest 5% 911 ms (from 75 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 73 ms (from 25 requests); calculating, per request with 10 users: not measured; in the database, per request with 10 users: not measured; waiting for anything else, such as its turn or another service, per request with 10 users: not measured; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 76 ms, the slowest 5% 111 ms (from 63 requests); time with 10 users: usually 423 ms, the slowest 5% 534 ms (from 120 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 49 ms (from 24 requests); calculating, per request with 10 users: 72 ms (from 10 requests); in the database, per request with 10 users: 380 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.1 ms, the slowest 5% 9.8 ms (from 669 requests); time with 10 users: usually 44 ms, the slowest 5% 61 ms (from 1114 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 2.6 ms (from 83 requests); calculating, per request with 10 users: 4.7 ms (from 129 requests); in the database, per request with 10 users: 9.1 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 31 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.3 ms, the slowest 5% 3.2 ms (from 2086 requests); time with 10 users: usually 19 ms, the slowest 5% 24 ms (from 2547 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 2.3 ms (from 233 requests); calculating, per request with 10 users: 2.5 ms (from 292 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 17 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: The time with 10 users is 717 milliseconds.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the same query 50 times in one request.
- Looks healthy: `GET /products`: time with 1 user: usually 7.1 ms, the slowest 5% 9.8 ms (from 669 requests) (words by DevBuddy)
- Looks healthy: `GET /health`: It has 0 database calls and takes 2.3 milliseconds with 1 user.

Best, in order: Q1, Q3, Q2

Q1 - BEST 1. **What happens when more than 10 users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: people opening the page
   - fact: time with 10 users: usually 717 ms, the slowest 5% 911 ms (from 75 requests) | test: Quick Check with more users

Q2 - BEST 3. **What happens to the calculation time when more than 1 user requests the report page?**
   - page: GET /report | side: other users | who gets hurt: people waiting for calculations
   - fact: calculating, per request with 1 user: 73 ms (from 25 requests) | test: Quick Check with more users

Q3 - BEST 2. **What happens to cart_lines when more cart lines are saved in the database than 50?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Rejected: 1
- `GET /products` healthy page: "The time with 1 user is 7.1 milliseconds with only 1 database call." (fact P3.F1). Reason: its number 7.1 milliseconds was measured for something else on this page.

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 5 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5116 tokens, 67 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 72 ms, the slowest 5% 127 ms (from 66 requests); time with 10 users: usually 404 ms, the slowest 5% 501 ms (from 128 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 46 ms (from 25 requests); calculating, per request with 10 users: 53 ms (from 15 requests); in the database, per request with 10 users: 352 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 1.3 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 79 ms, the slowest 5% 114 ms (from 61 requests); time with 10 users: usually 777 ms, the slowest 5% 977 ms (from 70 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 76 ms (from 27 requests); calculating, per request with 10 users: 78 ms (from 5 requests); in the database, per request with 10 users: 124 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 547 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.2 ms, the slowest 5% 11 ms (from 640 requests); time with 10 users: usually 47 ms, the slowest 5% 62 ms (from 1028 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 3.1 ms (from 80 requests); calculating, per request with 10 users: 6.1 ms (from 113 requests); in the database, per request with 10 users: 10 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 33 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 3.3 ms, the slowest 5% 4.8 ms (from 1451 requests); time with 10 users: usually 25 ms, the slowest 5% 34 ms (from 1957 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 3.3 ms (from 168 requests); calculating, per request with 10 users: 3.6 ms (from 192 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 22 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It waits 547 ms for anything else with 10 users.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats 50 calls of the same query in one request.
- Looks healthy: `GET /products`: It makes only 1 database call per request.
- Looks healthy: `GET /health`: It makes 0 database calls per request.

Best, in order: Q4, Q3, Q1

Q1 - BEST 3. **What happens when 20 (to try) users open the report page at the same time and wait for their turn?**
   - page: GET /report | side: other users | who gets hurt: people opening the page
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 547 ms | test: Quick Check with more users

Q2. **What happens when 20 (to try) users open the report page and the database takes more time?**
   - page: GET /report | side: database | who gets hurt: people opening the page
   - fact: in the database, per request with 10 users: 124 ms | test: Quick Check with more users

Q3 - BEST 2. **What happens when carts have more than 50 cart lines?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q4 - BEST 1. **What happens when 20 (to try) users open the page at the same time?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: people opening the cart summary
   - fact: time with 10 users: usually 404 ms, the slowest 5% 501 ms (from 128 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, page names only (to compare)

Model gemini-3.5-flash-lite, 3 of 10 AI calls, 2235 tokens, 3 s, "too many requests": 0
- Suspicious: `GET /report`: no reason given
- Looks healthy: `GET /health`: no reason given

Rejected: 1
- `GET /report` : "(the whole answer)" (fact -). Reason: it is not one JSON object.

## django, run 1 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4937 tokens, 65 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 75 ms, the slowest 5% 110 ms (from 63 requests); time with 10 users: usually 392 ms, the slowest 5% 490 ms (from 130 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 6.8 ms; calculating, per request with 1 user: 39 ms (from 28 requests); calculating, per request with 10 users: 45 ms (from 11 requests); in the database, per request with 10 users: 353 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 73 ms, the slowest 5% 100 ms (from 65 requests); time with 10 users: usually 535 ms, the slowest 5% 1497 ms (from 80 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 76 ms (from 24 requests); calculating, per request with 10 users: 67 ms (from 13 requests); in the database, per request with 10 users: 103 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 488 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 3.7 ms, the slowest 5% 5.2 ms (from 1282 requests); time with 10 users: usually 19 ms, the slowest 5% 54 ms (from 2219 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.5 ms (from 148 requests); calculating, per request with 10 users: 2.6 ms (from 207 requests); in the database, per request with 10 users: 6.0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 14 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.9 ms, the slowest 5% 1.9 ms (from 4784 requests); time with 10 users: usually 6.8 ms, the slowest 5% 33 ms (from 5339 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.3 ms (from 477 requests); calculating, per request with 10 users: 1.1 ms (from 509 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 8.3 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It waits 488 ms for other things when 10 users open it.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the same query 50 times in one request.
- Looks healthy: `GET /products`: It makes only 1 database call.
- Looks healthy: `GET /health`: It makes 0 database calls.

Best, in order: Q2, Q3, Q1

Q1 - BEST 3. **What happens when 20 (to try) users open the page at the same time and the waiting for anything else, such as its turn or another service, per request with 10 users grows?**
   - page: GET /report | side: other users | who gets hurt: every user
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 488 ms | test: Quick Check with more users

Q2 - BEST 1. **What happens when you have 50 cart lines in the cart instead of the current amount?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q3 - BEST 2. **What happens when you have 52 database calls or more?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 52 | test: Test a setting with fewer database connections

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 2 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4759 tokens, 67 s, "too many requests": 0

- `GET /report` (sent as `GET /report`): time with 1 user: usually 71 ms, the slowest 5% 94 ms (from 69 requests); time with 10 users: usually 642 ms, the slowest 5% 1412 ms (from 78 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 69 ms (from 26 requests); calculating, per request with 10 users: 85 ms (from 7 requests); in the database, per request with 10 users: 111 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 495 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 73 ms, the slowest 5% 100 ms (from 66 requests); time with 10 users: usually 413 ms, the slowest 5% 484 ms (from 125 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 31 ms (from 26 requests); calculating, per request with 10 users: 67 ms (from 7 requests); in the database, per request with 10 users: 381 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 3.0 ms, the slowest 5% 4.5 ms (from 1558 requests); time with 10 users: usually 19 ms, the slowest 5% 55 ms (from 2208 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.3 ms (from 175 requests); calculating, per request with 10 users: 2.8 ms (from 204 requests); in the database, per request with 10 users: 6.1 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 14 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.7 ms, the slowest 5% 1.6 ms (from 6087 requests); time with 10 users: usually 6.1 ms, the slowest 5% 38 ms (from 5505 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.4 ms (from 586 requests); calculating, per request with 10 users: 0.8 ms (from 562 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 8.2 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats 50 database calls for cart_lines.
- Suspicious: `GET /report`: It waits 495 milliseconds for other things with 10 users.
- Looks healthy: `GET /products`: It takes only 3.0 milliseconds with 1 user and has few database calls.
- Looks healthy: `GET /health`: It makes 0 database calls and has short times.

Best, in order: Q2, Q1

Q1 - BEST 2. **What happens when a cart has more than 50 lines in it, since cart_lines repeats the same query 50 times in one request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q2 - BEST 1. **What happens when more than 10 users open the report page at the same time, causing a request to wait 495 ms?**
   - page: GET /report | side: other users | who gets hurt: every person using the page
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 495 ms | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 3 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4911 tokens, 76 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 74 ms, the slowest 5% 117 ms (from 64 requests); time with 10 users: usually 372 ms, the slowest 5% 447 ms (from 136 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 43 ms (from 25 requests); calculating, per request with 10 users: 41 ms (from 13 requests); in the database, per request with 10 users: 324 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.9 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 75 ms, the slowest 5% 92 ms (from 66 requests); time with 10 users: usually 577 ms, the slowest 5% 1736 ms (from 77 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 73 ms (from 23 requests); calculating, per request with 10 users: 77 ms (from 10 requests); in the database, per request with 10 users: 59 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 549 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 3.0 ms, the slowest 5% 4.7 ms (from 1534 requests); time with 10 users: usually 18 ms, the slowest 5% 64 ms (from 2239 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.6 ms (from 163 requests); calculating, per request with 10 users: 2.5 ms (from 227 requests); in the database, per request with 10 users: 5.7 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 14 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.9 ms, the slowest 5% 1.8 ms (from 5115 requests); time with 10 users: usually 6.5 ms, the slowest 5% 39 ms (from 5291 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.5 ms (from 511 requests); calculating, per request with 10 users: 1.0 ms (from 529 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 8.4 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It shows a long wait time with 10 users.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It shows many repeated queries in one request.
- Looks healthy: `GET /products`: It has only 1 database call per request and short times.
- Looks healthy: `GET /health`: It has 0 database calls per request and short times.

Best, in order: Q2, Q1, Q3

Q1 - BEST 2. **What happens when 20 (to try) users open the report at the same time and the page waits 549 milliseconds for its turn?**
   - page: GET /report | side: other users | who gets hurt: every person
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 549 ms | test: Quick Check with more users

Q2 - BEST 1. **What happens when you have 50 cart lines in the cart?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q3 - BEST 3. **What happens when you have 52 database calls per request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 52 | test: no test yet

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 4 of 5

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 5155 tokens or more, 75 s, "too many requests": 0

- `GET /report` (sent as `GET /report`): time with 1 user: usually 69 ms, the slowest 5% 83 ms (from 70 requests); time with 10 users: usually 550 ms, the slowest 5% 1412 ms (from 80 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 70 ms (from 26 requests); calculating, per request with 10 users: 64 ms (from 9 requests); in the database, per request with 10 users: 75 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 510 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 68 ms, the slowest 5% 109 ms (from 68 requests); time with 10 users: usually 370 ms, the slowest 5% 478 ms (from 136 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 31 ms (from 25 requests); calculating, per request with 10 users: 55 ms (from 13 requests); in the database, per request with 10 users: 352 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 2.6 ms, the slowest 5% 4.1 ms (from 1737 requests); time with 10 users: usually 17 ms, the slowest 5% 55 ms (from 2389 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.6 ms (from 194 requests); calculating, per request with 10 users: 2.6 ms (from 240 requests); in the database, per request with 10 users: 5.4 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 13 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.8 ms, the slowest 5% 1.7 ms (from 5442 requests); time with 10 users: usually 5.8 ms, the slowest 5% 35 ms (from 5902 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.4 ms (from 583 requests); calculating, per request with 10 users: 1.2 ms (from 595 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.3 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: The time with 10 users grew to 550 ms.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the same query 50 times in one request.
- Looks healthy: `GET /products`: The time with 1 user is 2.6 ms and it uses 1 database call.
- Looks healthy: `GET /health`: It uses 0 database calls and the time with 1 user is 0.8 ms.

Best, in order: Q1, Q2, Q4

Q1 - BEST 1. **What happens when 50 (to try) users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: people opening the page
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 510 ms | test: Quick Check with more users

Q2 - BEST 2. **What happens when a cart has 100 (to try) lines instead of 50, and the same query runs again and again?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people viewing the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q3. **What happens when a cart has 100 (to try) lines instead of 52, making database calls grow?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people viewing the cart summary
   - fact: database calls per request: 52 | test: no test yet

Q4 - BEST 3. **What happens when 20 (to try) users open the page at the same time, making the time in the database grow?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: people viewing the cart summary
   - fact: in the database, per request with 10 users: 352 ms | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 5 of 5

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 4747 tokens or more, 66 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 69 ms, the slowest 5% 96 ms (from 69 requests); time with 10 users: usually 365 ms, the slowest 5% 438 ms (from 138 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 38 ms (from 26 requests); calculating, per request with 10 users: 37 ms (from 11 requests); in the database, per request with 10 users: 332 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0.1 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 70 ms, the slowest 5% 83 ms (from 70 requests); time with 10 users: usually 537 ms, the slowest 5% 1486 ms (from 81 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 69 ms (from 29 requests); calculating, per request with 10 users: 69 ms (from 13 requests); in the database, per request with 10 users: 107 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 474 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 2.7 ms, the slowest 5% 4.7 ms (from 1643 requests); time with 10 users: usually 17 ms, the slowest 5% 49 ms (from 2527 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.9 ms (from 162 requests); calculating, per request with 10 users: 2.3 ms (from 228 requests); in the database, per request with 10 users: 5.4 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 12 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.7 ms, the slowest 5% 1.6 ms (from 6027 requests); time with 10 users: usually 6.5 ms, the slowest 5% 39 ms (from 5323 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.3 ms (from 633 requests); calculating, per request with 10 users: 1.1 ms (from 531 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 8.3 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It shows waiting for anything else, such as its turn or another service, per request with 10 users taking 474 ms.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It makes 50 calls of the same query again and again in one request in cart_lines.
- Looks healthy: `GET /products`: It has 1 database call per request.
- Looks healthy: `GET /health`: It has 0 database calls per request.

Best, in order: Q1

Q1 - BEST 1. **What happens when 50 (to try) users open the report at the same time, because 10 users take 537 ms?**
   - page: GET /report | side: other users | who gets hurt: people waiting for the report
   - fact: time with 10 users: usually 537 ms, the slowest 5% 1486 ms (from 81 requests) | test: Quick Check with more users

Q2. **What happens when cart_lines has more records to check?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: every person
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, page names only (to compare)

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 3227 tokens or more, 9 s, "too many requests": 0
- Suspicious: `GET /report`: no reason given
- Suspicious: `GET /carts/<int:cart_id>/summary`: no reason given
- Looks healthy: `GET /health`: no reason given

Rejected: 2
- `GET /carts/<int:cart_id>/summary` : "(the whole answer)" (fact -). Reason: it is not one JSON object.
- `GET /carts/<int:cart_id>/summary` : "(the whole answer)" (fact -). Reason: it is not one JSON object.
