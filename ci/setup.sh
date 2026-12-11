#!/usr/bin/env bash
# Gives .github/workflows/auto-release.yml what it needs. Run it on your own machine from the
# repo root, once, and again after changing config.env, the signing keys, the host or an OEM APK:
#   ci/setup.sh
# GitHub environment "release" (deployments from main only), with the secrets
#   CHAOS_CONFIG_ENV        config.env
#   CHAOS_KEYS_PASSPHRASE   passphrase of secrets/keys.tar.gz.enc (from the Keychain, or asked)
#   CHAOS_HOST_ENV          .state-host/host.env
#   CHAOS_HOST_SSH_KEY      .state-host/id_ed25519
#   DIGITALOCEAN_ACCESS_TOKEN  asked for the first time (a custom-scoped token: docs/auto-release.md)
# and the bucket's private ci/ prefix: keys.tar.gz.enc (still encrypted) and the OEM APKs.
# Values go from files straight into gh / aws; nothing is printed.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -f config.env && -f secrets/keys.tar.gz.enc && -f .state-host/host.env && -f .state-host/id_ed25519 ]] \
  || { echo "need config.env, secrets/keys.tar.gz.enc and .state-host/ (./chaos host up)" >&2; exit 1; }
# shellcheck disable=SC1091
source config.env
[[ -n ${WASABI_BUCKET:-} ]] || { echo "WASABI_BUCKET is not set in config.env" >&2; exit 1; }
REPO=${REPO:-$(gh repo view --json nameWithOwner -q .nameWithOwner)}
w() {
  AWS_ACCESS_KEY_ID=$WASABI_ACCESS_KEY AWS_SECRET_ACCESS_KEY=$WASABI_SECRET_KEY \
    AWS_DEFAULT_REGION=$WASABI_REGION aws --endpoint-url "https://s3.$WASABI_REGION.wasabisys.com" "$@"
}
sec() { gh secret set "$1" --env release --repo "$REPO" >/dev/null; }   # value on stdin

echo "==> GitHub environment 'release' on $REPO (main branch only)"
gh api -X PUT "repos/$REPO/environments/release" --input - >/dev/null <<'EOF'
{"deployment_branch_policy": {"protected_branches": false, "custom_branch_policies": true}}
EOF
gh api "repos/$REPO/environments/release/deployment-branch-policies" -q '.branch_policies[].name' \
  | grep -qx main \
  || gh api -X POST "repos/$REPO/environments/release/deployment-branch-policies" -f name=main -f type=branch >/dev/null

echo "==> secrets"
sec CHAOS_CONFIG_ENV < config.env
sec CHAOS_HOST_ENV < .state-host/host.env
sec CHAOS_HOST_SSH_KEY < .state-host/id_ed25519
pass=${CHAOS_KEYS_PASSPHRASE:-$(security find-generic-password -a chaos -s chaos-keys-passphrase -w 2>/dev/null || true)}
[[ -n $pass ]] || { read -rsp "Passphrase for secrets/keys.tar.gz.enc: " pass; echo; }
openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -pass fd:3 -in secrets/keys.tar.gz.enc 3<<<"$pass" \
  | tar tzf - >/dev/null 2>&1 || { echo "wrong passphrase" >&2; exit 1; }
printf '%s' "$pass" | sec CHAOS_KEYS_PASSPHRASE
unset pass
if ! gh secret list --env release --repo "$REPO" | grep -q '^DIGITALOCEAN_ACCESS_TOKEN'; then
  if [[ -t 0 ]]; then
    read -rsp "DigitalOcean token for the workflow (custom scopes, see docs/auto-release.md): " t; echo
    [[ -n $t ]] || { echo "no token given" >&2; exit 1; }
    printf '%s' "$t" | sec DIGITALOCEAN_ACCESS_TOKEN
    unset t
  else
    echo "!! DIGITALOCEAN_ACCESS_TOKEN not set: it has to be typed into a terminal. In a terminal run:" >&2
    echo "!!   gh secret set DIGITALOCEAN_ACCESS_TOKEN --env release --repo $REPO" >&2
  fi
fi

echo "==> bucket ci/ (private): signing keys (encrypted) and OEM APKs"
w s3 cp --only-show-errors secrets/keys.tar.gz.enc "s3://$WASABI_BUCKET/ci/keys.tar.gz.enc"
w s3 sync --only-show-errors --delete vendor/chaos/apps/ "s3://$WASABI_BUCKET/ci/apps/" --exclude '*' --include '*.apk'
w s3 ls "s3://$WASABI_BUCKET/ci/apps/" --recursive | awk '{print "    " $4}'
echo "==> done. Run it now: gh workflow run auto-release.yml --repo $REPO  (add -f force=true to build anyway)"
