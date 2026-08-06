#!/usr/bin/env bash
#
# Build and run the tcp-proxy client in a container.
#
#   docker/tcp-proxy-client.sh build      build the image
#   docker/tcp-proxy-client.sh start      start (seeds client.yaml on first run)
#   docker/tcp-proxy-client.sh stop|restart|recreate|rm|status|logs|shell
#
# Configuration and certificates are provided from the host and survive
# re-creation — see docs/CONTAINERS.md.
set -euo pipefail

ROLE=client
IMAGE=${IMAGE:-localhost/tcp-proxy-client:1.0.0}
NAME=${NAME:-tcp-proxy-client}
CONTAINERFILE=docker/Containerfile.client

# shellcheck source=docker/_common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/_common.sh"

# The client dials everything over `localhost`, so endpoints that live
# elsewhere have to be republished onto the container's localhost:
#
#   HOST_PORTS="9870"                        service on the container host
#   FORWARD="9443:tcp-proxy-server:9443"     another container, or a remote host
#
# FORWARD is also the answer when the tunnel server's certificate is issued for
# `localhost`: the client dials localhost and socat carries it onward.
HOST_PORTS=${HOST_PORTS:-}
FORWARD=${FORWARD:-}

cmd_start() {
  require_engine
  case "$(container_state)" in
    running) info "$NAME is already running"; return ;;
    stopped) info "starting existing container $NAME"; $ENGINE start "$NAME" >/dev/null; cmd_status; return ;;
  esac

  mkdir -p "$CONFIG_DIR" "$CERTS_DIR"
  [ -f "$CERTS_DIR/ca.crt" ] || die "no ca.crt in $CERTS_DIR — copy the server's CA there
       (with the server in a container: docker/tcp-proxy-server.sh gen-certs)"
  ensure_network

  info "starting $NAME"
  $ENGINE run -d --name "$NAME" \
    --network "$NETWORK" \
    --restart "$RESTART_POLICY" \
    -e HOST_PORTS="$HOST_PORTS" \
    -e FORWARD="$FORWARD" \
    -v "$CONFIG_DIR:/config" \
    -v "$CERTS_DIR:/certs" \
    "$IMAGE" >/dev/null

  cmd_status
  echo "the assigned uuid appears in: $0 logs"
}

case "${1:-help}" in
  build)    cmd_build ;;
  start)    cmd_start ;;
  stop)     cmd_stop ;;
  restart)  cmd_restart ;;
  recreate) cmd_recreate ;;
  rm)       cmd_rm ;;
  status)   cmd_status ;;
  logs)     shift; cmd_logs "${@:--f}" ;;
  shell)    cmd_shell ;;
  help|-h|--help)
    cmd_help "$0" ;;
  *) die "unknown command '$1' (try: $0 help)" ;;
esac
