#!/usr/bin/env bash
# Executable specification of the image's platforms (#2847). The public image was linux/amd64 only: on a Mac with Apple
# silicon `up.sh` stopped at the pull (no matching manifest for linux/arm64/v8) and advised a login first.
#
# Hermetic: `docker` is a stub on PATH. Run from the repo root (the open edition's tree, or the monorepo's).

set -euo pipefail
cd "$(dirname "$0")/.."
REPO="$PWD"

fail=0
ok()   { echo "ok   $1"; }
nope() { echo "FAIL $1"; fail=1; }

for public in scripts/open-edition/workflows/image.yml .github/workflows/image.yml; do
  [ -f "$public" ] || continue
  grep -E '^ *platforms: linux/amd64,linux/arm64$' "$public" >/dev/null \
    && ok "$public builds both platforms" || nope "$public builds both platforms"
  grep -F 'docker/setup-qemu-action@' "$public" >/dev/null \
    && ok "$public can run the other platform's steps" || nope "$public can run the other platform's steps"
done
grep -E '^FROM --platform=\$\{BUILDPLATFORM:-linux/amd64\} maven:' Dockerfile >/dev/null \
  && ok "the hub compiles once, on the builder's own platform" || nope "the hub compiles once, on the builder's own platform"

TMP="$(mktemp -d "${TMPDIR:-/tmp}/image-platforms.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
printf '#!/bin/sh\ncase "$1" in version) echo "$STUB_ARCH" ;; *) exit 1 ;; esac\n' > "$TMP/docker"
chmod +x "$TMP/docker"
advice() { PATH="$TMP:$PATH" STUB_ARCH="$1" bash -c 'set -euo pipefail; source "'"$REPO"'/deploy/selfhost/image.sh"; advise_on_pull' 2>&1; }

arm="$(advice arm64)" || true
grep -F 'use --build' <<<"$arm" >/dev/null && grep -F 'linux/amd64 only' <<<"$arm" >/dev/null \
  && ok "on ARM, a failed pull names the platform and --build" || nope "on ARM, a failed pull names the platform and --build: $arm"
amd="$(advice amd64)" || true
grep -F 'docker login ghcr.io' <<<"$amd" >/dev/null && ! grep -F 'linux/amd64 only' <<<"$amd" >/dev/null \
  && ok "elsewhere, the login and --build" || nope "elsewhere, the login and --build: $amd"

exit "$fail"
