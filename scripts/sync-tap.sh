#!/usr/bin/env bash
#
# sync-tap.sh — render the Homebrew formulas for a released tag and push them to
# the tap repo (github.com/<TAP_REPO>).
#
# The checksums come from the SHA256SUMS.txt attached to the *release*, not from
# a local dist/, so this works no matter which CI system built which platform.
# If the release does not yet carry all four platform bundles, the script logs
# what is missing and exits 0 — whichever publisher finishes last updates the
# tap.
#
# Usage:
#   scripts/sync-tap.sh <tag>          # e.g. v1.0.0
#
# Env:
#   GITHUB_TOKEN   (required) token with contents:read on GITHUB_REPO
#   TAP_TOKEN      token with contents:write on TAP_REPO (default: $GITHUB_TOKEN)
#   GITHUB_REPO    release source repo (default: Gentoro-HQ/tcp-proxy)
#   TAP_REPO       tap repo            (default: Gentoro-HQ/homebrew-tcp-proxy)
#
# Requires: bash, curl, jq, git, python3.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO_ROOT"

TAG="${1:-${TAG:-}}"
[ -n "$TAG" ] || { echo "error: usage: $0 <tag>   (e.g. $0 v1.0.0)" >&2; exit 1; }
[ -n "${GITHUB_TOKEN:-}" ] || { echo "error: GITHUB_TOKEN is not set" >&2; exit 1; }
GITHUB_REPO="${GITHUB_REPO:-Gentoro-HQ/tcp-proxy}"
TAP_REPO="${TAP_REPO:-Gentoro-HQ/homebrew-tcp-proxy}"
TAP_TOKEN="${TAP_TOKEN:-$GITHUB_TOKEN}"
VERSION="${TAG#v}"
for tool in jq git python3; do
  command -v "$tool" >/dev/null || { echo "error: $tool is required" >&2; exit 1; }
done

# Overridable so the script can be exercised against a mock API / local tap.
API="${GITHUB_API_URL:-https://api.github.com}"
TAP_GIT_URL="${TAP_GIT_URL:-https://x-access-token:${TAP_TOKEN}@github.com/${TAP_REPO}.git}"
AUTH=(-H "Authorization: Bearer $GITHUB_TOKEN"
      -H "Accept: application/vnd.github+json"
      -H "X-GitHub-Api-Version: 2022-11-28")

SUMS_DIR="build/release-sums"          # relative — render-formulas.py resolves from the repo root
rm -rf "$SUMS_DIR" build/tap
mkdir -p "$SUMS_DIR"

# --- 1. pull SHA256SUMS.txt off the release ----------------------------------
release_json="$(mktemp)"; trap 'rm -f "$release_json"' EXIT
code="$(curl -sS "${AUTH[@]}" -o "$release_json" -w '%{http_code}' \
  "$API/repos/$GITHUB_REPO/releases/tags/$TAG")"
[ "$code" = "200" ] || { echo "error: no release $TAG on $GITHUB_REPO ($code)" >&2; exit 1; }

sums_id="$(jq -r '.assets[]? | select(.name == "SHA256SUMS.txt") | .id' "$release_json")"
[ -n "$sums_id" ] || { echo "error: release $TAG has no SHA256SUMS.txt asset" >&2; exit 1; }
curl -sSL -H "Authorization: Bearer $GITHUB_TOKEN" -H "Accept: application/octet-stream" \
  "$API/repos/$GITHUB_REPO/releases/assets/$sums_id" -o "$SUMS_DIR/SHA256SUMS.txt"

# --- 2. all four platforms present? ------------------------------------------
missing=()
for component in tcp-proxy-server tcp-proxy-client; do
  for platform in darwin-arm64 darwin-amd64 linux-arm64 linux-amd64; do
    tarball="$component-$VERSION-$platform.tar.gz"
    grep -qE "[[:space:]]$tarball\$" "$SUMS_DIR/SHA256SUMS.txt" || missing+=("$tarball")
  done
done
if [ ${#missing[@]} -gt 0 ]; then
  echo ">> Release $TAG is not complete yet — skipping the tap update."
  echo ">> Missing bundles:"
  printf '     %s\n' "${missing[@]}"
  echo ">> (Re-run this step once the remaining platforms have been published.)"
  exit 0
fi

# --- 3. render + push ---------------------------------------------------------
echo ">> Rendering formulas for $VERSION ..."
python3 scripts/render-formulas.py "$VERSION" --dist "$SUMS_DIR" --out build/tap

code="$(curl -sS -H "Authorization: Bearer $TAP_TOKEN" -H "Accept: application/vnd.github+json" \
  -o /dev/null -w '%{http_code}' "$API/repos/$TAP_REPO")"
[ "$code" = "200" ] || {
  echo "error: cannot reach the tap repo $TAP_REPO ($code)." >&2
  echo "       Create it (it may be empty) and make sure the token can write to it." >&2
  exit 1; }

echo ">> Pushing formulas to $TAP_REPO ..."
work="$(mktemp -d)"
git clone --depth 1 "$TAP_GIT_URL" "$work/tap" 2>&1 | sed "s|${TAP_TOKEN}|***|g"
mkdir -p "$work/tap/Formula"
cp build/tap/Formula/*.rb "$work/tap/Formula/"
git -C "$work/tap" config user.name  "${GIT_AUTHOR_NAME:-tcp-proxy release bot}"
git -C "$work/tap" config user.email "${GIT_AUTHOR_EMAIL:-noreply@gentoro.com}"
git -C "$work/tap" add Formula

# A brand new tap repo is empty: HEAD is unborn and the branch has no upstream,
# so commit unconditionally and push by explicit refspec.
branch="$(git -C "$work/tap" symbolic-ref --short HEAD)"
if git -C "$work/tap" rev-parse --verify -q HEAD >/dev/null && git -C "$work/tap" diff --cached --quiet; then
  echo ">> Tap already up to date for $TAG — nothing to push."
else
  git -C "$work/tap" commit -q -m "tcp-proxy $TAG"
  git -C "$work/tap" push origin "HEAD:refs/heads/$branch" 2>&1 | sed "s|${TAP_TOKEN}|***|g"
  echo ">> Tap updated: https://github.com/$TAP_REPO"
fi
rm -rf "$work"
