# Homebrew distribution

> Cutting a release, bumping versions, triggering pipelines, and rolling back
> are documented in [RELEASING.md](../RELEASING.md). This file covers how the
> bundles and formulas themselves are put together.

This directory holds the source of truth for tcp-proxy's Homebrew formulas and
the pieces that produce installable bundles. Each bundle is **self-contained**:
it ships a minimal Java 26 runtime (built with `jlink`) alongside the shaded
jar, so users do **not** need Java installed.

```
homebrew/Formula/tcp-proxy-server.rb   formula template (server)
homebrew/Formula/tcp-proxy-client.rb   formula template (client)
scripts/build-dist.sh                  builds per-platform bundles + sha256
scripts/render-formulas.py             fills templates with version + sha256
scripts/publish-github-release.sh      creates the Release, uploads bundles
scripts/sync-tap.sh                    renders formulas, pushes them to the tap
.github/workflows/release.yml          release pipeline (all four platforms)
bitbucket-pipelines.yml                CI + the Linux half of the release
```

## Repos

| What | Where |
| --- | --- |
| Source + releases | `https://github.com/Gentoro-HQ/tcp-proxy` |
| Homebrew tap | `https://github.com/Gentoro-HQ/homebrew-tcp-proxy` |

The tap repo holds a `Formula/` directory and nothing else — no code. Homebrew
requires the `homebrew-` name prefix; users still type `brew tap Gentoro-HQ/tcp-proxy`.

## Two publishers, one release

macOS bundles can only be built on macOS, and **Bitbucket Cloud has no hosted
macOS runners** (self-hosted only). So the work is split:

- **GitHub Actions** builds all four platforms and owns the release end to end.
- **Bitbucket Pipelines** builds the two Linux bundles, mirrors the tag to
  GitHub, and attaches its bundles to the same Release.

Both call the same two scripts, which are written to tolerate that:

- `publish-github-release.sh` creates the Release only if it is missing,
  replaces same-named assets, and **merges** `SHA256SUMS.txt` with the copy
  already attached — so a Linux-only run never drops the macOS checksums.
- `sync-tap.sh` reads the checksums back **off the Release** (not off a local
  `dist/`) and updates the tap only once all four platforms are present.
  Otherwise it logs what is missing and exits 0. Whichever pipeline finishes
  last is the one that publishes the formulas.

## One-time setup

**GitHub** — repo settings of `Gentoro-HQ/tcp-proxy`:
- Actions **variable** `HOMEBREW_TAP_REPO` = `Gentoro-HQ/homebrew-tcp-proxy` (optional; this is the default)
- Actions **secret** `HOMEBREW_TAP_TOKEN` = a PAT with `contents:write` on the **tap**

Without the secret, the tap step is skipped; grab the rendered formulas from the
workflow's `build/tap/Formula/` output and commit them by hand.

**Bitbucket** — Repository settings → Pipelines → Repository variables:
- `GITHUB_TOKEN` (**secured**) = a PAT with `contents:write` on **both** repos
- `GITHUB_REPO` = `Gentoro-HQ/tcp-proxy` (optional; this is the default)
- `TAP_REPO` = `Gentoro-HQ/homebrew-tcp-proxy` (optional; this is the default)

## Cutting a release

```bash
git tag v1.0.0
git push origin v1.0.0        # and/or push it to Bitbucket
```

Then, per platform: build the bundle → attach it to the Release → update the tap
when the last one lands. `Release` also accepts a manual `workflow_dispatch` run
with an existing tag, which is the way to re-publish a platform that failed.

### Build locally (single platform)

```bash
VERSION=1.0.0 ./scripts/build-dist.sh
python3 scripts/render-formulas.py 1.0.0   # writes build/tap/Formula/*.rb
```

### Publish by hand

```bash
export GITHUB_TOKEN=ghp_...                # contents:write on both repos
./scripts/publish-github-release.sh v1.0.0 # uploads whatever is in dist/
./scripts/sync-tap.sh v1.0.0               # no-op until all four platforms exist
```

## What users run

```bash
brew tap Gentoro-HQ/tcp-proxy
brew trust Gentoro-HQ/tcp-proxy    # recent Homebrew refuses untrusted third-party taps
brew install tcp-proxy-server      # or tcp-proxy-client, or both
tcp-proxy-gen-certs                # dev PKI into ./config/pki (server bundle only)
tcp-proxy-server                   # uses the etc config, or pass your own path
```

The last two must run from the same working directory: the shipped
`server.yaml` refers to its certificates as `config/pki/*`, which is why
`tcp-proxy-gen-certs` defaults there.

## Notes

- **Java 26 pin.** Because the runtime is bundled per-platform via `jlink`, the
  formula has no `depends_on "openjdk"` and always runs the exact Java the app
  was built against. The tradeoff is a larger download (tens of MB per bundle).
- **jlink module set.** `build-dist.sh` unions `jdeps --print-module-deps` with
  a curated superset (TLS, HTTP, JMX, XML, `jdk.unsupported` for Netty). If a
  bundle ever fails at runtime with `NoClassDefFoundError` on a `java.*`/`jdk.*`
  class, add that module to `BASE_MODULES` in `build-dist.sh`.
- **No shipped certs.** The dev PKI under `config/pki/` is never packaged. Users
  generate their own with `tcp-proxy-gen-certs`.
