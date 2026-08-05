#!/usr/bin/env bash
#
# Generates a development PKI for tcp-proxy into config/pki:
#   - ca.crt / ca.key           self-signed CA (trust anchor for both sides)
#   - server.crt / server.key   server identity (SAN: localhost, 127.0.0.1)
#   - client.crt / client.key   client identity for mTLS
#   - edge-bundle.pem           public HTTPS edge bundle (server cert chain + key)
#
# Private keys are PKCS#8 (`BEGIN PRIVATE KEY`), as required by the code.
# Requires OpenSSL 3.x (LibreSSL's `openssl` on macOS may lack -extfile SAN support;
# prefer Homebrew's: /opt/homebrew/opt/openssl@3/bin/openssl).
set -euo pipefail

# Prefer Homebrew's OpenSSL 3.x (macOS ships LibreSSL, which handles SAN extfiles differently).
if [ -x /opt/homebrew/opt/openssl@3/bin/openssl ]; then
  OPENSSL=/opt/homebrew/opt/openssl@3/bin/openssl
elif [ -x /usr/local/opt/openssl@3/bin/openssl ]; then
  OPENSSL=/usr/local/opt/openssl@3/bin/openssl
else
  OPENSSL=openssl
fi

# Output dir: first CLI arg, else $PKI_OUT, else the repo's config/pki (dev default).
# The override lets the script run from a read-only install (e.g. a Homebrew Cellar),
# writing certs into a user-writable directory instead.
if [ "${1:-}" != "" ]; then
  OUT="$1"
elif [ "${PKI_OUT:-}" != "" ]; then
  OUT="$PKI_OUT"
else
  OUT="$(cd "$(dirname "$0")/.." && pwd)/config/pki"
fi
mkdir -p "$OUT"
cd "$OUT"

echo "Generating dev PKI in $OUT (using $OPENSSL)"

# CA
$OPENSSL genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out ca.key
$OPENSSL req -x509 -new -key ca.key -sha256 -days 3650 -subj "/CN=tcp-proxy-dev-ca" -out ca.crt

# Server (tunnel + public edge)
cat > server.ext <<'EOF'
subjectAltName = DNS:localhost, IP:127.0.0.1
extendedKeyUsage = serverAuth
EOF
$OPENSSL genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out server.key
$OPENSSL req -new -key server.key -subj "/CN=localhost" -out server.csr
$OPENSSL x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -sha256 -days 3650 -extfile server.ext -out server.crt

# Client (mTLS identity)
cat > client.ext <<'EOF'
subjectAltName = DNS:tcp-proxy-client
extendedKeyUsage = clientAuth
EOF
$OPENSSL genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out client.key
$OPENSSL req -new -key client.key -subj "/CN=tcp-proxy-dev-client" -out client.csr
$OPENSSL x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -sha256 -days 3650 -extfile client.ext -out client.crt

# Public edge bundle
cat server.crt server.key > edge-bundle.pem

rm -f server.csr client.csr server.ext client.ext ca.srl
echo "Done. Files:"
ls -1
