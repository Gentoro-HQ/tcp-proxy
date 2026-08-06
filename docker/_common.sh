#!/usr/bin/env bash
#
# Shared helpers for tcp-proxy-server.sh / tcp-proxy-client.sh.
# Sourced, never executed directly. Callers set: ROLE, IMAGE, NAME, CONTAINERFILE.
set -euo pipefail

# Container engine: podman by default, docker works too (ENGINE=docker).
ENGINE=${ENGINE:-podman}

# Everything a developer provides from outside lives under one directory, so a
# single mount root covers both services on the same machine:
#
#   $TCP_PROXY_HOME/config   client.yaml, server.yaml
#   $TCP_PROXY_HOME/certs    ca.crt, server.crt/key, client.crt/key, edge-bundle.pem
#   $TCP_PROXY_HOME/data     server: sticky assignments + session snapshots
#   $TCP_PROXY_HOME/logs     server: rotating log files
TCP_PROXY_HOME=${TCP_PROXY_HOME:-$HOME/tcp-proxy}
CONFIG_DIR=${CONFIG_DIR:-$TCP_PROXY_HOME/config}
CERTS_DIR=${CERTS_DIR:-$TCP_PROXY_HOME/certs}

# A user-defined network gives containers DNS by container name, which is how
# the client reaches a server container (see FORWARD in docs/CONTAINERS.md).
NETWORK=${NETWORK:-tcp-proxy}

# `no` (default), `always`, `unless-stopped` — passed straight to --restart.
RESTART_POLICY=${RESTART_POLICY:-no}

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)

die() { echo "error: $*" >&2; exit 1; }
info() { echo "==> $*"; }

require_engine() {
  command -v "$ENGINE" >/dev/null 2>&1 || die "$ENGINE not found in PATH"
}

# running | stopped | absent
container_state() {
  if [ -n "$($ENGINE ps    --quiet --filter "name=^${NAME}$")" ]; then echo running
  elif [ -n "$($ENGINE ps -a --quiet --filter "name=^${NAME}$")" ]; then echo stopped
  else echo absent
  fi
}

ensure_network() {
  $ENGINE network exists "$NETWORK" 2>/dev/null || {
    info "creating network $NETWORK"
    $ENGINE network create "$NETWORK" >/dev/null
  }
}

# Prints the caller's header comment (everything after the shebang, up to the
# first line of code), so the usage text lives next to the script it describes.
cmd_help() {
  awk 'NR>1 && /^#/ { sub(/^# ?/, ""); print; next } NR>1 { exit }' "$1"
}

cmd_build() {
  require_engine
  info "building $IMAGE from $CONTAINERFILE"
  $ENGINE build -t "$IMAGE" -f "$REPO_ROOT/$CONTAINERFILE" "$REPO_ROOT"
}

cmd_stop() {
  require_engine
  case "$(container_state)" in
    absent)  info "$NAME is not present" ;;
    stopped) info "$NAME is already stopped" ;;
    running) info "stopping $NAME"; $ENGINE stop "$NAME" >/dev/null ;;
  esac
}

cmd_restart() {
  require_engine
  if [ "$(container_state)" = absent ]; then
    cmd_start
  else
    info "restarting $NAME"
    $ENGINE restart "$NAME" >/dev/null
    cmd_status
  fi
}

# Drops the container but never the mounted config/certs/data.
cmd_rm() {
  require_engine
  [ "$(container_state)" = absent ] && { info "$NAME is not present"; return; }
  info "removing container $NAME (mounted data is untouched)"
  $ENGINE rm -f "$NAME" >/dev/null
}

# Needed after changing ports, env vars or mounts — `restart` reuses the old ones.
cmd_recreate() {
  cmd_rm
  cmd_start
}

cmd_status() {
  require_engine
  local state
  state=$(container_state)
  echo "container: $NAME ($state)"
  echo "image:     $IMAGE"
  echo "config:    $CONFIG_DIR"
  echo "certs:     $CERTS_DIR"
  [ "$state" = running ] && $ENGINE ps --filter "name=^${NAME}$" \
    --format 'ports:     {{.Ports}}'
  return 0
}

cmd_logs() {
  require_engine
  [ "$(container_state)" = absent ] && die "$NAME is not present — run '$0 start' first"
  $ENGINE logs "$@" "$NAME"
}

# Interactive shell: inside the running container when there is one, otherwise a
# throwaway container with the same mounts (useful to inspect a crash-looping config).
cmd_shell() {
  require_engine
  if [ "$(container_state)" = running ]; then
    $ENGINE exec -it "$NAME" bash
  else
    info "$NAME is not running — starting a throwaway shell with the same mounts"
    $ENGINE run --rm -it --entrypoint bash \
      -v "$CONFIG_DIR:/config" -v "$CERTS_DIR:/certs" "$IMAGE"
  fi
}
