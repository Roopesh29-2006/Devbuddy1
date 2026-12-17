# DevBuddy

Shared product context lives in `../ctxbuddy/PRODUCT_CONTEXT.md`.

This is a team repo. Work on branch `version_2_Mukesh`; never push to `main` or rewrite shared history without the team.

## Commands (Windows, from this folder)
- Build: `runner\mvnw.cmd -f runner\pom.xml install` then `agent\mvnw.cmd -f agent\pom.xml package`
- Check key and model: `java -jar agent\target\devbuddy-agent.jar chat --check --model gemini-flash-lite-latest`
- Requirements: Java 21, Docker Desktop (demo PostgreSQL), Git, `GOOGLE_API_KEY` in the environment

## Rules
- The Gemini key comes only from the `GOOGLE_API_KEY` environment variable. Never write it into files, commands, logs or the UI bundle. Keys in tests are canaries; keep it that way.
- `prove_fix` verdicts are computed by code, never by the AI, and must include tests plus a response comparison against a baseline (BROKE SOMETHING when faster but output differs).
