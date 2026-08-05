#!/usr/bin/env bash
#
# build-dist.sh — build self-contained, per-platform distribution tarballs for
# tcp-proxy-server and tcp-proxy-client, each bundling a minimal Java 26 runtime
# (via jlink) so the installed CLI has *no* external Java dependency.
#
# Produces, under dist/:
#   tcp-proxy-server-<version>-<os>-<arch>.tar.gz
#   tcp-proxy-client-<version>-<os>-<arch>.tar.gz
# and prints each file's sha256 (paste these into the Homebrew formulas).
#
# Each tarball's top-level layout (what the formula installs):
#   jre/                     minimal Java 26 runtime (jlink image, this platform)
#   <component>.jar          the shaded/runnable jar
#   share/<name>.yaml        example config
#   share/gen-dev-certs.sh   dev PKI generator (server only)
#
# Usage:
#   VERSION=1.0.0 ./scripts/build-dist.sh
#   ./scripts/build-dist.sh 1.0.0
#
# Requires: a Java 26 JDK (jlink + jdeps) on JAVA_HOME, Maven, tar.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO_ROOT"

VERSION="${1:-${VERSION:-}}"
if [ -z "$VERSION" ]; then
  echo "error: set VERSION (e.g. VERSION=1.0.0 $0) or pass it as arg 1" >&2
  exit 1
fi

JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@26/libexec/openjdk.jdk/Contents/Home}"
JLINK="$JAVA_HOME/bin/jlink"
JDEPS="$JAVA_HOME/bin/jdeps"
MVN="${MVN:-mvn}"
for tool in "$JLINK" "$JDEPS"; do
  [ -x "$tool" ] || { echo "error: not found/executable: $tool (check JAVA_HOME=$JAVA_HOME)" >&2; exit 1; }
done

# sha256: coreutils on Linux, the perl `shasum` on macOS. Slim Debian CI images
# ship the former and not the latter, so probe instead of assuming.
if command -v sha256sum >/dev/null 2>&1; then
  sha256() { sha256sum "$1" | awk '{print $1}'; }
elif command -v shasum >/dev/null 2>&1; then
  sha256() { shasum -a 256 "$1" | awk '{print $1}'; }
else
  echo "error: neither sha256sum nor shasum found" >&2; exit 1
fi

# --- platform tag -----------------------------------------------------------
os="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$os" in darwin) OS=darwin;; linux) OS=linux;; *) OS="$os";; esac
arch="$(uname -m)"
case "$arch" in arm64|aarch64) ARCH=arm64;; x86_64|amd64) ARCH=amd64;; *) ARCH="$arch";; esac
PLATFORM="$OS-$ARCH"

DIST="$REPO_ROOT/dist"
STAGE="$DIST/stage"
rm -rf "$DIST"; mkdir -p "$DIST" "$STAGE"

echo ">> Building jars (mvn -DskipTests package) ..."
"$MVN" -q -DskipTests package

# Resolve the actual jar names (finalName may differ from artifactId-version).
SERVER_JAR="$(ls tcp-proxy-server/target/tcp-proxy-server-*.jar | grep -v -E 'sources|javadoc|original' | head -1)"
CLIENT_JAR="$(ls tcp-proxy-client/target/tcp-proxy-client-*.jar | grep -v -E 'sources|javadoc|original' | head -1)"
[ -f "$SERVER_JAR" ] || { echo "error: server jar not found" >&2; exit 1; }
[ -f "$CLIENT_JAR" ] || { echo "error: client jar not found" >&2; exit 1; }

# --- jlink module set -------------------------------------------------------
# jdeps under-reports for reflection-heavy deps (Netty, Logback), so we union
# its result with a curated superset that covers TLS, HTTP, JMX, XML, and the
# sun.misc.Unsafe access Netty needs (jdk.unsupported).
BASE_MODULES="java.base,java.logging,java.naming,java.management,java.net.http,java.security.jgss,java.security.sasl,java.xml,jdk.crypto.ec,jdk.crypto.cryptoki,jdk.net,jdk.unsupported"

detect_modules() {
  local jar="$1" deps
  deps="$("$JDEPS" --multi-release 26 --ignore-missing-deps --print-module-deps "$jar" 2>/dev/null || true)"
  # union BASE_MODULES + detected, dedup, comma-join
  printf '%s,%s\n' "$BASE_MODULES" "$deps" | tr ',' '\n' | sed '/^$/d' | sort -u | paste -sd, -
}

build_runtime() {
  local jar="$1" out="$2" modules
  modules="$(detect_modules "$jar")"
  echo ">>   jlink modules: $modules"
  "$JLINK" \
    --add-modules "$modules" \
    --strip-debug --no-header-files --no-man-pages \
    --compress zip-6 \
    --output "$out/jre"
}

package_component() {
  local name="$1" jar="$2" cfg="$3" with_certs="$4"
  local dir="$STAGE/$name"
  echo ">> Packaging $name ($PLATFORM) ..."
  rm -rf "$dir"; mkdir -p "$dir/share"
  build_runtime "$jar" "$dir"
  cp "$jar" "$dir/$name.jar"
  cp "config/$cfg" "$dir/share/$cfg"
  if [ "$with_certs" = "yes" ]; then
    cp "scripts/gen-dev-certs.sh" "$dir/share/gen-dev-certs.sh"
    chmod +x "$dir/share/gen-dev-certs.sh"
  fi
  local tarball="$DIST/$name-$VERSION-$PLATFORM.tar.gz"
  tar -C "$STAGE" -czf "$tarball" "$name"
  local sha
  sha="$(sha256 "$tarball")"
  echo "$sha  $(basename "$tarball")" >> "$DIST/SHA256SUMS.txt"
  printf '   -> %s\n      sha256: %s\n' "$tarball" "$sha"
}

: > "$DIST/SHA256SUMS.txt"
package_component "tcp-proxy-server" "$SERVER_JAR" "server.yaml" "yes"
package_component "tcp-proxy-client" "$CLIENT_JAR" "client.yaml" "no"
rm -rf "$STAGE"

echo
echo ">> Done. Artifacts in dist/ :"
cat "$DIST/SHA256SUMS.txt"
echo
echo ">> Paste these sha256 values into homebrew/Formula/*.rb for platform: $PLATFORM"
