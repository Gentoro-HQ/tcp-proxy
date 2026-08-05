# Changelog

All notable changes to this project are documented here. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.0.0] - 2026-08-05

### Added
- Reverse-tunnel server and client (Maven multi-module, Java 26).
- Public edge over **HTTP/1.1** and **HTTP/2** (ALPN), HTTPS from a PEM bundle, and low-level
  **raw TCP** with an auto-assigned public port per service.
- Path routing `https://host/{uuid}/...` with Host override and `X-Forwarded-*` injection.
- **mutual TLS** between client and server; heartbeats and exponential-backoff reconnect.
- **Sticky ids**: a client keeps the same uuid / public port across reconnects.
- Native **streaming / Server-Sent Events (MCP Streamable HTTP)**: responses relay incrementally
  over HTTP/1.1 and HTTP/2, with per-stream credit-based flow control (`WINDOW_UPDATE`).
- Filesystem persistence (no database): sticky assignments, session snapshots, event log.
- Observability: SLF4J + Logback with MDC, and an actuator-style endpoint
  (`/actuator/health|sessions|metrics|info`).
- Developer `Makefile`, sample configs, and a development-certificate generator.
- Homebrew distribution: self-contained per-platform bundles (jlink Java 26) for
  macOS and Linux on arm64/amd64, published to the `Gentoro-HQ/homebrew-tcp-proxy` tap.

[Unreleased]: https://github.com/Gentoro-HQ/tcp-proxy/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/Gentoro-HQ/tcp-proxy/releases/tag/v1.0.0
