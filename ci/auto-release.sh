#!/usr/bin/env bash
# Unattended releases, run by .github/workflows/auto-release.yml and app-release.yml (see
# docs/auto-release.md).
#   ci/auto-release.sh setup    write config.env from the CHAOS_CONFIG_ENV secret, install doctl
#   ci/auto-release.sh check    build or not: new GrapheneOS stable release, retry/monthly limits
#   ci/auto-release.sh build    fetch the private inputs from the bucket, build every device, publish
#   ci/auto-release.sh app-check    publish or not: a Flock-You release newer than the live update
#   ci/auto-release.sh app-publish  download that release, sign it for each device, publish it
#   ci/auto-release.sh cleanup  always: delete droplets this run left, close the host firewall,
#                               save the logs to the bucket
# The repo is public, so its Actions logs are too. Build output goes to logs/, which is copied
# to the bucket's private ci/logs/<run id>/; the Actions log only says what happened.
set -euo pipefail
cd "$(dirname "$0")/.."
# cleanup deletes config.env, the keys and every .state* directory: never on a real checkout.
[[ ${GITHUB_ACTIONS:-} == true ]] || { echo "ci/auto-release.sh runs only in GitHub Actions" >&2; exit 2; }

: "${GITHUB_OUTPUT:=/dev/null}" "${GITHUB_STEP_SUMMARY:=/dev/null}" "${RUNNER_TEMP:=/tmp}"
RUN_ID=${GITHUB_RUN_ID:-local}
MAX_TRIES=${MAX_TRIES:-2}           # automatic builds of one GrapheneOS release before giving up
MAX_PER_MONTH=${MAX_PER_MONTH:-6}   # automatic builds started per calendar month
MAX_MONTHLY_USD=${MAX_MONTHLY_USD:-100}  # DigitalOcean month-to-date spend that halts builds
EST_BUILD_USD=${EST_BUILD_USD:-10}       # what one build adds (two devices: ~$8)
DOCTL_VERSION=2.17.0
DOCTL_SHA256=55deff8ada0f2bce3895768f369f26648cbb956d0d0f65750a99d16fdaa5f4de
START_FILE=$RUNNER_TEMP/chaos-ci-start   # epoch seconds when this run started creating droplets
FW_FILE=$RUNNER_TEMP/chaos-ci-fw-ip      # runner IP allowed through the host firewall

# config.env, but DEVICES from the workflow (if set) wins: the job builds only those devices.
cfg() {
  local d=${DEVICES:-}
  # shellcheck disable=SC1091
  source config.env
  [[ -z $d ]] || DEVICES=$d
}
w() {
  AWS_ACCESS_KEY_ID=$WASABI_ACCESS_KEY AWS_SECRET_ACCESS_KEY=$WASABI_SECRET_KEY \
    AWS_DEFAULT_REGION=$WASABI_REGION aws --endpoint-url "https://s3.$WASABI_REGION.wasabisys.com" "$@"
}
mask() { [[ -n ${1:-} ]] && echo "::add-mask::$1"; return 0; }
out() { echo "$1" >> "$GITHUB_OUTPUT"; }
say() { echo "$*"; echo "$*" >> "$GITHUB_STEP_SUMMARY"; }
# IPv4 addresses out of anything echoed from the build logs.
scrub() { sed -E 's/[0-9]{1,3}(\.[0-9]{1,3}){3}/x.x.x.x/g'; }

setup() {
  [[ -n ${CHAOS_CONFIG_ENV:-} ]] || { echo "::error::secret CHAOS_CONFIG_ENV is not set (run ci/setup.sh)"; exit 1; }
  ( umask 077; printf '%s\n' "$CHAOS_CONFIG_ENV" > config.env )
  cfg
  mask "${DO_SELF_DESTRUCT_TOKEN:-}"; mask "${CF_TUNNEL_TOKEN:-}"
  mask "${WASABI_ACCESS_KEY:-}"; mask "${WASABI_SECRET_KEY:-}"
  if ! command -v doctl >/dev/null; then
    local t=$RUNNER_TEMP/doctl.tgz
    curl -fsSL -o "$t" \
      "https://github.com/digitalocean/doctl/releases/download/v$DOCTL_VERSION/doctl-$DOCTL_VERSION-linux-amd64.tar.gz"
    echo "$DOCTL_SHA256  $t" | sha256sum -c --quiet
    sudo tar xzf "$t" -C /usr/local/bin doctl
  fi
  command -v rsync >/dev/null || sudo apt-get install -yq rsync
}

# DigitalOcean month-to-date usage in whole dollars (the whole account; needs billing:read).
# DigitalOcean updates it a few times a day, so it can lag a recent build.
spend() {
  local u
  u=$(doctl balance get -o json 2>/dev/null | jq -r '.month_to_date_usage // empty') || true
  [[ $u =~ ^[0-9]+(\.[0-9]+)?$ ]] || return 1
  printf '%.0f\n' "$u"
}

check() {
  cfg
  local w_out devs sig ledger month tries started d
  w_out=$(./chaos watch)
  echo "$w_out"
  devs=$(sed -n 's/^build: *//p' <<<"$w_out")
  if [[ $devs == none && ${FORCE:-0} != 1 ]]; then out build=no; return; fi

  # Spending cap: applies to forced builds too.
  local usd
  if ! usd=$(spend); then
    say "Not building: can't read DigitalOcean's month-to-date spend (the token needs billing:read)."
    out build=no; return
  fi
  if (( usd + EST_BUILD_USD > MAX_MONTHLY_USD )); then
    say "Not building: DigitalOcean spend this month is \$$usd; one more build (~\$$EST_BUILD_USD) would pass the \$$MAX_MONTHLY_USD limit."
    out build=no; return
  fi
  local drops
  drops=$(doctl compute droplet list --tag-name chaos-build --format ID --no-header) \
    || { echo "::error::can't list droplets: check the DIGITALOCEAN_ACCESS_TOKEN secret"; exit 1; }
  if [[ -n $drops ]]; then
    say "A ChaOS build is already running (droplets tagged chaos-build): not starting another."
    out build=no; return
  fi
  # Every device in DEVICES is built, not only the ones with a new release (they share a
  # GrapheneOS release in practice, and one build keeps them in step).
  sig=$(for d in $DEVICES; do
          printf '%s:%s ' "$d" "$(curl -fsS --retry 3 "https://releases.grapheneos.org/$d-stable" | awk '{print $1}')"
        done)
  sig=${sig% }
  ledger=$(w s3 cp "s3://$WASABI_BUCKET/ci/ledger.tsv" - 2>/dev/null || true)
  month=$(date -u +%Y-%m)
  tries=$(awk -F'\t' -v s="$sig" '$3 == s' <<<"$ledger" | grep -c . || true)
  started=$(awk -F'\t' -v m="$month" 'index($1, m) == 1' <<<"$ledger" | grep -c . || true)
  if [[ ${FORCE:-0} != 1 ]]; then
    if (( tries >= MAX_TRIES )); then
      say "Not building: $tries automatic builds of this GrapheneOS release already ran and none was published. Run the workflow by hand with force to try again."
      out build=no; return
    fi
    if (( started >= MAX_PER_MONTH )); then
      say "Not building: $started automatic builds already started in $month (limit $MAX_PER_MONTH)."
      out build=no; return
    fi
  fi
  printf '%s%s\t%s\t%s\n' "${ledger:+$ledger$'\n'}" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$RUN_ID" "$sig" \
    | w s3 cp --only-show-errors - "s3://$WASABI_BUCKET/ci/ledger.tsv"
  say "Building $DEVICES on GrapheneOS $sig$([[ ${FORCE:-0} == 1 ]] && echo ' (started by hand with force)')."
  out build=yes
}

build() {
  cfg
  [[ -n ${CHAOS_KEYS_PASSPHRASE:-} ]] || { echo "::error::secret CHAOS_KEYS_PASSPHRASE is not set"; exit 1; }
  [[ -n ${DIGITALOCEAN_ACCESS_TOKEN:-} ]] || { echo "::error::secret DIGITALOCEAN_ACCESS_TOKEN is not set"; exit 1; }
  # Private inputs that are not in git: the encrypted signing keys and the OEM APKs.
  mkdir -p secrets logs
  w s3 cp --only-show-errors "s3://$WASABI_BUCKET/ci/keys.tar.gz.enc" secrets/keys.tar.gz.enc
  w s3 sync --only-show-errors "s3://$WASABI_BUCKET/ci/apps/" vendor/chaos/apps/ --exclude '*' --include '*.apk'
  local d apk
  for d in vendor/chaos/apps/*/; do
    apk=$(jq -r .apk "$d/app.json")
    [[ -f $d$apk ]] || { echo "::error::$d$apk is not in the bucket's ci/apps/ (run ci/setup.sh)"; exit 1; }
  done

  date -u +%s > "$START_FILE"
  local t0 rc=0 hb pid
  t0=$(date +%s)
  ./chaos build -y > logs/ci-build.log 2>&1 & pid=$!
  # Every 10 min: progress, and the spending cap. Over the cap, stop the build: ./chaos
  # stops every device run and deletes its droplet.
  ( while sleep 600; do
      echo "building: $(( ($(date +%s) - t0) / 60 )) min"
      u=$(spend) || continue
      if (( u > MAX_MONTHLY_USD )); then
        echo "::error::DigitalOcean spend this month is \$$u, over the \$$MAX_MONTHLY_USD limit: stopping the build"
        kill -TERM "$pid"; break   # (background jobs ignore SIGINT; chaos traps TERM)
      fi
    done ) & hb=$!
  wait "$pid" || rc=$?
  kill "$hb" 2>/dev/null || true
  grep -E '^(!!|error:)|: done$|done \|' logs/ci-build.log | scrub | tail -20 || true
  if (( rc != 0 )); then
    say "Build failed (exit $rc). Logs: s3://$WASABI_BUCKET/ci/logs/$RUN_ID/"
    exit "$rc"
  fi
  publish
}

# The update host's SSH key, and its firewall opened to this runner (cleanup closes it again).
open_host() {
  [[ -n ${CHAOS_HOST_ENV:-} && -n ${CHAOS_HOST_SSH_KEY:-} ]] \
    || { echo "::error::secrets CHAOS_HOST_ENV / CHAOS_HOST_SSH_KEY are not set"; exit 1; }
  install -d -m 700 .state-host
  ( umask 077
    printf '%s\n' "$CHAOS_HOST_ENV" > .state-host/host.env
    printf '%s\n' "$CHAOS_HOST_SSH_KEY" > .state-host/id_ed25519 )
  # shellcheck disable=SC1091
  source .state-host/host.env
  mask "${HOST_IP:-}"
  local ip; ip=$(curl -fsS4 https://api.ipify.org); mask "$ip"
  doctl compute firewall add-rules "$HOST_FW_ID" --inbound-rules "protocol:tcp,ports:22,address:$ip/32"
  echo "$ip" > "$FW_FILE"
}

publish() {
  open_host
  # Devices this job did not build: put back their published release metadata (from the last
  # host sync), so releases.json keeps them and their files in the bucket are not pruned.
  local pub=$RUNNER_TEMP/published d b j
  w s3 sync --only-show-errors "s3://$WASABI_BUCKET/ci/published/" "$pub/"
  for d in "$pub"/*/; do
    [[ -d $d ]] || continue
    d=$(basename "$d")
    compgen -G "releases/*/release-$d-*" >/dev/null && continue
    j=$(ls "$pub/$d/$d"-factory-*.zip.json 2>/dev/null | head -1 || true)
    [[ -n $j ]] || { echo "::warning::no published metadata for $d; it drops out of releases.json"; continue; }
    b=$(sed -E 's/.*-factory-([0-9]+)\.zip\.json$/\1/' <<<"$j")
    mkdir -p "releases/$b/release-$d-$b"
    cp "$pub/$d"/* "releases/$b/release-$d-$b/"
    echo "$d: keeping published build $b"
  done
  if ! ./chaos host sync > logs/ci-publish.log 2>&1; then
    tail -5 logs/ci-publish.log | scrub
    say "Built, but publishing failed. Logs: s3://$WASABI_BUCKET/ci/logs/$RUN_ID/"
    exit 1
  fi
  say "Published to ${UPDATE_URL}:"
  jq -r '.devices | to_entries[] | "- \(.key): build \(.value.build), GrapheneOS \(.value.gos // "?")"' flasher/releases.json \
    | while read -r l; do say "$l"; done
}

# ---------------------------------------------------------------- app updates (no OS build)
APP_NAME=FlockYou
APP_REPO=${APP_REPO:-MaxwellDPS/Flock-You-Android}
APP_MAX_TRIES=${APP_MAX_TRIES:-2}   # failed attempts at one release before waiting for a person

# versionName the live update file of device $1 offers ("0.1.59-oem"), empty when there is none.
# Read from the bucket: Cloudflare may refuse the public copy to a runner.
app_live() {
  local pkg code f=$RUNNER_TEMP/live-$1.json
  pkg=$(jq -r .package "vendor/chaos/apps/$APP_NAME/app.json")
  code=$(curl -sS --retry 3 -o "$f" -w '%{http_code}' \
    "https://s3.$WASABI_REGION.wasabisys.com/$WASABI_BUCKET/apps/$pkg/$1.json") || return 1
  case $code in
    200) jq -er .versionName "$f" ;;
    403|404) ;;   # nothing published yet
    *) return 1 ;;
  esac
}

# True when version $1 is newer than $2 (MAJOR.MINOR.PATCH; $2 may be empty).
newer() { [[ -z $2 || ( $1 != "$2" && $(printf '%s\n%s\n' "$1" "$2" | sort -V | tail -1) == "$1" ) ]]; }

app_check() {
  cfg
  local rel tag ver d live need="" tries
  # Newest plain vX.Y.Z release with an OEM APK. The pre-release *flag* is ignored (every
  # Flock-You release carries it); a pre-release *version* such as v0.2.0-rc1 is not published.
  rel=$(gh api "repos/$APP_REPO/releases?per_page=30" --jq '[.[]
    | select(.draft | not) | select(.tag_name | test("^v[0-9]+\\.[0-9]+\\.[0-9]+$"))
    | . as $r | .assets[] | select(.name == "'"$APP_NAME"'-oem-\($r.tag_name).apk")
    | "\($r.tag_name) \(.id) \(.digest // "")"] | .[]' | sort -V -k1,1 | tail -1)
  [[ -n $rel ]] || { say "No $APP_NAME release with an OEM APK."; out publish=no; return; }
  tag=${rel%% *}; ver=${tag#v}
  for d in $DEVICES; do
    live=$(app_live "$d") || { echo "::error::can't read the live update file of $d"; exit 1; }
    if newer "$ver" "${live%-oem}"; then need+=" $d"; fi
  done
  [[ -n $need ]] || { echo "$APP_NAME $tag is already published for $DEVICES."; out publish=no; return; }
  tries=$(w s3 cp "s3://$WASABI_BUCKET/ci/app-ledger.tsv" - 2>/dev/null | awk -F'\t' -v t="$tag" '$3 == t' | grep -c . || true)
  if [[ ${FORCE:-0} != 1 ]] && (( tries >= APP_MAX_TRIES )); then
    say "Not publishing $APP_NAME $tag: $tries attempts failed. Run the workflow by hand with force to try again."
    out publish=no; return
  fi
  # Only what was built from main: a release can be made from any branch.
  case $(gh api "repos/$APP_REPO/compare/main...$tag" --jq .status) in
    identical|behind) ;;
    *) say "Not publishing $APP_NAME $tag: its commit is not on main."; out publish=no; return ;;
  esac
  say "Publishing $APP_NAME $tag for$need."
  out publish=yes; out "tag=$tag"; out "asset=$(cut -d' ' -f2 <<<"$rel")"; out "digest=$(cut -d' ' -f3 <<<"$rel")"
}

app_publish() {
  cfg
  [[ -n ${CHAOS_KEYS_PASSPHRASE:-} ]] || { echo "::error::secret CHAOS_KEYS_PASSPHRASE is not set"; exit 1; }
  [[ $APP_TAG =~ ^v[0-9.]+$ && $APP_ASSET =~ ^[0-9]+$ && $APP_DIGEST =~ ^sha256:[0-9a-f]{64}$ ]] \
    || { echo "::error::bad release data"; exit 1; }
  local ledger apk=$RUNNER_TEMP/$APP_NAME.apk
  ledger=$(w s3 cp "s3://$WASABI_BUCKET/ci/app-ledger.tsv" - 2>/dev/null || true)
  printf '%s%s\t%s\t%s\n' "${ledger:+$ledger$'\n'}" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$RUN_ID" "$APP_TAG" \
    | w s3 cp --only-show-errors - "s3://$WASABI_BUCKET/ci/app-ledger.tsv"
  gh api -H "Accept: application/octet-stream" "repos/$APP_REPO/releases/assets/$APP_ASSET" > "$apk"
  echo "${APP_DIGEST#sha256:}  $apk" | sha256sum -c --quiet || { echo "::error::the APK does not match its release"; exit 1; }
  mkdir -p secrets logs
  w s3 cp --only-show-errors "s3://$WASABI_BUCKET/ci/keys.tar.gz.enc" secrets/keys.tar.gz.enc
  open_host
  if ! ./chaos app publish "$APP_NAME" --devices "$DEVICES" --apk "$apk" > logs/ci-app-publish.log 2>&1; then
    grep -E '^(!!|error:)' logs/ci-app-publish.log | scrub | tail -5 || true
    say "Publishing $APP_NAME $APP_TAG failed. Logs: s3://$WASABI_BUCKET/ci/logs/$RUN_ID/"
    exit 1
  fi
  local d
  for d in $DEVICES; do
    [[ $(app_live "$d") == "${APP_TAG#v}"* ]] || { echo "::error::$d does not offer $APP_TAG"; exit 1; }
  done
  say "Published $APP_NAME $APP_TAG for $DEVICES."
}

cleanup() {
  [[ -f config.env ]] || return 0
  cfg
  if [[ -f $FW_FILE && -f .state-host/host.env ]]; then
    # shellcheck disable=SC1091
    source .state-host/host.env
    doctl compute firewall remove-rules "$HOST_FW_ID" \
      --inbound-rules "protocol:tcp,ports:22,address:$(cat "$FW_FILE")/32" || true
  fi
  # Each device run deletes its own droplet; this catches a cancelled or timed-out job, and a
  # droplet kept after a failed download. Only droplets created since this run's build started.
  # (Droplet names carry their creation time: chaos-build-YYYYmmdd-HHMMSS, UTC on the runner.)
  if [[ -f $START_FILE ]]; then
    local s id name t
    s=$(( $(cat "$START_FILE") - 60 ))
    doctl compute droplet list --tag-name chaos-build --format ID,Name --no-header \
      | while read -r id name; do
          [[ $name =~ ^chaos-build-([0-9]{8})-([0-9]{2})([0-9]{2})([0-9]{2})$ ]] || continue
          t=$(date -u -d "${BASH_REMATCH[1]} ${BASH_REMATCH[2]}:${BASH_REMATCH[3]}:${BASH_REMATCH[4]}" +%s) || continue
          (( t >= s )) || continue
          echo "deleting leftover build droplet $id"
          doctl compute droplet delete -f "$id" || true
        done
  fi
  if compgen -G 'logs/*' >/dev/null; then
    w s3 cp --recursive --only-show-errors logs/ "s3://$WASABI_BUCKET/ci/logs/$RUN_ID/" || true
    echo "logs: s3://$WASABI_BUCKET/ci/logs/$RUN_ID/"
  fi
  rm -rf config.env secrets/keys.tar.gz.enc .state-host .state .state-*
}

case ${1:-} in
  setup|check|build|cleanup) "$1" ;;
  app-check) app_check ;;
  app-publish) app_publish ;;
  *) echo "usage: ci/auto-release.sh setup|check|build|app-check|app-publish|cleanup" >&2; exit 2 ;;
esac
