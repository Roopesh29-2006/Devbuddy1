# QuickCart demo

A small, runnable Spring Boot 4.1.2 shop used by the angiogram (`runner angio`). By default it
needs no Docker or external database: H2 runs in memory, and the data is seeded on every start.
The `postgres` profile runs the same app against a real Postgres (see below).

- Binds to `127.0.0.1:8080` only.
- Seeds 200 products and 20 carts (ids 1-20) with `demo.items-per-cart` items each (default 50).
  The seed is fixed, so every start has the same data.
- `POST /checkout` with `{"cartId":1}` totals the cart and writes a `PurchaseOrder`. It returns
  `{"orderId","cartId","items","totalCents"}`, 404 for an unknown cart and 400 without a cartId.

## The deliberate slowness

`CheckoutService.checkout` loads every cart item by id in a loop (an N+1). The loop is marked
`ANGIO-SLOW (N+1)`, and the comment says how to fix it. One checkout makes
`items-per-cart + 3` database calls: a cart check, the id query, one query per item and the
order insert. There are no sleeps or artificial delays. The cost is the real round trips.

To change the cost, start with `--demo.items-per-cart=10` (allowed range 1-10000).

## Build and run

```
demo\quickcart-demo\mvnw.cmd -f demo\quickcart-demo\pom.xml -DskipTests package
java -jar demo\quickcart-demo\target\quickcart-demo.jar
```

To run it with the measuring agent, use `tools\angio\start-demo.ps1` (see `runner/README.md`).

## The postgres profile

In-memory H2 has no network cost, so even the N+1 stays fast. The `postgres` profile
(`application-postgres.properties`) points the app at `jdbc:postgresql://127.0.0.1:55432/quickcart`,
so every one of the checkout's database calls is a real round trip to a separate server.

- Start it with `tools\angio\start-demo.ps1 -Graph <g.rl> -Db postgres`. The script starts a
  throwaway Postgres container (pinned by digest, `--rm`, port on 127.0.0.1 only, no host volumes)
  and stops it when the app stops.
- The password is `${DEMO_PG_PASSWORD}` with no default. The script makes a new random one on
  every start and passes it through environment variables only. It is never printed or saved.
- The connection pool keeps Hikari's default size (10). That's deliberate: it isn't tuned.
- Tables are created on start and dropped on stop, and the seed is the same as on H2.
- `DemoProfileFilesTest` checks that H2 stays the default and that no properties file holds a
  password.

## Graph check

Scanning this folder gives one endpoint, `POST /checkout`, and the service facts `H2` and
`POSTGRESQL` (both drivers are in the pom). `ask <g.rl> trace POST /checkout` reaches
`CheckoutService.checkout(Long)`, the repository methods `CartRepository.existsById`,
`CartItemRepository.findIdsByCartId(Long)`, `CartItemRepository.findById` and
`PurchaseOrderRepository.save`, and both `Datastore:H2` and `Datastore:POSTGRESQL` (POSSIBLE
edges). The graph does not yet know that only one of them is used per profile. Which one a
measured run really used shows in its traces (`db.system`).
In Git Bash, set `MSYS_NO_PATHCONV=1` so `/checkout` isn't rewritten into a Windows path.
