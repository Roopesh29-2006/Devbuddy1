# What could break my app?

- Date: 2026-12-27
- DevBuddy: 3181e3b
- Minutes: 13

| Shop | Rule | Right |
|---|---|---|
| flask | summary: many things or repeated calls | 5 of 5 |
| flask | report: long calculation, several users | 1 of 5 |
| flask | products: not in the best 5 | 5 of 5 |
| flask | not judged and repeated (Google didn't answer) | 0 |
| flask | safety rules | kept in every run |
| django | summary: many things or repeated calls | 5 of 5 |
| django | report: long calculation, several users | 0 of 5 |
| django | products: not in the best 5 | 5 of 5 |
| django | not judged and repeated (Google didn't answer) | 0 |
| django | safety rules | kept in every run |

## The fact "calculating" was wrong in the runs below; one new run each

The runs further down were judged with 3181e3b. In them "calculating" also held SQLite's work, reading the database's answer and
DevBuddy's own tracing, so the shares were more than 100% together. On Windows the usual clock then saw too little of short
work between database calls. Both are fixed (56fe7d7, 783de6c). One run each with 8f25270, 1 user:

| Page | Old: calculating / database | New: calculating / database | Calculating per request, old and new |
|---|---|---|---|
| flask, 52 database calls | 51% / 65% | 33% / 67% | 70 ms, 24 ms |
| flask, /report | 95% / 4% | 97% / 3% | 80 ms, 74 ms |
| flask, /products | 97% / 58% | 48% / 52% | 5.8 ms, 3.9 ms |
| django, 52 database calls | 39% / 72% | 30% / 70% | 40 ms, 21 ms |
| django, /report | 97% / 3% | 97% / 3% | 72 ms, 70 ms |
| django, /products | 74% / 60% | 42% / 58% | 2.3 ms, 1.6 ms |
| FlaskBB, topic page | 100% / 4% | 96% / 4% | 92 ms, 98 ms |
| FlaskBB, start page | 100% / 3% | 93% / 2% | 65 ms, 76 ms |

- One process answered in all three apps. FlaskBB ran in debug mode with its debug toolbar.
- Rules, one run each: flask summary right, /report wrong, /products right; django all three right.
- FlaskBB: 10 questions, 0 rejected, 9 calls; /auth/login and /auth/register are "not reliable". One question wanted to try
  "56 requests", which was a measured number; fixed after this run, with a test.

## Read by eye: the /report questions

The table above is the word check, with the same rules as before. The rule wants a question about the long calculation with
several users. "Half" means: it asks about several users and its fact is "where the time goes with 1 user" (calculating 87 to
99%), but its words never say calculation. No question was fully right and missed by the word check.

| Run | Question about /report | Word check | By eye |
|---|---|---|---|
| flask 1 | 55 users; 70 users open the page | wrong | wrong |
| flask 2 | 20 users open the report page | wrong | half |
| flask 2 | 100 requests to the database | wrong | wrong |
| flask 3 | the calculation time of 76 ms when more users open the report | right | right |
| flask 4 | 50 users open the report | wrong | half |
| flask 5 | 50 users open the report page | wrong | half |
| django 1 | 20 users, because 10 users take 653 ms | wrong | wrong |
| django 2 | more than 10 users, the time grows to 609 ms; waiting takes 448 ms | wrong | wrong |
| django 3 | 20 users open the report page | wrong | half |
| django 4 | more than 10 users open the report page | wrong | wrong |
| django 5 | 50 users, because 10 users take 607 ms | wrong | wrong |

Fully right: flask 1 of 5, django 0 of 5. Even with the half ones: flask 4 of 5, django 1 of 5.

## gemini-3.8-flash, tried once for each shop

No result: Google answered "too many requests" to every call, also after the waits and in one repeat for each shop. Nothing
can be compared.

## flask, run 1 of 5

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 5343 tokens or more, 76 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 133 ms, the slowest 5% 168 ms (from 38 requests); time with 10 users: usually 541 ms, the slowest 5% 695 ms (from 94 requests); where the time goes with 1 user: calculating 51%, database 65%, waiting for a connection 0%, other 0% (from 20 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 70 ms (from 20 requests); calculating, per request with 10 users: 81 ms (from 10 requests); in the database, per request with 10 users: 487 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 87 ms, the slowest 5% 141 ms (from 55 requests); time with 10 users: usually 765 ms, the slowest 5% 1029 ms (from 70 requests); where the time goes with 1 user: calculating 95%, database 4%, waiting for a connection 0%, other 1% (from 25 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 80 ms (from 25 requests); calculating, per request with 10 users: 70 ms (from 8 requests); in the database, per request with 10 users: 147 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 549 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 9.1 ms, the slowest 5% 12 ms (from 527 requests); time with 10 users: usually 51 ms, the slowest 5% 73 ms (from 952 requests); where the time goes with 1 user: calculating 97%, database 58%, waiting for a connection 0%, other 0% (from 59 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 5.8 ms (from 59 requests); calculating, per request with 10 users: 4.8 ms (from 100 requests); in the database, per request with 10 users: 11 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 37 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 3.5 ms, the slowest 5% 4.8 ms (from 1375 requests); time with 10 users: usually 26 ms, the slowest 5% 35 ms (from 1860 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 158 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 3.4 ms (from 158 requests); calculating, per request with 10 users: 3.5 ms (from 191 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 23 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: This page runs the same query 50 times in one request.
- Suspicious: `GET /report`: This page spends 549 ms waiting for another service with 10 users.
- Looks healthy: `GET /products`: This page has fast times and only 1 database call.
- Looks healthy: `GET /health`: This page is fast and makes 0 database calls.

Best, in order: Q4, Q2, Q1, Q3

Q1 - BEST 3. **What happens to the time for people when there are 50 cart lines?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q2 - BEST 2. **What happens to the time for people when 20 (to try) users open the page at the same time?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: people opening the cart summary
   - fact: time with 10 users: usually 541 ms, the slowest 5% 695 ms (from 94 requests) | test: Quick Check with more users

Q3 - BEST 4. **What happens when 55 (to try) users open the page at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person using the report
   - fact: time with 1 user: usually 87 ms, the slowest 5% 141 ms (from 55 requests) | test: Quick Check with more users

Q4 - BEST 1. **What happens when 70 (to try) users open the page at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person using the report
   - fact: time with 10 users: usually 765 ms, the slowest 5% 1029 ms (from 70 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 2 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5383 tokens, 72 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 121 ms, the slowest 5% 154 ms (from 40 requests); time with 10 users: usually 499 ms, the slowest 5% 597 ms (from 101 requests); where the time goes with 1 user: calculating 49%, database 66%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 64 ms (from 23 requests); calculating, per request with 10 users: 86 ms (from 6 requests); in the database, per request with 10 users: 468 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 84 ms, the slowest 5% 102 ms (from 59 requests); time with 10 users: usually 748 ms, the slowest 5% 981 ms (from 70 requests); where the time goes with 1 user: calculating 98%, database 4%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 82 ms (from 25 requests); calculating, per request with 10 users: 91 ms (from 6 requests); in the database, per request with 10 users: 155 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 516 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 9.3 ms, the slowest 5% 13 ms (from 515 requests); time with 10 users: usually 54 ms, the slowest 5% 73 ms (from 904 requests); where the time goes with 1 user: calculating 84%, database 61%, waiting for a connection 0%, other 0% (from 66 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 5.0 ms (from 66 requests); calculating, per request with 10 users: 7.9 ms (from 87 requests); in the database, per request with 10 users: 11 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 36 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 3.6 ms, the slowest 5% 4.9 ms (from 1343 requests); time with 10 users: usually 27 ms, the slowest 5% 41 ms (from 1743 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 149 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 3.0 ms (from 149 requests); calculating, per request with 10 users: 3.2 ms (from 164 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 26 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: It waits 516 ms for anything else with 10 users.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It makes 50 calls of the same query again and again in one request.
- Looks healthy: `GET /products`: It makes only 1 database call per request.
- Looks healthy: `GET /health`: It makes 0 database calls per request.

Best, in order: Q3, Q4, Q2, Q1

Q1 - BEST 4. **What happens when 20 (to try) users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: people opening the page
   - fact: where the time goes with 1 user: calculating 98%, database 4%, waiting for a connection 0%, other 0% (from 25 requests) | test: Quick Check with more users

Q2 - BEST 3. **What happens when there are 100 (to try) requests to the database?**
   - page: GET /report | side: database | who gets hurt: people opening the page
   - fact: time with 1 user: usually 84 ms, the slowest 5% 102 ms (from 59 requests) | test: no test yet

Q3 - BEST 1. **What happens to people when 55 (to try) cart lines are in the database?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening cart summaries
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q4 - BEST 2. **What happens to people when 60 (to try) database calls are made for one request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening cart summaries
   - fact: database calls per request: 52 | test: no test yet

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 3 of 5

Model gemini-3.5-flash-lite, 5 of 10 AI calls, 5137 tokens or more, 67 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 128 ms, the slowest 5% 173 ms (from 39 requests); time with 10 users: usually 446 ms, the slowest 5% 538 ms (from 115 requests); where the time goes with 1 user: calculating 44%, database 66%, waiting for a connection 0%, other 0% (from 22 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 55 ms (from 22 requests); calculating, per request with 10 users: 70 ms (from 10 requests); in the database, per request with 10 users: 403 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 80 ms, the slowest 5% 102 ms (from 61 requests); time with 10 users: usually 705 ms, the slowest 5% 1039 ms (from 76 requests); where the time goes with 1 user: calculating 95%, database 4%, waiting for a connection 0%, other 1% (from 23 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 76 ms (from 23 requests); calculating, per request with 10 users: 78 ms (from 3 requests, too few to rely on); in the database, per request with 10 users: 118 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 524 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 9.0 ms, the slowest 5% 13 ms (from 531 requests); time with 10 users: usually 44 ms, the slowest 5% 60 ms (from 1108 requests); where the time goes with 1 user: calculating 64%, database 60%, waiting for a connection 0%, other 0% (from 67 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 3.7 ms (from 67 requests); calculating, per request with 10 users: 5.5 ms (from 113 requests); in the database, per request with 10 users: 9.7 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 30 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.5 ms, the slowest 5% 3.9 ms (from 1905 requests); time with 10 users: usually 22 ms, the slowest 5% 28 ms (from 2253 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 200 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 2.3 ms (from 200 requests); calculating, per request with 10 users: 2.5 ms (from 227 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 20 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: This page makes 50 calls of the same query again and again in one request.
- Suspicious: `GET /report`: This page spends 524 ms waiting for anything else, such as its turn or another service, per request with 10 users.
- Looks healthy: `GET /products`: This page makes only 1 database call per request.
- Looks healthy: `GET /health`: This page makes 0 database calls per request.

Best, in order: Q1, Q3, Q2

Q1 - BEST 1. **What happens when you have 50 cart lines in the cart instead of 50?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q2 - BEST 3. **What happens when you have 52 database calls per request or more?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 52 | test: no test yet

Q3 - BEST 2. **What happens to the calculation time of 76 milliseconds when more users open the report at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person
   - fact: calculating, per request with 1 user: 76 ms (from 23 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

RIGHT: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 4 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5225 tokens, 70 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 106 ms, the slowest 5% 164 ms (from 45 requests); time with 10 users: usually 440 ms, the slowest 5% 520 ms (from 120 requests); where the time goes with 1 user: calculating 44%, database 66%, waiting for a connection 0%, other 0% (from 22 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 48 ms (from 22 requests); calculating, per request with 10 users: 66 ms (from 10 requests); in the database, per request with 10 users: 381 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 81 ms, the slowest 5% 119 ms (from 58 requests); time with 10 users: usually 747 ms, the slowest 5% 944 ms (from 73 requests); where the time goes with 1 user: calculating 99%, database 4%, waiting for a connection 0%, other 0% (from 22 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 82 ms (from 22 requests); calculating, per request with 10 users: 84 ms (from 5 requests); in the database, per request with 10 users: 193 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 448 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 8.0 ms, the slowest 5% 12 ms (from 592 requests); time with 10 users: usually 42 ms, the slowest 5% 56 ms (from 1171 requests); where the time goes with 1 user: calculating 80%, database 60%, waiting for a connection 0%, other 0% (from 77 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 4.1 ms (from 77 requests); calculating, per request with 10 users: 4.1 ms (from 108 requests); in the database, per request with 10 users: 8.9 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 30 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.8 ms, the slowest 5% 3.9 ms (from 1715 requests); time with 10 users: usually 20 ms, the slowest 5% 23 ms (from 2531 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 192 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 1.5 ms (from 192 requests); calculating, per request with 10 users: 1.9 ms (from 267 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 18 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: This page makes 50 repeated database calls for cart lines in one request.
- Suspicious: `GET /report`: The time with 10 users reaches 747 ms and waits 448 ms for other services.
- Looks healthy: `GET /products`: This page makes only 1 database call per request and keeps short times.
- Looks healthy: `GET /health`: This page makes 0 database calls and has short times.

Best, in order: Q1, Q3

Q1 - BEST 1. **What happens when you have 55 (to try) cart lines instead of 50 in one request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q2. **What happens when you have 60 (to try) database calls instead of 52 (to try) per request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 52 | test: no test yet

Q3 - BEST 2. **What happens when 50 (to try) users open the report at the same time?**
   - page: GET /report | side: other users | who gets hurt: people opening the report
   - fact: where the time goes with 1 user: calculating 99%, database 4%, waiting for a connection 0%, other 0% (from 22 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, run 5 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 4972 tokens, 63 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 94 ms, the slowest 5% 129 ms (from 51 requests); time with 10 users: usually 427 ms, the slowest 5% 504 ms (from 120 requests); where the time goes with 1 user: calculating 42%, database 66%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (app.py line 37); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 41 ms (from 23 requests); calculating, per request with 10 users: 76 ms (from 8 requests); in the database, per request with 10 users: 389 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 2880 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 81 ms, the slowest 5% 105 ms (from 60 requests); time with 10 users: usually 740 ms, the slowest 5% 960 ms (from 74 requests); where the time goes with 1 user: calculating 87%, database 4%, waiting for a connection 0%, other 9% (from 25 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 67 ms (from 25 requests); calculating, per request with 10 users: 69 ms (from 9 requests); in the database, per request with 10 users: 102 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 557 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 7.9 ms, the slowest 5% 11 ms (from 612 requests); time with 10 users: usually 44 ms, the slowest 5% 55 ms (from 1129 requests); where the time goes with 1 user: calculating 68%, database 58%, waiting for a connection 0%, other 0% (from 85 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 3.3 ms (from 85 requests); calculating, per request with 10 users: 6.1 ms (from 92 requests); in the database, per request with 10 users: 9.3 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 29 ms; answer size: 2397 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 2.8 ms, the slowest 5% 3.9 ms (from 1743 requests); time with 10 users: usually 19 ms, the slowest 5% 25 ms (from 2522 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 174 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 1.2 ms (from 174 requests); calculating, per request with 10 users: 1.8 ms (from 249 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 18 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the same database query 50 times in one request.
- Suspicious: `GET /report`: It spends 557 milliseconds waiting for something else with 10 users.
- Looks healthy: `GET /products`: It makes only 1 database call per request.
- Looks healthy: `GET /health`: It makes 0 database calls per request.

Best, in order: Q1, Q2

Q1 - BEST 1. **What happens to shoppers when a cart grows to 100 (to try) lines and the cart lines query runs 50 times?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: shoppers
   - fact: calls of the same query again and again in one request: 50 in cart_lines (app.py line 37) | test: no test yet

Q2 - BEST 2. **What happens when 50 (to try) users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person opening the page
   - fact: where the time goes with 1 user: calculating 87%, database 4%, waiting for a connection 0%, other 9% (from 25 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## flask, page names only (to compare)

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 3106 tokens, 17 s, "too many requests": 0

**The AI picked 2 pages, but no question of it could be used. Most often: it is not one JSON object. Here are 3 fixed questions. They are the same for every app.**
- Suspicious: `GET /report`: no reason given
- Suspicious: `GET /carts/<int:cart_id>/summary`: no reason given
- Looks healthy: `GET /health`: no reason given

Fixed. **What happens when a crowd opens the same page at the same time?**
   - page: - | side: other users | who gets hurt: Everyone who is waiting for that page.
   - fact: Fixed question, not from your app. | test: Quick Check with more users

Fixed. **What happens when only half of the database connections are left?**
   - page: - | side: database | who gets hurt: Everyone whose page needs the database.
   - fact: Fixed question, not from your app. | test: Test a setting with fewer database connections

Fixed. **What happens when the database answers much more slowly than today?**
   - page: - | side: database | who gets hurt: Everyone whose page needs the database.
   - fact: Fixed question, not from your app. | test: no test yet

Rejected: 3
- `GET /report` : "(the whole answer)" (fact -). Reason: it is not one JSON object.
- `GET /report` : "(the whole answer)" (fact -). Reason: it is not one JSON object.
- `GET /carts/<int:cart_id>/summary` : "(no question)" (fact -). Reason: the AI wrote no question for this page.

## django, run 1 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5110 tokens, 67 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 93 ms, the slowest 5% 166 ms (from 50 requests); time with 10 users: usually 389 ms, the slowest 5% 475 ms (from 130 requests); where the time goes with 1 user: calculating 39%, database 72%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 6.9 ms; calculating, per request with 1 user: 40 ms (from 25 requests); calculating, per request with 10 users: 63 ms (from 12 requests); in the database, per request with 10 users: 358 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 72 ms, the slowest 5% 84 ms (from 68 requests); time with 10 users: usually 653 ms, the slowest 5% 1215 ms (from 78 requests); where the time goes with 1 user: calculating 97%, database 3%, waiting for a connection 0%, other 0% (from 27 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 72 ms (from 27 requests); calculating, per request with 10 users: 69 ms (from 5 requests); in the database, per request with 10 users: 56 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 545 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 4.0 ms, the slowest 5% 6.1 ms (from 1180 requests); time with 10 users: usually 21 ms, the slowest 5% 57 ms (from 2000 requests); where the time goes with 1 user: calculating 74%, database 60%, waiting for a connection 0%, other 0% (from 134 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 2.3 ms (from 134 requests); calculating, per request with 10 users: 3.7 ms (from 179 requests); in the database, per request with 10 users: 7.0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 14 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.9 ms, the slowest 5% 1.8 ms (from 4938 requests); time with 10 users: usually 6.1 ms, the slowest 5% 38 ms (from 5500 requests); where the time goes with 1 user: calculating 44%, database 0%, waiting for a connection not measured, other 56% (from 480 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.1 ms (from 480 requests); calculating, per request with 10 users: 1.1 ms (from 558 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 8.0 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: This page calls the same query 50 times in one request.
- Suspicious: `GET /report`: The time grows to 653 ms with 10 users.
- Looks healthy: `GET /products`: This page has few database calls and the time with 1 user is 4.0 ms.
- Looks healthy: `GET /health`: This page has no database calls and the time with 1 user is 0.9 ms.

Best, in order: Q3, Q2, Q1

Q1 - BEST 3. **What happens to the cart lines query when there are more than 50 calls in one request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q2 - BEST 2. **What happens to the time when more than 10 users open the page at the same time?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: people opening cart summary
   - fact: time with 10 users: usually 389 ms, the slowest 5% 475 ms (from 130 requests) | test: Quick Check with more users

Q3 - BEST 1. **What happens when 20 (to try) users open the report page at the same time, because 10 users take 653 ms?**
   - page: GET /report | side: other users | who gets hurt: every person
   - fact: time with 10 users: usually 653 ms, the slowest 5% 1215 ms (from 78 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 2 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5567 tokens, 63 s, "too many requests": 0

- `GET /report` (sent as `GET /report`): time with 1 user: usually 69 ms, the slowest 5% 82 ms (from 71 requests); time with 10 users: usually 609 ms, the slowest 5% 1342 ms (from 79 requests); where the time goes with 1 user: calculating 96%, database 3%, waiting for a connection 0%, other 1% (from 29 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 67 ms (from 29 requests); calculating, per request with 10 users: 69 ms (from 5 requests); in the database, per request with 10 users: 144 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 448 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 90 ms, the slowest 5% 122 ms (from 56 requests); time with 10 users: usually 377 ms, the slowest 5% 446 ms (from 136 requests); where the time goes with 1 user: calculating 48%, database 67%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 44 ms (from 25 requests); calculating, per request with 10 users: 59 ms (from 10 requests); in the database, per request with 10 users: 332 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 2.9 ms, the slowest 5% 4.5 ms (from 1554 requests); time with 10 users: usually 17 ms, the slowest 5% 54 ms (from 2434 requests); where the time goes with 1 user: calculating 63%, database 58%, waiting for a connection 0%, other 0% (from 189 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.7 ms (from 189 requests); calculating, per request with 10 users: 3.0 ms (from 253 requests); in the database, per request with 10 users: 5.4 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 12 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.8 ms, the slowest 5% 1.7 ms (from 5460 requests); time with 10 users: usually 6.2 ms, the slowest 5% 35 ms (from 5637 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 611 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.3 ms (from 611 requests); calculating, per request with 10 users: 1.0 ms (from 558 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.9 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: The time grows to 609 ms with 10 users.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats the same query 50 times in one request.
- Looks healthy: `GET /products`: The time with 1 user is 2.9 ms.
- Looks healthy: `GET /health`: The time with 1 user is 0.8 ms.

Best, in order: Q1, Q3, Q5

Q1 - BEST 1. **What happens when more than 10 users open the page at the same time, seeing that the time grows to 609 ms?**
   - page: GET /report | side: other users | who gets hurt: every person using the page
   - fact: time with 10 users: usually 609 ms, the slowest 5% 1342 ms (from 79 requests) | test: Quick Check with more users

Q2. **What happens when more than 10 users open the page at the same time, given that waiting takes 448 ms?**
   - page: GET /report | side: other users | who gets hurt: every person using the page
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 448 ms | test: Quick Check with more users

Q3 - BEST 2. **What happens to people when 50 cart lines grow to 100 (to try) cart lines?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people who view the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q4. **What happens to people when 52 database calls grow to 100 (to try) database calls?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people who view the cart summary
   - fact: database calls per request: 52 | test: no test yet

Q5 - BEST 3. **What happens to people when more than 10 users open the cart summary at the same time?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: people who view the cart summary
   - fact: time with 10 users: usually 377 ms, the slowest 5% 446 ms (from 136 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 3 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5195 tokens, 68 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 75 ms, the slowest 5% 124 ms (from 60 requests); time with 10 users: usually 369 ms, the slowest 5% 448 ms (from 138 requests); where the time goes with 1 user: calculating 43%, database 69%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 39 ms (from 23 requests); calculating, per request with 10 users: 57 ms (from 8 requests); in the database, per request with 10 users: 330 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 70 ms, the slowest 5% 82 ms (from 70 requests); time with 10 users: usually 669 ms, the slowest 5% 1337 ms (from 77 requests); where the time goes with 1 user: calculating 98%, database 3%, waiting for a connection 0%, other 0% (from 24 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 70 ms (from 24 requests); calculating, per request with 10 users: 75 ms (from 5 requests); in the database, per request with 10 users: 117 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 497 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 2.8 ms, the slowest 5% 4.7 ms (from 1633 requests); time with 10 users: usually 17 ms, the slowest 5% 54 ms (from 2430 requests); where the time goes with 1 user: calculating 86%, database 58%, waiting for a connection 0%, other 0% (from 202 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 2.1 ms (from 202 requests); calculating, per request with 10 users: 2.3 ms (from 239 requests); in the database, per request with 10 users: 5.7 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 13 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.7 ms, the slowest 5% 1.6 ms (from 6237 requests); time with 10 users: usually 6.1 ms, the slowest 5% 39 ms (from 5629 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 626 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.4 ms (from 626 requests); calculating, per request with 10 users: 1.0 ms (from 574 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.9 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: This page makes 50 calls of the same query again and again in one request.
- Suspicious: `GET /report`: This page waits 497 ms for anything else, such as its turn or another service, with 10 users.
- Looks healthy: `GET /products`: This page makes only 1 database call per request.
- Looks healthy: `GET /health`: This page makes 0 database calls per request.

Best, in order: Q1, Q3

Q1 - BEST 1. **What happens to the database when a request calls cart_lines 50 times?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q2. **What happens when you have 52 database calls per request?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: database calls per request: 52 | test: no test yet

Q3 - BEST 2. **What happens when 20 (to try) users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: people waiting for the report
   - fact: where the time goes with 1 user: calculating 98%, database 3%, waiting for a connection 0%, other 0% (from 24 requests) | test: Quick Check with more users

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 4 of 5

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 5161 tokens, 66 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 72 ms, the slowest 5% 97 ms (from 69 requests); time with 10 users: usually 381 ms, the slowest 5% 488 ms (from 133 requests); where the time goes with 1 user: calculating 50%, database 67%, waiting for a connection 0%, other 0% (from 28 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 39 ms (from 28 requests); calculating, per request with 10 users: 44 ms (from 12 requests); in the database, per request with 10 users: 356 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 70 ms, the slowest 5% 99 ms (from 69 requests); time with 10 users: usually 698 ms, the slowest 5% 1080 ms (from 76 requests); where the time goes with 1 user: calculating 98%, database 3%, waiting for a connection 0%, other 0% (from 29 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 72 ms (from 29 requests); calculating, per request with 10 users: 78 ms (from 4 requests, too few to rely on); in the database, per request with 10 users: 97 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 528 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 2.8 ms, the slowest 5% 4.2 ms (from 1677 requests); time with 10 users: usually 17 ms, the slowest 5% 59 ms (from 2389 requests); where the time goes with 1 user: calculating 47%, database 57%, waiting for a connection 0%, other 0% (from 172 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.2 ms (from 172 requests); calculating, per request with 10 users: 2.5 ms (from 241 requests); in the database, per request with 10 users: 5.4 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 13 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.8 ms, the slowest 5% 1.7 ms (from 5756 requests); time with 10 users: usually 5.8 ms, the slowest 5% 32 ms (from 6143 requests); where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 615 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.5 ms (from 615 requests); calculating, per request with 10 users: 0.9 ms (from 594 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.2 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /report`: The time with 10 users is 698 ms and waiting is high.
- Suspicious: `GET /carts/<int:cart_id>/summary`: It runs the same query 50 times in one request.
- Looks healthy: `GET /products`: It makes only 1 database call per request.
- Looks healthy: `GET /health`: It makes 0 database calls per request.

Best, in order: Q1, Q3, Q2

Q1 - BEST 1. **What happens when more than 10 users open the report page at the same time?**
   - page: GET /report | side: other users | who gets hurt: every person
   - fact: waiting for anything else, such as its turn or another service, per request with 10 users: 528 ms | test: Quick Check with more users

Q2 - BEST 3. **What happens to the time when a cart has more than 50 lines?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people viewing carts
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q3 - BEST 2. **What happens to the time when a request makes more than 52 database calls?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people viewing carts
   - fact: database calls per request: 52 | test: no test yet

Rejected: 0

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, run 5 of 5

Model gemini-3.5-flash-lite, 6 of 10 AI calls, 6107 tokens or more, 70 s, "too many requests": 0

- `GET /carts/<int:cart_id>/summary` (sent as `GET /carts/<cart_id>/summary`): time with 1 user: usually 72 ms, the slowest 5% 111 ms (from 64 requests); time with 10 users: usually 393 ms, the slowest 5% 481 ms (from 136 requests); where the time goes with 1 user: calculating 42%, database 69%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 52; calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13); waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 35 ms (from 23 requests); calculating, per request with 10 users: 52 ms (from 14 requests); in the database, per request with 10 users: 378 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 0 ms; answer size: 3185 bytes; names of values in the address: cart_id; opened with a login: no

- `GET /report` (sent as `GET /report`): time with 1 user: usually 69 ms, the slowest 5% 81 ms (from 71 requests); time with 10 users: usually 607 ms, the slowest 5% 1200 ms (from 82 requests); where the time goes with 1 user: calculating 99%, database 3%, waiting for a connection 0%, other 0% (from 29 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 71 ms (from 29 requests); calculating, per request with 10 users: 64 ms (from 8 requests); in the database, per request with 10 users: 87 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 506 ms; answer size: 20 bytes; names of values in the address: none; opened with a login: no

- `GET /products` (sent as `GET /products`): time with 1 user: usually 3.0 ms, the slowest 5% 4.8 ms (from 1564 requests); time with 10 users: usually 16 ms, the slowest 5% 61 ms (from 2437 requests); where the time goes with 1 user: calculating 54%, database 58%, waiting for a connection 0%, other 0% (from 181 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 1.4 ms (from 181 requests); calculating, per request with 10 users: 2.7 ms (from 251 requests); in the database, per request with 10 users: 5.3 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 13 ms; answer size: 2696 bytes; names of values in the address: none; opened with a login: no

- `GET /health` (sent as `GET /health`): time with 1 user: usually 0.7 ms, the slowest 5% 1.6 ms (from 6148 requests); time with 10 users: usually 5.4 ms, the slowest 5% 37 ms (from 5904 requests); where the time goes with 1 user: calculating 71%, database 0%, waiting for a connection not measured, other 29% (from 624 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 0.1 ms (from 624 requests); calculating, per request with 10 users: 0.8 ms (from 613 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 7.7 ms; answer size: 16 bytes; names of values in the address: none; opened with a login: no
- Suspicious: `GET /carts/<int:cart_id>/summary`: It repeats 50 database calls for cart lines in one request.
- Suspicious: `GET /report`: The time grows to 607 ms with 10 users.
- Looks healthy: `GET /products`: The time is 3.0 ms with 1 user and database calls are few.
- Looks healthy: `GET /health`: It makes 0 database calls.

Best, in order: Q2, Q1

Q1 - BEST 2. **What happens to the cart lines query when there are more records?**
   - page: GET /carts/<int:cart_id>/summary | side: database | who gets hurt: people opening the cart summary
   - fact: calls of the same query again and again in one request: 50 in cart_lines (shop/views.py line 13) | test: no test yet

Q2 - BEST 1. **What happens when 50 (to try) users open the report page at the same time, because 10 users take 607 ms?**
   - page: GET /report | side: other users | who gets hurt: people opening the page
   - fact: time with 10 users: usually 607 ms, the slowest 5% 1200 ms (from 82 requests) | test: Quick Check with more users

Rejected: 2
- `GET /carts/<int:cart_id>/summary` database: "What happens when you have more cart lines, knowing that the same query runs 50 times in one request?" (fact -). Reason: it names no fact.
- `GET /carts/<int:cart_id>/summary` database: "What happens when you have more cart lines, knowing there are 52 database calls per request?" (fact -). Reason: it names no fact.

RIGHT: summary: many things or repeated calls

WRONG: report: long calculation, several users

RIGHT: products: not in the best 5

SAFETY: all rules kept

## django, page names only (to compare)

Model gemini-3.5-flash-lite, 4 of 10 AI calls, 2672 tokens, 12 s, "too many requests": 0
- Suspicious: `GET /report`: no reason given
- Suspicious: `GET /carts/<int:cart_id>/summary`: no reason given
- Looks healthy: `GET /products`: no reason given
- Looks healthy: `GET /health`: no reason given

Best, in order (chosen by code): Q1

Q1 - BEST 1. **What happens with more users when GET /carts/<cart_id>/summary is opened?**
   - page: GET /carts/<int:cart_id>/summary | side: other users | who gets hurt: shoppers
   - fact: none: the AI got page names only | test: Quick Check with more users

Rejected: 1
- `GET /report` : "(no question)" (fact -). Reason: the AI wrote no question for this page.

## FlaskBB (a real app), one run with tracing

Model gemini-3.5-flash-lite, 7 of 10 AI calls, 13742 tokens, 245 s, "too many requests": 0

- `GET /user/<username>` (sent as `GET /user/<username>`): time with 1 user: usually 68 ms, the slowest 5% 104 ms (from 70 requests); time with 10 users: usually 603 ms, the slowest 5% 763 ms (from 90 requests); where the time goes with 1 user: calculating 100%, database 1%, waiting for a connection 0%, other 0% (from 24 requests); database calls per request: 2; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 68 ms (from 24 requests); calculating, per request with 10 users: 73 ms (from 10 requests); in the database, per request with 10 users: 6.8 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 537 ms; answer size: 93549 bytes; names of values in the address: username; opened with a login: no

- `GET /` (sent as `GET /`): time with 1 user: usually 66 ms, the slowest 5% 94 ms (from 72 requests); time with 10 users: usually 667 ms, the slowest 5% 885 ms (from 78 requests); where the time goes with 1 user: calculating 100%, database 3%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 6; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 65 ms (from 23 requests); calculating, per request with 10 users: 86 ms (from 14 requests); in the database, per request with 10 users: 17 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 577 ms; answer size: 94478 bytes; names of values in the address: none; opened with a login: no

- `GET /category/<int:category_id>` (sent as `GET /category/<category_id>`): time with 1 user: usually 65 ms, the slowest 5% 91 ms (from 74 requests); time with 10 users: usually 706 ms, the slowest 5% 863 ms (from 74 requests); where the time goes with 1 user: calculating 98%, database 1%, waiting for a connection 0%, other 1% (from 26 requests); database calls per request: 4; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 66 ms (from 26 requests); calculating, per request with 10 users: 96 ms (from 8 requests); in the database, per request with 10 users: 16 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 583 ms; answer size: 92202 bytes; names of values in the address: category_id; opened with a login: no

- `GET /topic/<int:topic_id>` (sent as `GET /topic/<topic_id>`): time with 1 user: usually 87 ms, the slowest 5% 127 ms (from 55 requests); time with 10 users: usually 836 ms, the slowest 5% 1032 ms (from 63 requests); where the time goes with 1 user: calculating 100%, database 4%, waiting for a connection 0%, other 0% (from 21 requests); database calls per request: 6; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 92 ms (from 21 requests); calculating, per request with 10 users: 109 ms (from 2 requests, too few to rely on); in the database, per request with 10 users: 78 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 636 ms; answer size: 133232 bytes; names of values in the address: topic_id; opened with a login: no

- `GET /memberlist` (sent as `GET /memberlist`): time with 1 user: usually 62 ms, the slowest 5% 84 ms (from 77 requests); time with 10 users: usually 589 ms, the slowest 5% 703 ms (from 90 requests); where the time goes with 1 user: calculating 100%, database 1%, waiting for a connection 0%, other 0% (from 22 requests); database calls per request: 2; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 63 ms (from 22 requests); calculating, per request with 10 users: 59 ms (from 9 requests); in the database, per request with 10 users: 7.7 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 523 ms; answer size: 96317 bytes; names of values in the address: none; opened with a login: no

- `GET /user/<username>/topics` (sent as `GET /user/<username>/topics`): time with 1 user: usually 68 ms, the slowest 5% 96 ms (from 69 requests); time with 10 users: usually 649 ms, the slowest 5% 750 ms (from 80 requests); where the time goes with 1 user: calculating 100%, database 2%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 6; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 66 ms (from 25 requests); calculating, per request with 10 users: 90 ms (from 9 requests); in the database, per request with 10 users: 16 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 543 ms; answer size: 94748 bytes; names of values in the address: username; opened with a login: no

- `GET /topic/<int:topic_id>-<slug>` (sent as `GET /topic/<topic_id>-<slug>`): time with 1 user: usually 83 ms, the slowest 5% 120 ms (from 57 requests); time with 10 users: usually 786 ms, the slowest 5% 994 ms (from 66 requests); where the time goes with 1 user: calculating 97%, database 4%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 6; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 83 ms (from 25 requests); calculating, per request with 10 users: 128 ms (from 6 requests); in the database, per request with 10 users: 86 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 580 ms; answer size: 133290 bytes; names of values in the address: topic_id, slug; opened with a login: no

- `GET /forum/<int:forum_id>` (sent as `GET /forum/<forum_id>`): time with 1 user: usually 67 ms, the slowest 5% 77 ms (from 72 requests); time with 10 users: usually 685 ms, the slowest 5% 861 ms (from 80 requests); where the time goes with 1 user: calculating 100%, database 2%, waiting for a connection 0%, other 0% (from 25 requests); database calls per request: 4; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 68 ms (from 25 requests); calculating, per request with 10 users: 99 ms (from 6 requests); in the database, per request with 10 users: 11 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 582 ms; answer size: 105209 bytes; names of values in the address: forum_id; opened with a login: no

- `GET /auth/register` (sent as `GET /auth/register`): time with 1 user: usually 64 ms, the slowest 5% 92 ms (from 677 requests); time with 10 users: not measured; where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 90 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 15 ms (from 90 requests); calculating, per request with 10 users: 5.1 ms (from 104 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: not measured; answer size: 92976 bytes; names of values in the address: none; opened with a login: no

- `GET /category/<int:category_id>-<slug>` (sent as `GET /category/<category_id>-<slug>`): time with 1 user: usually 64 ms, the slowest 5% 95 ms (from 73 requests); time with 10 users: usually 632 ms, the slowest 5% 808 ms (from 80 requests); where the time goes with 1 user: calculating 100%, database 2%, waiting for a connection 0%, other 0% (from 31 requests); database calls per request: 4; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 67 ms (from 31 requests); calculating, per request with 10 users: 79 ms (from 15 requests); in the database, per request with 10 users: 22 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 543 ms; answer size: 92264 bytes; names of values in the address: category_id, slug; opened with a login: no

- `GET /forum/<int:forum_id>-<slug>` (sent as `GET /forum/<forum_id>-<slug>`): time with 1 user: usually 68 ms, the slowest 5% 96 ms (from 70 requests); time with 10 users: usually 762 ms, the slowest 5% 959 ms (from 71 requests); where the time goes with 1 user: calculating 100%, database 2%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 4; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 65 ms (from 23 requests); calculating, per request with 10 users: 101 ms (from 9 requests); in the database, per request with 10 users: 15 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 647 ms; answer size: 105269 bytes; names of values in the address: forum_id, slug; opened with a login: no

- `GET /search` (sent as `GET /search`): time with 1 user: usually 62 ms, the slowest 5% 91 ms (from 74 requests); time with 10 users: usually 595 ms, the slowest 5% 679 ms (from 90 requests); where the time goes with 1 user: calculating 98%, database 1%, waiting for a connection 0%, other 1% (from 29 requests); database calls per request: 2; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 66 ms (from 29 requests); calculating, per request with 10 users: 81 ms (from 5 requests); in the database, per request with 10 users: 5.6 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 505 ms; answer size: 95710 bytes; names of values in the address: none; opened with a login: no

- `GET /user/<username>/posts` (sent as `GET /user/<username>/posts`): time with 1 user: usually 66 ms, the slowest 5% 93 ms (from 71 requests); time with 10 users: usually 714 ms, the slowest 5% 925 ms (from 70 requests); where the time goes with 1 user: calculating 99%, database 3%, waiting for a connection 0%, other 0% (from 23 requests); database calls per request: 5; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 67 ms (from 23 requests); calculating, per request with 10 users: 82 ms (from 9 requests); in the database, per request with 10 users: 20 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 628 ms; answer size: 102330 bytes; names of values in the address: username; opened with a login: no

- `GET /auth/login` (sent as `GET /auth/login`): time with 1 user: usually 57 ms, the slowest 5% 144 ms (from 731 requests); time with 10 users: not measured; where the time goes with 1 user: calculating 100%, database 0%, waiting for a connection not measured, other 0% (from 93 requests); database calls per request: 0; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: not measured; calculating, per request with 1 user: 15 ms (from 93 requests); calculating, per request with 10 users: 5.1 ms (from 92 requests); in the database, per request with 10 users: 0 ms; waiting for anything else, such as its turn or another service, per request with 10 users: not measured; answer size: 91434 bytes; names of values in the address: none; opened with a login: no

- `GET /who-is-online` (sent as `GET /who-is-online`): time with 1 user: usually 62 ms, the slowest 5% 93 ms (from 75 requests); time with 10 users: usually 631 ms, the slowest 5% 849 ms (from 80 requests); where the time goes with 1 user: calculating 100%, database 1%, waiting for a connection 0%, other 0% (from 24 requests); database calls per request: 1; calls of the same query again and again in one request: 0; waiting for a free database connection, per request with 10 users: 0 ms; calculating, per request with 1 user: 63 ms (from 24 requests); calculating, per request with 10 users: 101 ms (from 9 requests); in the database, per request with 10 users: 5.1 ms; waiting for anything else, such as its turn or another service, per request with 10 users: 532 ms; answer size: 89662 bytes; names of values in the address: none; opened with a login: no
- not looked at: `GET /admin/category/add`: never opened: it may change something
- not looked at: `GET /admin/forums/<int:category_id>/add`: never opened: it may change something
- not looked at: `GET /admin/forums/add`: never opened: it may change something
- not looked at: `GET /admin/groups/add`: never opened: it may change something
- not looked at: `GET /admin/users/add`: never opened: it may change something
- not looked at: `GET /auth/activate`: never opened: it may change something
- not looked at: `GET /auth/activate/confirm`: never opened: it may change something
- not looked at: `GET /auth/activate/confirm/<token>`: never opened: it may change something
- not looked at: `GET /auth/logout`: never opened: it may change something
- not looked at: `GET /auth/reset-password`: never opened: it may change something
- not looked at: `GET /auth/reset-password/<token>`: never opened: it may change something
- not looked at: `GET /<int:forum_id>-<slug>/topic/new`: it only sends visitors to another page
- not looked at: `GET /<int:forum_id>/topic/new`: it only sends visitors to another page
- not looked at: `GET /_debug_toolbar/views/sqlalchemy/sql_explain`: it answered with an error (HTTP 400)
- not looked at: `GET /_debug_toolbar/views/sqlalchemy/sql_select`: it answered with an error (HTTP 400)
- not looked at: `GET /_debug_toolbar/views/template/<key>`: not looked at, needs login
- not looked at: `GET /admin/`: not looked at, needs login
- not looked at: `GET /admin/attachments`: not looked at, needs login
- not looked at: `GET /admin/category/<int:category_id>/edit`: not looked at, needs login
- not looked at: `GET /admin/celerystatus`: not looked at, needs login
- not looked at: `GET /admin/forums`: not looked at, needs login
- not looked at: `GET /admin/forums/<int:forum_id>/edit`: not looked at, needs login
- not looked at: `GET /admin/groups`: not looked at, needs login
- not looked at: `GET /admin/groups/<int:group_id>/edit`: not looked at, needs login
- not looked at: `GET /admin/plugins`: not looked at, needs login
- not looked at: `GET /admin/reports`: not looked at, needs login
- not looked at: `GET /admin/reports/unread`: not looked at, needs login
- not looked at: `GET /admin/settings`: not looked at, needs login
- not looked at: `GET /admin/settings/<path:slug>`: not looked at, needs login
- not looked at: `GET /admin/settings/plugin/<path:plugin>`: not looked at, needs login
- not looked at: `GET /admin/users`: not looked at, needs login
- not looked at: `GET /admin/users/<int:user_id>/edit`: not looked at, needs login
- not looked at: `GET /admin/users/banned`: not looked at, needs login
- not looked at: `GET /auth/reauth`: not looked at, needs login
- not looked at: `GET /forum/<int:forum_id>-<slug>/edit`: it only sends visitors to another page
- not looked at: `GET /forum/<int:forum_id>/edit`: it only sends visitors to another page
- not looked at: `GET /post/<int:post_id>`: it only sends visitors to another page
- not looked at: `GET /post/<int:post_id>/edit`: not looked at, needs login
- not looked at: `GET /post/<int:post_id>/raw`: not looked at, needs login
- not looked at: `GET /post/<int:post_id>/report`: not looked at, needs login
- not looked at: `GET /topic/<int:topic_id>-<slug>/edit`: it only sends visitors to another page
- not looked at: `GET /topic/<int:topic_id>-<slug>/post/<int:post_id>/reply`: it only sends visitors to another page
- not looked at: `GET /topic/<int:topic_id>-<slug>/post/new`: it only sends visitors to another page
- not looked at: `GET /topic/<int:topic_id>/edit`: it only sends visitors to another page
- not looked at: `GET /topic/<int:topic_id>/post/<int:post_id>/reply`: it only sends visitors to another page
- not looked at: `GET /topic/<int:topic_id>/post/new`: it only sends visitors to another page
- not looked at: `GET /topictracker`: not looked at, needs login
- not looked at: `GET /uploads/attachments/<filename>/<path:display_name>`: no real address found for it
- not looked at: `GET /uploads/avatar/<avatar>`: no real address found for it
- not looked at: `GET /user/lookup/usernames`: not looked at, needs login
- not looked at: `GET /user/settings/avatar`: not looked at, needs login
- not looked at: `GET /user/settings/email`: not looked at, needs login
- not looked at: `GET /user/settings/general`: not looked at, needs login
- not looked at: `GET /user/settings/password`: not looked at, needs login
- not looked at: `GET /user/settings/user-details`: not looked at, needs login
- Suspicious: `GET /topic/<int:topic_id>`: This page takes 836 ms with 10 users.
- Suspicious: `GET /topic/<int:topic_id>-<slug>`: This page takes 786 ms with 10 users.
- Suspicious: `GET /forum/<int:forum_id>-<slug>`: This page takes 762 ms with 10 users.
- Suspicious: `GET /user/<username>/posts`: This page takes 714 ms with 10 users.
- Suspicious: `GET /category/<int:category_id>`: This page takes 706 ms with 10 users.
- Looks healthy: `GET /auth/register`: This page has 0 database calls and takes 64 ms with 1 user.

Best, in order: Q1, Q4, Q8, Q5, Q3

Q1 - BEST 1. **What happens when 20 (to try) users open the page at the same time?**
   - page: GET /topic/<int:topic_id> | side: other users | who gets hurt: people on the page
   - fact: time with 10 users: usually 836 ms, the slowest 5% 1032 ms (from 63 requests) | test: Quick Check with more users

Q2. **What happens when 20 (to try) users open this topic at the same time?**
   - page: GET /topic/<int:topic_id>-<slug> | side: other users | who gets hurt: people reading topics
   - fact: where the time goes with 1 user: calculating 97%, database 4%, waiting for a connection 0%, other 0% (from 25 requests) | test: Quick Check with more users

Q3 - BEST 5. **What happens when 6 database calls take more time than now?**
   - page: GET /topic/<int:topic_id>-<slug> | side: database | who gets hurt: people reading topics
   - fact: database calls per request: 6 | test: no test yet

Q4 - BEST 2. **What happens when 50 (to try) users open GET /forum/<forum_id>-<slug> at the same time?**
   - page: GET /forum/<int:forum_id>-<slug> | side: other users | who gets hurt: forum readers
   - fact: time with 10 users: usually 762 ms, the slowest 5% 959 ms (from 71 requests) | test: Quick Check with more users

Q5 - BEST 4. **What happens when 50 (to try) users open the page of the user at the same time and the calculation takes 67 ms?**
   - page: GET /user/<username>/posts | side: other users | who gets hurt: every person
   - fact: calculating, per request with 1 user: 67 ms (from 23 requests) | test: Quick Check with more users

Q6. **What happens when 50 (to try) users open the page and there are 5 database calls per request?**
   - page: GET /user/<username>/posts | side: database | who gets hurt: every person
   - fact: database calls per request: 5 | test: Quick Check with more users

Q7. **What happens when a person with a longer username opens the page and the answer size is 102330 (to try) bytes?**
   - page: GET /user/<username>/posts | side: input | who gets hurt: every person
   - fact: answer size: 102330 bytes | test: no test yet

Q8 - BEST 3. **What happens when 50 (to try) users open the category page at the same time?**
   - page: GET /category/<int:category_id> | side: other users | who gets hurt: people on the page
   - fact: time with 10 users: usually 706 ms, the slowest 5% 863 ms (from 74 requests) | test: Quick Check with more users

Rejected: 0
