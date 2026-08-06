# Running tcp-proxy in containers

Both services ship as container images so a developer can run them without a
source tree, without a jar, and without Java on the host: the images install
`tcp-proxy-server` / `tcp-proxy-client` from the Homebrew tap, and the tap's
tarballs bundle their own Java 26 runtime.

Everything you provide from outside — configuration, certificates, server state
— lives in one directory on the host and is mounted in, so containers can be
stopped, recreated or rebuilt without losing anything.

Examples use `podman`; Docker works too (`export ENGINE=docker`).

## Layout of the host directory

`$TCP_PROXY_HOME` defaults to `~/tcp-proxy` and is where you keep the
certificate material:

```
~/tcp-proxy/
├── config/            mounted at /config
│   ├── server.yaml    seeded from the tap's example on first start
│   └── client.yaml    seeded from the tap's example on first start
├── certs/             mounted at /certs
│   ├── ca.crt         trust anchor for both sides
│   ├── server.crt     server identity  ┐
│   ├── server.key                      ├ server only
│   ├── edge-bundle.pem  public HTTPS edge cert + key ┘
│   ├── client.crt     client identity  ┐ client only
│   └── client.key                      ┘
├── data/              mounted at /data — server: sticky ids, session snapshots
└── logs/              mounted at /logs — server: rotating log files
```

Point somewhere else with `TCP_PROXY_HOME=/path/to/dir`, or override
`CONFIG_DIR` / `CERTS_DIR` / `DATA_DIR` / `LOGS_DIR` individually.

Both services can share one `$TCP_PROXY_HOME` on a developer machine — the
config files and certificate names don't collide. In a real deployment they are
separate machines, and the client only needs `ca.crt`, `client.crt`,
`client.key`.

## Build the images

From the repository root (the build context has to be the root — the
Containerfiles `COPY` their entrypoint out of `docker/`):

```bash
docker/tcp-proxy-server.sh build
docker/tcp-proxy-client.sh build
```

or directly:

```bash
podman build -t tcp-proxy-server:1.0.0 -f docker/Containerfile.server .
podman build -t tcp-proxy-client:1.0.0 -f docker/Containerfile.client .
```

Each build is two stages: Homebrew's image installs the formula, then only the
resulting Cellar is copied into an `ubuntu:22.04` runtime (matching glibc, so
the bundled JRE runs unchanged). That takes the images from ~3.4 GB to ~150 MB.

## Run the server

```bash
docker/tcp-proxy-server.sh gen-certs   # development PKI into ~/tcp-proxy/certs
docker/tcp-proxy-server.sh start
docker/tcp-proxy-server.sh logs
```

`gen-certs` runs the PKI generator that ships inside the image, so no OpenSSL is
needed on the host. It refuses to overwrite an existing `ca.crt` — regenerating
mints a **new CA** and invalidates every client certificate already issued (set
`FORCE=1` if that is genuinely what you want). For anything but local
development, use certificates from your own CA instead.

First start seeds `~/tcp-proxy/config/server.yaml` from the tap's example and
rewrites its paths for the container: `config/pki/*` becomes `/certs/*`,
`./data` becomes `/data`, `./logs` becomes `/logs`, and the actuator's bind
address becomes `0.0.0.0` (it is published to host loopback only). Edit the file
on the host and `restart`.

Published ports, all overridable:

| Env | Default | Purpose |
|---|---|---|
| `TUNNEL_PORT` | 9443 | clients dial out here (mTLS) |
| `HTTP_PORT` | 8443 | public HTTPS edge, `https://host:8443/{uuid}/...` |
| `ACTUATOR_PORT` | 9000 | published on 127.0.0.1 only |
| `TCP_RANGE` | 20000-20009 | public ports for raw-tcp services; `TCP_RANGE=` publishes none |

The container-side ports are the shipped `server.yaml` defaults. If you change
ports in the YAML, change the env vars to match. `TCP_RANGE` must also match
`server.tcp.portRange` in the YAML — publishing the full 1000-port default range
is slow, so both are trimmed by default.

## Run the client

```bash
docker/tcp-proxy-client.sh start
docker/tcp-proxy-client.sh logs        # the assigned uuid is logged on registration
```

First start seeds `~/tcp-proxy/config/client.yaml` with its mTLS paths pointed
at `/certs`. Edit it — at minimum the tunnel server host/port and the local
service ports — then `restart`.

Set `client.id` to a stable value. It keys the sticky uuid on the server, and a
container gets a **new MAC address every time it is re-created**, so the
auto-detected default would hand you a different public URL each time.

### Reaching services outside the container

The client dials both the tunnel server and its upstream services over
`localhost` (`ClientStream` connects to `localhost:<service.port>`, and the
tunnel handshake verifies the hostname it dialed). Anything living elsewhere has
to be republished onto the container's localhost — two env vars do that:

```bash
# a service on your host machine, e.g. a local MCP server on 9870
HOST_PORTS=9870 docker/tcp-proxy-client.sh start

# a server running in another container on the same network
FORWARD=9443:tcp-proxy-server:9443 docker/tcp-proxy-client.sh start

# both, comma-separated
HOST_PORTS=9870 FORWARD=9443:tcp-proxy-server:9443 docker/tcp-proxy-client.sh start
```

`FORWARD` entries are `local_port:target_host:target_port`. It is also the
answer when the tunnel server's certificate is issued for `localhost` and you
need to reach it under a different name — the client dials `localhost`, so
hostname verification passes, and socat carries the bytes onward. The proper fix
is a server certificate with the right SAN:

```
subjectAltName = DNS:tunnel.example.com, DNS:localhost, IP:127.0.0.1
```

with `client.server.host` set to that name, and no `FORWARD` at all.

## Both services on one machine

```bash
docker/tcp-proxy-server.sh build && docker/tcp-proxy-client.sh build
docker/tcp-proxy-server.sh gen-certs
docker/tcp-proxy-server.sh start
HOST_PORTS=9870 FORWARD=9443:tcp-proxy-server:9443 docker/tcp-proxy-client.sh start
```

Both containers join the `tcp-proxy` network (created on demand, override with
`NETWORK=`), which gives them DNS by container name. Point a service in
`client.yaml` at port 9870, and it is reachable at
`https://localhost:8443/{uuid}/...` with the uuid from the client log. Watch
live state at `http://127.0.0.1:9000/actuator/sessions`.

## Command reference

Both scripts accept the same verbs:

| Command | Effect |
|---|---|
| `build` | build the image from the repository root |
| `start` | start the container, or a stopped one; seeds config on first run |
| `stop` | stop it, keeping the container |
| `restart` | restart in place — picks up config file edits |
| `recreate` | remove and re-run — needed after changing ports, env vars or mounts |
| `rm` | remove the container; mounted config, certs and data are untouched |
| `status` | state, image, mount paths, published ports |
| `logs` | follow the log (`logs --tail 50` etc. passes through) |
| `shell` | shell inside the running container, or a throwaway one with the same mounts |

`docker/tcp-proxy-server.sh` additionally has `gen-certs`.

Other environment variables: `ENGINE` (`podman`/`docker`), `IMAGE`, `NAME`,
`NETWORK`, `RESTART_POLICY` (`no` by default; use `always` to start on boot).

## Notes

- Containers run as a non-root user (uid 1000). Mounted directories must be
  writable by it — creating them as your own user works under rootless podman.
- `restart` reuses the original `podman run` arguments. After changing
  `HOST_PORTS`, `FORWARD` or any published port, use `recreate`.
- `server.yaml` has a `publicHost` field that is parsed but never read by any
  code in this repo. Setting it has no effect.
- On macOS, `--network=host` refers to the podman machine VM, not your Mac. Use
  `HOST_PORTS` to reach services on the Mac.
