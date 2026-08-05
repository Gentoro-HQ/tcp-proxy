# Contributing to tcp-proxy

Thanks for your interest in improving tcp-proxy! This document explains how to build the
project, the standards we hold changes to, and how to submit them.

By participating you agree to abide by our [Code of Conduct](CODE_OF_CONDUCT.md).

## Getting started

Requirements:

- **Java 26** (the build pins `--release 26`)
- **Maven 3.9+**
- **OpenSSL 3.x** (only needed to generate development certificates)

```bash
export JAVA_HOME=/path/to/jdk-26
export PATH="$JAVA_HOME/bin:$PATH"

make build      # clean compile + unit tests + jars
make verify     # everything, including the end-to-end integration tests
make certs      # generate a local development PKI (config/pki)
```

`make help` lists all developer tasks. The module layout and architecture are described in
[README.md](README.md) and [docs/IMPLEMENTATION_PLAN.md](docs/IMPLEMENTATION_PLAN.md).

## Development workflow

1. **Fork** the repository and create a topic branch from `main`
   (`git checkout -b fix/short-description`).
2. Make your change with tests.
3. Run `make verify` locally — it must pass, including the enforcer dependency-convergence rules.
4. Open a Pull Request against `main`, filling in the PR template.

Keep pull requests focused: one logical change per PR is much easier to review than a large
mixed one.

## Coding standards

- **Match the surrounding code.** Follow existing naming, package structure, and comment density.
- **Document intent inline.** Public types/methods carry Javadoc; non-obvious logic gets a short
  comment explaining *why*, not *what*.
- **Prefer immutability and modern Java** — records, sealed types, pattern matching, virtual
  threads — consistent with the existing code.
- **No new logging frameworks.** Log through SLF4J only (Logback is the single binding). Any
  transitive competing binding must be excluded — see the dependency-hygiene rules in
  [docs/IMPLEMENTATION_PLAN.md](docs/IMPLEMENTATION_PLAN.md) §11.2.
- **Keep dependencies aligned.** Pin versions via the parent POM BOMs; resolve conflicts with
  Maven `<exclusions>`. The `maven-enforcer` `dependencyConvergence` rule will fail the build on
  version skew.

## Tests

- **Unit tests** (`*Test`) run under Surefire; **integration tests** (`*IT`) run under Failsafe in
  the `tcp-proxy-it` module.
- New behavior needs tests. Bug fixes should include a regression test.
- Networking tests must bind to **ephemeral ports** (`0`) and clean up their resources.
- Run the full suite with `make verify` before pushing.
- Touching anything under `scripts/` that publishes a release? Run
  `make test-release` — it exercises those scripts against a mock GitHub API.
  `bash -n` only parses and will not catch runtime faults.

## Releasing

Version bumps, tagging, triggering, verifying, and rolling back are documented
in [RELEASING.md](RELEASING.md).

## Commit messages

- Write clear, imperative-mood subject lines (e.g. "Add SSE backpressure test").
- Reference issues where relevant (`Fixes #123`).
- Sign off your commits (`git commit -s`) to certify the
  [Developer Certificate of Origin](https://developercertificate.org/).

## Reporting bugs and requesting features

Use the GitHub issue templates. For **security vulnerabilities, do not open a public issue** —
follow [SECURITY.md](SECURITY.md) instead.

## License

By contributing, you agree that your contributions will be licensed under the
[Apache License 2.0](LICENSE), consistent with the rest of the project.
