# Security Policy

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues.**

Instead, use one of the following private channels:

1. **GitHub Security Advisories** — open a private report via the repository's
   *Security → Report a vulnerability* tab (preferred).
2. **Email** — `afigsantos@gmail.com` with the subject line `tcp-proxy security`.

Please include:

- A description of the vulnerability and its impact
- Steps to reproduce (a minimal proof-of-concept is ideal)
- Affected version(s) / commit
- Any suggested remediation

We aim to acknowledge reports within **3 business days** and to provide a remediation plan or fix
timeline within **10 business days**. We will coordinate a disclosure date with you and credit you
in the release notes unless you prefer to remain anonymous.

## Supported Versions

This project is pre-1.0; security fixes are applied to the latest `main`. Once releases are cut,
this table will track supported lines.

| Version | Supported |
|---------|-----------|
| `main`  | ✅        |

## Security Model & Considerations

tcp-proxy intentionally exposes services running on a private machine to the public internet.
Operators should understand the trust boundaries:

- **mutual TLS is required** on the tunnel. Only clients presenting a certificate signed by the
  server's configured CA can register and expose services. Protect the CA and client keys.
- The **public HTTP(S) edge** and **auto-assigned TCP ports** are reachable by anyone who can
  reach the server. The exposed upstream service is responsible for its own authentication and
  authorization — the tunnel does not add access control in front of it.
- The proxy forwards `X-Forwarded-For` / `X-Forwarded-Host` / `X-Forwarded-Proto`. Do not trust
  these headers if a request could reach the upstream by a path other than the proxy.
- **Never commit private keys.** The development PKI under `config/pki/` is git-ignored. The
  certificates under `tcp-proxy-it/src/test/resources/pki/` are throwaway fixtures for tests only
  and must never be used in production.

## Hardening recommendations

- Terminate the public edge behind a firewall that only opens the ports you intend to expose.
- Use short-lived client certificates and rotate the CA periodically.
- Run the server as an unprivileged user and restrict the actuator endpoint to a private
  interface (the default binds it to `127.0.0.1`).
