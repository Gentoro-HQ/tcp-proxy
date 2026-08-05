#!/usr/bin/env bash
#
# publish-github-release.sh — create (or reuse) a GitHub Release for a tag and
# upload the distribution tarballs produced by build-dist.sh.
#
# Idempotent, and safe to run from more than one CI system for the same tag:
#   * the release is created only if it does not exist yet,
#   * an asset with the same name is replaced rather than rejected,
#   * SHA256SUMS.txt is *merged* with the copy already on the release, so a
#     Linux-only run does not drop the macOS checksums (or vice versa).
#
# Usage:
#   scripts/publish-github-release.sh <tag>        # e.g. v1.0.0
#
# Env:
#   GITHUB_TOKEN   (required) token with contents:write on GITHUB_REPO
#   GITHUB_REPO    owner/repo to publish to   (default: Gentoro-HQ/tcp-proxy)
#   DIST           directory holding the build output (default: dist)
#
# Requires: bash, curl, jq.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO_ROOT"

TAG="${1:-${TAG:-}}"
[ -n "$TAG" ] || { echo "error: usage: $0 <tag>   (e.g. $0 v1.0.0)" >&2; exit 1; }
[ -n "${GITHUB_TOKEN:-}" ] || { echo "error: GITHUB_TOKEN is not set" >&2; exit 1; }
GITHUB_REPO="${GITHUB_REPO:-Gentoro-HQ/tcp-proxy}"
DIST="${DIST:-dist}"
command -v jq >/dev/null || { echo "error: jq is required" >&2; exit 1; }

# Overridable so the scripts can be exercised against a mock API in tests.
API="${GITHUB_API_URL:-https://api.github.com}"
UPLOADS="${GITHUB_UPLOADS_URL:-https://uploads.github.com}"
AUTH=(-H "Authorization: Bearer $GITHUB_TOKEN"
      -H "Accept: application/vnd.github+json"
      -H "X-GitHub-Api-Version: 2022-11-28")

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# request <method> <url> [json-body] -> writes body to $TMP/body, echoes status
# NB: the array must be declared in its own statement — under `set -u`, bash
# expands a compound array assignment before locals from the same `local` are
# visible, so folding this into the line above fails with "unbound variable".
request() {
  local method="$1" url="$2" body="${3:-}"
  local args=(-sS -X "$method" "${AUTH[@]}")
  [ -n "$body" ] && args+=(-H "Content-Type: application/json" -d "$body")
  curl "${args[@]}" -o "$TMP/body" -w '%{http_code}' "$url"
}

# --- 1. find or create the release -------------------------------------------
code="$(request GET "$API/repos/$GITHUB_REPO/releases/tags/$TAG")"
if [ "$code" = "404" ]; then
  echo ">> Creating release $TAG on $GITHUB_REPO ..."
  prerelease=false
  case "$TAG" in *-rc*|*-alpha*|*-beta*|*-SNAPSHOT*) prerelease=true;; esac
  payload="$(jq -nc --arg tag "$TAG" --argjson pre "$prerelease" \
    '{tag_name:$tag, name:$tag, draft:false, prerelease:$pre, generate_release_notes:true}')"
  code="$(request POST "$API/repos/$GITHUB_REPO/releases" "$payload")"
  if [ "$code" = "422" ]; then
    # Lost a race with a concurrent publisher — just re-read it.
    code="$(request GET "$API/repos/$GITHUB_REPO/releases/tags/$TAG")"
  fi
  [ "$code" = "200" ] || [ "$code" = "201" ] || {
    echo "error: could not create release ($code):" >&2; cat "$TMP/body" >&2; exit 1; }
elif [ "$code" != "200" ]; then
  echo "error: GET release failed ($code):" >&2; cat "$TMP/body" >&2; exit 1
else
  echo ">> Reusing existing release $TAG on $GITHUB_REPO"
fi

RELEASE_ID="$(jq -r '.id' "$TMP/body")"
cp "$TMP/body" "$TMP/release.json"
[ -n "$RELEASE_ID" ] && [ "$RELEASE_ID" != "null" ] || { echo "error: no release id" >&2; exit 1; }

asset_id() { # <name> -> asset id, or empty
  jq -r --arg n "$1" '.assets[]? | select(.name == $n) | .id' "$TMP/release.json"
}

# --- 2. merge SHA256SUMS.txt with whatever is already published --------------
LOCAL_SUMS="$DIST/SHA256SUMS.txt"
[ -f "$LOCAL_SUMS" ] || { echo "error: $LOCAL_SUMS not found (run build-dist.sh first)" >&2; exit 1; }

old_sums_id="$(asset_id SHA256SUMS.txt)"
: > "$TMP/old-sums.txt"
if [ -n "$old_sums_id" ]; then
  echo ">> Merging with the SHA256SUMS.txt already on the release ..."
  curl -sSL -H "Authorization: Bearer $GITHUB_TOKEN" -H "Accept: application/octet-stream" \
    "$API/repos/$GITHUB_REPO/releases/assets/$old_sums_id" -o "$TMP/old-sums.txt"
fi
# Newly built lines win over previously published ones for the same filename.
awk 'NF && !seen[$NF]++' "$LOCAL_SUMS" "$TMP/old-sums.txt" | sort -k2 > "$TMP/SHA256SUMS.txt"

# --- 3. upload assets (replacing same-named ones) ----------------------------
upload() { # <path> <content-type>
  local path="$1" ctype="$2" name; name="$(basename "$path")"
  local existing; existing="$(asset_id "$name")"
  if [ -n "$existing" ]; then
    echo ">>   replacing $name"
    request DELETE "$API/repos/$GITHUB_REPO/releases/assets/$existing" >/dev/null
  else
    echo ">>   uploading $name"
  fi
  local code
  code="$(curl -sS -X POST "${AUTH[@]}" -H "Content-Type: $ctype" \
    --data-binary @"$path" -o "$TMP/body" -w '%{http_code}' \
    "$UPLOADS/repos/$GITHUB_REPO/releases/$RELEASE_ID/assets?name=$name")"
  [ "$code" = "201" ] || { echo "error: upload of $name failed ($code):" >&2; cat "$TMP/body" >&2; exit 1; }
}

shopt -s nullglob
tarballs=("$DIST"/*.tar.gz)
[ ${#tarballs[@]} -gt 0 ] || { echo "error: no tarballs in $DIST/" >&2; exit 1; }
for t in "${tarballs[@]}"; do upload "$t" application/gzip; done
upload "$TMP/SHA256SUMS.txt" text/plain

echo ">> Published to https://github.com/$GITHUB_REPO/releases/tag/$TAG"
