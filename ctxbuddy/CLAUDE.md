# CTXbuddy (CTX//COMPILE)

@PRODUCT_CONTEXT.md

This session also has the DevBuddy repo at `../devbuddy` (branch `version_2_Mukesh`). The two repos are one product; read PRODUCT_CONTEXT.md before planning cross-repo work.

## Commands (run from this folder)
- Build: `npm run build` (compiler, router, mcp-server, pr-bot); `npm run build:all` adds `apps/web`
- Test: `npm test` · Typecheck: `npm run typecheck`
- Benchmarks: `npm run benchmark`, `npm run benchmark:agy`

## Rules
- Plan cross-repo changes in plan mode first; keep the shared evidence packet contract in sync on both sides.
- Never claim performance numbers that were not measured in this repo or DevBuddy; don't multiply separate savings.
- Never read, print or commit `.env` files or API keys.
