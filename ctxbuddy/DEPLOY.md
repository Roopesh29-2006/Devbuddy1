# CTX//COMPILE — Production Deployment Guide

This guide covers preparing a clean GitHub repository, deploying **`@ctx-compile/router`** to **Render** or **Docker**, deploying the **`apps/web`** dashboard to **Vercel**, and enabling automated PR blast-radius comments with **GitHub Actions**.

---

## 1. Clean GitHub Repository Push

Before pushing to GitHub, verify that local runtime databases, caches, backups, and build artifacts are excluded by `.gitignore` (`.ctx-compile/`, `node_modules/`, `dist/`, `apps/web/dist/`, `*.sqlite*`, `*.bak`):

```bash
# Initialize git if not already initialized
git init
git branch -M main

# Verify sensitive/ephemeral artifacts are NOT staged
git status --ignored

# Confirm `.ctx-compile/`, `node_modules/`, `apps/web/dist/`, and `*.sqlite*` appear under Ignored
git add .
git commit -m "feat: initial CTX//COMPILE release (compiler, adaptive router, MCP, PR bot, dashboard)"

# Add your GitHub remote and push
git remote add origin https://github.com/<your-org>/<your-repo>.git
git push -u origin main
```

---

## 2. Deploy `@ctx-compile/router` (Render Blueprint or Docker)

### Option A — One-Click Render Blueprint (`render.yaml`)
The repository includes [`render.yaml`](render.yaml) preconfigured for [`Dockerfile`](Dockerfile):

1. In the [Render Dashboard](https://dashboard.render.com), choose **New → Blueprint** and connect your GitHub repository.
2. Render automatically provisions the **`ctx-compile-router`** Docker web service with:
   - **Persistent Disk:** `1 GB` mounted at `/data`
   - **SQLite Database:** `CTX_DB_PATH=/data/saas.sqlite` (uses Node 22 built-in `node:sqlite`, zero external DB required)
   - **Proxy Auth Enforced:** `REQUIRE_API_KEY=1` (clients calling `/v1/chat/completions` must authenticate with a workspace `ctx_live_...` key)
   - **Admin token:** `CTX_ADMIN_TOKEN` is generated for you (see "Who may use the server" below)
   - **Port & Health Check:** `PORT=4100` · `GET /health`
3. Once deployed, verify health:
   ```bash
   curl https://<your-router-service>.onrender.com/health
   ```
   Expected response: `{"status":"ok","version":"0.1.0",...}`.

### Option B — Self-Hosted Docker / Docker Compose
Run the Router API + persistent SQLite volume + Web Dashboard anywhere with Docker:

```bash
# A secret for the dashboard; keep it, you need it to open the dashboard
export CTX_ADMIN_TOKEN=$(openssl rand -hex 24)

# Full stack (Router on :4100 + Web preview on :4173, both for this computer only)
docker compose up --build

# Or build and run the standalone Router container
docker build -t ctx-compile-router .
docker run -d \
  --name ctx-compile-router \
  -p 127.0.0.1:4100:4100 \
  -v ctx_data:/data \
  -e CTX_DB_PATH=/data/saas.sqlite \
  -e REQUIRE_API_KEY=1 \
  -e CTX_ADMIN_TOKEN="$CTX_ADMIN_TOKEN" \
  ctx-compile-router
```

### Who may use the server
The API returns source code, so it is closed by default:

| Who asks | What they may use |
|---|---|
| Programs and dashboards on the same computer | Everything |
| Another computer with the admin token (`X-Ctx-Admin-Token` header) | Everything except starting DevBuddy and the savings from your own chats |
| Another computer with a workspace key (`ctx_live_...`) | `/v1/chat/completions`, about the served project only |
| Another computer without either | `/health` |
| A page of another website | Nothing, unless its address is in `CTX_ALLOWED_ORIGINS` |

- `HOST` is `127.0.0.1` unless you set it, so other computers cannot connect at all. The Docker image sets `0.0.0.0`.
- `CTX_ADMIN_TOKEN` needs at least 16 characters. Use HTTPS in front of a public server, or the token can be read on the way.
- `CTX_ALLOWED_ORIGINS` is a list of addresses separated by commas. `*` is refused.

---

## 3. Deploy `apps/web` Dashboard to Vercel

[`apps/web/vercel.json`](apps/web/vercel.json) configures Vite SPA builds and client-side rewrites automatically:

1. In [Vercel](https://vercel.com), click **Add New → Project** and import your GitHub repository.
2. Set **Root Directory** to `apps/web` (Vercel picks up `apps/web/vercel.json`: `buildCommand: "npm run build"`, `outputDirectory: "dist"`).
3. Add Environment Variable:
   - `VITE_API_URL` = `https://<your-router-service>.onrender.com` (no trailing slash)
4. On the router, set `CTX_ALLOWED_ORIGINS` to the dashboard's address, such as `https://<your-dashboard>.vercel.app`.
5. Click **Deploy**.
6. Open `https://<your-dashboard>.vercel.app/#token=<CTX_ADMIN_TOKEN>` once. The token stays in this browser tab only and disappears from the address. Verify the header shows **`LIVE API`**, and configure your runtime AI provider key (Gemini, OpenAI, Groq, Ollama, or Custom) via the header Provider modal — raw keys stay strictly in memory and are never written to disk.

---

## 4. Enable Automated GitHub PR Blast-Radius Bot

[`.github/workflows/ctx-pr-bot.yml`](.github/workflows/ctx-pr-bot.yml) runs automatically on every `pull_request` (`opened`, `synchronize`, `reopened`):

1. Ensure GitHub Actions is enabled under **Settings → Actions → General** with **Read and write permissions** (or rely on the workflow's scoped `permissions: { contents: read, pull-requests: write }`).
2. Push a branch and open a Pull Request.
3. The workflow checks out full history (`fetch-depth: 0`), installs & builds workspaces on Node 22, runs `@ctx-compile/pr-bot`, and idempotently creates or updates a single PR comment (`<!-- ctx-compile-pr-bot -->`) containing:
   - **Risk Level** (`LOW` / `MEDIUM` / `HIGH`) & AST Complexity Score
   - **Impacted Symbols** & Cross-File Hops
   - **Token & AI Cost Savings %** + Recommended Fast/Frontier review model
   - Collapsible table of top Tier 1 / 2 / 3 impacted symbols

To test the PR bot locally before pushing:

```bash
npm run pr-bot -- --repo . --changed packages/compiler/src/packer.ts,packages/compiler/src/graph.ts
```

---

## 5. Production Checklist

- [ ] Confirm `GET /health` returns HTTP `200` on the deployed router URL.
- [ ] Confirm `REQUIRE_API_KEY=1` is set in production so `/v1/chat/completions` requires a scoped `ctx_live_...` workspace key.
- [ ] Confirm that `GET /api/config` on the public URL returns HTTP `401` without the admin token.
- [ ] Create a team workspace in the **Workspaces** tab and mint scoped `ctx_live_...` keys (save the one-time secret immediately).
- [ ] Run a **Shadow Parity Calibration** in **Pro View → FinOps Telemetry** to verify Fast-tier parity before promoting `shadowSampleRate` / `autoPromoteThreshold`.
