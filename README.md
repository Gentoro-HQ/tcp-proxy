# tcp-proxy

A reverse-tunnel that exposes services running on a private machine (behind NAT/firewall) to the
public internet — the way ngrok/Cloudflare Tunnel work. The client dials **out** to a public
server over mTLS and all inbound public traffic is multiplexed back down that one connection.
Primary use case: expose a **local MCP server** so an external agent (e.g. ChatGPT) can reach it
for live tests and demos.

See [docs/IMPLEMENTATION_PLAN.md](docs/IMPLEMENTATION_PLAN.md) for the full design.

## Features

- **Public edge protocols:** HTTP/1.1, HTTP/2 (ALPN), HTTPS from a PEM bundle, and low-level raw TCP.
- **Streaming / SSE (MCP Streamable HTTP):** responses are relayed **incrementally** — Server-Sent
  Events reach the caller in real time (not buffered until close), over both HTTP/1.1 and HTTP/2,
  for GET and POST, with per-stream **credit-based flow control** (`WINDOW_UPDATE`) for backpressure.
- **Routing:** HTTP via `https://host/{uuid}/...` (the `/{uuid}` prefix is stripped and the rest
  forwarded); raw TCP via an **auto-assigned public port** per service.
- **Header rewrite:** `Host` overridden by the service's `host` config (else the original Host is
  forwarded), plus `X-Forwarded-For` (client IP), `X-Forwarded-Host/Proto`, and `X-Tunnel-Uuid`.
- **Sticky ids:** a client keeps the same uuid / public TCP port across reconnects.
- **mTLS** between client and server; **heartbeats** keep the link warm; **exponential-backoff** reconnect.
- **No database** — sticky assignments, session snapshots, and an event log persist on the filesystem.
- **Observability:** SLF4J + Logback (MDC `clientId`/`uuid`/`streamId`) and an actuator-style endpoint
  (`/actuator/health|sessions|metrics|info`) to visualize active sessions and scrape Prometheus metrics.

## Modules

| Module | Role |
|---|---|
| `tcp-proxy-protocol` | Tunnel wire protocol: frame model + codec (no Netty in the API) |
| `tcp-proxy-common` | Config models, YAML loading, PEM/mTLS helpers, utilities |
| `tcp-proxy-server` | Netty public edge, mTLS tunnel, session registry, storage, actuator |
| `tcp-proxy-client` | Pure JDK + virtual-thread tunnel client |
| `tcp-proxy-it` | End-to-end integration tests (HTTP/1.1, HTTP/2, raw TCP, sticky, actuator) |

## Install (Homebrew)

Each bundle ships a minimal Java 26 runtime, so **no Java install is required**:

```bash
brew tap Gentoro-HQ/tcp-proxy
brew trust Gentoro-HQ/tcp-proxy    # recent Homebrew gates third-party taps
brew install tcp-proxy-server      # and/or: brew install tcp-proxy-client
```

First run — both commands from the same directory, since the shipped config
refers to its certificates by relative path:

```bash
tcp-proxy-gen-certs                # development PKI into ./config/pki
tcp-proxy-server                   # or: tcp-proxy-server /path/to/server.yaml
```

New here? **[docs/GETTING_STARTED.md](docs/GETTING_STARTED.md)** walks through
installing, configuring mTLS and certificates, and every field of both YAML
files.

See [homebrew/README.md](homebrew/README.md) for how the tap is built, and
[RELEASING.md](RELEASING.md) for cutting, triggering, and rolling back releases.

## Build

Requires **Java 26** and Maven.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@26/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
mvn verify
```

This compiles all modules, runs unit + integration tests, and produces runnable shaded jars:
`tcp-proxy-server/target/tcp-proxy-server-*.jar` and `tcp-proxy-client/target/tcp-proxy-client-*.jar`.

## Run (local demo)

```bash
# 1. Generate a development PKI (CA + server + client certs)
./scripts/gen-dev-certs.sh

# 2. Start the server
java -jar tcp-proxy-server/target/tcp-proxy-server-1.0.0-SNAPSHOT.jar config/server.yaml

# 3. Point config/client.yaml at your local service port, then start the client
java -jar tcp-proxy-client/target/tcp-proxy-client-1.0.0-SNAPSHOT.jar config/client.yaml
```

## Run (containers)

Both services also run in containers — no source tree, jar, or Java on the host:

```bash
docker/tcp-proxy-server.sh build && docker/tcp-proxy-server.sh gen-certs
docker/tcp-proxy-server.sh start
docker/tcp-proxy-client.sh build && docker/tcp-proxy-client.sh start
```

Configuration and certificates come from `~/tcp-proxy/{config,certs}` on the host and survive
restarts. See **[docs/CONTAINERS.md](docs/CONTAINERS.md)** for the directory layout, port
options, and how the client reaches services outside its container.

The client logs the assigned `uuid` (and public port for tcp services). Reach an HTTP service at
`https://localhost:8443/{uuid}/...`, and watch live state at
`http://127.0.0.1:9000/actuator/sessions`.

## Contributing

Contributions are welcome! Please read [CONTRIBUTING.md](CONTRIBUTING.md) for the build/test
workflow and coding standards, and abide by our [Code of Conduct](CODE_OF_CONDUCT.md). To report a
security vulnerability, follow [SECURITY.md](SECURITY.md) — do not open a public issue.

## Notes / v1 limitations

- **Request bodies are aggregated** at the edge before being forwarded (fine for MCP's single
  JSON-RPC POST bodies); the **response** side is fully streaming. Bidirectional request *streaming*
  to the origin is not needed by MCP and is not implemented.
- HTTP exchanges use `Connection: close` to the upstream, so each public request maps to one fresh
  upstream connection (no upstream keep-alive pooling).
- Single-node server (state is local; no multi-node clustering).

## License

Licensed under the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for third-party attributions.
