# Releasing tcp-proxy

How a release is produced, versioned, triggered, verified, and undone.

Every release ships **self-contained** bundles: each tarball carries a minimal
Java 26 runtime built with `jlink`, so users need no JVM installed. Four
platforms × two components = **8 tarballs** per release, plus `SHA256SUMS.txt`.

- [Where things live](#where-things-live)
- [One-time setup](#one-time-setup)
- [Version management](#version-management)
- [Cutting a release](#cutting-a-release)
- [Triggering a release](#triggering-a-release)
- [Publishing by hand](#local--the-whole-thing-by-hand)
- [Verifying a release](#verifying-a-release)
- [Rolling back](#rolling-back)
- [Testing the release tooling](#testing-the-release-tooling)
- [Troubleshooting](#troubleshooting)

## Where things live

| What | Where |
| --- | --- |
| Source + releases | `github.com/Gentoro-HQ/tcp-proxy` |
| Homebrew tap | `github.com/Gentoro-HQ/homebrew-tcp-proxy` |
| Release pipeline | `.github/workflows/release.yml` (all four platforms) |
| CI + Linux bundles | `bitbucket-pipelines.yml` |

| Script | Does |
| --- | --- |
| `scripts/build-dist.sh` | builds this platform's bundles + `SHA256SUMS.txt` into `dist/` |
| `scripts/publish-github-release.sh` | creates/reuses the Release, uploads assets, merges checksums |
| `scripts/sync-tap.sh` | renders formulas from the Release's checksums, pushes them to the tap |
| `scripts/render-formulas.py` | fills the formula templates with version + sha256 |
| `scripts/test/release-scripts-test.sh` | tests the above against a mock GitHub API |

### Two publishers, one release

macOS bundles can only be built on macOS, and **Bitbucket Cloud has no hosted
macOS runners**. So GitHub Actions builds all four platforms and owns the
release; Bitbucket builds the two Linux bundles and attaches them to the *same*
Release. Both are safe to run concurrently:

- `publish-github-release.sh` creates the Release only if absent, replaces
  same-named assets, and **merges** `SHA256SUMS.txt` with the published copy —
  a Linux-only run never drops the macOS checksums.
- `sync-tap.sh` reads checksums **off the Release** (not a local `dist/`) and
  updates the tap only once all four platforms are present; otherwise it logs
  what is missing and exits 0. Whichever publisher finishes last updates the tap.

## One-time setup

### GitHub (`Gentoro-HQ/tcp-proxy` → Settings)

| Kind | Name | Value |
| --- | --- | --- |
| Actions secret | `HOMEBREW_TAP_TOKEN` | PAT with **Contents: Read and write** on the **tap** |
| Actions variable | `HOMEBREW_TAP_REPO` | `Gentoro-HQ/homebrew-tcp-proxy` (optional; this is the default) |

The built-in `github.token` publishes the Release, but it cannot write to a
*different* repo, which is why the tap needs its own PAT.

### Bitbucket (Repository settings → Pipelines → Repository variables)

| Name | Value |
| --- | --- |
| `GITHUB_TOKEN` (**secured**) | PAT with Contents: write on **both** repos |
| `GITHUB_REPO` | `Gentoro-HQ/tcp-proxy` (optional) |
| `TAP_REPO` | `Gentoro-HQ/homebrew-tcp-proxy` (optional) |

### Creating the PAT

Fine-grained, at **Settings → Developer settings → Personal access tokens →
Fine-grained tokens**:

- **Resource owner: `Gentoro-HQ`** — not your personal account
- Repository access: **Only select repositories** → both `tcp-proxy` and `homebrew-tcp-proxy`
- Permissions → Repository → **Contents: Read and write** (this covers Releases)

> **An org-owned fine-grained PAT starts life pending approval and silently
> lacks write access until approved.** Approve it at
> `https://github.com/organizations/Gentoro-HQ/settings/personal-access-token-requests`
> (Org → Settings → Personal access tokens → Pending requests). An org owner can
> approve their own request. Approval is **per token**, not per user.

Do **not** add `Actions: write` unless you specifically want `workflow_dispatch`
from that token — tag push is the normal trigger and needs no such scope.

Verify a token can actually write (a no-op push still exercises the check):

```bash
T=$(cat ~/.tap-token)
W=$(mktemp -d)
git clone -q "https://x-access-token:${T}@github.com/Gentoro-HQ/homebrew-tcp-proxy.git" "$W/tap"
git -C "$W/tap" push origin HEAD:refs/heads/main   # "Everything up-to-date" = writable; 403 = not
rm -rf "$W"
```

Note that `GET /repos/{owner}/{repo}` returning `"push": true` is **not** proof —
for a fine-grained PAT that field reflects *your* repo role, not the token's grants.

## Version management

The project version lives in the parent `pom.xml` and every module. Between
releases it is a `-SNAPSHOT`; a release commit sets it to the bare version.

```bash
# bump to a release version
mvn versions:set -DnewVersion=1.0.0 -DgenerateBackupPoms=false

# reopen development after releasing
mvn versions:set -DnewVersion=1.1.0-SNAPSHOT -DgenerateBackupPoms=false
```

`versions:set` updates the parent and all modules in one shot. Confirm with:

```bash
grep -m1 '<version>' pom.xml
for m in tcp-proxy-*/; do printf '%-22s ' "$m"; grep -m2 '<version>' "$m/pom.xml" | tail -1; done
```

### What the version actually controls

The **tarball name** comes from the tag (`build-dist.sh` takes the version as an
argument), while the **jar inside** comes from the pom. They can therefore
disagree: tagging `v1.0.0` with the pom left at `1.0.0-SNAPSHOT` produces
correctly-named tarballs containing a snapshot-built jar. It "works", but ships
a snapshot as a release — always bump before tagging.

### Rolling back a version bump

| Situation | Undo |
| --- | --- |
| Not committed yet | `git checkout -- pom.xml '*/pom.xml'` |
| Committed, not pushed | `git reset --hard HEAD~1` (discards the commit) |
| Already pushed | `git revert <sha> && git push` |
| Any of the above | or just `mvn versions:set` back to the old value |

`mvn versions:revert` only works if backup poms exist — that means running
`versions:set` **without** `-DgenerateBackupPoms=false`, then `versions:commit`
to discard the backups once happy. The commands above use `git` as the undo
mechanism instead, which is why the flag is safe to pass.

## Cutting a release

### 1. Pre-flight locally (recommended)

The expensive failure mode is a wrong `jlink` module set, discovered ~15 minutes
into CI. Ten minutes locally derisks all four jobs:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@26/libexec/openjdk.jdk/Contents/Home
mvn clean verify                       # unit + integration tests
make test-release                      # the release scripts themselves
VERSION=1.0.0 ./scripts/build-dist.sh  # this platform's bundles

# prove the bundle runs on its own bundled runtime
tar -xzf dist/tcp-proxy-server-1.0.0-*.tar.gz -C /tmp
cd /tmp/tcp-proxy-server && ./share/gen-dev-certs.sh "$PWD/config/pki"
./jre/bin/java -jar tcp-proxy-server.jar share/server.yaml
```

A `NoClassDefFoundError` on a `java.*`/`jdk.*` class here means a module is
missing from `BASE_MODULES` in `build-dist.sh`.

### 2. Set the version and changelog

```bash
mvn versions:set -DnewVersion=1.0.0 -DgenerateBackupPoms=false
# move CHANGELOG's [Unreleased] entries under ## [1.0.0] - YYYY-MM-DD
git commit -am "Release 1.0.0"
git push origin main
```

### 3. Tag

```bash
git tag -a v1.0.0 -m "tcp-proxy 1.0.0"
git push origin v1.0.0
```

### 4. Reopen development

```bash
mvn versions:set -DnewVersion=1.1.0-SNAPSHOT -DgenerateBackupPoms=false
git commit -am "Back to development" && git push
```

## Triggering a release

### Remote — tag push (the normal path)

Pushing any `v*` tag runs `.github/workflows/release.yml`. Needs no token: the
push is authenticated by your usual git credentials.

### Remote — re-running an existing tag

`workflow_dispatch` accepts a tag, which is how you re-publish a platform that
failed **without** re-tagging:

```bash
gh workflow run Release --repo Gentoro-HQ/tcp-proxy -f tag=v1.0.0
```

This requires a token with **`Actions: write`**. The release PAT deliberately
lacks it, so `gh`/`curl` will return 403 — use the web UI (Actions → Release →
Run workflow), or re-push the tag.

### Remote — moving a tag (re-cut)

If the tag points at a commit that predates a fix, move it:

```bash
git tag -f -a v1.0.0 -m "tcp-proxy 1.0.0" <new-sha>
git push --force origin v1.0.0        # a forced tag update re-triggers Release
```

> Two things to know. **The workflow checks out the tag**, so re-running a tag
> that predates a fix will happily re-publish the *old* code — including
> re-rendering the tap from stale formula templates. And **a re-cut changes every
> sha256**, because jar/tar timestamps differ per build; the Release assets and
> tap formulas are replaced consistently, but anyone holding the previous
> tarballs now has stale checksums and must `brew update`.

### Local — the whole thing by hand

Everything CI does, you can do from a laptop. Useful when a token is unavailable
or you are debugging.

```bash
export GITHUB_TOKEN=$(cat ~/.tap-token)   # keeps the value out of your shell history
VERSION=1.0.0 ./scripts/build-dist.sh
./scripts/publish-github-release.sh v1.0.0   # uploads whatever is in dist/
./scripts/sync-tap.sh v1.0.0                 # no-op until all four platforms exist
```

`sync-tap.sh` pushes to the tap over HTTPS with `$TAP_TOKEN`. To use an SSH
identity instead — handy when a PAT lacks write but your account has it:

```bash
GITHUB_TOKEN=$(cat ~/.tap-token) \
TAP_GIT_URL="git@github.com:Gentoro-HQ/homebrew-tcp-proxy.git" \
./scripts/sync-tap.sh v1.0.0
```

### Script environment

| Variable | Default | Used by |
| --- | --- | --- |
| `GITHUB_TOKEN` | — (required) | both |
| `GITHUB_REPO` | `Gentoro-HQ/tcp-proxy` | both |
| `TAP_REPO` | `Gentoro-HQ/homebrew-tcp-proxy` | `sync-tap.sh` |
| `TAP_TOKEN` | `$GITHUB_TOKEN` | `sync-tap.sh` |
| `TAP_GIT_URL` | HTTPS + token | `sync-tap.sh` |
| `DIST` | `dist` | `publish-github-release.sh` |
| `GITHUB_API_URL` / `GITHUB_UPLOADS_URL` | the real API | both (tests point these at a mock) |

## Verifying a release

```bash
# 1. the Release carries 8 tarballs + SHA256SUMS.txt
curl -s https://api.github.com/repos/Gentoro-HQ/tcp-proxy/releases/tags/v1.0.0 \
  | jq -r '.assets[].name'

# 2. the tap formulas match the published checksums
curl -sL https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/SHA256SUMS.txt

# 3. install exactly as a user would
brew untap gentoro-hq/tcp-proxy 2>/dev/null
brew tap Gentoro-HQ/tcp-proxy
brew trust Gentoro-HQ/tcp-proxy        # recent Homebrew gates third-party taps
brew install tcp-proxy-server tcp-proxy-client

# 4. and actually run it
mkdir -p /tmp/verify && cd /tmp/verify
tcp-proxy-gen-certs                     # writes ./config/pki
tcp-proxy-server &                      # mTLS + HTTP edge + actuator
tcp-proxy-client &
curl -s http://127.0.0.1:9000/actuator/health
```

CI green is **not** sufficient evidence that a release works: the formula's own
`install` block only executes during a real `brew install`, and several
formula-level bugs have escaped every other check.

## Rolling back

### Replace the artifacts, keep the version

Re-cut the tag ([above](#remote--moving-a-tag-re-cut)). The scripts replace
same-named assets and re-render the tap, so this converges.

### Withdraw a release entirely

```bash
ID=$(curl -s -H "Authorization: Bearer $GITHUB_TOKEN" \
  https://api.github.com/repos/Gentoro-HQ/tcp-proxy/releases/tags/v1.0.0 | jq -r .id)
curl -X DELETE -H "Authorization: Bearer $GITHUB_TOKEN" \
  https://api.github.com/repos/Gentoro-HQ/tcp-proxy/releases/$ID
git push origin :refs/tags/v1.0.0     # delete the tag too
```

### Roll the tap back to the previous release

The tap is an ordinary git repo — revert it and users get the old formulas on
their next `brew update`:

```bash
git clone git@github.com:Gentoro-HQ/homebrew-tcp-proxy.git && cd homebrew-tcp-proxy
git revert --no-edit HEAD             # or: git reset --hard <sha> && git push --force
git push
```

Homebrew installs by URL + sha256, so reverting the formula points users back at
the older tarballs — which must therefore still exist on the older Release.

### Fix only the formulas (no rebuild needed)

Formula changes do not require new artifacts. Edit the templates under
`homebrew/Formula/`, then re-render against the *published* checksums and push:

```bash
GITHUB_TOKEN=$(cat ~/.tap-token) ./scripts/sync-tap.sh v1.0.0
```

If users may already have installed the broken formula, add `revision 1` to the
formula so Homebrew treats it as an upgrade.

## Testing the release tooling

`publish-github-release.sh` and `sync-tap.sh` only ever run on a tag, so a bug
in them costs a full build-and-publish cycle to discover. They are covered by a
test that runs them for real against a mock GitHub API and a local bare repo
standing in for the tap — no network needed:

```bash
make test-release        # or: ./scripts/test/release-scripts-test.sh
```

It also runs in CI on every push. It covers creating the release, the
incomplete-release skip, the cross-publisher checksum merge, the first push into
an empty tap, and re-runs being no-ops.

Note that `bash -n` only parses; it cannot catch runtime faults like an unbound
variable. Changes to these scripts need `make test-release`, not a syntax check.

## Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| `remote: Permission to …/homebrew-tcp-proxy.git denied` / 403 on push | The fine-grained PAT is **pending org approval**, or lacks Contents: write on the tap. Approve it, then confirm with the no-op push above. Read access working proves nothing — public repos are readable by any token. |
| `403` from `workflow_dispatch` | Token lacks `Actions: write`. Use the web UI or push a tag. |
| `Error: Refusing to load formula … from untrusted tap` | Recent Homebrew gates third-party taps: `brew trust Gentoro-HQ/tcp-proxy`. |
| `Errno::ENOENT: No such file or directory - share/server.yaml` | In a formula, `install` **moves**. `pkgshare.install Dir["share/*"]` empties the staging dir, so a later read of `share/…` fails. Copy from `pkgshare` instead. |
| `could not find certificate file: config/pki/server.crt` | The shipped config uses relative paths. Run `tcp-proxy-gen-certs` (writes `./config/pki`) and `tcp-proxy-server` from the **same** directory. |
| `line NN: method: unbound variable` | Under `set -u`, bash expands a compound array assignment before locals from the *same* `local` statement exist. Declare arrays in their own statement. |
| A macOS job fails to schedule | GitHub retires runner images. `macos-13` is gone; the workflow uses `macos-15` and `macos-15-intel`. Check the [runner list](https://docs.github.com/en/actions/reference/runners/github-hosted-runners) when a label stops resolving. |
| `sync-tap.sh` says "not complete yet" | Fewer than 8 tarballs are attached to the Release. Expected mid-flight; re-run once the remaining platforms publish. |
| `NoClassDefFoundError` on `java.*`/`jdk.*` at runtime | The `jlink` image is missing a module. Add it to `BASE_MODULES` in `build-dist.sh` and re-cut. |
