#!/usr/bin/env bash
#
# Build and run the tcp-proxy server in a container.
#
#   docker/tcp-proxy-server.sh build        build the image
#   docker/tcp-proxy-server.sh gen-certs    development PKI into $CERTS_DIR
#   docker/tcp-proxy-server.sh start        start (seeds server.yaml on first run)
#   docker/tcp-proxy-server.sh stop|restart|recreate|rm|status|logs|shell
#
# Configuration and certificates are provided from the host and survive
# re-creation — see docs/CONTAINERS.md.
set -euo pipefail

ROLE=server
IMAGE=${IMAGE:-localhost/tcp-proxy-server:1.0.0}
NAME=${NAME:-tcp-proxy-server}
CONTAINERFILE=docker/Containerfile.server

# shellcheck source=docker/_common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/_common.sh"

DATA_DIR=${DATA_DIR:-$TCP_PROXY_HOME/data}
LOGS_DIR=${LOGS_DIR:-$TCP_PROXY_HOME/logs}

# Host-side ports. The container-side ports are the shipped server.yaml
# defaults; if you change them there, change them here too.
TUNNEL_PORT=${TUNNEL_PORT:-9443}     # clients dial out here (mTLS)
HTTP_PORT=${HTTP_PORT:-8443}         # public HTTPS edge
ACTUATOR_PORT=${ACTUATOR_PORT:-9000} # published to loopback only
# Raw-tcp services get an auto-assigned public port from server.yaml's
# `portRange`. Publishing 1000 ports is slow, so only a slice is exposed by
# default; widen it here and narrow `portRange` to match. Set TCP_RANGE= (empty)
# to publish none — hence `-` rather than `:-`, which would ignore an empty value.
TCP_RANGE=${TCP_RANGE-20000-20009}

cmd_gen_certs() {
  require_engine
  mkdir -p "$CERTS_DIR"
  if [ -f "$CERTS_DIR/ca.crt" ] && [ "${FORCE:-0}" != 1 ]; then
    die "$CERTS_DIR/ca.crt already exists. Re-generating mints a NEW CA and
       invalidates every issued client certificate. Set FORCE=1 to proceed."
  fi
  info "generating development PKI into $CERTS_DIR"
  $ENGINE run --rm -v "$CERTS_DIR:/certs" --entrypoint tcp-proxy-gen-certs "$IMAGE" /certs
  info "server uses ca.crt + server.crt/key + edge-bundle.pem;"
  info "clients need ca.crt + client.crt/key from the same directory."
}

cmd_start() {
  require_engine
  case "$(container_state)" in
    running) info "$NAME is already running"; return ;;
    stopped) info "starting existing container $NAME"; $ENGINE start "$NAME" >/dev/null; cmd_status; return ;;
  esac

  mkdir -p "$CONFIG_DIR" "$CERTS_DIR" "$DATA_DIR" "$LOGS_DIR"
  [ -f "$CERTS_DIR/ca.crt" ] || die "no certificates in $CERTS_DIR — run '$0 gen-certs' first"
  ensure_network

  # One array, never empty: macOS still ships bash 3.2, where expanding an
  # empty array under `set -u` is an "unbound variable" error.
  local args=(
    -d --name "$NAME"
    --network "$NETWORK"
    --restart "$RESTART_POLICY"
    -p "${TUNNEL_PORT}:9443"
    -p "${HTTP_PORT}:8443"
    -p "127.0.0.1:${ACTUATOR_PORT}:9000"
    -v "$CONFIG_DIR:/config"
    -v "$CERTS_DIR:/certs"
    -v "$DATA_DIR:/data"
    -v "$LOGS_DIR:/logs"
  )
  [ -n "$TCP_RANGE" ] && args+=(-p "${TCP_RANGE}:${TCP_RANGE}")

  info "starting $NAME"
  $ENGINE run "${args[@]}" "$IMAGE" >/dev/null

  cmd_status
  echo "actuator:  http://127.0.0.1:${ACTUATOR_PORT}/actuator/health"
}

case "${1:-help}" in
  build)     cmd_build ;;
  gen-certs) cmd_gen_certs ;;
  start)     cmd_start ;;
  stop)      cmd_stop ;;
  restart)   cmd_restart ;;
  recreate)  cmd_recreate ;;
  rm)        cmd_rm ;;
  status)    cmd_status ;;
  logs)      shift; cmd_logs "${@:--f}" ;;
  shell)     cmd_shell ;;
  help|-h|--help)
    cmd_help "$0" ;;
  *) die "unknown command '$1' (try: $0 help)" ;;
esac
