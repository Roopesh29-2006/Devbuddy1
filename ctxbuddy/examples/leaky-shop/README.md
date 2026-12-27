# leaky-shop

A small Express shop with **holes on purpose**, to test [SafeBuddy](../../docs/SAFEBUDDY.md). It answers on this computer only. Never put it online.

`fixes.mjs` lists the planted holes, and good and wrong fixes with the verdict that SafeBuddy has to give. `node examples/leaky-shop/score.mjs` checks all of them.

It also has five pull requests with the result that the check on GitHub has to give: `node examples/leaky-shop/pulls.mjs`.
