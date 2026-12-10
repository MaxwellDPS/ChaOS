#!/usr/bin/env bash
# Prepare a fresh Ubuntu 24.04 droplet for building GrapheneOS. Runs as root.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

# Let cloud-init (and its apt runs) finish first, then wait on the dpkg lock if needed.
cloud-init status --wait >/dev/null 2>&1 || true
APT=(apt-get -o DPkg::Lock::Timeout=900)

"${APT[@]}" update -q
"${APT[@]}" install -yq --no-install-recommends \
  git git-lfs gnupg openssh-client openssl rsync unzip zip curl ca-certificates \
  python3 python-is-python3 fontconfig libfreetype6 diffutils hostname \
  tmux jq xz-utils e2fsprogs file

# repo launcher (repo init then fetches the matching repo version itself)
curl -fsSL https://storage.googleapis.com/git-repo-downloads/repo -o /usr/local/bin/repo
chmod 755 /usr/local/bin/repo

# Node.js 24 LTS for adevtool; corepack provides yarn
if ! node --version 2>/dev/null | grep -q '^v24\.'; then
  curl -fsSL https://deb.nodesource.com/setup_24.x | bash -
  "${APT[@]}" install -yq nodejs
fi
corepack enable

git config --global user.name "ChaOS Builder"
git config --global user.email "builder@chaos.invalid"
git config --global color.ui false
git config --global init.defaultBranch main

# Keys sit unencrypted on this droplet during signing. Make sure nothing pages to disk.
swapoff -a || true

echo "host setup done: $(nproc) cpus, $(free -g | awk '/Mem:/{print $2}') GiB RAM"
