#!/usr/bin/env bash
#
# release-scripts-test.sh — end-to-end test for the release tooling
# (publish-github-release.sh + sync-tap.sh) against a mock GitHub API and a
# local bare repo standing in for the Homebrew tap. No network access needed.
#
# These scripts only ever run inside CI, where a mistake costs a full
# build-and-publish cycle to discover. This exercises the paths that matter:
#
#   1. creating a release and uploading assets
#   2. the tap update is skipped while the release is incomplete
#   3. a second publisher adds the remaining platforms and the checksums
#      are *merged*, not clobbered (the Bitbucket/Actions split)
#   4. the tap is populated once all four platforms are present, including
#      the first-ever push into an empty tap repo
#   5. re-running is a no-op rather than an empty commit
#
# Usage: scripts/test/release-scripts-test.sh      (or: make test-release)
set -uo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$REPO_ROOT"

VERSION=9.9.9
TAG="v$VERSION"
COMPONENTS=(tcp-proxy-server tcp-proxy-client)
FAILURES=0

for tool in jq git python3 curl; do
  command -v "$tool" >/dev/null || { echo "SKIP: $tool is not installed" >&2; exit 0; }
done

WORK="$(mktemp -d)"
MOCK_PID=""
cleanup() {
  if [ -n "$MOCK_PID" ]; then
    kill "$MOCK_PID" 2>/dev/null
    wait "$MOCK_PID" 2>/dev/null   # reap it, so job control stays quiet
  fi
  rm -rf "$WORK" "$REPO_ROOT/build/release-sums" "$REPO_ROOT/build/tap"
}
trap cleanup EXIT

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILURES=$((FAILURES + 1)); }
check() { # <description> <expected> <actual>
  if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 (expected '$2', got '$3')"; fi
}

# --- boot the mock API --------------------------------------------------------
python3 scripts/test/mock-github-api.py > "$WORK/mock.log" 2>&1 &
MOCK_PID=$!
for _ in $(seq 1 50); do
  PORT="$(sed -n 's/^PORT=//p' "$WORK/mock.log")"
  [ -n "$PORT" ] && break
  sleep 0.1
done
[ -n "${PORT:-}" ] || { echo "error: mock API did not start" >&2; exit 1; }

export GITHUB_API_URL="http://127.0.0.1:$PORT"
export GITHUB_UPLOADS_URL="http://127.0.0.1:$PORT"
export GITHUB_TOKEN=test-token
export TAP_TOKEN=test-tap-token
export GITHUB_REPO=Gentoro-HQ/tcp-proxy
export TAP_REPO=Gentoro-HQ/homebrew-tcp-proxy

TAP_BARE="$WORK/tap.git"
git init -q --bare "$TAP_BARE"
export TAP_GIT_URL="$TAP_BARE"

# fake_dist <dir> <platform...> — bundles with deterministic, distinguishable sums
fake_dist() {
  local dir="$1"; shift
  rm -rf "$dir"; mkdir -p "$dir"
  local component platform
  for component in "${COMPONENTS[@]}"; do
    for platform in "$@"; do
      echo "payload-$component-$platform" > "$dir/$component-$VERSION-$platform.tar.gz"
      # 64 hex chars, unique per (component, platform), so a clobber is visible
      printf '%064d  %s\n' "$(printf '%s' "$component$platform" | cksum | cut -d' ' -f1)" \
        "$component-$VERSION-$platform.tar.gz" >> "$dir/SHA256SUMS.txt"
    done
  done
}

release_assets() {
  curl -s "$GITHUB_API_URL/repos/$GITHUB_REPO/releases/tags/$TAG" \
    | jq -r 'if .assets then (.assets[].name) else empty end' | sort
}

echo "== 1. first publisher creates the release (linux only) =="
fake_dist "$WORK/dist-linux" linux-amd64 linux-arm64
DIST="$WORK/dist-linux" ./scripts/publish-github-release.sh "$TAG" > "$WORK/pub1.log" 2>&1
check "publish exits 0" 0 $?
check "4 tarballs + SHA256SUMS uploaded" 5 "$(release_assets | wc -l | tr -d ' ')"
grep -q "Creating release" "$WORK/pub1.log" \
  && pass "created the release" || fail "did not create the release"

echo "== 2. tap update is skipped while the release is incomplete =="
./scripts/sync-tap.sh "$TAG" > "$WORK/tap1.log" 2>&1
check "sync-tap exits 0 (not an error)" 0 $?
grep -q "not complete yet" "$WORK/tap1.log" \
  && pass "reported the release as incomplete" || fail "did not report incompleteness"
grep -q "darwin-arm64" "$WORK/tap1.log" \
  && pass "named the missing bundles" || fail "did not name the missing bundles"
check "tap is still empty" 0 "$(git ls-remote "$TAP_BARE" | wc -l | tr -d ' ')"

echo "== 3. second publisher adds macOS; checksums merge =="
fake_dist "$WORK/dist-darwin" darwin-amd64 darwin-arm64
DIST="$WORK/dist-darwin" ./scripts/publish-github-release.sh "$TAG" > "$WORK/pub2.log" 2>&1
check "publish exits 0" 0 $?
grep -q "Reusing existing release" "$WORK/pub2.log" \
  && pass "reused the release instead of recreating" || fail "did not reuse the release"
grep -q "replacing SHA256SUMS.txt" "$WORK/pub2.log" \
  && pass "replaced SHA256SUMS.txt" || fail "did not replace SHA256SUMS.txt"
check "8 tarballs + SHA256SUMS present" 9 "$(release_assets | wc -l | tr -d ' ')"

sums_id="$(curl -s "$GITHUB_API_URL/repos/$GITHUB_REPO/releases/tags/$TAG" \
  | jq -r '.assets[] | select(.name == "SHA256SUMS.txt") | .id')"
curl -s "$GITHUB_API_URL/repos/$GITHUB_REPO/releases/assets/$sums_id" -o "$WORK/merged.txt"
check "merged SHA256SUMS has all 8 entries" 8 "$(wc -l < "$WORK/merged.txt" | tr -d ' ')"
# the linux sums from publisher 1 must have survived publisher 2's upload
linux_sha="$(grep "linux-amd64" "$WORK/dist-linux/SHA256SUMS.txt" | head -1 | awk '{print $1}')"
grep -q "$linux_sha" "$WORK/merged.txt" \
  && pass "publisher 1's checksums survived" || fail "publisher 1's checksums were lost"

echo "== 4. complete release populates the (empty) tap =="
./scripts/sync-tap.sh "$TAG" > "$WORK/tap2.log" 2>&1
check "sync-tap exits 0" 0 $?
check "tap now has a ref" 1 "$(git ls-remote --heads "$TAP_BARE" | wc -l | tr -d ' ')"
tap_files="$(git --git-dir="$TAP_BARE" ls-tree -r --name-only HEAD | sort | tr '\n' ' ')"
check "both formulas pushed" "Formula/tcp-proxy-client.rb Formula/tcp-proxy-server.rb " "$tap_files"
git --git-dir="$TAP_BARE" show HEAD:Formula/tcp-proxy-server.rb > "$WORK/server.rb"
grep -q "version \"$VERSION\"" "$WORK/server.rb" \
  && pass "formula carries the release version" || fail "formula has the wrong version"
grep -q "REPLACE_WITH" "$WORK/server.rb" \
  && fail "formula still has unresolved placeholders" || pass "no unresolved placeholders"
grep -q "github.com/$GITHUB_REPO/releases/download/$TAG" "$WORK/server.rb" \
  && pass "download URLs point at the release" || fail "download URLs are wrong"

echo "== 5. re-running the tap sync is a no-op =="
before="$(git --git-dir="$TAP_BARE" rev-parse HEAD)"
./scripts/sync-tap.sh "$TAG" > "$WORK/tap3.log" 2>&1
check "sync-tap exits 0" 0 $?
grep -q "already up to date" "$WORK/tap3.log" \
  && pass "detected there was nothing to push" || fail "did not detect a no-op"
check "tap HEAD unchanged" "$before" "$(git --git-dir="$TAP_BARE" rev-parse HEAD)"

echo
if [ "$FAILURES" -eq 0 ]; then
  echo "All release-script checks passed."
else
  echo "$FAILURES check(s) failed." >&2
fi
exit $((FAILURES > 0))
