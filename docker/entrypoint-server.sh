#!/bin/sh
#
# Entrypoint for the tcp-proxy-server image.
#
#   /config   server.yaml   (seeded from the tap's example if absent)
#   /certs    ca.crt, server.crt, server.key, edge-bundle.pem
#   /data     sticky assignments + session snapshots (persist this)
#   /logs     rotating log files
#
# The seeded config is rewritten for those locations: the shipped example uses
# paths relative to the working directory (config/pki, ./data, ./logs), which
# would land inside the container's filesystem and vanish on re-create.
set -e

CONFIG=${CONFIG:-/config/server.yaml}

if [ ! -f "$CONFIG" ]; then
  if cp /opt/tcp-proxy/server.yaml.example "$CONFIG" 2>/dev/null; then
    sed -i \
      -e 's#config/pki/#/certs/#g' \
      -e 's#dir: \./data#dir: /data#' \
      -e 's#logDir: \./logs#logDir: /logs#' \
      -e 's#bind: 127\.0\.0\.1#bind: 0.0.0.0#' \
      "$CONFIG"
    echo "[entrypoint] seeded $CONFIG — edit it on the host, then restart"
    echo "[entrypoint] NOTE: the actuator now binds 0.0.0.0 inside the container;"
    echo "[entrypoint]       publish it to loopback only (-p 127.0.0.1:9000:9000)."
  else
    echo "[entrypoint] ERROR: $CONFIG is missing and could not be created." >&2
    echo "[entrypoint] Mount a writable directory at /config." >&2
    exit 1
  fi
fi

# Fail early and legibly rather than deep inside a TLS stack trace.
for f in ca.crt server.crt server.key; do
  if [ ! -f "/certs/$f" ]; then
    echo "[entrypoint] ERROR: /certs/$f not found. Generate a development PKI with:" >&2
    echo "[entrypoint]   docker/tcp-proxy-server.sh gen-certs" >&2
    exit 1
  fi
done

exec "$@"
