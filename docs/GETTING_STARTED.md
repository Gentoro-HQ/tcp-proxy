# Getting started with tcp-proxy

A guide for someone installing tcp-proxy for the first time: install it, get a
tunnel running, then replace the development certificates and configuration with
your own.

**What it does.** The **client** runs next to your local services and *dials out*
to the **server** over mutual TLS. The server exposes those services publicly —
HTTP(S) under `https://<server>:8443/{uuid}/...`, or raw TCP on an auto-assigned
port. Nothing needs to listen on the client's network, so this works from behind
NAT and firewalls.

- [Install](#install)
- [Quick start](#quick-start-5-minutes)
- [Where files live](#where-files-live)
- [How configuration is loaded](#how-configuration-is-loaded)
- [mTLS and certificates](#mtls-and-certificates)
- [Server configuration](#server-configuration)
- [Client configuration](#client-configuration)
- [Stable URLs and ports](#stable-urls-and-ports)
- [Operating](#operating)
- [Troubleshooting](#troubleshooting)

## Install

```bash
brew tap Gentoro-HQ/tcp-proxy
brew trust Gentoro-HQ/tcp-proxy    # recent Homebrew refuses untrusted third-party taps
brew install tcp-proxy-server      # the public edge
brew install tcp-proxy-client      # the side that sits next to your services
```

Install whichever side you need — they are separate formulas. Each bundle ships
its own minimal Java 26 runtime, so **you do not need a JVM installed**, and
nothing conflicts with any Java you already have. Bundles are ~40–50 MB.

Upgrading and removing:

```bash
brew update && brew upgrade tcp-proxy-server tcp-proxy-client
brew uninstall tcp-proxy-server tcp-proxy-client && brew untap gentoro-hq/tcp-proxy
```

Your edited configs in `$(brew --prefix)/etc/tcp-proxy/` are **not** overwritten
by an upgrade, and are left behind on uninstall.

## Quick start (5 minutes)

This gets a working tunnel on one machine using throwaway certificates.

```bash
mkdir -p ~/tcp-proxy-demo && cd ~/tcp-proxy-demo

# 1. development PKI -> ./config/pki (CA + server + client + edge bundle)
tcp-proxy-gen-certs

# 2. start the public edge
tcp-proxy-server &

# 3. start the client (exposes the services in the example config)
tcp-proxy-client &

# 4. see what got registered
curl -s http://127.0.0.1:9000/actuator/sessions
```

You should see two sessions: an `http` service (with a `uuid`) and a `tcp`
service (with a `publicPort` such as `20000`).

> **Run both commands from the same directory.** The shipped configs refer to
> certificates by *relative* path (`config/pki/*`), and `tcp-proxy-gen-certs`
> writes to `./config/pki` to match. Starting the server from a different
> directory produces `could not find certificate file`. Use absolute paths in
> your own config to remove the constraint entirely.

Reaching your services:

| Service kind | Reached at |
| --- | --- |
| `http` | `https://<server-host>:8443/{uuid}/<your-path>` |
| `tcp` | `<server-host>:<publicPort>` |

The `uuid` and `publicPort` come from `/actuator/sessions` (or the server log at
registration). Because the dev edge certificate is signed by your throwaway CA,
`curl` needs `--cacert config/pki/ca.crt` (or `-k`).

## Where files live

Paths below assume Apple Silicon Homebrew (`/opt/homebrew`); use `$(brew --prefix)`
if yours differs.

| Path | What |
| --- | --- |
| `/opt/homebrew/bin/tcp-proxy-server` | server launcher (wraps the bundled JRE) |
| `/opt/homebrew/bin/tcp-proxy-client` | client launcher |
| `/opt/homebrew/bin/tcp-proxy-gen-certs` | development PKI generator |
| `/opt/homebrew/etc/tcp-proxy/server.yaml` | your server config — **edit this one** |
| `/opt/homebrew/etc/tcp-proxy/client.yaml` | your client config — **edit this one** |
| `/opt/homebrew/opt/tcp-proxy-server/share/tcp-proxy-server/` | pristine example config + `gen-dev-certs.sh` |

The copies under `share/` are never modified, so they are a reliable reference
if you want to diff your config against the shipped example.

## How configuration is loaded

Both binaries take a single argument — the path to a YAML file:

```bash
tcp-proxy-server /path/to/server.yaml
tcp-proxy-client /path/to/client.yaml
```

With **no argument**, the Homebrew launcher falls back to the config in `etc`
(`/opt/homebrew/etc/tcp-proxy/server.yaml` or `client.yaml`). That is the only
default; there is no config search path and no environment-variable override.

Three things to know before you edit:

1. **Relative paths resolve against the working directory**, not the config
   file's location. For anything long-lived (a service unit, a container), use
   absolute paths for certificates and `storage.dir`.
2. **Unknown keys are silently ignored.** The loader is deliberately lenient, so
   a typo like `prot: 9443` does not error — the real field simply keeps its
   default (`0` for an `int`). If a setting seems to have no effect, check the
   spelling first.
3. **Validation happens at startup**, and failures are fatal with a message
   naming the file and the problem, e.g.
   `Invalid config in client.yaml: at least one service must be configured`.

## mTLS and certificates

### The trust model

The tunnel is **mutually authenticated TLS 1.3**. Both sides present a
certificate and validate the other against a CA:

| | Presents | Validates the peer against |
| --- | --- | --- |
| Server (`server.tunnel.mtls`) | `certPem` + `keyPem` | `trustStorePem` |
| Client (`client.server.mtls`) | `certPem` + `keyPem` | `trustStorePem` |

In the simplest setup both `trustStorePem` files are the same CA certificate.
mTLS is **mandatory** — there is no way to disable it, and startup fails if the
`mtls` block is missing.

The **public HTTPS edge** is separate and ordinary one-way TLS: it uses
`server.http.tls.pemBundle`, and browsers/`curl` validate it the normal way.
There is no reason for it to share a CA with the tunnel — see
[production certificates](#production-certificates).

### File format requirements

| Requirement | Detail |
| --- | --- |
| Private keys | **PKCS#8** PEM — the header must read `-----BEGIN PRIVATE KEY-----` |
| Key algorithms | EC, RSA, or Ed25519 |
| Certificates | PEM; `certPem` may contain a chain |
| `trustStorePem` | PEM with one or more CA certificates |
| `pemBundle` | certificate chain **and** private key concatenated in one file |

A traditional `-----BEGIN RSA PRIVATE KEY-----` (PKCS#1) or
`-----BEGIN EC PRIVATE KEY-----` (SEC1) key is rejected — but with a message
that points in the wrong direction:

```
Unsupported PKCS#8 private key (not EC/RSA/Ed25519)
```

It reads as "wrong algorithm", and it means "wrong *encoding*". The parser
matches the PEM label by substring, so `EC PRIVATE KEY` still matches
`PRIVATE KEY` and is then handed to a PKCS#8 decoder that cannot read it. If you
see this, convert the key rather than changing algorithms:

```bash
openssl pkcs8 -topk8 -nocrypt -in legacy.key -out pkcs8.key
```

Encrypted private keys are not supported — the loader expects an unencrypted
PKCS#8 file.

### Development certificates

`tcp-proxy-gen-certs` writes a complete throwaway PKI to `./config/pki` (pass a
path as `$1` to put it elsewhere):

| File | Purpose |
| --- | --- |
| `ca.crt` / `ca.key` | self-signed CA — the trust anchor for both sides |
| `server.crt` / `server.key` | server identity; **SAN: `localhost`, `127.0.0.1`** |
| `client.crt` / `client.key` | client identity for mTLS |
| `edge-bundle.pem` | `server.crt` + `server.key`, for the public HTTPS edge |

Certificates are EC P-256, valid 10 years. Fine for development; do not ship
them — the private keys are generated unencrypted on disk, and the CA can mint
a certificate for anything.

### Production certificates

> **The client verifies the server's hostname.** Whatever you put in
> `client.server.host` must appear in the server certificate's Subject
> Alternative Name. A certificate whose SAN says `not-localhost.test` fails
> against `host: localhost` with:
>
> ```
> SSLHandshakeException: (certificate_unknown)
> No subject alternative DNS name matching localhost found.
> ```
>
> A matching Common Name is **not** enough — modern TLS ignores CN. Include
> every name and IP clients will use (`DNS:tunnel.example.com`,
> `IP:203.0.113.10`).

A practical split:

- **Tunnel (`server.tunnel.mtls`)** — use a **private CA** you control. It
  decides which clients may connect, so a public CA is wrong here: it would let
  anyone with a certificate from that CA authenticate. Issue one client
  certificate per client, and keep `trustStorePem` limited to your own CA.
- **Public edge (`server.http.tls.pemBundle`)** — use a **public CA** such as
  Let's Encrypt, so ordinary clients trust it without extra configuration.

Building the edge bundle from a typical ACME output:

```bash
cat fullchain.pem privkey.pem > edge-bundle.pem
chmod 600 edge-bundle.pem
```

Order matters only in that the chain should come before the key; the loader
extracts the first certificate block and the first PKCS#8 key block.

Issuing a client certificate against your private CA:

```bash
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out client.key
openssl req -new -key client.key -subj "/CN=edge-client-01" -out client.csr
printf 'extendedKeyUsage = clientAuth\n' > client.ext
openssl x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -sha256 -days 365 -extfile client.ext -out client.crt
```

The client certificate needs no SAN — only the *server* is hostname-verified.

### Rotation and revocation

Certificates are read **once at startup**, so rotation means restarting the
process. Roll the CA by putting both the old and new CA certificates in
`trustStorePem` (it accepts multiple PEM blocks), restarting everything, then
removing the old one.

There is **no CRL or OCSP checking**. To revoke a client, remove its CA from the
trust store — or, if you issue per-client CAs, drop that CA. Plan for this: with
a single shared CA, the only revocation lever is reissuing everything.

## Server configuration

The file has one top-level `server:` block. Full example with every field:

```yaml
server:
  tunnel:                               # REQUIRED — where clients dial in
    bind: 0.0.0.0
    port: 9443
    mtls:                               # REQUIRED — mTLS cannot be disabled
      trustStorePem: /etc/tcp-proxy/pki/ca.crt
      certPem: /etc/tcp-proxy/pki/server.crt
      keyPem: /etc/tcp-proxy/pki/server.key

  http:                                 # optional — omit to disable the HTTP edge
    bind: 0.0.0.0
    port: 8443
    tls:
      pemBundle: /etc/tcp-proxy/pki/edge-bundle.pem
    protocols: [http1, http2]           # ALPN; omit http2 to force HTTP/1.1

  tcp:                                  # optional
    bind: 0.0.0.0
    portRange: "20000-20999"

  heartbeat:                            # optional
    interval: 15000
    timeout: 45000

  storage:                              # REQUIRED
    dir: /var/lib/tcp-proxy

  observability:                        # optional
    logDir: /var/log/tcp-proxy
    logJson: false
    actuator:
      enabled: true
      bind: 127.0.0.1
      port: 9000
```

| Field | Required | Default | Notes |
| --- | --- | --- | --- |
| `tunnel.bind` | no | `0.0.0.0` | interface for the mTLS listener |
| `tunnel.port` | yes | — | clients dial this |
| `tunnel.mtls.*` | **yes** | — | startup fails without it |
| `http` | no | — | omitted (or without `tls`) disables the HTTP edge entirely |
| `http.protocols` | no | both | `[http1, http2]`; ALPN picks per connection |
| `http.publicHost` | no | — | **currently unused by the code** — present in the schema but read nowhere; do not rely on it |
| `tcp.bind` | no | `0.0.0.0` | |
| `tcp.portRange` | no | `20000-20999` | public ports auto-assigned per tcp service; a malformed range fails at startup |
| `heartbeat.interval` | no | `15000` | ms between keep-alives |
| `heartbeat.timeout` | no | `45000` | ms before a silent client is dropped |
| `storage.dir` | **yes** | — | sticky assignments, session snapshots, event log |
| `observability.logDir` | no | — | |
| `observability.logJson` | no | `false` | structured logs for shipping |
| `observability.actuator.enabled` | no | `false` | disabled unless explicitly `true` |
| `observability.actuator.bind` | no | — | **keep on `127.0.0.1`** — the endpoint is unauthenticated |

### Ports to open

| Port | Exposure |
| --- | --- |
| `tunnel.port` (9443) | reachable by your clients |
| `http.port` (8443) | public, if you use http services |
| `tcp.portRange` (20000-20999) | public, if you use tcp services |
| `actuator.port` (9000) | **private** — never expose it |

## Client configuration

The whole document is the config: a `client:` block plus a `services:` list.

```yaml
client:
  id: edge-client-01          # optional; omit to auto-detect from the MAC address
  server:                     # REQUIRED
    host: tunnel.example.com  # must match a SAN in the server certificate
    port: 9443
    mtls:                     # REQUIRED
      trustStorePem: /etc/tcp-proxy/pki/ca.crt
      certPem: /etc/tcp-proxy/pki/client.crt
      keyPem: /etc/tcp-proxy/pki/client.key
  heartbeat:
    interval: 15000

services:                     # REQUIRED — at least one
  - name: MCP Server          # stable name; part of the sticky-id key
    kind: http
    port: 8080                # local port, dialed on localhost
    host: api.internal        # http only: overrides the upstream Host header
    settings:
      - name: connection-timeout
        value: 10000

  - name: TCP Service
    kind: tcp
    port: 7655
    settings:
      - name: keep-alive
        value: true
```

| Field | Required | Default | Notes |
| --- | --- | --- | --- |
| `client.id` | no | detected MAC address, else `host-<hostname>` | identifies the client; part of the sticky key |
| `client.server.host` | **yes** | — | must match the server certificate SAN |
| `client.server.port` | **yes** | — | the server's `tunnel.port` |
| `client.server.mtls.*` | **yes** | — | startup fails without it |
| `client.heartbeat.interval` | no | `15000` | ms |
| `services[].name` | **yes** | — | must be non-blank; stable across restarts |
| `services[].kind` | **yes** | — | exactly `http` or `tcp` |
| `services[].port` | **yes** | — | must be > 0; always dialed on `localhost` |
| `services[].host` | no | — | HTTP only. Setting it on a `tcp` service is a **fatal config error**, not a warning |

Services are always dialed on `localhost` — the client must run on the same host
as the service it exposes.

### Per-service settings

`settings` is an open-ended list, but only two names are read by the code today.
Anything else is accepted and ignored:

| Setting | Applies to | Type | Default | Effect |
| --- | --- | --- | --- | --- |
| `connection-timeout` | http + tcp | int (ms) | `10000` | timeout dialing the local service |
| `keep-alive` | http + tcp | bool | `false` | `SO_KEEPALIVE` on the local socket |

Both are applied per stream, when the client opens a connection to your local
service.

## Stable URLs and ports

A service's public `uuid` (and, for tcp, its public port) is **sticky**: the
server stores the assignment under `storage.dir` keyed by
`client.id` + `services[].name`, and restores it when that client reconnects.
So the URL survives client restarts, server restarts, and reconnects.

You lose stickiness — and get a fresh uuid and port — if you change
`client.id` or a service's `name`, or if `storage.dir` is wiped. In particular:

- Pin `client.id` explicitly in production. The default is derived from a MAC
  address, which changes if the NIC does, and falls back to the hostname.
- Put `storage.dir` on persistent storage. In a container, mount a volume.

## Operating

With `actuator.enabled: true`:

```bash
curl -s http://127.0.0.1:9000/actuator/health    # status, client/session counts
curl -s http://127.0.0.1:9000/actuator/sessions  # uuid + publicPort per service
curl -s http://127.0.0.1:9000/actuator/metrics   # Prometheus format
curl -s http://127.0.0.1:9000/actuator/info      # name + version
```

`/actuator/sessions` is the fastest way to find a service's public URL. The
endpoint is **unauthenticated** — bind it to `127.0.0.1` and reach it through
SSH or your orchestrator, never from the internet.

Both processes run in the foreground and shut down cleanly on `SIGTERM`, so they
drop straight into `launchd`, `systemd`, or a container without a wrapper.

## Troubleshooting

| Message | Cause |
| --- | --- |
| `Refusing to load formula ... from untrusted tap` | Run `brew trust Gentoro-HQ/tcp-proxy`. |
| `could not find certificate file: config/pki/server.crt` | Relative paths resolve against the working directory. Run from the directory holding `config/pki`, or use absolute paths. |
| `No subject alternative DNS name matching <host> found` | The server certificate's SAN does not include `client.server.host`. Reissue with the right SAN — CN is ignored. |
| `Unsupported PKCS#8 private key (not EC/RSA/Ed25519)` | Misleading: the key is PKCS#1/SEC1, not the wrong algorithm. Convert with `openssl pkcs8 -topk8 -nocrypt`. |
| `No PKCS#8 PRIVATE KEY block in <file>` | That file has no `PRIVATE KEY` block at all — usually `keyPem` pointing at a certificate by mistake. |
| `Failed building tunnel mTLS context` | A path in the `mtls` block is wrong or unreadable; the cause below it names the file. |
| `Invalid config in ...: server.tunnel.mtls is required` | mTLS is mandatory and cannot be turned off. |
| `Invalid config in ...: at least one service must be configured` | The client needs a non-empty `services:` list. |
| `Invalid config in ...: service 'X' is tcp but sets 'host'` | `host` is an HTTP-only Host override. |
| `Tunnel connection ... lost: Connection refused`, retrying | The server is not reachable. The client retries with exponential backoff — check `host`/`port` and that `tunnel.port` is open. |
| A setting appears to do nothing | Unknown YAML keys are silently ignored. Check the spelling against the tables above. |

For the release and packaging side, see [RELEASING.md](../RELEASING.md).
