# SafeBuddy

SafeBuddy attacks a project's own app on this computer, hands each proven hole to Claude, and repeats the same attack to prove the fix.

It never says that an app is 100% safe. It says what it attacked, what happened, and what it did **not** check.

## What it checks today

| Check | Attack | ASVS 5.0 |
|---|---|---|
| Login | Every protected page as nobody, with an edited and an unsigned token, and with headers that claim to be a user | 8.2.1 |
| Owner | User B opens, changes and deletes user A's things, and the other way round | 8.2.2 |
| Admin | A normal user opens and uses admin pages | 8.2.1 |
| Own role | A user adds `role: admin` and similar fields to their own requests | 8.2.3 |
| Prices | A normal order is sent again with another price, discount, quantity or currency, and read back from the app's pages | 2.2.2 |
| Paid | An order claims in the request that it is already paid | 2.3.1 |
| Payment messages | A webhook gets messages with no signature, a wrong one, an empty one, and the signature of another message. The right one still has to work | 4.1.5 |
| Repeated messages | The same rightly signed message is sent again: at once, signed anew, and after another one | 2.3.1 |

These read and attack nothing:

| Check | What it looks at | ASVS 5.0 |
|---|---|---|
| Keys | Keys and passwords in the code, in files sent to browsers, in `.env` in Git, and in the Git history. Also in changes that are **not committed yet**, when a key is still easy to take out. The report names the place and never the key. Keys are never tried out | 13.3.1 |
| Libraries | The exact versions in the lock files, compared with [osv.dev](https://osv.dev), a public list of known problems | 15.2.1 |
| Headers | Content-Security-Policy, framing, `nosniff`, HTTPS only, version of the server | 3.4.x, 13.4.6 |
| Cookies | HttpOnly, SameSite and Secure on cookies that log somebody in | 3.3.4 |
| Other websites | Whether a made-up website may read a visitor's private answers (CORS) | 3.4.2 |
| Files | Whether the app gives out its own code, settings or database | 13.4.1 |
| Logs | Whether a password or session is written to the app's output or its `.log` files | 16.2.5 |
| Stored data | Whether the test database holds card, bank or ID numbers, passwords or keys that anybody can read, also in base64 or hex | 14.2.4 |
| Database rights | Whether the app's database user is an administrator | 13.2.2 |
| Connections | Lines in the code that connect as `postgres` or `root`, or that do not check who answers | 13.2.2, 12.3.x |

Not built yet: SQL injection, scripts in pages (XSS), forged requests (CSRF), rate limits, sessions after logout, how passwords are hashed, coupons used twice, refunds, and two orders at the same moment. Every report lists them as not covered.

It works with Node and Python apps. It finds the pages of Express, FastAPI, Flask and Django. The keys check reads any language.

**Libraries.** Only names and versions of public libraries are sent to osv.dev. `libraries: false` in `safebuddy.yml` turns that off. A known problem in a library does not say whether *your* app can be attacked through it. A library that is only used for development is reported as POSSIBLE. SafeBuddy reads the lists of npm, yarn, pnpm, pip, poetry, uv and Pipenv itself. For Java, Go, Rust, Ruby and PHP it needs OSV-Scanner.

**Money.** Only test data on the copy is used, and the app cannot reach a payment provider. An order counts as wrong only when a page of the app shows it that way afterwards; when only the answer to the request says so, the result is POSSIBLE. For a page that makes an order paid by itself, such as `/orders/:id/confirm`, a person has to say whether the app asks the provider. SafeBuddy signs messages like Stripe, GitHub, Shopify, Razorpay and the Standard Webhooks do, or with any header that holds an HMAC-SHA256. It cannot sign for PayPal, which uses certificates.

**Stored data.** SafeBuddy sees only what `setup` puts into the test database, so let it add invented cards and IDs where the real app has them. A column with a private name and nothing in it is reported as NOT CHECKED. The report names the column and never a value. SQLite is read directly. PostgreSQL and MySQL are read through the app's own driver (`pg`, `postgres`, `mysql2`, `psycopg2`, `psycopg`, `pymysql`, `MySQLdb`); this part has been tested with a stand-in for the driver, not yet with a real server.

**Two programs make it better, and neither is required:** [Gitleaks](https://github.com/gitleaks/gitleaks) knows more kinds of keys, and [OSV-Scanner](https://github.com/google/osv-scanner) reads more languages. Put them on the PATH, or in a folder named in `SAFEBUDDY_TOOLS`. Every report says what was used.

## Use it

1. The project needs a `devbuddy.yml` (`ctx-compile setup` writes one) and a `safebuddy.yml` (below).
2. Commit your work: SafeBuddy tests a copy made by Git.
3. Allow it, in your own terminal. Claude cannot do this for you:

   ```bash
   node packages/mcp-server/dist/cli.js safebuddy approve <project folder>
   ```

4. In Claude: *"Use SafeBuddy on this project."* Without Claude: `cli.js safebuddy <project folder>`.

Only the keys and libraries, without starting the app: `cli.js safebuddy code <project folder>`. This needs no `safebuddy.yml` and no approval.

`cli.js safebuddy map <project folder>` only shows the pages and who may use them; it starts no app. For Django it loads the project's code to ask for its pages.

The results stay in `.perf/security/`. To see them as a page: `cli.js dashboard <project folder>`, then **SafeBuddy** in the menu. It shows the holes with their proof, what a person has to look at, what was not checked and why, and the fixes that were tried. It only reads what is saved, and only this computer can open it.

## On a pull request

A pull request that opens a proven hole is blocked, with the proof in a comment.

1. Copy [`examples/safebuddy-pull-request.yml`](../examples/safebuddy-pull-request.yml) to `.github/workflows/` in your project.
2. Allow the attacks there: write `onGitHub: true` in the `safebuddy.yml` of the main branch. Nothing else can allow it, also not the pull request itself.
3. In the repository's settings, require the check "No new security hole" before merging. Without this, GitHub shows the result but lets everybody merge.

The same on your computer, for the open branch:

```bash
node packages/pr-bot/dist/cli.js safebuddy --repo <project folder> --base origin/main
```

Both versions of the app are attacked in the same way, and only what is new counts:

| Result | When | Ends with |
|---|---|---|
| BLOCKED | A hole is proven that was not there before, or that could not be tested before | 1 |
| NO NEW HOLE | Nothing new was proven. That is not the same as "safe": the comment says what could not be checked | 0 |
| NOT CHECKED | The new version does not start, or nobody allowed the attacks | 2 |

- **A pull request cannot turn its own check off.** The settings of the version before are used, and a page keeps who may use it when its guard is removed. The comment says so when the settings change.
- **Old holes are counted and not described,** because others may read the comment. Run SafeBuddy on your computer to see them.
- **Without a `safebuddy.yml`** only new keys and libraries are compared. This works for any language.
- It runs only on computers that GitHub provides, which are thrown away after each run.
- The app's own code runs in the same job as the check. So it protects from mistakes, and not from somebody who writes code to trick it. Look at pull requests from strangers, and at changes in `.github/workflows/`, yourself.

**GitHub's Security page.** `--sarif <file>` saves the new holes in SARIF, the format that GitHub shows under Security and next to the changed lines. For the last check on your computer: `cli.js safebuddy sarif <project folder> --out <file>`. That file names every open hole, so upload it only where strangers cannot read it. Private repositories need GitHub Code Security for this page; the check and the comment work without it.

**Tried so far:** on Windows with the practice shop, and with a stand-in for GitHub. It has not run on GitHub itself yet.

## Only a website address

```bash
node packages/mcp-server/dist/cli.js safebuddy site https://example.com
```

This is a light check: at most 5 pages and 8 scripts, opened like a normal visitor with a pause in between. It looks at HTTPS and its certificate, headers, cookies, other websites, keys in public files, and library versions that the site shows. It sends no attack, and there is no switch for that: attacking somebody else's website can be illegal.

For your own site it opens up to 30 pages, once you publish the code it gives you at `/.well-known/safebuddy-verify.txt`. Attacks still run only on a copy on this computer. Addresses inside a private network are refused.

## Results

| Result | Meaning |
|---|---|
| HOLE PROVEN | The attack worked, or the answer or the code itself shows the problem, such as a missing header or a key. The report has the proof, and says whether it is high, medium or low |
| POSSIBLE | It worked, but only a person can say whether that is wrong |
| SAFE | The attack was refused, and the same request still worked for the right user |
| NOT CHECKED | It could not be tested, with the reason |
| DOESN'T APPLY | Nothing private there, or the app has no such thing |

| Verdict on a fix | Meaning |
|---|---|
| CLOSED | The attack and its variations fail now, the tests pass, and normal users get the same answers |
| STILL OPEN | The attack or a variation still works |
| BROKE SOMETHING | The hole is closed, but tests fail or somebody lost something they may use |
| NOT PROVEN | The two versions could not be compared, with the reason |

Code decides all of these from recorded answers, never the AI. After three failed tries on one cause, a person should look.

## safebuddy.yml

```yaml
app: devbuddy.yml            # how the app starts

database:                    # one of these three; without it SafeBuddy refuses to attack
  file: shop.db              #   a SQLite file, made new in the copy
  # inMemory: true           #   the app keeps its data in memory
  # variable: DATABASE_URL   #   a test database on this computer, with "test" in its name
  # url: postgres://localhost:5432/shop_test

setup: npm run seed          # fills the test database, before every start
env: { MODE: test }          # {copy} is the app's folder in the copy; ${env:NAME} reads a variable

users:                       # test users that `setup` creates, never real ones
  a: { name: asha, password: asha-test-pass }
  b: { name: bilal, password: bilal-test-pass }
  admin: { name: root, password: root-test-pass }

login:
  request: POST /api/login
  body: { name: "{name}", password: "{password}" }
  # send: form               # for HTML forms
  # page: /login             # opened first, for the form's hidden fields
  # token: auth_token        # the field of the answer that holds a token

make:                        # gives each user something of their own; {marker} is a secret word
  - request: POST /api/orders
    body: { note: "{marker}" }

webhooks:                    # pages that a payment provider calls
  - request: POST /api/webhooks/payment
    secret: WEBHOOK_SECRET   # a name under `env`, with a made-up value; never the real secret
    sign: stripe             # or github, shopify, razorpay, standard,
                             # or { header: X-My-Signature, before: "sha256=", encoding: hex }
    body: { id: "evt_{marker}", orderId: "{item}", amountCents: 900 }
    shows: GET /api/orders   # where user A sees what a message did; {item} is the newest one there

access:                      # who may use a page, where the code does not say: anyone, user, owner, admin
  "GET /api/reports/:id": owner
  "* /admin/*": admin

bodies:                      # a valid request for a page, when SafeBuddy cannot work one out
  POST /api/admin/products: { name: "{marker}", priceCents: 500 }
  POST /api/checkout: { productId: 1, quantity: 2 }
```

`libraries: false` turns the question to osv.dev off. `onGitHub: true` allows the attacks for [pull requests](#on-a-pull-request) on GitHub's computers.

Only `database` is required, but without two users most checks end as NOT CHECKED.

## Safety rules

- Attacks go to `127.0.0.1` only. Redirects are never followed.
- The app runs in a temporary copy. Your folder and your database are not touched.
- The app cannot reach other computers while it runs, so no real email, payment or webhook goes out. It also cannot reach other databases on this computer. If this block does not load, no attack is sent.
- The app sees only the settings in `safebuddy.yml`, not yours. A key that looks live stops the run.
- A person must allow it. The approval ends after 8 hours (72 at most), and at once when the start command, the setup or the database changes.
- Reports stay in `.perf/security/`. Emails, passwords and tokens in answers are hidden, and so are keys found in the code, also in what Claude gets.

A key that was in Git stays in its history, also after the fix. Replace it where it was made; only you can do that.

The proof of a key fix also finds a key that was moved, cut in two, or written backwards, in base64 or in hex. It does not find a key that is hidden in another way.

The block has limits:
- It covers the network functions of Node and Python. Drivers written in C, such as `psycopg2`, and other programs that the app starts do not go through it. For those, only the hidden settings protect you, so an address or key written in the code itself still works. Take it out of the code first.
- It is there for mistakes, not for hostile code. Use SafeBuddy on your own projects only.

## Accepting a hole

```bash
node packages/mcp-server/dist/cli.js safebuddy accept <hole id> --because "only used inside the office" <project folder>
```

This also works for a POSSIBLE result. Only a person can do this. Later reports still show the hole, with the reason.

## How we test SafeBuddy

| App | Command |
|---|---|
| `examples/leaky-shop`: a small shop with holes that we planted | `node examples/leaky-shop/score.mjs` |
| `examples/oscar-practice`: a local copy of django-oscar, a real shop. The holes are ours; django-oscar does not have them | `node examples/oscar-practice/score.mjs <clone> <its Python>` |

Both print the holes found and missed, false alarms, and the verdict on every good and wrong fix.

`node examples/leaky-shop/pulls.mjs` checks five pull requests to the small shop: one opens three holes and calls them fine in its settings, one removes a login, one only moves code, one closes two holes, and one does not start.

## Where the ideas come from

We read these projects for ideas and wrote our own code; nothing is copied from them.

| Source | Idea we use |
|---|---|
| Autorize (Burp add-on) | Send the same request as nobody, as another user and as an admin |
| Strix, Shannon | Report only what an attack proved. For a fix: is the hole closed, and does normal use still work? |
| Gitleaks, OSV-Scanner | Which files to read for keys and versions. Used as separate programs, if you have them |
| MDN HTTP Observatory | Which headers and cookie settings matter |
| OWASP ASVS 5.0 | The numbers on each check |
| OWASP Web Security Testing Guide | Variations of an attack on somebody else's items |
