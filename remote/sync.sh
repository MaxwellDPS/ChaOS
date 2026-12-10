#!/usr/bin/env bash
# Sync (or update) a GrapheneOS tree to a signed release tag. Shallow: no history.
# Works on an empty dir, a full tree, or a .repo-only tree from a source snapshot
# (repo re-creates missing checkouts from the local objects).
# Usage: sync.sh <src_dir> <tag>
set -euo pipefail
SRC=$1 TAG=$2
mkdir -p "$SRC"; cd "$SRC"
# Drop local edits (branding, overlay hook) so repo can move projects to the new tag.
if [[ -d .repo/manifests ]]; then
  repo forall -j"$(nproc)" -c 'git reset -q --hard' 2>/dev/null || true
fi
repo init -u https://github.com/GrapheneOS/platform_manifest.git -b "refs/tags/$TAG" \
     --depth=1 --no-clone-bundle
(
  cd .repo/manifests
  curl -fsSO https://grapheneos.org/allowed_signers
  git config gpg.ssh.allowedSignersFile "$PWD/allowed_signers"
  git fetch -q --depth=1 origin "refs/tags/$TAG:refs/tags/$TAG" || true
  git verify-tag "$TAG"
)
# android.googlesource.com rate-limits busy IPs (RESOURCE_EXHAUSTED). Keep parallelism
# modest and retry with backoff; each attempt resumes where the last one stopped.
JOBS=${SYNC_JOBS:-8}
for attempt in 1 2 3 4 5 6; do
  if repo sync -c -j"$JOBS" --no-tags --no-clone-bundle --optimized-fetch \
       --force-sync --retry-fetches=4; then
    exit 0
  fi
  wait=$(( attempt * 120 ))
  echo "repo sync attempt $attempt failed; retrying in ${wait}s with fewer jobs"
  JOBS=$(( JOBS > 2 ? JOBS / 2 : 2 ))
  sleep "$wait"
done
echo "repo sync failed after 6 attempts" >&2
exit 1
