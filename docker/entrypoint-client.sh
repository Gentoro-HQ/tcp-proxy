#!/bin/sh
#
# Entrypoint for the tcp-proxy-client image.
#
#   /config   client.yaml            (seeded from the tap's example if absent)
#   /certs    ca.crt, client.crt, client.key
#
# The client dials both the tunnel server and its upstream services over
# `localhost` (ClientStream connects to localhost:<service.port>, and the tunnel
# TLS handshake verifies the hostname it dialed). Anything living outside this
# container therefore has to be republished onto the container's localhost:
#
#   HOST_PORTS="9870,8080"                     same port on the container host
#   FORWARD="9443:tcp-proxy-server:9443,..."   explicit local:host:port targets
#
# FORWARD is also how you reach a tunnel server whose certificate is issued for
# `localhost`: the client dials localhost, socat carries the bytes onward.
set -e

CONFIG=${CONFIG:-/config/client.yaml}

if [ ! -f "$CONFIG" ]; then
  if cp /opt/tcp-proxy/client.yaml.example "$CONFIG" 2>/dev/null; then
    sed -i 's#config/pki/#/certs/#g' "$CONFIG"
    echo "[entrypoint] seeded $CONFIG — edit it on the host, then restart"
  else
    echo "[entrypoint] ERROR: $CONFIG is missing and could not be created." >&2
    echo "[entrypoint] Mount a writable directory at /config." >&2
    exit 1
  fi
fi

forward() { # local_port target_host target_port
  echo "[entrypoint] forwarding localhost:$1 -> $2:$3"
  socat "TCP-LISTEN:$1,fork,reuseaddr,bind=127.0.0.1" "TCP:$2:$3" &
}

for p in $(echo "$HOST_PORTS" | tr ',' ' '); do
  [ -n "$p" ] && forward "$p" "${HOST_GATEWAY:-host.containers.internal}" "$p"
done

for spec in $(echo "$FORWARD" | tr ',' ' '); do
  [ -n "$spec" ] || continue
  lport=${spec%%:*}; rest=${spec#*:}; rhost=${rest%:*}; rport=${rest##*:}
  if [ "$lport" = "$spec" ] || [ -z "$rhost" ] || [ -z "$rport" ]; then
    echo "[entrypoint] WARNING: ignoring malformed FORWARD entry '$spec'" >&2
    continue
  fi
  forward "$lport" "$rhost" "$rport"
done

# exec so the JVM becomes PID 1 and `podman stop` delivers SIGTERM to it.
exec "$@"
