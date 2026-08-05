#!/usr/bin/env python3
"""Fill the Homebrew formula templates with a release version + per-platform sha256.

Reads:  homebrew/Formula/*.rb            (templates with REPLACE_WITH_* placeholders)
        dist/SHA256SUMS.txt              (lines: "<sha256>  <tarball-name>")
Writes: <out-dir>/Formula/*.rb           (ready to commit to the tap repo)

Usage:  scripts/render-formulas.py <version> [--dist dist] [--out build/tap]
        e.g. scripts/render-formulas.py 1.0.0
"""
import argparse
import pathlib
import re
import sys

PLATFORMS = ["darwin-arm64", "darwin-amd64", "linux-arm64", "linux-amd64"]


def load_shasums(dist: pathlib.Path) -> dict[str, str]:
    sums: dict[str, str] = {}
    f = dist / "SHA256SUMS.txt"
    if not f.exists():
        sys.exit(f"error: {f} not found (run scripts/build-dist.sh on each platform first)")
    for line in f.read_text().splitlines():
        line = line.strip()
        if not line:
            continue
        sha, name = line.split()[0], line.split()[-1]
        sums[name] = sha
    return sums


def render(template: pathlib.Path, version: str, sums: dict[str, str]) -> str:
    text = template.read_text()
    component = template.stem  # tcp-proxy-server / tcp-proxy-client

    # Version: v1.0.0 first (tag), then bare 1.0.0.
    text = text.replace("v1.0.0", f"v{version}").replace("1.0.0", version)

    for plat in PLATFORMS:
        tarball = f"{component}-{version}-{plat}.tar.gz"
        placeholder = f"REPLACE_WITH_{plat.replace('-', '_')}_SHA256"
        if placeholder not in text:
            continue
        sha = sums.get(tarball)
        if not sha:
            sys.exit(f"error: no sha256 for {tarball} in SHA256SUMS.txt")
        text = text.replace(placeholder, sha)

    leftover = re.findall(r"REPLACE_WITH_\w+", text)
    if leftover:
        sys.exit(f"error: unresolved placeholders in {template.name}: {sorted(set(leftover))}")
    return text


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("version")
    ap.add_argument("--dist", default="dist")
    ap.add_argument("--out", default="build/tap")
    args = ap.parse_args()

    repo = pathlib.Path(__file__).resolve().parent.parent
    src = repo / "homebrew" / "Formula"
    dist = repo / args.dist
    out = (repo / args.out) / "Formula"
    out.mkdir(parents=True, exist_ok=True)

    sums = load_shasums(dist)
    for template in sorted(src.glob("*.rb")):
        rendered = render(template, args.version, sums)
        dest = out / template.name
        dest.write_text(rendered)
        print(f"rendered {dest.relative_to(repo)}")


if __name__ == "__main__":
    main()
