#!/bin/sh
# PetClinic rehearsal: DevBuddy on an app it has never seen, end to end, as a client would run it.
#   1. clone spring-petclinic (outside this repo)   2. build DevBuddy   3. devbuddy init
#   4. edit devbuddy.yml (10,000 users, a click every 10 s, sample ids, leave out /oups)   5. devbuddy test
# Needs: Java 21+, git, internet (clone and the app's first build).
# Usage: sh tools/rehearsal/petclinic.sh [work-dir]   (TARGET_USERS / SECONDS_BETWEEN_CLICKS override the load)
set -eu
case "$(uname -s)" in
  Darwin) default_dir="$HOME/Library/Caches/DevBuddy/rehearsal" ;;
  *) default_dir="${XDG_CACHE_HOME:-$HOME/.cache}/DevBuddy/rehearsal" ;;
esac
work="${1:-$default_dir}"
users="${TARGET_USERS:-10000}"
gap="${SECONDS_BETWEEN_CLICKS:-10}"
repo="$(cd "$(dirname "$0")/../.." && pwd)"
app="$work/spring-petclinic"
cfg="$work/devbuddy.yml"
mkdir -p "$work"

if [ ! -d "$app/.git" ]; then
  echo "Cloning spring-petclinic..."
  git clone --depth 1 https://github.com/spring-projects/spring-petclinic.git "$app"
fi

jar="$repo/agent/target/devbuddy-agent.jar"
if [ ! -f "$jar" ]; then
  echo "Building DevBuddy..."
  (cd "$repo/runner" && sh ./mvnw -q -DskipTests install)
  (cd "$repo/agent" && sh ./mvnw -q -DskipTests package)
fi

echo "devbuddy init..."
java -jar "$jar" init "$app" --out "$cfg" --force

# the edits a person makes by hand after reading the file
tmp="$cfg.tmp"
sed -e "s/^  targetUsers: [0-9]*/  targetUsers: $users/" \
    -e "s/^  secondsBetweenClicks: [0-9]*/  secondsBetweenClicks: $gap/" \
    -e "s/^  exclude: \[\]/  exclude: ['GET \/oups']   # fails on purpose (PetClinic's error demo)/" \
    -e "s/^    # \([A-Za-z0-9_]*\): 1/    \1: 1/" "$cfg" > "$tmp"
mv "$tmp" "$cfg"

echo "devbuddy test..."
rc=0
(cd "$work" && java -jar "$jar" test --config devbuddy.yml --report-dir report) || rc=$?
echo "Report: $work/report/report.html"
exit $rc
