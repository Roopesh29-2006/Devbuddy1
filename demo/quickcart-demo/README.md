# QuickCart demo

A small, runnable Spring Boot 4.1.2 shop used by the angiogram (`runner angio`). It needs no
Docker or external database: H2 runs in memory, and the data is seeded on every start.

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

## Graph check

Scanning this folder gives one endpoint, `POST /checkout`, and the service fact `H2`.
`ask <g.rl> trace POST /checkout` reaches `CheckoutService.checkout(Long)`, the repository
methods `CartRepository.existsById`, `CartItemRepository.findIdsByCartId(Long)`,
`CartItemRepository.findById` and `PurchaseOrderRepository.save`, and `Datastore:H2`.
In Git Bash, set `MSYS_NO_PATHCONV=1` so `/checkout` isn't rewritten into a Windows path.
