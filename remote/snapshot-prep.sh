#!/usr/bin/env bash
# Runs on a cheap droplet: install tools, sync GrapheneOS source, then strip the
# checkout (keep .repo objects only) so the snapshot is small. A build droplet
# made from the snapshot re-creates the checkout locally in minutes.
set -euo pipefail
B=/build
SCAFFOLD=$B/chaos
# shellcheck disable=SC1091
source "$SCAFFOLD/config.env"
rm -f $B/DONE $B/FAILED
phase() { echo "$*" > $B/STATUS; echo; echo "===== [$(date -u +%FT%TZ)] $* ====="; }
trap 'rc=$?; [[ $rc -ne 0 ]] && echo "FAILED (exit $rc) during: $(cat $B/STATUS)" | tee $B/FAILED' EXIT

phase "host setup"
bash "$SCAFFOLD/remote/setup-host.sh"

dev=${DEVICES%% *}
if [[ $GOS_TAG == auto ]]; then
  tag=$(curl -fsS "https://releases.grapheneos.org/${dev}-stable" | awk '{print $1}')
else
  tag=$GOS_TAG
fi
[[ $tag =~ ^[0-9]{10}$ ]] || { echo "bad tag '$tag'" >&2; exit 1; }

phase "sync $tag"
bash "$SCAFFOLD/remote/sync.sh" $B/src "$tag"
du -sh $B/src/.repo $B/src

phase "strip checkout"
cd $B/src
repo list -p > /tmp/projects
# check repo can rebuild a removed checkout from local objects before stripping everything
first=$(grep -m1 '^build/make$' /tmp/projects || head -1 /tmp/projects)
rm -rf "$first"
repo sync -l -q "$first"
[[ -e $first/.git ]] || { echo "repo did not restore $first from local objects" >&2; exit 1; }
find . -mindepth 1 -maxdepth 1 ! -name .repo -exec rm -rf {} +
du -sh $B/src

phase "cleanup"
apt-get clean
rm -rf /root/.cache/* /tmp/* $B/releases $B/keys
journalctl --vacuum-size=10M >/dev/null 2>&1 || true
fstrim -av || true
echo "$tag" > $B/SRC_TAG
echo "$tag" > $B/DONE
