#!/usr/bin/env bash
# Cloud setup for the nightly performance run (Claude Code cloud environment, or any Ubuntu box).
# Run from the folder that holds the CTXbuddy checkout (the cloud setup script starts there), or
# from inside it. Idempotent. Needs: Java 21, Node 22, git (all present on Claude Code cloud images).
# DevBuddy is public, so it is cloned over HTTPS next to CTXbuddy; nothing is ever pushed to it.
set -euo pipefail

if [ -f package.json ] && grep -q '"ctx-compile-monorepo"' package.json; then cd ..; fi
CTX=""
for d in ctxbuddy CTXbuddy; do [ -d "$d" ] && CTX="$d" && break; done
if [ -z "$CTX" ]; then echo "cloud-setup: no ctxbuddy checkout here; skipping"; exit 0; fi

if ! java -version 2>&1 | grep -qE 'version "2[1-9]'; then
  apt-get update -qq && apt-get install -y -qq openjdk-21-jdk-headless
fi

if [ ! -d devbuddy/.git ]; then
  git clone -q --depth 1 -b version_2_Mukesh https://github.com/Roopesh29-2006/Devbuddy1.git devbuddy
fi
chmod +x devbuddy/runner/mvnw devbuddy/agent/mvnw devbuddy/demo/quickcart-demo/mvnw
devbuddy/runner/mvnw -q -B -f devbuddy/runner/pom.xml -DskipTests install
devbuddy/agent/mvnw -q -B -f devbuddy/agent/pom.xml -DskipTests package
# Warm the demo's Maven cache so proofs don't download during the timed part.
devbuddy/demo/quickcart-demo/mvnw -q -B -f devbuddy/demo/quickcart-demo/pom.xml -DskipTests package

(cd "$CTX" && npm ci --no-audit --no-fund && npm run build)
echo "cloud-setup: ready (DevBuddy jar: devbuddy/agent/target/devbuddy-agent.jar)"
