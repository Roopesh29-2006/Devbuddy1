#!/usr/bin/env bash
# Secret scan of STAGED changes (git diff --cached). Run before every commit.
#
#   tools/secret-scan.sh               scan the index of the current repository
#   tools/secret-scan.sh --self-check  plant samples in a throwaway repo and prove the scan
#                                      exits non-zero on each one and zero on clean input
#
# Exit codes: 0 no findings, 1 findings, 2 usage or git error.
# Findings name the rule, file and line only; the matched text is never printed.
set -u
export LC_ALL=C

# Patterns are assembled from pieces so this file never matches itself when it is staged.
K='KEY'
PATTERNS=(
  "private-key|-----BEGIN ([A-Z]+ )*PRIVATE ${K}-----"
  "aws-access-key|A""KIA[0-9A-Z]{16}"
  "github-token|gh[pousr]""_[A-Za-z0-9]{36,}"
  "github-pat|github""_pat_[A-Za-z0-9_]{22,}"
  "stripe-key|[sr]k_""(live|test)_[0-9A-Za-z]{10,}"
  "runner-key|dbr""_[A-Za-z0-9_-]{43}"
  "google-api-key|AI""za[0-9A-Za-z_-]{35}"
  "slack-token|xox""[abprs]-[0-9A-Za-z-]{10,}"
  "jwt|ey""J[A-Za-z0-9_-]{10,}\.ey""J[A-Za-z0-9_-]{10,}\."
  "test-canary-value|SECRET-""CANARY-[0-9a-f]{8}-[0-9a-f]{4}-"
  "url-credentials|://[^/:@[:space:]\"'\$]+:[^/@[:space:]\"'\$\{]{3,}@"
  "literal-secret-assignment|(password|passwd|secret|token|api[_-]?key|private[_-]?key)[\"']?[[:space:]]*[:=][[:space:]]*[\"'][^\"'\$\{<[:space:]]{6,}[\"']"
)

scan_index() {
  local findings=0 file line rule re name
  git rev-parse --git-dir >/dev/null 2>&1 || { echo "secret-scan: not a git repository" >&2; return 2; }

  # 1. Secret files must never be staged.
  while IFS= read -r -d '' name; do
    base="${name##*/}"
    lower=$(printf '%s' "$base" | tr '[:upper:]' '[:lower:]')
    case "$lower" in
      .env.example|.env.sample|.env.template) ;;
      .env|.env.*) echo "finding: secret-file $name"; findings=$((findings + 1)) ;;
    esac
  done < <(git diff --cached --name-only --diff-filter=ACMR -z)

  # 2. Added lines of the staged diff: one awk pass splits them into texts (one per line) and
  #    their file:line locations; then one grep per pattern over all texts.
  local work texts locs n
  work=$(mktemp -d) || return 2
  texts="$work/texts" locs="$work/locs"
  if ! git diff --cached -U0 --no-color --no-ext-diff --diff-filter=ACMR > "$work/diff"; then
    rm -rf "$work"; echo "secret-scan: git diff failed" >&2; return 2
  fi
  awk -v T="$texts" -v L="$locs" '
    /^\+\+\+ b\// { file = substr($0, 7); next }
    /^\+\+\+ / || /^--- / { next }
    /^@@ / { if (match($0, /\+[0-9]+/)) line = substr($0, RSTART + 1, RLENGTH - 1) + 0; next }
    /^\+/ { t = substr($0, 2); sub(/\r$/, "", t); print t > T; print file ":" line > L; line++ }
  ' "$work/diff"
  touch "$texts" "$locs"
  for p in "${PATTERNS[@]}"; do
    rule="${p%%|*}"; re="${p#*|}"
    while IFS= read -r n; do
      [ -n "$n" ] || continue
      echo "finding: $rule $(sed -n "${n}p" "$locs")"
      findings=$((findings + 1))
    done < <(grep -Ein -- "$re" "$texts" | cut -d: -f1)
  done
  rm -rf "$work"

  if [ "$findings" -gt 0 ]; then
    echo "secret-scan: $findings finding(s); nothing may be committed" >&2
    return 1
  fi
  echo "secret-scan: clean"
  return 0
}

self_check() {
  local self tmp failed=0
  self="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
  tmp=$(mktemp -d) || return 2
  # shellcheck disable=SC2064
  trap "rm -rf \"$tmp\"" RETURN
  local samples=(
    "-----BEGIN RSA PRIVATE ${K}-----"
    "aws = A""KIAABCDEFGHIJKLMNOP"
    "t = gh""p_abcdefghijklmnopqrstuvwxyz0123456789"
    "stripe = sk_""live_abcdefghij1234567890"
    "runner = dbr""_abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
    "canary SECRET-""CANARY-1234abcd-12ab-34cd-56ef-1234567890ab"
    "url: jdbc:postgresql://admin:""hunter22@db:5432/app"
    "password: \"hunter2hunter2\""
  )
  local i=0
  for s in "${samples[@]}"; do
    i=$((i + 1))
    local repo="$tmp/r$i"
    mkdir -p "$repo" && git -C "$repo" init -q && git -C "$repo" config core.autocrlf false && printf '%s\n' "$s" > "$repo/sample.txt" \
      && git -C "$repo" add sample.txt || return 2
    (cd "$repo" && scan_index >/dev/null 2>&1); rc=$?
    if [ "$rc" -ne 1 ]; then echo "self-check FAILED: sample $i not detected (exit $rc)"; failed=1; fi
  done
  # A staged .env file is a finding even when it is empty.
  local envrepo="$tmp/env"
  mkdir -p "$envrepo" && git -C "$envrepo" init -q && git -C "$envrepo" config core.autocrlf false && : > "$envrepo/.env" && git -C "$envrepo" add .env || return 2
  (cd "$envrepo" && scan_index >/dev/null 2>&1); rc=$?
  if [ "$rc" -ne 1 ]; then echo "self-check FAILED: staged .env not detected (exit $rc)"; failed=1; fi
  # Clean input (placeholders, env references, this script itself) must pass.
  local clean="$tmp/clean"
  mkdir -p "$clean" && git -C "$clean" init -q && git -C "$clean" config core.autocrlf false || return 2
  printf '%s\n' 'password: ${DB_PASSWORD}' 'STRIPE_KEY=' 'key = "__CANARY__"' 'url: jdbc:postgresql://db:5432/app' > "$clean/ok.yml"
  cp "$self" "$clean/secret-scan.sh"
  printf 'X=\n' > "$clean/.env.example"
  git -C "$clean" add ok.yml secret-scan.sh .env.example || return 2
  (cd "$clean" && scan_index >/dev/null 2>&1); rc=$?
  if [ "$rc" -ne 0 ]; then echo "self-check FAILED: clean input flagged (exit $rc)"; failed=1; fi
  if [ "$failed" -ne 0 ]; then return 1; fi
  echo "self-check passed: ${#samples[@]} planted samples + staged .env detected, clean input passes"
  return 0
}

case "${1:-}" in
  "") scan_index; exit $? ;;
  --self-check) self_check; exit $? ;;
  *) echo "usage: tools/secret-scan.sh [--self-check]" >&2; exit 2 ;;
esac
