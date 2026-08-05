# tcp-proxy — Implementation Plan

A reverse-tunneling system that exposes services running on a private machine (behind
NAT/firewall) to the public internet — the way ngrok/Cloudflare Tunnel work. The primary
use case: expose a **local MCP server** so an external agent (e.g. ChatGPT) can reach it
for live tests and demos.

---

## 1. Goals & non-goals

**Goals**
- A public **server** that accepts external traffic and routes it to the right client.
- A local **client** that dials *out* to the server (works behind NAT) and forwards
  traffic to a local upstream service.
- Public protocols supported at the server edge: **HTTP/1.1, HTTP/2, HTTPS
  (PEM bundle), and low-level raw TCP**. (HTTP/3 is explicitly out of scope.)
- Multiple concurrent clients, each service addressed by a **unique id**:
  - HTTP(S): `https://proxy.acme.com/{uuid}/...` → path after `/{uuid}` is forwarded to the upstream.
  - Raw TCP: server **auto-assigns a public port** bound to the `{uuid}`.
- **Sticky ids**: a client keeps the *same* uuid / public TCP port across reconnects.
- **Keep-alive** via heartbeats; graceful reconnect.
- **No database** — all state persisted to the local filesystem.
- YAML configuration on both sides.
- Strong observability (structured logs, metrics, live session view).
- Java 26, modern concurrency (virtual threads), robust unit + integration tests.

**Non-goals (v1)**
- No web dashboard UI (a read-only JSON status endpoint is in scope; a UI is not).
- No horizontal scale-out of the server across nodes (single-node; state is local FS).
- No end-to-end encryption *inside* the tunnel beyond the TLS/mTLS transport (the tunnel
  link itself is mTLS-encrypted; the public edge terminates TLS).

---

## 2. Locked decisions

| Decision | Choice | Rationale |
|---|---|---|
| Public protocol termination | **Netty** (server edge) | Only practical way to serve HTTP/1.1 **+ HTTP/2** + TLS + raw TCP in one process. The JDK has **no server-side HTTP/2**. (HTTP/3 out of scope.) |
| Client I/O model | **Pure JDK + virtual threads** | Client is a pure byte-pump; blocking thread-per-stream on Loom is simple and scales. |
| Client ↔ server auth | **mTLS** | Each client presents a certificate the server validates; strongest option, no shared secret to leak. |
| Build | **Maven**, multi-module | Ubiquitous, stable, good multi-module story. |
| Runtime | **Java 26** (`/opt/homebrew/opt/openjdk@26/...`) | Verified: `openjdk 26.0.2`. |
| Storage | **Filesystem** (YAML/JSON files) | Requirement: no DB. |

---

## 3. Architecture overview

```
                 PUBLIC INTERNET                          PRIVATE MACHINE
                                                   (same host as the target service)

   ChatGPT / curl / any TCP client
             │
   ┌─────────┼───────────────────────────┐          ┌──────────────────────────┐
   │         ▼        tcp-proxy SERVER    │          │      tcp-proxy CLIENT     │
   │  ┌───────────────┐                   │          │                          │
   │  │ Public edge   │  HTTP/1,2,3 + TLS │          │  ┌────────────────────┐  │
   │  │ (Netty)       │  raw TCP ports    │          │  │ Tunnel connection  │  │
   │  └───────┬───────┘                   │          │  │ (mTLS, multiplexed)│  │
   │          │ extract {uuid}, normalize │          │  └─────────┬──────────┘  │
   │          ▼                           │          │            │             │
   │  ┌───────────────┐   multiplexed     │  mTLS    │            ▼             │
   │  │ Session router│◄──────────────────┼──────────┼──► logical streams       │
   │  │ + registry    │   tunnel link     │  (dial   │            │             │
   │  └───────────────┘   (one per client)│   out)   │            ▼             │
   │          ▲                           │          │   connect localhost:port │
   │          │ heartbeat / flow-control  │          │            │             │
   └──────────┼───────────────────────────┘          └────────────┼────────────┘
              │                                                    ▼
        persisted to FS                                   Local upstream service
        (sessions, ports)                                 (e.g. MCP server :8080)
```

**Key idea — multiplexing.** The client makes **one persistent outbound mTLS connection**
to the server. Every external connection/request becomes a **logical stream** identified by
a `streamId` over that link (HTTP/2-style framing). The server terminates the public
protocol, extracts the `{uuid}`, and pumps normalized bytes over a stream; the client
forwards those bytes to `localhost:port` and streams the response back. **The client never
parses HTTP** — all HTTP semantics live in the server edge. This decouples "public protocol"
from "tunnel protocol" and keeps the client a pure TCP tunnel, exactly as specified.

---

## 4. Tunnel wire protocol

A compact binary framing over the mTLS byte stream. All integers big-endian.

```
Frame:
  ┌────────┬──────┬───────┬──────────┬──────────┬───────────────┐
  │ magic  │ ver  │ type  │ flags    │ streamId │ length │ payld │
  │ 2 B    │ 1 B  │ 1 B   │ 1 B      │ 4 B      │ 4 B    │ N B   │
  └────────┴──────┴───────┴──────────┴──────────┴──────────┴─────┘
  magic = 0x54 0x50 ("TP"); streamId = 0 for connection-level control frames.
```

**Frame types**

| Type | Direction | Purpose |
|---|---|---|
| `HELLO` | client→server | Handshake: client id (mac-address), protocol version, capabilities. (Identity is also bound by the mTLS cert.) |
| `HELLO_ACK` | server→client | Accept/reject, negotiated params, server time. |
| `REGISTER` | client→server | Declare a service (name, kind=http/tcp, upstream host/port, settings). |
| `REGISTER_ACK` | server→client | Returns assigned `uuid` (http) and/or **auto-assigned public port** (tcp). |
| `UNREGISTER` | client→server | Tear down a service mapping. |
| `STREAM_OPEN` | server→client | A new external connection arrived; carries `streamId` + target service ref. |
| `STREAM_DATA` | both | Payload bytes for a stream. |
| `STREAM_CLOSE` | both | Half/most-close of a stream (FIN). |
| `STREAM_RESET` | both | Abnormal close (RST) with an error code. |
| `WINDOW_UPDATE` | both | Per-stream flow-control credit (see below). |
| `PING` / `PONG` | both | Heartbeat / RTT measurement / idle keep-alive. |
| `GOODBYE` | both | Graceful shutdown with reason. |

**Flow control.** Per-stream credit windows (like HTTP/2) so a single slow/fast stream
can't starve others or blow up memory. A sender may only transmit up to its remaining
window; the peer replenishes with `WINDOW_UPDATE` as it drains. A connection-level window
bounds total in-flight bytes.

**Codec.** Implemented as a shared `tunnel-protocol` module: `Frame` (sealed interface +
records per type), a `FrameEncoder`/`FrameDecoder`. On the server side these plug into a
Netty pipeline; on the client side they run over a blocking `SocketChannel` read/write loop
on virtual threads. One codec, two hosts.

---

## 5. Server design (`tcp-proxy-server`, Netty)

### 5.1 Listeners
1. **Tunnel listener** — accepts client tunnel connections over **mTLS**. One channel per
   client; carries the multiplexed protocol from §4. This is the only inbound port clients use.
2. **Public HTTP(S) listener** — Netty pipeline that terminates **HTTP/1.1 and HTTP/2**
   over TLS. **ALPN** selects H1 vs H2 on the same port. TLS uses the configured **PEM
   bundle** (cert chain + private key).
3. **Dynamic TCP listeners** — one bound server port per TCP-kind `{uuid}`, allocated from a
   configured port range at `REGISTER` time and released on disconnect.

### 5.2 HTTP request flow
1. Receive request `https://proxy.acme.com/{uuid}/rest/of/path?q=1`.
2. Split the first path segment as `{uuid}`; look it up in the **session registry** →
   `(clientChannel, service)`. Unknown/expired uuid → `404`.
3. **Path rewrite** — strip the `/{uuid}` prefix → upstream path `/rest/of/path?q=1`
   (remaining path + query forwarded to the upstream root).
4. **Header rewrite** —
   - **Host**: if the service defines `host` in its config, set the upstream `Host` to that
     value (an explicit override). **Otherwise forward the original incoming `Host`** unchanged.
   - Always add **`X-Forwarded-For`** (the public caller's client IP),
     **`X-Forwarded-Host`** (the original request host), **`X-Forwarded-Proto`**, and
     **`X-Tunnel-Uuid`**.
5. Serialize the normalized request as **HTTP/1.1 bytes**, open a `streamId`, send
   `STREAM_OPEN` + `STREAM_DATA` frames to the owning client.
6. Client connects to `localhost:port`, writes the bytes, reads the HTTP/1.1 response, streams it
   back as `STREAM_DATA`. The server relays the response to the public caller **in whatever
   protocol they used** (Netty re-encodes to H2 as needed). Public H2 is thus transparently
   downgraded to HTTP/1.1 at the origin — standard reverse-proxy behavior.

> **Resolved:** path = strip `/{uuid}`, forward the remainder. `Host` override comes from the
> service's `host` config; when absent, the original `Host` is forwarded. Client IP is always
> propagated via `X-Forwarded-For`. Implemented behind a `pathRewrite`/`headerRewrite`
> strategy so it stays easy to tune.

### 5.3 Raw TCP flow
1. At `REGISTER` (kind=tcp), allocate a free port `P` from `server.tcp.portRange`; bind a
   listener; map `P → {uuid}`.
2. Each inbound connection on `P` → new `streamId`, `STREAM_OPEN` to the client. Bytes are
   pumped verbatim both ways. No parsing. Connection close ↔ `STREAM_CLOSE`.

### 5.4 Session registry
- In-memory source of truth: `uuid → SessionEntry{clientId, serviceName, kind, upstream, publicPort?, createdAt, lastSeen, counters}`.
- **mTLS** authenticates every client at connect; the cert's identity is bound to `clientId`.
- **Sticky ids**: the mapping is keyed by `(clientId, serviceName)` and persisted. On
  reconnect/re-`REGISTER`, the server returns the **same** uuid and reserves the **same**
  public TCP port if still free (falling back to a new port only on conflict, logged loudly).
  This keeps demo URLs/bookmarks stable across client restarts.
- Idle/expired sessions reaped by the heartbeat monitor; TCP ports held for the sticky owner
  during a grace window, then released back to the pool.
- Persisted to the filesystem (§8) for observability and warm restart.

### 5.5 Heartbeat / keep-alive
- Server sends `PING` on idle; expects `PONG` within `heartbeat.timeout`. Missed N in a row →
  close the tunnel, reap sessions, release ports. RTT is recorded as a metric.

---

## 6. Client design (`tcp-proxy-client`, JDK + virtual threads)

- Loads YAML config (§7.2). `client.id` defaults to the machine **MAC address**.
- Opens the mTLS tunnel to the server, sends `HELLO`, then a `REGISTER` per configured
  service. Stores the returned `uuid`/`publicPort` correlation locally (§8).
- For each `STREAM_OPEN`: spawn a **virtual thread** that opens a blocking socket to the
  local upstream on **`localhost:port`**, then two pump loops copy bytes stream↔socket until
  either side closes. Per-service `settings` (e.g. `connection-timeout`, `keep-alive`) are
  applied to that socket. (The service's `host` is HTTP-only metadata used by the *server*
  for `Host`-header rewrite, not a dial target.)
- Sends `PING`/responds to `PONG`; on link loss, **reconnects with exponential backoff +
  jitter** and re-registers. The server returns the same (sticky) uuid/port, and the client
  reconciles it against its persisted correlations.
- Pure TCP: the client never inspects HTTP. It just moves bytes.

---

## 7. Configuration (YAML, both sides)

Parsed with Jackson (`jackson-dataformat-yaml`) into immutable `record` config models;
validated on startup with clear error messages.

### 7.1 Server (`server.yaml`)
```yaml
server:
  tunnel:
    bind: 0.0.0.0
    port: 9443
    mtls:
      trustStorePem: /etc/tcp-proxy/ca.pem        # CA that signs client certs
      certPem:       /etc/tcp-proxy/server-cert.pem
      keyPem:        /etc/tcp-proxy/server-key.pem
  http:
    bind: 0.0.0.0
    port: 443
    tls:
      pemBundle: /etc/tcp-proxy/edge-bundle.pem    # public edge cert chain + key
    protocols: [http1, http2]                      # ALPN selects H1 vs H2 on the same port
    publicHost: proxy.acme.com
  tcp:
    bind: 0.0.0.0
    portRange: "20000-20999"                       # auto-assign pool for tcp uuids
  heartbeat:
    interval: 15000
    timeout:  45000
  storage:
    dir: /var/lib/tcp-proxy
  observability:
    logDir: /var/log/tcp-proxy
    logJson: false                                  # true => JSON (logstash) encoder
    actuator:
      enabled: true
      bind: 127.0.0.1                               # private management interface
      port: 9000                                    # /actuator/health|sessions|metrics|info
```

### 7.2 Client (`client.yaml`) — matches the requested shape
```yaml
client:
  id: {mac-address}            # optional; auto-detected if omitted
  server:
    host: proxy.acme.com
    port: 9443
    mtls:
      trustStorePem: /etc/tcp-proxy/ca.pem
      certPem:       /etc/tcp-proxy/client-cert.pem
      keyPem:        /etc/tcp-proxy/client-key.pem
  heartbeat: { interval: 15000 }
services:
  - name: Http Server
    kind: http
    port: 8080                    # local port the client dials on localhost
    host: web.hostname.acme.com   # overrides the upstream `Host` header (omit => forward original Host)
    settings:
      - { name: connection-timeout, value: 10000 }
  - name: TCP Service
    kind: tcp
    port: 7655
    settings:
      - { name: keep-alive, value: true }
```

---

## 8. Storage (filesystem, no DB)

```
<storage.dir>/
  server/
    sessions/<uuid>.yaml          # one file per active mapping (uuid, client, upstream, port)
    ports.yaml                    # tcp port-pool allocation snapshot
  events.log.jsonl                # append-only session lifecycle events (open/close/reap)
<client storage>/
  correlations.yaml               # service-name -> {uuid, publicPort} learned from the server
```

- Writes are atomic (write-temp + `ATOMIC_MOVE`) to survive crashes.
- On restart the server can reload `sessions/` for reporting; live routing is re-established
  when clients reconnect and re-`REGISTER`.

---

## 9. Logging & observability

### 9.1 Logging — SLF4J + Logback (canonical)
- **SLF4J is the only logging API** used across all modules; **Logback** is the single runtime
  binding. Any transitive logging bridge that would compete (`log4j`, `commons-logging`,
  `java.util.logging` fan-in) is **excluded** and redirected via the SLF4J bridges
  (`jul-to-slf4j`, `log4j-over-slf4j`) — see §11.2.
- Console + rolling file appenders; an optional **JSON** encoder (`logstash-logback-encoder`)
  for machine-readable logs. Every log line carries `clientId`, `uuid`, `streamId` via **MDC**.
- Netty's internal logger is pinned to SLF4J (`InternalLoggerFactory.setDefaultFactory(Slf4JLoggerFactory)`).

### 9.2 State / actuator endpoint (active sessions)
The server exposes an **actuator-style management HTTP endpoint** (Netty, bound to a private
management address/port — not the public edge) so operators can visualize live state:

| Path | Returns |
|---|---|
| `GET /actuator/health` | Liveness/readiness (tunnel listener up, port-pool status). |
| `GET /actuator/sessions` | **Active sessions**: connected clients, their services, uuids, assigned public ports, bytes-in/out, open stream count, last-heartbeat/RTT, uptime. |
| `GET /actuator/sessions/{uuid}` | Detail for one session incl. recent stream events. |
| `GET /actuator/metrics` | Micrometer metrics (Prometheus exposition format). |
| `GET /actuator/info` | Build/version, config summary (non-secret). |

> We do **not** pull in Spring Boot for this — it's a lightweight, hand-rolled actuator-style
> surface over Netty + Micrometer, mirroring the familiar `/actuator/*` conventions.

### 9.3 Metrics & event log
- **Metrics** via **Micrometer** (Prometheus registry), surfaced at `/actuator/metrics`:
  active tunnels, streams, bytes, heartbeat RTT, errors, port-pool utilization.
- `events.log.jsonl` records every stream open/close with bytes-in/out and duration — the
  durable audit trail behind `/actuator/sessions`.

---

## 10. Concurrency model

- **Server edge**: Netty event loops (non-blocking) for public + tunnel I/O; no blocking
  work on event-loop threads. Bounded queues + flow-control back-pressure.
- **Client**: **virtual threads** (one per stream pump) + **structured concurrency**
  (`StructuredTaskScope`) so a failed leg cancels its sibling cleanly.
- **Scoped values** carry `clientId`/`uuid`/`streamId` context without thread-locals.
- Immutable `record`s + sealed types for frames/config; explicit ownership of buffers to
  avoid leaks (Netty `ByteBuf` ref-counting discipline).

---

## 11. Modules & build (Maven, Java 26)

```
tcp-proxy/                 (parent POM; <release>26</release>)
├── tcp-proxy-protocol     frames, codec, constants   (no Netty dep leakage in the API)
├── tcp-proxy-common       config models, YAML loader, logging, mTLS/PEM helpers, ids
├── tcp-proxy-server       Netty edge, router, registry, listeners, storage, status
├── tcp-proxy-client       JDK tunnel client, virtual-thread pumps, correlations store
└── tcp-proxy-it           integration tests spanning server+client end-to-end
```

**Toolchain bootstrap** (must be exported during every build/run):
```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@26/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
```

### 11.1 Key dependencies
- Netty: `netty-codec-http`, `netty-codec-http2`, `netty-handler` (TLS/mTLS), `netty-transport`.
- Jackson `jackson-dataformat-yaml`.
- **SLF4J + Logback** (logging — §9.1); SLF4J bridges `jul-to-slf4j`, `log4j-over-slf4j`.
- Micrometer (`micrometer-core`, `micrometer-registry-prometheus`).
- Tests: JUnit 5, AssertJ, Mockito, Awaitility; Netty test harness.

### 11.2 Dependency hygiene — aligned versions via BOMs + `<exclusions>`
- **Single source of truth**: pin versions in the parent POM `<dependencyManagement>`, importing
  official **BOMs** where available (`netty-bom`, `jackson-bom`, `micrometer-bom`,
  `junit-bom`) so every module resolves the same versions.
- **Resolve conflicts with the Maven `<exclusions>` directive**, not version guesswork. Concretely:
  - Exclude any transitive **logging binding/bridge** that competes with Logback
    (`commons-logging`, `log4j`/`log4j-core`, `slf4j-jdk14`, `slf4j-log4j12`, `logback` pulled
    at an off-version) and re-route through the SLF4J bridges — one binding on the classpath, always.
  - Exclude duplicate/off-version transitive copies of `slf4j-api`, `jackson-*`, and Netty
    sub-artifacts so the BOM-managed version is the only one present.
- **Enforcement in CI**: `maven-enforcer-plugin` with **`dependencyConvergence`** and
  **`banDuplicateClasses`** rules fails the build on version skew or a stray second logging
  binding — making misalignment a build error, not a runtime surprise. `mvn dependency:tree`
  and `dependency:analyze` are the go-to diagnostics when a rule trips.

> Prefer **stable** Java 26 APIs. If a preview API (e.g. any still-preview structured
> concurrency surface) is used, enable `--enable-preview` in compiler + surefire/failsafe;
> otherwise keep it off for a clean release build.

---

## 12. Testing strategy

- **Unit**: frame codec round-trips (property/fuzz on random frames), path-rewrite rules,
  config parsing/validation, port-pool allocation, mTLS context construction, backoff logic.
- **Integration** (`tcp-proxy-it`, in-process server + client on ephemeral ports):
  - HTTP/1.1 round-trip through `/{uuid}/...` with path rewrite; asserts `Host` override when
    `host` is set and original-`Host` passthrough when it isn't; `X-Forwarded-For/Host/Proto`.
  - HTTP/2 public caller (ALPN) → HTTP/1.1 origin.
  - Raw TCP echo through an auto-assigned port; concurrent streams; large payloads.
  - **Sticky ids**: reconnect returns the same uuid and re-binds the same public TCP port.
  - Heartbeat timeout → session reap + port release; client reconnect + re-register.
  - Flow-control back-pressure (slow reader) doesn't stall other streams.
  - mTLS: rejects unknown/expired client certs.
- **Concurrency/soak**: many simultaneous streams/clients; assert no buffer leaks
  (Netty leak detector = PARANOID in tests) and bounded memory.
- Coverage gate (JaCoCo) on the protocol/router/registry core.

---

## 13. Delivery milestones

| # | Milestone | Outcome |
|---|---|---|
| M0 | Scaffold | Parent POM + 5 modules, Java 26 build, config loading, logging, CI. |
| M1 | Tunnel link | mTLS handshake, `HELLO`/`REGISTER`, frame codec, heartbeat; echo over one stream. |
| M2 | Raw TCP proxy | Dynamic port assignment, end-to-end byte tunnel, concurrent streams, flow control. |
| M3 | HTTP/1.1 proxy | `/{uuid}/...` routing + path/`Host` rewrite + `X-Forwarded-*`, end-to-end. |
| M4 | HTTP/2 | Public H2 termination via ALPN over the PEM edge (→ H1 origin). |
| M5 | Persistence + observability | FS session store, **sticky-id store**, `events.log.jsonl`, **`/actuator/*`** (health, sessions, metrics, info), Micrometer. |
| M6 | Hardening | Reconnect/backoff, sticky-port reclaim, reaping, leak checks, full test suite + soak, docs. |

---

## 14. Resolved decisions

1. **Path rewrite** — strip the `/{uuid}` prefix; forward the remaining path + query to the
   upstream root.
2. **Client IP + host propagation** — always add `X-Forwarded-For` (client IP) and
   `X-Forwarded-Host/Proto`. The upstream `Host` is overridden by the service's `host` config
   when present; otherwise the original incoming `Host` is forwarded unchanged.
3. **Sticky ids** — a client keeps the same uuid / public TCP port across reconnects, keyed by
   `(clientId, serviceName)` and persisted on the server.
4. **HTTP/3 out of scope** — support **HTTP/1.1 + HTTP/2** only (ALPN on the TLS edge). No QUIC
   dependency.
5. **`host` semantics** — HTTP-only metadata used by the server to override the `Host` header
   at forward time. The client always dials the local service on `localhost:port`.
```
